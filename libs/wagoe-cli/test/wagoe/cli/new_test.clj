(ns wagoe.cli.new-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]
            [wagoe.cli.new :as new]
            [wagoe.cli.templates :as templates])
  (:import [ch.qos.logback.classic LoggerContext]
           [ch.qos.logback.classic.joran JoranConfigurator]
           [ch.qos.logback.core ConsoleAppender]))

(deftest ^:unit validate-name-test
  (testing "valid kebab-case names are accepted"
    (is (nil? (new/validate-name "my-app")))
    (is (nil? (new/validate-name "myapp")))
    (is (nil? (new/validate-name "my-app-2"))))

  (testing "invalid names return an error string"
    (is (string? (new/validate-name "My-App")))    ; uppercase
    (is (string? (new/validate-name "123app")))    ; starts with digit
    (is (string? (new/validate-name "my.app")))    ; dot
    (is (string? (new/validate-name "")))           ; empty
    (is (string? (new/validate-name "my_app")))    ; underscore not allowed in project name
    (is (string? (new/validate-name "my-")))       ; trailing hyphen
    (is (string? (new/validate-name "my--app")))))  ; double hyphen

(deftest ^:unit name->ns-test
  (testing "the namespace keeps the hyphens; only the directory swaps them (BOU-602)"
    (is (= "my-app" (new/name->ns "my-app")))
    (is (= "my_app" (new/name->dir "my-app")))
    (is (= "myapp" (new/name->dir "myapp")))))

(defn- generate-tmp! [project-name]
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-test-" (System/nanoTime))]
    (new/generate! tmp project-name {})
    tmp))

(deftest ^:integration hyphenated-project-namespaces-test
  ;; clj-kondo warns on `my_app.main`, so `bb check` was red on a project
  ;; nobody had touched (BOU-602).
  (let [tmp (generate-tmp! "my-app")]
    (try
      (is (.exists (io/file tmp "src/my_app/main.clj")))
      (doseq [f (->> (file-seq (io/file tmp))
                     (filter #(.isFile %))
                     (remove #(str/includes? (str %) "/.git/")))]
        (testing (str f)
          (is (empty? (re-seq #"my_app(?!/)" (slurp f)))
              "my_app may only appear as a directory, never as a namespace")))
      (is (str/starts-with? (slurp (io/file tmp "src/my_app/main.clj")) "(ns my-app.main"))
      (finally (sh/sh "rm" "-rf" tmp)))))

(defn- env-seen-by-child
  "JWT_SECRET as a child process sees it after `source .env` in `shell`."
  [shell dir]
  (:out (sh/sh shell "-c" "source .env && sh -c 'printf %s \"$JWT_SECRET\"'"
               :dir dir :env {"PATH" (System/getenv "PATH") "HOME" (System/getenv "HOME")})))

(deftest ^:integration plain-source-exports-env-test
  ;; The documented first run is `source .env && clojure -M:repl`. Without
  ;; `export`, source sets shell variables the JVM never sees (BOU-601).
  (let [tmp    (generate-tmp! "my-app")
        secret (second (re-find #"(?m)^export JWT_SECRET=(\S+)$" (slurp (io/file tmp ".env"))))
        shells (filter #(zero? (:exit (sh/sh "sh" "-c" (str "command -v " %))))
                       ["bash" "zsh" "fish"])]
    (try
      (is (some? secret) ".env assigns JWT_SECRET with export")
      (is (some #{"bash"} shells) "bash must be available, or this test checks nothing")
      (doseq [shell shells]
        (testing shell
          (is (= secret (env-seen-by-child shell tmp)))))
      (finally (sh/sh "rm" "-rf" tmp)))))

(deftest ^:integration generate-project-test
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-test-" (System/currentTimeMillis))]
    (try
      (testing "creates project directory"
        (new/generate! tmp "test-proj" {})
        (is (.exists (io/file tmp))))

      (testing "generates required files"
        (doseq [f ["deps.edn" "bb.edn" ".gitignore" ".env" ".env.example" "tests.edn"
                   "CLAUDE.md" "AGENTS.md"
                   ;; Must exist even holding only `{}`. clj-kondo's
                   ;; --copy-configs prints "No configs copied because config
                   ;; dir (.clj-kondo) does not exist" and exits 0, so without
                   ;; this file `bb lint:imports` silently did nothing and the
                   ;; registry macros kept linting as unresolved (BOU-503).
                   ".clj-kondo/config.edn"
                   ".claude/skills/wagoe/SKILL.md"
                   "resources/conf/dev/config.edn"
                   "resources/conf/test/config.edn"
                   ;; Under the project namespace since BOU-360 — the app's
                   ;; own wiring is not the framework's code.
                   "src/test_proj/system_config.clj"
                   "dev/user.clj"
                   "src/test_proj/system.clj"
                   ;; The non-REPL entry point and the build path that uses it
                   ;; (BOU-254). Generated but unasserted until BOU-259.
                   "src/test_proj/main.clj"
                   "build.clj"
                   "Dockerfile"
                   ".mcp.json"
                   ".vscode/extensions.json"
                   ".githooks/pre-commit"
                   ;; The schemas the admin gets, for check:admin and admin:explain
                   ".wagoe/check-admin.edn"]]
          (is (.exists (io/file tmp f)) (str "Missing: " f))))

      (testing "check-admin.edn names the schema system_config hands the admin"
        (let [sym (get-in (edn/read-string (slurp (io/file tmp ".wagoe/check-admin.edn"))) [:schemas :users])
              cfg (slurp (io/file tmp "src/test_proj/system_config.clj"))]
          (is (= 'wagoe.user.schema/User sym))
          (is (str/includes? cfg "{:users user-schema/User}"))
          (is (str/includes? cfg "[wagoe.user.schema :as user-schema]"))))

      (testing "every generated .clj source parses (balanced delimiters, no template tokens)"
        ;; new-test previously only asserted file EXISTENCE — a template edit
        ;; with unbalanced parens or a stray {{token}} would ship a project
        ;; that fails on first load. Read-loop every rendered .clj to guard it.
        (doseq [f (->> (file-seq (io/file tmp))
                       (filter #(and (.isFile %) (str/ends-with? (.getName %) ".clj"))))]
          (let [content (slurp f)]
            (is (not (str/includes? content "{{"))
                (str "Unrendered template token in " f))
            (is (try
                  (with-open [rdr (java.io.PushbackReader. (io/reader f))]
                    (loop [n 0]
                      (let [form (read {:read-cond :allow :eof ::eof} rdr)]
                        (if (= ::eof form) (pos? n) (recur (inc n))))))
                  (catch Exception e
                    (println "PARSE ERROR in" (str f) "—" (ex-message e))
                    false))
                (str f " must parse cleanly and contain at least one form")))))

      (testing ".gitignore keeps .clj-kondo/imports/ tracked, unlike the Wagoe repo"
        ;; The framework's own .gitignore ignores imports/, and the reasoning
        ;; there is sound: its registry macros are in-tree source, so the
        ;; copied configs change no lint result. A generated project is the
        ;; opposite case — the macro exists only inside a jar, and CI does not
        ;; run `bb lint:imports`. Ignoring imports/ here would make every
        ;; defworkflow binding unresolved on a fresh clone (BOU-503). Asserted
        ;; so that "make it match the framework repo" fails loudly.
        (let [content (slurp (io/file tmp ".gitignore"))]
          (is (str/includes? content ".clj-kondo/.cache/"))
          (is (not (re-find #"(?m)^\.clj-kondo/imports/" content))
              ".clj-kondo/imports/ must stay tracked in a generated project")))

      (testing "generated agent guidance asks for short writing without attribution"
        (is (str/includes? (slurp (io/file tmp "AGENTS.md")) "No attributions."))
        (is (str/includes? (slurp (io/file tmp "CLAUDE.md")) "Co-Authored-By: Claude")))

      (testing ".env has a generated JWT_SECRET (no unreplaced placeholder)"
        (let [content (slurp (io/file tmp ".env"))]
          (is (str/includes? content "export JWT_SECRET="))
          (is (not (str/includes? content "{{jwt-secret}}")))))

      (testing "substitutes project name in CLAUDE.md"
        (let [content (slurp (io/file tmp "CLAUDE.md"))]
          (is (str/includes? content "test-proj"))
          (is (not (str/includes? content "{{project-name}}")))))

      (testing "Claude Code skill points the agent at the scaffolder"
        (let [content (slurp (io/file tmp ".claude/skills/wagoe/SKILL.md"))]
          (is (str/includes? content "bb scaffold"))
          (is (str/includes? content "name: wagoe"))
          (is (not (str/includes? content "{{")))))

      ;; BOU-259: these assertions came from the scaffolder's duplicate project
      ;; generator, which is gone. The AGENTS.md architecture contract now has
      ;; exactly one source — AGENTS.md.tmpl — so it is asserted here.
      (testing "AGENTS.md documents the FC/IS + ports architecture (BOU-80)"
        (let [content (slurp (io/file tmp "AGENTS.md"))]
          (is (str/includes? content "Functional Core"))
          (is (str/includes? content "Imperative Shell"))
          (is (str/includes? content "ports.clj"))
          ;; ports.clj is mandatory, not optional (BOU-80). Asserted on the
          ;; literal sentence rather than a loose /required/ match, so softening
          ;; the rule to "should" fails here.
          (is (str/includes? content "Every module MUST define `ports.clj`.")
              "AGENTS.md must state that ports.clj is mandatory")
          ;; web/HTTP layers must never require shell.persistence directly
          (is (str/includes? content "shell.persistence"))
          (is (str/includes? content "bb scaffold")
              "AGENTS.md must name bb scaffold as the module generator")))

      (testing "CLAUDE.md delegates the architecture rules to AGENTS.md"
        ;; Unlike the removed scaffolder copy, this template does not repeat the
        ;; rules — it imports them. The import is what must not be lost.
        (let [content (slurp (io/file tmp "CLAUDE.md"))]
          (is (str/includes? content "@AGENTS.md")
              "CLAUDE.md must import AGENTS.md, else Claude Code loses the FC/IS rules")))

      (testing "bb.edn wires the quality gates AGENTS.md tells developers to run"
        (let [content (slurp (io/file tmp "bb.edn"))]
          (is (str/includes? content "com.wagoe/wagoe-tools"))
          (is (str/includes? content "check:ports"))
          (is (str/includes? content "check:fcis"))))

      (testing "sentinel comments are present in AGENTS.md"
        (let [content (slurp (io/file tmp "AGENTS.md"))]
          (is (str/includes? content "<!-- wagoe:available-modules -->"))
          (is (str/includes? content "<!-- /wagoe:available-modules -->"))
          (is (str/includes? content "<!-- wagoe:installed-modules -->"))
          (is (str/includes? content "<!-- /wagoe:installed-modules -->"))))

      (testing ".mcp.json wires the wagoe MCP server via clojure -M:mcp"
        (let [content (slurp (io/file tmp ".mcp.json"))]
          (is (str/includes? content "\"-M:mcp\""))
          (is (str/includes? content "\"wagoe\""))
          (is (not (str/includes? content "{{")))))

      ;; BOU-266: the :user-cli alias used
      ;;   ["-e" "(require ...) (System/exit (e/run-cli! (vec *command-line-args*)))"]
      ;; so `clojure -M:user-cli create --email ...` became
      ;;   clojure.main -e "<expr>" create --email ...
      ;; clojure.main treats the first non-option argument as a script path and
      ;; binds *command-line-args* to what follows, so `create` was swallowed and
      ;; run-cli! got a vector starting with --email, which it rejected as an
      ;; unknown global option. `bb create-admin` could not create a user at all.
      ;; -m passes arguments to -main intact.
      (testing "the :user-cli alias uses -m, so the verb reaches the CLI"
        ;; Read the EDN rather than grep the text: the first version of this
        ;; assertion searched the alias slice for "*command-line-args*" and
        ;; tripped over the explanatory comment sitting above the alias.
        (let [deps      (edn/read-string (slurp (io/file tmp "deps.edn")))
              main-opts (get-in deps [:aliases :user-cli :main-opts])]
          (is (= ["-m" "wagoe.user.shell.cli-entry"] main-opts)
              ":user-cli must invoke -main via -m; with -e, clojure.main takes the
               first non-option argument as a script path and the verb is lost")))

      (testing "deps.edn has an :mcp alias with a resolved version"
        (let [content (slurp (io/file tmp "deps.edn"))]
          (is (str/includes? content ":mcp"))
          (is (str/includes? content "com.wagoe/wagoe-mcp"))
          (is (not (str/includes? content "{{wagoe-mcp-version}}")))))

      (testing ":mcp alias lists mcp's full wagoe closure"
        ;; wagoe-mcp's pom now declares its full wagoe closure, but the
        ;; alias still enumerates it so -M:mcp also resolves against currently
        ;; published poms (pre-alpha-43). If a closure lib silently disappears
        ;; from the template, -M:mcp would fail to resolve at runtime — guard it.
        (let [content (slurp (io/file tmp "deps.edn"))]
          (doseq [lib ["wagoe-ai" "wagoe-devtools" "wagoe-scaffolder"
                       "wagoe-tools" "wagoe-jobs"]]
            (is (str/includes? content (str "com.wagoe/" lib))
                (str "Missing from :mcp closure: " lib)))))

      (testing "devtools is on the :repl alias and nowhere else"
        ;; The dev classpath is the point: devtools carries a dashboard and a
        ;; Jetty adapter, so :deps would put all of it in the uberjar and in the
        ;; Dockerfile image (BOU-318).
        (let [deps (edn/read-string (slurp (io/file tmp "deps.edn")))]
          (is (get-in deps [:aliases :repl :extra-deps 'com.wagoe/wagoe-devtools])
              "`clojure -M:repl` must have devtools")
          (is (nil? (get-in deps [:deps 'com.wagoe/wagoe-devtools]))
              "and the production classpath must not")
          (is (not (str/includes? (slurp (io/file tmp "deps.edn")) "{{devtools-version}}"))
              "unrendered version placeholder")))

      (testing "every JVM that opens the database may load sqlite-jdbc's native library"
        ;; Without the flag newer JDKs print four restricted-method warnings on
        ;; every CLI task, and a later JDK blocks the call.
        ;; -Duser.timezone=UTC marks the aliases that open a connection, so a
        ;; new one is covered without editing this list.
        (let [deps     (edn/read-string (slurp (io/file tmp "deps.edn")))
              opens-db (for [[alias {:keys [jvm-opts]}] (:aliases deps)
                             :when (some #{"-Duser.timezone=UTC"} jvm-opts)]
                         [alias jvm-opts])]
          (is (set/subset? #{:repl :test :run :migrate :seed :user-cli}
                           (set (map first opens-db))))
          (doseq [[alias jvm-opts] opens-db]
            (is (some #{"--enable-native-access=ALL-UNNAMED"} jvm-opts)
                (str alias)))
          (is (re-find #"\"Enable-Native-Access\"\s+\"ALL-UNNAMED\""
                       (slurp (io/file tmp "build.clj")))
              "the uberjar, for `java -jar`")))

      (testing "wagoe-test is on the :test alias, and a test uses it"
        (let [deps (edn/read-string (slurp (io/file tmp "deps.edn")))
              test (slurp (io/file tmp "test/test_proj/system_test.clj"))]
          (is (re-matches #"\d+\.\d+\.\d+.*"
                          (str (get-in deps [:aliases :test :extra-deps 'com.wagoe/wagoe-test :mvn/version])))
              "a rendered version, not the {{wagoe-test-version}} placeholder")
          (is (nil? (get-in deps [:deps 'com.wagoe/wagoe-test]))
              "a test kit has no place in the uberjar")
          (is (str/includes? test "[wagoe.test :as t]"))
          (is (str/includes? test "[test-proj.system-config :as app]"))
          (is (str/includes? (slurp (io/file tmp "bb.edn")) "{:extra-env (dev/dotenv)} \"-M:test\"")
              "the test boots the user module, which needs .env's JWT_SECRET")))

      (testing "clj-kondo reads with-test-system as a let before any import"
        (let [kondo (edn/read-string (slurp (io/file tmp ".clj-kondo/config.edn")))]
          (is (= 'clojure.core/let (get-in kondo [:lint-as 'wagoe.test/with-test-system])))))

      (testing "dev/user.clj defines the helpers quickstart tells users to run"
        ;; `bb quickstart` closes with "run (status), run (commands)". They did
        ;; not exist: the generated dev/user.clj was go/reset/halt, so the
        ;; first instruction a new user follows answered "Unable to resolve
        ;; symbol: status" (BOU-319).
        (let [src   (slurp (io/file tmp "dev/user.clj"))
              forms (read-string (str "[" src "]"))
              defs  (set (keep #(when (and (seq? %) (= 'defn (first %))) (second %)) forms))]
          (doseq [helper '[go reset halt status modules routes config commands fix! explain-entity]]
            (is (contains? defs helper) (str "dev/user.clj must define (" helper ")")))))

      (testing "and it survives devtools not being on the classpath"
        ;; A :require of devtools in the ns form would take (go) down with it,
        ;; and (go) has nothing to do with devtools. Read the ns form rather
        ;; than the text: `devtools` appears half a dozen times further down,
        ;; and a text search for it matched those.
        (let [src     (slurp (io/file tmp "dev/user.clj"))
              ns-form (some #(when (and (seq? %) (= 'ns (first %))) %)
                            (read-string (str "[" src "]")))
              required (->> (tree-seq coll? seq ns-form)
                            (filter symbol?)
                            (map str))]
          (is (not-any? #(str/includes? % "devtools") required)
              "devtools must not be in the ns form")
          (is (str/includes? src "requiring-resolve"))))

      (testing "pre-commit hook is executable"
        (is (.canExecute (io/file tmp ".githooks/pre-commit"))))

      (testing "the hook lints the way `bb check` does, and blocks on what it blocks on"
        ;; BOU-572: the hook ran clj-kondo with `|| true`, so a partial reify
        ;; committed cleanly and failed `bb check --ci`.
        (let [hook  (slurp (io/file tmp ".githooks/pre-commit"))
              tasks (:tasks (edn/read-string (slurp (io/file tmp "bb.edn"))))]
          (is (re-find #"(?m)^bb check:lint$" hook))
          (is (not (str/includes? hook "|| true")))
          (is (= '(check/lint) (get-in tasks ['check:lint :task])))))
      (finally
        ;; cleanup
        (doseq [f (reverse (file-seq (io/file tmp)))]
          (.delete f))))))

(defn- find-repo-root
  "Walk up from the working directory looking for .claude-plugin/marketplace.json.
   Returns the root as a File, or nil when running outside the monorepo."
  []
  (loop [dir (io/file (System/getProperty "user.dir"))]
    (when dir
      (if (.exists (io/file dir ".claude-plugin/marketplace.json"))
        dir
        (recur (.getParentFile dir))))))

(deftest ^:integration plugin-skill-in-sync-test
  (testing "claude-plugin SKILL.md is byte-identical to the project template"
    (if-let [root (find-repo-root)]
      (let [plugin-skill (io/file root "claude-plugin/skills/wagoe/SKILL.md")
            template     (io/resource "wagoe/cli/templates/claude-skill.md.tmpl")]
        (is (.exists plugin-skill) "Missing claude-plugin/skills/wagoe/SKILL.md")
        (is (some? template) "Missing claude-skill.md.tmpl resource")
        (when (and (.exists plugin-skill) template)
          (is (= (slurp template) (slurp plugin-skill))
              "claude-plugin/skills/wagoe/SKILL.md and libs/wagoe-cli/resources/wagoe/cli/templates/claude-skill.md.tmpl must stay byte-identical — copy the template over the plugin file")))
      ;; Outside the monorepo (e.g. testing the published library) there is no
      ;; plugin copy to compare against — record the skip as a passing assertion.
      (is (nil? (find-repo-root))
          "Sync check skipped: monorepo root (.claude-plugin/marketplace.json) not found"))))

(deftest ^:integration directory-exists-test
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-exists-test")]
    (io/make-parents (io/file tmp "dummy.txt"))
    (spit (io/file tmp "dummy.txt") "x")
    (try
      (testing "non-empty directory without --force exits with error"
        (let [result (new/check-directory tmp false)]
          (is (= :non-empty result))))

      (testing "--force allows non-empty directory"
        (let [result (new/check-directory tmp true)]
          (is (= :ok result))))
      (finally
        (doseq [f (reverse (file-seq (io/file tmp)))]
          (.delete f))))))

(deftest ^:integration not-a-directory-test
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-file-test-" (System/currentTimeMillis))]
    (spit (io/file tmp) "x")
    (try
      (testing "existing regular file returns :not-a-dir"
        (is (= :not-a-dir (new/check-directory tmp false))))
      (finally
        (.delete (io/file tmp))))))

(deftest ^:unit git-bootstrap-test
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-git-test-" (System/currentTimeMillis))]
    (io/make-parents (io/file tmp "x"))
    (try
      (testing "a failing git runner is non-fatal and returns a warning"
        (let [boom (fn [& _] (throw (RuntimeException. "git missing")))
              result (new/git-bootstrap! tmp boom)]
          (is (false? (:ok? result)))
          (is (seq (:warnings result)))))

      (testing "a successful runner reports ok"
        (let [calls (atom [])
              ok    (fn [& args] (swap! calls conj (vec args)) {:exit 0 :out "" :err ""})
              result (new/git-bootstrap! tmp ok)]
          (is (true? (:ok? result)))
          ;; init, config hooksPath, add, commit  → 4 invocations
          (is (= 4 (count @calls)))
          (is (= "init" (second (first @calls))))))
      (finally
        (doseq [f (reverse (file-seq (io/file tmp)))] (.delete f))))))

(deftest ^:integration skip-git-test
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-skipgit-" (System/currentTimeMillis))]
    (try
      (testing "real bootstrap creates a .git directory"
        (new/generate! tmp "gitproj" {})
        (let [{:keys [ok? warnings]} (new/git-bootstrap! tmp)]
          ;; git (or its config, e.g. user.email) may be absent in CI images —
          ;; then the contract is a non-ok result carrying warnings, never a
          ;; throw. Assert whichever branch this environment lands in, so the
          ;; test can't pass with zero assertions.
          (if ok?
            (is (.exists (io/file tmp ".git")))
            (is (seq warnings) "failed bootstrap must report warnings"))))
      (finally
        (doseq [f (reverse (file-seq (io/file tmp)))] (.delete f))))))

;; =============================================================================
;; Integrant keys the generated config can add must be resolvable
;; =============================================================================

(deftest ^:unit the-template-emits-no-integrant-keys-of-its-own
  ;; It used to emit 41, and every one of them needed an init-key that the
  ;; template also had to remember to require — the pairing this test checked by
  ;; regex. Both halves moved into the libraries that own the keys, so the
  ;; generated file names none. What replaces this check is
  ;; `wagoe.system-config-test/every-emitted-key-has-an-init-key`, which boots
  ;; the real assembler rather than reading source with a regex.
  (let [config (slurp (io/resource "wagoe/cli/templates/config.clj.tmpl"))
        system (slurp (io/resource "wagoe/cli/templates/system.clj.tmpl"))]

    (testing "the templates were read — otherwise this passes vacuously"
      (is (str/includes? config "defn ig-config"))
      (is (str/includes? system ".system")))

    (testing "the generated config assembles rather than enumerates"
      (is (str/includes? config "system/system-config"))
      (is (empty? (map second (re-seq #"\(assoc\s+(:wagoe[a-z0-9.-]*/[a-z][a-z0-9-]*)" config)))
          "an assoc of a framework key here is a graph drifting from the module that owns it"))

    (testing "and the project's own system namespace starts empty"
      ;; Anchored: the docstring shows a defmethod as the example of what to
      ;; add, and an unanchored match would read that as a definition.
      (is (empty? (re-seq #"(?m)^\(defmethod ig/init-key" system))
          "an init-key for a framework key belongs in that framework library"))))

(deftest ^:unit user-module-is-opt-out
  ;; The scaffold wired the user chain unconditionally, so every generated app
  ;; carried auth, sessions, MFA, an audit trail and four tables whether or not
  ;; it had accounts (BOU-234). Booting both variants: default serves
  ;; /web/login and creates auth_users/users/user_sessions/user_audit_log;
  ;; --no-user serves /health, 404s /web/login and creates no tables. It still
  ;; needs JWT_SECRET or CSRF_SECRET, to sign CSRF tokens (BOU-940).
  (let [render (fn [opts]
                 (let [dir (str (System/getProperty "java.io.tmpdir")
                                "/wagoe-new-test-" (System/nanoTime))]
                   (try
                     (new/generate! dir "sample" opts)
                     {:code   (slurp (io/file dir "src/sample/system_config.clj"))
                      :active (into {} (for [env ["dev" "test"]]
                                         [env (:active (edn/read-string {:default (fn [_ v] v)}
                                                                        (slurp (io/file dir "resources/conf" env "config.edn"))))]))}
                     (finally
                       (doseq [f (reverse (file-seq (io/file dir)))] (.delete f))))))
        with    (render {})
        without (render {:with-user? false})]

    (testing "the flag reaches every profile's :active, which is all `migrate up` reads"
      ;; Enabled in code through :extra-modules, user was skipped by both
      ;; migration paths and a fresh database got no auth_users (BOU-667).
      (doseq [env ["dev" "test"]]
        (is (contains? (get-in with [:active env]) :wagoe/user) env)
        (is (not (contains? (get-in without [:active env]) :wagoe/user)) env)))

    (testing "and brings the admin, where the user pages live"
      ;; Without it a created user redirected to a 404 (1.1.0).
      (doseq [env ["dev" "test"]]
        (is (contains? (get-in with [:active env]) :wagoe/admin) env)
        (is (not (contains? (get-in without [:active env]) :wagoe/admin)) env)))

    (testing "and the code no longer enables it"
      (is (not (str/includes? (:code with) ":extra-modules"))))

    (testing "and the app tells the assembler where its own modules live"
      ;; Without this the default wins and a module generated into
      ;; sample.product is never found (BOU-360).
      (is (str/includes? (:code with) ":base-ns \"sample\"")))

    (testing "both variants share the system config"
      (is (= (:code with) (:code without))))

    (testing "default is user-on"
      (is (= with (render {:with-user? true}))))))

(deftest ^:integration generated-system-config-is-readable-clojure
  ;; A template is not compiled by anything until someone generates a project
  ;; and boots it, so an unbalanced paren in it survives every gate. Reading the
  ;; rendered file back is the cheapest check that it is Clojure at all — and
  ;; the merge/cond-> restructuring in BOU-311 is exactly the kind of edit that
  ;; gets this wrong.
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-tmpl-" (System/currentTimeMillis))]
    (try
      (new/generate! tmp "test-proj" {})
      (let [src (slurp (io/file tmp "src/test_proj/system_config.clj"))]
        (testing "no placeholder survived rendering"
          (is (not (str/includes? src "{{")) "unrendered placeholder in generated config"))

        (testing "it parses"
          (let [forms (read-string (str "[" src "]"))]
            (is (< 1 (count forms)))
            (is (some #(and (seq? %) (= 'defn (first %)) (= 'ig-config (second %))) forms)
                "ig-config must survive as a defn")))

        (testing "and it assembles rather than enumerating"
          ;; Scaffolded-module discovery and the :module-routes it feeds the
          ;; HTTP handler both moved into `system-config`. Read forms, not the
          ;; text: `str/includes?` would be satisfied by the comment that
          ;; explains the call, so deleting the call and keeping the comment
          ;; would pass. What discovery does is
          ;; `wagoe.platform.shell.system.config-test`.
          (let [ig-form (some #(when (and (seq? %) (= 'defn (first %)) (= 'ig-config (second %))) %)
                              (read-string (str "[" src "]")))
                nodes   (tree-seq coll? seq ig-form)]
            (is (some #(and (symbol? %) (= "system-config" (name %))) nodes)
                "ig-config must call system-config"))))
      (finally
        (when (.exists (io/file tmp))
          (doseq [f (reverse (file-seq (io/file tmp)))] (.delete f)))))))

(deftest ^:integration generated-logging-starts-at-info
  ;; `:level` in config.edn is applied when :wagoe/logging initialises. Before
  ;; that — the database pool, `-M:migrate`, `-M:user-cli` — only logback.xml
  ;; governs, and without one Logback logs everything at DEBUG (BOU-528).
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-logback-" (System/currentTimeMillis))]
    (try
      (new/generate! tmp "test-proj" {})
      (let [ctx  (LoggerContext.)
            file (io/file tmp "resources/logback.xml")]
        (is (.exists file) "resources/logback.xml")
        (doto (JoranConfigurator.) (.setContext ctx) (.doConfigure file))
        (let [jetty (.getLogger ctx "org.eclipse.jetty.server.Server")]
          (is (not (.isDebugEnabled jetty)) "a third-party DEBUG line is not emitted")
          (is (.isInfoEnabled jetty)))
        (testing "on stderr: the :mcp alias puts this file on its classpath, and stdout is its JSON-RPC channel"
          (is (= "System.err"
                 (.getTarget ^ConsoleAppender
                  (first (iterator-seq (.iteratorForAppenders (.getLogger ctx "ROOT"))))))))
        (.stop ctx))
      (finally
        (when (.exists (io/file tmp))
          (doseq [f (reverse (file-seq (io/file tmp)))] (.delete f)))))))

(deftest ^:integration mcp-stdout-carries-only-json-rpc
  ;; The :mcp alias puts two logback.xml on the classpath — the project's and
  ;; wagoe-mcp's — and Logback reports that on stdout, the JSON-RPC channel
  ;; (BOU-528). A real `-M:mcp` needs the published wagoe-mcp, so this starts a
  ;; JVM on the same two files and the alias's :jvm-opts.
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-mcp-stdout-" (System/currentTimeMillis))]
    (try
      (new/generate! tmp "test-proj" {})
      (let [jvm-opts (get-in (edn/read-string (slurp (io/file tmp "deps.edn"))) [:aliases :mcp :jvm-opts])
            cp       (str/join java.io.File/pathSeparator
                               [(str tmp "/resources") "../wagoe-mcp/resources"
                                (System/getProperty "java.class.path")])
            {:keys [out err]} (apply sh/sh (concat [(str (System/getProperty "java.home") "/bin/java")]
                                                   jvm-opts
                                                   ["-cp" cp "clojure.main" "-e"
                                                    "(.info (org.slf4j.LoggerFactory/getLogger \"t\") \"logged\")"]))]
        (is (str/includes? err "logged") "the log line itself goes to stderr")
        (is (= "" out)))
      (finally
        (when (.exists (io/file tmp))
          (doseq [f (reverse (file-seq (io/file tmp)))] (.delete f)))))))

(deftest ^:integration generated-build-excludes-colliding-licenses
  ;; grpc-netty-shaded ships META-INF/license/ as a directory, dozens of jars
  ;; ship META-INF/LICENSE as a file. On a case-insensitive filesystem (macOS,
  ;; Windows) b/uber cannot write both and the build fails (BOU-549). CI is
  ;; Linux, so building the jar there does not catch this; this test does.
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-build-" (System/nanoTime))]
    (try
      (new/generate! tmp "test-proj" {})
      (let [forms    (read-string (str "[" (slurp (io/file tmp "build.clj")) "]"))
            uber-map (->> (tree-seq coll? seq forms)
                          (filter #(and (map? %) (contains? % :uber-file)))
                          first)
            ;; b/uber matches each pattern against the whole entry path.
            excluded? (fn [path] (some #(re-matches (re-pattern %) path) (:exclude uber-map)))]
        (is (some? uber-map) "build.clj must call b/uber")
        (doseq [path ["META-INF/license/LICENSE.boringssl.txt"
                      "META-INF/LICENSE"
                      "META-INF/LICENSE.txt"
                      "META-INF/NOTICE"
                      "META-INF/notice/NOTICE.txt"
                      "LICENSE"
                      "NOTICE"]]
          (is (excluded? path) (str path " must be excluded from the uberjar")))
        (doseq [path ["test_proj/main.class" "META-INF/services/java.sql.Driver"]]
          (is (not (excluded? path)) (str path " must stay in the uberjar"))))
      (finally
        (doseq [f (reverse (file-seq (io/file tmp)))] (.delete f))))))

(defn- generated
  "`f` of a freshly generated project dir, which is deleted afterwards."
  [f]
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-new-" (System/nanoTime))]
    (try
      (new/generate! tmp "test-proj" {})
      (f tmp)
      (finally
        (doseq [x (reverse (file-seq (io/file tmp)))] (.delete x))))))

(deftest ^:integration each-test-runs-in-one-suite
  ;; Two suites over one path ran every test twice: `:kaocha/metadata {:focus
  ;; ...}` filters nothing, and kaocha drops a :focus-meta no test carries
  ;; (BOU-564).
  (generated
   (fn [dir]
     (let [paths (->> (slurp (io/file dir "tests.edn"))
                      (edn/read-string {:readers {'kaocha/v1 identity}})
                      :tests
                      (mapcat :test-paths))]
       (is (seq paths))
       (is (apply distinct? paths) (str "suites share a test path: " (pr-str paths)))))))

(defn- generated-fn
  "The `defn` named `sym` in the generated `rel` file, evaluated on its own."
  [dir rel sym]
  (let [forms (read-string (str "[" (slurp (io/file dir rel)) "]"))
        form  (first (filter #(and (seq? %) (= 'defn (first %)) (= sym (second %))) forms))]
    (is (some? form) (str sym " is not defined in " rel))
    (binding [*ns* (create-ns (gensym "generated"))]
      (refer-clojure)
      (eval form))))

(deftest ^:integration a-failed-start-names-the-root-cause
  ;; -main printed Integrant's "Error on key :wagoe/http-server when building
  ;; system" and a config-file hint, and the cause only with WAGOE_DEBUG=1.
  (generated
   (fn [dir]
     (let [lines (generated-fn dir "src/test_proj/main.clj" 'failure-lines)
           port  (ex-info "Error on key :wagoe/http-server when building system" {}
                          (ex-info "Requested port not available" {:type :port-unavailable}))
           text  (str/join "\n" (lines port))]
       (is (str/includes? text "Requested port not available"))
       (is (str/includes? text ":port-unavailable"))
       (is (not (str/includes? text "expected resources")) "the config is not what is missing")
       (testing "the config hint, when it is"
         (is (str/includes? (str/join "\n" (lines (ex-info "Configuration file not found"
                                                           {:path "conf/prod/config.edn"
                                                            :available-profiles [:dev]})))
                            "expected resources/conf/prod/config.edn")))))))

(deftest ^:integration gitignore-covers-what-a-dev-run-writes
  (generated
   (fn [dir]
     (let [lines (set (str/split-lines (slurp (io/file dir ".gitignore"))))]
       ;; SQLite in WAL mode, and the file nREPL writes its port to.
       (doseq [p ["*.db" "*.db-shm" "*.db-wal" ".nrepl-port"]]
         (is (contains? lines p) (str p " is not ignored")))))))

;; A fresh project ships admin, workflow and most optional libraries in
;; deps.edn. AGENTS.md told agents to `wagoe add` them as if absent (BOU-573).
(deftest ^:integration agents-md-modules-reflect-the-generated-project
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-agents-mods-" (System/currentTimeMillis))]
    (try
      (new/generate! tmp "shop" {})
      (let [content   (slurp (io/file tmp "AGENTS.md"))
            deps      (edn/read-string (slurp (io/file tmp "deps.edn")))
            block     (fn [b] (second (re-find (re-pattern (str "(?s)<!-- " b " -->(.*?)<!-- /" b " -->")) content)))
            installed (block "wagoe:installed-modules")
            [in-deps not-in-deps] (str/split (block "wagoe:available-modules") #"Not in deps\.edn")]
        (is (str/includes? installed "- core ("))
        (is (str/includes? installed "- user (") "its key is in config.edn")
        (is (str/includes? installed "- email (") "the platform always runs it")
        (is (str/includes? installed "- i18n (") "the platform always runs it")
        (is (str/includes? installed "- external (") "in deps.edn with nothing to configure")
        (is (str/includes? in-deps "wagoe add ai") "in deps.edn, its config key missing")
        (is (str/includes? installed "- admin (") "switched on with user")
        (is (re-find #"(?s)In deps\.edn but not switched on.*wagoe add ai" in-deps)
            "in deps.edn, not yet in config, and said so")
        (is (str/includes? in-deps "wagoe add workflow"))
        (doseq [[_ m] (re-seq #"wagoe add ([a-z0-9-]+)" (or not-in-deps ""))]
          (is (not (contains? (:deps deps) (symbol "com.wagoe" (str "wagoe-" m))))
              (str m " is in deps.edn but listed as not installed"))))
      (finally
        (doseq [f (reverse (file-seq (io/file tmp)))] (.delete f))))))

;; --no-user keeps wagoe-user in deps.edn and leaves :wagoe/user out of
;; config.edn, so the module is not running (BOU-573).
(deftest ^:integration agents-md-does-not-list-user-as-installed-under-no-user
  (let [tmp (str (System/getProperty "java.io.tmpdir") "/wagoe-agents-nouser-" (System/currentTimeMillis))]
    (try
      (new/generate! tmp "shop" {:with-user? false})
      (let [content (slurp (io/file tmp "AGENTS.md"))
            block   (fn [b] (second (re-find (re-pattern (str "(?s)<!-- " b " -->(.*?)<!-- /" b " -->")) content)))]
        (is (not (str/includes? (block "wagoe:installed-modules") "- user (")))
        (is (re-find #"(?s)In deps\.edn but not switched on.*\| user \|.*`wagoe add user`" (block "wagoe:available-modules")))
        (is (not (.exists (io/file tmp ".wagoe/check-admin.edn"))) "no user module, no schema to name"))
      (finally
        (doseq [f (reverse (file-seq (io/file tmp)))] (.delete f))))))

(defn- profile-config
  "The config.edn `wagoe new` renders for `profile`, read as EDN."
  [profile]
  (edn/read-string {:default tagged-literal}
                   (templates/render (templates/read-template (str profile "-config.edn.tmpl"))
                                     {:project-name "shop"})))

(deftest ^:unit ^:security a-new-app-checks-csrf-in-every-profile-it-generates
  ;; The framework default stays off so an upgrade cannot 403 an app; a new app starts on (BOU-940).
  (doseq [profile ["dev" "test"]]
    (is (true? (get-in (profile-config profile) [:active :wagoe/http :security :csrf :enabled?])) profile)))

(deftest ^:unit ^:security a-new-app-enforces-authorization
  ;; BOU-943: the generated configs carry :enforce; without the key the framework does not enforce.
  (doseq [profile ["dev" "test"]]
    (is (= :enforce (get-in (profile-config profile) [:active :wagoe/authorization :mode])) profile)))
