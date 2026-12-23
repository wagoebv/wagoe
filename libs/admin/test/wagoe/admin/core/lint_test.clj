(ns wagoe.admin.core.lint-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wagoe.admin.core.lint :as sut]))

(def ^:private clean
  "Facts about one entity that break no rule."
  {:entities  {:users {:table-name  :users
                       :list-fields [:email :name]
                       :hide-fields #{:password-hash}
                       :fields      {:email {} :name {}}
                       :has-many    [{:entity :notes :foreign-key :user-id}]
                       :detail-tabs 'app.ui/tabs}
               :notes {:list-fields [:body]}}
   :files     {"users.edn" #{:users} "notes.edn" #{:notes}}
   :included  #{"users.edn" "notes.edn"}
   :allowlist #{:users :notes}
   :columns   {:users #{:id :email :name :password-hash}
               :notes #{:id :body :user-id}}
   :resolves? #{'app.ui/tabs}})

(defn- rules-of [facts] (set (map :rule (sut/lint facts))))

(deftest ^:unit clean-facts-find-nothing
  (is (empty? (sut/lint clean))))

(deftest ^:unit each-rule-finds-its-case
  (testing "ADM-001 a secret column shown"
    (let [[f :as fs] (sut/lint (update-in clean [:entities :users :hide-fields] disj :password-hash))]
      (is (= [:ADM-001] (map :rule fs)))
      (is (= :fail (:severity f)))
      (is (re-find #"password-hash" (:fix f)))))
  (testing "ADM-001 also on the split table's columns, and on a pattern the app adds"
    (is (= #{:ADM-001}
           (rules-of (-> clean
                         (assoc-in [:entities :users :split-table-update :secondary-table] :auth_users)
                         (assoc-in [:columns :auth-users] #{:mfa-secret})))))
    (is (= #{:ADM-001}
           (rules-of (-> clean
                         (update-in [:columns :notes] conj :pin)
                         (assoc :secret-patterns [#"pin"]))))))
  (testing "ADM-002 a file nothing includes"
    (is (= #{:ADM-002} (rules-of (update clean :files assoc "old.edn" #{})))))
  (testing "an allowlisted entity needs no file, and may be a :has-many child"
    (is (empty? (sut/lint (-> clean
                              (update :allowlist conj :orders)
                              (assoc-in [:columns :orders] #{:id :user-id})
                              (update-in [:entities :users :has-many] conj {:entity :orders :foreign-key :user-id}))))))
  (testing "ADM-004 defined in two files"
    (is (= #{:ADM-004} (rules-of (-> clean (update :files assoc "users2.edn" #{:users}) (update :included conj "users2.edn"))))))
  (testing "ADM-005 a field that is no column, wherever it is named"
    (doseq [[k v] [[:list-fields [:nmae]] [:search-fields [:nmae]] [:field-order [:nmae]]
                   [:hide-fields #{:password-hash :nmae}] [:readonly-fields #{:nmae}]
                   [:fields {:nmae {}}] [:field-groups [{:id :g :fields [:nmae]}]]]]
      (let [[f :as fs] (sut/lint (assoc-in clean [:entities :users k] v))]
        (is (= [:ADM-005] (map :rule fs)) (str k))
        (is (= (first (:path f)) k)))))
  (testing "ADM-006 a table that does not exist"
    (is (= #{:ADM-006} (rules-of (update clean :columns dissoc :notes)))))
  (testing "ADM-007 :has-many to no entity, or on no column"
    (is (= #{:ADM-007} (rules-of (assoc-in clean [:entities :users :has-many] [{:entity :orders :foreign-key :user-id}]))))
    (is (= #{:ADM-007} (rules-of (assoc-in clean [:entities :users :has-many 0 :foreign-key] :owner-id))))
    (is (= #{:ADM-007} (rules-of (assoc-in clean [:entities :users :has-many] [{:table :order_itemz :foreign-key :order-id}])))))
  (testing "ADM-008 :detail-tabs or :owner that does not resolve"
    (is (= #{:ADM-008} (rules-of (assoc clean :resolves? #{}))))
    (is (= [[:owner]] (map :path (sut/lint (assoc-in clean [:entities :users :owner] 'app.user/entity)))))))

(deftest ^:unit an-entity-ignores-a-rule-with-a-reason
  (let [facts (update-in clean [:entities :users :list-fields] conj :nmae)]
    (is (= #{:ADM-005} (rules-of facts)))
    (is (empty? (sut/lint (update-in facts [:entities :users]
                                     vary-meta assoc :wagoe/lint-ignore {:ADM-005 "computed column"}))))))

(deftest ^:unit every-finding-fails-and-says-the-fix
  (doseq [facts [(update-in clean [:entities :users :hide-fields] disj :password-hash)
                 (update clean :files assoc "old.edn" #{})
                 (-> clean (update :files assoc "users2.edn" #{:users}) (update :included conj "users2.edn"))
                 (update-in clean [:entities :users :list-fields] conj :nmae)
                 (update clean :columns dissoc :notes)
                 (assoc-in clean [:entities :users :has-many 0 :foreign-key] :owner-id)
                 (assoc clean :resolves? #{})]
          f (sut/lint facts)]
    (is (= :fail (:severity f)) (str (:rule f)))
    (is (seq (:fix f)) (str (:rule f)))
    (is (seq (:message f)) (str (:rule f)))))

(deftest ^:unit ^:security secret-columns-are-the-ones-the-admin-would-show
  (testing "what secret-keys names, and a hash of a token, are secrets"
    (doseq [col [:password :credentials :api-keys :mfa-secret :refresh-token :reset-token-hash
                 :mfa-backup-codes :salt :token :api-key-hash]]
      (is (= [:ADM-001] (map :rule (sut/lint (update-in clean [:columns :users] conj col)))) (str col))))
  (testing "plain columns are not"
    (is (empty? (sut/lint (update-in clean [:columns :users] into
                                     #{:search-vector :tenant-id :user-id :keyboard :idempotency-key}))))))

(deftest ^:unit ^:security a-hidden-column-must-not-be-listed-or-searched
  (doseq [k [:list-fields :search-fields]]
    (let [fs (sut/lint (update-in clean [:entities :users k] conj :password-hash))]
      (is (= [[:ADM-001 [k]]] (map (juxt :rule :path) fs)) (str k))))
  (testing "a secret listed and not hidden is reported twice: unhidden, and listed"
    (is (= [[:ADM-001 [:hide-fields]] [:ADM-001 [:list-fields]]]
           (map (juxt :rule :path)
                (sut/lint (-> clean
                              (update-in [:columns :users] conj :mfa-secret)
                              (update-in [:entities :users :list-fields] conj :mfa-secret))))))))

(deftest ^:unit fields-the-admin-shows-without-a-column-are-no-dangling-field
  ;; A has-many's count and a many-to-many's links, configured or detected
  ;; from the allowlist, and a :query-overrides alias
  (is (empty? (sut/lint (-> clean
                            (update :allowlist into [:groups :invoice-lines])
                            (update-in [:entities :users :list-fields] into
                                       [:notes :notes-by-author-id :groups :invoice-lines :company])
                            (assoc-in [:entities :users :query-overrides :field-aliases] {:company :c.name})))))
  (is (= #{:ADM-005} (rules-of (update-in clean [:entities :users :list-fields] conj :orders-by-user-id)))
      "a -by- form of an entity nobody registered is still dangling"))

(deftest ^:unit an-ignore-needs-a-reason
  (let [facts (update-in clean [:entities :users :list-fields] conj :nmae)
        with  #(update-in facts [:entities :users] vary-meta assoc :wagoe/lint-ignore %)]
    (is (= #{:ADM-005} (rules-of (with {:ADM-005 nil}))))
    (is (= #{:ADM-005} (rules-of (with {:ADM-005 " "}))))
    (is (= #{:ADM-005} (rules-of (with #{:ADM-005}))))))

(defn- found [facts rule] (filter #(= rule (:rule %)) (sut/lint facts)))

(deftest ^:unit every-rule-fails-the-check
  (is (= #{:fail} (set (map :severity sut/rules)))))

(deftest ^:unit adm-009-a-type-or-options-the-schema-says
  (let [facts (-> clean
                  (assoc-in [:entities :users :fields :name] {:type :string})
                  (assoc-in [:entities :users :fields :theme] {:type :enum :options [[:light "Light"] :dark]})
                  (assoc-in [:entities :users :fields :role] {:type :enum :options [[:admin "A"] [:user "U"]]})
                  (assoc :schemas {:users [:map [:name [:string {:max 80}]]
                                           [:theme {:optional true} [:maybe [:enum :light :dark]]]
                                           [:role [:enum :admin]]]}))]
    (is (= #{[:fields :name :type] [:fields :theme :type] [:fields :theme :options] [:fields :role :type]}
           (set (map :path (found facts :ADM-009))))
        "options that differ from the enum are no repeat")
    (is (empty? (filter #(= [:fields :theme :options] (:path %))
                        (found (assoc-in facts [:entities :users :fields :theme :options]
                                         [[:light [:t :theme/light]] [:dark [:t :theme/dark]]]) :ADM-009)))
        "nor are labels of their own")
    (is (empty? (found (-> facts
                           (update-in [:entities :users :fields] select-keys [:name])
                           (assoc-in [:entities :users :fields :name :type] :int)
                           (assoc :column-info {:users {:name {:type "VARCHAR(9)"}}})
                           (assoc-in [:schemas :users] [:map [:name :int]])) :ADM-009))
        "nor is a type the column does not take from the schema")
    (is (empty? (found (-> facts
                           (assoc-in [:entities :users :fields] {:reset-token {:type :instant}})
                           (assoc-in [:schemas :users] [:map [:reset-token 'inst?]])) :ADM-009))
        "nor a secret-looking field's, which keeps its column's type")
    (is (empty? (found (dissoc facts :schemas) :ADM-009)) "no schema, no finding")))

(deftest ^:unit adm-009-reads-each-schema-type
  (doseq [[schema same other] [[:int :int :string] [:boolean :boolean :int] [:uuid :uuid :string]
                               ['inst? :instant :date] [[:re #"x"] :string :text] [[:maybe [:string {:max 80}]] :string :text]]]
    (let [facts (fn [t] (-> clean
                            (assoc-in [:entities :users :fields :name] {:type t})
                            (assoc :schemas {:users [:map [:name schema]]})))]
      (is (= 1 (count (found (facts same) :ADM-009))) (str schema " says " same))
      (is (empty? (found (facts other) :ADM-009)) (str schema " does not say " other))))
  (testing "a string without a maximum may be a long text, so :type says more"
    (is (empty? (found (-> clean
                           (assoc-in [:entities :users :fields :name] {:type :string})
                           (assoc :schemas {:users [:map [:name :string]]})) :ADM-009))))
  (testing "an enum with properties"
    (is (= 1 (count (found (-> clean
                               (assoc-in [:entities :users :fields :name] {:options [:a :b]})
                               (assoc :schemas {:users [:map [:name [:enum {:title "T"} :a :b]]]}))
                           :ADM-009))))))

(deftest ^:unit adm-010-contradictions
  (testing "grouped and hidden"
    (is (= [[:field-groups 0 :fields]]
           (map :path (found (assoc-in clean [:entities :users :field-groups]
                                       [{:id :a :fields [:email :password-hash]}])
                             :ADM-010)))))
  (testing "readonly, yet a create must set it"
    (let [facts (-> clean
                    (assoc-in [:entities :users :readonly-fields] #{:id :created-at :name})
                    (assoc :column-info {:users {:id {:required? true} :created-at {:required? true} :name {:required? true}}}))]
      (is (= ["name"] (map #(re-find #"name" (:message %)) (found facts :ADM-010)))
          "not :id or :created-at, which the admin fills itself")
      (is (empty? (found (assoc-in facts [:entities :users :create-redirect-url] "/x") :ADM-010))
          "not when the admin does not create it")
      (is (empty? (found (assoc-in facts [:entities :users :permissions :create] false) :ADM-010)))
      (is (empty? (found (assoc-in facts [:column-info :users :name :required?] false) :ADM-010)))
      (is (= 1 (count (found (-> facts
                                 (assoc-in [:entities :users :readonly-fields] #{:email})
                                 (assoc-in [:entities :users :split-table-update :secondary-table] :auth_users)
                                 (assoc-in [:column-info :auth-users :email :required?] true))
                             :ADM-010)))
          "on the split table too")))
  (testing "searched, but no text"
    (let [facts (-> clean
                    (assoc-in [:entities :users :search-fields] [:email :id])
                    (assoc :column-info {:users {:email {:type "CHARACTER VARYING"} :id {:type "UUID"}}}))]
      (is (= 1 (count (found facts :ADM-010))))
      (is (re-find #":id" (:message (first (found facts :ADM-010)))))))
  (testing ":field-order repeating or contradicting :field-groups"
    (let [grouped (assoc-in clean [:entities :users :field-groups] [{:id :a :fields [:email :name]}])]
      (is (re-find #"as :field-groups does"
                   (:message (first (found (assoc-in grouped [:entities :users :field-order] [:email :name :id]) :ADM-010)))))
      (is (re-find #"unlike"
                   (:message (first (found (assoc-in grouped [:entities :users :field-order] [:name :email]) :ADM-010)))))
      (is (empty? (found (assoc-in grouped [:entities :users :field-order] [:id]) :ADM-010))
          "a :field-order of only ungrouped fields says nothing twice")
      (let [two (assoc-in clean [:entities :users :field-groups] [{:id :a :fields [:email]} {:id :b :fields [:name]}])]
        (is (= [[:field-order]] (map :path (found (assoc-in two [:entities :users :field-order] [:email :name]) :ADM-010))))
        (is (empty? (found (update-in two [:entities :users] assoc :field-order [:name :email] :detail-fields [:name :email]) :ADM-010))
            "with :detail-fields the drawer has its own order")
        (is (re-find #"unlike" (:message (first (found (assoc-in two [:entities :users :field-order] [:name :email]) :ADM-010)))))))))

(deftest ^:unit adm-011-untranslated
  (let [facts (-> clean
                  (assoc-in [:entities :users :label] "Users")
                  (assoc-in [:entities :users :fields :email :label] [:t :admin/email])
                  (assoc :translations {:en #{:admin/email} :nl #{}}))]
    (is (= #{[[:label] nil] [[:fields :email :label] "nl"]}
           (set (map (juxt :path #(re-find #"nl" (:message %))) (found facts :ADM-011)))))
    (is (empty? (found (assoc-in clean [:entities :users :label] "Users") :ADM-011))
        "a string label in a config without markers is no mix")
    (is (= [[:label]] (map :path (found (dissoc facts :translations) :ADM-011)))
        "without catalogues no marker is checked")
    (is (some #{[:field-groups 0 :label]}
              (map :path (found (assoc-in facts [:entities :users :field-groups] [{:id :a :label "A" :fields []}]) :ADM-011)))
        "a group's string label too")
    (let [label-fix (fn [facts] (some #(when (= [:label] (:path %)) (:fix %)) (found facts :ADM-011)))]
      (is (re-find #":label-singular" (label-fix facts)))
      (is (not (re-find #":label-singular" (label-fix (assoc-in facts [:entities :users :label-singular] "User"))))
          "only when it is missing"))))

(deftest ^:unit adm-012-storage-overrides-beside-a-writer
  (let [facts (-> clean
                  (assoc-in [:entities :users :split-table-update] {:secondary-table :auth_users})
                  (assoc-in [:entities :users :query-overrides] {:soft-delete-table :auth_users}))]
    (is (empty? (found facts :ADM-012)) "no writer, nothing to own")
    (is (= #{[:split-table-update] [:query-overrides]}
           (set (map :path (found (assoc-in facts [:entities :users :writer] :user) :ADM-012)))))
    (is (empty? (found (-> facts
                           (assoc-in [:entities :users :writer] :user)
                           (assoc-in [:entities :users :owner] 'my.app/users)) :ADM-012))
        "with an :owner they are the module's, or extend it")))

(deftest ^:unit adm-013-a-nav-badge-on-a-field-the-list-cannot-filter
  (let [badge (fn [where] (assoc-in clean [:entities :users :nav-badge] {:where where}))]
    (is (empty? (sut/lint (badge {:name "open"}))) "a column the config does not name is a field")
    (is (empty? (sut/lint (badge {:notes 1 :notes-by-user-id 2})))
        "named like a relation: the lint cannot tell a many-to-many from a has-many, so leaves both")
    (is (= [[:nav-badge :where :notes]]
           (map :path (sut/lint (-> (badge {:notes 1})
                                    (update-in [:columns :users] conj :notes)
                                    (assoc-in [:entities :users :fields :notes :filterable] false)))))
        "a column named like a relation is still checked")
    (is (empty? (sut/lint (-> (badge {:owner "x"})
                              (assoc-in [:entities :users :query-overrides :field-aliases :owner] :u.name)
                              (assoc-in [:entities :users :fields :owner] {}))))
        "a joined field its :fields names is one")
    (let [split (-> (badge {:mfa "x"})
                    (assoc-in [:columns :auth-users] #{:mfa :pin})
                    (assoc-in [:entities :users :split-table-update]
                              {:secondary-table :auth_users :secondary-fields [:mfa]}))]
      (is (empty? (sut/lint split)) "a split table's secondary field is one")
      (is (= [[:nav-badge :where :pin]]
             (map :path (sut/lint (assoc-in split [:entities :users :nav-badge :where] {:pin 1}))))
          "its other columns are not loaded"))
    (doseq [[why bad facts] [["a typo" :nmae (badge {:nmae "open"})]
                             [":filterable false" :name (-> (badge {:name "open"})
                                                            (assoc-in [:entities :users :fields :name :filterable] false))]
                             ["hidden" :password-hash (badge {:password-hash "x"})]]]
      (let [[f :as fs] (sut/lint facts)]
        (is (= [:ADM-013] (map :rule fs)) why)
        (is (= [:fail :users [:nav-badge :where bad]] ((juxt :severity :entity :path) f)) why)
        (is (str/includes? (:message f) (str bad)) why)
        (is (str/includes? (:fix f) (str bad)) why)))
    (is (= [[:nav-badge :where :nmae] [:nav-badge :where :zzz]]
           (map :path (sut/lint (badge {:zzz 1 :name "open" :nmae 2}))))
        "each bad key once, the good one not")
    (doseq [k [:note :foo-by-user-id :owner]]
      (is (= [[:nav-badge :where k]]
             (map :path (sut/lint (-> (badge {k 1})
                                      (assoc-in [:entities :users :query-overrides :field-aliases :owner] :u.name)))))
          (str k ": near a relation, or an alias :fields does not name")))
    (is (= #{:ADM-006} (rules-of (-> (badge {:nmae 1}) (update :columns dissoc :users)))))))

(deftest ^:unit ^:security a-write-only-secret-is-not-a-shown-one
  ;; BOU-1195: the form sets it and nothing shows it
  (is (empty? (sut/lint (-> clean
                            (update-in [:columns :users] conj :signing-secret)
                            (assoc-in [:entities :users :write-only-fields] #{:signing-secret}))))))
