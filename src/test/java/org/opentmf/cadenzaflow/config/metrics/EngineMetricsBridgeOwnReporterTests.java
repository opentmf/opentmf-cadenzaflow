package org.opentmf.cadenzaflow.config.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.cadenzaflow.bpm.engine.ProcessEngine;
import org.cadenzaflow.bpm.engine.ProcessEngineConfiguration;
import org.cadenzaflow.bpm.engine.impl.cfg.StandaloneInMemProcessEngineConfiguration;
import org.cadenzaflow.bpm.model.bpmn.Bpmn;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Two engines on ONE database, as two pods of one deployment are. Each writes its meter rows
 * under its own reporter (its host name), and each bridge must publish only its own engine's
 * count, so that a sum over the pods is the real total.
 */
@TestInstance(Lifecycle.PER_CLASS)
@TestMethodOrder(OrderAnnotation.class)
class EngineMetricsBridgeOwnReporterTests {

  private static final String ROOT_STARTS = "cadenzaflow.engine.root.process.instance.start";

  private ProcessEngine engineA;
  private ProcessEngine engineB;

  @BeforeAll
  void bootTwoEnginesOnOneDatabase() {
    engineA = boot("own-reporter-a", "pod-a");
    engineB = boot("own-reporter-b", "pod-b");

    engineA
        .getRepositoryService()
        .createDeployment()
        .addModelInstance(
            "ownReporterProbe.bpmn",
            Bpmn.createExecutableProcess("ownReporterProbe")
                .camundaHistoryTimeToLive(180)
                .startEvent()
                .userTask("wait")
                .endEvent()
                .done())
        .deploy();

    engineA.getRuntimeService().startProcessInstanceByKey("ownReporterProbe");
    engineA.getRuntimeService().startProcessInstanceByKey("ownReporterProbe");
    engineB.getRuntimeService().startProcessInstanceByKey("ownReporterProbe");

    flush(engineA);
    flush(engineB);
  }

  private static ProcessEngine boot(String engineName, String hostname) {
    StandaloneInMemProcessEngineConfiguration configuration =
        new StandaloneInMemProcessEngineConfiguration();
    configuration.setProcessEngineName(engineName);
    configuration.setHostname(hostname);
    configuration.setJdbcUrl("jdbc:h2:mem:metrics-bridge-own-reporter;DB_CLOSE_DELAY=-1");
    configuration.setDatabaseSchemaUpdate(ProcessEngineConfiguration.DB_SCHEMA_UPDATE_TRUE);
    configuration.setJobExecutorActivate(false);
    return configuration.buildProcessEngine();
  }

  private static void flush(ProcessEngine engine) {
    ((StandaloneInMemProcessEngineConfiguration) engine.getProcessEngineConfiguration())
        .getDbMetricsReporter()
        .reportNow();
  }

  @AfterAll
  void shutdown() {
    if (engineB != null) {
      engineB.close();
    }
    if (engineA != null) {
      engineA.close();
    }
  }

  private static double rootStarts(ProcessEngine engine) {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    new EngineMetricsBridge(engine).bindTo(registry);
    double count = registry.find(ROOT_STARTS).functionCounter().count();
    registry.close();
    return count;
  }

  @Test
  @Order(1)
  void twoEnginesOnOneDatabase_eachPublishOnlyTheirOwnCount() {
    assertEquals(2.0, rootStarts(engineA), "engine A started two root instances");
    assertEquals(1.0, rootStarts(engineB), "engine B started one root instance");
  }

  // Runs last: it starts one more instance on engine A.
  @Test
  @Order(2)
  void anEnginesOwnCountIsCurrentBeforeItsFlush() {
    double before = rootStarts(engineA);
    engineA.getRuntimeService().startProcessInstanceByKey("ownReporterProbe");

    // No flush: the engine adds its own unflushed count to the stored sum at read time.
    assertEquals(before + 1, rootStarts(engineA), "the new start is counted before the flush");
    flush(engineA);
    assertEquals(before + 1, rootStarts(engineA), "and counted once after it");
  }
}
