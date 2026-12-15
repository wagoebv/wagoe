(ns wagoe.admin.core.forms-test
  (:require [wagoe.admin.core.forms :as forms]
            [wagoe.user.schema :as user-schema]
            [clojure.test :refer [deftest is testing]]))

^{:kaocha.testable/meta {:unit true :admin true}}

(def ^:private invoice
  {:editable-fields [:number :token]
   :fields          {:number {:widget :text-input} :token {:widget :hidden}}
   :has-many        [{:entity :lines :foreign-key :invoice_id :label "Lines" :editable true :min 1}
                     {:entity :notes :foreign-key :invoice-id :label "Notes" :editable true}
                     {:entity :tags :foreign-key :invoice-id :label "Tags" :min 1}]})

(def ^:private configs
  {:lines {:label "Lines" :editable-fields [:invoice-id :description :billable]
           :fields {:description {:type :string} :billable {:type :boolean}}}
   :notes {:editable-fields [:invoice-id :body]}
   :tags  {:editable-fields [:invoice-id :name]}})

(deftest ^:unit off-form-errors-test
  (is (= {:status ["Field is required"] :token ["x"]}
         (forms/off-form-errors invoice {:number ["x"] :status ["Field is required"] :token ["x"]}))
      "a hidden input is not shown either"))

(deftest ^:unit nested-relationships-test
  (let [[lines :as rels] (forms/nested-relationships invoice configs)]
    (testing "only an editable has-many with a :min is created with its parent"
      (is (= [:lines] (map :entity rels))))
    (testing "its row is the child's form without the foreign key"
      (is (= [:description :billable] (:fields lines)))
      (is (= :invoice-id (:fk lines))))
    (testing "not when the child has its own create flow, or none"
      (is (empty? (forms/nested-relationships invoice (assoc-in configs [:lines :create-redirect-url] "/x"))))
      (is (empty? (forms/nested-relationships invoice (assoc-in configs [:lines :permissions :create] false))))
      (is (empty? (forms/nested-relationships invoice (dissoc configs :lines)))))))

(deftest ^:unit split-child-params-test
  (let [[parent rows] (forms/split-child-params
                       {"number"                        "INV-1"
                        (forms/child-param :lines 10 :description) "second"
                        (forms/child-param :lines 2 :description)  "first"
                        (forms/child-param :lines 2 :billable)     "true"
                        :__child.lines.3.description    ""})]
    (is (= {"number" "INV-1"} parent) "the parent keeps only its own fields")
    (is (= [["2" {"description" "first" "billable" "true"}]
            ["3" {"description" ""}]
            ["10" {"description" "second"}]]
           (get rows :lines))
        "rows in index order, keyword keys too")))

(deftest ^:unit too-few-test
  (let [rels (forms/nested-relationships invoice configs)
        row  (fn [d] {"description" d "billable" "false"})]
    (testing "a blank row does not count, whatever its checkbox says"
      (is (= {:lines {:min 1 :count 0 :label "Lines"}}
             (forms/too-few rels {:lines [["0" (row "")]]}))))
    (is (= {:lines {:min 1 :count 0 :label "Lines"}} (forms/too-few rels {})))
    (is (= {} (forms/too-few rels {:lines [["0" (row "Hours")]]})))))

(deftest ^:unit a-row-index-that-is-not-a-small-number-is-dropped
  ;; parse-long answered nil for it, and padding the rows threw: a 500.
  (let [[parent rows] (forms/split-child-params
                       {"number"                                          "INV-1"
                        "__child.lines.99999999999999999999.description" "x"
                        "__child.lines.-1.description"                    "x"
                        "__child.lines.1234567890.description"            "x"
                        (forms/child-param :lines 999999999 :description) "kept"})]
    (is (= {"number" "INV-1"} parent) "not a parent field either")
    (is (= [["999999999" {"description" "kept"}]] (:lines rows)))))

(deftest ^:unit duplicate-row-test
  (let [[rel] (forms/nested-relationships invoice configs)]
    (testing "one row"
      (is (not (forms/duplicate-row? rel {"description" "a" "billable" "false"})))
      (is (not (forms/duplicate-row? rel {"description" "a" "billable" ["false" "true"]}))
          "a checked checkbox sends its hidden field too"))
    (testing "two rows under one index send a field twice"
      (is (forms/duplicate-row? rel {"description" ["a" "b"]}))
      (is (forms/duplicate-row? rel {"billable" ["false" "false"]}))
      (is (forms/duplicate-row? rel {"billable" ["false" "true" "false"]})))))

(deftest ^:unit too-many-test
  (let [rels (forms/nested-relationships invoice configs)
        rows (fn [n] {:lines (vec (for [i (range n)] [(str i) {"description" "x"}]))})]
    (is (= {} (forms/too-many rels (rows forms/max-child-rows))))
    (is (= {:lines {:max forms/max-child-rows :count (inc forms/max-child-rows) :label "Lines"}}
           (forms/too-many rels (rows (inc forms/max-child-rows)))))))

(deftest ^:unit a-file-input-left-empty-leaves-its-row-blank
  (let [rels (forms/nested-relationships invoice configs)
        row  (fn [filename] {"description" "" "billable" "false" "file" {:filename filename}})]
    (is (= 0 (:count (:lines (forms/too-few rels {:lines [["0" (row "")]]})))))
    (is (= {} (forms/too-few rels {:lines [["0" (row "a.pdf")]]})))))

(def ^:private account
  {:fields {:address {:type :json :object [{:name :street} {:name :number :type :int} {:name :main :type :boolean}]}
            :ids     {:type :json :records [{:name :type} {:name :value :type :decimal}]}
            :extra   {:type :json}}})

(deftest ^:unit gather-json-params-test
  (testing "an object's inputs become one map, records one list in row order"
    (is (= {"address" {"street" "Main" "number" "1"}
            "ids"     [{"type" "a"} {"type" "b"} {"type" "c"}]
            "name"    "x"}
           (forms/gather-json-params account {"address.street" "Main" "address.number" "1"
                                              "ids.10.type" "c" "ids.2.type" "b" "ids.0.type" "a"
                                              "name" "x"}))))
  (testing "a key the field does not declare is left alone"
    (is (= {"address.city" "X"} (forms/gather-json-params account {"address.city" "X"}))))
  (testing "a records field marked on the form with no rows is emptied"
    (is (= {"ids" []} (forms/gather-json-params account {"ids" ""})))))

(deftest ^:unit json-value-test
  (let [address (get-in account [:fields :address])
        ids     (get-in account [:fields :ids])]
    (testing "an object keeps its declared keys, typed"
      (is (= [{"street" "Main" "number" 1 "main" true}]
             (forms/json-value address {"street" "Main" "number" "1" "main" ["false" "true"] "other" "x"}))))
    (testing "an object with nothing typed but a checkbox is nil"
      (is (= [nil] (forms/json-value address {"street" "" "main" "false"}))))
    (testing "a blank record is left out"
      (is (= [[{"type" "kvk" "value" 1.5M}]]
             (forms/json-value ids [{"type" "kvk" "value" "1.5"} {"type" "" "value" ""}]))))
    (testing "a bad number names its key"
      (is (= [nil [:t :admin/json-key-not-int {:key "number"}]] (forms/json-value address {"number" "x"})))
      (is (= [nil [:t :admin/json-key-not-decimal {:key "value"}]] (forms/json-value ids [{"value" "x"}]))))
    (testing "a value of the wrong shape is refused"
      (is (= [nil [:t :admin/json-shape-invalid]] (forms/json-value ids {"type" "x"}))))
    (testing "text is checked and kept"
      (is (= ["{\"a\": 1}"] (forms/json-value {:type :json} "{\"a\": 1}")))
      (is (= [nil [:t :admin/json-invalid]] (forms/json-value {:type :json} "{a")))
      (is (= [nil] (forms/json-value {:type :json} "  "))))))

(deftest ^:unit json-value-of-checkboxes-only-test
  (let [flags {:type :json :object [{:name :on :type :boolean}]}]
    (is (= [{"on" true}] (forms/json-value flags {"on" ["false" "true"]})) "a ticked box is content")
    (is (= [nil] (forms/json-value flags {"on" "false"})))))

(deftest ^:unit rows-added-later-sort-last-test
  (is (= ["a" "b" "c"]
         (map #(get % "type")
              (get (forms/gather-json-params account {"ids.0.type" "a"
                                                      "ids.1765440000000123.type" "b"
                                                      "ids.1765440000001007.type" "c"})
                   "ids")))))

(deftest ^:unit a-write-is-checked-against-the-apps-schema
  ;; BOU-1171: only "required" was checked; an invalid email reached the database
  (let [schema [:map
                [:email [:re {:error/message "must be a valid IBAN-style address"} #".+@.+\..+"]]
                [:country [:re #"^[A-Z]{2}$"]]
                [:price :double]
                [:role [:maybe [:enum :admin]]]
                [:prefs [:map [:a :int]]]
                [:note {:optional true} :string]]
        fields {:email {:type :string} :country {} :price {:type :decimal}
                :role {:type :enum :options [[:admin "Admin"] [:user "User"]]} :prefs {:type :json}}]
    (testing "one message per text field, in the schema's own words"
      (let [errors (forms/schema-errors schema {:email "nope" :country "nl" :other "x"} fields)]
        (is (= {:email ["Must be a valid IBAN-style address"]} (select-keys errors [:email])))
        (is (= #{:email :country} (set (keys errors))))
        (is (string? (first (:country errors))))))
    (testing "what the form's parser or options already constrain is not checked"
      (is (= {} (forms/schema-errors schema {:price 1.5M :role "user" :prefs "{\"a\": 1}"} fields))))
    (testing "a blank or absent value is left to the required check"
      (is (= {} (forms/schema-errors schema {:email "" :country nil} fields))))
    (testing "no schema, or one malli cannot read, checks nothing"
      (is (= {} (forms/schema-errors nil {:email "nope"} fields)))
      (is (= {} (forms/schema-errors :no/such-schema {:email "nope"} fields))))))

(deftest ^:unit the-shipped-user-schema-accepts-a-non-admin-user
  ;; The User schema's role is narrower than the table's: the admin's options govern it
  (is (= {} (forms/schema-errors user-schema/User
                                 {:email "a@b.nl" :name "Ann" :role "user"}
                                 {:email {:type :string} :name {:type :string}
                                  :role {:type :enum :options [[:admin "Admin"] [:user "User"]]}}))))

(deftest ^:unit linkable-test
  (let [rel   {:entity :tasks :foreign-key :project_id :editable true}
        child {:fields {:project-id {:type :uuid} :title {:type :string}}}]
    (is (true? (forms/linkable? rel child)) "an editable has-many whose foreign key may be empty")
    (testing "not when"
      (doseq [[why r c] [["not editable" (dissoc rel :editable) child]
                         ["no child config" rel nil]
                         ["written by a :writer" rel (assoc child :writer :tasks)]
                         ["split over tables" rel (assoc child :split-table-update {})]
                         ["the key is not a field" rel (update child :fields dissoc :project-id)]
                         ["the key is required" rel (assoc-in child [:fields :project-id :required] true)]]]
        (is (false? (forms/linkable? r c)) why)))))
