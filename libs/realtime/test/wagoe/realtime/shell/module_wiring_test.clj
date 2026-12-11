(ns wagoe.realtime.shell.module-wiring-test
  "Verifies the :wagoe/realtime Integrant key is registered and boots a
   working service. Guards against the regression where the defmethod was never
   loaded by the platform bootstrap. Uses the :in-memory provider — no Redis."
  {:kaocha.testable/meta {:integration true :realtime true}}
  (:require [clojure.test :refer [deftest testing is]]
            [integrant.core :as ig]
            [wagoe.realtime.ports :as ports]
            [wagoe.realtime.shell.adapters.jwt-adapter :as jwt]
            ;; Loading this namespace must register the init/halt defmethods.
            [wagoe.realtime.shell.module-wiring :as wiring]))

(deftest ^:unit init-key-registered-test
  (testing ":wagoe/realtime has registered Integrant init and halt methods"
    (is (contains? (methods ig/init-key) :wagoe/realtime)
        "init-key defmethod must be registered (else system startup fails with 'no method for key')")
    (is (contains? (methods ig/halt-key!) :wagoe/realtime)
        "halt-key! defmethod must be registered")))

(deftest ^:integration in-memory-init-halt-roundtrip-test
  (testing "in-memory provider boots a working service and halts cleanly"
    (let [jwt-verifier (jwt/create-test-jwt-adapter
                        {:expected-token "t"
                         :user-id (java.util.UUID/randomUUID)
                         :email "a@example.com"
                         :roles #{:user}})
          component (ig/init-key :wagoe/realtime
                                 {:provider :in-memory
                                  :jwt-verifier jwt-verifier})]
      (try
        (is (some? (:service component)) "component exposes :service")
        (is (some? (:bus component)) "component exposes :bus")
        (testing "broadcast with no connections returns 0 (synchronous in-memory)"
          (is (= 0 (ports/broadcast (:service component) {:type :x :payload {}}))))
        (finally
          (ig/halt-key! :wagoe/realtime component))))))

(deftest ^:unit the-provider-vocabulary-is-shared
  ;; `:in-memory` here, `:memory` in jobs, `:redis-streams` in events — the same
  ;; choice spelled three ways (BOU-436). The test above still passes
  ;; `:in-memory`, which is how the old spelling stays exercised.
  (testing "the canonical spellings, the old one, and the default"
    (is (= :memory (wiring/normalize-provider :memory)))
    (is (= :redis (wiring/normalize-provider :redis)))
    (is (= :memory (wiring/normalize-provider :in-memory)))
    (is (= :memory (wiring/normalize-provider nil))))

  (testing "an unrecognised provider throws instead of building a node-local bus"
    ;; It used to fall through to the in-memory arm, so a replica configured for
    ;; Redis ran a bus its siblings could not see.
    (let [e (try (ig/init-key :wagoe/realtime {:provider :rediss})
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (instance? clojure.lang.ExceptionInfo e))
      (is (= :unknown-provider (:type (ex-data e))))
      (is (= [:memory :redis] (:known (ex-data e)))))))

(deftest ^:unit the-service-gets-the-error-reporter
  ;; Its handlers run with a clean error context (BOU-848).
  (is (= (ig/ref :wagoe/error-reporting)
         (get-in (wiring/ig-config {:provider :memory} {}) [:components :wagoe/realtime :error-reporter]))))

(deftest ^:unit a-jwt-verifier-key-in-config-becomes-a-ref
  ;; config.edn cannot hold #ig/ref, so it names the component (BOU-1173).
  (is (= (ig/ref :my-app/jwt-verifier)
         (get-in (wiring/ig-config {:provider :memory :jwt-verifier :my-app/jwt-verifier} {})
                 [:components :wagoe/realtime :jwt-verifier])))
  (testing "a ref built in code stays one ref, and none stays none"
    (is (= (ig/ref :my-app/jwt-verifier)
           (get-in (wiring/ig-config {:provider :memory :jwt-verifier (ig/ref :my-app/jwt-verifier)} {})
                   [:components :wagoe/realtime :jwt-verifier])))
    (is (not (contains? (get-in (wiring/ig-config {:provider :memory} {}) [:components :wagoe/realtime])
                        :jwt-verifier)))))

(defn- refusal [settings http]
  (try (wiring/ig-config settings {:config {:active {:wagoe/http http}}}) nil
       (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:wagoe/error-code :http-threads]))))

(deftest ^:unit streams-leave-threads-for-other-requests
  ;; At the thread cap every other request hangs, with no 503 (BOU-1069).
  (testing "the load test's 5000 streams on 2000 virtual threads refuse to boot"
    (is (= {:wagoe/error-code "WGE-109" :http-threads 2000}
           (refusal {:max-streams 5000} {:virtual-threads? true :max-virtual-threads 2000}))))
  (testing "platform threads: ring-jetty's 50"
    (is (nil? (refusal {} {})) "the default 32 leaves 18")
    (is (nil? (refusal {:max-streams 34} nil)))
    (is (= {:wagoe/error-code "WGE-109" :http-threads 50} (refusal {:max-streams 35} nil))))
  (testing "virtual threads without a cap: Jetty's 200"
    (is (nil? (refusal {:max-streams 184} {:virtual-threads? true})))
    (is (= {:wagoe/error-code "WGE-109" :http-threads 200}
           (refusal {:max-streams 185} {:virtual-threads? true}))))
  (testing "a cap set while virtual threads are off: still 50"
    (is (= 50 (:http-threads (refusal {:max-streams 35} {:max-virtual-threads 2000})))))
  (testing "explicit nils take the defaults"
    (is (nil? (refusal {:max-streams nil} {:virtual-threads? true :max-virtual-threads nil}))))
  (testing "a cap that is not a positive integer is WGE-108's, at listener start"
    (doseq [bad ["2000" 0 -5 1.5]]
      (is (nil? (refusal {} {:virtual-threads? true :max-virtual-threads bad})) (pr-str bad))))
  (testing "the scaling page's example boots"
    (is (nil? (refusal {:max-streams 1000} {:virtual-threads? true :max-virtual-threads 1200})))))
