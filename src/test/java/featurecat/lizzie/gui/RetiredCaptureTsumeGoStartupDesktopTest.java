package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import featurecat.lizzie.Lizzie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Starts the real application in a work directory that the removed tsumego screen-capture helper
 * used: its extracted jar and its saved settings must be gone after the first start. The process
 * starts in another folder that holds the copy older builds extracted to the current directory;
 * that copy stays, because only the work directory is cleaned.
 */
class RetiredCaptureTsumeGoStartupDesktopTest {
  private static final List<String> RETIRED_KEYS =
      List.of(
          "capture-black-offset",
          "capture-black-percent",
          "capture-white-offset",
          "capture-white-percent",
          "capture-gray-percent");

  /**
   * Where the probe process starts. A field rather than a method parameter, so the JUnit report
   * keeps the plain method name that run_local_ci requires.
   */
  @TempDir Path launchDirectory;

  @Test
  void firstStartRemovesTheExtractedHelperAndItsSettings() throws Exception {
    DesktopProbeProcess.requireDisplay();
    Path result =
        DesktopProbeProcess.run(
            RetiredCaptureTsumeGoStartupDesktopTest.class,
            "retired-capture-tsumego-startup",
            List.of(),
            List.of(),
            Map.of(),
            90,
            null,
            launchDirectory);
    assertEquals("PASS", Files.readString(result));
  }

  public static void main(String[] args) throws Exception {
    Path work = Path.of(args[0]);
    Path result = Path.of(args[1]);
    int exit = 1;
    try {
      Path currentDirectory = Path.of("").toAbsolutePath();
      assertNotEquals(
          work.toRealPath(), currentDirectory.toRealPath(), "Start outside the work directory");
      Path folder = Files.createDirectories(work.resolve("captureTsumeGo"));
      Path jar = Files.write(folder.resolve("CaptureTsumeGo1.2.jar"), new byte[] {'P', 'K', 3, 4});
      // Builds before b493939f extracted the jar relative to the current directory.
      byte[] olderCopy = {'P', 'K', 3, 4, 'c', 'w', 'd'};
      Path olderJar =
          Files.write(
              Files.createDirectories(currentDirectory.resolve("captureTsumeGo"))
                  .resolve("CaptureTsumeGo1.2.jar"),
              olderCopy);
      Path config = work.resolve("config.txt");
      Files.writeString(config, profile().toString(2));
      System.setProperty("lizzie.work.dir", work.toString());

      Lizzie.main(new String[0]);
      await(() -> Lizzie.frame != null && Lizzie.frame.isShowing());
      SwingUtilities.invokeAndWait(() -> {});

      assertFalse(Files.exists(jar), "The extracted helper jar must be removed");
      assertFalse(Files.exists(folder), "Its empty folder must be removed");
      assertArrayEquals(
          olderCopy, Files.readAllBytes(olderJar), "A copy outside the work directory stays");
      JSONObject ui = new JSONObject(Files.readString(config)).getJSONObject("ui");
      for (String key : RETIRED_KEYS) assertFalse(ui.has(key), key);
      assertEquals(2, ui.getInt("tsume-go-wall-distance"), "Tsumego frame settings stay");
      Files.writeString(result, "PASS");
      exit = 0;
    } catch (Throwable failure) {
      failure.printStackTrace();
      Files.writeString(result, failure.toString());
    } finally {
      System.exit(exit);
    }
  }

  private static JSONObject profile() {
    JSONObject ui =
        new JSONObject()
            .put("autoload-default", true)
            .put("default-engine", -1)
            .put("last-engine", -1)
            .put("first-time-load", false)
            .put("play-sound", false)
            .put("tsume-go-wall-distance", 2);
    for (String key : RETIRED_KEYS) ui.put(key, 90);
    return new JSONObject()
        .put("leelaz", new JSONObject().put("engine-settings-list", new JSONArray()))
        .put("logging", new JSONObject().put("diagnostics-enabled", false))
        .put("ui", ui);
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + 60_000_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("Timed out waiting for application startup");
      }
      Thread.sleep(50);
    }
  }
}
