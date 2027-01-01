package featurecat.lizzie.util;

import static featurecat.lizzie.util.KataGoEngineLocation.ENGINE_BACKEND_MARKER_NAME;
import static featurecat.lizzie.util.KataGoEngineLocation.NVIDIA50_CUDA_ENGINE_DIR;
import static featurecat.lizzie.util.KataGoEngineLocation.NVIDIA50_TRT_ENGINE_DIR;
import static featurecat.lizzie.util.KataGoEngineLocation.NVIDIA_CUDA13_ENGINE_DIR;
import static featurecat.lizzie.util.KataGoEngineLocation.NVIDIA_ENGINE_DIR;
import static featurecat.lizzie.util.KataGoEngineLocation.NVIDIA_TRT_ENGINE_DIR;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.AnalysisEngine;
import featurecat.lizzie.analysis.AnalysisResourceCoordinator;
import featurecat.lizzie.analysis.EngineCommandVisibility;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.logging.MaintenanceObservation;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.util.KataGoAutoSetupHelper.DownloadCancelledException;
import featurecat.lizzie.util.KataGoAutoSetupHelper.DownloadSession;
import featurecat.lizzie.util.KataGoAutoSetupHelper.ProgressListener;
import featurecat.lizzie.util.KataGoAutoSetupHelper.SetupResult;
import featurecat.lizzie.util.KataGoAutoSetupHelper.SetupSnapshot;
import featurecat.lizzie.util.katago.CudaInt8Support;
import featurecat.lizzie.util.katago.CudaKernelOptions;
import featurecat.lizzie.util.katago.tuning.AppleSiliconHardwareProbe;
import featurecat.lizzie.util.katago.tuning.AppleSiliconTuningPlanner;
import featurecat.lizzie.util.katago.tuning.KataGoBenchmarkObservation;
import featurecat.lizzie.util.katago.tuning.KataGoBenchmarkParser;
import featurecat.lizzie.util.katago.tuning.KataGoBenchmarkSettings;
import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import featurecat.lizzie.util.katago.tuning.KataGoExperimentalTuningSelector;
import featurecat.lizzie.util.katago.tuning.KataGoMeasuredFingerprint;
import featurecat.lizzie.util.katago.tuning.KataGoTuningCandidate;
import featurecat.lizzie.util.katago.tuning.KataGoTuningFingerprint;
import featurecat.lizzie.util.katago.tuning.KataGoTuningProfile;
import featurecat.lizzie.util.katago.tuning.KataGoTuningStore;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Window;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLConnection;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import org.json.JSONArray;
import org.json.JSONObject;

public final class KataGoRuntimeHelper {
  public enum LaunchPurpose {
    MAIN_GTP,
    ANALYSIS,
    HUMAN_SL,
    BENCHMARK,
    CONFIGURATION_PROBE
  }

  private static final String USER_AGENT =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
          + "(KHTML, like Gecko) Chrome/123.0.0.0 Safari/537.36";
  private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;
  private static final String NVIDIA_BACKEND = "nvidia";
  private static final String NVIDIA50_CUDA_BACKEND = "nvidia50-cuda";
  private static final String NVIDIA_TRT_BACKEND = "nvidia-tensorrt";
  private static final String NVIDIA50_TRT_BACKEND = "nvidia50-trt";
  private static final KataGoAssetCatalog KATAGO_ASSETS = KataGoAssetCatalog.get();
  private static final KataGoAssetCatalog.Asset NVIDIA_CUDA_ASSET =
      KATAGO_ASSETS.asset("windows-nvidia");
  private static final KataGoAssetCatalog.Asset TENSORRT_KATAGO_ASSET_INFO =
      KATAGO_ASSETS.asset("windows-tensorrt");
  static final String HUMAN_SL_CUDA_COMPANION_NAME =
      KataGoEngineLocation.HUMAN_SL_CUDA_COMPANION_NAME;
  static final String HUMAN_SL_CUDA_COMPANION_SHA256 = NVIDIA_CUDA_ASSET.executableSha256();

  /**
   * The companion the previous windows-nvidia pin shipped, or an empty string. An app-only update
   * keeps an installed TensorRT engine and its companion, so startup and AI Coach still run it;
   * install and repair always write the current one.
   */
  static final String HUMAN_SL_CUDA_PREVIOUS_COMPANION_SHA256 =
      NVIDIA_CUDA_ASSET.previousExecutableSha256();

  private static final String OPENCL_BACKEND = "opencl";
  private static final String NVIDIA_RUNTIME_ROOT = "nvidia-runtime";
  private static final String NVIDIA_RUNTIME_MANIFEST_NAME =
      "lizzieyzy-next-nvidia-runtime-manifest.txt";
  private static final String NVIDIA_RUNTIME_DOWNLOAD_CACHE_DIR = "downloads";
  private static final String NVIDIA_RUNTIME_CACHE_DIR = "cache";
  private static final String NVIDIA_CUDA_CACHE_DIR = "cuda";
  private static final String NVIDIA_TENSORRT_TEMP_DIR = "temp";
  private static final String NVIDIA_DOWNLOAD_HOST_COM = "developer.download.nvidia.com";
  private static final String NVIDIA_DOWNLOAD_HOST_CN = "developer.download.nvidia.cn";
  private static final String BUNDLED_HOME_DATA_DIR = "katago-home";
  private static final String OPENCL_FP32_HOME_DATA_DIR = "katago-home-opencl-fp32";
  private static final String OPENCL_FP32_COMPATIBILITY_MARKER = "compatibility-signature.txt";
  private static final String OPENCL_TUNING_CACHE_GENERATION_MARKER =
      "lizzie-opencl-tuning-generation.txt";
  private static final String OPENCL_TUNING_CACHE_GENERATION = "serialized-launch-v1";
  private static final String CUDA_COMPATIBILITY_PROBE_MARKER =
      "cuda12.8-inference-compatibility-v1.txt";
  private static final int CUDA_COMPATIBILITY_PROBE_TIMEOUT_SECONDS = 300;
  private static final String OPENCL_NVIDIA_DRIVER_VERSION_PROPERTY =
      "lizzie.opencl.nvidiaDriverVersion";
  private static final int WINDOWS_FAST_FAIL_EXIT_CODE = (int) 0xC0000409L;
  private static final String CUDA_MANIFEST_URL =
      "https://developer.download.nvidia.com/compute/cuda/redist/redistrib_12.1.1.json";
  private static final String CUDNN_MANIFEST_URL =
      "https://developer.download.nvidia.com/compute/cudnn/redist/redistrib_9.8.0.json";
  private static final String CUDA_12_8_MANIFEST_URL =
      "https://developer.download.nvidia.com/compute/cuda/redist/redistrib_12.8.0.json";
  private static final String CUDNN_9_MANIFEST_URL =
      "https://developer.download.nvidia.com/compute/cudnn/redist/redistrib_9.8.0.json";
  private static final String TENSORRT_ENGINE_NAME = "KataGo TensorRT";
  private static final String TENSORRT_KATAGO_URL_PROPERTY = "lizzie.tensorrt.katago.url";
  private static final String TENSORRT_KATAGO_SHA256_PROPERTY = "lizzie.tensorrt.katago.sha256";
  private static final String TENSORRT_KATAGO_SIZE_PROPERTY = "lizzie.tensorrt.katago.size";
  private static final String TENSORRT_SKIP_RUNTIME_FOR_TESTS_PROPERTY =
      "lizzie.tensorrt.skipRuntimePackagesForTests";
  private static final String TENSORRT_COMPANION_URL_PROPERTY = "lizzie.tensorrt.companion.url";
  private static final String TENSORRT_COMPANION_SHA256_PROPERTY =
      "lizzie.tensorrt.companion.sha256";
  private static final String TENSORRT_COMPANION_SIZE_PROPERTY = "lizzie.tensorrt.companion.size";
  private static final String TENSORRT_RUNTIME_FIXTURE_URL_PROPERTY =
      "lizzie.tensorrt.runtime.fixture.url";
  private static final String TENSORRT_RUNTIME_FIXTURE_SHA256_PROPERTY =
      "lizzie.tensorrt.runtime.fixture.sha256";
  private static final String TENSORRT_RUNTIME_FIXTURE_SIZE_PROPERTY =
      "lizzie.tensorrt.runtime.fixture.size";
  private static final String TENSORRT_RUNTIME_SEARCH_PATH_PROPERTY =
      "lizzie.tensorrt.runtimeSearchPath";
  private static final String TENSORRT_KATAGO_VERSION = KATAGO_ASSETS.katagoReleaseTag();
  private static final String TENSORRT_INSTALL_LOCK_NAME = "tensorrt-install.lock";
  private static final String TENSORRT_KATAGO_URL =
      KATAGO_ASSETS.assetDownloadUrl(TENSORRT_KATAGO_ASSET_INFO);
  private static final String TENSORRT_KATAGO_SHA256 = TENSORRT_KATAGO_ASSET_INFO.sha256();
  private static final long TENSORRT_KATAGO_SIZE_BYTES = TENSORRT_KATAGO_ASSET_INFO.sizeBytes();
  private static final String TENSORRT_ENGINE_MANIFEST_NAME =
      "lizzieyzy-next-katago-engine-manifest.txt";
  private static final String TENSORRT_RUNTIME_URL =
      "https://developer.download.nvidia.com/compute/machine-learning/tensorrt/10.9.0/zip/"
          + "TensorRT-10.9.0.34.Windows.win10.cuda-12.8.zip";
  static final String TENSORRT_RUNTIME_SHA256 =
      "c2758eb60191f01a47b24f54700e5463f577ebe129cd18fe835d0aa9f1e1a16d";
  static final String CUDA_12_8_NVRTC_VERSION = "12.8.61";
  static final String CUDA_12_8_NVRTC_SHA256 =
      "e43603b09f8a52d681ceb814c00b655af19da53692ab91671dabbf8071c8f93d";
  static final String CUDA_13_2_NVRTC_VERSION = "13.2.86";
  static final String CUDA_13_2_NVRTC_SHA256 =
      "c8d4254c51bfa3fa982bd40bf36de9800d4c65211945e8393fbf4c310ef9232a";
  static final String CUDNN_9_24_VERSION = "9.24.0.43";
  static final String CUDNN_9_24_CUDA13_SHA256 =
      "88f72bd1ce384197cedbc68496c6052d7ff0bd9fd0b3c74470402cf737507e06";
  private static final long CUDA_12_8_CUDART_SIZE_BYTES = 3034859L;
  private static final long CUDA_12_8_CUBLAS_SIZE_BYTES = 574528660L;
  private static final long CUDA_12_8_NVJITLINK_SIZE_BYTES = 257312022L;
  private static final long CUDA_12_8_NVRTC_SIZE_BYTES = 305553480L;
  private static final long CUDNN_9_SIZE_BYTES = 675349654L;
  private static final long TENSORRT_RUNTIME_SIZE_BYTES = 1845842538L;
  private static final int TENSORRT_MIRROR_PROBE_BYTES = 512 * 1024;
  private static final int TENSORRT_MIRROR_PROBE_CONNECT_TIMEOUT_MILLIS = 6000;
  private static final int TENSORRT_MIRROR_PROBE_READ_TIMEOUT_MILLIS = 6000;
  private static final int TENSORRT_MIRROR_PROBE_MAX_MILLIS = 8000;
  private static final Pattern BENCHMARK_SUMMARY_LINE_PATTERN =
      Pattern.compile(
          "^numSearchThreads\\s*=\\s*\\d+:\\s*(?:\\(baseline\\)(?:\\s+\\(recommended\\))?|[+-]?\\d+\\s+Elo.*)$");
  private static final Pattern BENCHMARK_POSITION_PROGRESS_PATTERN =
      Pattern.compile("numSearchThreads\\s*=\\s*(\\d+):\\s*(\\d+)\\s*/\\s*(\\d+)\\s*positions");
  private static final Pattern BENCHMARK_POSSIBLE_THREADS_PATTERN =
      Pattern.compile("Possible numbers of threads to test:\\s*(.*)");
  private static final String BENCHMARK_EXTRA_START =
      "Running additional tests of a few other settings";
  private static final String BENCHMARK_EXTRA_BASELINE =
      "Re-measuring the current recommendation as a baseline";
  private static final String BENCHMARK_EXTRA_SERVER_THREADS =
      "Testing 2 NN server threads per GPU";
  private static final String BENCHMARK_EXTRA_BATCH = "Testing a max batch size of";
  private static final String BENCHMARK_EXTRA_SERVER_RESULT = "2 NN server threads per GPU was";
  private static final String BENCHMARK_EXTRA_BATCH_RESULT = "Half batch size was";
  private static final String BENCHMARK_ADDITIONAL_RECOMMENDATION = "ADDITIONAL RECOMMENDATION:";
  private static final List<List<String>> REQUIRED_NVIDIA_CUDA12_1_CUDNN8_RUNTIME_DLL_GROUPS =
      Arrays.asList(
          Arrays.asList("cudart64_12.dll"),
          Arrays.asList("cublas64_12.dll"),
          Arrays.asList("cublasLt64_12.dll"),
          Arrays.asList("cudnn64_8.dll"),
          Arrays.asList("nvJitLink*.dll"),
          Arrays.asList("nvrtc64_*.dll"),
          Arrays.asList("nvrtc-builtins64_*.dll"),
          Arrays.asList("zlibwapi.dll", "libz.dll", "z.dll"));
  private static final List<List<String>> REQUIRED_NVIDIA_CUDA12_1_CUDNN9_RUNTIME_DLL_GROUPS =
      Arrays.asList(
          Arrays.asList("cudart64_12.dll"),
          Arrays.asList("cublas64_12.dll"),
          Arrays.asList("cublasLt64_12.dll"),
          Arrays.asList("cudnn64_9.dll"),
          Arrays.asList("nvJitLink*.dll"),
          Arrays.asList("nvrtc64_*.dll"),
          Arrays.asList("nvrtc-builtins64_*.dll"),
          Arrays.asList("zlibwapi.dll", "libz.dll", "z.dll"));
  private static final List<List<String>> REQUIRED_NVIDIA_CUDA12_8_RUNTIME_DLL_GROUPS =
      Arrays.asList(
          Arrays.asList("cudart64_12.dll"),
          Arrays.asList("cublas64_12.dll"),
          Arrays.asList("cublasLt64_12.dll"),
          Arrays.asList("cudnn64_9.dll"),
          Arrays.asList("nvJitLink*.dll"),
          Arrays.asList("nvrtc64_120_0.dll"),
          Arrays.asList("nvrtc-builtins64_128.dll"),
          Arrays.asList("zlibwapi.dll", "libz.dll", "z.dll"));
  private static final List<List<String>> REQUIRED_NVIDIA_TRT10_9_RUNTIME_DLL_GROUPS =
      Arrays.asList(
          Arrays.asList("cudart64_12.dll"),
          Arrays.asList("cublas64_12.dll"),
          Arrays.asList("cublasLt64_12.dll"),
          Arrays.asList("cudnn64_9.dll"),
          Arrays.asList("nvJitLink*.dll"),
          Arrays.asList("nvrtc64_120_0.dll"),
          Arrays.asList("nvrtc-builtins64_128.dll"),
          Arrays.asList("nvinfer_10.dll", "nvinfer*.dll"),
          Arrays.asList("nvinfer_plugin_10.dll", "nvinfer_plugin*.dll"),
          Arrays.asList("zlibwapi.dll", "libz.dll", "z.dll"));
  private static final List<List<String>> REQUIRED_NVIDIA_CUDA13_2_RUNTIME_DLL_GROUPS =
      Arrays.asList(
          Arrays.asList("cudart64_13.dll"),
          Arrays.asList("cublas64_13.dll"),
          Arrays.asList("cublasLt64_13.dll"),
          Arrays.asList("nvJitLink_130_0.dll"),
          Arrays.asList("nvrtc64_130_0.dll"),
          Arrays.asList("nvrtc-builtins64_132.dll"),
          Arrays.asList("cudnn64_9.dll"),
          Arrays.asList("cudnn_adv64_9.dll"),
          Arrays.asList("cudnn_cnn64_9.dll"),
          Arrays.asList("cudnn_engines_precompiled64_9.dll"),
          Arrays.asList("cudnn_engines_runtime_compiled64_9.dll"),
          Arrays.asList("cudnn_engines_tensor_ir64_9.dll"),
          Arrays.asList("cudnn_ext64_9.dll"),
          Arrays.asList("cudnn_graph64_9.dll"),
          Arrays.asList("cudnn_heuristic64_9.dll"),
          Arrays.asList("cudnn_ops64_9.dll"),
          Arrays.asList("zlibwapi.dll", "libz.dll", "z.dll"));
  private static final List<List<String>>
      REQUIRED_NVIDIA_CUDA12_1_CUDNN8_RUNTIME_DLL_GROUPS_STATIC_ZLIB =
          REQUIRED_NVIDIA_CUDA12_1_CUDNN8_RUNTIME_DLL_GROUPS.subList(
              0, REQUIRED_NVIDIA_CUDA12_1_CUDNN8_RUNTIME_DLL_GROUPS.size() - 1);
  private static final List<List<String>>
      REQUIRED_NVIDIA_CUDA12_1_CUDNN9_RUNTIME_DLL_GROUPS_STATIC_ZLIB =
          REQUIRED_NVIDIA_CUDA12_1_CUDNN9_RUNTIME_DLL_GROUPS.subList(
              0, REQUIRED_NVIDIA_CUDA12_1_CUDNN9_RUNTIME_DLL_GROUPS.size() - 1);
  private static final List<List<String>> REQUIRED_NVIDIA_CUDA12_8_RUNTIME_DLL_GROUPS_STATIC_ZLIB =
      REQUIRED_NVIDIA_CUDA12_8_RUNTIME_DLL_GROUPS.subList(
          0, REQUIRED_NVIDIA_CUDA12_8_RUNTIME_DLL_GROUPS.size() - 1);
  private static final List<List<String>> REQUIRED_NVIDIA_CUDA13_2_RUNTIME_DLL_GROUPS_STATIC_ZLIB =
      REQUIRED_NVIDIA_CUDA13_2_RUNTIME_DLL_GROUPS.subList(
          0, REQUIRED_NVIDIA_CUDA13_2_RUNTIME_DLL_GROUPS.size() - 1);
  private static final List<List<String>> REQUIRED_NVIDIA_TRT10_9_RUNTIME_DLL_GROUPS_STATIC_ZLIB =
      REQUIRED_NVIDIA_TRT10_9_RUNTIME_DLL_GROUPS.subList(
          0, REQUIRED_NVIDIA_TRT10_9_RUNTIME_DLL_GROUPS.size() - 1);
  private static final Object NVIDIA_RUNTIME_LOCK = new Object();
  private static volatile String humanSlCompanionSha256OverrideForTests;
  private static volatile String previousHumanSlCompanionSha256OverrideForTests;
  private static volatile String katagoExecutableSha256OverrideForTests;
  private static volatile TensorRtFileMove tensorRtFileMoveForTests;
  private static volatile TensorRtFileCopy tensorRtFileCopyForTests;
  private static volatile TensorRtBeforeTargetMutation tensorRtBeforeTargetMutationForTests;
  private static final int BENCHMARK_VISITS = 800;
  private static final int BENCHMARK_POSITIONS = 6;
  private static final int LAYERED_BENCHMARK_SMOKE_THREADS = 6;
  private static final int LAYERED_BENCHMARK_SMOKE_POSITIONS = 1;
  private static final int LAYERED_BENCHMARK_SMOKE_VISITS = 200;
  private static final int LAYERED_BENCHMARK_FINAL_POSITIONS = 3;
  private static final int LAYERED_BENCHMARK_FINAL_VISITS = 600;
  private static final int BENCHMARK_MIN_TIME_SECONDS = 5;
  private static final int BENCHMARK_MAX_TIME_SECONDS = 15;
  private static final int BENCHMARK_PRE_POSITION_PROGRESS_CAP = 90;
  private static final int BENCHMARK_FINALIZING_PROGRESS = 880;
  private static final int BENCHMARK_PROGRESS_VISIBLE_CAP = 995;
  private static final int APPLE_AUTO_OPTIMIZE_VERSION = 5;
  private static final int APPLE_AUTO_OPTIMIZE_DELAY_MILLIS = 8000;
  private static final int AUTO_BENCHMARK_READY_TIMEOUT_MILLIS = 45000;
  private static final long BENCHMARK_AUXILIARY_SHUTDOWN_WAIT_MILLIS = 2000L;
  private static final int MAX_APPLE_ANALYSIS_THREADS = 8;
  private static final String BENCHMARK_SIGNATURE_KEY = "katago-benchmark-signature";
  private static final String BENCHMARK_DISMISSED_SIGNATURE_KEY =
      "katago-startup-benchmark-dismissed-signature";
  private static final String BENCHMARK_DISMISSED_VERSION_KEY =
      "katago-startup-benchmark-dismissed-version";
  private static final String APPLE_AUTO_OPTIMIZE_VERSION_KEY =
      "katago-apple-auto-optimize-version";
  private static final Object APPLE_AUTO_OPTIMIZE_LOCK = new Object();
  private static final Object BENCHMARK_ANALYSIS_PAUSE_LOCK = new Object();
  private static final String BENCHMARK_NOTICE_PROGRESS_KEY = "lizzie.benchmark.notice.progress";
  private static Boolean benchmarkPreviousShowPonderTips = null;
  private static Leelaz benchmarkPausedEngine = null;
  private static EngineManager benchmarkPausedEngineManager = null;
  private static long benchmarkPausedIncarnation = -1;
  private static boolean benchmarkPausedEngineByShutdown = false;
  private static boolean benchmarkComputeIsolated = false;
  private static boolean benchmarkRestartQuickAnalysisPreload = false;
  private static volatile boolean benchmarkEngineSyncSuppressed = false;
  private static volatile boolean appleAutoOptimizeRunning = false;
  private static volatile AppleSiliconHardwareProbe.HardwareProfile cachedAppleHardwareProfile;
  private static final ReentrantLock NVIDIA_DRIVER_DETECTION_LOCK = new ReentrantLock();
  private static final ReentrantLock CUDA_COMPATIBILITY_PROBE_LOCK = new ReentrantLock();
  private static final Object OPENCL_TUNING_CACHE_LOCK = new Object();
  private static volatile boolean nvidiaDriverDetectionComplete = false;
  // One nvidia-smi query per process serves the driver check and the INT8 GPU gate.
  private static volatile String detectedNvidiaDriverVersion = "";
  private static volatile List<CudaInt8Support.Gpu> detectedNvidiaGpus = List.of();

  private KataGoRuntimeHelper() {}

  static void setHumanSlCompanionSha256ForTests(String sha256) {
    if (sha256 == null || sha256.trim().isEmpty()) {
      humanSlCompanionSha256OverrideForTests = null;
      return;
    }
    String normalized = sha256.trim().toLowerCase(Locale.ROOT);
    if (!isValidSha256(normalized)) {
      throw new IllegalArgumentException("HumanSL companion SHA-256 must contain 64 hex digits.");
    }
    humanSlCompanionSha256OverrideForTests = normalized;
  }

  static void setPreviousHumanSlCompanionSha256ForTests(String sha256) {
    if (sha256 == null || sha256.trim().isEmpty()) {
      previousHumanSlCompanionSha256OverrideForTests = null;
      return;
    }
    String normalized = sha256.trim().toLowerCase(Locale.ROOT);
    if (!isValidSha256(normalized)) {
      throw new IllegalArgumentException("HumanSL companion SHA-256 must contain 64 hex digits.");
    }
    previousHumanSlCompanionSha256OverrideForTests = normalized;
  }

  static void setKatagoExecutableSha256ForTests(String sha256) {
    if (sha256 == null || sha256.trim().isEmpty()) {
      katagoExecutableSha256OverrideForTests = null;
      return;
    }
    String normalized = sha256.trim().toLowerCase(Locale.ROOT);
    if (!isValidSha256(normalized)) {
      throw new IllegalArgumentException("KataGo executable SHA-256 must contain 64 hex digits.");
    }
    katagoExecutableSha256OverrideForTests = normalized;
  }

  @FunctionalInterface
  interface TensorRtFileMove {
    void move(Path source, Path target) throws IOException;
  }

  static void setTensorRtFileMoveForTests(TensorRtFileMove move) {
    tensorRtFileMoveForTests = move;
  }

  @FunctionalInterface
  interface TensorRtFileCopy {
    void copy(Path source, Path target) throws IOException;
  }

  static void setTensorRtFileCopyForTests(TensorRtFileCopy copy) {
    tensorRtFileCopyForTests = copy;
  }

  @FunctionalInterface
  interface TensorRtBeforeTargetMutation {
    void run() throws IOException;
  }

  static void setTensorRtBeforeTargetMutationForTests(TensorRtBeforeTargetMutation action) {
    tensorRtBeforeTargetMutationForTests = action;
  }

  private static String expectedHumanSlCompanionSha256() {
    String override = humanSlCompanionSha256OverrideForTests;
    return override == null ? HUMAN_SL_CUDA_COMPANION_SHA256 : override;
  }

  private static String previousHumanSlCompanionSha256() {
    String override = previousHumanSlCompanionSha256OverrideForTests;
    return override == null ? HUMAN_SL_CUDA_PREVIOUS_COMPANION_SHA256 : override;
  }

  /**
   * Returns the pinned digest, as the catalog writes it, that {@code sha256} matches: the current
   * companion, or with {@code acceptPrevious} the one the previous pin shipped; otherwise null.
   */
  private static String acceptedHumanSlCompanionSha256(String sha256, boolean acceptPrevious) {
    if (sha256 == null) {
      return null;
    }
    String current = expectedHumanSlCompanionSha256();
    if (current.equalsIgnoreCase(sha256)) {
      return current;
    }
    String previous = previousHumanSlCompanionSha256();
    return acceptPrevious && !previous.isEmpty() && previous.equalsIgnoreCase(sha256)
        ? previous
        : null;
  }

  private static String expectedKatagoExecutableSha256(KataGoAssetCatalog.Asset asset) {
    String override = katagoExecutableSha256OverrideForTests;
    return override == null ? asset.executableSha256() : override;
  }

  private static boolean isWindowsPlatform() {
    String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    return !osName.contains("darwin") && osName.contains("win");
  }

  public static final class NvidiaRuntimeStatus {
    public final boolean applicable;
    public final boolean ready;
    public final Path enginePath;
    public final Path runtimeDir;
    public final List<String> missingDlls;
    public final long downloadBytes;
    public final String detailText;
    public final String backend;
    public final String checkedScope;
    public final boolean verifiedStaticZlib;
    public final java.time.Instant checkedAt;
    public final boolean readError;

    private NvidiaRuntimeStatus(
        boolean applicable,
        boolean ready,
        Path enginePath,
        Path runtimeDir,
        List<String> missingDlls,
        long downloadBytes,
        String detailText,
        String backend,
        String checkedScope,
        boolean verifiedStaticZlib,
        boolean readError) {
      this.applicable = applicable;
      this.ready = ready;
      this.enginePath = enginePath;
      this.runtimeDir = runtimeDir;
      this.missingDlls = List.copyOf(missingDlls);
      this.downloadBytes = downloadBytes;
      this.detailText = detailText;
      this.backend = backend;
      this.checkedScope = checkedScope;
      this.verifiedStaticZlib = verifiedStaticZlib;
      this.checkedAt = java.time.Instant.now();
      this.readError = readError;
    }
  }

  public static final class TensorRtInstallStatus {
    public static final String MISSING_GPU_DETECTION = "gpu-detection";
    public static final String MISSING_NVIDIA_GPU = "nvidia-gpu";
    public static final String MISSING_RUNTIME = "runtime";
    public static final String MISSING_COMPANION = "companion";
    public static final String MISSING_ENGINE = "engine";
    public static final String MISSING_ENGINE_STALE = "engine-stale";
    public static final String MISSING_WEIGHT = "weight";
    public static final String MISSING_GTP_CONFIG = "gtp-config";

    public final boolean applicable;
    public final boolean downloaded;
    public final boolean installed;
    public final boolean active;
    public final Path enginePath;
    public final Path runtimeDir;
    public final long downloadBytes;
    public final String detailText;
    public final NvidiaGpuDetector.DetectionResult gpuDetection;
    public final NvidiaGpuDetector.TensorRtRecommendation gpuRecommendation;
    public final String gpuRecommendationText;
    public final boolean gpuDetectionComplete;
    public final boolean gpuDetected;
    public final boolean hardwareEligible;
    public final boolean platformSupported;
    public final boolean managedTargetAvailable;
    public final boolean runtimeReady;
    public final boolean companionReady;
    public final boolean enginePresent;
    public final boolean engineCurrent;
    public final boolean profileActive;
    public final boolean repairable;
    public final boolean activatable;
    public final List<String> activationMissingItems;

    private TensorRtInstallStatus(
        boolean applicable,
        boolean downloaded,
        boolean installed,
        boolean active,
        Path enginePath,
        Path runtimeDir,
        long downloadBytes,
        String detailText,
        NvidiaGpuDetector.DetectionResult gpuDetection,
        NvidiaGpuDetector.TensorRtRecommendation gpuRecommendation,
        String gpuRecommendationText,
        boolean gpuDetectionComplete,
        boolean gpuDetected,
        boolean hardwareEligible,
        boolean platformSupported,
        boolean managedTargetAvailable,
        boolean runtimeReady,
        boolean companionReady,
        boolean enginePresent,
        boolean engineCurrent,
        boolean profileActive,
        boolean repairable,
        boolean activatable,
        List<String> activationMissingItems) {
      this.applicable = applicable;
      this.downloaded = downloaded;
      this.installed = installed;
      this.active = active;
      this.enginePath = enginePath;
      this.runtimeDir = runtimeDir;
      this.downloadBytes = downloadBytes;
      this.detailText = detailText;
      this.gpuDetection = gpuDetection;
      this.gpuRecommendation =
          gpuRecommendation == null
              ? NvidiaGpuDetector.TensorRtRecommendation.UNKNOWN
              : gpuRecommendation;
      this.gpuRecommendationText = gpuRecommendationText == null ? "" : gpuRecommendationText;
      this.gpuDetectionComplete = gpuDetectionComplete;
      this.gpuDetected = gpuDetected;
      this.hardwareEligible = hardwareEligible;
      this.platformSupported = platformSupported;
      this.managedTargetAvailable = managedTargetAvailable;
      this.runtimeReady = runtimeReady;
      this.companionReady = companionReady;
      this.enginePresent = enginePresent;
      this.engineCurrent = engineCurrent;
      this.profileActive = profileActive;
      this.repairable = repairable;
      this.activatable = activatable;
      this.activationMissingItems =
          activationMissingItems == null ? List.of() : List.copyOf(activationMissingItems);
    }
  }

  public static final class TensorRtActivationException extends IOException {
    public final List<String> missingItems;

    private TensorRtActivationException(List<String> missingItems) {
      super(
          String.format(
              resource(
                  "AutoSetup.tensorRtActivationBlocked",
                  "TensorRT is not ready to enable. Missing: %s"),
              missingItems == null || missingItems.isEmpty()
                  ? ""
                  : String.join(", ", missingItems)));
      this.missingItems = missingItems == null ? List.of() : List.copyOf(missingItems);
    }
  }

  public enum TensorRtFailureKind {
    MISSING_RUNTIME,
    MISSING_COMPANION,
    MISSING_RUNTIME_AND_COMPANION,
    MISSING_ENGINE,
    MISSING_COMPONENTS
  }

  public static final class TensorRtRepairContext {
    public final Path failedExecutable;
    public final String originalCommand;
    public final TensorRtFailureKind failureKind;
    public final List<String> missingItems;
    public final boolean repairable;
    public final String displayMessage;

    public static TensorRtRepairContext of(
        Path failedExecutable,
        String originalCommand,
        TensorRtFailureKind failureKind,
        List<String> missingItems,
        boolean repairable,
        String displayMessage) {
      return new TensorRtRepairContext(
          failedExecutable, originalCommand, failureKind, missingItems, repairable, displayMessage);
    }

    private TensorRtRepairContext(
        Path failedExecutable,
        String originalCommand,
        TensorRtFailureKind failureKind,
        List<String> missingItems,
        boolean repairable,
        String displayMessage) {
      this.failedExecutable = failedExecutable;
      this.originalCommand = originalCommand == null ? "" : originalCommand;
      this.failureKind = failureKind;
      this.missingItems = missingItems == null ? List.of() : List.copyOf(missingItems);
      this.repairable = repairable;
      this.displayMessage = displayMessage == null ? "" : displayMessage;
    }
  }

  public static final class TensorRtRuntimeException extends IOException {
    public final TensorRtRepairContext context;

    public TensorRtRuntimeException(TensorRtRepairContext context) {
      super(context == null ? "" : context.displayMessage);
      this.context = context;
    }
  }

  public static final class TensorRtTargetInvalidException extends IOException {
    private TensorRtTargetInvalidException(String message) {
      super(message);
    }
  }

  public static final class TensorRtRepairSession {
    private TensorRtRepairContext context;

    public void apply(TensorRtRepairContext context) {
      this.context = context;
    }

    public TensorRtRepairContext context() {
      return context;
    }

    public boolean isDirected() {
      return context != null;
    }

    public int setupSectionIndex() {
      return context == null ? 0 : 3;
    }

    public void clear() {
      context = null;
    }

    public void clearAfterSuccessfulRepair() {
      clear();
    }

    public void clearAfterClose() {
      clear();
    }

    public void clearAfterChooseOtherEngine() {
      clear();
    }

    public boolean clearIfTargetInvalid() {
      if (context == null) {
        return false;
      }
      if (isValidDirectedTensorRtTarget(context)) {
        return false;
      }
      clear();
      return true;
    }
  }

  static final class TensorRtInstallSpec {
    final Path targetEngineDir;
    final Path targetEnginePath;
    final String katagoUrl;
    final String katagoSha256;
    final long katagoSizeBytes;
    final long totalDownloadBytes;
    final int runtimePackageCount;
    final boolean companionDownloadNeeded;
    final String companionUrl;
    final String companionSha256;
    final long companionSizeBytes;

    private TensorRtInstallSpec(
        Path targetEngineDir,
        Path targetEnginePath,
        String katagoUrl,
        String katagoSha256,
        long katagoSizeBytes,
        long totalDownloadBytes,
        int runtimePackageCount,
        boolean companionDownloadNeeded,
        String companionUrl,
        String companionSha256,
        long companionSizeBytes) {
      this.targetEngineDir = targetEngineDir;
      this.targetEnginePath = targetEnginePath;
      this.katagoUrl = katagoUrl;
      this.katagoSha256 = katagoSha256;
      this.katagoSizeBytes = katagoSizeBytes;
      this.totalDownloadBytes = totalDownloadBytes;
      this.runtimePackageCount = runtimePackageCount;
      this.companionDownloadNeeded = companionDownloadNeeded;
      this.companionUrl = companionUrl;
      this.companionSha256 = companionSha256;
      this.companionSizeBytes = companionSizeBytes;
    }
  }

  public static final class BenchmarkResult {
    public final int recommendedThreads;
    public final int currentThreads;
    public final String backendLabel;
    public final String summary;
    public final long completedAtMillis;
    public final String topologyLabel;
    public final int nnServerThreadsPerModel;
    public final int maxBatchSize;
    public final double visitsPerSecond;
    public final double nnEvalsPerSecond;
    public final double averageBatchSize;
    public final KataGoBenchmarkSettings measuredSettings;
    private final KataGoTuningProfile tuningProfile;

    private BenchmarkResult(
        int recommendedThreads,
        int currentThreads,
        String backendLabel,
        String summary,
        long completedAtMillis) {
      this(
          recommendedThreads,
          currentThreads,
          backendLabel,
          summary,
          completedAtMillis,
          "",
          0,
          0,
          0.0,
          0.0,
          0.0,
          null,
          null);
    }

    private BenchmarkResult(
        int recommendedThreads,
        int currentThreads,
        String backendLabel,
        String summary,
        long completedAtMillis,
        String topologyLabel,
        int nnServerThreadsPerModel,
        int maxBatchSize,
        double visitsPerSecond,
        double nnEvalsPerSecond,
        double averageBatchSize,
        KataGoTuningProfile tuningProfile,
        KataGoBenchmarkSettings measuredSettings) {
      this.recommendedThreads = recommendedThreads;
      this.currentThreads = currentThreads;
      this.backendLabel = backendLabel;
      this.summary = summary;
      this.completedAtMillis = completedAtMillis;
      this.topologyLabel = topologyLabel == null ? "" : topologyLabel;
      this.nnServerThreadsPerModel = Math.max(0, nnServerThreadsPerModel);
      this.maxBatchSize = Math.max(0, maxBatchSize);
      this.visitsPerSecond = Math.max(0.0, visitsPerSecond);
      this.nnEvalsPerSecond = Math.max(0.0, nnEvalsPerSecond);
      this.averageBatchSize = Math.max(0.0, averageBatchSize);
      this.tuningProfile = tuningProfile;
      this.measuredSettings = measuredSettings;
    }

    public boolean hasMeasuredRecommendation() {
      return measuredSettings != null
          && measuredSettings.matchesRecommendation(
              recommendedThreads, nnServerThreadsPerModel, maxBatchSize)
          && Double.isFinite(visitsPerSecond)
          && visitsPerSecond > 0.0;
    }
  }

  /** A one-shot benchmark of a frozen, persisted engine entry. */
  public static final class BenchmarkTarget {
    public final String entryId;
    public final String name;
    public final String command;
    public final SetupSnapshot snapshot;
    private volatile JSONObject environment;
    private final CudaKernelOptions.Choice kernelChoice;
    private final long sourceRevision;
    private final boolean initialSetup;
    private final AtomicBoolean started = new AtomicBoolean();
    private final Leelaz runningEngine;
    private final long incarnation;
    private final EngineManager manager;
    private final boolean useJavaSsh;

    private BenchmarkTarget(EngineData entry, SetupSnapshot snapshot, boolean initialSetup)
        throws IOException {
      this.entryId = entry.id;
      this.name = entry.name;
      this.command = entry.commands;
      this.snapshot = snapshot;
      // Captured once: the benchmark command and the environment saved with its result share it,
      // even if KataGo Auto Setup changes the switch while this benchmark waits to start. The
      // environment is recorded again once the benchmark has decided INT8 (see
      // recordResolvedEnvironment), so a result is saved with the kernels it measured.
      this.kernelChoice = CudaKernelOptions.Choice.current();
      this.environment = EngineThreadPolicy.environment(snapshot, kernelChoice);
      this.sourceRevision = entry.threadPolicy.optLong("sourceRevision");
      this.initialSetup = initialSetup && entry.threadPolicy.optBoolean("initialSetup", false);
      this.manager = Lizzie.engineManager;
      this.useJavaSsh = entry.useJavaSSH;
      Leelaz running = null;
      if (manager != null) {
        for (Leelaz engine : manager.engineList) {
          if (engine != null && entry.id.equals(engine.savedEntryId)) {
            running = engine;
            break;
          }
        }
      }
      this.runningEngine = running;
      this.incarnation = running == null ? -1 : running.trackingStreamIncarnation();
    }

    private void recordResolvedEnvironment(CudaKernelOptions.Choice resolved) throws IOException {
      this.environment = EngineThreadPolicy.environment(snapshot, resolved);
    }
  }

  private static final java.util.concurrent.atomic.AtomicReference<BenchmarkTarget>
      activeEntryBenchmark = new java.util.concurrent.atomic.AtomicReference<>();

  public static BenchmarkTarget captureBenchmarkTarget(SetupSnapshot snapshot, boolean initialSetup)
      throws IOException {
    if (snapshot == null) throw new IOException(EngineThreadPolicy.message("selectTarget"));
    synchronized (Utils.class) {
      ArrayList<EngineData> entries;
      try {
        entries = Utils.normalizeEngineSettings();
      } catch (java.io.UncheckedIOException failure) {
        throw failure.getCause();
      }
      EngineData target = null;
      for (EngineData entry : entries) {
        if (!snapshot.savedEntryId.isBlank()) {
          if (entry.id.equals(snapshot.savedEntryId)) {
            target = entry;
            break;
          }
        } else if (EngineThreadPolicy.isLocalKataGoCommand(entry.commands, entry.useJavaSSH)) {
          SetupSnapshot candidate = KataGoAutoSetupHelper.inspectSavedEngine(entry);
          if (candidate != null
              && java.util.Objects.equals(candidate.enginePath, snapshot.enginePath)
              && java.util.Objects.equals(candidate.gtpConfigPath, snapshot.gtpConfigPath)
              && java.util.Objects.equals(candidate.activeWeightPath, snapshot.activeWeightPath)
              && (snapshot.discovery == null
                  || snapshot.discovery.sourceCommand.isBlank()
                  || snapshot.discovery.sourceCommand.equals(entry.commands))) {
            if (target != null) throw new IOException(EngineThreadPolicy.message("selectTarget"));
            target = entry;
          }
        }
      }
      if (target == null) throw new IOException(EngineThreadPolicy.message("selectTarget"));
      SetupSnapshot saved = KataGoAutoSetupHelper.inspectSavedEngine(target);
      validateBenchmarkSnapshot(saved);
      if (!snapshot.sourceArguments.isEmpty()
          && (!target.commands.trim().equals(snapshot.discovery.sourceCommand)
              || !saved.sourceArguments.equals(snapshot.sourceArguments)
              || !saved.executionDirectory.equals(snapshot.executionDirectory))) {
        throw new IOException(EngineThreadPolicy.message("environmentChanged"));
      }
      if (!java.util.Objects.equals(saved.enginePath, snapshot.enginePath)
          || !java.util.Objects.equals(saved.gtpConfigPath, snapshot.gtpConfigPath)
          || !java.util.Objects.equals(saved.activeWeightPath, snapshot.activeWeightPath)) {
        throw new IOException(EngineThreadPolicy.message("selectTarget"));
      }
      try {
        return new BenchmarkTarget(target, saved, initialSetup);
      } catch (IOException failure) {
        throw protectBenchmarkFailure(saved, failure);
      }
    }
  }

  private static final class AnalysisThreadProfile {
    public final int numAnalysisThreads;
    public final int numSearchThreadsPerAnalysisThread;

    private AnalysisThreadProfile(int numAnalysisThreads, int numSearchThreadsPerAnalysisThread) {
      this.numAnalysisThreads = numAnalysisThreads;
      this.numSearchThreadsPerAnalysisThread = numSearchThreadsPerAnalysisThread;
    }
  }

  private static final class RuntimePackageSpec {
    private final String displayName;
    private final String version;
    private final String url;
    private final String sha256;
    private final long sizeBytes;
    private final String key;

    private RuntimePackageSpec(
        String displayName, String version, String url, String sha256, long sizeBytes, String key) {
      this.displayName = displayName;
      this.version = version;
      this.url = url;
      this.sha256 = sha256;
      this.sizeBytes = sizeBytes;
      this.key = key;
    }

    private String fileName() {
      int slash = url.lastIndexOf('/');
      return slash >= 0 ? url.substring(slash + 1) : key + ".zip";
    }
  }

  static final class NvidiaMirrorProbeResult {
    final String host;
    final long bytesRead;
    final long elapsedMillis;
    final String errorMessage;

    NvidiaMirrorProbeResult(String host, long bytesRead, long elapsedMillis, String errorMessage) {
      this.host = host;
      this.bytesRead = Math.max(0L, bytesRead);
      this.elapsedMillis = Math.max(1L, elapsedMillis);
      this.errorMessage = errorMessage;
    }

    boolean isUsable() {
      return bytesRead > 0L && Utils.isBlank(errorMessage);
    }

    long bytesPerSecond() {
      return isUsable() ? (bytesRead * 1000L) / elapsedMillis : 0L;
    }
  }

  private static final class IncompleteRuntimePackageDownloadException extends IOException {
    private IncompleteRuntimePackageDownloadException(String message) {
      super(message);
    }
  }

  private static final class CorruptRuntimePackageDownloadException extends IOException {
    private CorruptRuntimePackageDownloadException(String message) {
      super(message);
    }
  }

  private static final class BootstrapDialog extends JDialog {
    private final JLabel statusLabel = new JLabel();
    private final JProgressBar progressBar = new JProgressBar();
    private final javax.swing.JButton cancelButton = new javax.swing.JButton();
    private long firstMeasuredAtMillis = 0L;

    private BootstrapDialog(Window owner, DownloadSession session) {
      super(owner);
      setModal(true);
      setTitle(resource("AutoSetup.nvidiaBootstrapTitle", "Preparing NVIDIA acceleration"));
      setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
      setResizable(false);

      JPanel content = new JPanel(new BorderLayout(0, 10));
      content.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));
      setContentPane(content);

      JLabel description =
          new JLabel(
              "<html>"
                  + resource(
                          "AutoSetup.nvidiaBootstrapDescription",
                          "KG-next is checking the bundled NVIDIA files in your package."
                              + " If files are missing, reinstall the NVIDIA package.")
                      .replace("\n", "<br>")
                  + "</html>");
      content.add(description, BorderLayout.NORTH);

      statusLabel.setText(
          resource("AutoSetup.installingNvidiaRuntime", "Preparing NVIDIA runtime..."));
      content.add(statusLabel, BorderLayout.CENTER);

      JPanel southPanel = new JPanel(new BorderLayout(0, 10));
      progressBar.setStringPainted(true);
      progressBar.setIndeterminate(true);
      southPanel.add(progressBar, BorderLayout.CENTER);

      JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
      cancelButton.setText(resource("AutoSetup.stopDownload", "Stop download"));
      cancelButton.addActionListener(e -> session.cancel());
      buttonPanel.add(cancelButton);
      southPanel.add(buttonPanel, BorderLayout.SOUTH);
      content.add(southPanel, BorderLayout.SOUTH);

      setMinimumSize(new Dimension(560, 170));
      pack();
      setLocationRelativeTo(owner);
    }

    private void updateProgress(String statusText, long downloadedBytes, long totalBytes) {
      statusLabel.setText(statusText);
      if (totalBytes > 0) {
        long now = System.currentTimeMillis();
        if (downloadedBytes > 0 && firstMeasuredAtMillis <= 0L) {
          firstMeasuredAtMillis = now;
        }
        progressBar.setIndeterminate(false);
        progressBar.setMaximum(1000);
        progressBar.setValue((int) Math.min(1000, (downloadedBytes * 1000L) / totalBytes));
        String etaText = "";
        if (firstMeasuredAtMillis > 0L && downloadedBytes > 0 && downloadedBytes < totalBytes) {
          long elapsedMillis = Math.max(1000L, now - firstMeasuredAtMillis);
          long bytesPerSecond = Math.max(1L, (downloadedBytes * 1000L) / elapsedMillis);
          long remainingMillis =
              Math.max(0L, ((totalBytes - downloadedBytes) * 1000L) / bytesPerSecond);
          etaText = "  ETA " + formatDuration(remainingMillis);
        }
        progressBar.setString(
            statusText
                + "  "
                + Math.min(100, (downloadedBytes * 100L) / totalBytes)
                + "%  "
                + formatBytes(downloadedBytes)
                + " / "
                + formatBytes(totalBytes)
                + etaText);
      } else if (downloadedBytes > 0) {
        progressBar.setIndeterminate(true);
        progressBar.setString(statusText + "  " + formatBytes(downloadedBytes));
      } else {
        progressBar.setIndeterminate(true);
        progressBar.setString(statusText);
      }
    }
  }

  public static Path resolveCommandExecutable(List<String> commands) {
    return commands == null || commands.isEmpty()
        ? null
        : KataGoEngineLocation.configuredExecutable(commands.get(0));
  }

  /**
   * Select the engine for a local launch. When PATH includes a bundle, pin the first executable
   * even if it is external. Failure to start it must not silently switch INT8 policy.
   */
  public static Path pinBundledExecutable(CommandLaunchHelper.LaunchSpec launch) {
    return pinBundledExecutable(launch.getCommandParts(), launch.getWorkingDirectory());
  }

  public static Path pinBundledExecutable(ProcessBuilder builder) {
    return pinBundledExecutable(builder.command(), builder.directory());
  }

  private static Path pinBundledExecutable(List<String> command, File directory) {
    Path executable =
        KataGoEngineLocation.resolveExecutable(
            command, directory, Config::isBundledKataGoExecutable);
    if (Config.isBundledKataGoExecutable(executable)) {
      command.set(0, executable.toString());
    }
    return executable;
  }

  public static boolean isNvidiaBundledPath(Path enginePath) {
    return resolveNvidiaBackend(enginePath) != null;
  }

  public static boolean isBundledNvidiaCommand(String engineCommand) {
    if (engineCommand == null || engineCommand.trim().isEmpty()) {
      return false;
    }
    try {
      Path executable = resolveCommandExecutable(Utils.splitCommand(engineCommand));
      return Config.isBundledKataGoExecutable(executable) && isNvidiaBundledPath(executable);
    } catch (RuntimeException e) {
      return false;
    }
  }

  public static boolean isBundledTensorRtPath(Path enginePath) {
    return isWindowsPlatform()
        && enginePath != null
        && Config.isBundledKataGoExecutable(enginePath)
        && isTensorRtBackend(resolveNvidiaBackend(enginePath));
  }

  public static boolean isBundledTensorRtCommand(String engineCommand) {
    if (engineCommand == null || engineCommand.trim().isEmpty()) {
      return false;
    }
    try {
      return isBundledTensorRtPath(resolveCommandExecutable(Utils.splitCommand(engineCommand)));
    } catch (RuntimeException e) {
      return false;
    }
  }

  public static boolean isBundledOpenClPath(Path enginePath) {
    if (!isWindowsPlatform()
        || enginePath == null
        || !Config.isBundledKataGoExecutable(enginePath)
        || resolveNvidiaBackend(enginePath) != null) {
      return false;
    }
    return OPENCL_BACKEND.equals(readEngineBackendMarker(enginePath));
  }

  public static String resolveNvidiaBackend(Path enginePath) {
    String backend = KataGoEngineLocation.nvidiaBackendFromPath(enginePath);
    return backend != null
        ? backend
        : KataGoEngineLocation.nvidiaBackendFromMarker(readEngineBackendMarker(enginePath));
  }

  public static String readEngineBackendMarker(Path enginePath) {
    return KataGoEngineLocation.readBackendMarker(enginePath);
  }

  public static void ensureBundledRuntimeReady(Path enginePath, Window owner) throws IOException {
    ensureBundledRuntimeReady(enginePath, null, owner);
  }

  public static void ensureBundledRuntimeReady(
      Path enginePath, List<String> launchCommand, Window owner) throws IOException {
    ensureBundledRuntimeReady(enginePath, launchCommand, null, owner);
  }

  public static void ensureBundledRuntimeReady(
      Path enginePath, List<String> launchCommand, String originalCommand, Window owner)
      throws IOException {
    ensureBundledRuntimeReady(enginePath, launchCommand, originalCommand, owner, null);
  }

  /** Checks with the CUDA kernel switches as saved now; a launch passes its own choice. */
  public static void ensureBundledRuntimeReady(
      Path enginePath,
      List<String> launchCommand,
      String originalCommand,
      Window owner,
      java.util.function.Consumer<NvidiaRuntimeStatus> observation)
      throws IOException {
    ensureBundledRuntimeReady(
        enginePath,
        launchCommand,
        originalCommand,
        owner,
        observation,
        CudaKernelOptions.Choice.current());
  }

  /**
   * As above, for a launch that fixed its CUDA kernel switches before this check, so the CUDA
   * compatibility probe tests the kernel that launch will use. Pass the same choice to
   * prepareBundledLaunchCommand.
   */
  public static void ensureBundledRuntimeReady(
      Path enginePath,
      List<String> launchCommand,
      String originalCommand,
      Window owner,
      java.util.function.Consumer<NvidiaRuntimeStatus> observation,
      CudaKernelOptions.Choice kernelChoice)
      throws IOException {
    ensureBundledRuntimeReady(
        enginePath,
        launchCommand,
        originalCommand,
        owner,
        observation,
        kernelChoice,
        () -> false,
        process -> {});
  }

  /**
   * As above, for a launch that application exit can cancel. Each GPU query or CUDA probe child
   * goes to {@code started} as it starts, so its owner can wait for the child's exit.
   */
  public static void ensureBundledRuntimeReady(
      Path enginePath,
      List<String> launchCommand,
      String originalCommand,
      Window owner,
      java.util.function.Consumer<NvidiaRuntimeStatus> observation,
      CudaKernelOptions.Choice kernelChoice,
      BooleanSupplier cancelled,
      java.util.function.Consumer<Process> started)
      throws IOException {
    throwIfCompatibilityProbeCancelled(cancelled);
    try {
      NvidiaRuntimeStatus status = inspectNvidiaRuntime(enginePath, cancelled);
      throwIfRuntimeInspectionCancelled(cancelled);
      if (observation != null) observation.accept(status);
      TensorRtRepairContext context =
          inspectTensorRtStartupFailure(
              enginePath, launchCommand, originalCommand, false, cancelled);
      throwIfRuntimeInspectionCancelled(cancelled);
      if (context != null) {
        throw new TensorRtRuntimeException(context);
      }
      if (!status.applicable) {
        return;
      }
      if (!status.ready) {
        throw new IOException(buildMissingRuntimeMessage(status));
      }
      ensureCudaDriverCompatibility(enginePath, launchCommand, kernelChoice, cancelled, started);
    } catch (CancellationException cancellation) {
      // Provenance helpers treat IO failures as missing files. Cancellation must bypass that
      // fallback, then retain this launch API's checked cancellation result.
      InterruptedIOException failure = new InterruptedIOException(cancellation.getMessage());
      failure.initCause(cancellation);
      throw failure;
    }
  }

  public static boolean offersTensorRtRepairAction(Throwable error) {
    return error instanceof TensorRtRuntimeException
        && ((TensorRtRuntimeException) error).context != null
        && ((TensorRtRuntimeException) error).context.repairable;
  }

  public static TensorRtRepairContext inspectTensorRtStartupFailure(
      Path enginePath, String originalCommand) {
    return inspectTensorRtStartupFailure(enginePath, null, originalCommand);
  }

  public static TensorRtRepairContext inspectTensorRtStartupFailure(
      Path enginePath, List<String> launchCommand, String originalCommand) {
    return inspectTensorRtStartupFailure(
        enginePath, launchCommand, originalCommand, false, () -> false);
  }

  public static TensorRtRepairContext inspectHumanSlTensorRtStartupFailure(String analysisCommand) {
    if (analysisCommand == null || analysisCommand.trim().isEmpty()) {
      return null;
    }
    String command = analysisCommand.trim();
    List<String> parts = Utils.splitCommand(command);
    return inspectHumanSlTensorRtStartupFailure(resolveCommandExecutable(parts), parts, command);
  }

  public static TensorRtRepairContext inspectHumanSlTensorRtStartupFailure(
      Path enginePath, List<String> launchCommand, String originalCommand) {
    return inspectTensorRtStartupFailure(
        enginePath, launchCommand, originalCommand, true, () -> false);
  }

  /**
   * An ordinary launch runs only the TensorRT engine, so it needs only that engine's runtime. AI
   * Coach launches the packaged companion, so it also needs the companion, the companion's runtime
   * and a complete install.
   */
  private static TensorRtRepairContext inspectTensorRtStartupFailure(
      Path enginePath,
      List<String> launchCommand,
      String originalCommand,
      boolean aiCoach,
      BooleanSupplier cancelled) {
    throwIfRuntimeInspectionCancelled(cancelled);
    if (!isWindowsPlatform() || enginePath == null) {
      return null;
    }
    String backend = resolveNvidiaBackend(enginePath);
    if (!isTensorRtBackend(backend)) {
      return null;
    }
    NvidiaRuntimeStatus runtime =
        aiCoach
            ? inspectTensorRtLaunchRuntime(enginePath, cancelled)
            : inspectNvidiaRuntime(enginePath, cancelled);
    List<String> missingItems = new ArrayList<String>();
    if (!runtime.ready) {
      missingItems.add(TensorRtInstallStatus.MISSING_RUNTIME);
    }
    if (aiCoach) {
      if (!hasUsablePackagedHumanSlCompanion(enginePath, cancelled)) {
        missingItems.add(TensorRtInstallStatus.MISSING_COMPANION);
      }
      if (!Files.isRegularFile(enginePath)) {
        missingItems.add(TensorRtInstallStatus.MISSING_ENGINE);
      } else if (!isCurrentTensorRtEngineBinary(enginePath, cancelled)) {
        missingItems.add(TensorRtInstallStatus.MISSING_ENGINE_STALE);
      }
    }
    if (missingItems.isEmpty()) {
      return null;
    }
    Path canonical = canonicalizeExistingPath(enginePath);
    return new TensorRtRepairContext(
        canonical,
        resolveOriginalCommand(enginePath, launchCommand, originalCommand),
        tensorRtFailureKind(missingItems),
        missingItems,
        isManagedTensorRtTarget(canonical),
        tensorRtStartupDisplayMessage(runtime, missingItems));
  }

  private static TensorRtFailureKind tensorRtFailureKind(List<String> missingItems) {
    boolean runtime = missingItems.contains(TensorRtInstallStatus.MISSING_RUNTIME);
    boolean companion = missingItems.contains(TensorRtInstallStatus.MISSING_COMPANION);
    boolean engine =
        missingItems.contains(TensorRtInstallStatus.MISSING_ENGINE)
            || missingItems.contains(TensorRtInstallStatus.MISSING_ENGINE_STALE);
    int groups = (runtime ? 1 : 0) + (companion ? 1 : 0) + (engine ? 1 : 0);
    if (groups > 1) {
      if (runtime && companion && !engine) {
        return TensorRtFailureKind.MISSING_RUNTIME_AND_COMPANION;
      }
      return TensorRtFailureKind.MISSING_COMPONENTS;
    }
    if (runtime) {
      return TensorRtFailureKind.MISSING_RUNTIME;
    }
    if (companion) {
      return TensorRtFailureKind.MISSING_COMPANION;
    }
    return TensorRtFailureKind.MISSING_ENGINE;
  }

  private static String tensorRtStartupDisplayMessage(
      NvidiaRuntimeStatus runtime, List<String> missingItems) {
    if (runtime != null && !runtime.ready) {
      return buildMissingRuntimeMessage(runtime);
    }
    if (missingItems.contains(TensorRtInstallStatus.MISSING_COMPANION)) {
      return tensorRtCompanionMissingMessage();
    }
    return resource(
        "HumanSlGame.error.tensorRtEngineIncomplete",
        "AI Coach cannot start because the managed TensorRT engine is incomplete. Open Auto Setup"
            + " to repair it.");
  }

  private static String resolveOriginalCommand(
      Path enginePath, List<String> launchCommand, String originalCommand) {
    if (originalCommand != null && !originalCommand.trim().isEmpty()) {
      return originalCommand;
    }
    if (launchCommand != null && !launchCommand.isEmpty()) {
      return String.join(" ", launchCommand);
    }
    return enginePath == null ? "" : enginePath.toString();
  }

  private static Path canonicalizeExistingPath(Path path) {
    if (path == null) {
      return null;
    }
    try {
      if (Files.exists(path)) {
        return path.toRealPath();
      }
    } catch (IOException ignored) {
    }
    return path.toAbsolutePath().normalize();
  }

  static boolean isManagedTensorRtTarget(Path enginePath) {
    if (!isWindowsPlatform() || enginePath == null) {
      return false;
    }
    Path canonical = canonicalizeExistingPath(enginePath);
    if (!isBundledTensorRtPath(canonical) && !isBundledTensorRtPath(enginePath)) {
      return false;
    }
    return managedTensorRtRootFor(canonical) != null;
  }

  private static Path managedTensorRtRootFor(Path enginePath) {
    if (enginePath == null) {
      return null;
    }
    Path engineDir = enginePath.toAbsolutePath().normalize().getParent();
    if (engineDir == null) {
      return null;
    }
    try {
      if (Files.exists(engineDir)) {
        engineDir = engineDir.toRealPath();
      }
    } catch (IOException ignored) {
    }
    for (Path root : managedInstallRoots()) {
      Path tensorRt = tensorRtEngineDir(root, NVIDIA_TRT_ENGINE_DIR);
      Path tensorRt50 = tensorRtEngineDir(root, NVIDIA50_TRT_ENGINE_DIR);
      if (isSameOrUnder(engineDir, tensorRt) || isSameOrUnder(engineDir, tensorRt50)) {
        return root.toAbsolutePath().normalize();
      }
    }
    return null;
  }

  private static List<Path> managedInstallRoots() {
    LinkedHashSet<Path> roots = new LinkedHashSet<Path>();
    if (Lizzie.config != null) {
      roots.add(Lizzie.config.getRuntimeWorkDirectory().toPath().toAbsolutePath().normalize());
    }
    roots.add(Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().normalize());
    return new ArrayList<Path>(roots);
  }

  private static boolean isSameOrUnder(Path candidate, Path root) {
    if (candidate == null || root == null) {
      return false;
    }
    Path normalizedCandidate = realOrNormalized(candidate);
    Path normalizedRoot = realOrNormalized(root);
    return normalizedCandidate.equals(normalizedRoot)
        || normalizedCandidate.startsWith(normalizedRoot);
  }

  private static Path realOrNormalized(Path path) {
    if (path == null) {
      return null;
    }
    try {
      if (Files.exists(path)) {
        return path.toRealPath();
      }
    } catch (IOException ignored) {
    }
    return path.toAbsolutePath().normalize();
  }

  public static boolean isValidDirectedTensorRtTarget(TensorRtRepairContext context) {
    return context != null && isValidDirectedTensorRtTarget(context.failedExecutable);
  }

  public static boolean isValidDirectedTensorRtTarget(Path enginePath) {
    if (!isWindowsPlatform() || enginePath == null) {
      return false;
    }
    try {
      if (!Files.isRegularFile(enginePath)) {
        return false;
      }
      Path canonical = enginePath.toRealPath();
      if (!Files.isRegularFile(canonical)) {
        return false;
      }
      if (!isManagedTensorRtTarget(canonical)) {
        return false;
      }
      return isTensorRtBackend(resolveNvidiaBackend(canonical));
    } catch (IOException e) {
      return false;
    }
  }

  public static void requireValidDirectedTensorRtTarget(TensorRtRepairContext context)
      throws TensorRtTargetInvalidException {
    if (!isValidDirectedTensorRtTarget(context)) {
      throw new TensorRtTargetInvalidException(
          resource(
              "AutoSetup.tensorRtTargetStale",
              "The failed TensorRT target is no longer valid. Directed repair was cleared."));
    }
  }

  private static void ensureCudaDriverCompatibility(
      Path enginePath,
      List<String> launchCommand,
      CudaKernelOptions.Choice kernelChoice,
      BooleanSupplier cancelled,
      java.util.function.Consumer<Process> started)
      throws IOException {
    String backend = resolveNvidiaBackend(enginePath);
    CudaRuntimeProfile profile = cudaRuntimeProfile(enginePath, backend);
    if (profile == null) {
      return;
    }

    String driverVersion;
    try {
      driverVersion = resolveNvidiaDriverVersion(cancelled, started);
    } catch (CancellationException cancellation) {
      InterruptedIOException failure = new InterruptedIOException(cancellation.getMessage());
      failure.initCause(cancellation);
      throw failure;
    }
    NvidiaGpuDetector.CudaCompatibility compatibility =
        cudaDriverCompatibility(enginePath, driverVersion);
    if (compatibility == NvidiaGpuDetector.CudaCompatibility.SUPPORTED) {
      return;
    }
    if (compatibility == NvidiaGpuDetector.CudaCompatibility.UNSUPPORTED) {
      String message =
          profile == CudaRuntimeProfile.CUDA_13_2
              ? resource(
                  "AutoSetup.cuda13DriverTooOld",
                  "NVIDIA driver %s is too old for the CUDA 13.2/cuDNN 9.24 package. Update to"
                      + " driver branch 580 or newer, then verify real neural-network inference.")
              : resource(
                  "AutoSetup.cudaDriverTooOld",
                  "NVIDIA driver %s is too old for the CUDA 12.8 package. Update to 528.33 or"
                      + " newer; 570.65 or newer is recommended.");
      throw new IOException(String.format(message, driverVersion.trim()));
    }

    CudaCompatibilityProbeInputs inputs =
        resolveCudaCompatibilityProbeInputs(enginePath, launchCommand, kernelChoice);
    Path marker = cudaCompatibilityProbeMarker(enginePath);
    String signature = buildCudaCompatibilityProbeSignature(enginePath, inputs, driverVersion);
    try {
      do {
        throwIfCompatibilityProbeCancelled(cancelled);
      } while (!CUDA_COMPATIBILITY_PROBE_LOCK.tryLock(100, TimeUnit.MILLISECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("CUDA compatibility probe interrupted");
    }
    try {
      throwIfCompatibilityProbeCancelled(cancelled);
      if (hasMatchingCudaCompatibilityProbe(marker, signature)) {
        return;
      }
      runCudaCompatibilityInferenceProbe(
          enginePath, inputs, driverVersion, profile, cancelled, started);
      throwIfCompatibilityProbeCancelled(cancelled);
      rememberCudaCompatibilityProbe(marker, signature);
    } finally {
      CUDA_COMPATIBILITY_PROBE_LOCK.unlock();
    }
  }

  /**
   * Decides the INT8 part of {@code kernelChoice} for one launch. Call it once, after
   * ensureBundledRuntimeReady succeeded, and give the result to the launch command, the recorded
   * environment and the launch policy. A broken runtime would also fail an INT8 probe, for reasons
   * that are not INT8's, so the runtime check comes first.
   *
   * <p>Without a probe the decision is off when INT8 was not asked for, cannot apply, was typed
   * into the command, or a gate blocks it. Otherwise it reads the stored probe result or runs the
   * probe once, under the CUDA compatibility probe lock and with the launch's cancellation; every
   * probe child goes to {@code started}. A probe that cannot run leaves INT8 off and the launch
   * goes on; only cancellation is thrown.
   */
  public static CudaKernelOptions.Choice resolveCudaKernelChoice(
      Path enginePath,
      List<String> launchCommand,
      CudaKernelOptions.Choice kernelChoice,
      LaunchPurpose purpose,
      BooleanSupplier cancelled,
      java.util.function.Consumer<Process> started)
      throws InterruptedIOException {
    CudaKernelOptions.Int8Decision decision;
    try {
      decision =
          decideCudaInt8(
              enginePath, launchCommand, kernelChoice, purpose, false, cancelled, started);
    } catch (InterruptedIOException cancelledProbe) {
      throw cancelledProbe;
    } catch (CancellationException cancellation) {
      InterruptedIOException failure = new InterruptedIOException(cancellation.getMessage());
      failure.initCause(cancellation);
      throw failure;
    } catch (IOException | RuntimeException unavailable) {
      decision = CudaKernelOptions.Int8Decision.OFF_UNCONFIRMED;
    }
    if (purpose != null) CudaInt8Support.recordDecision(purpose.name(), decision);
    return kernelChoice.withInt8(decision);
  }

  /** As above, for a launch that application exit does not cancel. */
  public static CudaKernelOptions.Choice resolveCudaKernelChoice(
      Path enginePath,
      List<String> launchCommand,
      CudaKernelOptions.Choice kernelChoice,
      LaunchPurpose purpose)
      throws InterruptedIOException {
    return resolveCudaKernelChoice(
        enginePath, launchCommand, kernelChoice, purpose, () -> false, process -> {});
  }

  /**
   * The INT8 decision from stored state only: the stored probe result, the disable marker and the
   * GPUs this process already detected. It runs no GPU query and no probe, so a check that is not
   * tied to a launch can use it on any thread (see CudaKernelOptions.Choice#currentCached).
   */
  public static CudaKernelOptions.Int8Decision cachedCudaInt8Decision(
      Path enginePath,
      List<String> command,
      CudaKernelOptions.Choice kernelChoice,
      LaunchPurpose purpose) {
    try {
      return decideCudaInt8(
          enginePath, command, kernelChoice, purpose, true, () -> false, process -> {});
    } catch (IOException | RuntimeException unavailable) {
      return CudaKernelOptions.Int8Decision.OFF_UNCHECKED;
    }
  }

  /**
   * The INT8 status line of KataGo Auto Setup: the main engine's decision from stored state only,
   * with the switches as saved now.
   */
  public static CudaKernelOptions.Int8Decision cudaInt8Status(SetupSnapshot snapshot) {
    if (snapshot == null || snapshot.enginePath == null) {
      return CudaKernelOptions.Int8Decision.OFF_UNCHECKED;
    }
    return cachedCudaInt8Decision(
        snapshot.enginePath,
        snapshotSourceCommand(snapshot),
        CudaKernelOptions.Choice.current(),
        LaunchPurpose.MAIN_GTP);
  }

  /** Whether the setup's engine command sets cudaUseCudaGraphs itself, which the graphs box obeys. */
  public static boolean cudaGraphsTypedInSetupCommand(SetupSnapshot snapshot) {
    return snapshot != null
        && CudaKernelOptions.Choice.current()
            .graphsTypedInCommand(snapshotSourceCommand(snapshot));
  }

  /**
   * "Check now / retry" in KataGo Auto Setup: forgets every disable marker and stored probe
   * result, then runs the runtime check and the INT8 decision for the main engine again. Closing
   * the dialog cancels it like a launch (see ensureBundledRuntimeReady).
   */
  public static CudaKernelOptions.Int8Decision recheckCudaInt8(
      SetupSnapshot snapshot, BooleanSupplier cancelled) throws IOException {
    if (snapshot == null || snapshot.enginePath == null) {
      return CudaKernelOptions.Int8Decision.OFF_UNCHECKED;
    }
    CudaInt8Support.clearStoredState();
    List<String> command = snapshotSourceCommand(snapshot);
    CudaKernelOptions.Choice choice = CudaKernelOptions.Choice.current();
    if (isWindowsPlatform() && isNvidiaBundledPath(snapshot.enginePath)) {
      ensureBundledRuntimeReady(
          snapshot.enginePath, command, null, null, null, choice, cancelled, process -> {});
    }
    return resolveCudaKernelChoice(
            snapshot.enginePath,
            command,
            choice,
            LaunchPurpose.MAIN_GTP,
            cancelled,
            process -> {})
        .int8();
  }

  /**
   * The disable-marker key for INT8 failures of {@code enginePath} on the driver and GPUs this
   * process detected, or null before they are known. A launch takes it when it starts with INT8.
   */
  public static String cudaInt8DisableSignature(Path enginePath) {
    return cachedNvidiaHardware()
        .map(
            hardware ->
                CudaInt8Support.disableSignature(enginePath, hardware.driverVersion(), hardware))
        .orElse(null);
  }

  private static CudaKernelOptions.Int8Decision decideCudaInt8(
      Path enginePath,
      List<String> command,
      CudaKernelOptions.Choice choice,
      LaunchPurpose purpose,
      boolean storedOnly,
      BooleanSupplier cancelled,
      java.util.function.Consumer<Process> started)
      throws IOException {
    if (!choice.int8Requested()) return CudaKernelOptions.Int8Decision.OFF_NOT_REQUESTED;
    if (!CudaKernelOptions.isInt8Purpose(purpose) || !CudaKernelOptions.appliesTo(enginePath)) {
      return CudaKernelOptions.Int8Decision.OFF_NOT_APPLICABLE;
    }
    if (choice.int8TypedInCommand(command)) return CudaKernelOptions.Int8Decision.OFF_USER_VALUE;
    if (!isWindowsPlatform()) return CudaKernelOptions.Int8Decision.OFF_PLATFORM;
    CudaInt8Support.Hardware hardware;
    if (storedOnly) {
      Optional<CudaInt8Support.Hardware> cached = cachedNvidiaHardware();
      if (cached.isEmpty()) return CudaKernelOptions.Int8Decision.OFF_UNCHECKED;
      hardware = cached.get();
    } else {
      hardware = resolveNvidiaHardware(cancelled, started);
    }
    CudaKernelOptions.Int8Decision gate = CudaInt8Support.gate(hardware);
    if (gate != null) return gate;
    String disableSignature =
        CudaInt8Support.disableSignature(enginePath, hardware.driverVersion(), hardware);
    if (CudaInt8Support.disableMarker(disableSignature).isPresent()) {
      return CudaKernelOptions.Int8Decision.OFF_FAILED;
    }
    Path modelPath = findCommandPath(command, "-model", "--model", "-weights", "--weights");
    List<Path> configPaths = findCommandPaths(command, "-config", "--config");
    if (!storedOnly && (modelPath == null || configPaths.isEmpty())) {
      try {
        SetupSnapshot snapshot = KataGoAutoSetupHelper.inspectLocalSetup();
        if (modelPath == null) modelPath = snapshot.activeWeightPath;
        if (configPaths.isEmpty() && snapshot.gtpConfigPath != null) {
          configPaths = List.of(snapshot.gtpConfigPath.toAbsolutePath().normalize());
        }
      } catch (RuntimeException ignored) {
      }
    }
    if (modelPath == null
        || !Files.isRegularFile(modelPath)
        || configPaths.isEmpty()
        || !configPaths.stream().allMatch(Files::isRegularFile)) {
      return storedOnly
          ? CudaKernelOptions.Int8Decision.OFF_UNCHECKED
          : CudaKernelOptions.Int8Decision.OFF_UNCONFIRMED;
    }
    modelPath = modelPath.toAbsolutePath().normalize();
    // KataGo applies every -config in order and reads the files they include, so the probe runs
    // with all of them and its key changes when any of them changes.
    List<Path> configFiles;
    try {
      configFiles = KataGoMeasuredFingerprint.configFiles(configPaths, cancelled);
    } catch (IOException unreadable) {
      return storedOnly
          ? CudaKernelOptions.Int8Decision.OFF_UNCHECKED
          : CudaKernelOptions.Int8Decision.OFF_UNCONFIRMED;
    }
    CudaCompatibilityProbeInputs probe;
    try {
      probe = cudaInt8ProbeInputs(enginePath, modelPath, configPaths, command, choice, purpose);
    } catch (IllegalArgumentException unreadable) {
      // KG-next cannot tell what KataGo would read from this command, so no probe can test it.
      return storedOnly
          ? CudaKernelOptions.Int8Decision.OFF_UNCHECKED
          : CudaKernelOptions.Int8Decision.OFF_UNCONFIRMED;
    }
    boolean expectGraphs = choice.int8ExpectsGraphs(command);
    String signature =
        CudaInt8Support.probeSignature(
            enginePath,
            modelPath,
            configFiles,
            hardware.driverVersion(),
            hardware,
            probe.overrides);
    Optional<CudaInt8Support.StoredProbe> stored = CudaInt8Support.storedProbe(signature);
    if (stored.isPresent()) return stored.get().verdict().decision();
    if (storedOnly) return CudaKernelOptions.Int8Decision.OFF_UNCHECKED;

    try {
      do {
        throwIfCompatibilityProbeCancelled(cancelled);
      } while (!CUDA_COMPATIBILITY_PROBE_LOCK.tryLock(100, TimeUnit.MILLISECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("CUDA INT8 probe interrupted");
    }
    try {
      throwIfCompatibilityProbeCancelled(cancelled);
      // Another launch may have probed, or failed, while this one waited for the lock.
      if (CudaInt8Support.disableMarker(disableSignature).isPresent()) {
        return CudaKernelOptions.Int8Decision.OFF_FAILED;
      }
      stored = CudaInt8Support.storedProbe(signature);
      if (stored.isPresent()) return stored.get().verdict().decision();
      CudaInt8Support.ProbeOutcome outcome =
          runCudaInt8Probe(enginePath, probe, expectGraphs, cancelled, started);
      throwIfCompatibilityProbeCancelled(cancelled);
      try {
        CudaInt8Support.recordProbe(signature, disableSignature, outcome);
      } catch (IOException unsaved) {
        // This launch still follows the probe. A failed probe keeps INT8 off for this session
        // even unsaved; a result that was not saved is probed again by the next launch.
      }
      return outcome.verdict().decision();
    } finally {
      CUDA_COMPATIBILITY_PROBE_LOCK.unlock();
    }
  }

  private static CudaInt8Support.ProbeOutcome runCudaInt8Probe(
      Path enginePath,
      CudaCompatibilityProbeInputs probe,
      boolean expectGraphs,
      BooleanSupplier cancelled,
      java.util.function.Consumer<Process> started)
      throws IOException {
    List<String> command = buildCudaInt8ProbeCommand(enginePath, probe);
    ProcessBuilder processBuilder = new ProcessBuilder(command);
    processBuilder.redirectErrorStream(true);
    configureBundledProcessBuilder(processBuilder, enginePath);
    throwIfCompatibilityProbeCancelled(cancelled);
    Process process;
    try {
      process = processBuilder.start();
    } catch (IOException startFailure) {
      return new CudaInt8Support.ProbeOutcome(
          CudaInt8Support.ProbeVerdict.FAILED,
          expectGraphs,
          false,
          CudaInt8Support.sanitizeEvidence("probe did not start: " + startFailure.getMessage()));
    }
    StringBuilder output = new StringBuilder();
    boolean finished =
        awaitCompatibilityProbe(
            process,
            output,
            cancelled,
            started,
            TimeUnit.SECONDS.toMillis(CUDA_COMPATIBILITY_PROBE_TIMEOUT_SECONDS));
    throwIfCompatibilityProbeCancelled(cancelled);
    String capturedOutput;
    synchronized (output) {
      capturedOutput = output.toString();
    }
    KataGoBenchmarkObservation observation = KataGoBenchmarkParser.parse(capturedOutput, 1);
    boolean throughput =
        observation
            .recommendedMetric()
            .filter(KataGoBenchmarkObservation.ThreadMetrics::validForThroughputSelection)
            .isPresent();
    return CudaInt8Support.classifyProbe(
        capturedOutput,
        finished,
        finished ? process.exitValue() : -1,
        throughput,
        observation.failureDetected(),
        expectGraphs);
  }

  /**
   * What the INT8 probe of a launch of {@code command} runs with: the override groups that launch
   * passes when INT8 is on (KG-next's {@code cudaUseInt8=true} and graphs key included), as it
   * passes them. The probe adds only its own benchmark keys, so it runs every setting the launch
   * runs, and KataGo reads them in both as the engine receives them.
   *
   * @throws IllegalArgumentException when KG-next cannot read every override group of the
   *     command: a group it could not read may set {@code cudaUseInt8} itself, and KG-next turns
   *     INT8 on only where it knows what KataGo runs
   */
  static CudaCompatibilityProbeInputs cudaInt8ProbeInputs(
      Path enginePath,
      Path modelPath,
      List<Path> configPaths,
      List<String> command,
      CudaKernelOptions.Choice choice,
      LaunchPurpose purpose) {
    List<String> launch =
        choice
            .withInt8(CudaKernelOptions.Int8Decision.ACTIVE)
            .withLaunchOverrides(command, enginePath, purpose);
    KataGoCommandSpec spec = KataGoCommandSpec.parse(launch);
    if (!spec.readable()) {
      throw new IllegalArgumentException("An -override-config value of the launch is unread");
    }
    return new CudaCompatibilityProbeInputs(modelPath, configPaths, spec.overrideArguments());
  }

  /** The INT8 probe: the CUDA compatibility probe's benchmark with the INT8 launch's overrides. */
  static List<String> buildCudaInt8ProbeCommand(
      Path enginePath, CudaCompatibilityProbeInputs inputs) {
    return buildCudaProbeCommand(enginePath, inputs, false);
  }

  static NvidiaGpuDetector.CudaCompatibility cudaDriverCompatibility(
      Path enginePath, String driverVersion) {
    if (cudaRuntimeProfile(enginePath, resolveNvidiaBackend(enginePath))
        != CudaRuntimeProfile.CUDA_13_2) {
      return NvidiaGpuDetector.cudaCompatibility(driverVersion);
    }
    Matcher version =
        Pattern.compile("^(\\d+)(?:[.,]\\d+)*$")
            .matcher(driverVersion == null ? "" : driverVersion.trim());
    if (!version.matches()) {
      return NvidiaGpuDetector.CudaCompatibility.UNKNOWN;
    }
    try {
      if (Integer.parseInt(version.group(1)) < 580) {
        return NvidiaGpuDetector.CudaCompatibility.UNSUPPORTED;
      }
    } catch (NumberFormatException e) {
      return NvidiaGpuDetector.CudaCompatibility.UNKNOWN;
    }
    // NVIDIA documents a CUDA 13.x branch floor, but no full Windows 13.2 driver
    // version. NVRTC/PTX can require newer driver features, so verify inference.
    return NvidiaGpuDetector.CudaCompatibility.PROBE_REQUIRED;
  }

  static CudaCompatibilityProbeInputs resolveCudaCompatibilityProbeInputs(
      Path enginePath, List<String> launchCommand) throws IOException {
    return resolveCudaCompatibilityProbeInputs(
        enginePath, launchCommand, CudaKernelOptions.Choice.current());
  }

  static CudaCompatibilityProbeInputs resolveCudaCompatibilityProbeInputs(
      Path enginePath, List<String> launchCommand, CudaKernelOptions.Choice kernelChoice)
      throws IOException {
    Path modelPath = findCommandPath(launchCommand, "-model", "--model", "-weights", "--weights");
    List<Path> configPaths = findCommandPaths(launchCommand, "-config", "--config");
    if (modelPath == null || configPaths.isEmpty()) {
      try {
        SetupSnapshot snapshot = KataGoAutoSetupHelper.inspectLocalSetup();
        if (modelPath == null) {
          modelPath = snapshot.activeWeightPath;
        }
        if (configPaths.isEmpty() && snapshot.gtpConfigPath != null) {
          configPaths = List.of(snapshot.gtpConfigPath.toAbsolutePath().normalize());
        }
      } catch (RuntimeException ignored) {
      }
    }
    if (modelPath == null
        || !Files.isRegularFile(modelPath)
        || configPaths.isEmpty()
        || !configPaths.stream().allMatch(Files::isRegularFile)) {
      throw new IOException(
          resource(
              "AutoSetup.cudaProbeInputsMissing",
              "CUDA compatibility could not be verified because the active model or KataGo config"
                  + " is missing."));
    }
    return new CudaCompatibilityProbeInputs(
        modelPath.toAbsolutePath().normalize(),
        configPaths,
        // The probe command and its cache signature both read these.
        compatibilityProbeOverrides(enginePath, launchCommand, kernelChoice));
  }

  /**
   * The override groups a launch of {@code launchCommand} passes without INT8, as it passes them.
   * INT8 has a probe of its own, so a driver check never fails because of it. A command with an
   * option missing its value gives none, and KataGo reports the command when it starts.
   */
  private static List<String> compatibilityProbeOverrides(
      Path enginePath, List<String> launchCommand, CudaKernelOptions.Choice kernelChoice) {
    List<String> launch =
        kernelChoice
            .withInt8(CudaKernelOptions.Int8Decision.UNRESOLVED)
            .withLaunchOverrides(
                launchCommand == null ? List.of() : launchCommand,
                enginePath,
                LaunchPurpose.MAIN_GTP);
    try {
      return KataGoCommandSpec.parse(launch).overrideArguments();
    } catch (IllegalArgumentException danglingOption) {
      return List.of();
    }
  }

  /**
   * The probe's cache key: what {@code inputs} runs with, including every later {@code -config}
   * file and the launch's override groups. A command with one config and no groups keeps the key
   * it had.
   */
  static String buildCudaCompatibilityProbeSignature(
      Path enginePath, CudaCompatibilityProbeInputs inputs, String driverVersion) {
    StringBuilder laterConfigs = new StringBuilder();
    for (Path config : inputs.configPaths.subList(1, inputs.configPaths.size())) {
      laterConfigs.append("|config+");
      appendPathFingerprint(laterConfigs, config);
    }
    return buildCudaCompatibilityProbeSignature(
            enginePath, inputs.modelPath, inputs.configPath, driverVersion)
        + laterConfigs
        + CudaKernelOptions.probeSignatureSuffix(inputs.overrides);
  }

  static String buildCudaCompatibilityProbeSignature(
      Path enginePath, Path modelPath, Path configPath, String driverVersion) {
    StringBuilder signature = new StringBuilder();
    CudaRuntimeProfile profile = cudaRuntimeProfile(enginePath, resolveNvidiaBackend(enginePath));
    signature
        .append("schema=2")
        .append("|profile=")
        .append(profile == null ? "legacy" : profile.id)
        .append("|katago=")
        .append(KataGoAssetCatalog.get().katagoVersion())
        .append("|driver=")
        .append(normalizeDriverVersion(driverVersion));
    appendPathFingerprint(signature, enginePath);
    appendPathFingerprint(signature, modelPath);
    appendPathFingerprint(signature, configPath);
    if (profile == CudaRuntimeProfile.CUDA_13_2) {
      List<Path> searchDirs =
          collectRuntimeSearchDirs(
              enginePath,
              getNvidiaRuntimeDir(),
              System.getProperty(TENSORRT_RUNTIME_SEARCH_PATH_PROPERTY, System.getenv("PATH")));
      for (Path directory : searchDirs) {
        for (String manifestName :
            List.of("lizzieyzy-next-nvidia-runtime-manifest.txt", "manifest.txt")) {
          Path manifest = directory.resolve(manifestName);
          if (Files.isRegularFile(manifest)) appendPathFingerprint(signature, manifest);
        }
        for (List<String> group : REQUIRED_NVIDIA_CUDA13_2_RUNTIME_DLL_GROUPS_STATIC_ZLIB) {
          Path dll = directory.resolve(group.get(0));
          if (Files.isRegularFile(dll)) appendPathFingerprint(signature, dll);
        }
      }
    }
    return signature.toString();
  }

  static boolean hasMatchingCudaCompatibilityProbe(Path marker, String signature) {
    if (marker == null
        || signature == null
        || signature.isEmpty()
        || !Files.isRegularFile(marker)) {
      return false;
    }
    try {
      return signature.equals(Files.readString(marker, StandardCharsets.UTF_8).trim());
    } catch (IOException e) {
      return false;
    }
  }

  static void rememberCudaCompatibilityProbe(Path marker, String signature) throws IOException {
    if (marker == null || signature == null || signature.isEmpty()) {
      throw new IOException("CUDA compatibility probe marker is unavailable.");
    }
    Files.createDirectories(marker.getParent());
    Path temporaryMarker = marker.resolveSibling(marker.getFileName() + ".tmp");
    Files.writeString(
        temporaryMarker,
        signature,
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE,
        StandardOpenOption.TRUNCATE_EXISTING,
        StandardOpenOption.WRITE);
    try {
      Files.move(
          temporaryMarker,
          marker,
          StandardCopyOption.REPLACE_EXISTING,
          StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(temporaryMarker, marker, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void runCudaCompatibilityInferenceProbe(
      Path enginePath,
      CudaCompatibilityProbeInputs inputs,
      String driverVersion,
      CudaRuntimeProfile profile,
      BooleanSupplier cancelled,
      java.util.function.Consumer<Process> started)
      throws IOException {
    List<String> command = buildCudaCompatibilityProbeCommand(enginePath, inputs);
    ProcessBuilder processBuilder = new ProcessBuilder(command);
    processBuilder.redirectErrorStream(true);
    configureBundledProcessBuilder(processBuilder, enginePath);
    throwIfCompatibilityProbeCancelled(cancelled);
    Process process = processBuilder.start();
    StringBuilder output = new StringBuilder();
    boolean finished =
        awaitCompatibilityProbe(
            process, output, cancelled, started,
            TimeUnit.SECONDS.toMillis(CUDA_COMPATIBILITY_PROBE_TIMEOUT_SECONDS));
    throwIfCompatibilityProbeCancelled(cancelled);
    String capturedOutput;
    synchronized (output) {
      capturedOutput = output.toString();
    }

    KataGoBenchmarkObservation observation = KataGoBenchmarkParser.parse(capturedOutput, 1);
    boolean successfulInference =
        finished
            && process.exitValue() == 0
            && !observation.failureDetected()
            && observation
                .recommendedMetric()
                .filter(KataGoBenchmarkObservation.ThreadMetrics::validForThroughputSelection)
                .isPresent();
    if (!successfulInference) {
      String detail = summarizeCompatibilityProbeOutput(capturedOutput);
      String message =
          profile == CudaRuntimeProfile.CUDA_13_2
              ? resource(
                  "AutoSetup.cuda13ProbeFailed",
                  "CUDA 13.2/cuDNN 9.24 could not complete a real neural-network test with NVIDIA"
                      + " driver %s.")
              : resource(
                  "AutoSetup.cudaProbeFailed",
                  "CUDA 12.8 could not complete a real neural-network test with NVIDIA driver"
                      + " %s.");
      throw new IOException(
          String.format(
                  message,
                  driverVersion == null || driverVersion.trim().isEmpty()
                      ? resource("AutoSetup.cudaDriverUnknown", "unknown")
                      : driverVersion.trim())
              + (detail.isEmpty() ? "" : " " + detail));
    }
  }

  private static boolean awaitCompatibilityProbe(
      Process process,
      StringBuilder output,
      BooleanSupplier cancelled,
      java.util.function.Consumer<Process> started,
      long timeoutMillis)
      throws IOException {
    try {
      started.accept(process);
      Thread outputReader = startCompatibilityProbeOutputReader(process, output);
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
      boolean finished = false;
      while (!finished) {
        throwIfCompatibilityProbeCancelled(cancelled);
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) break;
        finished =
            process.waitFor(
                Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS);
      }
      if (!finished) process.destroyForcibly();
      outputReader.join(2000L);
      return finished;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("CUDA compatibility probe interrupted");
    } finally {
      // A caller's result deadline and the OS process exit are distinct completion boundaries.
      if (process.isAlive()) process.destroyForcibly();
    }
  }

  private static void throwIfCompatibilityProbeCancelled(BooleanSupplier cancelled)
      throws InterruptedIOException {
    if (cancelled.getAsBoolean()) {
      throw new InterruptedIOException("CUDA compatibility probe cancelled");
    }
  }

  static List<String> buildCudaCompatibilityProbeCommand(
      Path enginePath, CudaCompatibilityProbeInputs inputs) {
    return buildCudaProbeCommand(enginePath, inputs, true);
  }

  /** KataGo's standard board, the largest that {@code benchmark} has built-in positions for. */
  private static final int CUDA_PROBE_BOARD_SIZE = 19;

  /**
   * The search keys that KataGo (Setup::loadParams, 1.19.0 and the bundled engines) refuses
   * without a human model. They tune the search only, and {@code benchmark} loads no human model.
   */
  private static final List<String> HUMAN_MODEL_SEARCH_KEYS =
      List.of(
          "humanSLChosenMoveIgnorePass",
          "humanSLChosenMovePiklLambda",
          "humanSLChosenMoveProp",
          "humanSLCpuctExploration",
          "humanSLCpuctPermanent",
          "humanSLOppExploreProbWeightful",
          "humanSLOppExploreProbWeightless",
          "humanSLPlaExploreProbWeightful",
          "humanSLPlaExploreProbWeightless",
          "humanSLRootExploreProbWeightful",
          "humanSLRootExploreProbWeightless");

  /**
   * A one-thread benchmark of the launch's model and config files with its override groups as the
   * launch passes them, and then the probe's own keys. The driver check forces INT8 off even
   * if the engine defaults to it or a config file or the user's command enables it.
   *
   * <p>The launch's settings decide the network the probe runs; the probe decides what it plays.
   * {@code benchmark} reads the game and the search from the same config as {@code gtp} but
   * accepts less of it, so the probe sets those parts itself: KataGo's 19x19 benchmark positions
   * (it has none below 7x7, which {@code gtp} plays), a network buffer that holds them, and no
   * search key that needs a human model ({@code benchmark} loads none). A setting KataGo refuses
   * in the launch then stops the engine when it starts, not this probe.
   */
  private static List<String> buildCudaProbeCommand(
      Path enginePath, CudaCompatibilityProbeInputs inputs, boolean withoutInt8) {
    List<String> command = new ArrayList<String>();
    command.add(enginePath.toAbsolutePath().normalize().toString());
    command.add("benchmark");
    // Every -config of the launch, in its order: KataGo applies the later ones over the first.
    for (Path config : inputs.configPaths) {
      command.add("-config");
      command.add(config.toString());
    }
    command.add("-model");
    command.add(inputs.modelPath.toString());
    command.add("-t");
    command.add("1");
    command.add("-n");
    command.add("1");
    command.add("-v");
    // Two visits can finish within a timer tick after warmup and report infinite throughput.
    // A small 64-visit sample gives the existing finite-metric check real inference to measure.
    command.add("64");
    command.add("-time");
    command.add("1");
    command.add("-no-server-thread-test");
    command.add("-no-half-batch-size-test");
    command.add("-boardsize");
    command.add(String.valueOf(CUDA_PROBE_BOARD_SIZE));
    // Probe what the engine will run. A probe on another kernel, precision or device could pass for
    // an engine that then fails, or keep failing after the user turned a broken setting off.
    for (String group : inputs.overrides) {
      command.add("-override-config");
      command.add(group);
    }
    KataGoCommandSpec probe = KataGoCommandSpec.parse(command);
    Map<String, String> forced =
        new LinkedHashMap<String, String>(
            Map.of(
                // The benchmark subcommand requires this GTP key even when -t limits the probe.
                // Analysis configs normally provide only numSearchThreadsPerAnalysisThread.
                "numSearchThreads", "1",
                "logToStderr", "false",
                "logAllGTPCommunication", "false",
                "logSearchInfo", "false",
                // A smaller buffer from the launch would not hold the probe's board. KataGo sizes
                // model i's buffer from the first of maxBoardXSizeForNNBuffer<i>,
                // maxBoardXSizeForNNBuffer, maxBoardSizeForNNBuffer<i> and maxBoardSizeForNNBuffer
                // that is set, and likewise for Y (Setup::initializeNNEvaluators). benchmark loads
                // one model, index 0, so its first keys decide whatever else the launch sets.
                "maxBoardXSizeForNNBuffer0", String.valueOf(CUDA_PROBE_BOARD_SIZE),
                "maxBoardYSizeForNNBuffer0", String.valueOf(CUDA_PROBE_BOARD_SIZE)));
    // An empty value removes the key, wherever the launch set it.
    for (String key : HUMAN_MODEL_SEARCH_KEYS) {
      forced.put(key, "");
    }
    if (withoutInt8) {
      forced.put("cudaUseInt8", "false");
    }
    return probe.withForcedOverrides(forced);
  }

  private static Thread startCompatibilityProbeOutputReader(Process process, StringBuilder output) {
    Thread reader =
        new Thread(
            () -> {
              try (BufferedReader buffered =
                  new BufferedReader(
                      new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = buffered.readLine()) != null) {
                  synchronized (output) {
                    output.append(line).append('\n');
                  }
                }
              } catch (IOException ignored) {
              }
            },
            "katago-cuda-compatibility-probe-output");
    reader.setDaemon(true);
    reader.start();
    return reader;
  }

  private static String summarizeCompatibilityProbeOutput(String output) {
    String normalized = output == null ? "" : output.replace('\r', '\n').trim();
    if (normalized.isEmpty()) {
      return "";
    }
    String[] lines = normalized.split("\\n+");
    StringBuilder summary = new StringBuilder();
    int start = Math.max(0, lines.length - 4);
    for (int i = start; i < lines.length; i++) {
      String line = lines[i].trim();
      if (line.isEmpty()) {
        continue;
      }
      if (summary.length() > 0) {
        summary.append(" | ");
      }
      summary.append(line.length() > 180 ? line.substring(0, 180) + "..." : line);
    }
    return summary.toString();
  }

  static Path cudaCompatibilityProbeMarker(Path enginePath) {
    CudaRuntimeProfile profile = cudaRuntimeProfile(enginePath, resolveNvidiaBackend(enginePath));
    Path runtimeDir = getNvidiaRuntimeDir();
    return runtimeDir == null
        ? null
        : runtimeDir
            .resolve(NVIDIA_RUNTIME_CACHE_DIR)
            .resolve("compatibility")
            .resolve(
                profile == CudaRuntimeProfile.CUDA_13_2
                    ? "cuda13.2-cudnn9.24-inference-compatibility-v1.txt"
                    : CUDA_COMPATIBILITY_PROBE_MARKER);
  }

  private enum CudaRuntimeProfile {
    CUDA_12_8("cuda12.8-cudnn9", CUDA_12_8_NVRTC_VERSION, CUDA_12_8_NVRTC_SHA256),
    CUDA_13_2("cuda13.2-cudnn9.24", CUDA_13_2_NVRTC_VERSION, CUDA_13_2_NVRTC_SHA256);

    final String id;
    final String nvrtcVersion;
    final String nvrtcSha256;

    CudaRuntimeProfile(String id, String nvrtcVersion, String nvrtcSha256) {
      this.id = id;
      this.nvrtcVersion = nvrtcVersion;
      this.nvrtcSha256 = nvrtcSha256;
    }
  }

  static final class CudaCompatibilityProbeInputs {
    final Path modelPath;
    /** The first {@code -config}, which KataGo loads before it applies the others. */
    final Path configPath;

    /** Every {@code -config} of the launch, in its order; never empty. */
    final List<Path> configPaths;

    /** The launch's {@code -override-config} values, as it passes them (see the probe builder). */
    final List<String> overrides;

    private CudaCompatibilityProbeInputs(
        Path modelPath, List<Path> configPaths, List<String> overrides) {
      this.modelPath = modelPath;
      this.configPaths = List.copyOf(configPaths);
      this.configPath = this.configPaths.get(0);
      this.overrides = List.copyOf(overrides);
    }
  }

  /** Fix the child directory before bootstrap and keep this builder through process creation. */
  public static ProcessBuilder prepareEngineProcessBuilder(CommandLaunchHelper.LaunchSpec launch) {
    // Keep the configured working directory policy. Resolve relative PATH entries only once
    // this directory is fixed, before deciding which installation's options to apply.
    return prepareEngineProcessBuilder(launch, resolveCommandExecutable(launch.getCommandParts()));
  }

  public static ProcessBuilder prepareEngineProcessBuilder(
      CommandLaunchHelper.LaunchSpec launch, Path enginePath) {
    ProcessBuilder builder = new ProcessBuilder(launch.getCommandParts());
    builder.directory(launch.getWorkingDirectory());
    configureBundledWorkingDirectory(builder, enginePath);
    return builder;
  }

  /** Apply registry and runtime environment settings after engine preflight. */
  public static void configureEngineEnvironment(
      ProcessBuilder builder, CommandLaunchHelper.LaunchSpec launch, Path enginePath) {
    CommandLaunchHelper.configureProcessEnvironment(builder, launch);
    configureBundledEnvironment(builder, enginePath);
  }

  public static void configureBundledProcessBuilder(
      ProcessBuilder processBuilder, Path enginePath) {
    if (processBuilder == null) return;
    configureBundledWorkingDirectory(processBuilder, enginePath);
    configureBundledEnvironment(processBuilder, enginePath);
  }

  private static void configureBundledWorkingDirectory(ProcessBuilder builder, Path enginePath) {
    if (Lizzie.config != null && Config.isBundledKataGoExecutable(enginePath)) {
      builder.directory(Lizzie.config.getRuntimeWorkDirectory());
    }
  }

  private static void configureBundledEnvironment(ProcessBuilder processBuilder, Path enginePath) {
    if (!Config.isBundledKataGoExecutable(enginePath)) return;
    Path engineDir = enginePath.getParent();
    if (engineDir == null) {
      return;
    }
    prependPath(processBuilder, engineDir);
    if (isWindowsPlatform() && isNvidiaBundledPath(enginePath)) {
      Path runtimeDir = getNvidiaRuntimeDir();
      if (Files.isDirectory(runtimeDir)) {
        prependPath(processBuilder, runtimeDir);
      }
      configureNvidiaRuntimeCacheEnvironment(processBuilder, enginePath, runtimeDir);
    }
  }

  public static List<String> prepareBundledLaunchCommand(
      List<String> originalCommand, Path enginePath) {
    return prepareBundledLaunchCommand(originalCommand, enginePath, LaunchPurpose.MAIN_GTP);
  }

  public static List<String> prepareBundledLaunchCommand(
      List<String> originalCommand, Path enginePath, LaunchPurpose purpose) {
    return prepareBundledLaunchCommand(
        originalCommand, enginePath, purpose, EngineCommandVisibility.VISIBLE);
  }

  public static List<String> prepareBundledLaunchCommand(
      List<String> originalCommand,
      Path enginePath,
      LaunchPurpose purpose,
      EngineCommandVisibility visibility) {
    return prepareBundledLaunchCommand(
        originalCommand, enginePath, purpose, visibility, CudaKernelOptions.Choice.current());
  }

  /**
   * As above, with the CUDA kernel switches the launch fixed when it started. Pass the same
   * choice to its CUDA compatibility check and launch policy.
   */
  public static List<String> prepareBundledLaunchCommand(
      List<String> originalCommand,
      Path enginePath,
      LaunchPurpose purpose,
      EngineCommandVisibility visibility,
      CudaKernelOptions.Choice kernelChoice) {
    return prepareBundledLaunchCommand(
        originalCommand,
        enginePath,
        purpose,
        visibility,
        kernelChoice,
        () -> false,
        process -> {});
  }

  /**
   * As above, for a launch that application exit can cancel. A GPU query started to choose the
   * OpenCL precision goes to {@code started}, so its owner can wait for the child's exit.
   */
  public static List<String> prepareBundledLaunchCommand(
      List<String> originalCommand,
      Path enginePath,
      LaunchPurpose purpose,
      EngineCommandVisibility visibility,
      CudaKernelOptions.Choice kernelChoice,
      BooleanSupplier cancelled,
      java.util.function.Consumer<Process> started) {
    throwIfLaunchPreparationCancelled(cancelled);
    if (originalCommand == null) {
      return null;
    }
    if (EngineThreadPolicy.isRemoteManaged(originalCommand)) {
      return new ArrayList<>(originalCommand);
    }
    List<String> launchCommand = new ArrayList<String>(originalCommand);
    if (enginePath == null || Lizzie.config == null) {
      return launchCommand;
    }
    if (!Config.isBundledKataGoExecutable(enginePath)) {
      return launchCommand;
    }

    Path launchExecutable = enginePath;
    if (purpose == LaunchPurpose.HUMAN_SL && isBundledTensorRtPath(enginePath)) {
      Path companion = resolveHumanSlCudaCompanion(enginePath, cancelled);
      if (companion == null) {
        throw new IllegalStateException(
            resource(
                "HumanSlGame.error.tensorRtCompanionMissing",
                "AI Coach cannot start from TensorRT because its CUDA companion is missing."
                    + " Reinstall TensorRT in KataGo Auto Setup, or configure a bundled CUDA engine"
                    + " and try again."));
      }
      if (!launchCommand.isEmpty()) {
        launchCommand.set(0, companion.toString());
      }
      launchExecutable = companion;
    }
    launchCommand = kernelChoice.withLaunchOverrides(launchCommand, launchExecutable, purpose);
    // The engine runs in this directory (configureBundledWorkingDirectory).
    launchCommand =
        withMissingOnnxOptions(
            launchCommand,
            launchExecutable,
            Lizzie.config.getRuntimeWorkDirectory(),
            cancelled);

    boolean openClFp32Compatibility =
        shouldUseOpenClFp32Compatibility(launchCommand, enginePath, cancelled, started);
    Path homeDataDir =
        openClFp32Compatibility ? getOpenClFp32HomeDataDir() : getBundledHomeDataDir();
    if (homeDataDir == null) {
      return launchCommand;
    }
    try {
      Files.createDirectories(homeDataDir);
    } catch (IOException e) {
      if (visibility.isHidden()) {
        System.err.println(
            "Unable to prepare KataGo home data directory: " + visibility.errorText(e));
      } else {
        e.printStackTrace();
      }
      return launchCommand;
    }

    if (openClFp32Compatibility) {
      forceOverride(launchCommand, "homeDataDir", homeDataDir.toString());
      forceOverride(launchCommand, "openclUseFP16", "false");
    } else {
      addOverrideDefault(launchCommand, "homeDataDir", homeDataDir.toString());
      prepareBundledOpenClTuningCache(
          enginePath, resolveEffectiveHomeDataDir(launchCommand, homeDataDir), visibility);
    }
    appendAnalysisPvLenOverride(
        launchCommand,
        purpose == LaunchPurpose.MAIN_GTP ? MAX_GTP_PV_LEN : MAX_ANALYSIS_ENGINE_PV_LEN);
    if (purpose == LaunchPurpose.HUMAN_SL) {
      applyHumanSlLaunchProfile(launchCommand);
    }
    return launchCommand;
  }

  /**
   * Adds only the options an ONNX engine cannot start without, for a launch that must not get the
   * other changes of {@link #prepareBundledLaunchCommand}. Any other engine keeps its command.
   *
   * @param enginePath the file that the launch starts; null when that is not certain, which keeps
   *     the command
   * @param directory where the engine runs and so opens a relative config; null for the directory
   *     of KG-next itself, as in {@link ProcessBuilder#directory()}
   */
  public static List<String> withMissingOnnxOptions(
      List<String> command, Path enginePath, File directory, BooleanSupplier cancelled) {
    if (Lizzie.config == null || !Config.isBundledKataGoExecutable(enginePath)) {
      return command;
    }
    return KataGoOnnxOptions.withMissingOptions(
        command,
        enginePath,
        findCommandPaths(
            directory == null ? Path.of("") : directory.toPath(), command, "-config", "--config"),
        Lizzie.config.getRuntimeWorkDirectory().toPath(),
        cancelled);
  }

  public static List<String> applyEntryLaunchPolicy(
      List<String> command, Path enginePath, EngineData entry) {
    return applyEntryLaunchPolicy(command, enginePath, entry, CudaKernelOptions.Choice.current());
  }

  /** As above; saved results are checked against the CUDA kernel switches of this launch. */
  public static List<String> applyEntryLaunchPolicy(
      List<String> command,
      Path enginePath,
      EngineData entry,
      CudaKernelOptions.Choice kernelChoice) {
    JSONObject environment = null;
    if (EngineThreadPolicy.recommendedThreads(entry) > 0) {
      try {
        var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(entry);
        if (snapshot != null && java.util.Objects.equals(enginePath, snapshot.enginePath)) {
          environment = EngineThreadPolicy.environment(snapshot, kernelChoice);
        }
      } catch (IOException | RuntimeException unavailable) {
        // Independent live profiles still have their own fingerprint check.
      }
    }
    return applyEntryLaunchPolicy(command, enginePath, entry, kernelChoice, environment);
  }

  /** Keep the actual launch environment through the official and independent live decisions. */
  public static List<String> applyEntryLaunchPolicy(
      List<String> command,
      Path enginePath,
      EngineData entry,
      CudaKernelOptions.Choice kernelChoice,
      JSONObject environment) {
    if (entry == null || EngineThreadPolicy.isRemoteManaged(entry.commands, entry.useJavaSSH))
      return command;
    int threads = EngineThreadPolicy.threadsForLaunch(entry, command, environment);
    List<String> launch = applyStoredAppleTuningProfile(command, enginePath, entry);
    if (!isAppleSiliconHost())
      launch = applyStoredOfficialBenchmarkGpuSettings(launch, enginePath, entry, environment);
    launch =
        threads > 0
            ? KataGoCommandSpec.parse(launch)
                .withForcedOverrides(Map.of("numSearchThreads", String.valueOf(threads)))
            : launch;
    return MeasuredKataGoTuning.applyLive(launch, entry, kernelChoice);
  }

  static List<String> applyStoredOfficialBenchmarkGpuSettings(
      List<String> command,
      Path enginePath,
      EngineData entry,
      JSONObject environment) {
    if (command == null
        || enginePath == null
        || Lizzie.config == null
        || Lizzie.config.uiConfig == null) {
      return command;
    }
    Path modelPath = findCommandPath(command, "-model", "--model", "-weights", "--weights");
    Path configPath = findCommandPath(command, "-config", "--config");
    if (modelPath == null || configPath == null) {
      return command;
    }
    try {
      JSONObject previous =
          entry.threadPolicy == null ? null : entry.threadPolicy.optJSONObject("environment");
      if (previous == null || !previous.similar(environment)) return command;
      BenchmarkResult stored = getStoredBenchmarkResult(entry);
      if (stored == null || (stored.nnServerThreadsPerModel <= 0 && stored.maxBatchSize <= 0)) {
        return command;
      }
      KataGoCommandSpec spec = KataGoCommandSpec.parse(command);
      Map<String, String> managed = new LinkedHashMap<String, String>();
      if (stored.nnServerThreadsPerModel > 0
          && !spec.hasOverrideMatching(key -> "numNNServerThreadsPerModel".equalsIgnoreCase(key))) {
        managed.put("numNNServerThreadsPerModel", String.valueOf(stored.nnServerThreadsPerModel));
      }
      if (stored.maxBatchSize > 0
          && !spec.hasOverrideMatching(key -> "nnMaxBatchSize".equalsIgnoreCase(key))) {
        managed.put("nnMaxBatchSize", String.valueOf(stored.maxBatchSize));
      }
      return managed.isEmpty() ? command : spec.withManagedOverrides(managed);
    } catch (RuntimeException staleOrInvalidBenchmark) {
      return command;
    }
  }

  static Path resolveHumanSlCudaCompanion(Path tensorRtEnginePath) {
    return resolveHumanSlCudaCompanion(tensorRtEnginePath, () -> false);
  }

  private static Path resolveHumanSlCudaCompanion(
      Path tensorRtEnginePath, BooleanSupplier cancelled) {
    throwIfRuntimeInspectionCancelled(cancelled);
    if (tensorRtEnginePath == null || !isBundledTensorRtPath(tensorRtEnginePath)) {
      return null;
    }
    if (hasUsablePackagedHumanSlCompanion(tensorRtEnginePath, cancelled)) {
      return packagedHumanSlCompanionPath(tensorRtEnginePath);
    }
    return resolveConfiguredHumanSlCudaFallback(tensorRtEnginePath, cancelled);
  }

  private static Path resolveConfiguredHumanSlCudaFallback(Path tensorRtEnginePath) {
    return resolveConfiguredHumanSlCudaFallback(tensorRtEnginePath, () -> false);
  }

  private static Path resolveConfiguredHumanSlCudaFallback(
      Path tensorRtEnginePath, BooleanSupplier cancelled) {
    throwIfRuntimeInspectionCancelled(cancelled);
    if (Lizzie.config == null || Lizzie.config.leelazConfig == null) {
      return null;
    }
    JSONArray engines = Lizzie.config.leelazConfig.optJSONArray("engine-settings-list");
    if (engines == null) {
      return null;
    }
    for (int index = 0; index < engines.length(); index++) {
      throwIfRuntimeInspectionCancelled(cancelled);
      JSONObject engine = engines.optJSONObject(index);
      String command = engine == null ? "" : engine.optString("command", "").trim();
      if (command.isEmpty()) {
        continue;
      }
      Path candidate;
      try {
        candidate = resolveCommandExecutable(Utils.splitCommand(command));
      } catch (RuntimeException e) {
        continue;
      }
      if (candidate == null
          || candidate
              .toAbsolutePath()
              .normalize()
              .equals(tensorRtEnginePath.toAbsolutePath().normalize())
          || !Files.isRegularFile(candidate)
          || !Config.isBundledKataGoExecutable(candidate)) {
        continue;
      }
      String backend = resolveNvidiaBackend(candidate);
      if (NVIDIA_BACKEND.equalsIgnoreCase(backend)
          && inspectNvidiaRuntime(candidate, cancelled).ready) {
        // A legacy CUDA engine remains in its own directory and uses its own cuDNN 8 runtime. It
        // is a safe fallback, but is deliberately never copied into or relabelled as an NVIDIA 50
        // companion.
        return candidate.toAbsolutePath().normalize();
      }
      if (NVIDIA50_CUDA_BACKEND.equalsIgnoreCase(backend)
          && isPinnedHumanSlCudaExecutable(candidate, cancelled)
          && inspectNvidiaRuntime(candidate, cancelled).ready) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    return null;
  }

  private static boolean hasUsablePackagedHumanSlCompanion(Path tensorRtEnginePath) {
    return hasUsablePackagedHumanSlCompanion(tensorRtEnginePath, () -> false);
  }

  /**
   * Whether the TensorRT directory holds a companion that startup and AI Coach can run: the current
   * pin, or the one the previous pin shipped, which an app-only update keeps. The TensorRT manifest
   * must record that same executable. Install and repair decide with {@link
   * #hasCurrentPackagedHumanSlCompanion}, so they replace a previous companion.
   */
  private static boolean hasUsablePackagedHumanSlCompanion(
      Path tensorRtEnginePath, BooleanSupplier cancelled) {
    return hasPackagedHumanSlCompanion(tensorRtEnginePath, true, cancelled);
  }

  private static boolean hasCurrentPackagedHumanSlCompanion(Path tensorRtEnginePath) {
    return hasPackagedHumanSlCompanion(tensorRtEnginePath, false, () -> false);
  }

  private static boolean hasPackagedHumanSlCompanion(
      Path tensorRtEnginePath, boolean acceptPrevious, BooleanSupplier cancelled) {
    throwIfRuntimeInspectionCancelled(cancelled);
    if (tensorRtEnginePath == null || tensorRtEnginePath.getParent() == null) {
      return false;
    }
    Path engineDir = tensorRtEnginePath.toAbsolutePath().normalize().getParent();
    Path companion = engineDir.resolve(HUMAN_SL_CUDA_COMPANION_NAME);
    Path manifest = engineDir.resolve(TENSORRT_ENGINE_MANIFEST_NAME);
    if (!Files.isRegularFile(companion) || !Files.isRegularFile(manifest)) {
      return false;
    }
    try {
      String pinned = acceptedHumanSlCompanionSha256(sha256(companion, cancelled), acceptPrevious);
      if (pinned == null) {
        return false;
      }
      String text = Files.readString(manifest, StandardCharsets.UTF_8).replace("\r", "");
      return hasExactManifestLine(text, "HumanSL companion: " + HUMAN_SL_CUDA_COMPANION_NAME)
          && hasExactManifestLine(text, "HumanSL companion SHA-256: " + pinned);
    } catch (IOException e) {
      return false;
    }
  }

  private static boolean hasExactManifestLine(String manifestText, String expectedLine) {
    if (manifestText == null || expectedLine == null) {
      return false;
    }
    for (String line : manifestText.split("\n")) {
      if (expectedLine.equals(line.trim())) {
        return true;
      }
    }
    return false;
  }

  private static boolean isPinnedHumanSlCudaExecutable(Path executable) {
    return isPinnedHumanSlCudaExecutable(executable, () -> false);
  }

  private static boolean isPinnedHumanSlCudaExecutable(
      Path executable, BooleanSupplier cancelled) {
    throwIfRuntimeInspectionCancelled(cancelled);
    if (executable == null || !Files.isRegularFile(executable)) {
      return false;
    }
    try {
      return expectedHumanSlCompanionSha256().equalsIgnoreCase(sha256(executable, cancelled));
    } catch (IOException e) {
      return false;
    }
  }

  /**
   * Whether AI Coach has a companion to run. A repair it asked for wants the packaged one, so a
   * configured CUDA engine does not hide the gap there.
   */
  private static boolean hasUsableTensorRtHumanSlCompanion(
      Path tensorRtEnginePath, TensorRtRepairContext context) {
    return hasUsablePackagedHumanSlCompanion(tensorRtEnginePath)
        || (!directedRepairRequiresPackagedCompanion(context)
            && resolveConfiguredHumanSlCudaFallback(tensorRtEnginePath) != null);
  }

  private static Path packagedHumanSlCompanionPath(Path tensorRtEnginePath) {
    return tensorRtEnginePath
        .toAbsolutePath()
        .normalize()
        .getParent()
        .resolve(HUMAN_SL_CUDA_COMPANION_NAME);
  }

  /**
   * Runtime readiness of a TensorRT install including the packaged HumanSL companion it launches,
   * so component status and repair agree with the companion's own launch preflight.
   */
  private static NvidiaRuntimeStatus inspectTensorRtLaunchRuntime(Path tensorRtEnginePath) {
    return inspectTensorRtLaunchRuntime(tensorRtEnginePath, () -> false);
  }

  private static NvidiaRuntimeStatus inspectTensorRtLaunchRuntime(
      Path tensorRtEnginePath, BooleanSupplier cancelled) {
    NvidiaRuntimeStatus engine = inspectNvidiaRuntime(tensorRtEnginePath, cancelled);
    if (!engine.ready || !hasUsablePackagedHumanSlCompanion(tensorRtEnginePath, cancelled)) {
      return engine;
    }
    NvidiaRuntimeStatus companion =
        inspectNvidiaRuntime(packagedHumanSlCompanionPath(tensorRtEnginePath), cancelled);
    return companion.ready ? engine : companion;
  }

  private static boolean directedRepairRequiresPackagedCompanion(TensorRtRepairContext context) {
    return context != null
        && context.missingItems != null
        && context.missingItems.contains(TensorRtInstallStatus.MISSING_COMPANION);
  }

  private static boolean hasUsableCompanionForRepair(
      Path tensorRtEnginePath, TensorRtRepairContext context) {
    if (hasCurrentPackagedHumanSlCompanion(tensorRtEnginePath)) {
      return true;
    }
    if (directedRepairRequiresPackagedCompanion(context)) {
      return false;
    }
    return resolveConfiguredHumanSlCudaFallback(tensorRtEnginePath) != null;
  }

  private static void applyHumanSlLaunchProfile(List<String> command) {
    forceOverride(command, "numAnalysisThreads", "1");
    // Remove the GTP alias from inherited configs without changing the user's file.
    forceOverride(command, "numSearchThreads", "");
    forceOverride(command, "numSearchThreadsPerAnalysisThread", "8");
    forceOverride(command, "nnMaxBatchSize", "8");
    forceOverride(command, "nnCacheSizePowerOfTwo", "20");
    if (Board.boardWidth == 19 && Board.boardHeight == 19) {
      forceOverride(command, "maxBoardXSizeForNNBuffer", "19");
      forceOverride(command, "maxBoardYSizeForNNBuffer", "19");
      forceOverride(command, "requireMaxBoardSize", "true");
    }
  }

  static List<String> applyStoredAppleTuningProfile(
      List<String> command, Path enginePath, EngineData entry) {
    if (!isAppleSiliconHost()
        || command == null
        || enginePath == null
        || Lizzie.config == null
        || Lizzie.config.uiConfig == null) {
      return command;
    }
    Path modelPath = findCommandPath(command, "-model", "--model", "-weights", "--weights");
    Path configPath = findCommandPath(command, "-config", "--config");
    if (modelPath == null || configPath == null) {
      return command;
    }
    if (entry == null || entry.threadPolicy == null) return command;
    KataGoTuningStore tuningStore = new KataGoTuningStore(entry.threadPolicy);
    if (!tuningStore.hasStoredProfile()) {
      return command;
    }
    try {
      KataGoTuningFingerprint officialFingerprint =
          KataGoTuningFingerprint.create(
              enginePath,
              modelPath,
              configPath,
              currentAppleHardwareProfile(),
              officialTuningCommandSemantics(command));
      Optional<KataGoTuningProfile> stored = tuningStore.loadMatching(officialFingerprint);
      if (stored.isEmpty()) {
        KataGoTuningFingerprint experimentalFingerprint =
            KataGoTuningFingerprint.create(
                enginePath,
                modelPath,
                configPath,
                currentAppleHardwareProfile(),
                tuningCommandSemantics(command));
        stored = tuningStore.loadMatching(experimentalFingerprint);
      }
      if (stored.isEmpty()) {
        return command;
      }

      KataGoTuningProfile profile = stored.get();
      if (!profile.managesHardwareSettings()) {
        return command;
      }
      KataGoTuningCandidate candidate =
          new KataGoTuningCandidate("stored", profile.devices(), profile.batch());
      return mergeStoredAppleTuningProfile(command, candidate, profile.threads());
    } catch (IOException | RuntimeException e) {
      System.err.println(
          "Ignoring stale KataGo tuning profile: "
              + EngineCommandVisibility.fromSavedCommand(entry.commands).errorMessage(e));
      return command;
    }
  }

  private static AppleSiliconHardwareProbe.HardwareProfile currentAppleHardwareProfile() {
    AppleSiliconHardwareProbe.HardwareProfile hardware = cachedAppleHardwareProfile;
    if (hardware == null) {
      hardware = new AppleSiliconHardwareProbe().probe();
      cachedAppleHardwareProfile = hardware;
    }
    return hardware;
  }

  private static boolean isMetalTopologyOverride(String key) {
    if (key == null) {
      return false;
    }
    String normalized = key.trim().toLowerCase(Locale.ROOT);
    return normalized.equals("numnnserverthreadspermodel")
        || normalized.startsWith("metaldevicetouse")
        || normalized.startsWith("metalgputouse")
        || normalized.startsWith("devicetouse")
        || normalized.startsWith("gputouse")
        || normalized.startsWith("metalusefp16")
        || normalized.startsWith("usefp16");
  }

  static List<String> mergeStoredAppleTuningProfile(
      List<String> command, KataGoTuningCandidate candidate, int profileThreads) {
    KataGoCommandSpec commandSpec = KataGoCommandSpec.parse(command);
    Map<String, String> managedOverrides =
        new LinkedHashMap<String, String>(candidate.runtimeOverrides(profileThreads));

    // The server count, every device lane, and FP16 mode describe one indivisible topology. If a
    // user supplies any spelling from KataGo's topology alias family, do not complete or replace
    // the rest of that topology from the stored profile.
    if (commandSpec.hasOverrideMatching(KataGoRuntimeHelper::isMetalTopologyOverride)) {
      managedOverrides.keySet().removeIf(KataGoRuntimeHelper::isMetalTopologyOverride);
    }
    if (commandSpec.hasOverrideMatching(
        key -> "nnMaxBatchSize".equalsIgnoreCase(key == null ? "" : key.trim()))) {
      managedOverrides.remove("nnMaxBatchSize");
    }
    managedOverrides.remove("numSearchThreads");
    return commandSpec.withManagedOverrides(managedOverrides);
  }

  /** Returns whether the effective launch command explicitly sets KataGo's search threads. */
  public static boolean hasEffectiveNumSearchThreadsOverride(List<String> launchCommand) {
    if (launchCommand == null || launchCommand.isEmpty()) {
      return false;
    }
    try {
      for (Map.Entry<String, String> entry :
          KataGoCommandSpec.parse(launchCommand).effectiveOverrides().entrySet()) {
        if (isNumSearchThreadsOverride(entry.getKey()) && Integer.parseInt(entry.getValue()) > 0)
          return true;
      }
      return false;
    } catch (RuntimeException invalidCommand) {
      return false;
    }
  }

  private static boolean isNumSearchThreadsOverride(String key) {
    return "numSearchThreads".equalsIgnoreCase(key == null ? "" : key.trim());
  }

  private static boolean isUserManagedTuningOverride(String key) {
    return isMetalTopologyOverride(key)
        || "nnMaxBatchSize".equalsIgnoreCase(key)
        || isNumSearchThreadsOverride(key);
  }

  public static boolean isOpenClFp32CompatibilityActive(
      List<String> launchCommand, Path enginePath) {
    return isBundledOpenClPath(enginePath)
        && "false".equalsIgnoreCase(effectiveOverrideValue(launchCommand, "openclUseFP16"));
  }

  public static boolean shouldRecoverOpenClNativeExit(
      List<String> originalCommand,
      Path enginePath,
      int exitCode,
      boolean compatibilityAlreadyActive) {
    return !compatibilityAlreadyActive
        && exitCode == WINDOWS_FAST_FAIL_EXIT_CODE
        && isBundledOpenClPath(enginePath)
        && findCommandPath(originalCommand, "-model", "--model", "-weights", "--weights") != null;
  }

  public static boolean rememberOpenClFp32Compatibility(
      List<String> originalCommand, Path enginePath, EngineCommandVisibility visibility) {
    if (!isBundledOpenClPath(enginePath)) {
      return false;
    }
    Path marker = getOpenClFp32CompatibilityMarker();
    String signature =
        buildOpenClCompatibilitySignature(
            originalCommand, enginePath, resolveNvidiaDriverVersion());
    if (marker == null || signature.isEmpty()) {
      return false;
    }
    try {
      Files.createDirectories(marker.getParent());
      Files.writeString(
          marker,
          signature,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.TRUNCATE_EXISTING,
          StandardOpenOption.WRITE);
      return true;
    } catch (IOException e) {
      System.err.println(
          "Unable to remember KataGo OpenCL FP32 compatibility mode: " + visibility.errorMessage(e));
      return false;
    }
  }

  public static NvidiaRuntimeStatus inspectNvidiaRuntime(SetupSnapshot snapshot) {
    return inspectNvidiaRuntime(snapshot == null ? null : snapshot.enginePath);
  }

  public static NvidiaRuntimeStatus inspectNvidiaRuntime(Path enginePath) {
    return inspectNvidiaRuntime(enginePath, () -> false);
  }

  private static NvidiaRuntimeStatus inspectNvidiaRuntime(
      Path enginePath, BooleanSupplier cancelled) {
    throwIfRuntimeInspectionCancelled(cancelled);
    String override = System.getProperty(TENSORRT_RUNTIME_SEARCH_PATH_PROPERTY);
    Path runtimeDir = getNvidiaRuntimeDir();
    return inspectNvidiaRuntime(
        enginePath,
        runtimeDir,
        collectRuntimeSearchDirs(
            enginePath, runtimeDir, override != null ? override : System.getenv("PATH")),
        cancelled);
  }

  static NvidiaRuntimeStatus inspectNvidiaRuntime(Path enginePath, String runtimeSearchPath) {
    Path runtimeDir = getNvidiaRuntimeDir();
    return inspectNvidiaRuntime(
        enginePath,
        runtimeDir,
        collectRuntimeSearchDirs(enginePath, runtimeDir, runtimeSearchPath));
  }

  static NvidiaRuntimeStatus inspectNvidiaRuntime(
      Path enginePath, Path runtimeDir, List<Path> searchDirs) {
    return inspectNvidiaRuntime(enginePath, runtimeDir, searchDirs, () -> false);
  }

  private static NvidiaRuntimeStatus inspectNvidiaRuntime(
      Path enginePath, Path runtimeDir, List<Path> searchDirs, BooleanSupplier cancelled) {
    throwIfRuntimeInspectionCancelled(cancelled);
    String backend = resolveNvidiaBackend(enginePath);
    String scope =
        "KataGo runtime file groups and pinned NVRTC manifest; backend="
            + (backend == null ? "unmatched" : backend)
            + "; directories="
            + searchDirs.stream()
                .map(Path::toString)
                .collect(java.util.stream.Collectors.joining(" ; "))
            + "; checks files and project provenance, not Windows Loader or GPU readiness";
    if (!isWindowsPlatform() || backend == null) {
      return new NvidiaRuntimeStatus(
          false,
          false,
          enginePath,
          runtimeDir,
          new ArrayList<String>(),
          0L,
          resource(
              "AutoSetup.nvidiaRuntimeNotApplicable",
              "Current engine does not need the NVIDIA runtime."),
          backend,
          scope,
          false,
          false);
    }

    boolean staticZlib = hasVerifiedStaticZlibProvenance(enginePath, backend, cancelled);
    List<List<String>> requiredDllGroups =
        requiredRuntimeDllGroups(enginePath, backend, staticZlib);
    List<String> missing = new ArrayList<>();
    for (List<String> group : requiredDllGroups) {
      throwIfRuntimeInspectionCancelled(cancelled);
      if (!hasAnyFile(searchDirs, group)) {
        missing.add(describeRequirementGroup(group));
      }
    }
    CudaRuntimeProfile profile = cudaRuntimeProfile(enginePath, backend);
    if (profile != null
        && !hasPinnedRuntimePackageManifest(
            searchDirs, "CUDA NVRTC", profile.nvrtcVersion, profile.nvrtcSha256)) {
      missing.add("CUDA NVRTC " + profile.nvrtcVersion + " manifest");
    }
    if (profile == CudaRuntimeProfile.CUDA_13_2
        && !hasPinnedRuntimePackageManifest(
            searchDirs, "NVIDIA cuDNN", CUDNN_9_24_VERSION, CUDNN_9_24_CUDA13_SHA256)) {
      missing.add("NVIDIA cuDNN " + CUDNN_9_24_VERSION + " CUDA 13 manifest");
    }
    Path readyDir = findDirectoryContainingRequiredDlls(searchDirs, requiredDllGroups);
    boolean ready = missing.isEmpty();
    String detailText;
    if (ready) {
      detailText =
          resource("AutoSetup.nvidiaRuntimeReady", "Ready")
              + "  |  "
              + (readyDir != null
                  ? readyDir.toAbsolutePath().normalize()
                  : formatRuntimeSearchDirs(searchDirs));
    } else {
      detailText =
          resource(
                  "AutoSetup.nvidiaRuntimeMissing",
                  "Bundled NVIDIA runtime files are missing. Please reinstall the NVIDIA package.")
              + "  |  "
              + String.join(", ", missing);
    }
    return new NvidiaRuntimeStatus(
        true,
        ready,
        enginePath,
        runtimeDir,
        missing,
        0L,
        detailText,
        backend,
        scope,
        staticZlib,
        false);
  }

  public static void downloadAndInstallNvidiaRuntime(
      Path enginePath, ProgressListener listener, DownloadSession session) throws IOException {
    NvidiaRuntimeStatus status = inspectNvidiaRuntime(enginePath);
    if (!status.applicable) {
      return;
    }
    if (status.ready) {
      if (listener != null) {
        listener.onProgress(resource("AutoSetup.nvidiaRuntimeReady", "Ready"), 0L, 0L);
      }
      return;
    }
    if (listener != null) {
      listener.onProgress(
          resource("AutoSetup.installingNvidiaRuntime", "Checking bundled NVIDIA files..."),
          0L,
          0L);
    }
    throw new IOException(buildMissingRuntimeMessage(status));
  }

  public static TensorRtInstallStatus inspectTensorRtInstall(SetupSnapshot snapshot) {
    return inspectTensorRtInstall(snapshot, null);
  }

  public static TensorRtInstallStatus inspectTensorRtInstall(
      SetupSnapshot snapshot, NvidiaGpuDetector.DetectionResult gpuDetection) {
    return inspectTensorRtInstallUnchecked(snapshot, gpuDetection, null);
  }

  public static TensorRtInstallStatus inspectTensorRtInstall(
      SetupSnapshot snapshot,
      NvidiaGpuDetector.DetectionResult gpuDetection,
      TensorRtRepairContext context)
      throws TensorRtTargetInvalidException {
    if (context != null) {
      requireValidDirectedTensorRtTarget(context);
    }
    return inspectTensorRtInstallUnchecked(snapshot, gpuDetection, context);
  }

  private static TensorRtInstallStatus inspectTensorRtInstallUnchecked(
      SetupSnapshot snapshot,
      NvidiaGpuDetector.DetectionResult gpuDetection,
      TensorRtRepairContext context) {
    TensorRtInstallSpec spec = buildTensorRtInstallSpec(snapshot, context);
    boolean platformSupported = isWindowsPlatform();
    boolean managedTargetAvailable = spec.targetEnginePath != null;
    boolean gpuDetectionComplete = gpuDetection != null;
    boolean gpuDetected = gpuDetectionComplete && gpuDetection.detected;
    boolean hardwareEligible = NvidiaGpuDetector.supportsTensorRtHardware(gpuDetection);
    boolean sourceAllowed = isTensorRtSourceProfileAllowed(snapshot);
    boolean enginePresent =
        spec.targetEnginePath != null && Files.isRegularFile(spec.targetEnginePath);
    boolean runtimeReady = inspectTensorRtLaunchRuntime(spec.targetEnginePath).ready;
    boolean engineCurrent = isCurrentTensorRtEngineBinary(spec.targetEnginePath);
    boolean companionReady = hasUsableTensorRtHumanSlCompanion(spec.targetEnginePath, context);
    boolean profileActive = isTensorRtEngineActive(snapshot, spec);
    boolean installed = enginePresent && runtimeReady && engineCurrent && companionReady;
    boolean applicable = platformSupported && sourceAllowed;
    boolean downloaded = enginePresent;
    boolean active = installed && profileActive;
    boolean repairable = platformSupported && managedTargetAvailable;
    boolean weightReady = snapshot != null && snapshot.hasWeight();
    boolean gtpReady =
        snapshot != null
            && snapshot.gtpConfigPath != null
            && Files.isRegularFile(snapshot.gtpConfigPath);
    List<String> activationMissingItems = new ArrayList<String>();
    if (gpuDetectionComplete && !hardwareEligible) {
      activationMissingItems.add(TensorRtInstallStatus.MISSING_NVIDIA_GPU);
    }
    if (!runtimeReady) {
      activationMissingItems.add(TensorRtInstallStatus.MISSING_RUNTIME);
    }
    if (!companionReady) {
      activationMissingItems.add(TensorRtInstallStatus.MISSING_COMPANION);
    }
    if (!enginePresent) {
      activationMissingItems.add(TensorRtInstallStatus.MISSING_ENGINE);
    } else if (!engineCurrent) {
      activationMissingItems.add(TensorRtInstallStatus.MISSING_ENGINE_STALE);
    }
    if (!weightReady) {
      activationMissingItems.add(TensorRtInstallStatus.MISSING_WEIGHT);
    }
    if (!gtpReady) {
      activationMissingItems.add(TensorRtInstallStatus.MISSING_GTP_CONFIG);
    }
    boolean activatable = activationMissingItems.isEmpty();
    NvidiaGpuDetector.TensorRtRecommendation recommendation =
        gpuDetection == null
            ? NvidiaGpuDetector.TensorRtRecommendation.UNKNOWN
            : gpuDetection.recommendation;
    String recommendationText = tensorRtRecommendationText(gpuDetection);
    long requiredDownloadBytes =
        runtimeReady
            ? (engineCurrent ? 0L : spec.katagoSizeBytes)
                + (spec.companionDownloadNeeded ? spec.companionSizeBytes : 0L)
            : spec.totalDownloadBytes;
    String detail;
    if (!platformSupported) {
      detail =
          resource(
              "AutoSetup.tensorRtNotApplicable",
              "TensorRT acceleration is only available on Windows NVIDIA packages.");
    } else if (gpuDetectionComplete && !gpuDetected) {
      detail =
          resource(
              "AutoSetup.gpuDetectNotFound",
              "No NVIDIA GPU detected, or NVIDIA driver information is unavailable.");
    } else if (gpuDetectionComplete && !hardwareEligible) {
      detail = recommendationText;
    } else if (!sourceAllowed && !gpuDetectionComplete) {
      detail =
          resource(
              "AutoSetup.tensorRtNeedNvidia",
              "TensorRT is optional for RTX 30 series and earlier in the unified Windows NVIDIA"
                  + " package. RTX 40/50 should use CUDA.");
    } else if (enginePresent && runtimeReady && engineCurrent && !companionReady) {
      detail =
          resource(
              "HumanSlGame.error.tensorRtCompanionMissing",
              "The TensorRT engine is current, but its verified CUDA 12.8/cuDNN 9 HumanSL companion"
                  + " is missing. Click Install TensorRT acceleration to repair it.");
    } else if (enginePresent && runtimeReady && !engineCurrent) {
      detail =
          String.format(
              Locale.ROOT,
              resource(
                  "AutoSetup.tensorRtEngineUpgradeAvailable",
                  "The TensorRT runtime is ready, but its KataGo engine is outdated. Upgrade the"
                      + " engine only (%s); existing runtime files will be reused."),
              formatBytes(spec.katagoSizeBytes));
    } else if (installed) {
      detail =
          active
              ? resource("AutoSetup.tensorRtEnabled", "TensorRT acceleration is enabled.")
              : resource(
                  "AutoSetup.tensorRtInstalledNotSelected",
                  "TensorRT acceleration is installed. Click Enable TensorRT acceleration to use"
                      + " it.");
    } else if (enginePresent) {
      detail =
          resource(
              "AutoSetup.tensorRtDownloadedRuntimeMissing",
              "TensorRT engine files are present, but runtime files are incomplete. Click Install"
                  + " TensorRT acceleration to finish setup.");
    } else {
      detail =
          String.format(
              Locale.ROOT,
              resource("AutoSetup.tensorRtAvailable", "Optional TensorRT download: about %s. %s"),
              formatBytes(spec.totalDownloadBytes),
              recommendationText);
    }
    return new TensorRtInstallStatus(
        applicable,
        downloaded,
        installed,
        active,
        spec.targetEnginePath,
        getNvidiaRuntimeDir(),
        requiredDownloadBytes,
        detail,
        gpuDetection,
        recommendation,
        recommendationText,
        gpuDetectionComplete,
        gpuDetected,
        hardwareEligible,
        platformSupported,
        managedTargetAvailable,
        runtimeReady,
        companionReady,
        enginePresent,
        engineCurrent,
        profileActive,
        repairable,
        activatable,
        activationMissingItems);
  }

  public static boolean canInstallTensorRt(SetupSnapshot snapshot) {
    TensorRtInstallStatus status = inspectTensorRtInstall(snapshot);
    return status.applicable && (!status.installed || !status.active);
  }

  public static boolean canRepairTensorRt(SetupSnapshot snapshot) {
    return canRepairTensorRt(snapshot, null);
  }

  public static boolean canRepairTensorRt(SetupSnapshot snapshot, TensorRtRepairContext context) {
    if (context != null && !isValidDirectedTensorRtTarget(context)) {
      return false;
    }
    TensorRtInstallStatus status = inspectTensorRtInstallUnchecked(snapshot, null, context);
    return status.repairable
        && (!status.runtimeReady
            || !status.companionReady
            || !status.enginePresent
            || !status.engineCurrent);
  }

  public static boolean canRepairTensorRt(
      SetupSnapshot snapshot,
      NvidiaGpuDetector.DetectionResult gpuDetection,
      TensorRtRepairContext context) {
    if (context != null && !isValidDirectedTensorRtTarget(context)) {
      return false;
    }
    TensorRtInstallStatus status = inspectTensorRtInstallUnchecked(snapshot, gpuDetection, context);
    return status.gpuDetectionComplete
        && status.hardwareEligible
        && status.repairable
        && (!status.runtimeReady
            || !status.companionReady
            || !status.enginePresent
            || !status.engineCurrent);
  }

  public static boolean shouldStartTensorRtComponentRepair(TensorRtRepairContext contextAtClick) {
    return contextAtClick == null || isValidDirectedTensorRtTarget(contextAtClick);
  }

  public static boolean canActivateTensorRt(SetupSnapshot snapshot) {
    TensorRtInstallStatus status = inspectTensorRtInstall(snapshot);
    return status.activatable && !status.profileActive;
  }

  public static boolean canActivateTensorRt(
      SetupSnapshot snapshot, NvidiaGpuDetector.DetectionResult gpuDetection) {
    TensorRtInstallStatus status = inspectTensorRtInstall(snapshot, gpuDetection);
    return status.gpuDetectionComplete
        && status.hardwareEligible
        && status.activatable
        && !status.profileActive;
  }

  public static boolean canSwitchBackToCuda(SetupSnapshot snapshot) {
    if (snapshot == null
        || !snapshot.hasEngine()
        || !snapshot.hasConfigs()
        || !snapshot.hasWeight()) {
      return false;
    }
    TensorRtInstallStatus status = inspectTensorRtInstall(snapshot);
    return status.applicable && status.active;
  }

  public static SetupResult downloadAndInstallTensorRt(
      SetupSnapshot snapshot, ProgressListener listener, DownloadSession session)
      throws IOException {
    repairTensorRtComponents(snapshot, listener, session);
    TensorRtInstallStatus status = inspectTensorRtInstall(snapshot);
    if (status.activatable) {
      return applyInstalledTensorRt(snapshot);
    }
    TensorRtInstallSpec spec = buildTensorRtInstallSpec(snapshot);
    if (spec.targetEnginePath == null || !Files.isRegularFile(spec.targetEnginePath)) {
      throw new IOException(
          resource(
              "AutoSetup.tensorRtRuntimeMissing",
              "TensorRT runtime is not installed. Open KataGo Auto Setup and install TensorRT"
                  + " acceleration, or switch back to CUDA/OpenCL."));
    }
    Path companionSource = resolveTensorRtInstallCompanionSource(snapshot, spec.targetEnginePath);
    if (!ensureTensorRtHumanSlCompanion(spec.targetEnginePath, companionSource)) {
      throw new IOException(tensorRtCompanionMissingMessage());
    }
    SetupSnapshot activationSnapshot = snapshot;
    return observeTensorRtStage(
        MaintenanceObservation.STAGE_APPLY_CONFIG,
        () -> applyTensorRtEngineProfile(activationSnapshot, spec));
  }

  public static TensorRtInstallStatus repairTensorRtComponents(
      SetupSnapshot snapshot, ProgressListener listener, DownloadSession session)
      throws IOException {
    return repairTensorRtComponents(snapshot, listener, session, null);
  }

  public static TensorRtInstallStatus repairTensorRtComponents(
      SetupSnapshot snapshot,
      ProgressListener listener,
      DownloadSession session,
      TensorRtRepairContext context)
      throws IOException {
    if (context != null) {
      requireValidDirectedTensorRtTarget(context);
    }
    if (snapshot == null) {
      snapshot = KataGoAutoSetupHelper.inspectLocalSetup();
    }
    if (!isWindowsPlatform()) {
      throw new IOException(
          resource(
              "AutoSetup.tensorRtNotApplicable",
              "TensorRT acceleration is only available on Windows NVIDIA packages."));
    }
    TensorRtInstallSpec spec = buildTensorRtInstallSpec(snapshot, context);
    if (spec.targetEnginePath == null) {
      throw new IOException(
          resource(
              "AutoSetup.tensorRtNotApplicable",
              "TensorRT acceleration is only available on Windows NVIDIA packages."));
    }
    DownloadSession activeSession = session != null ? session : new DownloadSession();
    Path runtimeDir = getNvidiaRuntimeDir();
    Files.createDirectories(runtimeDir);
    long lockStarted = System.nanoTime();
    try (FileChannel lockChannel =
            FileChannel.open(
                runtimeDir.resolve(TENSORRT_INSTALL_LOCK_NAME),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        FileLock installLock = lockChannel.tryLock()) {
      if (installLock == null) {
        IOException error = new IOException(tensorRtInstallAlreadyRunningMessage());
        MaintenanceObservation.record(
            MaintenanceObservation.OPERATION_TENSORRT_SETUP,
            MaintenanceObservation.STAGE_LOCK,
            MaintenanceObservation.OUTCOME_FAILED,
            MaintenanceObservation.elapsedMillis(lockStarted),
            MaintenanceObservation.REASON_FILE_LOCKED);
        throw error;
      }
      MaintenanceObservation.record(
          MaintenanceObservation.OPERATION_TENSORRT_SETUP,
          MaintenanceObservation.STAGE_LOCK,
          MaintenanceObservation.OUTCOME_SUCCESS,
          MaintenanceObservation.elapsedMillis(lockStarted),
          null);
      return repairTensorRtComponentsLocked(
          snapshot, listener, activeSession, spec, runtimeDir, context);
    } catch (OverlappingFileLockException e) {
      IOException error = new IOException(tensorRtInstallAlreadyRunningMessage(), e);
      MaintenanceObservation.record(
          MaintenanceObservation.OPERATION_TENSORRT_SETUP,
          MaintenanceObservation.STAGE_LOCK,
          MaintenanceObservation.OUTCOME_FAILED,
          MaintenanceObservation.elapsedMillis(lockStarted),
          MaintenanceObservation.REASON_FILE_LOCKED);
      throw error;
    }
  }

  public static SetupResult applyInstalledTensorRt(SetupSnapshot snapshot) throws IOException {
    if (snapshot == null) {
      snapshot = KataGoAutoSetupHelper.inspectLocalSetup();
    }
    if (!isWindowsPlatform()) {
      throw new IOException(
          resource(
              "AutoSetup.tensorRtNotApplicable",
              "TensorRT acceleration is only available on Windows NVIDIA packages."));
    }
    TensorRtInstallStatus status = inspectTensorRtInstall(snapshot);
    if (!status.activatable) {
      throw new TensorRtActivationException(status.activationMissingItems);
    }
    TensorRtInstallSpec spec = buildTensorRtInstallSpec(snapshot);
    if (!Files.isRegularFile(spec.targetEnginePath)
        || !inspectNvidiaRuntime(spec.targetEnginePath).ready) {
      throw new IOException(
          resource(
              "AutoSetup.tensorRtRuntimeMissing",
              "TensorRT runtime is not installed. Open KataGo Auto Setup and install TensorRT"
                  + " acceleration, or switch back to CUDA/OpenCL."));
    }
    if (!isCurrentTensorRtEngineBinary(spec.targetEnginePath)) {
      throw new IOException(
          resource(
              "AutoSetup.tensorRtEngineUpgradeRequired",
              "The installed TensorRT engine is outdated. Upgrade it in KataGo Auto Setup before"
                  + " using Transformer weights; existing runtime files will be reused."));
    }
    Path runtimeDir = getNvidiaRuntimeDir();
    Files.createDirectories(runtimeDir);
    try (FileChannel lockChannel =
            FileChannel.open(
                runtimeDir.resolve(TENSORRT_INSTALL_LOCK_NAME),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        FileLock installLock = lockChannel.tryLock()) {
      if (installLock == null) {
        throw new IOException(tensorRtInstallAlreadyRunningMessage());
      }
      Path companionSource = resolveTensorRtInstallCompanionSource(snapshot, spec.targetEnginePath);
      if (!ensureTensorRtHumanSlCompanion(spec.targetEnginePath, companionSource)) {
        throw new IOException(tensorRtCompanionMissingMessage());
      }
      SetupSnapshot activationSnapshot = snapshot;
      return observeTensorRtStage(
          MaintenanceObservation.STAGE_APPLY_CONFIG,
          () -> applyTensorRtEngineProfile(activationSnapshot, spec));
    } catch (OverlappingFileLockException e) {
      throw new IOException(tensorRtInstallAlreadyRunningMessage(), e);
    }
  }

  public static SetupResult applyBundledCudaProfile(SetupSnapshot snapshot) throws IOException {
    return applyBundledCudaProfile(snapshot, new DownloadSession());
  }

  public static SetupResult applyBundledCudaProfile(SetupSnapshot snapshot, DownloadSession session)
      throws IOException {
    session.throwIfCancelled();
    if (snapshot == null) {
      snapshot = KataGoAutoSetupHelper.inspectLocalSetup();
    }
    snapshot = withBundledCudaEngine(snapshot);
    if (!snapshot.hasEngine()) {
      throw new IOException(
          resource("AutoSetup.missingEngine", "No local KataGo binary was found."));
    }
    if (snapshot.gtpConfigPath == null || !Files.isRegularFile(snapshot.gtpConfigPath)) {
      throw new IOException(
          resource("AutoSetup.missingConfig", "No KataGo config file was found."));
    }
    if (!snapshot.hasWeight()) {
      throw new IOException(
          resource("AutoSetup.missingWeight", "No local KataGo weight file was found."));
    }
    if (isWindowsPlatform() && isNvidiaBundledPath(snapshot.enginePath)) {
      CudaKernelOptions.Choice kernelChoice = CudaKernelOptions.Choice.current();
      ensureBundledRuntimeReady(
          snapshot.enginePath,
          buildBenchmarkCommand(snapshot, kernelChoice),
          null,
          null,
          null,
          kernelChoice);
    }
    // Last cancellation point: once persistence starts, deliver its result even after a late stop.
    session.throwIfCancelled();
    return KataGoAutoSetupHelper.applyAutoSetup(
        snapshot.withActiveWeight(snapshot.activeWeightPath), true);
  }

  /** Keep CUDA profiles intact; replace an active TensorRT executable with installed CUDA. */
  static SetupSnapshot withBundledCudaEngine(SetupSnapshot snapshot) throws IOException {
    if (!isTensorRtBackend(resolveNvidiaBackend(snapshot.enginePath))) {
      return snapshot;
    }
    // Prefer the installed CUDA profiles over the CUDA 12 companion, including CUDA 13 packages.
    for (Path root : new Path[] {snapshot.appRoot, snapshot.workingDir}) {
      for (Path base : root == null ? new Path[0] : new Path[] {root, root.resolve("app")}) {
        Path engines = base.resolve("engines/katago");
        for (String dir :
            List.of(
                "windows-x64",
                NVIDIA_ENGINE_DIR,
                NVIDIA_CUDA13_ENGINE_DIR,
                NVIDIA50_CUDA_ENGINE_DIR)) {
          Path candidate = engines.resolve(dir).resolve("katago.exe");
          String backend = resolveNvidiaBackend(candidate);
          if (Files.isRegularFile(candidate)
              && (NVIDIA_BACKEND.equals(backend) || NVIDIA50_CUDA_BACKEND.equals(backend))) {
            return snapshot.withEnginePath(candidate);
          }
        }
      }
    }
    Path companion = packagedHumanSlCompanionPath(snapshot.enginePath);
    if (isVerifiedPackagedHumanSlCompanion(companion)) {
      return snapshot.withEnginePath(companion);
    }
    throw new IOException(resource("AutoSetup.missingEngine", "No local KataGo binary was found."));
  }

  private static TensorRtInstallStatus repairTensorRtComponentsLocked(
      SetupSnapshot snapshot,
      ProgressListener listener,
      DownloadSession activeSession,
      TensorRtInstallSpec spec,
      Path runtimeDir,
      TensorRtRepairContext context)
      throws IOException {
    activeSession.throwIfCancelled();
    boolean runtimeReady = inspectTensorRtLaunchRuntime(spec.targetEnginePath).ready;
    boolean engineCurrent = isCurrentTensorRtEngineBinary(spec.targetEnginePath);
    Path reusableCompanion = resolveTensorRtInstallCompanionSource(snapshot, spec.targetEnginePath);
    boolean companionReady = hasUsableCompanionForRepair(spec.targetEnginePath, context);
    boolean companionDownloadNeeded =
        !companionReady && reusableCompanion == null && spec.companionDownloadNeeded;
    long companionBytes = companionDownloadNeeded ? Math.max(0L, spec.companionSizeBytes) : 0L;
    long runtimeBundleBytes = tensorRtRuntimeBundleBytes(spec);
    long effectiveTotalBytes = 0L;
    if (!engineCurrent) {
      effectiveTotalBytes += Math.max(0L, spec.katagoSizeBytes);
    }
    if (!runtimeReady && !Boolean.getBoolean(TENSORRT_SKIP_RUNTIME_FOR_TESTS_PROPERTY)) {
      effectiveTotalBytes += runtimeBundleBytes;
    }
    if (!runtimeReady && hasRuntimeFixtureOverride()) {
      effectiveTotalBytes += Math.max(0L, runtimeFixtureSizeBytes());
    }
    if (companionDownloadNeeded) {
      effectiveTotalBytes += companionBytes;
    }
    if (engineCurrent && runtimeReady && companionReady) {
      notifyProgress(
          listener,
          resource("AutoSetup.tensorRtReady", "TensorRT acceleration is installed."),
          effectiveTotalBytes,
          effectiveTotalBytes);
      return inspectTensorRtInstallUnchecked(snapshot, null, context);
    }
    notifyProgress(
        listener,
        resource("AutoSetup.tensorRtPreparing", "Preparing TensorRT download..."),
        0L,
        effectiveTotalBytes);

    Path cacheDir = runtimeDir.resolve(NVIDIA_RUNTIME_DOWNLOAD_CACHE_DIR);
    Files.createDirectories(cacheDir);
    List<Path> completedArchives = new ArrayList<Path>();
    long completedBytes = 0L;
    Path katagoArchive = null;
    if (!engineCurrent) {
      RuntimePackageSpec katagoPackage =
          new RuntimePackageSpec(
              "KataGo TensorRT",
              TENSORRT_KATAGO_VERSION,
              spec.katagoUrl,
              spec.katagoSha256,
              spec.katagoSizeBytes,
              "katago-tensorrt");
      katagoArchive =
          downloadPackageWithAggregateProgress(
              katagoPackage,
              cacheDir.resolve(katagoPackage.fileName()),
              activeSession,
              listener,
              completedBytes,
              effectiveTotalBytes);
      completedArchives.add(katagoArchive);
      completedBytes += Math.max(0L, katagoPackage.sizeBytes);
    }

    Path extractedCompanion = null;
    if (companionDownloadNeeded) {
      RuntimePackageSpec companionPackage =
          new RuntimePackageSpec(
              "HumanSL CUDA companion",
              TENSORRT_KATAGO_VERSION,
              spec.companionUrl,
              spec.companionSha256,
              spec.companionSizeBytes,
              "windows-nvidia-companion");
      Path companionArchive =
          downloadPackageWithAggregateProgress(
              companionPackage,
              cacheDir.resolve(companionPackage.fileName()),
              activeSession,
              listener,
              completedBytes,
              effectiveTotalBytes);
      completedArchives.add(companionArchive);
      completedBytes += Math.max(0L, companionPackage.sizeBytes);
      extractedCompanion =
          extractVerifiedCompanionExecutable(companionArchive, cacheDir, activeSession);
    }

    Path licenseDir = runtimeDir.resolve("licenses").resolve("nvidia-runtime");
    if (!runtimeReady && hasRuntimeFixtureOverride()) {
      RuntimePackageSpec runtimeFixture = runtimeFixturePackage();
      Path archivePath =
          downloadPackageWithAggregateProgress(
              runtimeFixture,
              cacheDir.resolve(runtimeFixture.fileName()),
              activeSession,
              listener,
              completedBytes,
              effectiveTotalBytes);
      completedArchives.add(archivePath);
      completedBytes += Math.max(0L, runtimeFixture.sizeBytes);
      activeSession.throwIfCancelled();
      notifyProgress(
          listener,
          resource("AutoSetup.tensorRtExtracting", "Extracting TensorRT files...")
              + " "
              + runtimeFixture.displayName,
          Math.min(completedBytes, effectiveTotalBytes),
          effectiveTotalBytes);
      extractRuntimePackage(runtimeFixture, archivePath, runtimeDir, licenseDir);
      writePinnedCuda12_8NvrtcRuntimeManifest(runtimeDir);
    } else if (!runtimeReady && !Boolean.getBoolean(TENSORRT_SKIP_RUNTIME_FOR_TESTS_PROPERTY)) {
      String nvidiaDownloadHost =
          chooseTensorRtNvidiaDownloadHost(activeSession, listener, effectiveTotalBytes);
      List<RuntimePackageSpec> runtimePackages = resolveTensorRtRuntimePackages(nvidiaDownloadHost);
      for (RuntimePackageSpec runtimePackage : runtimePackages) {
        Path archivePath =
            downloadPackageWithAggregateProgress(
                runtimePackage,
                cacheDir.resolve(runtimePackage.fileName()),
                activeSession,
                listener,
                completedBytes,
                effectiveTotalBytes);
        completedArchives.add(archivePath);
        completedBytes += Math.max(0L, runtimePackage.sizeBytes);
        activeSession.throwIfCancelled();
        notifyProgress(
            listener,
            resource("AutoSetup.tensorRtExtracting", "Extracting TensorRT files...")
                + " "
                + runtimePackage.displayName,
            Math.min(completedBytes, effectiveTotalBytes),
            effectiveTotalBytes);
        observeTensorRtStage(
            MaintenanceObservation.STAGE_EXTRACT,
            () -> extractRuntimePackage(runtimePackage, archivePath, runtimeDir, licenseDir));
      }
      writeRuntimeManifest(runtimeDir, runtimePackages);
    }

    Path companionSource = reusableCompanion != null ? reusableCompanion : extractedCompanion;
    if (katagoArchive != null) {
      activeSession.throwIfCancelled();
      notifyProgress(
          listener,
          resource("AutoSetup.tensorRtExtracting", "Extracting TensorRT files..."),
          Math.min(completedBytes, effectiveTotalBytes),
          effectiveTotalBytes);
      if (context != null) {
        requireValidDirectedTensorRtTarget(context);
      }
      Path archiveCompanion = reusableCompanion != null ? reusableCompanion : null;
      installTensorRtKataGoArchive(
          katagoArchive, spec.targetEngineDir, archiveCompanion, activeSession, context);
    }
    if (!hasCurrentPackagedHumanSlCompanion(spec.targetEnginePath) && companionSource != null) {
      if (context != null) {
        requireValidDirectedTensorRtTarget(context);
      }
      installVerifiedCompanionExecutable(spec.targetEnginePath, companionSource, context);
    }
    if (extractedCompanion != null) {
      Files.deleteIfExists(extractedCompanion);
    }
    activeSession.throwIfCancelled();
    if (!hasUsableCompanionForRepair(spec.targetEnginePath, context)
        && (companionDownloadNeeded || directedRepairRequiresPackagedCompanion(context))) {
      throw new IOException(tensorRtCompanionMissingMessage());
    }

    notifyProgress(
        listener,
        resource("AutoSetup.tensorRtCleaningCache", "Cleaning TensorRT download cache..."),
        effectiveTotalBytes,
        effectiveTotalBytes);
    observeTensorRtStage(
        MaintenanceObservation.STAGE_CACHE_CLEANUP,
        () -> cleanupCompletedTensorRtDownloadArchives(cacheDir, completedArchives));
    notifyProgress(
        listener,
        resource("AutoSetup.tensorRtRepairDone", "TensorRT components repaired."),
        effectiveTotalBytes,
        effectiveTotalBytes);
    return inspectTensorRtInstallUnchecked(snapshot, null, context);
  }

  private static long tensorRtRuntimeBundleBytes(TensorRtInstallSpec spec) {
    long companionInSpec =
        spec.companionDownloadNeeded ? Math.max(0L, spec.companionSizeBytes) : 0L;
    return Math.max(0L, spec.totalDownloadBytes - spec.katagoSizeBytes - companionInSpec);
  }

  private static SetupResult applyTensorRtEngineProfile(
      SetupSnapshot snapshot, TensorRtInstallSpec spec) throws IOException {
    SetupSnapshot tensorRtSnapshot = snapshot.withEnginePath(spec.targetEnginePath);
    return KataGoAutoSetupHelper.applyEngineProfile(
        tensorRtSnapshot, TENSORRT_ENGINE_NAME, true, spec.targetEnginePath);
  }

  private static void observeTensorRtStage(String stage, MaintenanceObservation.IoTask task)
      throws IOException {
    MaintenanceObservation.runStage(MaintenanceObservation.OPERATION_TENSORRT_SETUP, stage, task);
  }

  private static <T> T observeTensorRtStage(String stage, MaintenanceObservation.IoCall<T> task)
      throws IOException {
    return MaintenanceObservation.callStage(
        MaintenanceObservation.OPERATION_TENSORRT_SETUP, stage, task);
  }

  private static void recordTensorRt(String stage, String outcome, long durationMs, String reason) {
    MaintenanceObservation.record(
        MaintenanceObservation.OPERATION_TENSORRT_SETUP, stage, outcome, durationMs, reason);
  }

  private static void recordTensorRtFailure(String stage, long durationMs, Throwable error) {
    MaintenanceObservation.recordFailure(
        MaintenanceObservation.OPERATION_TENSORRT_SETUP, stage, durationMs, error);
  }

  private static String tensorRtInstallAlreadyRunningMessage() {
    return resource(
        "AutoSetup.tensorRtInstallAlreadyRunning",
        "TensorRT installation is already running in another KG-next window. Please wait for"
            + " it to finish.");
  }

  private static String tensorRtCompanionMissingMessage() {
    return resource(
        "HumanSlGame.error.tensorRtCompanionMissing",
        "AI Coach requires a verified CUDA 12.8/cuDNN 9 companion for TensorRT. "
            + "Repair or reinstall the unified NVIDIA CUDA package, then install TensorRT again.");
  }

  /**
   * Makes the TensorRT directory's companion current when a verified local source exists; without
   * one, the previous pin's companion or a configured CUDA engine still serves AI Coach.
   */
  private static boolean ensureTensorRtHumanSlCompanion(
      Path tensorRtEnginePath, Path companionSource) throws IOException {
    if (hasCurrentPackagedHumanSlCompanion(tensorRtEnginePath)) {
      return true;
    }
    if (companionSource != null) {
      repairTensorRtHumanSlCompanion(tensorRtEnginePath, companionSource);
      return hasCurrentPackagedHumanSlCompanion(tensorRtEnginePath);
    }
    return hasUsablePackagedHumanSlCompanion(tensorRtEnginePath)
        || resolveConfiguredHumanSlCudaFallback(tensorRtEnginePath) != null;
  }

  public static BenchmarkResult getStoredBenchmarkResult(EngineData entry) {
    if (entry == null
        || entry.threadPolicy == null
        || EngineThreadPolicy.recommendedThreads(entry) <= 0) return null;
    JSONObject stored = entry.threadPolicy;
    return new BenchmarkResult(
        EngineThreadPolicy.recommendedThreads(entry),
        stored.optInt("katago-benchmark-current-threads", 0),
        stored.optString("katago-benchmark-backend", ""),
        stored.optString("katago-benchmark-summary", ""),
        stored.optLong("katago-benchmark-updated-at", 0L),
        stored.optString("katago-benchmark-topology", ""),
        stored.optInt("katago-benchmark-nn-server-threads", 0),
        stored.optInt("katago-benchmark-batch-size", 0),
        stored.optDouble("katago-benchmark-visits-per-second", 0.0),
        stored.optDouble("katago-benchmark-nn-evals-per-second", 0.0),
        stored.optDouble("katago-benchmark-average-batch-size", 0.0),
        null,
        KataGoBenchmarkSettings.fromJson(
            stored.optJSONObject("katago-benchmark-measured-settings")));
  }

  public static BenchmarkResult getStoredBenchmarkResult(SetupSnapshot snapshot) {
    return snapshot == null
        ? null
        : getStoredBenchmarkResult(EngineThreadPolicy.findSavedEntry(snapshot.savedEntryId));
  }

  /** A conservative GTP throughput reference; unknown settings are not a match. */
  public static double getMeasuredBenchmarkSpeed(SetupSnapshot snapshot) {
    if (snapshot == null) return 0.0;
    EngineData entry = EngineThreadPolicy.findSavedEntry(snapshot.savedEntryId);
    BenchmarkResult result = getStoredBenchmarkResult(entry);
    // A display check, not a launch: the INT8 part comes from stored results only.
    CudaKernelOptions.Choice kernelChoice = CudaKernelOptions.Choice.currentCached();
    if (result == null
        || !result.hasMeasuredRecommendation()
        // The flat measurement metadata does not prove a fixed Metal candidate's device mapping.
        || result.measuredSettings.source() == KataGoBenchmarkSettings.Source.EXPERIMENTAL_PROFILE
        || result.measuredSettings.requiresDeviceMapping()
        || result.measuredSettings.nnServerThreadsPerModel() <= 0
        || result.measuredSettings.maxBatchSize() <= 0
        || !EngineThreadPolicy.environmentStatus(entry, kernelChoice).isEmpty()) return 0.0;
    List<String> launch =
        applyEntryLaunchPolicy(
            snapshotSourceCommand(snapshot), snapshot.enginePath, entry, kernelChoice);
    KataGoCommandSpec spec = KataGoCommandSpec.parse(launch);
    KataGoBenchmarkSettings measured = result.measuredSettings;
    return spec.overrideValue("numSearchThreads")
                .orElse("")
                .equals(String.valueOf(measured.searchThreads()))
            && spec.overrideValue("numNNServerThreadsPerModel")
                .orElse("")
                .equals(String.valueOf(measured.nnServerThreadsPerModel()))
            && spec.overrideValue("nnMaxBatchSize")
                .orElse("")
                .equals(String.valueOf(measured.maxBatchSize()))
        ? result.visitsPerSecond
        : 0.0;
  }

  public static BenchmarkResult runBenchmark(
      SetupSnapshot snapshot, ProgressListener listener, DownloadSession session)
      throws IOException {
    return runBenchmark(snapshot, listener, session, CudaKernelOptions.Choice.current());
  }

  private static BenchmarkResult runBenchmark(
      SetupSnapshot snapshot,
      ProgressListener listener,
      DownloadSession session,
      CudaKernelOptions.Choice kernelChoice)
      throws IOException {
    return runBenchmark(snapshot, listener, session, kernelChoice, resolved -> {});
  }

  /** Receives the kernel choice a benchmark resolved, before its command is built. */
  @FunctionalInterface
  private interface ResolvedKernelChoiceRecorder {
    void record(CudaKernelOptions.Choice resolved) throws IOException;
  }

  private static BenchmarkResult runBenchmark(
      SetupSnapshot snapshot,
      ProgressListener listener,
      DownloadSession session,
      CudaKernelOptions.Choice kernelChoice,
      ResolvedKernelChoiceRecorder recorder)
      throws IOException {
    if (snapshot == null) {
      snapshot = KataGoAutoSetupHelper.inspectLocalSetup();
    }
    try {
      validateBenchmarkSnapshot(snapshot);
      CudaKernelOptions.Choice resolved =
          checkBenchmarkRuntime(snapshot, benchmarkArguments(snapshot), kernelChoice, session);
      recorder.record(resolved);
      List<String> command = buildBenchmarkCommand(snapshot, resolved);
      String output =
          runBenchmarkProcess(snapshot, command, listener, session, 0, false, resolved);
      BenchmarkResult result = parseBenchmarkOutput(output);
      if (result == null) throw benchmarkOutputFailure(snapshot, output, null);
      return withResolvedBenchmarkBackend(result, snapshot);
    } catch (IOException failure) {
      throw protectBenchmarkFailure(snapshot, failure);
    }
  }

  private static BenchmarkResult withResolvedBenchmarkBackend(
      BenchmarkResult result, SetupSnapshot snapshot) {
    if (result == null) {
      return null;
    }
    String resolved =
        resolveBenchmarkBackendLabel(
            snapshot == null ? null : snapshot.enginePath, result.backendLabel);
    if (resolved.equals(result.backendLabel)) {
      return result;
    }
    return new BenchmarkResult(
        result.recommendedThreads,
        result.currentThreads,
        resolved,
        result.summary,
        result.completedAtMillis,
        result.topologyLabel,
        result.nnServerThreadsPerModel,
        result.maxBatchSize,
        result.visitsPerSecond,
        result.nnEvalsPerSecond,
        result.averageBatchSize,
        result.tuningProfile,
        result.measuredSettings);
  }

  static String resolveBenchmarkBackendLabel(Path enginePath, String reportedBackend) {
    String reported = reportedBackend == null ? "" : reportedBackend.trim();
    if (!reported.isEmpty()) {
      return reported;
    }

    String nvidiaBackend = resolveNvidiaBackend(enginePath);
    if (isTensorRtBackend(nvidiaBackend)) {
      return "TensorRT";
    }
    if (!Utils.isBlank(nvidiaBackend)) {
      return "CUDA";
    }

    String marker = readEngineBackendMarker(enginePath).trim().toLowerCase(Locale.ROOT);
    if (marker.startsWith("rocm")) {
      return "ROCm";
    }
    switch (marker) {
      case "opencl":
        return "OpenCL";
      case "metal":
        return "Metal";
      case "directml":
        return "DirectML";
      case "openvino":
        return "OpenVINO";
      case "cpu":
      case "eigen":
        return "Eigen (CPU)";
      default:
        return "";
    }
  }

  public static String benchmarkUnavailableReason(SetupSnapshot snapshot) {
    if (snapshot == null || snapshot.enginePath == null) {
      return KataGoAutoSetupHelper.missingEngineMessage();
    }
    String source = snapshot.discovery == null ? "" : snapshot.discovery.sourceCommand;
    List<String> executable = List.of(snapshot.enginePath.toString());
    if (EngineThreadPolicy.isRemoteManaged(executable)
        || EngineThreadPolicy.isRemoteManaged(source, false)) {
      return resource(
          "EngineThreadPolicy.remoteManaged", "Search threads are managed by the remote server.");
    }
    if ((!source.isEmpty() && !EngineThreadPolicy.isLocalKataGoCommand(source, false))
        || !KataGoAutoSetupHelper.looksLikeKataGoExecutable(snapshot.enginePath.toString())) {
      return resource(
          "EngineThreadPolicy.unknownBenchmarkTarget",
          "Cannot identify this target as a local KataGo engine.");
    }
    try {
      List<String> inputArguments = benchmarkInputArguments(snapshot);
      if (!Files.isRegularFile(snapshot.enginePath)) {
        return String.format(
            EngineThreadPolicy.message("benchmarkInputUnavailable"),
            snapshot.commandVisibility().engineOutput(snapshot.enginePath.toString()));
      }
      for (int i = 2; i + 1 < inputArguments.size(); i++) {
        String option = inputArguments.get(i);
        String value = inputArguments.get(++i);
        if (("-config".equals(option) || "-model".equals(option))
            && !Files.isRegularFile(Path.of(value))) {
          return String.format(
              EngineThreadPolicy.message("benchmarkInputUnavailable"),
              snapshot.commandVisibility().engineOutput(value));
        }
      }
    } catch (IllegalArgumentException invalid) {
      return String.format(
          EngineThreadPolicy.message("invalidBenchmarkCommand"),
          snapshot.commandVisibility().errorMessage(invalid));
    }
    return "";
  }

  private static void validateBenchmarkSnapshot(SetupSnapshot snapshot) throws IOException {
    String unavailableReason = benchmarkUnavailableReason(snapshot);
    if (!unavailableReason.isEmpty()) {
      throw snapshot != null && snapshot.commandVisibility().isHidden()
          ? new ProtectedBenchmarkFailure(unavailableReason)
          : new IOException(unavailableReason);
    }
  }

  /**
   * Check the benchmark's own arguments before applying KG-next's launch overrides. Otherwise
   * our provisional cudaUseInt8=false would look like a user override and block the INT8 probe.
   */
  private static CudaKernelOptions.Choice checkBenchmarkRuntime(
      SetupSnapshot snapshot,
      List<String> uncheckedCommand,
      CudaKernelOptions.Choice kernelChoice,
      DownloadSession session)
      throws IOException {
    DownloadSession activeSession = session != null ? session : new DownloadSession();
    activeSession.throwIfCancelled();
    if (isWindowsPlatform() && isNvidiaBundledPath(snapshot.enginePath)) {
      ensureBundledRuntimeReady(
          snapshot.enginePath, uncheckedCommand, null, null, null, kernelChoice);
    }
    try {
      return resolveCudaKernelChoice(
          snapshot.enginePath,
          uncheckedCommand,
          kernelChoice,
          LaunchPurpose.BENCHMARK,
          activeSession::isCancelled,
          process -> {});
    } catch (InterruptedIOException cancelled) {
      activeSession.throwIfCancelled();
      throw cancelled;
    }
  }

  private static String runBenchmarkProcess(
      SetupSnapshot snapshot,
      List<String> command,
      ProgressListener listener,
      DownloadSession session,
      int expectedThreadTests,
      boolean requireComputeIsolation,
      CudaKernelOptions.Choice kernelChoice)
      throws IOException {
    DownloadSession activeSession = session != null ? session : new DownloadSession();
    activeSession.throwIfCancelled();
    if (requireComputeIsolation) {
      requireLayeredBenchmarkComputeIsolation();
    }
    // The caller ran checkBenchmarkRuntime and built command with the choice it resolved.
    notifyProgress(
        listener,
        resource("AutoSetup.benchmarkStarting", "Starting KataGo benchmark..."),
        60L,
        1000L);

    ProcessBuilder processBuilder = new ProcessBuilder(command);
    processBuilder.redirectErrorStream(true);
    CommandLaunchHelper.configureProcessBuilder(
        processBuilder, CommandLaunchHelper.prepare(command));
    configureBundledProcessBuilder(processBuilder, snapshot.enginePath);
    processBuilder.directory(snapshot.executionDirectory.toFile());

    Process process;
    try {
      process = processBuilder.start();
    } catch (IOException e) {
      if (snapshot.commandVisibility().isHidden()) throw protectBenchmarkFailure(snapshot, e);
      throw new IOException(
          resource("AutoSetup.benchmarkFailed", "Unable to run KataGo benchmark right now.")
              + " "
              + e.getLocalizedMessage(),
          e);
    }
    if (activeSession.isCancelled()) {
      process.destroyForcibly();
      activeSession.throwIfCancelled();
    }
    if (requireComputeIsolation && !isLayeredBenchmarkComputeIsolated()) {
      process.destroyForcibly();
      throw benchmarkIsolationLostException();
    }
    notifyProgress(
        listener,
        resource("AutoSetup.benchmarkRunning", "KataGo benchmark is running..."),
        90L,
        1000L);

    StringBuilder output = new StringBuilder();
    BenchmarkProgressTracker progressTracker = new BenchmarkProgressTracker(expectedThreadTests);
    AtomicLong benchmarkStartedAt = new AtomicLong(System.currentTimeMillis());
    AtomicLong lastProgressAt = new AtomicLong(benchmarkStartedAt.get());
    AtomicInteger lastProgressPermille = new AtomicInteger(BENCHMARK_PRE_POSITION_PROGRESS_CAP);
    AtomicBoolean computeIsolationLost = new AtomicBoolean(false);
    Thread cancellationWatcher =
        startBenchmarkCancellationWatcher(
            process, activeSession, requireComputeIsolation, computeIsolationLost);
    Thread progressHeartbeat =
        startBenchmarkProgressHeartbeat(
            process,
            listener,
            activeSession,
            progressTracker,
            benchmarkStartedAt,
            lastProgressAt,
            lastProgressPermille);
    try {
      readBenchmarkOutput(
          process.getInputStream(),
          output,
          listener,
          activeSession,
          process,
          progressTracker,
          lastProgressAt,
          lastProgressPermille);
    } catch (IOException e) {
      process.destroyForcibly();
      if (activeSession.isCancelled()) {
        throw new DownloadCancelledException(
            resource("AutoSetup.benchmarkCancelled", "Benchmark stopped."));
      }
      if (computeIsolationLost.get()) {
        throw benchmarkIsolationLostException();
      }
      throw e;
    } finally {
      if (cancellationWatcher != null) {
        cancellationWatcher.interrupt();
      }
      if (progressHeartbeat != null) {
        progressHeartbeat.interrupt();
      }
    }

    try {
      activeSession.throwIfCancelled();
      int exitCode = process.waitFor();
      activeSession.throwIfCancelled();
      if (computeIsolationLost.get()) {
        throw benchmarkIsolationLostException();
      }
      if (requireComputeIsolation) {
        requireLayeredBenchmarkComputeIsolation();
      }
      if (exitCode != 0) {
        throw disableCudaInt8AfterBenchmarkFailure(
            snapshot.enginePath,
            output,
            kernelChoice,
            benchmarkOutputFailure(snapshot, output, exitCode));
      }
    } catch (InterruptedException e) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("KataGo benchmark interrupted");
    }
    notifyProgress(
        listener, resource("AutoSetup.benchmarkDone", "Benchmark complete."), 1000L, 1000L);
    return output.toString();
  }

  private static IOException benchmarkFailedException() {
    return new IOException(
        resource("AutoSetup.benchmarkFailed", "Unable to run KataGo benchmark right now."));
  }

  /** Only KG-next-composed details may pass through an enclosing hidden benchmark unchanged. */
  private static final class ProtectedBenchmarkFailure extends IOException {
    ProtectedBenchmarkFailure(String detail) {
      super(detail);
    }
  }

  private static IOException protectBenchmarkFailure(SetupSnapshot snapshot, IOException failure) {
    if (failure instanceof ProtectedBenchmarkFailure
        || failure instanceof DownloadCancelledException
        || failure instanceof BenchmarkPreemptedException
        || (snapshot != null && !snapshot.commandVisibility().isHidden())) return failure;
    // A cause or suppressed exception can contain the same paths as the top-level message.
    String detail = EngineCommandVisibility.HIDDEN.errorText(failure);
    if (failure instanceof InterruptedIOException interrupted) {
      InterruptedIOException safe = new InterruptedIOException(detail);
      safe.bytesTransferred = interrupted.bytesTransferred;
      return safe;
    }
    return new ProtectedBenchmarkFailure(detail);
  }

  /**
   * A benchmark that KG-next ran with INT8 and that failed with an INT8 failure line turns INT8 off
   * for its engine, driver and GPUs, and says so: the next measurement runs without it.
   */
  static IOException disableCudaInt8AfterBenchmarkFailure(
      Path enginePath,
      CharSequence output,
      CudaKernelOptions.Choice kernelChoice,
      IOException failure) {
    Optional<String> notice = recordCudaInt8BenchmarkFailure(enginePath, output, kernelChoice);
    if (notice.isEmpty()) return failure;
    // The notice is fixed text, so a hidden command's failure can carry it too.
    String message = failure.getMessage() + "\n" + notice.get();
    return failure instanceof ProtectedBenchmarkFailure
        ? new ProtectedBenchmarkFailure(message)
        : new IOException(message);
  }

  /**
   * Turns INT8 off after a failed benchmark that KG-next ran with INT8, the KataGo Auto Setup
   * measurement or an engine slot's benchmark, when its {@code output} holds an INT8 failure line.
   * Returns the text that tells the user, or empty when the run had no INT8 or no such line. INT8
   * stays off for the session even when the marker cannot be saved; the text then says so.
   */
  public static Optional<String> recordCudaInt8BenchmarkFailure(
      Path enginePath, CharSequence output, CudaKernelOptions.Choice kernelChoice) {
    if (kernelChoice == null
        || kernelChoice.int8() != CudaKernelOptions.Int8Decision.ACTIVE
        || output == null) {
      return Optional.empty();
    }
    Optional<String> failureLine = CudaInt8Support.firstFailureLine(output.toString());
    String signature = cudaInt8DisableSignature(enginePath);
    if (failureLine.isEmpty() || signature == null) return Optional.empty();
    String notice =
        resource(
            "AutoSetup.cudaInt8BenchmarkFailed",
            "The experimental INT8 kernels are now off. Run the benchmark again.");
    try {
      CudaInt8Support.writeDisableMarker(
          signature, CudaInt8Support.FailureReason.BENCHMARK_FAILED, failureLine.get());
    } catch (IOException | RuntimeException unsaved) {
      unsaved.printStackTrace();
      notice += " " + cudaInt8DisableNotSavedNotice();
    }
    return Optional.of(notice);
  }

  /**
   * Tells the user that INT8 is off for this session only: the marker that keeps it off could not
   * be saved.
   */
  public static String cudaInt8DisableNotSavedNotice() {
    return resource(
        "AutoSetup.cudaInt8DisableNotSaved",
        "The experimental INT8 kernels are off for now, but this could not be saved, so they may"
            + " turn on again after the app restarts. To keep them off, turn them off in KataGo"
            + " Auto Setup.");
  }

  private static IOException benchmarkOutputFailure(
      SetupSnapshot snapshot, CharSequence output, Integer exitCode) {
    String prefix =
        resource("AutoSetup.benchmarkFailed", "Unable to run KataGo benchmark right now.")
            + (exitCode == null ? "\n" : " (exit " + exitCode + "): ");
    if (snapshot.commandVisibility().isHidden())
      return new ProtectedBenchmarkFailure(prefix + EngineCommandVisibility.HIDDEN_VALUE);
    String tail = output.subSequence(Math.max(0, output.length() - 2000), output.length()).toString();
    return new IOException(prefix + tail.trim());
  }

  private static final class BenchmarkPreemptedException extends IOException {
    BenchmarkPreemptedException() {
      super("KataGo tuning stopped because another engine resumed compute during the benchmark.");
    }
  }

  static IOException benchmarkIsolationLostException() {
    return new BenchmarkPreemptedException();
  }

  static boolean isBenchmarkPreempted(Throwable failure) {
    var visited =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
    for (Throwable cause = failure; cause != null && visited.add(cause); cause = cause.getCause()) {
      if (cause instanceof BenchmarkPreemptedException) return true;
    }
    return false;
  }

  private static void requireLayeredBenchmarkComputeIsolation() throws IOException {
    if (!isLayeredBenchmarkComputeIsolated()) {
      throw benchmarkIsolationLostException();
    }
  }

  static List<String> buildBenchmarkCommand(SetupSnapshot snapshot) {
    return buildBenchmarkCommand(snapshot, CudaKernelOptions.Choice.current());
  }

  static List<String> buildBenchmarkCommand(
      SetupSnapshot snapshot, CudaKernelOptions.Choice kernelChoice) {
    return prepareBundledLaunchCommand(
        benchmarkArguments(snapshot),
        snapshot.enginePath,
        LaunchPurpose.BENCHMARK,
        snapshot.commandVisibility(),
        kernelChoice);
  }

  private static List<String> benchmarkArguments(SetupSnapshot snapshot) {
    int benchmarkTime = resolveBenchmarkTimeSeconds();
    List<String> command = benchmarkInputArguments(snapshot);
    command.add("-s");
    command.add("-n");
    command.add(String.valueOf(BENCHMARK_POSITIONS));
    command.add("-v");
    command.add(String.valueOf(BENCHMARK_VISITS));
    command.add("-time");
    command.add(String.valueOf(benchmarkTime));
    command =
        KataGoCommandSpec.parse(command)
            .withInheritedOverrides(
                KataGoCommandSpec.parse(snapshotSourceCommand(snapshot)),
                KataGoRuntimeHelper::isOfficialBenchmarkInheritedOverride);
    return KataGoCommandSpec.parse(command)
        .withForcedOverrides(
            Map.of(
                "logToStderr", "false",
                "logAllGTPCommunication", "false",
                "logSearchInfo", "false"));
  }

  /**
   * The official benchmark inherits the source command's overrides, in their groups, except the
   * search-thread keys it chooses itself.
   */
  private static boolean isOfficialBenchmarkInheritedOverride(String key) {
    return !isNumSearchThreadsOverride(key)
        && !"numAnalysisThreads".equalsIgnoreCase(key)
        && !"numSearchThreadsPerAnalysisThread".equalsIgnoreCase(key);
  }

  static List<String> buildLayeredBenchmarkCommand(
      SetupSnapshot snapshot,
      KataGoTuningCandidate candidate,
      int explicitThreads,
      int positions,
      int visits) {
    return buildLayeredBenchmarkCommand(
        snapshot,
        candidate,
        explicitThreads,
        positions,
        visits,
        CudaKernelOptions.Choice.current());
  }

  static List<String> buildLayeredBenchmarkCommand(
      SetupSnapshot snapshot,
      KataGoTuningCandidate candidate,
      int explicitThreads,
      int positions,
      int visits,
      CudaKernelOptions.Choice kernelChoice) {
    return prepareBundledLaunchCommand(
        layeredBenchmarkArguments(snapshot, candidate, explicitThreads, positions, visits),
        snapshot.enginePath,
        LaunchPurpose.BENCHMARK,
        snapshot.commandVisibility(),
        kernelChoice);
  }

  private static List<String> layeredBenchmarkArguments(
      SetupSnapshot snapshot,
      KataGoTuningCandidate candidate,
      int explicitThreads,
      int positions,
      int visits) {
    if (snapshot == null || candidate == null) {
      throw new IllegalArgumentException("snapshot and candidate are required");
    }
    if (explicitThreads < 0 || positions <= 0 || visits <= 0) {
      throw new IllegalArgumentException("invalid layered benchmark limits");
    }
    List<String> command = benchmarkInputArguments(snapshot);
    if (explicitThreads > 0) {
      command.add("-t");
      command.add(String.valueOf(explicitThreads));
    } else {
      command.add("-s");
    }
    command.add("-n");
    command.add(String.valueOf(positions));
    command.add("-v");
    command.add(String.valueOf(visits));
    command.add("-time");
    command.add(String.valueOf(resolveBenchmarkTimeSeconds()));
    command.add("-boardsize");
    command.add("19");
    command.add("-fixed-batch-size");
    command.add(String.valueOf(candidate.batch()));

    command =
        KataGoCommandSpec.parse(command)
            .withInheritedOverrides(
                KataGoCommandSpec.parse(snapshotSourceCommand(snapshot)),
                KataGoRuntimeHelper::isLayeredBenchmarkInheritedOverride);
    Map<String, String> forcedOverrides =
        new LinkedHashMap<String, String>(candidate.benchmarkOverrides());
    forcedOverrides.put("logToStderr", "false");
    forcedOverrides.put("logAllGTPCommunication", "false");
    forcedOverrides.put("logSearchInfo", "false");
    return KataGoCommandSpec.parse(command).withForcedOverrides(forcedOverrides);
  }

  /**
   * A layered benchmark inherits the source command's overrides, in their groups, except the
   * tuning keys each candidate fixes and the analysis thread keys.
   */
  private static boolean isLayeredBenchmarkInheritedOverride(String key) {
    return !isUserManagedTuningOverride(key)
        && !"numAnalysisThreads".equalsIgnoreCase(key)
        && !"numSearchThreadsPerAnalysisThread".equalsIgnoreCase(key);
  }

  private static List<String> snapshotSourceCommand(SetupSnapshot snapshot) {
    if (snapshot != null && !snapshot.sourceArguments.isEmpty()) return snapshot.sourceArguments;
    if (snapshot == null
        || snapshot.discovery == null
        || Utils.isBlank(snapshot.discovery.sourceCommand)) {
      return List.of();
    }
    List<String> source = Utils.splitCommand(snapshot.discovery.sourceCommand);
    return source == null ? List.of() : CommandLaunchHelper.prepare(source).getCommandParts();
  }

  private static List<String> benchmarkInputArguments(SetupSnapshot snapshot) {
    List<String> result = new ArrayList<>();
    result.add(snapshot.enginePath.toAbsolutePath().normalize().toString());
    result.add("benchmark");
    List<String> source = snapshotSourceCommand(snapshot);
    if (source.isEmpty()) {
      if (snapshot.gtpConfigPath == null) throw new IllegalArgumentException("-config");
      if (snapshot.activeWeightPath == null) throw new IllegalArgumentException("-model");
      result.addAll(
          List.of(
              "-config",
              snapshot.gtpConfigPath.toString(),
              "-model",
              snapshot.activeWeightPath.toString()));
      return result;
    }
    if (source.size() < 2 || !"gtp".equals(source.get(1))) {
      throw new IllegalArgumentException(source.size() < 2 ? "gtp" : source.get(1));
    }
    boolean model = false;
    boolean config = false;
    for (int i = 2; i < source.size(); i++) {
      String option = source.get(i);
      if ("-quit-without-waiting".equals(option) || "--quit-without-waiting".equals(option))
        continue;
      if (i + 1 >= source.size() || source.get(i + 1).isBlank()) {
        throw new IllegalArgumentException(option);
      }
      String value = source.get(++i);
      switch (option) {
        case "-model":
        case "--model":
        case "-weights":
        case "--weights":
          if (model) throw new IllegalArgumentException(option);
          model = true;
          result.addAll(List.of("-model", value));
          break;
        case "-config":
        case "--config":
          config = true;
          result.addAll(List.of("-config", value));
          break;
        case "-override-config":
        case "--override-config":
        case "-human-model":
        case "--human-model":
          break;
        case "-override-version":
        case "--override-version":
          result.addAll(List.of(option, value));
          break;
        default:
          throw new IllegalArgumentException(option);
      }
    }
    if (!config) throw new IllegalArgumentException("-config");
    if (!model) throw new IllegalArgumentException("-model");
    return result;
  }

  private static KataGoBenchmarkObservation runLayeredBenchmarkCell(
      SetupSnapshot snapshot,
      KataGoTuningCandidate candidate,
      int explicitThreads,
      int positions,
      int visits,
      ProgressListener listener,
      DownloadSession session)
      throws IOException {
    CudaKernelOptions.Choice kernelChoice = CudaKernelOptions.Choice.current();
    String output;
    try {
      kernelChoice =
          checkBenchmarkRuntime(
              snapshot,
              layeredBenchmarkArguments(snapshot, candidate, explicitThreads, positions, visits),
              kernelChoice,
              session);
      List<String> command =
          buildLayeredBenchmarkCommand(
              snapshot, candidate, explicitThreads, positions, visits, kernelChoice);
      output =
          runBenchmarkProcess(
              snapshot,
              command,
              listener,
              session,
              explicitThreads > 0 ? 1 : 0,
              true,
              kernelChoice);
    } catch (IOException failure) {
      throw protectBenchmarkFailure(snapshot, failure);
    }
    KataGoBenchmarkObservation observation = KataGoBenchmarkParser.parse(output, explicitThreads);
    if (observation.failureDetected()
        || observation.recommendedThreads() <= 0
        || observation
            .recommendedMetric()
            .filter(KataGoBenchmarkObservation.ThreadMetrics::validForThroughputSelection)
            .isEmpty()) {
      throw benchmarkOutputFailure(snapshot, output, null);
    }
    if (candidate.devices().contains(KataGoTuningCandidate.METAL_GPU)
        && !observation.mpsGraphInitialized()) {
      throw new IOException("KataGo did not initialize the requested Metal GPU lane.");
    }
    if (candidate.devices().contains(KataGoTuningCandidate.METAL_ANE)
        && !observation.coreMlInitialized()) {
      throw new IOException("KataGo did not initialize the requested Apple Neural Engine lane.");
    }
    return observation;
  }

  private static Thread startBenchmarkCancellationWatcher(
      Process process,
      DownloadSession session,
      boolean requireComputeIsolation,
      AtomicBoolean computeIsolationLost) {
    if (process == null || session == null) {
      return null;
    }
    Thread watcher =
        new Thread(
            () -> {
              try {
                while (process.isAlive()) {
                  if (session.isCancelled()) {
                    process.destroyForcibly();
                    return;
                  }
                  if (requireComputeIsolation && !isLayeredBenchmarkComputeIsolated()) {
                    if (computeIsolationLost != null) {
                      computeIsolationLost.set(true);
                    }
                    process.destroyForcibly();
                    return;
                  }
                  Thread.sleep(100L);
                }
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            },
            "katago-benchmark-cancel-watch");
    watcher.setDaemon(true);
    watcher.start();
    return watcher;
  }

  private static Thread startBenchmarkProgressHeartbeat(
      Process process,
      ProgressListener listener,
      DownloadSession session,
      BenchmarkProgressTracker progressTracker,
      AtomicLong benchmarkStartedAt,
      AtomicLong lastProgressAt,
      AtomicInteger lastProgressPermille) {
    if (process == null || listener == null) {
      return null;
    }
    Thread heartbeat =
        new Thread(
            () -> {
              try {
                while (process.isAlive()) {
                  if (session != null && session.isCancelled()) {
                    return;
                  }
                  long now = System.currentTimeMillis();
                  long sinceLastProgress = now - lastProgressAt.get();
                  if (sinceLastProgress >= 1200L) {
                    int syntheticPermille =
                        progressTracker == null || !progressTracker.hasObservedPositionProgress()
                            ? estimatePrePositionBenchmarkPermille(
                                now - benchmarkStartedAt.get(), lastProgressPermille.get())
                            : smoothSilentBenchmarkProgress(
                                lastProgressPermille.get(), sinceLastProgress);
                    int displayPermille =
                        advanceAtomicBenchmarkProgress(lastProgressPermille, syntheticPermille);
                    String status =
                        progressTracker == null
                            ? formatBenchmarkHeartbeatStatus(
                                now - benchmarkStartedAt.get(), displayPermille)
                            : progressTracker.heartbeatStatus(
                                now - benchmarkStartedAt.get(), displayPermille);
                    notifyProgress(listener, status, displayPermille, 1000L);
                  }
                  Thread.sleep(500L);
                }
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            },
            "katago-benchmark-progress-heartbeat");
    heartbeat.setDaemon(true);
    heartbeat.start();
    return heartbeat;
  }

  private static void readBenchmarkOutput(
      InputStream inputStream,
      StringBuilder output,
      ProgressListener listener,
      DownloadSession session,
      Process process,
      BenchmarkProgressTracker progressTracker,
      AtomicLong lastProgressAt,
      AtomicInteger lastProgressPermille)
      throws IOException {
    try (InputStreamReader reader = new InputStreamReader(inputStream, StandardCharsets.UTF_8)) {
      char[] buffer = new char[1024];
      StringBuilder statusSegment = new StringBuilder();
      String lastPublishedStatus = "";
      int read;
      while ((read = reader.read(buffer)) != -1) {
        if (session != null && session.isCancelled()) {
          process.destroyForcibly();
          throw new DownloadCancelledException(
              resource("AutoSetup.benchmarkCancelled", "Benchmark stopped."));
        }
        for (int i = 0; i < read; i++) {
          char ch = buffer[i];
          output.append(ch);
          if (ch == '\r' || ch == '\n') {
            lastPublishedStatus =
                publishBenchmarkStatus(
                    statusSegment.toString(),
                    listener,
                    progressTracker,
                    lastPublishedStatus,
                    lastProgressAt,
                    lastProgressPermille);
            statusSegment.setLength(0);
          } else {
            statusSegment.append(ch);
          }
        }
        if (shouldDisplayBenchmarkStatusLine(statusSegment.toString())) {
          lastPublishedStatus =
              publishBenchmarkStatus(
                  statusSegment.toString(),
                  listener,
                  progressTracker,
                  lastPublishedStatus,
                  lastProgressAt,
                  lastProgressPermille);
        }
      }
      publishBenchmarkStatus(
          statusSegment.toString(),
          listener,
          progressTracker,
          lastPublishedStatus,
          lastProgressAt,
          lastProgressPermille);
    }
  }

  private static String publishBenchmarkStatus(
      String rawStatus,
      ProgressListener listener,
      BenchmarkProgressTracker progressTracker,
      String lastPublishedStatus,
      AtomicLong lastProgressAt,
      AtomicInteger lastProgressPermille) {
    String trimmed = rawStatus == null ? "" : rawStatus.trim();
    if (trimmed.isEmpty()) {
      return lastPublishedStatus == null ? "" : lastPublishedStatus;
    }
    if (trimmed.equals(lastPublishedStatus)) {
      return lastPublishedStatus;
    }
    int progressValue = progressTracker == null ? 0 : progressTracker.update(trimmed);
    if (!shouldDisplayBenchmarkStatusLine(trimmed)) {
      return lastPublishedStatus == null ? "" : lastPublishedStatus;
    }
    int displayProgress =
        lastProgressPermille == null
            ? progressValue
            : advanceAtomicBenchmarkProgress(lastProgressPermille, progressValue);
    notifyProgress(listener, trimStatusForUi(trimmed), displayProgress, 1000L);
    if (lastProgressAt != null) {
      lastProgressAt.set(System.currentTimeMillis());
    }
    return trimmed;
  }

  private static int advanceAtomicBenchmarkProgress(
      AtomicInteger progressPermille, int candidatePermille) {
    int candidate = Math.max(0, Math.min(BENCHMARK_PROGRESS_VISIBLE_CAP, candidatePermille));
    if (progressPermille == null) {
      return candidate;
    }
    while (true) {
      int current = progressPermille.get();
      if (candidate <= current) {
        return current;
      }
      if (progressPermille.compareAndSet(current, candidate)) {
        return candidate;
      }
    }
  }

  private static boolean shouldDisplayBenchmarkStatusLine(String rawStatus) {
    String trimmed = rawStatus == null ? "" : rawStatus.trim();
    if (trimmed.isEmpty()) {
      return false;
    }
    return BENCHMARK_POSITION_PROGRESS_PATTERN.matcher(trimmed).find()
        || BENCHMARK_POSSIBLE_THREADS_PATTERN.matcher(trimmed).find()
        || trimmed.contains("Loading model")
        || trimmed.contains("Initializing benchmark")
        || trimmed.contains("Automatically trying different numbers of threads")
        || trimmed.contains("Your GTP config is currently set to use numSearchThreads")
        || trimmed.contains("Testing using ")
        || trimmed.contains("Ordered summary of results")
        || trimmed.contains("So APPROXIMATELY based on this benchmark")
        || trimmed.contains(BENCHMARK_EXTRA_START)
        || trimmed.contains(BENCHMARK_EXTRA_BASELINE)
        || trimmed.contains(BENCHMARK_EXTRA_SERVER_THREADS)
        || trimmed.contains(BENCHMARK_EXTRA_BATCH)
        || trimmed.contains(BENCHMARK_EXTRA_SERVER_RESULT)
        || trimmed.contains(BENCHMARK_EXTRA_BATCH_RESULT)
        || trimmed.startsWith(BENCHMARK_ADDITIONAL_RECOMMENDATION);
  }

  public static BenchmarkResult runBenchmarkAndApply(
      BenchmarkTarget target, ProgressListener listener, DownloadSession session)
      throws IOException {
    return runEntryBenchmark(target, listener, session, false);
  }

  private static BenchmarkResult runEntryBenchmark(
      BenchmarkTarget target,
      ProgressListener listener,
      DownloadSession session,
      boolean experimental)
      throws IOException {
    if (target == null
        || !target.started.compareAndSet(false, true)
        || !activeEntryBenchmark.compareAndSet(null, target)) {
      throw new IOException(EngineThreadPolicy.message("benchmarkBusy"));
    }
    DownloadSession activeSession = session == null ? new DownloadSession() : session;
    try {
      SetupSnapshot snapshot = target.snapshot;
      boolean apple = isAppleSiliconOptimizationEligible(snapshot);
      if (experimental && !apple)
        throw new IOException(
            resource(
                "AutoSetup.experimentalBenchmarkUnavailable",
                "Experimental tuning is unavailable."));
      BenchmarkResult result =
          experimental
              ? runLayeredAppleSiliconBenchmark(snapshot, listener, activeSession)
              : apple
                  ? runOfficialAppleSiliconBenchmark(snapshot, listener, activeSession)
                  : runBenchmark(
                      snapshot,
                      listener,
                      activeSession,
                      target.kernelChoice,
                      target::recordResolvedEnvironment);
      if (apple) requireLayeredBenchmarkComputeIsolation();
      activeSession.throwIfCancelled();
      commitBenchmarkResult(target, result, activeSession);
      return result;
    } catch (java.io.UncheckedIOException failure) {
      throw protectBenchmarkFailure(target.snapshot, failure.getCause());
    } catch (IOException failure) {
      throw protectBenchmarkFailure(target.snapshot, failure);
    } finally {
      activeEntryBenchmark.compareAndSet(target, null);
    }
  }

  private static BenchmarkResult runOfficialAppleSiliconBenchmark(
      SetupSnapshot snapshot, ProgressListener listener, DownloadSession session)
      throws IOException {
    validateBenchmarkSnapshot(snapshot);
    DownloadSession activeSession = session != null ? session : new DownloadSession();
    activeSession.throwIfCancelled();
    requireLayeredBenchmarkComputeIsolation();
    notifyProgress(
        listener,
        resource("AutoSetup.benchmarkPreparing", "Preparing benchmark and pausing analysis..."),
        20L,
        1000L);

    KataGoTuningFingerprint fingerprint =
        KataGoTuningFingerprint.create(
            snapshot.enginePath,
            snapshot.activeWeightPath,
            snapshot.gtpConfigPath,
            currentAppleHardwareProfile(),
            officialTuningCommandSemantics(snapshotSourceCommand(snapshot)),
            activeSession::throwIfCancelled);
    activeSession.throwIfCancelled();

    CudaKernelOptions.Choice requested = CudaKernelOptions.Choice.current();
    CudaKernelOptions.Choice kernelChoice =
        checkBenchmarkRuntime(
            snapshot, benchmarkArguments(snapshot), requested, activeSession);
    String output =
        runBenchmarkProcess(
            snapshot,
            buildBenchmarkCommand(snapshot, kernelChoice),
            listener,
            activeSession,
            0,
            true,
            kernelChoice);
    BenchmarkResult parsed = parseBenchmarkOutput(output);
    if (parsed == null) {
      throw benchmarkOutputFailure(snapshot, output, null);
    }
    KataGoBenchmarkObservation observation = KataGoBenchmarkParser.parse(output, 0);
    if (observation.failureDetected()) {
      throw benchmarkOutputFailure(snapshot, output, null);
    }
    KataGoTuningProfile.Metrics metrics =
        observation
            .recommendedMetric()
            .filter(KataGoBenchmarkObservation.ThreadMetrics::validForMeasurement)
            .map(KataGoTuningProfile.Metrics::from)
            .orElseGet(() -> new KataGoTuningProfile.Metrics(0.0, 0.0, 0.0, 0.0));
    String backend =
        parsed.backendLabel == null || parsed.backendLabel.isEmpty()
            ? observation.backend()
            : parsed.backendLabel;
    backend = resolveBenchmarkBackendLabel(snapshot.enginePath, backend);
    long completedAt = System.currentTimeMillis();
    KataGoTuningProfile profile =
        KataGoTuningProfile.officialThreads(
            fingerprint, parsed.recommendedThreads, metrics, backend, completedAt);
    String officialSummary =
        "KataGo official benchmark (-time "
            + resolveBenchmarkTimeSeconds()
            + "s)"
            + (parsed.summary == null || parsed.summary.isEmpty() ? "" : " | " + parsed.summary);
    return new BenchmarkResult(
        parsed.recommendedThreads,
        parsed.currentThreads,
        backend,
        officialSummary,
        completedAt,
        "",
        parsed.nnServerThreadsPerModel,
        parsed.maxBatchSize,
        metrics.visitsPerSecond(),
        metrics.nnEvalsPerSecond(),
        metrics.averageBatchSize(),
        profile,
        metrics.visitsPerSecond() > 0.0
            ? KataGoBenchmarkSettings.threadSweep(parsed.recommendedThreads)
            : null);
  }

  /** Runs the opt-in Apple Silicon GPU/ANE and batch search. This is never the default path. */
  public static BenchmarkResult runExperimentalAppleSiliconBenchmarkAndApply(
      BenchmarkTarget target, ProgressListener listener, DownloadSession session)
      throws IOException {
    return runEntryBenchmark(target, listener, session, true);
  }

  public static boolean isExperimentalAppleSiliconTuningAvailable(SetupSnapshot snapshot) {
    return isAppleSiliconOptimizationEligible(snapshot);
  }

  static BenchmarkResult runLayeredAppleSiliconBenchmark(
      SetupSnapshot snapshot, ProgressListener listener, DownloadSession session)
      throws IOException {
    validateBenchmarkSnapshot(snapshot);
    DownloadSession activeSession = session != null ? session : new DownloadSession();
    activeSession.throwIfCancelled();
    if (!isLayeredBenchmarkComputeIsolated()) {
      throw new IOException(
          resource("AutoSetup.benchmarkFailed", "Unable to run KataGo benchmark right now."));
    }
    notifyProgress(
        listener,
        resource("AutoSetup.benchmarkPreparing", "Preparing benchmark and pausing analysis..."),
        20L,
        1000L);
    AppleSiliconHardwareProbe.HardwareProfile hardware = currentAppleHardwareProfile();
    activeSession.throwIfCancelled();
    KataGoTuningFingerprint fingerprint =
        KataGoTuningFingerprint.create(
            snapshot.enginePath,
            snapshot.activeWeightPath,
            snapshot.gtpConfigPath,
            hardware,
            tuningCommandSemantics(snapshotSourceCommand(snapshot)),
            activeSession::throwIfCancelled);
    activeSession.throwIfCancelled();
    List<KataGoTuningCandidate> candidates =
        AppleSiliconTuningPlanner.candidates(hardware, Files.size(snapshot.activeWeightPath));
    if (candidates.isEmpty()) {
      throw benchmarkFailedException();
    }

    long scheduleSeed = System.nanoTime() ^ ((long) fingerprint.canonicalDigest().hashCode() << 32);
    int totalSegments =
        candidates.size()
            + KataGoExperimentalTuningSelector.DEFAULT_SHORTLIST_LIMIT
                * (1 + KataGoExperimentalTuningSelector.REQUIRED_VERIFICATION_SAMPLES);
    int segment = 0;
    Map<KataGoTuningCandidate, KataGoBenchmarkObservation> smokeResults =
        new LinkedHashMap<KataGoTuningCandidate, KataGoBenchmarkObservation>();
    for (KataGoTuningCandidate candidate :
        KataGoExperimentalTuningSelector.shuffledCopy(candidates, scheduleSeed)) {
      activeSession.throwIfCancelled();
      try {
        KataGoBenchmarkObservation observation =
            runLayeredBenchmarkCell(
                snapshot,
                candidate,
                LAYERED_BENCHMARK_SMOKE_THREADS,
                LAYERED_BENCHMARK_SMOKE_POSITIONS,
                LAYERED_BENCHMARK_SMOKE_VISITS,
                layeredProgressListener(
                    listener, "Metal " + candidate.displayId() + " smoke", segment, totalSegments),
                activeSession);
        smokeResults.put(candidate, observation);
      } catch (DownloadCancelledException e) {
        throw e;
      } catch (IOException e) {
        System.err.println(
            "Skipping KataGo Metal candidate "
                + candidate.displayId()
                + ": "
                + e.getLocalizedMessage());
      }
      segment++;
    }
    if (smokeResults.isEmpty()) {
      throw benchmarkFailedException();
    }

    List<KataGoTuningCandidate> shortlist =
        KataGoExperimentalTuningSelector.shortlist(smokeResults);
    if (shortlist.isEmpty()) {
      throw new IOException(
          "The mandatory single-GPU baseline did not complete the experimental smoke test.");
    }

    Map<KataGoTuningCandidate, KataGoBenchmarkObservation> officialResults =
        new LinkedHashMap<KataGoTuningCandidate, KataGoBenchmarkObservation>();
    for (KataGoTuningCandidate candidate :
        KataGoExperimentalTuningSelector.shuffledCopy(shortlist, scheduleSeed ^ 0x5DEECE66DL)) {
      activeSession.throwIfCancelled();
      try {
        KataGoBenchmarkObservation observation =
            runLayeredBenchmarkCell(
                snapshot,
                candidate,
                0,
                LAYERED_BENCHMARK_FINAL_POSITIONS,
                LAYERED_BENCHMARK_FINAL_VISITS,
                layeredProgressListener(
                    listener,
                    "Metal " + candidate.displayId() + " official search",
                    segment,
                    totalSegments),
                activeSession);
        if (candidate.mixed() && observation.recommendedThreads() < 2) {
          throw new IOException("KataGo returned an invalid thread count for a mixed topology.");
        }
        officialResults.put(candidate, observation);
      } catch (DownloadCancelledException e) {
        throw e;
      } catch (IOException e) {
        System.err.println(
            "KataGo official thread search failed for "
                + candidate.displayId()
                + ": "
                + e.getLocalizedMessage());
      }
      segment++;
    }
    KataGoTuningCandidate baseline = shortlist.get(0);
    if (!officialResults.containsKey(baseline)) {
      throw new IOException(
          "The mandatory single-GPU baseline did not complete KataGo's official thread search.");
    }

    List<KataGoTuningCandidate> verificationCandidates =
        shortlist.stream().filter(officialResults::containsKey).toList();
    Map<KataGoTuningCandidate, List<KataGoBenchmarkObservation>> verificationSamples =
        new LinkedHashMap<KataGoTuningCandidate, List<KataGoBenchmarkObservation>>();
    for (KataGoTuningCandidate candidate : verificationCandidates) {
      verificationSamples.put(candidate, new ArrayList<KataGoBenchmarkObservation>());
    }
    List<List<KataGoTuningCandidate>> verificationRounds =
        KataGoExperimentalTuningSelector.verificationRounds(
            verificationCandidates,
            KataGoExperimentalTuningSelector.REQUIRED_VERIFICATION_SAMPLES,
            scheduleSeed ^ 0x9E3779B97F4A7C15L);
    int roundNumber = 0;
    for (List<KataGoTuningCandidate> round : verificationRounds) {
      roundNumber++;
      for (KataGoTuningCandidate candidate : round) {
        activeSession.throwIfCancelled();
        KataGoBenchmarkObservation official = officialResults.get(candidate);
        try {
          KataGoBenchmarkObservation verification =
              runLayeredBenchmarkCell(
                  snapshot,
                  candidate,
                  official.recommendedThreads(),
                  LAYERED_BENCHMARK_FINAL_POSITIONS,
                  LAYERED_BENCHMARK_FINAL_VISITS,
                  layeredProgressListener(
                      listener,
                      "Metal "
                          + candidate.displayId()
                          + " verification "
                          + roundNumber
                          + "/"
                          + KataGoExperimentalTuningSelector.REQUIRED_VERIFICATION_SAMPLES,
                      segment,
                      totalSegments),
                  activeSession);
          verificationSamples.get(candidate).add(verification);
        } catch (DownloadCancelledException e) {
          throw e;
        } catch (IOException e) {
          if (!isLayeredBenchmarkComputeIsolated()) {
            throw e;
          }
          System.err.println(
              "KataGo verification failed for "
                  + candidate.displayId()
                  + " in round "
                  + roundNumber
                  + ": "
                  + e.getLocalizedMessage());
        }
        segment++;
      }
    }

    KataGoExperimentalTuningSelector.Selection selection =
        KataGoExperimentalTuningSelector.selectValidated(officialResults, verificationSamples)
            .orElseThrow(KataGoRuntimeHelper::benchmarkFailedException);
    if (selection.usesBaselineFallback()
        && selection
            .verification()
            .filter(KataGoExperimentalTuningSelector.Aggregate::stable)
            .isEmpty()) {
      throw new IOException(
          "The single-GPU baseline stability check was inconclusive; keeping the previous"
              + " profile.");
    }
    requireLayeredBenchmarkComputeIsolation();
    KataGoTuningCandidate candidate = selection.candidate();
    KataGoBenchmarkObservation official = officialResults.get(candidate);
    KataGoBenchmarkObservation.ThreadMetrics selectedMetrics = selection.metrics();
    long completedAt = System.currentTimeMillis();
    String backend = official.backend();
    if (backend.isEmpty()) {
      backend = "Metal";
    }
    KataGoTuningProfile profile =
        new KataGoTuningProfile(
            fingerprint,
            candidate.devices(),
            candidate.batch(),
            selection.searchThreads(),
            selectedMetrics,
            backend,
            completedAt);
    String topology = candidate.id() + " " + candidate.devices();
    String verificationSummary =
        selection
            .verification()
            .map(
                aggregate ->
                    String.format(
                        Locale.ROOT,
                        "median=%.1f visits/s | spread=%.1f%%",
                        aggregate.medianVisitsPerSecond(),
                        aggregate.relativeSpread() * 100.0))
            .orElse(
                String.format(
                    Locale.ROOT,
                    "official=%.1f visits/s | verification=incomplete",
                    selectedMetrics.visitsPerSecond()));
    String decision =
        selection.challengerAccepted()
            ? String.format(
                Locale.ROOT,
                "accepted challenger | baselineGain=%.1f%%",
                selection.gainOverBaseline() * 100.0)
            : "safe single-GPU baseline fallback";
    String summary =
        String.format(
            Locale.ROOT,
            "Experimental Metal %s | batch=%d | officialThreads=%d | %s | %s | nn=%.1f/s",
            topology,
            candidate.batch(),
            selection.searchThreads(),
            verificationSummary,
            decision,
            selectedMetrics.nnEvalsPerSecond());
    notifyProgress(
        listener, resource("AutoSetup.benchmarkDone", "Benchmark complete."), 1000L, 1000L);
    return new BenchmarkResult(
        selection.searchThreads(),
        official.currentThreads(),
        backend,
        summary,
        completedAt,
        topology,
        0,
        candidate.batch(),
        selectedMetrics.visitsPerSecond(),
        selectedMetrics.nnEvalsPerSecond(),
        selectedMetrics.averageBatchSize(),
        profile,
        new KataGoBenchmarkSettings(
            selection.searchThreads(),
            candidate.devices().size(),
            candidate.batch(),
            KataGoBenchmarkSettings.Source.EXPERIMENTAL_PROFILE));
  }

  private static ProgressListener layeredProgressListener(
      ProgressListener listener, String label, int segment, int totalSegments) {
    if (listener == null) {
      return null;
    }
    int safeTotal = Math.max(1, totalSegments);
    int safeSegment = Math.max(0, Math.min(safeTotal - 1, segment));
    return (statusText, completed, total) -> {
      long inner = total > 0L ? Math.max(0L, Math.min(1000L, completed * 1000L / total)) : 0L;
      long overall = Math.min(999L, (safeSegment * 1000L + inner) / safeTotal);
      String status = label + (Utils.isBlank(statusText) ? "" : " — " + statusText);
      listener.onProgress(status, overall, 1000L);
    };
  }

  private static void commitBenchmarkResult(
      BenchmarkTarget target, BenchmarkResult result, DownloadSession session) throws IOException {
    if (result == null || result.recommendedThreads <= 0) throw benchmarkFailedException();
    EngineData savedEntry;
    synchronized (Utils.class) {
      session.throwIfCancelled();
      if (activeEntryBenchmark.get() != target)
        throw new DownloadCancelledException(EngineThreadPolicy.message("benchmarkBusy"));
      ArrayList<EngineData> entries = Utils.getEngineData();
      EngineData entry =
          entries.stream().filter(e -> e.id.equals(target.entryId)).findFirst().orElse(null);
      if (entry == null) throw new IOException(EngineThreadPolicy.message("targetDeleted"));
      JSONObject policy = entry.threadPolicy;
      policy.put("katago-benchmark-threads", result.recommendedThreads);
      policy.put("katago-benchmark-current-threads", result.currentThreads);
      policy.put("katago-benchmark-backend", result.backendLabel);
      policy.put("katago-benchmark-summary", result.summary);
      policy.put("katago-benchmark-updated-at", result.completedAtMillis);
      policy.put("katago-benchmark-topology", result.topologyLabel);
      policy.put("katago-benchmark-nn-server-threads", result.nnServerThreadsPerModel);
      policy.put("katago-benchmark-batch-size", result.maxBatchSize);
      policy.put("katago-benchmark-visits-per-second", result.visitsPerSecond);
      policy.put("katago-benchmark-nn-evals-per-second", result.nnEvalsPerSecond);
      policy.put("katago-benchmark-average-batch-size", result.averageBatchSize);
      if (result.measuredSettings == null) policy.remove("katago-benchmark-measured-settings");
      else policy.put("katago-benchmark-measured-settings", result.measuredSettings.toJson());
      policy.put("environment", new JSONObject(target.environment.toString()));
      policy.put(APPLE_AUTO_OPTIMIZE_VERSION_KEY, APPLE_AUTO_OPTIMIZE_VERSION);
      if (result.tuningProfile != null) new KataGoTuningStore(policy).save(result.tuningProfile);
      else new KataGoTuningStore(policy).clear();
      if (target.initialSetup
          && policy.optLong("sourceRevision") == target.sourceRevision
          && target.sourceRevision == 0
          && policy.optBoolean("initialSetup", false)) {
        policy.put("source", "BENCHMARK");
      }
      policy.remove("initialSetup");
      try {
        Utils.saveEngineSettings(entries);
      } catch (java.io.UncheckedIOException failure) {
        throw failure.getCause();
      }
      savedEntry = entry;
    }
    if (target.runningEngine != null
        && savedEntry.useJavaSSH == target.useJavaSsh
        && !EngineThreadPolicy.isRemoteManaged(savedEntry.commands, savedEntry.useJavaSSH)
        && Lizzie.engineManager == target.manager
        && target.runningEngine.matchesThreadStartupEnvironment(target.environment)
        && target.runningEngine.trackingStreamIncarnation() == target.incarnation
        && target.command.equals(savedEntry.commands)) {
      target.runningEngine.applySavedThreadPolicy(savedEntry);
    }
  }

  public static boolean isBenchmarkEngineSyncSuppressed() {
    return benchmarkEngineSyncSuppressed;
  }

  static boolean isLayeredBenchmarkComputeIsolated() {
    boolean pauseActive;
    boolean pauseConfirmedIsolation;
    synchronized (BENCHMARK_ANALYSIS_PAUSE_LOCK) {
      pauseActive = benchmarkEngineSyncSuppressed;
      pauseConfirmedIsolation = benchmarkComputeIsolated;
    }
    if (pauseActive && !pauseConfirmedIsolation) {
      return false;
    }
    return !AnalysisResourceCoordinator.hasActiveLocalComputeProcess()
        && isEngineComputeIsolated(Lizzie.leelaz);
  }

  private static boolean isEngineComputeIsolated(Leelaz engine) {
    return engine == null || engine.isProcessDead() || (!engine.isLoaded() && !engine.isStarted());
  }

  public record BenchmarkPauseResult(
      boolean accepted, boolean analysisWasPondering, boolean computeIsolated) {}

  public static BenchmarkPauseResult pauseCurrentAnalysisForBenchmark() {
    Leelaz currentEngine = Lizzie.leelaz;
    boolean analysisWasPondering =
        currentEngine != null && currentEngine.isLoaded() && currentEngine.isPondering();
    Leelaz.ExclusiveGtpLifecycleReservation reservation =
        currentEngine == null ? null : currentEngine.beginExclusiveGtpLifecycleReservation();
    if (currentEngine != null && reservation == null) {
      return new BenchmarkPauseResult(false, false, false);
    }
    try {
      synchronized (BENCHMARK_ANALYSIS_PAUSE_LOCK) {
        if (benchmarkEngineSyncSuppressed) {
          return new BenchmarkPauseResult(false, false, false);
        }
        if (benchmarkPreviousShowPonderTips == null && Lizzie.config != null) {
          benchmarkPreviousShowPonderTips = Lizzie.config.showPonderLimitedTips;
          Lizzie.config.showPonderLimitedTips = false;
        }
        benchmarkPausedEngine = currentEngine;
        benchmarkPausedEngineManager = null;
        benchmarkPausedIncarnation =
            currentEngine == null ? -1 : currentEngine.trackingStreamIncarnation();
        benchmarkPausedEngineByShutdown = false;
        benchmarkComputeIsolated = isEngineComputeIsolated(currentEngine);
        benchmarkRestartQuickAnalysisPreload = false;
        benchmarkEngineSyncSuppressed = true;
      }

      releaseIdleAuxiliaryComputeForBenchmark();

      if (currentEngine != null
          && currentEngine.isLoaded()
          && currentEngine.isKatago
          && Lizzie.engineManager != null
          && !EngineManager.isEmpty
          && !EngineManager.occupiesEngineGameAdmission()) {
        try {
          boolean pauseByShutdown;
          synchronized (BENCHMARK_ANALYSIS_PAUSE_LOCK) {
            EngineManager manager = Lizzie.engineManager;
            List<Leelaz> engines = manager == null ? null : manager.engineList;
            int engineIndex = EngineManager.currentEngineNo;
            pauseByShutdown =
                engines != null
                    && engineIndex >= 0
                    && engineIndex < engines.size()
                    && engines.get(engineIndex) == currentEngine;
            benchmarkPausedEngine = currentEngine;
            benchmarkPausedEngineManager = pauseByShutdown ? manager : null;
            benchmarkPausedEngineByShutdown = pauseByShutdown;
          }
          if (!pauseByShutdown) {
            if (currentEngine.isPondering()) {
              currentEngine.togglePonder();
            }
            return new BenchmarkPauseResult(true, analysisWasPondering, false);
          }
          if (analysisWasPondering) {
            currentEngine.Pondering();
          } else {
            currentEngine.notPondering();
          }
          currentEngine.canCheckAlive = false;
          currentEngine.normalQuit();
          currentEngine.shutdown();
          boolean shutdownConfirmed = waitForEngineShutdown(currentEngine, 8000L);
          synchronized (BENCHMARK_ANALYSIS_PAUSE_LOCK) {
            benchmarkPausedIncarnation = currentEngine.trackingStreamIncarnation();
          }
          boolean computeIsolated =
              shutdownConfirmed
                  && waitForRegisteredLocalComputeShutdown(
                      BENCHMARK_AUXILIARY_SHUTDOWN_WAIT_MILLIS);
          synchronized (BENCHMARK_ANALYSIS_PAUSE_LOCK) {
            benchmarkComputeIsolated = computeIsolated;
          }
          return new BenchmarkPauseResult(true, analysisWasPondering, computeIsolated);
        } catch (Exception e) {
          synchronized (BENCHMARK_ANALYSIS_PAUSE_LOCK) {
            benchmarkPausedEngineManager = null;
            benchmarkPausedIncarnation = -1;
            benchmarkPausedEngineByShutdown = false;
            benchmarkComputeIsolated = false;
          }
        }
      }

      if (currentEngine != null && currentEngine.isPondering()) {
        try {
          currentEngine.togglePonder();
        } catch (Exception ignored) {
        }
      }
      boolean computeIsolated;
      synchronized (BENCHMARK_ANALYSIS_PAUSE_LOCK) {
        computeIsolated = benchmarkComputeIsolated;
      }
      if (computeIsolated) {
        computeIsolated =
            waitForRegisteredLocalComputeShutdown(BENCHMARK_AUXILIARY_SHUTDOWN_WAIT_MILLIS);
        synchronized (BENCHMARK_ANALYSIS_PAUSE_LOCK) {
          benchmarkComputeIsolated = computeIsolated;
        }
      }
      return new BenchmarkPauseResult(true, analysisWasPondering, computeIsolated);
    } finally {
      if (reservation != null) {
        reservation.close();
      }
    }
  }

  private static boolean benchmarkPausedEngineIdentityMatchesLocked(
      Leelaz pausedEngine, int pausedEngineIndex) {
    return pausedEngine != null
        && Lizzie.engineManager == benchmarkPausedEngineManager
        && benchmarkPausedEngineManager != null
        && benchmarkPausedEngineManager.engineList != null
        && pausedEngineIndex >= 0
        && pausedEngineIndex < benchmarkPausedEngineManager.engineList.size()
        && benchmarkPausedEngineManager.engineList.get(pausedEngineIndex) == pausedEngine
        && pausedEngine.trackingStreamIncarnation() == benchmarkPausedIncarnation;
  }

  private static void releaseIdleAuxiliaryComputeForBenchmark() {
    if (Lizzie.frame == null) {
      return;
    }
    AnalysisEngine auxiliaryAnalysis = Lizzie.frame.analysisEngine;
    if (auxiliaryAnalysis != null
        && auxiliaryAnalysis.isLocalDedicatedProcess()
        && !auxiliaryAnalysis.isAnalysisInProgress()) {
      Lizzie.frame.analysisEngine = null;
      synchronized (BENCHMARK_ANALYSIS_PAUSE_LOCK) {
        benchmarkRestartQuickAnalysisPreload =
            Lizzie.config != null && Lizzie.config.analysisEnginePreLoad;
      }
      try {
        auxiliaryAnalysis.clearRequestCallbacks();
        auxiliaryAnalysis.normalQuit();
      } catch (RuntimeException ignored) {
      }
    }
  }

  public static void restoreAnalysisAfterBenchmark(boolean analysisWasPondering) {
    Leelaz pausedEngine;
    int pausedEngineIndex;
    boolean pausedEngineByShutdown;
    boolean restartQuickAnalysisPreload;
    Leelaz.AutomaticRestartAttempt restartAttempt = null;
    synchronized (BENCHMARK_ANALYSIS_PAUSE_LOCK) {
      if (benchmarkPreviousShowPonderTips != null && Lizzie.config != null) {
        Lizzie.config.showPonderLimitedTips = benchmarkPreviousShowPonderTips.booleanValue();
      }
      benchmarkPreviousShowPonderTips = null;
      pausedEngine = benchmarkPausedEngine;
      pausedEngineIndex =
          benchmarkPausedEngineManager == null || benchmarkPausedEngineManager.engineList == null
              ? -1
              : benchmarkPausedEngineManager.engineList.indexOf(pausedEngine);
      pausedEngineByShutdown = benchmarkPausedEngineByShutdown;
      restartQuickAnalysisPreload = benchmarkRestartQuickAnalysisPreload;
      if (pausedEngineByShutdown
          && benchmarkPausedEngineIdentityMatchesLocked(pausedEngine, pausedEngineIndex)) {
        restartAttempt = pausedEngine.beginAutomaticEngineRestartAttempt();
        if (restartAttempt != null
            && !benchmarkPausedEngineIdentityMatchesLocked(pausedEngine, pausedEngineIndex)) {
          restartAttempt.close();
          restartAttempt = null;
        }
      }
      benchmarkPausedEngine = null;
      benchmarkPausedEngineManager = null;
      benchmarkPausedIncarnation = -1;
      benchmarkPausedEngineByShutdown = false;
      benchmarkComputeIsolated = false;
      benchmarkRestartQuickAnalysisPreload = false;
      benchmarkEngineSyncSuppressed = false;
    }
    restartAuxiliaryComputeAfterBenchmark(restartQuickAnalysisPreload);
    if (pausedEngineByShutdown) {
      if (restartAttempt == null) {
        return;
      }
      try {
        if (analysisWasPondering) {
          pausedEngine.Pondering();
        } else {
          pausedEngine.notPondering();
        }
        restartAttempt.restartClosedEngine();
        return;
      } catch (Exception e) {
        restartAttempt.close();
        return;
      }
    }
    if (!analysisWasPondering) {
      return;
    }
    if (pausedEngine == null || !pausedEngine.isLoaded() || pausedEngine.isPondering()) {
      return;
    }
    try {
      pausedEngine.ponderIfAnalysisControlAllows();
    } catch (Exception ignored) {
    }
  }

  private static void restartAuxiliaryComputeAfterBenchmark(boolean restartQuickAnalysisPreload) {
    if (!restartQuickAnalysisPreload || Lizzie.frame == null) {
      return;
    }
    SwingUtilities.invokeLater(
        () -> {
          if (Lizzie.frame == null) {
            return;
          }
          Lizzie.frame.preloadConfiguredAnalysisEngineAfterStartup();
        });
  }

  private static boolean waitForPrimaryEngineReadyBeforeBenchmark(long timeoutMillis) {
    long deadline = System.currentTimeMillis() + Math.max(1000L, timeoutMillis);
    while (System.currentTimeMillis() < deadline) {
      Leelaz engine = Lizzie.leelaz;
      if (engine != null && engine.isLoaded()) {
        return true;
      }
      try {
        Thread.sleep(200L);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return false;
  }

  static boolean waitForEngineShutdown(Leelaz engine, long timeoutMillis) {
    if (engine == null) {
      return true;
    }
    long deadline = System.currentTimeMillis() + Math.max(1L, timeoutMillis);
    while (System.currentTimeMillis() < deadline) {
      if (engine.isProcessDead()) {
        return true;
      }
      try {
        long remainingMillis = Math.max(1L, deadline - System.currentTimeMillis());
        Thread.sleep(Math.min(100L, remainingMillis));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return engine.isProcessDead();
  }

  private static boolean waitForRegisteredLocalComputeShutdown(long timeoutMillis) {
    long deadline = System.currentTimeMillis() + Math.max(1L, timeoutMillis);
    while (AnalysisResourceCoordinator.hasActiveLocalComputeProcess()
        && System.currentTimeMillis() < deadline) {
      try {
        long remainingMillis = Math.max(1L, deadline - System.currentTimeMillis());
        Thread.sleep(Math.min(50L, remainingMillis));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return !AnalysisResourceCoordinator.hasActiveLocalComputeOtherThan(Lizzie.leelaz);
  }

  public static void startAppleSiliconAutoOptimizationAsync() {
    if (!isAppleSiliconHost() || Lizzie.config == null || Lizzie.config.uiConfig == null) {
      return;
    }
    synchronized (APPLE_AUTO_OPTIMIZE_LOCK) {
      if (appleAutoOptimizeRunning) {
        return;
      }
      appleAutoOptimizeRunning = true;
    }

    Thread worker =
        new Thread(
            () -> {
              JDialog notice = null;
              boolean pausedAnalysis = false;
              boolean benchmarkPauseAccepted = false;
              SetupSnapshot snapshot = null;
              BenchmarkTarget target = null;
              try {
                try {
                  Thread.sleep(APPLE_AUTO_OPTIMIZE_DELAY_MILLIS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }

                if (!waitForPrimaryEngineReadyBeforeBenchmark(
                    AUTO_BENCHMARK_READY_TIMEOUT_MILLIS)) {
                  return;
                }
                if (!isCurrentPrimaryEngineEligibleForAutomaticBenchmark()) {
                  return;
                }

                snapshot = KataGoAutoSetupHelper.inspectLocalSetup();
                if (!shouldRunAppleSiliconAutoBenchmark(snapshot)
                    || !isCurrentPrimaryEngineEligibleForAutomaticBenchmark()) {
                  return;
                }
                target = captureBenchmarkTarget(snapshot, true);

                DownloadSession session = new DownloadSession();
                notice =
                    showBenchmarkNotice(
                        resource("AutoSetup.benchmarking", "Benchmark") + " — " + target.name,
                        automaticBenchmarkDescription(target),
                        session);
                final JDialog progressNotice = notice;
                if (session.isCancelled() || !isAutomaticBenchmarkContextIdle()) return;
                BenchmarkPauseResult pauseResult = pauseCurrentAnalysisForBenchmark();
                if (!pauseResult.accepted()) {
                  return;
                }
                benchmarkPauseAccepted = true;
                pausedAnalysis = pauseResult.analysisWasPondering();

                System.out.println(
                    "Running Apple Silicon KataGo benchmark in background for automatic tuning...");
                BenchmarkResult result =
                    runBenchmarkAndApply(
                        target,
                        (statusText, downloadedBytes, totalBytes) -> {
                          if (progressNotice != null) {
                            updateBenchmarkNotice(
                                progressNotice, statusText, downloadedBytes, totalBytes);
                          }
                        },
                        session);
                reportAutomaticBenchmarkSuccess("Apple Silicon KataGo tuning", target, result);
              } catch (DownloadCancelledException e) {
                rememberStartupBenchmarkDismissal(snapshot);
                System.out.println("Apple Silicon KataGo auto benchmark cancelled by user.");
              } catch (Exception e) {
                reportAutomaticBenchmarkFailure(
                    "Apple Silicon KataGo auto benchmark",
                    target == null ? null : target.snapshot,
                    e);
              } finally {
                if (notice != null) {
                  disposeBenchmarkNotice(notice);
                }
                if (benchmarkPauseAccepted) {
                  restoreAnalysisAfterBenchmark(pausedAnalysis);
                }
                synchronized (APPLE_AUTO_OPTIMIZE_LOCK) {
                  appleAutoOptimizeRunning = false;
                }
              }
            },
            "katago-apple-auto-optimize");
    worker.setDaemon(true);
    worker.start();
  }

  private static String automaticBenchmarkDescription(BenchmarkTarget target) {
    String text =
        EngineThreadPolicy.message("automaticBenchmark")
            + "\n\n"
            + String.format(EngineThreadPolicy.message("target"), target.name)
            + "\n"
            + target.snapshot.enginePath
            + "\n"
            + target.snapshot.activeWeightPath
            + "\n"
            + target.snapshot.gtpConfigPath;
    return "<div style='width:520px'>"
        + text.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\n", "<br/>")
        + "</div>";
  }

  static void reportAutomaticBenchmarkSuccess(
      String label, BenchmarkTarget target, BenchmarkResult result) {
    // A successful benchmark can echo private launch details even in its parsed display fields.
    String detail = target.snapshot.commandVisibility().isHidden()
        ? "numSearchThreads=" + result.recommendedThreads
        : formatBenchmarkResult(result);
    System.out.println(label + " applied: " + detail);
  }

  static void reportAutomaticBenchmarkFailure(String label, SetupSnapshot target, Exception error) {
    // Losing compute ownership is normal when the user resumes analysis, not an engine failure.
    if (isBenchmarkPreempted(error)) {
      System.out.println(label + " yielded to active analysis; previous tuning is unchanged.");
      return;
    }
    // stderr is copied to the shareable log. The frozen target owns visibility; setup discovery
    // can still resolve to a different saved entry until target capture has completed.
    EngineCommandVisibility visibility =
        target == null ? EngineCommandVisibility.HIDDEN : target.commandVisibility();
    String detail =
        error instanceof IOException failure
            ? protectBenchmarkFailure(target, failure).getLocalizedMessage()
            : visibility.isHidden() ? visibility.errorText(error) : error.getLocalizedMessage();
    System.err.println(label + " failed: " + detail);
    if (!visibility.isHidden()) error.printStackTrace();
    if (Lizzie.frame != null)
      SwingUtilities.invokeLater(
          () ->
              Utils.showMsg(
                  resource("AutoSetup.benchmarkFailed", "Benchmark failed")
                      + "\n"
                      + detail,
                  Lizzie.frame));
  }

  private static JDialog showBenchmarkNotice(String title, String message) {
    return showBenchmarkNotice(title, message, null);
  }

  private static JDialog showBenchmarkNotice(
      String title, String message, DownloadSession cancelSession) {
    if (Lizzie.frame == null) return null;
    final JDialog[] noticeHolder = new JDialog[1];
    Runnable task =
        () -> {
          JDialog notice = createBenchmarkNotice(title, message, cancelSession);
          if (notice != null) {
            noticeHolder[0] = notice;
            notice.setVisible(true);
            updateBenchmarkNotice(
                notice,
                resource("AutoSetup.benchmarkPreparing", "Preparing benchmark..."),
                30L,
                1000L);
            notice.toFront();
            notice.repaint();
          }
        };
    if (SwingUtilities.isEventDispatchThread()) {
      task.run();
    } else {
      try {
        SwingUtilities.invokeAndWait(task);
      } catch (Exception e) {
        e.printStackTrace();
        return null;
      }
    }
    return noticeHolder[0];
  }

  private static JDialog createBenchmarkNotice(
      String title, String message, DownloadSession cancelSession) {
    if (Lizzie.frame == null) return null;
    JDialog notice = new JDialog(Lizzie.frame, title, false);
    notice.setDefaultCloseOperation(JDialog.DO_NOTHING_ON_CLOSE);
    if (cancelSession != null) {
      notice.getRootPane().putClientProperty("lizzie.benchmark.notice.session", cancelSession);
      notice.addWindowListener(
          new WindowAdapter() {
            public void windowClosing(WindowEvent e) {
              cancelBenchmarkNotice(notice, cancelSession);
            }
          });
    }
    notice.setAlwaysOnTop(true);
    notice.setType(Window.Type.UTILITY);
    if (cancelSession == null) {
      notice.setFocusableWindowState(false);
    }
    JPanel panel = new JPanel(new BorderLayout(12, 12));
    panel.setOpaque(true);
    panel.setBackground(new Color(255, 248, 232));
    panel.setBorder(
        BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(new Color(230, 190, 122)),
            BorderFactory.createEmptyBorder(18, 22, 18, 22)));
    JLabel msg = new JLabel("<html>" + message + "</html>");
    msg.putClientProperty("lizzie.benchmark.notice.label", Boolean.TRUE);
    panel.add(msg, BorderLayout.NORTH);
    String preparingText = resource("AutoSetup.benchmarkPreparing", "Preparing benchmark...");
    JLabel status = new JLabel(preparingText);
    status.putClientProperty("lizzie.benchmark.notice.status", Boolean.TRUE);
    panel.add(status, BorderLayout.CENTER);
    JProgressBar pb = new JProgressBar();
    pb.setIndeterminate(false);
    pb.setMinimum(0);
    pb.setMaximum(1000);
    pb.setValue(30);
    pb.setStringPainted(true);
    pb.putClientProperty(BENCHMARK_NOTICE_PROGRESS_KEY, Integer.valueOf(30));
    pb.setString("3%");
    pb.setPreferredSize(new Dimension(520, 24));
    pb.putClientProperty("lizzie.benchmark.notice.bar", Boolean.TRUE);
    JPanel bottomPanel = new JPanel(new BorderLayout(0, 8));
    bottomPanel.setOpaque(false);
    bottomPanel.add(pb, BorderLayout.CENTER);
    if (cancelSession != null) {
      JButton cancelButton = new JButton(resource("AutoSetup.stopBenchmark", "Stop benchmark"));
      cancelButton.addActionListener(e -> cancelBenchmarkNotice(notice, cancelSession));
      JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
      buttonPanel.setOpaque(false);
      buttonPanel.add(cancelButton);
      bottomPanel.add(buttonPanel, BorderLayout.SOUTH);
    }
    panel.add(bottomPanel, BorderLayout.SOUTH);
    notice.setContentPane(panel);
    notice.setMinimumSize(new Dimension(560, 150));
    notice.pack();
    notice.setLocationRelativeTo(Lizzie.frame);
    return notice;
  }

  private static void cancelBenchmarkNotice(JDialog notice, DownloadSession cancelSession) {
    if (cancelSession != null) {
      cancelSession.cancel();
    }
    if (notice != null) {
      updateBenchmarkNotice(
          notice, resource("AutoSetup.benchmarkCancelled", "Benchmark stopped."), 0L, 1000L);
      notice.dispose();
    }
  }

  private static void disposeBenchmarkNotice(JDialog notice) {
    if (notice == null) return;
    SwingUtilities.invokeLater(notice::dispose);
  }

  private static void updateBenchmarkNotice(
      JDialog notice, String statusText, long downloadedBytes, long totalBytes) {
    if (notice == null) return;
    Runnable updateTask =
        () -> {
          Component root = notice.getContentPane();
          int progressValue =
              totalBytes > 0
                  ? (int) Math.max(0L, Math.min(1000L, (downloadedBytes * 1000L) / totalBytes))
                  : -1;
          updateBenchmarkNoticeComponents(root, statusText, progressValue);
          notice.getContentPane().revalidate();
          notice.getContentPane().repaint();
          notice.getRootPane().paintImmediately(notice.getRootPane().getVisibleRect());
        };
    if (SwingUtilities.isEventDispatchThread()) {
      updateTask.run();
      return;
    }
    try {
      SwingUtilities.invokeAndWait(updateTask);
    } catch (Exception e) {
      e.printStackTrace();
    }
  }

  private static void updateBenchmarkNoticeComponents(
      Component component, String statusText, int progressValue) {
    String displayStatus =
        statusText == null || statusText.trim().isEmpty() ? "优化中..." : statusText;
    if (component instanceof JLabel
        && Boolean.TRUE.equals(
            ((JLabel) component).getClientProperty("lizzie.benchmark.notice.status"))) {
      ((JLabel) component).setText(displayStatus);
    }
    if (component instanceof JProgressBar) {
      JProgressBar progressBar = (JProgressBar) component;
      int displayProgress = progressValue >= 0 ? progressValue : progressBar.getValue();
      int previousProgress =
          progressBar.getClientProperty(BENCHMARK_NOTICE_PROGRESS_KEY) instanceof Integer
              ? ((Integer) progressBar.getClientProperty(BENCHMARK_NOTICE_PROGRESS_KEY)).intValue()
              : 0;
      if (progressValue >= 0 && !isTerminalBenchmarkStatus(displayStatus)) {
        displayProgress = Math.max(previousProgress, progressValue);
      }
      progressBar.setIndeterminate(false);
      progressBar.setMaximum(1000);
      if (progressValue >= 0) {
        progressBar.setValue(displayProgress);
        progressBar.putClientProperty(
            BENCHMARK_NOTICE_PROGRESS_KEY, Integer.valueOf(displayProgress));
      }
      progressBar.setString(Math.max(0, Math.min(1000, displayProgress)) / 10 + "%");
    }
    if (component instanceof java.awt.Container) {
      for (Component child : ((java.awt.Container) component).getComponents()) {
        updateBenchmarkNoticeComponents(child, statusText, progressValue);
      }
    }
  }

  static final class BenchmarkProgressTracker {
    private static final int MODEL_LOAD_PROGRESS = 30;
    private static final int THREAD_LIST_PROGRESS = 80;
    private static final int SEARCH_PROGRESS_START = 100;
    private static final int SEARCH_PROGRESS_SPAN = 680;
    private static final int SEARCH_SUMMARY_PROGRESS = 795;
    private static final int EXTRA_START_PROGRESS = 810;
    private static final int EXTRA_BASELINE_START = 820;
    private static final int EXTRA_BASELINE_SPAN = 45;
    private static final int EXTRA_SERVER_START = 875;
    private static final int EXTRA_SERVER_SPAN = 45;
    private static final int EXTRA_BATCH_START = 930;
    private static final int EXTRA_BATCH_SPAN = 50;
    private static final int SUMMARY_PROGRESS = 990;
    private static final int FALLBACK_EXPECTED_THREAD_COUNT = 12;

    private enum Phase {
      SEARCH,
      EXTRA_BASELINE,
      EXTRA_SERVER_THREADS,
      EXTRA_BATCH,
      FINALIZING
    }

    private final Map<Integer, Integer> completedPositionsByThread =
        new HashMap<Integer, Integer>();
    private final boolean fixedThreadBenchmark;
    private int expectedTestedThreadCount;
    private int observedThreadCount = 0;
    private int positionsPerThread = 0;
    private int lastPermille = 0;
    private volatile boolean observedPositionProgress = false;
    private Phase phase = Phase.SEARCH;

    BenchmarkProgressTracker() {
      this(0);
    }

    BenchmarkProgressTracker(int expectedThreadTests) {
      if (expectedThreadTests < 0) {
        throw new IllegalArgumentException("expectedThreadTests must not be negative");
      }
      fixedThreadBenchmark = expectedThreadTests > 0;
      expectedTestedThreadCount = expectedThreadTests;
    }

    int update(String rawStatus) {
      String status = rawStatus == null ? "" : rawStatus.trim();
      if (status.isEmpty()) {
        return lastPermille;
      }
      if (status.contains("Loading model") || status.contains("Initializing benchmark")) {
        return advanceTo(MODEL_LOAD_PROGRESS);
      }

      if (status.contains(BENCHMARK_EXTRA_START)) {
        phase = Phase.EXTRA_BASELINE;
        return advanceTo(EXTRA_START_PROGRESS);
      }
      if (status.contains(BENCHMARK_EXTRA_BASELINE)) {
        phase = Phase.EXTRA_BASELINE;
        return advanceTo(EXTRA_BASELINE_START);
      }
      if (status.contains(BENCHMARK_EXTRA_SERVER_THREADS)) {
        phase = Phase.EXTRA_SERVER_THREADS;
        return advanceTo(EXTRA_SERVER_START);
      }
      if (status.contains(BENCHMARK_EXTRA_BATCH)) {
        phase = Phase.EXTRA_BATCH;
        return advanceTo(EXTRA_BATCH_START);
      }
      if (status.contains(BENCHMARK_EXTRA_SERVER_RESULT)) {
        return advanceTo(EXTRA_SERVER_START + EXTRA_SERVER_SPAN);
      }
      if (status.contains(BENCHMARK_EXTRA_BATCH_RESULT)) {
        phase = Phase.FINALIZING;
        return advanceTo(EXTRA_BATCH_START + EXTRA_BATCH_SPAN);
      }
      if (status.startsWith(BENCHMARK_ADDITIONAL_RECOMMENDATION)) {
        phase = Phase.FINALIZING;
        return advanceTo(SUMMARY_PROGRESS);
      }

      Matcher possibleThreadsMatcher = BENCHMARK_POSSIBLE_THREADS_PATTERN.matcher(status);
      if (possibleThreadsMatcher.find()) {
        int possibleThreadCount = countIntegers(possibleThreadsMatcher.group(1));
        if (possibleThreadCount > 0) {
          expectedTestedThreadCount = Math.max(expectedTestedThreadCount, possibleThreadCount);
        }
        return advanceTo(THREAD_LIST_PROGRESS);
      }

      Matcher progressMatcher = BENCHMARK_POSITION_PROGRESS_PATTERN.matcher(status);
      if (progressMatcher.find()) {
        int threadCount = parseIntSafely(progressMatcher.group(1));
        int completed = parseIntSafely(progressMatcher.group(2));
        int total = parseIntSafely(progressMatcher.group(3));
        if (threadCount <= 0 || total <= 0) {
          return lastPermille;
        }
        observedPositionProgress = true;
        if (phase != Phase.SEARCH) {
          int start;
          int span;
          if (phase == Phase.EXTRA_SERVER_THREADS) {
            start = EXTRA_SERVER_START;
            span = EXTRA_SERVER_SPAN;
          } else if (phase == Phase.EXTRA_BATCH) {
            start = EXTRA_BATCH_START;
            span = EXTRA_BATCH_SPAN;
          } else {
            start = EXTRA_BASELINE_START;
            span = EXTRA_BASELINE_SPAN;
          }
          int clampedCompleted = Math.max(0, Math.min(completed, total));
          return advanceTo(start + (int) ((clampedCompleted * (long) span) / total));
        }
        if (!completedPositionsByThread.containsKey(threadCount)) {
          observedThreadCount += 1;
        }
        positionsPerThread = Math.max(positionsPerThread, total);
        int clampedCompleted = Math.max(0, Math.min(completed, total));
        Integer previousCompleted = completedPositionsByThread.get(threadCount);
        if (previousCompleted == null || clampedCompleted > previousCompleted.intValue()) {
          completedPositionsByThread.put(threadCount, clampedCompleted);
        }
        if (expectedTestedThreadCount <= 0) {
          expectedTestedThreadCount = FALLBACK_EXPECTED_THREAD_COUNT;
        }
        expectedTestedThreadCount =
            Math.max(expectedTestedThreadCount, Math.max(1, observedThreadCount));

        int completedUnits = 0;
        for (Integer value : completedPositionsByThread.values()) {
          completedUnits += Math.max(0, value.intValue());
        }
        int totalUnits = Math.max(1, expectedTestedThreadCount * positionsPerThread);
        int progressSpan = fixedThreadBenchmark ? 870 : SEARCH_PROGRESS_SPAN;
        int progress =
            SEARCH_PROGRESS_START
                + (int) Math.min(progressSpan, (completedUnits * (long) progressSpan) / totalUnits);
        return advanceTo(
            Math.min(progress, fixedThreadBenchmark ? 970 : SEARCH_SUMMARY_PROGRESS - 5));
      }

      if (status.contains("Ordered summary of results")
          || status.contains("So APPROXIMATELY based on this benchmark")) {
        return advanceTo(SEARCH_SUMMARY_PROGRESS);
      }

      return lastPermille;
    }

    boolean hasObservedPositionProgress() {
      return observedPositionProgress;
    }

    String heartbeatStatus(long elapsedMillis, int displayPermille) {
      String key;
      String fallback;
      if (phase == Phase.EXTRA_BASELINE) {
        key = "AutoSetup.benchmarkExtraBaseline";
        fallback = "Rechecking the recommended thread setting...";
      } else if (phase == Phase.EXTRA_SERVER_THREADS) {
        key = "AutoSetup.benchmarkExtraServerThreads";
        fallback = "Testing NN server thread throughput...";
      } else if (phase == Phase.EXTRA_BATCH) {
        key = "AutoSetup.benchmarkExtraBatch";
        fallback = "Testing neural-network batch throughput...";
      } else if (phase == Phase.FINALIZING) {
        key = "AutoSetup.benchmarkFinalizing";
        fallback = "KataGo is summarizing benchmark results...";
      } else {
        return formatBenchmarkHeartbeatStatus(elapsedMillis, displayPermille);
      }
      return resource(key, fallback) + "  " + formatDuration(elapsedMillis);
    }

    private int advanceTo(int permille) {
      lastPermille = Math.max(lastPermille, Math.max(0, Math.min(1000, permille)));
      return lastPermille;
    }

    private static int countIntegers(String text) {
      if (text == null || text.trim().isEmpty()) {
        return 0;
      }
      int count = 0;
      Matcher matcher = Pattern.compile("\\d+").matcher(text);
      while (matcher.find()) {
        count += 1;
      }
      return count;
    }
  }

  private static void notifyProgress(
      ProgressListener listener, String statusText, long downloadedBytes, long totalBytes) {
    if (listener != null) {
      listener.onProgress(statusText == null ? "" : statusText, downloadedBytes, totalBytes);
    }
  }

  /**
   * Run a one-time KataGo benchmark on the first launch so default thread counts reflect the actual
   * hardware. Shows a non-modal notification to the user while the benchmark runs. No-op if a
   * benchmark result is already stored, if no engine is available, or on Apple Silicon (handled by
   * {@link #startAppleSiliconAutoOptimizationAsync()}).
   */
  public static void startFirstRunBenchmarkAsync() {
    if (Lizzie.config == null || Lizzie.config.uiConfig == null) return;
    if (isAppleSiliconHost()) return;
    if (!Lizzie.config.enableStartupBenchmark) return;

    Thread worker =
        new Thread(
            () -> {
              try {
                Thread.sleep(3000L);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
              }
              if (!waitForPrimaryEngineReadyBeforeBenchmark(AUTO_BENCHMARK_READY_TIMEOUT_MILLIS)) {
                return;
              }
              if (!isCurrentPrimaryEngineEligibleForAutomaticBenchmark()) {
                return;
              }
              SetupSnapshot snapshot;
              try {
                snapshot = KataGoAutoSetupHelper.inspectLocalSetup();
              } catch (Exception e) {
                return;
              }
              if (snapshot == null
                  || !snapshot.hasEngine()
                  || !snapshot.hasConfigs()
                  || !snapshot.hasWeight()) {
                return;
              }
              if (getStoredBenchmarkResult(snapshot) != null) return;
              if (isStartupBenchmarkDismissed(snapshot)) return;
              if (!isCurrentPrimaryEngineEligibleForAutomaticBenchmark()) return;
              final BenchmarkTarget target;
              try {
                target = captureBenchmarkTarget(snapshot, true);
              } catch (IOException failure) {
                System.err.println(failure.getLocalizedMessage());
                return;
              }

              final DownloadSession benchmarkSession = new DownloadSession();
              final javax.swing.JDialog notice =
                  Lizzie.frame != null && Lizzie.frame.isShowing()
                      ? showBenchmarkNotice(
                          resource("AutoSetup.benchmarking", "Benchmark") + " — " + target.name,
                          automaticBenchmarkDescription(target),
                          benchmarkSession)
                      : null;

              boolean pausedAnalysis = false;
              boolean benchmarkPauseAccepted = false;

              try {
                if (benchmarkSession.isCancelled() || !isAutomaticBenchmarkContextIdle()) {
                  return;
                }
                BenchmarkPauseResult pauseResult = pauseCurrentAnalysisForBenchmark();
                if (!pauseResult.accepted()) {
                  return;
                }
                benchmarkPauseAccepted = true;
                pausedAnalysis = pauseResult.analysisWasPondering();
                BenchmarkResult result =
                    runBenchmarkAndApply(
                        target,
                        (statusText, downloadedBytes, totalBytes) ->
                            updateBenchmarkNotice(notice, statusText, downloadedBytes, totalBytes),
                        benchmarkSession);
                reportAutomaticBenchmarkSuccess("First-run KataGo benchmark", target, result);
              } catch (DownloadCancelledException e) {
                rememberStartupBenchmarkDismissal(snapshot);
                System.out.println("First-run KataGo benchmark cancelled by user.");
              } catch (Exception e) {
                reportAutomaticBenchmarkFailure("First-run KataGo benchmark", target.snapshot, e);
              } finally {
                if (notice != null) {
                  disposeBenchmarkNotice(notice);
                }
                if (benchmarkPauseAccepted) {
                  restoreAnalysisAfterBenchmark(pausedAnalysis);
                }
              }
            },
            "katago-first-run-benchmark");
    worker.setDaemon(true);
    worker.start();
  }

  private static boolean isCurrentPrimaryEngineEligibleForAutomaticBenchmark() {
    if (!isAutomaticBenchmarkContextIdle()) return false;
    Leelaz engine = Lizzie.leelaz;
    if (engine == null || Utils.isBlank(engine.engineCommand())) {
      return false;
    }
    if (isEngineEligibleForAutomaticStartupBenchmark(
        engine.engineCommand(), engine.useRemoteCompute, engine.useJavaSSH, engine.isSSH)) {
      return true;
    }
    String reason =
        EngineThreadPolicy.isRemoteManaged(engine) || engine.isSSH
            ? resource(
                "EngineThreadPolicy.remoteManaged",
                "Search threads are managed by the remote server.")
            : resource(
                "EngineThreadPolicy.unknownBenchmarkTarget",
                "Cannot identify this target as a local KataGo engine.");
    String message =
        resource("AutoSetup.benchmarkTitle", "KataGo performance optimization") + ": " + reason;
    System.out.println(message);
    SwingUtilities.invokeLater(
        () -> {
          if (Lizzie.gtpConsole != null) {
            Lizzie.gtpConsole.addLine(message + "\n");
          }
        });
    return false;
  }

  static boolean isAutomaticBenchmarkContextIdle() {
    if (!SwingUtilities.isEventDispatchThread()) {
      java.util.concurrent.FutureTask<Boolean> check =
          new java.util.concurrent.FutureTask<>(
              KataGoRuntimeHelper::isAutomaticBenchmarkContextIdle);
      SwingUtilities.invokeLater(check);
      try {
        return check.get(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
        return false;
      }
    }
    if (Lizzie.config == null
        || Lizzie.config.isAutoAna
        || EngineManager.occupiesEngineGameAdmission()) return false;
    if (Lizzie.frame != null && Lizzie.frame.hasUserTaskForStartupBenchmark()) return false;
    // A loaded game must not lose its engine to delayed startup tuning, even while
    // quick/manual analysis is handing off or the user is browsing its initial node.
    if (Lizzie.board != null) {
      var root = Lizzie.board.getHistory().getStart();
      if (!root.getVariations().isEmpty()) return false;
      for (var stone : root.getData().stones) {
        if (stone != featurecat.lizzie.rules.Stone.EMPTY) return false;
      }
    }
    return !AnalysisResourceCoordinator.hasActiveLocalComputeProcess();
  }

  static boolean isEngineEligibleForAutomaticStartupBenchmark(
      String command, boolean usesRemoteCompute, boolean usesJavaSsh, boolean usesSsh) {
    return !usesRemoteCompute
        && !usesSsh
        && EngineThreadPolicy.isLocalKataGoCommand(command, usesJavaSsh);
  }

  public static String optimizeAnalysisEngineCommand(
      String engineCommand, int maxVisits, boolean isBatchAnalysisMode) {
    return optimizeAnalysisEngineCommand(engineCommand, maxVisits, isBatchAnalysisMode, false);
  }

  public static String optimizeAnalysisEngineCommand(
      String engineCommand,
      int maxVisits,
      boolean isBatchAnalysisMode,
      boolean wholeGameThroughput) {
    return optimizeAnalysisEngineCommand(
        engineCommand,
        maxVisits,
        isBatchAnalysisMode,
        wholeGameThroughput,
        () -> false,
        process -> {});
  }

  /**
   * As above, for a launch that application exit can cancel. Checking a whole-game measured
   * profile can query the GPU; each query child goes to {@code started}.
   */
  public static String optimizeAnalysisEngineCommand(
      String engineCommand,
      int maxVisits,
      boolean isBatchAnalysisMode,
      boolean wholeGameThroughput,
      BooleanSupplier cancelled,
      java.util.function.Consumer<Process> started) {
    throwIfLaunchPreparationCancelled(cancelled);
    if (engineCommand == null || engineCommand.trim().isEmpty()) {
      return engineCommand;
    }

    List<String> arguments =
        tunedAnalysisArguments(
            engineCommand, maxVisits, isBatchAnalysisMode, wholeGameThroughput, cancelled, started);
    // The one place that may hand back the text as typed: only when it already splits into exactly
    // these arguments, so a cleaned-up argument is never dropped because no default was added.
    return arguments.equals(Utils.splitCommand(engineCommand))
        ? engineCommand
        : Utils.joinCommand(arguments);
  }

  private static List<String> tunedAnalysisArguments(
      String engineCommand,
      int maxVisits,
      boolean isBatchAnalysisMode,
      boolean wholeGameThroughput,
      BooleanSupplier cancelled,
      java.util.function.Consumer<Process> started) {
    List<String> commandParts = Utils.splitCommandForRebuild(engineCommand);
    if (commandParts.isEmpty()) return commandParts;
    boolean hasSearchThreadOverride =
        hasOverrideKey(commandParts, "numSearchThreadsPerAnalysisThread")
            || hasOverrideKey(commandParts, "numSearchThreads");
    boolean hasAnalysisThreadOverride = hasOverrideKey(commandParts, "numAnalysisThreads");
    if (looksLikeKataGoCommand(engineCommand)) {
      appendAnalysisPvLenOverride(commandParts, MAX_ANALYSIS_ENGINE_PV_LEN);
    }

    AnalysisThreadProfile profile = null;
    if (wholeGameThroughput && looksLikeKataGoCommand(engineCommand)) {
      List<String> measured =
          MeasuredKataGoTuning.applyWholeGame(commandParts, engineCommand, cancelled, started);
      if (measured != commandParts) return measured;
      profile = resolveWholeGameAnalysisProfile();
    } else if (shouldUseAppleSiliconAnalysisProfile(engineCommand)) {
      profile = resolveAppleSiliconAnalysisProfile(maxVisits, isBatchAnalysisMode);
    }
    if (profile != null) {
      if (!hasAnalysisThreadOverride) {
        addOverrideDefault(
            commandParts, "numAnalysisThreads", String.valueOf(profile.numAnalysisThreads));
      }
      if (!hasSearchThreadOverride) {
        appendManagedAnalysisSearchThreads(commandParts, profile.numSearchThreadsPerAnalysisThread);
      }
    } else if (maxVisits <= 36 && !hasSearchThreadOverride) {
      appendManagedAnalysisSearchThreads(commandParts, Math.max(1, maxVisits / 10));
    }
    return commandParts;
  }

  private static void appendManagedAnalysisSearchThreads(List<String> command, int threads) {
    // KataGo rejects both aliases even if one came from a cfg include. An empty
    // override removes the GTP alias for this launch without rewriting user files.
    addOverrideDefault(command, "numSearchThreads", "");
    addOverrideDefault(command, "numSearchThreadsPerAnalysisThread", String.valueOf(threads));
  }

  private static void installNvidiaRuntimeWithDialog(
      Window owner, Path enginePath, NvidiaRuntimeStatus status) throws IOException {
    final DownloadSession session = new DownloadSession();
    final IOException[] errorHolder = new IOException[1];
    final DownloadCancelledException[] cancelHolder = new DownloadCancelledException[1];
    final BootstrapDialog[] dialogHolder = new BootstrapDialog[1];

    try {
      if (SwingUtilities.isEventDispatchThread()) {
        dialogHolder[0] = new BootstrapDialog(owner, session);
      } else {
        SwingUtilities.invokeAndWait(() -> dialogHolder[0] = new BootstrapDialog(owner, session));
      }
    } catch (Exception e) {
      throw new IOException("Unable to create NVIDIA bootstrap dialog", e);
    }

    Thread worker =
        new Thread(
            () -> {
              try {
                downloadAndInstallNvidiaRuntime(
                    enginePath,
                    (statusText, downloadedBytes, totalBytes) ->
                        SwingUtilities.invokeLater(
                            () ->
                                dialogHolder[0].updateProgress(
                                    statusText, downloadedBytes, totalBytes)),
                    session);
              } catch (DownloadCancelledException e) {
                cancelHolder[0] = e;
              } catch (IOException e) {
                errorHolder[0] = e;
              } finally {
                SwingUtilities.invokeLater(() -> dialogHolder[0].dispose());
              }
            },
            "katago-nvidia-runtime-bootstrap");
    worker.start();

    if (SwingUtilities.isEventDispatchThread()) {
      dialogHolder[0].setVisible(true);
    } else {
      try {
        SwingUtilities.invokeAndWait(() -> dialogHolder[0].setVisible(true));
      } catch (Exception e) {
        throw new IOException("Unable to show NVIDIA bootstrap dialog", e);
      }
    }

    if (cancelHolder[0] != null) {
      throw cancelHolder[0];
    }
    if (errorHolder[0] != null) {
      throw errorHolder[0];
    }
  }

  private static BenchmarkResult parseBenchmarkOutput(String output) {
    if (output == null || output.trim().isEmpty()) {
      return null;
    }
    KataGoBenchmarkObservation observation = KataGoBenchmarkParser.parse(output, 0);
    if (observation.failureDetected() || observation.recommendedThreads() <= 0) {
      return null;
    }

    List<String> summaryLines = new ArrayList<String>();
    try (BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(
                new java.io.ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8)),
                StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        String trimmed = line.trim();
        if (BENCHMARK_SUMMARY_LINE_PATTERN.matcher(trimmed).matches()) {
          summaryLines.add(trimmed);
        }
      }
    } catch (IOException e) {
      return null;
    }
    String summary = String.join(" | ", summaryLines);
    KataGoBenchmarkObservation.Measurement measurement =
        observation.recommendedMeasurement().orElse(null);
    KataGoBenchmarkObservation.ThreadMetrics metrics =
        measurement == null ? null : measurement.metrics();
    return new BenchmarkResult(
        observation.recommendedThreads(),
        observation.currentThreads(),
        observation.backend(),
        summary,
        System.currentTimeMillis(),
        "",
        observation.recommendedNnServerThreadsPerModel(),
        observation.recommendedMaxBatchSize(),
        metrics == null ? 0.0 : metrics.visitsPerSecond(),
        metrics == null ? 0.0 : metrics.nnEvalsPerSecond(),
        metrics == null ? 0.0 : metrics.averageBatchSize(),
        null,
        measurement == null ? null : measurement.settings());
  }

  private static void prependPath(ProcessBuilder processBuilder, Path path) {
    if (processBuilder == null || path == null) {
      return;
    }
    String candidate = path.toAbsolutePath().normalize().toString();
    String separator = System.getProperty("path.separator", ";");
    String original = processBuilder.environment().get("PATH");
    LinkedHashSet<String> entries = new LinkedHashSet<String>();
    entries.add(candidate);
    if (original != null && !original.trim().isEmpty()) {
      entries.addAll(Arrays.asList(original.split(Pattern.quote(separator))));
    }
    StringBuilder rebuilt = new StringBuilder();
    for (String entry : entries) {
      String trimmed = entry == null ? "" : entry.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      if (rebuilt.length() > 0) {
        rebuilt.append(separator);
      }
      rebuilt.append(trimmed);
    }
    processBuilder.environment().put("PATH", rebuilt.toString());
  }

  private static void configureNvidiaRuntimeCacheEnvironment(
      ProcessBuilder processBuilder, Path enginePath, Path runtimeDir) {
    if (processBuilder == null || runtimeDir == null) {
      return;
    }
    String backend = resolveNvidiaBackend(enginePath);
    if (backend == null) {
      return;
    }
    try {
      Path cacheRoot = Files.createDirectories(runtimeDir.resolve(NVIDIA_RUNTIME_CACHE_DIR));
      Path cudaCache = Files.createDirectories(cacheRoot.resolve(NVIDIA_CUDA_CACHE_DIR));
      processBuilder.environment().put("CUDA_CACHE_PATH", cudaCache.toString());
      if (isTensorRtBackend(backend)) {
        Path tempCache = Files.createDirectories(cacheRoot.resolve(NVIDIA_TENSORRT_TEMP_DIR));
        processBuilder.environment().put("TEMP", tempCache.toString());
        processBuilder.environment().put("TMP", tempCache.toString());
      }
    } catch (IOException e) {
      e.printStackTrace();
    }
  }

  private static boolean shouldUseAppleSiliconAnalysisProfile(String engineCommand) {
    if (!isAppleSiliconHost()) {
      return false;
    }
    String normalized = engineCommand == null ? "" : engineCommand.toLowerCase(Locale.ROOT);
    if (!normalized.contains(" analysis")) {
      return false;
    }
    return Config.isBundledKataGoCommand(engineCommand);
  }

  private static boolean looksLikeKataGoCommand(String engineCommand) {
    String normalized = engineCommand == null ? "" : engineCommand.toLowerCase(Locale.ROOT);
    return normalized.contains("katago");
  }

  private static AnalysisThreadProfile resolveAppleSiliconAnalysisProfile(
      int maxVisits, boolean isBatchAnalysisMode) {
    int totalThreadBudget = Math.max(4, Math.min(16, Utils.getRecommendedKataGoThreads()));
    int effectiveVisits = Math.max(1, maxVisits);
    int perAnalysisThread;
    int maxParallelAnalyses;

    if (effectiveVisits <= 8) {
      perAnalysisThread = 1;
      maxParallelAnalyses = MAX_APPLE_ANALYSIS_THREADS;
    } else if (effectiveVisits <= 36) {
      perAnalysisThread = 2;
      maxParallelAnalyses = 6;
    } else if (effectiveVisits <= 100) {
      perAnalysisThread = 2;
      maxParallelAnalyses = 5;
    } else if (effectiveVisits <= 220) {
      perAnalysisThread = 3;
      maxParallelAnalyses = 4;
    } else {
      perAnalysisThread = Math.min(4, Math.max(2, totalThreadBudget / 3));
      maxParallelAnalyses = 3;
    }

    if (isBatchAnalysisMode && effectiveVisits >= 100) {
      perAnalysisThread = Math.max(perAnalysisThread, 3);
      maxParallelAnalyses = Math.min(maxParallelAnalyses, 4);
    }

    int numAnalysisThreads =
        Math.max(
            2, Math.min(maxParallelAnalyses, Math.max(1, totalThreadBudget / perAnalysisThread)));

    if (effectiveVisits <= 12 && totalThreadBudget >= 6) {
      numAnalysisThreads =
          Math.max(numAnalysisThreads, Math.min(MAX_APPLE_ANALYSIS_THREADS, totalThreadBudget));
    }

    return new AnalysisThreadProfile(numAnalysisThreads, perAnalysisThread);
  }

  private static AnalysisThreadProfile resolveWholeGameAnalysisProfile() {
    int totalThreadBudget = Math.max(2, Math.min(24, Utils.getRecommendedKataGoThreads()));
    int numAnalysisThreads = Math.max(2, Math.min(8, totalThreadBudget / 2));
    int perAnalysisThread = Math.max(1, Math.min(2, totalThreadBudget / numAnalysisThreads));
    return new AnalysisThreadProfile(numAnalysisThreads, perAnalysisThread);
  }

  private static Path getBundledHomeDataDir() {
    if (Lizzie.config == null) {
      return null;
    }
    return Lizzie.config
        .getRuntimeWorkDirectory()
        .toPath()
        .resolve(BUNDLED_HOME_DATA_DIR)
        .toAbsolutePath()
        .normalize();
  }

  private static Path getOpenClFp32HomeDataDir() {
    if (Lizzie.config == null) {
      return null;
    }
    return Lizzie.config
        .getRuntimeWorkDirectory()
        .toPath()
        .resolve(OPENCL_FP32_HOME_DATA_DIR)
        .toAbsolutePath()
        .normalize();
  }

  private static Path getOpenClFp32CompatibilityMarker() {
    Path homeDataDir = getOpenClFp32HomeDataDir();
    return homeDataDir == null ? null : homeDataDir.resolve(OPENCL_FP32_COMPATIBILITY_MARKER);
  }

  /**
   * Returns true when the bundled engine still needs a one-time OpenCL autotuning pass, i.e. no
   * cached tuning parameters exist yet. The first OpenCL tuning can take a few minutes, so callers
   * should grant a longer startup budget in that case.
   */
  public static boolean needsFirstOpenCLTuning(Path enginePath) {
    return needsFirstOpenCLTuning(enginePath, false);
  }

  public static boolean needsFirstOpenCLTuning(Path enginePath, boolean openClFp32Compatibility) {
    if (!isWindowsPlatform()) {
      return false;
    }
    if (enginePath == null || !Config.isBundledKataGoExecutable(enginePath)) {
      return false;
    }
    // NVIDIA TensorRT/CUDA packages do not rely on the OpenCL tuning cache.
    if (resolveNvidiaBackend(enginePath) != null) {
      return false;
    }
    Path homeDataDir =
        openClFp32Compatibility ? getOpenClFp32HomeDataDir() : getBundledHomeDataDir();
    if (homeDataDir == null) {
      return false;
    }
    Path tuningDir = homeDataDir.resolve("opencltuning");
    if (!Files.isDirectory(tuningDir)) {
      return true;
    }
    try (Stream<Path> entries = Files.list(tuningDir)) {
      return entries.noneMatch(
          p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".txt"));
    } catch (IOException e) {
      return true;
    }
  }

  private static boolean shouldUseOpenClFp32Compatibility(
      List<String> command, Path enginePath, BooleanSupplier cancelled,
      java.util.function.Consumer<Process> started) {
    if (!isBundledOpenClPath(enginePath)) {
      return false;
    }
    if ("false".equalsIgnoreCase(effectiveOverrideValue(command, "openclUseFP16"))) {
      return true;
    }
    String driverVersion = resolveNvidiaDriverVersion(cancelled, started);
    Path marker = getOpenClFp32CompatibilityMarker();
    if (marker == null || !Files.isRegularFile(marker)) {
      return false;
    }
    String expected = buildOpenClCompatibilitySignature(command, enginePath, driverVersion);
    if (expected.isEmpty()) {
      return false;
    }
    try {
      return expected.equals(Files.readString(marker, StandardCharsets.UTF_8).trim());
    } catch (IOException e) {
      return false;
    }
  }

  private static String resolveNvidiaDriverVersion() {
    return resolveNvidiaDriverVersion(() -> false, process -> {});
  }

  private static String resolveNvidiaDriverVersion(
      BooleanSupplier cancelled, java.util.function.Consumer<Process> started) {
    throwIfLaunchPreparationCancelled(cancelled);
    String configured = System.getProperty(OPENCL_NVIDIA_DRIVER_VERSION_PROPERTY, "").trim();
    if (!configured.isEmpty()) {
      return "none".equalsIgnoreCase(configured) ? "" : normalizeDriverVersion(configured);
    }
    ensureNvidiaGpuDetection(cancelled, started);
    return detectedNvidiaDriverVersion;
  }

  /**
   * The driver and GPUs for the INT8 gate, detected once per process together with the driver
   * version. The driver and GPU test properties each replace their half of the detection.
   */
  static CudaInt8Support.Hardware resolveNvidiaHardware(
      BooleanSupplier cancelled, java.util.function.Consumer<Process> started) {
    String driver = resolveNvidiaDriverVersion(cancelled, started);
    String configuredGpus =
        System.getProperty(CudaInt8Support.COMPUTE_CAPABILITIES_PROPERTY, "").trim();
    if (!configuredGpus.isEmpty()) {
      return new CudaInt8Support.Hardware(
          driver, CudaInt8Support.parseComputeCapabilities(configuredGpus));
    }
    ensureNvidiaGpuDetection(cancelled, started);
    return new CudaInt8Support.Hardware(driver, detectedNvidiaGpus);
  }

  /** As above without any query: empty until this process has detected its GPUs. */
  public static Optional<CudaInt8Support.Hardware> cachedNvidiaHardware() {
    String configuredDriver = System.getProperty(OPENCL_NVIDIA_DRIVER_VERSION_PROPERTY, "").trim();
    String configuredGpus =
        System.getProperty(CudaInt8Support.COMPUTE_CAPABILITIES_PROPERTY, "").trim();
    boolean detected = nvidiaDriverDetectionComplete;
    String driver =
        !configuredDriver.isEmpty()
            ? ("none".equalsIgnoreCase(configuredDriver)
                ? ""
                : normalizeDriverVersion(configuredDriver))
            : detected ? detectedNvidiaDriverVersion : null;
    List<CudaInt8Support.Gpu> gpus =
        !configuredGpus.isEmpty()
            ? CudaInt8Support.parseComputeCapabilities(configuredGpus)
            : detected ? detectedNvidiaGpus : null;
    return driver == null || gpus == null
        ? Optional.empty()
        : Optional.of(new CudaInt8Support.Hardware(driver, gpus));
  }

  private static void ensureNvidiaGpuDetection(
      BooleanSupplier cancelled, java.util.function.Consumer<Process> started) {
    if (nvidiaDriverDetectionComplete) {
      return;
    }
    try {
      do {
        throwIfLaunchPreparationCancelled(cancelled);
      } while (!NVIDIA_DRIVER_DETECTION_LOCK.tryLock(100, TimeUnit.MILLISECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CancellationException("NVIDIA driver detection interrupted");
    }
    try {
      throwIfLaunchPreparationCancelled(cancelled);
      if (!nvidiaDriverDetectionComplete) {
        NvidiaGpuDetector.DetectionResult detection =
            NvidiaGpuDetector.detectBestGpu(cancelled, started);
        throwIfLaunchPreparationCancelled(cancelled);
        List<CudaInt8Support.Gpu> gpus = new ArrayList<>();
        if (detection != null && detection.detected && detection.gpus != null) {
          for (NvidiaGpuDetector.GpuInfo gpu : detection.gpus) {
            gpus.add(
                new CudaInt8Support.Gpu(
                    gpu.name, gpu.hasComputeCapability() ? gpu.computeCapabilityText() : ""));
          }
        }
        detectedNvidiaDriverVersion =
            detection != null && detection.bestGpu != null
                ? normalizeDriverVersion(detection.bestGpu.driverVersion)
                : "";
        detectedNvidiaGpus = List.copyOf(gpus);
        nvidiaDriverDetectionComplete = true;
      }
    } finally {
      NVIDIA_DRIVER_DETECTION_LOCK.unlock();
    }
  }

  private static void throwIfLaunchPreparationCancelled(BooleanSupplier cancelled) {
    if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
      throw new CancellationException("Engine launch preparation cancelled");
  }

  private static String normalizeDriverVersion(String driverVersion) {
    return driverVersion == null ? "" : driverVersion.trim().replace(',', '.');
  }

  private static Path resolveEffectiveHomeDataDir(List<String> command, Path fallback) {
    String configured = effectiveOverrideValue(command, "homeDataDir");
    if (configured.isEmpty()) {
      return fallback;
    }
    try {
      Path path = Paths.get(configured);
      if (!path.isAbsolute() && Lizzie.config != null) {
        path = Lizzie.config.getRuntimeWorkDirectory().toPath().resolve(path);
      }
      return path.toAbsolutePath().normalize();
    } catch (Exception e) {
      return fallback;
    }
  }

  private static void prepareBundledOpenClTuningCache(
      Path enginePath, Path homeDataDir, EngineCommandVisibility visibility) {
    if (!isBundledOpenClPath(enginePath) || homeDataDir == null) {
      return;
    }
    synchronized (OPENCL_TUNING_CACHE_LOCK) {
      Path generationMarker = homeDataDir.resolve(OPENCL_TUNING_CACHE_GENERATION_MARKER);
      try {
        if (Files.isRegularFile(generationMarker)
            && OPENCL_TUNING_CACHE_GENERATION.equals(
                Files.readString(generationMarker, StandardCharsets.UTF_8).trim())) {
          return;
        }

        Path tuningDir = homeDataDir.resolve("opencltuning");
        if (Files.exists(tuningDir)) {
          Path quarantine = availableOpenClTuningQuarantinePath(homeDataDir);
          Files.move(tuningDir, quarantine);
          System.err.println(
              "Moved legacy KataGo OpenCL tuning cache to "
                  + visibility.engineOutput(quarantine.toAbsolutePath().toString()));
        }
        Files.writeString(
            generationMarker,
            OPENCL_TUNING_CACHE_GENERATION,
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE);
      } catch (IOException e) {
        System.err.println(
            "Unable to prepare KataGo OpenCL tuning cache: " + visibility.errorMessage(e));
      }
    }
  }

  private static Path availableOpenClTuningQuarantinePath(Path homeDataDir) {
    Path candidate = homeDataDir.resolve("opencltuning-legacy");
    int suffix = 1;
    while (Files.exists(candidate)) {
      candidate = homeDataDir.resolve("opencltuning-legacy-" + suffix++);
    }
    return candidate;
  }

  private static String buildOpenClCompatibilitySignature(
      List<String> command, Path enginePath, String driverVersion) {
    Path modelPath = findCommandPath(command, "-model", "--model", "-weights", "--weights");
    if (enginePath == null || modelPath == null) {
      return "";
    }
    StringBuilder signature = new StringBuilder("v1");
    signature.append("|driver=").append(normalizeDriverVersion(driverVersion));
    appendPathFingerprint(signature, enginePath);
    appendPathFingerprint(signature, modelPath);
    return signature.toString();
  }

  /**
   * Every value of {@code options} in {@code command}, in order, as absolute paths; empty when
   * there is none and when one is not a path.
   */
  private static List<Path> findCommandPaths(List<String> command, String... options) {
    return findCommandPaths(Path.of(""), command, options);
  }

  /** As above, with relative paths taken from {@code directory}. */
  private static List<Path> findCommandPaths(
      Path directory, List<String> command, String... options) {
    List<Path> paths = new ArrayList<Path>();
    if (command == null || options == null) {
      return paths;
    }
    List<String> names = Arrays.asList(options);
    for (int i = 0; i + 1 < command.size(); i++) {
      if (!names.contains(command.get(i))) {
        continue;
      }
      try {
        paths.add(directory.resolve(command.get(++i)).toAbsolutePath().normalize());
      } catch (Exception e) {
        return List.of();
      }
    }
    return paths;
  }

  private static Path findCommandPath(List<String> command, String... options) {
    if (command == null || options == null) {
      return null;
    }
    for (int i = 0; i + 1 < command.size(); i++) {
      String candidate = command.get(i);
      for (String option : options) {
        if (!option.equals(candidate)) {
          continue;
        }
        try {
          return Paths.get(command.get(i + 1)).toAbsolutePath().normalize();
        } catch (Exception e) {
          return null;
        }
      }
    }
    return null;
  }

  static String tuningCommandSemantics(List<String> command) {
    if (command == null || command.isEmpty()) {
      return "";
    }
    String configLayers = additionalConfigSemantics(command);
    try {
      Map<String, String> canonical = new TreeMap<String, String>();
      for (Map.Entry<String, String> entry :
          KataGoCommandSpec.parse(command).effectiveOverrides().entrySet()) {
        if (!isTuningFingerprintOverride(entry.getKey())) {
          canonical.put(entry.getKey(), entry.getValue());
        }
      }
      StringBuilder result = new StringBuilder();
      for (Map.Entry<String, String> entry : canonical.entrySet()) {
        result.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
      }
      return result.append(configLayers).toString();
    } catch (RuntimeException e) {
      return configLayers;
    }
  }

  static String officialTuningCommandSemantics(List<String> command) {
    StringBuilder result = new StringBuilder();
    if (command != null && !command.isEmpty()) {
      try {
        Map<String, String> canonical = new TreeMap<String, String>();
        for (Map.Entry<String, String> entry :
            KataGoCommandSpec.parse(command).effectiveOverrides().entrySet()) {
          if (!isOfficialTuningFingerprintOverride(entry.getKey())) {
            canonical.put(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue());
          }
        }
        for (Map.Entry<String, String> entry : canonical.entrySet()) {
          result.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
        }
      } catch (RuntimeException ignored) {
      }
    }
    result.append(additionalConfigSemantics(command));
    result
        .append("benchmarkMode=officialThreads\n")
        .append("benchmarkTimeSeconds=")
        .append(resolveBenchmarkTimeSeconds())
        .append('\n');
    return result.toString();
  }

  private static String additionalConfigSemantics(List<String> command) {
    if (command == null) return "";
    StringBuilder result = new StringBuilder();
    boolean first = true;
    for (int i = 2; i + 1 < command.size(); i++) {
      String option = command.get(i);
      if (!"-config".equals(option) && !"--config".equals(option)) continue;
      Path path = Path.of(command.get(++i)).toAbsolutePath().normalize();
      if (first) {
        first = false;
        continue;
      }
      try {
        java.nio.file.attribute.BasicFileAttributes attributes =
            Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class);
        if (!attributes.isRegularFile()) throw new IOException(path.toString());
        result
            .append("configLayer=")
            .append(path)
            .append('|')
            .append(attributes.size())
            .append('|')
            .append(attributes.lastModifiedTime().toMillis())
            .append('\n');
      } catch (IOException unavailable) {
        throw new java.io.UncheckedIOException(unavailable);
      }
    }
    return result.toString();
  }

  private static boolean isOfficialTuningFingerprintOverride(String key) {
    String normalized = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
    return normalized.equals("numsearchthreads")
        || normalized.equals("numanalysisthreads")
        || normalized.equals("numsearchthreadsperanalysisthread")
        || normalized.equals("homedatadir")
        || normalized.equals("analysispvlen")
        || normalized.equals("logtostderr")
        || normalized.equals("logallgtpcommunication")
        || normalized.equals("logsearchinfo");
  }

  private static boolean isTuningFingerprintOverride(String key) {
    if (isMetalTopologyOverride(key)) {
      return true;
    }
    String normalized = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
    return normalized.equals("nnmaxbatchsize")
        || normalized.equals("numsearchthreads")
        || normalized.equals("numanalysisthreads")
        || normalized.equals("numsearchthreadsperanalysisthread")
        || normalized.equals("homedatadir")
        || normalized.equals("analysispvlen")
        || normalized.equals("logtostderr")
        || normalized.equals("logallgtpcommunication")
        || normalized.equals("logsearchinfo");
  }

  // KataGoCommandSpec owns how -override-config groups combine: KataGo applies them in turn and a
  // later group wins. These adapters let the launch code edit its mutable command lists in place.
  // A malformed command (an override option without a value) is left as it is for KataGo to
  // report, as CudaKernelOptions does.

  /** Sets a value this launch must use, whatever any group of the command sets. */
  private static void forceOverride(List<String> command, String key, String value) {
    KataGoCommandSpec spec = parseOverridesOrNull(command);
    if (spec != null) {
      replaceContents(command, spec.withForcedOverrides(Map.of(key, value)));
    }
  }

  /** Adds a default for a key that no group of the command sets; a set value is kept. */
  private static void addOverrideDefault(List<String> command, String key, String value) {
    KataGoCommandSpec spec = parseOverridesOrNull(command);
    if (spec != null) {
      replaceContents(command, spec.withManagedOverrides(Map.of(key, value)));
    }
  }

  /** Returns the value KataGo uses for {@code key}, or "" when no group sets it. */
  private static String effectiveOverrideValue(List<String> command, String key) {
    KataGoCommandSpec spec = parseOverridesOrNull(command);
    return spec == null ? "" : spec.overrideValue(key).orElse("");
  }

  /**
   * Returns whether any group sets {@code key}. Letter case is ignored, as it always was here, so
   * a key the user typed in other case still keeps KG-next from adding its default beside it.
   */
  private static boolean hasOverrideKey(List<String> command, String key) {
    KataGoCommandSpec spec = parseOverridesOrNull(command);
    return spec != null && spec.hasOverrideMatching(key::equalsIgnoreCase);
  }

  private static KataGoCommandSpec parseOverridesOrNull(List<String> command) {
    if (command == null) {
      return null;
    }
    try {
      return KataGoCommandSpec.parse(command);
    } catch (IllegalArgumentException malformed) {
      return null;
    }
  }

  private static void replaceContents(List<String> command, List<String> edited) {
    command.clear();
    command.addAll(edited);
  }

  // KataGo exits at startup when analysisPVLen is out of range: `katago gtp` takes 1 to 1000, and
  // `katago analysis` takes 1 to 100 up to the bundled 47aadc08 engine (1 to 1000 only from
  // upstream 7e780b64). The setting limits how much of a variation the board shows, so only the
  // value passed to the engine is capped.
  static final int MAX_GTP_PV_LEN = 1000;
  static final int MAX_ANALYSIS_ENGINE_PV_LEN = 100;

  private static void appendAnalysisPvLenOverride(List<String> command, int maxPvLen) {
    int pvLen = resolveAnalysisPvLenOverride(maxPvLen);
    if (pvLen <= 0 || hasOverrideKey(command, "analysisPVLen")) {
      return;
    }
    addOverrideDefault(command, "analysisPVLen", String.valueOf(pvLen));
  }

  static int resolveAnalysisPvLenOverride(int maxPvLen) {
    if (Lizzie.config == null) {
      return 15;
    }
    return Math.min(Math.max(0, Lizzie.config.limitBranchLength), maxPvLen);
  }

  private static boolean isAppleSiliconHost() {
    String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
    return (osName.contains("mac") || osName.contains("darwin"))
        && (arch.contains("arm64") || arch.contains("aarch64"));
  }

  static boolean shouldRunAppleSiliconAutoBenchmark(SetupSnapshot snapshot) {
    if (Lizzie.config == null
        || Lizzie.config.uiConfig == null
        || !Lizzie.config.enableStartupBenchmark) {
      return false;
    }
    if (!isAppleSiliconOptimizationEligible(snapshot)) {
      return false;
    }
    if (isStartupBenchmarkDismissed(snapshot)) {
      return false;
    }
    return matchingAppleTuningProfile(snapshot).isEmpty();
  }

  private static Optional<KataGoTuningProfile> matchingAppleTuningProfile(SetupSnapshot snapshot) {
    if (snapshot == null || Lizzie.config == null || Lizzie.config.uiConfig == null) {
      return Optional.empty();
    }
    EngineData entry = EngineThreadPolicy.findSavedEntry(snapshot.savedEntryId);
    if (entry == null || entry.threadPolicy == null) return Optional.empty();
    KataGoTuningStore tuningStore = new KataGoTuningStore(entry.threadPolicy);
    if (!tuningStore.hasStoredProfile()) {
      return Optional.empty();
    }
    try {
      KataGoTuningFingerprint officialFingerprint =
          KataGoTuningFingerprint.create(
              snapshot.enginePath,
              snapshot.activeWeightPath,
              snapshot.gtpConfigPath,
              currentAppleHardwareProfile(),
              officialTuningCommandSemantics(snapshotSourceCommand(snapshot)));
      Optional<KataGoTuningProfile> official = tuningStore.loadMatching(officialFingerprint);
      if (official.isPresent()) {
        return official;
      }
      KataGoTuningFingerprint experimentalFingerprint =
          KataGoTuningFingerprint.create(
              snapshot.enginePath,
              snapshot.activeWeightPath,
              snapshot.gtpConfigPath,
              currentAppleHardwareProfile(),
              tuningCommandSemantics(snapshotSourceCommand(snapshot)));
      return tuningStore.loadMatching(experimentalFingerprint);
    } catch (IOException | RuntimeException e) {
      return Optional.empty();
    }
  }

  static boolean isStartupBenchmarkDismissed(SetupSnapshot snapshot) {
    if (snapshot == null || Lizzie.config == null || Lizzie.config.uiConfig == null) {
      return false;
    }
    String expectedSignature = buildBenchmarkSignature(snapshot);
    String dismissedSignature =
        Lizzie.config.uiConfig.optString(BENCHMARK_DISMISSED_SIGNATURE_KEY, "").trim();
    if (!expectedSignature.equals(dismissedSignature)) {
      return false;
    }
    int dismissedVersion = Lizzie.config.uiConfig.optInt(BENCHMARK_DISMISSED_VERSION_KEY, 0);
    return dismissedVersion >= APPLE_AUTO_OPTIMIZE_VERSION;
  }

  static void rememberStartupBenchmarkDismissal(SetupSnapshot snapshot) {
    if (snapshot == null || Lizzie.config == null || Lizzie.config.uiConfig == null) {
      return;
    }
    Lizzie.config.uiConfig.put(
        BENCHMARK_DISMISSED_SIGNATURE_KEY, buildBenchmarkSignature(snapshot));
    Lizzie.config.uiConfig.put(BENCHMARK_DISMISSED_VERSION_KEY, APPLE_AUTO_OPTIMIZE_VERSION);
    try {
      Lizzie.config.save();
    } catch (IOException e) {
      e.printStackTrace();
    }
  }

  private static boolean isAppleSiliconOptimizationEligible(SetupSnapshot snapshot) {
    if (!isAppleSiliconHost() || !benchmarkUnavailableReason(snapshot).isEmpty()) {
      return false;
    }
    if (!Config.isBundledKataGoExecutable(snapshot.enginePath)) {
      return false;
    }
    String enginePath =
        snapshot.enginePath.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
    return enginePath.contains("macos-arm64");
  }

  static String buildBenchmarkSignature(SetupSnapshot snapshot) {
    if (snapshot == null) {
      return "";
    }
    StringBuilder builder = new StringBuilder();
    appendPathFingerprint(builder, snapshot.enginePath);
    appendPathFingerprint(builder, snapshot.gtpConfigPath);
    appendPathFingerprint(builder, snapshot.analysisConfigPath);
    appendPathFingerprint(builder, snapshot.activeWeightPath);
    return builder.toString();
  }

  private static void appendPathFingerprint(StringBuilder builder, Path path) {
    if (path == null) {
      builder.append("|missing");
      return;
    }
    Path normalized = path.toAbsolutePath().normalize();
    builder.append('|').append(normalized);
    try {
      builder.append(':').append(Files.size(normalized));
      builder.append(':').append(Files.getLastModifiedTime(normalized).toMillis());
    } catch (IOException e) {
      builder.append(":0:0");
    }
  }

  private static List<Path> collectRuntimeSearchDirs(
      Path enginePath, Path runtimeDir, String runtimeSearchPath) {
    LinkedHashSet<Path> paths = new LinkedHashSet<Path>();
    if (enginePath != null && enginePath.getParent() != null) {
      paths.add(enginePath.getParent().toAbsolutePath().normalize());
    }
    if (runtimeDir != null) {
      paths.add(runtimeDir.toAbsolutePath().normalize());
    }
    if (runtimeSearchPath != null && !runtimeSearchPath.trim().isEmpty()) {
      String separator = System.getProperty("path.separator", ";");
      for (String entry : runtimeSearchPath.split(Pattern.quote(separator))) {
        if (entry == null || entry.trim().isEmpty()) {
          continue;
        }
        try {
          Path candidate = Paths.get(entry).toAbsolutePath().normalize();
          if (Files.isDirectory(candidate)) {
            paths.add(candidate);
          }
        } catch (Exception e) {
        }
      }
    }
    return new ArrayList<Path>(paths);
  }

  private static String formatRuntimeSearchDirs(List<Path> searchDirs) {
    if (searchDirs == null || searchDirs.isEmpty()) {
      return "";
    }
    List<String> displayPaths = new ArrayList<String>();
    for (Path dir : searchDirs) {
      if (dir == null) {
        continue;
      }
      displayPaths.add(dir.toAbsolutePath().normalize().toString());
      if (displayPaths.size() >= 2) {
        break;
      }
    }
    return String.join(" ; ", displayPaths);
  }

  private static boolean pathEquals(Path left, Path right) {
    if (left == null || right == null) {
      return false;
    }
    return left.toAbsolutePath().normalize().equals(right.toAbsolutePath().normalize());
  }

  private static boolean isTensorRtEngineActive(SetupSnapshot snapshot, TensorRtInstallSpec spec) {
    if (spec == null || spec.targetEnginePath == null) {
      return false;
    }
    if (pathEquals(snapshot == null ? null : snapshot.enginePath, spec.targetEnginePath)) {
      return true;
    }
    return pathEquals(resolveConfiguredActiveEnginePath(), spec.targetEnginePath);
  }

  private static Path resolveConfiguredActiveEnginePath() {
    if (Lizzie.config == null || Lizzie.config.uiConfig == null) {
      return null;
    }
    try {
      ArrayList<EngineData> engines = Utils.getEngineData();
      int defaultEngine = Lizzie.config.uiConfig.optInt("default-engine", -1);
      Path defaultEnginePath = resolveEngineDataPath(engines, defaultEngine);
      if (defaultEnginePath != null) {
        return defaultEnginePath;
      }
      if (engines != null) {
        for (EngineData engineData : engines) {
          if (engineData != null && engineData.isDefault) {
            Path enginePath = resolveEngineDataPath(engineData);
            if (enginePath != null) {
              return enginePath;
            }
          }
        }
      }
      String rememberedPath =
          Lizzie.config.uiConfig.optString("katago-auto-setup-engine-path", "").trim();
      if (!rememberedPath.isEmpty()) {
        return Paths.get(rememberedPath).toAbsolutePath().normalize();
      }
    } catch (Exception e) {
      return null;
    }
    return null;
  }

  private static Path resolveEngineDataPath(ArrayList<EngineData> engines, int index) {
    if (engines == null || index < 0 || index >= engines.size()) {
      return null;
    }
    return resolveEngineDataPath(engines.get(index));
  }

  private static Path resolveEngineDataPath(EngineData engineData) {
    if (engineData == null || engineData.commands == null || engineData.commands.trim().isEmpty()) {
      return null;
    }
    return resolveCommandExecutable(Utils.splitCommand(engineData.commands));
  }

  private static boolean hasFile(List<Path> searchDirs, String fileName) {
    for (Path dir : searchDirs) {
      if (dir == null) {
        continue;
      }
      if (fileName.contains("*")) {
        String prefix = fileName.substring(0, fileName.indexOf('*'));
        String suffix = fileName.substring(fileName.indexOf('*') + 1);
        try (Stream<Path> files = Files.list(dir)) {
          boolean found =
              files.anyMatch(
                  path -> {
                    String name = path.getFileName().toString();
                    // The name first: on Windows, a look at every file of the PATH takes seconds.
                    return name.startsWith(prefix)
                        && name.endsWith(suffix)
                        && Files.isRegularFile(path);
                  });
          if (found) {
            return true;
          }
        } catch (IOException e) {
        }
        continue;
      }
      if (Files.isRegularFile(dir.resolve(fileName))) {
        return true;
      }
    }
    return false;
  }

  static List<List<String>> requiredRuntimeDllGroups(Path enginePath, String backend) {
    return requiredRuntimeDllGroups(
        enginePath, backend, hasVerifiedStaticZlibProvenance(enginePath, backend));
  }

  private static List<List<String>> requiredRuntimeDllGroups(
      Path enginePath, String backend, boolean staticZlib) {
    if (isTensorRtBackend(backend)) {
      if (staticZlib) {
        // The pinned Transformer build imports the ONNX parser at process startup.
        List<List<String>> required =
            new ArrayList<>(REQUIRED_NVIDIA_TRT10_9_RUNTIME_DLL_GROUPS_STATIC_ZLIB);
        required.add(List.of("nvonnxparser_10.dll"));
        return required;
      }
      return REQUIRED_NVIDIA_TRT10_9_RUNTIME_DLL_GROUPS;
    }
    if (usesCuda13_2Runtime(enginePath, backend)) {
      return staticZlib
          ? REQUIRED_NVIDIA_CUDA13_2_RUNTIME_DLL_GROUPS_STATIC_ZLIB
          : REQUIRED_NVIDIA_CUDA13_2_RUNTIME_DLL_GROUPS;
    }
    if (usesCuda12_8Runtime(enginePath, backend)) {
      return staticZlib
          ? REQUIRED_NVIDIA_CUDA12_8_RUNTIME_DLL_GROUPS_STATIC_ZLIB
          : REQUIRED_NVIDIA_CUDA12_8_RUNTIME_DLL_GROUPS;
    }
    if (usesLegacyCudnn8Runtime(enginePath)) {
      return staticZlib
          ? REQUIRED_NVIDIA_CUDA12_1_CUDNN8_RUNTIME_DLL_GROUPS_STATIC_ZLIB
          : REQUIRED_NVIDIA_CUDA12_1_CUDNN8_RUNTIME_DLL_GROUPS;
    }
    return staticZlib
        ? REQUIRED_NVIDIA_CUDA12_1_CUDNN9_RUNTIME_DLL_GROUPS_STATIC_ZLIB
        : REQUIRED_NVIDIA_CUDA12_1_CUDNN9_RUNTIME_DLL_GROUPS;
  }

  private static CudaRuntimeProfile cudaRuntimeProfile(Path enginePath, String backend) {
    if (isTensorRtBackend(backend)) {
      return CudaRuntimeProfile.CUDA_12_8;
    }
    if (usesCuda13_2Runtime(enginePath, backend)) {
      return CudaRuntimeProfile.CUDA_13_2;
    }
    return usesCuda12_8Runtime(enginePath, backend) ? CudaRuntimeProfile.CUDA_12_8 : null;
  }

  private static boolean usesCuda13_2Runtime(Path enginePath, String backend) {
    if (!(NVIDIA_BACKEND.equalsIgnoreCase(backend)
            || NVIDIA50_CUDA_BACKEND.equalsIgnoreCase(backend))
        || enginePath == null
        || enginePath.getParent() == null) {
      return false;
    }
    Path engineDirectoryName = enginePath.getParent().getFileName();
    if (engineDirectoryName != null
        && NVIDIA_CUDA13_ENGINE_DIR.equalsIgnoreCase(engineDirectoryName.toString())) {
      return true;
    }
    Path manifest = enginePath.getParent().resolve(NVIDIA_RUNTIME_MANIFEST_NAME);
    if (!Files.isRegularFile(manifest)) {
      return false;
    }
    try {
      String text = Files.readString(manifest, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
      String profile = null;
      for (String line : text.replace("\r", "").split("\n")) {
        if (!line.trim().startsWith("profile:")) {
          continue;
        }
        if (profile != null) {
          return false;
        }
        profile = line.trim();
      }
      return ("profile: " + CudaRuntimeProfile.CUDA_13_2.id).equals(profile);
    } catch (IOException e) {
      return false;
    }
  }

  private static boolean usesCuda12_8Runtime(Path enginePath, String backend) {
    if (NVIDIA50_CUDA_BACKEND.equalsIgnoreCase(backend)) {
      return true;
    }
    if (!NVIDIA_BACKEND.equalsIgnoreCase(backend)
        || enginePath == null
        || enginePath.getParent() == null) {
      return false;
    }
    Path manifest = enginePath.getParent().resolve(NVIDIA_RUNTIME_MANIFEST_NAME);
    if (!Files.isRegularFile(manifest)) {
      return false;
    }
    try {
      return Files.readString(manifest, StandardCharsets.UTF_8)
          .toLowerCase(Locale.ROOT)
          .contains("profile: cuda12.8-cudnn9");
    } catch (IOException e) {
      return false;
    }
  }

  private static boolean usesLegacyCudnn8Runtime(Path enginePath) {
    if (enginePath == null || enginePath.getParent() == null) {
      return false;
    }
    Path engineDir = enginePath.getParent();
    Path manifest = engineDir.resolve(NVIDIA_RUNTIME_MANIFEST_NAME);
    if (Files.isRegularFile(manifest)) {
      try {
        String text = Files.readString(manifest, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
        if (text.contains("profile: cuda12.1-cudnn9")) {
          return false;
        }
        if (text.contains("profile: cuda12.1-cudnn8")) {
          return true;
        }
      } catch (IOException e) {
      }
    }
    return Files.isRegularFile(engineDir.resolve("cudnn64_8.dll"))
        && !Files.isRegularFile(engineDir.resolve("cudnn64_9.dll"));
  }

  private static boolean hasPinnedRuntimePackageManifest(
      List<Path> searchDirs, String label, String version, String sha256) {
    for (Path directory : searchDirs) {
      if (directory == null) {
        continue;
      }
      for (String manifestName : Arrays.asList(NVIDIA_RUNTIME_MANIFEST_NAME, "manifest.txt")) {
        Path manifest = directory.resolve(manifestName);
        if (!Files.isRegularFile(manifest)) {
          continue;
        }
        try {
          String text = Files.readString(manifest, StandardCharsets.UTF_8);
          if (containsPinnedRuntimePackageManifestEntry(text, label, version, sha256)) {
            return true;
          }
        } catch (IOException e) {
        }
      }
    }
    return false;
  }

  private static boolean containsPinnedRuntimePackageManifestEntry(
      String manifestText, String label, String version, String sha256) {
    if (manifestText == null) {
      return false;
    }
    String normalized = manifestText.toLowerCase(Locale.ROOT).replace("\r", "");
    String[] lines = normalized.split("\n");
    String packageLabel = label.toLowerCase(Locale.ROOT);
    String bundledPrefix = "- " + packageLabel + ": " + version + " |";
    String bundledSuffix = "| sha256=" + sha256;
    String installedHeader = packageLabel + ": " + version;
    String installedSha = "sha-256: " + sha256;
    for (int index = 0; index < lines.length; index++) {
      String line = lines[index].trim();
      if (line.startsWith(bundledPrefix) && line.endsWith(bundledSuffix)) {
        return true;
      }
      if (line.equals(installedHeader)
          && index + 2 < lines.length
          && lines[index + 2].trim().equals(installedSha)) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasAnyFile(List<Path> searchDirs, List<String> fileNames) {
    for (String fileName : fileNames) {
      if (hasFile(searchDirs, fileName)) {
        return true;
      }
    }
    return false;
  }

  private static String describeRequirementGroup(List<String> requirementGroup) {
    if (requirementGroup == null || requirementGroup.isEmpty()) {
      return "";
    }
    if (requirementGroup.size() == 1) {
      return requirementGroup.get(0);
    }
    return String.join(" or ", requirementGroup);
  }

  private static Path findDirectoryContainingRequiredDlls(
      List<Path> searchDirs, List<List<String>> requiredDllGroups) {
    for (Path dir : searchDirs) {
      if (dir == null) {
        continue;
      }
      boolean allPresent = true;
      for (List<String> requirementGroup : requiredDllGroups) {
        if (!hasAnyFile(Arrays.asList(dir), requirementGroup)) {
          allPresent = false;
          break;
        }
      }
      if (allPresent) {
        return dir.toAbsolutePath().normalize();
      }
    }
    return null;
  }

  private static String buildMissingRuntimeMessage(NvidiaRuntimeStatus status) {
    StringBuilder builder =
        new StringBuilder(
            status != null && isTensorRtBackend(resolveNvidiaBackend(status.enginePath))
                ? resource(
                    "AutoSetup.tensorRtRuntimeMissing",
                    "TensorRT runtime is not installed. Open KataGo Auto Setup and install TensorRT"
                        + " acceleration.")
                : resource(
                    "AutoSetup.nvidiaRuntimeInstallFailed",
                    "Bundled NVIDIA files are incomplete. Please reinstall the NVIDIA package."));
    if (status != null && status.missingDlls != null && !status.missingDlls.isEmpty()) {
      builder.append(" Missing: ").append(String.join(", ", status.missingDlls));
    }
    if (status != null && status.enginePath != null) {
      // The TensorRT engine and its HumanSL companion share a directory; name the failing file.
      builder.append(" | ").append(status.enginePath.toAbsolutePath().normalize().toString());
    }
    return builder.toString();
  }

  private static Path getNvidiaRuntimeDir() {
    if (Lizzie.config != null) {
      return Lizzie.config.getRuntimeWorkDirectory().toPath().resolve(NVIDIA_RUNTIME_ROOT);
    }
    return Paths.get(System.getProperty("user.dir", "."))
        .toAbsolutePath()
        .normalize()
        .resolve("runtime")
        .resolve(NVIDIA_RUNTIME_ROOT);
  }

  public static long tensorRtDownloadCacheBytes() {
    try {
      return directorySize(getNvidiaRuntimeDir().resolve(NVIDIA_RUNTIME_DOWNLOAD_CACHE_DIR));
    } catch (IOException e) {
      return 0L;
    }
  }

  public static long cleanupTensorRtDownloadCache() throws IOException {
    return deleteDownloadCacheContents(
        getNvidiaRuntimeDir().resolve(NVIDIA_RUNTIME_DOWNLOAD_CACHE_DIR), true);
  }

  static TensorRtInstallSpec buildTensorRtInstallSpec(SetupSnapshot snapshot) {
    return buildTensorRtInstallSpec(snapshot, null);
  }

  static TensorRtInstallSpec buildTensorRtInstallSpec(
      SetupSnapshot snapshot, TensorRtRepairContext context) {
    Path runtimeRoot =
        Lizzie.config != null
            ? Lizzie.config.getRuntimeWorkDirectory().toPath()
            : Paths.get(System.getProperty("user.dir", "."))
                .toAbsolutePath()
                .normalize()
                .resolve("runtime");
    Path targetEnginePath;
    if (context != null && context.failedExecutable != null) {
      targetEnginePath = canonicalizeExistingPath(context.failedExecutable);
    } else {
      targetEnginePath = findExistingTensorRtEnginePath(snapshot, runtimeRoot);
    }
    Path targetEngineDir;
    if (targetEnginePath != null && targetEnginePath.getParent() != null) {
      targetEnginePath = targetEnginePath.toAbsolutePath().normalize();
      targetEngineDir = targetEnginePath.getParent();
    } else {
      targetEngineDir = tensorRtEngineDir(runtimeRoot, NVIDIA_TRT_ENGINE_DIR);
      targetEnginePath = targetEngineDir.resolve("katago.exe");
    }
    long katagoSize =
        resolveLongProperty(TENSORRT_KATAGO_SIZE_PROPERTY, TENSORRT_KATAGO_SIZE_BYTES);
    boolean companionDownloadNeeded =
        !hasCurrentPackagedHumanSlCompanion(targetEnginePath)
            && resolveTensorRtInstallCompanionSource(snapshot, targetEnginePath) == null
            && (directedRepairRequiresPackagedCompanion(context)
                || resolveConfiguredHumanSlCudaFallback(targetEnginePath) == null)
            && shouldDownloadTrustedCompanionArchive();
    String companionUrl =
        System.getProperty(
            TENSORRT_COMPANION_URL_PROPERTY, KATAGO_ASSETS.assetDownloadUrl(NVIDIA_CUDA_ASSET));
    String companionSha256 =
        System.getProperty(TENSORRT_COMPANION_SHA256_PROPERTY, NVIDIA_CUDA_ASSET.sha256());
    long companionSize =
        resolveLongProperty(TENSORRT_COMPANION_SIZE_PROPERTY, NVIDIA_CUDA_ASSET.sizeBytes());
    long total =
        katagoSize
            + CUDA_12_8_CUDART_SIZE_BYTES
            + CUDA_12_8_CUBLAS_SIZE_BYTES
            + CUDA_12_8_NVJITLINK_SIZE_BYTES
            + CUDA_12_8_NVRTC_SIZE_BYTES
            + CUDNN_9_SIZE_BYTES
            + TENSORRT_RUNTIME_SIZE_BYTES
            + (companionDownloadNeeded ? companionSize : 0L);
    return new TensorRtInstallSpec(
        targetEngineDir,
        targetEnginePath,
        System.getProperty(TENSORRT_KATAGO_URL_PROPERTY, TENSORRT_KATAGO_URL),
        System.getProperty(TENSORRT_KATAGO_SHA256_PROPERTY, TENSORRT_KATAGO_SHA256),
        katagoSize,
        total,
        Boolean.getBoolean(TENSORRT_SKIP_RUNTIME_FOR_TESTS_PROPERTY) ? 0 : 6,
        companionDownloadNeeded,
        companionUrl,
        companionSha256,
        companionSize);
  }

  private static Path findExistingTensorRtEnginePath(SetupSnapshot snapshot, Path runtimeRoot) {
    LinkedHashSet<Path> candidates = new LinkedHashSet<Path>();
    if (snapshot != null
        && snapshot.enginePath != null
        && isTensorRtBackend(resolveNvidiaBackend(snapshot.enginePath))) {
      candidates.add(snapshot.enginePath);
    }
    if (snapshot != null && isVerifiedPackagedHumanSlCompanion(snapshot.enginePath)) {
      candidates.add(snapshot.enginePath.resolveSibling("katago.exe"));
    }
    addTensorRtEngineCandidates(candidates, runtimeRoot);
    if (snapshot != null) {
      addTensorRtEngineCandidates(candidates, snapshot.appRoot);
      addTensorRtEngineCandidates(candidates, snapshot.workingDir);
    }
    for (Path candidate : candidates) {
      if (candidate != null && Files.isRegularFile(candidate)) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    return null;
  }

  private static void addTensorRtEngineCandidates(LinkedHashSet<Path> candidates, Path root) {
    if (candidates == null || root == null) {
      return;
    }
    candidates.add(tensorRtEngineDir(root, NVIDIA_TRT_ENGINE_DIR).resolve("katago.exe"));
    candidates.add(tensorRtEngineDir(root, NVIDIA50_TRT_ENGINE_DIR).resolve("katago.exe"));
  }

  private static Path tensorRtEngineDir(Path root, String engineDirName) {
    return root.toAbsolutePath()
        .normalize()
        .resolve("engines")
        .resolve("katago")
        .resolve(engineDirName);
  }

  private static boolean isTensorRtSourceProfileAllowed(SetupSnapshot snapshot) {
    if (snapshot == null || snapshot.enginePath == null) {
      return false;
    }
    String backend = resolveNvidiaBackend(snapshot.enginePath);
    return NVIDIA_BACKEND.equals(backend)
        || NVIDIA50_CUDA_BACKEND.equals(backend)
        || isTensorRtBackend(backend);
  }

  private static Path resolveTensorRtInstallCompanionSource(
      SetupSnapshot snapshot, Path targetEnginePath) {
    LinkedHashSet<Path> candidates = new LinkedHashSet<Path>();
    Path sourceEngine = snapshot == null ? null : snapshot.enginePath;
    if (sourceEngine != null) {
      candidates.add(sourceEngine);
      if (sourceEngine.getParent() != null
          && isTensorRtBackend(resolveNvidiaBackend(sourceEngine))) {
        candidates.add(sourceEngine.getParent().resolve(HUMAN_SL_CUDA_COMPANION_NAME));
      }
    }
    if (targetEnginePath != null && targetEnginePath.getParent() != null) {
      candidates.add(targetEnginePath.getParent().resolve(HUMAN_SL_CUDA_COMPANION_NAME));
    }
    if (snapshot != null) {
      addNvidiaCudaCompanionCandidate(candidates, snapshot.appRoot);
      addNvidiaCudaCompanionCandidate(candidates, snapshot.workingDir);
      addNvidia50CudaCompanionCandidate(candidates, snapshot.appRoot);
      addNvidia50CudaCompanionCandidate(candidates, snapshot.workingDir);
    }
    if (Lizzie.config != null) {
      addNvidiaCudaCompanionCandidate(candidates, Lizzie.config.getRuntimeWorkDirectory().toPath());
      addNvidia50CudaCompanionCandidate(
          candidates, Lizzie.config.getRuntimeWorkDirectory().toPath());
      if (Lizzie.config.leelazConfig != null) {
        JSONArray engines = Lizzie.config.leelazConfig.optJSONArray("engine-settings-list");
        if (engines != null) {
          for (int index = 0; index < engines.length(); index++) {
            JSONObject engine = engines.optJSONObject(index);
            String command = engine == null ? "" : engine.optString("command", "").trim();
            if (command.isEmpty()) {
              continue;
            }
            try {
              candidates.add(resolveCommandExecutable(Utils.splitCommand(command)));
            } catch (RuntimeException ignored) {
            }
          }
        }
      }
    }

    for (Path candidate : candidates) {
      if (candidate != null
          && (NVIDIA_BACKEND.equalsIgnoreCase(resolveNvidiaBackend(candidate))
              || NVIDIA50_CUDA_BACKEND.equalsIgnoreCase(resolveNvidiaBackend(candidate)))
          && isPinnedHumanSlCudaExecutable(candidate)) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    return null;
  }

  private static void addNvidia50CudaCompanionCandidate(LinkedHashSet<Path> candidates, Path root) {
    if (candidates == null || root == null) {
      return;
    }
    candidates.add(tensorRtEngineDir(root, NVIDIA50_CUDA_ENGINE_DIR).resolve("katago.exe"));
  }

  private static void addNvidiaCudaCompanionCandidate(LinkedHashSet<Path> candidates, Path root) {
    if (candidates == null || root == null) {
      return;
    }
    candidates.add(tensorRtEngineDir(root, NVIDIA_ENGINE_DIR).resolve("katago.exe"));
  }

  private static boolean isTensorRtBackend(String backend) {
    return NVIDIA_TRT_BACKEND.equalsIgnoreCase(backend)
        || NVIDIA50_TRT_BACKEND.equalsIgnoreCase(backend);
  }

  private static String tensorRtRecommendationText(NvidiaGpuDetector.DetectionResult gpuDetection) {
    if (gpuDetection == null) {
      return resource("AutoSetup.gpuDetecting", "Detecting NVIDIA GPU...");
    }
    if (!Utils.isBlank(gpuDetection.detailText)) {
      return gpuDetection.detailText;
    }
    if (gpuDetection.recommendation == NvidiaGpuDetector.TensorRtRecommendation.NOT_RECOMMENDED) {
      return resource(
          "AutoSetup.gpuNotRecommendTensorRt",
          "Unsupported: TensorRT 10.x requires SM 7.5+. Use CUDA/OpenCL for this GPU.");
    }
    if (gpuDetection.recommendation == NvidiaGpuDetector.TensorRtRecommendation.UNKNOWN) {
      return resource(
          "AutoSetup.gpuUnknownTensorRt",
          "Could not confirm Compute Capability. You can try manually, but CUDA/OpenCL is safer if"
              + " startup fails.");
    }
    return resource(
        "AutoSetup.tensorRtGpuHint",
        "TensorRT is optional for RTX 30 series and earlier NVIDIA GPUs. "
            + "RTX 40/50 should use CUDA; GTX 10 series and older should use CUDA/OpenCL.");
  }

  private static long resolveLongProperty(String key, long fallback) {
    String value = System.getProperty(key, "").trim();
    if (value.isEmpty()) {
      return fallback;
    }
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static Path downloadPackageWithAggregateProgress(
      RuntimePackageSpec spec,
      Path archivePath,
      DownloadSession session,
      ProgressListener listener,
      long completedBeforePackage,
      long totalBytes)
      throws IOException {
    downloadRuntimePackage(
        spec,
        archivePath,
        session,
        (statusText, downloadedBytes, packageTotalBytes) -> {
          long knownPackageBytes =
              packageTotalBytes > 0 ? packageTotalBytes : Math.max(0L, spec.sizeBytes);
          long boundedDownloaded =
              knownPackageBytes > 0
                  ? Math.min(Math.max(0L, downloadedBytes), knownPackageBytes)
                  : Math.max(0L, downloadedBytes);
          notifyProgress(
              listener,
              statusText,
              completedBeforePackage + boundedDownloaded,
              totalBytes > 0 ? totalBytes : completedBeforePackage + knownPackageBytes);
        });
    return archivePath;
  }

  private static void installTensorRtKataGoArchive(
      Path archivePath,
      Path targetEngineDir,
      Path humanSlCompanionSource,
      DownloadSession session,
      TensorRtRepairContext context)
      throws IOException {
    Path parent = targetEngineDir.getParent();
    Files.createDirectories(parent);
    String suffix = Long.toHexString(System.nanoTime());
    Path stagingDir =
        parent.resolve(targetEngineDir.getFileName().toString() + ".installing-" + suffix);
    Path backupDir = parent.resolve(targetEngineDir.getFileName().toString() + ".backup-" + suffix);
    try {
      Files.createDirectories(stagingDir);
      observeTensorRtStage(
          MaintenanceObservation.STAGE_EXTRACT,
          () -> extractKatagoEnginePackage(archivePath, stagingDir));
      session.throwIfCancelled();
      requirePinnedTensorRtEngineExecutable(stagingDir.resolve("katago.exe"));
      long installStarted = System.nanoTime();
      try {
        Files.write(
            stagingDir.resolve(ENGINE_BACKEND_MARKER_NAME),
            (NVIDIA_TRT_BACKEND + "\n").getBytes(StandardCharsets.UTF_8));
        String engineManifest = tensorRtEngineManifestText();
        if (humanSlCompanionSource != null) {
          requirePinnedTensorRtCompanionSource(humanSlCompanionSource);
          Path companionTarget = stagingDir.resolve(HUMAN_SL_CUDA_COMPANION_NAME);
          Files.copy(humanSlCompanionSource, companionTarget, StandardCopyOption.REPLACE_EXISTING);
          if (!isPinnedHumanSlCudaExecutable(companionTarget)) {
            throw new IOException("HumanSL companion changed while it was being installed.");
          }
          engineManifest +=
              "HumanSL companion: "
                  + HUMAN_SL_CUDA_COMPANION_NAME
                  + "\nHumanSL companion SHA-256: "
                  + expectedHumanSlCompanionSha256()
                  + "\n";
        }
        Files.writeString(
            stagingDir.resolve(TENSORRT_ENGINE_MANIFEST_NAME),
            engineManifest,
            StandardCharsets.UTF_8);
        if (!Files.isRegularFile(stagingDir.resolve("katago.exe"))) {
          throw new IOException("KataGo TensorRT package did not contain katago.exe");
        }
        session.throwIfCancelled();
        revalidateDirectedTensorRtTargetAtMutationBoundary(context);
        replaceTensorRtEngineFiles(stagingDir, targetEngineDir, backupDir);
        recordTensorRt(
            MaintenanceObservation.STAGE_INSTALL,
            MaintenanceObservation.OUTCOME_SUCCESS,
            MaintenanceObservation.elapsedMillis(installStarted),
            null);
      } catch (IOException e) {
        recordTensorRtFailure(
            MaintenanceObservation.STAGE_INSTALL,
            MaintenanceObservation.elapsedMillis(installStarted),
            e);
        throw e;
      }
      deleteTensorRtLeftover(stagingDir);
    } catch (IOException e) {
      deleteRecursively(stagingDir);
      throw e;
    }
  }

  /**
   * Replaces only the files the staged package brings. Everything else in the engine folder stays
   * where it is: the NVIDIA runtime beside the engine, and configs and weights the user keeps
   * there. The replaced files wait in {@code backupDir} until every new file is in place, so a
   * failure puts them back. The engine manifest leaves first and arrives last, so an
   * interrupted replacement is not taken for a current engine. A link the user put in place of a
   * file is moved and put back as a link: a relative one leads nowhere from {@code backupDir}.
   */
  private static void replaceTensorRtEngineFiles(
      Path stagingDir, Path targetEngineDir, Path backupDir) throws IOException {
    List<String> names = new ArrayList<String>();
    try (Stream<Path> staged = Files.list(stagingDir)) {
      staged.forEach(file -> names.add(file.getFileName().toString()));
    }
    names.remove(TENSORRT_ENGINE_MANIFEST_NAME);
    names.add(0, TENSORRT_ENGINE_MANIFEST_NAME);
    Files.createDirectories(targetEngineDir);
    List<String> replaced = new ArrayList<String>();
    for (String name : names) {
      if (Files.exists(targetEngineDir.resolve(name), LinkOption.NOFOLLOW_LINKS)) {
        replaced.add(name);
      }
    }
    try {
      Files.createDirectories(backupDir);
      for (String name : replaced) {
        moveTensorRtFile(targetEngineDir.resolve(name), backupDir.resolve(name));
      }
      for (int index = names.size() - 1; index >= 0; index--) {
        String name = names.get(index);
        moveTensorRtFile(stagingDir.resolve(name), targetEngineDir.resolve(name));
      }
    } catch (IOException | RuntimeException e) {
      for (int index = names.size() - 1; index >= 0; index--) {
        String name = names.get(index);
        Path target = targetEngineDir.resolve(name);
        if (replaced.contains(name)) {
          restoreTensorRtFile(backupDir.resolve(name), target, e);
        } else {
          deleteTensorRtLeftover(target);
        }
      }
      // A file that could not be moved back keeps its backup.
      deleteTensorRtLeftover(backupDir);
      throw e;
    }
    // Windows keeps the old executable of a running engine; the new engine is installed anyway.
    for (String name : replaced) {
      deleteTensorRtLeftover(backupDir.resolve(name));
    }
    deleteTensorRtLeftover(backupDir);
  }

  /** Deletes a file or an empty directory, or leaves it when it is in use or not empty. */
  private static void deleteTensorRtLeftover(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException ignored) {
    }
  }

  private static void revalidateDirectedTensorRtTargetAtMutationBoundary(
      TensorRtRepairContext context) throws IOException {
    if (context == null) {
      return;
    }
    TensorRtBeforeTargetMutation action = tensorRtBeforeTargetMutationForTests;
    if (action != null) {
      action.run();
    }
    requireValidDirectedTensorRtTarget(context);
  }

  private static void moveTensorRtFile(Path source, Path target) throws IOException {
    TensorRtFileMove override = tensorRtFileMoveForTests;
    if (override != null) {
      override.move(source, target);
      return;
    }
    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
  }

  private static void restoreTensorRtFile(Path backup, Path target, Exception installFailure) {
    if (!Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
      return; // The failure came before this file was moved away.
    }
    try {
      moveTensorRtFile(backup, target);
      return;
    } catch (IOException restoreFailure) {
      installFailure.addSuppressed(restoreFailure);
      if (!Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
        return;
      }
    }
    try {
      TensorRtFileCopy override = tensorRtFileCopyForTests;
      if (override != null) {
        override.copy(backup, target);
      } else {
        Files.copy(
            backup,
            target,
            StandardCopyOption.REPLACE_EXISTING,
            LinkOption.NOFOLLOW_LINKS);
      }
    } catch (IOException fallbackFailure) {
      installFailure.addSuppressed(fallbackFailure);
    }
  }

  private static Path extractVerifiedCompanionExecutable(
      Path archivePath, Path cacheDir, DownloadSession session) throws IOException {
    Path extractDir = cacheDir.resolve("companion-extract-" + Long.toHexString(System.nanoTime()));
    Path staged =
        cacheDir.resolve("companion-verified-" + Long.toHexString(System.nanoTime()) + ".exe");
    try {
      Files.createDirectories(extractDir);
      extractKatagoEnginePackage(archivePath, extractDir);
      session.throwIfCancelled();
      Path extracted = extractDir.resolve("katago.exe");
      if (!isPinnedHumanSlCudaExecutable(extracted)) {
        throw new IOException(
            "HumanSL companion executable SHA-256 did not match the trusted catalog digest.");
      }
      Files.copy(extracted, staged, StandardCopyOption.REPLACE_EXISTING);
      if (!isPinnedHumanSlCudaExecutable(staged)) {
        throw new IOException("HumanSL companion changed while it was being prepared.");
      }
      return staged;
    } catch (IOException e) {
      Files.deleteIfExists(staged);
      throw e;
    } finally {
      deleteRecursively(extractDir);
    }
  }

  private static void installVerifiedCompanionExecutable(
      Path tensorRtEnginePath, Path companionSource, TensorRtRepairContext context)
      throws IOException {
    if (tensorRtEnginePath == null || tensorRtEnginePath.getParent() == null) {
      throw new IOException("TensorRT engine directory is unavailable.");
    }
    if (!isPinnedHumanSlCudaExecutable(companionSource)) {
      throw new IOException(
          "HumanSL companion executable SHA-256 did not match the trusted catalog digest.");
    }
    Path engineDir = tensorRtEnginePath.toAbsolutePath().normalize().getParent();
    requirePinnedTensorRtEngineExecutable(tensorRtEnginePath);
    revalidateDirectedTensorRtTargetAtMutationBoundary(context);
    Files.createDirectories(engineDir);
    Path stagedCompanion = Files.createTempFile(engineDir, ".katago-human-sl-cuda-", ".exe.tmp");
    Path stagedManifest = Files.createTempFile(engineDir, ".katago-engine-manifest-", ".txt.tmp");
    try {
      Files.copy(companionSource, stagedCompanion, StandardCopyOption.REPLACE_EXISTING);
      if (!isPinnedHumanSlCudaExecutable(stagedCompanion)) {
        throw new IOException("HumanSL companion changed while it was being repaired.");
      }
      Files.writeString(
          stagedManifest,
          tensorRtEngineManifestText()
              + "HumanSL companion: "
              + HUMAN_SL_CUDA_COMPANION_NAME
              + "\nHumanSL companion SHA-256: "
              + expectedHumanSlCompanionSha256()
              + "\n",
          StandardCharsets.UTF_8,
          StandardOpenOption.TRUNCATE_EXISTING,
          StandardOpenOption.WRITE);
      moveRuntimePackageIntoCache(stagedCompanion, engineDir.resolve(HUMAN_SL_CUDA_COMPANION_NAME));
      moveRuntimePackageIntoCache(stagedManifest, engineDir.resolve(TENSORRT_ENGINE_MANIFEST_NAME));
    } finally {
      Files.deleteIfExists(stagedCompanion);
      Files.deleteIfExists(stagedManifest);
    }
  }

  private static boolean hasRuntimeFixtureOverride() {
    return !System.getProperty(TENSORRT_RUNTIME_FIXTURE_URL_PROPERTY, "").trim().isEmpty();
  }

  private static boolean hasCompanionFixtureOverride() {
    return !System.getProperty(TENSORRT_COMPANION_URL_PROPERTY, "").trim().isEmpty();
  }

  private static boolean shouldDownloadTrustedCompanionArchive() {
    return hasCompanionFixtureOverride()
        || !Boolean.getBoolean(TENSORRT_SKIP_RUNTIME_FOR_TESTS_PROPERTY);
  }

  private static long runtimeFixtureSizeBytes() {
    return resolveLongProperty(TENSORRT_RUNTIME_FIXTURE_SIZE_PROPERTY, 0L);
  }

  private static RuntimePackageSpec runtimeFixturePackage() {
    return new RuntimePackageSpec(
        "NVIDIA runtime fixture",
        CUDA_12_8_NVRTC_VERSION,
        System.getProperty(TENSORRT_RUNTIME_FIXTURE_URL_PROPERTY, ""),
        System.getProperty(TENSORRT_RUNTIME_FIXTURE_SHA256_PROPERTY, ""),
        runtimeFixtureSizeBytes(),
        "runtime-fixture");
  }

  private static void writePinnedCuda12_8NvrtcRuntimeManifest(Path runtimeDir) throws IOException {
    Files.createDirectories(runtimeDir);
    Files.writeString(
        runtimeDir.resolve(NVIDIA_RUNTIME_MANIFEST_NAME),
        "CUDA NVRTC: "
            + CUDA_12_8_NVRTC_VERSION
            + "\nfixture\nSHA-256: "
            + CUDA_12_8_NVRTC_SHA256
            + "\n",
        StandardCharsets.UTF_8);
  }

  private static void repairTensorRtHumanSlCompanion(
      Path tensorRtEnginePath, Path humanSlCompanionSource) throws IOException {
    if (tensorRtEnginePath == null || tensorRtEnginePath.getParent() == null) {
      throw new IOException("TensorRT engine directory is unavailable.");
    }
    requirePinnedTensorRtCompanionSource(humanSlCompanionSource);
    Path engineDir = tensorRtEnginePath.toAbsolutePath().normalize().getParent();
    requirePinnedTensorRtEngineExecutable(tensorRtEnginePath);
    Files.createDirectories(engineDir);
    Path stagedCompanion = Files.createTempFile(engineDir, ".katago-human-sl-cuda-", ".exe.tmp");
    Path stagedManifest = Files.createTempFile(engineDir, ".katago-engine-manifest-", ".txt.tmp");
    try {
      Files.copy(humanSlCompanionSource, stagedCompanion, StandardCopyOption.REPLACE_EXISTING);
      if (!isPinnedHumanSlCudaExecutable(stagedCompanion)) {
        throw new IOException("HumanSL companion changed while it was being repaired.");
      }
      Files.writeString(
          stagedManifest,
          tensorRtEngineManifestText()
              + "HumanSL companion: "
              + HUMAN_SL_CUDA_COMPANION_NAME
              + "\nHumanSL companion SHA-256: "
              + expectedHumanSlCompanionSha256()
              + "\n",
          StandardCharsets.UTF_8,
          StandardOpenOption.TRUNCATE_EXISTING,
          StandardOpenOption.WRITE);
      moveRuntimePackageIntoCache(stagedCompanion, engineDir.resolve(HUMAN_SL_CUDA_COMPANION_NAME));
      moveRuntimePackageIntoCache(stagedManifest, engineDir.resolve(TENSORRT_ENGINE_MANIFEST_NAME));
    } finally {
      Files.deleteIfExists(stagedCompanion);
      Files.deleteIfExists(stagedManifest);
    }
  }

  private static void requirePinnedTensorRtCompanionSource(Path companionSource)
      throws IOException {
    String backend = resolveNvidiaBackend(companionSource);
    if (!(NVIDIA_BACKEND.equalsIgnoreCase(backend)
            || NVIDIA50_CUDA_BACKEND.equalsIgnoreCase(backend))
        || !isPinnedHumanSlCudaExecutable(companionSource)) {
      throw new IOException(
          "TensorRT HumanSL companion must be the pinned CUDA 12.8/cuDNN 9 KataGo executable.");
    }
  }

  private static void extractKatagoEnginePackage(Path archivePath, Path targetDir)
      throws IOException {
    try (ZipInputStream zipInputStream = new ZipInputStream(Files.newInputStream(archivePath))) {
      ZipEntry entry;
      while ((entry = zipInputStream.getNextEntry()) != null) {
        if (entry.isDirectory()) {
          continue;
        }
        String fileName = Paths.get(entry.getName().replace('\\', '/')).getFileName().toString();
        String lower = fileName.toLowerCase(Locale.ROOT);
        if ("katago.exe".equals(lower) || "cacert.pem".equals(lower) || lower.endsWith(".dll")) {
          copyZipEntry(zipInputStream, targetDir.resolve(fileName));
        }
      }
    }
  }

  private static boolean isCurrentTensorRtEngineBinary(Path enginePath) {
    return isCurrentTensorRtEngineBinary(enginePath, () -> false);
  }

  private static boolean isCurrentTensorRtEngineBinary(
      Path enginePath, BooleanSupplier cancelled) {
    return hasVerifiedEngineProvenance(enginePath, TENSORRT_KATAGO_ASSET_INFO, cancelled);
  }

  private static void requirePinnedTensorRtEngineExecutable(Path enginePath) throws IOException {
    if (enginePath == null
        || !Files.isRegularFile(enginePath)
        || !expectedKatagoExecutableSha256(TENSORRT_KATAGO_ASSET_INFO)
            .equalsIgnoreCase(sha256(enginePath))) {
      throw new IOException(
          "KataGo TensorRT executable SHA-256 did not match the trusted catalog digest.");
    }
  }

  private static boolean hasVerifiedStaticZlibProvenance(Path enginePath, String backend) {
    return hasVerifiedStaticZlibProvenance(enginePath, backend, () -> false);
  }

  private static boolean hasVerifiedStaticZlibProvenance(
      Path enginePath, String backend, BooleanSupplier cancelled) {
    throwIfRuntimeInspectionCancelled(cancelled);
    if (NVIDIA50_CUDA_BACKEND.equalsIgnoreCase(backend)
        && isVerifiedPackagedHumanSlCompanion(enginePath, cancelled)) {
      return true;
    }
    KataGoAssetCatalog.Asset asset =
        usesCuda13_2Runtime(enginePath, backend)
            ? KATAGO_ASSETS.assets().get("windows-nvidia-cuda13")
            : assetForNvidiaBackend(backend);
    if (!isProjectStaticZlibAsset(asset)
        || enginePath == null
        || enginePath.getParent() == null
        || !Files.isRegularFile(enginePath)) return false;
    try {
      return KataGoEngineManifest.describesProjectStaticZlibBuild(
          KataGoEngineManifest.readStrict(
              enginePath.getParent().resolve(TENSORRT_ENGINE_MANIFEST_NAME)),
          asset,
          sha256(enginePath, cancelled));
    } catch (IOException e) {
      return false;
    }
  }

  private static boolean isProjectStaticZlibAsset(KataGoAssetCatalog.Asset asset) {
    return asset != null
        && "project-source-build".equals(asset.origin())
        && "static".equals(asset.zlibLinkage());
  }

  /**
   * The packaged HumanSL companion has no manifest of its own. It is trusted only when the verified
   * TensorRT engine beside it lists the companion in its strict engine manifest.
   */
  private static boolean isVerifiedPackagedHumanSlCompanion(Path companionPath) {
    return isVerifiedPackagedHumanSlCompanion(companionPath, () -> false);
  }

  private static boolean isVerifiedPackagedHumanSlCompanion(
      Path companionPath, BooleanSupplier cancelled) {
    throwIfRuntimeInspectionCancelled(cancelled);
    if (companionPath == null
        || companionPath.getFileName() == null
        || !HUMAN_SL_CUDA_COMPANION_NAME.equalsIgnoreCase(companionPath.getFileName().toString())
        || !isProjectStaticZlibAsset(NVIDIA_CUDA_ASSET)) {
      return false;
    }
    Path engineDir = companionPath.toAbsolutePath().normalize().getParent();
    if (engineDir == null
        || !isCurrentTensorRtEngineBinary(engineDir.resolve("katago.exe"), cancelled)) {
      return false;
    }
    try {
      Map<String, String> manifest =
          KataGoEngineManifest.readStrict(engineDir.resolve(TENSORRT_ENGINE_MANIFEST_NAME));
      // TensorRT provenance validates the companion entry only when present; require it here. The
      // previous pin's companion, which an app-only update keeps, is the same static zlib build.
      if (manifest == null
          || !HUMAN_SL_CUDA_COMPANION_NAME.equals(manifest.get("HumanSL companion"))
          || !Files.isRegularFile(companionPath)) {
        return false;
      }
      String pinned = acceptedHumanSlCompanionSha256(sha256(companionPath, cancelled), true);
      return pinned != null && pinned.equals(manifest.get("HumanSL companion SHA-256"));
    } catch (IOException e) {
      return false;
    }
  }

  private static KataGoAssetCatalog.Asset assetForNvidiaBackend(String backend) {
    if (NVIDIA_BACKEND.equalsIgnoreCase(backend)) {
      return KATAGO_ASSETS.asset("windows-nvidia");
    }
    if (NVIDIA_TRT_BACKEND.equalsIgnoreCase(backend)) {
      return TENSORRT_KATAGO_ASSET_INFO;
    }
    return null;
  }

  private static boolean hasVerifiedEngineProvenance(
      Path enginePath, KataGoAssetCatalog.Asset asset, BooleanSupplier cancelled) {
    throwIfRuntimeInspectionCancelled(cancelled);
    if (enginePath == null || enginePath.getParent() == null || !Files.isRegularFile(enginePath)) {
      return false;
    }
    Path manifestPath = enginePath.getParent().resolve(TENSORRT_ENGINE_MANIFEST_NAME);
    if (!Files.isRegularFile(manifestPath)) {
      return false;
    }
    try {
      Map<String, String> manifest = KataGoEngineManifest.readStrict(manifestPath);
      String expectedExecutableSha256 = expectedKatagoExecutableSha256(asset);
      return manifest != null
          && "2".equals(manifest.get("Manifest schema"))
          && KATAGO_ASSETS.katagoReleaseTag().equals(manifest.get("KataGo release"))
          && asset.id().equals(manifest.get("Asset ID"))
          && asset.assetName().equals(manifest.get("Asset"))
          && asset.sha256().equals(manifest.get("Asset SHA-256"))
          && expectedExecutableSha256.equals(manifest.get("Executable SHA-256"))
          && asset.backend().equals(manifest.get("Backend"))
          && asset.origin().equals(manifest.get("Origin"))
          && asset.sourceCommit().equals(manifest.get("Source commit"))
          && hasValidSourceRepositoryManifest(manifest, asset)
          && asset.zlibLinkage().equals(manifest.get("Zlib linkage"))
          && hasWellFormedCompanionEntry(manifest)
          && expectedExecutableSha256.equalsIgnoreCase(sha256(enginePath, cancelled));
    } catch (IOException e) {
      return false;
    }
  }

  private static boolean hasValidSourceRepositoryManifest(
      Map<String, String> manifest, KataGoAssetCatalog.Asset asset) {
    if (asset.sourceRepository().equals("https://github.com/22nsuk/KataGo")) {
      return asset.sourceRepository().equals(manifest.get("Source repository"))
          && asset.releaseRepository().equals(manifest.get("Engine release repository"))
          && asset.releaseTag().equals(manifest.get("Engine release tag"));
    }
    return !manifest.containsKey("Source repository")
        && !manifest.containsKey("Engine release repository")
        && !manifest.containsKey("Engine release tag");
  }

  /**
   * The engine's own manifest may list the companion beside it. Only the form of that entry matters
   * to the engine: whether the companion is a pinned one is decided where the companion is checked,
   * so an outdated companion does not make a current engine outdated.
   */
  private static boolean hasWellFormedCompanionEntry(Map<String, String> manifest) {
    String companion = manifest.get("HumanSL companion");
    String recorded = manifest.get("HumanSL companion SHA-256");
    return companion == null
        || (HUMAN_SL_CUDA_COMPANION_NAME.equals(companion)
            && recorded != null
            && recorded.matches("[0-9a-f]{64}"));
  }

  static String tensorRtEngineManifestText() {
    return KATAGO_ASSETS
        .engineManifestText(TENSORRT_KATAGO_ASSET_INFO)
        .replace(
            "Executable SHA-256: " + TENSORRT_KATAGO_ASSET_INFO.executableSha256(),
            "Executable SHA-256: " + expectedKatagoExecutableSha256(TENSORRT_KATAGO_ASSET_INFO));
  }

  /** Deletes a file, a symbolic link (not its target) or a folder with everything in it. */
  static void deleteRecursively(Path path) throws IOException {
    if (path == null || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try (Stream<Path> stream = Files.walk(path)) {
      List<Path> paths = new ArrayList<Path>();
      stream.forEach(paths::add);
      paths.sort(Comparator.reverseOrder());
      for (Path candidate : paths) {
        Files.deleteIfExists(candidate);
      }
    }
  }

  private static List<RuntimePackageSpec> resolveRequiredRuntimePackages() throws IOException {
    List<RuntimePackageSpec> packages = new ArrayList<RuntimePackageSpec>();
    JSONObject cudaManifest = new JSONObject(httpGet(CUDA_MANIFEST_URL));
    JSONObject cudnnManifest = new JSONObject(httpGet(CUDNN_MANIFEST_URL));
    packages.add(
        readPackageSpec(
            cudaManifest, CUDA_MANIFEST_URL, "cuda_cudart", "windows-x86_64", "CUDA Runtime"));
    packages.add(
        readPackageSpec(
            cudaManifest, CUDA_MANIFEST_URL, "libcublas", "windows-x86_64", "CUDA cuBLAS"));
    packages.add(
        readPackageSpec(
            cudaManifest, CUDA_MANIFEST_URL, "libnvjitlink", "windows-x86_64", "CUDA nvJitLink"));
    packages.add(
        readNestedPackageSpec(
            cudnnManifest,
            CUDNN_MANIFEST_URL,
            "cudnn",
            "windows-x86_64",
            "cuda12",
            "NVIDIA cuDNN"));
    return packages;
  }

  private static String chooseTensorRtNvidiaDownloadHost(
      DownloadSession session, ProgressListener listener, long totalBytes) throws IOException {
    if (Boolean.getBoolean(TENSORRT_SKIP_RUNTIME_FOR_TESTS_PROPERTY)) {
      return NVIDIA_DOWNLOAD_HOST_COM;
    }
    notifyProgress(
        listener,
        resource("AutoSetup.tensorRtTestingMirrors", "Testing NVIDIA download mirrors..."),
        0L,
        totalBytes);
    session.throwIfCancelled();
    NvidiaMirrorProbeResult cnResult =
        probeNvidiaDownloadMirror(NVIDIA_DOWNLOAD_HOST_CN, TENSORRT_RUNTIME_URL, session);
    session.throwIfCancelled();
    NvidiaMirrorProbeResult comResult =
        probeNvidiaDownloadMirror(NVIDIA_DOWNLOAD_HOST_COM, TENSORRT_RUNTIME_URL, session);
    session.throwIfCancelled();
    return selectNvidiaDownloadHostFromProbes(cnResult, comResult);
  }

  private static NvidiaMirrorProbeResult probeNvidiaDownloadMirror(
      String host, String url, DownloadSession session) throws IOException {
    String probeUrl = mirrorNvidiaDownloadUrl(url, host);
    HttpURLConnection conn = null;
    long startedAt = System.nanoTime();
    long bytesRead = 0L;
    try {
      conn = (HttpURLConnection) NetworkProxy.openConnection(URI.create(probeUrl).toURL());
      session.attach(conn);
      session.throwIfCancelled();
      conn.setInstanceFollowRedirects(true);
      conn.setRequestMethod("GET");
      conn.setConnectTimeout(TENSORRT_MIRROR_PROBE_CONNECT_TIMEOUT_MILLIS);
      conn.setReadTimeout(TENSORRT_MIRROR_PROBE_READ_TIMEOUT_MILLIS);
      conn.setRequestProperty("User-Agent", USER_AGENT);
      conn.setRequestProperty("Range", "bytes=0-" + (TENSORRT_MIRROR_PROBE_BYTES - 1));
      int responseCode = conn.getResponseCode();
      if (responseCode < 200 || responseCode >= 400) {
        return failedNvidiaMirrorProbeResult(host, startedAt, "HTTP " + responseCode);
      }
      byte[] buffer = new byte[8192];
      try (InputStream input = conn.getInputStream()) {
        int read;
        while (bytesRead < TENSORRT_MIRROR_PROBE_BYTES && (read = input.read(buffer)) >= 0) {
          session.throwIfCancelled();
          int accepted = (int) Math.min(read, (long) TENSORRT_MIRROR_PROBE_BYTES - bytesRead);
          bytesRead += accepted;
          if (elapsedMillisSince(startedAt) >= TENSORRT_MIRROR_PROBE_MAX_MILLIS) {
            break;
          }
        }
      }
      return new NvidiaMirrorProbeResult(host, bytesRead, elapsedMillisSince(startedAt), null);
    } catch (IOException e) {
      if (session.isCancelled() || e instanceof DownloadCancelledException) {
        throw e;
      }
      if (bytesRead > 0L) {
        return new NvidiaMirrorProbeResult(host, bytesRead, elapsedMillisSince(startedAt), null);
      }
      return failedNvidiaMirrorProbeResult(host, startedAt, e.getClass().getSimpleName());
    } finally {
      if (conn != null) {
        conn.disconnect();
      }
      session.clear();
    }
  }

  private static NvidiaMirrorProbeResult failedNvidiaMirrorProbeResult(
      String host, long startedAt, String errorMessage) {
    return new NvidiaMirrorProbeResult(host, 0L, elapsedMillisSince(startedAt), errorMessage);
  }

  private static long elapsedMillisSince(long startedAtNanos) {
    return Math.max(1L, (System.nanoTime() - startedAtNanos) / 1_000_000L);
  }

  static String selectNvidiaDownloadHostFromProbes(
      NvidiaMirrorProbeResult cnResult, NvidiaMirrorProbeResult comResult) {
    boolean cnUsable = cnResult != null && cnResult.isUsable();
    boolean comUsable = comResult != null && comResult.isUsable();
    if (cnUsable && comUsable) {
      long cnWeightedSpeed = cnResult.bytesRead * comResult.elapsedMillis;
      long comWeightedSpeed = comResult.bytesRead * cnResult.elapsedMillis;
      return cnWeightedSpeed >= comWeightedSpeed
          ? NVIDIA_DOWNLOAD_HOST_CN
          : NVIDIA_DOWNLOAD_HOST_COM;
    }
    if (cnUsable) {
      return NVIDIA_DOWNLOAD_HOST_CN;
    }
    if (comUsable) {
      return NVIDIA_DOWNLOAD_HOST_COM;
    }
    return NVIDIA_DOWNLOAD_HOST_COM;
  }

  static String mirrorNvidiaDownloadUrl(String url, String host) {
    if (Utils.isBlank(url) || Utils.isBlank(host)) {
      return url;
    }
    URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException e) {
      return url;
    }
    String currentHost = uri.getHost();
    if (!NVIDIA_DOWNLOAD_HOST_COM.equalsIgnoreCase(currentHost)
        && !NVIDIA_DOWNLOAD_HOST_CN.equalsIgnoreCase(currentHost)) {
      return url;
    }
    try {
      return new URI(
              uri.getScheme(),
              uri.getUserInfo(),
              host,
              uri.getPort(),
              uri.getPath(),
              uri.getQuery(),
              uri.getFragment())
          .toString();
    } catch (Exception e) {
      return url;
    }
  }

  private static List<RuntimePackageSpec> resolveTensorRtRuntimePackages(String nvidiaDownloadHost)
      throws IOException {
    if (Boolean.getBoolean(TENSORRT_SKIP_RUNTIME_FOR_TESTS_PROPERTY)) {
      return new ArrayList<RuntimePackageSpec>();
    }
    String cudaManifestUrl = mirrorNvidiaDownloadUrl(CUDA_12_8_MANIFEST_URL, nvidiaDownloadHost);
    String cudnnManifestUrl = mirrorNvidiaDownloadUrl(CUDNN_9_MANIFEST_URL, nvidiaDownloadHost);
    return resolveTensorRtRuntimePackages(
        nvidiaDownloadHost,
        new JSONObject(httpGet(cudaManifestUrl)),
        new JSONObject(httpGet(cudnnManifestUrl)));
  }

  private static List<RuntimePackageSpec> resolveTensorRtRuntimePackages(
      String nvidiaDownloadHost, JSONObject cudaManifest, JSONObject cudnnManifest)
      throws IOException {
    String cudaManifestUrl = mirrorNvidiaDownloadUrl(CUDA_12_8_MANIFEST_URL, nvidiaDownloadHost);
    String cudnnManifestUrl = mirrorNvidiaDownloadUrl(CUDNN_9_MANIFEST_URL, nvidiaDownloadHost);
    List<RuntimePackageSpec> packages = new ArrayList<RuntimePackageSpec>();
    packages.add(
        readPackageSpec(
            cudaManifest, cudaManifestUrl, "cuda_cudart", "windows-x86_64", "CUDA Runtime"));
    packages.add(
        readPackageSpec(
            cudaManifest, cudaManifestUrl, "libcublas", "windows-x86_64", "CUDA cuBLAS"));
    packages.add(
        readPackageSpec(
            cudaManifest, cudaManifestUrl, "libnvjitlink", "windows-x86_64", "CUDA nvJitLink"));
    packages.add(
        readPackageSpec(
            cudaManifest, cudaManifestUrl, "cuda_nvrtc", "windows-x86_64", "CUDA NVRTC"));
    packages.add(
        readNestedPackageSpec(
            cudnnManifest, cudnnManifestUrl, "cudnn", "windows-x86_64", "cuda12", "NVIDIA cuDNN"));
    for (RuntimePackageSpec spec : packages) {
      NvidiaRuntimePins.require(spec.key, spec.version, spec.sha256);
    }
    packages.add(
        new RuntimePackageSpec(
            "NVIDIA TensorRT",
            "10.9.0.34",
            mirrorNvidiaDownloadUrl(TENSORRT_RUNTIME_URL, nvidiaDownloadHost),
            TENSORRT_RUNTIME_SHA256,
            TENSORRT_RUNTIME_SIZE_BYTES,
            "tensorrt"));
    return packages;
  }

  private static RuntimePackageSpec readPackageSpec(
      JSONObject manifest, String manifestUrl, String key, String platformKey, String displayName)
      throws IOException {
    JSONObject packageJson = manifest.optJSONObject(key);
    if (packageJson == null) {
      throw new IOException("Missing NVIDIA package metadata: " + key);
    }
    JSONObject platformJson = packageJson.optJSONObject(platformKey);
    if (platformJson == null) {
      throw new IOException("Missing NVIDIA platform metadata: " + key + " " + platformKey);
    }
    String relativePath = platformJson.optString("relative_path", "").trim();
    String sha256 = platformJson.optString("sha256", "").trim();
    long sizeBytes = parseLongSafely(platformJson.optString("size", "0"));
    String version = packageJson.optString("version", "").trim();
    if (relativePath.isEmpty() || sha256.isEmpty()) {
      throw new IOException("Incomplete NVIDIA metadata: " + key);
    }
    String url =
        relativePath.startsWith("http")
            ? relativePath
            : resolveRelativeDownloadUrl(manifestUrl, relativePath);
    return new RuntimePackageSpec(displayName, version, url, sha256, sizeBytes, key);
  }

  private static RuntimePackageSpec readNestedPackageSpec(
      JSONObject manifest,
      String manifestUrl,
      String key,
      String platformKey,
      String nestedPlatformKey,
      String displayName)
      throws IOException {
    JSONObject packageJson = manifest.optJSONObject(key);
    if (packageJson == null) {
      throw new IOException("Missing NVIDIA package metadata: " + key);
    }
    JSONObject platformJson = packageJson.optJSONObject(platformKey);
    if (platformJson == null) {
      throw new IOException("Missing NVIDIA platform metadata: " + key + " " + platformKey);
    }
    JSONObject nestedJson = platformJson.optJSONObject(nestedPlatformKey);
    if (nestedJson == null) {
      throw new IOException(
          "Missing NVIDIA platform metadata: " + key + " " + platformKey + "/" + nestedPlatformKey);
    }
    String relativePath = nestedJson.optString("relative_path", "").trim();
    String sha256 = nestedJson.optString("sha256", "").trim();
    long sizeBytes = parseLongSafely(nestedJson.optString("size", "0"));
    String version = packageJson.optString("version", "").trim();
    if (relativePath.isEmpty() || sha256.isEmpty()) {
      throw new IOException("Incomplete NVIDIA metadata: " + key);
    }
    String url =
        relativePath.startsWith("http")
            ? relativePath
            : resolveRelativeDownloadUrl(manifestUrl, relativePath);
    return new RuntimePackageSpec(displayName, version, url, sha256, sizeBytes, key);
  }

  private static String resolveRelativeDownloadUrl(String manifestUrl, String relativePath) {
    int lastSlash = manifestUrl.lastIndexOf('/');
    if (lastSlash < 0) {
      return relativePath;
    }
    return manifestUrl.substring(0, lastSlash + 1) + relativePath;
  }

  private static void downloadRuntimePackage(
      RuntimePackageSpec spec, Path archivePath, DownloadSession session, ProgressListener listener)
      throws IOException {
    if (!isValidSha256(spec.sha256)) {
      CorruptRuntimePackageDownloadException error =
          new CorruptRuntimePackageDownloadException(
              "Missing or invalid trusted SHA-256 for " + spec.displayName);
      recordTensorRtFailure(MaintenanceObservation.STAGE_VERIFY, 0L, error);
      throw error;
    }
    if (isRuntimePackageFileValid(spec, archivePath)) {
      notifyRuntimePackageComplete(spec, listener);
      recordTensorRt(
          MaintenanceObservation.STAGE_VERIFY, MaintenanceObservation.OUTCOME_SUCCESS, 0L, null);
      return;
    }

    Files.createDirectories(archivePath.getParent());
    Path tempPath = archivePath.resolveSibling(archivePath.getFileName().toString() + ".part");
    if (promoteCompletedRuntimePackagePartial(spec, tempPath, archivePath, listener)) {
      recordTensorRt(
          MaintenanceObservation.STAGE_VERIFY, MaintenanceObservation.OUTCOME_SUCCESS, 0L, null);
      return;
    }

    long resumeBytes = runtimePackagePartialSize(spec, tempPath);
    boolean retriedWithoutRange = false;

    while (true) {
      URLConnection conn = null;
      HttpURLConnection httpConn = null;
      boolean downloadCompleted = false;
      boolean verifyFailureRecorded = false;
      String currentStage = MaintenanceObservation.STAGE_DOWNLOAD;
      long downloadStarted = System.nanoTime();
      long stageStarted = downloadStarted;
      try {
        session.throwIfCancelled();
        long existingBytes = resumeBytes;
        boolean appendToPartial = existingBytes > 0;
        conn = NetworkProxy.openConnection(URI.create(spec.url).toURL());
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Accept", "application/octet-stream,*/*");
        if (conn instanceof HttpURLConnection) {
          httpConn = (HttpURLConnection) conn;
          session.attach(httpConn);
          httpConn.setInstanceFollowRedirects(true);
          httpConn.setRequestMethod("GET");
          if (appendToPartial) {
            httpConn.setRequestProperty("Range", "bytes=" + existingBytes + "-");
          }
          int responseCode = httpConn.getResponseCode();
          if (appendToPartial) {
            if (responseCode == HttpURLConnection.HTTP_PARTIAL) {
              // Server accepted the Range request. Keep the existing .part bytes.
            } else if (responseCode == HttpURLConnection.HTTP_OK) {
              Files.deleteIfExists(tempPath);
              existingBytes = 0L;
              appendToPartial = false;
            } else if (responseCode == HTTP_RANGE_NOT_SATISFIABLE) {
              if (promoteCompletedRuntimePackagePartial(spec, tempPath, archivePath, listener)) {
                recordTensorRt(
                    MaintenanceObservation.STAGE_VERIFY,
                    MaintenanceObservation.OUTCOME_SUCCESS,
                    0L,
                    null);
                return;
              }
              Files.deleteIfExists(tempPath);
              if (!retriedWithoutRange) {
                resumeBytes = 0L;
                retriedWithoutRange = true;
                continue;
              }
              throw new IOException("HTTP " + responseCode + " from " + spec.url);
            } else if (responseCode < 200 || responseCode >= 400) {
              throw new IOException("HTTP " + responseCode + " from " + spec.url);
            } else {
              Files.deleteIfExists(tempPath);
              existingBytes = 0L;
              appendToPartial = false;
            }
          } else if (responseCode < 200 || responseCode >= 400) {
            throw new IOException("HTTP " + responseCode + " from " + spec.url);
          }
        } else if (appendToPartial) {
          Files.deleteIfExists(tempPath);
          existingBytes = 0L;
          appendToPartial = false;
        }

        long totalBytes =
            resolveRuntimePackageTotalBytes(
                spec, existingBytes, conn.getContentLengthLong(), appendToPartial);
        String progressText = runtimePackageProgressText(spec, existingBytes);
        if (listener != null && existingBytes > 0) {
          listener.onProgress(progressText, existingBytes, totalBytes);
        }
        StandardOpenOption[] openOptions =
            appendToPartial
                ? new StandardOpenOption[] {StandardOpenOption.CREATE, StandardOpenOption.APPEND}
                : new StandardOpenOption[] {
                  StandardOpenOption.CREATE,
                  StandardOpenOption.TRUNCATE_EXISTING,
                  StandardOpenOption.WRITE
                };
        try (InputStream raw = conn.getInputStream();
            BufferedInputStream input = new BufferedInputStream(raw);
            OutputStream output = Files.newOutputStream(tempPath, openOptions)) {
          byte[] buffer = new byte[256 * 1024];
          long downloaded = existingBytes;
          int read;
          long lastReport = 0L;
          while ((read = input.read(buffer)) >= 0) {
            session.throwIfCancelled();
            output.write(buffer, 0, read);
            downloaded += read;
            long now = System.currentTimeMillis();
            if (listener != null && (now - lastReport > 120 || downloaded == totalBytes)) {
              listener.onProgress(progressText, downloaded, totalBytes);
              lastReport = now;
            }
          }
        }

        recordTensorRt(
            MaintenanceObservation.STAGE_DOWNLOAD,
            MaintenanceObservation.OUTCOME_SUCCESS,
            MaintenanceObservation.elapsedMillis(downloadStarted),
            null);
        downloadCompleted = true;
        currentStage = MaintenanceObservation.STAGE_VERIFY;
        stageStarted = System.nanoTime();
        session.throwIfCancelled();
        try {
          validateRuntimePackageDownload(spec, tempPath);
          recordTensorRt(
              MaintenanceObservation.STAGE_VERIFY,
              MaintenanceObservation.OUTCOME_SUCCESS,
              MaintenanceObservation.elapsedMillis(stageStarted),
              null);
        } catch (IOException e) {
          verifyFailureRecorded = true;
          recordTensorRtFailure(
              MaintenanceObservation.STAGE_VERIFY,
              MaintenanceObservation.elapsedMillis(stageStarted),
              e);
          throw e;
        }
        currentStage = MaintenanceObservation.STAGE_MOVE;
        stageStarted = System.nanoTime();
        moveRuntimePackageIntoCache(tempPath, archivePath);
        notifyRuntimePackageComplete(spec, listener);
        return;
      } catch (IOException e) {
        if (!downloadCompleted) {
          if (session.isCancelled()) {
            recordTensorRt(
                MaintenanceObservation.STAGE_DOWNLOAD,
                MaintenanceObservation.OUTCOME_FAILED,
                MaintenanceObservation.elapsedMillis(downloadStarted),
                MaintenanceObservation.REASON_CANCELLED);
          } else {
            recordTensorRtFailure(
                MaintenanceObservation.STAGE_DOWNLOAD,
                MaintenanceObservation.elapsedMillis(downloadStarted),
                e);
          }
        } else if (!verifyFailureRecorded) {
          if (session.isCancelled()) {
            recordTensorRt(
                currentStage,
                MaintenanceObservation.OUTCOME_FAILED,
                MaintenanceObservation.elapsedMillis(stageStarted),
                MaintenanceObservation.REASON_CANCELLED);
          } else {
            recordTensorRtFailure(
                currentStage, MaintenanceObservation.elapsedMillis(stageStarted), e);
          }
        }
        if (e instanceof CorruptRuntimePackageDownloadException) {
          Files.deleteIfExists(tempPath);
        }
        if (session.isCancelled() && !(e instanceof DownloadCancelledException)) {
          throw new DownloadCancelledException(
              resource("AutoSetup.downloadCancelled", "Download cancelled."));
        }
        throw e;
      } finally {
        if (httpConn != null) {
          httpConn.disconnect();
        }
        session.clear();
      }
    }
  }

  private static boolean isRuntimePackageFileValid(RuntimePackageSpec spec, Path path)
      throws IOException {
    if (!isValidSha256(spec.sha256) || !Files.isRegularFile(path)) {
      return false;
    }
    long size = Files.size(path);
    if (spec.sizeBytes > 0 && size != spec.sizeBytes) {
      return false;
    }
    return spec.sha256.equalsIgnoreCase(sha256(path));
  }

  private static boolean promoteCompletedRuntimePackagePartial(
      RuntimePackageSpec spec, Path tempPath, Path archivePath, ProgressListener listener)
      throws IOException {
    if (!Files.isRegularFile(tempPath)) {
      return false;
    }
    long size = Files.size(tempPath);
    if (size <= 0) {
      Files.deleteIfExists(tempPath);
      return false;
    }
    if (hasRuntimePackageIntegritySpec(spec) && isRuntimePackageFileValid(spec, tempPath)) {
      moveRuntimePackageIntoCache(tempPath, archivePath);
      notifyRuntimePackageComplete(spec, listener);
      return true;
    }
    if (spec.sizeBytes > 0 && size >= spec.sizeBytes) {
      Files.deleteIfExists(tempPath);
    }
    return false;
  }

  private static boolean hasRuntimePackageIntegritySpec(RuntimePackageSpec spec) {
    return isValidSha256(spec.sha256);
  }

  private static boolean isValidSha256(String value) {
    return value != null && value.matches("(?i)[0-9a-f]{64}");
  }

  private static long runtimePackagePartialSize(RuntimePackageSpec spec, Path tempPath)
      throws IOException {
    if (!Files.isRegularFile(tempPath)) {
      return 0L;
    }
    long size = Files.size(tempPath);
    if (size <= 0 || (spec.sizeBytes > 0 && size >= spec.sizeBytes)) {
      Files.deleteIfExists(tempPath);
      return 0L;
    }
    return size;
  }

  private static long resolveRuntimePackageTotalBytes(
      RuntimePackageSpec spec, long existingBytes, long responseBytes, boolean appendToPartial) {
    if (spec.sizeBytes > 0) {
      return spec.sizeBytes;
    }
    if (responseBytes > 0) {
      return appendToPartial ? existingBytes + responseBytes : responseBytes;
    }
    return -1L;
  }

  private static String runtimePackageProgressText(RuntimePackageSpec spec, long existingBytes) {
    if (existingBytes <= 0) {
      return spec.displayName;
    }
    return String.format(resource("AutoSetup.downloadResuming", "%s (resuming)"), spec.displayName);
  }

  private static void validateRuntimePackageDownload(RuntimePackageSpec spec, Path tempPath)
      throws IOException {
    if (!isValidSha256(spec.sha256)) {
      throw new CorruptRuntimePackageDownloadException(
          "Missing or invalid trusted SHA-256 for " + spec.displayName);
    }
    long actualSize = Files.size(tempPath);
    if (spec.sizeBytes > 0) {
      if (actualSize < spec.sizeBytes) {
        throw new IncompleteRuntimePackageDownloadException(
            "Incomplete download for "
                + spec.displayName
                + ": "
                + actualSize
                + " of "
                + spec.sizeBytes
                + " bytes");
      }
      if (actualSize > spec.sizeBytes) {
        throw new CorruptRuntimePackageDownloadException(
            "Size mismatch for " + spec.displayName + ": " + actualSize + " bytes");
      }
    }
    if (!spec.sha256.equalsIgnoreCase(sha256(tempPath))) {
      throw new CorruptRuntimePackageDownloadException("SHA-256 mismatch for " + spec.displayName);
    }
  }

  private static void moveRuntimePackageIntoCache(Path tempPath, Path archivePath)
      throws IOException {
    try {
      Files.move(
          tempPath,
          archivePath,
          StandardCopyOption.REPLACE_EXISTING,
          StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(tempPath, archivePath, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void notifyRuntimePackageComplete(
      RuntimePackageSpec spec, ProgressListener listener) {
    if (listener != null) {
      long totalBytes = Math.max(0L, spec.sizeBytes);
      listener.onProgress(spec.displayName, totalBytes, totalBytes);
    }
  }

  private static void cleanupCompletedTensorRtDownloadArchives(
      Path cacheDir, List<Path> completedArchives) {
    if (cacheDir == null || completedArchives == null || completedArchives.isEmpty()) {
      return;
    }
    Path normalizedCacheDir = cacheDir.toAbsolutePath().normalize();
    for (Path archive : completedArchives) {
      if (archive == null) {
        continue;
      }
      try {
        Path normalizedArchive = archive.toAbsolutePath().normalize();
        if (normalizedArchive.startsWith(normalizedCacheDir) && Files.isRegularFile(archive)) {
          Files.deleteIfExists(archive);
        }
      } catch (IOException e) {
        e.printStackTrace();
      }
    }
    try {
      Files.deleteIfExists(cacheDir);
    } catch (IOException ignored) {
    }
  }

  private static long directorySize(Path directory) throws IOException {
    if (directory == null || !Files.exists(directory)) {
      return 0L;
    }
    AtomicLong total = new AtomicLong();
    try (Stream<Path> stream = Files.walk(directory)) {
      stream
          .filter(Files::isRegularFile)
          .forEach(
              path -> {
                try {
                  total.addAndGet(Files.size(path));
                } catch (IOException ignored) {
                }
              });
    }
    return total.get();
  }

  private static long deleteDownloadCacheContents(Path cacheDir, boolean includePartialFiles)
      throws IOException {
    if (cacheDir == null || !Files.exists(cacheDir)) {
      return 0L;
    }
    List<Path> paths = new ArrayList<Path>();
    try (Stream<Path> stream = Files.walk(cacheDir)) {
      stream.forEach(paths::add);
    }
    paths.sort(Comparator.reverseOrder());
    long freedBytes = 0L;
    for (Path path : paths) {
      if (path.equals(cacheDir)) {
        continue;
      }
      if (Files.isDirectory(path)) {
        Files.deleteIfExists(path);
        continue;
      }
      String fileName = path.getFileName() == null ? "" : path.getFileName().toString();
      if (!includePartialFiles && fileName.endsWith(".part")) {
        continue;
      }
      long size = Files.isRegularFile(path) ? Files.size(path) : 0L;
      Files.deleteIfExists(path);
      freedBytes += size;
    }
    try {
      Files.deleteIfExists(cacheDir);
    } catch (IOException ignored) {
    }
    return freedBytes;
  }

  private static void extractRuntimePackage(
      RuntimePackageSpec spec, Path archivePath, Path runtimeDir, Path licenseDir)
      throws IOException {
    Files.createDirectories(runtimeDir);
    Files.createDirectories(licenseDir);
    try (ZipInputStream zipInputStream = new ZipInputStream(Files.newInputStream(archivePath))) {
      ZipEntry entry;
      while ((entry = zipInputStream.getNextEntry()) != null) {
        if (entry.isDirectory()) {
          continue;
        }
        String entryName = entry.getName().replace('\\', '/');
        String fileName = Paths.get(entryName).getFileName().toString();
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".dll") && shouldExtractRuntimeDll(spec, lower)) {
          copyZipEntry(zipInputStream, runtimeDir.resolve(fileName));
        } else if (lower.equals("license.txt")
            || entryName.toLowerCase(Locale.ROOT).contains("/license")) {
          copyZipEntry(zipInputStream, licenseDir.resolve(spec.key + "-" + fileName));
        }
      }
    }
  }

  private static boolean shouldExtractRuntimeDll(RuntimePackageSpec spec, String lowerFileName) {
    if (spec != null && "tensorrt".equals(spec.key)) {
      return lowerFileName.startsWith("nvinfer")
          || lowerFileName.startsWith("nvonnxparser")
          || lowerFileName.startsWith("onnx_proto")
          || lowerFileName.startsWith("myelin");
    }
    return true;
  }

  private static void writeRuntimeManifest(Path runtimeDir, List<RuntimePackageSpec> packages)
      throws IOException {
    Path manifest = runtimeDir.resolve("manifest.txt");
    StringBuilder builder = new StringBuilder();
    builder
        .append("Prepared at: ")
        .append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z").format(new Date()))
        .append('\n');
    for (RuntimePackageSpec spec : packages) {
      builder
          .append(spec.displayName)
          .append(": ")
          .append(spec.version)
          .append('\n')
          .append(spec.url)
          .append('\n')
          .append("SHA-256: ")
          .append(spec.sha256)
          .append('\n');
    }
    Files.write(manifest, builder.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static void copyZipEntry(InputStream inputStream, Path destination) throws IOException {
    Files.createDirectories(destination.getParent());
    try (OutputStream output = Files.newOutputStream(destination)) {
      byte[] buffer = new byte[8192];
      int read;
      while ((read = inputStream.read(buffer)) >= 0) {
        output.write(buffer, 0, read);
      }
    }
  }

  private static String httpGet(String url) throws IOException {
    HttpURLConnection conn = null;
    try {
      conn = (HttpURLConnection) NetworkProxy.openConnection(URI.create(url).toURL());
      conn.setInstanceFollowRedirects(true);
      conn.setRequestMethod("GET");
      conn.setConnectTimeout(15000);
      conn.setReadTimeout(30000);
      conn.setRequestProperty("User-Agent", USER_AGENT);
      int code = conn.getResponseCode();
      if (code < 200 || code >= 400) {
        throw new IOException("HTTP " + code + " from " + url);
      }
      try (BufferedReader reader =
          new BufferedReader(
              new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
        StringBuilder builder = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
          builder.append(line).append('\n');
        }
        return builder.toString();
      }
    } finally {
      if (conn != null) {
        conn.disconnect();
      }
    }
  }

  private static MessageDigest createSha256Digest() throws IOException {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IOException("SHA-256 is unavailable", e);
    }
  }

  private static String sha256(Path file) throws IOException {
    return sha256(file, () -> false);
  }

  private static String sha256(Path file, BooleanSupplier cancelled) throws IOException {
    throwIfRuntimeInspectionCancelled(cancelled);
    MessageDigest digest = createSha256Digest();
    try (InputStream input = Files.newInputStream(file)) {
      byte[] buffer = new byte[8192];
      while (true) {
        throwIfRuntimeInspectionCancelled(cancelled);
        int read = input.read(buffer);
        if (read < 0) break;
        digest.update(buffer, 0, read);
      }
    }
    throwIfRuntimeInspectionCancelled(cancelled);
    return toHex(digest.digest());
  }

  private static void throwIfRuntimeInspectionCancelled(BooleanSupplier cancelled) {
    if (cancelled.getAsBoolean()) {
      throw new CancellationException("Engine runtime inspection cancelled");
    }
  }

  private static String toHex(byte[] bytes) {
    StringBuilder builder = new StringBuilder(bytes.length * 2);
    for (byte b : bytes) {
      builder.append(String.format(Locale.ROOT, "%02x", b & 0xff));
    }
    return builder.toString();
  }

  private static int parseIntSafely(String value) {
    try {
      return Integer.parseInt(value.trim());
    } catch (Exception e) {
      return 0;
    }
  }

  private static long parseLongSafely(String value) {
    try {
      return Long.parseLong(value.trim());
    } catch (Exception e) {
      return 0L;
    }
  }

  private static int resolveBenchmarkTimeSeconds() {
    int seconds = 5;
    if (Lizzie.config != null) {
      seconds = Math.max(seconds, Lizzie.config.maxGameThinkingTimeSeconds);
    }
    return Math.max(BENCHMARK_MIN_TIME_SECONDS, Math.min(BENCHMARK_MAX_TIME_SECONDS, seconds));
  }

  private static String trimStatusForUi(String line) {
    String trimmed = line == null ? "" : line.replace('\r', '\n').trim();
    if (trimmed.contains("\n")) {
      String[] parts = trimmed.split("\\n");
      for (int i = parts.length - 1; i >= 0; i--) {
        if (!parts[i].trim().isEmpty()) {
          trimmed = parts[i].trim();
          break;
        }
      }
    }
    if (trimmed.isEmpty()) {
      return resource("AutoSetup.benchmarking", "Optimizing KataGo...");
    }
    Matcher progressMatcher = BENCHMARK_POSITION_PROGRESS_PATTERN.matcher(trimmed);
    if (progressMatcher.find()) {
      return String.format(
          resource("AutoSetup.benchmarkThreadProgress", "Testing threads %d: %d/%d positions"),
          parseIntSafely(progressMatcher.group(1)),
          parseIntSafely(progressMatcher.group(2)),
          parseIntSafely(progressMatcher.group(3)));
    }
    if (BENCHMARK_POSSIBLE_THREADS_PATTERN.matcher(trimmed).find()) {
      return resource(
          "AutoSetup.benchmarkOfficialTune", "Running KataGo official benchmark thread search...");
    }
    if (trimmed.contains(BENCHMARK_EXTRA_START) || trimmed.contains(BENCHMARK_EXTRA_BASELINE)) {
      return resource(
          "AutoSetup.benchmarkExtraBaseline", "Rechecking the recommended thread setting...");
    }
    if (trimmed.contains(BENCHMARK_EXTRA_SERVER_THREADS)) {
      return resource(
          "AutoSetup.benchmarkExtraServerThreads", "Testing NN server thread throughput...");
    }
    if (trimmed.contains(BENCHMARK_EXTRA_BATCH)) {
      return resource(
          "AutoSetup.benchmarkExtraBatch", "Testing neural-network batch throughput...");
    }
    if (trimmed.contains(BENCHMARK_EXTRA_SERVER_RESULT)
        || trimmed.contains(BENCHMARK_EXTRA_BATCH_RESULT)
        || trimmed.startsWith(BENCHMARK_ADDITIONAL_RECOMMENDATION)) {
      return resource(
          "AutoSetup.benchmarkFinalizing", "KataGo is summarizing benchmark results...");
    }
    if (trimmed.length() > 120) {
      return trimmed.substring(0, 120) + "...";
    }
    return trimmed;
  }

  static int estimateSyntheticBenchmarkPermille(
      long elapsedMillis, long sinceLastProgressMillis, int lastProgressPermille) {
    long elapsed = Math.max(0L, elapsedMillis);
    long silent = Math.max(0L, sinceLastProgressMillis);
    int last = Math.max(0, Math.min(1000, lastProgressPermille));
    if (elapsed <= 8000L) {
      return Math.max(last, 40 + (int) ((elapsed * 80L) / 8000L));
    }
    if (elapsed <= 30000L) {
      return Math.max(last, 120 + (int) (((elapsed - 8000L) * 180L) / 22000L));
    }
    if (elapsed <= 300000L) {
      int synthetic = 300 + (int) (((elapsed - 30000L) * 580L) / 270000L);
      return Math.max(last, Math.max(synthetic, smoothSilentBenchmarkProgress(last, silent)));
    }
    return Math.max(
        last, Math.max(BENCHMARK_FINALIZING_PROGRESS, smoothSilentBenchmarkProgress(last, silent)));
  }

  static int estimatePrePositionBenchmarkPermille(long elapsedMillis, int lastProgressPermille) {
    int synthetic = estimateSyntheticBenchmarkPermille(elapsedMillis, 0L, lastProgressPermille);
    return Math.max(
        0,
        Math.min(BENCHMARK_PRE_POSITION_PROGRESS_CAP, Math.max(lastProgressPermille, synthetic)));
  }

  static int smoothSilentBenchmarkProgress(int lastProgressPermille, long sinceLastProgressMillis) {
    int last = Math.max(0, Math.min(1000, lastProgressPermille));
    if (last < 820 || sinceLastProgressMillis < 2500L) {
      return last;
    }
    long extraSeconds = Math.max(0L, (sinceLastProgressMillis - 2500L) / 1000L);
    int ceiling;
    long stepPermille;
    if (last >= 985) {
      ceiling = BENCHMARK_PROGRESS_VISIBLE_CAP;
      stepPermille = 2L;
    } else if (last >= 970) {
      ceiling = 985;
      stepPermille = 4L;
    } else {
      ceiling = 970;
      stepPermille = 10L;
    }
    int smoothed = last + (int) Math.min(ceiling - last, extraSeconds * stepPermille);
    return Math.max(last, Math.min(ceiling, smoothed));
  }

  private static String formatBenchmarkHeartbeatStatus(long elapsedMillis, int displayPermille) {
    long elapsed = Math.max(0L, elapsedMillis);
    if (elapsed <= 8000L) {
      return resource("AutoSetup.benchmarkLoadingModel", "Loading KataGo model...")
          + "  "
          + formatDuration(elapsed);
    }
    if (displayPermille >= BENCHMARK_FINALIZING_PROGRESS) {
      return resource("AutoSetup.benchmarkFinalizing", "KataGo is summarizing benchmark results...")
          + "  "
          + formatDuration(elapsed);
    }
    return resource(
            "AutoSetup.benchmarkOfficialTuneRunning", "KataGo official benchmark is running...")
        + "  "
        + formatDuration(elapsed);
  }

  private static String formatBytes(long bytes) {
    if (bytes <= 0) {
      return "0 MB";
    }
    double gb = bytes / 1024.0 / 1024.0 / 1024.0;
    if (gb >= 1.0) {
      return String.format(Locale.ROOT, "%.1f GB", gb);
    }
    double mb = bytes / 1024.0 / 1024.0;
    if (mb >= 100) {
      return String.format(Locale.ROOT, "%.0f MB", mb);
    }
    return String.format(Locale.ROOT, "%.1f MB", mb);
  }

  private static String formatDuration(long millis) {
    long seconds = Math.max(0L, millis / 1000L);
    long minutes = seconds / 60L;
    long remainSeconds = seconds % 60L;
    if (minutes <= 0L) {
      return remainSeconds + "s";
    }
    if (minutes < 60L) {
      return minutes + "m " + remainSeconds + "s";
    }
    long hours = minutes / 60L;
    long remainMinutes = minutes % 60L;
    return hours + "h " + remainMinutes + "m";
  }

  private static boolean isTerminalBenchmarkStatus(String statusText) {
    String lowered = statusText == null ? "" : statusText.toLowerCase(Locale.ROOT);
    return lowered.contains("complete")
        || lowered.contains("done")
        || lowered.contains("stopped")
        || lowered.contains("cancelled")
        || lowered.contains("canceled")
        || lowered.contains("完成")
        || lowered.contains("停止")
        || lowered.contains("取消");
  }

  public static String formatBenchmarkRecommendedSettings(BenchmarkResult result) {
    if (result == null || result.recommendedThreads <= 0) {
      return resource(
          "AutoSetup.benchmarkMissing",
          "No speed boost result yet. Run Smart reading speed boost once.");
    }
    StringBuilder builder = new StringBuilder();
    builder
        .append(resource("AutoSetup.benchmarkRecommended", "Recommended threads"))
        .append(" ")
        .append(result.recommendedThreads);
    if (result.topologyLabel != null && !result.topologyLabel.isEmpty()) {
      builder.append("  |  Metal ").append(result.topologyLabel);
    }
    if (result.nnServerThreadsPerModel > 0) {
      builder.append("  |  numNNServerThreadsPerModel ").append(result.nnServerThreadsPerModel);
    }
    if (result.maxBatchSize > 0) {
      builder.append("  |  nnMaxBatchSize ").append(result.maxBatchSize);
    }
    return builder.toString();
  }

  public static String formatBenchmarkMeasuredSettings(BenchmarkResult result) {
    if (result == null || result.measuredSettings == null) {
      return resource(
          "AutoSetup.benchmarkMeasurementUnknown",
          "The saved speed has no measurement settings. Run the benchmark again to identify them.");
    }
    KataGoBenchmarkSettings settings = result.measuredSettings;
    String origin =
        switch (settings.source()) {
          case THREAD_SWEEP ->
              resource("AutoSetup.benchmarkMeasurementSweep", "Search-thread comparison");
          case ADDITIONAL_SERVER_THREADS, ADDITIONAL_BATCH_SIZE ->
              resource("AutoSetup.benchmarkMeasurementAdditional", "Additional settings trial");
          case EXPERIMENTAL_PROFILE ->
              resource("AutoSetup.benchmarkMeasurementFixed", "Fixed candidate measurement");
        };
    String details =
        resource("AutoSetup.benchmarkMeasuredSettings", "Measured settings")
            + " ("
            + origin
            + "): numSearchThreads="
            + settings.searchThreads()
            + " | nnMaxBatchSize="
            + (settings.maxBatchSize() > 0
                ? settings.maxBatchSize()
                : resource("AutoSetup.benchmarkControlledBatch", "benchmark-controlled"))
            + " | numNNServerThreadsPerModel="
            + (settings.nnServerThreadsPerModel() > 0
                ? settings.nnServerThreadsPerModel()
                : resource("AutoSetup.benchmarkSettingUnreported", "not reported"));
    if (!result.hasMeasuredRecommendation()) {
      details +=
          "\n"
              + resource(
                  "AutoSetup.benchmarkRecommendationUnmeasured",
                  "No complete measurement is linked to the recommended combination.");
    }
    return details;
  }

  public static String formatBenchmarkResult(BenchmarkResult result) {
    if (result == null || result.recommendedThreads <= 0)
      return formatBenchmarkRecommendedSettings(result);
    StringBuilder builder = new StringBuilder(formatBenchmarkRecommendedSettings(result));
    builder.append('\n').append(formatBenchmarkMeasuredSettings(result));
    if (result.visitsPerSecond > 0.0) {
      builder
          .append('\n')
          .append(String.format(Locale.ROOT, "%.1f visits/s", result.visitsPerSecond));
    }
    if (result.backendLabel != null && !result.backendLabel.isEmpty()) {
      builder.append("  |  ").append(result.backendLabel);
    }
    if (result.completedAtMillis > 0) {
      builder
          .append("  |  ")
          .append(
              new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date(result.completedAtMillis)));
    }
    return builder.toString();
  }

  private static String resource(String key, String fallback) {
    try {
      if (Lizzie.resourceBundle != null && Lizzie.resourceBundle.containsKey(key)) {
        return Lizzie.resourceBundle.getString(key);
      }
    } catch (Exception e) {
    }
    return fallback;
  }
}
