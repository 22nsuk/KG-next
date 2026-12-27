package featurecat.lizzie.util.katago;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.util.katago.CudaInt8Support.FailureReason;
import featurecat.lizzie.util.katago.CudaInt8Support.Gpu;
import featurecat.lizzie.util.katago.CudaInt8Support.Hardware;
import featurecat.lizzie.util.katago.CudaInt8Support.ProbeOutcome;
import featurecat.lizzie.util.katago.CudaInt8Support.ProbeVerdict;
import featurecat.lizzie.util.katago.CudaKernelOptions.Int8Decision;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class CudaInt8SupportTest {
  // Lines as KataGo a51f2e03 logs them (cudaandrocmbackend.inc, nneval.cpp, cudaerrorcheck.h),
  // with the timestamp prefix its logger adds.
  private static final String PREFIX = "2026-12-20 12:00:00+0900: ";
  private static final String QKV = PREFIX + "Cuda backend: using INT8 for attention QKV projections";
  private static final String FFN = PREFIX + "Cuda backend: using INT8 for transformer FFN projections";
  private static final String GRAPHS =
      PREFIX + "Cuda backend thread 0: using CUDA graphs for forward passes at batch sizes up to 64";
  private static final String ATTENTION_REJECTED =
      PREFIX
          + "Cuda backend: INT8 does not support this attention shape (channels 384 -> 1150),"
          + " using FP16 for it";
  private static final String FFN_REJECTED =
      PREFIX
          + "Cuda backend: INT8 does not support this FFN shape (channels 384 -> 1030), using FP16"
          + " for it";
  private static final String FUSED_FFN_REJECTED =
      PREFIX
          + "Cuda backend: CUTLASS fused FFN kernel does not support this FFN shape (channels 384"
          + " -> 1030), using the unfused path";
  private static final String UNUSABLE =
      PREFIX
          + "ERROR: NN server thread failed: Cuda backend: cudaUseInt8=true but the INT8 kernels"
          + " are not usable here (requires a functional sm_80+ build)";
  private static final String NO_CUTLASS =
      PREFIX
          + "ERROR: NN server thread failed: Cuda backend: cudaUseInt8=true but this build was"
          + " compiled without CUTLASS (external/cutlass missing at build time)";
  private static final String CUDA_ERROR =
      "ERROR: NN server thread failed: CUDA Error, for cudaMemcpy file"
          + " C:/build/katago/cpp/neuralnet/cudabackend.cpp, func getOutput, line 2817, error an"
          + " illegal memory access was encountered";
  private static final String THROUGHPUT =
      "numSearchThreads = 1: 1 / 1 positions, visits/s = 10.0 nnEvals/s = 10.0"
          + " nnBatches/s = 10.0 avgBatchSize = 1.0 (1.0 secs)";

  @TempDir Path root;
  private Config previousConfig;

  @BeforeEach
  void useRuntimeFolder() {
    previousConfig = Lizzie.config;
    Lizzie.config = ConfigTestHelper.createForTests(root.resolve("runtime"));
  }

  @AfterEach
  void restoreConfig() {
    Lizzie.config = previousConfig;
  }

  @Test
  void driverGateOpensAt61692AndNeedsAWindowsVersion() {
    assertNull(CudaInt8Support.driverGate("616.92"));
    assertNull(CudaInt8Support.driverGate(" 616.95 "));
    assertNull(CudaInt8Support.driverGate("620.05"));
    assertNull(CudaInt8Support.driverGate("700.00"));
    assertEquals(Int8Decision.OFF_DRIVER, CudaInt8Support.driverGate("616.91"));
    assertEquals(Int8Decision.OFF_DRIVER, CudaInt8Support.driverGate("610.88"));
    assertEquals(Int8Decision.OFF_DRIVER, CudaInt8Support.driverGate("566.36"));
    assertEquals(Int8Decision.OFF_DRIVER, CudaInt8Support.driverGate("615.99"));
    assertEquals(Int8Decision.OFF_DRIVER_UNKNOWN, CudaInt8Support.driverGate(""));
    assertEquals(Int8Decision.OFF_DRIVER_UNKNOWN, CudaInt8Support.driverGate(null));
    assertEquals(Int8Decision.OFF_DRIVER_UNKNOWN, CudaInt8Support.driverGate("580.95.05"));
    assertEquals(Int8Decision.OFF_DRIVER_UNKNOWN, CudaInt8Support.driverGate("unknown"));
    assertEquals(Int8Decision.OFF_DRIVER_UNKNOWN, CudaInt8Support.driverGate("99999999999.1"));
  }

  @Test
  void gpuGateAllowsOnlyComputeCapability89AndEveryGpuMustBeKnown() {
    assertNull(CudaInt8Support.gpuGate(gpus("8.9")));
    assertNull(CudaInt8Support.gpuGate(gpus("8.9,8.9")));
    assertEquals(Int8Decision.OFF_GPU, CudaInt8Support.gpuGate(gpus("8.6")));
    assertEquals(Int8Decision.OFF_GPU, CudaInt8Support.gpuGate(gpus("12.0")));
    assertEquals(Int8Decision.OFF_GPU, CudaInt8Support.gpuGate(gpus("8.0")));
    assertEquals(Int8Decision.OFF_GPU, CudaInt8Support.gpuGate(gpus("8.9,8.6")));
    assertEquals(Int8Decision.OFF_GPU, CudaInt8Support.gpuGate(gpus("8.6,8.9")));
    // A known GPU that is not allowed decides before an unknown one.
    assertEquals(Int8Decision.OFF_GPU, CudaInt8Support.gpuGate(gpus("unknown,8.6")));
    assertEquals(Int8Decision.OFF_GPU_UNKNOWN, CudaInt8Support.gpuGate(gpus("8.9,unknown")));
    assertEquals(Int8Decision.OFF_GPU_UNKNOWN, CudaInt8Support.gpuGate(gpus("none")));
    assertEquals(Int8Decision.OFF_GPU_UNKNOWN, CudaInt8Support.gpuGate(List.of()));
    assertEquals(Int8Decision.OFF_GPU_UNKNOWN, CudaInt8Support.gpuGate(null));
  }

  @Test
  void gateChecksTheDriverBeforeTheGpus() {
    assertNull(CudaInt8Support.gate(new Hardware("616.92", gpus("8.9"))));
    assertEquals(
        Int8Decision.OFF_DRIVER, CudaInt8Support.gate(new Hardware("610.88", gpus("8.6"))));
    assertEquals(
        Int8Decision.OFF_DRIVER_UNKNOWN, CudaInt8Support.gate(new Hardware("", gpus("none"))));
    assertEquals(Int8Decision.OFF_GPU, CudaInt8Support.gate(new Hardware("616.92", gpus("8.6"))));
    assertEquals(
        Int8Decision.OFF_GPU_UNKNOWN, CudaInt8Support.gate(new Hardware("616.92", gpus("none"))));
    assertEquals(Int8Decision.OFF_DRIVER_UNKNOWN, CudaInt8Support.gate(null));
  }

  @Test
  void computeCapabilityTestHookKeepsUnreadableValuesAsUnknown() {
    assertEquals(List.of(), CudaInt8Support.parseComputeCapabilities("none"));
    assertEquals(List.of(), CudaInt8Support.parseComputeCapabilities(" NONE "));
    assertEquals(List.of(), CudaInt8Support.parseComputeCapabilities(""));
    assertEquals(List.of(), CudaInt8Support.parseComputeCapabilities(null));
    List<Gpu> parsed = CudaInt8Support.parseComputeCapabilities(" 8.9 , 12.0,sm89, ,8.6");
    assertEquals(List.of("8.9", "12.0", "", "", "8.6"), capabilities(parsed));
  }

  @Test
  void probeWithBothInt8LinesAndTheExpectedGraphsStateIsSupported() {
    assertVerdict(ProbeVerdict.SUPPORTED, success(QKV, FFN, GRAPHS), true);
    assertVerdict(ProbeVerdict.SUPPORTED, success(QKV, FFN), false);
  }

  @Test
  void graphsLineMustMatchTheExpectedState() {
    ProbeOutcome noGraphs = classify(success(QKV, FFN), true);
    assertEquals(ProbeVerdict.NO_GRAPHS, noGraphs.verdict());
    assertTrue(noGraphs.expectedGraphs());
    assertFalse(noGraphs.graphsLineSeen());
    assertEquals(Int8Decision.OFF_NO_GRAPHS, noGraphs.verdict().decision());

    ProbeOutcome mismatch = classify(success(QKV, FFN, GRAPHS), false);
    assertEquals(ProbeVerdict.GRAPHS_MISMATCH, mismatch.verdict());
    assertFalse(mismatch.expectedGraphs());
    assertTrue(mismatch.graphsLineSeen());
    assertEquals(Int8Decision.OFF_GRAPHS_MISMATCH, mismatch.verdict().decision());
  }

  @Test
  void engineRejectionsDecideBeforeTheGenericFailureRow() {
    // KataGo throws at startup: the line carries the NN server thread failure prefix and the run
    // exits abnormally without throughput.
    ProbeOutcome unusable = CudaInt8Support.classifyProbe(lines(UNUSABLE), true, 1, false, true, true);
    assertEquals(ProbeVerdict.UNSUPPORTED_GPU_OR_BUILD, unusable.verdict());
    assertEquals(Int8Decision.OFF_ENGINE, unusable.verdict().decision());
    assertTrue(unusable.evidence().contains("INT8 kernels are not usable here"));

    ProbeOutcome noCutlass =
        CudaInt8Support.classifyProbe(lines(NO_CUTLASS), true, 1, false, true, true);
    assertEquals(ProbeVerdict.UNSUPPORTED_BUILD, noCutlass.verdict());
    assertEquals(Int8Decision.OFF_ENGINE, noCutlass.verdict().decision());
  }

  @Test
  void modelWithARejectedShapeIsNotApplicable() {
    assertVerdict(ProbeVerdict.NOT_APPLICABLE_MODEL, success(ATTENTION_REJECTED, FFN, GRAPHS), true);
    assertVerdict(ProbeVerdict.NOT_APPLICABLE_MODEL, success(QKV, FFN_REJECTED, GRAPHS), true);
    assertVerdict(
        ProbeVerdict.NOT_APPLICABLE_MODEL, success(ATTENTION_REJECTED, FFN_REJECTED, GRAPHS), true);
    ProbeOutcome outcome = classify(success(QKV, FFN_REJECTED, GRAPHS), true);
    assertEquals(Int8Decision.OFF_MODEL, outcome.verdict().decision());
    assertTrue(outcome.evidence().contains("INT8 does not support this FFN shape"));
  }

  // Lines as KataGo a49734b1 logs them (KG-next's KataGo pull request 107), which runs in FP16
  // when it cannot use INT8.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        ", calibrated",
        ", first pair of blocks in FP16",
        ", calibrated, first pair of blocks in FP16"
      })
  void newerEngineNamesInt8OnceForTheWholeModel(String suffix) {
    String blocks = PREFIX + "Cuda backend: using INT8 for transformer blocks" + suffix;
    assertVerdict(ProbeVerdict.SUPPORTED, success(blocks, GRAPHS), true);
    assertVerdict(ProbeVerdict.SUPPORTED, success(blocks), false);
    assertVerdict(ProbeVerdict.NO_GRAPHS, success(blocks), true);
    assertVerdict(ProbeVerdict.GRAPHS_MISMATCH, success(blocks, GRAPHS), false);
    assertEquals(
        ProbeVerdict.FAILED,
        CudaInt8Support.classifyProbe(lines(blocks, GRAPHS, CUDA_ERROR), true, 1, false, true, true)
            .verdict());
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "it needs FP16 and NHWC | UNSUPPORTED_SETTINGS",
        "FP16 is disabled | UNSUPPORTED_SETTINGS",
        "the config changes the attention kernels | UNSUPPORTED_SETTINGS",
        "it needs a neural net size of at most 19x19 | UNSUPPORTED_SETTINGS",
        "it needs compute capability 8.0 or later, and kernels compiled for this GPU"
            + " | UNSUPPORTED_GPU_OR_BUILD",
        "this is a debug build | UNSUPPORTED_BUILD",
        "it does not support the blocks of this neural net | NOT_APPLICABLE_MODEL",
        "a reason this version does not know | UNCONFIRMED"
      })
  void newerEngineSaysWhyItRunsWithoutInt8(String reason, ProbeVerdict expected) {
    String line = PREFIX + "Cuda backend: not using INT8, since " + reason;
    ProbeOutcome outcome = classify(success(line, GRAPHS), true);
    assertEquals(expected, outcome.verdict());
    assertTrue(outcome.evidence().contains(reason), outcome.evidence());
    // Every NN server thread logs its own line; one without INT8 keeps INT8 off.
    String blocks = PREFIX + "Cuda backend: using INT8 for transformer blocks, calibrated";
    assertVerdict(expected, success(blocks, line, GRAPHS), true);
  }

  @Test
  void newerEngineBuiltWithoutInt8IsAnUnsupportedBuild() {
    String ignored =
        PREFIX
            + "WARNING: Cuda backend: ignoring cudaUseInt8 = true, since this version of KataGo was"
            + " compiled without INT8 kernels";
    assertVerdict(ProbeVerdict.UNSUPPORTED_BUILD, success(ignored, GRAPHS), true);
  }

  @Test
  void failedInt8CalibrationIsAFailureEvenThoughTheEngineGoesOn() {
    ProbeOutcome outcome =
        classify(
            success(
                PREFIX + "WARNING: Cuda backend: INT8 calibration failed: singular moments",
                PREFIX + "Cuda backend: not using INT8, since calibration failed",
                GRAPHS),
            true);
    assertEquals(ProbeVerdict.FAILED, outcome.verdict());
    assertTrue(outcome.evidence().contains("singular moments"), outcome.evidence());
  }

  @Test
  void aModelPathThatReadsLikeTheInt8LinesTurnsNothingOn() {
    // The engine logs the path and the model's own name (benchmark.cpp, setup.cpp).
    String[] loaded = {
      PREFIX + "Loaded model C:\\nets\\using INT8 for transformer blocks\\b11.bin.gz",
      PREFIX
          + "After dedups: nnModelFile0 = C:\\nets\\using INT8 for attention QKV projections, using"
          + " INT8 for transformer FFN projections\\using CUDA graphs for forward passes.bin.gz"
          + " useFP16 auto useNHWC auto"
    };
    assertVerdict(ProbeVerdict.UNCONFIRMED, success(loaded[0], GRAPHS), true);
    assertVerdict(ProbeVerdict.UNCONFIRMED, success(loaded[1], GRAPHS), true);
    // Control: the engine's own lines still decide beside those names.
    String blocks = PREFIX + "Cuda backend: using INT8 for transformer blocks, calibrated";
    assertVerdict(ProbeVerdict.SUPPORTED, success(loaded[0], blocks, GRAPHS), true);
    assertVerdict(ProbeVerdict.NO_GRAPHS, success(loaded[1], blocks), true);
  }

  @Test
  void fusedFfnShapeRejectionIsNotAnInt8Rejection() {
    assertVerdict(ProbeVerdict.FAILED, success(QKV, FUSED_FFN_REJECTED, GRAPHS), true);
  }

  @Test
  void runWithoutAnyInt8LineIsUnconfirmed() {
    ProbeOutcome outcome = classify(success(GRAPHS), true);
    assertEquals(ProbeVerdict.UNCONFIRMED, outcome.verdict());
    assertEquals(Int8Decision.OFF_UNCONFIRMED, outcome.verdict().decision());
  }

  @Test
  void abnormalExitsFailureLinesAndTimeoutsFail() {
    assertEquals(
        ProbeVerdict.FAILED,
        CudaInt8Support.classifyProbe(success(QKV, FFN, GRAPHS), true, 3, true, false, true)
            .verdict());
    assertEquals(
        ProbeVerdict.FAILED,
        CudaInt8Support.classifyProbe(success(QKV, FFN, GRAPHS), true, 0, false, false, true)
            .verdict());
    assertEquals(
        ProbeVerdict.FAILED,
        CudaInt8Support.classifyProbe(success(QKV, FFN, GRAPHS), true, 0, true, true, true)
            .verdict());
    ProbeOutcome nonfinite =
        classify(success(QKV, FFN, GRAPHS, "Got nonfinite for policy sum"), true);
    assertEquals(ProbeVerdict.FAILED, nonfinite.verdict());
    assertEquals("Got nonfinite for policy sum", nonfinite.evidence());
    ProbeOutcome timeout =
        CudaInt8Support.classifyProbe(lines(QKV, FFN, GRAPHS), false, -1, false, false, true);
    assertEquals(ProbeVerdict.FAILED, timeout.verdict());
    assertEquals("probe timed out", timeout.evidence());
    ProbeOutcome cudaError =
        CudaInt8Support.classifyProbe(lines(QKV, FFN, GRAPHS, CUDA_ERROR), true, 1, false, true, true);
    assertEquals(ProbeVerdict.FAILED, cudaError.verdict());
    assertTrue(cudaError.evidence().contains("CUDA Error, for cudaMemcpy file <path>"));
    assertEquals(Int8Decision.OFF_FAILED, cudaError.verdict().decision());
  }

  @Test
  void failureLinesAreClassifiedByTheFirstMatchingRule() {
    assertEquals(Optional.of(FailureReason.STARTUP_REJECTED), CudaInt8Support.classifyFailureLine(UNUSABLE));
    assertEquals(Optional.of(FailureReason.STARTUP_REJECTED), CudaInt8Support.classifyFailureLine(NO_CUTLASS));
    assertEquals(
        Optional.of(FailureReason.RUNTIME_CUDA_ERROR), CudaInt8Support.classifyFailureLine(CUDA_ERROR));
    assertEquals(
        Optional.of(FailureReason.RUNTIME_CUDA_ERROR),
        CudaInt8Support.classifyFailureLine("an illegal memory access was encountered"));
    assertEquals(
        Optional.of(FailureReason.RUNTIME_NONFINITE),
        CudaInt8Support.classifyFailureLine("ERROR: NN server thread failed: Got nonfinite for policy"));
    for (String nonfinite :
        List.of(
            "Got nonfinite for policy",
            "Got nonfinite for policy sum",
            "Got nonfinite for nneval value",
            "Got nonfinite for ownership")) {
      assertEquals(
          Optional.of(FailureReason.RUNTIME_NONFINITE),
          CudaInt8Support.classifyFailureLine(nonfinite),
          nonfinite);
    }
    assertEquals(
        Optional.of(FailureReason.RUNTIME_CUDA_ERROR),
        CudaInt8Support.classifyFailureLine(
            "ERROR: NN server thread failed with an exception that is not a std::exception"));
    assertEquals(Optional.empty(), CudaInt8Support.classifyFailureLine(QKV));
    assertEquals(Optional.empty(), CudaInt8Support.classifyFailureLine(ATTENTION_REJECTED));
    assertEquals(Optional.empty(), CudaInt8Support.classifyFailureLine(""));
    assertEquals(Optional.empty(), CudaInt8Support.classifyFailureLine(null));
    assertEquals(
        Optional.of("Got nonfinite for nneval value"),
        CudaInt8Support.firstFailureLine(lines(QKV, "Got nonfinite for nneval value", CUDA_ERROR)));
    assertEquals(Optional.empty(), CudaInt8Support.firstFailureLine(lines(QKV, FFN, THROUGHPUT)));
  }

  @Test
  void onlyTheEnginesOwnWarningIsAFailedCalibration() {
    // The answer to "version" holds what -override-version was given (gtp.cpp).
    for (String typed :
        List.of(
            "= Test build: INT8 calibration failed: comparison",
            PREFIX + "= Test build: INT8 calibration failed: comparison")) {
      assertEquals(Optional.empty(), CudaInt8Support.classifyFailureLine(typed), typed);
    }
    // Control: the warning, with the time stamp and with logTimeStamp = false (logger.cpp). The
    // engine goes on whatever the reason, so a CUDA error in it is no other failure.
    String warning = "WARNING: Cuda backend: INT8 calibration failed: ";
    for (String logged :
        List.of(
            PREFIX + warning + "bad allocation",
            ": " + warning + "bad allocation",
            PREFIX + warning + "CUDA Error, for cudaMemcpy file x.cpp, error out of memory")) {
      assertEquals(
          Optional.of(FailureReason.CALIBRATION_FAILED),
          CudaInt8Support.classifyFailureLine(logged),
          logged);
    }
  }

  @Test
  void valueCheckBoundIsTheBoardAreaPlusKomiPlusOne() {
    assertEquals(19 * 19 + 7.5 + 1, CudaInt8Support.scoreBound(19, 19, 7.5));
    assertEquals(13 * 13 + 6.5 + 1, CudaInt8Support.scoreBound(13, 13, -6.5));
    assertEquals(9 * 9 + 1, CudaInt8Support.scoreBound(9, 9, Double.NaN));
    assertEquals(9 * 13 + 0.5 + 1, CudaInt8Support.scoreBound(9, 13, 0.5));

    assertTrue(implausible(19, 19, 7.5, 50.0, 369.5).isEmpty());
    assertTrue(implausible(19, 19, 7.5, 50.0, -369.5).isEmpty());
    assertTrue(implausible(19, 19, 7.5, 50.0, 369.6).isPresent());
    assertTrue(implausible(19, 19, -7.5, 50.0, -369.6).isPresent());
    assertTrue(implausible(9, 9, 7.0, 50.0, 89.0).isEmpty());
    assertTrue(implausible(9, 9, 7.0, 50.0, 89.5).isPresent());
    assertTrue(implausible(13, 13, 6.5, 50.0, 1e31).isPresent());
    assertTrue(implausible(19, 19, 7.5, 50.0, Double.POSITIVE_INFINITY).isPresent());
    // NaN means the result has no root value.
    assertTrue(implausible(19, 19, 7.5, Double.NaN, Double.NaN).isEmpty());
  }

  @Test
  void valueCheckRejectsWinratesOutsideZeroToHundredPercent() {
    assertTrue(implausible(19, 19, 7.5, 0.0, 0.0).isEmpty());
    assertTrue(implausible(19, 19, 7.5, 100.0, 0.0).isEmpty());
    assertTrue(implausible(19, 19, 7.5, 100.01, 0.0).isPresent());
    assertTrue(implausible(19, 19, 7.5, -0.01, 0.0).isPresent());
    assertTrue(implausible(19, 19, 7.5, Double.POSITIVE_INFINITY, 0.0).isPresent());
  }

  @Test
  void valueCheckLooksAtEveryMove() {
    MoveData good = move("D4", 55.0, 3.5);
    assertTrue(
        CudaInt8Support.implausibleValue(List.of(good), 55.0, 3.5, 19, 19, 7.5).isEmpty());
    Optional<String> score =
        CudaInt8Support.implausibleValue(
            List.of(good, move("Q16", 50.0, -2.0e31)), 55.0, 3.5, 19, 19, 7.5);
    assertTrue(score.isPresent());
    assertTrue(score.get().startsWith("move Q16 score"));
    assertTrue(
        CudaInt8Support.implausibleValue(List.of(move("C3", Double.NaN, 1.0)), 55.0, 3.5, 19, 19, 7.5)
            .isPresent());
    assertTrue(
        CudaInt8Support.implausibleValue(List.of(move("C3", 50.0, Double.NaN)), 55.0, 3.5, 19, 19, 7.5)
            .isPresent());
    List<MoveData> withNull = new ArrayList<>();
    withNull.add(null);
    withNull.add(good);
    assertTrue(CudaInt8Support.implausibleValue(withNull, 55.0, 3.5, 19, 19, 7.5).isEmpty());
    assertTrue(CudaInt8Support.implausibleValue(null, 55.0, 3.5, 19, 19, 7.5).isEmpty());
  }

  @Test
  void probeSignatureFollowsEveryInputAndDisableSignatureIgnoresTheModel() throws Exception {
    Path engine = file("engines/katago/windows-x64-nvidia/katago.exe");
    Path otherEngine = file("engines/katago/windows-x64-nvidia-cuda13/katago.exe");
    Path model = file("weights/a.bin.gz");
    Path otherModel = file("weights/b.bin.gz");
    Path config = file("gtp.cfg");
    Path otherConfig = file("analysis.cfg");
    Hardware ada = new Hardware("616.92", gpus("8.9"));
    Hardware two = new Hardware("616.92", gpus("8.9,8.9"));
    List<String> none = List.of();
    List<String> graphsOff = List.of("cudaUseCudaGraphs=false");
    List<String> fusedOff = List.of("cudaUseFusedFFN=false");

    String base = CudaInt8Support.probeSignature(engine, model, config, "616.92", ada, none);
    assertEquals(base, CudaInt8Support.probeSignature(engine, model, config, "616.92", ada, null));
    for (String changed :
        List.of(
            CudaInt8Support.probeSignature(otherEngine, model, config, "616.92", ada, none),
            CudaInt8Support.probeSignature(engine, otherModel, config, "616.92", ada, none),
            CudaInt8Support.probeSignature(engine, model, otherConfig, "616.92", ada, none),
            CudaInt8Support.probeSignature(engine, model, config, "620.05", ada, none),
            CudaInt8Support.probeSignature(engine, model, config, "616.92", two, none),
            CudaInt8Support.probeSignature(engine, model, config, "616.92", ada, graphsOff),
            CudaInt8Support.probeSignature(engine, model, config, "616.92", ada, fusedOff))) {
      assertNotEquals(base, changed);
    }
    assertTrue(base.startsWith("v3|"));

    String marker = CudaInt8Support.disableSignature(engine, "616.92", ada);
    assertTrue(marker.startsWith("v2|"), "a new probe version keeps the markers in force");
    assertEquals(marker, CudaInt8Support.disableSignature(engine, "616.92", ada));
    assertFalse(marker.contains(model.toString()));
    assertNotEquals(marker, CudaInt8Support.disableSignature(otherEngine, "616.92", ada));
    assertNotEquals(marker, CudaInt8Support.disableSignature(engine, "620.05", ada));
    assertNotEquals(marker, CudaInt8Support.disableSignature(engine, "616.92", two));
  }

  @Test
  void probeKeyFollowsEveryConfigFileInOrderAndOneFileKeepsItsKey() throws Exception {
    Path engine = file("engines/katago/windows-x64-nvidia/katago.exe");
    Path model = file("weights/a.bin.gz");
    Path config = file("gtp.cfg");
    Path override = file("override.cfg");
    Hardware ada = new Hardware("616.92", gpus("8.9"));
    List<String> none = List.of();

    String single = CudaInt8Support.probeSignature(engine, model, config, "616.92", ada, none);
    // A stored result of a one-config command keeps its key.
    assertEquals(
        single,
        CudaInt8Support.probeSignature(engine, model, List.of(config), "616.92", ada, none));
    assertFalse(single.contains("config+"), single);
    String both =
        CudaInt8Support.probeSignature(
            engine, model, List.of(config, override), "616.92", ada, none);
    assertNotEquals(single, both);
    assertNotEquals(
        both,
        CudaInt8Support.probeSignature(
            engine, model, List.of(override, config), "616.92", ada, none));
    Files.writeString(override, "cudaUseCudaGraphs = false\n");
    assertNotEquals(
        both,
        CudaInt8Support.probeSignature(
            engine, model, List.of(config, override), "616.92", ada, none));
  }

  @Test
  void probeResultsAreStoredPerSignatureAndReplaced() throws Exception {
    assertTrue(CudaInt8Support.storedProbes().isEmpty());
    CudaInt8Support.storeProbe(
        "sig-a", new ProbeOutcome(ProbeVerdict.SUPPORTED, false, false, "tab\there"));
    CudaInt8Support.storeProbe("sig-b", new ProbeOutcome(ProbeVerdict.NO_GRAPHS, true, false, ""));
    CudaInt8Support.storeProbe("sig-a", new ProbeOutcome(ProbeVerdict.FAILED, true, true, "late"));

    List<CudaInt8Support.StoredProbe> probes = CudaInt8Support.storedProbes();
    assertEquals(2, probes.size());
    assertEquals("sig-b", probes.get(0).signature());
    CudaInt8Support.StoredProbe a = CudaInt8Support.storedProbe("sig-a").orElseThrow();
    assertEquals(ProbeVerdict.FAILED, a.verdict());
    assertTrue(a.expectedGraphs());
    assertTrue(a.graphsLineSeen());
    assertEquals("late", a.evidence());
    CudaInt8Support.StoredProbe b = CudaInt8Support.storedProbe("sig-b").orElseThrow();
    assertTrue(b.expectedGraphs());
    assertFalse(b.graphsLineSeen());
    assertEquals(Optional.empty(), CudaInt8Support.storedProbe("sig-c"));
    assertFalse(Files.exists(storedFile("int8-capability-v2.txt.tmp")));
  }

  @Test
  void disableMarkerKeepsTheFirstReason() throws Exception {
    CudaInt8Support.writeDisableMarker("engine-a", FailureReason.RUNTIME_NONFINITE, "first");
    CudaInt8Support.writeDisableMarker("engine-a", FailureReason.RUNTIME_CUDA_ERROR, "second");
    CudaInt8Support.DisableMarker marker = CudaInt8Support.disableMarker("engine-a").orElseThrow();
    assertEquals(FailureReason.RUNTIME_NONFINITE, marker.reason());
    assertEquals("first", marker.evidence());
    assertEquals(1, CudaInt8Support.disableMarkers().size());
  }

  @Test
  void heldMarkerIsInForceBeforeItIsSavedAndItsSaveKeepsTheFirstReason() throws Exception {
    CudaInt8Support.holdDisableMarker("engine-a", FailureReason.RUNTIME_NONFINITE, "first");

    assertEquals(
        FailureReason.RUNTIME_NONFINITE,
        CudaInt8Support.disableMarker("engine-a").orElseThrow().reason());
    assertFalse(Files.exists(storedFile(CudaInt8Support.DISABLED_FILE)), "held, not saved");

    CudaInt8Support.writeDisableMarker("engine-a", FailureReason.RUNTIME_CUDA_ERROR, "second");
    String saved =
        Files.readString(storedFile(CudaInt8Support.DISABLED_FILE), StandardCharsets.UTF_8);
    assertTrue(saved.startsWith("engine-a\tRUNTIME_NONFINITE\t"), saved);

    // "Check now / retry" clears a marker that is only held, too.
    CudaInt8Support.holdDisableMarker("engine-b", FailureReason.RUNTIME_NONFINITE, "held");
    CudaInt8Support.clearStoredState();
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
  }

  @Test
  void markerThatCannotBeSavedHoldsForTheSessionAndALaterSaveKeepsItsReason()
      throws Exception {
    // A file where the options folder belongs: every save fails.
    Path folder = CudaInt8Support.optionsDirectory();
    Files.createDirectories(folder.getParent());
    Files.writeString(folder, "not a folder");

    org.junit.jupiter.api.Assertions.assertThrows(
        java.io.IOException.class,
        () ->
            CudaInt8Support.writeDisableMarker(
                "engine-a", FailureReason.RUNTIME_NONFINITE, "first"));

    assertEquals(
        FailureReason.RUNTIME_NONFINITE,
        CudaInt8Support.disableMarker("engine-a").orElseThrow().reason());
    assertEquals(1, CudaInt8Support.disableMarkers().size());
    assertTrue(CudaInt8Support.disableMarker("engine-b").isEmpty());
    // Another runtime folder keeps its own state.
    Config session = Lizzie.config;
    Lizzie.config = ConfigTestHelper.createForTests(root.resolve("other-runtime"));
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
    Lizzie.config = session;

    // Once the folder can be written, the next failure saves the first reason.
    Files.delete(folder);
    CudaInt8Support.writeDisableMarker("engine-a", FailureReason.RUNTIME_CUDA_ERROR, "second");
    String saved =
        Files.readString(storedFile(CudaInt8Support.DISABLED_FILE), StandardCharsets.UTF_8);
    assertTrue(saved.startsWith("engine-a\tRUNTIME_NONFINITE\t"), saved);
    assertEquals(1, CudaInt8Support.disableMarkers().size());

    CudaInt8Support.clearStoredState();
    assertTrue(CudaInt8Support.disableMarker("engine-a").isEmpty());
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
  }

  @Test
  void failedProbeTurnsInt8OffWhicheverOfItsTwoRecordsCannotBeSaved() throws Exception {
    ProbeOutcome failed = new ProbeOutcome(ProbeVerdict.FAILED, true, true, "Got nonfinite");
    ProbeOutcome passed = new ProbeOutcome(ProbeVerdict.SUPPORTED, true, true, "");
    // A folder where a file's temporary copy goes: that file cannot be saved.
    Path resultCopy = storedFile(CudaInt8Support.CAPABILITY_FILE + ".tmp");
    Files.createDirectories(resultCopy);

    java.io.IOException resultUnsaved =
        org.junit.jupiter.api.Assertions.assertThrows(
            java.io.IOException.class,
            () -> CudaInt8Support.recordProbe("probe-a", "engine-a", failed));
    assertEquals(
        FailureReason.PROBE_FAILED,
        CudaInt8Support.disableMarker("engine-a").orElseThrow().reason());
    assertTrue(Files.exists(storedFile(CudaInt8Support.DISABLED_FILE)), "the marker was saved");
    assertTrue(CudaInt8Support.storedProbes().isEmpty());
    assertEquals(0, resultUnsaved.getSuppressed().length);

    Files.delete(resultCopy);
    Path markerCopy = storedFile(CudaInt8Support.DISABLED_FILE + ".tmp");
    Files.createDirectories(markerCopy);
    org.junit.jupiter.api.Assertions.assertThrows(
        java.io.IOException.class,
        () -> CudaInt8Support.recordProbe("probe-b", "engine-b", failed));
    assertEquals(
        FailureReason.PROBE_FAILED,
        CudaInt8Support.disableMarker("engine-b").orElseThrow().reason());
    assertEquals("probe-b", CudaInt8Support.storedProbes().get(0).signature());

    Files.createDirectories(resultCopy);
    java.io.IOException bothUnsaved =
        org.junit.jupiter.api.Assertions.assertThrows(
            java.io.IOException.class,
            () -> CudaInt8Support.recordProbe("probe-c", "engine-c", failed));
    assertEquals(1, bothUnsaved.getSuppressed().length);
    assertTrue(CudaInt8Support.disableMarker("engine-c").isPresent());

    // A probe that did not fail writes no marker.
    Files.delete(resultCopy);
    CudaInt8Support.recordProbe("probe-d", "engine-d", passed);
    assertTrue(CudaInt8Support.disableMarker("engine-d").isEmpty());
  }

  @Test
  void clearForgetsBothFilesAndForgetStoredProbesKeepsTheMarkers() throws Exception {
    CudaInt8Support.storeProbe("sig", new ProbeOutcome(ProbeVerdict.SUPPORTED, true, true, ""));
    CudaInt8Support.writeDisableMarker("engine", FailureReason.STARTUP_REJECTED, "rejected");

    CudaInt8Support.forgetStoredProbes();
    assertTrue(CudaInt8Support.storedProbes().isEmpty());
    assertTrue(CudaInt8Support.disableMarker("engine").isPresent());

    CudaInt8Support.storeProbe("sig", new ProbeOutcome(ProbeVerdict.SUPPORTED, true, true, ""));
    CudaInt8Support.clearStoredState();
    assertTrue(CudaInt8Support.storedProbes().isEmpty());
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
    // Clearing again with nothing stored is fine.
    CudaInt8Support.clearStoredState();
  }

  @Test
  void storedFilesKeepTheNewestSixteenLinesAndSkipUnreadableOnes() throws Exception {
    for (int i = 0; i < 20; i++) {
      CudaInt8Support.storeProbe(
          "sig-" + i, new ProbeOutcome(ProbeVerdict.SUPPORTED, true, true, ""));
    }
    List<CudaInt8Support.StoredProbe> probes = CudaInt8Support.storedProbes();
    assertEquals(16, probes.size());
    assertEquals("sig-4", probes.get(0).signature());
    assertEquals("sig-19", probes.get(15).signature());

    Path file = storedFile("int8-capability-v2.txt");
    String stored = Files.readString(file, StandardCharsets.UTF_8);
    assertFalse(stored.contains("\r"));
    Files.writeString(
        file,
        stored
            + "sig-x\tNOT_A_VERDICT\ton\tyes\t1\t\n"
            + "sig-y\tSUPPORTED\ton\tyes\tnot-a-number\t\n"
            + "too\tfew\n",
        StandardCharsets.UTF_8);
    assertEquals(16, CudaInt8Support.storedProbes().size());
  }

  @Test
  void withoutARuntimeFolderNothingIsReadAndWritesFail() {
    Lizzie.config = null;
    assertTrue(CudaInt8Support.storedProbes().isEmpty());
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
    org.junit.jupiter.api.Assertions.assertThrows(
        java.io.IOException.class,
        () ->
            CudaInt8Support.storeProbe(
                "sig", new ProbeOutcome(ProbeVerdict.SUPPORTED, true, true, "")));
  }

  @Test
  void evidenceIsOneShortLineWithoutPaths() {
    assertEquals("", CudaInt8Support.sanitizeEvidence(null));
    assertEquals("a b c", CudaInt8Support.sanitizeEvidence(" a\tb\r\nc "));
    assertEquals(
        "failed at <path> and <path> or <path> <path>",
        CudaInt8Support.sanitizeEvidence(
            "failed at C:\\Users\\name\\katago.exe and /home/name/katago or ~/x D:/models/a.bin.gz"));
    assertEquals("ratio 1/2 stays", CudaInt8Support.sanitizeEvidence("ratio 1/2 stays"));
    String longText = "x".repeat(400);
    String cut = CudaInt8Support.sanitizeEvidence(longText);
    assertEquals(CudaInt8Support.MAX_EVIDENCE_LENGTH + 3, cut.length());
    assertTrue(cut.endsWith("..."));
  }

  @Test
  void reasonKeysNameEveryDecision() {
    assertEquals("AutoSetup.cudaInt8Status.active", CudaInt8Support.reasonKey(Int8Decision.ACTIVE));
    assertEquals(
        "AutoSetup.cudaInt8Status.off_graphs_mismatch",
        CudaInt8Support.reasonKey(Int8Decision.OFF_GRAPHS_MISMATCH));
  }

  @Test
  void diagnosticSnapshotShowsSettingsGatesDecisionsAndHashedSignatures() throws Exception {
    Lizzie.config.katagoCudaInt8Experimental = true;
    Lizzie.config.katagoCudaInt8GraphsOff = true;
    CudaInt8Support.recordDecision("MAIN_GTP", Int8Decision.ACTIVE);
    String probeSignature = "v2|engine=" + root.resolve("katago.exe") + "|model=secret-model";
    String markerSignature = "v2|engine=" + root.resolve("katago.exe") + "|driver=610.88";
    CudaInt8Support.storeProbe(
        probeSignature, new ProbeOutcome(ProbeVerdict.SUPPORTED, false, false, ""));
    CudaInt8Support.writeDisableMarker(
        markerSignature, FailureReason.RUNTIME_NONFINITE, "Got nonfinite for policy");

    JSONObject snapshot =
        CudaInt8Support.diagnosticSnapshot(
            Optional.of(new Hardware("610.88", List.of(new Gpu("NVIDIA GeForce RTX 4090", "8.9")))));

    JSONObject settings = snapshot.getJSONObject("settings");
    assertTrue(settings.getBoolean(CudaKernelOptions.INT8_EXPERIMENTAL_KEY));
    assertEquals("off", settings.getString(CudaKernelOptions.INT8_GRAPHS_KEY));
    JSONObject gates = snapshot.getJSONObject("gates");
    assertEquals("616.92", gates.getString("minDriverVersion"));
    assertEquals("detected", gates.getString("hardware"));
    assertEquals("OFF_DRIVER", gates.getString("driver"));
    assertEquals("pass", gates.getString("gpu"));
    assertEquals(
        "NVIDIA GeForce RTX 4090",
        gates.getJSONArray("gpus").getJSONObject(0).getString("name"));
    assertEquals(
        "ACTIVE", snapshot.getJSONObject("lastDecisions").getJSONObject("MAIN_GTP").getString("decision"));
    JSONArray probes = snapshot.getJSONArray("probes");
    assertEquals(1, probes.length());
    assertEquals("SUPPORTED", probes.getJSONObject(0).getString("verdict"));
    assertEquals(12, probes.getJSONObject(0).getString("signatureId").length());
    JSONArray markers = snapshot.getJSONArray("disableMarkers");
    assertEquals("RUNTIME_NONFINITE", markers.getJSONObject(0).getString("reason"));
    String text = snapshot.toString();
    assertFalse(text.contains("secret-model"), text);
    assertFalse(text.contains(root.toString()), text);

    JSONObject undetected = CudaInt8Support.diagnosticSnapshot(Optional.empty());
    assertEquals("not-detected", undetected.getJSONObject("gates").getString("hardware"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"Windows 11", "Linux"})
  void diagnosticSnapshotReportsThePlatformGate(String os) {
    String previous = System.getProperty("os.name");
    try {
      System.setProperty("os.name", os);
      String platform =
          CudaInt8Support.diagnosticSnapshot(Optional.empty())
              .getJSONObject("gates")
              .getString("platform");
      assertEquals(os.startsWith("Windows") ? "pass" : "OFF_PLATFORM", platform);
    } finally {
      System.setProperty("os.name", previous);
    }
  }

  private static void assertVerdict(ProbeVerdict expected, String output, boolean expectGraphs) {
    assertEquals(expected, classify(output, expectGraphs).verdict(), output);
  }

  private static ProbeOutcome classify(String output, boolean expectGraphs) {
    return CudaInt8Support.classifyProbe(output, true, 0, true, false, expectGraphs);
  }

  private static String success(String... lines) {
    List<String> all = new ArrayList<>(List.of(lines));
    all.add(THROUGHPUT);
    return String.join("\n", all) + "\n";
  }

  private static String lines(String... lines) {
    return String.join("\n", lines) + "\n";
  }

  private static List<Gpu> gpus(String capabilities) {
    return CudaInt8Support.parseComputeCapabilities(capabilities);
  }

  private static List<String> capabilities(List<Gpu> gpus) {
    List<String> values = new ArrayList<>();
    for (Gpu gpu : gpus) values.add(gpu.computeCapability());
    return values;
  }

  private static Optional<String> implausible(
      int width, int height, double komi, double winrate, double score) {
    return CudaInt8Support.implausibleValue(List.of(), winrate, score, width, height, komi);
  }

  private static MoveData move(String coordinate, double winrate, double scoreMean) {
    MoveData move = new MoveData();
    move.coordinate = coordinate;
    move.winrate = winrate;
    move.scoreMean = scoreMean;
    return move;
  }

  private Path file(String relative) throws Exception {
    Path path = root.resolve(relative);
    Files.createDirectories(path.getParent());
    return Files.writeString(path, "x");
  }

  private Path storedFile(String name) {
    return CudaInt8Support.optionsDirectory().resolve(name);
  }
}
