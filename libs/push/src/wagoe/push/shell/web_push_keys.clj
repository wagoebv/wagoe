(ns wagoe.push.shell.web-push-keys
  "Migratus entry points for a web device's subscription keys (BOU-1125)."
  (:require [wagoe.platform.database :as db]))

(defn up
  "Migratus entry point."
  [config]
  (let [ctx (db/context-of (db/migration-connectable config))]
    ;; No read first: H2 in PostgreSQL mode has no lower-case information_schema.
    (db/add-columns-if-not-exist! ctx :push_device_tokens
                                  [[:web_push_key "VARCHAR(128)"] [:web_push_auth "VARCHAR(64)"]] #{})))

(defn down
  "Migratus entry point."
  [config]
  (let [ctx (db/context-of (db/migration-connectable config))]
    (db/drop-column-if-exists! ctx :push_device_tokens :web_push_auth)
    (db/drop-column-if-exists! ctx :push_device_tokens :web_push_key)))
