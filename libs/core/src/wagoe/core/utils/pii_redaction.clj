(ns wagoe.core.utils.pii-redaction
  "Shared PII redaction utilities used by error reporting adapters."
  (:require [wagoe.core.utils.secret-keys :as secret-keys]
            [clojure.string :as str]))

(def default-redact-keys
  "Default set of keys whose values should be redacted before sending to external systems.

  Names are in the form `normalize-key-name` produces: lower-case kebab, so
  `:access_token`, `\"accessToken\"` and `:access-token` all match one entry."
  #{"password" "pass" "pwd" "password-confirmation"
    "authorization" "auth" "auth-header" "cookie" "set-cookie"
    "token" "access-token" "refresh-token"
    "secret" "api-key" "private-key"
    "mfa-code" "verification-code" "confirmation-code"
    "backup-code" "backup-codes" "mfa-backup-codes"
    "email" "e-mail"
    "ssn" "social-security-number"
    "credit-card"})

(def non-secret-key-names
  "Names the suffix rules below would catch but that carry no secret."
  #{"content-hash" "commit-hash" "etag"})

(defn normalize-key-name
  "Normalize a map key to a lower-case kebab string for matching."
  [k]
  (secret-keys/normalize k))

(defn sensitive-key-name?
  "True when a normalized key name is in `keys`, names a secret
   (`secret-keys/secret-key?`), or ends in -hash."
  [keys kname]
  (boolean (and (not (contains? non-secret-key-names kname))
                (or (contains? keys kname)
                    (secret-keys/secret-name? kname)
                    (re-find #"-hash$" kname)))))

(defn email-string?
  "Best-effort detection of email-like strings.
   
    Args:
      s: String to check
    
    Returns:
      Boolean indicating if string looks like an email"
  [s]
  (and (string? s) (str/includes? s "@")))

(defn mask-email
  "Mask an email address, preserving only the first character of the local part.

  Anything else is [REDACTED], so a password typed as an address is too, unless
  it has the shape of one."
  [s]
  ;; No repeated group: Java recurses once per repeat and overflows the stack
  (if-let [[_ prefix domain] (and (string? s)
                                  (re-matches #"([^\s@])[^\s@]*+@([\p{L}\p{N}-]++(?=\.)[\p{L}\p{N}.-]*+(?<!\.))" s))]
    (str prefix "***@" domain)
    "[REDACTED]"))

(defn mask-emails
  "`s` with every email address in it masked as `mask-email` does, for text such
   as a mail server's refusal."
  [s]
  ;; The lookbehind and the possessive + keep this linear on long text
  (some-> s (str/replace #"(?<![^\s@<>\"'(),;:=/&?\[\]])([^\s@<>\"'(),;:=/&?\[\]])[^\s@<>\"'(),;:=/&?\[\]]*+@(?=[\p{L}\p{N}])"
                         "$1***@")))

(defn mask-phone
  "The last two digits of a phone number, enough to recognise one you know."
  [s]
  (if-let [[_ end] (re-matches #"(?:whatsapp:)?\+?\d{5,}(\d{2})" (str/replace (str s) #"[\s()-]" ""))]
    (str "***" end)
    "[REDACTED]"))

(defn build-redact-state
  "Build effective redaction configuration from adapter config.

  Config structure (all optional):

  {:redact {:keys           [:password :authorization ...]
            :additional-keys [:custom-field]
            :mask-email?    true}}"
  [config]
  (let [rcfg (or (:redact config) {})
        extra-keys (map normalize-key-name (:additional-keys rcfg))
        cfg-keys (map normalize-key-name (:keys rcfg))
        all-keys (into default-redact-keys (concat cfg-keys extra-keys))
        mask-email? (if (contains? rcfg :mask-email?)
                      (:mask-email? rcfg)
                      true)]
    {:keys all-keys
     :mask-email? mask-email?}))

(def ^:private uri-secret
  "A path that carries a credential: the session check's token (BOU-1015)."
  #"^(/api(?:/v\d+)?/sessions/)[^/?#]+(/?)$")

(defn redact-uri
  "`uri` with a credential it carries replaced, for a log line or an error
   report: the token of /api/v1/sessions/<token>."
  [uri]
  (some-> uri str (str/replace uri-secret "$1[REDACTED]$2")))

(defn redact-pii-value
  "Redact a single value based on its key and redaction state.\n\n  Email is treated specially:\n  - when :mask-email? is true and the value looks like an email, the local part is masked\n  - when :mask-email? is false, email values are left as-is, even if :email is in the default key set"
  [k v {:keys [keys mask-email?] :as _state}]
  (let [kname (normalize-key-name k)]
    (cond
      ;; Email keys are handled separately from generic key-based redaction
      (= kname "email")
      (cond
        (and mask-email? (email-string? v)) (mask-email v)
        :else v)

      ;; A log line's request path can carry the session token (BOU-1015)
      (and (#{"uri" "url.path"} kname) (string? v))
      (redact-uri v)

      ;; All other keys use generic redaction
      (sensitive-key-name? keys kname)
      "[REDACTED]"

      :else
      v)))

(defn redact-pii
  "Recursively redact PII from arbitrarily nested data structures.

  Redacts based on key names using the provided redaction state."
  [data state]
  (cond
    (map? data)
    (into {}
          (for [[k v] data]
            (let [v' (redact-pii v state)]
              [k (redact-pii-value k v' state)])))

    (instance? java.util.Map data)
    (redact-pii (into {} data) state)

    (set? data)
    (into #{} (map #(redact-pii % state)) data)

    (sequential? data)
    (mapv #(redact-pii % state) data)

    (and (:mask-text? state) (string? data))
    (mask-emails data)

    :else
    data))

(defn apply-redaction
  "Apply PII redaction to a context map that may contain :tags and :extra.

  Always applies default PII redaction, even when :redact is omitted."
  [context config]
  (let [state (build-redact-state config)]
    (-> context
        (update :extra #(when % (redact-pii % state)))
        (update :tags #(when % (redact-pii % state))))))

(def ^:private secrets-state
  (build-redact-state {:redact {:mask-email? false}}))

(def ^:private log-state
  (assoc (build-redact-state {}) :mask-text? true))

(defn redact-secrets
  "Redact secrets in `data`, personal data left alone: for a record kept on
   purpose, such as the audit log."
  [data]
  (redact-pii data secrets-state))

(defn redact-for-log
  "Redact `data` before it is logged: secrets by key name, and email addresses
   masked under any key and inside text (BOU-1246)."
  [data]
  (redact-pii data log-state))
