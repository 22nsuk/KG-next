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
 * <p>Each group is read as KataGo receives it and then as KataGo reads it. On Windows the engine
 * does not get the Java argument: the JDK writes the arguments into one command line that KataGo
 * splits again, and a group with a double quote arrives changed (see {@link WindowsCommandLine}).
 * A group that would not arrive as one argument, or whose arrival is not certain, is kept as
 * written and stays unread (see {@link #readable()}). KataGo reads what arrives as
 * ConfigParser::parseCommaSeparated does (KataGo 1.19.0, which the bundled CUDA engines run):
 * {@code key=value} entries separated by commas, where a value that starts with a double quote runs
 * to the closing quote and may contain commas, with {@code \"} and {@code \\} as escapes. KataGo
 * 1.18 and older, which the other bundled engines run, split every comma, so a quoted value with a
 * comma means something else to them. KataGo 1.19 stops on a group with an entry without {@code =}
 * or with a quoted value without its closing quote or with text after it. KG-next keeps such a
 * group as written, so that 1.19 still stops on it and reports it, and reads it as 1.18 does,
 * unless 1.18 stops on it too (an entry without {@code =}).
 *
 * <p>A group that a command produced here leaves as it was keeps the argument the command had. A
 * group with other entries is written so that KataGo receives it as written here: a value KG-next
 * read keeps its written form, a value KG-next supplies is quoted when KataGo would otherwise read
 * it differently, and on Windows the whole group is quoted for the command line when it holds a
 * double quote.
 *
 * <p>The queries treat all groups as one map in which a later occurrence of a key supplies the
 * value. They do not model KataGo's removal of mutually exclusive keys between groups.
 *
 * <p>A kept group has no entries here, or the entries KataGo 1.18 reads from it. Every command
 * produced here passes it unchanged in its place, managed keys go into a group before it and
 * forced keys into a group after it. KataGo applies the groups in order, a later value replacing
 * an earlier one, so when the group reaches it as one argument it applies the group over KG-next's
 * defaults and under KG-next's forced keys, whatever the group holds, or stops on it as written. A
 * group that does not, such as one with a quote left open, changes the arguments after it, and
 * KataGo reports the command.
 */
public final class KataGoCommandSpec {
  private static final String OVERRIDE_CONFIG = "-override-config";
  private static final String LONG_OVERRIDE_CONFIG = "--override-config";

  private final List<String> arguments;
  private final List<OverrideGroup> groups;
  /** Whether the engine receives its arguments through a Windows command line. */
  private final boolean windows;

  private final LinkedHashMap<String, OverrideEntry> overrides = new LinkedHashMap<>();

  private KataGoCommandSpec(List<String> arguments, List<OverrideGroup> groups, boolean windows) {
    this.arguments = List.copyOf(arguments);
    this.groups = List.copyOf(groups);
    this.windows = windows;
    for (OverrideGroup group : groups) {
      overrides.putAll(group.entries);
    }
  }

  /**
   * Parses command tokens without interpreting or rewriting non-override arguments.
   *
   * @throws IllegalArgumentException when an override option has no value
   */
  public static KataGoCommandSpec parse(List<String> command) {
    return parse(command, WindowsCommandLine.inUse());
  }

  /** As {@link #parse(List)}, for an engine that gets a Windows command line if {@code windows}. */
  static KataGoCommandSpec parse(List<String> command, boolean windows) {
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
      String argument = Objects.requireNonNull(command.get(++index), "override-config value");
      String received = windows ? WindowsCommandLine.received(argument).orElse(null) : argument;
      LinkedHashMap<String, OverrideEntry> entries =
          received == null ? null : parseOverrides(received);
      if (entries != null) {
        groups.add(new OverrideGroup(arguments.size(), argument, received, entries));
      } else {
        LinkedHashMap<String, OverrideEntry> older =
            received == null ? null : parseOlderOverrides(received);
        groups.add(
            new OverrideGroup(
                arguments.size(), argument, null, older == null ? new LinkedHashMap<>() : older));
      }
    }

    return new KataGoCommandSpec(arguments, groups, windows);
  }

  /**
   * Returns whether KG-next read every {@code -override-config} group as KataGo 1.19 reads it.
   * When it did not, the groups it could not read are kept as the command had them (see the class
   * comment): the queries answer with what KataGo 1.18 reads from those, if it reads them, and
   * KataGo may receive other values from them or stop on one of them.
   */
  public boolean readable() {
    for (OverrideGroup group : groups) {
      if (group.kept()) {
        return false;
      }
    }
    return true;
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
   * exclusive keys, still takes precedence. When the first group is kept as written they go into a
   * new group before it.
   */
  public List<String> withManagedOverrides(Map<String, String> managedOverrides) {
    List<Map.Entry<String, String>> managed = sortedEntries(managedOverrides);
    List<OverrideGroup> result = copyGroups();
    OverrideGroup first;
    if (result.isEmpty()) {
      first = addGroup(result);
    } else if (result.get(0).kept()) {
      first = new OverrideGroup(result.get(0).position, null, null, new LinkedHashMap<>());
      result.add(0, first);
    } else {
      first = result.get(0);
    }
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
   * When the last group is kept as written the keys go into a new group after it. Newly added keys
   * are ordered lexicographically for deterministic output.
   */
  public List<String> withForcedOverrides(Map<String, String> forcedOverrides) {
    List<Map.Entry<String, String>> forced = sortedEntries(forcedOverrides);
    List<OverrideGroup> result = copyGroups();
    OverrideGroup last =
        result.isEmpty() || result.get(result.size() - 1).kept()
            ? addGroup(result)
            : result.get(result.size() - 1);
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
   * lexicographic order, and a group left without entries is dropped. The keys of a source group
   * kept as written are picked from what KataGo 1.18 reads (see the class comment), and written as
   * 1.18 reads them; a kept group that 1.18 does not read either is passed as it is.
   */
  public List<String> withInheritedOverrides(
      KataGoCommandSpec source, Predicate<String> inheritedKey) {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(inheritedKey, "inheritedKey");
    List<OverrideGroup> result = copyGroups();
    for (OverrideGroup sourceGroup : source.groups) {
      if (sourceGroup.kept() && sourceGroup.entries.isEmpty()) {
        result.add(
            new OverrideGroup(arguments.size(), sourceGroup.argument, null, new LinkedHashMap<>()));
        continue;
      }
      List<OverrideEntry> entries = new ArrayList<>(sourceGroup.entries.values());
      entries.sort(Comparator.comparing((OverrideEntry entry) -> entry.key));
      OverrideGroup inherited = addGroup(result);
      for (OverrideEntry entry : entries) {
        if (inheritedKey.test(entry.key)) {
          inherited.entries.put(entry.key, entry);
        }
      }
    }
    return render(result);
  }

  /**
   * Returns the {@code -override-config} values of this command in their order, each as a
   * command produced here passes it (see the class comment). A command made of other arguments
   * and these groups gives the engine the same overrides.
   */
  public List<String> overrideArguments() {
    List<String> values = new ArrayList<>(groups.size());
    for (OverrideGroup group : groups) {
      String value = argument(group);
      if (value != null) {
        values.add(value);
      }
    }
    return values;
  }

  private static boolean isOverrideOption(String token) {
    return OVERRIDE_CONFIG.equals(token) || LONG_OVERRIDE_CONFIG.equals(token);
  }

  /**
   * Reads one {@code -override-config} value with KataGo's rules (see the class comment), or
   * returns null when KataGo stops on it. The vectors of KataGoCommandSpecVectorTest, made by
   * KataGo's own parser, check this reading.
   */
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
        if (!trimmed(argument.substring(itemStart, separator)).isEmpty()) {
          return null; // An entry without '='.
        }
        itemStart = separator + 1;
        continue;
      }

      String key = trimmed(argument.substring(itemStart, separator));
      int valueStart = skipWhitespace(argument, separator + 1);
      int itemEnd;
      String value;
      if (valueStart < argument.length() && argument.charAt(valueStart) == '"') {
        StringBuilder quoted = new StringBuilder();
        itemEnd = readQuotedValue(argument, valueStart, quoted);
        if (itemEnd < 0) {
          return null;
        }
        value = quoted.toString();
      } else {
        itemEnd = argument.indexOf(',', valueStart);
        if (itemEnd < 0) itemEnd = argument.length();
        value = trimmed(argument.substring(valueStart, itemEnd));
      }
      // KataGo keeps an empty key too.
      String written = trimmed(argument.substring(valueStart, itemEnd));
      overrides.put(key, new OverrideEntry(key, value, written));
      itemStart = itemEnd + 1;
    }
    return overrides;
  }

  /**
   * Reads one {@code -override-config} value as KataGo 1.18 and older read it, or returns null when
   * they stop on it: every comma separates entries, an entry without {@code =} stops the reading,
   * and key and value lose the whitespace KataGo trims, quotes included in the value.
   */
  private static LinkedHashMap<String, OverrideEntry> parseOlderOverrides(String argument) {
    LinkedHashMap<String, OverrideEntry> overrides = new LinkedHashMap<>();
    for (String piece : argument.split(",", -1)) {
      String item = trimmed(piece);
      if (item.isEmpty()) {
        continue;
      }
      int separator = item.indexOf('=');
      if (separator < 0) {
        return null;
      }
      String key = trimmed(item.substring(0, separator));
      String value = trimmed(item.substring(separator + 1));
      overrides.put(key, new OverrideEntry(key, value, value));
    }
    return overrides;
  }

  /**
   * Reads the double-quoted value that starts at {@code start} into {@code value} as KataGo does:
   * {@code \"} and {@code \\} are escapes and any other backslash is kept, so that paths like
   * {@code "C:\dir"} work. Returns the index of the comma or end that follows it, or -1 when KataGo
   * stops on it: the closing quote is missing or other text follows it.
   */
  private static int readQuotedValue(String argument, int start, StringBuilder value) {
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

  /**
   * Whether KataGo skips {@code c} around keys and values (Global::isWhitespace and Global::trim):
   * ASCII whitespace only, so a value keeps an ideographic or other Unicode space at either end.
   */
  private static boolean isKataGoWhitespace(char c) {
    return c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\u000b' || c == '\f';
  }

  private static int skipWhitespace(String text, int index) {
    while (index < text.length() && isKataGoWhitespace(text.charAt(index))) index++;
    return index;
  }

  /** {@code text} without the whitespace KataGo trims at either end. */
  private static String trimmed(String text) {
    int start = skipWhitespace(text, 0);
    int end = text.length();
    while (end > start && isKataGoWhitespace(text.charAt(end - 1))) end--;
    return text.substring(start, end);
  }

  /** {@code value} as written in an override, so that KataGo reads it back unchanged. */
  private static String writtenValue(String value) {
    if (value.indexOf(',') < 0 && !value.startsWith("\"") && value.equals(trimmed(value))) {
      return value;
    }
    return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
  }

  private List<OverrideGroup> copyGroups() {
    List<OverrideGroup> copy = new ArrayList<>(groups.size() + 1);
    for (OverrideGroup group : groups) {
      copy.add(
          new OverrideGroup(
              group.position, group.argument, group.received, new LinkedHashMap<>(group.entries)));
    }
    return copy;
  }

  /** Appends an empty group after every argument, where a command without groups gets one. */
  private OverrideGroup addGroup(List<OverrideGroup> groups) {
    OverrideGroup group = new OverrideGroup(arguments.size(), null, null, new LinkedHashMap<>());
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
      String value = argument(group);
      if (value != null) {
        result.add(OVERRIDE_CONFIG);
        result.add(value);
      }
    }
    result.addAll(arguments.subList(next, arguments.size()));
    return result;
  }

  /**
   * The {@code -override-config} value that passes {@code group}, or null for a group without
   * entries: the command's own argument while the group is kept or reads as it arrived, else the
   * group as KataGo should receive it, written for the engine's command line.
   */
  private String argument(OverrideGroup group) {
    if (group.kept()) {
      return group.argument;
    }
    if (group.entries.isEmpty()) {
      return null;
    }
    StringBuilder value = new StringBuilder();
    for (OverrideEntry entry : group.entries.values()) {
      if (value.length() > 0) {
        value.append(',');
      }
      value.append(entry.key).append('=').append(entry.written);
    }
    String text = value.toString();
    if (group.argument != null && text.equals(group.received)) {
      return group.argument;
    }
    return windows ? WindowsCommandLine.argumentFor(text) : text;
  }

  private static List<Map.Entry<String, String>> sortedEntries(Map<String, String> entries) {
    Objects.requireNonNull(entries, "overrides");
    List<Map.Entry<String, String>> sorted = new ArrayList<>(entries.size());
    for (Map.Entry<String, String> entry : entries.entrySet()) {
      String key = trimmed(Objects.requireNonNull(entry.getKey(), "override key"));
      String value = trimmed(Objects.requireNonNull(entry.getValue(), "override value"));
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
    /** The value as the command had it, or null for a group added here. */
    private final String argument;

    /**
     * What KataGo receives for {@link #argument}, or null when the group is kept as written: that
     * is not certain, or KataGo 1.19 stops on it.
     */
    private final String received;

    /** The entries KataGo reads, or for a kept group those KataGo 1.18 reads, if any. */
    private final LinkedHashMap<String, OverrideEntry> entries;

    private OverrideGroup(
        int position,
        String argument,
        String received,
        LinkedHashMap<String, OverrideEntry> entries) {
      this.position = position;
      this.argument = argument;
      this.received = received;
      this.entries = entries;
    }

    /** Whether this is a group of the command that KG-next keeps as written. */
    private boolean kept() {
      return argument != null && received == null;
    }
  }

  private static final class OverrideEntry {
    private final String key;
    /** The value KataGo reads. */
    private final String value;
    /** The value as it is written in the command. */
    private final String written;

    private OverrideEntry(String key, String value, String written) {
      this.key = key;
      this.value = value;
      this.written = written;
    }

    private static OverrideEntry assigned(String key, String value) {
      return new OverrideEntry(key, value, writtenValue(value));
    }
  }
}
