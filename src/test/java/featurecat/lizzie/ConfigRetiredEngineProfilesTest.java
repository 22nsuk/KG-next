package featurecat.lizzie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A profile saved with engines that KG-next now refuses at startup (Leela Zero, Pachi) or no
 * longer treats specially (LLZero) still loads, and saving it keeps those engines and options.
 */
class ConfigRetiredEngineProfilesTest {
  @TempDir Path tempDir;

  @Test
  void savedRetiredEnginesAndTheirOptionsSurviveLoadAndSave() throws Exception {
    Path main = writeProfileWithRetiredEngines();

    Config loaded = ConfigTestHelper.createBootstrapped(tempDir);

    assertRetiredEnginesKept(loaded.leelazConfig.getJSONArray("engine-settings-list"));
    assertEquals(0, loaded.uiConfig.getInt("default-engine"));
    assertEquals(2, loaded.uiConfig.getInt("last-engine"));
    assertTrue(loaded.chkLzsaiEngineMem, "Leela/SAI memory option");
    assertTrue(loaded.autoLoadLzsaiEngineMem);
    assertEquals("256", loaded.txtLzsaiEngineMem);
    assertEquals("kept", loaded.leelazConfig.getString("user-engine-marker"));

    loaded.save();

    JSONObject saved = new JSONObject(Files.readString(main));
    assertRetiredEnginesKept(saved.getJSONObject("leelaz").getJSONArray("engine-settings-list"));
    assertEquals(0, saved.getJSONObject("ui").getInt("default-engine"));
    assertTrue(saved.getJSONObject("ui").getBoolean("chk-lzsai-enginemem"));
  }

  private Path writeProfileWithRetiredEngines() throws Exception {
    Config config = ConfigTestHelper.createBootstrapped(tempDir);
    config.save();
    Path main = Path.of(config.getConfigFilePath());
    JSONObject root = new JSONObject(Files.readString(main));
    JSONObject leelaz = root.getJSONObject("leelaz");
    leelaz.put(
        "engine-settings-list",
        new JSONArray()
            .put(engine("Pachi 12.84", "pachi -t =5000", true))
            .put(engine("Leela Zero", "leelaz --gtp -w network.gz", false))
            .put(engine("LLZero", "llzero --gtp", false)));
    leelaz.put("user-engine-marker", "kept");
    JSONObject ui = root.getJSONObject("ui");
    ui.put("default-engine", 0);
    ui.put("last-engine", 2);
    ui.put("autoload-default", true);
    ui.put("chk-lzsai-enginemem", true);
    ui.put("autoload-Lzsai-enginemem", true);
    ui.put("txt-lzsai-enginemem", "256");
    Files.writeString(main, root.toString(2));
    return main;
  }

  private static void assertRetiredEnginesKept(JSONArray engines) {
    assertEquals(3, engines.length(), engines.toString());
    assertEngine(engines.getJSONObject(0), "Pachi 12.84", "pachi -t =5000", true);
    assertEngine(engines.getJSONObject(1), "Leela Zero", "leelaz --gtp -w network.gz", false);
    assertEngine(engines.getJSONObject(2), "LLZero", "llzero --gtp", false);
  }

  private static void assertEngine(
      JSONObject engine, String name, String command, boolean isDefault) {
    assertEquals(name, engine.getString("name"));
    assertEquals(command, engine.getString("command"));
    assertEquals(isDefault, engine.getBoolean("isDefault"), name);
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
}
