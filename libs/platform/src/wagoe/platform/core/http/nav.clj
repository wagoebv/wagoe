(ns wagoe.platform.core.http.nav
  "The sidebar navigation modules contribute, as data.

   A module's route contribution may carry `:nav`, groups by id:

     {:user {:label    [:t :user/nav-title]
             :icon     :users
             :entities [:users]          ; admin entities this module owns
             :items    [{:href \"/web/audit\" :label .. :icon :file-text
                         :access :platform-admin
                         :description ..     ; optional, for dashboard cards
                         :badge ..           ; optional: a count, short label or {:count :id :label}, or a fn of the user asked per request
                         :also [\"/web/..\"]}]}}  ; optional, other paths it is active on

   An item with `:entity` (the admin contributes one per entity) is placed by
   module: its `:module`, else the group whose `:entities` names it, else
   `:other`. Other items stay in the group that declared them.

   It may also carry `:shell-assets`, `{:css [..] :js [..]}`, which every page
   in the shell loads after the shell's own, and `:shell-brand`,
   `{:name .. :logo-url ..}`, the app's name and logo in the sidebar and on the
   sign-in pages. The first module's counts, and `:wagoe/settings :brand` goes
   before any module's.

   The platform binds `*nav*` around each request, so a page renders the whole
   sidebar without depending on the modules in it."
  (:require [clojure.string :as str]
            [wagoe.platform.core.http.access :as access]))

(def ^:dynamic *nav*
  "`{:groups [..] :uri \"..\" :request .. :assets {:css [..] :js [..]} :brand {..}}` for
   the request being handled: every module's groups, ordered (or a delay of
   them), the path asked for, every module's `:shell-assets`, and once the
   router's middleware ran, the request it hands on: authenticated, its
   tenant resolved. nil outside a request."
  nil)

(def other-group
  "Where an entity no module claims goes."
  {:id :other :label [:t :common/nav-other] :icon :folder})

(defn- merge-group
  "Two contributions under one id: the first label and icon win, items and
   entities add up."
  [a b]
  (-> (merge b a)
      (assoc :items (into (vec (:items a)) (:items b))
             :entities (into (vec (:entities a)) (:entities b)))))

(defn- group-of
  "The group id an entity item belongs in. A `:module` no group has is ignored."
  [groups claims {:keys [module entity]}]
  (or (when (contains? groups module) module) (get claims entity) :other))

(defn collect
  "One ordered vector of groups from `contributions`, each a module's `:nav`
   map or a function returning one, in module order. `order` lists group ids that come first; the rest
   keep contribution order, and `:other` comes last. Items whose page
   `mounted?` denies are dropped, and then empty groups. An entity item is not
   asked: its page is a parameter of the admin's route, and the admin
   contributes it only when mounted."
  [contributions order mounted?]
  (let [contributions (map #(if (fn? %) (%) %) contributions)
        declared (distinct (mapcat keys contributions))
        groups   (apply merge-with merge-group contributions)
        claims   (into {} (for [[id group] groups, e (:entities group)] [e id]))
        entity?  (comp some? :entity)
        placed   (group-by #(group-of groups claims %) (filter entity? (mapcat :items (vals groups))))
        ids      (distinct (concat (filter (conj (set declared) :other) order)
                                   (remove #{:other} declared)
                                   [:other]))]
    (into []
          (keep (fn [id]
                  (let [group (merge (when (= :other id) other-group)
                                     (dissoc (get groups id) :entities)
                                     {:id id})
                        items (into (vec (get placed id))
                                    (filter #(and (not (entity? %)) (mounted? (:href %))))
                                    (:items group))]
                    (when (seq items)
                      (assoc group :items items)))))
          ids)))

(defn allowed?
  "Whether `user` may open a page guarded by `access`. The one place nav asks
   who may see what: `:platform-admin`, `:admin`, nil for anyone signed in, or
   a fn of the signed-in user, for a module that checks permissions itself
   (the admin under ADR-041 §6)."
  [access user]
  (if (fn? access)
    (boolean (and user (access user)))
    (case access
      :platform-admin (access/platform-admin? user)
      :admin          (access/admin? {:user user})
      nil             (some? user)
      false)))

(defn- prefix-of? [href uri]
  (and (some? href)
       (or (= href uri) (str/starts-with? (str uri) (str href "/")))))

(defn- badge-for
  "`item` with its `:badge` function asked for `user`, as `:access` is, so a
   count can be theirs or their tenant's. One that fails leaves no badge: a
   badge never takes the page down; log inside the function (BOU-1172)."
  [item user]
  (let [b (:badge item)]
    (if (or (fn? b) (var? b))
      (assoc item :badge (try (b user) (catch Exception _ nil)))
      item)))

(defn for-user
  "`groups` with only the items `user` may open. The item whose href, or one
   of its `:also` paths, is the longest prefix of `uri` is `:active?`, and its
   group `:open?`."
  [groups uri user]
  (let [groups (into []
                     (keep (fn [group]
                             (when-let [items (seq (filter #(allowed? (:access %) user) (:items group)))]
                               (assoc group :items (vec items)))))
                     groups)
        active (->> (mapcat :items groups)
                    (mapcat (fn [{:keys [href also]}] (for [p (cons href also) :when (prefix-of? p uri)] [p href])))
                    (sort-by (comp count first) >)
                    first
                    second)
        mark   (fn [item] (cond-> (badge-for item user)
                            (= active (:href item)) (assoc :active? true)))]
    (mapv (fn [group]
            (let [items (mapv mark (:items group))]
              (assoc group :items items :open? (boolean (some :active? items)))))
          groups)))
