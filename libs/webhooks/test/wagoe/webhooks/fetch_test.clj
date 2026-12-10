(ns wagoe.webhooks.fetch-test
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.webhooks.fetch :as fetch]
            [wagoe.webhooks.support :as support])
  (:import (java.net InetAddress)))

(def ^:private local {:allowed-hosts ["127.0.0.1"]})

(defn- routes
  "A receiver answering by path from `table`: {path response}."
  [table]
  (fn [{:keys [path]}] (get table path {:status 404 :body ""})))

(deftest ^:integration ^:security a-user-url-cannot-reach-a-private-address
  (support/with-receiver (constantly {:status 200 :body "secret"})
    (fn [{:keys [url]}]
      (testing "directly"
        (is (= :refused (get-in (fetch/get-url url) [:error :type]))))
      (testing "through a name that resolves to one"
        (is (= :refused (get-in (fetch/get-url "http://rebind.test/x"
                                               {:resolve (fn [_] [(InetAddress/getByName "10.0.0.7")])})
                                [:error :type]))))
      (testing "not by another scheme"
        (is (= :invalid-url (get-in (fetch/get-url "file:///etc/passwd") [:error :type])))
        (is (= :invalid-url (get-in (fetch/get-url "not a url") [:error :type])))))))

(deftest ^:integration ^:security a-redirect-to-a-private-address-is-refused
  (support/with-receiver (fn [_] {:status 302 :headers {"Location" "http://localhost/admin"} :body ""})
    (fn [{:keys [url]}]
      ;; 127.0.0.1 is allowed for the test receiver; localhost is not.
      (is (= :refused (get-in (fetch/get-url url local) [:error :type]))))))

(deftest ^:integration a-redirect-is-followed-and-its-body-capped
  (support/with-receiver (routes {"/hook" {:status 301 :headers {"Location" "/page"} :body ""}
                                  "/page" {:status 200 :headers {"Content-Type" "text/html"} :body "<title>Hi</title>"}})
    (fn [{:keys [url]}]
      (let [resp (fetch/get-url url (assoc local :max-bytes 7))]
        (is (= 200 (:status resp)))
        (is (= "text/html" (:content-type resp)))
        (is (= "<title>" (:body resp)) "at most :max-bytes")
        (is (.endsWith ^String (:url resp) "/page"))))))

(deftest ^:integration a-redirect-loop-stops
  (support/with-receiver (constantly {:status 302 :headers {"Location" "/hook"} :body ""})
    (fn [{:keys [url seen]}]
      (is (= :too-many-redirects (get-in (fetch/get-url url (assoc local :max-redirects 2)) [:error :type])))
      (is (= 3 (count @seen))))))

(deftest ^:integration one-deadline-covers-every-hop
  (support/with-receiver (fn [_] (Thread/sleep 1500) {:status 200 :body "late"})
    (fn [{:keys [url]}]
      (let [start (System/nanoTime)
            resp  (fetch/get-url url (assoc local :timeout-ms 200))]
        (is (= :no-response (get-in resp [:error :type])))
        (is (< (quot (- (System/nanoTime) start) 1000000) 1000))))))
