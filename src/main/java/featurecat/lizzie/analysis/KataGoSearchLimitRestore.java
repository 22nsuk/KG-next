package featurecat.lizzie.analysis;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Puts back the search limits and clock that games wrote to one KataGo process.
 *
 * <p>KataGo keeps {@code maxVisits}, {@code maxPlayouts}, {@code maxTime} and its time controls for
 * the life of the process. A game that sets them leaves them to the next game, to the "AI one move"
 * between games and to ReadBoard GMA, so a later move runs under an earlier game's limits or, with
 * no limit left, never ends. Three rules restore the state the process had before:
 *
 * <ul>
 *   <li>A limit whose earlier value was KataGo's built-in default is deleted with a value-less
 *       {@code kata-set-param}, not written back. Writing 2^50 or 1e20 back makes the key present,
 *       and the KG fork since U7 keeps KataGo's fallback clock only while no limit key is present,
 *       so its moves would stop ending. KataGo before 1.15.0 rejects the value-less form; those
 *       engines get the value written back, and their fallback clock never depended on the keys.
 *   <li>Any time command, {@code kata-time_settings none} included, ends KataGo's fallback clock
 *       for the rest of the process. After one, the clock goes back to what a fresh process has:
 *       the fallback clock when no limit was finite, otherwise no clock.
 *   <li>Other values are written back as read.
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

  private static BigDecimal parseNumber(String value) {
    if (value == null || value.isBlank()) return null;
    try {
      return new BigDecimal(value.trim());
    } catch (NumberFormatException notANumber) {
      return null;
    }
  }

  /**
   * One engine process's record: the values read before the first change since the last restore,
   * the limits changed, and whether a time command was sent. Every method locks it.
   */
  static final class State {
    private final Map<String, String> before = new HashMap<>();
    private final Set<String> changed = new LinkedHashSet<>();
    private boolean clockChanged;
    private boolean readRequested;
    private long round;

    /**
     * Records that a command changes {@code key} (null for none) and, with {@code clock}, the
     * clock. Returns the round the caller must read the earlier values for, before it sends the
     * command, or -1 when they are already read or being read.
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

    /**
     * Gives up a read-ahead that left any of {@code keys} unknown, if nothing has changed since.
     * The next change then reads again, queued ahead of it, so one slow or refused read cannot stop
     * every later restore of this process. Late answers belong to the abandoned round.
     */
    synchronized void abandonIncompleteRead(long readRound, Collection<String> keys) {
      if (readRound != round || !readRequested || !changed.isEmpty() || clockChanged) return;
      if (before.keySet().containsAll(keys)) return;
      before.clear();
      readRequested = false;
      round++;
    }

    /**
     * Records the value read for {@code key} in {@code readRound}. An empty value stays unknown, so
     * that key and the clock are not restored.
     */
    synchronized void recordBefore(long readRound, String key, String value) {
      if (readRound != round || !readRequested || value == null || value.isEmpty()) return;
      before.putIfAbsent(key, value);
    }

    /**
     * Takes the commands that put back what changed, and forgets what they cover. A limit whose
     * earlier value is not known yet, or that {@code held} names, stays recorded for the next
     * restore. So does the clock until the earlier values show whether any limit was finite. Once
     * nothing is left the next change starts a new round with fresh reads.
     *
     * @param keys the limits this process can read back
     * @param deleteBuiltInDefault whether this process takes the value-less {@code kata-set-param}
     * @param restoreClock whether this process gets its clock back; when false a recorded time
     *     command is forgotten
     * @param held limits another owner holds a temporary value for
     */
    synchronized List<String> takeRestoreCommands(
        Collection<String> keys,
        boolean deleteBuiltInDefault,
        boolean restoreClock,
        Collection<String> held) {
      List<String> commands = new ArrayList<>();
      for (String key : LIMIT_KEYS) {
        if (!changed.contains(key) || held.contains(key)) continue;
        if (!keys.contains(key)) {
          changed.remove(key);
          continue;
        }
        String value = before.get(key);
        if (value == null) continue;
        commands.add(restoreCommand(key, value, deleteBuiltInDefault));
        changed.remove(key);
      }
      if (clockChanged && !restoreClock) {
        clockChanged = false;
      } else if (clockChanged) {
        Boolean unlimited = noFiniteLimitBefore();
        if (unlimited != null) {
          commands.add(unlimited ? FALLBACK_CLOCK_COMMAND : NO_CLOCK_COMMAND);
          clockChanged = false;
        }
      }
      if (changed.isEmpty() && !clockChanged) {
        before.clear();
        readRequested = false;
        round++;
      }
      return commands;
    }

    /**
     * Whether no limit was finite before the round: false once any value read is finite, null while
     * a value still unknown could be.
     */
    private Boolean noFiniteLimitBefore() {
      boolean allKnown = true;
      for (String key : LIMIT_KEYS) {
        String value = before.get(key);
        if (value == null) {
          allKnown = false;
        } else if (!isBuiltInDefault(key, value)) {
          return false;
        }
      }
      return allKnown ? Boolean.TRUE : null;
    }
  }
}
