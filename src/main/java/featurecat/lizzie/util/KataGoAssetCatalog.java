package featurecat.lizzie.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;

/** Trusted KataGo release assets shared by runtime setup and release packaging. */
public final class KataGoAssetCatalog {
  private static final String RESOURCE_NAME = "/katago-assets.json";
  private static final KataGoAssetCatalog INSTANCE = loadResource();

  private final String katagoVersion;
  private final String katagoReleaseTag;
  private final String katagoSourceCommit;
  private final String origin;
  private final String modelReleaseTag;
  private final String defaultModelId;
  private final Map<String, Model> models;
  private final Map<String, Asset> assets;

  KataGoAssetCatalog(JSONObject root) {
    int schemaVersion = root.getInt("schemaVersion");
    if (schemaVersion != 2) {
      throw new IllegalStateException("Unsupported KataGo asset catalog schema: " + schemaVersion);
    }
    katagoVersion = required(root, "katagoVersion");
    katagoReleaseTag = required(root, "katagoReleaseTag");
    katagoSourceCommit = required(root, "katagoSourceCommit");
    origin = root.optString("origin", "official-release").trim();
    engineReleaseBase(root);
    modelReleaseTag = required(root, "modelReleaseTag");
    defaultModelId = required(root, "defaultModelId");
    models = Collections.unmodifiableMap(parseModels(root.getJSONObject("models")));
    assets = Collections.unmodifiableMap(parseAssets(root.getJSONObject("assets"), root));
    {
      for (Asset asset : assets.values()) {
        if (!asset.origin().equals("project-source-build")) {
          continue;
        }
        String expected =
            "katago-source-" + asset.sourceCommit().substring(0, 12) + "-" + asset.id() + ".zip";
        if (!expected.equals(asset.assetName())) {
          throw new IllegalStateException("Source asset does not identify its commit and target");
        }
      }
    }
    if (!models.containsKey(defaultModelId)) {
      throw new IllegalStateException("Unknown default KataGo model: " + defaultModelId);
    }
    Asset windowsNvidia = assets.get("windows-nvidia");
    if (windowsNvidia == null || windowsNvidia.executableSha256().isEmpty()) {
      throw new IllegalStateException(
          "KataGo asset catalog requires windows-nvidia executableSha256");
    }
    Asset windowsTensorRt = assets.get("windows-tensorrt");
    if (windowsTensorRt == null) {
      throw new IllegalStateException("KataGo asset catalog requires windows-tensorrt");
    }
    for (Asset asset : assets.values()) {
      boolean staticZlibAsset =
          asset.origin().equals("project-source-build")
              && (asset.id().equals("windows-nvidia")
                  || asset.id().equals("windows-tensorrt")
                  || asset.id().equals("windows-nvidia-cuda13"));
      if (asset.zlibLinkage().equals("static") != staticZlibAsset) {
        throw new IllegalStateException("Invalid KataGo asset zlib linkage: " + asset.id());
      }
    }
  }

  public static KataGoAssetCatalog get() {
    return INSTANCE;
  }

  public String katagoVersion() {
    return katagoVersion;
  }

  public String katagoReleaseTag() {
    return katagoReleaseTag;
  }

  public String katagoSourceCommit() {
    return katagoSourceCommit;
  }

  public String origin() {
    return origin;
  }

  public String modelReleaseTag() {
    return modelReleaseTag;
  }

  public Model defaultModel() {
    return model(defaultModelId);
  }

  public Model model(String id) {
    Model model = models.get(id);
    if (model == null) {
      throw new IllegalArgumentException("Unknown KataGo model id: " + id);
    }
    return model;
  }

  public Asset asset(String id) {
    Asset asset = assets.get(id);
    if (asset == null) {
      throw new IllegalArgumentException("Unknown KataGo asset id: " + id);
    }
    return asset;
  }

  public Map<String, Model> models() {
    return models;
  }

  public Map<String, Asset> assets() {
    return assets;
  }

  public String modelDownloadUrl(Model model) {
    return model.downloadUrl().isEmpty()
        ? releaseUrl(modelReleaseTag, model.fileName())
        : model.downloadUrl();
  }

  public String assetDownloadUrl(Asset asset) {
    if (!asset.equals(assets.get(asset.id()))) {
      throw new IllegalArgumentException("Asset is not from the trusted catalog");
    }
    return asset.downloadUrl().isEmpty()
        ? "https://github.com/"
            + asset.releaseRepository()
            + "/releases/download/"
            + asset.releaseTag()
            + "/"
            + asset.assetName()
        : asset.downloadUrl();
  }

  private static String engineReleaseBase(JSONObject root) {
    String origin = root.optString("origin", "official-release");
    if (origin.equals("official-release")) {
      if (root.has("engineReleaseRepository") || root.has("engineReleaseTag")) {
        throw new IllegalStateException("Official assets cannot override the download repository");
      }
      return "https://github.com/lightvector/KataGo/releases/download/"
          + required(root, "katagoReleaseTag");
    }
    if (!origin.equals("project-source-build")
        || !root.optString("engineReleaseRepository").equals("wimi321/lizzieyzy-next")
        || !required(root, "katagoSourceCommit").matches("[0-9a-f]{40}")
        || !required(root, "engineReleaseTag").matches("next-\\d{4}-\\d{2}-\\d{2}\\.[1-9][0-9]*")) {
      throw new IllegalStateException("Invalid trusted project source release identity");
    }
    return "https://github.com/wimi321/lizzieyzy-next/releases/download/"
        + required(root, "engineReleaseTag");
  }

  private static String releaseUrl(String tag, String fileName) {
    return "https://github.com/lightvector/KataGo/releases/download/" + tag + "/" + fileName;
  }

  private static Map<String, Model> parseModels(JSONObject values) {
    Map<String, Model> parsed = new LinkedHashMap<>();
    for (String id : values.keySet()) {
      JSONObject value = values.getJSONObject(id);
      parsed.put(
          id,
          new Model(
              id,
              required(value, "fileName"),
              required(value, "displayFamily"),
              required(value, "tier"),
              required(value, "architecture"),
              required(value, "minimumKataGoVersion"),
              value.getLong("sizeBytes"),
              requiredSha256(value, "sha256"),
              value.optBoolean("bundled", false),
              modelDownloadOverride(value),
              value.optString("publishedAt", "2026-07-29")));
    }
    return parsed;
  }

  private static String modelDownloadOverride(JSONObject value) {
    String url = value.optString("downloadUrl", "").trim();
    if (!url.isEmpty()
        && !url.equals(
            "https://media.katagotraining.org/uploaded/networks/models/kata1/"
                + required(value, "fileName"))) {
      throw new IllegalStateException("Unsupported official model download URL");
    }
    return url;
  }

  private Map<String, Asset> parseAssets(JSONObject values, JSONObject root) {
    Map<String, Asset> parsed = new LinkedHashMap<>();
    for (String id : values.keySet()) {
      JSONObject value = values.getJSONObject(id);
      if (!required(value, "assetName").matches("[A-Za-z0-9][A-Za-z0-9._-]*\\.zip")) {
        throw new IllegalStateException("Unsafe KataGo asset name");
      }
      SourceIdentity identity = sourceIdentity(root, value, id);
      String executableSha256 = optionalSha256(value, "executableSha256");
      parsed.put(
          id,
          new Asset(
              id,
              required(value, "platform"),
              required(value, "backend"),
              required(value, "assetName"),
              value.getLong("sizeBytes"),
              requiredSha256(value, "sha256"),
              executableSha256,
              value.optString("runtimeProfile", ""),
              value.optString("gpuFamily", ""),
              required(value, "releaseTier"),
              zlibLinkage(value),
              assetDownloadOverride(value),
              value.optString("origin", origin),
              identity.commit(),
              identity.sourceRepository(),
              identity.releaseRepository(),
              identity.releaseTag(),
              identity.katagoVersion(),
              previousExecutableSha256(value, id, executableSha256)));
    }
    return parsed;
  }

  private String assetDownloadOverride(JSONObject value) {
    String assetOrigin = value.optString("origin", origin);
    String url = value.optString("downloadUrl", "").trim();
    if (assetOrigin.equals("official-release")) {
      if (value.has("origin")) {
        requiredSha256(value, "inventorySha256");
      }
      String name = required(value, "assetName");
      String expected = releaseUrl(katagoReleaseTag, name);
      if (!name.contains("-" + katagoReleaseTag + "-")
          || (!url.isEmpty() && !url.equals(expected))
          || (value.has("origin") && !url.equals(expected))) {
        throw new IllegalStateException("Unsupported official engine download URL");
      }
    } else if (!assetOrigin.equals("project-source-build") || !url.isEmpty()) {
      throw new IllegalStateException("Unsupported engine origin or download URL");
    }
    return url;
  }

  /**
   * A fork release is its own KataGo source, so it also states the version its engine reports
   * ({@code katagoVersion}), which can differ from the catalog-wide version of the other assets.
   */
  private SourceIdentity sourceIdentity(JSONObject root, JSONObject asset, String id) {
    boolean overridden =
        asset.has("katagoSourceCommit")
            || asset.has("katagoSourceRepository")
            || asset.has("engineReleaseRepository")
            || asset.has("engineReleaseTag")
            || asset.has("katagoVersion");
    if (overridden) {
      String commit = required(asset, "katagoSourceCommit");
      if (!(id.equals("windows-nvidia") || id.equals("windows-nvidia-cuda13"))
          || !asset.optString("origin").equals("project-source-build")
          || !commit.matches("[0-9a-f]{40}")
          || !required(asset, "katagoSourceRepository").equals("https://github.com/22nsuk/KataGo")
          || !required(asset, "engineReleaseRepository").equals("22nsuk/KataGo")
          || !required(asset, "engineReleaseTag").equals("kg-next-" + commit.substring(0, 12))
          || !required(asset, "katagoVersion").matches("[0-9]+\\.[0-9]+\\.[0-9]+")
          || asset.has("inventorySha256")
          || !asset.optString("downloadUrl").isEmpty()) {
        throw new IllegalStateException("Invalid custom source release identity: " + id);
      }
      requiredSha256(asset, "executableSha256");
      requiredSha256(asset, "sourceMetadataSha256");
      String profile = id.equals("windows-nvidia") ? "cuda12.8-cudnn9" : "cuda13.2-cudnn9.24";
      if (!asset.optString("backend").equals("cuda")
          || !asset.optString("platform").equals("windows-x64")
          || !asset.optString("runtimeProfile").equals(profile)) {
        throw new IllegalStateException("Invalid custom CUDA runtime identity: " + id);
      }
      return new SourceIdentity(
          commit,
          required(asset, "katagoSourceRepository"),
          required(asset, "engineReleaseRepository"),
          required(asset, "engineReleaseTag"),
          required(asset, "katagoVersion"));
    }
    if (root.has("katagoSourceRepository")) {
      throw new IllegalStateException("Global source repository overrides are unsupported");
    }
    if (asset.optString("origin").equals("project-source-build")
        && !origin.equals("project-source-build")) {
      throw new IllegalStateException(
          "Source asset requires explicit custom source identity: " + id);
    }
    return new SourceIdentity(
        katagoSourceCommit,
        "https://github.com/lightvector/KataGo",
        root.optString("engineReleaseRepository", "lightvector/KataGo"),
        root.optString("engineReleaseTag", katagoReleaseTag),
        katagoVersion);
  }

  private record SourceIdentity(
      String commit,
      String sourceRepository,
      String releaseRepository,
      String releaseTag,
      String katagoVersion) {}

  public String engineManifestText(Asset asset) {
    if (!asset.equals(assets.get(asset.id()))) {
      throw new IllegalArgumentException("Asset is not from the trusted catalog");
    }
    String sourceCommit = asset.origin().equals("project-source-build") ? asset.sourceCommit() : "";
    String provenance =
        asset.sourceRepository().equals("https://github.com/22nsuk/KataGo")
            ? "Source repository: "
                + asset.sourceRepository()
                + "\nEngine release repository: "
                + asset.releaseRepository()
                + "\nEngine release tag: "
                + asset.releaseTag()
                + "\n"
            : "";
    return "Manifest schema: 2\nKataGo release: "
        + katagoReleaseTag
        + "\nAsset ID: "
        + asset.id()
        + "\nAsset: "
        + asset.assetName()
        + "\nAsset SHA-256: "
        + asset.sha256()
        + "\nExecutable SHA-256: "
        + asset.executableSha256()
        + "\nBackend: "
        + asset.backend()
        + "\nOrigin: "
        + asset.origin()
        + "\nSource commit: "
        + sourceCommit
        + "\n"
        + provenance
        + "Zlib linkage: "
        + asset.zlibLinkage()
        + "\n";
  }

  /**
   * Returns the executable the previous windows-nvidia pin shipped, or an empty string. The
   * TensorRT HumanSL companion is a copy of that executable and an app-only update keeps it.
   */
  private static String previousExecutableSha256(
      JSONObject value, String id, String executableSha256) {
    if (!value.has("previousExecutableSha256")) {
      return "";
    }
    String previous = requiredSha256(value, "previousExecutableSha256");
    if (!id.equals("windows-nvidia") || previous.equals(executableSha256)) {
      throw new IllegalStateException("Invalid previous executable SHA-256: " + id);
    }
    return previous;
  }

  private static String zlibLinkage(JSONObject value) {
    String linkage = value.optString("zlibLinkage", "dynamic").trim();
    if (!linkage.equals("dynamic") && !linkage.equals("static")) {
      throw new IllegalStateException("Unsupported KataGo asset zlib linkage: " + linkage);
    }
    return linkage;
  }

  private static String required(JSONObject value, String key) {
    String result = value.optString(key, "").trim();
    if (result.isEmpty()) {
      throw new IllegalStateException("Missing KataGo asset catalog field: " + key);
    }
    return result;
  }

  private static String requiredSha256(JSONObject value, String key) {
    String sha256 = required(value, key).toLowerCase();
    validateSha256(key, sha256);
    return sha256;
  }

  private static String optionalSha256(JSONObject value, String key) {
    String sha256 = value.optString(key, "").trim().toLowerCase();
    if (!sha256.isEmpty()) {
      validateSha256(key, sha256);
    }
    return sha256;
  }

  private static void validateSha256(String key, String sha256) {
    if (!sha256.matches("[0-9a-f]{64}")) {
      throw new IllegalStateException("Invalid KataGo asset catalog SHA-256 for " + key);
    }
  }

  private static KataGoAssetCatalog loadResource() {
    try (InputStream input = KataGoAssetCatalog.class.getResourceAsStream(RESOURCE_NAME)) {
      if (input == null) {
        throw new IllegalStateException("Missing bundled KataGo asset catalog: " + RESOURCE_NAME);
      }
      String json = new String(input.readAllBytes(), StandardCharsets.UTF_8);
      return new KataGoAssetCatalog(new JSONObject(json));
    } catch (IOException e) {
      throw new IllegalStateException("Failed to load bundled KataGo asset catalog", e);
    }
  }

  public record Model(
      String id,
      String fileName,
      String displayFamily,
      String tier,
      String architecture,
      String minimumKataGoVersion,
      long sizeBytes,
      String sha256,
      boolean bundled,
      String downloadUrl,
      String publishedAt) {
    public String modelName() {
      return fileName.endsWith(".bin.gz")
          ? fileName.substring(0, fileName.length() - ".bin.gz".length())
          : fileName;
    }
  }

  public record Asset(
      String id,
      String platform,
      String backend,
      String assetName,
      long sizeBytes,
      String sha256,
      String executableSha256,
      String runtimeProfile,
      String gpuFamily,
      String releaseTier,
      String zlibLinkage,
      String downloadUrl,
      String origin,
      String sourceCommit,
      String sourceRepository,
      String releaseRepository,
      String releaseTag,
      /** The KataGo version this asset's engine reports. */
      String katagoVersion,
      /** windows-nvidia only: the executable the previous pin shipped, or an empty string. */
      String previousExecutableSha256) {}
}
