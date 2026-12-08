package featurecat.lizzie.analysis.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.AppLocale;
import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.util.Utils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

class RemoteComputeConfigTest {
  @Test
  void windowsCredentialsUsePerUserAppDataInsteadOfPortableWorkDirectory() {
    Path directory =
        RemoteComputeConfig.credentialDirectoryForTests(
            "Windows 11", Map.of("APPDATA", "/users/test/AppData/Roaming"), "/users/test");

    assertEquals(
        Path.of("/users/test/AppData/Roaming", "LizzieYzy Next", "secure-credentials")
            .toAbsolutePath()
            .normalize(),
        directory);
  }

  @Test
  void windowsCredentialsFallBackToUserRoamingProfileWhenAppDataIsUnavailable() {
    Path directory =
        RemoteComputeConfig.credentialDirectoryForTests(
            "Windows 11", Map.of(), "/users/test");

    assertEquals(
        Path.of(
                "/users/test",
                "AppData",
                "Roaming",
                "LizzieYzy Next",
                "secure-credentials")
            .toAbsolutePath()
            .normalize(),
        directory);
  }

  @Test
  void compactDisplayNameKeepsStatusAreaReadable() {
    withResourceBundle(
        AppLocale.SIMPLIFIED_CHINESE.loadBundle(),
        () -> {
          assertEquals(
              "自建算力",
              RemoteComputeConfig.compactDisplayNameForCommand(
                  RemoteComputeConfig.COMMAND_CUSTOM_WS, "自建算力 · compute.example.com"));
          assertEquals(
              "Local KataGo",
              RemoteComputeConfig.compactDisplayNameForCommand(
                  "katago.exe gtp -config default.cfg", "Local KataGo"));
        });
  }

  @Test
  void remoteDisplayNamesFollowThaiLocaleWithoutHanFallbacks() {
    withResourceBundle(
        AppLocale.THAI.loadBundle(),
        () -> {
          String custom =
              RemoteComputeConfig.displayNameForCustomWebSocketUrl(
                  "wss://compute.example.com/katago");

          assertEquals("การคำนวณแบบกำหนดเอง · compute.example.com", custom);
          assertFalse(custom.matches(".*\\p{IsHan}.*"));
        });
  }

  @Test
  void retiredRemoteCommandsStayRemoteAndFailWithoutStartingAProcess() {
    withResourceBundle(
        AppLocale.ENGLISH.loadBundle(),
        () -> {
          String retired = "remote-compute://zhizi";
          assertTrue(RemoteComputeConfig.isRemoteComputeEngineCommand(retired));
          assertTrue(
              RemoteComputeConfig.isRemoteComputeEngineCommand(
                  RemoteComputeConfig.COMMAND_CUSTOM_WS));
          assertFalse(RemoteComputeConfig.isRemoteComputeEngineCommand("katago gtp"));
          assertFalse(RemoteComputeConfig.isCustomWebSocketEngineCommand(retired));

          IOException failure =
              assertThrows(
                  IOException.class, () -> RemoteComputeConfig.createTransportForCommand(retired));
          assertEquals("Unknown remote compute engine.", failure.getMessage());
        });
  }

  @Test
  void savingProviderKeepsKeysOwnedByOtherCode() throws Exception {
    withConfig(
        () -> {
          Lizzie.config.leelazConfig.put(
              RemoteComputeConfig.CONFIG_KEY,
              new JSONObject().put("provider", "local").put("zhizi-identifier", "pending-user"));

          RemoteComputeConfig.State state = RemoteComputeConfig.load();
          state.provider = RemoteComputeConfig.PROVIDER_CUSTOM;
          state.customRemoteCode = "wss://compute.example.com/katago";
          RemoteComputeConfig.save(state);

          JSONObject saved =
              Lizzie.config.leelazConfig.getJSONObject(RemoteComputeConfig.CONFIG_KEY);
          assertEquals(RemoteComputeConfig.PROVIDER_CUSTOM, saved.getString("provider"));
          assertEquals("wss://compute.example.com/katago", saved.getString("custom-remote-code"));
          assertEquals("pending-user", saved.getString("zhizi-identifier"));
          RemoteComputeConfig.State restored = RemoteComputeConfig.load();
          assertEquals(RemoteComputeConfig.PROVIDER_CUSTOM, restored.provider);
          assertEquals("wss://compute.example.com/katago", restored.customRemoteCode);
        });
  }

  @Test
  void switchingBackToLocalPersistsLocalEngineForNextStartup() throws Exception {
    withConfig(
        () -> {
          Path root = Files.createTempDirectory("remote-local-engine-persistence");
          ArrayList<EngineData> engines = new ArrayList<>();
          EngineData local = new EngineData();
          local.commands = usableKataGoCommand(root);
          local.name = "Local KataGo";
          local.isDefault = false;
          engines.add(local);

          EngineData custom = new EngineData();
          custom.commands = RemoteComputeConfig.COMMAND_CUSTOM_WS;
          custom.name = "Custom Compute";
          custom.isDefault = true;
          engines.add(custom);
          Lizzie.config.uiConfig.put("last-engine", 1);
          Utils.saveEngineSettings(engines);

          RemoteComputeConfig.State state = RemoteComputeConfig.load();
          state.provider = RemoteComputeConfig.PROVIDER_CUSTOM;
          RemoteComputeConfig.save(state);

          int localIndex = RemoteComputeConfig.saveLocalProviderAndDefaultEngine();

          assertEquals(0, localIndex);
          assertEquals(RemoteComputeConfig.PROVIDER_LOCAL, RemoteComputeConfig.load().provider);
          ArrayList<EngineData> savedEngines = Utils.getEngineData();
          assertTrue(savedEngines.get(0).isDefault);
          assertFalse(savedEngines.get(1).isDefault);
          assertEquals(0, Lizzie.config.uiConfig.optInt("default-engine", -1));
          assertEquals(0, Lizzie.config.uiConfig.optInt("last-engine", -1));
        });
  }

  @Test
  void switchingBackToLocalKeepsRemoteSelectionWhenEveryLocalEngineIsStale() throws Exception {
    withConfig(
        () -> {
          EngineData stale = new EngineData();
          stale.commands = "missing-katago gtp -config missing.cfg";
          stale.name = "Stale KataGo";

          EngineData custom = new EngineData();
          custom.commands = RemoteComputeConfig.COMMAND_CUSTOM_WS;
          custom.name = "Custom Compute";
          custom.isDefault = true;

          Utils.saveEngineSettings(new ArrayList<>(List.of(stale, custom)));
          Lizzie.config.uiConfig.put("default-engine", 1);
          Lizzie.config.uiConfig.put("last-engine", 1);
          RemoteComputeConfig.State state = RemoteComputeConfig.load();
          state.provider = RemoteComputeConfig.PROVIDER_CUSTOM;
          RemoteComputeConfig.save(state);

          int localIndex = RemoteComputeConfig.saveLocalProviderAndDefaultEngine();

          assertEquals(-1, localIndex);
          assertEquals(RemoteComputeConfig.PROVIDER_CUSTOM, RemoteComputeConfig.load().provider);
          ArrayList<EngineData> savedEngines = Utils.getEngineData();
          assertFalse(savedEngines.get(0).isDefault);
          assertTrue(savedEngines.get(1).isDefault);
          assertEquals(1, Lizzie.config.uiConfig.optInt("default-engine", -1));
          assertEquals(1, Lizzie.config.uiConfig.optInt("last-engine", -1));
        });
  }

  @Test
  void switchingBackToLocalPrefersAUsableEngineOverAStaleSlot() throws Exception {
    withConfig(
        () -> {
          Path root = Files.createTempDirectory("remote-local-engine-selection");
          Path executable = Files.write(root.resolve("katago"), new byte[] {1});
          Path model = Files.write(root.resolve("default.bin.gz"), new byte[] {1});
          Path gtpConfig = Files.write(root.resolve("gtp.cfg"), new byte[] {1});

          EngineData stale = new EngineData();
          stale.commands =
              quote(root.resolve("missing-katago"))
                  + " gtp -model "
                  + quote(model)
                  + " -config "
                  + quote(gtpConfig);
          stale.name = "Stale KataGo";

          EngineData usable = new EngineData();
          usable.commands =
              quote(executable)
                  + " gtp -model "
                  + quote(model)
                  + " -config "
                  + quote(gtpConfig);
          usable.name = "Usable KataGo";

          EngineData custom = new EngineData();
          custom.commands = RemoteComputeConfig.COMMAND_CUSTOM_WS;
          custom.name = "Custom Compute";
          custom.isDefault = true;

          Utils.saveEngineSettings(new ArrayList<>(List.of(stale, usable, custom)));

          int localIndex = RemoteComputeConfig.saveLocalProviderAndDefaultEngine();

          assertEquals(1, localIndex);
          ArrayList<EngineData> savedEngines = Utils.getEngineData();
          assertFalse(savedEngines.get(0).isDefault);
          assertTrue(savedEngines.get(1).isDefault);
          assertFalse(savedEngines.get(2).isDefault);
        });
  }

  @Test
  void customWebSocketUrlIsNormalizedAndRecognized() {
    assertEquals(
        "wss://example.com/katago?token=abc",
        RemoteComputeConfig.normalizeCustomWebSocketUrl(
            "  二维码内容: wss://example.com/katago?token=abc  "));
    assertEquals(
        "ws://127.0.0.1:2718",
        RemoteComputeConfig.normalizeCustomWebSocketUrl("完善：//127.0.0.1：2718"));
    assertEquals(
        "ws://127.0.0.1:2718",
        RemoteComputeConfig.normalizeCustomWebSocketUrl("ｗｓ：／／127.0.0.1：2718"));
    assertTrue(RemoteComputeConfig.isCustomWebSocketUrl("ws://127.0.0.1:2718"));
    assertTrue(RemoteComputeConfig.isCustomWebSocketUrl("完善：//127.0.0.1：2718"));
    assertTrue(RemoteComputeConfig.isCustomWebSocketUrl("wss://remote.example.com/katago"));
    assertFalse(RemoteComputeConfig.isCustomWebSocketUrl("http://remote.example.com/katago"));
    assertFalse(RemoteComputeConfig.isCustomWebSocketUrl("remote.example.com/katago"));
  }

  @Test
  void customWebSocketEngineCanBecomeDefaultAndLocalSwitchSkipsIt() throws Exception {
    withConfig(
        () -> {
          Path root = Files.createTempDirectory("remote-custom-local-engine");
          String localCommand = usableKataGoCommand(root);
          withResourceBundle(
                AppLocale.ENGLISH.loadBundle(),
                () -> {
                  ArrayList<EngineData> engines = new ArrayList<>();
                  EngineData local = new EngineData();
                  local.commands = localCommand;
                  local.name = "Local KataGo";
                  local.isDefault = false;
                  engines.add(local);
                  Utils.saveEngineSettings(engines);

                  RemoteComputeConfig.State state = RemoteComputeConfig.load();
                  state.provider = RemoteComputeConfig.PROVIDER_CUSTOM;
                  state.customRemoteCode = "wss://compute.example.com/katago";
                  RemoteComputeConfig.save(state);

                  int customIndex = RemoteComputeConfig.createOrUpdateCustomWebSocketEngine(true);

                  ArrayList<EngineData> savedEngines = Utils.getEngineData();
                  assertEquals(1, customIndex);
                  assertEquals(
                      RemoteComputeConfig.COMMAND_CUSTOM_WS,
                      savedEngines.get(customIndex).commands);
                  assertEquals(
                      "Custom Compute · compute.example.com", savedEngines.get(customIndex).name);
                  assertTrue(savedEngines.get(customIndex).isDefault);
                  assertEquals(1, Lizzie.config.uiConfig.optInt("last-engine", -1));

                  int localIndex = RemoteComputeConfig.saveLocalProviderAndDefaultEngine();

                  savedEngines = Utils.getEngineData();
                  assertEquals(0, localIndex);
                  assertTrue(savedEngines.get(0).isDefault);
                  assertFalse(savedEngines.get(customIndex).isDefault);
                  assertEquals(0, Lizzie.config.uiConfig.optInt("last-engine", -1));
                });
        });
  }

  private static void withResourceBundle(ResourceBundle bundle, Runnable action) {
    ResourceBundle previous = Lizzie.resourceBundle;
    try {
      Lizzie.resourceBundle = bundle;
      action.run();
    } finally {
      Lizzie.resourceBundle = previous;
    }
  }

  private static String quote(Path path) {
    return "\"" + path.toAbsolutePath().normalize() + "\"";
  }

  private static String usableKataGoCommand(Path root) throws Exception {
    Path executable = Files.write(root.resolve("katago"), new byte[] {1});
    Path model = Files.write(root.resolve("default.bin.gz"), new byte[] {1});
    Path gtpConfig = Files.write(root.resolve("gtp.cfg"), new byte[] {1});
    return quote(executable)
        + " gtp -model "
        + quote(model)
        + " -config "
        + quote(gtpConfig);
  }

  private static void withConfig(ThrowingRunnable action) throws Exception {
    Config previousConfig = Lizzie.config;
    Path runtimeRoot = Files.createTempDirectory("remote-compute-config");
    try {
      Config config = ConfigTestHelper.createForTests(runtimeRoot);
      config.config = new JSONObject();
      config.leelazConfig = new JSONObject();
      config.uiConfig = new JSONObject();
      config.config.put("leelaz", config.leelazConfig);
      config.config.put("ui", config.uiConfig);
      Lizzie.config = config;
      action.run();
    } finally {
      Lizzie.config = previousConfig;
    }
  }

  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
