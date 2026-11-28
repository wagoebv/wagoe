(ns wagoe.push.core.device
  (:import [java.time Instant Duration]))

(defn token-preview
  "The first six characters of a device token, for logs. A full token lets
   anyone holding the provider credentials push to that device (BOU-556)."
  [token]
  (let [t (str token)]
    (str (subs t 0 (min 6 (count t))) "…")))

(defn detect-platform
  "Heuristic platform detection from token format. Returns :fcm, :apns, or nil."
  [token]
  (cond
    (and (string? token) (re-find #":" token) (> (count token) 10)) :fcm
    (and (string? token) (= 64 (count token)) (re-matches #"[a-fA-F0-9]+" token)) :apns
    :else nil))

(def default-web-push-hosts
  "The push services browsers subscribe to: Chrome, Edge, Firefox and Safari."
  ["fcm.googleapis.com" "push.services.mozilla.com" "notify.windows.com" "push.apple.com"])

(defn web-endpoint-allowed?
  "Whether a subscription endpoint is https to one of `hosts` or a subdomain
   of one. The endpoint comes from the browser, so this keeps sends off
   internal addresses."
  [endpoint hosts]
  (let [uri  (try (java.net.URI. (str endpoint)) (catch java.net.URISyntaxException _ nil))
        host (some-> uri .getHost .toLowerCase)]
    (boolean (and host
                  (= "https" (.getScheme uri))
                  (nil? (.getUserInfo uri))
                  (some #(or (= host %) (.endsWith ^String host (str "." %))) hosts)))))

(defn stale-token?
  "Check if device token hasn't been used within max-age-days. Caller supplies current instant."
  [{:keys [last-used-at]} max-age-days now]
  (let [max-age  (Duration/ofDays max-age-days)
        used-at  (if (instance? Instant last-used-at)
                   last-used-at
                   (.toInstant ^java.util.Date last-used-at))
        elapsed  (Duration/between used-at now)]
    (> (.toMillis elapsed) (.toMillis max-age))))

(defn of-tenant
  "Those of `devices` registered in `tenant-id` (BOU-946). Without one, those
   registered in no tenant: a send that lost its tenant reached every tenant's
   devices (BOU-985). `all-tenants?` is the operator's explicit reach."
  ([tenant-id devices] (of-tenant tenant-id false devices))
  ([tenant-id all-tenants? devices]
   (cond
     tenant-id    (let [t (str tenant-id)]
                    (filterv #(= t (some-> (:tenant-id %) str)) devices))
     all-tenants? (vec devices)
     :else        (filterv #(nil? (:tenant-id %)) devices))))

(defn prepare-device-record
  "Pure: build device record from user-id and device-info. Caller supplies id and now."
  [user-id device-info id now]
  (cond-> {:id           id
           :user-id      user-id
           :token        (:token device-info)
           :platform     (:platform device-info)
           :app-id       (:app-id device-info)
           :device-name  (:device-name device-info)
           :os-version   (:os-version device-info)
           :tenant-id    (:tenant-id device-info)
           :active?      true
           :created-at   now
           :last-used-at now}
    (:keys device-info) (assoc :keys (:keys device-info))))
