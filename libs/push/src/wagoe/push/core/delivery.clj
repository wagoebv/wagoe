(ns wagoe.push.core.delivery)

(defn stringify-values
  "Convert map keys to strings, values to strings. FCM data field requires string values."
  [m]
  (reduce-kv (fn [acc k v] (assoc acc (name k) (str v))) {} m))

(defn group-devices-by-platform
  "Group devices by :platform key."
  [devices]
  (group-by :platform devices))

(defn build-fcm-payload
  "Pure: transform rendered notification into FCM v1 API payload."
  [notification device-token]
  {:message
   {:token        device-token
    :notification {:title (:title notification)
                   :body  (:body notification)}
    :data         (stringify-values (:data notification))
    :android      {:priority     (name (:priority notification :normal))
                   :ttl          (str (:ttl notification 86400) "s")
                   :collapse_key (some-> (:collapse-key notification) name)
                   :notification {:click_action "OPEN_ACTIVITY"}}}})

(defn build-apns-payload
  "Pure: transform rendered notification into APNs payload."
  [notification]
  {:aps       {:alert             {:title (:title notification)
                                   :body  (:body notification)}
               :sound             (when-not (:silent? notification) "default")
               :badge             1
               :content-available (if (:silent? notification) 1 0)
               :mutable-content   1}
   :deep-link (:deep-link notification)
   :data      (:data notification)})

(defn build-web-payload
  "Pure: the Web Push payload for one subscription; `:data` is what the
   service worker reads from `event.data.json()`."
  [notification {:keys [token keys]}]
  (let [topic (some-> (:collapse-key notification) name)]
    (cond-> {:subscription {:endpoint token :keys keys}
             :data         (cond-> {:title (:title notification)
                                    :body  (:body notification)
                                    :data  (stringify-values (:data notification))}
                             (:deep-link notification) (assoc :url (:deep-link notification))
                             (:silent? notification)   (assoc :silent true))
             :ttl          (:ttl notification 86400)
             :urgency      (if (= :high (:priority notification)) "high" "normal")}
      ;; A Topic is at most 32 base64url characters (RFC 8030 §5.4); others are left off.
      (and topic (re-matches #"[A-Za-z0-9_-]{1,32}" topic)) (assoc :topic topic))))

(def ^:private fcm-error-classification
  {"UNAVAILABLE"        :retryable
   "INTERNAL"           :retryable
   "UNREGISTERED"       :token-invalid
   "INVALID_ARGUMENT"   :token-invalid
   "QUOTA_EXCEEDED"     :rate-limited
   "PERMISSION_DENIED"  :permanent
   "SENDER_ID_MISMATCH" :permanent})

(def ^:private apns-error-classification
  {"ServiceUnavailable" :retryable
   "BadDeviceToken"     :token-invalid
   "Unregistered"       :token-invalid
   "TooManyRequests"    :rate-limited
   "BadCertificate"     :permanent
   "Forbidden"          :permanent})

(def ^:private web-error-classification
  ;; By HTTP status: 404 and 410 mean the subscription is gone (RFC 8030 §7.3).
  {"404" :token-invalid
   "410" :token-invalid
   "429" :rate-limited
   "400" :permanent
   "401" :permanent
   "403" :permanent
   "413" :permanent})

(defn classify-error
  "Pure: classify provider error code into action category. A Web Push code is
   the HTTP status, as a string."
  [platform error-code]
  (let [table (case platform
                :fcm  fcm-error-classification
                :apns apns-error-classification
                :web  web-error-classification)]
    (get table error-code :retryable)))

(defn retry-delay-ms
  "Pure: calculate backoff delay in ms for attempt n."
  [retry-config attempt]
  (case (:backoff retry-config :exponential)
    :exponential (* 1000 (long (Math/pow 2 attempt)))
    :linear      (* 1000 attempt)
    :fixed       2000))

(defn result->analytics-event
  "Pure: transform provider send result into analytics event map. Caller supplies timestamp."
  [notification-id {:keys [device-token platform success? message-id error]} timestamp]
  {:notification-id     notification-id
   :device-token        device-token
   :platform            platform
   :event-type          (if success? :sent :failed)
   :provider-message-id message-id
   :error               error
   :timestamp           timestamp})
