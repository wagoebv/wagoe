(ns wagoe.email.shell.jobs-integration-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [clojure.walk :as walk]
            [wagoe.email.ports :as ports]
            [wagoe.email.shell.adapters.logging :as logging-sender]
            [wagoe.email.shell.adapters.smtp :as smtp]
            [wagoe.email.shell.jobs-integration :as sut]
            [wagoe.external.ports :as external]
            [wagoe.jobs.ports :as jobs]))

(defn- recording-sender [sent]
  (reify ports/EmailSenderProtocol
    (send-email! [_ email] (swap! sent conj email) {:success? true :message-id "m1"})
    (send-email-async! [this email] (future (ports/send-email! this email)))))

(deftest ^:unit ^:security a-queued-email-job-carries-no-credentials
  ;; BOU-1100: the stored job held the SMTP username and password.
  (let [queued (atom nil)
        queue  #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify jobs/IJobQueue
          (enqueue-job! [_ _queue-name job] (reset! queued job) :job-1))
        smtp   {:host "smtp.example.com" :port 587 :username "mailer" :password "s3cret"}
        email  {:id "e1" :to ["bob@example.com"] :from "a@b.c" :subject "Hi" :body "Body"}]
    (sut/queue-email-job! queue smtp email)
    (is (= {:email email} (:args @queued)))
    (is (not-any? #{"s3cret" "mailer"} (tree-seq coll? seq (walk/stringify-keys @queued))))))

(deftest ^:unit the-worker-sends-with-its-own-sender
  (let [sent  (atom [])
        email {:id "e1" :to ["bob@example.com"] :subject "Hi" :body "Body"}]
    (is (:success? (sut/process-email-job (recording-sender sent) {:email email})))
    (is (= [email] @sent)))
  (testing "registering without a sender is refused, not a handler that cannot send"
    (is (= :configuration-error
           (try (sut/register-email-job-handler! ::registry) nil
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
    (is (= :configuration-error
           (try (sut/register-email-job-handler! ::registry nil) nil
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))

(deftest ^:unit ^:security the-recipient-is-logged-masked
  ;; BOU-1246
  (let [email {:id "e1" :to ["jan.jansen@example.com"] :from "a@b.c" :subject "Hi" :body "Body"}
        queue #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify jobs/IJobQueue
          (enqueue-job! [_ _queue-name _job] :job-1))]
    (log-test/with-log
      (sut/queue-email-job! queue nil email)
      (sut/process-email-job (recording-sender (atom [])) {:email email})
      (ports/send-email! (logging-sender/create-logging-sender {:verbose? false}) email)
      (with-redefs [external/send-email! (constantly {:success? true :message-id "m1"})]
        (ports/send-email! (smtp/create-smtp-sender {:host "localhost" :port 1025}) email))
      (let [text (pr-str (log-test/the-log))]
        (is (= 4 (count (re-seq #"j\*\*\*@example.com" text))))
        (is (not (str/includes? text "jan.jansen")))))))
