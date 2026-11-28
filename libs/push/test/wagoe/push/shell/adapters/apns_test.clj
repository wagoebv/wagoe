(ns wagoe.push.shell.adapters.apns-test
  "The APNs provider token is an ES256 JWT (BOU-1128)."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [wagoe.push.shell.adapters.apns :as apns])
  (:import [java.security KeyPairGenerator Signature]
           [java.security.spec ECGenParameterSpec]
           [java.util Base64]))

(defn- b64url-decode [^String s] (.decode (Base64/getUrlDecoder) s))

(deftest ^:unit ^:security the-provider-token-is-es256
  (let [kpg     (doto (KeyPairGenerator/getInstance "EC") (.initialize (ECGenParameterSpec. "secp256r1")))
        kp      (.generateKeyPair kpg)
        jwt     (#'apns/make-jwt "TEAM123456" "KEY1234567" (.getPrivate kp))
        [h p s] (str/split jwt #"\.")
        sig     (b64url-decode s)]
    (is (= {:alg "ES256" :kid "KEY1234567"} (json/parse-string (String. ^bytes (b64url-decode h) "UTF-8") true)))
    (is (= 64 (alength ^bytes sig)) "raw R||S, not DER")
    (is (.verify (doto (Signature/getInstance "SHA256withECDSAinP1363Format")
                   (.initVerify (.getPublic kp))
                   (.update (.getBytes (str h "." p) "UTF-8")))
                 sig))))
