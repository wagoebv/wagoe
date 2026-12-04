(ns wagoe.admin.core.lint-test
  (:require [clojure.test :refer [deftest is testing]]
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
  (testing "ADM-008 :detail-tabs that does not resolve"
    (is (= #{:ADM-008} (rules-of (assoc clean :resolves? #{}))))))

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

