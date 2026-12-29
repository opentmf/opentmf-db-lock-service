package org.opentmf.db.lock.metrics;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.opentmf.db.lock.config.DbLockProperties;
import org.opentmf.db.lock.dialect.Dialect;
import org.opentmf.db.lock.exception.DbLockException;
import org.opentmf.db.lock.exception.DbLockLostException;
import org.opentmf.db.lock.exception.DbLockTimeoutException;
import org.opentmf.db.lock.model.AcquiredLock;
import org.opentmf.db.lock.model.LockType;
import org.opentmf.db.lock.service.impl.DbLockServiceImpl;
import org.opentmf.db.lock.util.JdbcHelper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * The figures of the lock meters, against a real database: one test for each figure, and for each
 * way in which it must not count. A "pod" is a lock service with a meter registry of its own.
 *
 * @author Gokhan Demir
 */
class LockMetersIT {

  private static HikariDataSource dataSource;
  private static JdbcTemplate jdbcTemplate;

  private final List<Pod> pods = new ArrayList<>();
  private final ExecutorService executor = Executors.newCachedThreadPool();

  /** One application instance. */
  private record Pod(DbLockServiceImpl locks, MeterRegistry registry) {

    long held(LockType lockType, String outcome) {
      return heldTimer(lockType, outcome).count();
    }

    double heldMillis(LockType lockType, String outcome) {
      return heldTimer(lockType, outcome).totalTime(TimeUnit.MILLISECONDS);
    }

    private Timer heldTimer(LockType lockType, String outcome) {
      return registry.get("opentmf.db.lock.held")
          .tags("lock", lockType.name(), "outcome", outcome).timer();
    }

    Timer waited(LockType lockType) {
      return registry.get("opentmf.db.lock.wait").tag("lock", lockType.name()).timer();
    }

    double refused(LockType lockType, String reason) {
      return registry.get("opentmf.db.lock.refused")
          .tags("lock", lockType.name(), "reason", reason).counter().count();
    }

    double expired(LockType lockType, String clearedBy) {
      return registry.get("opentmf.db.lock.expired")
          .tags("lock", lockType.name(), "cleared_by", clearedBy).counter().count();
    }

    double heldAge(LockType lockType) {
      return registry.get("opentmf.db.lock.held.age").tag("lock", lockType.name()).gauge().value();
    }
  }

  @BeforeAll
  static void createDatabase() {
    dataSource = new HikariDataSource();
    dataSource.setJdbcUrl("jdbc:h2:mem:lock-meters-" + System.nanoTime()
        + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
    dataSource.setUsername("sa");
    dataSource.setPassword("");
    dataSource.setMaximumPoolSize(8);
    jdbcTemplate = new JdbcTemplate(dataSource);
    JdbcHelper.createTables(jdbcTemplate, Dialect.H2);
  }

  @AfterAll
  static void closeDatabase() {
    dataSource.close();
  }

  @AfterEach
  void stopThePods() {
    executor.shutdownNow();
    pods.forEach(pod -> pod.locks().destroy());
    jdbcTemplate.update("delete from DB_LOCK");
    jdbcTemplate.update("delete from DB_LOCK_LATEST");
    jdbcTemplate.update("delete from DB_LOCK_HISTORY");
  }

  @Test
  void aReleasedLock_recordsHowLongItWasHeld() throws Exception {
    Pod pod = pod(properties());

    AcquiredLock lock = pod.locks().acquireLock(LockType.LOCK_X, "1");
    pause(300);
    pod.locks().releaseLock(lock, true);

    assertEquals(1, pod.held(LockType.LOCK_X, "released"));
    assertBetween(300, 5000, pod.heldMillis(LockType.LOCK_X, "released"));
    assertEquals(0, pod.held(LockType.LOCK_X, "expired"));
    assertNothingExpired(pod, LockType.LOCK_X);
  }

  @Test
  void aCallerThatGotTheLock_recordsHowLongItWaited() throws Exception {
    Pod holder = pod(properties());
    DbLockProperties patient = properties();
    patient.setLockAcquireTimeout(10_000L);
    Pod waiter = pod(patient);
    AcquiredLock held = holder.locks().acquireLock(LockType.LOCK_X, "1");
    Future<AcquiredLock> waiting =
        executor.submit(() -> waiter.locks().acquireLock(LockType.LOCK_X, "1"));
    pause(500);
    holder.locks().releaseLock(held, false);
    waiter.locks().releaseLock(waiting.get(10, TimeUnit.SECONDS), false);

    assertEquals(1, holder.waited(LockType.LOCK_X).count());
    assertBetween(0, 400, holder.waited(LockType.LOCK_X).totalTime(TimeUnit.MILLISECONDS));
    assertEquals(1, waiter.waited(LockType.LOCK_X).count());
    assertBetween(400, 5000, waiter.waited(LockType.LOCK_X).totalTime(TimeUnit.MILLISECONDS));
    assertNothingRefused(waiter, LockType.LOCK_X);
  }

  /** One call is one refusal, not one for each of its ten polls. */
  @Test
  void aCallerThatTimesOut_isRefusedOnce() throws Exception {
    Pod holder = pod(properties());
    Pod waiter = pod(properties());
    holder.locks().acquireLock(LockType.LOCK_X, "1");

    assertThrows(DbLockTimeoutException.class,
        () -> waiter.locks().acquireLock(LockType.LOCK_X, "1"));

    assertEquals(1, waiter.refused(LockType.LOCK_X, "timeout"));
    assertEquals(0, waiter.refused(LockType.LOCK_X, "interrupted"));
    assertEquals(0, waiter.refused(LockType.LOCK_X, "error"));
    assertEquals(0, waiter.waited(LockType.LOCK_X).count(), "it never got the lock");
    assertNothingRefused(holder, LockType.LOCK_X);
  }

  @Test
  void anInterruptedCaller_isRefusedAsInterrupted() throws Exception {
    Pod holder = pod(properties());
    Pod waiter = pod(properties());
    holder.locks().acquireLock(LockType.LOCK_X, "1");

    Thread.currentThread().interrupt();
    try {
      assertThrows(DbLockException.class,
          () -> waiter.locks().acquireLock(LockType.LOCK_X, "1"));
    } finally {
      assertTrue(Thread.interrupted());
    }

    assertEquals(1, waiter.refused(LockType.LOCK_X, "interrupted"));
    assertEquals(0, waiter.refused(LockType.LOCK_X, "timeout"));
    assertEquals(0, waiter.refused(LockType.LOCK_X, "error"));
  }

  @Test
  void aCallerThatMeetsADatabaseFailure_isRefusedAsError() {
    Pod pod = pod(properties(), new JdbcTemplate(new DelegatingDataSource(dataSource) {
      @Override
      public Connection getConnection() throws SQLException {
        throw new SQLException("the database is down", "08001");
      }
    }));

    assertThrows(DbLockException.class, () -> pod.locks().acquireLock(LockType.LOCK_X, "1"));

    assertEquals(1, pod.refused(LockType.LOCK_X, "error"));
    assertEquals(0, pod.refused(LockType.LOCK_X, "timeout"));
  }

  @Test
  void aLockTakenAfterTheShutdown_isRefusedAsError() {
    Pod pod = pod(properties());
    pod.locks().destroy();

    assertThrows(DbLockException.class, () -> pod.locks().acquireLock(LockType.LOCK_X, "1"));

    assertEquals(1, pod.refused(LockType.LOCK_X, "error"));
    assertEquals(0, pod.waited(LockType.LOCK_X).count());
    assertEquals(0, pod.heldAge(LockType.LOCK_X));
  }

  /** The work outlasts the lease: one expiry, and the late release adds nothing to it. */
  @Test
  void aLockThatOutlastsItsHoldTimeout_expiresOnceByItsHolder() throws Exception {
    DbLockProperties shortHold = properties();
    shortHold.setLockHoldTimeout(500L);
    Pod pod = pod(shortHold);
    AcquiredLock lock = pod.locks().acquireLock(LockType.LOCK_Y, "1");

    await().atMost(Duration.ofSeconds(5)).untilAsserted(
        () -> assertEquals(1, pod.held(LockType.LOCK_Y, "expired")));
    pod.locks().releaseLock(lock, true);

    assertEquals(1, pod.expired(LockType.LOCK_Y, "holder"));
    assertEquals(0, pod.expired(LockType.LOCK_Y, "reclaim"));
    assertEquals(1, pod.held(LockType.LOCK_Y, "expired"));
    assertBetween(500, 5000, pod.heldMillis(LockType.LOCK_Y, "expired"));
    assertEquals(0, pod.held(LockType.LOCK_Y, "released"));
    assertEquals(0, pod.heldAge(LockType.LOCK_Y));
  }

  /**
   * A release the database refuses leaves the lock held; it then runs out, which is one expiry and
   * one hold, not two.
   */
  @Test
  void aReleaseThatFails_leavesTheHoldToItsExpiry() throws Exception {
    DbLockProperties shortHold = properties();
    shortHold.setLockHoldTimeout(1500L);
    CountDownLatch databaseIsBack = new CountDownLatch(1);
    Set<String> gone = Collections.synchronizedSet(new TreeSet<>());
    Pod pod = pod(shortHold, new JdbcTemplate(new DelegatingDataSource(dataSource) {
      @Override
      public Connection getConnection() throws SQLException {
        if (gone.contains("down") && databaseIsBack.getCount() > 0) {
          throw new SQLException("the database is down", "08001");
        }
        return super.getConnection();
      }
    }));
    AcquiredLock lock = pod.locks().acquireLock(LockType.LOCK_Y, "1");
    gone.add("down");
    assertThrows(DbLockException.class, () -> pod.locks().releaseLock(lock, false));
    databaseIsBack.countDown();
    assertTrue(pod.heldAge(LockType.LOCK_Y) > 0, "it is still held");

    await().atMost(Duration.ofSeconds(5)).untilAsserted(
        () -> assertEquals(1, pod.held(LockType.LOCK_Y, "expired")));

    assertEquals(1, pod.expired(LockType.LOCK_Y, "holder"));
    assertEquals(0, pod.held(LockType.LOCK_Y, "released"));
  }

  /** However many instances find the crashed holder's lock, its expiry is counted once. */
  @Test
  void aCrashedHoldersLock_isCountedOnceByTheWaitersTogether() throws Exception {
    for (int round = 1; round <= 5; round++) {
      Pod first = pod(patientProperties());
      Pod second = pod(patientProperties());
      aLockLeftBehind(LockType.CATALOG);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> callers = new ArrayList<>();
      for (Pod pod : List.of(first, second)) {
        callers.add(executor.submit(() -> {
          start.await();
          pod.locks().releaseLock(pod.locks().acquireLock(LockType.CATALOG, "1"), false);
          return null;
        }));
      }
      start.countDown();
      for (Future<?> caller : callers) {
        caller.get(20, TimeUnit.SECONDS);
      }

      assertEquals(1, first.expired(LockType.CATALOG, "reclaim")
          + second.expired(LockType.CATALOG, "reclaim"), "in round " + round);
      for (Pod pod : List.of(first, second)) {
        assertEquals(0, pod.expired(LockType.CATALOG, "holder"));
        assertEquals(0, pod.held(LockType.CATALOG, "expired"), "this instance never held it");
      }
    }
  }

  @Test
  void aLockTheStartupSweepRemoves_isCountedAsReclaimed() {
    Pod pod = pod(properties());
    aLockLeftBehind(LockType.BPMN);

    pod.locks().removeStaleLocks();

    assertEquals(1, pod.expired(LockType.BPMN, "reclaim"));
    assertEquals(0, pod.expired(LockType.BPMN, "holder"));
    assertEquals(0, pod.held(LockType.BPMN, "expired"));
  }

  @Test
  void aRenewedLock_isOneHoldFromItsAcquisitionToItsRelease() throws Exception {
    DbLockProperties shortHold = properties();
    shortHold.setLockHoldTimeout(1000L);
    Pod pod = pod(shortHold);
    AcquiredLock lock = pod.locks().acquireLock(LockType.CATALOG, "1");
    for (int beat = 0; beat < 4; beat++) {
      pause(400);
      pod.locks().renewLock(lock);
    }
    assertTrue(pod.heldAge(LockType.CATALOG) >= 1.6, "the age counts from the acquisition");
    pod.locks().releaseLock(lock, false);

    assertEquals(1, pod.held(LockType.CATALOG, "released"));
    assertBetween(1600, 8000, pod.heldMillis(LockType.CATALOG, "released"));
    assertNothingExpired(pod, LockType.CATALOG);
  }

  @Test
  void aRenewalAfterTheLeaseRanOut_isAnExpiryByTheHolder() throws Exception {
    Pod pod = pod(properties());
    AcquiredLock lock = pod.locks().acquireLock(LockType.CATALOG, "1");
    ageTheLock(lock.getLockId());

    assertThrows(DbLockLostException.class, () -> pod.locks().renewLock(lock));

    assertEquals(1, pod.expired(LockType.CATALOG, "holder"));
    assertEquals(1, pod.held(LockType.CATALOG, "expired"));
    assertEquals(0, pod.heldAge(LockType.CATALOG));
  }

  /** The instance that removed the lock counted the expiry; its old holder only ends its hold. */
  @Test
  void aRenewalThatFindsTheLockGone_endsTheHoldWithoutASecondExpiry() throws Exception {
    Pod holder = pod(properties());
    Pod waiter = pod(properties());
    AcquiredLock lock = holder.locks().acquireLock(LockType.CATALOG, "1");
    ageTheLock(lock.getLockId());
    waiter.locks().releaseLock(waiter.locks().acquireLock(LockType.CATALOG, "1"), false);

    assertThrows(DbLockLostException.class, () -> holder.locks().renewLock(lock));

    assertEquals(1, waiter.expired(LockType.CATALOG, "reclaim"));
    assertNothingExpired(holder, LockType.CATALOG);
    assertEquals(1, holder.held(LockType.CATALOG, "expired"));
    assertEquals(0, holder.heldAge(LockType.CATALOG));
  }

  /** As above, when the old holder comes with a release instead of a renewal. */
  @Test
  void aReleaseThatFindsTheLockGone_endsTheHoldAsExpired() throws Exception {
    Pod holder = pod(properties());
    Pod waiter = pod(properties());
    AcquiredLock lock = holder.locks().acquireLock(LockType.CATALOG, "1");
    ageTheLock(lock.getLockId());
    waiter.locks().releaseLock(waiter.locks().acquireLock(LockType.CATALOG, "1"), false);

    holder.locks().releaseLock(lock, false);

    assertEquals(1, holder.held(LockType.CATALOG, "expired"));
    assertEquals(0, holder.held(LockType.CATALOG, "released"));
    assertNothingExpired(holder, LockType.CATALOG);
  }

  /** And when it is the old holder's hold-timeout that comes too late. */
  @Test
  void aHoldTimeoutThatFindsTheLockGone_countsNoSecondExpiry() throws Exception {
    DbLockProperties longerHold = properties();
    longerHold.setLockHoldTimeout(2000L);
    DbLockProperties shorterHold = patientProperties();
    shorterHold.setLockHoldTimeout(500L);
    Pod holder = pod(longerHold);
    Pod waiter = pod(shorterHold);
    holder.locks().acquireLock(LockType.CATALOG, "1");
    waiter.locks().releaseLock(waiter.locks().acquireLock(LockType.CATALOG, "1"), false);
    assertEquals(1, waiter.expired(LockType.CATALOG, "reclaim"));
    assertEquals(0, holder.held(LockType.CATALOG, "expired"), "its hold-timeout is still to come");

    await().atMost(Duration.ofSeconds(5)).untilAsserted(
        () -> assertEquals(1, holder.held(LockType.CATALOG, "expired")));

    assertNothingExpired(holder, LockType.CATALOG);
  }

  /**
   * An application may release a row it knows to be left behind, through a handle it built itself.
   * This instance never held that lock, so there is no hold time to record.
   */
  @Test
  void aReleaseOfALockThisInstanceNeverTook_recordsNothing() throws Exception {
    Pod pod = pod(properties());
    pod.locks().releaseLock(pod.locks().acquireLock(LockType.CATALOG, "1"), false);
    int lockId = aLockLeftBehind(LockType.CATALOG);

    pod.locks().releaseLock(AcquiredLock.of(lockId, LockType.CATALOG, "1", null), false);

    assertFalse(pod.locks().hasLock(LockType.CATALOG));
    assertEquals(1, pod.held(LockType.CATALOG, "released"), "only the one it took itself");
    assertEquals(0, pod.held(LockType.CATALOG, "expired"));
    assertNothingExpired(pod, LockType.CATALOG);
  }

  @Test
  void theAge_growsWhileTheLockIsHeldHereAndIsZeroOtherwise() throws Exception {
    Pod holder = pod(properties());
    Pod other = pod(properties());
    AcquiredLock lock = holder.locks().acquireLock(LockType.LOCK_Z, "1");
    assertThrows(DbLockTimeoutException.class,
        () -> other.locks().acquireLock(LockType.LOCK_Z, "1"));

    double age = holder.heldAge(LockType.LOCK_Z);
    assertBetween(1, 10, age);
    pause(100);
    assertTrue(holder.heldAge(LockType.LOCK_Z) > age, "it grows");
    assertEquals(0, other.heldAge(LockType.LOCK_Z), "another instance holds it");

    holder.locks().releaseLock(lock, false);
    assertEquals(0, holder.heldAge(LockType.LOCK_Z));
  }

  /** A renewal that waits for the database must not make its lock look free meanwhile. */
  @Test
  void theAge_goesOnWhileARenewalIsBlocked() throws Exception {
    Pod pod = pod(properties());
    AcquiredLock lock = pod.locks().acquireLock(LockType.LOCK_Z, "1");
    try (Connection blocker = dataSource.getConnection()) {
      blocker.setAutoCommit(false);
      try (PreparedStatement ps = blocker.prepareStatement(
          "update DB_LOCK set lock_version = lock_version where id = ?")) {
        ps.setInt(1, lock.getLockId());
        assertEquals(1, ps.executeUpdate());
      }
      Future<?> renewal = executor.submit(() -> {
        pod.locks().renewLock(lock);
        return null;
      });
      pause(400);
      assertFalse(renewal.isDone(), "the renewal must be waiting for the row");
      assertTrue(pod.heldAge(LockType.LOCK_Z) >= 0.4);
      blocker.commit();
      renewal.get(10, TimeUnit.SECONDS);
    }
    pod.locks().releaseLock(lock, false);
  }

  /** The statements of release 3.1.0, one by one: the meters add none and change none. */
  @Test
  void theStatements_areThoseOfTheReleaseWithoutMeters() throws Exception {
    List<String> withMeters = Collections.synchronizedList(new ArrayList<>());
    List<String> withoutMeters = Collections.synchronizedList(new ArrayList<>());
    DbLockProperties props = properties();
    // The second try comes after the acquire-timeout, so a refused caller tries exactly twice.
    props.setLockAcquirePollInterval(1200L);

    everyPathOnce(pod(props, new JdbcTemplate(recording(withMeters))).locks());
    everyPathOnce(new DbLockServiceImpl(new JdbcTemplate(recording(withoutMeters)), props));

    List<String> released = List.of(
        // acquire
        "insert into DB_LOCK(", "select lock_version",
        // refused: two tries with a look for a stale lock in between
        "insert into DB_LOCK(", "select id, lock_version", "insert into DB_LOCK(",
        // renew
        "update DB_LOCK set lock_version", "select id, lock_type", "update DB_LOCK set created_on",
        // release, recorded
        "select count(*)", "insert into DB_LOCK_LATEST", "insert into DB_LOCK_HISTORY",
        "delete from DB_LOCK",
        // acquire over a stale lock
        "insert into DB_LOCK(", "select id, lock_version", "update DB_LOCK set lock_version",
        "select id, lock_type", "insert into DB_LOCK_HISTORY", "delete from DB_LOCK",
        "insert into DB_LOCK(", "select lock_version",
        // release, not recorded
        "insert into DB_LOCK_HISTORY", "delete from DB_LOCK",
        // the start-up sweep
        "select id, lock_type", "update DB_LOCK set lock_version", "select id, lock_type",
        "insert into DB_LOCK_HISTORY", "delete from DB_LOCK");
    assertStatements(released, withoutMeters);
    assertStatements(released, withMeters);
  }

  /** An instance that takes no lock adds no series, and one that takes them all adds no more. */
  @Test
  void theSeries_areBoundedByTheLockTypesAndTheFixedLists() throws Exception {
    Pod pod = pod(properties());
    assertEquals(List.of(), pod.registry().getMeters());

    pod.locks().releaseLock(pod.locks().acquireLock(LockType.LOCK_X, "a-version"), true);
    assertEquals(9, pod.registry().getMeters().size());
    assertEquals(15, series(pod.registry()));

    for (LockType lockType : LockType.values()) {
      pod.locks().releaseLock(pod.locks().acquireLock(lockType, "another-version"), true);
    }
    assertEquals(75, series(pod.registry()));
    assertEquals(Set.of("lock", "outcome", "reason", "cleared_by"),
        tags(pod.registry()).stream().map(Tag::getKey).collect(Collectors.toSet()));
    assertEquals(Set.of("BPMN", "CATALOG", "LOCK_X", "LOCK_Y", "LOCK_Z", "released", "expired",
            "timeout", "interrupted", "error", "holder", "reclaim"),
        tags(pod.registry()).stream().map(Tag::getValue).collect(Collectors.toSet()));
  }

  /** The lock is the service, the meters are not: a registry that fails costs figures only. */
  @Test
  void aFailingRegistry_leavesTheLockWorking() throws Exception {
    LockMetrics failing = (LockMetrics) Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[] {LockMetrics.class}, (proxy, method, args) -> {
          throw new IllegalArgumentException("a meter of that name with other tags");
        });
    DbLockProperties shortHold = properties();
    shortHold.setLockHoldTimeout(1500L);
    DbLockServiceImpl locks = new DbLockServiceImpl(jdbcTemplate, shortHold, failing);
    try {
      AcquiredLock lock = locks.acquireLock(LockType.LOCK_X, "1");
      assertThrows(DbLockTimeoutException.class, () -> locks.acquireLock(LockType.LOCK_X, "1"));
      locks.renewLock(lock);
      locks.releaseLock(lock, false);
      assertFalse(locks.hasLock(LockType.LOCK_X), "released");

      aLockLeftBehind(LockType.LOCK_X);
      locks.acquireLock(LockType.LOCK_X, "1");
      await().atMost(Duration.ofSeconds(5)).until(() -> !locks.hasLock(LockType.LOCK_X));

      aLockLeftBehind(LockType.LOCK_X);
      locks.removeStaleLocks();
      assertFalse(locks.hasLock(LockType.LOCK_X), "swept");
    } finally {
      locks.destroy();
    }
  }

  // ---- the paths of the statement test

  private void everyPathOnce(DbLockServiceImpl locks) throws Exception {
    AcquiredLock lock = locks.acquireLock(LockType.LOCK_X, "1");
    assertThrows(DbLockTimeoutException.class, () -> locks.acquireLock(LockType.LOCK_X, "1"));
    locks.renewLock(lock);
    locks.releaseLock(lock, true);
    aLockLeftBehind(LockType.LOCK_X);
    locks.releaseLock(locks.acquireLock(LockType.LOCK_X, "1"), false);
    aLockLeftBehind(LockType.LOCK_X);
    locks.removeStaleLocks();
    locks.destroy();
    jdbcTemplate.update("delete from DB_LOCK_LATEST");
  }

  private static void assertStatements(List<String> expected, List<String> actual) {
    assertEquals(expected.size(), actual.size(), () -> String.join("\n", actual));
    for (int i = 0; i < expected.size(); i++) {
      String statement = actual.get(i);
      assertTrue(statement.startsWith(expected.get(i)),
          "statement " + i + " should start with '" + expected.get(i) + "': " + statement);
    }
  }

  /** The shared database, noting every statement prepared on it. */
  private static DelegatingDataSource recording(List<String> statements) {
    return new DelegatingDataSource(dataSource) {
      @Override
      public Connection getConnection() throws SQLException {
        Connection connection = super.getConnection();
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] {Connection.class}, (proxy, method, args) -> {
              if (args != null && args.length > 0 && args[0] instanceof String sql) {
                statements.add(sql);
              }
              try {
                return method.invoke(connection, args);
              } catch (InvocationTargetException e) {
                throw e.getCause();
              }
            });
      }
    };
  }

  // ---- fixtures

  private Pod pod(DbLockProperties properties) {
    return pod(properties, jdbcTemplate);
  }

  private Pod pod(DbLockProperties properties, JdbcTemplate database) {
    MeterRegistry registry = new SimpleMeterRegistry();
    Pod pod = new Pod(
        new DbLockServiceImpl(database, properties, new MicrometerLockMetrics(registry)), registry);
    pods.add(pod);
    return pod;
  }

  /** The row of a holder that is gone, a day past its lease. */
  private static int aLockLeftBehind(LockType lockType) {
    jdbcTemplate.update("insert into DB_LOCK(lock_type, lock_version, hostname) values (?, ?, ?)",
        lockType.getDbValue(), "1", "a-crashed-host");
    Integer lockId = jdbcTemplate.queryForObject("select id from DB_LOCK where lock_type = ?",
        Integer.class, lockType.getDbValue());
    ageTheLock(lockId);
    return lockId;
  }

  private static void ageTheLock(int lockId) {
    assertEquals(1, jdbcTemplate.update("update DB_LOCK set created_on = ? where id = ?",
        Timestamp.from(Instant.now().minus(Duration.ofDays(1))), lockId));
  }

  private static DbLockProperties properties() {
    DbLockProperties props = new DbLockProperties();
    props.setLockAcquirePollInterval(100L);
    props.setLockAcquireTimeout(1000L);
    props.setLockHoldTimeout(60_000L);
    return props;
  }

  private static DbLockProperties patientProperties() {
    DbLockProperties props = properties();
    props.setLockAcquireTimeout(10_000L);
    return props;
  }

  private static void pause(long millis) {
    await().pollDelay(Duration.ofMillis(millis)).until(() -> true);
  }

  private static void assertBetween(double least, double most, double actual) {
    assertTrue(actual >= least && actual <= most,
        () -> actual + " should be between " + least + " and " + most);
  }

  private static void assertNothingExpired(Pod pod, LockType lockType) {
    assertEquals(0, pod.expired(lockType, "holder"));
    assertEquals(0, pod.expired(lockType, "reclaim"));
  }

  private static void assertNothingRefused(Pod pod, LockType lockType) {
    assertEquals(0, pod.refused(lockType, "timeout"));
    assertEquals(0, pod.refused(lockType, "interrupted"));
    assertEquals(0, pod.refused(lockType, "error"));
  }

  /** As a scrape sees them: a timer is three series (count, sum and max), the others are one. */
  private static int series(MeterRegistry registry) {
    return registry.getMeters().stream()
        .mapToInt(meter -> meter.getId().getType() == Meter.Type.TIMER ? 3 : 1).sum();
  }

  private static Set<Tag> tags(MeterRegistry registry) {
    return registry.getMeters().stream()
        .flatMap(meter -> meter.getId().getTags().stream()).collect(Collectors.toSet());
  }
}
