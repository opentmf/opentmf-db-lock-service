package org.opentmf.db.lock.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import org.opentmf.db.lock.model.LockType;

/**
 * The locks on the application's {@link MeterRegistry}. Every meter carries the tag {@code lock},
 * the name of the {@link LockType}; the second tag of a meter comes from a fixed list too, so the
 * number of series is bounded by the code. A lock type's meters are registered together when this
 * instance first deals with a lock of that type, all at zero: an instance that takes no lock adds
 * no series.
 *
 * @author Gokhan Demir
 * @since 3.2.0
 */
public class MicrometerLockMetrics implements LockMetrics {

  /** Timer, tag {@code outcome} = released | expired: how long this instance held the lock. */
  public static final String METER_HELD = "opentmf.db.lock.held";

  /** Gauge, seconds: how long this instance has held the lock it holds now; 0 without one. */
  public static final String METER_HELD_AGE = "opentmf.db.lock.held.age";

  /** Timer: how long the callers that got the lock waited; its count is how often it was got. */
  public static final String METER_WAIT = "opentmf.db.lock.wait";

  /** Counter, tag {@code reason} = timeout | interrupted | error: callers that gave up. */
  public static final String METER_REFUSED = "opentmf.db.lock.refused";

  /** Counter, tag {@code cleared_by} = holder | reclaim: locks that ran out unreleased. */
  public static final String METER_EXPIRED = "opentmf.db.lock.expired";

  private static final String LOCK = "lock";

  private final MeterRegistry registry;
  private final Map<LockType, Meters> meters = new ConcurrentHashMap<>();
  /** Set by the lock service, read by the registry's threads. */
  private final AtomicReference<ToDoubleFunction<LockType>> heldAge =
      new AtomicReference<>(lockType -> 0);

  public MicrometerLockMetrics(MeterRegistry registry) {
    this.registry = registry;
  }

  /** The meters of one lock type. */
  private record Meters(Map<HoldEnd, Timer> held, Timer waited, Map<Refusal, Counter> refused,
      Map<ClearedBy, Counter> expired) {
  }

  @Override
  public void heldAgeFrom(ToDoubleFunction<LockType> heldAgeSeconds) {
    heldAge.set(heldAgeSeconds);
  }

  @Override
  public void requested(LockType lockType) {
    metersOf(lockType);
  }

  @Override
  public void acquired(LockType lockType, Duration waited) {
    metersOf(lockType).waited().record(waited);
  }

  @Override
  public void refused(LockType lockType, Refusal reason) {
    metersOf(lockType).refused().get(reason).increment();
  }

  @Override
  public void held(LockType lockType, HoldEnd end, Duration held) {
    metersOf(lockType).held().get(end).record(held);
  }

  @Override
  public void expired(LockType lockType, ClearedBy clearedBy) {
    metersOf(lockType).expired().get(clearedBy).increment();
  }

  private Meters metersOf(LockType lockType) {
    return meters.computeIfAbsent(lockType, this::register);
  }

  private Meters register(LockType lockType) {
    String lock = lockType.name();
    Gauge.builder(METER_HELD_AGE, () -> heldAge.get().applyAsDouble(lockType))
        .tag(LOCK, lock)
        .baseUnit("seconds")
        .description("How long this instance has held the lock it holds now; 0 without one")
        .register(registry);
    return new Meters(
        perValue(HoldEnd.class, end -> Timer.builder(METER_HELD)
            .tag(LOCK, lock)
            .tag("outcome", tagValue(end))
            .description("How long this instance held the lock, renewals included")
            .register(registry)),
        Timer.builder(METER_WAIT)
            .tag(LOCK, lock)
            .description("How long the callers that got the lock waited for it")
            .register(registry),
        perValue(Refusal.class, reason -> Counter.builder(METER_REFUSED)
            .tag(LOCK, lock)
            .tag("reason", tagValue(reason))
            .description("Callers that gave up without the lock")
            .register(registry)),
        perValue(ClearedBy.class, clearedBy -> Counter.builder(METER_EXPIRED)
            .tag(LOCK, lock)
            .tag("cleared_by", tagValue(clearedBy))
            .description("Locks that ran out without their release, counted by who removed them")
            .register(registry)));
  }

  private static <E extends Enum<E>, M> Map<E, M> perValue(Class<E> type, Function<E, M> meter) {
    Map<E, M> byValue = new EnumMap<>(type);
    for (E value : type.getEnumConstants()) {
      byValue.put(value, meter.apply(value));
    }
    return byValue;
  }

  private static String tagValue(Enum<?> value) {
    return value.name().toLowerCase(Locale.ROOT);
  }
}
