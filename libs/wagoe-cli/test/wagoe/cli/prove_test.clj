(ns wagoe.cli.prove-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [wagoe.cli.prove :as prove]))

(deftest ^:unit the-apps-own-main-opts-do-not-win
  ;; clojure takes the last alias's :main-opts; a generated app's :test starts kaocha
  (let [[_ _ deps aliases & args] (prove/command ["--out" "x"])]
    (is (= "-M:test:wagoe/prove" aliases))
    (is (= ["-m" "wagoe.test.prove"] (get-in (edn/read-string deps) [:aliases :wagoe/prove :main-opts])))
    (is (= ["--out" "x"] args))))
