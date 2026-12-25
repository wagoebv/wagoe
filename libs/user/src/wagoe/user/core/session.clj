(ns wagoe.user.core.session
  "Functional Core - Pure session business logic - Minimal working version"
  (:require [clojure.string :as str]))

;; Basic session validation
(defn validate-session-creation-request
  "Validate that session-data has the required :user-id key."
  [session-data]
  (if (and (map? session-data) (:user-id session-data))
    {:valid? true :data session-data}
    {:valid? false :errors {:user-id "required"}}))

(def extend-path
  "Where the page says the user is still there (BOU-1007)."
  "/web/session/extend")

(def reauth-path
  "Where the page signs the user in again before the session ends (BOU-1007)."
  "/web/session/reauth")

(def default-max-session-days
  "How long a session lasts from sign-in, however it is used (BOU-1007)."
  7)

(defn max-days
  "The days `auth-config` lets a session last, however it is used."
  [auth-config]
  (or (:max-session-days auth-config) default-max-session-days))

(defn ends-at
  "When `session` ends however it is used: `max-days` after sign-in. Nil for
   one that does not say when it began."
  [session max-days]
  (some-> ^java.time.Instant (:created-at session) (.plusSeconds (* max-days 24 3600))))

(defn is-session-valid?
  "Check if session is valid: not nil, not revoked, not expired, and within
   `max-days` of sign-in (BOU-1007)."
  [session current-time max-days]
  (let [end (some-> session (ends-at max-days))]
    (cond
      (nil? session) {:valid? false :reason :not-found}
      (:revoked-at session) {:valid? false :reason :inactive}
      (.isBefore (:expires-at session) current-time) {:valid? false :reason :expired}
      (and end (not (.isBefore ^java.time.Instant current-time end))) {:valid? false :reason :expired}
      :else {:valid? true})))

;; A token is only as good as its user: a session or JWT is refused for the
;; reasons login is (BOU-668).
(defn account-refusal
  "Why `user` (nil when gone) may not authenticate, or nil."
  [user]
  (cond
    (nil? user)          :user-not-found
    ;; Before :active: a soft delete clears that too, and a deleted account
    ;; should not be reported as merely deactivated.
    (:deleted-at user)   :user-deleted
    (not (:active user)) :user-inactive))

;; Session creation helpers  
(defn generate-session-token
  "Build a deterministic session token from a timestamp and nonce."
  [timestamp-ms nonce]
  (str "token-" timestamp-ms "-" nonce))

;; Session management
(defn update-session-access
  "`session` used at `current-time`: it slides by its own :duration-hours, the
   hours its sign-in got, never past `ends-at` (BOU-1007). One from before
   then has none and slides 24 hours, as it did."
  [session current-time max-days]
  (let [hours (or (:duration-hours session) 24)
        slid  ^java.time.Instant (.plusSeconds ^java.time.Instant current-time (* hours 3600))
        end   (ends-at session max-days)]
    (assoc session
           :last-accessed-at current-time
           :expires-at (if (and end (.isBefore end slid)) end slid))))

(defn should-cleanup-session?
  "Return true if session has been expired longer than the grace period."
  [session current-time cleanup-policy]
  (let [grace-period-days (get cleanup-policy :cleanup-grace-period-days 7)
        grace-period-seconds (* grace-period-days 24 3600)
        cleanup-threshold (.minusSeconds current-time grace-period-seconds)]
    (.isBefore (:expires-at session) cleanup-threshold)))

(defn prune-cutoff
  "The instant before which an expired session may be deleted.

   Retention is counted from expiry, not from creation: a session that expires
   today is removed `retention-days` from today, whatever its age. A retention
   of 0 deletes a session the moment it expires."
  [now retention-days]
  (.minusSeconds now (* (max 0 retention-days) 24 3600)))

(defn mark-session-for-cleanup
  "Mark session as revoked by setting :revoked-at to current time."
  [session current-time]
  (assoc session :revoked-at current-time))

(defn filter-sessions-for-cleanup
  "Return sessions that have been expired past the cleanup grace period."
  [sessions current-time]
  (filter #(should-cleanup-session? % current-time {:cleanup-grace-period-days 7}) sessions))

;; Security functions
(defn storable-user-agent
  "`user-agent` as it is stored: at most 512 characters, without control
   characters and lone surrogates. The client writes it, and PostgreSQL
   refuses text with a NUL (BOU-1251)."
  [user-agent]
  (when user-agent
    (str/replace (subs user-agent 0 (min 512 (count user-agent)))
                 #"\p{Cntrl}|[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]"
                 "")))

(defn same-ip?
  "Equal and known: two unresolved client addresses are not the same one."
  [a b]
  (and (some? a) (= a b)))

(defn detect-suspicious-activity?
  "Detect suspicious patterns (IP change, concurrent sessions) between current and previous sessions."
  [session previous-sessions]
  (let [ip-changes (and (seq previous-sessions)
                        (not (same-ip? (:ip-address session) (:ip-address (first previous-sessions)))))
        concurrent-sessions (> (count previous-sessions) 0)
        reasons (cond-> []
                  ip-changes (conj :ip-change)
                  concurrent-sessions (conj :concurrent-sessions))]
    {:suspicious? (seq reasons)
     :reasons reasons}))

(defn calculate-session-risk-score
  "Calculate a 0.0-1.0 risk score based on IP changes and concurrent sessions."
  [session previous-sessions]
  (let [suspicious-result (detect-suspicious-activity? session previous-sessions)
        base-score 0.1
        ip-change-score (if (some #(= % :ip-change) (:reasons suspicious-result)) 0.4 0)
        concurrent-score (if (some #(= % :concurrent-sessions) (:reasons suspicious-result)) 0.3 0)]
    (+ base-score ip-change-score concurrent-score)))

(defn should-require-additional-verification?
  "Return true if session risk score exceeds the verification threshold (0.5)."
  [session previous-sessions]
  (> (calculate-session-risk-score session previous-sessions) 0.5))

;; Analytics functions
(defn analyze-session-duration
  "Calculate session duration in hours from creation to last access."
  [session now]
  (let [start-time (:created-at session)
        end-time (or (:last-accessed-at session) now)
        duration-hours (/ (.between java.time.temporal.ChronoUnit/SECONDS start-time end-time) 3600.0)]
    {:session-id (:id session)
     :duration-hours duration-hours}))

(defn group-sessions-by-device-type
  "Group sessions into :mobile, :desktop, or :other based on user-agent."
  [sessions]
  (group-by #(cond
               (.contains (:user-agent %) "Mobile") :mobile
               (.contains (:user-agent %) "Desktop") :desktop
               :else :other) sessions))

(defn calculate-user-session-stats
  "Compute active/inactive session counts for a given user-id."
  [sessions user-id]
  (let [user-sessions (filter #(= (:user-id %) user-id) sessions)
        active-sessions (filter #(nil? (:revoked-at %)) user-sessions)
        inactive-sessions (filter :revoked-at user-sessions)]
    {:user-id user-id
     :total-sessions (count user-sessions)
     :active-sessions (count active-sessions)
     :inactive-sessions (count inactive-sessions)}))

;; Device management
(defn extract-device-info
  "Parse user-agent and ip-address into a device-info map with :device-type."
  [user-agent ip-address]
  {:device-type (cond
                  (.contains user-agent "iPhone") :mobile
                  (.contains user-agent "Mobile") :mobile
                  :else :desktop)
   :ip-address ip-address
   :user-agent user-agent})

(defn is-same-device?
  "Check if two device-info maps represent the same device (same IP and similar user-agent)."
  [device1 device2]
  (and (same-ip? (:ip-address device1) (:ip-address device2))
       (or (= (:user-agent device1) (:user-agent device2))
           ;; Allow minor version differences in user agent
           (let [ua1-base (str/replace (:user-agent device1) #"/[0-9.]+" "")
                 ua2-base (str/replace (:user-agent device2) #"/[0-9.]+" "")]
             (= ua1-base ua2-base)))))

;; =============================================================================
;; Additional Service Layer Functions
;; =============================================================================

(defn session-access-write
  "The session to write for an access at `current-time`, or nil when nothing
   needs writing: at most once a minute (BOU-666), so the expiry slides a
   minute late at most (BOU-1007)."
  [session current-time max-days]
  (when (or (nil? (:last-accessed-at session))
            (>= (.between java.time.temporal.ChronoUnit/SECONDS (:last-accessed-at session) current-time) 60))
    (update-session-access session current-time max-days)))

(defn prepare-session-for-invalidation
  "Pure function: Prepare session for invalidation.
   
   Args:
     session: Current session entity
     current-time: Current timestamp
     
   Returns:
     Session entity marked as revoked
     
   Pure - data transformation only."
  [session current-time]
  (assoc session :revoked-at current-time))
