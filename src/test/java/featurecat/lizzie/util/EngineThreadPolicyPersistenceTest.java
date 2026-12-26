package featurecat.lizzie.util;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.logging.LoggingRuntime;
import featurecat.lizzie.logging.SharedDiagnosticLogs;
import featurecat.lizzie.logging.WorkDirectoryResolution;
import featurecat.lizzie.util.katago.CudaKernelOptions.Choice;
import featurecat.lizzie.util.katago.CudaKernelOptions.Int8Decision;
import featurecat.lizzie.util.katago.tuning.KataGoBenchmarkSettings;
import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class EngineThreadPolicyPersistenceTest {
  private static final Choice INT8 = new Choice(false, true, false, Int8Decision.ACTIVE);
  private static final String TWO_GPU_CONFIG =
      "numSearchThreads=3\nnumNNServerThreadsPerModel=2\n"
          + "cudaDeviceToUseThread0=0\ncudaDeviceToUseThread1=1\n";

  @TempDir Path root;

  @Test
  void failedCatalogSavePreservesPublishedConfiguration() throws Exception {
    Config previous = Lizzie.config;
    try {
      Lizzie.config = ConfigTestHelper.createForTests(root);
      Lizzie.config.config = new JSONObject();
      Lizzie.config.uiConfig = new JSONObject();
      Lizzie.config.leelazConfig = new JSONObject();
      EngineData entry = new EngineData();
      entry.commands = "katago gtp";
      entry.name = "original";
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      String stored = Files.readString(root.resolve("config.txt"));
      var edited = Utils.getEngineData();
      edited.get(0).name = "unsaved";
      Files.move(root.resolve("config.txt"), root.resolve("saved-config"));
      Files.createDirectory(root.resolve("config.txt"));
      Files.writeString(root.resolve("config.txt/blocker"), "occupied");

      assertThrows(java.io.UncheckedIOException.class, () -> Utils.saveEngineSettings(edited));
      assertEquals("original", Utils.getEngineData().get(0).name);
      assertEquals(stored, Files.readString(root.resolve("saved-config")));
    } finally {
      Lizzie.config = previous;
    }
  }

  @Test
  void identicalCommandsKeepIndependentIdentityAcrossReorderAndReload() throws Exception {
    Config previous = Lizzie.config;
    try {
      Lizzie.config = ConfigTestHelper.createForTests(root);
      Lizzie.config.config = new JSONObject();
      Lizzie.config.uiConfig = new JSONObject();
      Lizzie.config.leelazConfig = new JSONObject();
      EngineData first = new EngineData();
      first.commands = "katago gtp";
      first.name = "A";
      EngineData second = new EngineData();
      second.commands = first.commands;
      second.name = "B";
      Utils.saveEngineSettings(new ArrayList<>(List.of(first, second)));
      var initial =
          new JSONObject(Files.readString(root.resolve("config.txt")))
              .getJSONObject("leelaz")
              .getJSONArray("engine-settings-list");
      String firstId = initial.getJSONObject(0).getString("id");
      String secondId = initial.getJSONObject(1).getString("id");
      assertNotEquals(firstId, secondId);
      var entries = Utils.getEngineData();
      var moved = entries.remove(0);
      moved.name = "renamed A";
      moved.commands = "katago gtp -config changed.cfg";
      entries.add(moved);
      Utils.saveEngineSettings(entries);
      JSONObject disk = new JSONObject(Files.readString(root.resolve("config.txt")));
      Lizzie.config.leelazConfig = disk.getJSONObject("leelaz");
      var reloaded = Utils.getEngineData();
      assertEquals(secondId, Utils.engineDataToJson(reloaded.get(0)).getString("id"));
      assertEquals(firstId, Utils.engineDataToJson(reloaded.get(1)).getString("id"));
      assertEquals("renamed A", reloaded.get(1).name);
    } finally {
      Lizzie.config = previous;
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void measuredSpeedsKeepTheirTrialSettingsAcrossSaveReloadAndSourceChanges() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      try (var input =
          getClass().getResourceAsStream("/featurecat/lizzie/util/benchmark-extra-settings.txt")) {
        Files.write(root.resolve("benchmark-output"), input.readAllBytes());
      }
      EngineData entry = env.entry("Measured settings");
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      var result = KataGoRuntimeHelper.runBenchmarkAndApply(env.capture(entry), null, null);
      assertEquals(420.0, result.visitsPerSecond);
      assertEquals(350.0, result.nnEvalsPerSecond);
      assertEquals(10, result.measuredSettings.searchThreads());
      assertEquals(2, result.measuredSettings.nnServerThreadsPerModel());
      assertEquals(5, result.measuredSettings.maxBatchSize());
      assertTrue(result.hasMeasuredRecommendation());
      JSONObject disk = new JSONObject(Files.readString(root.resolve("config.txt")));
      Lizzie.config.leelazConfig = disk.getJSONObject("leelaz");
      var saved = EngineThreadPolicy.findSavedEntry(entry.id);
      var restored = KataGoRuntimeHelper.getStoredBenchmarkResult(saved);
      assertEquals(result.measuredSettings, restored.measuredSettings);
      assertEquals(result.visitsPerSecond, restored.visitsPerSecond);
      var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(saved);
      assertEquals(
          0.0,
          KataGoRuntimeHelper.getMeasuredBenchmarkSpeed(snapshot),
          "CFG still selects its own thread count, not the recommendation");
      EngineThreadPolicy.saveSource(entry.id, EngineThreadPolicy.Source.BENCHMARK);
      assertEquals(420.0, KataGoRuntimeHelper.getMeasuredBenchmarkSpeed(snapshot));
      assertTrue(KataGoRuntimeHelper.formatBenchmarkResult(restored).contains("nnMaxBatchSize=5"));
      assertTrue(KataGoRuntimeHelper.formatBenchmarkResult(restored).contains("420.0 visits/s"));

      Files.writeString(root.resolve("gtp.cfg"), "numSearchThreads=7\nnnMaxBatchSize=32\n");
      assertEquals(0.0, KataGoRuntimeHelper.getMeasuredBenchmarkSpeed(snapshot));
      assertEquals(
          result.measuredSettings,
          KataGoRuntimeHelper.getStoredBenchmarkResult(EngineThreadPolicy.findSavedEntry(entry.id))
              .measuredSettings);

      Files.delete(root.resolve("benchmark-output"));
      KataGoRuntimeHelper.runBenchmarkAndApply(env.capture(entry), null, null);
      assertFalse(
          EngineThreadPolicy.findSavedEntry(entry.id)
              .threadPolicy
              .has("katago-benchmark-measured-settings"),
          "A new result without a detailed row cannot inherit the preceding measurement"
              + " conditions");
    }
  }

  @Test
  void oldSpeedsKeepTheirRecommendationsWithoutInventingMeasurementSettings() {
    EngineData entry = new EngineData();
    entry.threadPolicy =
        new JSONObject()
            .put("katago-benchmark-threads", 10)
            .put("katago-benchmark-nn-server-threads", 2)
            .put("katago-benchmark-batch-size", 5)
            .put("katago-benchmark-visits-per-second", 386.0);
    var result = KataGoRuntimeHelper.getStoredBenchmarkResult(entry);
    assertNotNull(result);
    assertEquals(10, result.recommendedThreads);
    assertEquals(386.0, result.visitsPerSecond);
    assertNull(result.measuredSettings);
    assertFalse(result.hasMeasuredRecommendation());
    entry.threadPolicy.put(
        "katago-benchmark-measured-settings", new JSONObject().put("source", "UNKNOWN"));
    assertNull(KataGoRuntimeHelper.getStoredBenchmarkResult(entry).measuredSettings);
    JSONObject incomplete = KataGoBenchmarkSettings.threadSweep(10).toJson();
    incomplete.remove("requiresDeviceMapping");
    assertNull(KataGoBenchmarkSettings.fromJson(incomplete));
    incomplete.put("requiresDeviceMapping", "false");
    assertNull(KataGoBenchmarkSettings.fromJson(incomplete));
  }

  @ParameterizedTest
  @ValueSource(ints = {2, 4})
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void perThreadGpuAdviceCannotSupplyAnEstimateFromScalarAgreementAlone(int servers)
      throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      String output;
      try (var input =
          getClass().getResourceAsStream("/featurecat/lizzie/util/benchmark-extra-settings.txt")) {
        output = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      }
      StringBuilder deviceAdvice =
          new StringBuilder(
                  "To use this, set the following in your config:\n  numNNServerThreadsPerModel = ")
              .append(servers)
              .append('\n');
      for (int i = 0; i < servers; i++)
        deviceAdvice
            .append("  cudaDeviceToUseThread")
            .append(i)
            .append(" = ")
            .append(1 + i / 2)
            .append('\n');
      output =
          output.replace(
              "To use this, set numNNServerThreadsPerModel = 2 in your config.", deviceAdvice);
      Files.writeString(root.resolve("benchmark-output"), output);
      EngineData entry = env.entry("Explicit GPU device advice");
      entry.threadPolicy = new JSONObject().put("source", "BENCHMARK");
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      var result = KataGoRuntimeHelper.runBenchmarkAndApply(env.capture(entry), null, null);
      assertEquals(420.0, result.visitsPerSecond);
      assertTrue(result.measuredSettings.requiresDeviceMapping());
      Lizzie.config.leelazConfig =
          new JSONObject(Files.readString(root.resolve("config.txt"))).getJSONObject("leelaz");
      var saved = EngineThreadPolicy.findSavedEntry(entry.id);
      assertEquals(
          result.measuredSettings,
          KataGoRuntimeHelper.getStoredBenchmarkResult(saved).measuredSettings);
      var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(saved);
      var launch =
          featurecat.lizzie.util.katago.tuning.KataGoCommandSpec.parse(
              KataGoRuntimeHelper.applyEntryLaunchPolicy(
                  snapshot.sourceArguments, snapshot.enginePath, saved));
      assertEquals("10", launch.overrideValue("numSearchThreads").orElseThrow());
      assertEquals(
          String.valueOf(servers),
          launch.overrideValue("numNNServerThreadsPerModel").orElseThrow());
      assertEquals("5", launch.overrideValue("nnMaxBatchSize").orElseThrow());
      assertEquals(0.0, KataGoRuntimeHelper.getMeasuredBenchmarkSpeed(snapshot));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"numSearchThreads=7", "nnMaxBatchSize=32", "numNNServerThreadsPerModel=4"})
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void explicitSettingsRemainSeparateFromTheMeasuredRecommendation(String override)
      throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      try (var input =
          getClass().getResourceAsStream("/featurecat/lizzie/util/benchmark-extra-settings.txt")) {
        Files.write(root.resolve("benchmark-output"), input.readAllBytes());
      }
      EngineData entry = env.entry("Explicit setting");
      entry.commands += " -override-config " + override;
      entry.threadPolicy = new JSONObject().put("source", "BENCHMARK");
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      var result = KataGoRuntimeHelper.runBenchmarkAndApply(env.capture(entry), null, null);
      var saved = EngineThreadPolicy.findSavedEntry(entry.id);
      assertTrue(result.hasMeasuredRecommendation());
      assertEquals("", EngineThreadPolicy.environmentStatus(saved));
      assertTrue(saved.commands.contains(override));
      assertEquals(
          0.0,
          KataGoRuntimeHelper.getMeasuredBenchmarkSpeed(
              KataGoAutoSetupHelper.inspectSavedEngine(saved)));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"complete", "partial", "nonfinite"})
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void officialAppleWrapperRetainsOnlyCompleteOriginalSearchMeasurements(String row)
      throws Exception {
    var hardwareCache = KataGoRuntimeHelper.class.getDeclaredField("cachedAppleHardwareProfile");
    hardwareCache.setAccessible(true);
    Object previousHardware = hardwareCache.get(null);
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      String output;
      try (var input =
          getClass().getResourceAsStream("/featurecat/lizzie/util/benchmark-extra-settings.txt")) {
        output = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      }
      if (row.equals("partial"))
        output =
            output.replace("6 / 6 positions, visits/s = 386", "3 / 6 positions, visits/s = 386");
      if (row.equals("nonfinite")) output = output.replace("nnEvals/s = 320.0", "nnEvals/s = NaN");
      Files.writeString(root.resolve("benchmark-output"), output);
      EngineData entry = env.entry("Official wrapper");
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      var snapshot =
          KataGoAutoSetupHelper.inspectSavedEngine(EngineThreadPolicy.findSavedEntry(entry.id));
      var method =
          KataGoRuntimeHelper.class.getDeclaredMethod(
              "runOfficialAppleSiliconBenchmark",
              KataGoAutoSetupHelper.SetupSnapshot.class,
              KataGoAutoSetupHelper.ProgressListener.class,
              KataGoAutoSetupHelper.DownloadSession.class);
      method.setAccessible(true);
      var result = (KataGoRuntimeHelper.BenchmarkResult) method.invoke(null, snapshot, null, null);
      assertEquals(row.equals("complete") ? 386.0 : 0.0, result.visitsPerSecond);
      assertFalse(
          result.hasMeasuredRecommendation(),
          "The extra NN/batch recommendation is not the original search measurement");
      if (row.equals("complete")) {
        assertEquals(KataGoBenchmarkSettings.threadSweep(10), result.measuredSettings);
      } else {
        assertNull(result.measuredSettings);
      }
    } finally {
      hardwareCache.set(null, previousHardware);
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void scalarAgreementCannotReuseAGpuMeasurementForAnExplicitAneDevice() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData entry = env.entry("GPU measurement, explicit ANE launch");
      entry.commands +=
          " -override-config numSearchThreads=10,nnMaxBatchSize=5,"
              + "numNNServerThreadsPerModel=1,metalDeviceToUseModel0Thread0=100";
      var settings =
          new KataGoBenchmarkSettings(
              10, 1, 5, KataGoBenchmarkSettings.Source.EXPERIMENTAL_PROFILE);
      entry.threadPolicy =
          new JSONObject()
              .put("source", "BENCHMARK")
              .put("katago-benchmark-threads", 10)
              .put("katago-benchmark-batch-size", 5)
              .put("katago-benchmark-topology", "GPU 0")
              .put("katago-benchmark-visits-per-second", 450.0)
              .put("katago-benchmark-measured-settings", settings.toJson());
      entry.threadPolicy.put(
          "environment",
          EngineThreadPolicy.environment(KataGoAutoSetupHelper.inspectSavedEngine(entry)));
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      assertTrue(KataGoRuntimeHelper.getStoredBenchmarkResult(entry).hasMeasuredRecommendation());
      assertEquals("", EngineThreadPolicy.environmentStatus(entry));
      assertEquals(
          0.0,
          KataGoRuntimeHelper.getMeasuredBenchmarkSpeed(
              KataGoAutoSetupHelper.inspectSavedEngine(entry)));
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void benchmarkMergesOnlyFrozenEntryAndPreservesLatestChoice() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData a = env.entry("A");
      EngineData b = env.entry("B");
      Utils.saveEngineSettings(new ArrayList<>(List.of(a, b)));
      var target =
          KataGoRuntimeHelper.captureBenchmarkTarget(
              KataGoAutoSetupHelper.inspectSavedEngine(a), false);
      var result =
          KataGoRuntimeHelper.runBenchmarkAndApply(
              target,
              (status, count, total) -> {
                if (count == 90) {
                  var entries = Utils.getEngineData();
                  var moved = entries.remove(0);
                  moved.name = "renamed A";
                  entries.add(moved);
                  Utils.saveEngineSettings(entries);
                }
              },
              null);
      assertEquals(8, result.recommendedThreads);
      assertEquals(
          EngineThreadPolicy.Source.CFG,
          EngineThreadPolicy.source(EngineThreadPolicy.findSavedEntry(a.id)));
      assertEquals(
          8, EngineThreadPolicy.recommendedThreads(EngineThreadPolicy.findSavedEntry(a.id)));
      assertEquals(
          0, EngineThreadPolicy.recommendedThreads(EngineThreadPolicy.findSavedEntry(b.id)));
      assertFalse(Lizzie.config.uiConfig.has("katago-benchmark-threads"));
      EngineThreadPolicy.saveSource(a.id, EngineThreadPolicy.Source.BENCHMARK);
      var retry =
          KataGoRuntimeHelper.captureBenchmarkTarget(
              KataGoAutoSetupHelper.inspectSavedEngine(EngineThreadPolicy.findSavedEntry(a.id)),
              false);
      KataGoRuntimeHelper.runBenchmarkAndApply(
          retry,
          (status, count, total) -> {
            if (count == 90) {
              try {
                EngineThreadPolicy.saveSource(a.id, EngineThreadPolicy.Source.CFG);
              } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
              }
            }
          },
          null);
      assertEquals(
          EngineThreadPolicy.Source.CFG,
          EngineThreadPolicy.source(EngineThreadPolicy.findSavedEntry(a.id)));
      assertThrows(
          java.io.IOException.class,
          () -> KataGoRuntimeHelper.runBenchmarkAndApply(target, null, null));
      JSONObject disk = new JSONObject(Files.readString(root.resolve("config.txt")));
      Lizzie.config.leelazConfig = disk.getJSONObject("leelaz");
      assertEquals(
          8, EngineThreadPolicy.recommendedThreads(EngineThreadPolicy.findSavedEntry(a.id)));
      assertEquals("renamed A", EngineThreadPolicy.findSavedEntry(a.id).name);
      assertTrue(Files.readString(root.resolve("argv")).contains("benchmark"));
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void failedAndCancelledRerunsKeepRecommendationAndDeletedTargetsStayDeleted() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData a = env.entry("A");
      Utils.saveEngineSettings(new ArrayList<>(List.of(a)));
      KataGoRuntimeHelper.runBenchmarkAndApply(env.capture(a), null, null);
      EngineThreadPolicy.saveSource(a.id, EngineThreadPolicy.Source.BENCHMARK);
      Files.writeString(root.resolve("fail"), "yes");
      var failure =
          assertThrows(
              java.io.IOException.class,
              () -> KataGoRuntimeHelper.runBenchmarkAndApply(env.capture(a), null, null));
      assertTrue(failure.getMessage().contains("controlled failure"), failure.getMessage());
      assertEquals(
          8, EngineThreadPolicy.recommendedThreads(EngineThreadPolicy.findSavedEntry(a.id)));
      assertEquals(
          EngineThreadPolicy.Source.BENCHMARK,
          EngineThreadPolicy.source(EngineThreadPolicy.findSavedEntry(a.id)));
      Files.delete(root.resolve("fail"));
      var session = new KataGoAutoSetupHelper.DownloadSession();
      assertThrows(
          KataGoAutoSetupHelper.DownloadCancelledException.class,
          () ->
              KataGoRuntimeHelper.runBenchmarkAndApply(
                  env.capture(a),
                  (status, count, total) -> {
                    if (count == 90) session.cancel();
                  },
                  session));
      assertEquals(
          8, EngineThreadPolicy.recommendedThreads(EngineThreadPolicy.findSavedEntry(a.id)));
      var target = env.capture(a);
      assertThrows(
          java.io.IOException.class,
          () ->
              KataGoRuntimeHelper.runBenchmarkAndApply(
                  target,
                  (status, count, total) -> {
                    if (count == 90) Utils.saveEngineSettings(new ArrayList<>());
                  },
                  null));
      assertTrue(Utils.getEngineData().isEmpty());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void automaticBenchmarkSuccessRespectsSavedVisibility(boolean hidden) throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData entry = env.entry("Benchmark");
      if (hidden) entry.commands = "encryption||" + Utils.doEncrypt2(entry.commands);
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      var target = env.capture(entry);
      String backend = "custom/private-model.bin.gz";
      Files.writeString(root.resolve("benchmark-output"),
          "You are currently using the " + backend + " version of KataGo.\n"
              + "numSearchThreads = 8: (baseline) (recommended)\n");
      var result = KataGoRuntimeHelper.runBenchmarkAndApply(target, null, null);
      assertEquals(backend, result.backendLabel);
      var output = new java.io.ByteArrayOutputStream();
      var previous = System.out;
      try (var console = new java.io.PrintStream(output, true, java.nio.charset.StandardCharsets.UTF_8)) {
        System.setOut(console);
        KataGoRuntimeHelper.reportAutomaticBenchmarkSuccess("First-run KataGo benchmark", target, result);
      } finally {
        System.setOut(previous);
      }
      String log = output.toString(java.nio.charset.StandardCharsets.UTF_8);
      assertTrue(log.contains(hidden ? "numSearchThreads=8"
          : KataGoRuntimeHelper.formatBenchmarkRecommendedSettings(result)), log);
      assertEquals(!hidden, log.contains(backend), log);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void automaticBenchmarkFailureRespectsSavedVisibilityInLogAndBundle(boolean hidden)
      throws Exception {
    var hardwareCache = KataGoRuntimeHelper.class.getDeclaredField("cachedAppleHardwareProfile");
    hardwareCache.setAccessible(true);
    Object previousHardware = hardwareCache.get(null);
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData entry = env.entry("Benchmark");
      String privateModel = "PrivateBenchmarkModel.bin.gz";
      String privateDirectory = "PrivateBenchmarkEngine";
      Path executable = Files.createDirectories(root.resolve(privateDirectory)).resolve("katago");
      Files.move(env.engine, executable);
      Files.move(root.resolve("model.bin.gz"), root.resolve(privateModel));
      entry.commands =
          entry.commands.replace(env.engine.toString(), executable.toString())
              .replace("model.bin.gz", privateModel);
      if (hidden) entry.commands = "encryption||" + Utils.doEncrypt2(entry.commands);
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      var target = env.capture(entry);
      String privateText = "PrivateBenchmarkOutput";
      Files.writeString(
          executable, "#!/bin/sh\necho \"$@\"\necho " + privateText + " >&2\nexit 7\n");
      IOException error =
          assertThrows(
              IOException.class, () -> KataGoRuntimeHelper.runBenchmarkAndApply(target, null, null));
      assertTrue(error.getMessage().contains("(exit 7)"), error.getMessage());
      assertEquals(!hidden, error.getMessage().contains(privateModel), error.getMessage());
      assertEquals(!hidden, error.getMessage().contains(privateText), error.getMessage());

      LoggingRuntime runtime =
          LoggingRuntime.initialize(new WorkDirectoryResolution(root, List.of()));
      try {
        runtime.captureStandardError();
        KataGoRuntimeHelper.reportAutomaticBenchmarkFailure(
            "First-run KataGo benchmark", target.snapshot, error);
        assertThrows(
            IOException.class,
            () -> KataGoRuntimeHelper.runLayeredAppleSiliconBenchmark(target.snapshot, null, null));

        Files.writeString(executable, "#!/bin/sh\necho " + privateText + "\n");
        IOException malformed =
            assertThrows(IOException.class,
                () -> KataGoRuntimeHelper.runBenchmark(target.snapshot, null, null));
        assertEquals(!hidden, malformed.getMessage().contains(privateText), malformed.getMessage());

        assertTrue(executable.toFile().setExecutable(false));
        IOException launch =
            assertThrows(IOException.class,
                () -> KataGoRuntimeHelper.runBenchmark(target.snapshot, null, null));
        assertEquals(!hidden, launch.getMessage().contains(privateDirectory), launch.getMessage());
        assertEquals(hidden, launch.getCause() == null, launch.toString());
        if (hidden) assertTrue(launch.getMessage().contains("java.io.IOException"));
        KataGoRuntimeHelper.reportAutomaticBenchmarkFailure(
            "First-run KataGo benchmark", target.snapshot, launch);
        Files.delete(root.resolve(privateModel));
        String unavailable = KataGoRuntimeHelper.benchmarkUnavailableReason(target.snapshot);
        assertFalse(unavailable.isBlank());
        assertEquals(!hidden, unavailable.contains(privateModel), unavailable);
        if (hidden) {
          SharedDiagnosticLogs.assertAppAndBundle(
              runtime, "(exit 7): <hidden-command>", privateText, privateModel, privateDirectory);
        } else {
          SharedDiagnosticLogs.assertAppAndBundle(runtime, privateText);
        }
        String log = Files.readString(runtime.logsDirectory().resolve("app.log"));
        assertTrue(log.contains("First-run KataGo benchmark failed:"), log);
        assertTrue(log.contains("Skipping KataGo Metal candidate"), log);
      } finally {
        runtime.shutdown();
      }
    } finally {
      // The layered benchmark caches this host's probe; later tests simulate other hosts.
      hardwareCache.set(null, previousHardware);
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void resultSaveFailureLeavesPreviousRecordAndSourceIntact() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData a = env.entry("A");
      Utils.saveEngineSettings(new ArrayList<>(List.of(a)));
      KataGoRuntimeHelper.runBenchmarkAndApply(env.capture(a), null, null);
      EngineThreadPolicy.saveSource(a.id, EngineThreadPolicy.Source.BENCHMARK);
      var target = env.capture(a);
      String before = EngineThreadPolicy.findSavedEntry(a.id).threadPolicy.toString();
      Files.move(root.resolve("config.txt"), root.resolve("valid-config"));
      Files.createDirectory(root.resolve("config.txt"));
      Files.writeString(root.resolve("config.txt/occupied"), "occupied");
      assertThrows(
          java.io.IOException.class,
          () -> KataGoRuntimeHelper.runBenchmarkAndApply(target, null, null));
      assertEquals(before, EngineThreadPolicy.findSavedEntry(a.id).threadPolicy.toString());
      assertEquals(
          before,
          new JSONObject(Files.readString(root.resolve("valid-config")))
              .getJSONObject("leelaz")
              .getJSONArray("engine-settings-list")
              .getJSONObject(0)
              .getJSONObject("threadPolicy")
              .toString());
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void changedEnvironmentRetainsRecommendationWhileNewSetupHonorsSourceRevision() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData a = env.entry("A");
      a.threadPolicy =
          new JSONObject().put("source", "CFG").put("sourceRevision", 0).put("initialSetup", true);
      Utils.saveEngineSettings(new ArrayList<>(List.of(a)));
      var target =
          KataGoRuntimeHelper.captureBenchmarkTarget(
              KataGoAutoSetupHelper.inspectSavedEngine(a), true);
      EngineThreadPolicy.saveSource(a.id, EngineThreadPolicy.Source.CFG);
      KataGoRuntimeHelper.runBenchmarkAndApply(target, null, null);
      assertEquals(
          EngineThreadPolicy.Source.CFG,
          EngineThreadPolicy.source(EngineThreadPolicy.findSavedEntry(a.id)));
      Files.writeString(root.resolve("gtp.cfg"), "numSearchThreads=3\n# changed environment");
      EngineData stored = EngineThreadPolicy.findSavedEntry(a.id);
      assertEquals(
          EngineThreadPolicy.message("environmentChanged"),
          EngineThreadPolicy.environmentStatus(stored));
      stored = EngineThreadPolicy.saveSource(a.id, EngineThreadPolicy.Source.BENCHMARK);
      var launch =
          KataGoRuntimeHelper.applyEntryLaunchPolicy(
              Utils.splitCommand(stored.commands), env.engine, stored);
      assertTrue(String.join(" ", launch).contains("numSearchThreads=8"));
      Files.delete(root.resolve("model.bin.gz"));
      assertEquals(
          EngineThreadPolicy.message("environmentUnknown"),
          EngineThreadPolicy.environmentStatus(stored));
      assertEquals(8, EngineThreadPolicy.recommendedThreads(stored));
    }
  }

  @Test
  void attributableLegacyResultMigratesOnceAndKeepsExistingPolicy() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      Files.writeString(root.resolve("analysis.cfg"), "numSearchThreads=3");
      EngineData a = env.entry("A");
      var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(a);
      StringBuilder legacySignature = new StringBuilder();
      for (Path path :
          new Path[] {
            snapshot.enginePath,
            snapshot.gtpConfigPath,
            snapshot.analysisConfigPath,
            snapshot.activeWeightPath
          }) {
        if (path == null) legacySignature.append("|missing");
        else {
          legacySignature.append('|').append(path.toAbsolutePath().normalize());
          if (Files.exists(path))
            legacySignature
                .append(':')
                .append(Files.size(path))
                .append(':')
                .append(Files.getLastModifiedTime(path).toMillis());
          else legacySignature.append(":0:0");
        }
      }
      Lizzie.config
          .uiConfig
          .put("katago-benchmark-threads", 6)
          .put("katago-benchmark-signature", legacySignature.toString())
          .put("autoload-kata-engine-threads", true);
      Lizzie.config.leelazConfig.put(
          "engine-settings-list", new org.json.JSONArray().put(Utils.engineDataToJson(a)));
      EngineData migrated = Utils.normalizeEngineSettings().get(0);
      assertEquals(6, EngineThreadPolicy.recommendedThreads(migrated));
      assertEquals(EngineThreadPolicy.Source.BENCHMARK, EngineThreadPolicy.source(migrated));
      EngineThreadPolicy.saveSource(migrated.id, EngineThreadPolicy.Source.CFG);
      Lizzie.config.uiConfig.put("katago-benchmark-threads", 12);
      var reloaded = Utils.getEngineData().get(0);
      assertEquals(migrated.id, reloaded.id);
      assertEquals(6, EngineThreadPolicy.recommendedThreads(reloaded));
      assertEquals(EngineThreadPolicy.Source.CFG, EngineThreadPolicy.source(reloaded));
    }
  }

  @Test
  void unownedLegacyManualValueDoesNotBecomeBenchmarkHistory() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData a = env.entry("A");
      EngineData b = env.entry("B");
      Lizzie.config
          .uiConfig
          .put("txt-kata-engine-threads", "12")
          .put("autoload-kata-engine-threads", true);
      Lizzie.config.leelazConfig.put(
          "engine-settings-list",
          new org.json.JSONArray().put(Utils.engineDataToJson(a)).put(Utils.engineDataToJson(b)));
      for (EngineData migrated : Utils.normalizeEngineSettings()) {
        assertEquals(EngineThreadPolicy.Source.CFG, EngineThreadPolicy.source(migrated));
        assertEquals(0, EngineThreadPolicy.recommendedThreads(migrated));
      }
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void explicitNewSetupEnablesOnlyItsFirstSuccessfulRecommendation() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      var snapshot =
          KataGoAutoSetupHelper.inspectSelectedLocalKataGo(
                  env.engine, root.resolve("gtp.cfg"), root.resolve("model.bin.gz"))
              .toSnapshot();
      Files.writeString(root.resolve("analysis.cfg"), "numSearchThreads=3");
      snapshot =
          KataGoAutoSetupHelper.inspectSelectedLocalKataGo(
                  env.engine, root.resolve("gtp.cfg"), root.resolve("model.bin.gz"))
              .toSnapshot();
      var setup = KataGoAutoSetupHelper.applyAutoSetup(snapshot, false);
      assertTrue(setup.createdEngine);
      var target = KataGoRuntimeHelper.captureBenchmarkTarget(setup.snapshot, true);
      KataGoRuntimeHelper.runBenchmarkAndApply(target, null, null);
      assertEquals(
          EngineThreadPolicy.Source.BENCHMARK,
          EngineThreadPolicy.source(EngineThreadPolicy.findSavedEntry(target.entryId)));
      EngineThreadPolicy.saveSource(target.entryId, EngineThreadPolicy.Source.CFG);
      KataGoRuntimeHelper.runBenchmarkAndApply(
          KataGoRuntimeHelper.captureBenchmarkTarget(setup.snapshot, true), null, null);
      assertEquals(
          EngineThreadPolicy.Source.CFG,
          EngineThreadPolicy.source(EngineThreadPolicy.findSavedEntry(target.entryId)));
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void missingExplicitRelativeConfigDoesNotUseAnEngineDirectorySubstitute() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      Path engineDir = Files.createDirectories(root.resolve("other engine"));
      Path executable = Files.copy(env.engine, engineDir.resolve("katago"));
      assertTrue(executable.toFile().setExecutable(true));
      Files.writeString(engineDir.resolve("missing.cfg"), "numSearchThreads=3");
      EngineData entry = env.entry("Explicit missing cfg");
      entry.commands =
          "\""
              + executable
              + "\" gtp -config missing.cfg -model \""
              + root.resolve("model.bin.gz")
              + "\"";
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      java.io.IOException failure =
          assertThrows(
              java.io.IOException.class,
              () -> {
                var target = env.capture(entry);
                KataGoRuntimeHelper.runBenchmarkAndApply(target, null, null);
              });
      assertTrue(failure.getMessage().contains("missing.cfg"), failure.getMessage());
      assertEquals(
          0, EngineThreadPolicy.recommendedThreads(EngineThreadPolicy.findSavedEntry(entry.id)));
      assertFalse(Files.exists(engineDir.resolve("argv")));
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void encryptedCustomCommandKeepsConfigLayersOverridesAndWorkingDirectory() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      Path config = Files.writeString(root.resolve("custom settings.cfg"), "numSearchThreads=2");
      Path layer = Files.writeString(root.resolve("device settings.cfg"), "nnMaxBatchSize=16");
      Path model = Files.writeString(root.resolve("custom model.bin.gz"), "fixture model");
      EngineData entry = env.entry("Custom target");
      String raw =
          "\""
              + env.engine
              + "\" gtp --config=\""
              + config
              + "\" -config \""
              + layer
              + "\" --model=\""
              + model
              + "\" --override-config=\"numSearchThreads=12,nnMaxBatchSize=24,homeDataDir=custom-home\"";
      entry.commands = "encryption||" + Utils.doEncrypt2(raw);
      String savedCommand = entry.commands;
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      KataGoRuntimeHelper.runBenchmarkAndApply(env.capture(entry), null, null);
      List<String> actual = Files.readAllLines(root.resolve("argv"));
      assertEquals("benchmark", actual.get(0));
      assertEquals(
          List.of(config.toString(), layer.toString()),
          java.util.stream.IntStream.range(0, actual.size() - 1)
              .filter(i -> actual.get(i).equals("-config"))
              .mapToObj(i -> actual.get(i + 1))
              .toList());
      assertEquals(model.toString(), actual.get(actual.indexOf("-model") + 1));
      var overrides =
          featurecat.lizzie.util.katago.tuning.KataGoCommandSpec.parse(actual).effectiveOverrides();
      assertFalse(overrides.containsKey("numSearchThreads"));
      assertEquals("24", overrides.get("nnMaxBatchSize"));
      assertEquals("custom-home", overrides.get("homeDataDir"));
      assertEquals(root.toString(), Files.readString(root.resolve("cwd")));
      EngineData saved = EngineThreadPolicy.findSavedEntry(entry.id);
      assertEquals(savedCommand, saved.commands);
      assertEquals(EngineThreadPolicy.Source.CFG, EngineThreadPolicy.source(saved));
      assertEquals(8, EngineThreadPolicy.recommendedThreads(saved));
      assertEquals("numSearchThreads=2", Files.readString(config));
      assertFalse(Files.exists(root.resolve("analysis.cfg")));
      Files.writeString(layer, "nnMaxBatchSize=32\n# changed environment");
      assertEquals(
          EngineThreadPolicy.message("environmentChanged"),
          EngineThreadPolicy.environmentStatus(saved));
      assertEquals(8, EngineThreadPolicy.recommendedThreads(saved));
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void unsuccessfulBenchmarkOutputRetainsItsActualFailureReason() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData entry = env.entry("Failed output target");
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      KataGoRuntimeHelper.runBenchmarkAndApply(env.capture(entry), null, null);
      Files.writeString(
          env.engine,
          "#!/usr/bin/python3\nprint('ERROR: failed to load model: fixture-device-error')\n");
      java.io.IOException failure =
          assertThrows(
              java.io.IOException.class,
              () -> KataGoRuntimeHelper.runBenchmarkAndApply(env.capture(entry), null, null));
      assertTrue(failure.getMessage().contains("fixture-device-error"), failure.getMessage());
      assertEquals(
          8, EngineThreadPolicy.recommendedThreads(EngineThreadPolicy.findSavedEntry(entry.id)));
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void completedOpenClTuningMayRejectCandidatesButUnfinishedOrFatalRunsCannotCommit()
      throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData entry = env.entry("First OpenCL benchmark");
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      String tuning =
          "Beginning GPU tuning for NVIDIA GeForce RTX 5070 Ti Laptop GPU modelVersion 15 channels"
              + " 512\n"
              + "ERROR: Could not find any configuration that worked\n"
              + "FP16 tensor core tuning failed for 1x1 convs\n";
      String recommendation = "numSearchThreads = 12: +82 Elo (recommended)\n";
      Files.writeString(
          env.engine,
          "#!/usr/bin/python3\nprint("
              + JSONObject.quote(tuning + "Done tuning\n" + recommendation)
              + ")\n");
      var result = KataGoRuntimeHelper.runBenchmarkAndApply(env.capture(entry), null, null);
      assertEquals(12, result.recommendedThreads);
      for (String failed :
          List.of(
              tuning + recommendation,
              tuning + "ERROR: fatal error\nDone tuning\n" + recommendation,
              tuning + "Done tuning\nFATAL: uncaught exception\n" + recommendation)) {
        Files.writeString(
            env.engine, "#!/usr/bin/python3\nprint(" + JSONObject.quote(failed) + ")\n");
        assertThrows(
            java.io.IOException.class,
            () -> KataGoRuntimeHelper.runBenchmarkAndApply(env.capture(entry), null, null));
        assertEquals(
            12, EngineThreadPolicy.recommendedThreads(EngineThreadPolicy.findSavedEntry(entry.id)));
      }
    }
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void discoveredRelativeCommandRemainsAvailableAndRunsItsSavedInputs() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      Files.writeString(root.resolve("analysis.cfg"), "numAnalysisThreads=1");
      EngineData entry = env.entry("Existing relative command");
      entry.commands =
          "\""
              + env.engine
              + "\" gtp -config gtp.cfg -model \""
              + root.resolve("model.bin.gz")
              + "\"";
      entry.isDefault = true;
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));
      var discovered = KataGoAutoSetupHelper.inspectLocalSetup();
      assertEquals("", KataGoRuntimeHelper.benchmarkUnavailableReason(discovered));
      var target = KataGoRuntimeHelper.captureBenchmarkTarget(discovered, false);
      KataGoRuntimeHelper.runBenchmarkAndApply(target, null, null);
      assertEquals(
          8, EngineThreadPolicy.recommendedThreads(EngineThreadPolicy.findSavedEntry(entry.id)));
      List<String> arguments = Files.readAllLines(root.resolve("argv"));
      assertEquals(
          root.resolve("gtp.cfg").toString(), arguments.get(arguments.indexOf("-config") + 1));
    }
  }

  @Test
  void fusedFfnOffSwitchEntersTheBenchmarkEnvironmentOnlyWhenSet() throws Exception {
    Config previous = Lizzie.config;
    try {
      Lizzie.config = ConfigTestHelper.createForTests(root);
      Lizzie.config.config = new JSONObject();
      Lizzie.config.uiConfig = new JSONObject();
      Lizzie.config.leelazConfig = new JSONObject();
      Path engine = root.resolve("engines/katago/windows-x64-nvidia/katago.exe");
      Files.createDirectories(engine.getParent());
      Files.writeString(engine, "engine");
      Files.writeString(root.resolve("gtp.cfg"), "numSearchThreads=3");
      Files.writeString(root.resolve("model.bin.gz"), "fixture model");
      EngineData entry = new EngineData();
      entry.commands =
          "\""
              + engine
              + "\" gtp -config \""
              + root.resolve("gtp.cfg")
              + "\" -model \""
              + root.resolve("model.bin.gz")
              + "\"";
      entry.name = "Bundled CUDA";
      entry.width = entry.height = 19;

      JSONObject recorded =
          EngineThreadPolicy.environment(KataGoAutoSetupHelper.inspectSavedEngine(entry));
      assertFalse(recorded.has("cudaKernelOptions"));
      entry.threadPolicy =
          new JSONObject()
              .put("source", "BENCHMARK")
              .put("katago-benchmark-threads", 10)
              .put("katago-benchmark-visits-per-second", 450.0)
              .put("environment", recorded);
      assertEquals("", EngineThreadPolicy.environmentStatus(entry));

      Lizzie.config.katagoCudaFusedFfnDisabled = true;
      JSONObject fusedOff =
          EngineThreadPolicy.environment(KataGoAutoSetupHelper.inspectSavedEngine(entry));
      assertEquals(
          "false", fusedOff.getJSONObject("cudaKernelOptions").getString("cudaUseFusedFFN"));
      assertEquals(
          EngineThreadPolicy.message("environmentChanged"),
          EngineThreadPolicy.environmentStatus(entry));

      entry.commands += " -override-config cudaUseFusedFFN=false";
      assertFalse(
          EngineThreadPolicy.environment(KataGoAutoSetupHelper.inspectSavedEngine(entry))
              .has("cudaKernelOptions"));
    } finally {
      Lizzie.config = previous;
    }
  }

  @Test
  void savedSpeedRecordsTheInt8LaunchKeysAndNoticesWhenTheyChange() throws Exception {
    Config previous = Lizzie.config;
    try {
      Lizzie.config = ConfigTestHelper.createForTests(root);
      Lizzie.config.config = new JSONObject();
      Lizzie.config.uiConfig = new JSONObject();
      Lizzie.config.leelazConfig = new JSONObject();
      Path engine = root.resolve("engines/katago/windows-x64-nvidia/katago.exe");
      Files.createDirectories(engine.getParent());
      Files.writeString(engine, "engine");
      Files.writeString(root.resolve("gtp.cfg"), "numSearchThreads=3");
      Files.writeString(root.resolve("model.bin.gz"), "fixture model");
      EngineData entry = new EngineData();
      entry.commands =
          "\""
              + engine
              + "\" gtp -config \""
              + root.resolve("gtp.cfg")
              + "\" -model \""
              + root.resolve("model.bin.gz")
              + "\"";
      entry.name = "Bundled CUDA";
      entry.width = entry.height = 19;
      var plain = new featurecat.lizzie.util.katago.CudaKernelOptions.Choice(false);
      var int8On =
          new featurecat.lizzie.util.katago.CudaKernelOptions.Choice(
              false, true, false, featurecat.lizzie.util.katago.CudaKernelOptions.Int8Decision.ACTIVE);
      var int8GraphsOff =
          new featurecat.lizzie.util.katago.CudaKernelOptions.Choice(
              false, true, true, featurecat.lizzie.util.katago.CudaKernelOptions.Int8Decision.ACTIVE);
      var blocked =
          new featurecat.lizzie.util.katago.CudaKernelOptions.Choice(
              false, true, true, featurecat.lizzie.util.katago.CudaKernelOptions.Int8Decision.OFF_DRIVER);
      var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(entry);

      assertFalse(EngineThreadPolicy.environment(snapshot, blocked).has("cudaKernelOptions"));
      JSONObject on = EngineThreadPolicy.environment(snapshot, int8On);
      assertEquals("true", on.getJSONObject("cudaKernelOptions").getString("cudaUseInt8"));
      assertFalse(on.getJSONObject("cudaKernelOptions").has("cudaUseCudaGraphs"));
      assertEquals(
          "false",
          EngineThreadPolicy.environment(snapshot, int8GraphsOff)
              .getJSONObject("cudaKernelOptions")
              .getString("cudaUseCudaGraphs"));

      entry.threadPolicy =
          new JSONObject()
              .put("source", "BENCHMARK")
              .put("katago-benchmark-threads", 10)
              .put("katago-benchmark-visits-per-second", 450.0)
              .put("environment", on);
      assertEquals("", EngineThreadPolicy.environmentStatus(entry, int8On));
      for (var other : List.of(plain, int8GraphsOff, blocked)) {
        assertEquals(
            EngineThreadPolicy.message("environmentChanged"),
            EngineThreadPolicy.environmentStatus(entry, other),
            other.toString());
      }
    } finally {
      Lizzie.config = previous;
    }
  }

  @Test
  void launchPolicyChecksSavedGpuSettingsAgainstTheKernelChoiceOfTheLaunch() throws Exception {
    Config previous = Lizzie.config;
    try {
      Lizzie.config = ConfigTestHelper.createForTests(root);
      Lizzie.config.config = new JSONObject();
      Lizzie.config.uiConfig = new JSONObject();
      Lizzie.config.leelazConfig = new JSONObject();
      Path engine = root.resolve("engines/katago/windows-x64-nvidia/katago.exe");
      Files.createDirectories(engine.getParent());
      Files.writeString(engine, "engine");
      Files.writeString(root.resolve("gtp.cfg"), "numSearchThreads=3");
      Files.writeString(root.resolve("model.bin.gz"), "fixture model");
      EngineData entry = new EngineData();
      entry.commands =
          "\""
              + engine
              + "\" gtp -config \""
              + root.resolve("gtp.cfg")
              + "\" -model \""
              + root.resolve("model.bin.gz")
              + "\"";
      entry.name = "Bundled CUDA";
      entry.width = entry.height = 19;
      var off = new featurecat.lizzie.util.katago.CudaKernelOptions.Choice(true);
      var kept = new featurecat.lizzie.util.katago.CudaKernelOptions.Choice(false);
      entry.threadPolicy =
          new JSONObject()
              .put("source", "BENCHMARK")
              .put("katago-benchmark-threads", 10)
              .put("katago-benchmark-nn-server-threads", 2)
              .put("katago-benchmark-visits-per-second", 450.0)
              .put(
                  "environment",
                  EngineThreadPolicy.environment(
                      KataGoAutoSetupHelper.inspectSavedEngine(entry), off));
      List<String> command = Utils.splitCommand(entry.commands);

      // The saved switch now says otherwise; each launch is judged by the choice it fixed.
      Lizzie.config.katagoCudaFusedFfnDisabled = false;
      assertEquals("", EngineThreadPolicy.environmentStatus(entry, off));
      assertEquals(
          EngineThreadPolicy.message("environmentChanged"),
          EngineThreadPolicy.environmentStatus(entry, kept));
      assertEquals(
          java.util.Optional.of("2"),
          featurecat.lizzie.util.katago.tuning.KataGoCommandSpec.parse(
                  KataGoRuntimeHelper.applyEntryLaunchPolicy(command, engine, entry, off))
              .overrideValue("numNNServerThreadsPerModel"));
      assertEquals(
          java.util.Optional.empty(),
          featurecat.lizzie.util.katago.tuning.KataGoCommandSpec.parse(
                  KataGoRuntimeHelper.applyEntryLaunchPolicy(command, engine, entry, kept))
              .overrideValue("numNNServerThreadsPerModel"));
    } finally {
      Lizzie.config = previous;
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  void int8LaunchRunsOneServerThreadPerGpuAndKeepsTheSavedCount(int gpus) throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      // KataGo recommends twice the one thread per GPU that the config sets.
      String config = gpus == 1 ? "numSearchThreads=3\n" : TWO_GPU_CONFIG;
      EngineData entry = env.bundledCudaEntry(config, "");
      env.saveResult(entry, 2 * gpus, 5, INT8);

      KataGoCommandSpec launch = env.launch(entry, INT8);

      assertEquals(Optional.of("true"), launch.overrideValue("cudaUseInt8"));
      assertEquals(gpus, serverThreads(launch, config));
      assertEquals(Optional.of("10"), launch.overrideValue("numSearchThreads"));
      // The batch size was measured with two server threads per GPU.
      assertEquals(Optional.empty(), launch.overrideValue("nnMaxBatchSize"));
      assertEquals(2 * gpus, entry.threadPolicy.getInt("katago-benchmark-nn-server-threads"));
      assertEquals(5, entry.threadPolicy.getInt("katago-benchmark-batch-size"));
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  void launchWithoutInt8KeepsTheSavedServerThreadsToTheLetter(int gpus) throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData entry =
          env.bundledCudaEntry(gpus == 1 ? "numSearchThreads=3\n" : TWO_GPU_CONFIG, "");
      List<String> arguments =
          KataGoAutoSetupHelper.inspectSavedEngine(entry).sourceArguments;
      List<String> expected = new ArrayList<>(arguments);
      expected.addAll(
          List.of(
              "-override-config",
              "nnMaxBatchSize=5,numNNServerThreadsPerModel=" + 2 * gpus + ",numSearchThreads=10"));
      // The opt-in is off, or it is on and a check blocked INT8.
      for (Choice choice : List.of(new Choice(false), INT8.withInt8(Int8Decision.OFF_DRIVER))) {
        env.saveResult(entry, 2 * gpus, 5, choice);
        assertEquals(
            expected,
            KataGoRuntimeHelper.applyEntryLaunchPolicy(arguments, env.bundled, entry, choice),
            choice.toString());
      }
    }
  }

  @Test
  void serverThreadsTypedIntoTheCommandStayWithInt8() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData entry =
          env.bundledCudaEntry(
              "numSearchThreads=3\n", " -override-config numNNServerThreadsPerModel=2");
      env.saveResult(entry, 4, 0, INT8);

      KataGoCommandSpec launch = env.launch(entry, INT8);

      assertEquals(Optional.of("true"), launch.overrideValue("cudaUseInt8"));
      assertEquals(Optional.of("2"), launch.overrideValue("numNNServerThreadsPerModel"));
    }
  }

  @Test
  void batchSizeMeasuredWithOneServerThreadPerGpuIsUsedWithInt8() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      EngineData entry = env.bundledCudaEntry("numSearchThreads=3\n", "");
      env.saveResult(entry, 0, 5, INT8);

      KataGoCommandSpec launch = env.launch(entry, INT8);

      assertEquals(Optional.of("5"), launch.overrideValue("nnMaxBatchSize"));
      assertEquals(Optional.empty(), launch.overrideValue("numNNServerThreadsPerModel"));
    }
  }

  /** The count KataGo runs: the override, else the config file, else one. */
  private static int serverThreads(KataGoCommandSpec launch, String config) {
    return Integer.parseInt(
        launch
            .overrideValue("numNNServerThreadsPerModel")
            .orElseGet(
                () ->
                    config
                        .lines()
                        .filter(line -> line.startsWith("numNNServerThreadsPerModel="))
                        .map(line -> line.substring(line.indexOf('=') + 1))
                        .findFirst()
                        .orElse("1")));
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
  void benchmarkRunsAndRecordsTheKernelChoiceItCapturedAtTheStart() throws Exception {
    try (BenchmarkEnvironment env = new BenchmarkEnvironment()) {
      Path bundled = root.resolve("engines/katago/windows-x64-nvidia/katago.exe");
      Files.createDirectories(bundled.getParent());
      Files.copy(env.engine, bundled);
      assertTrue(bundled.toFile().setExecutable(true));
      EngineData entry = env.entry("Bundled CUDA");
      entry.commands = entry.commands.replace(env.engine.toString(), bundled.toString());
      Utils.saveEngineSettings(new ArrayList<>(List.of(entry)));

      Lizzie.config.katagoCudaFusedFfnDisabled = true;
      var target = env.capture(entry);
      // KataGo Auto Setup turns the switch back on while this benchmark waits to start.
      Lizzie.config.katagoCudaFusedFfnDisabled = false;
      KataGoRuntimeHelper.runBenchmarkAndApply(target, null, null);

      List<String> arguments = Files.readAllLines(bundled.resolveSibling("argv"));
      assertEquals(
          java.util.Optional.of("false"),
          featurecat.lizzie.util.katago.tuning.KataGoCommandSpec.parse(
                  prepend(bundled.toString(), arguments))
              .overrideValue("cudaUseFusedFFN"));
      EngineData saved = EngineThreadPolicy.findSavedEntry(entry.id);
      assertEquals(
          "false",
          saved
              .threadPolicy
              .getJSONObject("environment")
              .getJSONObject("cudaKernelOptions")
              .getString("cudaUseFusedFFN"));
      assertEquals(
          EngineThreadPolicy.message("environmentChanged"),
          EngineThreadPolicy.environmentStatus(saved));
      Lizzie.config.katagoCudaFusedFfnDisabled = true;
      assertEquals("", EngineThreadPolicy.environmentStatus(saved));
    }
  }

  private static List<String> prepend(String first, List<String> rest) {
    List<String> command = new ArrayList<>(List.of(first));
    command.addAll(rest);
    return command;
  }

  private final class BenchmarkEnvironment implements AutoCloseable {
    private final Config previous = Lizzie.config;
    private final featurecat.lizzie.analysis.EngineManager previousManager = Lizzie.engineManager;
    private final Path engine;
    private final Path bundled = root.resolve("engines/katago/windows-x64-nvidia/katago.exe");

    private BenchmarkEnvironment() throws Exception {
      Lizzie.config = ConfigTestHelper.createForTests(root);
      Lizzie.config.config = new JSONObject();
      Lizzie.config.uiConfig = new JSONObject();
      Lizzie.config.leelazConfig = new JSONObject();
      Lizzie.engineManager = null;
      engine =
          Files.writeString(
              root.resolve("katago"),
              """
              #!/usr/bin/python3
              import pathlib,sys
              root=pathlib.Path(__file__).parent
              (root/'argv').write_text('\\n'.join(sys.argv[1:]))
              (root/'cwd').write_text(str(pathlib.Path.cwd()))
              if (root/'fail').exists():
                  print('controlled failure',flush=True)
                  sys.exit(7)
              if (root/'benchmark-output').exists():
                  print((root/'benchmark-output').read_text(),flush=True)
              else:
                  print('numSearchThreads = 8: (baseline) (recommended)',flush=True)
              """);
      assertTrue(engine.toFile().setExecutable(true));
      Files.writeString(root.resolve("gtp.cfg"), "numSearchThreads=3");
      Files.writeString(root.resolve("model.bin.gz"), "fixture model");
    }

    private EngineData entry(String name) {
      EngineData entry = new EngineData();
      entry.commands =
          "\""
              + engine
              + "\" gtp -config \""
              + root.resolve("gtp.cfg")
              + "\" -model \""
              + root.resolve("model.bin.gz")
              + "\"";
      entry.name = name;
      entry.width = entry.height = 19;
      return entry;
    }

    private EngineData bundledCudaEntry(String config, String typed) throws Exception {
      Files.createDirectories(bundled.getParent());
      Files.writeString(bundled, "not run");
      Files.writeString(root.resolve("gtp.cfg"), config);
      EngineData entry = entry("Bundled CUDA");
      entry.commands = entry.commands.replace(engine.toString(), bundled.toString()) + typed;
      return entry;
    }

    private void saveResult(EngineData entry, int servers, int batch, Choice measuredWith)
        throws Exception {
      entry.threadPolicy =
          new JSONObject()
              .put("source", "BENCHMARK")
              .put("katago-benchmark-threads", 10)
              .put("katago-benchmark-nn-server-threads", servers)
              .put("katago-benchmark-batch-size", batch)
              .put(
                  "environment",
                  EngineThreadPolicy.environment(
                      KataGoAutoSetupHelper.inspectSavedEngine(entry), measuredWith));
    }

    /** The command of a main engine start, built in the order Leelaz builds it. */
    private KataGoCommandSpec launch(EngineData entry, Choice choice) {
      List<String> prepared =
          KataGoRuntimeHelper.prepareBundledLaunchCommand(
              KataGoAutoSetupHelper.inspectSavedEngine(entry).sourceArguments,
              bundled,
              KataGoRuntimeHelper.LaunchPurpose.MAIN_GTP,
              featurecat.lizzie.analysis.EngineCommandVisibility.VISIBLE,
              choice);
      return KataGoCommandSpec.parse(
          KataGoRuntimeHelper.applyEntryLaunchPolicy(prepared, bundled, entry, choice));
    }

    private KataGoRuntimeHelper.BenchmarkTarget capture(EngineData entry) throws Exception {
      return KataGoRuntimeHelper.captureBenchmarkTarget(
          KataGoAutoSetupHelper.inspectSavedEngine(EngineThreadPolicy.findSavedEntry(entry.id)),
          false);
    }

    @Override
    public void close() {
      Lizzie.config = previous;
      Lizzie.engineManager = previousManager;
    }
  }
}
