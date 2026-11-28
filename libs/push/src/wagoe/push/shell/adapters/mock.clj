(ns wagoe.push.shell.adapters.mock
  (:require [wagoe.push.core.device :as device]
            [wagoe.push.ports :as ports]
            [clojure.tools.logging :as log])
  (:import [java.util UUID]))

(defrecord MockFCMProvider []
  ports/IFCMProvider

  (fcm-send! [_ payload]
    (let [token (get-in payload [:message :token])
          msg-id (str "mock-fcm-" (UUID/randomUUID))]
      (log/infof "Mock FCM: sent to %s → %s" (device/token-preview token) msg-id)
      {:success?   true
       :message-id msg-id
       :device-token token
       :platform   :fcm}))

  (fcm-send-multicast! [_ _payload tokens]
    (log/infof "Mock FCM: multicast to %d tokens" (count tokens))
    (mapv (fn [token]
            {:success?     true
             :message-id   (str "mock-fcm-" (UUID/randomUUID))
             :device-token token
             :platform     :fcm})
          tokens))

  (fcm-validate-token [_ token]
    (log/infof "Mock FCM: validate token %s → valid" (device/token-preview token))
    {:valid? true :token token})

  ports/IPerDeviceSend

  (send-each! [this sends]
    (ports/fcm-send-multicast! this nil (mapv first sends))))

(defrecord MockAPNsProvider []
  ports/IAPNsProvider

  (apns-send! [_ _payload device-token]
    (let [apns-id (str "mock-apns-" (UUID/randomUUID))]
      (log/infof "Mock APNs: sent to %s → %s" (device/token-preview device-token) apns-id)
      {:success?     true
       :apns-id      apns-id
       :message-id   apns-id
       :device-token device-token
       :platform     :apns}))

  (apns-send-batch! [_ _payload device-tokens]
    (log/infof "Mock APNs: batch to %d tokens" (count device-tokens))
    (mapv (fn [token]
            {:success?     true
             :apns-id      (str "mock-apns-" (UUID/randomUUID))
             :message-id   (str "mock-apns-" (UUID/randomUUID))
             :device-token token
             :platform     :apns})
          device-tokens))

  ports/IPerDeviceSend

  (send-each! [this sends]
    (ports/apns-send-batch! this nil (mapv first sends))))

(defrecord MockWebPushProvider []
  ports/IWebPushProvider

  (web-push-send! [_ payload]
    (let [endpoint (get-in payload [:subscription :endpoint])]
      (log/infof "Mock Web Push: sent to %s" (device/token-preview endpoint))
      {:success?     true
       :message-id   (str "mock-web-" (UUID/randomUUID))
       :device-token endpoint
       :platform     :web}))

  ports/IPerDeviceSend

  (send-each! [this sends]
    (mapv #(ports/web-push-send! this (second %)) sends)))
