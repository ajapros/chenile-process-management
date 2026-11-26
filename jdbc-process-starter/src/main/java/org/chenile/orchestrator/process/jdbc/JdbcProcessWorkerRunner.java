package org.chenile.orchestrator.process.jdbc;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.chenile.core.tenant.TenantScope;
import org.chenile.core.tenant.TenantSupplier;
import org.chenile.orchestrator.process.model.WorkerDto;
import org.chenile.orchestrator.process.utils.api.BatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.CommandLineRunner;

/**
 * Claims and runs JDBC work items. With a database per tenant each cycle visits every tenant named
 * by the {@link TenantSupplier}, running as that tenant ({@link TenantScope}) so the claim and the
 * work reach its database; a failing tenant is logged and does not stop the others. Without tenants
 * it polls once per cycle, as before.
 */
public class JdbcProcessWorkerRunner implements CommandLineRunner {
  private static final Logger logger = LoggerFactory.getLogger(JdbcProcessWorkerRunner.class);
  private final JdbcProcessWorkerRepository repository;
  private final JdbcProcessWorkerProperties properties;
  private final ObjectProvider<BatchService<?>> batchServiceProvider;
  private final ObjectMapper objectMapper;
  private final TenantSupplier tenantSupplier;
  private final TenantScope tenantScope;

  public JdbcProcessWorkerRunner(
      JdbcProcessWorkerRepository repository,
      JdbcProcessWorkerProperties properties,
      ObjectProvider<BatchService<?>> batchServiceProvider,
      ObjectMapper objectMapper,
      TenantSupplier tenantSupplier,
      TenantScope tenantScope) {
    this.tenantSupplier = tenantSupplier;
    this.tenantScope = tenantScope;
    this.repository = repository;
    this.properties = properties;
    this.batchServiceProvider = batchServiceProvider;
    this.objectMapper = objectMapper;
  }

  @Override
  public void run(String... args) throws Exception {
    if (!properties.runWorker) {
      return;
    }
    do {
      boolean processed = processEachTenant();
      if (properties.runOnce) {
        return;
      }
      if (!processed) {
        Thread.sleep(properties.pollIntervalMillis);
      }
    } while (true);
  }

  /** One item from every tenant's queue; true if any tenant had work. */
  public boolean processEachTenant() {
    List<String> tenants = tenantSupplier.tenants();
    if (tenants.isEmpty()) return processOne();
    boolean processed = false;
    for (String tenant : tenants) {
      try {
        processed |= tenantScope.call(tenant, this::processOne);
      } catch (Exception failure) {
        logger.error("JDBC process worker poll failed for tenant {}", tenant, failure);
      }
    }
    return processed;
  }

  public boolean processOne() {
    return repository
        .claimNext(properties.workerId, properties.lockSeconds, properties.maxAttempts)
        .map(this::execute)
        .orElse(false);
  }

  private boolean execute(JdbcProcessWorkItem item) {
    try {
      BatchService<?> batchService = batchServiceProvider.getIfAvailable();
      if (batchService == null) {
        throw new IllegalStateException(
            "No BatchService bean available for JDBC process worker execution");
      }
      WorkerDto workerDto = objectMapper.readValue(item.payload, WorkerDto.class);
      boolean started = batchService.startWorker(workerDto);
      if (!started) {
        throw new IllegalStateException(
            "BatchService did not start worker for " + item.idempotencyKey);
      }
      repository.markSuccess(item.id);
      return true;
    } catch (Exception e) {
      logger.error(
          "Process work failed id={} idempotencyKey={} attempt={}/{}",
          item.id,
          item.idempotencyKey,
          item.attempt,
          properties.maxAttempts,
          e);
      repository.markFailure(item.id, item.attempt, properties.maxAttempts, e.getMessage());
      return true;
    }
  }
}
