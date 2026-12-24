(ns wagoe.user.shell.login-log-secrets-test
  "A real login must not write the password hash or MFA secrets to the log (BOU-556)."
  (:require [support.test-db :as test-db]
            [wagoe.user.ports :as user-ports]
            [wagoe.user.shell.auth :as auth]
            [wagoe.user.shell.mfa :as mfa]
            [wagoe.user.shell.persistence :as persistence]
            [wagoe.user.shell.service :as user-service]
            [wagoe.user.shell.web-handlers :as web-handlers]
            [wagoe.user.totp-clock :as totp-clock]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.tools.logging.test :as log-test])
  (:import [java.util UUID]))

(use-fixtures :each totp-clock/frozen)

(def ^:private password "Correct-Horse-Battery-1!")
(def ^:private mfa-secret "MFASECRETVALUE7Q3Z")
(def ^:private backup-code "BACKUPCODE-93XK")
(def ^:private mfa-code "924613")

(defn- logged-text []
  (->> (log-test/the-log)
       (map (fn [{:keys [message throwable]}]
              (str message " " (some-> throwable ex-data pr-str))))
       (str/join "\n")))

(deftest ^:integration ^:security login-does-not-log-secrets
  (test-db/with-db "login_log"
    (fn [ctx]
      (let [_            (persistence/initialize-user-schema! ctx)
            user-repo    (persistence/create-user-repository ctx)
            session-repo (persistence/create-session-repository ctx)
            audit-repo   (persistence/create-audit-repository ctx {:default-limit 20 :max-limit 100})
            auth-svc     (auth/create-authentication-service user-repo session-repo nil {})
            service      (user-service/create-user-service user-repo session-repo audit-repo {} auth-svc)
            email        (str "log-secrets-" (UUID/randomUUID) "@example.com")
            hash         (auth/hash-password password)]
        (.create-user user-repo {:email            email
                                 :name             "Log Secrets"
                                 :role             :user
                                 :active           true
                                 :password-hash    hash
                                 :mfa-enabled      false
                                 :mfa-secret       mfa-secret
                                 :mfa-backup-codes [backup-code]})
        (with-redefs [auth/get-jwt-secret (constantly "test-secret-minimum-32-characters-long-for-testing")]
          (log-test/with-log
            (let [result (user-ports/authenticate-user service {:email      email
                                                                :password   password
                                                                :ip-address "203.0.113.7"
                                                                :user-agent "test"
                                                                :mfa-code   mfa-code})
                  text   (logged-text)]
              (is (:authenticated result) "the login itself succeeds")
              (is (str/includes? text "update-user") "the login's update-user was logged")
              (testing "no secret value reaches the log"
                (is (not (str/includes? text hash)))
                (is (not (str/includes? text mfa-secret)))
                (is (not (str/includes? text backup-code)))
                (is (not (str/includes? text mfa-code)))
                (is (not (str/includes? text password)))))))))))

(deftest ^:integration ^:security sign-in-lines-name-the-user-by-id
  ;; BOU-1246
  (test-db/with-db "login_log_ids"
    (fn [ctx]
      (persistence/initialize-user-schema! ctx)
      (let [users    (persistence/create-user-repository ctx)
            sessions (persistence/create-session-repository ctx)
            audit    (persistence/create-audit-repository ctx {:default-limit 20 :max-limit 100})
            mfa-svc  (mfa/create-mfa-service users {})
            service  (user-service/create-user-service
                      users sessions audit {}
                      (auth/create-authentication-service users sessions mfa-svc {}))
            email    "jan.jansen@example.com"
            user     (user-ports/create-user users {:email email :name "J" :role :user :active true
                                                    :password-hash (auth/hash-password password)})
            id       (str (:id user))
            submit   (web-handlers/login-submit-handler service {})
            sign-in  (fn [form]
                       (log-test/with-log
                         (let [response (submit {:remote-addr "203.0.113.7" :form-params form})]
                           [(:status response) (pr-str (log-test/the-log))])))]
        (with-redefs [auth/get-jwt-secret (constantly "test-secret-minimum-32-characters-long-for-testing")]
          (testing "a wrong password"
            (let [[status text] (sign-in {"email" email "password" "Wrong-Horse-1!"})]
              (is (= 401 status))
              (is (str/includes? text (str "invalid password {:user-id #uuid \\\"" id)))
              (is (not (str/includes? text "jan.jansen")))))
          (testing "an address without an account: masked, with the client IP"
            (let [[status text] (sign-in {"email" "piet.pietersen@example.com" "password" password})]
              (is (= 401 status))
              (is (str/includes? text "p***@example.com"))
              (is (str/includes? text "203.0.113.7"))
              (is (not (str/includes? text "piet.pietersen")))))
          (testing "a sign-in"
            (let [[status text] (sign-in {"email" email "password" password})]
              (is (= 302 status))
              (is (str/includes? text id))
              (is (not (str/includes? text "jan.jansen")))))
          (testing "each MFA step"
            (let [{:keys [secret backup-codes]} (mfa/setup-mfa mfa-svc (:id user))]
              (is (:success? (mfa/enable-mfa mfa-svc (:id user) secret backup-codes (totp-clock/code secret))))
              (doseq [[expected line form] [[200 "MFA code required" {}]
                                            [401 "MFA verification failed" {"mfa-code" "000000"}]
                                            [302 "Backup code used" {"mfa-code" (first backup-codes)}]]]
                (let [[status text] (sign-in (merge {"email" email "password" password} form))]
                  (is (= expected status) line)
                  (is (str/includes? text line))
                  (is (str/includes? text id) line)
                  (is (not (str/includes? text "jan.jansen")) line)))))
          (testing "the audit log keeps the address"
            (is (every? #{email} (map :target-user-email (.find-audit-logs-by-user audit (:id user) {}))))))))))
