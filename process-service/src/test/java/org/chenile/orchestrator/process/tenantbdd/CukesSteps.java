package org.chenile.orchestrator.process.tenantbdd;

import static org.chenile.core.tenant.ConfiguredTenantSupplier.MULTI_TENANT_DATA_SOURCES;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.cucumber.java.Before;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import io.cucumber.spring.CucumberContextConfiguration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.chenile.orchestrator.process.model.ProcessDto;
import org.chenile.orchestrator.process.test.SharedData;
import org.chenile.orchestrator.process.test.SpringConfig;
import org.chenile.trigger.TriggerService;
import org.chenile.trigger.model.TriggerInput;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * Process management on a database per tenant, with the outbox drained only by the background
 * poller. Unlike the other suites, nothing here calls the dispatcher: work completes only if the
 * scheduled poller reaches every tenant's outbox.
 */
@CucumberContextConfiguration
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    classes = {SpringConfig.class, TenantDataSources.class},
    properties = {
      "chenile.process.outbox.run-dispatcher=true",
      "chenile.process.outbox.poll-interval-millis=100",
      "spring.sql.init.mode=never",
      "spring.jpa.hibernate.ddl-auto=create-drop"
    })
@AutoConfigureMockMvc
@ActiveProfiles("unittest")
public class CukesSteps {
  @Autowired ApplicationContext application;

  @Before
  public void synchronousWorkers() {
    SharedData.SYNCH_MODE = true;
  }

  /**
   * Waits for the poller: the tenant's outbox must have received work, and all of it must be done.
   */
  @Then("the process outbox of tenant {string} is drained within {int} seconds")
  public void outboxDrained(String tenant, int seconds) throws InterruptedException {
    JdbcTemplate outbox = outbox(tenant);
    long deadline = System.currentTimeMillis() + seconds * 1000L;
    long waiting = count(outbox, "status in ('PENDING', 'RUNNING')");
    while (waiting > 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(100);
      waiting = count(outbox, "status in ('PENDING', 'RUNNING')");
    }
    assertTrue(
        "Tenant " + tenant + "'s outbox received no commands", count(outbox, "1 = 1") > 0);
    assertEquals(
        "Commands still waiting in tenant " + tenant + "'s outbox after " + seconds + " seconds",
        0L,
        waiting);
    assertEquals("DEAD commands in tenant " + tenant + "'s outbox", 0L, count(outbox, "status = 'DEAD'"));
  }

  /**
   * Raises ProcessCreate the way the scheduler or file watch does: from a thread that has no tenant
   * in its context, with the tenant only in the trigger's headers.
   */
  @When("a background thread raises ProcessCreate for tenant {string} with description {string}")
  public void backgroundTrigger(String tenant, String description) throws Exception {
    TriggerService triggers = application.getBean(TriggerService.class);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread thread =
        new Thread(
            () -> {
              try {
                ProcessDto process = new ProcessDto();
                process.processDefName = "chunk";
                process.description = description;
                TriggerInput input = new TriggerInput();
                input.eventId = "ProcessCreate";
                input.source = "CRON";
                input.payload = process;
                input.headers.put("x-chenile-tenant-id", tenant);
                triggers.trigger(input);
              } catch (Throwable e) {
                failure.set(e);
              }
            });
    thread.start();
    thread.join();
    if (failure.get() != null) throw new AssertionError("Trigger failed", failure.get());
  }

  @Then("tenant {string} has {int} process(es) with description {string}")
  public void processesWithDescription(String tenant, int expected, String description) {
    Long found =
        outbox(tenant)
            .queryForObject(
                "select count(*) from process_table where description = ?", Long.class, description);
    assertEquals("Processes in tenant " + tenant, expected, found == null ? 0 : found.intValue());
  }

  private JdbcTemplate outbox(String tenant) {
    @SuppressWarnings("unchecked")
    Map<String, DataSource> tenants = application.getBean(MULTI_TENANT_DATA_SOURCES, Map.class);
    DataSource database = tenants.get(tenant);
    assertNotNull("No database for tenant " + tenant, database);
    return new JdbcTemplate(database);
  }

  private static long count(JdbcTemplate outbox, String condition) {
    Long count =
        outbox.queryForObject(
            "select count(*) from chenile_process_outbox where " + condition, Long.class);
    return count == null ? 0L : count;
  }
}
