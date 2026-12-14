(ns wagoe.e2e.html.admin-saved-filters-test
  "A list's query is saved under a name, shows as a tab, and a digit opens it
   again (BOU-1178); shared, it shows for the tenant until unshared (BOU-1184)."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [com.blockether.spel.core :as spel]
            [com.blockether.spel.page :as page]
            [com.blockether.spel.locator :as loc]
            [wagoe.e2e.fixtures :as fx]
            [wagoe.e2e.helpers.admin :as admin]))

(use-fixtures :each fx/with-fresh-seed)

(defn- wait! [pg js]
  ;; wait-for-js answers a timeout with an anomaly rather than throwing
  (fx/wait-for-js pg js {:timeout 10000.0})
  (is (true? (page/evaluate pg js)) (str js " at " (page/evaluate pg "location.href"))))

(deftest ^:integration ^:e2e a-saved-filter-is-a-tab-a-digit-opens
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (page/navigate pg (admin/admin-url "/users"))
    (page/wait-for-load-state pg)
    (testing "the address bar's query is the one saved"
      (loc/fill (page/locator pg "input[name=search]") "admin")
      (wait! pg "location.search.includes('search=admin')")
      (loc/fill (page/locator pg ".saved-filter-save input[name=name]") "Admins")
      (loc/click (page/locator pg ".saved-filter-save button[type=submit]"))
      (wait! pg "!!document.querySelector('.saved-filters a[data-saved-filter=\"1\"]')")
      (is (= "Admins" (page/evaluate pg "document.querySelector('.saved-filters a[data-saved-filter=\"1\"]').textContent")))
      (is (= "true" (page/evaluate pg "document.querySelector('.saved-filters a[data-saved-filter=\"1\"]').getAttribute('aria-current')"))))
    (testing "kept on the server: All, then 1 opens it again"
      (page/navigate pg (admin/admin-url "/users"))
      (page/wait-for-load-state pg)
      (is (= "" (page/evaluate pg "location.search")))
      (loc/click (page/locator pg ".admin-topbar"))
      (page/keyboard-press pg "1")
      (wait! pg "location.search.includes('search=admin')")
      (page/wait-for-load-state pg)
      (wait! pg "document.querySelector('input[name=search]').value === 'admin'"))
    (testing "deleted, its tab is gone"
      (loc/click (page/locator pg ".saved-filter-action button[type=submit]"))
      (wait! pg "!document.querySelector('.saved-filters a[data-saved-filter]')"))
    (testing "shared, it is a shared tab; unshared, the admin's own again"
      (loc/fill (page/locator pg ".saved-filter-save input[name=name]") "Everyone's")
      (loc/check (page/locator pg ".saved-filter-save input[name=shared]"))
      (loc/click (page/locator pg ".saved-filter-save button[type=submit]"))
      (wait! pg "!!document.querySelector('.saved-filter-tab.shared a[data-saved-filter=\"1\"]')")
      (page/navigate pg (admin/admin-url "/users"))
      (page/wait-for-load-state pg)
      (loc/click (page/locator pg ".admin-topbar"))
      (page/keyboard-press pg "1")
      (wait! pg "location.search.includes('search=admin')")
      (page/wait-for-load-state pg)
      (loc/click (page/locator pg "form[action$='/saved-filters/unshare'] button[type=submit]"))
      (wait! pg "!document.querySelector('.saved-filter-tab.shared')")
      (is (= "Everyone's" (page/evaluate pg "document.querySelector('.saved-filters a[data-saved-filter=\"1\"]').textContent"))))))
