(ns wagoe.platform.core.http.session-cookie-test
  (:require [clojure.test :refer [deftest is]]
            [wagoe.platform.core.http.session-cookie :as session-cookie]))

(deftest ^:unit the-name-follows-secure-cookies-and-fails-secure
  (is (= "__Host-session-token" (session-cookie/cookie-name true)))
  (is (= "__Host-session-token" (session-cookie/cookie-name nil)) "unset")
  (is (= "session-token" (session-cookie/cookie-name false))))

(deftest ^:unit ^:security only-the-apps-own-name-is-read
  ;; A sibling subdomain can set session-token, not __Host-session-token (BOU-1137).
  (let [cookies {"session-token" {:value "planted"} "__Host-session-token" {:value "mine"}}]
    (is (= "mine" (session-cookie/token {:cookies cookies})) "unmarked reads as secure")
    (is (nil? (session-cookie/token {:wagoe/secure-cookies? true
                                     :cookies {"session-token" {:value "planted"}}})))
    (is (= "planted" (session-cookie/token {:wagoe/secure-cookies? false :cookies cookies}))
        "over plain HTTP in development")))

(deftest ^:unit ^:security a-name-ring-reads-loosely-is-no-cookie
  ;; Ring parses "(__Host-session-token=x", which a sibling subdomain can set, as
  ;; __Host-session-token, and the later pair wins (BOU-1137).
  (let [req (fn [header] {:headers {"cookie" header}
                          :cookies {"__Host-session-token" {:value "parsed"}}})]
    (is (= "parsed" (session-cookie/token (req "a=1; __Host-session-token=mine"))) "the real one")
    (doseq [header ["(__Host-session-token=evil"
                    "__Host-session-token=mine; (__Host-session-token=evil"
                    "__Host-session-token=mine;  __Host-session-token=evil"
                    "__Host-session-token=mine; __Host-session-token=evil"
                    ;; Inside a value Ring stops at a space or comma
                    "__Host-session-token=mine; a=b __Host-session-token=evil"
                    "__Host-session-token=mine; a=b,__Host-session-token=evil"
                    "__Host-session-token=mine; a=b\"__Host-session-token=evil"
                    ;; A nameless cookie's value is sent bare
                    "__Host-session-token; a=b __Host-session-token=evil"]]
      (is (nil? (session-cookie/token (req header))) header))))

(deftest ^:unit a-longer-name-that-ends-in-it-is-another-cookie
  ;; __Host-csrf-session is not csrf-session: Ring reads both names whole.
  (is (= "x" (session-cookie/value {:headers {"cookie" "__Host-csrf-session=x; csrf-session=x"}
                                    :cookies {"csrf-session" {:value "x"}}}
                                   "csrf-session"))))

(deftest ^:unit ^:security the-pattern-is-rings-own
  ;; The count is only as good as the copy: a Ring upgrade that changes it shows here.
  (require 'ring.middleware.cookies)
  (is (= (str @(resolve 'ring.middleware.cookies/re-cookie))
         (str @#'session-cookie/ring-cookie))))
