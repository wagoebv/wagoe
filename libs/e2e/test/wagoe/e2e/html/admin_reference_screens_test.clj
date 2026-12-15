(ns wagoe.e2e.html.admin-reference-screens-test
  "Renders the admin's reference screens (docs: guides/admin-design.adoc) to
   target/admin-screens, as HTML and a PNG each, so a change can be compared
   with them. CI uploads the folder."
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
  "Write the page as `<screen>.html` and `<screen>.png` once `selector` is on it.
   Returns the PNG bytes, or an anomaly map."
  [pg screen selector]
  (is (not (map? (page/wait-for-selector pg selector {:timeout 10000.0})))
      (str screen ": " selector " never appeared"))
  ;; Fades and slide-ins end before the picture; a paused one gets 2s
  (page/evaluate pg "Promise.race([
                       Promise.all(document.getAnimations()
                         .filter(a => a.timeline === document.timeline && a.effect.getComputedTiming().endTime !== Infinity)
                         .map(a => a.finished.catch(() => null))),
                       new Promise(r => setTimeout(r, 2000))]).then(() => null)")
  (spit (io/file out-dir (str screen ".html")) (page/content pg))
  (page/screenshot pg {:path (str out-dir "/" screen ".png") :full-page true}))

(deftest ^:integration ^:e2e the-reference-screens-render
  ;; A screen that fails to render must not leave last run's picture behind
  (run! #(io/delete-file % true) (reverse (file-seq (io/file out-dir))))
  (.mkdirs (io/file out-dir))
  (spel/with-testing-page [pg]
    (page/set-viewport-size! pg 1440 900)
    (admin/login-as-admin! pg fx/*seed*)
    (testing "dashboard"
      (is (bytes? (capture! pg "dashboard" ".dashboard-link")) "no screenshot"))
    (testing "list"
      (page/navigate pg (admin/admin-url "/users"))
      (page/wait-for-load-state pg)
      (is (bytes? (capture! pg "list" ".kbd-hints")) "no screenshot"))
    (testing "drawer"
      (loc/click (page/locator pg "table.data-table tbody tr.clickable-row:first-child td.c-title"))
      (is (bytes? (capture! pg "drawer" "#record-drawer")) "no screenshot"))
    (testing "record"
      (page/navigate pg (admin/admin-url (str "/users/" (-> fx/*seed* :user :id))))
      (page/wait-for-load-state pg)
      (is (bytes? (capture! pg "record" ".save-kbd")) "no screenshot"))
    (testing "record with children: an order and its lines, changed in place (BOU-1189)"
      (page/navigate pg (admin/admin-url "/e2e-orders/new"))
      (page/wait-for-load-state pg)
      (loc/fill (page/locator pg "input[name='number']") "ORD-1")
      (loc/fill (page/locator pg "form.entity-form .child-row [name$='.description']") "Hours")
      (admin/submit-entity-form! pg)
      (page/navigate pg (admin/admin-url "/e2e-orders"))
      (page/wait-for-load-state pg)
      (page/navigate pg (page/evaluate pg "() => document.querySelector(\"table tbody a[href*='/e2e-orders/']\").href"))
      (page/wait-for-load-state pg)
      (is (bytes? (capture! pg "record-children" ".related-records")) "no screenshot"))))
