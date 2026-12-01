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
