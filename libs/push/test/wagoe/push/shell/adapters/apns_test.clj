(ns wagoe.push.shell.adapters.apns-test
  "The APNs provider token is an ES256 JWT (BOU-1128), reused for 45 minutes
   (BOU-1131)."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [wagoe.push.ports :as ports]
            [wagoe.push.shell.adapters.apns :as apns]
            [wagoe.push.shell.adapters.concurrent :as concurrent])
  (:import [java.net.http HttpClient HttpHeaders HttpRequest HttpResponse]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.security KeyPairGenerator Signature]
           [java.security.spec ECGenParameterSpec]
           [java.util Base64]
           [java.util.concurrent CompletableFuture]
           [java.util.function BiPredicate]))

(defn- ec-key-pair []
  (.generateKeyPair (doto (KeyPairGenerator/getInstance "EC") (.initialize (ECGenParameterSpec. "secp256r1")))))

(defn- b64url-decode [^String s] (.decode (Base64/getUrlDecoder) s))

(deftest ^:unit ^:security the-provider-token-is-es256
  (let [kp      (ec-key-pair)
        jwt     (#'apns/make-jwt "TEAM123456" "KEY1234567" (.getPrivate kp) 1700000000)
        [h p s] (str/split jwt #"\.")
        sig     (b64url-decode s)]
    (is (= {:alg "ES256" :kid "KEY1234567"} (json/parse-string (String. ^bytes (b64url-decode h) "UTF-8") true)))
    (is (= 64 (alength ^bytes sig)) "raw R||S, not DER")
    (is (.verify (doto (Signature/getInstance "SHA256withECDSAinP1363Format")
                   (.initVerify (.getPublic kp))
                   (.update (.getBytes (str h "." p) "UTF-8")))
                 sig))))

(deftest ^:unit the-provider-token-is-reused-until-45-minutes-old
  ;; Apple answers 429 TooManyProviderTokenUpdates to a new token per push.
  (let [provider {:team-id "TEAM123456" :key-id "KEY1234567"
                  :private-key (.getPrivate (ec-key-pair)) :jwt-cache (atom nil)}
        jwt-at   #(#'apns/provider-jwt provider %)
        iat      #(:iat (json/parse-string (String. ^bytes (b64url-decode (second (str/split % #"\."))) "UTF-8") true))
        old      (jwt-at 1000)]
    (is (= old (jwt-at 1001) (jwt-at (+ 1000 (* 45 60) -1))) "the same token within 45 minutes")
    (let [fresh (jwt-at (+ 1000 (* 45 60)))]
      (is (not= old fresh))
      (is (= (+ 1000 (* 45 60)) (iat fresh)))
      (is (= fresh (jwt-at (+ 1000 (* 50 60)))) "the new one is reused in turn"))))

(defn- p8-file
  "A .p8 key as Apple issues it: PKCS#8 PEM."
  []
  (let [f (doto (Files/createTempFile "apns" ".p8" (make-array FileAttribute 0))
            (-> .toFile .deleteOnExit))]
    (spit (str f) (str "-----BEGIN PRIVATE KEY-----\n"
                       (.encodeToString (Base64/getMimeEncoder) (.getEncoded (.getPrivate (ec-key-pair))))
                       "\n-----END PRIVATE KEY-----\n"))
    (str f)))

(defn- recording-client
  "An HttpClient answering 200 to every request, kept in `requests`."
  [requests]
  (let [ok (reify HttpResponse
             (statusCode [_] 200)
             (headers [_] (HttpHeaders/of {} (reify BiPredicate (test [_ _ _] true))))
             (body [_] ""))]
    (proxy [HttpClient] []
      (send [^HttpRequest r _] (swap! requests conj r) ok)
      (sendAsync [^HttpRequest r _] (swap! requests conj r) (CompletableFuture/completedFuture ok)))))

(deftest ^:unit ^:security every-send-path-uses-one-token-and-sends-only-hex
  (let [requests (atom [])
        provider (assoc (apns/make-apns-provider "TEAM123456" "KEY1234567" (p8-file) "com.example" true)
                        :http-client (recording-client requests))
        hex      (apply str (repeat 64 "a"))
        hex2     (apply str (repeat 64 "b"))]
    (is (:success? (ports/apns-send! provider {:aps {}} hex)))
    (let [[a bad b] (ports/apns-send-batch! provider {:aps {}} [hex "x/../y" hex2])]
      (is (= [hex true] [(:device-token a) (:success? a)]))
      (is (= ["x/../y" true false] [(:device-token bad) (:token-invalid? bad) (:success? bad)]))
      (is (= hex2 (:device-token b)) "results stay in order"))
    (ports/send-each! provider [[hex {:aps {}}]])
    (is (:token-invalid? (ports/apns-send! provider {:aps {}} "?q")))
    (is (= 4 (count @requests)) "nothing went out for the two bad tokens")
    (is (= 1 (count (set (map #(.get (.firstValue (.headers ^HttpRequest %) "Authorization")) @requests))))
        "one provider token for all sends")))

(deftest ^:unit a-request-that-cannot-be-built-fails-alone
  ;; Shared by FCM, APNs and Web Push: one bad token no longer ends the batch.
  (let [requests (atom [])
        request  (fn [token _]
                   (if (= "bad" token)
                     (throw (IllegalArgumentException. "Illegal character in path"))
                     (.build (HttpRequest/newBuilder (java.net.URI/create (str "https://example.com/" token))))))
        results  (concurrent/send-all (recording-client requests) :fcm request
                                      (fn [_ token] {:success? true :device-token token})
                                      [["a" {}] ["bad" {}] ["b" {}]])]
    (is (= [["a" true] ["bad" false] ["b" true]] (mapv (juxt :device-token :success?) results)))
    (is (= :fcm (:platform (second results))))
    (is (= 2 (count @requests)))))
