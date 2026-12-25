# Changelog

All notable changes to the Wagoe Framework will be documented in this file.

> **Note:** entries below the "Renamed" section predate the Boundary → Wagoe
> rename and keep their original `boundary-*` names, `:boundary/*` keys, and
> `org.boundary-app` coordinates on purpose — they describe releases that
> shipped under those names.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html)
from `1.0.0` onwards. Until then, breaking changes are permitted between beta
releases — see the [Stability & Versioning policy](https://wagoe.org/docs/stability.html)
for what is public API, what is internal, and how deprecations are announced.

> **Note — the version scheme changed, and the number went down.** Releases were
> `1.0.1-alpha-N` up to `1.0.1-alpha-42` (2026-07-19); they are `1.0.0-beta-N`
> from `1.0.0-beta-1` (2026-07-23). The old scheme read as a patch release of a
> shipped `1.0`, which had never happened.
>
> Because Maven sorts `1.0.0` below `1.0.1`, every beta compares as *older* than
> the last alpha. Anything resolving "newest" will pick `1.0.1-alpha-42` over the
> current release — **pin exact versions**. The `1.0.1-alpha-*` line is
> discontinued and receives no fixes.
>
> There is no separate `1.0.0-beta-1` entry below. Its changes were still in
> `[Unreleased]` when `1.0.0-beta-2` shipped eight days later, so they are
> recorded under the `1.0.0-beta-2` heading.

## [Unreleased]

## [1.4.2] — 2026-12-25

### Security

- **The log no longer holds cookie values of a request without credentials, a password given to the CLI with `--password`, or parts of an unreadable OIDC token response or MFA backup code** (BOU-1244).
  Check who can read your older logs, and change passwords set with `--password`.
- **Log lines name a user by id, else mask an email address or phone number; Datadog context is redacted like the other loggers'** (BOU-1246).
  Search or alert on the user id or `user_audit_log` instead; `redact-for-log` and `mask-email` mask more too, see the observability page.
- **An API sign-in on a tenant URL could fail without being counted towards the lockout** (BOU-1251).
  The user agent is now cleaned and cut to 512 characters before it is stored, and a refused sign-in stays counted when the database refuses its audit entry. Nothing to do.
- **With `:wagoe/authorization` on, an admin of one tenant kept those rights where they are a plain member of another** (BOU-976).
  Upgrade. An app that builds its own tenant middleware marks the one that resolves the tenant `^{:wagoe/before-rights true}`.

### Added

- **One app brand for the shell, sign-in, register and tenant choice pages** (BOU-1212): set `:wagoe/settings {:brand {:name .. :logo-url ..}}`, or keep the admin's `:theme`, which those pages now show too.
- **`bb check:tier`** (BOU-888): in this repository, a library marked stable must meet a fixed checklist or have its gaps
  on file in `.wagoe/check-tier.edn`. Nothing to do in your app.
- **`wagoe prove` reports whether one tenant of your app can see, change or detect another's data** (BOU-976).
  Run `wagoe prove --database postgresql://...`; see the multi-tenancy guide.

### Changed

- **The admin derives field types and options from an entity's Malli schema, its drawer follows `:field-groups`, and `:owner` lets a module own an entity** (BOU-1217).
  `bb check:admin` now fails on config that repeats these, on contradictions and on untranslated labels: see UPGRADING 1.4.1 → 1.4.2.

### Fixed

- **`install.sh` ended without a message when `bbin bin` failed** (BOU-1145). It now shows bbin's own error and names the step. Nothing to do.
- **Saving an admin form no longer turns an untouched NULL boolean into false** (BOU-1222). To store false for a NULL, tick the box and untick it; in a list cell or child row, save in between.
- **devtools `run-lint` only worked in the framework repo** (BOU-1228). It now lints the src, test, dev and scripts directories that exist, so it runs in a generated app too. Nothing to do.
- **Pitfall 7 in the agent docs said `parse-long` throws on bad text** (BOU-1241). It returns nil; the example now turns that into a typed error. Nothing to do.
- **After the session ended, an htmx request put the login page inside a card or table** (BOU-1242). It now answers 401 with `HX-Redirect` to `/web/login`, not a 302, and signing in returns to the page. Also on the profile page: readable help text, and a heading that no longer runs into its badge.
- **Signing in again returns to a page with its search and filters, also after a plain reload** (BOU-1243).
  MFA backup codes are readable inside a card too, the setup card goes once MFA is on, and an alert with its own icon shows one.
- **A tenant request that failed kept what it wrote, and ran its `after-commit!` hooks** (BOU-1248).
  An exception in a handler, answered with a 4xx or 5xx, now rolls it back. See Upgrading if you write and then throw on purpose.
- **`load-config` accepts a nil or blank `:profile`** (BOU-890), as if none was given; it failed before. A missing config file or database now has `:type :configuration-error`.
- **`/web/admin/users` answered 500 to a tenant's admin** (BOU-976). Nothing to do.
- **`run-pending-jobs!` in `wagoe.test` failed every job enqueued in a tenant** (BOU-976). Nothing to do.

## [1.4.1] — 2026-12-22

### Security

- None.

### Fixed

- The Replicate AI provider defaults to `openai/gpt-5.2`: Replicate no longer runs Anthropic models, so `bb scaffold ai` failed with HTTP 410. If your config names `anthropic/claude-opus-4.6`, change `AI_MODEL` or `:model`.

## [1.4.0] — 2026-12-22

### Breaking

- **`search`, `suggest`, `index-document!` and `reindex!` on a tenant-scoped search index refuse a call naming no tenant**
  (BOU-1114): a forgotten filter read every organisation. Pass `:tenant-id`, or `:all-tenants? true` to read all.

### Security

- **`bootstrap-open?` said yes for a tenant whose admins were older than its newest 250 members** (BOU-1090). It
  reads every active member now. An app that bootstraps a first admin on it needs nothing more.
- **WebSocket connections had no cap, so one user could open them until the node ran out** (BOU-1102). `:max-websockets`
  caps a node at 10000 (raise it if one holds more); give `websocket-handler` `:max-connections-per-user`.
- **One signed-in user could open SSE streams until a node had none left for anyone else** (BOU-1089). Give `sse-handler`
  `:max-streams-per-user`, e.g. 5: one more for that user is a 429. Without it only the node is capped.
- **An upload's temp files stayed on disk for an hour, even when the app refused it** (BOU-1087). They are deleted when
  the request ends, and a route can set `:multipart-limits`. Read the file in the handler, not in a later future.
- **A finished job stayed in the `:db` job store for good, args included, such as a mail's links** (BOU-1101). A new
  `:jobs/completed` retention policy deletes them; name it under `:wagoe/privacy :retention`, e.g. `{:retain "P7D"}`.
- **An email queued through the jobs module stored the SMTP username and password in the job** (BOU-1100). Pass the
  sender: `(register-email-job-handler! registry sender)`; change the SMTP password and delete old `send-email` jobs.
- **The `:logging` email sender wrote whole emails, invite and reset links included, to the log** (BOU-1092). Outside
  dev, test and local it logs only the recipients, keeps no list, and warns at boot that mail is not delivered.
- With `:secure-cookies?` on (the default) the session cookie is `__Host-session-token`, which a sibling subdomain cannot set; `session-token` over plain HTTP. **Every signed-in user is signed out once** by the upgrade. Read the cookie with `wagoe.platform.core.http.session-cookie/token`, not by name.
- CSRF no longer accepts the token from the query string (`?__anti-forgery-token=`), which leaks through Referer, history and logs. An app that sends it in a URL must post it as a form field or the `X-CSRF-Token` header.
- The `_method` form override is removed: it never re-routed (the POST handler ran), and `_method=get` let a POST skip the CSRF check. A POST handler that read the relabelled `:request-method` now sees `:post`; send the real verb (HTMX does).
- The admin keeps every column `secret-key?` names hidden, whatever an entity's `:hide-fields` says, and drops hidden fields from `:list-fields` and `:search-fields`. To keep setting such a column, name it in `:editable-fields` or `:write-only-fields`: it becomes a write-only password input.
- The admin's list search skips any field the entity does not show, whatever its `:search-fields` say.
- **The admin no longer writes `:hide-fields`** (BOU-1151): a crafted form post or a JSON API call could set a hidden column such as a password hash; create, update and inline edit now leave hidden fields out. A hidden `NOT NULL` column needs a default, or creating the entity is refused as a config error, in the form and the API alike.
- **A refused user write no longer carries the password** (BOU-1158): the validation error's `:original-data` masks `:password` and `:password-hash`, so a logged refusal no longer writes them in plain text. Nothing to do.

### Added

- **`ISignedFileStreams/open-signed-file` serves a signed URL from an app's route without reading the file into
  memory** (BOU-1110). It is `signed-file` with an `:input-stream`, which the caller closes.
- **`GET /tenants/:tenant-id/memberships` pages by keyset with `?after=`** (BOU-1108), stable while members join and
  leave; a full page names the next in `X-Next-After`. `limit`/`offset` callers are unchanged.
- **A storage upload streams from a file or a stream, and a local signed URL no longer rehashes the file** (BOU-1080):
  `upload-file` takes `{:file}` or `{:input-stream}`. The local adapter records versions under `.versions/` in its root.
- **A storage download can be shown in place, named, and cached while its signed URL lasts** (BOU-1079):
  `?disposition=inline` for raster images and PDF, `?name=`, and a `Cache-Control` on every download.
- **The storage service and signed-URL checks are on `wagoe.storage.ports`** (BOU-1077): `IStorageService` and
  `ISignedFiles/signed-file`. An app can drop its `check-ports.edn` entries for `wagoe.storage.shell.*`.
- **`tenant-members` reads every member of a tenant, or a keyset page of them** (BOU-1090), ordered by id so joins
  and leaves do not shift a page. Use it instead of offset pages of `list-tenant-members`; a migration adds its index.
- **A queue no worker polls is reported instead of waiting silently** (BOU-1088). A queue that has not shrunk for 15
  minutes is logged (`:stalled-queue-ms`, 0 off), and boot warns on a `:recurring` job on a queue the node does not poll.
- **`list-users` searches a tenant's members by name, cheaply** (BOU-1099): `:filter-active-member-of`,
  `:filter-name-contains` (accents ignored on PostgreSQL via `unaccent`), `:exclude-ids`, `:skip-total?`; ties sort by id.
- **`:prometheus` scrapes carry the JVM: heap and pools, GC, threads, process CPU and file descriptors** (BOU-1097),
  under Prometheus' client_java 1.x names. `:enable-default-metrics false` turns them off.
- `wagoe.webhooks.fetch/get-url` GETs a URL a user gave: it refuses private addresses on every redirect hop, connects only to the checked addresses, and caps the time and the body.
- Search on PostgreSQL matches a stored, GIN-indexed `tsv` column; `:highlight-marks` in an index's `:options` sets the snippet marks, default `<b>` `</b>`.
- Its migration fills `tsv` for every row and locks `search_documents` meanwhile: on a large table, run it when a pause in search is acceptable.
- **`ISearchTenantRemoval/remove-tenant-document!` removes a search document only within its tenant** (BOU-1114).
  `reindex!` takes `[entity-id field-values opts]` triples, so a tenant-scoped index keeps its filter values.
- **Push reaches browsers and installed PWAs: a Web Push adapter** (BOU-1125), VAPID-signed with RFC 8291 encryption.
  Set `:web-push-credentials` in `:wagoe/push`; a subscription registers as a `:web` device, endpoint as token.
- **`DELETE /api/v1/push/devices?token=` unregisters a device whose token a path cannot carry**, such as a Web Push endpoint (BOU-1129).
  Call it on logout beside `PushSubscription.unsubscribe()`, so a shared browser stops getting the previous user's pushes.
- **`:wagoe/tenant {:subdomains? false}` keeps the host out of tenant resolution** (BOU-1132): an app on `acc.example.com`
  no longer looks up the tenant `acc`, and logs no "Tenant not found", on every public request. Default stays on.
- **`wagoe.tenant.shell.purge/purge-tenant!` deletes a soft-deleted tenant for good** (BOU-1135): its schema, then its invites, memberships and row with an audit entry naming who did it. Other libraries' rows keyed by the tenant, user accounts among them, stay: the tenant page lists them.
- **Storage lists stored files** (BOU-1149): `IFileListing/list-files` pages through a prefix on the local, S3 and GCS adapters, so an app can sweep a cloud store for orphaned files. Nothing to do.
- **A permission's label follows the UI language** (BOU-1155): declare `:label-key` (and `:label-params`) beside `:label`, which stays English for what reads no catalogue; the key must be in yours. The framework's permissions now read Dutch in a Dutch admin. Nothing to do; give your own permissions a key to translate them.
- A nav item's `:badge` may be a live count `{:count :id :label}`: hidden at zero but kept for a script to update, with a screen-reader label (BOU-1160). Nothing to do.
- `wagoe.shared.ui.core.format` shows a stored moment, date, amount, number or code (`net30` as `Net 30`) as the admin does, nil as an em dash; an admin enum without a label now reads as such words.
- An unknown icon key is tapped with its closest known keys, which devtools logs as a warning, and `icons/unknown-icons` checks an app's keys in a test (BOU-1164). Nothing to do.
- `wagoe.core.http.error-status/type-status` and `expected?` read the error-type table, with an app's own types; `:unavailable`, `:not-supported`, `:unprocessable` and `:method-not-allowed` now answer 503, 501, 422 and 405 with their own type, not a 500.
- An admin field on a JSON column can declare `:object` or `:records` keys: the form shows an input per key, or rows with add and remove.
- An app names its own admin entity writer components under `:wagoe/admin :writers`, and a writer that is also an `IEntityCreator` (new protocol) handles creates, with children too; before, create always did a raw INSERT.
- The admin checks free-text fields of a write, inline edits too, against the entity's malli schema from `:malli-schemas`, one message per field, and a field's configured `:default-value` starts the create form.
- A nav item may carry a `:badge`: a count, a `[:t ..]` label, or a function of the user asked per page; `shell-page` takes `:css` and `:js` for a page's own stylesheets and scripts.
- `table/list-toolbar` renders a list toolbar (count, search, filters, actions); `toolbar-search` takes `:clear-url`, `list-body` takes `:pagination` (BOU-1176).
- An admin list's density and columns are kept in the user's preferences, so they follow them to another device; `v` opens the view menu. User gains `IUserPreferences` and a `users.preferences` column, added by migration (BOU-1177). Run the migrations, and add `:preferences` to `:hide-fields` in `admin/users.edn`.
- An admin list's current filters, search and sort can be saved under a name per user; they show as tabs above the table and 1–9 open them (BOU-1178). Nothing to do.
- `i` on an admin list's row edits its first editable cell in place; in the editor Tab saves and edits the next, Enter saves from a select or checkbox too (BOU-1179). Nothing to do.
- `modal/confirm-button` renders a button whose htmx request waits for a confirm modal, given its id or its opts (BOU-1182).
- A saved admin list filter can be shared with everyone of the tenant by a user who may write that entity; its owner or an admin can unshare or delete it (BOU-1184). Nothing to do: the user module's migration adds the `user_shared_preferences` table.
- A soft-deleted admin record opens read-only with a banner and a Restore button instead of a 404; `POST /api/v1/admin/:entity/:id/restore` and the `ISoftDeleted` port do the same (BOU-1187). Nothing to do; an entity with a `:writer` (users) is not restored by the admin.
- Admin record: an editable has-many's children are added, saved and removed in place on the parent's page, and linked or unlinked where their foreign key may be empty (new port `IChildLinks`, also as `POST /api/v1/admin/:entity/:id/related/:relationship/link` and `/unlink`). Nothing to do.
- shared-ui: `list-body` takes `:keep-params`, `:before` and `:attrs`, `list-row` takes `:actions` the row click skips, and `tab-bar` is a counted htmx tab bar.
- An admin entity takes `:permissions {:edit false}` and `{:delete false}` beside `{:create false}`; all three make it read-only, and the bulk bar shows only to who may delete (BOU-1194).
- `:write-only-fields` on an admin entity: a secret the form sets but no list, record page or API shows; left blank on edit it keeps its value (BOU-1195).
- The admin shows an array column (PostgreSQL, H2) and a JSON array as its items in lists, and edits an array column as a JSON list (BOU-1196).
- An admin entity can name a document event, `:refresh-on`, that reloads its open list (BOU-1197).
- Admin config `:css` and `:js` load an app's own stylesheets and scripts on the admin's pages; an entity's `:nav-badge` shows a count of its rows in the sidebar.
- `bb check:admin` fails on a `:nav-badge :where` field the list cannot filter on, which shows no badge (ADM-013).
- The admin's `:css`, `:js` and nav badges show on every page in the shell, other modules' too; a module route contribution may carry `:shell-assets`.
- shared-ui: `table/keyboard-hints` and `table/new-button` for app lists.
- shared-ui: `wagoe.shared.ui.core.page` gives app pages the admin's `page-header`, `count-tile` and `form-section`; `form-field` takes `:help` and `:full?`.
- The list's key hints show "Esc shortcuts" while a text field has focus: typing turns the single-key shortcuts off, and Esc turns them back on.
- **`bb check:ports` rule 4** (BOU-885): an HTTP handler (`*.shell.http.handlers.*`) may require only ports, core, schema, its own module's `shell.http` glue and non-SQL libraries; list more in `.wagoe/check-ports.edn` `:allow-handler-require`, each with a `:why`.
- **Admin JSON API under `/api/v1/admin`** (BOU-885): the admin on the UI's own ports and permissions, a contract this time rather than ad hoc (BOU-841); endpoints and limits are in the admin README.
- The admin's `:theme` takes effect: its name and logo in the sidebar of every shell page, its `:primary-color` as the primary token. "Theming the admin" on the admin page says how to override more.
- **Admin config reference** (BOU-903): a generated page lists every key an entity accepts; `bb admin:reference` rewrites it after a schema change.
- **`bb admin:explain <entity>`** (BOU-903): shows an admin entity's effective config, and whether each field's type, label and options come from the config, the schema or the table. New projects get the task; an existing one copies the `admin:explain` entry into its bb.edn.
- **`bb check:admin`** (BOU-905): lints the admin entity configs, in `bb check`: a secret column not hidden, an admin file nothing includes, a field that is no column, and more (`bb guide admin`); it warns about config BOU-904 will make redundant. Fix what it finds, or skip a rule per entity with a reason; a generated project adds the `check:admin` task to its bb.edn.

### Changed

- **Every change goes through a pull request again** (BOU-1116, ADR-045): the pre-push hook and the review
  trailers are gone. Contributors need do nothing; `bb install-hooks` still installs pre-commit and commit-msg.
- **`bb release` opens the release commit as a PR with auto-merge** (BOU-1120) and tags once it merged. A core
  member labels it `approved`; if `bb release` stops waiting, run it again.
- **Dev compose, CI, the deploy examples and the embedded test binaries run PostgreSQL 19** (BOU-1053); 15+ is
  supported. An existing dev database needs a dump and restore: see UPGRADING.
- Webhook delivery refuses a response header line over 8192 bytes or more than 100 headers: the attempt fails as no response.
- **A change adds `changes/<TICKET>.md` instead of a line in CHANGELOG.md** (BOU-1118), so parallel pull requests
  no longer conflict there. `bb release` merges them into CHANGELOG.md and UPGRADING.md; see CONTRIBUTING.md.
- **The pre-session CSRF cookie is `__Host-csrf-session` under `:secure-cookies?`**, so a sibling subdomain cannot set it; `csrf-session` is then ignored, and stays the name only with `:secure-cookies? false` (BOU-1127).
  A login, register or MFA form left open across the upgrade answers 403 once; reloading the page fixes it.
- **New apps' admin users config** (BOU-1150): `wagoe new` and `bb setup` write translated `[:t]` labels, and `wagoe new` writes `.wagoe/check-admin.edn` naming the users schema, so `check:admin` and `admin:explain` read it. An existing app can copy both.
- A nav badge of `0` shows none instead of "0" (BOU-1160). Nothing to do.
- Error reporting, in the HTTP stack and the service pipeline, sends only a defect, an untyped or unmapped error: a mapped 5xx such as `:unavailable` is logged, not reported.
- A `CLOB` column is now a `:text` field, not `:json`; set `:type :json` on one that holds JSON.
- An admin table sizes to its content unless it is an entity list (select column) or the audit list; drop any `table-layout: auto` opt-out your app added (BOU-1175).
- An htmx request answered with a redirect and a `:flash` now gets `HX-Redirect`, so the flash shows on the page it lands on (BOU-1181). Drop per-handler workarounds such as `redirect-with-toast` if you like.
- Admin record: empty folded field groups next to each other share one line; opening one shows its fields.
- The admin topbar title is a `p`, not an h1, on a page with its own h1, so every page has one h1; a page that turned its heading into an h2 can make it an h1 again (BOU-1191).
- Restore, in the HTML and the API, needs edit as well as delete, as the record page's Restore did (BOU-1194).
- shared-ui: `parse-table-params` gives a sort without a direction `:dir :asc`, `list-row` without `:href` opens nowhere, and `list-toolbar` takes `:id` for `state-include`; admin keeps an entity's default direction when it refuses a sort.
- The list's key labels moved from `:admin/kbd-*` to `:common/kbd-*`: rename any you override or translate. On a phone a card's title is its first cell after the checkbox, and row buttons get a row of their own.
- On a phone a record's related records show as cards.
- The admin's keys work after a click: Enter on a clicked button opens the row, and a ticked checkbox leaves `j`/`k` on. ↓ moves from the search field onto the rows.
- An admin edit page puts focus in a field only when one has an error, so `u`, `[` and `]` work at once.
- `resources/conf/dev/docker-compose.yml` and `deploy/compose/multi-instance.yml` keep PostgreSQL 19 in a new volume, `pgdata19`; `deploy/compose/per-service.yml` gets a `pgdata` volume, where it had none. Move the data over as UPGRADING.md says.
- On SQLite and MySQL a new user's unset notification flags are stored as NULL, not false, as PostgreSQL and H2 already did.
- **`:wagoe/workflow-admin` implements only `wagoe.platform.ports.admin/IEntityWorkflows`** (BOU-880): code that calls the admin's port on it calls the core one; `wagoe upgrade` rewrites the calls.
- **Admin record pages and the permissions list are quieter** (BOU-902): a folded optional field group is one line counting its empty fields, and the permissions list badges no row "Nobody holds it"; its filter tab still does. Nothing to do.

### Deprecated

- **`wagoe.storage.shell.service/IStorageService`** (BOU-1107): use `wagoe.storage.ports/IStorageService`, the same
  methods, which the storage service implements too. The shell protocol stays until 2.0.
- **`wagoe.admin.ports/IEntityWorkflows`**, with `entity-workflows` and `remove-entity-workflows!` (BOU-880): implement `wagoe.platform.ports.admin/IEntityWorkflows` in wagoe-core instead; workflow no longer depends on the admin. The admin takes both until 2.0.

### Fixed

- **A local data-export archive download held the whole archive in memory** (BOU-1110). It streams now. Nothing to do.
- **A local storage download held the whole file in memory** (BOU-1106). The download route streams it; a new
  `IFileStreams` lets an adapter offer that. Nothing to do.
- **`GET /tenants` and `/tenants/:tenant-id/memberships` ignored `limit`, `offset`, `status` and `search`** (BOU-1108):
  they read keys the router never sets. They apply now; a limit is 1 to 100.
- **Storage leftovers** (BOU-1082): `wagoe add storage` writes the config when deps.edn has a newer version, uploads
  no longer log filenames, and `:export-job-routes? false` leaves the export-job routes unmounted.
- **Upload retention deleted files an app still referred to** (BOU-1081). Give `:wagoe/storage` an `:in-use?`
  function, `(fn [upload])`, and retention keeps what it says is in use. Without it, nothing changes.
- **A per-route `http-rate-limit` also counted every other request, and its htmx toast was English** (BOU-1086). Pass
  `{:bucket "uploads"}` as the fourth argument to count only that route. The /web toast or page is now translated.
- **Revoking an invite the invitee accepted at the same moment set it back to revoked, membership and all** (BOU-1093).
  It is refused as no longer pending. `update-invite` now changes only a pending invite; a direct caller gets an error otherwise.
- **On `:redis`, a job the worker finished kept its key for good; only `save-job!` set the 7-day expiry** (BOU-1101).
  Finishing a job sets it too. Nothing to do.
- **Audit and security log lines left actor, resource, action, result, event type and severity empty** (BOU-1098). The
  `:slf4j` logger puts them in the MDC that logback.xml's AUDIT and SECURITY patterns read. Nothing to do.
- **The logging schema refused `:slf4j` and `:no-op`, the providers apps use** (BOU-1098). It accepts both. Nothing to do.
- **`bb doctor` passed a `:file` logging provider and refused `:otlp` metrics** (BOU-1096). It now knows what the
  app boots, tracing included. If it now flags logging `:file`, use `:slf4j`: `:file` never existed.
- **An email was case-sensitive, so `Bob@x.com` and `bob@x.com` were two accounts** (BOU-1064). The user library now stores emails trimmed and lower-cased and looks them up so; a migration lower-cases existing ones.
- An account the migration leaves because another of its tenant would share the address is not found by email until you merge or purge them: the boot log names them.
- **SSE streams at the HTTP thread cap hung every other request** (BOU-1069). Boot now refuses a `:max-streams` leaving fewer than 16 listener threads (WGE-109): lower it, or raise `:max-virtual-threads`.
- **A closed SSE stream held its `:max-streams` slot for 15–30 s** (BOU-1070), so tabs reconnecting after a blip were refused near the cap. On Jetty the slot now frees within a second.
- Error logs on the HTTP error path and in storage's local adapter and service record the exception class, not a message that can name a server path; an ex-info with a `:type` keeps its message, and `:original-exception` now holds the class.
- **On `:db`, `delete-job!` left the job pending in `job_store` for good** (BOU-1112); no retention removed it. It
  now deletes a waiting job's store row too, as `:memory` and `:redis` do. See Upgrading for rows left before.
- **Indexing a search document no longer moves another tenant's document to the caller's tenant** (BOU-1121): it
  throws a `:conflict` (409). A custom `ISearchStore` must refuse it too.
- **To move an entity to another tenant, call `remove-tenant-document!` first** (BOU-1121). A blank or collection
  `:tenant-id` filter value is now a `:validation-error`.
- **On MySQL, search matched tenant ids ignoring case and accents, so `acme` and `ACME` shared documents** (BOU-1124).
  A migration gives `search_documents.filters` a binary collation; every filter value now compares exactly, as on the other engines.
- **A search document indexed with no tenant replaced a tenant's document of the same entity id and cleared its tenant**
  (BOU-1124). It now throws a `:conflict`, as indexing over another tenant's document does.
- **A link to the app from another site or app showed the login page to a signed-in user, and its form answered 403 CSRF** (BOU-1126).
  The session cookie is now `SameSite=Lax`, and a login form's pre-session token is accepted beside the session cookie.
- **APNs refused every push: the provider token was signed in DER, not ES256's raw R‖S** (BOU-1128).
  It is now signed in the format Apple accepts; nothing to change.
- **APNs signed a new provider token for every push, which Apple refuses with 429** (BOU-1131).
  Build the provider with `make-apns-provider` (it reuses the token for 45 minutes), and send APNs device tokens as plain hex: other tokens get 400 at registration and are marked invalid at send.
- **A provider's rejection deactivated the token on every platform and in every tenant** (BOU-1136). Push now deactivates it only on that platform in the device's tenant, through the new optional `IScopedTokenInvalidation`; a device store of your own keeps the old behaviour until it implements it.
- **No event reached Sentry** (BOU-1142): the Sentry adapter gave sentry-clj its event id as a string, and every capture failed with a ClassCastException, logged as "Failed to capture event to Sentry". The id is a UUID now. Nothing to do but upgrade.
- **An error with breadcrumbs or a user did not reach Sentry** (BOU-1143): breadcrumb timestamps went to sentry-clj as `java.time.Instant`, which its Breadcrumb casts to `java.util.Date`, so the capture failed ("Failed to capture event to Sentry"). They go as Dates now, and the user id as the string `User.setId` takes. Nothing to do but upgrade.
- **The admin record summary keeps read-only fields `:field-order` leaves out** (BOU-1148): they follow the named ones, as in the form and the drawer. Nothing to do.
- **The admin refuses an enum value outside the field's `:options`** (BOU-1152): the form and the JSON API answer 422 on that field instead of storing it. Nothing to do.
- A namespaced workflow id, entity type or state is stored, shown and filtered whole, so a transition on a stored instance finds its definition; an instance stored before under a bare workflow id or entity type still resolves.
- **A partial `:field-order` orders the admin list columns and the drawer** (BOU-1157): fields it leaves out now follow the ones it names instead of disappearing. Nothing to do.
- `:wagoe/i18n` without a catalogue path, as `wagoe add i18n` writes it, loads the framework catalogue instead of none; a path that loads nothing, a marker rendered without a catalogue, and (in `bb doctor`) an app path missing from resources/ now each say so.
- The HTTP 5xx error log leaves `:error`, `:cause`, `:original-error`, `:body` and any throwable out of the ex-data it writes: they often carry a cause's message, which can name a server path.
- The admin's schema-fetch error has a constant message, the driver's exception as its cause, so a driver message no longer reaches the HTTP error log; a missing table throws `:table-not-found`, as the port says.
- An admin JSON field is written as JSON on every engine, refuses text that is not JSON, and reads back as data rather than a PGobject.
- **A component named in config.edn takes its key** (BOU-1173): `:wagoe/realtime :jwt-verifier` and a `:wagoe.external/*` `:cache` turn a keyword into a ref, since config.edn cannot hold `#ig/ref`. Replace `#ig/ref :x` there with `:x`.
- A table URL with a sort but no direction (`?sort=name`) sorts ascending instead of answering 500 (BOU-1174). Nothing to do.
- An admin list opened with `?search=` shows that search in its search box again (BOU-1178). Nothing to do.
- An admin update (inline edit, or `update-entity`/`update-entity-field` called directly) of a soft-deleted record answers 404 and changes nothing (BOU-1190). Nothing to do.
- An admin delete or bulk delete of a soft-deleted or missing record changes nothing: the web delete answers 404 (it answered 500 for a missing id) and a bulk delete does not count it (BOU-1192). Nothing to do.
- admin: a bulk delete keeps the list's search, filters, sort and page, back to the last page when it emptied this one.
- With the admin sidebar collapsed, a module's flyout no longer closes while the mouse moves from its icon to its items.
- The create-user form shows the Administrator hint under that field, and a screen reader reads it with the field.
- A deactivated user is listed on `/web/users` again, with the status Inactive, and a status filter finds them.
- On a phone or tablet, the admin's record and filter drawers fill the screen, and a tap on a card's title opens its record. The active status tab has readable contrast.
- **A tenant admin's child rows** (BOU-885): creating a record with its has-many rows no longer sets the children's `:platform-fields`, in the admin form as in the API.
- **MySQL primary keys** (BOU-885): a column in another table's primary key no longer reads as part of this table's, which made a foreign key read-only in the admin and dropped its value.
- **Entity labels as `[:t key]` markers** (BOU-903): a marker in an entity's `:label` is now translated in toasts too, and the refused-delete messages are translated; the shipped users and tenants configs use markers.
- **An allowlisted admin entity whose table is missing made every admin page a 500** (BOU-927), with nothing logged. The admin now leaves that entity out and logs, once, which entity and why; its own page still reports the error.

## [1.3.0] — 2026-11-23

### Breaking

- **`/metrics` is gone from the app port, where it was public** (BOU-1094). `:prometheus` serves it on its own
  `:port` (and `:path`), bound to `127.0.0.1` unless `:host` says otherwise: set `:port` to keep scraping.
- **An unknown observability `:provider` refuses to boot outside dev, test and local** (BOU-1094). It booted as
  no-op; set a real `:provider` on `:wagoe/logging`, `:metrics`, `:tracing` and `:error-reporting`, or none.

### Security

- **Storage decoded any image a header claimed, so a small PNG saying 30000x30000 took 3.6 GB** (BOU-1085). An image
  over 50 megapixels or 200 MB decoded is refused before decoding, and none over 50 megapixels is produced.
- **Sentry no longer sends `ex-data` or uncaught exceptions unredacted** (BOU-1094). Every extra is PII-redacted
  before sending, and the SDK's uncaught-exception handler is off: report through the error reporter.
- **User service reads returned the TOTP secret and backup codes** (BOU-1072): `list-users`, `get-user-by-id`,
  `update-user-profile` and `register-user` return no credential now. Nothing to do.
- **A storage image upload with a huge `thumbnail-size` allocated an image that size** (BOU-1084). A thumbnail is
  never larger than its image now, and always a PNG (a JPEG one was empty). Nothing to do.
- **Storage checked the type a client declared but served a file by its extension** (BOU-1078): `x.exe` passed as
  `image/png`. The extension decides the type now: an allowed type needs its extension, an unknown one is octet-stream.
- **The storage upload route took its size and type limits from the query string** (BOU-1076). They now come from
  `:upload-limits` on `:wagoe/storage`; a request can only narrow them. Set it, or the 10 MB default applies.
- **The storage routes let every member of a file's tenant download, delete or sign it** (BOU-1075). An app with a
  narrower rule sets `:may-access?` on `:wagoe/storage`, a `(fn [request file-key])`; without it nothing changes.
- **The storage `:signing-secret` and the push `:callback-secret` took any length** (BOU-1049): a short one could be
  guessed from one signed URL or token. When set, each is refused at boot if short, and outside dev if an example.
- **CSRF_SECRET, the webhook encryption key and the OIDC `:state-secret` booted with an example value** (BOU-1021).
  Each is refused at boot when short, and outside dev when an example, as JWT_SECRET is: `openssl rand -base64 32`.
- **An admin of one tenant passed admin-only checks in another tenant where they were only a member** (BOU-1020).
  These checks read the role held where the request runs now, so a tenant's admin by membership passes them there.
- **The dev and test compose files published Postgres, MySQL and Redis with default credentials on every interface**
  (BOU-1019). They bind to 127.0.0.1: re-copy your compose override, then `docker compose up -d` and `bb test:services up`.
- **The MCP `scaffold-module` tool wrote `.edn` files outside the project through an entity's plural** (BOU-1018).
  Plurals, parents, referenced tables and field names must be identifiers, and scaffolder writes stay in the output dir.
- **The publish job ran third-party actions by tag next to the Clojars credentials** (BOU-1017). Every workflow
  action is pinned to a commit and bb to a version; attesting and releasing the installer are their own jobs.
- **A TOTP code could sign in twice in its 30 s window** (BOU-1016), so a relayed code also opened a parallel login.
  Each window's code is accepted once now. A user repository of your own implements `ITotpSteps`; see `UPGRADING.md`.
- **`/api/v1/sessions/{token}` put a live session token in URLs and the logs** (BOU-1015). Use `GET`/`DELETE
  /api/v1/session` with `X-Session-Token`; the path form is deprecated, and Wagoe's logs mask its token.
- **Any website could run SQL on the dev database through the dev dashboard** (BOU-1012), or rewrite its config. It
  writes only from its own page and runs one reading query; bound beyond 127.0.0.1, open it with the logged URL.
- **A tenant's admin could change their tenant's status, features and limits, or delete it, in the admin** (BOU-1011).
  Add `:platform-fields #{:status :settings}` and `:permissions {:delete :platform-admin}` to your own `tenants.edn`.
- **A tenant's admin streaming in another tenant got that tenant's admin messages** (BOU-1010). An SSE stream now
  holds the roles held in its tenant: there, a membership's role, or `:admin` for a platform admin.
- **Someone could register a victim's email and keep the account the victim later linked by OIDC** (BOU-1009). An
  account made at `/web/register` is never linked by email; see `UPGRADING.md` for accounts made before.
- **A tenant admin could take over a member of another tenant** (BOU-1008) by changing their email and signing in
  through OIDC. Such links are refused, and only the user or a platform admin changes that email.
- **A password change wrote the old and new hash into the audit log and data exports** (BOU-1013). An entry now says
  only that it changed; a migration blanks logged hashes. Exports built before keep them until they expire.
- **A session slid to 24 hours on use and never ended** (BOU-1007): it slides by its own hours now, up to
  `:max-session-days` (7); the page asks before it ends. Sessions older than that end at upgrade.
- **A JWT kept working after logout, a password change or "Revoke all sessions"** (BOU-1006), until it expired. It
  now ends with its session; old tokens are refused, so API clients sign in again. See `UPGRADING.md`.
- **An admin of one tenant made admin-only workflow transitions in another** (BOU-1005), where they were only a
  member. A transition now takes the roles held where the request runs; patch a scaffolded workflow, see `UPGRADING.md`.
- **A published example JWT_SECRET or RPC service key booted in production** (BOU-1014): anyone could sign tokens
  with it. Outside dev, test and local such values are refused, as by `bb doctor`; the examples now ship empty.
- **Creating a user told a tenant's admin that an email existed in another tenant** (BOU-995). An email is unique per
  tenant now: the same email in two tenants is two accounts. Sign-in takes the tenant from the URL or asks; see `UPGRADING.md`.
- **Roles and groups were one set for every tenant** (BOU-996): only a platform admin could manage them. Each tenant
  has its own now, and its admins manage them; the migration moves existing groups into their members' tenants.
- **A tenant's admin could point a foreign key at, or move a record into, another tenant** (BOU-997), the latter by
  sending `tenant_id` for `tenant-id`. Both are refused now, as a field error.
- **The install one-liner ran `install.sh` from `main`, not the release copy its hash covers** (BOU-974). It runs the
  latest release's now, and releases attest it: `gh attestation verify install.sh --repo wagoebv/wagoe`.

### Deprecated

- `IUserService/get-user-by-email` (BOU-995): nil when the email has accounts in several tenants. Use
  `ITenantAccountLookup/get-user-by-tenant-and-email`.

### Added

- **`-SNAPSHOT` versions** (BOU-1057): `main` carries the next minor as `-SNAPSHOT`, published to Clojars from a green
  commit with `gh workflow run publish.yml --ref main`. See "Snapshots" in RELEASING.md.
- **`:max-virtual-threads` on `:wagoe/http` and `:wagoe/rpc`** (BOU-1056) raises Jetty's cap of 200 concurrent requests,
  SSE streams included, on virtual threads. Absent keeps 200; see the scaling page.
- **A search filter value can be a set** (BOU-1055): `{:filters {:conversation-id #{c1 c2}}}` matches any of them;
  an empty set matches nothing. The search API takes up to 500 members.
- **`bb release <version>` tags only a commit CI passed on main** (BOU-1029): it bumps, moves `[Unreleased]` to
  the version, pushes, waits for green CI, then tags. Release with it instead of tagging by hand.
- **`bb check` is the pre-push gate** (BOU-1024): gates, the CSS build and the tests of what changed (`bb test:changed`);
  `--gates` skips the tests, `bb check-full` adds `bb test:all` and `bb e2e`. Run `npm ci` once for the CSS row.
- **A user's Rights tab shows what they can and can't do** (BOU-1000): per module at a glance, every permission held or
  not with its reason, their roles, and whether they open the admin pages. Nothing to change in an app.
- **View the app as a user, read-only** (BOU-868): from their Rights tab, for 30 minutes; every change is refused
  and start and stop are audited. New ports `IViewAs`, `ISessionViewAs`; a migration adds two session columns.
- **A view as a user keeps to what the administrator may see** (BOU-1004): a tenant's admin by membership is not
  viewed as, another tenant is refused, and no websocket opens while viewing.
- **One user list, and "Role" reads "Administrator"** (BOU-1003): `/web/admin/users` redirects to `/web/users`
  through the new admin option `:list-url`. Add `:list-url "/web/users"` to your `admin/users.edn`.
- **Filter the user list on what users can do** (BOU-1002): on a permission, a group or a role, in the URL, with
  each user's groups. Nothing to change in an app.
- **Take a permission away from a user** (BOU-1001): a wizard ranks leaving a group or ending an assignment by what
  else it takes, each previewed, or ends a membership on a day. New ports `IMembershipExpiry`, `IMembershipEnd`.

### Changed

- **Dependencies upgraded** (BOU-1051): Clojure 1.12.7, reitit 0.11, malli 0.20.3, next.jdbc 1.4, honeysql 2.8, Jetty 12.1.15
  and more; `/openapi.json` stays OpenAPI 3.1.0. New projects get them; an app pinning these bumps its own `deps.edn`.
- **A push to main needs review and simplify trailers** (BOU-1041): `Reviewed-by: review-pr` and `Simplified-by:
  simplify` on every commit, or `Review-skipped: <reason>`. See "Review before main" in CONTRIBUTING.md.
- `require-role` and `require-role-middleware` match the role held in the request's tenant (BOU-1020). An app
  guarding with its own role should check it is granted there.
- **A pull request runs CI's fast layer** (BOU-1026): no e2e, MySQL job, first-run/example/web-crawl smokes, isolation
  matrix or uberjar; main runs all and opens a "main is red" issue. Releases need a green run on main.
- **A push to main runs `bb check` first** (BOU-1025), which now tests only the changed libraries, not the ones that
  load them; CI on main still does. Run `bb install-hooks` once per clone.
- **The admin service refuses a key that is not a field of the entity** (BOU-998), as a `:validation-error` on that
  key; it wrote any key as a column. Pass kebab-case field names only: see `UPGRADING.md`.

### Fixed

- **The reference app's prod and acc configs named no logging `:provider`, so they ran the no-op logger** (BOU-1095).
  They use `:slf4j` now. An app that copied them: set `:provider :slf4j` on `:wagoe/logging`.
- **`/health`, `/health/ready`, `/health/live` and `/` answered HEAD with 405** (BOU-1094), so an uptime checker
  that sends HEAD reported the app down. They answer HEAD as they answer GET. Nothing to do.
- **The user menu button had an `aria-label` its visible initials were not part of** (BOU-1054, WCAG 2.5.3); hidden
  text names it now.
- **Creating a user whose email exists carried an empty `:message` in its error data** (BOU-1051); it carries `:reason` now.
- **A job enqueued in a transaction could run before the commit** (BOU-993) and miss its rows; a data export then stayed
  pending for a day. Jobs wait for the commit now, and an export no worker started in 15 minutes is failed.

## [1.2.0] — 2026-11-13

### Security

- **A push token held in another tenant registered again under another app-id** (BOU-994); both tenants reached one
  device. That answers 409 now; find tokens already in two tenants as `libs/push/AGENTS.md` shows and delete one row.
- **A suspended tenant kept serving** (BOU-992), for up to an hour from cache. A tenant that is not active answers 403
  now, within a minute of suspension.
- **Smaller tenant gaps** (BOU-992): admin child rows keep to their scope, search counts are for platform admins only.
  Bind an invite with `:accepted-by-email`; check `:tenant-id` after `get-external-invite`/`revoke-external-invite`.
- **A signed local storage URL outlived its file and its holder** (BOU-991): any expiry, and it served whatever was later
  stored at its key. It lives 7 days at most and dies with its file; URLs issued before this are refused, so issue new ones.
- **Tenants' named local uploads shared one key space** (BOU-991), so a 403 told one tenant another's file names. A
  tenant's named path is stored under `.tenants/<tenant-id>/` now; files stored before keep their keys.
- **A push token moved between tenants** (BOU-990): registering it took over another tenant's device, DELETE removed
  the user's token in every tenant, and callbacks could count in the wrong tenant. Another tenant's token now answers 409.
- **Events lost their tenant** (BOU-985): admin events reached every tenant, a platform admin's too; handlers ran in none.
  A handler runs in its event's tenant now; a push of no tenant needs `:all-tenants? true` to reach every tenant's devices.
- **A job enqueued in a tenant ran on the public schema** (BOU-987), reports and data exports included. It carries the
  tenant now; a recurring job is refused inside one. `wrap-handler-with-tenant-context` no longer reads the tenant from args.
- **A realtime topic reached every tenant's subscribers** (BOU-986); `order:123` names a different order in each tenant.
  A topic message keeps to the sender's tenant now; a WebSocket gets it only if your `IJWTVerifier` returns `:tenant-id`.
- **A tenant's admin edited roles and groups for every tenant, and saw other tenants' members** (BOU-984). The roles,
  groups, permissions and user-rights pages take a platform admin now; roles and groups carry no tenant yet.
- **Tenant work could run in the wrong schema** (BOU-988). Switching schema inside an open transaction, or to a schema
  that does not exist, is refused now; call `in-tenant` outside your transaction.
- **A webhook subscription made in a tenant without `:tenant-id` received every tenant's events** (BOU-989). The API
  takes the bound tenant now, and acts only on that tenant's subscriptions. Nothing to change.
- **Any signed-in user ran requests in another tenant by naming it in a header or host** (BOU-982). Such a request
  answers 403 now, and a user of a tenant runs in it; upgrade if you use `:wagoe/tenant`.
- **A tenant's admin managed every tenant and could make themselves admin of another** (BOU-983). Tenant routes take a
  platform admin now, and membership routes an admin of that tenant. Upgrade if you use `:wagoe/tenant`.
- **Nothing let a user verify the installer** (BOU-938). Releases attach `install.sh` and its SHA-256, and the
  installer pins and checks the Clojure, Babashka and bbin installers it runs.
- **A plaintext secret in `config.edn` passed `bb doctor`** (BOU-942). It fails now outside the test profile; move
  each named one to `#secret` or `#env`.
- **A push send or broadcast reached every tenant's devices** (BOU-946). A device records the tenant it registered in,
  and a send reaches the sender's tenant's devices only. Devices registered before keep no tenant; re-register them.
- **Events and realtime role and broadcast messages reached every tenant** (BOU-947). They keep to the sender's tenant
  now; a subscriber registered outside any tenant still gets every tenant's events.
- **A tenant's admin reached other tenants' users in the admin, and their search documents and audiences** (BOU-954).
  Add `:scope {:tenant-id :tenant-id}` to your `admin/users.edn`; search writes and audiences now take a platform admin.
- **A tenant's admin could act on another tenant's users, and make a platform admin** (BOU-953). The user module's routes
  by id answer 404 for them, bulk actions skip them, and a user they create is their tenant's.
- **A tenant's user could list other tenants' users, and search an index without a tenant filter** (BOU-948). Listings
  hold the caller's tenant now; mark an index that holds no tenant's data `:global? true`, or a tenant's caller gets 403.
- **A profile `bb setup` wrote had CSRF and rate limiting off** (BOU-951). It writes them as `wagoe new` does now; prod
  limits rate only with Redis. An existing profile keeps its block: add `:security {:csrf {:enabled? true}}` yourself.
- **A new app validated no CSRF token and had no rate limit** (BOU-940): `wagoe new` turns both on now, and the boot warns
  while CSRF is off. Set `:wagoe/http :security :csrf :enabled? true` in an existing app.
- **An upload to a named `path` could overwrite another user's file and take it over** (BOU-950). It is refused now.
  Upgrade if you set `:expose-http? true`.
- **Storage download, delete and URL acted on any key a signed-in user named** (BOU-945). They now check the upload
  index: its tenant, its uploader, or a platform admin. Upgrade if you set `:expose-http? true`.
- **The CSP allowed inline script and eval** (BOU-898): `script-src` is now `'self'`. An app's own inline `<script>`,
  `onclick` or `hx-on` stops running; move it to a `.js` file, or set your own CSP.

### Added

- **`wagoe.push.ports/IDeviceRemoval`** (BOU-990): removes a token in one tenant. A custom device store without it
  answers 409 to a DELETE that would reach another tenant; implement it to remove only the request's.
- **`^:wagoe/allow-print` and `^:wagoe/allow-clock`, or `:allow-print`/`:allow-clock` in `.wagoe/check-fcis.edn`** (BOU-961):
  exempt a core namespace from those `bb check:fcis` warnings. An entry needs an `:ns` and a `:why`.
- **`wagoe.core.http.errors` and `wagoe.core.http.access`**: the error body and access checks, without cheshire (BOU-930).
  The `wagoe.platform.core.http` namespaces delegate to them; nothing to change.
- **`com.wagoe/wagoe-platform-sql`**: platform's database, migration, lease and transit namespaces, same names (BOU-871).
  `wagoe-platform` depends on it; nothing to change.
- **`wagoe.audience.ports/IUserQuery`**: `query-user-ids` takes the audience's filters as data (BOU-875).
  A custom `IUserDataSource` should implement it; the service uses it when present.
- **`wagoe.platform.database/*tenant-transaction*`**: the connection of the tenant's transaction, which tenant binds with
  `*tenant-schema*` (BOU-972). Nothing to change.
- **`bb release:check`**: a release with an open Urgent/High security issue, a known vulnerability or no `### Security`
  section in its entry does not publish (BOU-899). Nothing to change in an app.

### Fixed

- **Every push send was retried, and so delivered again** (BOU-987). Its handlers returned nil, which reads as a
  failure. Nothing to change.
- **MFA encryption accepted a `JWT_SECRET` shorter than 32 characters** (BOU-977). It checks the secret as auth
  does now; only a process encrypting MFA secrets without the auth service could notice.
- **The user role filter matched a part of the role, and missed users with no role** (BOU-924). `?role=admin` matches
  admins only, `?role=user` everyone else.
- **A missing or short `JWT_SECRET` refused boot without an error code** (BOU-944). It says `WGE-103` now;
  `bb guide error WGE-103` explains it.
- **`sync-tenant-schemas!` copied one app's hard-coded tables into every tenant** (BOU-941). It runs
  `migrations-tenant/` now, as provisioning does; see UPGRADING.md.
- **A repository on a second database wrote into the first's open transaction** (BOU-967). Each database's writes stay
  in its own transaction now. Nothing to change.
- **Admin, storage, push and workflow took a savepoint on another database's transaction** when two were nested, and
  `for-each-tenant` refused to run in one (BOU-971). They look at their own database's now. Nothing to change.
- **Workflow refused a tenant's work, and the admin dashboard counted one by one, with another database's transaction
  nested in it** (BOU-972). The audit panel's savepoint is on the user service's database now. Nothing to change.
- **`bb check:fcis` let core require a shell namespace named `…shell.core`, `.schema` or `.ports`** (BOU-964). It fails
  now; move that call to the shell.
- **A rights change whose audit entry failed was kept, and missing from the rights timeline** (BOU-958). It rolls back
  now. Nothing to change.
- **A user's role and active changes were missing from the rights timeline** (BOU-960). They show there now, and a failed
  audit entry rolls them back; a failed one for other profile fields only warns. Nothing to change.
- **One group's failed expiry kept every group's expired access** (BOU-965). Each group expires in its own transaction
  now; a custom group repository needs `wagoe.user.ports/IExpiredAccess` for it.
- **During a database outage the group expiry job waited out the connection timeout once per group** (BOU-969). A lost
  connection ends it at once now. Nothing to change.
- **Retention purges, boot's tenant keys, recurring ticks and session setup waited out an outage per item** (BOU-970).
  A lost connection ends each at once now. Nothing to change.
- **Devtools read a lost connection wrapped as `:database-error`, or a PostgreSQL shutdown, as WGE-304** (BOU-970).
  It reads WGE-303 now. Nothing to change.
- **A group grant whose audit failed kept the role it made** (BOU-966). It rolls back too, and the error names the
  action and group. Nothing to change.
- **The stability page's opening line said Wagoe is at `1.0.1`** under a `1.1.1` table. It now points at the table,
  the one version claim `check:versions` gates. Nothing to change.
- **A successful storage upload or URL lookup went out unencoded** (BOU-930). Upgrade if you serve `wagoe-storage` routes.
- **A CLI pipeline answered a rate limit or a refused login with a 500** (BOU-871): its error table had drifted from HTTP's.
  Nothing to change.
- **A scaffolded repository returned the driver's types**: a string id on SQLite, `OffsetDateTime` on H2 (BOU-877).
  New modules convert to the schema's; copy `->entity` and what it calls from a fresh `bb scaffold`.
- **`wagoe add platform-sql` added it beside `wagoe-platform`, which already brings it** (BOU-934). It now adds nothing.

### Changed

- **Agent instructions load less reference text.** Detailed guides now live in `dev-docs/agents/`, which
  `bb check-links` also checks. Nothing to change.
- **Log context, error-report context, example payloads, admin hidden fields and list columns, and audience filters each
  had their own list of secret keys** (BOU-981). They add the shared rule now, so `:db-password` is caught in each.
- **Log redaction, the devtools config views and `bb doctor` disagreed on which keys hold a secret** (BOU-973). One rule
  now: the key's last word (`:db-password`, `:stripe-api-key`), so `:secret-name` and `:token-ttl` are shown.
- **A `/web` write with a bearer token and no session cookie skips the CSRF check** (BOU-952). A browser cannot
  forge one; API-style clients of `/web` no longer need a page's token. Session-cookie writes are still checked.
- **The admin sidebar is wider (240px) and resizable** (BOU-939): drag its edge, double-click to reset. Opening a module group
  closes the others. Nothing to change.
- **`wagoe-search` no longer depends on `wagoe-admin`**, which it never used (BOU-869).
  Declare `wagoe-email` (always on) and any of `wagoe-admin`/`wagoe-user` you got through search.
- **`wagoe.platform.ports.privacy` ships in `wagoe-core`** under the same name (BOU-872).
  Nothing to change; `wagoe-platform` depends on core.
- **`wagoe-jobs` no longer depends on `wagoe-tenant`**: tenant's `:wagoe/in-tenant` runs a tenant's job (BOU-931).
  Declare `wagoe-tenant` if you got it through jobs.
- **`wagoe-search` no longer depends on `wagoe-shared-ui`**, so not on the HTTP stack; its admin pages mount when shared-ui is on the classpath (BOU-932).
  Declare `wagoe-shared-ui` to keep them, and `wagoe-platform` if you got it through search.
- **`bb check:fcis`: core and ports know no SQL** — `honey.sql` in `core/` now fails (BOU-874).
  Move query building to the shell, or list the file under `:allow-sql` in `.wagoe/check-fcis.edn`.
- **Sign-in, registration, MFA and the `/web` landing page take the admin's look** (BOU-937).
  An app's `:login-layout` gets the forms as before; registration's way back to sign-in is now a link inside its form.

### Deprecated

- **`wagoe.jobs.shell.tenant-context/tenant-runner` and `:wagoe/job-tenant-runner`** (BOU-931). Use tenant's `:wagoe/in-tenant`.
- **`println`, `pprint`, `tap>` and the other printers in a `core/` namespace** (BOU-957): `bb check:fcis` warns, and fails
  from 2.0. Return the string, or print from the shell; `with-out-str` is fine.
- **`(java.util.Date.)`, `System/nanoTime`, `rand`, `random-uuid` and other clock or random reads in `core/`** (BOU-963):
  `bb check:fcis` warns, and fails from 2.0. Read them in the shell and pass the value in.
- **`(-> x println)`, `(->> xs shuffle)`, and `Instant/now` or `UUID/randomUUID` split from their paren or passed as a function**
  (BOU-968): `bb check:fcis` warns, and fails from 2.0. Same fix as the call they stand for.
- **The 1-arity `wagoe.core.interceptor-context/record-start-time` and `record-end-time`** (BOU-963): they read the clock.
  Pass `(System/nanoTime)` as the second argument.
- **The 0-arity `wagoe.platform.database/current-transaction`** (BOU-971): it answers any database's transaction.
  Pass the context or datasource you write through.
- **`wagoe.audience.ports/query-users-sql`** (BOU-875), removed in 2.0 (BOU-935). Implement `IUserQuery/query-user-ids`.

## [1.1.2] — 2026-11-07

### Security

- **A search filter key could inject SQL on PostgreSQL** (BOU-875), and reach past the tenant filter. Upgrade if you serve
  `wagoe-search` routes.

### Added

- **An HTML body beside the text one**: `:html-body` on an email goes out as `multipart/alternative`.
  It was dropped before the SMTP transport; nothing to change without one.
- **A `:markdown` admin widget**: a textarea marked `data-markdown`, which the field's `:editor-script`, the
  app's own, may make an editor. Without a script it is a textarea.

## [1.1.1] — 2026-10-31

### Security

- **Admin lists filter and sort only on fields the entity shows** (BOU-921, GHSA-g896-jm3g-34h6): a hidden field could
  be filtered on, exposing password hashes and MFA secrets to holders of read on users. Upgrade.

### Fixed

- **The users page no longer fails on SQLite with `ambiguous column name: created_at`** (BOU-919), and an unknown `?sort=`
  sorts by date instead of failing. Nothing to do.
- **Deleted users no longer appear in user lists, and the audit trail ignores a sort it does not offer** (BOU-922).
  Nothing to do.
- **SQLite: a boolean reads as one, not 0 or 1** (BOU-925): MFA turned off read as on, and saving a deactivated user in
  the admin reactivated them. A module scaffolded earlier still returns 0/1: convert its boolean fields in `->entity`.
- **SQLite: the admin's user form saves** (BOU-926): a notification flag rendered as an email input the browser would
  not submit. An app's own `admin/users.edn`: type `:name` and `:timezone` `:string`, the `:notifications-*` fields `:boolean`.
- **`wagoe new` switches the admin on, and `wagoe add admin` gives it the users entity** (BOU-920): the user pages link there,
  and a created user landed on a 404. An app whose `:wagoe/admin` has no `:entities`: copy them from a new app.

## [1.1.0] — 2026-10-30

### Fixed

- **User forms, filters, role badges and bulk actions say "No role" where they said "User"** (BOU-917).
  Nothing to do, unless your own catalogue overrides `:common/role-user`.
- **Rights timeline: an expiry records what it took, and a role edit over many groups hides no older change**
  (BOU-911). Nothing to do.
- **Group and role pages agree on what is a refusal, and a missing user no longer reads as a missing group**
  (BOU-915). Nothing to do.
- **OpenTelemetry 1.67.0 in `wagoe-observability`** (BOU-914): 1.66.0 has a known vulnerability in
  `opentelemetry-api`. Nothing to do.
- **A change to Everyone previews without reading every user, and shows on each user's rights timeline** (BOU-862).
  Its audit entry now targets the Everyone group, not the admin. Nothing to do.
- **Grant wizard: a new group of one is made in one transaction, and a refused option no longer breaks the page**
  (BOU-863). A group service of your own can implement `IGrantGroup` to get the same.
- **Rights previews no longer over-report gains** (BOU-864): inactive members, rights two scopes cover together and
  other users' identity-provider groups count; a role edit is one rights-timeline entry. Nothing to do.
- **`agents:update` and `wagoe add` read a profile that is only an `#include` as the profile it includes** (BOU-867),
  so its active modules no longer show as not switched on. Nothing to change.
- **Access pages read in one query, and explain shows the authorization mode** (BOU-865); timeline times say UTC.
  Your own repositories can implement `IAllAssignments` and `IUserAuditActions` to get the same.
- **`wagoe upgrade authorization --env` and dev-only modules follow an include-only profile** (BOU-910): `wagoe add
  devtools` gives an include-only dev its own file that keeps the include. Nothing to change.

## [1.1.0-rc-1] — 2026-10-27

### Added

- **A group service of your own is checked at boot** (BOU-859): with the web UI on, one lacking a protocol beside
  `IUserGroupService` stops boot with `WGE-107`, not the explain, preview, overview or grant page on first use.
- **Group memberships and role assignments can end on a date** (BOU-856), set on the group page and in the grant
  wizard; expired access counts for nothing at once. With `:wagoe/jobs` on, a job removes it every 15 minutes.
- **Authorization hygiene signals and a rights timeline** (BOU-855): the groups, roles and permissions lists badge and
  filter empty groups, unused or near-duplicate roles, unheld permissions and Everyone; the Rights tab lists changes.
- **Grant wizard: give a user one permission, and nothing more** (BOU-853), at `/web/users/:id/grant`, linked from a
  refused explain: options through groups, ranked by what else they give, each previewed. `IGrantOptions` at the REPL.
- **Access overview: groups by modules** (BOU-854), at `/web/admin/access`, with Everyone and the superusers first.
  Assignments now read as sentences there, on group pages and on the Rights tab.
- **Every group, assignment or managed-role change is previewed** (BOU-852): the admin pages show who gains and loses
  which rights; a post without `confirm=true` only previews. The audit entry keeps each user's diff.
- **Access explain: why a user may or may not use a permission** (BOU-851), at `/web/users/:id/explain`, linked from
  their Rights tab and from a 403; `IAccessExplain` at the REPL. It decides as the authorization interceptor does.
- **Push `:callback-token-ttl-seconds` and `:refuse-legacy-callback-tokens?`** (BOU-850): the token lifetime, 7 days by
  default, and an opt-in refusal of 1.0-form tokens. Set the second once no app version holds such tokens.
- **Geo `:cache? true`** (BOU-847): the module wires `:wagoe/db-context` for its cache itself, and a config that does
  not match `GeoConfig` fails at boot, naming the keys. Use it in place of `:db-ctx #ig/ref :wagoe/db-context`.
- **A handler reuses the rights the authorization middleware read** (BOU-837): they ride on the request as
  `:wagoe/rights`, and `shell.authorization/request-rights` resolves those of any permission, reading only when the
  middleware did not. One `IRights` read per request on a `:permission` route.
- **`:unique-key` on a job: `enqueue-job!` returns nil while one with that key is queued or running** (BOU-834).
  Replaces a status check before enqueueing a "run now" job.
- **`:wagoe/jobs :expect-success {job-type hours}` reports a job type that stopped succeeding** (BOU-834), once per
  `:report-failures-every-ms` across nodes, sharing the failure throttle. Drop your own staleness job.
- **Geo `geocode!` and `reverse-geocode!` take `{:only #{:pdok}}`** (BOU-833): the named providers only, cached per
  restriction. `:wagoe/geo-service` also answers `ports/lookup` and `ports/reverse-lookup`.
- **The jobs worker reports every run's outcome** (BOU-832): `IJobOutcomes` on the store, `jobs.*` metrics, throttled
  error reports and an `:on-outcome` hook. Drop per-handler wrappers; see the jobs docs for the config.
- **Geo `:provider :pdok`: street, city and point from postcode + house number, no key** (BOU-830). `AddressQuery`
  takes `:house-number`/`:house-number-addition`; results carry `:street`. Run `migrate up` for the cache columns.
- **`bb check:ports-diff` compares every protocol in a stable library's ports with the last final release**: a method
  or arity gained, lost or moved fails CI unless `[Unreleased]` `### Breaking` names it in backticks. Nothing to change.
- **An HTML page's `<link>` and `<script>` assets carry `?v=<digest>`, and browsers keep those for good** (BOU-391).
  Any layout rendered as a string; nothing to change.
- **`:wagoe/user :profile-layout`, the profile and MFA pages in the app's own page** (BOU-817), as `:login-layout`.
  Link `/css/profile.css` there; unset, nothing changes.
- **`wagoe.shared.ui.core.user-menu/user-menu`, the admin's user menu for any layout** (BOU-816), showing `:avatar-url`
  when set. Link `/css/user-menu.css` outside the admin; nothing to change in it.
- **A child record's page and its parent's filtered list lead back to the parent**: breadcrumbs Admin / parent list /
  parent / children. Works for any belongs-to; nothing to configure.

- **An admin can unlock a user and reset their two-factor authentication** (BOU-795), under *Sign-in* on the user's
  Sessions tab; both are audited. Nothing to change.
- **`:options-source :timezones` on an admin field** (BOU-804): a combobox over the IANA zones. `admin/users.edn`
  uses it for `:timezone`; add it there in an existing app.
- **The admin dashboard shows counts, summaries and recent activity** (BOU-806) instead of a hero. Counts run in
  parallel and a failing one shows "—"; non-entity pages are a compact link row.
- **The admin dashboard has the sidebar's sections** (BOU-809), a card per sidebar item. A `:sidebar-hidden` entity
  no longer gets a card; add `:icon :users` to an existing `admin/users.edn` for the user icon.
- **Administrator guide to users, groups, roles and rights** (BOU-793): *Managing access* in the guides, with task
  and troubleshooting pages.
- **`bb upgrade authorization check|prepare|report|enforce`** (BOU-794) moves an existing app from `:off` to `:enforce`
  and names each user who would lose access. Older apps copy the `upgrade` task from a new app's `bb.edn`.
- **`:detail-tabs` entries take a `:key`** (BOU-791), the tab a module's own page marks active.
- **`wagoe.test/sign-in-as!` and `create-user!`** (BOU-788) sign in a test user holding roles, scoped or not. Use them
  where a test signs in under `:enforce`; a user without a role gets 403.
- **`wagoe new` apps run `:wagoe/authorization :enforce`** (BOU-776): users reach module routes through their groups'
  roles. Existing apps stay `:off`; the Authorization guide takes them there via `:report`.
- **`clojure -M:run authz-report`** (BOU-786) prints each route's authorization rule and permission, and what
  `:enforce` would refuse, without serving. Generated apps get it in `main.clj`; older ones can copy it from there.
- **Admin pages for roles, permissions and a user's rights** (BOU-775): `/web/admin/roles`, `/web/admin/permissions`
  and a Rights tab per user. Add `:detail-tabs` to your `admin/users.edn` to get the tab.
- **The admin reads `admin.<entity>/read|write` and scopes under `:wagoe/authorization :enforce`** (BOU-774): entities
  map scope keys with `:scope`. Under `:off` it still admits role `:admin`; try `:report` first.
- **Route authorization, off by default** (BOU-772): `:wagoe/authorization {:mode :report}` logs what `:enforce` would
  refuse. Tag routes `:public`, `:authorization :signed-in`/`:self` or `:permission`, then switch to `:enforce`.
- **shared-ui: `toast/redirect-with-toast`, `toast/with-error-toast`, `table/bulk-bar`, and `:push-url?` on
  `data-table`** (BOU-784), used by admin and user. Nothing to change.
- **User list, detail, create and sessions pages in the admin shell** (BOU-766), with its table, toasts and confirm dialogs.
  `POST /web/users/bulk` takes `ids[]` instead of `user-ids`.
- **Roles on groups, the Everyone group and provider memberships** (BOU-771): groups hold code or managed roles in a
  scope; grants and `:viewer` users move over at first boot. Narrow Everyone's editor roles when ready.
- **Profile and two-factor pages in the admin shell** (BOU-768), reached from the user menu. Nothing to change.
- **Admin sidebar grouped by module** (BOU-777): modules contribute `:nav` in their routes. Set `:module` on an admin
  entity to move it out of "Other", and `:wagoe/settings :nav-order` to order the groups.
- **Admin many-to-many through a join table** (BOU-778): detected, edited with checkboxes or a multiple combobox, shown
  as chips, filterable. Allowlist the join table; `:join-table` overrides detection.
- **Scope keys, route `:scope` and `scope-filter`** (BOU-773): declare scope keys under `:authorization :scopes`, which
  replaces `:wagoe/user :groups :scope` (still read until 2.0). Route checks wait on the authorization interceptor.
- **Permission registry and code roles** (BOU-770): modules declare permissions and roles under `:authorization`;
  boot fails on an unknown one. Nothing is enforced yet; `bb scaffold` adds viewer, editor and manager roles.
- **Lookups instead of raw IDs in admin filters and group pages** (BOU-762): foreign-key filters, group members and
  scope keys marked `:wagoe/entity` pick from a list. Mark scope keys to get their lookup.
- **Admin shell in `shared-ui`** (BOU-764): `wagoe.shared.ui.core.shell` renders the sidebar from nav data, so any module's
  pages can use it. Admin pages look the same; nothing to do.
- **Admin and tenant data exports as background jobs** (BOU-759): `POST /api/v1/users/:id/export-jobs` and
  `/tenants/:id/export-jobs`, audited when asked for. Needs the storage and jobs modules.
- **`shared-ui` data table with sortable headers, filter inputs and infinite scroll** (BOU-756): `data-table`,
  `filter-input`, `parse-table-params`. Admin lists now push their own URL; nothing to do.
- **Combobox in `shared-ui`** (BOU-754): `wagoe.shared.ui.core.combobox`, a server-searched typeahead. The admin uses it
  for a foreign key whose parent has more rows than `:max-page-size`, which was a text input.
- **Streamed storage and `db/upsert!`** (BOU-752): `IStreamingFileStorage` stores what a writer streams (local, S3,
  GCS); `db/upsert!` and `db/ensure-binary-collation!` serve any keyed table. Nothing to do.
- **`wagoe.shared.ui.core.modal`: modal and confirm on native `<dialog>`** (BOU-753); admin deletes confirm with it, bulk
  delete now too. The broken `layout/modal` is removed: use `modal/modal`.
- **Toasts in every page layout** (BOU-755): a flash shows as a toast, and `toast/oob-toast` / `toast/with-toast`
  add one to any htmx response.
- **A user's data export as a background job** (BOU-749): with the jobs module, `POST /api/v1/me/export-jobs`
  builds the zip in file storage and the user downloads it for a day. Run `migrate up`.
- **Tenant exports are audited** (BOU-749): each download of `GET /api/v1/tenants/:id/export` is recorded in a new
  `tenant_audit_log` table. Run `migrate up`.
- **SOAP 1.1 client for WCF services in `external`** (BOU-750): `ISoapClient` calls an operation with a map, reading
  faults, WCF arrays and dictionaries; retries and breaker included. Enable `:wagoe.external/soap`.
- **Storage records every upload's owner, and exports and expires uploads** (BOU-738): a `storage_uploads` table
  feeds a `:storage` export section and the `:storage/uploads` retention policy. Run `migrate up`.
- **Data export as a zip with the files** (BOU-738): `?format=zip` or `Accept: application/zip` on any export
  route. JSON stays the default.
- **`start-workflow!` and `transition!` take the caller's transaction** (BOU-575): `(start-workflow! engine tx input)`.
  Scaffolded creates write the entity and its workflow instance atomically; regenerate ports, persistence, service and workflow files together.

- **`bb scaffold entity` gives the entity web pages** (BOU-542): a list and a create form, as the first entity has,
  with a select for its `--belongs-to` parent. Nothing to do; a module generated with `--no-web` gets none.
- **`:wagoe/user :login-layout` lets an app lay out the sign-in pages** (BOU-740): login, MFA and registration.
  A `(fn [title body opts])` returning the page; Wagoe keeps the form, CSRF and errors.
- **SMTP and IMAP take `:ssl-trust` and `:check-server-identity?`** (BOU-741): for a server whose certificate is
  self-signed or names another host, which Angus Mail now refuses. Both weaken TLS; see the external docs.
- **Self-registration can be switched off** (BOU-739): `:wagoe/user {:registration false}` drops `/web/register`
  and the login page's "Create Account" link. On by default; set it in apps where only admins add users.
- **`capable?` on the database port** (BOU-609): `(capable? adapter :schemas)`.
  An unknown capability or a nil adapter throws; a tenant job with no adapter now fails instead of running in public.
- **Opt-in virtual threads for requests and job workers** (BOU-471): `:virtual-threads? true` on `:wagoe/http`,
  `:wagoe/rpc` or `:wagoe/jobs :workers`. Off by default; on JDK 21, check for pinning first.
- **`capable?` on the database port** (BOU-609): `(capable? adapter :schemas)`; a nil adapter claims nothing.
  An unknown capability throws instead of reading as false.
- **Tenant export and dead-letter retention** (BOU-735): platform admins download `GET /api/v1/tenants/:id/export`.
  Add `:jobs/dead-letter {:retain "P90D"}` to `:wagoe/privacy :retention`; admin user exports now audit as `:data-export`.
- **`:wagoe/user :landing` lets an app own `/` and `/web`** (BOU-736): both redirect there for everyone.
  Mark that route `:public true`. A module's `:static` route at `/` also replaces the platform's.
- **Data export and retention** (BOU-473): users download their data from `/web/profile/export` or `GET /api/v1/me/export`.
  `:wagoe/privacy {:retention {:user/audit-log {:retain "P2Y"}}}`, with `:wagoe/jobs` on, purges old audit entries nightly.
- **IMAP attachments carry `:disposition`, `:content-id` and `:embedded?`** (BOU-733): inline parts are still returned.
  Drop images the HTML body shows (signature logos) with `(remove :embedded? (:attachments msg))`.
- **`external` adapters share the RPC client's retry and circuit breaker** (BOU-459): opt in with `:retries`
  (SMTP, IMAP, Twilio retry a call that never connected) and `:cache` for the breaker.
- **FTPS file source in `external`** (BOU-730): `IFileSource` lists and downloads files over explicit TLS, retrying
  transient failures. Enable `:wagoe.external/ftps`.
- **Mollie recurring payments and checkout expiry; `payments` is now stable** (BOU-453): mandates via `:setup-future-usage`,
  `create-off-session-payment` and `expire-checkout-session` work on Mollie. One contract sweep now covers Mock, Stripe and Mollie.
- **`wagoe new` ships `wagoe-test` and one integration test through it** (BOU-677): `test/<app>/system_test.clj`.
  Existing projects: add `com.wagoe/wagoe-test` to the `:test` alias's `:extra-deps`.
- **Outbound webhooks: `com.wagoe/wagoe-webhooks`** (BOU-472): bus events go to subscriber URLs, signed, retried as jobs,
  per tenant, logged in the admin. Enable `:wagoe/webhooks` beside `:wagoe/jobs`; receivers use `verify-signature`.
- **Form fields from malli schemas, checked by the server as you type** (BOU-465): `wagoe.shared.ui.core.form`.
  Admin forms and new scaffolded modules (a create form) use it; generated projects now declare `wagoe-shared-ui`.
- **`permission-holders` and `import-groups!` on the group service** (BOU-718): who holds a permission in one query;
  move grants onto groups idempotently, in one audited transaction. Group names are now unique; boot logs any duplicates.
- **Search indexes live on `:wagoe/search`** (BOU-705): pass definitions under `:indexes` in config, or as a
  module's `:search` part. `wagoe.search.core.index/defsearch` binds one without registering it.
- **User groups with scoped permission grants** (BOU-701): manage them at `/web/admin/groups`, check them with
  `(user-grants svc user)` from `:wagoe/user-group-service`. Declare permissions and scope under `:wagoe/user :groups`.
- **App modules can contribute sign-in hooks** (BOU-697): `:auth {:mfa-required? (ig/ref …)}`, or `:login-redirect`,
  from an `ig-config`. `:login-redirect` functions now take `[user login-context]`, which has the client IP and request.
- **`client-ip/in-network?` and `in-any?`** (BOU-693): match an address against CIDRs exactly as the trust walk does.
  Use them instead of a second IP parser.
- **Calendar events can link** (BOU-702): an event's `:href`, or the `:event-href` view option. Pass `:t` to resolve
  labels without `wagoe.i18n.shell.render`.
- **Recurring jobs** (BOU-452): `:recurring {:nightly-report {:cron "0 2 * * *"}}` under `:wagoe/jobs`; one replica
  enqueues each tick. `enqueue-once!` and `:wagoe/idempotency-store` make a repeated enqueue a no-op.
- **`#secret` config reader** (BOU-455, BOU-699): env vars or mounted files, custom sources declared under `:secret-sources`
  in config.edn, defaults as `#secret {:name … :default …}`; `bb doctor` reports missing ones. See the config library page.
- **CSV reports** (BOU-674): `:type :csv` renders the first `:table` section as RFC 4180 text, formula cells neutralised.
  Pass `:bom? true` for Excel.
- **App modules can add HTTP middleware and components** (BOU-672): an `ig-config` returns only what it adds to the
  scaffold's four keys, and its `:http :extra-middleware` runs after the framework modules'. See the platform guide.
- **Choose where users land after signing in** (BOU-678): `:login-redirect` under `:wagoe/user`, a role map or a
  function of the user and login context. Unset, admins still land on `/web/admin/users`, others on `/web/dashboard`.
- **Replace or drop the built-in `/web/dashboard`** (BOU-680): `:dashboard {:handler my.app/page}` or
  `:dashboard false` under `:wagoe/user`, so an app can serve the path itself.
- **Set where layouts link home** (BOU-688): `:home` under `:wagoe/user` sets the logo, back and dashboard links.
  Unset, they point at `/web/dashboard`, or `/web` with `:dashboard false`.
- **Per-login MFA decision** (BOU-670): `:wagoe/user {:auth {:mfa-required? my.app/fn}}`, a `(fn [user login-context])`,
  can waive or require MFA for password and OIDC logins. A user required to without MFA set up is refused.
- **Sign in with OpenID Connect** (BOU-447): authorization code with PKCE, a "Sign in with X" button per provider.
  Configure under `:wagoe/user {:oidc …}`; linking by email is opt-in and never reaches an admin.
- **Live htmx updates over server-sent events** (BOU-464): `sse/sse-handler` streams `sse/push-fragment!` to `sse-swap`
  elements; the htmx `sse` extension ships in every bundle. Custom realtime services implement `IIdentifiedConnections`.
- **`com.wagoe/wagoe-test`, a test kit for apps** (BOU-469): `with-test-system`, a Ring client with session + CSRF,
  test tenants, `run-pending-jobs!`, `drain-events!`, `drain-realtime!`. Add it to `:test`; see `libs/test/README.md`.
- **`wagoe upgrade`** (BOU-470) rewrites deprecated config values, keys and names, keeping formatting.
  It prints a diff by default; `--apply` writes. What it cannot rewrite it lists.
- **Transactional outbox for events** (BOU-448): `publish-in-tx!` commits an event with your transaction; a relay
  publishes it at least once. Opt in with `:outbox {}` under `:wagoe/events`.
- **MySQL 8 is supported** (BOU-574): a generated app boots, migrates and serves on it.
  Switch with `bb setup --database mysql`; tenancy needs PostgreSQL.
- **`bb check:vulns`** (BOU-451): known vulnerabilities in every `deps.edn`, aliases included, from GitHub's advisory
  database. Runs weekly and on PRs that change a `deps.edn`; coverage now runs on every push to main.
- **Database adapters answer `engine`, `capabilities`, `column-type` and `like`** (BOU-450, ADR-039), via `EngineInfo` and
  `LikeMatcher`. Ask these instead of parsing the product name or reading a nil dialect as PostgreSQL.
- **`db/drop-index-if-exists!`, `db/add-column-if-not-exists!`, `db/add-columns-if-not-exist!` and `db/drop-column-if-exists!`**
  (BOU-607, BOU-616): safe to run twice on every engine; a column already there costs a read, no lock.
- **`db/engine-of`** (BOU-450): which engine a datasource speaks, for code that holds no db-context.
- **Admin record drawer, bulk bar and save bar.** Clicking a list row opens the record beside the list, read-only and
  rendered by display role, with an Edit link back to the same list (a modified click still navigates). Selecting rows
  shows a bar with the count, Delete and Clear (Esc). The edit form's actions are a sticky bar that counts unsaved
  changes, offers Discard, saves on ⌘S / Ctrl+S and warns before leaving with changes. On a list, `j`/`k` move between
  rows (an open drawer follows, as do its ↑/↓ buttons), `x` selects and `o`/Enter opens. Filters moved into a
  drawer on the right, every field under the other (`f`); above the table, active filters show as chips that remove
  themselves. The topbar names the page and holds a user menu; the list has a View menu (density, columns), an
  empty state that says the filters found nothing, and dates past 60 days as the day alone. Edit pages show the
  record's read-only fields and what the edit changes beside the form, step through the list with `[` / `]`, save and
  return with ⌘↵, and check a field when you leave it (`POST /:entity/validate-field`). `IListOverview` takes
  `:overview/fields` for one record's titles.
- **Admin list cells render by display role** (ADR-040). A relation shows its target's name, linked; an enum its
  `:options` label in a tone; money is formatted in its currency; dates are relative. Status tabs with counts, page
  totals and a header summary come from the same contract. New config keys, all optional: per field `:display`,
  `:tones`, `:currency`, `:urgency`, `:total`; per entity `:title-field`, `:facet`, `:summary`; admin
  `[:ui :currency]`. `(explain-entity :e)` in the REPL shows each field's role and why.
- **`IListOverview`** (ADR-040): the admin port a list page asks for titles, counts, facets and summaries.

### Changed

- **Service operations log their start and completion at debug** (BOU-847): the HTTP or CLI handler around them logs
  both at info. Set the `wagoe` logger to `:debug` to see them.
- **`default-admin-config` drops `:require-role`, and `AdminConfig` makes it optional** (BOU-842). An admin config
  without it validates; nothing to change.
- **Admin CSS without `!important` fights or `legacy.css`** (BOU-821): 6 `!important` left; `tailwind/admin/legacy.css`
  is part of `admin/wagoe-admin.css` now. No visible change.
- **Methods 1.1 adds to a stable port are their own protocols** (BOU-829), so an app's own repository or service keeps
  working; one lacking a protocol Wagoe calls stops the boot with `WGE-107`, naming it.
- **The admin loads one stylesheet** (BOU-808): `:admin-pilot` is `/css/wagoe-admin.css`, built by `npm run build:css`,
  with focus rings and shadows on the tokens. Load the bundle rather than listing the old CSS files.
- **Groups, roles, permissions and workflow instances are searchable, sortable admin lists** (BOU-807); roles and a
  user's rights group by module, audit badges and IPs read quieter. Nothing to change.
- **Admin dashboard tiles line up**: at most four a row, counts on one line, other pages as tiles too. 25 more Lucide
  icons for an entity's `:icon`, e.g. `landmark`, `map-pin`, `history` (`wagoe.shared.ui.core.icons/available-icons`).
- **`/web/users/:id` redirects to `/web/admin/users/:id`** (BOU-804), which has the Details, Sessions and Rights
  tabs. Delete permanently moved to the Sessions tab; `PUT`/`DELETE /web/users/:id` are gone.

- **`response-shape-cli` leaves a response already set alone** (BOU-790); it no longer rewrites an HTTP error response
  to `{:exit :stderr}`. In `create-cli-pipeline` it never saw one.
- **`POST /api/auth/mfa/disable` needs `password` or a TOTP/backup `code`** (BOU-782); wrong ones count towards the
  lockout. Send one from your API clients.
- **One dashboard, the admin's home, for every signed-in user** (BOU-765): everyone lands on `/web/admin/`, and
  `/web/dashboard` redirects there (to `/web/profile` without the admin). Nothing to do.
- **`:role` is `:admin` or none** (BOU-771): rights come from groups, and only a platform admin sets or clears
  `:admin`. Give former viewers' rights through the Readers group the upgrade creates.
- **`:export-requests-per-hour 0` means no limit** (BOU-759); it refused every request. Anything but a whole number
  now fails boot.
- **The devtools config editor shows pretty-printed EDN** (BOU-21): one key per line, keys sorted.
  Nothing to do; edits are read back as before.
- **Pages on the default layout load daisyUI, not pico** (BOU-457): `page-layout` and `error-layout` use `:pilot`.
  Pico is gone; restyle pico pages with daisy classes (see `:base` under Removed, and UPGRADING.md).
- **Mail moves to Jakarta Mail 2 (Angus Mail)** (BOU-457): `wagoe-external` drops `com.sun.mail/javax.mail`, and TLS to
  SMTP/IMAP now checks the certificate names `:host`. An app using javax.mail classes itself must move to jakarta.mail.
- **`wagoe-platform` no longer brings in `environ` or `com.lambdaisland/dotenv`** (BOU-457): nothing required them.
  Declare them yourself if your app uses them.
- **An IMAP fetch without `:limit` takes 100 messages** (BOU-731), and `core.imap/filter-unread` and `filter-by-date`
  are removed. Pass a larger `:limit` to read more.
- **API docs are OpenAPI 3.1** (BOU-462), at `/openapi.json`; `/api-docs/` reads it. Write route docs under
  `:openapi`, parameter types under `:schema` — see UPGRADING.md.
- **Database errors are logged redacted unless their SQLState is known to quote no values** (BOU-629): the summary
  names SQLState, code and constraint. Read the driver's text in a debugger if you need it.
- **Tables from Malli schemas gain the fields added since they were created** (BOU-622): boot adds them, a required one as
  nullable with a warning to backfill it in a migration.
- **The tenant tables ship as a library migration** (BOU-551), built from the same definition boot uses. Run
  `bb migrate up`; existing tables are left as they are.
- **`build-where` string filters ignore case on every database** (BOU-450). They were case-sensitive on H2.
- **A database reset drops in one transaction on SQLite too** (BOU-450), as on PostgreSQL: a failed drop leaves everything.
- **`search/create-search-store` takes the adapter, not a db-type** (BOU-450): pass `(:adapter db-ctx)`.
  SQLite indexing now upserts with `ON CONFLICT`.
- **A tenant update refuses `status: deleted`, and a revoked membership is deleted, not kept** (BOU-611). Delete a
  tenant through `DELETE /tenants/:id`; a revoked membership now answers 404.
- **Tenant's `:not-supported` and `:unsupported-database` errors carry `:engine`** (BOU-450), not `:dialect` or
  `:database-type`. Read `:engine` (`:h2`, not `:ansi`).
- **Admin relation and enum cells changed** (ADR-040): a foreign key shows its target's title instead of the UUID,
  and an enum its `:options` label instead of the capitalized value. E2E selectors matching either need updating.
- **Entities without `:list-fields` get role-ordered default columns** (ADR-040): title, relations, status, enums,
  money, dates, then the rest, at most seven; UUIDs, long text and audit columns other than `created-at` are left out.

### Deprecated

- **Push's `generate-callback-token`, `verify-callback-token` and 3-arity `with-callback`** (BOU-849): the token fits
  any push and never expires; accepted until 2.0. Use `callback-token` and `callback-verdict`.
- **`wagoe.push.schema/valid-device-info?`, `valid-callback?`, and `:db` on the push stores** (BOU-847): the routes
  declare the schemas, and the stores take `:db-ctx`. All go in 2.0.
- **`:wagoe.push/routes`** (BOU-838): the module mounts push itself; an app that mounts the vector by hand keeps
  `/api/push` too; goes in 2.0. Drop it from your wiring.
- **`wagoe.platform.shell.database.migrations/create-config`** (BOU-813): `create-migration` no longer calls
  migratus/create, so nothing needs it; goes in 2.0. Call `create-migration`.
- **`:require-role` in the admin config** (BOU-774): nothing reads it; boot warns outside `:off`, and it goes in 2.0.
  Drop it.
- **Group grants, `:role :user` and OIDC `:default-role`** (BOU-771): grants move onto managed roles, their rows kept
  until 2.0 for rolling deploys. Use `add-group-role` and import `:roles`; `:user` means no role.
- **`shared-ui` `alpine/sidebar-attrs` and `mobile-menu-toggle-attrs`** (BOU-796): the first returns nothing, the
  second is `sidebar-toggle-attrs`, which works at every width; both go in 2.0.
- **`shared-ui` `alpine/sidebar-store-init`** (BOU-761): renders nothing since BOU-796; goes in 2.0. Load the
  `:admin-pilot` bundle, which registers the store.
- **Kebab-case keys in the login response's `user` and `session`** (BOU-737): each now has a camelCase twin with the same
  value, and goes in 2.0. Read `session.sessionToken`, `session.expiresAt` and so on.
- **`/swagger.json` and `:swagger` route docs** (BOU-462): the path serves the 3.1 document and `:swagger` is
  translated to `:openapi` with a boot warning, both until 2.0. Use `/openapi.json` and `:openapi`.
- **`wagoe.search.shell.registry` and its `defsearch`** (BOU-705): one registry for every system in the JVM. Hand
  definitions to `:wagoe/search`; the registry is still read, warns once, and goes in 2.0.
- **`DBAdapter/like` with a hand-built pattern** (BOU-684): `%` and `_` from user input match
  anything. Pass a mode and the raw value instead; the 3-arity goes in 2.0.
- **`jwt-authentication-middleware` and `protect-with-jwt` without a user service** (BOU-682): they trust the token, so a
  deactivated user passes. Pass the user service first; the 1-arity warns once and goes in 2.0.

- **Admin `render-field-value` and `render-inline-edit-cell`** (BOU-799): no page renders through them. Use
  `cells/cell` and `field-cell`; they go in 2.0.
- **`:dashboard-extra-cards`** (BOU-765, BOU-841): its cards show on the admin dashboard, with a boot warning, until
  2.0. Give a module's nav item a `:description` instead.
- **`window.AdminUX.showToast` and the `.flash-messages` banner** (BOU-755, BOU-841): both feed the toast region until
  2.0; `title` is no longer shown. Send `HX-Trigger: {"showToast": {"type": ..., "message": ...}}` or an OOB toast.
- **`window.AdminUX.showConfirmModal` and `hx-confirm` + `data-confirm-*` on a delete** (BOU-753, BOU-841): a `<dialog>`
  asks until 2.0. Render shared-ui `modal/confirm-modal` and put `confirm-attrs` on the element instead.

### Removed

- **The `:base` CSS bundle: pico, open-props, `tokens-openprops.css`, `base-css`** (BOU-458): `(bundle :base)` serves `:pilot` and warns.
  Use `pilot-css` and restyle pages that relied on pico with daisy classes.

### Fixed

- **Guava 33.7.2 in `wagoe-push` and `wagoe-storage`** (BOU-861): 33.6.0 came in through the Google clients and has
  CVE-2026-102554. Nothing to do.
- **A push callback token counts for one notification, one device and seven days, once per event** (BOU-849); sent and
  callback rows share `callback_id`. Run `migrate up`.
- **`GET /api/v1/push/devices/:token` takes `?app-id=`** (BOU-847), and a registration's `Location` carries it. A token
  under two app-ids answers 409 without it; a token with `/` gets no `Location`.
- **User CLI commands log and report through `:wagoe/logging` and `:wagoe/error-reporting`** (BOU-847). A failed
  user audit write logs its stack trace.
- **`:dashboard-extra-cards` warns when the admin module is off, names a non-collection at boot, and has a heading**
  (BOU-847).
- **Push registration's `Location` names `GET /api/v1/push/devices/:token`, a route that now exists** (BOU-845).
  Push bodies are declared, so they appear in `/openapi.json` and a bad one gets the platform's 400.
- **Pushes carry the callback token, so `POST /api/v1/push/callback` records analytics** (BOU-844). Set
  `:callback-secret` in `:wagoe/push`; push warns at boot without one.
- **An unversioned `/api/...` redirect points at the requested path, query string kept** (BOU-846); Location was the
  route template, e.g. `/api/v1/push/devices/:token`. Nothing to change.
- **Push serves its device, callback and stats routes under `/api/v1/push`** (BOU-838); they were never mounted.
  Point clients at `/api/v1/push`.
- **User service operations log, emit metrics and report errors** (BOU-840); they had no logger, emitter or reporter.
  Nothing to change.
- **Sentry breadcrumbs per thread are capped at `:max-breadcrumbs`** (BOU-840), default 100, the newest kept; they grew
  without limit. Nothing to change.
- **Jobs, event handlers and realtime handlers start with a clean Sentry context, and a request leaves none behind**
  (BOU-848). Nothing to change; pass `:error-reporter` to a bus or realtime service built by hand.
- **A Sentry report no longer carries breadcrumbs, user, tags or extra from an earlier request** (BOU-843). A custom
  error context can implement `IErrorContextReset` to be cleared per request too.
- **The geo cache boots from its documented config** (BOU-839): `:wagoe/geo-service` takes
  `:db-ctx #ig/ref :wagoe/db-context`; `:db` is deprecated, goes in 2.0. Rename `:db` to `:db-ctx`.
- **A group grant can no longer hand out a code role** (BOU-836): `add-group-grant` and an import's `:grants` take only
  a permission a module declares, unless `:wagoe/user :groups :permissions` is set, and never a code role's name. Such a
  stored grant is no longer migrated to that role; boot logs it. Assign the role instead.
- **An admin record's heading, drawer and breadcrumb show its title as a value** (BOU-827): a date, enum or relation
  as `:title-field` no longer reads as an ISO string, keyword or UUID. Nothing to change.
- **Admin relation titles keep to the viewer's read scopes** (BOU-826): under `:enforce`, a related record outside them
  shows its id, not its title. Nothing to change.
- **`:expect-success` skips job types without a handler, and a failed report no longer holds the throttle** (BOU-835).
  A report the tracker refuses is logged and retried on the next failure or check. Nothing to change.
- **A job handler throwing an `Error` (`AssertionError`, `ExceptionInInitializerError`) is a failed run** (BOU-834)
  instead of killing the worker thread unrecorded. Nothing to change.
- **Geo providers time out after 3 s, and a cancelled lookup no longer holds a rate-limit slot** (BOU-833). A timeout
  is a miss; set `:timeout-ms` on `:wagoe/geo-service` to change it.
- **A DB-queue job running past its lease no longer runs twice** (BOU-823): the worker renews the lease while
  the handler runs. Nothing to change; `:lease-ms` now only bounds how fast a crashed worker's job is retried.
- **The email README's production config is the shape `:wagoe/email` reads** (BOU-824): flat keys and `:provider
  :smtp`. A config copied from it logged mail instead of sending it; move its `:smtp` keys up and add `:provider :smtp`.
- **The parent banner on a child record's admin page shows values as the list does** (BOU-390): a date formatted, a
  relation by its title, not its UUID. Nothing to change.
- **The `csrf-session` cookie carries `Secure` under `:wagoe/settings :secure-cookies? true`** (BOU-819), as the session
  cookies do. Nothing to change; `wrap-csrf` callers can pass `:secure-cookies?`.
- **`wagoe add email` writes `:wagoe/email {:provider :smtp …}`** (BOU-822); its `:wagoe.external/smtp` left the app
  logging mail. Move those settings to `:wagoe/email` with `:provider :smtp`.
- **`bb setup --email smtp` writes `:wagoe/email {:provider :smtp …}`** (BOU-818); its `:wagoe.external/smtp` left the app
  logging mail instead of sending it. Re-run setup, or move those settings to `:wagoe/email` with `:provider :smtp`.
- **A missing config profile lists the profiles that exist** (BOU-820), `acc` and any other under `resources/conf/`, not a
  fixed dev, test, prod. Nothing to change.
- **After an admin reset, a user in an app whose `:mfa-required?` hook requires MFA sets it up again at sign-in**
  (BOU-815), within 72 hours (`:auth :mfa-reset-enrolment-hours`). Anyone else without MFA is still refused.
- **Tenant, search and workflow show a signed-in user they refuse the 403 page** (BOU-815), not the login form; so
  does `access/forbidden-response` in an app.
- **Admin list accessibility** (BOU-803): sort headers are column headers with a sort button and `aria-sort`, checkboxes
  are named, and focus returns after the drawer or a sort/page swap. Tests clicking `th.sortable-header` click its button.
- **Admin lists loaded every stored file** (BOU-811); reads now take its size only, and a stored file can be removed.
  A `:file-input` field that is not `:binary` (or the reverse) leaves the form with a logged config error; fix the config.
- **Access admin gaps** (BOU-795): a signed-in non-admin gets a 403 page on Groups, not the login form; scopes show
  record titles; the lockout message says the real minutes; a read-only checkbox no longer saves false.
- **`wagoe upgrade authorization check` names admin entities missing from the `:allowlist`** (BOU-795), which have no
  `admin.<entity>` permissions; `prepare` adds them. `authz-report` shows `/api/...` redirects as redirects.
- **Admin: a failed htmx request said nothing** (BOU-802); it now shows an error toast with a reference, and a refused
  inline edit shows its message. Nothing to change.
- **Admin lists start newest first** (BOU-802): `created-at` desc, else the title field, and `:default-sort-dir` is
  honoured. Set `:default-sort` to keep another order; the record count now reads "25 records".
- **`bb scaffold` could pick a framework migration's id** (BOU-812), and boot refused. Scaffolded ids now end in an even
  second; framework ids end in an odd one.
- **`bb migrate create` could pick a framework migration's id** (BOU-813), as `bb scaffold` could. It now takes a
  free even second too.
- **Page chrome and user error pages were English in every locale** (BOU-805): navigation, theme toggle, toasts and
  sibling nav now translate. A page rendered with `components/render-html` shows them in English.
- **`(explain-entity :e)` was missing from a generated app's REPL** (BOU-805). Add the one-line `explain-entity` from
  a new app's `dev/user.clj` to yours.
- **Admin inline edit: Save did nothing, and the cell came back as a UUID or raw enum name** (BOU-799). Inline and
  related-record cells now match the list; an enum edits as a select. Nothing to change.
- **Admin list on a narrow screen** (BOU-801): rows are compact cards that no longer overlap, the pager covers none,
  and a select sorts them. Nothing to change.
- **Web pages answered errors as JSON** (BOU-800): a browser now gets an error page in the app's layout with the
  reference to quote, htmx an error toast. API routes keep the JSON body. Nothing to change.
- **Admin: a malformed id in a URL was a 500** (BOU-800); it is a 404. Nothing to change.
- **Admin forms take a fraction in a decimal field and upload the file in a binary one** (BOU-798). Nothing to
  change; an H2 `BYTEA` or MySQL `VARBINARY`/`*BLOB` column now gets a file input too.
- **Admin dark mode showed the old navy palette when the OS was dark** (BOU-797); the topbar initials and the
  unsaved-changes dot were invisible. A theme file's `:root` now also wins over an OS-dark preference.
- **The admin sidebar fell back to closed** (BOU-796): it is now open or closed, changed only by its one toggle; the pin
  and hover-expand are gone. A browser that pinned it closed keeps it closed.
- **Admin: a required yes/no field could not be saved unticked** (BOU-793), so a user could not be deactivated
  from their edit page. Nothing to change.
- **Dev dashboard: Apply on `:wagoe/dashboard` stopped the dashboard mid-request** (BOU-792). It answers first, then
  restarts and follows to the new port; a failed restart is logged and rolled back. Nothing to change.
- **Admin scope leftovers** (BOU-791): every admin page refuses read held only in scopes no entity maps, a relation
  condition's bare columns are its entity's own, and a refused assignment's lookup shows the title.
- **`user list`, `update` and `delete` exited 1 on success, and `update` with no fields wrote an empty update** (BOU-790).
  They exit 0 now, deleting a missing user exits 1, and an update with no known field is refused, over HTTP too (400).
- **Admin under `:enforce`** (BOU-787): many-to-many titles are scoped, a viewer opens records read-only, and the
  home answers 403 when no entity is readable. `:report` logs each refusal once a minute.
- **Rights pages** (BOU-787): sources show expanded, scope EDN beside declared keys, refused assignments keep
  their input. `admin/users.edn` may name `wagoe.user.core.rights-ui/detail-tabs` instead of listing the tabs.
- **`bb create-admin` printed "Error: Unknown error" for a rejected password** (BOU-789); it prints the rule now, and
  the other `user` CLI commands print their errors to stderr instead of nothing, and `user find --id` works.
- **Push routes had no authorization rule, so `:enforce` refused them** (BOU-786): device routes are `:self`, stats
  need `push/read`. Grant it to whoever reads push stats before switching to `:enforce`.
- **A check that throws under `:report` logged an ERROR on every request** (BOU-786); now once a minute per route.
- **Wrong current passwords on change-password did not count towards the lockout, and parallel attempts exceeded it**
  (BOU-785). Custom `IUserRepository`s implement `ILoginAttempts` instead of `increment-failed-login-count`.
- **Flash messages were never shown** (BOU-783): a response's `:flash` now reaches the next request, in a `wagoe-flash`
  cookie. Group changes and the welcome after registration show their toast; nothing to do.
- **Saving a user's detail form deactivated them, Reactivate did nothing, and the users table added a history entry on
  each refresh** (BOU-784). Deactivate asks in the confirm modal now. Nothing to do.
- **Admin sidebar: a long group name pushed its icon and chevron out, and hovered items were white on white** in the
  light theme (BOU-780). Long names truncate with the full name as a tooltip. Nothing to do.
- **Turning off two-factor authentication on the profile refused every password** (BOU-768). Nothing to do.
- **A stolen session could turn MFA off, or guess the password on the profile's disable form** (BOU-782). Upgrade if
  you use MFA. OIDC-only users can now turn it off with a code.
- **Dev dashboard config editor: saving a section holding a function failed, and Apply needed `:ig-config-fn`** (BOU-781).
  Functions are left out of the editor and kept; Apply rebuilds with your `set-prep!` fn, so `:ig-config-fn` can go.
- **The audit trail left the admin shell** (BOU-767): `/web/audit` now renders in it as an admin list, with filters in
  the URL, and its detail button works again. Nothing to do.
- **Admin `:writer` entities could save a record without its many-to-many links, and kept join rows on hard delete**
  (BOU-779). The writer now runs in the admin's transaction. Nothing to do.
- **A nested `db/with-transaction` committed its writes early**, so an outer rollback kept them (BOU-779). It now joins
  the outer transaction. Nothing to do.
- **The admin sidebar forgot its pin and collapsed on every page** (BOU-761): the pin, and a pinned sidebar's
  collapsed state, now survive navigation and reload. Nothing to do.
- **Admin showed a column with a digit in its name as empty** (BOU-760), e.g. `e2e_customer_id` in lists and forms.
  Other query results are keyed as before; `db/as-kebab-maps` is the opt-in builder that keys it `:e2e-customer-id`.
- **Admin foreign-key cells showed no label when the parent's name differs from the key** (BOU-760). The parent a
  `:has-many` declares is used.
- **Workflow auto-transitions skipped tenant instances; side-effect jobs could run before the transition committed**
  (BOU-757). Both fixed; `db/after-commit!` defers work to a commit. Nothing to do.
- **Tenant schemas migrated modules enabled only in code** (BOU-757): they now migrate what `:active` names, as public
  does. Put such a module's key in `:active`.
- **A crash mid-export left `.spool-*.tmp` files in the local storage root** (BOU-759). Spools now go to
  `<root>/.spool/`, cleared at boot; delete old `.spool-*.tmp` files by hand.
- **Export jobs: racing requests opened duplicates, archives were built in memory** (BOU-752). One open job per
  subject and requester, five requests an hour per user (`:export-requests-per-hour`). Run `migrate up`.
- **Push tokens differing only in case were one device on MySQL** (BOU-752); racing uploads could deadlock there.
  Run `migrate up`.
- **Storage `file-exists?` answered false when it could not check** (BOU-749), so retention could forget a file
  still stored. It throws now; catch it if you call it directly.
- **MySQL rewrote text that looked like a timestamp into a DATETIME** (BOU-655): persistence now passes Instants and
  each adapter encodes them. Pass an `Instant`, not an ISO string, to a timestamp column.
- **The audience API ignored the request body** (BOU-744): create and update always answered 422. An audience with
  both `:filters` and `:compose` is now refused rather than its filters dropped; give it `:filters []`.
- **The audience API: create overwrote a taken id, update created an unknown one** (BOU-746): now 409 and 404. Keys are
  camelCase, preview needs `audienceId`; a custom `IAudienceRepository` adds `create-audience`/`update-audience`.
- **An audience filter could name any users column, password hashes included** (BOU-745). Filters now take only
  allowlisted fields; list your own columns in `:wagoe/audience {:filter-fields #{...}}`.
- **Redis dead-letter retention could delete a job `retry-job!` had just retried** (BOU-738). It now purges in
  one atomic pass. Upgrade if you retain `:jobs/dead-letter` on Redis.
- **A job store without `IDeadLetterRetention` failed every retention run** (BOU-738); configuring
  `:jobs/dead-letter` over one now fails the boot instead.
- **Any signed-in user could open the workflow admin pages** (BOU-747); they now answer 403 to anyone but an
  admin of the request's tenant. Upgrade if you run workflow.
- **Any signed-in user could read every workflow instance via the API, across tenants** (BOU-748); reads and starts need
  `:admin` or a `:workflow/read` grant, and each tenant's instances live in its schema. Grant it to readers.
- **Tenant workflow work could reach `public`, and other tenants' admins and grants applied** (BOU-751): it now fails
  closed, jobs carry the tenant. In a tenant, scope `:workflow/read` grants `{:tenant-id <id>}`.
- **`bb ai sql` invented table and column names** (BOU-513): it now sees the tables your migrations create, and
  refuses an answer naming anything else. Nothing to do.
- **Workflow admin pages use the admin sidebar shell** (BOU-743); every audit row read as the current state, and the
  state filter is now a select of the registered states. Nothing to do.
- **`wagoe add` checked only the first config key of a module** (BOU-742), so observability or platform could be
  left half-configured or written twice. It now adds each missing key; re-run `wagoe add` to fill gaps.
- **Error reporting failed on exceptions without a message** (BOU-463), so a `NullPointerException` never reached
  Sentry. Upgrade if you report errors.
- **A circular audience composition overflowed the stack** (BOU-463); it now answers 422, as does an unknown ref.
  Create and update also return the audience id without a leading colon.
- **The SLF4J logger cleared the caller's MDC after each call** (BOU-463). It now restores it.
- **Smaller observability and audience fixes** (BOU-463): `track-health-check` no longer throws on an unknown status,
  `merge-error-configs` lets later values win, and audience predicates treat a missing field as SQL treats NULL.
- **`bb ai explain` quotes a Wagoe error's own fix first, code or not, and tells the model to keep it** (BOU-512).
  The unclaimed `:active` key error is now WGE-106.
- **Tables without a checkbox column squeezed their first and last columns** (BOU-595). Your own `data-table`
  with a checkbox or actions column: add `checkbox-header`/`checkbox-cell` or `actions-header`/`actions-cell`.
- **`wagoe add reports` wrote no config, and a key named only in another value read as installed** (BOU-584):
  `wagoe add` and `bb scaffold integrate` now match keys of `:active` itself. Re-run `wagoe add reports`.
- **`bb setup` switching back to a database added a fresh one** (BOU-560): it now restores the one in `:inactive`.
  It also keeps comments after a key, syncs what it writes to disk, and no longer reports a no-op `none` as written.
- **`bb ai gen-tests` grounds fixtures in the entity's Malli schema and refuses ones that break it** (BOU-511).
  Add `--run` to also run the generated tests before writing; that runs model code, unsandboxed.
- **The login response's `user` carried the hashes of spent MFA backup codes** (BOU-737). Upgrade if you use MFA.
- **Generated projects printed JDK restricted-method warnings on every SQLite task** (BOU-593). New projects pass
  `--enable-native-access=ALL-UNNAMED`; add it to your aliases' `:jvm-opts`, and `:manifest {"Enable-Native-Access" "ALL-UNNAMED"}` to `b/uber`.
- **Admin writes to a computed or `GENERATED ALWAYS` identity column failed** (BOU-546): those columns are read-only now.
  A split-table entity without `:create-redirect-url` shows the config error page, not a raw 500. No action needed.
- **`bb create-admin` printed a third `Password:` prompt** (BOU-594): the user CLI no longer prompts for a piped
  password. No action needed.
- **On a Turkish JVM `userId` became `user-ıd`** (BOU-732): case conversion no longer uses the JVM locale.
  Ran on tr-TR? Re-lower stored emails. Use `wagoe.core.utils.text`; clj-kondo flags `clojure.string`'s case fns.
- **An admin write a CHECK constraint refused answered 500** (BOU-734). It is a form error now, and elsewhere a
  `:conflict` with `:constraint :check` (409) rather than a `:database-error`. No action needed.
- **Register and create-user form errors were English only** (BOU-554): password-policy and field errors now come from the
  i18n catalogue, one per broken rule; an API 400 for a weak password also lists them under `:violations`.
- **Rate limiting on in prod without an active cache was found only at boot** (BOU-456): `bb doctor --env prod` now
  reports it, and the boot error names the edit. Run it before deploying.
- **Search without PostgreSQL full-text missed "ID" on a Turkish JVM** (BOU-608): the LIKE fallback and highlighting
  no longer lower text with the JVM's locale. No action needed.
- **IMAP `mark-read!` and `delete-message!` ignored the fetch folder, and delete expunged every `\Deleted` message**
  (BOU-731). Pass the fetched message as opts: `(mark-read! mb (:uid msg) msg)`.
- **`bb test:services up` failed in a git worktree** on a container-name conflict (BOU-538). Every checkout now
  shares one `wagoe-test` compose project. Remove the old ones once: `docker rm -f wagoe-test-redis wagoe-test-mysql`.
- **IMAP fetch failed on every real mailbox, and dropped attachments** (BOU-729): messages now carry `:attachments`,
  a text attachment is no longer the body, and unread/since/limit select on the server. No action needed.
- **Operation metrics never fired, and failed operations were not counted** (BOU-727): the interceptors read
  `:metrics-emitter` now (custom `:system` maps: rename `:metrics`), and `metrics.core` helpers register on first use.
- **Mollie webhooks for an open payment returned 500**, so Mollie retried them (BOU-453). They now return
  `:event-type nil`, and checkout metadata can no longer overwrite the correlation id.
- **`metrics.ports/increment` and `observe` recorded nothing** (BOU-454): they now register the metric on first use, so
  platform operation and user auth metrics reach the active provider.
- **Sentry ignored its filter, `:sample-rate`, `:enabled` and runtime config changes** (BOU-454). All now apply per
  event; `:filtering` and `add-filter-rule!` drop or sample events. See the observability guide.
- **An htmx 400 answered with `ui/error-message` was dropped, and a whole page could be swapped into a fragment**
  (BOU-385, BOU-387). `forms.js` now swaps the first and skips the second. Form-wide `[:p]` errors are styled (BOU-397).
- **Navigation linked Audit, Profile and Login with the user web UI off, and a tenant admin's dashboard to Audit's
  403** (BOU-724). Layouts now link only to mounted pages the user may open: `wagoe.platform.core.http.pages/mounted?`.
- **On non-English PostgreSQL, a refused key in a transaction could wait 30 s for a second connection** (BOU-725). Key
  columns are now cached and the lookup waits at most 1 s.
- **A typo'd job type in `:wagoe/jobs :recurring` enqueued jobs nothing ran, silently** (BOU-700). The ticker now
  warns, naming the type and the known handlers.
- **A refused key's field could be read from the value sent, and none was named on non-English PostgreSQL or MySQL 5.7
  with mixed-case tables** (BOU-721). Columns are now read only from the driver's key list, or else the catalog.
- **Creating a tenant with a 57–100 character slug failed with a 500** (BOU-716): its schema name passed PostgreSQL's
  63 bytes. Such slugs are now a validation error, and the admin no longer edits a slug.
- **A typed 4xx reached the error tracker and marked its trace span errored** (BOU-714). Only 5xx and untyped errors
  do now; service operations report their 5xx, which they never did. Nothing to change.
- **iCal times in US zones were an hour off for a week in some years, e.g. 2027-03-07..14** (BOU-723). Import and
  export now use the JVM's tz rules; Windows TZIDs import as their IANA zone. Re-import affected feeds.
- **iCal export wrote zones ical4j lacks (America/Coyhaique) in UTC, and each zone's full history** (BOU-720).
  VTIMEZONEs now come from the JVM's tz rules, trimmed to the years the feed's events cover.
- **Admin dashboard linked to Groups and Audit with the user web UI switched off** (BOU-713). It now shows a card only
  when its page is mounted.
- **An app migration sharing an id with a library's silently never ran, or the library's didn't** (BOU-717). Boot and
  `migrate up` now refuse; rename yours and see the migrations guide. Skipped session-token hashing reruns at boot.
- **Admin: a duplicate on a unique key over several columns marked no field, and a create logged an ERROR** (BOU-712).
  Both fields are marked with a 409 now; a `:conflict` carries the key's columns as `:fields`.
- **iCal export named a TZID without its VTIMEZONE, so Outlook could misread times** (BOU-719). Export now adds one
  per zone, writes UTC as `Z`, folds by octets, and refuses two events with the same `:id`.
- **Enabling MFA failed on PostgreSQL, MySQL and H2: ten backup codes overflowed a VARCHAR(255)** (BOU-715). Boot or
  `migrate up` widens the column, and the user agents, avatar URLs and audit errors that shared the limit.
- **`:user-web-ui {:enabled? false}` left the group pages on, and `WAG_WEB_UI_ENABLED=false` did nothing** (BOU-711).
  Copy `#boolean #or [#env WAG_WEB_UI_ENABLED "true"]` from the shipped config if yours reads the env var.
- **Security: the search API served every index to any signed-in user** (BOU-706). An index is now served only with
  `:api? true` or an `:api {:authorize …}` hook; apps relying on `/api/v1/search/:index-id` must add `:api? true`.
- **A typed 4xx thrown by a handler or service was logged at ERROR** (BOU-704). It is now INFO, or WARN for 401/403; 5xx and
  untyped errors stay ERROR. Re-check alerts that keyed on "HTTP request failed".
- **Static assets had no Content-Type** (BOU-710). They now carry one from the extension, plus
  `X-Content-Type-Options: nosniff`.
- **Security: two parallel logins could spend one MFA backup code** (BOU-708). Spending is a conditional write; the
  loser counts as a wrong code. Custom repositories implement `IBackupCodes`.
- **Security: revoking all of a user's sessions wrote no audit entry** (BOU-708). It writes one `:session-revoked`;
  custom `IUserService` implementations add `IUserSessionRevocation`.
- **Geocoding never returned a result** (BOU-709): the OSM, Google and Mapbox adapters read string keys from keywordized
  JSON. Set `:user-agent` with a contact when using OpenStreetMap.
- **Security: an `unknown` X-Forwarded-For hop resolved to the trusted proxy** (BOU-695). The client IP is now nil;
  code that authorises by address must refuse nil.
- **Calendar month names were English only, and multi-day events showed on their first day only** (BOU-702). Month
  names are `[:t …]` markers now; add `:calendar/month-*` and `:calendar/all-day` to any custom catalogue.
- **iCal export needed a calendar shell require** (BOU-703). `:wagoe/calendar` is a `CalendarAdapterProtocol` now; serve
  its export with `core.feed/ical-response`. Feeds are cached privately for 300 s; pass `:max-age` to change that.
- **iCal ignored `:all-day?`** (BOU-707): all-day events are `VALUE=DATE` both ways now. `event/all-day?` reads only the
  flag, no longer guessing from UTC midnight; set `:all-day? true` where you relied on that.
- **Security: session tokens were stored in plaintext, so a read of `user_sessions` was a login** (BOU-696). Only their
  SHA-256 is stored; boot or `migrate up` hashes existing rows in place. Upgrade every replica at once; a rollback signs everyone out.
- **Security: parallel wrong passwords counted as one, so lockout came late** (BOU-696). The count is incremented in the
  database. Custom session repositories implement `IUserSessionInvalidation`.
- **Security: wrong MFA codes at password login did not count towards lockout** (BOU-698). TOTP and backup codes now
  share the failed-login counter on the form, the API and OIDC. No action needed.
- **Security: a revoked session was audited as the user's own logout** (BOU-698). It is `:session-revoked`, with the
  actor and session id; boot or `migrate up` widens the audit check.
- **A concurrent promotion, demotion or deactivation could be undone past the last-admin guard** (BOU-685). Role and
  active changes decide under the admin lock; edits and logins write only their own fields. No action needed.
- **`wagoe session list` and `session invalidate` were unreachable, and are removed** (BOU-692). A role change or
  deactivation already ends a user's sessions.
- **Migrate, seed and reset picked their profile from `-Denv`, `ENV` or `ENVIRONMENT`; a blank `WAG_ENV` failed the boot** (BOU-686).
  Everything reads `WAG_ENV` now, blank meaning dev. Set it where you relied on the others, `clojure -M:prod:migrate` included.
- **The storage README documented config keys the module never reads** (BOU-646). It is `{:provider :local :root …}`; see the README.
- **Tenant migrations re-read the database config from `WAG_ENV` and leaked a connection pool per run** (BOU-694). They use the
  boot `:wagoe/db-context`: pass it as the first argument to `migrate-tenant!` and `migrate-all-tenants!`. `wagoe.platform.database/get-active-db-config` is gone.
- **The dev profile reported to Datadog as `production`; the storage Quick Start called functions that do not exist** (BOU-694). No action needed.
- **`POST /api/v1/auth/login` and `/api/v1/sessions` answered 200 to a failed login** (BOU-691). Wrong credentials now
  answer 401 and a locked account 429, in the standard error shape; check the status, not `authenticated`.
- **`wagoe session create --user-id` could never create a session, and is removed** (BOU-691). Log in through the API.
- **Job args came back as strings on the `:db` and `:redis` queues: keywords, UUIDs, instants** (BOU-689). Jobs are stored
  as transit, which older workers cannot read: upgrade them together. Old jobs keep string args, so convert only strings.
- **Security: the rate limiter keyed on an unchecked `X-Api-Key`, so a caller could dodge its limit or drain another's** (BOU-690).
  Buckets are now the signed-in user, else the client IP; the header is ignored.
- **`POST /api/v1/sessions` accepted a `{userId}` body it could never sign in with** (BOU-690). It now answers 400; send email and password.
- **`POST /api/v1/auth/login` and `/api/v1/sessions` dropped `mfaCode`, so an MFA user could not sign in over the API** (BOU-690). No action needed.
- **Reports needed a shell require, and `generate-async` lost its output** (BOU-674). `:wagoe/reports` is now a
  `ReportServiceProtocol` and async output is stored and mailed. Call the port; `service/generate-async` is gone.
- **Tables from Malli schemas take their column types from the adapter's `column-type`** (BOU-610). On fresh H2
  databases `:text` and `:map` columns are now `VARCHAR`, not `CLOB`; other engines are unchanged.
- **Security: behind a proxy every client shared one rate-limit bucket and audit IP; X-Forwarded-For was trusted from anyone** (BOU-671).
  Set `:wagoe/http :trusted-proxies` to your proxies' CIDRs; read the address as `:client-ip`.
- **PDF reports wrote data unescaped: `&` failed the render, and markup in data was rendered and its URLs fetched** (BOU-675, security).
  Strings holding HTML or entities like `&nbsp;` must be wrapped in `hiccup2.core/raw`; images load only from `data:` URIs.
- **PDF reports rendered a vector or map in data as an element or its attributes** (BOU-687, security). They render as text now,
  and `on*` attributes and non-http(s)/mailto link hrefs are dropped; markup in data must be wrapped in `hiccup2.core/raw`.
- **A scaffolded field's `default=` was unreachable from the wizards and `bb scaffold ai`, and stayed required on create**
  (BOU-537). Both now take a default; a defaulted field is optional in the generated Create request.
- **`wagoe.ai.core.parsing/module-spec->cli-args` rendered only the first entity** (BOU-541). Removed; nothing called it.
  `bb scaffold ai` builds one command per entity.
- **Without a boot profile, the port manager let `-Denv`, `ENV` and `ENVIRONMENT` choose its range** (BOU-530).
  Only `WAG_ENV` affects the HTTP port now, as it does the loaded config.
- **A session request wrote `last_accessed_at` twice, and a database error during sign-in lookup answered 401** (BOU-666).
  The access time is now written at most once a minute; a lookup failure is a 500.
- **Two admins demoting each other at once could leave none; an admin bulk delete of users could stop halfway** (BOU-673).
  A custom `IEntityWriter` renames `delete-record!` to `delete-records!`; a custom `IUserRepository` implements `IAdminLock`.
- **`_` and `%` in admin, user, tenant and audience filters and `build-where` strings matched any character** (BOU-684).
  A `build-where` value meant as a pattern is now literal; call `(like adapter :email :starts-with q)` instead.
- **A push token re-registered by another user kept notifying the first; broadcasts skipped devices** (BOU-683).
  Run migrations; `get-devices-by-platform` now pages with `:after-id` instead of `:offset`.
- **One event the bus never accepts stalled the outbox relay for good; replica clock skew could split its lease** (BOU-679).
  Dead-lettered after `:max-attempts` over `:dead-letter-after-ms` (10, 1h); the lease uses database time. See `outbox/requeue!`.
- **Search suggestions read every row on PostgreSQL, and `_`/`%` in a query matched anything** (BOU-676).
  Run migrations for the trigram index; pg_trgm off the `search_path` now falls back to LIKE.
- **Push device registration failed on MySQL and PostgreSQL, and seeds with timestamps or symbolic ids on MySQL** (BOU-657).
  Upgrade; nothing to change.
- **On MySQL, workflow's "run `bb migrate up`" warning was skipped when another database had the column** (BOU-660).
  Upgrade; nothing to change.
- **JSON error bodies a handler built itself, and 404/405s, had no `correlation-id`** (BOU-592, BOU-596): the workflow
  and scaffolded-transition 422s among them. The platform now adds it.
- **`bb doctor` exited 0 on errors without saying so, and named dev and test under `--env prod`** (BOU-597): it now
  says to pass `--ci`. `bb scaffold <cmd> --help` prints only the help (BOU-598).
- **`bb setup --prod true` said "Cache: keep" while writing Redis** (BOU-599): the summary lists every provider prod gets.

- **PostgreSQL `:application-name` and `:statement-timeout-ms` were ignored** (BOU-658). Upgrade; migrations, seeds and
  tenant provisioning run without the timeout, in-memory H2 migrations use `mem:wagoe`, and a config without `:pool` boots.
- **Auth middleware answered 401 for what the handler threw** (BOU-682): a `:conflict` or database error behind JWT or
  session auth is now its own status. Nothing to change.
- **A permanent user delete was audited as `:delete`, like a soft one** (BOU-682); it is `:permanent-delete` now.
  Run `bb migrate up` (or boot) to widen the audit table's action check.
- **Deactivated users vanished from the admin list** (BOU-681): deactivating sets `active` only and keeps them listed; Delete, the bulk one included, soft-deletes.
  Users deactivated before this stay hidden; restore one by clearing `deleted_at` in `auth_users`.
- **A deactivated user's JWT, and `validate-session` for their session, still authenticated** (BOU-668); every auth path answers 401 now.
  Calling `jwt-authentication-middleware` or `protect-with-jwt` yourself? Pass the user service first.
- **On H2, `SET REFERENTIAL_INTEGRITY FALSE` was undone by the next pooled connection** (BOU-654), so scaffolded
  tests failed at random on foreign keys. Upgrade; nothing to change.
- **The admin users page bypassed the user service** (BOU-665): no audit, no session end, no last-admin guard.
  Add `:writer :user`, and `:tenant-id :login-count :last-login` to `:readonly-fields`, in your `admin/users.edn`.
- **`wagoe add` and `wagoe doctor` did not recognise a project on a local Wagoe checkout** (BOU-662, BOU-664).
  `wagoe add` now writes the module from that checkout; upgrade wagoe-cli if you use `:local/root`.
- **Search suggestions failed on PostgreSQL without `pg_trgm`** (BOU-661): a migration now creates it, and suggestions use LIKE where it may not.
  Run migrations if you use search on PostgreSQL; the default suggest `:threshold` is now 0.3 (word similarity).
- **`:interceptors` and `:skip-interceptors?` on a path or parent route were ignored** (BOU-642); they now apply to its
  methods, like `:public`. A parent's `:skip-interceptors?` now drops CSRF and rate limiting from its children; check them.
- **`wagoe new` enabled user in code, so migrations skipped it and a fresh database had no `auth_users`** (BOU-667).
  It now writes `:wagoe/user` into `:active`; in an existing project, run `wagoe add user`.
- **The DB job queue could not ack jobs on PostgreSQL** (BOU-640): each finished job ran again once its lease expired.
  Upgrade if you use jobs `:provider :db` on PostgreSQL.
- **Revoked sessions and deactivated users stayed signed in**: until the cache expired with `:wagoe/cache` on, and for good when made inactive without a soft delete (BOU-663).
  Upgrade if you use session authentication.
- **`bb scaffold field` enums read back as strings** (BOU-656): the field now joins the repository's `enum-fields`.
  For an enum added before, add it to `enum-fields` in the entity's persistence namespace.
- **A typed `ex-info` thrown from route `:middleware` answered 500** (BOU-659); it now answers its `:type`'s status.
  Upgrade if your route middleware throws typed errors.
- **MySQL timestamps read back without a zone, so APIs sent UTC as local time** (BOU-653).
  Upgrade if you run on MySQL.
- **MySQL lost workflow timestamps and admin UUID types; PostgreSQL refused full-text search** (BOU-652).
  Upgrade if you run workflow or the admin on MySQL, or search on PostgreSQL.
- **Search did not run on MySQL, and generated apps had no search table** (BOU-651).
  Run `bb migrate up` with search enabled.
- **Jobs `:provider :db` and workflow did not boot on MySQL** (BOU-650): their boot DDL was PostgreSQL-shaped.
  Both now boot, and boot again; no action needed.
- **The admin took MySQL booleans for numbers and UUIDs for strings** (BOU-649): it now reads `column_type`.
  `TINYINT(1)` is a checkbox and `CHAR(36)` a UUID field, on SQLite too; no action needed.
- **MySQL refused instants, lost UUID lookups and read every boolean as false** (BOU-648): they now round-trip.
  New tables get `DATETIME(6)`; existing `DATETIME` columns still round to whole seconds.
- **MySQL `:connection-params` and `:sql-mode` were ignored** (BOU-647): both config paths dropped them.
  They now reach the connection; check any you set, since they take effect now.
- **No request body was size-limited** (BOU-644): a body over 32 MB is now a 413, before any handler reads it.
  Raise or lift it with `:wagoe/http {:max-request-body <bytes or nil>}`.
- **Multipart uploads had no size limit** (BOU-641): over 10 MB per file or 100 parts is now a 413.
  Raise it with `:wagoe/router {:multipart {:max-file-size … :max-file-count …}}`.
- **Multipart bodies were not decoded unless a route declared `:parameters :multipart`** (BOU-638): storage uploads and the CSRF
  token of a file-upload form read nothing. `:public` routes are not decoded; a workaround elsewhere can go.
- **An application module's `:job-handlers`, `:http` and `:routes` were dropped** (BOU-636): its graph is now taken whole, like a framework module's.
  Refs added to `[:wagoe/job-registry :handler-maps]` as a workaround can go.
- **Every admin page answered 500 after `wagoe add admin`** (BOU-637): the admin now fills unset settings from its defaults.
  No action needed; an empty allowlist shows no entities until you add some.
- **Storage mangled a nested `:path`** (BOU-639): local storage flattened `products/42` to `products42`, S3 and GCS kept `..`.
  Files stored that way stay where they are; new uploads keep their directories.
- **A column the builder added to an existing table had no CHECK or UNIQUE** (BOU-632): an added enum gets its CHECK
  (not on SQLite, which cannot), an added `email` or `session_token` its unique key.
- **A PostgreSQL RAISE could log a value or pass for a key conflict, a suppressed exception log one** (BOU-635): a RAISE
  is redacted and never a conflict whatever it claims, suppressed exceptions are redacted, the driver's class named.
- **A direct `(log/error e …)` printed the values a database driver quoted** (BOU-634). Any process that loads the
  database layer now writes every clojure.tools.logging throwable redacted; nothing to do on upgrade.
- **A value a database driver quoted could still reach Sentry, a trace or a failed job** (BOU-633). Observability now
  redacts it wherever it reports, traces or logs an exception; nothing to do on upgrade.
- **On a PostgreSQL in another language, re-keying a referenced row answered "A referenced record does not exist"**
  (BOU-627), and a refused NOT NULL named no field. Both are read from the server's fields now; nothing to do on upgrade.
- **A library calling next.jdbc directly could still report a refused value to the error reporter** (BOU-630). The
  platform redacts every exception it reports; nothing to do on upgrade.
- **An RPC request body the service could not decode escaped as a 500** (BOU-625). It is a 400 naming the problem, and
  the client logs what answered when a reply is not an envelope.
- **An error reporter or stack trace could still show a refused value from the driver's exception** (BOU-628). The
  platform now attaches a cause without the values; nothing to do on upgrade.
- **A refused write could log the values it carried: PostgreSQL's whole row on a CHECK or NOT NULL** (BOU-626). Data
  and integrity errors now log their SQLState and constraint; PostgreSQL connections set `logServerErrorDetail=false`.
- **A connection that served a tenant kept that tenant's `search_path` for whoever used it next** (BOU-624). Upgrade if
  you use `:wagoe/tenant` on PostgreSQL; a transaction opened inside a tenant scope now joins it rather than committing.
- **A 409 for a constraint violation logged the submitted value, and a raw-SQL delete or re-key of a still-referenced row
  said the reference was missing** (BOU-623). Devtools no longer calls a refused statement a connection failure.
- **Adding the tenant→`auth_users` keys on PostgreSQL blocked writes to `auth_users` while it checked the table**
  (BOU-614). It is now added `NOT VALID`, waiting at most 5s for its lock, then validated; nothing to do on upgrade.
- **Validation snapshots recorded a lazy sequence as `"clojure.lang.LazySeq"`, so its contents were never compared**
  (BOU-619). Re-record affected baselines with `UPDATE_SNAPSHOTS=true`; a missing baseline now fails.
- **Dependencies with known vulnerabilities, two of them critical, are pinned to fixed releases** (BOU-618): BouncyCastle
  1.86, Jetty 12.1.14, jackson 2.22.3, log4j-api 2.26.1, commons-lang3 3.21.0. Upgrade to pick them up.
- **The Redis event bus could acknowledge an event no handler saw** (BOU-600) when `stop!` or the last `unsubscribe!` ran
  mid-poll. Such an event now stays pending for a live consumer to reclaim.
- **`wagoe-admin` record navigation**: previous / next on the edit page now also work from the list's row chevron and a ⌘-clicked title (the links carry `return_to`), and from inside a field with ⌥↑ / ⌥↓ — the page opens with the cursor in the first field, where `[` and `]` are typed rather than obeyed.
- **`wagoe-admin` tests**: running the admin suite without `:test/pg` (or, on a Mac, without `:test/pg-mac`) now fails with the command to use instead of a `ClassNotFoundException` at compile time.
- **Hard-deleting a user still in a tenant succeeded and left orphaned memberships** (BOU-611, BOU-612). Membership rows
  now go with a revoke or tenant delete; boot and `bb migrate up` add the keys, not while orphans they name remain.
- **Tables built from Malli failed on MySQL, and `create-index-if-not-exists!` failed when run twice there** (BOU-607):
  `CREATE INDEX IF NOT EXISTS`. Where the adapter lacks it, an index already there counts as created.
- **A hard delete refused by a foreign key answered 409 instead of `:hard-deletion-not-allowed`** (BOU-450), on every
  database.
- **Admin search, admin text filters and the user audit email filters failed on SQLite and MySQL** (BOU-450): they
  emitted `ILIKE`. They ignore case on every database now. `build-search-where`/`build-filter-where` take the adapter first.
- **Tenant jobs ran in the public schema** (BOU-605). `process-tenant-job!` now switches to the tenant's schema on PostgreSQL;
  re-run tenant jobs whose writes landed in public.
- **SQLite enforced foreign keys on one pooled connection in five; MySQL ran most connections without strict mode or UTC**
  (BOU-606). Session settings now reach every connection. Check SQLite data written since for orphaned rows.
- **`migrate up` failed on MySQL in geo and workflow, and every later run did nothing while reporting success** (BOU-544).
  Workflow ids, entity types and states are now capped at 255 characters. If a failed run left a `schema_migrations` row with id -1, delete it.
- **`ITenantSchemaProvider` promised row-level tenancy for non-PostgreSQL databases** (BOU-449). Tenancy is PostgreSQL-only, as boot already enforces; nothing to do.

## [1.0.1] — 2026-10-07

### Fixed

- **Error codes are `WGE-NNN`, not `BND-NNN`** (BOU-603). Same numbers; `bb guide error` and MCP `explain-error`
  still accept the old spelling, but update anything that matches on `BND-`.
- **`source .env && clojure -M:repl` failed with a missing JWT_SECRET** (BOU-601): `wagoe new` now writes `export` lines.
  In an older project, add `export` to each `.env` line or use `set -a; source .env; set +a`.
- **`wagoe new my-app` wrote `my_app.*` namespaces, so `bb check` failed on a fresh project** (BOU-602). They are `my-app.*` now;
  existing projects keep working and `bb scaffold` follows whichever the project uses.
- **The AI scaffolder's system prompt said the API is camelCase and named a namespace that does not exist**,
  `wagoe.shared.core.utils.case-conversion`. It says kebab-case and `wagoe.core.utils.case-conversion`, as `bb guide` does.

## [1.0.0] — 2026-09-28

### Breaking

- **Every JSON error body is `{"error": {"type": …, "message": …}}`** (BOU-586); refused input is `validation-error`.
  Read `error.type` and `error.message`; `details` and `correlation-id` moved inside `error`.
- **A scaffolded API refuses a delete or move below `--min` with 409 `conflict`** (BOU-589), as the admin does; it was 400.
  Read 409 where you read 400 for it. Regenerated service files only; an existing module keeps its 400.
- **A write a unique or foreign key refuses is 409 `conflict` naming the field** (BOU-590), on H2, SQLite and PostgreSQL;
  it was a 500. A scaffolded API's missing reference was 400: read 409. `wagoe.platform.database` throws `:conflict`.

### Added

- **`workflow_instances.entity_uuid`** (BOU-589): the entity id as a UUID, NULL when it is not one, indexed.
  Join on it instead of casting `entity_id`; `migrate up` adds it, rewriting the table once on PostgreSQL.

### Added

- **The seeder fills in `id`, `created-at` and `updated-at`** (BOU-588), and a child names its parent
  by a symbolic id: `:id :invoice/acme` on the parent, `:invoice-id :invoice/acme` on the child.
- **`bb db:seed` runs where `bb db:reset` does: dev, test and acc** (BOU-588); `local` is refused, `acc` allowed.
  `bb db:seed path/to/file.edn` now seeds that file; it ignored the path.
- **`bb scaffold generate` and `entity` add a commented example per entity to `resources/seeds/dev.edn`**
  (BOU-588). Existing seeds are kept; uncomment an example to seed it.

### Fixed

- **The admin answered a duplicate unique value with "Failed to create Invoice"** (BOU-590); the form marks the field.
- **Dev on `HTTP_PORT=3200` logged "searching ports 3000-3099"** (BOU-590). The log names the port requested and
  the port bound, and the range only when the requested port was taken.
- **`bb doctor` missed a user module switched on in `:extra-modules`, and failed an unset `REDIS_PASSWORD`** (BOU-591).
  It checks `JWT_SECRET` for it now; an optional variable like that is a warning.
- **`bb setup --prod true … --ai-provider x` exited 1** (BOU-591); it writes the rest and leaves AI out of prod.
  A setup that writes no prod config now says to run `bb setup --prod true`.
- **`bb db:seed` says what its hooks did**, "Started 3 workflow instances (invoice-workflow)" (BOU-591).
  A seed hook returns that line; one from an older module is only named.
- **The workflow boot put the BOU-581 unique index on `workflow_instances` in production** (BOU-589). It changes
  that table only in dev, test and acc now; elsewhere it warns, so run `bb migrate up`.
- **Admin toasts named one record in the plural**, "Invoices created successfully" (BOU-589). One record is singular now,
  and translated; set `:label-singular` where `:label` made singular is wrong.
- **A workflow transition answered `"available-transitions": null`** (BOU-589), in the workflow API and a scaffolded
  `/:id/transition`. Both now list what the caller may do from the new state.
- **`GET /web/admin/workflows/<id>` answered 500 for an id that is not a UUID** (BOU-586); it is a 404 now.
- **An unknown admin entity answered 500** (BOU-586); it is a 404. Admin throws `:not-found` and `:validation-error`
  where it threw `:entity-not-allowed` and `:cannot-create-split-table-entity`.
- **A non-`ex-info` failure in a handler answered the dev `missing-error-type` diagnostic** (BOU-586); it is a typed 500.
- **Audience 422s sent the whole Malli schema in `details`** (BOU-586); they send the fields' messages.
- **The MFA endpoints sent an exception's text in a 400** (BOU-586); that failure is a 500 that says nothing.
- **The search API ignored the body it was sent** (BOU-586): indexing answered 500, and a search ran for "".
- **Profile preferences, password and MFA setup answered 500** for bad input or a deleted user (BOU-586); 400 or 404 now.
- **The audit log page answered 500 on H2** (BOU-586).
- **`bb db:reset` kept users, sessions and tenants** (BOU-585); it now drops what the app owns, then migrates.
  Only in an explicitly named `dev`, `test` or `acc`, confirmed by the database name; prod changes through migrations.
- **`bb db:reset --help` ran the reset** (BOU-588). Every `bb db:*` task now prints usage for `--help`;
  a reset that drops the users says to run `bb create-admin`.
- **`bb guide database` said the API is camelCase and named a namespace that does not exist** (BOU-588).
  Every `bb guide` topic now matches the code, and `bb guide seed` explains the seed file.
- **Every boot logged each full CREATE TABLE at INFO** (BOU-588); DDL is DEBUG now, and outside dev one line
  says the dashboard is off. Copy the `migratus.database` logger from `wagoe new`'s `logback.xml`.
- **`bb setup --prod true` named variables prod does not read** (BOU-585). Its next steps now list what the prod config reads.
- **`bb ai admin-entity` and `bb scaffold ai` took yes with no terminal** (BOU-585); they now refuse.
  `--force` no longer prompts; in scripts pass `--yes` or `--force`.
- **A `bb scaffold` wizard's `Command:` line did not paste back** (BOU-585); it is now shell-quoted.
  Quote a `--workflow` spec yourself: unquoted, its `>` is a shell redirect.

## [1.0.0-rc-4] — 2026-09-28

### Breaking

- **One workflow instance per workflow and entity** (BOU-581); a second start returns the first. `migrate up`
  refuses a table that already has duplicates, naming them: keep one of each, then migrate.
- **Routes now require login unless `:public true`** (BOU-568). Mark any route that
  must answer anonymous callers — a webhook, a public page — with `:public true`.
- **`sortable-th` and `pagination` swap `outerHTML` by default** (BOU-386), so table refreshes stop nesting a
  duplicate container. If your handler returns only the target's contents, pass `:hx-swap "innerHTML"`.
- **Workflow's tables ship as a migration, timestamps as `TIMESTAMP WITH TIME ZONE`** (BOU-502).
  Stop all replicas and run `migrate up` before starting this version; seed timestamps as `#inst`.
- **`:wagoe/logging :level` now sets Logback's root and `wagoe` loggers** (BOU-528), over `logback.xml`.
  Set `:level`/`:root-level` as wanted; copy `logback.xml`, `:provider :slf4j` and `:mcp` `:jvm-opts` from `wagoe new`.
- **`register-user` throws `:validation-error` for a password-policy refusal** (BOU-552), not
  `:password-policy-violation`. Match on the new type; `:violations` is unchanged.
- **Redis with no host fails the boot outside dev and test** (BOU-579), where it connected to localhost.
  Set `REDIS_HOST` for events, cache, jobs and realtime, even if Redis runs on the same machine.
- **The workflow API speaks kebab-case JSON, and a refused transition answers `{"error": {…}}`** (BOU-579).
  Send `workflow-id`, `entity-type`, `entity-id`; read `current-state`, and drop checks on `success`.
- **The workflow API answers 401 without a session** (BOU-561); it was open. Send a session or
  bearer token. The auth middleware's own 401 now has a JSON body; it had none.
- **Scaffolded APIs and list pages require a signed-in user** (BOU-539). Pass `--public-api` to
  open them; for older modules, regenerate `shell/*http.clj` or add the guards by hand.
- **Scaffolder `date` fields are a `DATE`, not a timestamp** (BOU-547). Use `datetime` for a timestamp;
  regenerate an older module's `shell/*persistence.clj` before adding a `date` field to it.
- **Scaffolder field specs refuse an unknown modifier, and `required` with `optional`** (BOU-535).
  Fix any script that passes one; `indexed` now writes an index and `optional` is honoured.
- **`bb setup` exits 1 on a closed stdin instead of accepting every default** (BOU-404).
  A script driving the wizard must pass flags: `bb setup --database sqlite`.
- **`bb setup` in an existing project creates no missing config file** (BOU-404). Pass `--prod true`
  to have it write `resources/conf/prod/config.edn`.
- **`bb setup --prod true` changes prod only** (BOU-577), merging into an existing prod config; dev
  and test are left alone; it refuses `--payment mock` and `--ai-provider`. Run without `--prod` for dev.
- **Admin hard-deletes by default, and a parent with has-many rows is refused unless `:on-delete :cascade`** (BOU-563).
  Set `:soft-delete true` where you relied on `deleted_at`, and `:on-delete :cascade` where children should go.
- **An unknown or misplaced admin entity-config key stops startup** (BOU-563). The error names
  the path; move or remove the key.

- **`:wagoe/payment-provider` has no default provider, and `:mock` boots only in dev and test** (BOU-564).
  Set `:provider` explicitly; use `:stripe` or `:mollie` in every other profile.
- **`:wagoe/tenant` refuses to boot on SQLite, and on H2 without `:allow-h2? true`** (BOU-576).
  Use `:wagoe/postgresql`; a test profile on H2 adds `:allow-h2? true` under `:wagoe/tenant`.
- **Tenant slugs, schema names, memberships and invite tokens are unique in the database** (BOU-576).
  Boot stops, naming the table, if rows already duplicate one; remove the duplicates first.

### Added

- **`bb scaffold generate|entity --workflow 'status:entered>delivered>paid'`** (BOU-569). The status
  becomes a workflow that API and admin rows both start, moved by `POST /<entities>/:id/transition`.
- **`bb scaffold entity --belongs-to invoice --min 1`** (BOU-578). The invoice API creates its line items
  in the same request and transaction, refuses fewer, and the admin gets `:min`.
- **`bb scaffold subscriber --module-name m --event :admin/entity-created`** (BOU-578). Writes an event
  subscriber component, its handler and test, started when the event bus is on.
- **`GET /api/v1/workflow/instances?entity-type=invoice&entity-id=<id>`** (BOU-581) finds an entity's
  workflow instances, which answered 405.

### Fixed

- **`bb scaffold field --required` failed the repository and workflow tests `generate` wrote** (BOU-581).
  It now gives their rows a value; regenerate those tests, or add the field to them by hand.
- **A scaffolded GET left out the children POST created, and the workflow instance** (BOU-581). New
  modules return both, and the list takes `?include=`; regenerate a module to get it.
- **CLI polish** (BOU-580): every `wagoe` command answers `--help`; config keys `bb setup`, `bb scaffold
  integrate` and `wagoe add` append follow the file's indentation; `bb ai` help lists Replicate's variables.
- **The `(go)` box shows the dev dashboard URL** at the port it bound, and `bb ai admin-entity` names only
  the config steps still missing (BOU-580).
- **An admin event's `:id` was a string on SQLite and a UUID on PostgreSQL** (BOU-579). It is a UUID
  for a UUID id column on both; drop any string handling in subscribers.
- **`migrate up` created tables for modules that were not switched on** (BOU-579). It now migrates
  only the modules in `:active`; tables it already created stay, and nothing re-runs.
- **`migrate up` failed on a database that had never booted** (BOU-576). Nothing to do; an
  applied database runs nothing new.
- **The tenant API answered `400 {"error":null}` on success and 500 on not-found** (BOU-576).
  Each route answers with the tenant or a typed 400/404/409; a taken slug is now 409, not 400.
- **Membership reads and updates answered 500** (BOU-576); their timestamps could not be encoded.
- **A new tenant could take a deleted tenant's slug, and with it that tenant's schema and data** (BOU-576).
  A slug is now never reused; upgrade if you delete tenants.
- **`bb setup` and `bb agents:update` ran the `wagoe` on PATH, which could be an older release** (BOU-577).
  Both now use the wagoe-cli wagoe-tools pins; copy `agents:update` from a new project's bb.edn, then run it.
- **`wagoe add devtools` reads the dashboard port from `DASHBOARD_PORT`** (BOU-577), default 9999.
  Existing projects can replace the literal port with `#long #or [#env DASHBOARD_PORT 9999]`.
- **Scaffolded migrations lost their indexes on SQLite and failed on PostgreSQL and MySQL** (BOU-569).
  Add `--;;` to older ones; an existing SQLite database needs a new migration creating the missing indexes.
- **`bb scaffold ai --help` answered "Unknown option"** (BOU-569). It prints the usage.
- **`bb db:seed` put a seeded delivered or paid row's workflow in its first state** (BOU-578). State it in
  the seed row (`:status :delivered`); the instance starts there.
- **`bb scaffold` help pointed at commands a project lacks, and `entity --help` printed the global help**
  (BOU-578). Every `--help` now runs in a generated project; `scaffold ai --dry-run` no longer asks.
- **`bb ai admin-entity` refused an unknown key without naming the valid ones** (BOU-578). It lists them.
- **An admin create required hidden and defaulted fields, and a 422 marked no field** (BOU-570).
  Drop `:required false` workarounds; required textareas and selects now carry `required`.
- **`bb ai gen-tests` wrote tests that did not compile, and `bb ai admin-entity` invented keys** (BOU-572).
  Both check before writing. Copy the new `.githooks/pre-commit`: it blocks on lint as `bb check` does.
- **`bb setup` told you to copy `.env.example` over an existing `.env`** (BOU-573), replacing `JWT_SECRET`.
  It now names only the variables `.env` lacks.
- **A generated AGENTS.md listed modules already in deps.edn as ones to add** (BOU-573). `wagoe add` and
  `bb setup` now keep its module section in line; run `wagoe agents update` in an existing project.
- **`wagoe add` and `bb setup --prod true` left prod behind** (BOU-564). Both now bring every
  profile the project's modules; re-run `wagoe add <module>` for one prod lacks.
- **`wagoe add payments` wrote the mock provider, which accepts any webhook as paid, into prod** (BOU-564).
  Remove `{:provider :mock}` from your prod `config.edn`; stand-ins now stay in dev and test.
- **A generated project ran every test twice, and `wagoe add events` needed Redis in dev** (BOU-564).
  Replace `tests.edn` with one suite, and set `:wagoe/events {:provider :memory}` in dev.
- **A scaffolded API's 400 had empty `details`** (BOU-564). It now names the field; JSON keys are
  kebab-case. Regenerate `shell/*http.clj` for older modules.
- **`bb ai admin-entity` cut EDN off, printed empty errors, guessed types and dropped relations** (BOU-567).
  It types from your migrations and writes new files to every profile (`--force` overwrites); Replicate defaults to `anthropic/claude-opus-4.6`.
- **`bb create-admin` looped forever on one piped password** (BOU-565). Pipe the password once;
  closed stdin and repeated bad input now exit 1, and schema logging no longer reaches stdout.
- **A `WAG_ENV=prod` boot searched for a free port as if in development** (BOU-566). Prod now binds
  the configured port or fails; the conflict warning only fires when the port changed.
- **`bb setup` overwrote dev and test config and `.env.example`** (BOU-404, BOU-532). It now changes
  only what you answer, lists each change first, and refuses rather than write a lossy merge.
- **`bb scaffold generate --audit` and `--pagination` are removed** (BOU-483). No generator read
  them. Drop them from any script that passes them.
- **`bb scaffold ai` refuses unknown flags** (BOU-490). Quote the description, or put `--` before
  one that starts with `-`.

### Fixed

- **An admin entity's `:hide-fields` could un-hide password hashes and API keys** (BOU-562). Detected
  secrets now stay hidden and out of list, search and edit fields. Upgrade admin.
- **Creating a scaffolded entity with an enum field answered 500** (BOU-562). Regenerate
  `shell/*persistence.clj`, or copy `enum-fields`, `->row` and `->entity` from a new module.
- **Scaffolded repository tests asserted nothing about the database** (BOU-562). New ones
  round-trip a row on H2; `check:placeholder-tests` now flags a `testing` with no assertion.
- **`bb scaffold ai` named one description's module differently per run** (BOU-562). The module
  is named after the first entity, and a dry run's parse is reused; `--fresh` parses again.
- **`bb scaffold integrate` and `bb quickstart` wrote an unused `:base-path`, integrate a lone `}`**
  (BOU-562). Delete `:base-path` from your `:wagoe/<module>` keys.
- **The scaffolder's next steps named a test namespace that does not exist** (BOU-562). No action needed.
- **`bb scaffold field` told you to edit persistence transforms that do not exist** (BOU-562). It now
  names the one edit an enum needs, `enum-fields`.
- **`bb scaffold ai`'s summary ran a field's name into its type** (BOU-562). No action needed.
- **The generated SKILL.md said `integrate` writes nothing** (BOU-562). Copy
  `.claude/skills/wagoe/SKILL.md` from a new project into yours.
- **`bb scaffold ai --dry-run` wrote every file** (BOU-490). It is dry now, and an unknown flag
  is refused instead of being sent to the model. Upgrade wagoe-tools.
- **Field errors were not tied to their input for screen readers** (BOU-398). Inputs with errors now
  carry `aria-invalid` and `aria-describedby`; hand-built fields can use `ui/describe-input` and `ui/field-errors`.
- **`bb db:status`, `bb guide next` and devtools looked for migrations in `resources/migrations/`** (BOU-489).
  They now use `migrations/`, the directory the migrator reads, and report a split between the two.
- **`/health/ready` showed database and cache exception messages** (BOU-558). The body now says
  `unreachable`; the reason is logged at WARN. Upgrade platform if readiness is public.
- **MFA and storage upload APIs returned the raw exception message** (BOU-557). They now answer the
  platform's generic 500 and log the cause; MFA without a user answers 401. Upgrade user and storage.
- **Password hashes, MFA secrets and session tokens were written to the log** (BOU-556). Nothing
  to rotate; purge application logs you retain.
- **User admin, profile, MFA and workflow pages showed exception messages** (BOU-555). They log
  the exception and show a generic error. Upgrade user and workflow.
- **Open redirect after login via `?return-to=/\evil.com`** (BOU-553). Backslashes, control
  characters and encoded slashes are refused, in admin's `return_to` too. Upgrade user and admin.
- **`/web/register` answered 500 on a rejected password or a taken email** (BOU-552). It re-renders
  the form; `POST /api/v1/users` answers 400 for a password containing the email. Upgrade user.
- **A generated module's first-entity API answered canned stubs** (BOU-539). It now
  calls the service; regenerate `shell/http.clj` or copy `api-routes` from a new module.
- **A reference to a missing row answered 500** (BOU-540). Admin create and update show it on the field;
  scaffolded repositories raise a `:validation-error` (400). Regenerate `shell/*persistence.clj`.
- **Scaffolded repository updates kept `updated-at` and sent an empty `SET`** (BOU-547).
  Update sets it and refuses an empty change; regenerate `shell/*persistence.clj`.
- **Admin offered a tenant create that could never succeed** (BOU-534). It is now
  off via `:permissions {:create false}`; create tenants with `POST /api/v1/tenants`.
- **`clojure -T:build uber` failed on macOS and Windows in generated projects** (BOU-549).
  Copy the LICENSE/NOTICE `:exclude` patterns from `wagoe new`'s `build.clj` into yours.
- **An uberjar's `migrate` ran only one library's migrations** (BOU-543). Upgrade platform with
  the other libs and rebuild; move your own lib's manifest to `wagoe/migration-paths/<lib>.edn`.
- **`bb quickstart` said Complete after its sample module failed** (BOU-545). It now names
  the failed step; the scaffolder also retries a dependency-fetch failure once.
- **CI's dependency retry gave up after 2.5 minutes** (BOU-548). Maintainers only: it waits 5
  now, and stops clearing `*.lastUpdated` markers, which tools.deps never reads.
- **Scaffolded repositories failed every create and update on H2** (BOU-497).
  Regenerate `shell/persistence.clj`, or drop `sql/format` and `:returning`.
- **Scaffolded list page showed only ids** (BOU-486). It now has a column per
  declared field; regenerate or edit `core/ui.clj` in existing modules.
- **Admin create failed with a generic banner on a NOT NULL column the form leaves out** (BOU-494).
  The create page now names the column; give it a default or make the field editable.
- **`bb scaffold integrate` and `wagoe add` skipped the prod config** (BOU-529).
  Both now write every profile; re-run integrate, or copy a `wagoe add` key into prod.
- **`bb ai admin-entity` rejected an answer in an ```edn fence** (BOU-493). Any
  fence is accepted now, and a parse failure names the real error.
- **`bb ai explain`, `gen-tests` and `sql` are marked experimental** (BOU-511..513).
  `explain` prints the error's own BND code and `Fix:` text first.
- **install.sh could not recover from a failed sdkman download** (BOU-525). A
  retry now clears the partial install; an existing sdkman is detected.
- **install.sh failed when GitHub's API rate limit was used up** (BOU-559). It
  now finds the latest release without the API; no action needed.
- **MCP verify never ran a generated project's tests** (BOU-520). It now focuses
  the module's test namespaces; a module with none reports `no-tests`.
- **A refused inline edit lost the offset of a repeated local time** (BOU-523).
  Resubmitting it no longer moves the value by the DST hour.
- **An uberjar dropped every `#include` in its config** (BOU-563). Includes now resolve inside the
  jar, and a missing one stops startup naming the file.
- **Admin showed epoch-millis timestamps as raw numbers** (BOU-563). They render like ISO text.
- **Admin timestamps were shown and entered in UTC** (BOU-523). They now use the
  browser's zone, else `:time-zone` in `:wagoe/settings`, else Europe/Amsterdam.
- **Admin forms answered 500 on an unreadable value and stored "forty" as NULL**
  (BOU-521). They now show a field error; a `:date` must be `YYYY-MM-DD`.
- **Scaffolded timestamp columns broke on H2 and shifted on PostgreSQL** (BOU-522).
  New modules use `TIMESTAMP WITH TIME ZONE`; existing tables are unchanged.
- **MCP `describe-module` missed root and dotted-namespace modules** (BOU-516).
  Any directory under `src/` with a `ports.clj` is now found.
- **Admin forms shifted zone-less timestamps on non-UTC servers** (BOU-519).
  The stored wall time is now shown and saved back unchanged.
- **CI could not start an S3 endpoint** (BOU-518). MinIO withdrew its public
  images; the storage job now uses a pinned `adobe/s3mock`.
- **`bb check:jdk` passed a `.tool-versions` that pinned another JDK** (BOU-488).
  It now reads the asdf spelling and requires the file to name one.
- **Registry macros needed a hand-written `:lint-as`** (BOU-503). Run
  `bb lint:imports` once and commit `.clj-kondo/imports/`; the entry can go.

### Added

- **An admin parent with a has-many `:min` is created with its first children** (BOU-570). One form,
  one transaction; fewer than `:min` is refused. Add `:editable true` to the has-many entry.
- **Workflow guards see the instance, and can load its entity** (BOU-571). Declare `:guards` and an
  `:entity-loader` on the workflow; old guards still get the context. Workflow config is just `{}`.
- **The scaffolder writes admin config** (BOU-562). With the admin on, `generate` and `entity` add each
  entity's file (never over an existing one), allowlist entry and `#include`, with secret columns hidden.
- **Admin writes publish lifecycle events** (BOU-492). With `:wagoe/events` on,
  subscribe to `:admin` for `:admin/entity-created`, `-updated` and `-deleted`.
- **Admin shows workflow state and keeps a has-many `:min`** (BOU-563). Add `:workflow
  {:entity-type :invoice}` to an entity, or `:min 1` to a has-many entry.
- **Admin foreign keys are a select over the parent's rows** (BOU-563), while they fit one page.
- **Modules with several entities** (BOU-497, BOU-514). `bb scaffold entity
  --belongs-to invoice` adds one; `scaffold ai` and MCP now generate them all.
- **Scaffolder `default=<value>` field modifier** (BOU-494). Required enums now
  default to their first value in newly generated migrations.
- **Admin: add a child from an editable has-many** (BOU-491). The panel links to
  the child's create form with the foreign key prefilled.
- **Admin detects has-many from foreign keys** (BOU-481). Detected panels are
  read-only; an explicit `:has-many` entry for the same child replaces them.
- **`bb setup` writes a prod profile** (BOU-499). Set the `#env` variables it
  names (`bb doctor --env prod --ci` lists the unset ones) before deploying.
- **`bb lint:imports`** (BOU-503). Imports the clj-kondo configs your
  dependencies export; generated projects ship the `.clj-kondo/` it needs.
- **MCP `describe-module` found no modules in a generated project** (BOU-516).
  The project module graph now lists the application's own modules.
- **MCP `scaffold-module` reported `fail` on its own output** (BOU-515). The
  FC/IS step no longer treats a generated test namespace as core code.
- **`bb db:reset` prompted twice, so `echo y |` reported success over a reset
  that never ran** (BOU-500). One prompt now, and failures are propagated.
- **`bb scaffold` and `bb create-admin` help were wrong** (BOU-496, BOU-501).
  Replicate is listed, and the password can come from stdin.
- **The dashboard's Request Inspector captured nothing** (BOU-506). It now
  records under the `:dev` profile; no config change needed.
- **The dashboard reported `0 applied` migrations** (BOU-507). Applied
  migrations are listed even when their files are not on the classpath.
- **Security Status rendered a blank password tile and policy card**
  (BOU-510). Both now say when no policy is configured.
- **The Schema Browser showed no application schemas** (BOU-509). All
  `*.schema` namespaces are listed, keyed as `:wagoe.user.schema/User`.
- **Dashboard pages reported `0 components` outside the REPL** (BOU-508). The
  Config Editor is read-only there; start with `(go)` to edit.
- **The Schema Browser's example value ran to hundreds of lines** (BOU-517).
  Collections are bounded and the example is capped.
- **A field named in `:readonly-fields` still rendered as a writable input**
  (BOU-498). Drop any `:editable-fields` you added to work around it.
- **Date and datetime fields rendered empty** (BOU-504). They now show the
  stored value, seconds included.

## [1.0.0-rc-3] — 2026-09-21

### Breaking

- **`bb scaffold generate --cli` is removed** (BOU-479). It named an interface
  the scaffolder has never generated. Drop it from any script that passes it.

### Fixed

- **Workflow transitions with `:required-permissions` were always refused**
  (BOU-478). The actor was read from a request key nothing has set since
  BOU-373.
- **Workflow POSTs answered 500 to a malformed body** (BOU-478). The routes now
  declare their body schema, so a bad request is a 400.
- **Generated services reached their repository reflectively** (BOU-478). They
  call the protocol functions now; regenerate or replace `(.find-by-id repo id)`
  with `(ports/find-by-id repo id)`.
- **`bb scaffold generate` ignored `--http` and `--web`** (BOU-479). Use
  `--no-web` to skip `core/ui.clj` and `shell/web_handlers.clj`, which were
  written into every module with nothing mounting them.
- **A scaffolded module's web page now serves its own rows** (BOU-484).
  `web-routes` mounts the generated handler; new projects declare `hiccup`.
- **`i18n/render` accepts a nil `t-fn`**, rendering each marker as its key name
  (BOU-484). Callers no longer need their own fallback.
- **Multi-word entities lost their word boundaries** (BOU-480). `InvoiceLineItem`
  scaffolded table `invoicelineitems`; it is `invoice_line_items` now.
- **Generated persistence queried the wrong table name** (BOU-486). It used the
  PascalCase entity (`:Products`) where the migration created `products`.

### Added

- **`:migrate-on-start?` on the database config** applies pending migrations at
  boot (BOU-485). Set in generated dev/test configs; off elsewhere, so nothing
  changes for an existing app.
- **`--field x:relation:references=entity`** scaffolds a foreign key (BOU-480):
  an `<x>_id` column, `REFERENCES`, and an index. `on-delete=` defaults to
  `cascade`.

## [1.0.0-rc-2] — 2026-09-20

> **One more Breaking entry than rc-1 froze** (BOU-433). The list went from three
> to four: a `:wagoe/*` key in `:active` that nothing assembles now fails the boot.
> It is here rather than in `1.0.0` so it is exercised before the tag, which is what
> the freeze asks of a break that has to land. Nothing else was added to the list.

### Breaking

- **A `:wagoe/*` key in `:active` that nothing assembles now fails the boot** (BOU-477).
  Give a module `:enabled? true`; name your own settings blocks in `:wagoe/config-keys`.

### Added

- **`bb test:services` starts the Redis and MySQL the adapter sweeps need** (BOU-419).
  `bb test:all` and `bb doctor:env` now name a missing one up front instead of failing mid-run.

### Fixed

- **Admin's `/:entity` answered every sibling module's `/web/admin` route** (BOU-477).
  Web and API routes are now ordered by specificity, so a literal path beats another module's wildcard.
- **`:wagoe/dashboard` in a config started nothing, silently** (BOU-477). devtools
  assembles it, in `:dev` only — the key in any other profile now fails the boot.
- **`:secure-cookies? false` did not drop the `Secure` attribute** (BOU-477).
  Auth cookies over plain HTTP now work in dev; `curl` against a dev server keeps its session.
- **An admin PUT with some of the fields wrote nothing and returned 200** (BOU-477).
  Updates validate the merged record, read JSON bodies, and answer 422 when rejected.
- **An admin field could not be cleared — the old value survived the write** (BOU-477).
  An emptied field is now written as NULL, and emptying a required one is rejected.
- **An admin PUT to an id that does not exist answered 200** (BOU-477).
  It answers 404; it used to validate the form and write zero rows.
- **`--field price:decimal` scaffolded money as a float** (BOU-477). It generates
  `DECIMAL(19,4)` and `decimal?`; a column already scaffolded keeps DOUBLE until you ALTER it.
- **The installer asked for a sudo password to upgrade a bbin that was fine** (BOU-476).
  bbin now installs pinned into `~/.local/bin`; the version gate it could never satisfy is gone.
- **The installer put the wrong directory on your PATH** (BOU-476). It asks `bbin bin`
  instead of assuming `~/.babashka/bbin/bin`, which bbin 0.2.x deprecated.
- **A kebab-case module was scaffolded into an unloadable directory** (BOU-447).
  `bb scaffold generate`/`field`/`endpoint`/`adapter` and `bb scaffold integrate` now use `invoice_line_item/`.
- **`--field status:enum` generated `[:enum]`, which nothing validates** (BOU-447).
  Name the values: `--field status:enum:values=draft,sent,paid` (or `--enum-values` on `bb scaffold field`).
- **`bb setup` wrote a config that could not log in or be read** (BOU-447).
  It now writes `:secure-cookies? false` and the `admin/users.edn` its `#include` names.
- **A rejected password was reported as a missing field** (BOU-447).
  Validation errors now print the rule they broke; only absent keys are listed as missing.
- **Password-policy config reached one validator and not the other** (BOU-388).
  `:require-numbers?` and friends now apply everywhere — a policy you switched off is off.
- **`wagoe version` printed `1.0.0-beta-5` four releases on.** It now reads
  `:cli-version` from the shipped catalogue, which `bb check:versions` gates.

- **17 documented versions were stale.** `bb check:versions` now also reads
  Leiningen coordinates, dependency-table rows and `**Version:**` headers.
- **The installer reinstalled a JVM it already had** when `JAVA_TOOL_OPTIONS` was set
  (BOU-475). On macOS that meant a sudo prompt no piped install could answer.

- **A release could stop half-published** (BOU-433). Each artifact installs to `~/.m2`
  before Clojars, so the run no longer sleeps 30s per library hoping for indexing.

- **`clojure -T:build` needed the network after a version bump.** `bb deploy
  --install-local` primes `~/.m2`; even `clean` used to resolve unpublished coordinates.

## [1.0.0-rc-1] — 2026-09-15

> **The release candidate for `1.0.0`.** The breaking list below is frozen (BOU-433):
> all three ship in `1.0.0` and are exercised here first; nothing further lands as
> Breaking before the tag. Deprecations are deferred to `2.0` — see the
> [Stability policy](https://wagoe.org/docs/stability.html).

### Breaking

- **`:wagoe/user-http-handler` is removed** (BOU-346). It has thrown on init since it was
  deprecated; use `:wagoe/user-routes` with the top-level `:wagoe/http-handler`.
- **Ten methods dropped from the user repository ports** (BOU-366), none of which had a
  caller. Delete them from your implementation; `wagoe.user.ports` lists what remains.
- **An unknown `:provider` on `:wagoe/cache` or `:wagoe/realtime` now throws** (BOU-436).
  It used to fall back to an in-process adapter, so a typo ran a node-local cache or bus.

### Deprecated

- **The `:wagoe/admin` and `:wagoe/auth-user-repository` Integrant components** (BOU-346).
  Drop them from hand-written wiring — `:wagoe/admin` in `:active` stays the module switch.

- **`:provider :in-memory`, `:redis-streams` and `:database`** (BOU-436). One vocabulary:
  `:memory` and `:redis` everywhere, `:db` where a module has one; old names warn until 2.0.

- **`wagoe.jobs.shell.adapters.db/enqueue-in-tx!`** (BOU-433). Call
  `wagoe.jobs.ports/enqueue-in-tx!` on the queue component instead; removed in 2.0.

### Added

- **`service tenant` and `service push` can be called over RPC** (BOU-426). Every other
  service records why it offers nothing remote instead of leaving it unanswered.

- **Published docs cite pull requests, not tickets** (BOU-437). Linear is private, so
  `docs/modules/**` now carries no `BOU-nnn`; `bb docs:lint` fails on one.

- **One roadmap** (BOU-434). The public page listed four shipped features as future work;
  `bb check:roadmap` now fails the build if a roadmap plans what `scaling.adoc` marks shipped.

- **Libraries carry a stability tier** (BOU-432). Eight are `incubating` — published
  and usable, but outside the breaking-change guarantee; `wagoe list modules` shows it.

- **Expired sessions are pruned** (BOU-429). `:wagoe/session-pruner` deletes them
  30 days after expiry; set `:enable-pruning false` to keep the rows.
- **CI runs the `:unit` suite** (BOU-422). The root `test/` tree — two wiring gates among
  them — was executed by no CI job, so a pull request could merge with one of them red.
- **`worker` mode now runs jobs** (BOU-418). Enable `:wagoe/jobs {:provider :memory}`;
  modules contribute handlers, and `:workers {:count 0}` makes a web-only node.
- **Storage's HTTP routes can be mounted** (BOU-421). Set `:expose-http? true`; they carry
  no authorization of their own, so the mounting application must guard them.

### Removed

- **`docs-site/`** (BOU-428). The published site is built from these same `.adoc` sources in
  the wagoe-site repository; this was a second renderer nothing ran.
- **The per-engine `query`, `metadata` and `utils` namespaces under `adapters.database`**
  (BOU-367), plus `config-factory`. Build adapters with `factory/db-context`.

### Fixed

- **The production image built and ran on JDK 17** (BOU-446), while the installer
  demanded 21. Java 21 is the baseline everywhere; rebuild your images.

- **A locally built library jar could carry a previous build's namespaces** (BOU-445).
  `jar` now cleans first; the published artifacts were checked and are unaffected.

- **A pre-release could again outrank a release** (BOU-435). Pre-releases are cut
  from the next minor now; `bb bump` and the publish guard refuse `1.0.1-alpha-1`.

- **`bb upgrade-outdated` under-reported drift** (BOU-474). It read an index that lags,
  hiding the H2, MySQL, PostgreSQL and SQLite drivers; prereleases are no longer offered.
- **The S3 adapter threw on every S3-compatible endpoint** (BOU-444). MinIO, Spaces and
  the like could not be used at all; set `:endpoint` and it works now.
- **Dependencies brought up to date** (BOU-443). 34 coordinates across 34 `deps.edn`,
  jedis 8 and the Google Cloud bundle among them; re-pin if you override any.
- **audience and push ran on older library versions than they were tested against**
  (BOU-442). honeysql, next.jdbc and ring-core now match the rest of the repo.
- **CI fetched 44 artifacts from Maven Central with nothing cached behind them**
  (BOU-441). Maintainers only: `warm-deps` now warms each library's own `deps.edn`.
- **The dev image ignored its own `JAVA_OPTS`** (BOU-438). `-Xmx512m` never applied —
  it ran on 1960MB. Rebuild if you run `resources/conf/dev/Dockerfile`.
- **CI retried a failed dependency download without clearing Maven's record of it**
  (BOU-440). Maintainers only: the isolation matrix stopped failing on resolvable artifacts.

- **Database sessions ran in the host's timezone** (BOU-431). Every alias and launcher
  now sets `-Duser.timezone=UTC`; zone-less columns re-read in UTC.
- **Push, geo and audience timestamps carried no timezone** (BOU-431). A migration
  widens them on PostgreSQL and H2; it assumes the stored values are UTC.
- **The Render and Fly blueprints deployed a container that served nothing** (BOU-439).
  Both now build the root `Dockerfile` and set `ERROR_REPORTING_PROVIDER=no-op`.
- **MySQL could not open a connection, and SQLite reported every table as absent** (BOU-430).
  Upgrade if you run either adapter; SQLite also stopped being given PostgreSQL column types.
- **MySQL sessions ignored their timezone and charset settings** (BOU-367). A `sql_mode`
  MySQL 8 rejects aborted the rest; sessions are UTC again.
- **Configured APNs push never reached Apple** (BOU-427). The generated config wrote
  `:key-file` where the code reads `:key-path`, and half-configured push now refuses to boot
  instead of silently using the mock.
- **`wagoe add reports` and `wagoe add calendar` switched nothing on** (BOU-427). Both had an
  empty config snippet, so the library landed in `deps.edn` and `:active` stayed untouched.

- **CI retried only its first dependency resolution** (BOU-417). Every job that resolves in a
  library directory, and the e2e browser download, retry with backoff now.

- **`wagoe add audience` wrote a config the module rejects** (BOU-427). Its snippet still
  described the wiring BOU-419 replaced; it now names settings, and is booted by a test.

- **Nine modules could not be switched on in a generated project** (BOU-420) — jobs, events,
  push, realtime, reports, calendar, geo, audience and email now ship in its `deps.edn`.

- **`service <module>` now works for nine more modules** (BOU-424). push, calendar, geo,
  realtime, reports, jobs and storage no longer run inside every other service.

- **`:account-tenure` and `:last-active` audiences threw on every database but PostgreSQL**
  (BOU-425). Both compile to a bound date now, so H2, SQLite and MySQL run them too.

- **`wagoe add push` gave you a module whose tables were never created** (BOU-423). Its
  migrations ship a manifest now, so `bb migrate up` finds and applies them.

- **The audience module could not boot** (BOU-419). `IUserDataSource` had no implementation
  and nothing wired the service; enable `:wagoe/audience` and it segments your users table.
  Its routes require an admin session, and are not mounted without the user module.
- **Stored audiences resolved to the wrong users** (BOU-419). Filters lost their keywords
  through JSON, so a saved segment compiled to a constant instead of its SQL clause.
- **Audience could not run on PostgreSQL or SQLite** (BOU-419). Its JSONB columns rejected
  the string parameter, and its DDL was H2-only.
- **Composed audiences could not find the segments they name** (BOU-419). Composition refs
  lost their keywords through JSON, so a saved composition answered :audience-not-found.
- **Audience caching never hit** (BOU-419) — the TTL decoded to nil on PostgreSQL, and the
  timestamp was read in the wrong zone on SQLite and MySQL. Every resolve recomputed.
- **Scheduled pushes were never delivered** (BOU-418). `schedule-push!` enqueued into a
  nil queue and no registry held its handlers; enable `:wagoe/jobs` and both are wired.
- **The DB job adapter had no job store** (BOU-418), so its dead-letter queue was lost on
  restart. `:provider :db` creates `job_store` alongside `job_queue`.
- **Local storage let a caller escape `:base-path`** (BOU-421). `../` keys and symlinks read,
  wrote and deleted outside the root. Upgrade if you accept user-supplied keys.
- **Signed storage URLs were never verified** (BOU-421). The download route enforces
  `expires`/`signature`; point `:http-base-path` at wherever you mount the routes.
- **Email's queued mode is wired** (BOU-346). `:wagoe/email-queue` ships over the sender
  you configured, instead of being documented and never built.
- **Configured FCM push no longer throws at boot** (BOU-346). Set `:fcm-credentials`
  `{:project-id … :credentials-path …}`; the old nested `:credentials` never worked.

- **`bb scaffold` reads its options with the same parser the scaffolder runs** (BOU-378).
  One parser decides what `--output-dir` and friends mean; the namespace cannot drift.
- **`bb scaffold integrate` no longer re-indents your whole config** (BOU-359). It adds
  the module key and touches nothing else, on every machine.
- **`bb check:placeholder-tests` now catches a deftest that asserts nothing** (BOU-365),
  and `(= x x)` tautologies. Exempt a stub with `^:wagoe/allow-placeholder`.

## [1.0.0-beta-8] — 2026-09-07

### Fixed

- **`bb setup --ai-provider` or `--database postgresql`/`mysql` made a project that
  could not boot** (BOU-414). Those libraries now ship in the generated `deps.edn`.
- **`bb setup` now closes with what your AI provider needs** (BOU-415) — install and
  pull for Ollama, key URL and export for the hosted three.
- **`bb setup` dropped the dev error enricher `wagoe new` configured** (BOU-416). If
  setup rewrote your config, add `:wagoe/dev-error-enricher {}` under dev `:active`.
- **`bb repl` gave you no prompt to type `(go)` into** (BOU-403). It now starts the
  prompt and the nREPL server; `clojure -M:repl` stays headless for editors.
- **The stability page said the wrong current version** (BOU-413). Its current-version
  cell is now gated by `check:versions` instead of exempted with the rest of the page.
- **The documented `bbin install` pinned a tag that does not exist** (BOU-412). Our
  tags carry no `v` prefix; `cli.adoc` now says so and the gate requires the bare form.

## [1.0.0-beta-7] — 2026-09-05

### Added

- **`SMOKE_TARGET=released`, nightly** (BOU-402). Runs the first-run smoke against the
  published tag as a visitor gets it — beta-5 shipped a broken `(status)` for weeks.

### Fixed

- **`bb scaffold` and `bb scaffold ai` ran a release-old CLI in a generated project**
  (BOU-317, BOU-406). beta-6 injected beta-5; `check:versions` now gates injected pins.
- **`install.sh` blamed your connection for GitHub's rate limit** (BOU-410). It now says
  how long until the limit clears, and honours `GITHUB_TOKEN` for 5000 requests/hour.
- **`bb setup` could not configure Replicate** (BOU-411). Pick it in the wizard, pass
  `--ai-provider replicate`, or ask for it in `bb setup ai`.
- **`check:versions` reads the version claim in prose** (BOU-317). 96 gated locations
  become 105.

## [1.0.0-beta-6] — 2026-09-03

A generated project works end to end. `1.0.0-beta-5` could create one, but the
first commands it told you to run did not: `(status)` was undefined, the module
`bb quickstart` scaffolded answered 404, devtools reached no classpath, and
`bb scaffold ai` died resolving `wagoe-ai`. Most of the 42 fixes are on that path.

**Upgrade if you use JWT auth** — any `Authorization: Bearer` value authenticated
(BOU-374). Two breaking changes besides: modules emit Reitit route data, and a
module's web routes mount under `/web`. The Changed section says what moves.

### Added

- **`examples/shop` — a generated application you can read and run** (BOU-300).
  Regenerated by `bb example:regen`, booted and asserted in CI, so it cannot drift.

- **`wagoe doctor`** (BOU-324). One diagnostic front door — environment, config,
  commands, setup — ending in a single next action.

- **`bb check:error-shape`** (BOU-323). Fails a boundary throw with no `:type`, and
  a `{:success? false}` whose `:error` is not `{:type … :message …}`.

- **`bb check:isolation`, and an isolated build per library in CI** (BOU-304).
  Proves "independently publishable libraries" rather than asserting it.

- **`bb bump <version>`** (BOU-316). Rewrites exactly the locations `check:versions`
  finds, prints a diff, and verifies the result. The README snippet rewrote nothing.

- **`com.wagoe/wagoe-config`** (BOU-306). Config loading and the typed accessors as
  a library, so libraries stop resolving `wagoe.config` at runtime. Makes it 31.

- **`bb scaffold integrate` writes the config key, and `--dry-run` works** (BOU-310).
  That key is the whole registration — no require to add by hand.

- **Scaffolded modules are discovered, and an unknown module key fails the boot**
  (BOU-311). A misspelled key used to look exactly like a working one.

- **The scaffolder emits `shell/module_wiring.clj`** (BOU-309). The one file its own
  integrate step required and it did not write.

### Changed

- **`:wagoe/router` settings now reach the router** (BOU-357). `:adapter` is gone,
  and an unrecognised `:coercion` fails the boot instead of silently giving you Malli.

- **Two routes that can both match a request now fail the boot** (BOU-356).
  `:wagoe/router {:conflicts nil}` restores the old behaviour if you must ship first.

- **Platform has a database port** (BOU-303). Require `wagoe.platform.database` or
  `wagoe.platform.ports.database`; function names and arities are unchanged.

- **Feature flags take the environment as a parameter** (BOU-302). **Breaking:**
  1-arity calls move to `wagoe.platform.shell.feature-flags`.

- **Modules emit Reitit route data; the normalized format is gone** (BOU-331,
  ADR-037). **Breaking:** a route map becomes `["/users" {:get {:handler ns/fn}}]`.

- **A library can serve HTTP without platform knowing it exists** (BOU-330). Routes
  arrive as one collection, and a module names its own `:web-prefix`.

- **A scaffolded module's web routes mount under `/web`** (BOU-330). **Their URLs
  move**, from `/<path>` to `/web/<path>` — the documented contract, finally kept.

- **A generated project's own code lives under its own namespace** (BOU-360).
  Existing projects keep booting: discovery falls back to `wagoe.<module>`.

- **A generated `config.clj` is 63 lines instead of 404** (BOU-326). Each module
  describes its own graph. Nothing to do for an existing project.

- **A healthy project produces no diagnostic noise** (BOU-324). Four checks warned
  about things that are not problems, which teaches readers to skim past the rest.

- **`bb check:fcis` reads code rather than lines, and its requires are an allowlist**
  (BOU-301). A newline between `(` and `throw` no longer hides the call.

- **`check:ports` catches any reach into another module's shell** (BOU-307), not two
  named suffixes. Composition roots stay exempt, since wiring must name adapters.

- **`check:versions` covers documentation as well as source** (BOU-317). 96 locations
  rather than 59 — the ungated half was the half users copy from.

- **`check:branch-protection` also verifies that CI can run at all** (BOU-315).
  A missing `pull_request:` trigger, or a release path that routes around CI.

- **The monorepo's `wagoe.config` is now `wagoe.system-config`** (BOU-306). Two
  namespaces of that name on one classpath shadow each other.

- **One clock read per library instead of eleven** (BOU-302). All private now; every
  call site was already in a shell namespace, so no behaviour changes.

### Removed

- **`wagoe.platform.shell.interfaces.http.middleware`** (BOU-372). A parallel
  correlation-id / logging / exception stack no application ran. Use the interceptors.

- **`wagoe.platform.shell.interfaces.http.routes`** (BOU-358). A second, documented
  route builder nothing wired — and it applied no security stack. Use module contributions.

- **`realtime`'s `UserJWTAdapter`** (BOU-305). It reached into `wagoe.user.shell.auth`
  undeclared and threw from Clojars. Supply your own `IJWTVerifier`.

### Fixed

- **`bb scaffold ai` works in a generated project** (BOU-401). It never resolved
  `wagoe-ai` and died on the classpath; `bb setup ai` failed the same way, silently.

- **An application using both the admin and the search module starts again**
  (BOU-392). Their routes overlap — `/web/admin/search/:index-id` against
  admin's generic `/web/admin/:entity/:id` — and the boot-time conflict check
  refused the pair, so the whole application failed to start. Reitit settles
  those at `search`, taking the literal segment before the parameter one; the
  check now decides a pair at the first segment that separates them instead of
  requiring every segment to. Genuinely ambiguous pairs and catch-alls still
  fail the boot.

- **Admin tables reliably format date and timestamp values** (BOU-382), including
  date-only/zone-less shapes. Set `:date-time-format`; invalid patterns fall back.
- **Static assets revalidate instead of caching blind** (BOU-389). No asset sent
  `Cache-Control`, so a deployed fix could go unseen for days.

- **Form validation errors reach the screen** (BOU-381). htmx discarded the 400
  that carried them, so pressing Create or Save did nothing at all.

- **…and they arrive as one kind of message** (BOU-393). On the create-user and
  registration forms a password error rendered in the form-level panel while the
  email error beside it was a line of inline text, so a single submission
  produced two unrelated styles of complaint. The create-user form is also
  centred rather than pinned to the left edge of the page, and no longer repeats
  the page header's title beneath it.

- **Two tests bound a port they had already released** (BOU-377), failing the
  full suite intermittently. `bb test:all` now names what exited non-zero.

- **The dev dashboard's busy-port fallback never ran** (BOU-377). A busy 9999
  was a hard failure instead of the documented scan to 10009.

- **`(status)` points at the admin UI that is running, and closes its box**
  (BOU-394). In a generated project it named no admin URL at all; in this
  repository's REPL it advertised `/admin`, which 404s — the path was read from
  a config key that never exists, so the fallback was the only route it ever
  took. Both now read the prefix the router actually mounted, and say nothing
  when the admin module is not running. The panel's title row was also three
  characters narrower than the rows beneath it.

- **`(status)` and `(modules)` list modules, not Integrant keys** (BOU-399).
  They filtered the system's keys against a blocklist and reported the rest by
  raw name, so one module arrived as several of its parts —
  `admin-routes, admin-schema-provider, …` rather than `admin`. That is the
  shape BOU-319 replaced elsewhere; this copy never got it, and now shares the
  one implementation. Devtools' own components no longer count as modules
  either: you did not add the tool you are asking through.

- **A security test rejected one run in a hundred** (BOU-377). It searched the
  response for `"120"`, which the random correlation-id UUID sometimes contains.

- **The brand logo is Wagoe's** (BOU-379). The four assets behind `brand-logo`
  were renamed to `wagoe-*` but still drew the Boundary mark and wordmark. The
  dark variant was not lighter than the light one, and `:variant :icon` was
  byte-identical to the full lockup. `bb check:no-boundary` cannot see artwork.

- **The dev dashboard names your database instead of its Java class** (BOU-396).
  The Environment panel read `class wagoe.platform.shell.adapters.database.` …
  `PostgreSQLAdapter @ localhost`, over three lines. It now reads
  `PostgreSQL @ localhost`.

- **The dev dashboard sees the system you actually started** (BOU-400). It read
  the running system from `integrant.repl.state/system`, which only a REPL
  `(go)` fills, so every ordinary server start — `clojure -M:run server`,
  `bb quickstart`, a generated project — left it looking at the three
  components it could reach through its own wiring. It reported those as
  "3 components · all healthy" while forty more ran unseen. `wagoe.main` now
  starts through `wiring/start!`, which records the system, and the dashboard
  reads that when there is no REPL. Its module list comes from the same place
  as `(status)`'s, so the two no longer disagree.

- **`bb scaffold field`/`endpoint`/`adapter` fail when the module is not there**
  (BOU-364). `field` left a migration behind for a column its schema would reject.

- **`bb scaffold --output-dir` reads the namespace from the project it edits**
  (BOU-364), not the one you run it from.

- **`bb scaffold generate` no longer overwrites a module without asking** (BOU-308).
  `--force` was declared, threaded, and read by nothing.

- **`:tenant-membership` was nil on every request** (BOU-373), so `require-tenant-member`
  refused all of them. Authentication now runs ahead of the middleware that needs it.

- **A malformed request answered 500** (BOU-321). It is a 400 naming the fields, and
  in dev it carries the BND code — which had no name for `:validation-error`.

- **"Your code" in an error means your code** (BOU-395). The stack-trace filter
  recognised the framework by listing four of its libraries, so the rest of them
  were reported to you as yours — while your own namespaces, matching nothing,
  were folded away under "Framework (N frames)". An error thrown in an
  application's own code answered "No user code frames found". The framework is
  now the side that gets enumerated, and anything else is yours.

- **58 exceptions thrown at boundaries say what kind of failure they are** (BOU-323).
  An untyped throw on a request path is a 500 that could have been a 404 or a 400.

- **The user library's authentication and MFA results carry a typed error** (BOU-323).
  Direct callers of the two shell namespaces are affected; see UPGRADING.md.

- **The error-shape allowlist is empty** (BOU-323). It shipped with 81 findings on
  18 August; what the gate protects from here is a new violation, not a backlog.

- **One validation API instead of three** (BOU-323). One of them chose its return
  shape at runtime from an environment variable; that fork is deleted.

- **`wagoe add workflow` created a module whose tables did not exist** (BOU-326).
  Two hand-maintained copies of a graph the module already described.

- **A module can no longer ship a component nothing wires** (BOU-326). Seven
  exemptions remain, three of them the same defect elsewhere; emptying it is BOU-346.

- **The monorepo ran the tenant module whether or not it was configured** (BOU-326),
  and wired neither `:wagoe/settings` nor the AI service it had switched on.

- **Two admin helpers had never worked** (BOU-326). They built their graph against
  three keys no application wires. Removed; the module's real graph is `ig-config`.

- **The e2e suite runs in CI again, and a red e2e test blocks the merge** (BOU-297).
  52 tests sat behind `if: false`; turning them on found real flakiness, now fixed.

- **A pull request from a fork ran no tests at all** (BOU-315), leaving the one
  required context pending rather than failing. Pending is not red.

- **A tag on an untested commit could publish 30 immutable artifacts** (BOU-314).
  Publishing now requires a green `All Tests Passed` on the tagged commit.

- **A scaffolded module booted but served nothing in a generated project** (BOU-312).
  The first-run smoke now curls the module it scaffolded and requires a 2xx.

- **devtools reached generated projects nowhere, and `wagoe add ai` wrote nothing**
  (BOU-318). `wagoe add` searched `deps.edn` as text and matched the `:mcp` alias.

- **The first thing `bb quickstart` tells you to run did not exist** (BOU-319).
  A generated `dev/user.clj` now has `(status)`, `(modules)`, `(routes)`, `(fix!)`.

- **The MCP server advertised seven resources and could serve none in a project**
  (BOU-320). The knowledge base ships in the jar and is read from the classpath.

- **The quickstart's last step 404'd** (BOU-328). It ended on a path in a module a
  generated project does not enable, at a prefix admin does not use.

- **The getting-started tutorial showed code the scaffolder does not write** (BOU-327).
  A test now calls the generators and checks every name the page shows exists.

- **Two guides were unreachable, and 29 ADRs did not say what they were** (BOU-329).
  Both are in the nav; every ADR states a status and names its implementation.

- **Stale install instructions on the first page users copy from** (BOU-313). It
  pinned a discontinued line that Maven sorts newer than every beta.

- **A generated project no longer ships `bb deploy`** (BOU-325). It published
  *Wagoe's* libraries to Clojars, from a user's project.

- **`bb check:deps` was a green row that could not fail — or worse** (BOU-325). In a
  project with its own `libs/`, it reported the project's namespaces as violations.

- **The documentation version scanner read one match per line** (BOU-317 follow-up),
  so a second coordinate on the same line stayed stale through a verified `bb bump`.

### Security

- **MFA secrets and backup codes no longer reach handlers** (BOU-373). Session
  authentication put the whole user record on `:user`; only `:password-hash` was stripped.

- **Any `Authorization: Bearer` value authenticated** (BOU-374). **Upgrade if you use
  JWT auth.**

## [1.0.0-beta-5] — 2026-08-16

Running as more than one process. `1.0.0-beta-4` could serve an application from
a single JVM and little else: cross-module calls had a protocol seam but nothing
that crossed a network, the prod profile could not boot, and the deployment
documentation described topologies with no reference to run them from.

This release makes the seam real. A module can be served over HTTP and called
through the protocol its callers already use, one or several modules can be
booted as their own service, and modules can tell each other things
asynchronously through a new event bus. A circuit breaker keeps a service that
is down from taking its callers with it, and the state behind all of it lives
where every replica can see it rather than in one JVM's memory.

The other half is what looking closely turned up. Holding the cache and
job-queue adapters to a shared contract found twenty-one places where they
disagreed — including three different answers to what order jobs come off a
queue in, two of them newest-first. A failed production boot logged the database
password. `install.sh` accepted a JDK too old to run any of this. Those were all
shipped behaviour, and none of it was visible from the suite that was supposed
to be watching.

### Removed

- **Three HikariCP pool keys that no build has ever applied** (BOU-89). The pool
  schema is `:closed`, so a config setting any of them failed the boot.

- **Integrant config for four libraries that register none** (BOU-284, BOU-286).
  `wagoe add jobs|calendar|reports|ui-style` wrote a key nothing reads.

- **`bb scaffold new` / `wagoe scaffolder new`** (BOU-259). A second project
  generator, drifted until it could not boot, test or build. Use `wagoe new`.

### Added

- **A module can run in another process without its callers knowing** (BOU-90).
  `wagoe.platform.shell.rpc` serves any port over HTTP; call sites do not change.

- **`service` launch mode** (BOU-91). `java -jar wagoe.jar service payments` boots
  only the modules named, plus the platform they need.

- **Reference deployment topologies** (BOU-89). Compose files for replicas and for
  per-service, a Kubernetes manifest, and a page on when each applies.

- **`libs/events` — an asynchronous event bus** (BOU-93). In-memory and Redis
  Streams, with consumer groups, at-least-once delivery and a dead-letter stream.

- **A circuit breaker for the remote-port adapter** (BOU-285). State lives in the
  cache port, so replicas share one breaker. Opt-in: no `:cache`, no breaker.

- **`wagoe new --no-user`** (BOU-234). Authentication and its four tables are now a
  choice rather than the only option.

- **Realtime topics accept in-process subscribers** (BOU-233), so server-side code
  no longer needs a second pub/sub beside this one.

- **Adapter contract suites for cache and jobs** (BOU-288, BOU-289). One sweep per
  library against every adapter; they found twenty-one divergences.

- **`bb check:changelog`** — a branch changing shipped `src/` must add an entry.
  Thirty PRs had merged in eleven days without one between them.

- **Gates** — required checks verified against the job names CI emits (BOU-277),
  and every third-party namespace a library requires must be declared (BOU-273, BOU-276).

- **Nightly first-run matrix, and three more cells** (BOU-232). Ubuntu, Fedora and
  Arch, plus an old-JDK machine and one with no network.

- **Four dev-workflow Claude Code skills** (BOU-235) — `wagoe-doctor`,
  `wagoe-migrate`, `wagoe-scaffold`, `wagoe-debug`. Closes BOU-237, BOU-238, BOU-240, BOU-242.

### Changed

- **Job dispatch is FIFO within a priority, on every backend** (BOU-289).
  *Behaviour change:* the three backends had three different orders.

- **The cache adapters agree about expiry, batch reads and patterns** (BOU-288).
  *Behaviour change:* an expired key now reads as absent from every operation.

- **Heavy test dependencies moved out of the shared `:test` alias** (BOU-260). They
  live in `:test/pg`, `:test/otel`, `:test/http`; `:test/all` composes them.

- **platform no longer requires any module's wiring** (BOU-131). A consumer ships
  only the jars it uses; the layer that emits a key registers it.

### Fixed

- **`install.sh` accepted any JDK, including ones too old to run Wagoe** (BOU-232).
  It reads the major version now and verifies what it installed.

- **The prod and acc profiles could not boot** (BOU-89). `:port` arrived as a string
  against a `pos-int?` schema, on top of the three pool keys above.

- **A deleted job stayed on the queue** (BOU-289), still counting towards
  `queue-size`, and work behind it waited for a poll that might not come.

- **The in-memory cache lost concurrent writes while reclaiming expired entries**
  (BOU-288). `delete-key!` and `expire!` are one `swap-vals!` now.

- **A BigInteger beyond 64 bits was silently lost by the Redis cache** (BOU-288).
  The write reported success and the read reported a miss.

- **`bb create-admin` could not create a user at all** (BOU-266). Without an admin
  user the admin UI redirects to a login nobody can pass.

- **H2 is now file-backed in dev** (BOU-265). In-memory H2 is private to one JVM, so
  migrations, the admin user and the app each got their own empty database.

- **Scaffolded modules now pass `bb check`** (BOU-267). Two of the 36 warnings were
  real: a protocol method declared twice, and a service calling a method that is not there.

- **`bb check` reported failures a user could not act on** (BOU-264). Five checks are
  framework-only; they are skipped outside this repo, and named when skipped.

- **`bb check`'s Config doctor gate could never fail** (BOU-270). It invoked
  `bb doctor` without `--ci`, which prints errors and exits 0.

- **Every `bb ai` subcommand failed in a generated project** (BOU-272). The
  dependency is injected via `-Sdeps` now, as `bb scaffold` already did.

- **`bb migrate create` threw a ClassCastException** (BOU-271), so the documented way
  to add a migration failed for everyone; it also wrote to a shadowed directory (BOU-274).

- **`bb scaffold field` listed a file it never opened** (BOU-275), and generated
  projects lacked the `check:ports` task `bb check` shells out to (BOU-80).

- **The AI CLI discarded unknown options and swallowed the failures it was built to
  report** (BOU-279, BOU-280). An exhausted balance was reported as a rate limit.

- **`wagoe new` into a directory you cannot write surfaced a stack trace** (BOU-232)
  instead of a permissions message.

- **The documented ways to run the app now run the app** (BOU-243), and the documented
  way to run `wagoe-mcp` no longer corrupts the protocol (BOU-105).

- **`bb ai gen-tests` emitted tests that did not compile** (BOU-239), and `bb i18n:scan`
  — a required CI job — could not report anything (BOU-241).

- **The scaling and deployment documentation described a system from several tickets
  ago.** Two entries told a reader to do something that breaks.

- **Five quality items, each with a gate behind it** (BOU-92, BOU-151, BOU-61,
  BOU-253, BOU-245). The dependency allowlist is empty.

### Security

- **A failed production boot no longer logs the database password** (BOU-244).
  Integrant's ex-data carries the config map for the key that failed.

- **js-yaml and brace-expansion advisories cleared in the docs build**
  (GHSA-5p4m-2wfm-xmqj, GHSA-mh99-v99m-4gvg, GHSA-rgw5-rvv9-x895). Dev-only.

## [1.0.0-beta-4] — 2026-08-01

Everything a new project touches. `1.0.0-beta-3` shipped a scaffolder whose
migrations were never applied, so the sample module `bb quickstart` creates had
no database table — and reported success while doing it.

### Fixed

- **Scaffolded migrations are now applied** (BOU-256). The scaffolder emitted a
  filename migratus does not discover, so `bb quickstart` reported 8/8 over zero migrations.

- **`bb doctor` no longer passes configs the application cannot load.** An
  unparseable `config.edn` left every check inspecting an empty map and passing.

- **`install.sh` supports Fedora and the RHEL family**, and checks for `which`,
  which babashka's installer calls and minimal Fedora images do not ship.

- The admin UI is reachable at `/web/admin` without the trailing slash, and
  `wagoe add admin` now says that `bb create-admin` is needed to log in.

### Added

- **`bb db:seed`.** Previously advertised and printed "not yet implemented". EDN
  seed files, one transaction, refused outside development unless `--force`.

- **A production build path for generated projects** — `main.clj`, `:run` and
  `:build` aliases, a Dockerfile, and graceful shutdown on container stop.

- A first-run smoke test in CI walking install → `wagoe new` → `bb quickstart` →
  serving app in a bare container, asserting on HTTP rather than exit codes.

### Changed

- The published quickstart told newcomers to run `clojure -M:repl-clj` and export
  `WAG_ENV="development"`. Neither exists in a generated project.

## [1.0.0-beta-3] — 2026-07-31

The release that makes the documented install path true. `1.0.0-beta-2`
advertised a first-run flow that did not work on a machine with nothing
installed; every failure below was measured in a clean `ubuntu:24.04`
container, not inferred.

### Changed

- **New projects default to SQLite** (previously H2). It needs no server and, unlike
  in-memory H2, the data survives a restart.

- `bb setup` defaults to SQLite on all three entry points — interactive menu,
  `bb setup ai`, and flag invocations.

- `bb quickstart` no longer runs the configuration wizard over a config `wagoe new`
  has just written. Pass `--preset <name>` to reconfigure deliberately.

- `bb quickstart`'s banner says it will *verify* rather than *start*; it never
  started the app, and claiming otherwise sent people hunting a failure that had not happened.

### Fixed

- **`install.sh` failed three separate ways on clean Linux** (BOU-226): no
  prerequisite check, an unbound variable under `set -u`, and an assumed `sudo`.

- **A new project could not complete its own quickstart** (BOU-228). The wizard
  defaulted to PostgreSQL, which was not installed and not on the classpath.

- The generated config used `:database-path` where the platform's reader looks for
  `:db`, yielding a Malli validation abort at migration time.

### Known gaps

- `/admin` returns 404 in a new project — `com.wagoe/wagoe-admin` ships in
  `deps.edn` but `:wagoe/admin` is not wired into the generated config (BOU-229).
- Generated projects have no `:run` alias, `-main`, or `:build` alias, so the app
  can only be started from a REPL via `(go)` (BOU-254).

## [1.0.0-beta-2] — 2026-07-31

First release under the Wagoe name, on the **`com.wagoe`** Clojars group.

### Changed

- **Clojars coordinates are now `com.wagoe/wagoe-<lib>`** (previously
  `org.boundary-app/boundary-<lib>`). `org.wagoe` was never claimable.

- Website moved to `framework.wagoe.com`, and subsequently to `wagoe.org` with the
  older hostnames kept as permanent redirects.

### Security

- PostgreSQL JDBC driver bumped to 42.7.12 (GHSA-j92g-9f8w-j867, high), and a
  stale root `pom.xml` carrying a vulnerable pin was removed.

### Fixed

- Three bugs that let the built jar start silently without serving (BOU-251), plus
  a smoke test that proves the artifact actually serves.
- Transactional job enqueue hardened: the transaction contract is guarded, a lost
  log field restored, and the capability moved onto a port (BOU-252).
- The uberjar build was repaired and its artifact version pinned to the suite.

### Renamed — Boundary is now Wagoe (BOU-209 … BOU-217)

The framework is renamed from **Boundary** to **Wagoe** ahead of the first
public release, and versioning moves to plain SemVer starting `1.0.0-beta-1`.
This is a hard rename with no compatibility shims: nothing had been published
under a stable version, so no deprecation window is provided.

**Migration — mechanical replacements, in this order:**

| Kind | Before | After |
|---|---|---|
| Namespaces | `boundary.<seg>.…` | `wagoe.<seg>.…` |
| Integrant / config keys | `:boundary/http-server` | `:wagoe/http-server` |
| Maven / Clojars coords | `org.boundary-app/boundary-<lib>` | `com.wagoe/wagoe-<lib>` |
| deps.edn local aliases | `boundary/<lib>` | `wagoe/<lib>` |
| Environment variables | `BND_*`, `BOUNDARY_*` | `WAG_*` |
| CLI binary | `boundary <cmd>` | `wagoe <cmd>` |
| Resource paths | `boundary/i18n/translations` | `wagoe/i18n/translations` |
| MCP resource URIs | `boundary://…` | `wagoe://…` |
| MCP server name (`.mcp.json`) | `"boundary"` | `"wagoe"` |
| `AGENTS.md` region markers | `<!-- boundary:installed-modules -->` | `<!-- wagoe:installed-modules -->` |
| Redis pub/sub channel | `boundary:realtime:bus` | `wagoe:realtime:bus` |
| Logger name (logback) | `boundary` | `wagoe` |
| Repositories | `thijs-creemers/boundary{,-examples}` | `wagoebv/wagoe{,-examples}` |
| Sites | `boundary-app.org`, `get.boundary-app.org` | `wagoe.org`, `get.wagoe.org` |

`docs.boundary-app.org` is retired; the documentation is folded into
`wagoe.org/docs`. The GitHub repository transfers preserve history
and leave redirects in place, so existing clones keep working until you update
the remote.

**Not renamed, on purpose.** "Boundary" is also an architecture term in this
codebase, and those uses are unchanged: the FC/IS *boundary rules* (ADR-021),
the persistence / HTTP / API / DB *boundary*, the `boundary-check` step,
*boundary conditions* and *boundary testing*, and "System Boundary" in the PRD.
A `bb check:no-boundary` gate guards the renamed token families and treats the
prose word as report-only for exactly this reason.

### Security

Framework Quality (Phase 0–2, 2026-07) security hardening:

- **`boundary-user`**: JWT algorithm pinned and startup fails fast on a weak secret — a `JWT_SECRET` of ≥32 chars is now required, with a separate CSRF secret (BOU-163, #253).
- **`boundary-user`**: MFA TOTP secrets are encrypted at rest and backup codes are hashed (BOU-162, #252).
- **`boundary-user`**: IDOR closed on the user API routes (`/users`, `/users/:id`) — a caller can no longer read or modify another user by id (BOU-190, #280).
- **`boundary-user`**: sessions are rotated on password and role change, defeating fixation and stale-privilege reuse (BOU-191, #281).
- **`boundary-user`**: user-management web routes are mounted behind authz guards and the web user-detail page is admin-only (BOU-197, #286, #287).
- **`boundary-platform`**: 5xx responses no longer leak exception internals, and the admin error flash no longer echoes raw exception messages (BOU-161, BOU-182, #250, #260).
- **`boundary-platform`**: hardened security response headers and session-cookie attributes; brute-force lockout and session-fixation coverage; a dedicated authz negative-path suite (RBAC / IDOR / cross-tenant) (BOU-168, #272, #274, #275).
- **`boundary-jobs`**: reliable Redis dequeue — jobs are no longer lost when a worker crashes mid-dequeue (BOU-160, #248).
- **docs-site**: patched a js-yaml DoS (GHSA-h67p-54hq-rp68) and a brace-expansion advisory (#251).
- **Phase 1 production blockers**: secure session-cookie defaults, tenant migration provisioning, and PostgreSQL in CI (BOU-158/159/164, #247).

### Added

- **`boundary-cli`**: `boundary agents update` (+ generated `bb agents:update` task) refreshes the framework-owned sections of a project's `AGENTS.md` after a Boundary upgrade. The marker-delimited blocks (`gen:fc-is`, `gen:naming`, `gen:pitfalls`, `boundary:available-modules`) are re-rendered from the installed CLI's template and spliced in place; everything outside the markers — team notes, custom sections — is left untouched, the `installed-modules` block is treated as project state, and installed modules stay removed from the refreshed available table (mirroring `boundary add`). `--check` exits 1 when the file is stale, for CI. Idempotent (#236).
- **dev tooling**: Hot-path benchmark harness (`clojure -M:bench hotpaths`, `dev/boundary/bench/hotpaths.clj`) measuring current-vs-proposed implementations for each performance-assessment finding: raw vs compiled Malli validation, reflective vs protocol logger dispatch, DB result-set case-conversion passes, and i18n marker resolution. Notable negative result recorded: memoizing case-conversion keys is *slower* than plain `str/replace` — the DB-layer fix targets pass elimination, not caching (#232).
- **`boundary-cli`**: The generated `AGENTS.md` template now opens the "Adding new functionality" workflow with **Step -1 — check existing Boundary modules FIRST**: run `boundary list modules` and prefer `boundary add <module>` + its ports before writing custom code. Coding agents working in bootstrapped projects were reimplementing functionality that existing modules (auth, storage, jobs, email, cache, search, payments, …) already provide (#232).

Framework Quality (Phase 0–2, 2026-07):

- **`boundary-observability`**: a Prometheus metrics adapter with a `GET /metrics` scrape endpoint; a backend-agnostic tracing port (`ITracer` + the `with-span` macro) with no-op and logging adapters; and an OpenTelemetry **OTLP** exporter for both traces and metrics, plus automatic per-request HTTP spans and per-job worker spans. One vendor-neutral OTLP/HTTP exporter feeds any OTel backend (SigNoz, Grafana Tempo, Jaeger, Datadog-via-OTel) (BOU-174, #304, #305, #306).
- **`boundary-storage`**: a Google Cloud Storage adapter (V4 signed URLs); a `:boundary/storage` Integrant key dispatching `:local` / `:s3` / `:gcs`; and real HMAC-signed, expiring URLs for the local adapter (BOU-206, #308).
- **`boundary-email`**: an in-memory `EmailQueueProtocol` implementation (bounded retry); `:boundary/email` + `:boundary/email-queue` Integrant keys; and user welcome mail routed through the email lib (BOU-206, #309).
- **`boundary-jobs`**: a DB-backed job queue adapter (durable background jobs without Redis) with transactional outbox enqueue (BOU-181, #299, #300).
- **deployment**: a production Dockerfile, a `worker` run mode (no HTTP listener), and a production configuration guard (BOU-173, #298).
- **`boundary-scaffolder`**: module namespace + path parameterization via `--base-ns`, and an app-first `bb scaffold integrate` flow (BOU-205, #302, #303).
- **quality gates**: `check:poms` (published-POM boundary-dep completeness) with a publishable `boundary-shared-ui` (BOU-202, #289); a `check:test-tags` gate with test-pyramid tag backfill across all libs (BOU-166, #262–#266); a `check:test-meta` gate (BOU-184, #255); and a full-system boot test against embedded PostgreSQL (BOU-183, #261).
- **downstream upgrade path** for the Phase-2 refactors, documented for consuming apps (BOU-204, #294).
- **docs**: a runnable in-repo example (`examples/todo`) with CI smoke, 7 missing library READMEs, expanded module `AGENTS.md` guides, and multi-tenancy usage docs relocated to the tenant README (BOU-175, BOU-201, #295, #296, #297, #292).
- **tests**: property tests for the snake↔kebab conversion boundary and RRULE recurrence; contract round-trip tests for user/session persistence and admin auto-CRUD; restored + hardened ring-jetty adapter tests (BOU-167, BOU-172, #268–#271, #249).
- **Phase 0 quick-wins**: first-run experience, POM/hygiene fixes, and repository trust signals (BOU-152…157, #246).

### Changed

- **Performance, tier 1** (#232): Malli validators compiled once (8.6–9.9× on
  121 call sites), and reflective logger interop replaced with protocol calls (~90×).

- **Performance, tier 2** (#233): snake→kebab conversion moved into the JDBC
  builder, admin metadata cached, i18n postwalk shares structure, N+1 writes batched.

- **Performance, tier 3**: CSRF fast paths, cheaper correlation ids, `rseq` in
  interceptor leave phases, JWT secret resolved once, throttled jobs heartbeat.

Framework Quality (Phase 0–2, 2026-07) — architecture & FC/IS:

- **FC/IS core purity** (BOU-165, #254): definition registries and process guards moved out of `core/` into the shell; `core/` may no longer throw or hold mutable state, enforced by `check:fcis`. Follow-ups: audience filter/composition validation moved to the shell (BOU-185, #256), the validation rule registry split into a pure core + stateful shell (BOU-188, #258), and legitimate core exemptions reclassified inline (BOU-186, #257).
- **dependency-cycle dissolution**: the platform↔user cycle broken via app-layer wiring (BOU-171, #279); platform back-edges to admin/workflow/search removed (BOU-192, #282); shared Hiccup UI extracted into `boundary-shared-ui`, dissolving admin↔user (BOU-193/194, #283); tenant HTTP middleware relocated out of platform and its wiring moved to the app layer (BOU-198/200, #284, #291); parallel search stacks merged into `libs/search` (BOU-169, #276).
- **dead-code / honesty**: 15 previously-undeclared deps declared and module layout exceptions documented (BOU-196, #285); 5 dead cross-cutting protocols dropped from `user/ports` (BOU-170, #277); dead admin `http/support` helpers removed (#293); admin `core/ui` and `shell/http` split into focused namespaces behind a facade (BOU-195, #288).
- **`boundary-observability`**: HTTP request metrics now emit through the real `IMetricsEmitter` (request count, error count, latency histogram) instead of a no-op stub, so they reach any active provider (BOU-208, #307).
- **deploy**: publish order is derived via a topological sort of the inter-library dependency graph (BOU-203, #290).

### Fixed

- **`boundary-platform`**: PostgreSQL session settings (`statement_timeout`, `TimeZone=UTC`, `ApplicationName`) now reach **every** pooled connection via JDBC URL properties — the previous `SET` statements only affected the single pooled connection that happened to execute them, leaving the statement-timeout guard effectively unset on the rest of the pool. `reWriteBatchedInserts=true` enabled while at it (#232).
- **build**: the uberjar silently omitted 13 libraries (email, tenant, realtime, payments, external, workflow, search, reports, calendar, geo, ai, i18n, ui-style, push, audience) because `build.clj` hardcoded 9 source dirs; the list now derives from deps.edn `:paths`, so new libs are packaged automatically. Also enables `-Dclojure.compiler.direct-linking=true` and resolves a LICENSE file-vs-directory merge conflict between dependency jars (#232).
- **`boundary-email`** / **`boundary-external`**: `Attachment` schemas used `:bytes`, which is not a schema in Malli's default registry — `valid-email?`, `valid-email-input?` and `explain-email-errors` threw `:malli.core/invalid-schema` on every call (latent: zero callers; surfaced by compiling validators at namespace load). Fixed to `bytes?` with regression tests (#232).
- **`boundary-user`**: `find-active-users-by-role`, `find-users-created-since` and `find-users-by-email-domain` ran `SELECT … ORDER BY created_at DESC` with **no LIMIT** — unbounded memory/latency as data grows. All three now default to the platform's `max-pagination-limit` (1000) via `build-pagination`; new `{:limit :offset}` options arities added to `IUserRepository` (base arities delegate), `nil` limit/offset guarded at the SQL assembly point.

Framework Quality (Phase 0–2, 2026-07):

- **`boundary-observability`**: Prometheus metric/label names that collide after sanitization (e.g. `:http.requests` and `:http-requests` both → `http_requests`) are handled deterministically — a later colliding metric registration is logged and ignored (first wins), and colliding label keys within a series are de-duplicated — instead of rendering invalid exposition (BOU-207, #310).
- **`boundary-audience`**: the `account-tenure :neq` filter now maps to SQL `<>` (BOU-189, #259).
- **`boundary-platform`**: enum `CHECK` constraints are now idempotent across H2 reconnects (#273).

## [1.0.1-alpha-36] - 2026-07-02

### Fixed

- **`boundary-payments`**: Stripe checkout 400 on an invalid `success_url` (BOU-148, BOU-149). `create-checkout-session` POSTed whatever `stripe-checkout-params` produced. A broken upstream return-URL config (e.g. an unset `PUBLIC_BASE_URL`) reached Stripe two ways: an empty string when the `:redirect-url` fallback was also blank (`400 parameter_invalid_empty`, BOU-148), or a scheme-less relative path like `/web/license/payment/return?…` when the configured URL was left relative (`400 url_invalid`, BOU-149). The adapter now validates the resolved `success_url`/`cancel_url` **before** the Stripe call: anything that is not an absolute `http(s)` URL throws a `:config-error` ex-info naming the offending param, its value, and the fix (provide an absolute return URL / set `PUBLIC_BASE_URL` in acc/prod), so the misconfiguration is actionable instead of surfacing as an opaque provider error.
- **`boundary-payments`**: Stripe webhook 500 on unmapped event types (BOU-147). `process-webhook` threw an `:internal-error` ex-info for any Stripe event whose type is not one of the four generic `payment_intent.*` mappings — including `checkout.session.completed` (the primary paid-flow event), `checkout.session.expired`, and `charge.dispute.created`. In the billing webhook handler that throw is uncaught and returns **HTTP 500**, so a freshly-connected Stripe endpoint 500s on every delivery Stripe fires by default and Stripe retries for days. The consumer's `event-action` was already designed to route these by payload type (or ignore them), but the throw fired first. `process-webhook` now returns a result with `:event-type nil` and the full payload for any unmapped-but-parseable event instead of throwing, so the handler acknowledges with 200 and the billing layer routes/ignores by payload type. Only the four `payment_intent.*` types still resolve to a framework event-type.

## [1.0.1-alpha-35] - 2026-07-01

### Added

- **`boundary-platform`**: Rate limiting wired into the default route pipeline (BOU-87). New config-driven `http-rate-limit-protection` interceptor runs in the default HTTP stack and reads its policy from `:boundary/http :rate-limit {:enabled? :limit :window-ms}` (env `HTTP_RATE_LIMIT`, `HTTP_RATE_LIMIT_WINDOW_MS`); the wiring injects the `:boundary/cache` so an active Redis cache yields a fixed-window limit **shared across replicas**. Enforcement is **opt-in** (default off) so an upgrade cannot start 429-ing existing consumers — enabled only in the bundled dev config (single-node, 1000/min); the prod/acc configs ship it **disabled** (enable together with an active Redis cache), and test leaves it off. **Caveat:** with no active cache the limiter falls back to a per-process counter — correct on a single node only; across N replicas the effective global limit is `limit × N`, and the wiring logs a warning at startup. The existing fixed-arg `http-rate-limit` form remains for explicit per-route use.
- **`boundary-jobs`**: Multi-instance hardening (BOU-88). (1) A dequeued job whose type has no handler on the local worker is now **re-enqueued** for another instance instead of being silently dead-lettered; it is failed terminally with a `NoHandlerError` only after it has gone unhandled for `:max-requeue-age-ms` (default 300000 / 5 min). The re-enqueue is *delayed* (parked in the scheduled set `:requeue-delay-ms` ahead, default 1000) so a handlerless worker cannot reacquire the job on its next immediate poll and spin. Give-up is **age-based, not attempt-based** (tracked via `[:metadata :first-missing-at]`): a wall-clock window is independent of fleet size and load, so wrong-worker misses can't drop a job a slow handler-owning worker hadn't polled yet (`:max-requeues`, default 10000, remains only as a runaway backstop). A worker created with an empty handler registry logs a loud warning at startup. (2) Scheduled-job promotion is now an **atomic claim** so concurrent workers can't both move (and run) the same due job: the Redis adapter uses `ZREM` as the claim (only the worker whose `ZREM` returns 1 enqueues) and the in-memory adapter uses `swap-vals!`. Both `process-scheduled-jobs!` implementations now return the count actually promoted.

- **`boundary-tenant`**: Per-tenant provisioning of the compliance/vbar/import entity tables plus a background-job schema-iteration helper (ZZP-86). Four new tables (`compliance_snapshots`, `compliance_changes`, `vbar_assessments`, `import_batches`) join `tenant-scoped-tables`, so `provision-tenant!` now copies them into each new `tenant_<slug>` schema. New `sync-tenant-schemas!` is the idempotent upgrade/sync path: because `provision-tenant!` only copies tenant-scoped tables when *creating* a schema and returns early for existing ones, previously-provisioned tenants would otherwise miss tables added in a later release. `sync-tenant-schemas!` re-copies every tenant-scoped table into every existing tenant schema via `CREATE TABLE IF NOT EXISTS` (existing tables untouched, only missing ones created — safe to re-run); no-op on non-PostgreSQL. Run it on deploy after extending `tenant-scoped-tables`. New `boundary.tenant.shell.tenant-iteration/for-each-tenant-schema` is the background-job analogue of the HTTP `wrap-tenant-schema` middleware: it runs a 1-arg fn once per provisioned tenant schema with that tenant's `search_path` pinned via `with-tenant-schema`, so jobs touching tenant-scoped tables get the same connection-pinned isolation as the request path (without it a job runs under `search_path = public` and sees only the empty public tables). Per-tenant failures are isolated and counted — one tenant's error never aborts the others — returning `{:processed n :failed n :results [...]}`.

- **`boundary-platform`**: Graceful connection draining on shutdown (BOU-86). The `:boundary/http-server` component configures Jetty's `GracefulHandler` and `setStopTimeout` so that on stop the server stops accepting new connections, rejects new requests with `503`, and lets in-flight requests finish before halting — eliminating cut requests during rolling restarts. New config knob `:boundary/http :drain-timeout-ms` (env `HTTP_DRAIN_TIMEOUT_MS`): default 30000 ms in prod/acc, 5000 in dev, 1000 in test; `0` or `nil` disables draining. Set the window above the load balancer's deregistration delay for zero-downtime rollouts.

### Fixed

- **`boundary-platform`**: The in-memory rate-limit fallback is now heap-bounded and the bundled prod/acc configs ship rate limiting disabled (BOU-87 follow-up). Previously `check-rate-limit-memory` only pruned a client's timestamp vector when that same client returned and never evicted old client keys, so high-cardinality client ids (rotating API keys, many remote addresses) could grow the process-global state map without limit on a long-running node — and prod/acc enabled rate limiting by default while `:boundary/cache` was inactive, silently selecting that fallback in production. The fallback is now bounded by a hard cap (`max-tracked-clients` = 10000): before recording a new client at the cap it sweeps clients with no in-window requests and, if the map is still full (every client in-window), evicts the least-recently-active client — so even a sustained stream of fresh client ids can't grow it past the cap. The read-modify-write is atomic inside one `swap!`. prod/acc default to `:enabled? false` and wire `HTTP_RATE_LIMIT_ENABLED` (via aero `#boolean`) so operators can enable it with an env var once an active Redis cache is in place, rather than editing EDN.

- **`boundary-platform`**: The `http-rate-limit` interceptor now actually blocks over-limit requests (BOU-87). Its rejection set `:response` but not `:halt?`, so `run-pipeline` continued to the downstream ring-handler, which overwrote the `429` with the handler's `200` — the limit was counted but never enforced. The rejection now sets `:halt? true` (matching `http-csrf-protection`), short-circuiting the pipeline.

- **`boundary-payments`**: Stripe Checkout Session creation is now diagnosable and blank-safe (BOU-127, #216). `create-checkout-session` logs the Stripe error reason (type/code/param/message) on any non-2xx response instead of only `status=%d id=%s`, so a 400 is no longer opaque. `stripe-checkout-params` builds `success_url`/`cancel_url` blank-safely — an empty/whitespace override (e.g. an unset `PUBLIC_BASE_URL` upstream) no longer wins over `redirect-url` via `(or "" redirect-url)` and produces an empty `success_url` that Stripe rejects with a 400.

## [1.0.1-alpha-28] - 2026-06-09

### Added

- **`boundary-push`**: Comprehensive developer documentation for the push notification library (BOU-44). `AGENTS.md` now covers all five protocols (`IPushService`, `IFCMProvider`, `IAPNsProvider`, `IDeviceTokenStore`, `IPushAnalyticsStore`), Integrant wiring keys, HTTP routes, job handler arg shapes, HMAC callback flow, DB table overview, and REPL smoke checks. `README.md` corrects the Integrant configuration (actual `ig/init-key` dispatch keys), fixes API function names (`register-device!` / `unregister-device!` / `get-user-devices`), and adds the missing `push_analytics_events` migration to the DDL reference.
- **`boundary-devtools`**: Unified error-code catalogue — `bb guide error BND-201` and `bb guide error BND-601` now return title, cause, and fix instead of "Unknown error code" (BOU-49). `error_catalog.edn` (`libs/devtools/resources/`) is the single source of truth consumed by both the JVM runtime (`boundary.devtools.error-codes`, moved out of `core/` so I/O is permitted) and the Babashka CLI (`bb guide`). BND-0xx tooling codes are retired in favour of the BND-1xx..7xx range scheme: BND-1xx configuration, BND-2xx validation, BND-3xx persistence, BND-4xx auth, BND-5xx interceptor, BND-6xx FC/IS violations, BND-7xx tooling/build (new — circular deps BND-701, admin entity config BND-702, module not wired BND-703, migration version conflict BND-305). `bb guide error` (no code) lists all codes grouped by category in numerical range order.

- **`boundary-platform`**: `discover-migration-dirs` now scans each resolved migration directory after discovery and emits a `WARN` log for any subdirectory that contains `.sql` files (e.g. `migrations/tenant/`). Catches the class of misconfiguration where tenant-scoped migrations are placed inside the public migration root and silently applied to the wrong schema; the warning fires on the first `clojure -M:migrate up` run rather than producing a hard-to-diagnose data error later.
- **`boundary-admin`**: Proportional list-view column widths derived from field `:type` plus a field-name heuristic, replacing the previous even distribution where a boolean column got the same width as a `name` or `description` column (BOU-46). Weights: boolean=1, enum/numeric/uuid/json=2, date/instant=3, text=6; string columns default to 3, with name-like fields (`name`, `title`, `email`, …) widened to 4 and long-form fields (`description`, `address`, `comment`, …) to 6. An optional `:width` key on a field config (a positive integer weight) overrides the computed default. Widths are emitted as proportional `width:N%` on the table `<colgroup>` and resolved deterministically at render time — no runtime AI.
- **`boundary-ai`**: `bb ai admin-entity` now suggests `:width` values in generated admin entity EDN configs (BOU-48, layer 3 of the column-width system). The AI is taught the same type/name weight table used by the runtime heuristic and only emits `:width` for fields whose semantics differ from the default — e.g. `:sku`, `:code`, `:ref`, `:barcode` get `{:width 1}` (narrow identifiers) while `:description` and `:name` are left without `:width` because the heuristic already assigns them correct weights. The result is a static `:width` in the generated EDN with no AI involvement on the hot render path.

### Changed

- **`boundary-platform`**: The default HTTP interceptor stack is no longer skipped for `:no-doc` routes. Interceptor application is now controlled by an explicit per-route `:skip-interceptors?` flag (set only on genuinely-internal endpoints such as health checks); `:no-doc` once again means only "exclude from the Swagger spec". As a result every `/web` route now runs the full stack — request logging, metrics, error reporting, correlation header, CSRF, and security headers — where previously it ran none. The most visible effect is that HTML pages now carry the security headers (CSP, HSTS, `X-Frame-Options`, `X-Content-Type-Options`, …) they were silently missing. The shipped CSP allows `'unsafe-inline'`/`'unsafe-eval'` for HTMX/Alpine and all UI assets are self-hosted, so rendering is unaffected (BOU-43).
- **`boundary-platform`**: Replaced the `ring/ring-anti-forgery` dependency with `buddy/buddy-core`. CSRF tokens are generated and verified directly (HMAC-SHA256, constant-time) rather than via Ring's session-backed anti-forgery middleware, which did not fit the framework's cookie/header session model (BOU-43).

### Fixed

- **`boundary-cache`**: The Redis adapter now serializes values with Nippy instead of JSON, fixing `class java.lang.String cannot be cast to class java.time.temporal.Temporal` for cached `java.time` values (BOU-47). JSON is lossy — `Temporal` values became ISO-8601 strings, keywords became strings, and sets became vectors — and the loss surfaced only against Redis since the in-memory adapter stores values by reference. Nippy round-trips keywords, sets, ratios and `java.time`/Temporal values intact, matching the in-memory adapter.
- **`boundary-cache`**: The Redis adapter treats unreadable entries (values written by the previous JSON format, or otherwise non-Nippy bytes) as a cache miss instead of throwing, so the cache self-heals on rollout. Note: the on-the-wire format changes from JSON to Nippy; flushing the cache namespace on deploy is still recommended to avoid log noise from stale reads (BOU-47).

### Security

- **`boundary-platform`**: Real CSRF protection, replacing a stub that always
  passed (BOU-43). Opt-in. **BREAKING (BOU-56):** enabled with a blank secret now
  refuses to boot rather than failing open.


## [1.0.1-alpha-26] - 2026-05-30

### Added

- **`boundary-audience`**: New audience segmentation library — `defaudience`,
  seven filter types, a hybrid SQL + predicate pipeline, and a cached membership table.

- **`boundary-realtime`**: Optional `:on-open` callback for `websocket-handler` — `(fn [connection-id])` invoked after a successful connect, for subscribing connections to topics based on the authenticated user's roles. Exceptions thrown by the callback are logged and swallowed, so they do not abort the connection.
- **`boundary-push`**: New push notification library — FCM and APNs behind one
  `IPushService`, device token management, and job-based reliable delivery.

- **`boundary-user`**: Welcome email on admin user creation — optional `send-welcome` checkbox triggers email via `ISmtpProvider` with graceful failure handling.
- **`boundary-user`**: Dashboard extensibility via `:dashboard-extra-cards` config for injecting custom Hiccup cards into the user dashboard.
- **`boundary-ui-style`**: Cross-page toast notification system via `X-Toast` response header + `sessionStorage`, works across all page layouts (base, pilot, admin-pilot).

### Fixed

- **`boundary-cache`**: Deterministic LRU eviction — replaced timestamp-based ordering with monotonic access counter. Fixes non-deterministic eviction when entries are created within the same millisecond.
- **`boundary-user`**: XSS in `create-user-htmx-handler` inline `<script>` — added `escape-js-string` to sanitize `return-to` URL, toast JSON, and user name before interpolation. Prevents quote-breaking and `</script>` tag injection.
- **`boundary-admin`**: Toast JSON injection via entity labels in delete/bulk-delete handlers — added `escape-json-string` to sanitize label values in `X-Toast` and `HX-Trigger` headers.
- **`boundary-admin`**: Split-table soft-delete now correctly writes `deleted_at` to both primary and secondary tables in a transaction, fixing `column "deleted_at" does not exist` errors.
- **`boundary-admin`**: Added config validation for split-table entities missing `:create-redirect-url`, failing early with a clear error instead of a `StreamableResponseBody` crash.
- **`boundary-admin`**: Added `log/error` to create-entity exception handler (previously swallowed silently).
- **`boundary-admin`**: Added missing `deleted_at` column to `users` test DDL for embedded PostgreSQL integration tests, fixing 12 pre-existing test errors.
- **`boundary-user`**: Restored 500 status code for server errors in `create-user-htmx-handler` (was incorrectly returning 200).
- **`boundary-user`**: Fixed arity mismatch in `create-user-htmx-handler` test calls — handler signature changed to `[user-service email-sender config]` but tests were not updated.
- **`boundary-ui-style`**: Removed duplicate XHR monkey-patch from `admin-ux.js` — `components.js` already handles `X-Toast` capture for all bundles.
- **`boundary-ui-style`**: Increased horizontal padding on table pagination for better alignment.

### Fixed (CI)

- **`ci`**: Replaced `:local/root` dep in `bb.edn` with direct `:paths` entry for `libs/tools/src`, preventing `deps.clj` from triggering a Clojure tools download that times out on CI runners.

## [1.0.1-alpha-23] - 2026-05-18

### Fixed

- **`boundary-admin`**: Auto-introspect secondary table fields when `:split-table-update` is configured, so split-table entities no longer require manual field definitions (#158).
- **`boundary-admin`**: Auto-expand SELECT columns for join queries in split-table setups, ensuring all fields from both tables are fetched (#158).
- **`boundary-admin`**: Auto-hide `tsvector` generated columns from entity forms and list views (#158).
- **`boundary-admin`**: Skip required validation for boolean fields, which default to `false` rather than `NULL` (#158).
- **`boundary-admin`**: Fixed swapped primary/secondary table alias mapping in `resolve-query-config`, which caused wrong SQL column qualifiers for split-table entities (#158).
- **`boundary-admin`**: Fixed snake_case→kebab-case mismatch in SELECT deduplication that caused duplicate columns in split-table join queries (#158).
- **`boundary-admin`**: Fixed split-table SELECT auto-expansion assigning columns to wrong table alias when `:secondary-table` maps to the `:from` table in query-overrides (e.g., `a.tenant_id` instead of `u.tenant_id`). Alias is now resolved by matching `:secondary-table` against `:from`/`:join` table names (#158).

### Added

- **`boundary-admin`**: Embedded PostgreSQL test infrastructure (`io.zonky.test/embedded-postgres`) for `admin-user-operations-test`. Split-table tests with `tenant_id` and other PG-specific columns now run against a real PostgreSQL instance instead of H2, fixing 8 pre-existing test errors.
- **`boundary-admin`**: New test helper namespace `boundary.admin.test.embedded-pg` with `start!`/`stop!`/`db-context`/`with-embedded-pg` for reusable embedded PG lifecycle in tests.

### Fixed (CI)

- **`ci`**: Removed non-existent `:db/h2` alias from all CI test commands. H2 and embedded PostgreSQL deps are already in the `:test` alias; the phantom alias was silently ignored but produced warnings.

### Changed

- Upgraded 10 dependencies to latest versions: ZXing 3.5.4, MySQL Connector/J 9.7.0, nREPL 1.7.0, PostgreSQL 42.7.11, SQLite JDBC 3.53.1.0, Jedis 7.5.0, AWS SDK 2.44.1, spel 0.9.7.
- Aligned `cheshire` version in `boundary-cli` from 5.12.0 to 6.2.0 (matches rest of monorepo).
- Aligned `org.clojure/clojure` in `:build` alias from 1.12.3 to 1.12.4.

## [1.0.1-alpha-22] - 2026-05-05

### Fixed

- **`boundary-admin`**: `schema_repository/get-entity-config` now uses `:table-name` from manual entity config when fetching table metadata, so entities whose key differs from their table name (e.g. `:users` → `auth_users`) resolve correctly (BOU-28).
- **`boundary-admin`**: `bulk-delete-entities` now targets `:soft-delete-table` instead of `:table-name` when soft-deleting, fixing bulk deletes in split-table setups (BOU-28).
- **`boundary-admin`**: `update-entity` and `update-entity-field` now use `execute-update!` for DML statements instead of `execute-one!`, fixing UPDATE execution in both split-table and single-table paths (BOU-28).
- **`boundary-admin`**: Added `:soft-delete true` to the default `users` admin entity config so soft-delete is enabled out of the box (BOU-28).
- **`boundary-tools`**: `bb create-admin` now works in freshly generated projects (BOU-27). The command previously shelled out to `clojure -M:cli:db` which requires `boundary.cli` — a monorepo-only namespace never included in published libraries. Replaced with `clojure -M:user-cli` which calls `boundary.user.shell.cli-entry/run-cli!` directly via `-e` eval, requiring no unpublished code.
- **`boundary-cli`**: Generated `deps.edn` now includes a `:user-cli` alias with all four JDBC drivers (SQLite, PostgreSQL, H2, MySQL) so `bb create-admin` works regardless of which database adapter the project is configured to use.
- **`boundary-cli`**: Generated `config.clj` now defines `user-validation-config`, which `boundary.user.shell.cli-entry` resolves at runtime via `requiring-resolve`.
- **`boundary-tools`**: `bb create-admin` passes the target environment via `BND_ENV` environment variable instead of `-J-Denv=`, matching how `boundary.config/load-config` actually reads the active profile.

## [1.0.1-alpha-21] - 2026-05-04

### Fixed

- **`boundary-user`**: MFA QR code is now generated locally using the ZXing library (`com.google.zxing/core` and `com.google.zxing/javase` 3.5.3) instead of calling the external `api.qrserver.com` service. `generate-qr-code-data-url` returns a `data:image/png;base64,…` URL that works in `<img src>` without any network dependency (#148).
- **`build` (all 25 libraries)**: Each library JAR now embeds a `cljdoc.edn` file containing `{:cljdoc/root "libs/<name>"}`. Without this hint cljdoc defaulted to the repo root and could not find source files located under `libs/{name}/src`, breaking all Clojars cljdoc links (BOU-26, #149).

### Changed

- All 25 libraries bumped to `1.0.1-alpha-21` to re-align lockstep versioning.

## [1.0.1-alpha-20] - 2026-05-01

### Fixed

- **`boundary-cli`**: `boundary new` now generates a full `boundary-tools` task suite in `bb.edn` instead of a minimal 3-task config. The old template used broken `(clojure ["-M:repl-clj"])` syntax that caused `FileNotFoundException: [-M:repl-clj]` on `bb repl`.
- **`boundary-cli`**: Generated `deps.edn` now uses `:repl` alias (consistent with generated-project convention; monorepo uses `:repl-clj`).

### Changed

- All 23 libraries bumped to `1.0.1-alpha-20` to re-align lockstep versioning.

## [1.0.1-alpha-14] - 2026-04-25

### Fixed

- **`boundary-tools`**: `bb scaffold generate` now works in projects created from `boundary-starter` — scaffolder is injected via `-Sdeps` instead of requiring it on the classpath.
- **`boundary-tools`**: `bb smoke-check` no longer fails in generated projects — removed monorepo-only `:docs-lint` alias from required checks.
- **`boundary-tools`**: `bb check` linting no longer includes `libs/*/src libs/*/test` paths when not in the monorepo.
- **`boundary-tools`**: `bb install-hooks` gives a friendly message instead of a Java exception when run outside a git repository.
- **`boundary-tools`**: AI CLI (`bb ai`) falls back to environment variables (`ANTHROPIC_API_KEY`, `OPENAI_API_KEY`, `OLLAMA_URL`) when config has `:provider :no-op` or no AI config is present.
- **`boundary-ai`**: OpenAI-compatible base URLs with a trailing `/v1` suffix no longer produce double `/v1/v1/chat/completions` paths.
- **`boundary-scaffolder`**: Generated `deps.edn` now includes `:clj-kondo` and `:migrate` aliases with all four database drivers (SQLite, PostgreSQL, H2, MySQL).

## [1.0.1-alpha-13] - 2026-04-20

### Added

#### `boundary-devtools` — DX Vision: 6-phase developer experience overhaul
- **Phase 1 — Zero-Friction Onboarding**: Error codes (`BND-*`) with structured messages, ADRs for devtools guidance engine, REPL command center, dev dashboard, error experience, and progressive learning (ADR-024 through ADR-029).
- **Phase 2 — REPL Power**: Introspection tools (`boundary.devtools.core.introspection`), schema exploration (`schema-tools`), documentation lookup (`documentation`), and guidance engine (`guidance`). REPL namespace (`boundary.devtools.shell.repl`) with unified API.
- **Phase 3 — Error Experience**: Error classifier, enricher, and formatter for human-friendly Clojure error messages. Auto-fix suggestions (`boundary.devtools.core.auto_fix`), stacktrace parser, FC/IS checker, HTTP error middleware, and REPL error handler.
- **Phase 4 — Dev Dashboard**: Browser-based dashboard (`localhost:9090`) with pages for system overview, routes, schemas, database, errors, requests, and docs. Hiccup-rendered with custom CSS, served via Ring.
- **Phase 5 — Advanced REPL**: Request/response recording (`boundary.devtools.core.recording`), route testing (`router`), and rapid prototyping (`prototype`). Shell adapters for file-based recording persistence and route simulation.
- **Phase 6 — Dashboard Extensions + AI**: Config editor, security analyzer, jobs dashboard page. AI-powered REPL helpers for code explanation, refactoring suggestions, and documentation generation.

#### `boundary-ai` — REPL AI integration (Phase 6)
- New AI-powered REPL functions: `explain-code`, `suggest-refactor`, `generate-docs` in `boundary.ai.shell.repl`.
- Prompt builders for Phase 6 features in `boundary.ai.core.prompts`.

### Fixed

#### `boundary-cache` — LRU eviction bug (#137)
- **LRU eviction evicting wrong entry when timestamps are identical**: Fixed eviction logic in `boundary.cache.shell.adapters.in_memory` to correctly identify the least-recently-used entry when multiple entries share the same timestamp.

#### `boundary-tools` — BOU-15 deprecated wrapper usage scanner (BOU-15)
- **Detect `:refer`'d deprecated symbols**: `normalize-require-spec` now extracts `:refer [sym ...]` vectors alongside `:as` aliases. A new `extract-referred-symbols` function maps directly referred symbol names to their source namespace. `find-qualified-call-sites` runs a second regex pass for bare `(symbol ...)` call sites, so usage like `(:require [boundary.search.core.index :refer [build-document]])` is no longer silently missed.
- **Detect fully-qualified deprecated calls**: `find-qualified-call-sites` now unconditionally searches for `(namespace/symbol ...)` patterns regardless of whether the file has an alias or `:refer` entry. Calls like `(boundary.search.core.index/build-document ...)` are now correctly reported.

#### `ci` — E2E job disabled
- Disabled the `e2e` CI job with `if: false` to reduce pipeline run time. Tests can be run manually when needed.

### Changed

#### Security — Alpine.js CSP build (#129)
- Migrated to Alpine.js CSP-compatible build to comply with Content Security Policy. Hardened CI pipeline with stricter security checks.

#### Chore — Project data cleanup (#130)
- Moved `boundary-tools` into `libs/tools/` to follow monorepo convention. Removed redundant top-level `boundary-tools/` directory.

## [1.0.1-alpha-12] - 2026-04-06

### Added

#### `boundary-e2e` — Admin UI end-to-end test suite (BOU-10)
- **19 Clojure/spel e2e tests** for the admin Users and Tenants UI — list overviews, detail/edit forms, search with HTMX fragment updates, access control, and soft-delete.
- Shared admin helper namespace (`boundary.e2e.helpers.admin`) with `login-as-admin!`, `login-as-user!`, two-phase HTMX settle waiting (`install-htmx-settle-listener!` / `await-htmx-settle!`), and table/form query utilities.
- Tests build on BOU-9 auth helpers and `with-fresh-seed` fixture for isolated H2 state per test.

### Fixed

#### `platform` — Compile-time PostgreSQL class references
- **Removed compile-time `(:import [org.postgresql.util PGobject])` and `(instance? org.postgresql.util.PSQLException ...)`** from `boundary.user.shell.service`, `boundary.tenant.shell.persistence`, and `boundary.tenant.shell.invite-persistence`. Replaced with runtime class name checks so the REPL starts without the `:db` alias on the classpath.

#### `admin` — Table view UX improvements
- **Single-click row navigation restored**: Clicking any data cell now navigates to the edit form. Previously, editable cells blocked single-click navigation due to an overly broad exclusion in the click handler.
- **Single-click / double-click coexistence**: Added 250ms debounce so single-click navigates to the edit form while double-click triggers inline field editing without conflict.
- **Removed redundant edit action icon**: The per-row edit icon button was removed since single-click navigation covers this. The chevron-right navigation hint is retained on hover.

### Changed

#### `admin` — Compact table view layout
- **Sticky pagination footer**: Pagination bar now sticks to the bottom of the viewport when scrolling long tables, always visible without scrolling down.
- **Compact toolbar**: Replaced the large gradient hero section with a single-row toolbar combining title, record count badge, search, and action buttons — reclaiming ~120px of vertical space.
- **Action buttons right-aligned**: Delete, refresh, and create buttons are now pushed to the right side of the toolbar for visual balance.

#### `admin` — Collapsible sidebar
- **Collapsible sidebar**: Sidebar can now be collapsed to a 64px icon-only mode via toggle button or Ctrl+B keyboard shortcut. State is persisted to localStorage.
- **Hover expand**: Hovering over the collapsed sidebar temporarily expands it; moving away collapses it again. Pin button keeps it expanded.
- **CSP-safe Alpine.js store**: Moved sidebar Alpine.js store initialization from inline script to external `admin-ux.js` to comply with Content Security Policy.
- **Script load order**: `admin-ux.js` now loads before `alpine.min.js` so the sidebar store is registered before Alpine initializes.

### Added

#### `boundary-e2e` — end-to-end test suite for login sequence
- **33 Clojure/spel e2e tests** covering `/web/login`, `/web/register`, and `/api/v1/auth/*` — browser automation + API testing via [spel](https://github.com/Blockether/spel) (Playwright Java wrapper). No Node.js/npm/TypeScript introduced.
- New sub-library `libs/e2e/` with `com.blockether/spel` dependency, isolated behind opt-in `:e2e` alias — normal `clojure -M:test` runs are unaffected.
- `bb e2e`: orchestrator task that starts the app in `:test` profile on port 3100, runs the kaocha `:e2e` suite, and tears down the server.
- `bb run-e2e-server`: standalone task for manual debugging against the test-profile server.
- Test-only `POST /test/reset` endpoint (behind `:test/reset-endpoint-enabled?` config flag) that truncates H2 and re-seeds baseline tenant/users via production services. Guarded by startup assertion (throws in prod/acc) and `bb doctor` check.
- Kaocha `:e2e` suite in `tests.e2e.edn` with `^:e2e` metadata filtering.
- CI: new `e2e` job in `.github/workflows/ci.yml` with Playwright browser cache.

### Fixed

#### `boundary-user` — 5 auth/session bugs discovered by e2e tests
- **MFA handlers**: read `[:session :user :id]` instead of `[:user :id]` from the request — all 4 MFA endpoints (`setup`, `enable`, `disable`, `status`) always returned 500. Fixed by reading `(:user request)` directly.
- **Remember-me checkbox**: `login-submit-handler` checked for `"on"` but the `ui/checkbox` component submitted `"true"` — remember-me never activated. Fixed by accepting any truthy form value.
- **Session validation after login redirect**: `string->instant` in `boundary.core.utils.type-conversion` did not handle `java.time.OffsetDateTime` (returned by H2 for `TIMESTAMP WITH TIME ZONE` columns) — caused NPE in `is-session-valid?`, bouncing users back to login after successful authentication. Fixed by adding `OffsetDateTime` handling.
- **Account lockout not enforced**: `should-allow-login-attempt?` and `calculate-failed-login-consequences` existed in the core layer but were never called from the service layer. Fixed by adding a service-level lockout gate that checks the threshold before delegating to `authenticate-user`. Only true lockout (`:retry-after` present) short-circuits — deactivated/deleted accounts fall through to the normal auth flow to preserve their own error semantics.
- **Session tokens break URL paths**: standard base64 encoding produced `+`, `/`, `=` characters that caused Jetty 400 errors on `GET/DELETE /api/v1/sessions/:token`. Fixed by switching `generate-session-token` to URL-safe base64 (`Base64/getUrlEncoder` without padding). **Breaking change**: existing sessions with old-format tokens will fail validation — users must re-login after deploy.

### Changed

#### `boundary-tools` — 4 new developer helper tools

##### `bb doctor` — Config Doctor (rule-based)
- **Rule-based config validation**: 6 checks against `config.edn` and project files — no AI required.
- `env-refs` (error): detects `#env VAR` references in the `:active` section without `#or` fallback that are not set in the environment.
- `providers` (error): validates `:provider` values against known sets (logging, metrics, error-reporting, payments, AI, cache).
- `jwt-secret` (error): verifies `JWT_SECRET` is set when the user module is active.
- `admin-parity` (warn): checks that admin entity EDN files exist in both `dev/admin/` and `test/admin/`.
- `prod-placeholders` (error): flags placeholder values (`company.com`, `example.com`, `TODO`, `CHANGEME`) in prod/acc configs.
- `wiring-requires` (warn): verifies active Integrant modules have their `module-wiring` require in `wiring.clj`.
- CLI: `bb doctor [--env dev|prod|acc|all] [--ci]`. `--ci` exits non-zero on any error for CI pipelines.
- Structured output with pass/warn/error indicators and actionable fix suggestions.
- New namespace: `boundary.tools.doctor`.

##### `bb setup` — Config Setup Wizard (templates + optional AI)
- **Interactive config setup wizard** with three modes: guided prompts, CLI flags (`--database postgresql --payment stripe`), or AI-powered natural language (`bb setup ai "PostgreSQL with Stripe"`).
- Generates `resources/conf/dev/config.edn`, `resources/conf/test/config.edn`, and `.env.example` from template fragments.
- Component templates for all supported databases (PostgreSQL, SQLite, H2, MySQL), AI providers (Ollama, Anthropic, OpenAI), payment providers (Mock, Stripe, Mollie), cache (Redis, in-memory), and email (SMTP).
- Test config always uses H2 in-memory + mock/no-op providers for fast isolated tests.
- AI mode delegates to `boundary.ai.shell.cli-entry setup-parse`; falls back to interactive if no AI provider is available.
- New namespace: `boundary.tools.setup`.

##### `bb scaffold integrate` — Module Integration (rule-based)
- **Automated module wiring** after `bb scaffold generate`: patches `deps.edn` (source/test paths), `tests.edn` (per-library suite), and `wiring.clj` (module-wiring require).
- `--dry-run` mode previews all changes without writing files.
- Detects already-integrated modules (idempotent).
- Generates Integrant config snippet for manual insertion (config.edn uses Aero reader tags that can't be safely modified programmatically).
- Accessible via both `bb scaffold integrate <module>` and `bb scaffold:integrate <module>`.
- New namespace: `boundary.tools.integrate`.

##### `bb ai admin-entity` — Admin Entity Generator (AI-powered)
- **AI-powered admin entity EDN generation** from natural language descriptions (`bb ai admin-entity "products with name, price, status"`).
- Discovers existing admin entities from `resources/conf/dev/admin/` and includes them as examples in the prompt for style consistency.
- Preview + confirm flow; `--yes` flag for non-interactive use.
- Writes to both `resources/conf/dev/admin/<entity>.edn` and `resources/conf/test/admin/<entity>.edn`.
- Prints post-generation instructions (allowlist registration, `#include` directive).
- Babashka wrapper: `boundary.tools.admin_entity`. Clojure-side additions:
  - `boundary.ai.core.prompts`: `admin-entity-messages`, `setup-parse-messages` prompt builders.
  - `boundary.ai.shell.service`: `generate-admin-entity`, `parse-setup-description` orchestration functions.
  - `boundary.ai.shell.cli-entry`: `cmd-admin-entity`, `cmd-setup-parse` subcommands.

##### CI / developer experience
- `bb.edn`: 3 new tasks registered (`doctor`, `setup`, `scaffold:integrate`) + 3 new requires (`boundary.tools.doctor`, `boundary.tools.setup`, `boundary.tools.integrate`).
- `bb ai` help text and dispatch updated with `admin-entity` and `setup-parse` subcommands.
- `bb scaffold` help text and dispatch updated with `integrate` subcommand.
- `AGENTS.md` (root): new tools added to Quick Reference and namespace table.
- `CLAUDE.md`: new commands added to Scripting section.
- `boundary-tools/AGENTS.md`: comprehensive documentation for all 4 tools with examples, tables, and workflow guides.
- `libs/ai/AGENTS.md`: features list updated to 7, service API examples added, 3 new pitfalls documented (#9–#11).
#### `boundary-realtime` — Ring WebSocket handler
- **Ring 1.15 WebSocket upgrade handler** (`boundary.realtime.shell.handlers.ring-websocket`): bridges Ring's map-based `::ring.websocket/listener` response to the existing `IRealtimeService` connect/disconnect lifecycle. JWT authentication via `token` query parameter; on-open creates adapter and registers connection, on-close/on-error triggers disconnect cleanup.
- `websocket-handler` accepts keyword options: `:token-param` (default `"token"`) and `:on-message` for optional client→server bidirectional messaging.
- `ring/ring-core 1.15.3` added to `libs/realtime/deps.edn`.
- 6 integration tests covering: missing token → 400, listener response structure, custom token param, on-open registration, on-close cleanup, on-error cleanup.

#### `boundary-payments` — new library
- **Multi-provider payment abstraction**: `IPaymentProvider` protocol in `boundary.payments.ports` with `create-checkout-session`, `get-payment-status`, `process-webhook`, and `verify-webhook-signature` methods. Implementations: `StripePaymentProvider`, `MolliePaymentProvider`, `MockPaymentProvider` (development/tests).
- **Malli schemas**: `CheckoutRequest`, `CheckoutResult`, `PaymentStatusResult` (`:pending`/`:paid`/`:failed`/`:cancelled`), `WebhookResult` (`:payment.paid`/`:payment.failed`/`:payment.cancelled`/`:payment.authorized`).
- **Pure core layer** (`boundary.payments.core.provider`): `cents->euro`, `normalize-event-type`, `mollie-status->event-type`, `mollie-status->payment-status`, `stripe-event->event-type`.
- **Stripe adapter**: Checkout Session creation with `payment_intent_data[metadata][checkout_id]` for webhook correlation, HMAC-SHA256 signature verification with constant-time comparison, 300s timestamp tolerance, graceful handling of malformed `Stripe-Signature` headers.
- **Mollie adapter**: Payment creation via Mollie API v2, status polling via `get-payment-status`, form-POST webhook processing with payment fetch-back verification.
- **Integrant component**: `:boundary/payment-provider` with `:provider` (`:mock`/`:mollie`/`:stripe`), `:api-key`, `:webhook-secret`, `:webhook-base-url`.
- **Application wiring**: `payments-module-config` in `boundary.config`, `boundary.payments.shell.module-wiring` loaded via platform wiring, `boundary/payments` dependency added to `libs/platform/deps.edn`.
- 19 tests, 111 assertions, 0 failures (`^:unit` + `^:integration`).
- `libs/payments/deps.edn`: standalone library with `clj-http`, `cheshire`, `malli`, `integrant`, `tools.logging`.

#### `boundary-ai` — new library (Phase 19 of Boundary Roadmap)
- **Multi-provider AI abstraction**: `IAIProvider` protocol in `boundary.ai.ports` with `complete`, `complete-json`, and `provider-name` methods. Implementations: `OllamaProvider` (offline-first, no API key), `AnthropicProvider`, `OpenAIProvider`, `NoOpProvider` (test stub).
- **Automatic provider fallback**: configure a `:fallback` provider in `:boundary/ai-service`; if the primary fails, the fallback is used transparently.
- **Feature 1 — NL Scaffolding** (`bb scaffold ai "<description>" [--yes]`): parses a natural language module description into a validated `ModuleGenerationRequest` spec and delegates to the existing scaffolder pipeline. Preview + confirm by default; use `--yes` for non-interactive generation.
- **Feature 2 — Error Explainer** (`bb ai explain`, `(ai/explain *e)`): reads a Clojure/Boundary stack trace, extracts referenced source files, and returns a structured root-cause + fix-suggestion using framework-specific system prompts.
- **Feature 3 — Test Generator** (`bb ai gen-tests <file>`): reads a source file, detects test type (`:unit` for `core/`, `:contract` for `adapters/`, `:integration` otherwise), and generates a complete Kaocha-compatible test namespace.
- **Feature 4 — SQL Copilot** (`bb ai sql "<description>"`, `(ai/sql "...")`): translates a natural language query description into HoneySQL map + explanation + raw SQL preview. Auto-discovers schema context from `schema.clj` files.
- **Feature 5 — Documentation Wizard** (`bb ai docs --module <path> --type agents|openapi|readme`): generates AGENTS.md developer guides, OpenAPI 3.x YAML, or README.md from source files.
- **REPL helpers** (`boundary.ai.shell.repl`): `(ai/explain *e)`, `(ai/sql "...")`, `(ai/gen-tests "path/to/file.clj")` — bind service once with `(ai/set-service! system-service)`.
- **Integrant component**: `:boundary/ai-service` with `:provider`, `:model`, `:base-url`/`:api-key`, and optional `:fallback` sub-config.
- **Malli schemas**: `Message`, `AIRequest`, `AIResponse`, `ProviderConfig`, `AIConfig`.
- **Pure core layer** (`boundary.ai.core.*`): `prompts.clj` (system + user prompt builders for all 5 features), `context.clj` (module name extraction, stack trace parsing, function signature discovery, schema context), `parsing.clj` (JSON response parser, module spec → CLI args converter, SQL + test code extractors).
- 26 tests, 88 assertions, 0 failures (`^:unit` + `^:integration`).
- `libs/ai/AGENTS.md`: 7-section developer guide covering provider setup, REPL usage, CLI reference, common pitfalls (8 patterns), testing commands.
- `libs/ai/deps.edn`: standalone library with `clj-http`, `cheshire`, `malli`, `integrant`, `tools.logging`.

#### CI / developer experience
- `.github/workflows/ci.yml`: `test-ai` job added (`needs: lint`); `libs/ai/src` added to the lint step; `test-ai` wired into `test-summary`.
- `.github/workflows/publish.yml`: `boundary-ai` added to Layer 4 (standalone, no inter-library dependencies); updated release body and step summary.
- `scripts/ai.clj`: new Babashka script — `bb ai explain`, `bb ai gen-tests`, `bb ai sql`, `bb ai docs`.
- `scripts/scaffold.clj`: `bb scaffold ai "<description>"` subcommand added.
- `bb.edn`: `ai` task added.
- `AGENTS.md` and `CLAUDE.md`: `ai` added to library listing, test command reference, Babashka commands, and Library-Specific Guides table. Version bumped to 3.5.0.
- `resources/conf/dev/config.edn`: `:boundary/ai-service` added (Ollama primary, Anthropic fallback).
- `resources/conf/test/config.edn`: `:boundary/ai-service {:provider :no-op}` for test isolation.

#### `boundary-calendar` — new library (Phase 2 / Q3 2026 roadmap)
- **`defevent` macro** and in-process registry (atom-backed, same pattern as `defreport` in `boundary-reports`): register named event type schemas at load time; `get-event-type`, `list-event-types`, `clear-registry!`.
- **`boundary.calendar.schema`**: Malli schemas — `EventData`, `EventDef`, `OccurrenceResult`, `ConflictResult`; helpers `valid-event?`, `explain-event`, `valid-event-def?`.
- **`boundary.calendar.core.event`**: pure helpers — `duration`, `all-day?`, `within-range?`.
- **`boundary.calendar.core.recurrence`**: DST-aware RRULE expansion via ical4j 4.x `Recur` with `ZonedDateTime` seeds; `recurring?`, `occurrences`, `next-occurrence`, `expand-event`.
- **`boundary.calendar.core.conflict`**: pairwise conflict detection — `overlaps?`, `conflicts?`, `find-conflicts` (returns `ConflictResult` maps with `:overlap-start`/`:overlap-end`).
- **`boundary.calendar.core.ui`**: pure Hiccup calendar views — `event-badge`, `day-cell`, `month-view`, `week-view`, `mini-calendar`.
- **`boundary.calendar.ports`**: `CalendarAdapterProtocol` (`export-ical`, `import-ical`).
- **`boundary.calendar.shell.adapters.ical`**: `ICalAdapter` backed by `org.mnode.ical4j/ical4j 4.0.3`; TZID extracted via regex from property text (ical4j 4.x creates synthetic zone IDs internally).
- **`boundary.calendar.shell.service`**: public API — `export-ical`, `import-ical`, `ical-feed-response` (returns Ring response with `Content-Type: text/calendar; charset=utf-8`).
- 30 tests, 87 assertions, 0 failures (`^:unit` + `^:integration` round-trip).
- `libs/calendar/AGENTS.md`: 11-section developer guide covering DST pitfalls, RRULE examples, ical4j 4.x API notes, registry pollution warning, REPL smoke check.
- `docs-site/content/guides/calendar.adoc` (weight 68): user-facing how-to guide.
- `docs-site/content/api/calendar.adoc` (weight 50): complete function API reference.
- `dev-docs/adr/ADR-011-calendar-library.adoc`: architecture decision record (7 decisions, alternatives considered).

#### `boundary-reports` — added to CI (was missing)
- `test-reports` job added to `.github/workflows/ci.yml`; `libs/reports/src` added to the lint step.

#### CI / developer experience
- `.github/workflows/ci.yml`: `test-calendar` and `test-reports` jobs added (both `needs: lint`; standalone, no inter-library dependencies). Both wired into `test-summary`.
- `AGENTS.md` and `CLAUDE.md`: `reports` and `calendar` added to library listing, test command reference, and Library-Specific Guides table. New **"Adding a New Library to CI"** checklist section in `AGENTS.md`.

#### `boundary-workflow` — new library (Phase 2 / Q3 2026 roadmap)
- **`defworkflow` macro** and in-process registry: declare state machine definitions as data; `get-workflow`, `list-workflows`, `clear-registry!`.
- **`boundary.workflow.schema`**: Malli schemas — `WorkflowDefinition`, `WorkflowInstance`, `TransitionDef`, `AuditEntry`; state/transition validation at definition time.
- **`boundary.workflow.core.machine`**: pure state machine logic — `can-transition?`, `find-transition`, permission checks against `:required-permissions`, guard evaluation.
- **`boundary.workflow.core.transitions`**: `available-transitions-with-status` — returns all candidate transitions with `:enabled?`, `:label`, `:reason` for a given state and actor-roles.
- **`boundary.workflow.core.audit`**: pure audit entry constructors.
- **`boundary.workflow.ports`**: `IWorkflowStore`, `IWorkflowEngine`, `IWorkflowRegistry` protocols.
- **`boundary.workflow.shell.persistence`**: DB persistence via next.jdbc + HoneySQL (`IWorkflowStore` implementation).
- **`boundary.workflow.shell.service`**: orchestration — load → validate → persist → side-effects; `create-workflow-service` factory accepts optional `job-queue` and `guard-registry`.
- **Guard registry**: functions registered at service creation time; receive transition `:context` map; return boolean.
- **Side effects**: job-type keywords on `TransitionDef` (`:side-effects [:notify-user]`); enqueued via `boundary-jobs` after successful transition; silently skipped if no job queue configured.
- **`boundary.workflow.shell.http`**: REST API — `POST /workflow/instances` (start), `POST /workflow/instances/:id/transition`, `GET /workflow/instances/:id` (state + `availableTransitions`), `GET /workflow/instances/:id/audit`.
- **`boundary.workflow.shell.module-wiring`**: Integrant `:boundary/workflow` key; depends on `:boundary/database-context` (required) and `:boundary/job-queue` (optional).
- `libs/workflow/AGENTS.md`: developer guide covering `defworkflow` syntax, guards, side effects, auto-transitions, hooks, and Integrant wiring.
- `docs-site/content/guides/workflow.adoc`: user-facing how-to guide.

#### `boundary-workflow` — lifecycle hooks, auto-transitions, available-transitions
- `:hooks` map on `WorkflowDefinition`: supports `:on-enter-<state>`, `:on-exit-<state>`, and `:on-any-transition` keys. Hooks receive the updated `WorkflowInstance` and fire synchronously after each successful transition (after the audit entry is saved). Exceptions are caught and logged; they do not roll back the transition.
- `:auto? true` on `TransitionDef`: marks a transition as system-initiated. `process-auto-transitions!` port method fires all eligible auto-transitions for a given workflow; uses `[:system]` actor-roles (no user permission check). Returns `{:attempted :processed :failed}` counts.
- `available-transitions` port method: returns candidate transitions with `:enabled?`, `:label`, and `:reason` fields for the current state and actor-roles. Exposed on the `GET /api/workflow/instances/:id` HTTP response as `availableTransitions`.
- `:label` on `TransitionDef` and `:state-config` map on `WorkflowDefinition` for human-readable display names.
- `available-transitions-with-status` pure function in `boundary.workflow.core.transitions`.

#### `boundary-search` — filter support
- `:filters` key on `SearchDefinition`: declares filterable keyword dimensions (e.g. `[:tenant-id :category-id]`).
- `:filter-values` opt in `index-document!` and `build-document`: stores filter data as compact JSON in a new `filters TEXT` column.
- Filter SQL at search time: PostgreSQL uses `d.filters::jsonb->>'key' = ?`; H2/SQLite uses `INSTR(filters, '"key":"val"') > 0` (H2 2.4.x has no JDBC JSON function support).
- `filter-key->json-key` utility in `boundary.search.core.index` (kebab → snake conversion for JSON storage).
- Migration: `resources/migrations/20260312000000-search-filters.{up,down}.sql`.

#### `boundary-admin` — Admin UI Frontend Redesign ("Refined Editorial")

##### Typography & Self-Hosted Fonts
- **DM Sans** (display/body) + **JetBrains Mono** (code/monospace) replace generic system fonts.
- Self-hosted woff2 files under `/fonts/` for CSP compliance (`font-src 'self'`); no external CDN dependency.
- New `fonts.css` with variable-weight `@font-face` declarations (DM Sans 300–700, JetBrains Mono 400–600).
- Font stack tokens updated in `boundary-tokens.css`: `--font-sans`, `--font-display`, `--font-mono`.

##### Design Token Refinements
- **Shadows**: Multi-layered, softer box-shadows (`--shadow-sm` through `--shadow-2xl`) for modern depth.
- **Border radii**: Slightly rounder (`--radius-sm` 6px, `--radius-md` 8px, `--radius-lg` 12px, `--radius-xl` 16px).
- **Transitions**: Spring-like easing curves (`--transition-fast`, `--transition-normal`, `--transition-slow`, `--transition-bounce`).
- **Surface colors**: Warmer light-mode palette (stone tones instead of blue-tinted slate).
- New tokens: `--shadow-card-hover`, `--shadow-inner-glow`, `--tracking-tight`, `--tracking-tighter`, `--topbar-backdrop`.

##### Admin Shell & Sidebar Polish
- Sidebar: subtle gradient background, smooth left-border accent indicator on active/hover nav items.
- Topbar: frosted glass effect with `backdrop-filter: blur(12px) saturate(180%)`.
- Dark mode variants for both sidebar and topbar.

##### Dashboard Redesign
- Hero section with gradient background, decorative radial glow, tighter heading typography.
- Entity cards with hover elevation (`translateY(-2px)`), icon color inversion on hover.
- New `.entity-card-link`, `.entity-card-icon`, `.entity-card-title`, `.entity-card-count`, `.entity-card-description` classes.

##### Entity List Page Polish
- Table wrapper with border-radius, subtle shadow, and overflow hidden.
- Header row: uppercase, letter-spaced, muted color for clean data-grid appearance.
- Row hover with primary-faint background; subtle zebra striping; last-row border removal.
- Search toolbar: unified container with focus ring animation.
- Pagination: pill-style buttons with hover highlight.

##### Form Styling Enhancements
- Form cards with clean borders and radius.
- Input fields: smooth focus transition with 3px primary-faint ring.
- Error state with red border and error-bg ring.
- Labels, help text, and required indicators refined.
- Primary buttons with subtle shadow and hover lift (`translateY(-1px)`).

##### Micro-Interactions & Animation
- `fadeInUp` keyframe for page content entry with staggered delays.
- `tableRowReveal` keyframe for HTMX-loaded table rows (staggered first 10 rows).
- Sidebar nav: background slide animation via `::after` pseudo-element with `scaleX` transform.
- Entity card grid: staggered reveal (50ms intervals, up to 8 cards).
- `@media (prefers-reduced-motion: reduce)` disables all animations.

##### Dark Mode Refinement
- Warmer dark surfaces with blue undertone (`#0c0f17` base).
- Softer borders using `rgba(255,255,255,0.08)`.
- Colored shadow glow on card hover in dark mode.
- Table row hover uses primary color at 6% opacity.

##### Badge & Status Component Polish
- Dot indicator (6px circle) before status text for success/error states.
- Pill-shaped badges with `border-radius: var(--radius-full)`.

#### `boundary-admin` — UX Enhancements (6 features)

##### 1. HTMX Loading Progress Bar
- Fixed top-of-page progress bar appears during all HTMX requests.
- Animated gradient stripe with smooth show/hide transitions.
- Wired to `htmx:beforeRequest` / `htmx:afterRequest` / `htmx:responseError` events.

##### 2. Toast Notification System
- Slide-in toast notifications with 4 variants: success, error, warning, info.
- Each variant has a distinct SVG icon and color scheme.
- Auto-dismiss after configurable duration (default 4s) with progress bar indicator.
- Triggered via HTMX `HX-Trigger: {"showToast": {...}}` response header or `window.AdminUX.showToast()` JS API.
- Server-rendered flash messages (`.alert-success`, `.alert-error`, etc.) auto-converted to toasts on page load.
- `escapeHtml()` prevents XSS in toast title/message content.

##### 3. Clickable Table Rows
- Entity list table rows navigate to detail page on click (`data-href` attribute).
- Smart exclusion: clicks on `a`, `button`, `input`, `select`, `textarea`, `.actions-cell`, `.checkbox-cell`, and `td.editable` are ignored (preserves inline editing).
- Visual hover feedback with chevron navigation hint.

##### 4. Skeleton Loading Screens
- Table bodies replaced with shimmer-animated skeleton rows during HTMX fetch.
- Column count auto-detected from `<thead>`.
- Original table content saved and **restored on HTMX error** (no permanent skeleton state).
- 6 width variants (`w-full`, `w-3-4`, `w-1-2`, `w-1-3`, `w-1-4`) for visual variety.

##### 5. Styled Delete Confirmation Modal
- Custom modal replaces native `window.confirm()` for all delete operations.
- Intercepts `htmx:confirm` event on elements with `hx-delete` or `.danger` class.
- Danger icon, title, message, Cancel/Delete buttons with focus trap.
- Close on Escape key, backdrop click, or Cancel button.
- Translated labels read from `data-confirm-title`, `data-confirm-cancel`, `data-confirm-label` attributes (server-rendered via `[:t ...]` i18n markers); falls back to English.

##### 6. Accessibility — Reduced Motion Support
- `removeAfterAnimation()` helper checks `prefers-reduced-motion: reduce` and removes DOM elements immediately instead of waiting for `animationend` (which never fires when `animation: none`).
- Applied to toast dismissal and modal close.
- All CSS animations gated behind `@media (prefers-reduced-motion: reduce)`.

#### `boundary-admin` — Delete Flow Improvements
- Delete handler now uses `HX-Redirect` instead of empty response with `HX-Trigger`.
- `return_to` query parameter preserved through the delete flow for context-aware redirect.
- **Open redirect prevention**: `return_to` validated to start with `/web/admin/`; invalid values fall back to entity list.

#### `boundary-admin` — Pagination Enhancements
- `page-window` algorithm improved: single-page gaps show the actual page number instead of an ellipsis (e.g. `1 2 3 ... 8` instead of `1 ... 3 ... 8` when page 2 is the only gap).
- All pagination labels internationalized with `[:t ...]` markers (8 new i18n keys).

#### `boundary-i18n` — New Translation Keys
- 12 new keys added to both `en.edn` and `nl.edn`:
  - Pagination: `:admin/pagination-showing`, `:admin/pagination-of`, `:admin/pagination-label`, `:admin/pagination-first-page`, `:admin/pagination-previous-page`, `:admin/pagination-next-page`, `:admin/pagination-last-page`, `:admin/pagination-page`.
  - Modal buttons: `:admin/modal-button-cancel`, `:admin/modal-button-delete`.

#### `boundary-admin` — tenant entity + dashboard stats
- **Tenant admin entity config**: `resources/conf/{dev,test}/admin/tenants.edn` — list/search fields, status enum filter (active/suspended/deleted), field groups (Identity, State, Settings), readonly system fields.
- **Dashboard entity counts**: `admin-home-handler` now calls `count-entities` for each registered entity and passes the stats map to `admin-home`, so entity tiles show real counts instead of always displaying "0".
- Tenants registered in dev and test config allowlists (`#{:users :tenants}`).

#### `boundary-tenant` — convenience functions and protocol extension
- `tenant-provisioned?` public function in `boundary.tenant.shell.provisioning`: checks if a tenant's schema exists in PostgreSQL; returns `false` for non-PostgreSQL databases; throws on missing `:schema-name`.
- `list-tenant-schemas` public function in `boundary.tenant.shell.provisioning`: lists all `tenant_*` schemas in PostgreSQL; returns empty vector for non-PostgreSQL databases.
- `ITenantSchemaProvider` protocol extended with `tenant-provisioned?` and `list-tenant-schemas` methods; `TenantSchemaProvider` record updated to implement both.
- `dev-docs/adr/ADR-020-tenant-database-scope.adoc`: decision to keep tenant provisioning PostgreSQL-only; MySQL/SQLite version promises removed from README.

### Changed

- `boundary-admin` UI theme evolved from "Cyberpunk Professionalism" (Geist + Indigo/Lime) to **"Refined Editorial"** (DM Sans + JetBrains Mono, warmer surfaces, layered shadows, spring-eased transitions). Dark mode refined with blue-tinted surfaces and colored shadow glows.
- `boundary-admin` entity card markup restructured: icon standalone on its own line, then title, description, and count as metadata.
- `boundary-admin` delete handler: returns `HX-Redirect` header instead of empty body with `HX-Trigger: entityDeleted`.
- `boundary-admin` event listeners: all 7 `document.body.addEventListener` calls changed to `document.addEventListener` to survive HTMX body swaps (`hx-target="body" hx-swap="outerHTML"`).
- `boundary-ui-style` CSS bundle: `fonts.css` added as first entry in `admin-pilot-css`; `admin-ux.js` added to `admin-pilot-js`.
- `boundary-ui-style` keyboard.js: confirm modal escape handling added; debug mode disabled.
- `boundary-tenant` promoted from "Active" to "Stable" in `PROJECT_STATUS.adoc`. All convenience functions documented in README are now implemented; 70 tests, 474 assertions, 0 failures.
- `boundary-tenant` README: fixed middleware naming (`wrap-tenant-resolver` → `wrap-tenant-resolution`), removed non-existent `wrap-require-tenant` (use `:require-tenant? true` option instead), clarified middleware locations (platform lib vs tenant lib), replaced MySQL/SQLite roadmap promises with ADR-020 reference.
- `boundary-tenant` integration tests: removed stale "DEFERRED" comment — tests pass with mock observability services and H2 in-memory DB.
- `boundary-external` promoted from "In Development" to "Active" (Twilio, SMTP/IMAP adapters production-capable). Stripe moved to `boundary-payments`.
- Root `AGENTS.md` updated: `workflow` and `search` added to library structure, test commands, and Library-Specific Guides table. Version bumped to 3.3.0.
- `libs/workflow/AGENTS.md` and `libs/search/AGENTS.md` updated to document all new features.
- `docs-site/content/guides/workflow.adoc` and `docs-site/content/guides/search.adoc` updated with new API examples, filter DDL, migration notes, and hook/auto-transition reference.

### New Files

- `libs/ui-style/resources/public/js/admin-ux.js` — Central JS for all 5 UX features (~340 lines).
- `libs/ui-style/resources/public/css/fonts.css` — Self-hosted `@font-face` declarations.
- `libs/ui-style/resources/public/fonts/dm-sans-latin.woff2` (63 KB).
- `libs/ui-style/resources/public/fonts/dm-sans-italic-latin.woff2` (76 KB).
- `libs/ui-style/resources/public/fonts/jetbrains-mono-latin.woff2` (31 KB).

### Tests

- 3044 tests, 15742 assertions, 0 failures across all libraries (`clojure -M:test:db/h2`).
- 113 admin tests, 823 assertions, 0 failures (`clojure -M:test:db/h2 :admin`).
- New test namespaces: `workflow.core.transitions-test` (available-transitions-with-status), `workflow.shell.service-test` (hooks, auto-transitions), `search.core.query-test` (filter SQL), `search.shell.persistence-test` (filter round-trip).

---

## [1.0.0-alpha] - 2026-02-14

### 🎉 Initial Release

The first production-ready release of the Boundary Framework - a batteries-included web framework for Clojure that brings Django's productivity and Rails' conventions with functional programming rigor.

### Architecture

#### Functional Core / Imperative Shell (FC/IS)
- **Pure business logic** in `core/` namespaces (no side effects)
- **I/O and side effects** in `shell/` namespaces
- **Protocol definitions** in `ports.clj` for dependency injection
- **Consistent module structure** across all libraries

#### Library Organization (Monorepo)
- **13 independently publishable libraries** via Clojars
- **Modular design** - use only what you need
- **Zero lock-in** - each library is a standard deps.edn dependency

### Core Libraries

#### `boundary-core` (0.1.0)
Foundation library with essential utilities:
- **Validation**: Malli-based schema validation with human-readable error messages
- **Interceptors**: Declarative cross-cutting concerns
- **Utilities**: Case conversion (kebab-case ↔ snake_case), type conversion, PII redaction
- **Feature flags**: Runtime feature toggles

#### `boundary-observability` (0.1.0)
Multi-provider observability infrastructure:
- **Logging**: Structured logging with Datadog and stdout adapters
- **Metrics**: Counter, gauge, histogram, summary (Datadog StatsD protocol)
- **Error reporting**: Sentry integration with PII redaction
- **Audit logging**: Security and compliance event tracking
- **Interceptor pattern**: Automatic breadcrumbs, logging, metrics (50% code reduction)

#### `boundary-platform` (0.1.0)
HTTP and database infrastructure:
- **HTTP server**: Jetty-based with Integrant lifecycle
- **Routing**: Reitit with normalized route format
- **Database**: HikariCP connection pooling, next.jdbc integration
- **Migrations**: Flyway-based schema migrations
- **CLI**: Command-line interface utilities
- **HTTP interceptors**: Auth, rate limiting, audit (declarative)

#### `boundary-user` (0.1.0)
Authentication and authorization:
- **JWT authentication**: Secure token-based auth
- **Password security**: bcrypt hashing with configurable rounds
- **Multi-Factor Authentication (MFA)**: TOTP-based 2FA (production-ready)
- **Role-based access control (RBAC)**: Fine-grained permissions
- **User management**: CRUD operations with soft delete
- **Account security**: Login attempt tracking, account lockout (5 failures = 15min lockout)

#### `boundary-admin` (0.1.0)
Auto-generated CRUD admin interface (Django Admin for Clojure):
- **Schema introspection**: Auto-detect entity config from database schema
- **Zero-config CRUD**: Create, read, update, delete with no boilerplate
- **Search and filtering**: Full-text search across configurable fields
- **Pagination**: Offset-based with page size control
- **Sorting**: Multi-column sorting (client-side)
- **Field widgets**: Auto-inferred form inputs (text, email, checkbox, select, textarea, date, datetime)
- **Field grouping**: Organize forms with collapsible sections
- **Soft delete support**: Respect `deleted_at` columns
- **Permissions**: Role-based access (admin-only by default, Week 2+ entity-level permissions)
- **HTMX-powered**: Server-side rendering with progressive enhancement
- **Cyberpunk Professionalism UI**: Indigo (#4f46e5) + Lime (#65a30d), Geist fonts, dark mode

#### `boundary-storage` (0.1.0)
File storage abstraction:
- **Local storage**: File system-based storage
- **S3 storage**: Amazon S3 integration (not included in 1.0.0)
- **Validation**: File size, content type, extension validation
- **Security**: Filename sanitization, path traversal prevention
- **Signed URLs**: Temporary access links

#### `boundary-scaffolder` (0.1.0)
Production-ready module generator:
- **Complete module generation**: 9 source files (core, shell, ports, schema, wiring)
- **Test generation**: 3 test files (unit, integration, contract)
- **Migration generation**: 1 Flyway migration file
- **FC/IS architecture**: Zero linting errors, follows all conventions
- **Entity support**: Multi-field entities with types (string, integer, decimal, boolean, text, date, datetime, uuid, json)
- **Field constraints**: Required, unique, indexed

#### `boundary-cache` (0.1.0)
Distributed caching:
- **Redis adapter**: Production-ready caching
- **In-memory adapter**: Development and testing
- **TTL support**: Automatic expiration
- **Tenant scoping**: Multi-tenant cache isolation
- **Atomic operations**: Thread-safe cache access

#### `boundary-jobs` (0.1.0)
Background job processing:
- **In-memory queue**: Development and testing (Redis adapter planned)
- **Job lifecycle**: Enqueue, dequeue, retry, dead letter queue
- **Tenant context**: Multi-tenant job isolation
- **Priority queues**: High, normal, low priority
- **Scheduled jobs**: Future execution with `run-at` timestamp
- **Worker pool**: Parallel job processing with configurable concurrency
- **Retry logic**: Exponential backoff (1s, 2s, 4s, 8s, 16s)

#### `boundary-realtime` (0.1.0)
WebSocket-based real-time communication:
- **JWT authentication**: Secure WebSocket connections via boundary/user
- **Point-to-point messaging**: Send to specific user across all devices
- **Broadcast messaging**: Send to all connections
- **Role-based routing**: Send to users with specific role
- **Topic-based pub/sub**: Subscribe to arbitrary topics
- **Connection registry**: Track active WebSocket connections
- **Production-ready**: Phoenix Channels for Clojure

#### `boundary-tenant` (0.1.0)
Multi-tenancy infrastructure:
- **Tenant management**: CRUD operations for tenant entities
- **PostgreSQL schema isolation**: Per-tenant database schemas
- **Tenant context**: Thread-local tenant resolution
- **Job integration**: Tenant-scoped background jobs
- **Cache integration**: Tenant-scoped caching
- **Lifecycle**: Create, provision, suspend, activate, delete

#### `boundary-email` (0.1.0)
Email infrastructure:
- **SMTP adapter**: Production-ready email sending
- **Email preparation**: Validation, header formatting, recipient normalization
- **Async support**: Non-blocking email delivery
- **Attachment support**: File attachments via multipart/mixed

#### `boundary-external` (0.1.0) - **In Development**
External service adapters:
- **Skeleton implementation**: Not production-ready
- **Week 2+ roadmap**: HTTP client, API adapters, webhooks

### Features

#### Auto-CRUD Admin Interface
- **Django Admin for Clojure**: Auto-generated CRUD UIs from database schema
- **Zero boilerplate**: No manual form definitions required
- **Schema introspection**: Automatically detects entity structure, primary keys, soft delete
- **Customizable**: Override auto-detected config with manual settings
- **Field ordering**: Control form field display order via `:field-order`
- **Field grouping**: Organize forms into collapsible sections via `:field-groups`
- **Widget inference**: Smart form inputs based on field names and types
- **Relationship detection (Week 2+)**: Foreign key relationships, belongs-to, has-many

#### Multi-Factor Authentication (MFA)
- **TOTP-based**: RFC 6238 compliant Time-based One-Time Passwords
- **QR code generation**: Easy mobile app pairing
- **Backup codes**: 10 single-use recovery codes per user
- **Grace period**: 7-day enrollment window after setup
- **Login flow**: Email/password + TOTP code
- **API endpoints**: `/api/auth/mfa/setup`, `/api/auth/mfa/enable`, `/api/auth/mfa/verify`
- **Status**: ✅ Production Ready

#### HTTP Interceptors
- **Declarative pattern**: Auth, rate limiting, audit as route metadata
- **Three phases**: `:enter` (request), `:leave` (response), `:error` (exception)
- **Built-in interceptors**: Request logging, metrics, error reporting, correlation IDs
- **Composable**: Stack multiple interceptors per route
- **Example**:
  ```clojure
  {:path "/api/admin"
   :methods {:post {:handler 'handlers/create-resource
                    :interceptors ['auth/require-admin 'audit/log-action]
                    :summary "Create admin resource"}}}
  ```

#### Observability Interceptor Pattern
- **Multi-layer**: Service layer + persistence layer
- **Automatic**: Logging, metrics, error reporting, breadcrumbs
- **50% code reduction**: Eliminates boilerplate in 31/31 methods (user module)
- **Consistent error handling**: Standardized across all operations
- **Example**:
  ```clojure
  (defn create-user [this user-data]
    (service-interceptors/execute-service-operation
     :create-user
     {:user-data user-data}
     (fn [{:keys [params]}]
       ;; Business logic here - observability automatic
       (let [user (user-core/prepare-user (:user-data params))]
         (.create-user repository user)))))
  ```

#### API Pagination
- **Offset-based**: `limit` and `offset` parameters
- **RFC 5988 Link headers**: `first`, `prev`, `next`, `last` relations
- **Cursor-based (Week 2+)**: Planned for large datasets

#### Configuration Management
- **Aero-based**: Environment-specific profiles (`dev`, `test`, `prod`)
- **`#include` support**: Modular config files per module
- **Environment variables**: Override via `BND_ENV`
- **Example**: Admin entity configs in `resources/conf/{env}/admin/{module}.edn`

#### Database Support
- **Development**: SQLite (zero-config)
- **Testing**: H2 in-memory (via `:test` alias)
- **Production**: PostgreSQL (with schema isolation for multi-tenancy)
- **Migrations**: Flyway-based with `clojure -M:migrate up`

### Documentation

#### Comprehensive Documentation Site
- **Hugo-powered**: Static site generator with AsciiDoc support
- **Content**:
  - **Architecture Decision Records (ADRs)**: 8 documents
  - **Architecture guides**: 18 documents (FC/IS, ports/adapters, module structure)
  - **User guides**: 23 documents (authentication, admin, storage, MFA)
  - **API reference**: Complete API documentation
  - **Examples**: 5 code examples
  - **Getting started**: 6 onboarding guides
- **Deployed**: GitHub Pages at `https://thijs-creemers.github.io/boundary/`
- **Local dev**: `hugo server` in `docs-site/` directory

#### Developer Resources
- **AGENTS.md**: Complete developer guide (commands, patterns, conventions, troubleshooting)
- **Interactive Cheat Sheet**: `docs/cheatsheet.html` with client-side search, copy-to-clipboard
- **README.md**: Elevator pitches for developers (148 words) and management (94 words)
- **Scaffolder README**: Complete module generation workflow

#### Key Documentation Files
- **Architecture guides**: FC/IS patterns, design decisions
- **MFA Setup Guide**: Multi-factor authentication integration
- **API Pagination**: Offset and cursor pagination
- **Observability Integration**: Custom adapters, configuration
- **HTTP Interceptors**: Technical specification (ADR-010)
- **PRD**: Product vision and requirements

### Naming Conventions

#### ✅ ALWAYS Use kebab-case Internally
- **All Clojure code**: `:password-hash`, `:created-at`
- **Database (at boundary only)**: `password_hash`, `created_at`
- **API (at boundary only)**: `passwordHash`, `createdAt`
- **Conversion utilities**: `snake-case->kebab-case-map`, `kebab-case->snake-case-map`

**Why**: Recent bug caused authentication failures because service layer used `:password_hash` but entities had `:password-hash`. This convention prevents such mismatches.

### Testing

#### Comprehensive Test Suite
- **Test types**:
  - **Unit tests**: Pure functions, no mocks (`:unit` metadata)
  - **Integration tests**: Service with mocked deps (`:integration` metadata)
  - **Contract tests**: Adapters with real DB (`:contract` metadata)
- **Test commands**:
  ```bash
  clojure -M:test:db/h2                    # All tests
  clojure -M:test:db/h2 :core              # Core library
  clojure -M:test:db/h2 --focus-meta :unit # Unit tests only
  clojure -M:test:db/h2 --watch :core      # Watch mode
  ```
- **Coverage**: ~90-95% docstring coverage, comprehensive test coverage

#### Validation Snapshot Testing
- **Graph generation**: Visualize validation rules
- **Coverage reports**: Per-module validation coverage
- **Commands**:
  ```bash
  clojure -M:repl-clj <<'EOF'
  (require '[boundary.shared.tools.validation.repl :as v])
  (spit "build/validation-user.dot" (v/rules->dot {:modules #{:user}}))
  (System/exit 0)
  EOF
  dot -Tpng build/validation-user.dot -o docs/diagrams/validation-user.png
  ```

### Design System

#### Cyberpunk Professionalism
- **Primary color**: Indigo #4f46e5 (5.2:1 contrast on white ✅ WCAG AA)
- **Accent color**: Lime #65a30d (4.6:1 contrast ✅ WCAG AA)
- **Typography**: Geist font family (SIL Open Font License, loaded via jsDelivr CDN)
- **Dark mode**: Gray-12 #030712 base with neon glows
- **Design tokens**: Open Props CSS (`resources/public/css/tokens-openprops.css`)
- **Status colors**: All WCAG AA compliant

#### UI Technologies
- **Hiccup**: Server-side HTML generation (no build step)
- **HTMX**: Progressive enhancement for dynamic interactions
- **Pico CSS**: Base framework
- **Lucide Icons**: Icon system (50+ icons)

### Publishing Infrastructure

#### GitHub Actions Workflow
- **File**: `.github/workflows/publish.yml` (304 lines)
- **Triggers**: Manual dispatch + git tag `v*`
- **Libraries published**: 12 libraries in dependency order
- **Version strategy**: Lockstep versioning (all libraries at 1.0.0)
- **Status**: ✅ Ready (blocked on GitHub Secrets configuration)

#### Clojars Publishing
- **Organization**: `io.github.thijs-creemers`
- **Credentials**: Username `thijs-creemers` (password via GitHub Secrets)
- **Libraries**:
  - `boundary-core` → `io.github.thijs-creemers/boundary-core`
  - `boundary-observability` → `io.github.thijs-creemers/boundary-observability`
  - `boundary-platform` → `io.github.thijs-creemers/boundary-platform`
  - `boundary-user` → `io.github.thijs-creemers/boundary-user`
  - `boundary-admin` → `io.github.thijs-creemers/boundary-admin`
  - `boundary-storage` → `io.github.thijs-creemers/boundary-storage`
  - `boundary-scaffolder` → `io.github.thijs-creemers/boundary-scaffolder`
  - `boundary-cache` → `io.github.thijs-creemers/boundary-cache`
  - `boundary-jobs` → `io.github.thijs-creemers/boundary-jobs`
  - `boundary-tenant` → `io.github.thijs-creemers/boundary-tenant`
  - `boundary-email` → `io.github.thijs-creemers/boundary-email`
  - `boundary-external` → `io.github.thijs-creemers/boundary-external` (skeleton, not production-ready)

### Quick Start

#### Try Boundary (Recommended)
Use the [boundary-starter](https://github.com/thijs-creemers/boundary-starter) template:
```bash
git clone https://github.com/thijs-creemers/boundary-starter
cd boundary-starter
export JWT_SECRET="change-me-dev-secret-min-32-chars"
export BND_ENV="development"
clojure -M:repl-clj
```

In REPL:
```clojure
(require '[integrant.repl :as ig-repl])
(ig-repl/go)  ;; Visit http://localhost:3000
```

**What you get**:
- ✅ SQLite database (zero-config)
- ✅ HTTP server on port 3000
- ✅ Complete Integrant system
- ✅ REPL-driven development
- ✅ Production-ready Dockerfile

#### Using Individual Libraries
```clojure
;; deps.edn
{:deps {io.github.thijs-creemers/boundary-core {:mvn/version "1.0.0"}
        io.github.thijs-creemers/boundary-platform {:mvn/version "1.0.0"}
        io.github.thijs-creemers/boundary-user {:mvn/version "1.0.0"}
        io.github.thijs-creemers/boundary-admin {:mvn/version "1.0.0"}}}
```

### Deployment

#### Standalone JAR
```bash
clojure -T:build clean && clojure -T:build uber
java -jar target/boundary-*.jar server
```

#### Docker
Use provided `Dockerfile` in boundary-starter template.

#### Environment Variables
```bash
export JWT_SECRET="production-secret-min-32-chars"
export BND_ENV="production"
export DB_PASSWORD="secure_password"
export DATABASE_URL="jdbc:postgresql://localhost:5432/boundary"
```

### Known Issues and Limitations

#### Week 1 Limitations (To be addressed in Week 2+)
- **Admin permissions**: Entity-level and field-level permissions not yet implemented (admin-only)
- **Admin relationships**: Foreign key relationships not auto-detected
- **Composite primary keys**: Not fully supported in admin interface
- **Denylist mode**: Entity discovery only supports allowlist mode
- **Cursor-based pagination**: Not yet implemented (offset-based only)
- **Redis job queue**: In-memory only (Redis adapter planned)
- **External library**: Skeleton implementation, not production-ready

#### Pre-existing LSP Errors (Not Critical)
- **tenant/provisioning.clj**: Unresolved symbol `tx` (15 occurrences)
- **user/user_property_test.clj**: Unresolved test function symbols (17 occurrences)
- **platform/core_test.clj**: Unresolved symbol `tx-ctx` (5 occurrences)

These are false positives from clj-kondo's static analysis and do not affect runtime behavior.

#### Linting Warnings (Non-Critical)
- **Redundant `let` expressions**: 3 warnings in test files (cosmetic issue)

### Migration Guide

#### Not Applicable (First Release)
This is the initial 1.0.0 release. No migration from previous versions.

### Dependencies

#### Key Libraries
- **Clojure**: 1.12.0
- **Integrant**: 0.13.2 (lifecycle management)
- **Aero**: 1.1.6 (configuration)
- **Malli**: 0.16.4 (validation)
- **Reitit**: 0.7.2 (routing)
- **next.jdbc**: 1.3.955 (database)
- **HikariCP**: 6.2.1 (connection pooling)
- **Flyway**: 11.1.0 (migrations)
- **buddy**: 2.0.0 (authentication, JWT)
- **bcrypt**: 0.4.1 (password hashing)

#### Database Drivers
- **H2**: 2.3.232 (testing)
- **PostgreSQL**: 42.7.4 (production)
- **SQLite**: 3.47.2.0 (development)

### Contributors

- **Thijs Creemers** ([@thijs-creemers](https://github.com/thijs-creemers)) - Creator and maintainer

### License

Copyright 2024-2025 Thijs Creemers.

Distributed under the [Eclipse Public License 2.0](./LICENSE).

### Acknowledgments

#### Inspirations
- **Django** (Python): Admin interface, conventions over configuration
- **Ruby on Rails**: Rapid development, batteries-included philosophy
- **Spring Boot** (Java): Production-ready infrastructure
- **Luminus** (Clojure): Web development patterns (not compared, superseded by Boundary)
- **Kit** (Clojure): Module system (not compared, superseded by Boundary)

#### Design Patterns
- **Functional Core / Imperative Shell**: Gary Bernhardt's "Boundaries" talk
- **Ports and Adapters**: Alistair Cockburn's Hexagonal Architecture
- **Problem Details (RFC 7807)**: HTTP API error responses

### Roadmap

#### Week 2+ Features (Post-1.0.0)
- **Admin enhancements**:
  - Entity-level permissions (custom per-entity access rules)
  - Field-level permissions (hide/show fields based on user)
  - Record-level permissions (row-level security)
  - Permission groups (reusable permission sets)
  - Relationship detection (foreign keys, belongs-to, has-many)
  - Composite primary key support
  - Denylist entity discovery mode
- **Pagination**:
  - Cursor-based pagination (for large datasets)
- **Job processing**:
  - Redis queue adapter (distributed job processing)
- **External library**:
  - HTTP client adapter
  - API client framework
  - Webhook handling
- **Database support**:
  - MySQL adapter
  - SQLite adapter improvements
- **Validation**:
  - Validation graph visualization improvements
  - Cross-field validation
- **Testing**:
  - Property-based testing examples
  - Integration test helpers

---

## Version History

- **[1.0.1-alpha-23]** - 2026-05-18: Admin split-table fixes, embedded PostgreSQL tests, dependency upgrades, CI fix
- **[1.0.1-alpha-20]** - 2026-05-01: Fix `boundary new` bb.edn template — full boundary-tools task suite, version re-alignment
- **[1.0.1-alpha-14]** - 2026-04-25: Bug fixes — scaffolder in generated projects, AI CLI env fallback, OpenAI double /v1 path, smoke-check / linting in non-monorepo projects
- **[1.0.1-alpha-13]** - 2026-04-20: DX Vision (devtools, dev dashboard, REPL power, error experience, AI integration), LRU cache fix, CSP hardening
- **[1.0.1-alpha-12]** - 2026-04-06: E2E testing, admin UI improvements, auth bug fixes, quality gates, version bump
- **[1.0.0-alpha]** - 2026-02-14: Initial production release

[1.0.1-alpha-23]: https://github.com/thijs-creemers/boundary/releases/tag/1.0.1-alpha-23
[1.0.1-alpha-20]: https://github.com/thijs-creemers/boundary/releases/tag/1.0.1-alpha-20
[1.0.1-alpha-14]: https://github.com/thijs-creemers/boundary/releases/tag/v1.0.1-alpha-14
[1.0.1-alpha-13]: https://github.com/thijs-creemers/boundary/releases/tag/v1.0.1-alpha-13
[1.0.1-alpha-12]: https://github.com/thijs-creemers/boundary/releases/tag/v1.0.1-alpha-12
[1.0.0-alpha]: https://github.com/thijs-creemers/boundary/releases/tag/v1.0.0-alpha
