(ns wagoe.push.shell.module-wiring
  (:require [clojure.string :as str]
            [wagoe.config :as wagoe-config]
            [wagoe.core.utils.secret-keys :as secret-keys]
            [wagoe.push.shell.service :as service]
            [wagoe.push.shell.persistence :as persistence]
            [wagoe.push.shell.adapters.mock :as mock]
            [wagoe.push.shell.adapters.fcm :as fcm]
            [wagoe.push.shell.adapters.apns :as apns]
            [wagoe.push.shell.adapters.web-push :as web-push]
            [wagoe.push.shell.web-push-crypto :as crypto]
            [wagoe.push.shell.handlers :as handlers]
            [wagoe.push.shell.jobs :as jobs]
            [clojure.tools.logging :as log]
            [integrant.core :as ig]
            [malli.core :as m]
            [malli.error :as me]
            [wagoe.push.schema :as schema]))

(defmethod ig/init-key :wagoe.push/fcm-provider
  [_ {:keys [provider project-id credentials-path]}]
  (case (or provider :mock)
    :mock (do (log/info "Push: using mock FCM provider")
              (mock/->MockFCMProvider))
    :fcm  (do (log/info "Push: initializing FCM provider" {:project-id project-id})
              (fcm/make-fcm-provider project-id credentials-path))))

(defmethod ig/init-key :wagoe.push/apns-provider
  [_ {:keys [provider team-id key-id key-path bundle-id sandbox?]}]
  (case (or provider :mock)
    :mock (do (log/info "Push: using mock APNs provider")
              (mock/->MockAPNsProvider))
    :apns (do (log/info "Push: initializing APNs provider" {:team-id team-id :sandbox? sandbox?})
              (apns/make-apns-provider team-id key-id key-path bundle-id sandbox?))))

(def example-vapid-private-keys
  "Published private keys: the pair the push docs show and RFC 8291's test
   vector. Fine for a dev box, refused elsewhere."
  #{"LQFvhJDA9218vF-7vzx7E5ZJ-s4GVnEzrcs2UIbwFaM"
    "yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"})

(defn- vapid-problem
  "Why the VAPID settings cannot sign, or nil."
  [{:keys [public-key private-key subject]} dev-like?]
  (let [what "The push :web-push-credentials :private-key"]
    (or (secret-keys/weak-secret what private-key dev-like?)
        (when (and (not dev-like?) (contains? example-vapid-private-keys private-key))
          (str what " is the example from the docs. Generate a pair: "
               "(wagoe.push.shell.web-push-crypto/generate-vapid-keys)"))
        (when-not (re-find #"^(mailto:|https://)" (str subject))
          "The push :web-push-credentials :subject must be a mailto: or https:// contact.")
        (try (when-not (crypto/key-pair-matches? (crypto/raw->private-key (crypto/b64url-decode private-key))
                                                 (crypto/raw->public-key (crypto/b64url-decode public-key)))
               "The push :web-push-credentials :public-key is not the private key's.")
             (catch Exception e
               (str "The push :web-push-credentials keys do not decode as base64url P-256 keys: " (.getMessage e)))))))

(defmethod ig/init-key :wagoe.push/web-push-provider
  [_ {:keys [provider subject endpoint-hosts] :as config}]
  (case (or provider :mock)
    :mock (do (log/info "Push: using mock Web Push provider")
              (mock/->MockWebPushProvider))
    :web  (do (when-let [problem (vapid-problem config (wagoe-config/dev-like?))]
                (throw (ex-info problem {:type :configuration-error :module :wagoe/push})))
              (log/info "Push: initializing Web Push provider" {:subject subject})
              (web-push/make-web-push-provider (assoc config :hosts endpoint-hosts)))))

(defn- db-ctx
  "`:db-ctx`, the name geo and search use for `:wagoe/db-context`. `:db` is read
   until 2.0."
  [k {:keys [db-ctx db]}]
  (or db-ctx
      (do (when db
            (log/warn (str "DEPRECATED " k " :db goes in 2.0; name it :db-ctx")))
          db)))

(defmethod ig/init-key :wagoe.push/device-store
  [k config]
  (log/info "Push: initializing device token store")
  (persistence/->DeviceTokenStore (db-ctx k config)))

(defmethod ig/init-key :wagoe.push/analytics-store
  [k config]
  (log/info "Push: initializing analytics store")
  (persistence/->PushAnalyticsStore (db-ctx k config)))

(def ^:private settings-explainer (m/explainer schema/PushSettings))

(defn- check-settings!
  "Fails at boot, naming the bad keys, rather than in the first push job."
  [settings]
  (when-let [errors (some-> (settings-explainer (or settings {})) me/humanize)]
    (throw (ex-info (str "Invalid :wagoe/push settings: " (pr-str errors))
                    {:type :configuration-error :errors errors}))))

(defn- check-callback-secret!
  "Refuse a set `:callback-secret` that is short or, unless `dev-like?`, an
   example: it signs callback tokens, so a guessable one forges them (BOU-1049)."
  [secret dev-like?]
  ;; As the service reads it: only an empty one is unset, so whitespace is a key
  (when-let [problem (and (seq secret) (secret-keys/weak-secret "The push :callback-secret" secret dev-like?))]
    (throw (ex-info problem {:type :configuration-error :module :wagoe/push}))))

(defmethod ig/init-key :wagoe.push/service
  [_ {:keys [device-store analytics-store fcm-provider apns-provider web-push-provider
             job-queue queue-name callback-secret callback-token-ttl-seconds providers]
      :as config}]
  ;; Again here: a hand-wired service never passes through `ig-config`.
  (check-settings! config)
  (check-callback-secret! callback-secret (wagoe-config/dev-like?))
  (log/info "Push: initializing push service" {:queue (or queue-name :default)})
  ;; With mock providers nothing reaches a device, so nothing calls back.
  (when (and (empty? callback-secret)
             (not (and (seq providers) (every? #{:mock} (vals providers)))))
    (log/warn "Push: no :callback-secret in :wagoe/push. Pushes carry no callback token,"
              "and every POST to /push/callback is refused with 403."))
  (service/map->PushService {:device-store               device-store
                             :analytics-store            analytics-store
                             :fcm-provider               fcm-provider
                             :apns-provider              apns-provider
                             :web-push-provider          web-push-provider
                             :job-queue                  job-queue
                             :queue-name                 (or queue-name :default)
                             :callback-secret            callback-secret
                             :callback-token-ttl-seconds callback-token-ttl-seconds}))

(defmethod ig/init-key :wagoe.push/job-handlers
  [_ {:keys [push-service _job-registry]}]
  ;; The service carries every key the handlers read.
  (log/info "Push: registering job handlers")
  {:push/send      (partial jobs/handle-send-push push-service)
   :push/broadcast (partial jobs/handle-broadcast push-service)})

;; Deprecated: the `/api/push` vector apps mounted by hand before the module
;; contributed `:wagoe.push/route-contribution`. Still built, so they boot.
(defmethod ig/init-key :wagoe.push/routes
  [_ deps]
  (handlers/push-routes deps))

(defmethod ig/init-key :wagoe.push/route-contribution
  [_ deps]
  {:api    (handlers/api-routes deps)
   :web    []
   :static []})

;; =============================================================================
;; Module graph
;; =============================================================================

(defn- provider-settings
  "Settings for a push provider: the real one when every required field is
   present, the mock when none is, and a refusal in between.

   `required` is that adapter's whole field set, so adding one to an adapter
   cannot leave its neighbour's check behind."
  [provider label credentials required]
  (let [present (filter #(some? (get credentials %)) required)
        missing (remove #(some? (get credentials %)) required)]
    (cond
      (empty? present) {:provider :mock}

      (seq missing)
      (throw (ex-info (str label " push is partly configured: "
                           (str/join ", " (map name missing))
                           " missing. Set them, or remove the credentials block to use "
                           "the mock provider — a mock accepts every push and delivers none.")
                      {:type :configuration-error :provider provider :missing (vec missing)}))

      :else (merge {:provider provider} credentials))))

(defn ig-config
  "This module's Integrant entries, for `wagoe.platform.shell.system.config`.

   `:wagoe/push` is a settings block, not a component: it configures the
   `:wagoe.push/*` components assembled here. Both providers fall back to
   `:mock` when no credentials are configured, so an app can enable push before
   it has an FCM account.

   The job handlers and the queue ref appear only when the jobs module is
   enabled. Without them `schedule-push!` enqueued into a nil queue and the
   handlers had no registry to land in, so a scheduled push disappeared without
   an error (BOU-418)."
  [settings {:keys [enabled]}]
  (check-settings! settings)
  (let [jobs?      (contains? (or enabled #{}) :wagoe/jobs)
        fcm        (provider-settings :fcm "FCM" (:fcm-credentials settings)
                                      [:project-id :credentials-path])
        apns       (provider-settings :apns "APNs" (:apns-credentials settings)
                                      [:team-id :key-id :key-path :bundle-id])
        web        (provider-settings :web "Web Push" (dissoc (:web-push-credentials settings) :endpoint-hosts)
                                      [:subject :public-key :private-key])
        route-deps {:device-store                   (ig/ref :wagoe.push/device-store)
                    :analytics-store                (ig/ref :wagoe.push/analytics-store)
                    :callback-secret                (:callback-secret settings)
                    :refuse-legacy-callback-tokens? (:refuse-legacy-callback-tokens? settings)}]
    (cond-> {:components
             ;; Credentials are all-or-nothing. A map of unset `#env` values
             ;; is a present map, so "are credentials configured" cannot mean
             ;; "is the key there" — that chose the real provider and threw
             ;; reading a file at path nil (BOU-346 for FCM, BOU-427 for APNs:
             ;; the same defect three lines apart, because the first fix swept
             ;; one adapter and not its neighbour).
             ;;
             ;; Half-configured is the case worth refusing. Falling back to the
             ;; mock would boot a process that accepts every push and delivers
             ;; none — the failure an operator is least likely to notice,
             ;; because nothing errors and nothing arrives (BOU-427 review).
             {:wagoe.push/fcm-provider    fcm
              :wagoe.push/apns-provider   apns
              :wagoe.push/web-push-provider (cond-> web
                                              (get-in settings [:web-push-credentials :endpoint-hosts])
                                              (assoc :endpoint-hosts (get-in settings [:web-push-credentials :endpoint-hosts])))
              :wagoe.push/device-store    {:db-ctx (ig/ref :wagoe/db-context)}
              :wagoe.push/analytics-store {:db-ctx (ig/ref :wagoe/db-context)}
              :wagoe.push/service         (cond-> {:device-store    (ig/ref :wagoe.push/device-store)
                                                   :analytics-store (ig/ref :wagoe.push/analytics-store)
                                                   :fcm-provider    (ig/ref :wagoe.push/fcm-provider)
                                                   :apns-provider   (ig/ref :wagoe.push/apns-provider)
                                                   :web-push-provider (ig/ref :wagoe.push/web-push-provider)
                                                   :callback-secret (:callback-secret settings)
                                                   :callback-token-ttl-seconds (:callback-token-ttl-seconds settings)
                                                   :providers       {:fcm  (:provider fcm)
                                                                     :apns (:provider apns)
                                                                     :web  (:provider web)}}
                                            jobs?
                                            (assoc :job-queue  (ig/ref :wagoe/job-queue)
                                                   ;; :default, because that is
                                                   ;; the queue the default worker
                                                   ;; polls. Push used to enqueue
                                                   ;; on :push, which no worker
                                                   ;; read (BOU-418 review); set
                                                   ;; :queue here and list it in
                                                   ;; jobs' :workers :queues to
                                                   ;; get that isolation back.
                                                   :queue-name (:queue settings :default)))
              :wagoe.push/routes          route-deps
              :wagoe.push/route-contribution route-deps}
             :routes [(ig/ref :wagoe.push/route-contribution)]}

      jobs?
      (-> (assoc-in [:components :wagoe.push/job-handlers]
                    {:push-service (ig/ref :wagoe.push/service)})
          (assoc :job-handlers [(ig/ref :wagoe.push/job-handlers)])))))
