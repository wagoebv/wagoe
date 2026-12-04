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
  (testing "ADM-003 allowlisted, defined nowhere"
    (is (= #{:ADM-003} (rules-of (update clean :allowlist conj :orders)))))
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
    (is (= #{:ADM-007} (rules-of (assoc-in clean [:entities :users :has-many 0 :foreign-key] :owner-id)))))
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
                 (update clean :allowlist conj :orders)
                 (-> clean (update :files assoc "users2.edn" #{:users}) (update :included conj "users2.edn"))
                 (update-in clean [:entities :users :list-fields] conj :nmae)
                 (update clean :columns dissoc :notes)
                 (assoc-in clean [:entities :users :has-many 0 :foreign-key] :owner-id)
                 (assoc clean :resolves? #{})]
          f (sut/lint facts)]
    (is (= :fail (:severity f)) (str (:rule f)))
    (is (seq (:fix f)) (str (:rule f)))
    (is (seq (:message f)) (str (:rule f)))))

(deftest ^:security secret-columns-are-the-ones-the-admin-would-show
  (testing "what secret-keys names, and a hash of a token, are secrets"
    (doseq [col [:password :credentials :api-keys :mfa-secret :refresh-token :reset-token-hash
                 :mfa-backup-codes :salt :token]]
      (is (= [:ADM-001] (map :rule (sut/lint (update-in clean [:columns :users] conj col)))) (str col))))
  (testing "plain columns are not"
    (is (empty? (sut/lint (update-in clean [:columns :users] into
                                     #{:search-vector :tenant-id :user-id :keyboard :idempotency-key}))))))

(deftest ^:security a-hidden-column-must-not-be-listed-or-searched
  (doseq [k [:list-fields :search-fields]]
    (let [fs (sut/lint (update-in clean [:entities :users k] conj :password-hash))]
      (is (= [[:ADM-001 [k]]] (map (juxt :rule :path) fs)) (str k)))))
