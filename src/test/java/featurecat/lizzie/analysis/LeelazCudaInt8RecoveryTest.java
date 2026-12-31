package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.katago.CudaInt8Support;
import featurecat.lizzie.util.katago.CudaKernelOptions;
import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The main engine's handling of an INT8 launch that fails or returns impossible values. */
class LeelazCudaInt8RecoveryTest {
  private static final String DRIVER = "lizzie.opencl.nvidiaDriverVersion";
  private static final String CAPABILITIES = CudaInt8Support.COMPUTE_CAPABILITIES_PROPERTY;
  private static final String SANE =
      "move D4 visits 10 winrate 0.55 scoreLead 3.5 prior 0.1 order 0 pv D4 Q16"
          + " rootInfo visits 10 winrate 0.55 scoreLead 3.5";
  private static final String CORRUPT =
      "move D4 visits 10 winrate 0.55 scoreLead -2.5e+31 prior 0.1 order 0 pv D4 Q16"
          + " rootInfo visits 10 winrate 0.55 scoreLead -2.5e+31";

  @TempDir Path root;
  private Config previousConfig;
  private Board previousBoard;
  private Leelaz previousEngine;
  private Leelaz previousSecondEngine;
  private String previousOsName;
  private String previousDriver;
  private String previousCapabilities;
  private static final String CALIBRATION_FAILED =
      "2026-12-27 12:00:00+0900: WARNING: Cuda backend: INT8 calibration failed: ";
  private Path enginePath;
  private Path modelPath;

  @BeforeAll
  static void initializeProcessSupportWithTheHostOs() throws Exception {
    // The JDK picks its process launcher from os.name once; do it before simulating Windows.
    if (Files.isExecutable(Path.of("/bin/true"))) {
      assertEquals(0, new ProcessBuilder("/bin/true").start().waitFor());
    }
  }

  @BeforeEach
  void simulateAnInt8Launch() throws Exception {
    previousConfig = Lizzie.config;
    previousBoard = Lizzie.board;
    previousEngine = Lizzie.leelaz;
    previousSecondEngine = Lizzie.leelaz2;
    previousOsName = System.getProperty("os.name");
    previousDriver = System.getProperty(DRIVER);
    previousCapabilities = System.getProperty(CAPABILITIES);
    System.setProperty("os.name", "Windows 11");
    System.setProperty(DRIVER, "616.92");
    System.setProperty(CAPABILITIES, "8.9");
    Lizzie.config = ConfigTestHelper.createForTests(root.resolve("runtime-root"));
    Lizzie.config.katagoCudaInt8Experimental = true;
    enginePath = touch(root.resolve("engines/katago/windows-x64-nvidia/katago.exe"));
    modelPath = touch(root.resolve("weights/current.bin.gz"));
  }

  @AfterEach
  void restore() {
    restoreProperty("os.name", previousOsName);
    restoreProperty(DRIVER, previousDriver);
    restoreProperty(CAPABILITIES, previousCapabilities);
    Lizzie.config = previousConfig;
    Lizzie.board = previousBoard;
    Lizzie.leelaz = previousEngine;
    Lizzie.leelaz2 = previousSecondEngine;
  }

  @Test
  void failureLineTurnsInt8OffAndRestartsTheEngineOnceWithoutIt() throws Exception {
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    Lizzie.board = restoreBoard();
    Lizzie.leelaz = engine;
    Lizzie.leelaz2 = null;
    Object binding = bindInt8Launch(engine, new ExitedProcess(1, ""));
    engine.started = true;
    engine.isLoaded = true;

    observe(engine, binding, "ERROR: NN server thread failed: Got nonfinite for policy");
    observe(engine, binding, "ERROR: NN server thread failed: CUDA Error, for cudaMemcpy");

    CudaInt8Support.DisableMarker marker =
        CudaInt8Support.disableMarker(KataGoRuntimeHelper.cudaInt8DisableSignature(enginePath))
            .orElseThrow();
    assertEquals(CudaInt8Support.FailureReason.RUNTIME_NONFINITE, marker.reason());
    // The restart decides INT8 again and finds it off for this engine, driver and GPU.
    assertEquals(
        CudaKernelOptions.Int8Decision.OFF_FAILED,
        KataGoRuntimeHelper.resolveCudaKernelChoice(
                enginePath,
                command(),
                CudaKernelOptions.Choice.current(),
                KataGoRuntimeHelper.LaunchPurpose.MAIN_GTP)
            .int8());

    assertTrue(invokeRecovery(engine, binding));
    assertTrue(engine.recoveryStarted.await(2, TimeUnit.SECONDS));
    assertFalse(invokeRecovery(engine, binding), "only one automatic restart per launch");
    assertTrue(
        engine.recoverySettled.await(2, TimeUnit.SECONDS),
        "the restart must settle before the fixture restores global state");
    assertEquals(1, engine.restartCount);
    Lizzie.engineStartupStatus.ready();
  }

  @Test
  void restartAfterACatalogReorderStartsTheSameEntry() throws Exception {
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    Lizzie.board = restoreBoard();
    Lizzie.leelaz = engine;
    Lizzie.leelaz2 = null;
    Object binding = bindInt8Launch(engine, new ExitedProcess(1, ""));
    engine.started = true;
    engine.isLoaded = true;
    try (StartedCatalogEntry entry = new StartedCatalogEntry(engine)) {
      entry.refresh("First", "Last", StartedCatalogEntry.NAME);
      observe(engine, binding, "ERROR: NN server thread failed: Got nonfinite for policy");

      assertTrue(invokeRecovery(engine, binding));
      assertTrue(engine.recoverySettled.await(5, TimeUnit.SECONDS));
      assertEquals(2, engine.restartedIndex);
      assertEquals(StartedCatalogEntry.NAME, engine.currentEnginename);
    }
    Lizzie.engineStartupStatus.ready();
  }

  @Test
  void removedEntryIsNotRestarted() throws Exception {
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    Lizzie.board = restoreBoard();
    Lizzie.leelaz = null;
    Lizzie.leelaz2 = engine;
    Object binding = bindInt8Launch(engine, new ExitedProcess(1, ""));
    engine.started = true;
    engine.isLoaded = true;
    try (StartedCatalogEntry entry = new StartedCatalogEntry(engine)) {
      entry.refresh("First", "Last");
      observe(engine, binding, "ERROR: NN server thread failed: Got nonfinite for policy");

      assertFalse(invokeRecovery(engine, binding), "Last now has the removed entry's number");
      assertEquals(0, engine.restartCount);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void failureWindowIsNotShownForAnEntryRemovedBeforeItOpens(boolean removed) throws Exception {
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    Lizzie.board = restoreBoard();
    Lizzie.leelaz = null;
    Lizzie.leelaz2 = engine;
    Object binding = bindInt8Launch(engine, new ExitedProcess(1, ""));
    engine.started = true;
    engine.isLoaded = true;
    observe(engine, binding, "ERROR: NN server thread failed: Got nonfinite for policy");

    SwingUtilities.invokeAndWait(
        () -> {
          try {
            assertTrue(invokeRecovery(engine, binding));
            assertTrue(engine.recoveryStarted.await(5, TimeUnit.SECONDS));
            // The failure is reported on this thread, so its window waits for this turn to end.
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
              if (thread.getName().equals("katago-cuda-int8-recovery")) thread.join(5000);
            }
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
              if (thread.getName().equals("lizzie-automatic-engine-restart")) thread.join(5000);
            }
          } catch (Exception failure) {
            throw new AssertionError(failure);
          }
          assertTrue(engine.isDownWithError);
          engine.setRemovedFromCatalog(removed);
        });
    SwingUtilities.invokeAndWait(() -> {});

    assertEquals(removed ? 1 : 0, engine.recoverySettled.getCount());
  }

  @Test
  void markerThatCannotBeSavedStillRestartsTheEngineWithoutInt8() throws Exception {
    // A file where the options folder belongs: the marker cannot be saved.
    Path folder = CudaInt8Support.optionsDirectory();
    Files.createDirectories(folder.getParent());
    Files.writeString(folder, "not a folder");
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    Lizzie.board = restoreBoard();
    Lizzie.leelaz = engine;
    Lizzie.leelaz2 = null;
    Object binding = bindInt8Launch(engine, new ExitedProcess(1, ""));
    engine.started = true;
    engine.isLoaded = true;

    observe(engine, binding, "ERROR: NN server thread failed: Got nonfinite for policy");

    assertFalse(Files.isDirectory(folder), "the marker was not saved");
    // The restart decides INT8 again and finds it off for the rest of this session.
    CudaKernelOptions.Choice restart =
        KataGoRuntimeHelper.resolveCudaKernelChoice(
            enginePath,
            command(),
            CudaKernelOptions.Choice.current(),
            KataGoRuntimeHelper.LaunchPurpose.MAIN_GTP);
    assertEquals(CudaKernelOptions.Int8Decision.OFF_FAILED, restart.int8());
    assertTrue(invokeRecovery(engine, binding));
    assertTrue(engine.recoveryStarted.await(2, TimeUnit.SECONDS));
    assertTrue(
        engine.recoverySettled.await(2, TimeUnit.SECONDS),
        "the restart must settle before the fixture restores global state");
    assertEquals(1, engine.restartCount);
    Lizzie.engineStartupStatus.ready();
  }

  @Test
  void restartAfterAFailureLineDecidesWithoutInt8BeforeAnyProbeWhileTheMarkerIsSaved()
      throws Exception {
    assumeShell();
    List<String> launch = passingInt8Launch();
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    Object binding = bindInt8Launch(engine, new ExitedProcess(1, ""));
    assertRestartDecidesWithoutInt8WhileTheMarkerIsSaved(
        launch,
        engine,
        () -> observe(engine, binding, "ERROR: NN server thread failed: Got nonfinite for policy"));
  }

  @Test
  void restartAfterAnImplausibleValueDecidesWithoutInt8BeforeAnyProbeWhileTheMarkerIsSaved()
      throws Exception {
    assumeShell();
    List<String> launch = passingInt8Launch();
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    setField(engine, "isKatago", true);
    bindInt8Launch(engine, new ExitedProcess(0, ""));
    assertRestartDecidesWithoutInt8WhileTheMarkerIsSaved(
        launch,
        engine,
        () ->
            assertThrows(
                InvocationTargetException.class,
                () -> invoke(engine, "parseAnalysisInfoPayload", CORRUPT)));
  }

  /**
   * Runs {@code failure} on a reader thread of an INT8 launch whose passing check was not kept,
   * and decides the restart after the failure is published and before its marker is saved. The
   * engine is bound after {@link #passingInt8Launch} wrote it, as a launch takes its disable key.
   */
  private void assertRestartDecidesWithoutInt8WhileTheMarkerIsSaved(
      List<String> launch, Leelaz engine, ThrowingRunnable failure) throws Exception {
    assertEquals(CudaKernelOptions.Int8Decision.ACTIVE, decide(launch).int8());
    // The pass was not kept, so a decision that misses the failure would probe again.
    CudaInt8Support.forgetStoredProbes();
    AtomicReference<Throwable> readerError = new AtomicReference<>();
    Thread reader =
        new Thread(
            () -> {
              try {
                failure.run();
              } catch (Throwable error) {
                readerError.set(error);
              }
            });
    Path savedMarkers = CudaInt8Support.optionsDirectory().resolve("int8-disabled-v2.txt");
    CudaKernelOptions.Choice restart;
    // The reader publishes the failure, then waits here to save the marker: the window in which
    // an automatic restart decides. This thread holds the lock, so its own reads of the stored
    // state do not wait for the reader.
    synchronized (storeLock()) {
      reader.start();
      awaitPublishedFailure(engine);
      assertFalse(Files.exists(savedMarkers), "the marker is not saved yet");
      restart = decide(launch);
    }
    reader.join(TimeUnit.SECONDS.toMillis(5));
    assertFalse(reader.isAlive());
    assertEquals(null, readerError.get());

    assertEquals(CudaKernelOptions.Int8Decision.OFF_FAILED, restart.int8());
    List<String> retry =
        restart.withLaunchOverrides(launch, enginePath, KataGoRuntimeHelper.LaunchPurpose.MAIN_GTP);
    assertEquals("false", KataGoCommandSpec.parse(retry).effectiveOverrides().get("cudaUseInt8"));
    assertEquals(1, probeRuns(), "the restart ran no INT8 probe");
    assertEquals(
        "OFF_FAILED",
        CudaInt8Support.diagnosticSnapshot(KataGoRuntimeHelper.cachedNvidiaHardware())
            .getJSONObject("lastDecisions")
            .getJSONObject("MAIN_GTP")
            .getString("decision"));
    assertTrue(Files.exists(savedMarkers), "the reader saved the marker once it could");
  }

  @Test
  void checkNowAfterAnInt8FailureLetsTheNextStartDecideAgain() throws Exception {
    assumeShell();
    List<String> launch = passingInt8Launch();
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    Object binding = bindInt8Launch(engine, new ExitedProcess(1, ""));
    observe(engine, binding, "ERROR: NN server thread failed: Got nonfinite for policy");
    assertEquals(CudaKernelOptions.Int8Decision.OFF_FAILED, decide(launch).int8());
    assertEquals(0, probeRuns());

    CudaInt8Support.clearStoredState();

    assertEquals(CudaKernelOptions.Int8Decision.ACTIVE, decide(launch).int8());
    assertEquals(1, probeRuns());
  }

  @Test
  void startupRejectionAlsoForgetsTheStoredProbeResults() throws Exception {
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    Object binding = bindInt8Launch(engine, new ExitedProcess(1, ""));
    CudaInt8Support.storeProbe(
        "probe", new CudaInt8Support.ProbeOutcome(CudaInt8Support.ProbeVerdict.SUPPORTED, true, true, ""));

    observe(
        engine,
        binding,
        "ERROR: NN server thread failed: Cuda backend: cudaUseInt8=true but the INT8 kernels are"
            + " not usable here (requires a functional sm_80+ build)");

    assertEquals(
        CudaInt8Support.FailureReason.STARTUP_REJECTED,
        CudaInt8Support.disableMarkers().get(0).reason());
    assertTrue(CudaInt8Support.storedProbes().isEmpty());
  }

  @Test
  void launchesWithoutInt8AndHarmlessLinesLeaveInt8Alone() throws Exception {
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    Object binding = bindInt8Launch(engine, new ExitedProcess(1, ""));
    observe(engine, binding, "Cuda backend: using INT8 for attention QKV projections");
    assertFalse(invokeRecovery(engine, binding), "no failure line, no INT8 restart");

    RecordingInt8Leelaz plain = new RecordingInt8Leelaz();
    ExitedProcess process = new ExitedProcess(1, "");
    setField(plain, "process", process);
    initializeStreams(plain, process);
    Object plainBinding = invoke(plain, "currentReaderStreamBinding");
    observe(plain, plainBinding, "Got nonfinite for policy");
    assertFalse(invokeRecovery(plain, plainBinding));
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
    assertEquals(0, engine.restartCount + plain.restartCount);
  }

  @Test
  void stoppedReaderKeepsReadingStderrUntilTheFailureLine() throws Exception {
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    Object binding =
        bindInt8Launch(
            engine,
            new ExitedProcess(
                1, "Loading model\nNN eval thread exiting\nGot nonfinite for policy sum\n"));
    // The reader was told to stop on the first line; the failure line comes later.
    setBindingField(binding, "terminated", true);

    invoke(engine, "readError", binding);

    CudaInt8Support.DisableMarker marker = CudaInt8Support.disableMarkers().get(0);
    assertEquals(CudaInt8Support.FailureReason.RUNTIME_NONFINITE, marker.reason());
    assertEquals("Got nonfinite for policy sum", marker.evidence());
  }

  @Test
  void requestedExitStopsReadingStderrAtOnce() throws Exception {
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    Object binding =
        bindInt8Launch(
            engine, new ExitedProcess(0, "Loading model\nGot nonfinite for policy sum\n"));
    setBindingField(binding, "terminated", true);
    setBindingField(binding, "normalExitRequested", true);

    invoke(engine, "readError", binding);

    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
  }

  @Test
  void implausibleValueDropsTheLineStopsTheEngineAndTurnsInt8Off() throws Exception {
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    setField(engine, "isKatago", true);
    ExitedProcess process = new ExitedProcess(0, "");
    bindInt8Launch(engine, process);

    invoke(engine, "parseAnalysisInfoPayload", SANE);
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());

    for (int i = 0; i < 2; i++) {
      InvocationTargetException dropped =
          assertThrows(
              InvocationTargetException.class,
              () -> invoke(engine, "parseAnalysisInfoPayload", CORRUPT));
      assertTrue(dropped.getCause() instanceof IllegalStateException, dropped.getCause().toString());
    }

    CudaInt8Support.DisableMarker marker = CudaInt8Support.disableMarkers().get(0);
    assertEquals(CudaInt8Support.FailureReason.RUNTIME_IMPLAUSIBLE_VALUE, marker.reason());
    assertTrue(marker.evidence().startsWith("root score"), marker.evidence());
    assertEquals(1, process.destroyCount, "the engine is stopped once; its exit restarts it");
  }

  /** The first launch is the control: no warning came before the value. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        CALIBRATION_FAILED + "bad allocation",
        CALIBRATION_FAILED + "CUDA Error, for cudaMemcpy file x.cpp, error out of memory"
      })
  void implausibleValueRestartsTheEngineOnceWhateverTheCalibrationSaid(String warning)
      throws Exception {
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    setField(engine, "isKatago", true);
    Lizzie.board = restoreBoard();
    Lizzie.leelaz = engine;
    Lizzie.leelaz2 = null;
    ExitedProcess process = new ExitedProcess(0, "");
    Object binding = bindInt8Launch(engine, process);
    engine.started = true;
    engine.isLoaded = true;

    observe(engine, binding, warning);
    assertEquals(0, process.destroyCount, "the engine goes on in FP16");
    for (int i = 0; i < 2; i++) {
      assertThrows(
          InvocationTargetException.class,
          () -> invoke(engine, "parseAnalysisInfoPayload", CORRUPT));
    }

    assertEquals(1, process.destroyCount, "the engine is stopped once; its exit restarts it");
    assertEquals(1, CudaInt8Support.disableMarkers().size());
    assertTrue(invokeRecovery(engine, binding));
    assertFalse(invokeRecovery(engine, binding), "only one automatic restart per launch");
    assertTrue(
        engine.recoverySettled.await(5, TimeUnit.SECONDS),
        "the restart must settle before the fixture restores global state");
    assertEquals(1, engine.restartCount);
    Lizzie.engineStartupStatus.ready();
  }

  @Test
  void exitAfterAFailedCalibrationIsNotAnInt8Failure() throws Exception {
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    Object binding = bindInt8Launch(engine, new ExitedProcess(1, ""));

    observe(engine, binding, CALIBRATION_FAILED + "bad allocation");

    assertEquals(
        CudaInt8Support.FailureReason.CALIBRATION_FAILED,
        CudaInt8Support.disableMarkers().get(0).reason());
    assertFalse(invokeRecovery(engine, binding), "the engine had gone on without INT8");
    // Control: a failure the engine cannot go on from is one.
    observe(engine, binding, "ERROR: NN server thread failed: Got nonfinite for policy");
    assertEquals(
        CudaInt8Support.FailureReason.RUNTIME_NONFINITE,
        ((AtomicReference<?>) getField(engine, "cudaInt8Failure")).get());
  }

  @Test
  void valueCheckOnlyWatchesInt8Launches() throws Exception {
    RecordingInt8Leelaz engine = new RecordingInt8Leelaz();
    setField(engine, "isKatago", true);
    ExitedProcess process = new ExitedProcess(0, "");
    setField(engine, "process", process);
    initializeStreams(engine, process);

    invoke(engine, "parseAnalysisInfoPayload", CORRUPT);

    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
    assertEquals(0, process.destroyCount);
  }

  /**
   * Makes the engine a KataGo whose INT8 check passes and that counts its runs; returns a launch
   * with a model and config.
   */
  private List<String> passingInt8Launch() throws IOException {
    String script =
        "#!/bin/sh\nprintf 'RUN\\n' >> '"
            + probeRunsFile()
            + "'\nprintf '%s\\n'"
            + " 'Cuda backend: using INT8 for attention QKV projections'"
            + " 'Cuda backend: using INT8 for transformer FFN projections'"
            + " 'Cuda backend thread 0: using CUDA graphs for forward passes at batch sizes up to 64'"
            + " 'numSearchThreads = 1: 1 / 1 positions, visits/s = 10.0 nnEvals/s = 10.0"
            + " nnBatches/s = 10.0 avgBatchSize = 1.0 (1.0 secs)'\n";
    Files.writeString(enginePath, script, StandardCharsets.UTF_8);
    assertTrue(enginePath.toFile().setExecutable(true));
    Files.writeString(modelPath, "fixture");
    Path config = Files.writeString(root.resolve("gtp.cfg"), "fixture");
    return List.of(
        enginePath.toString(), "gtp", "-model", modelPath.toString(), "-config", config.toString());
  }

  /** The INT8 decision a start of the main engine makes for {@code launch}. */
  private CudaKernelOptions.Choice decide(List<String> launch) throws IOException {
    return KataGoRuntimeHelper.resolveCudaKernelChoice(
        enginePath,
        launch,
        CudaKernelOptions.Choice.current(),
        KataGoRuntimeHelper.LaunchPurpose.MAIN_GTP);
  }

  private Path probeRunsFile() {
    return root.resolve("probe-runs.txt");
  }

  private int probeRuns() throws IOException {
    Path runs = probeRunsFile();
    return Files.exists(runs) ? Files.readAllLines(runs, StandardCharsets.UTF_8).size() : 0;
  }

  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assumeShell() {
    Assumptions.assumeTrue(
        Files.isExecutable(Path.of("/bin/sh")), "The synthetic engine is a POSIX shell script.");
  }

  private static Object storeLock() throws Exception {
    Field field = CudaInt8Support.class.getDeclaredField("FILE_LOCK");
    field.setAccessible(true);
    return field.get(null);
  }

  private static void awaitPublishedFailure(Leelaz engine) throws Exception {
    AtomicReference<?> failure = (AtomicReference<?>) getField(engine, "cudaInt8Failure");
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (failure.get() == null) {
      assertTrue(System.nanoTime() < deadline, "the stderr reader did not publish the failure");
      Thread.sleep(5L);
    }
  }

  private Object bindInt8Launch(Leelaz engine, ExitedProcess process) throws Exception {
    setField(engine, "process", process);
    setField(engine, "commands", command());
    initializeStreams(engine, process);
    setField(engine, "cudaInt8InjectedProcess", process);
    setField(
        engine, "cudaInt8DisableSignature", KataGoRuntimeHelper.cudaInt8DisableSignature(enginePath));
    return invoke(engine, "currentReaderStreamBinding");
  }

  private List<String> command() {
    return List.of(enginePath.toString(), "gtp", "-model", modelPath.toString());
  }

  private static void observe(Leelaz engine, Object binding, String line) throws Exception {
    invoke(engine, "observeCudaInt8FailureLine", binding, line);
  }

  private static boolean invokeRecovery(Leelaz engine, Object binding) throws Exception {
    return (Boolean) invoke(engine, "tryRecoverBundledCudaInt8Exit", binding);
  }

  private static Object invoke(Leelaz engine, String name, Object... arguments) throws Exception {
    for (Method method : Leelaz.class.getDeclaredMethods()) {
      if (method.getName().equals(name) && method.getParameterCount() == arguments.length) {
        method.setAccessible(true);
        return method.invoke(engine, arguments);
      }
    }
    throw new NoSuchMethodException(name);
  }

  private static void initializeStreams(Leelaz engine, Process process) throws Exception {
    Method method =
        Leelaz.class.getDeclaredMethod(
            "initializeStreams", InputStream.class, OutputStream.class, InputStream.class);
    method.setAccessible(true);
    method.invoke(
        engine, process.getInputStream(), process.getOutputStream(), process.getErrorStream());
  }

  private static Object getField(Leelaz engine, String name) throws Exception {
    Field field = Leelaz.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(engine);
  }

  private static void setField(Leelaz engine, String name, Object value) throws Exception {
    Field field = Leelaz.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(engine, value);
  }

  private static void setBindingField(Object binding, String name, Object value) throws Exception {
    Field field = binding.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.set(binding, value);
  }

  private static Path touch(Path path) throws IOException {
    Files.createDirectories(path.getParent());
    return Files.write(path, new byte[0]);
  }

  private static void restoreProperty(String name, String previousValue) {
    if (previousValue == null) {
      System.clearProperty(name);
    } else {
      System.setProperty(name, previousValue);
    }
  }

  private static Board restoreBoard() throws Exception {
    BoardHistoryList history = new BoardHistoryList(BoardData.empty(19, 19));
    history.getGameInfo().setKomiNoMenu(6.5);
    QuietBoard board = allocate(QuietBoard.class);
    board.setHistory(history);
    return board;
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }

  private static final class QuietBoard extends Board {
    @Override
    public void resendMoveToEngine(
        Leelaz engine,
        boolean loadEngine,
        ExactSnapshotEngineRestore.PreparedRestore preparedRestore) {
      if (preparedRestore != null) preparedRestore.execute();
    }

    @Override
    public void resendMoveToEngine(Leelaz engine, boolean loadEngine) {}
  }

  private static final class RecordingInt8Leelaz extends Leelaz {
    private final CountDownLatch recoveryStarted = new CountDownLatch(1);
    private final CountDownLatch recoverySettled = new CountDownLatch(1);
    private int restartCount;
    private volatile int restartedIndex = -1;

    private RecordingInt8Leelaz() throws Exception {
      super("");
    }

    @Override
    public void startEngine(int index) throws IOException {
      restartCount++;
      restartedIndex = index;
      if (!savedEntryId.isEmpty()) getEngineName(index);
      recoveryStarted.countDown();
    }

    @Override
    long engineStartupSynchronizationTimeoutMillis() {
      return 25L;
    }

    @Override
    public void tryToDignostic(String message, boolean isModal) {
      recoverySettled.countDown();
    }
  }

  private static final class ExitedProcess extends Process {
    private final int exitCode;
    private final byte[] stderr;
    private int destroyCount;

    private ExitedProcess(int exitCode, String stderr) {
      this.exitCode = exitCode;
      this.stderr = stderr.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public OutputStream getOutputStream() {
      return new ByteArrayOutputStream();
    }

    @Override
    public InputStream getInputStream() {
      return new ByteArrayInputStream(new byte[0]);
    }

    @Override
    public InputStream getErrorStream() {
      return new ByteArrayInputStream(stderr);
    }

    @Override
    public int waitFor() {
      return exitCode;
    }

    @Override
    public int exitValue() {
      return exitCode;
    }

    @Override
    public void destroy() {
      destroyCount++;
    }
  }
}
