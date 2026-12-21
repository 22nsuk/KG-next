package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.logging.DiagnosticModule;
import featurecat.lizzie.logging.LoggingRuntime;
import featurecat.lizzie.logging.LoggingSettings;
import featurecat.lizzie.logging.SharedDiagnosticLogs;
import featurecat.lizzie.logging.WorkDirectoryResolution;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.rules.Zobrist;
import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class HumanSlAnalysisRunnerTest {
  private static final int BOARD_SIZE = 3;
  private static final int BOARD_AREA = BOARD_SIZE * BOARD_SIZE;

  @TempDir Path launchDirectory;
  private List<String> fakeCommand;

  @BeforeEach
  void prepareFakeExecutable() throws IOException {
    // ProcessStarter supplies the fake process, but launch preparation still resolves this path.
    Path executable = Files.createFile(launchDirectory.resolve("fake-katago"));
    fakeCommand = List.of(executable.toAbsolutePath().toString(), "analysis");
  }

  @AfterEach
  void assertNoCompanionProcessRemains() {
    assertEquals(0, AnalysisResourceCoordinator.activeLocalComputeProcessCount());
    assertEquals(0, AnalysisResourceCoordinator.rawLocalComputeProcessCountForTesting());
  }

  @ParameterizedTest
  @CsvSource({"ssh,true", "plink.exe,true", "local-engine,false"})
  void coachLaunchSharesCommandDetailsOnlyForLocalEngines(String launcher, boolean ssh)
      throws Exception {
    Path tools = Files.createDirectory(launchDirectory.resolve("coach tools"));
    Path executable = Files.createFile(tools.resolve(launcher));
    String account = "CoachAccount7Q@coach.example.invalid";
    String argument = "CoachArgument8R";
    String model = "CoachModel9S.bin.gz";
    String error = "CoachOutput4V";
    List<String> parts =
        HumanSlAnalysisRunner.buildHumanSlCommand(
            "\"" + executable + "\" " + account + " " + argument + " katago gtp -model " + model,
            launchDirectory.resolve("human.bin.gz"));
    LoggingRuntime.resetForTests();
    try (TestEnvironment env = TestEnvironment.open()) {
      LoggingRuntime runtime =
          LoggingRuntime.initialize(new WorkDirectoryResolution(launchDirectory, List.of()));
      runtime.applySettings(
          LoggingSettings.defaults()
              .withDiagnosticsEnabled(true)
              .withDiagnosticModules(EnumSet.of(DiagnosticModule.ENGINE)));
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(
              parts,
              builder -> {
                assertTrue(
                    builder.command().containsAll(List.of(account, argument, "analysis", model)));
                return new FakeProcess(
                    request ->
                        new JSONObject().put("id", request.getString("id")).put("error", error));
              })) {
        assertTrue(runner.start(), runner::getUnavailableReason);
        assertFalse(
            runner.verifyReady(history.getCurrentHistoryNode(), "rank_3k", Duration.ofSeconds(5)));
        assertTrue(runner.getUnavailableReason().contains(error), runner::getUnavailableReason);
      }
      if (ssh) {
        SharedDiagnosticLogs.assertAppAndBundle(
            runtime, "engine event=process-started", account, argument, model, error);
      } else {
        SharedDiagnosticLogs.assertAppAndBundle(runtime, argument, error);
      }
    } finally {
      LoggingRuntime.resetForTests();
    }
  }

  @Test
  void bundledLaunchUsesOneEightThreadedPosition() throws Exception {
    Properties effective = bundledLaunchConfiguration();
    assertEquals("1", effective.getProperty("numAnalysisThreads"));
    assertEquals("8", effective.getProperty("numSearchThreadsPerAnalysisThread"));
    assertEquals("8", effective.getProperty("nnMaxBatchSize"));
  }

  private Properties bundledLaunchConfiguration() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      Lizzie.config = ConfigTestHelper.createForTests(launchDirectory);
      Path engine = launchDirectory.resolve("engines/katago/linux-x64-eigen/katago");
      Files.createDirectories(engine.getParent());
      Files.write(engine, new byte[0]);
      Path human = launchDirectory.resolve("human.bin.gz");
      // Values the HumanSL launch profile must override, so the assertions see the overrides.
      Path config =
          Files.writeString(
              launchDirectory.resolve("analysis.cfg"),
              "numAnalysisThreads = 4\n"
                  + "numSearchThreads = 6\n"
                  + "numSearchThreadsPerAnalysisThread = 2\n"
                  + "nnMaxBatchSize = 32\n"
                  + "nnCacheSizePowerOfTwo = 18\n");
      String command =
          String.join(
              " ",
              quoted(engine.toAbsolutePath().toString()),
              "analysis",
              "-model",
              quoted(human.toAbsolutePath().toString()),
              "-config",
              quoted(config.toString()),
              "-override-config",
              quoted("logDir=" + launchDirectory.resolve("engine-logs")));
      List<String> parts = HumanSlAnalysisRunner.buildHumanSlCommand(command, human);
      java.util.concurrent.atomic.AtomicReference<List<String>> launched =
          new java.util.concurrent.atomic.AtomicReference<>();
      HumanSlAnalysisRunner.ProcessStarter starter =
          builder -> {
            launched.set(List.copyOf(builder.command()));
            throw new IOException("controlled launch stop");
          };
      try (HumanSlAnalysisRunner runner = new HumanSlAnalysisRunner(parts, starter)) {
        assertFalse(runner.start());
        assertTrue(launched.get() != null, runner.getUnavailableReason());
      }
      List<String> launch = launched.get();
      Properties effective = new Properties();
      try (var reader =
          Files.newBufferedReader(Path.of(launch.get(launch.indexOf("-config") + 1)))) {
        effective.load(reader);
      }
      effective.putAll(KataGoCommandSpec.parse(launch).effectiveOverrides());
      assertTrue(effective.containsKey("homeDataDir"), "Bundled runtime setup must be retained");
      assertEquals("", effective.getProperty("numSearchThreads"));
      assertEquals("20", effective.getProperty("nnCacheSizePowerOfTwo"));
      assertTrue(effective.getProperty("logDir").endsWith("engine-logs"));
      assertEquals(engine.toAbsolutePath().toString(), launch.get(0));
      assertEquals(
          human.toAbsolutePath().toString(), launch.get(launch.indexOf("-human-model") + 1));
      return effective;
    }
  }

  private static String quoted(String argument) {
    return "\"" + argument + "\"";
  }

  @Test
  void closeWaitsUntilTheCompanionProcessHasActuallyExited() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      DelayedExitProcess process =
          new DelayedExitProcess(request -> new JSONObject().put("id", request.optString("id")));
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(fakeCommand, ignored -> process)) {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
          assertTrue(runner.start());
          Future<?> closed = worker.submit(runner::close);
          assertTrue(process.destroyRequested.await(1, TimeUnit.SECONDS));
          assertTrue(process.waitForEntered.await(1, TimeUnit.SECONDS));
          assertFalse(closed.isDone(), "close must not return while the child is still alive");

          process.allowExit.countDown();
          closed.get(1, TimeUnit.SECONDS);
          assertFalse(process.isAlive());
        } finally {
          process.allowExit.countDown();
          shutdownWorker(worker);
        }
      }
    }
  }

  @Test
  void restartWaitsForTheCancelledCompanionToActuallyExit() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      DelayedExitProcess first =
          new DelayedExitProcess(request -> new JSONObject().put("id", request.optString("id")));
      FakeProcess replacement =
          new FakeProcess(request -> new JSONObject().put("id", request.optString("id")));
      AtomicInteger launches = new AtomicInteger();
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(
              fakeCommand, ignored -> launches.getAndIncrement() == 0 ? first : replacement)) {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
          assertTrue(runner.start());
          runner.cancelActiveRequests();
          assertTrue(first.destroyRequested.await(1, TimeUnit.SECONDS));
          Future<Boolean> restarted = worker.submit(runner::start);
          assertTrue(first.waitForEntered.await(1, TimeUnit.SECONDS));
          assertFalse(restarted.isDone(), "replacement must wait for the old OS process");
          assertEquals(1, launches.get(), "a second process must not overlap the terminating one");

          first.allowExit.countDown();
          assertTrue(restarted.get(1, TimeUnit.SECONDS));
          assertFalse(first.isAlive());
          assertEquals(2, launches.get());
        } finally {
          first.allowExit.countDown();
          shutdownWorker(worker);
        }
      }
      assertFalse(replacement.isAlive());
    }
  }

  @Test
  void buildHumanSlCommand_replacesGtpAndAddsHumanModel() {
    List<String> command =
        HumanSlAnalysisRunner.buildHumanSlCommand(
            "katago gtp -model main.bin.gz -config gtp.cfg", Path.of("human.bin.gz"));

    assertEquals("analysis", command.get(1));
    assertTrue(command.contains("-human-model"));
    assertTrue(command.get(command.indexOf("-human-model") + 1).endsWith("human.bin.gz"));
  }

  @Test
  void buildHumanSlRequest_includesPolicyProfileAndPositionSettings() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);

      JSONObject request =
          HumanSlAnalysisRunner.buildHumanSlRequest(
              "humansl-1", history.getCurrentHistoryNode(), "rank_1d", 1);

      assertEquals("humansl-1", request.getString("id"));
      assertTrue(request.getBoolean("includePolicy"));
      assertEquals(1, request.getInt("maxVisits"));
      assertEquals(
          "rank_1d", request.getJSONObject("overrideSettings").getString("humanSLProfile"));
      assertFalse(request.getJSONObject("overrideSettings").getBoolean("ignorePreRootHistory"));
      assertEquals(
          0.5,
          request.getJSONObject("overrideSettings").getDouble("humanSLRootExploreProbWeightless"),
          0.0001);
      assertEquals(BOARD_SIZE, request.getInt("boardXSize"));
      assertEquals(BOARD_SIZE, request.getInt("boardYSize"));
    }
  }

  @ParameterizedTest
  @CsvSource({"B,aa", "W,''"})
  void coachReviewUsesEditedPlayerAtAnnotatedContinuation(String color, String point)
      throws Exception {
    try (var env = RulesLayerTestHarness.open()) {
      Lizzie.config.analysisSpecificRules = "";
      assertTrue(SGFParser.loadFromStringforedit(
          "(;SZ[5];" + color + "[" + point + "];PL[" + color + "]C[note])"));
      Board board = Lizzie.board;
      BoardHistoryNode move = board.getHistory().getStart().next().orElseThrow();
      board.moveToAnyPosition(move);
      assertEquals(color.equals("W"), move.getData().blackToPlay);
      Lizzie.leelaz.canAddPlayer = true;
      board.changeNextTurn();
      board.moveToAnyPosition(move.next().orElseThrow());
      BoardHistoryNode selected = board.getHistory().getCurrentHistoryNode();
      assertEquals("note", selected.getData().comment);
      assertEquals(color.equals("B"), selected.getData().blackToPlay);

      FakeProcess process = new FakeProcess(request -> new JSONObject()
          .put("id", request.getString("id"))
          .put("humanPolicy", new JSONObject().put("C3", 1.0))
          .put("moveInfos", new JSONArray().put(
              new JSONObject().put("move", "C3").put("order", 0).put("utility", 0.5))));
      try (var runner = new HumanSlAnalysisRunner(fakeCommand, ignored -> process)) {
        assertEquals("C3", runner.bestHumanMove(selected, "rank_3k", 10, 1, Duration.ofSeconds(5))
            .orElseThrow());
        assertEquals(color, process.sentRequests.get(1).getJSONArray("allowMoves")
            .getJSONObject(0).getString("player"));
        for (JSONObject sent : process.sentRequests) {
          assertEquals(List.of(), sent.getJSONArray("moves").toList(), sent::toString);
          assertEquals(color, sent.getString("initialPlayer"));
          if (point.isEmpty()) assertFalse(sent.has("initialStones"));
          else assertEquals(List.of(List.of(color, "A5")), sent.getJSONArray("initialStones").toList());
          assertEquals(List.of(0), sent.getJSONArray("analyzeTurns").toList());
        }
      }
    }
  }

  @Test
  void buildHumanSlRequest_appliesConfiguredRootSymmetryBudget() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);

      JSONObject request =
          HumanSlAnalysisRunner.buildHumanSlRequest(
              "humansl-pro", history.getCurrentHistoryNode(), "proyear_2023", 128, 2);

      assertEquals(128, request.getInt("maxVisits"));
      assertEquals(
          2, request.getJSONObject("overrideSettings").getInt("rootNumSymmetriesToSample"));
    }
  }

  @Test
  void buildHumanSlVerificationRequest_limitsRootToHumanCandidates() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);

      JSONObject request =
          HumanSlAnalysisRunner.buildHumanSlVerificationRequest(
              "humansl-verify",
              history.getCurrentHistoryNode(),
              "rank_7d",
              256,
              2,
              List.of("A3", "B2"));

      assertEquals(256, request.getInt("maxVisits"));
      assertEquals(
          2.0,
          request.getJSONObject("overrideSettings").getDouble("humanSLCpuctPermanent"),
          0.0001);
      assertEquals(
          0.8,
          request.getJSONObject("overrideSettings").getDouble("humanSLRootExploreProbWeightless"),
          0.0001);
      JSONObject allowance = request.getJSONArray("allowMoves").getJSONObject(0);
      assertEquals("B", allowance.getString("player"));
      assertEquals(1, allowance.getInt("untilDepth"));
      assertEquals(List.of("A3", "B2"), allowance.getJSONArray("moves").toList());
    }
  }

  @Test
  void adaptiveVerificationVisits_scalesWithMeasuredSpeedAndRemainingTime() {
    assertEquals(
        88,
        HumanSlAnalysisRunner.adaptiveVerificationVisits(
            64, Duration.ofMillis(3_500).toNanos(), Duration.ofMillis(6_150).toNanos()));
    assertEquals(
        4_096,
        HumanSlAnalysisRunner.adaptiveVerificationVisits(
            64, Duration.ofMillis(100).toNanos(), Duration.ofSeconds(9).toNanos()));
    assertEquals(
        64,
        HumanSlAnalysisRunner.adaptiveVerificationVisits(
            64, Duration.ofSeconds(7).toNanos(), Duration.ofSeconds(3).toNanos()));
    assertEquals(
        64,
        HumanSlAnalysisRunner.adaptiveVerificationVisits(
            64, Duration.ofSeconds(4).toNanos(), Duration.ofMillis(900).toNanos()));
  }

  @Test
  void eliteProfilesUseSpareTimeEvenWhenShallowCandidatesLookStable() {
    assertTrue(HumanSlAnalysisRunner.shouldAdaptivelyDeepen("rank_7d", false));
    assertTrue(HumanSlAnalysisRunner.shouldAdaptivelyDeepen("rank_9d", false));
    assertTrue(HumanSlAnalysisRunner.shouldAdaptivelyDeepen("proyear_2023", false));
    assertTrue(HumanSlAnalysisRunner.shouldAdaptivelyDeepen("rank_3k", true));
    assertFalse(HumanSlAnalysisRunner.shouldAdaptivelyDeepen("rank_3k", false));
  }

  @Test
  void samplePolicyMove_samplesByProbabilityAndCanExcludePass() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      JSONArray pairPolicy =
          new JSONArray()
              .put(new JSONArray().put("A3").put(0.25))
              .put(new JSONArray().put("B2").put(0.75))
              .put(new JSONArray().put("pass").put(100.0));
      assertEquals(
          "A3",
          HumanSlAnalysisRunner.samplePolicyMove(pairPolicy, BOARD_SIZE, BOARD_SIZE, 0.20, false));
      assertEquals(
          "B2",
          HumanSlAnalysisRunner.samplePolicyMove(pairPolicy, BOARD_SIZE, BOARD_SIZE, 0.30, false));
      assertEquals(
          "pass",
          HumanSlAnalysisRunner.samplePolicyMove(pairPolicy, BOARD_SIZE, BOARD_SIZE, 0.99, true));
    }
  }

  @Test
  void samplePolicyMove_numericPolicyUsesKatagoRowMajorOrderAndFiltersOccupiedPoints()
      throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      Stone[] stones = stones(placement(0, 0, Stone.BLACK));
      JSONArray numericPolicy = new JSONArray();
      for (int i = 0; i < BOARD_AREA + 1; i++) {
        numericPolicy.put(0.0);
      }
      numericPolicy.put(0, 0.9);
      numericPolicy.put(1, 0.1);

      assertEquals(
          "B3",
          HumanSlAnalysisRunner.samplePolicyMove(
              numericPolicy, BOARD_SIZE, BOARD_SIZE, stones, 0.0, false));
    }
  }

  @Test
  void argmaxPolicyMove_picksHighestProbabilityForEachPolicyShape() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      JSONObject objectPolicy = new JSONObject().put("A3", 0.1).put("B2", 0.7).put("C1", 0.2);
      assertEquals(
          "B2", HumanSlAnalysisRunner.argmaxPolicyMove(objectPolicy, BOARD_SIZE, BOARD_SIZE));

      JSONArray pairPolicy =
          new JSONArray()
              .put(new JSONArray().put("A3").put(0.2))
              .put(new JSONArray().put("C1").put(0.8));
      assertEquals(
          "C1", HumanSlAnalysisRunner.argmaxPolicyMove(pairPolicy, BOARD_SIZE, BOARD_SIZE));

      JSONArray numericPolicy = new JSONArray();
      for (int i = 0; i < BOARD_AREA + 1; i++) {
        numericPolicy.put(0.0);
      }
      numericPolicy.put(Board.getIndex(0, 0), 0.9);
      assertEquals(
          "A3", HumanSlAnalysisRunner.argmaxPolicyMove(numericPolicy, BOARD_SIZE, BOARD_SIZE));

      JSONArray passPolicy = new JSONArray();
      for (int i = 0; i < BOARD_AREA + 1; i++) {
        passPolicy.put(0.0);
      }
      passPolicy.put(BOARD_AREA, 0.95);
      assertEquals(
          "pass", HumanSlAnalysisRunner.argmaxPolicyMove(passPolicy, BOARD_SIZE, BOARD_SIZE));
    }
  }

  @Test
  void bestHumanMove_ignoresSearchPassGuardBeforeEndgame() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      FakeProcess process =
          new FakeProcess(
              request -> {
                JSONObject policy = new JSONObject().put("A3", 0.1).put("B2", 0.8);
                if (request.has("allowMoves")) {
                  return new JSONObject()
                      .put("id", request.getString("id"))
                      .put("humanPolicy", policy)
                      .put(
                          "moveInfos",
                          new JSONArray()
                              .put(
                                  new JSONObject()
                                      .put("move", "B2")
                                      .put("order", 0)
                                      .put("utility", 0.50))
                              .put(
                                  new JSONObject()
                                      .put("move", "A3")
                                      .put("order", 1)
                                      .put("utility", 0.45)));
                }
                return new JSONObject()
                    .put("id", request.getString("id"))
                    .put("rootInfo", new JSONObject().put("humanPolicy", policy))
                    .put(
                        "moveInfos",
                        new JSONArray().put(new JSONObject().put("move", "pass").put("order", 0)));
              });
      HumanSlAnalysisRunner runner = new HumanSlAnalysisRunner(fakeCommand, ignored -> process);

      java.util.Optional<String> best =
          runner.bestHumanMove(history.getCurrentHistoryNode(), "rank_3k", Duration.ofSeconds(1));

      assertTrue(best.isPresent());
      assertFalse("pass".equals(best.get()));
      assertEquals(2, process.sentRequests.size());
      assertEquals(1, process.sentRequests.get(0).getInt("maxVisits"));
      assertEquals(64, process.sentRequests.get(1).getInt("maxVisits"));
      assertTrue(process.sentRequests.get(1).has("allowMoves"));
      assertFalse(process.sentRequests.get(0).has("maxTime"));
      assertFalse(
          process
              .sentRequests
              .get(0)
              .getJSONObject("overrideSettings")
              .getBoolean("ignorePreRootHistory"));
      runner.close();
    }
  }

  @Test
  void bestHumanMove_doesNotInventAMoveFromAnEmptyPolicy() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      JSONArray emptyPolicy = new JSONArray();
      for (int i = 0; i < BOARD_AREA + 1; i++) {
        emptyPolicy.put(0.0);
      }
      FakeProcess process =
          new FakeProcess(
              request ->
                  new JSONObject()
                      .put("id", request.getString("id"))
                      .put("humanPolicy", emptyPolicy)
                      .put("moveInfos", new JSONArray()));
      HumanSlAnalysisRunner runner = new HumanSlAnalysisRunner(fakeCommand, ignored -> process);

      java.util.Optional<String> best =
          runner.bestHumanMove(history.getCurrentHistoryNode(), "rank_3k", Duration.ofSeconds(1));

      assertTrue(best.isEmpty());
      runner.close();
    }
  }

  @Test
  void engineSearchBudget_reservesDeliveryTimeEvenForShortMoves() {
    assertEquals(8.1175, HumanSlAnalysisRunner.engineSearchSeconds(Duration.ofSeconds(10)), 0.0001);
    assertEquals(0.0425, HumanSlAnalysisRunner.engineSearchSeconds(Duration.ofMillis(100)), 0.0001);
    assertEquals(0.0, HumanSlAnalysisRunner.engineSearchSeconds(Duration.ZERO));
    assertEquals(0.0, HumanSlAnalysisRunner.engineSearchSeconds(Duration.ofSeconds(-1)));
  }

  @Test
  void deeperVerificationRejectsEmptyResultsWithoutInventingEvidence() {
    JSONObject previous =
        new JSONObject().put("moveInfos", new JSONArray().put(new JSONObject().put("move", "B2")));
    assertFalse(HumanSlAnalysisRunner.hasAtLeastVerificationEvidence(previous, new JSONObject()));
    assertTrue(HumanSlAnalysisRunner.hasAtLeastVerificationEvidence(previous, previous));
  }

  @Test
  void bestHumanMove_partialFirstVerificationKeepsOnlyVerifiedMoves() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      FakeProcess process =
          new FakeProcess(
              request -> {
                double maxTime = request.getJSONObject("overrideSettings").getDouble("maxTime");
                assertTrue(maxTime > 0.0 && maxTime < 10.0);
                assertFalse(request.has("maxTime"));
                JSONObject response =
                    new JSONObject()
                        .put("id", request.getString("id"))
                        .put("humanPolicy", new JSONObject().put("A3", 0.9).put("B2", 0.1));
                if (!request.has("allowMoves")) {
                  return response;
                }
                // Root visits alone do not reveal why search ended. A3 was not verified.
                return response
                    .put("rootInfo", new JSONObject().put("visits", 17))
                    .put(
                        "moveInfos",
                        new JSONArray()
                            .put(
                                new JSONObject()
                                    .put("move", "B2")
                                    .put("order", 0)
                                    .put("visits", 16)
                                    .put("utility", 0.5)));
              });
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(fakeCommand, ignored -> process)) {
        assertEquals(
            java.util.Optional.of("B2"),
            runner.bestHumanMove(
                history.getCurrentHistoryNode(), "rank_7d", Duration.ofSeconds(10)));
        assertEquals(3, process.sentRequests.size());
        assertTrue(process.isAlive());
        double policyTime =
            process.sentRequests.get(0).getJSONObject("overrideSettings").getDouble("maxTime");
        double verificationTime =
            process.sentRequests.get(1).getJSONObject("overrideSettings").getDouble("maxTime");
        assertTrue(verificationTime < policyTime);
      }
    }
  }

  @Test
  void bestHumanMove_timeLimitedVerificationDoesNotFallBackToRawPolicy() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      FakeProcess process =
          new FakeProcess(
              request ->
                  new JSONObject()
                      .put("id", request.getString("id"))
                      .put("humanPolicy", new JSONObject().put("A3", 1.0))
                      .put("rootInfo", new JSONObject().put("visits", 1))
                      .put("moveInfos", new JSONArray()));
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(fakeCommand, ignored -> process)) {
        assertTrue(
            runner
                .bestHumanMove(history.getCurrentHistoryNode(), "rank_7d", Duration.ofSeconds(10))
                .isEmpty());
        assertEquals(3, process.sentRequests.size());
      }
    }
  }

  @Test
  void weightlessRootVisitsDoNotSuppressDeeperSearch() throws Exception {
    assertWeightlessSearchResult(33, 96, "A3");
  }

  @Test
  void timeLimitedDeeperSearchDoesNotReplaceMoreVerifiedEvidence() throws Exception {
    assertWeightlessSearchResult(2, 2, "B2");
  }

  @Test
  void moreWeightlessChildEvidenceIsKeptEvenWithFewerRootVisits() throws Exception {
    assertWeightlessSearchResult(2, 96, "A3");
  }

  private void assertWeightlessSearchResult(
      int deeperRootVisits, int deeperChildVisits, String expectedMove) throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      FakeProcess process =
          new FakeProcess(
              request -> {
                boolean deep = request.optInt("maxVisits") > 64;
                return new JSONObject()
                    .put("id", request.getString("id"))
                    .put("humanPolicy", new JSONObject().put("A3", 0.5).put("B2", 0.5))
                    .put("rootInfo", new JSONObject().put("visits", deep ? deeperRootVisits : 17))
                    .put(
                        "moveInfos",
                        new JSONArray()
                            .put(
                                new JSONObject()
                                    .put("move", deep ? "A3" : "B2")
                                    .put("order", 0)
                                    .put("visits", deep ? deeperChildVisits : 64)
                                    .put("utility", 0.5)));
              });
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(fakeCommand, ignored -> process)) {
        assertEquals(
            java.util.Optional.of(expectedMove),
            runner.bestHumanMove(
                history.getCurrentHistoryNode(), "rank_7d", Duration.ofSeconds(10)));
        assertEquals(3, process.sentRequests.size());
        assertEquals(64, process.sentRequests.get(1).getInt("maxVisits"));
        assertTrue(process.sentRequests.get(2).getInt("maxVisits") > 64);
        assertTrue(
            process.sentRequests.get(2).getJSONObject("overrideSettings").getDouble("maxTime")
                > 0.0);
      }
    }
  }

  @Test
  void bestHumanMove_acceptsPassOnlyWhenEndgameSearchSelectsIt() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = endgameHistory();
      boardWithHistory(history);
      FakeProcess process =
          new FakeProcess(
              request ->
                  new JSONObject()
                      .put("id", request.getString("id"))
                      .put("humanPolicy", new JSONObject().put("C3", 0.9).put("pass", 0.1))
                      .put(
                          "moveInfos",
                          new JSONArray()
                              .put(
                                  new JSONObject()
                                      .put("move", "pass")
                                      .put("order", 0)
                                      .put("utility", 0.8))));
      HumanSlAnalysisRunner runner = new HumanSlAnalysisRunner(fakeCommand, ignored -> process);

      java.util.Optional<String> best =
          runner.bestHumanMove(history.getCurrentHistoryNode(), "rank_3k", Duration.ofSeconds(1));

      assertEquals(java.util.Optional.of("pass"), best);
      assertEquals(2, process.sentRequests.size());
      assertEquals(1, process.sentRequests.get(0).getInt("maxVisits"));
      assertEquals(64, process.sentRequests.get(1).getInt("maxVisits"));
      runner.close();
    }
  }

  @Test
  void bestHumanMove_excludesPolicyPassWhenSearchPrefersARealMove() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = endgameHistory();
      boardWithHistory(history);
      FakeProcess process =
          new FakeProcess(
              request ->
                  new JSONObject()
                      .put("id", request.getString("id"))
                      .put("humanPolicy", new JSONObject().put("C3", 0.1).put("pass", 100.0))
                      .put(
                          "moveInfos",
                          new JSONArray()
                              .put(
                                  new JSONObject()
                                      .put("move", "C3")
                                      .put("order", 0)
                                      .put("utility", 0.5))));
      HumanSlAnalysisRunner runner = new HumanSlAnalysisRunner(fakeCommand, ignored -> process);

      java.util.Optional<String> best =
          runner.bestHumanMove(history.getCurrentHistoryNode(), "rank_3k", Duration.ofSeconds(1));

      assertEquals(java.util.Optional.of("C3"), best);
      runner.close();
    }
  }

  @Test
  void bestHumanMove_deepensVolatileCandidatesAndRejectsTheTacticalBlunder() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      FakeProcess process =
          new FakeProcess(
              request -> {
                JSONObject response =
                    new JSONObject()
                        .put("id", request.getString("id"))
                        .put("humanPolicy", new JSONObject().put("A3", 0.45).put("B2", 0.55));
                int visits = request.getInt("maxVisits");
                if (visits == 1) {
                  return response.put(
                      "moveInfos",
                      new JSONArray()
                          .put(
                              new JSONObject()
                                  .put("move", "A3")
                                  .put("order", 0)
                                  .put("utility", 0.8)));
                }
                double badUtility = visits >= 512 ? -0.12 : 0.20;
                return response.put(
                    "moveInfos",
                    new JSONArray()
                        .put(
                            new JSONObject().put("move", "A3").put("order", 0).put("utility", 0.80))
                        .put(
                            new JSONObject()
                                .put("move", "B2")
                                .put("order", 1)
                                .put("utility", badUtility)));
              });
      HumanSlAnalysisRunner runner = new HumanSlAnalysisRunner(fakeCommand, ignored -> process);

      assertEquals(
          java.util.Optional.of("A3"),
          runner.bestHumanMove(
              history.getCurrentHistoryNode(), "rank_7d", 256, 2, Duration.ofSeconds(10)));

      assertEquals(3, process.sentRequests.size());
      assertEquals(1, process.sentRequests.get(0).getInt("maxVisits"));
      assertEquals(256, process.sentRequests.get(1).getInt("maxVisits"));
      assertEquals(4_096, process.sentRequests.get(2).getInt("maxVisits"));
      for (int index = 1; index < process.sentRequests.size(); index++) {
        JSONObject request = process.sentRequests.get(index);
        assertTrue(request.has("allowMoves"));
        assertFalse(request.has("maxTime"));
        assertTrue(request.getJSONObject("overrideSettings").getDouble("maxTime") > 0.0);
        assertTrue(
            request.getJSONObject("overrideSettings").getDouble("maxTime")
                < process
                    .sentRequests
                    .get(index - 1)
                    .getJSONObject("overrideSettings")
                    .getDouble("maxTime"));
        assertEquals(
            2.0,
            request.getJSONObject("overrideSettings").getDouble("humanSLCpuctPermanent"),
            0.0001);
        assertEquals(
            List.of("B2", "A3"),
            request.getJSONArray("allowMoves").getJSONObject(0).getJSONArray("moves").toList());
      }
      runner.close();
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"humanPolicy\":{\"A3\":1.0}}",
        "{\"rootInfo\":{\"humanPolicy\":{\"A3\":1.0}}}",
        "{\"humanPolicy\":[[\"A3\",1.0]]}",
        "{\"humanPolicy\":[1,-1,0,0,0,0,0,0,0,0]}",
        "{\"humanPolicy\":[0,0,0,0,0,0,0,0,0,1]}"
      })
  void verifyReady_requiresARealHumanSlResponse(String payload) throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      FakeProcess process =
          new FakeProcess(request -> new JSONObject(payload).put("id", request.getString("id")));
      HumanSlAnalysisRunner runner = new HumanSlAnalysisRunner(fakeCommand, ignored -> process);
      List<HumanSlAnalysisRunner.StartupStage> stages =
          java.util.Collections.synchronizedList(
              new ArrayList<HumanSlAnalysisRunner.StartupStage>());
      runner.setStartupListener((stage, detail) -> stages.add(stage));

      assertTrue(
          runner.verifyReady(history.getCurrentHistoryNode(), "rank_3k", Duration.ofSeconds(1)));
      assertEquals(1, process.sentRequests.size());
      assertEquals(1, process.sentRequests.get(0).getInt("maxVisits"));
      assertTrue(stages.contains(HumanSlAnalysisRunner.StartupStage.READY));
      runner.close();
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{}",
        "{\"policy\":{\"A3\":1.0}}",
        "{\"humanPolicy\":null}",
        "{\"humanPolicy\":{}}",
        "{\"humanPolicy\":[]}",
        "{\"humanPolicy\":{\"A3\":0.0}}",
        "{\"humanPolicy\":{\"A33\":1.0}}",
        "{\"humanPolicy\":{\"D1\":1.0}}",
        "{\"humanPolicy\":{\"A3\":1e999}}",
        "{\"humanPolicy\":[1.0]}",
        "{\"humanPolicy\":[0,-1,0,0,0,0,0,0,0,0]}",
        "{\"humanPolicy\":[1,-0.2,0,0,0,0,0,0,0,0]}",
        "{\"humanPolicy\":[1,1e999,0,0,0,0,0,0,0,0]}",
        "{\"error\":\"Human model failed\",\"field\":\"humanSLProfile\"}",
        "{\"warning\":\"Unused field: clientTag\",\"field\":\"clientTag\"}",
        "{\"warning\":\"Unused humanSLProfile\",\"field\":\"overrideSettings\"}",
        "{\"action\":\"terminate\",\"terminateId\":\"old-request\"}",
        "{\"noResults\":true,\"isDuringSearch\":false}",
        "{\"noResults\":\"false\",\"humanPolicy\":{\"A3\":1.0}}",
        "{\"isDuringSearch\":\"false\",\"humanPolicy\":{\"A3\":1.0}}",
        "{\"isDuringSearch\":true,\"humanPolicy\":{\"A3\":1.0}}"
      })
  void verifyReady_rejectsResponsesWithoutUsableFinalHumanPolicy(String payload) throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      FakeProcess process =
          new FakeProcess(request -> new JSONObject(payload).put("id", request.getString("id")));
      List<HumanSlAnalysisRunner.StartupStage> stages =
          new java.util.concurrent.CopyOnWriteArrayList<>();
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(fakeCommand, ignored -> process)) {
        runner.setStartupListener((stage, detail) -> stages.add(stage));
        assertFalse(
            runner.verifyReady(history.getCurrentHistoryNode(), "rank_3k", Duration.ofMillis(100)));
        assertFalse(stages.contains(HumanSlAnalysisRunner.StartupStage.READY));
        assertFalse(runner.isStarted());
        assertTrue(
            runner.getUnavailableReason() != null && !runner.getUnavailableReason().isEmpty());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"warning\":\"Unused field: clientTag\",\"field\":\"clientTag\"}",
        "{\"action\":\"terminate\",\"terminateId\":\"old-request\"}",
        "{\"isDuringSearch\":true,\"humanPolicy\":{\"B2\":1.0}}",
        "{\"id\":\"old-request\",\"error\":\"Old failure\"}",
        "{\"id\":\"old-request\",\"warning\":\"Rules replaced\",\"field\":\"rules\"}",
        "{\"id\":\"old-request\",\"noResults\":true}"
      })
  void request_waitsForFinalAnalysisAfterNonTerminalOrUnownedResponses(String envelope)
      throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      FakeProcess process =
          new FakeProcess(
              request -> {
                JSONObject response = new JSONObject(envelope);
                if (!response.has("id")) response.put("id", request.getString("id"));
                return response;
              },
              request ->
                  new JSONObject()
                      .put("id", request.getString("id"))
                      .put("humanPolicy", new JSONObject().put("A3", 1.0)));
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(fakeCommand, ignored -> process)) {
        JSONObject response =
            runner.request(new JSONObject().put("id", "current"), Duration.ofSeconds(1));
        assertEquals(1.0, response.getJSONObject("humanPolicy").getDouble("A3"));
        assertTrue(runner.isStarted());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"error\":\"Invalid profile\",\"field\":\"humanSLProfile\"}",
        "{\"warning\":\"Rules replaced\",\"field\":\"rules\"}",
        "{\"warning\":\"Unused humanSLProfile\",\"field\":\"overrideSettings\"}",
        "{\"noResults\":true}"
      })
  void request_rejectsErrorsChangedSettingsAndNoResultsWithDiagnostics(String envelope)
      throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      JSONObject diagnostic = new JSONObject(envelope);
      FakeProcess process =
          new FakeProcess(request -> new JSONObject(envelope).put("id", request.getString("id")));
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(fakeCommand, ignored -> process)) {
        IOException failure =
            assertThrows(
                IOException.class,
                () -> runner.request(new JSONObject().put("id", "current"), Duration.ofSeconds(1)));
        assertTrue(failure.getMessage().contains(diagnostic.optString("field", "noResults")));
        assertTrue(
            failure
                .getMessage()
                .contains(
                    diagnostic.optString("error", diagnostic.optString("warning", "noResults"))));
      }
    }
  }

  @Test
  void request_generalErrorFailsPendingRequestAndStopsProcess() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      FakeProcess process =
          new FakeProcess(request -> new JSONObject().put("error", "Engine failure"));
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(fakeCommand, ignored -> process)) {
        IOException failure =
            assertThrows(
                IOException.class,
                () -> runner.request(new JSONObject().put("id", "current"), Duration.ofSeconds(1)));
        assertTrue(failure.getMessage().contains("Engine failure"));
        assertFalse(runner.isStarted());
      }
    }
  }

  @Test
  void request_errorOnlyCompletesItsMatchingPendingRequest() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      FakeProcess process = new FakeProcess(request -> null);
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(fakeCommand, ignored -> process)) {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
          Future<IOException> failed =
              workers.submit(
                  () -> assertThrows(
                      IOException.class,
                      () -> runner.request(
                          new JSONObject().put("id", "failed"), Duration.ofSeconds(5))));
          Future<JSONObject> healthy =
              workers.submit(
                  () -> runner.request(
                      new JSONObject().put("id", "healthy"), Duration.ofSeconds(5)));
          waitForRequest(process, 2, 1, TimeUnit.SECONDS);
          process.emitLine("{\"id\":\"failed\",\"error\":\"Invalid profile\"}");
          process.emitLine("{\"id\":\"healthy\",\"humanPolicy\":{\"A3\":1.0}}");

          assertTrue(failed.get(1, TimeUnit.SECONDS).getMessage().contains("Invalid profile"));
          assertEquals(
              1.0,
              healthy.get(1, TimeUnit.SECONDS).getJSONObject("humanPolicy").getDouble("A3"));
          assertTrue(runner.isStarted());
        } finally {
          runner.cancelActiveRequests();
          shutdownWorker(workers);
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void verifyReady_cannotPublishAStoppedOrReplacedGeneration(boolean restart) throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      List<HumanSlAnalysisRunner.StartupStage> stages =
          new java.util.concurrent.CopyOnWriteArrayList<>();
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(
              fakeCommand,
              ignored ->
                  new FakeProcess(
                      request ->
                          new JSONObject()
                              .put("id", request.getString("id"))
                              .put("humanPolicy", new JSONObject().put("A3", 1.0)))) {
            @Override
            public JSONObject request(JSONObject request, Duration timeout)
                throws IOException, TimeoutException {
              JSONObject response = super.request(request, timeout);
              cancelActiveRequests();
              if (restart) assertTrue(start());
              return response;
            }
          }) {
        runner.setStartupListener((stage, detail) -> stages.add(stage));
        assertFalse(
            runner.verifyReady(history.getCurrentHistoryNode(), "rank_3k", Duration.ofSeconds(1)));
        assertFalse(stages.contains(HumanSlAnalysisRunner.StartupStage.READY));
        assertEquals(restart, runner.isStarted());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"{\"humanPolicy\":{\"A3\":1.0}}", "{\"humanPolicy\":[1,0,0,0,0,0,0,0,0,0]}"})
  void verifyReady_validatesTheRequestedPositionSnapshot(String payload) throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      FakeProcess process =
          new FakeProcess(
              request -> {
                Board.boardWidth = 19;
                Board.boardHeight = 19;
                history.getStart().getData().stones[0] = Stone.BLACK;
                return new JSONObject(payload).put("id", request.getString("id"));
              });
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(fakeCommand, ignored -> process)) {
        assertTrue(runner.verifyReady(history.getStart(), "rank_3k", Duration.ofSeconds(1)));
      }
    }
  }

  @Test
  void verifyReady_rejectsPolicyWhoseOnlyCandidateIsOccupied() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardData data = BoardData.empty(BOARD_SIZE, BOARD_SIZE);
      data.stones[0] = Stone.BLACK;
      BoardHistoryList history = new BoardHistoryList(data);
      boardWithHistory(history);
      FakeProcess process =
          new FakeProcess(
              request ->
                  new JSONObject()
                      .put("id", request.getString("id"))
                      .put("humanPolicy", new JSONObject().put("A3", 1.0)));
      try (HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(fakeCommand, ignored -> process)) {
        assertFalse(runner.verifyReady(history.getStart(), "rank_3k", Duration.ofSeconds(1)));
        assertFalse(runner.isStarted());
      }
    }
  }

  @Test
  void verifyReady_rejectsAProcessThatNeverAnswers() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      FakeProcess process = new FakeProcess(request -> null);
      HumanSlAnalysisRunner runner = new HumanSlAnalysisRunner(fakeCommand, ignored -> process);

      assertFalse(
          runner.verifyReady(history.getCurrentHistoryNode(), "rank_3k", Duration.ofMillis(40)));
      assertFalse(runner.isStarted());
      assertTrue(runner.getUnavailableReason().contains("Timed out"));
      runner.close();
    }
  }

  @Test
  void startupProgressClassifiesKatagoModelAndGpuStages() {
    assertEquals(
        HumanSlAnalysisRunner.StartupStage.LOADING_MODELS,
        HumanSlAnalysisRunner.startupStageForLine("Analysis Engine starting..."));
    assertEquals(
        HumanSlAnalysisRunner.StartupStage.OPTIMIZING_GPU,
        HumanSlAnalysisRunner.startupStageForLine(
            "Initializing (may take a long time) TensorRT backend"));
    assertEquals(
        HumanSlAnalysisRunner.StartupStage.CACHE_READY,
        HumanSlAnalysisRunner.startupStageForLine("Saved new timing cache"));
    assertEquals(
        HumanSlAnalysisRunner.StartupStage.CACHE_READY,
        HumanSlAnalysisRunner.startupStageForLine("Started, ready to begin handling requests"));
  }

  @Test
  void bundledRuntimeCheckUsesResolvedExecutableWithSpacesAndUnicode() throws Exception {
    Path tempRoot = Files.createTempDirectory("humansl bundled 路径 ");
    Path runtimeWorkDirectory = Files.createDirectories(tempRoot.resolve("runtime work"));
    Path engine =
        tempRoot
            .resolve("application with spaces")
            .resolve("engines")
            .resolve("katago")
            .resolve("windows-x64-nvidia50-cuda")
            .resolve("katago.exe");
    Files.createDirectories(engine.getParent());
    Files.write(engine, new byte[0]);
    Files.writeString(
        engine.getParent().resolve("lizzieyzy-next-engine-backend.txt"), "nvidia50-cuda\n");
    Config previousConfig = Lizzie.config;
    String previousOsName = System.getProperty("os.name");
    AtomicInteger launches = new AtomicInteger();
    try {
      System.setProperty("os.name", "Windows 11");
      Config config = ConfigTestHelper.createForTests(runtimeWorkDirectory);
      config.config = new JSONObject();
      config.leelazConfig = new JSONObject();
      config.uiConfig = new JSONObject();
      config.config.put("leelaz", config.leelazConfig);
      config.config.put("ui", config.uiConfig);
      Lizzie.config = config;
      HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(
              List.of(engine.toString(), "analysis"),
              ignored -> {
                launches.incrementAndGet();
                return new FakeProcess(request -> null);
              });

      assertFalse(runner.start());
      assertEquals(0, launches.get());
      assertTrue(runner.getUnavailableReason().contains("NVRTC"));
    } finally {
      if (previousOsName == null) {
        System.clearProperty("os.name");
      } else {
        System.setProperty("os.name", previousOsName);
      }
      Lizzie.config = previousConfig;
    }
  }

  @Test
  void readinessTimeoutIncludesRecentKatagoDiagnosticsAndReportsProgress() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      FakeProcess process = new FakeProcess(request -> null);
      List<HumanSlAnalysisRunner.StartupStage> stages =
          java.util.Collections.synchronizedList(
              new ArrayList<HumanSlAnalysisRunner.StartupStage>());
      HumanSlAnalysisRunner runner = new HumanSlAnalysisRunner(fakeCommand, ignored -> process);
      runner.setStartupListener((stage, detail) -> stages.add(stage));

      assertTrue(runner.start());
      process.emitLine("Initializing (may take a long time) TensorRT backend");
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
      while (!stages.contains(HumanSlAnalysisRunner.StartupStage.OPTIMIZING_GPU)
          && System.nanoTime() < deadline) {
        Thread.sleep(5L);
      }

      assertFalse(
          runner.verifyReady(history.getCurrentHistoryNode(), "rank_3k", Duration.ofMillis(40)));
      assertTrue(stages.contains(HumanSlAnalysisRunner.StartupStage.STARTING));
      assertTrue(stages.contains(HumanSlAnalysisRunner.StartupStage.OPTIMIZING_GPU));
      assertTrue(runner.getUnavailableReason().contains("Timed out"));
      assertTrue(runner.getUnavailableReason().contains("Initializing (may take a long time)"));
      runner.close();
    }
  }

  @Test
  void cancelActiveRequests_unblocksAndAllowsCleanRestart() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      FakeProcess stalled = new FakeProcess(request -> null);
      FakeProcess recovered =
          new FakeProcess(
              request ->
                  new JSONObject()
                      .put("id", request.getString("id"))
                      .put("humanPolicy", new JSONObject().put("B2", 1.0))
                      .put(
                          "moveInfos",
                          new JSONArray().put(new JSONObject().put("move", "B2").put("order", 0))));
      AtomicInteger launches = new AtomicInteger();
      HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(
              fakeCommand, ignored -> launches.getAndIncrement() == 0 ? stalled : recovered);
      ExecutorService worker = Executors.newSingleThreadExecutor();
      try {
        Future<java.util.Optional<String>> blocked =
            worker.submit(
                () ->
                    runner.bestHumanMove(
                        history.getCurrentHistoryNode(), "rank_3k", Duration.ofSeconds(30)));
        waitForRequest(stalled, 1, 1, TimeUnit.SECONDS);

        runner.cancelActiveRequests();

        assertTrue(blocked.get(1, TimeUnit.SECONDS).isEmpty());
        assertEquals(
            java.util.Optional.of("B2"),
            runner.bestHumanMove(
                history.getCurrentHistoryNode(), "rank_3k", Duration.ofSeconds(1)));
        assertEquals(2, launches.get());
      } finally {
        try {
          shutdownWorker(worker);
        } finally {
          runner.close();
        }
      }
    }
  }

  @Test
  void staleCancelledRequestCannotStopReplacementEngine() throws Exception {
    try (TestEnvironment env = TestEnvironment.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      boardWithHistory(history);
      CountDownLatch oldFailureReady = new CountDownLatch(1);
      CountDownLatch releaseOldFailure = new CountDownLatch(1);
      FakeProcess stalled = new FakeProcess(request -> null);
      FakeProcess recovered =
          new FakeProcess(
              request ->
                  new JSONObject()
                      .put("id", request.getString("id"))
                      .put("humanPolicy", new JSONObject().put("B2", 1.0))
                      .put(
                          "moveInfos",
                          new JSONArray().put(new JSONObject().put("move", "B2").put("order", 0))));
      AtomicInteger launches = new AtomicInteger();
      AtomicInteger requests = new AtomicInteger();
      HumanSlAnalysisRunner runner =
          new HumanSlAnalysisRunner(
              fakeCommand, ignored -> launches.getAndIncrement() == 0 ? stalled : recovered) {
            @Override
            public JSONObject request(JSONObject request, Duration timeout)
                throws IOException, TimeoutException {
              boolean firstRequest = requests.incrementAndGet() == 1;
              try {
                return super.request(request, timeout);
              } catch (IOException failure) {
                if (firstRequest) {
                  // Hold the old exception after request() has released its output lock. The
                  // replacement must answer before bestHumanMove() handles this stale failure.
                  oldFailureReady.countDown();
                  try {
                    releaseOldFailure.await();
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(
                        "Interrupted stale HumanSL failure delivery.", interrupted);
                  }
                }
                throw failure;
              }
            }
          };
      ExecutorService worker = Executors.newSingleThreadExecutor();
      try {
        Future<java.util.Optional<String>> staleRequest =
            worker.submit(
                () ->
                    runner.bestHumanMove(
                        history.getCurrentHistoryNode(), "rank_3k", Duration.ofSeconds(30)));
        waitForRequest(stalled, 1, 1, TimeUnit.SECONDS);

        runner.cancelActiveRequests();
        assertTrue(oldFailureReady.await(1, TimeUnit.SECONDS));
        assertFalse(staleRequest.isDone(), "the old exception must remain held until replacement");
        assertEquals(
            java.util.Optional.of("B2"),
            runner.bestHumanMove(
                history.getCurrentHistoryNode(), "rank_3k", Duration.ofSeconds(1)));
        assertEquals(2, launches.get());
        assertTrue(recovered.isAlive());
        assertFalse(staleRequest.isDone(), "the replacement must answer before the old exception");

        releaseOldFailure.countDown();
        assertTrue(staleRequest.get(1, TimeUnit.SECONDS).isEmpty());
        assertTrue(runner.isStarted());
        assertTrue(recovered.isAlive());
        assertEquals(
            java.util.Optional.of("B2"),
            runner.bestHumanMove(
                history.getCurrentHistoryNode(), "rank_3k", Duration.ofSeconds(1)));
        assertEquals(2, launches.get());
      } finally {
        releaseOldFailure.countDown();
        try {
          shutdownWorker(worker);
        } finally {
          runner.close();
        }
      }
    }
  }

  @Test
  void close_isPermanentAndDoesNotRelaunchTheEngine() throws Exception {
    AtomicInteger launches = new AtomicInteger();
    HumanSlAnalysisRunner runner =
        new HumanSlAnalysisRunner(
            fakeCommand,
            ignored -> {
              launches.incrementAndGet();
              return new FakeProcess(request -> null);
            });

    assertTrue(runner.start());
    runner.close();

    assertFalse(runner.start());
    assertEquals(1, launches.get());
  }

  private static void waitForRequest(FakeProcess process, int expected, long timeout, TimeUnit unit)
      throws Exception {
    long deadline = System.nanoTime() + unit.toNanos(timeout);
    while (System.nanoTime() < deadline) {
      synchronized (process.sentRequests) {
        if (process.sentRequests.size() >= expected) {
          return;
        }
      }
      Thread.sleep(5L);
    }
    throw new AssertionError("HumanSL request was not sent before timeout.");
  }

  private static void shutdownWorker(ExecutorService worker) throws InterruptedException {
    worker.shutdownNow();
    assertTrue(worker.awaitTermination(1, TimeUnit.SECONDS), "the test worker must finish cleanup");
  }

  private static Board boardWithHistory(BoardHistoryList history) throws Exception {
    Board board = allocate(Board.class);
    board.startStonelist = new ArrayList<>();
    board.hasStartStone = false;
    board.setHistory(history);
    Lizzie.board = board;
    return board;
  }

  private static BoardHistoryList endgameHistory() {
    Stone[] position = stones(placement(0, 0, Stone.BLACK));
    BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
    history.add(moveNode(position, new int[] {0, 0}, Stone.BLACK, false, 200));
    return history;
  }

  private static BoardData moveNode(
      Stone[] stones, int[] lastMove, Stone color, boolean blackToPlay, int moveNumber) {
    return BoardData.move(
        stones,
        lastMove,
        color,
        blackToPlay,
        zobrist(stones),
        moveNumber,
        new int[BOARD_AREA],
        0,
        0,
        50,
        0);
  }

  private static Stone[] stones(Placement... placements) {
    Stone[] stones = new Stone[BOARD_AREA];
    for (int i = 0; i < stones.length; i++) {
      stones[i] = Stone.EMPTY;
    }
    for (Placement placement : placements) {
      stones[Board.getIndex(placement.x, placement.y)] = placement.color;
    }
    return stones;
  }

  private static Zobrist zobrist(Stone[] stones) {
    Zobrist zobrist = new Zobrist();
    for (int x = 0; x < BOARD_SIZE; x++) {
      for (int y = 0; y < BOARD_SIZE; y++) {
        Stone stone = stones[Board.getIndex(x, y)];
        if (!stone.isEmpty()) {
          zobrist.toggleStone(x, y, stone);
        }
      }
    }
    return zobrist;
  }

  private static Placement placement(int x, int y, Stone color) {
    return new Placement(x, y, color);
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    return (T) UnsafeHolder.UNSAFE.allocateInstance(type);
  }

  private interface ResponseFactory {
    JSONObject response(JSONObject request) throws IOException;
  }

  private static class FakeProcess extends Process {
    private final PipedInputStream stdout;
    private final PipedOutputStream stdoutWriter;
    private final OutputStream stdin;
    private final List<JSONObject> sentRequests =
        java.util.Collections.synchronizedList(new ArrayList<JSONObject>());
    private volatile boolean alive = true;

    private FakeProcess(ResponseFactory... responseFactories) throws IOException {
      this.stdout = new PipedInputStream();
      this.stdoutWriter = new PipedOutputStream(stdout);
      this.stdin =
          new OutputStream() {
            private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

            @Override
            public synchronized void write(int b) throws IOException {
              if (b == '\n') {
                handleLine(buffer.toString(StandardCharsets.UTF_8));
                buffer.reset();
              } else {
                buffer.write(b);
              }
            }

            private void handleLine(String line) throws IOException {
              JSONObject request = new JSONObject(line);
              sentRequests.add(request);
              for (ResponseFactory responseFactory : responseFactories) {
                JSONObject response = responseFactory.response(request);
                if (response != null) {
                  emitLine(response.toString());
                }
              }
            }
          };
    }

    private synchronized void emitLine(String line) throws IOException {
      stdoutWriter.write(((line == null ? "" : line) + "\n").getBytes(StandardCharsets.UTF_8));
      stdoutWriter.flush();
    }

    @Override
    public OutputStream getOutputStream() {
      return stdin;
    }

    @Override
    public InputStream getInputStream() {
      return stdout;
    }

    @Override
    public InputStream getErrorStream() {
      return new ByteArrayInputStream(new byte[0]);
    }

    @Override
    public int waitFor() throws InterruptedException {
      alive = false;
      return 0;
    }

    @Override
    public int exitValue() {
      // Process.waitFor(timeout) asks exitValue() whether the process has exited.
      if (alive) {
        throw new IllegalThreadStateException("process is still running");
      }
      return 0;
    }

    @Override
    public void destroy() {
      alive = false;
    }

    @Override
    public Process destroyForcibly() {
      destroy();
      return this;
    }

    @Override
    public boolean isAlive() {
      return alive;
    }
  }

  private static final class DelayedExitProcess extends FakeProcess {
    private final CountDownLatch destroyRequested = new CountDownLatch(1);
    private final CountDownLatch waitForEntered = new CountDownLatch(1);
    private final CountDownLatch allowExit = new CountDownLatch(1);
    private volatile boolean exited;

    private DelayedExitProcess(ResponseFactory responseFactory) throws IOException {
      super(responseFactory);
    }

    @Override
    public Process destroyForcibly() {
      destroyRequested.countDown();
      return this;
    }

    @Override
    public int waitFor() throws InterruptedException {
      waitForEntered.countDown();
      allowExit.await();
      exited = true;
      return 0;
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
      waitForEntered.countDown();
      if (!allowExit.await(timeout, unit)) {
        return false;
      }
      exited = true;
      return true;
    }

    @Override
    public int exitValue() {
      if (!exited) {
        throw new IllegalThreadStateException("process is still running");
      }
      return 0;
    }

    @Override
    public boolean isAlive() {
      return !exited;
    }
  }

  private static final class Placement {
    private final int x;
    private final int y;
    private final Stone color;

    private Placement(int x, int y, Stone color) {
      this.x = x;
      this.y = y;
      this.color = color;
    }
  }

  private static final class TestEnvironment implements AutoCloseable {
    private final int previousBoardWidth;
    private final int previousBoardHeight;
    private final Config previousConfig;
    private final Board previousBoard;

    private TestEnvironment(
        int previousBoardWidth,
        int previousBoardHeight,
        Config previousConfig,
        Board previousBoard) {
      this.previousBoardWidth = previousBoardWidth;
      this.previousBoardHeight = previousBoardHeight;
      this.previousConfig = previousConfig;
      this.previousBoard = previousBoard;
    }

    private static TestEnvironment open() throws Exception {
      int previousBoardWidth = Board.boardWidth;
      int previousBoardHeight = Board.boardHeight;
      Config previousConfig = Lizzie.config;
      Board previousBoard = Lizzie.board;

      Board.boardWidth = BOARD_SIZE;
      Board.boardHeight = BOARD_SIZE;
      Zobrist.init();

      Config config = allocate(Config.class);
      config.analysisUseCurrentRules = false;
      config.analysisSpecificRules = "";
      config.recordCurrentKataGoRules("", false);
      config.autoLoadKataRules = false;
      config.kataRules = "";
      config.readKomi = true;
      Lizzie.config = config;
      return new TestEnvironment(
          previousBoardWidth, previousBoardHeight, previousConfig, previousBoard);
    }

    @Override
    public void close() {
      Board.boardWidth = previousBoardWidth;
      Board.boardHeight = previousBoardHeight;
      Zobrist.init();
      Lizzie.config = previousConfig;
      Lizzie.board = previousBoard;
    }
  }

  private static final class UnsafeHolder {
    private static final sun.misc.Unsafe UNSAFE;

    static {
      try {
        Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        UNSAFE = (sun.misc.Unsafe) field.get(null);
      } catch (ReflectiveOperationException e) {
        throw new ExceptionInInitializerError(e);
      }
    }
  }
}
