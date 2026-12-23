(ns wagoe.user.shell.middleware-test
  (:require [wagoe.user.shell.middleware :as sut]
            [wagoe.user.shell.auth]
            [wagoe.user.ports]
            [buddy.sign.jwt]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [wagoe.platform.shell.http.interceptors :as http-interceptors]))

(deftest ^:unit extract-session-token-test
  (testing "decodes percent-encoded session token from cookie"
    (is (= "abc/def=="
           (sut/extract-session-token
            {:cookies {"__Host-session-token" {:value "abc%2Fdef%3D%3D"}}}))))

  (testing "only the name for the mode: a sibling subdomain can plant session-token (BOU-1137)"
    (is (nil? (sut/extract-session-token {:cookies {"session-token" {:value "planted"}}})))
    (is (= "plain" (sut/extract-session-token {:wagoe/secure-cookies? false
                                               :cookies {"session-token" {:value "plain"}}}))))

  (testing "decodes percent-encoded session token from header"
    (is (= "abc/def=="
           (sut/extract-session-token
            {:headers {"x-session-token" "abc%2Fdef%3D%3D"}}))))

  (testing "returns raw token when not encoded"
    (is (= "plain-token"
           (sut/extract-session-token
            {:cookies {"__Host-session-token" {:value "plain-token"}}}))))

  (testing "preserves raw plus signs in unencoded base64 tokens"
    (is (= "abc+def/ghi=="
           (sut/extract-session-token
            {:cookies {"__Host-session-token" {:value "abc+def/ghi=="}}}))))

  (testing "preserves plus signs when percent-decoding encoded tokens"
    (is (= "abc+def/ghi=="
           (sut/extract-session-token
            {:cookies {"__Host-session-token" {:value "abc%2Bdef%2Fghi%3D%3D"}}}))))

  (testing "falls back to original token on malformed encoding"
    (is (= "bad%2"
           (sut/extract-session-token
            {:cookies {"__Host-session-token" {:value "bad%2"}}})))))

;; ===========================================================================
;; JWT authentication: a token this system issued, and one it did not
;; ===========================================================================

(defn- echo-user-handler
  "Hands back what the middleware put on the request, so a test can see whether
   authentication happened and with which identity."
  [request]
  {:status 200 :body {:user (:user request) :auth-type (:auth-type request)}})

(defn- users
  "A user service holding `stored`, for the JWT path's one read."
  [& stored]
  (let [by-id (into {} (map (juxt :id identity)) stored)]
    #_{:clj-kondo/ignore [:missing-protocol-method]}
    (reify wagoe.user.ports/IUserService
      (get-user-by-id [_ id] (get by-id id))
      wagoe.user.ports/IJwtSessions
      (jwt-session-live? [_ _ _] true))))

(deftest ^:unit jwt-authentication-rejects-a-token-it-did-not-issue
  ;; validate-jwt-token answers {:valid? false :error ...} on failure — a map,
  ;; and therefore truthy. The middleware branched on the map itself, so the
  ;; rejection branch was unreachable and any Authorization header
  ;; authenticated. require-authenticated then passed, because a user map with
  ;; nil fields is still `some?`.
  (let [handler (sut/jwt-authentication-middleware (users) echo-user-handler)]

    (testing "garbage is not a token"
      (let [resp (handler {:uri "/x" :headers {"authorization" "Bearer not-a-real-jwt"}})]
        (is (= 401 (:status resp)))
        (is (nil? (get-in resp [:body :user])) "and no identity is manufactured")))

    (testing "a token signed with the wrong secret is not a token"
      (let [forged (buddy.sign.jwt/sign {:sub "1" :email "e@x.c" :role "admin"}
                                        "an-attackers-secret-of-sufficient-length"
                                        {:alg :hs256})
            resp   (handler {:uri "/x" :headers {"authorization" (str "Bearer " forged)}})]
        (is (= 401 (:status resp)))))

    (testing "no token at all"
      (is (= 401 (:status (handler {:uri "/x"})))))))

(deftest ^:unit jwt-authentication-accepts-a-token-this-system-issued
  ;; The round trip, through the real signing path — the claims the middleware
  ;; reads have to be the ones create-jwt-token writes. It read :user-id from
  ;; the wrapper map; the id is :sub, inside :claims. So even a valid token
  ;; produced {:id nil :email nil :role nil}.
  (let [id      (java.util.UUID/randomUUID)
        user    {:id id :email "real@example.com" :role :admin :active true}
        token   (wagoe.user.shell.auth/create-jwt-token user 1 (java.util.UUID/randomUUID))
        handler (sut/jwt-authentication-middleware (users user) echo-user-handler)
        resp    (handler {:uri "/x" :headers {"authorization" (str "Bearer " token)}})]
    (is (= 200 (:status resp)))
    (is (= :jwt (get-in resp [:body :auth-type])))
    (is (= id (get-in resp [:body :user :id])) "the id survives the round trip")
    (is (= "real@example.com" (get-in resp [:body :user :email])))
    (is (= :admin (get-in resp [:body :user :role]))
        "and the role comes back a keyword, as the rest of the codebase uses it")))

(deftest ^:unit ^:security jwt-authentication-refuses-a-deactivated-or-gone-user
  ;; The user a JWT names is read, as a session's is (BOU-668).
  (let [id    (java.util.UUID/randomUUID)
        user  {:id id :email "real@example.com" :role :user}
        token (wagoe.user.shell.auth/create-jwt-token user 1 (java.util.UUID/randomUUID))
        call  (fn [svc]
                ((sut/jwt-authentication-middleware svc echo-user-handler)
                 {:uri "/x" :headers {"authorization" (str "Bearer " token)}}))]
    (is (= 401 (:status (call (users (assoc user :active false))))) "deactivated")
    (is (= 401 (:status (call (users)))) "deleted")
    (testing "and the global pass sets no :user for it"
      (is (nil? (get-in (((sut/authenticate-if-present (users (assoc user :active false))) echo-user-handler)
                         {:uri "/x" :headers {"authorization" (str "Bearer " token)}})
                        [:body :user]))))))

;; ===========================================================================
;; BOU-373: authentication that enriches without rejecting
;; ===========================================================================

(defn- echo-handler
  "Hands the request back as the body, so a test can see what the middleware
   put on it."
  [request]
  {:status 200 :body request})

(deftest ^:unit authenticate-if-present-never-rejects
  ;; The point of this middleware. It runs on every request, including
  ;; /health and public pages, so it must never be the thing that answers 401 —
  ;; that stays with the per-route guards. Its whole job is to put :user on the
  ;; request when it honestly can, so that tenant membership enrichment, which
  ;; runs after it and reads [:user :id], has something to read (BOU-373).
  (let [handler ((sut/authenticate-if-present ::no-service) echo-handler)]

    (testing "no credentials — passes through untouched"
      (let [resp (handler {:uri "/health"})]
        (is (= 200 (:status resp)))
        (is (nil? (:user (:body resp))) "nothing to authenticate, so no :user")
        (is (nil? (:auth-type (:body resp))))))

    (testing "an unparseable bearer token does not become a 401"
      ;; A bad token on a public route is not this middleware's business. A
      ;; route that needs a user still gets none, and its own guard rejects.
      (let [resp (handler {:uri     "/public"
                           :headers {"authorization" "Bearer not-a-real-jwt"}})]
        (is (= 200 (:status resp)) "rejection belongs to the per-route guard")
        (is (nil? (:user (:body resp))) "and an invalid token yields no user")))))

(deftest ^:unit authenticate-if-present-sets-user-from-a-valid-jwt
  ;; A real token rather than a stubbed validator: stubbing means writing down
  ;; what I believe the validator returns, and an earlier draft of this test
  ;; encoded the shape BOU-374 turned out to be a bug.
  (let [id      (java.util.UUID/randomUUID)
        user    {:id id :email "a@b.c" :role :admin :active true}
        token   (wagoe.user.shell.auth/create-jwt-token user 1 (java.util.UUID/randomUUID))
        handler ((sut/authenticate-if-present (users user)) echo-handler)
        request (:body (handler {:uri     "/x"
                                 :headers {"authorization" (str "Bearer " token)}}))]
    (is (= user (:user request)))
    (is (= :jwt (:auth-type request)))
    (is (some? (get-in request [:user :id]))
        "wrap-tenant-membership reads exactly this path")))

(deftest ^:unit authenticate-if-present-sets-user-from-a-valid-session
  (let [;; The one method the session path calls; the others are not
        ;; reachable from here.
        service #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify wagoe.user.ports/IUserService
          (validate-session [_ _] {:user-id 7 :user {:id 7 :email "s@b.c" :role :user :active true}}))
        handler ((sut/authenticate-if-present service) echo-handler)
        request (:body (handler {:uri "/x" :cookies {"__Host-session-token" {:value "tok"}}}))]
    (is (= {:id 7 :email "s@b.c" :role :user :active true} (:user request)))
    (is (= :session (:auth-type request)))))

;; ===========================================================================
;; Credentials must not ride along on the request
;; ===========================================================================

(deftest ^:unit ^:security session-authentication-strips-credentials-from-user
  ;; find-user-by-id selects mfa_secret and mfa_backup_codes, and
  ;; get-user-by-id drops only :password-hash — so the MFA credentials reached
  ;; :user. That was contained while authentication was per-route; BOU-373 put
  ;; this middleware on every request, which would have handed an MFA secret to
  ;; public handlers and to any application middleware downstream.
  (let [stored  {:id 7 :email "s@b.c" :role :user :active true
                 :password-hash          "$2a$hash"
                 :mfa-secret             "JBSWY3DPEHPK3PXP"
                 :mfa-backup-codes       ["11111111" "22222222"]
                 :mfa-backup-codes-used  ["33333333"]
                 :mfa-enabled            true}
        service #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify wagoe.user.ports/IUserService
          (validate-session [_ _] {:user-id 7 :user stored}))
        request (:body (((sut/authenticate-if-present service) echo-handler)
                        {:uri "/x" :cookies {"__Host-session-token" {:value "tok"}}}))]
    (is (= 7 (get-in request [:user :id])) "the identity still arrives")
    (is (true? (get-in request [:user :mfa-enabled]))
        "and whether MFA is on is not itself a secret")
    (doseq [k [:password-hash :mfa-secret :mfa-backup-codes :mfa-backup-codes-used]]
      (is (nil? (get-in request [:user k]))
          (str k " must not reach a handler")))))

(deftest ^:unit ^:security session-authentication-does-not-log-the-token
  ;; A session token is a bearer credential (BOU-556); not even a prefix is logged.
  (let [token   "sess-7f3c9a1b2d4e6f8091a2b3c4d5e6f708"
        prefix  (subs token 0 8)
        request {:uri "/x" :cookies {"__Host-session-token" {:value token}}}]
    (doseq [[label validate] [["valid session" (constantly {:user-id 7 :user {:id 7 :active true}})]
                              ["invalid session" (constantly nil)]
                              ["validation throws" (fn [_] (throw (ex-info "db down" {:type :internal-error})))]]
            [mw-label wrap] [["session" #(sut/session-authentication-middleware % echo-handler)]
                             ["flexible" #((sut/flexible-authentication-middleware %) echo-handler)]]]
      (let [service #_{:clj-kondo/ignore [:missing-protocol-method]}
            (reify wagoe.user.ports/IUserService
              (validate-session [_ t] (validate t)))]
        (log-test/with-log
          ;; A failed lookup propagates now (BOU-666).
          (try ((wrap service) request) (catch clojure.lang.ExceptionInfo _))
          (is (seq (log-test/the-log)) "the attempt is still logged")
          (is (not-any? #(str/includes? (str (:message %)) prefix) (log-test/the-log))
              (str mw-label " middleware, " label ": token logged")))))))

(deftest ^:unit flexible-authentication-does-not-revalidate-an-authenticated-request
  ;; user, admin and workflow routes carry flexible-authentication-middleware.
  ;; With BOU-373 the global pass has already validated the same credentials by
  ;; the time those run, and validate-session is not free: it
  ;; reads the session, writes the access time, then fetches the user. Doing it
  ;; twice per request doubles that for no gain.
  (let [calls   (atom 0)
        service #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify wagoe.user.ports/IUserService
          (validate-session [_ _] (swap! calls inc) {:user-id 7 :user {:id 7 :active true}}))
        route   ((sut/flexible-authentication-middleware service) echo-handler)]

    (testing "already authenticated — the route-level pass is a no-op"
      (let [resp (route {:uri "/x" :user {:id 7} :auth-type :session
                         :cookies {"__Host-session-token" {:value "tok"}}})]
        (is (= 200 (:status resp)))
        (is (= {:id 7} (:user (:body resp))) "the identity is left as it was")
        (is (zero? @calls) "and the session is not validated a second time")))

    (testing "not authenticated — it still does the work, and still rejects"
      (reset! calls 0)
      (is (= 200 (:status (route {:uri "/x" :cookies {"__Host-session-token" {:value "tok"}}}))))
      (is (= 1 @calls) "no short-circuit when nothing has authenticated yet")
      (is (= 401 (:status (route {:uri "/x"}))) "and no credentials is still a 401"))))

;; ===========================================================================
;; BOU-682: what a handler throws is not an authentication failure
;; ===========================================================================

(defn- through-error-mapping
  "`handler` behind the platform's error handler, as a route is."
  [handler request]
  (http-interceptors/run-http-interceptors
   handler [http-interceptors/http-correlation-header http-interceptors/http-error-handler]
   request {}))

(deftest ^:unit ^:security a-handler-exception-is-not-a-401
  ;; The middleware wrapped its handler in the try that catches a failed
  ;; validation, so a :conflict or a database error answered 401 and was
  ;; logged as an authentication failure.
  (let [id      (java.util.UUID/randomUUID)
        user    {:id id :email "real@example.com" :role :user :active true}
        token   (wagoe.user.shell.auth/create-jwt-token user 1 (java.util.UUID/randomUUID))
        service #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify wagoe.user.ports/IUserService
          (get-user-by-id [_ _] user)
          (validate-session [_ _] {:user-id id :user user})
          wagoe.user.ports/IJwtSessions
          (jwt-session-live? [_ _ _] true))
        jwt     {:uri "/api/x" :request-method :post :headers {"authorization" (str "Bearer " token)}}
        session {:uri "/api/x" :request-method :post :cookies {"__Host-session-token" {:value "tok"}}}]
    (doseq [[label thrown status] [["a :conflict" (ex-info "Email taken" {:type :conflict}) 409]
                                   ["a database error" (java.sql.SQLException. "connection reset") 500]]
            [mw-label wrap request] [["jwt" #(sut/jwt-authentication-middleware service %) jwt]
                                     ["session" #(sut/session-authentication-middleware service %) session]
                                     ["flexible, jwt" #((sut/flexible-authentication-middleware service) %) jwt]
                                     ["flexible, session" #((sut/flexible-authentication-middleware service) %) session]]]
      (testing (str mw-label ": " label)
        (log-test/with-log
          (let [resp (through-error-mapping (wrap (fn [_] (throw thrown))) request)]
            (is (= status (:status resp)))
            (is (not (log-test/logged? 'wagoe.user.shell.middleware :warn Throwable #"validation failed"))
                "and it is not logged as an authentication failure")))))))

(deftest ^:unit ^:security a-failed-lookup-is-not-a-401
  ;; A database error while reading the session or the token's user answered
  ;; 401, telling a signed-in user they were not (BOU-666).
  (let [id      (java.util.UUID/randomUUID)
        token   (wagoe.user.shell.auth/create-jwt-token {:id id :email "a@b.c" :role :user} 1)
        down    (java.sql.SQLException. "connection refused")
        service #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify wagoe.user.ports/IUserService
          (get-user-by-id [_ _] (throw down))
          (validate-session [_ t]
            (if (= t "revoked")
              (throw (ex-info "Session invalid" {:type :session-invalid :reason :inactive}))
              (throw down))))
        jwt     {:uri "/api/x" :headers {"authorization" (str "Bearer " token)}}
        session (fn [t] {:uri "/api/x" :cookies {"__Host-session-token" {:value t}}})]
    (doseq [[label wrap request] [["jwt" #(sut/jwt-authentication-middleware service %) jwt]
                                  ["session" #(sut/session-authentication-middleware service %) (session "tok")]
                                  ["flexible, session" #((sut/flexible-authentication-middleware service) %) (session "tok")]
                                  ["global, session" (sut/authenticate-if-present service) (session "tok")]]]
      (testing label
        (is (= 500 (:status (through-error-mapping (wrap echo-handler) request))))))
    (testing "a refused session is still a 401"
      (is (= 401 (:status ((sut/session-authentication-middleware service echo-handler) (session "revoked"))))))
    (testing "a token no issued one looks like is a 401, never looked up"
      (is (= 401 (:status ((sut/session-authentication-middleware service echo-handler) (session "%00"))))))))

(deftest ^:unit the-claims-only-arity-warns-once
  (reset! @#'sut/claims-only-warned? false)
  (log-test/with-log
    (sut/jwt-authentication-middleware echo-user-handler)
    (sut/protect-with-jwt echo-user-handler)
    (sut/jwt-authentication-middleware echo-user-handler)
    (is (= 1 (count (filter #(and (= :warn (:level %)) (str/includes? (str (:message %)) "deprecated"))
                            (log-test/the-log)))))))

(deftest ^:unit ^:security a-service-without-jwt-sessions-lets-no-jwt-through
  ;; Fails closed: it cannot tell a revoked session's token apart (BOU-1006)
  (let [user  {:id (java.util.UUID/randomUUID) :email "a@b.c" :role :user :active true}
        token (wagoe.user.shell.auth/create-jwt-token user 1 (java.util.UUID/randomUUID))
        svc   #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify wagoe.user.ports/IUserService (get-user-by-id [_ _] user))]
    (is (= 401 (:status ((sut/jwt-authentication-middleware svc echo-user-handler)
                         {:uri "/x" :headers {"authorization" (str "Bearer " token)}}))))))

(deftest ^:unit ^:security a-request-without-credentials-logs-no-cookie-value
  ;; BOU-1244. A session cookie under the other mode's name is no credential
  ;; either, so its token was logged too.
  (let [values  ["ada@example.test" "live-session-token"]
        request {:uri            "/web/profile"
                 :request-method :get
                 :headers        {"cookie" "remembered-email=ada@example.test; session-token=live-session-token"}
                 :cookies        {"remembered-email" {:value "ada@example.test"}
                                  "session-token"    {:value "live-session-token"}}}]
    (doseq [[what middleware] {"flexible" sut/flexible-authentication-middleware
                               "session"  sut/session-authentication-middleware}]
      (testing what
        (log-test/with-log
          (is (= 302 (:status ((middleware ::no-service identity) request))))
          (let [text (str/join "\n" (map :message (log-test/the-log)))]
            (is (str/includes? text "remembered-email") "the names are logged")
            (doseq [value values]
              (is (not (str/includes? text value))))))))))
