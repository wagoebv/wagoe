(ns wagoe.tools.check-admin
  "`bb check:admin` (BOU-905): lints the admin's entity configs for meaning.
   The rules need every table's columns, so this runs
   `wagoe.admin.shell.check` on the JVM, which migrates an in-memory H2."
  (:require [babashka.process :as process]
            [clojure.java.io :as io]
            [clojure.string :as str]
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
  "The JVM command for `profile`. The monorepo keeps H2 in its :db alias; a
   generated app has it in :deps."
  [framework? logback-path profile]
  (into ["clojure" (str "-J-Dlogback.configurationFile=" logback-path)
         (if framework? "-M:db" "-M") "-m" "wagoe.admin.shell.check"]
        (when profile [profile])))

(defn- admin-on-classpath?
  "Whether the app depends on wagoe-admin, without starting a JVM to ask."
  []
  (let [deps (io/file "deps.edn")]
    (and (.exists deps) (str/includes? (slurp deps) "wagoe-admin"))))

(defn -main [& [profile]]
  (let [framework? (check/framework-repo?)]
    (if (or framework? (admin-on-classpath?))
      (let [logback (doto (java.io.File/createTempFile "wagoe-check-admin" ".xml")
                      .deleteOnExit
                      (spit quiet-logback))]
        (System/exit (:exit (apply process/shell {:continue true}
                                   (command framework? (str logback) profile)))))
      (println "No wagoe-admin in deps.edn: nothing to check."))))
