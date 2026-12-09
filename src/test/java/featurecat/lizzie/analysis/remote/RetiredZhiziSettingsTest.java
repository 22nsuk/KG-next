package featurecat.lizzie.analysis.remote;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RetiredZhiziSettingsTest {
  private static final String ZHIZI = "remote-compute://zhizi";
  private static final String CUSTOM = RemoteComputeConfig.COMMAND_CUSTOM_WS;
  private static final String ACCOUNT = "retired-account";

  @TempDir Path tempDir;

  @Test
  void removedEnginesMoveLostSelectionsToTheFirstUsableLocalEngine() throws Exception {
    String local = usableKataGoCommand(tempDir);
    JSONObject profile =
        profile(
            engines(
                engine("Zhizi B28", ZHIZI + "?model=b28", true),
                engine("Missing", "missing-katago gtp -config missing.cfg", false),
                engine("Local", local, false),
                engine("Custom", CUSTOM, false),
                engine("Zhizi B18", ZHIZI, false)),
            0,
            4);
    profile.getJSONObject("ui").put("analysis-engine-command", " " + ZHIZI + "?model=b28");
    profile.getJSONObject("ui").put("analysis-engine-command-customized", true);
    profile.getJSONObject("leelaz").put("remote-compute", legacyRemoteState());

    assertTrue(RetiredZhiziSettings.removeFromProfile(profile));

    JSONArray engines = profile.getJSONObject("leelaz").getJSONArray("engine-settings-list");
    assertEquals(List.of("Missing", "Local", "Custom"), names(engines));
    JSONObject ui = profile.getJSONObject("ui");
    assertEquals(1, ui.getInt("default-engine"));
    assertEquals(1, ui.getInt("last-engine"));
    assertEquals(List.of(false, true, false), defaultFlags(engines));
    assertFalse(ui.has("analysis-engine-command"));
    assertFalse(ui.getBoolean("analysis-engine-command-customized"));
    JSONObject remote = profile.getJSONObject("leelaz").getJSONObject("remote-compute");
    assertEquals(RemoteComputeConfig.PROVIDER_LOCAL, remote.getString("provider"));
    assertEquals("wss://compute.example.com/katago", remote.getString("custom-remote-code"));
    assertEquals(ACCOUNT, remote.getString(RetiredZhiziSettings.PENDING_ACCOUNT_KEY));
    assertEquals(
        List.of("custom-remote-code", "provider", RetiredZhiziSettings.PENDING_ACCOUNT_KEY),
        sortedKeys(remote));
    assertFalse(profile.toString().contains("legacy-test-secret"));
    assertFalse(profile.toString().contains(ZHIZI));
  }

  @Test
  void selectionsOfKeptEnginesFollowTheirEntriesWithoutChangingTheDefault() throws Exception {
    JSONObject profile =
        profile(
            engines(
                engine("Local A", "katago-a gtp", true),
                engine("Zhizi", ZHIZI, false),
                engine("Local B", "katago-b gtp", false)),
            0,
            2);

    assertTrue(RetiredZhiziSettings.removeFromProfile(profile));

    JSONArray engines = profile.getJSONObject("leelaz").getJSONArray("engine-settings-list");
    assertEquals(List.of("Local A", "Local B"), names(engines));
    assertEquals(0, profile.getJSONObject("ui").getInt("default-engine"));
    assertEquals(1, profile.getJSONObject("ui").getInt("last-engine"));
    assertEquals(List.of(true, false), defaultFlags(engines));
  }

  @Test
  void aKeptDefaultSelectionStaysTheDefaultWhenTheRemovedEngineCarriedTheFlag() throws Exception {
    String local = usableKataGoCommand(tempDir);
    JSONObject profile =
        profile(
            engines(
                engine("Local A", local, false),
                engine("Zhizi", ZHIZI, true),
                engine("Local B", "katago-b gtp", false)),
            2,
            1);

    assertTrue(RetiredZhiziSettings.removeFromProfile(profile));

    JSONArray engines = profile.getJSONObject("leelaz").getJSONArray("engine-settings-list");
    assertEquals(List.of("Local A", "Local B"), names(engines));
    assertEquals(1, profile.getJSONObject("ui").getInt("default-engine"));
    assertEquals(List.of(false, true), defaultFlags(engines));
    assertEquals(0, profile.getJSONObject("ui").getInt("last-engine"));
  }

  @Test
  void withoutAUsableLocalEngineLostSelectionsBecomeNone() {
    JSONObject profile =
        profile(
            engines(
                engine("Zhizi", ZHIZI, true),
                engine("Missing", "missing-katago gtp -config missing.cfg", false)),
            0,
            0);

    assertTrue(RetiredZhiziSettings.removeFromProfile(profile));

    JSONArray engines = profile.getJSONObject("leelaz").getJSONArray("engine-settings-list");
    assertEquals(List.of("Missing"), names(engines));
    assertEquals(-1, profile.getJSONObject("ui").getInt("default-engine"));
    assertEquals(-1, profile.getJSONObject("ui").getInt("last-engine"));
    assertEquals(List.of(false), defaultFlags(engines));
  }

  @Test
  void cleanupRunsOnceAndLeavesProfilesWithoutRetiredSettingsUntouched() {
    JSONObject legacy = profile(engines(engine("Zhizi", ZHIZI, true)), 0, 0);
    legacy.getJSONObject("leelaz").put("remote-compute", legacyRemoteState());
    assertTrue(RetiredZhiziSettings.removeFromProfile(legacy));
    String cleaned = legacy.toString();
    assertFalse(RetiredZhiziSettings.removeFromProfile(legacy));
    assertEquals(cleaned, legacy.toString());

    JSONObject current =
        profile(
            engines(engine("Local", "katago gtp", true), engine("Custom", CUSTOM, false)), 0, 1);
    current
        .getJSONObject("leelaz")
        .put(
            "remote-compute",
            new JSONObject()
                .put("provider", RemoteComputeConfig.PROVIDER_CUSTOM)
                .put("custom-remote-code", "wss://compute.example.com/katago"));
    current.getJSONObject("ui").put("analysis-engine-command", "katago analysis");
    String before = current.toString();
    assertFalse(RetiredZhiziSettings.removeFromProfile(current));
    assertEquals(before, current.toString());
    assertFalse(RetiredZhiziSettings.removeFromProfile(null));
    assertFalse(RetiredZhiziSettings.removeFromProfile(new JSONObject()));
  }

  @Test
  void aBlankRememberedAccountIsDroppedWithTheRetiredProvider() {
    JSONObject profile = profile(engines(), -1, -1);
    profile
        .getJSONObject("leelaz")
        .put(
            "remote-compute",
            new JSONObject()
                .put("provider", " ZHIZI ")
                .put(RetiredZhiziSettings.PENDING_ACCOUNT_KEY, "  "));

    assertTrue(RetiredZhiziSettings.removeFromProfile(profile));

    JSONObject remote = profile.getJSONObject("leelaz").getJSONObject("remote-compute");
    assertEquals(List.of("provider"), sortedKeys(remote));
    assertEquals(RemoteComputeConfig.PROVIDER_LOCAL, remote.getString("provider"));
  }

  @Test
  void rememberedLoginIsDeletedOnceAndOtherSecretsStay() throws Exception {
    Config config = configWithPendingAccount();
    MemoryStore store = new MemoryStore();
    store.put(CredentialStore.Kind.ACCOUNT_TOKEN, ACCOUNT, "legacy-test-token");
    store.put(CredentialStore.Kind.PASSWORD, ACCOUNT, "legacy-test-password");
    store.put(CredentialStore.Kind.API_KEY, ACCOUNT, "teacher-key");
    store.put(CredentialStore.Kind.SSH_ENGINE_PASSWORD, ACCOUNT, "ssh-password");

    assertTrue(RetiredZhiziSettings.forgetStoredLogin(config, store));

    assertEquals(
        Map.of(
            CredentialStore.Kind.API_KEY + ":" + ACCOUNT, "teacher-key",
            CredentialStore.Kind.SSH_ENGINE_PASSWORD + ":" + ACCOUNT, "ssh-password"),
        store.values);
    assertFalse(remoteState(config).has(RetiredZhiziSettings.PENDING_ACCOUNT_KEY));
    assertFalse(Files.readString(Path.of(config.getConfigFilePath())).contains(ACCOUNT));
    Config reloaded = ConfigTestHelper.createBootstrapped(tempDir);
    assertFalse(remoteState(reloaded).has(RetiredZhiziSettings.PENDING_ACCOUNT_KEY));

    int deletes = store.deletes;
    assertFalse(RetiredZhiziSettings.forgetStoredLogin(reloaded, store));
    assertEquals(deletes, store.deletes, "Nothing is left to delete after the first start");
  }

  @Test
  void failedDeletionKeepsTheAccountSoTheNextStartRetries() throws Exception {
    Config config = configWithPendingAccount();
    MemoryStore store = new MemoryStore();
    store.put(CredentialStore.Kind.ACCOUNT_TOKEN, ACCOUNT, "legacy-test-token");
    store.put(CredentialStore.Kind.PASSWORD, ACCOUNT, "legacy-test-password");
    store.failDeletes = true;

    assertFalse(RetiredZhiziSettings.forgetStoredLogin(config, store));

    assertEquals(ACCOUNT, remoteState(config).getString(RetiredZhiziSettings.PENDING_ACCOUNT_KEY));
    Config restarted = ConfigTestHelper.createBootstrapped(tempDir);
    assertEquals(
        ACCOUNT, remoteState(restarted).getString(RetiredZhiziSettings.PENDING_ACCOUNT_KEY));

    store.failDeletes = false;
    assertTrue(RetiredZhiziSettings.forgetStoredLogin(restarted, store));
    assertTrue(store.values.isEmpty());
    assertFalse(remoteState(restarted).has(RetiredZhiziSettings.PENDING_ACCOUNT_KEY));
  }

  @Test
  void withoutARememberedAccountNothingIsDeletedOrSaved() throws Exception {
    Config config = ConfigTestHelper.createBootstrapped(tempDir);
    config.save();
    byte[] before = Files.readAllBytes(Path.of(config.getConfigFilePath()));
    MemoryStore store = new MemoryStore();

    assertFalse(RetiredZhiziSettings.forgetStoredLogin(config, store));

    assertEquals(0, store.deletes);
    assertArrayEquals(before, Files.readAllBytes(Path.of(config.getConfigFilePath())));
  }

  private Config configWithPendingAccount() throws Exception {
    Config config = ConfigTestHelper.createBootstrapped(tempDir);
    config.updateConfigSections(
        (ui, leelaz) ->
            leelaz.put(
                RemoteComputeConfig.CONFIG_KEY,
                new JSONObject()
                    .put("provider", RemoteComputeConfig.PROVIDER_LOCAL)
                    .put(RetiredZhiziSettings.PENDING_ACCOUNT_KEY, ACCOUNT)));
    assertTrue(Files.readString(Path.of(config.getConfigFilePath())).contains(ACCOUNT));
    return config;
  }

  private static JSONObject remoteState(Config config) {
    JSONObject remote = config.leelazConfig.optJSONObject(RemoteComputeConfig.CONFIG_KEY);
    return remote == null ? new JSONObject() : remote;
  }

  private static JSONObject legacyRemoteState() {
    return new JSONObject()
        .put("provider", "zhizi")
        .put("custom-remote-code", "wss://compute.example.com/katago")
        .put(RetiredZhiziSettings.PENDING_ACCOUNT_KEY, ACCOUNT)
        .put("zhizi-args", "-model b28")
        .put("zhizi-engine-catalog", new JSONArray().put(new JSONObject().put("id", "b28")))
        .put("zhizi-catalog-updated-at", 1_700_000_000_000L)
        .put("remember-zhizi-token", true)
        .put("remember-zhizi-password", true)
        .put("zhizi-account-token", "legacy-test-secret-token")
        .put("zhizi-password-v1", "legacy-test-secret-password")
        .put("zhizi-credential-backend", "file");
  }

  private static JSONObject profile(JSONArray engines, int defaultEngine, int lastEngine) {
    return new JSONObject()
        .put("leelaz", new JSONObject().put("engine-settings-list", engines))
        .put(
            "ui",
            new JSONObject().put("default-engine", defaultEngine).put("last-engine", lastEngine));
  }

  private static JSONArray engines(JSONObject... entries) {
    JSONArray engines = new JSONArray();
    for (JSONObject entry : entries) {
      engines.put(entry);
    }
    return engines;
  }

  private static JSONObject engine(String name, String command, boolean isDefault) {
    return new JSONObject()
        .put("name", name)
        .put("command", command)
        .put("isDefault", isDefault)
        .put("useJavaSSH", false);
  }

  private static List<String> names(JSONArray engines) {
    List<String> names = new ArrayList<>();
    for (int i = 0; i < engines.length(); i++) {
      names.add(engines.getJSONObject(i).getString("name"));
    }
    return names;
  }

  private static List<Boolean> defaultFlags(JSONArray engines) {
    List<Boolean> flags = new ArrayList<>();
    for (int i = 0; i < engines.length(); i++) {
      flags.add(engines.getJSONObject(i).getBoolean("isDefault"));
    }
    return flags;
  }

  private static List<String> sortedKeys(JSONObject json) {
    return json.keySet().stream().sorted().toList();
  }

  private static String usableKataGoCommand(Path root) throws Exception {
    Path executable = Files.write(root.resolve("katago"), new byte[] {1});
    Path model = Files.write(root.resolve("default.bin.gz"), new byte[] {1});
    Path gtpConfig = Files.write(root.resolve("gtp.cfg"), new byte[] {1});
    return quote(executable) + " gtp -model " + quote(model) + " -config " + quote(gtpConfig);
  }

  private static String quote(Path path) {
    return "\"" + path.toAbsolutePath().normalize() + "\"";
  }

  private static final class MemoryStore implements CredentialStore {
    final Map<String, String> values = new HashMap<>();
    boolean failDeletes;
    int deletes;

    void put(Kind kind, String account, String secret) {
      values.put(kind + ":" + account, secret);
    }

    @Override
    public String backendName() {
      return "memory";
    }

    @Override
    public boolean isAvailable() {
      return true;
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
