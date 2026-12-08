(ns wagoe.e2e.html.admin-ui-api-parity-test
  "One admin scenario run through the UI and through the JSON API, from the
   same seed: the database must end the same both times. The API signs in as
   a frontend of its own would, with the login's bearer token."
  (:require [clojure.test :refer [deftest is testing]]
            [clj-http.client :as http]
            [cheshire.core :as json]
            [com.blockether.spel.core :as spel]
            [com.blockether.spel.page :as page]
            [com.blockether.spel.locator :as loc]
            [wagoe.e2e.helpers.admin :as admin]
            [wagoe.e2e.helpers.reset :as reset]
            [wagoe.e2e.helpers.users :as users]))

(def ^:private user-name "Renamed User")
(def ^:private tenant-name "Acme Renamed")

(defn- bearer-token
  "The JWT the auth API hands the seed admin."
  [seed]
  (let [resp (users/login {:email (-> seed :admin :email) :password (-> seed :admin :password)})]
    (is (= 200 (:status resp)) "the admin signs in through the auth API")
    (-> resp :body :jwtToken)))

(defn- api
  "Call the admin API at `path` with `token`; the response, its JSON body parsed."
  [token method path & [body]]
  (http/request (cond-> {:method           method
                         :url              (str (reset/default-base-url) "/api/v1/admin" path)
                         :headers          {"Authorization" (str "Bearer " token)}
                         :accept           :json
                         :as               :json
                         :throw-exceptions false}
                  body (assoc :content-type :json :body (json/generate-string body)))))

(defn- through-ui!
  "The scenario in the browser: rename the regular user and deactivate them,
   then rename the tenant."
  [seed]
  (spel/with-testing-page [pg]
    (admin/login-as-admin! pg seed)
    (page/navigate pg (admin/admin-url (str "/users/" (-> seed :user :id))))
    (page/wait-for-load-state pg)
    (loc/fill (page/locator pg "form.entity-form input[name='name']") user-name)
    (loc/uncheck (page/locator pg "form.entity-form input[type='checkbox'][name='active']"))
    (admin/submit-entity-form! pg)
    (page/navigate pg (admin/admin-url (str "/tenants/" (-> seed :tenant :id))))
    (page/wait-for-load-state pg)
    (loc/fill (page/locator pg "form.entity-form input[name='name']") tenant-name)
    (admin/submit-entity-form! pg)))

(defn- through-api!
  "The same scenario on the admin's JSON API."
  [seed token]
  (is (= 200 (:status (api token :patch (str "/users/" (-> seed :user :id))
                           {:name user-name :active false})))
      "the user is changed")
  (is (= 200 (:status (api token :patch (str "/tenants/" (-> seed :tenant :id))
                           {:name tenant-name})))
      "the tenant is changed"))

(def ^:private differs-per-run
  "What two seeds or runs give different values: the admin signs in a
   different number of times on each path. The notification flags start
   NULL, which the form's unticked checkboxes save as false and a PATCH
   leaves (BOU-1153)."
  [:id :tenantId :createdAt :updatedAt :lastLogin :loginCount
   :notificationsEmail :notificationsPush :notificationsSms])

(defn- record
  "Every field of one record, read through the API, less `differs-per-run`."
  [token path]
  (let [resp (api token :get path)]
    (is (= 200 (:status resp)) path)
    (apply dissoc (:body resp) differs-per-run)))

(defn- state
  "Every user of the seed, by email, and the tenant, as whole records."
  [seed token]
  {:users  (into {} (for [k [:admin :user]]
                      [(-> seed k :email) (record token (str "/users/" (-> seed k :id)))]))
   :tenant (record token (str "/tenants/" (-> seed :tenant :id)))})

(deftest ^:integration ^:e2e ui-and-api-leave-the-same-state
  (testing "The admin scenario leaves the database alike whether run in the UI or on the API"
    (let [ui-state  (let [seed (reset/reset-db!)]
                      (through-ui! seed)
                      (state seed (bearer-token seed)))
          api-state (let [seed  (reset/reset-db!)
                          token (bearer-token seed)]
                      (through-api! seed token)
                      (state seed token))]
      (is (= [user-name false]
             ((juxt :name :active) (get-in ui-state [:users "user@acme.test"])))
          "the UI run made the change")
      (is (= tenant-name (get-in ui-state [:tenant :name])))
      (is (= ui-state api-state)))))
