# Deploy — Sovereign Notes

**Status:** Authentik blueprint + OIDC env wiring land in **#146**; live deploy smoke in **#152**.

**Spec:** [`PLAN.md`](PLAN.md) · **Local dev:** [`DEV.md`](DEV.md) · **Reference:** [bored `.woodpecker/build.yml`](https://github.com/vcheesbrough/bored/blob/main/.woodpecker/build.yml)

---

## Environments

| Env | URL | Compose project (example) | DB volume (example) | OIDC scope |
| --- | --- | --- | --- | --- |
| **dev** | `https://sovereign-notes-dev.desync.link` | `sovereign-notes-dev` | `sovereign-notes-dev-db` | `sovereign-notes:dev:access` |

**Dev is the only environment.** A production environment is specified in [`PLAN.md`](PLAN.md) but not built; **#392** removed the unexercised prod configuration and **#388** creates it for the MVP release.

**Shared:** Traefik on **mini**, Authentik at **`https://auth.desync.link`**, registry **`registry.desync.link`**.

---

## Woodpecker deploy pipeline

Versioning follows the agent-shared **`release-flow`** contract, enforced by the [release-versions plugin](https://github.com/vcheesbrough/woodpecker-plugin-release-versions) (#476): one build per push, a gap-free patch counter, promote never rebuild, and **the first deploy writes the git tag**.

**A push never deploys (#462).** It builds, tests and publishes, and never tags; dev changes only when someone asks for it with a **manual deployment** to target **`dev`**, from **any branch**. Dev is still the pre-merge environment — deploy a branch there to test it before it merges — and still shared: the last deployment wins. Until #462 every push on every branch redeployed dev, so parallel iterations queued behind each other's deploys and overwrote each other's dev.

> **Merges don't deploy either — a deliberate trade-off.** The live smokes (`smoke-oidc-login`, #372; `smoke-sql-console`, #299; `smoke-web-live`, #179; `smoke-android-live`, #457) run only on a deployment, so a merge that breaks real-Authentik login or exposes `/dbconsole` is green and published until the next deployment finds it, and dev holds whatever was deployed last — possibly a branch — until someone redeploys. **Deploy master after merging anything that touches auth, the blueprint, the deploy or migrations**, and deploy such a branch before merging it. A master-only auto-deploy was rejected: it would bring the duplicated push path back and overwrite whichever branch is on dev at every merge.

### Deploying dev

Pick a commit whose **push pipeline is green** — any branch — and start a deployment of that pipeline with target `dev`: in the Woodpecker UI, open the pipeline and choose **Deploy** (target `dev`). Agents use the API instead, since the Woodpecker MCP has no deploy action: `POST /api/repos/<id>/pipelines/<n>?event=deployment&deploy_to=dev`. Woodpecker runs `verify-tag-deploy.yml` on the `deployment` event for that commit. `resolve` refuses a commit whose push pipeline failed or has not finished (`has no published build`). **Rollback** is the same action on an older green pipeline (see [Rollback](#rollback)).

### Push path

Every workflow (`web`, `android`, then `verify-tag-deploy`) starts with the plugin's **`version`** step. The first to run claims the next number on `Cargo.toml`'s `MAJOR.MINOR` line by creating `refs/builds/<version>` (plus `refs/build-pipelines/<pipeline>/<version>`) on GitHub. GitHub refuses an existing name, so racing pipelines never share a version, and the other workflows of the same pipeline find the number already claimed. Each writes it to `.release-tag`. `build-web` and `build-android` build and gate the images **locally**, with no push. Then, after the workflow-level `depends_on` has required `checks`, `web` and `android` to pass, **`publish`** checks that both local images carry this version and commit in their OCI labels and are not yet in the registry, and pushes them. The registry therefore only holds builds that passed every test, and a version is published once and never overwritten. A failed build uses its number up, so gaps in a line are failed builds.

**No git tag is written on push.** A tag means **"this build was deployed"** (see the deployment path). Which version is where: `git ls-remote --tags origin` (deployed) and `git ls-remote origin 'refs/builds/*'` (built; the `^{}` line is the commit).

`publish` pushes the images `build-web` and `build-android` left in the agent's docker daemon. That works while every workflow of a pipeline runs on one agent, as all of Sovereign Notes' do today. On a second agent it fails loudly (`is not in the local docker daemon`), never silently.

### Deployment path

Every step below runs only on `deployment` with `CI_PIPELINE_DEPLOY_TARGET=dev` (`scripts/test-deploy-pipeline.sh`, run as the `checks` step `deploy-pipeline-validation`, holds that shape):

1. **resolve**: chooses what ships, and is the only step that may. It ships the commit's release tag if it has one (that build was deployed before), else the commit's newest published build. It refuses a target not in `environments` (only `dev`, from any branch; **#388** adds prod), a commit with no published build, and images whose labels name another build. It writes `.release-tag`.
2. **apply-authentik-blueprint-dev** — after `resolve`, the target's own `authentik/blueprint-<env>.yaml` to **`auth.desync.link`** before roll-out (split per environment in #274 — one file, one `instance_name` — so no environment's deploy can reach another's provider)
3. **deploy** — `sovereign-config render /sovereign-notes/devops/dev/compose /sovereign-notes/devops/dev/otlp-collector-oidc -- ./scripts/deploy-sovereign-notes.sh` supplies the deploy's configuration from the store (see [Secrets](#secrets)). `deploy-sovereign-notes.sh` pulls the tested image tag and runs `docker compose` on mini (docker socket), then **gates on health**: it polls the container's own healthcheck status (`HEALTHCHECK` in [`Dockerfile.web`](../Dockerfile.web), which curls `https://127.0.0.1:443/health`) and fails the deploy if it never reports healthy. `docker compose up -d` alone only proves the container was *created* — a crash-looping container would otherwise report a green deploy. Gating on the container's own status rather than a separate probe means the deploy passes on exactly the condition `docker ps` reports, and both failure modes are *decided* rather than waited out: a process that dies on bad config is caught by its **run state** (`exited` / `restarting`) in seconds — it never reports unhealthy at all, which is precisely why the old probe burned the full timeout on every crash loop — and `unhealthy` is **terminal**, because docker has already applied the configured retries. The 120s deadline now only covers an app that stays up and never finishes starting. The failure dump includes `.State.Health.Log`, i.e. the last five probe attempts with curl's own error text. **Rolling back to an image built before iteration 23** has no healthcheck to gate on; the script says so explicitly rather than polling until the deadline.
4. **tag**: once `deploy-dev` succeeds, pushes the annotated git tag `<version>`, meaning "this build was deployed". It runs beside the smokes, not after them: a deploy whose smokes fail was still deployed, and the failing smoke fails the pipeline, never the tag. It is a no-op when the commit already has the tag, so every later deployment of the commit ships the same build. Tags written under the old pipeline-number rule (before #476) count as deployed builds.
5. **post-deploy smoke** — `smoke-oidc-login-dev`, `smoke-sql-console-dev`, the authenticated **`smoke-web-live-dev`** (#179) and **`smoke-android-live-dev`** (#457: the deployed APK on an emulator) against the host just deployed; see [Post-deploy smoke](#post-deploy-smoke). They fail the deployment
6. **publish-grafana-dashboard** — after `deploy-dev`, alongside the smokes (it does not wait for them): publishes `deploy/grafana/sovereign-notes-overview.json` to Grafana — see [Grafana dashboard](#grafana-dashboard)

The workflow-level `depends_on` of `verify-tag-deploy.yml` names the `checks` workflow (`lint`, `rust-test`, `deploy-script-validation`, `deploy-pipeline-validation`, `grafana-dashboard-validation`, `lane-files` → `lane-key-validation`, `android-build-box-pin`, …), the `web` workflow (`version`, `build-web`, `lane-check`, `e2e-web`, `lane-mark-e2e-web`) and the `android` workflow (`version`, `build-android`, `lane-check`, both instrumented lanes `android-instrumented-api-29` / `-36`, and their `lane-mark-android-api-29` / `-36`); on a push all three must succeed before `verify-tag-deploy.yml` starts at all. They are marked `optional` only so that a deployment, which runs none of those workflows, is not blocked. The deployment's equivalent gate is `resolve`: only a pipeline in which all three passed published anything for it to find.

### The deploy script takes no arguments

`scripts/deploy-sovereign-notes.sh` has **one entry point and no modes**. It does not know
which environments exist: every environment-specific value is a parameter set by
the calling step in [`.woodpecker/verify-tag-deploy.yml`](../.woodpecker/verify-tag-deploy.yml), where
the dev block is defined once, on `deploy-dev`.
Adding an environment means adding a step, not editing the script.

The parameters reach it from two places, and the script cannot tell them apart —
which is the point. **Step** values are written literally in `verify-tag-deploy.yml`;
**rendered** values come out of `/sovereign-notes/devops/<env>/compose` via
`sovereign-config render` (#391). A missing parameter fails the same way
whichever side it should have come from.

| Parameter | From | Purpose |
| --- | --- | --- |
| `REGISTRY_USER` / `REGISTRY_PASSWORD` | step | `registry.desync.link` credentials |
| `POSTGRES_PASSWORD` | rendered | consumed directly by the `postgres` service |
| `SOVEREIGN_CONFIG_ACCESS_URL_FILE` | rendered | unlocks the app's sovereign-config subtree; **which URL is injected selects the environment** |
| `SOVEREIGN_NOTES_METRICS_ADDR` | rendered | `host:port` or `disabled` — see [the alias note](#aliases-not-copies) |
| `APP_ENV` | rendered | the `observability.deployment.environment` discovery label; the canonical environment name, never the branch |
| `COMPOSE_PROJECT_NAME` | step | compose project; read by `docker compose` itself, so the script passes no `-p` |
| `COMPOSE_FILE` | step | `:`-separated compose files; likewise no `-f` |
| `SOVEREIGN_NOTES_IMAGE_REPOS` | step | space-separated repos to pull at the release tag (dev adds `sovereign-notes-android`) |
| `SOVEREIGN_NOTES_HOST`, `SOVEREIGN_NOTES_CONTAINER_NAME`, `DB_VOLUME` | step | passed straight through to compose |
| `OIDC_ISSUER_URL`, `OIDC_AUDIENCE`, `ALLOWED_SERVICE_NAMES` | rendered (`/sovereign-notes/devops/<env>/otlp-collector-oidc`) | the client telemetry ingest's provider and `service.name` bound (#439); the first two are **aliases** of `/sovereign-notes/<env>/server/oidc/{issuer-url,client-id}`, so the ingest and the app cannot disagree about the provider |

All of these are required. The script explicitly checks only the four whose
absence would otherwise be **silent** — `APP_ENV` (compose falls back to `dev`,
so any other environment would mislabel itself `env=dev`), `COMPOSE_PROJECT_NAME` (compose
falls back to the compose file's directory name, deploying into a parallel
project), `SOVEREIGN_CONFIG_ACCESS_URL_FILE` (compose accepts a blank secret and
the app starts with no runtime config), and `SOVEREIGN_NOTES_IMAGE_REPOS` (the pull loop
does nothing). The rest already fail loudly on their own: `set -u` catches any
unset variable the script dereferences, `POSTGRES_PASSWORD` / `SOVEREIGN_NOTES_HOST` /
`SOVEREIGN_NOTES_CONTAINER_NAME` / `DB_VOLUME` carry `:?` guards in
`deploy/docker-compose.yml`, empty registry credentials fail `docker login`, and
a malformed or empty `SOVEREIGN_NOTES_METRICS_ADDR` is rejected by the script's own
`case`. `SOVEREIGN_NOTES_IMAGE_TAG` (overrides `.release-tag`) and `DOCKER_NETWORK` are
optional.

**Nothing with a side effect runs until every parameter has been checked.** The
compose `:?` guards would otherwise not fire until `up` — after a registry login
and an image pull — so the script resolves the model first with `docker compose
config --quiet`. That is client-side only (no daemon, no network) and also
catches a missing or wrong `COMPOSE_FILE` and any schema error in the compose
files themselves.

What the script keeps is the shell that is awkward to inline into a Woodpecker
`commands:` block: the metrics-addr → scrape-label derivation (one value with two
consumers — passing it in pre-split would reintroduce the drift it exists to
prevent), the explicit recreate and its rationale, the health gate, and the
parameter checks — the four-name guard and the compose pre-flight. It is also the
only form of the deploy that can be run by hand or checked outside CI.

Those checks are exercised by
[`scripts/test-deploy-sovereign-notes.sh`](../scripts/test-deploy-sovereign-notes.sh), run in the
`deploy-script-validation` pipeline step. It puts a stub `docker` on `PATH` and
asserts each bad input fails *with no docker call at all*, plus that the scrape
labels track the listener port, that the recreate still happens, and that the
health gate behaves on each state the container can report (`starting` is waited
out; `unhealthy`, a crash loop, and an image with no healthcheck each fail the
deploy with the reason) — the deploy steps themselves only ever exercise the happy path. It runs on the docker CLI
image because the pre-flight cases need the real compose plugin to fire the `:?`
guards, but needs no docker socket: `compose config` resolves the model
client-side.

Operator reproduction from a Woodpecker-equivalent shell — export the parameters
for the environment you want, exactly as the pipeline step sets them, then:

```bash
export COMPOSE_PROJECT_NAME=sovereign-notes-dev
export COMPOSE_FILE=deploy/docker-compose.yml:deploy/docker-compose.android-apk.yml
export SOVEREIGN_NOTES_IMAGE_REPOS="registry.desync.link/sovereign-notes registry.desync.link/sovereign-notes-android"
export SOVEREIGN_NOTES_HOST=sovereign-notes-dev.desync.link SOVEREIGN_NOTES_CONTAINER_NAME=sovereign-notes-dev
export DB_VOLUME=sovereign-notes-dev-db APP_ENV=dev
export REGISTRY_USER=… REGISTRY_PASSWORD=… POSTGRES_PASSWORD=…
export SOVEREIGN_CONFIG_ACCESS_URL_FILE=… SOVEREIGN_NOTES_METRICS_ADDR=0.0.0.0:9090
./scripts/deploy-sovereign-notes.sh
```

> **Watch out on a developer box.** `COMPOSE_FILE=deploy/…` makes `deploy/` the
> compose *project directory*, and compose auto-loads `deploy/.env` from there.
> That file is gitignored and absent from CI's fresh clone, so the pipeline is
> unaffected — but locally `scripts/local-compose-env.sh` fills it with the
> **local** stack's values (`SOVEREIGN_NOTES_CONTAINER_NAME=sovereign-notes-local`,
> `SOVEREIGN_NOTES_HOST=localhost`, `DB_VOLUME=sovereign-notes-local-db`, `SOVEREIGN_NOTES_IMAGE_TAG=local`).
> A hand-run that forgets one of the exports above silently picks those up instead
> of failing. Run the deploy from a clean checkout, or pass
> `--env-file /dev/null`, if you need the guards to behave as they do in CI.

---

## Secrets

**Never commit values.** The deploy reads its configuration from sovereign-config
with the CLI; a small set of shared infrastructure credentials still arrives
through the Woodpecker broker; local compose generates its one secret on the
developer's machine and stores it nowhere else (#400).

### The deploy renders its configuration (#391)

The deploy step wraps the deploy script in the sovereign-config CLI:

```yaml
commands:
  - sovereign-config render /sovereign-notes/devops/dev/compose /sovereign-notes/devops/dev/otlp-collector-oidc -- ./scripts/deploy-sovereign-notes.sh
```

Two layers, read in order (#439): the environment's compose values, then the
client telemetry ingest's own. Its own layer so the ingest's configuration is
listed and reviewed apart from the database password. It is **required**: like
any rendered value, a deploy without it fails before it touches anything, rather
than starting an ingest that refuses every token. That coupling is deliberate —
it is a deploy-configuration fault, not telemetry failing at runtime. To switch
client telemetry off, unset `/sovereign-notes/<env>/server/client-telemetry/endpoint`
(clients are then told nothing); to stop ingest at once, stop the container.

`render` reads the layer's **direct children**, puts each one in the environment
under **its leaf name exactly as stored**, and `exec`s the command. That is why
these leaves are named `POSTGRES_PASSWORD` and not `postgres-password` — a leaf
with a `-` or a leading digit is refused. It **fails closed**: an unreadable
layer, or one that contributes no values at all, means the deploy script never
runs.

#### The CLI comes from the step image

The pipeline does **not** install the CLI. The deploy step (`deploy-dev`) runs in
`ghcr.io/vcheesbrough/sovereign-config-cli:3.1.1@sha256:a1e181a5…d99a`
(its `image` in `.woodpecker/verify-tag-deploy.yml`): the docker CLI image with the
sovereign-config CLI baked in, published by sovereign-config's release pipeline to
public GHCR, so the step pulls it with no registry credential. Until #543 it came
from `registry.desync.link`; the release was copied to GHCR by digest, so the pin
kept its digest and only the repository changed. It carries everything
the step uses — Docker with the compose plugin, `sh`, and the busybox tools
`deploy-sovereign-notes.sh` needs — so it is a drop-in for `docker:27-cli`. Every other
step keeps `docker:27-cli`.

Until PR #55 the step installed the CLI from the server's `/dist` with a pinned
version and digest (`scripts/install-sovereign-config-cli.sh`). That was removed
when the server retired the pinned 2.26.2 installer: the download 404'd and every
deploy failed, on every branch and on master. A host bind mount of an
operator-installed binary briefly replaced it and was then dropped for this
image, because a host file drifts from the server silently while a pin changes
only by commit.

**The CLI must match the running server**, so bump the image's tag and digest
together, as a commit, when the server is upgraded (verified at pin time: 3.1.1
against 3.1.1, protocol v6). The other client pinned to the
server is `sovereign-config-provider` in `crates/server/Cargo.toml` (see
[Runtime config](#runtime-config-sovereign-config)); check the live version
(sovereign-config MCP `status`) before relocking it.

| `/sovereign-notes/devops/dev/compose/…` | Kind | Notes |
| --- | --- | --- |
| `POSTGRES_PASSWORD` | secret | **alias** of `/sovereign-notes/dev/server/database/password` |
| `SOVEREIGN_NOTES_METRICS_ADDR` | plain | **alias** of `/sovereign-notes/dev/server/observability/metrics-addr` |
| `APP_ENV` | plain | **alias** of `/sovereign-notes/dev/server/observability/environment` |
| `SOVEREIGN_CONFIG_ACCESS_URL_FILE` | secret | the **app's** access URL for `/sovereign-notes/dev/server` |

Every one of the first three is an **alias**, not a copy — one stored value at
two canonical paths (see [the alias note](#aliases-not-copies) below), so the
deploy and the running server cannot disagree about the database password, the
metrics listener or the environment label.

One `/sovereign-notes/devops/<env>/compose` layer per deployed environment; dev is the
only one, and **#388** adds prod's.

> **Two URLs, near-identical names.** `SOVEREIGN_CONFIG_URL` is the **CLI's**
> credential — it unlocks `/sovereign-notes/devops`, and `render` strips it from the child
> process's environment. `SOVEREIGN_CONFIG_ACCESS_URL_FILE` is the **app's**
> credential — it unlocks `/sovereign-notes/dev/server`, and it is one of the rendered
> values, passed through to compose. They are rotated separately; see
> [Creating / rotating an access URL](#creating--rotating-an-access-url-operator).

### What is left on the Woodpecker broker

Mini points `WOODPECKER_SECRET_EXTENSION_ENDPOINT` at the
`sovereign-config-woodpecker-broker`, whose layers are
`/woodpecker/shared,/woodpecker/repos/{repo.owner}/{repo.name}` — so a
`from_secret: <name>` in any [`.woodpecker/`](../.woodpecker/) workflow resolves
at `/woodpecker/shared/<name>` or `/woodpecker/repos/vcheesbrough/sovereign-notes/<name>`.

Sovereign Notes' **own** layer holds two leaves:

| Repo secret key | Used for |
| --- | --- |
| `sovereign_notes_devops_sovereign_access_url` | `SOVEREIGN_CONFIG_URL` — read-only connection **`sovereign-notes-devops`** rooted at `/sovereign-notes/devops`, the credential `render` uses above |
| `sovereign_notes_dev_smoke_password` | The live smoke user's password (#179): the blueprint plugin's `vars` sets it on `sovereign-notes-smoke-dev` at every apply, and `smoke-web-live-*` signs in with it. 48 random alphanumerics; see [Post-deploy smoke](#post-deploy-smoke) for rotation |

The rest are **shared** infrastructure credentials on `/woodpecker/shared`, used
by bored and sovereign-config too, and **not Sovereign Notes' to move or remove**:
`zot_ci_user` / `zot_ci_password` (registry), `github_token` (version compute and
tag push), `authentik_api_token` (blueprint apply), `grafana_api_token` (dashboard
publish), and `code_vitals_prod_writer_password` (below). The build and verify
steps need all but the last through the broker regardless, so aliasing them into
`/sovereign-notes/devops` would buy nothing and widen what the devops URL can read.

`code_vitals_prod_writer_password` is an alias of code-vitals' prod writer
password, for the plugin step in
[`.woodpecker/code-vitals.yml`](../.woodpecker/code-vitals.yml). It is rotated in
code-vitals, never here. Until #569 Sovereign Notes' layer held its own alias of it; the
shared alias replaced that (code-vitals #564). Like every broker leaf, it reaches
*every* Sovereign Notes pipeline, on any branch or event. `branch: master` in the workflow
does not scope it, because a branch runs its own copy, so it is protected only by
who may push (code-vitals AGENTS.md § Deviations register, trust assumption).

Android signing (dev) needs no secret at all: the committed **non-secret** debug
keystore `android/app/debug.keystore` is shared by every build, which is what
makes the certificate and App Links fingerprint stable. Android **release**
signing needs a secret keystore held **outside the repo**; that is tracked in
**#178** and blocks #388.

Rotate a broker leaf by rewriting it in sovereign-config (`put_secret`, or
`sovereign-config set --secret <path>` with the value on stdin) at
`/woodpecker/repos/vcheesbrough/sovereign-notes/<name>`. CI injects it via Woodpecker —
**no `.env` on the host**.

> **Log masking changes with this move.** Woodpecker masks `from_secret` values in
> step logs. `POSTGRES_PASSWORD` and the app's access URL are no longer
> `from_secret`, so they are **not masked**: `docker compose config` must keep its
> `--quiet`, and `deploy-sovereign-notes.sh` must never gain `set -x`.

### The OIDC client secret is gone (#274, retired in #394)

The unified client is **public + PKCE**, so no client secret is used anywhere.
#274 removed the *references*; **#394 removed most of the *values***:

| Was | Where | Status |
| --- | --- | --- |
| The dev OIDC client-secret broker leaf | sovereign-config `/woodpecker/repos/vcheesbrough/sovereign-notes/` (the Woodpecker broker layer) | deleted |
| `oidc/client-secret` | sovereign-config `/sovereign-notes/dev/server/` | deleted |
| `oidc/android/client-id`, `oidc/android/issuer-url` | sovereign-config `/sovereign-notes/dev/server/` — named the `sovereign-notes-android-dev` client that #274 retired | deleted |
| `OIDC_CLIENT_SECRET` (with the now-unused local `POSTGRES_PASSWORD`) | the retired local-compose secret store's `sovereign-notes-stack/env` path (historical: Sovereign Notes no longer uses that store, #400) | **not deleted, by decision** (2026-09-21, #400) — left in the decommissioned store; inert, see below |

The retired store may still hold those two values. That was a deliberate call
when Sovereign Notes stopped using it: neither value grants anything. The Authentik
provider has been `client_type: public` with no secret since #274, so the client
secret authenticates nothing. The local password belonged to a disposable
per-machine database. Decommissioning the store itself belongs to `mini-config`.

`OidcConfig` has no `client_secret` or `android` field, and local compose
carries only `POSTGRES_PASSWORD`, so nothing reads any of them. `crates/server/src/config/tests.rs` keeps
`oidc_ignores_retired_android_subtree` and `oidc_ignores_retired_client_secret`
so that a stale leaf reappearing in a subtree still cannot fail a load.

> **Rollback depth is bounded by #274, not by these values.** A pre-#274 image
> refuses to start without a non-empty `oidc/client-secret` — but it also
> authenticates as a *confidential* client, and the live provider has been
> `client_type: public` with no secret since #274. Keeping the leaf would have
> let such an image boot without letting anyone log in, so it protected nothing:
> the rollback it appeared to guard had already been broken by the Authentik-side
> change. That is why #394 deleted the values rather than waiting for the
> registry to age out images that cannot work anyway.

### Grant types are not optional in a blueprint (#372)

A provider created by a blueprint gets **no grant types at all** unless the
blueprint names them. Authentik does not fall back to a sensible default and
does not report the omission: the provider applies cleanly, looks right in the
admin UI, and then rejects **every** authorize request with

```
error=invalid_request&error_description=The request is otherwise malformed
```

which the server renders as `authentication denied: invalid_request` — a blank
page with one line of text. #274 created the provider this way, and dev login was
down until #372. So the blueprint declares:

```yaml
grant_types:
  - authorization_code
  - refresh_token
```

`refresh_token` is required because the Android client requests `offline_access`
and refreshes. Nothing else belongs there: the provider is a **public** client
with no secret, so `password` and `client_credentials` must stay off, and
`implicit`/`hybrid` would hand out a token without the PKCE-bound code exchange.
`scripts/test-authentik-blueprints.sh` enforces exactly that list, and
`scripts/smoke-oidc-login.sh` re-checks it against the live IdP after each
deploy — see [DEV.md](DEV.md) for running both locally.

**This is a blueprint-authoring trap, not a one-off:** any new Authentik
provider added here needs its `grant_types` spelled out.

**Recovering an environment after the fix lands.** Correcting the blueprint does
not correct the live provider — the blueprint has to be *applied*:

| Environment | Applied by | When |
| --- | --- | --- |
| dev | `apply-authentik-blueprint-dev` | on a manual deployment to `dev`, from any branch (#462) |

So pushing the fix does **not** restore dev on its own: once its push pipeline is
green, deploy it, and `smoke-oidc-login-dev` verifies it in the same pipeline.
Until someone deploys, dev stays broken. Confirm an
environment by hand with:

```bash
SOVEREIGN_NOTES_HOST=sovereign-notes-dev.desync.link ./scripts/smoke-oidc-login.sh
```

### Migrating an environment to the unified client (#274)

The blueprint **renames** the provider (`sovereign-notes-browser-{env}` → `sovereign-notes-{env}`),
which changes the `client_id` the server must send **and** the `aud` on every
token. The server reads that from sovereign-config, so applying the blueprint
without updating the leaf breaks login in that environment:

```
/sovereign-notes/<env>/server/oidc/client-id   sovereign-notes-browser-<env>  →  sovereign-notes-<env>
```

`issuer-url` and `end-session-url` already point at the **application** slug
(`/application/o/sovereign-notes-<env>/`), which is unchanged, so they need no edit.

**Order matters:** update the leaf, then apply the blueprint, then recreate the
app container (config is read once at startup — `deploy-sovereign-notes.sh` force-recreates,
so a redeploy is sufficient). Applying the blueprint first leaves the environment
unable to authenticate until the leaf catches up.

> **Blast radius.** The blueprint is split per environment
> (`authentik/blueprint-<env>.yaml`, one `instance_name` per file) and each
> pipeline step applies only its own target's file, so no environment's deploy can
> reach another's provider. That split is the guard, and it exists because a single
> combined file, applied from a feature-branch push, deleted the live providers for
> **every** environment during #274.
>
> A dev deployment applies it from **any branch**, because dev is the pre-merge
> environment: a branch that changes the provider has to be able to apply it, or
> auth work cannot be tested before it merges. #274 additionally restricted the
> then-automatic push path to `master`, which removed branch deploys entirely;
> that restriction was lifted in iteration 47, and #462 made every deploy manual.
> A deployed branch can still break **dev** login for everyone until it is fixed,
> reverted, or `master` is redeployed — accepted deliberately, and
> `smoke-oidc-login-dev` fails the deployment that does it.
>
> **Operator step, once — tracked as [#367](https://bored.desync.link/boards/v-notes?card=367), sequenced after #274 deploys.**
> The pre-split blueprint instance is still registered in Authentik under
> `instance_name: sovereign-notes`, holding the *combined* pre-split content. Authentik
> re-applies registered instances on its own schedule, so **until it is deleted the
> split above is enforced in the pipeline but not in the live system** — the
> combined content keeps being reasserted. Delete it only after a deploy has
> created `sovereign-notes-dev`, then confirm the authorize endpoint still returns 302.
>
> **#392 leftover — live objects with no file describing them.** That combined
> content also declared the prod objects: the `sovereign-notes-prod` OAuth2 provider and
> `sovereign-notes (prod)` application, the `sovereign-notes-prod-users` group and its bindings,
> and the `sovereign-notes:prod:access` scope mapping. `authentik/blueprint-prod.yaml` is
> gone from the repo, so **nothing here describes them any more, but they are
> still live and still reasserted** until the `sovereign-notes` instance is deleted.
> Deleting that instance is what removes them, and it must be deleted *before*
> the objects themselves or a re-apply resurrects them. Tracked as Part B of
> [#392](https://bored.desync.link/boards/v-notes?card=392); #388 recreates them
> from a fresh `blueprint-prod.yaml`.

<a id="aliases-not-copies"></a>

**The `/sovereign-notes/devops/dev/compose` leaves are aliases, not copies.** `AddValuePath`
exposes one stored value at several canonical paths, so the deploy and the app
read the *same* leaf. The app resolves `database/password`,
`observability/metrics-addr` and `observability/environment` through its own
sovereign-config client; `render` hands the deploy step the same three values
under the names compose and `deploy-sovereign-notes.sh` expect. `deploy-sovereign-notes.sh` uses
`SOVEREIGN_NOTES_METRICS_ADDR` to derive the Alloy `observability.metrics.port` /
`.scrape` container labels, which docker writes at container-create time and
nothing inside the container can influence. Create them with:

```bash
sovereign-config alias add /sovereign-notes/dev/server/database/password \
  /sovereign-notes/devops/dev/compose/POSTGRES_PASSWORD
sovereign-config alias add /sovereign-notes/dev/server/observability/metrics-addr \
  /sovereign-notes/devops/dev/compose/SOVEREIGN_NOTES_METRICS_ADDR
sovereign-config alias add /sovereign-notes/dev/server/observability/environment \
  /sovereign-notes/devops/dev/compose/APP_ENV
```

One set per deployed environment; dev is the only one today.

The alias direction is deliberate: each value's canonical home is the **app**
subtree, and `/sovereign-notes/devops` is the view the deploy pipeline is allowed to read.
Aliasing widens read access — anything holding the devops URL can read these —
which is why only values the deploy genuinely needs are exposed there, and why
`APP_ENV` (a hand-kept copy until #391) was folded in rather than left to drift.

App Links JSON is **not** in this list: since iteration 19 it lives in sovereign-config
at `android/assetlinks-json`. The former `sovereign_notes_<env>_assetlinks_json` keys have
been deleted — rotating a signing certificate means rewriting that leaf (see
[Set App Links JSON](#set-app-links-json) below), not patching a CI secret.

### Local compose (WSL / laptop) — no secret store

Local compose has one secret, `POSTGRES_PASSWORD`, for the disposable local
Postgres. It is **generated on the developer's machine** by
**`./scripts/local-compose-env.sh`** (run by `just run-compose`), written into the
gitignored `deploy/.env` next to the committed **`deploy/compose.env`**, and kept
on every later run, because Postgres fixes it when it initialises the volume.
Nothing else has to know it, so no store holds it and no developer needs a
credential to run the stack (#400). See [`DEV.md`](DEV.md) → Compose (local).

There is no OIDC client secret: the SPA and Android share one **public** Authentik
client using Authorization Code + **PKCE** (**#274**).

---

## Runtime config (sovereign-config)

Since iteration 19 the app's runtime configuration lives in **sovereign-config**
under `/sovereign-notes/<env>/server` — today only `/sovereign-notes/dev/server` — not in compose
env vars. The server loads four independent groups — `database`, `oidc`,
`observability`, `android` — and **refuses to start (non-zero exit, redacted
error) if any value is missing or invalid**.

The deploy step gets the per-env access URL as the
`SOVEREIGN_CONFIG_ACCESS_URL_FILE` env var — rendered from
`/sovereign-notes/devops/<env>/compose/SOVEREIGN_CONFIG_ACCESS_URL_FILE`, not brokered in
(#391); compose sources a docker secret of the same name straight from it and
mounts it at `/run/secrets/SOVEREIGN_CONFIG_ACCESS_URL_FILE`, which the container's
`SOVEREIGN_CONFIG_ACCESS_URL_FILE` points at. **The URL is itself a secret and
selects the environment** — which environment's config the server reads is decided
by which URL is injected, not by a config flag.

### Creating / rotating an access URL (operator)

There are **two** URLs, and they are rotated independently. Both grant read
access to a whole subtree, secret leaves included — treat each like a password,
and never let one reach a command argument, a tool call or shell history.

**The app's URL** — connection `sovereign-notes-dev-server`, root `/sovereign-notes/dev/server`:

1. Create or rotate the managed connection (web UI, or `rotate_connection`). The
   URL is displayed **once**.
2. Store it in the deploy's own layer, with the URL on **stdin** so it never
   reaches argv or shell history:
   ```bash
   sovereign-config set --secret \
     /sovereign-notes/devops/dev/compose/SOVEREIGN_CONFIG_ACCESS_URL_FILE
   ```
3. Redeploy — the next `render` picks it up. No app change needed.

**The CLI's URL** — connection `sovereign-notes-devops`, root `/sovereign-notes/devops`, `read`
only. This is the one Woodpecker secret Sovereign Notes still owns:

1. Create or rotate the connection in the web UI.
2. Store it at `/woodpecker/repos/vcheesbrough/sovereign-notes/sovereign_notes_devops_sovereign_access_url`
   — paste into the UI, or `sovereign-config set --secret <that path>` with the
   URL on stdin.
3. Redeploy.

Note the ordering trap: the app's URL lives *inside* the subtree the devops URL
unlocks, so the devops URL must be valid before a deploy can read anything at
all. `render` fails closed, so a bad devops URL stops the deploy rather than
half-configuring it.

The secret leaf (`database/password`) is stored with `put_secret` and revealed to
the app at load. `POSTGRES_PASSWORD` is **the same stored value**, aliased into
the deploy's layer — not a second copy. Local compose generates its own
`POSTGRES_PASSWORD` on the developer's machine, because that is a different
database.

The provider is pinned to tag **3.1.1**, the deployed server's version (#608). It
speaks protocol `v6` over Connect; 3.0 deprecated `v3`–`v5` (from
2027-01-01) and sovereign-config #594 retires them, so the 2.x pin had to move.
It still reports the negotiated protocol version (#527), now `v6`. Unlike the
deploy CLI, the provider need not match the server. Since 2.25 the provider **negotiates** a protocol
version with the server on connect and fails closed only when they share none, so
a server upgrade no longer requires rebuilding sovereign-notes: a build keeps working until
the server *retires* every protocol version it speaks — an announced, observable
event. Bumping the pin is still worthwhile to pick up client fixes; when you do,
read the `## Upgrade` section of sovereign-config's `README.md` at the new tag for
source-breaking changes to the client crates, and compare against the live version
(sovereign-config MCP `status`, or the unauthenticated gRPC `System.GetVersion`).

**Which protocol version the server speaks** is logged once at startup, after
telemetry is up: `sovereign-config protocol negotiated` with field
`sovereign_config_protocol_version` (e.g. `v6`). It reaches Loki on both egresses.
Before a sovereign-config protocol retirement, check that every Sovereign Notes container
logs a version that is staying. There is no such line when the sovereign source is
disabled (local dev, e2e).

### Compose env vars that remain (per deployment)

| Variable (example) | Purpose |
| --- | --- |
| `SOVEREIGN_NOTES_HOST` | `sovereign-notes-dev.desync.link` — **compose-level only**, for the Traefik router rules; the container is not given it |
| `SOVEREIGN_NOTES_CONTAINER_NAME` | `sovereign-notes-dev` |
| `DB_VOLUME` | `sovereign-notes-dev-db` |
| `APP_ENV` | compose-level only — the `observability.deployment.environment` discovery label |
| `APP_VERSION` | compose-level only — the `observability.release` discovery label (the server's own `/api/meta` version is baked in at build via `SOVEREIGN_NOTES_RELEASE`, not read here) |
| `SOVEREIGN_CONFIG_ACCESS_URL_FILE` | in-container path to the access-URL secret; blank disables the sovereign layer |
| `SOVEREIGN_NOTES_METRICS_ADDR` | compose-level only — `host:port` or `disabled`, rendered from `/sovereign-notes/devops/<env>/compose/SOVEREIGN_NOTES_METRICS_ADDR`, an alias of `observability/metrics-addr`. `deploy-sovereign-notes.sh` derives `observability.metrics.port` and `observability.metrics.scrape` from it, so the listener and the thing scraping it read one value. **Required** — a missing value fails the deploy rather than defaulting |
| `COMPOSE_PROFILES` | `sqltool` enables the [SQL console](#sql-console-dbconsole); omit it and no console container is created. Read by `docker compose` itself |
| `PGWEB_DB_PASSWORD` | the `sovereign_notes_pgweb` role's password. **Required only when the `sqltool` profile is active**, and there is deliberately no fallback — see the console section |
| `PGWEB_AUTH_USER` / `PGWEB_AUTH_PASS` | the console's basic-auth backstop. `deploy-sovereign-notes.sh` derives `PGWEB_AUTH_B64` from them for the Traefik header that satisfies it, so the two cannot drift apart |

The **container's only environment variable is `SOVEREIGN_CONFIG_ACCESS_URL_FILE`.**
Everything else (database, OIDC, OTLP, metrics address, App Links JSON) comes
from sovereign-config, overridable per-deploy through the `SOVEREIGN_NOTES__*` env layer
documented in [`DEV.md`](DEV.md) — a layer the deploy path deliberately no longer
uses.

There is deliberately **no `observability.protocol` label**. The protocol version
is a compile-time constant, not configuration; the compose copy sat at `2` while
the constant moved to `5`, and Alloy's relabelling pushed that stale value onto
every Sovereign Notes series. `sovereign_notes_build_info{protocol=…}` now states it from the same
constant the binary uses. To filter other series by protocol, join:
`… * on(instance) group_left(protocol) sovereign_notes_build_info`.

**OIDC is mandatory** — the server exits non-zero at startup if `oidc/issuer-url` or
related leaves are missing; deploy reads them from sovereign-config, local compose
and e2e supply them via `SOVEREIGN_NOTES__*` (mock OIDC).

App Links JSON lives at the `android/assetlinks-json` leaf in sovereign-config and
is rendered from the signing certificate fingerprint — see [Set App Links JSON](#set-app-links-json)
above. Example shape: `deploy/assetlinks.dev.json` and
`deploy/assetlinks.example.json` (documentation only — do not commit real
fingerprints).

## Observability

Sovereign Notes integrates with the mini-config monitoring stack on `proxy-backend`:

- **Metrics:** the app serves Prometheus text on internal port `9090` at `/metrics`. Alloy discovers it through Docker labels on the `sovereign-notes` service: `observability.metrics.scrape=true`, `observability.metrics.port=9090`, `observability.metrics.path=/metrics`, `observability.metrics.scheme=http`, `observability.service.name=sovereign-notes`, `observability.deployment.environment`, `observability.release`, and `observability.protocol`.
- **Traces:** the `observability` config group sets `otlp-endpoint=http://monitor-alloy:4317`, `otlp-protocol=grpc`, and `service-name=sovereign-notes` in each deployed environment's subtree; `observability/environment` supplies the OTEL `deployment.environment` attribute (`dev` / `production`). Every request gets an `http.request` span, which adopts the W3C `traceparent` Traefik forwards, so a request's trace starts at Traefik's edge span and drills down into Sovereign Notes. The one exception is a `/health` probe that carries no valid `traceparent` (the container healthcheck): it is untraced since #693, and still counted in the HTTP metrics. WebSocket connection spans nest under their upgrade request; each inbound page message is its own trace, linked to its connection span. A broadcast carries its publisher's trace context, so each socket's send of a fanned-out message is a `realtime.fanout.deliver` span (`channel`, `message_type`, `bytes`, plus `session_id` on the page channel) inside the publisher's trace — a `commit-batch` trace shows the delivery to every sibling session — and linked to the receiving connection. Every Postgres round trip — each query, and each transaction's `BEGIN`/`COMMIT` — is a `db.query` span carrying `db.operation` and `db.query_name` (the call site, never SQL text or values), plus the size of the result: `db.response.returned_rows`, `db.response.bytes` and `db.response.max_row_bytes` (Postgres wire bytes of the returned column values, in total and for the widest row), and `db.response.affected_rows` for writes. Every span also carries the OpenTelemetry `code.file.path` / `code.module.name` / `code.line.number` the tracing layer derives from where the span was opened; `db_query_span!` is a macro so that those name the query's own call site rather than `observability.rs` (#343). Thumbnail jobs run detached, so each is its own `thumbnail.generate` trace (with `db.query` and `thumbnail.render` children) linked to the request that queued it.
- **Client telemetry (#439, replacing #354's proxy and sidecar):** the SPA's and the Android app's traces and logs go to **`otlp-collector-oidc`** — the estate's reference ingest image, pinned by tag and digest (`ghcr.io/vcheesbrough/otlp-collector-oidc:0.13.0`), one container per environment (`${SOVEREIGN_NOTES_CONTAINER_NAME}-otlp-collector-oidc`). Traefik routes OTLP's own paths on the app's host — `Host(sovereign-notes host) && (PathPrefix(/v1/) || PathPrefix(/opentelemetry.proto.collector))`, priority 100, `lan-vpn-only` plus a rate limit of its own (10/s, burst 40, by source IP; the image has none) — to its one TLS port, re-encrypted to its embedded self-signed certificate under Traefik's global `insecureSkipVerify`. So the SPA's export is **same-origin**. The ingest validates a **bearer access token** from this environment's provider (issuer, audience = the Sovereign Notes client id, `telemetry:write`, `sub` and `preferred_username` required): every refusal is `401` with the rule in the body, counted by reason. It stamps `user.id`/`user.name`/`user.email`/`user.full_name` from the token over whatever the client sent, and `deployment.environment.name=<env>` and **`telemetry_source=client`** over the resource; keeps the client's own `service.name` (bounded by `ALLOWED_SERVICE_NAMES=^sovereign-notes-(spa|android)$`) and **`service.version`** (the old sidecar stamped the server's here); drops spans older than `MAX_PAST_AGE` (48h — Tempo and Loki keep 7 days) and every client metric; caps the decompressed body (4 MiB → 413). It forwards every signal to **`monitor-alloy:4317`**, which sends traces to Tempo and logs to Loki (mini-config #47) and translates the ingest's `telemetry_source=client` / `deployment.environment.name` into the platform's indexed `log_source="client"` / `deployment_environment`. **Clients learn where to send** from `GET /api/v10/telemetry/config` (authenticated): `{endpoint, access_token, expires_at}` when `/sovereign-notes/<env>/server/client-telemetry/endpoint` is set (an https bare origin — the app's own), `204` when it is not; a client with no configuration never initialises OTLP. **The SPA therefore holds an access token in JavaScript** — the route returns the session cookie's token, `Cache-Control: no-store` — which is the deliberate cost of an ingest that takes only a bearer: script injection could read it. **What bounds it is the SPA's Content-Security-Policy (#444)** — see [SPA Content-Security-Policy](#spa-content-security-policy-444): only the app's own script runs, and the page may only connect to the app and this ingest. Login asks for `telemetry:write` (SPA and Android); the blueprint attaches the estate's one `telemetry:write` scope mapping to the provider. A token issued before the mapping was attached lacks the scope, so a client still holding one is refused (`401 missing scope`), refreshes once and stops telemetry until the user next signs in (a refresh keeps the scopes the session was granted). Authentik cannot withhold a scope per user or group (a scope mapping's expression adds claims, it cannot drop the scope), so there is **no per-user telemetry opt-out** from the provider — group membership gates sign-in as a whole. Its own metrics on `:8888` are scraped as `service_name="sovereign-notes-otlp-collector-oidc"`; charted on the dashboard's **Client telemetry** row (accepted, refused by reason, dropped), and the **ingest-volume alert** (`deploy/grafana/sovereign-notes-alerts.json`, > 50 items/s for 15 min) links to the image's runbook; it is published by an operator with `GRAFANA_FOLDER_UID=sovereign-notes scripts/publish-grafana-alerts.sh deploy/grafana/sovereign-notes-alerts.json` (admin token), because the CI service account may not write alerting — mini-config #445 decides whether it should, and the pipeline step comes back if so. It is **not** in the deploy health gate, and nothing `depends_on` it: telemetry must never fail a product deploy. **Emergency stop:** `docker stop sovereign-notes-<env>-otlp-collector-oidc` — clients drop their events and carry on. Loki: `{service_name=~"sovereign-notes-(spa|android)", deployment_environment="dev", log_source="client"}`. **Every client span and log record names its source (#453)**, as the server's do: the SPA sends `code.file.path` / `code.line.number` of the call site (`#[track_caller]`, so a helper that opens a span must be `#[track_caller]` too, as `api::start` is); the Android app sends `code.function.name` / `code.file.path` (package path + file) / `code.line.number` of the first app frame outside the telemetry package and the shared request helpers listed in `telemetry/CallSite.kt` (so a request and its failure log name the API method that made it), plus `thread.name` / `thread.id` — read off a stack trace, so it depends on R8 minification staying off (`android/app/build.gradle.kts`). A panic inside a dependency is reported from the crate directory (`leptos-0.8.20/src/…`), without the build host's cargo home. Span and log attributes only: no metric label, and nothing but code locations. In Loki they are the structured metadata `code_file_path`, `code_line_number`, `code_function_name`, `thread_name`, `thread_id`.
- **Logs (#417):** every server log line leaves by **two paths**, deliberately.
  - **OTLP** — the server exports log records over the same `otlp-endpoint` / `otlp-protocol` / `otlp-timeout-ms` as its spans (an unset endpoint turns both off), with the **same resource** (`service.name`, `service.version`, `deployment.environment`, `sovereign_notes.protocol`, one `Resource` shared by both providers). The server marks its own push with the contract's key, **`telemetry_source = "otlp"`**, on the shared resource (spans too); the shared Alloy copies it into the indexed `log_source` (mini-config #47), so the query is **`{service_name="sovereign-notes", log_source="otlp"}`**; each record carries the active span's `trace_id` / `span_id` (Loki structured metadata) and its event fields (`page_id`, `client_batch_id`, …) as attributes. `observability/otlp-log-filter` (an `EnvFilter` directive, e.g. `server=info`) sets what reaches Loki independently of `RUST_LOG`; unset means the stdout filter. The shared Alloy's `apps` receiver has forwarded logs to Loki since mini-config **#47** (card #443 on the mini-config board); before it, these exports were rejected with gRPC `Unimplemented`. The e2e stand-in (`e2e/alloy/monitor-alloy.alloy`) mirrors that pipeline, marker translation included.
  - **stdout** — structured JSON, scraped by the shared Alloy as `{service_name="sovereign-notes", log_source="docker"}`, with environment and release from the Docker labels. The crash-safe copy: it is what carries pre-init and post-shutdown output and what `docker logs` shows. Every line written inside a span carries the same `trace_id` / `span_id` as **top-level JSON body fields** — never stream labels (they are unbounded).
  - Grafana's `TraceID` derived field on the Loki datasource (mini-config `grafana.datasource.yaml`) turns the stdout copy's `"trace_id":"…"` into a Tempo link. It matches the line **body** by regex, so it does not yet fire on the OTLP copy, whose `trace_id` is structured metadata: that needs a second derived field with `matcherType: label` on `trace_id` in mini-config's datasource provisioning. The two copies of a line are the accepted cost of the crash-safe path (see `AGENTS.md` → telemetry deviations); dashboards and queries select `log_source="otlp"`.
  - The SDK's own export failures are logged at `warn` on the `opentelemetry*` targets, on stdout only — they are filtered out of the OTLP layer so a failing export cannot produce a record to export.
- **No public metrics route:** `/metrics` is present on the app for internal scrape and e2e checks, but should not be routed through Traefik as a public service.

### SPA Content-Security-Policy (#444)

The app serves the SPA (`index.html` under every deep link, and every static
asset) with its own policy, built once at startup by `crates/server/src/csp.rs`:

```
default-src 'self'; script-src 'self' 'wasm-unsafe-eval' 'sha256-<bootstrap>';
connect-src 'self' <client-telemetry origin>; img-src 'self' data: blob:;
style-src 'self' 'unsafe-inline'; frame-ancestors 'self'; base-uri 'none';
object-src 'none'
```

- **`'sha256-<bootstrap>'`** is Trunk's inline `<script type="module">` wasm
  loader. Its text names content-hashed files, so it changes every build; the
  server hashes whatever inline script the `index.html` it serves contains, so
  the policy always matches the image. No `'unsafe-inline'` or `'unsafe-eval'`
  for script — `'wasm-unsafe-eval'` compiles the wasm only.
- **`connect-src`** adds the origin of `client-telemetry/endpoint` when it is
  set. Deployed, that is the app's own host (redundant with `'self'`); the e2e
  stack and `just run-compose` serve the ingest on its own port, and it is the
  same setting that makes it reachable there — there is no separate CSP knob.
  `'self'` also covers the realtime `wss:` sockets.
- **Not on other routes.** API responses need no policy, and
  `/auth/mobile/callback` runs its own inline script to hand the code to the
  Android app, which the SPA's policy would refuse.
- **Traefik must not set a CSP on the app router.** A headers middleware
  *replaces* the backend's `Content-Security-Policy`; mini-config's shared
  `security-headers@docker` sets `frame-ancestors 'self'` and would silently
  erase this policy. The app router uses `<container>-security-headers`
  (`deploy/docker-compose.yml`): the same headers minus the CSP — keep it in
  step with mini-config's `infra-stack` definition. `scripts/smoke-oidc-login.sh`
  fails the deploy if `/` does not carry the app's policy.
- **No violation reporting** (`report-to`) is configured: the e2e suite fails on
  any violation (`e2e/csp-guard.ts`, imported by every spec), and an open
  report sink would be one more unauthenticated write endpoint. A violation in a
  deployed browser shows only in that browser's console.

### Realtime metrics and spans

The WebSocket channels carry all the ink traffic, so they get size and latency, not just event counts:

| Metric | Type | Labels | What it measures |
| --- | --- | --- | --- |
| `sovereign_notes_realtime_message_bytes` | histogram | `channel`, `message_type` | serialized size of every frame sent (page and library channels) |
| `sovereign_notes_realtime_replay_bytes` / `_frames` | histogram | — | one observation per completed `Subscribe` replay: every `stroke-batch` + `tombstone-batch` + the closing `synced` |
| `sovereign_notes_realtime_replay_duration_seconds` | histogram | — | `Subscribe` received → `synced` sent |
| `sovereign_notes_realtime_message_handling_seconds` | histogram | `message_type` | server-side handling of one inbound page message. **Not end-to-end freshness** (that needs client timestamps — #154) |
| `sovereign_notes_realtime_channels` | gauge | `channel` | broadcast channels the hub holds in memory: one per page some session has open (`page`), one per owner with a library socket (`library`), each with its buffer (256 / 64 slots). Since #633 a channel is removed when its last socket closes, and publishing to a page or owner with no socket open is a no-op that creates none, so it stays at or below `sovereign_notes_realtime_active_connections` (bar a library socket mid-handshake, which subscribes before its connection is counted) and falls to 0 when every socket closes. A line that only climbs is a leak. Exported at 0 from startup; a prune logs `realtime channel pruned` at `debug` |
| `sovereign_notes_realtime_events_total` | counter | `channel`, `result` | now includes `lagged`: a subscriber fell behind its broadcast channel (page: 256 messages, library: 64). Since #279 both channels **close** that socket with `1013 Try Again Later` / `lagged` and the client recovers by reconnecting (fresh `welcome`, then `subscribe` from its cursor; the library refetches its list). A `warn` log line names the session and how many messages it skipped. A sustained rate means a client whose socket stops draining — a frozen tab, a stalled mobile link — and each one costs a reconnect and a gap-fill replay |

**Protocol versions (#404).** Which version clients are actually on, and what is safe to retire ([PLAN.md](PLAN.md), *Client–server version alignment*):

| Metric | Type | Labels | What it measures |
| --- | --- | --- | --- |
| `sovereign_notes_settings_updates_total` | counter | `result` | `PATCH /settings/drawing` (#260), one per update: `applied`; `stale` — not applied because the server had already applied that client's update or a later one (a retry, a duplicate, one overtaken on the way), which is normal after a lost answer; `invalid` — refused with `422`; `error` — the database failed. No alert: a steady `invalid` rate means a client is sending values the server refuses |
| `sovereign_notes_api_requests_total` | counter | `api_version` | every `/api` operation request by the version its path names: a served version (`v10`), `unserved` (answered `426`), or `none` — an operation path that names no version, what builds up to `0.102` called, now answered `404` (#690: clients without the handshake are unsupported). `none` is what tells their `404`s apart from a v10 regression, since the `route` label drops the version. The handshake and the OpenAPI documents (`/api/openapi.json`, `/api/openapi/<version>.json`, #165) are no version's operations and are not counted, so reading the contract never keeps a series alive. **Retire a version only once its series has stayed flat** |
| `sovereign_notes_handshake_client_versions_total` | counter | `api_version` | one increment per version a handshaking client says it speaks: a served name, `unserved` (anything this server does not serve, whatever the client typed), or `none` (no readable list). Shows whether clients already speak a newer version before an old one is deprecated |

The `route` label on `sovereign_notes_http_*` and on spans carries **no version** (`/api/v10/pages` is `/api/pages`), so one panel covers every version; split by `api_version` on the counter above when you need to. No dashboard panel yet: with one version served there is nothing to compare, and the first deprecation is when the panel earns its place.

`message_type` is the frame's serde `type` tag, derived by an exhaustive `match` in `crates/protocol`, so the label set is bounded by the protocol enums. **Cardinality rule:** no metric is ever labelled by `page_id`, `session_id`, `owner_id` or `client_batch_id`. `crates/server/tests/health.rs` scrapes `/metrics` and fails if any series carries one.

Those ids live in **spans** instead. The socket handlers are instrumented (`page_id`, `session_id`), and every inbound page message is its **own trace root** (`handle_page_client_message`, with `message_type`), linked to its connection span rather than nested under it. A connection lasts for hours, so a trace rooted there would not be complete in Tempo until the socket closed.

### Grafana dashboard

**`Sovereign Notes — overview`** (uid **`sovereign-notes-overview`**) lives in Grafana under **Applications / Sovereign Notes** (folder uid `sovereign-notes`). Its source of truth is [`deploy/grafana/sovereign-notes-overview.json`](../deploy/grafana/sovereign-notes-overview.json): application dashboards ship in the application repo, in the same PR as the metrics they chart.

- **One dashboard per environment:** an `env` variable — a **constant** pinned to `dev`, `hide: 2` — filters every query. It was a `label_values(sovereign_notes_realtime_active_connections, env)` query until **#392**: that would have silently widened to any new `env` series the moment one appeared, so it is pinned while dev is the only deployment. **#388** copies this dashboard under a new uid and changes the constant; every panel keeps `deployment_environment="$env"` (the label mini-config's Alloy attaches from `observability.deployment.environment`, and the name Loki gives OTLP's `deployment.environment`), so nothing else moves. Prometheus is referenced by uid `PBFA97CFB590B2093`, Loki by `P8E80F9AEF21F6940`. A dashboard link opens a Tempo TraceQL search for the selected env.
- **Published by CI:** the `publish-grafana-dashboard` step in `.woodpecker/verify-tag-deploy.yml` runs [`scripts/publish-grafana-dashboard.sh`](../scripts/publish-grafana-dashboard.sh) on **every dev deployment, from any branch**, after `deploy-dev`, so the dashboard always matches what is deployed to dev — a branch's panels go live with the metrics they chart and can be checked before merge. It posts `{dashboard (id: null), folderUid, overwrite: true, message: "sovereign-notes <branch> <release> <sha>"}` to `/api/dashboards/db` with the shared `grafana_api_token` (`woodpecker-ci` service account, Edit on the Applications folder). So every entry in the dashboard's version history names its branch and commit. A non-2xx fails the step and prints Grafana's response body; the token is never printed. The last push wins, as it does for dev itself.
- **UI edits are overwritten** on the next dev deployment. To change the dashboard, edit it in Grafana (a scratch copy is fine), export the JSON into the repo file, and keep `uid: sovereign-notes-overview` with no numeric `id`.
- **Offline validation:** [`scripts/test-grafana-dashboard.sh`](../scripts/test-grafana-dashboard.sh), run in the `checks` step `grafana-dashboard-validation`, checks that the JSON parses, keeps its uid, has no committed id, filters every query by `env`, references no unbounded id, and charts only metrics `observability.rs` registers. It also checks the publish script's `--dry-run` payload, its input guards, and its live path against a stub `curl` (2xx passes; non-2xx and transport failures fail without leaking the token).
- **Pre-merge check:** validate a dashboard change offline with the `--dry-run` below and the `checks` step above, then deploy the branch to dev (see [Deploying dev](#deploying-dev)) and check the panels under Applications / Sovereign Notes, and record that in the PR. `./scripts/publish-grafana-dashboard.sh --dry-run deploy/grafana/sovereign-notes-overview.json` (with `GRAFANA_FOLDER_UID`, `RELEASE_TAG`, `COMMIT_SHA` set) prints the exact request body.

### Set App Links JSON

Operator task. Since iteration 19 this lives in sovereign-config
at the `android/assetlinks-json` leaf — render it and write it to
each deployed environment's subtree:

```bash
# Dev — fingerprint of the committed keystore android/app/debug.keystore (all builds
# sign with it, so this is fixed): SHA-256
#   3A:49:7C:AE:57:AD:FF:E4:D0:C8:3B:D2:D0:98:2C:C2:98:CB:1D:B6:3F:70:68:5A:57:13:07:96:CC:9C:62:3A
./scripts/render-assetlinks-json.sh dev "$(./scripts/android-dev-debug-fingerprint.sh)" \
  | sovereign-config set /sovereign-notes/dev/server/android/assetlinks-json
```

A second environment (#388) adds an arm to `render-assetlinks-json.sh` and a leaf
under its own subtree; it needs the release keystore from **#178** first, because
the fingerprint here must match the certificate the APK is signed with.

The value is non-secret (it is served publicly at `/.well-known/assetlinks.json`),
so it is a plain `set`, not `set --secret`. The server validates it parses as JSON at
startup and refuses to start otherwise.

Obtain SHA-256: `./scripts/android-dev-debug-fingerprint.sh` (local debug keystore), `--docker` only for the CI image keystore, or `keytool -list -v` on a release keystore (**#178**).

---

## Image tags

| Phase | Dev |
| --- | --- |
| Pre-MVP | `0.N.P` |
| MVP **1.0.0** | `1.0.0` (git tag `1.0.0` on its first deploy) |
| Post-MVP | `1.N.P` |

Dev is the only environment that is deployed today; **#388** defines the release
environment's tags when it creates it.

**Tag source:** the release-versions plugin. On a build, `version` writes **`.release-tag`** (plain semver `MAJOR.MINOR.PATCH`, the patch being the next number on that line, e.g. `0.72.0`, `0.72.1`, …). On a deployment, `resolve` writes it. Images are published only as `<image>:<version>`. The deployment's `tag` step pushes the same name as an annotated git tag. Tags never move and a commit never gets a second one. Versions `0.67.x`–`0.71.x` used the pipeline number as the patch (#462); the counter starts above any existing tag, so none is reused.

### OCI image metadata

All four repo-built images set [OCI Image Spec](https://github.com/opencontainers/image-spec/blob/main/annotations.md) labels:

| Image | Dockerfile / compose | CI tag (examples) |
| --- | --- | --- |
| **`sovereign-notes`** | `Dockerfile.web` | `registry.desync.link/sovereign-notes:{release}` |
| **`sovereign-notes-android`** | `Dockerfile.android` (`--target apk`) | `registry.desync.link/sovereign-notes-android:{release}` |
| **`sovereign-notes-android-instrumented`** | `Dockerfile.android` (`--target instrumented`) | `sovereign-notes-android-instrumented:{sha}-api{29\|36}` |
| **`sovereign-notes-e2e-playwright`** | `e2e/docker-compose.test.yml` | `sovereign-notes-e2e-playwright:{release}` |

A fifth image, **`sovereign-notes-android-emulator:api36`** (`Dockerfile.android --target emulator`), is built by `smoke-android-live-dev` on a deployment (#457). It is the base stage of the instrumented image — the build box plus the emulator and one system image — holds nothing of the repo, never leaves the agent, and so carries no labels of its own.

**Each Dockerfile owns its own labels.** Static values are `LABEL` instructions in
the Dockerfile; only the three per-build values arrive as build args, so every
build path — CI, `just run-compose`, a bare `docker build` — emits the same label
set:

| Label | Source |
| --- | --- |
| Static (title, description, licenses, url, source, authors, vendor, documentation) | `LABEL` in the Dockerfile |
| `org.opencontainers.image.base.name` / `.base.digest` | `LABEL` in the Dockerfile, fed from the same `BASE_IMAGE_NAME` / `BASE_IMAGE_DIGEST` args as its `FROM` (`BUILD_BOX_IMAGE_NAME` / `BUILD_BOX_IMAGE_DIGEST` for the instrumented image), so the labels cannot describe a different base than the one built on. For the android-build-box image the build-box args are also held against `scripts/android-build-box-image.ref` by `scripts/check-android-build-box-image.sh` — a file that spells the pin out must spell out the *current* one, whether as a whole `name@sha256:…` or as the two halves |
| `org.opencontainers.image.version` | `--build-arg OCI_IMAGE_VERSION` (`.release-tag` in CI, `git describe` locally) |
| `org.opencontainers.image.revision` | `--build-arg OCI_IMAGE_REVISION` (`CI_COMMIT_SHA` / `git rev-parse HEAD`) |
| `org.opencontainers.image.created` | `--build-arg OCI_IMAGE_CREATED` — **`git log -1 --format=%cI`, not the wall clock**, so rebuilding a commit reproduces the same label (and the same image config blob) |

The Playwright and legacy-migration fixture images are the exception: they are
defined as `dockerfile_inline` in `e2e/docker-compose.test.yml` with compose
`build.labels`, because they have no Dockerfile and no second build path.

**`scripts/check-image-metadata.sh`** runs against the **web**, **android** and
**instrumented** images in their build steps, and against the Playwright image in
`e2e-web` — it fails if any required label is missing or if version/revision do
not match what the step passed in. It previously ran only against the Playwright
image, which is why the web image shipped for several releases with no `authors`
or `vendor` label despite both being required.

**Compose and image builds.** `deploy/docker-compose.yml` has **no `build:`
block** and must not gain one. Compose may build images that exist *only* for
that stack (the e2e Playwright and fixture images), but never the production
application image: that has a canonical CI build, and a second definition means a
second, drifting label set and a `docker compose up --build` on mini that would
deploy host source instead of the tested image.

**Build context:** each image uses a Dockerfile-paired ignore file (BuildKit convention) so `COPY . .` cache is not busted by unrelated tree changes:

| Image | Ignore file |
| --- | --- |
| Web | `Dockerfile.web.dockerignore` |
| Android (apk + instrumented) | `Dockerfile.android.dockerignore` |
| Rust CI gates (no image) | `Dockerfile.rust-ci.dockerignore` — keeps `contracts/` and `crates/server/tests/`, which the web image excludes |
| Playwright e2e | `e2e/.dockerignore` (compose `context: e2e/`) |

Local check after build — the same three build args CI passes. Example (web):

```bash
SHA=$(git rev-parse HEAD)
CREATED="$(git log -1 --format=%cI)"

docker build -f Dockerfile.web \
  --secret id=github_token,env=GITHUB_TOKEN \
  --build-arg OCI_IMAGE_VERSION=0.3.0-local \
  --build-arg OCI_IMAGE_REVISION="$SHA" \
  --build-arg OCI_IMAGE_CREATED="$CREATED" \
  -t sovereign-notes:local .
./scripts/check-image-metadata.sh sovereign-notes:local 0.3.0-local "$SHA"

export OCI_IMAGE_VERSION=0.3.0-local OCI_IMAGE_REVISION="$SHA" OCI_IMAGE_CREATED="$CREATED"
TEST_IMAGE=sovereign-notes:local docker compose -f e2e/docker-compose.test.yml build playwright
./scripts/check-image-metadata.sh sovereign-notes-e2e-playwright:0.3.0-local 0.3.0-local "$SHA"
```

---

## Client–server version lockstep

Server and SPA ship in the **same image** (same **`release`**). **Android is sideloaded** — it can drift after a server-only deploy.

**Operator default (all phases):** deploy image tag **`X.Y.Z`** **and** install the **APK built for the same `X.Y.Z`** (same CI run or git tag). **Rollback:** previous image tag **and** matching APK.

**Runtime enforcement** (see [`PLAN.md`](PLAN.md) **Client–server version alignment**):

| Phase | Rule |
| --- | --- |
| **Pre-MVP** (`0.N.P`) | **Strict** — client **`release`** must exactly match server |
| **MVP+** (`1.N.P`) | **Relaxed** — same **`major.minor`** OK; patch may drift; cross-minor rejected |

Clients send **`X-Sovereign-Notes-Client-Release`** / **`X-Sovereign-Notes-Client-Protocol`**; **`protocol`** must always match.

## The rename to Sovereign Notes: importing the old database (#658)

The product was renamed in iteration 0.110, and with it everything a deploy
names: the compose project, the containers, the images, the hostname, the
Authentik objects, the secret paths, and the database, its owning role and its
Docker volume. Nothing falls back to an old name. The old names are written
down in exactly one place, [`deploy/docker-compose.legacy-db.yml`](../deploy/docker-compose.legacy-db.yml);
`scripts/test-no-old-name.sh` (in `checks`) fails on one anywhere else.

**The renamed stack is a second stack, not the old one changed in place.** Its
compose project, network and volume are new, so the first deploy under the new
name leaves every old container running and the old volume untouched. That is
what makes the previous release the rollback: it still finds its own database,
secret paths, Authentik objects and hostname.

**A Docker volume cannot be renamed**, so the data is copied. The new Postgres
starts on a new, empty volume under the new database and role names, and the
overlay adds a one-shot **`migrate`** service (the server's own image,
`sovereign-notes-server migrate`, `restart: "no"`) that the server waits on
(`depends_on: service_completed_successfully`):

1. **Legacy import.** It connects to the old stack's Postgres over that
   project's network and reads it inside one `REPEATABLE READ READ ONLY`
   transaction. It migrates the new database to exactly the schema versions
   the old one has applied, copies every table (`COPY` out, piped into `COPY`
   in, parents before children so foreign keys are checked on the way), and
   compares each table's row count with the old one's. The copy and a marker
   row (`legacy_import`, holding the counts) commit together, so an import
   either happened whole or left nothing and can be run again.
2. **Schema.** Any migration newer than the old database had is applied on top
   of the copied data.

It refuses, changing nothing, when: the old database has a migration this build
does not embed; the new database already has rows or a newer migration and no
marker; a row count differs. A failed `migrate` fails `docker compose up`, so
the server is not started and the deploy step prints the step's log.

**Idempotent.** A later deploy finds the marker and does not contact the old
database at all. `SELECT * FROM legacy_import` (SQL console) shows when the
import ran and the per-table counts.

**Credentials.** `migrate` gets the new database's coordinates from
sovereign-config like the server, and the old database's password as a compose
secret **file**, from the leaf `LEGACY_POSTGRES_PASSWORD` in
`/sovereign-notes/devops/dev/compose` (the old stack's `POSTGRES_PASSWORD`).
`deploy-sovereign-notes.sh` requires that leaf whenever the overlay is in
`COMPOSE_FILE`. The server never holds it.

**Writes during the cutover.** The copy is a snapshot. Anything written to the
old database after it is not copied, and `migrate` warns when it sees other
sessions there. For a copy that loses nothing, stop the old *app* container
(not its Postgres) before deploying; rolling back starts it again.

**The pgweb role.** `20260920140000_pgweb_readonly_role.sql` now creates the
role under its new name. That file was edited after it shipped, which is safe
only because no database that ever applied the old text is used again: the new
database records its own migrations (sqlx's bookkeeping table is not copied),
and the old database is left to the previous release, whose image has the old
text.

**The server still applies migrations at startup**, as before. `migrate` exists
only in this overlay; adopting the full `migrations` contract (the server
verifies and never applies, in every compose file) is not part of #658.

**Removing it.** Once dev is confirmed healthy and the old stack, volume and
network are removed, drop the overlay from `COMPOSE_FILE` in
`.woodpecker/verify-tag-deploy.yml` (a deploy with it fails once the old
network is gone), delete the overlay, `crates/server/src/migrate.rs`'s import
and the allowlist entry in `scripts/test-no-old-name.sh`, and remove the
`LEGACY_POSTGRES_PASSWORD` leaf.

## Rollback

**Dev only** — dev is the only deploy target (#392), so this is the only
environment there is to roll back. Start a dev deployment of the **older commit's green
push pipeline** (see [Deploying dev](#deploying-dev)). `resolve` reuses the
commit's release tag, or picks the build that pipeline published, so the
deployment pulls exactly the images that were tested; nothing is rebuilt. **Also reinstall the matching Android APK.**

**Floor: `0.45.0` — do not roll back past it.** Pre-#274 images do not work
against the current Authentik provider and config (#394); treat them as
unusable rather than as rollback depth.

`registry.desync.link` still carries tags back to `0.28.1` for both `sovereign-notes` and
`sovereign-notes-android`, so the floor is a **convention, not an enforced limit**.
Pruning those tags is not done: the `ci` registry account has push/pull but no
delete permission (every `DELETE /v2/<repo>/manifests/<digest>` returns `403`),
so it needs a Zot credential with delete rights or a `storage.retention` rule in
`mini-config`.

---

## Android APK sideload (dev)

After a successful dev deploy, the `dev` APK is served at:

```
https://sovereign-notes-dev.desync.link/dl/apk
```

The canonical URL remains stable. SPA links add `?release={release}` and the same versioned filename in their `download` attribute, giving Android Chrome a distinct download identity before the response arrives. Nginx ignores the query for route matching and serves the same `/dl/apk` resource. Served by `registry.desync.link/sovereign-notes-android:{release}` (nginx:alpine) via `deploy/docker-compose.android-apk.yml`, Traefik `Host + Path(/dl/apk)` rule. The response also returns `Content-Disposition: attachment; filename="sovereign-notes-{release}-dev-debug.apk"` (for example, `sovereign-notes-0.13.1-dev-debug.apk`).

Download on the device browser and enable "Install from unknown sources", or:

```bash
curl -L -OJ https://sovereign-notes-dev.desync.link/dl/apk
adb install sovereign-notes-{release}-dev-debug.apk
```

The `dev` flavor connects to `https://sovereign-notes-dev.desync.link` — no `adb reverse` needed. For laptop dev with a local server, use the `devLocal` APK (see [`DEV.md`](DEV.md)).

---

## SQL console (`/dbconsole`)

A read-only Postgres console (`pgweb`) served from the **same host as the app**,
at `https://sovereign-notes-dev.desync.link/dbconsole/`. It exists so a number on a
dashboard or in a trace can be checked against the rows that produced it without
shelling into the host.

### Who can reach it

Two independent gates, both of which must pass:

1. **Authentik forward auth** — the identity gate. Access is restricted to the
   **`sovereign-notes-dev-admins`** group, via the console's own Authentik application
   (`sovereign-notes-sql-console-dev`). This is a *different* group from
   `sovereign-notes-dev-users`: "can use sovereign-notes" and "can read every row of everyone's
   notes" are deliberately not the same permission.
2. **pgweb's own basic auth** — the backstop. Traefik injects the credential
   *after* Authentik approves, so nobody is ever prompted for it. It exists so
   the console stays closed if the outpost is down, the provider is
   misconfigured, or the profile is enabled somewhere no auth is attached.

**To grant someone access:** add them to `sovereign-notes-dev-admins` in the Authentik UI.
That is the only manual step — the group itself is created by the blueprint.

### Enabling and disabling

The toggle is the `sqltool` **compose profile**, set in `.woodpecker/verify-tag-deploy.yml`:

```yaml
COMPOSE_PROFILES: sqltool
```

Remove it and redeploy to turn the console off. `deploy-sovereign-notes.sh` then runs
`docker compose --profile sqltool rm -sf sqltool` explicitly — note that
**`docker compose up -d --remove-orphans` does NOT stop it**, because a profiled
service is still *defined* in the file and compose does not treat it as an
orphan. Without that explicit teardown the console would keep serving after
being switched off.

### Why three Traefik routers

The least obvious part of `deploy/docker-compose.yml`, and the thing to read
before changing any of it.

Authentik builds its forward-auth callback from the provider's **hostname** and
**discards any path** — a provider whose external host is
`https://<host>/dbconsole` still sends users back to
`https://<host>/outpost.goauthentik.io/callback`. That path does not start with
`/dbconsole`, so without a router for it the callback matches the **app's**
router, which has no Authentik middleware; the SPA's catch-all serves
`index.html`, the session cookie is never set, and login loops forever.

Every other service protected this way on this LAN is a bare `Host(…)` router,
which catches the callback by accident. A path-scoped console has to catch it on
purpose. Hence:

| Router | Rule | Purpose |
| --- | --- | --- |
| app | `Host(…)` | unchanged |
| `…-sqltool` | `Host(…) && PathPrefix(/dbconsole)` | the console |
| `…-sqltool-callback` | `Host(…) && PathPrefix(/outpost.goauthentik.io)` | the callback; the middleware answers it, nothing is proxied |

A **dedicated subdomain** would avoid all of this, and is the shape every other
protected service uses — it was rejected because `desync.link` has no wildcard
DNS record, so it would need a manual Route53 entry.

### The provider must be attached to the outpost

A proxy provider does nothing until an outpost serves it; the forward-auth
endpoint answers **404** for a host no attached provider claims, and
`/dbconsole` is then unreachable.

This is **not** done by the blueprint, and must never be. The embedded outpost is
**shared** — its provider list also carries the providers protecting glances,
woodpecker, uptime-kuma and the Traefik dashboard — and a blueprint writes a list
wholesale rather than appending, so an outpost entry in
`authentik/blueprint-dev.yaml` would detach all of them. That file is applied by
**every dev deployment**, from any branch, not just master.

`scripts/attach-sqltool-outpost.sh` does an append-only read-modify-write
instead, runs on every deploy, is idempotent, and refuses to write a list that
lost an entry.

### What read-only does and does not prevent

The console connects as **`sovereign_notes_pgweb`**, a dedicated non-superuser role
created by `crates/server/migrations/20260920140000_pgweb_readonly_role.sql`.
That role, not pgweb's `--readonly` flag, is the actual boundary:

- pgweb's `--readonly` is a **keyword filter over the submitted text** plus a
  read-only transaction. Neither has anything to say about a `SELECT`.
- Pointed at the *application's* user — which the postgres image creates as a
  **superuser** — that "read-only" console returns the contents of `/etc/passwd`
  via `pg_read_file`. This was measured, not theorised.
- 🚫 So **never** give the console `POSTGRES_PASSWORD`, and never add a fallback
  like `${PGWEB_DB_PASSWORD:-$POSTGRES_PASSWORD}`. If the password is missing the
  deploy **must** fail; there is no degraded mode. `scripts/test-deploy-sovereign-notes.sh`
  asserts this.

The role also carries `default_transaction_read_only`, a 30s `statement_timeout`,
and `log_statement = 'all'` — all role-scoped, so the application is unaffected.

### Audit trail

**There is no per-user attribution.** `--log-forwarded-user` reads
`X-Forwarded-User`, and the Authentik middleware forwards `X-authentik-username`
instead; the basic-auth credential is shared. What you get:

- **what ran** — `log_statement = 'all'` on `sovereign_notes_pgweb`, in the postgres
  container log. This is the real record.
- **that access was gated** — the Traefik access log, plus the fact that
  Authentik approved it.

Do not treat this as an audit trail that names people.

### Break-glass

The console is a convenience, not the only way in. For anything it refuses —
including every write — use psql on the host directly:

```sh
docker compose exec postgres psql -U sovereign_notes -d sovereign_notes
```

### ⚠️ Editing a migration after you have pushed the branch

Not console-specific, but #299 hit it and it will happen again.

**A dev deployment of your branch** applies your new migration to
the *real* dev database and records its checksum. Editing that file afterwards —
even on an unmerged branch, even before review — makes the next deploy fail with:

```
Error: database migrations should apply:
  migration <version> was previously applied but has been modified
```

The app then crash-loops (`Restarting (1)`) and the deploy's health gate fails.
Nothing is wrong with the migration; the recorded checksum simply predates the
edit.

For a migration that has **never been on `master`**, clear the stale row and let
the corrected version re-apply, rather than adding a second migration to correct
one that never shipped:

```sh
ssh vincent@mini.home
docker exec sovereign-notes-dev-postgres-1 psql -U sovereign_notes -d sovereign_notes \
  -c "DELETE FROM _sqlx_migrations WHERE version = <version>"
```

The app is under `restart: unless-stopped`, so it re-applies and goes healthy on
its own within a few seconds — no redeploy needed. Check with
`docker ps --filter name=sovereign-notes-dev`.

Once a migration **has** shipped to `master`, this is no longer an option: write
a new migration instead.

### Rotating the credentials

Both live in sovereign-config under `/sovereign-notes/devops/dev/compose`:

| Leaf | What |
| --- | --- |
| `PGWEB_DB_PASSWORD` | the `sovereign_notes_pgweb` database password |
| `PGWEB_AUTH_USER` / `PGWEB_AUTH_PASS` | the basic-auth backstop |

Change the leaf and redeploy. `deploy-sovereign-notes.sh` re-applies the database
password with an idempotent `ALTER ROLE` on every deploy, so rotation needs no
manual visit to the database.

---

## Post-deploy smoke

- **#145:** pipeline structure only; optional manual curl
- **#152:** automated live smoke (TLS, Authentik, realtime)
- **#444:** `scripts/smoke-oidc-login.sh` also checks that `/` carries the app's
  own Content-Security-Policy, not one a proxy substituted — the e2e stack has
  no Traefik, so this is the only check that sees the deployed header.
- **#299:** `scripts/smoke-sql-console.sh` — the only automated assertion that
  the SQL console is not publicly readable, that its callback router exists, and
  that gating it did not break SPA login on the same host. No CI stack can make
  these claims (e2e has neither Traefik nor Authentik), so it fails the
  deployment alongside the OIDC smoke check.
- **#179:** `scripts/smoke-web-live.sh` → `e2e/live/smoke.spec.ts` — the
  **authenticated** smoke, described below.
- **#457:** `scripts/smoke-android-live.sh` — the **Android** smoke: the APK the
  deployed host serves, installed and started on an emulator, described
  [below](#android-smoke-smoke-android-live--457).

### Authenticated web smoke (`smoke-web-live-*`, #179)

`smoke-oidc-login.sh` stops at Authentik's login page on purpose; nothing else
after the deploy went past it, and the pre-merge e2e suite signs in through the
mock IdP's `client_credentials` shortcut, which real Authentik does not offer.
`smoke-web-live-dev` runs after every dev deployment, in the Playwright image the e2e stack pins, and drive a
real browser through the real flow:

| Step | Assertion |
| --- | --- |
| Sign in | `/auth/login` → Authentik identification (`uidField`) → password stage → back on the SPA, signed in |
| `/api/v10/me` | 200, and `email` is the smoke user's (`SOVEREIGN_NOTES_SMOKE_EMAIL`) |
| Create a page | `POST /api/v10/pages`; the page is in the library after a reload |
| Draw a stroke | A stroke batch committed over the page channel (ticket → WSS → commit), echoed with a `seq` |
| Persistence | After a reload the page opens at `seq 1`, the stroke is on the canvas, and a fresh `subscribe` replays it from Postgres |
| Clean up | The page is moved to the bin and then permanently deleted (`204` each, #631), and gone from both the library and the bin |
| Sign out | `/auth/logout` clears the cookie; `/api/v10/me` from the same browser is `401` |

**It fails the deployment** that broke signing in or inking. Since #462 it no
longer gates the release tag — the push path tags a green build before anything
is deployed (see [Push path](#push-path)). The live config
retries once in CI to absorb a single transient; a repeat fails the step. On a
failure the log names the URL and the authentik stage the sign-in stopped in
(`ak-stage-password` = rejected password, `ak-stage-authenticator-validate` =
the flow started asking for MFA, …).

**The smoke user** is `sovereign-notes-smoke-dev`, declared in
[`authentik/blueprint-dev.yaml`](../authentik/blueprint-dev.yaml) and
re-asserted on every apply: type `external` (no authentik user or admin
interface), in **only** `sovereign-notes-dev-users` (never `sovereign-notes-dev-admins`, which is
the SQL console), marked `sovereign-notes/smoke-user`, email
`sovereign-notes-smoke-dev@smoke.invalid`. `scripts/test-authentik-blueprints.sh` holds
those invariants and checks that the blueprint and the smoke steps agree on the
username and email. Its password is the placeholder
`${SOVEREIGN_NOTES_DEV_SMOKE_PASSWORD}`, filled by the plugin's `vars` from the broker
secret `sovereign_notes_dev_smoke_password` — so the blueprint instance stored in
Authentik holds the plaintext, visible to Authentik admins only, as the old
client secret was before #274. Woodpecker masks it in step logs; the driver
never prints it (its test asserts that), and the live config keeps Playwright
tracing off because a trace records every `fill`.

**Rotate** the password by rewriting the leaf and deploying dev (any branch): the
deployment's blueprint apply sets it and the smoke in the same pipeline uses it.

```bash
tr -dc 'A-Za-z0-9' </dev/urandom | head -c 48 \
  | sovereign-config set --secret /woodpecker/repos/vcheesbrough/sovereign-notes/sovereign_notes_dev_smoke_password
```

**Test data.** The smoke writes to the shared dev database on every dev deployment. It
creates one page titled `live-smoke-<timestamp>-<random>` and deletes it before
signing out — also in a `finally` if an assertion fails first — and at the start
it sweeps `live-smoke-*` pages a killed run left behind, **only once they are at
least 15 minutes old** (the timestamp in the title; `e2e/live/leftovers.ts`). The
smoke user's pages are **disposable by definition**: nobody else uses the
account.

**Concurrency.** Several PRs deploy dev, so smoke runs can overlap. Each run deletes
only its own page, and the sweep's age floor — far longer than a whole run with
its retry — means one run never deletes another's page mid-test. The floor is
unit-checked by `e2e/live/leftovers.spec.ts`, which runs first in the same step.

#### Running it by hand

Against **dev** (you need the password; reading it reveals a secret, so only do
this when you have to):

```bash
SOVEREIGN_NOTES_HOST=sovereign-notes-dev.desync.link \
SOVEREIGN_NOTES_SMOKE_USERNAME=sovereign-notes-smoke-dev \
SOVEREIGN_NOTES_SMOKE_EMAIL=sovereign-notes-smoke-dev@smoke.invalid \
SOVEREIGN_NOTES_SMOKE_PASSWORD="$(sovereign-config get --reveal /woodpecker/repos/vcheesbrough/sovereign-notes/sovereign_notes_dev_smoke_password)" \
  ./scripts/smoke-web-live.sh
```

(needs Node and `npx playwright install chromium` locally; or run the same
inside `mcr.microsoft.com/playwright:v1.54.2-jammy`, as CI does).

Against the **local e2e stack** (mock IdP, no credentials) — this is how the
spec is validated without touching dev. The mock signs in without a form, so the
username and password are unused and its token's email is `test@example.com`:

```bash
export TEST_IMAGE=sovereign-notes:local
C="docker compose -f e2e/docker-compose.test.yml -f e2e/docker-compose.android-apk.test.yml"
$C build playwright
$C run --rm -e LIVE_SMOKE_IGNORE_HTTPS_ERRORS=1 \
  -e SOVEREIGN_NOTES_SMOKE_USERNAME=unused -e SOVEREIGN_NOTES_SMOKE_PASSWORD=unused \
  -e SOVEREIGN_NOTES_SMOKE_EMAIL=test@example.com \
  playwright npx playwright test --config playwright.live.config.ts
$C down --volumes
```

`LIVE_SMOKE_IGNORE_HTTPS_ERRORS=1` is only for the local stack's self-signed
certificate; against a deployed host a certificate error is a real failure.

### Android smoke (`smoke-android-live-*`, #457)

A deployment also publishes an APK, at `/dl/apk`, and before #457 nothing ever
installed it: the instrumented lanes run before the deploy against
MockWebServer, and `e2e/tests/android-apk.spec.ts` checks the download route of
a local container. `smoke-android-live-dev` runs after every dev deployment,
beside the other smokes, on an **API 36 emulator**:

| Step | Assertion |
| --- | --- |
| Download | `GET /dl/apk?release=<release>` from the deployed host, where `<release>` is what `resolve` wrote to `.release-tag` |
| Current release | `Content-Disposition` is exactly `attachment; filename="sovereign-notes-<release>-dev-debug.apk"`. Checked **before** the emulator boots: a stale APK that passed the rest would read as a green deploy |
| Install | `adb install` succeeds, and the installed `link.desync.sovereignnotes.dev` reports `versionName` = `<release>` |
| Launch | `MainActivity` starts and is the resumed activity, on the signed-out screen ("Sign in to continue") |
| No crash | No `FATAL EXCEPTION` (or native crash) for the package in logcat's crash buffer, and its process is alive — re-checked on every poll, to the end |
| Reaches the host | The app's menu is opened and its health line must read `Server healthy at https://<host>`: the installed app's own `GET /health`, from the device, against the host the APK was built for |

**It fails the deployment**, like the other smokes, and like them it does not
hold back the tag (`tag` runs beside the smokes: the build *was* deployed). On a
failure the step prints what the screen showed, the crash buffer and the last
200 logcat lines.

**No sign-in, no secret.** The smoke never signs in, so the step receives no
credential and its log can be read freely. Signing in through the Custom Tab as
the smoke user (and an authenticated `/api/me` from the device) is not built:
it needs the IdP's pages driven inside a browser on the emulator, which differs
by API level and browser version, and nothing about it is proven stable yet.

**One API level.** API 29 and 36 differ in how the app *behaves*, which the
instrumented lanes cover before the deploy. Whether the deployed APK installs,
starts and reaches its host does not need both.

**The emulator reaches dev by itself.** It runs inside a container on the CI
agent; its user-mode network forwards DNS to the container's resolvers, which
are the agent's, so `*.desync.link` resolves as it does for the other smoke
steps. No `-dns-server` override is needed.

**What it costs a deployment.** About two minutes with KVM (roughly 90 s of
emulator boot), in parallel with the other smokes. The step builds
`Dockerfile.android --target emulator` first, which is the base of the
instrumented image with no source in it: the Gradle build never runs on a
deployment, and the layers come from the cache the instrumented lanes filled.
On an agent whose cache was pruned the system image is downloaded again, a few
minutes more.

**Its own test.** `scripts/test-smoke-android-live.sh` (CI
`oidc-login-smoke-validation`) drives the script against a stub `adb` and a
stub host and asserts every row above fails when it should.
`scripts/test-deploy-pipeline.sh` holds the step's wiring: deployment only,
after `deploy-dev`, the `emulator` target only, the resolved release, no
secret.

#### Running it by hand

Read-only against the host, and it needs no credential. With Docker (and
`/dev/kvm`, or patience):

```bash
just android-live-smoke                                   # dev, the release dev says it runs
just android-live-smoke sovereign-notes-dev.desync.link 0.100.3   # a host and the release it must serve
```

or, without `just`, the same two commands the step runs:

```bash
REF=$(cat scripts/android-build-box-image.ref)
docker build -f Dockerfile.android --target emulator \
  --build-arg BUILD_BOX_IMAGE_NAME="${REF%@*}" --build-arg BUILD_BOX_IMAGE_DIGEST="${REF#*@}" \
  -t sovereign-notes-android-emulator:local-api36 .
docker run --rm -i --privileged --device=/dev/kvm \
  -e SOVEREIGN_NOTES_HOST=sovereign-notes-dev.desync.link -e SOVEREIGN_NOTES_RELEASE=0.100.3 \
  sovereign-notes-android-emulator:local-api36 \
  bash -c 'cat > /tmp/smoke-android-live.sh && exec bash /tmp/smoke-android-live.sh < /dev/null' \
  < scripts/smoke-android-live.sh
```
