(ns wagoe.bench.app
  "Measures a running app: examples/shop, packaged, on PostgreSQL, with
   production settings.

     bb bench:app                      this checkout
     bb bench:app --against 1.4.1      in turns with a tag or commit
     bb bench:app --quick              one short run, to see that it works

   Every version gets the same settings (dev/wagoe/bench/shop), rows and JVM
   flags. The load comes from this process, on the same machine, so compare
   numbers from one table and not from two machines. A difference inside the
   spread is no difference: give it more --runs."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.tools.cli :as cli]
            [next.jdbc :as jdbc]
            [wagoe.bench.report :as report])
  (:refer-clojure :exclude [run!])
  (:import (ch.qos.logback.classic Level Logger)
           (io.zonky.test.db.postgres.embedded EmbeddedPostgres)
           (java.lang.management ManagementFactory)
           (java.net ServerSocket URI URLEncoder)
           (java.net.http HttpClient HttpClient$Redirect HttpClient$Version
                          HttpRequest HttpRequest$BodyPublishers
                          HttpResponse HttpResponse$BodyHandlers)
           (java.time Duration)
           (java.util.concurrent TimeUnit)
           (org.slf4j LoggerFactory)))

(def ^:private work-dir (io/file "target" "bench"))

(def ^:private seed "dev/seeds/demo.edn")

;; =============================================================================
;; Versions
;; =============================================================================

(defn- say
  "One write, so lines printed side by side do not run together."
  [& words]
  (print (str (str/join " " words) "\n"))
  (flush))

(defn- side-by-side
  "`f` of each of `xs`, at the same time. For preparing, never for measuring."
  [f xs]
  (mapv deref (mapv #(future (f %)) xs)))

(defn- run! [dir env & args]
  (let [{:keys [exit out err]}
        (apply sh/sh (concat args [:dir (str dir) :env (merge (into {} (System/getenv)) env)]))]
    (when-not (zero? exit)
      (throw (ex-info (str "Failed in " dir ": " (str/join " " args) "\n" out err) {:exit exit})))
    (str/trim out)))

(defn- checkout-of
  "A directory with the repository at `ref`, unpacked once per commit."
  [ref]
  (let [sha (run! "." {} "git" "rev-parse" (str ref "^{commit}"))
        dir (io/file work-dir sha)]
    (when-not (.exists (io/file dir "deps.edn"))
      ;; Renamed when complete, so an interrupted run leaves no half checkout.
      (let [tar  (io/file work-dir (str sha ".tar"))
            part (io/file work-dir (str sha ".part"))]
        (.mkdirs part)
        (run! "." {} "git" "archive" "-o" (str tar) sha)
        (run! "." {} "tar" "-xf" (str tar) "-C" (str part))
        (run! "." {} "mv" (str part) (str dir))
        (io/delete-file tar)))
    (when-not (.exists (io/file dir "examples/shop" seed))
      (throw (ex-info (str ref " has no " seed " in examples/shop: 1.4.0 is the oldest that can be measured") {})))
    dir))

(defn- overlay!
  "The production settings, with the admin screens of the shop in `shop`.
   Also as the test profile: the seed command refuses to run in production."
  [shop id]
  (let [root (io/file work-dir (str "conf-" id))]
    (doseq [profile ["prod" "test"]
            :let    [conf (io/file root "conf" profile)]]
      (io/make-parents (io/file conf "admin" "x"))
      (io/copy (io/file "dev/wagoe/bench/shop/conf/prod/config.edn") (io/file conf "config.edn"))
      (doseq [f (.listFiles (io/file shop "resources/conf/dev/admin"))]
        (io/copy f (io/file conf "admin" (.getName f)))))
    (.getAbsolutePath root)))

(defn- build!
  "Builds the shop of `checkout`. The jar of a tag or commit is kept."
  [label checkout reuse?]
  (let [shop   (io/file checkout "examples/shop")
        jar    (io/file shop "target/shop-0.1.0.jar")
        config (overlay! shop (report/safe-name label))]
    (when-not (and reuse? (.exists jar))
      (say "Building" label)
      (run! shop {} "clojure" "-T:build" "uber"))
    {:label     label
     :id        (report/safe-name label)
     :shop      shop
     :packaged  ["-cp" (str config ":" (.getAbsolutePath jar)) "shop.main"]
     :source    ["-cp" (str config ":" (run! shop {} "clojure" "-Spath")) "clojure.main" "-m" "shop.main"]
     :classpath (str config ":" (.getAbsolutePath jar))}))

;; =============================================================================
;; Database
;; =============================================================================

;; Made up per run: production refuses to start on an example secret.
(def ^:private jwt-secret (str (random-uuid) (random-uuid)))

(defn- pg-env [^EmbeddedPostgres pg db]
  {"POSTGRES_HOST" "localhost" "POSTGRES_PORT" (str (.getPort pg)) "POSTGRES_DB" db
   "POSTGRES_USER" "postgres" "POSTGRES_PASSWORD" "postgres"
   "JWT_SECRET" jwt-secret})

(defn- add-orders!
  "Fills up to `rows` orders, each with a workflow in the order's own state, as
   the seed gives the first eight."
  [ds rows]
  (jdbc/execute! ds ["INSERT INTO orders (id, number, customer_email, total, status, created_at)
                      SELECT gen_random_uuid(), (1000 + n)::text, 'buyer' || n || '@demo.test',
                             (n % 500) + 0.95, (ARRAY['placed','paid','shipped','delivered'])[1 + n % 4],
                             now() - n * interval '1 minute'
                      FROM generate_series((SELECT count(*) + 1 FROM orders), ?) n" rows])
  (jdbc/execute! ds ["INSERT INTO workflow_instances (id, workflow_id, entity_type, entity_id, current_state, created_at, updated_at)
                      SELECT gen_random_uuid()::text, w.workflow_id, w.entity_type, o.id::text, o.status, o.created_at, o.created_at
                      FROM orders o CROSS JOIN (SELECT workflow_id, entity_type FROM workflow_instances LIMIT 1) w
                      WHERE NOT EXISTS (SELECT 1 FROM workflow_instances i WHERE i.entity_id = o.id::text)"])
  (jdbc/execute! ds ["VACUUM ANALYZE"]))

(defn- databases!
  "A database per number of rows, migrated and seeded by the version itself.
   Returns rows -> name."
  [^EmbeddedPostgres pg {:keys [label id shop classpath]} all-rows]
  (say "Preparing the databases of" label)
  (let [admin (.getPostgresDatabase pg)
        db    (fn [rows] (str "shop_" id "_" rows))
        first-db (db (first all-rows))
        tool  (fn [ns & args]
                (apply run! shop (assoc (pg-env pg first-db) "WAG_ENV" "test")
                       "java" "-Duser.timezone=UTC" "-cp" classpath "clojure.main" "-m" ns args))]
    (jdbc/execute! admin [(str "CREATE DATABASE " first-db)])
    (tool "wagoe.platform.shell.database.cli-migrations" "up")
    (tool "wagoe.platform.shell.database.cli-seed" seed "--system" "shop.system-config")
    (doseq [rows (rest all-rows)]
      (jdbc/execute! admin [(str "CREATE DATABASE " (db rows) " TEMPLATE " first-db)]))
    (doseq [rows all-rows]
      (let [ds (.getDatabase pg "postgres" (db rows))]
        (add-orders! ds rows)
        (assert (= rows (:n (jdbc/execute-one! ds ["SELECT count(*) AS n FROM orders"]))))))
    (into {} (map (juxt identity db)) all-rows)))

;; =============================================================================
;; The app
;; =============================================================================

(defn- free-port [] (with-open [s (ServerSocket. 0)] (.getLocalPort s)))

(defn- client ^HttpClient []
  (-> (HttpClient/newBuilder)
      (.version HttpClient$Version/HTTP_1_1)
      (.followRedirects HttpClient$Redirect/NEVER)
      (.build)))

(defn- request ^HttpRequest [url cookies form]
  (let [b (-> (HttpRequest/newBuilder (URI/create url)) (.timeout (Duration/ofSeconds 60)))]
    (when (seq cookies)
      (.header b "Cookie" (str/join "; " (map (fn [[k v]] (str k "=" v)) cookies))))
    (when form
      (.header b "Content-Type" "application/x-www-form-urlencoded")
      (.POST b (HttpRequest$BodyPublishers/ofString
                (str/join "&" (map (fn [[k v]] (str k "=" (URLEncoder/encode (str v) "UTF-8"))) form)))))
    (.build b)))

(defn- send! ^HttpResponse [^HttpClient c req]
  (.send c req (HttpResponse$BodyHandlers/ofString)))

(defn- set-cookies [^HttpResponse r]
  (into {} (map #(str/split (first (str/split % #";")) #"=" 2))
        (.allValues (.headers r) "set-cookie")))

(defn- sign-in!
  "The cookies of the seed's admin. By hand: a cookie jar withholds Secure
   cookies over plain HTTP."
  [c base]
  (let [page    (send! c (request (str base "/web/login") nil nil))
        cookies (set-cookies page)
        token   (second (re-find #"name=\"__anti-forgery-token\"[^>]*value=\"([^\"]*)\"" (.body page)))
        answer  (send! c (request (str base "/web/login") cookies
                                  {"__anti-forgery-token" token
                                   "email" "admin@demo.test" "password" "Demo-pass-1234"}))]
    (when-not (<= 300 (.statusCode answer) 399)
      (throw (ex-info (str "Signing in answered " (.statusCode answer)) {})))
    (merge cookies (set-cookies answer))))

(defn- resident-mb [^Process p]
  (/ (parse-long (run! "." {} "ps" "-o" "rss=" "-p" (str (.pid p)))) 1024.0))

(defn- heap-mb
  "The heap in use after a full collection: what the app holds on to. Resident
   memory mostly shows how far the heap was allowed to grow."
  [^Process p]
  (let [jcmd #(run! "." {} "jcmd" (str (.pid p)) %)]
    (jcmd "GC.run")
    (let [[_ n unit] (re-find #"(?i)used (\d+)([KM])" (jcmd "GC.heap_info"))]
      (cond-> (parse-long n) (= "K" unit) (/ 1024.0)))))

(defn- with-app
  "Starts the app, calls `(f base-url process seconds-to-first-page)`, stops it."
  [{:keys [shop label id]} command env jvm-opts f]
  (let [port (free-port)
        base (str "http://127.0.0.1:" port)
        log  (io/file work-dir (str id ".log"))
        pb   (doto (ProcessBuilder. ^java.util.List
                    (concat ["java" "-Duser.timezone=UTC"] jvm-opts command))
               (.directory shop)
               (.redirectErrorStream true)
               (.redirectOutput ^java.io.File log))
        _    (.putAll (.environment pb) (assoc env "WAG_ENV" "prod" "HTTP_PORT" (str port)))
        c    (client)
        t0   (System/nanoTime)
        p    (.start pb)
        ;; A killed JVM runs no `finally`, and would leave the app behind.
        hook (Thread. #(.destroyForcibly p))
        _    (.addShutdownHook (Runtime/getRuntime) hook)
        up?  #(try (= 200 (.statusCode (send! c (request (str base "/web/login") nil nil))))
                   (catch java.io.IOException _ false))]
    (try
      (while (not (up?))
        (when (or (not (.isAlive p)) (> (- (System/nanoTime) t0) 180e9))
          (throw (ex-info (str label " did not start, see " log) {})))
        (Thread/sleep 20))
      (f base p (/ (- (System/nanoTime) t0) 1e9))
      (finally
        (.destroy p)
        (when-not (.waitFor p 10 TimeUnit/SECONDS) (.destroyForcibly p))
        (.removeShutdownHook (Runtime/getRuntime) hook)))))

(defn- load!
  "`clients` clients asking for `url` as fast as they are answered. Any answer
   but 200 fails the measurement."
  [url cookies clients seconds]
  (let [c     (client)
        req   (request url cookies nil)
        t0    (System/nanoTime)
        until (+ t0 (long (* seconds 1e9)))
        work  (fn []
                (loop [times (transient [])]
                  (let [start (System/nanoTime)]
                    (if (>= start until)
                      (persistent! times)
                      (let [status (.statusCode (.send c req (HttpResponse$BodyHandlers/ofByteArray)))]
                        (when-not (= 200 status)
                          (throw (ex-info (str url " answered " status) {})))
                        (recur (conj! times (- (System/nanoTime) start))))))))
        times (into [] cat (mapv deref (mapv (fn [_] (future (work))) (range clients))))
        took  (/ (- (System/nanoTime) t0) 1e9)]
    (report/load-summary times took)))

;; =============================================================================
;; The measurement
;; =============================================================================

(defn- measure-rows
  "One packaged start with `rows` orders: [measure value] pairs."
  [version env rows first? {:keys [clients seconds warmup jvm-opts]}]
  (with-app version (:packaged version) env jvm-opts
    (fn [base p started]
      (let [_       (Thread/sleep 2000)
            idle    (resident-mb p)
            cookies (sign-in! (client) base)
            orders  (str base "/web/admin/orders")
            page    (send! (client) (request orders cookies nil))
            _       (when-not (and (= 200 (.statusCode page)) (str/includes? (.body page) "@demo.test"))
                      (throw (ex-info (str "The orders list shows no orders: " (.statusCode page)) {})))
            _       (load! orders cookies clients warmup)
            pages   (load! orders cookies clients seconds)
            busy    (resident-mb p)
            heap    (heap-mb p)
            health  (when first?
                      (load! (str base "/health") nil clients (/ warmup 2))
                      (load! (str base "/health") nil clients seconds))
            label   (str "Orders list, " (report/fmt-count rows) " rows")]
        (cond-> [["Start, packaged (s)" started]
                 ["Memory after start (MB)" idle]
                 [(str label ": pages per second") (:per-second pages)]
                 [(str label ": slowest 1% (ms)") (:p99-ms pages)]
                 [(str "Memory after traffic, " (report/fmt-count rows) " rows (MB)") busy]
                 [(str "Heap in use after traffic, " (report/fmt-count rows) " rows (MB)") heap]]
          health (conj ["Health check: requests per second" (:per-second health)]))))))

(defn- machine []
  (str (System/getProperty "os.name") " " (System/getProperty "os.arch") ", "
       (or (try (run! "." {} "sysctl" "-n" "machdep.cpu.brand_string") (catch Exception _ nil))
           (some->> (io/file "/proc/cpuinfo") slurp (re-find #"model name\s*:\s*(.*)") second))
       ", " (.availableProcessors (Runtime/getRuntime)) " cores, Java "
       (System/getProperty "java.version")))

(def ^:private at-least-one [#(and % (pos? %)) "Must be a number from 1"])

(def ^:private options
  [[nil "--against REF" "Also measure this tag or commit, in turns; 1.4.0 or later"]
   [nil "--runs N" "Runs per version" :default 3 :parse-fn parse-long
    :validate at-least-one]
   [nil "--rows LIST" "Numbers of orders" :default [8 10000 1000000]
    :parse-fn #(mapv parse-long (str/split % #","))
    :validate [#(every? (fn [n] (and n (<= 8 n))) %) "Must be numbers from 8, the seed's orders"]]
   [nil "--clients N" "Requests at the same time" :default 16 :parse-fn parse-long
    :validate at-least-one]
   [nil "--seconds N" "Length of one measurement" :default 15 :parse-fn parse-long
    :validate at-least-one]
   [nil "--warmup N" "Seconds of load before measuring" :default 20 :parse-fn parse-long
    :validate at-least-one]
   ;; Fixed, or the heap and the garbage collector follow the machine. The count
   ;; sizes Java's thread pools; it does not keep the app off the other cores.
   [nil "--jvm-opts OPTS" "Flags for the app" :default ["-XX:ActiveProcessorCount=4" "-Xmx1g"]
    :parse-fn #(str/split % #" ")]
   [nil "--quick" "One short run with 8 orders"]
   ["-h" "--help"]])

(defn- measure! [{:keys [against runs rows jvm-opts] :as opts}]
  (.mkdirs work-dir)
  (.setLevel ^Logger (LoggerFactory/getLogger "io.zonky") Level/WARN)
  ;; First, before the builds are the load.
  (let [load-avg (.getSystemLoadAverage (ManagementFactory/getOperatingSystemMXBean))
        versions (side-by-side (fn [[label checkout reuse?]] (build! label (checkout) reuse?))
                               (cond->> [["checkout" #(io/file ".") false]]
                                 against (cons [against #(checkout-of against) true])))
        results  (atom {})
        measures (atom [])
        note!    (fn [{:keys [label]} pairs]
                   (doseq [[m v] pairs]
                     (println (format "  %-10s %-45s %s" label m (report/fmt v)))
                     (when-not (some #{m} @measures) (swap! measures conj m))
                     (swap! results update [m label] (fnil conj []) v)))]
    (with-open [pg (.start (EmbeddedPostgres/builder))]
      (let [dbs (into {} (side-by-side (fn [v] [(:label v) (databases! pg v rows)]) versions))]
        ;; The first start reads everything from disk. It counts for nobody.
        (let [{:keys [label packaged] :as v} (first versions)]
          (with-app v packaged (pg-env pg (get-in dbs [label (first rows)])) jvm-opts (fn [& _])))
        (doseq [n (range runs)]
          (println "Run" (inc n) "of" runs)
          ;; Turned around every run, so neither version always goes first.
          (doseq [v (if (even? n) versions (reverse versions))]
            (doseq [r rows]
              (note! v (measure-rows v (pg-env pg (get-in dbs [(:label v) r])) r (= r (first rows)) opts)))
            (note! v [["Start, from source (s)"
                       (with-app v (:source v) (pg-env pg (get-in dbs [(:label v) (first rows)])) jvm-opts
                         (fn [_ _ started] started))]])))))
    (println)
    (println (report/table @measures (map :label versions) @results))
    (println)
    (println (str (machine) ", load " (report/fmt load-avg) " at the start"))
    (println (format "%d runs, %d clients, %d s after %d s of warm-up, app flags %s, checkout %s"
                     runs (:clients opts) (:seconds opts) (:warmup opts) (str/join " " jvm-opts)
                     (run! "." {} "git" "describe" "--tags" "--always" "--dirty")))))

(defn -main [& args]
  (let [{:keys [options errors summary]} (cli/parse-opts args options)]
    (cond
      errors          (do (println (str/join "\n" errors)) (System/exit 1))
      (:help options) (println summary)
      :else           (measure! (cond-> options
                                  (:quick options) (assoc :runs 1 :rows [8] :seconds 5 :warmup 5))))
    (shutdown-agents)))
