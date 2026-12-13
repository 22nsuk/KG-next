package featurecat.lizzie.analysis;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Puts back the search limits and clock that games wrote to one KataGo process.
 *
 * <p>KataGo keeps {@code maxVisits}, {@code maxPlayouts}, {@code maxTime} and its time controls for
 * the life of the process. A game that sets them leaves them to the next game, to the "AI one move"
 * between games and to ReadBoard GMA, so a later move runs under an earlier game's limits or, with
 * no limit left, never ends. Three rules restore the state the process had before:
 *
 * <ul>
 *   <li>A previously absent limit is deleted with a value-less {@code kata-set-param} where
 *       supported. An explicit value is written back even when equal to the built-in default.
 *       Numeric-only engines cannot distinguish the two; retain the legacy default-value
 *       heuristic for the usual unconfigured fallback.
 *   <li>Any time command, {@code kata-time_settings none} included, ends KataGo's fallback clock
 *       for the rest of the process. Restore the fresh-process clock: the fallback when no limit
 *       key was configured, otherwise no clock. A separately set clock is not recoverable here.
 * </ul>
 */
public final class KataGoSearchLimitRestore {
  /** The search limits a game writes, in the order they are read and restored. */
  public static final List<String> LIMIT_KEYS = List.of("maxVisits", "maxPlayouts", "maxTime");

  /**
   * The limits the KataGo WebSocket adapter can read back. It rejects {@code maxPlayouts}, so that
   * key is neither read nor restored there.
   */
  static final List<String> WEB_SOCKET_LIMIT_KEYS = List.of("maxVisits", "maxTime");

  /**
   * KataGo's fallback clock, 1 s main time and five 5 s byo-yomi periods. A GTP process starts with
   * it when its config names no limit: {@code cpp/command/gtp.cpp}, upstream 47aadc08 lines
   * 2238-2246 ({@code mainTime = 1.0}, {@code byoYomiTime = 5.0}, {@code byoYomiPeriods = 5}), fork
   * ec1deee6 lines 2609-2638. Follow upstream if it changes these.
   */
  public static final String FALLBACK_CLOCK_COMMAND = "kata-time_settings byoyomi 1 5 5";

  /** The clock of a process whose config names a limit: {@code TimeControls()}, no clock. */
  public static final String NO_CLOCK_COMMAND = "kata-time_settings none";

  /** KataGo's built-in maxVisits and maxPlayouts ({@code cpp/search/searchparams.cpp}). */
  private static final BigDecimal BUILT_IN_COUNT = BigDecimal.valueOf(1L << 50);

  /** KataGo's built-in maxTime ({@code cpp/search/searchparams.cpp}). */
  private static final BigDecimal BUILT_IN_MAX_TIME = new BigDecimal("1e20");

  private KataGoSearchLimitRestore() {}

  /** Whether {@code value} read for {@code key} is KataGo's built-in default or beyond. */
  static boolean isBuiltInDefault(String key, String value) {
    BigDecimal number = parseNumber(value);
    if (number == null) return false;
    return switch (key) {
      case "maxVisits", "maxPlayouts" -> number.compareTo(BUILT_IN_COUNT) >= 0;
      case "maxTime" -> number.compareTo(BUILT_IN_MAX_TIME) >= 0;
      default -> false;
    };
  }

  /**
   * The command that puts {@code key} back to {@code value} read before a change. With {@code
   * deleteBuiltInDefault} a search limit at its built-in default is deleted instead.
   */
  public static String restoreCommand(String key, String value, boolean deleteBuiltInDefault) {
    if (deleteBuiltInDefault && LIMIT_KEYS.contains(key) && isBuiltInDefault(key, value)) {
      return "kata-set-param " + key;
    }
    return "kata-set-param " + key + " " + value;
  }

  /** The search limit {@code command} writes, or null. */
  static String writtenLimitKey(String command) {
    String[] words = GtpCommandText.parse(command).payload().trim().split("\\s+");
    if (words.length >= 2 && words[0].equals("kata-set-param") && LIMIT_KEYS.contains(words[1])) {
      return words[1];
    }
    return null;
  }

  /** Whether {@code command} sets the clock, which ends KataGo's fallback clock. */
  static boolean setsClock(String command) {
    return switch (GtpCommandText.parse(command).verb()) {
      case "time_settings", "kata-time_settings", "kgs-time_settings" -> true;
      default -> false;
    };
  }

  static BigDecimal parseNumber(String value) {
    if (value == null || value.isBlank()) return null;
    try {
      return new BigDecimal(value.trim());
    } catch (NumberFormatException notANumber) {
      return null;
    }
  }

  /** A null configured flag denotes an engine that only reports the effective value. */
  record LimitValue(String value, Boolean configured) {
    boolean hasLimit(String key) {
      return configured != null ? configured : !isBuiltInDefault(key, value);
    }

    String restore(String key, boolean canDelete) {
      if (canDelete && Boolean.FALSE.equals(configured)) return "kata-set-param " + key;
      if (configured != null) return "kata-set-param " + key + " " + value;
      return restoreCommand(key, value, canDelete);
    }
  }

  /**
   * One engine process's record: the values read before the first change since the last restore,
   * the limits changed, and whether a time command was sent. Every method locks it.
   */
  static final class State {
    private final Map<String, LimitValue> before = new HashMap<>();
    private final Set<String> changed = new LinkedHashSet<>();
    private boolean clockChanged;
    private boolean readRequested;
    private long round;
    private boolean restoreRequested;
    private boolean restoreFailed;
    private boolean writeInProgress;
    private boolean readAheadInProgress;
    private final Map<String, Restore> inFlight = new HashMap<>();
    private final Set<String> heldAtRead = new HashSet<>();
    private final Map<String, Reread> rereading = new HashMap<>();

    /** An exact dispatch claim, settled only by its own response or failure callback. */
    record Restore(String key, String command) {}

    /** A read of {@code key} for {@code round}, sent again after another owner released it. */
    record Reread(long round, String key) {}

    synchronized boolean beginWrite() {
      if (restoreRequested || writeInProgress || readAheadInProgress) return false;
      writeInProgress = true;
      return true;
    }

    synchronized boolean finishWrite() {
      writeInProgress = false;
      finishIfRestored();
      return restoreRequested;
    }

    synchronized void requestRestore() {
      restoreRequested = true;
      restoreFailed = false;
      finishIfRestored();
    }

    synchronized boolean isRestorePending() {
      return restoreRequested;
    }

    synchronized boolean awaitRestored(long timeoutMillis) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
      while (restoreRequested && !restoreFailed) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) return false;
        TimeUnit.NANOSECONDS.timedWait(this, remaining);
      }
      return !restoreRequested;
    }

    /**
     * Records an admitted (or possibly written) command's changes. The caller requests and
     * admits the baseline reads before the write, and holds the write admission until this
     * record is published. Returns the new read round, or -1 for an existing round.
     */
    synchronized long recordChange(String key, boolean clock) {
      if (key == null && !clock) return -1L;
      if (key != null) changed.add(key);
      clockChanged |= clock;
      return beginRead();
    }

    /** A human game can read ahead, before its first write, so even an immediate stop can restore. */
    synchronized long beginRead() {
      if (readRequested) return -1L;
      readRequested = true;
      return round;
    }

    /** A confirmed read-ahead must settle before another caller can write its limits. */
    synchronized long beginReadAhead() {
      if (restoreRequested || writeInProgress) return -1L;
      long readRound = beginRead();
      if (readRound >= 0) readAheadInProgress = true;
      return readRound;
    }

    synchronized void finishReadAhead(long readRound, Collection<String> keys) {
      if (readRound != round) return;
      readAheadInProgress = false;
      abandonIncompleteRead(readRound, keys);
    }

    /**
     * Gives up a read-ahead that left any of {@code keys} unknown, if nothing has changed since.
     * The next change then reads again, queued ahead of it, so one slow or refused read cannot stop
     * every later restore of this process. Late answers belong to the abandoned round.
     */
    synchronized void abandonIncompleteRead(long readRound, Collection<String> keys) {
      if (readRound != round || !readRequested || !changed.isEmpty() || clockChanged) return;
      if (before.keySet().containsAll(keys)) return;
      clearRound();
    }

    /**
     * Records the value read for {@code key} in {@code readRound}. An empty value stays unknown, so
     * that key and the clock are not restored.
     */
    synchronized boolean recordBefore(long readRound, String key, String value) {
      return recordBefore(readRound, key, new LimitValue(value, null));
    }

    synchronized boolean recordBefore(long readRound, String key, LimitValue value) {
      if (readRound != round || !readRequested || value == null
          || parseNumber(value.value()) == null) return false;
      return before.putIfAbsent(key, value) == null && restoreRequested;
    }

    /**
     * Records that {@code key} was read in {@code readRound} while another owner (ReadBoard GMA)
     * held a temporary value for it. That owner puts back its own earlier value when it releases
     * the limit, so the value is read again then instead of staying unknown for the process.
     */
    synchronized void recordHeldAtRead(long readRound, String key) {
      if (readRound != round || !readRequested || before.containsKey(key)) return;
      heldAtRead.add(key);
    }

    /**
     * Claims the reads to send again: limits read while held, now released and still unknown, that
     * the pending restore needs, either to put back or to decide the clock.
     */
    synchronized List<Reread> claimRereads(
        Collection<String> keys, boolean restoreClock, Collection<String> held) {
      if (!restoreRequested || writeInProgress || restoreFailed) return List.of();
      boolean clockNeedsValues = clockChanged && restoreClock;
      List<Reread> rereads = new ArrayList<>();
      for (String key : LIMIT_KEYS) {
        if (!heldAtRead.contains(key) || before.containsKey(key) || held.contains(key)
            || rereading.containsKey(key) || !keys.contains(key)) continue;
        if (!changed.contains(key) && !clockNeedsValues) continue;
        Reread reread = new Reread(round, key);
        rereading.put(key, reread);
        rereads.add(reread);
      }
      return rereads;
    }

    /** Settle only this attempt. A retired reply cannot remove the next attempt's claim. */
    synchronized boolean settleReread(Reread reread, LimitValue value) {
      if (rereading.get(reread.key()) != reread) return false;
      rereading.remove(reread.key());
      return recordBefore(reread.round(), reread.key(), value);
    }

    synchronized void cancelReread(Reread reread) {
      if (rereading.get(reread.key()) == reread) {
        rereading.remove(reread.key());
      }
    }

    /**
     * Claims known, unheld restores without forgetting them. Do not issue another claim until
     * the exact response settles the first. A read or GMA release can make further keys ready.
     * Never send a restore before the write which caused it has finished admission.
     */
    synchronized List<Restore> claimRestoreCommands(
        Collection<String> keys,
        boolean deleteBuiltInDefault,
        boolean restoreClock,
        Collection<String> held) {
      if (!restoreRequested || writeInProgress || restoreFailed) return List.of();
      List<Restore> commands = new ArrayList<>();
      for (String key : LIMIT_KEYS) {
        if (!changed.contains(key) || held.contains(key) || inFlight.containsKey(key)) continue;
        if (!keys.contains(key)) {
          changed.remove(key);
          continue;
        }
        LimitValue value = before.get(key);
        if (value == null) continue;
        claim(commands, key, value.restore(key, deleteBuiltInDefault));
      }
      if (clockChanged && !restoreClock) {
        clockChanged = false;
      } else if (clockChanged && !inFlight.containsKey("")) {
        Boolean unlimited = noLimitConfiguredBefore();
        if (unlimited != null) {
          claim(commands, "", unlimited ? FALLBACK_CLOCK_COMMAND : NO_CLOCK_COMMAND);
        }
      }
      finishIfRestored();
      return commands;
    }

    private void claim(List<Restore> commands, String key, String command) {
      Restore restore = new Restore(key, command);
      inFlight.put(key, restore);
      commands.add(restore);
    }

    synchronized void settleRestore(Restore restore, boolean success) {
      if (inFlight.get(restore.key()) != restore) return;
      inFlight.remove(restore.key());
      if (success) {
        if (restore.key().isEmpty()) clockChanged = false;
        else changed.remove(restore.key());
      } else {
        restoreFailed = true;
      }
      finishIfRestored();
      notifyAll();
    }

    private void finishIfRestored() {
      if (restoreRequested && !writeInProgress && changed.isEmpty()
          && !clockChanged && inFlight.isEmpty()) {
        clearRound();
        readAheadInProgress = false;
        restoreRequested = false;
        restoreFailed = false;
        notifyAll();
      }
    }

    private void clearRound() {
      before.clear();
      heldAtRead.clear();
      rereading.clear();
      readRequested = false;
      round++;
    }

    /**
     * Whether no limit was configured before the round. Numeric-only engines use the
     * legacy default-value heuristic; missing replies remain unknown.
     */
    private Boolean noLimitConfiguredBefore() {
      boolean allKnown = true;
      for (String key : LIMIT_KEYS) {
        LimitValue value = before.get(key);
        if (value == null) {
          allKnown = false;
        } else if (value.hasLimit(key)) {
          return false;
        }
      }
      return allKnown ? Boolean.TRUE : null;
    }
  }
}
