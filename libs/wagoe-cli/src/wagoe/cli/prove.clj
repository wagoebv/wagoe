(ns wagoe.cli.prove
  "`wagoe prove`: starts `wagoe.test.prove` on the project's own classpath,
   since it boots the app.")

(defn command
  "The process that proves a project, with `args` handed through. An alias of its
   own, last: the app's :test has :main-opts, and those of the last alias count."
  [args]
  (into ["clojure" "-Sdeps" "{:aliases {:wagoe/prove {:main-opts [\"-m\" \"wagoe.test.prove\"]}}}" "-M:test:wagoe/prove"] args))

(defn -main [args]
  (let [exit (try (-> (ProcessBuilder. ^java.util.List (command args)) .inheritIO .start .waitFor)
                  (catch java.io.IOException _
                    (println "The Clojure CLI was not found. Install it from clojure.org.")
                    2))]
    (System/exit exit)))
