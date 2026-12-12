(ns wagoe.user.shell.preferences-test
  "A user's settings are kept on their profile, so they follow them to another
   device (BOU-1177). WAGOE_TEST_DB picks the engine."
  (:require [clojure.test :refer [deftest is testing]]
            [support.test-db :as test-db]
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
        (testing "nil removes it, and leaves the others"
          (ports/save-user-preference svc a "admin.view.users" nil)
          (is (nil? (ports/user-preference svc a "admin.view.users")))
          (is (= {"hidden" []} (ports/user-preference svc a "admin.view.groups"))))
        (testing "the user's other fields are not touched"
          (is (= "P" (:name (ports/find-user-by-id users a)))))))))
