(ns wagoe.webhooks.fetch
  "GET a URL a user gave, such as for a link preview, without letting it reach
   the network the application runs in.

   Each hop's host is checked as a webhook target is: a private address is
   refused, and the request connects only to the addresses that check approved,
   so DNS rebinding gets no second lookup. Redirects are followed by hand and
   checked the same way. One deadline covers every hop, DNS included, and at
   most `:max-bytes` of the final body is read."
  (:require [wagoe.core.utils.text :as text]
            [wagoe.webhooks.core.delivery :as delivery]
            [wagoe.webhooks.shell.http-transport :as http]
            [wagoe.webhooks.shell.ssrf :as ssrf])
  (:import (java.net URI)
           (org.apache.http.client.utils URIUtils)))

(def defaults
  {:timeout-ms         5000
   :connect-timeout-ms 3000
   :max-bytes          262144
   :max-redirects      5
   :headers            {"User-Agent" "Mozilla/5.0 (compatible; wagoe-fetch)"}})

(def ^:private credential-headers #{"authorization" "proxy-authorization" "cookie"})

(defn- redirect-target
  "`location` read against `url` (RFC 3986); \"\" when it is no URI, which the
   URL check refuses."
  [url location]
  (try (str (URIUtils/resolve (URI. url) ^String location)) (catch Exception _ "")))

(defn- origin [url]
  (let [u (URI. url)] [(.getScheme u) (delivery/url-host url) (.getPort u)]))

(defn- within
  "`resolve` bounded by `ms`: a name server that answers slowly is the user's
   to choose. Throws ex-info ::slow-dns when it runs out; the lookup's thread
   runs on until the OS resolver gives up."
  [resolve ms]
  (fn [host]
    (let [answer (try (deref (future (resolve host)) ms ::timeout)
                      ;; The lookup's own failure, so check-host sees UnknownHostException
                      (catch java.util.concurrent.ExecutionException e (throw (.getCause e))))]
      (if (= ::timeout answer)
        (throw (ex-info "DNS lookup ran out of time" {:type ::slow-dns}))
        answer))))

(defn- elapsed-ms [start] (quot (- (System/nanoTime) start) 1000000))

(defn get-url
  "GET `url` and follow redirects: `{:status :content-type :body :url}`, `:url`
   being the last one, or `{:error {:type :message}}` with `:type` one of
   `:invalid-url`, `:refused`, `:unresolvable`, `:too-many-redirects` or
   `:no-response`. A message can name the host and address: show users a
   generic error.

   Options, defaults in `defaults`: `:timeout-ms` (all hops and lookups
   together), `:connect-timeout-ms`, `:max-bytes`, `:max-redirects`,
   `:headers` (merged over a User-Agent; Authorization and Cookie are dropped
   once a redirect leaves the first origin), `:allowed-hosts` (hosts that may
   be private, on every hop, as for webhooks), `:ssl-context`, and `:resolve`
   (host -> addresses, for tests)."
  [url & [opts]]
  (let [{:keys [timeout-ms connect-timeout-ms max-bytes max-redirects
                allowed-hosts ssl-context resolve]} (merge defaults opts)
        headers (merge (:headers defaults) (:headers opts))
        sockets (http/sockets ssl-context)
        config  (http/request-config connect-timeout-ms timeout-ms)
        allowed {:allowed-hosts (set (map text/lower-case allowed-hosts))}
        start   (System/nanoTime)]
    (loop [url (str url) hops 0 first-origin nil]
      (if-let [problem (delivery/url-problem url {:require-https? false})]
        {:error {:type :invalid-url :message problem}}
        (let [first-origin (or first-origin (origin url))
              check   (try (ssrf/check-host url allowed (within (or resolve ssrf/system-resolve)
                                                                (max 1 (- timeout-ms (elapsed-ms start)))))
                           (catch clojure.lang.ExceptionInfo _
                             {:problem {:type :no-response :message "No answer within the deadline"}}))
              left    (- timeout-ms (elapsed-ms start))
              out     (if (= first-origin (origin url))
                        headers
                        (into {} (remove #(credential-headers (text/lower-case (key %)))) headers))
              resp    (cond
                        (:problem check) nil
                        (<= left 0)      {:error {:type :no-response :message "No answer within the deadline"}}
                        :else (try (http/get-once! sockets config (:addresses check) url out left max-bytes)
                                   (catch Exception e
                                     {:error {:type :no-response :message (.getName (class e))}})))
              {:keys [status location]} resp]
          (cond
            (:problem check) {:error (:problem check)}
            (:error resp)    resp
            (and (<= 300 status 399) location)
            (if (< hops max-redirects)
              (recur (redirect-target url location) (inc hops) first-origin)
              {:error {:type :too-many-redirects :message (str "More than " max-redirects " redirects")}})
            :else            (-> resp (dissoc :location) (assoc :url url))))))))
