(ns wagoe.tools.ci-changes-test
  "A docs-only pull request skips the code jobs, so `docs-only?` must never
   call a file docs-only that a code test reads (BOU-615)."
  (:require [babashka.fs :as fs]
            [clj-yaml.core :as yaml]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wagoe.tools.ci-changes :as sut]))

(deftest ^:unit docs-only-is-narrow
  (testing "ADRs and the root docs are docs-only"
    (is (sut/docs-only? ["dev-docs/adr/ADR-039-database-adapter-contract.adoc" "CHANGELOG.md"]))
    (is (sut/docs-only? ["README.md" "UPGRADING.md"]))
    (is (sut/docs-only? ["changes/BOU-1118.md"]) "a changelog fragment"))
  (testing "anything a code test reads, or any code, is not"
    (doseq [p ["AGENTS.md" "libs/workflow/README.md" "docs/modules/libraries/pages/workflow.adoc"
               "libs/core/src/wagoe/core/x.clj" ".github/workflows/ci.yml" "dev-docs/diagram.png"]]
      (is (not (sut/docs-only? ["CHANGELOG.md" p])) p)))
  (testing "an empty diff runs everything"
    (is (not (sut/docs-only? [])))))

(def ^:private mentions-read-elsewhere
  "Code tests naming a docs-only file without reading the root copy."
  {"libs/platform-sql/test/wagoe/platform/shell/database/migrations_test.clj"
   "writes a scratch README.md into a temp migrations dir"
   "libs/workflow/test/wagoe/workflow/shell/service_test.clj"
   "reads libs/workflow/README.md, relative to the library"
   "libs/wagoe-cli/test/wagoe/cli/new_test.clj"
   "checks CLAUDE.md in a generated project"
   "libs/storage/test/wagoe/storage/schema_test.clj"
   "reads libs/storage's READMEs, not the root one"
   "libs/storage/test/wagoe/storage/readme_test.clj"
   "checks the calls in libs/storage's READMEs resolve"})

(def ^:private docs-only-names
  #"dev-docs|(CHANGELOG|README|UPGRADING|CONTRIBUTING|BUILD|CLAUDE)\.md")

(deftest ^:unit no-code-test-reads-a-docs-only-file
  ;; Tools tests run on every PR, so only the others count. A new mention
  ;; fails here until someone decides whether the file stays docs-only.
  (let [root  (if (fs/exists? "libs/tools") "." "../..")
        files (for [dir  ["test" "e2e"]
                    :let [d (fs/path root dir)] :when (fs/exists? d)
                    f    (fs/glob d "**.clj")]
                f)
        libs  (for [lib  (fs/list-dir (fs/path root "libs"))
                    :when (not= "tools" (str (fs/file-name lib)))
                    sub  ["test" "test-pg"]
                    :let [d (fs/path lib sub)] :when (fs/exists? d)
                    f    (fs/glob d "**.clj")]
                f)
        found (for [f (concat files libs)
                    :let [rel (str/replace (str (fs/relativize root f)) #"^\./" "")]
                    :when (and (re-find docs-only-names (slurp (fs/file f)))
                               (not (contains? mentions-read-elsewhere rel)))]
                rel)]
    (is (seq libs) "found no library tests; the check below would pass vacuously")
    (is (empty? found) (str "code tests name a docs-only file: " (vec found)))))

(def ^:private graph
  {"core"   {:src #{}       :test #{}}
   "user"   {:src #{"core"} :test #{}}
   "admin"  {:src #{"user"} :test #{"geo"}}
   "geo"    {:src #{"core"} :test #{}}
   "search" {:src #{}       :test #{"admin"}}})

(deftest ^:unit libs-to-test-follows-what-a-test-run-loads
  (testing "a change runs the libraries whose tests load it, through :src"
    (is (= #{"core" "user" "admin" "geo" "search"} (sut/libs-to-test graph ["libs/core/src/x.clj"])))
    (is (= #{"user" "admin" "search"} (sut/libs-to-test graph ["libs/user/src/x.clj"]))))
  (testing "a test-only use is not followed further"
    (is (= #{"geo" "admin"} (sut/libs-to-test graph ["libs/geo/src/x.clj"]))))
  (testing "docs-only files do not widen the set"
    (is (= #{"geo" "admin"} (sut/libs-to-test graph ["libs/geo/src/x.clj" "CHANGELOG.md"]))))
  (testing "anything outside libs/, or an empty diff, runs every library"
    (doseq [paths [["libs/geo/src/x.clj" "deps.edn"] [".github/workflows/ci.yml"] []]]
      (is (= (set (keys graph)) (sut/libs-to-test graph paths)) (pr-str paths)))))

(defn- jobs [workflow] (:jobs (yaml/parse-string workflow)))

(deftest ^:unit gated-jobs-name-a-library
  (is (= {"test-geo" "geo"}
         (sut/gated-jobs (jobs "jobs:\n  test-geo:\n    if: contains(format(' {0} ', needs.changes.outputs.libs), ' geo ')\n  lint:\n    if: always()\n")
                         #{"geo"})))
  (is (thrown? clojure.lang.ExceptionInfo
               (sut/gated-jobs (jobs "jobs:\n  test-goe:\n    if: contains(format(' {0} ', needs.changes.outputs.libs), ' goe ')\n")
                               #{"geo"}))))

(def ^:private root (if (fs/exists? "libs/tools") "." "../.."))

(def ^:private repo-graph (delay (sut/dependency-graph root)))

(deftest ^:unit every-library-test-job-is-gated-on-its-own-library
  (let [graph @repo-graph
        gated (sut/gated-jobs (jobs (slurp (str root "/.github/workflows/ci.yml"))) (set (keys graph)))]
    (is (<= 30 (count gated)) "the per-library jobs lost their gate")
    (doseq [[job lib] gated]
      (is (#{(str "test-" lib) ({"test" "test-test-kit" "wagoe-mcp" "test-mcp"} lib)} job)
          (str job " is gated on " lib)))))

(deftest ^:unit platform-depends-on-platform-sql-not-the-reverse
  ;; platform-sql's namespaces and tests are `wagoe.platform.*` (BOU-934).
  (let [graph @repo-graph]
    (is (contains? (get-in graph ["platform" :src]) "platform-sql"))
    (is (not-any? #(contains? % "platform") (vals (get graph "platform-sql"))))
    (is (contains? (sut/libs-to-test graph ["libs/platform-sql/src/x.clj"]) "platform"))))

(deftest ^:unit platform-reaches-devtools-in-one-place
  ;; The ["platform" "devtools"] false edge rests on this: request capture,
  ;; dev-profile only, and skipped when devtools fails to load. A second use
  ;; makes the cut wrong; decide again whether it holds.
  (let [uses (for [f (fs/glob (fs/path root "libs/platform/src") "**.clj")
                   m (re-seq #"wagoe\.devtools\." (slurp (fs/file f)))]
               m)]
    (is (= 1 (count uses)))))

(deftest ^:unit pull-requests-skip-the-main-only-jobs
  ;; A pull request runs the fast layer; the merge queue and main run these (BOU-1026).
  (is (= #{"check-isolation-matrix" "example-smoke" "mysql-smoke"
           "web-crawl-smoke" "e2e" "build-uberjar" "first-run-smoke"}
         (set (sut/main-only-jobs (jobs (slurp (str root "/.github/workflows/ci.yml"))))))))

(deftest ^:unit plan-runs-everything-on-main-and-the-fast-layer-on-a-pull-request
  (let [ci (jobs (str "jobs:\n"
                      "  test-geo:\n    if: contains(format(' {0} ', needs.changes.outputs.libs), ' geo ')\n"
                      "  test-search:\n    if: contains(format(' {0} ', needs.changes.outputs.libs), ' search ')\n"
                      "  test-mysql-suites:\n    if: needs.changes.outputs.mysql == 'true'\n"
                      "    steps:\n      - run: clojure -M:test:test/pg :geo\n"
                      "  e2e:\n    if: needs.changes.outputs.full == 'true'\n"))
        read-file {"libs/geo/src/x.clj" "(ns x)" "libs/geo/src/db.clj" "(ns db (:require [honey.sql]))"}]
    (testing "the merge queue or a push to main runs every library and skips nothing"
      (is (= {:code true :libs (set (keys graph)) :full true :mysql true :skip-jobs #{}}
             (sut/plan graph ci read-file nil))))
    (testing "a pull request skips the main-only jobs and the untouched libraries"
      (is (= {:code true :libs #{"geo" "admin"} :full false :mysql false
              :skip-jobs #{"e2e" "test-search" "test-mysql-suites"}}
             (sut/plan graph ci read-file ["libs/geo/src/x.clj"]))))
    (testing "an empty diff runs the MySQL suites rather than guess"
      (is (:mysql (sut/plan graph ci read-file []))))
    (testing "one that touches SQL runs the MySQL suites too"
      (is (= {:code true :libs #{"geo" "admin"} :full false :mysql true :skip-jobs #{"e2e" "test-search"}}
             (sut/plan graph ci read-file ["libs/geo/src/db.clj"]))))
    (testing "a docs-only pull request runs no library"
      (is (= {:code false :libs #{} :full false :mysql false
              :skip-jobs #{"e2e" "test-geo" "test-search" "test-mysql-suites"}}
             (sut/plan graph ci read-file ["CHANGELOG.md"]))))))

(deftest ^:unit the-mysql-suites-run-when-their-sql-changes
  (let [ci    (jobs (slurp (str root "/.github/workflows/ci.yml")))
        libs  (sut/mysql-libs ci (keys @repo-graph))
        text  #(let [f (fs/file root %)] (when (fs/exists? f) (slurp f)))
        runs? #(sut/touches-sql? libs text [%])]
    (is (= #{"admin" "user" "workflow" "search" "push" "webhooks" "events" "jobs"} libs))
    (doseq [p ["libs/admin/src/wagoe/admin/shell/service.clj"
               "libs/admin/test/wagoe/admin/shell/array_columns_test.clj"
               "libs/user/resources/wagoe/user/migrations/x.up.sql"
               "libs/jobs/src/wagoe/jobs/shell/deleted.clj"
               "libs/platform-sql/src/wagoe/platform/shell/database/x.clj"
               "libs/admin/src/wagoe/admin/shell/schema_repository.clj"
               "libs/user/src/wagoe/user/shell/service.clj"
               "resources/migrations/x.up.sql" "test/support/mysql.clj" "test/support/embedded_pg.clj"
               "test/support/test_db.clj" "deps.edn" ".github/workflows/ci.yml"]]
      (is (runs? p) p))
    (doseq [p ["libs/admin/src/wagoe/admin/core/ui/cells.clj" "libs/geo/src/wagoe/geo/shell/deleted.clj"
               "libs/user/README.md" "CHANGELOG.md" "AGENTS.md"]]
      (is (not (runs? p)) p))
    (testing "a required database namespace counts, a comment naming one does not"
      (doseq [n ["honey.sql" "next.jdbc" "support.test-db" "wagoe.platform.database.x"
                 "wagoe.platform.shell.database.x" "wagoe.platform.ports.database"
                 "wagoe.platform.shell.adapters.database.x"]]
        (is (sut/touches-sql? #{"user"} (constantly (str "(:require [" n " :as x])")) ["libs/user/src/x.clj"]) n)
        (is (not (sut/touches-sql? #{"user"} (constantly (str ";; as " n " does")) ["libs/user/src/x.clj"])) n)))
    (testing "the job reads the output the classifier writes"
      (is (= "${{ steps.classify.outputs.mysql }}" (get-in ci [:changes :outputs :mysql])))
      (is (= "needs.changes.outputs.mysql == 'true'" (get-in ci [:test-mysql-suites :if]))))))

(deftest ^:unit green-moves-only-after-a-green-push-to-main
  ;; `green` is the newest commit on main whose CI passed (BOU-1028).
  (let [{gate :if :keys [needs permissions]}
        (:tag-green (jobs (slurp (str root "/.github/workflows/ci.yml"))))]
    (is (= "test-summary" needs))
    (is (str/includes? gate "github.event_name == 'push'"))
    (is (str/includes? gate "needs.test-summary.result == 'success'"))
    (is (= {:contents "write"} permissions))))
