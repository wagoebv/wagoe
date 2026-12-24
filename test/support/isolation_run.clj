(ns support.isolation-run
  "Runs `prove` on the framework, from a REPL or `clojure -M -m support.isolation-run FILE [first] [enforce]`."
  (:require [clojure.pprint :as pprint]
            [support.embedded-pg :as embedded-pg]
            [support.isolation-world :as world]
            [wagoe.test.isolation :as isolation]))

(defn -main [file & more]
  (let [pg  (embedded-pg/start!)
        res (try (isolation/prove (assoc (world/options {:host "localhost" :port (embedded-pg/port pg) :user "postgres" :password "postgres"}
                                                              (when (some #{"enforce"} more) :enforce))
                                               :first-only? (some? (some #{"first"} more))))
                 (catch Throwable e {:failed (ex-message (or (ex-cause e) e)) :trace (take 12 (map str (.getStackTrace e)))}))]
    (spit file (with-out-str (binding [*print-length* 400] (pprint/pprint res))))
    (System/exit 0)))
