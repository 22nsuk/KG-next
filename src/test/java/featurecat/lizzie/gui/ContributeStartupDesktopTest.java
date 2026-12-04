package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineCommandVisibility;
import featurecat.lizzie.analysis.EngineStartupDiagnostics;
import featurecat.lizzie.logging.TraceScope;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.util.OsPlatform;
import java.awt.Window;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.swing.JDialog;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

/** Real contribution constructors/readers and child processes in an isolated application. */
public class ContributeStartupDesktopTest {
  static final String REJECTION =
      "This version of KataGo is not enabled for distributed. If this exact version was working previously, then changes in the run require a newer version - please update KataGo to the latest version or release. But if this is already the official newest version of KataGo, or you think that not enabling this version is an oversight, please ask server admins to enable the following version hash: 4b8de63bea2bd8790db96cd6f8daf86dc87be6f7-eigen";
  private static final String INVALID_OWNERSHIP = "OpaqueOwnership6J";
  private static final String INVALID_RULE = "OpaqueRule6H";

  @Test
  void lateFirstAnalysisSurvivesPendingWatchedAndDetachedSaves() throws Exception {
    probe("late-first-analysis");
  }

  @Test
  @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
  void fifoResultsLeaveWorkersAvailableForFollowingGames() throws Exception {
    probe("fifo-results-ssh");
    probe("fifo-results-local");
  }

  @Test
  void completedGameAutosavesEveryMoveAfterOutOfOrderReports() throws Exception {
    probe("reordered-moves");
  }

  @Test
  void startingStonesSurviveWatchedAndDetachedSaves() throws Exception {
    probe("starting-stones");
  }

  @Test
  void saveAllRetainsCompletedResultAfterBuildRejection() throws Exception {
    probe("result-rejection");
  }

  @Test
  void serverRejectionUsesOneLaunchAndRetainsFailure() throws Exception {
    probe("permanent");
  }

  @Test
  void outputOrderingReadinessAndRetryBudget() throws Exception {
    probe("lifecycle");
  }

  @Test
  void stderrEofKeepsProcessAliveUntilExitOrFatalError() throws Exception {
    probe("stderr-eof");
  }

  @Test
  void stderrAfterDrainDeadlineCannotBeatDelayedLifecyclePoll() throws Exception {
    probe("late-tail");
  }

  @Test
  void stopRestartAndValidGameDisplay() throws Exception {
    probe("display");
  }

  @Test
  void permanentOutputSurvivesPausedEdt() throws Exception {
    probe("paused-edt");
  }

  @Test
  void normalExitSurvivesPausedEdtWithoutMaskingFailures() throws Exception {
    probe("paused-clean");
  }

  @Test
  void queuedGamesSurviveCleanExitButNotReplacement() throws Exception {
    probe("paused-games");
  }

  @Test
  void modalNotificationsDoNotBlockDrainOrStopReplacement() throws Exception {
    probe("modal");
  }

  @Test
  void externalSshResultReadKeepsSuccessfulResultsAndProtectsReadFailures() throws Exception {
    probe("result-disclosure");
  }

  @Test
  void saveAllRetainsFinishedGameResultAcrossAutomaticRestart() throws Exception {
    probe("result-restart");
  }

  @Test
  void delayedResultLeavesReplacementBoardHistoryAlone() throws Exception {
    probe("result-replaced-history");
  }

  @Test
  void saveAllAfterOpeningAnotherSgfPreservesBothGames() throws Exception {
    probe("save-after-open");
  }

  @Test
  void unwatchedGameRetainsCandidatesAndVisitsAcrossAutosaveAndSaveAll() throws Exception {
    probe("unwatched-candidates");
  }

  @Test
  void firstGamePreservesAnSgfOpenedDuringStartup() throws Exception {
    probe("open-before-first");
  }

  @Test
  void firstGamePreservesAnEditOnTheStartupBoard() throws Exception {
    probe("edit-before-first");
  }

  @Test
  void liveMovesAndCompletionPreserveAnOpenedSgfUntilWatchIsSelected() throws Exception {
    probe("live-after-open");
  }

  @Test
  void stalledSharedReadsLeaveLocalResultsAvailable() throws Exception {
    probe("stalled-share");
  }

  @Test
  void burstOfCompletedGamesKeepsEveryAutosavedResult() throws Exception {
    probe("result-burst");
  }

  @Test
  void stalledPoolRemovesTimedOutResultBeforeWorkersResume() throws Exception {
    probe("result-timeout");
  }

  @Test
  void stderrCompletionIncludesTheLastMoveAndResultInSaveAll() throws Exception {
    probe("complete-stderr");
  }

  @Test
  void stdoutCompletionAutomaticallySavesWithoutSwitchingGames() throws Exception {
    probe("complete-stdout");
  }

  @Test
  void watchedGameCompletesWithALegalSelfCapture() throws Exception {
    probe("complete-self-capture");
  }

  @Test
  void crossedStreamsPreserveLateMovesAndIgnoreDuplicateCompletion() throws Exception {
    probe("complete-crossed");
  }

  private void probe(String suite) throws Exception {
    DesktopProbeProcess.requireDisplay();
    Path result =
        DesktopProbeProcess.run(getClass(), "contribute-" + suite, List.of(), List.of(suite), 120);
    assertEquals("passed", new JSONObject(Files.readString(result)).getString("result"));
  }

  public static void main(String[] args) throws Exception {
    if (args[0].equals("engine-child")) {
      child(args);
      return;
    }
    Path work = Path.of(args[1]);
    Path result = Path.of(args[2]);
    try {
      Files.writeString(
          work.resolve("config.txt"),
          "{\"leelaz\":{\"engine-settings-list\":[]},\"ui\":{\"autoload-empty\":true,\"first-time-load\":false,\"use-language\":2}}");
      System.setProperty("lizzie.work.dir", work.toString());
      Lizzie.main(new String[0]);
      await(() -> Lizzie.frame != null && Lizzie.frame.isShowing());
      if (args[0].startsWith("complete-")) {
        verifyCompletion(work, args[0]);
      } else if (args[0].equals("result-disclosure")) {
        verifyResultReadDisclosure(work);
      } else if (args[0].equals("stalled-share")) {
        verifyStalledShare(work);
      } else if (args[0].equals("result-burst")) {
        verifyResultBurst(work);
      } else if (args[0].equals("result-timeout")) {
        verifyResultTimeout(work);
      } else if (args[0].equals("live-after-open") || args[0].endsWith("-before-first")) {
        verifyLiveAfterOpen(work, args[0]);
      } else if (args[0].equals("unwatched-candidates")) {
        verifyUnwatchedCandidates(work);
      } else if (args[0].equals("save-after-open")) {
        verifySaveAfterOpen(work);
      } else if (args[0].equals("late-first-analysis")) {
        verifyLateFirstAnalysis(work);
      } else if (args[0].startsWith("fifo-results-")) {
        verifyFifoResults(work, args[0].equals("fifo-results-ssh"));
      } else if (args[0].equals("reordered-moves")) {
        verifyReorderedMoves(work);
      } else if (args[0].equals("starting-stones")) {
        verifyStartingStones(work);
      } else if (args[0].equals("result-rejection")) {
        verifyResultAfterRejection(work);
      } else if (args[0].equals("result-restart")) {
        verifyDelayedResult(work, DelayedResult.RESTART);
      } else if (args[0].equals("result-replaced-history")) {
        verifyDelayedResult(work, DelayedResult.REPLACE_HISTORY);
        verifyDelayedResult(work, DelayedResult.EDIT_RESULT);
      } else if (args[0].equals("late-tail")) {
        verifyLateTail(work);
      } else if (args[0].equals("permanent")) {
        for (String mode :
            List.of(
                "reject-json", "reject-text", "unsupported-out", "unsupported-err", "duplicate")) {
          Path run = start(work, mode, mode.equals("duplicate"));
          verifyFailure(
              run,
              1,
              mode.startsWith("unsupported")
                  ? "Contribute.tips.useOfficialEngineSupportDistributedTraining"
                  : "Contribute.tips.buildRejected");
          assertFalse(launches(run).get(0).contains("-cacerts"));
        }
      } else if (args[0].equals("lifecycle")) {
        for (String mode : List.of("stdout-first", "stderr-first")) {
          Path run = start(work, mode, true);
          await(() -> Files.exists(run.resolve("closed")));
          assertEquals(1, launches(run).size());
          Files.writeString(run.resolve("release"), "release");
          verifyFailure(run, 1, "Contribute.tips.buildRejected");
        }
        for (String mode : List.of("invalid-json", "retry", "ca", "pure-ca", "truncated", "tail")) {
          long started = System.nanoTime();
          Path run = start(work, mode, mode.equals("pure-ca"));
          verifyFailure(run, 4, null);
          List<String> commands = launches(run);
          assertFalse(commands.get(0).contains("-cacerts"));
          for (int i = 1; i < commands.size(); i++) {
            if (mode.equals("ca"))
              assertEquals(1, commands.get(i).split("-cacerts", -1).length - 1);
            else assertFalse(commands.get(i).contains("-cacerts"));
          }
          assertEquals(
              command(run, mode),
              Lizzie.config.contributeCommand,
              "Saved command remains user-owned");
          if (mode.equals("pure-ca"))
            for (String received : commands) {
              assertEquals(
                  List.of("engine-child", run.toString(), mode),
                  new org.json.JSONArray(received).toList());
            }
          if (mode.equals("truncated"))
            assertTrue(displayed(failureWindow()).toJson().getBoolean("stdoutTruncated"));
          if (mode.equals("tail")) {
            assertTrue(
                System.nanoTime() - started < TimeUnit.SECONDS.toNanos(20),
                "Four launches must respect bounded tail collection");
            JSONObject diagnostic = displayed(failureWindow()).toJson();
            assertEquals("partial", diagnostic.getString("collectionState"));
            assertEquals("unavailable", diagnostic.getString("exitObservation"));
          }
        }
        for (String mode : List.of("starting-log", "game-ready", "starting-exit", "game-exit")) {
          Path ready = start(work, mode, true);
          if (mode.equals("game-ready")) {
            await(() -> Lizzie.frame.contributeEngine.watchingGameIndex == 0);
            Files.writeString(ready.resolve("release"), "release");
          }
          await(() -> failureWindow() != null);
          assertNull(
              bound(failureWindow()).snapshot(),
              "Genuine readiness retains generic ready/fail semantics");
          assertEquals(mode.endsWith("-exit") ? 4 : 1, launches(ready).size());
          if (mode.startsWith("game-"))
            assertEquals(0, Lizzie.frame.contributeEngine.watchingGameIndex);
        }
      } else if (args[0].equals("stderr-eof")) {
        for (String mode : List.of("stderr-clean", "stderr-retry", "stderr-fatal")) {
          Path run = start(work, mode, true);
          var engine = Lizzie.frame.contributeEngine;
          await(() -> Files.exists(run.resolve("closed")));
          ProcessHandle child =
              ProcessHandle.of(Long.parseLong(Files.readString(run.resolve("pid"))))
                  .orElseThrow();
          // A normal stderr EOF must not start the bounded process-termination timer.
          assertThrows(
              java.util.concurrent.TimeoutException.class,
              () ->
                  child.onExit().get(
                      featurecat.lizzie.analysis.EngineStartupDiagnostics.Policy.production()
                              .deadlineMillis()
                          + 1000,
                      TimeUnit.MILLISECONDS));
          assertEquals(1, launches(run).size(), "stderr EOF must not spend the retry budget");
          SwingUtilities.invokeAndWait(
              () -> {
                assertSame(engine, Lizzie.frame.contributeEngine);
                assertTrue(Lizzie.frame.isContributing);
                assertNull(failureWindow());
              });
          Files.writeString(run.resolve("release"), "release");
          if (mode.equals("stderr-clean")) {
            await(() -> !Lizzie.frame.isContributing);
            assertEquals(1, launches(run).size(), "Clean exit must not retry");
            assertNull(failureWindow());
          } else {
            verifyFailure(
                run, mode.equals("stderr-retry") ? 4 : 1,
                mode.equals("stderr-fatal") ? "Contribute.tips.buildRejected" : null);
          }
          child.onExit().get(10, TimeUnit.SECONDS);
        }
      } else if (args[0].equals("modal")) {
        Path rejected = start(work, "modal-reject", true);
        await(() -> notification() != null);
        JDialog oldVersion = notification();
        Files.writeString(rejected.resolve("release"), "release");
        verifyFailure(rejected, 1, "Contribute.tips.buildRejected");
        assertTrue(oldVersion.isShowing(), "Failure drains while actual modal stays open");
        SwingUtilities.invokeAndWait(oldVersion::dispose);

        Path clean = start(work, "modal-clean", true);
        await(() -> notification() != null);
        JDialog cleanNotice = notification();
        Files.writeString(clean.resolve("release"), "release");
        await(() -> !Lizzie.frame.isContributing);
        assertEquals(1, launches(clean).size());
        assertTrue(cleanNotice.isShowing(), "EOF must finish without modal dismissal");
        assertNull(failureWindow());
        SwingUtilities.invokeAndWait(cleanNotice::dispose);

        Path replaced = start(work, "modal-replace", true);
        await(() -> notification() != null);
        JDialog stale = notification();
        Path successor = Files.createTempDirectory(work, "modal-successor-");
        SwingUtilities.invokeAndWait(
            () -> {
              Lizzie.frame.closeContributeEngine();
              Lizzie.config.contributeCommand = command(successor, "game");
              Lizzie.frame.startContributeEngine();
            });
        var successorEngine = Lizzie.frame.contributeEngine;
        await(() -> successorEngine.watchingGameIndex == 0);
        SwingUtilities.invokeAndWait(stale::dispose);
        SwingUtilities.invokeAndWait(() -> {});
        assertSame(successorEngine, Lizzie.frame.contributeEngine);
        assertTrue(Lizzie.frame.isContributing);
        assertTrue(Lizzie.frame.contributeView.isShowing());
        assertEquals(1, launches(replaced).size());
        assertEquals(1, launches(successor).size());
      } else if (args[0].equals("paused-clean")) {
        for (String mode :
            List.of(
                "paused-clean-out", "paused-clean-err", "paused-signal-out", "paused-signal-err",
                "paused-retry", "paused-error-json", "paused-clean-fatal")) {
          boolean normal = mode.endsWith("-out") || mode.endsWith("-err");
          Path run = start(work, mode, true);
          await(() -> Files.exists(run.resolve("ready")));
          ProcessHandle child =
              ProcessHandle.of(Long.parseLong(Files.readString(run.resolve("pid"))))
                  .orElseThrow();
          var entered = new java.util.concurrent.CountDownLatch(1);
          var release = new java.util.concurrent.CountDownLatch(1);
          SwingUtilities.invokeLater(
              () -> {
                entered.countDown();
                try {
                  assertTrue(release.await(20, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                  throw new AssertionError(error);
                }
              });
          assertTrue(entered.await(10, TimeUnit.SECONDS));
          try {
            Files.writeString(run.resolve("release"), "release");
            child.onExit().get(10, TimeUnit.SECONDS);
            // Keep normal-exit UI work queued beyond the production drain deadline.
            assertFalse(
                release.await(
                    featurecat.lizzie.analysis.EngineStartupDiagnostics.Policy.production()
                            .deadlineMillis()
                        + 1000,
                    TimeUnit.MILLISECONDS));
            if (normal)
              assertEquals(1, launches(run).size(), "Normal exit cannot retry behind a busy EDT");
          } finally {
            release.countDown();
          }
          if (normal) {
            await(() -> !Lizzie.frame.isContributing);
            SwingUtilities.invokeAndWait(
                () -> {
                  assertNull(failureWindow());
                  assertEquals(
                      Lizzie.resourceBundle.getString("Menu.noEngine"),
                      Menu.engineMenu.getText());
                });
            assertEquals(1, launches(run).size(), "Late UI work cannot restart a clean exit");
          } else {
            verifyFailure(
                run, mode.equals("paused-clean-fatal") ? 1 : 4,
                mode.equals("paused-clean-fatal") ? "Contribute.tips.buildRejected" : null);
          }
        }
      } else if (args[0].equals("paused-games")) {
        for (String mode : List.of("queued-first", "queued-final", "queued-replaced", "queued-rejection")) {
          if (mode.equals("queued-rejection"))
            SwingUtilities.invokeAndWait(() -> Lizzie.config.contributeAutoSave = true);
          Path run = start(work, mode, true);
          var engine = Lizzie.frame.contributeEngine;
          await(() -> Files.exists(run.resolve("ready")));
          if (mode.equals("queued-final")) {
            await(() -> engine.watchingGameIndex == 0);
            SwingUtilities.invokeAndWait(() -> assertEquals(2, games(engine).get(0).moveList.size()));
          }
          ProcessHandle child =
              ProcessHandle.of(Long.parseLong(Files.readString(run.resolve("pid"))))
                  .orElseThrow();
          Path successor = Files.createTempDirectory(work, "queued-successor-");
          var entered = new java.util.concurrent.CountDownLatch(1);
          var release = new java.util.concurrent.CountDownLatch(1);
          SwingUtilities.invokeLater(
              () -> {
                entered.countDown();
                try {
                  assertTrue(release.await(20, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                  throw new AssertionError(error);
                }
                if (mode.equals("queued-replaced")) {
                  Lizzie.frame.closeContributeEngine();
                  Lizzie.config.contributeCommand = command(successor, "game");
                  Lizzie.frame.startContributeEngine();
                }
              });
          assertTrue(entered.await(10, TimeUnit.SECONDS));
          try {
            Files.writeString(run.resolve("release"), "release");
            child.onExit().get(10, TimeUnit.SECONDS);
            assertFalse(
                release.await(
                    featurecat.lizzie.analysis.EngineStartupDiagnostics.Policy.production()
                            .deadlineMillis()
                        + 1000,
                    TimeUnit.MILLISECONDS));
            assertEquals(1, launches(run).size(), "Queued games cannot restart a clean exit");
          } finally {
            release.countDown();
          }
          if (mode.equals("queued-replaced")) {
            await(
                () -> {
                  var current = Lizzie.frame.contributeEngine;
                  return current != null && current != engine && current.watchingGameIndex == 0;
                });
            SwingUtilities.invokeAndWait(
                () -> {
                  assertTrue(games(engine).isEmpty(), "Stopped owner must discard queued games");
                  assertEquals(1, games(Lizzie.frame.contributeEngine).size());
                  assertEquals(2, games(Lizzie.frame.contributeEngine).get(0).moveList.size());
                  assertTrue(Lizzie.frame.isContributing);
                  assertNull(failureWindow());
                });
            assertEquals(1, launches(successor).size());
          } else if (mode.equals("queued-rejection")) {
            verifyFailure(run, 1, "Contribute.tips.buildRejected");
            SgfSaveTestSupport.awaitPending();
            Path saved = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"))
                .resolve("1_finished_game_VS_game(W+2.5).sgf");
            assertTrue(Files.isRegularFile(saved), "accepted finish must autosave despite rejection");
            assertEquals("W+2.5", SGFParser.parseResult(Files.readString(saved)));
            SwingUtilities.invokeAndWait(engine::saveAllGames);
            ((java.util.concurrent.CompletableFuture<?>) field(engine, "allGamesSave")).get(10, TimeUnit.SECONDS);
            var history = SGFParser.parseSgf(Files.readString(saved), true);
            assertEquals(3, history.getMainEnd().getData().moveNumber);
            assertEquals("W+2.5", history.getGameInfo().getResult());
          } else {
            await(() -> !Lizzie.frame.isContributing);
            SwingUtilities.invokeAndWait(
                () -> {
                  assertSame(engine, Lizzie.frame.contributeEngine);
                  assertEquals(1, games(engine).size(), "Collected game must remain available");
                  assertEquals(3, games(engine).get(0).moveList.size(), "Final move must be retained");
                  assertEquals(0, engine.watchingGameIndex);
                  assertNull(failureWindow());
                  assertEquals(
                      Lizzie.resourceBundle.getString("Menu.noEngine"), Menu.engineMenu.getText());
                });
          }
          assertEquals(1, launches(run).size());
        }
      } else if (args[0].equals("paused-edt")) {
        for (String mode : List.of("paused-reject-json", "paused-unsupported-err")) {
          Path run = start(work, mode, true);
          var entered = new java.util.concurrent.CountDownLatch(1);
          var release = new java.util.concurrent.CountDownLatch(1);
          SwingUtilities.invokeLater(
              () -> {
                entered.countDown();
                try {
                  assertTrue(release.await(20, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                  throw new AssertionError(error);
                }
              });
          assertTrue(entered.await(10, TimeUnit.SECONDS));
          try {
            Files.writeString(run.resolve("release"), "release");
            await(() -> Files.exists(run.resolve("emitted")));
            // Deliberately keep UI dispatch paused beyond the production tail deadline.
            assertFalse(
                release.await(
                    featurecat.lizzie.analysis.EngineStartupDiagnostics.Policy.production()
                            .deadlineMillis()
                        + 1000,
                    TimeUnit.MILLISECONDS));
            assertEquals(
                1, launches(run).size(), "Permanent output cannot retry behind a busy EDT");
          } finally {
            release.countDown();
          }
          verifyFailure(
              run,
              1,
              mode.endsWith("unsupported-err")
                  ? "Contribute.tips.useOfficialEngineSupportDistributedTraining"
                  : "Contribute.tips.buildRejected");
        }
      } else {
        Path stopped = start(work, "stop", true);
        await(() -> Files.exists(stopped.resolve("closed")));
        SwingUtilities.invokeAndWait(() -> Lizzie.frame.closeContributeEngine());
        assertFalse(Lizzie.frame.isContributing);
        Path restarted = start(work, "retry", true);
        verifyFailure(restarted, 4, null);
        assertEquals(1, launches(stopped).size(), "Stopped attempt cannot schedule a successor");
        Path game = start(work, "game", true);
        await(
            () ->
                Lizzie.frame.contributeEngine.watchingGameIndex == 0
                    && Lizzie.board.getHistory().getMoveNumber() == 1);
        assertTrue(Lizzie.frame.isContributing);
        SwingUtilities.invokeAndWait(
            () -> {
              assertEquals("game", Lizzie.board.getHistory().getGameInfo().getPlayerBlack());
              assertTrue(Lizzie.frame.contributeView.isShowing());
            });
        Path screenshot = result.resolveSibling("valid-game.png");
        javax.imageio.ImageIO.write(
            new java.awt.Robot().createScreenCapture(Lizzie.frame.getBounds()),
            "png",
            screenshot.toFile());
        // Keep the old terminal UI callback queued across a public stop/restart.
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        SwingUtilities.invokeLater(
            () -> {
              entered.countDown();
              try {
                assertTrue(release.await(10, TimeUnit.SECONDS));
              } catch (InterruptedException error) {
                throw new AssertionError(error);
              }
              Lizzie.frame.closeContributeEngine();
              Lizzie.config.contributeCommand = command(game, "retry");
              Lizzie.frame.startContributeEngine();
            });
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        Files.writeString(game.resolve("release"), "release");
        try {
          await(() -> Files.exists(game.resolve("emitted")));
          assertFalse(
              release.await(
                  featurecat.lizzie.analysis.EngineStartupDiagnostics.Policy.production()
                          .deadlineMillis()
                      + 1000,
                  TimeUnit.MILLISECONDS));
        } finally {
          release.countDown();
        }
        verifyFailure(game, 5, null);
      }
      SwingUtilities.invokeAndWait(
          () -> {
            Lizzie.frame.closeContributeEngine();
            for (Window window : Window.getWindows()) window.dispose();
          });
      Files.writeString(
          result, new JSONObject().put("result", "passed").put("suite", args[0]).toString());
      System.exit(0);
    } catch (Throwable failure) {
      failure.printStackTrace();
      Files.writeString(
          result,
          new JSONObject().put("result", "failed").put("error", failure.toString()).toString());
      System.exit(1);
    }
  }

  private static void child(String[] args) throws Exception {
    // The contribution reader decodes both pipes with the default charset. Windows console
    // encoding can differ, including for a fixture printing its absolute SGF path to a pipe.
    var charset = java.nio.charset.Charset.defaultCharset();
    System.setOut(new java.io.PrintStream(System.out, true, charset));
    System.setErr(new java.io.PrintStream(System.err, true, charset));
    Path run = Path.of(args[1]);
    String mode = args[2];
    Files.writeString(
        run.resolve("launches.txt"),
        new org.json.JSONArray(List.of(args)).toString() + "\n",
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND);
    switch (mode) {
      case "live-after-open", "open-before-first", "edit-before-first" -> {
        if (mode.endsWith("-before-first")) waitFile(run.resolve("release"));
        JSONObject game = gameOutput().put("gameId", "played");
        System.out.println(game);
        if (mode.equals("live-after-open")) waitFile(run.resolve("release"));
        game.getJSONArray("moves").put(game.getJSONArray("move"));
        System.out.println(game.put("move", new org.json.JSONArray(List.of("B", "C3"))));
        Path result = Files.writeString(run.resolve("played.sgf"), "(;RE[B+R])");
        System.out.println("Finished game 1 (rating), uploaded sgf " + result);
        System.out.println(gameOutput().put("gameId", "next"));
        System.in.read();
      }
      case "complete-stdout", "complete-stderr", "complete-crossed", "complete-self-capture" -> {
        boolean crossed = mode.equals("complete-crossed");
        JSONObject game = gameOutput().put("gameId", "played");
        if (mode.equals("complete-self-capture")) {
          game.getJSONObject("rules").put("suicide", true);
          game.put("moves", new org.json.JSONArray(List.of(List.of("B", "A19"), List.of("W", "A18"),
              List.of("B", "E15"), List.of("W", "B18"), List.of("B", "E16"), List.of("W", "C19"))));
          game.put("move", new org.json.JSONArray(List.of("B", "B19")));
        }
        Path sgf = Files.writeString(run.resolve("played.sgf"), "(;RE[W+2.5])");
        String finished = "Finished game 1 (rating), uploaded sgf " + sgf;
        if (crossed) {
          System.err.println(finished);
          // Delivery of this second stderr record acknowledges that the first was processed.
          System.err.println(gameOutput().put("gameId", "watched"));
        } else {
          System.out.println(game);
        }
        waitFile(run.resolve("release"));
        if (crossed) {
          System.out.println(game);
          waitFile(run.resolve("next"));
          game.getJSONArray("moves").put(game.getJSONArray("move"));
          System.out.println(game.put("move", new org.json.JSONArray(List.of("B", "C3"))));
          System.out.println(finished);
        } else {
          (mode.equals("complete-stdout") ? System.out : System.err).println(finished);
        }
        System.out.println("All cleaned up, quitting");
        return;
      }
      case "result-rejection" -> {
        System.out.println(gameOutput().put("gameId", "finished"));
        finishThenReject(run, true);
      }
      case "result-restart" -> {
        if (launches(run).size() == 1) {
          System.out.println(gameOutput().put("gameId", "delayed")
              .put("blackPlayer", "Fixture").put("whitePlayer", "Fixture"));
          System.out.println(gameOutput().put("gameId", "other"));
          System.out.println("Finished game 1 (rating), uploaded sgf " + run.resolve("delayed.sgf"));
          waitFile(run.resolve("release"));
        } else {
          Files.createFile(run.resolve("restarted"));
          System.in.read();
        }
      }
      case "result-burst" -> {
        JSONObject game = gameOutput();
        for (int i = 0; i < RESULT_BURST_GAMES; i++) {
          String id = "burst" + i;
          System.out.println(game.put("gameId", id));
          Path result = Files.writeString(run.resolve(id + ".sgf"), "(;RE[W+" + i + ".5])");
          System.out.println("Finished game " + i + " (rating), uploaded sgf " + result);
        }
        System.out.println("All cleaned up, quitting");
      }
      case "late-tail" -> {
        if (Files.exists(run.resolve("release"))) {
          System.err.println("ERROR controlled retry failure");
          break;
        }
        System.out.println("early contribution stdout");
        waitFile(run.resolve("close-stdout"));
        System.out.close();
        waitFile(run.resolve("release"));
        System.err.println("ERROR late contribution stderr");
        System.err.println("Starting game 1");
        System.err.println("All cleaned up, quitting");
        System.err.println(gameOutput());
      }
      case "queued-first", "queued-final", "queued-replaced", "queued-rejection" -> {
        Files.writeString(run.resolve("pid"), Long.toString(ProcessHandle.current().pid()));
        JSONObject game = gameOutput();
        if (mode.equals("queued-final")) System.out.println(game);
        Files.writeString(run.resolve("ready"), "ready");
        waitFile(run.resolve("release"));
        game.getJSONArray("moves").put(new org.json.JSONArray(List.of("W", "Q16")));
        game.put("move", new org.json.JSONArray(List.of("B", "C3")));
        if (mode.equals("queued-rejection")) {
          System.out.println(game.put("gameId", "finished"));
          finishThenReject(run, false);
        } else {
          System.out.println(game);
          System.out.println("All cleaned up, quitting");
        }
        System.exit(0);
      }
      case "paused-clean-out", "paused-clean-err", "paused-signal-out", "paused-signal-err",
          "paused-retry", "paused-error-json", "paused-clean-fatal" -> {
        Files.writeString(run.resolve("pid"), Long.toString(ProcessHandle.current().pid()));
        Files.writeString(run.resolve("ready"), "ready");
        waitFile(run.resolve("release"));
        if (mode.equals("paused-error-json")) {
          System.out.println(new JSONObject().put("error", "ERROR: All cleaned up, quitting"));
        } else if (mode.equals("paused-retry")) {
          System.out.println("ERROR controlled failure while EDT is paused");
        } else {
          var output = mode.endsWith("-err") ? System.err : System.out;
          output.println(
              mode.contains("signal")
                  ? "Exited cleanly after signal" : "All cleaned up, quitting");
          if (mode.equals("paused-clean-fatal")) output.println(REJECTION);
          else System.exit(0);
        }
      }
      case "stderr-clean", "stderr-retry", "stderr-fatal" -> {
        Files.writeString(run.resolve("pid"), Long.toString(ProcessHandle.current().pid()));
        System.err.close();
        Files.writeString(run.resolve("closed"), "closed");
        waitFile(run.resolve("release"));
        if (mode.equals("stderr-clean")) {
          System.out.println("All cleaned up, quitting");
          System.exit(0);
        } else if (mode.equals("stderr-fatal")) {
          System.out.println(REJECTION);
          System.out.flush();
          // Fatal output must terminate even a process that has not exited on its own.
          System.in.read();
        } else System.out.println("ERROR controlled failure after stderr EOF");
      }
      case "modal-reject", "modal-replace", "modal-clean" -> {
        System.out.println(mode.equals("modal-clean")
            ? "All cleaned up, quitting"
            : "2026-10-15 12:00:00+0000: KataGo v1.10.0");
        System.out.flush();
        waitFile(run.resolve("release"));
        if (mode.equals("modal-reject")) System.err.println(REJECTION);
      }
      case "paused-reject-json", "paused-unsupported-err" -> {
        waitFile(run.resolve("release"));
        Files.writeString(run.resolve("emitted"), "emitted");
        System.out.println("Contribution startup fixture");
        if (mode.endsWith("unsupported-err"))
          System.err.println("Compile with -DBUILD_DISTRIBUTED to enable contribution");
        else System.out.println(new JSONObject().put("error", REJECTION));
        System.out.flush();
        System.err.flush();
      }
      case "reject-json" -> System.out.println(new JSONObject().put("error", REJECTION));
      case "reject-text" ->
          System.err.println(
              "ERROR: task loop loop thread failed: Server returned error 400: " + REJECTION);
      case "unsupported-out" ->
          System.out.println("Compile with -DBUILD_DISTRIBUTED to enable contribution");
      case "unsupported-err" ->
          System.err.println("Compile with -DBUILD_DISTRIBUTED to enable contribution");
      case "duplicate" -> {
        System.out.println(new JSONObject().put("error", REJECTION));
        System.err.println(REJECTION);
        System.out.println(REJECTION);
      }
      case "stdout-first", "stderr-first" -> {
        if (mode.equals("stdout-first")) System.out.close();
        else System.err.close();
        Files.writeString(run.resolve("closed"), "closed");
        waitFile(run.resolve("release"));
        if (mode.equals("stdout-first")) System.err.println(REJECTION);
        else System.out.println(REJECTION);
      }
      case "invalid-json" -> {
        System.out.println("{broken");
        System.out.println("{}");
        System.out.println("{\"gameId\":\"missing-fields\"}");
        System.out.println(
            "{\"gameId\":\"missing-players\",\"initialStones\":[],\"moves\":[],\"move\":[\"B\",\"D4\"],\"moveInfos\":[]}");
        System.out.println("{\"error\":\"Starting game 7 (training)\"}");
        System.out.println("2026-10-14 12:00:00+0000: KataGo v1.16.4");
        System.err.println(
            "HTTP 400: unknown failure password=fixture-password token=fixture-token username=fixture-user");
      }
      case "truncated" -> {
        for (int i = 0; i < 120; i++)
          System.out.println("bounded-tail-fixture " + i + " x".repeat(500));
        System.err.println("ERROR controlled truncation failure");
      }
      case "ca", "pure-ca" -> System.err.println("Could not find CA certs");
      case "tail", "stop" -> {
        System.out.close();
        Files.writeString(run.resolve("closed"), "closed");
        System.in.read();
      }
      case "starting-log", "starting-exit" -> {
        System.out.println("2026-10-14 12:00:00+0000: Starting game 7 (training)");
        if (mode.equals("starting-log"))
          System.out.println(new JSONObject().put("error", REJECTION));
      }
      case "game", "game-ready", "game-exit" -> {
        System.out.println(gameOutput());
        if (!mode.equals("game-exit")) {
          waitFile(run.resolve("release"));
          Files.writeString(run.resolve("emitted"), "emitted");
          System.out.println(new JSONObject().put("error", REJECTION));
        }
      }
      default ->
          System.err.println(
              "ERROR controlled failure password=fixture-password token=fixture-token username=fixture-user");
    }
    System.exit(1);
  }

  private static void finishThenReject(Path run, boolean waitForResultLookup) throws Exception {
    Path sgf = Files.writeString(run.resolve("finished.sgf"), "(;RE[W+2.5])");
    System.out.println("Finished game 1 (rating), uploaded sgf " + sgf);
    if (waitForResultLookup) waitFile(run.resolve("release"));
    System.out.println(new JSONObject().put("error", REJECTION));
  }

  private static JSONObject gameOutput() {
    return new JSONObject()
        .put("gameId", "fixture-" + ProcessHandle.current().pid())
        .put("blackPlayer", "fixture-game")
        .put("whitePlayer", "fixture-game")
        .put("boardXSize", 19)
        .put("boardYSize", 19)
        .put(
            "rules",
            new JSONObject()
                .put("komi", 7.5)
                .put("ko", "SIMPLE")
                .put("scoring", "AREA")
                .put("tax", "NONE")
                .put("suicide", false))
        .put("initialStones", new org.json.JSONArray())
        .put(
            "moves",
            new org.json.JSONArray().put(new org.json.JSONArray(List.of("B", "D4"))))
        .put("move", new org.json.JSONArray(List.of("W", "Q16")))
        .put("moveInfos", new org.json.JSONArray());
  }

  @SuppressWarnings("unchecked")
  private static List<featurecat.lizzie.analysis.ContributeGameInfo> games(
      featurecat.lizzie.analysis.ContributeEngine engine) {
    try {
      var field = engine.getClass().getDeclaredField("contributeGames");
      field.setAccessible(true);
      return (List<featurecat.lizzie.analysis.ContributeGameInfo>) field.get(engine);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError(error);
    }
  }

  private static Path start(Path work, String mode, boolean pure) throws Exception {
    Path run = Files.createTempDirectory(work, mode + "-");
    SwingUtilities.invokeAndWait(
        () -> {
          Lizzie.frame.closeContributeEngine();
          for (Window window : Window.getWindows()) if (window instanceof JDialog) window.dispose();
          Lizzie.config.contributeUseCommand = true;
          Lizzie.config.contributeUsePureCommand = pure;
          Lizzie.config.contributeUserName = "fixture-user";
          Lizzie.config.contributePassword = "fixture-password";
          Lizzie.config.contributeCommand = command(run, mode);
          Lizzie.frame.startContributeEngine();
        });
    return run;
  }

  private static void verifyResultReadDisclosure(Path work) throws Exception {
    var runtime = featurecat.lizzie.logging.LoggingRuntime.current().orElseThrow();
    runtime.captureStandardError();
    var scopes = java.util.EnumSet.of(TraceScope.ENGINE_GTP);
    runtime.startFullTrace(scopes);
    String privateFilename = "OpaqueResultFile3P";
    // Run protected sources first so ordinary local diagnostics cannot pollute their bundle.
    for (boolean ssh : List.of(true, false)) {
      for (boolean readFailure : List.of(false, true)) {
        Path run = Files.createTempDirectory(work, "result-read-");
        Path sgf = Files.createDirectory(run.resolve("training games")).resolve(privateFilename + ".sgf");
        if (readFailure) Files.createDirectory(sgf);
        else Files.writeString(sgf, "(;SZ[19]RE[B+R])");
        String player = ssh ? "OpaqueSshPlayer6V" : "PublicLocalPlayer";
        String command = resultReadCommand(run, ssh, privateFilename, player, readFailure,
            readFailure ? sgf : run.relativize(sgf));
        startResultRead(command);
        var engine = Lizzie.frame.contributeEngine;
        await(() -> !Lizzie.frame.isContributing);
        awaitResultUpdates(engine);
        SwingUtilities.invokeAndWait(() -> {
          assertEquals(4, games(engine).size());
          assertTrue(games(engine).get(3).complete);
          assertEquals("", games(engine).get(3).gameResult);
          for (var outside : games(engine).subList(1, 3)) {
            assertTrue(outside.complete);
            assertEquals(ssh ? "" : "W+R", outside.gameResult,
                "Only a local engine can report results outside its launch directory");
          }
          var game = games(engine).get(0);
          assertTrue(game.complete);
          assertEquals(ssh, game.sshSource);
          assertEquals(readFailure ? "" : "B+R", game.gameResult);
          var move = game.moveList.get(game.moveList.size() - 1);
          assertEquals(!readFailure, move.hasOwnership);
          if (!readFailure) assertEquals(-0.25, move.ownershipArray.get(0));
          var firstMove = Lizzie.board.getHistory().getStart().next().orElseThrow().getData();
          assertEquals(24, firstMove.getPlayouts());
          assertEquals(player, firstMove.engineName);
          assertNull(failureWindow(), "a result-file error must not become a startup failure");
        });
        if (!readFailure) verifyMissingContributionFile(work, engine, privateFilename, player);
        var request = new featurecat.lizzie.logging.DiagnosticBundleRequest(
            runtime, scopes, new JSONObject(), null, "test");
        Path zip = new featurecat.lizzie.logging.DiagnosticBundleExporter(run.resolve("exports"))
            .export(request);
        String persisted = Files.readString(work.resolve("logs/app.log"));
        if (ssh) {
          assertFalse(persisted.contains(privateFilename));
          assertFalse(persisted.contains(player));
          if (!readFailure) assertTrue(
              persisted.contains("sgf operation=open outcome=failed errorType=NoSuchFileException"),
              "the missing SGF must reach the file reader");
          assertFalse(persisted.contains(INVALID_OWNERSHIP));
          assertFalse(persisted.contains(INVALID_RULE));
          if (readFailure) {
            assertTrue(persisted.contains("Invalid contribution ownership: error=NumberFormatException"));
            assertTrue(persisted.contains("Invalid contribution rules: error=JSONException"));
          }
        } else if (readFailure) assertTrue(persisted.contains(privateFilename),
            "visible local read errors keep their path before normal ZIP path redaction");
        boolean event = false;
        boolean localException = false;
        boolean cacheDecision = false;
        boolean ownershipDiagnostic = false;
        boolean rulesDiagnostic = false;
        boolean missingSgf = false;
        try (var archive = new java.util.zip.ZipFile(zip.toFile())) {
          var entries = archive.entries();
          while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            String content = new String(archive.getInputStream(entry).readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
            if (ssh) {
              assertFalse(content.contains(privateFilename), entry.getName());
              assertFalse(content.contains(player), entry.getName());
              assertFalse(content.contains(INVALID_OWNERSHIP), entry.getName());
              assertFalse(content.contains(INVALID_RULE), entry.getName());
            }
            ownershipDiagnostic |= content.contains(ssh
                ? "Invalid contribution ownership: error=NumberFormatException" : INVALID_OWNERSHIP);
            rulesDiagnostic |= content.contains(ssh
                ? "Invalid contribution rules: error=JSONException" : INVALID_RULE);
            String traceName = ssh ? EngineCommandVisibility.HIDDEN_VALUE : player;
            cacheDecision |= content.lines().anyMatch(
                line -> line.contains("analysis-cache ") && line.contains("engine=" + traceName));
            event |= content.contains("Could not read contribution result: error=FileNotFoundException");
            localException |= content.contains("java.io.FileNotFoundException:");
            missingSgf |= content.contains("sgf operation=open outcome=failed errorType=NoSuchFileException");
          }
        }
        assertTrue(cacheDecision, "the cache trace uses the contributing game's disclosure policy");
        if (readFailure) assertTrue(ownershipDiagnostic, "the ownership error is diagnosable");
        if (readFailure) assertTrue(rulesDiagnostic, "the rules error is diagnosable");
        if (ssh && readFailure) assertTrue(event, "the protected failure keeps its exception type");
        if (ssh && !readFailure) assertTrue(missingSgf, "the failed reopen must survive export");
        if (!ssh && readFailure) assertTrue(localException, "visible local read errors keep useful detail");
      }
    }
    verifyDelayedResult(work, DelayedResult.STOP);
  }

  private static void awaitResultUpdates(featurecat.lizzie.analysis.ContributeEngine engine)
      throws Exception {
    await(() -> {
      synchronized (engine) {
        return games(engine).stream().allMatch(game -> field(game, "pendingResult") == null);
      }
    });
  }

  private static void startResultRead(String command) throws Exception {
    SwingUtilities.invokeAndWait(() -> {
      Lizzie.frame.closeContributeEngine();
      Lizzie.config.contributeUseCommand = true;
      Lizzie.config.contributeUsePureCommand = true;
      Lizzie.config.contributeUserName = "fixture-user";
      Lizzie.config.contributePassword = "fixture-password";
      Lizzie.config.contributeCommand = command;
      Lizzie.frame.startContributeEngine();
    });
  }

  private static void verifyCompletion(Path work, String mode) throws Exception {
    boolean autoSave = !mode.equals("complete-stderr");
    boolean crossed = mode.equals("complete-crossed");
    SwingUtilities.invokeAndWait(() -> Lizzie.config.contributeAutoSave = autoSave);
    Path run = start(work, mode, true);
    var engine = Lizzie.frame.contributeEngine;
    await(() -> {
      synchronized (engine) { return games(engine).size() == 1 && engine.watchingGameIndex == 0; }
    });
    Path dir = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"));
    Path target = dir.resolve((crossed ? 2 : 1) + "_played_game_VS_game(W+2.5).sgf");
    long before = SgfSaveCoordinator.acceptedSaveRevision();
    Files.createFile(run.resolve("release"));
    if (crossed) {
      await(() -> Files.isRegularFile(target));
      SgfSaveTestSupport.awaitPending();
      // A repeated finish on the other stream must not start a second lookup.
      Files.writeString(run.resolve("played.sgf"), "(;RE[B+R])");
      Files.createFile(run.resolve("next"));
    }
    await(() -> !Lizzie.frame.isContributing);
    if (!autoSave) {
      assertEquals(before, SgfSaveCoordinator.acceptedSaveRevision());
      SwingUtilities.invokeAndWait(engine::saveAllGames);
    }
    SgfSaveTestSupport.awaitPending();
    var game = games(engine).get(crossed ? 1 : 0);
    assertTrue(game.complete, "the finish event must reach the completed game");
    assertTrue(game.saved, "a successful write must mark the final game version saved");
    assertEquals("W+2.5", game.gameResult);
    String saved = Files.readString(target);
    assertEquals("W+2.5", SGFParser.parseResult(saved));
    if (mode.equals("complete-self-capture")) {
      assertTrue(saved.contains(";B[ba]"), saved);
      var position = SGFParser.parseSgf(saved, true).getMainEnd().getData();
      assertEquals(7, position.moveNumber);
      assertEquals(2, position.whiteCaptures);
    } else {
      assertTrue(saved.contains(";B[dp]") && saved.contains(";W[pd]"), saved);
    }
    if (crossed) {
      assertTrue(saved.contains(";B[cq]"), saved);
      assertEquals(0, engine.watchingGameIndex);
      try (var files = Files.list(dir)) {
        assertEquals(List.of(target), files.toList());
      }
    }
    assertEquals(before + (crossed ? 2 : 1), SgfSaveCoordinator.acceptedSaveRevision());
  }

  private static void verifyLiveAfterOpen(Path work, String mode) throws Exception {
    SwingUtilities.invokeAndWait(() -> {
      Lizzie.config.contributeAutoSave = true;
      Lizzie.config.contributeWatchAutoPlay = true;
      Lizzie.config.contributeWatchAutoPlayNextGame = true;
      Lizzie.config.contributeWatchAutoPlayInterval = 0.05;
    });
    Path run = start(work, mode, true);
    var engine = Lizzie.frame.contributeEngine;
    if (mode.equals("live-after-open")) {
      await(() -> {
        synchronized (engine) { return engine.watchingGameIndex == 0; }
      });
    }
    boolean originalBoard = mode.equals("edit-before-first");
    if (!originalBoard) {
      Path other = Files.writeString(run.resolve("other.sgf"), "(;SZ[19]PB[Other];B[dp];W[aa])");
      assertTrue(Lizzie.frame.openFileAsync(other.toFile(), true, false).get(10, TimeUnit.SECONDS));
    }
    var opened = Lizzie.board.getHistory();
    SwingUtilities.invokeAndWait(() -> {
      if (!originalBoard) Lizzie.board.goToMoveNumber(1);
      opened.getData().comment = "unsaved edit";
    });
    Files.createFile(run.resolve("release"));
    Path saved = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"))
        .resolve("1_played_game_VS_game(B+R).sgf");
    await(() -> Files.isRegularFile(saved));
    String record = Files.readString(saved);
    assertTrue(record.contains(";W[pd]") && record.contains(";B[cq]"), record);
    assertFalse(record.contains("unsaved edit"), record);
    SwingUtilities.invokeAndWait(() -> {
      assertSame(opened, Lizzie.board.getHistory());
      assertEquals(originalBoard ? 0 : 1, opened.getData().moveNumber);
      assertEquals("unsaved edit", opened.getData().comment);
      assertFalse(engine.isShowingGame());
      engine.setWatchGame(0);
      assertTrue(engine.isShowingGame());
      assertEquals(3, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    });
    // Explicit selection resumes autoplay, including advance to the next game.
    await(() -> {
      synchronized (engine) { return engine.watchingGameIndex == 1; }
    });
  }

  private static void verifyLateFirstAnalysis(Path work) throws Exception {
    Path run = Files.createTempDirectory(work, "late-analysis-");
    var ids = List.of("watched", "detached");
    var lines = new java.util.ArrayList<String>();
    for (String id : ids) {
      Files.writeString(run.resolve(id + ".sgf"), "(;RE[W+R])");
      lines.add(gameOutput().put("gameId", id)
          .put("moveInfos", List.of(candidate(0, "Q16", 7))).toString());
      lines.add("Finished game 1 (rating), uploaded sgf " + id + ".sgf");
    }
    for (String id : ids) {
      var first = gameOutput().put("gameId", id).put("moves", List.of())
          .put("ownership", java.util.Collections.nCopies(19 * 19, 0.25))
          .put("moveInfos", List.of(candidate(0, "D4", 21), candidate(1, "C3", 13)));
      lines.add(first.put("move", List.of("B", "A1")).toString()); // Conflicting history.
      lines.add(first.put("move", List.of("B", "D4")).toString());
      lines.add(first.put("moveInfos", List.of(candidate(0, "D4", 1))).toString()); // Duplicate.
    }
    lines.add("All cleaned up, quitting");
    SwingUtilities.invokeAndWait(() -> Lizzie.config.contributeAutoSave = true);
    try (var held = SgfSaveTestSupport.blockWorker()) {
      startResultRead(replayCommand(run, false, lines));
      await(() -> !Lizzie.frame.isContributing);
    }
    var engine = Lizzie.frame.contributeEngine;
    Path directory = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"));
    assertEquals(0, engine.watchingGameIndex);
    for (int i = 0; i < ids.size(); i++) {
      assertTrue(games(engine).get(i).saved);
      var file = directory.resolve((i + 1) + "_" + ids.get(i) + "_game_VS_game(W+R).sgf");
      var history = SGFParser.parseSgf(Files.readString(file), true);
      var first = history.getStart().getData();
      assertEquals(34, first.getPlayouts(), ids.get(i));
      assertEquals(List.of("D4", "C3"), first.bestMoves.stream().map(m -> m.coordinate).toList());
      assertEquals(java.util.Collections.nCopies(19 * 19, 0.25), first.estimateArray);
      var afterFirst = history.getStart().next().orElseThrow().getData();
      assertArrayEquals(new int[] {3, 15}, afterFirst.lastMove.orElseThrow());
      assertEquals(7, afterFirst.getPlayouts());
      assertArrayEquals(new int[] {15, 3}, history.getMainEnd().getData().lastMove.orElseThrow());
      assertEquals(2, history.getMainEnd().getData().moveNumber);
    }
  }

  private static void verifyFifoResults(Path work, boolean ssh) throws Exception {
    Path run = Files.createTempDirectory(work, "fifo-results-");
    var lines = new java.util.ArrayList<String>();
    for (String id : List.of("one", "two", "healthy")) {
      Path result = Files.writeString(run.resolve(id + ".sgf"), "(;RE[B+R])");
      if (!id.equals("healthy")) {
        Path pipe = run.resolve(id + ".fifo");
        assertEquals(0, new ProcessBuilder("mkfifo", pipe.toString()).start().waitFor());
        Files.move(pipe, result, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      }
      lines.add(gameOutput().put("gameId", id).toString());
      lines.add("Finished game 1 (rating), uploaded sgf " + id + ".sgf");
    }
    lines.add("All cleaned up, quitting");
    SwingUtilities.invokeAndWait(() -> Lizzie.config.contributeAutoSave = true);
    startResultRead(replayCommand(run, ssh, lines));
    var engine = Lizzie.frame.contributeEngine;
    await(() -> !Lizzie.frame.isContributing);
    SgfSaveTestSupport.awaitPending();
    assertEquals(List.of("", "", "B+R"), games(engine).stream().map(g -> g.gameResult).toList());
    Path target = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"))
        .resolve("3_healthy_game_VS_game(B+R).sgf");
    assertEquals("B+R", SGFParser.parseResult(Files.readString(target)));
  }

  private static void verifyReorderedMoves(Path work) throws Exception {
    Path run = Files.createTempDirectory(work, "reordered-");
    Files.writeString(run.resolve("played.sgf"), "(;RE[W+R])");
    Files.writeString(run.resolve("waiting.sgf"), "(;RE[B+R])");
    var game = gameOutput();
    var moves = List.of(List.of("B", "A19"), List.of("W", "B19"), List.of("B", "C19"),
        List.of("W", "D19"), List.of("B", "E19"));
    var lines = new java.util.ArrayList<String>();
    for (int turn : List.of(1, 5, 4, 2, 3)) {
      game.put("moves", moves.subList(0, turn - 1)).put("move", moves.get(turn - 1));
      lines.add(game.put("gameId", "played").toString());
      if (turn == 1 || turn == 4) lines.add(game.put("gameId", "waiting").toString());
      if (turn == 4) {
        lines.add("Finished game 1 (rating), uploaded sgf played.sgf");
        lines.add("Finished game 2 (rating), uploaded sgf waiting.sgf");
      }
    }
    lines.add("All cleaned up, quitting");
    SwingUtilities.invokeAndWait(() -> Lizzie.config.contributeAutoSave = true);
    startResultRead(replayCommand(run, false, lines));
    var engine = Lizzie.frame.contributeEngine;
    await(() -> !Lizzie.frame.isContributing);
    SgfSaveTestSupport.awaitPending();
    assertTrue(games(engine).get(0).saved);
    assertFalse(games(engine).get(1).saved, "a partial write cannot confirm the other game's missing moves");
    Path target = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"))
        .resolve("1_played_game_VS_game(W+R).sgf");
    var history = SGFParser.parseSgf(Files.readString(target), true);
    var node = history.getStart();
    for (int i = 0; i < moves.size(); i++) {
      node = node.next().orElseThrow();
      assertEquals(i % 2 == 0, node.getData().lastMoveColor.isBlack());
      assertArrayEquals(new int[] {i, 0}, node.getData().lastMove.orElseThrow());
    }
    assertTrue(node.next().isEmpty());
    assertEquals("W+R", history.getGameInfo().getResult());
  }

  private static void verifyStartingStones(Path work) throws Exception {
    Path run = Files.createTempDirectory(work, "starting-stones-");
    var game = gameOutput()
        .put("initialStones", List.of(List.of("B", "D4"), List.of("B", "Q4")))
        .put("moves", List.of())
        .put("move", List.of("W", "Q16"));
    game.getJSONObject("rules").put("komi", 0.5);
    var lines = new java.util.ArrayList<String>();
    for (String id : List.of("watched", "detached")) {
      game.put("gameId", id).put("moves", List.of()).put("move", List.of("W", "Q16"))
          .put("moveInfos", List.of(candidate(0, "Q16", 21)));
      if (id.equals("detached")) game.getJSONArray("initialStones").put(List.of("W", "C3"));
      lines.add(game.toString());
      lines.add(game.put("moves", List.of(List.of("W", "Q16"))).put("move", List.of("B", "C4"))
          .put("moveInfos", List.of(candidate(0, "C4", 7))).toString());
      Files.writeString(run.resolve(id + ".sgf"), "(;RE[W+R])");
      lines.add("Finished game 1 (rating), uploaded sgf " + id + ".sgf");
    }
    lines.add("All cleaned up, quitting");
    SwingUtilities.invokeAndWait(() -> {
      Lizzie.config.contributeAutoSave = true;
      Lizzie.config.readKomi = false;
    });
    startResultRead(replayCommand(run, false, lines));
    var engine = Lizzie.frame.contributeEngine;
    await(() -> !Lizzie.frame.isContributing);
    SgfSaveTestSupport.awaitPending();
    assertEquals(0, engine.watchingGameIndex);
    Path dir = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"));
    String rules = featurecat.lizzie.util.Utils.getRuleString(game.getJSONObject("rules"));
    String expectedComment = rules + "\r\n" + Lizzie.resourceBundle.getString("ContributeView.lblKomi") + "0.5";
    assertStartingStonesSgfs(dir, expectedComment);
    SwingUtilities.invokeAndWait(engine::saveAllGames);
    ((java.util.concurrent.CompletableFuture<?>) field(engine, "allGamesSave")).get(10, TimeUnit.SECONDS);
    assertStartingStonesSgfs(dir, expectedComment);
  }

  private static void assertStartingStonesSgfs(Path dir, String expectedComment) throws Exception {
    for (String prefix : List.of("1_watched", "2_detached")) {
      String sgf = Files.readString(dir.resolve(prefix + "_game_VS_game(W+R).sgf"));
      var history = SGFParser.parseSgf(sgf, true);
      var root = history.getStart().getData();
      assertEquals(java.util.Set.of("dp", "pp"), java.util.Set.copyOf(
          root.getProperties().getOrDefault("AB", List.of())), sgf);
      assertEquals(prefix.startsWith("2") ? List.of("cq") : List.of(),
          root.getProperties().getOrDefault("AW", List.of()), sgf);
      assertEquals(expectedComment.lines().toList(), root.comment.lines().toList(), prefix);
      assertEquals(21, root.getPlayouts(), prefix);
      assertEquals(7, history.getStart().next().orElseThrow().getData().getPlayouts(), prefix);
      assertFalse(root.blackToPlay, sgf);
      assertEquals(0.5, history.getGameInfo().getKomi(), sgf);
      assertEquals(2, history.getMainEnd().getData().moveNumber, sgf);
      assertTrue(sgf.contains(";W[pd]") && sgf.contains(";B[cp]"), sgf);
    }
  }

  private static void verifyResultAfterRejection(Path work) throws Exception {
    SwingUtilities.invokeAndWait(() -> Lizzie.config.contributeAutoSave = false);
    var workers = resultWorkers("LOCAL_RESULT_READS");
    var release = new CountDownLatch(1);
    featurecat.lizzie.analysis.ContributeEngine engine;
    java.util.concurrent.CompletableFuture<?> lookup;
    try {
      occupyResultWorkers(workers, release);
      Path run = start(work, "result-rejection", true);
      engine = Lizzie.frame.contributeEngine;
      await(() -> !workers.getQueue().isEmpty());
      synchronized (engine) {
        lookup = (java.util.concurrent.CompletableFuture<?>) field(games(engine).get(0), "pendingResult");
      }
      Files.createFile(run.resolve("release"));
      await(() -> failureWindow() != null && !Lizzie.frame.isContributing);
    } finally {
      release.countDown();
    }
    assertEquals("W+2.5", lookup.get(10, TimeUnit.SECONDS));
    SwingUtilities.invokeAndWait(() -> failureWindow().dispose());
    await(() -> {
      synchronized (engine) { return field(games(engine).get(0), "pendingResult") == null; }
    });
    SwingUtilities.invokeAndWait(engine::saveAllGames);
    ((java.util.concurrent.CompletableFuture<?>) field(engine, "allGamesSave")).get(10, TimeUnit.SECONDS);
    Path dir = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"));
    try (var files = Files.list(dir)) {
      Path saved = files.findFirst().orElseThrow();
      assertAll(
          () -> assertEquals("1_finished_game_VS_game(W+2.5).sgf", saved.getFileName().toString()),
          () -> assertEquals("W+2.5", SGFParser.parseResult(Files.readString(saved))));
    }
  }

  private static void verifyUnwatchedCandidates(Path work) throws Exception {
    Path run = Files.createTempDirectory(work, "unwatched-");
    Files.writeString(run.resolve("other.sgf"), "(;RE[W+R])");
    var other = gameOutput().put("gameId", "other");
    var expected = new java.util.ArrayList<String>();
    // Emit in reverse rank order so sorting the source is also observable.
    for (int rank = 10; rank >= 0; rank--) {
      String point = "A" + (rank + 1);
      expected.add(point);
      var move = candidate(rank, point, 5);
      if (rank == 0) {
        var ownership = new org.json.JSONArray(java.util.Collections.nCopies(19 * 19, 0));
        move.put("ownership", ownership.put(0, 0.25));
      }
      other.getJSONArray("moveInfos").put(move);
    }
    SwingUtilities.invokeAndWait(() -> {
      Lizzie.config.contributeAutoSave = true;
      Lizzie.config.limitMaxSuggestion = 10;
      Lizzie.config.showNoSuggCircle = false;
    });
    startResultRead(replayCommand(run, false, List.of(
        gameOutput().put("gameId", "watched").toString(), other.toString(),
        "Finished game 2 (rating), uploaded sgf other.sgf", "All cleaned up, quitting")));
    var engine = Lizzie.frame.contributeEngine;
    await(() -> !Lizzie.frame.isContributing);
    SgfSaveTestSupport.awaitPending();
    assertEquals(0, engine.watchingGameIndex);
    var game = games(engine).get(1);
    assertTrue(game.saved);
    Path file = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"))
        .resolve("2_other_game_VS_game(W+R).sgf");
    var analyzedMove = game.moveList.get(1);
    var originalAfterAuto = analyzedMove.candidates.stream().map(m -> m.coordinate).toList();
    var auto = SGFParser.parseSgf(Files.readString(file), true).getStart().next().orElseThrow().getData();

    SwingUtilities.invokeAndWait(engine::saveAllGames);
    ((java.util.concurrent.CompletableFuture<?>) field(engine, "allGamesSave")).get(10, TimeUnit.SECONDS);
    var batch = SGFParser.parseSgf(Files.readString(file), true).getStart().next().orElseThrow().getData();
    assertAll(
        () -> assertEquals(expected, originalAfterAuto, "source candidates after autosave"),
        () -> assertEquals(expected, analyzedMove.candidates.stream().map(m -> m.coordinate).toList(),
            "source candidates after Save All"),
        () -> assertEquals(55, auto.getPlayouts(), "visits in autosaved SGF"),
        () -> assertEquals(55, batch.getPlayouts(), "visits in overwritten SGF"),
        () -> assertEquals(10, auto.bestMoves.size(), "autosaved candidate display limit"),
        () -> assertEquals(10, batch.bestMoves.size(), "Save All candidate display limit"));

    SwingUtilities.invokeAndWait(() -> {
      Lizzie.config.limitMaxSuggestion = 11;
      engine.setWatchGame(1);
      var displayed = Lizzie.board.getHistory().getStart().next().orElseThrow().getData().bestMoves;
      assertEquals(11, displayed.size());
      var best = displayed.get(0);
      assertEquals("A1", best.coordinate);
      assertEquals(0.25, best.movesEstimateArray.get(0));
      assertEquals(0.0, best.movesEstimateArray.get(1));
      best.playouts = 1;
      assertEquals(5, analyzedMove.candidates.get(10).playouts,
          "editing a displayed candidate must not change the replay source");
    });
  }

  private static void verifySaveAfterOpen(Path work) throws Exception {
    Path run = Files.createTempDirectory(work, "save-after-open-");
    Path source = Files.writeString(run.resolve("first.sgf"), "(;RE[W+2.5])");
    startResultRead(resultReadCommand(run, false, "first", "Contributed", false, source));
    var engine = Lizzie.frame.contributeEngine;
    await(() -> !Lizzie.frame.isContributing);
    // An in-flight metadata change intentionally retires an interactive open of another file.
    awaitResultUpdates(engine);
    Path other = Files.writeString(run.resolve("other.sgf"),
        "(;SZ[9]PB[Another]PW[Player]KM[3.5]RE[B+R]C[unrelated];B[aa];W[bb])");
    assertTrue(Lizzie.frame.openFileAsync(other.toFile(), true, false).get(10, TimeUnit.SECONDS));
    SwingUtilities.invokeAndWait(() -> {
      Lizzie.board.goToMoveNumber(1);
      var history = Lizzie.board.getHistory();
      var selected = history.getCurrentHistoryNode();
      engine.saveAllGames();
      assertSame(history, Lizzie.board.getHistory());
      assertSame(selected, history.getCurrentHistoryNode());
      assertEquals(9, featurecat.lizzie.rules.Board.boardWidth);
      assertEquals("B+R", history.getGameInfo().getResult());
    });
    ((java.util.concurrent.CompletableFuture<?>) field(engine, "allGamesSave")).get(10, TimeUnit.SECONDS);
    Path dir = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"));
    String saved = Files.readString(dir.resolve("1_first_Contributed_VS_Contributed(W+2.5).sgf"));
    for (String property : List.of("SZ[19]", "PB[Contributed]", "PW[Contributed]", "KM[7.5]",
        "RE[W+2.5]", ";B[dp]", ";W[pd]")) assertTrue(saved.contains(property), saved);
    assertFalse(saved.contains("unrelated"));
    assertTrue(games(engine).get(0).saved);
  }

  private static void verifyStalledShare(Path work) throws Exception {
    var workers = resultWorkers("SHARED_RESULT_READS");
    var release = new CountDownLatch(1);
    java.util.concurrent.CompletableFuture<?> remoteBatch;
    Path remoteTarget;
    try {
      occupyResultWorkers(workers, release);
      // Confirm that the blocked pool actually serves external SSH before starting a local engine.
      Path share = Files.createTempDirectory(work, "blocked-share-");
      Path remote = Files.writeString(share.resolve("remote.sgf"), "(;RE[B+R])");
      startResultRead(resultReadCommand(share, true, "remote", "Remote", false, remote));
      await(() -> !Lizzie.frame.isContributing && !workers.getQueue().isEmpty());
      var remoteEngine = Lizzie.frame.contributeEngine;
      SwingUtilities.invokeAndWait(remoteEngine::saveAllGames);
      remoteBatch = (java.util.concurrent.CompletableFuture<?>) field(remoteEngine, "allGamesSave");
      remoteTarget = work.resolve("ContributeGames").resolve((String) field(remoteEngine, "timeStamp"))
          .resolve("1_remote_Remote_VS_Remote(B+R).sgf");
      Path local = Files.createTempDirectory(work, "healthy-local-");
      Path result = Files.writeString(local.resolve("local.sgf"), "(;RE[W+R])");
      startResultRead(resultReadCommand(local, false, "local", "Local", false, result));
      var engine = Lizzie.frame.contributeEngine;
      await(() -> !Lizzie.frame.isContributing);
      SwingUtilities.invokeAndWait(engine::saveAllGames);
      ((java.util.concurrent.CompletableFuture<?>) field(engine, "allGamesSave")).get(20, TimeUnit.SECONDS);
      Path dir = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"));
      assertFalse(remoteBatch.isDone(), "a stalled SSH save must leave the local writer available");
      assertEquals("W+R", games(engine).get(0).gameResult);
      assertEquals("W+R", SGFParser.parseResult(Files.readString(dir.resolve("1_local_Local_VS_Local(W+R).sgf"))));
    } finally {
      release.countDown();
    }
    remoteBatch.get(10, TimeUnit.SECONDS);
    assertEquals("B+R", SGFParser.parseResult(Files.readString(remoteTarget)));
  }

  private static ThreadPoolExecutor resultWorkers(String name) throws Exception {
    var field = featurecat.lizzie.analysis.ContributeEngine.class.getDeclaredField(name);
    field.setAccessible(true);
    return (ThreadPoolExecutor) field.get(null);
  }

  private static void occupyResultWorkers(ThreadPoolExecutor workers, CountDownLatch release)
      throws InterruptedException {
    var entered = new CountDownLatch(workers.getCorePoolSize());
    for (int i = 0; i < workers.getCorePoolSize(); i++) {
      workers.submit(() -> {
        entered.countDown();
        return release.await(30, TimeUnit.SECONDS);
      });
    }
    assertTrue(entered.await(10, TimeUnit.SECONDS));
  }

  // One more finish than the former two running and 64 queued reads.
  private static final int RESULT_BURST_GAMES = 67;

  private static void verifyResultTimeout(Path work) throws Exception {
    Path run = start(work, "complete-stdout", true);
    var engine = Lizzie.frame.contributeEngine;
    var workers = resultWorkers("LOCAL_RESULT_READS");
    var release = new CountDownLatch(1);
    try {
      occupyResultWorkers(workers, release);
      Files.createFile(run.resolve("release"));
      await(() -> !workers.getQueue().isEmpty());
      java.util.concurrent.CompletableFuture<?> result;
      synchronized (engine) {
        result = (java.util.concurrent.CompletableFuture<?>) field(games(engine).get(0), "pendingResult");
      }
      assertEquals("", result.get(15, TimeUnit.SECONDS));
      assertTrue(workers.getQueue().isEmpty(), "expired read must be removed while workers are held");
    } finally {
      release.countDown();
    }
  }

  private static void verifyResultBurst(Path work) throws Exception {
    var workers = resultWorkers("LOCAL_RESULT_READS");
    var release = new CountDownLatch(1);
    featurecat.lizzie.analysis.ContributeEngine engine;
    try {
      occupyResultWorkers(workers, release);
      SwingUtilities.invokeAndWait(() -> Lizzie.config.contributeAutoSave = true);
      start(work, "result-burst", true);
      engine = Lizzie.frame.contributeEngine;
      await(() -> {
        synchronized (engine) {
          return games(engine).size() == RESULT_BURST_GAMES
              && games(engine).get(RESULT_BURST_GAMES - 1).complete;
        }
      });
    } finally {
      release.countDown();
    }
    SgfSaveTestSupport.awaitPending();
    Path directory = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"));
    for (int i = 0; i < RESULT_BURST_GAMES; i++) {
      String result = "W+" + i + ".5";
      String prefix = (i + 1) + "_burst" + i + "_game_VS_game";
      Path saved = directory.resolve(prefix + "(" + result + ").sgf");
      assertFalse(Files.exists(directory.resolve(prefix + "().sgf")), prefix);
      assertEquals(result, SGFParser.parseResult(Files.readString(saved)));
    }
  }

  private enum DelayedResult { RESTART, STOP, REPLACE_HISTORY, EDIT_RESULT }

  private static void verifyDelayedResult(Path work, DelayedResult scenario) throws Exception {
    // Occupy the actual result workers to hold a lookup without depending on network timing.
    var workers = resultWorkers(
        scenario == DelayedResult.RESTART ? "LOCAL_RESULT_READS" : "SHARED_RESULT_READS");
    var release = new CountDownLatch(1);
    Path run = Files.createTempDirectory(work, "delayed-read-");
    Path sgf = Files.writeString(run.resolve("delayed.sgf"), "(;SZ[19]RE[W+2.5])");
    String command = scenario == DelayedResult.RESTART ? command(run, "result-restart")
        : resultReadCommand(run, true, "delayed", "Fixture", false, sgf);
    featurecat.lizzie.analysis.ContributeEngine engine;
    java.util.concurrent.CompletableFuture<?> batch;
    try {
      occupyResultWorkers(workers, release);
      startResultRead(command);
      engine = Lizzie.frame.contributeEngine;
      if (scenario == DelayedResult.RESTART) {
        await(() -> !workers.getQueue().isEmpty());
        Files.createFile(run.resolve("release"));
        waitFile(run.resolve("restarted"));
        assertEquals(2, launches(run).size());
      } else {
        await(() -> !Lizzie.frame.isContributing);
      }
      SwingUtilities.invokeAndWait(() -> {
        assertTrue(games(engine).get(0).complete);
        assertFalse(workers.getQueue().isEmpty(), "lookup should still be queued");
        if (scenario == DelayedResult.RESTART) {
          engine.setGameToBoard(games(engine).get(1), 1, false);
          engine.setGameToBoard(games(engine).get(0), 0, false);
        }
        Lizzie.board.getHistory().getStart().getData().comment = "Captured before result";
        engine.saveAllGames();
        Lizzie.board.getHistory().getStart().getData().comment = "Edited after capture";
        assertFalse(SgfSaveCoordinator.pendingSaves().isDone());
        if (scenario == DelayedResult.STOP) Lizzie.frame.closeContributeEngine();
        if (scenario == DelayedResult.REPLACE_HISTORY)
          Lizzie.board.setHistory(SGFParser.parseSgf("(;SZ[19])", true));
        if (scenario == DelayedResult.EDIT_RESULT)
          Lizzie.board.getHistory().getGameInfo().setResult("B+R");
      });
      batch = (java.util.concurrent.CompletableFuture<?>) field(engine, "allGamesSave");
      if (scenario == DelayedResult.STOP) {
        Path local = run.resolve("while-share-is-pending.sgf");
        SwingUtilities.invokeAndWait(() -> {
          LizzieFrame.curFile = local.toFile();
          Lizzie.config.showReplaceFileHint = false;
          Lizzie.frame.saveOriFile();
        });
        await(() -> Files.isRegularFile(local));
        assertTrue(Files.readString(local).contains("Edited after capture"));
        assertFalse(batch.isDone(), "the independent save must commit before the lookup settles");
      }
    } finally {
      release.countDown();
    }
    batch.get(10, TimeUnit.SECONDS);
    Path saved = work.resolve("ContributeGames").resolve((String) field(engine, "timeStamp"))
        .resolve("1_delayed_Fixture_VS_Fixture(W+2.5).sgf");
    String sgfText = Files.readString(saved);
    assertEquals("W+2.5", SGFParser.parseResult(sgfText));
    assertTrue(sgfText.contains("Captured before result"));
    assertFalse(sgfText.contains("Edited after capture"));
    SwingUtilities.invokeAndWait(() -> {
      var game = games(engine).get(0);
      assertEquals(scenario == DelayedResult.STOP ? "" : "W+2.5", game.gameResult);
      assertEquals(scenario != DelayedResult.STOP, game.saved);
    });
    if (scenario != DelayedResult.STOP) {
      Path regularSave = run.resolve("main-window.sgf");
      SwingUtilities.invokeAndWait(() -> {
        LizzieFrame.curFile = regularSave.toFile();
        Lizzie.config.showReplaceFileHint = false;
        Lizzie.frame.saveOriFile();
      });
      SgfSaveTestSupport.awaitPending();
      String expected = switch (scenario) {
        case RESTART -> "W+2.5";
        case REPLACE_HISTORY -> "";
        case EDIT_RESULT -> "B+R";
        case STOP -> throw new AssertionError();
      };
      assertEquals(expected, SGFParser.parseResult(Files.readString(regularSave)));
    }
  }

  private static void verifyMissingContributionFile(
      Path work, featurecat.lizzie.analysis.ContributeEngine engine, String gameId, String player)
      throws Exception {
    SwingUtilities.invokeAndWait(engine::saveAllGames);
    await(() -> notification() != null);
    SwingUtilities.invokeAndWait(() -> notification().dispose());
    SgfSaveTestSupport.awaitPending();
    Path saved;
    try (var files = Files.walk(work.resolve("ContributeGames"))) {
      saved = files.filter(Files::isRegularFile).filter(path -> {
        String name = path.getFileName().toString();
        return name.contains(gameId) && name.contains(player) && name.endsWith(".sgf");
      }).findFirst().orElseThrow();
    }
    Path unresolved = saved.resolveSibling("4_unfinished_" + player + "_VS_" + player + "().sgf");
    String unresolvedSgf = Files.readString(unresolved);
    assertEquals("", featurecat.lizzie.rules.SGFParser.parseResult(unresolvedSgf));
    String savedSgf = Files.readString(saved);
    assertTrue(savedSgf.contains("PB[" + player + "]"));
    assertTrue(savedSgf.contains("RE[B+R]"), savedSgf);
    SwingUtilities.invokeAndWait(() -> Lizzie.frame.closeContributeEngine());
    Files.delete(saved);
    assertFalse(Lizzie.frame.openFileAsync(saved.toFile(), true, false).get(5, TimeUnit.SECONDS));
    SwingUtilities.invokeAndWait(() -> {
      for (Window window : Window.getWindows()) if (window instanceof JDialog) window.dispose();
    });
  }

  private static void verifyLateTail(Path work) throws Exception {
    Path run = start(work, "late-tail", true);
    var engine = Lizzie.frame.contributeEngine;
    var launch = field(engine, "active");
    var attempt = (EngineStartupDiagnostics.Attempt) field(launch, "diagnostic");
    var lifecycle = (ScheduledExecutorService) field(engine, "lifecycle");
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var poll = lifecycle.submit(() -> {
      entered.countDown();
      return resume.await(20, TimeUnit.SECONDS);
    });
    try {
      assertTrue(entered.await(10, TimeUnit.SECONDS));
      Files.writeString(run.resolve("close-stdout"), "");
      await(() -> {
        synchronized (engine) { return (boolean) field(launch, "stdoutEnded"); }
      });
      // Both reader threads run while the owner's first finishWhenDrained is still queued.
      assertFalse(resume.await(EngineStartupDiagnostics.Policy.production().deadlineMillis() + 100,
          TimeUnit.MILLISECONDS));
      Files.writeString(run.resolve("release"), "");
      await(() -> {
        synchronized (engine) { return (boolean) field(launch, "stderrEnded"); }
      });
      SwingUtilities.invokeAndWait(() -> {
        assertEquals(0, engine.watchingGameIndex, "the active owner still displays late game data");
        assertEquals(2, games(engine).get(0).moveList.size());
        assertNull(notification(), "late exit text cannot announce success");
      });
      assertNull(attempt.snapshot());
    } finally {
      resume.countDown();
    }
    assertTrue(poll.get(10, TimeUnit.SECONDS));
    await(() -> {
      synchronized (engine) { return (boolean) field(launch, "terminal"); }
    });
    assertNotNull(attempt.snapshot(), "late startup or clean-exit text cannot suppress the failure");
    var record = attempt.snapshot().toJson();
    assertEquals("partial", record.getString("collectionState"));
    assertEquals("timeout", record.getJSONObject("sources").getJSONObject("process-tail")
        .getString("terminalReason"));
    assertEquals("early contribution stdout", record.getString("stdout"));
    assertEquals("", record.getString("stderr"));
    assertFalse(record.getString("originalError").contains("late contribution"));
    verifyFailure(run, 4, null);
  }

  private static JSONObject candidate(int order, String point, int visits) {
    return new JSONObject()
        .put("order", order).put("move", point).put("visits", visits).put("winrate", 0.5)
        .put("lcb", 0.4).put("prior", 0.1).put("scoreLead", 1.0).put("scoreStdev", 2.0)
        .put("pv", new org.json.JSONArray(List.of(point)));
  }

  private static String resultReadCommand(
      Path run, boolean ssh, String gameId, String player, boolean malformed, Path reportedSgf)
      throws IOException {
    JSONObject candidate = candidate(0, "Q16", 24);
    JSONObject game = gameOutput().put("gameId", gameId).put("blackPlayer", player)
        .put("whitePlayer", player).put("moveInfos", new org.json.JSONArray().put(candidate))
        .put("ownership", new org.json.JSONArray(malformed
            ? List.of(0.25, INVALID_OWNERSHIP) : java.util.Collections.nCopies(19 * 19, 0.25)));
    if (malformed) game.getJSONObject("rules").put("suicide", INVALID_RULE);
    var lines = new java.util.ArrayList<>(List.of(
        game.toString(),
        "2026-12-02 00:00:00+0000: Finished game 7 " + (ssh ? "(training)" : "(rating)")
            + ", uploaded sgf " + reportedSgf + (ssh ? " and training data fixture.npz" : "")));
    Path outside = Files.createTempDirectory(run.getParent(), "other games ");
    for (boolean absolute : List.of(true, false)) {
      String outsideId = absolute ? "absolute" : "relative";
      Path sgf = Files.writeString(outside.resolve(outsideId + ".sgf"), "(;SZ[19]RE[W+R])");
      lines.add(game.put("gameId", outsideId).toString());
      lines.add("Finished game 8 (rating), uploaded sgf " + (absolute ? sgf : run.relativize(sgf)));
    }
    Path noResult = Files.writeString(run.resolve("unfinished.sgf"), "(;GM[1]C[text RE[B+R\\]])");
    lines.add(game.put("gameId", "unfinished").toString());
    lines.add("Finished game 9 (rating), uploaded sgf " + noResult);
    lines.add("All cleaned up, quitting");
    return replayCommand(run, ssh, lines);
  }

  private static String replayCommand(Path run, boolean ssh, List<String> lines) throws IOException {
    Files.write(run.resolve("engine-output.txt"), lines);
    // The executable name selects the real disclosure policy. Its only job is to replay stdout.
    String name = ssh ? "ssh" : "local-engine";
    if (OsPlatform.isWindows()) {
      Path launcher = Files.copy(Path.of(System.getenv("SystemRoot"), "System32", "cmd.exe"),
          run.resolve(name + ".exe"));
      return quote(launcher.toString()) + " /d /c type engine-output.txt";
    }
    // A multicall cat selects its operation from argv[0], so invoke it under its own name.
    Path launcher = Files.writeString(run.resolve(name), "#!/bin/sh\nexec /bin/cat engine-output.txt\n");
    assertTrue(launcher.toFile().setExecutable(true));
    return quote(launcher.toString());
  }

  private static String command(Path run, String mode) {
    return quote(
            Path.of(
                    System.getProperty("java.home"),
                    "bin",
                    "java" + (System.getProperty("os.name").startsWith("Windows") ? ".exe" : ""))
                .toString())
        + " -cp "
        + quote(System.getProperty("java.class.path"))
        + " "
        + ContributeStartupDesktopTest.class.getName()
        + " engine-child "
        + quote(run.toString())
        + " "
        + mode;
  }

  private static void verifyFailure(Path run, int count, String key) throws Exception {
    await(() -> failureWindow() != null);
    EngineFailedMessage dialog = failureWindow();
    await(
        () ->
            bound(dialog) != null
                && bound(dialog).snapshot() != null
                && !bound(dialog)
                    .snapshot()
                    .toJson()
                    .getString("collectionState")
                    .equals("collecting"));
    await(() -> displayed(dialog) == bound(dialog).snapshot());
    assertEquals(count, launches(run).size(), "Observed child launches");
    assertFalse(Lizzie.frame.isContributing);
    assertEquals(Lizzie.resourceBundle.getString("Menu.noEngine"), Menu.engineMenu.getText());
    assertEquals(
        1,
        java.util.Arrays.stream(Window.getWindows())
            .filter(w -> w instanceof EngineFailedMessage && w.isShowing())
            .count());
    featurecat.lizzie.analysis.EngineStartupDiagnostic diagnostic = displayed(dialog);
    JSONObject json = diagnostic.toJson();
    if (key != null)
      assertEquals(Lizzie.resourceBundle.getString(key), json.getString("originalError"));
    String shared = diagnostic.shareText();
    assertFalse(shared.contains("fixture-password"));
    assertFalse(shared.contains("fixture-token"));
    assertFalse(shared.contains("fixture-user"));
    SwingUtilities.invokeAndWait(
        () -> {
          String visible = text(dialog);
          if (key != null) assertTrue(visible.contains(Lizzie.resourceBundle.getString(key)));
          assertFalse(visible.contains("fixture-password"));
          assertFalse(visible.contains("fixture-token"));
          assertFalse(visible.contains("fixture-user"));
          assertFalse(button(Lizzie.frame.contributeView, "ContributeView.btnPause").isEnabled());
          assertFalse(
              button(Lizzie.frame.contributeView, "ContributeView.btnSlowShutdown").isVisible());
          assertFalse(
              button(Lizzie.frame.contributeView, "ContributeView.btnForceShutdown").isVisible());
          assertTrue(
              button(Lizzie.frame.contributeView, "ContributeView.btnCloseView").isVisible());
        });
    var runtime = featurecat.lizzie.logging.LoggingRuntime.current().orElseThrow();
    var request =
        new featurecat.lizzie.logging.DiagnosticBundleRequest(
            runtime,
            java.util.Set.of(),
            false,
            false,
            new JSONObject(),
            null,
            null,
            "test",
            "unknown",
            diagnostic);
    Path zip =
        new featurecat.lizzie.logging.DiagnosticBundleExporter(run.resolve("exports"))
            .export(request);
    boolean event = false;
    try (var archive = new java.util.zip.ZipFile(zip.toFile())) {
      JSONObject exported =
          new JSONObject(
              new String(
                  archive
                      .getInputStream(archive.getEntry("snapshots/engine-startup-failure.json"))
                      .readAllBytes(),
                  java.nio.charset.StandardCharsets.UTF_8));
      assertEquals("available", exported.getString("status"));
      assertEquals(
          diagnostic.attemptId(), exported.getJSONObject("failure").getString("attemptId"));
      if (key != null)
        assertEquals(
            json.getString("originalError"),
            exported.getJSONObject("failure").getString("originalError"));
      else assertFalse(exported.getJSONObject("failure").getString("originalError").isBlank());
      var entries = archive.entries();
      while (entries.hasMoreElements()) {
        var entry = entries.nextElement();
        String content =
            new String(
                archive.getInputStream(entry).readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(content.contains("fixture-password"), entry.getName());
        assertFalse(content.contains("fixture-token"), entry.getName());
        assertFalse(content.contains("fixture-user"), entry.getName());
        event |=
            entry.getName().startsWith("logs/")
                && content.contains("startup-failed")
                && content.contains(diagnostic.attemptId());
      }
    }
    assertTrue(event, "Exported startup-failed event must identify the displayed attempt");
    Files.writeString(run.resolve("diagnostic.json"), shared);
  }

  static javax.swing.JButton button(java.awt.Container root, String key) {
    String label = Lizzie.resourceBundle.getString(key);
    var pending = new java.util.ArrayDeque<java.awt.Component>();
    pending.add(root);
    while (!pending.isEmpty()) {
      var component = pending.removeFirst();
      if (component instanceof javax.swing.JButton button && label.equals(button.getText()))
        return button;
      if (component instanceof java.awt.Container container)
        pending.addAll(List.of(container.getComponents()));
    }
    throw new AssertionError("Missing button " + key);
  }

  private static String text(java.awt.Component component) {
    String value = component instanceof javax.swing.text.JTextComponent t ? t.getText() : "";
    if (component instanceof java.awt.Container container)
      for (var child : container.getComponents()) value += text(child);
    return value;
  }

  private static featurecat.lizzie.analysis.EngineStartupDiagnostics.Attempt bound(
      EngineFailedMessage dialog) {
    return (featurecat.lizzie.analysis.EngineStartupDiagnostics.Attempt)
        field(dialog, "boundAttempt");
  }

  private static featurecat.lizzie.analysis.EngineStartupDiagnostic displayed(
      EngineFailedMessage dialog) {
    return (featurecat.lizzie.analysis.EngineStartupDiagnostic)
        field(dialog, "displayedDiagnostic");
  }

  private static Object field(Object owner, String name) {
    try {
      var field = owner.getClass().getDeclaredField(name);
      field.setAccessible(true);
      return field.get(owner);
    } catch (Exception error) {
      throw new AssertionError(error);
    }
  }

  private static List<String> launches(Path run) {
    try {
      return Files.readAllLines(run.resolve("launches.txt"));
    } catch (Exception error) {
      throw new AssertionError(error);
    }
  }

  private static JDialog notification() {
    for (Window window : Window.getWindows())
      if (window instanceof HtmlMessage dialog && dialog.isShowing()) return dialog;
    return null;
  }

  static EngineFailedMessage failureWindow() {
    for (Window window : Window.getWindows())
      if (window instanceof EngineFailedMessage dialog && dialog.isShowing()) return dialog;
    return null;
  }

  static String quote(String value) {
    return "\"" + value + "\"";
  }

  static void waitFile(Path file) throws Exception {
    await(() -> Files.exists(file));
  }

  static void await(BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(20);
    assertTrue(condition.getAsBoolean(), "Timed out awaiting production behavior");
  }
}
