package org.opentmf.cadenzaflow;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWKSet;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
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
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.assertj.core.api.SoftAssertions;
import org.cadenzaflow.bpm.engine.ProcessEngine;
import org.cadenzaflow.bpm.engine.ProcessEngines;
import org.cadenzaflow.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;
import org.cadenzaflow.bpm.engine.impl.util.ProductPropertiesUtil;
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
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * This application starts on a schema the released image created and used, and the two work on
 * one schema side by side, as during a rolling update, and the released one starts again on
 * what this one wrote.
 *
 * <p>The previous side is the released image (engine 1.2.5), run as a container by its digest
 * from the local image store (it is never pulled). The new side is this application's own
 * start - its Spring configuration, engine plugins and REST layer - in this JVM, started and
 * closed once per phase. Both share one PostgreSQL schema, run history level {@code activity}
 * and otherwise their shipped defaults. Everything either side does to the other's data goes
 * through its REST API. The processes use only engine expressions, timers and user tasks, so
 * the released image needs none of this build's classes; an expression records the job
 * executor's lock owner of the engine that ran a job.
 *
 * <p>The phases run in order: the previous side alone (A), the new side alone on what A left
 * (B), the previous side again on what B left (C), and both together (D). Each side reads
 * eleven variable types the other wrote. The schema's columns, indexes, version properties
 * and schema log are compared after each phase. When a phase does not end as expected, the
 * job, incident and variable rows and both sides' logs are written to
 * {@code target/schema-compat/}.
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
  private static final String CONTEXT = "/cadenzaflow/v1/engine-rest";
  private static final Duration PHASE_TIMEOUT = Duration.ofMinutes(3);
  private static final String CAPTURE = "schema-compat-capture";

  private static final String RECORD_RUNNER =
      "${execution.setVariable('ranOn', execution.getProcessEngine()"
          + ".getProcessEngineConfiguration().getJobExecutor().getLockOwner())}";
  private static final String READ_TYPE =
      "${execution.setVariable('nType', execution.getVariableTyped('n').getType().getName())}";

  /** Eleven variable types, written over REST by one side and read back by the other. */
  private static final String ALL_TYPES =
      """
      {"vInteger":{"value":42,"type":"Integer"},
       "vString":{"value":"text","type":"String"},
       "vLong":{"value":5000000000,"type":"Long"},
       "vShort":{"value":12,"type":"Short"},
       "vDouble":{"value":2.5,"type":"Double"},
       "vBoolean":{"value":true,"type":"Boolean"},
       "vDate":{"value":"2026-12-20T10:15:30.000+0000","type":"Date"},
       "vJson":{"value":"{\\"a\\":1,\\"b\\":[true,\\"x\\"]}","type":"Json"},
       "vObject":{"value":"{\\"k\\":\\"v\\"}","type":"Object",
                  "valueInfo":{"objectTypeName":"java.util.LinkedHashMap",
                               "serializationDataFormat":"application/json"}},
       "vNull":{"value":null,"type":"Null"},
       "vBytes":{"value":"AQID","type":"Bytes"}}
      """;
  private static final DateTimeFormatter REST_DATE =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ");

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
  private ConfigurableApplicationContext app;
  private int appPort;
  private String token;

  private List<String> schemaAfterA;
  private final List<String> finishedByA = new ArrayList<>();
  private final List<String> holdersByPrevious = new ArrayList<>();
  private final List<String> holdersByNew = new ArrayList<>();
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
    newLog.setName(CAPTURE);
    newLog.start();
  }

  @AfterAll
  void stopEverything() throws IOException {
    stopApp();
    stopPrevious();
    StringBuilder lines = new StringBuilder();
    for (ILoggingEvent event : newLog.list) {
      if (!event.getLevel().isGreaterOrEqual(Level.WARN)) {
        continue;
      }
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
  // A: the previous side alone creates the schema and uses it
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
    assertThat(restVersion(previousBase()))
        .as("the engine inside the released image")
        .isEqualTo(PREVIOUS_ENGINE_VERSION)
        .isNotEqualTo(ProductPropertiesUtil.getProductVersion());
  }

  @Test
  @Order(1)
  void a_thePreviousSideCreatesTheSchemaAndLeavesWorkInIt() throws Exception {
    if (previous == null) {
      startPrevious();
    }
    String old = previousBase();
    deploy(old);

    for (int i = 0; i < 5; i++) {
      finishedByA.add(startRunner(old, i));
    }
    waitUntil("five runner instances reach their user task in the previous engine",
        () -> restCount(old, "/task/count?processDefinitionKey=runner") == 5);
    // The lock owner must be reachable by an expression; without it nothing below proves
    // which engine ran a job.
    for (String instance : finishedByA) {
      assertThat(restVariable(old, instance, "ranOn"))
          .as("the runner expression recorded the previous engine's lock owner")
          .isNotBlank();
    }

    // Two finish. The runner's job definitions are suspended, so the three runners started
    // next are created with SUSPENDED jobs and are really left for the new side: an active
    // job would be run by the previous engine within a second, before it is stopped.
    List<JsonNode> tasks = restList(old, "/task?processDefinitionKey=runner&maxResults=2");
    for (JsonNode task : tasks) {
      restPost(old, "/task/" + task.get("id").asText() + "/complete", "{}");
    }
    restPut(old, "/job-definition/suspended",
        "{\"processDefinitionKey\":\"runner\",\"suspended\":true,\"includeJobs\":true}");
    for (int i = 5; i < 8; i++) {
      startRunner(old, i);
    }
    assertThat(restCount(old, "/job/count?processDefinitionKey=runner&suspended=true"))
        .as("the three runners' jobs wait, suspended, for the new side")
        .isEqualTo(3);

    // Every variable type, written by the previous side for the new one to read.
    for (int i = 0; i < 2; i++) {
      holdersByPrevious.add(restStart(old, "holder", ALL_TYPES));
    }
    assertAllTypes(old, holdersByPrevious, "written and read by the previous side");

    // One incident: a parked job whose retries are set to 0, so it fails no clock.
    String parked = restStart(old, "parked", "{}");
    JsonNode job = restList(old, "/job?processInstanceId=" + parked).get(0);
    restPut(old, "/job/" + job.get("id").asText() + "/retries", "{\"retries\":0}");
    assertThat(restCount(old, "/incident/count")).isEqualTo(1);

    stopPrevious();
    schemaAfterA = snapshot(SCHEMA, true);
    assertThat(schemaAfterA).isNotEmpty();
  }

  // ---------------------------------------------------------------------------------------
  // B: the new side alone starts on that schema, reads it and writes to it
  // ---------------------------------------------------------------------------------------

  @Test
  @Order(2)
  void b1_theApplicationStartsOnThatSchemaReadsItAndRunsTheJobsLeft() throws Exception {
    startApp(true);
    try {
      String now = appBase();
      assertThat(restVersion(now)).as("the application's own REST layer")
          .isEqualTo(NEW_ENGINE_VERSION);
      assertThat(snapshot(SCHEMA, true))
          .as("the application's start changes no column, index, version or schema log row")
          .containsExactlyElementsOf(schemaAfterA);

      List<JsonNode> runners = restList(now, "/process-instance?processDefinitionKey=runner");
      assertThat(runners).as("the six runner instances the previous side left").hasSize(6);
      SoftAssertions soft = new SoftAssertions();
      for (JsonNode runner : runners) {
        JsonNode count = restVariableNode(now, runner.get("id").asText(), "count");
        soft.assertThat(count.path("type").asText()).as("count type").isEqualTo("Integer");
        soft.assertThat(count.path("value").asInt()).as("count value").isEqualTo(7);
      }
      soft.assertAll();
      assertThat(restCount(now, "/incident/count")).isEqualTo(1);
      assertAllTypes(now, holdersByPrevious, "written by the previous side, read by the new");

      restPut(now, "/job-definition/suspended",
          "{\"processDefinitionKey\":\"runner\",\"suspended\":false,\"includeJobs\":true}");
      waitUntil("the three runners left with their job reach the user task in the new side",
          () -> restCount(now, "/task/count?processDefinitionKey=runner") == 6,
          () -> diagnose("b1-timeout", "runner", "ranOn"));
      String newOwner = lockOwner();
      long ranHere = restList(now, "/variable-instance?variableName=ranOn").stream()
          .filter(v -> newOwner.equals(v.path("value").asText())).count();
      if (ranHere != 3) {
        diagnose("b1-count", "runner", "ranOn");
      }
      assertThat(ranHere).as("the new side ran the jobs the previous one left").isEqualTo(3);
    } finally {
      stopApp();
    }
  }

  @Test
  @Order(3)
  void b2_theApplicationWritesForThePreviousSide() throws Exception {
    // Stops clean by construction: this start runs NO job executor, so none of the jobs it
    // creates can carry its lock when the previous side comes back.
    startApp(false);
    try {
      String now = appBase();
      for (JsonNode task : restList(now, "/task?processDefinitionKey=runner&maxResults=2")) {
        restPost(now, "/task/" + task.get("id").asText() + "/complete", "{}");
      }
      for (int i = 0; i < 3; i++) {
        typeReaders.add(restStart(now, "typeReader",
            "{\"n\":{\"value\":" + (40 + i) + ",\"type\":\"Integer\"}}"));
      }
      for (int i = 0; i < 2; i++) {
        holdersByNew.add(restStart(now, "holder", ALL_TYPES));
      }
      assertAllTypes(now, holdersByNew, "written and read by the new side");
      assertThat(jobLocks("typeReader"))
          .as("three typeReader jobs, none locked")
          .hasSize(3)
          .containsOnlyNulls();
    } finally {
      stopApp();
    }
    diagnose("b2-written", "typeReader", "n");
  }

  @Test
  @Order(4)
  void b3_theSchemaIsUnchangedAfterTheNewSide() throws SQLException {
    assertThat(snapshot(SCHEMA, true)).containsExactlyElementsOf(schemaAfterA);
  }

  // ---------------------------------------------------------------------------------------
  // C: the previous side starts again on what the new one wrote, and reads it back
  // ---------------------------------------------------------------------------------------

  @Test
  @Order(5)
  void c1_thePreviousSideStartsAgainOnASchemaTheNewOneTouched() {
    // Its own cell: the previous side starts at all (schema-update true, as the image).
    startPrevious();
    assertThat(previous.isRunning()).isTrue();
  }

  @Test
  @Order(6)
  void c2_thePreviousSideReadsWhatTheNewOneWrote() throws Exception {
    String old = previousBase();
    assertThat(typeReaders).as("the new side started three type readers in b2").hasSize(3);
    assertThat(holdersByNew).as("the new side wrote two holders in b2").hasSize(2);
    assertAllTypes(old, holdersByNew, "written by the new side, read by the previous");
    waitUntil("the previous side runs the three type readers the new side started",
        () -> restCount(old, "/task/count?processDefinitionKey=typeReader") == 3,
        () -> diagnose("c2-timeout", "typeReader", "n"));
    SoftAssertions soft = new SoftAssertions();
    for (String instance : typeReaders) {
      soft.assertThat(restVariable(old, instance, "nType"))
          .as("the previous engine reads the new side's Integer as an integer")
          .isEqualTo("integer");
    }
    soft.assertAll();
  }

  @Test
  @Order(7)
  void c3_theSchemaIsUnchangedAfterThePreviousSideCameBack() throws SQLException {
    stopPrevious();
    assertThat(snapshot(SCHEMA, true)).containsExactlyElementsOf(schemaAfterA);
  }

  // ---------------------------------------------------------------------------------------
  // D: both sides on one schema, as during a rolling update
  // ---------------------------------------------------------------------------------------

  @Test
  @Order(8)
  void d_bothSidesRunJobsOnOneSchemaEachExactlyOnce() throws Exception {
    startPrevious();
    startApp(true);
    List<String> started = new ArrayList<>();
    try {
      String old = previousBase();
      String now = appBase();
      for (int i = 0; i < 20; i++) {
        started.add(startRunner(old, 100 + i));
        started.add(startRunner(now, 200 + i));
      }
      String ids = String.join(",", started);
      waitUntil("all forty runners reach their user task",
          () -> restCount(now, "/task/count?processInstanceIdIn=" + ids) == started.size(),
          () -> diagnose("d-timeout", "runner", "ranOn"));

      SoftAssertions soft = new SoftAssertions();
      for (String instance : started) {
        soft.assertThat(historicRuns(instance))
            .as("the runner job of " + instance + " ran exactly once")
            .isEqualTo(1);
      }
      soft.assertAll();
      Set<String> owners = new HashSet<>();
      for (JsonNode variable : restList(now,
          "/variable-instance?variableName=ranOn&processInstanceIdIn=" + ids)) {
        owners.add(variable.path("value").asText());
      }
      String newOwner = lockOwner();
      assertThat(owners).as("the new side ran at least one job").contains(newOwner);
      assertThat(owners.stream().filter(o -> !newOwner.equals(o)).count())
          .as("the previous side ran at least one job")
          .isPositive();
    } finally {
      stopApp();
      stopPrevious();
    }
    assertThat(snapshot(SCHEMA, true)).containsExactlyElementsOf(schemaAfterA);
  }

  @Test
  @Order(9)
  void e_neitherSideWroteAnError() {
    List<String> previousErrors = previousLogs.stream()
        .flatMap(String::lines)
        .filter(line -> ERROR_LINE.matcher(line).find())
        .filter(line -> !ALLOWED.matcher(line).find())
        .toList();
    List<String> newErrors = newLog.list.stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(Level.ERROR))
        .map(event -> event.getLoggerName() + " - " + event.getFormattedMessage())
        .filter(message -> !ALLOWED.matcher(message).find())
        .toList();
    SoftAssertions soft = new SoftAssertions();
    soft.assertThat(previousErrors).as("error lines of the previous side").isEmpty();
    soft.assertThat(newErrors).as("error lines of the new side").isEmpty();
    soft.assertAll();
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
  // The eleven variable types, read over one side's REST API
  // ---------------------------------------------------------------------------------------

  private void assertAllTypes(String base, List<String> instances, String what)
      throws Exception {
    SoftAssertions soft = new SoftAssertions();
    for (String instance : instances) {
      JsonNode v = restObject(base,
          "/process-instance/" + instance + "/variables?deserializeValues=false");
      String at = what + ", instance " + instance + ": ";
      soft.assertThat(typeOf(v, "vInteger")).as(at + "vInteger type").isEqualTo("Integer");
      soft.assertThat(v.path("vInteger").path("value").asInt()).as(at + "vInteger").isEqualTo(42);
      soft.assertThat(typeOf(v, "vString")).as(at + "vString type").isEqualTo("String");
      soft.assertThat(v.path("vString").path("value").asText()).as(at + "vString")
          .isEqualTo("text");
      soft.assertThat(typeOf(v, "vLong")).as(at + "vLong type").isEqualTo("Long");
      soft.assertThat(v.path("vLong").path("value").asLong()).as(at + "vLong")
          .isEqualTo(5_000_000_000L);
      soft.assertThat(typeOf(v, "vShort")).as(at + "vShort type").isEqualTo("Short");
      soft.assertThat(v.path("vShort").path("value").asInt()).as(at + "vShort").isEqualTo(12);
      soft.assertThat(typeOf(v, "vDouble")).as(at + "vDouble type").isEqualTo("Double");
      soft.assertThat(v.path("vDouble").path("value").asDouble()).as(at + "vDouble")
          .isEqualTo(2.5);
      soft.assertThat(typeOf(v, "vBoolean")).as(at + "vBoolean type").isEqualTo("Boolean");
      soft.assertThat(v.path("vBoolean").path("value").asBoolean()).as(at + "vBoolean")
          .isTrue();
      soft.assertThat(typeOf(v, "vDate")).as(at + "vDate type").isEqualTo("Date");
      soft.assertThat(instantOf(v.path("vDate").path("value").asText())).as(at + "vDate")
          .isEqualTo(Instant.parse("2026-12-20T10:15:30Z"));
      soft.assertThat(typeOf(v, "vJson")).as(at + "vJson type").isEqualTo("Json");
      soft.assertThat(treeOf(v.path("vJson").path("value").asText())).as(at + "vJson")
          .isEqualTo(json.readTree("{\"a\":1,\"b\":[true,\"x\"]}"));
      soft.assertThat(typeOf(v, "vObject")).as(at + "vObject type").isEqualTo("Object");
      soft.assertThat(v.path("vObject").path("valueInfo").path("objectTypeName").asText())
          .as(at + "vObject class").isEqualTo("java.util.LinkedHashMap");
      soft.assertThat(v.path("vObject").path("valueInfo").path("serializationDataFormat")
          .asText()).as(at + "vObject format").isEqualTo("application/json");
      soft.assertThat(treeOf(v.path("vObject").path("value").asText())).as(at + "vObject")
          .isEqualTo(json.readTree("{\"k\":\"v\"}"));
      soft.assertThat(typeOf(v, "vNull")).as(at + "vNull type").isEqualTo("Null");
      soft.assertThat(v.path("vNull").path("value").isNull()).as(at + "vNull").isTrue();
      soft.assertThat(typeOf(v, "vBytes")).as(at + "vBytes type").isEqualTo("Bytes");
      soft.assertThat(restBytes(base, "/process-instance/" + instance + "/variables/vBytes/data"))
          .as(at + "vBytes").containsExactly(1, 2, 3);
    }
    soft.assertAll();
  }

  private static String typeOf(JsonNode variables, String name) {
    return variables.path(name).path("type").asText(null);
  }

  private static Instant instantOf(String restDate) {
    try {
      return OffsetDateTime.parse(restDate, REST_DATE).toInstant();
    } catch (RuntimeException e) {
      return null;
    }
  }

  private JsonNode treeOf(String text) {
    try {
      return json.readTree(text);
    } catch (IOException e) {
      return null;
    }
  }

  // ---------------------------------------------------------------------------------------
  // The previous side (the released image)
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

  private String previousBase() {
    return "http://" + previous.getHost() + ":" + previous.getMappedPort(8080) + CONTEXT;
  }

  // ---------------------------------------------------------------------------------------
  // The new side (this application's own start, in this JVM)
  // ---------------------------------------------------------------------------------------

  /**
   * Starts the application with the settings the image is given above - the same schema,
   * history level, identity provider and key set - and its own defaults for the rest. The
   * management server is switched off and the HTTP port is free-chosen, so the start needs no
   * fixed port; {@code jobs=false} switches the job executor off.
   */
  private void startApp(boolean jobs) {
    stopApp();
    String url = postgres.getJdbcUrl();
    app = new SpringApplicationBuilder(OpenTmfCadenzaFlowApplication.class).run(
        "--server.port=0",
        "--management.server.port=-1",
        "--spring.datasource.url=" + url + (url.contains("?") ? "&" : "?")
            + "currentSchema=" + SCHEMA,
        "--spring.datasource.username=" + postgres.getUsername(),
        "--spring.datasource.password=" + postgres.getPassword(),
        "--cadenzaflow.schema=" + SCHEMA,
        "--cadenzaflow.bpm.history-level=activity",
        "--cadenzaflow.bpm.job-execution.enabled=" + jobs,
        "--plugin.identity.provider=token",
        "--plugin.identity.token.administrator-group-name=admin",
        "--opentmf.security.jwk-set-uri=http://localhost:" + jwks.getAddress().getPort()
            + "/jwks");
    appPort = Integer.parseInt(app.getEnvironment().getRequiredProperty("local.server.port"));
    // Spring Boot re-initialises logging on every start, which detaches and stops appenders
    // added before; the capture keeps what it already holds and is attached and started again.
    Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    if (root.getAppender(CAPTURE) == null) {
      root.addAppender(newLog);
    }
    if (!newLog.isStarted()) {
      newLog.start();
    }
    assertThat(captureCount()).as("one log capture while the application runs").isEqualTo(1);
  }

  /** Closes the application and proves nothing of it stays: no engine, no port, one capture. */
  private void stopApp() {
    if (app == null) {
      return;
    }
    app.close();
    app = null;
    SoftAssertions soft = new SoftAssertions();
    soft.assertThat(ProcessEngines.getProcessEngines())
        .as("no engine registered after the application closed").isEmpty();
    soft.assertThatThrownBy(() -> new Socket("localhost", appPort).close())
        .as("the application's port is closed").isInstanceOf(ConnectException.class);
    soft.assertThat(captureCount()).as("no doubled log capture").isLessThanOrEqualTo(1);
    soft.assertAll();
  }

  private String appBase() {
    return "http://localhost:" + appPort + CONTEXT;
  }

  private String lockOwner() {
    return ((ProcessEngineConfigurationImpl) app.getBean(ProcessEngine.class)
        .getProcessEngineConfiguration()).getJobExecutor().getLockOwner();
  }

  private static int captureCount() {
    Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    int count = 0;
    for (Iterator<Appender<ILoggingEvent>> it = root.iteratorForAppenders(); it.hasNext(); ) {
      if (CAPTURE.equals(it.next().getName())) {
        count++;
      }
    }
    return count;
  }

  // ---------------------------------------------------------------------------------------
  // Processes and REST
  // ---------------------------------------------------------------------------------------

  private void deploy(String base) throws Exception {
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
    HttpResponse<String> response = send(
        HttpRequest.newBuilder(URI.create(base + "/deployment/create"))
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString())));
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
        "holder",
        Bpmn.createExecutableProcess("holder")
            .camundaHistoryTimeToLive(1)
            .startEvent()
            .userTask("hold")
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

  private String startRunner(String base, int index) throws Exception {
    return restStart(base, "runner",
        "{\"count\":{\"value\":7,\"type\":\"Integer\"},"
            + "\"label\":{\"value\":\"run-" + index + "\",\"type\":\"String\"},"
            + "\"big\":{\"value\":" + (5_000_000_000L + index) + ",\"type\":\"Long\"}}");
  }

  private String restStart(String base, String key, String variables) throws Exception {
    HttpResponse<String> response = restPost(base,
        "/process-definition/key/" + key + "/start", "{\"variables\":" + variables + "}");
    return json.readTree(response.body()).get("id").asText();
  }

  private String restVersion(String base) throws Exception {
    return restObject(base, "/version").path("version").asText(null);
  }

  private String restVariable(String base, String instance, String name) throws Exception {
    return restVariableNode(base, instance, name).get("value").asText();
  }

  private JsonNode restVariableNode(String base, String instance, String name)
      throws Exception {
    return restObject(base, "/process-instance/" + instance + "/variables/" + name);
  }

  private JsonNode restObject(String base, String path) throws Exception {
    HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(base + path)).GET());
    assertThat(response.statusCode()).as(path + ": " + response.body()).isEqualTo(200);
    return json.readTree(response.body());
  }

  private byte[] restBytes(String base, String path) throws Exception {
    HttpResponse<byte[]> response = http.send(
        HttpRequest.newBuilder(URI.create(base + path))
            .header("Authorization", "Bearer " + token).GET().build(),
        HttpResponse.BodyHandlers.ofByteArray());
    assertThat(response.statusCode()).as(path).isEqualTo(200);
    return response.body();
  }

  private long restCount(String base, String path) {
    try {
      HttpResponse<String> response =
          send(HttpRequest.newBuilder(URI.create(base + path)).GET());
      return response.statusCode() == 200 ? json.readTree(response.body()).get("count").asLong()
          : -1;
    } catch (Exception e) {
      return -1;
    }
  }

  private List<JsonNode> restList(String base, String path) throws Exception {
    List<JsonNode> items = new ArrayList<>();
    restObject(base, path).forEach(items::add);
    return items;
  }

  private HttpResponse<String> restPost(String base, String path, String body)
      throws Exception {
    HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(base + path))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body)));
    assertThat(response.statusCode()).as(path + ": " + response.body()).isBetween(200, 204);
    return response;
  }

  private void restPut(String base, String path, String body) throws Exception {
    HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(base + path))
        .header("Content-Type", "application/json")
        .PUT(HttpRequest.BodyPublishers.ofString(body)));
    assertThat(response.statusCode()).as(path + ": " + response.body()).isBetween(200, 204);
  }

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return http.send(request.header("Authorization", "Bearer " + token).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  // ---------------------------------------------------------------------------------------
  // Rows read past both sides
  // ---------------------------------------------------------------------------------------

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

  private List<String> jobLocks(String processKey) throws SQLException {
    List<String> owners = new ArrayList<>();
    try (Connection connection = superuser();
        PreparedStatement statement = connection.prepareStatement(
            "select lock_owner_ from " + SCHEMA + ".act_ru_job where process_def_key_ = ?")) {
      statement.setString(1, processKey);
      try (ResultSet resultSet = statement.executeQuery()) {
        while (resultSet.next()) {
          owners.add(resultSet.getString(1));
        }
      }
    }
    return owners;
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
   * past both sides), plus the running previous side's log so far, to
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

  private static void write(String name, String content) throws IOException {
    Path directory = Path.of("target", "schema-compat");
    Files.createDirectories(directory);
    Files.writeString(directory.resolve(name), content, StandardCharsets.UTF_8);
  }
}
