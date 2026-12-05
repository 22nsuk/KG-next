package featurecat.lizzie.enginegame;

import featurecat.lizzie.Config;
import featurecat.lizzie.analysis.KataGoRules;
import java.util.Objects;
import java.util.Optional;

/**
 * Last accepted match-rule selection, independent of the KataGo startup default. Prefill never
 * proves either participant's effective rules.
 */
public final class EngineGameMatchRulesSelection {
  public static final String CONFIG_KEY = "engine-game-match-rules";

  private EngineGameMatchRulesSelection() {}

  public static Optional<KataGoRules> stored(Config config) {
    if (config == null) return Optional.empty();
    synchronized (config) {
      return Config.RulesReadback.fromPreference(
              config.uiConfig, CONFIG_KEY, config.engineGameMatchRules)
          .parse();
    }
  }

  public static boolean storedIsCorrupt(Config config) {
    String raw = rawStored(config);
    return !raw.isEmpty() && KataGoRules.parse(raw).isEmpty();
  }

  public static KataGoRules prefill(Config config) {
    Optional<KataGoRules> stored = stored(config);
    if (stored.isPresent()) {
      return stored.get();
    }
    if (config != null && config.autoLoadKataRules) {
      KataGoRules startup = config.startupRulesPreference().parse().orElse(null);
      if (startup != null) {
        return startup;
      }
    }
    return KataGoRules.parse("chinese").orElseThrow();
  }

  public static void persist(Config config, KataGoRules rules) {
    Objects.requireNonNull(config, "config");
    Objects.requireNonNull(rules, "rules");
    synchronized (config) {
      KataGoRules previous = stored(config).orElse(null);
      if (!rules.semanticallyEquals(previous)) {
        config.engineGameMatchRules = rules.toGtpArgument();
      }
      if (config.uiConfig != null) {
        new Config.RulesReadback(config.engineGameMatchRules, rules.protectedOutput())
            .writePreference(config.uiConfig, CONFIG_KEY);
      }
    }
  }

  private static String rawStored(Config config) {
    if (config == null || config.engineGameMatchRules == null) {
      return "";
    }
    return config.engineGameMatchRules.trim();
  }
}
