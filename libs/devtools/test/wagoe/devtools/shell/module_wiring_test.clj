(ns wagoe.devtools.shell.module-wiring-test
  "The enricher platform calls on the HTTP error path.

   Platform must not depend on devtools, so it takes a plain function and knows
   nothing about this namespace. This test is the other half of
   `wagoe.platform.shell.http.interceptors-test/dev-error-enrichment-test`,
   which uses a stub (BOU-321)."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [integrant.core :as ig]
            [wagoe.platform.shell.system.config :as sys]
            [wagoe.devtools.shell.module-wiring :as sut]))

(deftest ^:unit a-validation-failure-gets-its-code-and-its-fix
  (let [enrich (sut/error-enricher)
        info   (enrich (ex-info "Validation failed"
                                {:type   :validation-error
                                 :errors {:title ["missing required key"]}}))]
    (is (= "WGE-201" (:code info)))
    (is (= :validation (:category info)))

    (testing "and it says where to read more"
      (is (= "bb guide error WGE-201" (:help info))))

    (testing "nothing the HTTP layer should not hand out"
      ;; The formatted terminal block, the stacktrace and the raw exception stay
      ;; server-side: this map goes into a response body. Keys with no value are
      ;; dropped rather than sent as null.
      (is (empty? (remove #{:code :category :fix :help} (keys info))))
      (is (not-any? nil? (vals info))))))

(deftest ^:unit an-exception-the-pipeline-cannot-place-adds-nothing
  ;; nil, not a map with nil values: the interceptor asks "is there anything to
  ;; say", and an empty :dev key in a response says "we tried".
  (is (nil? ((sut/error-enricher) (RuntimeException. "no idea")))))

(deftest ^:unit the-integrant-key-yields-a-callable-enricher
  (let [enrich (ig/init-key :wagoe/dev-error-enricher {})]
    (is (fn? enrich))
    (is (= "WGE-201" (:code (enrich (ex-info "x" {:type :validation-error :errors {}})))))
    (is (nil? (ig/halt-key! :wagoe/dev-error-enricher enrich)))))

(deftest ^:unit an-unknown-icon-tap-is-logged-as-a-warning
  (log-test/with-log
    (sut/warn-unknown-icon {:wagoe/unknown-icon :userz :closest [:user :users]})
    (is (log-test/logged? 'wagoe.devtools.shell.module-wiring :warn #":userz.*:users"))
    (testing "other taps say nothing (BOU-1164)"
      (doseq [v [nil "x" {} [:wagoe/unknown-icon :a]]]
        (sut/warn-unknown-icon v))
      (is (= 1 (count (log-test/the-log)))))))

(deftest ^:unit the-enricher-key-adds-the-icon-listener-and-halt-removes-it
  ;; add-tap and remove-tap compare by identity: a halt that missed would leave
  ;; one more listener per REPL restart, each logging the same warning.
  (let [taps     (atom [])
        enricher (with-redefs [add-tap #(swap! taps conj %)]
                   (ig/init-key :wagoe/dev-error-enricher {}))]
    (is (= [#'sut/warn-unknown-icon] @taps))
    (with-redefs [remove-tap #(swap! taps (partial remove #{%}))]
      (ig/halt-key! :wagoe/dev-error-enricher enricher))
    (is (empty? @taps))))

(deftest ^:unit the-dashboard-is-assembled-from-config
  ;; `:wagoe/dashboard {:port 9999}` in `:active` used to produce nothing and
  ;; say nothing: no assembler claimed the key, and this module wired only the
  ;; error enricher. The framework's own repo worked because
  ;; `src/wagoe/system_config.clj` built the component by hand, which a
  ;; generated project does not have (BOU-477).
  (let [m (sys/system-config {:wagoe/profile :dev
                              :active {:wagoe/settings  {}
                                       :wagoe/h2        {:memory true}
                                       :wagoe/dashboard {:port 9123}}})
        dashboard (:wagoe/dashboard m)]

    (is (some? dashboard) "the key in :active produced a component")
    (is (= 9123 (:port dashboard)) "and kept what the config said")
    (is (= :dev (:profile dashboard)) "and knows the profile it booted with")

    (testing "wired to the components it reads the running system through"
      (is (= (ig/ref :wagoe/http-handler) (:http-handler dashboard)))
      (is (= (ig/ref :wagoe/http-server) (:http-server dashboard)))
      (is (= (ig/ref :wagoe/db-context) (:db-context dashboard)))
      (is (= (ig/ref :wagoe/router) (:router dashboard)))
      (is (= (ig/ref :wagoe/logging) (:logging dashboard))))

    (testing "but not to an :ig-config-fn — the editor uses integrant.repl's prep fn"
      (is (nil? (:ig-config-fn dashboard))))

    (testing "and the error enricher is still wired from its own key"
      (is (not (contains? m :wagoe/dev-error-enricher))
          "which this config did not ask for"))))

(deftest ^:unit ^:security the-dashboard-refuses-to-assemble-outside-dev
  ;; It serves the config, the database and a config editor that rebuilds the
  ;; system, with no authentication in front of any of it. Assembly used to be
  ;; gated on `:wagoe/profile :dev` by the application; moving it into this
  ;; module must not drop that (BOU-477).
  ;;
  ;; The refusal itself is platform's — `modules/dev-only-modules` — because
  ;; devtools ships in the :repl alias and a guard that only runs when the
  ;; library is present is not a guard. This is the end-to-end check that the
  ;; key reaches it.
  (doseq [profile [:prod :acc :test]]
    (let [e (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo #":wagoe/dashboard cannot run"
                 (sys/system-config {:wagoe/profile profile
                                     :active {:wagoe/settings  {}
                                              :wagoe/h2        {:memory true}
                                              :wagoe/dashboard {:port 9123}}}))
                (str "assembled under " profile))]
      (is (= :configuration-error (:type (ex-data e))))
      (is (= profile (:profile (ex-data e)))))))
