(ns wagoe.user.shell.oidc
  "OpenID Connect sign-in: authorization code flow with PKCE.

   The pending sign-in (state, nonce, code verifier) travels in an encrypted,
   short-lived cookie rather than server state, so any replica can finish what
   another started. Discovery documents and key sets are cached per process.

   Every step returns {:ok …} or {:error {:type :oidc/… :message …}}; only a
   bad configuration throws, at boot."
  (:require [wagoe.user.core.user :as user-core]
            [wagoe.platform.database :as db]
            [wagoe.core.utils.text :as text]
            [buddy.core.codecs :as codecs]
            [buddy.core.keys :as keys]
            [buddy.sign.jws :as jws]
            [cheshire.core :as json]
            [clj-http.client :as http]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [wagoe.user.core.audit :as audit-core]
            [wagoe.user.core.authentication :as auth-core]
            [wagoe.user.core.mfa :as mfa-core]
            [wagoe.user.core.oidc :as oidc]
            [wagoe.user.ports :as ports]
            [wagoe.user.shell.auth :as auth]
            [wagoe.user.shell.lockout :as lockout]
            [wagoe.user.shell.memberships :as memberships]
            [wagoe.user.shell.sealed :as sealed])
  (:import (com.fasterxml.jackson.core JsonProcessingException)
           (java.net URLEncoder)
           (java.nio.charset StandardCharsets)
           (java.time Instant)))

(def pending-ttl-seconds
  "How long a browser has at the provider, or at the MFA prompt."
  600)

(def ^:private cache-ttl-ms (* 60 60 1000))

(def ^:private forced-jwks-refresh-ms
  "Least time between refetches of a key set for an unknown kid, so a stream
   of forged tokens cannot turn into a stream of requests to the provider."
  30000)

(defrecord OidcClient [settings auth-service audit-repository identity-repository key cache memberships])

;; =============================================================================
;; Sealed cookies
;; =============================================================================

(defn- now-epoch [] (.getEpochSecond (Instant/now)))

(defn seal
  "Encrypt `claims` for a cookie of kind `typ` that expires in `ttl` seconds."
  [client typ claims ttl]
  (sealed/seal (:key client) typ claims ttl))

(defn unseal
  "The claims of a sealed cookie of kind `typ`, or nil when it is absent,
   forged, expired, or sealed for another step — a pending sign-in is not an
   MFA ticket."
  [client typ value]
  (sealed/unseal (:key client) typ value))

(defn- basic-auth-header
  "client_secret_basic: id and secret are form-urlencoded before Base64
   (RFC 6749 §2.3.1), which clj-http's :basic-auth does not do."
  [client-id client-secret]
  (let [enc #(URLEncoder/encode (str %) "UTF-8")]
    (str "Basic " (codecs/bytes->b64-str (codecs/str->bytes (str (enc client-id) ":" (enc client-secret)))))))

;; =============================================================================
;; HTTP
;; =============================================================================

(defn- request-json [req]
  (try
    (let [{:keys [status body]} (http/request (merge {:throw-exceptions   false
                                                      :socket-timeout     5000
                                                      :connection-timeout 5000
                                                      :accept             :json
                                                      :as                 :string}
                                                     req))]
      (if (= 200 status)
        {:ok (json/parse-string body true)}
        {:error {:type :oidc/http-error :message "Provider answered with an error"
                 :status status :url (:url req)}}))
    ;; Its message quotes the body, which may hold a token; the error is logged
    (catch JsonProcessingException e
      {:error {:type :oidc/http-error :message "Provider answered with unreadable JSON"
               :url (:url req) :cause (.getName (class e))}})
    (catch Exception e
      {:error {:type :oidc/http-error :message "Provider unreachable"
               :url (:url req) :cause (ex-message e)}})))

(defn- cached [client k url fetch]
  (let [hit (get-in @(:cache client) [k url])]
    (if (and hit (< (- (System/currentTimeMillis) (:at hit)) cache-ttl-ms))
      {:ok (:value hit)}
      (let [r (fetch)]
        (when-let [v (:ok r)]
          (swap! (:cache client) assoc-in [k url] {:value v :at (System/currentTimeMillis)}))
        r))))

(defn discovery
  "The provider's discovery document, cached for an hour."
  [client provider]
  (let [issuer (:issuer provider)]
    (cached client :discovery issuer
            #(let [r (request-json {:method :get
                                    :url    (str issuer "/.well-known/openid-configuration")})]
               (if (:ok r) (oidc/check-discovery (:ok r) issuer) r)))))

(defn- jwks [client uri force?]
  (let [hit (get-in @(:cache client) [:jwks uri])]
    (when (and force? hit (> (- (System/currentTimeMillis) (:at hit)) forced-jwks-refresh-ms))
      (swap! (:cache client) update :jwks dissoc uri))
    (cached client :jwks uri #(request-json {:method :get :url uri}))))

;; =============================================================================
;; Id token
;; =============================================================================

(defn- verify-signature
  "The id token's claims, once its signature checks out against the provider's
   key set. Refetches the set once for a kid it does not know: key rotation."
  [client discovery-doc id-token]
  (let [header (try (jws/decode-header id-token) (catch Exception _ nil))
        uri    (:jwks_uri discovery-doc)
        pick   (fn [force?]
                 (let [ks (jwks client uri force?)]
                   (if (:error ks) ks (oidc/select-jwk (:ok ks) header))))
        jwk    (when header
                 (let [r (pick false)]
                   (if (= :oidc/unknown-key (get-in r [:error :type])) (pick true) r)))]
    (cond
      (nil? header) {:error {:type :oidc/invalid-token :message "Id token rejected" :reason :malformed}}
      (:error jwk)  jwk
      :else
      (try
        (let [alg     (keyword (text/lower-case (name (:alg header))))
              payload (jws/unsign id-token (keys/jwk->public-key (:ok jwk)) {:alg alg})]
          {:ok (json/parse-string (String. ^bytes payload StandardCharsets/UTF_8) true)})
        (catch Exception _
          {:error {:type :oidc/invalid-token :message "Id token rejected" :reason :signature}})))))

(defn- exchange-code [client provider discovery-doc code verifier]
  (let [{:keys [client-id client-secret token-endpoint-auth]} provider
        basic? (and client-secret (not= :post token-endpoint-auth))
        form   {:grant_type    "authorization_code"
                :code          code
                :redirect_uri  (oidc/redirect-uri (get-in client [:settings :base-url]) (:id provider))
                :code_verifier verifier}
        r      (request-json
                (if basic?
                  {:method :post :url (:token_endpoint discovery-doc) :form-params form
                   :headers {"Authorization" (basic-auth-header client-id client-secret)}}
                  {:method :post :url (:token_endpoint discovery-doc)
                   :form-params (cond-> (assoc form :client_id client-id)
                                  client-secret (assoc :client_secret client-secret))}))]
    (cond
      (:error r)                    (assoc-in r [:error :type] :oidc/token-exchange-failed)
      (str/blank? (:id_token (:ok r))) {:error {:type :oidc/token-exchange-failed
                                                :message "Token response has no id_token"}}
      :else                         {:ok (:id_token (:ok r))})))

;; =============================================================================
;; Signing in
;; =============================================================================

(defn- provider [client provider-id]
  (get-in client [:settings :providers provider-id]))

(def ^:private unknown-provider
  {:error {:type :not-found :message "Unknown sign-in provider"}})

(defn start
  "Begin a sign-in. Returns {:ok {:location url :cookie sealed-pending}}."
  [client provider-id return-to]
  (if-let [p (provider client provider-id)]
    (let [d (discovery client p)]
      (if (:error d)
        d
        (let [pending {:provider      provider-id
                       :state         (auth/generate-session-token)
                       :nonce         (auth/generate-session-token)
                       :code-verifier (auth/generate-session-token)
                       :return-to     return-to}]
          {:ok {:location (oidc/authorization-url
                           (:ok d) p
                           (assoc pending :redirect-uri
                                  (oidc/redirect-uri (get-in client [:settings :base-url]) provider-id)))
                :cookie   (seal client :pending pending pending-ttl-seconds)}})))
    unknown-provider))

(defn- write-audit! [client entry provider-id]
  (when-let [repo (:audit-repository client)]
    (ports/create-audit-log repo (assoc entry :metadata {:method "oidc" :provider provider-id}))))

(defn- audit!
  "Record the sign-in. A refusal, and the attempt counted with it, stays though
   a caller throws on it (BOU-1248)."
  [client user login-context provider-id success? message]
  (when-not success? (db/keep-writes!))
  (when user
    (write-audit! client
                  (audit-core/login-audit-entry (:id user) (:email user)
                                                (:ip-address login-context) (:user-agent login-context)
                                                success? message)
                  provider-id)))

(defn- link-identity!
  "Link the identity if this sign-in is what links it, else note its use."
  [client user {:keys [identity link?]} now]
  (let [repo (:identity-repository client)]
    ;; Another tab may have linked it while this one waited for the second factor.
    (if (and link? (nil? (ports/find-identity repo (:issuer identity) (:subject identity))))
      (ports/link-identity repo (assoc identity :user-id (:id user)))
      (ports/touch-identity repo (:issuer identity) (:subject identity) now))))

(defn- finish!
  "Record the login, link the identity if this sign-in is what links it, and
   open a session — the same session a password login gets."
  [client user {:keys [provider-id link?] :as sign-in} login-context]
  (let [{:keys [user-repository session-repository]} (:auth-service client)
        now     (Instant/now)
        risk    (auth-core/analyze-login-risk user login-context
                                              (ports/find-sessions-by-user session-repository (:id user))
                                              now)]
    (link-identity! client user sign-in now)
    (ports/update-user user-repository (assoc (auth-core/prepare-successful-login-updates user now) :id (:id user)))
    (let [{:keys [session]} (auth/open-session! (:auth-service client) user risk login-context now)]
      (audit! client user login-context provider-id true nil)
      (log/info "OIDC sign-in" {:user-id (:id user) :provider provider-id :linked? (boolean link?)})
      {:ok {:outcome   :signed-in
            :user      (user-core/without-credentials user)
            :session   session
            :return-to (:return-to sign-in)}})))

(defn- email-accounts
  "What `emails` find for a provider's sign-in: tenant `t`'s account, else the
   only account of the email, and whether some email had several (BOU-995)."
  [user-repository t emails]
  (if t
    {:user (some #(auth/account-in-tenant user-repository t %) emails)}
    (let [found (map #(auth/accounts-of user-repository %) emails)]
      {:user (some user-core/sole found) :several? (boolean (some next found))})))

(defn- refused?
  "Whether a provider's sign-in takes no account: the linked one is another
   tenant's, or no account was found and the email has several (BOU-995)."
  [linked t email-user several?]
  (boolean (or (and linked t (not= (str t) (str (:tenant-id linked))))
               (and (nil? linked) (nil? email-user) several?))))

(defn- account
  "The account for verified `claims`, created when the provider allows it, of
   no tenant: a header or host never puts a new account in a tenant (BOU-995).
   Returns {:ok {:user u :link? bool}} or an error."
  [client p claims login-context]
  (let [{:keys [user-repository]} (:auth-service client)
        repo   (:identity-repository client)
        found  (ports/find-identity repo (:iss claims) (:sub claims))
        linked (when found (ports/find-user-by-id user-repository (:user-id found)))
        email  (oidc/verified-email claims p)
        ;; Signing in on one tenant's URL opens that tenant's account only (BOU-995)
        t      (:tenant-id login-context)]
    ;; A link to a user who is gone would refuse this subject for good: drop it
    ;; and resolve as if it had never been made.
    (when (and found (nil? linked))
      (log/warn "Dropping OIDC link to a missing user" {:user-id (:user-id found) :provider (:id p)})
      (ports/unlink-identity repo (:iss claims) (:sub claims)))
    (let [;; Emails are stored as registered; try the provider's casing first.
          {email-user :user several? :several?}
          (when (and email (nil? linked))
            (email-accounts user-repository t (distinct [(:email claims) email])))
          decision   (if (refused? linked t email-user several?)
                       {:error {:type :oidc/no-account :message "No account matches this sign-in"}}
                       (oidc/resolve-account
                        {:linked-user        linked
                         :email-user         email-user
                         :email-user-linked? (boolean
                                              (when email-user
                                                (some #(= (:iss claims) (:issuer %))
                                                      (ports/find-identities-by-user repo (:id email-user)))))
                         ;; Asked only when it could decide (BOU-1008)
                         :email-user-tenant-admin? (when (and email-user (:link-by-email? p) (not= :admin (:role email-user)))
                                                     (memberships/admin-anywhere? (:memberships client) (:id email-user)))
                         :claims             claims
                         :provider           p}))]
      (case (:action decision)
        :login {:ok {:user (:user decision) :link? false}}
        :link  {:ok {:user (:user decision) :link? true}}
        :create
        (if-let [user (try
                        (ports/create-user user-repository
                                           (assoc (:user-data decision)
                                                  ;; Signs in through its provider; nobody knows this password.
                                                  :password-hash (auth/hash-password (auth/generate-session-token))))
                        ;; The email still belongs to a deactivated, soft-deleted account.
                        (catch Exception e
                          (log/warn "OIDC account creation refused" {:provider (:id p) :cause (ex-message e)})
                          nil))]
          (do (write-audit! client
                            (audit-core/create-user-audit-entry
                             nil "system" user (:ip-address login-context) (:user-agent login-context))
                            (:id p))
              {:ok {:user user :link? true}})
          {:error {:type :oidc/account-unavailable :message "Account is not available"}})
        decision))))

(defn- sign-in-user
  "Apply the account rules a password login applies, then either open the
   session or ask for the second factor."
  [client user sign-in login-context]
  (let [allowed   (auth-core/should-allow-login-attempt? user nil (Instant/now))
        ;; The provider vouches for the person; the second factor is still
        ;; ours to ask for, by the same rule as a password login.
        mfa       (when (:allowed? allowed)
                    (mfa-core/determine-mfa-requirement
                     user true nil nil
                     (auth/mfa-required? (:auth-service client) user
                                         (assoc login-context :provider (:provider-id sign-in)))))]
    (cond
      (not (:allowed? allowed))
      (do (audit! client user login-context (:provider-id sign-in) false (:reason allowed))
          {:error {:type :oidc/account-unavailable :message (:reason allowed)}})

      ;; Linked all the same: a just-created account would otherwise be
      ;; unreachable once the hook waives MFA, with link-by-email? off.
      (:requires-enrolment? mfa)
      (do (link-identity! client user sign-in (Instant/now))
          (audit! client user login-context (:provider-id sign-in) false (:reason mfa))
          {:error {:type :oidc/mfa-enrolment-required :message (:reason mfa)}})

      (:requires-mfa? mfa)
      {:ok {:outcome :mfa-required
            :user    user
            :cookie  (seal client :mfa (assoc sign-in :user-id (str (:id user))) pending-ttl-seconds)}}

      :else
      (finish! client user sign-in login-context))))

(defn callback
  "Finish a sign-in from the provider's redirect.

   `params` are the callback's query params, `pending-cookie` the value start
   set. Returns {:ok {:outcome :signed-in :user … :session … :return-to …}},
   {:ok {:outcome :mfa-required :cookie …}}, or an error."
  [client provider-id params pending-cookie login-context]
  (let [p       (provider client provider-id)
        checked (if p
                  (oidc/check-callback (unseal client :pending pending-cookie) provider-id params (now-epoch))
                  unknown-provider)]
    (if (:error checked)
      checked
      (let [{:keys [code pending]} (:ok checked)
            d      (discovery client p)
            token  (if (:error d) d (exchange-code client p (:ok d) code (:code-verifier pending)))
            signed (if (:error token) token (verify-signature client (:ok d) (:ok token)))
            claims (if (:error signed)
                     signed
                     (oidc/validate-claims (:ok signed)
                                           ;; Exactly as discovery states it, trailing slash and all.
                                           {:issuer    (:issuer (:ok d))
                                            :client-id (:client-id p)
                                            :nonce     (:nonce pending)
                                            :now-epoch (now-epoch)
                                            :skew-seconds (:clock-skew-seconds p)}))
            acct   (if (:error claims) claims (account client p (:ok claims) login-context))]
        (if (:error acct)
          acct
          (let [c (:ok claims)]
            (sign-in-user client (get-in acct [:ok :user])
                          {:provider-id provider-id
                           :link?       (get-in acct [:ok :link?])
                           :identity    {:provider provider-id
                                         :issuer   (:iss c)
                                         :subject  (:sub c)
                                         :email    (:email c)}
                           :return-to   (:return-to pending)}
                          login-context)))))))

(defn complete-mfa
  "Finish a sign-in that stopped for the second factor."
  [client mfa-cookie code login-context]
  (let [sign-in (unseal client :mfa mfa-cookie)
        {:keys [user-repository auth-config]} (:auth-service client)
        user    (some->> (:user-id sign-in) parse-uuid (ports/find-user-by-id user-repository))
        allowed (when user (auth-core/should-allow-login-attempt? user nil (Instant/now)))]
    (cond
      (nil? user)
      {:error {:type :oidc/state-expired :message "Sign-in expired"}}

      (not (:allowed? allowed))
      {:error {:type :oidc/account-unavailable :message (:reason allowed)}}

      :else
      (let [claim (lockout/claim-attempts! user-repository auth-config (:id user) 1 (Instant/now))]
        (cond
          (not (:claimed? claim))
          {:error (assoc (lockout/locked-error (:retry-after claim)) :type :oidc/account-unavailable)}

          (:valid? (auth/verify-second-factor! (:auth-service client) user code))
          (finish! client user sign-in login-context)

          :else
          (do (audit! client user login-context (:provider-id sign-in) false "Invalid MFA code")
              {:error {:type :oidc/mfa-failed :message "Invalid MFA code"}}))))))

;; =============================================================================
;; Construction
;; =============================================================================

(defn create-oidc-client
  "Build the client. Throws :configuration-error on bad settings or no secret.

   `secret` keys the sealed cookies; the wiring passes JWT_SECRET unless the
   settings carry :state-secret."
  [{:keys [settings secret auth-service audit-repository identity-repository membership-services]}]
  (let [r (oidc/normalize-settings settings)]
    (when (:error r)
      (throw (ex-info (get-in r [:error :message]) (:error r))))
    (when (< (count (str secret)) 32)
      (throw (ex-info "OIDC needs a secret of at least 32 characters for its cookies"
                      {:type :configuration-error})))
    (->OidcClient (:ok r) auth-service audit-repository identity-repository
                  (sealed/derive-key "wagoe.user.oidc" secret)
                  (atom {})
                  ;; The tenant module's, when on: whom a link by email must refuse (BOU-1008)
                  (first membership-services))))
