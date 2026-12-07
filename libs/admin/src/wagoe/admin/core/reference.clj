(ns wagoe.admin.core.reference
  "The admin config reference page, generated from `schema/EntityOverrides`
   so it cannot fall behind what the admin accepts (BOU-903)."
  (:require [clojure.string :as str]
            [malli.core :as m]
            [wagoe.admin.schema :as schema]))

(defn- inner-map
  "The map schema `s` is, or holds as its items, values or one alternative."
  [s]
  (case (m/type s)
    :map s
    (:sequential :vector :set) (inner-map (first (m/children s)))
    :map-of (inner-map (second (m/children s)))
    :or (some inner-map (m/children s))
    (:maybe :and) (inner-map (first (m/children s)))
    nil))

(defn- type-label [s]
  (case (m/type s)
    :any "any"
    :map "map"
    (:sequential :vector) (str "[" (type-label (first (m/children s))) "]")
    :set (str "#{" (type-label (first (m/children s))) "}")
    :map-of (let [[k v] (m/children s)] (str "{" (type-label k) " " (type-label v) "}"))
    :or (str/join " or " (map type-label (m/children s)))
    (let [form (m/form s)]
      (if (keyword? form) (name form) (pr-str form)))))

(defn- keys-of [map-schema]
  (for [[k props s] (m/children map-schema)]
    {:key k :description (:description props) :schema s :required? (not (:optional props))}))

(defn missing-descriptions
  "Paths of the keys, nested ones included, that have no :description."
  ([] (missing-descriptions (m/schema schema/EntityOverrides) []))
  ([map-schema path]
   (vec (mapcat (fn [{:keys [key description schema]}]
                  (let [p (conj path key)]
                    (concat (when (str/blank? description) [p])
                            (some-> (inner-map schema) (missing-descriptions p)))))
                (keys-of map-schema)))))

(defn- cell
  "Escapes a table separator, and {name}, which AsciiDoc reads as an attribute."
  [s]
  (-> s (str/replace "|" "\\|") (str/replace #"\{(\w[\w-]*)\}" "\\\\{$1}")))

(defn- table [rows]
  (str "[cols=\"2,2,5\"]\n|===\n|Key |Type |Meaning\n\n"
       (str/join (for [{:keys [key description schema required?]} rows]
                   (str "|`" key "`" (when required? " (required)")
                        " |`+" (str/replace (type-label schema) "|" "\\|") "+` |" (cell description) "\n")))
       "|===\n"))

(defn- nested-sections
  "A section per key in `rows` whose value holds a map, then its own nested ones."
  [path rows]
  (str/join
   (for [{:keys [key schema]} rows
         :let [inner (some-> (inner-map schema) keys-of)]
         :when inner
         :let [p (conj path key)]]
     (str "\n=== " (str/join " " (map #(str "`" % "`") p)) "\n\n"
          (table inner)
          (nested-sections p inner)))))

(defn page
  "The reference page, as AsciiDoc: the keys of `overrides` in the sections
   `groups` names, [[title [key ...]] ...]."
  ([] (page schema/EntityOverrides schema/entity-key-groups))
  ([overrides groups]
   (let [by-key (into {} (map (juxt :key identity)) (keys-of (m/schema overrides)))]
     (str "= Admin entity configuration reference\n"
          "// Generated from wagoe.admin.schema/EntityOverrides by `bb admin:reference`. Do not edit.\n\n"
          "Every key an entity may set under `:wagoe/admin :entities`, generated from the schema "
          "the admin checks at startup. A key not listed here stops the application with its path. "
          "Every key is optional unless marked required.\n"
          (str/join
           (for [[title ks] groups
                 :let [rows (map by-key ks)]]
             (str "\n== " title "\n\n" (table rows) (nested-sections [] rows))))))))
