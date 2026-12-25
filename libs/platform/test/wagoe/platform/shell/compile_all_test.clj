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

(defn- load-all [ns-syms]
  (let [out (java.io.StringWriter.)]
    [(binding [*out* out] (compile-all/load-all! ns-syms)) (str out)]))

(deftest ^:unit load-all-test
  (testing "each that does not load is named, and the ones after it still get their turn"
    (let [[failed out] (load-all '[wagoe.no-such-namespace clojure.set wagoe.no-such-either])]
      (is (= '[wagoe.no-such-namespace wagoe.no-such-either] failed))
      (is (str/includes? out "Not compiled, loads from source: wagoe.no-such-either"))))
  (testing "a missing class does not end the build"
    (with-redefs [require (fn [_] (throw (NoClassDefFoundError. "org/driver/Missing")))]
      (is (= '[clojure.set] (first (load-all '[clojure.set])))))))

(deftest ^:unit a-namespace-another-one-requires-test
  (testing "the one that breaks is named too, with its reason"
    (let [dir    (temp-dir)
          thread (Thread/currentThread)
          before (.getContextClassLoader thread)]
      (write! dir "compile_all_fixture/first.clj"
              "(ns compile-all-fixture.first (:require [compile-all-fixture.second]))")
      (write! dir "compile_all_fixture/second.clj"
              "(ns compile-all-fixture.second) (throw (ex-info \"API_KEY is not set\" {}))")
      (try
        (let [loader (clojure.lang.DynamicClassLoader. before)]
          (.addURL loader (.toURL (.toURI ^File dir)))
          (.setContextClassLoader thread loader)
          (let [names        '[compile-all-fixture.first compile-all-fixture.second]
                [failed out] (with-bindings {clojure.lang.Compiler/LOADER loader} (load-all names))]
            (is (= names failed))
            (is (str/includes? out "API_KEY is not set"))
            (is (str/includes? out "second.clj"))))
        (finally (.setContextClassLoader thread before))))))
