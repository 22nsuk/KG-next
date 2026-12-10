package featurecat.lizzie.analysis.remote;

import java.io.IOException;
import java.util.Optional;

/** Stores application secrets outside the ordinary application configuration. */
public interface CredentialStore {
  enum Kind {
    // ACCOUNT_TOKEN and PASSWORD held the retired Zhizi Cloud login. They stay so stored copies
    // can be deleted (RetiredZhiziSettings); nothing writes them anymore.
    ACCOUNT_TOKEN("account-token"),
    PASSWORD("password"),
    // API_KEY held the retired AI commentary key. It stays so a stored copy can be deleted
    // (RetiredAiCommentarySettings); nothing writes it anymore.
    API_KEY("api-key"),
    SSH_ENGINE_PASSWORD("ssh-engine-password");

    private final String id;

    Kind(String id) {
      this.id = id;
    }

    String id() {
      return id;
    }
  }

  String backendName();

  boolean isAvailable();

  Optional<String> read(Kind kind, String account) throws IOException;

  void write(Kind kind, String account, String secret) throws IOException;

  void delete(Kind kind, String account) throws IOException;
}
