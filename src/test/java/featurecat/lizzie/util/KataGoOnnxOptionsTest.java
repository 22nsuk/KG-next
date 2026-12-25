package featurecat.lizzie.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The options an ONNX engine cannot start without reach every launch and replace no setting. */
class KataGoOnnxOptionsTest {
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
  @EnumSource(KataGoRuntimeHelper.LaunchPurpose.class)
  void everyLaunchOfAnOnnxEngineNamesItsProvider(KataGoRuntimeHelper.LaunchPurpose purpose)
      throws Exception {
    String cache =
        Lizzie.config
            .getRuntimeWorkDirectory()
            .toPath()
            .resolve("katago-openvino-cache")
            .toAbsolutePath()
            .normalize()
            .toString();
    Map<String, Map<String, String>> expected =
        Map.of(
            "directml", Map.of("onnxProvider", "directml"),
            "openvino", Map.of("onnxProvider", "openvino", "onnxOpenVINOCacheDir", cache),
            "openvino-npu",
                Map.of(
                    "onnxProvider", "openvino",
                    "onnxOpenVINOCacheDir", cache,
                    "onnxOpenVINODeviceType", "NPU"));
    for (var backend : expected.entrySet()) {
      Path engine = engine("engines/katago/" + backend.getKey(), backend.getKey());
      List<String> saved = List.of(engine.toString(), "gtp", "-config", config.toString());

      List<String> launch =
          KataGoRuntimeHelper.prepareBundledLaunchCommand(saved, engine, purpose);

      assertEquals(backend.getValue(), onnxOptions(launch), backend.getKey());
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "onnxProvider=cpu",
        "maxVisits=5,onnxProvider = cpu",
        "onnxProvider=\"cpu\""
      })
  void aProviderInTheCommandStays(String override) throws Exception {
    Path engine = engine("engines/katago/windows-x64", "openvino-npu");
    List<String> before =
        List.of(engine.toString(), "gtp", "-config", config.toString(), "-override-config", override);
    List<String> inALaterGroup = new ArrayList<>(before);
    inALaterGroup.addAll(4, List.of("-override-config", "maxTime=3"));

    for (List<String> command : List.of(before, inALaterGroup)) {
      assertEquals(onnxOptions(command), onnxOptions(launch(command, engine)));
    }
  }

  @ParameterizedTest
  @CsvSource({
    "onnxProvider = cpu, ''",
    "'  onnxProvider=cpu # mine', ''",
    "@include more.cfg, onnxProvider = cpu"
  })
  void aProviderInAConfigFileStays(String line, String included) throws Exception {
    Path engine = engine("engines/katago/windows-x64", "openvino");
    Files.writeString(root.resolve("more.cfg"), included + "\n");
    Path own = Files.writeString(root.resolve("own.cfg"), "maxVisits = 9\n" + line + "\n");

    assertEquals(
        Map.of(),
        onnxOptions(launch(List.of(engine.toString(), "gtp", "-config", own.toString()), engine)));
    assertEquals(
        Map.of(),
        onnxOptions(
            launch(
                List.of(
                    engine.toString(),
                    "gtp",
                    "-config",
                    config.toString(),
                    "-config",
                    own.toString()),
                engine)));
  }

  /** KataGo splits such an argument at its first space, so the engine starts with this provider. */
  @ParameterizedTest
  @ValueSource(strings = {"-override-config onnxProvider=cpu", "-config own.cfg", "-config "})
  void aSettingInOneArgumentStays(String argument) throws Exception {
    Path engine = engine("engines/katago/windows-x64", "openvino-npu");
    Path own = Files.writeString(root.resolve("own.cfg"), "onnxProvider = cpu\n");
    List<String> command =
        new ArrayList<>(List.of(engine.toString(), "gtp", "-config", config.toString()));
    command.add(argument.replace("own.cfg", own.toString()));
    if (argument.equals("-config ")) command.add(own.toString());

    List<String> launch = launch(command, engine);

    assertEquals(command, launch.subList(0, command.size()));
    assertEquals(Map.of(), onnxOptions(launch));
  }

  @Test
  void anotherOptionOfTheUserStaysWhenOnlyTheProviderIsMissing() throws Exception {
    Path engine = engine("engines/katago/windows-x64", "openvino-npu");
    Files.writeString(config, "onnxOpenVINODeviceType = GPU\n");

    Map<String, String> options =
        onnxOptions(
            launch(
                List.of(
                    engine.toString(),
                    "gtp",
                    "-config",
                    config.toString(),
                    "-override-config",
                    "onnxOpenVINOCacheDir=mine"),
                engine));

    assertEquals(Map.of("onnxProvider", "openvino", "onnxOpenVINOCacheDir", "mine"), options);
  }

  /** KataGo reads neither of these keys, so the engine would stop without the added provider. */
  @Test
  void aProviderInAnotherSpellingIsNone() throws Exception {
    Path engine = engine("engines/katago/windows-x64", "directml");
    List<String> command = List.of(engine.toString(), "gtp", "-config", config.toString());
    List<String> overridden = new ArrayList<>(command);
    overridden.addAll(List.of("-override-config", "ONNXPROVIDER=cpu"));
    assertEquals(
        Map.of("onnxProvider", "directml", "ONNXPROVIDER", "cpu"),
        onnxOptions(launch(overridden, engine)));

    Files.writeString(config, "ONNXPROVIDER = cpu\n");
    assertEquals(Map.of("onnxProvider", "directml"), onnxOptions(launch(command, engine)));
  }

  @Test
  void anotherSpellingDoesNotHideTheOptionOfTheUser() throws Exception {
    Path engine = engine("engines/katago/windows-x64", "openvino");
    Files.writeString(config, "onnxopenvinocachedir = other\nonnxOpenVINOCacheDir = mine\n");
    List<String> command = List.of(engine.toString(), "gtp", "-config", config.toString());

    assertEquals(Map.of("onnxProvider", "openvino"), onnxOptions(launch(command, engine)));
  }

  @Test
  void aConfigThatCannotBeReadLeavesTheCommandAsItIs() throws Exception {
    Path engine = engine("engines/katago/windows-x64", "openvino");
    Files.writeString(config, "@include missing.cfg\n");

    for (List<String> command :
        List.of(
            List.of(engine.toString(), "gtp", "-config", config.toString()),
            List.of(engine.toString(), "gtp", "-config", root.resolve("absent.cfg").toString()),
            List.of(engine.toString(), "gtp"))) {
      assertEquals(Map.of(), onnxOptions(launch(command, engine)), command.toString());
    }
  }

  /** The engine opens a relative path from its own directory, not from the one of KG-next. */
  @Test
  void aRelativeConfigIsTheOneTheEngineOpens() throws Exception {
    Path engine = engine("engines/katago/windows-x64", "directml");
    Path folder = Files.createTempDirectory(Files.createDirectories(Path.of("target")), "onnx");
    Path ofApp = folder.resolve("profile.conf");
    Path ofEngine = Lizzie.config.getRuntimeWorkDirectory().toPath().resolve(ofApp);
    List<String> command = List.of(engine.toString(), "gtp", "-config", ofApp.toString());
    Files.createDirectories(ofEngine.getParent());
    try {
      Files.writeString(ofEngine, "maxVisits = 9\n");
      assertEquals(
          Map.of("onnxProvider", "directml"),
          onnxOptions(launch(command, engine)),
          "only the engine's directory has the file");

      Files.writeString(ofApp, "maxVisits = 9\n");
      Files.writeString(ofEngine, "onnxProvider = cpu\n");
      assertEquals(Map.of(), onnxOptions(launch(command, engine)), "both have it");
    } finally {
      Files.deleteIfExists(ofApp);
      Files.delete(folder);
    }
  }

  /** KataGo 1.18 would split the path and stop before it reads the provider. */
  @Test
  void aCachePathThatKataGoCannotReadIsLeftOut() throws Exception {
    Lizzie.config =
        ConfigTestHelper.createForTests(Files.createDirectories(root.resolve("work,area")));
    Path engine = engine("engines/katago/windows-x64", "openvino-npu");

    assertEquals(
        Map.of("onnxProvider", "openvino", "onnxOpenVINODeviceType", "NPU"),
        onnxOptions(
            launch(List.of(engine.toString(), "gtp", "-config", config.toString()), engine)));
  }

  @Test
  void otherEnginesGetNothing() throws Exception {
    Path own = engine("my-engine", "openvino");
    Path openCl = engine("engines/katago/windows-x64-opencl", "opencl");
    Path unmarked = engine("engines/katago/windows-x64", null);
    for (Path engine : List.of(own, openCl, unmarked)) {
      List<String> command = List.of(engine.toString(), "gtp", "-config", config.toString());
      assertEquals(Map.of(), onnxOptions(launch(command, engine)), engine.toString());
    }

    Path onnx = engine("engines/katago/windows-x64-openvino-gpu", "openvino");
    List<String> remote = List.of("ssh", "host", "katago", "gtp", "-config", config.toString());
    assertEquals(remote, launch(remote, onnx));
  }

  private Path engine(String directory, String marker) throws Exception {
    Path folder = Files.createDirectories(root.resolve(directory));
    if (marker != null) {
      Files.writeString(folder.resolve("lizzieyzy-next-engine-backend.txt"), marker + "\n");
    }
    return Files.writeString(folder.resolve("katago.exe"), "engine");
  }

  private static List<String> launch(List<String> command, Path engine) {
    return KataGoRuntimeHelper.prepareBundledLaunchCommand(command, engine);
  }

  private static Map<String, String> onnxOptions(List<String> command) {
    Map<String, String> options =
        new TreeMap<>(KataGoCommandSpec.parse(command).effectiveOverrides());
    options.keySet().removeIf(key -> !key.toLowerCase(java.util.Locale.ROOT).startsWith("onnx"));
    return options;
  }
}
