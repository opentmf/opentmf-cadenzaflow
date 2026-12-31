package org.opentmf.cadenzaflow.extensions.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;
import org.assertj.core.api.SoftAssertions;
import org.cadenzaflow.bpm.engine.ProcessEngineException;
import org.cadenzaflow.bpm.engine.runtime.Incident;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.opentmf.cadenzaflow.extensions.model.incident.group.IncidentGroupRetryRequest;
import org.opentmf.cadenzaflow.extensions.model.incident.list.IncidentListFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.opentmf.cadenzaflow.ItContainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The query-plan probe of the incident endpoints: loads a synthetic dataset, shaped
 * like a large deployment's, into the real engine schema and records the
 * {@code EXPLAIN (ANALYZE, BUFFERS)} plans of the grouped-report and retry selects, and of the
 * one-row-per-chain list's count and page scoped by the chain's root process
 * (CF-THE-ONE-ROW-PER-CHAIN-LIST-CAN-BE-SCOPED-BY-THE-CHAINS-ROOT-PROCESS-1),
 * plus their actual results and wall times. Its OUTPUT is the deliverable — paste
 * {@code target/incident-group-query-plan.txt} into the PR description.
 *
 * <p><b>Deliberately not part of any build or verify run</b>: it exists to be read,
 * not to gate, and plan shape at this synthetic size is evidence, not a contract —
 * the production planner decides on production statistics. Run it on demand with:</p>
 *
 * <pre>
 * mvn verify -Dincident.query.plan.probe=true \
 *     -Dit.test=IncidentGroupQueryPlanProbeIT -Dtest=NoneMatching \
 *     -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true
 * </pre>
 *
 * <p>Dataset shape (override sizes with {@code -Dprobe.roots=} / {@code -Dprobe.incidents=}):
 * one root definition, a child definition in two versions called from the root's
 * {@code reserve} call activity; {@code probe.roots} root process instances of which
 * {@code probe.incidents} have a failed child — one originating incident on the child
 * plus the engine's propagated copy on the parent, exactly as
 * {@code IncidentEntity.createRecursiveIncidents()} writes them.</p>
 *
 * @author Cezmi Aslan
 */
@EnabledIfSystemProperty(named = "incident.query.plan.probe", matches = "true")
class IncidentGroupQueryPlanProbeIT {

  private static final Logger log = LoggerFactory.getLogger(IncidentGroupQueryPlanProbeIT.class);

  private static final int ROOTS = Integer.getInteger("probe.roots", 800_000);
  private static final int INCIDENTS = Integer.getInteger("probe.incidents", 300_000);
  // Narrow scopes beside the main shape: few chains rooted in their own definition among the
  // INCIDENTS chains of rootFlow. "old" are older than every other incident, the worst case for
  // a newest-first page; "spread" are interleaved evenly through the timeline.
  private static final int NARROW_OLD = Integer.getInteger("probe.narrow.old", 200);
  private static final int NARROW_SPREAD = Integer.getInteger("probe.narrow.spread", 3_000);
  // The bound's ladder: root scopes of these chain counts (two executions each), on which the
  // scope check and both shapes are measured, so the bound is read off measured figures.
  private static final List<Integer> LADDER = Arrays.stream(
      System.getProperty("probe.ladder", "1000,10000,30000,100000").split(","))
      .map(Integer::valueOf).toList();

  private static final Path OUT = Path.of("target", "incident-group-query-plan.txt");

  private final StringBuilder report = new StringBuilder();

  @Test
  void recordTheQueryPlansOnADnmsShapedDataset() throws Exception {
    // Every check is collected, so one wrong figure does not hide the others; each time and
    // plan is written to the report as it is taken, so a later failure keeps the earlier ones.
    SoftAssertions softly = new SoftAssertions();
    try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.0-alpine")
        .withStartupTimeout(ItContainers.STARTUP_TIMEOUT)) {
      postgres.start();
      try (Connection connection = DriverManager.getConnection(
          postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
        note("Dataset: " + ROOTS + " root instances, " + INCIDENTS
            + " originating incidents (+ copies), PostgreSQL " + postgres.getDockerImageName()
            + "\n");
        createEngineSchema(connection);
        loadSyntheticData(connection);

        IncidentGroupRepository repository = repositoryOn(connection);

        // Correctness at scale: per-version rows, originating incidents only.
        long start = System.nanoTime();
        List<IncidentGroupRow> rows = repository.groups("rootFlow", null, null, null, null, null);
        long groupsMillis = (System.nanoTime() - start) / 1_000_000;
        note("groups() took " + groupsMillis + " ms\n");
        softly.assertThat(rows).hasSize(2);
        softly.assertThat(rows.stream().mapToLong(IncidentGroupRow::incidentCount).sum())
            .as("propagated copies must not be counted")
            .isEqualTo(INCIDENTS);
        softly.assertThat(rows).allSatisfy(row -> {
          assertThat(row.processDefinitionKey()).isEqualTo("childFlow");
          assertThat(row.activityId()).isEqualTo("callWms");
          assertThat(row.calledFromProcessDefinitionKey()).isEqualTo("rootFlow");
          assertThat(row.callActivityId()).isEqualTo("reserve");
        });

        IncidentGroupRetryRequest selector = new IncidentGroupRetryRequest(
            "rootFlow", "childFlow", "callWms", "failedExternalTask", null,
            null, null, null, null, 1);
        start = System.nanoTime();
        List<String> configurations = repository.retryConfigurations(selector);
        long retryMillis = (System.nanoTime() - start) / 1_000_000;
        note("retryConfigurations() took " + retryMillis + " ms\n\n");
        softly.assertThat(configurations).hasSize(INCIDENTS);

        explain(connection, "grouped report (§4.2)",
            captureGroupsSql(), new MapSqlParameterSource("rootKey", "rootFlow"));
        explain(connection, "retry id select (§5.2)",
            captureRetrySql(selector), new MapSqlParameterSource()
                .addValue("rootKey", "rootFlow")
                .addValue("defKey", "childFlow")
                .addValue("activityId", "callWms")
                .addValue("incidentType", "failedExternalTask"));

        // The one-row-per-chain list scoped by the ROOT's key: every chain here originates in
        // childFlow and is rooted in rootFlow, so the scope keeps all of them.
        IncidentListFilter scoped = new IncidentListFilter(null, List.of(), null, null, null,
            null, null, null, null, null, List.of(), List.of(), null, true, List.of("rootFlow"));
        Sort newestFirst = Sort.by(Sort.Order.desc("incidentTimestamp"));
        IncidentChainQuery chains = chainQueryOn(connection);
        IncidentChainQuery.RootScope wideScope = scopeCheck(connection, chains, scoped, "rootFlow");
        start = System.nanoTime();
        long chainCount = chains.count(scoped, wideScope);
        long countMillis = (System.nanoTime() - start) / 1_000_000;
        note("scoped chain list: count() took " + countMillis + " ms\n");
        softly.assertThat(chainCount).as("one per chain, all rooted in rootFlow")
            .isEqualTo(INCIDENTS);
        start = System.nanoTime();
        List<Incident> firstPage = chains.page(scoped, wideScope, newestFirst, 0, 50);
        int pageSize = firstPage.size();
        long pageMillis = (System.nanoTime() - start) / 1_000_000;
        note("scoped chain list: page(0, 50) took " + pageMillis + " ms\n");
        note(answerLine("rootFlow", chainCount, firstPage) + "\n");
        softly.assertThat(pageSize).as("the first page of chains").isEqualTo(50);

        SqlRecorder chainRecorder = new SqlRecorder();
        chainRecorder.chainQuery().count(scoped, wideScope);
        MapSqlParameterSource rootKeys = scopeParameters("rootFlow", wideScope);
        explain(connection, "scoped chain list, count", chainRecorder.sql, rootKeys);
        chainRecorder.chainQuery().page(scoped, wideScope, newestFirst, 0, 50);
        explain(connection, "scoped chain list, page", chainRecorder.sql,
            new MapSqlParameterSource(rootKeys.getValues()).addValue("offset", 0L)
                .addValue("limit", 50));

        recordNarrowScope(connection, chains, softly, "narrowOldFlow", NARROW_OLD);
        recordNarrowScope(connection, chains, softly, "narrowSpreadFlow", NARROW_SPREAD);

        // Both shapes forced on every scope: the same answer, each with its own plan.
        for (String rootKey : List.of("rootFlow", "narrowOldFlow", "narrowSpreadFlow")) {
          recordBothShapes(connection, chains, rootKey);
        }

        // The bound's ladder, loaded last so every figure above stays as it was measured.
        loadLadder(connection);
        for (int size : LADDER) {
          String rootKey = "ladder" + size + "Flow";
          note("ladder " + rootKey + ": " + size + " chains, " + 2 * size + " executions\n");
          scopeCheck(connection, chains, rootScoped(rootKey), rootKey);
          recordBothShapes(connection, chains, rootKey);
        }
      }
    } finally {
      softly.errorsCollected().forEach(error ->
          report.append("CHECK FAILED: ").append(error.getMessage()).append('\n'));
      writeReport();
      log.info("Query plans recorded to {}:\n{}", OUT.toAbsolutePath(), report);
    }
    softly.assertAll();
  }

  /**
   * The one-row-per-chain list scoped by a root key that only {@code expected} chains carry,
   * among the {@code INCIDENTS} chains of rootFlow: the page the Ops list asks for (newest
   * first, the first 50), its count, and both plans.
   */
  private void recordNarrowScope(Connection connection, IncidentChainQuery chains,
      SoftAssertions softly, String rootKey, int expected) throws Exception {
    IncidentListFilter scoped = rootScoped(rootKey);
    Sort newestFirst = Sort.by(Sort.Order.desc("incidentTimestamp"));
    IncidentChainQuery.RootScope first = scopeCheck(connection, chains, scoped, rootKey);
    long start = System.nanoTime();
    long chainCount = chains.count(scoped, first);
    long countMillis = (System.nanoTime() - start) / 1_000_000;
    note("narrow scope " + rootKey + " (" + expected + " chains): count() took "
        + countMillis + " ms\n");
    softly.assertThat(chainCount).as("chains rooted in " + rootKey).isEqualTo(expected);
    start = System.nanoTime();
    List<Incident> firstPage = chains.page(scoped, first, newestFirst, 0, 50);
    int pageSize = firstPage.size();
    long pageMillis = (System.nanoTime() - start) / 1_000_000;
    note("narrow scope " + rootKey + ": page(0, 50) took " + pageMillis + " ms\n");
    // What the scope MEANS, printed so that two runs on the same dataset can be compared: the
    // generator fixes the dataset's ids and the order of its timestamps, so equal lines mean
    // equal answers.
    note(answerLine(rootKey, chainCount, firstPage) + "\n");
    softly.assertThat(pageSize).as("the first page of " + rootKey)
        .isEqualTo(Math.min(50, expected));

    SqlRecorder recorder = new SqlRecorder();
    MapSqlParameterSource rootKeys = scopeParameters(rootKey, first);
    recorder.chainQuery().count(scoped, first);
    explain(connection, "narrow scope " + rootKey + ", count", recorder.sql, rootKeys);
    recorder.chainQuery().page(scoped, first, newestFirst, 0, 50);
    explain(connection, "narrow scope " + rootKey + ", page", recorder.sql,
        new MapSqlParameterSource(rootKeys.getValues()).addValue("offset", 0L)
            .addValue("limit", 50));
  }

  private static IncidentListFilter rootScoped(String rootKey) {
    return new IncidentListFilter(null, List.of(), null, null, null, null, null, null, null, null,
        List.of(), List.of(), null, true, List.of(rootKey));
  }

  /**
   * The list's scope question, both its queries: the keys to definition ids, then the bounded
   * size check. Their time together noted as the check's; each one's plan explained.
   */
  private IncidentChainQuery.RootScope scopeCheck(Connection connection,
      IncidentChainQuery chains, IncidentListFilter scoped, String rootKey) throws Exception {
    long start = System.nanoTime();
    IncidentChainQuery.RootScope scope = chains.rootScope(scoped);
    long millis = (System.nanoTime() - start) / 1_000_000;
    note("scope check " + rootKey + ": took " + millis + " ms (both queries); scope first: "
        + scope.first() + "; " + scope.definitionIds().size() + " definition id(s)\n");
    SqlRecorder recorder = new SqlRecorder(scope.definitionIds());
    recorder.chainQuery().rootScope(scoped);
    explain(connection, "scope check " + rootKey + ", definition ids", recorder.statements.get(0),
        new MapSqlParameterSource("rootDefinitionKeys", List.of(rootKey)));
    if (recorder.statements.size() > 1) {
      explain(connection, "scope check " + rootKey + ", size", recorder.statements.get(1),
          new MapSqlParameterSource("rootDefinitionIds", scope.definitionIds())
              .addValue("scopeRows", IncidentChainQuery.SCOPE_FIRST_BOUND + 1));
    }
    return scope;
  }

  /** The parameters of the root scope's clause, in the shape the scope is read with. */
  private static MapSqlParameterSource scopeParameters(String rootKey,
      IncidentChainQuery.RootScope scope) {
    return scope.first()
        ? new MapSqlParameterSource("rootDefinitionIds", scope.definitionIds())
        : new MapSqlParameterSource("rootDefinitionKeys", List.of(rootKey));
  }

  /** Both shapes forced on one scope: each one's answer, and each one's plans. */
  private void recordBothShapes(Connection connection, IncidentChainQuery chains,
      String rootKey) throws Exception {
    IncidentListFilter scoped = rootScoped(rootKey);
    Sort newestFirst = Sort.by(Sort.Order.desc("incidentTimestamp"));
    List<String> definitionIds = chains.rootScope(scoped).definitionIds();
    for (boolean forced : new boolean[] {true, false}) {
      IncidentChainQuery.RootScope first = new IncidentChainQuery.RootScope(forced, definitionIds);
      MapSqlParameterSource rootKeys = scopeParameters(rootKey, first);
      String shape = forced ? "scope-first" : "per-chain";
      long count = chains.count(scoped, first);
      List<Incident> page = chains.page(scoped, first, newestFirst, 0, 50);
      note("shape " + shape + " " + answerLine(rootKey, count, page));
      SqlRecorder recorder = new SqlRecorder();
      recorder.chainQuery().count(scoped, first);
      explain(connection, "shape " + shape + " " + rootKey + ", count", recorder.sql, rootKeys);
      recorder.chainQuery().page(scoped, first, newestFirst, 0, 50);
      explain(connection, "shape " + shape + " " + rootKey + ", page", recorder.sql,
          new MapSqlParameterSource(rootKeys.getValues()).addValue("offset", 0L)
              .addValue("limit", 50));
    }
  }

  /** The ladder's scopes, each older than every other chain: the per-chain shape's worst case. */
  private static void loadLadder(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement()) {
      int older = INCIDENTS + NARROW_OLD + 1;
      for (int size : LADDER) {
        loadNarrowScope(statement, "ladder" + size + "Flow", "lad" + size, size,
            "now() - ((%d + g) || ' seconds')::interval".formatted(older));
        older += size;
      }
      statement.execute("analyze");
    }
  }

  /** The scope's answer on one line: equal in two runs means the same chains, same order. */
  private static String answerLine(String rootKey, long count, List<Incident> firstPage) {
    return "answer " + rootKey + ": count " + count + "; first page ids "
        + firstPage.stream().map(Incident::getId).collect(Collectors.joining(",")) + "\n";
  }

  /** Appends to the report and writes the whole report at once, so it survives a later error. */
  private void note(String text) throws Exception {
    report.append(text);
    writeReport();
  }

  private void writeReport() throws Exception {
    Files.createDirectories(OUT.getParent());
    Files.writeString(OUT, report.toString(), StandardCharsets.UTF_8);
  }

  private static void createEngineSchema(Connection connection) throws Exception {
    String script = "org/cadenzaflow/bpm/engine/db/create/activiti.postgres.create.engine.sql";
    try (InputStream in = ProcessEngineException.class.getClassLoader()
        .getResourceAsStream(script);
        Statement statement = connection.createStatement()) {
      if (in == null) {
        throw new IllegalStateException("engine DDL not found on classpath: " + script);
      }
      statement.execute(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  /**
   * Pure set-based SQL (generate_series), so the load runs in seconds. Root instances
   * beyond the incident count stay healthy — realistic selectivity for the planner.
   * The child alternates between two definition versions, so the select groups per version.
   */
  private static void loadSyntheticData(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement()) {
      statement.execute("""
          insert into ACT_RE_DEPLOYMENT (ID_, NAME_, DEPLOY_TIME_)
          values ('dep-1', 'query-plan-probe', now());
          insert into ACT_RE_PROCDEF
              (ID_, REV_, KEY_, NAME_, VERSION_, DEPLOYMENT_ID_, SUSPENSION_STATE_) values
              ('rootFlow:1:d1',  1, 'rootFlow',  'Root flow',  1, 'dep-1', 1),
              ('childFlow:7:d1', 1, 'childFlow', 'Child flow', 7, 'dep-1', 1),
              ('childFlow:8:d1', 1, 'childFlow', 'Child flow', 8, 'dep-1', 1);
          """);
      statement.execute("""
          insert into ACT_RU_EXECUTION
              (ID_, REV_, ROOT_PROC_INST_ID_, PROC_INST_ID_, PROC_DEF_ID_, ACT_ID_,
               IS_ACTIVE_, IS_CONCURRENT_, IS_SCOPE_, IS_EVENT_SCOPE_, SUSPENSION_STATE_)
          select 'root-'||g, 1, 'root-'||g, 'root-'||g, 'rootFlow:1:d1',
                 case when g <= %d then 'reserve' end,
                 true, false, true, false, 1
          from generate_series(1, %d) g
          """.formatted(INCIDENTS, ROOTS));
      statement.execute("""
          insert into ACT_RU_EXECUTION
              (ID_, REV_, ROOT_PROC_INST_ID_, PROC_INST_ID_, PROC_DEF_ID_, SUPER_EXEC_,
               ACT_ID_, IS_ACTIVE_, IS_CONCURRENT_, IS_SCOPE_, IS_EVENT_SCOPE_,
               SUSPENSION_STATE_)
          select 'child-'||g, 1, 'root-'||g, 'child-'||g,
                 case when g %% 5 = 0 then 'childFlow:7:d1' else 'childFlow:8:d1' end,
                 'root-'||g, 'callWms', true, false, true, false, 1
          from generate_series(1, %d) g
          """.formatted(INCIDENTS));
      statement.execute("""
          insert into ACT_RU_INCIDENT
              (ID_, REV_, INCIDENT_TIMESTAMP_, INCIDENT_MSG_, INCIDENT_TYPE_,
               EXECUTION_ID_, ACTIVITY_ID_, PROC_INST_ID_, PROC_DEF_ID_,
               CAUSE_INCIDENT_ID_, ROOT_CAUSE_INCIDENT_ID_, CONFIGURATION_)
          select 'inc-'||g, 1, now() - (g || ' seconds')::interval,
                 'WMS returned 503 for reservation '||g, 'failedExternalTask',
                 'child-'||g, 'callWms', 'child-'||g,
                 case when g %% 5 = 0 then 'childFlow:7:d1' else 'childFlow:8:d1' end,
                 'inc-'||g, 'inc-'||g, 'etask-'||g
          from generate_series(1, %d) g
          """.formatted(INCIDENTS));
      statement.execute("""
          insert into ACT_RU_INCIDENT
              (ID_, REV_, INCIDENT_TIMESTAMP_, INCIDENT_MSG_, INCIDENT_TYPE_,
               EXECUTION_ID_, ACTIVITY_ID_, PROC_INST_ID_, PROC_DEF_ID_,
               CAUSE_INCIDENT_ID_, ROOT_CAUSE_INCIDENT_ID_, CONFIGURATION_)
          select 'cpy-'||g, 1, now() - (g || ' seconds')::interval,
                 'WMS returned 503 for reservation '||g, 'failedExternalTask',
                 'root-'||g, 'reserve', 'root-'||g, 'rootFlow:1:d1',
                 'inc-'||g, 'inc-'||g, null
          from generate_series(1, %d) g
          """.formatted(INCIDENTS));
      // "old": every chain older than the oldest rootFlow incident; "spread": one chain in
      // every 100 seconds of the rootFlow timeline, so about 1 % of the newest-first walk.
      loadNarrowScope(statement, "narrowOldFlow", "nold", NARROW_OLD,
          "now() - ((%d + g) || ' seconds')::interval".formatted(INCIDENTS + 1));
      loadNarrowScope(statement, "narrowSpreadFlow", "nspr", NARROW_SPREAD,
          "now() - ((g * 100) || '.5 seconds')::interval");
      statement.execute("analyze");
    }
  }

  /**
   * {@code count} chains rooted in their own root definition {@code rootKey}: a root instance
   * calling childFlow at {@code reserve}, the child's originating incident at {@code callWms}
   * and its propagated copy on the root, stamped by {@code timestamp} (an SQL expression in g).
   */
  private static void loadNarrowScope(Statement statement, String rootKey, String prefix,
      int count, String timestamp) throws Exception {
    String rootDef = rootKey + ":1:d1";
    statement.execute("""
        insert into ACT_RE_PROCDEF
            (ID_, REV_, KEY_, NAME_, VERSION_, DEPLOYMENT_ID_, SUSPENSION_STATE_)
        values ('%1$s', 1, '%2$s', '%2$s', 1, 'dep-1', 1);
        insert into ACT_RU_EXECUTION
            (ID_, REV_, ROOT_PROC_INST_ID_, PROC_INST_ID_, PROC_DEF_ID_, ACT_ID_,
             IS_ACTIVE_, IS_CONCURRENT_, IS_SCOPE_, IS_EVENT_SCOPE_, SUSPENSION_STATE_)
        select '%3$s-root-'||g, 1, '%3$s-root-'||g, '%3$s-root-'||g, '%1$s', 'reserve',
               true, false, true, false, 1
        from generate_series(1, %4$d) g;
        insert into ACT_RU_EXECUTION
            (ID_, REV_, ROOT_PROC_INST_ID_, PROC_INST_ID_, PROC_DEF_ID_, SUPER_EXEC_,
             ACT_ID_, IS_ACTIVE_, IS_CONCURRENT_, IS_SCOPE_, IS_EVENT_SCOPE_,
             SUSPENSION_STATE_)
        select '%3$s-child-'||g, 1, '%3$s-root-'||g, '%3$s-child-'||g, 'childFlow:8:d1',
               '%3$s-root-'||g, 'callWms', true, false, true, false, 1
        from generate_series(1, %4$d) g;
        insert into ACT_RU_INCIDENT
            (ID_, REV_, INCIDENT_TIMESTAMP_, INCIDENT_MSG_, INCIDENT_TYPE_,
             EXECUTION_ID_, ACTIVITY_ID_, PROC_INST_ID_, PROC_DEF_ID_,
             CAUSE_INCIDENT_ID_, ROOT_CAUSE_INCIDENT_ID_, CONFIGURATION_)
        select '%3$s-inc-'||g, 1, %5$s, 'WMS returned 503', 'failedExternalTask',
               '%3$s-child-'||g, 'callWms', '%3$s-child-'||g, 'childFlow:8:d1',
               '%3$s-inc-'||g, '%3$s-inc-'||g, '%3$s-etask-'||g
        from generate_series(1, %4$d) g;
        insert into ACT_RU_INCIDENT
            (ID_, REV_, INCIDENT_TIMESTAMP_, INCIDENT_MSG_, INCIDENT_TYPE_,
             EXECUTION_ID_, ACTIVITY_ID_, PROC_INST_ID_, PROC_DEF_ID_,
             CAUSE_INCIDENT_ID_, ROOT_CAUSE_INCIDENT_ID_, CONFIGURATION_)
        select '%3$s-cpy-'||g, 1, %5$s, 'WMS returned 503', 'failedExternalTask',
               '%3$s-root-'||g, 'reserve', '%3$s-root-'||g, '%1$s',
               '%3$s-inc-'||g, '%3$s-inc-'||g, null
        from generate_series(1, %4$d) g;
        """.formatted(rootDef, rootKey, prefix, count, timestamp));
  }

  private static IncidentGroupRepository repositoryOn(Connection connection) {
    EngineSqlSupport sqlSupport = mock(EngineSqlSupport.class);
    when(sqlSupport.table(anyString()))
        .thenAnswer(invocation -> invocation.getArgument(0, String.class));
    return new IncidentGroupRepository(
        new NamedParameterJdbcTemplate(
            new SingleConnectionDataSource(connection, true)),
        sqlSupport);
  }

  private static IncidentChainQuery chainQueryOn(Connection connection) {
    EngineSqlSupport sqlSupport = mock(EngineSqlSupport.class);
    when(sqlSupport.table(anyString()))
        .thenAnswer(invocation -> invocation.getArgument(0, String.class));
    return new IncidentChainQuery(
        new NamedParameterJdbcTemplate(new SingleConnectionDataSource(connection, true)),
        sqlSupport);
  }

  /** The exact SQL the repository builds, captured through a recording template. */
  private static String captureGroupsSql() {
    SqlRecorder recorder = new SqlRecorder();
    recorder.repository().groups("rootFlow", null, null, null, null, null);
    return recorder.sql;
  }

  private static String captureRetrySql(IncidentGroupRetryRequest selector) {
    SqlRecorder recorder = new SqlRecorder();
    recorder.repository().retryConfigurations(selector);
    return recorder.sql;
  }

  private static final class SqlRecorder {
    private String sql;
    private final List<String> statements = new ArrayList<>();
    private final List<String> definitionIds;

    private SqlRecorder() {
      this(List.of());
    }

    /** A recorder whose definition-id lookup answers with these ids. */
    private SqlRecorder(List<String> definitionIds) {
      this.definitionIds = definitionIds;
    }

    private IncidentGroupRepository repository() {
      return new IncidentGroupRepository(template(), tables());
    }

    private IncidentChainQuery chainQuery() {
      return new IncidentChainQuery(template(), tables());
    }

    private NamedParameterJdbcTemplate template() {
      return mock(NamedParameterJdbcTemplate.class, invocation -> {
        if (invocation.getArguments().length > 0
            && invocation.getArgument(0) instanceof String statement) {
          sql = statement;
          statements.add(statement);
        }
        // a count reads one number, the definition lookup its ids; every other call reads rows
        return switch (invocation.getMethod().getName()) {
          case "queryForObject" -> 0L;
          case "queryForList" -> definitionIds;
          default -> List.of();
        };
      });
    }

    private static EngineSqlSupport tables() {
      EngineSqlSupport sqlSupport = mock(EngineSqlSupport.class);
      when(sqlSupport.table(anyString()))
          .thenAnswer(invocation -> invocation.getArgument(0, String.class));
      return sqlSupport;
    }
  }

  /**
   * EXPLAINs the statement through the same template the repositories use, so a collection
   * parameter such as {@code :rootDefinitionKeys} is expanded and bound one element per
   * placeholder, exactly as in the real query. An empty collection would render {@code in ()},
   * which is not SQL; the repositories leave such a clause out, so here it is refused by name.
   */
  private void explain(Connection connection, String title, String namedSql,
      MapSqlParameterSource params) throws Exception {
    params.getValues().forEach((name, value) -> {
      if (value instanceof Collection<?> collection && collection.isEmpty()) {
        throw new IllegalArgumentException(
            "explain(" + title + "): parameter :" + name + " is an empty collection");
      }
    });
    List<String> lines = new NamedParameterJdbcTemplate(
        new SingleConnectionDataSource(connection, true))
        .query("explain (analyze, buffers) " + namedSql, params,
            (resultSet, rowNumber) -> resultSet.getString(1));
    note("=== " + title + " ===\n" + namedSql + '\n'
        + params.getValues().entrySet().stream()
            .map(e -> e.getKey() + "=" + e.getValue())
            .collect(Collectors.joining(", ", "-- parameters: ", "\n\n"))
        + String.join("\n", lines) + "\n\n");
  }
}
