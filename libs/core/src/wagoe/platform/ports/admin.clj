(ns wagoe.platform.ports.admin
  "What a module implements for the admin, so neither library depends on the
   other (BOU-880). The module wires its implementation as a component; the
   admin takes it when both are on.")

(defprotocol IEntityWorkflows
  "The workflow instances of an admin entity. wagoe.workflow implements it,
   so the admin shows workflow state and deletes it with the entity."

  (entity-workflows [this entity-type entity-ids]
    "The latest workflow instance of each entity that has one, as
     {entity-id {:instance-id uuid :workflow-id kw :state kw}}.")

  (remove-entity-workflows! [this tx entity-type entity-id]
    "Delete every workflow instance of the entity, with its audit log, inside
     `tx`: the admin's transaction context, whose :datasource is the open
     connection and :transaction-of the datasource it was opened on. A store
     on another datasource cannot join it; it removes the instances on its
     own, after the fact. `tx` may be nil. Returns the number removed."))
