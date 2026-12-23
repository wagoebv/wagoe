(ns wagoe.main-test
  (:require [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [integrant.core :as ig]
            [wagoe.cli :as cli]
            [wagoe.config :as config]
            [wagoe.system-config :as sys-config]
            [wagoe.main :as main]))

(deftest ^:unit worker-ig-config-drops-http-surface
  (let [full {:wagoe/http-server  1
              :wagoe/http-handler  2
              :wagoe/dashboard     3
              :wagoe/db-context    4
              :wagoe/user-service  5}
        worker (main/worker-ig-config full)]
    (testing "the HTTP surface keys are removed so the worker binds no port"
      (is (empty? (set/intersection (set (keys worker))
                                    (set main/http-surface-keys)))))
    (testing "background/service components are kept"
      (is (= {:wagoe/db-context   4
              :wagoe/user-service 5}
             worker)))))

;; =============================================================================
;; Startup failure reporting
;; =============================================================================

(deftest ^:unit startup-failure-summary-omits-the-config-map
  ;; Integrant's ex-data carries :value — the config for the failing key — so
  ;; logging the exception printed the database configuration. Measured against
  ;; the prod profile, POSTGRES_PASSWORD appeared twice in the output of a
  ;; failed boot, which container logs ship onward.
  (let [db-config {:adapter  :postgresql
                   :host     "db.internal"
                   :username "app"
                   :password "S3cr3t-Prod-Passw0rd"}
        cause     (ex-info "FATAL: database \"app\" does not exist" {})
        failure   (ex-info "Error on key :wagoe/db-context when building system"
                           {:reason :integrant.core/build-threw-exception
                            :key    :wagoe/db-context
                            :value  db-config
                            :system {:wagoe/logging "…"}}
                           cause)
        summary   (main/startup-failure-summary failure)]

    (testing "the secret does not appear"
      (is (not (str/includes? summary "S3cr3t-Prod-Passw0rd"))))

    (testing "nor does any part of the config map"
      (is (not (str/includes? summary "db.internal")))
      (is (not (str/includes? summary ":password"))))

    (testing "the failing component is named"
      (is (str/includes? summary ":wagoe/db-context")))

    (testing "the actual reason is reported, not the Integrant wrapper"
      ;; "Error on key … when building system" says nothing a caller can act on.
      (is (str/includes? summary "database \"app\" does not exist")))

    (testing "the exception type is named, for a cause with no message"
      (is (str/includes? summary "ExceptionInfo")))))

(deftest ^:unit startup-failure-summary-handles-plain-failures
  (testing "an exception with no ex-data still reports its message"
    (let [summary (main/startup-failure-summary (RuntimeException. "boom"))]
      (is (str/includes? summary "boom"))
      (is (not (str/includes? summary "could not be built")))))

  (testing "the innermost cause is the one reported"
    (let [deep (ex-info "outer" {} (ex-info "middle" {} (RuntimeException. "innermost")))]
      (is (str/includes? (main/startup-failure-summary deep) "innermost"))))

  (testing "root-cause of an exception with no cause is itself"
    (let [e (RuntimeException. "only")]
      (is (identical? e (main/root-cause e))))))

(deftest ^:unit startup-failure-sites-do-not-log-the-exception
  ;; The unit tests above pass against a `startup-failure-summary` that nothing
  ;; calls. What leaked the password was `(log/error e "Failed to start …")` —
  ;; logging the exception object, whose ex-data carries the config map. This
  ;; asserts the call sites, not just the helper.
  (let [src (or (some #(when (.exists (io/file %)) (slurp %))
                      ["src/wagoe/main.clj" "../../src/wagoe/main.clj"])
                (throw (ex-info "src/wagoe/main.clj not found — cannot check"
                                {:cwd (System/getProperty "user.dir")})))
        start-sites (re-seq #"\(log/error[^)]*\"Failed to start[^\"]*\"" src)]

    (testing "the source was read — otherwise this passes vacuously"
      (is (str/includes? src "startup-failure-summary")))

    (testing "no startup failure logs the exception object"
      (is (empty? start-sites)
          (str "these log the exception, and its ex-data holds the config: "
               (pr-str start-sites))))

    (testing "every boot mode reports through the summary"
      ;; Counted rather than named, so a mode added later has to come here and
      ;; decide — which is what happened when `service` was added (BOU-91).
      ;; server, worker, service, authz-report.
      (is (= 4 (count (re-seq #"\(log/error \(startup-failure-summary e\)\)" src)))))))

;; =============================================================================
;; Everything the config emits must be registered by the entry point
;; =============================================================================

(deftest ^:integration entry-point-registers-every-key-the-config-emits
  ;; The real invariant, and the one my first attempt missed: whatever
  ;; `ig-config` puts in the map, requiring the entry point must have
  ;; registered an `ig/init-key` for it. Anything else fails at startup with
  ;; "No method in multimethod 'init-key' for dispatch value: …".
  ;;
  ;; The earlier version of this test named three external keys by hand. That
  ;; passes while the next module moved out of platform breaks — which is how
  ;; :wagoe.external/smtp came to break generated projects. Comparing the two
  ;; sets needs no list to maintain.
  ;;
  ;; It asserts the *entry point*, not wagoe.config: 31 of the 32 keys are
  ;; registered by the module-wiring namespaces wagoe.main requires, not by the
  ;; config layer. Email and external self-register in wagoe.config because
  ;; that namespace emits them conditionally.
  ;; The optional modules are activated deliberately. Against the plain test
  ;; profile this test passed with the external require deleted, because that
  ;; profile activates no external adapter, so ig-config emitted none of the
  ;; keys the test exists to check — vacuous for its own motivating case.
  (let [loaded  (config/load-config {:profile :test})
        opt-in  {:wagoe.external/smtp   {:host "localhost" :port 25}
                 :wagoe.external/imap   {:host "localhost" :port 143}
                 :wagoe.external/twilio {:account-sid "x" :auth-token "y"}
                 :wagoe.external/ftps   {:host "localhost" :username "x" :password "y"}
                 :wagoe.external/soap   {:endpoint "http://localhost/Service.svc"}}
        with-all (update loaded :active merge opt-in)
        cfg        (sys-config/ig-config with-all)
        registered (set (keys (methods ig/init-key)))
        missing    (remove registered (keys cfg))]

    (testing "the optional keys really are emitted — otherwise this is vacuous"
      (doseq [k (keys opt-in)]
        (is (contains? cfg k) (str k " was not emitted; the opt-in shape has changed"))))

    (testing "the config was built"
      (is (<= 20 (count cfg)) (str "only " (count cfg) " keys emitted")))

    (testing "every emitted key has an init-key method"
      (is (empty? missing)
          (str "emitted by ig-config but never registered: " (pr-str (sort missing))
               " — require the module-wiring namespace that defines them")))))

;; =============================================================================
;; Conditionally emitted keys must not be statically required (BOU-131)
;; =============================================================================

(deftest ^:unit the-app-config-requires-no-module-wiring
  ;; Requiring a module's wiring here loads it for every consumer of this
  ;; namespace, whether or not the app enables that module — the mandatory
  ;; dependency this repository has spent three tickets removing.
  ;;
  ;; Nothing needs requiring any more: `system-config` loads a module's wiring
  ;; when the config switches that module on, and only then. The property that
  ;; it loads no more than that is
  ;; `wagoe.platform.shell.modules-test/only-the-enabled-modules-are-loaded`;
  ;; what this test guards is that nobody reintroduces a static require here.
  (let [src (or (some #(when (.exists (io/file %)) (slurp %))
                      ["src/wagoe/system_config.clj" "../../src/wagoe/system_config.clj"])
                (throw (ex-info "system_config.clj not found — cannot check"
                                {:cwd (System/getProperty "user.dir")})))]

    (testing "the source parsed — otherwise this passes vacuously"
      (is (str/includes? src "ig-config"))
      (is (str/includes? src "system/system-config")))

    (testing "no module wiring is loaded, statically or otherwise"
      (is (empty? (map second (re-seq #"\[(wagoe\.[a-z0-9-]+\.shell\.module-wiring)\]" src)))
          "a static require here ships that module's jar to every consumer")
      (is (empty? (map second (re-seq #"\(require '(wagoe\.[a-z0-9-]+\.shell\.module-wiring)\)" src)))
          "wiring is the assembler's job; a require here is a second mechanism"))))

;; =============================================================================
;; Every published library must be documented
;; =============================================================================

(deftest ^:integration every-published-library-has-a-documentation-page
  ;; The website builds its library docs from these pages, so a library without
  ;; one is absent from wagoe.org.
  (let [;; build.clj marks a library publishable. Read from disk because
        ;; wagoe.tools.deploy is Babashka-only.
        libs      (->> (.listFiles (io/file "libs"))
                       (filter #(.isDirectory ^java.io.File %))
                       (filter #(.exists (io/file % "build.clj")))
                       (map #(.getName ^java.io.File %))
                       set)
        page-name {"wagoe-cli" "cli" "wagoe-mcp" "mcp"}
        page-for  (fn [lib] (get page-name lib lib))
        pages     (->> (file-seq (io/file "docs/modules/libraries/pages"))
                       (filter #(.isFile ^java.io.File %))
                       (map #(str/replace (.getName ^java.io.File %) ".adoc" ""))
                       set)
        undocumented (remove #(contains? pages (page-for %)) (sort libs))]

    (testing "the library list and the pages were both read"
      (is (< 25 (count libs)) (str "only found " (count libs) " libraries"))
      (is (< 25 (count pages)) (str "only found " (count pages) " pages")))

    (testing "every published library is written about"
      (is (empty? undocumented)
          (str "published with no page under docs/modules/libraries/pages/: "
               (str/join ", " undocumented))))))

(deftest ^:unit ^:security cli-arguments-stay-out-of-the-log
  ;; BOU-1244: `user create --password` is one of them
  (let [args ["user" "create" "--password" "s3cret-Pw"]
        logged (fn [f] (log-test/with-log (f) (pr-str (log-test/the-log))))]
    (doseq [[what text] {"uberjar" (with-redefs [cli/-main (fn [& _])]
                                     (logged #(#'main/run-cli! args)))
                         "cli"     (with-redefs [config/load-config #(throw (ex-info "stop here" {}))]
                                     (logged #(is (thrown-with-msg? Exception #"stop here" (apply cli/-main args)))))}]
      (testing what
        (is (str/includes? text "Wagoe CLI"))
        (is (not (str/includes? text "s3cret-Pw")))))))
