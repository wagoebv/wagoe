(ns wagoe.e2e.html.admin-users-test
  "E2E browser tests for the admin Users UI: list overview, search,
   detail/edit forms, field visibility, and access control."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.string :as str]
            [com.blockether.spel.core :as spel]
            [com.blockether.spel.page :as page]
            [com.blockether.spel.locator :as loc]
            [wagoe.e2e.fixtures :as fx]
            [wagoe.e2e.helpers.admin :as admin]))

(use-fixtures :each fx/with-fresh-seed)

;; ---------------------------------------------------------------------------
;; List overview
;; ---------------------------------------------------------------------------

(deftest ^:integration ^:e2e list-shows-data-table
  (testing "Admin users list page loads and shows table.data-table with expected columns"
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/admin-url "/users"))
      (page/wait-for-load-state pg)
      (is (loc/is-visible? (page/locator pg "table.data-table"))
          "table.data-table should be visible on users list page")
      (let [headers (admin/table-headers pg)]
        (is (some #(str/includes? % "email") headers)
            "Table should have an email column")
        (is (some #(str/includes? % "name") headers)
            "Table should have a name column")
        (is (some #(str/includes? % "administrator") headers)
            "Table should have the Administrator column (BOU-1003)")))))

(deftest ^:integration ^:e2e list-hides-sensitive-fields
  (testing "Sensitive fields (password-hash, mfa-secret) are not shown in the table"
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/admin-url "/users"))
      (page/wait-for-load-state pg)
      (let [headers (admin/table-headers pg)]
        (is (not (some #(str/includes? % "password") headers))
            "password-hash should not be a table column")
        (is (not (some #(str/includes? % "mfa-secret") headers))
            "mfa-secret should not be a table column")
        (is (not (some #(str/includes? % "backup") headers))
            "mfa-backup-codes should not be a table column")))))

(deftest ^:integration ^:e2e search-filters-by-email
  (testing "Search input filters the users table via HTMX"
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/admin-url "/users"))
      (page/wait-for-load-state pg)
      ;; Search for the admin email — should find exactly that user
      (admin/search! pg "admin@acme")
      (let [rows (admin/table-row-count pg)]
        (is (pos? rows) "Search for 'admin@acme' should return at least 1 row"))
      ;; Search for something that doesn't exist
      (admin/search! pg "nonexistent-user-xyz")
      (is (admin/has-empty-state? pg)
          "Search for nonexistent user should show empty state"))))

(deftest ^:integration ^:e2e search-htmx-no-full-reload
  (testing "Search triggers HTMX fragment update, not a full page reload"
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/admin-url "/users"))
      (page/wait-for-load-state pg)
      ;; Set a marker on the DOM that would be lost on full page reload
      (page/evaluate pg "document.body.setAttribute('data-e2e-marker', 'alive')")
      ;; Trigger search
      (admin/search! pg "admin")
      ;; The marker should still be present (no full reload happened)
      (let [marker (page/evaluate pg "document.body.getAttribute('data-e2e-marker')")]
        (is (= "alive" marker)
            "DOM marker should survive HTMX fragment update (no full page reload)")))))

(defn- column-texts
  "The text of `field`'s cell in every row, in order."
  [pg field]
  (page/evaluate pg (str "() => Array.from(document.querySelectorAll('table.data-table tbody td.field-"
                         field "')).map(td => td.innerText.trim())")))

(deftest ^:integration ^:e2e sort-header-pushes-the-list-url
  (testing "Sorting swaps the table and puts the sort in the address bar, which a reload keeps"
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/admin-url "/users?sort=email&dir=asc"))
      (page/wait-for-load-state pg)
      (let [asc (column-texts pg "email")]
        (is (< 1 (count asc)) "the seed has more than one user to sort")
        (admin/sort-by-column! pg "email")
        (let [url (page/url pg)]
          (is (str/includes? url "/web/admin/users?") url)
          (is (not (str/includes? url "/table")) "the page URL is pushed, not the fragment's")
          (is (str/includes? url "sort=email"))
          (is (str/includes? url "dir=desc")))
        (is (= (reverse asc) (column-texts pg "email")) "rows come back in the other order")
        (page/reload pg)
        (page/wait-for-load-state pg)
        (is (= (reverse asc) (column-texts pg "email")) "a reload is the same list")
        (is (str/includes? (page/evaluate pg "() => document.querySelector('th.field-email').className")
                           "sort-dir-desc"))))))

(deftest ^:integration ^:e2e search-pushes-the-list-url-and-count
  (testing "Searching keeps the sort, pushes the page URL and updates the toolbar count"
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/admin-url "/users?sort=email&dir=desc"))
      (page/wait-for-load-state pg)
      (admin/search! pg "admin@acme")
      (let [url  (page/url pg)
            rows (admin/table-row-count pg)]
        (is (str/includes? url "/web/admin/users?") url)
        (is (not (str/includes? url "/table")))
        (is (str/includes? url "search=admin%40acme"))
        (is (str/includes? url "dir=desc") "the sort survives the search")
        (is (= (str rows (if (= 1 rows) " record" " records"))
               (page/evaluate pg "() => document.getElementById('record-count-badge').innerText.trim()"))
            "the count follows the search"))
      (page/go-back pg)
      (page/wait-for-load-state pg)
      (is (not (str/includes? (page/url pg) "search=")) "back returns to the list before the search"))))

;; ---------------------------------------------------------------------------
;; Detail & edit
;; ---------------------------------------------------------------------------

(deftest ^:integration ^:e2e detail-shows-field-groups
  (testing "User detail page shows field groups 'identity' and 'access'"
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/admin-url (str "/users/" (-> fx/*seed* :admin :id))))
      (page/wait-for-load-state pg)
      (is (admin/field-group-visible? pg "identity")
          "Field group 'identity' (email, name) should be visible")
      (is (admin/field-group-visible? pg "access")
          "Field group 'access' (role, active) should be visible"))))

(deftest ^:integration ^:e2e detail-readonly-fields
  (testing "Readonly fields (id, created-at, updated-at) are not editable inputs in the form"
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/admin-url (str "/users/" (-> fx/*seed* :admin :id))))
      (page/wait-for-load-state pg)
      (is (loc/is-visible? (page/locator pg "form.entity-form"))
          "Entity form should be visible")
      (is (zero? (loc/count-elements (page/locator pg "form.entity-form input[name='id']")))
          "id should not be an editable input in the form")
      (is (zero? (loc/count-elements (page/locator pg "form.entity-form input[name='created-at']")))
          "created-at should not be an editable input in the form"))))

(deftest ^:integration ^:e2e edit-role-via-dropdown
  (testing "Changing the role dropdown and submitting updates the user's role"
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      ;; Navigate to the regular user's detail page (not admin, to safely change role)
      (page/navigate pg (admin/admin-url (str "/users/" (-> fx/*seed* :user :id))))
      (page/wait-for-load-state pg)
      ;; Promote the user: :admin is the one role left, and a platform admin sets it
      (loc/select-option (page/locator pg "select[name='role']") "admin")
      (admin/submit-entity-form! pg)
      (let [role-value (loc/input-value (page/locator pg "select[name='role']"))]
        (is (= "admin" role-value)
            "Role should be updated to 'admin' after form submission")))))

(deftest ^:integration ^:e2e edit-form-submit-preserves-values
  (testing "Editing a field and submitting preserves the new value on the re-rendered form"
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/admin-url (str "/users/" (-> fx/*seed* :user :id))))
      (page/wait-for-load-state pg)
      ;; Change the name to a new value
      (loc/fill (page/locator pg "input[name='name']") "Changed Name")
      (admin/submit-entity-form! pg)
      ;; After re-render, the name field should contain the new value
      (let [name-value (loc/input-value (page/locator pg "input[name='name']"))]
        (is (= "Changed Name" name-value)
            "Name should be preserved as 'Changed Name' after form submission")))))

(deftest ^:integration ^:e2e edit-success-shows-notification
  (testing "Successful edit shows a success toast"
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/admin-url (str "/users/" (-> fx/*seed* :user :id))))
      (page/wait-for-load-state pg)
      ;; Make a valid change — update the name
      (loc/fill (page/locator pg "input[name='name']") "Updated Test User")
      ;; Submit — the form uses hx-target="body" hx-swap="outerHTML" which
      ;; replaces the entire body, so wait for the toast to appear
      (loc/click (page/locator pg "form.entity-form button[type='submit']"))
      (page/wait-for-selector pg "#toasts .alert.alert-success" {:timeout 10000.0})
      (is (admin/flash-visible? pg :success)
          "Success toast should be visible after saving")
      (is (= "polite" (loc/get-attribute (page/locator pg "#toasts") "aria-live")))
      ;; It dismisses itself
      (page/wait-for-selector pg "#toasts .alert" {:state :detached :timeout 10000.0})
      (is (zero? (loc/count-elements (page/locator pg "#toasts .alert")))))))

(deftest ^:integration ^:e2e deprecated-admin-ux-apis-still-work
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (page/navigate pg (admin/admin-url "/users"))
    (page/wait-for-load-state pg)
    (testing "AdminUX.showToast puts a toast in the region"
      (is (true? (page/evaluate pg "window.AdminUX.showToast({type: 'success', message: 'Via the old API', duration: 0}).isConnected"))
          "returns the toast, as it did")
      (is (str/includes? (loc/text-content (page/locator pg "#toasts .alert.alert-success")) "Via the old API"))
      ;; Past the default 5 s
      (Thread/sleep 6000)
      (is (= 1 (loc/count-elements (page/locator pg "#toasts .alert.alert-success"))) "duration 0 stays"))
    (testing "a .flash-messages banner a swap brings in becomes a toast"
      (page/evaluate pg (str "(() => { const d = document.createElement('div');"
                             " d.innerHTML = '<div class=\"flash-messages\"><div class=\"alert alert-warning\">Old flash</div></div>';"
                             " document.body.appendChild(d);"
                             " document.dispatchEvent(new CustomEvent('htmx:afterSwap', {detail: {target: d}})); })()"))
      (page/wait-for-selector pg "#toasts .alert.alert-warning" {:timeout 10000.0})
      (is (str/includes? (loc/text-content (page/locator pg "#toasts .alert.alert-warning")) "Old flash")))
    (testing "AdminUX.showConfirmModal calls onConfirm on confirm only"
      (page/evaluate pg (str "window.AdminUX.showConfirmModal({title: 'Old confirm', confirmLabel: 'Go',"
                             " onConfirm: () => { window.confirmed = (window.confirmed || 0) + 1; }})"))
      (is (= "Old confirm"
             (page/evaluate pg (str "(() => { const d = document.querySelector('dialog[open][role=alertdialog]');"
                                    " return document.getElementById(d.getAttribute('aria-labelledby')).textContent; })()")))
          "named by its title")
      (loc/click (page/locator pg "dialog[open] button[value='cancel']"))
      ;; Closing is a task away; wait for the dialog to be gone
      (is (not (map? (fx/wait-for-js pg "!document.querySelector('dialog.modal:not([id])')" {:timeout 5000.0})))
          "removed on close")
      (is (nil? (page/evaluate pg "window.confirmed")))
      (page/evaluate pg "window.AdminUX.showConfirmModal({onConfirm: () => { window.confirmed = 1; }})")
      (loc/click (page/locator pg "dialog[open] button[value='confirm']"))
      (is (not (map? (fx/wait-for-js pg "window.confirmed === 1 && !document.querySelector('dialog.modal:not([id])')"
                                     {:timeout 5000.0})))
          "confirmed and removed"))
    (testing "hx-confirm on a delete asks in the dialog, with its data-confirm labels"
      (page/evaluate pg (str "(() => { const b = document.createElement('button');"
                             " b.id = 'old-delete'; b.textContent = 'x';"
                             " b.setAttribute('hx-delete', '/nowhere'); b.setAttribute('hx-confirm', 'Really?');"
                             " b.setAttribute('data-confirm-title', 'Old title');"
                             " document.body.appendChild(b); htmx.process(b); })()"))
      ;; Off-layout, so clicked from script
      (page/evaluate pg "document.getElementById('old-delete').click()")
      (is (= "Old title" (loc/text-content (page/locator pg "dialog[open] h3"))))
      (is (str/includes? (loc/text-content (page/locator pg "dialog[open] p")) "Really?"))
      (loc/click (page/locator pg "dialog[open] button[value='cancel']")))))

(deftest ^:integration ^:e2e timezone-is-picked-from-the-zones
  (testing "The timezone is a combobox over the IANA zones; the one picked is saved"
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/admin-url (str "/users/" (-> fx/*seed* :user :id))))
      (page/wait-for-load-state pg)
      ;; Preferences is optional, so folded away, on one line with the next empty groups
      (is (= 1 (loc/count-elements (page/locator pg ".folded-groups > details[data-group-id='preferences']"))))
      (loc/click (page/locator pg "details[data-group-id='preferences'] > summary"))
      (is (page/evaluate pg "(() => { const d = document.querySelector(\"details[data-group-id='preferences']\");
                               return d.open && d.offsetWidth === d.parentElement.clientWidth; })()")
          "opened, it takes the whole row")
      (let [input (page/locator pg "input[role='combobox']#timezone")]
        (loc/fill input "amsterdam")
        (page/wait-for-selector pg "#timezone-listbox li[data-value='Europe/Amsterdam']" {:timeout 10000.0})
        (loc/press input "ArrowDown")
        (loc/press input "Enter"))
      (is (= "Europe/Amsterdam" (loc/input-value (page/locator pg "input[name='timezone']"))))
      (admin/submit-entity-form! pg)
      (is (= "Europe/Amsterdam" (loc/input-value (page/locator pg "input[name='timezone']"))))
      (is (= "Europe/Amsterdam" (loc/input-value (page/locator pg "input#timezone")))))))

;; ---------------------------------------------------------------------------
;; Validation feedback
;; ---------------------------------------------------------------------------

(deftest ^:integration ^:e2e create-form-shows-server-validation-errors
  (testing "A password the server rejects produces a visible error on the form"
    ;; The server always rendered this error and returned it with a 400. htmx
    ;; does not swap 4xx by default, so it never reached the page: pressing
    ;; Create appeared to do nothing at all — no message, no change. The handler
    ;; test asserting that 400 passed throughout (BOU-381), which is exactly why
    ;; this one drives a browser and asserts on what a person can see.
    ;;
    ;; The email is deliberately well-formed. type="email" means a malformed one
    ;; never reaches the server at all — that path is the test below.
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/app-url "/web/users/new"))
      (page/wait-for-load-state pg)
      (loc/fill (page/locator pg "#name") "Lisa Hendriks")
      (loc/fill (page/locator pg "#email") "lisa.hendriks@meridian.dev")
      (loc/fill (page/locator pg "#password") "secret")
      (loc/click (page/locator pg "#create-user-form button[type='submit']"))
      (page/wait-for-selector pg "#create-user-form .validation-errors" {:timeout 10000.0})
      (let [shown (page/evaluate pg "() => Array.from(document.querySelectorAll('.validation-errors, .field-errors')).map(e => e.innerText).join('\\n')")]
        (is (str/includes? shown "At least 8 characters")
            "The password error the server rendered should be visible")
        ;; The requirements list took its cue from a nil violations argument and
        ;; ticked every rule as met, so a six-character password came back with a
        ;; green "At least 8 characters" beside the error saying it was not. The
        ;; box is blank after the swap, so the rules now carry no verdict at all
        ;; — a tick against a field the user has to fill in again is the bug in
        ;; either direction.
        (is (zero? (page/evaluate pg "() => document.querySelectorAll('.requirement-met').length"))
            "No requirement should be ticked as met above an empty password box")
        ;; The response is itself a #create-user-form, so the default innerHTML
        ;; swap nested one inside the other: two elements with the same id, which
        ;; breaks every later locator on this page. hx-swap="outerHTML" replaces
        ;; instead (BOU-381).
        (is (= 1 (page/evaluate pg "() => document.querySelectorAll('#create-user-form').length"))
            "exactly one create-user-form after the swap")))))

(deftest ^:integration ^:e2e create-form-reports-malformed-email
  (testing "A malformed email is reported by the browser rather than silently dropped"
    ;; No JavaScript of ours involved. htmx binds the form's submit event, and
    ;; native constraint validation runs before that event fires — so an invalid
    ;; type="email" blocks the submit, the browser reports it, and htmx never
    ;; runs at all.
    ;;
    ;; BOU-381 claimed this path was silent and added an htmx:validation:halted
    ;; listener to report it. That listener never fired, because htmx never gets
    ;; the event; removing it changed nothing. This test pins the behaviour that
    ;; is actually there.
    (spel/with-testing-page [pg]
      (admin/login-as-admin! pg fx/*seed*)
      (page/navigate pg (admin/app-url "/web/users/new"))
      (page/wait-for-load-state pg)
      (loc/fill (page/locator pg "#name") "Lisa Hendriks")
      (loc/fill (page/locator pg "#email") "not-an-email")
      (loc/fill (page/locator pg "#password") "Str0ng-Pass-2026")
      ;; Count requests rather than assert on the absence of a response: a
      ;; request that did go out would still be in flight at this point, so
      ;; "no errors on the page yet" would pass either way.
      (page/evaluate pg (str "() => { window.__htmxRequests = 0;"
                             " document.body.addEventListener('htmx:beforeRequest',"
                             " () => { window.__htmxRequests++; }); return null; }"))
      (loc/click (page/locator pg "#create-user-form button[type='submit']"))
      ;; Constraint validation focuses the offending field — the one observable
      ;; effect of the click, and what there is to wait for.
      (is (not (map? (fx/wait-for-js
                      pg
                      "document.activeElement && document.activeElement.id === 'email'"
                      {:timeout 5000.0 :polling 50.0})))
          "The browser should move focus to the invalid field")
      (is (false? (page/evaluate pg "() => document.querySelector('#email').validity.valid"))
          "The browser should consider the field invalid")
      (is (not (str/blank? (page/evaluate pg "() => document.querySelector('#email').validationMessage")))
          "and have a message to report")
      (is (zero? (page/evaluate pg "() => window.__htmxRequests"))
          "htmx should never have sent a request"))))

;; ---------------------------------------------------------------------------
;; Access control
;; ---------------------------------------------------------------------------

(deftest ^:integration ^:e2e unauthenticated-redirects-to-login
  (testing "Visiting admin without a session redirects to /web/login"
    (spel/with-testing-page [pg]
      (page/navigate pg (admin/admin-url "/users"))
      (page/wait-for-url pg #".*/web/login.*" {:timeout 10000.0})
      (is (str/includes? (page/url pg) "/web/login")
          "Unauthenticated user should be redirected to /web/login"))))

(deftest ^:integration ^:e2e regular-user-denied-admin
  (testing "Regular user cannot access admin UI"
    (spel/with-testing-page [pg]
      (admin/login-as-user! pg fx/*seed*)
      ;; Try to navigate to admin
      (page/navigate pg (admin/admin-url "/users"))
      (page/wait-for-load-state pg)
      ;; Should NOT see the admin data table — either 403 error page or redirect
      (let [has-table (pos? (loc/count-elements (page/locator pg "table.data-table")))]
        (is (not has-table)
            "Regular user should not see the admin data table")))))
