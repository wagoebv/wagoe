(ns wagoe.core.http.errors-test
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.core.http.errors :as sut]))

(deftest ^:unit the-body-is-one-shape
  (is (= {:error {:type "not-found" :message "No such user"}}
         (sut/body :not-found "No such user")))
  (testing "details and correlation id sit inside :error, empty details are left out"
    (is (= {:error {:type "validation-error" :message "Bad" :details {:email ["invalid"]}
                    :correlation-id "c-1"}}
           (sut/body :validation-error "Bad" {:details {:email ["invalid"]} :correlation-id "c-1"})))
    (is (= {:error {:type "conflict" :message "Taken"}}
           (sut/body :conflict "Taken" {:details {}}))))
  (testing "a qualified type keeps its namespace; nil is an internal error"
    (is (= "billing/declined" (sut/type-name :billing/declined)))
    (is (= "internal-error" (sut/type-name nil)))
    (is (= "An error occurred" (get-in (sut/body :x nil) [:error :message])))))

(deftest ^:unit the-transactions-flag-is-not-the-clients
  (is (= {:left 2} (get-in (sut/body :unauthorized "Wrong code" {:details {:left 2 :keep-writes? true}}) [:error :details])))
  (is (not (contains? (:error (sut/body :unauthorized "Wrong code" {:details {:keep-writes? true}})) :details))))

(deftest ^:unit the-response-is-a-map-for-the-router-to-encode
  (let [r (sut/response 404 :not-found "Gone" {:correlation-id "c-2"})]
    (is (= 404 (:status r)))
    (is (= {:error {:type "not-found" :message "Gone" :correlation-id "c-2"}} (:body r)))
    (is (= {"X-Correlation-ID" "c-2"} (:headers r)) "no Content-Type: muuntaja encodes it"))
  (is (not (contains? (sut/response 400 :validation-error "Bad") :headers))))

(deftest ^:unit error-body?-judges-decoded-json-too
  (is (sut/error-body? {"error" {"type" "not-found" "message" "Gone"}}))
  (is (sut/error-body? (sut/body :not-found "Gone")))
  (is (not (sut/error-body? {:error {:type :not-found :message "keyword type"}}))))

(deftest ^:unit a-status-names-a-type
  (is (= :not-found (sut/status->type 404)))
  (is (= :internal-error (sut/status->type 502)))
  (is (= :validation-error (sut/status->type 413))))
