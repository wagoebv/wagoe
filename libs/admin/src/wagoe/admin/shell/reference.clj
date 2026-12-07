(ns wagoe.admin.shell.reference
  "`bb admin:reference` writes the generated config reference page (BOU-903)."
  (:require [wagoe.admin.core.reference :as reference]))

(def path "docs/modules/libraries/pages/admin-config-reference.adoc")

(defn -main [& _]
  (spit path (reference/page))
  (println "Wrote" path))
