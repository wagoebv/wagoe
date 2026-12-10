(ns wagoe.webhooks.fetch
  "GET a URL a user gave, such as for a link preview, without letting it reach
   the network the application runs in.

   Each hop's host is checked as a webhook target is: a private address is
   refused, and the request connects only to the addresses that check approved,
   so DNS rebinding gets no second lookup. Redirects are followed by hand and
   checked the same way. One deadline covers every hop, and at most `:max-bytes`
   of the final body is read."
  (:require [wagoe.core.utils.text :as text]
            [wagoe.webhooks.shell.http-transport :as http]
            [wagoe.webhooks.shell.ssrf :as ssrf])
  (:import (java.net URI)))

(def defaults
  {:timeout-ms         5000
   :connect-timeout-ms 3000
   :max-bytes          262144
   :max-redirects      5})

(defn- scheme [url]
  (try (some-> (URI. (str url)) .getScheme text/lower-case) (catch Exception _ nil)))

(defn- redirect-target
  "`location` read against `url`; \"\" when it is no URI, which the scheme check refuses."
  [url location]
  (try (str (.resolve (URI. url) ^String location)) (catch Exception _ "")))

(defn get-url
  "GET `url` and follow redirects: `{:status :content-type :body :url}`, `:url`
   being the last one, or `{:error {:type :message}}` with `:type` one of
   `:invalid-url`, `:refused`, `:unresolvable`, `:too-many-redirects` or
   `:no-response`.

   Options, defaults in `defaults`: `:timeout-ms` (all hops together),
   `:connect-timeout-ms`, `:max-bytes`, `:max-redirects`, `:headers`,
   `:allowed-hosts` (hosts that may be private, as for webhooks),
   `:ssl-context`, and `:resolve` (host -> addresses, for tests)."
  [url & [opts]]
  (let [{:keys [timeout-ms connect-timeout-ms max-bytes max-redirects headers
                allowed-hosts ssl-context resolve]} (merge defaults opts)
        sockets (http/sockets ssl-context)
        config  (http/request-config connect-timeout-ms timeout-ms)
        allowed {:allowed-hosts (set (map text/lower-case allowed-hosts))}
        start   (System/nanoTime)]
    (loop [url (str url) hops 0]
      (let [left (- timeout-ms (quot (- (System/nanoTime) start) 1000000))]
        (cond
          (not (#{"http" "https"} (scheme url)))
          {:error {:type :invalid-url :message "Only an http or https URL can be fetched"}}

          (<= left 0)
          {:error {:type :no-response :message "No answer within the deadline"}}

          :else
          (let [{:keys [addresses problem]} (ssrf/check-host url allowed (or resolve ssrf/system-resolve))
                resp (when-not problem
                       (try (http/get-once! sockets config addresses url headers left max-bytes)
                            (catch Exception e
                              {:error {:type :no-response :message (.getName (class e))}})))
                {:keys [status location]} resp]
            (cond
              problem             {:error problem}
              (:error resp)       resp
              (and (<= 300 status 399) location)
              (if (< hops max-redirects)
                (recur (redirect-target url location) (inc hops))
                {:error {:type :too-many-redirects :message (str "More than " max-redirects " redirects")}})
              :else               (-> resp (dissoc :location) (assoc :url url)))))))))
