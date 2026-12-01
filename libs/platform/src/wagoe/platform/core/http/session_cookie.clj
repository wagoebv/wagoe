(ns wagoe.platform.core.http.session-cookie
  "The session cookie's name. Under `:secure-cookies?` it is
   `__Host-session-token`: Secure, Path=/ and no Domain, so a sibling subdomain
   cannot set it and sign a browser in as someone else (BOU-1137). Without
   secure cookies, over plain HTTP in development, it is `session-token`."
  (:require [clojure.string :as str]))

(def secure-name "__Host-session-token")
(def plain-name "session-token")

(defn cookie-name
  "The name for `secure-cookies?`; true unless it is false, so a missing setting
   fails secure."
  [secure-cookies?]
  (if (false? secure-cookies?) plain-name secure-name))

(defn mark
  "`request` marked with its app's `:secure-cookies?`, which every reader
   then follows. Only false is plain HTTP."
  [request secure-cookies?]
  (assoc request :wagoe/secure-cookies? (not (false? secure-cookies?))))

(defn request-cookie-name
  "The name the request's app uses. The router marks each request with
   `:wagoe/secure-cookies?`; one it did not mark reads as secure."
  [request]
  (cookie-name (:wagoe/secure-cookies? request)))

(defn- header-names
  "The cookie names in the raw Cookie header, as sent."
  [header]
  (map #(first (str/split (str/trim %) #"=" 2)) (str/split header #";")))

(defn- ring-reads-as
  "The name Ring's parser takes from a raw `name`: its trailing run of token
   characters, so `(__Host-session-token` reads as `__Host-session-token`."
  [name]
  (re-find #"[!#$%&'*+\-.0-9A-Z^_`a-z|~]+$" name))

(defn value
  "The value of cookie `cookie-name`, or nil unless the Cookie header sends it
   once, under that exact name. Ring reads `(__Host-session-token`, which a
   sibling subdomain can set, as `__Host-session-token`, and a later pair wins
   (BOU-1137)."
  [request cookie-name]
  (let [header (get-in request [:headers "cookie"])]
    (when (or (nil? header)
              (= [cookie-name] (filter #(= cookie-name (ring-reads-as %)) (header-names header))))
      (get-in request [:cookies cookie-name :value]))))

(defn token
  "The session token in the request's cookie, or nil. Only the name its app
   uses: reading the other would let a sibling subdomain plant one."
  [request]
  (value request (request-cookie-name request)))
