(ns wagoe.test.isolation.rows
  "Whose data a database row is, and what only one tenant's rows say. Pure: a
   row is {:table \"public.users\" :row {\"id\" …}}, as PostgreSQL's to_jsonb
   prints it."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [clojure.walk :as walk]))

(defn strings
  "Every string in `x`, a JSON text one unfolded by `parse` (nil when it is none)."
  [parse x]
  (let [found (volatile! (transient #{}))]
    (walk/postwalk (fn [v]
                     (when (string? v)
                       (if-let [inner (and (re-find #"^\s*[\[{]" v) (parse v))]
                         (vswap! found #(reduce conj! % (strings parse inner)))
                         (vswap! found conj! v)))
                     v)
                   x)
    (persistent! @found)))

(defn- tenant-schema-owner [by-schema table]
  (get by-schema (first (str/split table #"\."))))

(defn- in-json
  "The one tenant a JSON object in `row` names, for a table without a tenant column."
  [row]
  (let [named (into #{}
                    (comp (filter #(and (string? %) (re-find #"^\s*\{" %)))
                          (mapcat #(map second (re-seq #"\"tenant[_-]?[iI]d\"\s*:\s*\"([^\"]+)\"" %))))
                    (vals row))]
    (when (= 1 (count named)) (first named))))

(defn- stated-owner
  "The tenant a row names itself: its schema, its tenant column, or being the tenant."
  [{:keys [tenant-column tenants-table by-schema]} {:keys [table row]}]
  (cond
    (tenant-schema-owner by-schema table) (tenant-schema-owner by-schema table)
    (= table tenants-table)               (get row "id")
    (contains? row tenant-column)         (get row tenant-column)
    :else                                 (in-json row)))

(defn- row-ids [{:keys [row]}]
  (keep #(let [v (get row %)] (when (string? v) v)) ["id" "file_key"]))

(defn- referenced
  "Owners of the rows `row` points at, by any column holding their id."
  [owner-of {:keys [row]}]
  (into #{} (keep owner-of) (filter string? (vals row))))

(defn ownership
  "id -> tenant id, for every row of `rows` one tenant owns: the row says so, or
   it points only at rows of that tenant. An id in `:shared`, of someone who
   belongs to several tenants, is nobody's."
  [{:keys [shared] :as world} rows]
  (loop [owner-of (into {} (for [r rows
                                 :let [t (stated-owner world r)] :when t
                                 id (row-ids r) :when (not (contains? shared id))]
                             [id t]))]
    (let [found (into owner-of
                      (for [r rows
                            :when (nil? (stated-owner world r))
                            :let [owners (referenced owner-of r)]
                            :when (= 1 (count owners))
                            id (row-ids r)
                            :when (not (or (contains? shared id) (contains? owner-of id)))]
                        [id (first owners)]))]
      (if (= (count found) (count owner-of)) found (recur found)))))

(defn owner
  "The tenant `r` belongs to, given `ownership`; nil when none or more than one."
  [{:keys [shared] :as world} owner-of r]
  (when-not (some shared (row-ids r))
    (or (stated-owner world r)
        (some owner-of (row-ids r))
        (let [owners (referenced owner-of r)]
          (when (= 1 (count owners)) (first owners))))))

(def ^:private telling
  "Shorter strings (`admin`, `ios`) are values two tenants share by chance."
  6)

(defn- timestamp? [s] (boolean (re-find #"^\d{4}-\d\d-\d\d" s)))

(defn marks
  "Strings only `tenant-id`'s rows hold: seeing one is seeing that tenant's data."
  [world parse owner-of rows tenant-id]
  (let [{theirs true others false} (group-by #(= tenant-id (owner world owner-of %)) rows)
        said (fn [rs] (into #{} (mapcat #(strings parse (:row %))) rs))]
    (into #{}
          (remove #(or (< (count %) telling) (timestamp? %)))
          (set/difference (said theirs) (said others)))))

(defn counterparts
  "Value of tenant `a`'s rows -> the same field of the matching row of tenant
   `b`: the n-th row of a table for the n-th. Both tenants are seeded alike."
  [world owner-of rows a b]
  (let [of (fn [t] (group-by :table (filter #(= t (owner world owner-of %)) rows)))
        [as bs] [(of a) (of b)]]
    (into {}
          (for [[table xs] as
                [x y] (map vector xs (get bs table))
                [k v] (:row x)
                :let [w (get (:row y) k)]
                :when (and (string? v) (string? w) (not= v w) (not (timestamp? v)))]
            [v w]))))

(defn columns
  "column -> up to three values it holds in `rows`: what a field of that name may name."
  [rows]
  (reduce (fn [acc [k v]]
            (cond-> acc
              (and (string? v) (seq v) (not (timestamp? v)) (< (count (acc k [])) 3) (not-any? #{v} (acc k [])))
              (update k (fnil conj []) v)))
          {}
          (mapcat :row rows)))

(defn bookkeeping?
  "Whether `table` is the migration tool's own."
  [table]
  (str/ends-with? table "schema_migrations"))
