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
  "The cookie names in the raw Cookie header, as sent. A segment without `=`
   is a nameless cookie's value, not a name."
  [header]
  (keep #(second (re-find #"^\s*([^=]*)=" %)) (str/split header #";")))

(def ^:private ring-cookie
  "ring.middleware.cookies' own pattern (ring-core 1.15), so this counts the
   pairs Ring reads, including any inside another cookie's value."
  (let [octet "[!#$%&'()*+\\-./0-9:<=>?@A-Z\\[\\]\\^_`a-z\\{\\|\\}~]"]
    (re-pattern (str "\\s*([!#$%&'*\\-+.0-9A-Z\\^_`a-z\\|~]+)=(\"" octet "*\"|" octet "*)\\s*[;,]?"))))

(defn value
  "The value of cookie `cookie-name`, or nil unless Ring reads it once from the
   Cookie header and it is sent once under that exact name. Ring reads
   `(__Host-session-token=x`, or `a=b __Host-session-token=x` (a value a sibling
   subdomain can set), as `__Host-session-token`, and a later pair wins (BOU-1137)."
  [request cookie-name]
  (let [header (get-in request [:headers "cookie"])
        once?  #(= 1 (count (filter #{cookie-name} %)))]
    (when (or (nil? header)
              (and (once? (map second (re-seq ring-cookie header)))
                   (once? (header-names header))))
      (get-in request [:cookies cookie-name :value]))))

(defn token
  "The session token in the request's cookie, or nil. Only the name its app
   uses: reading the other would let a sibling subdomain plant one."
  [request]
  (value request (request-cookie-name request)))
