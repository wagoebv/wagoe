#!/usr/bin/env bb
;; libs/tools/src/wagoe/tools/test_all.clj
;;
;; `bb test:all` — run EVERY test surface and fail if any of them fails.
;;
;; Why this exists: `clojure -M:test` is not the whole suite. It runs the
;; kaocha suites declared in tests.edn, which covers libs/<lib> that sit on the
;; app classpath — but wagoe-cli, wagoe-mcp and libs/tools are standalone
;; (their own deps.edn + :test alias) and are invisible to it. During the Wagoe
;; rename that hid real failures three times: 8 in wagoe-mcp, 1 in wagoe-cli,
;; and 5 in tools, including a silently-broken FC/IS gate. Each was found only
;; by remembering to run an extra command.
;;
;; A green `clojure -M:test` therefore does NOT mean the codebase is
;; green. `bb test:all` is the command that does mean that.
;;
;; Usage:
;;   bb test:all              # every surface
;;   bb test:all --list       # show the surfaces without running them

(ns wagoe.tools.test-all
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [wagoe.tools.ansi :refer [bold green red yellow dim]]
            [wagoe.tools.ci-changes :as ci-changes]
            [wagoe.tools.test-services :as test-services])
  (:import [java.util.concurrent ExecutorService Executors]))

;; =============================================================================
;; Surfaces
;; =============================================================================
;;
;; Every surface shells out, so adding one is a data change rather than new
;; control flow. `:dir` is relative to the repo root.
;;
;; NOTE none of these enumerate namespaces. The standalone libs run kaocha,
;; which discovers test/ itself; tools and agents discover from disk. That is
;; deliberate — `bb test:wagoe-cli` used to hardcode a namespace list and had
;; already drifted, silently skipping wagoe.cli.agents-update-test. A runner
;; whose coverage depends on someone remembering to extend a list is the exact
;; failure this task exists to remove (BOU-250).

(def main-suite-aliases
  "Aliases the root suite needs, as one `-M:...` argument.

   `:test/all` composes the heavy dependencies that moved out of `:test` so the
   27 per-library CI jobs stop resolving ~106 MB they never use (BOU-260). It is
   the same alias AGENTS.md documents for a full local run — one definition
   rather than a list assembled here that could drift from it.

   It includes the macOS PostgreSQL binary, which is right for a local run and
   wrong for CI. CI never uses this: its jobs request `:test/pg`, `:test/otel`
   or `:test/http` individually."
  "-M:test:test/all")

(def surfaces
  [{:id    :main
    :label "main suite (tests.edn — all app-classpath libs)"
    :dir   "."
    :cmd   ["clojure" main-suite-aliases]}
   {:id    :tools
    :label "wagoe-tools unit tests"
    :dir   "."
    ;; Not known to be safe beside other tests, so it runs after them.
    :alone? true
    :cmd   ["bb" "test:tools"]}
   {:id    :agents
    :label "AGENTS.md generator tests"
    :dir   "."
    :cmd   ["bb" "test:agents"]}
   {:id    :config
    :label "config (standalone lib)"
    :dir   "libs/config"
    :cmd   ["clojure" "-M:test"]}
   {:id    :wagoe-cli
    :label "wagoe-cli (standalone lib)"
    :dir   "libs/wagoe-cli"
    :cmd   ["clojure" "-M:test"]}
   {:id    :wagoe-mcp
    :label "wagoe-mcp (standalone lib)"
    :dir   "libs/wagoe-mcp"
    :cmd   ["clojure" "-M:test"]}])

(def ^:private main-groups
  "Suites of tests.edn that take about equally long together. `split-main` puts
   every suite not named here in one more group, so a new one always runs.
   Groups share Redis and MySQL: a test that flushes a Redis database needs one
   no other suite uses (realtime 12, jobs 13 and 14, cache 15)."
  [["app"]
   ["user" "test" "scaffolder" "ai" "tenant"]
   ["events" "cache" "jobs"]])

(defn split-main
  "One surface per group of `suites`, the ids in tests.edn, to run side by side."
  [suites]
  (let [named (set (flatten main-groups))]
    (for [group (conj main-groups (vec (remove named suites)))
          :let  [ids (filter (set suites) group)]
          :when (seq ids)]
      {:id    (keyword (str "main-" (first ids)))
       :label (str "main suite: " (str/join " " (take 3 ids))
                   (when (< 3 (count ids)) (str " and " (- (count ids) 3) " more")))
       :dir   "."
       :cmd   (into ["clojure" main-suite-aliases] (map #(str ":" %)) ids)})))

(defn- tests-edn-suites []
  (:tests (edn/read-string {:default (fn [_ v] v)} (slurp "tests.edn"))))

(defn- surfaces-for
  "What `bb test:all` runs with `n` JVMs: `surfaces`, the main suite split when
   there is more than one."
  [n]
  (if (= 1 n)
    surfaces
    (into (vec (split-main (map (comp name :id) (tests-edn-suites))))
          (remove (comp #{:main} :id))
          surfaces)))

;; Surfaces deliberately NOT run here, recorded so their absence is a decision
;; rather than an oversight — silence about what is skipped is how a runner
;; comes to look more complete than it is.
(def excluded
  [{:id     :e2e
    :label  "e2e (Playwright)"
    :reason (str "needs Chromium installed — `clojure -M:e2e -e \"(.exit "
                 "(com.microsoft.playwright.CLI/main (into-array String "
                 "[\\\"install\\\" \\\"chromium\\\"])))\"` fetches ~90MB. "
                 "Run it with `bb e2e`, which starts a server on :3100 and tears "
                 "it down. CI runs it on every pull request and a red test blocks "
                 "the merge (BOU-297).")}])

;; =============================================================================
;; Environment
;; =============================================================================

;; The suite refuses to boot :wagoe/auth-service with a short secret, and the
;; value AGENTS.md used to document was 27 characters — so the documented
;; command aborted before running a single test. Supply a valid default rather
;; than making every caller remember.
(def dev-jwt-secret "dev-secret-at-least-32-characters-long")

(defn- test-env []
  (cond-> {"WAG_ENV" "test"}
    (str/blank? (System/getenv "JWT_SECRET"))
    (assoc "JWT_SECRET" dev-jwt-secret)))

;; =============================================================================
;; Running
;; =============================================================================

(defn- print-failure
  "Name what exited non-zero, and with what. A surface can fail without a
   failing test — an error in a fixture, a namespace that will not load — and
   \"FAIL main suite\" alone sent me looking for a failing test that was not
   there. It was `1 errors, 0 failures`, which reads as green if you grep for
   failures (BOU-377)."
  [{:keys [cmd exit out]}]
  (when-not (zero? exit)
    (when out (println out))
    (println (red (format "   %s exited %d — look for `errors` as well as `failures` above"
                          (str/join " " cmd) exit)))))

(def ^:private running
  "The processes to stop with us; nil once we are stopping."
  (atom #{}))

(def ^:private stop-children-on-exit
  (delay (.addShutdownHook (Runtime/getRuntime)
                           (Thread. (fn []
                                      (locking running
                                        (run! process/destroy-tree @running)
                                        (reset! running nil)))))))

(defn- start
  "Start `cmd`, or return nil when we are stopping. Shares a lock with the
   shutdown hook: after Ctrl-C a free thread still takes the next surface, and
   nothing would stop that one."
  [cmd opts]
  @stop-children-on-exit
  (locking running
    (when @running
      (let [child (process/process cmd opts)]
        (swap! running conj child)
        child))))

(defn- execute
  "Run one surface with `opts` for the process. Returns it with :exit,
   :duration-ms and, when `opts` captures it, :out. One that can't start is a
   failed one."
  [{:keys [dir cmd] :as surface} opts]
  (let [started (System/currentTimeMillis)
        result  (try
                  (if-let [child (start cmd (merge {:dir dir :extra-env (test-env)} opts))]
                    (let [result @child]
                      (locking running (when @running (swap! running disj child)))
                      result)
                    {:exit 130})
                  (catch Exception e
                    {:exit 1 :out (ex-message e)}))]
    (assoc surface
           :exit (:exit result)
           ;; A stream when the output went to the screen.
           :out (when (string? (:out result)) (:out result))
           :duration-ms (- (System/currentTimeMillis) started))))

(defn- run-surface
  "Run one surface, streaming its output."
  [{:keys [label dir cmd] :as surface}]
  (println)
  (println (bold (str "── " label)))
  (println (dim (str "   " (str/join " " cmd) (when-not (= "." dir) (str "   (in " dir ")")))))
  (doto (execute surface {:inherit true}) print-failure))

(defn- memory-gb
  "This machine's memory, or nil when it can't be read."
  []
  (try
    (if (fs/exists? "/proc/meminfo")
      (quot (parse-long (second (re-find #"MemTotal:\s+(\d+)" (slurp "/proc/meminfo")))) 1048576)
      (quot (parse-long (str/trim (:out (process/shell {:out :string :err :string} "sysctl -n hw.memsize"))))
            1073741824))
    (catch Exception _ nil)))

(defn main-jvms
  "How many JVMs run side by side: two cores and 4 GB each, at most one per
   group of the main suite. `override` is WAGOE_TEST_JVMS."
  [cores gb override]
  (or (some-> override parse-long (max 1))
      (max 1 (min (inc (count main-groups)) (quot cores 2) (if gb (quot gb 4) cores)))))

(defn- jvms []
  (main-jvms (.availableProcessors (Runtime/getRuntime)) (memory-gb) (System/getenv "WAGOE_TEST_JVMS")))

(defn run-side-by-side
  "Run `surfaces`, at most `n` at once. Their output would mix, so each prints
   when it is done: its counts when green, everything when red."
  [n surfaces]
  (println)
  (println (bold (str "Up to " n " side by side; each prints when it is done")))
  (println (dim "   WAGOE_TEST_JVMS=1 runs them one by one and shows every test"))
  (let [printer (Object.)
        run     (bound-fn* (fn [surface]
                             (let [{:keys [label exit out duration-ms] :as result}
                                   (execute surface {:in :inherit :out :string :err :out})]
                               (locking printer
                                 (println)
                                 (println (bold (str "── " label)) (dim (format "%.1fs" (/ duration-ms 1000.0))))
                                 (when (zero? exit)
                                   (println (or (last (re-seq #".*\d+ tests, .*" out)) out)))
                                 (print-failure result)
                                 (flush))
                               (dissoc result :out))))
        pool    (Executors/newFixedThreadPool n)]
    (try
      (mapv deref (.invokeAll ^ExecutorService pool (mapv #(fn [] (run %)) surfaces)))
      (finally (.shutdown ^ExecutorService pool)))))

(defn run-all
  "Run `all`, `n` at once but for those that must run :alone?."
  [n all]
  (if (= 1 n)
    (mapv run-surface all)
    (into (run-side-by-side n (remove :alone? all))
          (map run-surface)
          (filter :alone? all))))

(defn- report [results]
  (println)
  (println (bold "Test surfaces"))
  (println)
  (doseq [{:keys [label exit duration-ms]} results]
    (println (format "  %s %-52s %5.1fs"
                     (if (zero? exit) (green "pass") (red "FAIL"))
                     label
                     (/ duration-ms 1000.0))))
  (doseq [{:keys [label reason]} excluded]
    (println (format "  %s %-52s %s" (yellow "skip") label (dim reason))))
  (println)
  (let [failed (remove (comp zero? :exit) results)]
    (if (seq failed)
      (do
        (println (red (format "%d of %d surface(s) failed: %s"
                              (count failed) (count results)
                              (str/join ", " (map (comp name :id) failed)))))
        ;; Repeated here because the preflight scrolled past minutes ago, and
        ;; this is the line someone reads.
        (when-let [absent (seq (test-services/missing))]
          (println (yellow (format "  %s not reachable — some of those failures are the sweeps refusing to compare fewer adapters. `bb test:services up`"
                                   (str/join ", " (map (comp name :id) absent)))))))
      (println (green (format "All %d surfaces passed." (count results)))))
    (count failed)))

(defn- print-list []
  (println (bold "Surfaces `bb test:all` runs:"))
  (doseq [{:keys [label dir cmd]} (surfaces-for (jvms))]
    (println (format "  %-52s %s%s" label (str/join " " cmd)
                     (if (= "." dir) "" (str "   (in " dir ")")))))
  (println)
  (println (bold "Deliberately excluded:"))
  (doseq [{:keys [label reason]} excluded]
    (println (format "  %-52s %s" label reason)))
  (println)
  (println (bold "Backing services the adapter sweeps need:"))
  (doseq [{:keys [id host port needed-by]} test-services/services]
    (println (format "  %-52s %s   %s" (str host ":" port " (" (name id) ")")
                     "bb test:services up"
                     (dim (str/join ", " needed-by))))))

(defn- lib-suites
  "{lib suite-id} for each tests.edn suite that tests libs/<lib>/test."
  []
  (into {} (for [{:keys [id test-paths]} (tests-edn-suites)
                 path test-paths
                 :let [lib (second (re-find #"^libs/([^/]+)/test$" path))]
                 :when lib]
             [lib (name id)])))

(def ^:private standalone
  "Library → the surfaces its change runs, for libraries outside tests.edn."
  {"tools" #{:tools :agents} "config" #{:config} "wagoe-cli" #{:wagoe-cli} "wagoe-mcp" #{:wagoe-mcp}})

(defn changed-surfaces
  "What `bb check` runs for `libs`, the libraries a diff touches: their suites
   plus :app, the :security tests of every other suite, :tools, and any
   standalone surface they own. The app and security suites caught 5 of 12 real
   CI failures (BOU-1023). :tools holds repo-wide gates that read every
   library's source, so it runs whatever changed (BOU-1130)."
  [libs lib-suites]
  (let [ids    (into #{:tools} (mapcat standalone) libs)
        run    (conj (set (keep lib-suites libs)) "app")
        suites (map #(str ":" %) (sort run))]
    (-> [{:id    :main
          :label "changed suites + :app"
          :dir   "."
          :cmd   (into ["clojure" main-suite-aliases] suites)}]
        ;; The main run already holds its suites' security tests.
        (cond-> (not= run (conj (set (vals lib-suites)) "app"))
          (conj {:id    :security
                 :label ":security tests of the other suites"
                 :dir   "."
                 :cmd   (into ["clojure" main-suite-aliases "--focus-meta" ":security"]
                              (mapcat #(vector "--skip" %))
                              suites)}))
        (into (filter (comp ids :id)) surfaces))))

(defn- git-lines [& args]
  (let [{:keys [exit out err]} (apply process/shell {:out :string :err :string :continue true} "git" args)]
    (when-not (zero? exit)
      (throw (ex-info (str "git " (str/join " " args) " failed: " err) {:type :internal-error})))
    (remove str/blank? (str/split-lines out))))

(defn- local-changes
  "Paths changed since the merge base with origin/<base>: commits, the working
   tree and untracked files, so a check before a commit sees the edit too."
  [base]
  (let [merge-base (first (git-lines "merge-base" (str "origin/" base) "HEAD"))]
    (distinct (concat (git-lines "diff" "--name-only" merge-base)
                      (git-lines "ls-files" "--others" "--exclude-standard")))))

(defn local-libs
  "Libraries whose suites `bb check` runs for `paths`, the ones changed; nil
   when no code changed. CI also runs the libraries that load them, and all of
   them for a change outside libs/: here that took 20 to 30 minutes (BOU-1025)."
  [paths]
  (when-not (or (empty? paths) (ci-changes/docs-only? paths))
    (into #{} (keep #(if (str/starts-with? % ".githooks/") "tools" (ci-changes/lib-of %))) paths)))

(defn changed-main
  "`bb test:changed [base-ref]`: the tests of what changed since
   origin/<base-ref>, default main."
  [& [base-ref]]
  (let [base (or base-ref "main")
        libs (local-libs (local-changes base))]
    (if (nil? libs)
      (println (dim (str "No code changed since origin/" base "; no tests to run.")))
      (do
        (println (bold (str "Testing what changed since origin/" base ": "))
                 (if (seq libs) (str/join " " (sort libs)) "no library, so :app and :security"))
        (test-services/print-preflight)
        (System/exit (if (pos? (report (mapv run-surface (changed-surfaces libs (lib-suites))))) 1 0))))))

(defn -main [& args]
  (if (some #{"--list"} args)
    (print-list)
    (do
      (println (bold "Running every test surface"))
      (println (dim "A green main suite alone does not cover wagoe-cli, wagoe-mcp or tools."))
      ;; Before anything runs, not after: the adapter sweeps fail on a count
      ;; four minutes in, and `expected 3, actual 2` does not look like an
      ;; absent container (BOU-419).
      (test-services/print-preflight)
      ;; Fail fast on a missing directory rather than reporting a confusing
      ;; non-zero exit from the shell.
      (doseq [{:keys [dir label]} surfaces]
        (when-not (fs/directory? dir)
          (println (red (str "surface directory missing for " label ": " dir)))
          (System/exit 2)))
      (let [n       (jvms)
            ;; Resolve the classpath once, not in every JVM at the same time.
            _       (process/shell "clojure" "-P" main-suite-aliases)
            results (run-all n (surfaces-for n))
            failed  (report results)]
        (System/exit (if (pos? failed) 1 0))))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
