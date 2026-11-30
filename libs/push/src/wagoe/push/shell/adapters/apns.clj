(ns wagoe.push.shell.adapters.apns
  (:require [wagoe.push.ports :as ports]
            [wagoe.push.schema :as schema]
            [wagoe.push.core.device :as device]
            [wagoe.push.shell.adapters.concurrent :as concurrent]
            [cheshire.core :as json]
            [clojure.tools.logging :as log])
  (:import [java.net URI]
           [java.net.http HttpClient HttpClient$Version HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files Paths]
           [java.security KeyFactory]
           [java.security.spec PKCS8EncodedKeySpec]
           [java.time Duration Instant]
           [java.util Base64]))

(defn- load-p8-key [key-path]
  (let [raw    (String. (Files/readAllBytes (Paths/get key-path (into-array String []))))
        pem    (-> raw
                   (.replace "-----BEGIN PRIVATE KEY-----" "")
                   (.replace "-----END PRIVATE KEY-----" "")
                   (.replaceAll "\\s" ""))
        decoded (.decode (Base64/getDecoder) pem)
        spec   (PKCS8EncodedKeySpec. decoded)]
    (.generatePrivate (KeyFactory/getInstance "EC") spec)))

(defn- base64url [^bytes bs]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs))

(defn- make-jwt [team-id key-id private-key now]
  (let [header  (json/generate-string {:alg "ES256" :kid key-id})
        payload (json/generate-string {:iss team-id :iat now})
        signing-input (str (base64url (.getBytes header StandardCharsets/UTF_8))
                           "." (base64url (.getBytes payload StandardCharsets/UTF_8)))
        ;; P1363: the raw 64-byte R||S that ES256 requires, not DER (BOU-1128).
        sig     (let [signer (java.security.Signature/getInstance "SHA256withECDSAinP1363Format")]
                  (.initSign signer private-key)
                  (.update signer (.getBytes signing-input StandardCharsets/UTF_8))
                  (.sign signer))]
    (str signing-input "." (base64url sig))))

(def ^:private jwt-max-age-seconds
  "Apple refuses a token over an hour old and one refreshed within 20 minutes
   (429 TooManyProviderTokenUpdates)."
  (* 45 60))

(defn- provider-jwt
  "The cached token, or a new one once it is `jwt-max-age-seconds` old. A
   provider built without :jwt-cache signs per call, as before (BOU-1131)."
  [{:keys [team-id key-id private-key jwt-cache]} now]
  (if-not jwt-cache
    (make-jwt team-id key-id private-key now)
    (:jwt (swap! jwt-cache
                 (fn [{:keys [iat] :as c}]
                   (if (and c (< (- now iat) jwt-max-age-seconds))
                     c
                     {:jwt (make-jwt team-id key-id private-key now) :iat now}))))))

(defn- epoch-now [] (.getEpochSecond (Instant/now)))

(defn- apns-host [sandbox?]
  (if sandbox?
    "https://api.sandbox.push.apple.com"
    "https://api.push.apple.com"))

(defn- build-apns-request [host bundle-id jwt payload device-token]
  (let [url  (str host "/3/device/" device-token)
        body (json/generate-string payload)]
    (-> (HttpRequest/newBuilder)
        (.uri (URI/create url))
        (.header "Content-Type" "application/json")
        (.header "Authorization" (str "bearer " jwt))
        (.header "apns-topic" bundle-id)
        (.header "apns-push-type" (if (= 1 (get-in payload [:aps :content-available]))
                                    "background" "alert"))
        (.POST (HttpRequest$BodyPublishers/ofString body StandardCharsets/UTF_8))
        (.timeout (Duration/ofSeconds 10))
        (.build))))

(defn- parse-apns-response [response device-token]
  (if (<= 200 (.statusCode response) 299)
    (let [apns-id-opt (.firstValue (.headers response) "apns-id")]
      {:success?     true
       :apns-id      (when (.isPresent apns-id-opt) (.get apns-id-opt))
       :message-id   (when (.isPresent apns-id-opt) (.get apns-id-opt))
       :device-token device-token
       :platform     :apns})
    (let [resp-body (try (json/parse-string (.body response) true) (catch Exception _ {}))
          reason    (:reason resp-body)]
      (log/warnf "APNs send failed: %d %s" (.statusCode response) reason)
      {:success?       false
       :device-token   device-token
       :platform       :apns
       :error          {:type :provider-rejected :message reason}
       :token-invalid? (contains? #{"BadDeviceToken" "Unregistered"} reason)})))

(defn- hex-token?
  "Registration checks it too; this covers rows stored before (BOU-1131)."
  [token]
  (and (string? token) (some? (re-matches schema/apns-token-pattern token))))

(defn- bad-token
  "Refused here, never sent to Apple."
  [token]
  (log/warnf "APNs token %s is not hex; not sent" (device/token-preview token))
  {:success?       false
   :device-token   token
   :platform       :apns
   :error          {:type :invalid-token :message "not a hex APNs token"}
   :token-invalid? true})

(defn- send-all
  "Per-token results, in order; a token that is not hex is never sent."
  [{:keys [bundle-id sandbox? http-client] :as provider} sends]
  (let [jwt  (provider-jwt provider (epoch-now))
        host (apns-host sandbox?)
        sent (.iterator ^java.util.List
              (concurrent/send-all
               http-client :apns
               (fn [token payload] (build-apns-request host bundle-id jwt payload token))
               parse-apns-response (filterv (comp hex-token? first) sends)))]
    (mapv (fn [[token]] (if (hex-token? token) (.next sent) (bad-token token))) sends)))

(defrecord APNsProvider [team-id key-id private-key bundle-id sandbox? http-client]
  ports/IAPNsProvider

  (apns-send! [this payload device-token]
    (if-not (hex-token? device-token)
      (bad-token device-token)
      (let [jwt     (provider-jwt this (epoch-now))
            host    (apns-host sandbox?)
            request (build-apns-request host bundle-id jwt payload device-token)
            response (.send ^HttpClient http-client request (HttpResponse$BodyHandlers/ofString))]
        (parse-apns-response response device-token))))

  (apns-send-batch! [this payload device-tokens]
    (send-all this (mapv (fn [token] [token payload]) device-tokens)))

  ports/IPerDeviceSend

  (send-each! [this sends]
    (send-all this sends)))

(defn make-apns-provider [team-id key-id key-path bundle-id sandbox?]
  (let [pk     (load-p8-key key-path)
        client (-> (HttpClient/newBuilder)
                   (.version HttpClient$Version/HTTP_2)
                   (.connectTimeout (Duration/ofSeconds 10))
                   (.build))]
    ;; One provider token per process, reused across sends (BOU-1131).
    (assoc (->APNsProvider team-id key-id pk bundle-id sandbox? client)
           :jwt-cache (atom nil))))
