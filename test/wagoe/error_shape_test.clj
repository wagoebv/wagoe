(ns wagoe.error-shape-test
  "Every JSON error body the framework sends is
   `{\"error\": {\"type\": …, \"message\": …}}` (BOU-586).

   Swept over the real route table with every module on, as an anonymous
   caller, a user and an admin, with an empty and a malformed body, plus a
   method no route takes and a path nobody serves. A client needs one parser;
   a producer that answers in a shape of its own fails here, named. So does a
   5xx or an escaped exception: every call is a client's mistake."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [wagoe.platform.core.http.errors :as errors]
            [wagoe.push.shell.service :as push-service]
            [support.route-table :as rt]))

(def ^:dynamic ^:private callers
  "Bound by `with-seeded-callers`: anonymous, the seeded user and admin — real
   rows, so a handler that reads its caller finds one — and a valid token for
   a user with no row, as one deleted since sign-in holds."
  nil)

(defn- with-seeded-callers [f]
  (let [seeded (get-in (rt/decoded (rt/call :post "/test/reset" "{}")) [:seeded])]
    (assert (get-in seeded [:admin :id]) (str "/test/reset seeded no admin: " (pr-str seeded)))
    (binding [callers {:anonymous {}
                       :user      (rt/bearer (:user seeded))
                       :admin     (rt/bearer (:admin seeded))
                       :deleted   (rt/bearer {:id (random-uuid) :email "gone@error-shape.test" :role :user})}]
      (f))))

(use-fixtures :once (rt/system-fixture "error-shape") with-seeded-callers)

(def ^:private skipped
  "Routes not swept, and why."
  {[:post "/test/reset"] "truncates the database the other calls read"})

(defn- one-shape?
  "The body is the one error shape, carrying the request's correlation id
   (BOU-592). A body that is not JSON is judged by the path: a page may answer
   HTML, an API may not."
  [uri response]
  (let [body (rt/decoded response)]
    (cond
      (map? body)          (and (errors/error-body? body)
                                (string? (get-in body [:error :correlation-id])))
      (str/starts-with? uri "/web") true
      :else                false)))

(defn- offence
  "Why `response` fails the sweep, or nil. An exception that escaped the
   stack (`rt/call` reports it as a string status) and a 5xx are offences
   whatever their body: every call here is a client's mistake — an empty or
   malformed body, an id that names nothing — and a client's mistake is a
   4xx (BOU-586)."
  [uri {:keys [status] :as response}]
  (cond
    (string? status)               "escaped the stack"
    (< status 400)                 nil
    (>= status 500)                "a 5xx for the client's mistake"
    (not (one-shape? uri response)) "not the one shape"))

(defn- offenders
  "`[who METHOD uri status why]` for every response in `calls` that is an
   offence. `calls` are `[who method uri body headers]`."
  [calls]
  (->> (for [[who m uri body headers] calls
             :let  [response (rt/call m uri body headers)
                    why      (offence uri response)]
             :when why]
         [(name who) (str/upper-case (name m)) uri (:status response) (str "— " why)])
       distinct
       sort))

(defn- report [found]
  (str (count found) " response(s) the sweep refuses:\n"
       (str/join "\n" (map #(str "  " (str/join " " %)) found))))

(deftest ^:integration every-route-answers-errors-in-one-shape
  (let [table (remove (fn [[p m]] (contains? skipped [m p])) (rt/route-table))
        found (offenders
               (for [[path m]    table
                     [who hdrs]  callers
                     [_ body]    rt/bodies]
                 [who m (rt/concrete-uri path) body hdrs]))]
    (is (empty? found) (report found))))

(deftest ^:integration a-method-no-route-takes-answers-in-one-shape
  (let [by-path (group-by first (rt/route-table))
        found   (offenders
                 (for [[path rows] by-path
                       :let  [taken  (set (map second rows))
                              absent (first (remove taken [:delete :patch :put :post :get]))]
                       :when absent
                       [who hdrs] callers]
                   [who absent (rt/concrete-uri path) (:empty rt/bodies) hdrs]))]
    (testing "405s were produced at all"
      (is (some #(= 405 (:status (rt/call :delete (rt/concrete-uri %) "{}" (:admin callers))))
                (keys by-path))))
    (is (empty? found) (report found))))

(deftest ^:integration a-path-nobody-serves-answers-in-one-shape
  (let [found (offenders
               (for [uri        ["/api/v1/no-such-thing" "/no-such-thing"]
                     [who hdrs] callers]
                 [who :get uri (:empty rt/bodies) hdrs]))]
    (is (= 404 (:status (rt/call :get "/api/v1/no-such-thing"))))
    (is (empty? found) (report found))))

(deftest ^:integration no-route-answers-the-missing-type-diagnostic
  ;; The dev diagnostic is for an app's ex-info without :type. A framework
  ;; route that answers it has thrown something the framework never typed —
  ;; push's devices, where the interceptor runner wrapped a JDBC error (BOU-586).
  (let [table (remove (fn [[p m]] (contains? skipped [m p])) (rt/route-table))
        found (->> (for [[path m]   table
                         [who hdrs] callers
                         :let  [uri (rt/concrete-uri path)
                                r   (rt/call m uri (:empty rt/bodies) hdrs)]
                         :when (= "missing-error-type" (get-in (rt/decoded r) [:error :type]))]
                     [(name who) (str/upper-case (name m)) uri])
                   distinct sort)]
    (is (empty? found) (str/join "\n" (map #(str/join " " %) found)))))

(deftest ^:integration an-unknown-admin-entity-is-a-404
  (doseq [uri ["/web/admin/no-such-entity" "/web/admin/no-such-entity/new"
               "/web/admin/no-such-entity/00000000-0000-0000-0000-000000000001"]]
    (let [r (rt/call :get uri (:empty rt/bodies) (:admin callers))]
      (is (= 404 (:status r)) uri)
      (is (= "not-found" (get-in (rt/decoded r) [:error :type])) uri))))

(deftest ^:integration a-malformed-admin-id-is-a-404
  ;; UUID/fromString threw an untyped IllegalArgumentException: a 500 (BOU-800).
  (doseq [[m uri] [[:get "/web/admin/users/xyz"] [:delete "/web/admin/users/xyz"]]]
    (let [r (rt/call m uri (:empty rt/bodies) (:admin callers))]
      (is (= 404 (:status r)) uri)
      (is (= "not-found" (get-in (rt/decoded r) [:error :type])) uri))))

(deftest ^:integration a-browser-sees-an-error-page-in-the-apps-layout
  (let [browser (merge (:admin callers) {"accept" "text/html" "x-correlation-id" "cid-800"})]
    (testing "a page"
      (let [r    (rt/call :get "/web/admin/users/xyz" (:empty rt/bodies) browser)
            body (str (:body r))]
        (is (= 404 (:status r)))
        (is (str/starts-with? (get-in r [:headers "Content-Type"]) "text/html"))
        (is (str/includes? body "site-header") "the layout, not the bare page")
        (is (str/includes? body "Entity not found"))
        (is (str/includes? body "cid-800"))))
    (testing "an htmx request: a toast"
      (let [r (rt/call :get "/web/admin/no-such-entity" (:empty rt/bodies) (assoc browser "hx-request" "true"))]
        (is (= 404 (:status r)))
        (is (str/includes? (str (get-in r [:headers "HX-Trigger"])) "showToast"))))))

(deftest ^:integration push-serves-its-routes-under-api-v1
  ;; Mounted by the module itself, and a JSON body's enum strings decode.
  (let [device  {:token "device-token-1" :platform "fcm" :app-id "com.example"}
        created (rt/call :post "/api/v1/push/devices" (json/generate-string device) (:user callers))
        listed  (rt/call :get "/api/v1/push/devices" "" (:user callers))
        located (rt/call :get (get-in created [:headers "Location"]) "" (:user callers))]
    (is (= 201 (:status created)) (pr-str (rt/decoded created)))
    (is (= ["device-token-1"] (map :token (:devices (rt/decoded listed)))))
    (is (= "device-token-1" (:token (rt/decoded located))) "Location names a resource that answers"))
  (testing "a Web Push endpoint, which a path cannot carry, is removed by ?token= (BOU-1129)"
    (let [endpoint "https://fcm.googleapis.com/fcm/send/abc/def"
          web      {:token endpoint :platform "web" :app-id "web"
                    :keys {:p256dh (apply str (repeat 87 "A")) :auth (apply str (repeat 22 "A"))}}
          tokens   #(set (map :token (:devices (rt/decoded (rt/call :get "/api/v1/push/devices" "" (:user callers))))))]
      (is (= 201 (:status (rt/call :post "/api/v1/push/devices" (json/generate-string web) (:user callers)))))
      (is (contains? (tokens) endpoint))
      (is (= 204 (:status (rt/call :delete (str "/api/v1/push/devices?token=" (java.net.URLEncoder/encode endpoint "UTF-8"))
                                   "" (:user callers)))))
      (is (not (contains? (tokens) endpoint)))))
  (testing "a body the route declares is refused in the platform's shape"
    (let [r     (rt/call :post "/api/v1/push/devices" (json/generate-string {:platform "fcm"}) (:user callers))
          error (:error (rt/decoded r))]
      (is (= 400 (:status r)))
      (is (= "validation-error" (:type error)))
      (is (contains? (:details error) :token) (pr-str error))))
  (testing "and appears in the OpenAPI document"
    (let [paths (:paths (rt/decoded (rt/call :get "/openapi.json")))]
      (doseq [path ["/api/v1/push/devices" "/api/v1/push/callback"]]
        (is (some? (get-in paths [(keyword path) :post :requestBody])) path))))
  (testing "the callback is checked by its HMAC, anonymously"
    (let [payload {:device-token "device-token-1" :provider-message-id "msg-1"
                   :event-type "delivered" :notification-id "order-shipped" :platform "fcm"}
          post    #(rt/call :post "/api/v1/push/callback"
                            (json/generate-string (assoc payload :callback-token %)))]
      (is (= 403 (:status (post "not-the-hmac"))))
      (is (= 204 (:status (post (push-service/callback-token
                                 rt/callback-secret
                                 {:callback-id "msg-1" :notification-id :order-shipped
                                  :device-token "device-token-1" :platform :fcm
                                  :expires-at (+ (quot (System/currentTimeMillis) 1000) 600)}))))))))
