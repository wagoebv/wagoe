(ns wagoe.test.prove
  "`wagoe prove`: runs `wagoe.test.isolation/prove` on the app in this directory
   and writes a report. Reads prove.edn when there is one:

     {:name     \"Shop\"
      :app      shop.system-config/ig-config   ; found in src/ when left out
      :options  shop.prove/options             ; a map, or (fn [] map), for `prove`: :seed, :hints …
      :allowed  {[:post \"/api/v1/invites\" :points] \"why\"}}"
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [wagoe.test.isolation :as isolation]
            [wagoe.test.isolation.report :as report])
  (:import [java.net URI]
           [org.slf4j LoggerFactory]))

(def ^:private default-database "postgresql://postgres:postgres@localhost:5432")

(defn- refuse [message] (throw (ex-info message {::refused true})))

(defn parse-args
  "{:database :out :profile :only} from the command line; throws on what it does not know."
  [args]
  (loop [[flag value & more :as left] args, opts {}]
    (cond
      (empty? left) opts
      (and value (#{"--database" "--out" "--profile" "--only"} flag)) (recur more (assoc opts (keyword (subs flag 2)) value))
      :else (refuse (str "Unknown or incomplete option: " flag)))))

(defn database
  "A `postgresql://user:password@host:port` as `prove` takes it. Another machine's
   only with `?allow-remote`: `prove` drops and makes databases there."
  [url]
  (let [uri (URI. url)
        [user password] (str/split (or (.getUserInfo uri) "postgres") #":" 2)
        host (or (.getHost uri) "localhost")]
    (when-not (or (#{"localhost" "127.0.0.1" "[::1]"} host) (= "allow-remote" (.getQuery uri)))
      (refuse (str host " is not this machine. Prove makes and drops databases called wagoe_prove_*;"
                   " add ?allow-remote to the URL when it is a test server.")))
    {:host host :port (if (neg? (.getPort uri)) 5432 (.getPort uri)) :user user :password (or password "")}))

(defn- resolved [sym]
  (or (try (requiring-resolve sym) (catch java.io.FileNotFoundException _ nil))
      (refuse (str sym " is not on the classpath."))))

(defn find-app
  "The `ig-config` of the only src/**/system_config.clj."
  [dir]
  (let [src   (io/file dir "src")
        found (filter #(= "system_config.clj" (.getName ^java.io.File %)) (file-seq src))]
    (when-not (= 1 (count found))
      (refuse "Say which app in prove.edn: {:app my-app.system-config/ig-config}"))
    (symbol (-> (str (.relativize (.toPath src) (.toPath ^java.io.File (first found))))
                (str/replace #"\.clj$" "") (str/replace "/" ".") (str/replace "_" "-"))
            "ig-config")))

(def ^:private steps
  {:ready          "The app runs, once with and once without a second tenant."
   :requests-found "Found the requests that work. Trying each against the other tenant."
   :routes-tried   "Every route tried. Now background work."})

(defn- hush!
  "Refusals are what this provokes, so the app's own log would bury the result.
   By reflection: which logger an app has is its own choice."
  []
  (when-let [level (try (Class/forName "ch.qos.logback.classic.Level") (catch ClassNotFoundException _ nil))]
    (let [call (fn [target method & args] (clojure.lang.Reflector/invokeInstanceMethod target method (object-array args)))
          off  (clojure.lang.Reflector/getStaticField ^Class level "OFF")]
      (doseq [logger (call (LoggerFactory/getILoggerFactory) "getLoggerList")
              :when (call logger "getLevel")]
        (call logger "setLevel" off)))))

(defn- version [dir]
  (let [{:keys [exit out]} (try (shell/sh "git" "describe" "--always" "--dirty" :dir dir) (catch Exception _ {:exit 1}))]
    (when (zero? exit) (str/trim out))))

(defn run
  "Exit code: 0 when nothing leaked, 1 when something did, 2 when it could not run."
  [dir args]
  (try
    (let [file     (io/file dir "prove.edn")
          about    (if (.exists file) (edn/read-string (slurp file)) {})
          opts     (parse-args args)
          extra    (some-> (:options about) resolved deref)
          extra    (if (fn? extra) (extra) extra)
          url      (or (:database opts) (System/getenv "PROVE_DATABASE_URL") default-database)
          out      (io/file dir (or (:out opts) "target/prove"))
          _        (hush!)
          result   (isolation/prove (merge {:on-step   #(println (steps %))
                                            :ig-config (some-> (or (:app about) (when-not (:ig-config extra) (find-app dir))) resolved deref)}
                                           extra
                                           {:database (database url)}
                                           (select-keys opts [:only])
                                           (when (:profile opts) {:profile (keyword (:profile opts))})
                                           {:allowed (merge (:allowed extra) (:allowed about))}))]
      (.mkdirs out)
      (spit (io/file out "report.edn") (with-out-str (pprint/pprint result)))
      (spit (io/file out "report.html")
            (report/html result {:app (or (:name about) (.getName (.getCanonicalFile (io/file dir)))) :version (version dir)
                                 :at (str (java.time.LocalDate/now)) :command "wagoe prove"}))
      (println (report/text result))
      (println (str "Report: " (io/file out "report.html")))
      (if (seq (:leaks result)) 1 0))
    (catch Exception e
      (let [cause (last (take-while some? (iterate ex-cause e)))]
        (println (str "Could not run: " (ex-message cause)))
        (when-not (::refused (ex-data cause))
          (println "It needs a PostgreSQL it may make databases in: --database postgresql://user:password@localhost:5432")))
      2)))

(defn -main [& args]
  (let [code (run "." args)]
    (shutdown-agents)
    (System/exit code)))
