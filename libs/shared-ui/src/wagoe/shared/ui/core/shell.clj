(ns wagoe.shared.ui.core.shell
  "The admin shell: a sidebar that opens and closes, topbar and user menu around a page.

   Here rather than in admin so that modules admin depends on (user) can
   render in it. The sidebar shows the navigation modules contribute
   (`wagoe.platform.core.http.nav`), or a page's own `:nav`, a vector of groups:

     [{:id    :user                  ; a collapsible module group; without
       :label \"Users\" :icon :users  ; an id, a plain list under :label
       :open? true
       :items [{:href \"/web/admin/users\" :label \"Users\"
                :icon :users :active? true}]}]"
  (:require [clojure.string :as str]
            [wagoe.shared.ui.core.alpine :as alpine]
            [wagoe.shared.ui.core.home :as home]
            [wagoe.shared.ui.core.icons :as icons]
            [wagoe.shared.ui.core.layout :as layout]
            [wagoe.shared.ui.core.user-menu :as user-menu]
            [wagoe.platform.core.http.nav :as nav]
            [wagoe.core.utils.text :as text]))

(defn- nav-text
  "A label that truncates with an ellipsis; the title shows all of it."
  [label]
  [:span.nav-text {:title label} label])

(defn- nav-badge
  "A nav item's `:badge`: a count or a short label, a `[:t ..]` marker left for
   the renderer, or a live count `{:count 3 :id \"alerts-count\" :label \"unacknowledged\"}`.
   A live count with an id keeps its span at zero, hidden, so a script can
   update it: `el.hidden = n === 0; el.querySelector(\".nav-badge-count\").textContent = n`;
   the label is read after the count by a screen reader. A function of the user is asked by
   `nav/for-user`. Nil, blank or zero shows none (BOU-1172, BOU-1160)."
  [badge]
  (cond (map? badge)
        (let [{n :count :keys [id label]} badge
              n     (or n 0)
              none  (and (number? n) (zero? n))] ; a count read back as a string must not take the page down
          (when (or id (not none))
            [:span.nav-badge (cond-> {} id (assoc :id id) none (assoc :hidden true))
             [:span.nav-badge-count (str n)]
             (when label [:span.sr-only " " label])]))
        (vector? badge)                    [:span.nav-badge badge]
        ;; Not asked: a page's own :nav skips for-user
        (or (fn? badge) (var? badge))      nil
        (and (number? badge) (zero? badge)) nil
        (some? badge)                      (some->> (not-empty (str badge)) (conj [:span.nav-badge]))))

(defn- nav-link [attrs icon label & [badge]]
  (let [b (nav-badge badge)]
    (cond-> [:a (merge attrs (alpine/sidebar-nav-link-attrs))
             (icons/icon icon {:size 20})
             (nav-text label)]
      b (conj b))))

(defn- nav-items [items & [title]]
  [:ul.entity-list
   ;; A closed sidebar shows a module's items in a flyout, under its name
   (when title [:li.nav-flyout-title {:title title} title])
   (for [item items]
     [:li {:class (when (:active? item) "active")}
      ;; Always an icon: a closed sidebar hides the label
      (nav-link {:href (:href item)} (:icon item :file) (:label item) (:badge item))])])

(defn- nav-group [{:keys [id label icon items open?]}]
  (if id
    ;; The current page's group is open; navGroup (admin-ux.js) remembers
    ;; open/closed for the others.
    [:div {:class  (cond-> "nav-module" open? (str " has-active"))
           :x-data (str "navGroup('" (name id) "', " (boolean open?) ")")}
     [:button.nav-module-toggle (assoc (alpine/toggle-button-attrs)
                                       :type          "button"
                                       :aria-expanded (str (boolean open?)))
      (icons/icon (or icon :folder) {:size 20})
      (nav-text label)
      (icons/icon :chevron-down {:size 14 :class "nav-chevron"})]
     (nav-items items label)]
    (list
     (when label [:h3 label])
     (nav-items items))))

(defn user-nav
  "The groups of the request's navigation that `user` may open; nil outside a
   request."
  [user]
  (when-let [{:keys [groups uri]} nav/*nav*]
    (nav/for-user (force groups) uri user)))

(defn app-brand
  "The app's `{:name :logo-url}` for a page, each nil when not set. A page's
   own `:logo-url` in `opts` wins unless blank; one that is no http(s) URL or
   path on this site is none (BOU-1212)."
  [opts]
  (let [{:keys [name logo-url]} (:brand nav/*nav*)
        own (:logo-url opts)]
    {:name name :logo-url (user-menu/safe-src (if (str/blank? own) logo-url own))}))

(defn monogram
  "The mark of an app with a name and no logo: its first letter."
  [name]
  [:span.sidebar-brand-monogram {:aria-hidden "true"}
   ;; By code point, so a name starting with an emoji keeps it whole
   (text/upper-case (subs name 0 (Character/charCount (.codePointAt ^String name 0))))])

(defn- brand
  "The sidebar's mark and name: the app's logo, else its name with its first
   letter as the mark, else Wagoe's (BOU-886)."
  [opts]
  (let [{:keys [name logo-url]} (app-brand opts)]
    (if logo-url
      ;; The link's only content: its alt is its name
      [:img.sidebar-brand-logo {:src logo-url :alt (or name [:t :admin/sidebar-dashboard])}]
      (list (if name
              (monogram name)
              (icons/brand-logo {:size 48 :variant :icon :class "sidebar-brand-mark"}))
            [:span {:class "nav-text sidebar-wordmark"} (or name "wagoe")]))))

(defn sidebar
  "The sidebar for `nav` (see the ns docstring). `opts` supports :logo-url for
   a custom brand image."
  ([nav]
   (sidebar nav {}))
  ([nav opts]
   [:aside.admin-sidebar {:id "admin-sidebar"}
    [:div.admin-sidebar-header
     ;; One row the height of the topbar: the mark at full height and the
     ;; wordmark. The text is nav-text, so a closed sidebar keeps the mark.
     [:a {:class "sidebar-brand" :href home/*path*}
      (brand opts)]]
    [:nav.admin-sidebar-nav
     (map nav-group nav)]
    [:div.admin-sidebar-footer
     (nav-link {:href home/*path*} :home [:t :admin/sidebar-dashboard])
     (nav-link {:href "/web"} :external-link [:t :admin/sidebar-main-site])]
    ;; Drag, or arrow keys, to set the width (admin-ux.js). A focusable
    ;; separator needs a value: the default, until admin-ux.js reads the real one.
    [:div.sidebar-resizer {:role             "separator"
                           :tabindex         "0"
                           :aria-orientation "vertical"
                           :aria-valuemin    "180"
                           :aria-valuemax    "480"
                           :aria-valuenow    "240"
                           :aria-controls    "admin-sidebar"
                           :aria-label       [:t :admin/sidebar-resize]
                           :title            [:t :admin/sidebar-resize]}]]))

(defn- h1-tag? [tag]
  (and (keyword? tag)
       (let [^String tag (name tag)]
         (and (str/starts-with? tag "h1")
              (or (= 2 (.length tag)) (contains? #{\. \#} (.charAt tag 2)))))))

(defn- own-h1?
  "Whether `content` renders an h1 of its own. A plain walk, as this sees every
   node of every page: `tree-seq` took over 40% of a list's time (BOU-1257)."
  [content]
  (cond
    (and (vector? content) (h1-tag? (first content))) true
    (sequential? content) (reduce (fn [_ child] (if (own-h1? child) (reduced true) false)) false content)
    :else false))

(defn admin-shell
  "`content` in the shell. `opts`: :user, :page-title, :logo-url, and :nav to
   replace the request's navigation (see the ns docstring). The page title in
   the topbar is the page's h1, unless `content` has an h1 of its own: a page
   has one (BOU-1191)."
  [content opts]
  (let [{:keys [user nav page-title]} opts]
    ;; A wrapper div rather than a fragment, for Alpine's initialisation. The
    ;; sidebar store is in admin-ux.js; its open/closed state is on <html>.
    [:div.hiccup-fragment-wrapper
     [:div.admin-shell (alpine/sidebar-shell-attrs)
      (sidebar (or nav (user-nav user)) opts)
      [:div.admin-overlay (alpine/sidebar-overlay-attrs)]
      [:div.admin-main
       [:header.admin-topbar
        ;; The one control for the sidebar, at every width
        [:button.sidebar-toggle (merge {:type          "button"
                                        :aria-controls "admin-sidebar"
                                        :aria-label    [:t :admin/sidebar-toggle-button]
                                        :title         [:t :admin/sidebar-toggle-hint]}
                                       (alpine/sidebar-toggle-attrs))
         (icons/icon :panel-left {:size 20})]
        [(if (own-h1? content) :p :h1) {:class "admin-topbar-title"} (or page-title [:t :admin/page-heading])]
        [:div.admin-topbar-actions
         (icons/theme-toggle-button)
         ;; Who is signed in, and signing out, behind the avatar: the
         ;; topbar keeps its room for the page
         (user-menu/user-menu user)]]
       [:main.admin-content
        content]]]]))

(defn- paths
  "`x` as a sequence of asset paths: one string is one path, not its letters."
  [x]
  (if (string? x) [x] x))

(defn shell-page
  "A complete page titled `title` with `content` in the shell. `opts` as for
   `admin-shell`, plus :flash, and :css and :js: paths of a page's own
   stylesheets and scripts, loaded after the shell's (BOU-1172) and the
   modules' `:shell-assets` (BOU-1200)."
  [title content opts]
  (layout/admin-pilot-page-layout
   title
   (admin-shell content opts)
   {:user        (:user opts)
    :flash       (:flash opts)
    :skip-header true
    :css         (-> (vec layout/admin-pilot-css) (into (paths (:css (:assets nav/*nav*)))) (into (paths (:css opts))))
    :js          (-> (vec layout/admin-pilot-js) (into (paths (:js (:assets nav/*nav*)))) (into (paths (:js opts))))}))
