(ns wagoe.i18n.shell.module-wiring-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [integrant.core :as ig]
            [wagoe.i18n.ports :as ports]
            [wagoe.i18n.shell.module-wiring]))

(defn- warns [] (filter #(= :warn (:level %)) (log-test/the-log)))

(deftest ^:unit no-catalogue-path-loads-the-frameworks
  ;; BOU-1163: `wagoe add i18n` writes {:default-locale :en}, which loaded nothing
  (log-test/with-log
    (let [{:keys [catalogue]} (ig/init-key :wagoe/i18n {:default-locale :en})]
      (is (seq (ports/available-locales catalogue)))
      (is (empty? (warns))))))

(deftest ^:unit a-catalogue-path-that-loads-nothing-is-named
  (log-test/with-log
    (ig/init-key :wagoe/i18n {:catalogue-paths ["wagoe/i18n/translations" "no/such/catalogue"]})
    (is (= 1 (count (warns))))
    (is (re-find #"no/such/catalogue" (str (:message (first (warns)))))))
  (testing "a string for :catalogue-paths is one path"
    (log-test/with-log
      (ig/init-key :wagoe/i18n {:catalogue-paths "wagoe/i18n/translations"})
      (is (empty? (warns)))))
  (testing "the framework's catalogue alone, nothing to say"
    (log-test/with-log
      (ig/init-key :wagoe/i18n {:catalogue-path "wagoe/i18n/translations"})
      (is (empty? (warns))))))
