package org.opentmf.cadenzaflow.extensions.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.cadenzaflow.bpm.engine.impl.persistence.entity.IncidentEntity;
import org.cadenzaflow.bpm.engine.runtime.Incident;
import org.opentmf.cadenzaflow.extensions.model.incident.list.IncidentListFilter;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The incident list with ONE row per chain (CF-INCIDENT-LIST-ONE-ROW-PER-CHAIN-1,
 * {@code rootCauseOnly=true}): only the ORIGINATING incident of each chain, the one whose id
 * is its own {@code rootCauseIncidentId}. The copies the engine propagates into each calling
 * instance are left out, so a failure two call activities deep is one row, and offset, limit
 * and the total count count chains. The same predicate the grouped report selects with.
 *
 * <p>The stock {@code IncidentQuery} has no such restriction and the engine has no native
 * incident query, so this reads {@code ACT_RU_INCIDENT} with JDBC, as the grouped report does,
 * and maps each row into the engine's own {@code IncidentEntity}: the list then renders it
 * exactly as it renders a stock query row. Every list filter is expressed here with the stock
 * query's semantics, column for column (pinned by {@code IncidentChainQueryTests} and the IT);
 * the default list - {@code rootCauseOnly} absent or false - does not come through here.</p>
 *
 * <p>Like every endpoint under {@code /engine-rest}, this runs without an authenticated engine
 * user, so the stock query applies no authorization or tenant check either; nor does this.</p>
 *
 * @author Cezmi Aslan
 */
@Component
public class IncidentChainQuery {

  static final String INCIDENT = "ACT_RU_INCIDENT";
  static final String PROCESS_DEFINITION = "ACT_RE_PROCDEF";
  static final String EXECUTION = "ACT_RU_EXECUTION";
  private static final String NEXT_CONDITION = "and    RES.";
  private static final String ID_COLUMN = "ID_";
  private static final String INCIDENT_TYPE = "INCIDENT_TYPE_";
  private static final String ACTIVITY_ID = "ACTIVITY_ID_";
  private static final String PROCESS_INSTANCE_ID = "PROC_INST_ID_";
  private static final String PROCESS_DEFINITION_ID = "PROC_DEF_ID_";
  private static final String EXECUTION_ID = "EXECUTION_ID_";
  private static final String ROOT_CAUSE_INCIDENT_ID = "ROOT_CAUSE_INCIDENT_ID_";
  private static final String TENANT_ID = "TENANT_ID_";

  /** The list's sort vocabulary ({@code IncidentRow} attribute names) to incident columns. */
  private static final Map<String, String> ORDER_COLUMN = Map.ofEntries(
      Map.entry("id", ID_COLUMN),
      Map.entry("incidentTimestamp", "INCIDENT_TIMESTAMP_"),
      Map.entry("incidentType", INCIDENT_TYPE),
      Map.entry("incidentMessage", "INCIDENT_MSG_"),
      Map.entry("activityId", ACTIVITY_ID),
      Map.entry("processInstanceId", PROCESS_INSTANCE_ID),
      Map.entry("processDefinitionId", PROCESS_DEFINITION_ID),
      Map.entry("executionId", EXECUTION_ID),
      Map.entry("causeIncidentId", "CAUSE_INCIDENT_ID_"),
      Map.entry("rootCauseIncidentId", ROOT_CAUSE_INCIDENT_ID),
      Map.entry("configuration", "CONFIGURATION_"),
      Map.entry("tenantId", TENANT_ID));

  /**
   * The largest root scope, in executions under its root instances, that is resolved before
   * the sort (see {@link #rootScope}). Read off the plan probe's ladder
   * (IncidentGroupQueryPlanProbeIT): resolving a scope first costs about its size, so up to
   * this bound it stays far under the per-chain shape's worst case, a narrow and old scope.
   */
  static final int SCOPE_FIRST_BOUND = 20_000;

  private final NamedParameterJdbcTemplate jdbc;
  private final EngineSqlSupport sql;

  public IncidentChainQuery(NamedParameterJdbcTemplate jdbc, EngineSqlSupport sql) {
    this.jdbc = jdbc;
    this.sql = sql;
  }

  /**
   * How this filter's root scope is read: resolved before the sort only when it holds at most
   * {@link #SCOPE_FIRST_BOUND} executions. Asked once per list call and handed to {@link #count}
   * and {@link #page}. The statement cannot tell the planner whether a key is narrow or wide,
   * and each shape is fast for one and slow for the other: resolved first, a wide scope builds
   * its whole set; tested per chain, a narrow and old scope walks almost every chain of the
   * database before its page is full.
   *
   * <p>Two small queries. The keys are resolved to their definition ids first, so the scope is
   * read from the root instances' own definition column, whose statistics the planner knows
   * per definition; reached through the join with the definition table, it guessed. Then one
   * check, which stops reading past the bound, measures the scope. Without a root key there is
   * no scope and no query; without a definition of the keys the chains are tested per chain,
   * which finds none. A definition deployed after the first query is in the next call's scope.
   * </p>
   */
  public RootScope rootScope(IncidentListFilter filter) {
    if (!has(filter.rootProcessDefinitionKeyIn())) {
      return RootScope.PER_CHAIN;
    }
    // Built like count's and page's statements: constant text and the validated table prefix
    // only; every value is a named parameter.
    StringBuilder lookup = new StringBuilder("select ID_ from ")
        .append(sql.table(PROCESS_DEFINITION)).append(" where KEY_ in (:rootDefinitionKeys)");
    List<String> definitionIds = jdbc.queryForList(lookup.toString(),
        Map.of("rootDefinitionKeys", filter.rootProcessDefinitionKeyIn()), String.class);
    if (definitionIds.isEmpty()) {
      return RootScope.PER_CHAIN;
    }
    StringBuilder check = new StringBuilder("select count(*) from (select PI.ID_ from ")
        .append(rootPath()).append("\nfetch first :scopeRows rows only) SCOPE");
    Long executions = jdbc.queryForObject(check.toString(), Map.of(
        "rootDefinitionIds", definitionIds,
        "scopeRows", SCOPE_FIRST_BOUND + 1), Long.class);
    return new RootScope(executions != null && executions <= SCOPE_FIRST_BOUND, definitionIds);
  }

  /** The sortable field names, for the guard that keeps them equal to the stock mapping's. */
  public static Set<String> sortableFields() {
    return ORDER_COLUMN.keySet();
  }

  /** How many chains match the filter; the scope as {@link #rootScope} answered. */
  public long count(IncidentListFilter filter, RootScope scope) {
    Where where = where(filter, scope);
    // Built like IncidentGroupRepository's statements: constant text, the validated table
    // prefix and the allowlisted sort columns only; every value is a named parameter.
    StringBuilder select = new StringBuilder("select count(*) from ")
        .append(sql.table(INCIDENT)).append(" RES\n").append(where.sql());
    Long count = jdbc.queryForObject(select.toString(), where.params(), Long.class);
    return count == null ? 0 : count;
  }

  /** One page of the chains' originating incidents, in the list's sort order. */
  public List<Incident> page(IncidentListFilter filter, RootScope scope, Sort sort,
      long offset, int limit) {
    Where where = where(filter, scope);
    Map<String, Object> params = new LinkedHashMap<>(where.params());
    params.put("offset", offset);
    params.put("limit", limit);
    StringBuilder select = new StringBuilder("select RES.* from ")
        .append(sql.table(INCIDENT)).append(" RES\n").append(where.sql()).append(orderBy(sort))
        .append("\noffset :offset rows fetch next :limit rows only");
    return jdbc.query(select.toString(), params, IncidentChainQuery::toIncident);
  }

  /** The WHERE clause with the root scope tested per chain. */
  Where where(IncidentListFilter filter) {
    return where(filter, RootScope.PER_CHAIN);
  }

  /** The WHERE clause and its parameters; each filter with the stock query's semantics. */
  Where where(IncidentListFilter filter, RootScope scope) {
    StringBuilder text = new StringBuilder("where  RES.ID_ = RES.ROOT_CAUSE_INCIDENT_ID_\n");
    Map<String, Object> params = new LinkedHashMap<>();
    equalTo(text, params, INCIDENT_TYPE, "incidentType", filter.incidentType());
    if (has(filter.processDefinitionKeyIn())) {
      text.append("and    exists (select 1 from ").append(sql.table(PROCESS_DEFINITION))
          .append(" PD where PD.ID_ = RES.PROC_DEF_ID_ and PD.KEY_ in (:definitionKeys))\n");
      params.put("definitionKeys", filter.processDefinitionKeyIn());
    }
    if (has(filter.rootProcessDefinitionKeyIn())) {
      // The chain's ROOT instance, as the grouped report finds it: the failing instance's
      // ROOT_PROC_INST_ID_, then that instance's definition. Both shapes give the same chains.
      if (scope.first()) {
        // From the root definitions DOWN, each step on an engine index: the scope, then its
        // incidents.
        text.append("and    RES.PROC_INST_ID_ in (select PI.ID_ from ").append(rootPath())
            .append(")\n");
        params.put("rootDefinitionIds", scope.definitionIds());
      } else {
        // Per chain: the incidents are read in the list's order and each is tested.
        text.append("and    exists (select 1 from ").append(sql.table(EXECUTION))
            .append(" PI join ").append(sql.table(EXECUTION))
            .append(" ROOT on ROOT.ID_ = PI.ROOT_PROC_INST_ID_ join ")
            .append(sql.table(PROCESS_DEFINITION))
            .append(" RD on RD.ID_ = ROOT.PROC_DEF_ID_ where PI.ID_ = RES.PROC_INST_ID_")
            .append(" and RD.KEY_ in (:rootDefinitionKeys))\n");
        params.put("rootDefinitionKeys", filter.rootProcessDefinitionKeyIn());
      }
    }
    equalTo(text, params, PROCESS_DEFINITION_ID, "processDefinitionId", filter.processDefinitionId());
    equalTo(text, params, PROCESS_INSTANCE_ID, "processInstanceId", filter.processInstanceId());
    equalTo(text, params, EXECUTION_ID, "executionId", filter.executionId());
    equalTo(text, params, ACTIVITY_ID, "activityId", filter.activityId());
    equalTo(text, params, "FAILED_ACTIVITY_ID_", "failedActivityId", filter.failedActivityId());
    if (filter.incidentMessageLike() != null) {
      text.append(NEXT_CONDITION).append("INCIDENT_MSG_ like :incidentMessageLike\n");
      params.put("incidentMessageLike", filter.incidentMessageLike());
    }
    // The list's window is half-open, after INCLUSIVE: the same bound the stock path reaches
    // with its strict '>' and after - 1 ms.
    time(text, params, ">=", "incidentTimestampAfter", filter.incidentTimestampAfter());
    time(text, params, "<", "incidentTimestampBefore", filter.incidentTimestampBefore());
    in(text, params, TENANT_ID, "tenantIds", filter.tenantIdIn());
    in(text, params, "JOB_DEF_ID_", "jobDefinitionIds", filter.jobDefinitionIdIn());
    equalTo(text, params, ROOT_CAUSE_INCIDENT_ID, "rootCauseIncidentId",
        filter.rootCauseIncidentId());
    return new Where(text.toString(), params);
  }

  /** The root definitions' root instances, and every execution under them. */
  private String rootPath() {
    return sql.table(EXECUTION) + " ROOT join " + sql.table(EXECUTION)
        + " PI on PI.ROOT_PROC_INST_ID_ = ROOT.ID_"
        + " where ROOT.PROC_DEF_ID_ in (:rootDefinitionIds) and ROOT.ID_ = ROOT.PROC_INST_ID_";
  }

  /** The sort as an ORDER BY, the id last as the tie-breaker so pages never overlap. */
  static String orderBy(Sort sort) {
    StringBuilder text = new StringBuilder();
    boolean byId = false;
    for (Sort.Order order : sort) {
      String column = ORDER_COLUMN.get(order.getProperty());
      if (column == null) {
        throw new IllegalArgumentException("No incident column for sort field '"
            + order.getProperty() + "' - the sort allowlist and IncidentChainQuery have drifted");
      }
      byId |= ID_COLUMN.equals(column);
      text.append(text.isEmpty() ? "order by " : ", ")
          .append("RES.").append(column).append(order.isAscending() ? " asc" : " desc");
    }
    if (!byId) {
      text.append(text.isEmpty() ? "order by " : ", ").append("RES.ID_ asc");
    }
    return text.toString();
  }

  record Where(String sql, Map<String, Object> params) {}

  /**
   * A list call's root scope: whether it is resolved before the sort, and the root definition
   * ids it is resolved from (empty when the call has no root key or no definition has it).
   */
  public record RootScope(boolean first, List<String> definitionIds) {

    /** No scope resolved first: the chains are tested per chain, or there is no scope. */
    public static final RootScope PER_CHAIN = new RootScope(false, List.of());

    public RootScope {
      definitionIds = List.copyOf(definitionIds);
    }
  }

  private static Incident toIncident(ResultSet rs, int rowNum) throws SQLException {
    IncidentEntity incident = new IncidentEntity();
    incident.setId(rs.getString(ID_COLUMN));
    incident.setRevision(rs.getInt("REV_"));
    incident.setIncidentTimestamp(rs.getTimestamp("INCIDENT_TIMESTAMP_"));
    incident.setIncidentType(rs.getString(INCIDENT_TYPE));
    incident.setIncidentMessage(rs.getString("INCIDENT_MSG_"));
    incident.setExecutionId(rs.getString(EXECUTION_ID));
    incident.setActivityId(rs.getString(ACTIVITY_ID));
    incident.setFailedActivityId(rs.getString("FAILED_ACTIVITY_ID_"));
    incident.setProcessInstanceId(rs.getString(PROCESS_INSTANCE_ID));
    incident.setProcessDefinitionId(rs.getString(PROCESS_DEFINITION_ID));
    incident.setCauseIncidentId(rs.getString("CAUSE_INCIDENT_ID_"));
    incident.setRootCauseIncidentId(rs.getString(ROOT_CAUSE_INCIDENT_ID));
    incident.setConfiguration(rs.getString("CONFIGURATION_"));
    incident.setTenantId(rs.getString(TENANT_ID));
    incident.setJobDefinitionId(rs.getString("JOB_DEF_ID_"));
    incident.setAnnotation(rs.getString("ANNOTATION_"));
    return incident;
  }

  private static void equalTo(StringBuilder text, Map<String, Object> params, String column,
      String name, String value) {
    if (value != null) {
      text.append(NEXT_CONDITION).append(column).append(" = :").append(name).append('\n');
      params.put(name, value);
    }
  }

  private static void in(StringBuilder text, Map<String, Object> params, String column,
      String name, List<String> values) {
    if (has(values)) {
      text.append(NEXT_CONDITION).append(column).append(" in (:").append(name).append(")\n");
      params.put(name, values);
    }
  }

  private static void time(StringBuilder text, Map<String, Object> params, String operator,
      String name, Date value) {
    if (value != null) {
      text.append(NEXT_CONDITION).append("INCIDENT_TIMESTAMP_ ").append(operator)
          .append(" :").append(name).append('\n');
      params.put(name, value);
    }
  }

  private static boolean has(List<String> values) {
    return values != null && !values.isEmpty();
  }
}
