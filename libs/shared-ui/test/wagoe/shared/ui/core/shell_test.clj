(ns wagoe.shared.ui.core.shell-test
  (:require [wagoe.platform.core.http.nav :as nav]
            [wagoe.platform.core.http.pages :as pages]
            [wagoe.shared.ui.core.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]))

(defn- nodes [tree]
  (filter vector? (tree-seq coll? seq tree)))

(defn- tagged [tree tag]
  (filter #(= tag (first %)) (nodes tree)))

(def ^:private nav
  [{:label "Entities"
    :items [{:href "/web/admin/users" :label "Users" :icon :users :active? true}
            {:href "/web/admin/orders" :label "Orders"}]}
   {:items [{:href "/web/audit" :label "Audit"}]}])

(deftest ^:unit the-sidebar-renders-its-nav-data
  (let [sidebar (shell/sidebar nav)]
    (is (= :aside.admin-sidebar (first sidebar)))
    (testing "a heading per group that has a label"
      (is (= [[:h3 "Entities"]] (tagged sidebar :h3))))
    (testing "a list per group, an item per entry, in order"
      (is (= 2 (count (tagged sidebar :ul.entity-list))))
      (is (= ["/web/admin/users" "/web/admin/orders" "/web/audit"]
             (->> (tagged sidebar :li) (map #(:href (second (nth % 2))))))))
    (testing "only the active item is marked"
      (is (= ["active" nil nil] (map #(:class (second %)) (tagged sidebar :li)))))))

(deftest ^:unit the-shell-wraps-content-with-sidebar-and-topbar
  (let [page (shell/admin-shell [:p "Body"] {:nav nav :page-title "Users"
                                             :user {:display-name "Ada Lovelace"}})]
    (is (seq (tagged page :aside.admin-sidebar)))
    (is (= [[:h1 {:class "admin-topbar-title"} "Users"]] (tagged page :h1)))
    (is (= [:span {:aria-hidden "true"} "AL"] (last (first (tagged page :summary)))))
    (is (some #{[:p "Body"]} (nodes page)))))

(deftest ^:unit a-page-with-its-own-h1-has-one
  ;; BOU-1191: the topbar title steps aside for the page's heading
  (doseq [content [[:div [:h1 "Order 7"]]
                   [:div (list [:h1.page-title {:id "t"} "Order 7"])]
                   [:div [:span "First"] nil (for [n [7]] [:section (list [:h1#t "Order " n])])]]]
    (let [page (shell/admin-shell content {:nav nav :page-title "Orders"})]
      (is (= [[:p {:class "admin-topbar-title"} "Orders"]] (tagged page :p)))
      (is (not-any? #(= "admin-topbar-title" (:class (second %))) (tagged page :h1))
          "the page's own h1 is the one"))))

(deftest ^:unit only-an-h1-is-a-heading-of-its-own
  (doseq [content [[:div [:h2 "h1"]] [:h10 "No heading"] [:div {:data-tag [:h1]} "h1"] "h1" nil]]
    (is (= [[:h1 {:class "admin-topbar-title"} "Orders"]]
           (filterv #(= "admin-topbar-title" (:class (second %)))
                    (tagged (shell/admin-shell content {:nav nav :page-title "Orders"}) :h1)))
        (pr-str content))))

(def ^:private groups
  [{:id :user :label "Users" :icon :users
    :items [{:href "/web/admin/users" :label "Users" :access :admin}
            {:href "/web/audit" :label "Audit" :access :platform-admin}]}
   {:id :other :label "Other" :icon :folder
    :items [{:href "/web/admin/notes" :label "Notes" :access :admin}]}])

(deftest ^:unit a-module-group-is-a-collapsible-button-with-its-items
  (binding [nav/*nav* {:groups groups :uri "/web/admin/users/7"}]
    (let [sidebar      (shell/sidebar (shell/user-nav {:role :admin :tenant-id 1}))
          [user other] (tagged sidebar :div)
          toggle       #(first (tagged % :button.nav-module-toggle))]
      (testing "the current page's group starts open and marked; the others closed"
        (is (= "nav-module has-active" (:class (second user))))
        (is (= "navGroup('user', true)" (:x-data (second user))))
        (is (= "true" (:aria-expanded (second (toggle user)))))
        (is (= "false" (:aria-expanded (second (toggle other)))))
        (is (= "open" (:x-bind:aria-expanded (second (toggle other))))))
      (testing "the group is named on its button and atop its flyout, in full in the title"
        (is (some #{[:span.nav-text {:title "Users"} "Users"]} (nodes (toggle user))))
        (is (= [[:li.nav-flyout-title {:title "Other"} "Other"]] (tagged other :li.nav-flyout-title)))
        (is (= [{:title "Notes"} "Notes"] (rest (last (tagged other :span.nav-text)))) "and its items"))
      (testing "only what the user may open, the current page active"
        (is (= [["/web/admin/users" "active"] ["/web/admin/notes" nil]]
               (->> (tagged sidebar :li)
                    (map #(vector (:href (second (nth % 2))) (:class (second %)))))))))))

(deftest ^:unit the-shell-renders-the-request-navigation-unless-given-one
  (binding [nav/*nav* {:groups groups :uri "/"}]
    (is (seq (tagged (shell/admin-shell [:p] {:user {:role :admin}}) :button.nav-module-toggle)))
    (is (empty? (tagged (shell/admin-shell [:p] {:user {:role :admin} :nav nav})
                        :button.nav-module-toggle))))
  (testing "outside a request there is none"
    (is (nil? (shell/user-nav {:role :admin})))))

(deftest ^:unit the-user-menu-links-to-the-profile-when-mounted
  (let [profile-links #(->> (tagged (shell/admin-shell [:p] {:nav nav :user {:email "a@b.c"}}) :a)
                            (filter (comp #{"/web/profile"} :href second)))]
    (is (= 1 (count (profile-links))))
    (binding [pages/*mounted?* (complement #{"/web/profile"})]
      (is (empty? (profile-links))))))

(deftest ^:unit one-toggle-opens-and-closes-the-sidebar
  (let [page    (shell/admin-shell [:p] {:nav nav})
        toggles (tagged page :button.sidebar-toggle)
        attrs   (second (first toggles))]
    (is (= 1 (count toggles)) "in the topbar, at every width")
    (is (= "admin-sidebar" (:aria-controls attrs) (:id (second (first (tagged page :aside.admin-sidebar))))))
    (is (= [:t :admin/sidebar-toggle-button] (:aria-label attrs)))
    (is (= "$store.sidebar.expanded()" (:x-bind:aria-expanded attrs)))
    (testing "no pin, and hovering the sidebar does nothing"
      (is (empty? (tagged page :button.sidebar-pin)))
      (is (not-any? #(contains? (second %) (keyword "@mouseleave"))
                    (tagged page :aside.admin-sidebar))))))

(deftest ^:unit a-nav-item-shows-its-badge
  ;; BOU-1172: License injected counts by href in JS
  (let [badge-of (fn [nav href]
                   (->> (tagged (shell/sidebar nav) :a)
                        (filter #(= href (:href (second %))))
                        (mapcat #(tagged % :span.nav-badge))
                        (mapv last)))
        one      #(badge-of [{:items [(merge {:href "/web/x" :label "X"} %)]}] "/web/x")]
    (is (= ["3"] (one {:badge 3})))
    (is (= ["new"] (one {:badge "new"})))
    (is (= [[:t :billing/new]] (one {:badge [:t :billing/new]})) "a label is left for the translator")
    (testing "none, or an empty one, shows none"
      (is (= [] (one {})))
      (is (= [] (one {:badge ""})))
      (is (= [] (one {:badge (fn [_] 1)})) "a function for-user did not ask shows none, not its name"))
    (testing "from a module's contribution, through collect and for-user, asked for the user"
      (let [user   {:id 1 :role :admin}
            groups (nav/collect [{:billing {:label "Billing"
                                            :items [{:href "/web/billing" :label "Billing"
                                                     :badge (fn [u] (when (= 1 (:id u)) 4))}
                                                    {:href "/web/other" :label "Other"
                                                     :badge (fn [_] (throw (ex-info "down" {})))}]}}]
                                [] (constantly true))
            nav    (nav/for-user groups "/web" user)]
        (is (= ["4"] (badge-of nav "/web/billing")))
        (is (= [] (badge-of nav "/web/other")) "a function that fails shows none")))))

(deftest ^:unit a-live-count-badge-has-an-id-a-name-and-hides-at-zero
  ;; BOU-1160: License updated its alert count from its realtime client
  (let [badge (fn [b] (->> (tagged (shell/sidebar [{:id :x :label "X"
                                                    :items [{:href "/web/a" :label "A" :badge b}]}])
                                   :span.nav-badge)
                           first))
        live  (badge {:count 3 :id "alerts-count" :label "unacknowledged"})]
    (is (= "alerts-count" (:id (second live))))
    (is (not (:hidden (second live))))
    (is (= [:span.nav-badge-count "3"] (nth live 2)))
    (is (= [:span.sr-only " " "unacknowledged"] (nth live 3)) "read as \"3 unacknowledged\"")
    (testing "at zero it stays in the page, hidden, for the script to show again"
      (let [zero (badge {:count 0 :id "alerts-count"})]
        (is (true? (:hidden (second zero))))
        (is (= "alerts-count" (:id (second zero))) "the script still finds it")
        (is (= [:span.nav-badge-count "0"] (nth zero 2)))))
    (testing "a bare count: no id, no label"
      (is (= [:span.nav-badge {} [:span.nav-badge-count "2"] nil] (badge {:count 2}))))
    (testing "a zero no script can find shows none; a count as a string shows"
      (is (nil? (badge {:count 0})))
      (is (= [:span.nav-badge-count "3"] (nth (badge {:count "3" :id "c"}) 2))))
    (testing "a plain zero shows none"
      (is (nil? (badge 0))))
    (testing "a function of the user may return the map"
      (let [groups (nav/collect [{:alerts {:label "Alerts"
                                           :items [{:href "/web/alerts" :label "Alerts"
                                                    :badge (fn [_] {:count 2 :id "alerts-count"})}]}}]
                                [] (constantly true))
            b      (->> (tagged (shell/sidebar (nav/for-user groups "/web" {:id 1})) :span.nav-badge)
                        first)]
        (is (= "alerts-count" (:id (second b))))
        (is (= [:span.nav-badge-count "2"] (nth b 2)))))))

(deftest ^:unit a-shell-page-loads-its-own-assets-after-the-shells
  ;; BOU-1172: License rebuilt the page to add a stylesheet
  (let [assets (fn [opts]
                 (let [page (shell/shell-page "T" [:p "x"] opts)]
                   [(keep #(:href (second %)) (tagged page :link))
                    (keep #(:src (second %)) (tagged page :script))]))
        [css js] (assets {:css ["/css/license.css"] :js "/js/license.js"})
        [css0 js0] (assets {})]
    (is (= (conj (vec css0) "/css/license.css") (vec css)) "the shell's first, the page's after")
    (is (= (conj (vec js0) "/js/license.js") (vec js)) "one string is one path")
    (is (seq css0) "without its own, the shell's own")))

(deftest ^:unit a-shell-page-loads-the-modules-assets-before-its-own
  ;; BOU-1200: the admin's :css and :js on another module's page
  (binding [nav/*nav* {:groups [] :uri "/web/admin/workflows"
                       :assets {:css ["/css/app.css"] :js ["/js/app.js"]}}]
    (let [page (shell/shell-page "T" [:p "x"] {:css "/css/own.css" :js "/js/own.js"})
          css  (keep #(:href (second %)) (tagged page :link))
          js   (keep #(:src (second %)) (tagged page :script))]
      (is (= ["/css/app.css" "/css/own.css"] (take-last 2 css)))
      (is (= ["/js/app.js" "/js/own.js"] (take-last 2 js))))))

(deftest ^:unit the-sidebar-wears-the-apps-brand
  ;; BOU-886: the app's brand, which the platform binds per request
  (let [brand (fn [b & [opts]]
                (binding [nav/*nav* {:groups [] :uri "/" :brand b}]
                  (->> (tagged (shell/sidebar [] opts) :a)
                       (filter #(= "sidebar-brand" (:class (second %))))
                       first
                       pr-str)))]
    (is (str/includes? (brand nil) "\"wagoe\"") "Wagoe's, by default")
    (let [named (brand {:name "acme"})]
      (is (re-find #"sidebar-brand-monogram.*\"A\"" named) "its first letter as the mark")
      (is (str/includes? named "\"acme\""))
      (is (not (str/includes? named "\"wagoe\""))))
    (let [logo (brand {:name "Acme" :logo-url "/img/acme.svg"})]
      (is (str/includes? logo "/img/acme.svg"))
      (is (str/includes? logo ":alt \"Acme\"")))
    (is (str/includes? (brand {:logo-url "/img/acme.svg"} {:logo-url "/img/own.svg"}) "/img/own.svg")
        "a page's own :logo-url wins")
    (is (str/includes? (brand {:logo-url "/img/acme.svg"} {:logo-url " "}) "/img/acme.svg")
        "a blank one is none")
    (is (not (str/includes? (brand {:logo-url "javascript:alert(1)"}) "javascript"))
        "only an http(s) URL or a path on this site")
    (is (str/includes? (brand {:name "😀 Co"}) "\"😀\"") "an emoji mark stays whole")
    (is (str/includes? (brand {:logo-url "/img/acme.svg"}) ":admin/sidebar-dashboard")
        "a logo alone still names the link")))
