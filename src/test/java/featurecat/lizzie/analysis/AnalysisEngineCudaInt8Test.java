package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.katago.CudaInt8Support;
import featurecat.lizzie.util.katago.CudaKernelOptions;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The analysis engine's INT8 launch: runtime check first, then failure lines and values. */
class AnalysisEngineCudaInt8Test {
  private static final String DRIVER = "lizzie.opencl.nvidiaDriverVersion";
  private static final String CAPABILITIES = CudaInt8Support.COMPUTE_CAPABILITIES_PROPERTY;

  @TempDir Path root;
  private Config previousConfig;
  private String previousOsName;
  private String previousDriver;
  private String previousCapabilities;
  private Path enginePath;
  private Path modelPath;
  private Path configPath;
  private Path runs;

  @BeforeAll
  static void initializeProcessSupportWithTheHostOs() throws Exception {
    if (Files.isExecutable(Path.of("/bin/true"))) {
      assertEquals(0, new ProcessBuilder("/bin/true").start().waitFor());
    }
  }

  @BeforeEach
  void simulateAWindowsRtx40Machine() throws Exception {
    previousConfig = Lizzie.config;
    previousOsName = System.getProperty("os.name");
    previousDriver = System.getProperty(DRIVER);
    previousCapabilities = System.getProperty(CAPABILITIES);
    System.setProperty("os.name", "Windows 11");
    System.setProperty(DRIVER, "616.92");
    System.setProperty(CAPABILITIES, "8.9");
    Lizzie.config =
        ConfigTestHelper.createForTests(Files.createDirectories(root.resolve("runtime-root")));
    Lizzie.config.katagoCudaInt8Experimental = true;
    enginePath = root.resolve("engines/katago/windows-x64-nvidia/katago.exe");
    Files.createDirectories(enginePath.getParent());
    Files.writeString(enginePath, "not run");
    modelPath = write("weights/current.bin.gz");
    configPath = write("analysis.cfg");
    runs = root.resolve("probe-runs.txt");
  }

  @AfterEach
  void restore() {
    restoreProperty("os.name", previousOsName);
    restoreProperty(DRIVER, previousDriver);
    restoreProperty(CAPABILITIES, previousCapabilities);
    Lizzie.config = previousConfig;
  }

  @Test
  void brokenRuntimeFailsBeforeAnyInt8Probe() throws Exception {
    Assumptions.assumeTrue(
        Files.isExecutable(Path.of("/bin/sh")), "The synthetic engine is a POSIX shell script.");
    Files.writeString(
        enginePath,
        "#!/bin/sh\nprintf 'RUN\\n' >> '"
            + runs
            + "'\nprintf '%s\\n' 'Cuda backend: using INT8 for attention QKV projections'"
            + " 'Cuda backend: using INT8 for transformer FFN projections'"
            + " 'Cuda backend thread 0: using CUDA graphs for forward passes at batch sizes up to 64'"
            + " 'numSearchThreads = 1: 1 / 1 positions, visits/s = 10.0 nnEvals/s = 10.0"
            + " nnBatches/s = 10.0 avgBatchSize = 1.0 (1.0 secs)'\n",
        StandardCharsets.UTF_8);
    assertTrue(enginePath.toFile().setExecutable(true));
    AnalysisEngine owner = allocate(AnalysisEngine.class);
    setField(owner, "commands", command());
    setField(owner, "engineCommand", String.join(" ", command()));
    AnalysisEngine.StartupFactory factory = builder -> builder.start();

    // No CUDA runtime files sit next to this engine, so the runtime check fails.
    assertThrows(
        IOException.class,
        () ->
            factory.prepareRuntime(
                owner, enginePath, CudaKernelOptions.Choice.current(), process -> {}));
    assertFalse(Files.exists(runs), "a broken runtime must fail before any INT8 probe runs");

    // Control: the same launch without the runtime check probes and turns INT8 on.
    assertEquals(
        CudaKernelOptions.Int8Decision.ACTIVE,
        KataGoRuntimeHelper.resolveCudaKernelChoice(
                enginePath,
                command(),
                CudaKernelOptions.Choice.current(),
                KataGoRuntimeHelper.LaunchPurpose.ANALYSIS)
            .int8());
    assertTrue(Files.exists(runs));
  }

  @Test
  void failureLineWritesTheMarkerOnceAndTheNextStartHasNoInt8() throws Exception {
    AnalysisEngine engine = int8Engine(new StubProcess());
    Process launched = (Process) getField(engine, "process");

    observe(engine, launched, "Got nonfinite for ownership");
    observe(engine, launched, "ERROR: NN server thread failed: CUDA Error, for cudaMemcpy");

    List<CudaInt8Support.DisableMarker> markers = CudaInt8Support.disableMarkers();
    assertEquals(1, markers.size());
    assertEquals(CudaInt8Support.FailureReason.RUNTIME_NONFINITE, markers.get(0).reason());
    assertEquals(
        CudaKernelOptions.Int8Decision.OFF_FAILED,
        KataGoRuntimeHelper.resolveCudaKernelChoice(
                enginePath,
                command(),
                CudaKernelOptions.Choice.current(),
                KataGoRuntimeHelper.LaunchPurpose.ANALYSIS)
            .int8());
  }

  /** The engine goes on in FP16, so only this line says that INT8 is not in use. */
  @Test
  void failedCalibrationOfARunningEngineIsShownAsOff() throws Exception {
    AnalysisEngine engine = int8Engine(new StubProcess());
    Process launched = (Process) getField(engine, "process");
    String time = "2026-12-27 12:00:00+0900: ";

    // Control: a calibration that worked leaves INT8 on.
    observe(engine, launched, time + "Cuda backend: using INT8 for transformer blocks, calibrated");
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());

    observe(
        engine,
        launched,
        time + "WARNING: Cuda backend: INT8 calibration failed: bad allocation");
    observe(engine, launched, time + "Cuda backend: not using INT8, since calibration failed");

    List<CudaInt8Support.DisableMarker> markers = CudaInt8Support.disableMarkers();
    assertEquals(1, markers.size());
    assertEquals(CudaInt8Support.FailureReason.CALIBRATION_FAILED, markers.get(0).reason());
    assertEquals(
        CudaKernelOptions.Int8Decision.OFF_FAILED,
        KataGoRuntimeHelper.cachedCudaInt8Decision(
            enginePath,
            command(),
            CudaKernelOptions.Choice.current(),
            KataGoRuntimeHelper.LaunchPurpose.ANALYSIS));
  }

  @Test
  void anotherProcessOrARemoteEngineIsNotAnInt8Launch() throws Exception {
    AnalysisEngine engine = int8Engine(new StubProcess());
    observe(engine, new StubProcess(), "Got nonfinite for policy");
    AnalysisEngine remote = int8Engine(new StubProcess());
    setField(remote, "useRemoteCompute", true);
    observe(remote, (Process) getField(remote, "process"), "Got nonfinite for policy");
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
  }

  @Test
  void implausibleAnalysisValueIsDroppedAndTurnsInt8Off() throws Exception {
    AnalysisEngine engine = int8Engine(new StubProcess());
    BoardData data = BoardData.empty(19, 19);
    data.komi = 7.5;

    assertFalse(rejects(engine, List.of(move("D4", 55.0, 3.5)), rootInfo(55.0, 3.5), data));
    assertFalse(rejects(engine, List.of(move("D4", 55.0, 3.5)), null, data));
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());

    assertTrue(rejects(engine, List.of(move("D4", 55.0, 1.0e31)), rootInfo(Double.NaN, Double.NaN), data));
    assertTrue(rejects(engine, List.of(move("D4", 55.0, 3.5)), rootInfo(150.0, 3.5), data));

    List<CudaInt8Support.DisableMarker> markers = CudaInt8Support.disableMarkers();
    assertEquals(1, markers.size());
    assertEquals(CudaInt8Support.FailureReason.RUNTIME_IMPLAUSIBLE_VALUE, markers.get(0).reason());
    assertTrue(markers.get(0).evidence().startsWith("move D4 score"), markers.get(0).evidence());

    AnalysisEngine plain = int8Engine(new StubProcess());
    setField(plain, "cudaInt8InjectedProcess", null);
    assertFalse(rejects(plain, List.of(move("D4", 55.0, 1.0e31)), null, data));
  }

  @Test
  void jsonRootIsCheckedAsReportedButStillShownFromTheMoves() throws Exception {
    AnalysisEngine engine = int8Engine(new StubProcess());
    BoardData data = BoardData.empty(19, 19);
    data.komi = 7.5;
    List<MoveData> sane = List.of(move("D4", 55.0, 3.5));

    Object root = jsonRoot(rootJson(0.55, 3.5));
    assertTrue(Double.isNaN(component(root, "winrate")), "shown from the moves");
    assertTrue(Double.isNaN(component(root, "scoreLead")), "shown from the moves");
    assertEquals(55.0, component(root, "checkedWinrate"), 1e-9);
    assertFalse(rejects(engine, sane, root, data));
    assertFalse(rejects(engine, sane, jsonRoot(new JSONObject().put("visits", 10)), data));
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());

    // Only the root is broken; every move is sane.
    assertTrue(rejects(engine, sane, jsonRoot(rootJson(0.55, -2.5e31)), data));
    assertTrue(rejects(engine, sane, jsonRoot(rootJson(1.7, 3.5)), data));
    List<CudaInt8Support.DisableMarker> markers = CudaInt8Support.disableMarkers();
    assertEquals(1, markers.size());
    assertEquals(CudaInt8Support.FailureReason.RUNTIME_IMPLAUSIBLE_VALUE, markers.get(0).reason());
    assertTrue(markers.get(0).evidence().startsWith("root score"), markers.get(0).evidence());
  }

  @Test
  void abnormalEndLetsTheStderrReaderSeeTheFailureLineBeforeClosingIt() throws Exception {
    AnalysisEngine engine = int8Engine(new StubProcess());

    // The reader is busy elsewhere when stdout ends; the failure line still waits in stderr.
    assertFalse(
        stderrClosedWhileTheReaderIsParked(engine, true, 250),
        "cleanup closed stderr before the INT8 failure watch could read it");

    List<CudaInt8Support.DisableMarker> markers = CudaInt8Support.disableMarkers();
    assertEquals(1, markers.size());
    assertEquals(CudaInt8Support.FailureReason.RUNTIME_NONFINITE, markers.get(0).reason());
  }

  @Test
  void plainLaunchesAndNormalQuitsStillCloseStderrAtOnce() throws Exception {
    AnalysisEngine plain = int8Engine(new StubProcess());
    setField(plain, "cudaInt8InjectedProcess", null);
    assertTrue(stderrClosedWhileTheReaderIsParked(plain, true, 500));

    AnalysisEngine quitting = int8Engine(new StubProcess());
    assertTrue(stderrClosedWhileTheReaderIsParked(quitting, false, 500));
    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
  }

  /**
   * Builds the engine's reader resources over a stderr that holds one failure line, parks the
   * stderr reader, closes the resources ({@code abnormalEnd} as an unexpected stdout end does) and
   * reports whether cleanup closed stderr within {@code parkMillis}, before the reader ran.
   */
  private static boolean stderrClosedWhileTheReaderIsParked(
      AnalysisEngine engine, boolean abnormalEnd, long parkMillis) throws Exception {
    CountDownLatch stderrClosed = new CountDownLatch(1);
    InputStream stderr =
        new ByteArrayInputStream("Got nonfinite for policy\n".getBytes(StandardCharsets.UTF_8)) {
          @Override
          public void close() throws IOException {
            stderrClosed.countDown();
            super.close();
          }
        };
    Process process = (Process) getField(engine, "process");
    Object resources = readerResources(engine, process, stderr);
    Method readError = AnalysisEngine.class.getDeclaredMethod("readError", resources.getClass());
    readError.setAccessible(true);
    CountDownLatch release = new CountDownLatch(1);
    ((ExecutorService) readerField(resources, "executorErr"))
        .execute(
            () -> {
              try {
                release.await();
                readError.invoke(engine, resources);
              } catch (ReflectiveOperationException | InterruptedException ignored) {
                // The assertions below see a missing marker or an early close.
              }
            });
    Method close = resources.getClass().getDeclaredMethod("close", boolean.class);
    close.setAccessible(true);
    close.invoke(resources, abnormalEnd);

    boolean closedEarly = stderrClosed.await(parkMillis, TimeUnit.MILLISECONDS);
    release.countDown();
    ((CompletableFuture<?>) readerField(resources, "closed")).get(10, TimeUnit.SECONDS);
    return closedEarly;
  }

  private static Object readerResources(AnalysisEngine engine, Process process, InputStream stderr)
      throws Exception {
    Class<?> type = Class.forName("featurecat.lizzie.analysis.AnalysisEngine$ReaderResources");
    for (Constructor<?> constructor : type.getDeclaredConstructors()) {
      if (constructor.getParameterCount() == 8) {
        constructor.setAccessible(true);
        return constructor.newInstance(
            engine,
            process,
            null,
            null,
            null,
            new ByteArrayInputStream(new byte[0]),
            new ByteArrayOutputStream(),
            stderr);
      }
    }
    throw new NoSuchMethodException("AnalysisEngine.ReaderResources(...)");
  }

  private static Object readerField(Object resources, String name) throws Exception {
    Field field = resources.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(resources);
  }

  private AnalysisEngine int8Engine(Process process) throws Exception {
    AnalysisEngine engine = allocate(AnalysisEngine.class);
    setField(engine, "cudaInt8FailureRecorded", new AtomicBoolean(false));
    setField(engine, "process", process);
    setField(engine, "cudaInt8InjectedProcess", process);
    setField(
        engine, "cudaInt8DisableSignature", KataGoRuntimeHelper.cudaInt8DisableSignature(enginePath));
    return engine;
  }

  private List<String> command() {
    return List.of(
        enginePath.toString(),
        "analysis",
        "-model",
        modelPath.toString(),
        "-config",
        configPath.toString());
  }

  private static void observe(AnalysisEngine engine, Process source, String line) throws Exception {
    Method method =
        AnalysisEngine.class.getDeclaredMethod(
            "observeCudaInt8FailureLine", Process.class, String.class);
    method.setAccessible(true);
    method.invoke(engine, source, line);
  }

  private static boolean rejects(
      AnalysisEngine engine, List<MoveData> moves, Object rootInfo, BoardData data)
      throws Exception {
    for (Method method : AnalysisEngine.class.getDeclaredMethods()) {
      if (method.getName().equals("rejectsImplausibleCudaInt8Values")) {
        method.setAccessible(true);
        return (Boolean) method.invoke(engine, moves, rootInfo, data);
      }
    }
    throw new NoSuchMethodException("rejectsImplausibleCudaInt8Values");
  }

  private static Object rootInfo(double winrate, double scoreLead) throws Exception {
    Class<?> type = Class.forName("featurecat.lizzie.analysis.AnalysisEngine$AnalysisRootInfo");
    Constructor<?> constructor =
        type.getDeclaredConstructor(int.class, double.class, double.class);
    constructor.setAccessible(true);
    return constructor.newInstance(10, winrate, scoreLead);
  }

  private static JSONObject rootJson(double winrate, double scoreLead) {
    return new JSONObject()
        .put("visits", 10)
        .put("winrate", winrate)
        .put("scoreLead", scoreLead);
  }

  private static Object jsonRoot(JSONObject rootInfo) throws Exception {
    Method method = AnalysisEngine.class.getDeclaredMethod("jsonRootInfo", JSONObject.class);
    method.setAccessible(true);
    return method.invoke(null, rootInfo);
  }

  private static double component(Object rootInfo, String name) throws Exception {
    Method accessor = rootInfo.getClass().getDeclaredMethod(name);
    accessor.setAccessible(true);
    return (Double) accessor.invoke(rootInfo);
  }

  private static MoveData move(String coordinate, double winrate, double scoreMean) {
    MoveData move = new MoveData();
    move.coordinate = coordinate;
    move.winrate = winrate;
    move.scoreMean = scoreMean;
    return move;
  }

  private Path write(String relative) throws IOException {
    Path path = root.resolve(relative);
    Files.createDirectories(path.getParent());
    return Files.writeString(path, "fixture");
  }

  private static Object getField(AnalysisEngine engine, String name) throws Exception {
    Field field = AnalysisEngine.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(engine);
  }

  private static void setField(AnalysisEngine engine, String name, Object value) throws Exception {
    Field field = AnalysisEngine.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(engine, value);
  }

  private static void restoreProperty(String name, String value) {
    if (value == null) System.clearProperty(name);
    else System.setProperty(name, value);
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }

  private static final class StubProcess extends Process {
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
      return new ByteArrayInputStream(new byte[0]);
    }

    @Override
    public int waitFor() {
      return 0;
    }

    @Override
    public int exitValue() {
      return 0;
    }

    @Override
    public void destroy() {}
  }
}
