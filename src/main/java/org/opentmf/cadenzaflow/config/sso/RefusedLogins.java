package org.opentmf.cadenzaflow.config.sso;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Nullable;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Counts the sign-ins this service refuses, by a closed set of reasons, on one counter:
 * {@value #METER}, tagged {@value #REASON_TAG}. A rising count is an attack or a
 * misconfigured client; without it, only the log shows one.
 *
 * <p>The tag holds only the reason's own name: never a token, a user name or an origin.
 * Every reason's series is registered at zero when the registry is given, so a rate over it
 * exists before the first refusal. Without a registry nothing is counted and nothing fails.
 *
 * @author Cezmi Aslan
 */
public final class RefusedLogins {

  /** The counter's name. */
  public static final String METER = "cadenzaflow.login.refused";

  /** The tag naming why the sign-in was refused. */
  public static final String REASON_TAG = "reason";

  /** Counts nothing: for a service without a meter registry, and for tests. */
  public static final RefusedLogins NONE = new RefusedLogins(null);

  /** Why a sign-in was refused; the tag value is the lower-case name. */
  public enum Reason {
    /** A token login from another origin, or a cross-site fetch. */
    CROSS_ORIGIN,
    /** A token login whose token lacks the configured login user claim. */
    NO_USER_CLAIM,
    /** A token login with a token the user-token policy refuses. */
    NOT_USER_TOKEN,
    /** A token login whose {@code X-ID-Token} does not decode. */
    INVALID_ID_TOKEN,
    /** A webapp session whose expired access token could not be re-authorized. */
    REAUTHORIZE_EXPIRED,
    /** A webapp session whose authorize call failed. */
    AUTHORIZE_FAILED,
    /** A signed-in user the engine's identity provider does not know. */
    UNKNOWN_USER;

    /** The tag value. */
    public String tag() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * The counter for code the webapp creates by class name, which cannot be given one: its
   * authentication provider. Set by the service's configuration; {@link #NONE} until then.
   */
  private static final AtomicReference<RefusedLogins> INSTALLED = new AtomicReference<>(NONE);

  private final Map<Reason, Counter> counters = new EnumMap<>(Reason.class);

  /**
   * @param registry the registry the counter goes to, or {@code null} to count nothing
   */
  public RefusedLogins(@Nullable MeterRegistry registry) {
    if (registry == null) {
      return;
    }
    for (Reason reason : Reason.values()) {
      counters.put(reason, Counter.builder(METER)
          .tag(REASON_TAG, reason.tag())
          .description("Sign-ins this service refused, by reason")
          .register(registry));
    }
  }

  /** Makes the given counter the one {@link #installed()} returns. */
  public static void install(RefusedLogins refusedLogins) {
    INSTALLED.set(refusedLogins);
  }

  /** The installed counter, or {@link #NONE} when none is installed. */
  public static RefusedLogins installed() {
    return INSTALLED.get();
  }

  /** Counts one refusal for the given reason. */
  public void count(Reason reason) {
    Counter counter = counters.get(reason);
    if (counter != null) {
      counter.increment();
    }
  }
}
