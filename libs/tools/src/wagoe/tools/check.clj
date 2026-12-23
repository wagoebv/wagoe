#!/usr/bin/env bb
;; libs/tools/src/wagoe/tools/check.clj
;;
;; Unified Quality Check — aggregates all quality checks into one command.
;;
;; Usage (via bb.edn task):
;;   bb check                      # Every check: the gate before a PR
;;   bb check --quick              # Run only FC/IS and dependency checks
;;   bb check --gates              # Every check except the test rows
;;   bb check --fix                # Pass --fix to kondo linter
;;   bb check --ci                 # Accepted, no effect
;;   bb check --help               # Print usage

(ns wagoe.tools.check
  (:require [wagoe.tools.ansi :refer [bold green red dim]]
            [babashka.process :as process]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wagoe.tools.test-all :as test-all]))

;; =============================================================================
;; Check definitions
;; =============================================================================

(defn lib-lint-paths
  "Enumerate the existing libs/<lib>/src and libs/<lib>/test directories as
   concrete paths. babashka.process/shell tokenizes but does not invoke a
   system shell, so an unexpanded glob like \"libs/*/src\" would reach clj-kondo
   verbatim and fail with \"file does not exist\". Expanding here guarantees only
   real paths are passed. Returns src paths first, then test paths (sorted)."
  []
  (let [libs-dir (io/file "libs")]
    (when (.isDirectory libs-dir)
      (let [libs (->> (.listFiles libs-dir)
                      (filter #(.isDirectory ^java.io.File %))
                      (sort-by #(.getName ^java.io.File %)))
            sub-dirs (fn [sub]
                       (->> libs
                            (map #(io/file % sub))
                            (filter #(.isDirectory ^java.io.File %))
                            (map #(.getPath ^java.io.File %))))]
        (into (vec (sub-dirs "src")) (sub-dirs "test"))))))

(def ^:private top-level-lint-paths
  "Non-lib source roots to lint. CI lints through this list too, via
   `bb check --gates`.

   `dev` and `scripts` are not optional extras. Leaving them out made this
   check lint *less* than CI: a var defined in dev/ looked unresolved from a
   test that uses it, so `bb check` reported a warning CI did not — and, worse,
   a genuine error in dev/, scripts/ or examples/ would pass locally and only
   surface in CI. ci.yml's own comment records that this exact gap once hid a
   dev/ arity error."
  ["src" "test" "dev" "scripts" "examples/todo/src" "examples/stores/src" "examples/stores/test"])

(defn linting-cmd
  "Build the clj-kondo lint command with concrete, existing source paths."
  []
  (into (into ["clojure" "-M:clj-kondo" "--lint"]
              (filter #(.exists (io/file %)) top-level-lint-paths))
        (lib-lint-paths)))

(defn lint
  "Run `linting-cmd` and exit with its status. The pre-commit hook calls this
   rather than its own clj-kondo line, so it cannot pass what `bb check`
   fails (BOU-572)."
  []
  (System/exit (:exit (process/shell {:continue true} (str/join " " (linting-cmd))))))

(def ^:private ui-public "libs/ui-style/resources/public")

(def ^:private hand-kept-assets
  "Committed assets the CSS build does not produce, so a diff cannot see them go."
  ["js/theme.js" "js/htmx.min.js"])

(defn css-exit
  "Exit status of the CSS row, running commands through `sh`. Diffs against
   HEAD so a staged but uncommitted rebuild still fails."
  [sh exists?]
  (cond (pos? (sh "npm" "run" "build:css")) 1
        (pos? (sh "git" "diff" "--exit-code" "HEAD" "--" ui-public))
        (do (println (red "The rebuilt CSS differs from the commit: commit the rebuilt bundles.")) 1)
        :else (let [gone (remove #(exists? (str ui-public "/" %)) hand-kept-assets)]
                (doseq [f gone] (println (red (str "missing: " ui-public "/" f))))
                (if (seq gone) 1 0))))

(defn css
  "Rebuild the CSS and fail when the committed bundles differ from it.
   Tailwind scans the Clojure sources for class names, so any code change can
   change the bundle; this failed 2 of 30 red CI runs (BOU-1023)."
  []
  (System/exit (css-exit #(:exit (apply process/shell {:continue true} %&))
                         #(.exists (io/file %)))))

(def all-checks
  [{:id    :fcis
    :scope :any
    :label "FC/IS boundaries"
    :cmd   ["bb" "check:fcis"]}
   ;; Secrets shown in the admin, dead admin files, fields that are no column
   ;; (BOU-905). Starts a JVM that migrates an in-memory H2: about 10 seconds.
   {:id    :admin
    :scope :any
    :label "Admin entity configs"
    :task  "check:admin"
    :cmd   ["bb" "check:admin"]}
   ;; :monorepo, because check-deps walks libs/* and nothing else. A generated
   ;; project has no libs/, so this reported "0 libraries scanned, 0 violations"
   ;; — a green row in `bb check` for a check that cannot fire, which is the
   ;; shape BOU-250 was about (BOU-325).
   {:id    :deps
    :scope :monorepo
    :label "Dependency direction"
    :cmd   ["bb" "check:deps"]}
   {:id    :ports
    :scope :any
    :label "Ports / hexagonal"
    :cmd   ["bb" "check:ports"]}
   ;; Permission descriptions were English in a Dutch admin: a label was a
   ;; string the UI could not translate (BOU-1155). :monorepo because it reads
   ;; libs/*; an app's own permissions may stay plain strings.
   {:id    :permission-labels
    :scope :monorepo
    :label "Permissions labelled in every locale"
    :cmd   ["bb" "check:permission-labels"]}
   {:id    :placeholder-tests
    :scope :any
    :label "Placeholder tests"
    :cmd   ["bb" "check:placeholder-tests"]}
   {:id    :test-meta
    :scope :any
    :label "Deftest metadata placement"
    :cmd   ["bb" "check:test-meta"]}
   {:id    :test-tags
    :scope :any
    :label "Deftest pyramid tags"
    :cmd   ["bb" "check:test-tags"]}
   {:id    :skills
    :scope :monorepo
    :label "Names in our skills and agents"
    :cmd   ["bb" "check:skills"]}
   {:id    :hygiene
    :scope :any
    :label "Repo hygiene (no backup files)"
    :cmd   ["bb" "check:hygiene"]}
   ;; Documented library counts and publishing claims, locked to
   ;; wagoe.tools.deploy/all-libs. Added because a single review pass found the
   ;; count written five different ways and `libs/tools` called unpublished in
   ;; six places while it was on Clojars — drift a human sweep took three
   ;; attempts to clear (PR #351).
   {:id    :doc-counts
    :scope :monorepo
    :label "Documented library counts"
    :cmd   ["bb" "check:doc-counts"]}
   {:id    :versions
    :scope :monorepo
    :label "Suite version consistency"
    :cmd   ["bb" "check:versions"]}
   ;; :monorepo, because the locations it reads — the root and dev Dockerfiles,
   ;; the CI action, the installer — are this repository's. A generated project
   ;; gets the baseline through the template Dockerfile, which is checked here.
   {:id    :jdk
    :scope :monorepo
    :label "JDK baseline"
    :cmd   ["bb" "check:jdk"]}
   ;; :monorepo, because it compares two pages of this repository's own docs.
   ;; Three roadmaps disagreed at once — the public one listed four shipped
   ;; things as future work and called the module graph cyclic (BOU-434).
   {:id    :roadmap
    :scope :monorepo
    :label "One roadmap, agreeing with the code"
    :cmd   ["bb" "check:roadmap"]}
   ;; Thirty PRs merged in eleven days without one CHANGELOG entry between
   ;; them, including a new library, a removed config key and a change to the
   ;; order jobs are dispatched in. :monorepo because a generated project keeps
   ;; its own changelog, if any, on its own terms.
   {:id    :changelog
    :scope :monorepo
    :label "Changelog covers source and deprecations"
    :cmd   ["bb" "check:changelog"]}
   ;; Eight stable protocols gained twenty methods between 1.0.1 and the 1.1
   ;; branch with no breaking entry; callers kept working, so nothing noticed,
   ;; and an application's own defrecord would have failed at runtime.
   ;; :monorepo because it compares against the framework's release tags.
   {:id    :ports-diff
    :scope :monorepo
    :label "Stable ports match the last release"
    :cmd   ["bb" "check:ports-diff"]}
   ;; "Stable" was a word in the catalogue that nothing checked (BOU-888).
   {:id    :tier
    :scope :monorepo
    :label "Stable libraries meet the checklist"
    :cmd   ["bb" "check:tier"]}
   ;; "30 independently publishable libraries" was documented and never
   ;; checked. The CI matrix job compiles each library against its own
   ;; deps.edn; this catches what a compile cannot see, which turned out to be
   ;; the part that matters — 30 of 31 compile clean, `realtime` among them,
   ;; while realtime's require sits in a try/catch that swallows the failure
   ;; (BOU-304). :monorepo because a generated project has no libs/ to isolate.
   {:id    :isolation
    :scope :monorepo
    :label "Libraries declare what they load"
    :cmd   ["bb" "check:isolation"]}
   ;; ADR-022 required a :type on every thrown ex-info in April and nothing
   ;; checked it; 59 shell throws had none by August. ADR-036 added the return
   ;; shapes. :monorepo because the allowlist is this repository's burn-down
   ;; list — a generated project has no such history (BOU-323).
   {:id    :error-shape
    :scope :monorepo
    :label "Errors carry their shape"
    :cmd   ["bb" "check:error-shape"]}
   {:id    :agents
    :scope :monorepo
    :label "AGENTS.md drift"
    :cmd   ["bb" "check:agents"]}
   {:id    :poms
    :scope :monorepo
    :label "POM dependency completeness"
    :cmd   ["bb" "check:poms"]}
   ;; Reads branch protection via `gh`, so it needs an admin-scoped token and
   ;; skips cleanly without one. :monorepo because a generated project has no
   ;; wagoebv/wagoe to reconcile against.
   {:id    :branch-protection
    :scope :monorepo
    :label "Branch protection vs CI job names"
    :cmd   ["bb" "check:branch-protection"]}
   {:id    :no-boundary
    :scope :monorepo
    :label "Rename gate (no residual boundary tokens)"
    :cmd   ["bb" "check:no-boundary"]}
   ;; Fails only on a documented command naming a deps.edn alias that does not
   ;; exist; broken links and unknown namespaces are reported but do not fail.
   ;; Added because CI was the only place this ran, so a dead alias survived
   ;; every local `bb check` (BOU-257).
   {:id    :docs-lint
    :scope :monorepo
    :label "Docs drift (real aliases, no tracker ids)"
    :cmd   ["bb" "docs:lint"]}
   {:id    :links
    :scope :any
    :label "AGENTS and docs links"
    :cmd   ["bb" "check-links"]}
   {:id    :linting
    :scope :any
    :label "Linting"
    :cmd   (linting-cmd)}
   ;; --ci is not optional here. `bb doctor` prints its ✗ lines and exits 0;
   ;; only --ci makes it exit non-zero. Without it this row reported ✓ for a
   ;; config.edn that did not even parse, so the gate had never failed for any
   ;; config, valid or not (BOU-270). Every other checker in this registry exits
   ;; 1 on violations unconditionally — doctor is the one that needs the flag.
   {:id    :doctor
    :scope :any
    :label "Config doctor"
    :cmd   ["bb" "doctor" "--ci"]}
   ;; :test rows make `bb check` the gate before a PR: what CI would fail, found
   ;; before the push (BOU-1024). `--gates` leaves them out.
   {:id    :css
    :scope :monorepo
    :kind  :test
    :label "Compiled CSS matches its sources"
    :cmd   ["bb" "check:css"]}
   {:id    :tests
    :scope :monorepo
    :kind  :test
    :label "Tests: changed libraries, :app, :security"
    :cmd   ["bb" "test:changed"]}])

(def quick-check-ids
  "Check IDs included in --quick mode."
  #{:fcis :deps :ports})

(defn framework-repo?
  "True when running inside the Wagoe monorepo rather than a generated project.

   These checks only mean something here: doc-counts and poms compare against
   wagoe.tools.deploy/all-libs, agents diffs the agents knowledge base,
   no-boundary is a rename gate for this repo's own history, docs:lint runs from
   the dev/ path, and deps walks libs/*, which a generated project does not
   have (BOU-325). The others — versions, changelog, isolation, error-shape,
   branch-protection — are about this repository's own release history. Generated projects define none of those bb tasks, so
   `bb check` used to invoke them, bb exited 1 on \"File does not exist\", and
   run-check reported them as violations the user could not act on (BOU-264).

   Keyed on deploy.clj because that is the file the framework-only checks are
   ultimately about — the registry of published libraries."
  []
  (.exists (io/file "libs/tools/src/wagoe/tools/deploy.clj")))

(defn applicable-checks
  "The checks to run, given whether this is the framework repo and the tasks
   the project's bb.edn defines. Returns [to-run skipped] so the caller can
   name what it left out — a silently shorter list reads as a clean run.

   A row with a :task runs only where bb.edn defines it: a project generated
   before the task existed would otherwise fail on it (BOU-905)."
  ([checks framework?] (applicable-checks checks framework? nil))
  ([checks framework? tasks]
   (if framework?
     [checks []]
     (let [runs? #(and (= :any (:scope %))
                       (or (nil? (:task %)) (nil? tasks) (contains? tasks (:task %))))]
       [(filter runs? checks) (remove runs? checks)]))))

(defn project-tasks
  "The task names this project's bb.edn defines, or nil when it cannot tell."
  []
  (let [f (io/file "bb.edn")]
    (when (.exists f)
      (try (set (map str (keys (:tasks (edn/read-string {:default (fn [_ v] v)} (slurp f))))))
           (catch Exception _ nil)))))

;; =============================================================================
;; Check execution
;; =============================================================================

(defn check-env
  "Extra env for a check row: the dev JWT_SECRET in the framework repo when none
   is set, since no dev config here sets one and the doctor row failed without it."
  [framework? jwt-secret]
  (when (and framework? (str/blank? jwt-secret))
    {"JWT_SECRET" test-all/dev-jwt-secret}))

(defn select-checks
  "The rows a run with `opts` selects from `checks`."
  [opts checks]
  (cond (:quick opts) (filter #(contains? quick-check-ids (:id %)) checks)
        (:gates opts) (remove #(= :test (:kind %)) checks)
        :else         checks))

(defn- run-check
  "Run a single check subprocess. Returns a result map with :id, :label, :exit, :duration-ms, and :output."
  [{:keys [id label cmd kind]} opts]
  (let [cmd (if (and (= id :linting) (:fix opts))
              (conj (vec cmd) "--fix")
              cmd)
        start   (System/currentTimeMillis)
        stream? (= :test kind)
        ;; Test rows run for minutes; stream them rather than sit silent.
        result  (process/shell (cond-> {:continue  true
                                        :extra-env (check-env (framework-repo?) (System/getenv "JWT_SECRET"))}
                                 (not stream?) (assoc :out :string :err :string))
                               (str/join " " cmd))
        end     (System/currentTimeMillis)]
    {:id          id
     :label       label
     :exit        (:exit result)
     :duration-ms (- end start)
     :output      (if stream? "" (str (:out result) (:err result)))}))

(defn- format-duration
  "Format milliseconds as seconds with one decimal place."
  [ms]
  (format "%.1fs" (/ ms 1000.0)))

(defn- print-check-result
  "Print the result of a single check as it completes."
  [{:keys [label exit duration-ms output]}]
  (let [icon     (if (zero? exit) (green "✓") (red "✗"))
        duration (format-duration duration-ms)
        padded   (format "%-22s" label)]
    (println (str icon " " padded " (" duration ")"))
    (when (not (zero? exit))
      (let [lines    (str/split-lines (str/trim output))
            ;; The last few lines locally; all of them in CI, where this is
            ;; the only log of a gate that now shares one step with the rest.
            summary  (cond->> (remove str/blank? lines)
                       (str/blank? (System/getenv "CI")) (take-last 10))]
        (doseq [line summary]
          (println (dim (str "  " line))))))))

;; =============================================================================
;; Argument parsing
;; =============================================================================

(defn- parse-args [args]
  (loop [[flag & more :as remaining] args
         opts {:quick false :gates false :fix false :ci false}]
    (cond
      (empty? remaining) opts
      (or (= flag "--help") (= flag "-h")) (assoc opts :help true)
      (= flag "--quick") (recur more (assoc opts :quick true))
      (= flag "--gates") (recur more (assoc opts :gates true))
      (= flag "--fix")   (recur more (assoc opts :fix true))
      (= flag "--ci")    (recur more (assoc opts :ci true))
      :else              (recur more opts))))

(defn- print-help []
  (println (bold "bb check") " — Unified quality check for Wagoe")
  (println)
  (println "Usage:")
  (println "  bb check                 Run all quality checks")
  (println "  bb check --quick         Run the quick subset (fast)")
  (println "  bb check --gates         Every check except the test rows")
  (println "  bb check --fix           Pass --fix to kondo linter")
  (println "  bb check --ci            Accepted, no longer needed — a failure always exits non-zero")
  (println)
  ;; Listed from the registry, filtered the way `bb check` itself filters. The
  ;; hardcoded list included `deps`, which a generated project cannot run —
  ;; help that names commands the reader does not have is the surface BOU-325
  ;; is about.
  (println "Checks:")
  (doseq [{:keys [id label]} (first (applicable-checks all-checks (framework-repo?)))]
    (println (format "  %-18s %s" (name id) label))))

;; =============================================================================
;; Main entry point
;; =============================================================================

(defn -main [& args]
  (let [opts (parse-args args)]
    (when (:help opts)
      (print-help)
      (System/exit 0))
    (let [selected (select-checks opts all-checks)
          [checks skipped] (applicable-checks selected (framework-repo?) (project-tasks))
          _       (do (println)
                      (println (bold "Wagoe Quality Check"))
                      (println (dim "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"))
                      (println))
          start   (System/currentTimeMillis)
          ;; The test rows come last and take minutes; after a red gate the run
          ;; has already failed, so skip them.
          results (reduce (fn [acc check]
                            (if (and (= :test (:kind check)) (some #(pos? (:exit %)) acc))
                              (do (println (dim (str "- " (:label check) " (skipped: a gate failed)")))
                                  acc)
                              (let [result (run-check check opts)]
                                (print-check-result result)
                                (conj acc result))))
                          []
                          checks)
          end     (System/currentTimeMillis)
          passed  (count (filter #(zero? (:exit %)) results))
          failed  (count (filter #(not (zero? (:exit %))) results))
          total   (format-duration (- end start))]
      (println)
      (println (str "Summary: " (green (str passed " passed"))
                    ", " (red (str failed " failed"))
                    " (" total " total)"
                    (when (pos? failed)
                      (str " — " (str/join ", " (keep #(when-not (zero? (:exit %)) (name (:id %))) results))))))
      ;; Name the skipped checks. A shorter list with no explanation is
      ;; indistinguishable from a clean run, which is how a gate stops being a
      ;; gate without anyone noticing.
      (when (seq skipped)
        (println)
        (println (dim (str "Skipped " (count skipped) " check(s): "
                           (str/join ", " (map (comp name :id) skipped)))))
        (println (dim "  Most check the Wagoe repository itself — its published"))
        (println (dim "  library set, AGENTS.md sync and rename history — not your project."))
        (doseq [{:keys [task]} skipped :when task]
          (println (dim (str "  " task " is not in your bb.edn: copy it from a newly generated project.")))))
      (println)
      ;; A failing gate exits non-zero, always. This used to be gated on --ci,
      ;; so `bb check` printed its ✗ lines and exited 0 — every `bb check && …`
      ;; and every script trusting the exit code sailed past a real failure
      ;; (BOU-495). --ci is still accepted so existing CI keeps working; it no
      ;; longer changes the outcome.
      (when (pos? failed)
        (System/exit 1)))))

;; Run when executed directly (not via bb.edn task)
(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
