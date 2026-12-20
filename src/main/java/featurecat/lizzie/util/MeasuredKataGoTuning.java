package featurecat.lizzie.util;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.util.katago.CudaKernelOptions;
import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import featurecat.lizzie.util.katago.tuning.KataGoMeasuredFingerprint;
import featurecat.lizzie.util.katago.tuning.KataGoMeasuredReport;
import featurecat.lizzie.util.katago.tuning.KataGoMeasuredReport.Scene;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.swing.SwingUtilities;
import org.json.JSONObject;

/** Explicitly accepted, scene-scoped overlays, independent of legacy Apple/official profiles. */
public final class MeasuredKataGoTuning {
  public static final String KEY = "katago-measured-scenes-v1";

  private MeasuredKataGoTuning() {}

  public record Review(
      String entryId, String entryName, String command, KataGoMeasuredReport report) {}

  @FunctionalInterface
  interface Verification {
    void verify(EngineData entry, String command, KataGoMeasuredReport report) throws IOException;
  }

  public static Review review(String entryId, Path reportFile) throws IOException {
    return review(entryId, reportFile, MeasuredKataGoTuning::verifyFingerprint);
  }

  static Review review(String entryId, Path reportFile, Verification verification)
      throws IOException {
    requireWorker();
    if (Files.size(reportFile) > 1024 * 1024) throw new IOException("Report exceeds 1 MiB");
    KataGoMeasuredReport report =
        KataGoMeasuredReport.parse(new JSONObject(Files.readString(reportFile)));
    var assessment = report.assess();
    if (!assessment.eligible()) throw new IOException(String.join("\n", assessment.reasons()));
    EngineData entry = requireEntry(entryId);
    String command = commandFor(entry, report.scene());
    requireSupportedScene(entry, report.scene());
    verification.verify(entry, command, report);
    requireSupportedScene(requireEntry(entryId), report.scene());
    return new Review(entryId, entry.name, command, report);
  }

  /** Called only after the UI has explicitly confirmed this exact reviewed scene/report. */
  public static void apply(Review reviewed) throws IOException {
    apply(reviewed, MeasuredKataGoTuning::verifyFingerprint);
  }

  static void apply(Review reviewed, Verification verification) throws IOException {
    requireWorker();
    EngineData current = requireEntry(reviewed.entryId());
    if (!reviewed.command().equals(commandFor(current, reviewed.report().scene()))) {
      throw new IOException("Engine command changed after review");
    }
    if (!reviewed.report().assess().eligible())
      throw new IOException("Report no longer passes acceptance");
    requireSupportedScene(current, reviewed.report().scene());
    verification.verify(current, reviewed.command(), reviewed.report());
    synchronized (Utils.class) {
      ArrayList<EngineData> entries = Utils.getEngineData();
      EngineData target = find(entries, reviewed.entryId());
      requireSupportedScene(target, reviewed.report().scene());
      if (!reviewed.command().equals(commandFor(target, reviewed.report().scene()))) {
        throw new IOException("Engine command changed before commit");
      }
      if (target.threadPolicy == null) target.threadPolicy = new JSONObject();
      JSONObject scenes = target.threadPolicy.optJSONObject(KEY);
      scenes = scenes == null ? new JSONObject() : new JSONObject(scenes.toString());
      scenes.put(
          reviewed.report().scene().id(),
          new JSONObject()
              .put("schemaVersion", 1)
              .put("command", reviewed.command())
              .put("report", reviewed.report().toJson())
              .put("acceptedAt", System.currentTimeMillis()));
      target.threadPolicy.put(KEY, scenes);
      save(entries);
    }
  }

  public static boolean hasProfile(String entryId) {
    EngineData entry = EngineThreadPolicy.findSavedEntry(entryId);
    JSONObject scenes =
        entry == null || entry.threadPolicy == null ? null : entry.threadPolicy.optJSONObject(KEY);
    return scenes != null && !scenes.isEmpty();
  }

  public static void restore(String entryId) throws IOException {
    requireWorker();
    synchronized (Utils.class) {
      ArrayList<EngineData> entries = Utils.getEngineData();
      EngineData target = find(entries, entryId);
      if (target.threadPolicy != null) target.threadPolicy.remove(KEY);
      // Commands are never rewritten: removing overlays restores exactly the configured policies,
      // including any edits the user made after accepting a recommendation.
      save(entries);
    }
  }

  /** The report is checked against the CUDA kernel switches of the launch it is applied to. */
  public static List<String> applyLive(
      List<String> command, EngineData entry, CudaKernelOptions.Choice kernelChoice) {
    if (entry == null || entry.threadPolicy == null || SwingUtilities.isEventDispatchThread())
      return command;
    return applyOverlay(
        command,
        entry,
        entry.commands,
        Scene.LIVE,
        (checked, configured, report) ->
            verifyFingerprint(
                checked, configured, report, kernelChoice, true, () -> false, process -> {}));
  }

  public static List<String> applyWholeGame(List<String> command, String configuredCommand) {
    return applyWholeGame(command, configuredCommand, () -> false, process -> {});
  }

  /**
   * As above, for a launch that application exit can cancel. Each GPU query child goes to {@code
   * started}. A cancelled check throws CancellationException instead of returning the command.
   */
  static List<String> applyWholeGame(
      List<String> command,
      String configuredCommand,
      BooleanSupplier cancelled,
      Consumer<Process> started) {
    if (SwingUtilities.isEventDispatchThread() || Lizzie.config == null) return command;
    EngineData match = null;
    for (EngineData entry : Utils.getEngineData()) {
      JSONObject stored = stored(entry, Scene.WHOLE_GAME);
      if (stored != null && configuredCommand.equals(stored.optString("command"))) {
        if (match != null) return command;
        match = entry;
      }
    }
    if (match == null) return command;
    List<String> applied =
        applyOverlay(
            command,
            match,
            configuredCommand,
            Scene.WHOLE_GAME,
            // Not tied to one launch: the analysis engine decides INT8 when it starts, and this
            // check reads that stored decision without running a probe.
            (entry, configured, report) ->
                verifyFingerprint(
                    entry, configured, report, CudaKernelOptions.Choice.currentCached(), true,
                    cancelled, started));
    // The overlay keeps the command when it cannot verify the profile. Cancellation is not a
    // stale profile: a cancelled launch must not go on with that fallback command.
    if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
      throw new CancellationException("Whole-game profile check cancelled");
    return applied;
  }

  static List<String> applyOverlay(
      List<String> command,
      EngineData entry,
      String configured,
      Scene scene,
      Verification verification) {
    JSONObject stored = stored(entry, scene);
    if (stored == null
        || stored.optInt("schemaVersion") != 1
        || !configured.equals(stored.optString("command"))) return command;
    try {
      KataGoMeasuredReport report = KataGoMeasuredReport.parse(stored.getJSONObject("report"));
      if (report.scene() != scene || !report.assess().eligible()) return command;
      requireSupportedScene(entry, scene);
      verification.verify(entry, configured, report);
      requireSupportedScene(entry, scene);
      Map<String, String> overrides = new LinkedHashMap<>(report.candidateOverrides());
      if (scene == Scene.WHOLE_GAME) overrides.put("numSearchThreads", "");
      return KataGoCommandSpec.parse(command).withForcedOverrides(overrides);
    } catch (IOException | RuntimeException invalidated) {
      return command;
    }
  }

  private static JSONObject stored(EngineData entry, Scene scene) {
    JSONObject scenes =
        entry == null || entry.threadPolicy == null ? null : entry.threadPolicy.optJSONObject(KEY);
    return scenes == null ? null : scenes.optJSONObject(scene.id());
  }

  private static void requireSupportedScene(EngineData entry, Scene scene) throws IOException {
    if (entry.useJavaSSH) throw new IOException("Measured profiles require a local saved engine");
    if (scene != Scene.WHOLE_GAME) return;
    if (Lizzie.config == null || Lizzie.config.leelazConfig == null)
      throw new IOException("Whole-game analysis settings are unavailable");
    if (Lizzie.config.analysisReuseCurrentEngine)
      throw new IOException(
          "This whole-game report measures an independent analysis process; "
              + "reusing the current engine is not supported");
    if (Utils.getAnalysisEngineRemoteEngineData().useJavaSSH)
      throw new IOException(
          "This whole-game report measures local hardware; remote analysis through SSH "
              + "is not supported");
  }

  /** Review and acceptance: the profile is checked again when a launch applies it. */
  private static void verifyFingerprint(
      EngineData entry, String command, KataGoMeasuredReport report) throws IOException {
    verifyFingerprint(
        entry,
        command,
        report,
        CudaKernelOptions.Choice.currentCached(),
        false,
        () -> false,
        process -> {});
  }

  /**
   * @param forLaunch a launch applies the profile when this passes, so INT8 must be decided for
   *     it (see {@link #requireDecidedInt8})
   */
  private static void verifyFingerprint(
      EngineData entry,
      String command,
      KataGoMeasuredReport report,
      CudaKernelOptions.Choice kernelChoice,
      boolean forLaunch,
      BooleanSupplier cancelled,
      Consumer<Process> started)
      throws IOException {
    requireWorker();
    if (entry.useJavaSSH || !EngineThreadPolicy.isLocalKataGoCommand(command, false)) {
      throw new IOException("Measured profiles require a local KataGo engine");
    }
    EngineData inspected = new EngineData();
    inspected.id = entry.id;
    inspected.name = entry.name;
    inspected.commands = command;
    var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(inspected);
    if (forLaunch) {
      requireDecidedInt8(
          snapshot.enginePath,
          snapshot.sourceArguments,
          kernelChoice,
          report.scene() == Scene.LIVE
              ? KataGoRuntimeHelper.LaunchPurpose.MAIN_GTP
              : KataGoRuntimeHelper.LaunchPurpose.ANALYSIS);
    }
    var hardware = NvidiaGpuDetector.detectBestGpu(cancelled, started);
    if (!hardware.detected || hardware.gpus.size() != 1)
      throw new IOException("A single measured NVIDIA GPU is required");
    List<String> effectiveCommand =
        KataGoRuntimeHelper.prepareBundledLaunchCommand(
            snapshot.sourceArguments,
            snapshot.enginePath,
            KataGoRuntimeHelper.LaunchPurpose.MAIN_GTP,
            snapshot.commandVisibility(),
            kernelChoice,
            cancelled,
            started);
    if (report.scene() == Scene.LIVE) {
      EngineData withoutMeasured =
          Utils.engineDataFromJson(Utils.engineDataToJson(entry), entry.index);
      if (withoutMeasured.threadPolicy != null) withoutMeasured.threadPolicy.remove(KEY);
      effectiveCommand =
          KataGoRuntimeHelper.applyEntryLaunchPolicy(
              effectiveCommand, snapshot.enginePath, withoutMeasured, kernelChoice);
    } else {
      effectiveCommand =
          Utils.splitCommand(
              KataGoRuntimeHelper.optimizeAnalysisEngineCommand(
                  command, report.budget(), false, false, cancelled, started));
      effectiveCommand =
          KataGoRuntimeHelper.prepareBundledLaunchCommand(
              effectiveCommand,
              snapshot.enginePath,
              KataGoRuntimeHelper.LaunchPurpose.ANALYSIS,
              snapshot.commandVisibility(),
              kernelChoice,
              cancelled,
              started);
    }
    JSONObject current =
        KataGoMeasuredFingerprint.capture(snapshot, hardware.bestGpu, effectiveCommand, cancelled);
    if (!current.similar(report.fingerprint()))
      throw new IOException(
          "Engine, weights, config, GPU, driver or command no longer matches this report");
    if (report.scene() == Scene.WHOLE_GAME) {
      var live = KataGoAutoSetupHelper.inspectSavedEngine(entry);
      if (live == null
          || !sameArtifact(
              live.enginePath, snapshot.enginePath, current.getString("engineSha256"), cancelled)
          || !sameArtifact(
              live.activeWeightPath, snapshot.activeWeightPath,
              current.getString("modelSha256"), cancelled)) {
        throw new IOException("Whole-game analysis must use the selected engine and weights");
      }
    }
  }

  /**
   * A launch decides INT8 after its profile is applied, and the check before it reads the stored
   * decision. Before the first INT8 probe there is none: the check would compare the report with
   * a command without INT8, while the launch may then run with INT8. Such a launch keeps its
   * command; the profile applies from a start whose INT8 decision is known.
   */
  static void requireDecidedInt8(
      Path enginePath,
      List<String> command,
      CudaKernelOptions.Choice kernelChoice,
      KataGoRuntimeHelper.LaunchPurpose purpose)
      throws IOException {
    if (kernelChoice == null || !kernelChoice.int8Requested()) return;
    CudaKernelOptions.Int8Decision decided = kernelChoice.int8();
    if (decided != CudaKernelOptions.Int8Decision.CACHED
        && decided != CudaKernelOptions.Int8Decision.UNRESOLVED) return;
    if (KataGoRuntimeHelper.cachedCudaInt8Decision(enginePath, command, kernelChoice, purpose)
        == CudaKernelOptions.Int8Decision.OFF_UNCHECKED) {
      throw new IOException(
          "INT8 is not decided for this engine yet; the measured profile applies from a later"
              + " start");
    }
  }

  private static boolean sameArtifact(
      Path first, Path second, String digest, BooleanSupplier cancelled) throws IOException {
    return first != null
        && second != null
        && (first.toRealPath().equals(second.toRealPath())
            || KataGoMeasuredFingerprint.sha256(first, cancelled).equals(digest));
  }

  private static String commandFor(EngineData entry, Scene scene) throws IOException {
    String command = scene == Scene.LIVE ? entry.commands : Lizzie.config.analysisEngineCommand;
    if (command == null || command.isBlank()) throw new IOException("No command for this scene");
    return command;
  }

  private static EngineData requireEntry(String entryId) throws IOException {
    EngineData entry = EngineThreadPolicy.findSavedEntry(entryId);
    if (entry == null) throw new IOException("Saved engine no longer exists");
    return entry;
  }

  private static EngineData find(List<EngineData> entries, String id) throws IOException {
    return entries.stream()
        .filter(entry -> id.equals(entry.id))
        .findFirst()
        .orElseThrow(() -> new IOException("Saved engine no longer exists"));
  }

  private static void save(ArrayList<EngineData> entries) throws IOException {
    try {
      Utils.saveEngineSettings(entries);
    } catch (java.io.UncheckedIOException failure) {
      throw failure.getCause();
    }
  }

  private static void requireWorker() throws IOException {
    if (SwingUtilities.isEventDispatchThread())
      throw new IOException("Measured tuning requires a worker thread");
  }
}
