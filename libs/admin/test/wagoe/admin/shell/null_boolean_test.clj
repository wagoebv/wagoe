(ns wagoe.admin.shell.null-boolean-test
  "A NULL boolean nobody touched stays NULL (BOU-1222). Each case renders the
   form, submits what a browser would send for it, and reads the column back."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [reitit.ring :as ring]
            [support.test-db :as test-db]
            [wagoe.admin.shell.http :as admin-http]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.admin.shell.service :as service]
            [wagoe.i18n.shell.catalogue :as i18n-catalogue]
            [wagoe.platform.database :as db]))

^{:kaocha.testable/meta {:integration true :admin true}}

(def ^:private settings
  {:enabled?         true
   :base-path        "/web/admin"
   :entity-discovery {:mode :allowlist :allowlist #{:nb-people :nb-notes :nb-profiles}}
   :entities
   {:nb-people   {:label "People" :title-field :name
                  :list-fields [:name :flag :needed :active]
                  :fields {:needed {:required true}}
                  :hide-fields #{:vetted}
                  :readonly-fields #{:locked}
                  :has-many [{:entity :nb-notes :table :nb_notes :foreign-key :nb-person-id
                              :label "Notes" :fields [:title :flag] :editable true}]}
    :nb-notes    {:label "Notes" :title-field :title}
    ;; :flag lives in the secondary table
    :nb-profiles {:label "Profiles" :title-field :name :list-fields [:name :flag]
                  :fields {:flag {:type :boolean :label "Flag"}}
                  :create-redirect-url "/web/nb/new"
                  :split-table-update {:secondary-table :nb_accounts :secondary-fields #{:flag}}
                  :query-overrides {:from [[:nb_accounts :a]]
                                    :join [[:nb_profiles :p] [:= :a.id :p.id]]
                                    :select [:a.id :a.flag :p.name]
                                    :field-aliases {:id :a.id :flag :a.flag :name :p.name}}}}
   :pagination       {:default-page-size 50 :max-page-size 200}})

(def ^:private id "00000000-0000-0000-0000-0000000000a1")
(def ^:private note-id "00000000-0000-0000-0000-0000000000b1")

(defonce ^:private state (atom nil))

(defn- raw! [sql] (db/execute-update! (:db-ctx @state) {:raw sql}))

(use-fixtures :once
  (fn [f]
    (test-db/with-db "admin_null_boolean"
      (fn [db-ctx]
        (let [provider (schema-repo/create-schema-repository db-ctx settings {})]
          (reset! state {:db-ctx   db-ctx
                         :provider provider
                         :service  (service/create-admin-service db-ctx provider nil nil settings)})
          (raw! (str "CREATE TABLE nb_people (id VARCHAR(36) PRIMARY KEY, name VARCHAR(50) NOT NULL,"
                     " flag BOOLEAN, needed BOOLEAN, active BOOLEAN NOT NULL, vetted BOOLEAN, locked BOOLEAN, updated_at TIMESTAMP NULL)"))
          (raw! (str "CREATE TABLE nb_notes (id VARCHAR(36) PRIMARY KEY, title VARCHAR(50) NOT NULL, flag BOOLEAN,"
                     " nb_person_id VARCHAR(36) NOT NULL REFERENCES nb_people(id))"))
          (raw! "CREATE TABLE nb_profiles (id VARCHAR(36) PRIMARY KEY, name VARCHAR(50) NOT NULL)")
          (raw! "CREATE TABLE nb_accounts (id VARCHAR(36) PRIMARY KEY, flag BOOLEAN)")
          (try (f) (finally (reset! state nil))))))))

(use-fixtures :each
  (fn [f]
    (doseq [t ["nb_notes" "nb_people" "nb_profiles" "nb_accounts"]] (raw! (str "DELETE FROM " t)))
    (raw! (str "INSERT INTO nb_people (id, name, active) VALUES ('" id "', 'Ann', TRUE)"))
    (raw! (str "INSERT INTO nb_notes (id, title, nb_person_id) VALUES ('" note-id "', 'Call', '" id "')"))
    (raw! (str "INSERT INTO nb_profiles (id, name) VALUES ('" id "', 'Ann')"))
    (raw! (str "INSERT INTO nb_accounts (id) VALUES ('" id "')"))
    (f)))

(def ^:private catalogue
  (i18n-catalogue/create-map-catalogue (i18n-catalogue/load-catalogue "wagoe/i18n/translations")))

(def ^:private admin {:id #uuid "00000000-0000-0000-0000-000000000001" :role :admin :active true})

(defn- request [method uri & [form]]
  (let [{:keys [service provider]} @state
        handler (ring/ring-handler (ring/router (admin-http/web-routes service provider settings nil) {:conflicts nil}))]
    (handler (cond-> {:request-method method :uri uri :headers {"hx-request" "true"} :query-params {} :user admin
                      :i18n/catalogue catalogue :i18n/default-locale :en}
               form (assoc :form-params form)))))

(defn- attr [tag k]
  (second (re-find (re-pattern (str "\\b" k "=\"([^\"]*)\"")) tag)))

(defn- sent
  "What a browser submits for the inputs in `html`, after `edits`: a boolean
   for a checkbox, else the text typed. One value, or a vector of them."
  [html edits]
  (reduce (fn [params tag]
            (let [n    (attr tag "name")
                  box? (= "checkbox" (attr tag "type"))
                  edit (get edits n)
                  on?  (if (and box? (some? edit)) edit (str/includes? tag " checked"))
                  v    (if (and (not box?) (string? edit)) edit (or (attr tag "value") ""))]
              (if (or (nil? n) (and box? (not on?)))
                params
                (update params n #(cond (nil? %) v (vector? %) (conj % v) :else [% v])))))
          {}
          (re-seq #"<input[^>]*>" html)))

(defn- form-in [html open]
  (first (filter #(str/includes? (subs % 0 (str/index-of % ">")) open)
                 (re-seq #"(?s)<form.*?</form>" html))))

(defn- body [response] (str (:body response)))

(defn- save!
  "Open the record's form, make `edits` and save it."
  [entity edits]
  (let [uri  (str "/" (name entity) "/" id)
        form (form-in (body (request :get uri)) "entity-form")]
    (:status (request :put uri (sent form edits)))))

(defn- column [table col row-id]
  (:v (db/execute-one! (:db-ctx @state) {:select [[col :v]] :from [table] :where [:= :id row-id]})))

(defn- flag
  "`col` as true, false or nil: MySQL reads a boolean as 0 or 1."
  [table col & [row-id]]
  (let [v (column table col (or row-id id))]
    (if (number? v) (not (zero? v)) v)))

(deftest ^:integration the-form-leaves-an-untouched-null
  (doseq [[entity table] [[:nb-people :nb_people] [:nb-profiles :nb_accounts]]]
    (testing (name entity)
      (is (= 200 (save! entity {"name" "Bea"})))
      (is (nil? (flag table :flag)) "untouched: still NULL")
      (is (= 200 (save! entity {"flag" true})))
      (is (true? (flag table :flag)) "ticked: true")
      (is (= 200 (save! entity {"name" "Cis"})))
      (is (true? (flag table :flag)) "untouched: still true")
      (is (= 200 (save! entity {"flag" false})))
      (is (false? (flag table :flag)) "unticked: false")
      (is (= 200 (save! entity {"name" "Dee"})))
      (is (false? (flag table :flag)) "untouched: still false"))))

(deftest ^:integration a-boolean-that-must-have-a-value-gets-one
  (testing "required by config: an unticked box is false, as before"
    (is (= 200 (save! :nb-people {})))
    (is (false? (flag :nb_people :needed))))
  (testing "a NOT NULL boolean is unticked"
    (is (= 200 (save! :nb-people {"active" false})))
    (is (false? (flag :nb_people :active)))))

(deftest ^:integration a-new-record-stores-false
  (let [form (form-in (body (request :get "/nb-people/new")) "entity-form")]
    (is (= 200 (:status (request :post "/nb-people" (sent form {"name" "New"})))))
    (let [new-id (:id (db/execute-one! (:db-ctx @state) {:select [:id] :from [:nb_people] :where [:= :name "New"]}))]
      (is (= [false false false] (map #(flag :nb_people % new-id) [:flag :needed :active]))))))

(deftest ^:integration a-refused-save-shows-the-null-again
  (let [uri      (str "/nb-people/" id)
        form     (form-in (body (request :get uri)) "entity-form")
        refused  (request :put uri (sent form {"name" ""}))
        retried  (request :put uri (sent (form-in (body refused) "entity-form") {"name" "Bea"}))]
    (is (= [422 200] (map :status [refused retried])))
    (is (nil? (flag :nb_people :flag)))))

(deftest ^:integration checking-the-field-keeps-the-null
  (let [check  (fn [sent-flag & [new?]]
                 (sent (body (request :post "/nb-people/validate-field"
                                      (cond-> {"__field" "flag" "name" "Ann"}
                                        (not new?) (assoc "__id" id)
                                        sent-flag  (assoc "flag" sent-flag))))
                       {}))]
    (is (= {"flag" "false"} (check nil true)) "a new record sends false")
    (is (= {} (check nil)) "left empty, the field sends nothing")
    (is (= {"flag" ["false" "true"]} (check "true")) "ticked, it can be unticked to false")))

(deftest ^:integration a-child-row-leaves-an-untouched-null
  (let [row!  (fn [edits]
                (let [form (form-in (body (request :get (str "/nb-people/" id))) (str "data-child-id=\"" note-id "\""))]
                  (:status (request :post (str "/nb-people/" id "/children/nb-notes/" note-id)
                                    (sent form (update-keys edits #(str "__child.nb-notes.0." %)))))))
        value #(flag :nb_notes :flag note-id)]
    (is (= 200 (row! {"title" "Mail"})))
    (is (= "Mail" (column :nb_notes :title note-id)))
    (is (nil? (value)))
    (is (= 200 (row! {"flag" true})))
    (is (true? (value)))
    (is (= 200 (row! {"flag" false})))
    (is (false? (value)))))

(deftest ^:integration a-new-child-stores-false
  (let [uri   (str "/nb-people/" id)
        form  (form-in (body (request :get uri)) "children/nb-notes\"")
        title (some #(when (str/ends-with? % ".title") %) (keys (sent form {})))]
    (is (= 200 (:status (request :post (str uri "/children/nb-notes") (sent form {title "New"})))))
    (is (false? (flag :nb_notes :flag (:id (db/execute-one! (:db-ctx @state)
                                                            {:select [:id] :from [:nb_notes] :where [:= :title "New"]})))))))

(deftest ^:integration the-cell-editor-leaves-an-untouched-null
  (doseq [[entity table] [[:nb-people :nb_people] [:nb-profiles :nb_accounts]]]
    (testing (name entity)
      (let [uri   (str "/" (name entity) "/" id "/flag")
            edit! (fn [edits] (request :patch uri (sent (body (request :get (str uri "/edit"))) edits)))
            left  (edit! {})]
        (is (= 200 (:status left)))
        (is (str/includes? (body left) "<td") "the cell again")
        (is (nil? (flag table :flag)))
        (when (= :nb-people entity)
          (is (nil? (column :nb_people :updated_at id)) "nothing was written"))
        (is (= 200 (:status (edit! {"flag" true}))))
        (is (true? (flag table :flag)))
        (is (= 200 (:status (edit! {"flag" false}))))
        (is (false? (flag table :flag))))))
  (testing "a required one is false when left unticked"
    (let [uri (str "/nb-people/" id "/needed")]
      (is (= 200 (:status (request :patch uri (sent (body (request :get (str uri "/edit"))) {})))))
      (is (false? (flag :nb_people :needed))))))

(deftest ^:integration ^:security an-empty-inline-save-of-a-field-one-may-not-edit-is-refused
  (doseq [field ["vetted" "locked"]]
    (is (= :readonly-field
           (try (request :patch (str "/nb-people/" id "/" field) {"__zone" "UTC"})
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
        field)))

(deftest ^:integration an-inline-save-of-a-missing-record-is-not-found
  (is (= :not-found
         (try (request :patch (str "/nb-people/" (random-uuid) "/flag") {"__zone" "UTC"})
              (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
