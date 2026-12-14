package org.opentmf.cadenzaflow;

import dasniko.testcontainers.keycloak.KeycloakContainer;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.cadenzaflow.bpm.engine.ProcessEngine;
import org.cadenzaflow.bpm.engine.repository.Deployment;
import org.cadenzaflow.bpm.engine.repository.ProcessDefinition;
import org.cadenzaflow.bpm.engine.runtime.ProcessInstance;
import org.cadenzaflow.bpm.engine.variable.value.ObjectValue;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.util.UriComponentsBuilder;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    // application-it.yml disables the management server; re-enable it on a random
    // port here so the actuator/prometheus exposure can be verified end-to-end.
    properties = "management.server.port=0")
@ActiveProfiles("it")
class OpenTmfCadenzaFlowApplicationIT {

  @Container
  static final KeycloakContainer KEYCLOAK =
      new KeycloakContainer("keycloak/keycloak:26.4.1")
          .withAdminUsername("admin")
          .withAdminPassword("admin")
          .withRealmImportFile("realm/dsync-realm.json")
          // Pin the wait to the HTTP port: without forPort, HttpWaitStrategy polls an
          // arbitrary exposed port, and hitting the TLS (8443) or management (9000)
          // port fails with connection EOF forever. Keycloak with a realm import also
          // needs well over the default 60s on slower machines, hence the timeout.
          .waitingFor(
              Wait.forHttp("/realms/dsync/.well-known/openid-configuration")
                  .forPort(8080)
                  .withStartupTimeout(ItContainers.STARTUP_TIMEOUT));

  @DynamicPropertySource
  static void registerProps(DynamicPropertyRegistry r) {
    var issuer = String.format("http://%s:%d/realms/dsync",
        KEYCLOAK.getHost(), KEYCLOAK.getMappedPort(8080));
    var admin = String.format("http://%s:%d/admin/realms/dsync",
        KEYCLOAK.getHost(), KEYCLOAK.getMappedPort(8080));

    r.add("plugin.identity.keycloak.keycloak-issuer-url", () -> issuer);
    r.add("plugin.identity.keycloak.keycloak-admin-url", () -> admin);
    // The Entra shape of CF-SHARED-CALLBACK-2: the shared URL serves the sign-out only, and
    // signing in through it is left switched off, as by default.
    r.add("cadenzaflow.sso.shared-callback-url", () -> "https://ui.example.test/auth/callback");
  }

  /**
   * Hand-written rather than built with {@code Bpmn.createExecutableProcess(...)}: the model
   * builder injects {@code camunda:historyTimeToLive="180"} of its own, which would make this
   * test pass against an engine that has no default configured at all.
   */
  private static final String BPMN_WITHOUT_HISTORY_TIME_TO_LIVE = """
      <?xml version="1.0" encoding="UTF-8"?>
      <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
                        targetNamespace="http://opentmf.org/ttl-default-regression">
        <bpmn:process id="ttlDefaultRegression" isExecutable="true">
          <bpmn:startEvent id="start"/>
          <bpmn:sequenceFlow id="flow" sourceRef="start" targetRef="end"/>
          <bpmn:endEvent id="end"/>
        </bpmn:process>
      </bpmn:definitions>
      """;

  /** Parks on a user task so the instance - and its variables - are still there to read. */
  private static final String BPMN_WITH_A_WAIT_STATE = """
      <?xml version="1.0" encoding="UTF-8"?>
      <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
                        targetNamespace="http://opentmf.org/serialization-regression">
        <bpmn:process id="serializationProbe" isExecutable="true">
          <bpmn:startEvent id="start"/>
          <bpmn:sequenceFlow id="in" sourceRef="start" targetRef="wait"/>
          <bpmn:userTask id="wait"/>
          <bpmn:sequenceFlow id="out" sourceRef="wait" targetRef="end"/>
          <bpmn:endEvent id="end"/>
        </bpmn:process>
      </bpmn:definitions>
      """;

  /** A plain POJO variable - the kind the default serialization format decides the fate of. */
  public static class Payload {
    private String name;
    private int count;

    public Payload() {
      // Jackson.
    }

    public Payload(String name, int count) {
      this.name = name;
      this.count = count;
    }

    public String getName() {
      return name;
    }

    public void setName(String name) {
      this.name = name;
    }

    public int getCount() {
      return count;
    }

    public void setCount(int count) {
      this.count = count;
    }
  }

  @Autowired
  private ApplicationContext applicationContext;

  @Autowired
  private ProcessEngine processEngine;

  @Autowired
  private MeterRegistry meterRegistry;

  @LocalServerPort
  private int port;

  private final HttpClient httpClient = HttpClient.newHttpClient();

  @Test
  void contextLoads() {
    Assertions.assertNotNull(applicationContext);
  }

  @Test
  void engineRestWithoutTokenIsRejected() throws Exception {
    Assertions.assertEquals(401, get("/engine-rest/task", null).statusCode());
  }

  @Test
  void engineRestWithGarbageTokenIsRejected() throws Exception {
    Assertions.assertEquals(401, get("/engine-rest/task", "Bearer not-a-jwt").statusCode());
  }

  @Test
  void prometheusEndpointIsExposedOnManagementPort() throws Exception {
    var managementPort = applicationContext.getEnvironment().getProperty("local.management.port");
    var request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + managementPort + "/actuator/prometheus"))
        .GET()
        .build();
    HttpResponse<String> response =
        httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(200, response.statusCode());
    Assertions.assertTrue(
        response.body().contains("jvm_memory_used_bytes"),
        "expected Prometheus exposition format with JVM metrics");
    // The engine meters are contributed by a MeterBinder, which Spring Boot applies to
    // the registry for us. Nothing else would notice if that wiring stopped working -
    // the endpoint would still answer 200 with the JVM families alone.
    Assertions.assertTrue(
        response.body().contains("cadenzaflow_engine_"),
        "expected the engine meters on the scrape endpoint, not just the JVM families");
    // The service's own meters must reach the scrape too, not only the registry: the refused
    // sign-ins counter (every reason registered at boot) and the job-priority index gauge
    // (published on PostgreSQL, as here, and 1 once the boot has created the index). Both are
    // checked, so a missing one never hides the other.
    String body = response.body();
    Pattern refusedLogins = Pattern.compile(
        "(?m)^cadenzaflow_login_refused_total\\{[^}]*reason=\"unknown_user\"[^}]*\\} \\S+$");
    Pattern indexValid = Pattern.compile(
        "(?m)^cadenzaflow_job_priority_index_valid(\\{[^}]*\\})? 1\\.0$");
    Assertions.assertAll(
        () -> Assertions.assertTrue(refusedLogins.matcher(body).find(),
            "expected cadenzaflow_login_refused_total with reason unknown_user on the scrape"),
        () -> Assertions.assertTrue(indexValid.matcher(body).find(),
            "expected cadenzaflow_job_priority_index_valid at 1 on the scrape"));
  }

  @Test
  void managementEnvEndpointStillRequiresToken() throws Exception {
    var managementPort = applicationContext.getEnvironment().getProperty("local.management.port");
    var request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + managementPort + "/actuator/env"))
        .GET()
        .build();
    Assertions.assertEquals(
        401, httpClient.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
  }

  @Test
  void unexposedManagementPathStillRequiresAToken() throws Exception {
    // openid-rbac-security 3.1.0 documents a 404 for an unexposed actuator path, before
    // authentication. MEASURED here with 3.3.0 it stays 401 for an anonymous caller, as
    // before 3.1.0 - pinned so that a library change to it shows up as a failing test
    // rather than as a surprise on a dashboard keyed on this port's statuses.
    var managementPort = applicationContext.getEnvironment().getProperty("local.management.port");
    var request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + managementPort + "/actuator/no-such-endpoint"))
        .GET()
        .build();
    Assertions.assertEquals(
        401, httpClient.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
  }

  @Test
  void webUiIsHandledBySsoRatherThanTheWhitelist() throws Exception {
    // The UI paths are NOT whitelisted in config-security.yml - an unauthenticated
    // browser is redirected by the OAuth2 login chain instead. Proven rather than
    // assumed: with the (now removed) /cadenzaflow/** whitelist entry present or
    // absent, these answer 302 either way. That entry only ever matched a path space
    // nothing serves, so its removal changed 404 into 401 there and nothing else.
    Assertions.assertEquals(302, get("/app/cockpit", null).statusCode());
    Assertions.assertEquals(302, get("/api/admin/auth/user/default", null).statusCode());
  }

  @Test
  void withoutSharedSignInTheAuthorizeRedirectKeepsTheTemplateRedirectUri() throws Exception {
    // CF-SHARED-CALLBACK-2, the Entra shape (shared URL set, sign-in through it off): the
    // redirect URI stays Spring's template, the per-app Web-type URI Entra requires, and
    // the state carries no cf. prefix. PKCE applies either way.
    HttpResponse<String> response = get("/oauth2/authorization/oidc", null);
    Assertions.assertEquals(302, response.statusCode());
    var authorize = UriComponentsBuilder
        .fromUriString(response.headers().firstValue("Location").orElseThrow())
        .build()
        .getQueryParams();
    Assertions.assertEquals(
        "http://localhost:" + port + "/cadenzaflow/v1/login/oauth2/code/oidc",
        URLDecoder.decode(authorize.getFirst("redirect_uri"), StandardCharsets.UTF_8));
    Assertions.assertFalse(
        URLDecoder.decode(authorize.getFirst("state"), StandardCharsets.UTF_8).startsWith("cf."));
    Assertions.assertEquals("S256", authorize.getFirst("code_challenge_method"));
  }

  @Test
  void withoutALoginPageTheTokenLoginEndpointDoesNotExist() throws Exception {
    // CF-SHARED-CALLBACK-3: POST /app/login-with-token exists only with
    // cadenzaflow.sso.login-page-url set (LoginWithTokenIT); here it is unset.
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + port + "/cadenzaflow/v1/app/login-with-token"))
        .header("Authorization", "Bearer not-even-a-jwt")
        .POST(HttpRequest.BodyPublishers.noBody())
        .build();
    HttpResponse<String> response =
        httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(404, response.statusCode());
    Assertions.assertTrue(response.headers().allValues("Set-Cookie").stream()
        .noneMatch(c -> c.startsWith("JSESSIONID=")));
    // ...and an unauthenticated webapp request still starts the server-side login.
    Assertions.assertTrue(get("/app/cockpit/", null).headers().firstValue("Location")
        .orElseThrow().endsWith("/cadenzaflow/v1/oauth2/authorization/oidc"));
  }

  @Test
  void unmatchedApplicationPortPathIsDenied() throws Exception {
    // SEC-02: unmatched paths are denied, not allowed. Since openid-rbac-security 3.1.0
    // the library answers a fixed status matrix BEFORE authentication: a path that no
    // Spring MVC handler serves is a 404 for every caller - the library's answer, the
    // request never reaches the application.
    Assertions.assertEquals(404, get("/cadenzaflow/anything", null).statusCode());
    // Paths the container dispatches to another servlet bypass that matrix: Jersey owns
    // /engine-rest/*, so an unknown engine path still meets the access rules first and
    // an anonymous caller learns nothing about which engine paths exist.
    Assertions.assertEquals(401, get("/engine-rest/no-such-resource", null).statusCode());
  }

  @Test
  void whitelistedExternalTaskEndpointBypassesRbac() throws Exception {
    // /engine-rest/external-task/** is whitelisted in config-security.yml, so the
    // request must reach the engine REST layer instead of being rejected with 401.
    Assertions.assertEquals(200, get("/engine-rest/external-task/count", null).statusCode());
  }

  @Test
  void acceptsProcessDefinitionWithoutHistoryTimeToLiveAndAppliesTheConfiguredDefault() {
    // Since 7.20 the engine REJECTS a definition that states no historyTimeToLive, at parse
    // time, unless a default is configured - so `historyTimeToLive: P30D` in
    // config-cadenzaflow.yml is what makes such a deployment possible at all. Remove it and
    // every deployer who omits the attribute gets ENGINE-09005. The exact value is asserted
    // too, because the 1.1.0 release notes promise a 30-day default.
    Deployment deployment = processEngine.getRepositoryService()
        .createDeployment()
        .name("ttl-default-regression")
        .addString("ttlDefaultRegression.bpmn20.xml", BPMN_WITHOUT_HISTORY_TIME_TO_LIVE)
        .deploy();
    try {
      ProcessDefinition definition = processEngine.getRepositoryService()
          .createProcessDefinitionQuery()
          .deploymentId(deployment.getId())
          .singleResult();
      Assertions.assertNotNull(definition, "the TTL-less definition was not deployed");
      Assertions.assertEquals(
          30,
          definition.getHistoryTimeToLive(),
          "expected the configured P30D default to be applied to a definition without one");
    } finally {
      processEngine.getRepositoryService().deleteDeployment(deployment.getId(), true);
    }
  }

  @Test
  void storesObjectVariablesAsJsonRatherThanJavaSerializedBlobs() {
    // Asserted on a stored variable rather than on the configuration property, because
    // the property is only interesting if it reaches the variable: the engine's own
    // default is application/x-java-serialized-object, which is unreadable to Cockpit
    // and to every non-Java consumer. Reading it back SERIALIZED (deserialized=false)
    // is what exposes the format actually used on the way in.
    Deployment deployment = processEngine.getRepositoryService()
        .createDeployment()
        .name("serialization-regression")
        .addString("serializationProbe.bpmn20.xml", BPMN_WITH_A_WAIT_STATE)
        .deploy();
    try {
      ProcessInstance instance = processEngine.getRuntimeService()
          .startProcessInstanceByKey("serializationProbe",
              Map.of("payload", new Payload("probe", 7)));

      ObjectValue stored = processEngine.getRuntimeService()
          .getVariableTyped(instance.getId(), "payload", false);

      Assertions.assertEquals(
          "application/json",
          stored.getSerializationDataFormat(),
          "object variables must default to JSON, not a Java-serialized blob");
      // Substance, not an exact string: field ORDER is Jackson's business and a change
      // there is not a regression, whereas losing readable JSON is.
      Assertions.assertTrue(
          stored.getValueSerialized().contains("\"name\":\"probe\"")
              && stored.getValueSerialized().contains("\"count\":7"),
          "the stored form should be readable JSON, was: " + stored.getValueSerialized());
    } finally {
      processEngine.getRepositoryService().deleteDeployment(deployment.getId(), true);
    }
  }

  /**
   * The in-progress meters, the long-task timers {@code <observation>.active}
   * ({@code <observation>_active_seconds} on the scrape), stay as Spring Boot 4.1.2 made them:
   * 4.2.0 makes none unless
   * {@code management.metrics.observations.include-active-long-task-timer} is true. The names
   * are the ones measured on 4.1.2 for an anonymous request through the security chain; the
   * image has no HTTP server, client, database or scheduled-run observation. Named one by one,
   * not compared for equality: a later observation may add a meter of its own.
   */
  @Test
  void eachSecurityObservationKeepsItsInProgressMeter() throws Exception {
    Assertions.assertEquals(401, get("/engine-rest/task", null).statusCode());
    TreeSet<String> longTaskTimers = new TreeSet<>();
    for (Meter meter : meterRegistry.getMeters()) {
      if (meter instanceof LongTaskTimer) {
        longTaskTimers.add(meter.getId().getName());
      }
    }
    for (String name : Set.of(
        "spring.security.filterchains.active",
        "spring.security.http.secured.requests.active",
        "spring.security.authorizations.active")) {
      Assertions.assertTrue(longTaskTimers.contains(name),
          "expected the in-progress meter " + name + ", found " + longTaskTimers);
    }
  }

  private HttpResponse<String> get(String path, String authorization) throws Exception {
    var request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + port + "/cadenzaflow/v1" + path))
        .GET();
    if (authorization != null) {
      request.header("Authorization", authorization);
    }
    return httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
