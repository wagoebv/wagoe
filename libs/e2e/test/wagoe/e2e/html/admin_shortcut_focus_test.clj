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

(deftest ^:integration ^:e2e down-from-the-search-field-starts-over-at-the-top
  (spel/with-testing-page [pg]
    (open-users! pg)
    (page/keyboard-press pg "j")
    (page/keyboard-press pg "j")
    (is (= 1 (cursor-index pg)))
    (loc/focus (page/locator pg "input.search-input"))
    (page/keyboard-press pg "ArrowDown")
    (is (= 0 (cursor-index pg)))))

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

(deftest ^:integration ^:e2e enter-in-the-search-field-puts-the-cursor-on-a-row
  (spel/with-testing-page [pg]
    (open-users! pg)
    (testing "after a search, with no cursor yet: the first row"
      (admin/search! pg "@")
      (page/keyboard-press pg "Enter")
      (is (true? (wait-for! pg "document.activeElement === document.body")))
      (is (= 0 (cursor-index pg))))
    (testing "with a cursor: it stays where it was"
      (page/keyboard-press pg "j")
      (is (= 1 (cursor-index pg)))
      (loc/focus (page/locator pg "input.search-input"))
      (page/keyboard-press pg "Enter")
      (is (= 1 (cursor-index pg))))))

(deftest ^:integration ^:e2e a-key-typed-in-a-text-field-stays-there
  (spel/with-testing-page [pg]
    (open-users! pg)
    (loc/focus (page/locator pg "input.search-input"))
    (page/keyboard-press pg "j")
    (is (= "j" (loc/input-value (page/locator pg "input.search-input"))))
    (is (= -1 (cursor-index pg)) "j is a letter here, not a key")))

(deftest ^:integration ^:e2e a-button-reached-with-tab-keeps-its-enter
  (spel/with-testing-page [pg]
    (open-users! pg)
    (let [theme  #(page/evaluate pg "document.documentElement.getAttribute('data-theme')")
          toggle (page/locator pg ".admin-topbar [data-theme-toggle]")]
      (page/keyboard-press pg "j")
      (loc/click toggle)
      (page/keyboard-press pg "Tab")
      (loc/focus toggle)
      (let [before (theme)]
        (is (= 0 (cursor-index pg)) "a row Enter could open")
        (page/keyboard-press pg "Enter")
        (is (true? (wait-for! pg (str "document.documentElement.getAttribute('data-theme') !== '" before "'")))
            "Enter toggles the theme")
        (is (false? (page/evaluate pg "!!document.querySelector('#record-drawer')")) "and opens no row")))))

(deftest ^:integration ^:e2e a-new-form-focuses-its-first-field
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (page/navigate pg (admin/admin-url "/e2e-products/new"))
    (page/wait-for-load-state pg)
    (is (true? (wait-for! pg (str "document.activeElement === Array.from(document.querySelectorAll("
                                  "'form.entity-form input:not([type=hidden]):not([type=submit]):not([type=button]):not([readonly]):not([disabled]),"
                                  " form.entity-form select:not([disabled]), form.entity-form textarea:not([readonly]):not([disabled])'))"
                                  ".filter(el => el.offsetParent !== null)[0]"))))))

(deftest ^:integration ^:e2e an-edit-page-with-an-error-focuses-that-field
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (page/navigate pg (admin/admin-url (str "/tenants/" (-> fx/*seed* :tenant :id))))
    (page/wait-for-load-state pg)
    ;; Past the browser's own `required`, so the server refuses it
    (page/evaluate pg "document.querySelector(\"input[name='name']\").removeAttribute('required')")
    (loc/fill (page/locator pg "input[name='name']") "")
    (admin/submit-entity-form! pg)
    (is (true? (wait-for! pg "document.activeElement && document.activeElement.name === 'name' && document.activeElement.getAttribute('aria-invalid') === 'true'")))))

(deftest ^:integration ^:e2e an-inline-checkbox-keeps-its-keys
  (spel/with-testing-page [pg]
    (open-users! pg)
    (page/keyboard-press pg "j")
    (page/keyboard-press pg "i")
    (doseq [field ["email" "name" "role"]]
      (wait-for! pg (str "(document.querySelector('tr.row-cursor td.field-" field " form.inline-edit-form')"
                         " || {contains: () => false}).contains(document.activeElement)"))
      (page/keyboard-press pg "Tab"))
    (is (true? (wait-for! pg "document.activeElement && document.activeElement.type === 'checkbox' && !!document.activeElement.closest('form.inline-edit-form')"))
        (str "focus in the cell's checkbox, not " (page/evaluate pg "document.activeElement.outerHTML.slice(0, 120)")))
    (page/keyboard-press pg "j")
    (is (= 0 (cursor-index pg)) "j is not a key inside the cell editor")
    (page/keyboard-press pg "Enter")
    (is (true? (wait-for! pg "!document.querySelector('form.inline-edit-form')")) "the cell is saved")
    ;; A drawer would come by request, after the save: give it time to show
    (fx/wait-for-js pg "!!document.querySelector('#record-drawer')" {:timeout 3000.0 :polling 50.0})
    (is (false? (page/evaluate pg "!!document.querySelector('#record-drawer')")) "no row opens")))

(deftest ^:integration ^:e2e enter-on-a-clicked-control-with-no-cursor-keeps-its-meaning
  (spel/with-testing-page [pg]
    (open-users! pg)
    (let [open? #(page/evaluate pg "document.querySelector('details.view-menu').open")]
      (loc/click (page/locator pg "details.view-menu > summary"))
      (is (true? (open?)))
      (page/keyboard-press pg "Enter")
      (is (false? (open?)) "Enter closes it again, as a click would"))))

(deftest ^:integration ^:e2e down-in-a-search-with-no-results-stays-in-the-field
  (spel/with-testing-page [pg]
    (open-users! pg)
    (admin/search! pg "no-such-user-anywhere")
    (page/keyboard-press pg "ArrowDown")
    (is (true? (page/evaluate pg "document.activeElement.matches('input.search-input')")))))

(deftest ^:integration ^:e2e the-hints-say-esc-while-a-field-has-focus
  ;; BOU-1206: typing turns the keys off, and the hints line says so
  (spel/with-testing-page [pg]
    (open-users! pg)
    (let [shown? (fn [want]
                   ;; keyboard.js marks <html> just after the focus event
                   (fx/wait-for-js pg (str "document.documentElement.hasAttribute('data-keys-paused') === " want)
                                   {:timeout 3000.0 :polling 50.0})
                   (loc/is-visible? (page/locator pg ".kbd-hints .kbd-paused")))]
      (is (false? (shown? false)) "hidden while the keys work")
      (loc/focus (page/locator pg "input.search-input"))
      (is (true? (shown? true)) "shown while the search field has focus")
      (page/keyboard-press pg "Escape")
      (is (false? (shown? false)) "hidden again once Esc leaves the field")
      (loc/click (page/locator pg "tr.clickable-row input[type=checkbox] >> nth=0"))
      ;; keyboard.js marks a tick after focus moves: let it run first
      (page/evaluate pg "new Promise(r => setTimeout(r, 50))")
      (is (false? (shown? false)) "a ticked checkbox leaves the keys on")
      (page/keyboard-press pg "j")
      (page/keyboard-press pg "i")
      (is (true? (shown? true)) "shown in the inline editor, which owns its keys")
      ;; Not full screen, where keyboard.js leaves Esc to the browser; a
      ;; headless viewport the size of its screen looks like one
      (page/evaluate pg "Object.defineProperty(window.screen, 'height', {get: () => 100000})")
      (page/keyboard-press pg "Escape")
      (is (false? (shown? false)) "one Esc cancels the edit, a row still ticked"))))
