(ns wagoe.admin.shell.http.support-test
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.admin.shell.http.support :as support]))

(def ^:private config
  {:fields {:age      {:type :int}
            :birthday {:type :date}
            :name     {:type :string}}})

(deftest ^:unit a-date-is-exactly-yyyy-mm-dd
  ;; BOU-519 decision: a :date is a calendar date, never a time part (BOU-521).
  (is (= {:birthday "1990-05-17"} (support/parse-form-params {"birthday" "1990-05-17"} config)))
  (is (= {:birthday "2024-02-29"} (support/parse-form-params {"birthday" "2024-02-29"} config))
      "a real leap day is a date")
  (doseq [bad ["1990-05-17T10:00" "1990-05-17 10:00:00" "1990-05-17T00:00:00Z" "17-05-1990"
               "2024-02-31" "2023-02-29" "2024-13-01" "2024-00-10"]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid date value"
                          (support/parse-form-params {"birthday" bad} config))
        bad)))

(deftest ^:unit checked-parsing-reports-every-bad-field-instead-of-throwing
  ;; The create and update handlers called parse-form-params outside their
  ;; error handling, so any value it could not read — an integer, a decimal, a
  ;; UUID, now a date — answered 500 instead of re-rendering the form.
  (let [[data errors] (support/parse-form-params-checked
                       {"age" "forty" "birthday" "1990-05-17T10:00" "name" "Ada"} config)]
    (testing "every bad field is reported, in the shape the form renders"
      (is (= #{:age :birthday} (set (keys errors))))
      (is (every? #(and (vector? %) (string? (first %))) (vals errors))))
    (testing "good fields are parsed, bad ones keep what the user typed"
      (is (= "Ada" (:name data)))
      (is (= "forty" (:age data)))
      (is (= "1990-05-17T10:00" (:birthday data)))))

  (testing "clean input gives no errors and the same data as parse-form-params"
    (let [params {"age" "41" "birthday" "1990-05-17"}]
      (is (= [(support/parse-form-params params config) {}]
             (support/parse-form-params-checked params config))))))

(deftest ^:unit an-unreadable-integer-is-an-error-not-a-null
  ;; parse-long answers nil for "forty", so the catch around it never fired
  ;; and the field was written as NULL — silently clearing the stored value.
  (is (= {:age 41} (support/parse-form-params {"age" "41"} config)))
  (doseq [bad ["forty" "12.5" "4 1"]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid integer value"
                          (support/parse-form-params {"age" bad} config))
        bad)))

(deftest ^:unit the-display-zone-is-the-browsers-then-the-configured-then-amsterdam
  ;; BOU-523 + BOU-519 decision: storage and the JVM stay UTC (BOU-431); the
  ;; zone people see is the browser's, else :time-zone, else Europe/Amsterdam.
  (let [zone   (fn [config headers] (str (:zone-id (support/display-options config {:headers headers}))))
        cookie {"cookie" "a=b; wagoe_tz=America%2FNew_York"}]
    (testing "the browser's zone wins"
      (is (= "America/New_York" (zone {:time-zone "Asia/Tokyo"} cookie))))
    (testing "then the configured zone"
      (is (= "Asia/Tokyo" (zone {:time-zone "Asia/Tokyo"} {}))))
    (testing "then Amsterdam — not the server's zone, which is UTC by design"
      (is (= "Europe/Amsterdam" (zone {} {}))))
    (testing "an unknown zone in the cookie is ignored, not trusted"
      (is (= "Europe/Amsterdam" (zone {} {"cookie" "wagoe_tz=Mars%2FOlympus"})))))
  (testing "the server zone is always the JVM's, whatever is displayed"
    (is (= (java.time.ZoneId/systemDefault)
           (:server-zone-id (support/display-options {:time-zone "Asia/Tokyo"} {:headers {}}))))))

(deftest ^:unit ^:security return-to-stays-inside-the-admin
  ;; BOU-553: the prefix check alone let control characters and backslashes
  ;; through to the redirect.
  (doseq [[return-to expected]
          [["/web/admin/\\evil.com"     nil]
           ["/web/admin/%5Cevil.com"   nil]
           ["/web/admin/x\ny"         nil]
           ["/web/admin/x\ty"         nil]
           ["//evil.com/web/admin/"    nil]
           ["https://evil.com/web/admin/" nil]
           [""                         nil]
           ["/web/admin/users?page=2"  "/web/admin/users?page=2"]
           ["/web/admin/users#top"     "/web/admin/users#top"]]]
    (is (= expected (support/safe-return-to {:query-params {"return_to" return-to}}))
        (pr-str return-to))))

(deftest ^:unit a-fragment-response-carries-oob-fragments
  (let [req {:i18n/t (fn ([k] (name k)) ([k _] (name k)) ([k _ _] (name k)))}]
    (testing "one fragment, as before"
      (let [resp (support/htmx-fragment-response req [:tr#row [:td "a"]])]
        (is (= "<tr id=\"row\"><td>a</td></tr>" (:body resp)))
        (is (= "entityListUpdated" (get-in resp [:headers "HX-Trigger"])))))
    (testing "row, badge and toast in one response"
      (is (= (str "<tr id=\"row\"><td>a</td></tr>"
                  "<span hx-swap-oob=\"true\" id=\"badge\">3</span>"
                  "<div hx-swap-oob=\"beforeend:#toasts\"><p>saved</p></div>")
             (:body (support/htmx-fragment-response
                     req
                     [:tr#row [:td "a"]]
                     [[:span#badge "3"]
                      [:div {:hx-swap-oob "beforeend:#toasts"} [:p [:t :saved]]]])))))))

(deftest ^:unit list-query-params
  (testing "table state, with dir as :sort-dir"
    (is (= {:sort :email :sort-dir :desc :page 2 :page-size 25 :search "ann"}
           (support/parse-query-params {"sort" "email" "dir" "desc" "page" "2"
                                        "page-size" "25" "search" "ann"})))
    (is (= {:sort :email :sort-dir :asc} (support/parse-query-params {"sort" "email"}))
        "a sort without a dir is ascending"))
  (testing "both filter formats, blank ones kept for the drawer"
    (is (= {:filters {:role {:op :eq :value "admin"}
                      :name {:op :contains :value ""}}}
           (support/parse-query-params {"role" "admin"
                                        "filters[name][op]" "contains"
                                        "filters[name][value]" ""}))))
  (testing "add_filter_field and remove_filter"
    (is (= {:filters {:role {:op :eq :value ""}}}
           (support/parse-query-params {"add_filter_field" "role"})))
    (is (= {} (support/parse-query-params {"role" "admin" "remove_filter" "role"}))))
  (testing "limit and offset"
    (is (= {:limit 5 :offset 10} (support/parse-query-params {"limit" "5" "offset" "10"})))))

(deftest ^:unit a-refusal-translates-a-marker-among-its-params
  (let [t   {:admin/delete-restricted "Cannot delete {entity}: {child} ({count}) still refer to it"
             :admin.users/title       "Users"}
        req {:i18n/t (fn
                       ([k] (t k (name k)))
                       ([k p] (reduce-kv (fn [s pk v] (.replace ^String s (str "{" (name pk) "}") (str v)))
                                         (t k (name k)) p)))}
        e   (ex-info "log line" {:type           :conflict
                                 :message-key    :admin/delete-restricted
                                 :message-params {:entity "Tenant" :count 1 :child [:t :admin.users/title]}})]
    (is (= "Cannot delete Tenant: Users (1) still refer to it" (support/refusal-message req e)))))

(deftest ^:unit translate-translates-a-marker-param-and-leaves-the-rest
  (let [req {:i18n/t (fn ([k] (str "<" (name k) ">"))
                       ([k p] (str (name k) " " (pr-str p))))}]
    (is (= "toast-deleted {:label \"<title>\", :n 2, :v [:a :b], :s \"x\"}"
           (support/translate req :admin/toast-deleted
                              {:label [:t :admin.users/title] :n 2 :v [:a :b] :s "x"})))
    (is (= "<toast-deleted>" (support/translate req :admin/toast-deleted nil)) "no params")))

(deftest ^:unit a-configured-default-starts-the-create-form
  ;; BOU-1171: :default-value only left a nil out of the INSERT
  (let [config {:entities {:accounts {:fields {:type   {:default-value "organisation"}
                                               :active {:default-value false}
                                               :name   {:label "Name"}}}}}]
    (is (= {:type "organisation" :active false} (support/configured-defaults config :accounts)))
    (is (= {} (support/configured-defaults config :other)))))
