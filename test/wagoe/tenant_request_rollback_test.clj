(ns wagoe.tenant-request-rollback-test
  "A tenant request that fails keeps nothing it wrote (BOU-1248): on a route
   with the framework's interceptors, which answer the exception inside the
   request's transaction."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [support.embedded-pg :as epg]
            [wagoe.platform.database :as db]
            [wagoe.platform.shell.http.reitit-router :as router]
            [wagoe.platform.shell.interceptors :as op-interceptors]
            [wagoe.tenant.shell.tenant-middleware :as tenant-mw]
            [wagoe.user.ports :as user-ports]
            [wagoe.user.shell.auth :as auth]
            [wagoe.user.shell.lockout :as lockout]
            [wagoe.user.shell.mfa :as mfa]
            [wagoe.user.shell.persistence :as user-persistence]
            [wagoe.user.shell.service :as user-service]))

(def ^:private ctx (atom nil))

(use-fixtures :once
  (epg/with-embedded-pg
    (fn [c]
      (doseq [sql ["CREATE SCHEMA tenant_acme"
                   "CREATE TABLE tenant_acme.notes (v TEXT PRIMARY KEY)"]]
        (jdbc/execute! (:datasource c) [sql]))
      (user-persistence/initialize-user-schema! c)
      (reset! ctx c))))

(defn- request!
  "What a POST to a tenant route answers whose handler writes a note, adds an
   after-commit hook and then calls `f`: {:status :notes :hook?}."
  ([f] (request! f {}))
  ([f route-data]
   (jdbc/execute! (:datasource @ctx) ["DELETE FROM tenant_acme.notes"])
   (let [hook?   (atom false)
         handler (router/compile-routes
                  [["/notes" {:post (merge {:public  true
                                            :handler (fn [_]
                                                       (db/execute-update! @ctx {:insert-into :notes :values [{:v "a"}]})
                                                       (db/after-commit! #(reset! hook? true))
                                                       (f))}
                                           route-data)}]]
                  {:middleware [#(tenant-mw/wrap-tenant-schema % @ctx)]})
         tenant  {:id "acme" :schema-name "tenant_acme"}
         answer  (handler {:request-method :post :uri "/notes" :headers {} :tenant tenant})]
     {:status (:status answer)
      :body   (some-> (:body answer) (as-> b (if (string? b) b (slurp b))))
      :notes  (count (jdbc/execute! (:datasource @ctx) ["SELECT * FROM tenant_acme.notes"]))
      :hook?  @hook?})))

(def ^:private kept {:notes 1 :hook? true})
(def ^:private undone {:notes 0 :hook? false})

(defn- outcome [r] (select-keys r [:notes :hook?]))

(deftest ^:integration a-handler-that-throws-leaves-nothing-behind
  (doseq [[what status f] [["untyped"  500 #(throw (RuntimeException. "boom"))]
                           ["typed"    409 #(throw (ex-info "Taken" {:type :conflict}))]
                           ["a refused statement" 409
                            #(db/execute-update! @ctx {:insert-into :notes :values [{:v "a"}]})]]
          :let [r (request! f)]]
    (testing what
      (is (= status (:status r)) "the answer is the interceptors', as before")
      (is (= undone (outcome r))))))

(deftest ^:integration a-returned-answer-keeps-its-writes
  (doseq [status [200 302 422 500]]
    (is (= (assoc kept :status status) (dissoc (request! (constantly {:status status :body "x"})) :body)))))

(deftest ^:integration an-exception-that-is-no-failure-keeps-its-writes
  (testing "a redirect"
    (let [r (request! #(throw (ex-info "Over there" {:type :redirect :location "/there"})))]
      (is (= 302 (:status r)))
      (is (= kept (outcome r)))))
  (testing "one an interceptor of the route answers with success"
    (is (= kept (outcome (request! #(throw (ex-info "Never mind" {:type :conflict}))
                                   {:interceptors [{:name  :recover
                                                    :error (fn [c] (assoc c :response {:status 200 :body "ok"}))}]
                                    :skip-interceptors? true}))))))

(deftest ^:integration a-handler-that-keeps-its-writes-may-throw
  (let [r (request! #(do (db/keep-writes!) (throw (ex-info "Wrong code" {:type :unauthorized}))))]
    (is (= 401 (:status r)))
    (is (= kept (outcome r)))))

(deftest ^:integration an-operation-pipeline-that-fails-leaves-nothing-behind
  (doseq [answer [#(op-interceptors/convert-exception-to-response
                    {:exception (ex-info "Taken" {:type :conflict}) :error-mappings {:conflict [409 "Conflict"]}})
                  #((:error op-interceptors/error-normalize)
                    {:exception (ex-info "Taken" {:type :conflict}) :error-mappings {:conflict [409 "Conflict"]}})]
          :let   [r (request! #(:response (answer)))]]
    (is (= 409 (:status r)))
    (is (= undone (outcome r)))))

(defn- user-service [auth-config]
  (let [users    (user-persistence/create-user-repository @ctx)
        sessions (user-persistence/create-session-repository @ctx)]
    {:users users
     :svc   (user-service/create-user-service users sessions
                                              (user-persistence/create-audit-repository @ctx {:default-limit 50}) {}
                                              (auth/create-authentication-service users sessions nil auth-config) {})}))

(defn- throwing [f]
  #(do (f) (throw (ex-info "No" {:type :conflict}))))

(deftest ^:integration ^:security a-wrong-password-counts-though-its-request-fails
  (let [{:keys [users svc]} (user-service {})
        user     (user-ports/register-user svc {:email "ann@example.com" :name "Ann" :password "Correct-Horse-A1" :role :user})
        attempts #(:failed-login-count (user-ports/find-user-by-id users (:id user)))]
    (is (= 0 (or (attempts) 0)))
    (testing "changing a password"
      (request! #(user-ports/change-password svc (:id user) "Wrong-Horse-99" "Other-Horse-77"))
      (is (= 1 (attempts))))
    (testing "claiming an account that exists"
      (is (= 401 (:status (request! #(user-ports/claim-user-identity
                                      svc {:user-data {:email "ann@example.com" :name "Ann" :role :user
                                                       :password "Wrong-Horse-99"}})))))
      (is (= 2 (attempts))))
    (testing "an app's own sign-in that throws on the refusal, until the account locks"
      (let [sign-in! (fn [password]
                       (request! #(if (:authenticated (user-ports/authenticate-user svc {:email "ann@example.com" :password password}))
                                    {:status 200 :body "in"}
                                    (throw (ex-info "No" {:type :unauthorized})))))
            audited  #(count (jdbc/execute! (:datasource @ctx) ["SELECT 1 FROM user_audit_log WHERE result = 'failure'"]))
            before   (audited)]
        (dotimes [_ 3] (is (= 401 (:status (sign-in! "Wrong-Horse-99")))))
        (is (= 5 (attempts)))
        (is (= 3 (- (audited) before)))
        (is (= 401 (:status (sign-in! "Correct-Horse-A1"))) "locked")
        (is (= 4 (- (audited) before)) "and that is audited too")))))

(deftest ^:integration a-right-password-does-not-keep-what-fails-after-it
  (let [{:keys [users svc]} (user-service {})
        data {:email "bob@example.com" :name "Bob" :password "Correct-Horse-A1" :role :user}]
    (testing "registering"
      (is (= undone (outcome (request! (throwing #(user-ports/claim-user-identity svc {:user-data data}))))))
      (is (nil? (user-ports/find-user-by-email users "bob@example.com"))))
    (let [bob (user-ports/register-user svc data)]
      (doseq [[what f] {"signing in"          #(assert (:authenticated (user-ports/authenticate-user svc data)))
                        "changing a password" #(user-ports/change-password svc (:id bob) "Correct-Horse-A1" "Other-Horse-77")}]
        (testing what
          (is (= undone (outcome (request! (throwing f)))))
          (is (:authenticated (user-ports/authenticate-user svc data))))))))

(deftest ^:integration ^:security other-refusals-are-kept-too
  (let [{:keys [users svc]} (user-service {})
        cas     (user-ports/register-user svc {:email "cas@example.com" :name "Cas" :password "Correct-Horse-A1" :role :user})
        audited #(count (jdbc/execute! (:datasource @ctx) ["SELECT 1 FROM user_audit_log WHERE result = 'failure'"]))]
    (testing "a wrong proof to turn MFA off counts"
      (user-ports/update-user users {:id (:id cas) :mfa-enabled true :mfa-secret (mfa/generate-totp-secret)})
      (request! (throwing #(mfa/disable-mfa (mfa/create-mfa-service users {}) (:id cas) {:password "Wrong-Horse-99"} {})))
      (is (= 1 (:failed-login-count (user-ports/find-user-by-id users (:id cas))))))
    (testing "a wrong or blank code in an app's own second-factor check counts"
      (doseq [[code n] [["nope" 2] ["" 3]]]
        (request! (throwing #(do (lockout/claim-attempts! users {} (:id cas) 1 (java.time.Instant/now))
                                 (auth/verify-second-factor! {:user-repository users}
                                                             (user-ports/find-user-by-id users (:id cas)) code))))
        (is (= n (:failed-login-count (user-ports/find-user-by-id users (:id cas)))))))
    (testing "a deactivated account's sign-in is audited"
      (user-ports/update-user users {:id (:id cas) :active false})
      (let [before (audited)]
        (request! (throwing #(user-ports/authenticate-user svc {:email "cas@example.com" :password "Correct-Horse-A1"})))
        (is (= 1 (- (audited) before)))))))

(deftest ^:integration ^:security a-new-account-that-must-enrol-stays-though-its-request-is-refused
  (let [{:keys [users svc]} (user-service {:mfa-required? (constantly true)})
        r        (request! #(user-ports/claim-user-identity
                             svc {:user-data {:email "new@example.com" :name "New" :role :user :password "Correct-Horse-A1"}}))]
    (is (= 403 (:status r)))
    (is (some? (user-ports/find-user-by-email users "new@example.com")) "to enrol with")))
