# Local development — v-note

**Spec:** [`PLAN.md`](PLAN.md) · **Agent rules:** [`AGENTS.md`](../AGENTS.md)

---

## Prerequisites

| Tool | Purpose |
| --- | --- |
| **Rust** | Server, `crates/protocol`, Leptos frontend — version pinned by [`rust-toolchain.toml`](../rust-toolchain.toml); rustup honours it automatically |
| **Docker** + Compose | Local stack, e2e reproduction |
| **Trunk** | `cargo install trunk --version 0.21.14 --locked` — Leptos SPA. `--locked` is required: an unlocked resolution of 0.21.14 no longer compiles |
| **Node.js** 18+ | Playwright (`e2e/`) |
| **just** | Convenience targets (`justfile`) |
| **Android Studio** (Windows) | Emulator, USB device, SDK, `adb` — **recommended on WSL** |
| **NetBird / LAN** | Reach deployed dev env (optional) |

No dev container — Android local run needs Studio/emulator or a USB device; Docker is for **build-only** (`just build-android-docker`). All Android Docker paths pin **`scripts/android-build-box-image.ref`** (CI, `Dockerfile.android*`, `just`). App Links fingerprint: **`scripts/android-dev-debug-fingerprint.sh`** uses local `keytool` by default (`--docker` is the slow CI-parity path).

---

## Just targets

```bash
just run-server          # cargo run -p server  → http://localhost:8080
just run-spa             # trunk serve (frontend/)
just run-compose         # deploy/docker-compose.yml → https://localhost:8443
just build-android       # host Gradle → devDebug APK
just build-android-docker # Docker build (no local SDK)
just android-run         # reverse + install + launch (server must be up)
just contract-validation # cargo test -p protocol (fixture round-trip + schemas/ gate) + the OpenAPI gate
just openapi-update      # regenerate contracts/openapi/ after an intended contract change
just e2e                 # Playwright via e2e/docker-compose.test.yml
```

---

## Server

```bash
cargo run -p server
curl http://localhost:8080/health
curl http://localhost:8080/api/v9/meta
```

### OpenAPI contract

The server publishes its HTTP contract as OpenAPI 3.1, with no credentials
needed (#165). There is **one document per protocol version it serves**, and one
for the routes outside every version:

```bash
curl http://localhost:8080/api/openapi.json       # handshake, /health, /auth/*, asset links
curl -X POST http://localhost:8080/api/versions   # which versions are served
curl http://localhost:8080/api/openapi/v9.json    # v9's operations, under /api/v9/
```

(`curl -k https://localhost:8443/…` against `just run-compose`.) A version this
server does not serve answers `426` `version_not_served`, as its routes do.

The same documents are checked in under [`contracts/openapi/`](../contracts/openapi/),
so they can be read, diffed and fed to a generator without a running server.
They are **generated, never edited**: each handler carries a `#[utoipa::path]`
annotation and is registered once with `routes!`, which both routes it and
documents it. `just contract-validation` (CI: `checks` → `rust-test`) fails when
a checked-in document is not what the code generates, when a document is not
well-formed, or when it disagrees with the router or the golden fixtures.

After an **intended** change, run `just openapi-update` and commit the diff. A
diff in a served version's document (`v9.json`) means that version's contract
changed: check it against [PLAN.md](PLAN.md) → *Client–server version alignment*
→ *Lifecycle of a version* before accepting it. Doc comments on the
`crates/protocol` types are the schemas' descriptions, so editing one changes
the document too.

The JSON Schemas in `schemas/` and the fixtures in `contracts/fixtures/` remain
the source of truth for message JSON, including every WebSocket frame, which
OpenAPI does not model.

Environment:

Only three env vars are read directly; everything else goes through the config
system below.

| Variable | Default | Notes |
| --- | --- | --- |
| `SOVEREIGN_CONFIG_ACCESS_URL_FILE` / `SOVEREIGN_CONFIG_ACCESS_URL` | unset | **bootstrap** — path to (or inline) the sovereign-config access-URL secret; when set, runtime config is read from sovereign-config |
| `RUST_LOG` | `server=info,tower_http=info,axum=info` | standard tracing `EnvFilter` level |
| `V_NOTE_RELEASE` | crate version | **compile-time** — release tag baked into the binary (and the SPA) at build; shown in `/api/v9/meta` and OTEL `service.version` |

### Runtime configuration (`VNOTE__*`)

Since iteration 19 the server's runtime config lives in **sovereign-config**
(`/v-note/<env>/server`), loaded as six independent groups —
`database`, `oidc`, `observability`, `android`, `realtime`, `server`. **The server
refuses to start (non-zero exit, redacted error) if any value is missing or
invalid.**

Config is layered: in-memory defaults → sovereign-config (only when an access URL
is set) → `VNOTE__*` environment overrides. Local dev and e2e have no
sovereign-config server, so they supply every group through the env layer.

The `server` group is image-internal (identical across deployments), so it comes
from defaults or `VNOTE__SERVER__*` overrides set by the image. **Do not add a
`server/*` leaf to sovereign-config** — that is a convention, not an enforced
boundary: the sovereign layer is merged wholesale, so such a leaf would be picked
up (the image's env overrides out-rank it for `tls-cert`/`tls-key`/`static-dir`,
but `http-port` has no override).

`VNOTE__<GROUP>__<LEAF>` maps to `<group>.<leaf>`; `__` separates path segments.
Canonical leaf names are **kebab-case**, matching sovereign-config path segments
(which forbid `_`), so one key addresses the same value in every layer.

**Both spellings work.** `-` is not legal in a shell variable name — a plain
`VNOTE__OBSERVABILITY__METRICS-ADDR=… cargo run` is parsed as a *command*, not an
assignment — so the snake_case form is accepted too and folded onto the same key:

```bash
VNOTE__OBSERVABILITY__METRICS_ADDR=127.0.0.1:9090 cargo run -p server   # shell-friendly
VNOTE__OBSERVABILITY__METRICS-ADDR: "127.0.0.1:9090"                    # compose / sovereign-config
```

Use snake_case in a shell, kebab-case in compose and sovereign-config. Errors always
name the canonical kebab path. Blank optional values mean "absent".

| Variable | Default | Notes |
| --- | --- | --- |
| `VNOTE__DATABASE__HOST` | **required** | Postgres host |
| `VNOTE__DATABASE__PORT` | `5432` | coerced to `u16` |
| `VNOTE__DATABASE__NAME` / `__USER` | **required** | database + role |
| `VNOTE__DATABASE__PASSWORD` | **required** | secret leaf in sovereign-config |
| `VNOTE__OIDC__ISSUER-URL` | **required** | OIDC issuer (mock-oidc locally — `deploy/compose.env`) |
| `VNOTE__OIDC__AUTHORIZE-URL` | optional | browser-facing `/authorize` when it differs from discovery |
| `VNOTE__OIDC__CLIENT-ID` | **required** | the single public client shared by the SPA and Android (#274) |
| `VNOTE__OIDC__REDIRECT-URI` | **required** | e.g. `https://v-notes-dev.desync.link/auth/callback` |
| `VNOTE__OIDC__REQUIRED-SCOPE` | **required** | the deployed environment's scope, e.g. `v-note:dev:access` |
| `VNOTE__OIDC__END-SESSION-URL` | optional | RP-initiated logout redirect |
| `VNOTE__OBSERVABILITY__ENVIRONMENT` | **required** | OTEL `deployment.environment` (`dev` \| `production`) |
| `VNOTE__OBSERVABILITY__OTLP-ENDPOINT` | unset | when set, exports OTLP traces **and logs** (#417) to Alloy, e.g. `http://monitor-alloy:4317`; unset turns both off and leaves stdout logging as it was |
| `VNOTE__OBSERVABILITY__OTLP-PROTOCOL` | `grpc` | only gRPC is supported; anything else fails startup |
| `VNOTE__OBSERVABILITY__OTLP-TIMEOUT-MS` | `2000` | coerced to `u64` |
| `VNOTE__OBSERVABILITY__SERVICE-NAME` | `v-note` | trace service name |
| `VNOTE__OBSERVABILITY__METRICS-ADDR` | `0.0.0.0:9090` | internal Prometheus listener; `disabled`/blank turns it off |
| `VNOTE__OBSERVABILITY__OTLP-LOG-FILTER` | unset (= the stdout filter) | `EnvFilter` directive for the **OTLP log layer only** (#417), e.g. `server=warn` to keep Loki quiet while `RUST_LOG=server=debug` stays on stdout. An invalid directive **fails startup** |
| `VNOTE__ANDROID__ASSETLINKS-JSON` | optional | Android App Links JSON at `/.well-known/assetlinks.json`; must parse as JSON |
| `VNOTE__REALTIME__COALESCE-REPLAY` | `true` | **Feature flag (#323).** Answer a `subscribe` with one coalesced `page-replay` frame. Set `false` to restore the pre-#323 shape (a `stroke-batch` per stored batch, then `synced`) without rebuilding — see below. A non-boolean value **fails startup** rather than reading as `false` |
| `VNOTE__REALTIME__COMPRESSION` | `false` code default, but **`true` in every deployed environment** | **Feature flag (#342).** Offer RFC 7692 `permessage-deflate` on both realtime channels. The code default is off; the sovereign leaves are **on** — see below. A non-boolean value **fails startup** rather than reading as `false` |
| `VNOTE__CLIENT-TELEMETRY__ENDPOINT` | unset | **Client telemetry (#439).** The public origin of this environment's `otlp-collector-oidc` ingest, handed to signed-in clients by `GET /api/v9/telemetry/config`. Unset is **off**: the route answers `204` and clients never initialise OTLP. Must be an `https` bare origin — a path, query or credentials fail startup |
| `VNOTE__SERVER__HTTP-PORT` | `8080` | plain-HTTP listen port, used only when TLS is unset |
| `VNOTE__SERVER__TLS-CERT` / `__TLS-KEY` | unset | PEM paths; when both set, binds TLS on `:443` (both-or-neither). The image sets these |
| `VNOTE__SERVER__STATIC-DIR` | unset | when set, serves the SPA + `index.html` fallback. The image sets `/app/dist` |

#### Server telemetry against a local collector (#417)

`cargo run -p server` exports nothing unless `VNOTE__OBSERVABILITY__OTLP-ENDPOINT`
is set, and logs to stdout either way. To see the OTLP side — spans in Tempo,
log records in Loki as `{service_name="v-note", log_source="otlp"}` — point it
at the e2e stack's shared-Alloy stand-in, which mirrors dev's `monitor-alloy`
(its OTLP `apps` pipeline since mini-config #47, and its Docker scrape):

```bash
TEST_IMAGE=unused docker compose -f e2e/docker-compose.test.yml up -d --build monitor-alloy tempo loki
# publish them first (e.g. a `ports:` override), then:
VNOTE__OBSERVABILITY__OTLP-ENDPOINT=http://localhost:4317 \
VNOTE__OBSERVABILITY__OTLP-LOG-FILTER=server=debug \
cargo run -p server
```

`RUST_LOG` still governs stdout (and which spans are recorded); the log filter
governs only what is exported. A collector that is down costs nothing but the
telemetry: the exporter drops batches and the SDK says so once per interval on
stdout under the `opentelemetry` target.

#### `realtime.coalesce-replay` — runtime rollback for #323

Both replay shapes are valid **protocol 6**, and every shipped client still
understands the per-message form, so this flag can be flipped on a running
deployment without a client update. Turning it **off** is also what lets the
server serve a **protocol 5** client again.

The leaf exists in sovereign-config for every deployed environment, so flipping
it needs no deploy and no code change:

```
/v-note/dev/server/realtime/coalesce-replay = "true"
```

```bash
VNOTE__REALTIME__COALESCE_REPLAY=false cargo run -p server   # shell-friendly
VNOTE__REALTIME__COALESCE-REPLAY: "false"                    # compose
```

Env out-ranks sovereign-config, so the env form forces one container onto the
rollback shape without touching the shared subtree; edit the sovereign leaf to
change the whole environment. Either way the server must restart to pick it up —
config is read once at startup.

Which shape is in force is visible without shell access: the `replay_page` span
carries `coalesced`, and `v_note_realtime_replay_frames` reads **1** per replay
when on versus one-per-stored-batch when off (the **Replay frames** panel on the
`v-note — overview` dashboard).

#### `realtime.compression` — runtime rollback for #342

Landing `permessage-deflate` meant **replacing the WebSocket implementation**
under `crates/server/src/realtime/`: `axum`'s `ws` feature is `tokio-tungstenite`,
and tungstenite has never implemented RFC 7692 ([snapview/tungstenite-rs#2](https://github.com/snapview/tungstenite-rs/issues/2),
open since 2017). The server now upgrades through [`yawc`](https://crates.io/crates/yawc)
instead, and `axum` no longer pulls tungstenite in at all. This flag is the way
back from that swap **without a rollback build**.

Unlike `coalesce-replay`, this does **not** change the wire shape. Compression
is negotiated per connection, so a client that does not offer the extension is
served exactly the pre-#342 bytes either way, and no client change was needed:
browsers offer `permessage-deflate` automatically on `new WebSocket()`, and
OkHttp negotiates it and compresses outbound messages ≥ 1 KiB.

The code default is `false`, but **both sovereign leaves are set `"true"`**, so a
deployed server has compression **on** unless something overrides it:

```
/v-note/dev/server/realtime/compression = "true"
```

That is worth reading twice when reasoning about an environment: the `false` in
`apply_defaults` is only what applies when the leaf is absent — a bare
`cargo run` or a test. It is not what a deployed server does.

One consequence for #342's own A/B: the sovereign layer no longer gives an
**uncompressed** dev baseline. Take the "before" half from the `master` image or
from `VNOTE__REALTIME__COMPRESSION=false` on the container, not by assuming the
default.

```bash
VNOTE__REALTIME__COMPRESSION=true cargo run -p server   # shell-friendly
VNOTE__REALTIME__COMPRESSION: "true"                    # compose
```

As with `coalesce-replay`, env out-ranks sovereign-config and the server reads
config once at startup. One extra wrinkle: the extension is agreed **at upgrade
time**, so a restart only changes connections opened afterwards — sockets that
were already open keep whatever they negotiated until they reconnect.

Whether it is actually live is visible without shell access, and the distinction
matters because agreement needs *both* sides: `v_note_realtime_events_total`
carries `result="compressed"` / `result="uncompressed"` per upgrade, plotted as
**permessage-deflate negotiation rate by channel (#342)** on the `v-note — overview`
dashboard, and the upgrade span carries `permessage_deflate`. A flat **0** with
the flag on means clients are not offering the extension, or something in front
of the server is stripping `Sec-WebSocket-Extensions` — not that the flag failed
to apply.

Settings that are deliberate rather than defaults, all in `realtime/socket.rs`:

| Setting | Value | Why |
| --- | --- | --- |
| Compression level | **6** (balanced) | #323 bought a 13% replay-latency win that compression trades CPU against; level 9 on a multi-megabyte replay frame is where that gets given back |
| Context takeover | **on** | The continuous win is live `stroke-batch` fan-out, where consecutive frames are near-identical JSON and a carried-over dictionary is most of the benefit. Costs a per-connection zlib window |
| Max inbound message | **1 MiB** | Stated explicitly because `yawc` defaults to 1 MiB where `axum`/`tungstenite` defaulted to 64 MiB. Largest real client message is a `commit-batch` (p95 ~8 KB), and it caps what a peer can force the server to inflate. Reads only — the server's own replay frames are megabytes and unaffected |

**OIDC is mandatory:** the server refuses to start without `VNOTE__OIDC__ISSUER-URL` and related leaves. Local dev and CI use **mock OIDC** (`deploy/docker-compose.local.yml`, `e2e/docker-compose.test.yml`) — not auth-disabled anonymous mode.

**E2e auth:** `e2e/docker-compose.test.yml` runs mock OIDC; Playwright `global-setup.ts` seeds the `auth` cookie. See `e2e/tests/auth.spec.ts`.

### Observability

Server logs are JSON on stdout/stderr. REST responses echo `X-Request-Id` and `X-Correlation-Id`; the SPA sends `X-Request-Id` on HTTP calls, and Android sends it on HTTP plus WSS handshakes.

Metrics are served as Prometheus text on the internal metrics listener
(`VNOTE__OBSERVABILITY__METRICS-ADDR`, default `0.0.0.0:9090`). The main app router
does not expose `/metrics` through Traefik. Local checks:

```bash
VNOTE__OBSERVABILITY__METRICS_ADDR=127.0.0.1:9090 cargo run -p server
curl http://127.0.0.1:9090/metrics
```

#### Client telemetry (#354, #439)

The SPA exports its own spans and logs (see `frontend/src/telemetry.rs`) to the
`otlp-collector-oidc` ingest (#439); the browser console still shows every log
line, so nothing changes for a developer with the page open. Nothing is sent
until `GET /api/v9/telemetry/config` names an endpoint, and `just run-compose`
leaves it unset. To turn it on locally (the ingest runs in the local stack on
`:4318`, cross-origin to the app since there is no Traefik here):

```bash
CLIENT_TELEMETRY_ENDPOINT=https://localhost:4318 just run-compose
```

Open `https://localhost:4318/v1/traces` once to accept its self-signed
certificate. With no monitoring stack locally its upstream export fails and is
dropped, which is what a dead backend looks like in a deployed environment; set
`OTEL_EXPORTER_OTLP_ENDPOINT` on the `otlp-collector-oidc` service to see the
output. The e2e stack runs the pinned image against a real Tempo and Loki:
reading `e2e/tests/client-telemetry.spec.ts` is the quickest way to see what
arrives, and what the ingest refuses.

**How a client behaves** (both clients, per the estate's client contract):

- **No configuration, no telemetry.** Items recorded before the config arrives
  wait in a small buffer (128) and are discarded if none arrives within a minute
  (SPA) or two (Android); `204`, `404` or a failed fetch turns telemetry off for
  the page load / process and says so once on the console / Logcat.
- **Credentials:** a bearer, read per request. The SPA gets it from the config
  route (the session cookie's token; the cookie itself is never sent to the
  ingest, `credentials: omit`) and refetches it before expiry; Android uses its
  own token from `TokenStore`.
- **Retries:** only `429`, `502`, `503`, `504` and transport errors, with
  jittered exponential backoff that honours `Retry-After`; a batch is sent at
  most 3 times; 6 consecutive failures stop telemetry for the session. Every
  other status drops the batch. **`401`** refreshes the token once (SPA: a new
  config fetch; Android: waits for the app's OIDC stack to refresh) and a second
  `401` stops telemetry for the session.
- **Local reporting on transitions only**: the first failure, the recovery and
  the decision to stop — status or error kind, endpoint and dropped count, never
  the token. Nothing is pushed into the telemetry queue about the queue.
- **Page hide:** a `fetch(…, { keepalive: true })` with the bearer, within
  keepalive's 64 KiB budget (a beacon cannot carry an `Authorization` header).

#### Android client telemetry (#406, #439)

The app exports spans and logs the same way, to `{endpoint}/v1/…` with its
bearer token (`android/app/src/main/java/link/desync/vnote/telemetry/`), as
`service.name = v-note-android` with its own `service.version`. There is no
per-flavor switch: `devLocal`'s laptop server configures no ingest, so it answers
"off". Logcat still shows every line, because all app logging goes through
`AppLog`, which writes both; the exporter's own state changes go to Logcat under
the `VNoteTelemetry` tag.

- **Traces:** one per screen (`app.launch`, `screen.library`, `screen.page`).
  Every REST call and both WebSocket upgrades get an `http.client` span and a
  `traceparent` (`TracingInterceptor`); `X-Request-Id` is unchanged. A stroke is
  `ink.stroke` (pen down → server echo) over `ink.capture` and `ink.commit`.
- **Logs:** `AppLog.d/i/w/e`, trace-correlated. An uncaught exception is an
  `error` log with its stack trace, flushed before the process dies (only once
  telemetry is configured).
- **Batching:** exports every **30 s** (not the SPA's 5 s — a cellular radio
  stays in high power for seconds after each transfer), and on leaving the
  foreground; gzipped. No sampling.

Nothing here can be seen end to end from the Android CI lanes (the emulators
have no ingest): `TelemetryInstrumentedTest` covers the header, the config fetch,
the export request and its token, and the e2e suite drives the ingest as a
simulated Android client. To see real output, run the `dev` flavor against dev and query Tempo for
`service.name = v-note-android`.

---

## SPA

```bash
trunk serve --config frontend/Trunk.toml frontend/index.html
```

Production build (also runs in Docker):

```bash
cd frontend && trunk build --release
```

**Content-Security-Policy (#444).** The server, not Trunk, sends the SPA's CSP,
so `trunk serve` runs without one — check anything that loads script, fetches a
new origin or sets inline handlers through `just run-compose` or the e2e suite,
which fails any spec whose page trips the policy (`e2e/csp-guard.ts`; import
`test`/`expect` from there, never from `@playwright/test`). The policy and why
each directive is there: [`DEPLOY.md`](DEPLOY.md) → SPA Content-Security-Policy.

---

## Android (chosen local workflow)

**One-time setup:** install [Android Studio](https://developer.android.com/studio) on **Windows**. In SDK Manager, install **API 35** + platform-tools. Enable USB debugging on Tab/Note 9, or create an emulator (e.g. Pixel Tablet).

Repo stays in **WSL**; `scripts/android-env.sh` finds Studio’s JDK/SDK under `/mnt/c/...` and writes `android/local.properties` if needed. Override with [`android/local.properties.example`](../android/local.properties.example).

### Flavors

| Flavor | `BASE_URL` | Use case |
| --- | --- | --- |
| **`dev`** | `https://v-notes-dev.desync.link` | Phone/tablet on LAN/mesh — no local server needed |
| **`devLocal`** | `http://127.0.0.1:8080` | Laptop emulator/USB with `adb reverse` |

Dev is the only deployed environment (**#392**); **#388** adds a release flavor
alongside the release keystore from **#178**.

`dev` and `devLocal` share the same package ID (`link.desync.vnote.dev`) and Authentik OIDC config — installing one replaces the other.

### Daily loop (laptop, local server)

```bash
# Terminal 1
just run-server

# Terminal 2 — build devLocal, reverse, install, launch
just android-run
```

Manual steps:

```bash
just build-android          # builds devLocal APK (loopback)
just android-reverse
adb install -r android/app/build/outputs/apk/devLocal/debug/app-devLocal-debug.apk
```

### Phone/tablet on LAN/mesh (no local server)

Download the `dev` APK from the deployed dev stack after a CI push (the SPA links to it):

```
https://v-notes-dev.desync.link/dl/apk
```

The canonical URL stays stable. SPA links append the current release as a query value so Android
Chrome does not reuse an earlier release's download entry. The response header supplies the CI
release filename, for example `v-note-0.13.1-dev-debug.apk`; use
`curl -LOJ https://v-notes-dev.desync.link/dl/apk` to retain it.

Or build locally and sideload:

```bash
just build-android-docker   # CI-parity: builds dev APK (remote stack)
adb install -r android/app/build/outputs/apk/dev/debug/app-dev-debug.apk
```

Unit tests (host or Docker):

```bash
source scripts/android-env.sh && cd android && ./gradlew :app:testDevDebugUnitTest
```

Static gates (ktlint, detekt, Android Lint) — CI runs all three in the `build-android`
step, so a push with a new finding is red:

```bash
just android-lint-docker    # CI-parity (no local JDK/SDK needed)
source scripts/android-env.sh && cd android && ./gradlew :app:ktlintCheck :app:detekt :app:lintDevDebug
```

`android/detekt.yml` holds the detekt config (complexity rules on top of the defaults);
`android/app/detekt-baseline.xml` and `android/app/lint-baseline.xml` freeze the findings
that existed when the gate was introduced (#337). Only new findings fail. Shrink the
baselines as code is split; regenerate detekt's with `:app:detektBaseline` only when
that is the deliberate intent.

Instrumented tests: `./gradlew :app:connectedDevDebugAndroidTest` with an emulator running. CI gates both supported device generations: Android 10/API 29 (Galaxy Note9) and Android 16/API 36 (Galaxy Tab S8 Ultra). Reproduce either lane with `just android-instrumented-docker 29` or `just android-instrumented-docker 36`; API 36 is the recipe default.

Compose instrumented tests use the **v2** rule (`androidx.compose.ui.test.junit4.v2.createAndroidComposeRule`), whose `StandardTestDispatcher` runs composition coroutines on the main thread; the deprecated v1 rule's `UnconfinedTestDispatcher` resumed them on whatever thread woke them, which is how an IO hop in a composition-scoped coroutine wrote Compose state off the main thread and flaked the suite with *"Detected multithreaded access to SnapshotStateObserver"* (#465). Under v2 a coroutine that needs a frame or a dispatch only runs when the test syncs, so wait with `waitUntil`/`waitForIdle` (or an assertion, which syncs), and wait for a latch or a message queue with `awaitLatch`/`awaitQueued` (`ComposeWaits.kt`) rather than a bare `await`/`poll` — never `Thread.sleep`. Every Compose test class puts `SnapshotThreadGuard` outermost in its rule chain: it fails the test if any snapshot apply notification is sent off the main thread (the test thread, where the rule's teardown drains its coroutines, is exempt), whether or not it happened to collide, so put it in any new Compose test too. App code that hops to IO from a composition scope pins its state writes to `Dispatchers.Main.immediate` (`ServerHealthMonitor`, the page tile thumbnail).

Canvas input tests (`PageCanvasInputInstrumentedTest`) send `MotionEvent`s straight into the activity's decor view, which is enough for stylus and finger routing but **skips window routing**: an open popup (the pen palette) or a system window (the status bar) never sees them. A test about which window a touch lands in — a popup swallowing it, or the edge-to-edge status bar covering the top bar (#395: edge to edge on every API level) — must inject through the window manager (`Instrumentation.sendPointerSync`), as the #390 palette and back-arrow tests do. That call refuses a touch aimed at a window the app does not own, which is how the status-bar overlap showed up.

**Instrumented tests never leave the device (#464).** They run under `link.desync.vnote.VNoteTestRunner` (the stock `AndroidJUnitRunner` plus `TestNetwork`, both in `androidTest`), which acts before `Application.onCreate`:

- **The app's own defaults point at loopback.** `net.Endpoints.serverBaseUrl` (the flavor's `BASE_URL` in the app) becomes `http://127.0.0.1:9`, so the telemetry exporter `VNoteApplication` installs, and an activity launched without `MainActivity.apiClientFactory`, fail on the device instead of polling `v-notes-dev.desync.link` with a test's fake token.
- **Every other non-loopback request fails the run.** All HTTP clients are built by `net.HttpClients` (REST, both WebSockets, `/health`, thumbnails, telemetry, the token endpoint, AppAuth discovery). Under the runner they carry a guard that refuses any host other than `localhost`/127.0.0.0/8/`::1` before DNS or connect, logs it under `VNoteTestNetwork`, and crashes the test process so the running test is reported failed with the refused URL. The guard checks the request a call starts with, not redirect or auth follow-up hops (OkHttp follows those inside the application chain), so a fake server must not redirect off loopback. Point the code under test at a `MockWebServer` on `127.0.0.1` instead. In the app there is no guard, so each client is exactly what its call site configures. Under the runner the guard is the last application interceptor, so it never shows up as the caller in a `TracingInterceptor` span's `code.*` attributes.
- **The one exemption is explicit:** the `DensePageSeeder` measurement fixture calls `TestNetwork.allowRealNetworkForMeasurement()` because it seeds a real environment on purpose. CI never runs it (`@MeasurementFixture`).
- **A test that swaps telemetry** (`Telemetry.install(recording)`) no longer leaves the replaced runtime's export loop running: `install` stops the runtime it replaces, and swapping back restarts it.
- There is no test-only network security config: changing the build type would ripple through the CI lanes and lane keys, and the guard already covers AppAuth's `HttpURLConnection` through its `ConnectionBuilder`.

**A sign-in is only what the app itself started (#678).** `MainActivity` is exported, so the completed and cancelled intents AppAuth delivers to it can be sent by any app on the device. `AuthRepository` remembers the authorization request it sends to the browser (`auth.PendingAuthorization`, encrypted preferences, so it survives the process dying while the browser is up) and acts on an intent only when it carries that request's `state`. Nothing else in the intent is believed: the code is exchanged with the remembered request's PKCE verifier at the remembered request's token endpoint, which came from the app's own discovery. A request is answered once, so the same intent delivered again is refused, as is anything that arrives with no sign-in out. A test that delivers a sign-in (`signInRedirect`, `completeSignIn` in `SignInRedirect.kt`) therefore starts one first, by storing a request whose provider is its mock server; `forgedSignInRedirect` is the same intent without that (`AuthRedirectInstrumentedTest`, `ForgedSignInRedirectInstrumentedTest`).

### Offline, captive portal and session expiry (#159, #651)

The app is local-first: the library, every page's ink and an outbox of unsynced edits live in
`vnote-local.db` (plain SQLite, `android/app/.../store/`). To exercise the cases that matter
locally — with `devLocal` against a laptop server (`just android-install`), or the `dev` APK
against the dev stack:

- **Offline.** Turn on airplane mode (`adb shell cmd connectivity airplane-mode enable`, API 30+),
  or stop the laptop server. The app stays in the library; pages open and take ink; new pages can
  be made; the top bar's status icon shows offline with the pending count, and tapping it names
  the host, the error class, the last successful sync and the correlation id. Turn the network
  back on (`… airplane-mode disable`): the outbox replays on its own and the icon goes. Kill the
  process while offline (`adb shell am force-stop link.desync.vnote.dev`) to check nothing
  accepted is lost.
- **Tiles offline (#659).** The server is the only thumbnail renderer; the app keeps what it
  fetched as files in `no_backup/thumbnails/` (`store/ThumbnailCache.kt`: one image per page, the
  newest `source_seq` seen, 32 MB overall with the least recently shown evicted first; emptied
  with the install when a different identity signs in). Open the library online, go offline and
  force-stop: the tiles are drawn again from the device. Draw on a page offline and go back: its
  tile keeps the old image and wears an *Edited · pending* marker, for as long as the outbox holds
  an unacknowledged edit for that page. Back online the marker goes with the acknowledgement and
  the server's new render replaces the image. The SPA has no counterpart: it has no outbox, so no
  edit can be pending, and the browser's HTTP cache holds its images.
- **Every failure is the same failure (#651).** Whatever stands between the app and the server,
  the app must do exactly what it does offline: no banner on the page, drawing and creating pages
  work, the top bar shows the cloud-with-a-line icon, its details name the host and the failure,
  and everything syncs by itself within one backoff step (≤ 30 s) of the server answering again —
  at once when the network itself returned. Nothing but a refused refresh may show *Sign in*, and
  there is no Discard anywhere. The cases, against the dev stack with the `dev` APK:
  - **Server down behind the proxy (Traefik 404).** On the dev host, `docker stop` the v-note
    container. Traefik has no router for the host and answers every request with its own plain-text
    404; the details show `HTTP 404`. `docker start` it and watch the pending count drain. This is
    the case the bug was reported from — the app used to read that 404 as the page being refused.
  - **Outside the LAN/VPN (Traefik 403).** Put the device on mobile data with Tailscale off: the
    `lan-vpn-only` `ipAllowList` answers 403 (`HTTP 403`). Turn Tailscale back on.
  - **Captive portal (3xx, or a 200 with its own page).** Join a Wi-Fi network whose portal you
    have not accepted. The API client follows no redirect, so a redirecting portal shows as
    `HTTP 302`/`307`; one that serves its page with 200 shows as `HTTP 200` or `JSONException`.
    Accept the portal: the network turns validated and the app retries at once.
  - **Server-side failure.** Make the server itself fail — for example by stopping its database
    container — and start it again; the details show the status it answers with (a 5xx) or the
    page channel's own error code (`commit_failed`, `replay_failed`).
  - **Restart in the middle** of any of them (`adb shell am force-stop link.desync.vnote.dev`,
    then launch): every edit is still pending, and sync resumes by itself.
  - **A page permanently deleted elsewhere (410).** Draw on a page offline, delete it permanently
    from another device's bin, come back online: the edits stay pending and retried (`HTTP 410`),
    and the details offer *Keep as a new page* for them — optional, and the only way they can land.
  - **An install stuck by the old bug** (outbox rows in state `rejected`, from 0.85) is unstuck by
    the store's upgrade on first launch of 0.86: the rows are `pending` again and replay.
  All of these are automated on loopback in `OfflineReplayInstrumentedTest` (one case per kind),
  `SyncEngineInstrumentedTest` and `PageInkInstrumentedTest`.
- **Only one host reachable.** The backend and Authentik (`auth.desync.link`) are separate hosts.
  With `devLocal`, `adb reverse` reaches the laptop server while Authentik may be out of reach:
  sync keeps working while the access token is valid, and an expired token waits (offline icon,
  sign-in host named) rather than signing out.
- **Captive portal.** Point the device at a Wi-Fi network whose portal you have not accepted, or
  answer the token endpoint with HTML from a proxy. A refresh that gets HTML — with any status —
  keeps the session; only an OAuth `invalid_grant` ends it
  (`AuthRepositoryInstrumentedTest.noAnswerButInvalidGrantEndsTheSession` covers 502/503/HTML).
- **Session expiry.** Revoke the refresh token in Authentik (the user's *Tokens* tab), then make
  the access token expire (wait an hour, or clear it: `adb shell run-as link.desync.vnote.dev rm
  -r shared_prefs/vnote_auth_tokens.xml` clears both). With no token left, sync waits for a sign-in —
  the same offline icon, whose details now offer *Sign in* — while editing carries on; signing in
  as the same user resumes replay. Signing in as a different
  user warns first when unsynced changes exist (*N unsynced changes from another account will be
  deleted*).
- **Inspect the store.** `adb shell run-as link.desync.vnote.dev sqlite3 databases/vnote-local.db
  "select position, page_id, kind, state from outbox"` lists what is owed (`sqlite3` is on
  emulator images; on a device, `adb exec-out run-as … cat databases/vnote-local.db > local.db`).

### Ink latency on a dense page (#312, #318)

Drawing cost is measured on the real tablet, by hand: `adb shell input` cannot inject a stylus
tool type on these API levels, so a person draws with the S Pen.

1. **Seed the page** with the `DensePageSeeder` measurement fixture (its KDoc has the command;
   `strokes=1200` is the page the #312/#318 numbers use). It reads the real signed-in session,
   so sign in first. The library is ordered recent-first: find the page by its title, not by
   tile position, since drawing on it moves it to the front.
2. **Frame times.** Open the page, then `adb shell dumpsys gfxinfo link.desync.vnote.dev reset`,
   draw continuously for about 20 s, and read `adb shell dumpsys gfxinfo link.desync.vnote.dev`:
   the 50th/95th percentiles, *Janky frames*, *Number High input latency* and the GPU percentiles.
   Take before and after in the same device session, the same way for panning (finger) and
   drawing (pen). The bar is drawing p95 ≤ 16.6 ms on the Tab S8 Ultra.
3. **Slices.** The draw layers emit `v-note:ink-committed` and `v-note:ink-live` sections
   (`androidx.tracing`, i.e. `android.os.Trace` under the app tag), so a Perfetto capture shows
   which layer a frame was spent in. Record with a config file rather than `-a` flags:

   ```bash
   cat > ink.pbtx <<'EOF'
   buffers { size_kb: 131072 fill_policy: RING_BUFFER }
   data_sources {
     config {
       name: "linux.ftrace"
       ftrace_config {
         atrace_apps: "link.desync.vnote.dev"
         atrace_categories: "gfx"
         atrace_categories: "view"
         atrace_categories: "input"
         ftrace_events: "sched/sched_switch"
         # The default per-CPU kernel buffer overruns at 120 Hz on an 8-core
         # tablet and silently drops most userspace slices.
         buffer_size_kb: 16384
         drain_period_ms: 250
       }
     }
   }
   data_sources { config { name: "android.surfaceflinger.frametimeline" } }
   duration_ms: 15000
   EOF
   adb push ink.pbtx /data/misc/perfetto-configs/ink.pbtx
   adb shell perfetto --txt -c /data/misc/perfetto-configs/ink.pbtx -o /data/misc/perfetto-traces/ink.pftrace
   adb pull /data/misc/perfetto-traces/ink.pftrace
   ```

   Check the capture before reading it: in `trace_processor`,
   `select name, idx, value from stats where value > 0 and (name like 'ftrace_cpu_overrun%' or name like 'traced_buf_%discarded%')`
   must be empty, and `select count(*) from slice where name like 'v-note:%'` should be about
   two per frame drawn. A capture with overruns is not evidence.

   On API 29 (Note9) the plain `atrace_apps` config captured both sections (279 slices in 8 s).
   On the Tab S8 Ultra (API 36) the same config captured almost nothing — 71 `Choreographer`
   slices across 491 frames — which looks like the per-CPU ftrace buffer overrunning rather than
   app sections being filtered, since the framework's own slices were lost too. The
   `buffer_size_kb`/`drain_period_ms` lines above are the fix for that; **#318 could not verify
   it on the tablet** (no device in that run). Whoever next measures on API 36: confirm the
   stats query is clean and the slice count is right, then delete this paragraph's caveat. If
   slices are still missing with no overruns, try `atrace_apps: "*"` and check the app is
   debuggable (`dev` debug builds are) — profiling a release build needs
   `<profileable android:shell="true"/>`.

### Emulator (WSL2 / Hyper-V)

On **Windows + WSL2**, do **not** install the **Android Emulator hypervisor driver (AEHD)**. It conflicts with Hyper-V/WSL2 and often fails with:

```text
[SC] StartService FAILED with error 4294967201
```

**Chosen path (keep WSL2 enabled):**

1. SDK Manager → skip or uninstall **Android Emulator hypervisor driver**.
2. Windows **Turn Windows features on or off** → enable **Windows Hypervisor Platform**, **Virtual Machine Platform**, and **Windows Subsystem for Linux** → reboot.
3. Create an AVD in Android Studio (e.g. Pixel Tablet, **x86_64** Google APIs system image).
4. Run the emulator from **Android Studio on Windows** (not from WSL).
5. Verify acceleration (PowerShell or cmd):

   ```text
   %LOCALAPPDATA%\Android\Sdk\emulator\emulator-check.exe accel
   ```

   Expect **WHPX** (or WHPX(10.0.22000.0)), not AEHD.

**Do not** run `bcdedit /set hypervisorlaunchtype off` — that disables Hyper-V and breaks WSL2.

WSL builds/install via `adb` (USB or emulator started on Windows); `just android-reverse` forwards port 8080 to the dev server in WSL.

---

## Compose (local)

```bash
export GITHUB_TOKEN=<token with read on vcheesbrough/sovereign-config>  # for the image build
just run-compose   # writes deploy/.env via scripts/local-compose-env.sh, builds, brings the stack up
```

`just run-compose` builds `registry.desync.link/v-note:local` from `Dockerfile.web`
and then brings the stack up on it — one command, but two steps, because
`deploy/docker-compose.yml` defines production and deliberately has no `build:`
block (see [`DEPLOY.md`](DEPLOY.md) → OCI image metadata). The cargo layers fetch
the **private** `sovereign-config` git dep, so `GITHUB_TOKEN` must be set; it is
passed as a BuildKit secret (`--secret id=github_token,env=GITHUB_TOKEN`), the same
credential path CI uses, and is never mounted into the running container.

The build also stamps `OCI_IMAGE_VERSION` / `OCI_IMAGE_REVISION` /
`OCI_IMAGE_CREATED` and `V_NOTE_RELEASE` from git, so a local image's version
label, `/api/v9/meta` and `v_note_build_info{version=…}` all agree.

Non-secret compose defaults are in **`deploy/compose.env`** (committed). The only secret, **`POSTGRES_PASSWORD`**, is **generated on your machine and kept in no store** (**#400**): `scripts/local-compose-env.sh` creates it the first time, writes it into the gitignored **`deploy/.env`**, and keeps it on every later run, because Postgres fixes the password when it initialises the `DB_VOLUME` volume. No credential is needed to run the local stack. An existing `deploy/.env` keeps its password, so nothing needs regenerating after the switch. To start the database over, remove both `deploy/.env` and the volume (`docker volume rm v-note-local-db`). Removing only one of them leaves a password that does not match the volume. The volume name is machine-wide, so a second clone or `git worktree` shares it. Copy `deploy/.env` from the checkout that created the volume; if you don't, the script refuses to generate a password for an existing volume and says so. There is no OIDC client secret: since **#274** the SPA and Android share one **public** Authentik client using Authorization Code + **PKCE**.

The local overlay maps those into the `VNOTE__*` layer and blanks
`SOVEREIGN_CONFIG_ACCESS_URL_FILE`, so local dev never talks to sovereign-config.

Or run the two steps by hand: the `docker build` from `just run-compose`, then
`docker compose --env-file deploy/.env -f deploy/docker-compose.yml -f deploy/docker-compose.local.yml up`

- **API + SPA:** `https://localhost:8443` (self-signed — use `curl -k`)
- **Metrics:** `http://localhost:9090/metrics`
- **Postgres:** internal only (`postgres:5432`)
- **Health:** the container probes `/health` itself — `docker ps` shows
  `(healthy)`, and when it is not,
  `docker inspect -f '{{json .State.Health}}' v-note-local` shows the last five
  probe attempts with curl's own error text

Mini deploy uses `deploy/docker-compose.yml` only (Traefik `proxy-backend`, `lan-vpn-only@docker`). Local dev adds `deploy/docker-compose.local.yml` (mock OIDC on `:18080`, published `:8443`, Traefik off). The server talks to **`mock-oidc:8080`** on the compose network; the browser sign-in redirect uses **`http://localhost:18080`** via optional **`OIDC_AUTHORIZE_URL`**.

---

## CI reproduction

Building the web image needs a GitHub token: `sovereign-config-provider` is a git
dependency on a **private** repo, so the cargo layers fetch it with the same
BuildKit secret CI uses. A token with read access to `vcheesbrough/sovereign-config`
is enough. (`cargo run -p server` does not need this — it uses your host git
credentials directly.)

```bash
export GITHUB_TOKEN=<token with read on vcheesbrough/sovereign-config>

just rust-ci lint                                 # CI `lint`: clippy -D warnings, then fmt --check
just rust-ci test                                 # CI `rust-test`: every crate + `postgres-tests`, on a throwaway Postgres; ends with the coverage table
DATABASE_URL=postgres://v_note:<password>@127.0.0.1:5432/v_note \
  cargo test -p server --features postgres-tests  # host run of the database tests against your own Postgres
docker build -f Dockerfile.web -t v-note:local --secret id=github_token,env=GITHUB_TOKEN .  # add --build-arg OCI_IMAGE_* for a labelled image (see DEPLOY.md)
./scripts/test-container-health.sh v-note:local   # runs ./v-note-server + HEALTHCHECK config + a real unhealthy transition
./scripts/test-deploy-v-note.sh                   # deploy parameter guards + health gate (no docker socket needed)
./scripts/test-local-compose-env.sh               # CI `deploy-script-validation`: local deploy/.env generated once, then kept
./scripts/test-grafana-dashboard.sh               # CI `grafana-dashboard-validation`: dashboard JSON + publish payload (needs jq)
./scripts/test-authentik-blueprints.sh            # CI `authentik-blueprint-validation`: both blueprints, without an Authentik
./scripts/test-smoke-oidc-login.sh                # CI `oidc-login-smoke-validation`: the post-deploy login (and SPA CSP, #444) smoke check, against a stub IdP
V_NOTE_HOST=v-notes-dev.desync.link \
  ./scripts/smoke-oidc-login.sh                   # the smoke check itself, against a live environment (read-only, no credentials)
./scripts/test-smoke-web-live.sh                 # CI `oidc-login-smoke-validation`: the authenticated live smoke's driver (#179), with stub npm/npx
                                                  # the live spec itself (e2e/live/) runs post-deploy; see DEPLOY.md → Post-deploy smoke to run it by hand
./scripts/test-smoke-android-live.sh             # CI `oidc-login-smoke-validation`: the Android live smoke (#457), with stub adb/emulator and a stub host
                                                  # the smoke itself needs an emulator; `just android-live-smoke`, see DEPLOY.md → Post-deploy smoke
./scripts/check-android-build-box-image.sh        # CI `android-build-box-pin`
./scripts/test-coverage-wiring.sh                 # CI `coverage-wiring-validation`: both coverage tables printed, no threshold, APK not instrumented
TEST_IMAGE=v-note:local docker compose -f e2e/docker-compose.test.yml \
  -f e2e/docker-compose.android-apk.test.yml up \
  --build --force-recreate --abort-on-container-exit --exit-code-from playwright
```

**Rust CI runs inside BuildKit.** `lint` and `rust-test` are `docker build`s of
`Dockerfile.rust-ci` (`--output type=cacheonly`, so no image is left behind). They
share one crate cache with `Dockerfile.web` — the whole `CARGO_HOME`, cache id
`v-note-cargo-home` — and each keep a compiled target dir (`v-note-cargo-target-lint`,
`v-note-cargo-target-coverage`, next to the release `v-note-cargo-target`), so a warm run
recompiles only the workspace crates. The shared cache is the `CARGO_HOME` *root* on
purpose: cargo's download lock lives there, so the three concurrent builds take turns
on it instead of colliding on the same git checkout. They are BuildKit cache mounts,
not volumes:

```bash
docker buildx du --filter type=exec.cachemount     # size of every cache mount
docker buildx prune --filter type=exec.cachemount  # drop them; the next build is cold
```

Because they are cache, BuildKit's garbage collector may evict them. A run after an
eviction is slower, never wrong. The CI agent (mini, Docker 28) sets no `builder.gc`
in `daemon.json`, so it runs the disk-derived defaults (`docker buildx inspect
default`). Checked 2026-09-14:

- Cache mounts left unused for **48h** become evictable once all cache mounts on the
  host together exceed **~23.7 GiB**. They were ~15 GiB across v-note, bored and
  sovereign-config. v-note's are used on every push, so the practical effect is at
  most one cold pipeline after a couple of idle days.
- All build cache is capped at **~171 GiB**, and GC keeps at least **~85.7 GiB** of
  disk free, so the cache cannot fill the disk.

The `v-note-cargo-registry` / `v-note-cargo-git` ids that iteration 31 retired
(sharing only those subdirs raced — see `Dockerfile.rust-ci`) were pruned from mini
by id. If a cargo target cache ever grows large enough to crowd the host, prune that
one record: `docker buildx prune --filter id=<ID>`, with the ID from `docker buildx du
--verbose`.

**Coverage is a report in the step logs (#338).** Two tables, both printed by the
step that runs the tests, so they cost no second build and no second test run:

| Tests | Step | Tool | Table |
| --- | --- | --- | --- |
| Rust unit and integration tests (`protocol`, `frontend`, `server` incl. `postgres-tests`) | `rust-test` | [cargo-llvm-cov](https://github.com/taiki-e/cargo-llvm-cov), pinned by checksum in `Dockerfile.rust-ci` | per file, then `TOTAL`: regions, functions, lines |
| Android JVM unit tests (`devDebug`) | `build-android` | JaCoCo, through AGP's `enableUnitTestCoverage` | per package, then `TOTAL`: lines, branches |

Find either by searching the step's log for `coverage:`. Four things to know:

- **It is a measurement, never a gate.** There is no threshold, and
  `coverage-wiring-validation` fails if one is added. A failing test still fails
  the step.
- **The table is printed when the tests run.** Both steps are `docker build`s, so a
  push that changes nothing a step reads reuses the cached layer and prints neither
  the tests nor the table; look at the last pipeline that touched that code.
- **`rust-test` runs the tests instrumented.** `cargo llvm-cov` *is* the test run
  (one compile), so the Rust tests no longer run on an uninstrumented build. The
  release build is still what `e2e-web` exercises.
- **Doctests do not run.** `cargo llvm-cov` runs them only with `--doctests`, which
  needs a nightly toolchain. The workspace has no doc examples today; the first one
  needs `cargo test --doc -p protocol -p server` added to the `test` stage of
  `Dockerfile.rust-ci` (see the comment there).

For the line-by-line HTML reports, on the host:

```bash
cargo install cargo-llvm-cov --locked && rustup component add llvm-tools
DATABASE_URL=postgres://v_note:<password>@127.0.0.1:5432/v_note \
  cargo llvm-cov -p protocol -p frontend -p server --features server/postgres-tests \
  --ignore-filename-regex '(^|/)(tests|[a-z0-9_]+_tests)\.rs$' --html      # → target/llvm-cov/html/index.html
source scripts/android-env.sh && cd android && ./gradlew :app:devDebugUnitTestCoverageSummary
                                                        # → app/build/reports/coverage/test/dev/debug/index.html
```

**Not measured:** the e2e suite and the Android instrumented tests. Coverage needs an
instrumented build, and both suites deliberately test the artifact that ships (the
release server image, the `devDebug` APK); measuring them means either testing a
different build or running the two most expensive lanes twice. Also not measured:
the SPA's wasm build (the `frontend` crate's tests run natively), the tests in
`android/buildSrc`, and the shell scripts under `scripts/`.

**Push CI is four workflows** — `checks`, `web`, `android` (parallel) and `verify-tag-deploy`
(after all three). A commit is green only when every one of them is; the combined
GitHub status below reflects all of them. `checks` gates Rust with clippy (`-D warnings`,
plus the `[workspace.lints]` ratchet in `Cargo.toml` / `clippy.toml`) and rustfmt;
`android` gates Kotlin with ktlint, detekt and Android Lint inside `build-android`.

**Unchanged lanes skip their tests (#467, #476).** The [lane-skip plugin](https://github.com/vcheesbrough/woodpecker-plugin-lane-skip)
decides, from the lanes in [`lanes.yml`](../lanes.yml).
A lane's key is a sha256 over every file the lane reads at `HEAD`: the tracked
files its Dockerfile-specific `.dockerignore` admits, the lane's `inputs`
(`e2e/` and `deploy/grafana` for web, the build-box pin for android, each
workflow file, …), and implicitly `lanes.yml`, the Dockerfile and its ignore
file. Each workflow wires it in three parts:

1. `lane-check` (mode `check`) writes `.lane/<step>.key`, plus `.lane/<step>.skip`
   when `refs/ci/green/<step>/<key>` already exists on GitHub. Any error means
   run.
2. The gated step's first command is the guard
   `[ ! -e .lane/<step>.skip ] || { cat .lane/<step>.skip; exit 0; }`. On a
   skip it prints the commit, branch and pipeline that passed, then exits 0.
3. `lane-mark-<step>` (mode `mark`) depends on the gated step, so it runs only
   after a pass, and records the key `check` computed before the tests ran.

So a docs-only push skips both lanes, an Android-only change skips e2e, an
e2e/server change skips the emulators, and the master merge of a branch synced
with master skips both. `build-web` and `build-android` always run, so every
pipeline still publishes images under its own version. The tests here are
v-note's policy over its lanes; the key, the matcher and the markers are the
plugin's, tested in its own repo:

- `scripts/test-lane-inputs.sh` (checks step `lane-key-validation`, after
  `lane-files` lists each lane's covered files with the pinned plugin in
  `files` mode): every path a lane's workflow or e2e compose file names
  literally (a tracked file, or a tracked directory written with a `/`) is
  covered. Paths built from variables are not visible to it; declare them in
  `lanes.yml`.
- `scripts/test-lane-wiring.sh` (in `deploy-pipeline-validation`): the
  three-part wiring above, for exactly `e2e-web` and both instrumented lanes.

Force a full run with a manual pipeline and the variable `FULL_RUN=1`. List a
lane's covered files locally (the plugin reads the committed tree, not the
working tree):

```bash
docker run --rm -v "$PWD:/w" -w /w -e PLUGIN_MODE=files -e PLUGIN_CONFIG=lanes.yml -e PLUGIN_LANE=web \
  ghcr.io/vcheesbrough/woodpecker-plugin-lane-skip:0.2.0@sha256:ff87a9e78feb3099668e37710b7c63d91044f8da3dc96ec8bec1d7c7e5dea870
```

**Markers are pruned weekly (#469).** Each pipeline whose inputs changed adds up
to three refs under `refs/ci/green/`, and each keeps its tested commit reachable
on GitHub. The Woodpecker cron **`prune-lane-markers`** (weekly, on `master`)
runs [`.woodpecker/prune-lane-markers.yml`](../.woodpecker/prune-lane-markers.yml),
the plugin's `prune` mode with `days: 30`. It deletes markers older than 30 days
and logs the count (`N of M markers are older than 30 days`, `deleted N markers`).
30 days keeps an active branch's markers. Deleting a marker is always safe: it
only costs that step one re-run. `scripts/test-cron-pipeline.sh` (checks:
`deploy-pipeline-validation`) holds that the workflow runs on that cron only and
only prunes, and that no other workflow admits the `cron` event, so the schedule
never starts a build. `github_token` reaches the cron because the sovereign-config
Woodpecker broker, which serves every v-note secret, exposes each one to `cron`
(and `manual`) as well as push, tag, release and deployment. The cron is registered in Woodpecker (repo settings →
Crons, or `POST /api/repos/<id>/cron` with `{"name":"prune-lane-markers",
"branch":"master","schedule":"@weekly"}`); "Run now" there fires it by hand.

The manual fallback lists what would go, then deletes it:

```bash
docker run --rm -e PLUGIN_MODE=prune -e PLUGIN_DAYS=30 -e PLUGIN_DRY_RUN=true \
  -e CI_REPO=vcheesbrough/v-note -e PLUGIN_GITHUB_TOKEN="$(gh auth token)" \
  ghcr.io/vcheesbrough/woodpecker-plugin-lane-skip:0.2.0@sha256:ff87a9e78feb3099668e37710b7c63d91044f8da3dc96ec8bec1d7c7e5dea870
# then again without PLUGIN_DRY_RUN
```

The e2e stack waits on the app's healthcheck (`service_healthy`), so a container
that never becomes healthy fails the run with `dependency failed to start`
instead of surfacing as a confusing Playwright timeout.

Verify GitHub status after push:

```bash
SHA=$(git rev-parse HEAD)
gh api repos/vcheesbrough/v-note/commits/$SHA/status --jq '.state'
```

---

## Versioning

Two version numbers, deliberately:

- **Cargo `major.minor.patch`** in root `Cargo.toml` — source of `major.minor` only; the patch digit is a placeholder. The Android build reads it straight from `Cargo.toml` at Gradle configuration time (`android/buildSrc/src/main/kotlin/WorkspaceVersion.kt`). `./scripts/sync-version.sh` also copies it to `version.txt`; that file is gitignored, regenerated at build time, and not used for `versionName`, because Gradle only writes it after AGP has already read the version (#327).
- **CI version** (the release-versions plugin's `version` step → `.release-tag`, #476): `major.minor` from cargo + **the next number on that line**, starting at 0 (e.g. `0.72.0`, `0.72.1`, …). Each build claims its number by creating `refs/builds/<version>` on GitHub, which refuses a taken name, so parallel builds never share one (#462). Every workflow of one pipeline finds the same claimed number. A failed build uses its number up, so gaps mark failed builds. A branch builds its own `0.N.x` while master keeps its line. A deployment's `resolve` reuses this version and never builds; the git tag is written on the first deploy (agent-shared `release-flow`). This is the real deployed version (image tag, server `APP_VERSION`, `/api/meta`). `0.67.x`–`0.71.x` used the pipeline number as the patch instead.

CI injects the release tag into both clients via **`V_NOTE_RELEASE`** (`--build-arg` → Dockerfile `ENV`) so the version watermark matches the deployed release:

- **SPA:** `option_env!("V_NOTE_RELEASE")` (frontend), falls back to `CARGO_PKG_VERSION`.
- **Android:** `V_NOTE_RELEASE` (`build.gradle.kts` → `WorkspaceVersion`) if set, otherwise the root `Cargo.toml` version. If neither gives a version, the build fails instead of using a placeholder. The derivation is unit-tested with `:buildSrc:test`, which CI runs in the `Dockerfile.android` builder stage.

Local builds (`just build-android`, `cargo`/`trunk` directly) don't set `V_NOTE_RELEASE`, so the watermark shows the cargo version (e.g. `0.4.0`) — fine for dev. A CI build of the same commit shows the real version (e.g. `0.4.3`).

See [`PLAN.md`](PLAN.md) **Engineering workflows** → **Versioning** and **Client–server version alignment**.
