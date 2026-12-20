(ns wagoe.e2e.html.admin-shortcut-focus-test
  "The list's keys work wherever a click or a search left focus: ↓ from the
   search field onto the rows, Enter after a click on the theme toggle, j after
   ticking a row; an edit page leaves focus alone, so u works at once (BOU-1205)."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [com.blockether.spel.core :as spel]
            [com.blockether.spel.page :as page]
            [com.blockether.spel.locator :as loc]
            [wagoe.e2e.fixtures :as fx]
            [wagoe.e2e.helpers.admin :as admin]))

(use-fixtures :each fx/with-fresh-seed)

(defn- wait-for! [pg expr]
  ;; wait-for-js answers a timeout with an anomaly rather than throwing
  (fx/wait-for-js pg expr {:timeout 10000.0 :polling 50.0})
  (page/evaluate pg expr))

(defn- cursor-index [pg]
  (page/evaluate pg "Array.from(document.querySelectorAll('tr.clickable-row')).findIndex(r => r.classList.contains('row-cursor'))"))

(defn- open-users! [pg]
  (admin/login-as-admin! pg fx/*seed*)
  (page/navigate pg (admin/admin-url "/users"))
  (page/wait-for-load-state pg))

(deftest ^:integration ^:e2e down-from-the-search-field-lands-on-the-first-row
  (spel/with-testing-page [pg]
    (open-users! pg)
    (loc/click (page/locator pg "input[type=search], input[name=search]"))
    (page/keyboard-press pg "ArrowDown")
    (is (true? (wait-for! pg "document.activeElement === document.body")) "the field lets go")
    (is (= 0 (cursor-index pg)) "the cursor is on the first row")
    (page/keyboard-press pg "Enter")
    (is (true? (wait-for! pg "!!document.querySelector('#record-drawer')")) "Enter opens it")))

(deftest ^:integration ^:e2e enter-after-a-click-on-the-theme-toggle-opens-the-row
  (spel/with-testing-page [pg]
    (open-users! pg)
    (let [theme #(page/evaluate pg "document.documentElement.getAttribute('data-theme')")]
      (loc/click (page/locator pg ".admin-topbar [data-theme-toggle]"))
      (let [after-click (theme)]
        (page/keyboard-press pg "j")
        (page/keyboard-press pg "Enter")
        (is (true? (wait-for! pg "!!document.querySelector('#record-drawer')")) "the row opens")
        (is (= after-click (theme)) "the theme is not toggled again")))))

(deftest ^:integration ^:e2e j-moves-after-ticking-a-row
  (spel/with-testing-page [pg]
    (open-users! pg)
    (loc/click (page/locator pg "tr.clickable-row input[type=checkbox] >> nth=0"))
    (page/keyboard-press pg "j")
    (is (= 0 (cursor-index pg)))
    (page/keyboard-press pg "j")
    (is (= 1 (cursor-index pg)))))

(deftest ^:integration ^:e2e an-edit-page-leaves-focus-alone
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (page/navigate pg (admin/admin-url "/users"))
    (page/wait-for-load-state pg)
    (let [href (page/evaluate pg "document.querySelector('tr.clickable-row').dataset.href")]
      (page/navigate pg (admin/app-url href))
      (page/wait-for-load-state pg)
      (testing "no field has focus"
        (is (= "BODY" (page/evaluate pg "document.activeElement.tagName"))))
      (testing "u goes back to the list"
        (page/keyboard-press pg "u")
        (is (true? (wait-for! pg "location.pathname === '/web/admin/users'")))))))
