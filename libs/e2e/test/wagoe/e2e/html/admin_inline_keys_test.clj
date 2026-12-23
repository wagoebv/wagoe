(ns wagoe.e2e.html.admin-inline-keys-test
  "A list cell is edited in place from the keyboard: `i` on the j/k row edits
   its first editable cell, Tab saves and moves on, Enter saves, an error stays
   in the cell with what was typed (BOU-1179)."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [com.blockether.spel.core :as spel]
            [com.blockether.spel.page :as page]
            [com.blockether.spel.locator :as loc]
            [wagoe.e2e.fixtures :as fx]
            [wagoe.e2e.helpers.admin :as admin]))

(use-fixtures :each fx/with-fresh-seed)

(defn- editing [field]
  (str "document.querySelector('tr.row-cursor td.field-" field " form.inline-edit-form')"))

(defn- wait-editing! [pg field]
  ;; wait-for-js answers a timeout with an anomaly rather than throwing
  (fx/wait-for-js pg (str "!!" (editing field)) {:timeout 10000.0})
  (is (some? (page/evaluate pg (editing field))) (str "editing " field))
  ;; and focused, so the next key reaches the editor
  (fx/wait-for-js pg (str "(" (editing field) " || {contains: () => false}).contains(document.activeElement)")
                  {:timeout 5000.0}))

(defn- shows?
  "Whether the cursor row's `field` comes to be a cell again, reading `text`
   when given. One check in the page: the refresh after a save swaps the rows,
   and for a moment none has the cursor (BOU-1238)."
  [pg field & [text]]
  (not (spel/anomaly?
        (fx/wait-for-js pg (str "((cell) => cell && !cell.querySelector('form.inline-edit-form')"
                                (when text (str " && cell.textContent.trim() === '" text "'"))
                                ")(document.querySelector('tr.row-cursor td.field-" field "'))")
                        {:timeout 10000.0}))))

(defn- idle!
  "Until no htmx request is in flight: a save refreshes the table, and an
   editor opened before that lands is swapped away."
  [pg]
  (fx/wait-for-js pg "!document.querySelector('.htmx-request')" {:timeout 10000.0}))

(defn- focused-in? [pg field]
  ;; htmx focuses an autofocus input as it settles, after the form is in
  (let [js (str "(" (editing field) " || {contains: () => false}).contains(document.activeElement)")]
    (fx/wait-for-js pg js {:timeout 5000.0})
    (page/evaluate pg js)))

(deftest ^:integration ^:e2e a-cell-is-edited-in-place-from-the-keyboard
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (page/navigate pg (admin/admin-url "/users"))
    (page/wait-for-load-state pg)
    (loc/click (page/locator pg ".admin-topbar"))
    (page/keyboard-press pg "j")
    (testing "i edits the row's first editable cell, the input focused"
      (page/keyboard-press pg "i")
      (wait-editing! pg "email")
      (is (true? (focused-in? pg "email"))))
    (testing "Tab saves it and edits the next one"
      (page/keyboard-press pg "Tab")
      (wait-editing! pg "name")
      (is (nil? (page/evaluate pg (editing "email"))) "the first is a cell again")
      (is (true? (focused-in? pg "name"))))
    (testing "Enter saves"
      (loc/fill (page/locator pg "tr.row-cursor td.field-name input[name=name]") "Renamed User")
      (page/keyboard-press pg "Enter")
      (is (shows? pg "name" "Renamed User")))
    (testing "Enter saves from a select"
      (idle! pg)
      (page/keyboard-press pg "i")
      (wait-editing! pg "email")
      (page/keyboard-press pg "Tab")
      (wait-editing! pg "name")
      (page/keyboard-press pg "Tab")
      (wait-editing! pg "role")
      (is (true? (focused-in? pg "role")))
      (page/keyboard-press pg "Enter")
      (is (shows? pg "role")))
    (testing "Tab on the last editable cell saves it and opens nothing"
      (idle! pg)
      (page/keyboard-press pg "i")
      (doseq [[from to] [["email" "name"] ["name" "role"] ["role" "active"]]]
        (wait-editing! pg from)
        (page/keyboard-press pg "Tab")
        (wait-editing! pg to))
      (page/keyboard-press pg "Tab")
      (idle! pg)
      (is (= 0 (page/evaluate pg "document.querySelectorAll('form.inline-edit-form').length"))))
    (testing "a refused save stays in the cell with what was typed, Tab moves nowhere"
      (idle! pg)
      (page/keyboard-press pg "i")
      (wait-editing! pg "email")
      (loc/fill (page/locator pg "tr.row-cursor td.field-email input[name=email]") "not-an-email")
      (page/keyboard-press pg "Tab")
      (is (not (spel/anomaly?
                (fx/wait-for-js pg "!!document.querySelector('tr.row-cursor td.field-email .inline-edit-error')" {:timeout 10000.0})))
          "the error shows")
      (idle! pg)
      (is (= "not-an-email" (page/evaluate pg (str (editing "email") ".querySelector('input[name=email]').value"))))
      (is (nil? (page/evaluate pg (editing "name"))) "the next cell is not opened"))))
