package featurecat.lizzie.analysis;

import featurecat.lizzie.logging.ExportSanitizer;
import featurecat.lizzie.logging.ObservationText;
import featurecat.lizzie.logging.SharedCommand;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Immutable information for one failure window, its log entry and exported attachment. */
public final class EngineStartupDiagnostic {
  private final String json;
  private final String attemptId;
  private final String engineId;
  private final int sizeBytes;
  private final boolean ssh;
  private static final int DEFAULT_MAX_BYTES = 256 * 1024;

  /**
   * A record without an attempt, composed from what the owner that decoded the command states. A
   * hidden command keeps only a marker. {@code detail} is the failure text its owner composed,
   * which for a hidden command carries exception and engine text only through {@link
   * EngineCommandVisibility}; every other field is the application's own vocabulary. An SSH
   * launch, whether its owner states it or the command shows it, keeps neither.
   *
   * @param ownerSsh SSH the command does not show, such as the owner's Java SSH session
   */
  public static EngineStartupDiagnostic basic(
      List<String> commands,
      String command,
      String detail,
      EngineCommandVisibility visibility,
      boolean ownerSsh) {
    Objects.requireNonNull(visibility, "visibility");
    String launchCommand = command != null && !command.isBlank() ? command
        : commands == null || commands.isEmpty() ? "" : commands.get(0);
    // The argv keeps an executable path with spaces whole; the display command may have lost it.
    EngineStartupDiagnostics.Transport transport =
        EngineStartupDiagnostics.Transport.forLaunch(
            launchCommand,
            ownerSsh || EngineStartupDiagnostics.Transport.forArgv(commands).isSsh());
    boolean ssh = transport.isSsh();
    String resolvedCommand = "";
    // Even temporary basic snapshots must not retain remote arguments or exception text.
    if (!ssh) {
      if (visibility.isHidden()) {
        resolvedCommand = EngineCommandVisibility.HIDDEN_VALUE;
      } else if (command != null && !command.isBlank()) {
        resolvedCommand = SharedCommand.of(command.trim()).text();
      } else if (commands != null && !commands.isEmpty()) {
        resolvedCommand = renderCommand(SharedCommand.of(commands).arguments());
      }
    }
    boolean protectedTransport = transport != EngineStartupDiagnostics.Transport.OTHER;
    String resolvedDetail = protectedTransport || detail == null ? "" : detail;
    boolean windows =
        System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");

    JSONObject launch = new JSONObject();
    launch.put("engineId", "unknown");
    launch.put("launchPurpose", "unknown");
    launch.put("startedAt", "unavailable");
    launch.put("environmentState", "unavailable");
    launch.put("platform", windows ? "windows" : "non-windows");
    launch.put("configuredCommand", bounded(resolvedCommand, 16384));
    if (visibility.isHidden()) launch.put("commandHidden", true);

    JSONObject sources = new JSONObject();
    sources.put(
        "basic",
        new JSONObject()
            .put("collectionState", "unavailable")
            .put("terminalReason", "")
            .put("checkedScope", "evidence-unavailable"));

    JSONObject value =
        new JSONObject()
            .put("attemptId", "failure-" + UUID.randomUUID())
            .put("engineId", "unknown")
            .put("launchPurpose", "unknown")
            .put("phase", "unknown")
            .put("originalError", bounded(resolvedDetail, 16384))
            .put("failedAt", "unavailable")
            .put("checkedAt", Instant.now().toString())
            .put("launch", launch)
            .put("exitCode", JSONObject.NULL)
            .put("exitHex", JSONObject.NULL)
            .put("statusName", "unavailable")
            .put("errorDomain", "unavailable")
            .put("exitObservation", "unavailable")
            .put("stdout", "")
            .put("stdoutOrigin", "unavailable")
            .put("stderr", "")
            .put("stdoutTruncated", false)
            .put("stderrTruncated", false)
            .put("sources", sources)
            .put("findings", new JSONArray())
            .put("collectionState", "unavailable")
            .put("outcome", "unavailable")
            .put("truncated", false);

    return new EngineStartupDiagnostic(value, DEFAULT_MAX_BYTES, ssh);
  }

  EngineStartupDiagnostic forAttempt(
      String id, JSONObject launch, int maxBytes, EngineStartupDiagnostics.Transport transport,
      boolean protectOutput) {
    JSONObject value = toJson();
    value
        .put("attemptId", id)
        .put("engineId", launch.getString("engineId"))
        .put("launchPurpose", launch.getString("launchPurpose"))
        .put("launch", launch);
    if (protectOutput) value.put("originalError", "");
    return new EngineStartupDiagnostic(value, maxBytes, ssh || transport == EngineStartupDiagnostics.Transport.SSH);
  }

  static String renderCommand(List<String> command) {
    // Preserve argv boundaries so redaction cannot expose the suffix of a quoted secret.
    StringBuilder text = new StringBuilder();
    for (String argument : command) {
      if (text.length() > 0) text.append(' ');
      text.append('"').append(argument.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
    }
    return text.toString();
  }

  EngineStartupDiagnostic(JSONObject value, int maxBytes) {
    this(value, maxBytes, false);
  }

  /**
   * Every shared consumer reads this snapshot. SSH is an allow-list projection, so a future local
   * detail field cannot silently copy remote command or output text into a log or attachment.
   */
  private static JSONObject sshMetadata(JSONObject value) {
    JSONObject result =
        new JSONObject(
            value,
            "attemptId",
            "engineId",
            "launchPurpose",
            "failedAt",
            "checkedAt",
            "exitCode",
            "exitHex",
            "statusName",
            "errorDomain",
            "exitObservation",
            "collectionState",
            "stdoutOrigin",
            "stdoutTruncated",
            "stderrTruncated",
            "truncated");
    JSONObject launch =
        new JSONObject(
            value.getJSONObject("launch"),
            "engineId",
            "launchPurpose",
            "startedAt",
            "environmentState",
            "local",
            "platform",
            "pid",
            "readerIncarnation");
    JSONObject sources = new JSONObject();
    for (String name : List.of("basic", "process-tail")) {
      JSONObject source = value.getJSONObject("sources").optJSONObject(name);
      if (source != null)
        sources.put(name, new JSONObject(source, "collectionState", "terminalReason"));
    }
    return result
        .put("phase", sshPhase(value.optString("phase")))
        .put("launch", launch.put("transport", "ssh"))
        .put("sources", sources)
        .put("findings", new JSONArray())
        .put(
            "outcome",
            "collecting".equals(value.optString("collectionState")) ? "collecting" : "unavailable")
        .put("originalError", "")
        .put("stdout", value.optString("stdout").isEmpty() ? "" : "[SSH stdout omitted]")
        .put("stderr", value.optString("stderr").isEmpty() ? "" : "[SSH stderr omitted]");
  }

  static String sshPhase(String phase) {
    if (phase == null) return "unknown";
    return switch (phase) {
      case "remote-connect",
          "process-create",
          "runtime-preflight",
          "startup-exit",
          "startup-handshake",
          "startup-output",
          "startup-timeout" ->
          phase;
      default -> "unknown";
    };
  }

  EngineStartupDiagnostic(JSONObject value, int maxBytes, boolean ssh) {
    this.ssh = ssh;
    JSONObject bounded = ssh ? sshMetadata(value) : new JSONObject(value.toString());
    // Identity and original status outrank optional detail when a policy limit is reached.
    for (String field : List.of("findings", "stdout", "stderr", "launch", "originalError")) {
      if (bytes(bounded.toString()) <= maxBytes) break;
      bounded.put("truncated", true);
      if (field.equals("launch")) {
        JSONObject launch = bounded.getJSONObject(field);
        bounded.put(
            "launch",
            new JSONObject()
                .put("environmentState", launch.getString("environmentState"))
                .put("startedAt", launch.getString("startedAt"))
                .put("platform", launch.getString("platform"))
                .put("truncated", true));
      } else if (field.equals("findings")) {
        bounded.put(field, new JSONArray());
      } else {
        bounded.put(field, "[truncated]");
      }
    }
    if (bytes(bounded.toString()) > maxBytes) {
      JSONObject sources = bounded.getJSONObject("sources");
      for (String key : sources.keySet())
        sources.getJSONObject(key).put("checkedScope", "[truncated]");
    }
    for (String field : List.of("phase", "launchPurpose")) {
      if (bytes(bounded.toString()) <= maxBytes) break;
      bounded.put(field, bounded(bounded.optString(field), 32));
    }
    json = bounded.toString();
    attemptId = bounded.getString("attemptId");
    engineId = bounded.getString("engineId");
    sizeBytes = bytes(json);
  }

  public String attemptId() {
    return attemptId;
  }

  public String engineId() {
    return engineId;
  }

  public JSONObject toJson() {
    return new JSONObject(json);
  }

  public int sizeBytes() {
    return sizeBytes;
  }

  public String shareText() {
    return new ExportSanitizer().sanitizeJsonObject(toJson()).toString(2);
  }

  public static String windowsStatus(int code) {
    return switch (code) {
      case 0xC0000135 -> "STATUS_DLL_NOT_FOUND";
      case 0xC000007B -> "STATUS_INVALID_IMAGE_FORMAT";
      case 0xC0000139 -> "STATUS_ENTRYPOINT_NOT_FOUND";
      case 0xC0000142 -> "STATUS_DLL_INIT_FAILED";
      case 0xC000001D -> "STATUS_ILLEGAL_INSTRUCTION";
      case 0xC0000005 -> "STATUS_ACCESS_VIOLATION";
      default -> "unknown";
    };
  }

  static int bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8).length;
  }

  static String bounded(String text, int bytes) {
    return ObservationText.boundedUtf8(text == null ? "" : text, bytes, Integer.MAX_VALUE);
  }
}
