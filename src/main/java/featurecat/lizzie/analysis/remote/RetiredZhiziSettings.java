package featurecat.lizzie.analysis.remote;

import featurecat.lizzie.Config;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.logging.LogCategories;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cleans up profiles written while Zhizi Cloud, a paid remote engine service, was built in. The
 * service client was removed; a profile that still selects it falls back to a local engine, and a
 * remembered login is deleted from the system credential store.
 */
public final class RetiredZhiziSettings {
  static final String ENGINE_COMMAND = "remote-compute://zhizi";
  private static final String PROVIDER = "zhizi";
  private static final String ENGINE_LIST_KEY = "engine-settings-list";
  private static final String ANALYSIS_COMMAND_KEY = "analysis-engine-command";
  private static final String ANALYSIS_CUSTOMIZED_KEY = "analysis-engine-command-customized";
  private static final List<String> ENGINE_SELECTION_KEYS =
      List.of("default-engine", "last-engine");

  /** The account whose remembered login is still in the credential store, until it is deleted. */
  static final String PENDING_ACCOUNT_KEY = "zhizi-identifier";

  private static final List<String> RETIRED_KEYS =
      List.of(
          "zhizi-args",
          "zhizi-engine-catalog",
          "zhizi-catalog-updated-at",
          "remember-zhizi-token",
          "remember-zhizi-password",
          "zhizi-account-token",
          "zhizi-password-v1",
          "zhizi-credential-backend");
  private static final List<CredentialStore.Kind> LOGIN_KINDS =
      List.of(CredentialStore.Kind.ACCOUNT_TOKEN, CredentialStore.Kind.PASSWORD);
  private static final Logger LOG = LoggerFactory.getLogger(LogCategories.CONFIG);

  private RetiredZhiziSettings() {}

  static boolean isEngineCommand(String command) {
    return command != null && command.trim().startsWith(ENGINE_COMMAND);
  }

  /**
   * Rewrites the main profile JSON in memory before defaults and bundled engines are applied. The
   * caller persists it when this returns true. A removed default or last engine moves to the first
   * usable local engine, or to none when there is no such engine.
   */
  public static boolean removeFromProfile(JSONObject profile) {
    if (profile == null) {
      return false;
    }
    JSONObject leelaz = profile.optJSONObject("leelaz");
    JSONObject ui = profile.optJSONObject("ui");
    int removedEngines = leelaz == null ? 0 : removeEngines(leelaz, ui);
    boolean analysisReset = resetAnalysisCommand(ui);
    boolean remoteStateChanged = removeRemoteState(leelaz);
    if (removedEngines == 0 && !analysisReset && !remoteStateChanged) {
      return false;
    }
    LOG.info(
        "Removed retired Zhizi Cloud settings (engines={}, analysisEngineReset={})",
        removedEngines,
        analysisReset);
    return true;
  }

  /**
   * Deletes the remembered login of the retired service once. When deletion fails the account stays
   * recorded so the next start tries again.
   */
  public static boolean forgetStoredLogin(Config config) throws IOException {
    return forgetStoredLogin(config, RemoteComputeConfig.credentialStore());
  }

  static boolean forgetStoredLogin(Config config, CredentialStore store) throws IOException {
    if (config == null || config.leelazConfig == null || store == null) {
      return false;
    }
    JSONObject remote = config.leelazConfig.optJSONObject(RemoteComputeConfig.CONFIG_KEY);
    String account = remote == null ? "" : remote.optString(PENDING_ACCOUNT_KEY, "").trim();
    if (account.isEmpty()) {
      return false;
    }
    for (CredentialStore.Kind kind : LOGIN_KINDS) {
      try {
        store.delete(kind, account);
      } catch (IOException | RuntimeException failure) {
        LOG.warn(
            "Unable to delete the saved Zhizi Cloud login; the next start retries ({})",
            failure.getClass().getSimpleName());
        return false;
      }
    }
    config.updateConfigSections(
        (ui, leelaz) -> {
          JSONObject candidate = leelaz.optJSONObject(RemoteComputeConfig.CONFIG_KEY);
          if (candidate != null) {
            candidate.remove(PENDING_ACCOUNT_KEY);
          }
        });
    LOG.info("Deleted the saved Zhizi Cloud login from the system credential store");
    return true;
  }

  private static int removeEngines(JSONObject leelaz, JSONObject ui) {
    JSONArray engines = leelaz.optJSONArray(ENGINE_LIST_KEY);
    if (engines == null) {
      return 0;
    }
    int removed = 0;
    boolean removedDefaultFlag = false;
    Set<String> lostSelections = new LinkedHashSet<>();
    for (int i = engines.length() - 1; i >= 0; i--) {
      JSONObject entry = engines.optJSONObject(i);
      if (entry == null || !isEngineCommand(entry.optString("command", ""))) {
        continue;
      }
      removedDefaultFlag |= entry.optBoolean("isDefault", false);
      engines.remove(i);
      removed++;
      if (ui == null) {
        continue;
      }
      for (String key : ENGINE_SELECTION_KEYS) {
        if (!ui.has(key) || lostSelections.contains(key)) {
          continue;
        }
        int selected = ui.optInt(key, -1);
        if (selected == i) {
          lostSelections.add(key);
        } else if (selected > i) {
          ui.put(key, selected - 1);
        }
      }
    }
    if (removed == 0) {
      return 0;
    }
    int localEngine = firstUsableLocalEngine(engines);
    if (ui != null) {
      for (String key : lostSelections) {
        ui.put(key, localEngine);
      }
    }
    if (removedDefaultFlag || lostSelections.contains("default-engine")) {
      int defaultEngine = keptDefaultEngine(ui, lostSelections, engines.length(), localEngine);
      for (int i = 0; i < engines.length(); i++) {
        JSONObject entry = engines.optJSONObject(i);
        if (entry != null) {
          entry.put("isDefault", i == defaultEngine);
        }
      }
      if (ui != null) {
        ui.put("default-engine", defaultEngine);
      }
    }
    return removed;
  }

  /**
   * Startup loads the engine default-engine names, so a kept selection stays the default even when
   * a hand-edited profile put the default flag on a removed engine.
   */
  private static int keptDefaultEngine(
      JSONObject ui, Set<String> lostSelections, int engineCount, int fallback) {
    if (ui == null || lostSelections.contains("default-engine")) {
      return fallback;
    }
    int selected = ui.optInt("default-engine", -1);
    return selected >= 0 && selected < engineCount ? selected : fallback;
  }

  private static int firstUsableLocalEngine(JSONArray engines) {
    ArrayList<EngineData> candidates = new ArrayList<>(engines.length());
    for (int i = 0; i < engines.length(); i++) {
      JSONObject entry = engines.optJSONObject(i);
      EngineData candidate = new EngineData();
      candidate.index = i;
      candidate.commands = entry == null ? "" : entry.optString("command", "");
      candidate.useJavaSSH = entry != null && entry.optBoolean("useJavaSSH", false);
      candidates.add(candidate);
    }
    return RemoteComputeConfig.firstLocalEngineIndex(candidates);
  }

  private static boolean resetAnalysisCommand(JSONObject ui) {
    if (ui == null || !isEngineCommand(ui.optString(ANALYSIS_COMMAND_KEY, ""))) {
      return false;
    }
    // A blank, uncustomized command lets the bundled-engine repair choose the packaged default.
    ui.remove(ANALYSIS_COMMAND_KEY);
    ui.put(ANALYSIS_CUSTOMIZED_KEY, false);
    return true;
  }

  private static boolean removeRemoteState(JSONObject leelaz) {
    JSONObject remote =
        leelaz == null ? null : leelaz.optJSONObject(RemoteComputeConfig.CONFIG_KEY);
    if (remote == null) {
      return false;
    }
    boolean changed = false;
    if (PROVIDER.equalsIgnoreCase(remote.optString("provider", "").trim())) {
      remote.put("provider", RemoteComputeConfig.PROVIDER_LOCAL);
      changed = true;
    }
    for (String key : RETIRED_KEYS) {
      if (remote.has(key)) {
        remote.remove(key);
        changed = true;
      }
    }
    if (remote.has(PENDING_ACCOUNT_KEY) && remote.optString(PENDING_ACCOUNT_KEY, "").isBlank()) {
      remote.remove(PENDING_ACCOUNT_KEY);
      changed = true;
    }
    return changed;
  }
}
