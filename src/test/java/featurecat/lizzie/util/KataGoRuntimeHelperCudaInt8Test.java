package featurecat.lizzie.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.util.KataGoRuntimeHelper.LaunchPurpose;
import featurecat.lizzie.util.katago.CudaInt8Support;
import featurecat.lizzie.util.katago.CudaKernelOptions.Choice;
import featurecat.lizzie.util.katago.CudaKernelOptions.Int8Decision;
import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import featurecat.lizzie.util.katago.tuning.ReceivedArguments;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The INT8 decision of a launch: gates, the probe with a synthetic {@code katago} (a POSIX shell
 * script; no GPU is used), the stored results and the disable markers.
 */
class KataGoRuntimeHelperCudaInt8Test {
  private static final String OS_NAME = "os.name";
  private static final String DRIVER = "lizzie.opencl.nvidiaDriverVersion";
  private static final String CAPABILITIES = CudaInt8Support.COMPUTE_CAPABILITIES_PROPERTY;
  private static final String QKV = "Cuda backend: using INT8 for attention QKV projections";
  private static final String FFN = "Cuda backend: using INT8 for transformer FFN projections";
  private static final String GRAPHS =
      "Cuda backend thread 0: using CUDA graphs for forward passes at batch sizes up to 64";
  private static final String THROUGHPUT =
      "numSearchThreads = 1: 1 / 1 positions, visits/s = 10.0 nnEvals/s = 10.0"
          + " nnBatches/s = 10.0 avgBatchSize = 1.0 (1.0 secs)";
  private static final String UNUSABLE =
      "ERROR: NN server thread failed: Cuda backend: cudaUseInt8=true but the INT8 kernels are"
          + " not usable here (requires a functional sm_80+ build)";

  @TempDir Path root;
  private Config previousConfig;
  private String previousOsName;
  private String previousDriver;
  private String previousCapabilities;
  private Path engine;
  private Path model;
  private Path gtpConfig;
  private Path runs;

  @BeforeAll
  static void initializeProcessSupportWithTheHostOs() throws Exception {
    // The JDK picks its process launcher from os.name once; do it before simulating Windows.
    if (Files.isExecutable(Path.of("/bin/true"))) {
      assertEquals(0, new ProcessBuilder("/bin/true").start().waitFor());
    }
  }

  @BeforeEach
  void simulateAWindowsRtx40Machine() throws Exception {
    previousConfig = Lizzie.config;
    previousOsName = System.getProperty(OS_NAME);
    previousDriver = System.getProperty(DRIVER);
    previousCapabilities = System.getProperty(CAPABILITIES);
    // A bundled engine runs in the runtime folder, so it has to exist.
    Lizzie.config =
        ConfigTestHelper.createForTests(Files.createDirectories(root.resolve("runtime")));
    Lizzie.config.katagoCudaInt8Experimental = true;
    System.setProperty(OS_NAME, "Windows 11");
    System.setProperty(DRIVER, "616.92");
    System.setProperty(CAPABILITIES, "8.9");
    engine = root.resolve("engines/katago/windows-x64-nvidia/katago.exe");
    Files.createDirectories(engine.getParent());
    Files.writeString(engine, "not run");
    model = write("weights/model-a.bin.gz");
    gtpConfig = write("gtp.cfg");
    runs = root.resolve("probe-runs.txt");
  }

  @AfterEach
  void restore() {
    Lizzie.config = previousConfig;
    restoreProperty(OS_NAME, previousOsName);
    restoreProperty(DRIVER, previousDriver);
    restoreProperty(CAPABILITIES, previousCapabilities);
  }

  @Test
  void supportedProbeTurnsInt8OnOnceAndTheStoredResultIsReused() throws Exception {
    assumeShell();
    fakeEngine(0, QKV, FFN, GRAPHS, THROUGHPUT);
    List<String> command = command(model);

    Choice resolved = resolve(command, LaunchPurpose.MAIN_GTP);

    assertEquals(Int8Decision.ACTIVE, resolved.int8());
    assertEquals(1, probeRuns());
    String arguments = Files.readString(runs, StandardCharsets.UTF_8);
    assertTrue(arguments.contains("benchmark"), arguments);
    assertTrue(arguments.contains("cudaUseInt8=true"), arguments);
    assertFalse(arguments.contains("cudaUseCudaGraphs"), arguments);
    assertEquals(
        Optional.of("true"),
        KataGoCommandSpec.parse(resolved.withLaunchOverrides(command, engine, LaunchPurpose.MAIN_GTP))
            .overrideValue("cudaUseInt8"));
    CudaInt8Support.StoredProbe stored = CudaInt8Support.storedProbes().get(0);
    assertEquals(CudaInt8Support.ProbeVerdict.SUPPORTED, stored.verdict());
    assertTrue(stored.expectedGraphs());
    assertTrue(stored.graphsLineSeen());

    // The analysis engine and the benchmark use the same engine, model, config and kernel keys.
    assertEquals(Int8Decision.ACTIVE, resolve(command, LaunchPurpose.ANALYSIS).int8());
    assertEquals(Int8Decision.ACTIVE, resolve(command, LaunchPurpose.BENCHMARK).int8());
    assertEquals(1, probeRuns());
    // Checks that are not tied to a launch read the same result without a probe.
    assertEquals(
        Int8Decision.ACTIVE,
        KataGoRuntimeHelper.cachedCudaInt8Decision(
            engine, command, Choice.current(), LaunchPurpose.MAIN_GTP));
    assertEquals(
        java.util.Map.of("cudaUseInt8", "true"),
        Choice.currentCached().launchOverrides(engine, command, LaunchPurpose.MAIN_GTP));
    assertEquals(
        "ACTIVE",
        CudaInt8Support.diagnosticSnapshot(KataGoRuntimeHelper.cachedNvidiaHardware())
            .getJSONObject("lastDecisions")
            .getJSONObject("BENCHMARK")
            .getString("decision"));
  }

  @Test
  void resultOfTheOlderRuleIsProbedAgainAndAMarkerStaysInForce() throws Exception {
    assumeShell();
    // The older rule read the model's folder as the INT8 line and stored a pass.
    fakeEngine(0, "Loaded model using INT8 for transformer blocks/b11.bin.gz", GRAPHS, THROUGHPUT);
    List<String> command = command(model);
    assertEquals(
        Int8Decision.OFF_UNCONFIRMED, resolve(command, LaunchPurpose.MAIN_GTP).int8());
    Path stored = CudaInt8Support.optionsDirectory().resolve("int8-capability-v2.txt");
    String older =
        "v2" + Files.readString(stored).substring(2).replace("\tUNCONFIRMED\t", "\tSUPPORTED\t");
    assertTrue(older.contains("\tSUPPORTED\t"), older);
    Files.writeString(stored, older);

    assertEquals(
        Int8Decision.OFF_UNCONFIRMED, resolve(command, LaunchPurpose.MAIN_GTP).int8());
    assertEquals(2, probeRuns());
    // Control: the new result is reused.
    assertEquals(
        Int8Decision.OFF_UNCONFIRMED, resolve(command, LaunchPurpose.MAIN_GTP).int8());
    assertEquals(2, probeRuns());

    CudaInt8Support.writeDisableMarker(
        KataGoRuntimeHelper.cudaInt8DisableSignature(engine),
        CudaInt8Support.FailureReason.RUNTIME_NONFINITE,
        "Got nonfinite for policy");
    Files.writeString(stored, older);
    assertEquals(Int8Decision.OFF_FAILED, resolve(command, LaunchPurpose.MAIN_GTP).int8());
    assertEquals(2, probeRuns());
  }

  @Test
  void anotherModelOrGraphsSettingProbesAgain() throws Exception {
    assumeShell();
    fakeEngine(0, QKV, FFN, GRAPHS, THROUGHPUT);
    assertEquals(Int8Decision.ACTIVE, resolve(command(model), LaunchPurpose.MAIN_GTP).int8());
    Path otherModel = write("weights/model-b.bin.gz");
    assertEquals(Int8Decision.ACTIVE, resolve(command(otherModel), LaunchPurpose.MAIN_GTP).int8());
    assertEquals(2, probeRuns());

    // Box off: the probe runs with graphs off and the engine still reports graphs.
    Lizzie.config.katagoCudaInt8GraphsOff = true;
    assertEquals(
        Int8Decision.OFF_GRAPHS_MISMATCH, resolve(command(model), LaunchPurpose.MAIN_GTP).int8());
    assertEquals(3, probeRuns());
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
  }

  @Test
  void graphsOffBoxProbesWithGraphsOffAndLaunchesWithIt() throws Exception {
    assumeShell();
    Lizzie.config.katagoCudaInt8GraphsOff = true;
    fakeEngine(0, QKV, FFN, THROUGHPUT);
    List<String> command = command(model);

    Choice resolved = resolve(command, LaunchPurpose.MAIN_GTP);

    assertEquals(Int8Decision.ACTIVE, resolved.int8());
    assertTrue(Files.readString(runs).contains("cudaUseCudaGraphs=false"));
    KataGoCommandSpec launch =
        KataGoCommandSpec.parse(resolved.withLaunchOverrides(command, engine, LaunchPurpose.MAIN_GTP));
    assertEquals(Optional.of("true"), launch.overrideValue("cudaUseInt8"));
    assertEquals(Optional.of("false"), launch.overrideValue("cudaUseCudaGraphs"));
  }

  @Test
  void typedGraphsValueDecidesTheProbeAndTheBoxAddsNothing() throws Exception {
    assumeShell();
    Lizzie.config.katagoCudaInt8GraphsOff = true;
    fakeEngine(0, QKV, FFN, GRAPHS, THROUGHPUT);
    List<String> command = new ArrayList<>(command(model));
    command.addAll(List.of("-override-config", "cudaUseCudaGraphs=true"));

    Choice resolved = resolve(command, LaunchPurpose.MAIN_GTP);

    assertEquals(Int8Decision.ACTIVE, resolved.int8());
    assertTrue(Files.readString(runs).contains("cudaUseCudaGraphs=true"));
    assertEquals(
        java.util.Map.of("cudaUseInt8", "true"),
        resolved.launchOverrides(engine, command, LaunchPurpose.MAIN_GTP));
  }

  @Test
  void engineThatTurnedGraphsOffItselfGetsNoInt8() throws Exception {
    assumeShell();
    fakeEngine(0, QKV, FFN, THROUGHPUT);
    assertEquals(Int8Decision.OFF_NO_GRAPHS, resolve(command(model), LaunchPurpose.MAIN_GTP).int8());
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
  }

  @Test
  void failedProbeTurnsInt8OffForEveryModelOnThatEngineDriverAndGpu() throws Exception {
    assumeShell();
    fakeEngine(1, QKV, FFN, GRAPHS, "Got nonfinite for policy");

    assertEquals(Int8Decision.OFF_FAILED, resolve(command(model), LaunchPurpose.MAIN_GTP).int8());

    String signature = KataGoRuntimeHelper.cudaInt8DisableSignature(engine);
    assertNotNull(signature);
    CudaInt8Support.DisableMarker marker = CudaInt8Support.disableMarker(signature).orElseThrow();
    assertEquals(CudaInt8Support.FailureReason.PROBE_FAILED, marker.reason());
    assertEquals("Got nonfinite for policy", marker.evidence());
    Path otherModel = write("weights/model-b.bin.gz");
    assertEquals(Int8Decision.OFF_FAILED, resolve(command(otherModel), LaunchPurpose.ANALYSIS).int8());
    assertEquals(1, probeRuns());
    // A newer driver is another signature and probes again.
    System.setProperty(DRIVER, "620.05");
    fakeEngine(0, QKV, FFN, GRAPHS, THROUGHPUT);
    assertEquals(Int8Decision.ACTIVE, resolve(command(model), LaunchPurpose.MAIN_GTP).int8());
  }

  @Test
  void failedProbeWhoseResultCannotBeSavedStillTurnsInt8OffForTheSession() throws Exception {
    assumeShell();
    fakeEngine(0, QKV, FFN, GRAPHS, THROUGHPUT);
    assertEquals(Int8Decision.ACTIVE, resolve(command(model), LaunchPurpose.MAIN_GTP).int8());
    // A folder where the probe results' temporary copy goes: no further result can be saved.
    Files.createDirectories(CudaInt8Support.optionsDirectory().resolve("int8-capability-v2.txt.tmp"));
    fakeEngine(1, QKV, FFN, GRAPHS, "Got nonfinite for policy");
    Path otherModel = write("weights/model-b.bin.gz");

    assertEquals(
        Int8Decision.OFF_FAILED, resolve(command(otherModel), LaunchPurpose.MAIN_GTP).int8());

    assertEquals(1, CudaInt8Support.storedProbes().size(), "only the first model's pass is stored");
    // The pass stored for the first model on this engine, driver and GPUs no longer turns INT8 on.
    assertEquals(Int8Decision.OFF_FAILED, resolve(command(model), LaunchPurpose.MAIN_GTP).int8());
    assertEquals(2, probeRuns());
  }

  @Test
  void launchWithFp16OffProbesThatWayAndKeepsInt8Off() throws Exception {
    assumeShell();
    fakeEngineWithInt8OnlyInFp16();
    List<String> fp16 = command(model);
    List<String> fp32 = new ArrayList<>(fp16);
    fp32.addAll(List.of("-override-config", "cudaUseFP16=false"));

    assertEquals(Int8Decision.ACTIVE, resolve(fp16, LaunchPurpose.MAIN_GTP).int8());
    // The FP16 result is not the FP32 launch's.
    assertEquals(
        Int8Decision.OFF_UNCHECKED,
        KataGoRuntimeHelper.cachedCudaInt8Decision(
            engine, fp32, Choice.current(), LaunchPurpose.MAIN_GTP));
    assertEquals(Int8Decision.OFF_UNCONFIRMED, resolve(fp32, LaunchPurpose.MAIN_GTP).int8());

    assertEquals(2, probeRuns());
    List<String> arguments = Files.readAllLines(runs, StandardCharsets.UTF_8);
    String lastProbe =
        String.join(" ", arguments.subList(arguments.lastIndexOf("RUN"), arguments.size()));
    assertTrue(lastProbe.contains("cudaUseFP16=false"), lastProbe);
    // The stored FP32 result keeps the launch free of INT8 and of the failure watch.
    Choice launch = resolve(fp32, LaunchPurpose.MAIN_GTP);
    assertEquals(Optional.of("false"), preparedInt8(fp32, LaunchPurpose.MAIN_GTP, launch));
    assertFalse(launch.injectsInt8(engine, fp32, LaunchPurpose.MAIN_GTP));
    assertEquals(2, probeRuns());
  }

  @Test
  void probesReceiveTheSettingsTheLaunchReceivesFromTheTypedEngineCommand() throws Exception {
    // On Windows KataGo receives logDir="run,useFP16=false,tag=trial", one log folder; elsewhere
    // it receives the backslashes as well and reads three keys. Either way each probe must receive
    // what the launch does.
    List<String> command =
        typedCommand(
            " -override-config 'logDir=\\\"run,useFP16=false,tag=trial\\\"'"
                + " -override-config maxVisits=50");
    Choice choice = Choice.current();

    Map<String, String> launch =
        ReceivedArguments.settings(launch(command, choice.withInt8(Int8Decision.ACTIVE)), root);
    Map<String, String> int8Probe =
        ReceivedArguments.settings(
            KataGoRuntimeHelper.buildCudaInt8ProbeCommand(
                engine,
                KataGoRuntimeHelper.cudaInt8ProbeInputs(
                    engine, model, List.of(gtpConfig), command, choice, LaunchPurpose.MAIN_GTP)),
            root);
    assertEquals(probeOf(launch), int8Probe);
    assertEquals("true", int8Probe.get("cudaUseInt8"));
    assertEquals("50", int8Probe.get("maxVisits"));

    // The driver check runs before INT8 is decided, so it matches a launch without it.
    Map<String, String> plainLaunch =
        ReceivedArguments.settings(launch(command, choice.withInt8(Int8Decision.UNRESOLVED)), root);
    Map<String, String> driverCheck =
        ReceivedArguments.settings(
            KataGoRuntimeHelper.buildCudaCompatibilityProbeCommand(
                engine, KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(engine, command)),
            root);
    assertEquals(probeOf(plainLaunch), driverCheck);

    if (File.separatorChar == '\\') {
      assertEquals("run,useFP16=false,tag=trial", launch.get("logDir"));
      assertFalse(launch.containsKey("useFP16"), launch.toString());
    } else {
      assertEquals("false", launch.get("useFP16"), launch.toString());
    }
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        // The buffer for every model, beside -human-model with a human-SL search key.
        "true | defaultBoardSize=5,maxBoardSizeForNNBuffer=5,requireMaxBoardSize=true,"
            + "humanSLChosenMoveProp=1.0",
        // One model: KataGo reads the buffer of model 0 first, then the shared keys.
        "false | defaultBoardSize=5,maxBoardXSizeForNNBuffer0=5,maxBoardYSizeForNNBuffer0=5",
        "false | defaultBoardSize=5,maxBoardXSizeForNNBuffer=5,maxBoardYSizeForNNBuffer=5",
        "false | defaultBoardSize=5,maxBoardSizeForNNBuffer0=5"
      })
  void probesPlayABoardBenchmarkRunsWhateverTheLaunchPlays(boolean humanModel, String game)
      throws Exception {
    // gtp plays 5x5 in a 5x5 network buffer, and takes human-SL search keys beside -human-model.
    // benchmark has positions from 7x7 to 19x19 only, needs a buffer that holds its board, and
    // loads no human model, so with the launch's own game it stops before it runs a position.
    List<String> command =
        typedCommand(
            (humanModel ? " -human-model \"" + model + "\"" : "")
                + " -override-config "
                + game
                + ",cudaUseFP16=false");
    Choice choice = Choice.current();
    List<String> launch =
        ReceivedArguments.of(launch(command, choice.withInt8(Int8Decision.UNRESOLVED)), root);
    assertFalse(benchmarkRefusal(launch).isEmpty(), launch.toString());
    // The engine still plays the launch's game.
    Map<String, String> launchSettings = ReceivedArguments.read(launch);
    for (String entry : game.split(",")) {
      String[] keyValue = entry.split("=", 2);
      assertEquals(keyValue[1], launchSettings.get(keyValue[0]), launch.toString());
    }

    List<List<String>> probes =
        List.of(
            KataGoRuntimeHelper.buildCudaInt8ProbeCommand(
                engine,
                KataGoRuntimeHelper.cudaInt8ProbeInputs(
                    engine, model, List.of(gtpConfig), command, choice, LaunchPurpose.MAIN_GTP)),
            KataGoRuntimeHelper.buildCudaCompatibilityProbeCommand(
                engine, KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(engine, command)));
    for (List<String> probe : probes) {
      List<String> received = ReceivedArguments.of(probe, root);
      assertEquals("", benchmarkRefusal(received), received.toString());
      // The network is still the launch's.
      assertEquals("false", ReceivedArguments.read(received).get("cudaUseFP16"));
    }
  }

  @Test
  void quotedFolderWithAnIdeographicSpaceKeepsTheKernelSwitchesAndInt8() throws Exception {
    // A log folder with U+3000, quoted for KataGo. CommandLineToArgvW does not split there, so
    // KataGo receives one folder whether or not the JDK quotes the argument for it.
    Lizzie.config.katagoCudaFusedFfnDisabled = true;
    List<String> command = typedCommand(" -override-config 'logDir=\"C:\\kg\u3000logs\"'");
    Choice choice = Choice.current();

    Map<String, String> launch =
        ReceivedArguments.settings(launch(command, choice.withInt8(Int8Decision.ACTIVE)), root);

    assertEquals("C:\\kg\u3000logs", launch.get("logDir"));
    assertEquals("false", launch.get("cudaUseFusedFFN"), launch.toString());
    assertEquals("true", launch.get("cudaUseInt8"), launch.toString());
    assertEquals(
        probeOf(launch),
        ReceivedArguments.settings(
            KataGoRuntimeHelper.buildCudaInt8ProbeCommand(
                engine,
                KataGoRuntimeHelper.cudaInt8ProbeInputs(
                    engine, model, List.of(gtpConfig), command, choice, LaunchPurpose.MAIN_GTP)),
            root));
  }

  @Test
  @EnabledOnOs(OS.WINDOWS)
  void groupKgNextCannotReadKeepsTheKernelSwitchAndLeavesInt8Off() throws Exception {
    // Windows parsers disagree on "" inside a quoted part, so KG-next cannot tell what KataGo
    // receives for this group, nor whether it sets cudaUseInt8 there.
    Lizzie.config.katagoCudaFusedFfnDisabled = true;
    List<String> command = typedCommand(" -override-config 'logDir=\"a\"\"b\"'");

    List<String> launch = launch(command, Choice.current().withInt8(Int8Decision.UNRESOLVED));

    assertTrue(launch.contains("logDir=\"a\"\"b\""), launch.toString());
    Map<String, String> received = ReceivedArguments.settings(launch, root);
    assertEquals("false", received.get("cudaUseFusedFFN"), launch.toString());
    assertEquals(Int8Decision.OFF_UNCONFIRMED, resolve(command, LaunchPurpose.MAIN_GTP).int8());
  }

  @Test
  void typedInt8KeyIsReadAsKataGoReceivesIt() throws Exception {
    // On Windows KataGo receives logDir="run,cudaUseInt8=false,tag=trial", one log folder, so the
    // INT8 switch is KG-next's to set; elsewhere the backslashes stay, KataGo reads the user's
    // cudaUseInt8=false and KG-next keeps it.
    List<String> command =
        typedCommand(" -override-config 'logDir=\\\"run,cudaUseInt8=false,tag=trial\\\"'");
    Choice active = Choice.current().withInt8(Int8Decision.ACTIVE);
    boolean windows = File.separatorChar == '\\';

    Map<String, String> launch = ReceivedArguments.settings(launch(command, active), root);

    assertEquals(windows ? "true" : "false", launch.get("cudaUseInt8"), launch.toString());
    assertEquals(windows, active.injectsInt8(engine, command, LaunchPurpose.MAIN_GTP));
  }

  @Test
  void int8DecisionProbesWithTheSettingsTheLaunchReceives() throws Exception {
    assumeShell();
    fakeEngine(0, QKV, FFN, GRAPHS, THROUGHPUT);
    // Here KataGo receives the quoted group as typed and reads one log folder; FP16 stays on.
    List<String> command = typedCommand(" -override-config 'logDir=\"kg logs,useFP16=false\"'");

    assertEquals(Int8Decision.ACTIVE, resolve(command, LaunchPurpose.MAIN_GTP).int8());

    assertEquals(1, probeRuns());
    List<String> recorded = Files.readAllLines(runs, StandardCharsets.UTF_8);
    Map<String, String> probe = ReceivedArguments.read(recorded.subList(1, recorded.size()));
    Map<String, String> launch =
        ReceivedArguments.settings(
            launch(command, Choice.current().withInt8(Int8Decision.ACTIVE)), root);
    assertEquals(probeOf(launch), probe);
    assertEquals("kg logs,useFP16=false", probe.get("logDir"));
    assertFalse(probe.containsKey("useFP16"), probe.toString());
  }

  @Test
  void engineRejectionTurnsInt8OffWithoutAMarker() throws Exception {
    assumeShell();
    fakeEngine(1, UNUSABLE);
    assertEquals(Int8Decision.OFF_ENGINE, resolve(command(model), LaunchPurpose.MAIN_GTP).int8());
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
  }

  @Test
  void newerEngineThatRunsTheWholeModelInInt8TurnsItOn() throws Exception {
    assumeShell();
    fakeEngine(
        0, "Cuda backend: using INT8 for transformer blocks, calibrated", GRAPHS, THROUGHPUT);
    assertEquals(Int8Decision.ACTIVE, resolve(command(model), LaunchPurpose.MAIN_GTP).int8());
  }

  @Test
  void newerEngineKeptFromInt8ByASettingSaysSoWithoutAMarker() throws Exception {
    assumeShell();
    fakeEngine(
        0, "Cuda backend: not using INT8, since it needs FP16 and NHWC", GRAPHS, THROUGHPUT);
    List<String> command = command(model);
    assertEquals(Int8Decision.OFF_SETTINGS, resolve(command, LaunchPurpose.MAIN_GTP).int8());
    // The stored result gives the same answer without another probe.
    assertEquals(Int8Decision.OFF_SETTINGS, resolve(command, LaunchPurpose.ANALYSIS).int8());
    assertEquals(1, probeRuns());
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
  }

  @Test
  void engineWithoutTheKeyIsUnconfirmed() throws Exception {
    assumeShell();
    fakeEngine(0, GRAPHS, THROUGHPUT);
    assertEquals(
        Int8Decision.OFF_UNCONFIRMED, resolve(command(model), LaunchPurpose.MAIN_GTP).int8());
  }

  @Test
  void gatesAndSettingsDecideWithoutAProbe() throws Exception {
    List<String> command = command(model);
    assertEquals(Int8Decision.OFF_PLATFORM, decisionOn("Linux", "616.92", "8.9", command));
    assertEquals(Int8Decision.OFF_DRIVER, decisionOn("Windows 11", "616.91", "8.9", command));
    assertEquals(Int8Decision.OFF_DRIVER, decisionOn("Windows 11", "610.88", "8.9", command));
    assertEquals(Int8Decision.OFF_DRIVER_UNKNOWN, decisionOn("Windows 11", "none", "8.9", command));
    assertEquals(Int8Decision.OFF_GPU, decisionOn("Windows 11", "616.92", "8.6", command));
    assertEquals(Int8Decision.OFF_GPU, decisionOn("Windows 11", "616.92", "8.9,12.0", command));
    assertEquals(Int8Decision.OFF_GPU_UNKNOWN, decisionOn("Windows 11", "616.92", "none", command));
    List<String> typed = new ArrayList<>(command);
    typed.addAll(List.of("-override-config", "cudaUseInt8=false"));
    assertEquals(Int8Decision.OFF_USER_VALUE, decisionOn("Windows 11", "616.92", "8.9", typed));
    assertEquals(
        Int8Decision.OFF_UNCONFIRMED,
        decisionOn("Windows 11", "616.92", "8.9", command(root.resolve("weights/missing.bin.gz"))));
    assertEquals(
        Int8Decision.OFF_NOT_APPLICABLE,
        resolve(command, LaunchPurpose.HUMAN_SL).int8());
    Path tensorRt = root.resolve("engines/katago/windows-x64-nvidia-tensorrt/katago.exe");
    Files.createDirectories(tensorRt.getParent());
    Files.writeString(tensorRt, "not run");
    assertEquals(
        Int8Decision.OFF_NOT_APPLICABLE,
        KataGoRuntimeHelper.resolveCudaKernelChoice(
                tensorRt, command, Choice.current(), LaunchPurpose.MAIN_GTP)
            .int8());
    Lizzie.config.katagoCudaInt8Experimental = false;
    assertEquals(
        Int8Decision.OFF_NOT_REQUESTED, resolve(command, LaunchPurpose.MAIN_GTP).int8());
    assertFalse(Files.exists(runs));
  }

  @Test
  void storedOnlyDecisionNeverProbes() throws Exception {
    assertEquals(
        Int8Decision.OFF_UNCHECKED,
        KataGoRuntimeHelper.cachedCudaInt8Decision(
            engine, command(model), Choice.current(), LaunchPurpose.MAIN_GTP));
    assertFalse(Choice.currentCached().injectsInt8(engine, command(model), LaunchPurpose.MAIN_GTP));
    assertFalse(Files.exists(runs));
  }

  @Test
  void cancelledLaunchThrowsBeforeAnyProbe() throws Exception {
    assertThrows(
        InterruptedIOException.class,
        () ->
            KataGoRuntimeHelper.resolveCudaKernelChoice(
                engine,
                command(model),
                Choice.current(),
                LaunchPurpose.MAIN_GTP,
                () -> true,
                process -> {}));
    assertFalse(Files.exists(runs));
  }

  @Test
  void cancellationStopsARunningProbeAndStoresNothing() throws Exception {
    assumeShell();
    Path started = root.resolve("probe.pid");
    Files.writeString(
        engine,
        "#!/bin/sh\nprintf '%s' \"$$\" > '" + started + "'\nexec /bin/sleep 30\n",
        StandardCharsets.UTF_8);
    assertTrue(engine.toFile().setExecutable(true));
    AtomicBoolean cancelled = new AtomicBoolean();
    AtomicReference<Throwable> outcome = new AtomicReference<>();
    List<Process> children = new java.util.concurrent.CopyOnWriteArrayList<>();
    Thread worker =
        new Thread(
            () -> {
              try {
                KataGoRuntimeHelper.resolveCudaKernelChoice(
                    engine,
                    command(model),
                    Choice.current(),
                    LaunchPurpose.ANALYSIS,
                    cancelled::get,
                    children::add);
              } catch (Throwable error) {
                outcome.set(error);
              }
            });
    worker.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while ((!Files.isRegularFile(started) || Files.size(started) == 0)
        && worker.isAlive()
        && System.nanoTime() < deadline) Thread.sleep(10);
    assertTrue(Files.isRegularFile(started), "the probe must start: " + outcome.get());
    ProcessHandle probe = ProcessHandle.of(Long.parseLong(Files.readString(started))).orElseThrow();

    cancelled.set(true);
    worker.join(10_000);

    assertFalse(worker.isAlive());
    assertTrue(outcome.get() instanceof InterruptedIOException, String.valueOf(outcome.get()));
    assertEquals(1, children.size());
    probe.onExit().get(10, TimeUnit.SECONDS);
    assertFalse(probe.isAlive());
    assertTrue(CudaInt8Support.storedProbes().isEmpty());
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
  }

  @Test
  void int8ProbeWaitsForTheCudaCompatibilityProbeLock() throws Exception {
    assumeShell();
    fakeEngine(0, QKV, FFN, GRAPHS, THROUGHPUT);
    java.util.concurrent.locks.ReentrantLock lock = cudaProbeLock();
    AtomicReference<Object> outcome = new AtomicReference<>();
    Thread worker =
        new Thread(
            () -> {
              try {
                outcome.set(resolve(command(model), LaunchPurpose.MAIN_GTP).int8());
              } catch (Throwable error) {
                outcome.set(error);
              }
            });
    lock.lock();
    try {
      worker.start();
      Thread.sleep(400);
      assertTrue(worker.isAlive(), "the INT8 probe must wait while another CUDA probe runs");
      assertEquals(0, probeRuns());
    } finally {
      lock.unlock();
    }
    worker.join(10_000);
    assertEquals(Int8Decision.ACTIVE, outcome.get());
    assertEquals(1, probeRuns());
  }

  @Test
  void cancellationWhileWaitingForTheProbeLockRunsNoProbe() throws Exception {
    assumeShell();
    fakeEngine(0, QKV, FFN, GRAPHS, THROUGHPUT);
    java.util.concurrent.locks.ReentrantLock lock = cudaProbeLock();
    AtomicBoolean cancelled = new AtomicBoolean();
    AtomicReference<Throwable> outcome = new AtomicReference<>();
    Thread worker =
        new Thread(
            () -> {
              try {
                KataGoRuntimeHelper.resolveCudaKernelChoice(
                    engine,
                    command(model),
                    Choice.current(),
                    LaunchPurpose.MAIN_GTP,
                    cancelled::get,
                    process -> {});
              } catch (Throwable error) {
                outcome.set(error);
              }
            });
    boolean gaveUpWhileLocked;
    lock.lock();
    try {
      worker.start();
      Thread.sleep(200);
      cancelled.set(true);
      worker.join(5_000);
      // Cancelling must end the wait itself, not only take effect once the lock frees.
      gaveUpWhileLocked = !worker.isAlive();
    } finally {
      lock.unlock();
    }
    worker.join(10_000);
    assertTrue(gaveUpWhileLocked, "a cancelled launch kept waiting for the CUDA probe lock");
    assertTrue(outcome.get() instanceof InterruptedIOException, String.valueOf(outcome.get()));
    assertEquals(0, probeRuns());
  }

  @Test
  void decidedChoiceReachesThePreparedLaunchCommand() throws Exception {
    // The launch, the saved thread policy and the measured fingerprint all take this command.
    List<String> command = command(model);
    Choice active = Choice.current().withInt8(Int8Decision.ACTIVE);
    Choice blocked = Choice.current().withInt8(Int8Decision.OFF_DRIVER);
    for (LaunchPurpose purpose : List.of(LaunchPurpose.MAIN_GTP, LaunchPurpose.ANALYSIS)) {
      assertEquals(Optional.of("true"), preparedInt8(command, purpose, active), purpose.name());
      assertEquals(Optional.of("false"), preparedInt8(command, purpose, blocked), purpose.name());
    }
    assertEquals(Optional.of("false"), preparedInt8(command, LaunchPurpose.HUMAN_SL, active));
    assertFalse(Files.exists(runs));
  }

  @Test
  void defaultOnEngineStaysOffForUncheckedAndFailedLaunches() throws Exception {
    List<String> command = command(model);
    Files.writeString(gtpConfig, "cudaUseInt8 = true\n");
    Lizzie.config.katagoCudaInt8Experimental = false;
    Choice off = resolve(command, LaunchPurpose.MAIN_GTP);
    assertEquals(Int8Decision.OFF_NOT_REQUESTED, off.int8());
    Lizzie.config.katagoCudaInt8Experimental = true;
    CudaInt8Support.writeDisableMarker(
        KataGoRuntimeHelper.cudaInt8DisableSignature(engine),
        CudaInt8Support.FailureReason.RUNTIME_NONFINITE,
        "Got nonfinite for policy");
    for (LaunchPurpose purpose :
        List.of(LaunchPurpose.MAIN_GTP, LaunchPurpose.ANALYSIS, LaunchPurpose.BENCHMARK)) {
      Choice failed = resolve(command, purpose);
      assertEquals(Int8Decision.OFF_FAILED, failed.int8());
      for (Choice choice : List.of(off, failed, Choice.current(), Choice.currentCached())) {
        assertEquals(Optional.of("false"), preparedInt8(command, purpose, choice), purpose.name());
        assertFalse(choice.injectsInt8(engine, command, purpose));
      }
    }
    assertFalse(Files.exists(runs));
  }

  @Test
  void contributeLaunchNeverCarriesInt8() throws Exception {
    assumeShell();
    fakeEngine(0, QKV, FFN, GRAPHS, THROUGHPUT);
    assertEquals(Int8Decision.ACTIVE, resolve(command(model), LaunchPurpose.MAIN_GTP).int8());
    // ContributeEngine launches through CommandLaunchHelper alone, outside the kernel switches.
    List<String> launched =
        CommandLaunchHelper.prepare(
                List.of(engine.toString(), "contribute", "-config", gtpConfig.toString()))
            .getCommandParts();
    assertFalse(String.join(" ", launched).contains("cudaUseInt8"), launched.toString());
    assertFalse(String.join(" ", launched).contains("cudaUseCudaGraphs"), launched.toString());
  }

  @Test
  void everyConfigFileGoesToTheProbeInOrderAndAChangeToAnyProbesAgain() throws Exception {
    assumeShell();
    fakeEngine(0, QKV, FFN, GRAPHS, THROUGHPUT);
    Path override = write("override.cfg");
    List<String> command = new ArrayList<>(command(model));
    command.addAll(List.of("-config", override.toString()));

    assertEquals(Int8Decision.ACTIVE, resolve(command, LaunchPurpose.MAIN_GTP).int8());

    List<String> arguments = Files.readAllLines(runs, StandardCharsets.UTF_8);
    int first = arguments.indexOf(gtpConfig.toAbsolutePath().normalize().toString());
    int second = arguments.indexOf(override.toAbsolutePath().normalize().toString());
    assertTrue(first > 0 && second > first, arguments.toString());
    assertEquals("-config", arguments.get(first - 1));
    assertEquals("-config", arguments.get(second - 1));
    assertEquals(Int8Decision.ACTIVE, resolve(command, LaunchPurpose.ANALYSIS).int8());
    assertEquals(1, probeRuns());
    // The later file, not only the first, is part of the stored result's key.
    Files.writeString(override, "cudaUseCudaGraphs = false\n");
    assertEquals(
        Int8Decision.OFF_UNCHECKED,
        KataGoRuntimeHelper.cachedCudaInt8Decision(
            engine, command, Choice.current(), LaunchPurpose.MAIN_GTP));
    assertEquals(Int8Decision.ACTIVE, resolve(command, LaunchPurpose.MAIN_GTP).int8());
    assertEquals(2, probeRuns());
  }

  @Test
  void includedConfigFileIsPartOfTheKeyAndAnIncludeItCannotFollowLeavesInt8Off()
      throws Exception {
    assumeShell();
    fakeEngine(0, QKV, FFN, GRAPHS, THROUGHPUT);
    Path included = write("included.cfg");
    Files.writeString(gtpConfig, "@include included.cfg\n");
    List<String> command = command(model);

    assertEquals(Int8Decision.ACTIVE, resolve(command, LaunchPurpose.MAIN_GTP).int8());
    Files.writeString(included, "cudaUseCudaGraphs = false\n");
    assertEquals(
        Int8Decision.OFF_UNCHECKED,
        KataGoRuntimeHelper.cachedCudaInt8Decision(
            engine, command, Choice.current(), LaunchPurpose.MAIN_GTP));
    assertEquals(Int8Decision.ACTIVE, resolve(command, LaunchPurpose.MAIN_GTP).int8());
    assertEquals(2, probeRuns());

    Files.writeString(gtpConfig, "@include " + included.toAbsolutePath() + "\n");
    assertEquals(
        Int8Decision.OFF_UNCONFIRMED, resolve(command, LaunchPurpose.MAIN_GTP).int8());
    assertEquals(
        Int8Decision.OFF_UNCHECKED,
        KataGoRuntimeHelper.cachedCudaInt8Decision(
            engine, command, Choice.current(), LaunchPurpose.MAIN_GTP));
    assertEquals(2, probeRuns());
  }

  @Test
  void measuredProfileWaitsUntilInt8IsDecidedForTheLaunch() throws Exception {
    assumeShell();
    fakeEngine(0, QKV, FFN, GRAPHS, THROUGHPUT);
    List<String> command = command(model);

    // Before the first probe the stored decision is unknown: the launch may turn INT8 on.
    IOException undecided =
        assertThrows(
            IOException.class,
            () ->
                MeasuredKataGoTuning.requireDecidedInt8(
                    engine, command, Choice.currentCached(), LaunchPurpose.ANALYSIS));
    assertTrue(undecided.getMessage().contains("INT8"), undecided.getMessage());
    // A launch that decided already, and settings without INT8, need no stored result.
    MeasuredKataGoTuning.requireDecidedInt8(
        engine, command, Choice.current().withInt8(Int8Decision.OFF_DRIVER), LaunchPurpose.MAIN_GTP);
    Lizzie.config.katagoCudaInt8Experimental = false;
    MeasuredKataGoTuning.requireDecidedInt8(
        engine, command, Choice.currentCached(), LaunchPurpose.ANALYSIS);
    Lizzie.config.katagoCudaInt8Experimental = true;
    assertEquals(0, probeRuns());

    assertEquals(Int8Decision.ACTIVE, resolve(command, LaunchPurpose.ANALYSIS).int8());
    MeasuredKataGoTuning.requireDecidedInt8(
        engine, command, Choice.currentCached(), LaunchPurpose.ANALYSIS);
  }

  @Test
  void benchmarkFailureThatCannotBeSavedStillTurnsInt8OffAndSaysSo() throws Exception {
    // A file where the options folder belongs: the marker cannot be saved.
    Path folder = CudaInt8Support.optionsDirectory();
    Files.createDirectories(folder.getParent());
    Files.writeString(folder, "not a folder");
    Choice active = Choice.current().withInt8(Int8Decision.ACTIVE);

    String notice =
        KataGoRuntimeHelper.recordCudaInt8BenchmarkFailure(
                engine, "Got nonfinite for nneval value\n", active)
            .orElseThrow();

    assertTrue(notice.endsWith(KataGoRuntimeHelper.cudaInt8DisableNotSavedNotice()), notice);
    assertFalse(Files.isDirectory(folder));
    assertEquals(
        Int8Decision.OFF_FAILED,
        KataGoRuntimeHelper.cachedCudaInt8Decision(
            engine, command(model), Choice.current(), LaunchPurpose.BENCHMARK));
    assertTrue(
        KataGoRuntimeHelper.recordCudaInt8BenchmarkFailure(engine, "out of memory\n", active)
            .isEmpty());
  }

  @Test
  void benchmarkFailureOfAnInt8RunTurnsInt8Off() throws Exception {
    Choice active = Choice.current().withInt8(Int8Decision.ACTIVE);
    IOException failure = new IOException("KataGo benchmark failed.");
    String output = QKV + "\n" + FFN + "\nGot nonfinite for nneval value\n";

    IOException reported =
        KataGoRuntimeHelper.disableCudaInt8AfterBenchmarkFailure(engine, output, active, failure);

    assertTrue(reported.getMessage().startsWith("KataGo benchmark failed.\n"), reported.getMessage());
    assertTrue(reported.getMessage().length() > failure.getMessage().length() + 1);
    assertFalse(
        reported.getMessage().contains(KataGoRuntimeHelper.cudaInt8DisableNotSavedNotice()));
    CudaInt8Support.DisableMarker marker =
        CudaInt8Support.disableMarker(KataGoRuntimeHelper.cudaInt8DisableSignature(engine))
            .orElseThrow();
    assertEquals(CudaInt8Support.FailureReason.BENCHMARK_FAILED, marker.reason());
    assertEquals("Got nonfinite for nneval value", marker.evidence());
    assertEquals(
        Int8Decision.OFF_FAILED,
        KataGoRuntimeHelper.cachedCudaInt8Decision(
            engine, command(model), Choice.current(), LaunchPurpose.BENCHMARK));
  }

  @Test
  void benchmarkFailureWithoutInt8OrAFailureLineLeavesInt8Alone() throws Exception {
    IOException failure = new IOException("KataGo benchmark failed.");
    String failed = "Got nonfinite for nneval value\n";
    for (Int8Decision decision : List.of(Int8Decision.OFF_DRIVER, Int8Decision.UNRESOLVED)) {
      assertSame(
          failure,
          KataGoRuntimeHelper.disableCudaInt8AfterBenchmarkFailure(
              engine, failed, Choice.current().withInt8(decision), failure));
    }
    assertSame(
        failure,
        KataGoRuntimeHelper.disableCudaInt8AfterBenchmarkFailure(
            engine, "out of memory\n", Choice.current().withInt8(Int8Decision.ACTIVE), failure));
    assertSame(
        failure,
        KataGoRuntimeHelper.disableCudaInt8AfterBenchmarkFailure(engine, failed, null, failure));
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
  }

  @Test
  void disableSignatureFollowsTheDetectedDriverAndGpus() {
    String rtx40 = KataGoRuntimeHelper.cudaInt8DisableSignature(engine);
    System.setProperty(CAPABILITIES, "8.9,8.9");
    assertFalse(rtx40.equals(KataGoRuntimeHelper.cudaInt8DisableSignature(engine)));
    System.setProperty(DRIVER, "620.05");
    String newer = KataGoRuntimeHelper.cudaInt8DisableSignature(engine);
    assertTrue(newer.contains("620.05"), newer);
  }

  private Int8Decision decisionOn(String os, String driver, String capabilities, List<String> command)
      throws Exception {
    System.setProperty(OS_NAME, os);
    System.setProperty(DRIVER, driver);
    System.setProperty(CAPABILITIES, capabilities);
    try {
      return resolve(command, LaunchPurpose.MAIN_GTP).int8();
    } finally {
      System.setProperty(OS_NAME, "Windows 11");
      System.setProperty(DRIVER, "616.92");
      System.setProperty(CAPABILITIES, "8.9");
    }
  }

  private Optional<String> preparedInt8(List<String> command, LaunchPurpose purpose, Choice choice) {
    return KataGoCommandSpec.parse(
            KataGoRuntimeHelper.prepareBundledLaunchCommand(
                command,
                engine,
                purpose,
                featurecat.lizzie.analysis.EngineCommandVisibility.VISIBLE,
                choice))
        .overrideValue("cudaUseInt8");
  }

  private static java.util.concurrent.locks.ReentrantLock cudaProbeLock() throws Exception {
    java.lang.reflect.Field field =
        KataGoRuntimeHelper.class.getDeclaredField("CUDA_COMPATIBILITY_PROBE_LOCK");
    field.setAccessible(true);
    return (java.util.concurrent.locks.ReentrantLock) field.get(null);
  }

  /** The engine command as typed in the engine settings, split and resolved as Leelaz does. */
  private List<String> typedCommand(String overrides) {
    String typed =
        "\"" + engine + "\" gtp -model \"" + model + "\" -config \"" + gtpConfig + "\"" + overrides;
    return CommandLaunchHelper.prepare(Utils.splitCommand(typed)).getCommandParts();
  }

  private List<String> launch(List<String> command, Choice choice) {
    return KataGoRuntimeHelper.prepareBundledLaunchCommand(
        command,
        engine,
        LaunchPurpose.MAIN_GTP,
        featurecat.lizzie.analysis.EngineCommandVisibility.VISIBLE,
        choice);
  }

  /**
   * What a probe of a launch that receives {@code launch} receives: every setting but the folder
   * KataGo keeps its files in and the length of the variations it prints, which a benchmark has no
   * use for, and the search keys that need a human model, which a benchmark does not load; then
   * the probe's own search, network buffer and log keys over them.
   */
  private static Map<String, String> probeOf(Map<String, String> launch) {
    Map<String, String> probe = new HashMap<>(launch);
    probe.keySet().removeAll(List.of("homeDataDir", "analysisPVLen"));
    probe.keySet().removeIf(key -> key.startsWith("humanSL") && !key.equals("humanSLProfile"));
    probe.putAll(
        Map.of(
            "numSearchThreads", "1",
            "logToStderr", "false",
            "logAllGTPCommunication", "false",
            "logSearchInfo", "false",
            "maxBoardXSizeForNNBuffer0", "19",
            "maxBoardYSizeForNNBuffer0", "19"));
    return probe;
  }

  /**
   * Why KataGo's {@code benchmark} would stop before it runs a position with the arguments it
   * received, or "" when it would not. The rules are the fork's at a51f2e03. benchmark.cpp takes
   * the board from {@code -boardsize}, else from the config's default sizes (both set, the larger
   * of the two), else 19x19, and testcommon.cpp has positions for 7x7 to 19x19. setup.cpp sizes
   * the buffer of benchmark's one model, index 0, from the first key of each list below that is
   * set, else from the board, and nneval.cpp refuses a board larger than the buffer, or one that
   * does not fill it while requireMaxBoardSize holds (the benchmark default). setup.cpp refuses
   * every human-SL search key but the profile without a human model. The test's config file sets
   * none of these keys.
   */
  private static String benchmarkRefusal(List<String> received) {
    Map<String, String> settings = ReceivedArguments.read(received);
    int flag = received.indexOf("-boardsize");
    int board = 19;
    if (flag >= 0) {
      board = Integer.parseInt(received.get(flag + 1));
    } else {
      String x = firstSet(settings, "defaultBoardXSize", "defaultBoardSize");
      String y = firstSet(settings, "defaultBoardYSize", "defaultBoardSize");
      if (x != null && y != null) board = Math.max(Integer.parseInt(x), Integer.parseInt(y));
    }
    if (board < 7 || board > 19) return "no positions for a " + board + "x" + board + " board";
    for (String axis : List.of("X", "Y")) {
      String size =
          firstSet(
              settings,
              "maxBoard" + axis + "SizeForNNBuffer0",
              "maxBoard" + axis + "SizeForNNBuffer",
              "maxBoardSizeForNNBuffer0",
              "maxBoardSizeForNNBuffer");
      int buffer = size == null ? board : Integer.parseInt(size);
      String require = firstSet(settings, "requireMaxBoardSize0", "requireMaxBoardSize");
      if (board > buffer) return "board " + board + " is larger than " + axis + " buffer " + buffer;
      if (!"false".equals(require) && board != buffer) {
        return "board " + board + " does not fill " + axis + " buffer " + buffer;
      }
    }
    for (String key : settings.keySet()) {
      if (key.startsWith("humanSL") && !key.equals("humanSLProfile")) {
        return key + " without a human model";
      }
    }
    return "";
  }

  /** The value of the first of {@code keys} that is set, as KataGo picks among them. */
  private static String firstSet(Map<String, String> settings, String... keys) {
    for (String key : keys) {
      if (settings.containsKey(key)) {
        return settings.get(key);
      }
    }
    return null;
  }

  private Choice resolve(List<String> command, LaunchPurpose purpose) throws Exception {
    return KataGoRuntimeHelper.resolveCudaKernelChoice(engine, command, Choice.current(), purpose);
  }

  private List<String> command(Path weights) {
    return List.of(
        engine.toString(), "gtp", "-model", weights.toString(), "-config", gtpConfig.toString());
  }

  /** A katago that records each run and its arguments, prints {@code lines} and exits. */
  private void fakeEngine(int exitCode, String... lines) throws IOException {
    StringBuilder body = new StringBuilder();
    for (String line : lines) {
      body.append("printf '%s\\n' '").append(line).append("'\n");
    }
    body.append("exit ").append(exitCode).append('\n');
    fakeEngineScript(body.toString());
  }

  /**
   * Like KataGo: a probe prints the INT8 lines only while FP16 is on, which is the default; {@code
   * useFP16} or {@code cudaUseFP16} set to false turns it off.
   */
  private void fakeEngineWithInt8OnlyInFp16() throws IOException {
    fakeEngineScript(
        "case \"$*\" in *[uU]seFP16=false*) ;; *) printf '%s\\n' '"
            + QKV
            + "' '"
            + FFN
            + "' ;; esac\n"
            + "printf '%s\\n' '"
            + GRAPHS
            + "' '"
            + THROUGHPUT
            + "'\nexit 0\n");
  }

  /** A katago that records each run and its arguments, then runs the shell {@code body}. */
  private void fakeEngineScript(String body) throws IOException {
    StringBuilder script = new StringBuilder("#!/bin/sh\n");
    script.append("printf 'RUN\\n' >> '").append(runs).append("'\n");
    script.append("printf '%s\\n' \"$@\" >> '").append(runs).append("'\n");
    script.append(body);
    Files.writeString(engine, script.toString(), StandardCharsets.UTF_8);
    assertTrue(engine.toFile().setExecutable(true));
  }

  private int probeRuns() throws IOException {
    if (!Files.exists(runs)) return 0;
    int count = 0;
    for (String line : Files.readAllLines(runs, StandardCharsets.UTF_8)) {
      if (line.equals("RUN")) count++;
    }
    return count;
  }

  private Path write(String relative) throws IOException {
    Path path = root.resolve(relative);
    Files.createDirectories(path.getParent());
    return Files.writeString(path, "fixture");
  }

  private static void assumeShell() {
    Assumptions.assumeTrue(
        Files.isExecutable(Path.of("/bin/sh")),
        "The synthetic engine is a POSIX shell script; it does not need a GPU.");
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) System.clearProperty(key);
    else System.setProperty(key, value);
  }
}
