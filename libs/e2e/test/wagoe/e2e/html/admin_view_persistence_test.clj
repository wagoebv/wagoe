(ns wagoe.e2e.html.admin-view-persistence-test
  "A list's columns are kept for the user, not the browser: `v` opens the view
   menu, a column switched off stays off once this browser has forgotten it
   (BOU-1177)."
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [com.blockether.spel.core :as spel]
            [com.blockether.spel.page :as page]
            [com.blockether.spel.locator :as loc]
            [wagoe.e2e.fixtures :as fx]
            [wagoe.e2e.helpers.admin :as admin]))

(use-fixtures :each fx/with-fresh-seed)

(def ^:private name-hidden?
  "getComputedStyle(document.querySelector('table.data-table th.field-name')).display === 'none'")

(defn- open-users! [pg]
  (page/navigate pg (admin/admin-url "/users"))
  (page/wait-for-load-state pg))

(deftest ^:integration ^:e2e a-hidden-column-stays-hidden-in-a-browser-that-forgot-it
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (open-users! pg)
    (is (false? (page/evaluate pg name-hidden?)) "Name shows to begin with")
    (loc/click (page/locator pg ".admin-topbar"))
    (page/keyboard-press pg "v")
    (is (true? (page/evaluate pg "document.querySelector('details.view-menu').open")) "v opens the view menu")
    (loc/click (page/locator pg "details.view-menu input[data-view='column'][value='name']"))
    (is (true? (page/evaluate pg name-hidden?)))
    ;; The save is a fetch: reload until the server answers with it, this
    ;; browser's own copy gone each time, as on another device
    (let [kept? (some (fn [_]
                        (page/evaluate pg "localStorage.clear()")
                        (open-users! pg)
                        (or (page/evaluate pg name-hidden?) (do (Thread/sleep 250) nil)))
                      (range 20))]
      (is (true? kept?) "the server's copy hides it"))))
