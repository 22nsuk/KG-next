package featurecat.lizzie.util;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.util.katago.tuning.KataGoMeasuredFingerprint;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KataGoMeasuredFingerprintTest {
  @TempDir Path directory;

  @Test
  void preservedSizeAndTimestampModelReplacementChangesContentIdentity() throws Exception {
    EngineData entry = entry();
    var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(entry);
    var before = KataGoMeasuredFingerprint.capture(snapshot, gpu());
    var modified = Files.getLastModifiedTime(snapshot.activeWeightPath);
    Files.writeString(snapshot.activeWeightPath, "model B");
    Files.setLastModifiedTime(snapshot.activeWeightPath, modified);
    var after = KataGoMeasuredFingerprint.capture(snapshot, gpu());
    assertNotEquals(before.getString("modelSha256"), after.getString("modelSha256"));
  }

  @Test
  void recursiveIncludesAreHashedAndUnsupportedOrRepeatedDirectivesFailClosed() throws Exception {
    EngineData entry = entry();
    Files.writeString(directory.resolve("gtp.cfg"), "@include 'child.cfg'\nnumSearchThreads=8");
    Files.writeString(directory.resolve("child.cfg"), "@include = grand.cfg\n");
    Files.writeString(directory.resolve("grand.cfg"), "rules=chinese");
    var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(entry);
    var before = KataGoMeasuredFingerprint.capture(snapshot, gpu());
    assertEquals(2, before.getJSONArray("configIncludes").length());
    Files.writeString(directory.resolve("grand.cfg"), "rules=japanese");
    var after = KataGoMeasuredFingerprint.capture(snapshot, gpu());
    assertNotEquals(
        before.getJSONArray("configIncludes").toString(),
        after.getJSONArray("configIncludes").toString());
    Files.writeString(directory.resolve("grand.cfg"), "@include child.cfg");
    assertThrows(
        java.io.IOException.class, () -> KataGoMeasuredFingerprint.capture(snapshot, gpu()));
    Files.writeString(directory.resolve("grand.cfg"), "@unsupported child.cfg");
    assertThrows(
        java.io.IOException.class, () -> KataGoMeasuredFingerprint.capture(snapshot, gpu()));
  }

  @Test
  void includeOfALinkedConfigIsTheFileKataGoReads() throws Exception {
    // KataGo resolves an include from the directory of the path it opened the file by, so a
    // config linked into another folder includes that folder's file, not its target's neighbour.
    Path shared = Files.createDirectories(directory.resolve("shared"));
    Path target = Files.writeString(shared.resolve("gtp.cfg"), "@include child.cfg\n");
    Files.writeString(shared.resolve("child.cfg"), "rules=chinese");
    Path profile = Files.createDirectories(directory.resolve("profile"));
    Path child = Files.writeString(profile.resolve("child.cfg"), "rules=japanese");
    Path link = profile.resolve("gtp.cfg");
    try {
      Files.createSymbolicLink(link, target);
    } catch (UnsupportedOperationException | java.io.IOException | SecurityException unavailable) {
      Assumptions.assumeTrue(false, "Symbolic links cannot be made here: " + unavailable);
    }

    assertEquals(
        List.of(target.toRealPath(), child.toRealPath()),
        KataGoMeasuredFingerprint.configFiles(List.of(link), () -> false));
    // Opened by its own path, the same file includes its own neighbour.
    assertEquals(
        List.of(target.toRealPath(), shared.resolve("child.cfg").toRealPath()),
        KataGoMeasuredFingerprint.configFiles(List.of(target), () -> false));
  }

  @Test
  void commandSemanticsBindNonTuningOverridesAndRejectUnknownInputs() throws Exception {
    EngineData entry = entry();
    entry.commands += " -override-config rules=chinese,numSearchThreads=8,nnMaxBatchSize=16";
    var first =
        KataGoMeasuredFingerprint.capture(KataGoAutoSetupHelper.inspectSavedEngine(entry), gpu());
    assertEquals("chinese", first.getJSONObject("commandSemantics").getString("rules"));
    assertFalse(first.getJSONObject("commandSemantics").has("numSearchThreads"));
    entry.commands += " -override-config numSearchThreads=16,nnMaxBatchSize=32";
    assertTrue(
        first.similar(
            KataGoMeasuredFingerprint.capture(
                KataGoAutoSetupHelper.inspectSavedEngine(entry), gpu())));
    entry.commands += " -unmeasured-input other.bin";
    assertThrows(
        java.io.IOException.class,
        () ->
            KataGoMeasuredFingerprint.capture(
                KataGoAutoSetupHelper.inspectSavedEngine(entry), gpu()));
  }

  @Test
  void eventThreadCannotPerformModelHashing() throws Exception {
    var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(entry());
    SwingUtilities.invokeAndWait(
        () ->
            assertThrows(
                java.io.IOException.class,
                () -> KataGoMeasuredFingerprint.capture(snapshot, gpu())));
  }

  @Test
  void effectiveLaunchSettingsRemainPartOfIdentityIncludingBudgetAndPvLength() throws Exception {
    var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(entry());
    var command = new java.util.ArrayList<>(snapshot.sourceArguments);
    command.add("-override-config");
    command.add("analysisPVLen=100,maxVisits=5000,numNNServerThreadsPerModel=2,homeDataDir=cache");
    var fingerprint = KataGoMeasuredFingerprint.capture(snapshot, gpu(), command);
    var semantics = fingerprint.getJSONObject("commandSemantics");
    assertEquals("100", semantics.getString("analysisPVLen"));
    assertEquals("5000", semantics.getString("maxVisits"));
    assertEquals("2", semantics.getString("numNNServerThreadsPerModel"));
    assertFalse(semantics.has("homeDataDir"));
    assertFalse(fingerprint.similar(KataGoMeasuredFingerprint.capture(snapshot, gpu())));
  }

  @Test
  void captureChecksCancellationBetweenChunksOfEveryArtifact() throws Exception {
    var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(entry());
    Path config = directory.resolve("gtp.cfg");
    Path included = Files.writeString(directory.resolve("child.cfg"), "rules=chinese");
    Files.writeString(config, "@include child.cfg\nnumSearchThreads=8");
    for (Path artifact :
        List.of(snapshot.enginePath, snapshot.activeWeightPath, config, included)) {
      AtomicInteger smallFileChecks = new AtomicInteger();
      var expected = KataGoMeasuredFingerprint.capture(snapshot, gpu());
      var actual =
          KataGoMeasuredFingerprint.capture(
              snapshot, gpu(), snapshot.sourceArguments,
              () -> { smallFileChecks.incrementAndGet(); return false; });
      assertTrue(expected.similar(actual));
      byte[] original = Files.readAllBytes(artifact);
      try {
        // More chunks must introduce cancellation checks even after all checks needed by the
        // original small-file capture. This does not depend on an exact number of boundary polls.
        Files.writeString(artifact, "x".repeat(2 * 1024 * 1024));
        AtomicInteger checks = new AtomicInteger();
        assertThrows(
            CancellationException.class,
            () -> KataGoMeasuredFingerprint.capture(
                snapshot, gpu(), snapshot.sourceArguments,
                () -> checks.incrementAndGet() > smallFileChecks.get()),
            artifact.toString());
        assertFalse(Thread.currentThread().isInterrupted());
        // This also requires the active hash stream to have been closed on Windows.
        Files.delete(artifact);
      } finally {
        Files.write(artifact, original);
      }
    }
  }

  @Test
  void interruptedHashKeepsItsCheckedFailureAndInterruptFlag() throws Exception {
    Path model = directory.resolve("interrupted-model");
    Files.writeString(model, "model");
    try {
      Thread.currentThread().interrupt();
      assertThrows(java.io.IOException.class, () -> KataGoMeasuredFingerprint.sha256(model));
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
    assertEquals(
        KataGoMeasuredFingerprint.sha256(model),
        KataGoMeasuredFingerprint.sha256(model, () -> false));
  }

  @Test
  void perRunOutputLocationsAreIgnoredButLoggingBehaviorIsStillBound() throws Exception {
    var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(entry());
    var command = new java.util.ArrayList<>(snapshot.sourceArguments);
    command.add("-override-config");
    command.add(
        "homeDataDir=cache-a,logDir=round-a,logFile=round-a.log,logDirDated=dated-a,"
            + "logToStderr=false,logSearchInfo=false,maxVisits=5000,analysisPVLen=100");
    var first = KataGoMeasuredFingerprint.capture(snapshot, gpu(), command);
    var semantics = first.getJSONObject("commandSemantics");
    for (String key : java.util.List.of("homeDataDir", "logDir", "logFile", "logDirDated"))
      assertFalse(semantics.has(key));
    assertEquals("false", semantics.getString("logToStderr"));
    assertEquals("false", semantics.getString("logSearchInfo"));
    command.add("-override-config");
    command.add("homeDataDir=cache-b,logDir=round-b,logFile=round-b.log,logDirDated=dated-b");
    assertTrue(first.similar(KataGoMeasuredFingerprint.capture(snapshot, gpu(), command)));
    for (String change :
        java.util.List.of(
            "logToStderr=true", "logSearchInfo=true", "maxVisits=6000", "analysisPVLen=15")) {
      var changed = new java.util.ArrayList<>(command);
      changed.add("-override-config");
      changed.add(change);
      assertFalse(first.similar(KataGoMeasuredFingerprint.capture(snapshot, gpu(), changed)), change);
    }
  }

  @Test
  void fusedFfnOffSwitchBecomesPartOfTheMeasuredIdentity() throws Exception {
    featurecat.lizzie.Config previous = featurecat.lizzie.Lizzie.config;
    try {
      var config = featurecat.lizzie.ConfigTestHelper.createForTests(directory.resolve("runtime"));
      config.config = new org.json.JSONObject();
      config.uiConfig = new org.json.JSONObject();
      config.leelazConfig = new org.json.JSONObject();
      featurecat.lizzie.Lizzie.config = config;
      Path engine = directory.resolve("engines/katago/windows-x64-nvidia/katago.exe");
      Files.createDirectories(engine.getParent());
      Files.writeString(engine, "engine");
      EngineData entry = entry();
      String plainEngine = directory.resolve("katago.exe").toString();
      entry.commands = entry.commands.replace(plainEngine, engine.toString());
      var snapshot = KataGoAutoSetupHelper.inspectSavedEngine(entry);

      var automatic = KataGoMeasuredFingerprint.capture(snapshot, gpu(), mainLaunch(snapshot));
      config.katagoCudaFusedFfnDisabled = true;
      var fusedOff = KataGoMeasuredFingerprint.capture(snapshot, gpu(), mainLaunch(snapshot));

      assertFalse(automatic.getJSONObject("commandSemantics").has("cudaUseFusedFFN"));
      assertEquals(
          "false", fusedOff.getJSONObject("commandSemantics").getString("cudaUseFusedFFN"));
      assertFalse(automatic.similar(fusedOff));
    } finally {
      featurecat.lizzie.Lizzie.config = previous;
    }
  }

  private static java.util.List<String> mainLaunch(KataGoAutoSetupHelper.SetupSnapshot snapshot) {
    return KataGoRuntimeHelper.prepareBundledLaunchCommand(
        snapshot.sourceArguments,
        snapshot.enginePath,
        KataGoRuntimeHelper.LaunchPurpose.MAIN_GTP,
        snapshot.commandVisibility());
  }

  private EngineData entry() throws Exception {
    Path engine = Files.writeString(directory.resolve("katago.exe"), "engine");
    Path model = Files.writeString(directory.resolve("model.bin.gz"), "model A");
    Path config = Files.writeString(directory.resolve("gtp.cfg"), "numSearchThreads=8");
    EngineData entry = new EngineData();
    entry.commands = "\"" + engine + "\" gtp -config \"" + config + "\" -model \"" + model + "\"";
    entry.name = "test";
    return entry;
  }

  private static NvidiaGpuDetector.GpuInfo gpu() {
    return new NvidiaGpuDetector.GpuInfo("RTX 5090", 12, 0, "591.86", 32607, "test");
  }
}
