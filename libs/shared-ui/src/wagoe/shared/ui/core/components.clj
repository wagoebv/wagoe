(ns wagoe.shared.ui.core.components
  "Pure UI component functions for HTML generation using Hiccup.
   
   These are reusable, generic components that can be used across all domain modules.
   No domain-specific logic should be placed here - only pure presentation functions."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [hiccup2.core :as h]
            [hiccup.util :as hutil]))

(defn- merge-class
  "Merge CSS classes into attrs map without dropping existing classes."
  [attrs class-name]
  (let [existing (:class attrs)]
    (assoc attrs :class (if (seq existing)
                          (str existing " " class-name)
                          class-name))))

;; =============================================================================
;; Form Components
;; =============================================================================

(defn text-input
  "Generic text input component.
   
   Args:
     field-key: Keyword for input name/id
     value: Current input value
     opts: Optional map with :placeholder, :type, :required, :pattern, :class, etc.
     
   Returns:
     Hiccup input element"
  [field-key value & [opts]]
  (let [{:keys [type] :or {type "text"}} opts
        base-attrs {:type type
                    :id (name field-key)
                    :name (name field-key)
                    :value (or value "")}
        ;; Remove type from opts since we handle it separately
        filtered-opts (dissoc opts :type)
        attrs (-> (merge base-attrs filtered-opts)
                  (merge-class "form-control ui-input"))]
    [:input attrs]))

(defn email-input
  "Email input component.
   
   Args:
     field-key: Keyword for input name/id
     value: Current input value
     opts: Optional map with additional attributes
     
   Returns:
     Hiccup email input element"
  [field-key value & [opts]]
  (text-input field-key value (assoc opts :type "email")))

(defn password-input
  "Password input component.
   
   Args:
     field-key: Keyword for input name/id
     value: Current input value
     opts: Optional map with additional attributes
     
   Returns:
     Hiccup password input element"
  [field-key value & [opts]]
  (text-input field-key value (assoc opts :type "password")))

(defn textarea
  "Textarea component.
   
   Args:
     field-key: Keyword for textarea name/id
     value: Current textarea value
     opts: Optional map with :rows, :cols, :placeholder, etc.
     
   Returns:
     Hiccup textarea element"
  [field-key value & [opts]]
  (let [{:keys [rows cols placeholder class required]
         :or {rows 4 cols 50}} opts]
    [:textarea (-> (merge {:id (name field-key)
                           :name (name field-key)
                           :rows rows
                           :cols cols}
                          (when placeholder {:placeholder placeholder})
                          (when class {:class class})
                          (when required {:required true}))
                   (merge-class "form-control ui-input"))
     (or value "")]))

(defn select-field
  "Select dropdown component.
   
   Args:
     field-key: Keyword for select name/id
     options: Vector of [value label] pairs or map of value->label
     selected-value: Currently selected value
     opts: Optional map with :class, :required, :blank? (a leading empty
           option for a value that may be left unset, unless the options
           have one) and :id (the field name by default; nil for none)
     
   Returns:
     Hiccup select element"
  [field-key options selected-value & [opts]]
  (let [{:keys [class required blank?]} opts
        option-pairs (cond->> (if (map? options) (seq options) options)
                       (and blank? (not-any? #(= "" (str (first %))) options))
                       (cons ["" "—"]))
        ;; Normalize selected-value to string for comparison
        selected-str (if (keyword? selected-value) (name selected-value) (str selected-value))]
    [:select (-> (merge {:id (get opts :id (name field-key))
                         :name (name field-key)}
                        (when class {:class class})
                        (when required {:required true}))
                 (merge-class "form-control ui-input"))
     (for [[value label] option-pairs]
       (let [;; Convert value to string for HTML attribute
             value-str (if (keyword? value) (name value) (str value))]
         [:option {:value value-str
                   :selected (= value-str selected-str)}
          label]))]))

(defn checkbox
  "Checkbox component with hidden field for unchecked state.
   
   Args:
     field-key: Keyword for checkbox name/id
     checked?: Boolean indicating if checkbox is checked
     opts: Optional map with additional attributes like :value, :class.
           :required means 'must be ticked' (accept the terms), not 'must
           have a value': the hidden field always sends one.
           :send-unchecked? false leaves the hidden field out, so an
           unticked box sends nothing.
     
   Returns:
     Hiccup checkbox input elements (hidden + checkbox) as a list"
  [field-key checked? & [opts]]
  (let [field-name (name field-key)
        base-attrs {:type "checkbox"
                    :id field-name
                    :name field-name
                    :value "true"}
        ;; Only add :checked attribute if the checkbox is checked
        checked-attrs (when checked? {:checked true})]
    (list
     ;; Hidden field ensures "false" is sent when checkbox is unchecked
     (when (:send-unchecked? opts true)
       [:input {:type "hidden" :name field-name :value "false"}])
     ;; Checkbox - when checked, its value="true" overrides the hidden false
     [:input (-> (merge base-attrs checked-attrs (dissoc opts :send-unchecked?))
                 (merge-class "form-checkbox"))])))

(defn- control? [node]
  (and (vector? node)
       (keyword? (first node))
       (re-find #"^(input|select|textarea)(?:[.#]|$)" (name (first node)))))

(defn- named-control?
  "A visible control submitted as `field-name`, or as `field-name[]`."
  [field-name node]
  (when (control? node)
    (let [attrs (second node)]
      (and (map? attrs)
           (contains? #{field-name (str field-name "[]")} (some-> (:name attrs) name))
           (not= "hidden" (some-> (:type attrs) name))))))

(defn- control-id [node]
  (or (some-> (:id (second node)) name)
      (second (re-find #"#([^.#]+)" (name (first node))))))

(defn- control-base
  "The id of the control named `field-key` in `input-html`, else `field-key`."
  [field-key input-html]
  (let [control (->> (tree-seq #(or (vector? %) (seq? %)) seq input-html)
                     (filter #(named-control? (name field-key) %))
                     first)]
    (or (some-> control control-id) (name field-key))))

(defn field-error-id
  "Id of a field's error container: the id of the control named `field-key`
   in `input-html` plus `-error`, so it is as unique on the page as that
   control. Falls back to `field-key` when there is no such control or id."
  ([field-key]
   (str (name field-key) "-error"))
  ([field-key input-html]
   (str (control-base field-key input-html) "-error")))

(defn update-controls
  "`input-html` with `f` applied to the attribute map of each visible control
   named `field-key`. A control that carries no attribute map is left alone."
  [input-html field-key f]
  (let [field-name (name field-key)]
    (letfn [(walk [node]
              (cond
                (named-control? field-name node) (update node 1 f)
                (vector? node)                   (mapv walk node)
                (seq? node)                      (doall (map walk node))
                :else                            node))]
      (walk input-html))))

(defn- add-describedby [attrs id]
  (assoc attrs :aria-describedby (str/trim (str (:aria-describedby attrs) " " id))))

(defn describe-input
  "Mark the visible control(s) named `field-key` in `input-html` invalid and
   add `error-id` to their aria-describedby, so a screen reader reads the error
   with the field. A control that carries no attribute map is left alone."
  [input-html field-key error-id]
  (update-controls input-html field-key
                   (fn [attrs]
                     (-> attrs
                         (assoc :aria-invalid "true")
                         (add-describedby error-id)))))

(defn field-errors
  "A field's error messages, in the container `describe-input` points at."
  [error-id errors]
  (when (seq errors)
    [:div.field-errors {:id error-id}
     (for [error errors]
       [:span.error error])]))

(defn form-field
  "A field: `label`, `input-html` and its `errors`.

   `opts`: :help, a hint under the control that a screen reader reads with
   it, and :full?, the field spans the form's width."
  ([field-key label input-html errors]
   (form-field field-key label input-html errors nil))
  ([field-key label input-html errors {:keys [help full?]}]
   (let [base     (control-base field-key input-html)
         error-id (str base "-error")
         help-id  (str base "-help")]
     [:div {:class (if full? "form-field full-width" "form-field")}
      [:label {:for base} label]
      (cond-> input-html
        help         (update-controls field-key #(add-describedby % help-id))
        (seq errors) (describe-input field-key error-id))
      (when help [:small.help-text {:id help-id} help])
      (field-errors error-id errors)])))

;; =============================================================================
;; Button Components
;; =============================================================================

(defn button
  "Generic button component.
   
   Args:
     text: Button text
     opts: Optional map with :type, :class, :disabled
     
   Returns:
     Hiccup button element"
  [text & [opts]]
  (let [{:keys [type class disabled]} opts]
    [:button (merge {:type (or type "button")}
                    (when class {:class class})
                    (when disabled {:disabled disabled}))
     text]))

(defn submit-button
  "Submit button component.
   
   Args:
     text: Button text
     opts: Optional map with :class, :loading-text, :hx-indicator, etc.
     
   Returns:
     Hiccup submit button element"
  [text & [opts]]
  (let [{:keys [class loading-text hx-indicator]
         :or {class "button primary"}} opts]
    [:button (merge {:type "submit"
                     :class class}
                    (when loading-text {:data-loading-text loading-text})
                    (when hx-indicator {:hx-indicator hx-indicator}))
     text]))

(defn link-button
  "Link styled as button component.
   
   Args:
     text: Link text
     href: Link URL
     opts: Optional map with :class, :target, etc.
     
   Returns:
     Hiccup link element styled as button"
  [text href & [opts]]
  (let [{:keys [class target]} opts]
    [:a (merge {:href href
                :class (or class "button")}
               (when target {:target target}))
     text]))

;; =============================================================================
;; Table Components
;; =============================================================================

(defn data-table
  "Generic data table component.
   
   Args:
     headers: Vector of header strings
     rows: Vector of row vectors (each row is vector of cell values)
     opts: Optional map with :id, :class, HTMX attributes, etc.
     
   Returns:
     Hiccup table structure"
  [headers rows & [opts]]
  (let [{:keys [id class hx-get hx-target hx-trigger]} opts]
    (if (empty? rows)
      [:div.empty-state [:t :common/empty-no-data]]
      [:table (merge {:class (if (seq class)
                               (str class " ui-table")
                               "data-table ui-table")}
                     (when id {:id id})
                     (when hx-get {:hx-get hx-get})
                     (when hx-target {:hx-target hx-target})
                     (when hx-trigger {:hx-trigger hx-trigger}))
       [:thead
        [:tr
         (for [header headers]
           [:th header])]]
       [:tbody
        (for [row rows]
          [:tr
           (for [cell row]
             [:td cell])])]])))

(defn table-wrapper
  "Wrap a table in the canonical responsive table container.

   Accepted forms:
   - (table-wrapper table-html)
   - (table-wrapper table-html {:class ...})
   - (table-wrapper table-html child1 child2 ...)
   - (table-wrapper table-html {:class ...} child1 child2 ...)"
  [table-html & args]
  (let [first-arg (first args)
        [opts children] (if (map? first-arg)
                          [first-arg (rest args)]
                          [{} args])]
    (into [:div (merge {:class "table-wrapper ui-table-wrapper"} opts)
           table-html]
          children)))

(defn badge
  "Canonical badge component.

   opts:
   - :variant one of :success :info :warning :danger :neutral :outline
   - :class extra class names
   - :icon optional hiccup icon shown before text"
  [text & [opts]]
  (let [{:keys [variant class icon]} opts
        variant-class (case variant
                        :success "ui-badge-success"
                        :info "ui-badge-info"
                        :warning "ui-badge-warning"
                        :danger "ui-badge-danger"
                        :outline "ui-badge-outline"
                        "ui-badge-neutral")
        classes (str "badge ui-badge " variant-class
                     (when (seq class) (str " " class)))
        children (cond-> []
                   icon (conj icon)
                   true (conj text))]
    (into [:span {:class classes}] children)))

(defn tabs
  "Links to a record's pages as daisyUI tabs, `items` [{:label :href :active?}].
   Each tab is its own page, so they work without JavaScript."
  [items]
  [:nav {:class "tabs record-tabs" :role "tablist"}
   (for [{:keys [label href active?]} items]
     [:a (cond-> {:class (if active? "tab tab-active" "tab") :role "tab" :href href}
           active? (assoc :aria-current "page" :aria-selected "true"))
      label])])

(defn tone-badge
  "A badge in `tone` (:neutral :info :success :warning :danger), styled as the
   admin's enum cells are (`c-badge tone-*` in wagoe-admin.css), `class`
   added."
  ([text tone] (tone-badge text tone nil))
  ([text tone class]
   (badge text {:variant tone :class (str "c-badge tone-" (name tone) (when class (str " " class)))})))

;; =============================================================================
;; Message Components
;; =============================================================================

(defn success-message
  "Success message component.
   
   Args:
     message: Success message text
     opts: Optional map with additional attributes
     
   Returns:
     Hiccup success message structure"
  [message & [opts]]
  (let [{:keys [class]} opts]
    [:div {:class (or class "alert alert-success")}
     message]))

(defn error-message
  "Error message component.
   
   Args:
     message: Error message text
     opts: Optional map with additional attributes
     
   Returns:
     Hiccup error message structure"
  [message & [opts]]
  (let [{:keys [class]} opts]
    [:div {:class (or class "alert alert-error")}
     (if (string? message)
       (hutil/escape-html message)
       message)]))

(defn info-message
  "Info message component.
   
   Args:
     message: Info message text
     opts: Optional map with additional attributes
     
   Returns:
     Hiccup info message structure"
  [message & [opts]]
  (let [{:keys [class]} opts]
    [:div {:class (or class "alert alert-info")}
     message]))

(defn validation-errors
  "Validation errors display component.
   
   Args:
     errors: Map of field->errors or collection of error messages
     
   Returns:
     Hiccup validation errors structure"
  [errors]
  (when (seq errors)
    [:div.validation-errors {:role "alert"}
     [:h4 [:t :common/validation-errors-heading]]
     (cond
       (map? errors)
       [:ul
        (for [[field field-errors] errors]
          (let [field-label (when field (name field))
                ;; Ensure field-errors is always a collection
                errors-coll (cond
                              (coll? field-errors) field-errors
                              field-errors [field-errors]
                              :else [])]
            (for [error errors-coll]
              [:li (if field-label
                     (str field-label ": " error)
                     (str error))])))]

       (coll? errors)
       [:ul
        (for [error errors]
          [:li error])]

       :else
       [:p errors])]))

;; =============================================================================
;; Utility Functions
;; =============================================================================

(def english
  "This library's own markers in English, for a page rendered by `render-html`
   rather than through wagoe-i18n. The catalogues carry the same keys."
  {:common/nav-audit                 "Audit Trail"
   :common/nav-profile               "Profile & Security"
   :common/button-login              "Login"
   :common/button-logout             "Logout"
   :common/button-dismiss            "Dismiss"
   :common/button-close              "Close"
   :common/button-confirm            "Confirm"
   :common/button-cancel             "Cancel"
   :common/button-go-home            "Go Home"
   :common/theme-toggle              "Toggle theme"
   :common/theme-light               "Switch to light mode"
   :common/theme-dark                "Switch to dark mode"
   :common/empty-no-data             "No data available."
   :common/validation-errors-heading "Please correct the following errors:"
   :common/error-title               "Error"
   :common/error-details             "Details:"
   :common/home-welcome              "Welcome to Wagoe Application"
   :common/home-description          "This is a modular application built with Clojure."
   :common/home-manage-users         "Manage Users"})

(defn marker?
  "Whether `x` is a [:t key …] marker."
  [x]
  (and (vector? x) (= :t (first x)) (keyword? (second x))))

(defn plain-marker
  "Marker [:t k params] as text from `catalogue`, else the key's name."
  [catalogue [_ k params]]
  (reduce-kv (fn [s pk pv] (str/replace s (str "{" (name pk) "}") (str pv)))
             (get catalogue k (name k))
             (or params {})))

(defn- plain-markers
  "`hiccup` with each marker in English."
  [hiccup]
  (walk/postwalk #(if (marker? %) (plain-marker english %) %) hiccup))

(defn render-html
  "Convert Hiccup data structure to HTML string. A [:t …] marker left in it
   renders in English; wagoe-i18n's renderer translates them.
   
   Args:
     hiccup-data: Hiccup data structure
     
   Returns:
     HTML string"
  [hiccup-data]
  ;; Hiccup2 returns RawString, must call str to get plain String for Ring
  (let [full-page? (and (vector? hiccup-data) (= :html (first hiccup-data)))
        html-str   (str (h/html (plain-markers hiccup-data)))]
    (if full-page?
      (str "<!DOCTYPE html>" html-str)
      html-str)))

(defn htmx-attrs
  "Helper to generate HTMX attributes map.
   
   Args:
     opts: Map with HTMX options like :hx-get, :hx-post, :hx-target, etc.
     
   Returns:
     Map of HTMX attributes"
  [opts]
  (let [htmx-keys [:hx-get :hx-post :hx-put :hx-delete :hx-patch
                   :hx-target :hx-trigger :hx-swap :hx-indicator
                   :hx-confirm :hx-boost]]
    (select-keys opts htmx-keys)))
