# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

### BREAKING CHANGES

- **The Entra deployment kit no longer sets `SERVER_FORWARD_HEADERS_STRATEGY=framework`.** A
  deployment that re-applies `deploy/entra/kubernetes.yaml`, or takes the kit's
  `opentmf-cadenzaflow.env` over again, moves to the web server's own handling of the
  `X-Forwarded-*` headers, which are then trusted only from an address inside
  `SERVER_TOMCAT_REMOTEIP_INTERNAL_PROXIES`. Its default is 10.0.0.0/8, 192.168.0.0/16,
  169.254.0.0/16, 100.64.0.0/10, fc00::/7, 172.16.0.0/12, ::1/128, 127.0.0.0/8 and fe80::/10.
  Where the Ingress controller sits outside those ranges, set the variable to the controller's
  range; otherwise redirect URLs carry the internal address and the Entra sign-in fails. A
  deployment that keeps its earlier copies of those files is unchanged.
  `SERVER_FORWARD_HEADERS_STRATEGY` is deprecated in Spring Boot 4.2.0; outside Kubernetes,
  behind a proxy, set `SERVER_REQUEST_HEADER_FORWARDED_STRATEGY=web-server` (the values are
  `web-server`, `framework` and `none`).

### Changed

- **Release workflow only:** the images are signed with cosign 3.1.7 (from 3.1.5). The command
  that verifies a signature does not change.

### Fixed

- **A release's SonarCloud gate and report describe the released commit**
  (CF-ITS-RELEASE-PAGES-ANALYSIS-NAMES-THE-RELEASE-SHA-1). The release read the gate of
  `develop`'s newest analysis, whatever commit that was: 1.6.0's described the merge before
  its tag, which was analysed twelve minutes after the release ran. The gate now finds the
  analysis whose revision is the tagged commit and reads that one; the report on the release
  page names the commit, the analysis and its date. The gate waits up to 20 minutes for the
  push build to analyse the commit (`SONAR_ANALYSIS_WAIT_MINUTES`); past that the release is
  refused by name and is dispatched again with its tag once the analysis is there.
- **The chain list scoped by a narrow root process no longer sorts every chain first**
  (CF-THE-SCOPED-INCIDENT-LIST-APPLIES-A-NARROW-ROOT-SCOPE-BEFORE-IT-SORTS-1).
  `GET /engine-rest/extensions/incident?rootCauseOnly=true&rootProcessDefinitionKeyIn=<keys>`
  tested each originating incident against the root scope while it sorted them all, so a key
  with few chains among many took as long as the whole list. The keys are now resolved to their
  definitions first, and a scope of up to 20,000 executions under its root instances is read
  from those definitions down before the sort; a wider one is still tested per chain, which is
  the fast shape for it. Two small queries per list call resolve and measure the scope. The
  chains, their count and their order are unchanged. A process definition deployed while a
  list call runs is in the next call's scope.
- **An engine counter no longer falls between two scrapes**
  (CF-AN-ENGINE-COUNTER-NEVER-GOES-DOWN-BETWEEN-TWO-SCRAPES-1). The engine's flush takes a
  pod's count out of memory before its rows are committed, so a scrape inside that gap read a
  lower `cadenzaflow_engine_*_total` than the scrape before, and `rate()` and `increase()` showed
  a spike of the whole total. The nine counters now publish the highest value read.
- **A sum of the engine counters over several pods was doubled.** Each pod published the rows
  of every pod on the database. Each pod now publishes only its own engine's count (its
  metrics reporter id) plus its unflushed count, so a sum over the pods is the real total. A
  pod that comes back under a new host name starts again from zero. All pods sharing one host
  name, or the engine's metrics switched off, fall back to the shared total (README §9.1).

### Added

- **`GET /cadenzaflow/v1/health` on the application port** answers `200` with exactly
  `{"status":"UP"}` to a token with a read role (`reader`, `writer` or `admin`), `401` without a
  token and `403` without a read role. `UP` means the service answers (the health group
  `status` holds `ping` only); it says nothing about the database, and no component or detail
  is shown. The probes stay on the management port. A deployment that writes its own
  `opentmf.security` block adds the `GET /health` rule in its own role names, or the path is
  refused (README §9.1).
- **`cadenzaflow.engine.counter.read.below.held`** (tag `meter`) counts the reads of an engine
  counter that came in below its published value, with one WARN line per meter per flush
  period. A flat counter while it rises means counts were lost or not yet flushed.
- **`cadenzaflow.login.refused`** (tag `reason`) counts the sign-ins the service refused: a
  token sign-in refused (`cross_origin`, `no_user_claim`, `not_user_token`,
  `invalid_id_token`), a session's token that could not be renewed (`reauthorize_expired`,
  `authorize_failed`), and a signed-in user the engine's identity provider does not know
  (`unknown_user`). Every reason starts at 0. Until now only the log showed a refusal.
- **`cadenzaflow.job.priority.index.valid`** is 1 if the job-priority index was present and
  valid when the pod booted and 0 if it was missing or invalid. Published only on PostgreSQL;
  on other databases the meter is absent (the index is not created there). The value is the
  state at the last boot: an index dropped or made invalid by hand afterwards keeps reading 1
  until the pod restarts, and at boot the service drops an invalid index and creates it again.
  It is set once, so a scrape costs no database query.

## [1.6.1] - 2026-12-31

A patch release of 1.6.0 that closes known vulnerabilities in the images. The engine stays
CadenzaFlow 1.2.5: no schema change, and no setting is renamed. Images only: the jar is not
published to Maven Central.

### Security

- **Tomcat 11.0.30** (from 11.0.27), which closes CVE-2026-118028 (critical). It comes with
  Spring Boot 4.2.1.
- **The images' system packages.** The newer `eclipse-temurin:25-jre-noble` ships libc6,
  libc-bin and locales with the fix of CVE-2026-136270; login and passwd are upgraded in place
  while the image is built (CVE-2026-150246). The Java runtime is 25.0.5.1 (from 25.0.5).

### Changed

- **Spring Boot 4.2.1** (from 4.2.0), and with it Spring Framework 7.1.1, Spring Security 7.2.1,
  Jackson 3.1.9 and 2.21.9, Logback 1.6.8, Micrometer 1.18.1 and the PostgreSQL driver 42.7.15.
- **openid-rbac-security 3.5.0** (from 3.3.0). No request is answered differently. The scrape
  endpoint has two new counters: `opentmf_security_requests_refused_total` (labels `reason` and
  `issuer`), the requests answered `401`, `403` or, for want of signing keys, `503`; and
  `opentmf_security_tokens_accepted_total` (label `issuer`), the bearer tokens that passed every
  check of their issuer. Access rules may name scopes as well as roles; nothing here uses that.
- **tmf630-toolkit 3.7.0** (from 3.6.0). The engine uses its paging and sort parsing only
  (`tmf630-toolkit-paging-sorting-core`), which behave as before.
- **The aws flavour:** AWS SDK 2.61.9 (from 2.59.8), aws-msk-iam-auth 2.4.1 (from 2.4.0) and
  aws-advanced-jdbc-wrapper 4.8.0 (from 4.7.0).
- **The azure flavour:** azure-identity-extensions 1.3.2 (from 1.3.1).
- **Build and tests only:** maven-surefire-plugin and maven-failsafe-plugin 3.7.0,
  maven-enforcer-plugin 3.8.0, maven-source-plugin 3.5.0, exec-maven-plugin 3.8.0,
  pitest-maven 1.31.1 and wiremock 3.13.3.
- **Release workflow and `docker` profile only:** the images are scanned with Trivy 0.77.0 (from
  0.76.2). The release workflow signs with cosign 3.1.5 (from 3.1.4) and pushes with its own token
  instead of a personal access token. The command that verifies a signature does not change.

## [1.6.0] - 2026-11-24

1.5.2 to 1.5.4 shipped as images only; this is the first Central release since 1.5.1. A jar
consumer coming from 1.5.1 reads the 1.5.2, 1.5.3 and 1.5.4 sections below as well.

### Added

- **The one-row-per-chain incident list can be scoped by the chain's root process**
  (CF-THE-ONE-ROW-PER-CHAIN-LIST-CAN-BE-SCOPED-BY-THE-CHAINS-ROOT-PROCESS-1).
  `GET /engine-rest/extensions/incident?rootCauseOnly=true&rootProcessDefinitionKeyIn=<keys>` lists the
  chains whose ROOT process instance (the top of the call tree) has one of the given definition keys,
  wherever the failure was raised, so a failure in a called process stays under its root's key; `offset`,
  `limit`, `X-Total-Count` and `Content-Range` count those chains. `processDefinitionKeyIn` keeps its
  meaning (the originating incident's own process) and both may be given. Without `rootCauseOnly=true`
  the new parameter is a 400.

- **Two retry markers for a group without a tenant or caller**
  (CF-INCIDENT-SELECTOR-NULL-IS-NOT-UNSCOPED-1). `POST /engine-rest/extensions/incident/retry`
  accepts `withoutTenant: true` (only incidents without a tenant) and `rootLevelOnly: true`
  (only incidents in the root BPMN itself, not in a called instance). A marker together with
  a value for the same key (`tenantId`, `calledFrom`) is a 400. An omitted key still means
  "any", as before.

- **The incident list can show one row per chain** (CF-INCIDENT-LIST-ONE-ROW-PER-CHAIN-1).
  `GET /engine-rest/extensions/incident?rootCauseOnly=true` returns only the originating incident of
  each chain, so a failure inside a call activity is one row instead of one per level, and `offset`,
  `limit`, `X-Total-Count` and `Content-Range` count chains. Every other filter still applies. Without
  the parameter (or with `false`) the list is unchanged.

- **The repository carries its licence file.** `LICENSE` holds the Apache License 2.0, the licence
  the pom already declares.

### Changed

- **The `aws` flavour takes aws-advanced-jdbc-wrapper 4.7.0** (from 4.6.0), and the integration tests
  take testcontainers-keycloak 4.4.1 (from 4.4.0). The wrapper is a runtime dependency of the `aws`
  image only; 4.7.0 adds opt-in plugins, keeps `efm2` as its default monitor, and detects the
  database dialect by fingerprint instead of ordered probing. testcontainers-keycloak is test-only;
  the tests keep their pinned Keycloak image.

- **tmf630-toolkit 3.6.0** (from 3.5.2). The engine uses only its paging and sort parsing
  (`tmf630-toolkit-paging-sorting-core`), which behave as before. The release's JPA fix for
  case-insensitive filters under a Turkish default locale does not reach the engine, which has no
  JPA filters, and the image runs with an English default locale. The one jar in the image changes
  its version.

- **GraalJS 25.6.5.1** (GraalVM polyglot, from 25.5.5.0.3), the engine that runs JavaScript script
  tasks and listeners. Every GraalVM module of the image moves to that one version together.

- **Spring Boot 4.2.0** (CADENZAFLOW-TAKES-THE-FRAMEWORKS-NEW-MINOR-AND-IS-RELEASED-WITH-TRAIN-9-1).
  From 4.1.2: Spring Framework 7.1.0, Spring Security 7.2.0, Micrometer 1.18.0 and Logback 1.6.6
  come with it; the engine stays CadenzaFlow 1.2.5. Boot 4.2.0 no longer manages janino, so the pom
  pins it at 3.1.12, the version 4.1.2 managed. The image's dependency list neither gains nor loses
  an artifact in any flavour; only versions move.
  Redirects to the image's own host keep an absolute `Location`: Boot 4.2.0 made relative redirects
  the default (`server.tomcat.servlet.use-relative-redirects`), and `application.yml` sets it to `false`.
  Every observation keeps its in-progress meter: Boot 4.2.0 turned the long-task timers
  `<observation>.active` off by default, and `application.yml` sets
  `management.metrics.observations.include-active-long-task-timer` to `true`, so the scrape keeps
  `spring_security_filterchains_active_seconds`, `spring_security_http_secured_requests_active_seconds`
  and `spring_security_authorizations_active_seconds`, as on 4.1.2.

- **The build runs on Maven 3.9.x, through a pinned Maven wrapper** (OTMF-CADENZAFLOW-PUSH-BUILD-USES-A-PINNED-MAVEN-WRAPPER-1).
  The repository carries the Maven wrapper (`./mvnw`, `mvnw.cmd`, `.mvn/wrapper/maven-wrapper.properties`),
  pinned to Maven 3.9.16 and checked against its sha256. The push build calls `./mvnw` instead of the
  runner image's own `mvn`, which is 3.10. The enforcer now requires `[3.9,3.10)` instead of a minimum
  of 3.9.0, so a build on any other Maven is refused with a message that names the range. Build locally
  with `./mvnw`. `ci/merge-openapi.py` fetches the engine's spec through the wrapper as well. The release
  image still builds inside its Maven 3.9.16 image. The build takes sonar-maven-plugin 5.9.0.7382
  (from 5.8.0.7211), which is build-only.

- **CI fails when the published API document is not the generator's output** (CF-OPENAPI-GENERATED-IN-STEP-1).
  `src/main/resources/openapi/openapi.yaml` is generated by `ci/merge-openapi.py` from the engine's spec
  artifact and `ci/openapi-service.yaml`. A new `openapi-generated` job runs `merge-openapi.py --check`
  on every push and PR and fails on either way the file drifts: an engine bump without a regeneration,
  or a hand edit of the generated file.

- **The engine pool is measured for sessions left idle in transaction** (ENGINE-JOBS-IDLE-IN-TRANSACTION-1).
  A Testcontainers stress IT runs a burst of engine jobs on the image's pool (auto-commit off, no Hikari
  `schema`) and samples `pg_stat_activity` at rest, under the burst and in the drain; no session may stay
  idle in transaction for 5 s or longer. Its control, with the 1.4.1 Hikari `schema` put back, must show
  such sessions, so the clean run is a measurement and not a blind spot. The procedure for a reading on a
  deployed stack is `docs/engine-idle-in-transaction-measurement.md`. Test and docs only.

- **The local Sonar floor is zero on develop again** (CF-SONAR-DEVELOP-ZERO-1). Eight code
  smells open on develop are fixed in code, each a minimal change with no suppression:
  the index-name string is built once instead of inside three log calls (S2629), the
  identifier pattern uses `\w` (S6353), the advisory-lock wrapper is a record (S6206), the
  OpenAPI resource marks its Spring constructor with `@Autowired` (S6829), a prose comment
  no longer reads as commented-out code (S125), and a test lambda makes one throwing call
  (S5778). No behaviour change.

- **Tests run on Testcontainers 2 throughout** (CF-TESTCONTAINERS-2-MODULES-1). The pom used the
  pre-2.0 artifact ids `postgresql` and `junit-jupiter` pinned at 1.21.4, which both versions
  goals report as newest, while the core `testcontainers` came in at 2.0.5 through the Spring
  Boot BOM and `testcontainers-keycloak`: a mixed major line. Now `testcontainers-postgresql`
  and `testcontainers-junit-jupiter`, versioned by the imported Spring Boot BOM (the
  `testcontainers.version` property is gone), and the ITs use
  `org.testcontainers.postgresql.PostgreSQLContainer` instead of the deprecated class. Test
  scope only; the image is unchanged.

- **The aws flavour takes the current AWS libraries** (CF-AWS-PROFILE-BUMPS-T9-1).
  `aws-msk-iam-auth` 2.3.9 → 2.4.0 and the AWS SDK v2 BOM (`awssdk.version`) 2.57.11 → 2.59.8,
  in the `aws` profile only. The BOM keeps every `software.amazon.awssdk` module on that one
  version in the -aws image. The base and -azure images are unchanged.

### Fixed

- **The engine starts on an existing schema under a Turkish default locale**
  (CF-THE-ENGINE-STARTS-ON-AN-EXISTING-SCHEMA-UNDER-A-TURKISH-LOCALE-1). The engine library
  lower-cases table names in the JVM's default locale; under `tr` the capital I of a name such as
  `ACT_RU_EXECUTION` becomes a dotless i, the existing schema is read as missing, and the start fails
  with "relation already exists". Both images now start the JVM with `-Duser.language=en -Duser.country=US`
  ahead of `JVM_OPTS`, and the integration tests run with the same option
  (`-Dengine.locale.guard=` turns it off). The user-token policy also compares the service-account
  prefix in the root locale, so a service-account token is refused a user's webapp session under
  any default locale.

- **A user and password inside an address are masked in the log**
  (OTMF-THE-ENGINE-IMAGES-MASKING-COVERS-A-PASSWORD-INSIDE-AN-ADDRESS-1). `https://user:password@host/...`
  was written in clear, in a message and in a stack trace, and so was the PostgreSQL driver's text
  for a data source address holding them (`UnknownHostException: user:password@host`, and
  `JDBC URL invalid port number: password@host` without a port). It is now `https://****@host/...`
  and `****@host`; the scheme, the host, its port and the path stay, and an at-sign in a path or a
  plain e-mail address is left alone. The three rules' values and masks are the shared masking
  library's, unchanged; its rule-class attribute is not carried.

- **A report group without a tenant or caller, posted back verbatim, retries that group only**
  (CF-INCIDENT-SELECTOR-NULL-IS-NOT-UNSCOPED-1). The report groups by tenant and caller, but a
  null `tenantId` or `calledFrom` in the retry dropped that filter, so a null-tenant group's
  selector also retried every tenant's incidents of that definition and activity, and a
  root-level group's selector also retried the called instances. The report now emits
  `withoutTenant: true` / `rootLevelOnly: true` on those groups, and the retry honours them.

- **An IBAN written in groups of four is masked whole** (CF-MASKING-GROUPED-IBAN-1).
  `DE89 3704 0044 0532 0130 00`, `NO93 8601 1117 947` and the same with an encoded blank (`%20`,
  `%2520`) had no rule of their own: other rules masked only some of the groups, and shorter IBANs
  stayed in clear whole. The regex is dnms-commons-masking's grouped IBAN rule byte for byte. The rule
  sits right after the compact IBAN rule, ahead of the phone and card rules, so neither can take part
  of an IBAN first (a German IBAN's `0044 0532 0130 00` reads like a phone number). The mask is the
  whole value, as for the compact form. Look-alikes (`PR42 adds more code`,
  `TS01 1234 5678 9012 order`) stay readable.

- **The published API document describes the embedded engine 1.2.5** (CF-OPENAPI-GENERATED-IN-STEP-1).
  `openapi.yaml` was not regenerated when the engine moved to 1.2.5: it still named 1.2.3 and lacked the
  process instance query's `withStartTimeInReturn` and the instance's `startTime`. Regenerated; no
  change to this service's own surface.

- **The CHANGELOG release-date guard reads the date in UTC** (CF-CHANGELOG-DATE-GUARD-UTC-1).
  `ci/changelog-release-date.sh` compared the heading with the machine's local date, so a
  cut prepared after local midnight east of UTC (1.5.4, 01:3x TRT) passed locally and failed
  the CI push build of the tag commit on its UTC runner. Release dates are UTC from now on.

- **An underscore after a value no longer leaves it in clear in the log**
  (CF-MASKING-UNDERSCORE-BOUNDARY-1). The card, IBAN, German phone and 12+-digit rules of
  `logback-masking.xml` ended the value with `\b`, and an underscore is a word character, so
  `DE89370400440532013000_kontoauszug.pdf`, `4111 1111 1111 1111_card`, `+4915112345678_tel`
  and `123456789012_acct` were written whole. Every released fragment (1.5.0 to 1.5.4) has it.
  The trailing guard is now "not followed by a letter or digit", strictly wider than `\b`; an
  underscore before a value was already masked, and the leading guards are unchanged.

- **A card written 4-6-5 or 4-6-4 and a phone number with separators are masked**
  (CF-MASKING-SHAPE-GAPS-1). No rule of `logback-masking.xml` matched them in any context:
  `3782 822463 10005` (American Express), `3056 930902 5904` (Diners), `+49 151 12345678`,
  `0049 151-1234 5678`, `+49 (0)151 12345678`, the national `0151 2738 4950`, `0151/27384950`,
  `0170-2738-4954`; and `+491512738 4950` / `01512738 4950` lost only their first group.
  Both shapes are dnms-commons-masking's own (its `pan` rule and its two spaced `msisdn` rules), so the two
  fragments match the same values; the phone rule keeps this file's wider leading guard. Over
  the masking tests' 119 strings the new rules change nothing else; a bare 4-6-5 digit group
  (`count 1234 567890 12345`) is masked too, as in commons.

## [1.5.4] - 2026-11-10

### Fixed

- **1.5.3 no longer fails to start in single-issuer mode with the shared sign-in on**
  (CF-ID-TOKEN-DECODER-BOOT-1). With `opentmf.security.jwk-set-uri` (one issuer, nothing
  pinned, no `audiences`) and `cadenzaflow.sso.login-page-url` set, the 1.5.3 default left
  the `X-ID-Token` check with no validator of its own. Spring refused that empty list, so
  `loginWithTokenFilterChain` could not be created and the pod crash-looped at startup.
  The check now keeps Spring's standard validation in that case (signature and expiry),
  exactly as `/engine-rest` does for that issuer. Deployments that pin issuers, such as
  VFDE, were not affected.

### Changed

- **exec-maven-plugin 3.6.4 → 3.7.0** (build only; it runs the CHANGELOG date guard and
  the image build helpers, and nothing it produces ships in the image).

## [1.5.3] - 2026-11-09

### Fixed

- **Cockpit's token sign-in works again where the shared page signs in with its own
  client** (CF-ID-TOKEN-AUDIENCES-1). 1.5.2 accepted an `X-ID-Token` only when its `aud`
  was the webapp registration's `client-id`. On Keycloak stacks the shared page signs in
  with the console's own client (e.g. `dnms-config-ui`), so its ID token names that client
  and 1.5.2 refused every such sign-in with 401 ("The aud claim is not valid").
  The default now accepts every ID token that 1.5.1 or 1.5.2 accepted, with no config
  change. The rule is per issuer: the API audiences `/engine-rest` accepts from it plus the
  registration's `client-id`. An issuer that declares no `audiences` gets no audience check
  here either, as on `/engine-rest`. Signature, issuer and expiry are checked as before.
  This widens nothing on `/engine-rest`: its own token check is unchanged, the session's
  identity comes from the access token, and the ID token is kept only as the logout's
  `id_token_hint`. A deployment that wants the check narrow can set the new
  `cadenzaflow.sso.id-token-audiences` (e.g. only its console client). A set list replaces
  the default on every issuer.

- **A token login behind an OIDC load balancer is no longer refused with 400**
  (CF-SSO-ENTRA-SHAPED-TESTS-1). The image's `server.max-http-request-header-size` is now
  `32KB`, up from `8KB`. The login request carries two JWTs. Behind an AWS ALB with OIDC it
  also carries the ALB's session-cookie shards: about 20 KB of headers in all, which Tomcat
  refused before the application saw it. The setting costs about 6 MB of header buffers at
  200 request threads (README 8.1); `SERVER_MAX_HTTP_REQUEST_HEADER_SIZE` overrides it.

## [1.5.2] - 2026-11-09

### Fixed

- **Cockpit's token sign-in accepts a real Entra ID token as `X-ID-Token`**
  (CF-ID-TOKEN-AUDIENCE-CLIENT-ID-1). Since 1.5.1, `POST /app/login-with-token` checked the
  ID token with the REST API's decoder, so it demanded the API audience from
  `opentmf.security.issuers[].audiences`. An Entra ID token's `aud` is the console's client
  id only, so every Entra sign-in was refused with 401 ("The aud claim is not valid"). The
  ID token now has its own check: the same issuers, keys, signature and expiry, with the
  webapp registration's `client-id` (`spring.security.oauth2.client.registration.oidc`) as
  its audience. A deployment that added that client id to `issuers[].audiences` as a
  workaround should remove it: it is no longer needed, and it lets the REST API accept
  tokens issued to the console. `/engine-rest` still refuses an ID token.

### Changed

- **AWS SDK BOM 2.57.10 → 2.57.11** (aws flavour only).

## [1.5.1] - 2026-11-06

### Added

- **The webapp can use the UIs' shared browser callback** (CF-SHARED-CALLBACK-1). New
  property `cadenzaflow.sso.shared-callback-url`; empty, the default, changes nothing. When
  set, Cockpit/Admin/Tasklist sign out to the bare shared URL with the end-session
  `state=cf.so:<path>`. With sign-in through it switched on (next entry), they also send it
  as `redirect_uri` on sign-in and on the token exchange, and their states start with
  `cf.` so the shared page can route the code back to `/login/oauth2/code/oidc`. A
  malformed value fails the boot. See docs/entra-azure-setup-and-testing-guide.md.

- **The shared callback is for sign-out only unless `cadenzaflow.sso.shared-callback-sign-in`
  is true** (CF-SHARED-CALLBACK-2, default `false`). Entra binds a redirect URI to one
  platform type, and Cockpit (Web, server-side redemption) cannot share the UIs' SPA URI. So
  on Entra, Cockpit keeps its own sign-in redirect URI and returns to the shared URL only on
  sign-out. Set sign-in `true` only where the provider has no platform types (Keycloak);
  only then do the sign-in redirect and the `cf.` state prefix apply. Sign-in `true`
  without a URL fails the boot.

- **Cockpit signs in through the shared page by token** (CF-SHARED-CALLBACK-3). New
  property `cadenzaflow.sso.login-page-url`; empty, the default, changes nothing. When it
  is set, an unauthenticated webapp request is redirected there with `returnTo`. The page
  posts its access token to the new `POST /cadenzaflow/v1/app/login-with-token`, which
  validates it exactly as `/engine-rest` validates bearer tokens and opens a fresh session
  (204 with the Cockpit URL; 401 for a refused token, 403 for a cross-origin call). It is
  an ordinary webapp session, capped by the new `cadenzaflow.sso.bearer-session-max`
  (default `PT8H`). An optional `X-ID-Token`, validated the same way, becomes the logout's
  `id_token_hint`; without it, sign-out goes without a hint. Only a delegated user token
  opens a session (`cadenzaflow.sso.bearer-login.user-token-only`, default `true`):
  client-credentials tokens (Entra `idtyp=app` or no `scp`, Keycloak `service-account-*`)
  answer 401. Rate limiting belongs to the ingress. On Entra, the registration then needs
  one SPA-type redirect URI per environment. (Tests: the ITs' own containers now get a
  10-minute startup timeout, so a slow build machine costs time, not a red build.)

- **`cadenzaflow.sso.bearer-login.user-claim`: the claim that names the Cockpit token
  login's user** (OPENTMF-CADENZAFLOW-BEARER-LOGIN-USER-CLAIM-1). It is for projects on a
  directory identity provider whose directory keys users on another claim than
  `/engine-rest` does, e.g. `email` with the Entra plugin (mail-keyed) while
  `/engine-rest` maps by `oid`. A token without the claim answers 401. The default, empty,
  changes nothing; with `plugin.identity.provider: token` it is not needed.

### Changed

- **PKCE (S256) on every webapp sign-in** (CF-SHARED-CALLBACK-1), with or without the
  shared callback. Keycloak and Entra accept it from a confidential client. There is
  nothing to configure.


- **Spring Boot 4.1.1 → 4.1.2.** Boot 4.1.2 itself manages Tomcat 11.0.27 and Jackson
  2.21.7 / 3.1.7, the versions that fix CVE-2026-65182 (Tomcat) and CVE-2026-68497
  (jackson-databind), so this project's own Tomcat and Jackson overrides are removed, as
  their pom comments said they would be. Tomcat stays at 11.0.27. Jackson goes from
  2.21.8 / 3.1.8 back to Boot's 2.21.7 / 3.1.7: a patch step on the same minors that is
  still on the fixed side of the CVE. Every version now comes from the Boot BOM again,
  with no overrides left.

- **AWS SDK BOM 2.57.1 → 2.57.3** (aws flavour only).

- **Versions** (CF-TRAIN8-VERSION-BUMPS-1 - a release bumps every dependency). Engine
  `cadenzaflow` 1.2.4 → 1.2.5 (upstream: the external-task client starter applies
  `order-by-create-time` / `use-create-time`; Cockpit skips only the permissions that are
  disabled; the unknown-directory-user NPE above is NOT fixed there - the wrapper's own
  guard stays). AWS SDK BOM 2.57.3 → 2.57.10 and aws-advanced-jdbc-wrapper 4.5.0 → 4.6.0
  (aws flavour only); azure-identity-extensions 1.2.10 → 1.3.1 (azure flavour only);
  GraalVM polyglot 25.4.4.1.1 → 25.5.5.0.3; tmf630-toolkit 3.5.1 → 3.5.2; build plugins
  jacoco 0.8.15 → 0.8.16, maven-enforcer 3.6.3 → 3.7.0, maven-surefire and maven-failsafe
  3.6.0 → 3.6.1, pitest-maven 1.30.1 → 1.30.2.

- **Build only:** the image gate's Trivy scanner 0.76.1 → 0.76.2 (release workflow
  and the `docker` profile); the release image's Maven build stage
  `maven:3.9.12` → `3.9.16`; workflow actions download-artifact 8.0.2, setup-java 6.2.0,
  upload-artifact 7.0.2, login-action 4.8.0, setup-buildx-action 4.4.1 and
  cosign-installer 4.1.3.

- **Images are signed and attested with cosign 3** (2.6.1 → 3.1.4, the estate's signing
  version). The signature and the per-architecture SBOM attestation are now Sigstore
  bundles stored as OCI referrers. To verify a 1.5.1 or later image, use cosign 2.6.5 or
  later; cosign 2.6.1 and older report "no signatures found". The `cosign verify` and
  `verify-attestation` commands in README §8.9 are unchanged, and cosign 3 still
  verifies earlier releases.

### Fixed

- **Cockpit no longer labels the signed-in user "null null"** (ENGINE-COCKPIT-USER-LABEL-NULL-1).
  With `plugin.identity.provider: token` the engine's one user carried no names. It now
  takes `given_name` / `family_name` from the login token (the shared page's bearer login
  or the server-side OIDC login); without them the label is `preferred_username`, then
  `email`, then `sub`, then the user id - never "null".

- **A signed-in user without the Cockpit (Admin, Tasklist) access grant gets a plain
  no-access page, not Spring's Whitelabel Error Page** (ENGINE-COCKPIT-FORBIDDEN-PAGE-1).
  The engine webapp's 403 under `/app/**` now renders a page that names the application,
  the group(s) that may open it (the engine's administrator groups, i.e.
  `administrator-group-name`) and a sign-out link to `/logout`. Every other error keeps
  Boot's default page.

- **Base image moved to `eclipse-temurin:25-jre-noble@sha256:a98128a5…` (25.0.5_8)**, which
  moves the JRE from 25.0.4.1 to 25.0.5. The new base closes CVE-2026-111497 (libbrotli1
  1.1.0-2ubuntu0.1, HIGH). It still ships apt/libapt-pkg6.0t64 2.8.3, so CVE-2026-109518
  (HIGH) is closed **as an exception to the house rule (C-2037 b), for that CVE only**:
  both Dockerfiles upgrade apt and libapt-pkg6.0t64 in place to 2.8.4ubuntu0.1
  (`apt-get install --only-upgrade apt libapt-pkg6.0t64`), with no `.trivyignore` entry.
  The line goes again with the next base digest that ships the fixed apt.

- **A signed-in user unknown to the identity provider gets 401, not 500**
  (OPENTMF-CADENZAFLOW-UNKNOWN-DIRECTORY-USER-401-1). The engine webapp's
  ContainerBasedAuthenticationFilter looked the user up, got null and failed with an NPE
  (upstream, cadenzaflow-webapp-jakarta 1.2.4). The wrapper's OAuth2AuthenticationProvider
  now answers "not authenticated" for such a user, so the webapp responds 401. It asks the
  directory once per session. This affects `plugin.identity.provider: keycloak` and
  `entra`, for both the server-side login and the token login; `token` was never
  affected.

- **Four SonarCloud findings in the CF-3 code**: an identical `getName()` override was
  removed, an eager WARN argument list is now guarded, an unused catch variable became
  `_`, and a test assertion was put into expected/actual order.

## [1.5.0] - 2026-10-21

### Added

- **The standalone ACL closes the identity and authorization endpoints**
  (CF-STANDALONE-IDENTITY-ACL-DEFAULT-1; the config half of pentest finding V02 —
  standalone defaults only, a deployment that activates a profile still authors its own
  ACL, §3.5). Eleven `admin`-only rules land in `config-security.yml` ABOVE the
  `/engine-rest/**` wildcards (first match wins): `GET` on `/user`, `/group`,
  `/identity` and `/tenant` — behind the wildcards alone, any `reader` token enumerated
  every user the identity provider knows — and all four methods on `/authorization`,
  which any `writer` token could previously edit over plain REST. The identity rows are
  GET-only because the identity providers are read-only and writes there already fail
  in the engine. The `/engine-rest/external-task/**` whitelist entry is deliberately
  untouched (worker polling, §3.3).

- **A third identity provider: `plugin.identity.provider: token`**
  (CF-TOKEN-IDENTITY-PROVIDER-1; closes pentest finding V02 by design — an OPTION, the
  default stays `keycloak`). No directory behind it: the engine's one user is the
  signed-in principal, groups are the token's authorities (Entra App Roles
  recommended; a configurable `authority-prefix` strips converter prefixes), passwords
  never check, tenants are empty, and the configured `administrator-group-name` is
  registered and granted ALL on every resource at boot exactly like the directory
  plugins, so the restart self-heal and the admin-authorization guard keep working.
  User enumeration is impossible by construction and no `User.Read.All`/Admin-API
  credentials are needed. Trade-offs in README §8.3: Admin pages show only yourself,
  authorizations are typed by hand, Tasklist cannot search users, off-request threads
  see nobody.

- **The administrator group can no longer lock itself out** (CF-ADMIN-AUTHZ-GUARD-1;
  pentest finding V01). A new engine plugin replaces the authorization service with a
  guarded subclass: saving an EXISTING authorization whose stored group is one of the
  engine's admin groups is refused when the update changes its group, resource,
  resource id or permissions, and deleting such an authorization is refused outright —
  both with `AuthorizationException` ("the administrator group's own authorizations
  are protected"), which the engine REST layer answers as 403. Creating new grants for
  the admin group stays allowed (the restart self-heal's own path, which remains the
  safety net), a no-op save passes, and every other group and user grant is untouched.
  The guard covers all entry points — the webapp's `/api`, `/engine-rest`'s
  authorization resource and the Java API — because all three go through the same two
  service methods, and it reads the admin groups at call time, so identity plugins
  registering their configured administrator group at boot are honored.

- **The fresh-database boot race is now pinned by the suite**
  (CF-SCHEMA-CREATE-FRESH-RACE-IT-1, test-only). Two engines boot concurrently against
  a schema no engine has ever touched — the camunda/camunda-jobs first-boot incident
  that the 1.4.2 advisory-lock wrap serializes; unserialized, the recorded proof run
  dies with ENGINE-03015 ("act_ge_property … already exists") exactly as window B did.
  The IT asserts both boots succeed, exactly one `schema.version` row and one complete
  table set come out, the service-owned index is valid, and both boots log the 1.4.2
  lock-acquisition line. No runtime change.

### Fixed

- **Two replicas booting together can no longer deadlock between the schema lock and
  the index build** (CF-FRESH-RACE-METADATA-FLAKE-1; caught by the fresh-race IT on CI
  run 39504862831). The schema-operations wrap and the `act_idx_job_priority` build
  shared one advisory key — and `CREATE INDEX CONCURRENTLY` waits for every open
  transaction, so a build holding the key while a peer's schema-operations transaction
  queued on it was a deadlock by construction: Postgres killed the queued boot with
  "deadlock detected", and the plugin then "proceeded unserialized" on an aborted
  transaction, dying as a misleading ENGINE-03018. The index build now serializes on
  its own key (`CF_IDX_1`; its waiters hold no open transaction, so no cycle exists),
  and a failed schema-lock acquisition now FAILS the boot with the real cause instead
  of continuing — outcome-unchanged (the boot already died), but true and immediate.

- **The CI Sonar report script no longer follows a path argument out of the
  workspace** (CF-SONAR-REPORT-PATH-1; SonarCloud S8707 × 2, the repo's only open
  vulnerability findings — both in this CI helper, which never ships in the jar or
  the images). `sonar-report.py` now resolves its two JSON path arguments against
  the working directory and refuses anything that escapes it; the workflows' own
  calls (workspace-relative `status.json`/`measures.json`) are unchanged. No Python
  test harness exists in this repo; the fix is proven by direct invocation (normal
  render intact, `../` and absolute escapes refused with exit 1).

### Changed

- **AWS SDK BOM 2.56.0 → 2.57.1** (aws flavour only).

- **Jackson 2.21.7 → 2.21.8 and 3.1.7 → 3.1.8**, the newest patches of the minors
  Spring Boot 4.1.1 is built against. The pins themselves stay (the Boot BOM still
  resolves 2.21.5 / 3.1.5, which carry CVE-2026-68497); 2.22.x / 3.2.x stay out by the estate
  minor-line rule — see the pom comment at `jackson-2-bom.version`.

- **Build only:** the image gate's Trivy scanner 0.76.0 → 0.76.1 (release workflow
  and the `docker` profile).

## [1.4.3] - 2026-10-16

### Fixed

- **Release images now carry the commit they were built from.** The 1.4.2 entry below
  says the images stamp `org.opencontainers.image.revision`; on the published 1.4.2
  images (`1.4.2`, `1.4.2-aws`, `1.4.2-azure`) that label is **empty**, because the
  release workflow never passed `APP_COMMIT` to the build. Local `docker`-profile
  builds were fine. The release build now passes the checked-out source commit and
  the repository URL, and a new **provenance label guard** reads the labels back from
  each pushed image and fails the build leg, before any tag is written, when
  `image.revision` is not exactly the source commit. The 1.4.2 images cannot be
  relabelled in place; consumers that need the commit should resolve the 1.4.2 tag
  (`671719e`) or pin by digest.

- **Release images no longer report `org.opencontainers.image.version=24.04`.** That
  value was inherited from the Ubuntu base image on every release so far. The release
  workflow now sets it to the release tag, and the same guard checks it.

## [1.4.2] - 2026-10-16

### Changed

- **The engine's schema is now stated once, as `cadenzaflow.schema`, and must be the
  JDBC URL's `currentSchema` (estate decision #117).** Previously the image defaulted
  `spring.datasource.hikari.schema: cadenzaflow` and derived the engine's
  `schema-name` and table prefix from it, so the schema was applied three ways at
  once (pool `setSchema`, URL `currentSchema`, prefix-qualified SQL) and deleting the
  property failed boot on unresolved placeholders. Now one dedicated property —
  `cadenzaflow.schema`, env `CADENZAFLOW_SCHEMA`, default `cadenzaflow` — feeds both
  `cadenzaflow.bpm.database.schema-name` and the `schema + '.'` table prefix the
  engine insists on ("When setting a schema the prefix has to be schema + '.'" — a
  prefix-less stated schema does not boot), the Hikari schema default is gone, and a
  **boot guard** refuses to start, before any DDL runs, when `current_schema()`
  differs from the stated name. That guard is what makes the split paths safe: the
  engine's own DDL is unqualified and lands in the connection's `currentSchema`,
  runtime SQL is prefix-qualified, and a URL whose `currentSchema` is missing or
  names another schema now dies loudly at first boot instead of creating tables in
  the wrong place. **Migration:** deployments that set
  `SPRING_DATASOURCE_HIKARI_SCHEMA` or `CADENZAFLOW_BPM_DATABASE_TABLE_PREFIX`
  replace both with `currentSchema=<schema>` on `SPRING_DATASOURCE_URL` plus an
  explicit `CADENZAFLOW_SCHEMA: <schema>` (the jar default is a safety net, not the
  contract). Cross-repo consequence: the dnms-deploy chart comment describing the
  1.4.1 jar-internal derivation (`services/camunda/values.yaml` and
  `services/camunda-jobs/values.yaml`) is stale once this ships and needs its
  follow-up rewrite there.

- **CadenzaFlow engine 1.2.3 → 1.2.4.** `GET`/`POST /engine-rest/process-instance`
  can now sort by start time (`sortBy=startTime`), and with
  `withStartTimeInReturn=true` each result carries its `startTime` (one history
  lookup per page; without the flag the response is unchanged). The engine's schema
  scripts and schema-creation code are unchanged, so no database migration.

- **Dependency and plugin updates** (every update the versions goals proposed, taken in
  this release except Jackson, which stays on the newest patch of the 2.21 / 3.1
  minors Spring Boot 4.1.1 is built against): Tomcat 11.0.26 → 11.0.27 (the override
  is still needed, because Boot 4.1.1 still pins 11.0.24); tmf630-toolkit 3.4.0 → 3.5.1;
  AWS flavour: AWS SDK 2.55.6 → 2.56.0 (lifting the 1.4.1 hold) and
  aws-advanced-jdbc-wrapper 4.4.0 → 4.5.0; Azure flavour: azure-identity-extensions
  1.2.9 → 1.2.10. Build only: maven-jar-plugin 3.5.1, pitest-maven 1.30.1,
  testcontainers-keycloak 4.4.0, central-publishing-maven-plugin 0.12.0; the image
  gate's Trivy scanner 0.74.0 → 0.76.0 (release workflow and the `docker` profile).

### Added

- **The job-acquisition priority index is now created by the engine itself, on the very
  first boot.** Priority-ordered job acquisition (`jobExecutorAcquireByPriority`) sorts
  every acquisition on `ACT_RU_JOB.PRIORITY_`, a column the engine's stock schema leaves
  unindexed — until now the index had to be added by the deployment, which could only
  land it *after* the engine's first boot had created the table. A new
  `JobPriorityIndexPlugin` creates `act_idx_job_priority ON act_ru_job (priority_ DESC,
  duedate_)` in `postProcessEngineBuild`, unconditionally on PostgreSQL: on its own
  autocommit connection (`CREATE INDEX CONCURRENTLY` refuses a transaction block), under
  a `pg_advisory_lock` so replicas booting together serialize, dropping an
  `indisvalid=false` leftover from an interrupted concurrent build first (such an index
  satisfies `IF NOT EXISTS` and would otherwise be kept silently), and reading
  `indisvalid` back. Any failure is a WARN naming the index, schema and SQLState — the
  index is an optimization, never a boot gate. Non-PostgreSQL databases are skipped.
  Unconditional is safe: the executor's lock/unlock updates leave the indexed column
  values unchanged, so PostgreSQL keeps them HOT (measured 97.9% with or without the
  index); only duedate-changing retry-backoff updates — the failure path — pay for it.
  A deployment that created the index by other means keeps working: the names match and
  the create is idempotent. From this version on, a deployment can retire its own
  index-creation step (an init job, or a manual `CREATE INDEX CONCURRENTLY` on a managed
  database) — the right deploy gate is a read-back that `pg_index.indisvalid` is `t` for
  exactly one `act_idx_job_priority` in the engine's schema.

- **Two engine replicas can now boot concurrently against an empty database.** The stock
  engine runs its schema create/update with no lock of any kind, so simultaneous first
  boots race the DDL. The same plugin wraps the engine's schema-operations command with a
  `pg_advisory_xact_lock` on the same key, serializing `DbSchemaUpdate` across replicas
  on PostgreSQL. On other databases, and if the lock itself cannot be taken, schema
  operations proceed exactly as before. Every PostgreSQL boot logs
  `schema DDL advisory lock acquired after N ms` at INFO once the lock is held, so an
  operator can see the serialization: the replica that waited for a peer's schema
  create shows a wait well above zero, and a missing line next to the existing
  "proceed unserialized" WARN means the boot ran without the lock.

- **The images now carry OCI provenance labels** (DNMS template convention). Both
  Dockerfiles stamp `org.opencontainers.image.revision` and
  `org.opencontainers.image.source` from the `APP_COMMIT`/`APP_SOURCE` build args —
  the `docker` profile passes them from the `app.commit`/`app.source` pom properties
  (`-Dapp.commit=$(git rev-parse HEAD)`; empty when not passed) — so deployment
  tooling can verify which commit an image was built from.

- **The jar manifest now carries the default implementation entries**
  (`addDefaultImplementationEntries` on the jar plugin), so `Implementation-Version`
  names the pom version — provenance of the same kind as the image labels, and what
  the estate's fat-jar guard compares against to catch a stale jar before it ships.

### Security

- **CVE-2026-84782 (openssl, HIGH) closed at the image.** Both Dockerfiles now pin
  `eclipse-temurin:25-jre-noble` by digest
  (`sha256:d9a39a23634650173f1e2bbc176227af9728587ecf0f4b62d53e9355cd7a19ab`), which
  ships `libssl3t64 3.0.13-0ubuntu3.16` — noble's fixed version per the Ubuntu CVE
  tracker (the package is `libssl3t64` on noble, so jammy's fixed `libssl3` version
  numbers do not transfer). No `.trivyignore` entry, no `apt-get upgrade`: the fix
  rides the base pin and moves with the next base bump.

## [1.4.1] - 2026-09-29

### Security

- **The images no longer carry CVE-2026-68497 (HIGH) in jackson-databind.** Spring Boot
  4.1.1 manages Jackson 2.21.5 and 3.1.5, both affected; 1.4.0's images shipped them in
  every flavour, because the advisory was published after that release's scans. Jackson
  is now pinned to 2.21.7 and 3.1.7 ahead of the Boot BOM, and the per-flavour Trivy scan
  of this release finds no HIGH or CRITICAL. Nothing else changes: same engine, same API,
  same configuration — a drop-in replacement for 1.4.0.

## [1.4.0] - 2026-09-28

### BREAKING CHANGES

- **The grouped incident report no longer merges definition versions: each version is
  its own group, with its own counts.** `GET /engine-rest/extensions/incident/groups`
  used to fold every deployed version of a BPMN into one entry, keeping only the list
  `processDefinitionVersions` — how many incidents each version carried was lost, so
  "is the fix in v9 working, or is v8 still failing?" could not be answered from the
  report. The grouping columns are now `processDefinitionKey`,
  `processDefinitionVersion`, `activityId`, `incidentType`, `tenantId` and `calledFrom`,
  stated explicitly in the OpenAPI document. For a client this means:
  - `processDefinitionVersions` (array) is replaced by `processDefinitionVersion`
    (integer). A task failing in two versions now comes back as **two** entries; a
    client that summed or displayed one entry per task must group them itself.
  - `rootProcessDefinitionKey` is removed from each entry — it only repeated the
    report's required query parameter. It stays in each entry's `selector`, which the
    retry needs.
  - Each `selector` now carries `processDefinitionVersion`, so a selector posted back to
    `POST /engine-rest/extensions/incident/retry` verbatim retries **that version only**.
    A retry of every version is still possible by omitting the field from a
    hand-written request.
  - `processDefinitionName`, `activityName`, `activityType` and `sampleMessage` now come
    from the entry's own version, no longer from the newest version present.

### Added

- **The API document is served by the running service, without a token**, at
  `GET /engine-rest/extensions/openapi.yaml` (`application/yaml`), so a client fetches
  the contract of exactly the version it is talking to instead of looking it up in the
  repository. The document moved from `docs/openapi.yaml` to
  `src/main/resources/openapi/openapi.yaml` (still generated by `ci/merge-openapi.py`).
  The path is in the standalone whitelist; **a deployment that authors its own
  `opentmf.security.whitelist` must add `/engine-rest/extensions/openapi.yaml` to it** to
  serve the document anonymously — otherwise the `/engine-rest/**` GET rule applies.

### Changed

- **A path nothing serves now answers `404` for every caller, before authentication —
  except under `/engine-rest/**`, which is unchanged.** openid-rbac-security 3.0.0 → 3.3.0
  brings the library's fixed status matrix (3.1.0): on paths Spring MVC dispatches, an
  unknown path is `404` and an unimplemented method `405` (no `Allow`), and only an
  existing path and method reach `401`/`403`. Before, `GET /cadenzaflow/v1/anything`
  answered `401`; now `404`. Measured on this service: the engine REST API and this
  service's extensions are served by Jersey, which the matrix does not see, so an
  unknown `/engine-rest/…` path still answers `401` to an anonymous caller; and an
  unexposed actuator path on the management port also still answers `401` there.
  If you alert on `401` for application-port paths outside `/engine-rest`, add `404`.
- **A signing-key outage no longer turns every request into a `500`.** Same bump
  (3.2.0): each trusted issuer's keys are loaded at startup and refreshed in the
  background, served from cache through an identity-provider outage (up to 24h by
  default), and an issuer whose keys were never obtained answers a typed `503` with
  `Retry-After` instead of a `500`; a bad or expired token still answers `401`. The fetch
  now honours `HTTPS_PROXY`/`HTTP_PROXY`/`NO_PROXY` from the environment, which Java
  ignored before: a deployment that exports `HTTPS_PROXY` but reaches its identity
  provider directly must list that host in `NO_PROXY`. From 3.3.0 the Prometheus scrape
  carries `opentmf_security_jwks_*` meters per issuer (keys loaded, key age, fetch
  failures), and the opt-in `opentmf.security.jwks.readiness: true` takes the pod out of
  readiness while its keys are unavailable instead of serving `503`s.
- Tomcat 11.0.25 → 11.0.26, GraalJS 25.3.4.1 → 25.4.4.1.1 (JavaScript script tasks), AWS
  SDK 2.54.14 → 2.55.6 with every `software.amazon.awssdk` module on that one version and
  aws-msk-iam-auth 2.3.8 → 2.3.9 (`-aws` flavour), tmf630-toolkit 3.1.1 → 3.4.0 (its
  changes are to attribute filtering, which this service does not use; paging and
  sorting behave as before).

### Fixed

- **`minIncidents` no longer hides groups whose incidents are spread across versions.**
  The filter was applied to each version separately *before* the versions were merged,
  so a group of 2 incidents on v7 and 1 on v8 disappeared under `minIncidents=3`
  although the report would have shown it with 3. With per-version groups the filter
  applies to exactly the entries the report returns.

## [1.3.0] - 2026-09-09

### BREAKING CHANGES

- **A deployment that activates any Spring profile now owns `opentmf.security` entirely.**
  Everything this image ships that a *deployment* ought to decide — the whole
  `opentmf.security` block (issuer, `user-claim`, both ACLs) and the role-bearing actuator
  settings — is now published only under a `standalone` profile, activated by
  `spring.profiles.default: standalone`. Set `SPRING_PROFILES_ACTIVE` to anything and this
  image contributes **nothing** to those properties.

  **If you set profiles and relied on the image's defaults, you must now supply your own.**
  With neither `opentmf.security.jwk-set-uri` nor `opentmf.security.issuers` present,
  openid-rbac-security refuses to start — so this fails in the safe direction rather than
  serving unauthenticated. ⚠ But it fails at **boot**, where no render-time gate can see it:
  bring up one instance before trusting a green pipeline.

  **A bare `docker run` keeps its security defaults.** With no profile active, `standalone`
  activates itself and `opentmf.security` is what 1.2.3 served.

- **The bare image changes in one respect: anonymous log-level writes are closed.**
  Stated here, and not only under Security below, because it is the one change that reaches
  a reader who concludes "we activate profiles, so the rest of this does not affect us".
  Until 1.2.3 a tokenless `POST /actuator/loggers/<logger>` on the management port returned
  `204` and changed the level — measured, not inferred. Reading a level now requires a valid
  token and changing one requires `admin`, in standalone exactly as in a deployment. If you
  script log-level changes against port 16000 without credentials, that stops working.

### Security

- **The image no longer decides who may call a deployment.** `config-security.yml` was
  imported unconditionally, so a deployment that mounted no security block of its own was
  silently governed by this image's ACL, written in role names (`reader`/`writer`/`admin`)
  that mean nothing to it — with no signal that it had happened. Measured on the DNMS
  platform chart: `/actuator`, `/actuator/metrics` and `/actuator/loggers` all answered
  **200 anonymously** on the management port because of it.

  Worth stating precisely, because a first analysis got it wrong: Spring binds a list from
  the highest-precedence source that defines it — **lists replace, maps merge per key**.
  A deployment that writes its own block therefore always overrode this one cleanly. The
  defect was never a hybrid list; it was that *not writing one* silently inherited ours.
  The fix removes the image as an author instead of relying on consumers to remember.

- **Anonymous log-level writes are closed.** `/actuator/loggers` and `/actuator/loggers/**`
  were whitelisted while `management.endpoint.loggers.access` is `unrestricted`, and that
  pair permitted an **unauthenticated write**: a tokenless
  `POST /actuator/loggers/org.cadenzaflow` returned `204` and moved the level from INFO to
  TRACE. That is not a read-only act here — README §9.2 documents DEBUG on jersey's
  `LoggingFeature` as the way to log request and response bodies.

  Both paths are dropped from the standalone whitelist and a
  `POST /actuator/loggers/** → admin` rule takes their place. Reading a level now needs a
  valid token (unlisted paths fall back to `management.other-endpoints`, `AUTHENTICATED`);
  changing one needs `admin`. `loggers.access` deliberately stays `unrestricted` —
  `read_only` would disable the endpoint's write side outright and leave the rule nothing to
  authorise, which is the wrong fix for the same defect. **This part changes standalone
  behaviour too**, and is the one way a bare `docker run` differs from 1.2.3.

- **`/actuator/env` values stay masked for a deployment.** The role list naming this
  project's vocabulary is now standalone-only. Gating only the roles would have been
  *looser* than 1.2.3, not safer: Spring Boot reads an empty `roles` list as "every
  authenticated user is authorized", so `show-values: when_authorized` would have exposed
  unsanitized values — datasource credentials among them — to any authenticated caller that
  reached the endpoint. The whole `management.endpoint.env` block is gated instead, leaving
  Boot's own default of `show-values: never` in force until a deployment opts in.

### Changed

- `/actuator/info` is no longer in the standalone management whitelist. This image does not
  expose that endpoint, so listing it only widened the description of the unauthenticated
  surface without enabling anything.

- `docs/identity-provider-analysis.md` carried a claim that no Entra ID identity provider
  "exists in the ecosystem", which stopped being true when `cadenzaflow-entra-identity-4`
  shipped in the pom and in the image. It misled a reader this week; it now says what
  actually shipped.

## [1.2.3] - 2026-09-06

### Security

- **Personal data and card numbers reached by a URL-encoded `+` are masked again.**
  1.2.2 taught the auth, JWT and grouped-PAN rules to accept an encoded *separator*
  (`%20`), but every value rule still began with a plain `\b`. A word boundary cannot
  fire when the preceding character is a word character, and percent-escapes end in
  word characters — `%20` in `0`, `%2B` in `B` — so any value reached through an
  encoded request line sat behind a boundary that never existed.

  Two things escaped, and the second matters more than the first:

  - **German phone numbers written with an encoded `+`** (`?msisdn=%2B491701234567`,
    and the double-encoded `%252B` form) were logged verbatim. This is not covered by
    the deliberate e-mail divergence, which trades a bounded risk for keeping the
    *actor* readable: a customer's MSISDN in a process-variable dump has no actor to
    preserve.
  - **Card numbers behind an encoded `+`** (`?pan=%2B4111111111111111`) were logged
    verbatim. The 12-digit-run rule is this service's stricter PAN net, and the encoded
    prefix defeated it outright — so the gap was not limited to phone numbers, which is
    how it was first reported.

  All seven value rules now share one leading guard,
  `(?:(?<![A-Za-z0-9])|(?<=%[0-9A-Fa-f]{2})|(?<=%25[0-9A-Fa-f]{2}))`, so any complete
  percent-escape is accepted as a boundary. The phone rule additionally takes the
  platform fragment's `(?:\+|%(?:25)?2[Bb]|00)` prefix alternation, and the key=value
  rule accepts an encoded `=`.

  **What deliberately did not change:** the guard still refuses a value glued to a word,
  so `abc491701234567` stays unmasked. That boundary is what keeps process-definition
  keys and epoch-milli timestamps out of the mask, and a test pins it so a later widening
  has to argue with a failing build. Template 1.0.8's `+`-stripped MSISDN rule was
  **declined**: the digit-run rule already covers a bare `491…`/`905…` number, now behind
  an encoded prefix too, so adopting it would import its stated false-positive rate for
  coverage this service already has.

  Field-name path masks were never affected. One test per vector per rule; all of them
  fail against the 1.2.2 file.

## [1.2.2] - 2026-09-06

### Fixed

- **The service logs again.** Every release from 1.0.0 through 1.2.1 shipped a
  `logback-spring.xml` that selected its root appender with
  `<if condition='isDefined("KUBERNETES_SERVICE_HOST")'>`. Logback 1.5's `IfModelHandler`
  ignores the `condition` **attribute** — it branches only when a `<condition class="…"/>`
  **element** has pushed a branch state — so neither the `<then>` nor the `<else>` ever
  ran and the root logger was left with an **empty appender list**. The result is the
  worst shape a logging defect can take: the application starts, serves traffic and
  reports healthy, while writing nothing at all. The only trace is two status lines on
  stderr (`The 'condition' attribute in <if> element is deprecated`, then `Appender named
  [JSON] not referenced. Skipping further processing.`) among the JVM's own startup noise.
  It is **not** the familiar missing-janino case: janino and commons-compiler are on the
  runtime classpath, and the configuration failed anyway.

  If you run any earlier version and have not mounted your own logback file via
  `LOGGING_CONFIG`, **you have no application logs** — not sparse logs, none — and the
  gap covers the whole life of that deployment. There is nothing to recover; the events
  were never written. Operators who did mount a file were unaffected, and that mount
  stays valid after this release.

  The appender is now chosen by plain variable substitution
  (`<appender-ref ref="${LOGGING_APPENDER:-CONSOLE}"/>`), with both images setting
  `LOGGING_APPENDER=JSON` and an unset variable falling back to the console. No
  conditional machinery is involved, so there is no branch left that can decline to
  execute. `LogbackAppenderSelectionTests` asserts that the shipped file attaches an
  appender to the root logger in every selector state; it fails against the 1.2.1 file.

### Security

- **Credentials in a request line are masked again, whatever separates them from the
  scheme.** The auth-scheme rule in `logback-masking.xml` required literal whitespace
  after `Bearer`/`Basic`. A credential that reaches the log inside a **request line**
  rather than a header is URL-encoded, so the separator is `%20` — or `%2520` when
  something double-encodes, or `+` in a query string — and the rule simply did not match.
  The bare-JWT rule could not cover the gap either: it was anchored with `\b`, and `%20`
  ends in the word character `0`, so no boundary existed where the token began.

  What actually escaped depends on the credential, and the distinction matters when
  judging exposure:

  - **`Basic` credentials and opaque (non-JWT) bearer tokens leaked in full.** Neither
    has a second `eyJ` for the JWT rule to catch, so the entire secret was written
    verbatim.
  - **JWTs leaked only their header segment** (`{"alg":…,"typ":…}` — no secret). Their
    payload and signature were masked by accident: a JWT's payload segment also starts
    with `eyJ` and is preceded by a dot, so the bare-JWT rule matched *there*. This is
    why the defect looked mild in JWT-shaped samples while opaque credentials were
    leaking whole.
  - **Card numbers separated by `%20`** were matched by neither the grouped-PAN rule
    (which expected a space or hyphen) nor the digit-run rule (which the encoding broke
    up), so they leaked too.

  Both the auth rule and the grouped-PAN rule now accept `%20`, `%2520` and `+` as
  separators, and the bare-JWT rule's `\b` is replaced by an explicit set of lookbehinds.
  A plain `(?<![A-Za-z0-9])` guard is deliberately *not* what shipped: it excludes `0`,
  the very character `%20` ends in, and so fails to fix the case it is aimed at — the
  encoded separators are spelled out as their own alternatives instead. One test per
  separator per credential shape; all of them fail against the 1.2.1 file.

  The bare-JWT rule is consequently ahead of the shared platform fragment
  (`dnms-service-template` 1.0.7), which still anchors that rule with `\b`; the
  divergence is recorded in `logback-masking.xml` and is to be resolved in the template
  rather than kept here.

  Scope, so this is not over-read: only the value-regex net was affected. The field-name
  path masks (`password`, `authorization`, `access_token`, …) always worked, so
  structured and MDC credentials were never exposed by this. The deliberate divergences
  from the platform fragment are untouched — no e-mail value regex (the address is the
  Camunda actor id on every audit line), whole-value IBAN, and the 12-digit run.

## [1.2.1] - 2026-09-03

### Security

- **The images no longer carry CVE-2026-65182.** Embedded Tomcat moves from 11.0.24
  (what the Spring Boot 4.1.1 BOM pins, and what 1.2.0 and 1.1.5 ship) to 11.0.25,
  which closes three CRITICAL findings in `tomcat-embed-core` — CVE-2026-65182 among
  them, a security-constraint bypass. No Boot GA pins the fixed line yet, so the pom
  overrides the BOM with explicit `dependencyManagement` entries for the three
  `tomcat-embed-*` artifacts, declared before the BOM import; a `tomcat.version`
  property alone would be silently ignored under a BOM import. The override is
  marked for removal once a Boot GA manages 11.0.25 or later. A deployment on 1.2.0
  or 1.1.5 should move to this release; nothing else changes.

## [1.2.0] - 2026-09-02

### Added

- **An operator can now see what is broken under one business flow, without the
  numbers lying about how badly.** `GET /engine-rest/extensions/incident/groups?rootProcessDefinitionKey=…`
  reports the active incidents of that root BPMN **and everything it called**, any
  depth, all deployed versions, grouped by called BPMN × task × incident type with
  counts, first/last occurrence and a sample message. The engine copies each incident
  into every ancestor process instance; the report counts only originating incidents,
  so a failure counts once instead of once per call-tree level — the flaw that makes
  the stock per-definition statistics endpoint misleading on any process that uses
  call activities. This retires reading incident spread out of Cockpit one definition
  at a time. A half-open time window (`incidentTimestampAfter` inclusive,
  `incidentTimestampBefore` exclusive, on the originating incident's raise time)
  narrows the report to e.g. "what broke since the 14:00 deploy" - windows chain
  without gaps or double counts. Mounted inside the engine REST application, so the existing
  `/engine-rest/**` GET rule covers it (`reader`/`writer`/`admin`) with no ACL
  addition for the report; the path is this service's addition, not upstream
  contract.

- **A whole group of failures can be retried with one call instead of one Cockpit
  click per incident.** `POST /engine-rest/extensions/incident/retry` takes a group's
  `selector` verbatim from the report plus a retry count, re-resolves it against the
  live incident table (scoped to the group's caller — the same child BPMN reached
  through another call activity is a different group — and optionally narrowed to
  one definition version, one tenant, and/or one half-open time window — a report queried with a time filter echoes that
  window into its selectors, so a retry from a filtered view touches exactly the
  displayed slice), and hands the job / external-task ids to the engine's
  set-retries batch API in chunks (`CADENZAFLOW_INCIDENTS_RETRY_CHUNK_SIZE`, default
  20000, one engine batch per chunk). Setting retries is also what resolves the
  incidents and their propagated copies. Because the selector is scoped to the root
  definition's call tree, retrying a shared child BPMN under one root leaves the same
  child's incidents under other parents untouched — which no engine-side
  retry-by-query can express. Every request writes one INFO audit line naming the
  caller, selector, incident count and batch ids. Covered by the stock
  `/engine-rest/**` POST rule (`writer`/`admin`), and additionally shipped with a
  dedicated ACL rule for exactly this path — listed before the wildcards, since
  rule matching is first-match-wins — so a deployment can require a stronger role
  for bulk retry alone without touching the wildcard rules.

- **Incidents are now browsable the way the rest of the estate pages.**
  `GET /engine-rest/extensions/incident` lists individual active incidents with the TMF-630
  paging contract — `offset`/`limit`, `X-Total-Count`/`Content-Range`, pagination
  `Link` header, 200/206/416, allowlisted `sort`, `fields=` selection — implemented on
  the tmf630-toolkit's core (called programmatically; the toolkit's Spring-MVC-only
  autoconfigure module cannot see requests Jersey serves under `/engine-rest`). Rows
  add what the stock query cannot say: definition key/name/version, activity name,
  and an `originating` flag separating real failures from the copies the engine
  propagates into ancestor instances. Its timestamp range uses the same half-open
  contract as the grouped report (after inclusive, before exclusive) - deliberately
  unlike the stock `/incident` filter's exclusive after, bridged internally with a
  one-millisecond shift. Same inherited `/engine-rest/**` GET roles.

- **The whole API surface is one published document now.** `docs/openapi.yaml`
  unions every endpoint of the embedded engine's REST API (from the engine's own
  generated spec artifact, rebased under `/engine-rest`) with this service's
  additions and the deployed bearer-JWT security model — an open-source consumer
  sees the complete picture at once instead of chasing the upstream docs per
  version. The file is generated by `ci/merge-openapi.py` from the exact embedded
  engine version and is regenerated, never edited; the service's own surface is
  authored in the source fragment `ci/openapi-service.yaml` (which replaces the
  previous hand-maintained `docs/openapi.yaml`).

### Changed

- **Dependency refresh, including the security library's new major.**
  `openid-rbac-security` 2.3.0 → 3.0.0: denied requests on a Spring-MVC-served path
  now answer 405 with an `Allow` header when the path exists but not for that HTTP
  method (`opentmf.security.unmatched-method-response` restores the old always-403).
  Inert for the engine surface — Jersey-served `/engine-rest/**` paths are invisible
  to the method resolver, so every existing 401/403 answer there is unchanged
  (re-verified by the full IT suite). The only Spring-MVC-served paths are the
  actuator endpoints, where an authenticated request with an unserved method now
  answers 405 instead of 403. Also: CadenzaFlow
  engine 1.2.2 → 1.2.3, Spring Boot 4.1.0 → 4.1.1 — whose BOM now manages the fixed
  postgresql/netty/httpcore5 versions itself, so the three CVE override pins are
  deleted from the pom — GraalJS 25.3.4.1, and the aws-flavour SDK pair.

### Fixed

- **The verification recipes in README §8.9 could not succeed against two of our own
  releases, and left the tag unpinned.** Two separate problems, both ours:

  **1.1.0 and 1.1.3 are signed under a branch identity.** Both were rebuilt through the
  documented recovery path — a `workflow_dispatch` from `develop` — so their signing
  certificate records `...docker-image-on-release.yml@refs/heads/develop` rather than
  `@refs/tags/<version>`. The published recipe is tag-anchored, so it rejects them.
  Nothing is mis-signed and the identity is accurate; the recipe simply described only
  the releases produced the ordinary way. §8.9 now carries a per-release table saying
  exactly which command works against which release, and notes that a deployment policy
  requiring a tag-anchored identity will refuse those two — which is usually the
  behaviour you want rather than something to work around.

  **The identity was not pinned to a version.** It ended `@refs/tags/` with nothing
  after it, which accepts *any* tag of this workflow. The recipes now pin the version
  and anchor the end, with a note on why: a placeholder you must substitute fails
  **closed**, while a trailing wildcard fails **open**. The examples also moved from
  1.1.4 to 1.1.5, since 1.1.4's attestations do not exist.

  Both recipes were verified by extracting the regexp from the README verbatim and
  running it — it passes 1.1.5 and correctly rejects 1.1.3. The table covers the whole
  published history rather than starting at 1.1.0: every release back to 1.0.0 is
  signed and tag-anchored, so a failing `cosign verify` here means something genuinely
  wrong rather than a release predating signing.

## [1.1.5] - 2026-08-19

### Fixed

- **SBOM attestations were never reachable on a published image.** Since 1.1.3, every
  release generated a per-architecture CycloneDX SBOM and reported `cosign attest` as
  successful — but `cosign verify-attestation` fails with `no matching attestations`
  against a published image, whether you target the tag or resolve it to the child
  for your platform. Confirmed across 1.1.3, 1.1.4 and 1.1.4-aws: **not one published
  `linux/amd64` or `linux/arm64` child carried an attestation.**

  The cause is that buildx's own attestations were left enabled. With them on, a
  push-by-digest build publishes an *index wrapper* — the platform manifest plus an
  attestation manifest — and the digest the build step reports is that wrapper. cosign
  attested the wrapper; the merge job then assembled the release index from the
  wrapper's **children**, so the digest that actually shipped had nothing attached and
  the wrapper was discarded as an untagged orphan. The attestation succeeded against
  the wrong subject every time, which is why no workflow ever failed.

  Buildx provenance and SBOM generation are now off, so a build leg publishes a plain
  single-platform manifest and the attestation lands on the digest that ships.
  Verified against a throwaway registry: with provenance on, the pushed digest is an
  OCI *index* with two children; with it off, an OCI *manifest* with none.

  **What was and was not affected.** Image signatures were always correct — the
  cosign signature on the release index verifies, and nothing was mis-signed. What
  was missing is the SBOM's verifiable binding to the image. The SBOM *contents* have
  been attached to the GitHub Release as `sbom[-flavour]-<arch>.cdx.json` since 1.1.4,
  so nothing was unavailable, only unverifiable. **Consumers who tried to follow our
  documented verification steps on 1.1.3 or 1.1.4 got an error**, which those releases'
  notes and README §8.9 wrongly presented as a working procedure; both are corrected.

## [1.1.4] - 2026-08-19

### Fixed

- **`/actuator/env` masked every value, for everyone.** The endpoint is reachable by
  callers holding the `admin` role, but whether it shows real values or `******` is a
  *second*, independent decision made by Spring Boot through
  `management.endpoint.env.roles`. That list named `write`,
  `ENTERPRISE-GUI/ADMIN_ALL` and `ENTERPRISE-API/ADMIN_ALL` — none of which is a role
  this service issues — so no caller could ever satisfy it and the endpoint returned
  200 with the whole configuration masked. It now names `admin`, matching the role
  that governs access. Role names here are compared against the caller's authorities
  exactly as the token spells them, with no `ROLE_` prefix added, so a deployment that
  renames the roles (§3.4) must rename them in both places.

- **The authorization sequence diagram in README §6.1 did not render.** A semicolon
  inside a message label is a statement separator in Mermaid, so the diagram failed to
  parse and showed as an error instead of a picture. Every diagram in the README is
  now checked with the Mermaid parser.

- **A pod running the job executor could starve its own job acquisition.** The job
  executor runs up to `max-pool-size` job threads *plus* a separate acquisition
  thread, and each holds a database connection while it works — 11 consumers against
  a connection pool of 10. Under load the acquisition thread could be left waiting on
  the pool it feeds. The pool is now larger than the job pool by a wide margin, and
  both the configuration reference and §9.6 state the constraint so it survives future
  retuning.

- **A cosmetic API call could abort a green release.** The release workflow fetched
  the SonarCloud quality gate and the metrics for its summary report in one shell
  step under `set -euo pipefail`. The metrics call is decorative, but a 5xx from it —
  or a token that had lost a permission on that endpoint — failed the step *before*
  the already-fetched gate was evaluated, skipping all six image builds of a release
  that was passing. Gate and report are now separate steps: the gate is read and
  published as a step output, the report renders with `continue-on-error`, and
  enforcement happens last so a genuinely red gate still prints the conditions that
  failed.

- **The manifest-merge step could hand an empty tag list to Docker.** `set -e` does
  not catch an empty `$( )` expansion, so a metadata-action run that produced no tags
  — exactly what happened on 1.1.3's first release run — reached `buildx imagetools
  create` as if nothing were wrong and died with an unhelpful "can't push with no
  tags specified". The step now checks both the tag list and the downloaded
  per-architecture digests before calling Docker, and prints the offending payload
  when either is empty.

### Changed

- **Defaults now target real load rather than a demo: roughly 100 external tasks in
  flight.** `spring.datasource.hikari.maximum-pool-size` 10 → **30** (with
  `minimum-idle` 2 → 5), job executor 3/10/3 → **5/12/10** with
  `max-jobs-per-acquisition` 3 → **10**, and the fetch-and-lock registration queue
  200 → **1000** so a whole worker fleet reconnecting after a restart is not answered
  with HTTP 500. Nothing needs to be set to reach that scale now; §9.6 documents how
  to go further and, more importantly, which knob actually moves throughput.

  **Check your database budget before scaling out.** The pool figure is *per pod*, so
  three loaded pods now reach 90 connections and PostgreSQL ships `max_connections`
  at 100. Deployments that run several pods against a small database should raise
  the server limit or lower `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE`.

- **Both architectures now build on native runners; QEMU is gone from the pipeline.**
  The arm64 leg was emulated on an amd64 runner because hosted arm runners are free
  only for public repositories — a constraint inherited from sibling projects that
  are private. **This repository is public**, so it never applied here. Emulated
  arm64 Maven builds are several times slower and were the long pole of every
  release. Runners are also pinned to a dated label rather than `ubuntu-latest`, so a
  GitHub image rollover cannot change the build substrate under a release without a
  commit.

- **Per-architecture SBOMs are attached to the GitHub Release** as
  `sbom[-flavour]-<arch>.cdx.json`, alongside the Trivy reports. The signed
  attestation on each by-digest image remains authoritative; these are the copies
  readable without cosign, so an auditor need not pull an image to see a component
  list.

- **New README §8.9, "Verifying an image."** The `cosign verify` and
  `cosign verify-attestation` recipes, with the certificate identity regexp that
  makes verification mean something, and the wrinkle that attestations hang off the
  per-architecture child digests rather than the tag — so verifying against the tag
  finds nothing.

- **Both workflows declare `permissions: contents: read` at the top level.** Every
  job already declared its own, and a job-level block replaces rather than extends
  the default, so nothing changes for the jobs that exist today. It is the floor for
  the next job added without one.

- **AWS SDK moved from 2.53.1 to 2.53.3** in the `-aws` flavour. A routine patch bump
  with no behaviour change; recorded because it alters what that image contains. The
  version is the imported `software.amazon.awssdk:bom`, so all 31 SDK modules move
  together — verified in the packaged jar, which is the only place a family split
  actually shows up.

- **Removed a dead entry from the security whitelist.** `/cadenzaflow/**` matched no
  path the service actually serves: the web UIs, their API and their static assets are
  reached through the OIDC login chain, not through the whitelist. Proven rather than
  assumed — with the entry present or absent, every real path answers identically, and
  the only difference was that unserved paths under it returned 404 instead of 401,
  i.e. it made the application's presence observable without authentication. Two
  regression tests now pin both halves of that behaviour.

- **The README says which identity providers actually work, and where.** The
  directory — task assignment and the Admin UI — is an engine plugin and must be
  Keycloak or Entra ID. Token validation and browser sign-on are ordinary OIDC and
  work with any compliant provider, several issuers at once for tokens. That
  distinction decides whether a given provider can be adopted, and it was previously
  only implicit.

- **The README links the upstream project and its images.** CadenzaFlow's source,
  reference manual, getting-started guide and modeller, plus its own
  `cadenzaflow/cadenzaflow-bpm-platform` images on Docker Hub — with a note on how
  those differ from ours, since they are the bare platform without the RBAC, SSO,
  directory-backed identity, masked logging and metrics this service adds.

- **The database schema is fully documented.** README §7 previously showed one diagram
  covering twelve of the engine's tables. It now carries an entity-relationship diagram
  per table group — deployments and definitions, runtime, history, identity — and
  **every one of the 49 tables appears in one of them, with its columns and types**,
  rather than a chosen dozen. Alongside it, [`docs/database-schema.md`](docs/database-schema.md)
  gives **one specification table per database table** in the platform's
  component-design-card shape: column, primary-key membership, type verbatim from the
  DDL, nullability, uniqueness, default, declared foreign key, and what the column
  holds — 681 columns, 42 foreign keys, 7 unique constraints and 225 indexes, all
  re-parsed from the engine's own PostgreSQL DDL so they cannot drift from it.

  It also answers two questions operators keep asking: why CMMN and DMN tables exist
  when no such model is deployed, and why the `ACT_ID_*` identity tables are created
  but stay empty.

  **Both documents now open by saying the schema is internal to the engine and may
  change in any release**, citing upstream's own words — *"The database is not part of
  the public API. The database schema may change for MINOR and MAJOR version updates"* —
  and the public-API definition that backs them up. So: do not write to these tables, do
  not extend the schema, and do not build reporting on it; the supported entry points are
  the REST API, the history endpoints and Cockpit. The catalogue is for understanding and
  troubleshooting a running system, a use that survives upgrades, rather than for
  integrating against.

  Both also record where this sits relative to upstream documentation: upstream describes
  eight of the forty-nine tables in prose and publishes the rest only as diagrams rendered
  from the **MySQL** schema, so no official per-column reference exists for any of the
  Camunda 7 forks. Ours is derived from the **PostgreSQL** DDL this service actually runs,
  which is also why a type may legitimately differ from an upstream diagram.

- **New README §9.6 on external-task throughput.** `maxTasks` is a batch size, not a
  parallelism setting — the Java client processes a batch on a single thread — so
  raising it makes one worker hold more locks for longer rather than doing more at
  once. The section documents that, the resulting duplicate-execution failure mode
  when `maxTasks × task duration` exceeds `lockDuration`, why long-polling workers
  consume connections rather than server threads (so `max-threads` should *not* scale
  with worker count), the ~30 s cross-pod pickup latency, and the fetch-and-lock
  registration queue. It also flags that a job pod is under-provisioned at the shipped
  defaults: 10 job threads plus an acquisition thread against a pool of 10.

- **§9.1 now lists every metric by name, and says which ones you can alert on.**
  Previously one row said `cadenzaflow.engine.*`; all thirteen meters are now named
  individually with what each means and which indicate saturation, plus the Prometheus
  renaming rule.

  The part that changes how you configure alerting: **the nine counters lag by up to 15
  minutes.** They are sums over `ACT_RU_METER_LOG`, and the engine flushes its in-memory
  counts on a fixed 15-minute timer that is not exposed as a configuration property —
  scraping more often re-reads the same stored sums. The two gauges are live queries and
  current to the second. So a rule like "N job failures in the last 5 minutes" reads flat
  through an incident and then steps; `cadenzaflow.engine.incidents.open` is what actually
  fires. Metrics are reported by every pod independently of the job executor, so splitting
  the deployment does not lose them.

- **§9.5 answers which pods should serve the web UIs**, which the split-deployment
  guidance previously left implicit. They belong on a pod with the job executor off, and
  the reason is reachability rather than performance: job pods are in no Service on
  purpose, and serving Cockpit from them would mean giving them an Ingress, SSO redirect
  URIs and session cookies. No UI action needs a local job executor — retries, batch
  operations and history cleanup are all picked up from the database by whichever pods run
  one. The section also names the case where two deployments are not enough: Cockpit can
  issue the most expensive queries in the system, and sharing a pool with external-task
  workers means one broad history query can expire worker locks and cause duplicate
  execution, so busy installations should run the UI as its own deployment.

- **Corrected throughout:** `schema-update` creates missing tables, it does **not**
  patch existing ones — an engine upgrade shipping new DDL needs a deliberate step, and
  the README, the design card and the new schema doc had all said otherwise. The role
  override examples in §8.5 used `read`/`write`, which are not the roles this service
  ships (`reader`/`writer`).

- **The images now declare the management port (16000).** The actuator — the health
  probes and the `/actuator/prometheus` scrape endpoint — is served on
  `management.server.port`, never on `SERVER_PORT`, but only 8080 was `EXPOSE`d. `EXPOSE`
  is metadata: Kubernetes routes to `containerPort` regardless, so nothing was broken by
  its absence, but tooling that derives ports from the image could not see the one port a
  metrics scraper needs. Declared as a literal rather than through an environment
  variable, because a variable of that name would bind to the property and restate its
  own default.

## [1.1.3] - 2026-08-18

### Changed

- **CadenzaFlow engine upgraded from 1.2.1 to 1.2.2**, which fixes DMN/FEEL collection
  results being stamped with a Java type no consumer can load. When a DMN decision
  returned a FEEL list, the engine recorded the variable's `objectTypeName` as the FEEL
  engine's shaded Scala bridge class
  (`camundajar.impl.scala.collection.convert.JavaCollectionWrappers$SeqWrapper`). The JSON
  value was correct, so Cockpit and untyped readers saw nothing wrong — but that class is
  engine-internal, so every **typed** external-task client read of such a variable failed
  with `TASK/CLIENT-05002` ("Cannot construct java type from string"). FEEL list and
  context results are now materialized into `java.util.ArrayList` / `java.util.LinkedHashMap`
  before they enter the variable machinery, so `objectTypeName` always names a loadable
  class.

  The defect was inherited from upstream Camunda 7's FEEL-Scala shading and affected every
  DMN list result, so it is not specific to this distribution. BPMN authors who worked
  around it at the mapping boundary — typically `${JSON(x).mapTo("java.util.ArrayList")}`
  — no longer need to; those mappings stay harmless and can be retired at leisure.

- **SBOM attestations are now per architecture.** Previously one CycloneDX SBOM was
  generated from the multi-arch index and attested to that index — but Trivy resolves
  an index to a single child, so the SBOM described amd64 while claiming to cover the
  whole tag. An arm64 consumer verifying the attestation got an accurate-looking
  component list for an image they do not run. This is the same defect the Trivy HTML
  reports had before 1.1.1, and this is its remaining half. Each build leg now
  generates and attests its own architecture's SBOM against its by-digest image,
  where the subject and the contents cannot disagree.

  **Action required if you verify attestations:** they now hang off the
  per-architecture child digests rather than the index, so
  `cosign verify-attestation` against the *tag* no longer finds one. Resolve the tag
  to the child for your platform and verify that. Image *signatures* are unchanged —
  the index is still signed, because a signature asserts provenance about the thing
  you actually pull. Signing and attestation use cosign 2.6.1 (was 2.5.2); same major,
  so the signature format is unchanged.

  > **Correction, added 2026-08-19 — the paragraph above does not work as written.**
  > No published child of 1.1.3 or 1.1.4 carries an attestation: the attestation was
  > applied to an intermediate digest that never shipped. Resolving the tag to a child
  > and verifying there returns `no matching attestations` for those two releases, and
  > there is no procedure that succeeds against them. Signatures on the index are
  > unaffected and do verify. Fixed in 1.1.5; the SBOM contents for 1.1.4 are on that
  > release page as `sbom[-flavour]-<arch>.cdx.json`. Left in place rather than
  > rewritten, because it is what those releases shipped with and consumers may have
  > acted on it.

## [1.1.2] - 2026-08-15

### Security

- Apache HttpComponents Core upgraded from 5.4.2 (Spring Boot 4.1.0 BOM) to 5.4.3:
  fixes CVE-2026-54399 (HIGH) in `httpcore5` and CVE-2026-54428 in `httpcore5-h2`,
  both denial of service via oversized HTTP/2 HPACK headers. It arrives through
  `cadenzaflow-keycloak-4` → `httpclient5`, so **every** image flavour was affected,
  not just one — all six build legs of the 1.1.1 release failed the Trivy gate on it,
  which is why 1.1.1 has no images. Consumers of the 1.1.1 jar from Maven Central
  carry the vulnerable version and should move to 1.1.2.

  Note for anyone overriding this themselves: `httpcore5.version` is the Spring Boot
  BOM's own property name, and this project imports that BOM rather than inheriting
  from it, so setting the property has no effect — the override has to be explicit
  `dependencyManagement` entries.

### Fixed

- **The `-aws` image shipped a mixed AWS SDK.** `sts` was pinned directly while
  `aws-msk-iam-auth` contributed `auth` from the same dependency depth, so Maven's
  nearest-wins resolved by declaration order and the image carried `auth` 2.44.12
  against `sdk-core`/`aws-core` 2.52.0. AWS does not support mixing v2 module
  versions, and `auth` is the module implementing the IRSA/WebIdentity credential
  providers that `sts` is there for — so the likely symptom was a `NoSuchMethodError`
  during credential resolution, on a code path that only runs inside EKS and that no
  test covers. The `aws` profile now imports `software.amazon.awssdk:bom` (2.53.1),
  which aligns all 31 SDK modules on one version; `sts` no longer carries its own
  `<version>`. Only the `-aws` flavour is affected.

## [1.1.1] - 2026-08-15

### Added

- **Credential masking now reaches message text**, not just field names. The masking
  rules shipped in `logback-masking.xml` gained the platform's three credential-class
  value rules: `key=value` secrets (`password=…`, `client_secret: …`), HTTP auth
  schemes (`Bearer …`, `Basic …`, scheme kept for triage), bare JWTs anywhere, and
  card numbers written in separated groups. Until now only *field names* were masked,
  so a secret that arrived inside prose went out in the clear — and prose is exactly
  where the engine puts them: identity-plugin and REST-client failures are logged
  verbatim, and a Keycloak admin-client error is a place a bearer token echoes. These
  four rules are byte-identical to the shared fragment in the DNMS service template
  and are not allowed to diverge per service.
- The **personal-data** rules stay deliberately different from that shared fragment,
  and each difference is now pinned by a test so it cannot be "aligned" away by
  accident: e-mail addresses in message text remain readable (the engine user id *is*
  the e-mail, so masking it would erase the actor from every authorization, task-claim
  and incident line), while IBANs are masked whole and unseparated 12+ digit runs are
  masked — both stricter than the platform set. The reasoning, and the one residual
  risk this leaves (a customer e-mail carried inside an external task worker's
  `errorMessage` stays readable), are recorded in the fragment itself.

### Changed

- **The container uid is now pinned to 1001** (`adduser --uid 1001`). This is the uid
  every released image has already run as — Ubuntu noble ships an `ubuntu` user at
  1000, so the previous unpinned `adduser` landed on 1001 — so nothing changes at
  runtime. What changes is that a deployment's `securityContext.runAsUser` can now
  name the value safely instead of depending on which users the base image happens to
  ship.

- **The Trivy report attached to a release is now one file per architecture**, named
  `trivy-report[-flavour]-amd64.html` / `-arm64.html` (was a single
  `trivy-report[-flavour].html`). The old single file was misleading rather than
  merely incomplete: Trivy resolves a multi-arch index to ONE child and, with no
  platform given, picks the runner's — so the report described amd64 while appearing
  to cover the tag, and an arm64 operator was reading about an image they do not run.
  Anything consuming these assets by name needs the new suffix. The CycloneDX SBOM
  attestation still describes amd64 only; that is the remaining half of the same
  problem.

- **Object process variables now serialize as JSON by default**
  (`cadenzaflow.bpm.default-serialization-format: application/json`, was the engine's
  own `application/x-java-serialized-object`). A Java-serialized variable is an opaque
  blob: invisible in Cockpit, unreadable to any consumer that is not Java — external
  task workers, dnms services — and a deserialization sink on the way back in. Spin's
  JSON dataformat was already on the classpath, so this only changes which one is
  picked when the caller names no format. Variables already stored in the old format
  stay readable, because the format is recorded per variable, so there is nothing to
  migrate. The one way this bites: a value that Java could serialize but Jackson
  cannot — no default constructor, an unsupported field type — now fails where it
  previously succeeded. Deployments that need the old behaviour back can set
  `CADENZAFLOW_BPM_DEFAULT_SERIALIZATION_FORMAT=application/x-java-serialized-object`.
  Deployments that already carry `CADENZAFLOW_BPM_DEFAULTSERIALIZATIONFORMAT` as an
  environment workaround can drop it once they are on 1.1.1 — the image now ships the
  same value.

## [1.1.0] - 2026-08-12

### Added

- **Microsoft Entra ID as an engine identity provider**, beside Keycloak and
  selected by `plugin.identity.provider`. Users and group memberships are read from
  the directory through Microsoft Graph on demand — no background synchronisation,
  so no sync lag and no stale local copy — and there is still no local user table.
  The engine mounts exactly one provider, which is its SPI contract, so a deployment
  has one directory and one set of user ids.
- **Multi-issuer token validation.** The REST API can accept tokens from several
  providers at once, each issuer's claims normalised onto one internal role
  vocabulary so endpoint rules are written once and never forked per provider. The
  concrete case is human callers on Entra ID and service-to-service callers on
  Keycloak, on the same endpoints. Expected audiences are validated where one issuer
  serves many applications, which Entra ID does. A trust set that is ambiguous or
  declares an issuer twice **fails the boot** rather than starting with an undefined
  trust set. Requires `openid-rbac-security` 2.3.0.
- **`deploy/entra/`** — a self-contained deployment package for environments where
  Entra ID is the only identity provider: from-scratch tenant setup, a ready-to-fill
  environment file, Kubernetes manifests, and a Compose file that runs the identical
  identity configuration against a throwaway database so an app registration can be
  proven on a laptop before it reaches a cluster.
- **Masked JSON logging in clusters.** Fields named like secrets or personal data
  (`password`, `client_secret`, `*token*`, `authorization`, `email`, `iban`,
  `msisdn`, …) become `****`, as do IBANs, German phone numbers and long digit runs
  found anywhere in a message. The rules live in `logback-masking.xml` **inside the
  jar**, so an operator-mounted Logback file gets identical masking with a one-line
  include. The encoder changed from Boot's built-in `StructuredLogEncoder` to
  `logstash-logback-encoder` for one reason: the built-in one has no masking hook.
  E-mail addresses inside message *text* are deliberately left readable — the engine
  user id **is** a mail address, so masking it would erase the actor from every
  authorization and task line.
- **An `-azure` image flavour** (`azure` Maven profile) carrying
  `azure-identity-extensions` for passwordless authentication to Azure Database for
  PostgreSQL through Entra ID tokens resolved by `DefaultAzureCredential`.
- **Engine metrics** on the management port beside the JVM ones: job and activity
  counters, active process instances and open incidents.
- **The component design card** (`docs/component-design-card.md`), splitting the
  documentation in two: the README is the self-contained front door for users and
  testers — use cases, requirements, validation rules, processing-logic cards with
  sequence diagrams, the access-control list and the data model — while the card
  carries the internal record, including every deviation from the DNMS engineering
  standard and its reasoning.

### Changed

- **Default history retention is now 30 days** (`P30D`, was `P92D`). This is only the
  fallback for process definitions that do not state their own retention — a
  definition that carries `camunda:historyTimeToLive`, or has one set at runtime via
  `PUT /process-definition/{id}/history-time-to-live`, is unaffected and may be longer
  or shorter. Deployments that relied on the old default and want it back should set it
  explicitly. Impact: finished instances and their history rows are removed by the
  nightly cleanup roughly two months sooner than before.

- **Breaking (configuration):** the webapp SSO client registration id is now the
  provider-neutral `oidc` (was `keycloak`). The id is user-visible in
  `/oauth2/authorization/{id}` and on Spring's generated login page, so an Entra
  deployment previously advertised "keycloak". Deployments overriding the
  registration via environment variables must rename
  `SPRING_SECURITY_OAUTH2_CLIENT_{REGISTRATION,PROVIDER}_KEYCLOAK_*` to
  `..._OIDC_*`. The redirect-URI path segment is unaffected — Spring resolves the
  registration from the `state` parameter — so existing identity-provider redirect
  URIs keep working.
- **Breaking (build):** the AWS Maven profile is renamed `aws-iam` → **`aws`**. The
  published `-aws` image tag is unchanged; only local invocations such as
  `-P docker,aws-iam` need updating.
- With exactly one client registration the generated "Login with OAuth 2.0" page is
  bypassed: `/login` and `/login?error` redirect straight to the provider instead of
  rendering a provider list and "Invalid credentials" — the state reached by
  navigating Back onto an already redeemed authorization code.
- **The coverage gate now fails the build** instead of warning, at 80% line,
  instruction and branch with zero missed classes. Getting there closed a real gap:
  the incident-logging handler had no branch coverage at all, and now has unit tests
  for each of its decisions.
- **The release pipeline is split by flavour AND architecture.** Previously one job
  per flavour built a multi-arch image and Trivy scanned only the amd64 side, so a
  never-scanned arm64 image shipped inside the published manifest. Now each
  (flavour, architecture) leg pushes an untagged by-digest image and is Trivy-gated
  on its own image; a per-flavour merge job assembles the tagged manifest list and
  signs **that index digest** with keyless cosign, attaching a CycloneDX SBOM
  attestation. The workflow file is renamed `docker-image-on-release.yml`.
- The ArchUnit suite now also enforces one logging facade, the `log` field name, and
  explicit names on request-binding annotations.

### Fixed

- **Annotation processing had silently stopped.** Java 23 disabled implicit
  annotation processing, so `spring-boot-configuration-processor` was on the
  classpath doing nothing — no error, no warning, a green build, and no
  `META-INF/spring-configuration-metadata.json`. Requesting it explicitly
  (`<proc>full</proc>`) restores IDE completion and inline documentation for the 50
  configuration properties across `plugin.identity.*` and `cadenzaflow.bpm.oauth2.*`.

## [1.0.3] - 2026-08-02

### Security
- Netty upgraded from 4.2.15.Final (Spring Boot 4.1.0 BOM) to 4.2.16.Final via a
  `netty-bom` import: fixes CVE-2026-59901, CVE-2026-55831, CVE-2026-55833,
  CVE-2026-56745 and CVE-2026-56819 (all HIGH, DoS in netty codecs). Only the
  `-aws` image is affected — Netty comes in through the AWS SDK's async HTTP
  client in the `aws-iam` profile. These CVEs blocked the 1.0.2 `-aws` image at
  the release Trivy gate, so no `1.0.2-aws` image exists; `-aws` consumers should
  move from `1.0.1-aws` (which contains the vulnerable Netty) to `1.0.3-aws`.

## [1.0.2] - 2026-08-02

No functional changes over 1.0.1. Re-release to restore the GitHub release page:
1.0.1 was published while GitHub's release immutability was enabled, which
permanently blocked attaching the Sonar/Trivy quality reports to (or recreating)
that release. The 1.0.1 artifacts themselves (Maven Central jar, signed GHCR
images) shipped correctly.

## [1.0.1] - 2026-08-02

### Added
- SonarCloud analysis in CI: every push/PR to `develop` builds, runs the full test
  suite and pushes the analysis (incl. JaCoCo coverage) to SonarCloud project
  `opentmf_opentmf-cadenzaflow`.
- Release quality reporting: the release image workflow aborts when the SonarCloud
  quality gate on `develop` is not `OK`, and attaches a SonarCloud mini report
  (`sonar-report.md`) plus per-image Trivy HTML reports (`trivy-report.html`,
  `trivy-report-aws.html`) to the GitHub Release page.
- Trivy gate in the release workflow: fixable HIGH/CRITICAL findings fail the image
  build before anything is pushed. Accepted CVEs live in `.trivyignore`, honored by
  both the local `docker` profile scan and the release workflow.

## [1.0.0] - 2026-07-31

### Added
- Initial version of `opentmf-cadenzaflow`.
- Embeds CadenzaFlow 1.2.1 (the maintained Camunda 7 fork) via its Spring Boot 4
  starters (`cadenzaflow-bpm-spring-boot-starter-rest-4` / `-webapp-4`), on
  Spring Boot 4.1.0 / Spring Framework 7 / Java 25.
- Keycloak identity integration via `cadenzaflow-keycloak-4`; API security via
  OpenTMF `openid-rbac-security` 2.2.0 (Spring Boot 4 line).
- Context-closing GraalJS script engine, OAuth2/OIDC SSO for the
  Cockpit/Tasklist/Admin/Welcome webapps incl. SSO-logout plugins, Spin JSON
  plugin, built-in incident-logging engine plugin, nightly history cleanup defaults.
- The `docker` profile Trivy-scans the freshly built image (via the official Trivy
  container, no local install needed); any HIGH or CRITICAL finding fails the build.
