(ns wagoe.core.utils.pii-redaction-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [wagoe.core.utils.pii-redaction :as pii]))

(deftest ^:unit normalize-key-name-test
  (testing "Normalizes various key types to lowercase strings"
    (is (= "password" (pii/normalize-key-name :Password)))
    (is (= "email" (pii/normalize-key-name "Email")))
    (is (= "user-id" (pii/normalize-key-name :user-id)))))

(deftest ^:unit default-redaction-keys-test
  (testing "Default key set includes common sensitive keys"
    (is (contains? pii/default-redact-keys "password"))
    (is (contains? pii/default-redact-keys "token"))
    (is (contains? pii/default-redact-keys "email"))))

(deftest ^:unit email-masking-test
  (testing "Email masking preserves domain and masks local part"
    (is (= "u***@example.com" (pii/mask-email "user@example.com")))
    (is (= "a***@example.com" (pii/mask-email "a@example.com")))
    (is (= "[REDACTED]" (pii/mask-email "not-an-email")))
    (is (= "[REDACTED]" (pii/mask-email "P@ssw0rd!")) "a password typed in the email field")
    (is (= "a***@mail.example.co.uk" (pii/mask-email "a.b@mail.example.co.uk")))
    (is (str/starts-with? (pii/mask-email (str "a@" (str/join "." (repeat 100000 "a")))) "a***@a.a")
        "a long domain does not overflow the stack")))

(deftest ^:unit redact-pii-basic-test
  (testing "Redacts values by key with default state"
    (let [state (pii/build-redact-state {:redact {}})
          data  {:password "secret"
                 :token    "abc"
                 :email    "user@example.com"
                 :safe     "ok"}
          out   (pii/redact-pii data state)]
      (is (= "[REDACTED]" (:password out)))
      (is (= "[REDACTED]" (:token out)))
      (is (re-find #".*\*\*\*@example\.com$" (:email out)))
      (is (= "ok" (:safe out))))))

(deftest ^:unit redact-pii-additional-keys-test
  (testing "Redacts additional configured keys"
    (let [state (pii/build-redact-state {:redact {:additional-keys [:custom]}})
          data  {:custom "val"
                 :other  "keep"}
          out   (pii/redact-pii data state)]
      (is (= "[REDACTED]" (:custom out)))
      (is (= "keep" (:other out))))))

(deftest ^:unit redact-pii-disable-email-masking-test
  (testing "Email is not masked when :mask-email? is false"
    (let [state (pii/build-redact-state {:redact {:mask-email? false}})
          data  {:email "user@example.com"}
          out   (pii/redact-pii data state)]
      (is (= "user@example.com" (:email out))))))

(deftest ^:unit redact-pii-nested-structures-test
  (testing "Redacts PII in nested structures"
    (let [state (pii/build-redact-state {:redact {}})
          data  {:user {:password "secret"
                        :name     "John"}
                 :tags   ["a" "b"]}
          out   (pii/redact-pii data state)]
      (is (= "[REDACTED]" (get-in out [:user :password])))
      (is (= "John" (get-in out [:user :name])))
      (is (= ["a" "b"] (:tags out))))))

(deftest ^:unit apply-redaction-test
  (testing "Applies redaction to :extra and :tags"
    (let [context {:extra {:password "pw"
                           :safe     "ok"}
                   :tags  {:token "tok"
                           :env   "prod"}}
          out     (pii/apply-redaction context {})]
      (is (= "[REDACTED]" (get-in out [:extra :password])))
      (is (= "ok" (get-in out [:extra :safe])))
      (is (= "[REDACTED]" (get-in out [:tags :token])))
      (is (= "prod" (get-in out [:tags :env]))))))

(deftest ^:unit apply-redaction-default-behavior-test
  (testing "Applies default redaction even without :redact key"
    (let [context {:extra {:password "secret"}}
          out     (pii/apply-redaction context {})]
      (is (= "[REDACTED]" (get-in out [:extra :password]))))))

(deftest ^:unit redact-pii-idempotence-test
  (testing "Redaction is idempotent"
    (let [state (pii/build-redact-state {:redact {}})
          data  {:password "secret"
                 :nested  {:email "user@example.com"
                           :token "abc"}
                 :safe    "ok"}
          once  (pii/redact-pii data state)
          twice (pii/redact-pii once state)]
      (is (= once twice))
      (is (= "ok" (:safe once))))))

(deftest ^:unit ^:security redact-for-log-test
  (let [out (pii/redact-for-log
             {:user-entity {:id               7
                            :email            "user@example.com"
                            :password-hash    "bcrypt+sha512$abc"
                            :mfa-secret       "JBSWY3DPEHPK3PXP"
                            :mfa-backup-codes ["11111111"]
                            :session_token    "tok"
                            :webhook-secret   "whsec"
                            :api-key          "key"}})]
    (testing "secrets are redacted by name, including -secret/-token/-hash suffixes"
      (doseq [k [:password-hash :mfa-secret :mfa-backup-codes :session_token :webhook-secret :api-key]]
        (is (= "[REDACTED]" (get-in out [:user-entity k])) (str k))))
    (testing "ids stay readable, emails are masked"
      (is (= 7 (get-in out [:user-entity :id])))
      (is (= "u***@example.com" (get-in out [:user-entity :email]))))))

(deftest ^:unit ^:security redact-for-log-key-names-test
  (testing "one-time codes, cookies and password confirmation, kebab and snake"
    (doseq [k [:mfa-code :mfa_code :verification-code :verification_code
               :backup-code :backup_code :confirmation-code :confirmation_code
               :cookie "set-cookie" :password-confirmation]]
      (is (= "[REDACTED]" (get (pii/redact-for-log {k "v"}) k)) (str k))))
  (testing "camelCase names are normalized before matching"
    (doseq [k ["passwordHash" "accessToken" "apiKey" :mfaSecret]]
      (is (= "[REDACTED]" (get (pii/redact-for-log {k "v"}) k)) (str k))))
  (testing "credential-bearing -key names are redacted"
    (doseq [k [:stripe-secret-key "x-api-key" "X-API-Key" :secret-key :aws-access-key :signing-key]]
      (is (= "[REDACTED]" (get (pii/redact-for-log {k "v"}) k)) (str k))))
  (testing "other -key, -code and -id names are left alone"
    (doseq [k [:idempotency-key :cache-key :api-key-id :public-key :status-code :country-code]]
      (is (= "v" (get (pii/redact-for-log {k "v"}) k)) (str k))))
  (testing "known non-secret hashes stay readable; csrf-token does not"
    (let [out (pii/redact-for-log {:content-hash "h1" :commit-hash "h2" :etag "e" :csrf-token "c"})]
      (is (= {:content-hash "h1" :commit-hash "h2" :etag "e" :csrf-token "[REDACTED]"} out)))))

(deftest ^:unit ^:security redact-for-log-walks-sets-and-java-maps-test
  (testing "maps inside a set are redacted"
    (is (= #{{:mfa-secret "[REDACTED]" :id 1}}
           (pii/redact-for-log #{{:mfa-secret "s" :id 1}}))))
  (testing "a java.util.Map is redacted"
    (is (= {"password" "[REDACTED]" "id" 1}
           (pii/redact-for-log (java.util.HashMap. {"password" "p" "id" 1})))))
  (testing "Sentry context gets the same non-secret allowance"
    (let [out (pii/apply-redaction {:extra {:content-hash "h" :csrf-token "c"}} {})]
      (is (= "h" (get-in out [:extra :content-hash])))
      (is (= "[REDACTED]" (get-in out [:extra :csrf-token]))))))

(deftest ^:unit ^:security redact-uri-test
  ;; BOU-1015: the session check's token is a credential in the path
  (is (= "/api/v1/sessions/[REDACTED]" (pii/redact-uri "/api/v1/sessions/abc.def-123")))
  (is (= "/api/sessions/[REDACTED]" (pii/redact-uri "/api/sessions/abc")))
  (is (= "/api/v1/sessions/[REDACTED]/" (pii/redact-uri "/api/v1/sessions/abc/")))
  (doseq [uri ["/api/v1/sessions" "/web/users/42/sessions/7/revoke" "/api/v1/users/9"]]
    (is (= uri (pii/redact-uri uri)) uri))
  (is (nil? (pii/redact-uri nil))))

(deftest ^:unit ^:security a-logged-uri-loses-its-session-token
  ;; BOU-1015: the log adapters redact every context through redact-pii
  (is (= {:uri "/api/v1/sessions/[REDACTED]" :url.path "/api/sessions/[REDACTED]"}
         (pii/redact-pii {:uri "/api/v1/sessions/tok" :url.path "/api/sessions/tok"}
                         (pii/build-redact-state {})))))

(deftest ^:unit ^:security redact-for-log-masks-addresses-everywhere-test
  ;; BOU-1246
  (is (= {:to ["j***@example.com"] :actor-email "a***@example.com" :subject "For j***@example.com" :id 1}
         (pii/redact-for-log {:to ["jan@example.com"] :actor-email "admin@example.com"
                              :subject "For jan@example.com" :id 1})))
  (testing "a password typed in the email field"
    (is (= {:email "[REDACTED]"} (pii/redact-for-log {:email "P@ssw0rd!"}))))
  (testing "a record kept on purpose keeps the address, not the secret"
    (is (= {:email "jan@example.com" :token "[REDACTED]"}
           (pii/redact-secrets {:email "jan@example.com" :token "t"})))))

(deftest ^:unit ^:security mask-emails-test
  (is (= "550 <j***@example.com>: refused; k***@example.com"
         (pii/mask-emails "550 <jan.jansen+x@example.com>: refused; k***@example.com")))
  (is (nil? (pii/mask-emails nil)))
  (is (= "at 10 @ home, @name" (pii/mask-emails "at 10 @ home, @name")))
  (testing "stays fast on long text without an address"
    (let [text (apply str (repeat 1000000 "a"))]
      (is (= text (deref (future (pii/mask-emails text)) 5000 :too-slow))))))

(deftest ^:unit ^:security mask-phone-test
  (is (= "***78" (pii/mask-phone "+31612345678")))
  (is (= "***78" (pii/mask-phone "whatsapp:+31 6 1234 5678")))
  (testing "stays fast on a long run of digits"
    (let [text (str (apply str (repeat 100000 "1")) "x")]
      (is (= "[REDACTED]" (deref (future (pii/mask-phone text)) 5000 :too-slow)))))
  (is (= "[REDACTED]" (pii/mask-phone "1234")))
  (is (= "[REDACTED]" (pii/mask-phone nil))))
