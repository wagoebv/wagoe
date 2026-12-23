(ns wagoe.admin.core.ui.inline-editing
  "Inline (double-click) table-cell editing components.

   Pure Hiccup generators for the editable-cell display mode, the inline
   edit form, and the inline edit form with a validation error."
  (:require [wagoe.admin.core.ui.base :as base]
            [wagoe.admin.core.schema-introspection :as introspection]
            [wagoe.admin.core.ui.list :as list]
            [wagoe.shared.ui.core.components :as ui]
            [wagoe.shared.ui.core.icons :as icons]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn ^{:deprecated "1.1.0-rc-1"} render-inline-edit-cell
  "Deprecated: use `list/field-cell`, which has the record and its overview.
   This knows only the field, so a relation shows its id and a title no link.

   Args:
     entity-name: Keyword entity name
     record-id: Record ID
     field: Keyword field name
     value: Current field value
     field-config: Field configuration map
     display: Optional display options (zone/date patterns)

   Returns:
     Hiccup td element"
  [entity-name record-id field value field-config & [display]]
  (list/field-cell entity-name {:id record-id field value}
                   {:fields {field (or field-config {})}}
                   field {:can-edit true} display))

(defn- inline-widget
  "The field's widget; an enum with `:options` and none set edits as a select,
   so the editor shows the labels the cell shows."
  [field-config]
  (let [options? (seq (:options field-config))
        widget   (or (:widget field-config)
                     (if (= :enum (:type field-config)) :select :text-input))]
    ;; A select with nothing to choose would submit no value and clear the field
    (if (and (= widget :select) (not options?)) :text-input widget)))

(defn- inline-select
  "The select an inline edit shows, focused like the other inline inputs. No
   id: two editors open in one column would share it."
  [field field-config value class required?]
  (assoc-in (ui/select-field field (:options field-config) value
                             {:class class :required required? :blank? (not required?) :id nil})
            [1 :autofocus] true))

(defn- temporal-inline-input
  "The date or datetime input for an inline edit, or nil for any other widget.

   These rendered as a text box holding the raw database value — for a
   PostgreSQL timestamp `2026-09-01 12:00:50.0`, the server's wall time — which
   was then parsed back in the browser's zone and moved the value (BOU-523).
   They render as in the full form: the widget's own shape, in the zone the
   hidden `__zone` field names, with the offset for a repeated local time.

   `rejected?` — the value is what the user just submitted and was refused:
   shown as typed, as plain text, since the widgets cannot hold an arbitrary
   string. Only that case. A stored value is always formatted, even when it is
   a string: SQLite returns instants as `…Z` strings, which a datetime-local
   drops and shows empty."
  [field widget-type value required? display rejected?]
  (let [{:keys [input-zone server-zone]} (base/form-zones display)]
    (cond
      (not (#{:datetime-input :date-input} widget-type))
      nil

      rejected?
      [:span.inline-temporal
       [:input.inline-input.error
        {:type "text" :name (name field) :value (str value)
         :required required? :autofocus true :aria-invalid "true"}]
       ;; The offset the user submitted, passed on. Without it, re-submitting a
       ;; refused second occurrence of a repeated local time (the October hour
       ;; that happens twice) picked the first, an hour early.
       (when-let [offset (get-in display [:offsets field])]
         [:input {:type "hidden" :name (str "__offset." (name field)) :value offset}])]

      (= widget-type :datetime-input)
      (let [formatted (base/format-for-datetime-input value input-zone server-zone)
            offset    (base/datetime-input-offset value input-zone server-zone)]
        [:span.inline-temporal
         [:input.inline-input
          (cond-> {:type "datetime-local" :name (name field) :value (str formatted)
                   :required required? :autofocus true}
            (base/datetime-input-step formatted) (assoc :step (base/datetime-input-step formatted)))]
         [:small.field-zone (str input-zone)]
         (when offset
           [:input {:type "hidden" :name (str "__offset." (name field)) :value offset}])])

      :else
      [:input.inline-input
       {:type "date" :name (name field) :value (str (base/format-for-date-input value))
        :required required? :autofocus true}])))

(defn- zone-field
  "The hidden field naming the zone a datetime above was rendered in."
  [display]
  [:input {:type "hidden" :name "__zone" :value (str (:input-zone (base/form-zones display)))}])

(defn render-inline-edit-form
  "Render inline edit form for a single field.

   Args:
     entity-name: Keyword entity name
     record-id: Record ID
     field: Keyword field name
     value: Current field value
     field-config: Field configuration map

   Returns:
     Hiccup form structure"
  [entity-name record-id field value field-config & [display]]
  (let [widget-type (inline-widget field-config)
        step (base/number-input-step (:type field-config))
        required? (:required field-config false)]
    [:form.inline-edit-form
     {:hx-patch (str "/web/admin/" (name entity-name) "/" record-id "/" (name field))
      :hx-target "closest td"
      :hx-swap "outerHTML"}
     (zone-field display)

     ; Render appropriate input widget
     (cond
       (#{:datetime-input :date-input} widget-type)
       (temporal-inline-input field widget-type value required? display false)

       ;; The hidden "false" is what an unticked box sends; without it the
       ;; field arrived as nil, and a required boolean could not be unticked.
       (= widget-type :checkbox)
       (list (when-not (introspection/keeps-null? field-config value)
               [:input {:type "hidden" :name (name field) :value "false"}])
             [:input {:type "checkbox"
                      :name (name field)
                      :value "true"
                      :checked (boolean value)
                      :autofocus true}])

       (#{:textarea :markdown} widget-type)
       [:textarea.inline-input
        {:name (name field)
         :required required?
         :autofocus true
         :rows 2}
        (if (coll? value) (json/generate-string value) (str value))]

       (= widget-type :select)
       (inline-select field field-config value "inline-input" required?)

       (= widget-type :number-input)
       [:input.inline-input
        {:type "number"
         :step step
         :name (name field)
         :value (str value)
         :required required?
         :autofocus true}]

       ; Default: text input
       :else
       [:input.inline-input
        {:type "text"
         :name (name field)
         :value (str value)
         :required required?
         :autofocus true}])

     ; Action buttons
     [:span.inline-actions
      [:button.inline-save {:type "submit" :title [:t :admin/inline-save]}
       (icons/icon :check {:size 14})]
      [:button.inline-cancel
       {:type "button"
        :title [:t :admin/inline-cancel]
        :hx-get (str "/web/admin/" (name entity-name) "/" record-id "/" (name field) "/cancel")
        :hx-target "closest td"
        :hx-swap "outerHTML"}
       (icons/icon :x {:size 14})]]]))

(defn- inline-error-id
  "Unique per cell: a table renders the same field once per row."
  [entity-name record-id field]
  (-> (str "inline-" (name entity-name) "-" record-id "-" (name field) "-error")
      (str/replace #"[^A-Za-z0-9_-]" "-")))

(defn- inline-edit-form-with-error
  [entity-name record-id field value field-config errors display]
  (let [widget-type (inline-widget field-config)
        step (base/number-input-step (:type field-config))
        required? (:required field-config false)]
    [:div.inline-edit-error
     [:form.inline-edit-form
      {:hx-patch (str "/web/admin/" (name entity-name) "/" record-id "/" (name field))
       :hx-target "closest td"
       :hx-swap "outerHTML"}
      (zone-field display)

      ; Render input with error class
      (cond
        (#{:datetime-input :date-input} widget-type)
        (temporal-inline-input field widget-type value required? display true)

        (= widget-type :checkbox)
        (list (when-not (introspection/keeps-null? field-config value)
                [:input {:type "hidden" :name (name field) :value "false"}])
              [:input {:type "checkbox"
                       :name (name field)
                       :value "true"
                       :checked (boolean value)
                       :class "error"
                       :autofocus true}])

        (#{:textarea :markdown} widget-type)
        [:textarea.inline-input.error
         {:name (name field)
          :required required?
          :autofocus true
          :rows 2}
         (if (coll? value) (json/generate-string value) (str value))]

        (= widget-type :select)
        (inline-select field field-config value "inline-input error" required?)

        (= widget-type :number-input)
        [:input.inline-input.error
         {:type "number"
          :step step
          :name (name field)
          :value (str value)
          :required required?
          :autofocus true}]

        ; Default: text input
        :else
        [:input.inline-input.error
         {:type "text"
          :name (name field)
          :value (str value)
          :required required?
          :autofocus true}])

      ; Action buttons
      [:span.inline-actions
       [:button.inline-save {:type "submit" :title [:t :admin/inline-save]}
        (icons/icon :check {:size 14})]
       [:button.inline-cancel
        {:type "button"
         :title [:t :admin/inline-cancel]
         :hx-get (str "/web/admin/" (name entity-name) "/" record-id "/" (name field) "/cancel")
         :hx-target "closest td"
         :hx-swap "outerHTML"}
        (icons/icon :x {:size 14})]]]

     ; Error message
     [:div.inline-error-message {:id (inline-error-id entity-name record-id field)}
      (str/join ", " errors)]]))

(defn render-inline-edit-form-with-error
  "Render inline edit form with validation error.

   Args:
     entity-name: Keyword entity name
     record-id: Record ID
     field: Keyword field name
     value: Current (invalid) field value
     field-config: Field configuration map
     errors: Collection of error messages

   Returns:
     Hiccup form structure with error display"
  [entity-name record-id field value field-config errors & [display]]
  (ui/describe-input
   (inline-edit-form-with-error entity-name record-id field value field-config errors display)
   field
   (inline-error-id entity-name record-id field)))
