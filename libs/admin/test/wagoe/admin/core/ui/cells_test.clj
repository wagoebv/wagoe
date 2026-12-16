(ns wagoe.admin.core.ui.cells-test
  "List cells by display role (ADR-040)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hiccup2.core :as h]
            [wagoe.admin.core.display :as display]
            [wagoe.admin.core.ui.base :as base]
            [wagoe.admin.core.ui.cells :as cells])
  (:import (java.time Instant ZoneId)
           (java.util Locale)))

(def ^:private now (Instant/parse "2026-10-10T10:00:00Z"))

(def ^:private display
  {:zone-id (ZoneId/of "Europe/Amsterdam") :server-zone-id (ZoneId/of "UTC") :locale Locale/ENGLISH})

(def ^:private entity-config
  {:primary-key   :id
   :fields        {:client-id {:type :uuid} :status {:type :enum}}
   :relationships {:belongs-to [{:field :client-id :entity :clients}]}
   :has-many      [{:entity :invoices :foreign-key :client_id :label "Invoices"}]})

(defn- render
  "The cell as an HTML string, `field-config` and the overview as given."
  [role field value & {:keys [field-config overview display href record]
                       :or   {display display}}]
  (str (h/html (cells/cell field (merge {:id "r1" field value} record)
                           {:role role :field-config field-config :entity-config entity-config
                            :relation (or (get (display/belongs-to-fields entity-config) field)
                                          (get (display/has-many-columns entity-config) field))
                            :display (assoc display :overview (merge {:now now} overview))
                            :href href}))))

(defn- t-keys
  "The translation keys a cell's hiccup asks for."
  [role field value & {:keys [field-config]}]
  (->> (cells/cell field {:id "r1" field value}
                   {:role role :field-config field-config :entity-config entity-config
                    :display (assoc display :overview {:now now})})
       (tree-seq sequential? seq)
       (keep #(when (and (vector? %) (= :t (first %))) (second %)))
       set))

(deftest ^:unit nil-renders-nothing
  (doseq [role [:title :relation :enum :money :number :percent :date :datetime
                :boolean :identifier :email :url :text]]
    (is (= "" (render role :x nil)) (name role))))

(deftest ^:unit each-role-renders-its-value
  (testing ":title links to the record when it may be opened"
    (is (= "<a href=\"/web/admin/orders/r1\">Acme</a>" (render :title :name "Acme" :href "/web/admin/orders/r1")))
    (is (= "Acme" (render :title :name "Acme"))))

  (testing ":relation shows the target's title, linked, and falls back to the id"
    (is (str/includes? (render :relation :client-id "c1" :overview {:titles {:client-id {"c1" "Veldhuis"}}})
                       "<a href=\"/web/admin/clients/c1\" title=\"c1\">Veldhuis</a>"))
    (is (str/includes? (render :relation :client-id "c1") "c-mono")))

  (testing ":count links to the filtered child list, and 0 is plain"
    (is (= (str "<a href=\"/web/admin/invoices?filters%5Bclient-id%5D%5Bop%5D=eq&amp;"
                "filters%5Bclient-id%5D%5Bvalue%5D=r1\">7</a>")
           (render :count :invoices nil :overview {:counts {:invoices {"r1" 7}}})))
    (is (= "<span class=\"c-zero\">0</span>" (render :count :invoices nil))))

  (testing ":enum shows the option's label in the value's tone"
    (let [fc   {:options [[:paid "Paid"] [:overdue "Overdue"]] :tones {:overdue :danger}}
          html (render :enum :status "overdue" :field-config fc)]
      (is (str/includes? html "Overdue"))
      (is (str/includes? html "tone-danger"))
      (is (str/includes? (render :enum :status "paid" :field-config fc) "tone-neutral")))
    (is (str/includes? (render :enum :status "on_hold") "On hold") "no option: humanized"))

  (testing ":money in the field's currency and the reader's locale"
    (is (= "€1,234.50" (render :money :amount 1234.5M :field-config {:currency "EUR"})))
    (is (str/includes? (render :money :amount "1234.5" :field-config {:currency "EUR"}
                               :display (assoc display :locale (Locale/forLanguageTag "nl-NL")))
                       "1.234,50"))
    (is (= "not-a-number" (render :money :amount "not-a-number"))))

  (testing ":number and :percent"
    (is (= "1,234.5" (render :number :n 1234.5M)))
    (is (= "21 %" (render :percent :vat-pct 21))))

  (testing ":boolean is a check mark, with text for screen readers"
    (is (str/includes? (render :boolean :paid true) "c-check"))
    (is (not (str/includes? (render :boolean :paid false) "c-check"))))

  (testing ":email and :url"
    (is (= "<a href=\"mailto:a@b.nl\">a@b.nl</a>" (render :email :email "a@b.nl")))
    (is (str/includes? (render :url :website "https://wagoe.org/docs") ">wagoe.org</a>")))

  (testing ":text keeps the full value in title"
    (is (= "<span title=\"A long note\">A long note</span>" (render :text :notes "A long note")))))

(deftest ^:unit a-url-that-is-not-http-is-never-a-link
  (let [html (render :url :website "javascript:alert(1)")]
    (is (not (str/includes? html "href")))
    (is (str/includes? html "javascript:alert(1)"))))

(deftest ^:unit dates-are-relative-with-the-absolute-value-in-title
  (testing ":date counts calendar days in the display zone"
    (is (contains? (t-keys :date :due "2026-10-10") :admin/relative-today))
    (is (contains? (t-keys :date :due "2026-10-15") :admin/relative-in-days))
    (is (str/includes? (render :date :due "2026-10-07") "title=\"2026-10-07\""))
    (is (str/includes? (render :date :due "2026-01-01") ">2026-01-01<") "beyond the horizon: the date"))

  (testing ":datetime"
    (is (contains? (t-keys :datetime :at "2026-10-10T09:59:30Z") :admin/relative-just-now))
    (is (contains? (t-keys :datetime :at "2026-10-10T09:15:00Z") :admin/relative-minutes-ago))
    (is (contains? (t-keys :datetime :at "2026-10-10T13:00:00Z") :admin/relative-in-hours))
    (is (contains? (t-keys :datetime :at "2026-10-08T09:00:00Z") :admin/relative-days-ago)))

  (testing "urgency tones a due date"
    (let [fc {:urgency {:warn-days 7}}]
      (is (str/includes? (render :date :due "2026-10-01" :field-config fc) "tone-danger"))
      (is (str/includes? (render :date :due "2026-10-14" :field-config fc) "tone-warning"))
      (is (not (str/includes? (render :date :due "2026-11-30" :field-config fc) "tone-")))
      (is (not (str/includes? (render :date :due "2026-10-01") "tone-")) "only with :urgency")
      (is (str/includes? (render :date :due "2026-10-01" :field-config {:urgency true}) "tone-danger")
          "true means a week's warning")))

  (testing "urgency ends when the record holds an :until value"
    (let [fc {:urgency {:until {:status [:paid]}}}]
      (is (not (str/includes? (render :date :due "2026-10-01" :field-config fc :record {:status "paid"}) "tone-")))
      (is (str/includes? (render :date :due "2026-10-01" :field-config fc :record {:status "sent"}) "tone-danger")))))

(deftest ^:unit page-totals-sum-what-is-a-number
  (is (= 30.50M (cells/page-total [{:a 10} {:a "20.50"} {:a nil} {:a "x"}] :a)))
  (is (nil? (cells/page-total [{:a nil}] :a))))

(deftest ^:unit a-workflow-state-is-a-current-state-badge
  ;; As the workflow pages show it, not an outline badge with the raw id.
  (let [html (str (h/html (base/workflow-state-link {:instance-id "i1" :state :on-hold})))]
    (is (str/includes? html "href=\"/web/admin/workflows/i1\""))
    (is (str/includes? html "c-badge tone-success"))
    (is (str/includes? html ">On hold<"))))

(deftest ^:unit a-file-cell-shows-its-size
  (is (= :file (display/display-role {:fields {:datasheet {:type :binary}}} :datasheet)))
  (is (str/includes? (render :file :datasheet 15) "file-size{:n 15}")))

(deftest ^:unit a-record-title-renders-as-its-list-cell-without-a-link
  (let [title (fn [field record & [overview]]
                (str (h/html (cells/record-title (assoc entity-config
                                                        :title-field field
                                                        :fields {:client-id {:type :uuid}
                                                                 :status    {:type :enum :options [[:sent "Sent"]]}
                                                                 :sent-at   {:type :instant}
                                                                 :name      {:type :string}})
                                                 (merge {:id "r1"} record)
                                                 (assoc display :overview (merge {:now now} overview))))))]
    (is (= "Acme" (title :name {:name "Acme"})))
    (testing "an instant reads as the list reads it, not as an ISO string"
      (is (not (str/includes? (title :sent-at {:sent-at (Instant/parse "2026-08-27T06:12:50.459979Z")}) "459979"))))
    (is (str/includes? (title :status {:status "sent"}) "Sent"))
    (testing "a relation: the target's title, else its id, never a link"
      (is (= "Veldhuis" (title :client-id {:client-id "c1"} {:titles {:client-id {"c1" "Veldhuis"}}})))
      (is (not (str/includes? (title :client-id {:client-id "c1"}) "<a"))))
    (testing "no title: the id"
      (is (= "r1" (title :name {}))))))

(deftest ^:unit an-enum-value-without-a-label-reads-as-words
  ;; BOU-1162: as shared-ui's fmt/code shows it on an app page
  (is (= "Net 30" (cells/enum-label {:type :enum} "net30")))
  (is (= "Paid" (cells/enum-label {:type :enum :options [[:paid "Paid"]]} :paid)) "a label still wins")
  (testing "in the cell the list, drawer and detail view render"
    (is (str/includes? (render :enum :terms "net30" :field-config {:type :enum}) "Net 30"))))

(deftest ^:unit a-list-of-plain-values-shows-as-its-items
  ;; BOU-1196: an array column's value
  (is (= [:span {:title "a, b"} "a, b"] (cells/cell :events {:events ["a" "b"]} {:role :text})))
  (is (= [:span {:title "[{\"a\":1}]"} "[{\"a\":1}]"] (cells/cell :events {:events [{:a 1}]} {:role :text})))
  (is (= [:span {:title "a"} "a"] (cells/cell :events {:events ["a" nil]} {:role :text})) "a NULL item is no item")
  (is (= [:span {:title ""} ""] (cells/cell :events {:events []} {:role :text})))
  (is (nil? (cells/cell :events {:events nil} {:role :text}))))
