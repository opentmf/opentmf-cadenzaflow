# Sessions idle in transaction: measurement procedure

How to find out, on a deployed stack, whether the engine leaves database sessions in `idle in transaction`: at rest
and under load, each with its statement and its age. It applies to version 1.5.4 and later. §5 says what counts as a
finding and where to look when there is one.

## 1. Background

A load run on version 1.4.1 counted **8–22** `idle in transaction` sessions for the engine's database user. Two
deployments of the image, one that serves requests and one that runs the jobs, shared that user. Only the user and
the state were recorded, not the statement.

Version 1.4.1 set the Hikari `schema`, and the pool runs with auto-commit off
(`src/main/resources/application.yml`: `spring.datasource.hikari.auto-commit: false`). That combination leaves
sessions idle in transaction. Version 1.5.0 moved the schema into the JDBC URL (`currentSchema`) and removed the
Hikari `schema` setting. Auto-commit is still off by design: the engine runs its own transactions.

A container stress run measures the same thing on every build:
`EngineIdleInTransactionStressIT` runs a burst of engine jobs on the image's pool against a Testcontainers
PostgreSQL. It samples the role every second at rest, under the burst and in the drain, with the finding rule
of §5. `EngineIdleInTransactionControlIT` is the same scenario with the 1.4.1 Hikari `schema` put back, and
there the sampler must report findings. This procedure is the recipe for a reading on a deployed stack under
its real load, which the container run does not replace.

## 2. Preconditions (record each in the report)

| What | How to read it | Needed |
|---|---|---|
| Version of every deployment of the image | the image tag of its pods | ≥ 1.5.4 |
| Database role | `SPRING_DATASOURCE_USERNAME` of each deployment | run the query once per role |
| No Hikari `schema` | `SPRING_DATASOURCE_HIKARI_SCHEMA` in the pods' env | absent |
| Pod → address map | `kubectl get pods -o wide`, at the start AND after any restart | to tell the deployments apart |
| Reader rights | the reading role is a superuser or holds `pg_read_all_stats` | otherwise `query` reads `<insufficient privilege>` |

## 3. The query

Run it in the stack's PostgreSQL database, the one the engine connects to. Set `:'role'` to the role from §2.

```sql
-- one row per client backend of the engine's role
select now()                                              as sampled_at,
       pid,
       client_addr,
       application_name,
       state,
       wait_event_type,
       wait_event,
       round(extract(epoch from now() - xact_start))      as xact_age_s,
       round(extract(epoch from now() - state_change))    as state_age_s,
       left(regexp_replace(query, '\s+', ' ', 'g'), 300)  as last_query
from   pg_stat_activity
where  usename = :'role'
and    backend_type = 'client backend'
order  by state, state_age_s desc;
```

For an idle session, `query` is the LAST statement the session ran. In `idle in transaction` that is the statement
the open transaction last executed.

Run it from the PostgreSQL pod so no port-forward sits in the path. Append each sample to one CSV:

```bash
kubectl exec -n <ns> <postgres-pod> -- \
  psql -U <reader> -d <db> -v role=<role> -At -F ',' -f - < engine-iit.sql >> engine-iit.csv
```

## 4. Cadence

| Phase | Duration | Interval |
|---|---|---|
| **At rest (before)**: stack up, no load, after the engine pods have been Ready for ≥ 5 min | 10 min | every 5 s |
| **Under load**: a load like production's, whole run | the run | every 5 s |
| **Drain (after)**: the load has stopped and its work is done | 10 min | every 5 s |

Five seconds is below the shortest age that counts (§5) and costs one cheap catalog read per sample.

## 5. What counts, and the rule

**A finding** is a row with `state = 'idle in transaction'` and `state_age_s >= 5`. An engine command's
transaction does not sit idle for seconds between its own statements. A younger row is a transaction caught
between two statements, so it is reported in the counts but is not a finding.

**Report per phase:**

- the maximum number of findings in one sample, plus the total sample count;
- per distinct `last_query`: the count of findings, the maximum `state_age_s` and the maximum `xact_age_s`;
- the deployment, from `client_addr` mapped to a pod (§2).

**Rule:**

- **Zero findings in all three phases.** The engine leaves no session idle in transaction. Record the version, the
  role and the sample count per phase.
- **Any finding.** Record the statement and the deployment, then read the code path the statement belongs to.
  - The job acquisition (a `select` on `ACT_RU_JOB` as the executor acquires due jobs): the acquisition transaction.
  - A statement of this service's own JDBC (the `/engine-rest/extensions/incident/*` report or retry queries): that
    path, which runs on the auto-commit-off pool outside an engine command.
  - A health or validation probe: the probe.
  - A finding is not explained away by a knob (`idle_in_transaction_session_timeout` would hide it, not fix it).

## 6. What this procedure does not need

- No change to the stack or the engine, no extra logging, no restart.
- No access beyond reading `pg_stat_activity`. The sampler only reads.
