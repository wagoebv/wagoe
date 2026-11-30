(ns wagoe.push.schema
  (:require [malli.core :as m]))

;; --- Enums ---
(def Platform [:enum :fcm :apns :web])
(def Priority [:enum :normal :high])
(def BackoffStrategy [:enum :exponential :linear :fixed])
(def AnalyticsEventType [:enum :sent :delivered :opened :failed])

;; --- Composites ---
(def LocalizedString
  [:or :string [:map-of :keyword :string]])

(def RetryConfig
  [:map
   [:max-attempts [:int {:min 1 :max 10}]]
   [:backoff {:optional true} BackoffStrategy]])

;; --- defpush definition ---
(def PushDefinition
  [:map
   [:id :keyword]
   [:title LocalizedString]
   [:body LocalizedString]
   [:channels [:set Platform]]
   [:priority {:optional true} Priority]
   [:ttl {:optional true} [:int {:min 0}]]
   [:deep-link {:optional true} :string]
   [:silent? {:optional true} :boolean]
   [:collapse-key {:optional true} :keyword]
   [:retry {:optional true} RetryConfig]])

;; --- Device ---
(def WebPushKeys
  "A browser subscription's keys, as `PushSubscription.toJSON()` gives them."
  [:map
   ;; Capped at the columns that store them: web_push_key and web_push_auth.
   [:p256dh [:and [:string {:max 128}]
             [:re {:error/message "should be a base64url P-256 public key"} #"^[A-Za-z0-9_-]{86,88}={0,2}$"]]]
   [:auth [:and [:string {:max 64}]
           [:re {:error/message "should be a base64url 16-byte secret"} #"^[A-Za-z0-9_-]{22,24}={0,2}$"]]]])

(defn- web-subscription-complete?
  "A web device's token is its https endpoint, sent with its keys."
  [{:keys [platform token keys]}]
  (or (not= :web platform)
      (and (some? keys) (string? token) (.startsWith ^String token "https://"))))

(def apns-token-pattern
  "An APNs token goes into the request path to Apple, so only hex (BOU-1131)."
  #"[0-9a-fA-F]{64,200}")

(defn- apns-token-hex?
  [{:keys [platform token]}]
  (or (not= :apns platform)
      (and (string? token) (some? (re-matches apns-token-pattern token)))))

(def DeviceInfo
  [:map
   [:token [:string {:min 1 :max 512}]]
   [:platform Platform]
   [:app-id [:string {:min 1}]]
   [:device-name {:optional true} :string]
   [:os-version {:optional true} :string]
   ;; Only for :web, whose token is the subscription's endpoint (BOU-1125).
   [:keys {:optional true} WebPushKeys]])

(def DeviceRegistration
  "What the register route takes: DeviceInfo, a :web device complete and an
   :apns token in hex. Apart, so DeviceInfo stays a :map that malli.util
   builds on."
  [:and DeviceInfo
   [:fn {:error/message "a :web device needs an https endpoint as its token, and :keys"}
    web-subscription-complete?]
   [:fn {:error/message "an :apns token should be 64 to 200 hex characters"}
    apns-token-hex?]])

(def DeviceRecord
  [:map
   [:id :uuid]
   [:user-id :uuid]
   [:token :string]
   [:platform Platform]
   [:app-id :string]
   [:active? :boolean]
   [:created-at inst?]
   [:last-used-at inst?]])

;; --- Send input ---
(def SendPushInput
  [:map
   [:user-id :uuid]
   [:locale {:optional true} :keyword]])

;; --- Analytics ---
(def AnalyticsEvent
  [:map
   [:id :uuid]
   [:notification-id :keyword]
   [:device-token :string]
   [:event-type AnalyticsEventType]
   [:platform Platform]
   [:user-id {:optional true} :uuid]
   [:provider-message-id {:optional true} :string]
   ;; The id minted for the push, on its sent row and its callbacks' (BOU-849).
   [:callback-id {:optional true} :string]
   [:error {:optional true} :string]
   [:timestamp inst?]])

(def PushStats
  [:map
   [:notification-id :keyword]
   [:sent :int]
   [:delivered :int]
   [:opened :int]
   [:failed :int]
   [:delivery-rate {:optional true} :double]
   [:open-rate {:optional true} :double]])

;; --- Callback ---
(def CallbackPayload
  [:map
   [:device-token :string]
   [:provider-message-id :string]
   [:event-type [:enum :delivered :opened]]
   [:callback-token :string]
   [:notification-id :keyword]
   [:platform Platform]
   [:timestamp {:optional true} inst?]])

;; --- Settings ---
;; The `:wagoe/push` keys checked at boot; the map stays open for the rest.
;; nil is an unset `#env`, so the default. The TTL is capped at a century: an
;; expiry past 12 digits is a token `core.callback/parse-token` refuses.
(def PushSettings
  [:map
   [:callback-token-ttl-seconds {:optional true} [:maybe [:int {:min 1 :max (* 100 365 24 60 60)}]]]
   [:refuse-legacy-callback-tokens? {:optional true} [:maybe :boolean]]
   [:callback-secret {:optional true} [:maybe :string]]])

;; --- Validators ---
(def ^:private push-definition-validator (m/validator PushDefinition))
(def ^:private push-definition-explainer (m/explainer PushDefinition))
(def ^:private device-info-validator (m/validator DeviceInfo))
(def ^:private callback-payload-validator (m/validator CallbackPayload))

(defn valid-push-definition? [d] (push-definition-validator d))
(defn explain-push-definition [d] (push-definition-explainer d))
(defn valid-device-info?
  "Deprecated, goes in 2.0: the routes declare DeviceInfo as `:parameters`."
  {:deprecated "1.1.0-rc-1"}
  [d] (device-info-validator d))

(defn valid-callback?
  "Deprecated, goes in 2.0: the routes declare CallbackPayload as `:parameters`."
  {:deprecated "1.1.0-rc-1"}
  [d] (callback-payload-validator d))
