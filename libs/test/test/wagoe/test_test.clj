(ns wagoe.test-test
  "The kit, run against this repository's own application the way a consumer
   runs it against theirs."
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.events.ports :as event-ports]
            [wagoe.events.shell.publisher :as publisher]
            [wagoe.jobs.core.job :as job]
            [wagoe.jobs.ports :as job-ports]
            [wagoe.realtime.ports :as realtime-ports]
            [wagoe.system-config :as app]
            [wagoe.tenant.ports :as tenant-ports]
            [wagoe.test :as t]
            [wagoe.user.ports :as user-ports]))

(defn- with-modules
  "A :config tweak switching `modules` on, as the app's config.edn would."
  [modules]
  (fn [config] (update config :active merge modules)))

(deftest ^:integration boots-the-app-without-a-port-on-its-own-database
  (t/with-test-system [a app/ig-config]
    (t/with-test-system [b app/ig-config]
      (is (nil? (:wagoe/http-server a)) "a test system binds no port")
      (is (= 200 (:status (t/request (t/client a) :get "/health"))))
      (is (= 200 (:status (t/request (t/client a) :get "/health?probe=1"))) "a query in the uri")
      (user-ports/register-user (:wagoe/user-service a)
                                {:email "only-in-a@example.com" :name "Ann" :role :user
                                 :password "Kit-Passw0rd-469!"})
      (is (nil? (user-ports/get-user-by-email (:wagoe/user-service b) "only-in-a@example.com"))
          "two test systems share a database"))))

(deftest ^:unit a-nil-profile-is-the-test-profile
  ;; load-config reads nil as WAG_ENV, else dev: a test would boot on the dev database.
  (doseq [opts [{} {:profile nil}]]
    (is (= :test (try (t/start-system (assoc opts
                                             :ig-config app/ig-config
                                             :config #(throw (ex-info "stop before booting" %))))
                      (catch clojure.lang.ExceptionInfo e (:wagoe/profile (ex-data e)))))
        (pr-str opts))))

(deftest ^:integration signs-in-and-passes-csrf
  (t/with-test-system [sys {:ig-config app/ig-config
                            :config #(-> %
                                         (assoc-in [:active :wagoe/http :security :csrf :enabled?] true)
                                         (assoc-in [:active :wagoe/settings :secure-cookies?] true))}]
    (user-ports/register-user (:wagoe/user-service sys)
                              {:email "signer@example.com" :name "Kit" :role :user
                               :password "Kit-Passw0rd-469!"})
    (testing "CSRF is on: a request without a token is refused"
      (let [raw ((:wagoe/http-handler sys) {:request-method :post :uri "/web/login"
                                            :scheme :http :server-name "localhost" :server-port 80
                                            :headers {"content-type" "application/x-www-form-urlencoded"}
                                            :body (java.io.ByteArrayInputStream. (.getBytes "email=x"))})]
        (is (= 403 (:status raw)))))
    (let [c (t/client sys)]
      (is (= 302 (:status (t/sign-in! c "signer@example.com" "Kit-Passw0rd-469!"))))
      (is (= 200 (:status (t/request c :get "/web/admin/"))) "the session was not kept")
      (testing "a planted session-token is no session under secure cookies (BOU-1137)"
        (let [planted (t/client sys)]
          (swap! (:cookies planted) assoc "session-token" (get @(:cookies c) "__Host-session-token"))
          (is (= 302 (:status (t/request planted :get "/web/admin/"))) "sent to sign in")))
      (testing "a signed-in, state-changing request carries a valid token"
        (is (= 302 (:status (t/request c :post "/web/logout"))))
        (is (not= 200 (:status (t/request c :get "/web/admin/"))) "logout did not end the session")))
    (testing "a wrong password throws rather than leaving the test signed out"
      (is (thrown? clojure.lang.ExceptionInfo
                   (t/sign-in! (t/client sys) "signer@example.com" "wrong"))))))

(deftest ^:integration signs-in-with-csrf-and-secure-cookies-off
  ;; The pre-session cookie is then csrf-session, not __Host-csrf-session (BOU-1127).
  (t/with-test-system [sys {:ig-config app/ig-config
                            :config #(-> %
                                         (assoc-in [:active :wagoe/http :security :csrf :enabled?] true)
                                         (assoc-in [:active :wagoe/settings :secure-cookies?] false))}]
    (user-ports/register-user (:wagoe/user-service sys)
                              {:email "plain@example.com" :name "Kit" :role :user
                               :password "Kit-Passw0rd-469!"})
    (let [c (t/client sys)]
      (is (= 302 (:status (t/sign-in! c "plain@example.com" "Kit-Passw0rd-469!"))))
      (is (= #{"session-token"} (set (filter #{"session-token" "__Host-session-token"} (keys @(:cookies c)))))
          "the plain name over plain HTTP (BOU-1137)")
      (is (= 200 (:status (t/request c :get "/web/admin/"))) "and it is read back"))))

(deftest ^:integration ^:security a-login-form-opened-from-another-app-posts
  ;; From WhatsApp the login page rendered without the session cookie, so its
  ;; token was bound to the pre-session cookie; the same-site POST then carried the
  ;; session cookie and got 403 (BOU-1126).
  (t/with-test-system [sys {:ig-config app/ig-config
                            :config #(assoc-in % [:active :wagoe/http :security :csrf :enabled?] true)}]
    (user-ports/register-user (:wagoe/user-service sys)
                              {:email "linked@example.com" :name "Kit" :role :user
                               :password "Kit-Passw0rd-469!"})
    (let [signed-in (t/client sys)
          _         (t/sign-in! signed-in "linked@example.com" "Kit-Passw0rd-469!")
          page      (t/client sys)
          resp      (t/request page :get "/web/login")
          _         (is (some @(:cookies page) ["__Host-csrf-session" "csrf-session"]) "the page set a pre-session cookie")
          token     (second (re-find #"name=\"__anti-forgery-token\"[^>]*value=\"([^\"]+)\""
                                     (:body resp)))
          post      (fn [uri form]
                      ((:wagoe/http-handler sys)
                       {:request-method :post :uri uri :scheme :http :server-name "localhost" :server-port 80
                        :remote-addr "127.0.0.1"
                        :headers {"host" "localhost" "content-type" "application/x-www-form-urlencoded"
                                  "cookie" (str (some (fn [n] (some->> (get @(:cookies signed-in) n) (str n "=")))
                                                      ["__Host-session-token" "session-token"])
                                                ;; The name the server set, per :secure-cookies? (BOU-1127).
                                                (some (fn [n] (some->> (get @(:cookies page) n) (str "; " n "=")))
                                                      ["__Host-csrf-session" "csrf-session"]))}
                        :body (java.io.ByteArrayInputStream.
                               (.getBytes (str "__anti-forgery-token=" (java.net.URLEncoder/encode ^String token "UTF-8")
                                               form)))}))]
      (is (string? token) "the login page carries a token")
      (is (= 302 (:status (post "/web/login" "&email=linked%40example.com&password=Kit-Passw0rd-469%21")))
          "the login form posts beside the session cookie")
      (is (= 403 (:status (post "/web/logout" "")))
          "a pre-session token does not pass beside a session on an endpoint that is not public"))))

(deftest ^:integration runs-jobs-only-when-asked
  (t/with-test-system [sys {:ig-config app/ig-config
                            :config (with-modules {:wagoe/jobs {:provider :memory :workers {:count 2}}})}]
    (let [ran (atom [])]
      (is (empty? (:wagoe/job-workers sys)) "a worker thread would race the test")
      (is (not (contains? sys :wagoe/job-scheduler)) "nor would a recurring-job ticker")
      (job-ports/register-handler! (:wagoe/job-registry sys) :kit/probe
                                   (fn [args] (swap! ran conj args) {:success? true}))
      (job-ports/enqueue-job! (:wagoe/job-queue sys) :default
                              (job/create-job {:job-type :kit/probe :args {:n 1} :queue :default}
                                              (random-uuid) (java.time.Instant/now)))
      (is (= [] @ran))
      (is (= 1 (t/run-pending-jobs! sys)))
      (is (= [{:n 1}] @ran)))))

(deftest ^:integration a-tenants-job-runs-in-that-tenant
  (t/with-test-system [sys {:ig-config app/ig-config
                            :config (with-modules {:wagoe/jobs {:provider :memory :workers {:count 2}}})}]
    (let [ran    (atom [])
          tenant (random-uuid)
          sys    (assoc sys :wagoe/in-tenant (fn [id f] (swap! ran conj id) (f)))]
      (job-ports/register-handler! (:wagoe/job-registry sys) :kit/probe
                                   (fn [args] (swap! ran conj args) {:success? true}))
      (job-ports/enqueue-job! (:wagoe/job-queue sys) :default
                              (job/create-job {:job-type :kit/probe :args {:n 1} :queue :default :metadata {:tenant-id tenant}}
                                              (random-uuid) (java.time.Instant/now)))
      (is (= 1 (t/run-pending-jobs! sys)))
      (is (= [tenant {:n 1}] @ran)))))

(deftest ^:integration drains-events-and-realtime
  (t/with-test-system [sys {:ig-config app/ig-config
                            :config (with-modules {:wagoe/realtime {:provider :memory}})}]
    (let [handled (atom [])]
      (event-ports/subscribe! (:wagoe/events sys) :orders #(swap! handled conj (:type %)))
      (publisher/emit! (:wagoe/events sys) :orders :order/placed :kit {:id 1})
      (is (= [:order/placed] (map :type (t/drain-events! sys :orders))))
      (is (= [:order/placed] @handled) "drained before the subscriber ran"))
    (let [user-id (random-uuid)]
      (realtime-ports/send-to-user (get-in sys [:wagoe/realtime :service]) user-id {:type "ping"})
      (is (= [[:user user-id "ping"]]
             (map (juxt :route :target (comp :type :message)) (t/drain-realtime! sys))))
      (is (= [] (t/drain-realtime! sys))))))

(deftest ^:integration a-test-tenant-is-gone-afterwards
  (t/with-test-system [sys app/ig-config]
    (let [repo (:wagoe/tenant-repository sys)
          svc  (:wagoe/tenant-service sys)
          id   (t/with-test-tenant [tenant sys]
                 (is (some? (tenant-ports/get-tenant svc (:id tenant))))
                 (:id tenant))
          acme (t/call-with-tenant sys {:name "Acme"}
                                   (fn [tenant]
                                     (is (= "Acme" (:name (tenant-ports/get-tenant svc (:id tenant)))))
                                     (:id tenant)))]
      (is (nil? (tenant-ports/find-tenant-by-id repo id)))
      (is (nil? (tenant-ports/find-tenant-by-id repo acme))))))

(deftest ^:integration signs-in-as-a-user-holding-roles
  (t/with-test-system [sys {:ig-config app/ig-config
                            :config (with-modules {:wagoe/authorization {:mode :enforce}})}]
    (testing "under :enforce, signed in is not enough"
      (let [c (t/client sys)]
        (t/sign-in-as! c {})
        (is (= 403 (:status (t/request c :get "/web/admin/"))))))
    (testing "a role on the user's group lets them in"
      (let [c    (t/client sys)
            user (t/sign-in-as! c {:roles [:admin.users/viewer]})]
        (is (= 200 (:status (t/request c :get "/web/admin/"))))
        (is (= #{:admin.users/read}
               (set (map :permission (user-ports/user-grants (:wagoe/user-group-service sys) user)))))))
    (testing "a role narrowed by a scope"
      (let [user (t/create-user! sys {:roles [{:role :admin.users/viewer :scope {:domain-id 42}}]})]
        (is (= [{:domain-id 42}]
               (map :scope (user-ports/user-grants (:wagoe/user-group-service sys) user))))))))
