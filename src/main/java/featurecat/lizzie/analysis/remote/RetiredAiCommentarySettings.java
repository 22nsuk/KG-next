package featurecat.lizzie.analysis.remote;

import featurecat.lizzie.Config;
import featurecat.lizzie.logging.LogCategories;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Removes what the retired AI commentary feature left behind: its settings file in the work
 * directory and the API key it could remember in the system credential store. Explanations it saved
 * in SGF comments are user data and stay where they are.
 */
public final class RetiredAiCommentarySettings {
  static final String SETTINGS_FILE = "teacher.properties";
  private static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
  private static final String ACCOUNT_PREFIX = "ai-commentary:";
  private static final Logger LOG = LoggerFactory.getLogger(LogCategories.CONFIG);
  private static volatile CredentialStore credentialStoreOverride;

  private RetiredAiCommentarySettings() {}

  /**
   * Deletes the remembered API key and then the settings file, once. The file stays, so the next
   * start tries again, when the key cannot be deleted or was remembered in a credential store that
   * is unavailable now.
   */
  public static boolean forgetStoredApiKey() throws IOException {
    Path workDirectory = Config.resolvedWorkDirPath();
    CredentialStore override = credentialStoreOverride;
    // The feature kept its own store beside its settings, not the remote-compute store.
    CredentialStore store =
        override != null
            ? override
            : PlatformCredentialStore.create(workDirectory.resolve("secure-credentials"));
    return forgetStoredApiKey(workDirectory, store);
  }

  static boolean forgetStoredApiKey(Path workDirectory, CredentialStore store) throws IOException {
    Path settings = workDirectory.resolve(SETTINGS_FILE);
    if (!Files.isRegularFile(settings)) {
      return false;
    }
    Properties properties = new Properties();
    try (InputStream input = Files.newInputStream(settings)) {
      properties.load(input);
    }
    boolean remembered = Boolean.parseBoolean(properties.getProperty("rememberApiKey", "false"));
    boolean storeAvailable = store.isAvailable();
    if (remembered && !storeAvailable) {
      LOG.info(
          "Kept the retired AI commentary settings until the system credential store is available");
      return false;
    }
    if (storeAvailable) {
      try {
        store.delete(CredentialStore.Kind.API_KEY, account(properties.getProperty("baseUrl")));
      } catch (IOException | RuntimeException failure) {
        LOG.warn(
            "Unable to delete the saved AI commentary API key; the next start retries ({})",
            failure.getClass().getSimpleName());
        return false;
      }
    }
    Files.deleteIfExists(settings);
    LOG.info("Removed retired AI commentary settings (credentialStoreCleared={})", storeAvailable);
    return true;
  }

  /** The credential account the feature used for a provider base URL. */
  static String account(String baseUrl) {
    String normalized = baseUrl == null ? "" : baseUrl.trim();
    if (normalized.isEmpty()) {
      normalized = DEFAULT_BASE_URL;
    }
    while (normalized.endsWith("/")) {
      normalized = normalized.substring(0, normalized.length() - 1);
    }
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8));
      return ACCOUNT_PREFIX + HexFormat.of().formatHex(digest, 0, 12);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable.", e);
    }
  }

  static void setCredentialStoreForTests(CredentialStore store) {
    credentialStoreOverride = store;
  }
}
