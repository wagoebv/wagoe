(ns wagoe.admin.shell.entity-workflows
  "Calls on the workflows the admin was given: an implementation of
   `wagoe.platform.ports.admin/IEntityWorkflows`, or of the deprecated admin
   port (BOU-880)."
  (:require [wagoe.admin.ports :as admin-ports]
            [wagoe.platform.ports.admin :as contributed]))

(defn states
  "See `wagoe.platform.ports.admin/entity-workflows`."
  [workflows entity-type entity-ids]
  (if (satisfies? contributed/IEntityWorkflows workflows)
    (contributed/entity-workflows workflows entity-type entity-ids)
    #_{:clj-kondo/ignore [:deprecated-var]}
    (admin-ports/entity-workflows workflows entity-type entity-ids)))

(defn remove!
  "See `wagoe.platform.ports.admin/remove-entity-workflows!`."
  [workflows tx entity-type entity-id]
  (if (satisfies? contributed/IEntityWorkflows workflows)
    (contributed/remove-entity-workflows! workflows tx entity-type entity-id)
    #_{:clj-kondo/ignore [:deprecated-var]}
    (admin-ports/remove-entity-workflows! workflows tx entity-type entity-id)))
