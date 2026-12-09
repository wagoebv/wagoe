(ns wagoe.e2e.html.admin-reference-screens-test
  "Renders the admin's reference screens (docs: guides/admin-design.adoc) to
   target/admin-screens, as HTML and a PNG each, so a PR can be compared with
   them. CI uploads the folder."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [com.blockether.spel.core :as spel]
            [com.blockether.spel.page :as page]
            [com.blockether.spel.locator :as loc]
            [wagoe.e2e.fixtures :as fx]
            [wagoe.e2e.helpers.admin :as admin]))

(use-fixtures :each fx/with-fresh-seed)

(def ^:private out-dir "target/admin-screens")

(defn- capture!
  "Write the page as `<screen>.html` and `<screen>.png` once `selector` is on it."
  [pg screen selector]
  (let [r (fx/wait-for-js pg (str "!!document.querySelector(" (pr-str selector) ")")
                          {:timeout 10000.0 :polling 50.0})]
    (is (not (map? r)) (str screen ": " selector " never appeared")))
  ;; Fades and slide-ins end before the picture
  (page/evaluate pg "Promise.all(document.getAnimations()
                       .filter(a => a.timeline === document.timeline && a.effect.getComputedTiming().endTime !== Infinity)
                       .map(a => a.finished.catch(() => null)))")
  (spit (io/file out-dir (str screen ".html")) (page/content pg))
  (page/screenshot pg {:path (str out-dir "/" screen ".png") :full-page true}))

(deftest ^:integration ^:e2e the-reference-screens-render
  (.mkdirs (io/file out-dir))
  (spel/with-testing-page [pg]
    (page/set-viewport-size! pg 1440 900)
    (admin/login-as-admin! pg fx/*seed*)
    (testing "dashboard"
      (capture! pg "dashboard" ".dashboard-link"))
    (testing "list"
      (page/navigate pg (admin/admin-url "/users"))
      (page/wait-for-load-state pg)
      (capture! pg "list" ".kbd-hints"))
    (testing "drawer"
      (loc/click (page/locator pg "table.data-table tbody tr.clickable-row:first-child td.c-title"))
      (capture! pg "drawer" "#record-drawer"))
    (testing "record"
      (page/navigate pg (admin/admin-url (str "/users/" (-> fx/*seed* :user :id))))
      (page/wait-for-load-state pg)
      (capture! pg "record" ".save-kbd"))
    (is (= #{"dashboard" "list" "drawer" "record"}
           (set (keep #(second (re-matches #"(.+)\.png" (.getName ^java.io.File %)))
                      (.listFiles (io/file out-dir)))))
        "a PNG per screen")))
