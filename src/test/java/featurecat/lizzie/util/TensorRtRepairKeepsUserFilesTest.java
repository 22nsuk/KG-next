package featurecat.lizzie.util;

import static featurecat.lizzie.util.TensorRtCompanionFixture.ENGINE_MANIFEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;

import com.sun.net.httpserver.HttpServer;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.util.KataGoAutoSetupHelper.DownloadSession;
import featurecat.lizzie.util.KataGoAutoSetupHelper.SetupSnapshot;
import featurecat.lizzie.util.KataGoRuntimeHelper.TensorRtInstallStatus;
import featurecat.lizzie.util.KataGoRuntimeHelper.TensorRtRepairContext;
import featurecat.lizzie.util.TensorRtCompanionFixture.Layout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The TensorRT engine and AI Coach's CUDA companion share a folder in which users also keep configs
 * and weights. A repair replaces only the outdated part and leaves the user's files, and an
 * outdated companion stops AI Coach but not ordinary analysis.
 */
public class TensorRtRepairKeepsUserFilesTest {
  private static final String CURRENT_ENGINE = "tensorrt main executable";
  private static final String CURRENT_COMPANION = "companion of the current pin";
  private static final String RUNTIME_MANIFEST = "lizzieyzy-next-nvidia-runtime-manifest.txt";

  private TensorRtCompanionFixture.Isolation isolation;
  private final Map<String, String> previousProperties = new TreeMap<>();
  private final ConcurrentLinkedQueue<String> requests = new ConcurrentLinkedQueue<>();
  private HttpServer server;

  @BeforeEach
  void serveTheCurrentPackages() throws Exception {
    isolation = TensorRtCompanionFixture.isolateEnvironment();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.start();
    serve("katago", zip("katago.exe", CURRENT_ENGINE, "msvcp140.dll", "new", "cacert.pem", "new"));
    serve("companion", zip("katago.exe", CURRENT_COMPANION));
    setProperty("lizzie.tensorrt.skipRuntimePackagesForTests", "true");
  }

  @AfterEach
  void restoreEnvironment() {
    server.stop(0);
    KataGoRuntimeHelper.setTensorRtFileMoveForTests(null);
    previousProperties.forEach(
        (key, value) -> {
          if (value == null) System.clearProperty(key);
          else System.setProperty(key, value);
        });
    isolation.close();
  }

  @ParameterizedTest
  @EnumSource(Layout.class)
  void repairingAnOutdatedCompanionTouchesNothingElse(Layout layout) throws Exception {
    TensorRtCompanionFixture fixture = TensorRtCompanionFixture.install(layout);
    KataGoRuntimeHelper.setHumanSlCompanionSha256ForTests(sha256(CURRENT_COMPANION));
    addUserFiles(fixture);
    Map<String, String> before = contents(fixture.engineDir);

    SetupSnapshot snapshot = fixture.snapshot().withEnginePath(fixture.tensorRtEngine);
    TensorRtInstallStatus offered = KataGoRuntimeHelper.inspectTensorRtInstall(snapshot);
    TensorRtInstallStatus repaired =
        KataGoRuntimeHelper.repairTensorRtComponents(snapshot, null, new DownloadSession());

    before.put("katago-human-sl-cuda.exe", CURRENT_COMPANION);
    Map<String, String> after = contents(fixture.engineDir);
    String manifest = after.get(ENGINE_MANIFEST);
    before.put(ENGINE_MANIFEST, manifest);
    assertAll(
        () -> assertEquals(before, after),
        () -> assertEquals(List.of("companion"), List.copyOf(requests)),
        () -> assertTrue(offered.engineCurrent),
        () -> assertFalse(offered.companionReady),
        () -> assertTrue(offered.repairable),
        () -> assertTrue(manifest.contains(sha256(CURRENT_COMPANION))),
        () -> assertTrue(repaired.installed),
        () -> assertNoLeftovers(fixture));
  }

  @ParameterizedTest
  @EnumSource(Layout.class)
  void replacingAnOutdatedEngineKeepsTheUsersFiles(Layout layout) throws Exception {
    TensorRtCompanionFixture fixture = TensorRtCompanionFixture.install(layout);
    KataGoRuntimeHelper.setHumanSlCompanionSha256ForTests(sha256(CURRENT_COMPANION));
    Files.writeString(fixture.tensorRtEngine, "an older tensorrt engine");
    Files.writeString(fixture.engineDir.resolve("msvcp140.dll"), "old");
    addUserFiles(fixture);
    Path models = Files.createDirectories(fixture.root.resolve("elsewhere"));
    Files.writeString(models.resolve("large.bin.gz"), "large");
    linkFolder(fixture.engineDir.resolve("models"), models);
    Map<String, String> before = contents(fixture.engineDir);

    SetupSnapshot snapshot = fixture.snapshot().withEnginePath(fixture.tensorRtEngine);
    TensorRtInstallStatus offered = KataGoRuntimeHelper.inspectTensorRtInstall(snapshot);
    TensorRtInstallStatus repaired =
        KataGoRuntimeHelper.repairTensorRtComponents(snapshot, null, new DownloadSession());

    before.put("katago.exe", CURRENT_ENGINE);
    before.put("msvcp140.dll", "new");
    before.put("cacert.pem", "new");
    before.put("katago-human-sl-cuda.exe", CURRENT_COMPANION);
    Map<String, String> after = contents(fixture.engineDir);
    before.put(ENGINE_MANIFEST, after.get(ENGINE_MANIFEST));
    assertAll(
        () -> assertEquals(before, after),
        () ->
            assertEquals(
                "large", Files.readString(fixture.engineDir.resolve("models/large.bin.gz"))),
        () -> assertEquals("large", Files.readString(models.resolve("large.bin.gz"))),
        () -> assertEquals(List.of("katago", "companion"), List.copyOf(requests)),
        () -> assertFalse(offered.engineCurrent),
        () -> assertTrue(repaired.installed),
        () -> assertNoLeftovers(fixture));
  }

  /**
   * A certificate file the user replaced by a link comes back as that link when the first new file
   * cannot be put in place. The absolute link and the plain file are the controls.
   */
  @ParameterizedTest
  @CsvSource({
    "FULL_PACKAGE, relative, move",
    "FULL_PACKAGE, relative, copy",
    "FULL_PACKAGE, dangling, move",
    "FULL_PACKAGE, dangling, copy",
    "FULL_PACKAGE, absolute, move",
    "FULL_PACKAGE, absolute, copy",
    "FULL_PACKAGE, file, move",
    "FULL_PACKAGE, file, copy",
    "ONLINE_INSTALL_WITH_SHARED_RUNTIME, relative, move",
    "ONLINE_INSTALL_WITH_SHARED_RUNTIME, relative, copy",
    "ONLINE_INSTALL_WITH_SHARED_RUNTIME, dangling, move",
    "ONLINE_INSTALL_WITH_SHARED_RUNTIME, dangling, copy",
    "ONLINE_INSTALL_WITH_SHARED_RUNTIME, absolute, move",
    "ONLINE_INSTALL_WITH_SHARED_RUNTIME, absolute, copy",
    "ONLINE_INSTALL_WITH_SHARED_RUNTIME, file, move",
    "ONLINE_INSTALL_WITH_SHARED_RUNTIME, file, copy"
  })
  void aFailedReplacementPutsTheUsersLinkBack(Layout layout, String kind, String restoredBy)
      throws Exception {
    TensorRtCompanionFixture fixture = TensorRtCompanionFixture.install(layout);
    Files.writeString(fixture.tensorRtEngine, "an older tensorrt engine");
    Path certificate = fixture.engineDir.resolve("cacert.pem");
    Path company = Files.createDirectories(fixture.engineDir.resolve("certs"));
    Files.writeString(company.resolve("company.pem"), "company");
    Path linkTarget =
        switch (kind) {
          case "relative" -> Path.of("certs", "company.pem");
          case "dangling" -> Path.of("certs", "gone.pem");
          case "absolute" -> company.resolve("company.pem").toAbsolutePath();
          default -> null;
        };
    if (linkTarget == null) {
      Files.writeString(certificate, "company");
    } else {
      linkFile(certificate, linkTarget);
    }
    Map<String, String> before = contents(fixture.engineDir);
    KataGoRuntimeHelper.setTensorRtFileMoveForTests(
        (source, target) -> {
          String from = source.getParent().getFileName().toString();
          if (from.contains(".installing-")
              || (restoredBy.equals("copy") && from.contains(".backup-"))) {
            throw new IOException("injected " + source.getFileName());
          }
          Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        });

    SetupSnapshot snapshot = fixture.snapshot().withEnginePath(fixture.tensorRtEngine);
    IOException failure =
        assertThrows(
            IOException.class,
            () ->
                KataGoRuntimeHelper.repairTensorRtComponents(
                    snapshot, null, new DownloadSession()));

    assertTrue(failure.getMessage().startsWith("injected "), failure.toString());
    assertTrue(Files.exists(certificate, LinkOption.NOFOLLOW_LINKS), "the certificate is back");
    assertEquals(linkTarget != null, Files.isSymbolicLink(certificate));
    if (linkTarget != null) {
      assertEquals(linkTarget, Files.readSymbolicLink(certificate));
    }
    assertEquals(before, contents(fixture.engineDir));
    if (restoredBy.equals("move")) {
      assertNoLeftovers(fixture);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"outdated", "missing"})
  void theCompanionIsRequiredForAiCoachButNotForAnalysis(String companion) throws Exception {
    TensorRtCompanionFixture fixture =
        TensorRtCompanionFixture.install(Layout.ONLINE_INSTALL_WITH_SHARED_RUNTIME);
    removeCurrentCompanion(fixture, companion);
    Path model = Files.writeString(fixture.root.resolve("human.bin.gz"), "model");
    String command = fixture.humanSlCommand(model);
    List<String> launch = List.of(fixture.tensorRtEngine.toString(), "gtp");

    TensorRtRepairContext coach =
        KataGoRuntimeHelper.inspectHumanSlTensorRtStartupFailure(command);
    TensorRtInstallStatus status = KataGoRuntimeHelper.inspectTensorRtInstall(fixture.snapshot());
    assertAll(
        () ->
            assertDoesNotThrow(
                () ->
                    KataGoRuntimeHelper.ensureBundledRuntimeReady(
                        fixture.tensorRtEngine, launch, null)),
        () -> assertEquals(List.of(TensorRtInstallStatus.MISSING_COMPANION), coach.missingItems),
        () -> assertTrue(coach.repairable),
        () -> assertFalse(coach.displayMessage.isBlank()),
        () -> assertTrue(status.engineCurrent),
        () -> assertFalse(status.companionReady),
        () -> assertFalse(status.installed),
        () -> assertTrue(KataGoRuntimeHelper.canRepairTensorRt(fixture.snapshot())));
  }

  /** The control for the case above: ordinary analysis still needs the engine's own runtime. */
  @Test
  void analysisStillNeedsTheTensorRtRuntime() throws Exception {
    TensorRtCompanionFixture fixture =
        TensorRtCompanionFixture.install(Layout.ONLINE_INSTALL_WITH_SHARED_RUNTIME);
    assertNull(KataGoRuntimeHelper.inspectTensorRtStartupFailure(fixture.tensorRtEngine, "gtp"));
    Files.delete(fixture.runtimeDir.resolve("cudnn64_9.dll"));
    assertEquals(
        List.of(TensorRtInstallStatus.MISSING_RUNTIME),
        KataGoRuntimeHelper.inspectTensorRtStartupFailure(fixture.tensorRtEngine, "gtp")
            .missingItems);
  }

  /** AI Coach asks for the packaged companion even when another bundled CUDA engine could run. */
  @ParameterizedTest
  @ValueSource(strings = {"outdated", "missing"})
  void aRepairAiCoachAskedForIsOfferedDespiteAnotherCudaEngine(String companion) throws Exception {
    TensorRtCompanionFixture fixture =
        TensorRtCompanionFixture.install(Layout.ONLINE_INSTALL_WITH_SHARED_RUNTIME);
    removeCurrentCompanion(fixture, companion);
    configureAnotherCudaEngine(fixture);
    String command =
        fixture.humanSlCommand(Files.writeString(fixture.root.resolve("human.bin.gz"), "model"));

    TensorRtRepairContext coach =
        KataGoRuntimeHelper.inspectHumanSlTensorRtStartupFailure(command);
    assertEquals(List.of(TensorRtInstallStatus.MISSING_COMPANION), coach.missingItems);
    SetupSnapshot snapshot = fixture.snapshot();
    assertTrue(KataGoRuntimeHelper.inspectTensorRtInstall(snapshot).companionReady);
    assertFalse(KataGoRuntimeHelper.inspectTensorRtInstall(snapshot, null, coach).companionReady);
    assertTrue(KataGoRuntimeHelper.canRepairTensorRt(snapshot, coach));

    KataGoRuntimeHelper.repairTensorRtComponents(snapshot, null, new DownloadSession(), coach);
    assertEquals(List.of("companion"), List.copyOf(requests));
    assertNull(KataGoRuntimeHelper.inspectHumanSlTensorRtStartupFailure(command));
  }

  /** An engine manifest that is damaged or describes another executable is still rejected. */
  @ParameterizedTest
  @ValueSource(strings = {"companion-name", "companion-digest", "engine-digest", "engine"})
  void aDamagedManifestOrEngineIsStillOutdated(String damage) throws Exception {
    TensorRtCompanionFixture fixture =
        TensorRtCompanionFixture.install(Layout.ONLINE_INSTALL_WITH_SHARED_RUNTIME);
    SetupSnapshot snapshot = fixture.snapshot();
    assertTrue(KataGoRuntimeHelper.inspectTensorRtInstall(snapshot).engineCurrent);
    Path manifest = fixture.engineDir.resolve(ENGINE_MANIFEST);
    String text = Files.readString(manifest);
    String companionDigest = "HumanSL companion SHA-256: ";
    switch (damage) {
      case "companion-name" ->
          text = text.replace("katago-human-sl-cuda.exe", "another-companion.exe");
      case "companion-digest" ->
          text =
              text.replace(
                  companionDigest + TensorRtCompanionFixture.sha256(fixture.companion),
                  companionDigest + "4690");
      case "engine-digest" ->
          text =
              text.replace(
                  TensorRtCompanionFixture.sha256(fixture.tensorRtEngine), "e".repeat(64));
      default -> Files.writeString(fixture.tensorRtEngine, "changed");
    }
    Files.writeString(manifest, text);
    assertFalse(KataGoRuntimeHelper.inspectTensorRtInstall(snapshot).engineCurrent);
  }

  private static void removeCurrentCompanion(TensorRtCompanionFixture fixture, String companion)
      throws Exception {
    KataGoRuntimeHelper.setHumanSlCompanionSha256ForTests(sha256(CURRENT_COMPANION));
    if (companion.equals("missing")) {
      Files.delete(fixture.companion);
      fixture.writeManifest(false);
    }
  }

  private static void configureAnotherCudaEngine(TensorRtCompanionFixture fixture)
      throws IOException {
    Path folder =
        Files.createDirectories(
            fixture.runtimeWorkDirectory.resolve("engines/katago/windows-x64-nvidia"));
    Path engine = Files.writeString(folder.resolve("katago.exe"), "another cuda engine");
    Files.writeString(folder.resolve("libz.dll"), "");
    Files.writeString(folder.resolve("lizzieyzy-next-engine-backend.txt"), "nvidia\n");
    Files.writeString(folder.resolve(RUNTIME_MANIFEST), "profile: cuda12.8-cudnn9\n");
    Lizzie.config.leelazConfig.put(
        "engine-settings-list",
        new JSONArray().put(new JSONObject().put("command", "\"" + engine + "\" gtp")));
  }

  private static void addUserFiles(TensorRtCompanionFixture fixture) throws IOException {
    Path folder = fixture.engineDir;
    Files.writeString(folder.resolve("gtp.cfg"), "my gtp");
    Files.writeString(folder.resolve("analysis.cfg"), "my analysis");
    Files.writeString(folder.resolve("default_gtp.cfg"), "my edited default");
    Files.writeString(folder.resolve("mine.bin.gz"), "my first model");
    Files.createDirectories(folder.resolve("weights/older"));
    Files.writeString(folder.resolve("weights/mine.bin.gz"), "my model");
    Files.writeString(folder.resolve("weights/older/mine.txt.gz"), "my old model");
    Files.createDirectories(folder.resolve("licenses/nvidia-runtime"));
    Files.writeString(folder.resolve("licenses/nvidia-runtime/TensorRT.txt"), "license");
  }

  /** The regular files of the folder itself; a linked folder is not followed. */
  private static Map<String, String> contents(Path folder) throws IOException {
    Map<String, String> contents = new TreeMap<>();
    try (var paths = Files.walk(folder)) {
      for (Path path : (Iterable<Path>) paths::iterator) {
        String name = folder.relativize(path).toString().replace('\\', '/');
        if (Files.isRegularFile(path) && !name.startsWith("models/")) {
          contents.put(name, Files.readString(path));
        }
      }
    }
    return contents;
  }

  private static void assertNoLeftovers(TensorRtCompanionFixture fixture) throws IOException {
    try (var siblings = Files.list(fixture.engineDir.getParent())) {
      assertEquals(List.of(fixture.engineDir), siblings.toList());
    }
  }

  private static void linkFile(Path link, Path target) {
    try {
      Files.createSymbolicLink(link, target);
    } catch (IOException | UnsupportedOperationException noSymbolicLinks) {
      abort("Symbolic links are not available: " + noSymbolicLinks);
    }
  }

  private static void linkFolder(Path link, Path target) throws Exception {
    try {
      Files.createSymbolicLink(link, target);
    } catch (IOException | UnsupportedOperationException noSymbolicLinks) {
      // Windows needs a privilege for symbolic links, but not for junctions.
      Process junction =
          new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
              .redirectErrorStream(true)
              .start();
      junction.getInputStream().readAllBytes();
      assertEquals(0, junction.waitFor());
    }
  }

  private void serve(String name, byte[] archive) throws Exception {
    server.createContext(
        "/" + name + ".zip",
        exchange -> {
          requests.add(name);
          exchange.sendResponseHeaders(200, archive.length);
          try (var body = exchange.getResponseBody()) {
            body.write(archive);
          }
        });
    String prefix = "lizzie.tensorrt." + name;
    setProperty(
        prefix + ".url", "http://127.0.0.1:" + server.getAddress().getPort() + "/" + name + ".zip");
    setProperty(prefix + ".sha256", sha256(archive));
    setProperty(prefix + ".size", Integer.toString(archive.length));
  }

  private void setProperty(String key, String value) {
    previousProperties.putIfAbsent(key, System.getProperty(key));
    System.setProperty(key, value);
  }

  private static byte[] zip(String... namesAndContents) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream output = new ZipOutputStream(bytes)) {
      for (int index = 0; index < namesAndContents.length; index += 2) {
        output.putNextEntry(new ZipEntry(namesAndContents[index]));
        output.write(namesAndContents[index + 1].getBytes(StandardCharsets.UTF_8));
        output.closeEntry();
      }
    }
    return bytes.toByteArray();
  }

  private static String sha256(String text) throws Exception {
    return sha256(text.getBytes(StandardCharsets.UTF_8));
  }

  private static String sha256(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }
}
