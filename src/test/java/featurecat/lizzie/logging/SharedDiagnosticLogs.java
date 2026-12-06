package featurecat.lizzie.logging;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;
import org.json.JSONObject;

/** Verifies a real persisted event and the shareable bundle produced from the same session. */
public final class SharedDiagnosticLogs {
  private SharedDiagnosticLogs() {}

  /**
   * Waits up to 10 seconds for the records already handed to the log writers to reach the disk,
   * and says whether they did. An export copies only what is on disk; tests that check a bundle
   * wait here first instead of leaning on the exporter's own shorter wait.
   */
  public static boolean awaitWriters(LoggingRuntime runtime) {
    return runtime.awaitIdle(10, TimeUnit.SECONDS);
  }

  public static Path assertAppAndBundle(
      LoggingRuntime runtime, String requiredEvent, String... privateText) throws Exception {
    assertTrue(awaitWriters(runtime), "log writer did not drain");
    var request =
        new DiagnosticBundleRequest(
            runtime, runtime.traceSessionSnapshot().scopes(), new JSONObject(), null, "test");
    Path zip =
        new DiagnosticBundleExporter(runtime.workDirectory().resolve("exports")).export(request);
    String app = Files.readString(runtime.logsDirectory().resolve("app.log"));
    assertTrue(app.contains(requiredEvent), app);
    for (String text : privateText) assertFalse(app.contains(text), app);
    try (var archive = new ZipFile(zip.toFile())) {
      String appEntry = "logs/lizzie/app.log";
      assertNotNull(archive.getEntry(appEntry), appEntry);
      for (var entry : Collections.list(archive.entries())) {
        String content;
        try (var input = archive.getInputStream(entry)) {
          content = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (entry.getName().equals(appEntry)) assertTrue(content.contains(requiredEvent), content);
        for (String text : privateText) assertFalse(content.contains(text), entry.getName());
      }
    }
    return zip;
  }
}
