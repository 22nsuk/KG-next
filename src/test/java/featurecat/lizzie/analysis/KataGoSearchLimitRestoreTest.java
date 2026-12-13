package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class KataGoSearchLimitRestoreTest {
  private static final String BIG = "1125899906842624";
  private static final List<String> ALL = KataGoSearchLimitRestore.LIMIT_KEYS;
  private static final List<String> NONE_HELD = List.of();

  @Test
  void fallbackClockMatchesKataGosStartupClock() {
    // gtp.cpp: mainTime 1.0, byoYomiTime 5.0, byoYomiPeriods 5 (upstream 47aadc08 :2238-2246).
    assertEquals(
        "kata-time_settings byoyomi 1 5 5", KataGoSearchLimitRestore.FALLBACK_CLOCK_COMMAND);
    assertEquals("kata-time_settings none", KataGoSearchLimitRestore.NO_CLOCK_COMMAND);
    assertEquals(List.of("maxVisits", "maxPlayouts", "maxTime"), ALL);
    assertEquals(List.of("maxVisits", "maxTime"), KataGoSearchLimitRestore.WEB_SOCKET_LIMIT_KEYS);
  }

  @ParameterizedTest
  @CsvSource({
    "maxVisits, 1125899906842624, true",
    "maxVisits, 1125899906842625, true",
    "maxVisits, 1125899906842623, false",
    "maxVisits, 500, false",
    "maxPlayouts, 1125899906842624, true",
    "maxPlayouts, 100, false",
    "maxTime, 1e+20, true",
    "maxTime, 1e20, true",
    "maxTime, 100000000000000000000, true",
    "maxTime, 1.5e20, true",
    "maxTime, 9.99e19, false",
    "maxTime, 5, false",
    "maxTime, abc, false",
    "ponderingEnabled, 1e+20, false",
  })
  void builtInDefaultIsKataGosOwnValueOrBeyond(String key, String value, boolean expected) {
    assertEquals(expected, KataGoSearchLimitRestore.isBuiltInDefault(key, value));
  }

  @Test
  void blankValuesAreNeverTheDefault() {
    assertFalse(KataGoSearchLimitRestore.isBuiltInDefault("maxTime", ""));
    assertFalse(KataGoSearchLimitRestore.isBuiltInDefault("maxTime", null));
  }

  @ParameterizedTest
  @CsvSource({
    "maxVisits, 1125899906842624, true, kata-set-param maxVisits",
    "maxVisits, 1125899906842624, false, kata-set-param maxVisits 1125899906842624",
    "maxVisits, 500, true, kata-set-param maxVisits 500",
    "maxPlayouts, 1125899906842624, true, kata-set-param maxPlayouts",
    "maxTime, 1e+20, true, kata-set-param maxTime",
    "maxTime, 1e+20, false, kata-set-param maxTime 1e+20",
    "maxTime, 10, true, kata-set-param maxTime 10",
    "ponderingEnabled, true, true, kata-set-param ponderingEnabled true",
  })
  void restoreCommandDeletesOnlyABuiltInDefaultWhenAllowed(
      String key, String value, boolean delete, String expected) {
    assertEquals(expected, KataGoSearchLimitRestore.restoreCommand(key, value, delete));
  }

  @Test
  void writesAndClocksAreRecognizedWithOrWithoutACommandId() {
    assertEquals("maxTime", KataGoSearchLimitRestore.writtenLimitKey("kata-set-param maxTime 5"));
    assertEquals(
        "maxVisits", KataGoSearchLimitRestore.writtenLimitKey("12 kata-set-param maxVisits 100"));
    assertEquals(
        "maxPlayouts", KataGoSearchLimitRestore.writtenLimitKey("kata-set-param maxPlayouts"));
    assertNull(KataGoSearchLimitRestore.writtenLimitKey("kata-set-param analysisWideRootNoise 0"));
    assertNull(KataGoSearchLimitRestore.writtenLimitKey("kata-get-param maxTime"));
    assertNull(KataGoSearchLimitRestore.writtenLimitKey("time_settings 0 5 1"));

    assertTrue(KataGoSearchLimitRestore.setsClock("kata-time_settings none"));
    assertTrue(KataGoSearchLimitRestore.setsClock("kata-time_settings byoyomi 600 30 3"));
    assertTrue(KataGoSearchLimitRestore.setsClock("time_settings 10 2 1"));
    assertTrue(KataGoSearchLimitRestore.setsClock("7 time_settings 0 5 1"));
    assertTrue(KataGoSearchLimitRestore.setsClock("kgs-time_settings byoyomi 0 5 1"));
    assertFalse(KataGoSearchLimitRestore.setsClock("kata-set-param maxTime 5"));
    assertFalse(KataGoSearchLimitRestore.setsClock("kata-list_time_settings"));
  }

  @Test
  void fixedTimeGameOnAConfigWithoutLimitsGetsTheKeyDeletedAndTheFallbackClockBack() {
    KataGoSearchLimitRestore.State state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange(null, true);
    assertEquals(-1L, state.recordChange("maxTime", false), "one read per round");
    readUnlimited(state, round);

    assertEquals(
        List.of("kata-set-param maxTime", KataGoSearchLimitRestore.FALLBACK_CLOCK_COMMAND),
        acknowledgeRestores(state, ALL, true, true, NONE_HELD));
    assertEquals(List.of(), acknowledgeRestores(state, ALL, true, true, NONE_HELD));
  }

  @Test
  void bundledConfigGetsItsVisitsWrittenBackAndNoClock() {
    KataGoSearchLimitRestore.State state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange(null, true);
    state.recordChange("maxVisits", false);
    state.recordChange("maxPlayouts", false);
    state.recordBefore(round, "maxVisits", "500");
    state.recordBefore(round, "maxPlayouts", BIG);
    state.recordBefore(round, "maxTime", "1e+20");

    assertEquals(
        List.of(
            "kata-set-param maxVisits 500",
            "kata-set-param maxPlayouts",
            KataGoSearchLimitRestore.NO_CLOCK_COMMAND),
        acknowledgeRestores(state, ALL, true, true, NONE_HELD));
  }

  @Test
  void limitsWithoutATimeCommandLeaveTheClockAlone() {
    KataGoSearchLimitRestore.State state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange("maxVisits", false);
    state.recordChange("maxPlayouts", false);
    readUnlimited(state, round);

    assertEquals(
        List.of("kata-set-param maxVisits", "kata-set-param maxPlayouts"),
        acknowledgeRestores(state, ALL, true, true, NONE_HELD));
  }

  @Test
  void anEngineWithoutTheValuelessFormGetsTheDefaultsWrittenBack() {
    KataGoSearchLimitRestore.State state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange("maxTime", true);
    readUnlimited(state, round);

    assertEquals(
        List.of("kata-set-param maxTime 1e+20", KataGoSearchLimitRestore.FALLBACK_CLOCK_COMMAND),
        acknowledgeRestores(state, ALL, false, true, NONE_HELD));
  }

  @Test
  void unknownEarlierValuesWaitForALaterRestore() {
    KataGoSearchLimitRestore.State state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange("maxTime", true);
    state.recordBefore(round, "maxVisits", BIG);
    state.recordBefore(round, "maxPlayouts", BIG);

    assertEquals(List.of(), acknowledgeRestores(state, ALL, true, true, NONE_HELD));
    assertFalse(state.beginWrite(), "a new game must not overwrite the pending baseline");

    state.recordBefore(round, "maxTime", "1e+20");
    assertEquals(
        List.of(
            "kata-set-param maxTime",
            KataGoSearchLimitRestore.FALLBACK_CLOCK_COMMAND),
        acknowledgeRestores(state, ALL, true, true, NONE_HELD));
  }

  @Test
  void anUnreadableValueKeepsItsLimitAndTheClockButRestoresTheRest() {
    KataGoSearchLimitRestore.State state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange("maxTime", true);
    state.recordChange("maxVisits", false);
    state.recordBefore(round, "maxVisits", BIG);
    state.recordBefore(round, "maxPlayouts", BIG);
    state.recordBefore(round, "maxTime", "");

    assertEquals(
        List.of("kata-set-param maxVisits"), acknowledgeRestores(state, ALL, true, true, NONE_HELD));
    assertEquals(List.of(), acknowledgeRestores(state, ALL, true, true, NONE_HELD));
  }

  @Test
  void aLimitAnotherOwnerHoldsWaitsUntilItIsReleased() {
    KataGoSearchLimitRestore.State state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange("maxTime", true);
    readUnlimited(state, round);

    assertEquals(
        List.of(KataGoSearchLimitRestore.FALLBACK_CLOCK_COMMAND),
        acknowledgeRestores(state, ALL, true, true, List.of("maxTime")));
    assertEquals(
        List.of("kata-set-param maxTime"), acknowledgeRestores(state, ALL, true, true, NONE_HELD));
  }

  @Test
  void webSocketRestoresItsReadableLimitsExplicitlyAndForgetsTheRest() {
    KataGoSearchLimitRestore.State state = new KataGoSearchLimitRestore.State();
    List<String> webSocket = KataGoSearchLimitRestore.WEB_SOCKET_LIMIT_KEYS;
    long round = state.recordChange("maxTime", true);
    state.recordChange("maxPlayouts", false);
    state.recordBefore(round, "maxVisits", "256");
    state.recordBefore(round, "maxTime", "1e+20");

    assertEquals(
        List.of("kata-set-param maxTime 1e+20"),
        acknowledgeRestores(state, webSocket, false, false, NONE_HELD));
    assertTrue(state.recordChange("maxTime", false) >= 0L, "nothing was left over");
  }

  @Test
  void aNewRoundReadsAgainAndIgnoresLateAnswersFromTheOldOne() {
    KataGoSearchLimitRestore.State state = new KataGoSearchLimitRestore.State();
    long first = state.recordChange("maxVisits", false);
    state.recordBefore(first, "maxVisits", BIG);
    state.recordBefore(first, "maxPlayouts", BIG);
    assertEquals(
        List.of("kata-set-param maxVisits"), acknowledgeRestores(state, ALL, true, true, NONE_HELD));

    long second = state.recordChange("maxTime", true);
    assertTrue(second > first);
    state.recordBefore(first, "maxTime", "1e+20");
    state.recordBefore(second, "maxVisits", BIG);
    state.recordBefore(second, "maxPlayouts", BIG);
    assertEquals(
        List.of(), acknowledgeRestores(state, ALL, true, true, NONE_HELD), "first round's answer");

    state.recordBefore(second, "maxTime", "3");
    assertEquals(
        List.of("kata-set-param maxTime 3", KataGoSearchLimitRestore.NO_CLOCK_COMMAND),
        acknowledgeRestores(state, ALL, true, true, NONE_HELD));
  }

  @Test
  void anIncompleteReadAheadIsGivenUpSoTheFirstChangeReadsAgain() {
    KataGoSearchLimitRestore.State state = new KataGoSearchLimitRestore.State();
    long ahead = state.beginRead();
    state.recordBefore(ahead, "maxVisits", "500");
    state.abandonIncompleteRead(ahead, ALL);

    long reread = state.recordChange("maxVisits", false);
    assertTrue(reread > ahead, "the first change reads again");
    state.recordBefore(ahead, "maxVisits", "7");
    state.recordBefore(reread, "maxVisits", "500");
    state.recordBefore(reread, "maxPlayouts", BIG);
    state.recordBefore(reread, "maxTime", "1e+20");
    assertEquals(
        List.of("kata-set-param maxVisits 500"),
        acknowledgeRestores(state, ALL, true, true, NONE_HELD),
        "a late answer from the abandoned round is ignored");
  }

  @Test
  void aCompleteReadAheadOrOneAChangeAlreadyFollowsIsKept() {
    KataGoSearchLimitRestore.State complete = new KataGoSearchLimitRestore.State();
    long round = complete.beginRead();
    readUnlimited(complete, round);
    complete.abandonIncompleteRead(round, ALL);
    assertEquals(-1L, complete.recordChange("maxVisits", false), "no second read");
    assertEquals(
        List.of("kata-set-param maxVisits"),
        acknowledgeRestores(complete, ALL, true, true, NONE_HELD));

    KataGoSearchLimitRestore.State webSocket = new KataGoSearchLimitRestore.State();
    long webSocketRound = webSocket.beginRead();
    webSocket.recordBefore(webSocketRound, "maxVisits", "256");
    webSocket.recordBefore(webSocketRound, "maxTime", "1e+20");
    webSocket.abandonIncompleteRead(
        webSocketRound, KataGoSearchLimitRestore.WEB_SOCKET_LIMIT_KEYS);
    assertEquals(-1L, webSocket.recordChange("maxVisits", false), "maxPlayouts is never read");

    KataGoSearchLimitRestore.State changed = new KataGoSearchLimitRestore.State();
    long early = changed.beginRead();
    changed.recordBefore(early, "maxVisits", "500");
    assertEquals(-1L, changed.recordChange("maxVisits", false));
    changed.abandonIncompleteRead(early, ALL);
    assertEquals(
        List.of("kata-set-param maxVisits 500"),
        acknowledgeRestores(changed, ALL, true, true, NONE_HELD),
        "values read ahead of a change stay its baseline");
  }

  @Test
  void oneFiniteEarlierLimitSettlesTheClockBeforeTheOthersAreKnown() {
    KataGoSearchLimitRestore.State state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange("maxTime", true);
    state.recordBefore(round, "maxVisits", "500");

    assertEquals(
        List.of(KataGoSearchLimitRestore.NO_CLOCK_COMMAND),
        acknowledgeRestores(state, ALL, true, true, NONE_HELD));
    state.recordBefore(round, "maxTime", "1e+20");
    assertEquals(
        List.of("kata-set-param maxTime"), acknowledgeRestores(state, ALL, true, true, NONE_HELD));
  }

  @Test
  void aCommandThatChangesNothingStartsNoRound() {
    KataGoSearchLimitRestore.State state = new KataGoSearchLimitRestore.State();
    assertEquals(-1L, state.recordChange(null, false));
    assertEquals(List.of(), acknowledgeRestores(state, ALL, true, true, NONE_HELD));
  }

  @Test
  void restoreFailureRetainsBaselineAndStaleAcknowledgementCannotSettleRetry() {
    var state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange("maxVisits", false);
    state.recordBefore(round, "maxVisits", "500");
    state.requestRestore();
    var first = state.claimRestoreCommands(ALL, true, true, NONE_HELD).get(0);
    assertEquals("kata-set-param maxVisits 500", first.command());
    assertTrue(state.isRestorePending());
    assertFalse(state.beginWrite());
    assertEquals(List.of(), state.claimRestoreCommands(ALL, true, true, NONE_HELD));
    state.settleRestore(first, false);
    assertTrue(state.isRestorePending());
    assertEquals(List.of(), state.claimRestoreCommands(ALL, true, true, NONE_HELD));

    state.requestRestore();
    var retry = state.claimRestoreCommands(ALL, true, true, NONE_HELD).get(0);
    assertEquals(first.command(), retry.command());
    state.settleRestore(first, true);
    assertTrue(state.isRestorePending(), "only this dispatch's response can settle it");
    state.settleRestore(retry, true);
    assertFalse(state.isRestorePending());
    assertTrue(state.beginWrite());
    state.finishWrite();
  }

  @Test
  void aLimitReadWhileHeldIsReadAgainOnceReleasedAndThenSettlesTheClock() {
    var state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange("maxTime", true);
    state.recordBefore(round, "maxVisits", BIG);
    state.recordBefore(round, "maxPlayouts", BIG);
    state.recordHeldAtRead(round, "maxTime");
    state.requestRestore();

    assertEquals(List.of(), state.claimRereads(ALL, true, List.of("maxTime")), "still held");
    assertEquals(List.of(), state.claimRestoreCommands(ALL, true, true, List.of("maxTime")));
    var reread = state.claimRereads(ALL, true, NONE_HELD);
    assertEquals(List.of(new KataGoSearchLimitRestore.State.Reread(round, "maxTime")), reread);
    assertEquals(List.of(), state.claimRereads(ALL, true, NONE_HELD), "one reread at a time");
    assertEquals(List.of(), state.claimRestoreCommands(ALL, true, true, NONE_HELD), "clock waits");

    assertTrue(state.settleReread(
        reread.get(0), new KataGoSearchLimitRestore.LimitValue("1e+20", null)));
    assertEquals(
        List.of("kata-set-param maxTime", KataGoSearchLimitRestore.FALLBACK_CLOCK_COMMAND),
        acknowledgeRestores(state, ALL, true, true, NONE_HELD));
    assertFalse(state.isRestorePending());
  }

  @Test
  void aRereadIsSentAgainWhenNotAdmittedOrHeldAgainButNotForAnUnneededLimit() {
    var state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange("maxVisits", false);
    state.recordHeldAtRead(round, "maxVisits");
    state.recordHeldAtRead(round, "maxTime");
    state.recordBefore(round, "maxPlayouts", BIG);
    state.requestRestore();

    var first = state.claimRereads(ALL, true, NONE_HELD);
    assertEquals(
        List.of(new KataGoSearchLimitRestore.State.Reread(round, "maxVisits")),
        first,
        "maxTime neither changed nor decides a clock");
    state.cancelReread(first.get(0));
    var second = state.claimRereads(ALL, true, NONE_HELD);
    assertEquals(first, second, "a reread that was not admitted is sent again");
    state.cancelReread(second.get(0));
    assertEquals(List.of(), state.claimRereads(ALL, true, List.of("maxVisits")));
    var third = state.claimRereads(ALL, true, NONE_HELD);
    assertEquals(first, third, "held again, read after release");

    assertTrue(state.settleReread(
        third.get(0), new KataGoSearchLimitRestore.LimitValue("500", null)));
    assertEquals(
        List.of("kata-set-param maxVisits 500"),
        acknowledgeRestores(state, ALL, true, true, NONE_HELD));
    assertFalse(state.isRestorePending());
  }

  @Test
  void anErrorAnswerToARereadKeepsTheRestorePendingAndANewRoundForgetsTheHold() {
    var state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange("maxVisits", false);
    state.recordHeldAtRead(round, "maxVisits");
    state.requestRestore();
    var reread = state.claimRereads(ALL, true, NONE_HELD);
    assertFalse(state.settleReread(
        reread.get(0), new KataGoSearchLimitRestore.LimitValue("", null)));
    assertTrue(state.isRestorePending(), "an unreadable value stays unknown");
    assertEquals(reread, state.claimRereads(ALL, true, NONE_HELD), "a later dispatch tries again");

    var fresh = new KataGoSearchLimitRestore.State();
    long read = fresh.beginRead();
    fresh.recordHeldAtRead(read, "maxVisits");
    fresh.abandonIncompleteRead(read, ALL);
    long next = fresh.recordChange("maxVisits", false);
    assertTrue(next > read);
    fresh.requestRestore();
    assertEquals(List.of(), fresh.claimRereads(ALL, true, NONE_HELD), "the old hold is forgotten");
    fresh.recordHeldAtRead(read, "maxVisits");
    assertEquals(List.of(), fresh.claimRereads(ALL, true, NONE_HELD), "a late old-round hold");
    fresh.recordBefore(next, "maxVisits", "500");
    assertEquals(
        List.of("kata-set-param maxVisits 500"),
        acknowledgeRestores(fresh, ALL, true, true, NONE_HELD));
  }

  @Test
  void aRetiredRereadCannotSettleTheReplacementForTheSameKey() {
    var state = new KataGoSearchLimitRestore.State();
    long round = state.recordChange("maxVisits", false);
    state.recordHeldAtRead(round, "maxVisits");
    state.requestRestore();
    var old = state.claimRereads(ALL, true, NONE_HELD).get(0);
    state.cancelReread(old);
    var retry = state.claimRereads(ALL, true, NONE_HELD).get(0);
    assertFalse(state.settleReread(old, new KataGoSearchLimitRestore.LimitValue("50", true)));
    state.cancelReread(old);
    assertEquals(List.of(), state.claimRereads(ALL, true, NONE_HELD));
    assertTrue(state.isRestorePending());
    assertTrue(state.settleReread(retry, new KataGoSearchLimitRestore.LimitValue("500", true)));
    assertEquals(List.of("kata-set-param maxVisits 500"),
        acknowledgeRestores(state, ALL, true, true, NONE_HELD));
    assertFalse(state.isRestorePending());
  }

  @Test
  void numericDefaultHasDifferentRestoreCommandsWhenPresentAndWhenAbsent() {
    for (boolean configured : new boolean[] {true, false}) {
      var state = new KataGoSearchLimitRestore.State();
      long round = state.recordChange("maxVisits", true);
      state.recordBefore(round, "maxVisits", new KataGoSearchLimitRestore.LimitValue(BIG, configured));
      state.recordBefore(round, "maxPlayouts", new KataGoSearchLimitRestore.LimitValue(BIG, false));
      state.recordBefore(round, "maxTime", new KataGoSearchLimitRestore.LimitValue("1e20", false));
      state.requestRestore();
      assertEquals(
          configured
              ? List.of("kata-set-param maxVisits " + BIG, KataGoSearchLimitRestore.NO_CLOCK_COMMAND)
              : List.of("kata-set-param maxVisits", KataGoSearchLimitRestore.FALLBACK_CLOCK_COMMAND),
          acknowledgeRestores(state, ALL, true, true, NONE_HELD));
      assertFalse(state.isRestorePending());
    }
  }

  @Test
  void readAheadOwnsTheBaselineUntilItSettlesOrIsCancelled() {
    var state = new KataGoSearchLimitRestore.State();
    long first = state.beginReadAhead();
    assertFalse(state.beginWrite(), "a different caller cannot write ahead of the snapshot");
    state.requestRestore();
    long next = state.beginReadAhead();
    assertTrue(next > first);
    state.finishReadAhead(first, ALL);
    assertFalse(state.beginWrite(), "old read completion must not release the new read");
    readUnlimited(state, next);
    state.finishReadAhead(next, ALL);
    assertTrue(state.beginWrite());
    state.finishWrite();
  }

  @Test
  void aRestoreRequestedDuringWriteAdmissionCannotOvertakeThatWrite() {
    var state = new KataGoSearchLimitRestore.State();
    assertTrue(state.beginWrite());
    long round = state.beginRead();
    state.recordBefore(round, "maxVisits", "500");
    state.requestRestore();
    assertTrue(state.isRestorePending());
    assertEquals(List.of(), state.claimRestoreCommands(ALL, true, true, NONE_HELD));
    state.recordChange("maxVisits", false);
    assertTrue(state.finishWrite());
    var restore = state.claimRestoreCommands(ALL, true, true, NONE_HELD).get(0);
    assertEquals("kata-set-param maxVisits 500", restore.command());
    state.settleRestore(restore, true);
    assertFalse(state.isRestorePending());
  }

  private static List<String> acknowledgeRestores(
      KataGoSearchLimitRestore.State state, Collection<String> keys,
      boolean deleteBuiltInDefault, boolean restoreClock, Collection<String> held) {
    state.requestRestore();
    var claims = state.claimRestoreCommands(keys, deleteBuiltInDefault, restoreClock, held);
    for (var claim : claims) state.settleRestore(claim, true);
    return claims.stream().map(KataGoSearchLimitRestore.State.Restore::command).toList();
  }

  private static void readUnlimited(KataGoSearchLimitRestore.State state, long round) {
    assertTrue(round >= 0L);
    state.recordBefore(round, "maxVisits", BIG);
    state.recordBefore(round, "maxPlayouts", BIG);
    state.recordBefore(round, "maxTime", "1e+20");
  }
}
