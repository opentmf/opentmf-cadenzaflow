package org.opentmf.cadenzaflow.extensions.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.opentmf.cadenzaflow.extensions.model.incident.list.IncidentListFilter;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * The one-row-per-chain statements, asserted textually (prefixing, the originating predicate,
 * each filter's column and bound parameter, the order); whether they select the right rows
 * from a real engine schema is IncidentOperationsIT's job.
 *
 * @author Cezmi Aslan
 */
class IncidentChainQueryTests {

  private static final IncidentListFilter NO_FILTER = new IncidentListFilter(
      null, null, null, null, null, null, null, null, null, null, null, null, null, true);

  private static final IncidentListFilter ROOT_SCOPED = new IncidentListFilter(
      null, List.of(), null, null, null, null, null, null, null, null, List.of(), List.of(),
      null, true, List.of("rootFlow", "parentFlow"));

  private static final List<String> ROOT_DEFINITIONS = List.of("rootFlow:1:a", "parentFlow:3:b");
  private static final IncidentChainQuery.RootScope SMALL =
      new IncidentChainQuery.RootScope(true, ROOT_DEFINITIONS);
  private static final IncidentChainQuery.RootScope WIDE =
      new IncidentChainQuery.RootScope(false, ROOT_DEFINITIONS);

  private static final String SCOPE_FIRST = "RES.PROC_INST_ID_ in (select PI.ID_";
  private static final String PER_CHAIN = "exists (select 1 from cadenzaflow.ACT_RU_EXECUTION PI";

  private NamedParameterJdbcTemplate jdbc;
  private IncidentChainQuery query;

  @BeforeEach
  void setUp() {
    jdbc = mock(NamedParameterJdbcTemplate.class);
    var sqlSupport = mock(EngineSqlSupport.class);
    when(sqlSupport.table(anyString()))
        .thenAnswer(invocation -> "cadenzaflow." + invocation.getArgument(0));
    query = new IncidentChainQuery(jdbc, sqlSupport);
  }

  @Test
  void keepOnlyTheOriginatingIncidentOfEachChain() {
    IncidentChainQuery.Where where = query.where(NO_FILTER);

    assertThat(where.sql()).isEqualTo("where  RES.ID_ = RES.ROOT_CAUSE_INCIDENT_ID_\n");
    assertThat(where.params()).isEmpty();
  }

  @Test
  void expressEveryListFilterOnItsIncidentColumn() {
    Date after = new Date(1_000);
    Date before = new Date(2_000);
    IncidentChainQuery.Where where = query.where(new IncidentListFilter(
        "failedJob", List.of("a", "b"), "def-1", "pi-1", "ex-1", "act-1", "failed-1", "%503%",
        after, before, List.of("t1"), List.of("jd1"), "root-1", true));

    assertThat(where.sql())
        .contains("and    exists (select 1 from cadenzaflow.ACT_RE_PROCDEF PD"
            + " where PD.ID_ = RES.PROC_DEF_ID_ and PD.KEY_ in (:definitionKeys))")
        .contains("RES.INCIDENT_TYPE_ = :incidentType")
        .contains("RES.PROC_DEF_ID_ = :processDefinitionId")
        .contains("RES.PROC_INST_ID_ = :processInstanceId")
        .contains("RES.EXECUTION_ID_ = :executionId")
        .contains("RES.ACTIVITY_ID_ = :activityId")
        .contains("RES.FAILED_ACTIVITY_ID_ = :failedActivityId")
        .contains("RES.INCIDENT_MSG_ like :incidentMessageLike")
        .as("the list's window is half-open: after inclusive, before exclusive")
        .contains("RES.INCIDENT_TIMESTAMP_ >= :incidentTimestampAfter")
        .contains("RES.INCIDENT_TIMESTAMP_ < :incidentTimestampBefore")
        .contains("RES.TENANT_ID_ in (:tenantIds)")
        .contains("RES.JOB_DEF_ID_ in (:jobDefinitionIds)")
        .contains("RES.ROOT_CAUSE_INCIDENT_ID_ = :rootCauseIncidentId");
    assertThat(where.params()).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
        Map.entry("incidentType", "failedJob"),
        Map.entry("definitionKeys", List.of("a", "b")),
        Map.entry("processDefinitionId", "def-1"),
        Map.entry("processInstanceId", "pi-1"),
        Map.entry("executionId", "ex-1"),
        Map.entry("activityId", "act-1"),
        Map.entry("failedActivityId", "failed-1"),
        Map.entry("incidentMessageLike", "%503%"),
        Map.entry("incidentTimestampAfter", after),
        Map.entry("incidentTimestampBefore", before),
        Map.entry("tenantIds", List.of("t1")),
        Map.entry("jobDefinitionIds", List.of("jd1")),
        Map.entry("rootCauseIncidentId", "root-1")));
  }

  @Test
  void resolveASmallRootScopeBeforeTheSort() {
    IncidentChainQuery.Where where = query.where(ROOT_SCOPED, SMALL);

    // From the root definitions DOWN: the root instances are read from their own definition
    // column, then every execution under them, and only their incidents are sorted.
    assertThat(where.sql()).isEqualTo("""
        where  RES.ID_ = RES.ROOT_CAUSE_INCIDENT_ID_
        and    RES.PROC_INST_ID_ in (select PI.ID_ from cadenzaflow.ACT_RU_EXECUTION ROOT \
        join cadenzaflow.ACT_RU_EXECUTION PI on PI.ROOT_PROC_INST_ID_ = ROOT.ID_ \
        where ROOT.PROC_DEF_ID_ in (:rootDefinitionIds) and ROOT.ID_ = ROOT.PROC_INST_ID_)
        """);
    assertThat(where.params()).containsExactly(Map.entry("rootDefinitionIds", ROOT_DEFINITIONS));
  }

  @Test
  void testEachChainAgainstAWideRootScope() {
    IncidentChainQuery.Where where = query.where(ROOT_SCOPED, WIDE);

    // Per chain: the incidents are read in the list's order and the page stops at its limit.
    assertThat(where.sql()).isEqualTo("""
        where  RES.ID_ = RES.ROOT_CAUSE_INCIDENT_ID_
        and    exists (select 1 from cadenzaflow.ACT_RU_EXECUTION PI \
        join cadenzaflow.ACT_RU_EXECUTION ROOT on ROOT.ID_ = PI.ROOT_PROC_INST_ID_ \
        join cadenzaflow.ACT_RE_PROCDEF RD on RD.ID_ = ROOT.PROC_DEF_ID_ \
        where PI.ID_ = RES.PROC_INST_ID_ and RD.KEY_ in (:rootDefinitionKeys))
        """);
    assertThat(where.params())
        .containsExactly(Map.entry("rootDefinitionKeys", List.of("rootFlow", "parentFlow")));
  }

  @Test
  @SuppressWarnings("unchecked")
  void resolveTheKeysToDefinitionIdsThenMeasureTheScopeWithAQueryThatStopsPastTheBound() {
    when(jdbc.queryForList(anyString(), any(Map.class), eq(String.class)))
        .thenReturn(ROOT_DEFINITIONS);
    when(jdbc.queryForObject(anyString(), any(Map.class), eq(Long.class)))
        .thenReturn((long) IncidentChainQuery.SCOPE_FIRST_BOUND);

    assertThat(query.rootScope(ROOT_SCOPED)).as("a scope of exactly the bound").isEqualTo(SMALL);

    ArgumentCaptor<Map<String, Object>> keys = ArgumentCaptor.forClass(Map.class);
    verify(jdbc).queryForList(
        eq("select ID_ from cadenzaflow.ACT_RE_PROCDEF where KEY_ in (:rootDefinitionKeys)"),
        keys.capture(), eq(String.class));
    assertThat(keys.getValue())
        .containsExactly(Map.entry("rootDefinitionKeys", List.of("rootFlow", "parentFlow")));
    ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
    verify(jdbc).queryForObject(eq("""
        select count(*) from (select PI.ID_ from cadenzaflow.ACT_RU_EXECUTION ROOT \
        join cadenzaflow.ACT_RU_EXECUTION PI on PI.ROOT_PROC_INST_ID_ = ROOT.ID_ \
        where ROOT.PROC_DEF_ID_ in (:rootDefinitionIds) and ROOT.ID_ = ROOT.PROC_INST_ID_
        fetch first :scopeRows rows only) SCOPE"""), params.capture(), eq(Long.class));
    assertThat(params.getValue())
        .containsEntry("rootDefinitionIds", ROOT_DEFINITIONS)
        .containsEntry("scopeRows", IncidentChainQuery.SCOPE_FIRST_BOUND + 1);
  }

  @Test
  @SuppressWarnings("unchecked")
  void testPerChainWhenTheScopeHoldsMoreThanTheBound() {
    when(jdbc.queryForList(anyString(), any(Map.class), eq(String.class)))
        .thenReturn(ROOT_DEFINITIONS);
    when(jdbc.queryForObject(anyString(), any(Map.class), eq(Long.class)))
        .thenReturn(IncidentChainQuery.SCOPE_FIRST_BOUND + 1L);

    assertThat(query.rootScope(ROOT_SCOPED)).isEqualTo(WIDE);
  }

  @Test
  @SuppressWarnings("unchecked")
  void testPerChainWithoutMeasuringWhenNoDefinitionHasTheKeys() {
    when(jdbc.queryForList(anyString(), any(Map.class), eq(String.class))).thenReturn(List.of());

    assertThat(query.rootScope(ROOT_SCOPED)).isEqualTo(IncidentChainQuery.RootScope.PER_CHAIN);
    verify(jdbc, never()).queryForObject(anyString(), any(Map.class), eq(Long.class));
    // Per chain with the keys, which no root instance has: the list is empty, as before.
    assertThat(query.where(ROOT_SCOPED, IncidentChainQuery.RootScope.PER_CHAIN).params())
        .containsExactly(Map.entry("rootDefinitionKeys", List.of("rootFlow", "parentFlow")));
  }

  @Test
  void askNoScopeQuestionWithoutARootKey() {
    assertThat(query.rootScope(NO_FILTER)).isEqualTo(IncidentChainQuery.RootScope.PER_CHAIN);
    verifyNoInteractions(jdbc);
  }

  @Test
  @SuppressWarnings("unchecked")
  void countAndPageReadWithTheShapeTheyAreGiven() {
    Sort newestFirst = Sort.by(Sort.Order.desc("incidentTimestamp"));
    query.count(ROOT_SCOPED, SMALL);
    query.page(ROOT_SCOPED, SMALL, newestFirst, 0, 50);
    query.count(ROOT_SCOPED, WIDE);
    query.page(ROOT_SCOPED, WIDE, newestFirst, 0, 50);

    ArgumentCaptor<String> counts = ArgumentCaptor.forClass(String.class);
    verify(jdbc, times(2)).queryForObject(counts.capture(), any(Map.class), eq(Long.class));
    ArgumentCaptor<String> pages = ArgumentCaptor.forClass(String.class);
    verify(jdbc, times(2)).query(pages.capture(), any(Map.class), any(RowMapper.class));
    assertThat(counts.getAllValues().get(0)).contains(SCOPE_FIRST);
    assertThat(pages.getAllValues().get(0)).contains(SCOPE_FIRST);
    assertThat(counts.getAllValues().get(1)).contains(PER_CHAIN);
    assertThat(pages.getAllValues().get(1)).contains(PER_CHAIN);
  }

  @Test
  void leaveTheRootScopeOutWhenNoRootKeyIsGiven() {
    assertThat(query.where(NO_FILTER).sql()).doesNotContain("ROOT_PROC_INST_ID_");
    assertThat(NO_FILTER.rootProcessDefinitionKeyIn()).isEmpty();
  }

  @Test
  void orderByTheListsSortWithTheIdAsTieBreaker() {
    assertThat(IncidentChainQuery.orderBy(Sort.by(Sort.Order.desc("incidentTimestamp"),
        Sort.Order.asc("activityId"))))
        .isEqualTo("order by RES.INCIDENT_TIMESTAMP_ desc, RES.ACTIVITY_ID_ asc, RES.ID_ asc");
    assertThat(IncidentChainQuery.orderBy(Sort.by(Sort.Order.desc("id"))))
        .as("an explicit id order is the tie-breaker already").isEqualTo("order by RES.ID_ desc");
    assertThat(IncidentChainQuery.orderBy(Sort.unsorted())).isEqualTo("order by RES.ID_ asc");
  }

  @Test
  void refuseASortFieldWithoutAColumn() {
    Sort unknown = Sort.by("annotation");

    assertThatIllegalArgumentException().isThrownBy(() -> IncidentChainQuery.orderBy(unknown))
        .withMessageContaining("annotation");
  }

  @Test
  @SuppressWarnings("unchecked")
  void pageAndCountReadTheSameChains() {
    when(jdbc.queryForObject(anyString(), any(Map.class), eq(Long.class))).thenReturn(3L);

    assertThat(query.count(NO_FILTER, IncidentChainQuery.RootScope.PER_CHAIN)).isEqualTo(3);
    query.page(NO_FILTER, IncidentChainQuery.RootScope.PER_CHAIN,
        Sort.by(Sort.Order.desc("incidentTimestamp")), 40, 20);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
    verify(jdbc).query(sql.capture(), params.capture(), any(RowMapper.class));
    assertThat(sql.getValue())
        .startsWith("""
            select RES.* from cadenzaflow.ACT_RU_INCIDENT RES
            where  RES.ID_ = RES.ROOT_CAUSE_INCIDENT_ID_
            """)
        .endsWith("""
            order by RES.INCIDENT_TIMESTAMP_ desc, RES.ID_ asc
            offset :offset rows fetch next :limit rows only""");
    assertThat(params.getValue()).containsEntry("offset", 40L).containsEntry("limit", 20);
    verify(jdbc).queryForObject(eq("""
        select count(*) from cadenzaflow.ACT_RU_INCIDENT RES
        where  RES.ID_ = RES.ROOT_CAUSE_INCIDENT_ID_
        """), any(Map.class), eq(Long.class));
  }
}
