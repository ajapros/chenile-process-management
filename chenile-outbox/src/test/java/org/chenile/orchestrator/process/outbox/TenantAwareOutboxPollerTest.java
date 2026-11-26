package org.chenile.orchestrator.process.outbox;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.chenile.core.context.ContextContainer;
import org.chenile.core.tenant.TenantScope;
import org.chenile.core.tenant.TenantSupplier;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Database-per-tenant outbox: each tenant has its own outbox table behind a tenant-routing
 * DataSource, configured like multi-datasource-utils' TenantRoutingDataSource (route on the pinned
 * tenant, then the ContextContainer tenant; no lenient fallback; tenant1 as the default).
 */
class TenantAwareOutboxPollerTest {
  private final Map<String, JdbcTemplate> tenantDatabases = new LinkedHashMap<>();
  private final TenantScope tenantScope = new TenantScope();
  private DataSourceTransactionManager manager;
  private ProcessOutboxRepository repository;
  private TransactionTemplate transaction;
  private JdbcTemplate routedJdbc;
  private ContextContainer.ContextSnapshot original;

  @BeforeEach
  void setUp() throws Exception {
    original = ContextContainer.getInstance().snapshot();
    Map<Object, Object> targets = new LinkedHashMap<>();
    for (String tenant : List.of("tenant1", "tenant2")) {
      JdbcDataSource data = new JdbcDataSource();
      data.setURL(
          "jdbc:h2:mem:" + tenant + "_" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
      try (var connection = data.getConnection()) {
        ScriptUtils.executeSqlScript(
            connection, new ClassPathResource("chenile-process-outbox-schema.sql"));
      }
      targets.put(tenant, data);
      tenantDatabases.put(tenant, new JdbcTemplate(data));
    }
    AbstractRoutingDataSource routing =
        new AbstractRoutingDataSource() {
          @Override
          protected Object determineCurrentLookupKey() {
            String tenant = tenantScope.pinnedTenant();
            if (tenant == null) tenant = ContextContainer.getInstance().getTenant();
            return tenant == null || tenant.isBlank() ? null : tenant.trim();
          }
        };
    routing.setTargetDataSources(targets);
    routing.setDefaultTargetDataSource(targets.get("tenant1"));
    routing.setLenientFallback(false);
    routing.afterPropertiesSet();
    DataSource routed = routing;
    manager = new DataSourceTransactionManager(routed);
    transaction = new TransactionTemplate(manager);
    routedJdbc = new JdbcTemplate(routed);
    repository = new ProcessOutboxRepository(routedJdbc, manager, tenantScope);
  }

  @AfterEach
  void restoreContext() {
    ContextContainer.getInstance().restore(original);
  }

  @Test
  void schedulerThreadWithoutTenantOnlyDrainsTheDefaultTenant() {
    enqueueAs("tenant1", command("p1", "tenant1"));
    enqueueAs("tenant2", command("p2", "tenant2"));
    noTenant();

    poller(dispatcher(ignored -> {}), List::of).poll();

    assertEquals(0L, pending("tenant1"));
    assertEquals(1L, pending("tenant2"), "the reported bug: tenant2's outbox is never drained");
  }

  @Test
  void drainsEveryTenantOnThatTenantsOwnDatabase() {
    enqueueAs("tenant1", command("p1", "tenant1"));
    enqueueAs("tenant2", command("p2a", "tenant2"));
    enqueueAs("tenant2", command("p2b", "tenant2"));
    noTenant();
    List<String> handled = new ArrayList<>();

    poller(
            dispatcher(
                c -> {
                  String tenant = ContextContainer.getInstance().getTenant();
                  // The handler's own reads go to the database that holds the row it is handling.
                  Long sameDatabase =
                      routedJdbc.queryForObject(
                          "select count(*) from chenile_process_outbox where id=?",
                          Long.class,
                          c.id);
                  handled.add(c.processId + "@" + tenant + ":" + sameDatabase);
                }),
            () -> List.of("tenant1", "tenant2"))
        .poll();

    assertEquals(List.of("p1@tenant1:1", "p2a@tenant2:1", "p2b@tenant2:1"), handled);
    assertEquals(1L, done("tenant1"));
    assertEquals(2L, done("tenant2"));
    assertEquals(0L, pending("tenant1") + pending("tenant2"));
    assertEquals("", ContextContainer.getInstance().getTenant(), "scheduler context restored");
  }

  @Test
  void aBrokenTenantDoesNotStopTheOthers() {
    enqueueAs("tenant2", command("p2", "tenant2"));
    noTenant();
    List<String> handled = new ArrayList<>();

    // "unknown" has no DataSource, so routing fails for it, exactly as in multi-datasource-utils.
    poller(
            dispatcher(c -> handled.add(c.processId)),
            () -> List.of("unknown", "tenant2"))
        .poll();

    assertEquals(List.of("p2"), handled);
    assertEquals(0L, pending("tenant2"));
  }

  @Test
  void aRowWithoutTenantKeepsThePollingTenant() {
    enqueueAs("tenant2", command("untagged", null));
    noTenant();
    List<String> seen = new ArrayList<>();

    poller(
            dispatcher(c -> seen.add(ContextContainer.getInstance().getTenant())),
            () -> List.of("tenant2"))
        .poll();

    assertEquals(List.of("tenant2"), seen);
    assertEquals(1L, done("tenant2"));
  }

  @Test
  void restoresTheCallersContextAfterEachTenant() {
    var context = ContextContainer.getInstance();
    context.clear();
    context.setTenant("caller");
    context.put("x-caller-only", "kept");

    poller(
            dispatcher(ignored -> {}), () -> List.of("tenant1", "tenant2"))
        .poll();

    assertEquals("caller", context.getTenant());
    assertEquals("kept", context.get("x-caller-only"));
  }

  @Test
  void blankAndDuplicateTenantsAreIgnored() {
    var poller =
        poller(
            dispatcher(ignored -> {}),
            () -> java.util.Arrays.asList(" tenant1 ", "", null, "tenant1", "tenant2"));
    assertEquals(List.of("tenant1", "tenant2"), poller.tenants());
  }

  @Test
  void aRequiresNewWriteAfterANestedCallStaysOnTheTenantsDatabase() {
    enqueueAs("tenant2", command("p2", "tenant2"));
    noTenant();
    var requiresNew = new TransactionTemplate(manager);
    requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

    poller(
            dispatcher(
                c -> {
                  if (!"p2".equals(c.processId)) return; // the follow-up itself is drained too
                  // What a nested Chenile call used to leave behind: no tenant at all.
                  ContextContainer.getInstance().clear();
                  requiresNew.executeWithoutResult(
                      tx -> assertTrue(repository.enqueue(command("follow-up", "tenant2"))));
                }),
            () -> List.of("tenant2"))
        .poll();

    assertEquals(1L, tenantDatabases.get("tenant2").queryForObject(
        "select count(*) from chenile_process_outbox where process_id='follow-up'", Long.class),
        "the follow-up landed in tenant2's database");
    assertEquals(0L, tenantDatabases.get("tenant1").queryForObject(
        "select count(*) from chenile_process_outbox where process_id='follow-up'", Long.class),
        "not in the default tenant's database");
  }

  @Test
  void aRowTaggedWithAnotherTenantIsRefused() {
    enqueueAs("tenant2", command("misfiled", "tenant1"));
    noTenant();
    List<String> handled = new ArrayList<>();

    poller(dispatcher(c -> handled.add(c.processId)), () -> List.of("tenant2")).poll();

    assertTrue(handled.isEmpty(), "the handler never ran");
    String error = tenantDatabases.get("tenant2").queryForObject(
        "select error_message from chenile_process_outbox where process_id='misfiled'", String.class);
    assertTrue(error.contains("belongs to tenant 'tenant1'"), error);
  }

  private TenantAwareOutboxPoller poller(OutboxDispatcher dispatcher, TenantSupplier tenants) {
    return new TenantAwareOutboxPoller(dispatcher, tenants, tenantScope);
  }

  private OutboxCommand command(String process, String tenant) {
    OutboxCommand command = OutboxTestSupport.emitCompleted(process, "{}");
    command.tenantId = tenant;
    return command;
  }

  private void enqueueAs(String tenant, OutboxCommand command) {
    var context = ContextContainer.getInstance();
    context.clear();
    context.setTenant(tenant);
    transaction.executeWithoutResult(tx -> assertTrue(repository.enqueue(command)));
  }

  private void noTenant() {
    ContextContainer.getInstance().clear();
  }

  private long pending(String tenant) {
    return count(tenant, "PENDING");
  }

  private long done(String tenant) {
    return count(tenant, "DONE");
  }

  private long count(String tenant, String status) {
    return tenantDatabases
        .get(tenant)
        .queryForObject(
            "select count(*) from chenile_process_outbox where status=?", Long.class, status);
  }

  private OutboxDispatcher dispatcher(Consumer<OutboxCommand> dispatch) {
    var registry =
        new OutboxCommandRegistry(
            List.of(OutboxTestSupport.command("EMIT_COMPLETED", dispatch, ignored -> {})));
    OutboxRetryPolicy policy = new OutboxRetryPolicy();
    policy.initialIntervalMillis = 0L;
    policy.maxAttempts = 2;
    return new OutboxDispatcher(repository, registry, policy, "tenant-worker", 300);
  }
}
