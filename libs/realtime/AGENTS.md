# Realtime Library - Development Guide

> For general conventions, testing commands, and architecture patterns, see the [root AGENTS.md](../../AGENTS.md).

## Purpose

WebSocket-based real-time communication with JWT authentication, message routing, and topic-based pub/sub. Supports point-to-point, role-based, broadcast, and connection-specific messaging.

## Key Namespaces

| Namespace | Purpose |
|-----------|---------|
| `wagoe.realtime.core.connection` | Pure: connection records, authorization, filtering |
| `wagoe.realtime.core.message` | Pure: message creation, routing logic (4 types) |
| `wagoe.realtime.core.auth` | Pure: JWT extraction, claims validation, permission checks |
| `wagoe.realtime.core.pubsub` | Pure: topic subscription management |
| `wagoe.realtime.ports` | Protocols: IRealtimeService, IIdentifiedConnections, IConnectionRegistry, IWebSocketConnection, IJWTVerifier, IPubSubManager, IMessageBus |
| `wagoe.realtime.schema` | Malli schemas: Connection, Message, JWT Claims, Topic |
| `wagoe.realtime.shell.service` | Service orchestrating core + adapters |
| `wagoe.realtime.shell.connection-registry` | In-memory registry (atom-backed) |
| `wagoe.realtime.shell.pubsub-manager` | Atom-backed pub/sub state management |
| `wagoe.realtime.shell.handlers.ring-websocket` | `websocket-handler`, the Ring WebSocket upgrade handler |
| `wagoe.realtime.shell.adapters.websocket-adapter` | Ring/Jetty WebSocket adapter + TestWebSocketAdapter |
| `wagoe.realtime.shell.bus.in-memory`, `shell.bus.redis` | `IMessageBus`: in-process, or Redis pub/sub relay |
| `wagoe.realtime.shell.adapters.redis-pubsub` | `IPubSubManager` with topic sets in Redis |
| `wagoe.realtime.shell.adapters.jwt-adapter` | TestJWTAdapter only — the application supplies the real IJWTVerifier |
| `wagoe.realtime.core.sse` | Pure: SSE wire format, session user → identity, topic decision |
| `wagoe.realtime.shell.handlers.sse` | SSE stream handler + `push-fragment!` for htmx |
| `wagoe.realtime.shell.adapters.sse-adapter` | SSE connection: queues rendered events for the stream |

## Message Routing Types

| Type | Target | Example |
|------|--------|---------|
| `:broadcast` | All connections, of the sender's tenant when it has one | System announcement |
| `:user` | Specific user-id | Direct message |
| `:role` | Users with specific role, of the sender's tenant when it has one | Admin notification |
| `:connection` | Specific connection-id | Job progress update |
| `:topic` | Subscribers of a topic, of the sender's tenant when it has one | `order:123` updates |

The sender's tenant is the tenant bound on the sending thread, else the
message's `:tenant-id`, so a tenant's request cannot name another; a message
with neither reaches every tenant. A connection's is the identity's
`:tenant-id`, which a WebSocket gets only when the `IJWTVerifier` returns it
(BOU-947, BOU-986). Its `:roles` are those held in that tenant: an SSE stream
takes them from `sse/roles-in`, and a verifier returning `:tenant-id` must
return the roles held there, not the user's own elsewhere (BOU-1010).

## Connection Lifecycle

1. Client connects with JWT: `ws://host/ws?token=<jwt>`
2. Behind the Wagoe platform the `/ws` route is not `:public`: the user module
   reads `?token=` on a WebSocket upgrade (only there), and a missing or bad
   token is a 401 before the upgrade (BOU-568). A browser's session cookie works
   too. A custom `:token-param` is not read by the platform.
3. Server verifies JWT via `IJWTVerifier` adapter
4. Connection record created, registered in connection registry
5. `:on-open` callback invoked (if provided) with the `connection-id`
6. Client can send/receive messages
7. On disconnect: cleanup registry + unsubscribe from all pub/sub topics

## WebSocket Handler Options

The `websocket-handler` accepts keyword options:

```clojure
(require '[wagoe.realtime.shell.handlers.ring-websocket :as ws-handler])

(ws-handler/websocket-handler realtime-service
  :token-param "token"        ;; query param name for JWT (default "token")
  :on-message  (fn [ws msg]   ;; client→server message handler
                 (handle-incoming ws msg))
  :on-open     (fn [conn-id]  ;; called after successful connect + JWT auth
                 (subscribe-to-user-topics! pubsub conn-id)))
```

The `:on-open` callback runs after a successful `realtime-ports/connect`. Use it to subscribe the new connection to topics based on the authenticated user's roles. Exceptions are logged and swallowed — they do not abort the connection.

## Topic-Based Pub/Sub

```clojure
;; Subscribe connection to topic
(ports/subscribe-to-topic pubsub-mgr conn-id "order:123")

;; Publish to all subscribers of a topic
(ports/publish-to-topic service "order:123" {:type :order-updated :payload {...}})

;; Unsubscribe (automatic on disconnect)
(ports/unsubscribe-from-topic pubsub-mgr conn-id "order:123")
```

## Server-sent events (htmx)

`sse-handler` opens a stream on `?topic=` (repeatable) for the signed-in
session user; `push-fragment!` renders Hiccup per subscriber (their locale)
and sends it as an SSE event, over the bus, so any replica can push.

```clojure
["/orders/events" {:get {:handler (sse/sse-handler svc :authorize-topic (fn [req topic] ...))}}]
[:div {:hx-ext "sse" :sse-connect "/web/orders/events?topic=order:1"}
 [:tbody#rows {:sse-swap "message" :hx-swap "beforeend"}]]
(sse/push-fragment! svc "order:1" [:tr [:td "Shipped"]])            ; event "message"
(sse/push-fragment! svc "order:1" [:span#badge "4"] {:event "badge"})
```

- No `:authorize-topic` means every topic is refused (403). No `:user` is 401.
- The stream connection registers like a WebSocket (`connect-identified`), so
  user/role/broadcast sends reach it too, as JSON named by `:type`.
- Each stream holds one Jetty thread (sync Ring). The service caps them per
  node (`:max-streams` on `:wagoe/realtime`, default 32; the pool is 50, and
  boot refuses a cap leaving under 16 threads, WGE-109, BOU-1069); the
  slot is taken inside the body, and over the cap the client gets `retry:` and
  a close. `:max-streams-per-user` on the handler caps one user's on the node
  (429, or `retry:` for a burst past the check; view-as counts the admin,
  BOU-1089). `:max-topics` (16) per stream, else 400. WebSockets have their
  own pool: `:max-websockets` (10000) per node, `websocket-handler`'s
  `:max-connections-per-user`; 429 before the upgrade, slot taken on open and
  freed once on close or error (BOU-1102). Heartbeat every 15 s. On Jetty a
  closed client is noticed within a second, by a non-blocking read of its side
  (BOU-1070); elsewhere at the next write.
- Logout does not reach an open stream: pass `:revalidate (fn [request])`,
  asked every heartbeat (the guide shows wiring it to the user service).
- Halting `:wagoe/realtime` closes every open connection, streams included.
- Under `:redis`, fragments are Nippy-serialised: plain Hiccup, no `raw-string`.
- A client that falls `:queue-size` (256) events behind is dropped.

## Scaling & providers

`:wagoe/realtime` accepts a `:provider` key that selects the pub/sub backend:

| Provider | Default | Replica-safe |
|----------|---------|--------------|
| `:memory` | yes | No — single process only; use sticky sessions |
| `:redis` | no | Yes — scales across replicas via Redis pub/sub |

### Relay model (`:redis` provider)

Every replica keeps its own in-memory connection registry (live WebSocket sockets are always node-local). When a message is sent, the node publishes a routing envelope onto a shared Redis pub/sub channel. Every replica subscribes to that channel and delivers the message to any matching local sockets. Topic subscriptions are stored in Redis sets, making them visible cluster-wide so `publish-to-topic` fans out correctly regardless of which replica holds a given socket.

### Redis config keys

```clojure
:wagoe/realtime {:provider    :redis
                    :host        "localhost"   ; Redis host
                    :port        6379          ; Redis port
                    :password    "..."         ; AUTH password (production; optional)
                    :database    0             ; Redis db index (optional)
                    :timeout     2000          ; socket timeout ms (optional)
                    :max-total   8             ; publish-pool sizing (optional)
                    :max-idle    8             ; (optional)
                    :min-idle    0             ; (optional)
                    :channel     "wagoe:realtime:bus" ; pub/sub channel (default if omitted)
                    :key-prefix  "realtime"    ; prefix for Redis set keys (default if omitted)
                    :subscribe-timeout-ms 5000 ; await window for the subscription to go live;
                                               ; if Redis is down at startup, init does NOT fail —
                                               ; the subscriber retries in the background and the
                                               ; node becomes live once Redis is reachable (default 5000)
                    :jwt-verifier <ref>}       ; IJWTVerifier component ref
```

Under `:redis` the component opens **two** Jedis pools — one for topic
subscriptions (pub/sub manager) and one inside the bus for publish — both
configured from the same keys above and both closed on halt. The subscriber
uses its own dedicated connection (not the publish pool), so a blocking
`SUBSCRIBE` never starves publishers.

### Return-value caveat

Under `:redis`, `send-to-user`, `send-to-role`, `broadcast`, `publish-to-topic`, and `send-to-connection` all return `nil` — delivery is async (fire-and-forget via the pub/sub relay). Under `:memory` these functions return recipient counts or booleans. Do not branch on the return value in application code.

### Wiring note

The web / WS server component **must declare `:wagoe/realtime` as a dependency** so the Redis subscriber is active before the first WebSocket connection is accepted. Without this ordering, messages published during startup may be missed.

See [ADR-035](../../dev-docs/adr/ADR-035-realtime-redis-scaling.adoc) for the full design rationale.

## Gotchas

1. **Provider determines replica-safety** — the default `:memory` provider stores the connection registry and pub/sub state in process-local atoms; it is single-server only and requires sticky sessions when load-balanced. The `:redis` provider (shipped in BOU-85) scales across replicas — use it for any multi-instance deployment.
2. **No JWT verifier ships** — `:jwt-verifier` on `:wagoe/realtime` is an `IJWTVerifier` the application supplies; `jwt-adapter` holds only `TestJWTAdapter`
3. **Messages get JSON-encoded** via Cheshire before sending over WebSocket
4. **Topic subscriptions are server-side only** - no client-side subscribe/unsubscribe protocol messages
5. **Shell checks `ports/open?`** before sending to prevent errors on closed connections

## Test Adapters

```clojure
;; TestWebSocketAdapter - collects sent messages in atom
(def ws (websocket-adapter/create-test-websocket-adapter conn-id))
;; @(:sent-messages ws) => [{:type :welcome ...} ...]

;; TestJWTAdapter - returns mock claims
(def jwt (jwt-adapter/create-test-jwt-adapter
           (atom {:user-id user-id :expected-token "test-token" ...})))
```

## Testing

```bash
clojure -M:test :realtime
```

## Links

- [Library README](README.md)
- [Root AGENTS Guide](../../AGENTS.md)
