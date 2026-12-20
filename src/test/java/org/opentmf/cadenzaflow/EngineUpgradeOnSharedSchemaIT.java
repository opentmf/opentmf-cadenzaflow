package org.opentmf.cadenzaflow;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWKSet;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.cadenzaflow.bpm.engine.ProcessEngine;
import org.cadenzaflow.bpm.engine.ProcessEngineConfiguration;
import org.cadenzaflow.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;
import org.cadenzaflow.bpm.engine.impl.cfg.StandaloneProcessEngineConfiguration;
import org.cadenzaflow.bpm.engine.impl.util.ProductPropertiesUtil;
import org.cadenzaflow.bpm.engine.runtime.ProcessInstance;
import org.cadenzaflow.bpm.engine.task.Task;
import org.cadenzaflow.bpm.engine.variable.Variables;
import org.cadenzaflow.bpm.engine.variable.value.IntegerValue;
import org.cadenzaflow.bpm.engine.variable.value.TypedValue;
import org.cadenzaflow.bpm.model.bpmn.Bpmn;
import org.cadenzaflow.bpm.model.bpmn.BpmnModelInstance;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.opentmf.cadenzaflow.config.db.JobPriorityIndexPlugin;
import org.slf4j.LoggerFactory;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The engine this image runs starts on a schema the previous engine created and used, and the
 * two engines work on one schema side by side, as during a rolling update.
 *
 * <p>The previous engine is the released image, run as a container by its digest from the
 * local image store (it is never pulled); the new engine is the one on this build's class
 * path, booted in this JVM the way {@code SchemaFromUrlBootIT} boots it. Both share one
 * PostgreSQL schema, run history level {@code activity} and leave the job executor's
 * deployment awareness off (the image's own default). The processes use only engine
 * expressions, timers and user tasks, so the released image needs none of this build's
 * classes; an expression records the job executor's lock owner of the engine that ran a job.
 *
 * <p>The phases run in order: the previous engine alone (A), the new engine alone on what A
 * left (B), the previous engine again on what B left (C), and both together (D). The schema's
 * columns, indexes, version properties and schema log are compared after each phase. When a
 * phase does not end as expected, the job, incident and variable rows and both engines' logs
 * are written to {@code target/schema-compat/}.
 *
 * <p>It runs only with {@code -Dengine.schema.compat=true}: it starts a released image and
 * takes several minutes, so the default build and the public CI leave it out.
 */
@EnabledIfSystemProperty(named = "engine.schema.compat", matches = "true")
@TestInstance(Lifecycle.PER_CLASS)
@TestMethodOrder(OrderAnnotation.class)
class EngineUpgradeOnSharedSchemaIT {

  /** The released image (engine 1.2.5), by digest; present locally. */
  private static final String PREVIOUS_IMAGE =
      "ghcr.io/opentmf/opentmf-cadenzaflow@sha256:"
          + "a4cca03621e02039bc0586a208316694101bbe7ee1ba99d5d0f550a99f062854";

  /** The engine on this build's class path: the version this test is about. */
  private static final String NEW_ENGINE_VERSION = "1.3.1";
  /** The engine inside the released image. */
  private static final String PREVIOUS_ENGINE_VERSION = "1.2.5";

  private static final String SCHEMA = "cadenzaflow";
  private static final String PG_ALIAS = "pg";
  private static final Duration PHASE_TIMEOUT = Duration.ofMinutes(3);

  private static final String RECORD_RUNNER =
      "${execution.setVariable('ranOn', execution.getProcessEngine()"
          + ".getProcessEngineConfiguration().getJobExecutor().getLockOwner())}";
  private static final String READ_TYPE =
      "${execution.setVariable('nType', execution.getVariableTyped('n').getType().getName())}";

  /**
   * The one engine line that names an exception without a fault: two engines raced for the
   * same job, and the loser logs ENGINE-14006 with an optimistic-locking exception (at WARN).
   */
  private static final Pattern ALLOWED =
      Pattern.compile("ENGINE-14006.*OptimisticLockingException");
  private static final Pattern ERROR_LINE =
      Pattern.compile("\"level\"\\s*:\\s*\"ERROR\"|\\sERROR\\s|ENGINE-\\d{5}.*Exception");

  private final ObjectMapper json = new ObjectMapper();
  private final HttpClient http = HttpClient.newHttpClient();
  private final LoginWithTokenIT.TestIssuer issuer = new LoginWithTokenIT.TestIssuer();
  private final List<String> previousLogs = new ArrayList<>();
  private final ListAppender<ILoggingEvent> newLog = new ListAppender<>();

  private Network network;
  private PostgreSQLContainer postgres;
  private HttpServer jwks;
  private GenericContainer<?> previous;
  private String token;

  private List<String> schemaAfterA;
  private final List<String> finishedByA = new ArrayList<>();
  private final List<String> typeReaders = new ArrayList<>();

  @BeforeAll
  void startDatabaseAndKeys() throws Exception {
    network = Network.newNetwork();
    postgres =
        new PostgreSQLContainer("postgres:18.0-alpine")
            .withNetwork(network)
            .withNetworkAliases(PG_ALIAS)
            .withStartupTimeout(ItContainers.STARTUP_TIMEOUT);
    postgres.start();
    try (Connection connection = superuser();
        Statement statement = connection.createStatement()) {
      statement.execute("create schema " + SCHEMA);
    }

    String keys = new JWKSet(issuer.key.toPublicJWK()).toString();
    jwks = HttpServer.create(new InetSocketAddress(0), 0);
    jwks.createContext(
        "/jwks",
        exchange -> {
          byte[] body = keys.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    jwks.start();
    Testcontainers.exposeHostPorts(jwks.getAddress().getPort());
    token =
        issuer.mint(
            List.of("engine-upgrade"),
            Instant.now().plusSeconds(3600),
            Map.of(
                "email", "upgrade@example.test",
                "groups", List.of("reader", "writer", "admin")));

    Logger engineLogger = (Logger) LoggerFactory.getLogger("org.cadenzaflow");
    newLog.start();
    engineLogger.addAppender(newLog);
  }

  @AfterAll
  void stopEverything() throws IOException {
    stopPrevious();
    ((Logger) LoggerFactory.getLogger("org.cadenzaflow")).detachAppender(newLog);
    StringBuilder lines = new StringBuilder();
    for (ILoggingEvent event : newLog.list) {
      lines.append(Instant.ofEpochMilli(event.getTimeStamp())).append(' ')
          .append(event.getLevel()).append(' ').append(event.getLoggerName()).append(" - ")
          .append(event.getFormattedMessage());
      if (event.getThrowableProxy() != null) {
        lines.append(" | ").append(event.getThrowableProxy().getClassName()).append(": ")
            .append(event.getThrowableProxy().getMessage());
      }
      lines.append('\n');
    }
    write("new-engine.log", lines.toString());
    if (jwks != null) {
      jwks.stop(0);
    }
    if (postgres != null) {
      postgres.stop();
    }
    if (network != null) {
      network.close();
    }
  }

  // ---------------------------------------------------------------------------------------
  // A: the previous engine alone creates the schema and uses it
  // ---------------------------------------------------------------------------------------

  /**
   * Both sides are the engines named, and they differ: with the class path's engine left at
   * the image's version, every phase below would pass with one engine against itself.
   */
  @Test
  @Order(0)
  void theTwoEnginesAreTheVersionsNamed() throws Exception {
    assertThat(ProductPropertiesUtil.getProductVersion())
        .as("the engine on this build's class path")
        .isEqualTo(NEW_ENGINE_VERSION);
    startPrevious();
    HttpResponse<String> response = send(HttpRequest.newBuilder(rest("/version")).GET());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    String previousVersion = json.readTree(response.body()).path("version").asText(null);
    assertThat(previousVersion).as("the engine inside the released image")
        .isEqualTo(PREVIOUS_ENGINE_VERSION)
        .isNotEqualTo(ProductPropertiesUtil.getProductVersion());
  }

  @Test
  @Order(1)
  void a_thePreviousEngineCreatesTheSchemaAndLeavesWorkInIt() throws Exception {
    if (previous == null) {
      startPrevious();
    }
    deploy();

    for (int i = 0; i < 5; i++) {
      finishedByA.add(startRunnerThroughRest(i));
    }
    waitUntil("five runner instances reach their user task in the previous engine",
        () -> restCount("/task/count?processDefinitionKey=runner") == 5);
    // The lock owner must be reachable by an expression; without it nothing below proves
    // which engine ran a job.
    for (String instance : finishedByA) {
      assertThat(restVariable(instance, "ranOn"))
          .as("the runner expression recorded the previous engine's lock owner")
          .isNotBlank();
    }

    // Two finish. The runner's job definitions are suspended, so the three runners started
    // next are created with SUSPENDED jobs and are really left for the new engine: an active
    // job would be run by the previous engine within a second, before it is stopped.
    List<JsonNode> tasks = restList("/task?processDefinitionKey=runner&maxResults=2");
    for (JsonNode task : tasks) {
      restPost("/task/" + task.get("id").asText() + "/complete", "{}");
    }
    restPut("/job-definition/suspended",
        "{\"processDefinitionKey\":\"runner\",\"suspended\":true,\"includeJobs\":true}");
    for (int i = 5; i < 8; i++) {
      startRunnerThroughRest(i);
    }
    assertThat(restCount("/job/count?processDefinitionKey=runner&suspended=true"))
        .as("the three runners' jobs wait, suspended, for the new engine")
        .isEqualTo(3);

    // One incident: a parked job whose retries are set to 0, so it fails no clock.
    String parked = restStart("parked", "{}");
    JsonNode job = restList("/job?processInstanceId=" + parked).get(0);
    restPut("/job/" + job.get("id").asText() + "/retries", "{\"retries\":0}");
    assertThat(restCount("/incident/count")).isEqualTo(1);

    stopPrevious();
    schemaAfterA = snapshot(SCHEMA, true);
    assertThat(schemaAfterA).isNotEmpty();
  }

  // ---------------------------------------------------------------------------------------
  // B: the new engine alone starts on that schema, reads it and writes to it
  // ---------------------------------------------------------------------------------------

  @Test
  @Order(2)
  void b1_theNewEngineStartsOnThatSchemaAndRunsTheJobsThePreviousOneLeft() throws Exception {
    ProcessEngine engine = bootNew("new-alone", true);
    try {
      assertThat(snapshot(SCHEMA, true))
          .as("the new engine's start changes no column, index, version or schema log row")
          .containsExactlyElementsOf(schemaAfterA);

      assertThat(engine.getRuntimeService().createProcessInstanceQuery()
              .processDefinitionKey("runner").count())
          .as("the six runner instances the previous engine left")
          .isEqualTo(6);
      for (ProcessInstance instance : engine.getRuntimeService().createProcessInstanceQuery()
          .processDefinitionKey("runner").list()) {
        TypedValue count = engine.getRuntimeService()
            .getVariableTyped(instance.getId(), "count");
        assertThat(count).isInstanceOf(IntegerValue.class);
        assertThat(count.getValue()).isEqualTo(7);
      }
      assertThat(engine.getRuntimeService().createIncidentQuery().count()).isEqualTo(1);

      engine.getManagementService().activateJobDefinitionByProcessDefinitionKey("runner", true);
      waitUntil("the three runners left with their job reach the user task in the new engine",
          () -> engine.getTaskService().createTaskQuery()
              .processDefinitionKey("runner").count() == 6,
          () -> diagnose("b1-timeout", "runner", "ranOn"));
      String newOwner = lockOwner(engine);
      long ranHere = engine.getRuntimeService().createVariableInstanceQuery()
          .variableName("ranOn").list().stream()
          .filter(v -> newOwner.equals(v.getValue())).count();
      if (ranHere != 3) {
        diagnose("b1-count", "runner", "ranOn");
      }
      assertThat(ranHere).as("the new engine ran the jobs the previous one left").isEqualTo(3);
    } finally {
      engine.close();
    }
  }

  @Test
  @Order(3)
  void b2_theNewEngineWritesAnIntegerForThePreviousOne() throws Exception {
    // Stops clean by construction: this engine runs NO job executor, so none of the jobs it
    // creates can carry its lock when the previous engine comes back.
    ProcessEngine engine = bootNew("new-writer", false);
    try {
      for (Task task : engine.getTaskService().createTaskQuery()
          .processDefinitionKey("runner").listPage(0, 2)) {
        engine.getTaskService().complete(task.getId());
      }
      for (int i = 0; i < 3; i++) {
        typeReaders.add(engine.getRuntimeService().startProcessInstanceByKey(
            "typeReader", Variables.createVariables().putValueTyped(
                "n", Variables.integerValue(40 + i))).getId());
      }
      assertThat(engine.getManagementService().createJobQuery()
              .processDefinitionKey("typeReader").list())
          .as("three typeReader jobs, none locked")
          .hasSize(3)
          .allSatisfy(job -> assertThat(lockOwnerOfJob(job.getId())).isNull());
    } finally {
      engine.close();
    }
    diagnose("b2-written", "typeReader", "n");
  }

  @Test
  @Order(4)
  void b3_theSchemaIsUnchangedAfterTheNewEngine() throws SQLException {
    assertThat(snapshot(SCHEMA, true)).containsExactlyElementsOf(schemaAfterA);
  }

  // ---------------------------------------------------------------------------------------
  // C: the previous engine starts again on what the new one wrote, and reads it back
  // ---------------------------------------------------------------------------------------

  @Test
  @Order(5)
  void c1_thePreviousEngineStartsAgainOnASchemaTheNewOneTouched() throws Exception {
    // Its own cell: the previous engine starts at all (schema-update true, as the image).
    startPrevious();
    assertThat(previous.isRunning()).isTrue();
  }

  @Test
  @Order(6)
  void c2_thePreviousEngineReadsAnIntegerTheNewOneWrote() throws Exception {
    assertThat(typeReaders).as("the new engine started three type readers in b2").hasSize(3);
    waitUntil("the previous engine runs the three type readers the new engine started",
        () -> restCount("/task/count?processDefinitionKey=typeReader") == 3,
        () -> diagnose("c2-timeout", "typeReader", "n"));
    for (String instance : typeReaders) {
      assertThat(restVariable(instance, "nType"))
          .as("the previous engine reads the new engine's Integer as an integer")
          .isEqualTo("integer");
    }
  }

  @Test
  @Order(7)
  void c3_theSchemaIsUnchangedAfterThePreviousEngineCameBack() throws SQLException {
    stopPrevious();
    assertThat(snapshot(SCHEMA, true)).containsExactlyElementsOf(schemaAfterA);
  }

  // ---------------------------------------------------------------------------------------
  // D: both engines on one schema, as during a rolling update
  // ---------------------------------------------------------------------------------------

  @Test
  @Order(8)
  void d_bothEnginesRunJobsOnOneSchemaEachExactlyOnce() throws Exception {
    startPrevious();
    ProcessEngine engine = bootNew("new-beside-previous", true);
    List<String> started = new ArrayList<>();
    try {
      for (int i = 0; i < 20; i++) {
        started.add(startRunnerThroughRest(100 + i));
        started.add(engine.getRuntimeService().startProcessInstanceByKey("runner",
            Variables.createVariables().putValueTyped("count", Variables.integerValue(7)))
            .getId());
      }
      waitUntil("all forty runners reach their user task",
          () -> engine.getTaskService().createTaskQuery()
              .processInstanceIdIn(started.toArray(String[]::new)).count() == started.size());

      for (String instance : started) {
        assertThat(historicRuns(instance))
            .as("the runner job of " + instance + " ran exactly once")
            .isEqualTo(1);
      }
      Set<String> owners = new HashSet<>();
      for (String instance : started) {
        owners.add((String) engine.getRuntimeService().getVariable(instance, "ranOn"));
      }
      String newOwner = lockOwner(engine);
      assertThat(owners).as("the new engine ran at least one job").contains(newOwner);
      assertThat(owners.stream().filter(o -> !newOwner.equals(o)).count())
          .as("the previous engine ran at least one job")
          .isPositive();
    } finally {
      engine.close();
      stopPrevious();
    }
    assertThat(snapshot(SCHEMA, true)).containsExactlyElementsOf(schemaAfterA);
  }

  @Test
  @Order(9)
  void e_neitherEngineWroteAnError() {
    List<String> previousErrors = previousLogs.stream()
        .flatMap(log -> log.lines())
        .filter(line -> ERROR_LINE.matcher(line).find())
        .filter(line -> !ALLOWED.matcher(line).find())
        .toList();
    assertThat(previousErrors).as("error lines of the previous engine").isEmpty();

    List<String> newErrors = newLog.list.stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(Level.ERROR))
        .map(ILoggingEvent::getFormattedMessage)
        .filter(message -> !ALLOWED.matcher(message).find())
        .toList();
    assertThat(newErrors).as("error lines of the new engine").isEmpty();
  }

  /** The comparison is not blind: a column added by hand makes two snapshots differ. */
  @Test
  @Order(10)
  void theSchemaComparisonSeesAColumnAddedByHand() throws SQLException {
    try (Connection connection = superuser();
        Statement statement = connection.createStatement()) {
      statement.execute("create schema compare_probe");
      statement.execute("create table compare_probe.act_probe (id_ varchar(64))");
    }
    List<String> before = snapshot("compare_probe", false);
    try (Connection connection = superuser();
        Statement statement = connection.createStatement()) {
      statement.execute("alter table compare_probe.act_probe add column extra_ integer");
    }
    assertThat(snapshot("compare_probe", false)).isNotEqualTo(before);
  }

  // ---------------------------------------------------------------------------------------
  // The previous engine (the released image)
  // ---------------------------------------------------------------------------------------

  private void startPrevious() {
    stopPrevious();
    previous =
        new GenericContainer<>(DockerImageName.parse(PREVIOUS_IMAGE))
            .withImagePullPolicy(image -> false)
            .withNetwork(network)
            .withAccessToHost(true)
            .withExposedPorts(8080)
            .withEnv("SPRING_DATASOURCE_URL",
                "jdbc:postgresql://" + PG_ALIAS + ":5432/" + postgres.getDatabaseName()
                    + "?currentSchema=" + SCHEMA)
            .withEnv("SPRING_DATASOURCE_USERNAME", postgres.getUsername())
            .withEnv("SPRING_DATASOURCE_PASSWORD", postgres.getPassword())
            .withEnv("CADENZAFLOW_SCHEMA", SCHEMA)
            .withEnv("CADENZAFLOW_BPM_HISTORYLEVEL", "activity")
            .withEnv("PLUGIN_IDENTITY_PROVIDER", "token")
            .withEnv("PLUGIN_IDENTITY_TOKEN_ADMINISTRATOR_GROUP_NAME", "admin")
            .withEnv("OPENTMF_SECURITY_JWK_SET_URI",
                "http://host.testcontainers.internal:" + jwks.getAddress().getPort() + "/jwks")
            .waitingFor(Wait.forLogMessage(".*Started OpenTmfCadenzaFlowApplication.*\\n", 1)
                .withStartupTimeout(ItContainers.STARTUP_TIMEOUT));
    previous.start();
  }

  private void stopPrevious() {
    if (previous != null) {
      String logs = previous.getLogs();
      previousLogs.add(logs);
      try {
        write("previous-engine-" + previousLogs.size() + ".log", logs);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      previous.stop();
      previous = null;
    }
  }

  private void deploy() throws Exception {
    String boundary = "----" + UUID.randomUUID();
    StringBuilder body = new StringBuilder();
    body.append("--").append(boundary).append("\r\n")
        .append("Content-Disposition: form-data; name=\"deployment-name\"\r\n\r\n")
        .append("engine-upgrade\r\n");
    for (Map.Entry<String, BpmnModelInstance> model : models().entrySet()) {
      body.append("--").append(boundary).append("\r\n")
          .append("Content-Disposition: form-data; name=\"").append(model.getKey())
          .append("\"; filename=\"").append(model.getKey()).append(".bpmn\"\r\n")
          .append("Content-Type: application/xml\r\n\r\n")
          .append(Bpmn.convertToString(model.getValue())).append("\r\n");
    }
    body.append("--").append(boundary).append("--\r\n");
    HttpResponse<String> response = http.send(
        HttpRequest.newBuilder(rest("/deployment/create"))
            .header("Authorization", "Bearer " + token)
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build(),
        HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
  }

  private static Map<String, BpmnModelInstance> models() {
    return Map.of(
        "runner",
        Bpmn.createExecutableProcess("runner")
            .camundaHistoryTimeToLive(1)
            .startEvent()
            .serviceTask("recordRunner").camundaAsyncBefore().camundaExpression(RECORD_RUNNER)
            .intermediateCatchEvent("pause").timerWithDuration("PT1S")
            .userTask("wait")
            .endEvent()
            .done(),
        "typeReader",
        Bpmn.createExecutableProcess("typeReader")
            .camundaHistoryTimeToLive(1)
            .startEvent()
            .serviceTask("readType").camundaAsyncBefore().camundaExpression(READ_TYPE)
            .userTask("seen")
            .endEvent()
            .done(),
        "parked",
        Bpmn.createExecutableProcess("parked")
            .camundaHistoryTimeToLive(1)
            .startEvent()
            .intermediateCatchEvent("later").timerWithDuration("PT1H")
            .endEvent()
            .done());
  }

  private String startRunnerThroughRest(int index) throws Exception {
    return restStart("runner",
        "{\"count\":{\"value\":7,\"type\":\"Integer\"},"
            + "\"label\":{\"value\":\"run-" + index + "\",\"type\":\"String\"},"
            + "\"big\":{\"value\":" + (5_000_000_000L + index) + ",\"type\":\"Long\"}}");
  }

  private String restStart(String key, String variables) throws Exception {
    HttpResponse<String> response =
        restPost("/process-definition/key/" + key + "/start", "{\"variables\":" + variables + "}");
    return json.readTree(response.body()).get("id").asText();
  }

  private String restVariable(String instance, String name) throws Exception {
    HttpResponse<String> response = send(HttpRequest.newBuilder(
        rest("/process-instance/" + instance + "/variables/" + name)).GET());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return json.readTree(response.body()).get("value").asText();
  }

  private long restCount(String path) {
    try {
      HttpResponse<String> response = send(HttpRequest.newBuilder(rest(path)).GET());
      return response.statusCode() == 200 ? json.readTree(response.body()).get("count").asLong()
          : -1;
    } catch (Exception e) {
      return -1;
    }
  }

  private List<JsonNode> restList(String path) throws Exception {
    HttpResponse<String> response = send(HttpRequest.newBuilder(rest(path)).GET());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    List<JsonNode> items = new ArrayList<>();
    json.readTree(response.body()).forEach(items::add);
    return items;
  }

  private HttpResponse<String> restPost(String path, String body) throws Exception {
    HttpResponse<String> response = send(HttpRequest.newBuilder(rest(path))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body)));
    assertThat(response.statusCode()).as(path + ": " + response.body()).isBetween(200, 204);
    return response;
  }

  private void restPut(String path, String body) throws Exception {
    HttpResponse<String> response = send(HttpRequest.newBuilder(rest(path))
        .header("Content-Type", "application/json")
        .PUT(HttpRequest.BodyPublishers.ofString(body)));
    assertThat(response.statusCode()).as(path + ": " + response.body()).isBetween(200, 204);
  }

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return http.send(request.header("Authorization", "Bearer " + token).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private URI rest(String path) {
    return URI.create("http://" + previous.getHost() + ":" + previous.getMappedPort(8080)
        + "/cadenzaflow/v1/engine-rest" + path);
  }

  // ---------------------------------------------------------------------------------------
  // The new engine (this build's class path)
  // ---------------------------------------------------------------------------------------

  private ProcessEngine bootNew(String name, boolean jobExecutor) {
    StandaloneProcessEngineConfiguration configuration =
        new StandaloneProcessEngineConfiguration();
    configuration.setProcessEngineName(name);
    configuration.setJdbcUrl(postgres.getJdbcUrl()
        + (postgres.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA);
    configuration.setJdbcUsername(postgres.getUsername());
    configuration.setJdbcPassword(postgres.getPassword());
    configuration.setJdbcDriver("org.postgresql.Driver");
    configuration.setDatabaseSchemaUpdate(ProcessEngineConfiguration.DB_SCHEMA_UPDATE_TRUE);
    configuration.setDatabaseSchema(SCHEMA);
    configuration.setDatabaseTablePrefix(SCHEMA + ".");
    configuration.setHistory("activity");
    configuration.setJobExecutorDeploymentAware(false);
    configuration.setJobExecutorActivate(jobExecutor);
    configuration.setProcessEnginePlugins(List.of(new JobPriorityIndexPlugin()));
    return configuration.buildProcessEngine();
  }

  private static String lockOwner(ProcessEngine engine) {
    return ((ProcessEngineConfigurationImpl) engine.getProcessEngineConfiguration())
        .getJobExecutor().getLockOwner();
  }

  private long historicRuns(String instance) throws SQLException {
    try (Connection connection = superuser();
        PreparedStatement statement = connection.prepareStatement(
            "select count(*) from " + SCHEMA + ".act_hi_actinst"
                + " where proc_inst_id_ = ? and act_id_ = 'recordRunner'"
                + " and end_time_ is not null")) {
      statement.setString(1, instance);
      try (ResultSet resultSet = statement.executeQuery()) {
        resultSet.next();
        return resultSet.getLong(1);
      }
    }
  }

  // ---------------------------------------------------------------------------------------
  // The schema, as text lines that compare equal only when nothing structural moved
  // ---------------------------------------------------------------------------------------

  private List<String> snapshot(String schema, boolean engineRows) throws SQLException {
    List<String> lines = new ArrayList<>();
    try (Connection connection = superuser()) {
      query(connection, lines, "column ",
          "select table_name || '.' || column_name || ' ' || data_type || ' ' || is_nullable"
              + " from information_schema.columns where table_schema = ? order by 1", schema);
      query(connection, lines, "index ",
          "select indexname || ' ' || indexdef from pg_indexes where schemaname = ? order by 1",
          schema);
      if (engineRows) {
        query(connection, lines, "property ",
            "select name_ || '=' || value_ from " + schema + ".act_ge_property"
                + " where name_ in ('schema.version', 'historyLevel') and ? = ? order by 1",
            schema, schema);
        query(connection, lines, "schema log ",
            "select id_ || ' ' || version_ from " + schema + ".act_ge_schema_log"
                + " where ? = ? order by 1", schema, schema);
      }
    }
    return lines;
  }

  private static void query(Connection connection, List<String> lines, String label, String sql,
      String... parameters) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < parameters.length; i++) {
        statement.setString(i + 1, parameters[i]);
      }
      try (ResultSet resultSet = statement.executeQuery()) {
        while (resultSet.next()) {
          lines.add(label + resultSet.getString(1));
        }
      }
    }
  }

  private Connection superuser() throws SQLException {
    return DriverManager.getConnection(
        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }

  private static void waitUntil(String what, BooleanSupplier condition)
      throws InterruptedException {
    waitUntil(what, condition, () -> { });
  }

  /** On a timeout, {@code onTimeout} records the state first, then the wait fails. */
  private static void waitUntil(String what, BooleanSupplier condition, Runnable onTimeout)
      throws InterruptedException {
    Instant deadline = Instant.now().plus(PHASE_TIMEOUT);
    while (!condition.getAsBoolean()) {
      if (Instant.now().isAfter(deadline)) {
        onTimeout.run();
        throw new AssertionError("timed out after " + PHASE_TIMEOUT + ": " + what);
      }
      Thread.sleep(500);
    }
  }

  // ---------------------------------------------------------------------------------------
  // Diagnostics: what the rows say when a phase does not end as expected
  // ---------------------------------------------------------------------------------------

  /**
   * Writes the jobs, incidents and the named variable's rows of one process (as stored, read
   * past both engines), plus the running previous engine's log so far, to
   * {@code target/schema-compat/} and to standard out.
   */
  private void diagnose(String label, String processKey, String variable) {
    StringBuilder out = new StringBuilder("== diagnose " + label + " " + processKey + "\n");
    try (Connection connection = superuser()) {
      rows(connection, out, "job",
          "select j.id_, j.handler_type_, j.lock_owner_, j.lock_exp_time_, j.retries_,"
              + " j.duedate_, j.suspension_state_, j.exception_msg_"
              + " from " + SCHEMA + ".act_ru_job j where j.process_def_key_ = ? order by 1",
          processKey);
      rows(connection, out, "incident",
          "select i.incident_type_, i.activity_id_, i.incident_msg_"
              + " from " + SCHEMA + ".act_ru_incident i join " + SCHEMA + ".act_re_procdef d"
              + " on d.id_ = i.proc_def_id_ where d.key_ = ? order by 1",
          processKey);
      rows(connection, out, "variable",
          "select v.proc_inst_id_, v.name_, v.type_, v.long_, v.text_"
              + " from " + SCHEMA + ".act_ru_variable v join " + SCHEMA + ".act_ru_execution e"
              + " on e.id_ = v.execution_id_ join " + SCHEMA + ".act_re_procdef d"
              + " on d.id_ = e.proc_def_id_ where d.key_ = ? and v.name_ = ? order by 1",
          processKey, variable);
    } catch (SQLException e) {
      out.append("diagnose query failed: ").append(e.getMessage()).append('\n');
    }
    System.out.print(out);
    try {
      write("diagnose-" + label + ".txt", out.toString());
      if (previous != null) {
        write("previous-engine-live-" + label + ".log", previous.getLogs());
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void rows(Connection connection, StringBuilder out, String label, String sql,
      String... parameters) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < parameters.length; i++) {
        statement.setString(i + 1, parameters[i]);
      }
      try (ResultSet resultSet = statement.executeQuery()) {
        ResultSetMetaData meta = resultSet.getMetaData();
        int found = 0;
        while (resultSet.next()) {
          found++;
          out.append(label);
          for (int c = 1; c <= meta.getColumnCount(); c++) {
            out.append(' ').append(meta.getColumnName(c)).append('=')
                .append(resultSet.getString(c));
          }
          out.append('\n');
        }
        out.append(label).append(" rows: ").append(found).append('\n');
      }
    }
  }

  private String lockOwnerOfJob(String jobId) {
    try (Connection connection = superuser();
        PreparedStatement statement = connection.prepareStatement(
            "select lock_owner_ from " + SCHEMA + ".act_ru_job where id_ = ?")) {
      statement.setString(1, jobId);
      try (ResultSet resultSet = statement.executeQuery()) {
        resultSet.next();
        return resultSet.getString(1);
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void write(String name, String content) throws IOException {
    Path directory = Path.of("target", "schema-compat");
    Files.createDirectories(directory);
    Files.writeString(directory.resolve(name), content, StandardCharsets.UTF_8);
  }
}
