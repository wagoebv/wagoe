(ns wagoe.push.ports
  "Protocol definitions for push notification delivery, device management, and analytics.")

;; ===== Service =====

(defprotocol IPushService
  (send-push! [this notification-id data opts]
    "Enqueue push delivery for all user devices. opts: {:user-id uuid, :locale kw,
     :tenant-id, :all-tenants? bool}. The bound tenant wins over `:tenant-id`; with
     neither, only devices of no tenant are reached, every tenant's only with
     `:all-tenants? true` outside a tenant.")
  (schedule-push! [this notification-id data opts scheduled-at]
    "Schedule push for future delivery via jobs. opts as `send-push!`.")
  (broadcast! [this notification-id data opts]
    "Send to all registered devices matching opts: {:platform kw, :app-id str,
     :tenant-id, :all-tenants? bool}, kept to a tenant as `send-push!`."))

;; ===== Providers =====

(defprotocol IFCMProvider
  (fcm-send! [this payload]
    "Send FCM message. Returns {:success? bool :message-id str :error map}")
  (fcm-send-multicast! [this payload tokens]
    "Send to multiple FCM tokens. Returns per-token results.")
  (fcm-validate-token [this token]
    "Dry-run send to check token validity."))

(defprotocol IAPNsProvider
  (apns-send! [this payload device-token]
    "Send APNs notification. Returns {:success? bool :apns-id str :error map}")
  (apns-send-batch! [this payload device-tokens]
    "Send to multiple APNs devices. Returns per-token results."))

(defprotocol IWebPushProvider
  "Web Push (RFC 8030) to browsers and installed PWAs, VAPID-signed."
  (web-push-send! [this payload]
    "payload: {:subscription {:endpoint str :keys {:p256dh str :auth str}}
     :data map :ttl n :urgency str :topic str}. Returns {:success? bool
     :device-token endpoint :error map :token-invalid? bool}."))

(defprotocol IPerDeviceSend
  "Optional beside IFCMProvider and IAPNsProvider: each device its own payload,
   sent concurrently. Without it, push sends to each device in turn."
  (send-each! [this sends]
    "sends: [[device-token payload] ...]. Per-token results, in order."))

;; ===== Persistence =====

(defprotocol IDeviceTokenStore
  (register-device! [this user-id device-info]
    "Store device token. device-info: {:token str :platform kw :app-id str},
     and :tenant-id, the tenant it was registered in, which sends filter on.
     Throws `{:type :conflict}` when another tenant holds the token, under any
     app-id: a token is one device (BOU-994).")
  (unregister-device! [this user-id device-token]
    "Remove device token.")
  (get-user-devices [this user-id]
    "All active devices for user.")
  (get-devices-by-platform [this platform opts]
    "Active devices for platform, ordered by id. opts: {:limit n :after-id id}:
     keyset paging, so deactivating a device mid-broadcast shifts no page.
     With :tenant-id, only that tenant's devices.")
  (mark-token-invalid! [this device-token]
    "Flag token as invalid after provider rejection.")
  (cleanup-stale-tokens! [this max-age-days]
    "Purge tokens not used within max-age-days."))

(defprotocol IDeviceLookup
  "Optional beside IDeviceTokenStore: a store without it is scanned instead."
  (find-user-devices [this user-id device-token app-id]
    "The user's active devices with this token, only under app-id unless it is nil."))

(defprotocol IDeviceRemoval
  "Optional beside IDeviceTokenStore: removes the token in one tenant, where
   `unregister-device!` removes it in every tenant (BOU-990)."
  (remove-device! [this user-id device-token tenant-id]
    "Remove the user's registrations of the token in the tenant, active or
     not; a nil tenant-id names no tenant's."))

(defprotocol IScopedTokenInvalidation
  "Optional beside IDeviceTokenStore: one provider's rejection, where
   `mark-token-invalid!` deactivates the token on every platform and in every
   tenant (BOU-1136)."
  (mark-device-invalid! [this device-token platform tenant-id]
    "Deactivate the token's rows on `platform` in `tenant-id`; a nil tenant-id
     means the rows of no tenant."))

;; ===== Analytics =====

(defprotocol IPushAnalyticsStore
  (record-send! [this event]
    "Log send attempt with provider response.")
  (record-delivery! [this event]
    "Log client-reported delivery confirmation.")
  (record-open! [this event]
    "Log client-reported notification open.")
  (get-push-stats [this notification-id opts]
    "Aggregate stats: sent/delivered/opened/failed counts.")
  (cleanup-old-events! [this retention-days]
    "Purge analytics events older than retention-days."))
