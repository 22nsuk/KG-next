package featurecat.lizzie.util;

import static featurecat.lizzie.util.TensorRtCompanionFixture.ENGINE_MANIFEST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.util.KataGoRuntimeHelper.NvidiaRuntimeStatus;
import featurecat.lizzie.util.KataGoRuntimeHelper.TensorRtInstallStatus;
import featurecat.lizzie.util.TensorRtCompanionFixture.Layout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * An app-only update replaces the application but keeps an installed TensorRT engine and the
 * HumanSL CUDA companion beside it, a copy of the windows-nvidia executable the previous pin
 * shipped. Startup and AI Coach keep running that companion; install and repair write the current
 * one.
 */
public class TensorRtPreviousCompanionTest {
  /** The companion a newer pin ships; the fixture's companion becomes the previous pin's. */
  private static final String NEWER_PIN = "c".repeat(64);

  private TensorRtCompanionFixture.Isolation isolation;

  @BeforeEach
  void isolateEnvironment() {
    isolation = TensorRtCompanionFixture.isolateEnvironment();
  }

  @AfterEach
  void restoreEnvironment() {
    isolation.close();
  }

  @Test
  void productionAcceptsTheCompanionTheCatalogsPreviousPinShipped() {
    KataGoAssetCatalog.Asset nvidia = KataGoAssetCatalog.get().asset("windows-nvidia");
    assertEquals(
        nvidia.previousExecutableSha256(),
        KataGoRuntimeHelper.HUMAN_SL_CUDA_PREVIOUS_COMPANION_SHA256);
    assertEquals(64, KataGoRuntimeHelper.HUMAN_SL_CUDA_PREVIOUS_COMPANION_SHA256.length());
    assertFalse(
        KataGoRuntimeHelper.HUMAN_SL_CUDA_PREVIOUS_COMPANION_SHA256.equals(
            KataGoRuntimeHelper.HUMAN_SL_CUDA_COMPANION_SHA256));
  }

  @ParameterizedTest
  @EnumSource(Layout.class)
  void appOnlyUpdateKeepsThePreviousPinsCompanionRunning(Layout layout) throws Exception {
    TensorRtCompanionFixture fixture = TensorRtCompanionFixture.install(layout);
    String installed = sha256(fixture.companion);
    Path model = Files.writeString(fixture.root.resolve("human.bin.gz"), "model");
    String command = fixture.humanSlCommand(model);

    // The update pins a newer companion. Without the previous pin only AI Coach is blocked.
    KataGoRuntimeHelper.setHumanSlCompanionSha256ForTests(NEWER_PIN);
    KataGoRuntimeHelper.setPreviousHumanSlCompanionSha256ForTests("d".repeat(64));
    assertNull(KataGoRuntimeHelper.inspectTensorRtStartupFailure(fixture.tensorRtEngine, command));
    assertNotNull(KataGoRuntimeHelper.inspectHumanSlTensorRtStartupFailure(command));

    KataGoRuntimeHelper.setPreviousHumanSlCompanionSha256ForTests(installed);
    assertNull(KataGoRuntimeHelper.inspectTensorRtStartupFailure(fixture.tensorRtEngine, command));
    assertNull(KataGoRuntimeHelper.inspectHumanSlTensorRtStartupFailure(command));
    assertEquals(
        fixture.companion.toAbsolutePath().normalize(),
        KataGoRuntimeHelper.resolveHumanSlCudaCompanion(fixture.tensorRtEngine));
    NvidiaRuntimeStatus companion = KataGoRuntimeHelper.inspectNvidiaRuntime(fixture.companion, "");
    assertTrue(companion.ready, layout + " companion: " + companion.missingDlls);
    assertTrue(companion.verifiedStaticZlib, layout.toString());
  }

  @Test
  void installStatusKeepsThePreviousCompanionUntilARepairReplacesIt() throws Exception {
    TensorRtCompanionFixture fixture =
        TensorRtCompanionFixture.install(Layout.ONLINE_INSTALL_WITH_SHARED_RUNTIME);
    KataGoRuntimeHelper.setPreviousHumanSlCompanionSha256ForTests(sha256(fixture.companion));
    KataGoRuntimeHelper.setHumanSlCompanionSha256ForTests(NEWER_PIN);

    TensorRtInstallStatus status = KataGoRuntimeHelper.inspectTensorRtInstall(fixture.snapshot());
    assertTrue(status.engineCurrent);
    assertTrue(status.companionReady);
    assertTrue(status.runtimeReady);
    assertTrue(status.installed);
  }

  @Test
  void onlyThePreviousCompanionItsManifestRecordsIsAccepted() throws Exception {
    TensorRtCompanionFixture fixture =
        TensorRtCompanionFixture.install(Layout.ONLINE_INSTALL_WITH_SHARED_RUNTIME);
    String installed = sha256(fixture.companion);
    String command =
        fixture.humanSlCommand(Files.writeString(fixture.root.resolve("h.bin.gz"), "m"));
    Path manifest = fixture.engineDir.resolve(ENGINE_MANIFEST);
    KataGoRuntimeHelper.setHumanSlCompanionSha256ForTests(NEWER_PIN);
    KataGoRuntimeHelper.setPreviousHumanSlCompanionSha256ForTests(installed);
    assertNull(KataGoRuntimeHelper.inspectHumanSlTensorRtStartupFailure(command));

    // The manifest names the newer pin, but the executable beside it is the previous one.
    Files.writeString(
        manifest,
        Files.readString(manifest)
            .replace(
                "HumanSL companion SHA-256: " + installed,
                "HumanSL companion SHA-256: " + NEWER_PIN));
    assertNotNull(KataGoRuntimeHelper.inspectHumanSlTensorRtStartupFailure(command));
    assertFalse(KataGoRuntimeHelper.inspectNvidiaRuntime(fixture.companion, "").verifiedStaticZlib);

    // A manifest that records neither pin still describes a current TensorRT engine.
    Files.writeString(
        manifest,
        Files.readString(manifest)
            .replace(
                "HumanSL companion SHA-256: " + NEWER_PIN,
                "HumanSL companion SHA-256: " + "e".repeat(64)));
    assertNull(KataGoRuntimeHelper.inspectTensorRtStartupFailure(fixture.tensorRtEngine, command));
    assertEquals(
        List.of(TensorRtInstallStatus.MISSING_COMPANION),
        KataGoRuntimeHelper.inspectHumanSlTensorRtStartupFailure(command).missingItems);

    // A changed companion is neither pin, whatever the manifest records.
    fixture.writeManifest(true);
    Files.writeString(fixture.companion, "modified companion");
    assertNotNull(KataGoRuntimeHelper.inspectHumanSlTensorRtStartupFailure(command));
    assertFalse(KataGoRuntimeHelper.inspectNvidiaRuntime(fixture.companion, "").verifiedStaticZlib);
  }

  private static String sha256(Path path) throws Exception {
    return HexFormat.of()
        .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
  }
}
