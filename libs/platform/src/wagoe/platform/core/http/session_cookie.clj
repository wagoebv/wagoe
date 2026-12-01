(ns wagoe.platform.core.http.session-cookie
  "The session cookie's name. Under `:secure-cookies?` it is
   `__Host-session-token`: Secure, Path=/ and no Domain, so a sibling subdomain
   cannot set it and sign a browser in as someone else (BOU-1137). Without
   secure cookies, over plain HTTP in development, it is `session-token`.")

(def secure-name "__Host-session-token")
(def plain-name "session-token")

(defn cookie-name
  "The name for `secure-cookies?`; true unless it is false, so a missing setting
   fails secure."
  [secure-cookies?]
  (if (false? secure-cookies?) plain-name secure-name))

(defn request-cookie-name
  "The name the request's app uses. The router marks each request with
   `:wagoe/secure-cookies?`; one it did not mark reads as secure."
  [request]
  (cookie-name (:wagoe/secure-cookies? request)))

(defn token
  "The session token in the request's cookie, or nil. Only the name its app
   uses: reading the other would let a sibling subdomain plant one."
  [request]
  (get-in request [:cookies (request-cookie-name request) :value]))
