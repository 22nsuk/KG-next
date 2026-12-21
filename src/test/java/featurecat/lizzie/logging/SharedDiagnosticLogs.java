package featurecat.lizzie.logging;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;
import org.json.JSONObject;

/** Verifies a real persisted event and the shareable bundle produced from the same session. */
public final class SharedDiagnosticLogs {
  private SharedDiagnosticLogs() {}

  /** The field {@link LogRecordAuthenticator} writes: its name and an unpadded base64url tag. */
  private static final Pattern RECORD_PROOF = Pattern.compile(" proof=[A-Za-z0-9_-]+");

  /**
   * Returns an application log read from disk as its records were before {@link
   * LogRecordAuthenticator} signed them: the proof field right after each record header is removed
   * and nothing else is. The writer frames message lines so that a header at the start of a line is
   * always a record's own. A header without the field fails here, so a change to where the writer
   * puts the tag fails every test that reads a log through this method instead of letting tags
   * through.
   */
  public static String withoutRecordProofs(String appLog) {
    Matcher header = SanitizingEncoder.RECORD_HEADER.matcher(appLog);
    StringBuilder records = new StringBuilder(appLog.length());
    int copied = 0;
    while (header.find()) {
      int field = header.end();
      int end = field + LogRecordAuthenticator.FIELD_BYTES;
      if (end > appLog.length() || !RECORD_PROOF.matcher(appLog).region(field, end).matches()) {
        int lineEnd = appLog.indexOf('\n', header.start());
        fail(
            "No record proof after this application log header: "
                + appLog.substring(header.start(), lineEnd < 0 ? appLog.length() : lineEnd));
      }
      records.append(appLog, copied, field);
      copied = end;
    }
    return records.append(appLog, copied, appLog.length()).toString();
  }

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
