(ns wagoe.tools.clojure-deps-action-test
  "The clojure-deps action's dependency prefetch: its retry, its cache key, and
   what it warms.

   The retry is asserted by running scripts/ci-resolve-deps.sh with a fake
   `clojure` and `sleep` on the PATH, not by grepping the YAML for a word."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clj-yaml.core :as yaml]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- action-file []
  (let [cwd (System/getProperty "user.dir")]
    (or (first (filter #(.exists ^java.io.File %)
                       [(io/file cwd ".github" "actions" "clojure-deps" "action.yml")
                        (io/file cwd ".." ".." ".github" "actions" "clojure-deps" "action.yml")]))
        (throw (ex-info "clojure-deps action not found" {:cwd cwd})))))

(defn- ci-file []
  (let [cwd (System/getProperty "user.dir")]
    (or (first (filter #(.exists ^java.io.File %)
                       [(io/file cwd ".github" "workflows" "ci.yml")
                        (io/file cwd ".." ".." ".github" "workflows" "ci.yml")]))
        (throw (ex-info "ci.yml not found" {:cwd cwd})))))

(defn- prefetch-step []
  (->> (get-in (yaml/parse-string (slurp (action-file))) [:runs :steps])
       (filter #(str/includes? (or (:name %) "") "Prefetch"))
       first))

(deftest ^:unit every-clojure-call-after-the-action-resolves-serially
  ;; Maven's model validator is not thread-safe (BOU-1231).
  (let [steps (get-in (yaml/parse-string (slurp (action-file))) [:runs :steps])
        index (fn [s] (first (keep-indexed #(when (str/includes? (str (:run %2)) s) %1) steps)))
        serial (index "CLJ_JVM_OPTS=-XX:ActiveProcessorCount=1\" >> \"$GITHUB_ENV\"")]
    (is (and serial (< serial (index "$RESOLVE_SCRIPT"))))))

(deftest ^:unit jobs-that-build-jars-resolve-serially-too
  ;; `clojure -T:build` resolves again in a JVM that reads JAVA_OPTS only, and
  ;; publish.yml does not use the action (BOU-1231).
  (let [env    (fn [workflow job]
                 (get-in (yaml/parse-string (slurp (io/file (.getParentFile (ci-file)) workflow))) [:jobs job :env]))
        serial "-XX:ActiveProcessorCount=1"]
    (is (= serial (:JAVA_OPTS (env "ci.yml" :build-uberjar))))
    (is (= [serial serial] ((juxt :CLJ_JVM_OPTS :JAVA_OPTS) (env "publish.yml" :publish))))))

(deftest ^:unit the-prefetch-step-retries-through-the-script
  (testing "the retry is the tested script, not an untested copy in the YAML"
    (let [step (prefetch-step)]
      (is (str/includes? (str (get-in step [:env :RESOLVE_SCRIPT])) "scripts/ci-resolve-deps.sh"))
      (is (str/includes? (str (:run step)) "\"$RESOLVE_SCRIPT\"")))))

(deftest ^:unit ^:security the-prefetch-script-reads-its-inputs-from-the-environment
  ;; ${{ inputs.x }} in a run: script is pasted in as shell (BOU-1046).
  (is (not (str/includes? (str (:run (prefetch-step))) "${{"))))

(defn- repo-root []
  ;; .github/workflows/ci.yml -> workflows -> .github -> the repository.
  (-> (ci-file) .getParentFile .getParentFile .getParentFile))

(deftest ^:unit the-cache-key-and-its-restore-prefix-carry-the-same-version
  (testing "a mismatch silently restores the previous cache under the new key,
            which is the poisoning the version segment exists to escape"
    (let [cache (->> (get-in (yaml/parse-string (slurp (action-file))) [:runs :steps])
                     (filter #(str/includes? (or (:name %) "") "Cache"))
                     first
                     :with)
          version-of #(second (re-find #"clojure-(v\d+)-" (str %)))]
      (is (some? (:key cache)) "the cache step has no key")
      (is (= (version-of (:key cache)) (version-of (:restore-keys cache)))
          (str "key is " (version-of (:key cache))
               ", restore-keys is " (version-of (:restore-keys cache)))))))

(deftest ^:unit an-alias-a-job-resolves-in-a-library-is-warmed-there
  ;; warm-deps warmed each library's base deps only. A job running
  ;; `clojure -M:test` inside libs/wagoe-cli then fetched that alias's tree from
  ;; Central, and a rate-limited runner failed all five retries (BOU-1046).
  (let [jobs      (:jobs (yaml/parse-string (slurp (ci-file))))
        deps-step (fn [job] (filter #(str/includes? (str (:uses %)) "clojure-deps") (:steps job)))
        warm      (:with (first (deps-step (:warm-deps jobs))))
        warmed    (set (str/split (str (:also-warm-aliases warm)) #"\s+"))
        in-dirs   (for [[job-name job] jobs
                        step (deps-step job)
                        :let [dir (get-in step [:with :working-directory])]
                        :when (and dir (not= "." dir))
                        alias (str/split (str (get-in step [:with :aliases])) #"\s+")
                        :when (not= "-" alias)]
                    [job-name dir alias])]
    (is (seq in-dirs) "no job resolves in a library: the check would pass vacuously")
    (testing "and what a job warms beside its directories, warm-deps warms too"
      (doseq [[job-name job] (dissoc jobs :warm-deps)
              step (deps-step job)
              alias (remove str/blank? (str/split (str (get-in step [:with :also-warm-aliases])) #"\s+"))]
        (is (contains? warmed alias)
            (str (name job-name) " warms " alias ", which warm-deps does not"))
        (is (every? (set (str/split (str (:also-warm warm)) #"\s+"))
                    (str/split (str (get-in step [:with :also-warm])) #"\s+"))
            (str (name job-name) " warms directories warm-deps does not"))))
    (doseq [[job-name dir alias] in-dirs]
      (is (contains? warmed alias)
          (str (name job-name) " resolves " alias " in " dir ", which warm-deps does not warm")))))

(deftest ^:unit every-library-the-matrix-builds-is-warmed-first
  (testing "a library in the isolation matrix but not in warm-deps' also-warm
            resolves its own deps from Central, in 30 cells at once, with
            nothing cached behind it (BOU-441)"
    (let [ci (yaml/parse-string (slurp (ci-file)))
          jobs (:jobs ci)
          matrix (->> (get-in jobs [:check-isolation-matrix :strategy :matrix :include])
                      (mapcat :libs))
          warm (->> (get-in jobs [:warm-deps :steps])
                    (keep #(get-in % [:with :also-warm]))
                    first)]

      (testing "both halves were found"
        (is (seq matrix) "no isolation matrix — this test would pass vacuously")
        (is (some? warm) "warm-deps names no directories to warm"))

      (testing "and the glob resolves to a directory for every library in it"
        ;; Expanded against the tree rather than string-matched: "libs/*" is
        ;; what covers a library added tomorrow, and a hand-kept list is what
        ;; would not.
        (let [expand (fn [entry]
                       (if (str/ends-with? entry "/*")
                         (->> (.listFiles (io/file (repo-root)
                                                   (str/replace entry #"/\*$" "")))
                              (filter #(.isDirectory ^java.io.File %))
                              (map #(.getName ^java.io.File %)))
                         ;; A literal directory covers exactly itself.
                         [(.getName (io/file entry))]))
              covered (->> (str/split (str warm) #"\s+")
                           (remove str/blank?)
                           (mapcat expand)
                           set)
              missing (remove covered (map name matrix))]
          (is (empty? missing)
              (str "the matrix builds these, and nothing warms their deps: "
                   (pr-str (sort missing)))))))))

;; The fake `clojure` fails its first FAKE_FAILS calls with the resolver's own
;; message and FAKE_EXIT, then succeeds. The fake `sleep` records the wait
;; instead of taking it.
(def ^:private fake-clojure
  "#!/usr/bin/env bash
n=$(( $(cat \"$HOME/.calls\" 2>/dev/null || echo 0) + 1 )); echo $n > \"$HOME/.calls\"
echo \"$*\" >> \"$HOME/.args\"
if [ \"$n\" -le \"${FAKE_FAILS:-0}\" ]; then
  echo 'Error building classpath. The following artifacts could not be resolved: io.opentelemetry:opentelemetry-sdk-testing:jar:1.66.0 (absent): Could not find artifact io.opentelemetry:opentelemetry-sdk-testing:jar:1.66.0 in central (https://repo1.maven.org/maven2/)' >&2
  exit \"${FAKE_EXIT:-1}\"
fi
")

(def ^:private fake-sleep
  "#!/usr/bin/env bash
echo \"$1\" >> \"$HOME/.slept\"
")

(defn- with-fakes [f]
  (let [home (fs/create-temp-dir)
        bin (fs/path home "bin")]
    (try
      (fs/create-dirs bin)
      (doseq [[cmd src] {"clojure" fake-clojure "bb" fake-clojure "sleep" fake-sleep}]
        (spit (str (fs/path bin cmd)) src)
        (fs/set-posix-file-permissions (fs/path bin cmd) "rwxr-xr-x"))
      (f home)
      (finally (fs/delete-tree home)))))

(defn- resolve! [home env & [alias]]
  (process/shell {:out :string :err :string :continue true :dir (str home)
                  :extra-env (merge {"HOME" (str home)
                                     "PATH" (str (fs/path home "bin") ":" (System/getenv "PATH"))}
                                    env)}
                 "bash" (str (io/file (repo-root) "scripts" "ci-resolve-deps.sh")) "." (or alias "-M:test")))

(defn- lines-of [home file]
  (let [f (fs/path home file)]
    (if (fs/exists? f) (str/split-lines (slurp (str f))) [])))

(deftest ^:unit a-transient-failure-is-retried-until-it-resolves
  (with-fakes
    (fn [home]
      (let [r (resolve! home {"FAKE_FAILS" "3"})]
        (is (zero? (:exit r)) (str (:out r) (:err r)))
        (is (= 4 (count (lines-of home ".args"))) "succeeds on the fourth attempt")
        (is (every? #{"-Sthreads 1 -P -M:test"} (lines-of home ".args")))))))

(deftest ^:unit the-retries-outlast-a-few-minutes-of-central-failing
  (testing "BOU-548's outage failed four attempts over two and a half minutes"
    (with-fakes
      (fn [home]
        (resolve! home {"FAKE_FAILS" "99"})
        (let [waited (reduce + (map parse-long (lines-of home ".slept")))]
          (is (>= waited 300) (str "waits total " waited "s")))))))

(deftest ^:unit a-persistent-failure-gives-up-with-the-resolvers-status
  (with-fakes
    (fn [home]
      (let [r (resolve! home {"FAKE_FAILS" "99" "FAKE_EXIT" "3"})]
        (is (= 3 (:exit r)))
        (is (= 5 (count (lines-of home ".args"))))
        (is (str/includes? (:out r) "Could not find artifact io.opentelemetry"))
        (is (str/includes? (:out r) "after 5 attempts"))))))

(deftest ^:unit a-bb-edn-is-prepared-with-the-same-retry
  ;; bb setup resolved a generated app's bb.edn unretried and met a 429 (BOU-1140).
  (with-fakes
    (fn [home]
      (let [r (resolve! home {"FAKE_FAILS" "2"} "bb")]
        (is (zero? (:exit r)) (str (:out r) (:err r)))
        (is (= ["prepare" "prepare" "prepare"] (lines-of home ".args")))))))

(deftest ^:unit warm-deps-caches-the-clojure-bb-picks
  ;; bb resolves a bb.edn with the Clojure its own version pins, which the CLI
  ;; never fetched, so a generated project's `bb` met Central (BOU-1141).
  (let [action  (yaml/parse-string (slurp (action-file)))
        bb-of   #(get-in % [:with :bb])
        own-bb  (some bb-of (get-in action [:runs :steps]))
        ci      (yaml/parse-string (slurp (ci-file)))
        job-bbs (set (keep bb-of (mapcat :steps (vals (:jobs ci)))))
        warm    (->> (get-in ci [:jobs :warm-deps :steps])
                     (filter #(str/includes? (str (:uses %)) "clojure-deps"))
                     first :with)]
    (is (= "true" (str (:warm-bb warm))) "warm-deps prepares a generated project's bb.edn")
    (is (some? own-bb) "the action sets up no bb")
    (is (= #{own-bb} job-bbs)
        (str "the action warms with bb " own-bb ", jobs run " job-bbs))))
