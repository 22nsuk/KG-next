package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.remote.SshCredentialTestStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

/**
 * Starts the real application with the settings file and remembered API key of the retired AI
 * commentary feature. The probe JVM uses an in-memory credential store, so no system keychain is
 * read or changed.
 */
class RetiredAiCommentaryStartupDesktopTest {
  /** The account the retired feature used for https://api.example.com/v1. */
  private static final String ACCOUNT = "ai-commentary:53aee2ca762b9729196afeef";

  @Test
  void firstStartDeletesTheRememberedKeyAndTheSettingsFile() throws Exception {
    DesktopProbeProcess.requireDisplay();
    Path result =
        DesktopProbeProcess.run(
            RetiredAiCommentaryStartupDesktopTest.class,
            "retired-ai-commentary-startup",
            List.of(),
            List.of());
    assertEquals("PASS", Files.readString(result));
  }

  public static void main(String[] args) throws Exception {
    Path work = Path.of(args[0]);
    Path result = Path.of(args[1]);
    int exit = 1;
    try {
      SshCredentialTestStore store = new SshCredentialTestStore();
      store.values.put("API_KEY:" + ACCOUNT, "retired-test-key");
      store.values.put("SSH_ENGINE_PASSWORD:ssh-entry", "kept-ssh-password");
      store.install();
      store.installForRetiredAiCommentary();
      Path settings = work.resolve("teacher.properties");
      Files.writeString(
          settings,
          "baseUrl=https\\://api.example.com/v1\nmodel=test-model\nrememberApiKey=true\n",
          StandardCharsets.ISO_8859_1);
      Files.writeString(work.resolve("config.txt"), profile().toString(2));
      System.setProperty("lizzie.work.dir", work.toString());

      Lizzie.main(new String[0]);
      await(() -> Lizzie.frame != null && Lizzie.frame.isShowing());
      SwingUtilities.invokeAndWait(() -> {});

      assertFalse(Files.exists(settings), "The retired settings file must be removed");
      assertEquals(Map.of("SSH_ENGINE_PASSWORD:ssh-entry", "kept-ssh-password"), store.values);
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
    return new JSONObject()
        .put("leelaz", new JSONObject().put("engine-settings-list", new JSONArray()))
        .put("logging", new JSONObject().put("diagnostics-enabled", false))
        .put(
            "ui",
            new JSONObject()
                .put("autoload-default", true)
                .put("default-engine", -1)
                .put("last-engine", -1)
                .put("first-time-load", false)
                .put("play-sound", false));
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
