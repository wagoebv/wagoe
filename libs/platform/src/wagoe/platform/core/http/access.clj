(ns wagoe.platform.core.http.access
  "Who may reach a route, and what a refused caller is told.

   Every route requires a signed-in user unless its route data carries
   `:public true` (BOU-568). A refusal has the shape the user module's
   `require-authenticated` interceptor answers with, so a client sees one 401
   whichever layer refused it: the one error body of
   `wagoe.platform.core.http.errors` (BOU-586). No Content-Type: muuntaja encodes a map body
   only when none is set (ZZP-120). What needs no HTTP stack lives in
   `wagoe.core.http.access` (BOU-930)."
  (:require [clojure.string :as str]
            [wagoe.core.http.access :as core]
            [wagoe.core.utils.redirect :as redirect]))

(defn public?
  "Whether Reitit endpoint data opts out of authentication."
  [data]
  (true? (:public data)))

(defn correlation-id
  "See `wagoe.core.http.access/correlation-id`."
  [request fresh]
  (core/correlation-id request fresh))

(defn web-request?
  "Whether `request` is for a page under /web."
  [request]
  (let [uri (str (:uri request))]
    ;; Not /webhooks: a server calling one wants the error body
    (or (= "/web" uri) (str/starts-with? uri "/web/"))))

(defn htmx?
  "Whether htmx sent `request` for a fragment. A history restore asks for a
   whole page."
  [request]
  (let [headers (:headers request)]
    (and (= "true" (get headers "hx-request"))
         (not= "true" (get headers "hx-history-restore-request")))))

(def ^:private max-return-length
  "Sign-in keeps the page in a URL and, with OIDC or MFA enrolment, in a sealed
   cookie of at most 4 KB. Longer, and signing in itself fails."
  2000)

(defn- returnable
  "`path` when a browser can be sent back to it, without its query when that is
   too long or not fit to redirect to; nil when it leads off this site."
  [path]
  (let [fits? #(and (redirect/local-path? %) (<= (count %) max-return-length))]
    (->> [path (some-> path (str/replace #"\?.*$" ""))]
         (filter fits?)
         first)))

(defn- current-page
  "The path and query of the page htmx names in HX-Current-URL, nil when it
   names none on this site."
  [request]
  (returnable (some-> (get-in request [:headers "hx-current-url"])
                      (str/replace #"^[a-zA-Z][a-zA-Z0-9+.-]*://[^/]*" "")
                      (str/replace #"#.*$" ""))))

(defn- requested-page
  "The path `request` asked for, with its query on a GET: the browser returns
   with a GET, and another method's query was meant for that method."
  [{:keys [uri query-string request-method]}]
  (returnable (cond-> uri
                (and (= :get request-method) (seq query-string)) (str "?" query-string))))

(defn login-redirect
  "Sends a browser to the login form, which returns it here afterwards. An htmx
   request gets HX-Redirect and returns to the page it was made on: htmx would
   follow a 302 itself and swap the login page into its target. That answer is
   a 401, so an audit log counts it as refused, and is not stored: Back would
   show the empty body as the page. A boosted request swaps the whole body and
   takes the 302."
  [request]
  (let [login (fn [path]
                (cond-> "/web/login"
                  path (str "?return-to=" (java.net.URLEncoder/encode (str path) "UTF-8"))))]
    (if (and (htmx? request)
             (not= "true" (get-in request [:headers "hx-boosted"])))
      {:status  401
       :headers {"HX-Redirect" (login (current-page request)) "Cache-Control" "no-store"}
       :body    ""}
      {:status 302 :headers {"Location" (login (requested-page request))} :body ""})))

(defn unauthorized-response
  "401 for an API caller; a web page sends the browser to the login form,
   which returns it here afterwards."
  [message request correlation-id]
  (if (web-request? request)
    (login-redirect request)
    (core/refusal-response 401 "unauthorized" message correlation-id)))

(defn escape-html
  "`s` safe in HTML text or an attribute."
  [s]
  (str/escape (str s) {\& "&amp;" \< "&lt;" \> "&gt;" \" "&quot;" \' "&#39;"}))

(defn error-page-html
  "A bare error page, for an app that renders none of its own."
  [status message correlation-id]
  (str "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>" status
       "</title></head><body><main><h1>" status "</h1><p>" (escape-html message) "</p>"
       (when correlation-id
         (str "<p>Reference: <code>" (escape-html correlation-id) "</code></p>"))
       "<p><a href=\"/\">Home</a></p></main></body></html>"))

(defn refusal-response
  "See `wagoe.core.http.access/refusal-response`."
  [status error message correlation-id]
  (core/refusal-response status error message correlation-id))

(defn forbidden-response
  "See `wagoe.core.http.access/forbidden-response`."
  [message request correlation-id]
  (core/forbidden-response message request correlation-id))

(defn admin?
  "See `wagoe.core.http.access/admin?`."
  [request]
  (core/admin? request))

(defn platform-admin?
  "See `wagoe.core.http.access/platform-admin?`."
  [user]
  (core/platform-admin? user))

(defn same-id?
  "See `wagoe.core.http.access/same-id?`."
  [a b]
  (core/same-id? a b))

(defn in-tenant-scope?
  "See `wagoe.core.http.access/in-tenant-scope?`."
  [request]
  (core/in-tenant-scope? request))

(defn tenant-admin?
  "See `wagoe.core.http.access/tenant-admin?`."
  [request]
  (core/tenant-admin? request))
