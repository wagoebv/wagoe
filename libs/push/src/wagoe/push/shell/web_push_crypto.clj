(ns wagoe.push.shell.web-push-crypto
  "Web Push message encryption (RFC 8291, aes128gcm per RFC 8188) and VAPID
   (RFC 8292) with the JDK alone. Keys travel as base64url: a public key is the
   65-byte uncompressed P-256 point, a private key its 32-byte scalar."
  (:require [cheshire.core :as json])
  (:import [java.math BigInteger]
           [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets]
           [java.security AlgorithmParameters KeyFactory KeyPair KeyPairGenerator SecureRandom Signature]
           [java.security.interfaces ECPrivateKey ECPublicKey]
           [java.security.spec ECGenParameterSpec ECParameterSpec ECPoint ECPrivateKeySpec ECPublicKeySpec]
           [java.util Arrays Base64]
           [javax.crypto Cipher KeyAgreement Mac]
           [javax.crypto.spec GCMParameterSpec SecretKeySpec]))

(def record-size
  "One record per message, so the record size bounds the body (RFC 8291 §4)."
  4096)

(def max-plaintext-bytes
  "What fits in one 4096-byte record: less the 86-byte header, the 16-byte tag and the delimiter."
  (- record-size 86 16 1))

(defn b64url-decode ^bytes [^String s]
  ;; Browsers hand keys over with or without padding.
  (.decode (Base64/getUrlDecoder) (.replace s "=" "")))

(defn b64url-encode [^bytes bs]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs))

(def ^:private ^ECParameterSpec p256
  (let [params (AlgorithmParameters/getInstance "EC")]
    (.init params (ECGenParameterSpec. "secp256r1"))
    (.getParameterSpec params ECParameterSpec)))

(defn- unsigned-32 ^bytes [^BigInteger n]
  (let [bs (.toByteArray n)
        out (byte-array 32)
        len (min 32 (alength bs))]
    (System/arraycopy bs (- (alength bs) len) out (- 32 len) len)
    out))

(defn- concat-bytes ^bytes [& arrays]
  (let [buf (ByteBuffer/allocate (reduce + (map #(alength ^bytes %) arrays)))]
    (doseq [^bytes a arrays] (.put buf a))
    (.array buf)))

(defn raw->public-key
  "An ECPublicKey from the 65-byte uncompressed point."
  ^ECPublicKey [^bytes raw]
  (when-not (and (= 65 (alength raw)) (= 4 (aget raw 0)))
    (throw (ex-info "Not an uncompressed P-256 public key" {:type :invalid-key})))
  (let [x (BigInteger. 1 (Arrays/copyOfRange raw 1 33))
        y (BigInteger. 1 (Arrays/copyOfRange raw 33 65))]
    (.generatePublic (KeyFactory/getInstance "EC") (ECPublicKeySpec. (ECPoint. x y) p256))))

(defn raw->private-key
  "An ECPrivateKey from the 32-byte scalar."
  ^ECPrivateKey [^bytes raw]
  (when-not (= 32 (alength raw))
    (throw (ex-info "Not a 32-byte P-256 private key" {:type :invalid-key})))
  (.generatePrivate (KeyFactory/getInstance "EC") (ECPrivateKeySpec. (BigInteger. 1 raw) p256)))

(defn public-key->raw ^bytes [^ECPublicKey k]
  (let [w (.getW k)]
    (concat-bytes (byte-array [4]) (unsigned-32 (.getAffineX w)) (unsigned-32 (.getAffineY w)))))

(defn private-key->raw ^bytes [^ECPrivateKey k]
  (unsigned-32 (.getS k)))

(defn generate-key-pair
  "A fresh P-256 key pair."
  ^KeyPair []
  (let [g (KeyPairGenerator/getInstance "EC")]
    (.initialize g (ECGenParameterSpec. "secp256r1"))
    (.generateKeyPair g)))

(defn generate-vapid-keys
  "A VAPID key pair as base64url strings, for `:web-push-credentials`."
  []
  (let [kp (generate-key-pair)]
    {:public-key  (b64url-encode (public-key->raw (.getPublic kp)))
     :private-key (b64url-encode (private-key->raw (.getPrivate kp)))}))

(defn random-salt ^bytes []
  (let [salt (byte-array 16)]
    (.nextBytes (SecureRandom.) salt)
    salt))

(defn- hmac ^bytes [^bytes k & parts]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac (SecretKeySpec. k "HmacSHA256"))
    (doseq [^bytes p parts] (.update mac p))
    (.doFinal mac)))

(defn- ascii ^bytes [^String s] (.getBytes s StandardCharsets/US_ASCII))

(def ^:private one (byte-array [1]))
(def ^:private zero (byte-array [0]))

(defn encrypt
  "The aes128gcm body for `plaintext` to a subscription's `ua-public` (raw
   bytes) and `auth` secret, from the sender's one-off `as-key-pair` and
   `salt`. HKDF with one output block is a single HMAC, so it is written so."
  ^bytes [^bytes plaintext ^bytes ua-public ^bytes auth ^KeyPair as-key-pair ^bytes salt]
  (let [as-public (public-key->raw (.getPublic as-key-pair))
        ecdh      (let [ka (KeyAgreement/getInstance "ECDH")]
                    (.init ka (.getPrivate as-key-pair))
                    (.doPhase ka (raw->public-key ua-public) true)
                    (.generateSecret ka))
        prk-key   (hmac auth ecdh)
        ikm       (hmac prk-key (ascii "WebPush: info") zero ua-public as-public one)
        prk       (hmac salt ikm)
        cek       (Arrays/copyOf (hmac prk (ascii "Content-Encoding: aes128gcm") zero one) 16)
        nonce     (Arrays/copyOf (hmac prk (ascii "Content-Encoding: nonce") zero one) 12)
        cipher    (doto (Cipher/getInstance "AES/GCM/NoPadding")
                    (.init Cipher/ENCRYPT_MODE (SecretKeySpec. cek "AES") (GCMParameterSpec. 128 nonce)))
        ;; 0x02 marks the last record; no padding beyond it.
        sealed    (.doFinal cipher (concat-bytes plaintext (byte-array [2])))
        header    (-> (ByteBuffer/allocate 21) (.put salt) (.putInt record-size) (.put (byte 65)) .array)]
    (concat-bytes header as-public sealed)))

(defn vapid-jwt
  "An ES256 JWT for `audience` (the push service's origin), `subject` (a
   mailto: or https: contact) and `expires-at` in epoch seconds."
  [^ECPrivateKey private-key audience subject expires-at]
  (let [part    #(b64url-encode (.getBytes ^String (json/generate-string %) StandardCharsets/UTF_8))
        input   (str (part {:typ "JWT" :alg "ES256"}) "." (part {:aud audience :exp expires-at :sub subject}))
        ;; The P1363 form is the raw R||S a JWS wants; plain SHA256withECDSA gives DER.
        signer  (doto (Signature/getInstance "SHA256withECDSAinP1363Format")
                  (.initSign private-key)
                  (.update (.getBytes input StandardCharsets/US_ASCII)))]
    (str input "." (b64url-encode (.sign signer)))))

(defn key-pair-matches?
  "Whether the private key signs what the public key verifies."
  [^ECPrivateKey private-key ^ECPublicKey public-key]
  (let [msg (ascii "wagoe.push/vapid")
        sig (.sign (doto (Signature/getInstance "SHA256withECDSA") (.initSign private-key) (.update msg)))]
    (.verify (doto (Signature/getInstance "SHA256withECDSA") (.initVerify public-key) (.update msg)) sig)))
