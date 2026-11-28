(ns wagoe.push.shell.adapters.web-push
  "Web Push adapter: each message encrypted to its subscription (RFC 8291)
   and signed with the app's VAPID key (RFC 8292), sent to the browser's push
   service."
  (:require [wagoe.push.core.delivery :as delivery]
            [wagoe.push.core.device :as device]
            [wagoe.push.ports :as ports]
            [wagoe.push.shell.adapters.concurrent :as concurrent]
            [wagoe.push.shell.web-push-crypto :as crypto]
            [cheshire.core :as json]
            [clojure.tools.logging :as log])
  (:import [java.net URI]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers]
           [java.nio.charset StandardCharsets]
           [java.time Duration Instant]))

(def ^:private jwt-lifetime-seconds
  "Under the 24 hours RFC 8292 §2 allows."
  (* 12 60 60))

(defn- origin [^URI uri]
  (str (.getScheme uri) "://" (.getRawAuthority uri)))

(defn- failure [endpoint type message & [token-invalid?]]
  {:success?       false
   :device-token   endpoint
   :platform       :web
   :error          {:type type :message message}
   :token-invalid? (boolean token-invalid?)})

(defn- encrypt
  "[body nil], or [nil failed-result] for a payload that cannot be sent."
  [{:keys [subscription data]} hosts]
  (let [endpoint  (:endpoint subscription)
        plaintext (.getBytes ^String (json/generate-string data) StandardCharsets/UTF_8)]
    (cond
      (not (device/web-endpoint-allowed? endpoint hosts))
      (do (log/warnf "Web Push: refused endpoint %s, not https to a known push service" (device/token-preview endpoint))
          [nil (failure endpoint :endpoint-refused "Endpoint is not https to an allowed push service" true)])

      (> (alength plaintext) crypto/max-plaintext-bytes)
      [nil (failure endpoint :payload-too-large (str "Payload over " crypto/max-plaintext-bytes " bytes"))]

      :else
      (try
        [(crypto/encrypt plaintext
                         (crypto/b64url-decode (get-in subscription [:keys :p256dh]))
                         (crypto/b64url-decode (get-in subscription [:keys :auth]))
                         (crypto/generate-key-pair) (crypto/random-salt))
         nil]
        (catch Exception e
          ;; Keys that are not a P-256 point never will be: drop the subscription.
          ;; The exception text goes to the log only; a result may reach a JSON body.
          (log/warn e "Web Push: subscription keys do not decode" (device/token-preview endpoint))
          [nil (failure endpoint :invalid-subscription "Subscription keys are not a valid P-256 key" true)])))))

(defn- build-request
  [{:keys [subscription ttl urgency topic]} ^bytes body jwt-for public-key]
  (let [uri (URI/create (:endpoint subscription))]
    (cond-> (-> (HttpRequest/newBuilder)
                (.uri uri)
                (.header "Content-Type" "application/octet-stream")
                (.header "Content-Encoding" "aes128gcm")
                (.header "TTL" (str (or ttl 86400)))
                (.header "Urgency" (or urgency "normal"))
                (.header "Authorization" (str "vapid t=" (jwt-for (origin uri)) ", k=" public-key))
                (.POST (HttpRequest$BodyPublishers/ofByteArray body))
                (.timeout (Duration/ofSeconds 10)))
      topic (.header "Topic" topic)
      true  (.build))))

(defn- parse-response [response endpoint]
  (let [status (.statusCode response)]
    (if (<= 200 status 299)
      {:success?     true
       :message-id   (let [loc (.firstValue (.headers response) "location")]
                       (when (.isPresent loc) (.get loc)))
       :device-token endpoint
       :platform     :web}
      (let [category (delivery/classify-error :web (str status))]
        (log/warnf "Web Push send failed: %d for %s" status (device/token-preview endpoint))
        (failure endpoint :provider-rejected (str status) (= :token-invalid category))))))

(defn- jwt-minter
  "One JWT per push service origin for this batch of sends."
  [private-key subject]
  (let [expires-at (+ (.getEpochSecond (Instant/now)) jwt-lifetime-seconds)]
    (memoize #(crypto/vapid-jwt private-key % subject expires-at))))

(defn- send-all
  [{:keys [private-key public-key subject hosts http-client]} payloads]
  (let [jwt-for  (jwt-minter private-key subject)
        prepared (mapv (fn [p] (into [p] (encrypt p hosts))) payloads)
        results  (concurrent/send-all http-client :web
                                      (fn [_ [p body]] (build-request p body jwt-for public-key))
                                      parse-response
                                      (vec (for [[p body] prepared :when body]
                                             [(get-in p [:subscription :endpoint]) [p body]])))]
    ;; Back in the order given, each refusal where its payload was.
    (first (reduce (fn [[out sent] [_ _ refused]]
                     (if refused [(conj out refused) sent] [(conj out (first sent)) (rest sent)]))
                   [[] results]
                   prepared))))

(defrecord WebPushProvider [private-key public-key subject hosts http-client]
  ports/IWebPushProvider

  (web-push-send! [this payload]
    (first (send-all this [payload])))

  ports/IPerDeviceSend

  (send-each! [this sends]
    (send-all this (mapv second sends))))

(defn make-web-push-provider
  "`public-key` and `private-key` are base64url (as `generate-vapid-keys` gives
   them), `subject` a mailto: or https: contact, `hosts` the push services an
   endpoint may name."
  [{:keys [public-key private-key subject hosts]}]
  (let [client (-> (HttpClient/newBuilder)
                   ;; A redirect could lead off the allowed push service.
                   (.followRedirects HttpClient$Redirect/NEVER)
                   (.connectTimeout (Duration/ofSeconds 10))
                   (.build))]
    (->WebPushProvider (crypto/raw->private-key (crypto/b64url-decode private-key))
                       public-key subject (or (seq hosts) device/default-web-push-hosts) client)))
