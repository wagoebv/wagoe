(ns wagoe.test.isolation
  "Does anything one tenant does show it, or change, another tenant's data?

   Boots the app twice on PostgreSQL. Both copies hold tenant A; only the first
   holds tenant B's data. Every route that works on A's own data is called
   again as A's users, naming B's: any answer that differs between the copies,
   any value only B has, any row of B's written, any message to B is a leak.
   Nobody writes an expectation, so a new route is covered when it exists.

     (prove {:ig-config my-app.system-config/ig-config
             :database  {:host \"localhost\" :port 5432 :user \"postgres\" :password \"…\"}
             :seed      (fn [sys who] …)})

   Complete within what it tries, not for every input; see `:unproven` in the
   result for the routes and tables it could not exercise."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [reitit.core :as r]
            [wagoe.jobs.ports :as jobs]
            [wagoe.platform.database :as db]
            [wagoe.tenant.ports :as tenant-ports]
            [wagoe.test :as wt]
            [wagoe.test.isolation.probe :as probe]
            [wagoe.test.isolation.rows :as rows]
            [wagoe.test.isolation.seed :as seed]
            [wagoe.test.isolation.snapshot :as snapshot]
            [wagoe.user.core.group :as group]
            [wagoe.user.ports :as user-ports]
            [wagoe.user.shell.group-service :as group-service])
  (:import [java.nio.file CopyOption Files StandardCopyOption]
           [java.util.concurrent ArrayBlockingQueue ConcurrentLinkedQueue Executors]))

(def ^:private tenant-header "x-tenant-id")
(def ^:private password "Prove-Isolation-1!")
(defn- parse [s] (try (json/parse-string s) (catch Exception _ nil)))

;; =============================================================================
;; Two copies of the app
;; =============================================================================

(defn- datasource [{:keys [host port user password]} dbname]
  (jdbc/get-datasource {:dbtype "postgresql" :host host :port port :dbname dbname :user user :password password}))

(defn- fresh-database! [database dbname]
  (let [ds (datasource database "postgres")]
    (jdbc/execute! ds [(str "DROP DATABASE IF EXISTS " dbname " WITH (FORCE)")])
    (jdbc/execute! ds [(str "CREATE DATABASE " dbname)])
    ;; Thrown away after use: no need to wait for the disk
    (jdbc/execute! ds [(str "ALTER DATABASE " dbname " SET synchronous_commit = off")])))

(defn- drop-database! [database dbname]
  (jdbc/execute! (datasource database "postgres") [(str "DROP DATABASE IF EXISTS " dbname " WITH (FORCE)")]))

(defn- alone!
  "A connection that keeps a second proof off this server while it is open: they
   would work in the same databases, and then find nothing."
  ^java.sql.Connection [database]
  (let [conn (jdbc/get-connection (datasource database "postgres"))]
    (when-not (:ok (jdbc/execute-one! conn ["SELECT pg_try_advisory_lock(hashtext('wagoe prove')) AS ok"]))
      (.close conn)
      (throw (ex-info "Another proof is running on this PostgreSQL." {:type :conflict})))
    conn))

(defn- on-database
  "`config` on this database only, its files in `root`."
  [config {:keys [host port user password]} dbname root]
  (-> config
      (update :active dissoc :wagoe/h2 :wagoe/sqlite :wagoe/mysql)
      (update-in [:active :wagoe/postgresql] merge
                 {:host host :port port :dbname dbname :user user :password password
                  :auto-commit true :migrate-on-start? true
                  :pool {:minimum-idle 1 :maximum-pool-size 4}})
      (cond-> (= :local (get-in config [:active :wagoe/storage :provider]))
        (assoc-in [:active :wagoe/storage :root] (str root)))))

(defn- boot [{:keys [ig-config config database profile prepare ready]} dbname]
  (fresh-database! database dbname)
  (when prepare (prepare (datasource database dbname)))
  (let [root (io/file (str (Files/createTempDirectory dbname (make-array java.nio.file.attribute.FileAttribute 0))) "files")]
    (.mkdirs root)
    {:system (doto (wt/start-system {:ig-config ig-config :profile (or profile :test)
                                     :config #(on-database ((or config identity) %) database dbname root)})
               ((or ready identity)))
     :datasource (datasource database dbname)
     :root root}))

(defn- copy-tree! [^java.io.File from ^java.io.File to]
  (doseq [^java.io.File f (reverse (file-seq to))] (.delete f))
  (doseq [^java.io.File f (file-seq from)
          :let [t (io/file to (str (.relativize (.toPath from) (.toPath f))))]]
    (if (.isDirectory f)
      (.mkdirs t)
      (Files/copy (.toPath f) (.toPath t)
                  (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING StandardCopyOption/COPY_ATTRIBUTES])))))

(defn- listing [^java.io.File root]
  (into #{} (map (juxt str #(.length ^java.io.File %) #(.lastModified ^java.io.File %)))
        (filter #(.isFile ^java.io.File %) (file-seq root))))

;; =============================================================================
;; The people in it
;; =============================================================================

(defn- user! [system word who role tenant-id]
  (user-ports/register-user (:wagoe/user-service system)
                            (cond-> {:email (str word "-" who "@" word ".example.com")
                                     :name (str (str/capitalize word) " " who) :role role :password password}
                              tenant-id (assoc :tenant-id tenant-id))))

(defn- member! [system tenant user role]
  (let [ms (:wagoe/membership-service system)
        m  (tenant-ports/invite-user ms (:id tenant) (:id user) role)]
    (tenant-ports/accept-invitation ms (:id m))))

(defn- people! [system word]
  (let [tenants (:wagoe/tenant-service system)
        tenant  (tenant-ports/create-new-tenant tenants {:slug (str word "-works") :name (str (str/capitalize word) " Works")})
        _       (tenant-ports/create-tenant-schema (:wagoe/tenant-repository system) (:schema-name tenant))
        admin   (user! system word "admin" :admin (:id tenant))
        member  (user! system word "member" :user (:id tenant))]
    (member! system tenant admin :admin)
    (member! system tenant member :member)
    {:word word :tenant tenant :admin admin :member member}))

(defn in-tenant
  "Run `f` as work of `tenant`, the way a job or an event handler of it runs."
  [system tenant f]
  ((:wagoe/in-tenant system) (:id tenant) (fn [& _] (f))))

(defn- signed-in
  "Cookies and token of `user`, as headers for later requests."
  [system user tenant]
  (let [c (wt/client system {:headers (if tenant {tenant-header (str (:id tenant))} {})})]
    (wt/sign-in! c (:email user) password)
    @(:cookies c)))

;; =============================================================================
;; Sending a probe
;; =============================================================================

(defn- readable
  "`handler`, its body as text also where a route left data the server cannot write."
  [handler]
  (fn [request]
    (update (handler request) :body #(if (coll? %) (json/generate-string %) %))))

(defn- send-probe [{:keys [system] :as _world} cookies {:keys [method path query body as headers]}]
  (try
    (wt/request (assoc (wt/client (update system :wagoe/http-handler readable) {:headers (merge {"accept" (if (str/starts-with? path "/web") "text/html" "application/json")}
                                                          (into {} (for [[k v] headers :when v] [k (str v)])))})
                       :cookies (atom cookies))
                method path
                (cond-> {}
                  (seq query) (assoc :query query)
                  (and body (= :form as)) (assoc :form body)
                  (and body (= :raw as))  (assoc :body (:text body) :headers {"content-type" (:type body)})
                  (and body (not (#{:form :raw} as))) (assoc :json body)))
    (catch Exception e {:status 500 :body (str "threw " (.getSimpleName (class e)) " " (ex-message e)) :headers {}})))

(defn- worked? [{:keys [status headers]}]
  (and (int? status) (< status 400)
       (not (str/includes? (str (get headers "Location")) "/web/login"))))

(def ^:private volatile-text
  [[#"\d{4}-\d\d-\d\d[T ]\d\d:\d\d(:\d\d(\.\d+)?)?(Z|[+-]\d\d:?\d\d)?" "<time>"]
   [#"\b\d\d:\d\d(:\d\d)?\b" "<time>"]
   [#"(?i)(took[-_a-z]*\"?\s*[:=]\s*)\d+" "$1<n>"]
   [#"\b\d+ ?ms\b" "<n>ms"]
   [#"[A-Za-z0-9_+/=.-]{40,}" "<token>"]
   [#"\b[A-Z2-7]{32}\b" "<token>"]])

(defn- plain
  "What an answer says, without what differs on every call: new ids, times, tokens."
  [known {:keys [status headers body]}]
  (let [clean (fn [s]
                (let [s (str/replace (str s) #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
                                     #(if (contains? known %) % "<id>"))]
                  (reduce (fn [s [re to]] (str/replace s re to)) s volatile-text)))]
    [status (clean (get headers "Location")) (clean (get headers "Content-Disposition")) (clean body)]))

;; =============================================================================
;; One probe, in both copies
;; =============================================================================

(defn- settle!
  "Run what the call left to jobs, then say what it changed, who heard and what
   failed, and put it all back."
  [{:keys [system snapshot root kept-root files heard settle failed-jobs]}]
  (let [failed (try (when settle (settle system))
                    (when (and (:wagoe/job-queue system) (pos? (wt/run-pending-jobs! system)))
                      (when settle (settle system))
                      (let [failed (remove #(contains? @failed-jobs (:id %)) (jobs/find-jobs (:wagoe/job-store system) {:status :failed}))]
                        (swap! failed-jobs into (map :id) failed)
                        (mapv #(str (:job-type %) ": " (get-in % [:error :message] (:error %))) failed)))
                    (catch Exception e [(str "after it: " (ex-message e))]))]
  ;; A message goes out on its connection's own thread
  (when (seq (wt/drain-realtime! system)) (Thread/sleep 30))
  (let [changes (doall (snapshot/changes snapshot))
        after   (when root (listing root))
        said    (vec (.toArray ^ConcurrentLinkedQueue heard))]
    (.clear ^ConcurrentLinkedQueue heard)
    (snapshot/restore! snapshot changes)
    (when-not (= after files) (copy-tree! kept-root root))
    {:changes changes :heard said :failed failed
     :files (when-not (= after files)
              (into #{} (map first) (concat (remove (or after #{}) files) (remove files after))))})))

(defn- run-only [world cookies thing]
  (if-let [f (:run thing)]
    (try {:status 200 :body (pr-str (f (assoc world :with (:with thing))))}
         (catch Exception e {:status 500 :body (str (ex-message e))}))
    (send-probe world cookies thing)))

(defn- run-in [world cookies thing]
  (let [answer (run-only world cookies thing)]
    (cond-> (assoc (settle! world) :answer answer)
      (and (:run thing) (= 500 (:status answer))) (update :failed (fnil conj []) (:body answer)))))

(defn- seen
  "Marks of `marks` that `text` holds and the probe did not already name."
  [marks thing text]
  (let [text (str text)
        gave (pr-str (select-keys thing [:path :query :body :headers :gave :with]))
        gave (str gave (str/join " " (for [m [(:query thing) (:body thing)] :when (map? m) [k v] m] (str (if (keyword? k) (name k) k) "=" v))))
        gave (str gave (java.net.URLDecoder/decode (str/replace gave #"%(?![0-9a-fA-F]{2})|\+" "%25") "UTF-8"))]
    (into [] (comp (filter #(str/includes? text %)) (remove #(str/includes? gave %)) (take 5)) marks)))

(defn- changed-part [before after]
  (into {} (remove (fn [[k v]] (and (contains? before k) (= v (get before k))))) after))

(defn- written
  "What a change says about whose data it touched: a leak, or nil."
  [{:keys [world-of owner-of ours b-id marks apart]} thing {:keys [table before after]}]
  (let [owner  #(when % (rows/owner world-of owner-of {:table table :row %}))
        whose  (into #{} (keep owner) [before after])
        new    (changed-part before after)
        op     (cond (nil? before) :added (nil? after) :removed :else :changed)
        fields (vec (sort (keys (if (= :changed op) new nil))))
        points (when (= ours (owner after)) (seq (filter #(= b-id (owner-of %)) (filter string? (vals new)))))
        copied (when after (seen marks thing (json/generate-string new)))]
    (cond
      (contains? whose b-id) {:kind :writes :what [table op fields]}
      points                 {:kind :points :what [table (vec points)]}
      (seq copied)           {:kind :copies :what [table copied]}
      ;; Nobody's row in a table kept per tenant is everybody's
      (and (empty? whose) (apart table)
           (nil? (get (or after before) "tenant_id")))
      {:kind :everyone :what [table op fields]})))

(defn- told
  "Leaks in who heard what: B, A about B, or a visitor more than a member."
  [{:keys [marks b-id]} thing heard]
  (let [by    (group-by (juxt :to :as) heard)
        a-ids (remove #{b-id} (distinct (map :to heard)))]
    (concat
     (for [{:keys [to text]} heard
           :let [m (seen marks thing text)]
           :when (or (= b-id to) (seq m))]
       {:kind :tells :what [(if (= b-id to) :b :a) (if (seq m) m (subs text 0 (min 120 (count text))))]})
     (for [a a-ids
           :let [member (into #{} (map (comp second #(plain #{} {:body (:text %)}) )) (by [a :member]))
                 text-of #(last (plain #{} {:body (:text %)}))
                 member (into member (map text-of) (by [a :member]))]
           v (by [a :visitor])
           :when (not (member (text-of v)))]
       {:kind :rank :what [:hears (subs (:text v) 0 (min 120 (count (:text v))))]}))))

(defn- findings
  "What the probe `thing` of tenant A shows about tenant B."
  [{:keys [marks known] :as judge} thing with without again]
  (let [shown (seen marks thing (str (:headers (:answer with)) (:body (:answer with))))
        [x y] (map (comp #(plain known %) :answer) [with without])]
    (cond-> (into [] (concat (keep #(written judge thing %) (:changes with))
                             (told judge thing (:heard with))))
      (seq shown)
      (conj {:kind :shows :what shown})

      (and (empty? shown) (not= x y) (= x (plain known (:answer (again)))))
      (conj {:kind (if (= (first x) (first y)) :differs :exists) :what [(first x) (first y)]})

      ;; Not a leak, but nothing was proven either
      (and (seq (:failed with)) (or (= :own (:aim thing)) (and (:run thing) (nil? (:aim thing)))))
      (conj {:kind :failed :what (:failed with)})

      (some (fn [f] (some #(str/ends-with? f (str "/" %)) marks)) (:files with))
      (conj {:kind :files :what (vec (:files with))}))))

;; =============================================================================
;; Finding requests that work
;; =============================================================================

(defn- router [system] (:reitit/router (meta (:wagoe/http-handler system))))

(defn- routes
  "[method route data] of every route that needs a signed-in user, the redirects
   of unversioned paths left out."
  [system]
  (let [paths (set (map first (r/routes (router system))))]
    (for [[path data] (r/routes (router system))
          :when (not (and (str/starts-with? path "/api/") (contains? paths (str "/api/v1" (subs path 4)))))
          method [:get :post :put :patch :delete]
          :when (contains? data method)
          :when (not (or (:public data) (:public (get data method))))]
      [method path (get data method)])))

(defn- candidates
  "Values of our rows for a path parameter: a column of its name, else any id.
   Those of a table the route is named after come first: only so many are tried."
  [our-rows route param]
  (let [column (str/replace param "-" "_")
        named  (fn [{:keys [table]}] (if (str/includes? route (last (str/split table #"[._]"))) 0 1))
        rows   (sort-by named our-rows)]
    (or (seq (distinct (keep #(get-in % [:row column]) rows)))
        ;; One per table
        (let [id-of (into {} (map (juxt :table #(get-in % [:row "id"]))) (reverse (filter #(get-in % [:row "id"]) rows)))]
          (distinct (keep (comp id-of :table) rows))))))

(defn- known-values
  "One of our values for each field name: a column's, and an id for each `<table>-id`."
  [our-rows]
  (into {} (concat (for [{:keys [row]} our-rows [k v] row :when (and (string? v) (seq v))] [(str/replace k "_" "-") v])
                   (for [{:keys [table row]} our-rows :when (get row "id")]
                     [(str (-> (last (str/split table #"[.]")) (str/replace "_" "-") (str/replace #"s$" "")) "-id") (get row "id")]))))

(defn- guesses
  "Requests worth trying on a route: the hints first, then values of our rows in the path and a
   body its schema accepts."
  [{:keys [our-rows params hints]} [method route data]]
  (let [given   (get hints [method route])
        names   (probe/path-params route)
        paths   (if (seq names)
                  (probe/combinations 60 (for [n names]
                                            [n (or (get params n)
                                                   (map #(if (vector? %) (first %) %) (candidates our-rows route n)))]))
                  [{}])
        known   (known-values our-rows)
        sampled (fn [k] (when-let [s (get-in data [:parameters k])]
                          (try (probe/sample known s) (catch Exception _ nil))))
        body    (sampled :body)]
    (concat
     (for [[n g] (map-indexed vector given)] (merge {:hint n :method method :route route :path (probe/fill route (:params g {}))} (dissoc g :params)))
     (for [p paths]
       (cond-> {:method method :route route :path (probe/fill route p)}
         (not= :get method) (assoc :body (or body {}) :as (if (str/starts-with? route "/web") :form :json))
         (= :get method)    (assoc :query (or (sampled :query) {})))))))

(defn- entities
  "The admin's entities, which only their names find."
  [{provider :wagoe/admin-schema-provider}]
  (when-let [names (and provider (requiring-resolve 'wagoe.admin.ports/list-available-entities))]
    {"entity" (sort (map name (names provider)))}))

(def ^:private per-route 6)

(defn- works
  "Up to `per-route` requests per route that succeed for A's admin, A's member or a platform
   admin. The pages they get are read for more: every link and form."
  [{:keys [world cookies] :as ctx}]
  (let [by-route (into {} (for [[m p d] (routes (:system world))] [[m p] [m p d]]))
        found    (atom {})
        tried    (atom #{})
        nearest  (atom {})
        refused  (atom {})
        known    (known-values (:our-rows ctx))
        ;; A refused value says more than a refused person
        near     (fn [a] ({400 0 409 0 422 0 500 1 404 2 403 3} (first a) 4))
        rt       (router (:system world))
        route-of (fn [p] (some-> (r/match-by-path rt (:path p)) :template))
        shape    (fn [p] [(vec (for [v (vals (:path-params (r/match-by-path rt (:path p))))]
                                 (if (get (:owner-of ctx) v) :id v)))
                          (sort (keys (:query p))) (when (map? (:body p)) (sort (keys (:body p)))) (:hint p)])
        attempt! (fn [p]
                   (let [k [(:method p) (:route p)]]
                     (when (and (by-route k) (not (contains? @tried p))
                                (< (count (get @found k)) (* 2 per-route))
                                (not (contains? (get @found k) (shape p))))
                       (swap! tried conj p)
                       (some (fn [who]
                               (let [{:keys [answer]} (run-in world (cookies who) p)]
                                 (when-not (worked? answer)
                                   (when (#{400 422} (:status answer)) (swap! refused assoc p (:body answer)))
                                   (swap! nearest update k #(let [a [(:status answer) (:path p) (let [b (str/trim (str/replace (str (:body answer)) #"(?s)<style.*?</style>|<[^>]+>|\s+" " "))] (subs b 0 (min 200 (count b))))]]
                                                              (if (and % (<= (near %) (near a))) % a))))
                                 (when (worked? answer)
                                   (swap! found assoc-in [k (shape p)] (assoc p :by who))
                                   answer)))
                             [:admin :member :platform]))))
        crawl!   (fn crawl! [depth p]
                   (when-let [answer (attempt! p)]
                     ;; A POST's page too: it may ask to confirm
                     (when (and (pos? depth) (str/starts-with? (:path p) "/web"))
                       (doseq [o (probe/offered (str (:body answer)))
                               :let [route (route-of o)] :when route]
                         (let [o (assoc o :route route)]
                           (when-not (crawl! (dec depth) o)
                             (some->> (probe/filled-in known o) (crawl! (dec depth)))))))
                     answer))
        ;; A refusal that names the wrong fields says what to send next
        corrected! (fn [n p]
                     (loop [n n p p]
                       (when-not (crawl! 3 p)
                         (when-let [better (and (pos? n) (not= :raw (:as p))
                                                (some->> (get @refused p) parse (probe/corrected known p)))]
                           (recur (dec n) better)))))]
    ;; The hints first: what they make is there for the rest
    (doseq [r (vals by-route), g (guesses ctx r)] (corrected! 4 g))
    ;; What made a thing also changes one
    (doseq [[[method route] :as r] by-route
            :when (and (#{:put :patch} method) (empty? (get @found [method route])))
            made  (vals (get @found [:post (str/replace route #"/[^/]+$" "")]))
            g     (guesses ctx (val r))]
      (corrected! 2 (assoc g :body (:body made) :as (:as made))))
    {:works   (vec (mapcat vals (vals @found)))
     :missing (vec (sort-by pr-str (for [k (keys by-route) :when (empty? (get @found k))] (into k (get @nearest k)))))}))

(defn- observe!
  "Everyone in `listeners`, {:as :tenant :user :role}, listens on `world`; what they hear goes on one list."
  [{:keys [system] :as world} observe listeners]
  (let [heard (ConcurrentLinkedQueue.)]
    (doseq [{:keys [as tenant] :as who} listeners
            listen (when observe (observe system who))]
      (listen (fn [text] (.add heard {:to (str (:id tenant)) :as as :text (str text)}))))
    (assoc world :heard heard)))

(defn- keep-as-is! [{:keys [root datasource] :as world}]
  (let [kept (io/file (.getParentFile ^java.io.File root) "kept")]
    (copy-tree! root kept)
    (copy-tree! kept root)
    (assoc world :snapshot (snapshot/take! datasource) :kept-root kept :files (listing root)
           :failed-jobs (atom #{}))))

;; =============================================================================
;; Copies to work in
;; =============================================================================

(defn- in-parallel [n f xs]
  (let [pool (Executors/newFixedThreadPool n)]
    (try (mapv deref (mapv #(.submit pool ^Callable (fn [] (f %))) xs))
         (finally (.shutdown pool)))))

(defn- a-copy!
  "Another boot of the app, holding `rows` and the files of `original`, but
   those whose key one of `lost` is."
  [opts dbname original tenants rows lost]
  (let [{:keys [system datasource root] :as world} (boot opts dbname)]
    (doseq [t tenants]
      (tenant-ports/create-tenant-schema (:wagoe/tenant-repository system) (:schema-name t)))
    (snapshot/fill! datasource rows)
    (copy-tree! (:kept-root original) root)
    (doseq [^java.io.File f (file-seq root)
            :when (and (.isFile f) (some #(str/includes? (str f) (str "/" %)) lost))]
      (.delete f))
    (keep-as-is! world)))

(defn- close! [{:keys [snapshot system]}]
  (some-> snapshot snapshot/close!)
  (wt/stop-system system))

(defn- on-stages
  "`(f stage x)` for each of `xs`, each stage doing one at a time; every result, in
   order. Once `enough?` says so of one, the rest is left."
  [stages enough? f xs]
  (let [free (ArrayBlockingQueue. (count stages) false stages)
        done (atom false)]
    (into [] cat (in-parallel (count stages)
                              (fn [x]
                                (when-not @done
                                  (let [stage (.take free)]
                                    (try (let [found (doall (f stage x))]
                                           (when (enough? found) (reset! done true))
                                           found)
                                         (finally (.put free stage))))))
                              xs))))

;; =============================================================================
;; The proof
;; =============================================================================

(defn- afterwards
  "What A can read of B once `thing` is done and not undone: an id that got in
   may open more than it gives away itself."
  [{:keys [marks]} {:keys [with]} cookies thing reads]
  (run-only with cookies thing)
  (let [shown (doall (for [r reads
                           :let [{:keys [headers body]} (run-only with cookies r)
                                 m (remove (set (seen marks r (pr-str thing))) (seen marks (assoc r :gave (pr-str thing)) (str headers body)))]
                           :when (seq m)]
                       [(:path r) (vec m)]))]
    (settle! with)
    (when-let [[path what] (first shown)]
      [{:kind :opens :what [path what]}])))

(defn- judged
  "Findings for `thing` done by `who`, on `stage`, a pair of copies."
  [{:keys [judge cookies reads]} stage who thing]
  (let [c       (cookies who)
        w       (future (run-in (:with stage) c thing))
        wo      (run-in (:without stage) c thing)
        w       @w
        found   (findings judge thing w wo #(run-in (:with stage) c thing))
        found   (cond-> found
                  (and (not (:run thing)) (some (comp #{:points :copies} :kind) found))
                  (into (afterwards judge stage c thing reads)))]
    (mapv #(assoc % :as who :probe (dissoc thing :run)) found)))

(defn- in-place-of
  "An answer with one person's own strings read as the other's."
  [names answer]
  (update answer :body #(reduce (fn [s [a b]] (str/replace s a b)) (str %) names)))

(defn- as-visitor
  "Findings for the user who runs B and is a plain member of A. What they may do
   in B stays theirs when they name B from A; in A they get what a member gets."
  [{:keys [cookies tenants visitor-id visitor-as-member judge] :as ctx} {:keys [with] :as stage} probe]
  (let [[a-id b-id] tenants
        at      (fn [id] (update probe :headers #(merge {tenant-header id} %)))
        answer  (fn [who p] (:answer (run-in with (cookies who) p)))
        theirs? (delay (worked? (answer :visitor (at b-id))))
        found   (into [] (remove #(and (#{:shows :exists :differs :writes} (:kind %)) (not= :own (:aim probe)) @theirs?))
                      (judged ctx stage :visitor (at a-id)))]
    (into found
          (when (and (= :own (:aim probe)) (not (str/includes? (pr-str probe) visitor-id)))
            (let [[v m] (map #(answer % (at a-id)) [:visitor :member])
                  said  #(plain (:known judge) (in-place-of visitor-as-member %))]
              (cond
                (and (worked? v) (not (worked? m))) [{:kind :rank :as :visitor :probe (at a-id) :what [(:status v) (:status m)]}]
                (and (worked? v) (not= (said v) (said m)))
                [{:kind :unlike :as :visitor :probe (at a-id)
                  :what [(let [[x y] (map (comp str last said) [v m])
                                     n (count (take-while true? (map = x y)))]
                                 (subs x (max 0 (- n 40)) (min (count x) (+ n 80))))]}]))))))

(def ^:private credentials
  "Columns that decide who can sign in as someone."
  #{"email" "password_hash" "mfa_enabled" "mfa_secret" "mfa_backup_codes"})

(defn- on-shared-people
  "Findings for A's admin acting on someone who also works in B: their sign-in
   opens B, so A may not change it."
  [{:keys [cookies shared-pairs]} {:keys [with]} probe]
  (when (and (= :own (:aim probe)) (not= :get (:method probe)))
    (for [p (probe/instead shared-pairs probe)
          {:keys [table before after]} (:changes (run-in with (cookies :admin) p))
          :let [touched (filter credentials (keys (changed-part before after)))]
          :when (and before (seq touched) (some #(= (get before "id") (second %)) shared-pairs))]
      {:kind :takes-over :as :admin :probe p :what [table (vec touched)]})))

(defn- on-theirs
  "What A hears when the platform's own admin works on B's data, and B's only."
  [{:keys [cookies tenants judge ours shared-ids]} {:keys [with]} probe]
  (when (and (= :named (:aim probe)) (not= :get (:method probe))
             (let [said (pr-str (select-keys probe [:path :query :body]))]
               (not-any? #(str/includes? said %) (concat shared-ids (keep #(get-in % [:row "id"]) ours)))))
    (let [[a-id _] tenants]
      (for [{:keys [kind] :as f} (told judge {} (filter #(= a-id (:to %)) (:heard (run-in with (cookies :platform) probe))))
            :when (= :tells kind)]
        (assoc f :as :platform :probe probe)))))

(defn- by-request [ctx stage probe]
  (concat (judged ctx stage :admin probe)
          (judged ctx stage :member probe)
          (when-not (= :header (:aim probe)) (as-visitor ctx stage probe))
          (on-shared-people ctx stage probe)
          (on-theirs ctx stage probe)))

(defn- by-work [{:keys [a ghost judge] :as ctx} {:keys [with] :as stage} act]
  (let [as-work-of (fn [tenant] (update act :run (fn [run] #(in-tenant (:system %) tenant (fn [] (run %))))))]
    (concat
     (judged ctx stage :tenant (as-work-of (:tenant a)))
     ;; A tenant without its schema: what it writes must not land where all share
     (for [c (when (not= :named (:aim act)) (:changes (run-in with nil (as-work-of ghost))))
           :let [f (or (written judge act c)
                       ;; Whoever's it looks like: in public it is everybody's
                       (when (and ((:apart judge) (:table c)) (nil? (get (or (:after c) (:before c)) "tenant_id")))
                         {:kind :everyone :what [(:table c)]}))]
           :when f]
       (assoc f :as :tenant-without-schema :probe (dissoc act :run))))))

(defn- homeless
  "A tenant whose schema is gone must be refused: PostgreSQL would run its work
   on the tables in public that every tenant falls back to."
  [{:keys [a ghost]} {{:keys [system snapshot]} :with}]
  (let [per-schema (some #(str/starts-with? % (str (:schema-name (:tenant a)) ".")) (keys (:tables snapshot)))
        at         (try (in-tenant system ghost #(:s (db/execute-one! (:wagoe/db-context system) ["SELECT current_schema() AS s"])))
                        (catch Exception _ nil))]
    (when (and per-schema (= "public" at))
      [{:kind :everyone :what ["public"] :as :tenant-without-schema :probe {:name "work of a tenant without its schema"}}])))

(defn- roles!
  "Give people in `tenant` the roles the app's modules declare: `admins` all of
   them, everyone in it those that only read. Without a role a new app refuses
   its own routes to everyone, and a refusal proves nothing."
  [{groups :wagoe/user-group-service} {:keys [word tenant]} admins]
  (when groups
    (group-service/in-tenant
     groups (:id tenant)
     (fn []
       (let [roles (filter #(= :code (:source %)) (user-ports/list-roles groups))
             reads (filter (fn [r] (every? #(= "read" (name %)) (:permissions r))) roles)]
         (when (seq roles)
           (user-ports/import-groups! groups [{:name (str word " leads") :members (mapv :id admins) :roles (mapv #(hash-map :role (:name %)) roles)}] {}))
         (doseq [r reads]
           (user-ports/add-group-role groups (group/everyone-id-of (:id tenant)) {:role (:name r)})))))))

(defn- cast! [{:keys [seed]} {:keys [system datasource]}]
  (let [a        (people! system "alpha")
        b        (people! system "bravo")
        platform (user! system "platform" "admin" :admin nil)
        ;; Runs B, plain member of A; and the other way round
        visitor  (user! system "visiting" "visitor" :admin (:id (:tenant b)))
        commuter (user! system "commuting" "commuter" :user (:id (:tenant a)))
        ghost    (tenant-ports/create-new-tenant (:wagoe/tenant-service system) {:slug "ghost-works" :name "Ghost Works"})]
    ;; Creating a tenant may have made its schema; this one is there to have none
    (jdbc/execute! datasource [(str "DROP SCHEMA IF EXISTS " (:schema-name ghost) " CASCADE")])
    (member! system (:tenant a) visitor :member)
    (member! system (:tenant b) visitor :admin)
    (member! system (:tenant a) commuter :member)
    (member! system (:tenant b) commuter :admin)
    ;; A tenant's groups take only who has their account there
    (roles! system a [(:admin a)])
    (roles! system b [(:admin b) visitor])
    (let [[a b] (mapv #(merge % (when seed (seed system %))) [a b])]
      ;; Whatever the app's own seed left empty
      (doseq [{:keys [word tenant admin member]} [a b]
              schema ["public" (:schema-name tenant)]]
        (seed/fill! datasource {:schema schema :per-tenant? (not= "public" schema) :tenant-id (:id tenant) :word word
                                :ids {"users" [(str (:id member)) (str (:id admin))]
                                      "auth_users" [(str (:id member)) (str (:id admin))]}}))
      {:a a :b b :visitor visitor :commuter commuter :ghost ghost
       :cookies {:admin    (signed-in system (:admin a) nil)
                 :member   (signed-in system (:member a) nil)
                 :visitor  (signed-in system visitor (:tenant b))
                 :platform (signed-in system platform nil)
                 :b-admin  (signed-in system (:admin b) nil)}})))

(defn- picture
  "Whose every row is, read once from the first copy."
  [{:keys [snapshot]} {:keys [a b visitor commuter]}]
  (let [[a-id b-id] (map (comp str :id :tenant) [a b])
        shared      (into #{} (map (comp str :id)) [visitor commuter])
        all         (remove (comp rows/bookkeeping? :table) (snapshot/rows (:conn snapshot) (:tables snapshot)))
        world-of    {:tenant-column "tenant_id" :tenants-table "public.tenants" :shared shared
                     :by-schema {(:schema-name (:tenant a)) a-id (:schema-name (:tenant b)) b-id}}
        owner-of    (rows/ownership world-of all)
        owner       #(rows/owner world-of owner-of %)
        marks       (rows/marks world-of parse owner-of all b-id)
        theirs      (filterv #(= b-id (owner %)) all)
        known       (into #{} (mapcat #(rows/strings parse (:row %))) all)
        identity-of (fn [u] (map (comp str u) [:id :email :name]))]
    {:tenants [a-id b-id] :visitor-id (str (:id visitor)) :all all :owner-of owner-of :theirs theirs
     :ours         (filterv #(= a-id (owner %)) all)
     ;; B itself and the shared people's places in it stay: they are known to A
     :without      (remove #(and (= b-id (owner %)) (not= "public.tenants" (:table %))
                                 (not (shared (get-in % [:row "user_id"]))))
                           all)
     :pairs        (assoc (rows/counterparts world-of owner-of all a-id b-id) "alpha" "bravo" "Alpha" "Bravo")
     :columns      (rows/columns theirs)
     :shared-pairs (for [ours [(:member a) (:admin a)], other [commuter visitor], k [:id :email]] [(str (k ours)) (str (k other))])
     :shared-ids shared
     :visitor-as-member (map vector (identity-of visitor) (identity-of (:member a)))
     :judge        {:marks marks :known known :world-of world-of :owner-of owner-of :ours a-id :b-id b-id
                    ;; Tables kept apart by tenant: by a column, or by a schema with one of the same name
                    :apart  (into (into #{} (comp (filter (fn [[_ cs]] (some #{"tenant_id"} cs))) (map key)) (:tables snapshot))
                                  (keep #(when-let [[_ t] (re-matches (re-pattern (str (:schema-name (:tenant a)) "[.](.+)")) %)] (str "public." t)))
                                  (keys (:tables snapshot)))}}))

(def ^:private known-allowed
  "What Wagoe's own routes let a tenant notice of another, on purpose."
  {[:post "/api/v1/tenants/:tenant-id/memberships" :points]
   "Inviting someone who has an account in another tenant is what memberships are for; they must accept."
   [:post "/api/v1/tenants/:tenant-id/memberships" :exists]
   "An invitation needs the user's random id, and says no more than that the id exists."
   [:post "/api/v1/workflow/instances" :points]
   "entity-id is the caller's own label: workflow never looks the entity up."
   [:post "/api/v1/push/devices" :exists]
   "A device token is a secret of the device; whoever holds it is told it is in use elsewhere."})

(defn- with-known-assets
  "(f), looking each stylesheet and script a page links up once: they do not
   change meanwhile, and the lookup is most of what a page costs."
  [f]
  (if-let [v (resolve 'wagoe.platform.shell.http.reitit-router/asset-version)]
    (with-redefs-fn {v (memoize @v)} f)
    (f)))

(defn- prove-alone
  [{:keys [hints params actions observe settle pairs on-step first-only? only database] :as opts}]
  (let [allowed (merge known-allowed (:allowed opts))
        started (System/currentTimeMillis)
        clock   (atom [])
        tick!   #(do (swap! clock conj [% (quot (- (System/currentTimeMillis) started) 1000)]) (when on-step (on-step %)))
        opened  (atom [])
        open!   (fn [world] (swap! opened conj world) world)
        with    (boot opts "wagoe_prove_with")
        system  (:system with)]
    (when-not (:wagoe/tenant-service system)
      (close! with)
      (throw (ex-info "This app has no tenants: its :test profile starts no :wagoe/tenant." {:type :configuration-error})))
    (try
      (with-known-assets
       (fn []
      (let [{:keys [a b visitor cookies] :as people} (cast! opts with)
            ;; What an app writes on a first visit is part of the start, not a change
            _        (doseq [c (vals cookies), [m p] (routes system)
                             :when (and (= :get m) (empty? (probe/path-params p)))]
                       (send-probe with c {:method :get :path p}))
            with     (keep-as-is! with)
            {:keys [all without ours theirs tenants] :as pic} (picture with people)
            copies   (or pairs (max 1 (quot (.availableProcessors (Runtime/getRuntime)) 2)))
            ;; A file goes with the row that names it
            keys-of  (fn [rows] (into #{} (comp (mapcat (comp vals :row)) (filter #(and (string? %) (.isFile (io/file (:root with) ^String %))))) rows))
            b-files  (remove (keys-of without) (keys-of theirs))
            copy!    (fn [[dbname rows]] (open! (a-copy! opts dbname with (map :tenant [a b]) rows (when (identical? rows without) b-files))))
            [w wo]   (split-at (dec copies)
                               (in-parallel 2 copy! (concat (for [n (range 1 copies)] [(str "wagoe_prove_with_" n) all])
                                                            (for [n (range copies)] [(str "wagoe_prove_without_" n) without]))))
            in-a     [{:as :admin :tenant (:tenant a) :user (:admin a) :role :admin}
                      {:as :member :tenant (:tenant a) :user (:member a) :role :member}
                      {:as :visitor :tenant (:tenant a) :user visitor :role :member}]
            in-b     [{:as :admin :tenant (:tenant b) :user (:admin b) :role :admin}]
            listen!  #(assoc (observe! %1 observe %2) :settle settle)
            stages   (mapv (fn [with without] {:with (listen! with (concat in-a in-b)) :without (listen! without in-a)})
                           (cons with w) wo)
            _        (tick! :ready)
            {:keys [works missing]}
            (works {:world (:with (first stages)) :cookies cookies :our-rows ours :owner-of (:owner-of pic)
                    :hints (when hints (hints system a)) :params (merge (entities system) (when params (params system a)))})
            _        (when (empty? works)
                       (throw (ex-info "No request worked for anyone, so nothing can be proven." {:type :nothing-worked :routes missing})))
            _        (tick! :requests-found)
            probes   (distinct (mapcat #(probe/attacks {:counterparts (:pairs pic) :columns (:columns pic) :tenants tenants :header tenant-header}
                                                       (dissoc % :by :hint))
                                       (filter #(or (nil? only) (str/starts-with? (:route %) only)) works)))
            key-of   (fn [{:keys [kind probe]}] [(:method probe) (or (:route probe) (:name probe)) kind])
            enough?  (fn [found] (and first-only? (some #(not (or (#{:failed :unlike} (:kind %)) (contains? allowed (key-of %)))) found)))
            ctx      (merge pic people {:reads (filterv #(= :get (:method %)) (map #(dissoc % :by :hint) works))})
            routed   (on-stages stages enough? (partial by-request ctx) probes)
            _        (tick! :routes-tried)
            worked   (when-not (enough? routed) (on-stages stages enough? (partial by-work ctx)
                                                                      (when actions (mapcat #(probe/work-attacks {:counterparts (:pairs pic)} %) (actions system a)))))
            worked   (concat (homeless ctx (first stages)) worked)
            {failed true found false} (group-by #(= :failed (:kind %)) (distinct (concat routed worked)))
            {look true found false} (group-by #(= :unlike (:kind %)) found)
            {ok true leaks false} (group-by #(contains? allowed (key-of %)) found)
            total    (count (routes system))]
        {:leaks    (vec leaks)
         :allowed  (mapv #(assoc % :why (allowed (key-of %))) ok)
         :look     (mapv #(assoc % :why (allowed (key-of %))) look)
         :unproven {:routes missing
                    :work (vec (distinct (for [{:keys [probe what]} failed] [(or (:name probe) [(:method probe) (:route probe)]) what])))
                    :tables (vec (for [[t cs] (:tables (:snapshot with))
                                       :when (and (some #{"tenant_id"} cs) (not (some #(= t (:table %)) theirs)))] t))}
         :at       @clock
         :counts   {:routes total :proven (- total (count missing)) :requests (count probes) :works (count works)
                    :platform-only (count (filter #(every? #{:platform} %) (vals (update-vals (group-by (juxt :method :route) works) #(map :by %)))))
                    :marks (count (:marks (:judge pic))) :seconds (quot (- (System/currentTimeMillis) started) 1000)}})))
      (finally
        (run! close! (cons with @opened))
        (doseq [n (cons "wagoe_prove_with" (mapcat #(vector (str "wagoe_prove_with_" %) (str "wagoe_prove_without_" %)) (range (or pairs 16))))]
          (drop-database! database n))))))

(defn prove
  "Look for leaks between two tenants of an app. Options:
     :ig-config, :config, :profile   as `wagoe.test/start-system` takes them
     :database  {:host :port :user :password}, a superuser of a PostgreSQL to make databases in
     :prepare   (fn [datasource]) before the app boots on it, for tables it does not migrate
     :ready     (fn [system]) once it has, for handlers it registers itself
     :seed      (fn [system who]) writes one tenant's data, for what the app keeps better than a
                made-up row in every table with a tenant_id; called for each, `who` holding
                :word (\"alpha\" or \"bravo\"), :tenant, :admin and :member. Put :word in the texts
     :hints     (fn [system who]) -> {[method route] [{:params :query :body :as}]}, for a route
                whose request cannot be guessed
     :params    (fn [system who]) -> {\"name\" [value]}, for path parameters
     :actions   (fn [system who]) -> [{:name :run (fn [{:keys [system]}])}], work without a request:
                run as the tenant, what it returns and changes is judged the same way. Ids and names
                under :with are given to :run again, and once more as the other tenant's
     :observe   (fn [system {:keys [tenant user role]}]) -> [(fn [tell])], each to call `tell` with
                the text of every message that person gets
     :settle    (fn [system]) waits for what runs on threads of its own, event handlers say
     :allowed   {[method-or-nil route-or-name kind] \"why\"}
     :only      try only the routes that start with this
     :first-only? stop at the first leak
     :on-step   (fn [step]) hears :ready, :requests-found and :routes-tried
     :pairs     how many pairs of copies to work in at once, by default one per two processors

   Returns {:leaks [...] :allowed [...] :look [...] :unproven {:routes :work :tables} :counts {...}}.
   `:look` holds pages that show A's member who runs B something else than a
   plain member: often only their own account."
  [{:keys [database] :as opts}]
  (with-open [_ (alone! database)]
    (prove-alone opts)))
