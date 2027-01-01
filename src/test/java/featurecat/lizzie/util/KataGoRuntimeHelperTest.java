package featurecat.lizzie.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.TestTempFolders;
import featurecat.lizzie.analysis.EngineCommandVisibility;
import featurecat.lizzie.analysis.remote.RemoteComputeConfig;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.logging.LogCategories;
import featurecat.lizzie.logging.LoggingLimits;
import featurecat.lizzie.logging.LoggingRuntime;
import featurecat.lizzie.logging.WorkDirectoryResolution;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.util.KataGoAutoSetupHelper.DownloadCancelledException;
import featurecat.lizzie.util.KataGoAutoSetupHelper.DownloadSession;
import featurecat.lizzie.util.KataGoAutoSetupHelper.SetupResult;
import featurecat.lizzie.util.KataGoAutoSetupHelper.SetupSnapshot;
import featurecat.lizzie.util.katago.CudaKernelOptions;
import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

public class KataGoRuntimeHelperTest {
  private static final String OS_NAME_PROPERTY = "os.name";
  private static final String OS_ARCH_PROPERTY = "os.arch";
  private static final String PATH_SEPARATOR = System.getProperty("path.separator");
  private static final String WINDOWS_OS_NAME = "Windows 11";
  private static final String EMPTY_FILE_SHA256 =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
  private static final String TENSORRT_FIXTURE_EXECUTABLE_SHA256 =
      "aebec349fba1dcd086e336d96538d0d010f15bfc9667d6096ea08f928c732bdb";

  @BeforeEach
  void acceptEmptyCompanionFixture() {
    KataGoRuntimeHelper.setHumanSlCompanionSha256ForTests(EMPTY_FILE_SHA256);
    KataGoRuntimeHelper.setKatagoExecutableSha256ForTests(EMPTY_FILE_SHA256);
    System.setProperty("lizzie.tensorrt.runtimeSearchPath", "");
  }

  @AfterEach
  void restoreProductionCompanionDigest() {
    KataGoRuntimeHelper.setHumanSlCompanionSha256ForTests(null);
    KataGoRuntimeHelper.setKatagoExecutableSha256ForTests(null);
    System.clearProperty("lizzie.tensorrt.runtimeSearchPath");
  }

  @Test
  void externalEngineKeepsOriginalDirectory() throws Exception {
    Path tempRoot = TestTempFolders.create("katago-helper-external");
    Path enginePath = touch(tempRoot.resolve("external-engine").resolve("katago.exe"));
    Path originalDirectory = Files.createDirectories(tempRoot.resolve("working-dir"));
    Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
    String originalPath = String.join(PATH_SEPARATOR, Arrays.asList("alpha", "beta"));
    ProcessBuilder processBuilder = createProcessBuilder(originalDirectory, originalPath);

    withConfig(
        runtimeWorkDirectory,
        () -> KataGoRuntimeHelper.configureBundledProcessBuilder(processBuilder, enginePath));

    assertEquals(
        normalize(originalDirectory),
        normalize(processBuilder.directory().toPath()),
        "External engine should keep its directory.");
    assertEquals(
        originalPath,
        processBuilder.environment().get("PATH"),
        "External engine should keep PATH unchanged.");
  }

  @Test
  void bundledOpenclEngineUsesRuntimeDirectory() throws Exception {
    Path tempRoot = TestTempFolders.create("katago-helper-bundled-opencl");
    Path enginePath =
        touch(
            tempRoot
                .resolve("engines")
                .resolve("katago")
                .resolve("windows-x64-opencl")
                .resolve("katago.exe"));
    Path originalDirectory = Files.createDirectories(tempRoot.resolve("working-dir"));
    Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
    String originalPath = String.join(PATH_SEPARATOR, Arrays.asList("alpha", "beta"));
    ProcessBuilder processBuilder = createProcessBuilder(originalDirectory, originalPath);

    withConfig(
        runtimeWorkDirectory,
        () -> KataGoRuntimeHelper.configureBundledProcessBuilder(processBuilder, enginePath));

    assertEquals(
        normalize(runtimeWorkDirectory),
        normalize(processBuilder.directory().toPath()),
        "Bundled OpenCL engine should use runtime directory.");
    assertEquals(
        normalize(enginePath.getParent()),
        firstPathEntry(processBuilder.environment().get("PATH")),
        "Bundled OpenCL engine should prepend its engine directory.");
  }

  @Test
  void benchmarkBackendFallsBackToAuditedPackageMarker() throws Exception {
    Path tempRoot = TestTempFolders.create("katago-benchmark-backend");

    assertEquals("CUDA", benchmarkBackend(tempRoot, "nvidia"));
    assertEquals("TensorRT", benchmarkBackend(tempRoot, "nvidia-tensorrt"));
    assertEquals("OpenCL", benchmarkBackend(tempRoot, "opencl"));
    assertEquals("Metal", benchmarkBackend(tempRoot, "metal"));
    assertEquals("DirectML", benchmarkBackend(tempRoot, "directml"));
    assertEquals("OpenVINO", benchmarkBackend(tempRoot, "openvino"));
    assertEquals("ROCm", benchmarkBackend(tempRoot, "rocm-gfx110x"));
    assertEquals("Eigen (CPU)", benchmarkBackend(tempRoot, "cpu"));
  }

  @Test
  void benchmarkBackendPrefersKataGoReportedValue() throws Exception {
    Path tempRoot = TestTempFolders.create("katago-benchmark-reported-backend");
    Path enginePath = benchmarkEngine(tempRoot, "nvidia");

    assertEquals(
        "CUDA graphs",
        KataGoRuntimeHelper.resolveBenchmarkBackendLabel(enginePath, " CUDA graphs "));
  }

  @Test
  void bundledEngineUnderSpacedUnicodePathKeepsRuntimeStateOutOfEngineDirectory() throws Exception {
    Path tempRoot = TestTempFolders.create("katago-helper-spaced-path");
    Path portableRoot = Files.createDirectories(tempRoot.resolve("KG-next 测试 portable"));
    Path enginePath =
        touch(
            portableRoot
                .resolve("app")
                .resolve("engines")
                .resolve("katago")
                .resolve("windows-x64")
                .resolve("katago.exe"));
    Path originalDirectory = Files.createDirectories(enginePath.getParent());
    Path runtimeWorkDirectory =
        Files.createDirectories(portableRoot.resolve("user-data").resolve("runtime"));
    ProcessBuilder processBuilder =
        createProcessBuilder(originalDirectory, String.join(PATH_SEPARATOR, "alpha", "beta"));

    withConfig(
        runtimeWorkDirectory,
        () -> {
          List<String> launchCommand =
              KataGoRuntimeHelper.prepareBundledLaunchCommand(
                  Arrays.asList(enginePath.toString(), "gtp", "-config", "gtp.cfg"), enginePath);
          KataGoRuntimeHelper.configureBundledProcessBuilder(processBuilder, enginePath);

          assertEquals(
              normalize(runtimeWorkDirectory),
              normalize(processBuilder.directory().toPath()),
              "A portable path containing spaces must still use user-data/runtime.");
          assertEquals(
              normalize(enginePath.getParent()),
              firstPathEntry(processBuilder.environment().get("PATH")));
          int overrideIndex = launchCommand.indexOf("-override-config");
          assertTrue(overrideIndex >= 0);
          String overrides = launchCommand.get(overrideIndex + 1);
          assertTrue(
              overrides.contains(
                  "homeDataDir="
                      + runtimeWorkDirectory.resolve("katago-home").toAbsolutePath().normalize()),
              "KataGo homeDataDir must remain one structured argument even when it has spaces.");
          assertFalse(
              Files.exists(enginePath.getParent().resolve("KataGoData")),
              "The immutable engine directory must not receive cache data.");
        });
  }

  @Test
  void bundledOpenclEngineNeedsFirstTuningUntilCacheExists() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-opencl-tuning");
          Path enginePath =
              touch(
                  tempRoot
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64-opencl")
                      .resolve("katago.exe"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                assertTrue(
                    KataGoRuntimeHelper.needsFirstOpenCLTuning(enginePath),
                    "Bundled OpenCL should get the longer startup budget before tuning exists.");

                Path tuningDir =
                    Files.createDirectories(
                        runtimeWorkDirectory.resolve("katago-home/opencltuning"));
                touch(tuningDir.resolve("tune11_gpu0.txt"));

                assertFalse(
                    KataGoRuntimeHelper.needsFirstOpenCLTuning(enginePath),
                    "Existing OpenCL tuning cache should restore the normal startup timeout.");
              });
        });
  }

  @Test
  void bundledNvidiaEngineDoesNotNeedOpenclTuningBudget() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-nvidia-no-opencl-tuning");
          Path enginePath =
              touch(
                  tempRoot
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64-nvidia")
                      .resolve("katago.exe"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () ->
                  assertFalse(
                      KataGoRuntimeHelper.needsFirstOpenCLTuning(enginePath),
                      "Bundled NVIDIA engines should not use the OpenCL tuning watchdog budget."));
        });
  }

  @Test
  void bundledTensorRtDetectionAcceptsPackageDirectoryAndBackendMarker() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-detection");
          Path namedEngine =
              touch(
                  tempRoot
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64-nvidia-tensorrt")
                      .resolve("katago.exe"));
          Path markedDir =
              Files.createDirectories(
                  tempRoot
                      .resolve("app")
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64"));
          Path markedEngine = touch(markedDir.resolve("katago.exe"));
          Files.writeString(
              markedDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");

          assertTrue(KataGoRuntimeHelper.isBundledTensorRtPath(namedEngine));
          assertTrue(KataGoRuntimeHelper.isBundledTensorRtPath(markedEngine));
          assertTrue(
              KataGoRuntimeHelper.isBundledNvidiaCommand(
                  "\""
                      + markedEngine
                      + "\" gtp -model \""
                      + tempRoot.resolve("weight.bin.gz")
                      + "\""));
          assertTrue(
              KataGoRuntimeHelper.isBundledTensorRtCommand(
                  "\""
                      + markedEngine
                      + "\" gtp -model \""
                      + tempRoot.resolve("weight.bin.gz")
                      + "\""));

          Files.writeString(
              markedDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia50-cuda\n");
          assertFalse(KataGoRuntimeHelper.isBundledTensorRtPath(markedEngine));
          assertTrue(KataGoRuntimeHelper.isBundledNvidiaCommand(markedEngine.toString()));
        });
  }

  @Test
  void humanSlLaunchRemovesGtpThreadAliasWithoutRewritingUserConfig() throws Exception {
    Path root = TestTempFolders.create("katago-humansl-thread-alias");
    Path engine = touch(root.resolve("engines/katago/macos-arm64/katago"));
    Path config = Files.writeString(root.resolve("custom gtp.cfg"), "numSearchThreads = 2\n");
    String original = Files.readString(config);
    withConfig(
        root,
        () -> {
          for (List<String> groups :
              List.of(
                  List.<String>of(),
                  List.of("numSearchThreads=4,numAnalysisThreads=2"),
                  // KataGo applies a later group last, so the profile has to win over it too.
                  List.of("numAnalysisThreads=2", "numSearchThreads=4,nnMaxBatchSize=64"))) {
            List<String> input =
                new java.util.ArrayList<>(
                    List.of(engine.toString(), "analysis", "-config", config.toString()));
            for (String group : groups) input.addAll(List.of("-override-config", group));
            List<String> command =
                KataGoRuntimeHelper.prepareBundledLaunchCommand(
                    input, engine, KataGoRuntimeHelper.LaunchPurpose.HUMAN_SL);
            Map<String, String> overrides = KataGoCommandSpec.parse(command).effectiveOverrides();
            assertEquals("", overrides.get("numSearchThreads"), groups.toString());
            assertEquals("8", overrides.get("numSearchThreadsPerAnalysisThread"));
            assertEquals("1", overrides.get("numAnalysisThreads"));
            assertEquals("8", overrides.get("nnMaxBatchSize"));
            assertEquals(original, Files.readString(config));
          }
        });
  }

  @Test
  void humanSlTensorRtLaunchUsesPackagedCudaCompanionAndLightweightProfile() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-humansl-companion");
          Path engineDir =
              Files.createDirectories(
                  tempRoot
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64-nvidia-tensorrt"));
          Path tensorRtEngine = touch(engineDir.resolve("katago.exe"));
          Path companion =
              touch(engineDir.resolve(KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_NAME));
          writeCurrentTensorRtEngineManifest(engineDir);
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          int originalWidth = Board.boardWidth;
          int originalHeight = Board.boardHeight;
          try {
            Board.boardWidth = 19;
            Board.boardHeight = 19;
            withConfig(
                runtimeWorkDirectory,
                () -> {
                  List<String> command =
                      KataGoRuntimeHelper.prepareBundledLaunchCommand(
                          Arrays.asList(
                              tensorRtEngine.toString(),
                              "analysis",
                              "-config",
                              "analysis.cfg",
                              "-override-config",
                              "nnMaxBatchSize=64,numAnalysisThreads=2"),
                          tensorRtEngine,
                          KataGoRuntimeHelper.LaunchPurpose.HUMAN_SL);

                  assertEquals(
                      normalize(companion).toString(),
                      normalize(Path.of(command.get(0))).toString());
                  String overrides = command.get(command.indexOf("-override-config") + 1);
                  assertTrue(overrides.contains("numAnalysisThreads=1"));
                  assertTrue(overrides.contains("numSearchThreadsPerAnalysisThread=8"));
                  assertTrue(overrides.contains("nnMaxBatchSize=8"));
                  assertTrue(overrides.contains("nnCacheSizePowerOfTwo=20"));
                  assertTrue(overrides.contains("maxBoardXSizeForNNBuffer=19"));
                  assertTrue(overrides.contains("maxBoardYSizeForNNBuffer=19"));
                  assertTrue(overrides.contains("requireMaxBoardSize=true"));
                  assertFalse(KataGoRuntimeHelper.isBundledTensorRtPath(companion));
                });
          } finally {
            Board.boardWidth = originalWidth;
            Board.boardHeight = originalHeight;
          }
        });
  }

  @Test
  void humanSlTensorRtLaunchCanReuseConfiguredBundledCudaEngine() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-humansl-configured-cuda");
          Path tensorRtEngine =
              touch(
                  tempRoot
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64-nvidia-tensorrt")
                      .resolve("katago.exe"));
          Path cudaEngine =
              touch(
                  tempRoot
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64-nvidia50-cuda")
                      .resolve("katago.exe"));
          touchRequiredCuda12_8Dlls(cudaEngine.getParent());
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                Lizzie.config.leelazConfig.put(
                    "engine-settings-list",
                    new JSONArray()
                        .put(new JSONObject().put("command", tensorRtEngine + " gtp"))
                        .put(new JSONObject().put("command", cudaEngine + " gtp")));

                assertEquals(
                    normalize(cudaEngine),
                    normalize(KataGoRuntimeHelper.resolveHumanSlCudaCompanion(tensorRtEngine)));
              });
        });
  }

  @Test
  void humanSlTensorRtLaunchFailsFastWithoutCudaCompanion() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-humansl-no-companion");
          Path tensorRtEngine =
              touch(
                  tempRoot
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64-nvidia-tensorrt")
                      .resolve("katago.exe"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                IllegalStateException error =
                    assertThrows(
                        IllegalStateException.class,
                        () ->
                            KataGoRuntimeHelper.prepareBundledLaunchCommand(
                                Arrays.asList(tensorRtEngine.toString(), "analysis"),
                                tensorRtEngine,
                                KataGoRuntimeHelper.LaunchPurpose.HUMAN_SL));

                String message = error.getMessage();
                assertTrue(message.contains("TensorRT"));
                assertTrue(message.contains("CUDA"));
                assertTrue(
                    message.toLowerCase(Locale.ROOT).contains("reinstall")
                        || message.contains("重新安装")
                        || message.contains("重新安裝"));
              });
        });
  }

  @Test
  void cudaAndTensorRtRuntimesRequireNvrtcCompilerAndBuiltins() throws Exception {
    Path legacyDir = TestTempFolders.create("katago-helper-cudnn8-required");
    Path legacyEngine = touch(legacyDir.resolve("katago.exe"));
    Files.writeString(
        legacyDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"),
        "Profile: cuda12.1-cudnn8\n");
    List<List<String>> legacy =
        KataGoRuntimeHelper.requiredRuntimeDllGroups(legacyEngine, "nvidia");
    List<List<String>> standard =
        KataGoRuntimeHelper.requiredRuntimeDllGroups(
            Path.of("engines/katago/windows-x64-nvidia/katago.exe"), "nvidia");
    List<List<String>> rtx50 =
        KataGoRuntimeHelper.requiredRuntimeDllGroups(
            Path.of("engines/katago/windows-x64-nvidia50-cuda/katago.exe"), "nvidia50-cuda");
    List<List<String>> tensorRt =
        KataGoRuntimeHelper.requiredRuntimeDllGroups(
            Path.of("engines/katago/windows-x64-nvidia-tensorrt/katago.exe"), "nvidia-tensorrt");

    assertTrue(legacy.contains(List.of("nvrtc64_*.dll")));
    assertTrue(legacy.contains(List.of("nvrtc-builtins64_*.dll")));
    assertTrue(standard.contains(List.of("nvrtc64_*.dll")));
    assertTrue(standard.contains(List.of("nvrtc-builtins64_*.dll")));
    assertTrue(rtx50.contains(List.of("nvrtc64_120_0.dll")));
    assertTrue(rtx50.contains(List.of("nvrtc-builtins64_128.dll")));
    assertTrue(tensorRt.contains(List.of("nvrtc64_120_0.dll")));
    assertTrue(tensorRt.contains(List.of("nvrtc-builtins64_128.dll")));
  }

  @Test
  void tensorRtRuntimeUsesPinnedOfficialArchiveSha256() {
    assertEquals(
        "c2758eb60191f01a47b24f54700e5463f577ebe129cd18fe835d0aa9f1e1a16d",
        KataGoRuntimeHelper.TENSORRT_RUNTIME_SHA256);
    assertEquals("12.8.61", KataGoRuntimeHelper.CUDA_12_8_NVRTC_VERSION);
    assertEquals(
        "e43603b09f8a52d681ceb814c00b655af19da53692ab91671dabbf8071c8f93d",
        KataGoRuntimeHelper.CUDA_12_8_NVRTC_SHA256);
  }

  @Test
  void bundledNvidiaEnginePrependsRuntimePath() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-bundled-nvidia");
          Path enginePath =
              touch(
                  tempRoot
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64-nvidia")
                      .resolve("katago.exe"));
          Path originalDirectory = Files.createDirectories(tempRoot.resolve("working-dir"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          Path runtimeDir = Files.createDirectories(runtimeWorkDirectory.resolve("nvidia-runtime"));
          String originalPath = String.join(PATH_SEPARATOR, Arrays.asList("alpha", "beta"));
          ProcessBuilder processBuilder = createProcessBuilder(originalDirectory, originalPath);

          withConfig(
              runtimeWorkDirectory,
              () -> KataGoRuntimeHelper.configureBundledProcessBuilder(processBuilder, enginePath));

          assertEquals(
              normalize(runtimeWorkDirectory),
              normalize(processBuilder.directory().toPath()),
              "Bundled NVIDIA engine should use runtime directory.");
          assertEquals(
              normalize(runtimeDir),
              firstPathEntry(processBuilder.environment().get("PATH")),
              "Bundled NVIDIA engine should prepend runtime directory first.");
          assertEquals(
              normalize(enginePath.getParent()),
              secondPathEntry(processBuilder.environment().get("PATH")),
              "Bundled NVIDIA engine should keep engine directory after runtime directory.");
        });
  }

  @Test
  void nvidia50MarkerPrependsRuntimePath() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-bundled-nvidia50");
          Path engineDir =
              Files.createDirectories(
                  tempRoot.resolve("engines").resolve("katago").resolve("windows-x64"));
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia50-cuda");
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          Path originalDirectory = Files.createDirectories(tempRoot.resolve("working-dir"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          Path runtimeDir = Files.createDirectories(runtimeWorkDirectory.resolve("nvidia-runtime"));
          String originalPath = String.join(PATH_SEPARATOR, Arrays.asList("alpha", "beta"));
          ProcessBuilder processBuilder = createProcessBuilder(originalDirectory, originalPath);

          withConfig(
              runtimeWorkDirectory,
              () -> KataGoRuntimeHelper.configureBundledProcessBuilder(processBuilder, enginePath));

          assertEquals(
              normalize(runtimeDir),
              firstPathEntry(processBuilder.environment().get("PATH")),
              "RTX 50 NVIDIA package should prepend the runtime directory.");
          assertEquals(
              normalize(enginePath.getParent()),
              secondPathEntry(processBuilder.environment().get("PATH")),
              "RTX 50 NVIDIA package should keep the engine directory after runtime.");
        });
  }

  @Test
  void tensorRtLaunchKeepsCudaAndTempCachesInsideRuntimeDirectory() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-cache-env");
          Path enginePath =
              touch(
                  tempRoot
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64-nvidia-tensorrt")
                      .resolve("katago.exe"));
          Path originalDirectory = Files.createDirectories(tempRoot.resolve("working-dir"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          Path runtimeDir = Files.createDirectories(runtimeWorkDirectory.resolve("nvidia-runtime"));
          String originalPath = String.join(PATH_SEPARATOR, Arrays.asList("alpha", "beta"));
          ProcessBuilder processBuilder = createProcessBuilder(originalDirectory, originalPath);

          withConfig(
              runtimeWorkDirectory,
              () -> KataGoRuntimeHelper.configureBundledProcessBuilder(processBuilder, enginePath));

          Path expectedCudaCache = runtimeDir.resolve("cache").resolve("cuda");
          Path expectedTempCache = runtimeDir.resolve("cache").resolve("temp");
          assertEquals(
              normalize(expectedCudaCache),
              normalize(Path.of(processBuilder.environment().get("CUDA_CACHE_PATH"))),
              "Bundled TensorRT should keep CUDA cache under the app runtime directory.");
          assertEquals(
              normalize(expectedTempCache),
              normalize(Path.of(processBuilder.environment().get("TEMP"))),
              "Bundled TensorRT should keep temp files under the app runtime directory.");
          assertEquals(
              normalize(expectedTempCache),
              normalize(Path.of(processBuilder.environment().get("TMP"))),
              "Bundled TensorRT should keep temp files under the app runtime directory.");
          assertTrue(Files.isDirectory(expectedCudaCache));
          assertTrue(Files.isDirectory(expectedTempCache));
        });
  }

  @Test
  void tensorRtUnderSpacedPortablePathUsesSeparateRuntimeDirectory() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-separated-tensorrt");
          Path portableRoot = Files.createDirectories(tempRoot.resolve("KG-next CUDA portable"));
          Path runtimeWorkDirectory =
              Files.createDirectories(portableRoot.resolve("user-data").resolve("runtime"));
          Path engineDir =
              Files.createDirectories(
                  runtimeWorkDirectory
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64-nvidia-tensorrt"));
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt");
          Path runtimeDir = Files.createDirectories(runtimeWorkDirectory.resolve("nvidia-runtime"));
          touchRequiredCuda12_8Dlls(runtimeDir);
          touch(runtimeDir.resolve("nvinfer_10.dll"));
          touch(runtimeDir.resolve("nvonnxparser_10.dll"));
          touch(runtimeDir.resolve("nvinfer_plugin_10.dll"));
          Path originalDirectory = Files.createDirectories(portableRoot.resolve("app"));
          ProcessBuilder processBuilder =
              createProcessBuilder(
                  originalDirectory, String.join(PATH_SEPARATOR, Arrays.asList("alpha", "beta")));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath, "");
                KataGoRuntimeHelper.configureBundledProcessBuilder(processBuilder, enginePath);

                assertTrue(
                    status.ready,
                    "TensorRT should be ready when its engine and runtime are stored separately.");
                assertEquals(
                    normalize(runtimeWorkDirectory),
                    normalize(processBuilder.directory().toPath()),
                    "The TensorRT process should keep all mutable state in user-data/runtime.");
                assertEquals(
                    normalize(runtimeDir),
                    firstPathEntry(processBuilder.environment().get("PATH")),
                    "The separately installed NVIDIA runtime must be first on PATH.");
                assertEquals(
                    normalize(engineDir),
                    secondPathEntry(processBuilder.environment().get("PATH")),
                    "The TensorRT engine directory should follow its runtime on PATH.");
                assertFalse(
                    Files.isRegularFile(engineDir.resolve("cudnn64_9.dll")),
                    "Runtime DLLs should not need to be duplicated into the engine directory.");
              });
        });
  }

  @Test
  void pinnedProjectTensorRtBuildWithStaticZlibIsRuntimeReadyWithoutZlibDll() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-static-zlib-tensorrt");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          Path engineDir =
              Files.createDirectories(
                  runtimeWorkDirectory
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64-nvidia-tensorrt"));
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
          writeCurrentTensorRtEngineManifestWithoutCompanion(engineDir);
          Path runtimeDir = Files.createDirectories(runtimeWorkDirectory.resolve("nvidia-runtime"));
          touchRequiredCuda12_8Dlls(runtimeDir);
          Files.delete(runtimeDir.resolve("z.dll"));
          touch(runtimeDir.resolve("nvinfer_10.dll"));
          touch(runtimeDir.resolve("nvonnxparser_10.dll"));
          touch(runtimeDir.resolve("nvinfer_plugin_10.dll"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath, "");

                assertTrue(
                    status.ready,
                    "Pinned project TensorRT builds statically link zlib and need no zlib DLL.");
                assertTrue(status.missingDlls.isEmpty());
              });
        });
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void pinnedProjectCudaBuildWithStaticZlibIsRuntimeReadyWithoutZlibDll(boolean cuda13)
      throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-static-zlib-cuda");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          Path engineDir =
              Files.createDirectories(
                  runtimeWorkDirectory.resolve(
                      cuda13
                          ? "engines/katago/windows-x64-nvidia-cuda13"
                          : "engines/katago/windows-x64-nvidia"));
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia\n");
          writeProjectEngineManifest(
              engineDir, cuda13 ? "windows-nvidia-cuda13" : "windows-nvidia");
          Path runtimeDir = Files.createDirectories(runtimeWorkDirectory.resolve("nvidia-runtime"));
          if (cuda13) {
            touchRequiredCuda13_2Dlls(runtimeDir);
          } else {
            touchRequiredCuda12_8Dlls(runtimeDir);
          }
          Files.delete(runtimeDir.resolve("z.dll"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath, "");
                assertTrue(status.ready, status.detailText);
                assertTrue(status.verifiedStaticZlib);
                assertFalse(Files.exists(runtimeDir.resolve("nvonnxparser_10.dll")));
                assertFalse(
                    Files.exists(
                        runtimeDir.resolve(cuda13 ? "cudart64_12.dll" : "cudart64_13.dll")));
              });
        });
  }

  @ParameterizedTest
  @CsvSource({
    "cuda12, false",
    "cuda13, false",
    "tensorrt, false",
    "companion-sibling, false",
    "companion-self, false",
    "tensorrt-companion, true",
    "fallback-cuda12, true",
    "fallback-cuda50, true"
  })
  void runtimeValidationCancelsBetweenHashBlocksAcrossLaunchPaths(
      String scenario, boolean humanSlPreparation, @TempDir Path runtimeWorkDirectory)
      throws Exception {
    String driverProperty = "lizzie.opencl.nvidiaDriverVersion";
    String previousDriver = System.getProperty(driverProperty);
    try {
      System.setProperty(driverProperty, "591.86");
      withOsName(
          WINDOWS_OS_NAME,
          () ->
              withConfig(
                  runtimeWorkDirectory,
                  () -> {
                    RuntimeHashFixture fixture = runtimeHashFixture(runtimeWorkDirectory, scenario);
                    AtomicInteger smallFileChecks = new AtomicInteger();
                    AtomicInteger observations = new AtomicInteger();
                    AtomicInteger processes = new AtomicInteger();
                    runRuntimeHashValidation(
                        fixture,
                        humanSlPreparation,
                        () -> {
                          smallFileChecks.incrementAndGet();
                          return false;
                        },
                        observations,
                        processes);
                    assertEquals(humanSlPreparation ? 0 : 1, observations.get());

                    // Keep the larger artifact valid. Only its number of hash blocks changes, so
                    // polls outside this file cannot exhaust the small-file operation's budget.
                    byte[] largeArtifact = new byte[2 * 1024 * 1024];
                    Files.write(fixture.artifact, largeArtifact);
                    String digest = sha256(fixture.artifact);
                    String digestKey =
                        fixture.artifact.getFileName().toString()
                                .equals(KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_NAME)
                            ? "HumanSL companion SHA-256: "
                            : "Executable SHA-256: ";
                    String manifest = Files.readString(fixture.manifest);
                    assertTrue(manifest.contains(digestKey + EMPTY_FILE_SHA256));
                    Files.writeString(
                        fixture.manifest,
                        manifest.replace(digestKey + EMPTY_FILE_SHA256, digestKey + digest));
                    if (fixture.companionDigest) {
                      KataGoRuntimeHelper.setHumanSlCompanionSha256ForTests(digest);
                    } else if (fixture.artifact.getParent().equals(fixture.engine.getParent())) {
                      KataGoRuntimeHelper.setKatagoExecutableSha256ForTests(digest);
                    }

                    observations.set(0);
                    AtomicInteger checks = new AtomicInteger();
                    BooleanSupplier cancelDuringHash =
                        () -> checks.incrementAndGet() > smallFileChecks.get();
                    if (humanSlPreparation) {
                      assertThrows(
                          CancellationException.class,
                          () ->
                              runRuntimeHashValidation(
                                  fixture, true, cancelDuringHash, observations, processes));
                    } else {
                      InterruptedIOException failure =
                          assertThrows(
                              InterruptedIOException.class,
                              () ->
                                  runRuntimeHashValidation(
                                      fixture, false, cancelDuringHash, observations, processes));
                      assertInstanceOf(CancellationException.class, failure.getCause());
                    }
                    assertEquals(
                        humanSlPreparation ? 0 : fixture.observationsBeforeHash,
                        observations.get());
                    assertFalse(Thread.currentThread().isInterrupted());
                    assertEquals(0, processes.get(), "Hash cancellation must precede GPU probing.");

                    // Windows also requires the cancelled hash stream to have released the file.
                    Files.delete(fixture.artifact);
                    Files.write(fixture.artifact, largeArtifact);
                    observations.set(0);
                    runRuntimeHashValidation(
                        fixture, humanSlPreparation, () -> false, observations, processes);
                    assertEquals(humanSlPreparation ? 0 : 1, observations.get());
                    assertEquals(0, processes.get());
                  }));
    } finally {
      restoreProperty(driverProperty, previousDriver);
    }
  }

  /** AI Coach's companion, or the CUDA engine that stands in for it, is read when AI Coach starts. */
  @ParameterizedTest
  @ValueSource(strings = {"tensorrt-companion", "fallback-cuda12", "fallback-cuda50"})
  void ordinaryTensorRtLaunchDoesNotReadAiCoachsExecutable(
      String scenario, @TempDir Path runtimeWorkDirectory) throws Exception {
    String driverProperty = "lizzie.opencl.nvidiaDriverVersion";
    String previousDriver = System.getProperty(driverProperty);
    try {
      System.setProperty(driverProperty, "591.86");
      withOsName(
          WINDOWS_OS_NAME,
          () ->
              withConfig(
                  runtimeWorkDirectory,
                  () -> {
                    RuntimeHashFixture fixture = runtimeHashFixture(runtimeWorkDirectory, scenario);
                    int[] polls = new int[2];
                    for (int run = 0; run < polls.length; run++) {
                      int current = run;
                      AtomicInteger observations = new AtomicInteger();
                      runRuntimeHashValidation(
                          fixture,
                          false,
                          () -> {
                            polls[current]++;
                            return false;
                          },
                          observations,
                          new AtomicInteger());
                      assertEquals(1, observations.get());
                      // Hashing this larger file would poll once for each of its blocks.
                      Files.write(fixture.artifact, new byte[2 * 1024 * 1024]);
                    }
                    assertEquals(polls[0], polls[1]);
                  }));
    } finally {
      restoreProperty(driverProperty, previousDriver);
    }
  }

  private record RuntimeHashFixture(
      Path engine,
      Path artifact,
      Path manifest,
      boolean companionDigest,
      int observationsBeforeHash,
      boolean requiresInferenceCache) {}

  private static RuntimeHashFixture runtimeHashFixture(Path root, String scenario)
      throws Exception {
    boolean cuda = scenario.equals("cuda12") || scenario.equals("cuda13");
    boolean cuda13 = scenario.equals("cuda13");
    Path engineDir =
        Files.createDirectories(
            root.resolve("engines/katago")
                .resolve(
                    cuda
                        ? (cuda13 ? "windows-x64-nvidia-cuda13" : "windows-x64-nvidia")
                        : "windows-x64-nvidia-tensorrt"));
    Path engine = touch(engineDir.resolve("katago.exe"));
    Path runtimeDir = Files.createDirectories(root.resolve("nvidia-runtime"));
    if (cuda13) touchRequiredCuda13_2Dlls(runtimeDir);
    else touchRequiredCuda12_8Dlls(runtimeDir);
    Files.copy(
        runtimeDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"),
        engineDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"));
    if (cuda) {
      writeProjectEngineManifest(engineDir, cuda13 ? "windows-nvidia-cuda13" : "windows-nvidia");
    } else {
      writeCurrentTensorRtEngineManifest(engineDir);
      touch(runtimeDir.resolve("nvinfer_10.dll"));
      touch(runtimeDir.resolve("nvonnxparser_10.dll"));
      touch(runtimeDir.resolve("nvinfer_plugin_10.dll"));
    }
    Path companion = engineDir.resolve(KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_NAME);
    Path artifact = engine;
    Path manifest = engineDir.resolve("lizzieyzy-next-katago-engine-manifest.txt");
    boolean companionDigest = false;
    int observationsBeforeHash = 0;
    if (scenario.equals("tensorrt-companion") || scenario.equals("companion-self")) {
      artifact = companion;
      companionDigest = true;
      observationsBeforeHash = scenario.equals("tensorrt-companion") ? 1 : 0;
    }
    if (scenario.startsWith("companion-")) engine = companion;
    if (scenario.startsWith("fallback-")) {
      Files.delete(companion);
      writeCurrentTensorRtEngineManifestWithoutCompanion(engineDir);
      boolean cuda50 = scenario.equals("fallback-cuda50");
      Path fallbackDir =
          Files.createDirectories(
              root.resolve("engines/katago")
                  .resolve(cuda50 ? "windows-x64-nvidia50-cuda" : "windows-x64-nvidia"));
      artifact = touch(fallbackDir.resolve("katago.exe"));
      writeProjectEngineManifest(fallbackDir, "windows-nvidia");
      Files.copy(
          runtimeDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"),
          fallbackDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"));
      manifest = fallbackDir.resolve("lizzieyzy-next-katago-engine-manifest.txt");
      companionDigest = cuda50;
      observationsBeforeHash = 1;
      Lizzie.config.leelazConfig.put(
          "engine-settings-list",
          new JSONArray().put(new JSONObject().put("command", "\"" + artifact + "\" gtp")));
    }
    touch(engine.getParent().resolve("validation-model.bin.gz"));
    touch(engine.getParent().resolve("validation.cfg"));
    return new RuntimeHashFixture(
        engine, artifact, manifest, companionDigest, observationsBeforeHash, cuda13);
  }

  private static void runRuntimeHashValidation(
      RuntimeHashFixture fixture,
      boolean humanSlPreparation,
      BooleanSupplier cancelled,
      AtomicInteger observations,
      AtomicInteger processes)
      throws IOException {
    List<String> command =
        List.of(
            fixture.engine.toString(),
            "analysis",
            "-model",
            fixture.engine.getParent().resolve("validation-model.bin.gz").toString(),
            "-config",
            fixture.engine.getParent().resolve("validation.cfg").toString());
    java.util.function.Consumer<Process> started =
        process -> {
          processes.incrementAndGet();
          process.destroyForcibly();
        };
    if (humanSlPreparation) {
      List<String> prepared =
          KataGoRuntimeHelper.prepareBundledLaunchCommand(
              command,
              fixture.engine,
              KataGoRuntimeHelper.LaunchPurpose.HUMAN_SL,
              EngineCommandVisibility.VISIBLE,
              CudaKernelOptions.Choice.current(),
              cancelled,
              started);
      assertEquals(normalize(fixture.artifact), normalize(Path.of(prepared.get(0))));
    } else {
      if (fixture.requiresInferenceCache) {
        // CUDA 13 always requires inference even on a recent driver. Supply an exact valid cache
        // for each artifact version so both normal controls exercise the complete launch preflight.
        KataGoRuntimeHelper.CudaCompatibilityProbeInputs inputs =
            KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(fixture.engine, command);
        KataGoRuntimeHelper.rememberCudaCompatibilityProbe(
            KataGoRuntimeHelper.cudaCompatibilityProbeMarker(fixture.engine),
            KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(
                fixture.engine,
                inputs,
                System.getProperty("lizzie.opencl.nvidiaDriverVersion")));
      }
      KataGoRuntimeHelper.ensureBundledRuntimeReady(
          fixture.engine,
          command,
          String.join(" ", command),
          null,
          status -> {
            observations.incrementAndGet();
            assertTrue(status.ready, status.detailText);
          },
          CudaKernelOptions.Choice.current(),
          cancelled,
          started);
    }
  }

  @Test
  void cuda13RuntimeUsesExactCoreDllsAndTheCompleteCudnnClosure() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path root = TestTempFolders.create("katago-helper-cuda13-closure");
          Path engineDir =
              Files.createDirectories(root.resolve("engines/katago/windows-x64-nvidia-cuda13"));
          Path engine = touch(engineDir.resolve("katago.exe"));
          Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia\n");
          touchRequiredCuda13_2Dlls(engineDir);
          withConfig(
              root,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus valid =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(engine, "");
                assertTrue(valid.ready, valid.detailText);
                assertFalse(valid.verifiedStaticZlib);
                assertFalse(Files.exists(engineDir.resolve("cudart64_12.dll")));
                for (String dll : CUDA13_CORE_AND_CUDNN_DLLS) {
                  Files.delete(engineDir.resolve(dll));
                  KataGoRuntimeHelper.NvidiaRuntimeStatus missing =
                      KataGoRuntimeHelper.inspectNvidiaRuntime(engine, "");
                  assertFalse(missing.ready, "CUDA13 must fail preflight without " + dll);
                  assertTrue(missing.missingDlls.contains(dll), missing.missingDlls.toString());
                  touch(engineDir.resolve(dll));
                }
                Files.delete(engineDir.resolve("nvrtc-builtins64_132.dll"));
                touch(engineDir.resolve("nvrtc-builtins64_128.dll"));
                assertFalse(KataGoRuntimeHelper.inspectNvidiaRuntime(engine, "").ready);
              });
        });
  }

  @Test
  void cuda13RuntimeRequiresItsPinnedNvrtcAndCuda13CudnnArchive() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path root = TestTempFolders.create("katago-helper-cuda13-metadata");
          Path engineDir =
              Files.createDirectories(root.resolve("engines/katago/windows-x64-nvidia-cuda13"));
          Path engine = touch(engineDir.resolve("katago.exe"));
          Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia\n");
          touchRequiredCuda13_2Dlls(engineDir);
          Path manifest = engineDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt");
          String pinned = Files.readString(manifest);
          withConfig(
              root,
              () -> {
                for (String bad :
                    List.of(
                        pinned.replace("13.2.86", "13.2.85"),
                        pinned.replace(
                            KataGoRuntimeHelper.CUDA_13_2_NVRTC_SHA256,
                            KataGoRuntimeHelper.CUDA_12_8_NVRTC_SHA256),
                        pinned.replace("9.24.0.43", "9.24.0.42"),
                        pinned.replace(
                            KataGoRuntimeHelper.CUDNN_9_24_CUDA13_SHA256, EMPTY_FILE_SHA256))) {
                  Files.writeString(manifest, bad);
                  KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                      KataGoRuntimeHelper.inspectNvidiaRuntime(engine, "");
                  assertFalse(status.ready, "Mismatched archive metadata must fail preflight.");
                  assertTrue(
                      status.missingDlls.stream().anyMatch(value -> value.contains("manifest")));
                }
                Files.writeString(manifest, pinned);
                assertTrue(KataGoRuntimeHelper.inspectNvidiaRuntime(engine, "").ready);
              });
        });
  }

  @Test
  void cuda13AndCuda12RuntimeRequirementsRemainSeparate() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path root = TestTempFolders.create("katago-helper-cuda-profile-separation");
          Path engineDir =
              Files.createDirectories(root.resolve("engines/katago/windows-x64-nvidia"));
          Path engine = touch(engineDir.resolve("katago.exe"));
          touchRequiredCuda13_2Dlls(engineDir);
          withConfig(
              root,
              () -> {
                Path manifest = engineDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt");
                String cuda13Manifest = Files.readString(manifest);
                Files.writeString(
                    manifest, cuda13Manifest.replace("cuda13.2-cudnn9.24", "cuda12.8-cudnn9"));
                KataGoRuntimeHelper.NvidiaRuntimeStatus cuda12 =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(engine, "");
                assertFalse(cuda12.ready);
                assertTrue(cuda12.missingDlls.contains("cudart64_12.dll"));
                assertTrue(cuda12.missingDlls.contains("nvrtc-builtins64_128.dll"));
                assertTrue(cuda12.missingDlls.contains("CUDA NVRTC 12.8.61 manifest"));

                for (String dll : CUDA13_CORE_AND_CUDNN_DLLS) Files.delete(engineDir.resolve(dll));
                touchRequiredCuda12_8Dlls(engineDir);
                Files.writeString(manifest, cuda13Manifest);
                KataGoRuntimeHelper.NvidiaRuntimeStatus cuda13 =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(engine, "");
                assertFalse(cuda13.ready);
                assertTrue(cuda13.missingDlls.contains("cudart64_13.dll"));
                assertTrue(cuda13.missingDlls.contains("nvrtc-builtins64_132.dll"));
              });
        });
  }

  @Test
  void managedCuda13DirectoryCannotFallBackToCuda12WhenItsManifestIsMissingOrMismatched()
      throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path root = TestTempFolders.create("katago-helper-cuda13-missing-profile");
          Path engineDir =
              Files.createDirectories(root.resolve("engines/katago/windows-x64-nvidia-cuda13"));
          Path engine = touch(engineDir.resolve("katago.exe"));
          touchRequiredCuda12_8Dlls(engineDir);
          withConfig(
              root,
              () -> {
                assertEquals("nvidia", KataGoRuntimeHelper.resolveNvidiaBackend(engine));
                for (boolean deleteManifest : List.of(false, true)) {
                  if (deleteManifest) {
                    Files.delete(engineDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"));
                  }
                  KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                      KataGoRuntimeHelper.inspectNvidiaRuntime(engine, "");
                  assertFalse(status.ready);
                  assertTrue(status.missingDlls.contains("cudart64_13.dll"));
                  assertTrue(status.missingDlls.contains("CUDA NVRTC 13.2.86 manifest"));
                }
              });
        });
  }

  @Test
  void cuda13CannotUseCuda12EngineProvenanceForStaticZlibExemption() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path root = TestTempFolders.create("katago-helper-cuda13-zlib-provenance");
          Path engineDir =
              Files.createDirectories(root.resolve("engines/katago/windows-x64-nvidia-cuda13"));
          Path engine = touch(engineDir.resolve("katago.exe"));
          Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia\n");
          touchRequiredCuda13_2Dlls(engineDir);
          writeProjectEngineManifest(engineDir, "windows-nvidia");
          Files.delete(engineDir.resolve("z.dll"));
          withConfig(root, () -> assertMissingDynamicZlib(engine));
        });
  }

  @Test
  void cuda13DriverCompatibilityRequiresItsOwnRealInferenceProbe() throws Exception {
    Path engineDir = TestTempFolders.create("katago-helper-cuda13-driver");
    Path engine = touch(engineDir.resolve("katago.exe"));
    Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia\n");
    touchRequiredCuda13_2Dlls(engineDir);
    assertEquals(
        NvidiaGpuDetector.CudaCompatibility.UNSUPPORTED,
        KataGoRuntimeHelper.cudaDriverCompatibility(engine, "579.99"));
    assertEquals(
        NvidiaGpuDetector.CudaCompatibility.UNSUPPORTED,
        KataGoRuntimeHelper.cudaDriverCompatibility(engine, "570.65"));
    assertEquals(
        NvidiaGpuDetector.CudaCompatibility.PROBE_REQUIRED,
        KataGoRuntimeHelper.cudaDriverCompatibility(engine, "580.00"));
    assertEquals(
        NvidiaGpuDetector.CudaCompatibility.PROBE_REQUIRED,
        KataGoRuntimeHelper.cudaDriverCompatibility(engine, "610.74"));
    assertEquals(
        NvidiaGpuDetector.CudaCompatibility.UNKNOWN,
        KataGoRuntimeHelper.cudaDriverCompatibility(engine, null));
    assertEquals(
        NvidiaGpuDetector.CudaCompatibility.UNKNOWN,
        KataGoRuntimeHelper.cudaDriverCompatibility(engine, "unknown"));
    touchRequiredCuda12_8Dlls(engineDir);
    assertEquals(
        NvidiaGpuDetector.CudaCompatibility.SUPPORTED,
        KataGoRuntimeHelper.cudaDriverCompatibility(engine, "570.65"));
    assertEquals(
        NvidiaGpuDetector.CudaCompatibility.PROBE_REQUIRED,
        KataGoRuntimeHelper.cudaDriverCompatibility(engine, "560.76"));
  }

  @Test
  void cuda13CompatibilityCacheSeparatesProfilesAndTracksRuntimeChanges() throws Exception {
    Path root = TestTempFolders.create("katago-helper-cuda13-probe-cache");
    Path engineDir = Files.createDirectories(root.resolve("engines/katago/windows-x64-nvidia"));
    Path engine = touch(engineDir.resolve("katago.exe"));
    Path model = Files.writeString(root.resolve("model.bin.gz"), "model");
    Path config = Files.writeString(root.resolve("gtp.cfg"), "config");
    touchRequiredCuda13_2Dlls(engineDir);
    withConfig(
        root,
        () -> {
          String cuda13 =
              KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(
                  engine, model, config, "610.74");
          Path cuda13Marker = KataGoRuntimeHelper.cudaCompatibilityProbeMarker(engine);
          assertEquals(
              "cuda13.2-cudnn9.24-inference-compatibility-v1.txt",
              cuda13Marker.getFileName().toString());
          KataGoRuntimeHelper.rememberCudaCompatibilityProbe(cuda13Marker, cuda13);
          Files.writeString(engineDir.resolve("cudnn_ext64_9.dll"), "runtime changed");
          String changedRuntime =
              KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(
                  engine, model, config, "610.74");
          assertFalse(
              KataGoRuntimeHelper.hasMatchingCudaCompatibilityProbe(cuda13Marker, changedRuntime));
          touchRequiredCuda12_8Dlls(engineDir);
          String cuda12 =
              KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(
                  engine, model, config, "610.74");
          Path cuda12Marker = KataGoRuntimeHelper.cudaCompatibilityProbeMarker(engine);
          assertFalse(cuda12Marker.equals(cuda13Marker));
          assertFalse(cuda12.equals(cuda13));
          assertFalse(KataGoRuntimeHelper.hasMatchingCudaCompatibilityProbe(cuda13Marker, cuda12));
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"windows-nvidia", "windows-nvidia-cuda13", "windows-tensorrt"})
  void historicalStaticZlibBuildRemainsUsableWithoutAuthorizingCurrentRelease(String assetId)
      throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path root = TestTempFolders.create("katago-historical-linkage");
          SetupSnapshot original = createUnifiedNvidiaSnapshot(root);
          Path engineDir = original.enginePath.getParent();
          boolean cuda13 = assetId.equals("windows-nvidia-cuda13");
          boolean tensorRt = assetId.equals("windows-tensorrt");
          if (cuda13 || tensorRt) {
            engineDir =
                engineDir.resolveSibling(
                    cuda13 ? "windows-x64-nvidia-cuda13" : "windows-x64-nvidia-tensorrt");
          }
          Path engine = touch(engineDir.resolve("katago.exe"));
          Files.writeString(engine, "older engine binary");
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-engine-backend.txt"),
              tensorRt ? "nvidia-tensorrt\n" : "nvidia\n");
          if (cuda13) touchRequiredCuda13_2Dlls(engineDir);
          else touchRequiredCuda12_8Dlls(engineDir);
          if (tensorRt) {
            touch(engineDir.resolve("nvinfer_10.dll"));
            touch(engineDir.resolve("nvonnxparser_10.dll"));
            touch(engineDir.resolve("nvinfer_plugin_10.dll"));
          }
          Files.delete(engineDir.resolve("z.dll"));
          KataGoAssetCatalog.Asset asset = KataGoAssetCatalog.get().asset(assetId);
          String oldCommit = "1234567890abcdef1234567890abcdef12345678";
          String manifest =
              KataGoAssetCatalog.get()
                  .engineManifestText(asset)
                  .replace(
                      "KataGo release: " + KataGoAssetCatalog.get().katagoReleaseTag(),
                      "KataGo release: old-release")
                  .replace("Asset SHA-256: " + asset.sha256(), "Asset SHA-256: " + "1".repeat(64))
                  .replace(
                      "Executable SHA-256: " + asset.executableSha256(),
                      "Executable SHA-256: " + sha256(engine))
                  .replace("Source commit: " + asset.sourceCommit(), "Source commit: " + oldCommit)
                  .replace(
                      "Engine release tag: " + asset.releaseTag(),
                      "Engine release tag: kg-next-" + oldCommit.substring(0, 12));
          Path manifestPath = engineDir.resolve("lizzieyzy-next-katago-engine-manifest.txt");
          Files.writeString(manifestPath, manifest);
          SetupSnapshot historical = original.withEnginePath(engine);
          withConfig(
              Files.createDirectories(root.resolve("runtime-root")),
              () -> {
                assertTrue(KataGoRuntimeHelper.inspectNvidiaRuntime(engine, "").ready);
                if (tensorRt) {
                  var status = KataGoRuntimeHelper.inspectTensorRtInstall(historical);
                  assertFalse(status.engineCurrent);
                  assertFalse(status.installed);
                  assertFalse(status.activatable);
                  assertThrows(
                      IOException.class,
                      () -> KataGoRuntimeHelper.applyInstalledTensorRt(historical));
                  Path companion =
                      touch(
                          engine.resolveSibling(KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_NAME));
                  Files.writeString(
                      manifestPath,
                      "HumanSL companion: katago-human-sl-cuda.exe\nHumanSL companion SHA-256: "
                          + EMPTY_FILE_SHA256
                          + "\n",
                      StandardOpenOption.APPEND);
                  assertMissingDynamicZlib(companion);
                }
                Files.writeString(engine, "changed after manifest");
                assertMissingDynamicZlib(engine);
              });
        });
  }

  @Test
  void staticZlibExemptionFailsClosedWhenProvenanceOrRuntimeIsInvalid() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-static-zlib-fail-closed");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          Path engineDir =
              Files.createDirectories(
                  runtimeWorkDirectory.resolve("engines/katago/windows-x64-nvidia-tensorrt"));
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
          Path manifest = engineDir.resolve("lizzieyzy-next-katago-engine-manifest.txt");
          Path runtimeDir = Files.createDirectories(runtimeWorkDirectory.resolve("nvidia-runtime"));
          touchRequiredCuda12_8Dlls(runtimeDir);
          Files.delete(runtimeDir.resolve("z.dll"));
          touch(runtimeDir.resolve("nvinfer_10.dll"));
          touch(runtimeDir.resolve("nvonnxparser_10.dll"));
          touch(runtimeDir.resolve("nvinfer_plugin_10.dll"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                writeCurrentTensorRtEngineManifestWithoutCompanion(engineDir);
                assertTrue(KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath, "").ready);

                Files.delete(manifest);
                assertMissingDynamicZlib(enginePath);

                writeCurrentTensorRtEngineManifestWithoutCompanion(engineDir);
                Files.writeString(
                    manifest, "Origin: project-source-build\n", StandardOpenOption.APPEND);
                assertMissingDynamicZlib(enginePath);

                writeCurrentTensorRtEngineManifestWithoutCompanion(engineDir);
                Files.writeString(enginePath, "tampered executable");
                assertMissingDynamicZlib(enginePath);

                Files.write(enginePath, new byte[0]);
                writeCurrentTensorRtEngineManifestWithoutCompanion(engineDir);
                Files.writeString(
                    manifest,
                    Files.readString(manifest)
                        .replace("Origin: project-source-build", "Origin: official-release"));
                assertMissingDynamicZlib(enginePath);

                writeCurrentTensorRtEngineManifestWithoutCompanion(engineDir);
                Files.delete(runtimeDir.resolve("cudnn64_9.dll"));
                KataGoRuntimeHelper.NvidiaRuntimeStatus missingCudnn =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath, "");
                assertFalse(missingCudnn.ready);
                assertTrue(missingCudnn.missingDlls.contains("cudnn64_9.dll"));
              });
        });
  }

  @Test
  void externalTensorRtEngineStillRequiresDynamicZlib() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-external-zlib");
          Path engineDir = Files.createDirectories(tempRoot.resolve("external"));
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
          touchRequiredCuda12_8Dlls(engineDir);
          Files.delete(engineDir.resolve("z.dll"));
          touch(engineDir.resolve("nvinfer_10.dll"));
          touch(engineDir.resolve("nvonnxparser_10.dll"));
          touch(engineDir.resolve("nvinfer_plugin_10.dll"));

          assertMissingDynamicZlib(enginePath);
        });
  }

  @Test
  void standardNvidia117RuntimeRequiresCudnn9() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-nvidia117-runtime");
          Path engineDir =
              Files.createDirectories(
                  tempRoot.resolve("engines").resolve("katago").resolve("windows-x64"));
          Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia");
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"),
              "Profile: cuda12.1-cudnn9\n");
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          touchCommonCuda12Dlls(engineDir);
          touch(engineDir.resolve("cudnn64_8.dll"));
          touch(engineDir.resolve("libz.dll"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath, "");

                assertTrue(status.applicable);
                assertFalse(status.ready);
                assertTrue(status.missingDlls.contains("cudnn64_9.dll"));
              });
        });
  }

  @Test
  void standardNvidia117RuntimeAcceptsOfficialZDllName() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-nvidia117-zdll");
          Path engineDir =
              Files.createDirectories(
                  tempRoot.resolve("engines").resolve("katago").resolve("windows-x64"));
          Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia");
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"),
              "Profile: cuda12.1-cudnn9\n");
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          touchCommonCuda12Dlls(engineDir);
          touch(engineDir.resolve("cudnn64_9.dll"));
          touch(engineDir.resolve("z.dll"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath, "");

                assertTrue(status.applicable);
                assertTrue(
                    status.ready, "KataGo 1.17's official z.dll must satisfy the runtime check.");
                assertTrue(status.missingDlls.isEmpty());
              });
        });
  }

  @Test
  void legacyStandardNvidiaRuntimeStillAcceptsCudnn8() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-nvidia-legacy-runtime");
          Path engineDir =
              Files.createDirectories(
                  tempRoot.resolve("engines").resolve("katago").resolve("windows-x64"));
          Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia");
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"),
              "Profile: cuda12.1-cudnn8\n");
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          touchCommonCuda12Dlls(engineDir);
          touch(engineDir.resolve("cudnn64_8.dll"));
          touch(engineDir.resolve("libz.dll"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath, "");

                assertTrue(status.applicable);
                assertTrue(status.ready);
                assertTrue(status.missingDlls.isEmpty());
              });
        });
  }

  @Test
  void oldStandardNvidiaRuntimeWithoutNvrtcIsNotReady() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-nvidia-missing-nvrtc");
          Path engineDir =
              Files.createDirectories(
                  tempRoot.resolve("engines").resolve("katago").resolve("windows-x64"));
          Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia");
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"),
              "Profile: cuda12.1-cudnn9\n");
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          touchCuda12CoreWithoutNvrtc(engineDir);
          touch(engineDir.resolve("cudnn64_9.dll"));
          touch(engineDir.resolve("z.dll"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath, "");

                assertFalse(status.ready);
                assertTrue(status.missingDlls.contains("nvrtc64_*.dll"));
                assertTrue(status.missingDlls.contains("nvrtc-builtins64_*.dll"));
              });
        });
  }

  @Test
  void standardNvidiaRuntimeCanUseNvrtcFromExplicitLaunchPath() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-nvidia-nvrtc-path");
          Path engineDir =
              Files.createDirectories(
                  tempRoot.resolve("engines").resolve("katago").resolve("windows-x64"));
          Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia");
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"),
              "Profile: cuda12.1-cudnn9\n");
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          touchCuda12CoreWithoutNvrtc(engineDir);
          touch(engineDir.resolve("cudnn64_9.dll"));
          touch(engineDir.resolve("z.dll"));
          Path launchPathDir = Files.createDirectories(tempRoot.resolve("launch-path"));
          touch(launchPathDir.resolve("nvrtc64_120_0.dll"));
          touch(launchPathDir.resolve("nvrtc-builtins64_126.dll"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath, launchPathDir.toString());

                assertTrue(status.ready);
                assertTrue(status.missingDlls.isEmpty());
              });
        });
  }

  @Test
  void rtx50RuntimeWithoutPinnedNvrtcManifestIsNotReady() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-nvidia50-nvrtc-manifest");
          Path engineDir =
              Files.createDirectories(
                  tempRoot.resolve("engines").resolve("katago").resolve("windows-x64"));
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia50-cuda");
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          touchRequiredCuda12_8Dlls(engineDir);
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"),
              "Profile: cuda12.8-cudnn9\n"
                  + "- CUDA NVRTC: 12.8.60 | fixture | sha256="
                  + KataGoRuntimeHelper.CUDA_12_8_NVRTC_SHA256
                  + "\n");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath, "");

                assertFalse(status.ready);
                assertTrue(
                    status.missingDlls.contains("CUDA NVRTC 12.8.61 manifest"),
                    "RTX 50 migration must reject an unpinned NVRTC manifest");
              });
        });
  }

  @Test
  void nvidia50CudaRuntimeAcceptsCudnn9() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-nvidia50-cuda-runtime");
          Path engineDir =
              Files.createDirectories(
                  tempRoot.resolve("engines").resolve("katago").resolve("windows-x64"));
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia50-cuda");
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          touchRequiredCuda12_8Dlls(engineDir);
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath);

                assertTrue(status.applicable, "RTX 50 CUDA package should need NVIDIA runtime.");
                assertTrue(status.ready, "CUDA 12.8/cuDNN 9 runtime should satisfy RTX 50 CUDA.");
                assertEquals(0, status.missingDlls.size());
              });
        });
  }

  @Test
  void nvidia50CudaRuntimeRejectsOldCudnn8OnlyBundle() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-nvidia50-cuda-old-cudnn");
          Path engineDir =
              Files.createDirectories(
                  tempRoot.resolve("engines").resolve("katago").resolve("windows-x64"));
          Files.writeString(
              engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia50-cuda");
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          touchCommonCuda12Dlls(engineDir);
          touch(engineDir.resolve("cudnn64_8.dll"));
          touch(engineDir.resolve("libz.dll"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath);

                assertTrue(status.applicable);
                assertEquals(false, status.ready);
                assertTrue(
                    status.missingDlls.contains("cudnn64_9.dll"),
                    "RTX 50 CUDA package must require cuDNN 9.");
              });
        });
  }

  @Test
  void nvidia50TensorRtRuntimeRequiresTensorRtDlls() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-nvidia50-trt-runtime");
          Path engineDir =
              Files.createDirectories(
                  tempRoot.resolve("engines").resolve("katago").resolve("windows-x64"));
          Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia50-trt");
          Path enginePath = touch(engineDir.resolve("katago.exe"));
          touchRequiredCuda12_8Dlls(engineDir);
          touch(engineDir.resolve("nvinfer_10.dll"));
          touch(engineDir.resolve("nvonnxparser_10.dll"));
          touch(engineDir.resolve("nvinfer_plugin_10.dll"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.NvidiaRuntimeStatus status =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath);

                assertTrue(status.applicable, "TensorRT package should need NVIDIA runtime.");
                assertTrue(status.ready, "TensorRT runtime DLLs should satisfy the package.");
              });
        });
  }

  @Test
  void tensorRtInstallSpecUsesReviewedSourceAssetAndWritableRuntimeTarget() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-spec");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.TensorRtInstallSpec spec =
                    KataGoRuntimeHelper.buildTensorRtInstallSpec(snapshot);

                KataGoAssetCatalog catalog = KataGoAssetCatalog.get();
                KataGoAssetCatalog.Asset asset = catalog.asset("windows-tensorrt");
                assertTrue(
                    spec.katagoUrl.endsWith("/katago-source-47aadc08518b-windows-tensorrt.zip"));
                assertEquals(catalog.assetDownloadUrl(asset), spec.katagoUrl);
                assertEquals(asset.sha256(), spec.katagoSha256);
                assertEquals(asset.sizeBytes(), spec.katagoSizeBytes);
                assertEquals(6, spec.runtimePackageCount);
                assertTrue(spec.totalDownloadBytes > 3_000_000_000L);
                assertEquals(
                    normalize(
                        runtimeWorkDirectory
                            .resolve("engines")
                            .resolve("katago")
                            .resolve("windows-x64-nvidia-tensorrt")),
                    normalize(spec.targetEngineDir));
                assertEquals(
                    normalize(spec.targetEngineDir.resolve("katago.exe")),
                    normalize(spec.targetEnginePath));
              });
        });
  }

  @Test
  void tensorRtNvidiaMirrorSelectionPrefersFastestUsableHost() {
    KataGoRuntimeHelper.NvidiaMirrorProbeResult cnResult =
        new KataGoRuntimeHelper.NvidiaMirrorProbeResult(
            "developer.download.nvidia.cn", 512_000L, 1200L, null);
    KataGoRuntimeHelper.NvidiaMirrorProbeResult comResult =
        new KataGoRuntimeHelper.NvidiaMirrorProbeResult(
            "developer.download.nvidia.com", 512_000L, 300L, null);

    assertEquals(
        "developer.download.nvidia.com",
        KataGoRuntimeHelper.selectNvidiaDownloadHostFromProbes(cnResult, comResult));
  }

  @Test
  void tensorRtNvidiaMirrorSelectionFallsBackToWorkingHost() {
    KataGoRuntimeHelper.NvidiaMirrorProbeResult cnResult =
        new KataGoRuntimeHelper.NvidiaMirrorProbeResult(
            "developer.download.nvidia.cn", 0L, 6000L, "timeout");
    KataGoRuntimeHelper.NvidiaMirrorProbeResult comResult =
        new KataGoRuntimeHelper.NvidiaMirrorProbeResult(
            "developer.download.nvidia.com", 256_000L, 500L, null);

    assertEquals(
        "developer.download.nvidia.com",
        KataGoRuntimeHelper.selectNvidiaDownloadHostFromProbes(cnResult, comResult));
  }

  @Test
  void tensorRtNvidiaMirrorUrlRewriteOnlyTouchesNvidiaDownloadHosts() {
    assertEquals(
        "https://developer.download.nvidia.cn/compute/cuda/redist/redistrib_12.8.0.json",
        KataGoRuntimeHelper.mirrorNvidiaDownloadUrl(
            "https://developer.download.nvidia.com/compute/cuda/redist/redistrib_12.8.0.json",
            "developer.download.nvidia.cn"));
    assertEquals(
        "https://example.com/compute/cuda/redist/redistrib_12.8.0.json",
        KataGoRuntimeHelper.mirrorNvidiaDownloadUrl(
            "https://example.com/compute/cuda/redist/redistrib_12.8.0.json",
            "developer.download.nvidia.cn"));
  }

  @Test
  void tensorRtInstallSpecKeepsExistingLegacyTargetCompatible() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-legacy-spec");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          Path legacyEnginePath =
              touch(
                  runtimeWorkDirectory
                      .resolve("engines")
                      .resolve("katago")
                      .resolve("windows-x64-nvidia50-trt")
                      .resolve("katago.exe"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.TensorRtInstallSpec spec =
                    KataGoRuntimeHelper.buildTensorRtInstallSpec(snapshot);

                assertEquals(
                    normalize(legacyEnginePath.getParent()), normalize(spec.targetEngineDir));
                assertEquals(normalize(legacyEnginePath), normalize(spec.targetEnginePath));
              });
        });
  }

  @Test
  void tensorRtInstallCreatesSeparateEngineProfileFromFixture() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-install");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
          Path fixtureZip =
              createTensorRtFixtureZip(tempRoot.resolve("fixture").resolve("katago-trt.zip"));
          withTensorRtFixtureProperties(
              fixtureZip.toUri().toString(),
              sha256(fixtureZip),
              Files.size(fixtureZip),
              () ->
                  withConfig(
                      runtimeWorkDirectory,
                      () -> {
                        SetupResult result =
                            KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                snapshot, null, new DownloadSession());
                        Path targetDir =
                            runtimeWorkDirectory
                                .resolve("engines")
                                .resolve("katago")
                                .resolve("windows-x64-nvidia-tensorrt");

                        assertEquals("KataGo TensorRT", result.engineName);
                        assertTrue(Files.isRegularFile(targetDir.resolve("katago.exe")));
                        assertTrue(Files.isRegularFile(targetDir.resolve("libz.dll")));
                        assertTrue(
                            Files.isRegularFile(
                                targetDir.resolve(
                                    KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_NAME)),
                            "The in-app install must preserve a CUDA HumanSL companion.");
                        assertEquals(
                            "nvidia-tensorrt",
                            Files.readString(targetDir.resolve("lizzieyzy-next-engine-backend.txt"))
                                .trim());
                        assertTrue(
                            Files.readString(
                                    targetDir.resolve("lizzieyzy-next-katago-engine-manifest.txt"))
                                .contains(
                                    "KataGo release: "
                                        + KataGoAssetCatalog.get().katagoReleaseTag()));
                        assertTrue(
                            Files.readString(
                                    targetDir.resolve("lizzieyzy-next-katago-engine-manifest.txt"))
                                .contains("HumanSL companion SHA-256:"));
                        List<EngineData> engines = Utils.getEngineData();
                        assertTrue(
                            engines.stream()
                                .anyMatch(
                                    engine ->
                                        "KataGo TensorRT".equals(engine.name)
                                            && engine.isDefault
                                            && engine.commands.contains(
                                                "windows-x64-nvidia-tensorrt")));
                        assertFalse(
                            Files.exists(
                                runtimeWorkDirectory
                                    .resolve("nvidia-runtime")
                                    .resolve("downloads")
                                    .resolve("katago-trt.zip")),
                            "Successful TensorRT installs should remove the completed installer"
                                + " archive.");
                      }));
        });
  }

  @Test
  void tensorRtInstallRejectsArchiveWhoseExecutableDiffersFromCatalog() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-executable-digest");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
          Path fixtureZip =
              createTensorRtFixtureZip(tempRoot.resolve("fixture").resolve("katago-trt.zip"));
          String wrongExecutableSha256 =
              "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

          withTensorRtFixtureProperties(
              fixtureZip.toUri().toString(),
              sha256(fixtureZip),
              Files.size(fixtureZip),
              wrongExecutableSha256,
              () ->
                  withConfig(
                      runtimeWorkDirectory,
                      () -> {
                        IOException failure =
                            assertThrows(
                                IOException.class,
                                () ->
                                    KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                        snapshot, null, new DownloadSession()));
                        assertTrue(failure.getMessage().contains("executable SHA-256"));
                        assertFalse(
                            Files.exists(
                                runtimeWorkDirectory.resolve(
                                    "engines/katago/windows-x64-nvidia-tensorrt")));
                      }));
        });
  }

  @Test
  void tensorRtInstallReusesExistingTargetPathProfile() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-profile-reuse");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
          Path fixtureZip =
              createTensorRtFixtureZip(tempRoot.resolve("fixture").resolve("katago-trt.zip"));

          withTensorRtFixtureProperties(
              fixtureZip.toUri().toString(),
              sha256(fixtureZip),
              Files.size(fixtureZip),
              () ->
                  withConfig(
                      runtimeWorkDirectory,
                      () -> {
                        KataGoRuntimeHelper.TensorRtInstallSpec spec =
                            KataGoRuntimeHelper.buildTensorRtInstallSpec(snapshot);
                        EngineData existing = new EngineData();
                        existing.name = "TensorRT managed missing";
                        existing.commands = spec.targetEnginePath + " gtp";
                        existing.isDefault = true;
                        Utils.saveEngineSettings(new ArrayList<>(List.of(existing)));
                        Lizzie.config.uiConfig.put("default-engine", 0);

                        SetupResult result =
                            KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                snapshot, null, new DownloadSession());

                        ArrayList<EngineData> engines = Utils.getEngineData();
                        assertEquals(0, result.engineIndex);
                        assertFalse(result.createdEngine);
                        assertEquals(1, engines.size());
                        assertEquals("KataGo TensorRT", engines.get(0).name);
                        assertTrue(
                            engines.get(0).commands.contains(spec.targetEnginePath.toString()));
                      }));
        });
  }

  @Test
  void tensorRtInstallEmitsSuccessfulStageDiagnostics() throws Exception {
    Path logDir = TestTempFolders.create("katago-tensorrt-success-logs");
    LoggingRuntime.initialize(
        new WorkDirectoryResolution(logDir, List.of()),
        new LoggingLimits(64, 32, 32, 32, 7, 1_000_000, 256_000));
    try {
      ListAppender<ILoggingEvent> events = attachDiagnostics();
      withOsName(
          WINDOWS_OS_NAME,
          () -> {
            Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-diag-success");
            Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
            SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
            Path fixtureZip =
                createTensorRtFixtureZip(tempRoot.resolve("fixture").resolve("katago-trt.zip"));
            withTensorRtFixtureProperties(
                fixtureZip.toUri().toString(),
                sha256(fixtureZip),
                Files.size(fixtureZip),
                () ->
                    withConfig(
                        runtimeWorkDirectory,
                        () -> {
                          SetupResult result =
                              KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                  snapshot, null, new DownloadSession());
                          assertEquals("KataGo TensorRT", result.engineName);
                        }));
          });
      String logs = formattedDiagnostics(events);
      assertTrue(logs.contains("operation=tensorrt-setup"), logs);
      assertTrue(logs.contains("stage=lock outcome=success"), logs);
      assertTrue(logs.contains("stage=download outcome=success"), logs);
      assertTrue(logs.contains("stage=verify outcome=success"), logs);
      assertTrue(logs.contains("stage=extract outcome=success"), logs);
      assertTrue(logs.contains("stage=install outcome=success"), logs);
      assertTrue(logs.contains("stage=apply-config outcome=success"), logs);
      assertTrue(logs.contains("stage=cache-cleanup outcome=success"), logs);
      assertFalse(logs.contains("outcome=failed"), logs);
      assertFalse(logs.contains("reason="), logs);
    } finally {
      LoggingRuntime.resetForTests();
    }
  }

  @Test
  void tensorRtInstallLockConflictStopsAtLockStage() throws Exception {
    Path logDir = TestTempFolders.create("katago-tensorrt-lock-logs");
    LoggingRuntime.initialize(
        new WorkDirectoryResolution(logDir, List.of()),
        new LoggingLimits(64, 32, 32, 32, 7, 1_000_000, 256_000));
    try {
      ListAppender<ILoggingEvent> events = attachDiagnostics();
      withOsName(
          WINDOWS_OS_NAME,
          () -> {
            Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-diag-lock");
            Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
            SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
            Path fixtureZip =
                createTensorRtFixtureZip(tempRoot.resolve("fixture").resolve("katago-trt.zip"));
            withTensorRtFixtureProperties(
                fixtureZip.toUri().toString(),
                sha256(fixtureZip),
                Files.size(fixtureZip),
                () ->
                    withConfig(
                        runtimeWorkDirectory,
                        () -> {
                          Path runtimeDir =
                              Files.createDirectories(
                                  runtimeWorkDirectory.resolve("nvidia-runtime"));
                          Path lockPath = runtimeDir.resolve("tensorrt-install.lock");
                          try (FileChannel lockChannel =
                                  FileChannel.open(
                                      lockPath,
                                      StandardOpenOption.CREATE,
                                      StandardOpenOption.WRITE);
                              FileLock ignored = lockChannel.lock()) {
                            assertThrows(
                                IOException.class,
                                () ->
                                    KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                        snapshot, null, new DownloadSession()));
                          }
                        }));
          });
      String logs = formattedDiagnostics(events);
      assertTrue(logs.contains("operation=tensorrt-setup"), logs);
      assertTrue(logs.contains("stage=lock outcome=failed"), logs);
      assertTrue(logs.contains("reason=file-locked"), logs);
      assertFalse(logs.contains("stage=download"), logs);
      assertFalse(logs.contains("stage=install outcome=success"), logs);
    } finally {
      LoggingRuntime.resetForTests();
    }
  }

  @Test
  void tensorRtInstallRecordsFailedStageWhenCancelledAfterDownload() throws Exception {
    Path logDir = TestTempFolders.create("katago-tensorrt-cancel-after-download-logs");
    LoggingRuntime.initialize(
        new WorkDirectoryResolution(logDir, List.of()),
        new LoggingLimits(64, 32, 32, 32, 7, 1_000_000, 256_000));
    try {
      ListAppender<ILoggingEvent> events = attachDiagnostics();
      withOsName(
          WINDOWS_OS_NAME,
          () -> {
            Path tempRoot =
                TestTempFolders.create("katago-helper-tensorrt-diag-cancel-after-download");
            Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
            SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
            Path fixtureZip =
                createTensorRtFixtureZip(tempRoot.resolve("fixture").resolve("katago-trt.zip"));
            long fixtureSize = Files.size(fixtureZip);
            DownloadSession session = new DownloadSession();
            AtomicBoolean cancelledAtDownloadEnd = new AtomicBoolean();
            withTensorRtFixtureProperties(
                fixtureZip.toUri().toString(),
                sha256(fixtureZip),
                fixtureSize,
                () ->
                    withConfig(
                        runtimeWorkDirectory,
                        () ->
                            assertThrows(
                                DownloadCancelledException.class,
                                () ->
                                    KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                        snapshot,
                                        (status, downloaded, total) -> {
                                          if (status != null
                                              && status.contains("KataGo TensorRT")
                                              && downloaded >= fixtureSize
                                              && cancelledAtDownloadEnd.compareAndSet(
                                                  false, true)) {
                                            session.cancel();
                                          }
                                        },
                                        session))));
          });
      String logs = formattedDiagnostics(events);
      assertTrue(logs.contains("operation=tensorrt-setup"), logs);
      assertTrue(logs.contains("stage=download outcome=success"), logs);
      assertTrue(logs.contains("outcome=failed"), logs);
      assertTrue(logs.contains("reason=cancelled"), logs);
      assertFalse(logs.contains("stage=install outcome=success"), logs);
    } finally {
      LoggingRuntime.resetForTests();
    }
  }

  @Test
  void tensorRtInstallRecordsFailedMoveWhenCachePromotionFails() throws Exception {
    Path logDir = TestTempFolders.create("katago-tensorrt-move-fail-logs");
    LoggingRuntime.initialize(
        new WorkDirectoryResolution(logDir, List.of()),
        new LoggingLimits(64, 32, 32, 32, 7, 1_000_000, 256_000));
    try {
      ListAppender<ILoggingEvent> events = attachDiagnostics();
      withOsName(
          WINDOWS_OS_NAME,
          () -> {
            Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-diag-move-fail");
            Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
            SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
            Path fixtureZip =
                createTensorRtFixtureZip(tempRoot.resolve("fixture").resolve("katago-trt.zip"));
            withTensorRtFixtureProperties(
                fixtureZip.toUri().toString(),
                sha256(fixtureZip),
                Files.size(fixtureZip),
                () ->
                    withConfig(
                        runtimeWorkDirectory,
                        () -> {
                          Path archiveDir =
                              Files.createDirectories(
                                  runtimeWorkDirectory
                                      .resolve("nvidia-runtime")
                                      .resolve("downloads")
                                      .resolve("katago-trt.zip"));
                          Files.writeString(archiveDir.resolve("blocker.txt"), "not-an-archive");
                          assertThrows(
                              IOException.class,
                              () ->
                                  KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                      snapshot, null, new DownloadSession()));
                        }));
          });
      String logs = formattedDiagnostics(events);
      assertTrue(logs.contains("operation=tensorrt-setup"), logs);
      assertTrue(logs.contains("stage=download outcome=success"), logs);
      assertTrue(logs.contains("stage=verify outcome=success"), logs);
      assertTrue(logs.contains("stage=move outcome=failed"), logs);
      assertFalse(logs.contains("stage=install outcome=success"), logs);
    } finally {
      LoggingRuntime.resetForTests();
    }
  }

  @Test
  void tensorRtInstallResumesInterruptedDownloadPartFile() throws Exception {
    Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-resume");
    Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
    SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
    Path fixtureZip =
        createTensorRtFixtureZip(tempRoot.resolve("fixture").resolve("katago-trt.zip"));
    byte[] fixtureBytes = Files.readAllBytes(fixtureZip);
    int firstChunkSize = Math.max(1, fixtureBytes.length / 2);

    try (ResumableFixtureServer server =
        ResumableFixtureServer.start(fixtureBytes, firstChunkSize)) {
      withOsName(
          WINDOWS_OS_NAME,
          () ->
              withTensorRtFixtureProperties(
                  server.url(),
                  sha256(fixtureZip),
                  fixtureBytes.length,
                  () ->
                      withConfig(
                          runtimeWorkDirectory,
                          () -> {
                            Path partialArchive =
                                runtimeWorkDirectory
                                    .resolve("nvidia-runtime")
                                    .resolve("downloads")
                                    .resolve("katago-trt.zip.part");
                            assertThrows(
                                IOException.class,
                                () ->
                                    KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                        snapshot, null, new DownloadSession()));
                            assertTrue(
                                Files.isRegularFile(partialArchive),
                                "Interrupted TensorRT downloads should keep the .part file.");
                            assertEquals(firstChunkSize, Files.size(partialArchive));

                            SetupResult result =
                                KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                    snapshot, null, new DownloadSession());

                            assertEquals("KataGo TensorRT", result.engineName);
                            assertEquals(
                                "bytes=" + firstChunkSize + "-",
                                server.lastRangeHeader(),
                                "The second attempt should resume from the partial byte count.");
                            assertFalse(
                                Files.exists(partialArchive),
                                "Successful resume should promote the .part file into the cache.");
                            assertFalse(
                                Files.exists(partialArchive.resolveSibling("katago-trt.zip")),
                                "Successful TensorRT installs should clean the completed archive"
                                    + " after setup.");
                          })));
    }
  }

  @Test
  void manualTensorRtCacheCleanupDeletesStaleArchivesAndParts() throws Exception {
    Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-cache-cleanup");
    Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

    withConfig(
        runtimeWorkDirectory,
        () -> {
          Path downloads =
              Files.createDirectories(
                  runtimeWorkDirectory.resolve("nvidia-runtime").resolve("downloads"));
          Path archive = Files.write(downloads.resolve("runtime.zip"), new byte[] {1, 2, 3});
          Path partial = Files.write(downloads.resolve("runtime.zip.part"), new byte[] {4, 5});

          assertEquals(5L, KataGoRuntimeHelper.tensorRtDownloadCacheBytes());
          long freedBytes = KataGoRuntimeHelper.cleanupTensorRtDownloadCache();

          assertEquals(5L, freedBytes);
          assertFalse(Files.exists(archive));
          assertFalse(Files.exists(partial));
          assertEquals(0L, KataGoRuntimeHelper.tensorRtDownloadCacheBytes());
        });
  }

  @Test
  void tensorRtInstallRefusesConcurrentInstallerBeforeMutatingProfile() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-lock");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
          Path fixtureZip =
              createTensorRtFixtureZip(tempRoot.resolve("fixture").resolve("katago-trt.zip"));

          withTensorRtFixtureProperties(
              fixtureZip.toUri().toString(),
              sha256(fixtureZip),
              Files.size(fixtureZip),
              () ->
                  withConfig(
                      runtimeWorkDirectory,
                      () -> {
                        Path runtimeDir =
                            Files.createDirectories(runtimeWorkDirectory.resolve("nvidia-runtime"));
                        Path lockPath = runtimeDir.resolve("tensorrt-install.lock");
                        try (FileChannel lockChannel =
                                FileChannel.open(
                                    lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                            FileLock ignored = lockChannel.lock()) {
                          IOException error =
                              assertThrows(
                                  IOException.class,
                                  () ->
                                      KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                          snapshot, null, new DownloadSession()));
                          String errorMessage = error.getMessage();

                          assertTrue(
                              errorMessage.contains("TensorRT")
                                  && (errorMessage.toLowerCase(Locale.ROOT).contains("running")
                                      || errorMessage.contains("运行")),
                              "Concurrent TensorRT installs should report one quiet running-task"
                                  + " message.");
                          assertFalse(
                              Utils.getEngineData().stream()
                                  .anyMatch(engine -> "KataGo TensorRT".equals(engine.name)));
                        }
                      }));
        });
  }

  @Test
  void applyInstalledTensorRtSwitchesProfileWithoutRedownloading() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-apply-installed");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);

          withConfig(
              runtimeWorkDirectory,
              () -> {
                Path targetDir =
                    runtimeWorkDirectory
                        .resolve("engines")
                        .resolve("katago")
                        .resolve("windows-x64-nvidia-tensorrt");
                Path runtimeDir = runtimeWorkDirectory.resolve("nvidia-runtime");
                touch(targetDir.resolve("katago.exe"));
                touch(targetDir.resolve("libz.dll"));
                touchRequiredCuda12_8Dlls(runtimeDir);
                touch(runtimeDir.resolve("nvinfer_10.dll"));
                touch(runtimeDir.resolve("nvonnxparser_10.dll"));
                touch(runtimeDir.resolve("nvinfer_plugin_10.dll"));
                Files.writeString(
                    targetDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
                writeCurrentTensorRtEngineManifest(targetDir);

                KataGoRuntimeHelper.NvidiaRuntimeStatus runtimeStatus =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(targetDir.resolve("katago.exe"), "");
                assertTrue(
                    runtimeStatus.ready,
                    "TensorRT runtime should be accepted when launch PATH dirs satisfy"
                        + " dependencies.");
                KataGoRuntimeHelper.TensorRtInstallStatus installStatus =
                    KataGoRuntimeHelper.inspectTensorRtInstall(snapshot);
                assertTrue(installStatus.installed);
                assertFalse(installStatus.active);
                assertTrue(
                    KataGoRuntimeHelper.canInstallTensorRt(snapshot),
                    "Installed but inactive TensorRT should leave the button actionable.");

                SetupResult result = KataGoRuntimeHelper.applyInstalledTensorRt(snapshot);

                assertEquals("KataGo TensorRT", result.engineName);
                assertEquals(
                    normalize(targetDir.resolve("katago.exe")),
                    normalize(result.snapshot.enginePath));
                KataGoRuntimeHelper.TensorRtInstallStatus activeStatus =
                    KataGoRuntimeHelper.inspectTensorRtInstall(result.snapshot);
                assertTrue(activeStatus.installed);
                assertTrue(activeStatus.active);
                assertFalse(
                    KataGoRuntimeHelper.canInstallTensorRt(result.snapshot),
                    "The TensorRT button should be disabled only after TensorRT is active.");
                KataGoRuntimeHelper.TensorRtInstallStatus refreshedStatus =
                    KataGoRuntimeHelper.inspectTensorRtInstall(snapshot);
                assertTrue(
                    refreshedStatus.active,
                    "TensorRT should stay active when the dialog refresh finds the original CUDA"
                        + " package first.");
                assertFalse(KataGoRuntimeHelper.canInstallTensorRt(snapshot));
                assertTrue(
                    Utils.getEngineData().stream()
                        .anyMatch(
                            engine ->
                                "KataGo TensorRT".equals(engine.name)
                                    && engine.isDefault
                                    && engine.commands.contains("windows-x64-nvidia-tensorrt")));
              });
        });
  }

  @Test
  void currentTensorRtInstallWithoutCompanionRepairsFromPinnedUnifiedCudaSource() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-companion-repair");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);

          withConfig(
              runtimeWorkDirectory,
              () -> {
                Path targetDir =
                    runtimeWorkDirectory
                        .resolve("engines")
                        .resolve("katago")
                        .resolve("windows-x64-nvidia-tensorrt");
                Path targetEngine = touch(targetDir.resolve("katago.exe"));
                Path runtimeDir = runtimeWorkDirectory.resolve("nvidia-runtime");
                touchRequiredCuda12_8Dlls(runtimeDir);
                touch(runtimeDir.resolve("nvinfer_10.dll"));
                touch(runtimeDir.resolve("nvonnxparser_10.dll"));
                touch(runtimeDir.resolve("nvinfer_plugin_10.dll"));
                Files.writeString(
                    targetDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
                writeCurrentTensorRtEngineManifestWithoutCompanion(targetDir);

                assertFalse(
                    KataGoRuntimeHelper.inspectTensorRtInstall(snapshot).installed,
                    "A current TensorRT binary without any usable HumanSL route is incomplete.");

                SetupResult result =
                    KataGoRuntimeHelper.downloadAndInstallTensorRt(
                        snapshot, null, new DownloadSession());

                Path repaired = targetDir.resolve(KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_NAME);
                assertTrue(Files.isRegularFile(repaired));
                assertEquals(EMPTY_FILE_SHA256, sha256(repaired));
                assertTrue(
                    Files.readString(targetDir.resolve("lizzieyzy-next-katago-engine-manifest.txt"))
                        .contains("HumanSL companion SHA-256: " + EMPTY_FILE_SHA256));
                assertEquals(normalize(targetEngine), normalize(result.snapshot.enginePath));
                assertTrue(KataGoRuntimeHelper.inspectTensorRtInstall(result.snapshot).active);
              });
        });
  }

  @Test
  void legacyCudnn8EngineRemainsAnExternalFallbackAndIsNeverCopiedIntoTensorRt() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-legacy-fallback");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createLegacyNvidiaSnapshot(tempRoot);
          Files.writeString(snapshot.enginePath, "legacy cuDNN 8 fixture");

          withConfig(
              runtimeWorkDirectory,
              () -> {
                Path targetDir =
                    runtimeWorkDirectory
                        .resolve("engines")
                        .resolve("katago")
                        .resolve("windows-x64-nvidia-tensorrt");
                touch(targetDir.resolve("katago.exe"));
                Path runtimeDir = runtimeWorkDirectory.resolve("nvidia-runtime");
                touchRequiredCuda12_8Dlls(runtimeDir);
                touch(runtimeDir.resolve("nvinfer_10.dll"));
                touch(runtimeDir.resolve("nvonnxparser_10.dll"));
                touch(runtimeDir.resolve("nvinfer_plugin_10.dll"));
                Files.writeString(
                    targetDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
                writeCurrentTensorRtEngineManifestWithoutCompanion(targetDir);
                Lizzie.config.leelazConfig.put(
                    "engine-settings-list",
                    new JSONArray()
                        .put(
                            new JSONObject()
                                .put(
                                    "command",
                                    '"' + snapshot.enginePath.toString() + '"' + " gtp")));

                SetupResult result =
                    KataGoRuntimeHelper.downloadAndInstallTensorRt(
                        snapshot, null, new DownloadSession());

                assertFalse(
                    Files.exists(
                        targetDir.resolve(KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_NAME)),
                    "A cuDNN 8 executable must never be copied as the TensorRT CUDA companion.");
                assertEquals(
                    normalize(snapshot.enginePath),
                    normalize(
                        KataGoRuntimeHelper.resolveHumanSlCudaCompanion(
                            result.snapshot.enginePath)));
                assertTrue(KataGoRuntimeHelper.inspectTensorRtInstall(result.snapshot).active);
              });
        });
  }

  @Test
  void unknownNvidia50ExecutableCannotBecomeTensorRtCompanion() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-unknown-companion");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
          Files.writeString(snapshot.enginePath, "unknown ABI fixture");

          withConfig(
              runtimeWorkDirectory,
              () -> {
                Path targetDir =
                    runtimeWorkDirectory
                        .resolve("engines")
                        .resolve("katago")
                        .resolve("windows-x64-nvidia-tensorrt");
                touch(targetDir.resolve("katago.exe"));
                Path runtimeDir = runtimeWorkDirectory.resolve("nvidia-runtime");
                touchRequiredCuda12_8Dlls(runtimeDir);
                touch(runtimeDir.resolve("nvinfer_10.dll"));
                touch(runtimeDir.resolve("nvonnxparser_10.dll"));
                touch(runtimeDir.resolve("nvinfer_plugin_10.dll"));
                Files.writeString(
                    targetDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
                writeCurrentTensorRtEngineManifestWithoutCompanion(targetDir);

                String companionUrlKey = "lizzie.tensorrt.companion.url";
                String previousCompanionUrl = System.getProperty(companionUrlKey);
                try {
                  System.setProperty(
                      companionUrlKey,
                      tempRoot.resolve("missing-trusted-companion.zip").toUri().toString());
                  IOException failure =
                      assertThrows(
                          IOException.class,
                          () ->
                              KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                  snapshot, null, new DownloadSession()));

                  assertFalse(failure.getMessage().trim().isEmpty());
                  assertFalse(
                      Files.exists(
                          targetDir.resolve(KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_NAME)));
                } finally {
                  restoreProperty(companionUrlKey, previousCompanionUrl);
                }
              });
        });
  }

  @Test
  void outdatedTensorRtEngineUpgradesWithoutRedownloadingRuntime() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-engine-upgrade");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
          Path targetDir =
              runtimeWorkDirectory
                  .resolve("engines")
                  .resolve("katago")
                  .resolve("windows-x64-nvidia-tensorrt");
          Path runtimeDir = Files.createDirectories(runtimeWorkDirectory.resolve("nvidia-runtime"));
          touch(targetDir.resolve("katago.exe"));
          Files.writeString(
              targetDir.resolve("lizzieyzy-next-katago-engine-manifest.txt"),
              "KataGo release: v1.17.1\n"
                  + "Asset SHA-256: "
                  + "b5de0178194cf728c12994cf0ace8a105597e864e0d42d7c6b4e0a1e9ea7a943\n");
          Files.writeString(
              targetDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
          touchRequiredCuda12_8Dlls(runtimeDir);
          touch(runtimeDir.resolve("nvinfer_10.dll"));
          touch(runtimeDir.resolve("nvonnxparser_10.dll"));
          touch(runtimeDir.resolve("nvinfer_plugin_10.dll"));
          Path runtimeSentinel = touch(runtimeDir.resolve("existing-runtime-sentinel.txt"));
          Path fixtureZip =
              createTensorRtFixtureZip(tempRoot.resolve("fixture").resolve("katago-trt.zip"));
          AtomicReference<Long> lastTotalBytes = new AtomicReference<Long>(-1L);

          withTensorRtFixtureProperties(
              fixtureZip.toUri().toString(),
              sha256(fixtureZip),
              Files.size(fixtureZip),
              () ->
                  withConfig(
                      runtimeWorkDirectory,
                      () -> {
                        KataGoRuntimeHelper.TensorRtInstallStatus before =
                            KataGoRuntimeHelper.inspectTensorRtInstall(snapshot);

                        assertTrue(before.downloaded);
                        assertFalse(before.installed);
                        assertEquals(Files.size(fixtureZip), before.downloadBytes);
                        assertThrows(
                            IOException.class,
                            () -> KataGoRuntimeHelper.applyInstalledTensorRt(snapshot));

                        SetupResult result =
                            KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                snapshot,
                                (status, downloaded, total) -> lastTotalBytes.set(total),
                                new DownloadSession());

                        assertEquals("KataGo TensorRT", result.engineName);
                        assertEquals(Files.size(fixtureZip), lastTotalBytes.get());
                        assertTrue(Files.isRegularFile(runtimeSentinel));
                        assertTrue(
                            Files.readString(
                                    targetDir.resolve("lizzieyzy-next-katago-engine-manifest.txt"))
                                .contains(
                                    "KataGo release: "
                                        + KataGoAssetCatalog.get().katagoReleaseTag()));
                        assertTrue(
                            KataGoRuntimeHelper.inspectTensorRtInstall(result.snapshot).active);
                      }));
        });
  }

  @Test
  void tensorRtStatusSeparatesDownloadedFromConfigured() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-status");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);

          withConfig(
              runtimeWorkDirectory,
              () -> {
                Path targetDir =
                    runtimeWorkDirectory
                        .resolve("engines")
                        .resolve("katago")
                        .resolve("windows-x64-nvidia-tensorrt");
                touch(targetDir.resolve("katago.exe"));
                touch(targetDir.resolve("libz.dll"));
                Files.writeString(
                    targetDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
                writeCurrentTensorRtEngineManifest(targetDir);

                KataGoRuntimeHelper.TensorRtInstallStatus status =
                    KataGoRuntimeHelper.inspectTensorRtInstall(snapshot);

                assertTrue(status.downloaded);
                assertFalse(status.installed, "Missing TensorRT runtime should not be ready.");
                assertFalse(status.active);
                assertTrue(KataGoRuntimeHelper.canInstallTensorRt(snapshot));
              });
        });
  }

  @Test
  void oldTensorRtInstallWithoutNvrtcRequiresRuntimeMigration() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-missing-nvrtc");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);

          withConfig(
              runtimeWorkDirectory,
              () -> {
                Path targetDir =
                    runtimeWorkDirectory
                        .resolve("engines")
                        .resolve("katago")
                        .resolve("windows-x64-nvidia-tensorrt");
                Path runtimeDir =
                    Files.createDirectories(runtimeWorkDirectory.resolve("nvidia-runtime"));
                touch(targetDir.resolve("katago.exe"));
                Files.writeString(
                    targetDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
                writeCurrentTensorRtEngineManifest(targetDir);
                touchCuda12CoreWithoutNvrtc(runtimeDir);
                touch(runtimeDir.resolve("cudnn64_9.dll"));
                touch(runtimeDir.resolve("nvinfer_10.dll"));
                touch(runtimeDir.resolve("nvonnxparser_10.dll"));
                touch(runtimeDir.resolve("nvinfer_plugin_10.dll"));
                touch(runtimeDir.resolve("z.dll"));
                Files.writeString(
                    runtimeDir.resolve("manifest.txt"),
                    "CUDA NVRTC: 12.8.61\nfixture\nSHA-256: "
                        + KataGoRuntimeHelper.CUDA_12_8_NVRTC_SHA256
                        + "\n");

                KataGoRuntimeHelper.NvidiaRuntimeStatus runtimeStatus =
                    KataGoRuntimeHelper.inspectNvidiaRuntime(targetDir.resolve("katago.exe"), "");
                KataGoRuntimeHelper.TensorRtInstallStatus installStatus =
                    KataGoRuntimeHelper.inspectTensorRtInstall(snapshot);

                assertFalse(runtimeStatus.ready);
                assertTrue(runtimeStatus.missingDlls.contains("nvrtc64_120_0.dll"));
                assertTrue(runtimeStatus.missingDlls.contains("nvrtc-builtins64_128.dll"));
                assertTrue(installStatus.downloaded);
                assertFalse(installStatus.installed);
                assertTrue(KataGoRuntimeHelper.canInstallTensorRt(snapshot));
              });
        });
  }

  @Test
  void tensorRtSplitPackageAppRootIsDetectedAsDownloadedAndActive() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-split-active");
          Path appRoot = Files.createDirectories(tempRoot.resolve("app"));
          Path workingDir = Files.createDirectories(appRoot.resolve("user-data"));
          Path runtimeWorkDirectory = Files.createDirectories(workingDir.resolve("runtime"));
          Path targetDir =
              appRoot.resolve("engines").resolve("katago").resolve("windows-x64-nvidia-tensorrt");
          Path enginePath = touch(targetDir.resolve("katago.exe"));
          touchRequiredCuda12_8Dlls(targetDir);
          touch(targetDir.resolve("nvinfer_10.dll"));
          touch(targetDir.resolve("nvonnxparser_10.dll"));
          touch(targetDir.resolve("nvinfer_plugin_10.dll"));
          Files.writeString(
              targetDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
          writeCurrentTensorRtEngineManifest(targetDir);
          Path configDir =
              Files.createDirectories(
                  appRoot.resolve("engines").resolve("katago").resolve("configs"));
          Path gtpConfigPath = touch(configDir.resolve("gtp.cfg"));
          Path analysisConfigPath = touch(configDir.resolve("analysis.cfg"));
          Path weightPath = touch(appRoot.resolve("weights").resolve("default.bin.gz"));
          SetupSnapshot snapshot =
              setupSnapshot(
                  workingDir, appRoot, enginePath, gtpConfigPath, analysisConfigPath, weightPath);

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.TensorRtInstallStatus status =
                    KataGoRuntimeHelper.inspectTensorRtInstall(snapshot);

                assertTrue(
                    status.downloaded, "Preinstalled TensorRT package should be downloaded.");
                assertTrue(status.installed, "Preinstalled TensorRT package should be ready.");
                assertTrue(
                    status.active, "Running from the TensorRT split package should be active.");
                assertEquals(normalize(enginePath), normalize(status.enginePath));
                assertFalse(KataGoRuntimeHelper.canInstallTensorRt(snapshot));
              });
        });
  }

  @Test
  void tensorRtSplitPackageAppRootCanBeEnabledFromCudaSnapshot() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-split-enable");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
          Path targetDir =
              snapshot
                  .appRoot
                  .resolve("engines")
                  .resolve("katago")
                  .resolve("windows-x64-nvidia-tensorrt");
          Path tensorRtEnginePath = touch(targetDir.resolve("katago.exe"));
          touchRequiredCuda12_8Dlls(targetDir);
          touch(targetDir.resolve("nvinfer_10.dll"));
          touch(targetDir.resolve("nvonnxparser_10.dll"));
          touch(targetDir.resolve("nvinfer_plugin_10.dll"));
          Files.writeString(
              targetDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
          writeCurrentTensorRtEngineManifest(targetDir);

          withConfig(
              runtimeWorkDirectory,
              () -> {
                KataGoRuntimeHelper.TensorRtInstallStatus status =
                    KataGoRuntimeHelper.inspectTensorRtInstall(snapshot);

                assertTrue(status.downloaded);
                assertTrue(status.installed);
                assertFalse(status.active);
                assertTrue(KataGoRuntimeHelper.canInstallTensorRt(snapshot));

                SetupResult result = KataGoRuntimeHelper.applyInstalledTensorRt(snapshot);

                assertEquals("KataGo TensorRT", result.engineName);
                assertEquals(normalize(tensorRtEnginePath), normalize(result.snapshot.enginePath));
                KataGoRuntimeHelper.TensorRtInstallStatus activeStatus =
                    KataGoRuntimeHelper.inspectTensorRtInstall(result.snapshot);
                assertTrue(activeStatus.downloaded);
                assertTrue(activeStatus.installed);
                assertTrue(activeStatus.active);
              });
        });
  }

  @Test
  void switchBackToCudaKeepsTensorRtDownloadedButNotConfigured() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-back-to-cuda");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);

          withConfig(
              runtimeWorkDirectory,
              () -> {
                Path targetDir =
                    runtimeWorkDirectory
                        .resolve("engines")
                        .resolve("katago")
                        .resolve("windows-x64-nvidia-tensorrt");
                Path runtimeDir = runtimeWorkDirectory.resolve("nvidia-runtime");
                touch(targetDir.resolve("katago.exe"));
                touch(targetDir.resolve("libz.dll"));
                touchRequiredCuda12_8Dlls(runtimeDir);
                touch(runtimeDir.resolve("nvinfer_10.dll"));
                touch(runtimeDir.resolve("nvonnxparser_10.dll"));
                touch(runtimeDir.resolve("nvinfer_plugin_10.dll"));
                Files.writeString(
                    targetDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
                writeCurrentTensorRtEngineManifest(targetDir);

                SetupResult tensorRtResult = KataGoRuntimeHelper.applyInstalledTensorRt(snapshot);
                assertEquals("KataGo TensorRT", tensorRtResult.engineName);
                assertTrue(KataGoRuntimeHelper.canSwitchBackToCuda(snapshot));

                SetupResult cudaResult =
                    applyBundledCudaWithSupportedDriver(
                        snapshot.withEnginePath(tensorRtResult.snapshot.enginePath));

                assertEquals("KataGo Auto Setup", cudaResult.engineName);
                assertEquals(
                    normalize(snapshot.enginePath), normalize(cudaResult.snapshot.enginePath));
                KataGoRuntimeHelper.TensorRtInstallStatus status =
                    KataGoRuntimeHelper.inspectTensorRtInstall(snapshot);
                assertTrue(status.downloaded);
                assertTrue(status.installed);
                assertFalse(status.active);
                assertFalse(KataGoRuntimeHelper.canSwitchBackToCuda(snapshot));
                assertTrue(
                    Utils.getEngineData().stream()
                        .anyMatch(
                            engine ->
                                "KataGo Auto Setup".equals(engine.name)
                                    && engine.isDefault
                                    && engine.commands.contains("windows-x64-nvidia")));
              });
        });
  }

  @ParameterizedTest
  @CsvSource({"false,false", "true,false", "false,true"})
  void cudaReturnUsesInstalledVariantWithoutOverwritingTheOtherProfile(
      boolean cuda13, boolean bothInstalled) throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path root = TestTempFolders.create("katago-cuda-return-profiles");
          SetupSnapshot tensorRt = createStandaloneTensorRtSnapshot(root);
          Path engines = tensorRt.enginePath.getParent().getParent();
          Path cuda =
              touch(
                  engines
                      .resolve(cuda13 ? "windows-x64-nvidia-cuda13" : "windows-x64-nvidia")
                      .resolve("katago.exe"));
          if (cuda13) touchRequiredCuda13_2Dlls(cuda.getParent());
          else touchRequiredCuda12_8Dlls(cuda.getParent());
          Path other =
              engines
                  .resolve(cuda13 ? "windows-x64-nvidia" : "windows-x64-nvidia-cuda13")
                  .resolve("katago.exe");
          if (bothInstalled) {
            touch(other);
            touchRequiredCuda13_2Dlls(other.getParent());
          }
          withConfig(
              Files.createDirectories(root.resolve("runtime-root")),
              () -> {
                // Retain a separately configured variant, even when its files are currently absent.
                EngineData otherProfile = new EngineData();
                otherProfile.name = "Other CUDA profile";
                otherProfile.commands = "\"" + other + "\" gtp -model other-model.bin.gz";
                BundledKataGoProfile.claim(otherProfile);
                Utils.saveEngineSettings(new ArrayList<>(List.of(otherProfile)));
                String otherCommand = Utils.getEngineData().get(0).commands;
                String otherType = Utils.getEngineData().get(0).managedProfileType;
                KataGoRuntimeHelper.applyInstalledTensorRt(tensorRt);
                String driverKey = "lizzie.opencl.nvidiaDriverVersion";
                String previousDriver = System.getProperty(driverKey);
                try {
                  System.setProperty(driverKey, "610.74");
                  if (cuda13) {
                    // Fixture for a previously completed inference check of the command the
                    // switch checks, with its override groups; no GPU inference is simulated.
                    CudaKernelOptions.Choice choice = CudaKernelOptions.Choice.current();
                    List<String> checked =
                        KataGoRuntimeHelper.buildBenchmarkCommand(
                            KataGoRuntimeHelper.withBundledCudaEngine(tensorRt), choice);
                    KataGoRuntimeHelper.rememberCudaCompatibilityProbe(
                        KataGoRuntimeHelper.cudaCompatibilityProbeMarker(cuda),
                        KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(
                            cuda,
                            KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(
                                cuda, checked, choice),
                            "610.74"));
                  }
                  SetupResult result = KataGoRuntimeHelper.applyBundledCudaProfile(tensorRt);
                  assertEquals(cuda, result.snapshot.enginePath);
                  assertEquals(tensorRt.activeWeightPath, result.snapshot.activeWeightPath);
                  assertEquals(otherCommand, Utils.getEngineData().get(0).commands);
                  assertEquals(otherType, Utils.getEngineData().get(0).managedProfileType);
                  EngineData selected = Utils.getEngineData().get(result.engineIndex);
                  assertTrue(selected.isDefault);
                  assertEquals(cuda13, BundledKataGoProfile.isManagedCuda13(selected));
                  assertFalse(KataGoRuntimeHelper.inspectTensorRtInstall(result.snapshot).active);
                  // An already selected CUDA snapshot must not switch variants on the next
                  // application.
                  assertEquals(
                      cuda, KataGoRuntimeHelper.withBundledCudaEngine(result.snapshot).enginePath);
                } finally {
                  restoreProperty(driverKey, previousDriver);
                }
              });
        });
  }

  @Test
  void cancelledCudaReturnPreservesProfiles() throws Exception {
    Path root = TestTempFolders.create("katago-cuda-return-cancelled");
    withConfig(
        root,
        () -> {
          String before = Lizzie.config.leelazConfig.toString();
          DownloadSession session = new DownloadSession();
          session.cancel();
          assertThrows(
              DownloadCancelledException.class,
              () -> KataGoRuntimeHelper.applyBundledCudaProfile(null, session));
          assertEquals(before, Lizzie.config.leelazConfig.toString());
        });
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void uncachedCuda13ProbeCancellationStopsProcessWithoutSavingProfile(boolean interrupt)
      throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(
        Files.isExecutable(Path.of("/bin/sh")),
        "The synthetic executable uses a POSIX shell; it does not require a GPU.");
    // Initialize native process support with the real host OS before simulating the Windows bundle.
    assertEquals(0, new ProcessBuilder("/bin/true").start().waitFor());
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path root = TestTempFolders.create("katago-cuda-return-live-probe");
          SetupSnapshot tensorRt = createStandaloneTensorRtSnapshot(root);
          Path cuda =
              touch(
                  tensorRt.appRoot.resolve("engines/katago/windows-x64-nvidia-cuda13/katago.exe"));
          touchRequiredCuda13_2Dlls(cuda.getParent());
          Path started = root.resolve("probe.pid");
          Path release = root.resolve("probe.release");
          Files.writeString(
              cuda,
              "#!/bin/sh\nprintf '%s' \"$$\" > '"
                  + started
                  + "'\n"
                  + (interrupt
                      ? "exec /bin/sleep 30\n"
                      : "i=0; while [ ! -f '"
                          + release
                          + "' ] && [ $i -lt 500 ]; do /bin/sleep 0.01; i=$((i+1)); done\n"
                          + "printf '%s\\n"
                          + "' 'numSearchThreads = 1: 1 / 1 positions, visits/s = 10.0 nnEvals/s ="
                          + " 10.0 nnBatches/s = 10.0 avgBatchSize = 1.0 (1.0 secs)'\n"));
          assertTrue(cuda.toFile().setExecutable(true));
          withConfig(
              Files.createDirectories(root.resolve("runtime-root")),
              () -> {
                KataGoRuntimeHelper.applyInstalledTensorRt(tensorRt);
                String uiBefore = Lizzie.config.uiConfig.toString();
                String enginesBefore = Lizzie.config.leelazConfig.toString();
                DownloadSession session = new DownloadSession();
                AtomicReference<Throwable> outcome = new AtomicReference<>();
                String driverKey = "lizzie.opencl.nvidiaDriverVersion";
                String previousDriver = System.getProperty(driverKey);
                Thread worker =
                    new Thread(
                        () -> {
                          try {
                            KataGoRuntimeHelper.applyBundledCudaProfile(tensorRt, session);
                          } catch (Throwable error) {
                            outcome.set(error);
                          }
                        });
                try {
                  System.setProperty(driverKey, "610.74");
                  assertFalse(Files.exists(KataGoRuntimeHelper.cudaCompatibilityProbeMarker(cuda)));
                  worker.start();
                  long deadline =
                      System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                  while ((!Files.isRegularFile(started) || Files.size(started) == 0)
                      && worker.isAlive()
                      && System.nanoTime() < deadline) Thread.sleep(10);
                  assertTrue(
                      Files.isRegularFile(started),
                      "uncached CUDA 13 must actually launch inference: " + outcome.get());
                  ProcessHandle process =
                      ProcessHandle.of(Long.parseLong(Files.readString(started))).orElseThrow();
                  session.cancel();
                  if (interrupt) worker.interrupt();
                  else Files.writeString(release, "complete inference after cancellation");
                  worker.join(5000);
                  assertFalse(worker.isAlive());
                  assertTrue(
                      outcome.get() instanceof java.io.InterruptedIOException,
                      String.valueOf(outcome.get()));
                  process.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS);
                  assertFalse(process.isAlive());
                  assertEquals(
                      !interrupt,
                      Files.exists(KataGoRuntimeHelper.cudaCompatibilityProbeMarker(cuda)),
                      "completed inference may be cached, but must not save a cancelled profile");
                  assertEquals(uiBefore, Lizzie.config.uiConfig.toString());
                  assertEquals(enginesBefore, Lizzie.config.leelazConfig.toString());
                } finally {
                  session.cancel();
                  worker.interrupt();
                  worker.join(5000);
                  restoreProperty(driverKey, previousDriver);
                }
              });
        });
  }

  @Test
  void cuda13ReturnRejectsOldDriverBeforeChangingProfiles() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path root = TestTempFolders.create("katago-cuda-return-driver");
          SetupSnapshot tensorRt = createStandaloneTensorRtSnapshot(root);
          Path cuda =
              touch(
                  tensorRt.appRoot.resolve("engines/katago/windows-x64-nvidia-cuda13/katago.exe"));
          touchRequiredCuda13_2Dlls(cuda.getParent());
          withConfig(
              Files.createDirectories(root.resolve("runtime-root")),
              () -> {
                KataGoRuntimeHelper.applyInstalledTensorRt(tensorRt);
                String uiBefore = Lizzie.config.uiConfig.toString();
                String enginesBefore = Lizzie.config.leelazConfig.toString();
                assertThrows(
                    IOException.class, () -> applyBundledCudaWithSupportedDriver(tensorRt));
                assertEquals(uiBefore, Lizzie.config.uiConfig.toString());
                assertEquals(enginesBefore, Lizzie.config.leelazConfig.toString());
              });
        });
  }

  @Test
  void standaloneTensorRtPackageSwitchesBackUsingItsVerifiedCudaCompanion() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path root = TestTempFolders.create("katago-standalone-trt-cuda-fallback");
          SetupSnapshot snapshot = createStandaloneTensorRtSnapshot(root);
          Path companion =
              snapshot.enginePath.resolveSibling(KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_NAME);

          withConfig(
              Files.createDirectories(root.resolve("runtime-root")),
              () -> {
                KataGoRuntimeHelper.applyInstalledTensorRt(snapshot);
                assertTrue(KataGoRuntimeHelper.canSwitchBackToCuda(snapshot));

                SetupResult result = applyBundledCudaWithSupportedDriver(snapshot);

                assertEquals(companion, result.snapshot.enginePath);
                assertFalse(KataGoRuntimeHelper.inspectTensorRtInstall(result.snapshot).active);
                assertTrue(
                    Utils.getEngineData().stream()
                        .anyMatch(
                            engine ->
                                engine.isDefault
                                    && companion.equals(
                                        KataGoRuntimeHelper.resolveCommandExecutable(
                                            Utils.splitCommand(engine.commands)))));
                KataGoRuntimeHelper.TensorRtInstallStatus installed =
                    KataGoRuntimeHelper.inspectTensorRtInstall(result.snapshot);
                assertTrue(installed.activatable, "switching to CUDA keeps TensorRT installed");
                SetupResult enabled = KataGoRuntimeHelper.applyInstalledTensorRt(result.snapshot);
                assertEquals(snapshot.enginePath, enabled.snapshot.enginePath);
                assertTrue(KataGoRuntimeHelper.inspectTensorRtInstall(enabled.snapshot).active);
              });
        });
  }

  @Test
  void standaloneTensorRtFallbackRejectsAnUnverifiedCompanionAndNeverSelectsTensorRt()
      throws Exception {
    Path root = TestTempFolders.create("katago-standalone-trt-invalid-companion");
    SetupSnapshot snapshot = createStandaloneTensorRtSnapshot(root);
    Path engineDir = snapshot.enginePath.getParent();
    Path companion = engineDir.resolve(KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_NAME);
    Files.writeString(companion, "untrusted executable");
    assertThrows(IOException.class, () -> KataGoRuntimeHelper.withBundledCudaEngine(snapshot));

    Files.write(companion, new byte[0]);
    writeCurrentTensorRtEngineManifestWithoutCompanion(engineDir);
    assertThrows(IOException.class, () -> KataGoRuntimeHelper.withBundledCudaEngine(snapshot));

    writeCurrentTensorRtEngineManifest(engineDir);
    Files.writeString(snapshot.enginePath, "untrusted TensorRT executable");
    assertThrows(IOException.class, () -> KataGoRuntimeHelper.withBundledCudaEngine(snapshot));
  }

  private static SetupSnapshot createStandaloneTensorRtSnapshot(Path root) throws Exception {
    SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(root);
    Path engineDir = snapshot.enginePath.getParent().resolveSibling("windows-x64");
    Files.move(snapshot.enginePath.getParent(), engineDir);
    Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia-tensorrt\n");
    touchRequiredCuda12_8Dlls(engineDir);
    touch(engineDir.resolve("nvinfer_10.dll"));
    touch(engineDir.resolve("nvonnxparser_10.dll"));
    touch(engineDir.resolve("nvinfer_plugin_10.dll"));
    writeCurrentTensorRtEngineManifest(engineDir);
    return snapshot.withEnginePath(engineDir.resolve("katago.exe"));
  }

  private static SetupResult applyBundledCudaWithSupportedDriver(SetupSnapshot snapshot)
      throws Exception {
    String previousDriver = System.getProperty("lizzie.opencl.nvidiaDriverVersion");
    try {
      System.setProperty("lizzie.opencl.nvidiaDriverVersion", "570.65");
      return KataGoRuntimeHelper.applyBundledCudaProfile(snapshot);
    } finally {
      restoreProperty("lizzie.opencl.nvidiaDriverVersion", previousDriver);
    }
  }

  @Test
  void cancelledTensorRtInstallLeavesEngineProfileUnchanged() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-tensorrt-cancel");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createUnifiedNvidiaSnapshot(tempRoot);
          DownloadSession session = new DownloadSession();
          session.cancel();

          withTensorRtFixtureProperties(
              "http://127.0.0.1:9/never.zip",
              "",
              1L,
              () ->
                  withConfig(
                      runtimeWorkDirectory,
                      () -> {
                        assertThrows(
                            DownloadCancelledException.class,
                            () ->
                                KataGoRuntimeHelper.downloadAndInstallTensorRt(
                                    snapshot, null, session));
                        assertFalse(
                            Files.exists(
                                runtimeWorkDirectory
                                    .resolve("engines")
                                    .resolve("katago")
                                    .resolve("windows-x64-nvidia-tensorrt")));
                        assertFalse(
                            Utils.getEngineData().stream()
                                .anyMatch(engine -> "KataGo TensorRT".equals(engine.name)));
                      }));
        });
  }

  @Test
  void smartOptimizeUsesBoundedOfficialBenchmarkArguments() throws Exception {
    Path tempRoot = TestTempFolders.create("katago-helper-benchmark-command");
    Path enginePath = touch(tempRoot.resolve("external-engine").resolve("katago"));
    Path gtpConfigPath = touch(tempRoot.resolve("configs").resolve("gtp.cfg"));
    Path analysisConfigPath = touch(tempRoot.resolve("configs").resolve("analysis.cfg"));
    Path weightPath = touch(tempRoot.resolve("weights").resolve("default.bin.gz"));
    Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
    SetupSnapshot snapshot =
        setupSnapshot(
            tempRoot, tempRoot, enginePath, gtpConfigPath, analysisConfigPath, weightPath);

    withConfig(
        runtimeWorkDirectory,
        () -> {
          Lizzie.config.maxGameThinkingTimeSeconds = 12;
          List<String> command = KataGoRuntimeHelper.buildBenchmarkCommand(snapshot);

          assertEquals(normalize(enginePath).toString(), command.get(0));
          assertEquals("benchmark", command.get(1));
          assertTrue(command.contains("-s"), "Smart Optimize should keep KataGo official tuning.");
          assertOptionValue(command, "-n", "6");
          assertOptionValue(command, "-v", "800");
          assertOptionValue(command, "-time", "12");
        });
  }

  @Test
  void bundledLaunchCommandAddsHomeDataDirAndPvLengthOverride() throws Exception {
    Path tempRoot = TestTempFolders.create("katago-helper-bundled-command");
    Path enginePath =
        touch(
            tempRoot
                .resolve("engines")
                .resolve("katago")
                .resolve("windows-x64")
                .resolve("katago.exe"));
    Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

    withConfig(
        runtimeWorkDirectory,
        () -> {
          Lizzie.config.limitBranchLength = 32;
          List<String> command =
              KataGoRuntimeHelper.prepareBundledLaunchCommand(
                  Arrays.asList(enginePath.toString(), "gtp", "-config", "gtp.cfg"), enginePath);

          assertTrue(command.contains("-override-config"));
          String overrides = command.get(command.indexOf("-override-config") + 1);
          assertTrue(overrides.contains("homeDataDir="));
          assertTrue(overrides.contains("analysisPVLen=32"));
        });
  }

  @ParameterizedTest
  @CsvSource({
    "-3, 100, 0",
    "0, 100, 0",
    "1, 100, 1",
    "100, 100, 100",
    "101, 100, 100",
    "1500, 100, 100",
    "101, 1000, 101",
    "1000, 1000, 1000",
    "1001, 1000, 1000"
  })
  void pvLengthOverrideStaysInsideTheEngineRange(int limitBranchLength, int maxPvLen, int expected)
      throws Exception {
    withConfig(
        TestTempFolders.create("katago-helper-pvlen-range"),
        () -> {
          Lizzie.config.limitBranchLength = limitBranchLength;

          assertEquals(expected, KataGoRuntimeHelper.resolveAnalysisPvLenOverride(maxPvLen));
        });
  }

  @Test
  void analysisEngineCommandCapsPvLengthAndKeepsTheSetting() throws Exception {
    withConfig(
        TestTempFolders.create("katago-helper-pvlen-analysis-cap"),
        () -> {
          Lizzie.config.limitBranchLength = 150;
          String command =
              KataGoRuntimeHelper.optimizeAnalysisEngineCommand(
                  "katago analysis -model model.bin.gz -config analysis.cfg", 100, false);

          assertEquals(
              "100",
              KataGoCommandSpec.parse(Utils.splitCommand(command))
                  .overrideValue("analysisPVLen")
                  .orElse(null));
          assertEquals(150, Lizzie.config.limitBranchLength);
        });
  }

  @ParameterizedTest
  @CsvSource({
    "MAIN_GTP, gtp, 150, 150",
    "MAIN_GTP, gtp, 1500, 1000",
    "ANALYSIS, analysis, 150, 100",
    "HUMAN_SL, analysis, 150, 100"
  })
  void bundledLaunchCapsPvLengthForTheEngineMode(
      KataGoRuntimeHelper.LaunchPurpose purpose,
      String subcommand,
      int limitBranchLength,
      String expected)
      throws Exception {
    Path tempRoot = TestTempFolders.create("katago-helper-bundled-pvlen");
    Path enginePath =
        touch(
            tempRoot
                .resolve("engines")
                .resolve("katago")
                .resolve("windows-x64")
                .resolve("katago.exe"));
    Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));

    withConfig(
        runtimeWorkDirectory,
        () -> {
          Lizzie.config.limitBranchLength = limitBranchLength;
          List<String> command =
              KataGoRuntimeHelper.prepareBundledLaunchCommand(
                  Arrays.asList(enginePath.toString(), subcommand, "-config", subcommand + ".cfg"),
                  enginePath,
                  purpose);

          assertEquals(
              expected,
              KataGoCommandSpec.parse(command).overrideValue("analysisPVLen").orElse(null));
        });
  }

  // KataGo applies -override-config groups in turn, so a later group decides homeDataDir.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void savedBenchmarkProtectsTheOpenClCacheDirectoryKataGoUses(
      boolean laterGroup, @TempDir Path root) throws Exception {
    Path engine = createOpenClEngine(root);
    String privateName = "private-benchmark-cache";
    Path cache = root.resolve(privateName);
    Files.createDirectories(cache.resolve("opencltuning"));
    // KG-next's own home directory, which KataGo does not use while the command names another.
    Path defaultTuning = Files.createDirectories(root.resolve("katago-home/opencltuning"));
    String homeDataDir = "-override-config \"homeDataDir=" + cache + "\"";
    String command = "\"" + engine + "\" gtp -config gtp.cfg -model model.bin "
        + (laterGroup ? "-override-config nnMaxBatchSize=8 " : "") + homeDataDir;
    EngineData entry = new EngineData();
    entry.commands = "encryption||" + Utils.doEncrypt2(command);
    withConfig(root, () -> {
      SetupSnapshot snapshot = KataGoAutoSetupHelper.inspectSavedEngine(entry);
      PrintStream previous = System.err;
      String driver = System.getProperty("lizzie.opencl.nvidiaDriverVersion");
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      AtomicReference<List<String>> benchmark = new AtomicReference<>();
      try (PrintStream captured = new PrintStream(output, true, StandardCharsets.UTF_8)) {
        System.setErr(captured);
        System.setProperty("lizzie.opencl.nvidiaDriverVersion", "none");
        withOsName(
            WINDOWS_OS_NAME,
            () -> benchmark.set(KataGoRuntimeHelper.buildBenchmarkCommand(snapshot)));
      } finally {
        System.setErr(previous);
        restoreProperty("lizzie.opencl.nvidiaDriverVersion", driver);
      }
      assertEquals(
          normalize(cache),
          normalize(
              Path.of(
                  KataGoCommandSpec.parse(benchmark.get())
                      .overrideValue("homeDataDir")
                      .orElseThrow())));
      assertTrue(Files.isDirectory(cache.resolve("opencltuning-legacy")));
      assertTrue(Files.isDirectory(defaultTuning));
      String diagnostic = output.toString(StandardCharsets.UTF_8);
      assertTrue(diagnostic.contains("Moved legacy KataGo OpenCL tuning cache"), diagnostic);
      assertFalse(diagnostic.contains(privateName), diagnostic);
    });
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void rememberedOpenClFp32RecoveryOutranksTheSavedCommandsFp16Override(
      boolean laterGroup, @TempDir Path root) throws Exception {
    Path engine = createOpenClEngine(root);
    Path model = touch(root.resolve("weights/current.bin.gz"));
    String command = "\"" + engine + "\" gtp -config gtp.cfg -model \"" + model + "\" "
        + (laterGroup ? "-override-config nnMaxBatchSize=8 " : "")
        + "-override-config openclUseFP16=true";
    EngineData entry = new EngineData();
    entry.commands = "encryption||" + Utils.doEncrypt2(command);
    String driver = System.getProperty("lizzie.opencl.nvidiaDriverVersion");
    try {
      System.setProperty("lizzie.opencl.nvidiaDriverVersion", "566.36");
      withOsName(
          WINDOWS_OS_NAME,
          () ->
              withConfig(
                  root,
                  () -> {
                    // This driver, engine and model once failed natively on FP16.
                    assertTrue(
                        KataGoRuntimeHelper.rememberOpenClFp32Compatibility(
                            List.of(engine.toString(), "gtp", "-model", model.toString()),
                            engine,
                            EngineCommandVisibility.VISIBLE));
                    List<String> benchmark =
                        KataGoRuntimeHelper.buildBenchmarkCommand(
                            KataGoAutoSetupHelper.inspectSavedEngine(entry));

                    KataGoCommandSpec spec = KataGoCommandSpec.parse(benchmark);
                    assertEquals("false", spec.overrideValue("openclUseFP16").orElse(null));
                    assertEquals(
                        normalize(root.resolve("katago-home-opencl-fp32")),
                        normalize(Path.of(spec.overrideValue("homeDataDir").orElseThrow())));
                    assertTrue(
                        KataGoRuntimeHelper.isOpenClFp32CompatibilityActive(benchmark, engine));
                  }));
    } finally {
      restoreProperty("lizzie.opencl.nvidiaDriverVersion", driver);
    }
  }

  @Test
  void legacyOpenClTuningCacheIsQuarantinedBeforeFreshFp16Tuning() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-opencl-tuning-generation");
          Path enginePath = createOpenClEngine(tempRoot);
          Path modelPath = touch(tempRoot.resolve("weights").resolve("current.bin.gz"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          Path homeDataDir = runtimeWorkDirectory.resolve("katago-home");
          Path legacyTuning =
              Files.createDirectories(homeDataDir.resolve("opencltuning"))
                  .resolve("tune11_gpuNVIDIA_x19_y19_c512_mv15.txt");
          Files.writeString(legacyTuning, "unsafe concurrent tuning");
          String previousDriver = System.getProperty("lizzie.opencl.nvidiaDriverVersion");
          try {
            System.setProperty("lizzie.opencl.nvidiaDriverVersion", "560.76");
            withConfig(
                runtimeWorkDirectory,
                () -> {
                  List<String> command =
                      KataGoRuntimeHelper.prepareBundledLaunchCommand(
                          Arrays.asList(
                              enginePath.toString(),
                              "gtp",
                              "-model",
                              modelPath.toString(),
                              "-config",
                              "gtp.cfg",
                              "-override-config",
                              "numSearchThreads=2"),
                          enginePath);

                  String overrides = command.get(command.indexOf("-override-config") + 1);
                  assertTrue(
                      overrides.contains(
                          "homeDataDir=" + homeDataDir.toAbsolutePath().normalize()));
                  assertTrue(overrides.contains("numSearchThreads=2"));
                  assertFalse(overrides.contains("openclUseFP16=false"));
                  assertFalse(
                      KataGoRuntimeHelper.isOpenClFp32CompatibilityActive(command, enginePath));
                  assertFalse(Files.exists(legacyTuning));
                  Path quarantine = homeDataDir.resolve("opencltuning-legacy");
                  assertEquals(
                      "unsafe concurrent tuning",
                      Files.readString(quarantine.resolve(legacyTuning.getFileName())));
                  assertEquals(
                      "serialized-launch-v1",
                      Files.readString(homeDataDir.resolve("lizzie-opencl-tuning-generation.txt")));
                  assertTrue(KataGoRuntimeHelper.needsFirstOpenCLTuning(enginePath));

                  Path freshTuning =
                      Files.createDirectories(homeDataDir.resolve("opencltuning"))
                          .resolve("fresh.txt");
                  Files.writeString(freshTuning, "fresh serialized tuning");
                  KataGoRuntimeHelper.prepareBundledLaunchCommand(
                      Arrays.asList(
                          enginePath.toString(),
                          "gtp",
                          "-model",
                          modelPath.toString(),
                          "-config",
                          "gtp.cfg"),
                      enginePath);
                  assertEquals("fresh serialized tuning", Files.readString(freshTuning));
                });
          } finally {
            restoreProperty("lizzie.opencl.nvidiaDriverVersion", previousDriver);
          }
        });
  }

  @Test
  void currentNvidiaOpenClDriverKeepsNormalFp16PathWithoutFailureMarker() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-opencl-current-driver");
          Path enginePath = createOpenClEngine(tempRoot);
          Path modelPath = touch(tempRoot.resolve("weights").resolve("current.bin.gz"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          String previousDriver = System.getProperty("lizzie.opencl.nvidiaDriverVersion");
          try {
            System.setProperty("lizzie.opencl.nvidiaDriverVersion", "610.74");
            withConfig(
                runtimeWorkDirectory,
                () -> {
                  List<String> command =
                      KataGoRuntimeHelper.prepareBundledLaunchCommand(
                          Arrays.asList(
                              enginePath.toString(),
                              "gtp",
                              "-model",
                              modelPath.toString(),
                              "-config",
                              "gtp.cfg"),
                          enginePath);

                  String overrides = command.get(command.indexOf("-override-config") + 1);
                  assertTrue(
                      overrides.contains(
                          "homeDataDir="
                              + runtimeWorkDirectory
                                  .resolve("katago-home")
                                  .toAbsolutePath()
                                  .normalize()));
                  assertFalse(overrides.contains("openclUseFP16=false"));
                  assertFalse(
                      KataGoRuntimeHelper.isOpenClFp32CompatibilityActive(command, enginePath));
                });
          } finally {
            restoreProperty("lizzie.opencl.nvidiaDriverVersion", previousDriver);
          }
        });
  }

  @Test
  void explicitOpenClFp32OverrideUsesItsOwnTuningCache() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-opencl-explicit-fp32");
          Path enginePath = createOpenClEngine(tempRoot);
          Path modelPath = touch(tempRoot.resolve("weights").resolve("current.bin.gz"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          withConfig(
              runtimeWorkDirectory,
              () -> {
                List<String> command =
                    KataGoRuntimeHelper.prepareBundledLaunchCommand(
                        Arrays.asList(
                            enginePath.toString(),
                            "gtp",
                            "-model",
                            modelPath.toString(),
                            "-config",
                            "gtp.cfg",
                            "-override-config",
                            "homeDataDir=stale-fp16-cache,openclUseFP16=false"),
                        enginePath);

                String overrides = command.get(command.indexOf("-override-config") + 1);
                assertTrue(overrides.contains("openclUseFP16=false"));
                assertFalse(overrides.contains("homeDataDir=stale-fp16-cache"));
                assertTrue(
                    overrides.contains(
                        "homeDataDir="
                            + runtimeWorkDirectory
                                .resolve("katago-home-opencl-fp32")
                                .toAbsolutePath()
                                .normalize()));
                assertTrue(
                    KataGoRuntimeHelper.isOpenClFp32CompatibilityActive(command, enginePath));
              });
        });
  }

  @Test
  void nativeOpenClFastFailIsRememberedOnlyForMatchingDriverEngineAndModel() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-opencl-learned-fallback");
          Path enginePath = createOpenClEngine(tempRoot);
          Path modelPath = touch(tempRoot.resolve("weights").resolve("current.bin.gz"));
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          List<String> originalCommand =
              Arrays.asList(
                  enginePath.toString(),
                  "gtp",
                  "-model",
                  modelPath.toString(),
                  "-config",
                  "gtp.cfg");
          String previousDriver = System.getProperty("lizzie.opencl.nvidiaDriverVersion");
          try {
            System.setProperty("lizzie.opencl.nvidiaDriverVersion", "566.36");
            withConfig(
                runtimeWorkDirectory,
                () -> {
                  assertFalse(
                      KataGoRuntimeHelper.shouldRecoverOpenClNativeExit(
                          originalCommand, enginePath, 1, false));
                  assertTrue(
                      KataGoRuntimeHelper.shouldRecoverOpenClNativeExit(
                          originalCommand, enginePath, (int) 0xC0000409L, false));
                  assertFalse(
                      KataGoRuntimeHelper.shouldRecoverOpenClNativeExit(
                          originalCommand, enginePath, (int) 0xC0000409L, true));
                  assertTrue(
                      KataGoRuntimeHelper.rememberOpenClFp32Compatibility(
                          originalCommand, enginePath, EngineCommandVisibility.VISIBLE));

                  List<String> recovered =
                      KataGoRuntimeHelper.prepareBundledLaunchCommand(originalCommand, enginePath);
                  assertTrue(
                      KataGoRuntimeHelper.isOpenClFp32CompatibilityActive(recovered, enginePath));

                  Files.write(modelPath, new byte[] {1, 2, 3});
                  List<String> changedModel =
                      KataGoRuntimeHelper.prepareBundledLaunchCommand(originalCommand, enginePath);
                  assertFalse(
                      KataGoRuntimeHelper.isOpenClFp32CompatibilityActive(
                          changedModel, enginePath));
                });
          } finally {
            restoreProperty("lizzie.opencl.nvidiaDriverVersion", previousDriver);
          }
        });
  }

  @Test
  void katagoAnalysisCommandReceivesPvLengthOverride() throws Exception {
    Path runtimeWorkDirectory = TestTempFolders.create("katago-helper-pvlen");
    withConfig(
        runtimeWorkDirectory,
        () -> {
          Lizzie.config.limitBranchLength = 28;
          String command =
              KataGoRuntimeHelper.optimizeAnalysisEngineCommand(
                  "katago analysis -model model.bin.gz -config analysis.cfg", 100, false);

          assertTrue(command.contains("analysisPVLen=28"));
        });
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void cancelledCudaPreflightExposesItsProcessExitSeparately(boolean beforeStart) throws Exception {
    withLiveCudaProbe(probe -> {
      AtomicBoolean cancelled = new AtomicBoolean(beforeStart);
      FutureTask<Void> result = new FutureTask<>(() -> {
        probe.prepare(cancelled::get);
        return null;
      });
      Thread worker = new Thread(result, "cancelled-cuda-preflight-test");
      try {
        worker.start();
        ProcessHandle process = beforeStart ? null : probe.awaitProcess();
        cancelled.set(true);
        ExecutionException failure =
            assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
        assertInstanceOf(InterruptedIOException.class, failure.getCause());
        if (process != null) {
          probe.processExit.get(5, TimeUnit.SECONDS);
          assertFalse(process.isAlive(), "the retained completion did not wait for the exact probe");
        } else assertFalse(Files.exists(probe.started));
        assertFalse(Files.exists(KataGoRuntimeHelper.cudaCompatibilityProbeMarker(probe.engine)));
      } finally {
        cancelled.set(true);
        worker.interrupt();
        worker.join(5000);
        assertFalse(worker.isAlive());
      }
    });
  }

  @Test
  void cudaProbeCleanupKeepsTheOriginalChildIdentityAfterItsExit() throws Exception {
    Path otherRoot = TestTempFolders.create("katago-unrelated-test-child");
    Process other = new ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-cp", System.getProperty("java.class.path"),
        CudaProbeChild.class.getName(), otherRoot.toString()).start();
    try {
      withLiveCudaProbe(probe -> {
        AtomicBoolean cancelled = new AtomicBoolean();
        FutureTask<Void> result = new FutureTask<>(() -> {
          probe.prepare(cancelled::get);
          return null;
        });
        Thread worker = new Thread(result, "cuda-cleanup-identity-test");
        try {
          worker.start();
          ProcessHandle original = probe.awaitProcess();
          cancelled.set(true);
          ExecutionException failure =
              assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
          assertInstanceOf(InterruptedIOException.class, failure.getCause());
          probe.processExit.get(5, TimeUnit.SECONDS);
          assertFalse(original.isAlive());
          // Model a stale/reused PID with a second child owned by this test, never an external job.
          Files.writeString(probe.started, Long.toString(other.pid()));
        } finally {
          cancelled.set(true);
          worker.interrupt();
          worker.join(5000);
          assertFalse(worker.isAlive());
        }
      });
      assertTrue(other.isAlive(), "fixture cleanup resolved a stale PID instead of its own handle");
    } finally {
      other.destroyForcibly();
      assertTrue(other.waitFor(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void cancelledCudaPreflightLockWaitLeavesTheActiveProbeAndItsCacheIntact() throws Exception {
    withLiveCudaProbe(probe -> {
      AtomicBoolean cancelled = new AtomicBoolean();
      FutureTask<Void> first = new FutureTask<>(() -> {
        probe.prepare(() -> false);
        return null;
      });
      FutureTask<Void> second = new FutureTask<>(() -> {
        probe.prepare(cancelled::get);
        return null;
      });
      Thread active = new Thread(first, "active-cuda-preflight-test");
      Thread waiting = new Thread(second, "waiting-cuda-preflight-test");
      try {
        active.start();
        ProcessHandle process = probe.awaitProcess();
        var field = KataGoRuntimeHelper.class.getDeclaredField("CUDA_COMPATIBILITY_PROBE_LOCK");
        field.setAccessible(true);
        ReentrantLock lock = (ReentrantLock) field.get(null);
        waiting.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean queued = false;
        while (waiting.isAlive() && System.nanoTime() < deadline) {
          if (lock.hasQueuedThread(waiting)) {
            queued = true;
            break;
          }
          Thread.sleep(10);
        }
        assertTrue(queued, "second preflight did not reach the shared probe lock");
        cancelled.set(true);
        ExecutionException failure =
            assertThrows(ExecutionException.class, () -> second.get(5, TimeUnit.SECONDS));
        assertInstanceOf(InterruptedIOException.class, failure.getCause());
        assertTrue(process.isAlive(), "cancelling the waiter stopped another caller's probe");
        Files.writeString(probe.release, "complete inference");
        first.get(5, TimeUnit.SECONDS);
        assertFalse(process.isAlive());
        assertTrue(Files.exists(KataGoRuntimeHelper.cudaCompatibilityProbeMarker(probe.engine)));
        Files.delete(probe.started);
        probe.prepare(() -> false);
        assertFalse(
            Files.exists(probe.started), "matching successful inference should reuse the cache");
      } finally {
        cancelled.set(true);
        active.interrupt();
        waiting.interrupt();
        active.join(5000);
        waiting.join(5000);
        assertFalse(active.isAlive());
        assertFalse(waiting.isAlive());
      }
    });
  }

  private static void withLiveCudaProbe(LiveCudaProbeTest action) throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(
        Files.isExecutable(Path.of("/bin/sh")),
        "The synthetic executable uses a POSIX launcher; it does not require a GPU.");
    // Initialize process support on the real host before exercising Windows bundle selection.
    assertEquals(0, new ProcessBuilder("/bin/true").start().waitFor());
    Path root = TestTempFolders.create("katago-cuda-preflight");
    Path engine = touch(root.resolve("engines/katago/windows-x64-nvidia/katago.exe"));
    touchRequiredCuda12_8Dlls(engine.getParent());
    LiveCudaProbe probe =
        new LiveCudaProbe(root, engine,
            touch(root.resolve("model.bin.gz")), touch(root.resolve("gtp.cfg")));
    Files.writeString(
        engine,
        "#!/bin/sh\nexec "
            + shellQuote(Path.of(System.getProperty("java.home"), "bin", "java").toString())
            + " -cp " + shellQuote(System.getProperty("java.class.path")) + " "
            + shellQuote(CudaProbeChild.class.getName()) + " " + shellQuote(root.toString()) + "\n");
    assertTrue(engine.toFile().setExecutable(true));
    String driverKey = "lizzie.opencl.nvidiaDriverVersion";
    String previousDriver = System.getProperty(driverKey);
    try {
      System.setProperty(driverKey, "560.76");
      withOsName(
          WINDOWS_OS_NAME,
          () -> withConfig(
              Files.createDirectories(root.resolve("runtime-root")),
              () -> {
                assertTrue(KataGoRuntimeHelper.inspectNvidiaRuntime(engine).ready);
                assertEquals(NvidiaGpuDetector.CudaCompatibility.PROBE_REQUIRED,
                    KataGoRuntimeHelper.cudaDriverCompatibility(engine, "560.76"));
                action.run(probe);
              }));
    } finally {
      restoreProperty(driverKey, previousDriver);
      Files.writeString(probe.release, "cleanup");
      // Retain the child's identity from while it was alive; its PID may now belong to another job.
      if (probe.process != null && probe.process.isAlive()) {
        probe.process.destroyForcibly();
        probe.process.onExit().get(5, TimeUnit.SECONDS);
      }
    }
  }

  private static String shellQuote(String value) {
    return "'" + value.replace("'", "'\"'\"'") + "'";
  }

  @FunctionalInterface
  private interface LiveCudaProbeTest {
    void run(LiveCudaProbe probe) throws Exception;
  }

  private static final class LiveCudaProbe {
    final Path engine, started, release;
    final List<String> command;
    ProcessHandle process;
    java.util.concurrent.CompletableFuture<Process> processExit;

    LiveCudaProbe(Path root, Path engine, Path model, Path config) {
      this.engine = engine;
      started = root.resolve("probe.pid");
      release = root.resolve("probe.release");
      command =
          List.of(engine.toString(), "analysis", "-model", model.toString(), "-config", config.toString());
    }

    void prepare(BooleanSupplier cancelled) throws IOException {
      KataGoRuntimeHelper.ensureBundledRuntimeReady(
          engine,
          command,
          null,
          null,
          null,
          CudaKernelOptions.Choice.current(),
          cancelled,
          child -> processExit = child.onExit());
    }

    ProcessHandle awaitProcess() throws Exception {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while ((!Files.isRegularFile(started) || Files.size(started) == 0)
          && System.nanoTime() < deadline) Thread.sleep(10);
      assertTrue(Files.isRegularFile(started), "preflight did not actually launch its inference child");
      process = ProcessHandle.of(Long.parseLong(Files.readString(started))).orElseThrow();
      assertTrue(process.isAlive(), "inference child exited before its test release");
      return process;
    }
  }

  public static final class CudaProbeChild {
    public static void main(String[] arguments) throws Exception {
      Path root = Path.of(arguments[0]);
      Files.writeString(root.resolve("probe.pid"), Long.toString(ProcessHandle.current().pid()));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (!Files.exists(root.resolve("probe.release"))) {
        if (System.nanoTime() >= deadline) throw new IOException("test probe was not released");
        Thread.sleep(10);
      }
      System.out.println(
          "numSearchThreads = 1: 1 / 1 positions, visits/s = 10.0 nnEvals/s = 10.0"
              + " nnBatches/s = 10.0 avgBatchSize = 1.0 (1.0 secs)");
    }
  }

  @Test
  void cudaCompatibilityProbeCacheIsBoundToDriverEngineModelAndConfig() throws Exception {
    Path root = TestTempFolders.create("katago-cuda-compatibility-signature");
    Path engine = Files.writeString(root.resolve("katago.exe"), "engine-v1");
    Path model = Files.writeString(root.resolve("default.bin.gz"), "model-v1");
    Path config = Files.writeString(root.resolve("gtp.cfg"), "config-v1");
    Path marker = root.resolve("cache/compatibility.txt");

    String original =
        KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(engine, model, config, "560.76");
    assertFalse(KataGoRuntimeHelper.hasMatchingCudaCompatibilityProbe(marker, original));

    KataGoRuntimeHelper.rememberCudaCompatibilityProbe(marker, original);
    assertTrue(KataGoRuntimeHelper.hasMatchingCudaCompatibilityProbe(marker, original));

    String changedDriver =
        KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(engine, model, config, "566.14");
    assertFalse(original.equals(changedDriver));
    assertFalse(KataGoRuntimeHelper.hasMatchingCudaCompatibilityProbe(marker, changedDriver));

    Files.writeString(model, "model-v2-with-different-size");
    String changedModel =
        KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(engine, model, config, "560.76");
    assertFalse(original.equals(changedModel));
    assertFalse(KataGoRuntimeHelper.hasMatchingCudaCompatibilityProbe(marker, changedModel));
  }

  @Test
  void cudaCompatibilityProbeUsesTheExactLaunchModelAndConfig() throws Exception {
    Path root = TestTempFolders.create("katago-cuda-probe-command-inputs");
    Path engine = Files.writeString(root.resolve("katago.exe"), "engine");
    Path model = Files.writeString(root.resolve("custom-model.bin.gz"), "model");
    Path config = Files.writeString(root.resolve("custom-gtp.cfg"), "config");
    List<String> command =
        List.of(engine.toString(), "gtp", "-model", model.toString(), "-config", config.toString());

    KataGoRuntimeHelper.CudaCompatibilityProbeInputs inputs =
        KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(engine, command);

    assertEquals(normalize(model), inputs.modelPath);
    assertEquals(normalize(config), inputs.configPath);
  }

  @Test
  void cudaCompatibilityProbeRunsWithEveryConfigInOrderAndOneConfigKeepsItsKey()
      throws Exception {
    Path root = TestTempFolders.create("katago-cuda-probe-configs");
    Path engine = Files.writeString(root.resolve("katago.exe"), "engine");
    Path model = Files.writeString(root.resolve("model.bin.gz"), "model");
    Path config = Files.writeString(root.resolve("gtp.cfg"), "config");
    Path override = Files.writeString(root.resolve("override.cfg"), "cudaUseFP16 = false\n");
    List<String> single =
        List.of(engine.toString(), "gtp", "-model", model.toString(), "-config", config.toString());
    List<String> both = new java.util.ArrayList<>(single);
    both.addAll(List.of("--config", override.toString()));

    KataGoRuntimeHelper.CudaCompatibilityProbeInputs one =
        KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(engine, single);
    KataGoRuntimeHelper.CudaCompatibilityProbeInputs two =
        KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(engine, both);

    assertEquals(List.of(normalize(config), normalize(override)), two.configPaths);
    assertEquals(normalize(config), two.configPath);
    List<String> probe = KataGoRuntimeHelper.buildCudaCompatibilityProbeCommand(engine, two);
    int first = probe.indexOf(normalize(config).toString());
    int second = probe.indexOf(normalize(override).toString());
    assertTrue(first > 0 && second > first, probe.toString());
    assertEquals("-config", probe.get(first - 1));
    assertEquals("-config", probe.get(second - 1));
    assertEquals(
        1,
        java.util.Collections.frequency(
            KataGoRuntimeHelper.buildCudaCompatibilityProbeCommand(engine, one), "-config"));

    String oneKey = KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(engine, one, "560.76");
    String twoKey = KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(engine, two, "560.76");
    // A stored result of a one-config command keeps its key.
    assertTrue(
        oneKey.startsWith(
            KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(
                engine, normalize(model), normalize(config), "560.76")),
        oneKey);
    assertFalse(oneKey.contains("config+"), oneKey);
    assertFalse(oneKey.equals(twoKey));
    Files.writeString(override, "cudaUseFP16 = true\nnnMaxBatchSize = 8\n");
    assertFalse(
        twoKey.equals(
            KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(engine, two, "560.76")));
  }

  @Test
  void cudaCompatibilityProbeUsesTheSmallestKataGo118LegalInference() throws Exception {
    Path root = TestTempFolders.create("katago-cuda-probe-command");
    Path engine = Files.writeString(root.resolve("katago.exe"), "engine");
    Path model = Files.writeString(root.resolve("model.bin.gz"), "model");
    Path config =
        Files.writeString(root.resolve("analysis.cfg"), "numSearchThreadsPerAnalysisThread = 16\n");
    KataGoRuntimeHelper.CudaCompatibilityProbeInputs inputs =
        KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(
            engine,
            List.of(
                engine.toString(),
                "gtp",
                "-model",
                model.toString(),
                "-config",
                config.toString()));

    List<String> command = KataGoRuntimeHelper.buildCudaCompatibilityProbeCommand(engine, inputs);

    assertEquals("64", command.get(command.indexOf("-v") + 1));
    assertEquals("1", command.get(command.indexOf("-n") + 1));
    assertEquals("1", command.get(command.indexOf("-t") + 1));
    assertTrue(command.contains("-no-server-thread-test"));
    assertTrue(command.contains("-no-half-batch-size-test"));
    assertTrue(
        command.get(command.indexOf("-override-config") + 1).contains("numSearchThreads=1"),
        "KataGo benchmark requires numSearchThreads even when the source is an analysis config.");
  }

  @ParameterizedTest
  @ValueSource(strings = {"MAIN_GTP", "ANALYSIS", "HUMAN_SL", "BENCHMARK"})
  void fusedFfnOffSwitchReachesEveryBundledCudaLaunch(String purposeName) throws Exception {
    KataGoRuntimeHelper.LaunchPurpose purpose =
        KataGoRuntimeHelper.LaunchPurpose.valueOf(purposeName);
    Path tempRoot = TestTempFolders.create("katago-helper-fused-ffn-" + purposeName);
    Path enginePath = touch(tempRoot.resolve("engines/katago/windows-x64-nvidia/katago.exe"));
    Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
    List<String> original = List.of(enginePath.toString(), "gtp", "-config", "gtp.cfg");
    withConfig(
        runtimeWorkDirectory,
        () -> {
          List<String> defaultLaunch =
              KataGoRuntimeHelper.prepareBundledLaunchCommand(original, enginePath, purpose);
          assertFalse(String.join(" ", defaultLaunch).contains("cudaUseFusedFFN"));

          Lizzie.config.katagoCudaFusedFfnDisabled = true;
          List<String> launch =
              KataGoRuntimeHelper.prepareBundledLaunchCommand(original, enginePath, purpose);

          assertEquals(
              "false", KataGoCommandSpec.parse(launch).effectiveOverrides().get("cudaUseFusedFFN"));
          assertEquals(1, java.util.Collections.frequency(launch, "-override-config"));
        });
  }

  @Test
  void fusedFfnOffSwitchKeepsAValueTypedIntoTheEngineCommand() throws Exception {
    Path tempRoot = TestTempFolders.create("katago-helper-fused-ffn-explicit");
    Path enginePath = touch(tempRoot.resolve("engines/katago/windows-x64-nvidia/katago.exe"));
    Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
    withConfig(
        runtimeWorkDirectory,
        () -> {
          Lizzie.config.katagoCudaFusedFfnDisabled = true;
          List<String> launch =
              KataGoRuntimeHelper.prepareBundledLaunchCommand(
                  List.of(
                      enginePath.toString(),
                      "gtp",
                      "-config",
                      "gtp.cfg",
                      "-override-config",
                      "cudaUseFusedFFN=true"),
                  enginePath);

          assertEquals(
              "true", KataGoCommandSpec.parse(launch).effectiveOverrides().get("cudaUseFusedFFN"));
        });
  }

  @Test
  void fusedFfnOffSwitchSkipsTensorRtButReachesItsHumanSlCudaCompanion() throws Exception {
    withOsName(
        WINDOWS_OS_NAME,
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-fused-ffn-tensorrt");
          Path engineDir =
              Files.createDirectories(
                  tempRoot.resolve("engines/katago/windows-x64-nvidia-tensorrt"));
          Path tensorRtEngine = touch(engineDir.resolve("katago.exe"));
          Path companion =
              touch(engineDir.resolve(KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_NAME));
          writeCurrentTensorRtEngineManifest(engineDir);
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          int originalWidth = Board.boardWidth;
          int originalHeight = Board.boardHeight;
          try {
            Board.boardWidth = 19;
            Board.boardHeight = 19;
            withConfig(
                runtimeWorkDirectory,
                () -> {
                  Lizzie.config.katagoCudaFusedFfnDisabled = true;
                  List<String> original =
                      List.of(tensorRtEngine.toString(), "analysis", "-config", "analysis.cfg");

                  List<String> tensorRt =
                      KataGoRuntimeHelper.prepareBundledLaunchCommand(
                          original, tensorRtEngine, KataGoRuntimeHelper.LaunchPurpose.ANALYSIS);
                  List<String> coach =
                      KataGoRuntimeHelper.prepareBundledLaunchCommand(
                          original, tensorRtEngine, KataGoRuntimeHelper.LaunchPurpose.HUMAN_SL);

                  assertFalse(String.join(" ", tensorRt).contains("cudaUseFusedFFN"));
                  assertEquals(
                      normalize(companion).toString(),
                      normalize(Path.of(coach.get(0))).toString());
                  assertEquals(
                      "false",
                      KataGoCommandSpec.parse(coach).effectiveOverrides().get("cudaUseFusedFFN"));
                });
          } finally {
            Board.boardWidth = originalWidth;
            Board.boardHeight = originalHeight;
          }
        });
  }

  @Test
  void cudaCompatibilityProbeRunsAndIsCachedWithTheEnginesFusedFfnValue() throws Exception {
    Path root = TestTempFolders.create("katago-cuda-probe-fused-ffn");
    Path engine = touch(root.resolve("engines/katago/windows-x64-nvidia/katago.exe"));
    Path model = Files.writeString(root.resolve("model.bin.gz"), "model");
    Path config = Files.writeString(root.resolve("gtp.cfg"), "config");
    List<String> gtp =
        List.of(engine.toString(), "gtp", "-model", model.toString(), "-config", config.toString());
    withConfig(
        Files.createDirectories(root.resolve("runtime-root")),
        () -> {
          KataGoRuntimeHelper.CudaCompatibilityProbeInputs defaults =
              KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(engine, gtp);
          String defaultSignature =
              KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(engine, defaults, "560.76");
          List<String> defaultProbe =
              KataGoRuntimeHelper.buildCudaCompatibilityProbeCommand(engine, defaults);
          assertFalse(String.join(" ", defaultProbe).contains("cudaUseFusedFFN"));
          // A previous check with implicit precision cannot certify a default-on engine.
          String baseSignature =
              KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(engine, model, config, "560.76");
          assertEquals(baseSignature + "|overrides=[\"cudaUseInt8=false\"]", defaultSignature);

          Lizzie.config.katagoCudaFusedFfnDisabled = true;
          KataGoRuntimeHelper.CudaCompatibilityProbeInputs off =
              KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(engine, gtp);
          // Decided when the inputs were resolved, not when the probe runs.
          Lizzie.config.katagoCudaFusedFfnDisabled = false;
          List<String> probe = KataGoRuntimeHelper.buildCudaCompatibilityProbeCommand(engine, off);
          Map<String, String> overrides = KataGoCommandSpec.parse(probe).effectiveOverrides();
          assertEquals(1, java.util.Collections.frequency(probe, "-override-config"));
          assertEquals("false", overrides.get("cudaUseFusedFFN"));
          assertEquals("1", overrides.get("numSearchThreads"));
          assertEquals("false", overrides.get("logToStderr"));
          assertEquals(
              baseSignature + "|overrides=[\"cudaUseFusedFFN=false,cudaUseInt8=false\"]",
              KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(engine, off, "560.76"));
        });
  }

  @Test
  void cudaCompatibilityProbeFollowsTheKernelChoiceItsLaunchFixed() throws Exception {
    Path root = TestTempFolders.create("katago-cuda-probe-launch-choice");
    Path engine = touch(root.resolve("engines/katago/windows-x64-nvidia/katago.exe"));
    Path model = Files.writeString(root.resolve("model.bin.gz"), "model");
    Path config = Files.writeString(root.resolve("gtp.cfg"), "config");
    List<String> gtp =
        List.of(engine.toString(), "gtp", "-model", model.toString(), "-config", config.toString());
    withConfig(
        Files.createDirectories(root.resolve("runtime-root")),
        () -> {
          // The launch kept the engine default; the switch is turned off before its check runs.
          Lizzie.config.katagoCudaFusedFfnDisabled = true;
          KataGoRuntimeHelper.CudaCompatibilityProbeInputs kept =
              KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(
                  engine, gtp, new CudaKernelOptions.Choice(false));
          assertFalse(
              String.join(
                      " ", KataGoRuntimeHelper.buildCudaCompatibilityProbeCommand(engine, kept))
                  .contains("cudaUseFusedFFN"));
          assertEquals(
              KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(
                  engine, model, config, "560.76") + "|overrides=[\"cudaUseInt8=false\"]",
              KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(engine, kept, "560.76"));

          // And the other way round.
          Lizzie.config.katagoCudaFusedFfnDisabled = false;
          KataGoRuntimeHelper.CudaCompatibilityProbeInputs off =
              KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(
                  engine, gtp, new CudaKernelOptions.Choice(true));
          assertEquals(
              "false",
              KataGoCommandSpec.parse(
                      KataGoRuntimeHelper.buildCudaCompatibilityProbeCommand(engine, off))
                  .effectiveOverrides()
                  .get("cudaUseFusedFFN"));
        });
  }

  @Test
  void fusedFfnOffSwitchKeepsEveryOverrideGroupOfTheLaunch() throws Exception {
    Path tempRoot = TestTempFolders.create("katago-helper-fused-ffn-groups");
    Path enginePath = touch(tempRoot.resolve("engines/katago/windows-x64-nvidia/katago.exe"));
    List<String> original =
        List.of(
            enginePath.toString(),
            "gtp",
            "-config",
            "gtp.cfg",
            "-override-config",
            "koRule=SIMPLE",
            "-override-config",
            "rules=japanese");
    withConfig(
        Files.createDirectories(tempRoot.resolve("runtime-root")),
        () -> {
          List<String> launch =
              KataGoRuntimeHelper.prepareBundledLaunchCommand(
                  original,
                  enginePath,
                  KataGoRuntimeHelper.LaunchPurpose.MAIN_GTP,
                  EngineCommandVisibility.VISIBLE,
                  new CudaKernelOptions.Choice(true));

          assertEquals(2, java.util.Collections.frequency(launch, "-override-config"));
          String first = launch.get(launch.indexOf("-override-config") + 1);
          assertTrue(first.startsWith("koRule=SIMPLE,"), first);
          assertTrue(first.contains("cudaUseFusedFFN=false"), first);
          assertEquals("rules=japanese", launch.get(launch.size() - 1));
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"auto", "true", "false"})
  void cudaCompatibilityProbeUsesTheFusedFfnValueTypedIntoTheEngineCommand(String typed)
      throws Exception {
    Path root = TestTempFolders.create("katago-cuda-probe-typed-fused-ffn");
    Path engine = touch(root.resolve("engines/katago/windows-x64-nvidia/katago.exe"));
    Path model = Files.writeString(root.resolve("model.bin.gz"), "model");
    Path config = Files.writeString(root.resolve("gtp.cfg"), "config");
    List<String> gtp =
        List.of(
            engine.toString(),
            "gtp",
            "-model",
            model.toString(),
            "-config",
            config.toString(),
            "-override-config",
            "cudaUseFusedFFN=" + typed);
    withConfig(
        Files.createDirectories(root.resolve("runtime-root")),
        () -> {
          for (boolean switchOff : List.of(true, false)) {
            Lizzie.config.katagoCudaFusedFfnDisabled = switchOff;
            List<String> launch = KataGoRuntimeHelper.prepareBundledLaunchCommand(gtp, engine);
            KataGoRuntimeHelper.CudaCompatibilityProbeInputs inputs =
                KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(engine, gtp);
            List<String> probe =
                KataGoRuntimeHelper.buildCudaCompatibilityProbeCommand(engine, inputs);

            assertEquals(
                typed,
                KataGoCommandSpec.parse(launch).effectiveOverrides().get("cudaUseFusedFFN"));
            assertEquals(
                typed, KataGoCommandSpec.parse(probe).effectiveOverrides().get("cudaUseFusedFFN"));
            assertTrue(
                KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(engine, inputs, "560.76")
                    .endsWith("|overrides=[\"cudaUseFusedFFN=" + typed + ",cudaUseInt8=false\"]"));
          }
        });
  }

  @Test
  void cudaCompatibilityProbeRunsEveryOverrideGroupOfTheLaunchWithoutInt8() throws Exception {
    Path root = TestTempFolders.create("katago-cuda-probe-override-groups");
    Path engine = touch(root.resolve("engines/katago/windows-x64-nvidia/katago.exe"));
    Path model = Files.writeString(root.resolve("model.bin.gz"), "model");
    Path config = Files.writeString(root.resolve("gtp.cfg"), "config");
    List<String> fp16 =
        List.of(engine.toString(), "gtp", "-model", model.toString(), "-config", config.toString());
    List<String> fp32 = new ArrayList<>(fp16);
    fp32.addAll(
        List.of(
            "-override-config",
            "cudaUseFP16=false,numSearchThreads=8,maxBoardXSizeForNNBuffer=13",
            "-override-config",
            "gpuToUse=1,cudaUseInt8=true"));
    withConfig(
        Files.createDirectories(root.resolve("runtime-root")),
        () -> {
          Lizzie.config.katagoCudaFusedFfnDisabled = false;
          // A launch whose INT8 part was already decided: the driver check still runs without it.
          KataGoRuntimeHelper.CudaCompatibilityProbeInputs inputs =
              KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(
                  engine,
                  fp32,
                  CudaKernelOptions.Choice.current()
                      .withInt8(CudaKernelOptions.Int8Decision.ACTIVE));
          List<String> probe =
              KataGoRuntimeHelper.buildCudaCompatibilityProbeCommand(engine, inputs);

          // Every group the launch passes, as it passes it, then the probe's own keys, which
          // leave the launch's groups.
          KataGoCommandSpec probeSpec = KataGoCommandSpec.parse(probe);
          List<String> groups = probeSpec.overrideArguments();
          assertEquals(2, groups.size(), groups.toString());
          assertEquals("cudaUseFP16=false,maxBoardXSizeForNNBuffer=13", groups.get(0));
          assertTrue(groups.get(1).startsWith("gpuToUse=1,cudaUseInt8=false,"), groups.get(1));
          assertEquals("19", probeSpec.overrideValue("maxBoardXSizeForNNBuffer0").get());
          String signature =
              KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(engine, inputs, "560.76");
          assertTrue(
              signature.endsWith(
                  "|overrides=[\"cudaUseFP16=false,numSearchThreads=8,"
                      + "maxBoardXSizeForNNBuffer=13\",\"gpuToUse=1,cudaUseInt8=true\"]"),
              signature);
          assertFalse(
              signature.equals(
                  KataGoRuntimeHelper.buildCudaCompatibilityProbeSignature(
                      engine,
                      KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(engine, fp16),
                      "560.76")));
          // Even a default-on engine must run the driver check without INT8.
          KataGoRuntimeHelper.CudaCompatibilityProbeInputs plain =
              KataGoRuntimeHelper.resolveCudaCompatibilityProbeInputs(
                  engine,
                  fp16,
                  new CudaKernelOptions.Choice(
                      false, true, false, CudaKernelOptions.Int8Decision.ACTIVE));
          assertEquals(
              "false",
              KataGoCommandSpec.parse(
                      KataGoRuntimeHelper.buildCudaCompatibilityProbeCommand(engine, plain))
                  .effectiveOverrides().get("cudaUseInt8"));
        });
  }

  @Test
  void cuda13DriverCheckStaysOffWithoutBlockingTheInt8ProbeOrBenchmark() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/sh")));
    assertEquals(0, new ProcessBuilder("/bin/true").start().waitFor());
    Path root = TestTempFolders.create("katago-cuda13-int8-benchmark");
    Path engine = touch(root.resolve("engines/katago/windows-x64-nvidia-cuda13/katago.exe"));
    touchRequiredCuda13_2Dlls(engine.getParent());
    Path runs = root.resolve("runs.txt");
    Files.writeString(
        engine,
        """
        #!/bin/sh
        echo "$*" >> '%s'
        case "$*" in
          *cudaUseInt8=true*)
            echo 'Cuda backend: using INT8 for transformer blocks, calibrated'
            echo 'Cuda backend thread 0: using CUDA graphs for forward passes at batch sizes up to 64'
            ;;
        esac
        echo 'numSearchThreads = 1: 1 / 1 positions, visits/s = 10.0 nnEvals/s = 10.0 nnBatches/s = 10.0 avgBatchSize = 1.0 (1.0 secs)'
        echo 'numSearchThreads = 1: 10.0 visits/s (recommended)'
        """.formatted(runs));
    assertTrue(engine.toFile().setExecutable(true));
    Path config = Files.writeString(root.resolve("gtp.cfg"), "cudaUseInt8 = true\n");
    SetupSnapshot snapshot =
        setupSnapshot(root, root, engine, config, touch(root.resolve("analysis.cfg")),
            touch(root.resolve("weights.bin.gz")));
    String driver = "lizzie.opencl.nvidiaDriverVersion";
    String gpus = featurecat.lizzie.util.katago.CudaInt8Support.COMPUTE_CAPABILITIES_PROPERTY;
    String previousDriver = System.getProperty(driver);
    String previousGpus = System.getProperty(gpus);
    try {
      System.setProperty(driver, "616.92");
      System.setProperty(gpus, "8.9");
      withOsName(
          WINDOWS_OS_NAME,
          () -> withConfig(root, () -> {
            Lizzie.config.katagoCudaInt8Experimental = true;
            KataGoRuntimeHelper.runBenchmark(snapshot, null, null);
            Lizzie.config.katagoCudaInt8Experimental = false;
            KataGoRuntimeHelper.runBenchmark(snapshot, null, null);
          }));
    } finally {
      restoreProperty(driver, previousDriver);
      restoreProperty(gpus, previousGpus);
    }
    List<String> commands = Files.readAllLines(runs);
    // Driver check, INT8 check, enabled run, disabled run (driver result reused).
    assertEquals(4, commands.size(), commands.toString());
    for (int i = 0; i < commands.size(); i++) {
      String command = commands.get(i);
      assertTrue(command.contains("cudaUseInt8=" + (i == 1 || i == 2)), command);
      assertEquals(command.indexOf("cudaUseInt8="), command.lastIndexOf("cudaUseInt8="), command);
    }
  }

  @Test
  void benchmarkCommandFollowsTheKernelChoiceCapturedForIt() throws Exception {
    Path tempRoot = TestTempFolders.create("katago-helper-benchmark-kernel-choice");
    Path enginePath = touch(tempRoot.resolve("engines/katago/windows-x64-nvidia/katago.exe"));
    Path gtpConfigPath = touch(tempRoot.resolve("configs").resolve("gtp.cfg"));
    Path analysisConfigPath = touch(tempRoot.resolve("configs").resolve("analysis.cfg"));
    Path weightPath = touch(tempRoot.resolve("weights").resolve("default.bin.gz"));
    SetupSnapshot snapshot =
        setupSnapshot(
            tempRoot, tempRoot, enginePath, gtpConfigPath, analysisConfigPath, weightPath);
    withConfig(
        Files.createDirectories(tempRoot.resolve("runtime-root")),
        () -> {
          Lizzie.config.katagoCudaFusedFfnDisabled = false;
          List<String> captured =
              KataGoRuntimeHelper.buildBenchmarkCommand(
                  snapshot, new CudaKernelOptions.Choice(true));
          assertEquals(
              "false",
              KataGoCommandSpec.parse(captured).effectiveOverrides().get("cudaUseFusedFFN"));

          Lizzie.config.katagoCudaFusedFfnDisabled = true;
          assertFalse(
              String.join(
                      " ",
                      KataGoRuntimeHelper.buildBenchmarkCommand(
                          snapshot, new CudaKernelOptions.Choice(false)))
                  .contains("cudaUseFusedFFN"));
        });
  }

  @Test
  void nonKataGoAnalysisCommandKeepsOriginalText() throws Exception {
    Path runtimeWorkDirectory = TestTempFolders.create("katago-helper-nonkatago");
    withConfig(
        runtimeWorkDirectory,
        () ->
            assertEquals(
                "leelaz --gtp",
                KataGoRuntimeHelper.optimizeAnalysisEngineCommand("leelaz --gtp", 100, false)));
  }

  @Test
  void benchmarkHeartbeatSmoothsLateSilentProgress() {
    int smoothed = KataGoRuntimeHelper.smoothSilentBenchmarkProgress(880, 12000L);

    assertTrue(smoothed >= 940, "Silent official benchmark output should still feel alive.");
    assertTrue(smoothed <= 970, "Heartbeat should leave room for the real final summary.");
  }

  @Test
  void benchmarkHeartbeatCarriesSyntheticProgressPastEightyEightPercent() {
    int firstSynthetic =
        KataGoRuntimeHelper.estimateSyntheticBenchmarkPermille(300_000L, 260_000L, 80);
    int secondSynthetic =
        KataGoRuntimeHelper.estimateSyntheticBenchmarkPermille(301_000L, 261_000L, firstSynthetic);
    int thirdSynthetic =
        KataGoRuntimeHelper.estimateSyntheticBenchmarkPermille(302_000L, 262_000L, secondSynthetic);

    assertEquals(880, firstSynthetic, "Five-minute fallback should reach the finalizing phase.");
    assertTrue(
        secondSynthetic >= 970,
        "The first heartbeat after 88% should keep advancing instead of staying stuck.");
    assertTrue(thirdSynthetic >= 985, "Long finalization should advance toward 99%.");
    assertTrue(thirdSynthetic < 1000, "Only the real benchmark completion may show 100%.");
  }

  @Test
  void benchmarkPrePositionHeartbeatDoesNotJumpAheadOfRealPositions() {
    assertEquals(
        90,
        KataGoRuntimeHelper.estimatePrePositionBenchmarkPermille(300_000L, 90),
        "Before KataGo reports position progress, the heartbeat should stay at the loading cap.");
    assertEquals(
        90,
        KataGoRuntimeHelper.estimatePrePositionBenchmarkPermille(30_000L, 80),
        "The heartbeat may reach the loading cap, but must not fake search progress.");
  }

  @Test
  void benchmarkProgressAdvancesByCompletedPositions() {
    KataGoRuntimeHelper.BenchmarkProgressTracker tracker =
        new KataGoRuntimeHelper.BenchmarkProgressTracker();

    assertEquals(30, tracker.update("Loading model and initializing"));
    assertEquals(80, tracker.update("Possible numbers of threads to test: 1 2 4 8"));

    int first = tracker.update("numSearchThreads = 4: 1/6 positions");
    int second = tracker.update("numSearchThreads = 4: 2/6 positions");
    int third = tracker.update("numSearchThreads = 4: 3/6 positions");
    int fourth = tracker.update("numSearchThreads = 4: 4/6 positions");
    int duplicate = tracker.update("numSearchThreads = 4: 4/6 positions");

    assertTrue(tracker.hasObservedPositionProgress());
    assertTrue(first > 90, "The first completed position should move past the loading cap.");
    assertTrue(fourth < 300, "Thread 4 progress should not jump near completion.");
    assertTrue(
        Math.abs((second - first) - (third - second)) <= 1,
        "Each completed position should add a stable amount of progress.");
    assertTrue(
        Math.abs((third - second) - (fourth - third)) <= 1,
        "Progress should advance by completed benchmark positions, not by elapsed time.");
    assertEquals(fourth, duplicate, "Repeating the same KataGo status line must not add progress.");
  }

  @Test
  void fixedThreadBenchmarkProgressUsesItsSingleExpectedThreadTest() {
    KataGoRuntimeHelper.BenchmarkProgressTracker tracker =
        new KataGoRuntimeHelper.BenchmarkProgressTracker(1);

    int completed = tracker.update("numSearchThreads = 6: 1/1 positions");

    assertTrue(
        completed >= 950,
        "A completed fixed-thread cell should nearly complete its segment instead of assuming 12"
            + " tests.");
  }

  @Test
  void katago118ExtraTuningStagesKeepProgressMovingAfterThreadSearch() {
    KataGoRuntimeHelper.BenchmarkProgressTracker tracker =
        new KataGoRuntimeHelper.BenchmarkProgressTracker();

    tracker.update("Possible numbers of threads to test: 1 2 4 6 8 10");
    tracker.update("numSearchThreads = 10: 6/6 positions");
    int summary = tracker.update("Ordered summary of results:");
    // What KataGo says instead of the server thread trial under INT8 is not a stage of its own.
    int serverSkipped =
        tracker.update(
            "Not testing 2 NN server threads per GPU, since INT8 is not safe with more than 1 for"
                + " now.");
    int extraStart =
        tracker.update(
            "Running additional tests of a few other settings at numSearchThreads = 10.");
    int baselineStart = tracker.update("Re-measuring the current recommendation as a baseline:");
    int baselineHalf = tracker.update("numSearchThreads = 10: 3/6 positions");
    int serverStart = tracker.update("Testing 2 NN server threads per GPU.");
    int serverDone = tracker.update("numSearchThreads = 10: 6/6 positions");
    int batchStart = tracker.update("Testing a max batch size of 5, half the search threads:");
    int batchDone = tracker.update("numSearchThreads = 10: 6/6 positions");
    int recommendation =
        tracker.update(
            "ADDITIONAL RECOMMENDATION: a smaller batch size measured faster. "
                + "To use this, set nnMaxBatchSize = 5 in your config.");

    assertEquals(795, summary);
    assertEquals(summary, serverSkipped);
    assertTrue(extraStart > summary);
    assertTrue(baselineStart >= extraStart);
    assertTrue(baselineHalf > baselineStart);
    assertTrue(serverStart > baselineHalf);
    assertTrue(serverDone > serverStart);
    assertTrue(batchStart > serverDone);
    assertTrue(batchDone > batchStart);
    assertEquals(990, recommendation);
  }

  @Test
  void appleSiliconStartupBenchmarkRespectsUserSwitch() throws Exception {
    withOsNameAndArch(
        "Mac OS X",
        "aarch64",
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-apple-switch");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createAppleSiliconSnapshot(tempRoot);

          withConfig(
              runtimeWorkDirectory,
              () -> {
                Lizzie.config.enableStartupBenchmark = false;
                assertFalse(
                    KataGoRuntimeHelper.shouldRunAppleSiliconAutoBenchmark(snapshot),
                    "Apple Silicon auto benchmark must respect the startup benchmark switch.");

                Lizzie.config.enableStartupBenchmark = true;
                assertTrue(
                    KataGoRuntimeHelper.shouldRunAppleSiliconAutoBenchmark(snapshot),
                    "Fresh Apple Silicon setup should still offer the first auto benchmark.");
              });
        });
  }

  @Test
  void startupBenchmarkPreemptionSurvivesProcessErrorWrapping() {
    IOException preempted = KataGoRuntimeHelper.benchmarkIsolationLostException();
    assertTrue(KataGoRuntimeHelper.isBenchmarkPreempted(preempted));
    assertTrue(KataGoRuntimeHelper.isBenchmarkPreempted(new IOException("launch", preempted)));
    assertTrue(
        KataGoRuntimeHelper.isBenchmarkPreempted(
            new IOException("outer", new IOException("inner", preempted))));
  }

  @Test
  void startupBenchmarkStillReportsRealFailuresAndDoesNotMatchErrorText() {
    assertFalse(KataGoRuntimeHelper.isBenchmarkPreempted(null));
    assertFalse(KataGoRuntimeHelper.isBenchmarkPreempted(new IOException("Missing runtime")));
    assertFalse(
        KataGoRuntimeHelper.isBenchmarkPreempted(
            new IOException(KataGoRuntimeHelper.benchmarkIsolationLostException().getMessage())));
    assertFalse(
        KataGoRuntimeHelper.isBenchmarkPreempted(
            new IOException("launch", new IOException("exit 1"))));
  }

  @Test
  void startupBenchmarkFailureClassificationHandlesCyclicCauses() {
    IOException first = new IOException("first");
    IOException second = new IOException("second", first);
    first.initCause(second);
    assertFalse(KataGoRuntimeHelper.isBenchmarkPreempted(first));
  }

  @Test
  void automaticStartupBenchmarkOnlyAcceptsLocalEngineCommands() {
    assertTrue(
        KataGoRuntimeHelper.isEngineEligibleForAutomaticStartupBenchmark(
            "katago gtp -model weights/default.bin.gz -config gtp.cfg", false, false, false));

    assertFalse(
        KataGoRuntimeHelper.isEngineEligibleForAutomaticStartupBenchmark(
            RemoteComputeConfig.COMMAND_CUSTOM_WS, false, false, false),
        "Self-hosted remote compute must not trigger a local startup benchmark.");
    assertFalse(
        KataGoRuntimeHelper.isEngineEligibleForAutomaticStartupBenchmark(
            "katago gtp -model weights/default.bin.gz -config gtp.cfg", true, false, false),
        "The runtime remote flag must win even if a command string looks local.");
    assertFalse(
        KataGoRuntimeHelper.isEngineEligibleForAutomaticStartupBenchmark(
            "katago gtp", false, true, false),
        "Java SSH engines are remote and must not trigger local startup tuning.");
    assertFalse(
        KataGoRuntimeHelper.isEngineEligibleForAutomaticStartupBenchmark(
            "ssh host katago gtp", false, false, true),
        "Legacy SSH engines are remote and must not trigger local startup tuning.");
    assertFalse(
        KataGoRuntimeHelper.isEngineEligibleForAutomaticStartupBenchmark("", false, false, false),
        "No-engine startup must remain silent.");
  }

  @Test
  void dismissedStartupBenchmarkDoesNotReappearForSameEngineAndWeight() throws Exception {
    withOsNameAndArch(
        "Mac OS X",
        "aarch64",
        () -> {
          Path tempRoot = TestTempFolders.create("katago-helper-apple-dismiss");
          Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime-root"));
          SetupSnapshot snapshot = createAppleSiliconSnapshot(tempRoot);

          withConfig(
              runtimeWorkDirectory,
              () -> {
                Lizzie.config.enableStartupBenchmark = true;
                assertTrue(KataGoRuntimeHelper.shouldRunAppleSiliconAutoBenchmark(snapshot));

                KataGoRuntimeHelper.rememberStartupBenchmarkDismissal(snapshot);

                assertTrue(KataGoRuntimeHelper.isStartupBenchmarkDismissed(snapshot));
                assertFalse(
                    KataGoRuntimeHelper.shouldRunAppleSiliconAutoBenchmark(snapshot),
                    "Closing the auto benchmark notice should not nag again for the same setup.");
              });
        });
  }

  private static ProcessBuilder createProcessBuilder(Path directory, String pathValue) {
    ProcessBuilder processBuilder = new ProcessBuilder("echo");
    processBuilder.directory(directory.toFile());
    processBuilder.environment().put("PATH", pathValue);
    return processBuilder;
  }

  private static void withConfig(Path runtimeWorkDirectory, ThrowingRunnable action)
      throws Exception {
    Config previousConfig = Lizzie.config;
    String previousUserDir = System.getProperty("user.dir");
    try {
      System.setProperty("user.dir", runtimeWorkDirectory.toString());
      Lizzie.config = createTestConfig(runtimeWorkDirectory);
      action.run();
    } finally {
      if (previousUserDir == null) {
        System.clearProperty("user.dir");
      } else {
        System.setProperty("user.dir", previousUserDir);
      }
      Lizzie.config = previousConfig;
    }
  }

  @Test
  void wholeGameAnalysisUsesParallelPositionProfile() throws Exception {
    Path runtimeWorkDirectory = TestTempFolders.create("katago-helper-whole-game");
    withConfig(
        runtimeWorkDirectory,
        () -> {
          String command =
              KataGoRuntimeHelper.optimizeAnalysisEngineCommand(
                  "katago analysis -model model.bin.gz -config analysis.cfg", 500, false, true);

          assertTrue(command.contains("numAnalysisThreads="));
          assertTrue(command.contains("numSearchThreadsPerAnalysisThread="));
          assertTrue(command.contains("analysisPVLen="));
        });
  }

  @Test
  void analysisOptimizationKeepsArgumentsThatContainQuotes() throws Exception {
    Path runtimeWorkDirectory = Files.createTempDirectory("katago-helper-quoted-arguments");
    List<String> arguments =
        List.of("/home/O'Brien/katago", "analysis", "-model", "/srv/a \"b\"/it's.bin.gz");
    withConfig(
        runtimeWorkDirectory,
        () -> {
          for (boolean wholeGame : new boolean[] {false, true}) {
            String command =
                KataGoRuntimeHelper.optimizeAnalysisEngineCommand(
                    "\"/home/O'Brien/katago\" analysis -model \"/srv/a \"'\"b\"'\"/it's.bin.gz\"\n",
                    wholeGame ? 500 : 32,
                    false,
                    wholeGame);
            List<String> parts = Utils.splitCommand(command);
            assertEquals(arguments, parts.subList(0, 4), command);
            assertTrue(parts.size() > 4, command);
          }
        });
  }

  @Test
  void analysisOptimizationDropsLineBreaksAndTabsAroundArguments() throws Exception {
    Path runtimeWorkDirectory = Files.createTempDirectory("katago-helper-multiline-command");
    List<String> arguments =
        List.of("/opt/katago", "analysis", "-model", "/m/model.bin.gz", "-config", "/m/a.cfg");
    withConfig(
        runtimeWorkDirectory,
        () -> {
          for (String input :
              List.of(
                  "/opt/katago analysis \n-model /m/model.bin.gz \r\n-config /m/a.cfg",
                  "/opt/katago analysis\n -model /m/model.bin.gz\n -config /m/a.cfg\n",
                  "/opt/katago analysis -model /m/model.bin.gz\t -config \t/m/a.cfg\t")) {
            for (boolean wholeGame : new boolean[] {false, true}) {
              String command =
                  KataGoRuntimeHelper.optimizeAnalysisEngineCommand(
                      input, wholeGame ? 500 : 32, false, wholeGame);
              List<String> parts = Utils.splitCommand(command);
              assertEquals(arguments, parts.subList(0, 6), command);
              assertTrue(parts.stream().allMatch(part -> part.equals(part.trim())), command);
            }
          }
        });
  }

  @Test
  void analysisOptimizationKeepsLineBreaksBetweenRemoteShellCommands() throws Exception {
    Path runtimeWorkDirectory = Files.createTempDirectory("katago-helper-remote-lines");
    String typed = "cd /opt/kg\n./katago analysis -model m -config c";
    withConfig(
        runtimeWorkDirectory,
        () -> {
          String command = KataGoRuntimeHelper.optimizeAnalysisEngineCommand(typed, 2, false);
          assertTrue(command.startsWith(typed + " -override-config "), command);
        });
  }

  @Test
  void analysisOptimizationCleansCommandsThatNeedNoDefaults() throws Exception {
    Path runtimeWorkDirectory = Files.createTempDirectory("katago-helper-complete-overrides");
    String base = "katago analysis -model plain.bin.gz -config gtp.cfg";
    String threads = ",numAnalysisThreads=2,numSearchThreadsPerAnalysisThread=4";
    withConfig(
        runtimeWorkDirectory,
        () -> {
          for (boolean wholeGame : new boolean[] {false, true}) {
            String overrides = "analysisPVLen=20" + (wholeGame ? threads : "");
            String clean = base + " -override-config " + overrides;
            assertEquals(
                clean,
                KataGoRuntimeHelper.optimizeAnalysisEngineCommand(clean, 500, false, wholeGame));
            for (String input :
                List.of(
                    base + " \n-override-config " + overrides,
                    base + "\n -override-config\t " + overrides,
                    base + " -override-config \r\n" + overrides + "\n")) {
              assertEquals(
                  clean,
                  KataGoRuntimeHelper.optimizeAnalysisEngineCommand(input, 500, false, wholeGame));
            }
          }
        });
  }

  @Test
  void wholeGameAnalysisRespectsExplicitThreadOverrides() throws Exception {
    Path runtimeWorkDirectory = TestTempFolders.create("katago-helper-whole-game-override");
    withConfig(
        runtimeWorkDirectory,
        () -> {
          String command =
              KataGoRuntimeHelper.optimizeAnalysisEngineCommand(
                  "katago analysis -model model.bin.gz -config analysis.cfg "
                      + "-override-config numAnalysisThreads=3,numSearchThreadsPerAnalysisThread=4",
                  500,
                  false,
                  true);

          assertEquals(1, occurrences(command, "numAnalysisThreads=3"));
          assertEquals(1, occurrences(command, "numSearchThreadsPerAnalysisThread=4"));
          assertFalse(command.contains("numSearchThreads="));
        });
  }

  @Test
  void managedAnalysisThreadsRemoveConflictingGtpAliasWithoutRewritingConfig() throws Exception {
    Path root = TestTempFolders.create("katago-analysis-thread-alias");
    Path config = Files.writeString(root.resolve("custom analysis.cfg"), "numSearchThreads = 2\n");
    String original = Files.readString(config);
    withConfig(
        root,
        () -> {
          for (boolean wholeGame : new boolean[] {false, true}) {
            String command =
                KataGoRuntimeHelper.optimizeAnalysisEngineCommand(
                    "katago analysis -model model.bin.gz -config \"" + config + "\"",
                    wholeGame ? 500 : 32,
                    false,
                    wholeGame);
            Map<String, String> overrides =
                KataGoCommandSpec.parse(Utils.splitCommand(command)).effectiveOverrides();
            assertEquals("", overrides.get("numSearchThreads"));
            assertTrue(Integer.parseInt(overrides.get("numSearchThreadsPerAnalysisThread")) > 0);
            assertEquals(original, Files.readString(config));
          }
        });
  }

  @Test
  void explicitlyChosenGtpThreadOverrideIsNotReplacedByAnalysisAlias() throws Exception {
    Path root = TestTempFolders.create("katago-analysis-explicit-thread-alias");
    withConfig(
        root,
        () -> {
          String command =
              KataGoRuntimeHelper.optimizeAnalysisEngineCommand(
                  "katago analysis -model model.bin.gz -config analysis.cfg "
                      + "-override-config numSearchThreads=7,numAnalysisThreads=3",
                  500,
                  false,
                  true);
          Map<String, String> overrides =
              KataGoCommandSpec.parse(Utils.splitCommand(command)).effectiveOverrides();
          assertEquals("7", overrides.get("numSearchThreads"));
          assertEquals("3", overrides.get("numAnalysisThreads"));
          assertFalse(overrides.containsKey("numSearchThreadsPerAnalysisThread"));
        });
  }

  private static Config createTestConfig(Path runtimeWorkDirectory) {
    Config config = ConfigTestHelper.createForTests(runtimeWorkDirectory);
    config.config = new JSONObject();
    config.leelazConfig = new JSONObject();
    config.uiConfig = new JSONObject();
    config.config.put("leelaz", config.leelazConfig);
    config.config.put("ui", config.uiConfig);
    return config;
  }

  private static void withOsName(String osName, ThrowingRunnable action) throws Exception {
    String previousOsName = System.getProperty(OS_NAME_PROPERTY);
    try {
      System.setProperty(OS_NAME_PROPERTY, osName);
      action.run();
    } finally {
      restoreOsName(previousOsName);
    }
  }

  private static void withOsNameAndArch(String osName, String osArch, ThrowingRunnable action)
      throws Exception {
    String previousOsName = System.getProperty(OS_NAME_PROPERTY);
    String previousOsArch = System.getProperty(OS_ARCH_PROPERTY);
    try {
      System.setProperty(OS_NAME_PROPERTY, osName);
      System.setProperty(OS_ARCH_PROPERTY, osArch);
      action.run();
    } finally {
      restoreOsName(previousOsName);
      restoreProperty(OS_ARCH_PROPERTY, previousOsArch);
    }
  }

  private static void restoreOsName(String previousOsName) {
    if (previousOsName == null) {
      System.clearProperty(OS_NAME_PROPERTY);
      return;
    }
    System.setProperty(OS_NAME_PROPERTY, previousOsName);
  }

  private static Path firstPathEntry(String pathValue) {
    return Path.of(pathValue.split(java.util.regex.Pattern.quote(PATH_SEPARATOR))[0])
        .toAbsolutePath()
        .normalize();
  }

  private static Path secondPathEntry(String pathValue) {
    return Path.of(pathValue.split(java.util.regex.Pattern.quote(PATH_SEPARATOR))[1])
        .toAbsolutePath()
        .normalize();
  }

  private static Path touch(Path file) throws IOException {
    Files.createDirectories(file.getParent());
    return Files.write(file, new byte[0]);
  }

  private static Path createOpenClEngine(Path tempRoot) throws IOException {
    Path engineDir =
        Files.createDirectories(
            tempRoot.resolve("engines").resolve("katago").resolve("windows-x64"));
    Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "opencl");
    return touch(engineDir.resolve("katago.exe"));
  }

  private static void touchCuda12CoreWithoutNvrtc(Path directory) throws IOException {
    touch(directory.resolve("cudart64_12.dll"));
    touch(directory.resolve("cublas64_12.dll"));
    touch(directory.resolve("cublasLt64_12.dll"));
    touch(directory.resolve("nvJitLink64_12.dll"));
  }

  private static void touchCommonCuda12Dlls(Path directory) throws IOException {
    touchCuda12CoreWithoutNvrtc(directory);
    touch(directory.resolve("nvrtc64_120_0.dll"));
    touch(directory.resolve("nvrtc-builtins64_128.dll"));
  }

  private static final List<String> CUDA13_CORE_AND_CUDNN_DLLS =
      List.of(
          "cudart64_13.dll",
          "cublas64_13.dll",
          "cublasLt64_13.dll",
          "nvJitLink_130_0.dll",
          "nvrtc64_130_0.dll",
          "nvrtc-builtins64_132.dll",
          "cudnn64_9.dll",
          "cudnn_adv64_9.dll",
          "cudnn_cnn64_9.dll",
          "cudnn_engines_precompiled64_9.dll",
          "cudnn_engines_runtime_compiled64_9.dll",
          "cudnn_engines_tensor_ir64_9.dll",
          "cudnn_ext64_9.dll",
          "cudnn_graph64_9.dll",
          "cudnn_heuristic64_9.dll",
          "cudnn_ops64_9.dll");

  private static void touchRequiredCuda13_2Dlls(Path directory) throws IOException {
    for (String dll : CUDA13_CORE_AND_CUDNN_DLLS) touch(directory.resolve(dll));
    touch(directory.resolve("z.dll"));
    Files.writeString(
        directory.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"),
        "Profile: cuda13.2-cudnn9.24\n"
            + "- CUDA NVRTC: "
            + KataGoRuntimeHelper.CUDA_13_2_NVRTC_VERSION
            + " | fixture | sha256="
            + KataGoRuntimeHelper.CUDA_13_2_NVRTC_SHA256
            + "\n"
            + "- NVIDIA cuDNN: "
            + KataGoRuntimeHelper.CUDNN_9_24_VERSION
            + " | fixture | sha256="
            + KataGoRuntimeHelper.CUDNN_9_24_CUDA13_SHA256
            + "\n");
  }

  static void touchRequiredCuda12_8Dlls(Path directory) throws IOException {
    touchCommonCuda12Dlls(directory);
    touch(directory.resolve("cudnn64_9.dll"));
    touch(directory.resolve("z.dll"));
    Files.writeString(
        directory.resolve("lizzieyzy-next-nvidia-runtime-manifest.txt"),
        "Profile: cuda12.8-cudnn9\n"
            + "- CUDA NVRTC: "
            + KataGoRuntimeHelper.CUDA_12_8_NVRTC_VERSION
            + " | fixture | sha256="
            + KataGoRuntimeHelper.CUDA_12_8_NVRTC_SHA256
            + "\n");
  }

  private static void touchRequiredLegacyCudaDlls(Path directory) throws IOException {
    touchCuda12CoreWithoutNvrtc(directory);
    touch(directory.resolve("cudnn64_8.dll"));
    touch(directory.resolve("nvrtc64_120_0.dll"));
    touch(directory.resolve("nvrtc-builtins64_121.dll"));
    touch(directory.resolve("z.dll"));
  }

  private static void writeCurrentTensorRtEngineManifest(Path directory) throws IOException {
    touch(directory.resolve(KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_NAME));
    writeCurrentTensorRtEngineManifestWithoutCompanion(directory);
    Files.writeString(
        directory.resolve("lizzieyzy-next-katago-engine-manifest.txt"),
        "HumanSL companion: katago-human-sl-cuda.exe\n"
            + "HumanSL companion SHA-256: "
            + EMPTY_FILE_SHA256
            + "\n",
        StandardOpenOption.APPEND);
  }

  private static void writeCurrentTensorRtEngineManifestWithoutCompanion(Path directory)
      throws IOException {
    writeProjectEngineManifest(directory, "windows-tensorrt");
  }

  private static void writeProjectEngineManifest(Path directory, String assetId)
      throws IOException {
    KataGoAssetCatalog catalog = KataGoAssetCatalog.get();
    KataGoAssetCatalog.Asset asset = catalog.asset(assetId);
    Files.writeString(
        directory.resolve("lizzieyzy-next-katago-engine-manifest.txt"),
        catalog
            .engineManifestText(asset)
            .replace(
                "Executable SHA-256: " + asset.executableSha256(),
                "Executable SHA-256: " + EMPTY_FILE_SHA256));
  }

  private static void assertMissingDynamicZlib(Path enginePath) {
    KataGoRuntimeHelper.NvidiaRuntimeStatus status =
        KataGoRuntimeHelper.inspectNvidiaRuntime(enginePath, "");
    assertFalse(status.ready);
    assertTrue(status.missingDlls.stream().anyMatch(value -> value.contains("zlibwapi.dll")));
  }

  private static SetupSnapshot createUnifiedNvidiaSnapshot(Path tempRoot) throws Exception {
    Path workingDir = Files.createDirectories(tempRoot.resolve("working"));
    Path appRoot = Files.createDirectories(tempRoot.resolve("app"));
    Path engineDir =
        Files.createDirectories(
            appRoot.resolve("engines").resolve("katago").resolve("windows-x64-nvidia"));
    Path enginePath = touch(engineDir.resolve("katago.exe"));
    Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia");
    Path configDir =
        Files.createDirectories(appRoot.resolve("engines").resolve("katago").resolve("configs"));
    Path gtpConfigPath = touch(configDir.resolve("gtp.cfg"));
    Path analysisConfigPath = touch(configDir.resolve("analysis.cfg"));
    Path weightPath = touch(workingDir.resolve("weights").resolve("default.bin.gz"));
    return setupSnapshot(
        workingDir, appRoot, enginePath, gtpConfigPath, analysisConfigPath, weightPath);
  }

  private static SetupSnapshot createLegacyNvidiaSnapshot(Path tempRoot) throws Exception {
    Path workingDir = Files.createDirectories(tempRoot.resolve("working"));
    Path appRoot = Files.createDirectories(tempRoot.resolve("app"));
    Path engineDir =
        Files.createDirectories(
            appRoot.resolve("engines").resolve("katago").resolve("windows-x64-nvidia"));
    Path enginePath = touch(engineDir.resolve("katago.exe"));
    Files.writeString(engineDir.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia");
    touchRequiredLegacyCudaDlls(engineDir);
    Path configDir =
        Files.createDirectories(appRoot.resolve("engines").resolve("katago").resolve("configs"));
    Path gtpConfigPath = touch(configDir.resolve("gtp.cfg"));
    Path analysisConfigPath = touch(configDir.resolve("analysis.cfg"));
    Path weightPath = touch(workingDir.resolve("weights").resolve("default.bin.gz"));
    return setupSnapshot(
        workingDir, appRoot, enginePath, gtpConfigPath, analysisConfigPath, weightPath);
  }

  private static SetupSnapshot createAppleSiliconSnapshot(Path tempRoot) throws Exception {
    Path workingDir = Files.createDirectories(tempRoot.resolve("working"));
    Path appRoot = Files.createDirectories(tempRoot.resolve("app"));
    Path engineDir =
        Files.createDirectories(
            appRoot.resolve("engines").resolve("katago").resolve("macos-arm64"));
    Path enginePath = touch(engineDir.resolve("katago"));
    Path configDir =
        Files.createDirectories(appRoot.resolve("engines").resolve("katago").resolve("configs"));
    Path gtpConfigPath = touch(configDir.resolve("gtp.cfg"));
    Path analysisConfigPath = touch(configDir.resolve("analysis.cfg"));
    Path weightPath = touch(workingDir.resolve("weights").resolve("default.bin.gz"));
    return setupSnapshot(
        workingDir, appRoot, enginePath, gtpConfigPath, analysisConfigPath, weightPath);
  }

  private static Path createTensorRtFixtureZip(Path zipPath) throws IOException {
    Files.createDirectories(zipPath.getParent());
    try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(zipPath))) {
      writeZipEntry(output, "katago.exe", "fake-katago");
      writeZipEntry(output, "libz.dll", "fake-libz");
      writeZipEntry(output, "cacert.pem", "fake-cert");
      writeZipEntry(output, "default_gtp.cfg", "ignored");
    }
    return zipPath;
  }

  private static void writeZipEntry(ZipOutputStream output, String name, String content)
      throws IOException {
    output.putNextEntry(new ZipEntry(name));
    output.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    output.closeEntry();
  }

  private static final class ResumableFixtureServer implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService executor;
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicReference<String> lastRangeHeader = new AtomicReference<>("");

    private ResumableFixtureServer(HttpServer server, ExecutorService executor) {
      this.server = server;
      this.executor = executor;
    }

    private static ResumableFixtureServer start(byte[] bytes, int firstChunkSize)
        throws IOException {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      ExecutorService executor = Executors.newSingleThreadExecutor();
      ResumableFixtureServer fixture = new ResumableFixtureServer(server, executor);
      server.createContext(
          "/katago-trt.zip", exchange -> fixture.handle(exchange, bytes, firstChunkSize));
      server.setExecutor(executor);
      server.start();
      return fixture;
    }

    private String url() {
      return "http://127.0.0.1:" + server.getAddress().getPort() + "/katago-trt.zip";
    }

    private String lastRangeHeader() {
      return lastRangeHeader.get();
    }

    private void handle(HttpExchange exchange, byte[] bytes, int firstChunkSize)
        throws IOException {
      int requestNumber = requests.incrementAndGet();
      String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
      if (rangeHeader != null) {
        lastRangeHeader.set(rangeHeader);
      }
      if (requestNumber == 1) {
        exchange.sendResponseHeaders(200, firstChunkSize);
        try (OutputStream body = exchange.getResponseBody()) {
          body.write(bytes, 0, firstChunkSize);
        } catch (IOException ignored) {
          // The client should keep this short .part file and resume it on the next attempt.
        }
        return;
      }

      int start = parseRangeStart(rangeHeader);
      if (start < 0 || start >= bytes.length) {
        exchange.sendResponseHeaders(416, -1);
        exchange.close();
        return;
      }
      exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
      exchange
          .getResponseHeaders()
          .set("Content-Range", "bytes " + start + "-" + (bytes.length - 1) + "/" + bytes.length);
      exchange.sendResponseHeaders(206, bytes.length - start);
      try (OutputStream body = exchange.getResponseBody()) {
        body.write(bytes, start, bytes.length - start);
      }
    }

    private static int parseRangeStart(String rangeHeader) {
      if (rangeHeader == null || !rangeHeader.startsWith("bytes=")) {
        return 0;
      }
      int dash = rangeHeader.indexOf('-');
      String start = dash > 0 ? rangeHeader.substring("bytes=".length(), dash) : "";
      try {
        return Integer.parseInt(start);
      } catch (NumberFormatException e) {
        return -1;
      }
    }

    @Override
    public void close() {
      server.stop(0);
      executor.shutdownNow();
    }
  }

  private static void withTensorRtFixtureProperties(
      String url, String sha256, long size, ThrowingRunnable action) throws Exception {
    withTensorRtFixtureProperties(url, sha256, size, TENSORRT_FIXTURE_EXECUTABLE_SHA256, action);
  }

  private static void withTensorRtFixtureProperties(
      String url, String sha256, long size, String executableSha256, ThrowingRunnable action)
      throws Exception {
    String previousUrl = System.getProperty("lizzie.tensorrt.katago.url");
    String previousSha = System.getProperty("lizzie.tensorrt.katago.sha256");
    String previousSize = System.getProperty("lizzie.tensorrt.katago.size");
    String previousSkip = System.getProperty("lizzie.tensorrt.skipRuntimePackagesForTests");
    try {
      KataGoRuntimeHelper.setKatagoExecutableSha256ForTests(executableSha256);
      System.setProperty("lizzie.tensorrt.katago.url", url);
      System.setProperty("lizzie.tensorrt.katago.sha256", sha256);
      System.setProperty("lizzie.tensorrt.katago.size", Long.toString(size));
      System.setProperty("lizzie.tensorrt.skipRuntimePackagesForTests", "true");
      action.run();
    } finally {
      KataGoRuntimeHelper.setKatagoExecutableSha256ForTests(EMPTY_FILE_SHA256);
      restoreProperty("lizzie.tensorrt.katago.url", previousUrl);
      restoreProperty("lizzie.tensorrt.katago.sha256", previousSha);
      restoreProperty("lizzie.tensorrt.katago.size", previousSize);
      restoreProperty("lizzie.tensorrt.skipRuntimePackagesForTests", previousSkip);
    }
  }

  private static ListAppender<ILoggingEvent> attachDiagnostics() {
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    Logger logger = (Logger) LoggerFactory.getLogger(LogCategories.DIAGNOSTICS);
    logger.addAppender(appender);
    return appender;
  }

  private static String formattedDiagnostics(ListAppender<ILoggingEvent> events) {
    StringBuilder text = new StringBuilder();
    for (ILoggingEvent event : events.list) {
      text.append(event.getFormattedMessage()).append('\n');
    }
    return text.toString();
  }

  private static void restoreProperty(String key, String previousValue) {
    if (previousValue == null) {
      System.clearProperty(key);
      return;
    }
    System.setProperty(key, previousValue);
  }

  private static String sha256(Path path) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    byte[] bytes = Files.readAllBytes(path);
    byte[] hash = digest.digest(bytes);
    StringBuilder builder = new StringBuilder();
    for (byte value : hash) {
      builder.append(String.format(Locale.ROOT, "%02x", value & 0xff));
    }
    return builder.toString();
  }

  private static Path normalize(Path path) {
    return path.toAbsolutePath().normalize();
  }

  private static String benchmarkBackend(Path tempRoot, String marker) throws Exception {
    return KataGoRuntimeHelper.resolveBenchmarkBackendLabel(
        benchmarkEngine(tempRoot.resolve(marker), marker), "");
  }

  private static Path benchmarkEngine(Path tempRoot, String marker) throws Exception {
    Path enginePath = touch(tempRoot.resolve("windows-x64").resolve("katago.exe"));
    Files.writeString(
        enginePath.getParent().resolve("lizzieyzy-next-engine-backend.txt"), marker + "\n");
    return enginePath;
  }

  private static SetupSnapshot setupSnapshot(
      Path workingDir,
      Path appRoot,
      Path enginePath,
      Path gtpConfigPath,
      Path analysisConfigPath,
      Path weightPath,
      List<Path> weightCandidates)
      throws Exception {
    Constructor<SetupSnapshot> constructor =
        SetupSnapshot.class.getDeclaredConstructor(
            Path.class, Path.class, Path.class, Path.class, Path.class, Path.class, List.class);
    constructor.setAccessible(true);
    return constructor.newInstance(
        workingDir,
        appRoot,
        enginePath,
        gtpConfigPath,
        analysisConfigPath,
        weightPath,
        weightCandidates);
  }

  private static SetupSnapshot setupSnapshot(
      Path workingDir,
      Path appRoot,
      Path enginePath,
      Path gtpConfigPath,
      Path analysisConfigPath,
      Path weightPath)
      throws Exception {
    return setupSnapshot(
        workingDir,
        appRoot,
        enginePath,
        gtpConfigPath,
        analysisConfigPath,
        weightPath,
        Arrays.asList(weightPath));
  }

  private static void assertOptionValue(List<String> command, String option, String expectedValue) {
    int index = command.indexOf(option);
    assertTrue(index >= 0, "Expected benchmark option " + option);
    assertTrue(index + 1 < command.size(), "Expected a value after benchmark option " + option);
    assertEquals(expectedValue, command.get(index + 1));
  }

  private static int occurrences(String text, String value) {
    int count = 0;
    int index = 0;
    while ((index = text.indexOf(value, index)) >= 0) {
      count++;
      index += value.length();
    }
    return count;
  }

  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
