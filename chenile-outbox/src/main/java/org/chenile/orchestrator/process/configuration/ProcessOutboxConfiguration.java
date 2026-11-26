package org.chenile.orchestrator.process.configuration;

import java.time.Duration;
import org.chenile.core.tenant.TenantScope;
import org.chenile.core.tenant.TenantSupplier;
import org.chenile.orchestrator.process.outbox.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration
@EnableScheduling
public class ProcessOutboxConfiguration {
  @Bean
  @ConditionalOnMissingBean(
      OutboxCommandRegistry.class)
  OutboxCommandRegistry outboxCommandRegistry(java.util.List<OutboxCommandLifecycle<?>> commands) {
    return new OutboxCommandRegistry(commands);
  }

  @Bean
  ProcessOutboxRepository processOutboxRepository(
      JdbcTemplate jdbc, PlatformTransactionManager manager, TenantScope tenantScope) {
    return new ProcessOutboxRepository(jdbc, manager, tenantScope);
  }

  @Bean
  OutboxDispatcher outboxDispatcher(
      ProcessOutboxRepository repository,
      OutboxCommandRegistry commands,
      @Value("${chenile.process.outbox.worker-id:${HOSTNAME:local-outbox}}") String workerId,
      @Value("${chenile.process.outbox.lock-seconds:300}") int lockSeconds,
      @Value("${chenile.process.outbox.max-attempts:5}") int attempts) {
    OutboxRetryPolicy policy = OutboxRetryPolicy.defaults();
    policy.maxAttempts = attempts;
    return new OutboxDispatcher(repository, commands, policy, workerId, lockSeconds);
  }

  /**
   * Polls every tenant's outbox. The tenants come from chenile-core's {@link TenantSupplier}: an
   * application bean, {@code chenile.tenants}, the multi-datasource-utils tenants, or none (a single
   * tenant, polled once without switching).
   */
  @Bean
  TenantAwareOutboxPoller tenantAwareOutboxPoller(
      OutboxDispatcher dispatcher, TenantSupplier tenantSupplier, TenantScope tenantScope) {
    return new TenantAwareOutboxPoller(dispatcher, tenantSupplier, tenantScope);
  }

  @Bean
  @ConditionalOnProperty(
      name = "chenile.process.outbox.run-dispatcher",
      havingValue = "true",
      matchIfMissing = true)
  SchedulingConfigurer processOutboxScheduling(
      TenantAwareOutboxPoller poller,
      @Value("${chenile.process.outbox.poll-interval-millis:1000}") long intervalMillis) {
    if (intervalMillis < 1)
      throw new IllegalArgumentException("Positive outbox poll interval required");
    return tasks -> tasks.addFixedDelayTask(poller::poll, Duration.ofMillis(intervalMillis));
  }
}
