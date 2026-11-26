package org.chenile.orchestrator.process.outbox;

import java.util.List;
import java.util.Objects;
import org.chenile.core.context.ContextContainer;
import org.chenile.core.tenant.TenantScope;
import org.chenile.core.tenant.TenantSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Drains the outbox of every tenant named by the {@link TenantSupplier}.
 *
 * <p>For each tenant the poller clears the thread's {@link ContextContainer} and runs {@link
 * OutboxDispatcher#poll()} inside {@link TenantScope#run}, which sets the tenant and pins it on the
 * thread. With a tenant-routing {@code DataSource} every connection opened while draining (the
 * claim, the handler's transaction, a {@code REQUIRES_NEW} transaction deep inside a handler, the
 * acknowledgement) therefore goes to that tenant's database, even if code the handler calls changes
 * the {@code ContextContainer}.
 *
 * <p>A failure while draining one tenant (its database is down, say) is logged and does not stop
 * the other tenants. The thread's original context is restored after each tenant. With no tenants
 * (a single-tenant deployment, or no multi-datasource-utils) this is one {@code dispatcher.poll()}
 * in the current context.
 */
public class TenantAwareOutboxPoller {
  private static final Logger logger = LoggerFactory.getLogger(TenantAwareOutboxPoller.class);

  private final OutboxDispatcher dispatcher;
  private final TenantSupplier tenants;
  private final TenantScope tenantScope;

  public TenantAwareOutboxPoller(
      OutboxDispatcher dispatcher, TenantSupplier tenants, TenantScope tenantScope) {
    this.dispatcher = dispatcher;
    this.tenants = tenants;
    this.tenantScope = tenantScope;
  }

  /** One background polling cycle across all tenants. */
  public void poll() {
    List<String> current = tenants();
    if (current.isEmpty()) {
      dispatcher.poll();
      return;
    }
    for (String tenant : current) pollTenant(tenant);
  }

  /** Drains one tenant's outbox; failures are logged, not thrown. */
  public void pollTenant(String tenant) {
    var context = ContextContainer.getInstance();
    var saved = context.snapshot();
    try {
      context.clear();
      tenantScope.run(tenant, dispatcher::poll);
    } catch (Exception failure) {
      logger.error("Process outbox poll failed for tenant {}", tenant, failure);
    } finally {
      context.restore(saved);
    }
  }

  /** The supplier's tenants, without blanks or duplicates. */
  public List<String> tenants() {
    List<String> supplied = tenants.tenants();
    if (supplied == null) return List.of();
    return supplied.stream()
        .filter(Objects::nonNull)
        .map(String::trim)
        .filter(tenant -> !tenant.isEmpty())
        .distinct()
        .toList();
  }
}
