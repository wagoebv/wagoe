(ns wagoe.user.shell.user-tables
  "The user library's migration (BOU-611): it runs `initialize-user-schema!`,
   the definition boot uses, so `migrate up` and a first boot give the same
   tables, and a later migration can reference them."
  (:require [wagoe.platform.database :as db]
            [wagoe.user.shell.persistence :as persistence]))

(defn up
  "Migratus entry point."
  [config]
  (persistence/initialize-user-schema! (db/context-of (db/migration-connectable config))))

(defn unaccent-up
  "Migratus entry point for unaccent, run outside a transaction (BOU-1099)."
  [config]
  (persistence/create-unaccent! (db/context-of (db/migration-connectable config))))

(defn lower-case-emails-up
  "Migratus entry point for lower-cased emails (BOU-1064)."
  [config]
  (persistence/lower-case-emails! (db/context-of (db/migration-connectable config))))

(defn notifications-off-up
  "Nothing. It turned NULL notification flags into false, which silently
   switched them off for an app that reads unset as on (BOU-1221); the id
   stays, as main may have run it."
  [_config]
  nil)

(defn down
  "Nothing. The tables may predate this migration, created at boot and holding
   data, and the runner calls down to back out a failed up on MySQL and H2."
  [_config])
