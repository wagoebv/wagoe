# wagoe-push — Push Notification Library

Multi-platform push notification delivery for FCM (Firebase), APNs (Apple) and Web Push (browsers and PWAs). Device token management, job-based async delivery, HMAC-secured analytics callbacks. Uses `defpush` macro for notification definitions.

## Key Namespaces

| Namespace | Layer | Purpose |
|-----------|-------|---------|
| `wagoe.push.core.notification` | Core | Template rendering, `build-notification` |
| `wagoe.push.shell.registry` | Shell | `defpush` macro and the definition registry |
| `wagoe.push.core.delivery` | Core | Payload building (FCM/APNs/Web Push), error classification, retry calc |
| `wagoe.push.core.device` | Core | Token validation, platform detection, staleness, Web Push endpoint allowlist |
| `wagoe.push.core.analytics` | Core | Rate calculations |
| `wagoe.push.ports` | Ports | IPushService, IFCMProvider, IAPNsProvider, IWebPushProvider, IDeviceTokenStore, IPushAnalyticsStore |
| `wagoe.push.schema` | Schema | Malli schemas for all domain types |
| `wagoe.push.shell.service` | Shell | IPushService impl, HMAC generation/verification |
| `wagoe.push.shell.persistence` | Shell | HoneySQL stores for devices + analytics, on a db-context via `wagoe.platform.database` |
| `wagoe.push.shell.adapters.mock` | Shell | Mock FCM, APNs and Web Push (dev/test) |
| `wagoe.push.shell.adapters.fcm` | Shell | Google FCM v1 API adapter |
| `wagoe.push.shell.adapters.apns` | Shell | Apple APNs HTTP/2 adapter |
| `wagoe.push.shell.adapters.web-push` | Shell | Web Push adapter: VAPID-signed, endpoint allowlist |
| `wagoe.push.shell.web-push-crypto` | Shell | RFC 8291 encryption, VAPID JWT, key generation (JDK only) |
| `wagoe.push.shell.handlers` | Shell | Ring handlers for device CRUD + callback |
| `wagoe.push.shell.jobs` | Shell | Job handlers for async delivery |
| `wagoe.push.shell.module-wiring` | Shell | Integrant lifecycle |

## Migrations

Eight, under `resources/wagoe/push/migrations/`, revealed to the runner by
`resources/wagoe/migration-paths/push.edn`. Without that manifest the directory is never read —
`bb migrate up` reports nothing pending and the first query fails on a missing table, which
is how push shipped until BOU-423. `libs/tools/test/.../migration_manifests_test.clj` fails
when a library adds migrations and forgets the manifest.

## Protocol: IPushService

```clojure
(send-push! [this notification-id data opts])
;; opts: {:user-id uuid, :locale kw}  — enqueues :push/send job, returns job-id

(schedule-push! [this notification-id data opts scheduled-at])
;; same as send-push! but job carries :scheduled-at instant

(broadcast! [this notification-id data opts])
;; opts: {:platform kw, :app-id str}  — enqueues :push/broadcast job, returns job-id
```

## Protocol: IFCMProvider

```clojure
(fcm-send! [this payload])           ;; Single send, returns {:success? :message-id :device-token :platform :error}
(fcm-send-multicast! [this payload tokens])  ;; Concurrent per-token sends via sendAsync
(fcm-validate-token [this token])    ;; Dry-run: sends with validate_only=true data field
```

**FCM multicast is not a true batch API.** `fcm-send-multicast!` fires one `HttpClient/sendAsync` request per token concurrently and collects futures. Each per-token payload is built from the base payload with the token replaced.

## Protocol: IAPNsProvider

```clojure
(apns-send! [this payload device-token])    ;; Single send
(apns-send-batch! [this payload tokens])    ;; Concurrent per-token sendAsync
```

APNs uses ES256 JWT authentication (team-id + key-id + P8 private key). One JWT per provider, reused for 45 minutes (Apple refuses a token refreshed within 20 minutes with 429, and one over an hour old); build the provider with `make-apns-provider`, which installs the cache — `->APNsProvider` alone signs per call. A token that is not 64–200 hex characters is never sent: registration refuses it, and the adapter answers `:token-invalid? true` for one stored earlier. HTTP/2 client required — the APNs HTTP/2 client is built with `HttpClient$Version/HTTP_2`. No dry-run validation equivalent; token validity discovered at send time.

## Protocol: IWebPushProvider

```clojure
(web-push-send! [this payload])
;; payload: {:subscription {:endpoint str :keys {:p256dh str :auth str}}
;;           :data map :ttl n :urgency "normal"|"high" :topic str}
```

A web device's token is its subscription endpoint; its keys are stored beside it
(`web_push_key`, `web_push_auth`) and come back on the device as `:keys`. Each
message gets a fresh key pair and salt, aes128gcm in one 4096-byte record, so
the JSON `:data` is capped at 3993 bytes. One VAPID JWT (12 h) is minted per
push service origin per batch. The adapter implements `IPerDeviceSend` too.

The endpoint is browser input. The adapter sends only to https endpoints on
`device/default-web-push-hosts` (FCM, Mozilla, WNS, Apple) or their subdomains,
or the `:endpoint-hosts` configured instead, and follows no redirect; any other
endpoint is refused and its device deactivated. An allowlist rather than
webhooks' resolve-and-check SSRF guard: push must not depend on webhooks, and
public push services' DNS is not the attacker's. Registration checks only
https and the keys' shape.

An endpoint has `/`, so a web device has no `Location`; `DELETE /push/devices?token=`
removes it, with the same owner and tenant scope as the `:token` route (BOU-1129).
On logout the page calls it and `PushSubscription.unsubscribe()`, or a shared
browser keeps getting the previous user's pushes.

## Protocol: IDeviceTokenStore

```clojure
(register-device! [this user-id device-info])
;; device-info: {:token str :platform kw :app-id str :device-name str :os-version str}
;; Upsert: INSERT; on a unique conflict UPDATE user-id, active, last-used-at. Returns the stored id

(unregister-device! [this user-id device-token])
;; Hard DELETE by user-id + token

(get-user-devices [this user-id])
;; Returns all rows where active=true for user

(get-devices-by-platform [this platform opts])
;; opts: {:limit n :after-id id}, ordered by id; limit capped at 1000. Keyset paging for broadcast

(mark-token-invalid! [this device-token])
;; Sets active=false by token, on every platform and in every tenant

(cleanup-stale-tokens! [this max-age-days])
;; DELETE WHERE active=false AND last_used_at < cutoff
```

`IScopedTokenInvalidation` (optional, BOU-1136): `(mark-device-invalid! [this device-token platform tenant-id])`
sets active=false only on that platform in that tenant (nil: rows of no tenant). Jobs use it when the
store implements it, with the tenant of the device sent to, and fall back to `mark-token-invalid!`.

## Protocol: IPushAnalyticsStore

```clojure
(record-send! [this event])
;; event: {:id uuid :notification-id kw :device-token str :platform kw
;;         :event-type kw :user-id uuid :provider-message-id str :callback-id str
;;         :error str :timestamp inst}
;; Inserts into push_analytics_events. write-once — no updates.

(record-delivery! [this event])  ;; :event-type :delivered, once per :callback-id
(record-open! [this event])      ;; :event-type :opened, once per :callback-id

(get-push-stats [this notification-id opts])
;; GROUP BY event_type COUNT(*) → {:sent n :delivered n :opened n :failed n :notification-id kw}

(cleanup-old-events! [this retention-days])
;; DELETE WHERE timestamp < cutoff
```

## Notification Definition

```clojure
(defpush order-shipped
  {:id           :order-shipped
   :title        {:en "Order Shipped" :nl "Bestelling Verzonden"}
   :body         {:en "Your order {{order-id}} is on its way!"}
   :channels     #{:fcm :apns}
   :priority     :high
   :ttl          3600
   :deep-link    "/orders/{{order-id}}"
   :silent?      false
   :collapse-key :order-status
   :retry        {:max-attempts 3 :backoff :exponential}})
```

`defpush` registers into a global `defonce` atom. Use `clear-registry!` in tests to reset state.

**Linting:** the macro binds a var clj-kondo cannot see from a published jar,
so the bound name reads as an unresolved symbol. From 1.0.0-rc-4,
`wagoe-push` ships a clj-kondo export carrying the rule (BOU-503) — but an
export applies only once copied into `.clj-kondo/imports/`. clj-kondo does not
read exports during an ordinary lint, and `bb check` passes source paths rather
than the classpath. Import them once, and again after changing dependencies:

```bash
bb lint:imports     # writes .clj-kondo/imports/ — commit it
```

Before rc-4, or if you would rather not commit the imports, keep the rule local:

```clojure
{:lint-as {wagoe.push.shell.registry/defpush clojure.core/def}}
```

## Sending

```clojure
;; Direct (via job queue)
(push/send-push! push-service :order-shipped
  {:order-id "ORD-123"} {:user-id user-id :locale :nl})

;; Scheduled
(push/schedule-push! push-service :appointment-reminder
  {:time "14:00"} {:user-id user-id} future-instant)

;; Broadcast
(push/broadcast! push-service :maintenance-alert
  {:message "Downtime at 2am"} {:platform :fcm})
```

All three methods enqueue jobs and return a job UUID immediately — delivery is async.

A device records the tenant its registration ran in. A send or broadcast is kept to the
sender's tenant (the one bound on the thread, else `:tenant-id` in `opts`), which the job
carries (BOU-946). One sent in no tenant reaches the devices registered in no tenant; with
`:all-tenants? true` in `opts`, every device (BOU-985). A token and app-id belong to one
tenant: in it, the last user to register them takes the device over (BOU-683); another
tenant's registration answers 409, under any app-id, since a token is one device
(BOU-994). A token stored in two tenants before then refuses both until one row goes:

```sql
SELECT token FROM push_device_tokens GROUP BY token HAVING COUNT(DISTINCT tenant_id) > 1
```

DELETE removes only the request's tenant's registration (`IDeviceRemoval`). A callback
counts in its send's tenant, so an `:all-tenants?` send's in none; without a recorded send,
in the token's tenant, or none when it has several (BOU-990). The device routes and the
stats keep to the request's tenant.

Jobs go on the `:default` queue, which is the one jobs' default worker pool
polls. To isolate push on its own queue, set `:wagoe/push {:queue :push}` **and**
`:wagoe/jobs {:workers {:queues [:default :push]}}` — a queue no pool names is
never processed, and nothing says so (BOU-418).

## Job Handlers

Two job types registered under `:wagoe.push/job-handlers`:

**`:push/send`** args: `{:notification-id kw :data map :user-id uuid :locale kw}`
1. Look up push-def from registry (throws `:not-found` if missing)
2. `get-user-devices` → filter `:active? true` → group by platform
3. `build-notification` (locale fallback → template render)
4. Per platform group: `deliver-each!`, one payload per device, with a `:callback-secret`; `deliver-to-platform!` without
5. `record-send!` per result; `mark-device-invalid!` (else `mark-token-invalid!`) when `:token-invalid?` is true

**`:push/broadcast`** args: `{:notification-id kw :data map :platform kw :app-id str :locale kw}`
1. Pages `get-devices-by-platform` by id (`:after-id`), page-size 500
2. Loops until fewer than 500 devices returned (end of table)
3. Same delivery + analytics recording per page

## HTTP Routes

Built by the `:wagoe.push/route-contribution` Integrant key and contributed as `:api`, so the platform mounts them under `/api/v1`. `:wagoe.push/routes` still builds the old `/api/push` vector for apps that mounted it by hand; it is deprecated, and where it is mounted the platform drops the unversioned redirects it would collide with. Every route but the callback requires a signed-in user; the platform refuses anyone else, and the handlers read `[:user :id]`. The callback is `:public true`: its HMAC is the credential (BOU-568). The device routes say `:authorization :self` and the stats `:permission :push/read`, so `:wagoe/authorization :enforce` does not refuse them.

| Method | Path | Handler |
|--------|------|---------|
| `POST` | `/api/v1/push/devices` | Register device token |
| `GET` | `/api/v1/push/devices` | List user's active devices |
| `GET` | `/api/v1/push/devices/:token` | One of the user's devices, by token (the `Location` of a registration); `?app-id=` picks one when the token is under several, else 409 |
| `DELETE` | `/api/v1/push/devices/:token` | Unregister device token |
| `DELETE` | `/api/v1/push/devices?token=` | Unregister by query, for a Web Push endpoint |
| `POST` | `/api/v1/push/callback` | Delivery/open analytics callback (HMAC-secured) |
| `GET` | `/api/v1/push/stats/:notification-id` | Aggregate stats with delivery/open rates |

## HMAC Callback Flow

Every push's data carries `notification-id`, `provider-message-id` and `callback-token`; the app posts them back to `/api/v1/push/callback` with `device-token`, `platform` and `event-type` on delivery or open. Without `:callback-secret` pushes carry none of the three, every callback gets 403, and the service warns at boot unless all providers are mocks.

The `provider-message-id` a device gets is an id minted per device at send time (the provider's arrives only after the send). The token is `v2.<expires>.<hmac>`, an HMAC over that id, the notification, the device token and the platform, valid for `:callback-token-ttl-seconds` in `:wagoe/push` (default `core.callback/token-ttl-seconds`, 7 days). So it counts for one push to one device, once per event type (BOU-849). With a secret each device gets its own payload, sent through `IPerDeviceSend` where the provider implements it.

A token in the 1.0 form (`generate-callback-token`) still verifies, for any notification and device and without expiry. Set `:refuse-legacy-callback-tokens? true` in `:wagoe/push` to refuse it once the app versions that received such tokens are gone.

The sent row stores the minted id in `callback_id` beside the provider's `provider_message_id`; the callback rows store it in `callback_id`, so the two join.

```clojure
(service/with-callback notification notification-id callback-secret {:token "..." :platform :fcm})
(service/with-callback notification notification-id callback-secret device ttl-seconds)
(service/callback-verdict callback-secret callback-body now-epoch-seconds)
(service/callback-verdict callback-secret callback-body now-epoch-seconds {:refuse-legacy? true})
;; → :bound, :legacy (a deprecated generate-callback-token token), or nil
```

Callback payload schema:

```clojure
{:device-token        str
 :provider-message-id str
 :event-type          #{:delivered :opened}
 :callback-token      str     ; v2.<expires>.<hmac>
 :notification-id     kw
 :platform            #{:fcm :apns :web}
 :timestamp           inst?}  ; optional, defaults to now
```

## Error Classification

| Category | Action |
|----------|--------|
| `:retryable` | Re-enqueue with backoff |
| `:token-invalid` | Deactivate token, don't retry |
| `:rate-limited` | Re-enqueue with longer backoff |
| `:permanent` | Log, don't retry |

FCM error codes mapped: `UNREGISTERED`/`INVALID_ARGUMENT` → `:token-invalid`, `QUOTA_EXCEEDED` → `:rate-limited`, `UNAVAILABLE`/`INTERNAL` → `:retryable`, `PERMISSION_DENIED`/`SENDER_ID_MISMATCH` → `:permanent`.

APNs: `BadDeviceToken`/`Unregistered` → `:token-invalid`, `TooManyRequests` → `:rate-limited`, `ServiceUnavailable` → `:retryable`, `BadCertificate`/`Forbidden` → `:permanent`.

Web Push, by HTTP status: `404`/`410` → `:token-invalid`, `429` → `:rate-limited`, `400`/`401`/`403`/`413` → `:permanent`.

All three adapters also set `:token-invalid? true` on the result map for `:token-invalid` errors. Job handler reads this flag directly to call `mark-device-invalid!` (else `mark-token-invalid!`) without re-classifying.

## DB Tables

Three migrations under `libs/push/resources/wagoe/push/migrations/` create the tables; three later ones give timestamps a zone, index `(platform, id)` for broadcast paging (BOU-683) and put `token` in a binary collation on MySQL:

**`push_device_tokens`** (migration `20260524000000`)
- `(token, app_id)` UNIQUE constraint drives upsert behaviour
- Indexed on `(user_id, active)` and `(platform, active)`, later `(platform, id)`

**`push_send_log`** (migration `20260524000001`)
- Snapshot of each outbound attempt: title, body, priority, status, sent_at
- Not written by current persistence shell (analytics events used instead); table is effectively dead weight — scheduled for removal or repurposing

**`push_analytics_events`** (migration `20260524000002`)
- Event-sourced: `:sent` written at delivery time; `:delivered`/`:opened` from callbacks
- Indexed on `(notification_id, event_type)` for stats queries and `(timestamp)` for cleanup
- `callback_id` (migration `20261026140017`), unique with `event_type`: joins a sent row to its callbacks

`push_device_tokens.web_push_key` and `web_push_auth` (migration `20261128100001`) hold a web device's subscription keys.

## Integrant Wiring

```clojure
;; Providers
:wagoe.push/fcm-provider  {:provider :fcm   ; or :mock
                               :project-id "my-project"
                               :credentials-path "/path/to/service-account.json"}

:wagoe.push/web-push-provider {:provider :web   ; or :mock
                               :subject "mailto:ops@example.com"
                               :public-key  "B..."   ; base64url, 65-byte point
                               :private-key "..."    ; base64url, 32 bytes
                               ;; Optional: replaces the default push service hosts.
                               :endpoint-hosts ["fcm.googleapis.com"]}

:wagoe.push/apns-provider {:provider :apns  ; or :mock
                               :team-id  "TEAM123"
                               :key-id   "KEY456"
                               :key-path "/path/to/key.p8"
                               :bundle-id "com.example.app"
                               :sandbox? false}

;; Stores
:wagoe.push/device-store    {:db-ctx #ig/ref :wagoe/db-context}
:wagoe.push/analytics-store {:db-ctx #ig/ref :wagoe/db-context}

;; Service
:wagoe.push/service {:device-store    #ig/ref :wagoe.push/device-store
                        :analytics-store #ig/ref :wagoe.push/analytics-store
                        :fcm-provider    #ig/ref :wagoe.push/fcm-provider
                        :apns-provider   #ig/ref :wagoe.push/apns-provider
                        :web-push-provider #ig/ref :wagoe.push/web-push-provider
                        ;; Wired for you when :wagoe/jobs is enabled; omit it
                        ;; and schedule-push! has nowhere to enqueue (BOU-418).
                        :job-queue       #ig/ref :wagoe/job-queue
                        :callback-secret #env WAG_PUSH_CALLBACK_SECRET
                        ;; Optional: token lifetime, default 7 days.
                        :callback-token-ttl-seconds 604800
                        ;; Which providers are mocks; without a secret the
                        ;; service warns at boot unless all are :mock.
                        :providers {:fcm :fcm :apns :apns :web :web}}

;; Job handlers — contributed to :wagoe/job-registry automatically when
;; :wagoe/jobs is enabled; nothing to register by hand (BOU-418)
:wagoe.push/job-handlers {:push-service #ig/ref :wagoe.push/service}

;; Routes — contributed by the module under :wagoe/push; wired by hand,
;; add #ig/ref :wagoe.push/route-contribution to :wagoe/http-handler :module-routes
:wagoe.push/route-contribution {:device-store    #ig/ref :wagoe.push/device-store
                                :analytics-store #ig/ref :wagoe.push/analytics-store
                                :callback-secret #env WAG_PUSH_CALLBACK_SECRET
                                ;; Optional: refuse 1.0-form callback tokens.
                                :refuse-legacy-callback-tokens? false}
```

Require `wagoe.push.shell.module-wiring` at system start to load the `defmethod` definitions.

`wagoe add push` writes `:wagoe/push` into your config and the generated
`config.clj` assembles the components above from it. `:wagoe/push` is a settings
block, not an Integrant key.

## Gotchas

1. **FCM tokens rotate** — always handle `UNREGISTERED` by marking token invalid; adapters set `:token-invalid? true` automatically
2. **APNs sandbox vs production** — different hosts (`api.sandbox.push.apple.com` vs `api.push.apple.com`), set `:sandbox?` correctly per environment
3. **Callback HMAC** — mobile apps send back the `provider-message-id` and `callback-token` from the push data; the handler returns 403 when the token does not name that notification, device and platform, has expired, or there is no `:callback-secret`
4. **Template variables** — `{{var}}` syntax; missing vars left as-is (not stripped)
5. **Locale fallback** — requested → `:en` → first available
6. **`push_send_log` is legacy** — migration creates the table but current persistence shell writes to `push_analytics_events` only
7. **Upsert strategy** — persistence uses INSERT, catches the `{:type :conflict :constraint :unique}` the execution layer throws, then UPDATEs (no dialect-specific `ON CONFLICT`)
8. **FCM "multicast" is concurrent single sends** — `fcm-send-multicast!` sends one per-token request via `sendAsync`, not FCM batch API
9. **APNs JWT is cached for 45 minutes** — `make-apns-provider` adds a `:jwt-cache` atom; `provider-jwt` takes the clock as an argument, so tests fix it (BOU-1131)
10. **VAPID keys are checked at boot** — `:web-push-credentials` is all-or-nothing like the other providers; boot refuses a private key under 32 characters, a pair that does not match, a subject that is not `mailto:`/`https://`, and outside dev the example pairs (`module-wiring/example-vapid-private-keys`: the docs' and RFC 8291's)
11. **Registry lives in the shell** — the definition registry (`defpush`, `register-push!`, `get-push`, `list-pushes`, `clear-registry!`) is in `wagoe.push.shell.registry`; `wagoe.push.core.notification` is pure (rendering only). Call `registry/clear-registry!` in test setup when testing notification lookup.

## REPL Smoke Checks

```clojure
;; Verify registry (shell)
(require '[wagoe.push.shell.registry :as registry])
(registry/list-pushes)

;; Render a notification (core is pure)
(require '[wagoe.push.core.notification :as notif])
(notif/build-notification (registry/get-push :order-shipped)
                          {:order-id "ORD-123"} :en)

;; Inspect FCM payload shape
(require '[wagoe.push.core.delivery :as delivery])
(delivery/build-fcm-payload {:title "Hi" :body "Test" :priority :high
                             :ttl 3600 :data {:order-id "1"}} "some-fcm-token")

;; Verify a callback token round-trip
(require '[wagoe.push.shell.service :as svc])
(let [fields {:callback-id "cb-1" :notification-id :orders/shipped :device-token "t"
              :platform :fcm :expires-at (+ (quot (System/currentTimeMillis) 1000) 60)}]
  (svc/callback-verdict "dev-secret"
                        (assoc fields :provider-message-id "cb-1"
                               :callback-token (svc/callback-token "dev-secret" fields))
                        (quot (System/currentTimeMillis) 1000)))
;; => :bound
```

## Testing

```bash
clojure -M:test :push                              # All
clojure -M:test :push --focus-meta :unit            # Unit
clojure -M:test :push --focus-meta :contract        # Contract (engine from WAGOE_TEST_DB, H2 by default)
clojure -M:test :push --focus-meta :integration     # Integration
```
