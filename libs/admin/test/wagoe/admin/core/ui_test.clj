(ns wagoe.admin.core.ui-test
  "Unit tests for admin UI pure functions.

   Tests cover:
   - Layout components (nav, admin-shell, admin-layout, admin-home)
   - Entity list components (search, table, pagination)
   - Field rendering (render-field-value with different types)
   - Form widgets (render-field-widget with all widget types)
   - Entity forms (create/edit forms)
   - URL construction (build-table-url)
   - Error pages (forbidden, not-found)
   - Utility functions (format-field-label, get-field-errors)
   
   All tests are pure function tests - data in, Hiccup out.
   No browser or HTTP simulation required."
  (:require [wagoe.admin.core.ui :as ui]
            [wagoe.admin.core.ui.cells :as cells]
            [wagoe.admin.core.ui.list :as list]
            [wagoe.platform.core.http.nav :as nav]
            [wagoe.shared.ui.core.home :as home]
            [wagoe.shared.ui.core.shell :as shell]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [clojure.string :as str])
  (:import [java.time Instant]
           [java.util UUID]))

^{:kaocha.testable/meta {:unit true :admin true}}

;; =============================================================================
;; Test Fixtures
;; =============================================================================

(def sample-user
  "Sample user for testing"
  {:id #uuid "00000000-0000-0000-0000-000000000001"
   :email "test@example.com"
   :display-name "Test User"
   :role :admin
   :active true})

(def sample-entity-config
  "Sample entity configuration"
  {:label "Users"
   :description "User management"
   :icon :users
   :primary-key :id
   :list-fields [:email :name :active]
   :editable-fields [:email :name :active]
   :search-fields [:email :name]
   :hide-fields #{:password-hash}
   :readonly-fields #{:id :created-at}
   :fields {:id {:type :uuid :label "ID"}
            :email {:type :string :label "Email" :required true}
            :name {:type :string :label "Name" :required true}
            :active {:type :boolean :label "Active"}
            :created-at {:type :instant :label "Created At"}
            :password-hash {:type :string :widget :password-input}}})

(def sample-entity-configs
  "Sample entity configs map"
  {:users sample-entity-config
   :orders {:label "Orders" :icon :shopping-cart}
   :products {:label "Products" :icon :box}})

(def sample-record
  "Sample entity record"
  {:id #uuid "00000000-0000-0000-0000-000000000002"
   :email "user@example.com"
   :name "Sample User"
   :active true
   :created-at (Instant/parse "2026-01-09T12:00:00Z")
   :password-hash "hashed123"})

(def sample-permissions
  "Sample admin permissions"
  {:can-view true
   :can-create true
   :can-edit true
   :can-delete true
   :can-bulk-delete true})

;; =============================================================================
;; Utility Function Tests
;; =============================================================================

(deftest ^:unit format-field-label-test
  (testing "Format field names as human-readable labels"
    (is (= "Email" (ui/format-field-label :email)))
    (is (= "Created at" (ui/format-field-label :created-at)))
    (is (= "Password hash" (ui/format-field-label :password-hash)))
    (is (= "User id" (ui/format-field-label :user_id)))
    (is (= "First name" (ui/format-field-label :first-name)))
    (is (= "Id" (ui/format-field-label :id)))))

(deftest ^:unit get-field-errors-test
  (testing "Extract errors for specific field from validation result"
    (testing "Errors as map (field -> vector of messages)"
      (let [errors {:email ["Required field" "Invalid format"]
                    :name ["Too short"]}]
        (is (= ["Required field" "Invalid format"]
               (ui/get-field-errors errors :email)))
        (is (= ["Too short"]
               (ui/get-field-errors errors :name)))
        (is (= []
               (ui/get-field-errors errors :active)))))

    (testing "Errors as vector of maps with :field key"
      (let [errors [{:field :email :message "Required"}
                    {:field :email :message "Invalid"}
                    {:field :name :message "Too short"}]]
        (is (= [{:field :email :message "Required"}
                {:field :email :message "Invalid"}]
               (ui/get-field-errors errors :email)))
        (is (= [{:field :name :message "Too short"}]
               (ui/get-field-errors errors :name)))
        (is (= []
               (ui/get-field-errors errors :active)))))

    (testing "Empty or nil errors"
      (is (= [] (ui/get-field-errors {} :email)))
      (is (= [] (ui/get-field-errors [] :email)))
      (is (= [] (ui/get-field-errors nil :email))))))

(deftest ^:unit build-table-url-test
  (testing "Build table URL with query parameters"
    (testing "Base URL with no parameters"
      (let [url (ui/build-table-url :users {})]
        (is (= "/web/admin/users/table" url))))

    (testing "With pagination parameters"
      (let [url (ui/build-table-url :users {:page 2 :page-size 50})]
        (is (str/includes? url "/web/admin/users/table?"))
        (is (str/includes? url "page=2"))
        (is (str/includes? url "page-size=50"))))

    (testing "With sorting parameters"
      (let [url (ui/build-table-url :users {:sort "email" :dir "asc"})]
        (is (str/includes? url "/web/admin/users/table?"))
        (is (str/includes? url "sort=email"))
        (is (str/includes? url "dir=asc"))))

    (testing "With search parameter"
      (let [url (ui/build-table-url :users {:search "test"})]
        (is (str/includes? url "/web/admin/users/table?"))
        (is (str/includes? url "search=test"))))

    (testing "With multiple parameters"
      (let [url (ui/build-table-url :users {:page 1
                                            :page-size 20
                                            :sort "name"
                                            :dir "desc"
                                            :search "admin"})]
        (is (str/starts-with? url "/web/admin/users/table?"))
        (is (str/includes? url "page=1"))
        (is (str/includes? url "page-size=20"))))))

(deftest ^:unit entity-create-url-test
  (testing "Default generic admin create URL when no delegate configured"
    (is (= "/web/admin/users/new"
           (ui/entity-create-url :users {:label "Users"})))
    (is (= "/web/admin/users/new"
           (ui/entity-create-url :users {:label "Users"} "/web/admin/users?page=2"))
        "caller-url is ignored for the non-delegated path because the generic create handler does not honor return-to"))

  (testing "Delegated create URL without caller context"
    (is (= "/web/users/new"
           (ui/entity-create-url :users {:create-redirect-url "/web/users/new"}))
        "2-arity returns the plain delegate URL")
    (is (= "/web/users/new"
           (ui/entity-create-url :users {:create-redirect-url "/web/users/new"} nil))
        "nil caller-url returns the plain delegate URL"))

  (testing "Delegated create URL threads caller URL as URL-encoded return-to"
    (let [caller "/web/admin/users?page=2&sort=email&filter%5Bactive%5D=true"
          url (ui/entity-create-url :users
                                    {:create-redirect-url "/web/users/new"}
                                    caller)]
      (is (str/starts-with? url "/web/users/new?return-to="))
      (is (str/includes? url (java.net.URLEncoder/encode caller "UTF-8"))
          "caller URL must appear URL-encoded in the return-to parameter")
      (is (not (str/includes? url "return-to=/web/admin/users?page=2&"))
          "caller URL must not appear as a raw unencoded value")))

  (testing "Delegated URL that already contains a query string uses & separator"
    (let [url (ui/entity-create-url :users
                                    {:create-redirect-url "/web/users/new?source=admin"}
                                    "/web/admin/users?page=2")]
      (is (str/includes? url "?source=admin&return-to="))
      (is (not (str/includes? url "?source=admin?return-to="))
          "must not introduce a second '?' separator"))))

;; =============================================================================
;; Field Rendering Tests
;; =============================================================================

(deftest ^:unit render-field-value-test
  (testing "Render field values for display in tables/detail views"
    (testing "Nil values"
      (let [result (ui/render-field-value :email nil {:type :string})]
        (is (vector? result))
        (is (= :span.null-value (first result)))
        (is (= "—" (last result)))))

    (testing "Boolean values"
      (let [true-result (ui/render-field-value :active true {:type :boolean})
            false-result (ui/render-field-value :active false {:type :boolean})]
        (is (vector? true-result))
        (is (= :span (first true-result)))
        (is (str/includes? (str true-result) ":common/option-yes"))
        (is (vector? false-result))
        (is (str/includes? (str false-result) ":common/option-no"))))

    (testing "Instant/datetime values"
      (let [instant (Instant/parse "2026-01-09T12:00:00Z")
            result (ui/render-field-value :created-at instant {:type :instant})]
        (is (string? result))
        (is (str/includes? result "2026-01-09"))))

    (testing "a stored timestamp loses the ISO plumbing and the microseconds"
      ;; The column showed the raw database value, microseconds and all
      ;; (BOU-382). The stored shape is a string, not an Instant — list-entities
      ;; does no read-side coercion.
      (is (= "2026-08-27 06:12"
             (ui/render-field-value :created-at "2026-08-27T06:12:50.459979Z"
                                    {:type :instant}))))

    (testing "the shell's zone and pattern are honoured"
      (let [value "2026-08-27T06:12:50.459979Z"]
        (is (= "2026-08-27 08:12"
               (ui/render-field-value :created-at value {:type :instant}
                                      {:zone-id (java.time.ZoneId/of "Europe/Amsterdam")}))
            "rendered in the zone the shell supplies, not UTC")
        (is (= "2026-08-27 06:12:50"
               (ui/render-field-value :created-at value {:type :instant}
                                      {:date-time-format "yyyy-MM-dd HH:mm:ss"}))
            "and in the configured pattern")))

    (testing "the driver's timestamp shapes all render"
      ;; H2 and PostgreSQL hand back java.sql.Timestamp / OffsetDateTime rather
      ;; than a string, so formatting has to coerce before it formats.
      (let [instant (Instant/parse "2026-08-27T06:12:50Z")]
        (doseq [[label value] [["Instant" instant]
                               ["java.sql.Timestamp" (java.sql.Timestamp/from instant)]
                               ["OffsetDateTime" (.atOffset instant java.time.ZoneOffset/UTC)]]]
          (is (= "2026-08-27 06:12"
                 (ui/render-field-value :created-at value {:type :instant}))
              (str "should format a " label)))))

    (testing "a value that is not a timestamp is left alone, not swallowed"
      (is (= "not-a-timestamp"
             (ui/render-field-value :created-at "not-a-timestamp" {:type :instant}))))

    (testing "a zone-less timestamp is reformatted where it stands"
      ;; H2 via next.jdbc's read-as-local, and a SQLite TEXT column, both yield
      ;; a value with no zone. They used to fall through to the raw passthrough
      ;; — the exact bug BOU-382 fixes. Nothing is shifted: the wall clock is
      ;; all the value carries.
      (is (= "2026-08-27 06:12"
             (ui/render-field-value :created-at
                                    (java.time.LocalDateTime/parse "2026-08-27T06:12:50")
                                    {:type :instant})))
      (is (= "2026-08-27 06:12"
             (ui/render-field-value :created-at "2026-08-27 06:12:50" {:type :instant}))))

    (testing "an unparseable configured pattern falls back instead of throwing"
      ;; `ofPattern` throws on an unknown pattern letter, from a core namespace,
      ;; once per cell — one typo in config.edn would 500 the whole list page.
      (is (= "2026-08-27 06:12"
             (ui/render-field-value :created-at "2026-08-27T06:12:50Z" {:type :instant}
                                    {:date-time-format "yyyy-MM-dd bb"}))))

    (testing "a zone-less value is read in the server zone, so a zone pattern can print it"
      ;; Before BOU-523 a zone-less LocalDateTime had no zone, `z` could not
      ;; print it, and this fell back to the default pattern (BOU-382). It is now
      ;; read in the server zone — here the display map's default, UTC — so the
      ;; configured pattern applies in full.
      (is (= "2026-08-27 06:12 UTC"
             (ui/render-field-value :created-at
                                    (java.time.LocalDateTime/parse "2026-08-27T06:12:50")
                                    {:type :instant}
                                    {:date-time-format "yyyy-MM-dd HH:mm z"}))))

    (testing "a pattern that formats to nothing falls back rather than blanking the cell"
      ;; `""` and an optional-only pattern format successfully and return an
      ;; empty string. `""` is truthy, so it was accepted and the value vanished.
      (is (= "2026-08-27 06:12"
             (ui/render-field-value :created-at "2026-08-27T06:12:50Z" {:type :instant}
                                    {:date-time-format ""})))
      (is (= "2026-01-09"
             (ui/render-field-value :birth-date "2026-01-09" {:type :date}
                                    {:date-format "[HH:mm]"}))))

    (testing "textual patterns follow the supplied locale, not the JVM default"
      (is (= "27 augustus 2026"
             (ui/render-field-value :created-at "2026-08-27T06:12:50Z" {:type :instant}
                                    {:date-time-format "dd MMMM yyyy"
                                     :locale (java.util.Locale/forLanguageTag "nl")})))
      (is (= "27 August 2026"
             (ui/render-field-value :created-at "2026-08-27T06:12:50Z" {:type :instant}
                                    {:date-time-format "dd MMMM yyyy"
                                     :locale (java.util.Locale/forLanguageTag "en")}))))

    (testing "Date values"
      (let [result (ui/render-field-value :birth-date "2026-01-09" {:type :date})]
        (is (string? result))
        (is (= "2026-01-09" result))))

    (testing "the configured date pattern applies to date-only values"
      ;; `:date-format` was inert: every realistic date shape failed the
      ;; instant coercion and took the raw passthrough (BOU-382 follow-up).
      (doseq [[label value] [["ISO string"  "2026-01-09"]
                             ["LocalDate"   (java.time.LocalDate/parse "2026-01-09")]
                             ["java.sql.Date" (java.sql.Date/valueOf "2026-01-09")]]]
        (is (= "09/01/2026"
               (ui/render-field-value :birth-date value {:type :date}
                                      {:date-format "dd/MM/yyyy"}))
            (str "should format a " label))))

    (testing "a date is not moved across midnight by the display zone"
      ;; A date carries no zone; rendering UTC midnight in New York would show
      ;; the previous day.
      (is (= "2026-01-09"
             (ui/render-field-value :birth-date
                                    (java.sql.Timestamp/from (Instant/parse "2026-01-09T00:00:00Z"))
                                    {:type :date}
                                    {:zone-id (java.time.ZoneId/of "America/New_York")}))))

    (testing "UUID values"
      (let [uuid (UUID/randomUUID)
            result (ui/render-field-value :id uuid {:type :uuid})]
        (is (vector? result))
        (is (= :span.uuid-value (first result)))
        (is (str/includes? (str result) (str uuid)))))

    (testing "Enum values"
      (let [result (ui/render-field-value :status :active {:type :enum})]
        (is (vector? result))
        (is (= :span.enum-badge (first result)))
        (is (= "Active" (last result)))))

    (testing "an enum shows its :options label, a translation marker included"
      (is (= [:t :admin.users/date-format-iso]
             (last (ui/render-field-value :date-format "iso"
                                          {:type :enum
                                           :options [[:iso [:t :admin.users/date-format-iso]]]})))))

    (testing "JSON values"
      (is (= [:code "{\"key\":\"value\"}"]
             (ui/render-field-value :metadata {"key" "value"} {:type :json}))))

    (testing "String values"
      (testing "Short strings"
        (let [result (ui/render-field-value :name "John Doe" {:type :string})]
          (is (= "John Doe" result))))

      (testing "Long strings get truncated"
        (let [long-string (apply str (repeat 60 "a"))
              result (ui/render-field-value :description long-string {:type :string})]
          (is (string? result))
          (is (< (count result) (count long-string)))
          (is (str/ends-with? result "...")))))

    (testing "Other values (numbers, etc.)"
      (is (= "42" (ui/render-field-value :count 42 {:type :integer})))
      (is (= "19.99" (ui/render-field-value :price 19.99 {:type :decimal}))))))

;; =============================================================================
;; Form Widget Tests
;; =============================================================================

(defn- number-input-steps
  "The step of every number input in `hiccup`, nil where it has none."
  [hiccup]
  (->> (tree-seq coll? seq hiccup)
       (filter #(and (vector? %) (keyword? (first %)) (str/starts-with? (name (first %)) "input")
                     (= "number" (:type (second %)))))
       (map (comp :step second))))

(deftest ^:unit a-decimal-number-input-takes-fractions
  (let [decimal {:type :decimal :widget :number-input :label "Price"}
        int     {:type :int :widget :number-input :label "Qty"}]
    (testing "the full form"
      (is (= ["any"] (number-input-steps (ui/render-field-widget :price 12.5M decimal nil))))
      (is (= [nil] (number-input-steps (ui/render-field-widget :qty 1 int nil)))))
    (testing "inline edit, and inline edit after an error"
      (is (= ["any"] (number-input-steps (ui/render-inline-edit-form :products 1 :price 12.5M decimal))))
      (is (= ["any"] (number-input-steps (ui/render-inline-edit-form-with-error :products 1 :price "x" decimal ["bad"] nil))))
      (is (= [nil] (number-input-steps (ui/render-inline-edit-form :products 1 :qty 1 int)))))
    (testing "the list filter"
      (is (= ["any"] (number-input-steps (ui/render-filter-value-inputs :price decimal :eq {:value "1"}))))
      (is (= ["any" "any"] (number-input-steps (ui/render-filter-value-inputs :price decimal :between {})))))))

(deftest ^:unit render-field-widget-test
  (testing "Render form input widgets based on field configuration"
    (testing "Text input widget"
      (let [widget (ui/render-field-widget :name "John"
                                           {:widget :text-input
                                            :label "Name"
                                            :required true}
                                           nil)]
        (is (vector? widget))
        (is (= :div.form-field (first widget)))
        ;; Check for label
        (is (some #(and (vector? %) (= :label (first %))) widget))
        ;; Check for required indicator
        (is (str/includes? (str widget) "*"))))

    (testing "Email input widget"
      (let [widget (ui/render-field-widget :email "test@example.com"
                                           {:widget :email-input
                                            :label "Email"}
                                           nil)]
        (is (vector? widget))
        (is (= :div.form-field (first widget)))))

    (testing "Password input widget"
      (let [widget (ui/render-field-widget :password nil
                                           {:widget :password-input
                                            :label "Password"
                                            :required true}
                                           nil)]
        (is (vector? widget))
        (is (str/includes? (str widget) "Password"))))

    (testing "Checkbox widget"
      (let [widget (ui/render-field-widget :active true
                                           {:widget :checkbox
                                            :label "Active"
                                            :help-text "Enable user account"}
                                           nil)]
        (is (vector? widget))
        (is (= :div.form-field (first widget)))
        ;; Should have help text
        (is (str/includes? (str widget) "Enable user account"))))

    (testing "a required checkbox can still be saved unticked"
      (let [widget (ui/render-field-widget :active true {:widget :checkbox :label "Active" :required true} nil)]
        (is (not-any? #(and (map? %) (:required %)) (tree-seq coll? seq widget)))))

    (testing "an inline checkbox sends false unticked and true ticked"
      (let [inputs (filter #(and (vector? %) (= :input (first %)) (= "active" (:name (second %))))
                           (tree-seq coll? seq (ui/render-inline-edit-form :users 1 :active true {:widget :checkbox})))]
        (is (= #{["hidden" "false"] ["checkbox" "true"]}
               (set (map (comp (juxt :type :value) second) inputs))))))

    (testing "an inline enum edits as a select of its option labels"
      (let [cfg     {:type :enum :options [[:iso [:t :admin.users/date-format-iso]] [:us "US"]]}
            options (fn [form] (filter #(and (vector? %) (= :option (first %)))
                                       (tree-seq coll? seq form)))]
        (doseq [form [(ui/render-inline-edit-form :users 1 :date-format :us cfg)
                      (ui/render-inline-edit-form-with-error :users 1 :date-format "us" cfg ["bad"])]]
          ;; Optional, so it can be emptied
          (is (= ["—" [:t :admin.users/date-format-iso] "US"] (map last (options form))))
          (is (= ["us"] (keep #(when (:selected (second %)) (:value (second %))) (options form))))
          (is (not-any? #(and (vector? %) (= :select (first %)) (:id (second %)))
                        (tree-seq coll? seq form))))
        (is (= [[:t :admin.users/date-format-iso] "US"]
               (map last (options (ui/render-inline-edit-form :users 1 :date-format :us
                                                              (assoc cfg :required true))))))))

    (testing "Select widget"
      (let [widget (ui/render-field-widget :role :admin
                                           {:widget :select
                                            :label "Role"
                                            :options [[:admin "Admin"] [:user "User"]]}
                                           nil)]
        (is (vector? widget))
        (is (= :div.form-field (first widget)))))

    (testing "Textarea widget"
      (let [widget (ui/render-field-widget :description "Long text..."
                                           {:widget :textarea
                                            :label "Description"
                                            :rows 8}
                                           nil)]
        (is (vector? widget))
        (is (= :div.form-field (first widget)))))

    (testing "Number input widget"
      (let [widget (ui/render-field-widget :age 25
                                           {:widget :number-input
                                            :label "Age"
                                            :min 0
                                            :max 120}
                                           nil)]
        (is (vector? widget))
        (is (= :div.form-field (first widget)))))

    (testing "Date input widget"
      (let [widget (ui/render-field-widget :birth-date "2000-01-01"
                                           {:widget :date-input
                                            :label "Birth Date"}
                                           nil)]
        (is (vector? widget))
        (is (= :div.form-field (first widget)))))

    (testing "Datetime input widget"
      (let [widget (ui/render-field-widget :created-at "2026-01-09T12:00"
                                           {:widget :datetime-input
                                            :label "Created At"}
                                           nil)]
        (is (vector? widget))
        (is (= :div.form-field (first widget)))))

    (testing "Hidden widget"
      (let [widget (ui/render-field-widget :id "123"
                                           {:widget :hidden}
                                           nil)]
        (is (vector? widget))
        ;; Hidden field should still be in form-field wrapper
        (is (= :div.form-field (first widget)))))

    (testing "Widget with validation errors"
      (let [widget (ui/render-field-widget :email ""
                                           {:widget :email-input
                                            :label "Email"
                                            :required true}
                                           ["Required field" "Invalid format"])]
        (is (vector? widget))
        ;; Should have has-errors class
        (is (some #(and (map? %) (contains? % :class)) (tree-seq coll? seq widget)))
        ;; Should display errors
        (is (str/includes? (str widget) "Required field"))
        (is (str/includes? (str widget) "Invalid format"))))

    (testing "Readonly field"
      (let [widget (ui/render-field-widget :id "123"
                                           {:widget :text-input
                                            :label "ID"
                                            :readonly true}
                                           nil)]
        (is (vector? widget))
        (is (= :div.form-field (first widget)))))))

;; =============================================================================
;; Layout Component Tests
;; =============================================================================

(defn- dashboard-href [sidebar]
  (->> (tree-seq coll? seq sidebar)
       (some #(when (and (vector? %) (= :a (first %)) (map? (second %))
                         (= [:t :admin/sidebar-dashboard] (last (last %))))
                (:href (second %))))))

(deftest ^:unit sidebar-dashboard-link-uses-the-configured-home
  (is (= "/web/dashboard" (dashboard-href (shell/sidebar nil))))
  (binding [home/*path* "/app"]
    (is (= "/app" (dashboard-href (shell/sidebar nil))))))

(deftest ^:unit the-admin-contributes-an-item-per-entity
  (let [configs (assoc sample-entity-configs
                       :orders {:label "Orders" :icon :shopping-cart :module "billing"}
                       :secrets {:sidebar-hidden true}
                       :line-items {})]
    (is (= [{:entity :users :module nil :href "/web/admin/users" :label "Users"
             :icon :users :access :admin :description "User management"}
            {:entity :orders :module :billing :href "/web/admin/orders" :label "Orders"
             :icon :shopping-cart :access :admin}
            {:entity :line-items :module nil :href "/web/admin/line-items" :label "Line items"
             :icon :database :access :admin}]
           (get-in (ui/nav [:users :orders :secrets :line-items] configs) [:admin :items])))))

(deftest ^:unit admin-shell-test
  (testing "Admin shell layout with sidebar and topbar"
    (let [content [:div "Main content"]
          opts {:user sample-user
                :current-entity :users
                :entities [:users :orders]
                :entity-configs sample-entity-configs
                :page-title "Users"}
          shell (ui/admin-shell content opts)]

      (is (vector? shell))
      ;; Shell now returns a wrapper div [:div.hiccup-fragment-wrapper store-init [:div.admin-shell ...]]
      ;; for Alpine.js sidebar store initialization (using div instead of fragment for Hiccup compatibility)
      (is (= :div.hiccup-fragment-wrapper (first shell)))

      ;; Should contain admin-shell div
      (is (some #(and (vector? %) (= :div.admin-shell (first %)))
                (tree-seq vector? seq shell)))

      ;; Should contain sidebar
      (is (some #(and (vector? %) (= :aside.admin-sidebar (first %)))
                (tree-seq vector? seq shell)))

      ;; Should have topbar with user info (i18n key + interpolated name)
      (is (str/includes? (str shell) ":admin/header-welcome"))
      (is (str/includes? (str shell) "Test User"))

      ;; Should have main content area
      (is (str/includes? (str shell) "Main content"))

      ;; Should have page title
      (is (str/includes? (str shell) "Users"))

      ;; Alpine.js sidebar store is initialized in external admin-ux.js
      ;; Shell should have Alpine state bindings
      (is (str/includes? (str shell) "$store.sidebar.toggle()")))))

(deftest ^:unit admin-layout-test
  (testing "Complete admin page layout"
    (let [content [:div "Page content"]
          opts {:user sample-user
                :current-entity :users
                :entities [:users :orders]
                :entity-configs sample-entity-configs
                :flash {:success "Operation successful"}}
          layout (ui/admin-layout content opts)]

      (is (vector? layout))

      ;; Should be a complete page with HTML structure
      ;; The layout/page-layout function wraps everything
      (is (str/includes? (str layout) "Page content")))))

(deftest ^:unit admin-home-test
  (testing "Admin dashboard home page"
    (let [entities [:users :orders :products]
          stats {:users {:count 42}
                 :orders {:count 156}
                 :products {:count 89}}
          home (ui/admin-home entities sample-entity-configs stats)]

      (is (vector? home))
      (is (= :div.admin-home (first home)))

      ;; Should have dashboard title (i18n key)
      (is (str/includes? (str home) ":admin/page-heading"))

      ;; Should have entity cards
      (is (str/includes? (str home) "Users"))
      (is (str/includes? (str home) "Orders"))
      (is (str/includes? (str home) "Products"))

      ;; Should show record counts via i18n key with count param
      (is (str/includes? (str home) ":admin/entity-card-count"))
      (is (str/includes? (str home) "{:count 42}"))
      (is (str/includes? (str home) "{:count 156}"))
      (is (str/includes? (str home) "{:count 89}"))

      ;; Entity cards should link to entity pages
      (is (str/includes? (str home) "/web/admin/users"))
      (is (str/includes? (str home) "/web/admin/orders")))))

(defn- dashboard-sections
  "Each section of `home` as [heading-label [card-hrefs]]."
  [home]
  (let [nodes (fn [tag tree] (filter #(and (vector? %) (= tag (first %))) (tree-seq coll? seq tree)))]
    (for [section (nodes :section.admin-home-section home)]
      [(last (last (first (nodes :h2.admin-home-section-title section))))
       (mapv (comp :href second) (nodes :a section))])))

(deftest ^:unit the-dashboard-has-the-sidebar-sections
  (let [groups [{:id :user :label "Users" :icon :users
                 :items [{:href "/web/admin/users" :label "Users" :entity :users :access :admin}
                         {:href "/web/admin/groups" :label "Groups" :icon :shield :access :admin
                          :description "Manage groups"}
                         {:href "/web/audit" :label "Audit" :access :platform-admin
                          :description "Who did what"}]}
                {:id :search :label "Search"
                 :items [{:href "/web/admin/search" :label "Indices" :access :admin}]}
                {:id :other :label "Other"
                 :items [{:href "/web/admin/orders" :label "Orders" :entity :orders :access :admin}]}]
        home   (fn [user]
                 (binding [nav/*nav* {:groups groups :uri "/web/admin/"}]
                   (ui/admin-home [] {} {:users {:count 3}} user)))]
    (testing "a section per group, in the sidebar's order, its items in theirs"
      (is (= [["Users" ["/web/admin/users" "/web/admin/groups" "/web/audit"]]
              ["Search" ["/web/admin/search"]]
              ["Other" ["/web/admin/orders"]]]
             (dashboard-sections (home {:role :admin})))))
    (testing "only what the user may open, and no empty section"
      (is (= [["Users" ["/web/admin/users" "/web/admin/groups"]]
              ["Search" ["/web/admin/search"]]
              ["Other" ["/web/admin/orders"]]]
             (dashboard-sections (home {:role :admin :tenant-id 1})))
          "the audit trail is the platform admin's")
      (is (empty? (dashboard-sections (home {:role :user})))))
    (testing "a count where stats has one"
      (let [s (str (home {:role :admin}))]
        (is (str/includes? s "{:count 3}"))
        (is (= 1 (count (re-seq #":admin/entity-card-count" s))))))))

(deftest ^:unit an-entity-with-its-own-list-is-active-there
  ;; BOU-1003
  (is (= ["/web/users"]
         (get-in (ui/nav [:users] {:users {:label "Users" :list-url "/web/users"}}) [:admin :items 0 :also])))
  (is (nil? (get-in (ui/nav [:orders] {:orders {:label "Orders"}}) [:admin :items 0 :also]))))

(deftest ^:unit an-entity-card-has-its-description
  (is (= "All the orders"
         (get-in (ui/nav [:orders] {:orders {:label "Orders" :description "All the orders"}})
                 [:admin :items 0 :description]))))

;; =============================================================================
;; Entity List Component Tests
;; =============================================================================

(deftest ^:unit entity-search-form-test
  (testing "Entity search form for filtering"
    (testing "Entity with search fields"
      (let [form (ui/entity-search-form :users sample-entity-config "test" nil)]
        (is (vector? form))
        (is (= :div.entity-search-form (first form)))

        ;; Should have search input (i18n key for placeholder/aria-label)
        (is (str/includes? (str form) ":admin/filter-placeholder-search"))

        ;; Should have current search value
        (is (str/includes? (str form) "test"))

        ;; Should have HTMX attributes
        (is (str/includes? (str form) "hx-get"))
        (is (str/includes? (str form) "\"/web/admin/users\""))))

    (testing "Entity without search fields"
      (let [config (dissoc sample-entity-config :search-fields)
            form (ui/entity-search-form :users config nil nil)]
        ;; Should return nil when no search fields
        (is (nil? form))))))

(deftest ^:unit entity-table-row-test
  (testing "Entity table row generation"
    (let [row (ui/entity-table-row :users sample-record sample-entity-config sample-permissions)]

      (is (vector? row))
      (is (= :tr (first row)))

      ;; Should have checkbox for bulk selection
      (is (str/includes? (str row) "checkbox"))

      ;; Should display list-fields values
      (is (str/includes? (str row) "user@example.com"))
      (is (str/includes? (str row) "Sample User"))

      ;; Should have action buttons (edit)
      (is (str/includes? (str row) "/web/admin/users/"))

      ;; Should NOT display hidden fields (password-hash)
      (is (not (str/includes? (str row) "hashed123")))))

  (testing "Row is clickable when user can read, write or not"
    (let [row (ui/entity-table-row :users sample-record sample-entity-config
                                   {:can-view true :can-edit false :can-delete false})
          row-str (str row)]
      (is (str/includes? row-str "clickable-row"))
      (is (str/includes? row-str "data-href"))
      ;; Chevron nav hint is visible because the row is clickable
      (is (str/includes? row-str "row-nav-hint"))))

  (testing "Row is NOT clickable when user cannot read"
    (let [row (ui/entity-table-row :users sample-record sample-entity-config
                                   {:can-view false :can-edit false :can-delete false})
          row-str (str row)]
      (is (not (str/includes? row-str "clickable-row")))
      (is (not (str/includes? row-str "data-href")))
      ;; Chevron nav hint is also hidden when the row isn't navigable
      (is (not (str/includes? row-str "row-nav-hint")))))

  (testing "Links carry the list they came from; data-href stays bare"
    (let [row     (ui/entity-table-row :users sample-record sample-entity-config
                                       {:can-view true :can-edit true :can-delete false}
                                       nil nil "/web/admin/users?page=2")
          base    (str "/web/admin/users/" (:id sample-record))
          hrefs   (->> (tree-seq coll? seq row)
                       (filter #(and (vector? %) (map? (second %))))
                       (keep #(get-in % [1 :href])))]
      (is (= base (get-in row [1 :data-href])))
      (is (some #{(str base "?return_to=%2Fweb%2Fadmin%2Fusers%3Fpage%3D2")} hrefs)))))

(deftest ^:unit entity-edit-form-return-to-encoding-test
  (testing "return_to is URL-encoded on the edit form action"
    ;; When an edit page is reached from a contextual list URL that
    ;; already carries query parameters (filters, pagination, etc.), the
    ;; cancel-url must be URL-encoded before being appended as
    ;; ?return_to=...; otherwise any raw `&` inside splits into a second
    ;; top-level query parameter on the PUT request and the handler sees
    ;; a truncated value.
    (let [cancel-url "/web/admin/users?page=2&filter%5Bactive%5D=true&sort=email"
          form (ui/entity-form :users sample-entity-config sample-record nil
                               sample-permissions cancel-url)
          form-str (str form)]
      (is (str/includes? form-str
                         (str "return_to=" (java.net.URLEncoder/encode cancel-url "UTF-8")))
          "edit form action should contain the percent-encoded return_to value")
      (is (not (str/includes? form-str "return_to=/web/admin/users?page=2&"))
          "edit form action must not contain the raw unencoded return_to value"))))

(deftest ^:unit entity-table-test
  (testing "Complete entity table with records"
    (let [records [sample-record]
          table-query {:page 1 :page-size 20 :sort :email :dir :asc}
          total-count 1
          table (ui/entity-table :users records sample-entity-config
                                 table-query total-count sample-permissions nil)]

      (is (vector? table))
      (is (= :div#entity-table-container (first table)))

      ;; Should have table element
      (is (some #(and (vector? %) (= :table.data-table (first %)))
                (tree-seq vector? seq table)))

      ;; Should have column headers for list-fields
      (is (str/includes? (str table) "Email"))
      (is (str/includes? (str table) "Name"))
      (is (str/includes? (str table) "Active"))

      ;; Should have record data
      (is (str/includes? (str table) "user@example.com"))

      ;; Should have HTMX attributes for dynamic updates
      (is (str/includes? (str table) "hx-trigger"))
      (is (str/includes? (str table) "entityCreated")))

    (testing "Empty table state"
      (let [table (ui/entity-table :users [] sample-entity-config
                                   {:page 1 :page-size 20} 0
                                   sample-permissions nil)]
        (is (vector? table))
        ;; Should show empty state message (i18n key)
        (is (str/includes? (str table) ":admin/empty-state-no-records"))

        ;; Should show create button if can-create (i18n key)
        (is (str/includes? (str table) ":admin/button-create-first-record"))))))

(deftest ^:unit the-card-view-sorts-with-a-select
  (let [table   (ui/entity-table :users [sample-record] sample-entity-config
                                 {:page 2 :page-size 20 :sort :name :dir :desc} 1
                                 sample-permissions {:active {:value "true"}})
        sort-ui (some #(when (and (vector? %) (= "card-sort" (:class (second %)))) %)
                      (tree-seq vector? seq table))
        [[_ field-attrs & field-opts] [_ dir-attrs & dir-opts]] (filter vector? (drop 2 sort-ui))
        options (fn [opts] (->> opts (mapcat #(if (seq? %) % [%])) (filter vector?)))
        picked  (fn [opts] (some #(when (:selected (second %)) (:value (second %))) (options opts)))]
    (is (some? sort-ui))
    (testing "a field select of the sortable columns and a direction select"
      (is (= ["sort" "dir"] [(:name field-attrs) (:name dir-attrs)]))
      (is (= ["email" "name" "active"] (map (comp :value second) (options field-opts))))
      (is (= "name" (picked field-opts)))
      (is (= "desc" (picked dir-opts))))
    (testing "each keeps the filters and goes back to page one"
      (is (= (:hx-get field-attrs) (:hx-get dir-attrs)))
      (is (str/includes? (:hx-get field-attrs) "filters"))
      (is (not (str/includes? (:hx-get field-attrs) "page=2")))
      (is (not (str/includes? (:hx-get field-attrs) "sort=")))
      (is (= "closest .card-sort" (:hx-include field-attrs))))))

(deftest ^:unit the-sort-select-says-so-when-sorted-by-a-column-it-lacks
  (let [table   (ui/entity-table :users [sample-record] sample-entity-config
                                 {:page 1 :page-size 20 :sort :id :dir :asc} 1 sample-permissions)
        sort-ui (some #(when (and (vector? %) (= "card-sort" (:class (second %)))) %)
                      (tree-seq vector? seq table))
        [[_ _ & field-opts]] (filter vector? (drop 2 sort-ui))
        options (->> field-opts (mapcat #(if (seq? %) % [%])) (filter vector?))]
    (is (= "" (:value (second (first options)))) "the placeholder comes first")
    (is (not-any? (comp :selected second) options) "and no field claims to be the sort")))

(deftest ^:unit entity-list-page-test
  (testing "Complete entity list page"
    (let [records [sample-record]
          table-query {:page 1 :page-size 20}
          total-count 1
          opts {:search "test" :filters {} :flash {:success "Saved successfully"}}
          page (ui/entity-list-page :users records sample-entity-config
                                    table-query total-count sample-permissions opts)]

      (is (vector? page))
      (is (= :div.entity-list-page (first page)))

      ;; Should show flash message
      (is (str/includes? (str page) "Saved successfully"))

      ;; Should have toolbar with search and create button
      (is (str/includes? (str page) "search-input"))
      (is (str/includes? (str page) "/web/admin/users/new"))
      (is (str/includes? (str page) "{:href \"/web/admin/users\", :aria-label [:t :admin/button-clear-search]}")
          "a search offers the way back to the whole list")
      (is (not (str/includes? (str (ui/entity-list-page :users records sample-entity-config table-query total-count
                                                        sample-permissions (dissoc opts :search)))
                              ":admin/button-clear-search"))
          "without one, no clear link")

      ;; The count, labelled, in a live region a swap of the badge leaves
      (is (str/includes? (str page) "[:div.record-meta {:aria-live \"polite\"} [:span {:id \"record-count-badge\", :class \"record-count-badge\"} [:t :admin/entity-card-count {:count 1} 1]]]"))

      ;; Should have the table
      (is (str/includes? (str page) "user@example.com")))))

(deftest ^:unit entity-list-page-delegated-create-preserves-context-test
  (testing "Delegated create button on list page preserves caller filter/pagination context"
    ;; When the entity delegates creation via :create-redirect-url, the hero
    ;; "New" button and the empty-state create button must carry the current
    ;; admin list URL (with filters/pagination) through as return-to, so the
    ;; delegated create flow can bring the admin back to their contextual
    ;; list view after cancel or success.
    (let [delegated-config (assoc sample-entity-config
                                  :create-redirect-url "/web/users/new")
          records [sample-record]
          table-query {:page 2 :page-size 20 :sort :email :dir :asc}
          opts {:search nil :filters {:active "true"}}
          page (ui/entity-list-page :users records delegated-config
                                    table-query 42 sample-permissions opts)
          page-str (str page)]
      (is (str/includes? page-str "/web/users/new?return-to=")
          "hero New button should point to the delegated URL with return-to")
      (is (str/includes? page-str "page%3D2")
          "encoded caller URL must preserve pagination")
      (is (str/includes? page-str "sort%3Demail")
          "encoded caller URL must preserve sort field")
      (is (not (str/includes? page-str "/web/admin/users/new"))
          "must not fall through to the generic admin create URL"))))

(deftest ^:unit entity-table-empty-state-delegated-create-preserves-context-test
  (testing "Delegated empty-state create button preserves caller context"
    (let [delegated-config (assoc sample-entity-config
                                  :create-redirect-url "/web/users/new")
          table-query {:page 3 :page-size 25}
          table (ui/entity-table :users [] delegated-config table-query 0
                                 sample-permissions {})
          table-str (str table)]
      (is (str/includes? table-str "/web/users/new?return-to=")
          "empty-state create button should include delegate URL with return-to")
      (is (str/includes? table-str "page%3D3")
          "encoded caller URL must preserve pagination from table-query")))

  (testing "Filtered to nothing: offer clearing the filters, not creating a first record"
    (let [delegated-config (assoc sample-entity-config
                                  :create-redirect-url "/web/users/new")
          table (ui/entity-table :users [] delegated-config {:page 3 :page-size 25} 0
                                 sample-permissions {:role "admin"})
          table-str (str table)]
      (is (str/includes? table-str "empty-state-filtered"))
      (is (str/includes? table-str ":admin/button-clear-filters-and-search"))
      (is (not (str/includes? table-str "/web/users/new"))))))

;; =============================================================================
;; Column Width Tests
;; =============================================================================

(deftest ^:unit list-column-weight-test
  (testing "Explicit :width overrides any type-based default"
    (is (= 9 (ui/list-column-weight :anything {:type :boolean :width 9})))
    (is (= 2 (ui/list-column-weight :name {:type :string :width 2}))))

  (testing "Type-based defaults"
    (is (= 1 (ui/list-column-weight :active {:type :boolean})))
    (is (= 2 (ui/list-column-weight :status {:type :enum})))
    (is (= 2 (ui/list-column-weight :qty {:type :int})))
    (is (= 2 (ui/list-column-weight :price {:type :decimal})))
    (is (= 2 (ui/list-column-weight :id {:type :uuid})))
    (is (= 2 (ui/list-column-weight :meta {:type :json})))
    (is (= 2 (ui/list-column-weight :blob {:type :binary})))
    (is (= 3 (ui/list-column-weight :created-at {:type :instant})))
    (is (= 3 (ui/list-column-weight :birth-date {:type :date})))
    (is (= 6 (ui/list-column-weight :bio {:type :text}))))

  (testing "String name heuristic"
    (testing "Long-form names get the widest weight"
      (is (= 6 (ui/list-column-weight :description {:type :string})))
      (is (= 6 (ui/list-column-weight :omschrijving {:type :string})))
      (is (= 6 (ui/list-column-weight :address {:type :string})))
      (is (= 6 (ui/list-column-weight :comment {:type :string}))))

    (testing "Label-ish names get medium weight"
      (is (= 4 (ui/list-column-weight :name {:type :string})))
      (is (= 4 (ui/list-column-weight :naam {:type :string})))
      (is (= 4 (ui/list-column-weight :title {:type :string})))
      (is (= 4 (ui/list-column-weight :email {:type :string})))
      (is (= 4 (ui/list-column-weight :first-name {:type :string}))
          "kebab-cased names match because '-' is a word boundary"))

    (testing "Plain strings get the default weight"
      (is (= 3 (ui/list-column-weight :sku {:type :string})))
      (is (= 3 (ui/list-column-weight :code {:type :string}))))

    (testing "Word boundaries prevent substring false positives"
      (is (= 3 (ui/list-column-weight :username {:type :string}))
          "'name' inside 'username' must not match the medium pattern"))

    (testing "Unknown/nil type falls through to the string heuristic"
      (is (= 6 (ui/list-column-weight :description {})))
      (is (= 3 (ui/list-column-weight :whatever nil))))))

(defn- col-width
  "Parse the numeric percentage out of a [:col {:style \"width:N%\"}] element."
  [[_ {:keys [style]}]]
  (-> style (str/replace #"[^0-9.]" "") Double/parseDouble))

(deftest ^:unit list-column-styles-test
  (let [cfg {:fields {:name        {:type :string}
                      :active      {:type :boolean}
                      :description {:type :text}
                      :created-at  {:type :instant}}}
        fields [:name :active :description :created-at]
        cols (ui/list-column-styles fields cfg)]

    (testing "Returns a seq (so Hiccup splices) of [:col ...] elements"
      (is (seq? cols))
      (is (not (vector? cols)))
      (is (= 4 (count cols)))
      (is (every? #(= :col (first %)) cols)))

    (testing "Widths are proportional to weights (4/1/6/3 of 14)"
      (let [[n a d c] (map col-width cols)]   ; name active description created-at
        (is (< a c n d) "boolean narrowest, text widest")
        (is (= 7.14 a) "active = 1/14 ≈ 7.14%")))

    (testing "Widths sum to 100% (last column absorbs rounding remainder)"
      (is (< (Math/abs (- 100.0 (reduce + 0.0 (map col-width cols)))) 0.001)))

    (testing "Explicit :width is honoured"
      (let [override-cols (ui/list-column-styles
                           [:name :active]
                           {:fields {:name {:type :string :width 1}
                                     :active {:type :boolean :width 1}}})]
        (is (= [50.0 50.0] (map col-width override-cols))))))

  (testing "Empty field list yields no columns"
    (is (empty? (ui/list-column-styles [] {:fields {}}))))

  (testing "Whole-number percentages render without a trailing .0"
    (let [cols (ui/list-column-styles
                [:a :b]
                {:fields {:a {:type :boolean} :b {:type :boolean}}})]
      (is (every? #(str/includes? (str %) "width:50%") cols)
          "50% must not be rendered as 50.0%"))))

;; =============================================================================
;; Entity Form Tests
;; =============================================================================

(deftest ^:unit entity-form-test
  (testing "Entity create/edit form generation"
    (testing "Create form (new record)"
      (let [form (ui/entity-form :users sample-entity-config nil nil sample-permissions)]
        (is (vector? form))
        (is (= :form.entity-form (first form)))

        ;; Should have HTMX post for create
        (is (str/includes? (str form) "hx-post"))
        (is (str/includes? (str form) "/web/admin/users"))

        ;; Should have editable fields
        (is (str/includes? (str form) "Email"))
        (is (str/includes? (str form) "Name"))

        ;; Should have submit button with create i18n key
        (is (str/includes? (str form) ":admin/button-create"))

        ;; Should have cancel link with i18n key
        (is (str/includes? (str form) ":common/button-cancel"))))

    (testing "Edit form (existing record)"
      (let [form (ui/entity-form :users sample-entity-config sample-record nil sample-permissions)]
        (is (vector? form))

        ;; Should have HTMX put for update
        (is (str/includes? (str form) "hx-put"))

        ;; Should have current values
        (is (str/includes? (str form) "user@example.com"))
        (is (str/includes? (str form) "Sample User"))

        ;; Should have submit button with update i18n key
        (is (str/includes? (str form) ":admin/button-update"))))

    (testing "Form with validation errors"
      (let [errors {:email ["Required field"] :name ["Too short"]}
            form (ui/entity-form :users sample-entity-config nil errors sample-permissions)]
        (is (vector? form))

        ;; Should display validation errors
        (is (str/includes? (str form) "Required field"))
        (is (str/includes? (str form) "Too short"))))))

(defn- control-attrs
  "The attribute map of the control named `field-name` in `form`."
  [form field-name]
  (->> (tree-seq coll? seq form)
       (filter #(and (vector? %) (map? (second %))
                     (= field-name (:name (second %)))
                     (not= "hidden" (:type (second %)))))
       first
       second))

(deftest ^:unit entity-form-fields-validate-themselves
  (let [config (-> sample-entity-config
                   (assoc-in [:fields :name :min] 2)
                   (assoc-in [:fields :name :max] 40))]
    (testing "a field carries the HTML attributes its config implies"
      (let [attrs (control-attrs (ui/entity-form :users config nil nil sample-permissions) "name")]
        (is (true? (:required attrs)))
        (is (= 2 (:minlength attrs)))
        (is (= 40 (:maxlength attrs)))))
    (testing "and posts itself to validate-field when it changes, to be swapped whole"
      (let [attrs (control-attrs (ui/entity-form :users config sample-record nil sample-permissions) "email")]
        (is (= "/web/admin/users/validate-field" (:hx-post attrs)))
        (is (= "change delay:300ms" (:hx-trigger attrs)))
        (is (= "closest .form-field" (:hx-target attrs)))
        (is (= "outerHTML" (:hx-swap attrs)))
        (is (str/includes? (:hx-vals attrs) (str (:id sample-record))) "an edit names its record")))))

(deftest ^:unit a-readonly-field-is-not-validated-live
  (let [config (assoc-in sample-entity-config [:fields :name :readonly] true)
        attrs  (control-attrs (ui/entity-form :users config sample-record nil sample-permissions) "name")]
    (is (some? attrs))
    (is (nil? (:hx-post attrs)))))

(deftest ^:unit entity-detail-page-test
  (testing "Entity detail/edit page"
    (testing "Edit existing record"
      (let [page (ui/entity-detail-page :users sample-entity-config sample-record
                                        nil sample-permissions nil)]
        (is (vector? page))
        (is (= :div.entity-detail-page (first page)))

        ;; Should have breadcrumbs (i18n markers)
        (is (str/includes? (str page) ":admin/breadcrumb-admin"))
        (is (str/includes? (str page) "Users"))

        ;; Should have page title (i18n key)
        (is (str/includes? (str page) ":admin/page-edit-title"))

        ;; Should contain the form
        (is (str/includes? (str page) "user@example.com"))))

    (testing "Create new record"
      (let [page (ui/entity-detail-page :users sample-entity-config nil
                                        nil sample-permissions nil)]
        (is (vector? page))

        ;; Should have create title i18n key
        (is (str/includes? (str page) ":admin/page-create-title"))))))

(def ^:private sample-relationship
  {:label         "Order Items"
   :entity        :order-items
   :fields        [:sku :created-at]
   :entity-config {:fields {:sku        {:type :string}
                            :created-at {:type :instant}}}})

(def ^:private sample-related-records
  [{:id 1 :sku "ABC-1" :created-at "2026-08-27T06:12:50.459979Z"}])

(defn- tds
  "The `[:td …]` elements of a Hiccup tree."
  [tree]
  (filter #(and (vector? %) (= :td (first %))) (tree-seq coll? seq tree)))

(deftest ^:unit related-records-table-test
  ;; The has-many table on a detail page printed whatever the database handed
  ;; back, the same bug the list table had (BOU-382).
  (testing "cells render by field type, not as the raw stored value"
    (let [html (str (ui/related-records-table sample-relationship sample-related-records))]
      (is (str/includes? html "2026-08-27 06:12"))
      (is (not (str/includes? html "2026-08-27T06:12:50.459979Z")))
      (is (str/includes? html "ABC-1") "other field types are untouched")))

  (testing "the display options reach the cells"
    (let [html (str (ui/related-records-table sample-relationship sample-related-records
                                              {:date-time-format "yyyy-MM-dd HH:mm:ss"
                                               :zone-id (java.time.ZoneId/of "Europe/Amsterdam")}))]
      (is (str/includes? html "2026-08-27 08:12:50"))))

  (testing "a missing value renders an empty cell, as in the list"
    (let [tds (tds (ui/related-records-table sample-relationship
                                             [{:id 1 :sku nil :created-at nil}]))]
      (is (= 2 (count tds)))
      (is (every? #(nil? (last %)) tds)))))

(deftest ^:unit related-records-table-renders-list-cells-test
  ;; The has-many table printed headers from the key and cells through the
  ;; legacy renderer: a relation as its UUID, an enum capitalized.
  (let [client "00000000-0000-0000-0000-0000000000c1"
        rel    {:label         "Invoices"
                :entity        :invoices
                :fields        [:client-id :status]
                :entity-config {:fields        {:client-id {:type :uuid :label "Client"}
                                                :status    {:type :enum :label "State"
                                                            :options [[:sent "Sent out"]]}}
                                :relationships {:belongs-to [{:field :client-id :entity :clients}]}}
                :overview      {:titles {:client-id {client "Veldhuis"}}}}
        table  (ui/related-records-table rel [{:id 1 :client-id client :status "sent"}])
        html   (str table)]
    (testing "headers are the field labels"
      (is (str/includes? html "\"Client\""))
      (is (str/includes? html "\"State\"")))
    (testing "cells carry their role and render as the list does"
      (is (= ["field-client-id c-relation" "field-status c-enum"] (map (comp :class second) (tds table))))
      (is (str/includes? html "Veldhuis"))
      (is (str/includes? html "/web/admin/clients/"))
      (is (str/includes? html "Sent out"))))

  (testing "a relationship without an entity config still renders"
    (let [html (str (ui/related-records-table (dissoc sample-relationship :entity-config)
                                              sample-related-records))]
      (is (str/includes? html "ABC-1")))))

(deftest ^:unit parent-context-banner-test
  ;; The banner printed (str v): an instant with microseconds, a relation as
  ;; its UUID (BOU-390).
  (let [client "00000000-0000-0000-0000-0000000000c1"
        ctx    {:config        {:label "Order" :fields [:client-id :created-at :missing :paid? :reference]}
                :record        {:client-id  client
                                :created-at (Instant/parse "2026-08-27T06:12:50.459979Z")
                                :paid?      false
                                :reference  ""}
                :entity-config {:fields        {:client-id  {:type :uuid :label "Client"}
                                                :created-at {:type :instant}
                                                :missing    {:type :string}
                                                :paid?      {:type :boolean}
                                                :reference  {:type :string}}
                                :relationships {:belongs-to [{:field :client-id :entity :clients}]}}
                :display       {:overview {:titles {:client-id {client "Veldhuis"}}}}}
        html   (str (ui/parent-context-banner ctx))]
    (testing "values render as the list renders them"
      (is (str/includes? html "Veldhuis"))
      (is (str/includes? html "c-relation"))
      (is (not (str/includes? html "2026-08-27T06:12:50.459979Z"))))
    (testing "labels come from the field config"
      (is (str/includes? html "\"Client\"")))
    (testing "a field the record lacks, false or blank is left out"
      (is (= 2 (count (re-seq #"parent-context-field-label" html)))))))

(def ^:private order-id "4b1c2d3e-0000-4000-8000-000000000001")

(def ^:private editable-relationship
  (assoc sample-relationship
         :editable    true
         :foreign-key :order-id
         :parent-id   order-id
         :return-to   (str "/web/admin/orders/" order-id)
         :entity-config {:label "Order items" :editable-fields [:sku :order-id]}))

(deftest ^:unit related-records-table-new-child-link-test
  ;; BOU-491: an editable has-many listed its children but offered no way to add one.
  (let [new-url (str "/web/admin/order-items/new?order-id=" order-id
                     "&return_to=%2Fweb%2Fadmin%2Forders%2F" order-id)]
    (testing "an editable relationship links to the child's create form"
      (let [table (ui/related-records-table editable-relationship sample-related-records)]
        (is (str/includes? (str table) (str "\"" new-url "\"")))
        (is (str/includes? (str table) (str [:t :admin/button-new {:entity "Order items"}])))))

    (testing "the link is there when the parent has no children yet"
      (is (str/includes? (str (ui/related-records-table editable-relationship [])) new-url)))

    (testing "a read-only relationship has no link"
      (let [html (str (ui/related-records-table (assoc editable-relationship :editable false)
                                                sample-related-records))]
        (is (not (str/includes? html "/new?")))
        (is (not (str/includes? html ":admin/button-new")))))))

(defn- new-child-link? [relationship]
  (str/includes? (str (ui/related-records-table relationship sample-related-records))
                 ":admin/button-new"))

(deftest ^:unit related-records-table-new-child-link-guards-test
  ;; PR #567 review: the link was built from :editable alone.
  (testing "the link needs the FK on the child's create form"
    (is (not (new-child-link? (assoc-in editable-relationship [:entity-config :editable-fields] [:sku])))))

  (testing "the link needs a UUID parent id, which is all the create form prefills"
    (is (not (new-child-link? (assoc editable-relationship :parent-id "42")))))

  (testing "a snake_case FK still matches the kebab-case form field"
    (is (new-child-link? (assoc editable-relationship :foreign-key :order_id))))

  (testing "a child with a delegated create flow gets no link: that flow drops the FK and the parent"
    (is (not (new-child-link? (assoc-in editable-relationship
                                        [:entity-config :create-redirect-url] "/web/users/new"))))))

(deftest ^:unit related-records-table-view-all-link-test
  ;; PR #567 review: a panel shows one page of children and links to the rest.
  (let [view-all (str "/web/admin/order-items?filters%5Border-id%5D%5Bop%5D=eq"
                      "&filters%5Border-id%5D%5Bvalue%5D=" order-id)]
    (testing "a truncated panel links to the child list filtered by the FK"
      (let [html (str (ui/related-records-table (assoc editable-relationship :has-more? true)
                                                sample-related-records))]
        (is (str/includes? html (str "\"" view-all "\"")))
        (is (str/includes? html ":admin/relationship-view-all"))))

    (testing "a read-only panel links too"
      (is (str/includes? (str (ui/related-records-table (assoc editable-relationship
                                                               :has-more? true :editable false)
                                                        sample-related-records))
                         view-all)))

    (testing "no link when every child is shown"
      (is (not (str/includes? (str (ui/related-records-table editable-relationship
                                                             sample-related-records))
                              ":admin/relationship-view-all"))))))

(deftest ^:unit create-form-carries-prefill-and-return-to-test
  ;; BOU-491: the child's create form opens with the FK filled in, and posts
  ;; return_to so the create handler can send the admin back to the parent.
  (let [config  (-> sample-entity-config
                    (update :editable-fields conj :order-id)
                    (assoc-in [:fields :order-id] {:type :uuid :label "Order"}))
        parent  (str "/web/admin/orders/" order-id)
        page    (ui/entity-detail-page :order-items config nil nil sample-permissions
                                       {:return-to parent
                                        :prefill   {:order-id (parse-uuid order-id)}})
        html    (str page)]
    (is (str/includes? html ":admin/page-create-title") "still a create page")
    (is (str/includes? html "hx-post"))
    (is (str/includes? html (str "\"" order-id "\"")) "the FK field is prefilled")
    (is (str/includes? html (str "/web/admin/order-items?return_to="
                                 (java.net.URLEncoder/encode parent "UTF-8"))))))

(deftest ^:unit entity-detail-page-threads-display-to-related-tables-test
  (let [page (ui/entity-detail-page :users sample-entity-config sample-record
                                    nil sample-permissions
                                    {:related-records [[sample-relationship sample-related-records]]
                                     :display         {:date-time-format "yyyy-MM-dd HH:mm:ss"}})]
    (is (str/includes? (str page) "2026-08-27 06:12:50"))))

(deftest ^:unit entity-new-page-test
  (testing "Entity creation page (convenience wrapper)"
    (let [page (ui/entity-new-page :users sample-entity-config nil sample-permissions nil)]
      (is (vector? page))
      (is (= :div.entity-detail-page (first page)))

      ;; Should be a create page (i18n key)
      (is (str/includes? (str page) ":admin/page-create-title")))))

;; =============================================================================
;; Delete Confirmation
;; =============================================================================

(defn- confirm-wiring
  "The id the element issuing `request-attr` waits on, and whether the page
   renders a confirm dialog of that id."
  [page request-attr]
  (let [attrs (filter map? (tree-seq coll? seq page))
        id    (some #(when (contains? % request-attr) (:data-confirm-modal %)) attrs)]
    [id (boolean (some #(and (= id (:id %)) (= "alertdialog" (:role %))) attrs))]))

(deftest ^:unit delete-confirmation-test
  (testing "the edit page's delete waits on its confirm dialog"
    (let [page (ui/entity-detail-page :users sample-entity-config sample-record
                                      nil sample-permissions nil)]
      (is (= ["delete-record-confirm" true] (confirm-wiring page :hx-delete)))
      (is (not (str/includes? (str page) "hx-confirm")))))

  (testing "bulk delete: htmx asks the form, so the form waits"
    (let [page (ui/entity-list-page :users [sample-record] sample-entity-config
                                    {:page 1 :page-size 20} 1 sample-permissions {})]
      (is (= ["bulk-delete-confirm" true] (confirm-wiring page :hx-post))))))

;; =============================================================================
;; Error Page Tests
;; =============================================================================

(deftest ^:unit admin-forbidden-page-test
  (testing "403 Forbidden error page"
    (let [page (ui/admin-forbidden-page "You must be an admin" sample-user)]
      (is (vector? page))

      ;; Should show 403 status
      (is (str/includes? (str page) "403"))
      (is (str/includes? (str page) ":admin/page-access-denied-title"))

      ;; Should show reason
      (is (str/includes? (str page) "You must be an admin"))

      ;; Should have link to dashboard (user is logged in, i18n key)
      (is (str/includes? (str page) ":admin/button-go-dashboard")))

    (testing "the dashboard button goes to the configured home"
      (binding [home/*path* "/app"]
        (is (some #{[:a.button {:href "/app"} [:t :admin/button-go-dashboard]]}
                  (tree-seq coll? seq (ui/admin-forbidden-page nil sample-user))))))

    (testing "Forbidden page for unauthenticated user"
      (let [page (ui/admin-forbidden-page "Not authenticated" nil)]
        (is (vector? page))

        ;; Should have link to login (i18n key)
        (is (str/includes? (str page) ":admin/button-login"))))))

(deftest ^:unit admin-not-found-page-test
  (testing "404 Not Found error page for admin entities"
    (let [page (ui/admin-not-found-page :users sample-user)]
      (is (vector? page))

      ;; Should show 404 status
      (is (str/includes? (str page) "404"))
      (is (str/includes? (str page) ":admin/page-not-found-title"))

      ;; Should mention the entity
      (is (str/includes? (str page) "users"))

      ;; Should have link back to admin (i18n key)
      (is (str/includes? (str page) ":admin/button-back-to-admin")))))

;; =============================================================================
;; HTMX Integration Tests
;; =============================================================================

(deftest ^:unit htmx-attributes-test
  (testing "HTMX attributes are correctly generated"
    (testing "Table has HTMX trigger for entity events"
      (let [table (ui/entity-table :users [sample-record] sample-entity-config
                                   {:page 1 :page-size 20} 1 sample-permissions nil)]
        (is (str/includes? (str table) "hx-get"))
        (is (str/includes? (str table) "hx-trigger"))
        (is (str/includes? (str table) "entityCreated"))))

    (testing "Form has HTMX submit"
      (let [form (ui/entity-form :users sample-entity-config nil nil sample-permissions)]
        (is (str/includes? (str form) "hx-post"))
        (is (str/includes? (str form) "hx-swap"))))

    (testing "Search input has HTMX change trigger"
      (let [search (ui/entity-search-form :users sample-entity-config nil nil)]
        (when search
          (is (str/includes? (str search) "hx-get"))
          (is (str/includes? (str search) "hx-trigger")))))))

;; =============================================================================
;; Permission-Based UI Tests
;; =============================================================================

(deftest ^:unit permission-based-ui-test
  (testing "UI elements shown/hidden based on permissions"
    (testing "Create button shown when can-create"
      (let [page (ui/entity-list-page :users [] sample-entity-config
                                      {:page 1 :page-size 20} 0
                                      {:can-create true :can-edit false :can-delete false}
                                      nil)]
        (is (str/includes? (str page) "/web/admin/users/new"))))

    (testing "Create button hidden when cannot create"
      (let [page (ui/entity-list-page :users [] sample-entity-config
                                      {:page 1 :page-size 20} 0
                                      {:can-create false :can-edit false :can-delete false}
                                      nil)]
        ;; Should not have create link
        (is (not (str/includes? (str page) "/web/admin/users/new")))))

    (testing "Edit button shown when can-edit"
      (let [row (ui/entity-table-row :users sample-record sample-entity-config
                                     {:can-view true :can-edit true :can-delete false})]
        (is (str/includes? (str row) "/web/admin/users/"))))

    (testing "Edit button hidden when cannot edit"
      (let [row (ui/entity-table-row :users sample-record sample-entity-config
                                     {:can-edit false :can-delete false})]
        ;; Should not have edit link (no actions)
        (is (not (str/includes? (str row) "Edit")))))))

;; =============================================================================
;; Accessibility Tests
;; =============================================================================

(deftest ^:unit accessibility-form-labels-test
  (testing "Form inputs have associated labels"
    (testing "Text input has label with for attribute"
      (let [widget (ui/render-field-widget :name "John"
                                           {:widget :text-input
                                            :label "Name"
                                            :required true}
                                           nil)
            widget-str (str widget)]
        ;; Should have label element
        (is (str/includes? widget-str ":label"))
        ;; Should have for attribute matching input id
        (is (str/includes? widget-str ":for"))
        (is (str/includes? widget-str "name"))))

    (testing "All field widgets have labels"
      (let [field-configs {:email {:widget :email-input :label "Email"}
                           :password {:widget :password-input :label "Password"}
                           :active {:widget :checkbox :label "Active"}
                           :role {:widget :select :label "Role" :options [[:admin "Admin"]]}
                           :description {:widget :textarea :label "Description"}}]
        (doseq [[field-name field-config] field-configs]
          (let [widget (ui/render-field-widget field-name nil field-config nil)
                widget-str (str widget)]
            ;; Each widget should have a label
            (is (str/includes? widget-str ":label")
                (str "Missing label for field: " field-name))))))))

(deftest ^:unit accessibility-aria-labels-test
  (testing "Interactive elements have aria-label attributes"
    (testing "Icon buttons have aria-label"
      (let [page (ui/entity-list-page :users [sample-record] sample-entity-config
                                      {:page 1 :page-size 20} 1 sample-permissions nil)
            page-str (str page)]
        ;; Typing searches: no search button, the icon is decoration
        (is (str/includes? page-str "aria-label"))
        (is (not (str/includes? page-str ":common/button-search")))
        (is (str/includes? page-str "search-icon"))))

    (testing "The sidebar toggle has an aria-label"
      (let [shell-str (str (shell/admin-shell [:p] {:nav []}))]
        (is (str/includes? shell-str ":admin/sidebar-toggle-button"))))

    (testing "Table row has navigation hint"
      (let [row (ui/entity-table-row :users sample-record sample-entity-config
                                     {:can-view true :can-edit true :can-delete false})
            row-str (str row)]
        ;; Row should have clickable-row class and chevron navigation hint
        (is (str/includes? row-str "clickable-row"))
        (is (str/includes? row-str "row-nav-hint"))))

    (testing "Checkboxes are named after their record, and select-all says so"
      (let [config (assoc sample-entity-config :title-field :name)
            nodes  (tree-seq coll? seq (ui/entity-table :users [sample-record] config
                                                        {:page 1 :page-size 20} 1 sample-permissions nil))
            labels (keep #(when (and (map? %) (= "checkbox" (:type %))) (:aria-label %)) nodes)]
        (is (= #{[:t :admin/select-all] [:t :admin/select-row {:title "Sample User"}]} (set labels)))))

    (testing "An openable row can take focus, so closing the drawer can return to it"
      (is (= "-1" (get-in (ui/entity-table-row :users sample-record sample-entity-config
                                               {:can-view true})
                          [1 :tabindex]))))

    (testing "The create button's name is its translated text"
      (let [page (ui/entity-list-page :users [sample-record] sample-entity-config
                                      {:page 1 :page-size 20} 1 sample-permissions nil)]
        (is (str/includes? (str page) ":admin/button-new"))
        (is (not (str/includes? (str page) ":admin/button-create-new")))))))

(deftest ^:unit accessibility-semantic-html-test
  (testing "Pages use semantic HTML elements"
    (testing "Sidebar uses nav element"
      (let [sidebar (shell/sidebar [])]
        ;; Should have nav element
        (is (some #(and (vector? %) (= :nav.admin-sidebar-nav (first %)))
                  (tree-seq vector? seq sidebar)))))

    (testing "Tables use proper table structure"
      (let [table (ui/entity-table :users [sample-record] sample-entity-config
                                   {:page 1 :page-size 20} 1 sample-permissions nil)]
        ;; Should have table, thead, tbody
        (is (some #(and (vector? %) (= :table.data-table (first %)))
                  (tree-seq vector? seq table)))
        (is (str/includes? (str table) ":thead"))
        (is (str/includes? (str table) ":tbody"))))

    (testing "Forms use form element"
      (let [form (ui/entity-form :users sample-entity-config nil nil sample-permissions)]
        (is (= :form.entity-form (first form)))))))

(deftest ^:unit accessibility-required-fields-test
  (testing "Required fields are properly marked"
    (testing "Required indicator in label"
      (let [widget (ui/render-field-widget :email "test@example.com"
                                           {:widget :email-input
                                            :label "Email"
                                            :required true}
                                           nil)
            widget-str (str widget)]
        ;; Should have asterisk or "required" indicator
        (is (str/includes? widget-str "*"))))

    (testing "Required attribute on input"
      (let [widget (ui/render-field-widget :email "test@example.com"
                                           {:widget :email-input
                                            :label "Email"
                                            :required true}
                                           nil)
            widget-str (str widget)]
        ;; Should have required attribute
        (is (str/includes? widget-str ":required true"))))))

(deftest ^:unit accessibility-error-messages-test
  (testing "Validation errors are properly associated with fields"
    (testing "Error messages displayed near field"
      (let [widget (ui/render-field-widget :email ""
                                           {:widget :email-input
                                            :label "Email"
                                            :required true}
                                           ["Required field" "Invalid format"])
            widget-str (str widget)]
        ;; Should have error messages
        (is (str/includes? widget-str "Required field"))
        (is (str/includes? widget-str "Invalid format"))
        ;; Should have error styling class
        (is (str/includes? widget-str "has-errors"))))

    (testing "Form-level errors displayed"
      (let [page (ui/entity-detail-page :users sample-entity-config nil
                                        {:email ["Required"] :name ["Too short"]}
                                        sample-permissions nil)
            page-str (str page)]
        ;; Should display validation errors
        (is (str/includes? page-str "Required"))
        (is (str/includes? page-str "Too short"))))))

(deftest ^:unit accessibility-color-contrast-test
  (testing "Status indicators use both color and text"
    (testing "Boolean field shows text (not just color)"
      (let [active-result (ui/render-field-value :active true {:type :boolean})
            inactive-result (ui/render-field-value :active false {:type :boolean})]
        ;; Should show "Yes"/"No" text via i18n markers (not just color)
        (is (str/includes? (str active-result) ":common/option-yes"))
        (is (str/includes? (str inactive-result) ":common/option-no"))))))

;; =============================================================================
;; Field Grouping Tests
;; =============================================================================

(def sample-grouped-entity-config
  "Sample entity configuration with field groups"
  {:label "Users"
   :primary-key :id
   :editable-fields [:email :name :role :active :bio]
   :field-groups [{:id :identity
                   :label "Identity"
                   :fields [:email :name]}
                  {:id :access
                   :label "Access Control"
                   :fields [:role :active]}]
   :ui {:field-grouping {:other-label "Additional Info"}}
   :fields {:id {:type :uuid :label "ID"}
            :email {:type :string :label "Email" :required true}
            :name {:type :string :label "Name" :required true}
            :role {:type :string :label "Role"}
            :active {:type :boolean :label "Active"}
            :bio {:type :text :label "Biography"}}})

(deftest ^:unit entity-form-grouped-rendering-test
  (testing "Entity form renders field groups when :field-groups is configured"
    (let [form (ui/entity-form :users sample-grouped-entity-config nil nil sample-permissions)
          form-str (str form)]

      (testing "Renders group headings"
        (is (str/includes? form-str "Identity"))
        (is (str/includes? form-str "Access Control")))

      (testing "Renders 'Other' group for ungrouped fields"
        ;; :bio is not in any configured group, should be in "Additional Info" group
        (is (str/includes? form-str "Additional Info")))

      (testing "Contains form-field-group divs"
        (is (str/includes? form-str "form-field-group")))

      (testing "Contains all editable fields"
        (is (str/includes? form-str "email"))
        (is (str/includes? form-str "name"))
        (is (str/includes? form-str "role"))
        (is (str/includes? form-str "active"))
        (is (str/includes? form-str "bio"))))))

(deftest ^:unit record-summary-shows-blank-read-only-fields-test
  (testing "Every read-only field is in the summary, a blank one as a dash, timestamps last"
    (let [cfg  (-> sample-entity-config
                   (assoc :readonly-fields #{:id :created-at :tenant-id})
                   (assoc-in [:fields :tenant-id] {:type :uuid :label "Tenant"}))
          form (ui/entity-form :users cfg {:id (java.util.UUID/randomUUID) :email "a@b.c" :name "A"
                                           :created-at (java.time.Instant/now)}
                               nil sample-permissions)
          aside (->> (tree-seq coll? seq form)
                     (filter #(and (vector? %) (= :aside (first %))))
                     first)
          dts  (->> (tree-seq coll? seq aside)
                    (filter #(and (vector? %) (= :dt (first %))))
                    (map second))]
      (is (= ["ID" "Tenant" "Created At"] dts))
      (is (str/includes? (str aside) "record-summary-blank")))))

(deftest ^:unit record-summary-keeps-read-only-fields-field-order-leaves-out-test
  (testing "A read-only field :field-order does not name still follows the named ones"
    (let [cfg   (-> sample-entity-config
                    (assoc :readonly-fields #{:id :created-at :tenant-id :code} :field-order [:tenant-id])
                    (assoc-in [:fields :tenant-id] {:type :uuid :label "Tenant"})
                    (assoc-in [:fields :code] {:type :string :label "Code"}))
          form  (ui/entity-form :users cfg {:id (java.util.UUID/randomUUID) :email "a@b.c" :name "A"
                                            :created-at (java.time.Instant/now)}
                                nil sample-permissions)
          aside (->> (tree-seq coll? seq form)
                     (filter #(and (vector? %) (= :aside (first %))))
                     first)
          dts   (->> (tree-seq coll? seq aside)
                     (filter #(and (vector? %) (= :dt (first %))))
                     (map second))]
      (is (= ["ID" "Tenant" "Code" "Created At"] dts) "named first, then the rest, timestamps last"))))

(deftest ^:unit entity-form-optional-groups-fold-test
  (testing "A group without required fields folds away unless it holds something"
    (let [cfg      sample-grouped-entity-config
          open-of  (fn [form id]
                     (->> (tree-seq coll? seq form)
                          (filter #(and (vector? %) (= :details (first %))
                                        (= id (get-in % [1 :data-group-id]))))
                          first
                          second
                          :open))
          says     (fn [form id]
                     (->> (tree-seq coll? seq form)
                          (filter #(and (vector? %) (= :details (first %))
                                        (= id (get-in % [1 :data-group-id]))))
                          first
                          (tree-seq coll? seq)
                          (filter #(and (vector? %) (= :t (first %))))
                          (map rest)))
          empty-f  (ui/entity-form :users cfg nil nil sample-permissions)
          filled-f (ui/entity-form :users cfg {:id 1 :role "admin"} nil sample-permissions)]
      (testing "Required group is not folded"
        (is (nil? (open-of empty-f "identity"))))
      (testing "Optional group starts closed when blank, saying how many fields it folds"
        (is (false? (open-of empty-f "access")))
        (is (= [[:admin/form-section-optional-short] [:admin/form-section-empty {:count 2} 2]]
               (says empty-f "access")) "Optional shows once the user opens it"))
      (testing "Optional group opens when a field has a value"
        (is (true? (open-of filled-f "access")))
        (is (= [[:admin/form-section-optional-short]] (says filled-f "access")))))))

(deftest ^:unit entity-form-adjacent-folded-groups-share-a-line-test
  (let [runs (fn [form]
               (->> (tree-seq coll? seq form)
                    (filter #(and (vector? %) (= :div.folded-groups (first %))))
                    (map #(->> (tree-seq coll? seq %)
                               (filter (fn [x] (and (vector? x) (= :details (first x)))))
                               (map (fn [x] (get-in x [1 :data-group-id])))))))]
    (testing "Empty optional groups next to each other are one line"
      (is (= [["access" "other"]]
             (runs (ui/entity-form :users sample-grouped-entity-config nil nil sample-permissions)))))
    (testing "One holding a value or an error opens by itself, out of the line"
      (is (empty? (runs (ui/entity-form :users sample-grouped-entity-config {:id 1 :role "admin"} nil sample-permissions))))
      (is (empty? (runs (ui/entity-form :users sample-grouped-entity-config nil {:bio ["too long"]} sample-permissions)))))
    (testing "A required or open group splits the runs; every group stays, in order"
      (let [opt  (fn [id] {:id id :label (name id) :fields [id]})
            cfg  (-> sample-grouped-entity-config
                     (assoc :editable-fields [:email :name :a :b :c :d :e]
                            :field-groups [(opt :a) {:id :identity :label "Identity" :fields [:email :name]}
                                           (opt :b) (opt :c) (opt :d) (opt :e)])
                     (update :fields merge (zipmap [:a :b :c :d :e] (repeat {:type :string :label "x"}))))
            form (ui/entity-form :users cfg {:id 1 :c "set"} nil sample-permissions)
            ids  (->> (tree-seq coll? seq form)
                      (keep #(when (and (vector? %) (map? (second %))) (get-in % [1 :data-group-id]))))]
        (is (= [["d" "e"]] (runs form)) "a and b are lone: identity and the open c split them off")
        (is (= ["a" "identity" "b" "c" "d" "e"] ids))))
    (testing "A lone folded group is not wrapped"
      (is (empty? (runs (ui/entity-form :users (assoc sample-grouped-entity-config :editable-fields [:email :name :role :active])
                                        nil nil sample-permissions)))))))

(deftest ^:unit entity-form-flat-rendering-test
  (testing "Entity form renders flat fields when no :field-groups configured"
    (let [form (ui/entity-form :users sample-entity-config nil nil sample-permissions)
          form-str (str form)]

      (testing "Does not render group headings"
        ;; sample-entity-config has no :field-groups
        (is (not (str/includes? form-str "form-field-group"))))

      (testing "Contains all editable fields"
        (is (str/includes? form-str "email"))
        (is (str/includes? form-str "name"))
        (is (str/includes? form-str "active"))))))

(deftest ^:unit field-grouping-other-label-test
  (testing "Other group uses configured label"
    (testing "Uses entity-level override"
      (let [config (assoc sample-grouped-entity-config
                          :ui {:field-grouping {:other-label "Extra Fields"}})
            form (ui/entity-form :users config nil nil sample-permissions)
            form-str (str form)]
        (is (str/includes? form-str "Extra Fields"))))

    (testing "Uses default 'Other' when not configured"
      (let [config (-> sample-grouped-entity-config
                       (dissoc :ui)
                       ;; Add a field that's not in any group
                       (assoc :editable-fields [:email :name :role :active :bio]))
            form (ui/entity-form :users config nil nil sample-permissions)
            form-str (str form)]
        ;; Should use default "Other" (i18n marker)
        (is (str/includes? form-str ":admin/fieldgroup-other"))))))

(deftest ^:unit field-grouping-filters-non-editable-test
  (testing "Groups only contain editable fields"
    (let [;; Config where :role is in a group but NOT in editable-fields
          config (-> sample-grouped-entity-config
                     (assoc :editable-fields [:email :name :active :bio]))
          form (ui/entity-form :users config nil nil sample-permissions)
          form-str (str form)]
      ;; Identity group should still render (has :email :name)
      (is (str/includes? form-str "Identity"))
      ;; Access Control should still render (has :active)
      (is (str/includes? form-str "Access Control"))
      ;; :role is NOT editable, so it should not appear in the form
      ;; Note: we're checking that the role INPUT doesn't appear
      ;; The word "role" might appear elsewhere (like in the :role keyword as data)
      (is (not (str/includes? form-str ":name \"role\""))))))

(deftest ^:unit field-grouping-empty-groups-excluded-test
  (testing "Groups with no editable fields are not rendered"
    (let [;; Config where Access Control group's fields are not editable
          config (-> sample-grouped-entity-config
                     (assoc :editable-fields [:email :name :bio]))
          form (ui/entity-form :users config nil nil sample-permissions)
          form-str (str form)]
      ;; Identity group should render
      (is (str/includes? form-str "Identity"))
      ;; Access Control group should NOT render (no editable fields)
      (is (not (str/includes? form-str "Access Control"))))))

;; =============================================================================
;; Date/time widget values (BOU-504)
;; =============================================================================

(deftest ^:unit format-for-date-input-test
  (testing "an ISO instant becomes the YYYY-MM-DD a date input accepts"
    (is (= "2026-09-01" (ui/format-for-date-input "2026-09-01T00:00:00Z"))))

  (testing "a date-only string passes through unchanged"
    (is (= "2026-09-01" (ui/format-for-date-input "2026-09-01"))))

  (testing "the zone-less timestamp SQLite keeps in a TEXT column"
    (is (= "2026-09-01" (ui/format-for-date-input "2026-09-01 06:12:50"))))

  (testing "java.time and java.sql values"
    (is (= "2026-09-01" (ui/format-for-date-input (java.time.LocalDate/of 2026 9 1))))
    (is (= "2026-09-01" (ui/format-for-date-input (java.time.LocalDateTime/of 2026 9 1 6 12)))))

  (testing "an unreadable value yields nil rather than something the browser drops"
    (is (nil? (ui/format-for-date-input "not a date")))
    (is (nil? (ui/format-for-date-input nil)))))

(def ^:private utc (java.time.ZoneId/of "UTC"))

(deftest ^:unit format-for-datetime-input-test
  ;; This test used to assert "06:12:50" -> "06:12". The form submits every
  ;; editable field, so an edit to any other field wrote the truncated value
  ;; back and the seconds were lost. datetime-local accepts seconds and
  ;; milliseconds; they are kept when present.
  (testing "an ISO instant keeps its seconds"
    (is (= "2026-09-01T06:12:50" (ui/format-for-datetime-input "2026-09-01T06:12:50Z" utc utc))))

  (testing "a zone-less timestamp is reformatted where it stands, seconds included"
    (is (= "2026-09-01T06:12:50" (ui/format-for-datetime-input "2026-09-01 06:12:50" utc utc))))

  (testing "milliseconds are kept"
    (is (= "2026-09-01T06:12:50.123" (ui/format-for-datetime-input "2026-09-01T06:12:50.123Z" utc utc))))

  (testing "a value on the minute renders as before"
    (is (= "2026-09-01T06:12" (ui/format-for-datetime-input "2026-09-01T06:12:00Z" utc utc))))

  (testing "an unreadable value yields nil"
    (is (nil? (ui/format-for-datetime-input "not a timestamp" utc utc)))
    (is (nil? (ui/format-for-datetime-input nil utc utc)))))

(deftest ^:unit date-widgets-render-a-usable-value-test
  (testing "a date widget handed a stored instant renders a value the browser keeps"
    ;; Before BOU-504 the raw "2026-09-01T00:00:00Z" reached the input and the
    ;; browser discarded it, so the field rendered blank.
    (let [widget   (ui/render-field-widget :issue-date "2026-09-01T00:00:00Z"
                                           {:type :date :widget :date-input} nil)
          rendered (str widget)]
      (is (str/includes? rendered "2026-09-01"))
      (is (not (str/includes? rendered "T00:00:00Z"))))))

(deftest ^:unit datetime-input-step-matches-the-precision-test
  ;; A datetime-local defaults to step=60. Given a value with seconds the
  ;; browser flags a step mismatch and refuses to submit the form — so keeping
  ;; the seconds without widening the step would trade silent truncation for a
  ;; form that cannot be saved.
  (is (nil? (ui/datetime-input-step "2026-09-01T06:12")) "minute precision keeps the default")
  (is (= "1" (ui/datetime-input-step "2026-09-01T06:12:50")))
  (is (= "0.001" (ui/datetime-input-step "2026-09-01T06:12:50.123")))
  (is (nil? (ui/datetime-input-step nil))))

(deftest ^:unit datetime-widget-renders-seconds-with-a-matching-step-test
  ;; The helpers above are only half of it: the rendered <input> has to carry
  ;; both the seconds and the step, or the browser blocks the submit.
  (let [render (fn [v] (str (ui/render-field-widget :due-at v
                                                    {:type :instant :widget :datetime-input} nil)))]
    (testing "seconds are in the value and the step allows them"
      (let [html (render "2026-09-01T06:12:50Z")]
        (is (str/includes? html "2026-09-01T06:12:50"))
        (is (str/includes? html ":step \"1\""))))
    (testing "a value on the minute keeps the browser's default step"
      (let [html (render "2026-09-01T06:12:00Z")]
        (is (str/includes? html "2026-09-01T06:12"))
        (is (not (str/includes? html ":step")))))))

(defn- in-zone
  "Run `f` with the JVM default zone set to `zone-id`, restoring it after.
   java.sql.Timestamp reads and writes wall time through the default zone, so
   that is the zone a driver's Timestamp is built in."
  [zone-id f]
  (let [original (java.util.TimeZone/getDefault)]
    (try
      (java.util.TimeZone/setDefault (java.util.TimeZone/getTimeZone ^String zone-id))
      (f)
      (finally (java.util.TimeZone/setDefault original)))))

(deftest ^:unit zone-less-sql-timestamps-keep-their-wall-time-test
  ;; A TIMESTAMP WITHOUT TIME ZONE column comes back as java.sql.Timestamp
  ;; holding the stored wall time. Converting it to an instant goes through
  ;; the JVM zone, and the form then rendered that instant at UTC: on an
  ;; Amsterdam server a stored 12:00 showed as 10:00, and saving any other
  ;; field wrote 10:00 back. The date input moved 00:30 to the previous day.
  (doseq [zone ["Europe/Amsterdam" "America/New_York" "UTC"]]
    (in-zone zone
             (fn []
               (testing (str "JVM zone " zone)
                 (is (= "2026-09-01T12:00:50"
                        (ui/format-for-datetime-input (java.sql.Timestamp/valueOf "2026-09-01 12:00:50")
                                                      (java.time.ZoneId/systemDefault) (java.time.ZoneId/systemDefault))))
                 (is (= "2026-09-01"
                        (ui/format-for-date-input (java.sql.Timestamp/valueOf "2026-09-01 00:30:00")))))))))

(deftest ^:unit a-rejected-value-is-shown-as-it-was-typed-test
  ;; A 422 re-render keeps what the user submitted, but a date, datetime or
  ;; number input cannot hold arbitrary text: the date widget showed the
  ;; rejected `1990-05-17T10:00` as `1990-05-17`, and a number input showed a
  ;; rejected `forty` as empty. Submitting again then saved a value the user
  ;; never typed. With a field error, the raw value is shown as text.
  (let [render (fn [field v cfg errors] (str (ui/render-field-widget field v cfg errors)))]
    (testing "a rejected date keeps its time part on screen"
      (let [html (render :birthday "1990-05-17T10:00" {:type :date :widget :date-input} ["must be a date"])]
        (is (str/includes? html "1990-05-17T10:00"))
        (is (not (str/includes? html "\"date\"")))))
    (testing "a rejected number keeps its text on screen"
      (let [html (render :age "forty" {:type :int :widget :number-input} ["must be an integer"])]
        (is (str/includes? html "forty"))
        (is (not (str/includes? html "\"number\"")))))
    (testing "without an error the widgets are unchanged"
      (is (str/includes? (render :birthday "1990-05-17" {:type :date :widget :date-input} nil) "\"date\""))
      (is (str/includes? (render :age 41 {:type :int :widget :number-input} nil) "\"number\"")))))

(def ^:private ams (java.time.ZoneId/of "Europe/Amsterdam"))
(def ^:private nyc (java.time.ZoneId/of "America/New_York"))
(def ^:private tokyo (java.time.ZoneId/of "Asia/Tokyo"))

(deftest ^:unit datetime-input-shows-the-instant-in-the-input-zone-test
  ;; BOU-523: an :instant is shown as wall time in the zone the form is also
  ;; parsed back in — the client's, else the configured one — never silently
  ;; UTC. The true instant below is 10:00:50Z.
  (testing "values carrying a zone or offset"
    (is (= "2026-09-01T06:00:50" (ui/format-for-datetime-input "2026-09-01T10:00:50Z" nyc ams)))
    (is (= "2026-09-01T12:00:50" (ui/format-for-datetime-input "2026-09-01T12:00:50+02:00" ams ams)))
    (is (= "2026-09-01T19:00:50"
           (ui/format-for-datetime-input (java.time.OffsetDateTime/parse "2026-09-01T10:00:50Z") tokyo ams))))
  (testing "a zone-less value is read in the server zone, as the database reads it"
    (is (= "2026-09-01T06:00:50" (ui/format-for-datetime-input "2026-09-01 12:00:50" nyc ams)))
    (is (= "2026-09-01T06:00:50"
           (ui/format-for-datetime-input (java.time.LocalDateTime/parse "2026-09-01T12:00:50") nyc ams)))))

(deftest ^:unit parse-datetime-input-writes-the-instant-with-the-server-offset-test
  (testing "wall time in the input zone becomes the instant, carrying the server's offset"
    (is (= "2026-09-01T12:00:50.000+02:00" (ui/parse-datetime-input "2026-09-01T06:00:50" nyc ams)))
    (is (= "2026-09-01T10:00:50.000+00:00" (ui/parse-datetime-input "2026-09-01T12:00:50" ams utc))))
  (testing "a value that names its own zone is taken exactly, whatever the input zone"
    (is (= "2026-09-01T12:00:50.000+02:00" (ui/parse-datetime-input "2026-09-01T10:00:50Z" nyc ams)))
    (is (= "2026-09-01T12:00:50.000+02:00" (ui/parse-datetime-input "2026-09-01T15:00:50+05:00" nyc ams))))
  (testing "not a date-time"
    (is (nil? (ui/parse-datetime-input "tomorrow" ams ams)))
    (is (nil? (ui/parse-datetime-input "" ams ams)))))

(deftest ^:unit a-repeated-local-time-is-disambiguated-by-its-offset-test
  (testing "the offset a value renders with"
    (is (= "-05:00" (ui/datetime-input-offset "2026-11-01T06:30:00Z" nyc utc)))
    (is (= "-04:00" (ui/datetime-input-offset "2026-11-01T05:30:00Z" nyc utc))))
  (testing "01:30 in New York on 2026-11-01 happens twice; the offset picks one"
    (is (= "2026-11-01T06:30:00.000+00:00" (ui/parse-datetime-input "2026-11-01T01:30" nyc utc "-05:00")))
    (is (= "2026-11-01T05:30:00.000+00:00" (ui/parse-datetime-input "2026-11-01T01:30" nyc utc "-04:00"))))
  (testing "outside an overlap the offset changes nothing, and a bad one is ignored"
    (is (= "2026-09-01T10:00:50.000+00:00" (ui/parse-datetime-input "2026-09-01T12:00:50" ams utc "-05:00")))
    (is (= "2026-09-01T10:00:50.000+00:00" (ui/parse-datetime-input "2026-09-01T12:00:50" ams utc "nonsense")))))

(deftest ^:unit rendering-and-parsing-in-one-zone-round-trip-test
  ;; The invariant BOU-519 broke: render a stored value, submit it untouched,
  ;; and the stored instant must not move — for any client and server zone.
  ;;
  ;; The last four are the two occurrences of a repeated local time when the
  ;; clocks go back — 01:30 twice in New York, 02:30 twice in Amsterdam. With
  ;; only the wall time the later one was saved as the earlier; the form now
  ;; carries the offset it rendered with.
  (doseq [input [ams nyc tokyo utc]
          server [ams utc nyc]
          stored ["2026-09-01T10:00:50Z" "2026-03-29T01:30:00Z" "2026-12-31T23:59:59.250Z"
                  "2026-11-01T05:30:00Z" "2026-11-01T06:30:00Z"
                  "2026-10-25T00:30:00Z" "2026-10-25T01:30:00Z"]]
    (let [shown   (ui/format-for-datetime-input stored input server)
          offset  (ui/datetime-input-offset stored input server)
          written (ui/parse-datetime-input shown input server offset)]
      (is (= (java.time.Instant/parse stored)
             (.toInstant (java.time.OffsetDateTime/parse written)))
          (str stored " via " input " / server " server)))))

(deftest ^:unit inline-datetime-formats-stored-strings-and-shows-rejected-ones-raw-test
  ;; SQLite returns instants as strings. The inline form passed any string
  ;; through unformatted, so `…Z` reached a datetime-local, which drops it and
  ;; shows empty. Only a value the user just submitted is shown as typed.
  (let [display {:zone-id nyc :server-zone-id utc}
        cfg     {:type :instant :widget :datetime-input}]
    (testing "a stored string is formatted into the browser's zone, with its offset"
      (let [html (str (ui/render-inline-edit-form :things 1 :due-at "2026-11-01T06:30:00Z" cfg display))]
        (is (str/includes? html "2026-11-01T01:30"))
        (is (str/includes? html "datetime-local"))
        (is (str/includes? html "__offset.due-at"))
        (is (str/includes? html "-05:00"))))
    (testing "a rejected value is shown exactly as it was typed"
      (let [html (str (ui/render-inline-edit-form-with-error :things 1 :due-at "next tuesday" cfg
                                                             ["must be a date and time"] display))]
        (is (str/includes? html "next tuesday"))
        (is (not (str/includes? html "datetime-local")))))))

(deftest ^:unit inline-error-form-keeps-the-submitted-offset-test
  ;; 01:30 happens twice in New York on 2026-11-01. When an inline edit of the
  ;; second one (-05:00) was refused, the error form dropped __offset, so
  ;; submitting it again unchanged picked the first occurrence, an hour early.
  (let [display {:zone-id nyc :server-zone-id utc :offsets {:due-at "-05:00"}}
        html    (str (ui/render-inline-edit-form-with-error
                      :things 1 :due-at "2026-11-01T01:30" {:type :instant :widget :datetime-input}
                      ["refused"] display))]
    (is (str/includes? html "2026-11-01T01:30") "the value as submitted")
    (is (str/includes? html "__offset.due-at"))
    (is (str/includes? html "-05:00"))
    (is (str/includes? html "__zone"))))

(defn- elements
  "Every hiccup element in `h`, as [tag attrs] with a tag-borne id folded in."
  [h]
  (for [n (tree-seq #(or (vector? %) (seq? %)) seq h)
        :when (and (vector? n) (keyword? (first n)))
        :let [attrs  (if (map? (second n)) (second n) {})
              tag-id (second (re-find #"#([^.#]+)" (name (first n))))]]
    [(first n) (cond-> attrs tag-id (assoc :id tag-id))]))

(defn- described-field
  "The control named `field-name` in `h`, and whether the element its
   aria-describedby names exists."
  [h field-name]
  (let [attrs   (map second (elements h))
        control (first (filter #(and (= field-name (:name %)) (not= "hidden" (:type %))) attrs))
        ids     (set (keep :id attrs))]
    {:aria-invalid  (:aria-invalid control)
     :described-by  (:aria-describedby control)
     :target-found? (contains? ids (:aria-describedby control))}))

(deftest ^:unit field-errors-tied-to-their-field-test
  ;; The error sat beneath the input with nothing linking the two, so a screen
  ;; reader never read it with the field (BOU-398).
  (doseq [widget [:text-input :email-input :select :textarea :checkbox :datetime-input]]
    (testing (str widget " with errors")
      (is (= {:aria-invalid "true" :described-by "due-at-error" :target-found? true}
             (described-field (ui/render-field-widget :due-at nil {:widget widget :options []}
                                                      ["is invalid"])
                              "due-at"))))
    (testing (str widget " without errors")
      (is (= {:aria-invalid nil :described-by nil :target-found? false}
             (described-field (ui/render-field-widget :due-at nil {:widget widget :options []} nil)
                              "due-at")))))

  (testing "inline edit: one error id per cell, since a table holds many"
    (let [cell (ui/render-inline-edit-form-with-error :things 7 :title "" {:widget :text-input}
                                                      ["is required"])
          {:keys [described-by] :as field} (described-field cell "title")]
      (is (= {:aria-invalid "true" :target-found? true}
             (select-keys field [:aria-invalid :target-found?])))
      (is (str/includes? (str described-by) "7"))))

  (testing "inline edit error ids: distinct per record, and safe as an id"
    (let [error-id (fn [record-id]
                     (:described-by (described-field
                                     (ui/render-inline-edit-form-with-error
                                      :things record-id :title "" {:widget :text-input} ["is required"])
                                     "title")))]
      (is (not= (error-id 7) (error-id 8)))
      (is (re-matches #"[A-Za-z0-9_-]+" (error-id "a b\"c/d")))))

  (testing "inline edit of a rejected date"
    (let [cell (ui/render-inline-edit-form-with-error :things 7 :due-at "next tuesday"
                                                      {:type :instant :widget :datetime-input}
                                                      ["must be a date and time"])]
      (is (:target-found? (described-field cell "due-at"))))))

(deftest ^:unit epoch-millis-render-like-iso-text-test
  ;; SQLite keeps what a seed wrote through JDBC as epoch millis and what the
  ;; admin wrote as ISO text; both have to read as the same timestamp (BOU-563).
  (let [iso    "2026-09-01T09:00:00Z"
        millis (.toEpochMilli (Instant/parse iso))
        cfg    {:type :instant}]
    (testing "in a list cell"
      (is (= (ui/render-field-value :created-at iso cfg)
             (ui/render-field-value :created-at millis cfg)
             (ui/render-field-value :created-at (str millis) cfg))))
    (testing "in a datetime input"
      (is (= "2026-09-01T09:00" (ui/format-for-datetime-input millis utc utc))))))

(deftest ^:unit detail-tabs-link-the-records-other-pages
  (let [config (assoc sample-entity-config :detail-tabs [{:label "Rights" :href "/web/users/{id}/rights"}])
        id     (:id sample-record)
        links  #(->> (tree-seq coll? seq %) (filter map?) (keep :href) set)]
    (testing "an edit page: the form is the active tab, then each one with the record's id"
      (let [page (ui/entity-detail-page :users config sample-record nil sample-permissions nil)]
        (is (contains? (links page) (str "/web/users/" id "/rights")))
        (is (contains? (links page) (str "/web/admin/users/" id)))))
    (testing "a create form has no record, so no tabs"
      (is (not-any? #(str/includes? (str %) "/rights")
                    (links (ui/entity-detail-page :users config nil nil sample-permissions nil)))))))

(deftest ^:unit markdown-widget-test
  (let [nodes   #(tree-seq coll? seq %)
        area-of (fn [widget] (some #(when (and (vector? %) (= :textarea (first %))) %) (nodes widget)))]
    (testing "a textarea marked data-markdown, full width, its value as written"
      (let [widget (ui/render-field-widget :body "**Hallo**" {:widget :markdown :label "Body"} nil)
            area   (area-of widget)]
        (is (= "true" (get-in area [1 :data-markdown])))
        (is (= "body" (get-in area [1 :name])))
        (is (some #{"**Hallo**"} area))
        (is (str/includes? (str (second widget)) "full-width"))))
    (testing "with the app's editor script when the field names one"
      (let [widget (ui/render-field-widget :body "" {:widget :markdown :label "Body" :editor-script "/js/md.js"} nil)]
        (is (some #(and (map? %) (= "/js/md.js" (:src %)) (:defer %)) (nodes widget)))))
    (testing "without one, a plain textarea and no script"
      (let [widget (ui/render-field-widget :body "" {:widget :markdown :label "Body"} nil)]
        (is (not-any? #(and (vector? %) (= :script (first %))) (nodes widget)))))))

(deftest ^:unit a-config-error-page-keeps-a-marker-label-for-rendering
  (let [page (ui/create-config-error :notes {:label [:t :notes/title]
                                             :create-config-errors [{:kind :split-table}]})]
    (is (some #(= [:t :notes/title] %) (tree-seq coll? seq page))
        "the marker, not the entity name, reaches the renderer")))

(deftest ^:unit inline-editing-a-json-cell-shows-json-test
  ;; Read back as data, a :json value is edited as JSON text (BOU-1169)
  (let [cfg      {:type :json :widget :textarea}
        holds?   #(some #{"{\"a\":1}"} (tree-seq coll? seq %))]
    (is (holds? (ui/render-inline-edit-form :accounts 1 :settings {"a" 1} cfg)))
    (is (holds? (ui/render-inline-edit-form-with-error :accounts 1 :settings {"a" 1} cfg ["bad"])))))

(deftest ^:unit json-object-and-records-cells-are-edited-on-the-form-test
  (let [cfg      {:primary-key :id
                  :fields      {:address  {:type :json :object [{:name :street}]}
                                :ids      {:type :json :records [{:name :value}]}
                                :settings {:type :json}}}
        inline?  (fn [f] (some? (get-in (list/entity-cell :accounts {:id 1} cfg {:can-edit true} nil
                                                          (first (cells/columns cfg [f])) nil)
                                        [1 :hx-get])))]
    (is (not (inline? :address)))
    (is (not (inline? :ids)))
    (is (inline? :settings))))

(deftest ^:unit a-list-reloads-on-its-named-document-event
  ;; BOU-1197: keeping its search, sort, filters and page
  (let [attrs #(second (ui/entity-table :users [] % {:page 2 :page-size 20 :sort :name :search "ann"} 0
                                        sample-permissions {:role {:op :eq :value "admin"}}))
        on    (attrs (assoc sample-entity-config :refresh-on "monitoring:refresh"))]
    (is (= "entityCreated from:body, entityUpdated from:body, entityDeleted from:body, monitoring:refresh from:document"
           (:hx-trigger on)))
    (is (every? #(str/includes? (:hx-get on) %) ["page=2" "search=ann" "sort=name" "role" "admin"]))
    (is (not (str/includes? (:hx-trigger (attrs sample-entity-config)) "document")))))

(deftest ^:unit the-list-shows-every-key-and-a-new-button-from-shared-ui
  (let [page #(str (ui/entity-list-page :users [sample-record] sample-entity-config {:page 1 :page-size 20} 1 % {}))
        kbd  [:common/kbd-search :common/kbd-move :common/kbd-page :common/kbd-select :common/kbd-filter :common/kbd-view
              :common/kbd-open :common/kbd-edit :common/kbd-inline :common/kbd-saved-filter :common/kbd-close
              ;; shown while typing has the keys off (BOU-1206)
              :common/kbd-paused]]
    (is (= (map str kbd) (re-seq #":common/kbd-[a-z-]+" (page sample-permissions)))
        "the keys keyboard.js handles on an admin list, in order, then the Esc hint")
    (is (str/includes? (page sample-permissions) "[:a.button.primary {:class \"gap-2\", :href \"/web/admin/users/new\"}"))
    (is (str/includes? (page sample-permissions) "[:t :admin/button-new {:entity "))
    (is (not (str/includes? (page (assoc sample-permissions :can-create false)) "/web/admin/users/new"))
        "no create right, no button")
    (testing "each label is translated"
      (doseq [locale ["en" "nl"]
              :let [catalogue (edn/read-string (slurp (io/resource (str "wagoe/i18n/translations/" locale ".edn"))))]
              k kbd]
        (is (not (str/blank? (get catalogue k))) (str locale " " k))))))
