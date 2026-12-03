(ns wagoe.observability.errors.shell.adapters.sentry
  "Sentry error reporting adapter implementation.
   
   This adapter integrates with Sentry (https://sentry.io) for production error tracking
   and monitoring. It implements all error reporting protocols to provide comprehensive
   exception tracking, context management, and alerting capabilities.
   
   Features:
   - Exception capture with stack traces
   - Message-level reporting (debug, info, warning, error, fatal)
   - Context management (user, tags, extra data, breadcrumbs)
   - Environment and release tracking
   - Sampling and filtering: :sample-rate, :filtering, rules via IErrorFilter
   - Runtime environment, release, sample rate and on/off via IErrorReportingConfig
   
   Configuration:
   The adapter requires a Sentry DSN (Data Source Name) and optionally accepts:
   - Environment name (dev, staging, prod)
   - Release identifier
   - Sample rate (0.0 to 1.0)
   - Debug mode flag
   - Server name
   
   Example:
   (def sentry-reporter
     (create-sentry-error-reporter
       {:dsn \"https://your-dsn@sentry.io/project-id\"
        :environment \"production\"
        :release \"1.0.0\"
        :sample-rate 1.0
        :debug false}))"
  (:require
   [wagoe.observability.errors.core :as core]
   [wagoe.observability.errors.ports :as ports]
   [wagoe.observability.core.sql-redaction :as redaction]
   [wagoe.core.utils.pii-redaction :as pii]
   [clojure.tools.logging :as log]
   [sentry-clj.core :as sentry])
  (:import
   (io.sentry Breadcrumb SentryEvent)
   (java.time Instant)
   (java.util HashMap UUID)))

(defn- current-timestamp
  "Get current timestamp as Instant.

   Private and local: `logging` shares one of these across its two adapters,
   but errors is a different module and reaching across would be a boundary
   crossing check:ports refuses (BOU-302)."
  []
  (Instant/now))

;; =============================================================================
;; State Management
;; =============================================================================

(def ^:private default-store
  "Context of a standalone reporter and context, which share it as before."
  (ThreadLocal.))

(defn- store
  "Per thread. A component's reporter and context get their own, so two
   components with different caps do not trim each other's breadcrumbs (BOU-843).
   Requests, jobs, event and realtime handlers each run inside
   `with-clean-context`, so there it is per run (BOU-848)."
  ^ThreadLocal [config]
  (or (::store config) default-store))

(defn- get-thread-context
  [^ThreadLocal store]
  (.get store))

(defn- set-thread-context!
  [^ThreadLocal store context]
  (.set store context))

(defn- merge-thread-context!
  "Merge additional context into the current thread's context."
  [store additional-context]
  (let [merged (merge (get-thread-context store) additional-context)]
    (set-thread-context! store merged)
    merged))

;; =============================================================================
;; Context Management Utilities
;; =============================================================================

(defn- normalize-level
  "Convert keyword level to Sentry level string."
  [level]
  (case level
    :debug "debug"
    :info "info"
    :warning "warning"
    :warn "warning"
    :error "error"
    :fatal "fatal"
    :critical "fatal"
    "info")) ; default

(defn- generate-event-id
  "Generate a unique event ID for Sentry."
  []
  (str (UUID/randomUUID)))

(defn- prepare-context
  "Prepare context map for Sentry, merging thread-local and provided context."
  [store provided-context]
  (merge (get-thread-context store) provided-context))

(defn- extract-sentry-context
  "Extract Sentry-specific context from merged context map."
  [context]
  (let [{:keys [correlation-id request-id tenant-id user-id span-id trace-id
                tags extra breadcrumbs]} context]
    (cond-> {}
      correlation-id (assoc-in [:tags :correlation-id] correlation-id)
      request-id (assoc-in [:tags :request-id] request-id)
      tenant-id (assoc-in [:tags :tenant-id] tenant-id)
      ;; A string: sentry-clj calls User.setId(String) on it (BOU-1143).
      user-id (assoc-in [:user :id] (str user-id))
      span-id (assoc-in [:tags :span-id] span-id)
      trace-id (assoc-in [:tags :trace-id] trace-id)
      tags (update :tags merge tags)
      extra (assoc :extra extra)
      breadcrumbs (assoc :breadcrumbs breadcrumbs))))

;; =============================================================================
;; Sentry Error Reporter Implementation
;; =============================================================================

(defn- reporting-enabled?*
  "Only an explicit `:enabled false` turns reporting off."
  [settings-map]
  (not (false? (:enabled settings-map))))

(defn- report?
  "Ask the filter. A filter rule that throws must not cost the report."
  [error-filter {:keys [type exception message level]} context]
  (try
    (if (= :exception type)
      (ports/should-report? error-filter exception context)
      (ports/should-report-message? error-filter message level context))
    (catch Exception e
      (log/warn e "Error filter threw; reporting the event anyway")
      true)))

(defn- as-date
  "`t` as the java.util.Date sentry-clj's Breadcrumb takes, and casts to
   (BOU-1143): an Instant converted, anything else as it is."
  [t]
  (if (instance? Instant t) (java.util.Date/from ^Instant t) t))

(defn- dated-breadcrumbs
  "`event` with its breadcrumbs' timestamps as sentry-clj takes them."
  [event]
  (cond-> event
    (seq (:breadcrumbs event)) (update :breadcrumbs (partial mapv #(update % :timestamp as-date)))))

(defn- capture!
  "Filter, redact and send one event; the event id, or nil when filtered out,
   disabled or failed. `settings` is the atom IErrorReportingConfig changes,
   so environment, release, sample rate and enabled apply at runtime."
  [settings error-filter {:keys [type exception message level context tags extra breadcrumbs]
                          :as event}]
  (try
    (when-not (#{:exception :message} type)
      (throw (ex-info "Unknown event type" {:type :validation-error :event-type type})))
    (when (reporting-enabled?* @settings)
      (let [merged (prepare-context (store @settings) context)]
        (when (report? error-filter event merged)
          (let [{:keys [environment release] :as config} @settings
                ;; A UUID: sentry-clj makes its SentryId of one, and casts (BOU-1142).
                event-id (UUID/randomUUID)]
            (sentry/send-event
             (merge (-> (extract-sentry-context merged)
                        (cond-> tags        (update :tags merge tags)
                                extra       (assoc :extra extra)
                                breadcrumbs (assoc :breadcrumbs breadcrumbs))
                        (pii/apply-redaction config)
                        dated-breadcrumbs)
                    (if (= :exception type)
                      {:throwable (redaction/redacted-exception exception)}
                      {:message message :level (normalize-level level)})
                    (cond-> {:event-id event-id :timestamp (current-timestamp)}
                      environment (assoc :environment (name environment))
                      release     (assoc :release release))))
            (log/debug "Captured event to Sentry" {:event-id event-id :type type})
            (str event-id)))))
    (catch Exception e
      (log/error e "Failed to capture event to Sentry")
      nil)))

(defrecord SentryErrorReporter [settings error-filter]
  ports/IErrorReporter
  (capture-exception [this exception]
    (ports/capture-exception this exception nil nil))

  (capture-exception [this exception context]
    (ports/capture-exception this exception context nil))

  (capture-exception [_ exception context tags]
    (capture! settings error-filter
              {:type :exception :exception exception :context context :tags tags}))

  (capture-message [this message level]
    (ports/capture-message this message level nil nil))

  (capture-message [this message level context]
    (ports/capture-message this message level context nil))

  (capture-message [_ message level context tags]
    (capture! settings error-filter
              {:type :message :message message :level level :context context :tags tags}))

  (capture-event [_ event-map]
    (capture! settings error-filter event-map)))

;; =============================================================================
;; Sentry Error Context Implementation
;; =============================================================================

(defrecord SentryErrorContext [config]
  ports/IErrorContext
  (with-context [_this context-map f]
    (let [s (store config)
          original-context (get-thread-context s)]
      (try
        (set-thread-context! s (merge original-context context-map))
        (f)
        (finally
          (set-thread-context! s original-context)))))

  (add-breadcrumb! [_this breadcrumb]
    (let [{:keys [message category level timestamp data]} breadcrumb
          sentry-breadcrumb {:message message
                             :category (or category "default")
                             :level (normalize-level (or level :info))
                             :timestamp (or timestamp (current-timestamp))
                             :data (or data {})}
          ;; The newest :max-breadcrumbs, as the Sentry SDK keeps.
          max-n (or (:max-breadcrumbs config) 100)
          s (store config)
          crumbs (conj (get (get-thread-context s) :breadcrumbs []) sentry-breadcrumb)]
      ;; A fresh vector, not subvec: conj on a subvec grows its backing vector.
      (merge-thread-context! s {:breadcrumbs (if (> (count crumbs) max-n)
                                               (vec (take-last max-n crumbs))
                                               crumbs)})
      nil))

  (clear-breadcrumbs! [_this]
    (merge-thread-context! (store config) {:breadcrumbs []})
    nil)

  (set-user! [_this user-info]
    (let [{:keys [id username email ip-address additional]} user-info
          sentry-user (cond-> {}
                        id (assoc :id id)
                        username (assoc :username username)
                        email (assoc :email email)
                        ip-address (assoc :ip_address ip-address)
                        additional (merge additional))]
      (merge-thread-context! (store config) {:user sentry-user :user-id id})
      nil))

  (set-tags! [_this tags]
    (merge-thread-context! (store config) {:tags tags})
    nil)

  (set-extra! [_this extra]
    (merge-thread-context! (store config) {:extra extra})
    nil)

  (current-context [_this]
    (get-thread-context (store config)))

  ports/IErrorContextReset
  (reset-context! [_this]
    (.remove (store config))
    nil)

  ports/IErrorContextScope
  (with-clean-context [_this f]
    (let [s     (store config)
          saved (get-thread-context s)]
      (.remove s)
      (try
        (f)
        (finally
          (if (some? saved) (set-thread-context! s saved) (.remove s)))))))

;; =============================================================================
;; Sentry Error Filter Implementation
;; =============================================================================

(defn- global-rate [settings]
  (double (or (:sample-rate @settings) 1.0)))

(defn- sampled? [rate]
  (< (rand) (double rate)))

(defn- report-at? [rule-rate default-rate]
  (sampled? (or rule-rate default-rate)))

(def ^:private rule-types #{:exception :message :context})
(def ^:private rule-actions #{:ignore :sample :report})

(defn- valid-rate? [r]
  (and (number? r) (<= 0.0 r 1.0)))

(defn- validate-rule! [{:keys [type action pattern sample-rate] :as rule}]
  (when-not (and (rule-types type) (rule-actions action) (some? pattern)
                 ;; A :context rule with anything but a function never matches.
                 (or (not= :context type) (fn? pattern))
                 (or (nil? sample-rate) (valid-rate? sample-rate)))
    (throw (ex-info "Invalid error filter rule"
                    {:type :validation-error
                     :rule (dissoc rule :pattern)
                     :message "Needs :type (:exception :message :context), :action (:ignore :sample :report), a :pattern (a function for :context), and a :sample-rate in [0, 1]"}))))

(defn- min-severity
  "The :filtering minimum, unless filtering is switched off."
  [settings]
  (let [{:keys [enabled min-severity]} (:filtering @settings)]
    (when-not (false? enabled) min-severity)))

(defn- put-rule
  "Replace the rule with `id` where it stands, so its precedence is kept, or
   append it."
  [rules {:keys [id] :as rule}]
  (if (some #(= id (:id %)) rules)
    (mapv #(if (= id (:id %)) rule %) rules)
    (conj rules rule)))

(defrecord SentryErrorFilter [settings rules]
  ports/IErrorFilter
  (should-report? [_this exception context]
    (report-at? (core/filter-decision @rules {:kind :exception :exception exception :context context})
                (global-rate settings)))

  (should-report-message? [_this message level context]
    (let [rate (core/filter-decision @rules {:kind :message :message message :level level :context context})]
      (if (and (nil? rate)
               (core/below-min-severity? level (min-severity settings)))
        false
        (report-at? rate (global-rate settings)))))

  (sample-rate [_this exception-type]
    (core/type-sample-rate @rules exception-type (global-rate settings)))

  (add-filter-rule! [_this rule]
    (validate-rule! rule)
    (let [id (or (:id rule) (generate-event-id))]
      (swap! rules put-rule (assoc rule :id id))
      id))

  (remove-filter-rule! [_this rule-id]
    (let [[before after] (swap-vals! rules (fn [rs] (filterv #(not= rule-id (:id %)) rs)))]
      (not= (count before) (count after)))))

;; =============================================================================
;; Sentry Error Reporting Configuration Implementation
;; =============================================================================

(defrecord SentryErrorReportingConfig [config-atom]
  ports/IErrorReportingConfig
  (set-environment! [_this environment]
    (let [old-env (:environment @config-atom)]
      (swap! config-atom assoc :environment environment)
      old-env))

  (get-environment [_this]
    (:environment @config-atom))

  (set-release! [_this release]
    (let [old-release (:release @config-atom)]
      (swap! config-atom assoc :release release)
      old-release))

  (get-release [_this]
    (:release @config-atom))

  (set-sample-rate! [_this sample-rate]
    ;; An invalid rate would make every filter call throw, and a filter that
    ;; throws reports the event: sampling would silently stop.
    (when-not (valid-rate? sample-rate)
      (throw (ex-info "Sample rate must be a number in [0, 1]"
                      {:type :validation-error :sample-rate sample-rate})))
    (let [old-rate (:sample-rate @config-atom)]
      (swap! config-atom assoc :sample-rate sample-rate)
      old-rate))

  (get-sample-rate [_this]
    (:sample-rate @config-atom))

  (enable-reporting! [_this]
    (let [[before _] (swap-vals! config-atom assoc :enabled true)]
      (reporting-enabled?* before)))

  (disable-reporting! [_this]
    (let [[before _] (swap-vals! config-atom assoc :enabled false)]
      (reporting-enabled?* before)))

  (reporting-enabled? [_this]
    (reporting-enabled?* @config-atom)))
;; Factory Functions
;; =============================================================================

(defn- redact-event
  "`event` with its extras and breadcrumb data PII-redacted. sentry-clj copies
   each `ex-data` in the cause chain into the extras after `capture!` redacted
   its own, and breadcrumbs it passes as they are (BOU-1094)."
  ^SentryEvent [^SentryEvent event state]
  (when-let [extras (.getExtras event)]
    (.setExtras event (HashMap. ^java.util.Map (pii/redact-pii extras state))))
  (doseq [^Breadcrumb crumb (.getBreadcrumbs event)
          :let [data (.getData crumb)]
          :when (seq data)]
    ;; Every key comes back, so putAll replaces each value.
    (.putAll data ^java.util.Map (pii/redact-pii data state)))
  event)

(defn- init-sentry!
  [{:keys [dsn environment release debug server-name traces-sample-rate] :as config}]
  (when-not dsn
    (throw (ex-info "Sentry DSN is required" {:type :configuration-error :config config})))
  ;; :sample-rate is applied per event by the filter, so it can change at runtime.
  ;; No uncaught handler: what it sends skips `redacted-exception` (BOU-1094).
  (sentry/init! dsn (cond-> {:enable-uncaught-exception-handler false
                             :before-send-fn (let [state (pii/build-redact-state config)]
                                               (fn [event _hint] (redact-event event state)))}
                      environment        (assoc :environment (name environment))
                      release            (assoc :release release)
                      traces-sample-rate (assoc :traces-sample-rate traces-sample-rate)
                      debug              (assoc :debug debug)
                      server-name        (assoc :server-name server-name)))
  (log/info "Initialized Sentry error reporter" {:dsn (subs dsn 0 (min 20 (count dsn)))
                                                 :environment environment
                                                 :release release}))

(defn- new-filter [settings]
  (->SentryErrorFilter settings (atom (core/filtering->rules (:filtering @settings)))))

(defn- shared-parts
  "Reporter, filter and config over one settings atom, so a runtime change
   through IErrorReportingConfig or IErrorFilter reaches the reporter."
  [config]
  (init-sentry! config)
  (let [config       (update config ::store #(or % (ThreadLocal.)))
        settings     (atom config)
        error-filter (new-filter settings)]
    {:error-reporter (->SentryErrorReporter settings error-filter)
     :error-context  (->SentryErrorContext config)
     :error-filter   error-filter
     :error-config   (->SentryErrorReportingConfig settings)}))

(defn create-sentry-error-reporter
  "Create a Sentry error reporter instance.

   Config map:
   - :dsn (required) - Sentry Data Source Name
   - :environment, :release, :server-name, :debug - passed to the Sentry client
   - :sample-rate - fraction of events sent, 0.0 to 1.0 (default 1.0)
   - :enabled - false sends nothing
   - :filtering - {:min-severity, :exclude-exceptions, :exclude-messages}
   - :redact - PII redaction options (wagoe.core.utils.pii-redaction)"
  [config]
  ;; The store create-sentry-error-context uses, so the two share context.
  (:error-reporter (shared-parts (assoc config ::store default-store))))

(defn create-sentry-error-context
  "Create a Sentry error context manager instance. `:max-breadcrumbs` caps
   the breadcrumbs kept per thread (default 100)."
  [config]
  (->SentryErrorContext config))

(defn create-sentry-error-filter
  "Create a Sentry error filter instance."
  [config]
  (new-filter (atom config)))

(defn create-sentry-error-reporting-config
  "Create a Sentry error reporting configuration manager instance."
  [config]
  (->SentryErrorReportingConfig (atom config)))

;; =============================================================================
;; Integrant Components
;; =============================================================================

(defrecord ^{:clj-kondo/ignore [:unused-binding]}
 SentryErrorReportingComponent [config error-reporter error-context error-filter error-config]
  ports/IErrorReporter
  (capture-exception [_this exception]
    (ports/capture-exception error-reporter exception))
  (capture-exception [_this exception context]
    (ports/capture-exception error-reporter exception context))
  (capture-exception [_this exception context tags]
    (ports/capture-exception error-reporter exception context tags))
  (capture-message [_this message level]
    (ports/capture-message error-reporter message level))
  (capture-message [_this message level context]
    (ports/capture-message error-reporter message level context))
  (capture-message [_this message level context tags]
    (ports/capture-message error-reporter message level context tags))
  (capture-event [_this event-map]
    (ports/capture-event error-reporter event-map))

  ports/IErrorContext
  (with-context [_this context-map f]
    (ports/with-context error-context context-map f))
  (add-breadcrumb! [_this breadcrumb]
    (ports/add-breadcrumb! error-context breadcrumb))
  (clear-breadcrumbs! [_this]
    (ports/clear-breadcrumbs! error-context))
  (set-user! [_this user-info]
    (ports/set-user! error-context user-info))
  (set-tags! [_this tags]
    (ports/set-tags! error-context tags))
  (set-extra! [_this extra]
    (ports/set-extra! error-context extra))
  (current-context [_this]
    (ports/current-context error-context))

  ports/IErrorContextReset
  (reset-context! [_this]
    (ports/reset-context! error-context))

  ports/IErrorContextScope
  (with-clean-context [_this f]
    (ports/with-clean-context error-context f))

  ports/IErrorFilter
  (should-report? [_this exception context]
    (ports/should-report? error-filter exception context))
  (should-report-message? [_this message level context]
    (ports/should-report-message? error-filter message level context))
  (sample-rate [_this exception-type]
    (ports/sample-rate error-filter exception-type))
  (add-filter-rule! [_this rule]
    (ports/add-filter-rule! error-filter rule))
  (remove-filter-rule! [_this rule-id]
    (ports/remove-filter-rule! error-filter rule-id))

  ports/IErrorReportingConfig
  (set-environment! [_this environment]
    (ports/set-environment! error-config environment))
  (get-environment [_this]
    (ports/get-environment error-config))
  (set-release! [_this release]
    (ports/set-release! error-config release))
  (get-release [_this]
    (ports/get-release error-config))
  (set-sample-rate! [_this sample-rate]
    (ports/set-sample-rate! error-config sample-rate))
  (get-sample-rate [_this]
    (ports/get-sample-rate error-config))
  (enable-reporting! [_this]
    (ports/enable-reporting! error-config))
  (disable-reporting! [_this]
    (ports/disable-reporting! error-config))
  (reporting-enabled? [_this]
    (ports/reporting-enabled? error-config)))

(defn create-sentry-error-reporting-component
  "Create a complete Sentry error reporting component that implements all protocols.

   This is the recommended way to create Sentry error reporting for use with Integrant."
  [config]
  (let [{:keys [error-reporter error-context error-filter error-config]} (shared-parts config)]
    (->SentryErrorReportingComponent config error-reporter error-context error-filter error-config)))

(defn create-sentry-error-reporting-components
  "Create a map of Sentry error reporting components for Integrant system configuration.

   Returns a map with keys:
   - :error-reporter - IErrorReporter implementation
   - :error-context - IErrorContext implementation
   - :error-filter - IErrorFilter implementation
   - :error-config - IErrorReportingConfig implementation"
  [config]
  (shared-parts config))