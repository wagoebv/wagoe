(ns wagoe.shared.ui.core.page
  "Pieces of an app's page in the admin's markup, so an app page looks like
   the admin's without copying it (BOU-1203): the page header, count tiles
   and form sections."
  (:require [wagoe.shared.ui.core.icons :as icons]))

(defn- crumb [[label href attrs]]
  (if href [:a (merge {:href href} attrs) label] [:span label]))

(defn page-header
  "The header of a page: breadcrumbs, actions on the right, then the title.

   `opts`:
     :crumbs   [[label href attrs] ...]; the last usually without href
     :trail    the breadcrumbs as Hiccup of the caller's own, instead of :crumbs
     :kicker   what the page is, small, above the title
     :title    the page's h1
     :badge    beside the title, such as a status
     :actions  Hiccup of the buttons on the right
   `body` goes inside the header, under the title."
  [{:keys [crumbs trail kicker title badge actions]} & body]
  (let [h1 [:h1.page-title title (when badge (list " " badge))]]
    (into [:div.page-header {:class "space-y-3"}
           [:div.page-header-row
            (or trail [:div.page-breadcrumbs (interpose " / " (map crumb crumbs))])
            (into [:div.page-header-actions {:class "flex flex-wrap items-center gap-2"}] actions)]
           (if kicker [:div.page-heading [:span.page-kicker kicker] h1] h1)]
          body)))

(defn count-tile
  "A tile linking to `href` with a count, as the admin's dashboard has them.
   Put tiles in a `[:div.entity-grid]`.

   `opts`: :href, :icon (default :file), :label, :count (what shows: a number,
   a [:t ...] marker, or nil for none), :count-title (its tooltip), :tone
   (:warning or :danger colours the count), :description, and :body, Hiccup
   under the count."
  [{:keys [href icon label count count-title tone description body] :or {icon :file}}]
  [:div {:class (cond-> "entity-card" tone (str " tone-" (name tone)))}
   [:a {:href href :class "entity-card-link"}
    [:div.entity-card-head
     [:span.entity-card-icon (icons/icon icon {:size 18})]
     [:span.entity-card-title label]]
    (when (some? count)
      [:div.entity-card-meta
       [:span.entity-card-count (when count-title {:title count-title}) count]])
    body
    (when description
      [:div.entity-card-description description])]])

(defn form-section
  "A section of a form, in the admin's markup: the `fields` under :title, with
   an optional :description. :attrs go on the section, such as an id."
  [{:keys [title description attrs]} & fields]
  [:div (assoc attrs :class (str "form-section" (some->> (:class attrs) (str " "))))
   [:div.form-section-header
    [:h3.form-section-title title]
    (when description [:p.form-section-description description])]
   (into [:div.form-fields] fields)])
