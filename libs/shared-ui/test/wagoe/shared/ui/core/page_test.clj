(ns wagoe.shared.ui.core.page-test
  (:require [clojure.test :refer [deftest testing is]]
            [hiccup2.core :as h]
            [wagoe.shared.ui.core.page :as page]))

(defn- html [hiccup] (str (h/html hiccup)))

(deftest ^:unit page-header-test
  (testing "crumbs link all but the last; the actions and the title follow"
    (let [out (html (page/page-header {:crumbs  [["Users" "/users" {:data-action "list"}] ["Ann"]]
                                       :title   "Ann"
                                       :actions [[:a.button {:href "/new"} "New"]]}))]
      (is (re-find #"<a data-action=\"list\" href=\"/users\">Users</a> / <span>Ann</span>" out))
      (is (re-find #"page-header-actions[^>]*><a class=\"button\" href=\"/new\">New</a>" out))
      (is (re-find #"<h1 class=\"page-title\">Ann</h1>" out))))

  (testing "a kicker heads the title; a trail replaces the crumbs; body follows"
    (let [out (html (page/page-header {:trail [:nav.trail "x"] :kicker "Edit user" :title "Ann"}
                                      [:p.extra "more"]))]
      (is (re-find #"<nav class=\"trail\">x</nav>" out))
      (is (not (re-find #"page-breadcrumbs" out)))
      (is (re-find #"page-heading\"><span class=\"page-kicker\">Edit user</span><h1" out))
      (is (re-find #"</h1></div><p class=\"extra\">more</p></div>$" out)))))

(deftest ^:unit count-tile-test
  (testing "a count, its tooltip and a tone"
    (let [out (html (page/count-tile {:href "/orders" :label "Orders" :count 3
                                      :count-title "Open" :tone :warning}))]
      (is (re-find #"class=\"entity-card tone-warning\"" out))
      (is (re-find #"href=\"/orders\"" out))
      (is (re-find #"<span class=\"entity-card-count\" title=\"Open\">3</span>" out))))

  (testing "no count, no meta"
    (is (not (re-find #"entity-card-meta" (html (page/count-tile {:href "/x" :label "X"})))))))

(deftest ^:unit form-section-test
  (let [out (html (page/form-section {:title "Address" :description "Where to ship"
                                      :attrs {:class "extra" :id "addr"}}
                                     [:input {:name "street"}]))]
    (is (re-find #"<div class=\"form-section extra\" id=\"addr\">" out))
    (is (re-find #"<h3 class=\"form-section-title\">Address</h3><p class=\"form-section-description\">Where to ship</p>" out))
    (is (re-find #"<div class=\"form-fields\"><input name=\"street\"" out))))
