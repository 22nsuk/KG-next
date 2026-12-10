package featurecat.lizzie.analysis.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RetiredAiCommentarySettingsTest {
  /** What the retired feature's TeacherSettings.credentialAccount returned, captured from 4b746e0f. */
  private static final String DEFAULT_ACCOUNT = "ai-commentary:d9617135d6fdd0a2cde722d6";

  private static final String EXAMPLE_ACCOUNT = "ai-commentary:53aee2ca762b9729196afeef";
  private static final String LOOPBACK_ACCOUNT = "ai-commentary:75a5be964d6e0f344c4bd3cf";

  @TempDir Path workDirectory;

  @Test
  void accountsMatchTheRetiredFeature() {
    assertEquals(DEFAULT_ACCOUNT, RetiredAiCommentarySettings.account(null));
    assertEquals(DEFAULT_ACCOUNT, RetiredAiCommentarySettings.account(" "));
    assertEquals(DEFAULT_ACCOUNT, RetiredAiCommentarySettings.account("https://api.openai.com/v1"));
    assertEquals(
        EXAMPLE_ACCOUNT, RetiredAiCommentarySettings.account("  https://api.example.com/v1//  "));
    assertEquals(LOOPBACK_ACCOUNT, RetiredAiCommentarySettings.account("http://127.0.0.1:8080/v1/"));
  }

  @Test
  void deletesTheRememberedKeyThenTheSettingsFileAndKeepsOtherSecrets() throws Exception {
    Path settings =
        writeSettings("baseUrl=https\\://api.example.com/v1\nmodel=test-model\nrememberApiKey=true\n");
    MemoryStore store = new MemoryStore();
    store.put(CredentialStore.Kind.API_KEY, EXAMPLE_ACCOUNT, "retired-test-key");
    store.put(CredentialStore.Kind.API_KEY, DEFAULT_ACCOUNT, "other-provider-key");
    store.put(CredentialStore.Kind.SSH_ENGINE_PASSWORD, EXAMPLE_ACCOUNT, "ssh-password");

    assertTrue(RetiredAiCommentarySettings.forgetStoredApiKey(workDirectory, store));

    assertFalse(Files.exists(settings));
    assertEquals(
        Map.of(
            CredentialStore.Kind.API_KEY + ":" + DEFAULT_ACCOUNT, "other-provider-key",
            CredentialStore.Kind.SSH_ENGINE_PASSWORD + ":" + EXAMPLE_ACCOUNT, "ssh-password"),
        store.values);

    int deletes = store.deletes;
    assertFalse(RetiredAiCommentarySettings.forgetStoredApiKey(workDirectory, store));
    assertEquals(deletes, store.deletes, "Nothing is left to delete after the first start");
  }

  @Test
  void settingsWithoutABaseUrlUseTheDefaultProviderAccount() throws Exception {
    Path settings = writeSettings("rememberApiKey=true\n");
    MemoryStore store = new MemoryStore();
    store.put(CredentialStore.Kind.API_KEY, DEFAULT_ACCOUNT, "retired-test-key");

    assertTrue(RetiredAiCommentarySettings.forgetStoredApiKey(workDirectory, store));

    assertFalse(Files.exists(settings));
    assertTrue(store.values.isEmpty());
  }

  @Test
  void failedKeyDeletionKeepsTheSettingsSoTheNextStartRetries() throws Exception {
    Path settings = writeSettings("baseUrl=https\\://api.example.com/v1\nrememberApiKey=true\n");
    MemoryStore store = new MemoryStore();
    store.put(CredentialStore.Kind.API_KEY, EXAMPLE_ACCOUNT, "retired-test-key");
    store.failDeletes = true;

    assertFalse(RetiredAiCommentarySettings.forgetStoredApiKey(workDirectory, store));

    assertTrue(Files.exists(settings));
    assertEquals(1, store.deletes);

    store.failDeletes = false;
    assertTrue(RetiredAiCommentarySettings.forgetStoredApiKey(workDirectory, store));
    assertFalse(Files.exists(settings));
    assertTrue(store.values.isEmpty());
  }

  @Test
  void rememberedKeyWaitsForAnUnavailableStore() throws Exception {
    Path settings = writeSettings("baseUrl=https\\://api.example.com/v1\nrememberApiKey=true\n");
    MemoryStore store = new MemoryStore();
    store.put(CredentialStore.Kind.API_KEY, EXAMPLE_ACCOUNT, "retired-test-key");
    store.available = false;

    assertFalse(RetiredAiCommentarySettings.forgetStoredApiKey(workDirectory, store));

    assertTrue(Files.exists(settings));
    assertEquals(0, store.deletes);

    store.available = true;
    assertTrue(RetiredAiCommentarySettings.forgetStoredApiKey(workDirectory, store));
    assertFalse(Files.exists(settings));
    assertTrue(store.values.isEmpty());
  }

  @Test
  void settingsWithoutARememberedKeyGoEvenWhenTheStoreIsUnavailable() throws Exception {
    // Builds before the credential store kept the key in this file as plain text.
    Path settings =
        writeSettings(
            "baseUrl=https\\://api.example.com/v1\nrememberApiKey=false\napiKey=legacy-plain-key\n");
    MemoryStore store = new MemoryStore();
    store.available = false;

    assertTrue(RetiredAiCommentarySettings.forgetStoredApiKey(workDirectory, store));

    assertFalse(Files.exists(settings));
    assertEquals(0, store.deletes);
  }

  @Test
  void linuxSecretServiceErrorKeepsTheSettingsSoTheNextStartRetries() throws Exception {
    Path settings = writeSettings("baseUrl=https\\://api.example.com/v1\nrememberApiKey=true\n");
    FakeSecretTool tool =
        new FakeSecretTool().put(CredentialStore.Kind.API_KEY, EXAMPLE_ACCOUNT, "dummy-key");
    CredentialStore store = PlatformCredentialStore.create("Linux", null, tool);
    assertTrue(store.isAvailable());
    tool.serviceReachable = false;

    assertFalse(RetiredAiCommentarySettings.forgetStoredApiKey(workDirectory, store));

    assertTrue(Files.exists(settings));
    assertEquals(1, tool.items.size());

    tool.serviceReachable = true;
    assertTrue(
        RetiredAiCommentarySettings.forgetStoredApiKey(
            workDirectory, PlatformCredentialStore.create("Linux", null, tool)));
    assertFalse(Files.exists(settings));
    assertTrue(tool.items.isEmpty());
  }

  @Test
  void linuxWithoutASecretServiceKeepsARememberedKeyForLater() throws Exception {
    Path settings = writeSettings("baseUrl=https\\://api.example.com/v1\nrememberApiKey=true\n");
    FakeSecretTool tool =
        new FakeSecretTool().put(CredentialStore.Kind.API_KEY, EXAMPLE_ACCOUNT, "dummy-key");
    tool.serviceReachable = false;

    assertFalse(
        RetiredAiCommentarySettings.forgetStoredApiKey(
            workDirectory, PlatformCredentialStore.create("Linux", null, tool)));

    assertTrue(Files.exists(settings));
    assertFalse(tool.flattenedCommands().contains("secret-tool clear"));
  }

  @Test
  void withoutTheSettingsFileTheStoreIsNotTouched() throws Exception {
    MemoryStore store = new MemoryStore();
    store.put(CredentialStore.Kind.API_KEY, DEFAULT_ACCOUNT, "unrelated-key");

    assertFalse(RetiredAiCommentarySettings.forgetStoredApiKey(workDirectory, store));

    assertEquals(0, store.availabilityChecks);
    assertEquals(0, store.deletes);
    assertEquals(1, store.values.size());
  }

  private Path writeSettings(String content) throws IOException {
    Path settings = workDirectory.resolve(RetiredAiCommentarySettings.SETTINGS_FILE);
    Files.writeString(settings, content, StandardCharsets.ISO_8859_1);
    return settings;
  }

  private static final class MemoryStore implements CredentialStore {
    final Map<String, String> values = new HashMap<>();
    boolean available = true;
    boolean failDeletes;
    int deletes;
    int availabilityChecks;

    void put(Kind kind, String account, String secret) {
      values.put(kind + ":" + account, secret);
    }

    @Override
    public String backendName() {
      return "memory";
    }

    @Override
    public boolean isAvailable() {
      availabilityChecks++;
      return available;
    }

    @Override
    public Optional<String> read(Kind kind, String account) {
      return Optional.ofNullable(values.get(kind + ":" + account));
    }

    @Override
    public void write(Kind kind, String account, String secret) {
      put(kind, account, secret);
    }

    @Override
    public void delete(Kind kind, String account) throws IOException {
      deletes++;
      if (failDeletes) {
        throw new IOException("Injected credential delete failure");
      }
      values.remove(kind + ":" + account);
    }
  }
}
