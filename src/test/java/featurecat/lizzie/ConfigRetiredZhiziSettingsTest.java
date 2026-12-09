package featurecat.lizzie;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.analysis.remote.RemoteComputeConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A profile saved while the retired Zhizi Cloud service was built in still loads. */
class ConfigRetiredZhiziSettingsTest {
  private static final String CUSTOM_LINK = "wss://compute.example.com/katago";

  @TempDir Path tempDir;

  @Test
  void startupCleansLeftoverZhiziSettingsAndKeepsTheRestOfTheProfile() throws Exception {
    String localCommand = usableKataGoCommand();
    Path main = writeLegacyProfile(localCommand);

    Config loaded = ConfigTestHelper.createBootstrapped(tempDir);

    String saved = Files.readString(main);
    assertFalse(saved.contains("remote-compute://zhizi"), saved);
    assertFalse(saved.contains("legacy-test-token"));
    assertFalse(saved.contains("legacy-test-password"));
    JSONArray engines = loaded.leelazConfig.getJSONArray("engine-settings-list");
    assertEquals(2, engines.length());
    assertEquals("Local KataGo", engines.getJSONObject(0).getString("name"));
    assertEquals(localCommand, engines.getJSONObject(0).getString("command"));
    assertTrue(engines.getJSONObject(0).getBoolean("isDefault"));
    assertEquals("Self-hosted", engines.getJSONObject(1).getString("name"));
    assertFalse(engines.getJSONObject(1).getBoolean("isDefault"));
    assertEquals(0, loaded.uiConfig.getInt("default-engine"));
    assertEquals(0, loaded.uiConfig.getInt("last-engine"));
    assertTrue(loaded.uiConfig.getBoolean("autoload-default"));
    assertFalse(
        loaded.uiConfig.optString("analysis-engine-command", "").contains("remote-compute://"));
    assertFalse(loaded.uiConfig.optBoolean("analysis-engine-command-customized", false));
    JSONObject remote = loaded.leelazConfig.getJSONObject(RemoteComputeConfig.CONFIG_KEY);
    assertEquals(RemoteComputeConfig.PROVIDER_LOCAL, remote.getString("provider"));
    assertEquals(CUSTOM_LINK, remote.getString("custom-remote-code"));
    // The system credential store still holds this login until application startup deletes it.
    assertEquals("retired-account", remote.getString("zhizi-identifier"));
    assertEquals("kept", loaded.leelazConfig.getString("user-engine-marker"));
    assertEquals("kept", loaded.uiConfig.getString("user-ui-marker"));

    byte[] cleaned = Files.readAllBytes(main);
    ConfigTestHelper.createBootstrapped(tempDir);
    assertArrayEquals(cleaned, Files.readAllBytes(main), "Cleanup must be idempotent");
  }

  private Path writeLegacyProfile(String localCommand) throws Exception {
    Config config = ConfigTestHelper.createBootstrapped(tempDir);
    config.save();
    Path main = Path.of(config.getConfigFilePath());
    JSONObject root = new JSONObject(Files.readString(main));
    JSONObject leelaz = root.getJSONObject("leelaz");
    leelaz.put(
        "engine-settings-list",
        new JSONArray()
            .put(engine("Zhizi Cloud B28", "remote-compute://zhizi?model=b28", true))
            .put(engine("Local KataGo", localCommand, false))
            .put(engine("Self-hosted", RemoteComputeConfig.COMMAND_CUSTOM_WS, false)));
    leelaz.put(
        RemoteComputeConfig.CONFIG_KEY,
        new JSONObject()
            .put("provider", "zhizi")
            .put("custom-remote-code", CUSTOM_LINK)
            .put("zhizi-identifier", "retired-account")
            .put("zhizi-args", "-model b28")
            .put("zhizi-engine-catalog", new JSONArray().put(new JSONObject().put("id", "b28")))
            .put("remember-zhizi-token", true)
            .put("remember-zhizi-password", true)
            .put("zhizi-account-token", "legacy-test-token")
            .put("zhizi-password-v1", "legacy-test-password"));
    leelaz.put("user-engine-marker", "kept");
    JSONObject ui = root.getJSONObject("ui");
    ui.put("default-engine", 0);
    ui.put("last-engine", 0);
    ui.put("autoload-default", true);
    ui.put("analysis-engine-command", "remote-compute://zhizi?model=b28");
    ui.put("analysis-engine-command-customized", true);
    ui.put("user-ui-marker", "kept");
    Files.writeString(main, root.toString(2));
    return main;
  }

  private static JSONObject engine(String name, String command, boolean isDefault) {
    return new JSONObject()
        .put("name", name)
        .put("command", command)
        .put("isDefault", isDefault)
        .put("useJavaSSH", false)
        .put("preload", false)
        .put("komi", 7.5)
        .put("width", 19)
        .put("height", 19);
  }

  private String usableKataGoCommand() throws Exception {
    Path engineDirectory = Files.createDirectories(tempDir.resolve("local-engine"));
    Path executable = Files.write(engineDirectory.resolve("katago"), new byte[] {1});
    Path model = Files.write(engineDirectory.resolve("default.bin.gz"), new byte[] {1});
    Path gtpConfig = Files.write(engineDirectory.resolve("gtp.cfg"), new byte[] {1});
    return quote(executable) + " gtp -model " + quote(model) + " -config " + quote(gtpConfig);
  }

  private static String quote(Path path) {
    return "\"" + path.toAbsolutePath().normalize() + "\"";
  }
}
