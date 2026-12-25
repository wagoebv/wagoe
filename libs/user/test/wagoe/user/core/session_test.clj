(ns wagoe.user.core.session-test
  "Unit tests for pure session core functions."
  (:require [clojure.test :refer [deftest testing is]]
            [wagoe.user.core.session :as session])
  (:import [java.time Instant]
           [java.util UUID]))

;; =============================================================================
;; Fixed test values
;; =============================================================================

(def ^:private now   (Instant/parse "2026-01-15T12:00:00Z"))
(def ^:private later (Instant/parse "2026-01-15T14:00:00Z"))  ; +2h
(def ^:private far   (Instant/parse "2026-01-16T12:00:00Z"))  ; +24h

(def ^:private session-id #uuid "00000000-0000-0000-0000-000000000001")
(def ^:private user-id    #uuid "00000000-0000-0000-0000-000000000002")

(defn- make-session
  ([] (make-session {}))
  ([overrides]
   (merge {:id session-id
           :user-id user-id
           :session-token "token-123"
           :created-at now
           :last-accessed-at now
           :expires-at far
           :ip-address "1.2.3.4"
           :user-agent "Chrome/120 Desktop"
           :revoked-at nil}
          overrides)))

;; =============================================================================
;; validate-session-creation-request
;; =============================================================================

(deftest ^:unit validate-session-creation-request-test
  (testing "valid request with user-id"
    (let [result (session/validate-session-creation-request {:user-id user-id})]
      (is (true? (:valid? result)))))

  (testing "invalid when missing user-id"
    (let [result (session/validate-session-creation-request {})]
      (is (false? (:valid? result)))))

  (testing "invalid for non-map input"
    (let [result (session/validate-session-creation-request nil)]
      (is (false? (:valid? result))))))

;; =============================================================================
;; is-session-valid?
;; =============================================================================

(deftest ^:unit is-session-valid?-test
  (testing "nil session is not valid"
    (let [result (session/is-session-valid? nil now 7)]
      (is (false? (:valid? result)))
      (is (= :not-found (:reason result)))))

  (testing "revoked session is not valid"
    (let [sess (make-session {:revoked-at now})
          result (session/is-session-valid? sess later 7)]
      (is (false? (:valid? result)))
      (is (= :inactive (:reason result)))))

  (testing "expired session is not valid"
    (let [sess (make-session {:expires-at now})
          result (session/is-session-valid? sess later 7)]
      (is (false? (:valid? result)))
      (is (= :expired (:reason result)))))

  (testing "valid non-expired, non-revoked session"
    (let [sess (make-session)
          result (session/is-session-valid? sess now 7)]
      (is (true? (:valid? result))))))

;; =============================================================================
;; generate-session-token
;; =============================================================================

(deftest ^:unit generate-session-token-test
  (testing "produces deterministic token string"
    (let [token (session/generate-session-token 1000 42)]
      (is (= "token-1000-42" token))))

  (testing "produces different tokens for different inputs"
    (let [t1 (session/generate-session-token 1000 1)
          t2 (session/generate-session-token 1000 2)
          t3 (session/generate-session-token 2000 1)]
      (is (not= t1 t2))
      (is (not= t1 t3)))))

;; =============================================================================
;; Sliding by the session's own hours, within its last day (BOU-1007)
;; =============================================================================

(defn- hours [h] (* h 3600))

(deftest ^:unit ^:security a-session-slides-by-its-own-hours
  ;; It slid to now+24h whatever its policy gave it
  (doseq [h [1 8 4 24]
          :let [sess (make-session {:duration-hours h :expires-at (.plusSeconds now (hours h))})
                used (session/update-session-access sess later 7)]]
    (is (= later (:last-accessed-at used)))
    (is (= (.plusSeconds later (hours h)) (:expires-at used)) (str h "h"))))

(deftest ^:unit ^:security a-session-never-slides-past-its-last-day
  (let [sess (make-session {:duration-hours 24})
        end  (session/ends-at sess 7)
        late (.minusSeconds end (hours 2))]
    (is (= (.plusSeconds now (hours (* 7 24))) end))
    (is (= end (:expires-at (session/update-session-access sess late 7))) "capped, not slid 24h on")
    (testing "and it is refused from then on, whatever its expiry says"
      (let [beyond (assoc sess :expires-at (.plusSeconds end 60))]
        (is (:valid? (session/is-session-valid? beyond (.minusSeconds end 1) 7)))
        (is (= :expired (:reason (session/is-session-valid? beyond end 7))))))))

(deftest ^:unit a-session-from-before-slides-24-hours-as-it-did
  ;; No :duration-hours: what it was given is unknown. "Stay signed in" still keeps it
  (is (= (.plusSeconds later (hours 24)) (:expires-at (session/update-session-access (make-session) later 7)))))

(deftest ^:unit session-access-write-test
  (testing "nothing to write within a minute of the last access"
    (is (nil? (session/session-access-write (make-session) (.plusSeconds now 59) 7))))
  (testing "after a minute the access time, and the expiry slid"
    (let [w (session/session-access-write (make-session {:duration-hours 1}) (.plusSeconds now 60) 7)]
      (is (= (.plusSeconds now 60) (:last-accessed-at w)))
      (is (= (.plusSeconds now (+ 60 (hours 1))) (:expires-at w))))))

;; =============================================================================
;; should-cleanup-session?
;; =============================================================================

(deftest ^:unit should-cleanup-session?-test
  (testing "session expired beyond grace period should be cleaned up"
    ;; now is Jan 15, expires-at is Jan 1 (14 days ago > 7-day grace)
    (let [old-expiry (Instant/parse "2026-01-01T00:00:00Z")
          sess (make-session {:expires-at old-expiry})
          policy {:cleanup-grace-period-days 7}]
      (is (true? (session/should-cleanup-session? sess now policy)))))

  (testing "session expired within grace period should not be cleaned up"
    ;; expires-at is Jan 13 (2 days ago < 7-day grace)
    (let [recent-expiry (Instant/parse "2026-01-13T12:00:00Z")
          sess (make-session {:expires-at recent-expiry})
          policy {:cleanup-grace-period-days 7}]
      (is (false? (session/should-cleanup-session? sess now policy))))))

;; =============================================================================
;; mark-session-for-cleanup / filter-sessions-for-cleanup
;; =============================================================================

(deftest ^:unit mark-session-for-cleanup-test
  (testing "sets revoked-at to current-time"
    (let [sess (make-session)
          marked (session/mark-session-for-cleanup sess now)]
      (is (= now (:revoked-at marked))))))

(deftest ^:unit filter-sessions-for-cleanup-test
  (testing "returns only sessions past grace period"
    (let [old-expiry (Instant/parse "2026-01-01T00:00:00Z")
          new-expiry (Instant/parse "2026-01-13T12:00:00Z")
          old-sess (make-session {:expires-at old-expiry})
          new-sess (make-session {:expires-at new-expiry :id (UUID/randomUUID)})
          result (session/filter-sessions-for-cleanup [old-sess new-sess] now)]
      (is (= 1 (count result)))
      (is (= session-id (:id (first result)))))))

;; =============================================================================
;; detect-suspicious-activity?
;; =============================================================================

(deftest ^:unit detect-suspicious-activity?-test
  (testing "IP change is suspicious"
    (let [sess (make-session {:ip-address "9.9.9.9"})
          prev [(make-session {:ip-address "1.2.3.4"})]
          result (session/detect-suspicious-activity? sess prev)]
      (is (seq (:suspicious? result)))
      (is (contains? (set (:reasons result)) :ip-change))))

  (testing "same IP is not suspicious by IP criterion"
    (let [sess (make-session {:ip-address "1.2.3.4"})
          prev [(make-session {:ip-address "1.2.3.4"})]
          result (session/detect-suspicious-activity? sess prev)]
      (is (not (contains? (set (:reasons result)) :ip-change)))))

  (testing "two unresolved IPs are a change, not the same address (BOU-695)"
    (let [result (session/detect-suspicious-activity? (make-session {:ip-address nil})
                                                      [(make-session {:ip-address nil})])]
      (is (contains? (set (:reasons result)) :ip-change)))
    (is (false? (session/is-same-device? {:ip-address nil :user-agent "ua"}
                                         {:ip-address nil :user-agent "ua"})))))

;; =============================================================================
;; calculate-session-risk-score
;; =============================================================================

(deftest ^:unit calculate-session-risk-score-test
  (testing "base score is present"
    (let [sess (make-session)
          score (session/calculate-session-risk-score sess [])]
      (is (number? score))
      (is (>= score 0.0))))

  (testing "IP change increases risk score"
    (let [sess (make-session {:ip-address "9.9.9.9"})
          prev [(make-session {:ip-address "1.2.3.4"})]
          score (session/calculate-session-risk-score sess prev)]
      (is (> score 0.4)))))

;; =============================================================================
;; should-require-additional-verification?
;; =============================================================================

(deftest ^:unit should-require-additional-verification?-test
  (testing "returns false for low-risk session"
    (let [sess (make-session)
          prev [(make-session)]]
      (is (false? (session/should-require-additional-verification? sess prev)))))

  (testing "returns true when risk score > 0.5"
    (let [sess (make-session {:ip-address "9.9.9.9"})
          prev [(make-session {:ip-address "1.2.3.4"})]]
      (is (true? (session/should-require-additional-verification? sess prev))))))

;; =============================================================================
;; analyze-session-duration
;; =============================================================================

(deftest ^:unit analyze-session-duration-test
  (testing "returns session-id and duration in hours"
    (let [sess (make-session {:created-at (Instant/parse "2026-01-15T10:00:00Z")
                              :last-accessed-at (Instant/parse "2026-01-15T12:00:00Z")})
          result (session/analyze-session-duration sess now)]
      (is (= session-id (:session-id result)))
      (is (= 2.0 (:duration-hours result))))))

;; =============================================================================
;; group-sessions-by-device-type
;; =============================================================================

(deftest ^:unit group-sessions-by-device-type-test
  (let [mobile-sess (make-session {:user-agent "iPhone Mobile/15"})
        desktop-sess (make-session {:user-agent "Chrome/120 Desktop" :id (UUID/randomUUID)})
        other-sess (make-session {:user-agent "curl/7.0" :id (UUID/randomUUID)})
        grouped (session/group-sessions-by-device-type [mobile-sess desktop-sess other-sess])]

    (testing "groups mobile sessions"
      (is (= 1 (count (:mobile grouped)))))

    (testing "groups desktop sessions"
      (is (= 1 (count (:desktop grouped)))))

    (testing "groups other sessions"
      (is (= 1 (count (:other grouped)))))))

;; =============================================================================
;; calculate-user-session-stats
;; =============================================================================

(deftest ^:unit calculate-user-session-stats-test
  (let [id2 (UUID/randomUUID)
        id3 (UUID/randomUUID)
        other-user (UUID/randomUUID)
        s1 (make-session {:id session-id :user-id user-id})
        s2 (make-session {:id id2 :user-id user-id :revoked-at now})
        s3 (make-session {:id id3 :user-id other-user})
        stats (session/calculate-user-session-stats [s1 s2 s3] user-id)]

    (testing "counts all sessions for user"
      (is (= 2 (:total-sessions stats))))

    (testing "counts active sessions"
      (is (= 1 (:active-sessions stats))))

    (testing "counts inactive sessions"
      (is (= 1 (:inactive-sessions stats))))))

;; =============================================================================
;; extract-device-info
;; =============================================================================

(deftest ^:unit extract-device-info-test
  (testing "detects iPhone as mobile"
    (let [info (session/extract-device-info "iPhone/15" "1.2.3.4")]
      (is (= :mobile (:device-type info)))))

  (testing "detects other Mobile agent as mobile"
    (let [info (session/extract-device-info "Android Mobile/10" "1.2.3.4")]
      (is (= :mobile (:device-type info)))))

  (testing "detects desktop by default"
    (let [info (session/extract-device-info "Chrome/120" "1.2.3.4")]
      (is (= :desktop (:device-type info)))))

  (testing "stores ip-address and user-agent"
    (let [info (session/extract-device-info "Chrome/120" "5.5.5.5")]
      (is (= "5.5.5.5" (:ip-address info)))
      (is (= "Chrome/120" (:user-agent info))))))

;; =============================================================================
;; is-same-device?
;; =============================================================================

(deftest ^:unit is-same-device?-test
  (testing "same IP and user-agent is same device"
    (let [d1 {:ip-address "1.1.1.1" :user-agent "Chrome/120"}
          d2 {:ip-address "1.1.1.1" :user-agent "Chrome/120"}]
      (is (true? (session/is-same-device? d1 d2)))))

  (testing "different IP is different device"
    (let [d1 {:ip-address "1.1.1.1" :user-agent "Chrome/120"}
          d2 {:ip-address "9.9.9.9" :user-agent "Chrome/120"}]
      (is (false? (session/is-same-device? d1 d2)))))

  (testing "minor version difference in user-agent still matches"
    (let [d1 {:ip-address "1.1.1.1" :user-agent "Chrome/120.0.1"}
          d2 {:ip-address "1.1.1.1" :user-agent "Chrome/121.0.0"}]
      (is (true? (session/is-same-device? d1 d2))))))

(deftest ^:unit prepare-session-for-invalidation-test
  (testing "sets revoked-at to current-time"
    (let [sess (make-session)
          invalidated (session/prepare-session-for-invalidation sess later)]
      (is (= later (:revoked-at invalidated))))))

(deftest ^:unit ^:security storable-user-agent-test
  (let [emoji "\uD83D\uDE00"
        xs    (apply str (repeat 511 "x"))]
    (doseq [[in out] {nil              nil
                      "Chrome/120"     "Chrome/120"
                      "a\u0000b\nc\u007F" "abc"
                      (str "a" emoji)  (str "a" emoji)
                      "a\uD83Db\uDE00" "ab"
                      "\uD83D\u0000\uDE00" ""
                      (str xs "xyz")   (str xs "x")
                      ;; Cut through a pair
                      (str xs emoji)   xs}]
      (is (= out (session/storable-user-agent in)))
      (is (= out (session/storable-user-agent out)) "the same again"))))
