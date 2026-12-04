package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

class EngineStartupSshDiagnosticsTest {
  private static final String COMMAND_SECRET = "OpaquePositionalAccess7F9";
  private static final String OUTPUT_SECRET = "ArbitraryRemoteOutput2B6";
  private static final String ERROR_SECRET = "RemoteExceptionDetail4C8";
  private static final List<String> COMMAND = List.of("remote-engine", COMMAND_SECRET);

  @Test
  void stdoutEofThenFailureStillWaitsForLateRemoteStderr() {
    var published = new CopyOnWriteArrayList<EngineStartupDiagnostic>();
    try (var service =
        new EngineStartupDiagnostics(
            EngineStartupDiagnostics.Policy.production(), published::add, () -> 0L)) {
      var attempt = sshAttempt(service, "eng-remote", "MAIN_BOARD");
      attempt.attachRemoteStreams(41);
      attempt.output("stdout", OUTPUT_SECRET);
      attempt.streamEnded("stdout", null);
      var first = attempt.fail("startup-exit", ERROR_SECRET);

      assertTrue(attempt.isSsh());
      assertEquals("collecting", first.toJson().getString("collectionState"));
      assertEquals("collecting", first.toJson().getString("outcome"));
      assertEquals("", first.toJson().getString("stderr"));
      assertTrue(attempt.collectingOutput());

      // Cleanup may be requested after stdout EOF without cancelling the stderr tail.
      attempt.beforeTermination();
      attempt.output("stderr", OUTPUT_SECRET + " cudnn64_9.dll was not found");
      attempt.streamEnded("stderr", null);
      var last = attempt.snapshot();
      var json = last.toJson();
      assertFalse(attempt.collectingOutput());
      assertEquals("completed", json.getString("collectionState"));
      assertEquals("", reason(last));
      assertEquals("[SSH stdout omitted]", json.getString("stdout"));
      assertEquals("[SSH stderr omitted]", json.getString("stderr"));
      assertTrue(json.isNull("exitCode"));
      assertEquals(0, json.getJSONArray("findings").length());
      assertEquals("startup-exit", json.getString("phase"));
      assertEquals(41, json.getJSONObject("launch").getLong("readerIncarnation"));
      assertEquals(2, published.size());
      for (var snapshot : published) {
        assertEquals(attempt.id(), snapshot.attemptId());
        assertEquals("eng-remote", snapshot.engineId());
        assertEquals("MAIN_BOARD", snapshot.toJson().getString("launchPurpose"));
        assertNoRemoteText(snapshot);
      }
      // The initial immutable snapshot remains an honest view of the earlier collection state.
      assertEquals("collecting", first.toJson().getString("collectionState"));
      assertEquals("", first.toJson().getString("stderr"));
    }
  }

  @Test
  void remoteStderrThatNeverEndsSettlesAtTheExistingDeadline() throws Exception {
    var now = new AtomicLong();
    var terminal = new CountDownLatch(1);
    var policy = new EngineStartupDiagnostics.Policy(1, 2000, 40, 16 * 1024, 4096);
    try (var service =
        new EngineStartupDiagnostics(
            policy,
            snapshot -> {
              if (!"collecting".equals(snapshot.toJson().getString("collectionState")))
                terminal.countDown();
            },
            now::get)) {
      var attempt = sshAttempt(service, "eng-deadline", "ANALYSIS");
      attempt.attachRemoteStreams(42);
      attempt.streamEnded("stdout", null);
      attempt.fail("startup-exit", ERROR_SECRET);
      attempt.output("stderr", OUTPUT_SECRET.repeat(2000));
      assertEquals("collecting", attempt.snapshot().toJson().getString("collectionState"));

      now.set(TimeUnit.MILLISECONDS.toNanos(policy.deadlineMillis()));
      assertTrue(terminal.await(2, TimeUnit.SECONDS), "Tail did not observe its deadline");
      var partial = attempt.snapshot();
      assertEquals("partial", partial.toJson().getString("collectionState"));
      assertEquals("timeout", reason(partial));
      assertEquals("[SSH stderr omitted]", partial.toJson().getString("stderr"));
      assertFalse(attempt.collectingOutput());
      assertTrue(partial.sizeBytes() <= policy.diagnosticBytes());
      assertNoRemoteText(partial);

      attempt.output("stdout", OUTPUT_SECRET);
      attempt.streamEnded("stderr", ERROR_SECRET);
      assertSame(partial, attempt.snapshot());
    }
  }

  @Test
  void cancellationReleasesTheBoundedTailSlotAndFreezesTheAttempt() {
    var policy = new EngineStartupDiagnostics.Policy(1, 2000, 40, 16 * 1024, 4096);
    try (var service = new EngineStartupDiagnostics(policy, null, () -> 0L)) {
      var first = sshAttempt(service, "eng-first", "MAIN_BOARD");
      first.attachRemoteStreams(1);
      first.fail("startup-exit", ERROR_SECRET);
      var overflow = sshAttempt(service, "eng-overflow", "COMPARE");
      overflow.attachRemoteStreams(2);
      assertEquals("queue-full", reason(overflow.fail("startup-exit", ERROR_SECRET)));

      first.cancel();
      var cancelled = first.snapshot();
      assertEquals("cancelled", reason(cancelled));
      assertEquals("partial", cancelled.toJson().getString("collectionState"));
      assertFalse(first.collectingOutput());
      first.output("stderr", OUTPUT_SECRET);
      first.streamEnded("stderr", null);
      assertSame(cancelled, first.snapshot());

      var replacement = sshAttempt(service, "eng-replacement", "MAIN_BOARD");
      replacement.attachRemoteStreams(3);
      assertEquals(
          "collecting",
          replacement.fail("startup-exit", ERROR_SECRET).toJson().getString("collectionState"));
      replacement.cancel();
      assertEquals("cancelled", reason(replacement.snapshot()));
    }
  }

  @Test
  void exhaustedOwnerBudgetSettlesWithoutReservingAnotherTailSlot() {
    var policy = new EngineStartupDiagnostics.Policy(1, 2000, 40, 16 * 1024, 4096);
    var now = new AtomicLong();
    try (var service = new EngineStartupDiagnostics(policy, null, now::get)) {
      var pending = sshAttempt(service, "eng-pending", "MAIN_BOARD");
      pending.attachRemoteStreams();
      synchronized (pending) { // Keep the only tail slot occupied as the clock advances.
        pending.fail("startup-exit", ERROR_SECRET);
        for (long offset : new long[] {-1L, 0L, 1L}) {
          var attempt = sshAttempt(service, "eng-contribution", "CONTRIBUTE");
          attempt.attachRemoteStreams();
          var local = new LocalEngineFailureOutput(EngineCommandVisibility.VISIBLE);
          attempt.output("stdout", "early stdout", local);
          attempt.streamEnded("stdout", null);
          // Contribution defers fail() until its lifecycle poll after stdout EOF.
          attempt.beginOutputDrain();
          long deadline = now.get() + TimeUnit.MILLISECONDS.toNanos(policy.deadlineMillis());
          now.set(deadline + offset);
          attempt.output("stderr", OUTPUT_SECRET, local);
          attempt.streamEnded("stderr", null);
          now.set(deadline + 10);
          var failure = attempt.fail("startup-exit", ERROR_SECRET);
          boolean timely = offset < 0;
          var record = failure.toJson();
          assertEquals(timely ? "completed" : "partial", record.getString("collectionState"));
          assertEquals(timely ? "" : "timeout", reason(failure));
          assertEquals(timely ? "[SSH stderr omitted]" : "", record.getString("stderr"));
          assertEquals(timely, local.appendTo("").contains(OUTPUT_SECRET));
          assertTrue(local.appendTo("").contains("early stdout"));
          assertFalse(attempt.collectingOutput());
          assertNoRemoteText(failure);
        }
      }
    }
  }

  @Test
  void ownerRemainingBudgetCannotStartASecondFullDeadline() throws Exception {
    var now = new AtomicLong();
    var terminal = new CountDownLatch(1);
    try (var service =
        new EngineStartupDiagnostics(
            EngineStartupDiagnostics.Policy.production(),
            snapshot -> {
              if (!"collecting".equals(snapshot.toJson().getString("collectionState")))
                terminal.countDown();
            },
            now::get)) {
      var attempt = sshAttempt(service, "eng-short-budget", "CONTRIBUTE");
      attempt.attachRemoteStreams();
      attempt.streamEnded("stdout", null);
      attempt.beginOutputDrain();
      long deadline = TimeUnit.MILLISECONDS.toNanos(
          EngineStartupDiagnostics.Policy.production().deadlineMillis());
      long remaining = TimeUnit.MILLISECONDS.toNanos(50);
      now.set(deadline - remaining);
      attempt.fail("startup-exit", ERROR_SECRET);
      now.set(deadline - 1);
      assertTrue(attempt.collectingOutput());
      now.set(deadline);
      assertTrue(terminal.await(2, TimeUnit.SECONDS));
      assertEquals("timeout", reason(attempt.snapshot()));
      assertEquals("partial", attempt.snapshot().toJson().getString("collectionState"));
    }
  }

  @Test
  void readyConnectionRetainsOnlyLocalOutputUntilRetirementOrDrainDeadline() {
    var policy = EngineStartupDiagnostics.Policy.production();
    var now = new AtomicLong();
    try (var service = new EngineStartupDiagnostics(policy, null, now::get)) {
      for (String stop : List.of("cancel", "terminate", "deadline")) {
        var attempt = sshAttempt(service, "running", "CONTRIBUTE");
        var local = new LocalEngineFailureOutput(EngineCommandVisibility.VISIBLE);
        attempt.attachRemoteStreams();
        attempt.ready();
        assertFalse(attempt.collectingOutput());
        attempt.output("stderr", OUTPUT_SECRET, local);
        switch (stop) {
          case "cancel" -> attempt.cancel();
          case "terminate" -> attempt.beforeTermination();
          case "deadline" -> {
            attempt.beginOutputDrain();
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(policy.deadlineMillis()));
          }
        }
        attempt.output("stderr", "after retirement", local);
        assertTrue(local.appendTo("").contains(OUTPUT_SECRET));
        assertFalse(local.appendTo("").contains("after retirement"));
        assertNull(attempt.fail("startup-exit", ERROR_SECRET));
      }
    }
  }

  @Test
  void dataAndEofAtTheDeadlineCannotBeatADelayedTailScheduler() {
    for (long offset : new long[] {0L, 1L}) {
      var now = new AtomicLong();
      try (var service =
          new EngineStartupDiagnostics(
              EngineStartupDiagnostics.Policy.production(), null, now::get)) {
        var attempt = sshAttempt(service, "eng-boundary", "MAIN_BOARD");
        attempt.attachRemoteStreams();
        attempt.streamEnded("stdout", null);
        synchronized (attempt) {
          attempt.fail("startup-exit", ERROR_SECRET);
          // Keep the scheduler outside the monitor until both late reader events have arrived.
          now.set(
              TimeUnit.MILLISECONDS.toNanos(
                      EngineStartupDiagnostics.Policy.production().deadlineMillis())
                  + offset);
          attempt.output("stderr", OUTPUT_SECRET);
          attempt.streamEnded("stderr", null);
          assertEquals("timeout", reason(attempt.snapshot()));
          assertEquals("partial", attempt.snapshot().toJson().getString("collectionState"));
          assertEquals("", attempt.snapshot().toJson().getString("stderr"));
          assertFalse(attempt.collectingOutput());
        }
      }
    }
  }

  @Test
  void eofAtTheDeadlineCannotPromoteAnAlreadyObservedPartialTail() {
    var now = new AtomicLong();
    try (var service =
        new EngineStartupDiagnostics(
            EngineStartupDiagnostics.Policy.production(), null, now::get)) {
      var attempt = sshAttempt(service, "eng-eof-boundary", "MAIN_BOARD");
      attempt.attachRemoteStreams();
      attempt.streamEnded("stdout", null);
      synchronized (attempt) {
        attempt.fail("startup-exit", ERROR_SECRET);
        attempt.output("stderr", OUTPUT_SECRET);
        now.set(
            TimeUnit.MILLISECONDS.toNanos(
                EngineStartupDiagnostics.Policy.production().deadlineMillis()));
        attempt.streamEnded("stderr", null);
        assertEquals("timeout", reason(attempt.snapshot()));
        assertEquals("[SSH stderr omitted]", attempt.snapshot().toJson().getString("stderr"));
        assertFalse(attempt.collectingOutput());
      }
    }
  }

  @Test
  void normalRetirementBeforeFailureCannotRestartCollection() {
    var published = new CopyOnWriteArrayList<EngineStartupDiagnostic>();
    try (var service =
        new EngineStartupDiagnostics(
            EngineStartupDiagnostics.Policy.production(), published::add)) {
      var retired = sshAttempt(service, "eng-retired", "MAIN_BOARD");
      retired.attachRemoteStreams(4);
      retired.cancel();
      retired.output("stderr", OUTPUT_SECRET);
      retired.streamEnded("stdout", ERROR_SECRET);
      assertFalse(retired.collectingOutput());
      assertNull(retired.fail("startup-exit", ERROR_SECRET));
      assertNull(retired.snapshot());
      assertTrue(published.isEmpty());
    }
  }

  @Test
  void lateReaderEventsCannotChangeTheReplacementAttempt() {
    try (var service =
        new EngineStartupDiagnostics(
            EngineStartupDiagnostics.Policy.production(), null, () -> 0L)) {
      var old = sshAttempt(service, "same-owner", "MAIN_BOARD");
      old.attachRemoteStreams(5);
      old.streamEnded("stdout", null);
      old.fail("startup-exit", ERROR_SECRET);
      old.cancel();
      var retired = old.snapshot();

      var replacement = sshAttempt(service, "same-owner", "MAIN_BOARD");
      replacement.attachRemoteStreams(6);
      replacement.streamEnded("stdout", null);
      var initial = replacement.fail("startup-exit", ERROR_SECRET);
      old.output("stderr", OUTPUT_SECRET);
      old.streamEnded("stderr", null);
      assertSame(retired, old.snapshot());
      assertSame(initial, replacement.snapshot());
      assertEquals("", initial.toJson().getString("stderr"));
      assertNotEquals(old.id(), replacement.id());

      replacement.output("stderr", OUTPUT_SECRET);
      replacement.streamEnded("stderr", null);
      assertEquals(replacement.id(), replacement.snapshot().attemptId());
      assertEquals("same-owner", replacement.snapshot().engineId());
      assertEquals("completed", replacement.snapshot().toJson().getString("collectionState"));
      assertEquals(
          6, replacement.snapshot().toJson().getJSONObject("launch").getLong("readerIncarnation"));
      assertNoRemoteText(replacement.snapshot());
    }
  }

  @Test
  void connectionFailureBeforeReadersIsImmediateAndMetadataOnly() {
    try (var service =
        new EngineStartupDiagnostics(EngineStartupDiagnostics.Policy.production(), null)) {
      var attempt = sshAttempt(service, "eng-connect", "ANALYSIS");
      var failure = attempt.fail("remote-connect", new IllegalStateException(ERROR_SECRET));
      assertEquals("completed", failure.toJson().getString("collectionState"));
      assertFalse(attempt.collectingOutput());
      assertNoRemoteText(failure);
    }
  }

  @Test
  void externalSshProcessCreationKeepsItsCapturedCommandPrivate() {
    try (var service =
        new EngineStartupDiagnostics(EngineStartupDiagnostics.Policy.production(), null)) {
      var command = List.of("plink", COMMAND_SECRET);
      for (var visibility : EngineCommandVisibility.values()) {
        var attempt = service.begin("eng-plink", "ANALYSIS", command, true, visibility,
            EngineStartupDiagnostics.Transport.SSH);
        attempt.capture(new ProcessBuilder(command).directory(new java.io.File(COMMAND_SECRET)));
        attempt.output("stderr", OUTPUT_SECRET);
        var failure = attempt.fail("process-create", new IllegalStateException(ERROR_SECRET));
        assertTrue(failure.toJson().getJSONObject("launch").getBoolean("local"));
        assertEquals(
            "final", failure.toJson().getJSONObject("launch").getString("environmentState"));
        assertNoRemoteText(failure);
      }
    }
  }

  @Test
  void remoteReadErrorPreservesItsStateWithoutItsExceptionText() {
    try (var service =
        new EngineStartupDiagnostics(
            EngineStartupDiagnostics.Policy.production(), null, () -> 0L)) {
      var attempt = sshAttempt(service, "eng-read-error", "ANALYSIS");
      attempt.attachRemoteStreams(8);
      attempt.streamEnded("stdout", ERROR_SECRET);
      attempt.fail("startup-exit", ERROR_SECRET);
      attempt.output("stderr", OUTPUT_SECRET);
      attempt.streamEnded("stderr", null);
      assertEquals("read-error", reason(attempt.snapshot()));
      assertEquals("partial", attempt.snapshot().toJson().getString("collectionState"));
      assertNoRemoteText(attempt.snapshot());
    }
  }

  @Test
  void knownAttemptOwnsTheFallbackIdentityAndSshProjection() {
    try (var service =
        new EngineStartupDiagnostics(EngineStartupDiagnostics.Policy.production(), null)) {
      var attempt = sshAttempt(service, "eng-existing", "ANALYSIS");
      attempt.attachRemoteStreams(7);
      var basic = EngineStartupDiagnostic.basic(COMMAND, COMMAND_SECRET, ERROR_SECRET,
          EngineCommandVisibility.VISIBLE, false);
      var first = attempt.snapshotOrFallback(basic);
      var second = attempt.snapshotOrFallback(basic);
      for (var snapshot : List.of(first, second)) {
        assertEquals(attempt.id(), snapshot.attemptId());
        assertEquals("eng-existing", snapshot.engineId());
        assertEquals("ANALYSIS", snapshot.toJson().getString("launchPurpose"));
        assertEquals(7, snapshot.toJson().getJSONObject("launch").getLong("readerIncarnation"));
        assertNoRemoteText(snapshot);
      }
      attempt.streamEnded("stdout", null);
      attempt.streamEnded("stderr", null);
      var failure = attempt.fail("startup-exit", ERROR_SECRET);
      assertSame(failure, attempt.snapshotOrFallback(basic));
    }
  }

  @Test
  void sharedSshSnapshotRejectsFutureLocalDetailFields() {
    var local = EngineStartupDiagnostic.basic(COMMAND, COMMAND_SECRET, ERROR_SECRET,
        EngineCommandVisibility.VISIBLE, false).toJson();
    local.put("futureDebugDetail", OUTPUT_SECRET);
    local.put("phase", ERROR_SECRET);
    local.put("stdout", OUTPUT_SECRET);
    local.put("stderr", OUTPUT_SECRET);
    local.put("findings", new JSONArray().put(new JSONObject().put("detail", OUTPUT_SECRET)));
    local.getJSONObject("launch").put("futureLaunchDetail", COMMAND_SECRET);
    local.getJSONObject("sources").getJSONObject("basic").put("checkedScope", OUTPUT_SECRET);
    local
        .getJSONObject("sources")
        .put("futureCollector", new JSONObject().put("detail", OUTPUT_SECRET));
    var shared = new EngineStartupDiagnostic(local, 4096, true);
    assertEquals("unknown", shared.toJson().getString("phase"));
    assertFalse(shared.toJson().has("futureDebugDetail"));
    assertFalse(shared.toJson().getJSONObject("sources").has("futureCollector"));
    assertNoRemoteText(shared);

    assertNoRemoteText(
        EngineStartupDiagnostic.basic(
            COMMAND, COMMAND_SECRET, ERROR_SECRET, EngineCommandVisibility.VISIBLE, true));
  }

  @Test
  void visibleLocalAndOtherRemoteTransportsKeepTheirPublicDiagnostics() {
    try (var service =
        new EngineStartupDiagnostics(EngineStartupDiagnostics.Policy.production(), null)) {
      for (boolean local : List.of(true, false)) {
        // local=false alone is not SSH provenance; an ssh or plink argv is (see
        // EngineStartupDiagnosticsTest.sshArgvStaysPrivateWithoutTheOwnersWord).
        var command = List.of("remote-engine", "public-positional-value");
        var attempt = service.begin("eng-public", "ANALYSIS", command, local,
            EngineCommandVisibility.VISIBLE, EngineStartupDiagnostics.Transport.OTHER);
        attempt.capture(new ProcessBuilder(command));
        attempt.output("stderr", "public engine detail");
        var failure = attempt.fail("process-create", "public failure");
        assertFalse(attempt.isSsh());
        assertEquals("public engine detail", failure.toJson().getString("stderr"));
        assertEquals("public failure", failure.toJson().getString("originalError"));
        assertTrue(failure.shareText().contains("public-positional-value"));
        assertEquals(
            "remote-engine", failure.toJson().getJSONObject("launch").getString("executable"));
      }
    }
  }

  private static EngineStartupDiagnostics.Attempt sshAttempt(
      EngineStartupDiagnostics service, String engineId, String purpose) {
    return service.begin(engineId, purpose, COMMAND, false, EngineCommandVisibility.VISIBLE,
        EngineStartupDiagnostics.Transport.SSH);
  }

  private static String reason(EngineStartupDiagnostic diagnostic) {
    return diagnostic
        .toJson()
        .getJSONObject("sources")
        .getJSONObject("process-tail")
        .getString("terminalReason");
  }

  private static void assertNoRemoteText(EngineStartupDiagnostic diagnostic) {
    String text = diagnostic.toJson() + diagnostic.shareText();
    for (String secret : List.of(COMMAND_SECRET, OUTPUT_SECRET, ERROR_SECRET))
      assertFalse(text.contains(secret), text);
    var json = diagnostic.toJson();
    assertEquals("ssh", json.getJSONObject("launch").getString("transport"));
    for (String key : List.of("configuredCommand", "executable", "arguments", "cwd"))
      assertFalse(json.getJSONObject("launch").has(key), key);
    assertEquals("", json.getString("originalError"));
  }
}
