(ns wagoe.realtime.shell.handlers.sse-test
  {:kaocha.testable/meta {:integration true :realtime true}}
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [ring.core.protocols :as ring-protocols]
            [wagoe.realtime.ports :as ports]
            [wagoe.realtime.shell.connection-registry :as registry]
            [wagoe.realtime.shell.pubsub-manager :as pubsub]
            [wagoe.realtime.shell.bus.in-memory :as in-memory-bus]
            [wagoe.realtime.shell.service :as service]
            [wagoe.realtime.shell.adapters.sse-adapter :as sse-adapter]
            [wagoe.realtime.shell.handlers.sse :as sse]
            [wagoe.realtime.shell.module-wiring]
            [integrant.core :as ig])
  (:import (java.io ByteArrayOutputStream IOException OutputStream)))

(def user {:id #uuid "550e8400-e29b-41d4-a716-446655440000" :role :member})

(defn- system
  ([] (system (in-memory-bus/create-in-memory-bus)))
  ([bus & opts]
   (let [reg (registry/create-in-memory-registry)
         ps  (pubsub/create-pubsub-manager)]
     {:service (apply service/create-realtime-service reg nil :pubsub-manager ps :bus bus opts)
      :registry reg
      :pubsub ps})))

(defn- allow-orders [_request topic] (str/starts-with? topic "order:"))

(defn- request [query-params]
  {:request-method :get
   :user (assoc user :language "nl")
   :query-params query-params
   :i18n/catalogue {:nl {:order/count "{n} bestellingen"}}})

(defn- client-stream
  "An output stream a test can read back, and break to simulate the client
   going away."
  []
  (let [buf     (ByteArrayOutputStream.)
        broken? (atom false)]
    {:broken? broken?
     :text    #(locking buf (.toString buf "UTF-8"))
     :out     (proxy [OutputStream] []
                (write
                  ([b] (cond @broken? (throw (IOException. "gone"))
                             (bytes? b) (locking buf (.write buf ^bytes b 0 (alength ^bytes b)))
                             :else      (locking buf (.write buf (int b)))))
                  ([b off len]
                   (if @broken?
                     (throw (IOException. "gone"))
                     (locking buf (.write buf ^bytes b (int off) (int len))))))
                (flush [] (when @broken? (throw (IOException. "gone")))))}))

(defn- open-stream [svc req & opts]
  (let [resp   ((apply sse/sse-handler svc opts) req)
        client (client-stream)
        done   (future (ring-protocols/write-body-to-stream (:body resp) resp (:out client)))]
    (assoc client :response resp :done done)))

(defn- await-until [pred]
  (loop [n 0]
    (cond (pred)    true
          (> n 200) false
          :else     (do (Thread/sleep 10) (recur (inc n))))))

(defn- subscribed?
  "Topics subscribe after the connection registers, so a registered
   connection can still miss a push (BOU-928)."
  [pubsub topic]
  (await-until #(= 1 (count (ports/get-topic-subscribers pubsub topic)))))

(deftest ^:integration streams-a-pushed-fragment-to-a-subscriber
  (let [{:keys [service registry pubsub]} (system)
        {:keys [response text done broken?]}
        (open-stream service (request {"topic" "order:1"}) :authorize-topic allow-orders :heartbeat-ms 20)]
    (is (= 200 (:status response)))
    (is (str/starts-with? (get-in response [:headers "Content-Type"]) "text/event-stream"))
    (is (await-until #(= 1 (ports/connection-count registry))))
    (is (subscribed? pubsub "order:1"))
    (sse/push-fragment! service "order:1" [:tr#row [:td "Shipped"]])
    (sse/push-fragment! service "order:2" [:p "not mine"])
    (sse/push-fragment! service "order:1" [:span [:t :order/count {:n 3}]] {:event "badge"})
    (is (await-until #(str/includes? (text) "event: badge")))
    (is (str/includes? (text) "event: message\ndata: <tr id=\"row\"><td>Shipped</td></tr>\n\n"))
    (is (str/includes? (text) "event: badge\ndata: <span>3 bestellingen</span>")
        "markers resolve in the subscriber's locale")
    (is (not (str/includes? (text) "not mine")))
    (reset! broken? true)
    (is (not= ::timeout (deref done 2000 ::timeout)))))

(deftest ^:integration fragments-reach-subscribers-on-another-node
  (let [bus      (in-memory-bus/create-in-memory-bus)
        node-a   (system bus)
        node-b   (system bus)
        {:keys [text broken?]} (open-stream (:service node-a) (request {"topic" "order:1"})
                                            :authorize-topic allow-orders :heartbeat-ms 50)]
    (is (await-until #(= 1 (ports/connection-count (:registry node-a)))))
    (is (subscribed? (:pubsub node-a) "order:1"))
    (sse/push-fragment! (:service node-b) "order:1" [:b "from b"])
    (is (await-until #(str/includes? (text) "data: <b>from b</b>")))
    (reset! broken? true)))

(deftest ^:integration refuses-what-it-should
  (let [{:keys [service registry]} (system)
        handler (sse/sse-handler service :authorize-topic allow-orders)]
    (testing "no signed-in user"
      (is (= 401 (:status (handler (dissoc (request {"topic" "order:1"}) :user)))))
      (is (= 401 (:status (handler (assoc (request {"topic" "order:1"}) :user {:id "not-a-uuid"}))))))
    (testing "a topic the authorizer refuses, alone or among allowed ones"
      (is (= 403 (:status (handler (request {"topic" "admin:all"})))))
      (is (= 403 (:status (handler (request {"topic" ["order:1" "admin:all"]}))))))
    (testing "no topic"
      (is (= 400 (:status (handler (request {}))))))
    (testing "without an authorizer every topic is refused"
      (is (= 403 (:status ((sse/sse-handler service) (request {"topic" "order:1"}))))))
    (is (zero? (ports/connection-count registry)) "nothing refused was registered")))

(deftest ^:integration disconnect-removes-the-subscription
  (let [{:keys [service registry pubsub]} (system)
        {:keys [broken? done]}
        (open-stream service (request {"topic" ["order:1" "order:2"]})
                     :authorize-topic allow-orders :heartbeat-ms 20)]
    (is (await-until #(= 1 (ports/connection-count registry))))
    (is (subscribed? pubsub "order:2"))
    (reset! broken? true)
    (is (not= ::timeout (deref done 2000 ::timeout)) "the stream ends at the next heartbeat")
    (is (zero? (ports/connection-count registry)))
    (is (empty? (ports/get-topic-subscribers pubsub "order:1")))
    (is (empty? (ports/get-topic-subscribers pubsub "order:2")))))

(defn- stream-on [handler req]
  (let [resp   (handler req)
        client (client-stream)]
    (assoc client :response resp
           :done (future (ring-protocols/write-body-to-stream (:body resp) resp (:out client))))))

(deftest ^:integration the-stream-cap-is-per-node-not-per-handler
  (let [{:keys [service registry]} (system (in-memory-bus/create-in-memory-bus) :max-streams 1)
        req   (request {"topic" "order:1"})
        h1    (sse/sse-handler service :authorize-topic allow-orders :heartbeat-ms 20)
        h2    (sse/sse-handler service :authorize-topic allow-orders :heartbeat-ms 20)
        held  (stream-on h1 req)
        _     (await-until #(= 1 (ports/connection-count registry)))
        over  (stream-on h2 req)]
    (is (not= ::timeout (deref (:done over) 2000 ::timeout)) "over the cap the body ends at once")
    (is (= "retry: 10000\n\n" ((:text over))))
    (is (= 1 (ports/connection-count registry)))
    (reset! (:broken? held) true)
    (deref (:done held) 2000 ::timeout)
    (let [again (stream-on h2 req)]
      (is (await-until #(= 1 (ports/connection-count registry))) "a closed stream frees its slot")
      (reset! (:broken? again) true))))

(deftest ^:integration ^:security one-user-cannot-fill-the-node
  ;; BOU-1089: a user opening streams in a loop left none for anyone else.
  (let [{:keys [service registry]} (system (in-memory-bus/create-in-memory-bus) :max-streams 10)
        handler (sse/sse-handler service :authorize-topic allow-orders :heartbeat-ms 20
                                 :max-streams-per-user 1)
        req     (request {"topic" "order:1"})
        held    (stream-on handler req)]
    (is (await-until #(= 1 (ports/connection-count registry))))
    (testing "one more for the same user is a 429"
      (is (= 429 (:status (handler req)))))
    (testing "a burst that raced past that check is told to retry at the slot"
      (let [raced  (with-redefs [service/user-streams (constantly 0)] (handler req))
            client (client-stream)]
        (ring-protocols/write-body-to-stream (:body raced) raced (:out client))
        (is (= "retry: 10000\n\n" ((:text client))))))
    (testing "another user still gets a stream"
      (let [other (stream-on handler (assoc-in req [:user :id] (str (random-uuid))))]
        (is (await-until #(= 2 (ports/connection-count registry))))
        (reset! (:broken? other) true)))
    (testing "a closed stream frees its user's slot"
      (reset! (:broken? held) true)
      (deref (:done held) 2000 ::timeout)
      (is (await-until #(zero? (service/user-streams service (str (:id user))))))
      (is (= 200 (:status (handler req)))))
    (testing "an admin viewing as a member counts as the admin"
      (let [admin {:id (random-uuid)}
            as-a  #(assoc req :user {:id (str (random-uuid)) :role :user :language "nl"} :viewing-as {:admin admin})
            first (stream-on handler (as-a))]
        (is (await-until #(= 1 (service/user-streams service (str (:id admin))))))
        (is (= 429 (:status (handler (as-a)))) "a second member, the same admin")
        (reset! (:broken? first) true)))))

(deftest ^:integration a-response-never-written-holds-no-slot
  (let [{:keys [service registry]} (system (in-memory-bus/create-in-memory-bus) :max-streams 1)
        handler (sse/sse-handler service :authorize-topic allow-orders :heartbeat-ms 20)
        req     (request {"topic" "order:1"})]
    (dotimes [_ 3] (is (= 200 (:status (handler req)))))
    (let [s (stream-on handler req)]
      (is (await-until #(= 1 (ports/connection-count registry))))
      (reset! (:broken? s) true))))

(deftest ^:integration a-stream-closes-when-its-session-goes
  (let [{:keys [service registry]} (system)
        valid?  (atom true)
        handler (sse/sse-handler service :authorize-topic allow-orders :heartbeat-ms 20
                                 :revalidate (fn [_request] @valid?))
        {:keys [done]} (stream-on handler (request {"topic" "order:1"}))]
    (is (await-until #(= 1 (ports/connection-count registry))))
    (Thread/sleep 60)
    (is (not (realized? done)) "still open while the session is good")
    (reset! valid? false)
    (is (not= ::timeout (deref done 2000 ::timeout)))
    (is (zero? (ports/connection-count registry)))))

(deftest ^:unit too-many-topics-is-a-400
  (let [{:keys [service]} (system)
        handler (sse/sse-handler service :authorize-topic allow-orders :max-topics 2)]
    (is (= 200 (:status (handler (request {"topic" ["order:1" "order:2"]})))))
    (is (= 400 (:status (handler (request {"topic" ["order:1" "order:2" "order:3"]})))))))

(deftest ^:integration halting-realtime-closes-open-streams
  (let [component (ig/init-key :wagoe/realtime {:provider :memory})
        handler   (sse/sse-handler (:service component) :authorize-topic allow-orders)
        {:keys [done]} (stream-on handler (request {"topic" "order:1"}))]
    (is (await-until #(= 1 (ports/connection-count (:registry component)))))
    (ig/halt-key! :wagoe/realtime component)
    (is (not= ::timeout (deref done 2000 ::timeout)) "ends without waiting for a heartbeat")
    (is (zero? (ports/connection-count (:registry component))))))

(deftest ^:unit event-names
  (let [conn (sse-adapter/create-sse-connection (random-uuid) nil)]
    (ports/send-message conn {:type :fragment :event :badge :fragment "a"})
    (ports/send-message conn {:payload 1})
    (is (str/starts-with? (sse-adapter/next-event conn 10) "event: badge\n"))
    (is (str/starts-with? (sse-adapter/next-event conn 10) "event: realtime\n")
        "untyped JSON stays off the event sse-swap renders as HTML")))

(deftest ^:unit a-client-that-stops-reading-is-dropped
  (let [conn (sse-adapter/create-sse-connection (random-uuid) nil :queue-size 1)]
    (ports/send-message conn {:type :fragment :fragment "a"})
    (is (ports/open? conn))
    (ports/send-message conn {:type :fragment :fragment "b"})
    (is (not (ports/open? conn)))
    (is (sse-adapter/closed? (sse-adapter/next-event conn 10)))))

(deftest ^:integration ^:security an-admin-elsewhere-gets-only-the-roles-held-here
  ;; A's admin, a viewer in B, streaming in B got B's admin messages (BOU-1010)
  (let [a #uuid "00000000-0000-0000-0000-00000000000a"
        b #uuid "00000000-0000-0000-0000-00000000000b"
        {:keys [service registry]} (system)
        {:keys [broken? done]}
        (open-stream service (assoc (request {"topic" "order:1"})
                                    :user (assoc user :role :admin :tenant-id a)
                                    :tenant {:id b} :tenant-membership {:role :viewer})
                     :authorize-topic allow-orders :heartbeat-ms 20)]
    (is (await-until #(= 1 (ports/connection-count registry))))
    (is (empty? (ports/find-by-role registry :admin)) "no admin in B")
    (is (= 1 (count (ports/find-by-role registry :viewer))) "a viewer, as their membership there")
    (reset! broken? true)
    (deref done 2000 nil)))

(defn- open-raw-stream
  "A client socket with a stream open on `port`, its response headers read."
  ^java.net.Socket [port]
  (let [s (java.net.Socket. "localhost" (int port))]
    (.setSoTimeout s 5000)
    (doto (.getOutputStream s)
      (.write (.getBytes "GET /?topic=order:1 HTTP/1.1\r\nHost: localhost\r\n\r\n"))
      (.flush))
    (let [in (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream s)))]
      (loop [] (when-not (= "" (.readLine in)) (recur))))
    s))

(deftest ^:integration a-closed-client-frees-its-slot-at-once
  ;; Only a heartbeat write noticed a closed client, 15-30 s later, so tabs
  ;; reconnecting after a blip found the node full (BOU-1070).
  (let [{:keys [service registry]} (system (in-memory-bus/create-in-memory-bus) :max-streams 1)
        handler (sse/sse-handler service :authorize-topic allow-orders)
        run     (requiring-resolve 'ring.adapter.jetty/run-jetty)
        server  (run (fn [req] (handler (merge req (request {"topic" "order:1"})))) {:port 0 :join? false})
        port    (-> server .getURI .getPort)]
    (try
      (let [first-client (open-raw-stream port)]
        (is (await-until #(= 1 (ports/connection-count registry))) "the one slot is taken")
        (testing "a live client is left alone past a probe"
          (Thread/sleep 1500)
          (is (= 1 (ports/connection-count registry)))
          (sse/push-fragment! service "order:1" [:p "still here"])
          (let [in (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream first-client)))]
            (is (some #(str/includes? % "still here") (repeatedly 6 #(.readLine in))))))
        (.close first-client)
        (is (loop [n 0]
              (cond (zero? (ports/connection-count registry)) true
                    (> n 30) false
                    :else (do (Thread/sleep 100) (recur (inc n)))))
            "freed within 3 s, with the heartbeat at 15 s")
        (let [second-client (open-raw-stream port)]
          (is (await-until #(= 1 (ports/connection-count registry))) "a new stream gets the slot")
          (.close second-client)))
      (finally (.stop server)))))

(defn- pumped
  "Run the pump on a proxy output for `ms`, then close; the text written."
  [opts ms & {:keys [events]}]
  (let [conn   (sse-adapter/create-sse-connection (random-uuid) nil)
        client (client-stream)
        done   (future (#'sse/pump! conn opts {} (:out client)))]
    (dotimes [_ (or events 0)] (Thread/sleep 20) (ports/send-message conn {:type :x}))
    (Thread/sleep ms)
    (ports/close conn)
    (deref done 2000 ::timeout)
    ((:text client))))

(defn- heartbeats [text] (count (re-seq #": heartbeat" text)))

(deftest ^:integration heartbeats-and-revalidation-keep-their-interval-between-probes
  ;; The probe wakes the pump each slice; heartbeats and revalidation must not (BOU-1070).
  (let [probes (atom 0)
        checks (atom 0)
        text   (pumped {:heartbeat-ms 300 :probe-ms 20
                        :gone?        #(do (swap! probes inc) false)
                        :revalidate   (fn [_] (swap! checks inc) true)}
                       700)]
    (is (< 10 @probes 60) "probed every slice, not more")
    (is (<= 2 (heartbeats text) 4) "the first, then one per 300 ms, not one per slice")
    (is (<= 1 @checks 3) "revalidated per heartbeat, not per slice"))
  (testing "a stream busy with events still revalidates, and closes"
    (let [conn (sse-adapter/create-sse-connection (random-uuid) nil)
          done (future (#'sse/pump! conn {:heartbeat-ms 100 :probe-ms 20 :gone? (constantly false)
                                          :revalidate (constantly false)}
                                    {} (:out (client-stream))))]
      (dotimes [_ 20] (Thread/sleep 20) (ports/send-message conn {:type :x}))
      (is (realized? done) "ended by revalidation, not by the close below")
      (ports/close conn)))
  (testing "a burst of events does not probe once per event"
    (let [probes (atom 0)]
      (pumped {:heartbeat-ms 1000 :probe-ms 200 :gone? #(do (swap! probes inc) false)} 0 :events 20)
      (is (<= 1 @probes 4) "about one per 200 ms over 400 ms of events")))
  (testing "events reset the heartbeat timer"
    (is (= 1 (heartbeats (pumped {:heartbeat-ms 300 :probe-ms 20 :gone? (constantly false)}
                                 0 :events 20)))
        "only the opening heartbeat while events flow")))

(deftest ^:unit no-probe-off-jetty
  (is (nil? (#'sse/client-gone-probe (:out (client-stream))))))
