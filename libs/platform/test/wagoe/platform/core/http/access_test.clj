(ns wagoe.platform.core.http.access-test
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.platform.core.http.access :as access]))

(def ^:private tenant-a (random-uuid))
(def ^:private tenant-b (random-uuid))

(defn- in-a
  "A request resolved to tenant A, for `user`, with `membership` if any."
  ([user] (in-a user nil))
  ([user membership]
   (cond-> {:user user :tenant {:id tenant-a}}
     membership (assoc :tenant-membership membership))))

(deftest ^:unit forbidden-response-no-longer-sends-a-browser-to-sign-in
  (let [resp (access/forbidden-response "No" {:uri "/web/orders"} "cid")]
    (is (= 403 (:status resp)))
    (is (nil? (get-in resp [:headers "Location"])))))

(deftest ^:unit in-tenant-scope
  (testing "in a tenant: a member, a user of it, a platform admin"
    (is (access/in-tenant-scope? (in-a {:role :user :tenant-id tenant-b} {:role :member})))
    (is (access/in-tenant-scope? (in-a {:role :user :tenant-id (str tenant-a)})))
    (is (access/in-tenant-scope? (in-a {:role :admin}))))
  (testing "not another tenant's admin"
    (is (not (access/in-tenant-scope? (in-a {:role :admin :tenant-id tenant-b})))))
  (testing "without a tenant: only a user of no tenant"
    (is (access/in-tenant-scope? {:user {:role :user}}))
    (is (not (access/in-tenant-scope? {:user {:role :admin :tenant-id tenant-a}})))))

(deftest ^:unit tenant-admin
  (testing "another tenant's admin, a plain member here, is not one"
    (is (not (access/tenant-admin? (in-a {:role :admin :tenant-id tenant-b} {:role :member})))))
  (testing "an admin by membership, an admin user of the tenant, a platform admin"
    (is (access/tenant-admin? (in-a {:role :user :tenant-id tenant-b} {:role "admin"})))
    (is (access/tenant-admin? (in-a {:role :admin :tenant-id tenant-a})))
    (is (access/tenant-admin? (in-a {:role "admin"}))))
  (testing "without a tenant, the global role"
    (is (access/tenant-admin? {:user {:role :admin}}))
    (is (not (access/tenant-admin? {:user {:role :user}})))))

(deftest ^:unit ^:security login-redirect-by-who-asks
  (let [fragment (fn [headers] (access/login-redirect {:uri "/web/profile/preferences/edit"
                                                       :headers (merge {"hx-request" "true"} headers)}))
        target   #(get-in % [:headers "HX-Redirect"])]
    (testing "a browser's page: a redirect that returns to it"
      (is (= {:status 302 :headers {"Location" "/web/login?return-to=%2Fweb%2Fprofile"} :body ""}
             (access/login-redirect {:uri "/web/profile"}))))
    (testing "a page's query comes along, but not that of another method or one that is not fit to redirect to"
      (let [location (fn [method uri query]
                       (get-in (access/login-redirect {:request-method method :uri uri :query-string query})
                               [:headers "Location"]))]
        (is (= "/web/login?return-to=%2Fweb%2Fadmin%2Fusers%3Fq%3Da%2520b%26page%3D2"
               (location :get "/web/admin/users" "q=a%20b&page=2")))
        (doseq [[method query] [[:post "q=a"] [:get nil] [:get ""] [:get "q=%0d%0aSet-Cookie:x"] [:get "q=\\evil.test"]
                                [:get (apply str "q=" (repeat 2000 "a"))]]]
          (is (= "/web/login?return-to=%2Fweb%2Fadmin%2Fusers" (location method "/web/admin/users" query))
              (pr-str method query)))
        (is (= "/web/login" (location :get "//evil.test" "q=a")))))
    (testing "an htmx request: the browser itself goes, and returns to the page, not the fragment"
      (is (= {:status  401
              :headers {"HX-Redirect"   "/web/login?return-to=%2Fweb%2Fadmin%2Fusers%3Fpage%3D2%26q%3Da"
                        "Cache-Control" "no-store"}
              :body    ""}
             (fragment {"hx-current-url" "https://app.test/web/admin/users?page=2&q=a#top"}))))
    (testing "a current URL that would lead off this site, or none, is left out"
      (doseq [url [nil "" "https://app.test" "//evil.test/x" "https://app.test//evil.test/x" "https://app.test/\\evil.test"
                   "javascript:alert(1)"]]
        (is (= "/web/login" (target (fragment (when url {"hx-current-url" url})))) (pr-str url))))
    (testing "a query too long to carry through sign-in is left out"
      (is (= "/web/login?return-to=%2Fweb%2Fadmin%2Fusers"
             (target (fragment {"hx-current-url" (apply str "https://app.test/web/admin/users?q=" (repeat 2000 "a"))})))))
    (testing "what replaces the whole body takes the plain redirect"
      (doseq [header ["hx-boosted" "hx-history-restore-request"]]
        (is (= 302 (:status (fragment {header "true"}))) header)))))
