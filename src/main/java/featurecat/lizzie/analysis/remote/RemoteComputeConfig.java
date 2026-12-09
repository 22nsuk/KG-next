package featurecat.lizzie.analysis.remote;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.Utils;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.json.JSONObject;

public final class RemoteComputeConfig {
  public static final String CONFIG_KEY = "remote-compute";
  public static final String COMMAND_CUSTOM_WS = "remote-compute://custom-websocket";
  private static final String COMMAND_PREFIX = "remote-compute://";
  public static final String PROVIDER_LOCAL = "local";
  public static final String PROVIDER_CUSTOM = "custom";
  public static final String PROVIDER_LEGACY_SSH = "legacy-ssh";

  private static final Object CREDENTIAL_LOCK = new Object();
  private static volatile CredentialStore credentialStoreOverride;
  private static volatile CredentialStore systemCredentialStore;
  private static volatile Path systemCredentialDirectory;

  private RemoteComputeConfig() {}

  public static State load() {
    JSONObject json = currentConfigJson();
    State state = new State();
    state.provider = json.optString("provider", PROVIDER_LOCAL);
    state.customRemoteCode = json.optString("custom-remote-code", "");
    return state;
  }

  /** Replaces only the keys this client owns; keys such as a pending cleanup stay in place. */
  public static void save(State state) {
    if (state == null || Lizzie.config == null || Lizzie.config.leelazConfig == null) {
      return;
    }
    JSONObject json = new JSONObject(currentConfigJson().toString());
    json.put("provider", emptyToDefault(state.provider, PROVIDER_LOCAL));
    json.put("custom-remote-code", state.customRemoteCode == null ? "" : state.customRemoteCode);
    Lizzie.config.leelazConfig.put(CONFIG_KEY, json);
    saveConfigQuietly();
  }

  public static boolean isCustomWebSocketEngineCommand(String command) {
    return command != null && command.trim().startsWith(COMMAND_CUSTOM_WS);
  }

  /**
   * Every {@code remote-compute://} command is remote, including retired services, so a leftover
   * command fails with a remote-engine error instead of being started as a local program.
   */
  public static boolean isRemoteComputeEngineCommand(String command) {
    return command != null && command.trim().startsWith(COMMAND_PREFIX);
  }

  public static String compactDisplayNameForCommand(String command, String fallback) {
    if (isCustomWebSocketEngineCommand(command)) {
      return localizedText("RemoteCompute.custom", "Custom Compute");
    }
    return fallback == null ? "" : fallback.trim();
  }

  public static EngineTransport createTransportForCommand(String command) throws IOException {
    if (isCustomWebSocketEngineCommand(command)) {
      return KataGoAnalysisWebSocketTransport.fromSavedConfig();
    }
    throw new IOException(
        localizedText("RemoteCompute.error.unknownEngine", "Unknown remote compute engine."));
  }

  public static int createOrUpdateCustomWebSocketEngine(boolean setDefault) {
    State state = load();
    String remoteUrl = normalizeCustomWebSocketUrl(state.customRemoteCode);
    ArrayList<EngineData> engines = Utils.getEngineData();
    int index = -1;
    for (int i = 0; i < engines.size(); i++) {
      if (isCustomWebSocketEngineCommand(engines.get(i).commands)) {
        index = i;
        break;
      }
    }
    EngineData data;
    if (index >= 0) {
      data = engines.get(index);
    } else {
      data = new EngineData();
      index = engines.size();
      engines.add(data);
    }
    data.index = index;
    data.commands = COMMAND_CUSTOM_WS;
    data.name = displayNameForCustomWebSocketUrl(remoteUrl);
    data.preload = false;
    data.width = Board.boardWidth > 0 ? Board.boardWidth : 19;
    data.height = Board.boardHeight > 0 ? Board.boardHeight : 19;
    data.komi = 7.5F;
    data.useJavaSSH = false;
    data.initialCommand = "";
    if (setDefault) {
      for (EngineData engine : engines) {
        engine.isDefault = false;
      }
      data.isDefault = true;
      rememberLastEngine(index);
    }
    Utils.saveEngineSettings(engines);
    refreshEngineCatalogQuietly();
    return index;
  }

  public static int saveLocalProviderAndDefaultEngine() {
    ArrayList<EngineData> engines = Utils.getEngineData();
    int localIndex = firstLocalEngineIndex(engines);
    if (localIndex < 0) {
      return -1;
    }

    State state = load();
    state.provider = PROVIDER_LOCAL;
    save(state);

    for (int i = 0; i < engines.size(); i++) {
      EngineData engine = engines.get(i);
      if (engine != null) {
        engine.isDefault = i == localIndex;
      }
    }
    rememberLastEngine(localIndex);
    Utils.saveEngineSettings(engines);
    refreshEngineCatalogQuietly();
    return localIndex;
  }

  public static int firstLocalEngineIndex(ArrayList<EngineData> engines) {
    if (engines == null) {
      return -1;
    }
    for (int i = 0; i < engines.size(); i++) {
      EngineData engine = engines.get(i);
      if (engine == null || engine.commands == null || engine.commands.trim().isEmpty()) {
        continue;
      }
      if (isRemoteComputeEngineCommand(engine.commands)) {
        continue;
      }
      if (isUsableLocalEngine(engine)) {
        return i;
      }
    }
    return -1;
  }

  private static boolean isUsableLocalEngine(EngineData engine) {
    if (engine == null || engine.useJavaSSH) {
      return false;
    }
    List<String> command = Utils.splitCommand(engine.commands);
    if (command.isEmpty()) {
      return false;
    }
    Path executable = KataGoRuntimeHelper.resolveCommandExecutable(command);
    if (executable == null || !Files.isRegularFile(executable)) {
      return false;
    }
    for (int i = 0; i < command.size(); i++) {
      String token = command.get(i);
      if (token == null) {
        continue;
      }
      String normalized = token.toLowerCase(Locale.ROOT);
      String referencedPath = null;
      if ("-model".equals(normalized)
          || "--model".equals(normalized)
          || "-config".equals(normalized)
          || "--config".equals(normalized)
          || "-jar".equals(normalized)) {
        if (i + 1 >= command.size()) {
          return false;
        }
        referencedPath = command.get(++i);
      } else if (normalized.startsWith("-model=")
          || normalized.startsWith("--model=")
          || normalized.startsWith("-config=")
          || normalized.startsWith("--config=")) {
        referencedPath = token.substring(token.indexOf('=') + 1);
      }
      if (referencedPath != null && !commandFileExists(referencedPath, executable.getParent())) {
        return false;
      }
    }
    return true;
  }

  private static boolean commandFileExists(String value, Path executableDirectory) {
    if (value == null || value.trim().isEmpty()) {
      return false;
    }
    try {
      Path path = Path.of(value.trim());
      if (path.isAbsolute()) {
        return Files.isRegularFile(path.toAbsolutePath().normalize());
      }
      Path workingDirectory =
          Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
      if (Files.isRegularFile(workingDirectory.resolve(path).normalize())) {
        return true;
      }
      return executableDirectory != null
          && Files.isRegularFile(executableDirectory.resolve(path).normalize());
    } catch (RuntimeException e) {
      return false;
    }
  }

  public static boolean isCustomWebSocketUrl(String value) {
    String normalized = normalizeCustomWebSocketUrl(value);
    if (normalized.isEmpty()) {
      return false;
    }
    try {
      URI uri = URI.create(normalized);
      String scheme = uri.getScheme();
      return ("ws".equalsIgnoreCase(scheme) || "wss".equalsIgnoreCase(scheme))
          && uri.getHost() != null
          && !uri.getHost().isBlank();
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  public static String normalizeCustomWebSocketUrl(String value) {
    if (value == null) {
      return "";
    }
    String text = normalizeAsciiLikeInput(value.trim());
    if ((text.startsWith("\"") && text.endsWith("\""))
        || (text.startsWith("'") && text.endsWith("'"))) {
      text = text.substring(1, text.length() - 1).trim();
    }
    if (text.startsWith("完善://")) {
      text = "ws://" + text.substring("完善://".length());
    }
    int wsIndex = indexOfWebSocketScheme(text);
    if (wsIndex > 0) {
      text = text.substring(wsIndex);
    }
    if (wsIndex >= 0) {
      int end = text.length();
      for (int i = 0; i < text.length(); i++) {
        char c = text.charAt(i);
        if (Character.isWhitespace(c) || c == '"' || c == '\'' || c == '<' || c == '>') {
          end = i;
          break;
        }
      }
      text = text.substring(0, end);
    }
    return text.trim();
  }

  private static String normalizeAsciiLikeInput(String value) {
    StringBuilder normalized = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '\u3000') {
        normalized.append(' ');
      } else if (c >= '\uFF01' && c <= '\uFF5E') {
        normalized.append((char) (c - 0xFEE0));
      } else {
        normalized.append(c);
      }
    }
    return normalized.toString();
  }

  public static String displayNameForCustomWebSocketUrl(String url) {
    String normalized = normalizeCustomWebSocketUrl(url);
    String customCompute = localizedText("RemoteCompute.custom", "Custom Compute");
    if (normalized.isEmpty()) {
      return customCompute;
    }
    try {
      URI uri = URI.create(normalized);
      String host = uri.getHost();
      if (host == null || host.isBlank()) {
        return customCompute;
      }
      StringBuilder label = new StringBuilder(customCompute).append(" · ").append(host);
      if (uri.getPort() > 0) {
        label.append(':').append(uri.getPort());
      }
      return label.toString();
    } catch (IllegalArgumentException e) {
      return customCompute;
    }
  }

  static String localizedText(String key, String fallback) {
    try {
      if (Lizzie.resourceBundle != null && Lizzie.resourceBundle.containsKey(key)) {
        String value = Lizzie.resourceBundle.getString(key);
        if (value != null && !value.isBlank()) {
          return value;
        }
      }
    } catch (RuntimeException ignored) {
      // Resource loading must never prevent a remote engine from reporting its status.
    }
    return fallback;
  }

  private static String emptyToDefault(String value, String fallback) {
    return value == null || value.trim().isEmpty() ? fallback : value.trim();
  }

  private static int indexOfWebSocketScheme(String text) {
    String lower = text.toLowerCase();
    int ws = lower.indexOf("ws://");
    int wss = lower.indexOf("wss://");
    if (ws < 0) {
      return wss;
    }
    if (wss < 0) {
      return ws;
    }
    return Math.min(ws, wss);
  }

  private static void rememberLastEngine(int index) {
    if (Lizzie.config != null && Lizzie.config.uiConfig != null) {
      Lizzie.config.uiConfig.put("last-engine", index);
    }
  }

  private static void refreshEngineCatalogQuietly() {
    if (Lizzie.engineManager == null) {
      return;
    }
    try {
      Lizzie.engineManager.refreshEngineCatalog();
    } catch (Exception ignored) {
    }
  }

  private static void saveConfigQuietly() {
    try {
      Lizzie.config.save();
    } catch (IOException e) {
      e.printStackTrace();
    }
  }

  private static JSONObject currentConfigJson() {
    if (Lizzie.config == null || Lizzie.config.leelazConfig == null) {
      return new JSONObject();
    }
    JSONObject json = Lizzie.config.leelazConfig.optJSONObject(CONFIG_KEY);
    return json == null ? new JSONObject() : json;
  }

  static CredentialStore credentialStore() {
    CredentialStore override = credentialStoreOverride;
    if (override != null) {
      return override;
    }
    Path directory = credentialDirectory();
    CredentialStore cached = systemCredentialStore;
    if (cached != null && Objects.equals(directory, systemCredentialDirectory)) {
      return cached;
    }
    synchronized (CREDENTIAL_LOCK) {
      if (systemCredentialStore == null
          || !Objects.equals(directory, systemCredentialDirectory)) {
        systemCredentialDirectory = directory;
        systemCredentialStore = createCredentialStore(directory);
      }
      return systemCredentialStore;
    }
  }

  private static Path credentialDirectory() {
    return credentialDirectory(
        System.getProperty("os.name", ""), System.getenv(), System.getProperty("user.home", ""));
  }

  static Path credentialDirectoryForTests(
      String osName, Map<String, String> environment, String userHome) {
    return credentialDirectory(osName, environment, userHome);
  }

  private static Path credentialDirectory(
      String osName, Map<String, String> environment, String userHome) {
    String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
    Map<String, String> env = environment == null ? Map.of() : environment;
    String home = userHome == null ? "" : userHome.trim();
    Path base = null;
    if (os.contains("windows")) {
      String appData = env.getOrDefault("APPDATA", "").trim();
      if (!appData.isEmpty()) {
        base = Path.of(appData);
      } else if (!home.isEmpty()) {
        base = Path.of(home, "AppData", "Roaming");
      }
    } else if (os.contains("mac")) {
      if (!home.isEmpty()) {
        base = Path.of(home, "Library", "Application Support");
      }
    } else if (os.contains("linux")) {
      String xdgConfig = env.getOrDefault("XDG_CONFIG_HOME", "").trim();
      if (!xdgConfig.isEmpty()) {
        base = Path.of(xdgConfig);
      } else if (!home.isEmpty()) {
        base = Path.of(home, ".config");
      }
    } else if (!home.isEmpty()) {
      base = Path.of(home, ".config");
    }
    // Keep the legacy credential namespace so existing saved credentials remain readable.
    return base == null
        ? null
        : base.resolve("LizzieYzy Next").resolve("secure-credentials").toAbsolutePath().normalize();
  }

  private static CredentialStore createCredentialStore(Path systemDirectory) {
    CredentialStore primary = PlatformCredentialStore.create(systemDirectory);
    if (!isWindows()) {
      return primary;
    }
    LinkedHashSet<Path> legacyDirectories = new LinkedHashSet<>();
    if (Lizzie.config != null && Lizzie.config.getWorkDirectory() != null) {
      legacyDirectories.add(
          Lizzie.config
              .getWorkDirectory()
              .toPath()
              .resolve("secure-credentials")
              .toAbsolutePath()
              .normalize());
    }
    legacyDirectories.addAll(Config.legacyWindowsCredentialDirectories());
    List<CredentialStore> legacyStores = new ArrayList<>();
    for (Path legacyDirectory : legacyDirectories) {
      if (legacyDirectory == null
          || !Files.isDirectory(legacyDirectory)
          || Objects.equals(legacyDirectory, systemDirectory)) {
        continue;
      }
      legacyStores.add(PlatformCredentialStore.create(legacyDirectory));
    }
    return legacyStores.isEmpty()
        ? primary
        : new MigratingCredentialStore(primary, legacyStores);
  }

  private static boolean isWindows() {
    return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows");
  }

  static void setCredentialStoreForTests(CredentialStore store) {
    synchronized (CREDENTIAL_LOCK) {
      credentialStoreOverride = store;
    }
  }

  static void resetCredentialStateForTests() {
    synchronized (CREDENTIAL_LOCK) {
      credentialStoreOverride = null;
      systemCredentialStore = null;
      systemCredentialDirectory = null;
    }
  }

  public static final class State {
    public String provider = PROVIDER_LOCAL;
    public String customRemoteCode = "";
  }
}
