(ns wagoe.tools.check-admin
  "`bb check:admin` (BOU-905): lints the admin's entity configs for meaning.
   The rules need every table's columns, so this runs
   `wagoe.admin.shell.check` on the JVM, which migrates an in-memory H2."
  (:require [babashka.process :as process]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [wagoe.tools.check :as check]))

(def ^:private quiet-logback
  "Migrations log every step: only warnings, on stderr, and no logback status."
  (str "<configuration>"
       "<statusListener class=\"ch.qos.logback.core.status.NopStatusListener\"/>"
       "<appender name=\"STDERR\" class=\"ch.qos.logback.core.ConsoleAppender\">"
       "<target>System.err</target><encoder><pattern>%-5level %logger{36} - %msg%n</pattern></encoder>"
       "</appender>"
       "<root level=\"WARN\"><appender-ref ref=\"STDERR\"/></root>"
       "</configuration>"))

(defn command
  "The JVM command running `main-ns` with `args`, `wagoe.admin.shell.check` by
   default. The monorepo keeps H2 in its :db alias; a generated app has it in
   :deps."
  ([framework? logback-path profile]
   (command framework? logback-path "wagoe.admin.shell.check" (when profile [profile])))
  ([framework? logback-path main-ns args]
   (into ["clojure" (str "-J-Dlogback.configurationFile=" logback-path)
          (if framework? "-M:db" "-M") "-m" main-ns]
         (remove nil?) args)))

(defn admin-dependency?
  "Whether `deps-text` declares wagoe-admin. Read, not searched: the generated
   deps.edn names it in a comment too."
  [deps-text]
  (boolean (some-> deps-text edn/read-string :deps (contains? 'com.wagoe/wagoe-admin))))

(defn- admin-on-classpath? []
  (let [deps (io/file "deps.edn")]
    (and (.exists deps) (admin-dependency? (slurp deps)))))

(defn- run-jvm
  "Runs `main-ns` with `args` on the JVM, quiet, and exits with its code."
  [main-ns args]
  (let [framework? (check/framework-repo?)]
    (if (or framework? (admin-on-classpath?))
      (let [logback (doto (java.io.File/createTempFile "wagoe-check-admin" ".xml")
                      .deleteOnExit
                      (spit quiet-logback))]
        (System/exit (:exit (apply process/shell {:continue true}
                                   (command framework? (str logback) main-ns args)))))
      (println "No wagoe-admin in deps.edn: nothing to check."))))

(defn -main [& [profile]]
  (run-jvm "wagoe.admin.shell.check" [profile]))

(defn explain
  "`bb admin:explain <entity> [profile]` (BOU-903)."
  [& args]
  (run-jvm "wagoe.admin.shell.explain" args))
