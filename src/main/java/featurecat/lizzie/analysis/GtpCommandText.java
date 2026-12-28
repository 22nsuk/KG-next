package featurecat.lizzie.analysis;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Parsed view only: preserve the original command, including its ID, on the wire.
 * GTP strips controls/comments and treats tabs as spaces before parsing the optional ID.
 * KataGo also discards non-ASCII input and accepts an ID directly adjacent to the verb
 * (e.g. 123kata-set-rules).
 */
public record GtpCommandText(String payload, int id, String wireId) {
  public static final int NO_ID = -1;
  private static final Pattern OWNERSHIP_REQUEST =
      Pattern.compile("\\s(ownership|movesOwnership)(Stdev)?\\s+true\\b");

  /** KataGo's digit parser rejects more than nine digits, including leading zeros. */
  public boolean hasSupportedId() {
    return wireId.length() <= 9 && (wireId.isEmpty() || id != NO_ID);
  }

  /** Semantic classification is case-insensitive; payload and wire arguments stay literal. */
  public String verb() {
    return payload.split("\\s+", 2)[0];
  }

  // All analysis lifecycle decisions use the same parsed verb, never the wire prefix or a
  // second parse of payload ("123 456 kata-analyze" is not an analysis command).
  public boolean isOrdinaryAnalysis() {
    return switch (verb()) {
      case "kata-analyze", "lz-analyze", "analyze" -> true;
      default -> false;
    };
  }

  public boolean isAnalyzeStyleGenmove() {
    return switch (verb()) {
      case "kata-genmove_analyze", "lz-genmove_analyze", "genmove_analyze" -> true;
      default -> false;
    };
  }

  public boolean isAnalyze() {
    return isOrdinaryAnalysis() || isAnalyzeStyleGenmove();
  }

  /** These searches apply their chosen move to the engine position. */
  public boolean playsGeneratedMove() {
    return switch (verb()) {
      case "genmove", "genmove_debug", "kgs-genmove_cleanup", "genmove_black", "genmove_white" -> true;
      default -> isAnalyzeStyleGenmove();
    };
  }

  /** The engine chooses for as long as it likes, and puts what it has chosen on its own board. */
  boolean asksForAChoice() {
    return playsGeneratedMove()
        || verb().equals("fixed_handicap")
        || verb().equals("place_free_handicap");
  }

  /** KataGo evaluates a search with ownership if any of these asks for it. */
  boolean asksForOwnership() {
    return isAnalyze() && OWNERSHIP_REQUEST.matcher(payload).find();
  }

  public boolean startsAnalysisPayload() {
    return isAnalyze() || verb().equals("genmove");
  }

  boolean evaluatesPosition() {
    return isOrdinaryAnalysis() || playsGeneratedMove() || switch (verb()) {
      case "final_score", "final_status_list", "kata-raw-nn", "kata-raw-human-nn", "heatmap", "heat",
          "kata-search", "kata-search_debug", "kata-search_cancellable",
          "kata-search_analyze", "kata-search_analyze_cancellable" -> true;
      default -> false;
    };
  }

  public String withPayload(String original, String replacement) {
    if (payload.equals(replacement)) return original;
    return wireId.isEmpty() ? replacement : wireId + " " + replacement;
  }

  public boolean mutatesRules() {
    return switch (verb()) {
      case "kata-set-rules", "kata-set-rule", "kgs-rules", "loadsgf" -> true;
      default -> false;
    };
  }

  public static GtpCommandText parse(String command) {
    if (command == null) return new GtpCommandText("", NO_ID, "");
    StringBuilder text = new StringBuilder(command.length());
    for (int i = 0; i < command.length(); i++) {
      char c = command.charAt(i);
      if (c == '#' || c == '\n') break;
      if (c == '\t') text.append(' ');
      else if (c >= ' ' && c <= '~') text.append(c);
    }
    GtpCommandText parsed = parseEnvelope(text.toString().trim());
    // Normalize only the verb so every payload consumer shares the adapter's command semantics.
    // Case-sensitive parameter names, JSON values and filenames must remain untouched.
    String payload = parsed.payload();
    int separator = payload.indexOf(' ');
    String normalized = separator < 0 ? payload.toLowerCase(Locale.ROOT)
        : payload.substring(0, separator).toLowerCase(Locale.ROOT) + payload.substring(separator);
    return new GtpCommandText(normalized, parsed.id(), parsed.wireId());
  }

  /** Retains literal local filenames; only adapters implementing local loadsgf use this view. */
  public static String literalPayload(String command) {
    return parseEnvelope(command == null ? "" : command.trim()).payload();
  }

  private static GtpCommandText parseEnvelope(String line) {
    int end = 0;
    while (end < line.length() && isAsciiDigit(line.charAt(end))) end++;
    int id = NO_ID;
    if (end > 0) {
      try {
        id = Integer.parseInt(line.substring(0, end));
      } catch (NumberFormatException invalidId) {
        // A rejected ID must not prevent conservative invalidation of a possible rules write.
      }
    }
    return new GtpCommandText(line.substring(end).trim(), id, line.substring(0, end));
  }

  private static boolean isAsciiDigit(char c) {
    return c >= '0' && c <= '9';
  }
}
