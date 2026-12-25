package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import featurecat.lizzie.util.KataGoAutoSetupHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineStartupProgress;
import featurecat.lizzie.gui.KataGoAutoSetupDialog.WeightSwitchDisplayState;
import featurecat.lizzie.util.KataGoAutoSetupHelper.DownloadSession;
import featurecat.lizzie.util.KataGoAutoSetupHelper.EngineValidationResult;
import featurecat.lizzie.util.KataGoAutoSetupHelper.EngineValidationStatus;
import featurecat.lizzie.util.KataGoAutoSetupHelper.RemoteWeightInfo;
import featurecat.lizzie.util.KataGoAutoSetupHelper.SetupResult;
import featurecat.lizzie.util.KataGoAutoSetupHelper.SetupSnapshot;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import java.awt.CardLayout;
import java.awt.Cursor;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.event.ActionEvent;
import java.awt.event.FocusEvent;
import java.awt.event.FocusListener;
import java.awt.event.InputEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JToggleButton;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import sun.misc.Unsafe;

class KataGoAutoSetupCatalogRegressionTest {
  @TempDir Path root;

  @ParameterizedTest
  @ValueSource(strings = {"en-US", "ko", "ja-JP", "zh-CN", "zh-TW", "zh-HK", "th-TH"})
  void startupPresentationUsesTheEngineBudgetAndSeparatesSynchronizationAndFailure(String language)
      throws Exception {
    var previous = Lizzie.resourceBundle;
    try {
      Lizzie.resourceBundle = java.util.ResourceBundle.getBundle(
          "l10n.DisplayStrings", java.util.Locale.forLanguageTag(language));
      HeadlessRefreshDialog dialog = unconstructedDialog();
      String waiting = dialog.appliedEngineProgressText(new EngineStartupProgress.Snapshot(
          EngineStartupProgress.Stage.TENSORRT_PLAN, 36_000L, 564_000L));
      assertTrue(waiting.contains(Lizzie.resourceBundle.getString("AutoSetup.weightSwitchPlan")));
      assertTrue(waiting.contains("36"));
      assertTrue(waiting.contains("564"));
      assertEquals(Lizzie.resourceBundle.getString("AutoSetup.weightSwitchSynchronizing"),
          dialog.appliedEngineProgressText(new EngineStartupProgress.Snapshot(
              EngineStartupProgress.Stage.SYNCHRONIZING, 37_000L, 563_000L)));
      assertEquals(Lizzie.resourceBundle.getString("AutoSetup.weightSwitchActivationFailed"),
          dialog.appliedEngineFailureMessage(KataGoAutoSetupDialog.AppliedEngineWaitState.FAILED, null));
      assertEquals(Lizzie.resourceBundle.getString("AutoSetup.weightSwitchEngineChanged"),
          dialog.appliedEngineFailureMessage(KataGoAutoSetupDialog.AppliedEngineWaitState.SUPERSEDED, null));
    } finally {
      Lizzie.resourceBundle = previous;
    }
  }

  @Test
  void unavailableSavedEntryRefreshRestoresRetryWithoutUnlockingSidebar() throws Exception {
    // No native window is needed to exercise the real completion path. Missing/remote entries
    // have no later validation callback to repair these controls.
    HeadlessRefreshDialog dialog = unconstructedDialog();
    JFontButton refresh = new JFontButton();
    JFontButton close = new JFontButton();
    var sidebar = new KataGoAutoSetupDialog.ExactHitList<String>();
    set(dialog, "selectedBenchmarkEntryId", "saved-entry");
    set(dialog, "snapshot", null);
    set(dialog, "progressBar", new JProgressBar());
    set(dialog, "progressPanel", new JPanel());
    set(dialog, "footerPanel", new JPanel());
    set(dialog, "btnRefresh", refresh);
    set(dialog, "btnClose", close);
    set(dialog, "btnRemoteCompute", new JButton());
    set(dialog, "sectionNav", sidebar);
    Method complete =
        KataGoAutoSetupDialog.class.getDeclaredMethod("setStateRefreshPending", boolean.class);
    complete.setAccessible(true);
    SwingUtilities.invokeAndWait(() -> {
      refresh.setEnabled(false);
      close.setEnabled(false);
      sidebar.setEnabled(false);
      try {
        complete.invoke(dialog, false);
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
      assertTrue(refresh.isEnabled(), "unavailable entries must remain refreshable");
      assertTrue(close.isEnabled());
      assertFalse(sidebar.isEnabled(), "saved-entry scope must never unlock other setup sections");
    });
    set(dialog, "selectedBenchmarkEntryId", "");
    SwingUtilities.invokeAndWait(() -> {
      try {
        complete.invoke(dialog, false);
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
      assertTrue(sidebar.isEnabled(), "normal setup navigation must still be restored");
    });
    set(dialog, "measuredTuningBusy", true);
    SwingUtilities.invokeAndWait(() -> {
      try {
        complete.invoke(dialog, false);
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
      assertFalse(refresh.isEnabled(), "late refresh must preserve measured-review exclusion");
      assertFalse(sidebar.isEnabled());
      assertTrue(close.isEnabled(), "closing must remain possible during review");
    });
  }

  @Test
  void replacedTransformerOnUseIsRejectedBeforeAnyProfileWrite() throws Exception {
    String transformer = KataGoAutoSetupHelper.DEFAULT_TRANSFORMER_MODEL;
    String cnn = "ordinary_" + "x".repeat(transformer.length() - "ordinary_".length());
    Path weight = root.resolve("selected.bin");
    writeHeader(weight, cnn);
    SetupSnapshot selected = snapshot(weight).scanWeightCatalog();
    var modified = Files.getLastModifiedTime(weight);
    long size = Files.size(weight);
    writeHeader(weight, transformer);
    Files.setLastModifiedTime(weight, modified);
    assertEquals(size, Files.size(weight));
    assertEquals(
        cnn, selected.weightCatalog.modelName(weight), "rendering still uses its snapshot");
    Path settings = root.resolve("config.txt");
    Files.writeString(settings, "original configuration");
    byte[] original = Files.readAllBytes(settings);
    AtomicBoolean persisted = new AtomicBoolean();
    var error = assertThrows(KataGoAutoSetupDialog.WeightPreflightException.class,
        () -> KataGoAutoSetupDialog.applyWeightProfileAfterPreflight(selected, validation("1.16.0"),
            ignored -> {
              persisted.set(true);
              Files.writeString(settings, "changed configuration");
              return null;
            }));
    assertEquals(KataGoAutoSetupDialog.WeightSelectionCheck.INCOMPATIBLE, error.check);
    assertFalse(persisted.get());
    assertArrayEquals(original, Files.readAllBytes(settings));
  }

  @Test
  void compatibleReplacementStillRequiresFreshSelectionAndDeletedFileNeverWrites() throws Exception {
    Path weight = root.resolve("selected.bin");
    writeHeader(weight, "custom_first");
    SetupSnapshot selected = snapshot(weight).scanWeightCatalog();
    writeHeader(weight, "custom_other");
    var error = assertThrows(KataGoAutoSetupDialog.WeightPreflightException.class,
        () -> KataGoAutoSetupDialog.applyWeightProfileAfterPreflight(selected, validation("1.18.2"),
            ignored -> { throw new AssertionError("stale selection must not persist"); }));
    assertEquals(KataGoAutoSetupDialog.WeightSelectionCheck.CHANGED, error.check);
    SetupSnapshot refreshed = selected.scanWeightCatalog();
    AtomicBoolean persisted = new AtomicBoolean();
    KataGoAutoSetupDialog.applyWeightProfileAfterPreflight(refreshed, validation("1.18.2"),
        ignored -> { persisted.set(true); return null; });
    assertTrue(persisted.get());
    Files.delete(weight);
    var missing =
        assertThrows(
            KataGoAutoSetupDialog.WeightPreflightException.class,
            () ->
                KataGoAutoSetupDialog.applyWeightProfileAfterPreflight(
                    refreshed,
                    validation("1.18.2"),
                    ignored -> {
                      throw new AssertionError("missing weight must not persist");
                    }));
    assertEquals(KataGoAutoSetupDialog.WeightSelectionCheck.MISSING, missing.check);
  }

  @Test
  void disposalBeforeQueuedEngineReloadStartsDoesNotLaunchIt() throws Exception {
    HeadlessRefreshDialog dialog = unconstructedDialog();
    AtomicBoolean started = new AtomicBoolean();
    AtomicBoolean guardChecked = new AtomicBoolean();
    CountDownLatch dispatched = new CountDownLatch(1);
    Method cancel = KataGoAutoSetupDialog.class.getDeclaredMethod("cancelOwnedSetupTasks");
    cancel.setAccessible(true);
    SwingUtilities.invokeAndWait(
        () -> {
          KataGoAutoSetupDialog.dispatchWeightSwitchReloadWork(
              () -> started.set(true),
              73L,
              () -> {
                assertTrue(SwingUtilities.isEventDispatchThread());
                guardChecked.set(true);
                try {
                  return !(boolean) get(dialog, "disposed");
                } catch (ReflectiveOperationException failure) {
                  throw new AssertionError(failure);
                } finally {
                  dispatched.countDown();
                }
              },
              () -> {
                throw new AssertionError("cancelled scheduling is not a launch failure");
              });
          try {
            cancel.invoke(dialog);
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
    assertTrue(dispatched.await(5, TimeUnit.SECONDS));
    SwingUtilities.invokeAndWait(() -> {});
    assertTrue(guardChecked.get());
    assertFalse(started.get());
  }

  @Test
  void cancellingKeepsStopDisabledEvenWhenMoreProgressArrives() throws Exception {
    HeadlessRefreshDialog dialog = unconstructedDialog();
    initializeRefreshControls(dialog);
    var session = new KataGoAutoSetupHelper.DownloadSession();
    set(dialog, "activeDownloadSession", session);
    set(dialog, "controlsBusy", true);
    set(dialog, "progressPanel", new JPanel());
    set(dialog, "footerPanel", new JPanel());
    set(dialog, "progressBar", new JProgressBar());
    Method stop = KataGoAutoSetupDialog.class.getDeclaredMethod("stopActiveDownload");
    Method progress =
        KataGoAutoSetupDialog.class.getDeclaredMethod(
            "setBusy", boolean.class, String.class, long.class, long.class);
    stop.setAccessible(true);
    progress.setAccessible(true);
    JFontButton stopButton = (JFontButton) get(dialog, "btnStopDownload");
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            progress.invoke(dialog, true, "Working", 0L, -1L);
            assertTrue(stopButton.isEnabled());
            stop.invoke(dialog);
            assertTrue(session.isCancelled());
            assertFalse(stopButton.isEnabled());
            progress.invoke(dialog, true, "Late progress", 100L, 1000L);
            assertFalse(stopButton.isEnabled(), "late progress must preserve the cancelling state");
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
  }

  @Test
  void olderValidationCannotOverwriteANewerCheckForTheSameExecutable() throws Exception {
    HeadlessRefreshDialog dialog = unconstructedDialog();
    SetupSnapshot selected = snapshot(root.resolve("weight.bin.gz"));
    EngineValidationResult current = validation("1.18.2");
    set(dialog, "snapshot", selected);
    set(dialog, "engineValidationRequestId", 2L);
    set(dialog, "engineValidationResult", current);
    Method complete =
        KataGoAutoSetupDialog.class.getDeclaredMethod(
            "completeEngineValidation", long.class, Path.class, EngineValidationResult.class);
    complete.setAccessible(true);
    complete.invoke(dialog, 1L, selected.enginePath, validation("1.17.0"));
    assertSame(current, get(dialog, "engineValidationResult"));
    set(dialog, "disposed", true);
    complete.invoke(dialog, 2L, selected.enginePath, validation("1.17.0"));
    assertSame(
        current, get(dialog, "engineValidationResult"), "disposal invalidates late results too");
  }

  @Test
  void lateTensorRtRepairDoesNotPublishSuccessAfterCancellationOrDisposal() throws Exception {
    SetupSnapshot repairedSnapshot = snapshot(root.resolve("weight.bin.gz"));
    Method complete =
        KataGoAutoSetupDialog.class.getDeclaredMethod(
            "completeTensorRtRepair",
            KataGoAutoSetupHelper.DownloadSession.class,
            KataGoRuntimeHelper.TensorRtInstallStatus.class,
            SetupSnapshot.class);
    complete.setAccessible(true);
    HeadlessRefreshDialog cancelled = unconstructedDialog();
    initializeRefreshControls(cancelled);
    var session = new KataGoAutoSetupHelper.DownloadSession();
    session.cancel();
    set(cancelled, "activeDownloadSession", session);
    set(cancelled, "controlsBusy", true);
    HeadlessRefreshDialog disposed = unconstructedDialog();
    set(disposed, "disposed", true);

    SwingUtilities.invokeAndWait(
        () -> {
          try {
            // The files may have finished installing, but late success cannot show a summary or
            // replace the window's snapshot. Stopping while open still ends its busy state.
            complete.invoke(cancelled, session, null, repairedSnapshot);
            assertEquals(null, get(cancelled, "snapshot"));
            assertEquals(false, get(cancelled, "controlsBusy"));
            assertFalse(((JPanel) get(cancelled, "progressPanel")).isVisible());
            complete.invoke(
                disposed, new KataGoAutoSetupHelper.DownloadSession(), null, repairedSnapshot);
            assertEquals(null, get(disposed, "snapshot"));
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
  }

  @Test
  void acceptedProfileKeepsControlsBusyUntilEngineSwitchHasCompleted() throws Exception {
    HeadlessRefreshDialog dialog = unconstructedDialog();
    var pending = KataGoAutoSetupDialog.WeightSwitchDisplayState.active(null).begin(null);
    set(dialog, "weightSwitchDisplayState", pending);
    Method active = KataGoAutoSetupDialog.class.getDeclaredMethod("hasActiveBackgroundTask");
    active.setAccessible(true);
    assertTrue((boolean) active.invoke(dialog), "reload dispatch has no worker or timer yet");
    set(dialog, "weightSwitchDisplayState", pending.succeed(pending.token(), null));
    assertFalse((boolean) active.invoke(dialog));
  }

  @Test
  void disposingSetupCancelsItsWorkerSessionAndPendingSwitch() throws Exception {
    HeadlessRefreshDialog dialog = unconstructedDialog();
    var session = new KataGoAutoSetupHelper.DownloadSession();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread worker =
        new Thread(
            () -> {
              started.countDown();
              try {
                release.await();
              } catch (InterruptedException expected) {
                interrupted.countDown();
              }
            });
    var timer = new javax.swing.Timer(60000, event -> {});
    set(dialog, "activeDownloadSession", session);
    set(dialog, "activeWorkerThread", worker);
    set(dialog, "pendingWeightSwitchTimer", timer);
    set(
        dialog,
        "weightSwitchDisplayState",
        KataGoAutoSetupDialog.WeightSwitchDisplayState.active(null).begin(null));
    Method cancel = KataGoAutoSetupDialog.class.getDeclaredMethod("cancelOwnedSetupTasks");
    cancel.setAccessible(true);
    worker.start();
    assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
    try {
      SwingUtilities.invokeAndWait(
          () -> {
            timer.start();
            try {
              cancel.invoke(dialog);
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
            assertTrue(session.isCancelled());
            assertFalse(timer.isRunning());
            try {
              assertEquals(1L, get(dialog, "engineValidationRequestId"));
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          });
      assertTrue(interrupted.await(5, java.util.concurrent.TimeUnit.SECONDS));
    } finally {
      release.countDown();
      worker.join(5000);
    }
  }

  @Test
  void reopeningDuringADownloadLeavesTheDownloadAlone() throws Exception {
    HeadlessRefreshDialog dialog = unconstructedDialog();
    set(dialog, "selectedBenchmarkEntryId", "");
    set(dialog, "activeDownloadSession", new KataGoAutoSetupHelper.DownloadSession());
    set(dialog, "controlsBusy", true);
    set(dialog, "stateRefreshRequestId", 7L);

    // The toolbar and 更新官方权重 call refreshState on a dialog that is already open.
    SwingUtilities.invokeAndWait(dialog::refreshState);

    assertEquals(7L, get(dialog, "stateRefreshRequestId"), "no refresh replaced the download");
    assertEquals(null, get(dialog, "stateRefreshWorker"));
    assertEquals(true, get(dialog, "controlsBusy"), "a running download must remain busy");
  }

  @Test
  void reopeningAfterCloseDroppedDownloadCompletionResetsBusyState() throws Exception {
    HeadlessRefreshDialog dialog = unconstructedDialog();
    initializeRefreshControls(dialog);
    var session = new KataGoAutoSetupHelper.DownloadSession();
    Thread worker = new Thread(() -> {});
    set(dialog, "activeDownloadSession", session);
    set(dialog, "activeWorkerThread", worker);
    set(dialog, "controlsBusy", true);
    set(dialog, "stateRefreshRequestId", 7L);
    Method close = KataGoAutoSetupDialog.class.getDeclaredMethod("closeOrCancelActiveTask");
    Method finished =
        KataGoAutoSetupDialog.class.getDeclaredMethod(
            "clearActiveDownload", KataGoAutoSetupHelper.DownloadSession.class, Thread.class);
    Method dispose = KataGoAutoSetupDialog.class.getDeclaredMethod("cancelOwnedSetupTasks");
    close.setAccessible(true);
    finished.setAccessible(true);
    dispose.setAccessible(true);

    SwingUtilities.invokeAndWait(
        () -> {
          try {
            close.invoke(dialog);
            assertTrue(session.isCancelled());
            assertEquals(8L, get(dialog, "stateRefreshRequestId"));
            // The download already completed; its catalog scan answers after close. The success
            // callback is dropped by requestId, so only the worker's finally cleanup is delivered.
            finished.invoke(dialog, session, worker);
            assertEquals(false, get(dialog, "controlsBusy"), "completion owns a fresh refresh now");
            assertEquals(9L, get(dialog, "stateRefreshRequestId"));
            assertTrue(((JPanel) get(dialog, "progressPanel")).isVisible());
            assertFalse(((JFontButton) get(dialog, "btnRefresh")).isEnabled());
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          } finally {
            try {
              dispose.invoke(dialog); // Cancel inspection before it can publish into this fixture.
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          }
        });
    SwingUtilities.invokeAndWait(() -> {});
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void reopeningBeforeLateTaskCompletionStartsAFreshRefresh(boolean download) throws Exception {
    HeadlessRefreshDialog dialog = unconstructedDialog();
    initializeRefreshControls(dialog);
    var session = download ? new KataGoAutoSetupHelper.DownloadSession() : null;
    Thread worker = new Thread(() -> {});
    set(dialog, "activeDownloadSession", session);
    set(dialog, "activeWorkerThread", worker);
    set(dialog, "controlsBusy", true);
    set(dialog, "stateRefreshRequestId", 7L);
    Method close = KataGoAutoSetupDialog.class.getDeclaredMethod("closeOrCancelActiveTask");
    Method finished =
        KataGoAutoSetupDialog.class.getDeclaredMethod(
            "clearActiveDownload", KataGoAutoSetupHelper.DownloadSession.class, Thread.class);
    Method dispose = KataGoAutoSetupDialog.class.getDeclaredMethod("cancelOwnedSetupTasks");
    close.setAccessible(true);
    finished.setAccessible(true);
    dispose.setAccessible(true);

    SwingUtilities.invokeAndWait(
        () -> {
          try {
            close.invoke(dialog);
            dialog.refreshState(); // Reopen while a download or local import still owns its worker.
            assertEquals(8L, get(dialog, "stateRefreshRequestId"));
            assertEquals(true, get(dialog, "controlsBusy"));
            // The old success publication is now stale. Its finally cleanup must refresh the
            // reopened view without accepting the old snapshot or leaving all controls disabled.
            finished.invoke(dialog, session, worker);
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            assertEquals(
                false, get(dialog, "controlsBusy"), "finished work cannot leave stale busy state");
            assertEquals(
                9L, get(dialog, "stateRefreshRequestId"), "a new snapshot owns the reopened view");
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          } finally {
            try {
              dispose.invoke(dialog);
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          }
        });
    SwingUtilities.invokeAndWait(() -> {});
  }

  @ParameterizedTest
  @CsvSource({"true,false", "false,false", "true,true", "false,true"})
  void localImportWorkerAlwaysFinishesAfterCloseAndEarlyReopen(boolean humanSl, boolean fail)
      throws Exception {
    HeadlessRefreshDialog dialog = unconstructedDialog();
    initializeRefreshControls(dialog);
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Method close = KataGoAutoSetupDialog.class.getDeclaredMethod("closeOrCancelActiveTask");
    Method dispose = KataGoAutoSetupDialog.class.getDeclaredMethod("cancelOwnedSetupTasks");
    close.setAccessible(true);
    dispose.setAccessible(true);
    SwingUtilities.invokeAndWait(
        () ->
            dialog.startWeightImport(
                () -> {
                  assertFalse(SwingUtilities.isEventDispatchThread());
                  started.countDown();
                  assertTrue(release.await(5, TimeUnit.SECONDS));
                  if (fail) throw new IOException("late import failure");
                  return new SetupWeightImport(root.resolve("must-not-publish.bin.gz"), null);
                },
                humanSl));
    Thread worker = (Thread) get(dialog, "activeWorkerThread");
    assertTrue(started.await(5, TimeUnit.SECONDS));
    try {
      SwingUtilities.invokeAndWait(
          () -> {
            try {
              close.invoke(dialog);
              dialog.refreshState();
              assertSame(worker, get(dialog, "activeWorkerThread"));
              assertEquals(true, get(dialog, "controlsBusy"));
              assertEquals(2L, get(dialog, "stateRefreshRequestId"));
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          });
    } finally {
      release.countDown();
    }
    worker.join(5000L);
    assertFalse(worker.isAlive());
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            assertEquals(null, get(dialog, "activeWorkerThread"));
            assertEquals(false, get(dialog, "controlsBusy"));
            assertEquals(3L, get(dialog, "stateRefreshRequestId"));
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          } finally {
            try {
              dispose.invoke(dialog);
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          }
        });
    SwingUtilities.invokeAndWait(() -> {});
  }

  @Test
  void lateCleanupCannotUnlockANewerWorkerOrPendingEngineSwitch() throws Exception {
    HeadlessRefreshDialog dialog = unconstructedDialog();
    initializeRefreshControls(dialog);
    Thread current = new Thread(() -> {});
    set(dialog, "activeWorkerThread", current);
    set(dialog, "controlsBusy", true);
    set(dialog, "stateRefreshRequestId", 7L);
    Method finished =
        KataGoAutoSetupDialog.class.getDeclaredMethod(
            "clearActiveDownload", KataGoAutoSetupHelper.DownloadSession.class, Thread.class);
    finished.setAccessible(true);
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            finished.invoke(dialog, null, new Thread(() -> {}));
            assertSame(current, get(dialog, "activeWorkerThread"));
            assertEquals(true, get(dialog, "controlsBusy"));
            assertEquals(7L, get(dialog, "stateRefreshRequestId"));
            var pending = KataGoAutoSetupDialog.WeightSwitchDisplayState.active(null).begin(null);
            set(dialog, "weightSwitchDisplayState", pending);
            finished.invoke(dialog, null, current);
            assertEquals(null, get(dialog, "activeWorkerThread"));
            assertSame(pending, get(dialog, "weightSwitchDisplayState"));
            assertEquals(true, get(dialog, "controlsBusy"));
            assertEquals(7L, get(dialog, "stateRefreshRequestId"));
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
    SwingUtilities.invokeAndWait(() -> {});
  }

  @Test
  void workerCleanupRunsOnTheEventThreadAndCannotRefreshADisposedView() throws Exception {
    HeadlessRefreshDialog dialog = unconstructedDialog();
    initializeRefreshControls(dialog);
    var session = new KataGoAutoSetupHelper.DownloadSession();
    Thread owner = new Thread(() -> {});
    set(dialog, "activeDownloadSession", session);
    set(dialog, "activeWorkerThread", owner);
    set(dialog, "controlsBusy", true);
    set(dialog, "stateRefreshRequestId", 7L);
    Method finished =
        KataGoAutoSetupDialog.class.getDeclaredMethod(
            "clearActiveDownload", KataGoAutoSetupHelper.DownloadSession.class, Thread.class);
    finished.setAccessible(true);
    SwingUtilities.invokeAndWait(
        () -> {
          Thread cleanup =
              new Thread(
                  () -> {
                    try {
                      finished.invoke(dialog, session, owner);
                    } catch (ReflectiveOperationException failure) {
                      throw new AssertionError(failure);
                    }
                  });
          cleanup.start();
          try {
            cleanup.join(5000L);
            assertFalse(cleanup.isAlive());
            assertSame(session, get(dialog, "activeDownloadSession"));
            assertSame(owner, get(dialog, "activeWorkerThread"));
            set(dialog, "disposed", true); // The queued cleanup must not restart this closed owner.
          } catch (InterruptedException | ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            assertEquals(null, get(dialog, "activeDownloadSession"));
            assertEquals(null, get(dialog, "activeWorkerThread"));
            assertEquals(null, get(dialog, "stateRefreshWorker"));
            assertEquals(7L, get(dialog, "stateRefreshRequestId"));
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void onlyTheAnswerToTheLastWeightListRequestIsShown(boolean lastAnswersFirst) throws Exception {
    try (WeightListServer server = new WeightListServer()) {
      HeadlessRefreshDialog dialog = weightListDialog();
      Thread first = requestWeightList(dialog, server);
      Thread last = requestWeightList(dialog, server);

      if (lastAnswersFirst) {
        server.answer(2, last);
        Object shown = get(dialog, "remoteWeightInfos");
        assertFalse(((List<?>) shown).isEmpty(), "the last request answered");
        server.answer(1, first);
        assertSame(shown, get(dialog, "remoteWeightInfos"), "an earlier request replaced the list");
      } else {
        server.answer(1, first);
        assertEquals(List.of(), get(dialog, "remoteWeightInfos"), "the last one has not answered");
        assertMissingWeightsText(dialog, "AutoSetup.loadingRemote");
        server.answer(2, last);
        assertFalse(((List<?>) get(dialog, "remoteWeightInfos")).isEmpty());
      }
    }
  }

  @Test
  void weightListSaysItFailedOnlyAfterAnAnswer() throws Exception {
    HeadlessRefreshDialog dialog = weightListDialog();
    Method rebuild =
        KataGoAutoSetupDialog.class.getDeclaredMethod("rebuildWeightCatalog", String.class);
    Method recommendations =
        KataGoAutoSetupDialog.class.getDeclaredMethod("renderWeightRecommendations");
    // The window draws its lists once before it sends the first request.
    onEventThread(rebuild, dialog, (Object) null);
    onEventThread(recommendations, dialog);
    assertMissingWeightsText(dialog, "AutoSetup.loadingRemote");

    set(dialog, "remoteWeightsAnswered", true);
    onEventThread(rebuild, dialog, (Object) null);
    onEventThread(recommendations, dialog);
    assertMissingWeightsText(dialog, "AutoSetup.remoteUnavailable");

    try (WeightListServer server = new WeightListServer()) {
      Thread request = requestWeightList(dialog, server);
      assertMissingWeightsText(dialog, "AutoSetup.loadingRemote");
      onEventThread(rebuild, dialog, (Object) null); // As a change of the tab does.
      assertMissingWeightsText(dialog, "AutoSetup.loadingRemote");

      server.answer(1, request);
      assertFalse(((List<?>) get(dialog, "remoteWeightInfos")).isEmpty());
    }
  }

  /**
   * The answer moves a downloaded official weight, here "listed", out of the custom weights. The
   * window follows a weight the user picked. A row it selected itself gives way to a new default.
   */
  @ParameterizedTest
  @CsvSource({
    "mine-a, mine-b, mine-a, mine-b, true",
    "mine-a, listed, mine-a, listed, false",
    "listed, mine-b, listed, mine-b, true",
    "listed,       , listed, mine-a, true",
    "mine-a,       , mine-b, mine-b, true"
  })
  @SuppressWarnings("unchecked")
  void answerKeepsOnlyACustomWeightTheUserPicked(
      String current, String picked, String refreshed, String expected, boolean customTab)
      throws Exception {
    for (String mine : List.of("mine-a", "mine-b")) {
      writeHeader(root.resolve(mine + ".bin"), mine);
    }
    writeHeader(root.resolve("listed.bin"), KataGoAutoSetupHelper.DEFAULT_TRANSFORMER_MODEL);
    HeadlessRefreshDialog dialog = weightListDialog();
    SetupSnapshot found = snapshot(root.resolve("mine-b.bin"));
    for (String name : List.of("mine-a", "listed", current)) {
      found = found.withActiveWeight(root.resolve(name + ".bin"));
    }
    found = found.scanWeightCatalog();
    set(dialog, "snapshot", found);
    var custom = (JToggleButton) get(dialog, "btnCustomWeightTab");
    openCustomTab(dialog);
    if (picked != null) {
      var list = (KataGoAutoSetupDialog.ExactHitList<Object>) get(dialog, "weightCatalogList");
      int row = found.weightCandidates.indexOf(root.resolve(picked + ".bin"));
      SwingUtilities.invokeAndWait(() -> list.setSelectedIndex(row));
    }
    String before = picked == null ? current : picked;

    try (WeightListServer server = new WeightListServer()) {
      Thread request = requestWeightList(dialog, server);
      assertEquals(root.resolve(before + ".bin"), selectedWeight(dialog), "before the answer");
      set(dialog, "snapshot", found.withActiveWeight(root.resolve(refreshed + ".bin")));
      onEventThread(KataGoAutoSetupDialog.class.getDeclaredMethod("renderLocalWeights"), dialog);
      server.answer(1, request);
    }

    assertFalse(((List<?>) get(dialog, "remoteWeightInfos")).isEmpty());
    assertEquals(root.resolve(expected + ".bin"), selectedWeight(dialog));
    assertEquals(customTab, custom.isSelected(), "the tab that is open");
  }

  /** The first row, selected by the window itself, is a pick once the user comes back to it. */
  @ParameterizedTest
  @CsvSource({"mine-a, mine-b", "listed, listed"})
  @SuppressWarnings("unchecked")
  void answerKeepsTheFirstRowTheUserCameBackTo(String current, String refreshed) throws Exception {
    for (String mine : List.of("mine-a", "mine-b", "mine-c")) {
      writeHeader(root.resolve(mine + ".bin"), mine);
    }
    writeHeader(root.resolve("listed.bin"), KataGoAutoSetupHelper.DEFAULT_TRANSFORMER_MODEL);
    HeadlessRefreshDialog dialog = weightListDialog();
    SetupSnapshot found = snapshot(root.resolve("mine-b.bin"));
    for (String name : List.of("mine-a", "listed", current)) {
      found = found.withActiveWeight(root.resolve(name + ".bin"));
    }
    set(dialog, "snapshot", found.scanWeightCatalog());
    var list = (KataGoAutoSetupDialog.ExactHitList<Object>) get(dialog, "weightCatalogList");

    try (WeightListServer server = new WeightListServer()) {
      server.answer(1, requestWeightList(dialog, server));
      openCustomTab(dialog);
      assertEquals(root.resolve("mine-a.bin"), selectedWeight(dialog), "selected by the window");
      SwingUtilities.invokeAndWait(() -> list.setSelectedIndex(1));
      assertEquals(root.resolve("mine-b.bin"), selectedWeight(dialog));
      SwingUtilities.invokeAndWait(() -> list.setSelectedIndex(0));

      // The weight in use changed, or a new file became the first row.
      SetupSnapshot later =
          found
              .withActiveWeight(root.resolve("mine-c.bin"))
              .withActiveWeight(root.resolve(refreshed + ".bin"))
              .scanWeightCatalog();
      set(dialog, "snapshot", later);
      onEventThread(KataGoAutoSetupDialog.class.getDeclaredMethod("renderLocalWeights"), dialog);
      server.answer(2, requestWeightList(dialog, server));
    }

    assertEquals(root.resolve("mine-a.bin"), selectedWeight(dialog));
    assertTrue(((JToggleButton) get(dialog, "btnCustomWeightTab")).isSelected());
  }

  /** However the user takes the row that the window had selected, it is a pick from then on. */
  @ParameterizedTest
  @CsvSource({
    "keys, mine-a, true", "home, mine-a, true", "import, mine-a, true",
    "keys, listed, false", "home, listed, false", "import, listed, false"
  })
  @SuppressWarnings("unchecked")
  void answerKeepsTheWindowsOwnRowOnceTheUserTakesIt(String how, String taken, boolean customTab)
      throws Exception {
    writeHeader(root.resolve("mine-a.bin"), "mine-a");
    writeHeader(root.resolve("mine-b.bin"), "mine-b");
    writeHeader(root.resolve("listed.bin"), KataGoAutoSetupHelper.DEFAULT_TRANSFORMER_MODEL);
    Path file = root.resolve(taken + ".bin");
    HeadlessRefreshDialog dialog = weightListDialog();
    SetupSnapshot found =
        snapshot(root.resolve("mine-b.bin")).withActiveWeight(file).scanWeightCatalog();
    var list = (KataGoAutoSetupDialog.ExactHitList<Object>) get(dialog, "weightCatalogList");
    if (how.equals("import")) {
      CountDownLatch started = new CountDownLatch(1);
      SwingUtilities.invokeAndWait(
          () ->
              dialog.startWeightImport(
                  () -> {
                    started.await();
                    return new SetupWeightImport(file, found);
                  },
                  false));
      Thread worker = (Thread) get(dialog, "activeWorkerThread");
      started.countDown();
      worker.join(5000L);
      SwingUtilities.invokeAndWait(() -> {});
    } else {
      set(dialog, "snapshot", found);
      openCustomTab(dialog);
    }
    assertEquals(file, selectedWeight(dialog));
    if (how.equals("keys")) {
      press(list, "ctrl SPACE");
      assertEquals(null, selectedWeight(dialog), "the row was released");
      press(list, "SPACE");
    } else if (how.equals("home")) {
      press(list, "HOME");
    }
    assertEquals(file, selectedWeight(dialog), "before the answer");

    try (WeightListServer server = new WeightListServer()) {
      Thread request = requestWeightList(dialog, server);
      set(dialog, "snapshot", found.withActiveWeight(root.resolve("mine-b.bin")));
      onEventThread(KataGoAutoSetupDialog.class.getDeclaredMethod("renderLocalWeights"), dialog);
      server.answer(1, request);
    }

    assertEquals(file, selectedWeight(dialog));
    assertEquals(
        customTab, ((JToggleButton) get(dialog, "btnCustomWeightTab")).isSelected(), "the tab");
  }

  /** Two files can hold the same official model; its row stands for only one of them. */
  @ParameterizedTest
  @ValueSource(strings = {"mine-a", "default"})
  @SuppressWarnings("unchecked")
  void answerKeepsThePickedFileWhenAnotherHoldsTheSameModel(String current) throws Exception {
    writeHeader(root.resolve("mine-a.bin"), "mine-a");
    for (String name : List.of("default", "picked")) {
      writeHeader(root.resolve(name + ".bin"), KataGoAutoSetupHelper.DEFAULT_TRANSFORMER_MODEL);
    }
    Path picked = root.resolve("picked.bin");
    HeadlessRefreshDialog dialog = weightListDialog();
    SetupSnapshot found = snapshot(picked);
    for (String name : List.of("default", current)) {
      found = found.withActiveWeight(root.resolve(name + ".bin"));
    }
    found = found.scanWeightCatalog();
    set(dialog, "snapshot", found);
    openCustomTab(dialog);
    var list = (KataGoAutoSetupDialog.ExactHitList<Object>) get(dialog, "weightCatalogList");
    int row = found.weightCandidates.indexOf(picked);
    SwingUtilities.invokeAndWait(() -> list.setSelectedIndex(row));

    try (WeightListServer server = new WeightListServer()) {
      server.answer(1, requestWeightList(dialog, server));
    }
    var custom = (JToggleButton) get(dialog, "btnCustomWeightTab");
    assertEquals(picked, selectedWeight(dialog));
    assertTrue(custom.isSelected(), "the official row stands for the other file");

    // The row follows the weight in use, and the selection follows the picked file.
    Method render = KataGoAutoSetupDialog.class.getDeclaredMethod("renderLocalWeights");
    for (String next : List.of("picked", "default")) {
      set(dialog, "snapshot", found.withActiveWeight(root.resolve(next + ".bin")));
      onEventThread(render, dialog);
      assertEquals(picked, selectedWeight(dialog), next + " is in use");
      assertEquals(next.equals("default"), custom.isSelected(), next + " is in use");
    }
  }

  /** Before the scan has read the model names, no tab can be ruled out for a file. */
  @Test
  void selectingAFileWaitsForTheScanToChooseItsTab() throws Exception {
    writeHeader(root.resolve("mine-a.bin"), "mine-a");
    Path listed = root.resolve("listed.bin");
    writeHeader(listed, KataGoAutoSetupHelper.DEFAULT_TRANSFORMER_MODEL);
    HeadlessRefreshDialog dialog = weightListDialog();
    SetupSnapshot found = snapshot(listed).withActiveWeight(root.resolve("mine-a.bin"));
    set(dialog, "snapshot", found.scanWeightCatalog());
    try (WeightListServer server = new WeightListServer()) {
      server.answer(1, requestWeightList(dialog, server));
    }
    var official = (JToggleButton) get(dialog, "btnOfficialWeightTab");
    official.setSelected(true);
    set(dialog, "snapshot", found);

    onEventThread(
        KataGoAutoSetupDialog.class.getDeclaredMethod("selectLocalWeight", Path.class),
        dialog,
        listed);
    assertTrue(official.isSelected(), "before the scan");

    set(dialog, "snapshot", found.scanWeightCatalog());
    onEventThread(KataGoAutoSetupDialog.class.getDeclaredMethod("renderLocalWeights"), dialog);
    assertTrue(official.isSelected(), "after the scan");
    assertEquals(listed, selectedWeight(dialog));
  }

  /** The message of a failed switch asks the user to press "Use this weight" again. */
  @ParameterizedTest
  @CsvSource({"mine-b, true", "listed, false"})
  void failedWeightSwitchKeepsThePickedWeight(String name, boolean customTab) throws Exception {
    String workingDirectory = System.getProperty("user.dir");
    try (WeightListServer server = new WeightListServer()) {
      Path picked = installWeights().resolve(name + ".bin.gz");
      HeadlessRefreshDialog dialog = installedWeightDialog();
      server.answer(1, requestWeightList(dialog, server));
      onEventThread(
          KataGoAutoSetupDialog.class.getDeclaredMethod("selectLocalWeight", Path.class),
          dialog,
          picked);

      var current = (SetupSnapshot) get(dialog, "snapshot");
      applySetup(dialog, current.withActiveWeight(picked), true, "failed");
      server.answer(2, requestWeightList(dialog, server));
      assertEquals(picked, selectedWeight(dialog));
      assertEquals(
          customTab, ((JToggleButton) get(dialog, "btnCustomWeightTab")).isSelected(), "the tab");
    } finally {
      System.setProperty("user.dir", workingDirectory);
    }
  }

  /** Switching the backend, for example, applies the weight in use again, not the picked one. */
  @ParameterizedTest
  @CsvSource({"mine-b, failed", "mine-b,", ", failed"})
  void otherSetupsLeaveThePickAlone(String name, String warning) throws Exception {
    String workingDirectory = System.getProperty("user.dir");
    try (WeightListServer server = new WeightListServer()) {
      Path weights = installWeights();
      Path picked = name == null ? null : weights.resolve(name + ".bin.gz");
      HeadlessRefreshDialog dialog = installedWeightDialog();
      openCustomTab(dialog);
      // An earlier switch did apply a weight.
      applySetup(dialog, (SetupSnapshot) get(dialog, "snapshot"), true, null);
      onEventThread(
          KataGoAutoSetupDialog.class.getDeclaredMethod("selectLocalWeight", Path.class),
          dialog,
          picked);

      applySetup(dialog, (SetupSnapshot) get(dialog, "snapshot"), false, warning);
      assertEquals(picked, get(dialog, "pickedWeight"));
      server.answer(1, requestWeightList(dialog, server));
      assertEquals(
          picked == null ? weights.resolve("default.bin.gz") : picked, selectedWeight(dialog));
    } finally {
      System.setProperty("user.dir", workingDirectory);
    }
  }

  /** An official model without a file is a pick as well, however the next list spells its name. */
  @ParameterizedTest
  @CsvSource({"'', false", "failed, false", "'', true"})
  void otherSetupsLeaveAModelWithoutAFileAlone(String warning, boolean respelled)
      throws Exception {
    String workingDirectory = System.getProperty("user.dir");
    try (WeightListServer server = new WeightListServer()) {
      installWeights();
      HeadlessRefreshDialog dialog = installedWeightDialog();
      server.answer(1, requestWeightList(dialog, server));
      var list = (JList<?>) get(dialog, "weightCatalogList");
      int row = list.getModel().getSize() - 1;
      if (respelled) {
        var model = ((List<?>) get(dialog, "remoteWeightInfos")).get(row);
        Field name = RemoteWeightInfo.class.getDeclaredField("modelName");
        name.setAccessible(true);
        name.set(model, ((String) name.get(model)).toUpperCase(Locale.ROOT));
      }
      SwingUtilities.invokeAndWait(() -> list.setSelectedIndex(row));
      assertNull(selectedWeight(dialog), "the model has no file");

      SetupSnapshot current = (SetupSnapshot) get(dialog, "snapshot");
      applySetup(dialog, current, false, warning.isEmpty() ? null : warning);
      assertTrue(((JToggleButton) get(dialog, "btnOfficialWeightTab")).isSelected());
      assertEquals(row, list.getSelectedIndex());
      server.answer(2, requestWeightList(dialog, server));
      assertEquals(row, list.getSelectedIndex());
      applySetup(dialog, (SetupSnapshot) get(dialog, "snapshot"), false, null);
      assertEquals(row, list.getSelectedIndex());

      // Leaving the tab gives the choice back to the window.
      openCustomTab(dialog);
      applySetup(dialog, (SetupSnapshot) get(dialog, "snapshot"), false, null);
      assertEquals(current.activeWeightPath, selectedWeight(dialog));
    } finally {
      System.setProperty("user.dir", workingDirectory);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void appliedSetupLeavesTheChoiceToTheWindow(boolean applyingWeight) throws Exception {
    String workingDirectory = System.getProperty("user.dir");
    try (WeightListServer server = new WeightListServer()) {
      Path weights = installWeights();
      HeadlessRefreshDialog dialog = installedWeightDialog();
      openCustomTab(dialog);
      applySetup(dialog, (SetupSnapshot) get(dialog, "snapshot"), applyingWeight, null);
      assertEquals(weights.resolve("default.bin.gz"), selectedWeight(dialog));

      // The main window switches to an engine with another weight.
      Path next = weights.resolve("mine-b.bin.gz");
      SetupSnapshot switched = ((SetupSnapshot) get(dialog, "snapshot")).withActiveWeight(next);
      set(dialog, "snapshot", switched);
      set(dialog, "weightSwitchDisplayState", WeightSwitchDisplayState.active(switched));
      server.answer(1, requestWeightList(dialog, server));
      assertEquals(next, selectedWeight(dialog));
    } finally {
      System.setProperty("user.dir", workingDirectory);
    }
  }

  /** Makes a portable app folder the working directory; default.bin.gz is the weight in use. */
  private Path installWeights() throws Exception {
    Path app = Files.createDirectory(root.resolve("app")).toRealPath();
    Files.writeString(app.resolve(".lizzie-portable"), "");
    Path weights = Files.createDirectory(app.resolve("weights"));
    for (String[] weight :
        new String[][] {
          {"default", "mine-a"},
          {"mine-b", "mine-b"},
          {"listed", KataGoAutoSetupHelper.DEFAULT_TRANSFORMER_MODEL}
        }) {
      try (var out =
          new GZIPOutputStream(Files.newOutputStream(weights.resolve(weight[0] + ".bin.gz")))) {
        out.write((weight[1] + "\n15\n22\n19\n" + "0 ".repeat(9000)).getBytes("US-ASCII"));
      }
    }
    System.setProperty("user.dir", app.toString());
    return weights;
  }

  private static HeadlessRefreshDialog installedWeightDialog() throws Exception {
    HeadlessRefreshDialog dialog = weightListDialog();
    SetupSnapshot found = KataGoAutoSetupHelper.inspectLocalSetup().scanWeightCatalog();
    set(dialog, "snapshot", found);
    set(dialog, "weightSwitchDisplayState", WeightSwitchDisplayState.active(found));
    set(dialog, "engineValidationResult", validation("1.17.0"));
    onEventThread(KataGoAutoSetupDialog.class.getDeclaredMethod("renderSnapshot"), dialog);
    return dialog;
  }

  /** The window's own steps around an engine switch, up to the scan that follows them. */
  private static void applySetup(
      HeadlessRefreshDialog dialog, SetupSnapshot target, boolean applyingWeight, String warning)
      throws Exception {
    var result =
        SetupResult.class.getDeclaredConstructor(
            SetupSnapshot.class, EngineData.class, int.class, String.class, boolean.class);
    result.setAccessible(true);
    onEventThread(
        KataGoAutoSetupDialog.class.getDeclaredMethod(
            "beginWeightSwitchDisplay", SetupSnapshot.class, boolean.class),
        dialog,
        target,
        applyingWeight);
    onEventThread(
        KataGoAutoSetupDialog.class.getDeclaredMethod(
            "finishSetupApplied",
            SetupResult.class,
            String.class,
            String.class,
            boolean.class,
            boolean.class,
            long.class),
        dialog,
        result.newInstance(target, new EngineData(), 0, "engine", false),
        "done",
        warning,
        false,
        false,
        ((WeightSwitchDisplayState) get(dialog, "weightSwitchDisplayState")).token());
    boolean[] scanned = new boolean[1];
    for (int i = 0; i < 500 && !scanned[0]; i++) {
      Thread.sleep(20);
      SwingUtilities.invokeAndWait(
          () -> {
            try {
              scanned[0] =
                  ((SetupSnapshot) get(dialog, "snapshot")).weightCatalog != null
                      && get(dialog, "catalogRefreshWorker") == null;
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          });
    }
    assertTrue(scanned[0], "the scan after the switch");
  }

  /**
   * The answer moves the pressed file to the official tab, where the pointer is then on a weight
   * that is not downloaded. The click still belongs to the file that was pressed.
   */
  @Test
  @SuppressWarnings("unchecked")
  void answerDuringAClickStartsNoOtherDownload() throws Exception {
    String workingDirectory = System.getProperty("user.dir");
    HeadlessRefreshDialog dialog = dialogWithListedSecond();
    Path listed = root.resolve("listed.bin");
    try (WeightListServer server = new WeightListServer()) {
      installWeights(); // The folder that a download goes to.
      mouse(dialog, MouseEvent.MOUSE_PRESSED, 1, false);
      server.answer(1, requestWeightList(dialog, server));
      var models = (List<RemoteWeightInfo>) get(dialog, "remoteWeightInfos");
      server.offerDownloads(models);
      mouse(dialog, MouseEvent.MOUSE_RELEASED, 1, false);
      mouse(dialog, MouseEvent.MOUSE_CLICKED, 1, false);
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(listed, selectedWeight(dialog));
      assertTrue(((JToggleButton) get(dialog, "btnOfficialWeightTab")).isSelected());
      assertNull(get(dialog, "activeDownloadSession"), "no download starts");

      // A whole click on the same place is one for the weight that is there now.
      for (int event :
          new int[] {
            MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED
          }) {
        mouse(dialog, event, 1, false);
      }
      var download = (DownloadSession) get(dialog, "activeDownloadSession");
      var worker = (Thread) get(dialog, "activeWorkerThread");
      assertNotNull(download, "the click starts the download");
      assertTrue(server.downloading.tryAcquire(30, TimeUnit.SECONDS), "the download connects");
      download.cancel();
      worker.join(30_000);
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(List.of("/weights/" + models.get(1).modelName + ".bin.gz"), server.downloads);
    } finally {
      System.setProperty("user.dir", workingDirectory);
    }
  }

  /** The release that ends a deselection is no choice of the row that the window selects. */
  @Test
  void answerWhileTheUserDeselectsIsNoPick() throws Exception {
    HeadlessRefreshDialog dialog = dialogWithListedSecond();
    var found = (SetupSnapshot) get(dialog, "snapshot");
    try (WeightListServer server = new WeightListServer()) {
      mouse(dialog, MouseEvent.MOUSE_PRESSED, 0, true);
      assertNull(selectedWeight(dialog));
      server.answer(1, requestWeightList(dialog, server));
      mouse(dialog, MouseEvent.MOUSE_RELEASED, 0, true);
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(root.resolve("mine-a.bin"), selectedWeight(dialog));

      set(dialog, "snapshot", found.withActiveWeight(root.resolve("mine-b.bin")));
      server.answer(2, requestWeightList(dialog, server));
      assertEquals(root.resolve("mine-b.bin"), selectedWeight(dialog));
    }
  }

  /** Another window can take the release. The list must not wait for it for ever. */
  @ParameterizedTest
  @ValueSource(strings = {"focus lost", "mouse moved", "tab changed"})
  void answerIsShownWhenTheReleaseIsLost(String next) throws Exception {
    HeadlessRefreshDialog dialog = dialogWithListedSecond();
    var list = (JList<?>) get(dialog, "weightCatalogList");
    try (WeightListServer server = new WeightListServer()) {
      mouse(dialog, MouseEvent.MOUSE_PRESSED, 1, false);
      server.answer(1, requestWeightList(dialog, server));
      assertTrue(
          ((JToggleButton) get(dialog, "btnCustomWeightTab")).isSelected(),
          "the rows stay while the button is down");
      if (next.equals("focus lost")) {
        SwingUtilities.invokeAndWait(
            () -> {
              for (FocusListener listener : list.getFocusListeners()) {
                listener.focusLost(new FocusEvent(list, FocusEvent.FOCUS_LOST));
              }
            });
      } else if (next.equals("mouse moved")) {
        mouse(dialog, MouseEvent.MOUSE_MOVED, 0, false);
      } else {
        Class<?> mode = KataGoAutoSetupDialog.class.getDeclaredField("weightCatalogMode").getType();
        onEventThread(
            KataGoAutoSetupDialog.class.getDeclaredMethod("switchWeightCatalogMode", mode),
            dialog,
            mode.getEnumConstants()[0]);
      }
      assertTrue(((JToggleButton) get(dialog, "btnOfficialWeightTab")).isSelected());
      Method key = list.getModel().getElementAt(0).getClass().getDeclaredMethod("stableKey");
      key.setAccessible(true);
      for (int row = 0; row < list.getModel().getSize(); row++) {
        String shown = (String) key.invoke(list.getModel().getElementAt(row));
        assertTrue(shown.startsWith("official:"), shown);
      }
      assertEquals(root.resolve("listed.bin"), selectedWeight(dialog));
    }
  }

  /** The custom tab before the answer: mine-a, which is in use, then listed and mine-b. */
  private HeadlessRefreshDialog dialogWithListedSecond() throws Exception {
    writeHeader(root.resolve("mine-a.bin"), "mine-a");
    writeHeader(root.resolve("mine-b.bin"), "mine-b");
    writeHeader(root.resolve("listed.bin"), KataGoAutoSetupHelper.DEFAULT_TRANSFORMER_MODEL);
    HeadlessRefreshDialog dialog = weightListDialog();
    SetupSnapshot found = snapshot(root.resolve("mine-b.bin"));
    for (String name : List.of("listed", "mine-a")) {
      found = found.withActiveWeight(root.resolve(name + ".bin"));
    }
    found = found.scanWeightCatalog();
    assertEquals(1, found.weightCandidates.indexOf(root.resolve("listed.bin")));
    set(dialog, "snapshot", found);
    openCustomTab(dialog);
    return dialog;
  }

  /**
   * The left button on the download column of a row. Swing's own mouse handling of a list needs a
   * display, so without one this does what it does to the selection.
   */
  private static void mouse(HeadlessRefreshDialog dialog, int id, int row, boolean toggle)
      throws Exception {
    var list = (JList<?>) get(dialog, "weightCatalogList");
    SwingUtilities.invokeAndWait(
        () -> {
          list.setSize(700, 400);
          Rectangle cell = list.getCellBounds(row, row);
          boolean display = !GraphicsEnvironment.isHeadless();
          int modifiers = id == MouseEvent.MOUSE_PRESSED ? InputEvent.BUTTON1_DOWN_MASK : 0;
          if (toggle && display) {
            modifiers |= list.getToolkit().getMenuShortcutKeyMaskEx();
          }
          int button = id == MouseEvent.MOUSE_MOVED ? MouseEvent.NOBUTTON : MouseEvent.BUTTON1;
          var event =
              new MouseEvent(
                  list, id, 0, modifiers, 660, cell.y + cell.height / 2, 1, false, button);
          assertTrue(KataGoAutoSetupDialog.isWeightCatalogDownloadHit(660, list.getWidth()));
          if (display) {
            list.dispatchEvent(event);
            return;
          }
          if (id == MouseEvent.MOUSE_PRESSED) {
            list.setValueIsAdjusting(true);
            if (toggle) {
              list.removeSelectionInterval(row, row);
            } else {
              list.setSelectedIndex(row);
            }
          } else if (id == MouseEvent.MOUSE_RELEASED) {
            list.setValueIsAdjusting(false);
          }
          for (MouseListener listener : list.getMouseListeners()) {
            if (!listener.getClass().getName().startsWith("javax.swing.")) {
              switch (id) {
                case MouseEvent.MOUSE_PRESSED -> listener.mousePressed(event);
                case MouseEvent.MOUSE_RELEASED -> listener.mouseReleased(event);
                case MouseEvent.MOUSE_CLICKED -> listener.mouseClicked(event);
                default -> ((MouseAdapter) listener).mouseMoved(event);
              }
            }
          }
        });
  }

  /** Runs what the list itself binds to the key. */
  private static void press(JList<?> list, String key) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          Object name =
              list.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(key));
          list.getActionMap()
              .get(name)
              .actionPerformed(new ActionEvent(list, ActionEvent.ACTION_PERFORMED, key));
        });
  }

  private static void openCustomTab(HeadlessRefreshDialog dialog) throws Exception {
    Class<?> mode = KataGoAutoSetupDialog.class.getDeclaredField("weightCatalogMode").getType();
    Method tab = KataGoAutoSetupDialog.class.getDeclaredMethod("switchWeightCatalogMode", mode);
    onEventThread(tab, dialog, mode.getEnumConstants()[1]);
  }

  private static Object selectedWeight(HeadlessRefreshDialog dialog) throws Exception {
    Method selected = KataGoAutoSetupDialog.class.getDeclaredMethod("getSelectedLocalWeight");
    selected.setAccessible(true);
    return selected.invoke(dialog);
  }

  private static final List<HeadlessRefreshDialog> openDialogs = new ArrayList<>();

  /** What closing the window does. The workers belong to the JVM, and other tests need them. */
  @AfterEach
  void closeDialogs() throws Exception {
    for (HeadlessRefreshDialog dialog : openDialogs) {
      onEventThread(KataGoAutoSetupDialog.class.getDeclaredMethod("cancelOwnedSetupTasks"), dialog);
    }
    openDialogs.clear();
  }

  @SuppressWarnings("unchecked")
  private static HeadlessRefreshDialog weightListDialog() throws Exception {
    HeadlessRefreshDialog dialog = unconstructedDialog();
    openDialogs.add(dialog);
    initializeRefreshControls(dialog);
    set(dialog, "remoteWeightInfos", List.of());
    set(dialog, "lblWeightCatalogEmpty", new JFontLabel());
    set(dialog, "weightCatalogContentCards", new JPanel(new CardLayout()));
    set(dialog, "weightCatalogActionCards", new JPanel(new CardLayout()));
    set(dialog, "selectedWeightActions", new JPanel());
    set(dialog, "weightCatalogScrollPane", new JScrollPane());
    for (String name :
        List.of("lblCurrentWeightStatus", "lblHumanSlStatus", "lblQuickAnalysisModelStatus")) {
      var label = KataGoAutoSetupDialog.class.getDeclaredField(name).getType();
      var constructor = label.getDeclaredConstructor();
      constructor.setAccessible(true);
      set(dialog, name, constructor.newInstance());
    }
    set(
        dialog,
        "benchmarkModelNotice",
        new B11SpeedNoticePanel(Lizzie.resourceBundle, new JFontLabel().getFont()));
    Class<?> benchmark =
        KataGoAutoSetupDialog.class.getDeclaredField("benchmarkDisplayState").getType();
    set(dialog, "benchmarkDisplayState", benchmark.getEnumConstants()[0]);
    set(dialog, "benchmarkTransientStatus", "");
    var model = new DefaultListModel<>();
    set(dialog, "weightCatalogModel", model);
    var list = (KataGoAutoSetupDialog.ExactHitList<Object>) get(dialog, "weightCatalogList");
    SwingUtilities.invokeAndWait(() -> list.setModel(model));
    onEventThread(
        KataGoAutoSetupDialog.class.getDeclaredMethod("configureWeightCatalog"), dialog);
    Class<?> mode = KataGoAutoSetupDialog.class.getDeclaredField("weightCatalogMode").getType();
    set(dialog, "weightCatalogMode", mode.getEnumConstants()[0]);
    return dialog;
  }

  private static void assertMissingWeightsText(HeadlessRefreshDialog dialog, String key)
      throws Exception {
    Method text = KataGoAutoSetupDialog.class.getDeclaredMethod("text", String.class);
    text.setAccessible(true);
    String expected = (String) text.invoke(dialog, key);
    assertEquals(expected, ((JFontLabel) get(dialog, "lblWeightCatalogEmpty")).getText());
    assertEquals(expected, ((JLabel) get(dialog, "lblSelectedWeightName")).getText());
    for (String card :
        List.of("balancedRecommendation", "strongestRecommendation", "lightweightRecommendation")) {
      String name = ((JPanel) get(dialog, card)).getAccessibleContext().getAccessibleName();
      assertTrue(name.endsWith(expected), name);
    }
  }

  /** Sends a request and returns its thread once the server holds the request. */
  private static Thread requestWeightList(HeadlessRefreshDialog dialog, WeightListServer server)
      throws Exception {
    Set<Thread> before = Thread.getAllStackTraces().keySet();
    onEventThread(KataGoAutoSetupDialog.class.getDeclaredMethod("loadRemoteWeightInfo"), dialog);
    assertTrue(server.arrived.tryAcquire(30, TimeUnit.SECONDS), "the request reached the server");
    return Thread.getAllStackTraces().keySet().stream()
        .filter(thread -> "katago-remote-weight-info".equals(thread.getName()))
        .filter(thread -> !before.contains(thread))
        .findFirst()
        .orElseThrow();
  }

  private static void onEventThread(Method method, Object target, Object... arguments)
      throws Exception {
    method.setAccessible(true);
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            method.invoke(target, arguments);
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
  }

  /** Holds each request until the test answers it. The answer has no table: built-in rows show. */
  private static final class WeightListServer implements AutoCloseable {
    private final Semaphore arrived = new Semaphore(0);
    private final List<CountDownLatch> held =
        List.of(new CountDownLatch(1), new CountDownLatch(1));
    private final AtomicInteger requests = new AtomicInteger();
    private final Semaphore downloading = new Semaphore(0);
    private final List<String> downloads = new CopyOnWriteArrayList<>();
    private final CountDownLatch closed = new CountDownLatch(1);
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final HttpServer server;
    private final String previousStrongest = System.getProperty("lizzie.katago.strongest.url");
    private final String previousNetworks = System.getProperty("lizzie.katago.networks.url");

    private WeightListServer() throws IOException {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.setExecutor(workers);
      server.createContext(
          "/",
          exchange -> {
            String path = exchange.getRequestURI().getPath();
            boolean download = path.startsWith("/weights/");
            if (download || path.equals("/networks")) {
              CountDownLatch answer = download ? closed : held.get(requests.getAndIncrement());
              if (download) downloads.add(path);
              (download ? downloading : arrived).release();
              try {
                answer.await();
              } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
              }
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
          });
      server.start();
      String base = "http://127.0.0.1:" + server.getAddress().getPort();
      System.setProperty("lizzie.katago.strongest.url", base + "/strongest");
      System.setProperty("lizzie.katago.networks.url", base + "/networks");
    }

    /** Makes every download come here, where it is held until the test cancels it. */
    private void offerDownloads(List<RemoteWeightInfo> weights) throws Exception {
      Field url = RemoteWeightInfo.class.getDeclaredField("downloadUrl");
      url.setAccessible(true);
      for (RemoteWeightInfo weight : weights) {
        url.set(
            weight,
            "http://127.0.0.1:%d/weights/%s.bin.gz"
                .formatted(server.getAddress().getPort(), weight.modelName));
      }
    }

    /** Answers the {@code number}th request and waits until its thread has published. */
    private void answer(int number, Thread request) throws Exception {
      held.get(number - 1).countDown();
      request.join(30_000);
      assertFalse(request.isAlive(), "the request ended");
      SwingUtilities.invokeAndWait(() -> {});
    }

    @Override
    public void close() {
      held.forEach(CountDownLatch::countDown);
      closed.countDown();
      restoreProperty("lizzie.katago.strongest.url", previousStrongest);
      restoreProperty("lizzie.katago.networks.url", previousNetworks);
      server.stop(0);
      workers.shutdownNow();
    }

    private static void restoreProperty(String name, String previous) {
      if (previous == null) System.clearProperty(name);
      else System.setProperty(name, previous);
    }
  }

  private static void initializeRefreshControls(HeadlessRefreshDialog dialog) throws Exception {
    set(dialog, "selectedBenchmarkEntryId", "");
    set(dialog, "progressBar", new JProgressBar());
    set(dialog, "progressPanel", new JPanel());
    set(dialog, "footerPanel", new JPanel());
    set(dialog, "btnRemoteCompute", new JButton());
    set(dialog, "sectionNav", new KataGoAutoSetupDialog.ExactHitList<>());
    set(dialog, "weightCatalogList", new KataGoAutoSetupDialog.ExactHitList<>());
    set(dialog, "chkUseQuickAnalysisModel", new JCheckBox());
    set(dialog, "chkCudaFusedFfn", new JCheckBox());
    set(dialog, "chkCudaInt8", new JCheckBox());
    set(dialog, "chkCudaInt8GraphsOff", new JCheckBox());
    set(dialog, "btnOfficialWeightTab", new JToggleButton());
    set(dialog, "btnCustomWeightTab", new JToggleButton());
    set(dialog, "cmbExperimentalBackend", new JComboBox<>());
    set(dialog, "measuredTuningDialog", new MeasuredTuningDialog());
    set(dialog, "tensorRtRepairSession", new KataGoRuntimeHelper.TensorRtRepairSession());
    set(dialog, "directedTensorRtBanner", new JPanel());
    for (String name :
        List.of("balancedRecommendation", "strongestRecommendation", "lightweightRecommendation")) {
      Field field = KataGoAutoSetupDialog.class.getDeclaredField(name);
      var constructor = field.getType().getDeclaredConstructors()[0];
      constructor.setAccessible(true);
      set(
          dialog,
          name,
          constructor.newInstance(
              dialog, constructor.getParameterTypes()[1].getEnumConstants()[0]));
    }
  }

  private SetupSnapshot snapshot(Path weight) {
    EngineData entry = new EngineData();
    entry.commands = "katago gtp -model \"" + weight + "\"";
    return KataGoAutoSetupHelper.inspectSavedEngine(entry);
  }

  private static void writeHeader(Path weight, String model) throws Exception {
    Files.writeString(weight, model + "\n15\n22\n19\n");
  }

  private static EngineValidationResult validation(String version) throws Exception {
    var constructor = EngineValidationResult.class.getDeclaredConstructor(EngineValidationStatus.class, String.class);
    constructor.setAccessible(true);
    return constructor.newInstance(EngineValidationStatus.VALID, "KataGo v" + version);
  }

  private static <T extends KataGoAutoSetupDialog> T unconstructed(Class<T> type) throws Exception {
    Field field = Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    T dialog = type.cast(((Unsafe) field.get(null)).allocateInstance(type));
    for (Field button : KataGoAutoSetupDialog.class.getDeclaredFields()) {
      if (button.getType() == JFontButton.class) {
        button.setAccessible(true);
        button.set(dialog, new JFontButton());
      } else if (button.getType() == JLabel.class) {
        button.setAccessible(true);
        button.set(dialog, new JLabel());
      } else if (button.getType() == JTextArea.class) {
        button.setAccessible(true);
        button.set(dialog, new JTextArea());
      }
    }
    return dialog;
  }

  private static Object get(Object target, String name) throws ReflectiveOperationException {
    Field field = KataGoAutoSetupDialog.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  private static HeadlessRefreshDialog unconstructedDialog() throws Exception {
    return unconstructed(HeadlessRefreshDialog.class);
  }

  private static void set(Object target, String name, Object value)
      throws ReflectiveOperationException {
    Field field = KataGoAutoSetupDialog.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static final class HeadlessRefreshDialog extends KataGoAutoSetupDialog {
    private HeadlessRefreshDialog() {
      super(null);
    }

    @Override
    public void revalidate() {}

    @Override
    public void repaint() {}

    @Override
    public void setCursor(Cursor cursor) {}

    @Override
    public void setVisible(boolean visible) {}

    @Override
    public java.awt.Container getContentPane() {
      return new JPanel();
    }
  }
}
