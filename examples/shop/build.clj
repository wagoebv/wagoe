(ns build
  "Uberjar build for shop.

   Usage:
     clojure -T:build clean
     clojure -T:build uber      ; -> target/shop-<version>.jar
     java -jar target/shop-0.1.0.jar

   AOT-compiles shop.main, which is the same entry point
   `clojure -M:run` and the Dockerfile use."
  (:require [clojure.tools.build.api :as b]))

(def lib 'shop/shop)
(def version "0.1.0")
(def class-dir "target/classes")
(def uber-file (format "target/%s-%s.jar" (name lib) version))

(defn- basis []
  (b/create-basis {:project "deps.edn"}))

(defn clean [_]
  (b/delete {:path "target"})
  (println "Cleaned target/"))

(defn uber [_]
  (clean nil)
  (b/copy-dir {:src-dirs   ["src" "resources"]
               :target-dir class-dir})
  ;; compile-all adds the modules, which load by name when the app starts.
  (b/compile-clj {:basis      (basis)
                  :ns-compile '[shop.main wagoe.platform.shell.compile-all]
                  :class-dir  class-dir})
  (b/uber {:class-dir class-dir
           :uber-file uber-file
           :basis     (basis)
           :main      'shop.main
           ;; `java -jar` reads this, so sqlite-jdbc loads its native library
           ;; without a restricted-method warning.
           :manifest  {"Enable-Native-Access" "ALL-UNNAMED"}
           ;; Several transitive dependencies ship signed jars and overlapping
           ;; META-INF entries; without this the uber step fails on duplicate
           ;; or invalid signature files.
           ;;
           ;; LICENSE/NOTICE: some jars ship META-INF/LICENSE as a file, others
           ;; (grpc-netty-shaded) META-INF/license/ as a directory. On a
           ;; case-insensitive filesystem (macOS, Windows) the two collide and
           ;; the build fails, so they are left out.
           :exclude   ["META-INF/.*\\.SF" "META-INF/.*\\.DSA" "META-INF/.*\\.RSA"
                       "^LICENSE(/.*)?$"
                       "^NOTICE(/.*)?$"
                       "(?i)^META-INF/LICENSE(/.*|\\.[^/]*)?$"
                       "(?i)^META-INF/NOTICE(/.*|\\.[^/]*)?$"]})
  (println "Built" uber-file))
