(ns wagoe.e2e.html.admin-accessibility-test
  "The admin list, drawer, detail page and the access and workflow lists
   have no serious axe violations; a
   sort header is a column header with a button the keyboard sorts with; focus
   returns to the row after the drawer closes and stays on the control after a
   sort or page swap."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [com.blockether.spel.core :as spel]
            [com.blockether.spel.page :as page]
            [com.blockether.spel.locator :as loc]
            [wagoe.e2e.fixtures :as fx]
            [wagoe.e2e.helpers.admin :as admin]
            [wagoe.e2e.helpers.look :refer [goto! ok! overflow serious-violations speak-dutch!]])
  (:import (com.microsoft.playwright.options AriaRole)))

(use-fixtures :each fx/with-fresh-seed)

(defn- wait-for! [pg expr what]
  (let [r (fx/wait-for-js pg expr {:timeout 10000.0 :polling 50.0})]
    (when (map? r)
      (throw (ex-info (str "never true: " what) {:type :wagoe.e2e/timeout :expr expr})))))

(defn- active-id [pg]
  (page/evaluate pg "document.activeElement && document.activeElement.id"))

(defn- open-users! [pg path]
  (admin/login-as-admin! pg fx/*seed*)
  (page/navigate pg (admin/admin-url path))
  (page/wait-for-load-state pg))

(deftest ^:integration ^:e2e list-drawer-and-detail-pass-axe
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (doseq [scheme [:light :dark]]
      (page/emulate-media! pg {:color-scheme scheme})
      (page/navigate pg (admin/admin-url "/users?page-size=1"))
      (page/wait-for-load-state pg)
      (testing (str (name scheme) ": the list")
        (is (empty? (serious-violations pg))))
      (testing (str (name scheme) ": the drawer")
        (loc/click (page/locator pg "table.data-table tbody tr.clickable-row td.c-title a"))
        (wait-for! pg "!!document.querySelector('#record-drawer')" "drawer open")
        (is (empty? (serious-violations pg))))
      (testing (str (name scheme) ": the detail page")
        (page/navigate pg (admin/app-url (page/evaluate pg "document.querySelector('tr.clickable-row').dataset.href")))
        (page/wait-for-load-state pg)
        (is (empty? (serious-violations pg)))))))

(deftest ^:integration ^:e2e the-access-and-workflow-lists-pass-axe
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (doseq [scheme [:light :dark]
            [w h]  [[1280 800] [390 844]]
            path   ["/web/admin/groups" "/web/admin/roles" "/web/admin/permissions"
                    "/web/admin/access" "/web/audit" "/web/admin/workflows"
                    (str "/web/users/" (-> fx/*seed* :user :id) "/rights")]]
      (page/emulate-media! pg {:color-scheme scheme})
      (page/set-viewport-size! pg w h)
      (page/navigate pg (admin/app-url path))
      (page/wait-for-load-state pg)
      (testing (str (name scheme) " " w "px: " path)
        (is (empty? (serious-violations pg)))))
    (testing "the New group dialog"
      (page/navigate pg (admin/admin-url "/groups"))
      (page/wait-for-load-state pg)
      (loc/click (page/locator pg "button[data-modal-open='group-create-modal']"))
      (wait-for! pg "document.getElementById('group-create-modal').open" "dialog open")
      (is (empty? (serious-violations pg))))))

(deftest ^:integration ^:e2e sort-headers-are-column-headers-the-keyboard-sorts
  (spel/with-testing-page [pg]
    (open-users! pg "/users")
    (let [th     "table.data-table th.field-name"
          sort   (fn [] (page/evaluate pg (str "document.querySelector('" th "').getAttribute('aria-sort')")))
          button (page/locator pg (str th " .sort-button"))]
      (is (pos? (loc/count-elements (page/get-by-role pg AriaRole/COLUMNHEADER {:name "Name" :exact true}))))
      (is (pos? (loc/count-elements (page/get-by-role pg AriaRole/BUTTON {:name "Name" :exact true}))))
      (is (nil? (page/evaluate pg "document.querySelector('table.data-table th[role], table.data-table th[tabindex]')"))
          "no header overrides its role or takes focus itself")
      (doseq [expected ["ascending" "descending"]]
        (admin/await-htmx-ready! pg (str th " .sort-button"))
        (loc/focus button)
        (admin/after-table-swap! pg #(page/keyboard-press pg "Enter"))
        (is (= expected (sort)) "Enter sorts, and the header says how")
        (wait-for! pg "document.activeElement !== document.body" "focus back")
        (is (= "entity-table-container-sort-name" (active-id pg)))))))

(deftest ^:integration ^:e2e focus-stays-on-the-pager-after-a-page-swap
  (spel/with-testing-page [pg]
    (open-users! pg "/users?page-size=1")
    (testing "next, now disabled on the last page: the current page takes focus"
      (loc/focus (page/locator pg ".table-pagination [data-page='next']"))
      (admin/after-table-swap! pg #(page/keyboard-press pg "Enter"))
      (wait-for! pg "document.activeElement && document.activeElement.getAttribute('aria-current') === 'page'"
                 "focus on the current page")
      (is (= "entity-table-container-page-2" (active-id pg))))
    (testing "a page number keeps focus"
      (admin/await-htmx-ready! pg "#entity-table-container-page-1")
      (loc/focus (page/locator pg "#entity-table-container-page-1"))
      (admin/after-table-swap! pg #(page/keyboard-press pg "Enter"))
      (wait-for! pg "document.activeElement !== document.body" "focus back")
      (is (= "entity-table-container-page-1" (active-id pg)))
      (is (= "page" (page/evaluate pg "document.activeElement.getAttribute('aria-current')"))))))

(deftest ^:integration ^:e2e closing-the-drawer-returns-focus-to-its-row
  (spel/with-testing-page [pg]
    (open-users! pg "/users")
    (let [href       (page/evaluate pg "document.querySelectorAll('tr.clickable-row')[1].dataset.href")
          open!      (fn []
                       (loc/click (page/locator pg (str "tr.clickable-row[data-href='" href "'] td.c-title a")))
                       (wait-for! pg "!!document.querySelector('#record-drawer')" "drawer open"))
          focused    #(page/evaluate pg "document.activeElement && document.activeElement.dataset.href")
          closed?    "!document.querySelector('#record-drawer')"]
      (is (str/starts-with? href "/web/admin/users/"))
      (testing "Escape"
        (open!)
        ;; keyboard.js leaves Esc to a full-screen browser, which a headless
        ;; viewport the size of its screen looks like
        (page/evaluate pg "Object.defineProperty(window.screen, 'height', {get: () => 100000})")
        (page/keyboard-press pg "Escape")
        (wait-for! pg closed? "drawer closed")
        (is (= href (focused))))
      (testing "the close button"
        (open!)
        (loc/click (page/locator pg "#record-drawer .drawer-close"))
        (wait-for! pg closed? "drawer closed")
        (is (= href (focused)))))))

(defn- box [pg selector]
  (mapv #(Math/round (double %)) ((juxt :x :y :width :height) (loc/bounding-box (page/locator pg selector)))))

(defn- on-top? [pg selector]
  (page/evaluate pg (str "!!document.elementFromPoint(window.innerWidth / 2, 10).closest('" selector "')")))

(deftest ^:integration ^:e2e list-record-and-dashboard-fit-every-width
  ;; BOU-883: no page scrolls sideways on a phone, a tablet or a desktop
  (spel/with-testing-page [pg]
    (open-users! pg "/users")
    (let [record (page/evaluate pg "document.querySelector('tr.clickable-row').dataset.href")
          pages  [["the dashboard" (admin/admin-url "/")]
                  ["the list" (admin/admin-url "/users")]
                  ["a list with status tabs" (admin/admin-url "/tenants")]
                  ["the record" (admin/app-url record)]]]
      (is (some? record) "a record to open")
      (doseq [w [390 768 1440] [what path] pages]
        (page/set-viewport-size! pg w 844)
        (goto! pg path)
        (testing (str w "px: " what)
          (is (<= (overflow pg) 0))))
      (testing "the pages the other axe tests leave out pass it, light and dark"
        (page/set-viewport-size! pg 390 844)
        (doseq [scheme [:light :dark] [what path] (take 3 pages)]
          (page/emulate-media! pg {:color-scheme scheme})
          (goto! pg path)
          (testing (str (name scheme) ": " what)
            (is (empty? (serious-violations pg))))))
      (testing "the status tabs are there, their active one is what fell under 4.5:1"
        (goto! pg (admin/admin-url "/tenants"))
        (is (pos? (page/evaluate pg "document.querySelectorAll('.facet-tab.active').length")))))))

(deftest ^:integration ^:e2e on-a-phone-a-drawer-is-the-whole-screen
  ;; BOU-883: the page's entry animation held a fixed drawer inside the page,
  ;; and the card's checkbox cell took every tap on its title
  (spel/with-testing-page [pg]
    (open-users! pg "/users")
    (doseq [w [390 768]]
      (page/set-viewport-size! pg w 844)
      (goto! pg (admin/admin-url "/users"))
      (testing (str w "px: a tap on a card's title opens its record, full screen and on top")
        (loc/click (page/locator pg "tr.clickable-row >> nth=0 >> td.c-title"))
        (wait-for! pg "!!document.querySelector('#record-drawer')" "drawer open")
        (is (= [0 0 w 844] (box pg "#record-drawer")))
        (is (true? (on-top? pg "#record-drawer")) "not under the topbar"))
      (testing (str w "px: the filters, full screen")
        (goto! pg (admin/admin-url "/users"))
        (page/keyboard-press pg "f")
        ;; Past its slide-in
        (wait-for! pg "(() => { const d = document.querySelector('.filter-drawer');
                        return !!d && d.getAnimations({subtree: true}).every(a => a.playState !== 'running'); })()"
                   "filters open")
        (is (= [0 0 w 844] (box pg ".filter-drawer")))))
    (testing "on a desktop, beside the list, under the topbar"
      (page/set-viewport-size! pg 1440 844)
      (goto! pg (admin/admin-url "/users"))
      (loc/click (page/locator pg "tr.clickable-row >> nth=0 >> td.c-title a"))
      (wait-for! pg "!!document.querySelector('#record-drawer')" "drawer open")
      (let [[x y w] (box pg "#record-drawer")
            [_ ty _ th] (box pg ".admin-topbar")]
        (is (= 1440 (+ x w)) "against the right edge")
        (is (< 720 x) "beside the list, not over it")
        (is (= (+ ty th) y) "where the topbar ends, not inside the page")))))

(defn- default-stylesheet!
  "Swaps the admin's stylesheet for the three an app's own pages have, with the
   body class `page-layout` gives them."
  [pg]
  (ok! (page/evaluate pg "(async () => {
                            document.querySelectorAll('link[rel=stylesheet]').forEach(l => l.remove());
                            document.body.classList.add('wagoe-default');
                            for (const f of ['wagoe-tokens', 'app', 'daisy-admin']) await new Promise((ok, no) => {
                              const l = document.createElement('link');
                              l.rel = 'stylesheet'; l.href = '/css/' + f + '.css'; l.onload = () => ok(); l.onerror = no;
                              document.head.append(l); });
                            return null; })()")))

(deftest ^:integration ^:e2e help-text-and-backup-codes-pass-axe
  ;; BOU-1242, BOU-1243: 4.43:1 and 4.1:1 in the light theme. Our own pages only
  ;; have help text on a record form, which has its own colour; an app's page
  ;; shows both anywhere, with the admin's stylesheet or the default one.
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (doseq [stack [:admin :default], scheme [:light :dark]]
      (page/emulate-media! pg {:color-scheme scheme})
      (goto! pg (admin/app-url "/web/profile"))
      (when (= :default stack) (default-stylesheet! pg))
      (page/evaluate pg "[document.body, document.querySelector('.profile-card .card-body')].forEach((e, i) =>
                           e.insertAdjacentHTML('afterbegin', `<small class=\"help-text\" id=\"help-${i}\">Where this is read</small>
                             <div class=\"backup-code-item\"><span class=\"code-number\" id=\"help-number-${i}\">1.</span><code id=\"help-code-${i}\">N420-J5PL-0TT0</code></div>`))")
      (testing (str (name stack) " stylesheet, " (name scheme))
        (is (= 6 (loc/count-elements (page/locator pg "[id^='help-']"))))
        (is (empty? (filter #(str/includes? % "#help-") (serious-violations pg))))))))

(deftest ^:integration ^:e2e a-profile-card-heading-does-not-run-into-its-badge
  ;; BOU-1242: "Tweestapsverificatie" and "Niet ingeschakeld" on a phone
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg fx/*seed*)
    (doseq [dutch? [false true]]
      (when dutch? (speak-dutch! pg))
      (page/set-viewport-size! pg 390 844)
      (goto! pg (admin/app-url "/web/profile"))
      (ok! (page/wait-for-selector pg ".profile-card--mfa .mfa-status-badge"))
      (testing (if dutch? "Dutch" "English")
        ;; The words, not their boxes: they run out of those
        (is (= [] (page/evaluate pg "(() => {
                     const words = e => { const r = document.createRange(); r.selectNodeContents(e); return r.getBoundingClientRect(); };
                     const card = document.querySelector('.profile-card--mfa .card-header');
                     const a = words(card.querySelector('h2')), b = words(card.querySelector('.mfa-status-badge'));
                     const wrong = [];
                     if (a.right > b.left && b.right > a.left && a.bottom > b.top && b.bottom > a.top) wrong.push('overlap');
                     if (Math.max(a.right, b.right) > card.getBoundingClientRect().right) wrong.push('outside the card');
                     return wrong; })()")))))))
