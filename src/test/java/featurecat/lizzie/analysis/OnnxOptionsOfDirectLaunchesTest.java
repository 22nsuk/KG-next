package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.gtpconfig.GtpConfigurationProbe;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.logging.LoggingChildProcess;
import featurecat.lizzie.util.CommandLaunchHelper;
import featurecat.lizzie.util.EngineThreadPolicy;
import featurecat.lizzie.util.KataGoAutoSetupHelper;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.MeasuredKataGoTuning;
import featurecat.lizzie.util.MeasuredKataGoTuningTest;
import featurecat.lizzie.util.NvidiaGpuDetector;
import featurecat.lizzie.util.Utils;
import featurecat.lizzie.util.katago.tuning.KataGoMeasuredFingerprint;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Check the ONNX and CUDA options of the two direct launches. The engine is a script that records
 * the arguments its process received.
 */
class OnnxOptionsOfDirectLaunchesTest {
  private static final boolean WINDOWS = File.separatorChar == '\\';

  /** A launch of KG-next that starts the process itself. */
  enum Launch {
    CATALOG_BENCHMARK("benchmark") {
      @Override
      void run(String command) throws Exception {
        BenchmarkExecution.Snapshot result =
            new Leelaz(command).startBenchmark(0, true).completion().get(20, TimeUnit.SECONDS);
        assertEquals(BenchmarkExecution.State.SUCCEEDED, result.state(), result.toString());
      }

      @Override
      Path directory() {
        return Lizzie.config.getRuntimeWorkDirectory().toPath();
      }
    },
    CONFIGURATION_PROBE("gtp") {
      @Override
      void run(String command) {
        // The script records its arguments and ends without an answer.
        assertThrows(IOException.class, () -> new GtpConfigurationProbe().inspect(command));
      }

      @Override
      Path directory() {
        return Path.of("");
      }
    };

    final String subcommand;

    Launch(String subcommand) {
      this.subcommand = subcommand;
    }

    abstract void run(String command) throws Exception;

    /** Where the engine of a command with only relative paths runs. */
    abstract Path directory();
  }

  @TempDir Path root;
  private Config previousConfig;
  private Path config;

  @BeforeEach
  void openConfig() throws Exception {
    previousConfig = Lizzie.config;
    Lizzie.config = ConfigTestHelper.createForTests(Files.createDirectories(root.resolve("run")));
    config = Files.writeString(root.resolve("gtp.cfg"), "# onnxProvider = cuda\nmaxVisits = 500\n");
  }

  @AfterEach
  void restoreConfig() {
    Lizzie.config = previousConfig;
  }

  @ParameterizedTest
  @EnumSource(Launch.class)
  void anOnnxEngineGetsItsProvider(Launch launch) throws Exception {
    for (String backend : List.of("openvino", "openvino-npu", "directml")) {
      String provider = backend.equals("directml") ? "directml" : "openvino";
      String received = received(launch, backend, "-config " + quoted(config));
      assertTrue(received.contains("onnxProvider=" + provider), received);
    }
  }

  @ParameterizedTest
  @EnumSource(Launch.class)
  void theProviderOfTheUserStays(Launch launch) throws Exception {
    String override = "-config " + quoted(config) + " -override-config onnxProvider=cpu";
    assertUnchanged(launch, "openvino", override);

    Files.writeString(config, "onnxProvider = cpu\n");
    assertUnchanged(launch, "openvino", "-config " + quoted(config));
  }

  @ParameterizedTest
  @EnumSource(Launch.class)
  void everyOtherEngineKeepsItsCommand(Launch launch) throws Exception {
    for (String backend : new String[] {null, "opencl", "rocm-gfx120x"}) {
      assertUnchanged(launch, backend, "-config " + quoted(config));
    }
  }

  @Test
  void configurationProbeDisablesUncheckedInt8ButKeepsExplicitOverrides() throws Exception {
    config = Files.writeString(root.resolve("기력 설정.cfg"), "cudaUseInt8 = true\n");
    String arguments = "-config " + quoted(config);
    for (boolean requested : List.of(false, true)) {
      Lizzie.config.katagoCudaInt8Experimental = requested;
      assertEquals(
          "gtp -config " + config + " -override-config cudaUseInt8=false",
          received(Launch.CONFIGURATION_PROBE, "nvidia", arguments));
    }
    for (boolean typed : List.of(false, true)) {
      assertUnchanged(
          Launch.CONFIGURATION_PROBE, "nvidia", arguments + " -override-config cudaUseInt8=" + typed);
    }
  }

  /** The ONNX helper itself leaves CUDA options to the kernel choice. */
  @Test
  void aCudaEngineKeepsItsCommand() throws Exception {
    Path engine = engine("nvidia");
    List<String> command = List.of(engine.toString(), "benchmark", "-config", config.toString());
    assertSame(
        command, KataGoRuntimeHelper.withMissingOnnxOptions(command, engine, null, () -> false));
  }

  @ParameterizedTest
  @EnumSource(Launch.class)
  void aRelativeConfigIsReadWhereTheEngineOpensIt(Launch launch) throws Exception {
    Path engine = engine("directml");
    String name = "onnx-direct-launch-" + System.nanoTime() + ".cfg";
    Path opened = launch.directory().resolve(name).toAbsolutePath();
    try {
      Files.writeString(opened, "maxVisits = 9\n");
      assertTrue(received(launch, engine, "-config " + name).contains("onnxProvider=directml"));
    } finally {
      Files.deleteIfExists(opened);
    }
  }

  /** The marker of a file that the system skips on the PATH says nothing about the engine. */
  @ParameterizedTest
  @EnumSource(Launch.class)
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void aBareNameIgnoresAnEngineThatCannotRun(Launch launch) throws Exception {
    runBareName(launch, false);
  }

  @ParameterizedTest
  @EnumSource(Launch.class)
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void aBareNameOfAnOnnxEngineGetsItsProvider(Launch launch) throws Exception {
    runBareName(launch, true);
  }

  @ParameterizedTest
  @EnumSource(Launch.class)
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void onlyBundledCudaGetsInt8OffOnPath(Launch launch) throws Exception {
    Files.writeString(config, "cudaUseInt8 = true\n");
    Path bundled = engineAt(root.resolve("engines/katago/linux-x64"), "nvidia");
    String arguments = "-config " + quoted(config);
    String expected = launch.subcommand + " -config " + config;
    String disabled = expected + " -override-config cudaUseInt8=false";
    assertEquals(disabled, received(launch, bundled, arguments));
    assertEquals(disabled, runOnPath(launch, bundled, bundled.getParent().toString()));
    assertEquals(
        disabled, runOnPath(launch, bundled, root.relativize(bundled.getParent()).toString()));
    Path external = engineAt(root.resolve("external"), "nvidia");
    assertEquals(expected, runOnPath(launch, external, external.getParent().toString()));
    assertEquals(
        disabled, runOnPath(launch, bundled, bundled.getParent() + ":" + external.getParent()));
    assertEquals(
        expected, runOnPath(launch, external, external.getParent() + ":" + bundled.getParent()));
  }

  @Test
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void mainGtpUsesTheExecutableOnPathEvenWithALocalNamesake() throws Exception {
    Path bundled = engineAt(root.resolve("engines/katago/linux-x64"), "nvidia");
    Path external = engineAt(root.resolve("external"), "nvidia");
    engineAt(root, null);
    // Exercise a child that records argv only after the bootstrap has used the frame.
    for (Path engine : List.of(bundled, external)) {
      Files.writeString(engine, """
          #!/bin/sh
          while read -r line; do
            case "$line" in *komi*) echo "$*" > "$(dirname "$0")/arguments.txt"; exit 0;; esac
          done
          exit 1
          """);
    }
    String search = bundled.getParent() + ":" + external.getParent();
    String active = mainArguments(bundled, search);
    assertTrue(active.contains("cudaUseInt8=false"), active);
    assertTrue(bundled.toFile().setExecutable(false));
    String skipped = mainArguments(external, search);
    assertFalse(skipped.contains("cudaUseInt8"), skipped);
    assertTrue(bundled.toFile().setExecutable(true));
    assertTrue(external.toFile().setExecutable(false));
    String reversed = mainArguments(bundled, external.getParent() + ":" + bundled.getParent());
    assertTrue(reversed.contains("cudaUseInt8=false"), reversed);
  }

  private String mainArguments(Path started, String search) throws Exception {
    Path received = started.resolveSibling("arguments.txt");
    Files.deleteIfExists(received);
    LoggingChildProcess.Result result =
        LoggingChildProcess.runWithTimeout(
            root, 60_000, root, env -> env.put("PATH", search + ":/usr/bin:/bin"),
            BareNameProbe.class, "MAIN", "katago gtp -config " + quoted(config), received.toString());
    assertEquals(0, result.exitCode(), result.output());
    return Files.readString(received);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @EnabledOnOs(OS.LINUX)
  void officialMeasurementAndMainGtpMustUseTheSameInstallation(boolean switchEngine)
      throws Exception {
    Path bundled = engineAt(root.resolve("engines/katago/linux-x64"), "nvidia");
    Path external = engineAt(root.resolve("external"), null);
    assertTrue(external.toFile().setExecutable(false));
    Files.writeString(config, "cudaUseInt8=true\nnumSearchThreads=3\n");
    Path model = Files.writeString(root.resolve("model.bin.gz"), "fixture");
    try (var input = getClass().getResourceAsStream("/featurecat/lizzie/util/benchmark-extra-settings.txt")) {
      Files.copy(input, bundled.resolveSibling("measurement"));
    }
    Files.writeString(
        bundled,
        """
        #!/bin/sh
        dir=$(dirname "$0")
        echo "$PWD $*" > "$dir/$1.txt"
        if [ "$1" = benchmark ]; then cat "$dir/measurement"; fi
        """);
    Files.createLink(root.resolve("katago"), bundled);
    Files.createLink(root.resolve("measurement"), bundled.resolveSibling("measurement"));
    Path received = switchEngine ? external.resolveSibling("arguments.txt") : bundled.resolveSibling("gtp.txt");
    var result =
        LoggingChildProcess.runWithTimeout(
            root, 60_000, root,
            env -> env.put("PATH", external.getParent() + ":" + bundled.getParent() + ":/usr/bin:/bin"),
            BareNameProbe.class,
            "MEASURE",
            "katago gtp -config " + quoted(config) + " -model " + quoted(model),
            received.toString(),
            Boolean.toString(switchEngine),
            external.toString());
    assertEquals(0, result.exitCode(), result.output());
    String measurement = Files.readString(bundled.resolveSibling("benchmark.txt"));
    assertTrue(measurement.contains("cudaUseInt8=false"), measurement);
    String actual = Files.readString(received);
    assertEquals(!switchEngine, actual.contains("cudaUseInt8=false"), actual);
    assertEquals(!switchEngine, actual.contains("numSearchThreads=10"), actual);
    assertEquals(!switchEngine, actual.contains("numNNServerThreadsPerModel=2"), actual);
    assertEquals(!switchEngine, actual.contains("nnMaxBatchSize=5"), actual);
    if (!switchEngine) {
      assertEquals(measurement.split(" benchmark ")[0], actual.split(" gtp ")[0]);
    }
  }

  @Test
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void brokenInterpreterCannotSwitchBetweenBundledAndExternalEngines() throws Exception {
    Path bundled = engineAt(root.resolve("engines/katago/linux-x64"), "nvidia");
    Path external = engineAt(root.resolve("external"), "nvidia");
    Path other = engineAt(root.resolve("other"), null);
    Files.writeString(external, "#!/missing-katago-test-interpreter\n");
    assertCannotSwitch(external, bundled);
    assertEquals(
        "gtp -config " + config,
        runOnPath(Launch.CONFIGURATION_PROBE, other, external.getParent() + ":" + other.getParent()));
    Files.writeString(bundled, "#!/missing-katago-test-interpreter\n");
    assertCannotSwitch(bundled, other);
  }

  @ParameterizedTest
  @EnumSource(EngineThreadPolicy.Source.class)
  @EnabledOnOs(OS.LINUX)
  void staleOfficialMeasurementKeepsAnIndependentlyVerifiedLiveProfile(
      EngineThreadPolicy.Source source) throws Exception {
    Path engine = engineAt(root.resolve("external"), null);
    Path model = Files.writeString(root.resolve("model.bin.gz"), "fixture");
    Path smi = Files.writeString(root.resolve("nvidia-smi"),
        "#!/bin/sh\necho 'RTX 4090, 8.9, 616.92, 24000'\n");
    assertTrue(smi.toFile().setExecutable(true));
    Path received = engine.resolveSibling("arguments.txt");
    var result =
        LoggingChildProcess.runWithTimeout(
            root, 60_000, root, env -> env.put("PATH", root + ":/usr/bin:/bin"),
            BareNameProbe.class, "LIVE",
            quoted(engine) + " gtp -config " + quoted(config) + " -model " + quoted(model),
            received.toString(), source.name());
    assertEquals(0, result.exitCode(), result.output());
    String actual = Files.readString(received);
    assertTrue(actual.contains("numSearchThreads=16"), actual);
    assertTrue(actual.contains("nnMaxBatchSize=32"), actual);
    assertFalse(actual.contains("numNNServerThreadsPerModel="), actual);
  }

  private void assertCannotSwitch(Path first, Path second) throws Exception {
    Files.deleteIfExists(second.resolveSibling("arguments.txt"));
    String search = first.getParent() + ":" + second.getParent();
    LoggingChildProcess.Result result =
        LoggingChildProcess.runWithTimeout(
            root, 60_000, root, env -> env.put("PATH", search + ":/usr/bin:/bin"),
            BareNameProbe.class, "BROKEN", first.toString());
    assertEquals(0, result.exitCode(), result.output());
    assertFalse(Files.exists(second.resolveSibling("arguments.txt")));
  }

  @Test
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void pathBenchmarkCanStillReadItsRelativeSgf() throws Exception {
    Path bundled = engineAt(root.resolve("engines/katago/linux-x64"), "nvidia");
    Files.writeString(root.resolve("positions.sgf"), "(;GM[1]SZ[19];B[dd])");
    Files.writeString(
        bundled,
        """
        #!/bin/sh
        echo "$*" > "$(dirname "$0")/arguments.txt"
        while [ "$#" -gt 0 ]; do
          if [ "$1" = -sgf ]; then
            grep -Fq 'B[dd]' "$2" || exit 46
            exit 0
          fi
          shift
        done
        exit 47
        """);
    assertEquals(
        "benchmark -config " + config + " -sgf positions.sgf -override-config cudaUseInt8=false",
        runOnPath(
            Launch.CATALOG_BENCHMARK, bundled, bundled.getParent().toString(), " -sgf positions.sgf"));
  }

  /** The PATH holds a DirectML engine, and after it a plain one unless the first can run. */
  private void runBareName(Launch launch, boolean onnxEngineRuns) throws Exception {
    Path onnx = engine("directml");
    assertTrue(onnx.toFile().setExecutable(onnxEngineRuns));
    Path started = onnxEngineRuns ? onnx : engine(null);
    String expected = launch.subcommand + " -config " + config;
    if (onnxEngineRuns) {
      expected += " -override-config onnxProvider=directml";
    }
    assertEquals(
        expected, runOnPath(launch, started, onnx.getParent() + ":" + started.getParent()));
  }

  private String runOnPath(Launch launch, Path started, String searchPath) throws Exception {
    return runOnPath(launch, started, searchPath, "");
  }

  private String runOnPath(Launch launch, Path started, String searchPath, String extraOptions)
      throws Exception {
    Files.deleteIfExists(started.resolveSibling("arguments.txt"));
    LoggingChildProcess.Result result =
        LoggingChildProcess.runWithTimeout(
            root,
            60_000,
            root,
            env -> env.put("PATH", searchPath + ":/usr/bin:/bin"),
            BareNameProbe.class,
            launch.name(),
            "katago " + launch.subcommand + " -config " + quoted(config) + extraOptions);
    assertEquals(0, result.exitCode(), result.output());
    return Files.readString(started.resolveSibling("arguments.txt")).trim();
  }

  /** Runs in its own process, because the PATH of this one cannot change. */
  public static final class BareNameProbe {
    public static void main(String[] args) throws Exception {
      try {
        run(args);
      } catch (Throwable failure) {
        failure.printStackTrace();
        System.exit(1);
      }
      System.exit(0);
    }

    private static void run(String[] args) throws Exception {
      Lizzie.config = ConfigTestHelper.createForTests(Path.of(args[0]).resolve("run"));
      if (args[1].equals("MAIN") || args[1].equals("MEASURE") || args[1].equals("LIVE")) {
        // The asynchronous bootstrap can send komi before the script records its arguments.
        LeelazKataGoThreadSettingsTest.installQuietUi();
        JSONObject entry = new JSONObject().put("name", "Test").put("command", args[2]);
        Lizzie.config.leelazConfig =
            new JSONObject().put("engine-settings-list", new JSONArray().put(entry));
        Lizzie.config.uiConfig = new JSONObject();
        Leelaz engine = new Leelaz(args[2]);
        JSONObject measured = null;
        boolean changed = false;
        if (!args[1].equals("MAIN")) {
          Lizzie.config.config = new JSONObject();
          EngineData saved = new EngineData();
          saved.name = "Test";
          saved.commands = args[2];
          saved.width = saved.height = 19;
          var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(saved);
          if (args[1].equals("LIVE")) {
            saved.threadPolicy =
                new JSONObject()
                    .put("source", args[4])
                    .put("katago-benchmark-threads", 10)
                    .put("katago-benchmark-nn-server-threads", 2)
                    .put("katago-benchmark-batch-size", 5)
                    .put("environment", EngineThreadPolicy.environment(snapshot));
          }
          Utils.saveEngineSettings(new ArrayList<>(List.of(saved)));
          engine.savedEntryId = saved.id;
          if (args[1].equals("LIVE")) {
            Path file = snapshot.enginePath;
            Files.setLastModifiedTime(
                file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() - 10_000));
            var gpu = NvidiaGpuDetector.detectBestGpu().bestGpu;
            Path report = MeasuredKataGoTuningTest.liveReport(
                Path.of(args[0]), KataGoMeasuredFingerprint.capture(snapshot, gpu));
            MeasuredKataGoTuning.apply(MeasuredKataGoTuning.review(saved.id, report));
            changed = true;
          } else {
            var target = KataGoRuntimeHelper.captureBenchmarkTarget(snapshot, false);
            KataGoRuntimeHelper.runBenchmarkAndApply(target, null, null);
            saved = EngineThreadPolicy.saveSource(saved.id, EngineThreadPolicy.Source.BENCHMARK);
            changed = Boolean.parseBoolean(args[4]);
            if (changed) assertTrue(Path.of(args[5]).toFile().setExecutable(true));
          }
          measured = saved.threadPolicy.getJSONObject("environment");
          assertEquals(changed, !EngineThreadPolicy.environmentStatus(saved).isEmpty());
        }
        engine.startEngine(0);
        if (measured != null) {
          assertEquals(!changed, engine.matchesThreadStartupEnvironment(measured));
        }
        Path received = Path.of(args[3]);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((!Files.exists(received) || Files.size(received) == 0)
            && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(Files.size(received) > 0);
      } else if (args[1].equals("BROKEN")) {
        var launch = CommandLaunchHelper.prepare(List.of("katago", "gtp"));
        assertEquals(Path.of(args[2]), KataGoRuntimeHelper.pinBundledExecutable(launch));
        assertEquals(args[2], launch.getCommandParts().get(0));
        Launch.CONFIGURATION_PROBE.run("katago gtp");
        var result =
            new Leelaz("katago benchmark").startBenchmark(0, true).completion().get(20, TimeUnit.SECONDS);
        assertEquals(BenchmarkExecution.State.FAILED, result.state(), result.toString());
      } else {
        Launch.valueOf(args[1]).run(args[2]);
      }
    }
  }

  private void assertUnchanged(Launch launch, String backend, String arguments) throws Exception {
    assertEquals(
        (launch.subcommand + " " + arguments).replace("\"", ""),
        received(launch, backend, arguments),
        String.valueOf(backend));
  }

  private String received(Launch launch, String backend, String arguments) throws Exception {
    return received(launch, engine(backend), arguments);
  }

  private static String received(Launch launch, Path engine, String arguments) throws Exception {
    launch.run(quoted(engine) + " " + launch.subcommand + " " + arguments);
    return Files.readString(
            engine.resolveSibling("arguments.txt"),
            WINDOWS ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8)
        .trim()
        .replace("\"", "");
  }

  private Path engine(String backend) throws Exception {
    return engineAt(root.resolve("engines/katago/" + backend), backend);
  }

  private Path engineAt(Path folder, String backend) throws Exception {
    Files.createDirectories(folder);
    if (backend != null) {
      Files.writeString(folder.resolve("lizzieyzy-next-engine-backend.txt"), backend + "\n");
    }
    Path engine =
        Files.writeString(
            folder.resolve(WINDOWS ? "katago.bat" : "katago"),
            WINDOWS
                // cmd /u writes UTF-16LE, independent of the console code page.
                ? "@cmd.exe /d /u /c echo %*>\"%~dp0arguments.txt\"\r\n"
                : "#!/bin/sh\necho \"$*\" > \"$(dirname \"$0\")/arguments.txt\"\n");
    assertTrue(engine.toFile().setExecutable(true));
    return engine;
  }

  private static String quoted(Path path) {
    return "\"" + path + "\"";
  }
}
