package featurecat.lizzie.util.katago;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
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
    assertEquals(FUSED_OFF, OFF.launchOverrides(engine, gtp(engine)));
    assertEquals(Map.of(), ON.launchOverrides(engine, gtp(engine)));
  }

  @Test
  void humanSlCudaCompanionInsideTheTensorRtFolderIsACudaEngine() throws Exception {
    Path companion = engine("windows-x64-nvidia-tensorrt", "katago-human-sl-cuda.exe");

    assertTrue(CudaKernelOptions.appliesTo(companion));
    assertEquals(FUSED_OFF, OFF.launchOverrides(companion, gtp(companion)));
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
    assertEquals(Map.of(), OFF.launchOverrides(engine, gtp(engine)));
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
    assertEquals(Map.of(), OFF.launchOverrides(custom, gtp(custom)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"cudaUseFusedFFN=true", "cudaUseFusedFFN=auto", "cudaUseFusedFFN=false"})
  void valueTypedIntoTheEngineCommandWins(String userOverride) throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    useSetting(true);
    List<String> command = typed(engine, userOverride);

    assertEquals(Map.of(), CudaKernelOptions.Choice.current().launchOverrides(engine, command));
    assertSame(command, CudaKernelOptions.Choice.current().withLaunchOverrides(command, engine));
  }

  @ParameterizedTest
  @ValueSource(strings = {"cudausefusedffn=true", "CUDAUSEFUSEDFFN=auto", "cudaUseFusedFfn=true"})
  void keySpelledWithOtherLetterCaseIsNotTheUsersValue(String otherSpelling) throws Exception {
    // KataGo looks keys up exactly, so the engine ignores this key and would run the kernel.
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    useSetting(true);
    List<String> command = typed(engine, otherSpelling);

    List<String> launch = CudaKernelOptions.Choice.current().withLaunchOverrides(command, engine);

    assertEquals(FUSED_OFF, CudaKernelOptions.Choice.current().launchOverrides(engine, command));
    assertEquals(
        Optional.of("false"), KataGoCommandSpec.parse(launch).overrideValue("cudaUseFusedFFN"));
    assertEquals(
        FUSED_OFF, CudaKernelOptions.Choice.current().effectiveOverrides(engine, command));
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
        List<String> launch = choice.withLaunchOverrides(command, cuda);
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

    List<String> launch = OFF.withLaunchOverrides(command, engine);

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

    assertEquals(none, OFF.withLaunchOverrides(gtp(engine), engine));
    assertEquals(
        "maxVisits=10,cudaUseFusedFFN=false",
        OFF.withLaunchOverrides(longForm, engine).get(longForm.size() - 1));
    List<String> filled = OFF.withLaunchOverrides(blank, engine);
    assertEquals("cudaUseFusedFFN=false", filled.get(gtp(engine).size() + 1));
    assertEquals(blank.subList(blank.size() - 2, blank.size()), filled.subList(6, 8));
  }

  @Test
  void defaultSettingKeepsTheSameCommand() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    List<String> command = gtp(engine);

    assertSame(command, CudaKernelOptions.Choice.current().withLaunchOverrides(command, engine));
    useSetting(false);
    assertSame(command, CudaKernelOptions.Choice.current().withLaunchOverrides(command, engine));
    assertEquals(null, CudaKernelOptions.Choice.current().withLaunchOverrides(null, engine));
  }

  @Test
  void malformedCommandIsLeftForKataGoToReport() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    useSetting(true);
    List<String> command = List.of(engine.toString(), "gtp", "-override-config");

    assertSame(command, CudaKernelOptions.Choice.current().withLaunchOverrides(command, engine));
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
