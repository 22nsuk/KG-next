package featurecat.lizzie.util.katago;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CudaKernelOptionsTest {
  private static final Map<String, String> FUSED_OFF = Map.of("cudaUseFusedFFN", "false");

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
    assertEquals(FUSED_OFF, CudaKernelOptions.launchOverrides(engine, gtp(engine), true));
    assertEquals(Map.of(), CudaKernelOptions.launchOverrides(engine, gtp(engine), false));
  }

  @Test
  void humanSlCudaCompanionInsideTheTensorRtFolderIsACudaEngine() throws Exception {
    Path companion = engine("windows-x64-nvidia-tensorrt", "katago-human-sl-cuda.exe");

    assertTrue(CudaKernelOptions.appliesTo(companion));
    assertEquals(FUSED_OFF, CudaKernelOptions.launchOverrides(companion, gtp(companion), true));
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
    assertEquals(Map.of(), CudaKernelOptions.launchOverrides(engine, gtp(engine), true));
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
    assertEquals(Map.of(), CudaKernelOptions.launchOverrides(custom, gtp(custom), true));
  }

  @ParameterizedTest
  @ValueSource(strings = {"cudaUseFusedFFN=true", "cudausefusedffn=auto", "CUDAUSEFUSEDFFN=false"})
  void valueTypedIntoTheEngineCommandWins(String userOverride) throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    useSetting(true);
    List<String> command = new ArrayList<>(gtp(engine));
    command.addAll(
        List.of("-override-config", "maxVisits=10", "-override-config", userOverride));

    assertEquals(Map.of(), CudaKernelOptions.launchOverrides(engine, command));
    assertSame(command, CudaKernelOptions.withLaunchOverrides(command, engine));
  }

  @Test
  void switchJoinsTheSingleOverrideGroupWithoutTouchingTheInput() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    useSetting(true);
    List<String> command = new ArrayList<>(gtp(engine));
    command.addAll(
        List.of("-override-config", "maxVisits=10", "-override-config", "rules=japanese"));
    List<String> original = List.copyOf(command);

    List<String> launch = CudaKernelOptions.withLaunchOverrides(command, engine);

    assertEquals(original, command);
    assertEquals(1, Collections.frequency(launch, "-override-config"));
    assertEquals(
        "maxVisits=10,rules=japanese,cudaUseFusedFFN=false",
        launch.get(launch.indexOf("-override-config") + 1));
    assertEquals(original.subList(0, 4), launch.subList(0, 4));
  }

  @Test
  void defaultSettingKeepsTheSameCommand() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    List<String> command = gtp(engine);

    assertSame(command, CudaKernelOptions.withLaunchOverrides(command, engine));
    useSetting(false);
    assertSame(command, CudaKernelOptions.withLaunchOverrides(command, engine));
    assertEquals(null, CudaKernelOptions.withLaunchOverrides(null, engine));
  }

  @Test
  void malformedCommandIsLeftForKataGoToReport() throws Exception {
    Path engine = engine("windows-x64-nvidia", "katago.exe");
    useSetting(true);
    List<String> command = List.of(engine.toString(), "gtp", "-override-config");

    assertSame(command, CudaKernelOptions.withLaunchOverrides(command, engine));
  }

  @Test
  void probeSignatureChangesOnlyWhenTheSwitchIsOff() throws Exception {
    Path cuda = engine("windows-x64-nvidia", "katago.exe");
    Path tensorRt = engine("windows-x64-nvidia-tensorrt", "katago.exe");

    assertEquals("", CudaKernelOptions.probeSignatureSuffix(cuda));
    useSetting(false);
    assertEquals("", CudaKernelOptions.probeSignatureSuffix(cuda));
    useSetting(true);
    assertEquals("|cudaOptions=cudaUseFusedFFN=false", CudaKernelOptions.probeSignatureSuffix(cuda));
    assertEquals("", CudaKernelOptions.probeSignatureSuffix(tensorRt));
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
}
