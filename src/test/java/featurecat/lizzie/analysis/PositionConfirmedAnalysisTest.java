package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.rules.Board;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PositionConfirmedAnalysisTest {
  @Test
  void navigationBurstDoesNotCreateAThreadPerPendingPosition() throws Exception {
    long baseline = positionTimeoutThreads();
    ShortTimeoutLeelaz engine = new ShortTimeoutLeelaz();
    engine.timeoutMillis.set(TimeUnit.MINUTES.toMillis(1));
    try (Fixture fixture = new Fixture(engine, false)) {
      try {
        for (int i = 0; i < 128; i++) engine.sendCommand("undo");
        engine.sendCommand("kata-analyze B 10");
        assertEquals(128, fixture.transport.commands().size());
        long additionalThreads = positionTimeoutThreads() - baseline;
        assertTrue(
            additionalThreads <= 1, "Position timeout threads created: " + additionalThreads);
        for (int i = 0; i < 127; i++) fixture.respond(i, "=");
        assertEquals(128, fixture.transport.commands().size(), "analysis must wait for every ACK");
        fixture.respond(127, "=");
        assertEquals(129, fixture.transport.commands().size());
        assertEquals("kata-analyze B 10", fixture.transport.commands().get(128));
      } finally {
        int pendingPositions = Math.min(128, fixture.transport.commands().size());
        for (int i = 0; i < pendingPositions; i++) fixture.respond(i, "=");
      }
    }
  }

  private static long positionTimeoutThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(
            thread ->
                thread.getName().equals("lizzie-position-response-timeout")
                    || thread.getName().equals("lizzie-gtp-response-timeouts"))
        .count();
  }

  @Test
  void dispatchedTimeoutAfterAcknowledgementCannotRetireSuccessorPosition() throws Exception {
    try (Fixture fixture = new Fixture()) {
      Runnable oldResponse = () -> {};
      fixture.engine.sendCommandWithResponseForTest("undo", oldResponse);
      fixture.respond(0, "=");
      fixture.engine.sendCommand("set_position B D4");
      fixture.engine.sendCommand("kata-analyze B 10");

      // Cancellation cannot recall an expiration already handed to the command dispatcher.
      fixture.engine.retireTimedOutNormalCommandForTest(oldResponse);

      assertEquals(List.of("undo", "set_position B D4"), fixture.transport.commands());
      fixture.respond(1, "=");
      assertEquals(
          List.of("undo", "set_position B D4", "kata-analyze B 10"), fixture.transport.commands());
    }
  }

  @Test
  void commandDiscoveryOwnsPayloadWhileNumberedPositionResponseIsPending() throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.engine.sendCommand("list_commands");
      fixture.engine.dispatchReaderLineForTest("= protocol_version");
      fixture.engine.sendCommand("set_position B D4");
      fixture.engine.sendCommand("kata-analyze B 10");
      assertEquals(
          List.of("list_commands", "set_position B D4"), fixture.transport.commands());

      fixture.engine.dispatchReaderLineForTest("play");
      fixture.engine.dispatchReaderLineForTest("");

      assertEquals(List.of("protocol_version", "play"), fixture.engine.commandLists);
      assertTrue(fixture.engine.isRulesCapabilityDiscoveryComplete());

      String raw = fixture.transport.rawCommands().get(1);
      String id = raw.substring(0, raw.indexOf(' '));
      fixture.engine.dispatchReaderLineForTest("=" + id);

      assertEquals(List.of("protocol_version", "play"), fixture.engine.commandLists);
      assertEquals(
          List.of("list_commands", "set_position B D4", "kata-analyze B 10"),
          fixture.transport.commands());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"undo", "play B D4", "play W pass", "set_position B D4"})
  void positionMustSucceedBeforeSuccessorAnalysisIsWritten(String mutation) throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.engine.sendCommand(mutation);
      fixture.engine.sendCommand("kata-analyze B 10");
      assertEquals(List.of(mutation), fixture.transport.commands());
      fixture.respond(0, "=");
      assertEquals(List.of(mutation, "kata-analyze B 10"), fixture.transport.commands());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"undo", "play B D4", "play W pass", "set_position B D4"})
  void queuedPositionCannotBeBypassedByAnalysis(String mutation) throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.engine.requireResponseBeforeSend = true;
      fixture.engine.sendCommand("name");
      fixture.engine.sendCommand(mutation);
      fixture.engine.sendCommand("kata-analyze B 10");
      assertEquals(List.of("name"), fixture.transport.commands());
      fixture.respond(0, "=");
      assertEquals(List.of("name", mutation), fixture.transport.commands());
      fixture.respond(1, "=");
      assertEquals(List.of("name", mutation, "kata-analyze B 10"), fixture.transport.commands());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"undo", "play B D4", "play W pass", "set_position B D4"})
  void rejectedPositionCannotResumeButFreshPositionCan(String mutation) throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.engine.sendCommand(mutation);
      fixture.engine.sendCommand("kata-analyze B 10");
      fixture.respond(0, "?");
      fixture.respond(0, "=");
      assertEquals(List.of(mutation), fixture.transport.commands());
      fixture.engine.sendCommand("set_position");
      fixture.engine.sendCommand("kata-analyze W 11");
      fixture.respond(1, "=");
      assertEquals(
          List.of(mutation, "set_position", "kata-analyze W 11"), fixture.transport.commands());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"undo", "play B D4", "play W pass", "set_position B D4"})
  void timeoutRetiresOnlyItsOwnResponseAndLetsQueueProgress(String mutation) throws Exception {
    try (Fixture fixture = new Fixture()) {
      Runnable response = () -> {};
      fixture.engine.sendCommandWithResponseForTest(mutation, response);
      fixture.engine.sendCommand("kata-analyze B 10");
      fixture.engine.retireTimedOutNormalCommandForTest(response);
      assertEquals(List.of(mutation), fixture.transport.commands());
      fixture.engine.sendCommand("set_position");
      fixture.engine.sendCommand("kata-analyze W 11");
      fixture.respond(0, "=");
      assertEquals(List.of(mutation, "set_position"), fixture.transport.commands());
      fixture.respond(1, "=");
      assertEquals(
          List.of(mutation, "set_position", "kata-analyze W 11"), fixture.transport.commands());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"undo", "play B D4", "set_position B D4", "loadsgf external.sgf"})
  void explicitPositionIdsRetainFailureFencingAndFreshPositionRecovery(String mutation) throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.engine.sendRawConsoleCommand("123 " + mutation);
      fixture.engine.sendRawConsoleCommand("124 kata-analyze B 10");
      assertEquals(List.of(mutation), fixture.transport.commands());
      fixture.engine.processCommandResponseLineForTest("?123 rejected");
      assertEquals(List.of(mutation), fixture.transport.commands());
      fixture.engine.sendRawConsoleCommand("125 set_position");
      fixture.engine.sendRawConsoleCommand("126 kata-analyze W 11");
      fixture.engine.processCommandResponseLineForTest("=125");
      assertEquals(List.of(mutation, "set_position", "kata-analyze W 11"), fixture.transport.commands());
    }
  }

  @Test
  void queuedSetPositionTimeoutCannotOpenAnalysis() throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.engine.requireResponseBeforeSend = true;
      fixture.engine.sendCommand("name");
      Runnable response = () -> {};
      fixture.engine.sendCommandWithResponseForTest("set_position", response);
      fixture.engine.sendCommand("kata-analyze B 10");
      fixture.engine.retireTimedOutNormalCommandForTest(response);
      fixture.respond(0, "=");
      assertEquals(List.of("name"), fixture.transport.commands());
      fixture.engine.sendCommand("protocol_version");
      assertEquals(List.of("name", "protocol_version"), fixture.transport.commands());
    }
  }

  @Test
  void failedPositionWriteDoesNotOpenAnalysis() throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.failWrite.set(true);
      fixture.engine.sendCommandNoLeelaz2("set_position");
      fixture.engine.sendCommand("kata-analyze B 10");
      assertEquals(List.of("set_position"), fixture.transport.commands());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"kata-analyze B 10", "kata-analyze", "lz-analyze",
      "124kata-analyze B 10", "124 lz-analyze", "124 analyze 10"})
  void replacingBoardWhilePositionIsPendingDiscardsCapturedAnalysis(String command)
      throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.engine.sendCommand("undo");
      fixture.engine.sendCommand(command);
      Lizzie.board = new Board();
      fixture.respond(0, "=");
      assertEquals(List.of("undo"), fixture.transport.commands());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"kata-analyze B 10", "kata-analyze", "lz-analyze",
      "124kata-analyze B 10", "124 lz-analyze", "124 analyze 10"})
  void replacingPrimaryWhilePositionIsPendingDiscardsCapturedAnalysis(String command)
      throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.engine.sendCommand("undo");
      fixture.engine.sendCommand(command);
      Lizzie.setPrimaryEngine(new Leelaz(""));
      fixture.respond(0, "=");
      assertEquals(List.of("undo"), fixture.transport.commands());
    }
  }

  @Test
  void successfulFenceCannotHideFailedRestorePosition() throws Exception {
    try (Fixture fixture = new Fixture()) {
      AtomicBoolean success = new AtomicBoolean();
      AtomicBoolean failure = new AtomicBoolean();
      fixture.engine.sendCommand("clear_board");
      fixture.engine.sendCommand("play B D4");
      fixture.engine.confirmBoardSynchronization(
          () -> success.set(true), detail -> failure.set(true));
      fixture.respond(0, "?");
      fixture.respond(1, "=");
      fixture.respond(2, "=");
      assertFalse(success.get(), "a final name ACK cannot repair a failed clear_board");
      assertTrue(failure.get());
    }
  }

  @Test
  void analysisRequestedBeforeRestoreDispatchWaitsWithoutBlockingRequiredCommands()
      throws Exception {
    try (Fixture fixture = new Fixture()) {
      Leelaz.PositionRestore restore = fixture.engine.capturePositionRestore(null);
      fixture.engine.sendCommand("kata-analyze B 10");
      assertTrue(fixture.transport.commands().isEmpty());
      restore.execute(() -> fixture.engine.sendCommand("clear_board"));
      AtomicBoolean success = new AtomicBoolean();
      restore.confirm(() -> success.set(true), detail -> fail(detail));
      assertEquals(List.of("clear_board", "name"), fixture.transport.commands());
      fixture.respond(0, "=");
      assertFalse(success.get());
      fixture.respond(1, "=");
      assertTrue(success.get());
      assertEquals(
          List.of("clear_board", "name", "kata-analyze B 10"), fixture.transport.commands());
    }
  }

  @Test
  void finalFenceWaitsForEveryCompoundPositionAckEvenOutOfOrder() throws Exception {
    try (Fixture fixture = new Fixture()) {
      AtomicBoolean success = new AtomicBoolean();
      AtomicBoolean failure = new AtomicBoolean();
      Leelaz.PositionRestore restore = fixture.engine.capturePositionRestore(null);
      restore.execute(
          () -> {
            fixture.engine.sendCommand("clear_board");
            fixture.engine.sendCommand("play B D4");
          });
      restore.confirm(() -> success.set(true), detail -> failure.set(true));

      fixture.respond(2, "=");
      assertFalse(success.get(), "the final fence cannot bypass pending position responses");
      fixture.respond(0, "=");
      assertFalse(success.get(), "every compound position response is required");
      fixture.respond(1, "=");

      assertTrue(success.get());
      assertFalse(failure.get());
    }
  }

  @Test
  void replacementsInsideOneCompoundRestoreShareEarlierFailure() throws Exception {
    try (Fixture fixture = new Fixture()) {
      AtomicBoolean success = new AtomicBoolean();
      AtomicBoolean failure = new AtomicBoolean();
      Leelaz.PositionRestore restore = fixture.engine.capturePositionRestore(null);
      restore.execute(
          () -> {
            fixture.engine.sendCommand("clear_board");
            fixture.engine.sendCommand("boardsize 19");
            fixture.engine.sendCommand("komi 7.5");
            fixture.engine.sendCommand("loadsgf /tmp/compound-restore.sgf");
            fixture.engine.sendCommand("play W pass");
          });
      restore.confirm(() -> success.set(true), detail -> failure.set(true));

      fixture.respond(0, "?");
      for (int index = 1; index < 6; index++) {
        fixture.respond(index, "=");
      }

      assertFalse(success.get());
      assertTrue(failure.get(), "a later replacement must not reset the compound lineage");
    }
  }

  @Test
  void sendFailureFailsCapturedRestoreBeforeFinalFence() throws Exception {
    try (Fixture fixture = new Fixture()) {
      AtomicBoolean success = new AtomicBoolean();
      AtomicBoolean failure = new AtomicBoolean();
      Leelaz.PositionRestore restore = fixture.engine.capturePositionRestore(null);
      fixture.failWrite.set(true);
      restore.execute(() -> fixture.engine.sendCommand("clear_board"));
      restore.confirm(() -> success.set(true), detail -> failure.set(true));

      assertFalse(success.get());
      assertTrue(failure.get());
    }
  }

  @Test
  void timedOutRestoreLateAckCannotSettleFreshRestore() throws Exception {
    ShortTimeoutLeelaz engine = new ShortTimeoutLeelaz();
    try (Fixture fixture = new Fixture(engine, false)) {
      CountDownLatch oldFailure = new CountDownLatch(1);
      Leelaz.PositionRestore oldRestore = engine.capturePositionRestore(null);
      oldRestore.execute(() -> engine.sendCommand("clear_board"));
      oldRestore.confirm(
          () -> fail("timed-out restore succeeded"), detail -> oldFailure.countDown());
      assertTrue(oldFailure.await(1, TimeUnit.SECONDS));

      engine.isLoaded = true;
      engine.timeoutMillis.set(2_000L);
      AtomicBoolean freshSuccess = new AtomicBoolean();
      AtomicBoolean freshFailure = new AtomicBoolean();
      Leelaz.PositionRestore freshRestore = engine.capturePositionRestore(null);
      freshRestore.execute(() -> engine.sendCommand("set_position B D4"));
      freshRestore.confirm(() -> freshSuccess.set(true), detail -> freshFailure.set(true));

      fixture.respond(0, "=");
      assertFalse(freshSuccess.get(), "late ACK belongs only to the retired restore");
      fixture.respond(2, "=");
      fixture.respond(3, "=");

      assertTrue(freshSuccess.get());
      assertFalse(freshFailure.get());
    }
  }

  @Test
  void obsoleteRestoreFailureCannotUnloadSuccessorOnSameReader() throws Exception {
    try (Fixture fixture = new Fixture()) {
      AtomicBoolean oldFailure = new AtomicBoolean();
      Leelaz.PositionRestore oldRestore = fixture.engine.capturePositionRestore(null);
      oldRestore.execute(() -> fixture.engine.sendCommand("clear_board"));
      oldRestore.confirm(() -> fail("obsolete restore succeeded"), detail -> oldFailure.set(true));

      AtomicBoolean freshSuccess = new AtomicBoolean();
      Leelaz.PositionRestore freshRestore = fixture.engine.capturePositionRestore(null);
      freshRestore.execute(() -> fixture.engine.sendCommand("set_position B D4"));
      freshRestore.confirm(
          () -> freshSuccess.set(true), detail -> fail("fresh restore failed: " + detail));

      fixture.respond(0, "?");
      fixture.respond(1, "=");
      assertTrue(oldFailure.get());
      assertTrue(fixture.engine.isLoaded, "obsolete failure must not unload the successor lineage");
      fixture.respond(2, "=");
      fixture.respond(3, "=");

      assertTrue(freshSuccess.get());
    }
  }

  @Test
  void aRestoreGoesOnWithoutTheCapturedMirrorThatRefusesIt() throws Exception {
    try (Fixture fixture = new Fixture(true)) {
      CountDownLatch success = new CountDownLatch(1);
      Leelaz.PositionRestore restore = fixture.engine.capturePositionRestore(fixture.mirror);
      restore.execute(
          () -> {
            fixture.engine.sendCommandNoLeelaz2("clear_board");
            fixture.mirror.sendCommandNoLeelaz2("clear_board");
          });
      restore.confirm(success::countDown, detail -> fail("the engine has the board: " + detail));

      fixture.respond(0, "=");
      fixture.respond(1, "=");
      fixture.respondMirror(0, "?");

      assertFalse(fixture.mirror.isLoaded());
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (fixture.transport.commands().size() < 3 && System.nanoTime() < deadline) {
        Thread.sleep(1L);
      }
      assertEquals(List.of("clear_board", "name", "name"), fixture.transport.commands());
      assertEquals(1, success.getCount(), "it has not confirmed the board on its own yet");
      fixture.respond(2, "=");
      assertTrue(success.await(5, TimeUnit.SECONDS));
      assertTrue(fixture.engine.isLoaded());
    }
  }

  /** Only the owner of another restore is late then, and no engine is to blame. */
  @Test
  void enginesThatHaveTheBoardStayInUseWhenTheTimeIsUp() throws Exception {
    ShortTimeoutLeelaz engine = new ShortTimeoutLeelaz();
    engine.timeoutMillis.set(500L);
    try (Fixture fixture = new Fixture(engine, true)) {
      Leelaz.PositionRestore open = engine.capturePositionRestore(fixture.mirror);
      open.execute(
          () -> {
            engine.sendCommandNoLeelaz2("clear_board");
            fixture.mirror.sendCommandNoLeelaz2("clear_board");
          });
      CountDownLatch failure = new CountDownLatch(1);
      engine.confirmUnchangedEngines(
          fixture.mirror,
          () -> fail("the other restore is still open"),
          detail -> failure.countDown());
      for (int index = 0; index < 2; index++) {
        fixture.respond(index, "=");
        fixture.respondMirror(index, "=");
      }

      assertTrue(failure.await(5, TimeUnit.SECONDS));
      assertTrue(engine.isLoaded());
      assertTrue(fixture.mirror.isLoaded());
      open.cancel();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void olderRestoreTailCannotDisplaceNewerCapturedRestore(boolean withMirror) throws Exception {
    try (Fixture fixture = new Fixture(withMirror)) {
      Leelaz.PositionRestore older = fixture.engine.capturePositionRestore(fixture.mirror);
      java.util.concurrent.atomic.AtomicReference<Leelaz.PositionRestore> latest =
          new java.util.concurrent.atomic.AtomicReference<>();
      older.execute(
          () -> {
            fixture.engine.sendCommandNoLeelaz2("clear_board");
            if (withMirror) fixture.mirror.sendCommandNoLeelaz2("clear_board");
            latest.set(fixture.engine.capturePositionRestore(fixture.mirror));
            fixture.engine.sendCommandNoLeelaz2("play B D4");
            if (withMirror) fixture.mirror.sendCommandNoLeelaz2("play B D4");
          });
      try {
        latest.get().execute(
            () -> {
              fixture.engine.sendCommandNoLeelaz2("clear_board");
              if (withMirror) fixture.mirror.sendCommandNoLeelaz2("clear_board");
            });
        older.cancel();
        latest.get().confirm(
            () -> fixture.engine.sendCommandNoLeelaz2("kata-analyze B 10"),
            detail -> fail(detail));
        assertEquals(
            List.of("clear_board", "play B D4", "clear_board", "name"),
            fixture.transport.commands());
        for (int index = 0; index < 4; index++) fixture.respond(index, "=");
        if (withMirror) {
          assertEquals(4, fixture.transport.commands().size());
          for (int index = 0; index < 3; index++) fixture.respondMirror(index, "=");
          assertEquals(4, fixture.transport.commands().size());
          fixture.respondMirror(3, "=");
        }
        assertEquals(
            List.of("clear_board", "play B D4", "clear_board", "name", "kata-analyze B 10"),
            fixture.transport.commands());
      } finally {
        older.cancel();
        latest.get().cancel();
      }
    }
  }

  private static final class ShortTimeoutLeelaz extends Leelaz {
    private final AtomicLong timeoutMillis = new AtomicLong(10L);

    private ShortTimeoutLeelaz() throws Exception {
      super("");
    }

    @Override
    protected long readBoardGmaRestoreResponseTimeoutMillis() {
      return timeoutMillis.get();
    }
  }

  private static final class Fixture implements AutoCloseable {
    private final Config previousConfig = Lizzie.config;
    private final Board previousBoard = Lizzie.board;
    private final LizzieFrame previousFrame = Lizzie.frame;
    private final GtpConsolePane previousGtpConsole = Lizzie.gtpConsole;
    private final Leelaz previousEngine = Lizzie.leelaz;
    private final Leelaz previousMirror = Lizzie.leelaz2;
    private final Leelaz engine;
    private final Leelaz mirror;
    private final AtomicBoolean failWrite = new AtomicBoolean();
    private final ExactSnapshotRestoreProtocolFixture.Transport transport;
    private final ExactSnapshotRestoreProtocolFixture.Transport mirrorTransport;

    private Fixture() throws Exception {
      this(new Leelaz(""), false);
    }

    private Fixture(boolean withMirror) throws Exception {
      this(new Leelaz(""), withMirror);
    }

    private Fixture(Leelaz engine, boolean withMirror) throws Exception {
      Lizzie.config = allocate(Config.class);
      Lizzie.gtpConsole = allocate(GtpConsolePane.class);
      this.engine = engine;
      this.mirror = withMirror ? new Leelaz("") : null;
      Lizzie.setPrimaryEngine(engine);
      Lizzie.leelaz2 = mirror;
      Lizzie.board = new Board();
      Lizzie.frame = allocate(LizzieFrame.class);
      prepareEngine(engine);
      transport =
          ExactSnapshotRestoreProtocolFixture.install(
              engine,
              command -> {
                if (failWrite.getAndSet(false))
                  throw new IOException("controlled position write failure");
                return null;
              });
      if (mirror == null) {
        mirrorTransport = null;
      } else {
        prepareEngine(mirror);
        mirrorTransport = ExactSnapshotRestoreProtocolFixture.install(mirror, command -> null);
      }
    }

    private static void prepareEngine(Leelaz engine) {
      engine.started = true;
      engine.isLoaded = true;
      engine.isKatago = true;
    }

    private void respond(int index, String prefix) {
      respond(engine, transport, index, prefix);
    }

    private void respondMirror(int index, String prefix) {
      respond(mirror, mirrorTransport, index, prefix);
    }

    private static void respond(
        Leelaz engine,
        ExactSnapshotRestoreProtocolFixture.Transport transport,
        int index,
        String prefix) {
      String raw = transport.rawCommands().get(index);
      int separator = raw.indexOf(' ');
      String id =
          separator > 0 && Character.isDigit(raw.charAt(0)) ? raw.substring(0, separator) : "";
      engine.processCommandResponseLineForTest(prefix + id);
    }

    @Override
    public void close() {
      Lizzie.config = previousConfig;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.gtpConsole = previousGtpConsole;
      Lizzie.setPrimaryEngine(previousEngine);
      Lizzie.leelaz2 = previousMirror;
    }
  }

  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
  }
}
