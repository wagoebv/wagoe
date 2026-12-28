(ns support.password-hash
  "Tests hash passwords at bcrypt's lowest cost: at the real one, hashing took a
   fifth of the main suite (BOU-1276)."
  (:require [wagoe.user.shell.bcrypt :as bcrypt]))

(defonce ^{:doc "The work factor the application hashes with, read before `cheap!` changes it."}
  real-work-factor
  bcrypt/work-factor)

(defn cheap!
  "Kaocha pre-load hook, set in tests.edn: hash at work factor 4 from here on."
  [config]
  (alter-var-root #'bcrypt/work-factor (constantly 4))
  config)
