(ns wagoe.core.http.error-status-test
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.core.http.error-status :as sut]
            [wagoe.core.http.errors :as errors]))

(deftest ^:unit a-type-gives-its-status
  (is (= 404 (sut/type-status :not-found)))
  (is (= 503 (sut/type-status :unavailable)))
  (is (= 500 (sut/type-status :no-such-type)) "unmapped")
  (is (= 500 (sut/type-status nil)) "untyped")
  (testing "with an app's additions"
    (is (= 402 (sut/type-status :payment-required {:payment-required [402 "Payment Required"]})))
    (is (= 410 (sut/type-status :not-found {:not-found [410 "Gone"]})) "an app may remap a default")))

(deftest ^:unit a-mapped-type-is-expected-the-rest-a-defect
  (is (sut/expected? :validation-error))
  (is (sut/expected? :unavailable) "a mapped 5xx is meant too")
  (is (not (sut/expected? :internal-error)))
  (is (not (sut/expected? :no-such-type)))
  (is (not (sut/expected? nil)))
  (is (sut/expected? :payment-required {:payment-required [402 "Payment Required"]})))

(deftest ^:unit every-type-a-status-names-answers-that-status
  ;; status->type and the table agree, so a handler's type round-trips (BOU-1167)
  (doseq [status [400 401 403 404 405 409 422 429 501 503]]
    (is (= status (sut/type-status (errors/status->type status))) (str status))))
