(ns wagoe.realtime.shell.handlers.sse
  "Server-sent events for htmx: `sse-handler` streams, `push-fragment!` pushes.
   See the realtime guide for the route, page and push example."
  (:require [wagoe.realtime.ports :as ports]
            [wagoe.realtime.core.sse :as sse]
            [wagoe.realtime.shell.adapters.sse-adapter :as sse-adapter]
            [wagoe.realtime.shell.service :as service]
            [wagoe.i18n.shell.middleware :as i18n-middleware]
            [clojure.tools.logging :as log]
            [ring.core.protocols :as ring-protocols])
  (:import (clojure.lang Reflector)
           (java.io IOException OutputStream)
           (java.lang.reflect InvocationTargetException Method)
           (java.nio ByteBuffer)
           (java.nio.charset StandardCharsets)
           (java.util UUID)))

(defn push-fragment!
  "Render `fragment` (Hiccup or an HTML string) for every stream subscribed to
   `topic` and send it as SSE event `:event` (default \"message\", what
   `sse-swap=\"message\"` listens for). Elements carrying `:hx-swap-oob` swap
   by id, so one push can update several places. Goes over the bus, so other
   replicas' subscribers get it too; keep the fragment plain data."
  ([realtime-service topic fragment]
   (push-fragment! realtime-service topic fragment {}))
  ([realtime-service topic fragment {:keys [event]}]
   (ports/publish-to-topic realtime-service topic
                           {:type     :fragment
                            :event    event
                            :fragment fragment})))

(defn- write! [^OutputStream out ^String s]
  (.write out (.getBytes s StandardCharsets/UTF_8))
  (.flush out))

(defn- still-valid? [revalidate request]
  (or (nil? revalidate)
      (try (boolean (revalidate request))
           (catch Exception e
             (log/warn e "SSE revalidation threw; closing")
             false))))

(def ^:private probe-ms
  "How often a stream checks that its client is still there (BOU-1070)."
  1000)

(defn- call [target method & args]
  (Reflector/invokeInstanceMethod target method (object-array args)))

(defn- client-gone-probe
  "A non-blocking read of the client's side of the connection, true once it has
   closed, so its slot frees within a second, not at a heartbeat write one or
   two heartbeats later (BOU-1070). Jetty's HTTP/1 servlet output only, reached
   by reflection since realtime does not depend on Jetty; nil elsewhere. Under
   HTTP/2 the endpoint is shared, and a read would take other streams' frames."
  [out]
  (try
    (let [endpoint (-> out (call "getHttpChannel") (call "getEndPoint"))]
      (when (= "org.eclipse.jetty.server.internal.HttpConnection"
               (.getName (class (call endpoint "getConnection"))))
        (let [^Method fill (.getMethod (class endpoint) "fill" (into-array Class [ByteBuffer]))
              buffer       (ByteBuffer/allocate 64)]
          (fn []
            (try
              ;; Jetty fills an empty buffer in flush mode: position and limit 0.
              (.limit (.clear buffer) 0)
              (neg? (long (.invoke fill endpoint (object-array [buffer]))))
              ;; The read failed, a reset: gone. Any other failure is the probe's,
              ;; not the client's; the heartbeat write still notices a close.
              (catch InvocationTargetException _ true)
              (catch Exception _ false))))))
    (catch Exception _ nil)))

(defn- pump!
  "Write events until the client goes away, the connection closes, or the
   request stops passing `revalidate` (asked once per heartbeat interval).
   With a `gone?` probe it looks every `probe-ms` whether the client left, and
   writes a heartbeat only after `heartbeat-ms` without a write."
  [connection {:keys [heartbeat-ms revalidate gone?] :as opts} request out]
  (write! out sse/heartbeat)
  (let [every (min heartbeat-ms (:probe-ms opts probe-ms))
        wait  (if gone? every heartbeat-ms)]
    (loop [checked (System/currentTimeMillis)
           written checked
           probed  checked]
      (let [item   (sse-adapter/next-event connection wait)
            now    (System/currentTimeMillis)
            due?   (>= (- now checked) heartbeat-ms)
            probe? (and gone? (>= (- now probed) every))]
        (cond
          (sse-adapter/closed? item) nil

          (and probe? (gone?))
          (log/debug "SSE client closed the connection")

          (and due? (not (still-valid? revalidate request)))
          (log/info "SSE session no longer valid; closing")

          :else
          (let [text (or item (when (>= (- now written) heartbeat-ms) sse/heartbeat))]
            (when text (write! out text))
            (recur (if due? now checked) (if text now written) (if probe? now probed))))))))

(defn- stream!
  "Take a stream slot, register `connection`, and pump. The slot is taken here,
   not in the handler, so a response that is never written holds none. Over
   the cap the client is told to retry later."
  [realtime-service connection identity topics {:keys [heartbeat-ms revalidate owner per-user]}
   request ^OutputStream out]
  (try
    ;; Atomic, so a burst that passed the handler's per-user check retries later.
    (if-not (service/acquire-stream! realtime-service owner per-user)
      (do (log/warn "SSE stream limit reached")
          (write! out sse/retry-later))
      (try
        (let [cid (ports/connect-identified realtime-service connection identity topics)]
          (try
            (let [gone? (client-gone-probe out)]
              (when-not gone?
                (log/debug "No client-gone probe on this server; a closed client is noticed at the next heartbeat"))
              (pump! connection {:heartbeat-ms heartbeat-ms :revalidate revalidate :gone? gone?}
                     request out))
            (catch IOException _
              (log/debug "SSE client went away" {:connection-id cid}))
            (finally
              (ports/close connection)
              (ports/disconnect realtime-service cid))))
        (finally (service/release-stream! realtime-service owner per-user))))
    (catch IOException _ nil)
    (finally
      (try (.close out) (catch IOException _ nil)))))

(def ^:private error-status
  {:unauthorized 401 :forbidden 403 :validation-error 400})

(defn sse-handler
  "Ring handler that opens an SSE stream on the topics named by `?topic=`
   (repeatable). Needs a signed-in `:user`; every topic must pass
   `:authorize-topic`, and without one every topic is refused.

   Each open stream holds a server thread; the service caps them per node
   (`:max-streams`), and a stream over the cap is told to retry in 10 s.
   `:max-streams-per-user` caps one user's on the node too: one more is a 429,
   or, racing past that, told to retry. An admin viewing as a member counts as
   the admin (BOU-1089).

   Options:
     :authorize-topic (fn [request topic]) -> truthy to allow
     :revalidate      (fn [request]) -> truthy while the session is still good;
                      asked every heartbeat, the stream closes when it fails
     :heartbeat-ms    comment line interval, default 15000
     :queue-size      events buffered per client before it is dropped, default 256
     :max-topics      topics per stream, default 16
     :max-streams-per-user  open streams per user on this node; nil, the
                      default, caps only the node"
  [realtime-service & {:keys [authorize-topic heartbeat-ms queue-size max-topics revalidate
                              max-streams-per-user]
                       :or   {authorize-topic (constantly false)
                              heartbeat-ms    15000
                              max-topics      16}}]
  (when-not (satisfies? ports/IIdentifiedConnections realtime-service)
    (throw (ex-info "WGE-107: the realtime service does not implement IIdentifiedConnections"
                    {:type :configuration-error :wagoe/error-code "WGE-107" :missing ['connect-identified]})))
  (fn [request]
    (let [tenant   (sse/connection-tenant request)
          ;; Role messages reach only the roles held in that tenant (BOU-1010)
          identity (some-> (sse/user-identity (:user request))
                           (assoc :roles (sse/roles-in request tenant))
                           (cond-> tenant (assoc :tenant-id tenant)))
          decision (if identity
                     (sse/subscription-decision (sse/request-topics (:query-params request))
                                                #(authorize-topic request %)
                                                max-topics)
                     {:error {:type :unauthorized :message "Sign in required"}})]
      (cond
        (:error decision)
        (let [{:keys [type message]} (:error decision)]
          {:status  (error-status type 400)
           :headers {"Content-Type" "text/plain; charset=utf-8"}
           :body    message})

        (and max-streams-per-user
             (>= (service/user-streams realtime-service (sse/stream-owner request)) max-streams-per-user))
        {:status  429
         :headers {"Content-Type" "text/plain; charset=utf-8" "Retry-After" "10"}
         :body    "Too many open streams"}

        :else
        (let [connection (sse-adapter/create-sse-connection
                          (UUID/randomUUID)
                          (i18n-middleware/resolve-t-fn request)
                          :queue-size queue-size)
              opts       {:heartbeat-ms heartbeat-ms :revalidate revalidate
                          :owner (sse/stream-owner request) :per-user max-streams-per-user}]
          {:status  200
           :headers {"Content-Type"      "text/event-stream; charset=utf-8"
                     "Cache-Control"     "no-cache"
                     "X-Accel-Buffering" "no"}
           :body    (reify ring-protocols/StreamableResponseBody
                      (write-body-to-stream [_ _response out]
                        (stream! realtime-service connection identity (:ok decision)
                                 opts request out)))})))))
