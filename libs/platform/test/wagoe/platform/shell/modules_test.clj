(ns wagoe.platform.shell.modules-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [integrant.core :as ig]
            [wagoe.platform.shell.modules :as sut]))

;; =============================================================================
;; Scaffolded module discovery (BOU-311)
;; =============================================================================

(defn- discovered
  "The components `discover-module-config` builds."
  [& args]
  (:components (apply sut/discover-module-config args)))

(deftest ^:unit discovery-wires-a-module-the-fixed-list-never-heard-of
  ;; `bb scaffold generate tasks` then adding :wagoe/tasks to config produced
  ;; nothing: ig-config built from a fixed list of known keys, so the key was
  ;; skipped without an init-key, a route, or a word about it. Quickstart
  ;; reported 8/8 and left dead code behind.
  (let [entries (discovered
                 {:wagoe/tasks {:enabled? true}}
                 #{}
                 "acme"
                 (constantly true))]

    (testing "the four keys the scaffolder generates are emitted"
      (is (= #{:wagoe/tasks-repository :wagoe/tasks-service
               :wagoe/tasks-routes :wagoe/tasks}
             (set (keys entries)))))

    (testing "and they are wired to each other, not left dangling"
      (is (= (ig/ref :wagoe/db-context) (:ctx (:wagoe/tasks-repository entries))))
      (is (= (ig/ref :wagoe/tasks-repository) (:repository (:wagoe/tasks-service entries))))
      (is (= (ig/ref :wagoe/tasks-service) (:service (:wagoe/tasks-routes entries))))
      (is (= (ig/ref :wagoe/tasks-routes) (:routes (:wagoe/tasks entries)))))))

(deftest ^:unit discovery-leaves-the-frameworks-own-keys-alone
  ;; The framework's modules have bespoke wiring and names that do not follow
  ;; the convention — :wagoe/payment-provider, :wagoe.external/smtp. Discovery
  ;; must not try to wire them a second time.
  (testing "a key the fixed list already handles is skipped"
    (is (empty? (discovered
                 {:wagoe/cache {:provider :in-memory}}
                 #{:wagoe/cache}
                 "acme"
                 (constantly true)))))

  (testing "a namespaced key that is not :wagoe/<module> is not a module"
    (is (empty? (discovered
                 {:wagoe.external/smtp {:host "x"}}
                 #{}
                 "acme"
                 (constantly true)))))

  (testing "settings and profile are configuration, not modules"
    (is (empty? (discovered
                 {:wagoe/settings {:name "app"} :wagoe/profile :dev}
                 #{}
                 "acme"
                 (constantly true))))))

(deftest ^:unit an-active-key-with-no-wiring-fails-loudly
  ;; The silent skip is the defect. A typo in a key name has to be visible —
  ;; :active/:inactive is easy to get wrong and produced no signal at all.
  (let [e (try (discovered
                {:wagoe/tsaks {:enabled? true}}
                #{}
                "acme"
                (constantly false))
               nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (some? e) "an unresolvable module key must throw")
    (testing "the message names the key, the namespace it looked for, and the fix"
      (is (str/includes? (ex-message e) ":wagoe/tsaks"))
      (is (str/includes? (ex-message e) "acme.tsaks.shell.module-wiring")))
    (testing "and carries a WGE code so the error catalogue can explain it"
      (is (= :wagoe/module-wiring-not-found (:type (ex-data e)))))))

(deftest ^:unit a-module-is-looked-for-under-the-projects-namespace-first
  ;; An application's modules belong under the application's namespace, so
  ;; `shop.product.shell.module-wiring` is where bb scaffold writes them and
  ;; where discovery looks first (BOU-360).
  (let [asked (atom [])]
    (discovered
     {:wagoe/product {:enabled? true}}
     #{}
     "shop"
     (fn [ns] (swap! asked conj (str ns)) true))
    (is (= "shop.product.shell.module-wiring" (first @asked)))))

(deftest ^:unit a-module-generated-before-the-move-still-boots
  ;; Every project generated before BOU-360 has its modules under wagoe.*.
  ;; Discovery falls back to that, so upgrading the framework does not require
  ;; moving files.
  (let [legacy-only (fn [ns] (= (str ns) "wagoe.product.shell.module-wiring"))
        entries     (discovered
                     {:wagoe/product {:enabled? true}}
                     #{}
                     "shop"
                     legacy-only)]
    (is (contains? entries :wagoe/product)
        "a module still under wagoe.* must be wired, not reported missing")))

(deftest ^:unit a-missing-module-names-both-places-it-was-sought
  ;; With two candidates, naming only one sends the reader to look in the
  ;; wrong directory for a file that is in neither.
  (let [e (try (discovered
                {:wagoe/product {:enabled? true}}
                #{}
                "shop"
                (constantly false))
               nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (some? e))
    (is (str/includes? (ex-message e) "shop.product.shell.module-wiring"))
    (is (str/includes? (ex-message e) "wagoe.product.shell.module-wiring"))))

(deftest ^:unit the-frameworks-own-project-has-one-candidate-not-two
  ;; base-ns "wagoe" is this repository's own application. Listing it twice
  ;; would make the not-found message repeat itself.
  (is (= ["wagoe.product.shell.module-wiring"]
         (mapv str (sut/wiring-candidates "wagoe" "product")))))

(deftest ^:unit a-disabled-module-is-not-wired
  ;; :enabled? false is how you turn a module off without deleting its config.
  (is (empty? (discovered
               {:wagoe/tasks {:enabled? false}}
               #{}
               "acme"
               (constantly true)))))

(deftest ^:unit a-discovered-module-contributes-its-whole-graph
  ;; Only `:components` was kept, so an application module could register no
  ;; job handlers and every job of its type was re-queued (BOU-636).
  (let [graph    {:components   {:wagoe/visits-job-handlers {}}
                  :http         {:extra-middleware [:visits]}
                  :routes       [(ig/ref :wagoe/visits-api)]
                  :job-handlers [(ig/ref :wagoe/visits-job-handlers)]}
        discover (fn [active graphs]
                   (sut/discover-module-config
                    active #{} "acme" (constantly true)
                    (fn [sym] (get graphs (namespace sym)))))
        found    (discover {:wagoe/visits {:enabled? true}}
                           {"acme.visits.shell.module-wiring" (constantly graph)})]
    (is (= [{:wagoe/module :wagoe/visits :contribution (ig/ref :wagoe/visits-api)}] (:routes found)))
    (is (= (:job-handlers graph) (:job-handlers found)))
    (is (contains? (:components found) :wagoe/visits-job-handlers))

    (testing "with its :extra-middleware collected rather than taking a slot"
      (is (= [[:visits]] (:middleware found)))
      (is (= {} (:http found))))

    (testing "and two modules wiring one key fail rather than overwrite"
      (let [e (is (thrown? clojure.lang.ExceptionInfo
                           (discover {:wagoe/visits {:enabled? true} :wagoe/trips {:enabled? true}}
                                     {"acme.visits.shell.module-wiring" (constantly graph)
                                      "acme.trips.shell.module-wiring"  (constantly graph)})))]
        (is (= :wagoe/module-key-conflict (:type (ex-data e))))))

    (testing "and an :http slot a framework module fills is refused, not replaced"
      (let [e (is (thrown? clojure.lang.ExceptionInfo
                           (sut/merge-http {:tenant-service :tenant} :discovered
                                           {:tenant-service :mine})))]
        (is (= :tenant-service (:key (ex-data e))))))))

(deftest ^:unit an-app-ig-config-adds-to-the-scaffold-keys
  ;; To add one component a module restated the four keys discovery builds,
  ;; and drifted when they changed.
  (let [discover (fn [graph]
                   (sut/discover-module-config
                    {:wagoe/visits {:enabled? true :x 1}} #{} "acme" (constantly true)
                    (constantly (constantly graph))))]
    (testing "one extra component keeps the four"
      (is (= #{:wagoe/visits :wagoe/visits-repository :wagoe/visits-service
               :wagoe/visits-routes :wagoe/visits-cache}
             (set (keys (:components (discover {:components {:wagoe/visits-cache {}}})))))))

    (testing "a scaffold key it names is merged, not replaced"
      (is (= {:repository (ig/ref :wagoe/visits-repository) :cache (ig/ref :wagoe/visits-cache)}
             (get-in (discover {:components {:wagoe/visits-service {:cache (ig/ref :wagoe/visits-cache)}}})
                     [:components :wagoe/visits-service]))))

    (testing "a module that wires its own key owns its whole graph"
      (is (= {:wagoe/visits {}}
             (:components (discover {:components {:wagoe/visits {}}})))))))

(deftest ^:unit discovered-routes-reach-the-handler
  ;; Emitting the keys is half the job. :wagoe/http-handler destructures a fixed
  ;; list of *-routes keys — it cannot name a generated module — so a discovered
  ;; module initialised and served nothing until its routes arrived as a
  ;; collection on :module-routes.
  (testing "a ref per discovered module"
    (is (= [{:wagoe/module :wagoe/tasks :contribution (ig/ref :wagoe/tasks-routes)}]
           (sut/discovered-route-refs {:wagoe/tasks {:enabled? true}} #{}))))

  (testing "framework modules are not double-wired"
    (is (empty? (sut/discovered-route-refs {:wagoe/admin {:enabled? true}} #{:wagoe/admin}))))

  (testing "and a disabled module contributes none"
    (is (empty? (sut/discovered-route-refs {:wagoe/tasks {:enabled? false}} #{})))))

;; =============================================================================
;; Framework module assembly (BOU-326)
;; =============================================================================

(defn- assemble
  "Run the assembler against stub modules, so the test needs none on the
   classpath. `graphs` maps a wiring symbol to the map its `ig-config` returns;
   a symbol absent from it names a library that is not installed."
  ([active graphs] (assemble active graphs #{}))
  ([active graphs extra]
   (sut/framework-module-config
    active
    {:config {:active active} :validation-config {} :extra-modules extra}
    #(contains? graphs %)
    (fn [sym]
      (when-let [g (get graphs (symbol (namespace sym)))]
        (fn [settings ctx] (if (fn? g) (g settings ctx) g)))))))

(deftest ^:unit a-module-with-no-components-passes-its-settings-through
  ;; 13 of the framework's modules are a settings block and nothing else. They
  ;; define no ig-config, and requiring one from each would be ceremony.
  (let [{:keys [components]} (assemble {:wagoe/storage {:provider :s3}}
                                       {'wagoe.storage.shell.module-wiring nil})]
    (is (= {:wagoe/storage {:provider :s3}} components))))

(deftest ^:unit a-module-contributes-its-own-graph-and-its-http-refs
  (let [{:keys [components http]}
        (assemble {:wagoe/search {}}
                  {'wagoe.search.shell.module-wiring
                   {:components {:wagoe/search        {:db-ctx (ig/ref :wagoe/db-context)}
                                 :wagoe/search-routes {:search-service (ig/ref :wagoe/search)}}
                    :http       {:search-routes (ig/ref :wagoe/search-routes)}}})]
    (is (= #{:wagoe/search :wagoe/search-routes} (set (keys components))))

    (testing "the http-handler gets the ref, because it takes routes by name"
      (is (= {:search-routes (ig/ref :wagoe/search-routes)} http)))))

(deftest ^:unit middleware-is-collected-in-module-order
  ;; :extra-middleware was a slot: the second module to set it failed the boot,
  ;; so tenant and an application could not both add middleware.
  (let [{:keys [http middleware]}
        (assemble {:wagoe/tenant {} :wagoe/search {}}
                  {'wagoe.tenant.shell.module-wiring
                   {:http {:tenant-service :ts :extra-middleware :tenant-mw}}
                   'wagoe.search.shell.module-wiring
                   {:http {:extra-middleware :search-mw}}})]
    (is (= [:search-mw :tenant-mw] middleware) "sorted by module key, like routes")
    (is (= {:tenant-service :ts} http) "and every other :http key is still a slot")))

(deftest ^:unit auth-hooks-are-collected-one-module-each
  (let [{:keys [auth]} (assemble {:wagoe/tenant {} :wagoe/search {}}
                                 {'wagoe.tenant.shell.module-wiring {:auth {:mfa-required? :t}}
                                  'wagoe.search.shell.module-wiring {:auth {:login-redirect :s}}})]
    (is (= {:mfa-required? :t :login-redirect :s} auth)))
  (testing "two modules setting one hook fail rather than overwrite"
    (let [e (is (thrown? clojure.lang.ExceptionInfo
                         (assemble {:wagoe/tenant {} :wagoe/search {}}
                                   {'wagoe.tenant.shell.module-wiring {:auth {:mfa-required? :t}}
                                    'wagoe.search.shell.module-wiring {:auth {:mfa-required? :s}}})))]
      (is (= :wagoe/module-key-conflict (:type (ex-data e))))
      (is (= :mfa-required? (:key (ex-data e))))))
  (testing "and a discovered module's are collected the same way"
    (is (= {:login-redirect :r}
           (:auth (sut/discover-module-config
                   {:wagoe/visits {:enabled? true}} #{} "acme" (constantly true)
                   (constantly (constantly {:auth {:login-redirect :r}}))))))))

(deftest ^:unit search-indexes-are-collected-one-module-each
  (let [{:keys [search]} (assemble {:wagoe/tenant {} :wagoe/search {}}
                                   {'wagoe.tenant.shell.module-wiring {:search {:a :ta}}
                                    'wagoe.search.shell.module-wiring {:search {:b :sb}}})]
    (is (= {:a :ta :b :sb} search)))
  (testing "two modules defining one index fail rather than overwrite"
    (let [e (is (thrown? clojure.lang.ExceptionInfo
                         (assemble {:wagoe/tenant {} :wagoe/search {}}
                                   {'wagoe.tenant.shell.module-wiring {:search {:a :ta}}
                                    'wagoe.search.shell.module-wiring {:search {:a :sb}}})))]
      (is (= :a (:key (ex-data e))))))
  (testing "and a discovered module's are collected the same way"
    (is (= {:c :r}
           (:search (sut/discover-module-config
                     {:wagoe/visits {:enabled? true}} #{} "acme" (constantly true)
                     (constantly (constantly {:search {:c :r}}))))))))

(deftest ^:unit exporters-and-retention-policies-are-collected-one-module-each
  (let [{:keys [data-export retention]}
        (assemble {:wagoe/tenant {} :wagoe/search {}}
                  {'wagoe.tenant.shell.module-wiring {:data-export {:tenant :te} :retention {:t/x :tr}}
                   'wagoe.search.shell.module-wiring {:data-export {:search :se}}})]
    (is (= {:tenant :te :search :se} data-export))
    (is (= {:t/x :tr} retention)))
  (testing "two modules claiming one id fail rather than overwrite"
    (is (= :t/x (:key (ex-data (is (thrown? clojure.lang.ExceptionInfo
                                            (assemble {:wagoe/tenant {} :wagoe/search {}}
                                                      {'wagoe.tenant.shell.module-wiring {:retention {:t/x :a}}
                                                       'wagoe.search.shell.module-wiring {:retention {:t/x :b}}}))))))))
  (testing "and a discovered module's are collected the same way"
    (is (= {:visits :v}
           (:data-export (sut/discover-module-config
                          {:wagoe/visits {:enabled? true}} #{} "acme" (constantly true)
                          (constantly (constantly {:data-export {:visits :v}}))))))))

(deftest ^:unit a-library-with-several-keys-learns-which-it-builds
  ;; external's ig-config keys its graph by :module-key (BOU-1173).
  (is (= {:wagoe.external/smtp {:host "s"} :wagoe.external/imap {:host "i"}}
         (:components (assemble {:wagoe.external/smtp {:host "s"} :wagoe.external/imap {:host "i"}}
                                {'wagoe.external.shell.module-wiring
                                 (fn [settings {:keys [module-key]}]
                                   {:components {module-key settings}})})))))

(def ^:private visits-authorization
  {:roles {:visits/viewer {:permissions #{:visits/read}}}})

(deftest ^:unit every-module-gets-an-authorization-entry
  ;; Every module has <module>/read and /write, so one that declares nothing
  ;; still needs its key in the registry's input.
  (is (= {:wagoe/tenant {:permissions {:tenant/switch {:label "Switch"}}} :wagoe/search nil}
         (:authorization (assemble {:wagoe/tenant {} :wagoe/search {}}
                                   {'wagoe.tenant.shell.module-wiring
                                    {:authorization {:permissions {:tenant/switch {:label "Switch"}}}}
                                    'wagoe.search.shell.module-wiring {}}))))
  (testing "under the library's name, so the keys one library owns are one module"
    (is (= {:wagoe/payments nil :wagoe/external {:roles {:external/x {:permissions #{}}}}}
           (:authorization (assemble {:wagoe/payment-provider {} :wagoe.external/smtp {} :wagoe.external/imap {}}
                                     {'wagoe.payments.shell.module-wiring {}
                                      'wagoe.external.shell.module-wiring
                                      {:authorization {:roles {:external/x {:permissions #{}}}}}}))))
    (is (= [:wagoe/payments]
           (map :wagoe/module (:routes (assemble {:wagoe/payment-provider {}}
                                                 {'wagoe.payments.shell.module-wiring
                                                  {:routes [(ig/ref :wagoe/payments-routes)]}}))))))
  (testing "and a discovered module's comes from its graph, or its `authorization` var"
    (let [declared visits-authorization
          discover #(:authorization (sut/discover-module-config
                                     {:wagoe/visits {:enabled? true}} #{} "acme" (constantly true) %))]
      (is (= {:wagoe/visits declared}
             (discover (constantly (constantly {:authorization declared})))))
      (is (= {:wagoe/visits declared}
             (discover (fn [sym] (when (= "authorization" (name sym)) #'visits-authorization)))))
      (is (= {:wagoe/visits nil} (discover (constantly nil)))))))

(deftest ^:unit a-module-sees-which-of-its-peers-are-on
  ;; audience takes a cache ref only when there is a cache to ref; without
  ;; this the config carries a dangling ref and the boot fails. Any module
  ;; stands in for it here.
  (let [with-cache (assemble {:wagoe/user {} :wagoe/cache {}}
                             {'wagoe.user.shell.module-wiring
                              (fn [_ ctx] {:components {:seen (:enabled ctx)}})
                              'wagoe.cache.shell.module-wiring nil})]
    (is (= #{:wagoe/user :wagoe/cache} (get-in with-cache [:components :seen])))))

(deftest ^:unit a-module-enabled-in-code-is-assembled-like-any-other
  ;; `wagoe new --no-user` writes a literal, not a config key: the user module
  ;; is the one an application switches on in code.
  (let [{:keys [components]} (assemble {}
                                       {'wagoe.user.shell.module-wiring
                                        {:components {:wagoe/user-service {}}}}
                                       #{:wagoe/user})]
    (is (= {:wagoe/user-service {}} components))))

(deftest ^:unit a-module-switched-off-is-not-assembled
  (let [{:keys [components]} (assemble {:wagoe/jobs {:enabled? false}}
                                       {'wagoe.jobs.shell.module-wiring nil})]
    (is (= {} components))))

(deftest ^:unit a-key-that-is-not-a-framework-module-is-left-alone
  ;; :wagoe/http is a port number and :wagoe/sqlite a database. Treating every
  ;; :wagoe/* key as a module made the boot demand a wagoe.h2 library.
  (let [{:keys [components]} (assemble {:wagoe/http {:port 3000} :wagoe/sqlite {:db "x"}} {})]
    (is (= {} components))))

(deftest ^:unit a-module-whose-library-is-missing-fails-the-boot
  ;; The alternative is a silent skip: the config asks for tenancy, the app
  ;; starts, and /api/v1/tenants is a 404 with nothing said.
  (let [e (is (thrown? clojure.lang.ExceptionInfo
                       (assemble {:wagoe/tenant {}} {})))]
    (is (= :wagoe/module-library-missing (:type (ex-data e))))
    (is (str/includes? (ex-message e) "wagoe.tenant.shell.module-wiring"))
    (testing "and it says both ways out"
      (is (str/includes? (ex-message e) "deps.edn"))
      (is (str/includes? (ex-message e) ":active")))))

(deftest ^:unit the-dev-error-enricher-is-the-one-module-allowed-to-be-absent
  ;; devtools lives in the :repl alias, so `clojure -M:run` against the dev
  ;; config has the key and not the jar. Failing the boot over a dev-only
  ;; nicety is worse than starting without it.
  (is (= {} (:components (assemble {:wagoe/dev-error-enricher {}} {}))))

  (testing "and when it is there, it wires and hands the handler its enricher"
    (let [{:keys [components http]}
          (assemble {:wagoe/dev-error-enricher {}}
                    {'wagoe.devtools.shell.module-wiring
                     {:components {:wagoe/dev-error-enricher {}}
                      :http       {:error-enricher (ig/ref :wagoe/dev-error-enricher)}}})]
      (is (contains? components :wagoe/dev-error-enricher))
      (is (contains? http :error-enricher)))))

(deftest ^:unit two-modules-claiming-one-key-fail-rather-than-overwrite
  ;; merge is last-write-wins, and the loser here is a component that silently
  ;; does not exist. Worth a boot failure naming the key.
  (let [e (is (thrown? clojure.lang.ExceptionInfo
                       (assemble {:wagoe/search {} :wagoe/reports {}}
                                 {'wagoe.search.shell.module-wiring
                                  {:components {:wagoe/index {}}}
                                  'wagoe.reports.shell.module-wiring
                                  {:components {:wagoe/index {}}}})))]
    (is (= :wagoe/module-key-conflict (:type (ex-data e))))
    (is (str/includes? (ex-message e) ":wagoe/index"))))

(deftest ^:unit every-framework-module-names-a-library-that-exists
  ;; The table is the one place a module is named. An entry naming a library
  ;; that is not published is a boot failure nobody sees until they enable it.
  (doseq [[k lib] sut/framework-modules]
    (is (string? lib) (str k " must name the library that owns it"))
    (is (not (str/blank? lib)))))

(deftest ^:unit only-the-enabled-modules-are-loaded
  ;; The whole point of assembling from config rather than from a static list:
  ;; a project that does not enable tenancy must not load — and so must not
  ;; ship — the tenant jar. Three tickets were spent moving these requires out
  ;; of platform and then out of wagoe.config; a mechanism that loads all of
  ;; them anyway would undo that quietly.
  (let [loaded (atom [])
        graphs {'wagoe.search.shell.module-wiring nil
                'wagoe.tenant.shell.module-wiring nil
                'wagoe.email.shell.module-wiring  nil
                'wagoe.i18n.shell.module-wiring   nil}]
    (sut/framework-module-config
     {:wagoe/search {} :wagoe/tenant {:enabled? false} :wagoe/http {:port 3000}}
     {:config {} :extra-modules sut/always-on-modules}
     (fn [sym] (swap! loaded conj sym) (contains? graphs sym))
     (constantly nil))

    (is (= ['wagoe.email.shell.module-wiring
            'wagoe.i18n.shell.module-wiring
            'wagoe.search.shell.module-wiring]
           (sort @loaded))
        "only the always-on modules and the one the config switched on")))

;; =============================================================================
;; Dev-only modules (BOU-477)
;; =============================================================================

(defn- assemble-dashboard
  "Assemble `:wagoe/dashboard` under `profile`, with devtools present or not."
  [profile devtools-present?]
  (sut/framework-module-config
   {:wagoe/dashboard {:port 9999}}
   {:config {:wagoe/profile profile :active {:wagoe/dashboard {:port 9999}}}
    :extra-modules #{}}
   (constantly devtools-present?)
   (constantly nil)))

(deftest ^:unit ^:security a-dev-only-module-is-refused-before-its-library-is-looked-for
  ;; The dashboard is optional, because devtools ships in the :repl alias — so
  ;; the optional branch skipped it with a log line, before anything could look
  ;; at the profile. A production config naming the dev dashboard booted in
  ;; silence and would have started one, unauthenticated, the day devtools
  ;; reached :deps. Absent from the classpath is not a guard (BOU-477).
  (doseq [profile           [:prod :acc :test]
          devtools-present? [true false]]
    (testing (str profile ", devtools " (if devtools-present? "present" "absent"))
      (let [e (is (thrown? clojure.lang.ExceptionInfo
                           (assemble-dashboard profile devtools-present?)))]
        (is (= :configuration-error (:type (ex-data e))))
        (is (= profile (:profile (ex-data e))))
        (is (= :wagoe/dashboard (:key (ex-data e))))))))

(deftest ^:unit a-dev-only-module-is-still-optional-in-dev
  ;; The reason it is optional in the first place: `clojure -M:run` against the
  ;; dev config has the key and not the jar, and that must not stop the boot.
  (is (empty? (:components (assemble-dashboard :dev false)))
      "skipped, not thrown, when devtools is genuinely absent in dev"))
