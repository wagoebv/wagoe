(ns wagoe.user.shell.preferences-test
  "A user's settings are kept on their profile, so they follow them to another
   device (BOU-1177). WAGOE_TEST_DB picks the engine."
  (:require [clojure.test :refer [deftest is testing]]
            [support.test-db :as test-db]
            [wagoe.platform.database :as db]
            [wagoe.user.ports :as ports]
            [wagoe.user.shell.auth :as auth]
            [wagoe.user.shell.persistence :as persistence]
            [wagoe.user.shell.service :as service])
  (:import [java.util UUID]))

(defn- new-user [users]
  (ports/create-user users {:email         (str "p-" (UUID/randomUUID) "@example.com")
                            :name          "P"
                            :role          :user
                            :active        true
                            :password-hash (auth/hash-password "Correct-Horse-1!")}))

(defn- persistence-row [ctx user-id]
  (db/execute-one! ctx {:select [:preferences] :from [:users] :where [:= :id (str user-id)]}))

(deftest ^:unit a-service-over-a-repository-without-the-store-keeps-nothing
  (let [svc (service/create-user-service
             #_{:clj-kondo/ignore [:missing-protocol-method]}
             (reify ports/IUserRepository (find-user-by-id [_ _] nil)) nil nil {} nil)]
    (is (nil? (ports/save-user-preference svc (UUID/randomUUID) "k" {"a" 1})))
    (is (nil? (ports/user-preference svc (UUID/randomUUID) "k")))))

(deftest ^:integration a-preference-is-kept-per-user-and-key
  (test-db/with-db "user_prefs"
    (fn [ctx]
      (persistence/initialize-user-schema! ctx)
      (let [users (persistence/create-user-repository ctx)
            svc   (service/create-user-service
                   users (persistence/create-session-repository ctx)
                   (persistence/create-audit-repository ctx {:default-limit 20}) {}
                   nil)
            a     (:id (new-user users))
            b     (:id (new-user users))
            view  {"density" "comfortable" "hidden" ["email" "role"]}]
        (is (nil? (ports/user-preference svc a "admin.view.users")) "none yet")
        (ports/save-user-preference svc a "admin.view.users" view)
        (ports/save-user-preference svc a "admin.view.groups" {"hidden" []})
        (is (= view (ports/user-preference svc a "admin.view.users")) "read back as saved")
        (is (= {"hidden" []} (ports/user-preference svc a "admin.view.groups")) "another key beside it")
        (is (nil? (ports/user-preference svc b "admin.view.users")) "another user's is their own")
        (testing "saving again replaces it"
          (ports/save-user-preference svc a "admin.view.users" {"density" "compact"})
          (is (= {"density" "compact"} (ports/user-preference svc a "admin.view.users"))))
        (testing "nil removes it, and leaves the others"
          (ports/save-user-preference svc a "admin.view.users" nil)
          (is (nil? (ports/user-preference svc a "admin.view.users")))
          (is (= {"hidden" []} (ports/user-preference svc a "admin.view.groups"))))
        (testing "removing the last leaves nothing behind"
          (ports/save-user-preference svc a "admin.view.groups" nil)
          (is (nil? (ports/user-preference svc a "admin.view.groups")))
          (is (nil? (:preferences (persistence-row ctx a)))))
        (testing "a fresh repository reads what was saved: it is in the database"
          (ports/save-user-preference svc b "k" [1 2])
          (is (= [1 2] (ports/user-preference (persistence/create-user-repository ctx) b "k"))))
        (testing "text that is not a JSON object reads as none, and a save still works"
          (doseq [junk ["not json" "[1,2]"]]
            (db/execute-update! ctx {:update :users :set {:preferences junk} :where [:= :id (str a)]})
            (is (nil? (ports/user-preference svc a "k")) junk)
            (ports/save-user-preference svc a "k" {"x" 1})
            (is (= {"x" 1} (ports/user-preference svc a "k")) junk)))
        (testing "the user's other fields are not touched"
          (is (= "P" (:name (ports/find-user-by-id users a)))))))))
