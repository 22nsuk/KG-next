package featurecat.lizzie.rules;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Immutable SGF syntax, independent of the displayed board, engines and import preferences.
 * Values retain their SGF escapes: C/LZ, GameInfo and opaque properties have different legacy
 * decoding contracts. No move legality, analysis payload or UI installation happens here.
 */
public final class SgfDocument {
  private static final int DEFAULT_BOARD_SIZE = 19;
  private static final Pattern BOARD_SIZE_VALUE_PATTERN = Pattern.compile("[\\d:]+");
  private static final Pattern RECT_BOARD_SIZE_PATTERN = Pattern.compile("([\\d]+):([\\d]+)");
  private static final String SGF_WHITESPACE = " \t\n\r\f\u000B";
  private static final String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";

  /** Structural events have an empty name/value; P events retain each ordered property value. */
  public record Event(char kind, String name, String rawValue) {
    public String legacyValue() {
      return legacyValue(SgfCancellation.NONE);
    }

    String legacyValue(SgfCancellation cancellation) {
      int slash = cancellation.indexOf(rawValue, '\\', 0);
      if (slash < 0) return rawValue;
      boolean text = name.equals("PB") || name.equals("PW") || name.equals("RE") || name.equals("DT");
      if (text) return rawValue;
      boolean decoded = name.equals("C") || name.equals("LZ") || name.equals("LZOP")
          || name.equals("LZ2") || name.equals("LZOP2");
      StringBuilder value = null;
      int copied = 0;
      while (slash >= 0 && slash + 1 < rawValue.length()) {
        cancellation.check();
        char escaped = rawValue.charAt(slash + 1);
        if (decoded || escaped == 'n') {
          if (value == null) value = new StringBuilder(rawValue.length());
          value.append(rawValue, copied, slash);
          if (!decoded) value.append('\\');
          value.append(escaped == 'n' ? '\n' : escaped);
          copied = slash + 2;
        }
        slash = cancellation.indexOf(rawValue, '\\', slash + 2);
      }
      return value == null ? rawValue : value.append(rawValue, copied, rawValue.length()).toString();
    }
  }

  private static final Event OPEN = new Event('(', "", "");
  private static final Event CLOSE = new Event(')', "", "");
  private static final Event NODE = new Event(';', "", "");
  private final List<Event> events;
  private final int width;
  private final int height;
  private final boolean multiGo;

  SgfDocument(List<Event> events, int width, int height, boolean multiGo) {
    this.events = List.copyOf(events);
    this.width = width;
    this.height = height;
    this.multiGo = multiGo;
  }

  public List<Event> events() { return events; }
  public int width() { return width; }
  public int height() { return height; }
  boolean multiGo() { return multiGo; }

  /** Last scalar value in the first node, regardless of its order among that node's properties. */
  String rootProperty(String name, SgfCancellation cancellation) {
    Event property = rootPropertyEvent(name, cancellation);
    return property == null ? null : property.legacyValue(cancellation);
  }

  Event rootPropertyEvent(String name, SgfCancellation cancellation) {
    return rootPropertyEvent(name, value -> true, cancellation);
  }

  Event rootPropertyEvent(String name, Predicate<String> acceptsValue, SgfCancellation cancellation) {
    return rootPropertyEvent(events, name, acceptsValue, cancellation);
  }

  private static Event rootPropertyEvent(List<Event> events, String name,
      Predicate<String> acceptsValue, SgfCancellation cancellation) {
    if (events.size() < 2 || events.get(1) != NODE) return null;
    Event match = null;
    for (int i = 2; i < events.size() && events.get(i).kind() == 'P'; i++) {
      cancellation.checkEvery(i);
      Event property = events.get(i);
      if (name.equals(property.name()) && acceptsValue.test(property.rawValue())) match = property;
    }
    return match;
  }

  /** Applies the existing KG input tolerance and preserves ordered syntax without global state. */
  public static SgfDocument parse(String input) {
    return parseNormalized(normalizeInput(input));
  }

  /** Live loaders validate/normalize before clearing state; do not repeat that work here. */
  static SgfDocument parseNormalized(String value) {
    return parseNormalized(value, SgfCancellation.NONE);
  }

  static SgfDocument parseNormalized(String value, SgfCancellation cancellation) {
    cancellation.check();
    if (value == null) return null;
    // The legacy DOTALL pattern selected the first '(' through the last ')', with an optional
    // semicolon. Explicit scans keep that tolerance while allowing a superseded read to stop.
    int start = cancellation.indexOf(value, '(', 0);
    int endOfTree = cancellation.lastIndexOf(value, ')');
    if (start < 0 || endOfTree <= start) return null;
    value = value.substring(start, endOfTree + 1);
    int[] size = parseBoardSize(value, cancellation);
    List<Event> events = parseEvents(value, 0, false, cancellation);
    return new SgfDocument(events, size[0], size[1], hasMultiGoBranchSuffix(value, cancellation));
  }

  /** Read metadata without constructing events for moves, variations or setup ranges. */
  static String firstRootProperty(String input, String name) {
    int start = input == null ? -1 : input.indexOf('(');
    if (start < 0) return null;
    var cancellation = SgfCancellation.NONE;
    var events = parseEvents(input, start, true, cancellation);
    Event event = rootPropertyEvent(events, name, value -> true, cancellation);
    return event == null ? null : event.legacyValue(cancellation);
  }

  private static List<Event> parseEvents(String value, int start, boolean rootOnly,
      SgfCancellation cancellation) {
    List<Event> events = new ArrayList<>();
    StringBuilder name = new StringBuilder();
    String tag = "";
    for (int i = start; i < value.length(); i++) {
      cancellation.checkEvery(i);
      char c = value.charAt(i);
      if (c == '[') {
        if (!name.isEmpty()) tag = normalizePropertyName(name.toString(), cancellation);
        name.setLength(0);
        int end = valueEnd(value, i + 1, cancellation);
        if (end < 0) break;
        // KG input permits the first node to omit its semicolon. Give every reader the same boundary.
        if (events.size() == 1) events.add(NODE);
        events.add(new Event('P', tag, value.substring(i + 1, end)));
        i = end;
      } else if (c == ']') {
        // Tolerate stray closing brackets without making them part of the next property name.
        name.setLength(0);
      } else if (c == '(' || c == ')' || c == ';') {
        if (rootOnly && events.size() >= 2) break;
        name.setLength(0);
        if (c == '(') events.add(OPEN);
        else if (c == ')') events.add(CLOSE);
        else events.add(NODE);
      } else if (c != '\n' && c != '\r' && c != '\t' && c != ' ') name.append(c);
    }
    cancellation.check();
    return events;
  }

  /** A bracket closes a value only after an even number of consecutive escape characters. */
  private static int valueEnd(String value, int start, SgfCancellation cancellation) {
    int end = cancellation.indexOf(value, ']', start);
    while (end >= 0) {
      int slash = end;
      while (slash > start && value.charAt(slash - 1) == '\\') {
        cancellation.checkEvery(slash);
        slash--;
      }
      if ((end - slash) % 2 == 0) return end;
      end = cancellation.indexOf(value, ']', end + 1);
    }
    return -1;
  }

  /** Skip the failed action's node or variation while respecting escaped SGF values. */
  static int endOfSkippedBranchAction(String value, int moveEnd, boolean keepContinuation) {
    int nested = 0;
    for (int i = moveEnd + 1; i < value.length(); i++) {
      char c = value.charAt(i);
      if (keepContinuation && (c == ';' || c == '(' || c == ')')) return i;
      if (c == '[') {
        i = valueEnd(value, i + 1, SgfCancellation.NONE);
        if (i < 0) break;
      } else if (c == '(') {
        nested++;
      } else if (c == ')') {
        if (nested == 0) return i;
        nested--;
      }
    }
    return value.length();
  }

  static boolean hasMultiGoBranchSuffix(String value) {
    return hasMultiGoBranchSuffix(value, SgfCancellation.NONE);
  }

  private static boolean hasMultiGoBranchSuffix(String value, SgfCancellation cancellation) {
    int last = value.length() - 1;
    if (last < 1 || value.charAt(last) != ')') return false;
    int previous = last - 1;
    while (previous >= 0 && SGF_WHITESPACE.indexOf(value.charAt(previous)) >= 0) {
      cancellation.checkEvery(previous);
      previous--;
    }
    return previous >= 0 && value.charAt(previous) == ')';
  }

  private static boolean validBoardSize(int width, int height) {
    return width >= 2 && height >= 2 && (long) width * height <= Integer.MAX_VALUE - 8L;
  }

  private static boolean isSetupStoneProperty(String name) {
    return name.equals("AB") || name.equals("AW") || name.equals("AE");
  }

  static String asCoord(int x, int y, int width, int height) {
    return width >= 52 || height >= 52 ? x + "_" + y
        : new String(new char[] {alphabet.charAt(x), alphabet.charAt(y)});
  }

  static String normalizeInput(String value) {
    return normalizeInput(value, SgfCancellation.NONE);
  }

  static String normalizeInput(String value, SgfCancellation cancellation) {
    cancellation.check();
    value = normalizeStructuralNewlines(value, cancellation);
    if (value == null) return null;
    // Match the parsers' surrounding-text tolerance before reading SZ or setup values.
    int start = cancellation.indexOf(value, '(', 0);
    int end = cancellation.lastIndexOf(value, ')');
    if (start >= 0 && end > start) value = value.substring(start, end + 1);
    // Dimensions are only needed here when a setup value might contain a range.
    if (cancellation.indexOf(value, ':', 0) < 0) return value;
    int[] size = parseBoardSize(value, cancellation);
    return normalizeSetupRanges(value, size[0], size[1], cancellation);
  }

  /** Smart-Go names such as PlayerBlack become PB by removing only ASCII lowercase letters. */
  static String normalizePropertyName(String name) {
    return normalizePropertyName(name, SgfCancellation.NONE);
  }

  private static String normalizePropertyName(String name, SgfCancellation cancellation) {
    StringBuilder normalized = null;
    for (int i = 0; i < name.length(); i++) {
      cancellation.checkEvery(i);
      char c = name.charAt(i);
      if (c >= 'a' && c <= 'z') {
        if (normalized == null) {
          normalized = new StringBuilder(name.length());
          normalized.append(name, 0, i);
        }
      } else if (normalized != null) {
        normalized.append(c);
      }
    }
    return normalized == null ? name : normalized.toString();
  }

  /**
   * Expand ranges before the parsers apply setup points. Keeping properties as individual points lets
   * handicap recognition and edited-snapshot serialization use their existing contracts.
   */
  static String normalizeSetupRanges(String value, int width, int height) {
    return normalizeSetupRanges(value, width, height, SgfCancellation.NONE);
  }

  private static String normalizeSetupRanges(
      String value, int width, int height, SgfCancellation cancellation) {
    if (cancellation.indexOf(value, ':', 0) < 0) return value;
    StringBuilder normalized = null;
    StringBuilder tagBuilder = new StringBuilder();
    String tag = "";
    int copied = 0;
    for (int i = 0; i < value.length(); i++) {
      cancellation.checkEvery(i);
      char c = value.charAt(i);
      if (c == '[') {
        if (tagBuilder.length() > 0) {
          // Match the legacy parsers' Smart-Go name handling, including an empty resulting tag.
          tag = normalizePropertyName(tagBuilder.toString(), cancellation);
          tagBuilder.setLength(0);
        }
        int valueStart = i + 1;
        int end = valueEnd(value, valueStart, cancellation);
        boolean range = false;
        if (isSetupStoneProperty(tag)) {
          int limit = end < 0 ? value.length() : end;
          for (int point = valueStart; point < limit; point++) {
            cancellation.checkEvery(point);
            if (value.charAt(point) == ':') {
              range = true;
              break;
            }
          }
        }
        if (end < 0) {
          if (range) return null;
          break;
        }
        if (range) {
          String expanded = expandSetupRange(
              value.substring(valueStart, end), width, height, cancellation);
          if (expanded == null) return null;
          if (normalized == null) normalized = new StringBuilder(value.length());
          normalized.append(value, copied, i).append(expanded);
          copied = end + 1;
        }
        i = end;
      } else if (c == '(' || c == ')' || c == ';') {
        tag = "";
        tagBuilder.setLength(0);
      } else if (SGF_WHITESPACE.indexOf(c) < 0) {
        tagBuilder.append(c);
      }
    }
    return normalized == null ? value : normalized.append(value, copied, value.length()).toString();
  }

  private static String expandSetupRange(
      String value, int width, int height, SgfCancellation cancellation) {
    cancellation.check();
    // Use reopen's dimension contract before a short range can expand into billions of points.
    // Preserve its legacy fallback for dimensions below two; this is not a new heap/engine limit.
    if (!validBoardSize(width < 2 ? DEFAULT_BOARD_SIZE : width, height < 2 ? DEFAULT_BOARD_SIZE : height)) {
      return null;
    }
    String[] ends = value.split(":", -1);
    if (ends.length != 2) return null;
    int[] first = parseBoardPoint(ends[0], width, height);
    int[] last = parseBoardPoint(ends[1], width, height);
    if (first == null || last == null || first[0] > last[0] || first[1] > last[1]) {
      return null;
    }
    StringBuilder points = new StringBuilder();
    for (int x = first[0]; x <= last[0]; x++) {
      for (int y = first[1]; y <= last[1]; y++) {
        cancellation.checkEvery(y - first[1]);
        points.append('[').append(asCoord(x, y, width, height)).append(']');
      }
    }
    return points.toString();
  }

  static boolean isPassPoint(String value, int width, int height) {
    return value.isEmpty() || (width <= 19 && height <= 19 && "tt".equals(value));
  }

  static int[] parseBoardPoint(String value, int width, int height) {
    int[] point;
    if (width >= 52 || height >= 52) {
      String[] axes = value.trim().split("_", -1);
      if (axes.length != 2) return null;
      try {
        point = new int[] {Integer.parseInt(axes[0]), Integer.parseInt(axes[1])};
      } catch (NumberFormatException invalidCoordinate) {
        return null;
      }
    } else {
      if (value.length() != 2) return null;
      point = convertSgfPosToCoord(value, width, height);
    }
    return point != null && point[0] >= 0 && point[0] < width && point[1] >= 0 && point[1] < height
        ? point
        : null;
  }

  /** Accept escaped LF/CRLF only between SGF tokens, never inside property values. */
  private static String normalizeStructuralNewlines(String value, SgfCancellation cancellation) {
    int start = cancellation.indexOf(value, '(', 0);
    if (start < 0 || cancellation.indexOf(value, '\\', start) < 0) {
      return value;
    }
    StringBuilder normalized = null;
    int copied = 0;
    int depth = 0;
    boolean inValue = false;
    char previous = 0;
    for (int i = start, scanned = 0; i < value.length(); i++, scanned++) {
      cancellation.checkEvery(scanned);
      char c = value.charAt(i);
      // Keep legacy surrounding-text tolerance, but inspect every adjacent collection tree.
      if (depth == 0 && c != '(' && c != '\\' && !Character.isWhitespace(c)) {
        break;
      }
      if (c == '\\') {
        int end;
        if (value.startsWith("\\r\\n", i)) {
          end = i + 4;
        } else if (value.startsWith("\\n", i)) {
          end = i + 2;
        } else {
          return null;
        }
        int next = end;
        while (next < value.length() && Character.isWhitespace(value.charAt(next))) {
          cancellation.checkEvery(next);
          next++;
        }
        if (Character.isLetter(previous)
            && next < value.length() && Character.isLetter(value.charAt(next))) {
          return null;
        }
        if (normalized == null) {
          normalized = new StringBuilder(value.length());
        }
        normalized.append(value, copied, i).append('\n');
        copied = end;
        i = end - 1;
        continue;
      }
      if (c == '[') {
        int end = valueEnd(value, i + 1, cancellation);
        if (end < 0) {
          inValue = true;
          break;
        }
        i = end;
        previous = ']';
        continue;
      } else if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
      }
      if (!Character.isWhitespace(c)) {
        previous = c;
      }
    }
    if (normalized == null) {
      return value;
    }
    // Compatibility must not turn a truncated escaped tree into a successful partial import.
    if (depth != 0 || inValue) {
      return null;
    }
    return normalized.append(value, copied, value.length()).toString();
  }

  static int[] parseBoardSize(String value) {
    return parseBoardSize(value, SgfCancellation.NONE);
  }

  private static int[] parseBoardSize(String value, SgfCancellation cancellation) {
    // Size is needed before creating the history. Scan property boundaries so a name such
    // as PW[SZ[3] cannot resize the board; '[' is legal unescaped text inside a value.
    StringBuilder tag = new StringBuilder();
    for (int i = 0; i < value.length(); i++) {
      cancellation.checkEvery(i);
      char c = value.charAt(i);
      if (c == '[') {
        int end = valueEnd(value, i + 1, cancellation);
        if (end < 0) break;
        if ("SZ".contentEquals(tag)) {
          String size = value.substring(i + 1, end);
          if (BOARD_SIZE_VALUE_PATTERN.matcher(size).matches()) {
            int[] parsedBoardSize = parseBoardSizeTagValue(size);
            return parsedBoardSize != null
                ? parsedBoardSize
                : new int[] {DEFAULT_BOARD_SIZE, DEFAULT_BOARD_SIZE};
          }
        }
        i = end;
        tag.setLength(0);
      } else if (c == '(' || c == ')' || c == ';') {
        tag.setLength(0);
      } else if (SGF_WHITESPACE.indexOf(c) < 0) {
        tag.append(c);
      }
    }
    return new int[] {DEFAULT_BOARD_SIZE, DEFAULT_BOARD_SIZE};
  }

  static int[] parseBoardSizeTagValue(String rawSzValue) {
    if (rawSzValue == null) {
      return null;
    }
    String normalizedValue = rawSzValue.split(",")[0].trim();
    if (normalizedValue.isEmpty()) {
      return null;
    }
    Matcher rectSizeMatcher = RECT_BOARD_SIZE_PATTERN.matcher(normalizedValue);
    try {
      if (rectSizeMatcher.matches()) {
        int boardWidth = Integer.parseInt(rectSizeMatcher.group(1));
        int boardHeight = Integer.parseInt(rectSizeMatcher.group(2));
        if (boardWidth > 0 && boardHeight > 0) {
          return new int[] {boardWidth, boardHeight};
        }
        return null;
      }
      int squareBoardSize = Integer.parseInt(normalizedValue);
      if (squareBoardSize <= 0) {
        return null;
      }
      return new int[] {squareBoardSize, squareBoardSize};
    } catch (NumberFormatException ex) {
      return null;
    }
  }

  static int[] convertSgfPosToCoord(String pos, int boardWidth, int boardHeight) {
    if (pos.length() < 2) return null;
    if (boardHeight >= 52 || boardWidth >= 52) {
      String[] params = pos.trim().split("_");
      if (params.length == 2) {
        try {
          int[] ret = new int[2];
          ret[0] = Integer.parseInt(params[0]);
          ret[1] = Integer.parseInt(params[1]);
          return ret;
        } catch (NumberFormatException e) {
          e.printStackTrace();
          return null;
        }
      } else {
        return null;
      }
    } else {
      int[] ret = new int[2];
      ret[0] = alphabet.indexOf(pos.charAt(0));
      ret[1] = alphabet.indexOf(pos.charAt(1));
      return ret;
    }
  }

}
