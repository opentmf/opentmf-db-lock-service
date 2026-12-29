package org.opentmf.db.lock.metrics;

import java.time.Duration;
import java.util.function.ToDoubleFunction;
import org.opentmf.db.lock.model.LockType;

/**
 * What the lock service reports about its locks. The library's own seam between the lock protocol
 * and a metrics library that may not be there: every method does nothing by default, and
 * {@link #NONE} is what the service reports to when the application has no meter registry.
 *
 * @author Gokhan Demir
 * @since 3.2.0
 */
public interface LockMetrics {

  /** Reports nothing. */
  LockMetrics NONE = new LockMetrics() { };

  /** How this instance's hold of a lock ended. */
  enum HoldEnd {
    /** The holder released it. */
    RELEASED,
    /** Its hold-timeout ran out, or the holder found that it no longer had it. */
    EXPIRED
  }

  /** Why a caller went away without the lock. */
  enum Refusal {
    /** Another holder kept it for the whole of the caller's lock-acquire-timeout. */
    TIMEOUT,
    /** The waiting thread was interrupted. */
    INTERRUPTED,
    /** The database failed, or the service had been shut down. */
    ERROR
  }

  /** Who removed a lock that ran out without its release. */
  enum ClearedBy {
    /** The instance that held it: alive, but its work outlasted the lease. */
    HOLDER,
    /** A waiting or a starting instance: the holder had crashed or hung. */
    RECLAIM
  }

  /**
   * Hands over the source of the current ages, once, before anything is reported.
   *
   * @param heldAgeSeconds for a lock type, the seconds since this instance took the lock it holds
   *     now; 0 when it holds none.
   */
  default void heldAgeFrom(ToDoubleFunction<LockType> heldAgeSeconds) {
  }

  /** A caller asks for a lock of this type; its figures exist from here on, at zero. */
  default void requested(LockType lockType) {
  }

  /** A caller got the lock after waiting this long. */
  default void acquired(LockType lockType, Duration waited) {
  }

  /** A caller gave up without the lock. */
  default void refused(LockType lockType, Refusal reason) {
  }

  /** This instance's hold of a lock ended after this long, renewals included. */
  default void held(LockType lockType, HoldEnd end, Duration held) {
  }

  /** This instance removed a lock that had run out without its release. */
  default void expired(LockType lockType, ClearedBy clearedBy) {
  }
}
