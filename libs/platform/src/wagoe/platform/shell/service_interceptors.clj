(ns wagoe.platform.shell.service-interceptors
  "Service-level interceptors for business logic operations.
   
   This namespace provides interceptor pipelines specifically designed for service layer operations,
   eliminating manual observability calls and providing consistent error handling, logging, metrics,
   and error reporting across all service methods.
   
   Key Benefits:
   - Eliminates 50+ manual observability calls from service methods
   - Provides consistent error handling and reporting patterns
   - Automatic timing, logging, and metrics collection
   - Single point of control for service-level cross-cutting concerns
   
   Usage:
     (execute-service-operation 
       :register-user 
       {:user-data user-data :tenant-id tenant-id}
       service-impl-fn
       {:system system})
   
   Architecture:
   - Service interceptors wrap pure business logic functions
   - Context carries operation metadata and observability services
   - Interceptors handle all cross-cutting concerns automatically"
  (:require [wagoe.core.http.error-status :as http-status]
            [wagoe.core.interceptor :as interceptor]
            [wagoe.core.utils.pii-redaction :as pii]
            [wagoe.observability.logging.core :as logging]
            [wagoe.observability.logging.ports :as log-ports]
            [wagoe.observability.metrics.ports :as metrics]
            [wagoe.observability.errors.core :as error-reporting]
            [wagoe.platform.core.http.problem-details :as problem-details]
            [wagoe.platform.shell.reported-errors :as reported-errors]
            [wagoe.observability.core.sql-redaction :as redaction])
  (:import [java.time Instant]
           [java.util UUID]))

(set! *warn-on-reflection* true)

;; ==============================================================================
;; Service Context Management
;; ==============================================================================

(defn create-service-context
  "Creates a service interceptor context for business logic operations.
   
   Args:
     operation: Keyword identifying the service operation (e.g., :register-user)
     params: Map of operation parameters
     system: Map containing observability services {:logger :metrics-emitter :error-reporter}
     metadata: Optional additional metadata
   
   Returns:
     Service context map with operation details and observability services"
  [operation params system & [metadata]]
  (merge
   {:operation operation
    :operation-name (name operation)
    :params params
    :system system
    :timing {}
    :context (merge {:operation (name operation)} metadata)
    :correlation-id (str (UUID/randomUUID))
    :started-at (Instant/now)}
   metadata))

;; ==============================================================================
;; Service-Specific Interceptors
;; ==============================================================================

(def service-operation-start
  "Initializes service operation with observability setup."
  {:name :service-operation-start
   :enter (fn [{:keys [_operation operation-name params system context] :as ctx}]
            (let [{:keys [_logger _metrics-emitter error-reporter]} system]

              ;; Add error reporting breadcrumb
              (when error-reporter
                (error-reporting/add-breadcrumb
                 error-reporter
                 (str "Starting " operation-name)
                 "service"
                 :info
                 (pii/redact-for-log (merge context params))))

              ;; Start timing
              (assoc-in ctx [:timing :start] (System/nanoTime))))})

(def service-operation-logging
  "Logs start and completion at debug: the handler around the call logs both at
   info, and `service-audit-logging`'s business event says it completed. Failures
   log at their status's level."
  {:name :service-operation-logging
   :enter (fn [{:keys [operation-name params system context] :as ctx}]
            (when-let [logger (:logger system)]
              (log-ports/debug logger (str "Starting service operation: " operation-name)
                               (pii/redact-for-log (merge context params))))
            ctx)
   :leave (fn [{:keys [operation-name result system context] :as ctx}]
            (when-let [logger (:logger system)]
              (log-ports/debug logger (str "Service operation completed: " operation-name)
                               (merge context {:result-type (if result :success :null)})))
            ctx)
   :error (fn [{:keys [operation-name system context exception] :as ctx}]
            (when-let [logger (:logger system)]
              ;; A typed 4xx is not a fault here either (BOU-704).
              (let [log (case (problem-details/exception-log-level exception {})
                          :error log-ports/error
                          :warn  log-ports/warn
                          log-ports/info)]
                (log logger (str "Service operation failed: " operation-name) context)))
            ctx)})

(def service-operation-metrics
  "Counts attempts, successes and failures per operation, and records duration
   in seconds, the unit of the default histogram buckets. Labels stay bounded:
   no user or tenant id."
  {:name :service-operation-metrics
   :enter (fn [{:keys [operation-name system] :as ctx}]
            (when-let [metrics-emitter (:metrics-emitter system)]
              (metrics/increment metrics-emitter (str operation-name "-attempted") {}))
            ctx)
   :leave (fn [{:keys [operation-name system timing] :as ctx}]
            (when-let [metrics-emitter (:metrics-emitter system)]
              (when-let [start-time (:start timing)]
                (metrics/observe metrics-emitter "service-operation-duration"
                                 (/ (- (System/nanoTime) start-time) 1e9)
                                 {:operation-type operation-name}))
              (metrics/increment metrics-emitter (str operation-name "-successful") {}))
            ctx)
   :error (fn [{:keys [operation-name system] :as ctx}]
            (when-let [metrics-emitter (:metrics-emitter system)]
              (metrics/increment metrics-emitter (str operation-name "-failed")
                                 {:reason "system-error"}))
            ctx)})

(def service-error-handling
  "Reports a failed operation to error tracking when it is a defect: a typed
   4xx is the caller's (BOU-714), and a mapped 5xx such as :unavailable is
   meant (BOU-1167)."
  {:name :service-error-handling
   ;; The throwable is under :exception. This read :error until BOU-714, so
   ;; nothing was ever reported.
   :error (fn [{:keys [operation-name params system context] error :exception :as ctx}]
            (when-let [error-reporter (:error-reporter system)]
              ;; A defect only: a mapped 5xx, say :unavailable, is meant (BOU-1167)
              (when (and error
                         (>= (first (problem-details/exception-status error {})) 500)
                         (not (http-status/expected? (:type (ex-data error)))))
                ;; Add error breadcrumb
                (error-reporting/add-breadcrumb
                 error-reporter
                 (str "Service operation failed: " operation-name)
                 "service.error"
                 :error
                 (pii/redact-for-log (merge context params {:error-message (redaction/loggable-message error)})))

                ;; A failing reporter must not replace the operation's own
                ;; exception, nor skip the logging and metrics after this.
                ;; Once: the HTTP layer sees the same throwable (BOU-714).
                (reported-errors/report-once!
                 error
                 #(error-reporting/report-and-continue
                   error-reporter
                   (redaction/redacted-exception error)
                   (str "Service operation failed: " operation-name)
                   {:extra (pii/redact-for-log (merge {:operation operation-name} params context))
                    :tags {:component "service"
                           :operation operation-name}}))))
            ctx)})

(def service-audit-logging
  "Handles service operation audit logging for compliance."
  {:name :service-audit-logging
   :leave (fn [{:keys [operation-name params system context result] :as ctx}]
            (when-let [logger (:logger system)]
              (let [user-id (:user-id params)
                    entity-type (or (:entity-type context) "unknown")
                    action (or (:action context) operation-name)
                    status (if result "success" "no-result")]

                ;; Business event logging
                (logging/log-business-event
                 logger
                 (str operation-name "-completed")
                 entity-type
                 context
                 (pii/redact-for-log (merge params (when result {:result-summary "Operation completed"}))))

                ;; Audit logging for user actions
                (when user-id
                  (logging/audit-user-action
                   logger
                   user-id
                   entity-type
                   action
                   status
                   context))))
            ctx)})

(def service-success-breadcrumb
  "Adds success breadcrumb for successful operations."
  {:name :service-success-breadcrumb
   :leave (fn [{:keys [operation-name system context params] :as ctx}]
            (when-let [error-reporter (:error-reporter system)]
              (error-reporting/add-breadcrumb
               error-reporter
               (str "Service operation successful: " operation-name)
               "service"
               :info
               (pii/redact-for-log (merge context params))))
            ctx)})

;; ==============================================================================
;; Service Pipeline Factory
;; ==============================================================================

(def base-service-pipeline
  "Base interceptor pipeline for all service operations."
  [service-operation-start
   service-operation-logging
   service-operation-metrics
   service-error-handling
   service-audit-logging
   service-success-breadcrumb])

(defn create-service-pipeline
  "Creates a service interceptor pipeline with business logic.
   
   Args:
     business-logic-fn: Function that implements the actual business logic
     custom-interceptors: Optional additional interceptors to include
   
   Returns:
     Complete interceptor pipeline for service operation"
  [business-logic-fn & custom-interceptors]
  (let [business-interceptor {:name :business-logic
                              :enter (fn [ctx]
                                       (let [result (business-logic-fn ctx)]
                                         (assoc ctx :result result)))}]
    (concat base-service-pipeline
            custom-interceptors
            [business-interceptor])))

;; ==============================================================================
;; Service Operation Executor
;; ==============================================================================

(defn execute-service-operation
  "Executes a service operation using interceptor pipeline with automatic observability.
   
   This is the single method to use for all service operations. It automatically handles:
   - Error reporting and breadcrumbs
   - Logging (info, error, audit, business events)  
   - Metrics (timing, counters, success/failure tracking)
   - Exception handling and re-throwing
   
   Args:
     operation: Keyword identifying the operation (e.g., :register-user)
     params: Map of operation parameters
     business-logic-fn: Function implementing the pure business logic
     system: Map with observability services {:logger :metrics-emitter :error-reporter}
     options: Optional map with {:custom-interceptors [...] :metadata {...}}
   
   Returns:
     Result of the business logic function
   
   Example:
     (execute-service-operation 
       :register-user 
       {:user-data user-data :tenant-id tenant-id}
       (fn [{:keys [params]}]
         ;; Pure business logic here
         (let [user-data (:user-data params)]
           ;; ... implement registration logic
           created-user))
       {:logger logger :metrics-emitter metrics :error-reporter error-reporter})"
  [operation params business-logic-fn system & [options]]
  (let [custom-interceptors (:custom-interceptors options)
        metadata (:metadata options)
        context (create-service-context operation params system metadata)
        pipeline (apply create-service-pipeline business-logic-fn custom-interceptors)
        result-context (interceptor/run-pipeline context pipeline)]

    ;; Return the business logic result or throw if there was an error
    (if-let [error (:exception result-context)]
      (throw error)
      (:result result-context))))

;; ==============================================================================
;; Convenience Macros (Optional - for even cleaner syntax)
;; ==============================================================================

(defmacro defservice
  "Defines a service method with automatic interceptor pipeline.
   
   Example:
     (defservice register-user [this user-data]
       {:operation :register-user
        :params {:user-data user-data :tenant-id (:tenant-id user-data)}
        :system (extract-system this)}
       ;; Business logic here
       (let [prepared-user (user-core/prepare-user-for-creation user-data)]
         (.create-user (:user-repository this) prepared-user)))"
  [name args context-map & body]
  `(defn ~name ~args
     (let [context# ~context-map]
       (execute-service-operation
        (:operation context#)
        (:params context#)
        (fn [ctx#]
          (let [~'ctx ctx#] ; Make context available in body
            ~@body))
        (:system context#)
        (:options context#)))))