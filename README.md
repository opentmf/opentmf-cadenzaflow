# opentmf-cadenzaflow

A ready-to-run **BPMN workflow engine service**. It packages the
[CadenzaFlow](https://github.com/cadenzaflow/cadenzaflow-bpm-platform) community
edition BPM platform — the maintained Camunda 7 fork — as a Spring Boot
microservice, and adds the three things a platform needs around a bare engine:
**token-based API security**, **single sign-on for the web UIs**, and **users and
groups read from your existing identity provider** instead of a local user table.

You deploy it, point it at a PostgreSQL database and an identity provider, and you
have an engine that runs your BPMN processes, an operations UI, and a REST API your
services can drive.

It is the successor of `opentmf-camunda7`, and its database schema is compatible
with one — pointing this service at an existing Camunda 7 schema is the supported
migration path.

### Which OpenID Connect providers work with it

Three different jobs are done by an identity provider here, and they do **not** have
the same answer. Read the middle column first — it is the one with a hard limit.

| | **User & group directory** | **API token validation** | **Web UI single sign-on** |
|---|---|---|---|
| What it does | Answers "who are the users and groups, and who is in which group?" — task assignment, the Admin UI | Verifies the bearer token on `/engine-rest/**` and reads its roles | Redirects a browser to sign in, then issues a session |
| **Keycloak** | ✅ shipped plugin | ✅ | ✅ shipped defaults |
| **Microsoft Entra ID** (Azure AD) | ✅ shipped plugin | ✅ | ✅ documented ([guide](docs/entra-azure-setup-and-testing-guide.md)) |
| **Any other OIDC provider** (Okta, Auth0, Ping, Google, …) | ❌ **not supported** | ✅ any issuer publishing a JWKS | ✅ standard OIDC client — set the endpoints |
| How many at once | **exactly one** | **one or several, simultaneously** | one registration |

**The one constraint that catches people:** the *directory* is an engine plugin, and
the engine mounts exactly one. Only Keycloak and Entra ID plugins ship here, so the
directory must be one of those two. Token validation and browser sign-on are ordinary
OIDC and are not restricted that way — a deployment can validate tokens from several
issuers at once (§8.4) while its directory comes from one.

So "we use Okta" is answerable: Okta can issue the API tokens this service accepts and
can sign users in to the web UIs, but it cannot be the *directory* — task assignment
and the Admin UI would still need Keycloak or Entra ID behind them.

### The engine underneath, and its own images

This service embeds **CadenzaFlow**, the maintained community fork of Camunda 7. That
project is separate from this repository and publishes its own artefacts:

| | |
|---|---|
| Source | [github.com/cadenzaflow/cadenzaflow-bpm-platform](https://github.com/cadenzaflow/cadenzaflow-bpm-platform) |
| Reference manual | [docs.cadenzaflow.org/manual/latest](https://docs.cadenzaflow.org/manual/latest/) — the normative documentation for everything under `/engine-rest`, BPMN/DMN/CMMN semantics, and engine configuration |
| Getting started | [docs.cadenzaflow.org/get-started](https://docs.cadenzaflow.org/get-started/) |
| Modeler | [github.com/cadenzaflow/cadenzaflow-modeler](https://github.com/cadenzaflow/cadenzaflow-modeler) — the desktop BPMN/DMN modelling tool |
| Their Docker images | [`cadenzaflow/cadenzaflow-bpm-platform`](https://hub.docker.com/r/cadenzaflow/cadenzaflow-bpm-platform) on Docker Hub — tags `latest`, `run-<version>` (Spring Boot Run distribution) and `tomcat-<version>` |

**Those images are not this one.** They are the upstream platform on its own — the
engine plus the web UIs, with the engine's default security model. This service adds
what the upstream distribution deliberately leaves to you: bearer-token RBAC on the
REST API, OIDC single sign-on for the UIs, a directory-backed identity provider
instead of a local user table, masked JSON logging, and Prometheus metrics. Use the
upstream image to evaluate Camunda 7 semantics; use this one to run a service.

Our images:

| Image | Contents |
|---|---|
| `ghcr.io/opentmf/opentmf-cadenzaflow:<version>` | The service. No cloud SDKs |
| `ghcr.io/opentmf/opentmf-cadenzaflow:<version>-aws` | Adds the AWS JDBC wrapper (IAM auth to RDS/Aurora), STS for IRSA, MSK IAM auth |
| `ghcr.io/opentmf/opentmf-cadenzaflow:<version>-azure` | Adds Azure Identity for passwordless PostgreSQL |

All three are built for `linux/amd64` and `linux/arm64` — each on its own native
runner — signed with cosign, and carrying a per-architecture CycloneDX SBOM
attestation. The flavours are described in [§8.8](#88-cloud-variants);
[§8.9](#89-verifying-an-image) shows how to verify the signature and the
attestation, including the one thing that catches people out.

> This document is the front door for **users and testers**: everything needed to
> use the service, and everything needed to write test cases against it, is here.
> The internal design record — module layout, engineering deviations, decision
> history — lives in [docs/component-design-card.md](docs/component-design-card.md).

---

## Contents

- [1. Concepts](#1-concepts)
- [2. Interfaces](#2-interfaces)
- [3. Authentication and access control](#3-authentication-and-access-control)
- [4. Use cases](#4-use-cases)
- [5. Requirements and validation rules](#5-requirements-and-validation-rules)
- [6. Processing logic](#6-processing-logic)
- [7. Data](#7-data)
- [8. Configuration reference](#8-configuration-reference)
- [9. Operating the service](#9-operating-the-service)
- [10. Out of scope](#10-out-of-scope)

---

## 1. Concepts

Five ideas explain almost everything about how this service behaves.

**The engine and its database.** All state — process definitions, running
instances, tasks, variables, history — lives in PostgreSQL, in tables prefixed
`ACT_`. The service is stateless: every pod pointed at the same database is one
engine cluster, and any pod can serve any request.

**Identity provider vs. token validation — two different things.** People often
conflate them; here they are deliberately separate:

| | What it answers | How many are active |
|---|---|---|
| **Identity provider** | "Who are the users and groups, and who is in which group?" — the directory behind task assignment and the Admin UI | **exactly one** (Keycloak *or* Entra ID) |
| **Token validation** | "Is this bearer token genuine, and what roles does it carry?" | **one or several** issuers at the same time |

So a deployment can accept API tokens from two providers while its user directory
comes from one. The engine's plugin contract permits a single identity provider,
which is why that side is not pluralized.

**Lazy directory reads.** Users and groups are fetched from the provider on
demand — when someone logs in, when a task is assigned, when the Admin UI lists
members. Nothing is synchronized into the engine in the background, so there is no
sync lag and no stale local copy to reconcile.

**External tasks.** Business work does not run inside the engine. A BPMN *external
task* is picked up over the REST API by a worker service, which does the work and
reports back. The engine only holds the state machine, so heavy work never competes
with the engine for threads or connections.

**History and its lifetime.** Every finished instance leaves audit rows behind.
Each is stamped with a *removal time* when it ends, and a nightly job deletes what
has expired. Without this the history tables grow forever — so it is on by default.

---

## 2. Interfaces

Two ports. The application port carries everything a caller uses; the management
port carries operational endpoints and is expected to stay internal — never
published through an Ingress.

| URL | What it is | Who may call it |
|---|---|---|
| `:8080/cadenzaflow/v1/engine-rest/**` | The engine REST API: deployments, process definitions and instances, tasks, variables, history, batches | bearer token with a role (§3) |
| `:8080/cadenzaflow/v1/engine-rest/external-task/**` | External-task fetch/lock/complete | **no token by default** — see §3 |
| `:8080/cadenzaflow/v1/engine-rest/extensions/openapi.yaml` | This service's complete API document (OpenAPI 3.2, YAML) | **no token by default** — see §3 |
| `:8080/cadenzaflow/v1/engine-rest/extensions/incident` (+ `/groups`, `/retry`) | The service's own incident operations, mounted inside the engine REST application — the collection (a TMF-630 pageable incident list), its aggregate view (a grouped report per root BPMN's call tree), and its action (bulk retry as engine batches) — §9.3. Not part of the upstream contract | bearer token with a role (§3) |
| `:8080/cadenzaflow/v1/app/cockpit` | Cockpit — monitoring and operations UI | browser, SSO login |
| `:8080/cadenzaflow/v1/app/tasklist` | Tasklist — human task UI | browser, SSO login |
| `:8080/cadenzaflow/v1/app/admin` | Admin — users, groups, authorizations | browser, SSO login |
| `:8080/cadenzaflow/v1/health` | The service's status word, `{"status":"UP"}` (§9.1) | bearer token with `reader`, `writer` or `admin` |
| `:16000/actuator/health/liveness`, `/readiness` | Kubernetes probes | anonymous |
| `:16000/actuator/prometheus` | Prometheus scrape endpoint | anonymous |
| `:16000/actuator/metrics/**`, `/loggers/**` | Metrics; runtime log-level changes | anonymous |
| `:16000/actuator/env` | Effective configuration | bearer token with `admin` |

The complete API is described in
[src/main/resources/openapi/openapi.yaml](src/main/resources/openapi/openapi.yaml) — every
engine REST endpoint plus this service's additions under
`/engine-rest/extensions/**`, with the security model as deployed. Open it in
Swagger UI or Redoc: the additions are grouped under the **`Extensions: Incidents`**
tag at the top. The document tracks the exact embedded engine version. A running
instance serves the same document, from its jar, **without a token** at
`GET /cadenzaflow/v1/engine-rest/extensions/openapi.yaml` — whitelisted in the
standalone defaults; a deployment that authors its own `opentmf.security.whitelist`
must list the path there as well (§3.5).

---

## 3. Authentication and access control

### 3.1 Two ways in

**The REST API** takes a bearer token. The token's signature is checked against the
issuer's published keys, and the roles it carries decide what it may do.

**The web UIs** use OpenID Connect: an unauthenticated browser is redirected to the
identity provider, comes back with a code, and gets a session. There is no local
username/password form and no local user table. Logging out of a UI also ends the
provider session.

With `cadenzaflow.sso.login-page-url` set, the browser goes to the UIs' shared sign-in
page instead. That page signs in in the browser and hands the access token to
`POST /cadenzaflow/v1/app/login-with-token`, which validates it like any REST bearer
token and opens the session. The page's optional ID token is checked with the same keys,
issuer and expiry. By default its `aud` must be an API audience that `/engine-rest` accepts
from that issuer, or the webapp registration's `client-id`; an issuer without `audiences`
is not audience-checked, as on `/engine-rest`. Set `cadenzaflow.sso.id-token-audiences` to
narrow it to named clients; a set list replaces the default. This widens nothing on
`/engine-rest`: the session's identity comes from the access token, and the ID token is kept
only as the logout's `id_token_hint`. On Entra, the whole estate then needs **one redirect URI per
environment**, and Cockpit no longer needs its own Web-type URI
([guide](docs/entra-azure-setup-and-testing-guide.md)).

### 3.2 Getting a token and calling the API

Keycloak, client-credentials (how a worker or another service authenticates):

```bash
TOKEN=$(curl -s -X POST \
  "$KEYCLOAK/realms/$REALM/protocol/openid-connect/token" \
  -d grant_type=client_credentials \
  -d client_id="$CLIENT_ID" -d client_secret="$CLIENT_SECRET" \
  | jq -r .access_token)

curl -H "Authorization: Bearer $TOKEN" \
  http://localhost:8080/cadenzaflow/v1/engine-rest/process-definition
```

Entra ID, client-credentials:

```bash
TOKEN=$(curl -s -X POST \
  "https://login.microsoftonline.com/$TENANT_ID/oauth2/v2.0/token" \
  -d grant_type=client_credentials \
  -d client_id="$CLIENT_ID" -d client_secret="$CLIENT_SECRET" \
  -d scope="api://$CLIENT_ID/.default" \
  | jq -r .access_token)
```

Starting a process instance:

```bash
curl -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  http://localhost:8080/cadenzaflow/v1/engine-rest/process-definition/key/my-process/start \
  -d '{"variables":{"orderId":{"value":"A-1001","type":"String"}}}'
```

### 3.3 Access control list

The shipped rules. `roles` are names read from the token's roles/groups claim; a
caller needs **any one** of them.

| Operation | Resource | Roles | Notes |
|---|---|---|---|
| `GET` | `/engine-rest/**` | `reader`, `writer`, `admin` | reading the engine's state |
| `POST` | `/engine-rest/**` | `writer`, `admin` | starting, completing, correlating |
| `PUT` | `/engine-rest/**` | `writer`, `admin` | modifying |
| `DELETE` | `/engine-rest/**` | `writer`, `admin` | deleting instances, deployments |
| `GET` | `/health` | `reader`, `writer`, `admin` | the status word alone (§9.1); never a component or a detail |
| `POST` | `/engine-rest/extensions/incident/retry` | `writer`, `admin` | bulk incident retry (§9.3). Shipped with the same roles as the POST wildcard, as a **dedicated rule listed before the wildcards** so a deployment can tighten this one operation (e.g. `admin` only) without touching them |
| `GET` | `/engine-rest/user/**`, `/group/**`, `/identity/**`, `/tenant/**` | `admin` | identity administration is a console concern (`/api/*`), not an API one. Listed **before** the wildcards; behind them alone, any `reader` token enumerates every user the identity provider knows |
| `GET`/`POST`/`PUT`/`DELETE` | `/engine-rest/authorization`, `/authorization/**` | `admin` | the engine's authorization model — reading it maps the ACL, writing it edits grants. Every method is closed, not only the writes |
| any | `/engine-rest/external-task/**` | **none — open** | worker polling; see the warning below |
| any | `/engine-rest/extensions/openapi.yaml` | **none — open** | the API document; the contract, no engine data |
| any | the web UIs (`/app/**`, `/api/**`, static assets) | **none at this layer** | not whitelisted — the OIDC login chain redirects an unauthenticated browser to the provider |
| `GET` | `/actuator/health`, `/prometheus`, `/metrics/**`, `/loggers/**` | **none — open** | management port, internal only |
| `GET` | `/actuator/env` | `admin` | shows effective configuration |
| any | anything else on the application port | **denied** | unmatched paths are refused, not allowed: `401`/`403` under `/engine-rest/**`; elsewhere a path nothing serves answers `404` for every caller, before authentication (openid-rbac-security's status matrix) |

> **Rule order is load-bearing.** The list is applied to Spring Security in the
> order written and the **first matching rule wins** — a specific rule placed after
> a wildcard that also matches is unreachable and silently does nothing. That is
> why the incident-retry and the identity/authorization rules stand above the
> `/engine-rest/**` wildcards.
>
> **The external-task path is deliberately open** so high-frequency worker polling
> costs no token round-trips. This is only safe where the application port is
> reachable by trusted clients alone. If it is not, remove
> `/engine-rest/external-task/**` from the whitelist and give the workers tokens.

Inside the engine there is a **second** authorization layer: engine authorization
(`cadenzaflow.bpm.authorization.enabled`, on by default) decides which users and
groups may see and act on which process instances and tasks. Members of the group
named by `administrator-group-name` (default `camunda-admin`) get full engine
administrator rights. That layer applies to **people in the web consoles** only: the
engine knows a user only on the webapp paths (`/app/*`, `/api/*`), so on
`/engine-rest` the endpoint roles above are the **only** gate, and a service client
needs no engine authorization or group. Providers, sign-in paths and worked examples:
[docs/identity-and-access.md](docs/identity-and-access.md).

### 3.4 Role names are configurable

`reader`/`writer`/`admin` are the shipped defaults, not a requirement. Deployments
map them onto whatever their provider issues — see
[§8.5](#85-overriding-endpoint-roles).

### 3.5 A deployment that sets any profile owns `opentmf.security`

**Since 1.3.0.** Everything in §3.3 is a *standalone default*, not a contract. The
whole `opentmf.security` block — the issuer, `user-claim`, and both the main-port and
management ACLs — plus the role-bearing actuator settings, are published only under a
`standalone` profile, activated by `spring.profiles.default: standalone` in
`application.yml`.

| How you run it | What this image contributes to `opentmf.security` |
|---|---|
| `docker run` with no profile set | the standalone defaults of §3.3 |
| any `SPRING_PROFILES_ACTIVE` value at all | **nothing** |

`spring.profiles.default` applies *only* when no profile is active, so the switch
needs no cooperation: a deployment that activates a profile — as every platform
deployment does — stops activating `standalone` automatically, without having to know
this file exists.

**If you activate a profile you must supply your own security block.** With neither
`opentmf.security.jwk-set-uri` nor `opentmf.security.issuers` set, openid-rbac-security
**refuses to start**. That is deliberate: the alternative to failing closed is serving
unauthenticated.

> ⚠ **It fails at boot, not at render time.** A pipeline that lints and templates your
> manifests cannot see a missing property that only the application validates. Bring up
> one instance and watch it become ready before believing a green pipeline.

#### Why this exists, and the trap it removes

Before 1.3.0 this file was imported unconditionally, so a deployment that mounted **no**
security block inherited this image's — in role names meaningless to it, and with no
signal that it had happened. On the DNMS platform chart that meant `/actuator`,
`/actuator/metrics` and `/actuator/loggers` answering **200 anonymously** on the
management port, while the deployment believed its own platform defaults applied.

It is worth being precise about the mechanism, because the first analysis of it was
wrong. Across property sources Spring binds a list from the **highest-precedence source
that defines it**: maps merge per key, **lists replace**. So a deployment that wrote its
own whitelist always did override this one, entry for entry — there was never a hybrid
list stitched together by index. The danger was the quieter one: writing nothing and
being governed by an ACL you did not author. Removing the image as an author fixes that
without asking every consumer to remember.

#### What to set when you take ownership

At minimum, an issuer and the ACLs you want. A deployment mounting an
`application-<profile>.yaml` typically supplies:

```yaml
opentmf:
  security:
    issuers:
      - issuer-uri: https://idp.example/realms/yours
        authorities-claim: your_roles
    user-claim: sub
    whitelist:                         # main port - unlisted paths are DENIED
      - /error
      - /engine-rest/external-task/**  # external-task workers dial this anonymously
      - /engine-rest/extensions/openapi.yaml  # the API document, if it should be anonymous
    secure-endpoints: [ ... ]          # main port, see §8.5
    management:
      whitelist:                       # unauthenticated management paths
        - /actuator/health
        - /actuator/health/**
        - /actuator/prometheus
      secure-endpoints:
        - method: POST
          path: /actuator/loggers/**
          roles: [ your-admin-role ]
```

Anything you leave out of `management.whitelist` falls back to
`opentmf.security.management.other-endpoints`, which defaults to `AUTHENTICATED` — so
omission is safe, not open. Keep `/actuator/health/**` and `/actuator/prometheus` there
or you will break probes and scraping.

> ⚠ **If you never authored `opentmf.security.whitelist`, you must now.** The gated block
> carries the MAIN-PORT whitelist as well — `/error` and `/engine-rest/external-task/**` —
> and it is the entry a deployment is least likely to have written down, because the image
> supplied it invisibly. Losing it does **not** fail closed at boot: the library starts
> normally (your `secure-endpoints` is present; only the whitelist is missing), the probes
> live on the management port so **every pod reports Ready**, and the sole symptom is that
> external-task workers get `401` on `fetchAndLock` and the whole worker pipeline stalls
> silently. Unlisted main-port paths fall back to `opentmf.security.other-endpoints`, which
> defaults to **`deny`** — unlike the management port's `AUTHENTICATED`. Measured on a
> 1.3.0 pod, 2026-09-09.

> ⚠ **Keep the whole block in ONE profile.** Replacement is not a
> classpath-versus-file rule — it holds between your own profiles too. If a `common`
> profile and a `platform` profile both define `management.whitelist`, the
> higher-precedence one replaces the other **entirely**; the two do not blend. Splitting
> a security block across two profiles therefore deletes most of it rather than merging
> it, and the usual first symptom is a pod that never goes Ready because
> `/actuator/health/readiness` started answering `401`. Measured on the DNMS chart,
> 2026-09-09.

---

## 4. Use cases

### 4.1 Web-service driven

| UC ID | Short name | Description | Rel. FR |
|---|---|---|---|
| UC-01 | DeployProcess | A client deploys BPMN/DMN resources to the engine | FR-01 |
| UC-02 | StartInstance | A client starts a process instance, optionally with variables | FR-01 |
| UC-03 | QueryEngineState | A client queries definitions, instances, tasks, variables, history | FR-01 |
| UC-04 | CompleteTask | A client completes or modifies a user task | FR-01 |
| UC-05 | RejectUnauthenticated | A call without a valid token is refused | FR-02, FR-03 |
| UC-06 | RejectUnauthorized | A call with a valid token but no sufficient role is refused | FR-03 |
| UC-07 | AcceptEitherIssuer | Tokens from either configured issuer are accepted on the same endpoints | FR-04 |
| UC-08 | InspectConfiguration | An administrator reads the effective configuration | FR-03 |
| UC-40 | ViewGroupedIncidents | An operator reads the active incidents of one root BPMN's call tree, grouped and counted without propagation double-counting | FR-13 |
| UC-41 | RetryIncidentGroup | An operator retries every incident of one reported group; the engine works through them as batches | FR-14 |
| UC-42 | BrowseIncidents | A client pages, sorts and filters individual incidents with the estate's TMF-630 paging contract | FR-15 |

### 4.2 Event / message driven

| UC ID | Short name | Description | Rel. FR |
|---|---|---|---|
| UC-10 | FetchAndLockExternalTask | A worker long-polls for external tasks and locks them | FR-05 |
| UC-11 | CompleteExternalTask | A worker reports success and passes result variables back | FR-05 |
| UC-12 | FailExternalTask | A worker reports failure; the engine applies the retry cycle | FR-05, FR-06 |
| UC-13 | LogZeroRetryIncident | An incident with no retries left is written to the log | FR-06 |

### 4.3 Workflow / process driven

| UC ID | Short name | Description | Rel. FR |
|---|---|---|---|
| UC-20 | ExecuteScriptTask | A JavaScript script task is evaluated and its context released | FR-07 |
| UC-21 | RunJobExecutor | Timers, async continuations and retries execute in the background | FR-08 |
| UC-22 | CleanHistory | Expired history is deleted inside the nightly batch window | FR-09 |

### 4.4 Browser driven

| UC ID | Short name | Description | Rel. FR |
|---|---|---|---|
| UC-30 | SsoLogin | An unauthenticated browser is redirected to the provider and returns signed in | FR-10 |
| UC-31 | ResolveUserAndGroups | The signed-in user's identity and group memberships are read from the provider | FR-11 |
| UC-32 | SsoLogout | Logging out of a UI also ends the provider session | FR-10 |

### 4.5 Out of scope / postponed

| Short name | Why |
|---|---|
| LocalUserAdministration | There is no local user store; users and groups belong to the identity provider |
| PasswordLogin | SSO only — the Entra provider has no password flow at all, and the Keycloak one is not used for form login |
| MultipleIdentityProviders | The engine mounts exactly one identity provider; only token validation is multi-issuer |
| BusinessLogicInTheEngine | Work belongs in external-task workers |
| ShippedBpmnModels | The service runs *your* processes; it ships none |

---

## 5. Requirements and validation rules

### 5.1 Functional requirements

| Req. No | Category | Requirement |
|---|---|---|
| FR-01 | Engine | The service exposes the full CadenzaFlow engine REST API under `/engine-rest`, backed by PostgreSQL, and creates or patches its own tables at startup |
| FR-02 | Security | Every application-port request carries a bearer token unless its path is whitelisted; unmatched paths are denied |
| FR-03 | Security | Access is decided per HTTP method and path against the roles in the token |
| FR-04 | Security | The service validates tokens from one issuer, or from several at once, normalizing both onto one internal role vocabulary |
| FR-05 | External tasks | Workers fetch, lock, complete and fail external tasks over REST, with long polling |
| FR-06 | Operability | An incident on a task with zero retries left is logged at WARN |
| FR-07 | Scripting | BPMN script tasks in JavaScript are evaluated, and each evaluation's polyglot context is closed afterwards |
| FR-08 | Engine | A background job executor runs timers, async continuations and retries; it can be disabled per pod |
| FR-09 | Data lifecycle | Finished instances are stamped with a removal time and deleted by a nightly batch job |
| FR-10 | Security | Web UIs authenticate through OpenID Connect; logout ends the provider session |
| FR-11 | Identity | Users and group memberships are read from the configured provider on demand, with no background synchronization |
| FR-12 | Observability | The service publishes engine and JVM metrics on the management port in Prometheus format |
| FR-13 | Operability | Active originating incidents of one root BPMN's whole call tree are reported grouped by called BPMN, activity and incident type, counting each failure once regardless of call depth |
| FR-14 | Operability | Every incident of one reported group can be retried in bulk through engine batches, and each retry request is logged with the calling principal |
| FR-15 | Operability | Individual incidents are listable with TMF-630 paging semantics — offset/limit, count and range headers, pagination links, 200/206/416, allowlisted sorting, field selection |

### 5.2 Business validation rules

| Req. No | Short name / ErrorMsg | Condition | Applies to |
|---|---|---|---|
| BVR-01 | `MissingToken` — HTTP 401 | A non-whitelisted application-port request arrives with no bearer token | UC-05 |
| BVR-02 | `InvalidTokenSignature` — HTTP 401 | The token's signature does not verify against the issuer's keys | UC-05 |
| BVR-03 | `UnknownIssuer` — HTTP 401 | In multi-issuer mode, the token's `iss` matches no configured issuer | UC-05, UC-07 |
| BVR-04 | `WrongAudience` — HTTP 401 | An issuer declares expected audiences and the token's `aud` is not among them | UC-05, UC-07 |
| BVR-05 | `ExpiredToken` — HTTP 401 | The token's `exp` has passed | UC-05 |
| BVR-06 | `InsufficientRole` — HTTP 403 | The token is valid but carries none of the roles required for that method and path | UC-06 |
| BVR-07 | `UnmatchedPath` — HTTP 403 | The application-port path matches no whitelist and no rule | UC-05 |
| BVR-08 | `EngineAuthorizationDenied` — HTTP 403 | Endpoint roles pass, but the engine's own authorization refuses the resource | UC-02, UC-03, UC-04 |
| BVR-09 | `AmbiguousTrustConfiguration` — boot failure | Both a single issuer and an issuer list are configured, or an issuer is declared twice | deployment |
| BVR-10 | `UnknownUser` — HTTP 401 at login | The signed-in principal cannot be resolved in the identity provider directory | UC-30, UC-31 |

### 5.3 Out of scope

| Short name | Why |
|---|---|
| `RateLimit` | Throttling belongs to the ingress/gateway layer |
| `PayloadSchemaValidation` | Process variables are opaque to the engine; validation belongs to the workers |

---

## 6. Processing logic

### 6.1 UC-05 / UC-07 — a REST call is authorized

| | |
|---|---|
| **UC ID / Name** | UC-05 RejectUnauthenticated, UC-07 AcceptEitherIssuer |
| **Actors** | API client (worker service, integration, operator script) |
| **Pre-conditions (GIVEN)** | The service is running; at least one issuer is configured; the client holds a bearer token |
| **Trigger (WHEN)** | The client calls any `/engine-rest/**` path |
| **Main flow (THEN)** | The path is checked against the whitelist. If whitelisted, the call proceeds unauthenticated. Otherwise the token is required, its `iss` selects the issuer, the signature is verified against that issuer's keys, `aud` is checked when the issuer declares expected audiences, and the roles claim is read using that issuer's claim mapping. The method and path then select the required role set, and the call proceeds only if the caller holds one of them. Inside the engine, engine authorization is applied to the resource itself. |
| **Post-conditions** | 2xx with the engine's response, or 401 (BVR-01…05), or 403 (BVR-06…08) |
| **Notes** | Both issuers normalize onto one role vocabulary — the rules are written once, never per provider |

```mermaid
sequenceDiagram
    autonumber
    participant C as API client
    participant S as opentmf-cadenzaflow
    participant K as Keycloak (JWKS)
    participant E as Entra ID (JWKS)
    participant DB as PostgreSQL

    C->>S: GET /engine-rest/... + Bearer token
    alt path is whitelisted
        S-->>C: proceeds without a token
    else token required
        S->>S: read `iss` from the token
        alt iss = Keycloak
            S->>K: fetch signing keys (cached)
        else iss = Entra ID
            S->>E: fetch signing keys (cached)
        end
        S->>S: verify signature, exp and aud, then map the roles claim
        alt no or wrong role
            S-->>C: 401 / 403
        else authorized
            S->>DB: query engine state
            DB-->>S: rows
            S-->>C: 200 + JSON
        end
    end
```

### 6.2 UC-30 / UC-31 — a person signs in to Cockpit

| | |
|---|---|
| **UC ID / Name** | UC-30 SsoLogin, UC-31 ResolveUserAndGroups |
| **Actors** | Operator (browser), identity provider, Microsoft Graph or Keycloak Admin API |
| **Pre-conditions (GIVEN)** | The web UIs are enabled; an OIDC client registration exists; the identity-provider plugin has credentials with directory read permission |
| **Trigger (WHEN)** | The operator opens `/cadenzaflow/v1/app/cockpit` without a session |
| **Main flow (THEN)** | The browser is redirected to the provider's authorization endpoint. After signing in it returns with a code, which the service exchanges for tokens. The principal is taken from the configured user claim. The identity provider plugin then resolves that principal to a directory user and reads its group memberships, which become the engine's groups for this session; membership of the administrator group grants engine administrator rights. Cockpit opens. |
| **Post-conditions** | An authenticated session; the operator sees exactly the instances engine authorization permits |
| **Notes** | No local user is created. Logout (UC-32) ends the provider session too |

```mermaid
sequenceDiagram
    autonumber
    participant B as Browser
    participant S as opentmf-cadenzaflow
    participant P as Identity provider
    participant D as Directory API

    B->>S: GET /app/cockpit (no session)
    S-->>B: 302 to the provider's authorize endpoint
    B->>P: sign in
    P-->>B: 302 back with an authorization code
    B->>S: /login/oauth2/code/oidc?code=...
    S->>P: exchange the code for tokens
    P-->>S: id_token + access_token
    S->>S: principal = the configured user claim
    S->>D: look up the user, then its groups
    D-->>S: user + group memberships
    S-->>B: session established, Cockpit loads
```

### 6.3 UC-10 … UC-13 — a worker runs an external task

| | |
|---|---|
| **UC ID / Name** | UC-10 FetchAndLockExternalTask, UC-11 CompleteExternalTask, UC-12 FailExternalTask |
| **Actors** | External-task worker service |
| **Pre-conditions (GIVEN)** | A deployed process reaches an external service task with a topic the worker subscribes to |
| **Trigger (WHEN)** | The worker posts `fetchAndLock` with its topics, a lock duration and an async-response timeout |
| **Main flow (THEN)** | The request parks until work appears or the timeout expires. Returned tasks are locked to that worker for the lock duration. The worker does the work and either completes the task with result variables — the instance moves on — or reports a failure with a retry count and timeout, and the engine reschedules. When retries reach zero an incident is raised, and the service logs it at WARN. |
| **Post-conditions** | The instance advanced, or a retry is pending, or an incident exists |
| **Notes** | Long polling means idle workers cost one parked connection, not a request loop |

```mermaid
sequenceDiagram
    autonumber
    participant W as Worker
    participant S as opentmf-cadenzaflow
    participant DB as PostgreSQL

    W->>S: POST /engine-rest/external-task/fetchAndLock (long poll)
    S->>DB: claim matching tasks, set lock owner + expiry
    DB-->>S: locked tasks (or none until the timeout)
    S-->>W: tasks + variables
    W->>W: do the work
    alt success
        W->>S: POST .../{id}/complete + result variables
        S->>DB: store variables, advance the instance
    else failure
        W->>S: POST .../{id}/failure (retries, retryTimeout)
        S->>DB: decrement retries, reschedule
        opt retries reached 0
            S->>S: raise an incident and log it at WARN
        end
    end
```

### 6.4 UC-22 — history cleanup

| | |
|---|---|
| **UC ID / Name** | UC-22 CleanHistory |
| **Actors** | The engine's job executor (no human) |
| **Pre-conditions (GIVEN)** | A batch window is configured and at least one pod runs the job executor |
| **Trigger (WHEN)** | The clock enters the batch window (default 01:00–05:00 UTC) |
| **Main flow (THEN)** | The cleanup job deletes, in batches, every history entity whose removal time has passed. Removal time is stamped when an instance ends: end time plus the TTL of its process definition, or the global default when the definition declares none. Batch-operation history has its own TTL. Jobs are acquired through the shared database, so pods never duplicate work and the parallelism setting is cluster-wide. |
| **Post-conditions** | Expired `ACT_HI_*` rows are gone; the job is rescheduled |
| **Notes** | Instances that finished *before* a TTL existed carry no removal time and are never cleaned — see §9.4 |

### 6.5 Common — startup trust validation

| | |
|---|---|
| **UC ID / Name** | Common: validate the trust configuration |
| **Pre-conditions (GIVEN)** | The service is starting |
| **Trigger (WHEN)** | Security configuration is bound |
| **Main flow (THEN)** | Exactly one of "a single issuer" or "a list of issuers" must be configured, issuers must be unique, and each issuer must have signing keys. Anything else fails the boot with a message naming the problem. |
| **Post-conditions** | The service either serves with a well-defined trust set, or does not start (BVR-09) |
| **Notes** | Deliberate: a service that silently trusts the wrong issuer is worse than one that will not start |

### 6.6 UC-40 / UC-41 — grouped incidents are reported and retried

| | |
|---|---|
| **UC ID / Name** | UC-40 ViewGroupedIncidents / UC-41 RetryIncidentGroup |
| **Pre-conditions (GIVEN)** | Instances of one root BPMN — possibly calling other BPMNs through call activities, any depth — carry active incidents |
| **Trigger (WHEN)** | `GET /engine-rest/extensions/incident/groups?rootProcessDefinitionKey=…`; then `POST /engine-rest/extensions/incident/retry` with a group's `selector` plus `retries` |
| **Main flow (THEN)** | The report joins each incident to its process instance and that instance's **root** (`ACT_RU_EXECUTION.ROOT_PROC_INST_ID_`), so one indexed join covers the whole call tree with no BPMN parsing. The engine copies every incident into each ancestor instance; the report keeps only originating rows (`ID_ = ROOT_CAUSE_INCIDENT_ID_`), so a failure counts once regardless of call depth. Grouping runs in the database per definition **version**; the service merges versions per definition key and attaches names from the newest model. The retry re-runs the same join for the selector, collects the job / external-task ids, and hands them to the engine's set-retries batch API in chunks — setting retries above zero is also what resolves the incidents and their copies. One INFO line records the principal, selector, count and batch ids. |
| **Post-conditions** | Report: groups with counts, sorted worst-first. Retry: engine batches exist and execute on job-executor pods; poll them via `GET /engine-rest/batch/{id}` |
| **Notes** | This is what the stock statistics endpoint cannot do: it sees one definition version, counts propagated copies per tree level, and cannot scope to one root's tree. Only originating incidents carry a retryable id — the copies have none, which is why the originating filter is correctness, not cosmetics |

---

## 7. Data

The service owns no tables of its own. It operates the engine's schema, which the
engine creates at startup from its own DDL scripts — **49 tables**, all of them the
upstream platform's contract rather than this component's design surface.

| | |
|---|---|
| Database | PostgreSQL |
| Schema | `cadenzaflow` — stated once via `CADENZAFLOW_SCHEMA` and reached through the JDBC URL's `currentSchema`; boot refuses a mismatch between the two |
| Table prefix | derived from the same stated name (`cadenzaflow.` — the engine insists on `schema + '.'`); table names keep their stock `ACT_` spellings |
| Created by | the engine, when `CADENZAFLOW_BPM_DATABASE_SCHEMA_UPDATE=true` |

**Every column of every table is catalogued in
[docs/database-schema.md](docs/database-schema.md)** — one specification table per
database table, with types verbatim from the DDL, primary keys, nullability, the few
real foreign keys, defaults, unique constraints and indexes. This section is the map;
that file is the territory.

Upstream has its own
[database schema page](https://docs.cadenzaflow.org/manual/latest/user-guide/process-engine/database/database-schema/),
worth reading for context — but it describes eight of the forty-nine tables in prose and
publishes the rest only as diagrams generated from the *MySQL* schema. There is no
official per-column reference for any of the forks, which is why ours is derived
directly from the engine's PostgreSQL DDL.

> ### ⚠ The schema is the engine's private storage, not an API
>
> **These tables belong to CadenzaFlow and can change in any engine release.** Upstream
> states it directly — *"The database is not part of the public API. The database schema
> may change for MINOR and MAJOR version updates"*
> ([manual](https://docs.cadenzaflow.org/manual/latest/user-guide/process-engine/database/database-schema/)).
> The [public API](https://docs.cadenzaflow.org/manual/latest/introduction/public-api/) is
> defined as the engine's non-`impl` Java packages plus the REST API's HTTP interface, and
> compatibility is promised for those alone. Only patch releases leave the schema alone.
> Neither this service nor OpenTMF controls its shape.
>
> So: **never write to an `ACT_*` table**, do not add your own tables, foreign keys or
> triggers inside the `cadenzaflow` schema, and do not point a report or ETL job at them
> and expect it to survive an upgrade. The engine version-checks rows through `REV_`, so
> an outside `UPDATE` corrupts state that looks fine until an unrelated
> `OptimisticLockingException` appears somewhere else entirely.
>
> The supported ways in are the **engine REST API**, its **history endpoints**, and
> **Cockpit**. What this documentation is genuinely for is understanding and
> troubleshooting a running system — sizing a database, reading an incident, knowing
> what history cleanup deletes. That use is stable; integration is not.

The diagrams below show how the tables relate. Read the relationships as *logical*
ones: the engine maintains most of them itself and only a minority are declared as
database foreign keys, which is deliberate — history has to survive the deletion of
the runtime rows it describes, so **no `ACT_HI_*` table declares a single foreign
key**.

### 7.1 What the five groups are

| Prefix | Tables | What lives there | Lifecycle |
|---|---:|---|---|
| `ACT_GE_*` | 3 | General: the binary store, engine properties, schema log | Written at deploy time and on every large variable |
| `ACT_RE_*` | 6 | Repository: deployed BPMN, DMN, CMMN and form definitions | Appended on deploy, removed only by deleting a deployment |
| `ACT_RU_*` | 16 | Runtime: live, mutable state | Rows exist only while work is in flight — they are **deleted** when an instance ends |
| `ACT_HI_*` | 18 | History: the audit trail | Written as work happens, deleted by TTL-driven history cleanup (§9.4) |
| `ACT_ID_*` | 6 | Identity: engine-local users, groups, tenants | Created but effectively **unused here** — see the note in 7.5 |

> **Why CMMN and DMN tables exist even if you never use them.** The engine creates a
> sub-schema whenever its feature flag is on, and CMMN (`isCmmnEnabled`) and DMN
> (`isDmnEnabled`) both default to on. This deployment does not disable either, so the
> case and decision tables are created regardless of whether any CMMN or DMN model is
> ever deployed. Empty tables cost nothing but they are not evidence of use.

### 7.2 Deployments and definitions — `ACT_RE_*` and `ACT_GE_*`

One deployment carries many definitions, and the model files themselves live as blobs
in `ACT_GE_BYTEARRAY`. `ACT_GE_BYTEARRAY` is also where large variable values go,
which is why it appears again in the runtime diagram.

```mermaid
erDiagram
    ACT_RE_DEPLOYMENT       ||--o{ ACT_RE_PROCDEF          : "declares"
    ACT_RE_DEPLOYMENT       ||--o{ ACT_RE_DECISION_DEF     : "declares"
    ACT_RE_DEPLOYMENT       ||--o{ ACT_RE_DECISION_REQ_DEF : "declares"
    ACT_RE_DEPLOYMENT       ||--o{ ACT_RE_CASE_DEF         : "declares"
    ACT_RE_DEPLOYMENT       ||--o{ ACT_RE_CAMFORMDEF       : "declares"
    ACT_RE_DEPLOYMENT       ||--o{ ACT_GE_BYTEARRAY        : "stores model files as"
    ACT_RE_DECISION_REQ_DEF ||--o{ ACT_RE_DECISION_DEF     : "groups"

    ACT_RE_DEPLOYMENT {
        varchar64 ID_ PK
        varchar255 NAME_
        timestamp DEPLOY_TIME_
        varchar255 SOURCE_
        varchar64 TENANT_ID_
    }
    ACT_RE_PROCDEF {
        varchar64 ID_ PK
        varchar255 KEY_
        varchar255 NAME_
        integer VERSION_
        varchar64 DEPLOYMENT_ID_
        varchar4000 RESOURCE_NAME_
        integer SUSPENSION_STATE_
        integer HISTORY_TTL_
        varchar64 VERSION_TAG_
        varchar64 TENANT_ID_
    }
    ACT_RE_DECISION_DEF {
        varchar64 ID_ PK
        varchar255 KEY_
        varchar255 NAME_
        integer VERSION_
        varchar64 DEPLOYMENT_ID_
        varchar64 DEC_REQ_ID_ FK
        integer HISTORY_TTL_
        varchar64 TENANT_ID_
    }
    ACT_RE_DECISION_REQ_DEF {
        varchar64 ID_ PK
        varchar255 KEY_
        varchar255 NAME_
        integer VERSION_
        varchar64 DEPLOYMENT_ID_
        varchar4000 RESOURCE_NAME_
        varchar64 TENANT_ID_
    }
    ACT_RE_CASE_DEF {
        varchar64 ID_ PK
        varchar255 KEY_
        varchar255 NAME_
        integer VERSION_
        varchar64 DEPLOYMENT_ID_
        integer HISTORY_TTL_
        varchar64 TENANT_ID_
    }
    ACT_RE_CAMFORMDEF {
        varchar64 ID_ PK
        integer REV_
        varchar255 KEY_
        integer VERSION_
        varchar64 DEPLOYMENT_ID_
        varchar4000 RESOURCE_NAME_
        varchar64 TENANT_ID_
    }
    ACT_GE_BYTEARRAY {
        varchar64 ID_ PK
        varchar255 NAME_
        bytea BYTES_
        varchar64 DEPLOYMENT_ID_ FK
        integer TYPE_
        timestamp CREATE_TIME_
        varchar64 ROOT_PROC_INST_ID_
        timestamp REMOVAL_TIME_
    }
    ACT_GE_PROPERTY {
        varchar64 NAME_ PK
        varchar300 VALUE_
        integer REV_
    }
    ACT_GE_SCHEMA_LOG {
        varchar64 ID_ PK
        timestamp TIMESTAMP_
        varchar255 VERSION_
    }
```

### 7.3 Live state — `ACT_RU_*`

`ACT_RU_EXECUTION` is the centre of the runtime: one row per process instance plus one
per concurrent path inside it, which is why it points at itself. Everything an operator
troubleshoots hangs off it.

**These rows are transient.** When an instance completes, its execution, task, variable,
job and external-task rows are deleted outright — the record of what happened survives
only in `ACT_HI_*`. An `ACT_RU_*` table that keeps growing is a sign of instances that
never finish, not of history accumulating.

```mermaid
erDiagram
    ACT_RE_PROCDEF        ||--o{ ACT_RU_EXECUTION        : "instantiated as"
    ACT_RU_EXECUTION      ||--o{ ACT_RU_EXECUTION        : "parent of"
    ACT_RU_EXECUTION      ||--o{ ACT_RU_TASK             : "has open"
    ACT_RU_EXECUTION      ||--o{ ACT_RU_VARIABLE         : "holds"
    ACT_RU_EXECUTION      ||--o{ ACT_RU_JOB              : "schedules"
    ACT_RU_EXECUTION      ||--o{ ACT_RU_EXT_TASK         : "offers as external"
    ACT_RU_EXECUTION      ||--o{ ACT_RU_INCIDENT         : "raises"
    ACT_RU_EXECUTION      ||--o{ ACT_RU_EVENT_SUBSCR     : "waits on"
    ACT_RU_TASK           ||--o{ ACT_RU_IDENTITYLINK     : "assigned through"
    ACT_RU_JOBDEF         ||--o{ ACT_RU_JOB              : "defines"
    ACT_RU_BATCH          ||--o{ ACT_RU_JOB              : "fans out into"
    ACT_RU_VARIABLE       }o--|| ACT_GE_BYTEARRAY        : "spills large values into"
    ACT_RU_CASE_EXECUTION ||--o{ ACT_RU_CASE_SENTRY_PART : "gates with"

    ACT_RU_EXECUTION {
        varchar64 ID_ PK
        varchar64 PROC_INST_ID_ FK
        varchar64 PARENT_ID_ FK
        varchar64 PROC_DEF_ID_ FK
        varchar255 BUSINESS_KEY_
        varchar255 ACT_ID_
        boolean IS_ACTIVE_
        integer SUSPENSION_STATE_
        varchar64 TENANT_ID_
    }
    ACT_RU_TASK {
        varchar64 ID_ PK
        varchar64 EXECUTION_ID_ FK
        varchar64 PROC_INST_ID_ FK
        varchar255 NAME_
        varchar255 ASSIGNEE_
        integer PRIORITY_
        timestamp DUE_DATE_
        timestamp CREATE_TIME_
        varchar64 TASK_STATE_
    }
    ACT_RU_VARIABLE {
        varchar64 ID_ PK
        varchar255 NAME_
        varchar255 TYPE_
        varchar64 EXECUTION_ID_ FK
        varchar64 TASK_ID_
        varchar64 BYTEARRAY_ID_ FK
        varchar4000 TEXT_
        bigint LONG_
        varchar64 VAR_SCOPE_
    }
    ACT_RU_JOB {
        varchar64 ID_ PK
        varchar255 TYPE_
        varchar64 EXECUTION_ID_
        varchar64 JOB_DEF_ID_
        varchar64 BATCH_ID_
        integer RETRIES_
        timestamp DUEDATE_
        varchar255 HANDLER_TYPE_
        bigint PRIORITY_
        varchar4000 EXCEPTION_MSG_
    }
    ACT_RU_JOBDEF {
        varchar64 ID_ PK
        varchar64 PROC_DEF_ID_
        varchar255 ACT_ID_
        varchar255 JOB_TYPE_
        bigint JOB_PRIORITY_
        integer SUSPENSION_STATE_
    }
    ACT_RU_EXT_TASK {
        varchar64 ID_ PK
        varchar255 TOPIC_NAME_
        varchar255 WORKER_ID_
        timestamp LOCK_EXP_TIME_
        integer RETRIES_
        bigint PRIORITY_
        varchar64 EXECUTION_ID_ FK
        varchar4000 ERROR_MSG_
        varchar64 ERROR_DETAILS_ID_ FK
    }
    ACT_RU_INCIDENT {
        varchar64 ID_ PK
        varchar255 INCIDENT_TYPE_
        varchar4000 INCIDENT_MSG_
        timestamp INCIDENT_TIMESTAMP_
        varchar64 EXECUTION_ID_ FK
        varchar255 ACTIVITY_ID_
        varchar64 CAUSE_INCIDENT_ID_ FK
        varchar64 JOB_DEF_ID_ FK
    }
    ACT_RU_EVENT_SUBSCR {
        varchar64 ID_ PK
        varchar255 EVENT_TYPE_
        varchar255 EVENT_NAME_
        varchar64 EXECUTION_ID_ FK
        varchar64 PROC_INST_ID_
        varchar255 ACTIVITY_ID_
        timestamp CREATED_
    }
    ACT_RU_IDENTITYLINK {
        varchar64 ID_ PK
        integer REV_
        varchar255 GROUP_ID_
        varchar255 TYPE_
        varchar255 USER_ID_
        varchar64 TASK_ID_ FK
        varchar64 PROC_DEF_ID_ FK
        varchar64 TENANT_ID_
    }
    ACT_RU_BATCH {
        varchar64 ID_ PK
        varchar255 TYPE_
        integer TOTAL_JOBS_
        integer JOBS_CREATED_
        varchar64 SEED_JOB_DEF_ID_ FK
        varchar64 BATCH_JOB_DEF_ID_ FK
        integer SUSPENSION_STATE_
        timestamp START_TIME_
    }
    ACT_RU_AUTHORIZATION {
        varchar64 ID_ PK
        integer TYPE_
        varchar255 USER_ID_
        varchar255 GROUP_ID_
        integer RESOURCE_TYPE_
        varchar255 RESOURCE_ID_
        integer PERMS_
    }
    ACT_RU_METER_LOG {
        varchar64 ID_ PK
        varchar64 NAME_
        varchar255 REPORTER_
        bigint VALUE_
        timestamp TIMESTAMP_
        bigint MILLISECONDS_
    }
    ACT_RU_TASK_METER_LOG {
        varchar64 ID_ PK
        bigint ASSIGNEE_HASH_
        timestamp TIMESTAMP_
    }
    ACT_RU_FILTER {
        varchar64 ID_ PK
        integer REV_
        varchar255 RESOURCE_TYPE_
        varchar255 NAME_
        varchar255 OWNER_
        text QUERY_
        text PROPERTIES_
    }
    ACT_RU_CASE_EXECUTION {
        varchar64 ID_ PK
        varchar64 CASE_INST_ID_ FK
        varchar64 CASE_DEF_ID_ FK
        varchar64 PARENT_ID_ FK
        varchar255 ACT_ID_
        integer CURRENT_STATE_
        varchar255 BUSINESS_KEY_
    }
    ACT_RU_CASE_SENTRY_PART {
        varchar64 ID_ PK
        varchar64 CASE_INST_ID_ FK
        varchar64 CASE_EXEC_ID_ FK
        varchar255 SENTRY_ID_
        varchar255 TYPE_
        boolean SATISFIED_
    }
```

Two runtime tables are not process state at all and are easy to misread:

- **`ACT_RU_METER_LOG`** is the engine's own metrics store. The counters behind
  `cadenzaflow.engine.*` in §9.1 are sums over this table, one per engine host name,
  which is why those meters are cumulative. A pod that comes back under a new host name
  (a new pod address) starts its counters again from zero, a reset Prometheus handles.
- **`ACT_RU_AUTHORIZATION`** holds engine-level permissions (§3.3's second layer). It
  is joined into queries only when a request carries an engine authentication — which
  worker traffic on the whitelisted external-task path does not.

### 7.4 History — `ACT_HI_*`

The audit trail, and the only place a finished instance still exists. This is also the
group that grows without bound if cleanup is not working, so it is the one to watch.

**`REMOVAL_TIME_` is what cleanup deletes on.** A `NULL` there means the row will never
be cleaned — that is exactly what §9.4's backfill call exists to repair.

```mermaid
erDiagram
    ACT_HI_PROCINST ||--o{ ACT_HI_ACTINST      : "activity history"
    ACT_HI_PROCINST ||--o{ ACT_HI_TASKINST     : "task history"
    ACT_HI_PROCINST ||--o{ ACT_HI_VARINST      : "variable history"
    ACT_HI_PROCINST ||--o{ ACT_HI_DETAIL       : "each variable update"
    ACT_HI_PROCINST ||--o{ ACT_HI_INCIDENT     : "incident history"
    ACT_HI_PROCINST ||--o{ ACT_HI_JOB_LOG      : "job attempts"
    ACT_HI_PROCINST ||--o{ ACT_HI_EXT_TASK_LOG : "external-task attempts"
    ACT_HI_TASKINST ||--o{ ACT_HI_IDENTITYLINK : "who it was assigned to"
    ACT_HI_TASKINST ||--o{ ACT_HI_COMMENT      : "comments"
    ACT_HI_TASKINST ||--o{ ACT_HI_ATTACHMENT   : "attachments"
    ACT_HI_DECINST  ||--o{ ACT_HI_DEC_IN       : "decision inputs"
    ACT_HI_DECINST  ||--o{ ACT_HI_DEC_OUT      : "decision outputs"
    ACT_HI_CASEINST ||--o{ ACT_HI_CASEACTINST  : "case activity history"

    ACT_HI_PROCINST {
        varchar64 ID_ PK
        varchar64 PROC_INST_ID_
        varchar255 BUSINESS_KEY_
        varchar255 PROC_DEF_KEY_
        timestamp START_TIME_
        timestamp END_TIME_
        bigint DURATION_
        varchar255 STATE_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_ACTINST {
        varchar64 ID_ PK
        varchar64 PROC_INST_ID_
        varchar255 ACT_ID_
        varchar255 ACT_NAME_
        varchar255 ACT_TYPE_
        varchar255 ASSIGNEE_
        timestamp START_TIME_
        timestamp END_TIME_
        bigint DURATION_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_TASKINST {
        varchar64 ID_ PK
        varchar64 PROC_INST_ID_
        varchar255 TASK_DEF_KEY_
        varchar255 NAME_
        varchar255 ASSIGNEE_
        varchar255 OWNER_
        timestamp START_TIME_
        timestamp END_TIME_
        bigint DURATION_
        varchar4000 DELETE_REASON_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_VARINST {
        varchar64 ID_ PK
        varchar64 PROC_INST_ID_
        varchar255 NAME_
        varchar100 VAR_TYPE_
        varchar4000 TEXT_
        bigint LONG_
        varchar64 BYTEARRAY_ID_
        varchar20 STATE_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_DETAIL {
        varchar64 ID_ PK
        varchar255 TYPE_
        varchar64 PROC_INST_ID_
        varchar64 VAR_INST_ID_
        varchar255 NAME_
        varchar64 VAR_TYPE_
        timestamp TIME_
        boolean INITIAL_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_INCIDENT {
        varchar64 ID_ PK
        varchar64 PROC_INST_ID_
        varchar255 INCIDENT_TYPE_
        varchar4000 INCIDENT_MSG_
        timestamp CREATE_TIME_
        timestamp END_TIME_
        integer INCIDENT_STATE_
        varchar4000 ANNOTATION_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_JOB_LOG {
        varchar64 ID_ PK
        timestamp TIMESTAMP_
        varchar64 JOB_ID_
        integer JOB_STATE_
        integer JOB_RETRIES_
        varchar4000 JOB_EXCEPTION_MSG_
        varchar64 PROCESS_INSTANCE_ID_
        varchar255 HOSTNAME_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_EXT_TASK_LOG {
        varchar64 ID_ PK
        timestamp TIMESTAMP_
        varchar64 EXT_TASK_ID_
        varchar255 TOPIC_NAME_
        varchar255 WORKER_ID_
        integer RETRIES_
        integer STATE_
        varchar4000 ERROR_MSG_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_IDENTITYLINK {
        varchar64 ID_ PK
        timestamp TIMESTAMP_
        varchar255 TYPE_
        varchar255 USER_ID_
        varchar255 GROUP_ID_
        varchar64 TASK_ID_
        varchar64 OPERATION_TYPE_
        varchar64 ASSIGNER_ID_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_COMMENT {
        varchar64 ID_ PK
        varchar255 TYPE_
        timestamp TIME_
        varchar255 USER_ID_
        varchar64 TASK_ID_
        varchar64 PROC_INST_ID_
        varchar255 ACTION_
        varchar4000 MESSAGE_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_ATTACHMENT {
        varchar64 ID_ PK
        varchar255 USER_ID_
        varchar255 NAME_
        varchar255 TYPE_
        varchar64 TASK_ID_
        varchar64 PROC_INST_ID_
        varchar4000 URL_
        varchar64 CONTENT_ID_
        timestamp CREATE_TIME_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_OP_LOG {
        varchar64 ID_ PK
        varchar255 USER_ID_
        timestamp TIMESTAMP_
        varchar64 OPERATION_TYPE_
        varchar30 ENTITY_TYPE_
        varchar64 PROPERTY_
        varchar4000 ORG_VALUE_
        varchar4000 NEW_VALUE_
        varchar64 CATEGORY_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_BATCH {
        varchar64 ID_ PK
        varchar255 TYPE_
        integer TOTAL_JOBS_
        varchar255 CREATE_USER_ID_
        timestamp START_TIME_
        timestamp END_TIME_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_DECINST {
        varchar64 ID_ PK
        varchar255 DEC_DEF_KEY_
        varchar255 DEC_DEF_NAME_
        varchar64 PROC_INST_ID_
        varchar255 ACT_ID_
        timestamp EVAL_TIME_
        doubleprecision COLLECT_VALUE_
        varchar64 ROOT_DEC_INST_ID_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_DEC_IN {
        varchar64 ID_ PK
        varchar64 DEC_INST_ID_
        varchar64 CLAUSE_ID_
        varchar255 CLAUSE_NAME_
        varchar100 VAR_TYPE_
        varchar4000 TEXT_
        timestamp CREATE_TIME_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_DEC_OUT {
        varchar64 ID_ PK
        varchar64 DEC_INST_ID_
        varchar64 CLAUSE_ID_
        varchar255 VAR_NAME_
        varchar100 VAR_TYPE_
        varchar64 RULE_ID_
        integer RULE_ORDER_
        varchar4000 TEXT_
        timestamp REMOVAL_TIME_
    }
    ACT_HI_CASEINST {
        varchar64 ID_ PK
        varchar64 CASE_INST_ID_
        varchar255 BUSINESS_KEY_
        varchar64 CASE_DEF_ID_
        timestamp CREATE_TIME_
        timestamp CLOSE_TIME_
        bigint DURATION_
        integer STATE_
    }
    ACT_HI_CASEACTINST {
        varchar64 ID_ PK
        varchar64 CASE_INST_ID_
        varchar255 CASE_ACT_ID_
        varchar255 CASE_ACT_NAME_
        varchar255 CASE_ACT_TYPE_
        timestamp CREATE_TIME_
        timestamp END_TIME_
        bigint DURATION_
        integer STATE_
    }
```

`ACT_HI_OP_LOG` (who changed what through Cockpit or the API) and `ACT_HI_BATCH`
(batch operations) belong to this group too, but hang off users and batches rather
than a process instance.

### 7.5 Identity — `ACT_ID_*`

```mermaid
erDiagram
    ACT_ID_USER   ||--o{ ACT_ID_MEMBERSHIP    : "belongs to groups via"
    ACT_ID_GROUP  ||--o{ ACT_ID_MEMBERSHIP    : "has members via"
    ACT_ID_USER   ||--o{ ACT_ID_INFO          : "account details"
    ACT_ID_TENANT ||--o{ ACT_ID_TENANT_MEMBER : "scopes"
    ACT_ID_USER   ||--o{ ACT_ID_TENANT_MEMBER : "member of tenant via"
    ACT_ID_GROUP  ||--o{ ACT_ID_TENANT_MEMBER : "member of tenant via"

    ACT_ID_USER {
        varchar64 ID_ PK
        integer REV_
        varchar255 FIRST_
        varchar255 LAST_
        varchar255 EMAIL_
        varchar255 PWD_
        varchar255 SALT_
        timestamp LOCK_EXP_TIME_
        integer ATTEMPTS_
        varchar64 PICTURE_ID_
    }
    ACT_ID_GROUP {
        varchar64 ID_ PK
        integer REV_
        varchar255 NAME_
        varchar255 TYPE_
    }
    ACT_ID_MEMBERSHIP {
        varchar64 USER_ID_ PK
        varchar64 GROUP_ID_ PK
    }
    ACT_ID_INFO {
        varchar64 ID_ PK
        integer REV_
        varchar64 USER_ID_
        varchar64 TYPE_
        varchar255 KEY_
        varchar255 VALUE_
        bytea PASSWORD_
        varchar255 PARENT_ID_
    }
    ACT_ID_TENANT {
        varchar64 ID_ PK
        integer REV_
        varchar255 NAME_
    }
    ACT_ID_TENANT_MEMBER {
        varchar64 ID_ PK
        varchar64 TENANT_ID_ FK
        varchar64 USER_ID_ FK
        varchar64 GROUP_ID_ FK
    }
```

> **These tables are created but stay empty in a normal deployment.** They are populated
> only by the engine's *built-in* database identity service. This service always runs a
> plugin instead — Keycloak or Entra ID (§3) — and upstream describes such a plugin as one
> that "replaces the default database identity service", so nothing is written here. The
> tables are still created because the engine's `dbIdentityUsed` flag defaults to on and
> the plugin does not turn it off. (Upstream does not state the "created but empty"
> consequence outright; that part is our observation.) Do not treat them as a user store,
> and do not seed them.
>
> **Do not over-generalise it, though.** `ACT_RU_AUTHORIZATION` is *not* an `ACT_ID_*`
> table: engine authorizations are stored in the database whatever the identity provider
> is, because they are grants over engine resources rather than directory data.

### 7.6 Schema management, and why not Liquibase

`schema-update: true` **creates missing tables. It does not migrate existing ones** —
the engine issues no `ALTER` and makes no version comparison on that path. A restart
after an engine upgrade will therefore not apply new DDL, and a mismatch shows up at
runtime rather than at boot. Set it to `false` to make the engine assert instead: it
then checks the recorded schema version and that every expected table is present, and
needs no DDL rights at all — the right posture when the schema is applied out of band.

**Liquibase is not a usable alternative on CadenzaFlow 1.2.2, despite the changelog
that ships inside the engine jar.** That changelog has had its baseline changeset
removed upstream, so it defines no tables: applied to an empty database it creates the
two Liquibase bookkeeping tables and then fails on the first changeset, which expects
`ACT_GE_SCHEMA_LOG` to already exist. It also stops at a `1.1.0` tag while the engine
is 1.2.2. Adopting it would mean authoring and owning a full changelog ourselves and
keeping it in lockstep with every engine bump — taking ownership of a schema that is
deliberately the upstream platform's contract, and accepting a silent schema/code
mismatch as the failure mode when the two drift.

If the goal is a runtime database user without DDL rights, the cheaper route is to
extract the engine's own `create` scripts from the engine jar
(`org/cadenzaflow/bpm/engine/db/create/activiti.postgres.create.*.sql`), apply them
from a deploy-time job, and run the service with `schema-update: false`. Same benefit,
no new dependency, and the DDL stays the engine's own rather than a copy we maintain.

To adopt an existing `opentmf-camunda7` database, point the datasource at it (e.g.
schema `camunda7`); the schema is compatible.

---

## 8. Configuration reference

Everything is set through environment variables. The tables list the keys worth
knowing; the shipped defaults live in
[application.yml](src/main/resources/application.yml),
[config-cadenzaflow.yml](src/main/resources/config-cadenzaflow.yml) and
[config-security.yml](src/main/resources/config-security.yml).

### 8.1 General

| Variable | Description | Default |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | Active Spring profiles | — |
| `LOGGING_CONFIG` | Path to your own Logback file | built-in |
| `SERVER_REQUEST_HEADER_FORWARDED_STRATEGY` | How `X-Forwarded-*` headers are honoured, so redirect URLs use the external host. Leave it unset on Kubernetes: the service then trusts those headers from `SERVER_TOMCAT_REMOTEIP_INTERNAL_PROXIES` (by default the private ranges), which must hold the Ingress controller's address. Outside Kubernetes, behind a proxy, set `web-server`. Do not use the deprecated `SERVER_FORWARD_HEADERS_STRATEGY` (`framework` takes the client address from the caller-written left end of `X-Forwarded-For`), and never set both | unset: `web-server` on Kubernetes, none elsewhere |
| `SERVER_MAX_HTTP_REQUEST_HEADER_SIZE` | Largest request header block Tomcat accepts; a larger one answers `400` before the application sees it | `32KB` |

**Why the header limit is 32KB, not Spring's 8KB.** The engine is the one component that
receives two JWTs and the load balancer's OIDC cookies in a single request. `POST
/app/login-with-token` carries the access token (`Authorization: Bearer`) and the ID token
(`X-ID-Token`). Behind an AWS ALB with OIDC authentication, the browser also sends the ALB's
`AWSELBAuthSessionCookie-0..n` shards of up to 4 KB each. That totals around 20 KB, which
8KB refused with a 400. The cost is memory: Tomcat holds a header buffer of this size for
each connection it is processing. At 200 request threads that is about 6 MB, against about
1.6 MB at 8KB. Lower it only where no such proxy sits in front.

### 8.2 Database

| Variable | Description | Default |
|---|---|---|
| `SPRING_DATASOURCE_URL` | JDBC URL. `currentSchema` is load-bearing: it is the schema every engine table lives in | `jdbc:postgresql://postgresql:5432/db?...&currentSchema=cadenzaflow` |
| `SPRING_DATASOURCE_USERNAME` | Database user | `cadenzaflow` |
| `SPRING_DATASOURCE_PASSWORD` | Database password | — |
| `CADENZAFLOW_SCHEMA` | The engine's stated schema — the one value `cadenzaflow.bpm.database.schema-name` and `table-prefix` both derive from. Must equal the URL's `currentSchema`: the boot guard refuses a mismatch before any DDL runs. State it explicitly in deployments | `cadenzaflow` |
| `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` | Connections per pod. Must stay above `CADENZAFLOW_BPM_JOB_EXECUTION_MAX_POOL_SIZE` + 1 on a pod that runs jobs; multiply by pod count against the database's `max_connections` | `30` |

To adopt an existing `opentmf-camunda7` database, point these at it (e.g. schema
`camunda7`); the schema is compatible.

### 8.3 Identity provider

Pick one with `PLUGIN_IDENTITY_PROVIDER`: `keycloak` (default), `entra` or `token`.

Keycloak:

| Variable | Description | Default |
|---|---|---|
| `PLUGIN_IDENTITY_KEYCLOAK_KEYCLOAK_ISSUER_URL` | Server-to-server realm URL | `http://keycloak.iam-dev.svc.cluster.local/realms/devtest` |
| `PLUGIN_IDENTITY_KEYCLOAK_KEYCLOAK_ADMIN_URL` | Admin REST API URL for the realm | `.../admin/realms/devtest` |
| `PLUGIN_IDENTITY_KEYCLOAK_CLIENT_ID` / `_CLIENT_SECRET` | Credentials for the directory reads | `xxx` |
| `PLUGIN_IDENTITY_KEYCLOAK_USE_EMAIL_AS_CAMUNDA_USER_ID` | Use the mail address as the engine user id | `true` |
| `PLUGIN_IDENTITY_KEYCLOAK_ADMINISTRATOR_GROUP_NAME` | Group granted engine administrator rights | `camunda-admin` |

Entra ID (Azure AD). Needs an app registration with **application** permissions
`User.Read.All` and `GroupMember.Read.All`, admin consent granted:

| Variable | Description | Default |
|---|---|---|
| `PLUGIN_IDENTITY_ENTRA_TENANT_ID` | Directory (tenant) id | — |
| `PLUGIN_IDENTITY_ENTRA_CLIENT_ID` / `_CLIENT_SECRET` | App registration credentials | — |
| `PLUGIN_IDENTITY_ENTRA_USE_EMAIL_AS_CAMUNDA_USER_ID` | Use the mail address as the engine user id | `true` |
| `PLUGIN_IDENTITY_ENTRA_FALLBACK_TO_UPN_WHEN_MAIL_EMPTY` | Fall back to the UPN for members without a mailbox | `true` |
| `PLUGIN_IDENTITY_ENTRA_USE_GROUP_DISPLAY_NAME_AS_CAMUNDA_GROUP_ID` | Group display name becomes the engine group id | `true` |
| `PLUGIN_IDENTITY_ENTRA_TRANSITIVE_GROUP_MEMBERSHIP` | Include nested group membership | `true` |
| `PLUGIN_IDENTITY_ENTRA_SECURITY_GROUPS_ONLY` | Ignore distribution and Microsoft 365 groups | `true` |
| `PLUGIN_IDENTITY_ENTRA_ADMINISTRATOR_GROUP_NAME` | Group granted engine administrator rights | `camunda-admin` |

> For a deployment where Entra ID is the **only** identity provider, everything
> below is already assembled: [`deploy/entra/`](deploy/entra/) has the from-scratch
> tenant setup, a ready-to-fill environment file and Kubernetes manifests.

Token (`PLUGIN_IDENTITY_PROVIDER=token`) — **no directory at all**. The engine's one
user is the signed-in principal of the current request, and that user's groups are the
token's authorities (Entra **App Roles** via `authorities-claim: roles` are the
recommended source — group claims silently truncate to an overage pointer past a
tenant-dependent limit; Keycloak realm/client roles or group paths work the same way):

| Variable | Description | Default |
|---|---|---|
| `PLUGIN_IDENTITY_TOKEN_ADMINISTRATOR_GROUP_NAME` | Group granted engine administrator rights at boot, exactly like the directory plugins | — |
| `PLUGIN_IDENTITY_TOKEN_AUTHORITY_PREFIX` | A converter prefix (e.g. `ROLE_`) stripped from authorities before they become engine groups | empty |

What it buys: user enumeration is **impossible by construction** — there is no list to
page through, whatever the caller's role — and the deployment needs no
`User.Read.All`/Admin-API credentials. What it costs, chosen deliberately: the Admin
console's user and group pages show only yourself; authorizations are written against
group names typed by hand; Tasklist cannot search a directory to assign tasks (matters
only for workflows with user tasks); and threads without a request — the job executor,
history cleanup — see no user and get empty identity query results.

Entra deployment notes, each of which has cost somebody an afternoon:

- Optional claims are configured **per token type**. Adding `email` to the ID token
  does not add it to the access token; add it to both.
- `requestedAccessTokenVersion` in the app manifest changes **two** things: with
  `2` the issuer is `https://login.microsoftonline.com/{tenant}/v2.0` and the
  audience is the bare client id; with `1` they are
  `https://sts.windows.net/{tenant}/` and `api://{client-id}`. Configure whichever
  your app actually issues.
- Set expected audiences for Entra (§8.4). One tenant mints tokens for many
  applications, so checking only the issuer would accept a token minted for a
  different application in the same tenant.

### 8.4 Token validation

Single issuer — the default, and all a one-provider deployment needs:

| Variable | Description | Default |
|---|---|---|
| `OPENTMF_SECURITY_JWK_SET_URI` | Where the issuer publishes its signing keys | derived from the Keycloak issuer URL |
| `OPENTMF_SECURITY_USER_CLAIM` | Claim used as the caller's identity | `email` |
| `OPENTMF_SECURITY_AUTHORITIES_CLAIM` | Claim carrying roles/groups | `groups` |

Several issuers at once — set these **instead of** `OPENTMF_SECURITY_JWK_SET_URI`
(configuring both fails the boot on purpose):

```yaml
OPENTMF_SECURITY_ISSUERS_0_NAME: keycloak
OPENTMF_SECURITY_ISSUERS_0_ISSUER: https://keycloak.example.com/realms/prod
OPENTMF_SECURITY_ISSUERS_0_JWK_SET_URI: https://keycloak.example.com/realms/prod/protocol/openid-connect/certs
OPENTMF_SECURITY_ISSUERS_0_USER_CLAIM: preferred_username
OPENTMF_SECURITY_ISSUERS_0_AUTHORITIES_CLAIM: groups

OPENTMF_SECURITY_ISSUERS_1_NAME: entra
OPENTMF_SECURITY_ISSUERS_1_ISSUER: https://login.microsoftonline.com/<tenant-id>/v2.0
OPENTMF_SECURITY_ISSUERS_1_JWK_SET_URI: https://login.microsoftonline.com/<tenant-id>/discovery/v2.0/keys
OPENTMF_SECURITY_ISSUERS_1_USER_CLAIM: email
OPENTMF_SECURITY_ISSUERS_1_AUTHORITIES_CLAIM: roles
OPENTMF_SECURITY_ISSUERS_1_AUDIENCES_0: <client-id>
```

The role names in the rules stay the same for every issuer — each issuer's claim
mapping normalizes onto one internal vocabulary.

### 8.5 Overriding endpoint roles

Either as indexed environment variables:

```yaml
OPENTMF_SECURITY_SECURE_ENDPOINTS_0_METHOD: GET
OPENTMF_SECURITY_SECURE_ENDPOINTS_0_PATH: /engine-rest/**
OPENTMF_SECURITY_SECURE_ENDPOINTS_0_ROLES_0: reader
OPENTMF_SECURITY_SECURE_ENDPOINTS_0_ROLES_1: writer
OPENTMF_SECURITY_SECURE_ENDPOINTS_0_ROLES_2: admin
```

…or, more readably, by mounting a file and setting
`SPRING_CONFIG_ADDITIONAL_LOCATION=file:/application/` plus
`SPRING_PROFILES_ACTIVE=test`, with `/application/application-test.yml`. An override
**replaces the whole list**, and rules apply **first-match-wins in list order** — so
repeat every rule you mean to keep, and keep specific paths above wildcards:

```yaml
opentmf:
  security:
    secure-endpoints:
      # First match wins: specific rules BEFORE wildcards, or they never apply.
      - method: POST
        path: /engine-rest/extensions/incident/retry
        roles: [admin]        # example: only admins may bulk-retry incidents
      - method: GET
        path: /engine-rest/**
        roles: [reader, writer, admin]
      - method: POST
        path: /engine-rest/**
        roles: [writer, admin]
    management:
      secure-endpoints:
        - method: GET
          path: /actuator/env
          roles: [admin]
```

> **`/actuator/env` has two independent role gates, and they are set in different
> places.** `opentmf.security.management.secure-endpoints` above decides who may
> *reach* the endpoint. Whether the response shows real values or `******` is decided
> separately by Spring Boot, through `management.endpoint.env.roles` (paired with
> `show-values: when_authorized`). A caller who passes the first gate but is not
> named by the second gets a 200 with every value masked — which reads like a broken
> endpoint rather than a permission decision.
>
> Keep the two lists in step. The names in `management.endpoint.env.roles` are
> matched against the caller's granted authorities **exactly as the token spells
> them** — this service maps the roles/groups claim straight to authorities with no
> `ROLE_` prefix added, so `admin` matches an authority named `admin` and nothing
> else. If you rename the roles per §3.4, rename them in both places.

### 8.6 Web UI single sign-on

The client registration id is `oidc` — deliberately not a provider name, because it
is visible to users in `/oauth2/authorization/{id}`.

| Variable | Description |
|---|---|
| `SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_OIDC_CLIENT_ID` / `_CLIENT_SECRET` | The browser-flow client |
| `SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_OIDC_AUTHORIZATION_URI` | Provider authorize endpoint |
| `SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_OIDC_TOKEN_URI` | Provider token endpoint |
| `SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_OIDC_JWK_SET_URI` | Provider signing keys |
| `SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_OIDC_USER_INFO_URI` | Userinfo endpoint (`https://graph.microsoft.com/oidc/userinfo` for Entra) |
| `SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_OIDC_USER_NAME_ATTRIBUTE` | Claim used as the principal name |
| `KEYCLOAK_URL_AUTH` | The **browser-facing** authorization host. It is also what the UI's content-security-policy allows to be contacted, so it must be set even on an Entra deployment (`https://login.microsoftonline.com`) |

`KEYCLOAK_URL_AUTH` exists separately because the address a browser uses and the
address the pod uses are not always the same (split DNS, Citrix, an external
Ingress). With one reachable address, only the issuer URL needs setting.

### 8.7 Engine behaviour

| Variable | Description | Default |
|---|---|---|
| `CADENZAFLOW_BPM_AUTHORIZATION_ENABLED` | Engine-level authorization | `true` |
| `CADENZAFLOW_BPM_DATABASE_SCHEMA_UPDATE` | Create missing `ACT_*` tables at startup. It **creates, it does not patch**: existing tables are left untouched, so an engine upgrade that ships new DDL needs a deliberate upgrade step. Set `false` to make the engine assert the schema exists and match versions instead, without holding DDL rights | `true` |
| `CADENZAFLOW_BPM_HISTORY_LEVEL` | `full`, `audit`, `activity`, `none`. `activity` drops per-variable history writes — a large insert-load reduction for high throughput installations that audit payloads themselves | `full` |
| `CADENZAFLOW_BPM_JOB_EXECUTION_ENABLED` | Run background jobs on this pod | `true` |
| `CADENZAFLOW_BPM_JOB_EXECUTION_CORE_POOL_SIZE` / `_MAX_POOL_SIZE` | Job executor threads. Each running job holds a connection, so `_MAX_POOL_SIZE` + 1 must fit inside the Hikari pool | `5` / `12` |
| `CADENZAFLOW_BPM_JOB_EXECUTION_QUEUE_CAPACITY` | Queue between acquisition and workers | `10` |
| `CADENZAFLOW_BPM_JOB_EXECUTION_MAX_JOBS_PER_ACQUISITION` | Jobs locked per acquisition round-trip. Keep it at or below the queue capacity — acquiring more than the queue can hold is what produces `job.execution.rejected` | `10` |
| `CADENZAFLOW_BPM_RESTAPI_FETCHANDLOCK_QUEUE_CAPACITY` | Newly arriving long-poll registrations that may queue between handler cycles before the engine answers HTTP 500. A burst limiter — see §9.6 | `1000` |
| `CADENZAFLOW_BPM_WEBAPP_ENABLED` | Serve the web UIs on this pod. Turn it off on job pods — see §9.5 for which pods should carry the UI | `true` |
| `CADENZAFLOW_BPM_METRICS_ENABLED` | Collect engine metrics at all. `false` also empties the nine `cadenzaflow.engine.*` counters | `true` |
| `CADENZAFLOW_BPM_METRICS_DB_REPORTER_ACTIVATE` | Flush collected metrics to `ACT_RU_METER_LOG`. The flush runs every 15 minutes and that interval is not configurable — §9.1 | `true` |
| `CADENZAFLOW_INCIDENTS_RETRY_CHUNK_SIZE` | Ids per engine batch for a group retry (§9.3). One batch per chunk, so a failing chunk does not stall the others | `20000` |

> **Batch throughput is a separate, engine-wide knob.** The engine executes a batch
> as jobs, and with its default `invocationsPerBatchJob` of **1** a 200k-incident
> retry seeds 200 000 jobs, 100 per seed cycle. Raising
> `invocationsPerBatchJobByBatchType` for `set-job-retries` /
> `set-external-task-retries` (e.g. to 100) cuts that hundredfold — but it applies to
> *every* batch of those types, so it is a deliberate engine-tuning decision, made
> under `generic-properties.properties` via a mounted file (camelCase keys — see the
> note below). Batches only progress on pods whose job executor is enabled (§9.5).

> Settings under `generic-properties.properties` (history cleanup times, TTLs) are
> camelCase map keys, and environment variables do **not** map onto them reliably.
> Use a mounted file for those — §9.4 shows one.

### 8.8 Cloud variants

Release builds publish three image flavours; the default carries no cloud jars.

- **`-aws`**: `aws-advanced-jdbc-wrapper` (IAM auth to RDS/Aurora), `awssdk-sts`
  (IRSA on EKS), `aws-msk-iam-auth`. Configure the wrapper as the driver and let
  IAM issue short-lived credentials:

  ```yaml
  spring.datasource:
    url: jdbc:aws-wrapper:postgresql://your-cluster.cluster-xxxx.eu-central-1.rds.amazonaws.com:5432/cadenzaflow
    driver-class-name: software.amazon.jdbc.Driver
    hikari:
      data-source-properties:
        wrapperPlugins: iam
        targetDriverClassName: org.postgresql.Driver
    username: your_iam_db_user
    # no password — the wrapper obtains short-lived tokens via IAM
  ```

- **`-azure`**: `azure-identity-extensions`, for passwordless auth to Azure
  Database for PostgreSQL through Entra ID tokens resolved by
  `DefaultAzureCredential` (AKS Workload Identity, managed identity):

  ```yaml
  spring.datasource:
    url: jdbc:postgresql://<server>.postgres.database.azure.com:5432/db?sslmode=require&authenticationPluginClassName=com.azure.identity.extensions.jdbc.postgresql.AzurePostgresqlAuthenticationPlugin
    username: <managed-identity-or-entra-principal-name>
    # no password
  ```

Infrastructure authentication is independent of the identity provider: any
combination of cloud platform and Keycloak/Entra application identity is valid.

### 8.9 Verifying an image

Every published image is signed keylessly with cosign, and every architecture
carries its own CycloneDX SBOM attestation. Both are worth checking before you run
one in an environment you care about.

**Use cosign 2.6.5 or later (cosign 3 recommended).** From 1.5.1 the images are signed
with cosign 3, which stores the signature and the attestations as Sigstore bundles
attached as OCI referrers. cosign 2.6.1 and older cannot find them and report "no
signatures found". cosign 3 still verifies every earlier release.

**Signature.** The signature is on the *index* — the multi-architecture manifest the
tag points at — because that is the thing you pull. Substitute the version you are
verifying in **both** places:

```bash
cosign verify \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com \
  --certificate-identity-regexp '^https://github\.com/opentmf/opentmf-cadenzaflow/\.github/workflows/docker-image-on-release\.yml@refs/tags/1\.1\.5$' \
  ghcr.io/opentmf/opentmf-cadenzaflow:1.1.5
```

The identity regexp is the point of the exercise: it asserts *which workflow, in which
repository, at which tag* produced the image. Verifying without it only proves that
something signed it.

**Pin the version rather than leaving the tag open.** An identity ending `@refs/tags/`
with nothing after it accepts *any* tag of this workflow, and one ending `@.+` accepts
any ref at all. A placeholder you must substitute fails **closed** — forget it and
verification fails loudly; a wildcard fails **open**, and quietly accepts something you
did not mean to trust. For the same reason, never relax the repository or workflow
segments: every segment should be named.

**SBOM attestation.** This one has a wrinkle worth knowing before it confuses you:
**the attestations hang off the per-architecture child digests, not the tag.** A
`cosign verify-attestation` against the tag finds nothing. Resolve the tag to the
child for your platform first:

```bash
DIGEST=$(docker buildx imagetools inspect ghcr.io/opentmf/opentmf-cadenzaflow:1.1.5 \
  --format '{{ range .Manifest.Manifests }}{{ if and (eq .Platform.OS "linux") (eq .Platform.Architecture "amd64") }}{{ .Digest }}{{ end }}{{ end }}')

cosign verify-attestation --type cyclonedx \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com \
  --certificate-identity-regexp '^https://github\.com/opentmf/opentmf-cadenzaflow/\.github/workflows/docker-image-on-release\.yml@refs/tags/1\.1\.5$' \
  "ghcr.io/opentmf/opentmf-cadenzaflow@${DIGEST}"
```

That split is deliberate. A signature asserts provenance about the artefact you
pull, so it belongs on the index; an SBOM lists the packages of *one* filesystem, so
attesting it to the index would describe one architecture while appearing to cover
both. See the `[1.1.3]` CHANGELOG entry for the full reasoning.

#### What these commands do and do not verify on older releases

The recipes above are correct for **1.1.5 and later**. Two earlier releases do not
answer to them, and both are our doing rather than anything wrong with your command:

| Release | `cosign verify` (signature) | `cosign verify-attestation` |
|---|---|---|
| 1.1.5 and later | works | works |
| 1.1.4 | works | **absent** — attested a digest that never shipped |
| 1.1.3 | **identity differs** — see below | **absent** |
| 1.1.2 | works | n/a — predates per-arch attestation |
| 1.1.0 | **identity differs** — see below | n/a |
| 1.0.0 – 1.0.3 | works | n/a — predates per-arch attestation |

**Attestations on 1.1.3 and 1.1.4 do not exist.** Those releases attested an
intermediate digest that never shipped, so `verify-attestation` returns `no matching
attestations` however you target it. Their SBOM contents are on each release page as
`sbom[-flavour]-<arch>.cdx.json`. Fixed in 1.1.5 — see that CHANGELOG entry.

Every published release is signed; there is no unsigned era in this repository's
history, so a `cosign verify` that fails here means something genuinely wrong rather
than a release predating signing.

**1.1.0 and 1.1.3 are signed under a branch identity, not a tag.** Both were rebuilt
through the documented recovery path (a `workflow_dispatch` from `develop`), so their
certificate records
`...docker-image-on-release.yml@refs/heads/develop` instead of `@refs/tags/<version>`.
Nothing is mis-signed and the identity is accurate — a dispatch from `develop` really
did build them — but a tag-anchored regexp, including the one above, will reject them.
To verify those two specifically, substitute `@refs/heads/develop$` for the tag segment,
and satisfy yourself that a build from that branch is what you expect. **A deployment
policy that requires a tag-anchored identity will refuse 1.1.0 and 1.1.3**, which for
most purposes is the correct behaviour rather than a problem to work around.

The same SBOMs are attached to each GitHub Release as
`sbom[-flavour]-<arch>.cdx.json` for reading without cosign — convenient, but the
attestation is the copy that is signed, and the one to trust.

---

## 9. Operating the service

The image starts the JVM with `-Duser.language=en -Duser.country=US`. Engine releases before 1.3.1
lower-cased table names in the default locale, so under a Turkish default they read an existing
schema as missing and failed to start, and they named a variable typed `Integer` `ınteger`. The
engine this image runs (1.3.1) changes case without the JVM's language; the pin stays, so the
start command is the one earlier releases had. A stage's `JAVA_TOOL_OPTIONS` does not undo the pin, but
`JVM_OPTS` and `DEBUG_OPTS` come after it on the command line, where a later `-D` of the same key
wins: they must not set `user.language` to a language whose lower case of a capital `I` differs
from English, which means Turkish (`tr`) or Azerbaijani (`az`). A unit test fails when either image's
start command drops the pin. The integration build sets the same option; `-Dengine.locale.guard=`
runs it without.

### 9.1 Health and metrics

Probes are `:16000/actuator/health/liveness` and `/readiness`. Prometheus scrapes
`:16000/actuator/prometheus`.

`GET :8080/cadenzaflow/v1/health` answers `200` with exactly `{"status":"UP"}` to a token with a
read role (`reader`, `writer` or `admin`), `401` without a token and `403` without a read role. It
is the health group `status` (`include: ping`), so `UP` means that the service answers; it says
nothing about the database or any other component, and no component or detail is ever shown. The
probes stay on the management port. A deployment that writes its own `opentmf.security` block adds
the rule `{ method: GET, path: /health, roles: [...] }` in its own role names, as the image does in
`config-security.yml`; without it the path is refused.

Beyond the standard JVM, HTTP and HikariCP meters that Spring Boot contributes, the
service publishes **fifteen** meters of its own. Nine are cumulative counters read
from the engine's own metrics store (`ACT_RU_METER_LOG`), two are live gauges
queried at scrape time, two come from the script engine, one counts refused sign-ins
and one says whether the job-priority index was in place when the pod booted.
Published only on PostgreSQL; on other databases the meter is absent (the index is not
created there).

Meter names are given here in Micrometer form. Prometheus renames them on the way
out: dots become underscores and counters gain a `_total` suffix, so
`cadenzaflow.engine.job.failed` is scraped as `cadenzaflow_engine_job_failed_total`.

| Meter | Type | Meaning |
|---|---|---|
| `cadenzaflow.engine.root.process.instance.start` | counter | Root process instances started — the engine's unit of billable work, and the closest thing to a throughput number |
| `cadenzaflow.engine.activity.instance.start` | counter | Activity instances entered |
| `cadenzaflow.engine.activity.instance.end` | counter | Activity instances completed. A persistent gap against `.start` means work is entering activities and not leaving them |
| `cadenzaflow.engine.job.successful` | counter | Jobs executed successfully (timers, async continuations) |
| `cadenzaflow.engine.job.failed` | counter | Job executions that threw. Each failure burns a retry; the last one becomes an incident |
| `cadenzaflow.engine.job.acquisition.attempt` | counter | Job-acquisition cycles run by the job executor |
| `cadenzaflow.engine.job.acquired.success` | counter | Jobs successfully locked for execution |
| `cadenzaflow.engine.job.acquired.failure` | counter | Acquisition attempts that lost the optimistic lock — a little is normal with several nodes, a lot means they are fighting over the same jobs |
| `cadenzaflow.engine.job.execution.rejected` | counter | Jobs acquired but refused by the executor because its queue was full — the clearest signal that the job executor is undersized |
| `cadenzaflow.engine.process.instances.active` | gauge | Process instances currently running |
| `cadenzaflow.engine.incidents.open` | gauge | Incidents currently open — **the number to alert on** |
| `opentmf.graaljs.contexts.created` | counter | GraalJS polyglot contexts created for script evaluation |
| `opentmf.graaljs.contexts.closed` | counter | GraalJS contexts closed. In steady state this tracks `.created`; a widening gap is a script-engine leak |
| `cadenzaflow.login.refused` | counter | Sign-ins this pod refused, by tag `reason`: `cross_origin`, `no_user_claim`, `not_user_token`, `invalid_id_token` (a token sign-in refused), `reauthorize_expired`, `authorize_failed` (a session's token could not be renewed), `unknown_user` (a signed-in user the engine's identity provider does not know). Every reason is published at 0 from the start, so a rate can be taken at once. A rise in one reason usually means a misconfigured client or directory; each refusal also writes its own log line |
| `cadenzaflow.job.priority.index.valid` | gauge | `1` if the job-priority index (`act_idx_job_priority`) was present and valid when this pod booted, `0` if it was missing or invalid — job acquisition then sorts without index support. Published only on PostgreSQL; on other databases the meter is absent (the index is not created there). The value is the index's state when this pod booted: an index dropped or made invalid by hand afterwards keeps reading 1 until the pod restarts, and at boot the service drops an invalid index and creates it again. So after a `0`, restart the pod; if it still reads `0`, the boot's WARN line names why the create failed. The value is set once, so a scrape costs no database query |

> ### Each pod counts its own work: sum the counters over the pods.
>
> The nine counters are **this pod's** sums over `ACT_RU_METER_LOG`: each pod reads only
> the rows its own engine wrote (the engine's metrics reporter id, its host name) plus the
> count it has not flushed yet. A sum over the pods is therefore the real total, and a
> pod's counter includes its latest work at scrape time. The engine flushes its in-memory
> counts to the table on its own timer, **every 15 minutes**; the flush changes where a
> count is kept, not the value a scrape reads.
>
> The two gauges are different: they run a live `count()` against the engine at scrape
> time and count the whole cluster's state, so every pod reports the same value. Take
> `max()` over the pods, not `sum()`. `cadenzaflow.engine.incidents.open` rising is the
> signal to alert on.
>
> **The counters never fall.** The flush takes a pod's count out of memory before its rows
> are committed, so a read inside that gap would come in lower than the read before, and
> Prometheus would take the fall for a restart. The bridge publishes the highest value it
> has read instead, and counts every read that came in below it on
> `cadenzaflow.engine.counter.read.below.held` (tag `meter`), with one WARN line per meter
> per flush period. A counter that stays flat while that count rises means counts were
> lost (a failed flush) or are not yet flushed.
>
> **Two cases fall back to one shared total**, where each pod publishes the rows of every
> pod and a sum over two pods counts the work twice:
>
> - all pods are given the same engine host name (a static `hostname` in the engine's
>   configuration, or a custom host name provider), so they write under one reporter id;
> - the engine's metrics are switched off, so there is no reporter id; the bridge then logs
>   one INFO line at start.
>
> The flush interval is fixed in the engine and is **not** exposed as a configuration
> property — changing it needs a `ProcessEngineConfiguration` customizer. The Java API has
> `managementService.reportDbMetricsNow()` to force a flush, but it is not reachable over
> REST.
>
> Rows leave `ACT_RU_METER_LOG` only through the engine's management API
> (`deleteMetrics`), never through history cleanup. After a deliberate delete the stored
> sums fall and each pod's counter holds its last value; restart the engine pods (a rolling
> restart) so the counters start again from the remaining rows.
>
> Each pod reports on its own daemon timer, **whether or not it runs the job executor** —
> so splitting the deployment per §9.5 does not lose metrics.

The two gauges each run one bounded `count()` query against the engine per scrape,
so keep the scrape interval sane (15–60s) rather than sub-second. The whole bridge
can be switched off with `CADENZAFLOW_METRICS_ENGINEBRIDGE_ENABLED=false`, which
leaves the JVM and HTTP families in place. Reporting to `ACT_RU_METER_LOG` is separate
and stays on; disable that with `CADENZAFLOW_BPM_METRICS_DB_REPORTER_ACTIVATE=false`,
which empties the nine counters at source.

> The engine also keeps its own metrics API at `/engine-rest/metrics`. It reports
> the same underlying counters, but it is JWT-gated and not in Prometheus format;
> the meters above exist so that a scraper needs neither.

### 9.2 Logs

**Which appender is used** is chosen by `LOGGING_APPENDER`. Both published images set
it to `JSON`; if the variable is unset — a developer running the jar or
`spring-boot:run` — it falls back to `CONSOLE`, which is human-readable.

| `LOGGING_APPENDER` | Output |
|---|---|
| `JSON` (both images) | masked JSON, one object per line |
| `CONSOLE` | Spring Boot's human-readable console layout |
| unset | `CONSOLE` |

> **Upgrading from 1.2.1 or earlier: those versions logged nothing.** The appender used
> to be selected by `<if condition='isDefined("KUBERNETES_SERVICE_HOST")'>`, and Logback
> 1.5 ignores the `condition` *attribute*, so neither branch ran and the root logger had
> no appender at all. The service started and served traffic normally while writing no
> application log lines. If a deployment on an earlier version appears to have healthy
> pods and empty logs, this is why, and the only fix is this release or a mounted
> `LOGGING_CONFIG` file. See the 1.2.2 CHANGELOG entry.

In JSON mode the service logs **masked** JSON: fields named like credentials or personal
data (`password`, `client_secret`, `*token*`, `authorization`, `email`, `iban`,
`msisdn`, …) are replaced with `****`, as are IBANs, German phone numbers, long digit
runs, card numbers, and `Bearer`/`Basic` credentials and JWTs found anywhere in a
message.

Values are masked whether they arrive plainly or **percent-encoded**, which is what they
look like inside a **request line** rather than a header — a token, MSISDN or card number
accidentally passed as a query parameter. That covers both the separator after an auth
scheme (`Bearer%20…`, `%2520`, `+`) and an encoded prefix ahead of a value
(`?msisdn=%2B49…`, `?pan=%2B4111…`). Before 1.2.2 only the literal-space form matched, so
`Basic%20…` and opaque `Bearer%20…` leaked; before 1.2.3 an encoded `+` also defeated the
phone and card-number rules. See those CHANGELOG entries for the exact exposure.

A value glued to a word is deliberately left alone (`abc491701234567` is not masked), so
process-definition keys and epoch-milli timestamps stay readable in operational logs.

E-mail addresses inside message text are deliberately *not* masked: the engine user
id **is** the mail address, so masking it would erase the actor from every
authorization and task line. Structured `email` fields are masked.

To use your own layout, point `LOGGING_CONFIG` at your file; including
`logback-masking.xml` (shipped in the jar) gives it the same masking with one line.
Such a file must attach an appender to the root logger itself — and should not use
`<if condition=…>` to decide which, for the reason in the upgrade note above.

To see engine request/response bodies, raise
`org.glassfish.jersey.logging.LoggingFeature` to `DEBUG`.

### 9.3 Incidents

When a task's retries reach zero the engine raises an incident and the service logs
it at WARN. Engine behaviour is unchanged — this only makes incidents visible in a
log pipeline. Incidents without an execution (raised during instance migrations)
are intentionally not logged.

The incident operations below are mounted **inside the engine REST application**,
namespaced under `/engine-rest/extensions/**`: they share `/engine-rest`'s base path
and its access rules (GET → `reader`/`writer`/`admin`, POST → `writer`/`admin`),
while the `extensions` segment keeps this service's additions apart from the
upstream contract — nothing there is shadowed, and nothing ever can collide. They
are not in the upstream engine REST documentation. The retry POST additionally ships with a
**dedicated ACL rule** (§3.3) carrying the same roles, so a deployment can require a
stronger role for bulk retry alone — the blast radius of a 200k-incident retry is
job-executor availability — by overriding just that rule (§8.5).

**Reading the situation.** For "what is broken under this business flow, and how
badly", ask the grouped report:

```
GET /cadenzaflow/v1/engine-rest/extensions/incident/groups?rootProcessDefinitionKey=orderFulfilment
```

One JSON array, sorted worst-first, over one root's call tree — the root's own tasks
and everything reached through call activities, all deployed versions. Each entry is
one group, identified by these **grouping columns**:

| Column | Meaning |
|---|---|
| `processDefinitionKey` | the BPMN the incidents sit in (root or called) |
| `processDefinitionVersion` | its deployed version — versions are **never merged** |
| `activityId` | the failing task |
| `incidentType` | `failedJob` or `failedExternalTask` |
| `tenantId` | the tenant (null without multi-tenancy) |
| `calledFrom` | `{processDefinitionKey, callActivityId}` of the caller; null in the root BPMN |

…and carries that combination's `incidentCount`, `processInstanceCount`, first/last
occurrence and a `sampleMessage`, plus the display names from that version's model.
Two versions of one task failing side by side come back as two entries, each with its
own counts — so "is v9 still failing, or only the v8 instances?" reads straight off
the report. The root key is not repeated per entry (it is the query parameter); it is
in each entry's `selector`.
Counts are **originating incidents only**: the engine copies each incident into every
ancestor instance, and the report filters the copies, so the numbers do not multiply
with call depth (the stock `/process-definition/{id}/statistics?incidents=true` does
multiply, and sees only one definition version).

Query parameters of the report:

| Parameter | Required | Meaning |
|---|---|---|
| `rootProcessDefinitionKey` | **yes** | definition key of the root processes whose call trees to report |
| `incidentType` | no | `failedJob` or `failedExternalTask` |
| `tenantId` | no | one tenant only |
| `incidentTimestampAfter` | no | **inclusive** lower bound on the originating incident's raise time |
| `incidentTimestampBefore` | no | **exclusive** upper bound |
| `minIncidents` | no | drop groups with fewer incidents (per group as above, i.e. per version) |

Time ranges are **half-open** — `[after, before)` — on this report, on the incident
list, and on the retry alike: "what broke since the 14:00 deploy" includes
14:00:00.000 exactly, and consecutive windows chain without gaps. (The stock engine
`/incident` filter's after is exclusive; these endpoints deliberately standardize on
the half-open contract.) Timestamps are accepted in ISO-8601 or in the engine format
the report's own timestamps come back in.

**Drilling into individual incidents.** `GET …/engine-rest/extensions/incident`
lists single incidents with the TMF-630 paging contract the rest of the estate
speaks: `X-Total-Count`/`X-Result-Count`/`Content-Range` headers, a `Link` header
with first/prev/next/last, and 200/206/416 statuses. Rows carry the engine's fields
plus definition key/name/version, the activity name, and an `originating` flag —
`false` marks a copy the engine propagated into an ancestor instance.

Query parameters of the list — paging and shaping:

| Parameter | Meaning |
|---|---|
| `offset` / `limit` | TMF-630 paging; `limit` defaults to 50, capped at 500 |
| `sort` | comma-separated, `-` prefix for descending, e.g. `-incidentTimestamp,activityId`; default `-incidentTimestamp`. Sortable: `id`, `incidentTimestamp`, `incidentType`, `incidentMessage`, `activityId`, `processInstanceId`, `processDefinitionId`, `executionId`, `causeIncidentId`, `rootCauseIncidentId`, `configuration`, `tenantId` |
| `fields` | comma-separated response-field selection, e.g. `fields=id,activityName` |

…and filters (all optional, combinable):

| Parameter | Meaning |
|---|---|
| `incidentType` | `failedJob` or `failedExternalTask` |
| `processDefinitionKeyIn` | comma-separated definition keys |
| `rootProcessDefinitionKeyIn` | only with `rootCauseOnly=true`: comma-separated definition keys of each chain's ROOT process instance (the top of its call tree), so a chain whose failure was raised in a called process is listed under its root's key; `offset`/`limit`/`X-Total-Count`/`Content-Range` count those chains. Without `rootCauseOnly=true`, a 400. `processDefinitionKeyIn` still reads the originating incident's own process; both may be given |
| `processDefinitionId` | one exact definition (pins a version) |
| `processInstanceId`, `executionId` | one instance / execution |
| `activityId`, `failedActivityId` | the failing task |
| `incidentMessageLike` | SQL LIKE pattern (`%` wildcards); leading-wildcard patterns scan the whole table — prefer anchored patterns at high volume |
| `incidentTimestampAfter` / `incidentTimestampBefore` | half-open time window, as above |
| `tenantIdIn`, `jobDefinitionIdIn` | comma-separated |
| `rootCauseIncidentId` | all incidents propagated from one originating incident |
| `rootCauseOnly` | `true`: ONE row per chain, the originating incident; a failure two call activities deep is one row, not one per level, and `offset`/`limit`/`X-Total-Count`/`Content-Range` count chains. Every other filter still applies. Absent or `false`: every row, as before |

Drill into one report group with
`processDefinitionKeyIn=<key>&activityId=<id>&incidentType=<type>` — the propagated
copies fall out of that filter naturally, because a copy sits in a different
definition, on the call activity. (Paging defaults are configurable via the
estate-standard `opentmf.tmf630.paging.*` keys in a mounted file.)

**Retrying a group.** Each entry carries a ready-made `selector`. Post it back with a
retry count (roles: `writer`/`admin`). If the report was queried with a time window,
the selector echoes that window verbatim (same half-open contract, `after` inclusive /
`before` exclusive), so a retry posted from a filtered view touches exactly the slice
that was displayed — never the whole group:

```
POST /cadenzaflow/v1/engine-rest/extensions/incident/retry
{
  "rootProcessDefinitionKey": "orderFulfilment",
  "processDefinitionKey": "reserveStock",
  "processDefinitionVersion": 8,
  "activityId": "callWms",
  "incidentType": "failedExternalTask",
  "calledFrom": { "processDefinitionKey": "orderFulfilment", "callActivityId": "reserve" },
  "retries": 1
}
```

Body fields — the first four are mandatory; together with `tenantId` / `withoutTenant`,
`calledFrom` / `rootLevelOnly` and `processDefinitionVersion` they are exactly a group's
`selector`, so a selector posted back verbatim retries that one group — one version —
only. A group without a tenant is reported with `"withoutTenant": true`, and a group in
the root BPMN itself (no caller) with `"rootLevelOnly": true`: an omitted key does not
filter, so the marker is what keeps such a group's retry inside it. The rest narrow the
retried set:

| Field | Required | Meaning |
|---|---|---|
| `rootProcessDefinitionKey` | **yes** | root BPMN whose call tree scopes the retry |
| `processDefinitionKey` | **yes** | the BPMN the incidents sit in |
| `activityId` | **yes** | the failing task |
| `incidentType` | **yes** | `failedJob` or `failedExternalTask` |
| `retries` | **yes** | remaining attempts to **set** (absolute, ≥ 1 — not an increment) |
| `tenantId` | no | one tenant only. Omitted: any tenant |
| `withoutTenant` | no | `true`: only incidents without a tenant. The report emits it on a group without a tenant. Not together with `tenantId` (400) |
| `calledFrom` | no | `{processDefinitionKey, callActivityId}` — the caller of the failing instance. Part of the group key, so the report always echoes it; omit it only to retry the activity across every caller under the root |
| `rootLevelOnly` | no | `true`: only incidents in the root BPMN itself, not in a called instance. The report emits it on a root-level group. Not together with `calledFrom` (400) |
| `processDefinitionVersion` | no | one definition version only. Part of the group key, so the report always echoes it; omit it only to retry every version |
| `incidentTimestampAfter` / `incidentTimestampBefore` | no | half-open time window, as above |

The service re-resolves the selector against the live incident table, hands the
matched job / external-task ids to the engine's set-retries batch API in chunks
(`CADENZAFLOW_INCIDENTS_RETRY_CHUNK_SIZE`, one engine batch per chunk), and answers
with the incident count and batch ids. Setting retries is also what resolves the
incidents — there is no separate resolve step. `{"incidentCount": 0}` means someone
(or something) got there first; that is an outcome, not an error.

Follow the batches with `GET /engine-rest/batch/{id}` (running) and
`GET /engine-rest/history/batch/{id}` (finished); they execute on pods whose job
executor is on, and their throughput knob is in §8.7. Every retry request writes one
INFO line naming the caller, the selector, the count and the batch ids — the log
pipeline is the audit trail.

### 9.4 History cleanup

On by default. The TTL for an instance resolves in this order:

1. `historyTimeToLive` on the **process definition** (the `camunda:historyTimeToLive`
   attribute in the BPMN, or `PUT /process-definition/{id}/history-time-to-live`).
2. Otherwise the global default, **`P30D`** — 30 days. Change it per deployment
   with a mounted file (see below); a definition that states its own TTL is
   unaffected either way.
3. Batch operations have their own: `batchOperationHistoryTimeToLive`, `P30D`.

Shipped window: 01:00–05:00 (JVM timezone; the image pins UTC), parallelism 2.
Cleanup is cluster-safe — jobs are acquired through the database, so pods never
duplicate work.

Change the schedule with a mounted file, not environment variables:

```yaml
cadenzaflow.bpm:
  generic-properties:
    properties:
      historyCleanupBatchWindowStartTime: "22:00"
      historyCleanupBatchWindowEndTime: "06:00"
      historyCleanupDegreeOfParallelism: 4
```

`"00:00"`–`"00:00"` means continuous; per-weekday windows exist
(`sundayHistoryCleanupBatchWindowStartTime` and friends).

Monitoring and operations, all under `/cadenzaflow/v1/engine-rest`:

| Call | Purpose |
|---|---|
| `GET /history/cleanup/configuration` | The configured batch window |
| `GET /history/cleanup/job` | The scheduled job: next due date, retries, failures |
| `POST /history/cleanup` | Run cleanup now, outside the window |
| `GET /history/cleanup/cleanable-process-instance-report` | Finished vs. cleanable per definition — how much backlog exists |
| `POST /history/process-instance/set-removal-time` | Backfill removal times. Instances that finished **before** a TTL existed carry none and are never cleaned; run this once after introducing TTLs |

### 9.5 Scaling: separate job execution from API traffic

Every pod on one database is one engine cluster, and every pod's job executor
competes for the same jobs. Under load that background work contends with
interactive traffic for the same threads, pool and CPU. Split them by running
**several deployments of the same image against the same database**, differing only in
configuration.

API pods — behind the Service, serving REST and the UIs, running no jobs:

```yaml
CADENZAFLOW_BPM_JOB_EXECUTION_ENABLED: "false"
```

Job pods — in no Service, so they take no HTTP traffic:

```yaml
CADENZAFLOW_BPM_JOB_EXECUTION_ENABLED: "true"
CADENZAFLOW_BPM_WEBAPP_ENABLED: "false"
```

- **At least one pod must run the job executor**, or timers, async continuations,
  retries and history cleanup never run at all.
- The two scale independently. The job-executor knobs matter only on job pods.
- Watch the connection budget: every pod holds its own pool — **up to 30 by
  default** — and the sum across both deployments plus every other client must stay
  under the database's `max_connections`, which PostgreSQL ships at 100. Splitting
  into two deployments doubles the pod count, so it is the moment this bites.
- Keep business logic in external-task workers; the engine's own jobs then stay
  short and the real work scales in the workers.
- Metrics survive the split: every pod reports independently of the job executor, and
  the meters describe the whole cluster rather than the local pod (§9.1).

#### Which pods should serve the web UIs?

**The UI belongs on a pod with the job executor off — never on the job pods.** The
reason is reachability, not performance. Job pods are in no Service *on purpose*.
Serving Cockpit from them means giving them an Ingress, SSO redirect URIs and session
cookies, which puts back exactly the exposure the split exists to remove. The REST API
and the UIs have to be reachable by someone; job execution has to be reachable by
nobody, and that asymmetry decides the question.

Nothing pulls the other way. **No UI action needs a local job executor**: incrementing
retries, batch cancel, migration, restart, and "run history cleanup now" all write to
the database, and whichever pods run the executor pick the work up. Keeping the webapp
off the job pods also drops the frontend bundle, and leaves those pods free to be
restarted and rescaled without cutting an operator's browser session.

#### When two deployments are not enough

The shape above puts Cockpit and your external-task workers on the same pods, sharing
one connection pool — and **Cockpit can issue the most expensive queries in the
system.** An unfiltered history list over millions of rows is one operator click. If
that starves worker fetch-and-complete, connections queue, external-task locks expire,
and work is delivered twice (§9.6). That is a business-path failure caused by an
operator opening a screen.

So size the split to the traffic:

| Situation | Shape |
|---|---|
| Modest external-task volume; light Cockpit use | **Two deployments** — API + UI together, jobs separate. The configuration above |
| Real external-task volume, or operators running broad history queries | **Three deployments** — workers/API, UI, jobs |

The third deployment is not a third *kind* of pod: the UI deployment is configured
exactly like the API pods (`JOB_EXECUTION_ENABLED: "false"`), it is simply behind its
own Service and Ingress rather than the one the workers call. That keeps operator
queries off the worker pool while keeping the job pods unreachable. It costs one more
pool against the database budget, which is the thing to check before adopting it.

### 9.6 Scaling: external-task throughput and `maxTasks`

§9.5 splits the engine. This section is the other half: getting work *through* the
workers. It matters because business logic lives in external-task workers, so worker
throughput — not engine throughput — is usually what a deployment is really tuning.

#### The one thing to understand first

**`maxTasks` is a batch size, not a parallelism setting.** The Java client runs its
topic subscriptions on **a single thread**: it fetches a batch, then invokes your
handler for each task in that batch *one after another*, and only fetches again once
the whole batch is done.

So raising `maxTasks` from 10 to 100 does not make a worker faster. It makes one
thread work through 100 tasks in sequence while the engine holds locks on all 100 —
and locks start counting at fetch time, for the whole batch at once.

> **Concurrency comes from worker *instances*, not from `maxTasks`.**
> To run 20 tasks at once you need 20 client instances (or 20 worker pods), not one
> client with `maxTasks: 20`.

Three failure modes follow directly, and they are the ones seen in practice:

- **A slow task stalls its whole batch.** One task taking 60 s holds up every task
  behind it in the same fetch — and they stay locked the entire time.
- **Lock expiry causes duplicate execution.** If `maxTasks × task duration` exceeds
  `lockDuration`, the tail of every batch loses its lock mid-flight. The engine hands
  those tasks to another worker, so the work runs twice and the original worker's
  `complete` fails. This is self-amplifying: the duplicated work slows things further.
- **Memory.** The fetch response carries each task's variables. `maxTasks ×` payload
  is materialised in the engine's heap and again in the worker's — there is no
  streaming.

#### Client settings

These belong to the worker application, not to this service. With the Spring Boot
external-task client starter they sit under `cadenzaflow.bpm.client`.

| Setting | Default | What to know |
|---|---|---|
| `maxTasks` | `10` | Batch size per fetch. Amortises round-trips; never adds parallelism |
| `lockDuration` | `20000` ms | Lock granted at fetch, for the whole batch. Overridable per topic subscription |
| `asyncResponseTimeout` | *unset* | **Long polling is OFF unless you set this.** Unset means every poll is an immediate round-trip and a database query |
| `usePriority` | `true` | Orders by `PRIORITY_`, which is index-supported |
| backoff | 500 ms → 60 s | Exponential, reset on any non-empty response. Under sustained load it stays at zero wait |

**Always set `asyncResponseTimeout`.** Without it, idle workers poll in a loop and
each poll costs a real query; with it, the request parks server-side and returns as
soon as work appears. The engine caps it at 30 minutes.

One trap: the client sets no HTTP socket timeout of its own, but if you customise the
HTTP client, a socket timeout *shorter* than `asyncResponseTimeout` silently breaks
long polling.

#### Server settings that matter

| Setting | Default | What it does |
|---|---|---|
| `CADENZAFLOW_BPM_RESTAPI_FETCHANDLOCK_QUEUE_CAPACITY` | `200` | How many *newly arriving* long-poll registrations can queue between handler cycles. On overflow the caller gets **HTTP 500 "too many requests at the same time"** |
| `CADENZAFLOW_BPM_RESTAPI_FETCHANDLOCK_UNIQUE_WORKER_REQUEST` | `false` | Cancels a worker's previous parked request when the same `workerId` polls again — useful when a fleet shares worker ids |

There is **no engine-side cap on `maxTasks`**; it becomes a SQL `LIMIT`. The only
guard is the queue above, and it is a burst limiter — the realistic trigger is a whole
worker fleet reconnecting after an engine restart, not steady state.

#### Long polling does not consume server threads

This is the point most deployers get backwards. `fetchAndLock` is handled
asynchronously: a parked request holds **a connection, not a worker thread**. So:

- `server.tomcat.max-connections` (default **8192**) is what limits how many workers
  can be parked at once.
- `server.tomcat.threads.max` (default **200**) limits *active* work — the first
  attempt of each fetch, plus every `complete` and `failure` call. It does **not**
  need to scale with the number of connected workers.

Raising `max-threads` because "we have 500 workers" is the classic wrong move: those
workers are parked, not running. If `tomcat_threads_busy` does track your worker
count, long polling is not actually working — check `asyncResponseTimeout`.

> **With more than one engine pod, expect up to ~30 s pickup latency on long polls.**
> The "work has arrived" signal is in-process only: a task created on pod A does not
> wake a worker parked on pod B. Parked requests re-check on a 30-second sweep, so
> that is the cross-pod worst case. Workers that need faster pickup should either poll
> more eagerly (shorter `asyncResponseTimeout`) or the deployment should accept it.

#### The connection pool is the usual bottleneck

Every fetch tries once **synchronously** on the request thread before parking, and
every `complete`/`failure`/`extendLock` is its own call — so all of them draw from the
Hikari pool. A parked long poll does not, which is why the pool is sized from the
*rate* of completions rather than from the number of connected workers. When threads
queue for a connection they wait up to `connection-timeout` (30 s), and meanwhile locks
expire — the redelivery storm again, this time caused by the pool rather than by
`maxTasks`.

**The shipped `maximum-pool-size` is 30** (§8.2), chosen to carry roughly a hundred
tasks in flight across a worker fleet without queueing on the pool. It is a per-pod
maximum, not a reservation: `minimum-idle` is 5, so an idle pod holds five connections
and grows only under load.

> **Mind the database budget when you add pods.** 30 is per pod. Three loaded pods are
> 90 connections, and PostgreSQL ships with `max_connections` at 100. Raise the server
> limit, or lower the per-pod pool, before scaling out — and count both deployments if
> you split API and job pods per §9.5.

> **Why the pool has a floor as well as a ceiling.** The job executor runs up to
> `max-pool-size` job threads *plus* a separate acquisition thread, and every one of
> them holds a connection while it works. The pool must therefore be strictly larger
> than `CADENZAFLOW_BPM_JOB_EXECUTION_MAX_POOL_SIZE` + 1, or the acquisition thread
> ends up starved by the very workers it feeds. At the shipped 12 job threads against
> a pool of 30 there is comfortable room; if you raise the job pool, raise the
> connection pool with it.

#### Starting points

**The engine side ships tuned for roughly a hundred tasks in flight** — pool 30, job
executor 5/12/10/10, fetch-and-lock queue 1000 — so nothing below needs changing to
reach that. These are the knobs for going further, and for the worker side, which this
service does not configure.

Measure rather than adopt them: the numbers are reasoned starting values, not
documented ones. The *mechanisms* above are not judgement calls; these are.

| Knob | Where | Starting point | Why |
|---|---|---|---|
| `maxTasks` | worker | 1–5 for slow/IO-bound tasks, 10–50 only for fast uniform ones | The batch is only as quick as its slowest member |
| `lockDuration` | worker | ≈ 3 × (`maxTasks` × p99 task duration), floor 30 s | Headroom for GC pauses, retries and pool waits |
| `asyncResponseTimeout` | worker | 20–30 s | Longer buys little — the cross-pod sweep is 30 s anyway — and interacts badly with ingress idle timeouts |
| Worker parallelism | worker | one client instance per concurrent task | The only real parallelism dimension |
| Hikari pool | engine | **30 shipped.** Raise with sustained `hikaricp_connections_pending` > 0, and only after checking the database's `max_connections` | Sized from active threads; parked polls cost nothing here |
| Job executor pool | engine | **12 shipped.** Raise only on job pods, and raise the Hikari pool with it | Every job thread holds a connection, plus one for acquisition |
| Tomcat `threads.max` | engine | leave at 200 | Past the pool size it only deepens the queue in front of Hikari |
| Topic design | models | many narrow topics | `TOPIC_NAME_` is the only selective index on `ACT_RU_EXT_TASK` — one mega-topic degrades toward a scan |

**Worked example.** 100 tasks/s at 200 ms each needs 100 × 0.2 = **20 concurrent
executions**, so 20 client instances — not one client with `maxTasks: 20`. At
`maxTasks: 10` each client holds a batch ~2 s, so `lockDuration` wants ≈ 30 s, above
the 20 s default. That is 10 fetches/s and 100 completes/s against the pool, and 20
parked connections — nowhere near Tomcat's limits.

#### Reading the symptoms

**Contention between workers is silent.** When several workers race for the same
tasks, the loser does not get an error — the engine quietly drops the conflicting task
from that response. The symptom is **short batches**: you ask for 50 and repeatedly
get 3. That means too many workers chasing too little work, not a fault.

What to watch (§9.1 for the engine meters, the rest are Spring Boot's):

| Signal | Meaning |
|---|---|
| `hikaricp_connections_pending` > 0, acquire time rising | Pool saturated — the clearest external-task saturation signal |
| `hikaricp_connections_timeout_total` rising | Threads hitting the 30 s timeout; expect lock expiry and duplicates |
| `tomcat_threads_busy` near max | Completion rate exceeds thread capacity (should *not* track parked worker count) |
| High request *count* on `fetchAndLock` | Workers getting immediate empty responses — `asyncResponseTimeout` unset or too short |
| HTTP 500 on `fetchAndLock` | The registration queue overflowed; raise its capacity |
| `cadenzaflow.engine.activity.instance.start` − `.end` widening | Work entering activities and not leaving: tasks fetched but not completing |
| `cadenzaflow.engine.incidents.open` rising | Retries exhausted — the alert signal |

> There is **no external-task-specific meter** today: the `job.*` meters describe the
> engine's internal job executor, which is a different path entirely. The activity
> counters above are the closest proxy. Nor is the number of parked workers
> observable.

### 9.7 JavaScript script tasks

Script tasks with `scriptFormat="javascript"` are evaluated by GraalJS (Nashorn is
gone from the JDK). Each evaluation's polyglot context is closed when the
invocation finishes — the stock GraalJS bridge never closes them, which grows the
heap without bound under script-task load.

- Spin helpers such as `S(...)` work: the context stays open across the environment
  scripts and the user script of one invocation.
- Script results that are plain JavaScript objects or arrays are copied into Java
  maps and lists before the context closes.
- **Do not** store a raw JavaScript object with `execution.setVariable(...)`: it is
  serialized after the context has closed. Convert first — `S(JSON.stringify(obj))`
  or a Java type.
- Scripts run **interpreted**. As of GraalVM 25 in-process JIT of JavaScript needs a
  GraalVM JDK, and this image ships Temurin JRE 25. Short BPMN scripts are
  unaffected; JS-heavy workloads want a GraalVM-based image.

### 9.8 Building a local image

```bash
./mvnw -P docker clean package                     # build + Trivy scan (HIGH/CRITICAL fails)
./mvnw -Dmaven.test.skip -P docker,aws clean package # the AWS flavour
./mvnw -Dmaven.test.skip -P docker,azure clean package
```

Or straight from the release Dockerfile:

```bash
docker build -f Dockerfile_release --build-arg MAVEN_PROFILES=repackage,aws \
  -t local/opentmf-cadenzaflow:aws .
```

---

## 10. Out of scope

- **No local user administration.** Users, groups and memberships belong to the
  identity provider. The Admin UI shows them; it does not own them.
- **No password login.** SSO only.
- **No BPMN models.** The service runs the processes you deploy.
- **No business logic.** That belongs in external-task workers.
- **No second identity provider at once.** Token *validation* is multi-issuer; the
  *directory* is single-source by the engine's own contract.
- **No rate limiting or quota enforcement.** That belongs to the ingress layer.

---

## Changelog

See [CHANGELOG.md](CHANGELOG.md). Its release dates are **UTC**: the release-time guard
(`ci/changelog-release-date.sh`) expects `## [<version>] - <today in UTC>`, whatever the
zone of the machine that cuts.
