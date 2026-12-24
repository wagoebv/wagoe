(ns wagoe.tenant-isolation-sweep-test
  "Every route, job, event and file of the framework, tried by one tenant with
   and without the data of another (`wagoe.test.isolation`)."
  (:require [clojure.test :refer [deftest is]]
            [support.embedded-pg :as embedded-pg]
            [support.isolation-world :as world]
            [wagoe.test.isolation :as isolation]
            [wagoe.test.isolation.report :as report]))

(def ^:private covered
  "Routes that had a working request when this was written; fewer means the sweep went blind."
  145)

(defn- sweep [authorization]
  (let [pg (embedded-pg/start!)]
    (try
      (isolation/prove (world/options {:host "localhost" :port (embedded-pg/port pg) :user "postgres" :password "postgres"}
                                      authorization))
      (finally (embedded-pg/stop! pg)))))

(defn- blind-spots
  "What a sweep without leaks may still have missed."
  [{{:keys [work tables]} :unproven {:keys [proven]} :counts}]
  (cond-> (concat work tables) (< proven covered) (conj {:routes-proven proven})))

(deftest ^:security ^:integration one-tenant-cannot-tell-another-is-there
  (let [{:keys [leaks] :as result} (sweep :off)]
    (is (empty? leaks) (report/text result))
    (is (empty? (blind-spots result)))))

(deftest ^:security ^:integration nor-with-rights-enforced
  ;; As a new app starts: rights someone holds in their own tenant count for nothing here
  (let [{:keys [leaks] :as result} (sweep :enforce)]
    (is (empty? leaks) (report/text result))
    (is (empty? (blind-spots result)))))
