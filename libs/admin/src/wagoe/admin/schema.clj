(ns wagoe.admin.schema
  "Malli schemas for admin module configuration and entities.

   This namespace defines all schemas used by the admin module for:
   - Admin module configuration and settings
   - Entity configuration and metadata
   - Field-level configuration
   - Validation and transformation

   All schemas follow Malli specifications and include documentation
   for auto-generated validation and error messages."
  (:require
   [malli.core :as m]
   [wagoe.admin.core.display :as display]))

(def ^:private colour-functions
  #{"rgb" "rgba" "hsl" "hsla" "hwb" "lab" "lch" "oklab" "oklch" "color" "color-mix" "light-dark"})

(defn css-colour?
  "Whether `s` is only a CSS colour: hex, a name, or the colour functions,
   nothing that loads or escapes the declaration it is written into."
  [s]
  (boolean (and (string? s)
                (re-matches #"[#a-zA-Z0-9(),.%\s-]+" s)
                (every? colour-functions (map second (re-seq #"([a-zA-Z-]+)\s*\(" s))))))

;; =============================================================================
;; Admin Configuration Schemas
;; =============================================================================

(def EntityDiscoveryMode
  "Schema for entity discovery mode configuration.

   Controls which database tables are exposed in the admin interface:
   - :allowlist - Only entities explicitly listed are accessible (most secure)
   - :denylist - All entities except those listed are accessible
   - :all - All database tables are accessible (least secure, development only)"
  [:enum {:title "Entity Discovery Mode"
          :description "Controls which entities are exposed in admin interface"}
   :allowlist
   :denylist
   :all])

(def EntityDiscoveryConfig
  "Schema for entity discovery configuration.

   Defines how the admin interface discovers and exposes database entities."
  [:map {:title "Entity Discovery Configuration"}
   [:mode EntityDiscoveryMode]
   [:allowlist {:optional true
                :description "Set of entity names to expose (used when mode is :allowlist)"}
    [:set :keyword]]
   [:denylist {:optional true
               :description "Set of entity names to hide (used when mode is :denylist)"}
    [:set :keyword]]])

(def PaginationConfig
  "Schema for pagination configuration."
  [:map {:title "Pagination Configuration"}
   [:default-page-size {:description "Default number of records per page"}
    [:int {:min 1 :max 1000}]]
   [:max-page-size {:description "Maximum allowed records per page"}
    [:int {:min 1 :max 1000}]]
   [:recent-counts? {:optional true
                     :description "Whether list pages may show a total and tab counts of 10,000 or more that are up to 5 seconds old (default true)"}
    :boolean]])

(def FieldWidget
  "Schema for field widget types.

   Determines which UI component is used to render a field in forms."
  [:enum {:title "Field Widget Type"
          :description "UI widget type for field rendering"}
   :text-input       ; Regular text input
   :email-input      ; Email-specific input with validation
   :password-input   ; Password input (hidden characters)
   :number-input     ; Numeric input
   :checkbox         ; Boolean checkbox
   :select           ; Dropdown select
   :multiselect      ; Multiple selection dropdown
   :textarea         ; Multi-line text input
   :markdown         ; Markdown text: a textarea an :editor-script may make an editor
   :date-input       ; Date picker
   :datetime-input   ; Date and time picker
   :file-input       ; File upload
   :color-input      ; Color picker
   :url-input        ; URL input with validation
   :hidden])         ; Hidden field (not displayed in forms)

(def FieldType
  "Schema for field data types.

   Maps database column types to logical field types."
  [:enum {:title "Field Type"
          :description "Logical data type of field"}
   :uuid            ; UUID type
   :string          ; Variable-length string
   :int             ; Integer number
   :decimal         ; Decimal number
   :boolean         ; Boolean true/false
   :instant         ; Timestamp (java.time.Instant)
   :date            ; Date only (java.time.LocalDate)
   :enum            ; Enumeration (fixed set of values)
   :json            ; JSON data
   :text            ; Long-form text
   :binary])        ; Binary data

(def FieldConfig
  "Schema for individual field configuration.

   Defines how a single entity field is displayed and validated in the admin interface."
  [:map {:title "Field Configuration"}
   [:name {:description "Field name (matches database column)"}
    :keyword]
   [:label {:optional true
            :description "Display label for UI (defaults to humanized field name)"}
    :string]
   [:type {:description "Logical data type"}
    FieldType]
   [:widget {:description "UI widget for rendering"}
    FieldWidget]
   [:required {:optional true
               :description "Whether field is required for creation/update"}
    :boolean]
   [:readonly {:optional true
               :description "Whether field can be edited"}
    :boolean]
   [:hidden {:optional true
             :description "Whether field is hidden in all views"}
    :boolean]
   [:searchable {:optional true
                 :description "Whether field can be used in search"}
    :boolean]
   [:sortable {:optional true
               :description "Whether field can be used for sorting"}
    :boolean]
   [:width {:optional true
            :description "Relative column-width weight for list view (overrides type-based default; higher = wider)"}
    [:int {:min 1}]]
   [:filterable {:optional true
                 :description "Whether field can be used in filters"}
    :boolean]
   [:default-value {:optional true
                    :description "Default value for new records"}
    :any]
   [:options {:optional true
              :description "Options for select/multiselect widgets"}
    [:vector [:tuple :keyword :string]]] ; [[:admin "Administrator"] [:user "Regular User"]]
   [:min {:optional true
          :description "Minimum value (for numbers) or length (for strings)"}
    :int]
   [:max {:optional true
          :description "Maximum value (for numbers) or length (for strings)"}
    :int]
   [:pattern {:optional true
              :description "Regex pattern for validation"}
    :string]
   [:help-text {:optional true
                :description "Help text displayed in forms"}
    :string]
   [:placeholder {:optional true
                  :description "Placeholder text for inputs"}
    :string]])

(def FieldGroupingConfig
  "Schema for field grouping configuration.

   Controls how ungrouped fields are labeled in grouped forms."
  [:map {:title "Field Grouping Configuration"
         :closed true}
   [:other-label {:optional true
                  :description "Label for the 'other' group containing ungrouped fields (default: 'Other')"}
    :string]])

(def UIConfig
  "Schema for UI-specific configuration.

   Controls visual and layout options for forms and views."
  [:map {:title "UI Configuration"
         :closed true}
   [:field-grouping {:optional true
                     :description "Field grouping display configuration"}
    FieldGroupingConfig]
   [:currency {:optional true
               :description "ISO currency for :money fields without their own :currency (default EUR; ADR-040)"}
    :string]])

(def FieldGroup
  "Schema for a single field group.

   Defines a logical grouping of fields for forms and detail views."
  [:map {:title "Field Group"}
   [:id {:description "Unique identifier for the group"}
    :keyword]
   [:label {:description "Display label for the group header"}
    :string]
   [:fields {:description "Ordered vector of field names in this group"}
    [:vector :keyword]]])

(def EntityConfig
  "Schema for entity configuration.

   Defines how an entire entity (database table) is displayed and managed
   in the admin interface. Merges auto-detected schema with manual overrides."
  [:map {:title "Entity Configuration"}
   [:label {:description "Display label for entity (e.g., 'Users', 'Products')"}
    :string]
   [:label-singular {:optional true
                     :description "One record (e.g., 'User'); defaults to :label made singular"}
    :string]
   [:table-name {:description "Database table name"}
    :keyword]
   [:primary-key {:optional true
                  :description "Primary key field name (defaults to :id)"}
    :keyword]
   [:list-fields {:optional true
                  :description "Fields to show in list view (defaults to all except hidden)"}
    [:vector :keyword]]
   [:detail-fields {:optional true
                    :description "Fields to show in detail view (defaults to all except hidden)"}
    [:vector :keyword]]
   [:search-fields {:optional true
                    :description "Fields that can be searched"}
    [:vector :keyword]]
   [:editable-fields {:optional true
                      :description "Fields that can be edited (defaults to non-readonly fields)"}
    [:vector :keyword]]
   [:hide-fields {:optional true
                  :description "Fields to completely hide (e.g., password-hash, deleted-at)"}
    [:set :keyword]]
   [:readonly-fields {:optional true
                      :description "Fields that cannot be edited (e.g., id, created-at)"}
    [:set :keyword]]
   [:write-only-fields {:optional true
                        :description "Secrets the form sets but nothing shows; blank on edit keeps the stored value"}
    [:set :keyword]]
   [:refresh-on {:optional true
                 :description "A document event, such as monitoring:refresh, that reloads the open list"}
    [:re {:gen/elements ["monitoring:refresh"]} "^[^\\s,\\[\\]]+\\z"]]
   [:fields {:optional true
             :description "Field-specific configuration overrides"}
    [:map-of :keyword FieldConfig]]
   [:field-order {:optional true
                  :description "Preferred ordering of fields in forms and detail views"}
    [:vector :keyword]]
   [:field-groups {:optional true
                   :description "Logical groupings of fields for forms and detail views"}
    [:vector FieldGroup]]
   [:default-sort {:optional true
                   :description "Default sort field"}
    :keyword]
   [:default-sort-dir {:optional true
                       :description "Default sort direction"}
    [:enum :asc :desc]]
   [:icon {:optional true
           :description "Icon identifier for UI"}
    :string]
   [:description {:optional true
                  :description "Entity description for documentation"}
    :string]
   [:soft-delete {:optional true
                  :description "Whether entity supports soft delete (has deleted-at column)"}
    :boolean]
   [:permissions {:optional true
                  :description "{:create false} hides and refuses create, for entities another module must create; :create-hint names where they are created instead; {:edit false} and {:delete false} likewise, so all three make a read-only entity; {:delete :platform-admin} lets only a platform admin delete"}
    [:map
     [:create {:optional true} :boolean]
     [:create-hint {:optional true} :string]
     [:edit {:optional true} :boolean]
     [:delete {:optional true} [:or [:= false] [:enum :platform-admin]]]]]
   [:platform-fields {:optional true
                      :description "Fields only a platform admin writes: read-only to anyone else (BOU-1011)"}
    [:set :keyword]]
   [:ui {:optional true
         :description "UI-specific configuration overrides for this entity"}
    UIConfig]])

(def AdminConfig
  "Schema for complete admin module configuration.

   Top-level configuration that controls all aspects of the admin interface."
  [:map {:title "Admin Configuration"}
   [:enabled? {:description "Whether admin interface is enabled"}
    :boolean]
   [:base-path {:description "Base URL path for admin interface (e.g., '/web/admin')"}
    :string]
   [:require-role {:optional true :description "Deprecated: read by nothing, removed in 2.0"}
    [:enum :admin :user :viewer]]
   [:entity-discovery {:description "Entity discovery and filtering configuration"}
    EntityDiscoveryConfig]
   [:entities {:optional true
               :description "Entity-specific configuration overrides"}
    [:map-of :keyword EntityConfig]]
   [:writers {:optional true
              :description "An app's IEntityWriter components by the name an entity's :writer gives, e.g. {:accounts :wagoe/accounts-writer}"}
    [:map-of :keyword :any]]
   [:pagination {:description "Pagination settings"}
    PaginationConfig]
   [:ui {:optional true
         :description "Global UI configuration (can be overridden per-entity)"}
    UIConfig]
   [:theme {:optional true
            :description "The app's brand on every page in the shell; its name and logo on the sign-in pages too, unless :wagoe/settings :brand is set"}
    [:map {:closed true}
     [:name {:optional true :description "Shown instead of Wagoe's"} [:string {:min 1}]]
     ;; A CSS colour only: it is written into a stylesheet
     [:primary-color {:optional true :description "The primary token, e.g. \"#7A3E9D\" or \"light-dark(#7A3E9D, #C9A2E0)\""}
      [:fn {:error/message "a CSS colour, such as #7A3E9D or light-dark(#7A3E9D, #C9A2E0)"} css-colour?]]
     [:logo-url {:optional true :description "The app's logo"} :string]]]
   [:css {:optional true
          :description "Paths of the app's stylesheets, loaded on every page in the shell after the shell's"}
    [:sequential :string]]
   [:js {:optional true
         :description "Paths of the app's scripts, loaded on every page in the shell after the shell's"}
    [:sequential :string]]
   [:features {:optional true
               :description "Feature flags for admin functionality"}
    [:map {:closed true}
     [:bulk-actions {:optional true} :boolean]
     [:export-csv {:optional true} :boolean]
     [:import-csv {:optional true} :boolean]
     [:audit-log {:optional true} :boolean]
     [:custom-actions {:optional true} :boolean]]]])

;; =============================================================================
;; Entity Config Keys (BOU-563)
;; =============================================================================

;; What an application may write under :entities. Closed at every level, so a
;; misplaced key fails at startup rather than being ignored; the values are
;; left loose, because the admin reads each with its own default.

(defn- closed-map
  "A closed map of optional keys. An entry is [key description] (any value) or
   [key description schema]; the description is what the generated reference
   says about the key (BOU-903)."
  [& entries]
  (into [:map {:closed true}]
        (map (fn [[k description schema]]
               [k {:optional true :description description} (or schema :any)]))
        entries))

(def DisplayRole (into [:enum] (sort display/roles)))

(def SubField
  "One key of a JSON field's object or record (BOU-1169)."
  [:map {:closed true}
   [:name {:description "The JSON key"} :keyword]
   [:label {:optional true :description "Label of its input; a string or a [:t key] marker"} :any]
   [:type {:optional true :description "Value type (default :string)"} [:enum :string :int :decimal :boolean]]])

(def FieldOverride
  (closed-map
   [:name "The column this field reads; defaults to the key"]
   [:label "Label in forms, lists and filters; a string or a [:t key] marker"]
   [:type "Logical type, when the Malli schema and the column's type guess wrong (:string :text :int :decimal :boolean :instant :date :time :uuid :json :binary :enum)"]
   [:widget "Form input, when the type's default is wrong (:text-input :textarea :select :checkbox :file-input ...)"]
   [:required "true: the form refuses an empty value; defaults to the column's NOT NULL"]
   [:readonly "true: shown, never edited"]
   [:hidden "true: never shown"]
   [:searchable "Whether the search box searches this field"]
   [:sortable "Whether the list sorts on this field"]
   [:filterable "false: left out of the filter, for a field the search box covers"]
   [:primary-key "true: this field is the record's key"]
   [:default-value "Starts the create form when set here; a database default makes the field not required, and an empty value is left to the database"]
   [:options "[[value label] ...] for an :enum field (default: the Malli schema's values, humanised)"]
   [:min "Smallest number, or shortest string"]
   [:max "Largest number, or longest string"]
   [:pattern "Regex the value must match"]
   [:help-text "One line under the input in the form"]
   [:placeholder "Text in the empty input"]
   [:width "Column weight in the list, wider when higher; defaults by display role, then type"]
   [:rows "Height of a textarea in lines (default 4; 8 for :markdown)"]
   [:editor-script "URL of the app's script that turns a :markdown textarea into an editor" :string]
   [:display "Display role in the list, when the name rule misfires (ADR-040)" DisplayRole]
   [:tones "Enum value -> tone of its badge" [:map-of :keyword (into [:enum] (sort display/tones))]]
   [:currency "ISO currency of a :money field (default: the :ui :currency)" :string]
   [:urgency "Date colouring: past is danger, within :warn-days a warning; :until {field [values]} stops it"
    [:or :boolean
     [:map {:closed true}
      [:warn-days {:optional true :description "Days ahead that count as soon (default 7)"} [:int {:min 0}]]
      [:until {:optional true :description "Field -> values that end the urgency, such as {:status [:paid]}"}
       [:map-of :keyword [:sequential :any]]]]]]
   [:total "true: the list shows this field's total for the page" :boolean]
   [:options-source "A combobox over a list the admin knows, rather than a text input" [:enum :timezones]]
   [:object "A :json field holding one object: one input per key" [:sequential {:min 1} SubField]]
   [:records "A :json field holding a list of objects: one row per object, with add and remove" [:sequential {:min 1} SubField]]))

(def SummaryEntry
  (closed-map
   [:label "Tile heading"]
   [:agg "Aggregate over the rows" [:enum :count :sum :avg :min :max]]
   [:field "Field the aggregate reads; none for :count" :keyword]
   [:where "Field -> value the rows must have" [:map-of :keyword :any]]))

(def HasManyEntry
  (closed-map
   [:entity "Child entity; it must be in the allowlist"]
   [:table "Child table, as the database names it"]
   [:foreign-key "Column in the child that holds this record's key"]
   [:label "Section heading"]
   [:fields "Child columns shown"]
   [:editable "false: a read-only table"]
   [:min "Create with, and never delete below, this many children" [:int {:min 0}]]
   [:on-delete ":cascade deletes the children with the record; :restrict (default) refuses" [:enum :cascade :restrict]]))

(def EntityOverrides
  (closed-map
   [:label "Plural name in the sidebar and headings; a string or a [:t key] marker (default: the table, humanised)"]
   [:label-singular "One record, in buttons and toasts; a string or a [:t key] marker (default: :label made singular by English rules)"]
   [:description "One line under the heading of the list; a string or a [:t key] marker"]
   [:icon "Sidebar icon name"]
   [:sidebar-hidden "true: left out of the sidebar, still reachable by URL (default: true for a join table)"]
   [:nav-badge "A count after the sidebar item, of the rows the user may read that :where names, on every page in the shell; none at zero"
    (closed-map [:where "Field -> value the counted rows have; a field the list filters on" [:map-of :keyword [:or :string :keyword :int :boolean]]]
                [:id "Element id, for a script that updates the count live; the badge then stays, hidden, at zero" :string]
                [:label "Read after the count by a screen reader, such as \"open\"; a string or a [:t key] marker"])]
   [:table-name "Table, when it differs from the entity key"]
   [:primary-key "Key column (default: the table's primary key, else :id)"]
   [:list-fields "Columns of the list, in order (default: every shown field)"]
   [:detail-fields "Fields of the drawer, in order (default: every shown field, ordered as :field-groups)"]
   [:search-fields "Fields the search box searches"]
   [:editable-fields "Fields the form edits (default: every field not read-only)"]
   [:hide-fields "Fields never shown and never written, such as a password hash; a hidden NOT NULL column needs a default"]
   [:readonly-fields "Fields shown but never edited"]
   [:write-only-fields "Secrets, such as a signing key, the form sets but no list, record, export or API shows; left blank on edit, the stored value stays"]
   [:field-order "Order of the fields :field-groups leaves out, in the form, the drawer and the record summary; fields not named come after these"]
   [:default-sort "Field the list sorts on (default: the primary key)"]
   [:default-sort-dir ":asc (default) or :desc"]
   [:refresh-on "A document event, such as monitoring:refresh, on which an open list reloads, keeping its search, sort, filters and page"
    ;; One event name: a space, comma or [ would add htmx trigger modifiers
    [:re {:gen/elements ["monitoring:refresh"]} "^[^\\s,\\[\\]]+\\z"]]
   [:soft-delete "true: delete sets deleted_at; the record stays"]
   [:create-redirect-url "Where New goes, for an entity another page creates"]
   [:list-url "A module's own list page: the admin's list redirects there with its query" :string]
   [:owner "A symbol naming a var in the module that owns the entity, holding its config; the keys here go over it, but its :hide-fields and other sets stay"
    :qualified-symbol]
   [:writer "Saves and deletes through this IEntityWriter, and creates when it is also an IEntityCreator, not SQL" :keyword]
   [:detail-tabs "Links beside the edit page, as tabs; {id} in :href is the record's key. A symbol names a var that holds them, in the module that owns the pages"
    [:or :symbol [:sequential [:map {:closed true}
                               [:key {:optional true :description "Tab id"} :keyword]
                               [:label {:description "Tab label; a string or a [:t key] marker"} :any]
                               [:href {:description "Link; {id} is replaced by the record's key"} :string]]]]]
   [:module "Sidebar group the entity sits in" [:or :keyword :string]]
   [:join-table "true: a join table whatever its keys and columns; false: never one" :boolean]
   [:fields "Per field: what the columns don't say" [:map-of :keyword FieldOverride]]
   [:field-groups "Sections of the edit page, in order; fields in none go under Other. The drawer follows it, unless :detail-fields is set"
    [:sequential (closed-map [:id "Group id"]
                             [:label "Section heading; a string or a [:t key] marker"]
                             [:fields "Fields in the section, in order"])]]
   [:has-many "Child records shown on the edit page" [:sequential HasManyEntry]]
   [:parent-context "On a child entity: the parent's fields shown above its record"
    (closed-map [:label "Heading"] [:fields "Parent fields shown"])]
   [:permissions "Limits on top of the user's permissions"
    (closed-map [:create "false: no New button and create refused, for an entity another module creates"]
                [:create-hint "Text where New would be, naming where these are created"]
                [:edit "false: no edit form and edits refused, for records another module writes"]
                [:delete "false: delete refused; :platform-admin: only a platform admin deletes" [:or [:= false] [:enum :platform-admin]]])]
   [:platform-fields "Fields only a platform admin writes, such as a tenant's status and limits" [:set :keyword]]
   [:scope "Scope key -> the field it lies in, or a fn (a symbol in EDN) from the allowed values to a HoneySQL condition (ADR-041 §4)"
    [:map-of :keyword [:or :keyword :symbol fn?]]]
   [:query-overrides "The SELECT for an entity over more than one table"
    (closed-map [:from "HoneySQL :from"]
                [:join "HoneySQL :join"]
                [:select "Columns, qualified"]
                [:field-aliases "Field -> qualified column, for search, filter and sort"]
                [:soft-delete-table "Table whose deleted_at a delete sets"])]
   [:split-table-update "Writes some fields to a second table"
    (closed-map [:secondary-table "Table that holds them"]
                [:secondary-fields "Fields written there"])]
   [:workflow "Shows each record's wagoe.workflow state"
    [:map {:closed true} [:entity-type {:description "The workflow's entity type"} :keyword]]]
   [:ui "This entity's :ui, over the global one" UIConfig]
   [:title-field "What a record is called, linking to it (derived: name, title, label, email, slug, number)" :keyword]
   [:facet "Enum shown as tabs with counts (derived: an enum called status or state)" :keyword]
   [:summary "Up to four tiles above the list" [:sequential {:max 4} SummaryEntry]]))

(def entity-key-groups
  "The reference's sections, each with its EntityOverrides keys in order."
  [["Display" [:label :label-singular :description :icon :sidebar-hidden :nav-badge :module :title-field]]
   ["List" [:list-fields :search-fields :default-sort :default-sort-dir :facet :summary :list-url :refresh-on]]
   ["Form and record view" [:detail-fields :editable-fields :hide-fields :readonly-fields
                            :write-only-fields :field-order :field-groups :detail-tabs :create-redirect-url]]
   ["Fields" [:fields]]
   ["Relations" [:has-many :parent-context :join-table]]
   ["Persistence" [:table-name :primary-key :soft-delete :owner :writer :query-overrides :split-table-update]]
   ["Access" [:permissions :platform-fields :scope]]
   ["Integration" [:workflow]]
   ["UI" [:ui]]])

(def ^:private entities-explainer
  (m/explainer [:map [:entities {:optional true} [:map-of :keyword EntityOverrides]]]))

(defn entity-config-errors
  "Each unknown key or malformed value under `:entities` in the admin
   `settings`, as {:path [...] :problem string}. Empty when there are none."
  [settings]
  (vec (for [{:keys [in type]} (:errors (entities-explainer (select-keys settings [:entities])))]
         {:path    in
          :problem (if (= type :malli.core/extra-key) "unknown key" "invalid value")})))

;; =============================================================================
;; Query Parameter Schemas
;; =============================================================================

(def FilterOperator
  "Schema for advanced filter operators (Week 2).

   Operators for field-specific filtering with type-appropriate operations."
  [:enum {:title "Filter Operator"
          :description "Comparison operator for field filtering"}
   :eq          ; Equal (=)
   :ne          ; Not equal (!=)
   :gt          ; Greater than (>)
   :gte         ; Greater than or equal (>=)
   :lt          ; Less than (<)
   :lte         ; Less than or equal (<=)
   :contains    ; String contains (LIKE %value%)
   :starts-with ; String starts with (LIKE value%)
   :ends-with   ; String ends with (LIKE %value)
   :in          ; Value in list (IN (...))
   :not-in      ; Value not in list (NOT IN (...))
   :is-null     ; Field is NULL
   :is-not-null ; Field is not NULL
   :between])   ; Value between two values (BETWEEN x AND y)

(def FieldFilter
  "Schema for a single field filter (Week 2).

   Represents a filter on one field with an operator and value(s)."
  [:map {:title "Field Filter"}
   [:op {:description "Filter operator"}
    FilterOperator]
   [:value {:optional true
            :description "Filter value (not needed for is-null/is-not-null)"}
    :any]
   [:values {:optional true
             :description "Multiple values (for :in, :not-in operators)"}
    [:vector :any]]
   [:min {:optional true
          :description "Minimum value (for :between operator)"}
    :any]
   [:max {:optional true
          :description "Maximum value (for :between operator)"}
    :any]])

(def ListEntitiesOptions
  "Schema for list entities query parameters."
  [:map {:title "List Entities Options"}
   [:limit {:optional true
            :description "Maximum records per page"}
    [:int {:min 1 :max 1000}]]
   [:offset {:optional true
             :description "Number of records to skip"}
    [:int {:min 0}]]
   [:page {:optional true
           :description "Page number (1-indexed)"}
    [:int {:min 1}]]
   [:sort {:optional true
           :description "Field to sort by"}
    :keyword]
   [:sort-dir {:optional true
               :description "Sort direction"}
    [:enum :asc :desc]]
   [:search {:optional true
             :description "Search term (simple LIKE search)"}
    [:string {:min 1}]]
   [:filters {:optional true
              :description "Advanced field-specific filters (Week 2)"}
    [:map-of :keyword FieldFilter]]
   [:scopes {:optional true
             :description "Resolved scopes (ADR-041 §4); only rows inside one of them"}
    [:vector [:map-of :keyword [:set :any]]]]
   [:recent-counts? {:optional true
                     :description "Whether a total or facet counts of 10,000 or more may be up to 5 seconds old; for showing, not for deciding"}
    :boolean]
   [:ids {:optional true
          :description "Only these records"}
    [:sequential :any]]])

;; =============================================================================
;; Action Schemas
;; =============================================================================

(def ActionParameter
  "Schema for custom action parameter definition."
  [:map {:title "Action Parameter"}
   [:name :keyword]
   [:label :string]
   [:type FieldType]
   [:required :boolean]
   [:default-value {:optional true} :any]])

(def ActionConfig
  "Schema for custom action configuration."
  [:map {:title "Action Configuration"}
   [:name :keyword]
   [:label :string]
   [:description {:optional true} :string]
   [:icon {:optional true} :string]
   [:bulk? {:description "Whether action can be applied to multiple records"}
    :boolean]
   [:requires-confirmation? {:description "Whether action requires user confirmation"}
    :boolean]
   [:parameters {:optional true
                 :description "Action-specific parameters"}
    [:vector ActionParameter]]
   [:handler {:description "Action handler function (not validated by schema)"}
    :any]]) ; Function, validated at runtime

;; =============================================================================
;; Compiled Validators (compiled once at load time for performance)
;; =============================================================================

(def ^:private admin-config-validator (m/validator AdminConfig))
(def ^:private admin-config-explainer (m/explainer AdminConfig))
(def ^:private entity-config-validator (m/validator EntityConfig))
(def ^:private entity-config-explainer (m/explainer EntityConfig))
(def ^:private list-entities-options-validator (m/validator ListEntitiesOptions))
(def ^:private list-entities-options-explainer (m/explainer ListEntitiesOptions))

;; =============================================================================
;; Validation Helpers
;; =============================================================================

(defn validate-admin-config
  "Validate admin configuration against schema.

   Args:
     config: Admin configuration map

   Returns:
     {:valid? true :data transformed-data} or
     {:valid? false :errors validation-errors}

   Example:
     (validate-admin-config {:enabled? true :base-path \"/admin\" ...})"
  [config]
  (if (admin-config-validator config)
    {:valid? true :data config}
    {:valid? false :errors (admin-config-explainer config)}))

(defn validate-entity-config
  "Validate entity configuration against schema.

   Args:
     config: Entity configuration map

   Returns:
     {:valid? true :data transformed-data} or
     {:valid? false :errors validation-errors}

   Example:
     (validate-entity-config {:label \"Users\" :table-name :users ...})"
  [config]
  (if (entity-config-validator config)
    {:valid? true :data config}
    {:valid? false :errors (entity-config-explainer config)}))

(defn validate-list-options
  "Validate list entities options against schema.

   Args:
     options: Query options map

   Returns:
     {:valid? true :data transformed-data} or
     {:valid? false :errors validation-errors}

   Example:
     (validate-list-options {:limit 50 :offset 0 :sort :email})"
  [options]
  (if (list-entities-options-validator options)
    {:valid? true :data options}
    {:valid? false :errors (list-entities-options-explainer options)}))

;; =============================================================================
;; Default Configurations
;; =============================================================================

(def default-admin-config
  "Default admin configuration values."
  {:enabled? false
   :base-path "/web/admin"
   :entity-discovery {:mode :allowlist
                      :allowlist #{}}
   :pagination {:default-page-size 20
                :max-page-size 200}
   ;; No `:ui :field-grouping :other-label`: absent, the detail view uses the
   ;; translated `:admin/fieldgroup-other`; a string here would override it.
   :features {:bulk-actions true
              :export-csv false
              :import-csv false
              :audit-log true
              :custom-actions false}})

(def default-field-widgets
  "Default widget mappings for field types."
  {:uuid :text-input
   :string :text-input
   :int :number-input
   :decimal :number-input
   :boolean :checkbox
   :instant :datetime-input
   :date :date-input
   :enum :select
   :json :textarea
   :text :textarea
   :binary :file-input})

(defn get-default-widget
  "Get default widget for field type.

   Args:
     field-type: Keyword field type

   Returns:
     Keyword widget type

   Example:
     (get-default-widget :string)  ;=> :text-input
     (get-default-widget :boolean) ;=> :checkbox"
  [field-type]
  (get default-field-widgets field-type :text-input))
