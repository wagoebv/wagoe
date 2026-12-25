(ns wagoe.platform.shell.compile-all-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wagoe.platform.shell.compile-all :as compile-all])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util.jar JarEntry JarOutputStream)))

(defn- temp-dir []
  (doto (.toFile (Files/createTempDirectory "compile-all" (make-array FileAttribute 0)))
    (.deleteOnExit)))

(defn- write! [dir path content]
  (let [f (io/file dir path)]
    (io/make-parents f)
    (spit f content)))

(deftest ^:unit namespaces-test
  (let [dir (temp-dir)
        jar (io/file dir "lib.jar")
        src (io/file dir "src")]
    (write! src "my_app/order/core.clj" "(ns my-app.order.core)")
    (write! src "my_app/both.cljc" "(ns my-app.both)")
    (write! src "templates/thing.clj" "(ns {{project}}.thing)")
    (write! src "data.clj" "{:a 1}")
    (write! src "empty.clj" "")
    (with-open [out (JarOutputStream. (io/output-stream jar))]
      (doseq [path ["wagoe/some_lib/ports.clj" "wagoe/some_lib/ports.edn" "other/lib.clj"]]
        (.putNextEntry out (JarEntry. ^String path))
        (.closeEntry out)))
    (testing "the app's directories and Wagoe's part of the jars; a missing entry is no error"
      (is (= '[my-app.both my-app.order.core wagoe.some-lib.ports]
             (compile-all/namespaces
              (str/join File/pathSeparator [src jar (io/file dir "gone") (io/file dir "gone.jar")])))))))

(deftest ^:unit load-all-test
  (testing "one that does not load is named, and the rest still loads"
    (let [out (java.io.StringWriter.)]
      (is (= '[wagoe.no-such-namespace]
             (binding [*out* out]
               (compile-all/load-all! '[wagoe.no-such-namespace clojure.set]))))
      (is (str/includes? (str out) "Not compiled, loads from source: wagoe.no-such-namespace")))))
