(ns wagoe.cli.main
  ;; The catalogue is the only version the CLI has — `:cli-version` there is
  ;; gated by `bb check:versions` and rewritten by `bb bump`. A literal here
  ;; answered `1.0.0-beta-5` for four releases after beta-5, because no rule
  ;; reads a printed banner. Required eagerly rather than per-command like the
  ;; rest: it loads the catalogue behind a delay, so nothing is read until asked.
  (:require [wagoe.cli.catalogue :as catalogue]))

(defn- usage []
  (println "wagoe — Wagoe Framework project tool")
  (println)
  (println "Commands:")
  (println "  wagoe new <project-name>             Create a new project")
  (println "  wagoe add <module>                   Add a module to the current project")
  (println "  wagoe doctor                         Check this project and say what to do next")
  (println "  wagoe prove                          Test whether one tenant can see another's data")
  (println "  wagoe list modules                   List available modules")
  (println "  wagoe list modules --json            Machine-readable module list")
  (println "  wagoe agents update [--check]        Refresh framework sections of AGENTS.md after an upgrade")
  (println "  wagoe upgrade [--dry-run | --apply]  Rewrite deprecated config keys and names (diff by default)")
  (println "  wagoe version                        Show CLI version")
  (println)
  (println "wagoe <command> --help shows a command's usage."))

(def ^:private command-usage
  {"new"     ["Usage: wagoe new <project-name> [--force] [--skip-git] [--no-user]"
              ""
              "Create a project in ./<project-name>. The name is kebab-case."
              "  --force     write into a directory that is not empty"
              "  --skip-git  do not run git init"
              "  --no-user   leave out the user module (auth, sessions, MFA)"]
   "add"     ["Usage: wagoe add <module>"
              ""
              "Add a module to the project in the current directory: its"
              "dependency, and its keys in each profile's config.edn."
              "Run 'wagoe list modules' to see the modules."]
   "list"    ["Usage: wagoe list modules [--json]"
              ""
              "List the modules 'wagoe add' knows, as a table or as JSON."]
   "agents"  ["Usage: wagoe agents update [--check] [--modules]"
              ""
              "Refresh the framework sections of AGENTS.md after an upgrade."
              "  --check    exit 1 when AGENTS.md is out of date, write nothing"
              "  --modules  refresh only the module lists"]
   "prove"   ["Usage: wagoe prove [--database URL] [--only ROUTE] [--out DIR] [--profile NAME]"
              ""
              "Run this app twice, with and without a second tenant's data, and act as"
              "the first tenant on every route. Anything that differs is a leak."
              "Writes target/prove/report.html; exits 1 when something leaked."
              "  --database  a PostgreSQL that may make databases, default"
              "              postgresql://postgres:postgres@localhost:5432"
              "  --only      try only routes that start with this, while fixing one"
              "  --out       where the report goes"
              "  --profile   config profile to boot, default test"
              ""
              "prove.edn, all optional: :name, :app, :options, :allowed."]
   "version" ["Usage: wagoe version"
              ""
              "Show the CLI version."]})

(defn- help?
  [args]
  (some #{"--help" "-h"} args))

(defn- print-command-help
  "Usage of `cmd`, or the overview when there is no such command."
  [cmd]
  (cond
    (= "doctor" cmd)      (do (require 'wagoe.cli.doctor)
                              ((resolve 'wagoe.cli.doctor/print-help)))
    (= "upgrade" cmd)     (do (require 'wagoe.cli.upgrade)
                              (run! println @(resolve 'wagoe.cli.upgrade/usage)))
    (command-usage cmd)   (run! println (command-usage cmd))
    :else                 (usage)))

(defn- dispatch [cmd rest-args]
  (case cmd
    "new"     (do (require 'wagoe.cli.new)
                  ((resolve 'wagoe.cli.new/-main) rest-args))
    "add"     (do (require 'wagoe.cli.add)
                  ((resolve 'wagoe.cli.add/-main) rest-args))
    "doctor"  (do (require 'wagoe.cli.doctor)
                  ((resolve 'wagoe.cli.doctor/-main) rest-args))
    "prove"   (do (require 'wagoe.cli.prove)
                  ((resolve 'wagoe.cli.prove/-main) rest-args))
    "list"    (do (require 'wagoe.cli.list-modules)
                  ((resolve 'wagoe.cli.list-modules/-main) rest-args))
    "agents"  (if (= (first rest-args) "update")
                (do (require 'wagoe.cli.agents-update)
                    ((resolve 'wagoe.cli.agents-update/-main) (rest rest-args)))
                (do (println "Usage: wagoe agents update [--check] [--modules]")
                    (System/exit 1)))
    "upgrade" (do (require 'wagoe.cli.upgrade)
                  ((resolve 'wagoe.cli.upgrade/-main) rest-args))
    "version" (println (str "wagoe CLI version "
                            (:cli-version (catalogue/load-catalogue))))
    (do (when cmd (println (str "Unknown command: " cmd "\n")))
        (usage)
        (System/exit (if cmd 1 0)))))

(defn -main [& args]
  (let [[cmd & rest-args] args]
    ;; Before dispatch, so `wagoe new --help` is not read as a project name.
    (cond
      (#{"--help" "-h"} cmd) (usage)
      (= "help" cmd)         (print-command-help (first rest-args))
      ;; `upgrade authorization` has its own usage, which its --help prints.
      (and (help? rest-args)
           (not= ["upgrade" "authorization"] [cmd (first rest-args)]))
      (print-command-help cmd)
      :else                  (dispatch cmd rest-args))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
