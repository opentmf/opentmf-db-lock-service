package org.opentmf.db.lock.config;

import io.micrometer.core.instrument.MeterRegistry;
import org.opentmf.db.lock.metrics.MicrometerLockMetrics;
import org.opentmf.db.lock.service.api.DbLockService;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.context.annotation.Bean;

/**
 * Puts the locks on the application's meter registry, when Micrometer is on the class path and
 * there is one registry to use. Without either, the lock service works exactly as before. It is
 * a configuration of its own, so that {@link DbLockAutoConfiguration} neither links a Micrometer
 * class nor changes its place among the auto-configurations.
 *
 * @author Gokhan Demir
 * @since 3.2.0
 */
@AutoConfiguration(after = DbLockAutoConfiguration.class, afterName = {
    "org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration",
    "org.springframework.boot.micrometer.metrics.autoconfigure"
        + ".CompositeMeterRegistryAutoConfiguration"})
@ConditionalOnClass(MeterRegistry.class)
@ConditionalOnBean(DbLockService.class)
@ConditionalOnSingleCandidate(MeterRegistry.class)
public class DbLockMetricsAutoConfiguration {

  @Bean
  public MicrometerLockMetrics dbLockMetrics(MeterRegistry meterRegistry) {
    return new MicrometerLockMetrics(meterRegistry);
  }
}
