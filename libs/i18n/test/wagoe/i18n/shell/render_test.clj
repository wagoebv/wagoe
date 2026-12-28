(ns wagoe.i18n.shell.render-test
  "Unit tests for Hiccup marker resolution and rendering."
  (:require [wagoe.i18n.shell.render :as sut]
            [clojure.tools.logging.test :as log-test]
            [clojure.test :refer [deftest is testing]]
            [hiccup.compiler :as compiler]
            [hiccup.util :as util]
            [hiccup2.core :as h]))

(def ^:private t-fn
  (fn
    ([key] (case key
             :user/sign-in "Sign in"
             :user/title   "Hello"
             :user/missing (str (namespace key) "/" (name key))
             (str (namespace key) "/" (name key))))
    ([key params] (case key
                    :user/greeting (str "Hello " (:name params))
                    (str (namespace key) "/" (name key))))
    ([key _params n] (case key
                       :user/items (if (= 1 n) "1 item" (str n " items"))
                       (str (namespace key) "/" (name key))))))

;; =============================================================================
;; resolve-markers
;; =============================================================================

(deftest ^:unit resolve-markers-simple-test
  (testing "resolves [:t :key] in child position"
    (let [result (sut/resolve-markers [:p [:t :user/sign-in]] t-fn)]
      (is (= [:p "Sign in"] result))))

  (testing "resolves [:t :key] as root node"
    (let [result (sut/resolve-markers [:t :user/title] t-fn)]
      (is (= "Hello" result))))

  (testing "resolves multiple markers in same element"
    (let [result (sut/resolve-markers [:div [:t :user/sign-in] " | " [:t :user/title]] t-fn)]
      (is (= [:div "Sign in" " | " "Hello"] result)))))

(deftest ^:unit resolve-markers-params-test
  (testing "resolves [:t :key params] with interpolation"
    (let [result (sut/resolve-markers [:t :user/greeting {:name "Alice"}] t-fn)]
      (is (= "Hello Alice" result)))))

(deftest ^:unit resolve-markers-plural-test
  (testing "resolves [:t :key params n] with plural"
    (let [result (sut/resolve-markers [:t :user/items {:n 5} 5] t-fn)]
      (is (= "5 items" result))))

  (testing "resolves [:t :key nil 1] with nil params and count"
    (let [result (sut/resolve-markers [:t :user/items nil 1] t-fn)]
      (is (= "1 item" result)))))

(deftest ^:unit resolve-markers-unknown-key-test
  (testing "unknown key passes through as string, no exception"
    (let [result (sut/resolve-markers [:t :user/missing] t-fn)]
      (is (= "user/missing" result)))))

(deftest ^:unit resolve-markers-nested-test
  (testing "resolves markers at arbitrary nesting depth"
    (let [result (sut/resolve-markers
                  [:div [:section [:p [:t :user/sign-in]]]]
                  t-fn)]
      (is (= [:div [:section [:p "Sign in"]]] result))))

  (testing "non-marker vectors are left untouched"
    (let [result (sut/resolve-markers [:div [:p "Static text"]] t-fn)]
      (is (= [:div [:p "Static text"]] result)))))

(deftest ^:unit dev-mode-test
  (testing "dev mode wraps resolved marker in [:span {:data-i18n ...}]"
    (let [result (sut/resolve-markers [:t :user/sign-in] t-fn {:dev? true})]
      (is (= [:span {:data-i18n ":user/sign-in"} "Sign in"] result))))

  (testing "dev mode is disabled by default"
    (let [result (sut/resolve-markers [:t :user/sign-in] t-fn)]
      (is (= "Sign in" result)))))

;; =============================================================================
;; render
;; =============================================================================

(deftest ^:unit render-test
  (testing "render returns HTML string"
    (let [html (sut/render [:div [:t :user/sign-in]] t-fn)]
      (is (string? html))
      (is (.contains html "Sign in"))))

  (testing "render passes through string input unchanged"
    (is (= "already-html" (sut/render "already-html" t-fn))))

  (testing "render resolves markers before converting to HTML"
    (let [html (sut/render [:p [:t :user/title]] t-fn)]
      (is (.contains html "<p>")
          "should contain p tag")
      (is (.contains html "Hello")
          "should contain translated content"))))

(deftype Price [amount]
  compiler/HtmlRenderer
  (render-html [_] (h/html [:b amount " <EUR>"])))

(deftest ^:unit ^:security render-gives-what-hiccup-gives
  (doseq [node [;; content or none, void or not
                [:div] [:div nil] [:div ""] [:div {}] [:div {} nil] [:div ()]
                [:br] [:br nil] [:input {:disabled true :value nil :checked false}] [:script {:src "/a.js"}]
                ;; tags
                [:div#id.a.b {:class "c"} "x"] [:p#a {:id "b"} "x"] [:.a "x"] [:p.a {:class [:b nil "c"]} "x"]
                ["p" "x"] ['p "x"] [:svg:path {:d "M0"}] [:ns/tag "x"]
                ;; attributes
                [:a {:href "/?a=1&b=\"2\"" "title" "it's <b>" :data-n 1/2 :x :kw :hx-vals "{\"a\":1}"} "x"]
                [:p {:style {:color "red" :top 1} :z 1 :a 2} "x"]
                [:a {:href (java.net.URI. "/x")} "x"]
                ;; content
                [:p "<script>alert('x')</script> & \"q\""] [:p :kw 'sym 1 2.5 1/3 true false nil \< #{"<"}]
                [:p (util/raw-string "<b>&</b>") (h/html [:i "<"])] [:p "a" {:not "attrs"}]
                [:ul (for [i (range 3)] [:li i])] [:p (list) (list nil) (map str "ab")] [:p [:b [:i [:u "deep"]]] "tail"]
                [:p (Price. 5)] [:ul (for [i [1 2]] (Price. i))]
                ;; not an element
                (Price. 5) nil 1 :kw () (list [:p "a"] "<" [:br]) {:a "<"} (util/raw-string "<b>")]]
    (is (= (str (h/html node)) (sut/render node nil)) (pr-str node)))
  (testing "a translation is escaped like any text"
    (let [t (constantly "<b onclick='x'>&")]
      (is (= "<p title=\"&lt;b onclick=&apos;x&apos;&gt;&amp;\">&lt;b onclick=&apos;x&apos;&gt;&amp;</p>"
             (sut/render [:p {:title [:t :a/x]} [:t :a/x]] t)))
      (is (= "<p><span data-i18n=\":a/x\">&lt;b onclick=&apos;x&apos;&gt;&amp;</span></p>"
             (sut/render [:p [:t :a/x]] t {:dev? true})))))
  (testing "Hiccup's own options still count"
    (binding [util/*html-mode* :html util/*base-url* "/app"]
      (let [node [:p {:hidden true} [:br] [:a {:href (java.net.URI. "/x")} "x"]]]
        (is (= "<p hidden><br><a href=\"/app/x\">x</a></p>" (sut/render node nil))))))
  (testing "unescaped strings when Hiccup is told so"
    (binding [util/*escape-strings?* false]
      (is (= "<p><b></p>" (sut/render [:p "<b>"] nil)))))
  (testing "a full page gets a doctype"
    (is (= "<!DOCTYPE html><html><body>x</body></html>" (sut/render [:html [:body "x"]] nil))))
  (testing "a tag that is none is refused"
    (is (thrown? IllegalArgumentException (sut/render [:div [nil "x"]] nil)))))

;; =============================================================================
;; No translation function
;; =============================================================================

(deftest ^:unit rendering-without-a-translation-function-names-the-key
  ;; `resolve-t-fn` answers nil when the request carries no catalogue, so every
  ;; caller that renders from a request has had to write the same three-arity
  ;; fallback by hand before calling in. Missing it is an NPE from inside a
  ;; walk, at the first marker somebody adds (BOU-484).
  (testing "a marker renders its key name rather than throwing"
    (is (= [:p "user/sign-in"] (sut/resolve-markers [:p [:t :user/sign-in]] nil)))
    (is (.contains (sut/render [:p [:t :user/sign-in]] nil) "user/sign-in")))

  (testing "markers with params and a count still render"
    (is (= [:p "user/greeting"] (sut/resolve-markers [:p [:t :user/greeting {:name "Alice"}]] nil)))
    (is (= [:p "user/items"] (sut/resolve-markers [:p [:t :user/items {:n 5} 5]] nil))))

  (testing "a tree with no markers is unaffected"
    (is (= [:div [:p "Static text"]] (sut/resolve-markers [:div [:p "Static text"]] nil)))))

(deftest ^:unit a-marker-without-a-catalogue-is-logged-once
  ;; BOU-1163: key names on every page, and nothing said so
  (let [warned @#'sut/warned-no-catalogue
        before @warned]
    (try
      (reset! warned false)
      (log-test/with-log
        (sut/resolve-markers [:p [:t :a/one] [:t :a/two]] nil)
        (sut/resolve-markers [:p [:t :a/three]] nil)
        (let [warns (filter #(= :warn (:level %)) (log-test/the-log))]
          (is (= 1 (count warns)))
          (is (re-find #"without a catalogue" (str (:message (first warns)))))))
      (testing "a catalogue, nothing logged"
        (reset! warned false)
        (log-test/with-log
          (sut/resolve-markers [:p [:t :a/one]] (fn [k & _] (name k)))
          (is (empty? (log-test/the-log)))))
      (finally (reset! warned before)))))
