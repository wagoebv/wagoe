(ns wagoe.test.prove-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [wagoe.test.prove :as prove]))

(defn- a-dir []
  (doto (io/file (System/getProperty "java.io.tmpdir") (str "prove-" (random-uuid))) .mkdirs))

(deftest ^:unit the-command-line
  (is (= {:database "x" :out "y"} (prove/parse-args ["--database" "x" "--out" "y"])))
  (is (thrown? clojure.lang.ExceptionInfo (prove/parse-args ["--databse" "x"])))
  (is (thrown? clojure.lang.ExceptionInfo (prove/parse-args ["--database"]))))

(deftest ^:unit only-this-machines-database
  (is (= {:host "localhost" :port 5432 :user "me" :password "pw"} (prove/database "postgresql://me:pw@localhost")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not this machine" (prove/database "postgresql://me:pw@db.example.com:5432")))
  (is (= "db.example.com" (:host (prove/database "postgresql://me:pw@db.example.com:5432?allow-remote")))))

(deftest ^:unit the-app-is-found
  (let [dir (a-dir)
        f   (io/file dir "src" "my_shop" "system_config.clj")]
    (io/make-parents f)
    (spit f "")
    (is (= 'my-shop.system-config/ig-config (prove/find-app dir)))))

(deftest ^:unit what-went-wrong-is-said
  (is (= [2 true]
         (let [code (atom nil)
               out  (with-out-str (reset! code (prove/run (a-dir) [])))]
           [@code (str/includes? out "prove.edn")]))))
