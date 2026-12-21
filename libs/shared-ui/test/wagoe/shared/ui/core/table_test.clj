(ns wagoe.shared.ui.core.table-test
  (:require [wagoe.core.utils.text :as text]
            [wagoe.shared.ui.core.icons :as icons]
            [wagoe.shared.ui.core.table :as table-ui]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest ^:unit sortable-th-direction-toggle-test
  (testing "active asc sort toggles to desc and renders ascending icon"
    (let [th (table-ui/sortable-th {:label "Email"
                                    :field :email
                                    :current-sort :email
                                    :current-dir :asc
                                    :base-url "/web/admin/users/table"
                                    :page-size 20
                                    :hx-target "#entity-table-container"
                                    :hx-push-url? true})
          attrs (get-in th [2 1])]
      (is (str/includes? (:hx-get attrs) "sort=email"))
      (is (str/includes? (:hx-get attrs) "dir=desc"))
      (is (str/includes? (:hx-push-url attrs) "dir=desc"))
      (is (= "ascending" (get-in th [1 :aria-sort])))
      (is (= [:span.sort-icon {:aria-hidden "true"} "↑"] (last (last th))))))

  (testing "active desc sort toggles to asc and renders descending icon"
    (let [th (table-ui/sortable-th {:label "Email"
                                    :field :email
                                    :current-sort :email
                                    :current-dir :desc
                                    :base-url "/web/admin/users/table"
                                    :page-size 20
                                    :hx-target "#entity-table-container"
                                    :hx-push-url? true})
          attrs (get-in th [2 1])]
      (is (str/includes? (:hx-get attrs) "sort=email"))
      (is (str/includes? (:hx-get attrs) "dir=asc"))
      (is (str/includes? (:hx-push-url attrs) "dir=asc"))
      (is (= "descending" (get-in th [1 :aria-sort])))
      (is (= [:span.sort-icon {:aria-hidden "true"} "↓"] (last (last th))))))

  (testing "a sort without a direction is ascending (?sort=email, BOU-1174)"
    (let [th (table-ui/sortable-th {:label "Email"
                                    :field :email
                                    :current-sort :email
                                    :current-dir nil
                                    :base-url "/web/admin/users/table"
                                    :page-size 20})]
      (is (str/includes? (get-in th [2 1 :hx-get]) "dir=desc"))
      (is (= "ascending" (get-in th [1 :aria-sort])))
      (is (str/includes? (get-in th [1 :class]) "sort-dir-asc")))))

(deftest ^:unit sortable-th-is-a-header-holding-a-button-test
  ;; A role on the th hid it as a column header, and Enter did not sort
  (let [th     (table-ui/sortable-th {:label "Email" :field :email :base-url "/t"
                                      :page-size 20 :hx-target "#users"})
        button (get th 2)]
    (is (= :th (first th)))
    (is (not-any? #(contains? (second th) %) [:role :tabindex :hx-get]))
    (is (nil? (get-in th [1 :aria-sort])) "not sorted by this column")
    (is (= :button (first button)))
    (is (= "button" (get-in button [1 :type])))
    (is (= "users-sort-email" (get-in button [1 :id])) "htmx refocuses it by id")
    (is (nil? (get-in (table-ui/sortable-th {:label "E" :field :email :base-url "/t" :hx-target "closest div"})
                      [2 1 :id]))
        "no id from a target that is not one")))

(deftest ^:unit pagination-controls-keep-focus-test
  (let [pager   (table-ui/pagination {:table-query {:page 2 :page-size 10} :total-count 50
                                      :base-url "/t" :hx-target "#users"})
        buttons (filter #(and (vector? %) (keyword? (first %)) (str/starts-with? (name (first %)) "button"))
                        (tree-seq #(or (vector? %) (seq? %)) seq pager))
        current (first (filter #(= "page" (get-in % [1 :aria-current])) buttons))]
    (testing "each control has an id htmx can refocus after the swap"
      (is (= (count buttons) (count (set (keep #(get-in % [1 :id]) buttons)))))
      (is (some #(= "users-page-next" (get-in % [1 :id])) buttons)))
    (testing "the current page can take focus"
      (is (= "users-page-2" (get-in current [1 :id])))
      (is (not (get-in current [1 :disabled]))))))

(deftest ^:unit table-controls-replace-their-target-test
  ;; The handlers behind these return the element carrying the target id, so
  ;; an innerHTML swap nested a duplicate on every click (BOU-386).
  (let [th    (table-ui/sortable-th {:label "Email" :field :email :base-url "/t"
                                     :page-size 20 :hx-target "#entity-table-container"})
        pager (table-ui/pagination {:table-query {:page 2 :page-size 10} :total-count 50
                                    :base-url "/t" :hx-target "#entity-table-container"})
        requesting (filter #(and (vector? %) (map? (second %)) (:hx-get (second %)))
                           (tree-seq #(or (vector? %) (seq? %)) seq [th pager]))]
    (is (< 3 (count requesting)))
    (is (every? #(= "outerHTML" (:hx-swap (second %))) requesting))))

(deftest ^:unit table-controls-hx-swap-option-test
  ;; For a handler that returns only the target's contents.
  (let [th    (table-ui/sortable-th {:label "Email" :field :email :base-url "/t" :page-size 20
                                     :hx-target "#t" :hx-swap "innerHTML"})
        pager (table-ui/pagination {:table-query {:page 2 :page-size 10} :total-count 50
                                    :base-url "/t" :hx-target "#t" :hx-swap "innerHTML"})
        requesting (filter #(and (vector? %) (map? (second %)) (:hx-get (second %)))
                           (tree-seq #(or (vector? %) (seq? %)) seq [th pager]))]
    (is (< 3 (count requesting)))
    (is (every? #(= "innerHTML" (:hx-swap (second %))) requesting))))

(deftest ^:unit filter-specs-survive-sort-and-paging-test
  (let [filters {:status {:op :eq :value "paid"}
                 :kind   {:op :in :values ["a" "b c"]}
                 :role   "admin"}
        th      (table-ui/sortable-th {:label "Email" :field :email :base-url "/t"
                                       :page 1 :page-size 20 :hx-target "#t"
                                       :extra-params filters})
        url     (get-in th [2 1 :hx-get])]
    (testing "a spec map goes back in the filter bar's format, URL-encoded"
      (is (str/includes? url "filters%5Bstatus%5D%5Bop%5D=eq"))
      (is (str/includes? url "filters%5Bstatus%5D%5Bvalue%5D=paid"))
      (is (str/includes? url "filters%5Bkind%5D%5Bvalues%5D%5B%5D=a&filters%5Bkind%5D%5Bvalues%5D%5B%5D=b+c"))
      (is (str/includes? url "role=admin"))
      (is (not (str/includes? url "%7B")) "no printed map"))
    (testing "search is kept"
      (is (str/includes? (table-ui/encode-query-params
                          (table-ui/table-query->params {:page 2 :page-size 20 :search "a&b"}))
                         "search=a%26b")))))

;; ---------------------------------------------------------------------------
;; Data table
;; ---------------------------------------------------------------------------

(defn- requesting-elements [hiccup]
  (filter #(and (vector? %) (map? (second %)) (:hx-get (second %)))
          (tree-seq #(or (vector? %) (seq? %)) seq hiccup)))

(defn- tagged [tag hiccup]
  (filter #(and (vector? %) (= tag (first %))) (tree-seq coll? seq hiccup)))

(deftest ^:unit parse-table-params-test
  (testing "the table state, typed"
    (is (= {:sort :email :dir :desc :page 3 :page-size 50 :search "ann"}
           (table-ui/parse-table-params {"sort" "email" "dir" "desc" "page" "3"
                                         "page-size" "50" "search" "ann"}))))
  (testing "a sort without a dir is ascending; a dir without a sort is kept"
    (is (= {:sort :name :dir :asc} (table-ui/parse-table-params {"sort" "name"})))
    (is (= {:dir :desc} (table-ui/parse-table-params {"dir" "desc"}))))
  (testing "keyword keys and sort-dir are accepted"
    (is (= {:sort :name :dir :asc}
           (table-ui/parse-table-params {:sort "name" :sort-dir "asc"}))))
  (testing "what is missing or invalid is left out"
    (is (= {} (table-ui/parse-table-params {"sort" "" "dir" "sideways" "page" "0"
                                            "page-size" "x" "search" "  "})))
    (is (= {} (table-ui/parse-table-params {"page" "-2" "search" ["a" "b"]}))))
  (testing "a sort outside :sortable is dropped, a page size above the cap clamped"
    (is (= {:page-size 100}
           (table-ui/parse-table-params {"sort" "password_hash" "page-size" "100000"}
                                        {:sortable #{:email} :max-page-size 100}))))
  (testing "filters in the filters[f][part] format, blank ones dropped"
    (is (= {:filters {:status {:op :eq :value "paid"}
                      :kind   {:op :in :values ["a" "b"]}
                      :total  {:op :between :min "1" :max "9"}}}
           (table-ui/parse-table-params
            {"filters[status][op]"     "eq"
             "filters[status][value]"  "paid"
             "filters[kind][op]"       "in"
             "filters[kind][values][]" ["a" "b"]
             "filters[total][op]"      "between"
             "filters[total][min]"     "1"
             "filters[total][max]"     "9"
             "filters[name][op]"       "contains"
             "filters[name][value]"    ""
             "unrelated"               "x"})))))

(deftest ^:unit parse-filter-params-keeps-blank-test
  (is (= {:name {:op :contains :value ""}}
         (table-ui/parse-filter-params {"filters[name][op]" "contains" "filters[name][value]" ""}))))

(deftest ^:unit parse-filter-params-defaults-op-test
  ;; A filter-row input sends only the value
  (is (= {:status {:op :eq :value "paid"}}
         (table-ui/parse-filter-params {"filters[status][value]" "paid"}))))

(deftest ^:unit is-empty-filters-survive-the-round-trip-test
  (let [filters {:deleted-at {:op :is-null}}]
    (is (= {:filters filters}
           (table-ui/parse-table-params
            (into {} (for [kv (str/split (second (str/split (table-ui/list-url "/o" {} filters) #"\?")) #"&")
                           :let [[k v] (map #(java.net.URLDecoder/decode ^String % "UTF-8")
                                            (str/split kv #"=" 2))]]
                       [k v])))))))

(deftest ^:unit list-url-round-trips-test
  (let [tq      {:sort :email :dir :desc :page 2 :page-size 20 :search "a b"}
        filters {:status {:op :eq :value "paid"}}
        url     (table-ui/list-url "/orders" tq filters)
        params  (into {} (for [kv (str/split (second (str/split url #"\?")) #"&")
                               :let [[k v] (map #(java.net.URLDecoder/decode ^String % "UTF-8")
                                                (str/split kv #"="))]]
                           [k v]))]
    (is (str/starts-with? url "/orders?"))
    (is (= (assoc tq :filters filters) (table-ui/parse-table-params params)))
    (is (= "/orders" (table-ui/list-url "/orders" {} nil)) "the default view is the bare path")))

(deftest ^:unit filter-input-test
  (testing "a text input re-queries as the user types and pushes the URL"
    (let [[tag attrs] (table-ui/filter-input {:name "search" :value "ann" :url "/orders?sort=id"
                                              :hx-target "#orders"})]
      (is (= :input tag))
      (is (= "ann" (:value attrs)))
      (is (= "/orders?sort=id" (:hx-get attrs)))
      (is (= "true" (:hx-push-url attrs)))
      (is (= "#orders" (:hx-target attrs)))
      (is (= "outerHTML" (:hx-swap attrs)))
      (is (str/includes? (:hx-trigger attrs) "delay:300ms"))))
  (testing "with :options a select, the current value selected"
    (let [select (table-ui/filter-input {:name "status" :value "paid" :url "/o" :hx-target "#o"
                                         :options [["open" "Open"] ["paid" "Paid"]]})]
      (is (= :select (first select)))
      (is (= "change" (get-in select [1 :hx-trigger])))
      (is (= ["paid"] (map #(get-in % [1 :value])
                           (filter #(get-in % [1 :selected]) (tagged :option select)))))))
  (testing ":attrs win"
    (is (= "text" (get-in (table-ui/filter-input {:name "q" :url "/o" :attrs {:type "text"}})
                          [1 :type])))))

(deftest ^:unit a-url-sort-without-a-direction-renders-ascending
  ;; ?sort=number parses without :dir; the table used to answer 500 (BOU-1174)
  (let [table (table-ui/data-table
               {:url         "/orders"
                :hx-target   "#orders"
                :table-query (table-ui/parse-table-params {"sort" "number"})
                :columns     [{:field :number :label "Number"}]
                :rows        []})
        th    (first (tagged :th (first (tagged :tr table))))]
    (is (= "ascending" (get-in th [1 :aria-sort])))
    (is (str/includes? (get-in th [2 1 :hx-get]) "dir=desc"))))

(deftest ^:unit data-table-test
  (let [table (table-ui/data-table
               {:url         "/orders"
                :hx-target   "#orders"
                :table-query {:sort :number :dir :asc :page 1 :page-size 20 :search "x"}
                :filters     {:status {:op :eq :value "paid"}}
                :columns     [{:field :number :label "Number"}
                              {:field :status :label "Status" :sortable? false
                               :filter {:options [["paid" "Paid"]]}}
                              {:field :customer :label "Customer" :class "text-right"
                               :filter {:placeholder "Name"}}]
                :head-before [[:th "select"]]
                :head-after  [nil [:th "actions"]]
                :rows        [[:tr [:td "1"]] [:tr [:td "2"]]]})
        [header-row filter-row] (tagged :tr table)
        ths (fn [row] (tagged :th row))]
    (testing "sortable headers push the list URL, keeping filters and search"
      (let [th  (first (filter #(get-in % [2 1 :hx-get]) (ths header-row)))
            url (get-in th [2 1 :hx-get])]
        (is (str/starts-with? url "/orders?"))
        (is (str/includes? url "dir=desc"))
        (is (str/includes? url "search=x"))
        (is (str/includes? url "filters%5Bstatus%5D%5Bvalue%5D=paid"))
        (is (= url (get-in th [2 1 :hx-push-url])))
        (is (str/includes? (get-in th [1 :class]) "field-number"))
        (is (= "ascending" (get-in th [1 :aria-sort])))))
    (testing "a column can opt out of sorting and carry a class"
      (is (= ["field-status"] (keep #(when-not (str/includes? (str (get-in % [1 :class])) "sortable-header")
                                       (get-in % [1 :class]))
                                    (rest (butlast (ths header-row))))))
      (is (some #(str/ends-with? (str (get-in % [1 :class])) "field-customer text-right")
                (ths header-row))))
    (testing "the filter row lines up with the headers, nil cells dropped"
      (is (= 5 (count (ths header-row)) (count (ths filter-row)))))
    (testing "filter inputs send the row and keep the sort, from page one"
      (let [inputs (requesting-elements filter-row)]
        (is (= 2 (count inputs)))
        (is (every? #(= "closest tr" (get-in % [1 :hx-include])) inputs))
        (is (every? #(str/includes? (get-in % [1 :hx-get]) "sort=number") inputs))
        (is (not-any? #(str/includes? (get-in % [1 :hx-get]) "page=") inputs))
        (is (= #{"filters[status][value]" "filters[customer][value]"}
               (set (map #(get-in % [1 :name]) inputs))))
        (is (= #{"orders-filter-status" "orders-filter-customer"}
               (set (map #(get-in % [1 :id]) inputs)))
            "an id, so htmx keeps focus in the input across the swap")))
    (testing "no infinite scroll unless asked"
      (is (not-any? #(= "revealed" (get-in % [1 :hx-trigger])) (requesting-elements table))))))

(deftest ^:unit data-table-without-filters-test
  (let [table (table-ui/data-table {:url "/o" :hx-target "#o" :table-query {}
                                    :columns [{:field :a :label "A"}] :rows []})]
    (is (= 1 (count (tagged :tr table))) "no filter row")))

(deftest ^:unit infinite-scroll-test
  (let [rows    [[:tr {:id "r1"} [:td "1"]] [:tr [:td "2"]]]
        table   (fn [page total]
                  (table-ui/data-table {:url "/orders" :rows-url "/orders/rows" :hx-target "#o"
                                        :infinite? true :total-count total
                                        :table-query {:sort :id :dir :asc :page page :page-size 2}
                                        :filters {:status {:op :eq :value "paid"}}
                                        :columns [{:field :id :label "Id"}] :rows rows}))
        loaders (fn [t] (filter #(= "revealed" (get-in % [1 :hx-trigger])) (requesting-elements t)))]
    (testing "the last row loads the next page after itself once revealed"
      (let [[loader & more] (loaders (table 1 5))
            attrs (second loader)]
        (is (empty? more))
        (is (= [:td "2"] (last loader)))
        (is (str/starts-with? (:hx-get attrs) "/orders/rows?"))
        (is (str/includes? (:hx-get attrs) "page=2"))
        (is (str/includes? (:hx-get attrs) "filters%5Bstatus%5D%5Bvalue%5D=paid"))
        (is (= "afterend" (:hx-swap attrs)))
        (is (nil? (:hx-push-url attrs)) "scrolling is not navigation")))
    (testing "the last page loads nothing"
      (is (empty? (loaders (table 3 5)))))
    (testing "no :rows-url, no loading: the list URL answers with the page"
      (is (empty? (loaders (table-ui/data-table {:url "/orders" :hx-target "#o" :infinite? true
                                                 :total-count 5 :table-query {:page 1 :page-size 2}
                                                 :columns [{:field :id :label "Id"}] :rows rows})))))
    (testing "infinite-rows keeps the row's own attributes"
      (is (= "r1" (get-in (table-ui/infinite-rows [[:tr {:id "r1"}]] "/n") [0 1 :id]))))
    (testing "no next page, rows unchanged"
      (is (= rows (table-ui/infinite-rows rows nil))))))

(deftest ^:unit hidden-inputs-test
  (is (= [[:input {:type "hidden" :name "sort" :value "id"}]
          [:input {:type "hidden" :name "v[]" :value "a"}]
          [:input {:type "hidden" :name "v[]" :value "b"}]]
         (table-ui/hidden-inputs {"sort" "id" "page" nil "v[]" ["a" "b"]}))))

(deftest ^:unit parse-table-params-keeps-blank-filters-on-request-test
  (is (= {:filters {:name {:op :contains :value ""}}}
         (table-ui/parse-table-params {"filters[name][op]" "contains" "filters[name][value]" ""}
                                      {:keep-blank-filters? true}))))

(deftest ^:unit push-url-option-test
  (let [opts  {:url "/o" :hx-target "#o" :table-query {:page 1 :page-size 1}
               :columns [{:field :a :label "A" :filter {}}] :rows []}
        push  (fn [table] (map #(get-in % [1 :hx-push-url]) (requesting-elements table)))]
    (testing "the controls push by default"
      (is (every? #(and % (not= "false" %)) (push (table-ui/data-table opts)))))
    (testing ":push-url? false leaves the address bar alone"
      (is (every? #(contains? #{nil "false"} %) (push (table-ui/data-table (assoc opts :push-url? false)))))
      (is (every? #(contains? #{nil "false"} %) (push (table-ui/pagination {:table-query {:page 1 :page-size 1} :total-count 3
                                                                            :base-url "/o" :hx-target "#o" :push-url? false})))))))

(deftest ^:unit bulk-bar-test
  (let [bar  (table-ui/bulk-bar {:form-attrs {:hx-post "/o/bulk"}
                                 :controls   [[:button {:type "submit"} "Go"]]
                                 :confirm    {:id "bulk-confirm" :message "Sure?"}})
        form (first (tagged :form#bulk-action-form bar))]
    (testing "the form asks the confirm modal, and carries the controls"
      (is (= "bulk-confirm" (get-in form [1 :data-confirm-modal])))
      (is (= "/o/bulk" (get-in form [1 :hx-post])))
      (is (= [:button {:type "submit"} "Go"] (nth form 2))))
    (testing "the modal sits beside the form, not in it"
      (is (seq (tagged :dialog bar)))
      (is (empty? (tagged :dialog form))))))

(deftest ^:unit rows-in-memory-are-searched-and-sorted
  (let [rows [{:n "Beta" :k 2} {:n "alpha" :k nil} {:n "Gamma ray" :k 1}]
        q    (fn [tq] (map :n (table-ui/query-rows rows tq {:search-text :n
                                                            :sort-keys   {:n #(text/lower-case (:n %)) :k :k}})))]
    (is (= ["Beta" "alpha" "Gamma ray"] (q {})) "unsorted: as given")
    (is (= ["alpha" "Beta" "Gamma ray"] (q {:sort :n})))
    (is (= ["Gamma ray" "Beta" "alpha"] (q {:sort :n :dir :desc})))
    (testing "nil last either way"
      (is (= ["Gamma ray" "Beta" "alpha"] (q {:sort :k})))
      (is (= ["Beta" "Gamma ray" "alpha"] (q {:sort :k :dir :desc}))))
    (testing "every word, ignoring case"
      (is (= ["Gamma ray"] (q {:search " RAY gam "})))
      (is (empty? (q {:search "ray beta"}))))
    (is (= ["Beta" "alpha" "Gamma ray"] (q {:sort :unknown})) "a sort it has no key for")))

(deftest ^:unit the-count-names-what-it-counts
  (is (= [:span {:id "c" :class "record-count-badge"} [:t :admin/entity-card-count {:count 3} 3]]
         (table-ui/count-badge "c" 3)))
  (is (= [:t :user.roles/count {:count 1} 1] (last (table-ui/count-badge "c" 1 :user.roles/count)))))

(deftest ^:unit the-toolbar-search-is-a-labelled-filter-input
  (let [[_ input] (table-ui/toolbar-search {:id "s" :name "search" :value "x" :placeholder "Search…"
                                            :url "/l" :hx-target "#l"})]
    (is (= ["s" "search" "x" "Search…" "/l" "search-input"]
           ((juxt :id :name :value :aria-label :hx-get :class) (second input))))))

(deftest ^:unit a-search-offers-a-clear-link-while-it-holds-text
  (let [box #(table-ui/toolbar-search {:name "search" :value % :url "/l" :clear-url "/l" :clear-label "Clear"})]
    (is (= {:href "/l" :aria-label "Clear"} (second (last (box "x")))))
    (is (nil? (last (box ""))))
    (is (nil? (last (table-ui/toolbar-search {:name "search" :value "x" :url "/l"}))) "no link without a clear-url")
    (is (not-any? #(contains? (second (second (box "x"))) %) [:clear-url :clear-label]))))

(deftest ^:unit the-list-toolbar-holds-what-it-is-given
  (let [[_ [_ & parts]] (table-ui/list-toolbar {:badge   [:span "3"]
                                                :search  {:id "s" :name "search" :url "/l"}
                                                :filters [:select]
                                                :actions [[:a "New"]]})]
    (is (= [:div.record-meta {:aria-live "polite"} [:span "3"]] (first parts)) "the count, in a live region")
    (is (= :div.toolbar-search (first (second parts))))
    (is (= [:select] (nth parts 2)))
    (is (= [:div.toolbar-actions [:a "New"]] (nth parts 3))))
  (is (= [:div.table-toolbar-container [:div.toolbar-row-actions nil nil [:select] nil]]
         (table-ui/list-toolbar {:filters [:select]}))
      "only what is given")
  (is (= [:div.toolbar-actions] (last (second (table-ui/list-toolbar {:actions []}))))
      "no actions, but the slot that keeps the search beside the count"))

(deftest ^:unit a-list-shows-its-pager-under-the-table
  (let [body #(table-ui/list-body {:id "l" :url "/l" :columns [] :rows % :table-query {}
                                   :pagination [:nav.pager]})]
    (is (= [:nav.pager] (last (last (body [[:tr]])))) "under the table")
    (is (not (str/includes? (str (body [])) "nav.pager")) "an empty list has no pager")))

(deftest ^:unit a-list-body-keeps-params-shows-a-bar-and-takes-attrs
  ;; BOU-1193: what License spliced in by position
  (let [bar  [:nav.facet-tabs]
        body (table-ui/list-body {:id "l" :url "/l" :columns [] :rows [[:tr]]
                                  :table-query {:sort :name :dir :asc}
                                  :keep-params {"status" "open" "tag" ["a" "b"]}
                                  :before bar
                                  :attrs {:hx-trigger "licenseChanged from:body" :id "ignored"}})
        state (first (tagged :div (filter #(and (vector? %) (= "table-state" (:class (second %)))) (tree-seq coll? seq body))))]
    (is (= {:hx-trigger "licenseChanged from:body" :id "l"} (second body)) "attrs added, the id kept")
    (is (= #{["sort" "name"] ["dir" "asc"] ["status" "open"] ["tag" "a"] ["tag" "b"]}
           (set (map (juxt :name :value) (map second (tagged :input state)))))
        "the sort and the kept params, a list repeated")
    (is (= bar (nth body 3)) "above the table")
    (is (= [:div {:id "l"}] (subvec (table-ui/list-body {:id "l" :url "/l" :columns [] :rows [] :table-query {}}) 0 2))
        "none of them: as before")))

(deftest ^:unit a-tab-bar-links-each-tab-into-the-list-with-its-count
  (let [bar  (table-ui/tab-bar {:label "Status" :hx-target "#l"
                                :tabs [{:href "/l" :label "All" :count 3}
                                       {:href "/l?s=open" :label "Open" :count 2 :active? true :class "tone-ok"}
                                       {:href "/l?s=x" :label "X"}
                                       {:href "/l?s=z" :label "Z" :count 0}]})
        [all open x z] (tagged :a bar)]
    (is (= "Status" (:aria-label (second bar))))
    (is (= {:href "/l?s=open" :class "facet-tab tone-ok active" :aria-current "page"
            :hx-get "/l?s=open" :hx-target "#l" :hx-swap "outerHTML" :hx-push-url "true"}
           (second open)))
    (is (nil? (:aria-current (second all))))
    (is (= [:span {:class "facet-count"} "3"] (last all)))
    (is (nil? (last x)) "no count, none shown")
    (is (= [:span {:class "facet-count"} "0"] (last z)) "zero is a count")))

(deftest ^:unit a-list-row-has-actions-a-click-does-not-open-it-on
  (let [row  (table-ui/list-row {:href "/r/1" :columns [] :cells [] :open-label "Open"
                                 :actions [[:button "Revoke"]]})
        cell (last row)]
    (is (= [:span.row-actions [:button "Revoke"]] (second cell)) "before the chevron, in the cell the row click skips")
    (is (= :a.row-nav-hint (first (last cell))))
    (is (= [:td.actions-cell nil :a.row-nav-hint]
           (let [c (last (table-ui/list-row {:href "/r/1" :columns [] :cells [] :open-label "Open" :actions []}))]
             [(first c) (second c) (first (nth c 2))]))
        "no actions, no span")))

(deftest ^:unit a-list-row-without-an-href-opens-nowhere
  (let [row (table-ui/list-row {:href nil :attrs {:class "muted"} :columns [] :cells []
                                :actions [[:button "Revoke"]]})]
    (is (= {:class "muted"} (second row)) "no clickable-row, no data-href")
    (is (= [:td.actions-cell [:span.row-actions [:button "Revoke"]] nil] (last row))
        "the actions, no chevron")))

(deftest ^:unit a-toolbar-with-an-id-is-what-state-include-sends
  (let [opts    {:badge [:span "3"] :filters [:select] :actions [[:a "New"]]}
        with-id (table-ui/list-toolbar (assoc opts :id "keys-toolbar"))]
    (is (= {:id "keys-toolbar"} (second with-id)))
    (is (= (drop 1 (table-ui/list-toolbar opts)) (drop 2 with-id)) "the same row, id or not"))
  (is (= "#keys-toolbar [name], #keys .table-state input" (table-ui/state-include "keys")))
  (is (= [:div {:class "table-state" :hidden true}]
         (take 2 (nth (table-ui/list-body {:id "keys" :url "/k" :columns [] :rows [] :table-query {}}) 2)))
      "the list holds the .table-state the include names"))

(deftest ^:unit keyboard-hints-name-the-keys-a-list-supports
  (let [labels #(map (fn [span] (last (last span))) (nth % 2))]
    (is (= [:common/kbd-search :common/kbd-move :common/kbd-page :common/kbd-open]
           (labels (table-ui/keyboard-hints)))
        "by default those of a list without selection, filters or editing")
    (is (= [:common/kbd-select :common/kbd-close] (labels (table-ui/keyboard-hints [:select :nope :close])))
        "in the order given, an unknown key left out")
    (is (= [:span [[:kbd "j"] [:kbd "k"]] " " [:t :common/kbd-move]]
           (first (nth (table-ui/keyboard-hints [:move]) 2))))
    (is (= {:class "kbd-hints" :aria-hidden "true"} (second (table-ui/keyboard-hints))))
    (is (empty? (labels (table-ui/keyboard-hints []))))
    (is (= [:span.kbd-paused [:kbd "Esc"] " " [:t :common/kbd-paused]] (nth (table-ui/keyboard-hints []) 3))
        "and, shown by CSS while a field has focus, that Esc turns the keys back on")
    (is (= [["/"] ["j" "k"] ["PgUp" "PgDn"] ["x"] ["f"] ["v"] ["↵"] ["e"] ["i"] ["1–9"] ["q"]] ; i18n-ignore: key caps
           (map (fn [span] (mapv second (second span)))
                (nth (table-ui/keyboard-hints [:search :move :page :select :filter :view :open :edit :inline :saved-filter :close]) 2)))
        "the caps keyboard.js listens for")))

(deftest ^:unit a-new-button-is-a-primary-link-with-a-plus
  (let [[tag attrs icon label] (table-ui/new-button "/keys/new" "New key")]
    (is (= :a.button.primary tag))
    (is (= {:class "gap-2" :href "/keys/new"} attrs))
    (is (= (icons/icon :plus {:size 18}) icon))
    (is (= "New key" label))))
