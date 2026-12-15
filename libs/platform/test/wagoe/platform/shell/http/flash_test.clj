(ns wagoe.platform.shell.http.flash-test
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.platform.shell.http.flash :as flash]))

(defn- with-cookie [value]
  {:cookies {flash/cookie-name {:value value}}})

(def ^:private echo (flash/wrap-flash (fn [req] {:status 200 :body (:flash req)})))

(deftest ^:unit response-flash-becomes-a-cookie
  (let [response ((flash/wrap-flash (fn [_] {:status 303 :flash {:success "Saved"}})) {})]
    (is (not (contains? response :flash)))
    (is (= (pr-str {:success "Saved"}) (get-in response [:cookies flash/cookie-name :value])))
    (is (true? (get-in response [:cookies flash/cookie-name :http-only])))))

(deftest ^:unit cookie-becomes-request-flash-and-is-cleared
  (let [response (echo (with-cookie (pr-str {:type :success :message "Welcome"})))]
    (is (= {:type :success :message "Welcome"} (:body response)))
    (is (= 0 (get-in response [:cookies flash/cookie-name :max-age])))))

(deftest ^:unit a-new-flash-replaces-the-one-read
  (let [handler  (flash/wrap-flash (fn [_] {:status 303 :flash {:success :user/group-saved}}))
        response (handler (with-cookie (pr-str {:success "old"})))]
    (is (= (pr-str {:success :user/group-saved})
           (get-in response [:cookies flash/cookie-name :value])))))

(deftest ^:unit a-redirect-passes-the-flash-on
  (let [redirect (flash/wrap-flash (fn [_] {:status 302 :headers {"Location" "/landing"}}))]
    (is (nil? (:cookies (redirect (with-cookie (pr-str {:success "Welcome"})))))
        "a redirect without a flash leaves the cookie for the page it lands on")))

(deftest ^:unit an-empty-flash-is-no-flash
  (is (nil? (:cookies ((flash/wrap-flash (fn [_] {:status 303 :flash {}})) {})))))

(deftest ^:unit only-a-flash-shape-is-read
  (testing "markup, unknown keys and unreadable values are dropped"
    (doseq [v [(pr-str {:success [:script "x"]})
               (pr-str {:mfa-backup-codes ["a"]})
               (pr-str {:type :success})
               (pr-str {:type :nope :message "x"})
               (pr-str {:message "x" :success "y"})
               (pr-str ["not" "a" "map"])
               "{:unclosed"
               "#=(java.lang.System/exit 0)"]]
      (is (nil? (:body (echo (with-cookie v)))) v))))

(deftest ^:unit a-flash-the-next-request-would-drop-is-not-written
  (let [handler (flash/wrap-flash (fn [_] {:status 303 :flash {:success [:t :x/y {:n 1}]}}))]
    (is (nil? (:cookies (handler {}))))))

(deftest ^:unit secure-follows-the-setting
  (let [set-flash (fn [_] {:status 303 :flash {:success "Saved"}})
        secure    (fn [opts] (get-in ((flash/wrap-flash set-flash opts) {}) [:cookies flash/cookie-name :secure]))]
    (is (true? (secure {})))
    (is (false? (secure {:secure? false})))))

(deftest ^:unit no-cookie-no-flash-no-set-cookie
  (let [response (echo {})]
    (is (nil? (:body response)))
    (is (nil? (:cookies response)))))

(deftest ^:unit an-htmx-redirect-with-a-flash-becomes-hx-redirect
  (let [saved   (flash/wrap-flash (fn [_] {:status 303 :headers {"Location" "/orders"}
                                           :flash {:success "Saved"}}))
        htmx    {:headers {"hx-request" "true"}}]
    (testing "htmx would follow the 303 and swap the page, losing the flash (BOU-1181)"
      (let [response (saved htmx)]
        (is (= 200 (:status response)))
        (is (= {"HX-Redirect" "/orders"} (:headers response)))
        (is (= (pr-str {:success "Saved"}) (get-in response [:cookies flash/cookie-name :value]))
            "the page HX-Redirect loads renders the flash from the cookie")))
    (testing "a new flash replaces the one the request brought, not cleared"
      (let [cookie (get-in (saved (merge htmx (with-cookie (pr-str {:info "old"}))))
                           [:cookies flash/cookie-name])]
        (is (= (pr-str {:success "Saved"}) (:value cookie)))
        (is (= 60 (:max-age cookie)))))
    (testing "a plain or boosted request keeps the 303"
      (is (= 303 (:status (saved {}))))
      (is (= 303 (:status (saved (assoc-in htmx [:headers "hx-boosted"] "true"))))))
    (testing "a redirect without a flash may name a fragment htmx swaps"
      (let [plain (flash/wrap-flash (fn [_] {:status 303 :headers {"Location" "/orders/table"}}))]
        (is (= 303 (:status (plain htmx))))))))

(deftest ^:unit ^:security only-a-local-redirect-becomes-hx-redirect
  (doseq [location ["javascript:alert(1)" "https://evil.test/" "//evil.test/"]]
    (let [handler  (flash/wrap-flash (fn [_] {:status 303 :headers {"Location" location}
                                              :flash {:success "Saved"}}))
          response (handler {:headers {"hx-request" "true"}})]
      (is (= 303 (:status response)) location)
      (is (nil? (get-in response [:headers "HX-Redirect"])) location))))
