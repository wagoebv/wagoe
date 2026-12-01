(ns wagoe.push.shell.delivery-integration-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest use-fixtures is testing]]
            [clojure.tools.logging.test :as log-test]
            [wagoe.push.shell.service :as service]
            [wagoe.push.shell.adapters.mock :as mock]
            [wagoe.push.shell.persistence :as p]
            [wagoe.push.shell.persistence-test :as pt]
            [wagoe.push.shell.handlers :as handlers]
            [wagoe.push.shell.jobs :as jobs]
            [wagoe.push.shell.registry :as registry]
            [wagoe.push.ports :as ports]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(use-fixtures :each
  (fn [f]
    (registry/clear-registry!)
    (pt/with-test-db f)))

;; --- deliver-to-platform! ---

(deftest ^:integration deliver-to-platform-fcm-test
  (let [mock-fcm (mock/->MockFCMProvider)
        deps     {:fcm-provider mock-fcm :apns-provider (mock/->MockAPNsProvider)}
        notif    {:title "Test" :body "Body" :priority :normal :ttl 3600
                  :silent? false :data {:k "v"}}
        devices  [{:token "fcm-1" :platform :fcm} {:token "fcm-2" :platform :fcm}]
        results  (service/deliver-to-platform! deps :fcm notif devices)]
    (is (= 2 (count results)))
    (is (every? :success? results))
    (is (every? #(= :fcm (:platform %)) results))))

(deftest ^:integration deliver-to-platform-apns-test
  (let [mock-apns (mock/->MockAPNsProvider)
        deps      {:fcm-provider (mock/->MockFCMProvider) :apns-provider mock-apns}
        notif     {:title "Test" :body "Body" :priority :normal :ttl 3600
                   :silent? false :data {:k "v"}}
        devices   [{:token "apns-1" :platform :apns}]
        results   (service/deliver-to-platform! deps :apns notif devices)]
    (is (= 1 (count results)))
    (is (true? (:success? (first results))))
    (is (= :apns (:platform (first results))))))

(deftest ^:integration deliver-to-platform-empty-devices-test
  (let [deps    {:fcm-provider (mock/->MockFCMProvider) :apns-provider (mock/->MockAPNsProvider)}
        notif   {:title "Test" :body "Body" :priority :normal :ttl 3600
                 :silent? false :data {:k "v"}}
        results (service/deliver-to-platform! deps :fcm notif [])]
    (is (= [] results))))

;; --- handle-send-push job handler ---

(deftest ^:integration handle-send-push-delivers-to-devices
  (registry/register-push!
   {:id :job-test :title "Hello" :body "World" :channels #{:fcm :apns}})

  (let [device-store    (p/->DeviceTokenStore pt/*db*)
        analytics-store (p/->PushAnalyticsStore pt/*db*)
        user-id         (random-uuid)
        _               (ports/register-device! device-store user-id
                                                {:token "fcm-job-token" :platform :fcm :app-id "com.test"})
        _               (ports/register-device! device-store user-id
                                                {:token (apply str (repeat 64 "a")) :platform :apns :app-id "com.test2"})
        deps            {:device-store    device-store
                         :analytics-store analytics-store
                         :fcm-provider    (mock/->MockFCMProvider)
                         :apns-provider   (mock/->MockAPNsProvider)
                         :callback-secret "test-secret"}]
    (jobs/handle-send-push deps
                           {:notification-id :job-test :data {:k "v"} :user-id user-id :locale :en})
    ;; Should have analytics events for both devices
    (let [stats (ports/get-push-stats analytics-store :job-test {})]
      (is (= 2 (:sent stats))))))

(deftest ^:integration handle-send-push-unknown-notification-throws
  (let [deps {:device-store    (p/->DeviceTokenStore pt/*db*)
              :analytics-store (p/->PushAnalyticsStore pt/*db*)
              :fcm-provider    (mock/->MockFCMProvider)
              :apns-provider   (mock/->MockAPNsProvider)
              :callback-secret "secret"}]
    (is (thrown? clojure.lang.ExceptionInfo
                 (jobs/handle-send-push deps
                                        {:notification-id :nonexistent :data {} :user-id (random-uuid)})))))

;; --- handle-broadcast job handler ---

(deftest ^:integration handle-broadcast-delivers-paginated
  (registry/register-push!
   {:id :broadcast-test :title "Alert" :body "Msg" :channels #{:fcm}})

  (let [device-store    (p/->DeviceTokenStore pt/*db*)
        analytics-store (p/->PushAnalyticsStore pt/*db*)
        ;; Register 3 devices
        _  (doseq [i (range 3)]
             (ports/register-device! device-store (random-uuid)
                                     {:token (str "bcast-" i) :platform :fcm :app-id (str "app-" i)}))
        deps {:device-store    device-store
              :analytics-store analytics-store
              :fcm-provider    (mock/->MockFCMProvider)
              :apns-provider   (mock/->MockAPNsProvider)
              :callback-secret "secret"}]
    (jobs/handle-broadcast deps
                           {:notification-id :broadcast-test :data {} :platform :fcm :locale :en})
    (let [stats (ports/get-push-stats analytics-store :broadcast-test {})]
      (is (= 3 (:sent stats))))))

(deftest ^:integration handle-broadcast-reaches-every-device-when-tokens-turn-out-invalid
  ;; Offset paging over a table the broadcast deactivates skipped devices (BOU-683).
  (registry/register-push! {:id :bcast-invalid :title "Alert" :body "Msg" :channels #{:fcm}})
  (let [device-store    (p/->DeviceTokenStore pt/*db*)
        analytics-store (p/->PushAnalyticsStore pt/*db*)
        rejecting-fcm   (reify ports/IFCMProvider
                          (fcm-send! [_ _])
                          (fcm-validate-token [_ _])
                          (fcm-send-multicast! [_ _ tokens]
                            (mapv (fn [t] {:success? false :token-invalid? true
                                           :device-token t :platform :fcm})
                                  tokens)))]
    (doseq [i (range 5)]
      (ports/register-device! device-store (random-uuid)
                              {:token (str "bcast-" i) :platform :fcm :app-id "com.test"}))
    (with-redefs [jobs/broadcast-page-size 2]
      (jobs/handle-broadcast {:device-store    device-store
                              :analytics-store analytics-store
                              :fcm-provider    rejecting-fcm}
                             {:notification-id :bcast-invalid :data {} :platform :fcm :locale :en}))
    (let [stats (ports/get-push-stats analytics-store :bcast-invalid {})]
      (is (= 5 (:failed stats))))))

(deftest ^:integration ^:security handle-send-push-does-not-log-device-tokens
  ;; BOU-556: a device token plus the provider credentials is enough to push to it.
  (registry/register-push! {:id :token-log-test :title "Hi" :body "There" :channels #{:fcm}})
  (let [device-store (p/->DeviceTokenStore pt/*db*)
        user-id      (random-uuid)
        token        "fcm-secret:TOKENBODY-1234567890"
        _            (ports/register-device! device-store user-id
                                             {:token token :platform :fcm :app-id "com.test"})
        invalid      (reify ports/IFCMProvider
                       (fcm-send! [_ _] {:success? false :device-token token :platform :fcm
                                         :token-invalid? true})
                       (fcm-send-multicast! [_ _ tokens]
                         (mapv (fn [t] {:success? false :device-token t :platform :fcm
                                        :token-invalid? true}) tokens))
                       (fcm-validate-token [_ t] {:valid? false :token t}))]
    (log-test/with-log
      (jobs/handle-send-push {:device-store    device-store
                              :analytics-store (p/->PushAnalyticsStore pt/*db*)
                              :fcm-provider    invalid
                              :apns-provider   (mock/->MockAPNsProvider)
                              :callback-secret "s"}
                             {:notification-id :token-log-test :data {} :user-id user-id :locale :en})
      (is (log-test/logged? 'wagoe.push.shell.jobs :info #"marking invalid token fcm-se…"))
      (is (not-any? #(str/includes? (str (:message %)) "TOKENBODY") (log-test/the-log))))))

(deftest ^:integration ^:security a-rejection-leaves-the-token-on-another-platform-active
  ;; An FCM rejection deactivated the APNs row with the same token (BOU-1136).
  (registry/register-push! {:id :scoped-invalid :title "Hi" :body "There" :channels #{:fcm :apns}})
  (let [device-store (p/->DeviceTokenStore pt/*db*)
        user-id      (random-uuid)
        tenant-id    (random-uuid)
        rejecting    (reify ports/IFCMProvider
                       (fcm-send! [_ _])
                       (fcm-validate-token [_ _])
                       (fcm-send-multicast! [_ _ tokens]
                         (mapv (fn [t] {:success? false :token-invalid? true :device-token t :platform :fcm})
                               tokens)))]
    (doseq [[platform app] [[:fcm "com.android"] [:apns "com.ios"]]]
      (ports/register-device! device-store user-id
                              {:token "same-token" :platform platform :app-id app :tenant-id tenant-id}))
    (jobs/handle-send-push {:device-store    device-store
                            :analytics-store (p/->PushAnalyticsStore pt/*db*)
                            :fcm-provider    rejecting
                            :apns-provider   (mock/->MockAPNsProvider)}
                           {:notification-id :scoped-invalid :data {} :user-id user-id
                            :tenant-id tenant-id :locale :en})
    (is (= [:apns] (map :platform (ports/get-user-devices device-store user-id))))
    (is (= 2 (:n (jdbc/execute-one! (:datasource pt/*db*)
                                    ["SELECT COUNT(*) AS n FROM push_device_tokens WHERE token = 'same-token'"]
                                    {:builder-fn rs/as-unqualified-lower-maps})))
        "deactivated, not deleted")))

(def ^:private rejecting-fcm
  (reify ports/IFCMProvider
    (fcm-send! [_ _])
    (fcm-validate-token [_ _])
    (fcm-send-multicast! [_ _ tokens]
      (mapv (fn [t] {:success? false :token-invalid? true :device-token t :platform :fcm}) tokens))))

(deftest ^:integration ^:security a-broadcast-rejection-leaves-the-token-on-another-platform-active
  (registry/register-push! {:id :scoped-bcast :title "Hi" :body "There" :channels #{:fcm}})
  (let [device-store (p/->DeviceTokenStore pt/*db*)
        user-id      (random-uuid)
        tenant-id    (random-uuid)]
    (doseq [[platform app] [[:fcm "com.android"] [:apns "com.ios"]]]
      (ports/register-device! device-store user-id
                              {:token "bcast-same" :platform platform :app-id app :tenant-id tenant-id}))
    (jobs/handle-broadcast {:device-store    device-store
                            :analytics-store (p/->PushAnalyticsStore pt/*db*)
                            :fcm-provider    rejecting-fcm}
                           {:notification-id :scoped-bcast :data {} :platform :fcm
                            :tenant-id (str tenant-id) :locale :en})
    (is (= [:apns] (map :platform (ports/get-user-devices device-store user-id))))))

(defn- recording-store
  "A store of `devices` that records its invalidation calls; `scoped?` adds
   IScopedTokenInvalidation."
  [devices calls scoped?]
  (let [record! #(swap! calls conj %)]
    (if scoped?
      (reify
        ports/IDeviceTokenStore
        (get-user-devices [_ _] devices)
        (register-device! [_ _ _])
        (unregister-device! [_ _ _])
        (get-devices-by-platform [_ _ _] [])
        (cleanup-stale-tokens! [_ _])
        (mark-token-invalid! [_ t] (record! [:all t]))
        ports/IScopedTokenInvalidation
        (mark-device-invalid! [_ t platform tenant] (record! [:scoped t platform tenant])))
      (reify
        ports/IDeviceTokenStore
        (get-user-devices [_ _] devices)
        (register-device! [_ _ _])
        (unregister-device! [_ _ _])
        (get-devices-by-platform [_ _ _] [])
        (cleanup-stale-tokens! [_ _])
        (mark-token-invalid! [_ t] (record! [:all t]))))))

(deftest ^:integration ^:security a-rejection-is-scoped-to-the-tenant-of-the-device-sent-to
  ;; Across tenants, the job has no tenant of its own: the device's is the one (BOU-1136).
  (registry/register-push! {:id :scoped-tenant :title "Hi" :body "There" :channels #{:fcm}})
  (let [calls  (atom [])
        tenant (random-uuid)
        store  (recording-store [{:token "t" :platform :fcm :active? true :tenant-id tenant}] calls true)]
    (jobs/handle-send-push {:device-store store :analytics-store (p/->PushAnalyticsStore pt/*db*)
                            :fcm-provider rejecting-fcm :apns-provider (mock/->MockAPNsProvider)}
                           {:notification-id :scoped-tenant :data {} :user-id (random-uuid)
                            :all-tenants? true :locale :en})
    (is (= [[:scoped "t" :fcm tenant]] @calls))))

(deftest ^:integration ^:security a-rejected-token-no-device-was-sent-leaves-everything-active
  ;; A nil tenant would hit the rows of no tenant instead (BOU-1136).
  (registry/register-push! {:id :unmatched :title "Hi" :body "There" :channels #{:fcm}})
  (let [calls (atom [])
        store (recording-store [{:token "t" :platform :fcm :active? true}] calls true)
        other (reify ports/IFCMProvider
                (fcm-send! [_ _])
                (fcm-validate-token [_ _])
                (fcm-send-multicast! [_ _ tokens]
                  (mapv (fn [_] {:success? false :token-invalid? true :device-token "other" :platform :fcm})
                        tokens)))]
    (jobs/handle-send-push {:device-store store :analytics-store (p/->PushAnalyticsStore pt/*db*)
                            :fcm-provider other :apns-provider (mock/->MockAPNsProvider)}
                           {:notification-id :unmatched :data {} :user-id (random-uuid) :locale :en})
    (is (empty? @calls))))

(deftest ^:integration a-store-without-scoped-invalidation-keeps-the-old-call
  (registry/register-push! {:id :unscoped :title "Hi" :body "There" :channels #{:fcm}})
  (let [calls (atom [])
        store (recording-store [{:token "t" :platform :fcm :active? true}] calls false)]
    (jobs/handle-send-push {:device-store store :analytics-store (p/->PushAnalyticsStore pt/*db*)
                            :fcm-provider rejecting-fcm :apns-provider (mock/->MockAPNsProvider)}
                           {:notification-id :unscoped :data {} :user-id (random-uuid) :locale :en})
    (is (= [[:all "t"]] @calls))))

;; --- callback round trip ---

(deftest ^:integration a-sent-push-carries-the-token-its-callback-needs
  ;; Nothing called generate-callback-token, so every callback was refused (BOU-844).
  ;; A provider without IPerDeviceSend gets one send per device.
  (registry/register-push! {:id :orders/shipped :title "Hi" :body "There" :channels #{:fcm :apns}})
  (let [device-store    (p/->DeviceTokenStore pt/*db*)
        analytics-store (p/->PushAnalyticsStore pt/*db*)
        user-id         (random-uuid)
        apns-token      (apply str (repeat 64 "b"))
        sent            (atom {})
        fcm             (reify ports/IFCMProvider
                          (fcm-send! [_ payload]
                            (swap! sent assoc :fcm (get-in payload [:message :data]))
                            (ports/fcm-send! (mock/->MockFCMProvider) payload))
                          (fcm-validate-token [_ _])
                          (fcm-send-multicast! [_ _ _]))
        apns            (reify ports/IAPNsProvider
                          (apns-send! [_ payload token]
                            (swap! sent assoc :apns (:data payload))
                            (ports/apns-send! (mock/->MockAPNsProvider) payload token))
                          (apns-send-batch! [_ _ _]))
        secret          "test-callback-secret-32chars!!!"]
    (ports/register-device! device-store user-id {:token "fcm-cb" :platform :fcm :app-id "com.test"})
    (ports/register-device! device-store user-id {:token apns-token :platform :apns :app-id "com.test"})
    (jobs/handle-send-push {:device-store    device-store
                            :analytics-store analytics-store
                            :fcm-provider    fcm
                            :apns-provider   apns
                            :callback-secret secret}
                           {:notification-id :orders/shipped :data {:k "v"} :user-id user-id :locale :en})
    ;; FCM data travels as strings, APNs data as JSON: both arrive as strings.
    (doseq [[platform device-token data] [[:fcm "fcm-cb" (update-keys (:fcm @sent) keyword)]
                                          [:apns apns-token (:apns @sent)]]]
      (is (= "v" (:k data)))
      (is (= 204 (:status (handlers/analytics-callback-handler
                           {:analytics-store analytics-store :callback-secret secret}
                           {:body-params {:device-token        device-token
                                          :provider-message-id (:provider-message-id data)
                                          :callback-token      (:callback-token data)
                                          :notification-id     (:notification-id data)
                                          :event-type          "delivered"
                                          :platform            (name platform)}})))
          (name platform)))
    (is (= {:sent 2 :delivered 2}
           (select-keys (ports/get-push-stats analytics-store :orders/shipped {}) [:sent :delivered])))
    (testing "each callback row joins its sent row, which keeps the provider's id (BOU-849)"
      (let [joined (jdbc/execute! (:datasource pt/*db*)
                                  ["SELECT s.provider_message_id AS provider_id, c.device_token AS device
                                      FROM push_analytics_events s
                                      JOIN push_analytics_events c ON c.callback_id = s.callback_id
                                     WHERE s.event_type = 'sent' AND c.event_type = 'delivered'"]
                                  {:builder-fn rs/as-unqualified-lower-maps})]
        (is (= #{"fcm-cb" apns-token} (set (map :device joined))))
        (is (every? #(str/starts-with? (:provider_id %) "mock-") joined) (pr-str joined))))))

(deftest ^:integration a-broadcast-gives-every-device-its-own-token
  ;; One id and token per job meant every device of a broadcast shared them (BOU-849).
  (registry/register-push! {:id :bcast-tokens :title "Alert" :body "Msg" :channels #{:fcm}})
  (let [device-store (p/->DeviceTokenStore pt/*db*)
        sent         (atom [])
        fcm          (reify
                       ports/IFCMProvider
                       (fcm-send! [_ _])
                       (fcm-validate-token [_ _])
                       (fcm-send-multicast! [_ _ _])
                       ports/IPerDeviceSend
                       (send-each! [_ sends]
                         (swap! sent into sends)
                         (ports/send-each! (mock/->MockFCMProvider) sends)))]
    (doseq [i (range 3)]
      (ports/register-device! device-store (random-uuid)
                              {:token (str "bcast-" i) :platform :fcm :app-id "com.test"}))
    (jobs/handle-broadcast {:device-store    device-store
                            :analytics-store (p/->PushAnalyticsStore pt/*db*)
                            :fcm-provider    fcm
                            :callback-secret "secret"}
                           {:notification-id :bcast-tokens :data {} :platform :fcm :locale :en})
    (is (= 3 (count @sent)))
    (is (= 3 (count (set (map #(get-in (second %) [:message :data "callback-token"]) @sent)))))
    (is (every? (fn [[token payload]] (= token (get-in payload [:message :token]))) @sent))))

(deftest ^:integration a-push-token-lives-as-long-as-configured
  (registry/register-push! {:id :ttl-push :title "Hi" :body "There" :channels #{:fcm}})
  (let [device-store (p/->DeviceTokenStore pt/*db*)
        user-id      (random-uuid)
        sent         (atom [])
        fcm          (reify
                       ports/IFCMProvider
                       (fcm-send! [_ _])
                       (fcm-validate-token [_ _])
                       (fcm-send-multicast! [_ _ _])
                       ports/IPerDeviceSend
                       (send-each! [_ sends]
                         (swap! sent into sends)
                         (ports/send-each! (mock/->MockFCMProvider) sends)))]
    (ports/register-device! device-store user-id {:token "ttl-dev" :platform :fcm :app-id "com.test"})
    (jobs/handle-send-push {:device-store               device-store
                            :analytics-store            (p/->PushAnalyticsStore pt/*db*)
                            :fcm-provider               fcm
                            :callback-secret            "s"
                            :callback-token-ttl-seconds 3600}
                           {:notification-id :ttl-push :data {} :user-id user-id :locale :en})
    (let [token    (get-in (second (first @sent)) [:message :data "callback-token"])
          lifetime (- (parse-long (second (str/split token #"\.")))
                      (quot (System/currentTimeMillis) 1000))]
      (is (<= 3595 lifetime 3600) token))))

(deftest ^:integration app-data-keys-the-callback-replaces-are-named
  (registry/register-push! {:id :shadowed :title "Hi" :body "There" :channels #{:fcm}})
  (log-test/with-log
    (jobs/handle-broadcast {:device-store (p/->DeviceTokenStore pt/*db*) :callback-secret "s"}
                           {:notification-id :shadowed :data {:callback-token "mine"} :platform :fcm})
    (is (log-test/logged? 'wagoe.push.shell.jobs :warn #"callback-token"))))

;; --- Web Push (BOU-1125) ---

(def ^:private web-keys
  {:p256dh "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
   :auth   "BTBZMqHH6r4Tts7J_aSIgg"})

(deftest ^:integration a-browser-subscription-registers-as-a-device
  (let [store    (p/->DeviceTokenStore pt/*db*)
        user-id  (random-uuid)
        register #(handlers/register-device-handler {:device-store store}
                                                    {:user {:id user-id} :uri "/api/v1/push/devices" :body-params %})
        endpoint "https://fcm.googleapis.com/fcm/send/sub-1"]
    (is (= 201 (:status (register {:token endpoint :keys web-keys :platform "web" :app-id "web"}))))
    (is (= [{:token endpoint :platform :web :keys web-keys}]
           (map #(select-keys % [:token :platform :keys]) (ports/get-user-devices store user-id))))
    (testing "a web device needs its keys and an https endpoint"
      (is (= 400 (:status (register {:token endpoint :platform "web" :app-id "web"}))))
      (is (= 400 (:status (register {:token "http://fcm.googleapis.com/x" :keys web-keys :platform "web" :app-id "web"}))))
      (is (= 400 (:status (register {:token endpoint :keys (assoc web-keys :auth "short") :platform "web" :app-id "web"})))))
    (testing "a native device keeps no keys"
      (is (= 201 (:status (register {:token "fcm:native" :platform "fcm" :app-id "com.test"}))))
      (is (not (contains? (first (filter #(= "fcm:native" (:token %)) (ports/get-user-devices store user-id))) :keys))))))

(deftest ^:integration an-expired-subscription-removes-the-device
  ;; 404 or 410 from the push service: as FCM's UNREGISTERED, the device stops receiving.
  (registry/register-push! {:id :web-gone :title "Hi" :body "There" :channels #{:web}})
  (let [device-store (p/->DeviceTokenStore pt/*db*)
        user-id      (random-uuid)
        sent         (atom [])
        gone         (reify ports/IWebPushProvider
                       (web-push-send! [_ payload]
                         (swap! sent conj payload)
                         (let [endpoint (get-in payload [:subscription :endpoint])
                               expired? (str/ends-with? endpoint "expired")]
                           {:success?       (not expired?)
                            :device-token   endpoint
                            :platform       :web
                            :token-invalid? expired?})))]
    (ports/register-device! device-store user-id {:token "https://fcm.googleapis.com/fcm/send/expired"
                                                  :keys web-keys :platform :web :app-id "web"})
    (ports/register-device! device-store user-id {:token "https://web.push.apple.com/live"
                                                  :keys web-keys :platform :web :app-id "web"})
    (jobs/handle-send-push {:device-store      device-store
                            :analytics-store   (p/->PushAnalyticsStore pt/*db*)
                            :web-push-provider gone
                            :callback-secret   "test-callback-secret-32chars!!!"}
                           {:notification-id :web-gone :data {} :user-id user-id :locale :en})
    (is (= #{web-keys} (set (map #(get-in % [:subscription :keys]) @sent))) "each send carries its device's keys")
    (is (some #(get-in % [:data :data "callback-token"]) @sent) "a web push carries its callback token")
    (is (= ["https://web.push.apple.com/live"] (map :token (ports/get-user-devices device-store user-id))))))

(deftest ^:integration a-web-device-without-a-provider-fails-its-send
  (let [results (service/deliver-to-platform! {} :web {:title "t" :body "b" :data {}}
                                              [{:token "https://fcm.googleapis.com/x" :keys web-keys}])]
    (is (= [:no-provider] (map #(get-in % [:error :type]) results)))))
