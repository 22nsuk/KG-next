package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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
 * Starts the real application with a home folder and a work directory that the removed strength
 * estimate used: its policy cache in the home folder and its saved setting must be gone after the
 * first start. Models the user imported into the work directory stay.
 */
class RetiredStrengthStartupDesktopTest {
  private static final String RETIRED_KEY = "strength-humansl-background-enabled";

  private static final String KEY = "0123456789abcdef".repeat(4);

  /**
   * Holds the probe's home folder and is where the probe process starts. A field rather than a
   * method parameter, so the JUnit report keeps the plain method name that run_local_ci requires.
   */
  @TempDir Path launchDirectory;

  @Test
  void firstStartRemovesThePolicyCacheAndItsSetting() throws Exception {
    DesktopProbeProcess.requireDisplay();
    Path home = Files.createDirectory(launchDirectory.resolve("home"));
    Path result =
        DesktopProbeProcess.run(
            RetiredStrengthStartupDesktopTest.class,
            "retired-strength-startup",
            List.of("-Duser.home=" + home),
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
      Path home = Path.of(System.getProperty("user.home"));
      assertNotEquals(work.toRealPath(), home.toRealPath(), "The home folder is not the work dir");
      Path lizzieHome = home.resolve(".lizzie");
      Path cache = Files.createDirectories(lizzieHome.resolve("strength-humansl40-policy-cache"));
      Path logs = Files.createDirectory(cache.resolve("engine-logs"));
      List<Path> estimateFiles =
          List.of(
              Files.writeString(cache.resolve(KEY + ".json"), "{\"humanPolicy\":[]}"),
              Files.writeString(cache.resolve(KEY + "42.tmp"), "{"),
              Files.writeString(cache.resolve("policy-analysis.cfg"), "numAnalysisThreads = 4\n"),
              Files.writeString(logs.resolve("20261019-084812-1A2B3C4D.log"), "log"));
      Path importedModel =
          Files.writeString(
              Files.createDirectories(work.resolve("strength-models").resolve("imported"))
                  .resolve("model.json"),
              "{}");
      Path config = work.resolve("config.txt");
      Files.writeString(config, profile().toString(2));
      System.setProperty("lizzie.work.dir", work.toString());

      Lizzie.main(new String[0]);
      await("the main window", () -> Lizzie.frame != null && Lizzie.frame.isShowing());
      SwingUtilities.invokeAndWait(() -> {});
      // Startup does not wait for the cache, so wait for its removal and the log line after it.
      Path appLog = work.resolve("logs").resolve("app.log");
      await(
          "the policy cache to be removed and logged",
          () ->
              !Files.exists(lizzieHome, LinkOption.NOFOLLOW_LINKS)
                  && logContains(appLog, "Removed the retired strength estimate policy cache"));

      for (Path file : estimateFiles) assertFalse(Files.exists(file), file.toString());
      assertTrue(Files.isRegularFile(importedModel), "Imported models stay for the user to delete");
      JSONObject ui = new JSONObject(Files.readString(config)).getJSONObject("ui");
      assertFalse(ui.has(RETIRED_KEY), RETIRED_KEY);
      assertEquals(
          "coach.bin.gz", ui.getString("katago-human-sl-model-path"), "AI Coach settings stay");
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
            .put("katago-human-sl-model-path", "coach.bin.gz")
            .put(RETIRED_KEY, true);
    return new JSONObject()
        .put("leelaz", new JSONObject().put("engine-settings-list", new JSONArray()))
        .put("logging", new JSONObject().put("diagnostics-enabled", false))
        .put("ui", ui);
  }

  private static boolean logContains(Path log, String text) {
    try {
      return Files.isRegularFile(log) && Files.readString(log).contains(text);
    } catch (java.io.IOException unreadable) {
      return false;
    }
  }

  private static void await(String what, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + 60_000_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("Timed out waiting for " + what);
      }
      Thread.sleep(50);
    }
  }
}
