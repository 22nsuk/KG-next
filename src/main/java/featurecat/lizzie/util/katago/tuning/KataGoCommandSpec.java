package featurecat.lizzie.util.katago.tuning;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * An immutable, token-based KataGo command with normalized access to {@code override-config}
 * entries.
 *
 * <p>Parsing keeps every non-override argument in its original order. KataGo applies the {@code
 * -override-config} groups one after another, and before each group drops the other side of its
 * mutually exclusive keys ({@code rules} against {@code koRule} and the like). Two groups that each
 * set one side therefore start, while one group that sets both sides stops the engine. Commands
 * produced by this class keep every group in its place and never move a key into another group,
 * except that a forced key is kept only in the group KataGo applies last. Within a group, keys
 * keep their first-seen order, a later duplicate supplies the value, and empty entries are dropped;
 * the option is always written as {@code -override-config}. A command with one group or none is
 * rendered as it was when all groups were folded into one.
 *
 * <p>Each group is read as KataGo reads it (ConfigParser::parseCommaSeparated, KataGo 1.19.0 and
 * the bundled engines): {@code key=value} entries separated by commas, where a value that starts
 * with a double quote runs to the closing quote and may contain commas, with {@code \"} and {@code
 * \\} as escapes. A value KG-next read is written back as the command had it; a value KG-next
 * supplies is quoted when KataGo would otherwise read it differently. KataGo 1.18 and older split
 * every comma, so a quoted value with a comma means something else to them. KataGo stops on an
 * entry without {@code =} and on a quoted value without its closing quote or with text after it;
 * KG-next keeps such an entry as written, reading a broken quoted value up to the next comma, so
 * that the engine reports it.
 *
 * <p>The queries treat all groups as one map in which a later occurrence of a key supplies the
 * value. They do not model KataGo's removal of mutually exclusive keys between groups.
 */
public final class KataGoCommandSpec {
  private static final String OVERRIDE_CONFIG = "-override-config";
  private static final String LONG_OVERRIDE_CONFIG = "--override-config";

  private final List<String> arguments;
  private final List<OverrideGroup> groups;
  private final LinkedHashMap<String, OverrideEntry> overrides = new LinkedHashMap<>();

  private KataGoCommandSpec(List<String> arguments, List<OverrideGroup> groups) {
    this.arguments = List.copyOf(arguments);
    this.groups = List.copyOf(groups);
    for (OverrideGroup group : groups) {
      overrides.putAll(group.entries);
    }
  }

  /** Parses command tokens without interpreting or rewriting non-override arguments. */
  public static KataGoCommandSpec parse(List<String> command) {
    Objects.requireNonNull(command, "command");

    List<String> arguments = new ArrayList<>(command.size());
    List<OverrideGroup> groups = new ArrayList<>();

    for (int index = 0; index < command.size(); index++) {
      String token = Objects.requireNonNull(command.get(index), "command token");
      if (!isOverrideOption(token)) {
        arguments.add(token);
        continue;
      }

      if (index + 1 >= command.size()) {
        throw new IllegalArgumentException("Missing value after " + token);
      }
      groups.add(new OverrideGroup(arguments.size(), parseOverrides(command.get(++index))));
    }

    return new KataGoCommandSpec(arguments, groups);
  }

  /** Returns the effective value for an exact, case-sensitive override key. */
  public Optional<String> overrideValue(String key) {
    Objects.requireNonNull(key, "key");
    OverrideEntry entry = overrides.get(key);
    return entry == null ? Optional.empty() : Optional.of(entry.value);
  }

  /** Returns whether any effective override key satisfies {@code keyPredicate}. */
  public boolean hasOverrideMatching(Predicate<String> keyPredicate) {
    Objects.requireNonNull(keyPredicate, "keyPredicate");
    for (String key : overrides.keySet()) {
      if (keyPredicate.test(key)) {
        return true;
      }
    }
    return false;
  }

  /** Returns the effective override map after applying KataGo's last-value-wins semantics. */
  public Map<String, String> effectiveOverrides() {
    LinkedHashMap<String, String> result = new LinkedHashMap<String, String>();
    for (OverrideEntry entry : overrides.values()) {
      result.put(entry.key, entry.value);
    }
    return Map.copyOf(result);
  }

  /**
   * Adds defaults for managed keys that have no explicit value in the parsed command.
   *
   * <p>Existing values always win. Unknown arguments and overrides are retained, and newly added
   * keys are ordered lexicographically for deterministic output. They go to the first group, which
   * KataGo applies first, so a key the user sets in a later group, or the other side of its mutually
   * exclusive keys, still takes precedence.
   */
  public List<String> withManagedOverrides(Map<String, String> managedOverrides) {
    List<Map.Entry<String, String>> managed = sortedEntries(managedOverrides);
    List<OverrideGroup> result = copyGroups();
    OverrideGroup first = result.isEmpty() ? addGroup(result) : result.get(0);
    for (Map.Entry<String, String> entry : managed) {
      String key = entry.getKey();
      if (!overrides.containsKey(key) && !first.entries.containsKey(key)) {
        first.entries.put(key, OverrideEntry.assigned(key, entry.getValue()));
      }
    }
    return render(result);
  }

  /**
   * Forces the supplied values while retaining unknown arguments and overrides.
   *
   * <p>A forced key is written once, in the last group, which KataGo applies last; no later group
   * can replace it or drop it as a mutually exclusive key. A key already in the last group keeps
   * its position there, and a copy in an earlier group is removed: the last group would replace it,
   * and every key it would drop as mutually exclusive, so KataGo ends up with the same settings.
   * Newly added keys are ordered lexicographically for deterministic output.
   */
  public List<String> withForcedOverrides(Map<String, String> forcedOverrides) {
    List<Map.Entry<String, String>> forced = sortedEntries(forcedOverrides);
    List<OverrideGroup> result = copyGroups();
    OverrideGroup last = result.isEmpty() ? addGroup(result) : result.get(result.size() - 1);
    for (Map.Entry<String, String> entry : forced) {
      String key = entry.getKey();
      for (OverrideGroup group : result) {
        if (group != last) {
          group.entries.remove(key);
        }
      }
      last.entries.put(key, OverrideEntry.assigned(key, entry.getValue()));
    }
    return render(result);
  }

  /**
   * Adds the override groups of {@code source} after this command's groups, keeping only keys that
   * satisfy {@code inheritedKey}.
   *
   * <p>Each source group stays a group of its own, in source order, so KataGo applies the inherited
   * settings as it would for {@code source}. Inherited entries are written as {@code key=value} in
   * lexicographic order, and a group left without entries is dropped.
   */
  public List<String> withInheritedOverrides(
      KataGoCommandSpec source, Predicate<String> inheritedKey) {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(inheritedKey, "inheritedKey");
    List<OverrideGroup> result = copyGroups();
    for (OverrideGroup sourceGroup : source.groups) {
      List<OverrideEntry> entries = new ArrayList<>(sourceGroup.entries.values());
      entries.sort(Comparator.comparing((OverrideEntry entry) -> entry.key));
      OverrideGroup inherited = addGroup(result);
      for (OverrideEntry entry : entries) {
        if (inheritedKey.test(entry.key)) {
          inherited.entries.put(
              entry.key, entry.assigned ? entry : OverrideEntry.assigned(entry.key, entry.value));
        }
      }
    }
    return render(result);
  }

  private static boolean isOverrideOption(String token) {
    return OVERRIDE_CONFIG.equals(token) || LONG_OVERRIDE_CONFIG.equals(token);
  }

  /** Reads one {@code -override-config} value with KataGo's rules (see the class comment). */
  private static LinkedHashMap<String, OverrideEntry> parseOverrides(String argument) {
    Objects.requireNonNull(argument, "override-config value");
    LinkedHashMap<String, OverrideEntry> overrides = new LinkedHashMap<>();
    int itemStart = 0;
    while (itemStart < argument.length()) {
      int separator = itemStart;
      while (separator < argument.length()
          && argument.charAt(separator) != '='
          && argument.charAt(separator) != ',') {
        separator++;
      }
      if (separator == argument.length() || argument.charAt(separator) == ',') {
        String item = argument.substring(itemStart, separator).trim();
        if (!item.isEmpty()) {
          overrides.put(item, new OverrideEntry(item, "", false, ""));
        }
        itemStart = separator + 1;
        continue;
      }

      String key = argument.substring(itemStart, separator).trim();
      int valueStart = skipWhitespace(argument, separator + 1);
      StringBuilder quoted = new StringBuilder();
      int itemEnd = readQuotedValue(argument, valueStart, quoted);
      String value;
      if (itemEnd >= 0) {
        value = quoted.toString();
      } else {
        itemEnd = argument.indexOf(',', valueStart);
        if (itemEnd < 0) itemEnd = argument.length();
        value = argument.substring(valueStart, itemEnd).trim();
      }
      if (!key.isEmpty()) {
        String written = argument.substring(valueStart, itemEnd).trim();
        overrides.put(key, new OverrideEntry(key, value, true, written));
      }
      itemStart = itemEnd + 1;
    }
    return overrides;
  }

  /**
   * Reads a double-quoted value at {@code start} into {@code value} as KataGo does: {@code \"}
   * and {@code \\} are escapes and any other backslash is kept, so that paths like {@code
   * "C:\dir"} work. Returns the index of the comma or end that follows it, or -1 when there is no
   * quoted value there or KataGo would refuse it.
   */
  private static int readQuotedValue(String argument, int start, StringBuilder value) {
    if (start >= argument.length() || argument.charAt(start) != '"') return -1;
    int index = start + 1;
    while (index < argument.length()) {
      char c = argument.charAt(index);
      if (c == '\\'
          && index + 1 < argument.length()
          && (argument.charAt(index + 1) == '"' || argument.charAt(index + 1) == '\\')) {
        value.append(argument.charAt(index + 1));
        index += 2;
      } else if (c == '"') {
        int end = skipWhitespace(argument, index + 1);
        return end == argument.length() || argument.charAt(end) == ',' ? end : -1;
      } else {
        value.append(c);
        index++;
      }
    }
    return -1;
  }

  private static int skipWhitespace(String text, int index) {
    while (index < text.length() && Character.isWhitespace(text.charAt(index))) index++;
    return index;
  }

  /** {@code value} as written in an override, so that KataGo reads it back unchanged. */
  private static String writtenValue(String value) {
    if (value.indexOf(',') < 0 && !value.startsWith("\"") && value.equals(value.trim())) {
      return value;
    }
    return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
  }

  private List<OverrideGroup> copyGroups() {
    List<OverrideGroup> copy = new ArrayList<>(groups.size() + 1);
    for (OverrideGroup group : groups) {
      copy.add(new OverrideGroup(group.position, new LinkedHashMap<>(group.entries)));
    }
    return copy;
  }

  /** Appends an empty group after every argument, where a command without groups gets one. */
  private OverrideGroup addGroup(List<OverrideGroup> groups) {
    OverrideGroup group = new OverrideGroup(arguments.size(), new LinkedHashMap<>());
    groups.add(group);
    return group;
  }

  private List<String> render(List<OverrideGroup> renderedGroups) {
    List<String> result = new ArrayList<>(arguments.size() + 2 * renderedGroups.size());
    int next = 0;
    for (OverrideGroup group : renderedGroups) {
      while (next < group.position) {
        result.add(arguments.get(next++));
      }
      if (group.entries.isEmpty()) {
        continue;
      }

      StringBuilder value = new StringBuilder();
      for (OverrideEntry entry : group.entries.values()) {
        if (value.length() > 0) {
          value.append(',');
        }
        value.append(entry.key);
        if (entry.assigned) {
          value.append('=').append(entry.written);
        }
      }
      result.add(OVERRIDE_CONFIG);
      result.add(value.toString());
    }
    result.addAll(arguments.subList(next, arguments.size()));
    return result;
  }

  private static List<Map.Entry<String, String>> sortedEntries(Map<String, String> entries) {
    Objects.requireNonNull(entries, "overrides");
    List<Map.Entry<String, String>> sorted = new ArrayList<>(entries.size());
    for (Map.Entry<String, String> entry : entries.entrySet()) {
      String key = Objects.requireNonNull(entry.getKey(), "override key").trim();
      String value = Objects.requireNonNull(entry.getValue(), "override value").trim();
      if (key.isEmpty()) {
        throw new IllegalArgumentException("Override key must not be empty");
      }
      sorted.add(Map.entry(key, value));
    }
    sorted.sort(Comparator.comparing(Map.Entry::getKey));
    return sorted;
  }

  /** One {@code -override-config} option, written before {@code arguments[position]}. */
  private static final class OverrideGroup {
    private final int position;
    private final LinkedHashMap<String, OverrideEntry> entries;

    private OverrideGroup(int position, LinkedHashMap<String, OverrideEntry> entries) {
      this.position = position;
      this.entries = entries;
    }
  }

  private static final class OverrideEntry {
    private final String key;
    /** The value KataGo reads. */
    private final String value;
    private final boolean assigned;
    /** The value as it is written in the command. */
    private final String written;

    private OverrideEntry(String key, String value, boolean assigned, String written) {
      this.key = key;
      this.value = value;
      this.assigned = assigned;
      this.written = written;
    }

    private static OverrideEntry assigned(String key, String value) {
      return new OverrideEntry(key, value, true, writtenValue(value));
    }
  }
}
