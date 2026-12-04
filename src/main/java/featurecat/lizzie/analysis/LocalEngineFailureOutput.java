package featurecat.lizzie.analysis;

import featurecat.lizzie.logging.ObservationText;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

/**
 * Bounded output of one engine connection for the local failure window, never a shared snapshot.
 * Lines are kept as the launch's own visibility allows, whatever the connection later protects.
 */
final class LocalEngineFailureOutput {
  private final EngineCommandVisibility visibility;
  private final Tail stdout = new Tail();
  private final Tail stderr = new Tail();

  LocalEngineFailureOutput(EngineCommandVisibility visibility) {
    this.visibility = visibility;
  }

  synchronized void output(String stream, String line) {
    ("stderr".equals(stream) ? stderr : stdout).add(visibility.engineOutput(line));
  }

  synchronized String appendTo(String message) {
    StringBuilder result = new StringBuilder(message == null ? "" : message);
    stderr.appendTo(result, "Recent stderr");
    stdout.appendTo(result, "Recent stdout");
    return result.toString();
  }

  private static final class Tail {
    private static final EngineStartupDiagnostics.Policy LIMITS =
        EngineStartupDiagnostics.Policy.production();
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private int bytes;

    private void add(String line) {
      if (line == null || line.isEmpty()) return;
      // A hidden launch shows that there was output, not how many lines of it.
      if (line.equals(EngineCommandVisibility.HIDDEN_VALUE) && line.equals(lines.peekLast())) return;
      String bounded = ObservationText.boundedUtf8(line, LIMITS.tailBytes() - 1, 1);
      int size = bounded.getBytes(StandardCharsets.UTF_8).length + 1;
      while (!lines.isEmpty()
          && (lines.size() >= LIMITS.tailLines() || bytes + size > LIMITS.tailBytes())) {
        bytes -= lines.removeFirst().getBytes(StandardCharsets.UTF_8).length + 1;
      }
      lines.addLast(bounded);
      bytes += size;
    }

    private void appendTo(StringBuilder result, String title) {
      if (lines.isEmpty()) return;
      result.append('\n').append(title).append(":\n");
      for (String line : lines) result.append(line).append('\n');
    }
  }
}
