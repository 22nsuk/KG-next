package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.remote.SshCredentialTestStore;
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
 * Starts the real application from a profile that still selects the retired Zhizi Cloud engine. The
 * probe JVM uses an in-memory credential store, so no system keychain is read or changed.
 */
class RetiredZhiziStartupDesktopTest {
  private static final String ACCOUNT = "retired-account";

  @Test
  void startsWithoutTheRetiredEngineAndForgetsItsStoredLogin() throws Exception {
    DesktopProbeProcess.requireDisplay();
    Path result =
        DesktopProbeProcess.run(
            RetiredZhiziStartupDesktopTest.class, "retired-zhizi-startup", List.of(), List.of());
    assertEquals("PASS", Files.readString(result));
  }

  public static void main(String[] args) throws Exception {
    Path work = Path.of(args[0]);
    Path result = Path.of(args[1]);
    int exit = 1;
    try {
      SshCredentialTestStore store = new SshCredentialTestStore();
      store.values.put("ACCOUNT_TOKEN:" + ACCOUNT, "legacy-test-token");
      store.values.put("PASSWORD:" + ACCOUNT, "legacy-test-password");
      store.values.put("SSH_ENGINE_PASSWORD:ssh-entry", "kept-ssh-password");
      store.install();
      Path configFile = work.resolve("config.txt");
      Files.writeString(configFile, legacyProfile().toString(2));
      System.setProperty("lizzie.work.dir", work.toString());

      Lizzie.main(new String[0]);
      await(
          () ->
              Lizzie.frame != null
                  && Lizzie.frame.isShowing()
                  && Lizzie.engineManager != null
                  && Lizzie.engineManager.engineList != null);
      SwingUtilities.invokeAndWait(() -> {});

      assertTrue(Lizzie.engineManager.engineList.isEmpty(), "The retired engine must not load");
      String saved = Files.readString(configFile);
      assertFalse(saved.contains("remote-compute://zhizi"), saved);
      assertFalse(saved.contains("legacy-test-token"), saved);
      assertFalse(saved.contains(ACCOUNT), "The forgotten login must not be retried");
      JSONObject root = new JSONObject(saved);
      assertEquals(0, root.getJSONObject("leelaz").getJSONArray("engine-settings-list").length());
      JSONObject remote = root.getJSONObject("leelaz").getJSONObject("remote-compute");
      assertEquals("local", remote.getString("provider"));
      assertEquals("wss://compute.example.com/katago", remote.getString("custom-remote-code"));
      assertEquals(-1, root.getJSONObject("ui").getInt("default-engine"));
      assertFalse(
          Lizzie.config
              .uiConfig
              .optString("analysis-engine-command", "")
              .contains("remote-compute://"));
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

  private static JSONObject legacyProfile() {
    JSONObject zhiziEngine =
        new JSONObject()
            .put("name", "Zhizi Cloud B28")
            .put("command", "remote-compute://zhizi?model=b28")
            .put("isDefault", true)
            .put("preload", false)
            .put("useJavaSSH", false)
            .put("komi", 7.5)
            .put("width", 19)
            .put("height", 19);
    JSONObject remote =
        new JSONObject()
            .put("provider", "zhizi")
            .put("custom-remote-code", "wss://compute.example.com/katago")
            .put("zhizi-identifier", ACCOUNT)
            .put("remember-zhizi-token", true)
            .put("zhizi-account-token", "legacy-test-token");
    return new JSONObject()
        .put(
            "leelaz",
            new JSONObject()
                .put("engine-settings-list", new JSONArray().put(zhiziEngine))
                .put("remote-compute", remote))
        .put("logging", new JSONObject().put("diagnostics-enabled", false))
        .put(
            "ui",
            new JSONObject()
                .put("autoload-default", true)
                .put("default-engine", 0)
                .put("last-engine", 0)
                .put("analysis-engine-command", "remote-compute://zhizi?model=b28")
                .put("analysis-engine-command-customized", true)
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
