(ns wagoe.external.shell.module-wiring-test
  (:require [clojure.test :refer [deftest is]]
            [integrant.core :as ig]
            [wagoe.external.shell.module-wiring :as wiring]))

(deftest ^:unit a-cache-key-in-config-becomes-a-ref
  ;; config.edn cannot hold #ig/ref, so it names the component (BOU-1173).
  (is (= {:components {:wagoe.external/smtp {:host "smtp.example.com" :cache (ig/ref :wagoe/cache)}}}
         (wiring/ig-config {:host "smtp.example.com" :cache :wagoe/cache}
                           {:module-key :wagoe.external/smtp})))
  (is (= {:components {:wagoe.external/soap {:endpoint "https://example.com"}}}
         (wiring/ig-config {:endpoint "https://example.com"} {:module-key :wagoe.external/soap})))
  (is (= (ig/ref :wagoe/cache)
         (get-in (wiring/ig-config {:cache (ig/ref :wagoe/cache)} {:module-key :wagoe.external/imap})
                 [:components :wagoe.external/imap :cache]))
      "a ref built in code stays one ref"))
