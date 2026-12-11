#!/usr/bin/env bb
;; libs/tools/src/wagoe/tools/doctor.clj
;;
;; Config Doctor — rule-based validation of Wagoe config files.
;;
;; Usage (via bb.edn task):
;;   bb doctor                      # Check dev environment
;;   bb doctor --env prod           # Check specific environment
;;   bb doctor --env all            # Check all environments
;;   bb doctor --all                # Run both config + environment checks
;;   bb doctor --ci                 # Exit non-zero on any error (CI mode)

(ns wagoe.tools.doctor
  (:require [wagoe.tools.ansi :refer [bold]]
            [babashka.process :as process]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [wagoe.tools.report :as report]
            [wagoe.tools.secret-keys :as secret-keys]))

;; =============================================================================
;; Known valid providers
;; =============================================================================

(def known-providers
  {;; Mirror the cases in wagoe.platform.shell.system.wiring's init-keys, which
   ;; refuse an unknown provider outside dev (BOU-1094); a test pins them (BOU-1096).
   :wagoe/logging          #{:no-op :stdout :slf4j}
   :wagoe/metrics          #{:no-op :prometheus :datadog-statsd :otlp}
   :wagoe/tracing          #{:no-op :logging :otlp}
   :wagoe/error-reporting  #{:no-op :sentry}
   :wagoe/payment-provider #{:mock :mollie :stripe}
   ;; Mirrors wagoe.ai.shell.module-wiring/build-provider. doctor is Babashka
   ;; and cannot load the Clojure lib to read it, so this is a copy — and a copy
   ;; drifts: adding :replicate there left doctor rejecting a provider that
   ;; worked. A test pins the two together (BOU-281).
   :wagoe/ai-service       #{:ollama :anthropic :openai :replicate :no-op}
   ;; One vocabulary for the four modules that choose a backend rather than a
   ;; vendor. :memory and :redis everywhere; :db only where a module has a
   ;; database adapter, which is jobs (BOU-436).
   :wagoe/cache            #{:redis :memory}
   :wagoe/realtime         #{:redis :memory}
   :wagoe/jobs             #{:redis :memory :db}
   ;; Mirrors the case in wagoe.events.shell.module-wiring/init-key. Same
   ;; copy-drift hazard as :wagoe/ai-service above, and the same reason: doctor
   ;; runs on Babashka and cannot load the lib to ask it.
   :wagoe/events           #{:redis :memory}})

(def deprecated-providers
  "Pre-1.0 spellings, per component, and what they mean now.

   Per component, not global: only events ever spelled Redis `:redis-streams`,
   and only jobs spelled the database `:database`. A global map warned about
   `:wagoe/cache {:provider :redis-streams}` — a config whose normalizer does
   not accept it, so `bb doctor --ci` passed and the boot threw
   :unknown-provider.

   Reported as a warning rather than an error: these configs work, and telling
   someone their working config is broken is its own defect. Removal no earlier
   than 2.0 (BOU-436)."
  {:wagoe/cache    {:in-memory :memory}
   :wagoe/realtime {:in-memory :memory}
   :wagoe/jobs     {:in-memory :memory :database :db}
   :wagoe/events   {:in-memory :memory :redis-streams :redis}})

;; =============================================================================
;; Pure check functions
;; =============================================================================

(defn extract-env-refs
  "Extract all #env VAR references from raw config text.
   Handles both unquoted (#env FOO) and quoted (#env \"FOO\") forms.
   Returns a set of env var name strings."
  [config-text]
  (->> (re-seq #"#env\s+\"?([A-Z_][A-Z0-9_]*)\"?" config-text)
       (map second)
       set))

(defn extract-or-defaults
  "Extract env var names that are wrapped in #or (have a default).
   Matches patterns like: #or [#env VAR default] and #or [#env \"VAR\" default]"
  [config-text]
  (->> (re-seq #"#or\s+\[#env\s+\"?([A-Z_][A-Z0-9_]*)\"?\s+[^\]]" config-text)
       (map second)
       set))

(defn extract-fallback-env-refs
  "Extract env var names that appear inside :fallback blocks in config text.
   These are optional — the fallback provider only runs when the primary fails."
  [config-text]
  (let [;; Find all :fallback { ... } blocks using brace-balanced extraction
        matches (re-seq #":fallback\s*\{" config-text)]
    (if-not (seq matches)
      #{}
      ;; For each :fallback occurrence, extract the balanced block and find #env refs inside
      (loop [text config-text
             refs #{}]
        (let [idx (str/index-of text ":fallback")]
          (if-not idx
            refs
            (let [open-idx (str/index-of text "{" idx)]
              (if-not open-idx
                refs
                (let [block (loop [i (inc open-idx) depth 1 acc ""]
                              (cond
                                (>= i (count text)) acc
                                (zero? depth) acc
                                :else (let [c (nth text i)]
                                        (recur (inc i)
                                               (case c \{ (inc depth) \} (dec depth) depth)
                                               (str acc c)))))]
                  (recur (subs text (inc open-idx))
                         (into refs (map second (re-seq #"#env\s+\"?([A-Z_][A-Z0-9_]*)\"?" block)))))))))))))

(defn optional-env-refs
  "The #env variables in `active-config` that set a setting its adapter
   accepts unset: the `:password` of a Redis connection — a map with
   `:provider :redis`, or the map under a `:redis` key. Redis runs without a
   password, and the adapters read a blank one as none (BOU-591)."
  [active-config]
  (letfn [(env-var [v] (when (and (string? v) (str/starts-with? v "ENV:")) (subs v 4)))
          (walk [redis? m]
            (when (map? m)
              (let [redis? (or redis? (= :redis (:provider m)))]
                (concat (when redis? (some-> (env-var (:password m)) vector))
                        (mapcat (fn [[k v]] (walk (= :redis k) v)) m)))))]
    (set (mapcat (fn [[_ v]] (walk false v)) active-config))))

(defn check-env-refs
  "Check that #env references without #or defaults are set in the environment.

   The rule: an unset variable is an error, unless it has an `#or` default
   (then it is fine), sits in a :fallback block, or is in `optional-settings`
   (see `optional-env-refs`) — those two are warnings.
   Returns a seq of check result maps."
  ([config-text env-map] (check-env-refs config-text env-map #{}))
  ([config-text env-map optional-settings]
   (let [all-refs      (extract-env-refs config-text)
         with-default  (extract-or-defaults config-text)
         fallback-refs (extract-fallback-env-refs config-text)
         unprotected   (set/difference all-refs with-default)
         missing       (remove #(get env-map %) unprotected)
         ;; Split into required (error) and optional/fallback (warn)
         required      (remove (some-fn fallback-refs optional-settings) missing)
         optional      (filter fallback-refs missing)
         settings      (filter (every-pred optional-settings (complement fallback-refs)) missing)]
     (concat
      (when (seq required)
        [{:id    :env-refs
          :level :error
          :msg   (str "#env references without defaults are unset: " (str/join ", " (sort required)))
          :fix   (str "Export the missing variables:\n"
                      (str/join "\n" (map #(str "  export " % "=\"...\"") (sort required))))}])
      (when (seq optional)
        [{:id    :env-refs
          :level :warn
          :msg   (str "Optional fallback env vars not set: " (str/join ", " (sort optional)))
          :fix   (str "These are in :fallback blocks and only needed if the primary provider fails.\n"
                      "  To enable: " (str/join ", " (map #(str "export " % "=\"...\"") (sort optional))))}])
      (when (seq settings)
        [{:id    :env-refs
          :level :warn
          :msg   (str "Optional env vars not set: " (str/join ", " (sort settings)))
          :fix   "Fine for a Redis without a password; export them if yours has one."}])
      (when (and (empty? required) (empty? optional) (empty? settings))
        [{:id    :env-refs
          :level :pass
          :msg   "All #env references resolved or have defaults"}])))))

(defn- read-tagged
  "`config-text` read with every tag kept as a tagged literal, or nil when it does not parse."
  [config-text]
  (try (edn/read-string {:default tagged-literal} config-text)
       (catch Exception _ nil)))

(defn secret-refs
  "Every #secret in `config-text`'s :active section, as {:source :name} plus
   :default? when the form gives one. A name that is itself a tag is skipped.
   Mirrors wagoe.config.secrets/secret-ref, which Babashka cannot load."
  [config-text]
  (let [tree   (read-tagged config-text)
        active (when (map? tree) (:active tree))]
    (for [x     (tree-seq (some-fn coll? tagged-literal?) #(if (tagged-literal? %) [(:form %)] (seq %)) active)
          :when (and (tagged-literal? x) (= 'secret (:tag x)))
          :let  [form (:form x)
                 [source n] (cond (map? form)    [(:source form :env) (:name form)]
                                  (vector? form) form
                                  :else          [:env form])]
          :when (or (string? n) (symbol? n))]
      {:source source :name (str n) :default? (and (map? form) (contains? form :default))})))

(defn check-secret-refs
  "#secret references without a :default that the :env or :file source does
   not have. Other sources cannot be asked from here. Names only, never values.
   The directory and blank rule mirror wagoe.config.secrets/default-sources."
  [config-text env-map]
  (let [dir     (or (get env-map "WAGOE_SECRETS_DIR") "/run/secrets")
        present (fn [{source :source n :name}]
                  (case source
                    :env  (not (str/blank? (get env-map n)))
                    ;; An unreadable file is missing to the app too.
                    :file (let [f (io/file dir n)]
                            (and (.isFile f) (try (not (str/blank? (slurp f))) (catch Exception _ false))))
                    true))
        missing (->> (secret-refs config-text) (remove :default?) (remove present)
                     (map #(str (name (:source %)) ":" (:name %))) distinct sort)]
    (if (seq missing)
      [{:id    :secret-refs
        :level :error
        :msg   (str "#secret references without defaults are missing: " (str/join ", " missing))
        :fix   (str "Export env: ones, put file: ones in " dir " (WAGOE_SECRETS_DIR), or give a default:\n"
                    "  #secret {:name \"NAME\" :default \"dev\"} — #or does not supply one.")}]
      [{:id    :secret-refs
        :level :pass
        :msg   "All #secret references resolve or have defaults"}])))

(defn plaintext-secrets
  "Paths in `config-text`'s :active section where a key that names a secret holds
   a literal string. #secret and #env read it from elsewhere, so they pass; #or too,
   unless `strict?`: then its literal fallback counts. Other tags (#merge) are walked into."
  [config-text strict?]
  (let [tree      (read-tagged config-text)
        skip-tag? (if strict? '#{env secret} '#{env secret or})
        secret?   #(and (keyword? %) (secret-keys/secret-key? %))
        walk      (fn walk [path under-secret? v]
                  (cond
                    (map? v)            (mapcat (fn [[k x]] (walk (conj path k) (secret? k) x)) v)
                    (coll? v)           (mapcat #(walk (conj path %1) under-secret? %2) (range) v)
                    (tagged-literal? v) (when-not (skip-tag? (:tag v))
                                          (walk path under-secret? (:form v)))
                    :else               (when (and under-secret? (string? v) (not (str/blank? v)))
                                          [path])))]
    (when (map? (:active tree)) (walk [] false (:active tree)))))

(defn check-plaintext-secrets
  "A literal password or key under :active fails outside the test profile, and in prod
   and acc an #or fallback to one too (BOU-942). Names the key, never the value."
  [config-text env-name]
  (let [found (when (not= "test" env-name)
                (plaintext-secrets config-text (contains? #{"prod" "acc"} env-name)))]
    (if (seq found)
      [{:id    :plaintext-secrets
        :level :error
        :msg   (str "Plaintext secrets in " env-name " config: " (str/join ", " (map pr-str found)))
        :fix   "Read each from the environment or a secrets file: #secret \"NAME\" or #env NAME."}]
      [{:id :plaintext-secrets :level :pass :msg "No plaintext secrets in config"}])))

(defn check-providers
  "Check that :provider values in the config are known/valid.
   Accepts parsed EDN config (the :active map).

   A pre-1.0 spelling is a warning, not an error — it still boots."
  [active-config]
  (let [findings (for [[config-key valid-set] known-providers
                       :let [value (get-in active-config [config-key :provider])
                             now   (get-in deprecated-providers [config-key value])]
                       :when (and value (not (contains? valid-set value)))]
                   (if (contains? valid-set now)
                     {:id    :providers
                      :level :warn
                      :msg   (str config-key " uses the old provider name " value)
                      :fix   (str "Rename it to " now " — " value
                                  " is accepted until 2.0 and no longer after")}
                     {:id    :providers
                      :level :error
                      :msg   (str config-key " has unknown provider " value)
                      :fix   (str "Valid providers: "
                                  (str/join ", " (sort (map name valid-set))))}))]
    (if (seq findings)
      (vec findings)
      [{:id    :providers
        :level :pass
        :msg   "All provider values are known"}])))

(def jwt-secret-min-length
  "Minimum JWT_SECRET length, mirroring the runtime guard in
   `wagoe.user.shell.jwt-secret/validate` (HMAC key strength)."
  32)

(def ^:private jwt-secret-fix
  ;; Long enough to be valid. The previous suggestion, "your-32-char-secret",
  ;; is 19 characters — the gate was handing out a value the runtime rejects.
  "export JWT_SECRET=\"$(openssl rand -base64 32)\"")

(defn- weak-secret
  "The error a set `secret` in `var-name` gets for what the runtime refuses at
   boot: under 32 characters, or an example value outside dev, test and local
   (BOU-1014). Nil when it would boot. `profile` names a config directory, so
   it is never an alias."
  [id var-name secret profile fix what]
  (cond
    (< (count secret) jwt-secret-min-length)
    {:id id :level :error :fix fix
     :msg (str var-name " is " (count secret) " characters; " what " requires at least "
               jwt-secret-min-length " and will refuse to start")}

    (and (not (#{"dev" "test" "local"} profile)) (secret-keys/placeholder-secret? secret))
    {:id id :level :error :fix fix
     :msg (str var-name " is an example value from the docs or a template; " what " will refuse to start")}))

(defn check-jwt-secret
  "Check that JWT_SECRET is set and long enough when the user module is active.

   Length matters: the runtime refuses to boot on a secret under
   `jwt-secret-min-length`, so a presence-only check passes configurations that
   fail at startup — a shorter secret got a green `bb doctor` and then died
   with `JWT_SECRET must be at least 32 characters` (BOU-250).

   `code-modules` are the modules the app enables in code, through
   :extra-modules — where a generated project enables user (BOU-591).
   Outside a dev-like `profile` an example value fails, as at runtime (BOU-1014)."
  ([active-config env-map] (check-jwt-secret active-config env-map #{}))
  ([active-config env-map code-modules] (check-jwt-secret active-config env-map code-modules "dev"))
  ([active-config env-map code-modules profile]
   (let [user-active? (some (fn [k]
                              (and (keyword? k)
                                   (str/starts-with? (name k) "user")
                                   (= (namespace k) "wagoe")))
                            (concat (keys active-config) code-modules))
         secret       (get env-map "JWT_SECRET")]
     (cond
       (not user-active?)
       [{:id :jwt-secret :level :pass :msg "User module not active, JWT_SECRET not required"}]

       (str/blank? secret)
       [{:id    :jwt-secret
         :level :error
         :msg   "JWT_SECRET not set (required by user module)"
         :fix   jwt-secret-fix}]

       :else
       [(or (weak-secret :jwt-secret "JWT_SECRET" secret profile jwt-secret-fix "the user module")
            {:id :jwt-secret :level :pass :msg "JWT_SECRET is set"})]))))

(defn check-rpc-service-key
  "When RPC_SERVICE_KEY is set, fail what a service refuses at boot: under 32
   characters, or outside a dev-like `profile` an example value (BOU-1014)."
  [env-map profile]
  (let [k (get env-map "RPC_SERVICE_KEY")]
    (when-not (str/blank? k)
      [(or (weak-secret :rpc-service-key "RPC_SERVICE_KEY" k profile
                        "export RPC_SERVICE_KEY=\"$(openssl rand -base64 32)\"" "a service")
           {:id :rpc-service-key :level :pass :msg "RPC_SERVICE_KEY is set"})])))

(defn check-csrf-secret
  "When CSRF is on, fail what boot refuses for its secret, CSRF_SECRET or else
   JWT_SECRET: under 32 characters, or outside a dev-like `profile` an example
   value (BOU-1021). A secret in the config itself is check-secret-refs' to judge."
  [active-config env-map profile]
  (let [csrf (get-in active-config [:wagoe/http :security :csrf])
        [var-name secret] (some (fn [v] (when-not (str/blank? (get env-map v)) [v (get env-map v)]))
                                ["CSRF_SECRET" "JWT_SECRET"])]
    (when (and (true? (:enabled? csrf)) (not (contains? csrf :secret)) secret)
      [(or (weak-secret :csrf-secret var-name secret profile
                        "export CSRF_SECRET=\"$(openssl rand -base64 32)\"" "CSRF protection")
           {:id :csrf-secret :level :pass :msg (str "CSRF secret (" var-name ") is set")})])))

(defn check-admin-parity
  "Check that admin entity config files exist in both dev and test."
  [dev-files test-files]
  (let [dev-names  (set (map #(.getName %) dev-files))
        test-names (set (map #(.getName %) test-files))
        dev-only   (set/difference dev-names test-names)
        test-only  (set/difference test-names dev-names)]
    (cond
      (and (empty? dev-only) (empty? test-only))
      [{:id :admin-parity :level :pass :msg "Admin entity files match between dev and test"}]

      :else
      (concat
       (when (seq dev-only)
         [{:id    :admin-parity
           :level :warn
           :msg   (str "Admin files in dev but not test: " (str/join ", " (sort dev-only)))
           :fix   "Copy missing admin entity EDN files to resources/conf/test/admin/"}])
       (when (seq test-only)
         [{:id    :admin-parity
           :level :warn
           :msg   (str "Admin files in test but not dev: " (str/join ", " (sort test-only)))
           :fix   "Copy missing admin entity EDN files to resources/conf/dev/admin/"}])))))

(defn check-prod-placeholders
  "Check for placeholder values in config text (only for prod/acc environments)."
  [config-text env-name]
  (if-not (contains? #{"prod" "acc"} env-name)
    [{:id :prod-placeholders :level :pass :msg "Placeholder check skipped (non-production env)"}]
    (let [patterns [#"company\.com" #"example\.com" #"TODO" #"CHANGEME" #"xxx" #"your-.*-here"]
          matches  (for [pat patterns
                         :let [found (re-find pat config-text)]
                         :when found]
                     (str found))]
      (if (seq matches)
        [{:id    :prod-placeholders
          :level :error
          :msg   (str "Placeholder values found in " env-name " config: " (str/join ", " matches))
          :fix   "Replace all placeholder values with real configuration"}]
        [{:id :prod-placeholders :level :pass :msg "No placeholder values found"}]))))

(def reset-endpoint-allowed-profiles
  "Profiles where :test/reset-endpoint-enabled? is allowed to be true.
   This flag exposes a DB-truncating HTTP endpoint and must never ship in prod/acc."
  #{"test" "dev"})

(defn check-reset-endpoint-flag
  "Check that :test/reset-endpoint-enabled? is not true outside of :test or :dev profiles.
   This flag exposes a destructive `/test/reset` endpoint and must never be enabled in
   prod/acc. Backs the runtime assertion in
   libs/platform/src/wagoe/platform/shell/system/wiring.clj/build-test-reset-routes.

   `parsed-config` is the full EDN config map (not just the :active section), since
   the flag lives at the top level of config.edn. `env-name` is the profile name
   string (e.g. \"prod\", \"acc\", \"test\", \"dev\")."
  [parsed-config env-name]
  (let [flag-value (get parsed-config :test/reset-endpoint-enabled?)
        allowed?   (contains? reset-endpoint-allowed-profiles env-name)]
    (cond
      (and (true? flag-value) (not allowed?))
      [{:id    :reset-endpoint-flag
        :level :error
        :msg   (str "[flag=:test/reset-endpoint-enabled?] must not be true in "
                    env-name " profile — this flag exposes a DB-truncating endpoint. "
                    "Allowed profiles: "
                    (str/join ", " (sort (map #(str ":" %) reset-endpoint-allowed-profiles))))
        :fix   (str "Remove :test/reset-endpoint-enabled? from resources/conf/"
                    env-name "/config.edn (or set it to false)")}]

      (true? flag-value)
      [{:id    :reset-endpoint-flag
        :level :pass
        :msg   (str ":test/reset-endpoint-enabled? enabled (allowed in " env-name " profile)")}]

      :else
      [{:id    :reset-endpoint-flag
        :level :pass
        :msg   ":test/reset-endpoint-enabled? not enabled"}])))

(defn check-rate-limit-cache
  "Rate limiting on with no :wagoe/cache active. The :prod boot refuses this and
   other profiles fall back to a per-process counter, as
   wagoe.platform.shell.system.wiring/security-config decides. `active` is the
   :active map with #env resolved: prod switches the limiter on by env var."
  [active env-name]
  (let [prod?  (= "prod" env-name)
        cache? (contains? active :wagoe/cache)]
    [(assoc
      (cond
        ;; Resolved from this shell's env, which need not be the deployment's.
        (not (get-in active [:wagoe/http :rate-limit :enabled?]))
        {:level :pass
         :msg   (str "Rate limiting is off with this shell's environment"
                     (when (and prod? (not cache?))
                       "; turning it on also needs :wagoe/cache active"))}

        ;; dev and test are single-node; the boot's fallback warning is enough.
        (#{"dev" "test"} env-name)
        {:level :pass :msg "Rate limiting is on (single-node profile)"}

        ;; Boot accepts it, but an in-process cache is the same per-replica count.
        (#{:memory :in-memory} (get-in active [:wagoe/cache :provider]))
        {:level :warn
         :msg   "Rate limiting is on with a :memory cache — each process counts on its own, so N replicas allow limit x N"
         :fix   "Set :wagoe/cache :provider :redis for a limit shared across replicas"}

        cache?
        {:level :pass :msg "Rate limiting is on, with :wagoe/cache active"}

        :else
        {:level (if prod? :error :warn)
         :msg   (str "Rate limiting is on but :wagoe/cache is not active — "
                     (if prod?
                       "the app will refuse to boot"
                       "each process counts on its own, so N replicas allow limit x N"))
         :fix   (str "Move :wagoe/cache from :inactive to :active in resources/conf/"
                     env-name "/config.edn and set REDIS_HOST, or set HTTP_RATE_LIMIT_ENABLED=false")})
      :id :rate-limit-cache)]))

(def ^:private relocated-namespaces
  "Namespaces that moved during the Phase-2 refactors (framework upgrade aid).
   Requiring the old name fails at compile; doctor points at the new home."
  {"wagoe.platform.shell.interfaces.http.tenant-middleware"
   "wagoe.tenant.shell.tenant-middleware"
   "wagoe.platform.shell.interfaces.http.membership-middleware"
   "wagoe.tenant.shell.membership-middleware"})

(defn check-upgrade-wiring
  "Framework-upgrade check over the app's own source text (BOU-204).

   An app that requires one of the namespaces BOU-198 moved out of platform
   fails at compile, and the compiler error names the namespace without saying
   where it went. This says where it went.

   It used to also warn when an app wired the tenant module without referencing
   `:wagoe/tenant-http-middleware`, which mounted tenant resolution silently
   nowhere. That hazard is gone: the tenant library emits the middleware from
   its own `ig-config` and contributes it to the HTTP handler, so an app cannot
   have one without the other (BOU-326).

   Nor does it check any more that the app requires a module-wiring namespace
   per active module. That was BOU-171/192/198's contract and BOU-326 replaced
   it: `system-config` loads a module's wiring when the config names the module,
   and an app that requires one statically is the thing
   `wagoe.main-test/the-app-config-requires-no-module-wiring` now forbids. A
   module whose library is genuinely absent throws
   `:wagoe/module-library-missing` at boot, naming the library and both ways
   out — a better answer than a warning, and one that cannot go stale."
  [src-text]
  (let [stale (filter #(str/includes? src-text %) (keys relocated-namespaces))]
    (if (seq stale)
      (mapv (fn [old-ns]
              {:id    :upgrade-wiring
               :level :error
               :msg   (str "Require of relocated namespace " old-ns " (moved in BOU-198)")
               :fix   (str "Require " (get relocated-namespaces old-ns) " instead")})
            stale)
      [{:id :upgrade-wiring :level :pass :msg "No stale framework wiring detected"}])))

;; =============================================================================
;; Shell: file loading
;; =============================================================================

(def ^:private i18n-fix
  (str "Add :wagoe/i18n {:catalogue-paths [\"wagoe/i18n/translations\"] :default-locale :en} "
       "to the profile's :active section (and your own catalogue path, when you have one)."))

(defn check-i18n-catalogue
  "Warn when the app's pages use `[:t ...]` markers, through the admin or its
   own source, while no :wagoe/i18n loads a catalogue: every marker then shows
   its key name, with nothing logged (BOU-1163). `code-modules` are the
   modules the app enables in code, which wire i18n with its default catalogue."
  [active code-modules src-text]
  (let [uses-markers? (or (contains? active :wagoe/admin)
                          (str/includes? (or src-text "") "[:t :"))
        i18n          (get active :wagoe/i18n)
        paths         (when (map? i18n)
                        (seq (or (:catalogue-paths i18n) (some-> (:catalogue-path i18n) vector))))]
    (cond
      (not uses-markers?)
      [{:id :i18n-catalogue :level :pass :msg "No translated UI, i18n not required"}]

      (and (nil? i18n) (not (contains? code-modules :wagoe/i18n)))
      [{:id :i18n-catalogue :level :warn
        :msg "The UI uses [:t] markers but :wagoe/i18n is not configured: pages show key names"
        :fix i18n-fix}]

      (and (some? i18n) (not paths))
      [{:id :i18n-catalogue :level :warn
        :msg ":wagoe/i18n names no catalogue path: pages show key names"
        :fix i18n-fix}]

      :else
      [{:id :i18n-catalogue :level :pass :msg "i18n loads a catalogue"}])))

(defn- root-dir [] (System/getProperty "user.dir"))

(defn- config-path [env]
  (str (root-dir) "/resources/conf/" env "/config.edn"))

(defn- load-raw-config
  "Slurp the raw config text for an environment."
  [env]
  (let [path (config-path env)
        f    (io/file path)]
    (when (.exists f)
      (slurp f))))

(def ^:private last-parse-error
  "Message from the most recent failed config parse, for check-config-loadable."
  (atom nil))

(defn- parse-config-minimal
  "Parse config.edn with a minimal reader that replaces Aero tags with placeholders.
   Given `env-map`, #env, #or and #boolean resolve against it the way Aero
   would instead. Returns the parsed EDN map."
  [config-text & [env-map]]
  (let [;; Custom readers that handle Aero tags by returning placeholder values
        readers (cond-> {'env      (fn [v] (str "ENV:" v))
                         'or       (fn [v] (if (vector? v) (last v) v))
                         'long     (fn [v] (if (number? v) v 0))
                         'double   (fn [v] (if (number? v) v 0.0))
                         'boolean  (fn [v] (boolean v))
                         'merge    (fn [v] (if (vector? v) (apply merge v) v))
                         'include  (fn [_v] {})
                         'str      (fn [v] (str v))
                         'join     (fn [v] (if (vector? v) (str/join v) (str v)))
                         'keyword  (fn [v] (keyword v))
                         'ref      (fn [v] v)
                         'ig/ref   (fn [v] v)
                         'profile  (fn [v] v)}
                  env-map (merge {'env     (fn [v] (get env-map (str v)))
                                  'or      (fn [v] (if (vector? v) (some identity v) v))
                                  'boolean (fn [v] (Boolean/parseBoolean (str v)))}))]
    (try
      ;; :default is why this table cannot rot. It listed twelve tags and not
      ;; #boolean, which acc/prod both use — so `bb doctor --env prod` reported
      ;; "config.edn could not be parsed" about a file Aero reads without
      ;; complaint, and the fix it printed was to repair syntax that was never
      ;; broken. CI only ever ran --env dev, which is why it went unseen.
      ;;
      ;; Aero has more tags than this knows and can gain more. An unknown one is
      ;; now its value rather than an exception: this parser exists to find the
      ;; :active keys, and approximating one tag beats refusing the file.
      (edn/read-string {:readers readers :default (fn [_tag v] v)} config-text)
      ;; Returns nil on failure; `check-config-loadable` turns that into a
      ;; reported error. It used to println a warning here and return nil,
      ;; which never reached the summary — so an unparseable config produced
      ;; "8 passed, 0 warnings, 0 errors" and exit 0, including under --ci.
      (catch Exception e
        (reset! last-parse-error (.getMessage e))
        nil))))

(defn- list-admin-files [env]
  (let [dir (io/file (root-dir) "resources" "conf" env "admin")]
    (when (.exists dir)
      (->> (.listFiles dir)
           (filter #(str/ends-with? (.getName %) ".edn"))
           vec))))

(defn code-enabled-modules
  "The modules the app under `dir` enables in code: the :extra-modules of its
   src/**/system_config.clj, read the way `wagoe add` reads them (BOU-573)."
  [dir]
  (let [src (io/file dir "src")]
    (set (for [f      (when (.isDirectory src) (file-seq src))
               :when  (= "system_config.clj" (.getName ^java.io.File f))
               [_ ks] (re-seq #":extra-modules\s+#\{([^}]*)\}" (slurp f))
               k      (re-seq #":[\w.-]+/[\w.-]+" ks)]
           (keyword (subs k 1))))))

(defn- load-app-source-text
  "Concatenated .clj source of the app's src/ and dev/ trees, plus platform's
   system wiring.clj when present (monorepo). Post BOU-171/192/198 the app owns
   its module-wiring requires, so wiring/upgrade checks must scan the app source
   — in a downstream project the monorepo wiring.clj path does not even exist."
  []
  (let [platform-wiring (io/file (root-dir) "libs/platform/src/wagoe/platform/shell/system/wiring.clj")
        clj-files (fn [dir]
                    (let [d (io/file (root-dir) dir)]
                      (when (.exists d)
                        (->> (file-seq d)
                             (filter #(and (.isFile %) (str/ends-with? (.getName %) ".clj")))))))]
    (->> (concat (when (.exists platform-wiring) [platform-wiring])
                 (clj-files "src")
                 (clj-files "dev"))
         (map slurp)
         (str/join "\n"))))

;; =============================================================================
;; Check orchestration
;; =============================================================================

(defn- extract-active-section
  "Extract the raw text of the :active block from config.edn using balanced brace matching.
   This avoids false positives from #env vars in :inactive blocks.
   Skips occurrences of :active inside ;; comments."
  [config-text]
  (let [lines (str/split-lines config-text)
        ;; Find the line with :active that is not inside a comment
        active-line-idx (first (keep-indexed
                                (fn [i line]
                                  (let [trimmed (str/trim line)]
                                    (when (and (not (str/starts-with? trimmed ";"))
                                               (str/includes? line ":active"))
                                      i)))
                                lines))]
    (if-not active-line-idx
      config-text
      ;; Walk forward from :active, counting braces to find the balanced {} block
      (let [text-from-active (str/join "\n" (subvec (vec lines) active-line-idx))
            open-idx         (str/index-of text-from-active "{")]
        (if-not open-idx
          config-text
          (loop [i     (inc open-idx)
                 depth 1]
            (cond
              (>= i (count text-from-active)) config-text ; unbalanced, fallback
              (zero? depth) (subs text-from-active 0 i)
              :else (let [c (nth text-from-active i)]
                      (recur (inc i)
                             (case c \{ (inc depth) \} (dec depth) depth))))))))))

(defn- check-config-loadable
  "The config must parse and contain a non-empty :active section.

   Without this, both failures were invisible: `parse-config-minimal` returns
   nil on a parse error and the caller does `(or (:active parsed) {})`, so a
   broken file and a misspelled `:active` key both collapse to an empty map.
   Every downstream check then finds nothing to complain about and reports a
   pass, while the application cannot boot at all — `bb doctor --ci`, a CI
   gate, exited 0 on a config that fails with `No active database configured`."
  [parsed]
  (cond
    (nil? parsed)
    [{:id :config-loadable :level :error
      :msg (str "config.edn could not be parsed"
                (when-let [e @last-parse-error] (str ": " e)))
      :fix "Fix the syntax — `clj-paren-repair resources/conf/<env>/config.edn` reports the position."}]

    (empty? (:active parsed))
    [{:id :config-loadable :level :error
      :msg "config.edn has no :active section, or it is empty"
      :fix "Every module the app needs is keyed under :active — check for a typo in the key itself."}]

    :else
    [{:id :config-loadable :level :pass
      :msg (str "config.edn parses, " (count (:active parsed)) " active key(s)")}]))

(defn run-checks
  "Run all doctor checks for a given environment.
   Returns a seq of check result maps."
  [env _opts]
  (let [config-text (load-raw-config env)
        env-map     (into {} (System/getenv))]
    (if-not config-text
      ;; A result rather than a println and an exit: `--edn` writes to a reader
      ;; that calls read-string, and a bare line of red text on stdout is not
      ;; something it can parse. The caller decides what a missing config is
      ;; worth — `bb doctor --ci` still exits 1 on it, because it is an error.
      [{:id    :config-loadable
        :level :error
        :msg   (str "Config file not found: " (config-path env))
        :fix   (str "Create " (config-path env) ", or pass --env <profile> for one that exists.")}]
      (let [parsed       (parse-config-minimal config-text)
            active       (or (:active parsed) {})
            ;; #env resolved, for the checks that depend on the deployed value.
            resolved     (or (:active (parse-config-minimal config-text env-map)) {})
            active-text  (extract-active-section config-text)
            src-text     (load-app-source-text)]
        (concat
         (check-config-loadable parsed)
         (check-env-refs active-text env-map (optional-env-refs active))
         (check-secret-refs config-text env-map)
         (check-plaintext-secrets config-text env)
         (check-providers active)
         (check-jwt-secret active env-map (code-enabled-modules (root-dir)) env)
         (check-rpc-service-key env-map env)
         (check-csrf-secret active env-map env)
         ;; It compares dev with test, so it says nothing about another
         ;; profile and named the wrong two under --env prod (BOU-597).
         (when (#{"dev" "test"} env)
           (check-admin-parity (or (list-admin-files "dev") [])
                               (or (list-admin-files "test") [])))
         (check-prod-placeholders config-text env)
         (check-reset-endpoint-flag (or parsed {}) env)
         (check-rate-limit-cache resolved env)
         (check-upgrade-wiring src-text)
         (check-i18n-catalogue active (code-enabled-modules (root-dir)) src-text))))))

;; =============================================================================
;; Output formatting
;; =============================================================================

;; =============================================================================
;; Argument parsing
;; =============================================================================

(defn- parse-args [args]
  (loop [[flag & more :as remaining] args
         opts {:env "dev" :ci false :all false}]
    (cond
      (empty? remaining) opts
      (or (= flag "--help") (= flag "-h")) (assoc opts :help true)
      (= flag "--ci")  (recur more (assoc opts :ci true))
      (= flag "--edn") (recur more (assoc opts :edn true))
      (= flag "--all") (recur more (assoc opts :all true))
      (= flag "--env") (recur (rest more) (assoc opts :env (first more)))
      :else (recur more opts))))

(defn- print-help []
  (println (bold "bb doctor") " — Validate Wagoe config for common mistakes")
  (println)
  (println "Usage:")
  (println "  bb doctor                  Check dev config")
  (println "  bb doctor --env prod       Check specific environment config")
  (println "  bb doctor --env all        Check all environment configs")
  (println "  bb doctor --all            Run both config + environment checks")
  (println "  bb doctor --ci             Exit non-zero on any error (CI mode)")
  (println)
  (println "Checks:")
  (println "  config-loadable     config.edn parses and has an :active section")
  (println "  env-refs            #env vars without #or defaults are set")
  (println "                      (an optional one, a Redis :password, only warns)")
  (println "  secret-refs         #secret names without a :default exist (env and file sources)")
  (println "  plaintext-secrets   No literal password, secret, token or key outside the test profile")
  (println "  providers           Provider values are recognized")
  (println "  jwt-secret          JWT_SECRET set when user module active (config or :extra-modules)")
  (println "  admin-parity        Admin entity files exist in both dev and test")
  (println "  prod-placeholders   No placeholder values in prod config")
  (println "  reset-endpoint-flag :test/reset-endpoint-enabled? only true in test/dev")
  (println "  rate-limit-cache    Rate limiting on only with :wagoe/cache active (prod refuses to boot)")
  (println "  upgrade-wiring      No stale pre-Phase-2 framework wiring (BOU-198/200)"))

;; =============================================================================
;; Main entry point
;; =============================================================================

(defn ci-hint
  "Said when errors were found and the exit code is still 0 (BOU-597)."
  [errors]
  (str errors " error" (when (not= errors 1) "s") " found, exit code 0. "
       "Pass --ci to exit non-zero on errors."))

(defn -main [& args]
  (let [opts (parse-args args)]
    (when (:help opts)
      (print-help)
      (System/exit 0))

    ;; When --all, run environment checks first (delegates to doctor:env)
    (when (:all opts)
      (println)
      (println (bold "Running environment checks..."))
      (let [cmd    (cond-> ["bb" "doctor:env"]
                     (:ci opts) (conj "--ci"))
            result (process/shell {:continue true} (str/join " " cmd))]
        (when (and (:ci opts) (not (zero? (:exit result))))
          (System/exit 1))
        (println)))

    (let [envs    (if (= (:env opts) "all")
                    (let [conf-dir (io/file (root-dir) "resources" "conf")]
                      (->> (.listFiles conf-dir)
                           (filter #(.isDirectory %))
                           (map #(.getName %))
                           sort))
                    [(:env opts)])
          all-summaries (mapv (fn [env]
                                (let [results (run-checks env opts)]
                                  (if (:edn opts)
                                    (do (report/print-edn :config results)
                                        (report/tally results))
                                    (report/print-results (str "Wagoe Config Doctor — " env)
                                                          results))))
                              envs)
          total-errors (reduce + (map :errors all-summaries))]
      (when (pos? total-errors)
        (if (:ci opts)
          (System/exit 1)
          (when-not (:edn opts)
            (println (ci-hint total-errors))))))))

;; Run when executed directly (not via bb.edn task)
(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
