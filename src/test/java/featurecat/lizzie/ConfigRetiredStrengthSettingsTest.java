package featurecat.lizzie;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The setting the removed strength estimate saved in the main profile. */
class ConfigRetiredStrengthSettingsTest {
  private static final String RETIRED_KEY = "strength-humansl-background-enabled";

  @TempDir Path tempDir;

  @Test
  void loadingRemovesOnlyTheRetiredStrengthSetting() throws Exception {
    Config initial = ConfigTestHelper.createBootstrapped(tempDir);
    initial.save();
    Path main = Path.of(initial.getConfigFilePath());
    Path persist = Path.of(initial.getPersistFilePath());
    JSONObject root = read(main);
    root.getJSONObject("ui")
        .put(RETIRED_KEY, true)
        .put("katago-human-sl-model-path", "human-sl-models/coach.bin.gz")
        .put("custom-user-setting", "keep");
    root.put(RETIRED_KEY, "outside ui is not the strength setting");
    Files.writeString(main, root.toString(2));
    JSONObject before = read(main);
    byte[] persistBefore = Files.readAllBytes(persist);

    Config loaded = ConfigTestHelper.createBootstrapped(tempDir);

    JSONObject expected = new JSONObject(before.toString());
    expected.getJSONObject("ui").remove(RETIRED_KEY);
    assertEquals(expected.toMap(), read(main).toMap(), "Only the retired key may change");
    assertFalse(loaded.uiConfig.has(RETIRED_KEY));
    assertEquals(
        "human-sl-models/coach.bin.gz",
        loaded.uiConfig.getString("katago-human-sl-model-path"),
        "The AI Coach model choice stays");
    assertEquals("keep", loaded.uiConfig.getString("custom-user-setting"));
    assertArrayEquals(persistBefore, Files.readAllBytes(persist), "Layout file is not touched");

    byte[] mainAfter = Files.readAllBytes(main);
    ConfigTestHelper.createBootstrapped(tempDir);
    assertArrayEquals(mainAfter, Files.readAllBytes(main), "Removal must be idempotent");
  }

  @Test
  void aJsonNullValueIsRemovedToo() throws Exception {
    Config initial = ConfigTestHelper.createBootstrapped(tempDir);
    initial.save();
    Path main = Path.of(initial.getConfigFilePath());
    JSONObject root = read(main);
    root.getJSONObject("ui").put(RETIRED_KEY, JSONObject.NULL);
    Files.writeString(main, root.toString(2));

    ConfigTestHelper.createBootstrapped(tempDir);

    assertFalse(read(main).getJSONObject("ui").has(RETIRED_KEY));
  }

  @Test
  void aProfileWithoutTheSettingIsNotRewritten() throws Exception {
    Config initial = ConfigTestHelper.createBootstrapped(tempDir);
    initial.save();
    Path main = Path.of(initial.getConfigFilePath());
    // Config writes indented JSON, so a rewrite would change these compact bytes.
    Files.writeString(main, read(main).toString());
    byte[] before = Files.readAllBytes(main);
    assertFalse(new String(before, UTF_8).contains(RETIRED_KEY));

    ConfigTestHelper.createBootstrapped(tempDir);

    assertArrayEquals(before, Files.readAllBytes(main), "Nothing to remove, so no rewrite");
  }

  private static JSONObject read(Path path) throws IOException {
    return new JSONObject(Files.readString(path));
  }
}
