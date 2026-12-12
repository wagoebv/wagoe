(ns wagoe.devtools.shell.module-wiring
  "Integrant wiring for devtools components an application opts into.

   Loaded by the app, not by platform: platform must not know the name of an
   optional library (BOU-131). A config that asks for `:wagoe/dev-error-enricher`
   is a config that has devtools on its classpath."
  (:require [clojure.tools.logging :as log]
            [integrant.core :as ig]
            [wagoe.devtools.core.error-classifier :as classifier]
            [wagoe.devtools.core.error-enricher :as enricher]
            [wagoe.devtools.shell.dashboard.pages.errors :as dashboard-errors]))

(defn error-enricher
  "A function from exception to `{:code :category :fix :help}`, or nil when the
   pipeline has nothing to say about it.

   This is what turns a 400 that reads \"Validation failed\" into one that names
   WGE-201 and the field to add. It also records the error for the dashboard,
   so the page shows what the API returned rather than a separate story.

   Returned as a plain fn: platform calls `(enrich ex)` and knows nothing about
   this namespace."
  []
  (fn [exception]
    (let [enriched (enricher/enrich (classifier/classify exception))]
      (when (:code enriched)
        (dashboard-errors/record-error!
         {:code         (:code enriched)
          :message      (or (:message enriched) (ex-message exception))
          :category     (:category enriched)
          :timestamp-ms (System/currentTimeMillis)
          :source       :http})
        ;; Nils dropped: this map goes into a response body, and `:fix null`
        ;; reads as "there is a fix and we lost it" rather than "there is none".
        (into {} (remove (comp nil? val))
              {:code     (:code enriched)
               :category (:category enriched)
               :fix      (get-in enriched [:fix :label])
               ;; :help, not :docs-url — the value is `bb guide error <code>`,
               ;; a command, and a consumer that treats a *-url as an href
               ;; would build a broken link out of it.
               :help     (:docs-url enriched)})))))

(defn warn-unknown-icon
  "A tap> listener: shared-ui taps an unknown icon key, since its core cannot
   log, and this turns it into a warning (BOU-1164)."
  [v]
  (when-let [k (and (map? v) (:wagoe/unknown-icon v))]
    (log/warnf "Unknown icon %s renders nothing; closest: %s" k (:closest v))))

;; The listener rides on this key because every dev config has it.
(defmethod ig/init-key :wagoe/dev-error-enricher
  [_ _config]
  (add-tap #'warn-unknown-icon)
  (error-enricher))

(defmethod ig/halt-key! :wagoe/dev-error-enricher
  [_ _enricher]
  (remove-tap #'warn-unknown-icon)
  nil)

;; =============================================================================
;; Module graph
;; =============================================================================

(defn- dashboard-config
  "The dev dashboard, wired to the running system.

   `:wagoe/dashboard {:port 9999}` in a config produced nothing at all: no
   assembler claimed the key, so it was neither built nor complained about.
   This repository worked only because its own `system_config.clj` assembled
   the component by hand, which a generated project has no reason to do
   (BOU-477).

   `:ig-config-fn` is deliberately absent: the config editor rebuilds with
   the prep fn the application gave `integrant.repl/set-prep!`."
  [settings profile]
  ;; Required here, not at the top: it starts a Jetty of its own, and a project
  ;; that wants only the error enricher should not pay for loading it.
  (require 'wagoe.devtools.shell.dashboard.server)
  {:components
   {:wagoe/dashboard (merge {:port 9999}
                            settings
                            {:profile      profile
                             :http-handler (ig/ref :wagoe/http-handler)
                             :http-server  (ig/ref :wagoe/http-server)
                             :db-context   (ig/ref :wagoe/db-context)
                             :router       (ig/ref :wagoe/router)
                             :logging      (ig/ref :wagoe/logging)})}})

(defn ig-config
  "This module's Integrant entries, for `wagoe.platform.shell.system.config`.

   Two keys, so it dispatches on `:module-key`: the HTTP error enricher, which
   makes an error over HTTP answer with its WGE code and the fix instead of
   \"Validation failed\", and the dev dashboard.

   Both are dev-only. devtools lives in the `:repl` alias, so a project running
   `clojure -M:run` against the dev config has the keys and not the library —
   the assembler treats them as optional and skips them rather than failing the
   boot. That the library is absent in production is not a guard, though, so
   the profile check is platform's — see `modules/dev-only-modules`, which can
   refuse the key whether or not this namespace ever loads."
  [settings {:keys [module-key config]}]
  (if (= :wagoe/dashboard module-key)
    (dashboard-config settings (:wagoe/profile config))
    {:components {:wagoe/dev-error-enricher settings}
     :http       {:error-enricher (ig/ref :wagoe/dev-error-enricher)}}))
