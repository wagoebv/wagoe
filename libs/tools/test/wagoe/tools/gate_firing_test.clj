(ns wagoe.tools.gate-firing-test
  "Proof that each quality gate still detects something (BOU-250).

   The gates already have unit tests, but they feed a detector a string and
   assert on the return value. That proves the predicate works. It does not
   prove the gate would notice a real violation, because the two ways a gate
   goes quiet are both outside the predicate:

     - it scans nothing (docs-lint's alias check was live but its file list
       never included dev-docs, CONTRIBUTING.md or most libs/*/AGENTS.md);
     - it is wired to nothing (CI's Test wagoe/push ran `-M:test:db/h2`, a
       dead alias, and reported green over zero tests for months).

   So these tests plant a violation and assert the gate reports it. Where a
   gate can be pointed at a directory, the fixture is a real tree on disk, so
   discovery is exercised alongside detection.

   `-main` is never called: every gate exits the process. That is why each
   gate needs a seam that returns a verdict — adding one is part of bringing a
   gate under this test."
  (:require [clojure.test :refer [are deftest is testing]]
            [clj-yaml.core :as yaml]
            [wagoe.tools.check-branch-protection :as check-bp]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [babashka.process :as process]
            [check-no-boundary]
            [wagoe.tools.changes :as changes]
            [wagoe.tools.check :as check]
            [wagoe.tools.check-deps :as check-deps]
            [wagoe.tools.check-fcis :as check-fcis]
            [wagoe.tools.check-hygiene :as check-hygiene]
            [wagoe.tools.check-changelog :as check-changelog]
            [wagoe.tools.check-ports-diff :as check-ports-diff]
            [wagoe.tools.check-tier :as check-tier]
            [wagoe.tools.check-doc-counts :as check-doc-counts]
            [wagoe.tools.check-versions :as check-versions]
            [wagoe.tools.check-isolation :as check-isolation]
            [wagoe.tools.check-jdk :as check-jdk]
            [wagoe.tools.doctor-env :as doctor-env]
            [wagoe.tools.check-error-shape :as check-error-shape]
            [wagoe.tools.check-poms :as check-poms]
            [wagoe.tools.check-ports :as check-ports]
            [wagoe.tools.check-roadmap :as check-roadmap]
            [wagoe.tools.check-skills :as check-skills]
            [wagoe.tools.check-tests :as check-tests]
            [wagoe.tools.docs-lint :as docs-lint]
            [wagoe.tools.i18n :as i18n]
            [wagoe.tools.doctor :as doctor]
            [wagoe.tools.dev :as dev]
            [wagoe.tools.test-all :as test-all]
            [agents-gen :as agents-gen]))

;; =============================================================================
;; Fixture helpers
;; =============================================================================

(declare delete-tree!)

(defn- temp-dir
  "A guaranteed-empty directory under the system temp dir.

   Named from `label` and `n` rather than randomly, so a leftover directory can
   be traced back to the test that made it — but the name is only useful if it
   cannot also carry state between runs. A run interrupted before its `finally`
   leaves the tree behind, and the next run would then start against those
   files: a stale ports.clj, for instance, means the ports test no longer
   exercises the missing-ports case at all.

   So any existing directory is removed first, and both the removal and the
   creation are checked. A fixture helper that silently proceeds on a
   half-deleted tree is the same failure this namespace exists to catch.

   `throw` rather than `assert`: assertions compile away when *assert* is
   false, and a precondition that can be switched off is not a precondition —
   which is the whole subject of this namespace."
  [label n]
  (let [d (io/file (System/getProperty "java.io.tmpdir")
                   (str "wagoe-gate-" label "-" n))]
    (when (.exists d)
      (delete-tree! d))
    (when (.exists d)
      (throw (ex-info "could not clear stale fixture dir; the test would run against leftovers"
                      {:dir (str d)})))
    (when-not (.mkdirs d)
      (throw (ex-info "could not create fixture dir" {:dir (str d)})))
    d))

(defn- spit-file!
  "Write `content` to `path` under `root`, creating parent directories."
  [root path content]
  (let [f (io/file root path)]
    (io/make-parents f)
    (spit f content)
    f))

(defn- delete-tree! [^java.io.File f]
  (when (.isDirectory f)
    (run! delete-tree! (.listFiles f)))
  (.delete f))

;; =============================================================================
;; check:hygiene
;; =============================================================================

(deftest ^:unit hygiene-gate-fires-test
  (testing "backup cruft is detected"
    (let [cruft (check-hygiene/cruft-files
                 ["src/wagoe/core.clj"
                  "src/wagoe/core.clj.bak"
                  "src/wagoe/core.clj.bak2"
                  "libs/user/src/user.clj.backup"
                  "docs/notes.orig"
                  "dev/scratch.clj~"])]
      (is (= ["dev/scratch.clj~"
              "docs/notes.orig"
              "libs/user/src/user.clj.backup"
              "src/wagoe/core.clj.bak"
              "src/wagoe/core.clj.bak2"]
             cruft)
          "every backup spelling must be caught, and the output is sorted")))

  (testing "clean input yields no findings"
    (is (empty? (check-hygiene/cruft-files
                 ["src/wagoe/core.clj" "test/wagoe/core_test.clj"]))))

  (testing "the .skip convention is deliberately allowed"
    ;; A disabled test is intentional, not cruft. Asserted so a future widening
    ;; of the pattern cannot silently start rejecting it.
    (is (empty? (check-hygiene/cruft-files ["test/wagoe/slow_test.clj.skip"])))))

;; =============================================================================
;; check:skills
;; =============================================================================

(defn- skill-findings [text]
  (map rest (check-skills/findings
             {:docs      {"ai/.apm/skills/x/SKILL.md" text}
              :tasks     #{"check" "check:ports"}
              :files     ["ai/.apm/skills/x/SKILL.md" "libs/geo/src/wagoe/geo/core/dist_ance.clj"]
              :read-file {"libs/geo/src/wagoe/geo/core/dist_ance.clj"
                          (str "(defn ^String km [a] a)\n(defn- secret [a] a)\n"
                               "(defn ^:private hidden [a] a)\n(defprotocol P\n  (locate [this]))\n"
                               "(defn ^{:doc \"With a space\"} noted [a]\n  (secret [a]))\n(defrecord Point [x])")}})))

(deftest ^:unit skills-gate-fires-test
  (testing "a name that is not there is reported, inline and in a fenced block"
    (are [text named] (= [named] (map second (skill-findings text)))
      "run `bb check:gone`"                    "bb check:gone"
      "```bash\nbb check:gone --all # why\n```" "bb check:gone"
      "see `libs/geo/AGENTS.md`."              "libs/geo/AGENTS.md"
      "see `libs/geo/gone.clj:12`"             "libs/geo/gone.clj"
      "`git show origin/main:ai/.apm/gone.md`" "ai/.apm/gone.md"
      "all of `libs/*/docs/**`"                "libs/*/docs/**"
      "`wagoe.geo.core.dist-ance/miles`"       "wagoe.geo.core.dist-ance/miles"
      "`wagoe.gone/km`"                        "wagoe.gone/km"
      "`wagoe.geo.core.dist-ance/secret`"      "wagoe.geo.core.dist-ance/secret"
      "`wagoe.geo.core.dist-ance/hidden`"      "wagoe.geo.core.dist-ance/hidden"
      "`wagoe.geo.core.dist-ance/->km`"        "wagoe.geo.core.dist-ance/->km"))
  (testing "what exists, a placeholder and prose pass"
    (are [text] (empty? (skill-findings text))
      "`bb check --gates` and `bb check:ports`"
      "`bb check:<gate>`, `bb check:*`, `bb check:…` and `bb scripts/x.clj`"
      "`libs/geo/src/wagoe/geo/core/dist_ance.clj#km`, `libs/geo/src/wagoe/geo/core/dist_ance.clj:3-9`"
      "`wagoe.geo.core.dist-ance/noted` and `wagoe.geo.core.dist-ance/map->Point`"
      "`libs/geo/`, `libs/*/src` and `libs/geo/src/wagoe/geo/core/dist_ance.clj:3`"
      "`libs/<lib>/AGENTS.md` and `libs/<lib>/test/…`"
      "`wagoe.geo.core.dist-ance/km` and `wagoe.geo.core.dist-ance/locate`"
      "`:test/pg-mac`, `https://example.org/libs/x` and `origin/main`"
      "run bb whatever you like in libs/gone"))
  (testing "it reads this repository's own skills and agents"
    (let [{:keys [docs tasks]} (check-skills/repo-input)]
      (is (contains? docs "ai/.apm/agents/security-reviewer.agent.md"))
      (is (contains? tasks "check:skills")))))

;; =============================================================================
;; check:doc-counts
;; =============================================================================

(deftest ^:unit doc-counts-gate-fires-test
  (testing "a stale count is detected"
    (is (seq (check-doc-counts/count-findings
              "README.md" "Wagoe is a monorepo of 23 independently publishable libraries" 29))))

  (testing "a stale publishing claim is detected"
    (is (seq (check-doc-counts/publishing-findings
              "libs/tools/AGENTS.md"
              "`wagoe-tools` itself is not published — it is a monorepo-internal tool."
              #{"tools" "wagoe-tools"}))))

  (testing "the gate discovers real documentation, not an empty file list"
    ;; The failure this guards against is the gate scanning nothing and
    ;; reporting clean — docs-lint's alias check was live for months while its
    ;; file list omitted most of the repo (BOU-250).
    (let [docs (check-doc-counts/tracked-docs)]
      (is (< 20 (count docs))
          "expected the repo's documentation, so a passing run means something")
      (is (some #(= "README.md" %) docs))
      (is (not-any? #(= "CHANGELOG.md" %) docs)
          "historical counts must stay out of scope")))

  (testing "the repository currently satisfies the gate"
    ;; Belt and braces: the assertions above prove detection on synthetic input.
    ;; This proves the real tree is clean, so a regression shows up here too.
    ;; scan-opts, not a hand-built copy of it — a test that assembles its own
    ;; options can pass while the real run fails on one it forgot to set, which
    ;; is how this assertion first went green against a failing gate.
    (is (empty? (check-doc-counts/scan (check-doc-counts/tracked-docs)
                                       (check-doc-counts/scan-opts))))))

;; =============================================================================
;; check:deps
;; =============================================================================

(deftest ^:unit deps-gate-fires-test
  (testing "a dependency cycle is detected"
    (let [cycles (check-deps/find-all-cycles {"a" #{"b"} "b" #{"a"}})]
      (is (seq cycles) "a two-node cycle must be reported")))

  (testing "a longer cycle is detected"
    (is (seq (check-deps/find-all-cycles {"a" #{"b"} "b" #{"c"} "c" #{"a"}}))))

  (testing "an acyclic graph yields nothing"
    (is (empty? (check-deps/find-all-cycles {"a" #{"b"} "b" #{"c"} "c" #{}}))))

  (testing "a dependency on core is detected in both the declared and actual graph"
    (let [violations (check-deps/check-core-independence
                      {"core" #{"platform"}}
                      {"core" #{"user"}})]
      (is (= #{:core-declared-dep :core-actual-dep} (set (map :type violations)))
          "core must stay dependency-free in both graphs")))

  (testing "an independent core yields nothing"
    (is (empty? (check-deps/check-core-independence {"core" #{}} {"core" #{}})))))

;; =============================================================================
;; check:fcis — discovery AND detection, against a real tree
;; =============================================================================

(deftest ^:unit fcis-gate-fires-test
  (let [root (temp-dir "fcis" 1)]
    (try
      ;; Mirrors the monorepo layout the gate claims to cover.
      (spit-file! root "libs/demo/src/wagoe/demo/core/logic.clj"
                  "(ns wagoe.demo.core.logic\n  (:require [wagoe.demo.shell.persistence :as db]))\n")
      (spit-file! root "libs/demo/src/wagoe/demo/core/clean.clj"
                  "(ns wagoe.demo.core.clean)\n(defn add [a b] (+ a b))\n")
      ;; A shell file must be ignored — the gate polices core/ only.
      (spit-file! root "libs/demo/src/wagoe/demo/shell/service.clj"
                  "(ns wagoe.demo.shell.service\n  (:require [clojure.java.io :as io]))\n")

      (let [found (check-fcis/core-source-paths root)
            names (set (map #(.getName ^java.io.File %) found))]
        (testing "discovery finds core files under the project root"
          (is (contains? names "logic.clj"))
          (is (contains? names "clean.clj"))
          (is (not (contains? names "service.clj"))
              "shell files are outside this gate's remit"))

        (testing "a core namespace requiring shell is reported"
          (let [violating (first (filter #(= "logic.clj" (.getName ^java.io.File %)) found))
                violations (check-fcis/check-file violating {:allow-throw #{}
                                                             :allow-mutable-state #{}})]
            (is (seq violations)
                "core requiring shell.persistence is the canonical FC/IS violation")))

        (testing "a shell namespace named core is reported too"
          (let [f (spit-file! root "libs/demo/src/wagoe/demo/core/sneaky.clj"
                              "(ns wagoe.demo.core.sneaky\n  (:require [wagoe.x.shell.core :as x]))\n")]
            (is (= [[:require "wagoe.x.shell.core"]]
                   (map (juxt :kind :req)
                        (check-fcis/check-file f {:allow-throw #{} :allow-mutable-state #{}}))))))

        (testing "a pure core namespace is not reported"
          (let [clean (first (filter #(= "clean.clj" (.getName ^java.io.File %)) found))]
            (is (empty? (check-fcis/check-file clean {:allow-throw #{}
                                                      :allow-mutable-state #{}}))))))
      (finally (delete-tree! root)))))

(deftest ^:unit fcis-print-warns-test
  (let [root (temp-dir "fcis-print" 1)]
    (try
      (let [file  (spit-file! root "libs/demo/src/wagoe/demo/core/noisy.clj"
                              (str "(ns wagoe.demo.core.noisy)\n"
                                   "(defn a [x] (println x) x)\n"
                                   "(defn b [x]\n  (tap> x)\n  (apply prn [x]))\n"
                                   "(defn c [x] (with-out-str (print x)))\n"
                                   "(defn d [x] (str (with-out-str (pr x)) (clojure.core/printf x)))\n"
                                   "(defn e [x] (with-out-str (tap> x)))\n"
                                   "(comment (println 1) (tap> 2))\n"))
            pp    (spit-file! root "libs/demo/src/wagoe/demo/core/pretty.clj"
                              (str "(ns wagoe.demo.core.pretty (:require [clojure.pprint :as pp]))\n"
                                   "(defn a [x] (pp/pprint x))\n"
                                   "(defn b [x] (with-out-str (pp/pprint x)))\n"))
            found (check-fcis/check-file file {:allow-throw #{} :allow-mutable-state #{}})]
        (testing "println, tap> and apply prn warn, with file and line"
          (is (= #{["println" 2] ["tap>" 4] ["prn" 5] ["clojure.core/printf" 7] ["tap>" 8]}
                 (set (map (juxt :req :line) found))))
          (is (every? #(and (= :warning (:severity %)) (= :print (:kind %))
                            (= (str file) (:file %)))
                      found)))
        (testing "print inside with-out-str is captured, so pure; a comment block never runs"
          (is (not-any? #(#{"print" "pr"} (:req %)) found)))
        (testing "pprint through its alias warns, unless captured"
          (is (= [["pp/pprint" 2]]
                 (map (juxt :req :line)
                      (check-fcis/check-file pp {:allow-throw #{} :allow-mutable-state #{}}))))))
      (finally (delete-tree! root)))))

(deftest ^:unit fcis-clock-warns-test
  (let [root (temp-dir "fcis-clock" 1)]
    (try
      (let [file  (spit-file! root "libs/demo/src/wagoe/demo/core/clock.clj"
                              (str "(ns wagoe.demo.core.clock\n  (:import [java.util Date]))\n"
                                   "(defn a [] [(java.util.Date.) (new Date) (Date.)])\n"
                                   "(defn b [] [(System/nanoTime) (Math/random) (java.time.LocalTime/now)])\n"
                                   "(defn c [xs] [(rand) (rand-int 3) (rand-nth xs) (shuffle xs)])\n"
                                   "(defn d [] (random-uuid))\n"
                                   "(defn e [ms] [(Date. ms) (java.util.Date. 0) (Date. \"1995\")])\n"
                                   "(comment (rand))\n"
                                   "(defn f [n] [(repeatedly n random-uuid) (java.util.Random.) (java.util.Random. 42)])\n"))
            found (check-fcis/check-file file {:allow-throw #{} :allow-mutable-state #{}})]
        (testing "each clock or random read warns, with file and line"
          (is (= #{["java.util.Date." 3] ["new Date" 3] ["Date." 3]
                   ["System/nanoTime" 4] ["Math/random" 4] ["java.time.LocalTime/now" 4]
                   ["rand" 5] ["rand-int" 5] ["rand-nth" 5] ["shuffle" 5]
                   ["random-uuid" 6] ["random-uuid" 9] ["java.util.Random." 9]}
                 (set (map (juxt :req :line) found))))
          (is (every? #(and (= :warning (:severity %)) (= :clock (:kind %))
                            (= (str file) (:file %)))
                      found)))
        (testing "a Date built from a value or a string, or inside a comment block, is not a clock read"
          (is (not-any? #(#{7 8} (:line %)) found))))
      (finally (delete-tree! root)))))

(deftest ^:unit fcis-printer-or-clock-passed-as-a-function-warns-test
  (let [root (temp-dir "fcis-hof" 1)]
    (try
      (let [file (spit-file! root "libs/demo/src/wagoe/demo/core/hof.clj"
                             (str "(ns wagoe.demo.core.hof)\n"
                                  "(defn a [xs] (run! println xs))\n"
                                  "(defn b [xs] (doall (map prn xs)))\n"
                                  "(defn c [xs] [(mapv print xs) (keep clojure.core/println xs)])\n"
                                  "(defn d [xs] (sort-by rand xs))\n"
                                  "(defn e [xs] (map inc xs))\n"))]
        (is (= #{["println" 2 :print] ["prn" 3 :print] ["print" 4 :print]
                 ["clojure.core/println" 4 :print] ["rand" 5 :clock]}
               (set (map (juxt :req :line :kind)
                         (check-fcis/check-file file {:allow-throw #{} :allow-mutable-state #{}}))))))
      (finally (delete-tree! root)))))

(deftest ^:unit fcis-clock-accessors-stay-errors-test
  (let [root (temp-dir "fcis-clock-err" 1)]
    (try
      (let [file (spit-file! root "libs/demo/src/wagoe/demo/core/now.clj"
                             (str "(ns wagoe.demo.core.now\n  (:import [java.time Instant] [java.util UUID]))\n"
                                  "(defn a [] [(Instant/now) (UUID/randomUUID) (System/currentTimeMillis)])\n"))]
        (is (= #{["java.time.Instant/now" :error] ["java.util.UUID/randomUUID" :error]
                 ["java.lang.System/currentTimeMillis" :error]}
               (set (map (juxt :req #(:severity % :error))
                         (check-fcis/check-file file {:allow-throw #{} :allow-mutable-state #{}}))))))
      (finally (delete-tree! root)))))

(deftest ^:unit fcis-a-threading-step-is-a-call-test
  (let [root (temp-dir "fcis-thread" 1)]
    (try
      (let [file (spit-file! root "libs/demo/src/wagoe/demo/core/thread.clj"
                             (str "(ns wagoe.demo.core.thread)\n"
                                  "(defn a [x] [(-> x println) (->> x prn) (doto x print)])\n"
                                  "(defn b [x d?] [(some-> x\n  inc\n  println) (cond-> x d? tap>)])\n"
                                  "(defn c [x] [(-> x #(inc %) shuffle) (doto x (println))])\n"
                                  "(defn d [x] [(-> x :println) (-> x 'println) (cond-> x println inc)])\n"
                                  "(defn e [print] (let [println identity] (map inc print)))\n"
                                  "(defn f [x] (with-out-str (-> x println)))\n"
                                  "(defn g [x] [(-> \"s\" println) (->> \\a shuffle) (cond-> \"s\" x prn)])\n"
                                  "(defn h [x] [(-> x (doto print) inc) (-> x (cond-> x tap>))])\n"))]
        (is (= #{["println" 2 :print] ["prn" 2 :print] ["print" 2 :print]
                 ["println" 5 :print] ["tap>" 5 :print]
                 ["shuffle" 6 :clock] ["println" 6 :print]
                 ["println" 10 :print] ["shuffle" 10 :clock] ["prn" 10 :print]
                 ["print" 11 :print] ["tap>" 11 :print]}
               (set (map (juxt :req :line :kind)
                         (check-fcis/check-file file {:allow-throw #{} :allow-mutable-state #{}}))))
            "a keyword, a quoted symbol, a cond-> test, a local named like a printer and captured output are not calls"))
      (finally (delete-tree! root)))))

(deftest ^:unit fcis-static-calls-the-line-regex-missed-warn-test
  (let [root (temp-dir "fcis-static" 1)]
    (try
      (let [file (spit-file! root "libs/demo/src/wagoe/demo/core/static.clj"
                             (str "(ns wagoe.demo.core.static\n  (:import [java.time Instant] [java.util UUID]))\n"
                                  "(defn a [] (Instant/now))\n"
                                  "(defn b [] (\n  Instant/now))\n"
                                  "(defn c [] [(repeatedly 3 UUID/randomUUID) (apply System/getenv [])])\n"
                                  "(defn d [] (\n  java.time.Instant/now))\n"
                                  "(comment (\n  Instant/now))\n"
                                  "(defn e [x] [(-> x Instant/now) :Instant/now 'Instant/now])\n"))]
        (is (= #{["java.time.Instant/now" 3 :error]
                 ["java.time.Instant/now" 5 :warning]
                 ["java.util.UUID/randomUUID" 6 :warning] ["java.lang.System/getenv" 6 :warning]
                 ["java.time.Instant/now" 8 :error]
                 ["java.time.Instant/now" 11 :warning]}
               (set (map (juxt :req :line #(:severity % :error))
                         (check-fcis/check-file file {:allow-throw #{} :allow-mutable-state #{}}))))
            "what the line regex caught stays an error, once; what it missed warns until 2.0"))
      (finally (delete-tree! root)))))

;; =============================================================================
;; check:placeholder-tests
;; =============================================================================

(deftest ^:unit placeholder-tests-gate-fires-test
  (testing "a placeholder assertion is detected"
    (let [hits (check-tests/scan-content-structural
                "test.clj"
                "(deftest thing-test\n  (is true))\n")]
      (is (seq hits) "(is true) is the assertion this gate exists to reject")))

  (testing "a real assertion is not flagged"
    (is (empty? (check-tests/scan-content-structural
                 "test.clj"
                 "(deftest thing-test\n  (is (= 2 (+ 1 1))))\n"))))

  (testing "a placeholder inside a comment is not flagged"
    ;; The gate strips comments and strings first; asserted so that stripping
    ;; cannot regress into either direction unnoticed.
    (is (empty? (check-tests/scan-content-structural
                 "test.clj"
                 "(deftest thing-test\n  ;; was (is true)\n  (is (= 2 (+ 1 1))))\n")))))

;; =============================================================================
;; check:permission-labels
;; =============================================================================

(deftest ^:unit permission-labels-gate-fires-test
  (testing "it reads the module wirings, the workflow's among them"
    (is (some #(str/ends-with? (str %) "workflow/shell/module_wiring.clj")
              (i18n/permission-label-files))))
  (testing "a permission with a plain label only is a finding"
    (is (= [[:x/read "no :label-key"]]
           (i18n/unlabelled-permissions "{:authorization {:permissions {:x/read {:label \"X\"}}}}"
                                        {:en {} :nl {}})))))

;; =============================================================================
;; docs:lint
;; =============================================================================

(deftest ^:unit docs-lint-gate-fires-test
  (testing "an alias absent from every known set is a failing finding"
    (is (seq (docs-lint/failing-warnings
              {:warnings [{:type :unknown-alias :file "AGENTS.md" :line 1
                           :message "Unknown deps.edn alias: :db/h2"}]}))))

  (testing "a tracker id on a published page is a failing finding"
    ;; BOU-437. Linear is private, so on wagoe.org these resolve to nothing.
    (is (= [{:type :ticket-ref :file "docs/modules/ROOT/pages/x.adoc" :line 1
             :message (str "BOU-90 is a private tracker id — cite the pull request "
                           "instead, which resolves for readers")
             :context "shipped in BOU-90."}]
           (docs-lint/check-ticket-refs "docs/modules/ROOT/pages/x.adoc"
                                        "shipped in BOU-90.\n")))
    (is (seq (docs-lint/failing-warnings
              {:warnings (docs-lint/check-ticket-refs
                          "docs/modules/ROOT/pages/x.adoc" "(BOU-90)\n")}))))

  (testing "the same id outside the published tree is left alone"
    ;; dev-docs, ADRs, AGENTS.md and the burn-down files are read by people
    ;; with tracker access, where the id is the audit trail.
    (is (empty? (docs-lint/check-ticket-refs "dev-docs/adr/ADR-021.adoc" "(BOU-90)\n")))
    (is (empty? (docs-lint/check-ticket-refs "libs/jobs/AGENTS.md" "(BOU-88)\n"))))

  (testing "an identifier that does resolve for a reader is not a tracker id"
    ;; `[A-Z]+-\d+` would take ADR-021 and RFC-7231 with it.
    (is (empty? (docs-lint/check-ticket-refs
                 "docs/modules/ROOT/pages/x.adoc" "See ADR-021 and RFC-7231.\n"))))

  (testing "broken links and unknown namespaces are reported but do not fail"
    ;; Deliberate: that debt is BOU-253's, and failing on it would hold CI red
    ;; without anyone able to clear it in passing.
    (is (empty? (docs-lint/failing-warnings
                 {:warnings [{:type :broken-link :file "x.adoc"}
                             {:type :unknown-namespace :file "y.adoc"}]}))))

  (testing "the generated-project alias set is part of the known aliases"
    ;; `wagoe new` projects define :repl and have no :repl-clj. Validating their
    ;; documentation against the monorepo alone reported correct commands as
    ;; broken, and the obvious fix broke the quickstart (PR #345).
    (let [template (docs-lint/discover-template-aliases)]
      (is (contains? template :repl)
          "the template's :repl must be known, or quickstart docs go red")
      (is (not (contains? template :extra-deps))
          "nested keys inside an alias body are not aliases"))))

;; =============================================================================
;; check:test-meta
;; =============================================================================

(deftest ^:unit test-meta-gate-fires-test
  (testing "metadata after the deftest name is detected"
    ;; The reader attaches it to the body form, not the var, so --focus-meta
    ;; silently skips the test — green, and never run. BOU-184.
    (is (seq (check-tests/scan-content-meta
              "t.clj" "(deftest thing-test\n  ^:unit\n  (is (= 1 1)))\n"))))

  (testing "metadata before the name is correct and not flagged"
    (is (empty? (check-tests/scan-content-meta
                 "t.clj" "(deftest ^:unit thing-test\n  (is (= 1 1)))\n")))))

;; =============================================================================
;; check:test-tags
;; =============================================================================

(deftest ^:unit test-tags-gate-fires-test
  (testing "a deftest with no pyramid tag is reported"
    (is (seq (check-tests/scan-content-tags
              "t.clj" "(deftest ^:slow thing-test\n  (is (= 1 1)))\n"))))

  (testing "a deftest with two pyramid tags is reported"
    (is (seq (check-tests/scan-content-tags
              "t.clj" "(deftest ^:unit ^:integration thing-test\n  (is (= 1 1)))\n"))))

  (testing "exactly one pyramid tag passes"
    (is (empty? (check-tests/scan-content-tags
                 "t.clj" "(deftest ^:unit thing-test\n  (is (= 1 1)))\n")))))

;; =============================================================================
;; check:ports — discovery AND detection, against a real tree
;; =============================================================================

(deftest ^:unit ports-gate-fires-test
  (let [root   (temp-dir "ports" 1)
        config {:allow-missing-ports #{} :allow-direct #{}}]
    (try
      ;; A module is core/ + shell/. This one has no ports.clj.
      (spit-file! root "libs/demo/src/wagoe/demo/core/logic.clj"
                  "(ns wagoe.demo.core.logic)\n")
      (spit-file! root "libs/demo/src/wagoe/demo/shell/service.clj"
                  "(ns wagoe.demo.shell.service)\n")

      (let [roots [(io/file root "libs/demo/src")]]
        (testing "the fixture module is discovered"
          ;; collect-violations returns {:modules n :violations [...]}, not a
          ;; seq. Asserting on the map itself is always truthy — the first
          ;; version of this test did exactly that and would have passed with
          ;; zero violations.
          (is (= 1 (:modules (check-ports/collect-violations config roots)))))

        (testing "a module without ports.clj is reported"
          (is (seq (:violations (check-ports/collect-violations config roots)))
              "missing ports.clj is the gate's core rule"))

        (testing "adding ports.clj clears it"
          (spit-file! root "libs/demo/src/wagoe/demo/ports.clj"
                      "(ns wagoe.demo.ports)\n(defprotocol Demo (do-it [this]))\n")
          (is (empty? (:violations (check-ports/collect-violations config roots))))))
      (finally (delete-tree! root)))))

;; =============================================================================
;; check:poms
;; =============================================================================

(deftest ^:unit poms-gate-fires-test
  (let [root (temp-dir "poms" 1)]
    (try
      (testing "a publishable build.clj that skips pom-basis is reported"
        (let [dir (io/file root "bad")]
          (spit-file! root "bad/build.clj"
                      (str "(ns build)\n"
                           "(def lib 'com.wagoe/wagoe-bad)\n"
                           "(defn jar [_]\n"
                           "  (b/write-pom {:basis basis :lib lib}))\n"))
          (spit-file! root "bad/deps.edn"
                      "{:deps {wagoe/core {:local/root \"../core\"}}}\n")
          (is (:violation? (check-poms/check-lib ["bad" dir]))
              "write-pom without build-shared/pom-basis drops inter-Wagoe deps")))

      (testing "a build.clj using pom-basis is not reported"
        (let [dir (io/file root "good")]
          (spit-file! root "good/build.clj"
                      (str "(ns build)\n"
                           "(def lib 'com.wagoe/wagoe-good)\n"
                           "(load-file \"../build_shared.clj\")\n"
                           "(def basis (build-shared/pom-basis version))\n"
                           "(defn jar [_]\n"
                           "  (b/write-pom {:basis basis :lib lib}))\n"))
          (spit-file! root "good/deps.edn"
                      "{:deps {wagoe/core {:local/root \"../core\"}}}\n")
          (is (not (:violation? (check-poms/check-lib ["good" dir]))))))
      (finally (delete-tree! root)))))

;; =============================================================================
;; check:agents
;; =============================================================================

(deftest ^:unit agents-gate-fires-test
  (testing "a target whose content differs from the render is reported as drifted"
    (is (= ["AGENTS.md"]
           (agents-gen/drifted-files
            [{:file "AGENTS.md" :current "stale" :rendered "fresh"}
             {:file "libs/core/AGENTS.md" :current "same" :rendered "same"}]))))

  (testing "identical content is not drift"
    (is (empty? (agents-gen/drifted-files
                 [{:file "AGENTS.md" :current "x" :rendered "x"}])))))

;; =============================================================================
;; check:doctor
;; =============================================================================

(defn- levels
  "The :level values of a doctor check's results.

   doctor returns a result per check including passes, so `(seq results)` is
   always truthy — the first version of this test asserted exactly that and
   would have passed no matter what the check decided."
  [results]
  (set (map :level results)))

(deftest ^:unit doctor-gate-fires-test
  (let [user-active {:wagoe/user-service {}}]
    (testing "a JWT_SECRET below the 32-character minimum is an error"
      (is (contains? (levels (doctor/check-jwt-secret user-active {"JWT_SECRET" "too-short"}))
                     :error)
          "a 9-character secret must not pass"))

    (testing "a missing JWT_SECRET is an error"
      (is (contains? (levels (doctor/check-jwt-secret user-active {})) :error)))

    (testing "a long enough secret passes"
      (is (= #{:pass}
             (levels (doctor/check-jwt-secret
                      user-active
                      {"JWT_SECRET" "ci-test-secret-minimum-32-characters"})))))))

;; =============================================================================
;; Linting — the invocation, not clj-kondo itself
;; =============================================================================

(deftest ^:unit linting-gate-lints-the-libs-test
  ;; clj-kondo's own detection is not ours to test. What can rot is the path
  ;; list: if lib discovery returns nothing, the gate still runs and still
  ;; passes, having linted only src and test. That is this gate's silent-pass
  ;; mode, so it is what the test pins.
  (let [cmd (check/linting-cmd)]
    (testing "the command lints the monorepo roots"
      (is (some #{"src"} cmd))
      (is (some #{"test"} cmd)))

    (testing "library source paths are included"
      (let [lib-paths (filter #(str/starts-with? % "libs/") cmd)]
        (is (seq lib-paths) "no libs/ paths means the gate lints almost nothing")
        (is (some #(str/ends-with? % "/src") lib-paths))
        (is (some #(str/ends-with? % "/test") lib-paths))))

    (testing "every path handed to clj-kondo exists"
      ;; A non-existent path makes clj-kondo error rather than lint, which
      ;; reads as a gate failure for the wrong reason.
      (doseq [p (filter #(str/starts-with? % "libs/") cmd)]
        (is (.exists (io/file p)) (str p " does not exist"))))))

;; =============================================================================
;; check:no-boundary — against a throwaway repo
;; =============================================================================

(defn- git!
  "git in `dir`, without an inherited GIT_DIR that would point it at this repo."
  [dir & args]
  (apply process/shell {:dir (str dir) :out :string :err :string
                        :env (into {} (remove #(str/starts-with? (key %) "GIT_")) (System/getenv))}
         "git" args))

;; Split so this source file contains no literal the rename gate would flag.
;; See the probe map below for why that matters.
(def ^:private brand (str "bound" "ary"))
(def ^:private new-brand (str "wag" "oe"))

(deftest ^:unit no-boundary-gate-fires-test
  ;; The only gate that needs a real git repo: it works by `git grep` over
  ;; tracked files, so nothing can be planted for it without one. That was the
  ;; reason it was the last gate left unproven.
  (let [root (temp-dir "noboundary" 1)]
    (try
      (git! root "init" "-q")
      (git! root "config" "user.email" "t@example.com")
      (git! root "config" "user.name" "t")
      (spit-file! root "src/app/clean.clj" "(ns app.clean)\n(defn go [] :ok)\n")
      (git! root "add" "-A")
      (git! root "commit" "-q" "-m" "clean")

      (binding [check-no-boundary/*repo-dir* root]
        (testing "a clean tree yields no hits"
          (is (empty? (check-no-boundary/all-hit-paths))))

        (testing "each hard group detects its own token family"
          ;; One planted violation per group, so a group whose pattern rots
          ;; cannot hide behind another group's hit.
          ;;
          ;; The probes are ASSEMBLED rather than written as literals. Spelled
          ;; out, this file would carry one residual of every kind and the gate
          ;; would flag its own test fixtures — seven hits, in the namespace
          ;; that exists to prove the gate works. Allowlisting the file was the
          ;; obvious way out and the wrong one: it would switch the gate off
          ;; for everything else here too. What lands on disk is identical.
          (doseq [[group content] {:ns     (str "(ns app.x (:require [" brand ".core :as c]))")
                                   :keys   (str "{:" brand "/user-service {}}")
                                   :coords (str "{:deps {org." brand "-app/" brand "-core {}}}")
                                   :env    (str "(System/getenv \"" (str/upper-case brand) "_TENANT_ID\")")
                                   :group  (str "{:deps {org." new-brand "/" new-brand "-core {}}}")
                                   :dirs   (str ";; see libs/" brand "-cli/src")
                                   :urls   (str ";; https://" brand "-app.org/docs")
                                   :codes  (str ";; " "BND" "-103: Missing JWT Secret")}]
            (let [f (str "src/app/" (name group) "_probe.clj")]
              (spit-file! root f content)
              (git! root "add" "-A")
              (let [hits (check-no-boundary/grep-group
                          (check-no-boundary/token-defs group) #{})]
                (is (seq hits)
                    (str "group " group " no longer matches its own token"))))))

        (testing "the allowlist suppresses a planted hit"
          (let [before (count (check-no-boundary/all-hit-paths))]
            (is (pos? before))
            (is (empty? (check-no-boundary/grep-group
                         (check-no-boundary/token-defs :ns) #{"src/"}))
                "an allowlist prefix covering the file must silence it"))))
      (finally (delete-tree! root)))))

;; =============================================================================
;; Allowlists — every exemption must still be load-bearing
;; =============================================================================
;;
;; The rename gate's path allowlist audits itself on every run. The two
;; hardcoded singletons cannot: they live in source, so a stale one would just
;; sit there exempting nothing. These tests are their audit.
;;
;; The other three allowlists are empty by design and stay that way under the
;; check below, so emptiness cannot rot into "someone added an entry and moved
;; on": the fcis config (:allow-throw, :allow-mutable-state — real exceptions
;; live inline as ns metadata), the test-tags config (:allow-untagged, BOU-166
;; complete), and check-fcis's allowed-fq-violations.
;;
;; Those configs are named by path in the test bodies rather than spelled out
;; here, because the rename gate's namespace pattern — the old brand followed
;; by a dot and a letter — matches its own config FILENAME, which ends in
;; "-<brand>.edn" and so reads as a namespace reference. A limitation of
;; matching brand tokens by regex. Not worth an exemption: allowlisting this
;; file would switch the gate off for the whole test namespace.

(deftest ^:unit allowlist-audit-is-order-independent-test
  ;; Allowlist matching is a prefix test over the whole list, so "would removing
  ;; this entry expose a hit" cannot depend on where the entry sits. The first
  ;; version of the audit accumulated claims left-to-right and therefore called
  ;; a specific entry load-bearing whenever a BROADER one happened to come
  ;; after it — a redundant entry that would sit there forever.
  ;; Entries must exist on disk (the audit checks that first), so these are real
  ;; repo paths with the hit set mocked around them.
  (with-redefs [check-no-boundary/all-hit-paths
                (fn [] #{"libs/tools/deps.edn" "libs/tools/build.clj"})]
    (testing "a nested entry is redundant whether the broader one precedes or follows"
      (doseq [order [["libs/tools/deps.edn" "libs/"] ["libs/" "libs/tools/deps.edn"]]]
        (let [{:keys [load-bearing redundant]} (check-no-boundary/audit-allowlist order)]
          (is (= ["libs/"] load-bearing)
              (str "order " (pr-str order) ": only the broader entry earns its place"))
          (is (= ["libs/tools/deps.edn"] (mapv first redundant))
              (str "order " (pr-str order) ": the nested entry is redundant either way")))))

    (testing "an exact duplicate is reported once, not twice"
      ;; Under the order-independent test each copy is covered by the other, so
      ;; a naive implementation flags both and neither can be removed without
      ;; the verdict flipping. The first occurrence keeps its place.
      (let [{:keys [load-bearing redundant]}
            (check-no-boundary/audit-allowlist ["libs/" "libs/"])]
        (is (= ["libs/"] load-bearing))
        (is (= 1 (count redundant)))))

    (testing "entries covering disjoint hits are all load-bearing"
      (is (= ["libs/tools/deps.edn" "libs/tools/build.clj"]
             (:load-bearing (check-no-boundary/audit-allowlist
                             ["libs/tools/deps.edn" "libs/tools/build.clj"])))))))

(deftest ^:unit ports-allowlist-is-load-bearing-test
  (testing "wagoe.platform genuinely still has no ports.clj"
    ;; The builtin allowlist exempts it. If platform ever gains ports.clj the
    ;; entry becomes inert and should be deleted — but nothing would say so,
    ;; because an exemption for a module that no longer violates is silent.
    (is (not (.exists (io/file "libs/platform/src/wagoe/platform/ports.clj")))
        (str "libs/platform now has ports.clj — remove \"wagoe.platform\" from "
             "builtin-allow-missing-ports in check_ports.clj"))))

(deftest ^:unit empty-allowlists-stay-empty-test
  (testing "the allowlists that are complete carry no entries"
    (doseq [[file ks] {".wagoe/check-fcis.edn"      [:allow-throw :allow-mutable-state]
                       ".wagoe/check-test-tags.edn" [:allow-untagged]}]
      (let [cfg (edn/read-string (slurp file))]
        (doseq [k ks]
          (is (empty? (get cfg k))
              (str file " " k " gained an entry. That may be correct — but it is "
                   "debt, so it needs a ticket and a removal plan, not just a line "
                   "in a file.")))))))

;; =============================================================================
;; The meta-gate: every gate must be represented above
;; =============================================================================

(deftest ^:unit branch-protection-gate-fires-test
  (testing "a job the summary does not reach is detected"
    ;; Branch protection requires one context, `All Tests Passed`. A job
    ;; outside its `needs:` can fail while that context goes green.
    (let [{:keys [missing]}
          (check-bp/summary-covers
           (yaml/parse-string
            (str "jobs:\n"
                 "  test-summary:\n    name: All Tests Passed\n    needs: [a]\n"
                 "  a:\n    name: A\n"
                 "  orphan:\n    name: Orphan\n")))]
      (is (= ["orphan"] missing))))

  (testing "a renamed summary job is detected"
    ;; Renaming it without changing protection recreates the original defect:
    ;; a required context nothing reports.
    (let [{:keys [summary-name]}
          (check-bp/summary-covers
           (yaml/parse-string
            "jobs:\n  test-summary:\n    name: Renamed\n    needs: [a]\n  a:\n    name: A\n"))]
      (is (not= check-bp/summary-job-name summary-name))))

  (testing "the gate reads the real workflow, not an empty job map"
    ;; The failure this guards against is the one BOU-250 found in docs-lint:
    ;; a live check scanning nothing and reporting clean.
    (let [wf (check-bp/ci-workflow)]
      (is (< 40 (count (:jobs wf)))
          "expected ci.yml's jobs, so a passing run means something")))

  (testing "a workflow that never runs on a pull request is detected"
    ;; BOU-315. Coverage is worthless on a run that does not happen: under a
    ;; `push:`-only trigger a fork PR started zero jobs, so the required context
    ;; sat pending — not red — and nothing said the code was untested.
    (is (seq (check-bp/trigger-findings (yaml/parse-string "on:\n  push:\n")))))

  (testing "an unscoped push alongside pull_request is detected"
    ;; It would run the whole pipeline twice for a same-repo PR.
    (is (seq (check-bp/trigger-findings
              (yaml/parse-string "on:\n  push:\n  pull_request:\n")))))

  (testing "an ungated publish workflow is detected"
    ;; BOU-314. Every other guard in publish.yml protects the shape of a
    ;; release; none asked whether the code works, so a tag on a red commit
    ;; shipped 30 immutable Clojars coordinates with no way to recall them.
    (is (seq (check-bp/publish-findings
              (yaml/parse-string
               (str "jobs:\n  publish:\n    steps:\n"
                    "      - name: Publish\n        run: bb deploy --missing\n"))))))

  (testing "a guard placed after the deploy is detected"
    ;; Checking a release you have already published is not a gate.
    (is (seq (check-bp/publish-findings
              (yaml/parse-string
               (str "jobs:\n  publish:\n    steps:\n"
                    "      - name: Publish\n        run: bb deploy --missing\n"
                    "      - name: Guard\n        env:\n          C: All Tests Passed\n"
                    "        run: echo guard\n"))))))

  (testing "the gate reads the real publish workflow, not an empty step list"
    (is (< 5 (count (get-in (check-bp/publish-workflow) [:jobs :publish :steps])))
        "expected publish.yml's steps, so a passing run means something"))

  (testing "the repository currently satisfies the gate"
    (let [{:keys [missing summary-name]} (check-bp/summary-covers (check-bp/ci-workflow))]
      (is (= check-bp/summary-job-name summary-name))
      (is (empty? missing))
      (is (empty? (check-bp/trigger-findings (check-bp/ci-workflow))))
      (is (empty? (check-bp/publish-findings (check-bp/publish-workflow)))))))

;; =============================================================================
;; check:isolation
;; =============================================================================

(deftest ^:unit isolation-gate-fires-test
  ;; BOU-304. The gate exists because the obvious one — compile each library
  ;; against its own deps.edn — does not detect the defect it was built for.
  ;; Measured: 30 of 31 libraries compile clean, `realtime` included, while
  ;; realtime's require sits in a try/catch that swallows the failure.
  (testing "a require hidden in a try/catch is still detected"
    (is (seq (check-isolation/smuggle-findings
              "realtime" #{}
              "(try (require '[wagoe.user.shell.auth :as a]) (catch Exception _ nil))"
              "jwt_adapter.clj"))))

  (testing "declaring the dependency clears it"
    (is (empty? (check-isolation/smuggle-findings
                 "realtime" #{"user"}
                 "(try (require '[wagoe.user.shell.auth :as a]) (catch Exception _ nil))"
                 "jwt_adapter.clj"))))

  (testing "an Integrant key is not a dependency"
    ;; The reason this reads loading forms rather than every wagoe.* string: a
    ;; first pass that matched any occurrence reported 19 of 31 libraries,
    ;; almost all of it component keys and docstrings.
    (is (empty? (check-isolation/smuggle-findings
                 "platform" #{} "{:wagoe.observability/logger {}}" "config.clj"))))

  (testing "an exemption with no reason is rejected, not honoured"
    (is (thrown? clojure.lang.ExceptionInfo
                 (check-isolation/parse-allowlist
                  {:allow [{:lib "realtime" :namespace "wagoe.user"}]}))))

  (testing "the gate reads the real tree, not an empty library list"
    ;; The BOU-250 shape: a live check scanning nothing reports clean forever.
    ;;
    ;; Deliberately not `(seq (all-findings))`. That would prove discovery works
    ;; by asserting the repository is still broken — so it goes red the day
    ;; BOU-305/306/307 finish, and the cheapest fix at that point is deleting
    ;; the only proof this gate can fire. Discovery is asserted against things
    ;; that stay true after the burn-down: libraries are found, their source is
    ;; read, and their declarations parse.
    (is (<= 30 (count (check-isolation/libs))))
    (is (seq (check-isolation/namespaces-of "platform"))
        "the scan reaches real source files")
    (is (contains? (check-isolation/declared-deps "user") "platform")
        "and reads real deps.edn declarations — this returned #{} for every
         library while it looked for the published coordinate rather than the
         :local/root one, which made the whole 'nor declares' half inert"))

  (testing "every finding in the tree is on the burn-down list"
    (is (empty? (check-isolation/unexplained-findings)))))

;; =============================================================================
;; check:jdk
;; =============================================================================

(deftest ^:unit jdk-gate-fires-test
  ;; BOU-446. The baseline was written in ten places and four of them
  ;; disagreed — including the production image, which built and ran 17 while
  ;; the installer refused anything under 21.
  (let [stub    (fn [m] (fn [path] (get m path)))
        ;; Every file that must pin one, and every exempt file, answering with
        ;; the baseline — so only the file under test can produce a finding.
        healthy (merge (zipmap (keys check-jdk/must-name-a-jdk) (repeat "Java 21"))
                       (zipmap (keys check-jdk/exempt) (repeat "Java 17"))
                       ;; install.sh is in both sets, and its pattern reads
                       ;; JAVA_MIN rather than prose.
                       {"scripts/install.sh" "JAVA_MIN=21\n# and Java 8 before that"
                        ".tool-versions"     "java temurin-21.0.12+101.0.LTS\nnodejs 22.23.2"}
                       ;; One file under each exempt prefix: a prefix that
                       ;; exempts nothing is a finding of its own.
                       (zipmap (map #(str % "x.adoc") (keys check-jdk/exempt-prefixes))
                               (repeat "Java 17")))
        prefixed (fn [& paths] (into (mapv #(str % "x.adoc") (keys check-jdk/exempt-prefixes))
                                     paths))]

    (testing "a discovered file naming an older JDK is a finding"
      (is (= ["some/Dockerfile"]
             (map :path (check-jdk/findings
                         21 (prefixed "some/Dockerfile")
                         (stub (assoc healthy "some/Dockerfile" "FROM eclipse-temurin:17-jre")))))))

    (testing "a file that must pin one and stopped is a finding, not a pass"
      ;; Discovery cannot see this: no match reads as nothing to check.
      (is (= [".github/workflows/publish.yml"]
             (map :path (check-jdk/findings
                         21 (prefixed)
                         (stub (assoc healthy ".github/workflows/publish.yml" "steps: []")))))))

    (testing "the gate discovers the real tree, not an empty file list"
      ;; The BOU-250 shape: a live check scanning nothing reports clean forever.
      ;; Two reviews of the listed version each found a file missing from the
      ;; list, which is why this reads git rather than a vector.
      (let [files (check-jdk/tracked-files)]
        (is (< 500 (count files)) "git ls-files returned almost nothing")
        (is (some #(= "docker-compose.yml" %) files))
        (is (empty? (check-jdk/findings doctor-env/java-min files
                                        #(when (.exists (java.io.File. ^String %)) (slurp %)))))))))

(def gates-with-firing-tests
  "Gate ids from `check/all-checks` that this namespace proves can still fire.

   Adding a gate to `all-checks` without adding it here fails the test below.
   That is the point: a gate nobody can prove fires is indistinguishable from
   one that does not run."
  #{:hygiene :deps :fcis :placeholder-tests :docs-lint
    :test-meta :test-tags :ports :poms :agents :doctor :linting :no-boundary
    :doc-counts :branch-protection :versions :changelog :isolation
    :error-shape :jdk :roadmap :ports-diff :tier :links :tests :css :permission-labels :skills})

;; =============================================================================
;; check:roadmap
;; =============================================================================

(deftest ^:unit roadmap-gate-fires-test
  ;; BOU-434. The published roadmap listed the remote-port adapter, the service
  ;; launch mode and the event bus under "After 1.0.0" while scaling.adoc
  ;; marked all three ✅ shipped — and a third roadmap in dev-docs/ contradicted
  ;; both from April.
  (let [scaling "* ✅ *Service launch mode* — shipped in BOU-91.\n"]

    (testing "a shipped item listed as future work is a finding"
      (is (= ["Service launch mode"]
             (map :title
                  (check-roadmap/stale-findings
                   "== After 1.0.0\n* A service launch mode that boots a named subset\n"
                   scaling)))))

    (testing "the same item under the shipped heading is not"
      (is (empty? (check-roadmap/stale-findings
                   "== Shipped in 1.0\n* A service launch mode that boots a named subset\n"
                   scaling))))

    (testing "the shipped section ends at the next section"
      (is (= 1 (count (check-roadmap/stale-findings
                       (str "== Shipped in 1.0\n* done\n\n== After 1.0.0\n"
                            "* A service launch mode that boots a named subset\n")
                       scaling)))))

    (testing "prose that rewords a title still matches it"
      ;; The two lists in scaling.adoc already disagree on wording, and prose
      ;; inflects. Matching the literal title would have caught none of the
      ;; three real cases.
      (is (seq (check-roadmap/stale-findings
                "== After 1.0.0\n* Deployment topologies for reference\n"
                "* ✅ *Deploy topology reference* — done.\n"))))

    (testing "a title split across a wrapped bullet is still a finding"
      ;; Reading line by line missed this: neither half carries every word, and
      ;; a roadmap bullet longer than a line is wrapped as a matter of course.
      (let [f (check-roadmap/stale-findings
               "== After 1.0.0\n* A service launch\n  mode that boots a named subset\n"
               scaling)]
        (is (= ["Service launch mode"] (map :title f)))
        (is (= [2] (map :line f)) "reported at the line the entry starts on")))

    (testing "a blank line ends an entry, so two paragraphs do not merge"
      (is (empty? (check-roadmap/stale-findings
                   "== After 1.0.0\n* A service launch\n\nmode that boots a named subset\n"
                   scaling))))

    (testing "an unrelated line is not"
      (is (empty? (check-roadmap/stale-findings
                   "== After 1.0.0\n* A forms library with validation\n"
                   scaling))))

    (testing "a ✅ at the end of a line does not swallow the paragraph after it"
      ;; `[^*]+` spanning newlines paired a table cell's ✅ with an unclosed `*`
      ;; three lines later and read the whole paragraph between them as a title.
      (is (= ["Service launch mode"]
             (check-roadmap/shipped-titles
              (str "| Replica-safe ✅\n| Some cell with an *unclosed emphasis\n"
                   scaling)))))

    (testing "a second roadmap that is more than a redirect is a finding"
      (let [long-one (str/join "\n" (repeat 40 "phase two is complete"))]
        (is (= ["dev-docs/roadmap.adoc"]
               (map :path (check-roadmap/duplicate-findings
                           [check-roadmap/roadmap-path "dev-docs/roadmap.adoc"]
                           {check-roadmap/roadmap-path "the roadmap"
                            "dev-docs/roadmap.adoc" long-one}))))))

    (testing "a redirect pointing at the canonical page is not"
      (is (empty? (check-roadmap/duplicate-findings
                   ["dev-docs/roadmap.adoc"]
                   {"dev-docs/roadmap.adoc"
                    (str "Moved to " check-roadmap/roadmap-path)}))))

    (testing "a short phase plan does not become a redirect by linking to one"
      ;; The line count and the pointer were both satisfiable while the file
      ;; went on planning: nineteen lines of phases under a `see …` footer.
      (is (= ["dev-docs/roadmap.adoc"]
             (map :path (check-roadmap/duplicate-findings
                         ["dev-docs/roadmap.adoc"]
                         {"dev-docs/roadmap.adoc"
                          (str "= Roadmap\n\n== Phase 2\n\n* Ship the thing\n\n"
                               "See " check-roadmap/roadmap-path)})))))

    (testing "and a second roadmap is read for stale plans like any other"
      (is (= ["dev-docs/roadmap.adoc"]
             (map :path (filter #(= :stale (:rule %))
                                (with-redefs [check-roadmap/tracked-files
                                              (constantly [check-roadmap/roadmap-path
                                                           "dev-docs/roadmap.adoc"])]
                                  (check-roadmap/findings
                                   {:read-file
                                    {check-roadmap/shipped-source scaling
                                     check-roadmap/roadmap-path   "= Roadmap\n"
                                     "dev-docs/roadmap.adoc"
                                     (str "A service launch mode is planned.\n\nSee "
                                          check-roadmap/roadmap-path)}})))))))

    (testing "a short file that points nowhere is still a second opinion"
      (is (= ["dev-docs/roadmap.adoc"]
             (map :path (check-roadmap/duplicate-findings
                         ["dev-docs/roadmap.adoc"]
                         {"dev-docs/roadmap.adoc" "Phase 2 is complete."})))))

    (testing "a canonical roadmap that moved is a finding, not silence"
      (is (= [:missing]
             (map :rule
                  (with-redefs [check-roadmap/tracked-files (constantly ["README.md"])]
                    (check-roadmap/findings
                     {:read-file {check-roadmap/shipped-source scaling}}))))))

    (testing "the gate reads the real tree and it is clean"
      (is (empty? (check-roadmap/findings {}))))))

;; =============================================================================
;; check:error-shape
;; =============================================================================

(deftest ^:unit error-shape-gate-fires-test
  ;; ADR-022 required a :type on every thrown ex-info in April 2026. Nothing
  ;; checked it, and 59 shell throws had none by August — a rule that existed
  ;; only in a document. This gate is that rule; these are the cases it must
  ;; catch, and the ones it must leave alone.

  (testing "a thrown ex-info with no :type is a finding"
    (is (= [:untyped-throw]
           (map :rule (check-error-shape/untyped-throw-findings
                       "(throw (ex-info \"boom\" {:provider :x}))\n" "f.clj")))))

  (testing "one with a :type is not"
    (is (empty? (check-error-shape/untyped-throw-findings
                 "(throw (ex-info \"boom\" {:type :not-found}))\n" "f.clj"))))

  (testing ":type in a nested map does not type the exception"
    ;; The HTTP mapper reads the top level. A substring search over the data
    ;; map called this typed, which is the same as not checking.
    (is (= [:untyped-throw]
           (map :rule (check-error-shape/untyped-throw-findings
                       "(throw (ex-info \"boom\" {:data {:type :x}}))\n" "f.clj")))))

  (testing "::type is a different keyword"
    (is (= [:untyped-throw]
           (map :rule (check-error-shape/untyped-throw-findings
                       "(throw (ex-info \"boom\" {::type :x}))\n" "f.clj")))))

  (testing "a metadata hint does not hide the throw"
    (is (= [:untyped-throw]
           (map :rule (check-error-shape/untyped-throw-findings
                       "(throw ^Exception (ex-info \"boom\" {:a 1}))\n" "f.clj")))))

  (testing "a data map built elsewhere is not judged"
    ;; `(throw (ex-info msg err))` where err carries :type at runtime is how a
    ;; shell rethrows what a pure validator produced. A check that guessed
    ;; would report the audience service, which does exactly that on purpose.
    (is (empty? (check-error-shape/untyped-throw-findings
                 "(throw (ex-info \"boom\" err))\n" "f.clj")))
    (is (empty? (check-error-shape/untyped-throw-findings
                 "(throw (ex-info m (merge {:a 1} {:type :x})))\n" "f.clj"))))

  (testing "an ex-info in a docstring is not code"
    (is (empty? (check-error-shape/untyped-throw-findings
                 "(defn f \"Example: (throw (ex-info \\\"x\\\" {:a 1}))\" [] 1)\n" "f.clj"))))

  (testing "{:success? false} must carry an :error map with a keyword :type"
    (are [rules src] (= rules (map :rule (check-error-shape/failure-map-findings src "x.clj")))
      [:no-error]      "{:success? false :message \"nope\"}\n"
      [:no-error]      "{:success? false :errors [\"a\"]}\n"        ;; :errors is not :error
      [:string-error]  "{:success? false :error \"nope\"}\n"
      [:non-map-error] "{:success? false :error :auth-failed}\n"
      [:no-type]       "{:success? false :error {:message \"x\"}}\n"
      [:string-type]   "{:success? false :error {:type \"SmtpError\"}}\n"
      []               "{:success? false :error {:type :x :message \"m\"}}\n"
      ;; A nested :type does not satisfy the outer map, and does not fail it
      ;; either when the outer one is fine.
      []               "{:success? false :error {:ctx {:type \"S\"} :type :ok}}\n"))

  (testing "the key does not have to come first, or be written tightly"
    ;; The first version scanned for the literal \"{:success? false\", so a map
    ;; that aligned its values or wrote the flag second was invisible — which
    ;; is how four violations in libs/push went unreported by a gate that
    ;; called the tree clean.
    (are [rules src] (= rules (map :rule (check-error-shape/failure-map-findings src "x.clj")))
      [:string-error] "{:success?   false :error \"x\"}\n"
      [:string-error] "{:error \"x\" :success? false}\n"
      [:string-error] "{:message \"m\" :code 1 :success? false :error \"x\"}\n"))

  (testing "a computed value is left alone rather than guessed at"
    ;; The gate reads shapes. `(or (:reason c) :forbidden)` is a value only the
    ;; runtime knows; a gate that pretended otherwise would report on what it
    ;; cannot see.
    (are [src] (empty? (check-error-shape/failure-map-findings src "x.clj"))
      "{:success? false :error {:type (or (:r c) :forbidden)}}\n"
      "{:success? (not ok) :error \"x\"}\n"
      "{:success? false :error (build-error e)}\n"))

  (testing "a literal error response carries {:error {:type :message}} (BOU-586)"
    (are [rules src] (= rules (map :rule (check-error-shape/response-body-findings src "x.clj")))
      [:body-error-not-a-map]  "{:status 401 :body {:error \"unauthorized\" :message \"m\"}}\n"
      [:body-error-not-a-map]  "{:body {:error :forbidden} :headers {} :status 403}\n"
      [:body-without-error]    "{:status 400 :body {:type \"x\" :title \"Bad\" :status 400}}\n"
      [:body-error-incomplete] "{:status 422 :body {:error {:type :x}}}\n"
      []                       "{:status 404 :body {:error {:type \"not-found\" :message \"m\"}}}\n"
      ;; Not an error status, a computed body or error, or a pre-encoded string.
      []                       "{:status 200 :body {:error \"fine, it is data\"}}\n"
      []                       "{:status 400 :body (errors/body :x \"m\")}\n"
      []                       "{:status 422 :body {:error (:error result)}}\n"
      []                       "{:status 403 :body \"{\\\"error\\\":\\\"x\\\"}\"}\n"
      []                       "{:status status :body {:error \"x\"}}\n"))

  (testing "an exemption without a reason, or without a count, is rejected"
    (is (thrown? clojure.lang.ExceptionInfo
                 (check-error-shape/parse-allowlist
                  [{:file "x.clj" :rule :untyped-throw :count 1}])))
    (is (thrown? clojure.lang.ExceptionInfo
                 (check-error-shape/parse-allowlist
                  [{:file "x.clj" :rule :untyped-throw :why "because"}]))))

  (testing "an entry exempts the violations a file had, not the file"
    ;; Without a count, one entry covering eight throws pre-approves a ninth:
    ;; the gate stays green while the tree gets worse.
    (let [allow (check-error-shape/parse-allowlist
                 [{:file "a.clj" :rule :untyped-throw :count 2 :why "burn-down"}])
          finding (fn [line] {:file "a.clj" :rule :untyped-throw :line line})]
      (is (empty? (check-error-shape/unexplained [(finding 1) (finding 2)] allow)))
      (is (= [3] (map :line (check-error-shape/unexplained
                             [(finding 1) (finding 2) (finding 3)] allow))))

      (testing "and fixing one makes the entry stale, so the count has to follow"
        (is (= [["a.clj" :untyped-throw 2 1]]
               (check-error-shape/stale-exemptions [(finding 1)] allow))))))

  (testing "the gate reads the real tree, not an empty file list"
    ;; The BOU-250 shape: a live check scanning nothing reports clean forever.
    ;;
    ;; Deliberately not `(seq (all-findings))`. That proves discovery by
    ;; asserting the repository is still broken, so it goes red the day the
    ;; burn-down finishes and the cheapest fix is deleting the proof. Assert on
    ;; the scan's inputs instead, and on the allowlist accounting for whatever
    ;; is there today.
    (is (<= 30 (count (check-error-shape/scanned-files)))
        "the scan is not looking at the tree")
    (is (empty? (check-error-shape/unexplained-findings)))
    (is (empty? (check-error-shape/stale-exemptions)))))

;; =============================================================================
;; check:ports-diff
;; =============================================================================

(deftest ^:unit ports-diff-gate-fires-test
  ;; The shape it exists for: between 1.0.1 and the 1.1 branch IUserRepository
  ;; gained claim-login-attempts, the changelog filed it under ### Fixed, and an
  ;; application's own defrecord of the protocol would have failed on login.
  (let [base   (check-ports-diff/protocols-in
                "libs/user/src/wagoe/user/ports.clj"
                "(ns wagoe.user.ports) (defprotocol IUserRepository (find-user-by-id [this id]))")
        head   (check-ports-diff/protocols-in
                "libs/user/src/wagoe/user/ports.clj"
                (str "(ns wagoe.user.ports) (defprotocol IUserRepository (find-user-by-id [this id])"
                     " (claim-login-attempts [this user-id n lockout]))"))
        tiers  (check-ports-diff/tiers {:modules [{:name "user" :tier :stable}]})
        all    (check-ports-diff/changes base head)]
    (testing "a stable protocol that gained a method, named nowhere, fails"
      (is (= ["claim-login-attempts"]
             (map :method (:failing (check-ports-diff/verdict all tiers "" "1.0.1" "1.1.0"))))))

    (testing "naming it under [Unreleased] ### Breaking satisfies it"
      (is (empty? (:failing (check-ports-diff/verdict all tiers "- `claim-login-attempts`" "1.0.1" "1.1.0")))))

    (testing "and an unchanged protocol is not reported"
      (is (empty? (check-ports-diff/changes base base))))))

;; =============================================================================
;; check:tier
;; =============================================================================

(deftest ^:unit tier-gate-fires-test
  ;; On the real tree: with no exceptions the gate has gaps to report, and with
  ;; the ones on file it has none and none is stale.
  (let [ctx      (check-tier/context)
        found    (mapcat #(check-tier/findings ctx %) ["payments" "storage" "ui-style"])
        allowed  (set (filter (comp #{"payments" "storage" "ui-style"} :lib)
                              (check-tier/exceptions (edn/read-string (slurp check-tier/config-path)))))]
    (testing "a stable library that misses a rule fails"
      (is (some #{{:lib "storage" :rule :contract :item "IFileStorage"}}
                (:failing (check-tier/verdict found (:tiers ctx) #{})))))
    (testing "and the exceptions on file cover exactly what is missing"
      (is (= {:failing [] :stale [] :incubating nil}
             (check-tier/verdict found (:tiers ctx) allowed))))))

;; =============================================================================
;; check:changelog
;; =============================================================================

(deftest ^:unit changelog-gate-fires-test
  ;; The shape it exists for: PR #395 changed the order jobs come off the queue
  ;; on two of three backends and touched no changelog. Thirty PRs in eleven
  ;; days looked like this.
  (testing "shipped source with no entry is reported"
    (is (= {:files ["libs/jobs/src/wagoe/jobs/shell/adapters/in_memory.clj"
                    "libs/jobs/src/wagoe/jobs/shell/adapters/redis.clj"]}
           (check-changelog/verdict
            ["libs/jobs/src/wagoe/jobs/shell/adapters/in_memory.clj"
             "libs/jobs/src/wagoe/jobs/shell/adapters/redis.clj"
             "libs/jobs/test/wagoe/jobs/adapter_surface_test.clj"
             ".github/workflows/ci.yml"]
            false))))

  (testing "an entry satisfies it"
    (is (nil? (check-changelog/verdict
               ["libs/jobs/src/wagoe/jobs/shell/adapters/redis.clj" "CHANGELOG.md"]
               false))))

  (testing "and a branch that ships nothing is not asked for one"
    ;; Docs, tests and CI are not shipped source. A gate that demanded an entry
    ;; for those would be worked around rather than obeyed.
    (is (nil? (check-changelog/verdict
               ["docs/modules/architecture/pages/scaling.adoc"
                "libs/cache/test/wagoe/cache/adapter_surface_test.clj"
                ".github/workflows/ci.yml"]
               false))))

  ;; BOU-433. The other half of the same promise: an entry is required when
  ;; source changes, and a deprecation is required to have one at all.
  (testing "a deprecated var the changelog never names is reported"
    (is (= [{:rule :undocumented-deprecation
             :path "libs/jobs/src/wagoe/jobs/shell/adapters/db.clj"
             :var  "enqueue-in-tx!"}]
           (check-changelog/undocumented-deprecations
            ["libs/jobs/src/wagoe/jobs/shell/adapters/db.clj"]
            {"libs/jobs/src/wagoe/jobs/shell/adapters/db.clj"
             "(defn ^:deprecated enqueue-in-tx! [tx q job] nil)"}
            "### Deprecated\n\n- something else\n"))))

  (testing "and is not once a `### Deprecated` section names it"
    (is (empty? (check-changelog/undocumented-deprecations
                 ["libs/jobs/src/wagoe/jobs/shell/adapters/db.clj"]
                 {"libs/jobs/src/wagoe/jobs/shell/adapters/db.clj"
                  "(defn ^:deprecated enqueue-in-tx! [tx q job] nil)"}
                 (str "### Deprecated\n\n- `wagoe.jobs.shell.adapters.db/"
                      "enqueue-in-tx!` — use the port.\n")))))

  (testing "a name that appears only in unrelated prose does not announce it"
    ;; `str/includes?` over the whole file made any common name pass: an older
    ;; `### Fixed` entry mentioning it counted as an announcement.
    (is (= ["create"]
           (map :var (check-changelog/undocumented-deprecations
                      ["src/wagoe/x.clj"]
                      {"src/wagoe/x.clj" "(defn ^:deprecated create [] nil)"}
                      (str "### Fixed\n\n- `create` stopped throwing.\n\n"
                           "### Deprecated\n\n- something else\n"))))))

  (testing "an announcement in an older release still counts"
    ;; Scoping to [Unreleased] would make the gate demand that every past
    ;; deprecation be re-announced in every release.
    (is (empty? (check-changelog/undocumented-deprecations
                 ["src/wagoe/x.clj"]
                 {"src/wagoe/x.clj" "(defn ^:deprecated old-thing [] nil)"}
                 (str "## [Unreleased]\n\n### Added\n\n- something\n\n"
                      "## [1.0.0-beta-3]\n\n### Deprecated\n\n- `old-thing`\n")))))

  (testing "a longer name is not announced by a prefix of it"
    (is (= ["create-user"]
           (map :var (check-changelog/undocumented-deprecations
                      ["src/wagoe/x.clj"]
                      {"src/wagoe/x.clj" "(defn ^:deprecated create-user [] nil)"}
                      "### Deprecated\n\n- `create` is going away\n")))))

  (testing "a deprecated protocol method is a finding"
    ;; The def-form pattern reads the metadata next to the `defprotocol` name
    ;; only, so a method deprecated inside a live protocol was invisible.
    (is (= ["old-method"]
           (map :var (check-changelog/undocumented-deprecations
                      ["libs/user/src/wagoe/user/ports.clj"]
                      {"libs/user/src/wagoe/user/ports.clj"
                       "(defprotocol IUsers\n  (^:deprecated old-method [this id])\n  (find-user [this id]))"}
                      "### Deprecated\n\n- nothing relevant\n")))))

  (testing "an example in a docstring is prose, not a deprecation"
    ;; A regex over raw text read both alike: this gate's own docstring shows
    ;; `defn ^:deprecated f` and it duly demanded a changelog entry for `f`.
    (is (empty? (check-changelog/deprecated-vars
                 "(defn explain\n  \"Write (defn ^:deprecated f [x] ...) to deprecate.\"\n  [] nil)")))
    (is (empty? (check-changelog/deprecated-vars
                 ";; (defn ^:deprecated f [x] ...) is the shape\n(defn g [] nil)"))))

  (testing "an entry for another namespace's var of the same name announces nothing"
    ;; `.` and `/` are not identifier boundaries, so a qualified entry used to
    ;; satisfy every deprecated var sharing its last segment.
    (is (= ["other.ns/foo"]
           (map :var (check-changelog/undocumented-deprecations
                      ["src/wagoe/x.clj"]
                      {"src/wagoe/x.clj" "(ns other.ns)\n(defn ^:deprecated foo [] nil)"}
                      "### Deprecated\n\n- `some.other.ns/foo` is going away\n")))))

  (testing "and the var's own namespace, or a trailing part of it, does"
    (let [src "(ns wagoe.jobs.shell.adapters.db)\n(defn ^:deprecated foo [] nil)"]
      (doseq [entry ["`wagoe.jobs.shell.adapters.db/foo`" "`db/foo`" "`foo`"]]
        (is (empty? (check-changelog/undocumented-deprecations
                     ["src/wagoe/x.clj"] {"src/wagoe/x.clj" src}
                     (str "### Deprecated\n\n- " entry "\n")))
            (str entry " should announce it")))))

  (testing "combined metadata still deprecates the var"
    ;; `^:private ^:deprecated f` is one of two shapes a regex on token
    ;; adjacency cannot tell apart from the other; Clojure marks this one.
    (is (= ["old-thing"]
           (map :var (check-changelog/undocumented-deprecations
                      ["src/wagoe/x.clj"]
                      {"src/wagoe/x.clj" "(defn ^:private ^:deprecated old-thing [] nil)"}
                      "")))))

  (testing "metadata on the value does not deprecate the var"
    ;; `(def x ^:deprecated {:a 1})` attaches it to the map. Verified against
    ;; Clojure: (meta #'x) carries no :deprecated.
    (is (empty? (check-changelog/deprecated-vars "(def old-thing ^:deprecated {:a 1})"))))

  (testing "a file that does not parse is a finding, not a pass"
    ;; A gate that swallows a read failure reports clean because it could not
    ;; look (BOU-250).
    (is (= [:unreadable]
           (map :rule (check-changelog/undocumented-deprecations
                       ["src/wagoe/x.clj"] {"src/wagoe/x.clj" "(defn ["} "")))))

  (testing "a deprecation outside shipped source is not the changelog's business"
    (is (empty? (check-changelog/undocumented-deprecations
                 ["libs/jobs/test/wagoe/jobs/db_test.clj" "dev/wagoe/x.clj"]
                 (constantly "(defn ^:deprecated helper [] nil)")
                 ""))))

  (testing "the rule reads the real tree, and it is clean"
    ;; The BOU-250 shape: a scan over nothing reports clean forever.
    (let [files (check-changelog/tracked-source)]
      (is (< 500 (count files)) "git ls-files returned almost nothing")
      (is (empty? (check-changelog/undocumented-deprecations
                   files slurp (changes/changelog)))))))

(deftest ^:unit versions-gate-fires-test
  ;; The shape the ticket names: a bump covers deps.edn and misses bb.edn, so
  ;; one location lags while the rest move on.
  (let [bumped (fn [v what file] {:file file :version v :what what})]

    (testing "a lagging pin is reported against the majority"
      (let [r (check-versions/disagreements
               [(bumped "1.0.0-beta-5" "build.clj" "libs/core/build.clj")
                (bumped "1.0.0-beta-5" "build.clj" "libs/user/build.clj")
                (bumped "1.0.1-alpha-32" "com.wagoe pin" "bb.edn")])]
        (is (= "1.0.0-beta-5" (:consensus r)))
        (is (= ["bb.edn"] (map :file (:offenders r))))))

    (testing "agreement is not a finding"
      (is (nil? (check-versions/disagreements
                 [(bumped "1.0.0-beta-5" "build.clj" "libs/core/build.clj")
                  (bumped "1.0.0-beta-5" "com.wagoe pin" "bb.edn")]))))

    (testing "more than one straggler is reported, sorted"
      (let [r (check-versions/disagreements
               [(bumped "2.0.0" "build.clj" "libs/a/build.clj")
                (bumped "2.0.0" "build.clj" "libs/b/build.clj")
                (bumped "2.0.0" "build.clj" "libs/c/build.clj")
                (bumped "1.9.0" "com.wagoe pin" "z-bb.edn")
                (bumped "1.9.0" "catalogue-version" "a-catalogue.edn")])]
        (is (= ["a-catalogue.edn" "z-bb.edn"] (map :file (:offenders r))))))

    (testing "the real repository is discovered, not just the fixture"
      ;; Without this the gate could pass by finding nothing at all.
      (is (<= 20 (count (check-versions/version-sources)))))

    (testing "a stale version planted in documentation is reported"
      ;; BOU-317. This is the BOU-313 defect as a fixture: the installation
      ;; page pinned 1.0.1-alpha-42 for 43 releases while every run stayed
      ;; green, because the gate read source only.
      (let [findings (check-versions/doc-version-findings
                      "docs/modules/getting-started/pages/installation.adoc"
                      "{:deps {com.wagoe/wagoe-core {:mvn/version \"1.0.1-alpha-42\"}}}\n")]
        (is (= [{:file    "docs/modules/getting-started/pages/installation.adoc"
                 :line    1
                 :version "1.0.1-alpha-42"
                 :what    "com.wagoe pin"
                 :excerpt "com.wagoe/wagoe-core {:mvn/version \"1.0.1-alpha-42\""}]
               findings))
        (is (seq (check-versions/disagreements
                  (conj (vec findings) (bumped "1.0.0-beta-5" "build.clj" "libs/core/build.clj"))
                  "1.0.0-beta-5")))))

    (testing "documentation is actually discovered, not an empty file list"
      ;; The BOU-250 shape again, for the half of the surface just added.
      (is (<= 10 (count (check-versions/doc-sources)))
          "expected the documented com.wagoe pins, so a passing run means something"))

    (testing "a wholly stale documentation set cannot outvote the source"
      ;; The majority rule inverts when a whole category is missed: three stale
      ;; docs against one correct build.clj would name the build.clj as the
      ;; offender. The version the code declares is the version.
      (let [r (check-versions/disagreements
               [(bumped "1.0.0-beta-5" "build.clj" "libs/core/build.clj")
                (bumped "1.0.1-alpha-42" "com.wagoe pin" "README.md")
                (bumped "1.0.1-alpha-42" "com.wagoe pin" "installation.adoc")
                (bumped "1.0.1-alpha-42" "com.wagoe pin" "index.adoc")]
               "1.0.0-beta-5")]
        (is (= "1.0.0-beta-5" (:consensus r)))
        (is (= ["README.md" "index.adoc" "installation.adoc"] (map :file (:offenders r))))))

    (testing "every version-bearing kind is actually scanned"
      ;; The first version of this gate read one key from the module catalogue
      ;; and ignored the other 24 — :cli-version and a per-module :version for
      ;; each addable module, which is what `wagoe add` pins. It could pass
      ;; while the CLI emitted a stale dependency, which is the failure the
      ;; gate exists for. Asserting the kinds, not a total, so adding a module
      ;; does not need this number changed.
      (let [kinds (set (map :what (check-versions/version-sources)))]
        (doseq [k ["build.clj" "generated-project pin" "com.wagoe pin"
                   ":catalogue-version" ":cli-version" ":version"]]
          (is (contains? kinds k) (str k " is not scanned by version-sources")))))

    (testing "the catalogue's per-module versions are all covered, not just one"
      (let [n (count (filter #(= ":version" (:what %)) (check-versions/version-sources)))]
        (is (<= 20 n) (str "only " n " per-module :version entries scanned"))))))

;; =============================================================================
;; check-links and test:changed (BOU-1024)
;; =============================================================================

(deftest ^:unit links-gate-fires-test
  (let [d (temp-dir "links" 1)
        f (io/file d "AGENTS.md")]
    (try
      (spit f "[ok](AGENTS.md) [gone](missing.md)")
      (is (= ["missing.md"] (map :link (:broken (#'dev/check-file f)))))
      (finally (delete-tree! d)))))

(deftest ^:unit tests-gate-fires-test
  (let [cmds (fn [libs] (map :cmd (test-all/changed-surfaces libs {"user" "user" "core" "core"})))]
    (testing "a changed library runs its suite with :app, the other suites' :security tests and :tools"
      (is (= [["clojure" "-M:test:test/all" ":app" ":user"]
              ["clojure" "-M:test:test/all" "--focus-meta" ":security" "--skip" ":app" "--skip" ":user"]
              ["bb" "test:tools"]]
             (cmds #{"user"}))))
    (testing "a standalone library runs its own surfaces"
      (is (= [["bb" "test:tools"] ["bb" "test:agents"]] (drop 2 (cmds #{"tools"})))))
    (testing "a library with no suite still runs :app and :security"
      (is (= ["clojure" "-M:test:test/all" ":app"] (first (cmds #{"e2e"}))))
      (is (= 3 (count (cmds #{"e2e"})))))
    (testing "when every suite runs, its :security tests ran with it"
      (is (= [["clojure" "-M:test:test/all" ":app" ":core" ":user"] ["bb" "test:tools"]] (cmds #{"user" "core"}))))))

(deftest ^:unit css-gate-fires-test
  (let [result (atom nil)
        run    (fn [exits present]
                 (with-out-str
                   (reset! result (check/css-exit #(get exits (first %&) 0) (constantly present)))))]
    (testing "a failed build fails"
      (run {"npm" 1} true)
      (is (= 1 @result)))
    (testing "bundles that differ from the commit fail"
      (run {"git" 1} true)
      (is (= 1 @result)))
    (testing "a hand-kept asset gone from the commit fails"
      (run {} false)
      (is (= 1 @result)))
    (testing "a clean rebuild passes"
      (run {} true)
      (is (= 0 @result)))))

(def gates-without-firing-tests
  "Gates that cannot yet be proven to fire, each with the reason.

   Kept as the honest place for a gate that arrives without a seam: the
   alternative is quietly leaving it out of both lists, which the test below
   forbids. An entry here is a to-do, not an exemption."
  {:admin (str "Its rules run on the JVM against a migrated H2, out of reach of this bb suite; "
               "wagoe.admin.core.lint-test proves each one fires and "
               "wagoe.admin.shell.check-test runs the facts on the real config (BOU-905).")})

(deftest ^:unit every-gate-is-accounted-for-test
  (let [declared (set (map :id check/all-checks))
        covered  (into gates-with-firing-tests (keys gates-without-firing-tests))]

    (testing "every gate in all-checks is either proven or explicitly listed as unproven"
      (is (empty? (remove covered declared))
          (str "Gate(s) added to all-checks with no firing test and no entry in "
               "gates-without-firing-tests: " (pr-str (remove covered declared))
               ". Add a test above, or record why it cannot be tested yet.")))

    (testing "the unproven list does not name gates that no longer exist"
      (is (empty? (remove declared covered))
          (str "Stale entries: " (pr-str (remove declared covered)))))

    (testing "the two lists are disjoint"
      (is (empty? (filter gates-with-firing-tests (keys gates-without-firing-tests)))))

    (testing "every unproven gate carries a reason"
      (doseq [[gate reason] gates-without-firing-tests]
        (is (and (string? reason) (not (str/blank? reason)))
            (str gate " must say why it cannot be proven to fire"))))))
