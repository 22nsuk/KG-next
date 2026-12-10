package featurecat.lizzie;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Settings the removed tsumego screen-capture helper saved in the main profile. */
class ConfigRetiredCaptureTsumeGoSettingsTest {
  private static final List<String> RETIRED_KEYS =
      List.of(
          "capture-black-offset",
          "capture-black-percent",
          "capture-white-offset",
          "capture-white-percent",
          "capture-gray-percent");

  @TempDir Path tempDir;

  @Test
  void loadingRemovesOnlyTheRetiredCaptureSettings() throws Exception {
    Config initial = ConfigTestHelper.createBootstrapped(tempDir);
    initial.save();
    Path main = Path.of(initial.getConfigFilePath());
    Path persist = Path.of(initial.getPersistFilePath());
    JSONObject root = read(main);
    JSONObject ui = root.getJSONObject("ui");
    int value = 100;
    for (String key : RETIRED_KEYS) ui.put(key, value++);
    ui.put("tsume-go-wall-distance", 3);
    ui.put("custom-user-setting", "keep");
    root.put("capture-black-offset", "outside ui is not a capture setting");
    Files.writeString(main, root.toString(2));
    JSONObject before = read(main);
    byte[] persistBefore = Files.readAllBytes(persist);

    Config loaded = ConfigTestHelper.createBootstrapped(tempDir);

    JSONObject expected = new JSONObject(before.toString());
    for (String key : RETIRED_KEYS) expected.getJSONObject("ui").remove(key);
    assertEquals(expected.toMap(), read(main).toMap(), "Only the retired keys may change");
    for (String key : RETIRED_KEYS) assertFalse(loaded.uiConfig.has(key), key);
    assertEquals(3, loaded.tsumeGoWallDistance, "The tsumego frame settings stay");
    assertEquals("keep", loaded.uiConfig.getString("custom-user-setting"));
    assertArrayEquals(persistBefore, Files.readAllBytes(persist), "Layout file is not touched");

    byte[] mainAfter = Files.readAllBytes(main);
    ConfigTestHelper.createBootstrapped(tempDir);
    assertArrayEquals(mainAfter, Files.readAllBytes(main), "Removal must be idempotent");
  }

  @Test
  void jsonNullRetiredValuesAreRemovedToo() throws Exception {
    Config initial = ConfigTestHelper.createBootstrapped(tempDir);
    initial.save();
    Path main = Path.of(initial.getConfigFilePath());
    JSONObject root = read(main);
    for (String key : RETIRED_KEYS) root.getJSONObject("ui").put(key, JSONObject.NULL);
    Files.writeString(main, root.toString(2));

    ConfigTestHelper.createBootstrapped(tempDir);

    JSONObject ui = read(main).getJSONObject("ui");
    for (String key : RETIRED_KEYS) assertFalse(ui.has(key), key);
  }

  @Test
  void aProfileWithoutCaptureSettingsIsNotRewritten() throws Exception {
    Config initial = ConfigTestHelper.createBootstrapped(tempDir);
    initial.save();
    Path main = Path.of(initial.getConfigFilePath());
    // Config writes indented JSON, so a rewrite would change these compact bytes.
    Files.writeString(main, read(main).toString());
    byte[] before = Files.readAllBytes(main);
    assertTrue(RETIRED_KEYS.stream().noneMatch(key -> new String(before, UTF_8).contains(key)));

    ConfigTestHelper.createBootstrapped(tempDir);

    assertArrayEquals(before, Files.readAllBytes(main), "Nothing to remove, so no rewrite");
  }

  private static JSONObject read(Path path) throws IOException {
    return new JSONObject(Files.readString(path));
  }
}
