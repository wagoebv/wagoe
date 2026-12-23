(ns wagoe.e2e.html.web-session-ended-test
  "An htmx request after the session ended takes the browser to the login page
   and back to the page it was made on; the login page used to land inside the
   card or table (BOU-1242). A plain page keeps its query too (BOU-1243)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [com.blockether.spel.core :as spel]
            [com.blockether.spel.locator :as loc]
            [com.blockether.spel.page :as page]
            [wagoe.e2e.fixtures :as fx]
            [wagoe.e2e.helpers.admin :as admin]
            [wagoe.e2e.helpers.look :refer [goto! ok!]]))

(use-fixtures :each fx/with-fresh-seed)

(defn- sign-in! [pg]
  (ok! (loc/fill (page/locator pg "input[name='email']") (-> fx/*seed* :admin :email)))
  (ok! (loc/fill (page/locator pg "input[name='password']") (-> fx/*seed* :admin :password)))
  (ok! (loc/click (page/locator pg "form.form-card button[type='submit']"))))

(deftest ^:integration ^:e2e an-htmx-request-after-the-session-ended-goes-to-login-and-back
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (doseq [[what path act!]
            [["Edit on the profile page" "/web/profile"
              #(loc/click (page/locator pg "[hx-get='/web/profile/preferences/edit']"))]
             ["a sort in an admin list" "/web/admin/users?sort=email&dir=asc"
              #(loc/click (page/locator pg "table.data-table th.sortable-header.field-email .sort-button"))]
             ["a reload of a filtered list" "/web/admin/users?q=admin&page=1" #(page/reload pg)]]]
      (testing what
        (goto! pg (admin/app-url path))
        (.clearCookies (.context ^com.microsoft.playwright.Page pg))
        (ok! (act!))
        (ok! (page/wait-for-url pg #".*/web/login\?return-to=.*" {:timeout 10000.0}))
        (is (= 1 (loc/count-elements (page/locator pg "form.form-card"))))
        (is (zero? (loc/count-elements (page/locator pg ".admin-sidebar"))) "the login page alone")
        (sign-in! pg)
        (ok! (page/wait-for-url pg #"^(?!.*/web/login).*" {:timeout 10000.0}))
        (is (str/ends-with? (page/url pg) path))))))

(deftest ^:integration ^:e2e back-from-login-is-not-a-blank-page
  ;; The refresh asks for the page's own URL: a stored empty answer would be
  ;; what Back shows
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (goto! pg (admin/app-url "/web/admin/users?sort=email&dir=asc&page=1&page-size=20"))
    (.clearCookies (.context ^com.microsoft.playwright.Page pg))
    (page/evaluate pg "void htmx.trigger(document.body, 'entityUpdated')")
    (ok! (page/wait-for-url pg #".*/web/login\?return-to=.*" {:timeout 10000.0}))
    (page/go-back pg)
    (ok! (page/wait-for-load-state pg))
    (is (seq (str/trim (page/evaluate pg "document.body.innerText"))))))
