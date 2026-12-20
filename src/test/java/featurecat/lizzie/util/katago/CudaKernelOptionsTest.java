package featurecat.lizzie.util.katago;

import static featurecat.lizzie.util.KataGoRuntimeHelper.LaunchPurpose.MAIN_GTP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.util.KataGoRuntimeHelper.LaunchPurpose;
import featurecat.lizzie.util.katago.CudaKernelOptions.Int8Decision;
import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class CudaKernelOptionsTest {
  private static final Map<String, String> FUSED_OFF = Map.of("cudaUseFusedFFN", "false");
  private static final CudaKernelOptions.Choice OFF = new CudaKernelOptions.Choice(true);
  private static final CudaKernelOptions.Choice ON = new CudaKernelOptions.Choice(false);

  @TempDir Path root;
  private Config previousConfig;

  @BeforeEach
  void clearConfig() {
    previousConfig = Lizzie.config;
    Lizzie.config = null;
  }

  @AfterEach
  void restoreConfig() {
    Lizzie.config = previousConfig;
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"windows-x64-nvidia", "windows-x64-nvidia-cuda13", "windows-x64-nvidia50-cuda"})
  void bundledCudaEnginesTurnTheFusedFfnKernelOffOnlyWhenAsked(String directory)
      throws Exception {
    Path engine = engine(directory, "katago.exe");

    assertTrue(CudaKernelOptions.appliesTo(engine));
    assertEquals(FUSED_OFF, OFF.launchOverrides(engine, gtp(engine), MAIN_GTP));
    assertEquals(Map.of(), ON.launchOverrides(engine, gtp(engine), MAIN_GTP));
  }

  @Test
  void humanSlCudaCompanionInsideTheTensorRtFolderIsACudaEngine() throws Exception {
    Path companion = engine("windows-x64-nvidia-tensorrt", "katago-human-sl-cuda.exe");

    assertTrue(CudaKernelOptions.appliesTo(companion));
    assertEquals(FUSED_OFF, OFF.launchOverrides(companion, gtp(companion), MAIN_GTP));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "windows-x64-nvidia-tensorrt",
        "windows-x64-nvidia50-trt",
        "windows-x64-opencl",
        "windows-x64",
        "macos-arm64"
      })
  void otherBundledBackendsAreLeftAlone(String directory) throws Exception {
    Path engine = engine(directory, "katago.exe");

    assertFalse(CudaKernelOptions.appliesTo(engine));
    assertEquals(Map.of(), OFF.launchOverrides(engine, gtp(engine), MAIN_GTP));
  }

  @Test
  void backendMarkerDecidesForBundledFoldersWithoutAKnownName() throws Exception {
    Path cuda = engine("linux-x64-gpu", "katago");
    Files.writeString(cuda.resolveSibling("lizzieyzy-next-engine-backend.txt"), "nvidia\n");
    Path tensorRt = engine("linux-x64-trt", "katago");
    Files.writeString(
        tensorRt.resolveSibling("lizzieyzy-next-engine-backend.txt"), "nvidia50-trt\n");

    assertTrue(CudaKernelOptions.appliesTo(cuda));
    assertFalse(CudaKernelOptions.appliesTo(tensorRt));
  }

  @Test
  void userSuppliedEnginesAreLeftAlone() throws Exception {
    Path custom = Files.createDirectories(root.resolve("my-katago")).resolve("katago.exe");
    Files.writeString(custom, "engine");

    assertFalse(CudaKernelOptions.appliesTo(custom));
    assertFalse(CudaKernelOptions.appliesTo(null));
    assertEquals(Map.of(), OFF.launchOverrides(custom, gtp(custom), MAIN_GTP));
  }

  @ParameterizedTest
  @ValueSource(strings = {"cudaUseFusedFFN=true", "cudaUseFusedFFN=auto", "cudaUseFusedFFN=false"})
  void valueTypedIntoTheEngineCommandWins(String userOverride) throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    useSetting(true);
    List<String> command = typed(engine, userOverride);

    assertEquals(Map.of(), CudaKernelOptions.Choice.current().launchOverrides(engine, command, MAIN_GTP));
    assertSame(command, CudaKernelOptions.Choice.current().withLaunchOverrides(command, engine, MAIN_GTP));
  }

  @ParameterizedTest
  @ValueSource(strings = {"cudausefusedffn=true", "CUDAUSEFUSEDFFN=auto", "cudaUseFusedFfn=true"})
  void keySpelledWithOtherLetterCaseIsNotTheUsersValue(String otherSpelling) throws Exception {
    // KataGo looks keys up exactly, so the engine ignores this key and would run the kernel.
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    useSetting(true);
    List<String> command = typed(engine, otherSpelling);

    List<String> launch = CudaKernelOptions.Choice.current().withLaunchOverrides(command, engine, MAIN_GTP);

    assertEquals(FUSED_OFF, CudaKernelOptions.Choice.current().launchOverrides(engine, command, MAIN_GTP));
    assertEquals(
        Optional.of("false"), KataGoCommandSpec.parse(launch).overrideValue("cudaUseFusedFFN"));
    // The probe runs with the kernel off as well. A misspelled backend key goes to it as typed,
    // where KataGo ignores it as it does in the launch.
    assertEquals(
        "false",
        CudaKernelOptions.Choice.current()
            .effectiveOverrides(engine, command)
            .get("cudaUseFusedFFN"));
  }

  @Test
  void effectiveOverridesAreTheKernelKeysTheLaunchEndsUpWith() throws Exception {
    Path cuda = engine("windows-x64-nvidia", "katago.exe");
    Path tensorRt = engine("windows-x64-nvidia-tensorrt", "katago.exe");

    assertEquals(FUSED_OFF, OFF.effectiveOverrides(cuda, gtp(cuda)));
    assertEquals(FUSED_OFF, OFF.effectiveOverrides(cuda, null));
    assertEquals(Map.of(), ON.effectiveOverrides(cuda, gtp(cuda)));
    assertEquals(
        Map.of("cudaUseFusedFFN", "auto"),
        OFF.effectiveOverrides(cuda, typed(cuda, "cudaUseFusedFFN=auto")));
    assertEquals(
        Map.of("cudaUseFusedFFN", "true"),
        ON.effectiveOverrides(cuda, typed(cuda, "cudaUseFusedFFN=true")));
    assertEquals(
        Map.of(), OFF.effectiveOverrides(tensorRt, typed(tensorRt, "cudaUseFusedFFN=true")));
    for (CudaKernelOptions.Choice choice : List.of(ON, OFF)) {
      for (String typedValue :
          List.of("", "cudaUseFusedFFN=auto", "cudaUseFusedFFN=false", "cudausefusedffn=true")) {
        List<String> command = typedValue.isEmpty() ? gtp(cuda) : typed(cuda, typedValue);
        List<String> launch = choice.withLaunchOverrides(command, cuda, MAIN_GTP);
        assertEquals(
            KataGoCommandSpec.parse(launch).overrideValue("cudaUseFusedFFN"),
            Optional.ofNullable(choice.effectiveOverrides(cuda, command).get("cudaUseFusedFFN")),
            choice + " " + typedValue);
      }
    }
  }

  @Test
  void currentReadsTheSavedSwitch() {
    assertFalse(CudaKernelOptions.Choice.current().fusedFfnDisabled());
    useSetting(true);
    assertTrue(CudaKernelOptions.Choice.current().fusedFfnDisabled());
    useSetting(false);
    assertFalse(CudaKernelOptions.Choice.current().fusedFfnDisabled());
  }

  @Test
  void switchKeepsEveryOverrideGroupInItsPlace() throws Exception {
    // KataGo resolves rules keys per group: the later rules= group erases the earlier koRule,
    // while one merged group would keep both and stop the engine.
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    List<String> command = new ArrayList<>(gtp(engine));
    command.addAll(
        List.of("-override-config", "koRule=SIMPLE", "-override-config", "rules=japanese"));
    List<String> original = List.copyOf(command);

    List<String> launch = OFF.withLaunchOverrides(command, engine, MAIN_GTP);

    assertEquals(original, command);
    List<String> expected = new ArrayList<>(original);
    expected.set(expected.indexOf("koRule=SIMPLE"), "koRule=SIMPLE,cudaUseFusedFFN=false");
    assertEquals(expected, launch);
  }

  @Test
  void switchStartsAGroupOnlyWhenTheCommandHasNone() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    List<String> none = new ArrayList<>(gtp(engine));
    none.addAll(List.of("-override-config", "cudaUseFusedFFN=false"));
    List<String> longForm = new ArrayList<>(gtp(engine));
    longForm.addAll(List.of("--override-config", "maxVisits=10"));
    List<String> blank = new ArrayList<>(gtp(engine));
    blank.addAll(List.of("-override-config", " ", "-override-config", "rules=japanese"));

    assertEquals(none, OFF.withLaunchOverrides(gtp(engine), engine, MAIN_GTP));
    assertEquals(
        "maxVisits=10,cudaUseFusedFFN=false",
        OFF.withLaunchOverrides(longForm, engine, MAIN_GTP).get(longForm.size() - 1));
    List<String> filled = OFF.withLaunchOverrides(blank, engine, MAIN_GTP);
    assertEquals("cudaUseFusedFFN=false", filled.get(gtp(engine).size() + 1));
    assertEquals(blank.subList(blank.size() - 2, blank.size()), filled.subList(6, 8));
  }

  @Test
  void defaultSettingKeepsTheSameCommand() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    List<String> command = gtp(engine);

    assertSame(command, CudaKernelOptions.Choice.current().withLaunchOverrides(command, engine, MAIN_GTP));
    useSetting(false);
    assertSame(command, CudaKernelOptions.Choice.current().withLaunchOverrides(command, engine, MAIN_GTP));
    assertEquals(null, CudaKernelOptions.Choice.current().withLaunchOverrides(null, engine, MAIN_GTP));
  }

  @Test
  void malformedCommandIsLeftForKataGoToReport() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    useSetting(true);
    List<String> command = List.of(engine.toString(), "gtp", "-override-config");

    assertSame(command, CudaKernelOptions.Choice.current().withLaunchOverrides(command, engine, MAIN_GTP));
  }

  @Test
  void probeSignatureSuffixNamesTheKernelKeysOnlyWhenThereAreAny() {
    assertEquals("", CudaKernelOptions.probeSignatureSuffix(Map.of()));
    assertEquals("", CudaKernelOptions.probeSignatureSuffix(null));
    assertEquals(
        "|cudaOptions=cudaUseFusedFFN=false", CudaKernelOptions.probeSignatureSuffix(FUSED_OFF));
    assertEquals(
        "|cudaOptions=cudaUseFusedFFN=auto",
        CudaKernelOptions.probeSignatureSuffix(Map.of("cudaUseFusedFFN", "auto")));
  }

  @Test
  void settingIsSavedAndReadBackFromTheConfigFile() throws Exception {
    Path work = Files.createDirectories(root.resolve("work"));
    Files.createDirectories(work.resolve("save"));
    Lizzie.config = ConfigTestHelper.createBootstrapped(work);
    assertFalse(Lizzie.config.katagoCudaFusedFfnDisabled);

    CudaKernelOptions.setFusedFfnDisabled(true);

    assertTrue(Lizzie.config.katagoCudaFusedFfnDisabled);
    assertTrue(ConfigTestHelper.createBootstrapped(work).katagoCudaFusedFfnDisabled);

    CudaKernelOptions.setFusedFfnDisabled(false);

    assertFalse(Lizzie.config.katagoCudaFusedFfnDisabled);
    assertFalse(ConfigTestHelper.createBootstrapped(work).katagoCudaFusedFfnDisabled);
  }

  @ParameterizedTest
  @EnumSource(Int8Decision.class)
  void onlyAnActiveDecisionInjectsInt8(Int8Decision decision) throws Exception {
    // CACHED reads stored state; with none here it is never ACTIVE either.
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    List<String> command = gtp(engine);
    CudaKernelOptions.Choice choice = int8Choice(false, true, decision);

    Map<String, String> expected =
        decision == Int8Decision.ACTIVE
            ? Map.of("cudaUseCudaGraphs", "false", "cudaUseInt8", "true")
            : Map.of();
    assertEquals(expected, choice.launchOverrides(engine, command, MAIN_GTP));
    assertEquals(decision == Int8Decision.ACTIVE, choice.injectsInt8(engine, command, MAIN_GTP));
    if (decision != Int8Decision.ACTIVE) {
      assertSame(command, choice.withLaunchOverrides(command, engine, MAIN_GTP));
    }
  }

  @Test
  void int8GoesOnlyToTheMainAnalysisAndBenchmarkLaunches() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    CudaKernelOptions.Choice active = int8Choice(false, false, Int8Decision.ACTIVE);
    for (LaunchPurpose purpose : LaunchPurpose.values()) {
      boolean expected = purpose != LaunchPurpose.HUMAN_SL;
      assertEquals(expected, CudaKernelOptions.isInt8Purpose(purpose), purpose.name());
      assertEquals(
          expected ? Map.of("cudaUseInt8", "true") : Map.of(),
          active.launchOverrides(engine, gtp(engine), purpose),
          purpose.name());
    }
    assertFalse(CudaKernelOptions.isInt8Purpose(null));
    assertEquals(Map.of(), active.launchOverrides(engine, gtp(engine), null));
  }

  @Test
  void int8NeedsTheOptInAndABundledCudaEngine() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    Path tensorRt = engine("windows-x64-nvidia-tensorrt", "katago.exe");
    Path openCl = engine("windows-x64-opencl", "katago.exe");
    CudaKernelOptions.Choice notRequested =
        new CudaKernelOptions.Choice(false, false, true, Int8Decision.ACTIVE);
    CudaKernelOptions.Choice active = int8Choice(false, true, Int8Decision.ACTIVE);

    assertEquals(Map.of(), notRequested.launchOverrides(engine, gtp(engine), MAIN_GTP));
    assertEquals(Map.of(), active.launchOverrides(tensorRt, gtp(tensorRt), MAIN_GTP));
    assertEquals(Map.of(), active.launchOverrides(openCl, gtp(openCl), MAIN_GTP));
  }

  @ParameterizedTest
  @ValueSource(strings = {"cudaUseInt8=false", "cudaUseInt8=true", "cudaUseInt8=auto"})
  void int8ValueTypedIntoTheCommandWinsAndKeepsTheGraphsKeyOut(String userOverride)
      throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    List<String> command = typed(engine, userOverride);
    CudaKernelOptions.Choice active = int8Choice(false, true, Int8Decision.ACTIVE);

    assertTrue(active.int8TypedInCommand(command));
    assertFalse(active.injectsInt8(engine, command, MAIN_GTP));
    assertEquals(Map.of(), active.launchOverrides(engine, command, MAIN_GTP));
    assertSame(command, active.withLaunchOverrides(command, engine, MAIN_GTP));
  }

  @Test
  void graphsKeyComesOnlyWithInt8AndOnlyWhenTheCommandHasNone() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    CudaKernelOptions.Choice active = int8Choice(true, true, Int8Decision.ACTIVE);
    CudaKernelOptions.Choice blocked = int8Choice(true, true, Int8Decision.OFF_DRIVER);

    assertEquals(
        Map.of("cudaUseFusedFFN", "false"), blocked.launchOverrides(engine, gtp(engine), MAIN_GTP));
    // Box off and cudaUseCudaGraphs=true typed: the typed value wins, so no graphs key goes in.
    assertEquals(
        Map.of("cudaUseFusedFFN", "false", "cudaUseInt8", "true"),
        active.launchOverrides(engine, typed(engine, "cudaUseCudaGraphs=true"), MAIN_GTP));
    CudaKernelOptions.Choice graphsOn = int8Choice(false, false, Int8Decision.ACTIVE);
    assertEquals(
        Map.of("cudaUseInt8", "true"), graphsOn.launchOverrides(engine, gtp(engine), MAIN_GTP));
  }

  @Test
  void int8KeysJoinTheFirstGroupSortedByName() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    CudaKernelOptions.Choice active = int8Choice(true, true, Int8Decision.ACTIVE);
    List<String> command = new ArrayList<>(gtp(engine));
    command.addAll(
        List.of("-override-config", "koRule=SIMPLE", "-override-config", "rules=japanese"));

    List<String> launch = active.withLaunchOverrides(command, engine, MAIN_GTP);

    List<String> expected = new ArrayList<>(command);
    expected.set(
        expected.indexOf("koRule=SIMPLE"),
        "koRule=SIMPLE,cudaUseCudaGraphs=false,cudaUseFusedFFN=false,cudaUseInt8=true");
    assertEquals(expected, launch);
    assertEquals(
        List.of(engine.toString(), "gtp", "-config", "gtp.cfg", "-override-config",
            "cudaUseCudaGraphs=false,cudaUseFusedFFN=false,cudaUseInt8=true"),
        active.withLaunchOverrides(gtp(engine), engine, MAIN_GTP));
  }

  @Test
  void driverCheckKeysNeverCarryInt8() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    assertEquals(
        Map.of(), int8Choice(false, true, Int8Decision.ACTIVE).effectiveOverrides(engine, gtp(engine)));
    assertEquals(
        FUSED_OFF, int8Choice(true, true, Int8Decision.ACTIVE).effectiveOverrides(engine, gtp(engine)));
  }

  @Test
  void int8ProbeRunsWithTheKernelKeysTheLaunchEndsUpWith() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    assertEquals(
        Map.of(),
        int8Choice(false, false, Int8Decision.UNRESOLVED).int8ProbeKernelKeys(engine, gtp(engine)));
    assertEquals(
        Map.of("cudaUseCudaGraphs", "false", "cudaUseFusedFFN", "false"),
        int8Choice(true, true, Int8Decision.UNRESOLVED).int8ProbeKernelKeys(engine, gtp(engine)));
    assertEquals(
        Map.of("cudaUseCudaGraphs", "auto"),
        int8Choice(false, true, Int8Decision.UNRESOLVED)
            .int8ProbeKernelKeys(engine, typed(engine, "cudaUseCudaGraphs=auto")));
  }

  @Test
  void probesRunWithEveryNetworkSettingTheLaunchEndsUpWith() throws Exception {
    // KataGo runs INT8 only with FP16, on the GPU and layout these keys pick: a probe that left
    // them out would test another network than the one the launch runs.
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    List<String> command = new ArrayList<>(gtp(engine));
    command.addAll(
        List.of(
            "-override-config",
            "cudaUseFP16=true,useFP16-0=auto,numSearchThreads=8",
            "-override-config",
            "cudaUseFP16=false,cudaDeviceToUseThread0=1,inputsUseNHWC=false,gpuToUse=0",
            "-override-config",
            "deviceToUseModel0=1,nnMaxBatchSize=16,maxBoardXSizeForNNBuffer=19,cudaUseInt8=false",
            "-override-config",
            "CudaUseFP16=true,usefp16=true"));
    Map<String, String> network =
        Map.of(
            "cudaUseFP16", "false",
            "useFP16-0", "auto",
            "cudaDeviceToUseThread0", "1",
            "inputsUseNHWC", "false",
            "gpuToUse", "0",
            "deviceToUseModel0", "1");
    Map<String, String> withFusedOff = new TreeMap<>(network);
    withFusedOff.putAll(FUSED_OFF);
    Map<String, String> withGraphsOff = new TreeMap<>(withFusedOff);
    withGraphsOff.put("cudaUseCudaGraphs", "false");

    assertEquals(network, ON.effectiveOverrides(engine, command));
    assertEquals(withFusedOff, OFF.effectiveOverrides(engine, command));
    assertEquals(
        withGraphsOff,
        int8Choice(true, true, Int8Decision.UNRESOLVED).int8ProbeKernelKeys(engine, command));
    Path tensorRt = engine("windows-x64-nvidia-tensorrt", "katago.exe");
    assertEquals(Map.of(), ON.effectiveOverrides(tensorRt, command));
  }

  @ParameterizedTest
  @ValueSource(strings = {"false", "0", "F", "f", "No", "n", "DISABLED"})
  void typedGraphsOffSpellingsMeanOffWhateverTheBox(String value) throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    List<String> command = typed(engine, "cudaUseCudaGraphs=" + value);
    for (boolean boxOff : List.of(false, true)) {
      CudaKernelOptions.Choice choice = int8Choice(false, boxOff, Int8Decision.UNRESOLVED);
      assertFalse(choice.int8ExpectsGraphs(command), value + " box off=" + boxOff);
      assertTrue(choice.graphsTypedInCommand(command));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"true", "auto", "1", "yes", "enabled", "maybe"})
  void otherTypedGraphsValuesMeanOnWhateverTheBox(String value) throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    List<String> command = typed(engine, "cudaUseCudaGraphs=" + value);
    for (boolean boxOff : List.of(false, true)) {
      assertTrue(
          int8Choice(false, boxOff, Int8Decision.UNRESOLVED).int8ExpectsGraphs(command),
          value + " box off=" + boxOff);
    }
  }

  @Test
  void graphsBoxDecidesWithoutATypedValueAndTheLastGroupWins() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    assertTrue(
        int8Choice(false, false, Int8Decision.UNRESOLVED).int8ExpectsGraphs(gtp(engine)));
    assertFalse(int8Choice(false, true, Int8Decision.UNRESOLVED).int8ExpectsGraphs(gtp(engine)));
    assertFalse(int8Choice(false, true, Int8Decision.UNRESOLVED).graphsTypedInCommand(gtp(engine)));
    List<String> twoGroups = new ArrayList<>(gtp(engine));
    twoGroups.addAll(
        List.of(
            "-override-config",
            "cudaUseCudaGraphs=true",
            "-override-config",
            "cudaUseCudaGraphs=false"));
    assertFalse(int8Choice(false, false, Int8Decision.UNRESOLVED).int8ExpectsGraphs(twoGroups));
    List<String> reversed = new ArrayList<>(gtp(engine));
    reversed.addAll(
        List.of(
            "-override-config",
            "cudaUseCudaGraphs=false",
            "-override-config",
            "cudaUseCudaGraphs=true"));
    assertTrue(int8Choice(false, true, Int8Decision.UNRESOLVED).int8ExpectsGraphs(reversed));
    assertTrue(CudaKernelOptions.isOffSpelling(" F "));
    assertFalse(CudaKernelOptions.isOffSpelling(null));
  }

  @Test
  void int8SwitchesAreSavedAndReadBackFromTheConfigFile() throws Exception {
    Path work = Files.createDirectories(root.resolve("int8-work"));
    Files.createDirectories(work.resolve("save"));
    Lizzie.config = ConfigTestHelper.createBootstrapped(work);
    assertFalse(Lizzie.config.katagoCudaInt8Experimental);
    assertFalse(Lizzie.config.katagoCudaInt8GraphsOff);

    CudaKernelOptions.setInt8Experimental(true);
    CudaKernelOptions.setInt8GraphsOff(true);

    Config reloaded = ConfigTestHelper.createBootstrapped(work);
    assertTrue(reloaded.katagoCudaInt8Experimental);
    assertTrue(reloaded.katagoCudaInt8GraphsOff);
    CudaKernelOptions.Choice current = CudaKernelOptions.Choice.current();
    assertTrue(current.int8Requested());
    assertTrue(current.int8GraphsOff());
    assertEquals(Int8Decision.UNRESOLVED, current.int8());
    assertEquals(Int8Decision.CACHED, CudaKernelOptions.Choice.currentCached().int8());

    CudaKernelOptions.setInt8Experimental(false);
    CudaKernelOptions.setInt8GraphsOff(false);
    reloaded = ConfigTestHelper.createBootstrapped(work);
    assertFalse(reloaded.katagoCudaInt8Experimental);
    assertFalse(reloaded.katagoCudaInt8GraphsOff);
  }

  private static CudaKernelOptions.Choice int8Choice(
      boolean fusedFfnDisabled, boolean graphsOff, Int8Decision decision) {
    return new CudaKernelOptions.Choice(fusedFfnDisabled, true, graphsOff, decision);
  }

  private void useSetting(boolean fusedFfnDisabled) {
    Config config = ConfigTestHelper.createForTests(root.resolve("config"));
    config.katagoCudaFusedFfnDisabled = fusedFfnDisabled;
    Lizzie.config = config;
  }

  private Path engine(String directory, String name) throws IOException {
    Path engine = root.resolve("engines").resolve("katago").resolve(directory).resolve(name);
    Files.createDirectories(engine.getParent());
    return Files.writeString(engine, "engine");
  }

  private static List<String> gtp(Path engine) {
    return List.of(engine.toString(), "gtp", "-config", "gtp.cfg");
  }

  private static List<String> typed(Path engine, String userOverride) {
    List<String> command = new ArrayList<>(gtp(engine));
    command.addAll(
        List.of("-override-config", "maxVisits=10", "-override-config", userOverride));
    return command;
  }
}
