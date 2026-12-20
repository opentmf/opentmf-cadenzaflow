package org.opentmf.cadenzaflow.config.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.cadenzaflow.bpm.engine.ProcessEngine;
import org.cadenzaflow.bpm.engine.impl.cfg.StandaloneInMemProcessEngineConfiguration;
import org.cadenzaflow.bpm.engine.management.JobDefinition;
import org.cadenzaflow.bpm.engine.runtime.Job;
import org.cadenzaflow.bpm.engine.runtime.ProcessInstance;
import org.cadenzaflow.bpm.model.bpmn.Bpmn;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

/**
 * A job query that combines an activity id or a job definition id with a set of process instance
 * ids must be valid SQL and find the job. The engine's mapper wrote those criteria without the
 * AND between them, so the query failed in the persistence layer; the fix is in the engine and
 * reaches this image with the engine version that carries it.
 */
@TestInstance(Lifecycle.PER_CLASS)
class JobQueryCombinedCriteriaTests {

  private static final String ACTIVITY = "asyncStep";

  private ProcessEngine engine;
  private ProcessInstance instance;

  @BeforeAll
  void bootEngineWithOneWaitingJob() {
    StandaloneInMemProcessEngineConfiguration configuration =
        new StandaloneInMemProcessEngineConfiguration();
    configuration.setProcessEngineName("job-query-combined-criteria");
    configuration.setJdbcUrl("jdbc:h2:mem:job-query-combined-criteria;DB_CLOSE_DELAY=-1");
    configuration.setJobExecutorActivate(false);
    engine = configuration.buildProcessEngine();

    engine
        .getRepositoryService()
        .createDeployment()
        .addModelInstance(
            "jobQueryProbe.bpmn",
            Bpmn.createExecutableProcess("jobQueryProbe")
                .camundaHistoryTimeToLive(180)
                .startEvent()
                .manualTask(ACTIVITY)
                .camundaAsyncBefore()
                .endEvent()
                .done())
        .deploy();

    // The job executor is off, so the async job waits and can be queried.
    instance = engine.getRuntimeService().startProcessInstanceByKey("jobQueryProbe");
  }

  @AfterAll
  void shutdown() {
    if (engine != null) {
      engine.close();
    }
  }

  @Test
  void aJobQueryWithAnActivityIdAndProcessInstanceIds_findsTheJob() {
    List<Job> jobs = engine.getManagementService().createJobQuery()
        .activityId(ACTIVITY)
        .processInstanceIds(Set.of(instance.getId()))
        .list();

    assertThat(jobs).extracting(Job::getProcessInstanceId).containsExactly(instance.getId());
  }

  @Test
  void aJobQueryWithAJobDefinitionIdAndProcessInstanceIds_findsTheJob() {
    JobDefinition definition = engine.getManagementService().createJobDefinitionQuery()
        .activityIdIn(ACTIVITY)
        .singleResult();
    assertThat(definition).as("the async step has a job definition").isNotNull();

    List<Job> jobs = engine.getManagementService().createJobQuery()
        .jobDefinitionId(definition.getId())
        .processInstanceIds(Set.of(instance.getId()))
        .list();

    assertThat(jobs).extracting(Job::getProcessInstanceId).containsExactly(instance.getId());
  }
}
