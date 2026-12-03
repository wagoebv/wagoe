(ns wagoe.system-config-test
  (:require [wagoe.config :as sut]
            [wagoe.platform.shell.modules :as modules]
            [wagoe.system-config :as sys-config]
            [wagoe.platform.ports.database :as db-protocols]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [wagoe.platform.shell.system.config :as platform-config]
            [integrant.core :as ig]))

;; ---------------------------------------------------------------------------
;; Environment alias normalization
;; ---------------------------------------------------------------------------

(deftest ^:unit normalize-env-aliases-test
  (testing "long-form :profile values are normalized to short directory names"
    (is (map? (sut/load-config {:profile :development})))
    (is (map? (sut/load-config {:profile :production})))
    (is (map? (sut/load-config {:profile :testing})))
    (is (map? (sut/load-config {:profile :acceptance}))))

  (testing "short-form values still work unchanged"
    (is (map? (sut/load-config {:profile :dev})))
    (is (map? (sut/load-config {:profile :test})))
    (is (map? (sut/load-config {:profile :prod})))
    (is (map? (sut/load-config {:profile :acc}))))

  (testing "unknown profile still produces a clear error"
    (let [ex (is (thrown? clojure.lang.ExceptionInfo
                          (sut/load-config {:profile :nonexistent})))]
      (is (= "Configuration file not found" (ex-message ex))))))

(def ^:private enabled
  "A module's settings when this file switches every module on. Payments has
   no default provider, and this config has no profile to allow the mock
   (BOU-564); it is only assembled, never started. The events outbox is opt-in,
   so it is switched on here to be assembled at all (BOU-448). User names an
   OIDC provider, without which its sign-in components are not assembled.
   Webhooks names a topic, without which it does not subscribe to the bus."
  (fn [k] (get {:wagoe/payment-provider {:provider :stripe :api-key "sk" :webhook-secret "wh"}
                :wagoe/events           {:provider :memory :outbox {}}
                :wagoe/webhooks         {:topics [:orders/placed]}
                :wagoe/user             {:enabled? true
                                         :oidc {:base-url  "https://app.example.com"
                                                :providers {:example {:issuer    "https://idp.example.com"
                                                                      :client-id "app"}}}}}
               k {:enabled? true})))

(defn- base-config
  []
  {:active
   {:wagoe/settings {:name "Wagoe Test"
                     :version "0.1.0"
                     :user-validation {:password-policy {:min-length 12}}}
    :wagoe/http {:port 3000
                 :host "127.0.0.1"
                 :join? false
                 :port-range {:start 3000 :end 3010}}
    :wagoe/router {:coercion :malli}
    :wagoe/logging {:provider :no-op}
    :wagoe/metrics {:provider :no-op}
    :wagoe/error-reporting {:provider :no-op}
    :wagoe/cache {:provider :memory}
    :wagoe/user {}
    :wagoe/sqlite {:db "dev-database.db"
                   :pool {:maximum-pool-size 5}}}})

(deftest ^:unit db-spec-selects-active-adapter-test
  (testing "sqlite config is converted to a DB spec"
    (is (= {:adapter :sqlite
            :database-path "dev-database.db"
            :pool {:maximum-pool-size 5}}
           (sut/db-spec (base-config)))))

  (testing "h2 in-memory mode expands to a memory DSN"
    (let [config {:active {:wagoe/h2 {:memory true
                                      :pool {:maximum-pool-size 3}}}}]
      (is (= {:adapter :h2
              :database-path "mem:wagoe;DB_CLOSE_DELAY=-1"
              :pool {:maximum-pool-size 3}}
             (sut/db-spec config)))))

  (testing "missing adapters fail clearly"
    (let [ex (is (thrown? clojure.lang.ExceptionInfo
                          (sut/db-adapter {:active {:wagoe/http {:port 3000}}})))]
      (is (= "No active database adapter found in configuration" (ex-message ex))))))

(deftest ^:unit ig-config-wires-tenant-membership-and-http-components-test
  (let [config (-> (base-config)
                   (assoc-in [:active :wagoe/admin] {:enabled? true})
                   ;; Tenancy is wired because the config asks for it. Until
                   ;; BOU-326 the tenant graph was emitted unconditionally, so a
                   ;; config that never mentioned tenants still got ten of their
                   ;; components.
                   (assoc-in [:active :wagoe/tenant] {:enabled? true}))
        ig-config (sys-config/ig-config config)]
    (testing "tenant and membership services are part of the Integrant graph"
      (is (contains? ig-config :wagoe/tenant-repository))
      (is (contains? ig-config :wagoe/tenant-service))
      (is (contains? ig-config :wagoe/membership-repository))
      (is (contains? ig-config :wagoe/membership-service))
      (is (contains? ig-config :wagoe/invite-repository))
      (is (contains? ig-config :wagoe/invite-service))
      (is (contains? ig-config :wagoe/membership-routes)))

    (testing "tenant route wiring includes the db-context needed for provisioning"
      (is (= {:tenant-service (ig/ref :wagoe/tenant-service)
              :db-context (ig/ref :wagoe/db-context)
              :config config}
             (:wagoe/tenant-routes ig-config))))

    (testing "http handler receives membership routes and the injected tenant middleware (BOU-200)"
      ;; In the module-routes collection, not a :membership-routes slot of its
      ;; own: platform keeps no list of which modules may serve HTTP (BOU-330).
      (is (some #{(ig/ref :wagoe/membership-routes)}
                (map :contribution (get-in ig-config [:wagoe/http-handler :module-routes]))))
      (is (some #{(ig/ref :wagoe/tenant-routes)}
                (map :contribution (get-in ig-config [:wagoe/http-handler :module-routes]))))
      ;; Tenant/membership middleware is no longer built inside http-handler; the
      ;; tenant lib's component arrives with every module's middleware.
      (is (= [(ig/ref :wagoe/tenant-http-middleware) (ig/ref :wagoe/user-home-middleware)]
             (get-in ig-config [:wagoe/http-handler :module-middleware])))
      (is (not (contains? (:wagoe/http-handler ig-config) :membership-service))))

    (testing "the tenant-http-middleware component wires the services it needs"
      (is (= {:tenant-service (ig/ref :wagoe/tenant-service)
              :membership-service (ig/ref :wagoe/membership-service)
              :db-context (ig/ref :wagoe/db-context)}
             (:wagoe/tenant-http-middleware ig-config))))))

;; =============================================================================
;; Every profile's database configuration must be one the framework accepts
;; =============================================================================

(deftest ^:integration every-profile-builds-a-valid-database-config
  ;; Found by BOU-89, by actually running the prod image: the prod and acc
  ;; profiles could not boot at all. Two independent defects, both invisible
  ;; without starting the thing —
  ;;
  ;;   * :port was `#env "POSTGRES_PORT"`, a string, against [:port pos-int?];
  ;;   * :pool carried :keepalive-time-ms, :validation-timeout-ms and
  ;;     :leak-detection-threshold-ms, which nothing applies and which the
  ;;     :closed pool schema rejects.
  ;;
  ;; Neither is reachable from the test profile, which uses H2. This checks the
  ;; profiles nobody runs locally.
  (let [placeholder (fn [spec]
                      ;; #env with no value yields nil under test, where the
                      ;; variables are not set. Substituting representative
                      ;; values keeps the check on the parts of the shape that
                      ;; the config file decides — the pool, the port, the
                      ;; adapter — rather than on the environment.
                      (cond-> spec
                        (nil? (:host spec))     (assoc :host "db.example")
                        (nil? (:name spec))     (assoc :name "app")
                        (nil? (:username spec)) (assoc :username "app")
                        (nil? (:password spec)) (assoc :password "secret")))]
    (doseq [profile [:dev :test :prod :acc]]
      (testing (str "the " (name profile) " profile")
        (let [spec (placeholder (sut/db-spec (sut/load-config {:profile profile})))]
          (testing "the port is a number, not the string an env var yields"
            (when (contains? spec :port)
              (is (pos-int? (:port spec))
                  (str profile " :port is " (pr-str (:port spec))))))

          (testing "and the whole spec is one the adapter accepts"
            (is (nil? (:errors (try (db-protocols/validate-db-config spec) nil
                                    (catch clojure.lang.ExceptionInfo e (ex-data e)))))
                (str profile " database configuration is rejected — this profile cannot boot"))))))))

(deftest ^:integration pool-settings-that-nothing-applies-are-not-configured
  ;; The specific shape of the second defect. A pool key the connection builder
  ;; ignores is dead config at best; because the schema is :closed it is also
  ;; fatal. Listing the applied set here means adding a key to a profile
  ;; without wiring it fails loudly.
  (let [applied #{:minimum-idle :maximum-pool-size :connection-timeout-ms
                  :idle-timeout-ms :max-lifetime-ms}]
    (doseq [profile [:dev :test :prod :acc]]
      (let [pool (:pool (sut/db-spec (sut/load-config {:profile profile})))
            extra (remove applied (keys pool))]
        (is (empty? extra)
            (str profile " sets pool keys nothing applies: " (pr-str extra)))))))

(deftest ^:integration prod-does-not-acquire-dependencies-it-did-not-have
  ;; A profile is a deployment contract: a component appearing in :active is a
  ;; service every existing deployment suddenly has to provide. This pins the
  ;; opt-in ones so a block edited near them cannot drift across the boundary —
  ;; which is easy to do by hand, and invisible in a diff that shows only the
  ;; lines that moved.
  (let [prod (sut/load-config {:profile :prod})
        active (set (keys (:active prod)))]

    (testing "the cache is opt-in"
      ;; Moving it to :active turns the prod default into a Redis dependency
      ;; for deployments that never provisioned one.
      (is (not (contains? active :wagoe/cache)))
      (is (empty? (filter #(re-find #"cache" (str %))
                          (keys (sys-config/ig-config prod))))
          "and no cache component is built"))

    (testing "so is every other optional module"
      (doseq [k [:wagoe/workflow :wagoe/search :wagoe/payments :wagoe/admin]]
        (is (not (contains? active k)) (str k " must stay opt-in in prod"))))

    (testing "and the components a deployment already had are still there"
      ;; The other half: this must fail if something was removed from :active
      ;; as well as if something was added.
      (doseq [k [:wagoe/postgresql :wagoe/logging :wagoe/error-reporting :wagoe/http]]
        (is (contains? active k) (str k " disappeared from the prod profile"))))))

(deftest ^:integration every-deployed-profile-logs-somewhere
  ;; BOU-1095: prod and acc named no :provider and ran the no-op logger.
  (doseq [profile [:acc :prod]]
    (let [logging (:wagoe/logging (platform-config/system-config (sut/load-config {:profile profile})))]
      (is (= :slf4j (:provider logging)) (str profile)))))

(deftest ^:integration every-profile-switches-user-on-in-config
  ;; Not through :extra-modules: `migrate up` reads only :active, so a user
  ;; module enabled in code never got its tables (BOU-669).
  (doseq [profile [:dev :test :acc :prod]]
    (is (contains? (modules/enabled-libraries (:active (sut/load-config {:profile profile})))
                   "user")
        (str profile " does not switch :wagoe/user on in :active"))))

(deftest ^:integration conditional-keys-register-themselves
  ;; The rule stated in `ig-config`'s docstring: a key emitted only when it is
  ;; configured must have its wiring required at the same moment, so that a
  ;; caller who is not the entry point still gets a usable component.
  ;; Unconditional keys are the entry point's job — asserted separately in
  ;; wagoe.main-test.
  (require 'wagoe.config :reload)
  (let [emitted    (set (keys (sys-config/ig-config (sut/load-config {:profile :test}))))
        registered (set (keys (methods ig/init-key)))
        conditional (filter emitted [:wagoe/events :wagoe/email :wagoe/cache
                                     :wagoe/payment-provider :wagoe/i18n])]

    (testing "the profile builds some conditional keys, or this proves nothing"
      (is (seq conditional)))

    (testing "each is registered by loading wagoe.config alone"
      (doseq [k conditional]
        (is (contains? registered k)
            (str k " is emitted conditionally but its wiring is not required "
                 "where it is emitted"))))))

(deftest ^:integration ^:security every-dev-only-module-really-refuses
  ;; Three enumerations below skip `dev-only-modules`, on the grounds that a
  ;; module which is not deployable cannot be asserted to assemble, to be
  ;; selectable as a service, or to boot from its config. That exemption is
  ;; only honest while each entry does refuse — otherwise the set quietly
  ;; becomes a way to opt out of those checks (BOU-477).
  (is (seq modules/dev-only-modules) "nothing to check if the set is empty")

  (doseq [k       (keys modules/dev-only-modules)
          profile [:prod :acc :test]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (sys-config/ig-config (assoc (base-config)
                                              :wagoe/profile profile
                                              :active (assoc (:active (base-config))
                                                             k {:enabled? true}))))
        (str k " assembled under " profile " — it is not dev-only, so it does "
             "not belong in dev-only-modules"))))

(def ^:private redis-without-host
  "Each Redis-capable module as `#env REDIS_HOST` leaves it when unset."
  {:wagoe/events   {:provider :redis :group "app"}
   :wagoe/cache    {:provider :redis :host nil}
   :wagoe/realtime {:provider :redis :host ""}
   :wagoe/jobs     {:provider :redis :redis {:host nil :port 6379}}})

(defn- with-module [profile k settings]
  (-> (base-config)
      (assoc :wagoe/profile profile)
      (assoc-in [:active k] settings)))

(deftest ^:unit sse-streams-must-leave-http-threads-for-other-requests
  ;; Checked on the assembled config, from :wagoe/http beside it (BOU-1069).
  (let [assemble (fn [http streams]
                   (try (sys-config/ig-config (-> (with-module :test :wagoe/realtime streams)
                                                  (update-in [:active :wagoe/http] merge http)))
                        (catch clojure.lang.ExceptionInfo e (:wagoe/error-code (ex-data e)))))]
    (is (= "WGE-109" (assemble {:virtual-threads? true :max-virtual-threads 2000} {:max-streams 5000})))
    (is (map? (assemble {:virtual-threads? true :max-virtual-threads 1200} {:max-streams 1000})))
    (is (map? (assemble {} {})) "the default 32 streams on 50 platform threads")))

(deftest ^:unit ^:security redis-without-a-host-fails-the-boot-outside-dev-and-test
  ;; Each adapter connects to localhost when the host is nil, so a prod node
  ;; with REDIS_HOST unset talked to a Redis nobody deployed (BOU-579).
  (is (= (set (keys modules/redis-host-paths)) (set (keys redis-without-host)))
      "a module that can run on Redis and is not swept here")
  (doseq [[k settings] redis-without-host]
    (testing (str k)
      (doseq [profile [:prod :acc]]
        (let [e (try (sys-config/ig-config (with-module profile k settings))
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (some? e) (str k " assembled under " profile " with no Redis host"))
          (is (= {:type :configuration-error :key k :env-var "REDIS_HOST"}
                 (select-keys (ex-data e) [:type :key :env-var])))
          (is (str/includes? (str (ex-message e)) "REDIS_HOST"))))

      (testing "dev and test keep their localhost default"
        (doseq [profile [:dev :test]]
          (is (map? (sys-config/ig-config (with-module profile k settings))))))

      (testing "a host set is enough"
        (let [with-host (assoc-in settings (modules/redis-host-paths k) "redis")]
          (is (map? (sys-config/ig-config (with-module :prod k with-host)))))))))

(deftest ^:unit a-boot-migration-is-told-which-modules-are-on
  ;; Otherwise it migrates every library on the classpath (BOU-579).
  (let [config (-> (base-config)
                   (assoc-in [:active :wagoe/sqlite :migrate-on-start?] true)
                   (assoc-in [:active :wagoe/workflow] {}))
        libs   (get-in (sys-config/ig-config config) [:wagoe/db-context :enabled-libraries])]
    (is (contains? libs "workflow"))
    (is (not-any? libs ["geo" "push" "audience"]))))

(deftest ^:unit a-boot-migration-sees-what-migrate-up-sees
  ;; `migrate up` reads config.edn and cannot see :extra-modules, which live in
  ;; code. The boot used to add them, so the two migrated different sets. A
  ;; tenant schema migrates the set the context carries, so it agrees too.
  (let [config (-> (base-config)
                   (assoc-in [:active :wagoe/sqlite :migrate-on-start?] true)
                   (assoc-in [:active :wagoe/workflow] {})
                   (assoc-in [:active :wagoe/tenant] {}))]
    (log-test/with-log
      (let [ig   (platform-config/system-config config {:extra-modules #{:wagoe/geo-service}})
            libs (get-in ig [:wagoe/db-context :enabled-libraries])]
        (is (= (modules/enabled-libraries (:active config)) libs)
            "the set migrate up computes from the same config")
        (is (not (contains? libs "geo")))
        (is (= (ig/ref :wagoe/db-context) (get-in ig [:wagoe/tenant-db-schema :ctx]))
            "tenant schemas migrate what the context names")
        (is (not (contains? (:wagoe/tenant-db-schema ig) :enabled-libraries)))
        (is (log-test/logged? 'wagoe.platform.shell.system.config :warn #"geo module is enabled in code")
            "a module enabled only in code is named, since its tables will not exist")))))

(deftest ^:integration every-emitted-key-has-an-init-key
  ;; The generated config used to enumerate 41 Integrant keys and separately
  ;; require the wiring that registered each one. Forgetting one half produced
  ;; "No method in multimethod 'init-key' for dispatch value", at boot, in a
  ;; user's project — so a regex test in wagoe-cli paired the two by reading the
  ;; template. Both halves now live in the module's own library, and this is the
  ;; check that replaces it: run the real assembler over a config with every
  ;; framework module enabled, and ask Integrant whether it could build each key.
  (let [everything (reduce (fn [c k] (assoc-in c [:active k] (enabled k)))
                           (base-config)
                           ;; Minus the dev-only ones: they refuse to assemble
                           ;; outside :dev, and this config has no profile.
                           (remove modules/dev-only-modules
                                   (keys modules/framework-modules)))
        ig-config  (sys-config/ig-config everything)
        missing    (remove #(contains? (methods ig/init-key) %) (keys ig-config))]

    (testing "the modules really are built here — otherwise this is vacuous"
      (is (< 40 (count ig-config))
          (str "only " (count ig-config) " keys; the modules did not assemble"))
      (is (contains? ig-config :wagoe/tenant-service))
      (is (contains? ig-config :wagoe/workflow-db-schema)))

    (testing "and every one of them can be initialised"
      (is (empty? missing)
          (str "no init-key registered for: " (pr-str (sort missing))
               " — the library that emits a key must also register it")))))

(deftest ^:integration every-module-component-is-wired-by-someone
  ;; The other half of the check above, and the half that matters here: that one
  ;; asks whether every emitted key can be built, this one asks whether every
  ;; component a module defines is ever emitted at all.
  ;;
  ;; That is the shape of the defect BOU-326 fixed. `libs/workflow` defined and
  ;; documented `:wagoe/workflow-db-schema`, which creates its tables, and no
  ;; application wired it — for as long as the graph was a hand-maintained list
  ;; in each app, nothing could notice. A module owns its graph now, so "the
  ;; library defines a component nobody builds" is a question with an answer.
  ;;
  ;; Read from source rather than from `methods`, which reports whatever the
  ;; test run happened to load and would make this depend on test order.
  (let [;; Components a library defines but the framework deliberately does not
        ;; assemble. Every entry needs a reason; an entry that stops exempting
        ;; anything fails below, so the list shrinks rather than rots.
        not-assembled
        {:wagoe/admin "DEPRECATED in this release (BOU-346): settings passthrough with no consumer. Removed a release after the deprecation ships, per the stability policy"
         :wagoe/auth-user-repository "DEPRECATED in this release (BOU-346): no consumer — :wagoe/auth-service takes :wagoe/user-repository. Removed a release after the deprecation ships"
         :wagoe/job-tenant-runner "DEPRECATED (BOU-931): the workers take :wagoe/in-tenant; kept for a config that names it until 2.0"}

        defined  (into {}
                       (for [[_ lib] modules/framework-modules
                             :let [f (io/file (str "libs/" lib "/src/wagoe/"
                                                   (str/replace lib "-" "_")
                                                   "/shell/module_wiring.clj"))]
                             :when (.exists f)
                             k (re-seq #"(?m)^\(defmethod ig/init-key\s+(:[a-z][a-z0-9.-]*/[a-z][a-z0-9-]*)"
                                       (slurp f))]
                         [(keyword (subs (second k) 1)) lib]))

        everything (reduce (fn [c k] (assoc-in c [:active k] (enabled k)))
                           (base-config)
                           ;; See above: a dev-only module will not assemble
                           ;; under a config with no profile.
                           (remove modules/dev-only-modules
                                   (keys modules/framework-modules)))
        emitted    (set (keys (sys-config/ig-config everything)))
        unwired    (remove (some-fn emitted not-assembled) (keys defined))]

    (testing "the libraries were read — otherwise this passes vacuously"
      (is (< 30 (count defined))
          (str "found only " (count defined) " init-keys across "
               (count modules/framework-modules) " modules; the source paths are wrong"))
      (is (contains? defined :wagoe/workflow-db-schema)
          "the key this ticket was about must be among those read"))

    (testing "every component a module defines is assembled by someone"
      (is (empty? unwired)
          (str "defined but never wired: "
               (pr-str (sort-by str (map #(vector % (get defined %)) unwired)))
               " — either emit it from that module's ig-config, or add it to "
               "not-assembled with the reason")))

    (testing "and nothing on the not-assembled list is exempting nothing"
      ;; The burn-down rule the other gates use.
      (doseq [[k why] not-assembled]
        (is (or (contains? defined k) (contains? emitted k))
            (str k " no longer exists — remove it from not-assembled (" why ")"))))))
