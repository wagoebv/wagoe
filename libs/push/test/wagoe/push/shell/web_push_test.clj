(ns wagoe.push.shell.web-push-test
  "Web Push without a network: the RFC 8291 test vector, the VAPID JWT, and
   the adapter against a fake HttpClient."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cheshire.core :as json]
            [wagoe.push.core.delivery :as delivery]
            [wagoe.push.core.device :as device]
            [wagoe.push.ports :as ports]
            [wagoe.push.shell.adapters.web-push :as web-push]
            [wagoe.push.shell.module-wiring :as wiring]
            [wagoe.push.shell.web-push-crypto :as crypto])
  (:import [java.io ByteArrayOutputStream]
           [java.net.http HttpClient HttpHeaders HttpRequest HttpResponse]
           [java.nio ByteBuffer]
           [java.security KeyPair Signature]
           [java.util Arrays]
           [java.util.concurrent CompletableFuture Flow$Subscriber]
           [java.util.function BiPredicate]
           [javax.crypto Cipher KeyAgreement Mac]
           [javax.crypto.spec GCMParameterSpec SecretKeySpec]))

;; RFC 8291 Appendix A
(def ^:private as-private "yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw")
(def ^:private as-public "BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8")
(def ^:private ua-private "q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94")
(def ^:private ua-public "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4")
(def ^:private auth-secret "BTBZMqHH6r4Tts7J_aSIgg")
(def ^:private salt "DGv6ra1nlYgDCS1FRnbzlw")
(def ^:private rfc-message
  (str "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8w"
       "EqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"))

(def ^:private d crypto/b64url-decode)

(deftest ^:unit ^:security encryption-matches-the-rfc-8291-test-vector
  (let [kp  (KeyPair. (crypto/raw->public-key (d as-public)) (crypto/raw->private-key (d as-private)))
        out (crypto/encrypt (.getBytes "When I grow up, I want to be a watermelon" "UTF-8")
                            (d ua-public) (d auth-secret) kp (d salt))]
    (is (= rfc-message (crypto/b64url-encode out)))))

(defn- der
  "Raw R||S as the DER SEQUENCE plain SHA256withECDSA verifies."
  ^bytes [^bytes raw]
  (let [int-der (fn [^bytes half]
                  (let [n (.toByteArray (BigInteger. 1 half))]
                    (byte-array (concat [2 (alength n)] n))))
        r (int-der (Arrays/copyOfRange raw 0 32))
        s (int-der (Arrays/copyOfRange raw 32 64))]
    (byte-array (concat [0x30 (+ (alength r) (alength s))] r s))))

(deftest ^:unit ^:security the-vapid-jwt-verifies-with-the-public-key
  (let [{:keys [public-key private-key]} (crypto/generate-vapid-keys)
        jwt          (crypto/vapid-jwt (crypto/raw->private-key (d private-key))
                                       "https://fcm.googleapis.com" "mailto:ops@example.com" 1700000000)
        [h c s]      (str/split jwt #"\.")
        sig          (d s)
        verifier     (doto (Signature/getInstance "SHA256withECDSA")
                       (.initVerify (crypto/raw->public-key (d public-key)))
                       (.update (.getBytes (str h "." c) "US-ASCII")))]
    (is (= 64 (alength sig)) "ES256 wants raw R||S, not DER")
    (is (.verify verifier (der sig)))
    (is (= {:typ "JWT" :alg "ES256"} (json/parse-string (String. (d h) "UTF-8") true)))
    (is (= {:aud "https://fcm.googleapis.com" :exp 1700000000 :sub "mailto:ops@example.com"}
           (json/parse-string (String. (d c) "UTF-8") true)))))

;; --- The adapter against a fake HttpClient ---

(defn- body-bytes ^bytes [^HttpRequest request]
  (let [out  (ByteArrayOutputStream.)
        done (CompletableFuture.)]
    (.subscribe (.get (.bodyPublisher request))
                (reify Flow$Subscriber
                  (onSubscribe [_ s] (.request s Long/MAX_VALUE))
                  (onNext [_ buf] (let [b (byte-array (.remaining ^ByteBuffer buf))]
                                    (.get ^ByteBuffer buf b)
                                    (.write out b)))
                  (onError [_ e] (.completeExceptionally done e))
                  (onComplete [_] (.complete done nil))))
    (.get done)
    (.toByteArray out)))

(defn- response [status]
  (reify HttpResponse
    (statusCode [_] status)
    (headers [_] (HttpHeaders/of {} (reify BiPredicate (test [_ _ _] true))))
    (body [_] "")))

(defn- fake-client
  "An HttpClient that answers each request with `(status-for request)` and
   keeps what it was sent in `sent`."
  [sent status-for]
  (proxy [HttpClient] []
    (sendAsync
      ([request _handler]
       (swap! sent conj request)
       (CompletableFuture/completedFuture (response (status-for request))))
      ([request handler _push]
       (.sendAsync ^HttpClient this request handler)))))

(defn- hmac ^bytes [^bytes k & parts]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac (SecretKeySpec. k "HmacSHA256"))
    (doseq [^bytes p parts] (.update mac p))
    (.doFinal mac)))

(defn- decrypt
  "The user agent's side of RFC 8291, written out apart from the adapter."
  [^bytes body]
  (let [salt      (Arrays/copyOfRange body 0 16)
        as-pub    (Arrays/copyOfRange body 21 86)
        ecdh      (doto (KeyAgreement/getInstance "ECDH")
                    (.init (crypto/raw->private-key (d ua-private)))
                    (.doPhase (crypto/raw->public-key as-pub) true))
        ikm       (hmac (hmac (d auth-secret) (.generateSecret ecdh))
                        (.getBytes "WebPush: info\u0000" "US-ASCII") (d ua-public) as-pub (byte-array [1]))
        prk       (hmac salt ikm)
        cek       (Arrays/copyOf (hmac prk (.getBytes "Content-Encoding: aes128gcm\u0000\u0001" "US-ASCII")) 16)
        nonce     (Arrays/copyOf (hmac prk (.getBytes "Content-Encoding: nonce\u0000\u0001" "US-ASCII")) 12)
        cipher    (doto (Cipher/getInstance "AES/GCM/NoPadding")
                    (.init Cipher/DECRYPT_MODE (SecretKeySpec. cek "AES") (GCMParameterSpec. 128 nonce)))
        plain     (.doFinal cipher body 86 (- (alength body) 86))]
    (is (= 2 (aget plain (dec (alength plain)))) "the last-record delimiter")
    (json/parse-string (String. plain 0 (dec (alength plain)) "UTF-8") true)))

(def ^:private keys-pair (crypto/generate-vapid-keys))

(defn- provider [client]
  (web-push/->WebPushProvider (crypto/raw->private-key (d (:private-key keys-pair)))
                              (:public-key keys-pair) "mailto:ops@example.com"
                              device/default-web-push-hosts client))

(def ^:private endpoint "https://fcm.googleapis.com/fcm/send/abc123")

(defn- payload [endpoint]
  (delivery/build-web-payload {:title "Hi" :body "There" :priority :high :ttl 60
                               :collapse-key :order-status :deep-link "/orders/1" :data {:order-id 1}}
                              {:token endpoint :keys {:p256dh ua-public :auth auth-secret}}))

(deftest ^:unit ^:security a-push-is-encrypted-to-its-subscription-and-vapid-signed
  (let [sent    (atom [])
        result  (ports/web-push-send! (provider (fake-client sent (constantly 201))) (payload endpoint))
        request ^HttpRequest (first @sent)
        header  #(.orElse (.firstValue (.headers request) %) nil)
        [_ jwt k] (re-matches #"vapid t=([^,]+), k=(.+)" (header "Authorization"))
        claims  (json/parse-string (String. (d (second (str/split jwt #"\."))) "UTF-8") true)]
    (is (:success? result))
    (is (= endpoint (:device-token result)))
    (is (= "aes128gcm" (header "Content-Encoding")))
    (is (= "60" (header "TTL")))
    (is (= "high" (header "Urgency")))
    (is (= "order-status" (header "Topic")))
    (is (= (:public-key keys-pair) k))
    (is (= "https://fcm.googleapis.com" (:aud claims)) "the audience is the push service's origin")
    (is (= {:title "Hi" :body "There" :url "/orders/1" :data {:order-id "1"}}
           (decrypt (body-bytes request))))))

(deftest ^:unit an-expired-subscription-is-a-token-to-drop
  (doseq [[status invalid?] [[404 true] [410 true] [429 false] [500 false]]]
    (let [result (ports/web-push-send! (provider (fake-client (atom []) (constantly status))) (payload endpoint))]
      (is (false? (:success? result)) (str status))
      (is (= invalid? (:token-invalid? result)) (str status)))))

(deftest ^:unit ^:security an-endpoint-off-the-known-push-services-is-never-requested
  (let [sent (atom [])
        p    (provider (fake-client sent (constantly 201)))]
    (doseq [bad ["http://fcm.googleapis.com/fcm/send/x"
                 "https://169.254.169.254/latest/meta-data"
                 "https://localhost/x"
                 "https://fcm.googleapis.com.evil.example/x"
                 "https://user@fcm.googleapis.com/x"]]
      (let [result (ports/web-push-send! p (payload bad))]
        (is (= :endpoint-refused (get-in result [:error :type])) bad)
        (is (:token-invalid? result) bad)))
    (is (empty? @sent))))

(deftest ^:unit sends-keep-their-order-around-a-refusal
  (let [sent    (atom [])
        p       (provider (fake-client sent #(if (str/ends-with? (str (.uri ^HttpRequest %)) "gone") 410 201)))
        results (ports/send-each! p (mapv (fn [e] [e (payload e)])
                                          [endpoint "https://10.0.0.1/x" "https://web.push.apple.com/gone"]))]
    (is (= [true false false] (mapv :success? results)))
    (is (= [:endpoint-refused :provider-rejected] (mapv #(get-in % [:error :type]) (rest results))))
    (is (= 2 (count @sent)))))

(deftest ^:unit ^:security production-refuses-the-example-vapid-keys
  (let [problem #(#'wiring/vapid-problem %1 %2)
        example {:subject     "mailto:ops@example.com"
                 :public-key  "BJwNEHEibbtipohx9FHw1LxTrsSBspo-bSkQcuLxu2pzqKjPJ-3r3l0zI-TdKmrG70FCbjXQ9P7id96x6Y6I1jQ"
                 :private-key "LQFvhJDA9218vF-7vzx7E5ZJ-s4GVnEzrcs2UIbwFaM"}]
    (testing "the docs' pair"
      (is (re-find #"example" (str (problem example false))))
      (is (nil? (problem example true)) "dev keeps its example"))
    (testing "RFC 8291's pair"
      (is (re-find #"example" (str (problem {:subject "mailto:a@b.c" :public-key as-public :private-key as-private} false)))))
    (testing "a generated pair"
      (is (nil? (problem (assoc keys-pair :subject "https://example.com/contact") false))))
    (testing "a public key of another pair"
      (is (re-find #"not the private key's"
                   (str (problem (assoc keys-pair :subject "mailto:a@b.c" :public-key (:public-key example)) false)))))
    (testing "a subject that is no contact"
      (is (re-find #"mailto" (str (problem (assoc keys-pair :subject "ops") false)))))))

(deftest ^:unit web-push-credentials-are-all-or-nothing
  (let [components #(:components (wiring/ig-config {:web-push-credentials %} {}))]
    (is (= {:provider :mock} (:wagoe.push/web-push-provider (components nil))))
    (is (= :web (:provider (:wagoe.push/web-push-provider (components (assoc keys-pair :subject "mailto:a@b.c"))))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"private-key"
                          (components {:subject "mailto:a@b.c" :public-key "x"})))
    (is (= :web (get-in (components (assoc keys-pair :subject "mailto:a@b.c")) [:wagoe.push/service :providers :web])))))
