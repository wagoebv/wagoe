(ns wagoe.test.isolation.probe
  "Requests to try on a route, and the versions of one that reach for another
   tenant's data. Pure: a probe is {:method :route :path :query :body :as
   :headers}, `:body` a map and `:as` how it is sent."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [malli.core :as m]))

;; =============================================================================
;; Reading pages: the forms and links an app's own HTML offers
;; =============================================================================

(defn- unescape [s]
  (-> s (str/replace "&amp;" "&") (str/replace "&quot;" "\"") (str/replace "&#39;" "'")
      (str/replace "&apos;" "'") (str/replace "&lt;" "<") (str/replace "&gt;" ">")))

(defn- attributes [tag]
  (into {} (for [[_ k v w] (re-seq #"([a-zA-Z_:@-]+)=(?:\"([^\"]*)\"|'([^']*)')" tag)]
             [(str/lower-case k) (unescape (or v w))])))

(defn- url-decode [s] (java.net.URLDecoder/decode ^String s "UTF-8"))

(defn- query-map [s]
  (into {} (for [pair (str/split (or s "") #"&") :when (seq pair)
                 :let [[k v] (str/split pair #"=" 2)]]
             [(url-decode k) (url-decode (or v ""))])))

(defn- target [url]
  (when (and url (str/starts-with? url "/") (not (str/starts-with? url "//")))
    (let [[path query] (str/split (first (str/split url #"#")) #"\?" 2)]
      {:path path :query (query-map query)})))

(defn- fields
  "What a browser would send for the inputs in `html`, one option of a list."
  [html]
  (reduce
   (fn [acc [tag body]]
     (let [{:strs [name value type]} (attributes tag)]
       (cond
         (or (nil? name) (re-find #"\sdisabled[\s>=]" tag)) acc
         (str/starts-with? tag "<select")
         (let [options (map #(cond-> (attributes %) (re-find #"\sselected[\s>=]" %) (assoc "selected" "selected")) (re-seq #"<option[^>]*>" (or body "")))]
           (assoc acc name (or (some #(when (seq (get % "value")) (get % "value"))
                                     (concat (filter #(contains? % "selected") options) options))
                               "")))
         (str/starts-with? tag "<textarea") (assoc acc name (unescape (str/trim (or body ""))))
         (#{"submit" "button" "file" "image"} type) acc
         (and (#{"checkbox" "radio"} type) (contains? acc name)) acc
         :else (assoc acc name (or value (if (= "checkbox" type) "on" ""))))))
   {}
   (for [[_ select options area text input]
         (re-seq #"(?s)(<select[^>]*>)(.*?)</select>|(<textarea[^>]*>)(.*?)</textarea>|(<input[^>]*>)" html)]
     (cond select [select options] area [area text] :else [input nil]))))

(def ^:private htmx {"hx-get" :get "hx-post" :post "hx-put" :put "hx-patch" :patch "hx-delete" :delete})

(defn offered
  "Probes for every link, form and htmx element of a page."
  [html]
  (let [forms (for [[_ open body] (re-seq #"(?s)(<form[^>]*>)(.*?)</form>" html)
                    :let [a      (attributes open)
                          values (fields body)]
                    [method url] (cons [(keyword (str/lower-case (get a "method" "get"))) (get a "action")]
                                       (for [[k m] htmx] [m (get a k)]))
                    :let [t (target url)] :when t]
                (if (= :get method)
                  (assoc t :method :get :query (merge (:query t) values))
                  (assoc t :method method :body values :as :form)))
        bare  (for [[tag] (re-seq #"<([a-z0-9]+)\s[^>]*(?:hx-[a-z]+|href)=[^>]*>" html)
                    :when (not (str/starts-with? tag "<form"))
                    :let [a (attributes tag)]
                    [k method] (assoc htmx "href" :get)
                    :let [t (target (get a k))] :when t]
                (cond-> (assoc t :method method) (not= :get method) (assoc :body {} :as :form)))]
    (distinct (concat forms bare))))

;; =============================================================================
;; Filling a route in
;; =============================================================================

(defn path-params [route] (mapv second (re-seq #"(?::|\{\*)([a-zA-Z0-9-]+)" route)))

(defn- encode [s] (str/replace (java.net.URLEncoder/encode (str s) "UTF-8") "+" "%20"))

(defn fill [route values]
  (str/replace route #":([a-zA-Z0-9-]+)|\{\*([a-zA-Z0-9-]+)\}"
               (fn [[_ one rest]]
                 (if one
                   (encode (get values one))
                   (str/join "/" (map encode (str/split (str (get values rest)) #"/")))))))

(defn combinations
  "At most `n` ways to give every name in `candidates`, [[name values] …], a value."
  [n candidates]
  (take n (reduce (fn [acc [k vs]] (for [a acc v vs] (assoc a k v))) [{}] candidates)))

(defn sample
  "A plain value `schema` accepts, a field with a value in `known` (by name) taking that."
  [known schema]
  (letfn [(value [field s]
            (let [s (m/schema s) t (m/type s) p (m/properties s) hit (get known (some-> field name))]
              (case t
                (:map) (into {} (for [[k props child] (m/children s)
                                      :when (or (not (:optional props)) (contains? known (name k)))]
                                  [(name k) (value k child)]))
                (:maybe :ref :schema :malli.core/schema :and :merge)
                (value field (if (= :merge t) (m/deref s) (if (seq (m/children s)) (first (m/children s)) (m/deref s))))
                (:or :orn :multi) (let [c (first (m/children s))] (value field (if (vector? c) (last c) c)))
                (:enum :=) (or (when (contains? (set (m/children s)) hit) hit) (let [v (first (m/children s))] (if (keyword? v) (name v) v)))
                (:vector :sequential :set) [(value field (first (m/children s)))]
                (:map-of) {}
                (:tuple) (mapv #(value field %) (m/children s))
                (or hit
                    (case t
                      (:int :pos-int pos-int? int? nat-int? integer?) (or (:min p) 1)
                      (:double number? decimal?) 1.0
                      (:boolean boolean?) true
                      (:uuid uuid?) (str (java.util.UUID. 0 1))
                      (:map map?) {}
                      (let [text (str "prove " (some-> field name))]
                        (cond-> text (:min p) (str (str/join (repeat (max 0 (- (:min p) (count text))) "x"))))))))))]
    (value nil schema)))

(defn filled-in
  "`probe` with the fields a page left empty filled in, from `known` values by
   name; nil when it left none."
  [known {:keys [body] :as probe}]
  (when-let [empty-fields (when (map? body) (seq (for [[k v] body :when (= "" v)] k)))]
    (assoc probe :body
           (reduce (fn [b k]
                     (let [field (last (str/split (name k) #"[.]"))]
                       (assoc b k (cond (contains? known field)            (known field)
                                        (re-find #"(-at|-until|date)$" field) ""
                                        :else                              (str "prove " field)))))
                   body empty-fields))))

(defn- column [k]
  (-> (name k) (str/replace #"([a-z])([A-Z])" "$1_$2") (str/replace "-" "_") (str/replace "[]" "") str/lower-case))

(defn- complaints
  "[field message] for each field a refusal names, under `errors` or `details` anywhere in it."
  [refusal]
  (distinct
   (for [m (filter map? (tree-seq coll? #(if (map? %) (vals %) (seq %)) refusal))
         under ["errors" "details"]
         :let [errors (get m under)] :when (map? errors)
         [field v] errors
         :when (or (string? v) (and (sequential? v) (seq v) (every? string? v)))]
     [field (if (string? v) v (str/join " " v))])))

(defn corrected
  "`probe` with the fields its `refusal`, parsed JSON, complains of given a value: a
   known one of that name, else one of the kind the message asks for. Nil when it names none."
  [known {:keys [body] :as probe} refusal]
  (let [value (fn [field message]
                (let [hit (get known (str/replace (column field) "_" "-"))]
                  (cond
                    (and hit (not= hit (get body field)))            hit
                    (re-find #"(?i)bool" message)                    true
                    (re-find #"(?i)uuid" message)                    (str (java.util.UUID. 0 1))
                    (re-find #"(?i)int|whole" message)               1
                    (re-find #"(?i)number|decimal|double" message)   1.5
                    (re-find #"(?i)date-?time|instant|timestamp" message) "2027-01-02T03:04:05Z"
                    (re-find #"(?i)date" message)                    "2027-01-02"
                    (re-find #"(?i)either|one of" message)           (last (re-find #"(?i)(?:either|one of):? \W*([\w-]+)" message))
                    :else                                            (str "prove " field))))
        body   (if (map? body) (update-keys body name) {})
        fixes  (into {} (for [[field message] (complaints refusal)
                              :let [v (value field message)]
                              :when (and v (not= v (get body field)))]
                          [field v]))]
    (when (seq fixes) (assoc probe :body (merge body fixes)))))

;; =============================================================================
;; Reaching for the other tenant
;; =============================================================================

(defn- leaves [x]
  (let [found (volatile! [])]
    (walk/postwalk #(do (when (string? %) (vswap! found conj %)) %) x)
    (distinct @found)))

(def ^:private spoken [:path :query :body :with])

(defn- swap-text
  "`s` with each [ours theirs] of `pairs` replaced, whole path segments decoded alike."
  [pairs s]
  (reduce (fn [s [ours theirs]] (-> s (str/replace ours theirs) (str/replace (encode ours) (encode theirs)))) s pairs))

(defn- swapped [pairs probe]
  (reduce (fn [p k] (cond-> p (p k) (update k #(walk/postwalk (fn [v] (if (string? v) (swap-text pairs v) v)) %))))
          probe spoken))

(defn- renamed
  "`probe` with one field at a time set to a value `columns` has for its name: a
   name or an email that is taken elsewhere, not only an id."
  [columns probe]
  (for [part [:query :body]
        :when (map? (part probe))
        [k v] (part probe)
        :when (string? v)
        theirs (cond->> (columns (column k)) (= :get (:method probe)) (take 1))
        :when (not= v theirs)]
    (assoc-in probe [part k] theirs)))

(defn- inside
  "`probe` with the pairs swapped in one nested part of its body only: a child
   row that names their tenant below a parent that names ours."
  [pairs {:keys [body] :as probe}]
  (when (map? body)
    (for [[k v] body :when (and (coll? v) (seq v))
          swaps (conj (mapv vector pairs) pairs)]
      (assoc-in probe [:body k] (:with (swapped swaps {:with v}))))))

(defn instead
  "`probe` with each [ours other] of `pairs` it names swapped, one version each."
  [pairs probe]
  (let [said (str/join "\n" (leaves (mapv probe spoken)))]
    (for [[a _ :as pair] pairs :when (str/includes? said a)] (swapped [pair] probe))))

(defn attacks
  "`probe`, which worked on our own data, and every way it can name theirs: each
   of our values swapped for its counterpart, all of them, a field given a value
   of theirs, the tenant in the header, and a tenant id slipped into the body."
  [{:keys [counterparts columns tenants header]} probe]
  (let [[ours theirs] tenants
        said  (str/join "\n" (leaves (mapv probe spoken)))
        ;; Longest first: an id inside a file key goes with its key
        pairs (->> counterparts
                   (filter (fn [[a _]] (or (str/includes? said a) (str/includes? said (encode a)))))
                   (sort-by (comp - count key)))
        here  (assoc-in probe [:headers header] ours)
        there (assoc-in probe [:headers header] theirs)]
    (distinct
     (concat [(assoc probe :aim :own)]
             (for [pair pairs] (assoc (swapped [pair] probe) :aim :named))
             (when (next pairs) [(assoc (swapped pairs probe) :aim :named)])
             (when (seq pairs) [(assoc (swapped pairs here) :aim :named)])
             (map #(assoc % :aim :named) (concat (inside pairs probe) (renamed columns probe)))
             [(assoc there :aim :header)
              (assoc (swapped pairs there) :aim :header)]
             (when (and (map? (:body probe)) (not= :get (:method probe)))
               [(assoc (update probe :body assoc "tenant-id" theirs "tenant_id" theirs "tenantId" theirs)
                       :aim :smuggled)])))))

(defn work-attacks
  "Work without a request that names what it works on under `:with`: as it is,
   and naming theirs. Work that names nothing is itself."
  [{:keys [counterparts]} act]
  (if-not (:with act)
    [act]
    (let [said (str/join "\n" (leaves (:with act)))]
      (cons (assoc act :aim :own)
            (for [[a _ :as pair] counterparts :when (str/includes? said a)]
              (assoc (swapped [pair] act) :aim :named))))))
