package featurecat.lizzie.logging;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/**
 * Shares app/crash log records only from the running writer session. Earlier writers may have
 * logged hidden engine commands or output through any logger, including application exceptions;
 * a logger name, level or date cannot establish which protection its writer applied.
 *
 * <p>The encoder places the writer session before the logger. Legacy correlation fields followed
 * the logger without a message delimiter, so a message beginning with {@code session=...} cannot
 * establish attribution. Original log files remain untouched; only the exported copy is filtered.
 */
final class RunningSessionRecords {
  /** Only the encoder-owned header, never correlation-looking message text, is authoritative. */
  private static final Pattern HEADER =
      Pattern.compile(
          "^\\S+\\s+\\S+\\s+(?:TRACE|DEBUG|INFO|WARN|ERROR)\\s+session=([^\\s\\[\\]]+)"
              + "(?:\\s+(?:engine|command|request|gma|yike|trace)=[^\\s\\[\\]]+)*"
              + "\\s+\\[[^\\]\\s]+\\](?:\\s|$)");

  private final String runningSession;
  private int otherSession;
  private int noSession;

  RunningSessionRecords(String runningSession) {
    this.runningSession = runningSession == null || runningSession.isEmpty() ? null : runningSession;
  }

  /** Whether this complete record is left out, counted by its attribution rather than its text. */
  boolean omits(String header) {
    Matcher matcher = HEADER.matcher(header);
    String session = matcher.find() ? matcher.group(1) : null;
    if (session == null) {
      noSession++;
      return true;
    }
    if (!session.equals(runningSession)) {
      otherSession++;
      return true;
    }
    return false;
  }

  /** The manifest's account of the records left out, by reason. */
  JSONObject excluded() {
    return new JSONObject().put("otherSession", otherSession).put("noSession", noSession);
  }
}
