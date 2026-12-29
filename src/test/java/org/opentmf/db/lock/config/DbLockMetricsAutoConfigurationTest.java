package org.opentmf.db.lock.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.opentmf.db.lock.metrics.LockMetrics;
import org.opentmf.db.lock.metrics.MicrometerLockMetrics;
import org.opentmf.db.lock.model.LockType;
import org.opentmf.db.lock.service.api.DbLockService;
import org.opentmf.db.lock.service.impl.DbLockServiceImpl;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * When the lock meters are there, and that everything else starts and locks as before.
 *
 * @author Gokhan Demir
 */
class DbLockMetricsAutoConfigurationTest {

  private final ApplicationContextRunner runner = new ApplicationContextRunner()
      .withPropertyValues("spring.datasource.url=jdbc:h2:mem:lock-meters-config;DB_CLOSE_DELAY=-1")
      .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class,
          JdbcTemplateAutoConfiguration.class, DbLockAutoConfiguration.class,
          DbLockMetricsAutoConfiguration.class));

  private final ApplicationContextRunner withBootsMetrics = runner.withConfiguration(
      AutoConfigurations.of(MetricsAutoConfiguration.class,
          CompositeMeterRegistryAutoConfiguration.class,
          SimpleMetricsExportAutoConfiguration.class));

  @Test
  void theMetersAreOn_whereSpringBootProvidesTheRegistry() {
    withBootsMetrics.run(context -> {
      assertThat(lockMeters(context)).as("before the first lock").isEmpty();
      lockAndRelease(context);
      assertThat(lockMeters(context)).hasSize(9);
      assertThat(context.getBean(MeterRegistry.class).get("opentmf.db.lock.held")
          .tags("lock", "LOCK_X", "outcome", "released").timer().count()).isEqualTo(1);
    });
  }

  @Test
  void theMetersAreOff_withSpringBootsOwnSwitch() {
    withBootsMetrics.withPropertyValues("management.metrics.enable.opentmf.db.lock=false")
        .run(context -> {
          lockAndRelease(context);
          assertThat(lockMeters(context)).isEmpty();
        });
  }

  @Test
  void severalRegistries_areServedThroughSpringBootsComposite() {
    runner.withConfiguration(AutoConfigurations.of(MetricsAutoConfiguration.class,
            CompositeMeterRegistryAutoConfiguration.class))
        .withBean("first", SimpleMeterRegistry.class, SimpleMeterRegistry::new)
        .withBean("second", SimpleMeterRegistry.class, SimpleMeterRegistry::new)
        .run(context -> {
          lockAndRelease(context);
          for (String name : List.of("first", "second")) {
            assertThat(context.getBean(name, MeterRegistry.class).get("opentmf.db.lock.wait")
                .timer().count()).as(name).isEqualTo(1);
          }
        });
  }

  @Test
  void withoutMicrometer_theLocksWorkAsBefore() {
    runner.withClassLoader(new FilteredClassLoader("io.micrometer.core")).run(context -> {
      assertThat(context).hasNotFailed().doesNotHaveBean(LockMetrics.class);
      lockAndRelease(context);
    });
  }

  @Test
  void withoutARegistry_theLocksWorkAsBefore() {
    runner.run(context -> {
      assertThat(context).hasNotFailed().doesNotHaveBean(LockMetrics.class);
      lockAndRelease(context);
    });
  }

  @Test
  void withTwoRegistriesAndNoPrimaryOne_theApplicationStartsWithoutMeters() {
    runner.withBean("first", SimpleMeterRegistry.class, SimpleMeterRegistry::new)
        .withBean("second", SimpleMeterRegistry.class, SimpleMeterRegistry::new)
        .run(context -> {
          assertThat(context).hasNotFailed().doesNotHaveBean(LockMetrics.class);
          lockAndRelease(context);
        });
  }

  @Test
  void withoutTheLockService_thereAreNoMeters() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(DbLockMetricsAutoConfiguration.class))
        .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
        .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(LockMetrics.class));
  }

  /** Code that builds the configuration by hand and asks it for the service still compiles. */
  @Test
  void theServiceIsStillThereForACallerWithoutMeters() throws Exception {
    DbLockService locks = new DbLockAutoConfiguration(
        new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:by-hand;DB_CLOSE_DELAY=-1")),
        new DbLockProperties(), null).dbLockService();
    try {
      locks.releaseLock(locks.acquireLock(LockType.LOCK_X, "1"), false);
      assertThat(locks.hasLock(LockType.LOCK_X)).isFalse();
    } finally {
      ((DbLockServiceImpl) locks).destroy();
    }
  }

  /** What an application without Micrometer loads must not name one of its classes. */
  @Test
  void onlyTheMetersThemselvesLinkMicrometer() {
    JavaClasses library = new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .importPackages("org.opentmf.db.lock");
    ArchRuleDefinition.noClasses()
        .that().doNotHaveFullyQualifiedName(DbLockMetricsAutoConfiguration.class.getName())
        .and().haveNameNotMatching(MicrometerLockMetrics.class.getName() + ".*")
        .should().dependOnClassesThat().resideInAPackage("io.micrometer..")
        .orShould().dependOnClassesThat()
        .haveFullyQualifiedName(MicrometerLockMetrics.class.getName())
        .check(library);
  }

  private static void lockAndRelease(AssertableApplicationContext context) throws Exception {
    DbLockService locks = context.getBean(DbLockService.class);
    locks.releaseLock(locks.acquireLock(LockType.LOCK_X, "1"), false);
    assertThat(locks.hasLock(LockType.LOCK_X)).isFalse();
  }

  private static List<String> lockMeters(AssertableApplicationContext context) {
    return context.getBean(MeterRegistry.class).getMeters().stream()
        .map(meter -> meter.getId().getName())
        .filter(name -> name.startsWith("opentmf.db.lock")).toList();
  }
}
