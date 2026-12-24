(ns wagoe.external.shell.adapters.twilio-test
  "Integration tests for the Twilio messaging adapter.
   Tests verify protocol satisfaction and graceful error handling against
   an invalid base-url — no real Twilio credentials required."
  (:require [wagoe.test.logging :refer [with-silent-logging]]
            [wagoe.external.ports :as ports]
            [wagoe.external.shell.adapters.twilio :as twilio]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.tools.logging.test :as log-test]))

(def ^:private test-config
  {:account-sid  "ACtest0000000000000000000000000000"
   :auth-token   "test_auth_token"
   :from-number  "+15005550006"
   :base-url     "http://localhost-nonexistent.invalid:1"})

(deftest ^:integration create-twilio-adapter-test
  (with-silent-logging
    (testing "returns a record satisfying ITwilioMessaging"
      (let [adapter (twilio/create-twilio-adapter test-config)]
        (is (satisfies? ports/ITwilioMessaging adapter))
        (is (= "ACtest0000000000000000000000000000" (:account-sid adapter)))
        (is (= "+15005550006" (:from-number adapter)))))))

(deftest ^:integration send-sms-unreachable-test
  (with-silent-logging
    (testing "send-sms! on invalid base-url returns error map"
      (let [adapter (twilio/create-twilio-adapter test-config)
            result  (ports/send-sms! adapter {:to "+31612345678" :body "Hello!"})]
        (is (false? (:success? result)))
        (is (some? (:error result)))
        (is (string? (get-in result [:error :message])))))))

(deftest ^:integration send-whatsapp-unreachable-test
  (with-silent-logging
    (testing "send-whatsapp! on invalid base-url returns error map"
      (let [adapter (twilio/create-twilio-adapter test-config)
            result  (ports/send-whatsapp! adapter {:to "+31612345678" :body "Hi via WA!"})]
        (is (false? (:success? result)))
        (is (some? (:error result)))))))

(deftest ^:integration get-message-status-unreachable-test
  (with-silent-logging
    (testing "get-message-status! on invalid base-url returns error map"
      (let [adapter (twilio/create-twilio-adapter test-config)
            result  (ports/get-message-status! adapter "SMxxx123")]
        (is (false? (:success? result)))
        (is (some? (:error result)))))))

(deftest ^:integration ^:security a-phone-number-is-logged-masked
  ;; BOU-1246
  (log-test/with-log
    (let [adapter (twilio/create-twilio-adapter test-config)]
      (ports/send-sms! adapter {:to "+31612345678" :body "Hello!"})
      (ports/send-whatsapp! adapter {:to "+31612345678" :body "Hello!"}))
    (let [text (pr-str (log-test/the-log))]
      (is (= 4 (count (re-seq #"\*\*\*78" text))))
      (is (not (str/includes? text "612345678"))))))

(deftest ^:unit ^:security a-refusal-does-not-carry-the-number
  ;; BOU-1246
  (is (= "The 'To' number +***78 is not a valid phone number. (21211)"
         (get-in (#'twilio/handle-response
                  {:status 400 :body {"message" "The 'To' number +31612345678 is not a valid phone number. (21211)"}})
                 [:error :message]))))
