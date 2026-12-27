package featurecat.lizzie.util.katago;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.util.katago.CudaKernelOptions.Int8Decision;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The checks behind the experimental INT8 opt-in for bundled KataGo CUDA engines.
 *
 * <p>INT8 goes into a launch only when every check passes and anything unknown blocks it: Windows,
 * an NVIDIA driver at {@value #MIN_DRIVER_VERSION} or newer, every detected GPU at an allowed
 * compute capability (only 8.9 was measured), a probe of this engine and model that showed both
 * INT8 lines and the expected CUDA graphs state, and no disable marker for this engine, driver and
 * GPUs. A failure seen later in a run (an engine error line, or an analysis value no board can
 * produce) writes the disable marker, so the next start runs without INT8.
 */
public final class CudaInt8Support {
  /**
   * The oldest Windows driver the opt-in accepts, not one confirmed to be free of INT8 failures.
   * With INT8 and CUDA graphs, KataGo's {@code testgpuerror} failed 9 of 325 quick runs on 610.88
   * and 0 of 400 on 616.92 with the model {@code s12382M}. On 616.92 it also failed 1 of 15 later
   * runs, full and quick, mostly with {@code s12652M}, with a build of upstream's unmerged INT8
   * pull request (2026-12-24). All runs were on one RTX 4090 PC; the cause is not known.
   */
  public static final String MIN_DRIVER_VERSION = "616.92";

  /** Test hook: GPU compute capabilities, comma separated ("8.9,8.6"), or "none". */
  public static final String COMPUTE_CAPABILITIES_PROPERTY =
      "lizzie.cuda.nvidiaComputeCapabilities";

  /**
   * How long an engine that died during an INT8 launch waits for its stderr reader before it
   * recovers or closes the stream: the failure line can be the last thing the engine wrote.
   */
  public static final long FAILURE_STDERR_SETTLE_MILLIS = 1000L;

  static final int MIN_DRIVER_MAJOR = 616;
  static final int MIN_DRIVER_MINOR = 92;
  static final Set<String> ALLOWED_COMPUTE_CAPABILITIES = Set.of("8.9");

  static final String OPTIONS_DIRECTORY = "katago-cuda-options";
  static final String CAPABILITY_FILE = "int8-capability-v2.txt";
  static final String DISABLED_FILE = "int8-disabled-v2.txt";
  static final int MAX_EVIDENCE_LENGTH = 180;
  private static final int MAX_STORED_LINES = 16;

  // Up to KataGo a51f2e03 INT8 covers the two kinds of projections separately, and an engine that
  // cannot run it stops. From KG-next's KataGo pull request 107 one line covers the whole model, and
  // an engine that cannot run it says why and goes on in FP16. Both generations are in use.
  // The colon keeps the name of a model or folder, which the engine also logs, from reading as one
  // of the lines that turn INT8 on: Windows, where INT8 can turn on, allows no colon in a name.
  static final String QKV_LINE = ": using INT8 for attention QKV projections";
  static final String FFN_LINE = ": using INT8 for transformer FFN projections";
  static final String GRAPHS_LINE = ": using CUDA graphs for forward passes";
  static final String KERNELS_UNUSABLE = "INT8 kernels are not usable here";
  static final String NO_CUTLASS = "compiled without CUTLASS";
  static final String ATTENTION_SHAPE_REJECTED = "INT8 does not support this attention shape";
  static final String FFN_SHAPE_REJECTED = "INT8 does not support this FFN shape";
  static final String BLOCKS_LINE = ": using INT8 for transformer blocks";
  static final String NOT_USED = "not using INT8, since ";
  static final String BUILD_WITHOUT_INT8 = "ignoring cudaUseInt8 = true";
  // From the end of the log's time stamp on: the engine also logs text the user typed, such as the
  // answer to "version".
  static final String CALIBRATION_FAILED = ": WARNING: Cuda backend: INT8 calibration failed: ";

  private static final Pattern WINDOWS_DRIVER = Pattern.compile("^(\\d+)\\.(\\d+)$");
  private static final Pattern COMPUTE_CAPABILITY = Pattern.compile("^\\d+\\.\\d+$");
  private static final Object FILE_LOCK = new Object();

  private CudaInt8Support() {}

  /** One detected NVIDIA GPU; an empty compute capability means it is unknown. */
  public record Gpu(String name, String computeCapability) {
    public Gpu {
      name = name == null ? "" : name.trim();
      computeCapability = computeCapability == null ? "" : computeCapability.trim();
    }
  }

  /** The driver and GPUs one process detected; an empty driver or GPU list means unknown. */
  public record Hardware(String driverVersion, List<Gpu> gpus) {
    public Hardware {
      driverVersion = driverVersion == null ? "" : driverVersion.trim();
      gpus = gpus == null ? List.of() : List.copyOf(gpus);
    }

    /** The GPUs as the signatures name them: {@code name:cc;name:cc}. */
    String signatureText() {
      StringBuilder text = new StringBuilder();
      for (Gpu gpu : gpus) {
        if (text.length() > 0) text.append(';');
        text.append(gpu.name().replace('|', '/').replace(';', ',')).append(':');
        text.append(gpu.computeCapability().isEmpty() ? "?" : gpu.computeCapability());
      }
      return text.toString();
    }
  }

  /**
   * Parses the {@link #COMPUTE_CAPABILITIES_PROPERTY} test hook. "none" means no GPU was found; a
   * value that is not a compute capability is kept as unknown.
   */
  public static List<Gpu> parseComputeCapabilities(String configured) {
    if (configured == null || configured.trim().isEmpty()) return List.of();
    if ("none".equalsIgnoreCase(configured.trim())) return List.of();
    List<Gpu> gpus = new ArrayList<>();
    int index = 0;
    for (String part : configured.split(",")) {
      String value = part.trim();
      gpus.add(new Gpu("test-gpu-" + index++, COMPUTE_CAPABILITY.matcher(value).matches() ? value : ""));
    }
    return gpus;
  }

  /**
   * Returns the decision the driver and GPU checks force, or {@code null} when both pass. The
   * operating system is checked by the caller.
   */
  public static Int8Decision gate(Hardware hardware) {
    if (hardware == null) return Int8Decision.OFF_DRIVER_UNKNOWN;
    Int8Decision driver = driverGate(hardware.driverVersion());
    return driver != null ? driver : gpuGate(hardware.gpus());
  }

  /** The driver check alone: {@code null} when it passes. */
  static Int8Decision driverGate(String driverVersion) {
    Matcher driver = WINDOWS_DRIVER.matcher(driverVersion == null ? "" : driverVersion.trim());
    if (!driver.matches()) return Int8Decision.OFF_DRIVER_UNKNOWN;
    int major;
    int minor;
    try {
      major = Integer.parseInt(driver.group(1));
      minor = Integer.parseInt(driver.group(2));
    } catch (NumberFormatException overflow) {
      return Int8Decision.OFF_DRIVER_UNKNOWN;
    }
    if (major < MIN_DRIVER_MAJOR || (major == MIN_DRIVER_MAJOR && minor < MIN_DRIVER_MINOR)) {
      return Int8Decision.OFF_DRIVER;
    }
    return null;
  }

  /** The GPU check alone: {@code null} when every GPU is known and allowed. */
  static Int8Decision gpuGate(List<Gpu> gpus) {
    if (gpus == null || gpus.isEmpty()) return Int8Decision.OFF_GPU_UNKNOWN;
    boolean unknown = false;
    for (Gpu gpu : gpus) {
      if (gpu.computeCapability().isEmpty()) {
        unknown = true;
      } else if (!ALLOWED_COMPUTE_CAPABILITIES.contains(gpu.computeCapability())) {
        return Int8Decision.OFF_GPU;
      }
    }
    return unknown ? Int8Decision.OFF_GPU_UNKNOWN : null;
  }

  /** The last INT8 decision of each launch purpose in this process, for the diagnostic bundle. */
  private record LastDecision(Int8Decision decision, long decidedAtMillis) {}

  private static final Map<String, LastDecision> LAST_DECISIONS = new ConcurrentHashMap<>();

  /**
   * Failures recorded in this session, by runtime folder. A failure turns INT8 off at once and
   * stays in force until "check now / retry" or the end of the session, even when its marker
   * cannot be saved.
   */
  private static final Map<String, Map<String, DisableMarker>> SESSION_MARKERS =
      new ConcurrentHashMap<>();

  /** Remembers the INT8 decision a launch of {@code purpose} made. */
  public static void recordDecision(String purpose, Int8Decision decision) {
    if (purpose == null || decision == null) return;
    LAST_DECISIONS.put(purpose, new LastDecision(decision, System.currentTimeMillis()));
  }

  /**
   * The {@code snapshots/katago-cuda-options.json} entry of the diagnostic bundle: the switches,
   * each gate's result on the GPUs this process detected, the last decision of each launch
   * purpose, the stored probe results and the disable markers. Signatures name files, so only a
   * short hash of each goes out.
   */
  public static JSONObject diagnosticSnapshot(Optional<Hardware> detected) {
    JSONObject snapshot = new JSONObject();
    if (Lizzie.config != null) {
      snapshot.put(
          "settings",
          new JSONObject()
              .put(CudaKernelOptions.FUSED_FFN_DISABLED_KEY, Lizzie.config.katagoCudaFusedFfnDisabled)
              .put(CudaKernelOptions.INT8_EXPERIMENTAL_KEY, Lizzie.config.katagoCudaInt8Experimental)
              .put(
                  CudaKernelOptions.INT8_GRAPHS_KEY,
                  Lizzie.config.katagoCudaInt8GraphsOff
                      ? CudaKernelOptions.INT8_GRAPHS_OFF
                      : CudaKernelOptions.INT8_GRAPHS_ENGINE_DEFAULT));
    }
    JSONObject gates =
        new JSONObject()
            .put("minDriverVersion", MIN_DRIVER_VERSION)
            .put(
                "allowedComputeCapabilities",
                new JSONArray(new java.util.TreeSet<>(ALLOWED_COMPUTE_CAPABILITIES)));
    String os = System.getProperty("os.name", "");
    gates.put(
        "platform",
        os.toLowerCase(Locale.ROOT).contains("windows") ? "pass" : Int8Decision.OFF_PLATFORM.name());
    if (detected != null && detected.isPresent()) {
      Hardware hardware = detected.get();
      JSONArray gpus = new JSONArray();
      for (Gpu gpu : hardware.gpus()) {
        gpus.put(
            new JSONObject()
                .put("name", gpu.name())
                .put("computeCapability", gpu.computeCapability()));
      }
      Int8Decision driver = driverGate(hardware.driverVersion());
      Int8Decision gpu = gpuGate(hardware.gpus());
      gates
          .put("hardware", "detected")
          .put("driverVersion", hardware.driverVersion())
          .put("gpus", gpus)
          .put("driver", driver == null ? "pass" : driver.name())
          .put("gpu", gpu == null ? "pass" : gpu.name());
    } else {
      gates.put("hardware", "not-detected");
    }
    snapshot.put("gates", gates);
    JSONObject decisions = new JSONObject();
    for (Map.Entry<String, LastDecision> entry : new java.util.TreeMap<>(LAST_DECISIONS).entrySet()) {
      decisions.put(
          entry.getKey(),
          new JSONObject()
              .put("decision", entry.getValue().decision().name())
              .put("decidedAtMillis", entry.getValue().decidedAtMillis()));
    }
    snapshot.put("lastDecisions", decisions);
    JSONArray probes = new JSONArray();
    for (StoredProbe probe : storedProbes()) {
      probes.put(
          new JSONObject()
              .put("signatureId", signatureId(probe.signature()))
              .put("verdict", probe.verdict().name())
              .put("expectedGraphs", probe.expectedGraphs())
              .put("graphsLineSeen", probe.graphsLineSeen())
              .put("checkedAtMillis", probe.checkedAtMillis())
              .put("evidence", probe.evidence()));
    }
    snapshot.put("probes", probes);
    JSONArray markers = new JSONArray();
    for (DisableMarker marker : disableMarkers()) {
      markers.put(
          new JSONObject()
              .put("signatureId", signatureId(marker.signature()))
              .put("reason", marker.reason().name())
              .put("disabledAtMillis", marker.disabledAtMillis())
              .put("evidence", marker.evidence()));
    }
    snapshot.put("disableMarkers", markers);
    return snapshot;
  }

  /** A short, stable id for a signature, which itself names local files. */
  static String signatureId(String signature) {
    try {
      byte[] digest =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest((signature == null ? "" : signature).getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder();
      for (int i = 0; i < 6; i++) hex.append(String.format(Locale.ROOT, "%02x", digest[i]));
      return hex.toString();
    } catch (java.security.NoSuchAlgorithmException unavailable) {
      return "";
    }
  }

  /** What one INT8 probe of an engine and model showed. */
  public enum ProbeVerdict {
    SUPPORTED(Int8Decision.ACTIVE),
    UNSUPPORTED_GPU_OR_BUILD(Int8Decision.OFF_ENGINE),
    UNSUPPORTED_BUILD(Int8Decision.OFF_ENGINE),
    NOT_APPLICABLE_MODEL(Int8Decision.OFF_MODEL),
    UNSUPPORTED_SETTINGS(Int8Decision.OFF_SETTINGS),
    NO_GRAPHS(Int8Decision.OFF_NO_GRAPHS),
    GRAPHS_MISMATCH(Int8Decision.OFF_GRAPHS_MISMATCH),
    UNCONFIRMED(Int8Decision.OFF_UNCONFIRMED),
    FAILED(Int8Decision.OFF_FAILED);

    private final Int8Decision decision;

    ProbeVerdict(Int8Decision decision) {
      this.decision = decision;
    }

    public Int8Decision decision() {
      return decision;
    }
  }

  /** One probe's verdict with the facts it was read from. */
  public record ProbeOutcome(
      ProbeVerdict verdict, boolean expectedGraphs, boolean graphsLineSeen, String evidence) {
    public ProbeOutcome {
      evidence = evidence == null ? "" : evidence;
    }
  }

  /**
   * Classifies an INT8 probe ({@code katago benchmark} with {@code cudaUseInt8=true}, stdout and
   * stderr merged). The rows are checked from the top: the two engine rejections end the run with
   * {@code ERROR: NN server thread failed: } and an abnormal exit, so they come before the
   * generic failure row.
   *
   * @param finished whether the probe exited before its time limit
   * @param exitCode the exit code, when finished
   * @param throughput whether the benchmark reported a usable throughput
   * @param parserFailure whether the benchmark parser saw a failure line of its own
   * @param expectGraphs the CUDA graphs state the launch should have
   */
  public static ProbeOutcome classifyProbe(
      String output,
      boolean finished,
      int exitCode,
      boolean throughput,
      boolean parserFailure,
      boolean expectGraphs) {
    String text = output == null ? "" : output;
    boolean qkv = text.contains(QKV_LINE);
    boolean ffn = text.contains(FFN_LINE);
    boolean graphs = text.contains(GRAPHS_LINE);
    if (text.contains(KERNELS_UNUSABLE)) {
      return outcome(ProbeVerdict.UNSUPPORTED_GPU_OR_BUILD, expectGraphs, graphs, lineWith(text, KERNELS_UNUSABLE));
    }
    if (text.contains(NO_CUTLASS)) {
      return outcome(ProbeVerdict.UNSUPPORTED_BUILD, expectGraphs, graphs, lineWith(text, NO_CUTLASS));
    }
    Optional<String> failureLine = firstFailureLine(text);
    boolean success =
        finished && exitCode == 0 && throughput && !parserFailure && failureLine.isEmpty();
    if (success) {
      // Each NN server thread logs its own line, so one that does not use INT8 decides.
      String notUsed = lineWith(text, NOT_USED);
      if (notUsed.isEmpty()) notUsed = lineWith(text, BUILD_WITHOUT_INT8);
      if (!notUsed.isEmpty()) {
        return outcome(notUsedVerdict(notUsed), expectGraphs, graphs, notUsed);
      }
      if (text.contains(BLOCKS_LINE) || (qkv && ffn)) {
        if (graphs == expectGraphs) {
          return outcome(ProbeVerdict.SUPPORTED, expectGraphs, graphs, "");
        }
        return outcome(
            expectGraphs ? ProbeVerdict.NO_GRAPHS : ProbeVerdict.GRAPHS_MISMATCH,
            expectGraphs,
            graphs,
            "");
      }
      boolean shapeRejected =
          text.contains(ATTENTION_SHAPE_REJECTED) || text.contains(FFN_SHAPE_REJECTED);
      if (shapeRejected) {
        String evidence = lineWith(text, ATTENTION_SHAPE_REJECTED);
        if (evidence.isEmpty()) evidence = lineWith(text, FFN_SHAPE_REJECTED);
        return outcome(ProbeVerdict.NOT_APPLICABLE_MODEL, expectGraphs, graphs, evidence);
      }
      if (!qkv && !ffn) {
        return outcome(ProbeVerdict.UNCONFIRMED, expectGraphs, graphs, "");
      }
    }
    String evidence =
        failureLine.orElseGet(
            () -> !finished ? "probe timed out" : lastNonBlankLine(text));
    return outcome(ProbeVerdict.FAILED, expectGraphs, graphs, evidence);
  }

  /** Why an engine that went on without INT8 did so; a reason not known here is unconfirmed. */
  private static ProbeVerdict notUsedVerdict(String line) {
    if (line.contains(BUILD_WITHOUT_INT8) || line.contains("this is a debug build")) {
      return ProbeVerdict.UNSUPPORTED_BUILD;
    }
    if (line.contains("it needs compute capability")) return ProbeVerdict.UNSUPPORTED_GPU_OR_BUILD;
    if (line.contains("it does not support the blocks of this neural net")) {
      return ProbeVerdict.NOT_APPLICABLE_MODEL;
    }
    if (line.contains("it needs FP16 and NHWC")
        || line.contains("FP16 is disabled")
        || line.contains("the config changes the attention kernels")
        || line.contains("it needs a neural net size of at most 19x19")) {
      return ProbeVerdict.UNSUPPORTED_SETTINGS;
    }
    return ProbeVerdict.UNCONFIRMED;
  }

  private static ProbeOutcome outcome(
      ProbeVerdict verdict, boolean expectedGraphs, boolean graphsLineSeen, String evidence) {
    return new ProbeOutcome(verdict, expectedGraphs, graphsLineSeen, sanitizeEvidence(evidence));
  }

  /** Why INT8 was turned off for an engine, driver and GPUs. */
  public enum FailureReason {
    STARTUP_REJECTED,
    RUNTIME_CUDA_ERROR,
    RUNTIME_NONFINITE,
    RUNTIME_IMPLAUSIBLE_VALUE,
    CALIBRATION_FAILED,
    PROBE_FAILED,
    BENCHMARK_FAILED
  }

  /**
   * Classifies one engine output line of a run that KG-next started with INT8. The first rule
   * that matches decides: the INT8 startup rejection, an INT8 calibration that failed for any reason
   * (the engine goes on in FP16), a CUDA error, a non-finite network output, then any other NN
   * server thread failure.
   */
  public static Optional<FailureReason> classifyFailureLine(String line) {
    if (line == null || line.isEmpty()) return Optional.empty();
    if (line.contains("cudaUseInt8=true but")) return Optional.of(FailureReason.STARTUP_REJECTED);
    if (line.contains(CALIBRATION_FAILED)) return Optional.of(FailureReason.CALIBRATION_FAILED);
    if (line.contains("CUDA Error, for") || line.contains("illegal memory access")) {
      return Optional.of(FailureReason.RUNTIME_CUDA_ERROR);
    }
    if (line.contains("Got nonfinite for")) return Optional.of(FailureReason.RUNTIME_NONFINITE);
    if (line.contains("ERROR: NN server thread failed")) {
      return Optional.of(FailureReason.RUNTIME_CUDA_ERROR);
    }
    return Optional.empty();
  }

  /** Returns the first line of {@code output} that {@link #classifyFailureLine} matches. */
  public static Optional<String> firstFailureLine(String output) {
    if (output == null || output.isEmpty()) return Optional.empty();
    for (String line : output.split("\\r?\\n|\\r")) {
      if (classifyFailureLine(line).isPresent()) return Optional.of(line);
    }
    return Optional.empty();
  }

  /**
   * Returns evidence when an analysis result from an INT8 engine holds a value no board can
   * produce: a score lead or mean beyond the board area plus komi plus one, or a winrate outside 0
   * to 100 percent or not finite. A corrupted network output that stays finite passes KataGo's own
   * check; mixed into the search, it drives the root and that move's mean far past this bound.
   *
   * @param winratePercent root winrate in percent, or NaN when the result has none
   * @param rootScore root score lead or mean, or NaN when the result has none
   */
  public static Optional<String> implausibleValue(
      List<MoveData> moves,
      double winratePercent,
      double rootScore,
      int boardWidth,
      int boardHeight,
      double komi) {
    double bound = scoreBound(boardWidth, boardHeight, komi);
    if (!Double.isNaN(winratePercent) && !plausibleWinrate(winratePercent)) {
      return Optional.of("root winrate " + winratePercent);
    }
    if (!Double.isNaN(rootScore) && !plausibleScore(rootScore, bound)) {
      return Optional.of("root score " + rootScore + " beyond " + bound);
    }
    if (moves != null) {
      for (MoveData move : moves) {
        if (move == null) continue;
        if (!plausibleWinrate(move.winrate)) {
          return Optional.of("move " + move.coordinate + " winrate " + move.winrate);
        }
        if (!plausibleScore(move.scoreMean, bound)) {
          return Optional.of(
              "move " + move.coordinate + " score " + move.scoreMean + " beyond " + bound);
        }
      }
    }
    return Optional.empty();
  }

  static double scoreBound(int boardWidth, int boardHeight, double komi) {
    double area = Math.max(1, boardWidth) * (double) Math.max(1, boardHeight);
    return area + (Double.isFinite(komi) ? Math.abs(komi) : 0.0) + 1.0;
  }

  private static boolean plausibleWinrate(double percent) {
    return Double.isFinite(percent) && percent >= 0.0 && percent <= 100.0;
  }

  private static boolean plausibleScore(double score, double bound) {
    return Double.isFinite(score) && Math.abs(score) <= bound;
  }

  /** As below, for a command with one configuration file that includes no other file. */
  public static String probeSignature(
      Path engine,
      Path model,
      Path config,
      String normalizedDriver,
      Hardware hardware,
      List<String> overrides) {
    return probeSignature(engine, model, List.of(config), normalizedDriver, hardware, overrides);
  }

  /**
   * The key of a probe result: the engine, the model, every configuration file KataGo reads (the
   * {@code -config} files in order and the files they include), the driver and GPUs, and the
   * {@code -override-config} values the probe ran with, as the launch passes them. A change to any
   * of them runs the probe again. So does a new version at its start, which goes up when {@link
   * #classifyProbe} reads the same output differently; {@link #disableSignature} has its own.
   */
  public static String probeSignature(
      Path engine,
      Path model,
      List<Path> configFiles,
      String normalizedDriver,
      Hardware hardware,
      List<String> overrides) {
    StringBuilder signature = new StringBuilder("v3");
    appendFile(signature, "engine", engine);
    appendFile(signature, "model", model);
    appendFile(signature, "config", configFiles.isEmpty() ? null : configFiles.get(0));
    // A key without these is the key of the first file alone, as before more were read.
    for (Path more : configFiles.subList(Math.min(1, configFiles.size()), configFiles.size())) {
      appendFile(signature, "config+", more);
    }
    signature.append("|driver=").append(normalizedDriver == null ? "" : normalizedDriver);
    signature.append("|gpus=").append(hardware == null ? "" : hardware.signatureText());
    signature.append(CudaKernelOptions.probeSignatureSuffix(overrides));
    return signature.toString();
  }

  /**
   * The key of a disable marker: the engine, driver and GPUs. The model is not part of it, so a
   * failure turns INT8 off for every model on that engine, driver and GPU set.
   */
  public static String disableSignature(Path engine, String normalizedDriver, Hardware hardware) {
    StringBuilder signature = new StringBuilder("v2");
    appendFile(signature, "engine", engine);
    signature.append("|driver=").append(normalizedDriver == null ? "" : normalizedDriver);
    signature.append("|gpus=").append(hardware == null ? "" : hardware.signatureText());
    return signature.toString();
  }

  private static void appendFile(StringBuilder signature, String name, Path path) {
    signature.append('|').append(name).append('=');
    if (path == null) {
      signature.append("missing");
      return;
    }
    Path normalized = path.toAbsolutePath().normalize();
    signature.append(normalized);
    try {
      signature.append(':').append(Files.size(normalized));
      signature.append(':').append(Files.getLastModifiedTime(normalized).toMillis());
    } catch (IOException missing) {
      signature.append(":0:0");
    }
  }

  /** A stored probe result. */
  public record StoredProbe(
      String signature,
      ProbeVerdict verdict,
      boolean expectedGraphs,
      boolean graphsLineSeen,
      long checkedAtMillis,
      String evidence) {}

  /** A stored disable marker. */
  public record DisableMarker(
      String signature, FailureReason reason, long disabledAtMillis, String evidence) {}

  /** Returns the stored probe result for {@code signature}, if any. */
  public static Optional<StoredProbe> storedProbe(String signature) {
    for (StoredProbe probe : storedProbes()) {
      if (probe.signature().equals(signature)) return Optional.of(probe);
    }
    return Optional.empty();
  }

  /** Returns every stored probe result, newest last. */
  public static List<StoredProbe> storedProbes() {
    List<StoredProbe> probes = new ArrayList<>();
    for (String[] fields : readLines(CAPABILITY_FILE, 6)) {
      try {
        probes.add(
            new StoredProbe(
                fields[0],
                ProbeVerdict.valueOf(fields[1]),
                "on".equals(fields[2]),
                "yes".equals(fields[3]),
                Long.parseLong(fields[4]),
                fields[5]));
      } catch (RuntimeException invalid) {
        // A line this version cannot read is skipped; the probe runs again.
      }
    }
    return probes;
  }

  /**
   * Keeps the outcome of a probe that just ran. A failed probe first turns INT8 off for the
   * engine, driver and GPUs of {@code disableSignature}, which holds for this session before it is
   * saved (see {@link #writeDisableMarker}), so a stored pass for another model on them cannot
   * turn INT8 back on; then the outcome is stored for {@code signature}. Each is attempted even
   * when the other cannot be saved, and the first failure is thrown after both.
   */
  public static void recordProbe(String signature, String disableSignature, ProbeOutcome outcome)
      throws IOException {
    IOException unsaved = null;
    if (outcome.verdict() == ProbeVerdict.FAILED) {
      try {
        writeDisableMarker(disableSignature, FailureReason.PROBE_FAILED, outcome.evidence());
      } catch (IOException markerUnsaved) {
        unsaved = markerUnsaved;
      }
    }
    try {
      storeProbe(signature, outcome);
    } catch (IOException resultUnsaved) {
      if (unsaved == null) unsaved = resultUnsaved;
      else unsaved.addSuppressed(resultUnsaved);
    }
    if (unsaved != null) throw unsaved;
  }

  /**
   * Stores a probe result for {@code signature}, replacing an older one with the same key. A probe
   * that just ran keeps its outcome with {@link #recordProbe}, which also turns INT8 off after a
   * failure.
   */
  public static void storeProbe(String signature, ProbeOutcome outcome) throws IOException {
    String line =
        String.join(
            "\t",
            signature,
            outcome.verdict().name(),
            outcome.expectedGraphs() ? "on" : "off",
            outcome.graphsLineSeen() ? "yes" : "no",
            String.valueOf(System.currentTimeMillis()),
            sanitizeEvidence(outcome.evidence()));
    replaceLine(CAPABILITY_FILE, signature, line);
  }

  /** Returns the disable marker for {@code signature}, if any. */
  public static Optional<DisableMarker> disableMarker(String signature) {
    for (DisableMarker marker : disableMarkers()) {
      if (marker.signature().equals(signature)) return Optional.of(marker);
    }
    return Optional.empty();
  }

  /**
   * Returns every disable marker: the stored ones, newest last, then the ones this session
   * recorded but could not save.
   */
  public static List<DisableMarker> disableMarkers() {
    List<DisableMarker> markers = storedDisableMarkers();
    for (DisableMarker recorded : sessionMarkers().values()) {
      if (markers.stream().noneMatch(marker -> marker.signature().equals(recorded.signature())))
        markers.add(recorded);
    }
    return markers;
  }

  private static List<DisableMarker> storedDisableMarkers() {
    List<DisableMarker> markers = new ArrayList<>();
    for (String[] fields : readLines(DISABLED_FILE, 4)) {
      try {
        markers.add(
            new DisableMarker(
                fields[0],
                FailureReason.valueOf(fields[1]),
                Long.parseLong(fields[2]),
                fields[3]));
      } catch (RuntimeException invalid) {
        // Skip a line this version cannot read.
      }
    }
    return markers;
  }

  /**
   * Turns INT8 off for an engine, driver and GPU set. Keeps the first reason when a marker for the
   * same key exists, so one failure that prints several lines is reported by its first line.
   *
   * <p>The marker takes effect for this session before it is saved. When saving fails this
   * throws, and INT8 still stays off until the session ends; the caller tells the user that it
   * may come back after a restart.
   */
  public static void writeDisableMarker(String signature, FailureReason reason, String evidence)
      throws IOException {
    synchronized (FILE_LOCK) {
      // Held here even after holdDisableMarker: "check now / retry" may have cleared it since.
      DisableMarker marker =
          hold(
              new DisableMarker(
                  signature, reason, System.currentTimeMillis(), sanitizeEvidence(evidence)));
      for (DisableMarker stored : storedDisableMarkers()) {
        if (stored.signature().equals(signature)) return;
      }
      String line =
          String.join(
              "\t",
              signature,
              marker.reason().name(),
              String.valueOf(marker.disabledAtMillis()),
              marker.evidence());
      replaceLine(DISABLED_FILE, signature, line);
    }
  }

  /**
   * Turns INT8 off for an engine, driver and GPU set for this session at once, without waiting for
   * a marker being saved; {@link #writeDisableMarker} then saves it. A caller that makes a failure
   * visible to other threads before saving its marker holds the marker first, so that a launch
   * deciding on that failure finds INT8 off before it could probe. Keeps the first reason.
   */
  public static void holdDisableMarker(String signature, FailureReason reason, String evidence) {
    hold(
        new DisableMarker(
            signature, reason, System.currentTimeMillis(), sanitizeEvidence(evidence)));
  }

  /** Makes {@code marker} this session's for its key unless one is there; returns the one there. */
  private static DisableMarker hold(DisableMarker marker) {
    DisableMarker first = sessionMarkers().putIfAbsent(marker.signature(), marker);
    return first == null ? marker : first;
  }

  private static Map<String, DisableMarker> sessionMarkers() {
    Path directory = optionsDirectory();
    // Without a runtime folder there is no bundled launch for a marker to keep INT8 off for.
    if (directory == null) return new ConcurrentHashMap<>();
    return SESSION_MARKERS.computeIfAbsent(
        directory.toAbsolutePath().normalize().toString(), ignored -> new ConcurrentHashMap<>());
  }

  /**
   * Clears every disable marker and stored probe result ("check now / retry"), so the next start
   * probes again.
   */
  public static void clearStoredState() throws IOException {
    synchronized (FILE_LOCK) {
      sessionMarkers().clear();
      Path directory = optionsDirectory();
      if (directory == null) return;
      Files.deleteIfExists(directory.resolve(DISABLED_FILE));
      Files.deleteIfExists(directory.resolve(CAPABILITY_FILE));
    }
  }

  /**
   * Forgets every stored probe result, keeping the disable markers: an engine rejected INT8 at
   * start after a probe had found it supported, so the GPU or driver changed under that result.
   */
  public static void forgetStoredProbes() throws IOException {
    synchronized (FILE_LOCK) {
      Path directory = optionsDirectory();
      if (directory == null) return;
      Files.deleteIfExists(directory.resolve(CAPABILITY_FILE));
    }
  }

  /** The folder for the probe results and disable markers, or null without a runtime folder. */
  public static Path optionsDirectory() {
    if (Lizzie.config == null) return null;
    File runtime = Lizzie.config.getRuntimeWorkDirectory();
    return runtime == null ? null : runtime.toPath().resolve(OPTIONS_DIRECTORY);
  }

  private static List<String[]> readLines(String fileName, int fieldCount) {
    List<String[]> lines = new ArrayList<>();
    Path directory = optionsDirectory();
    if (directory == null) return lines;
    Path file = directory.resolve(fileName);
    List<String> raw;
    synchronized (FILE_LOCK) {
      if (!Files.isRegularFile(file)) return lines;
      try {
        raw = Files.readAllLines(file, StandardCharsets.UTF_8);
      } catch (IOException | RuntimeException unreadable) {
        return lines;
      }
    }
    for (String line : raw) {
      String[] fields = line.split("\t", -1);
      if (fields.length == fieldCount) lines.add(fields);
    }
    return lines;
  }

  private static void replaceLine(String fileName, String signature, String line)
      throws IOException {
    synchronized (FILE_LOCK) {
      Path directory = optionsDirectory();
      if (directory == null) throw new IOException("KataGo runtime folder is unavailable.");
      Files.createDirectories(directory);
      Path file = directory.resolve(fileName);
      List<String> kept = new ArrayList<>();
      if (Files.isRegularFile(file)) {
        for (String existing : Files.readAllLines(file, StandardCharsets.UTF_8)) {
          if (existing.isBlank()) continue;
          int tab = existing.indexOf('\t');
          String key = tab < 0 ? existing : existing.substring(0, tab);
          if (!key.equals(signature)) kept.add(existing);
        }
      }
      kept.add(line);
      while (kept.size() > MAX_STORED_LINES) kept.remove(0);
      Path temporary = file.resolveSibling(fileName + ".tmp");
      Files.writeString(temporary, String.join("\n", kept) + "\n", StandardCharsets.UTF_8);
      try {
        Files.move(
            temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException unsupported) {
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
      }
    }
  }

  /**
   * Returns one line of evidence safe to store and show: tabs and line breaks become spaces, file
   * paths become {@code <path>}, and the text is cut to {@value #MAX_EVIDENCE_LENGTH} characters.
   */
  public static String sanitizeEvidence(String evidence) {
    if (evidence == null) return "";
    String flat = evidence.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim();
    StringBuilder cleaned = new StringBuilder();
    for (String token : flat.split(" +")) {
      if (token.isEmpty()) continue;
      if (cleaned.length() > 0) cleaned.append(' ');
      cleaned.append(looksLikePath(token) ? "<path>" : token);
    }
    String text = cleaned.toString();
    return text.length() > MAX_EVIDENCE_LENGTH
        ? text.substring(0, MAX_EVIDENCE_LENGTH) + "..."
        : text;
  }

  private static boolean looksLikePath(String token) {
    return token.contains("\\")
        || token.matches("^[A-Za-z]:[/\\\\].*")
        || (token.startsWith("/") && token.indexOf('/', 1) > 0)
        || token.startsWith("~/");
  }

  private static String lineWith(String text, String needle) {
    for (String line : text.split("\\r?\\n|\\r")) {
      if (line.contains(needle)) return line;
    }
    return "";
  }

  private static String lastNonBlankLine(String text) {
    String[] lines = text.split("\\r?\\n|\\r");
    for (int i = lines.length - 1; i >= 0; i--) {
      if (!lines[i].isBlank()) return lines[i];
    }
    return "";
  }

  /** The display key for an INT8 decision's reason in the status line. */
  public static String reasonKey(Int8Decision decision) {
    return "AutoSetup.cudaInt8Status." + decision.name().toLowerCase(Locale.ROOT);
  }
}
