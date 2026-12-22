(ns wagoe.webhooks.fetch-test
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.webhooks.fetch :as fetch]
            [wagoe.webhooks.shell.http-transport :as http]
            [wagoe.webhooks.support :as support])
  (:import (java.net InetAddress)))

(def ^:private local {:allowed-hosts ["127.0.0.1"]})

(defn- routes
  "A receiver answering by path from `table`: {path response}."
  [table]
  (fn [{:keys [path]}] (get table path {:status 404 :body ""})))

(defn- routes-slowly
  "As `routes`, each answer after `ms`."
  [ms table]
  (fn [req] (Thread/sleep (long ms)) ((routes table) req)))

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

(deftest ^:integration a-slow-answer-is-cut-off-at-the-deadline
  (support/with-receiver (fn [_] (Thread/sleep 3000) {:status 200 :body "late"})
    (fn [{:keys [url]}]
      (let [start (System/nanoTime)
            resp  (fetch/get-url url (assoc local :timeout-ms 200))]
        (is (= :no-response (get-in resp [:error :type])))
        ;; Far below the 3 s answer, with room for a slow runner (BOU-1223).
        (is (< (quot (- (System/nanoTime) start) 1000000) 2000))))))

(deftest ^:integration a-get-connects-to-the-checked-addresses
  (testing "get-once! connects to the addresses it is given, not to what DNS says"
    (support/with-receiver (constantly {:status 200 :body "pinned"})
      (fn [{:keys [server]}]
        ;; rebind.test does not resolve: only the pinned address can reach it.
        (let [port (.getPort (.getAddress ^com.sun.net.httpserver.HttpServer server))
              resp (http/get-once! (http/sockets nil) (http/request-config 1000 2000)
                                   [(InetAddress/getByName "127.0.0.1")]
                                   (str "http://rebind.test:" port "/x") {} 2000 100)]
          (is (= [200 "pinned"] [(:status resp) (:body resp)]))))))
  (testing "get-url hands get-once! the addresses the check approved"
    (let [public (InetAddress/getByName "203.0.113.5")
          seen   (atom nil)]
      (with-redefs [http/get-once! (fn [_ _ addresses & _] (reset! seen addresses) {:status 200 :body ""})]
        (fetch/get-url "http://example.test/" {:resolve (fn [_] [public])}))
      (is (= [public] @seen)))))

(deftest ^:integration the-deadline-is-for-all-hops-together
  (support/with-receiver (routes-slowly 300 {"/hook" {:status 302 :headers {"Location" "/b"} :body ""}
                                             "/b"    {:status 302 :headers {"Location" "/c"} :body ""}
                                             "/c"    {:status 200 :body "late"}})
    (fn [{:keys [url]}]
      ;; Each hop fits the budget, so a fresh budget per hop would answer 200.
      ;; No wall-clock bound: slow CI runners made one flaky (BOU-1223).
      (is (= :no-response (get-in (fetch/get-url url (assoc local :timeout-ms 500)) [:error :type]))))))

(deftest ^:integration ^:security a-redirect-to-another-scheme-is-refused
  (support/with-receiver (constantly {:status 302 :headers {"Location" "file:///etc/passwd"} :body ""})
    (fn [{:keys [url]}]
      (is (= :invalid-url (get-in (fetch/get-url url local) [:error :type]))))))

(deftest ^:integration ^:security an-endless-header-is-cut-off
  (support/with-receiver (constantly {:status 200 :headers {"X-Big" (apply str (repeat 20000 "a"))} :body "ok"})
    (fn [{:keys [url]}]
      (is (= :no-response (get-in (fetch/get-url url local) [:error :type]))))))

(deftest ^:integration ^:security a-slow-name-server-counts-against-the-deadline
  (let [start (System/nanoTime)
        resp  (fetch/get-url "http://slow.test/" {:timeout-ms 300
                                                  :resolve (fn [_] (Thread/sleep 5000)
                                                             [(InetAddress/getByName "203.0.113.5")])})]
    (is (= :no-response (get-in resp [:error :type])))
    (is (< (quot (- (System/nanoTime) start) 1000000) 3000))))

(deftest ^:integration ^:security credentials-stay-with-the-first-origin
  (support/with-receiver (constantly {:status 200 :body "other"})
    (fn [{other :url other-seen :seen}]
      (support/with-receiver (fn [{:keys [path]}]
                               (if (= "/hook" path)
                                 {:status 302 :headers {"Location" "/again"} :body ""}
                                 {:status 302 :headers {"Location" other} :body ""}))
        (fn [{:keys [url seen]}]
          (is (= 200 (:status (fetch/get-url url (assoc local :headers {"Authorization" "Bearer t"
                                                                        "Cookie" "s=1"
                                                                        "Accept" "text/html"})))))
          (is (every? #(= "Bearer t" (get-in % [:headers "authorization"])) @seen) "same origin keeps them")
          (let [h (:headers (first @other-seen))]
            (is (nil? (get h "authorization")))
            (is (nil? (get h "cookie")))
            (is (= "text/html" (get h "accept")))
            (is (some? (get h "user-agent")))))))))

(deftest ^:integration ^:security a-url-carrying-credentials-is-refused
  (is (= :invalid-url (get-in (fetch/get-url "http://user:pw@example.com/") [:error :type]))))

(deftest ^:integration a-name-that-does-not-resolve-is-an-answer-not-a-throw
  (is (= :unresolvable (get-in (fetch/get-url "http://nope.test/"
                                              {:resolve (fn [h] (throw (java.net.UnknownHostException. h)))})
                               [:error :type]))))

(deftest ^:integration ^:security each-hop-connects-to-its-own-checked-addresses
  (let [a    (InetAddress/getByName "203.0.113.5")
        b    (InetAddress/getByName "203.0.113.6")
        seen (atom [])]
    (with-redefs [http/get-once! (fn [_ _ addresses url & _]
                                   (swap! seen conj addresses)
                                   (if (.contains ^String url "one.test")
                                     {:status 302 :location "http://two.test/"}
                                     {:status 200 :body ""}))]
      (fetch/get-url "http://one.test/" {:resolve {"one.test" [a] "two.test" [b]}}))
    (is (= [[a] [b]] @seen))))
