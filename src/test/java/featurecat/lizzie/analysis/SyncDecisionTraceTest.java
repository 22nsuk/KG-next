package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SyncDecisionTraceTest {
  @Test
  void keepsFieldsForTheFourSnapshotRecoveryResults() {
    assertKeepsSnapshotFields("NO_CHANGE", "snapshot_matches_current");
    assertKeepsSnapshotFields("SINGLE_MOVE_RECOVERY", "single_move_recovery");
    assertKeepsSnapshotFields("HOLD", "conflict_hold");
    assertKeepsSnapshotFields("FORCE_REBUILD", "force_rebuild_removed_stone");
  }

  @Test
  void normalizesNullTextAndDefensivelyCopiesDiagnosticMaps() {
    Map<String, String> flags = new LinkedHashMap<>();
    flags.put("forceRebuildRequested", "true");
    Map<String, Integer> candidateStats = new LinkedHashMap<>();
    candidateStats.put("changedStoneCount", 3);

    SyncDecisionTrace trace =
        SyncDecisionTrace.builder(null, null)
            .platform(null)
            .windowKind(null)
            .source(null)
            .summary(null)
            .flags(flags)
            .candidateStats(candidateStats)
            .build();

    flags.put("forceRebuildRequested", "false");
    candidateStats.put("changedStoneCount", 9);

    assertEquals("UNKNOWN", trace.getResult());
    assertEquals("unknown_complete_snapshot_reason", trace.getReasonCode());
    assertEquals("unknown", trace.getPlatform());
    assertEquals("unknown", trace.getWindowKind());
    assertEquals("unknown", trace.getSource());
    assertEquals("", trace.getSummary());
    assertEquals("true", trace.getFlags().get("forceRebuildRequested"));
    assertEquals(3, trace.getCandidateStats().get("changedStoneCount"));
    assertThrows(UnsupportedOperationException.class, () -> trace.getFlags().put("x", "y"));
    assertThrows(UnsupportedOperationException.class, () -> trace.getCandidateStats().put("x", 1));
  }

  @Test
  void preservesTimestampSourceRemoteFingerprintAndDistinctMoveNumbers() {
    SyncDecisionTrace trace =
        SyncDecisionTrace.builder("HOLD", "conflict_hold")
            .platform("YIKE")
            .windowKind("LIVE_ROOM")
            .source("readboard")
            .summary("waiting for repeated conflict snapshot")
            .remoteContextFingerprint("ctx:8f3a2c11")
            .snapshotHash("8f3a2c11")
            .changedStoneCount(3)
            .removedStoneCount(0)
            .recoveryMoveNumber(40)
            .resolvedSnapshotMoveNumber(42)
            .resolvedSnapshotKind("SNAPSHOT")
            .firstSyncFrame(false)
            .shouldResumeAnalysis(false)
            .timestampMillis(1_780_147_922_000L)
            .epoch(7L)
            .build();

    assertEquals(1_780_147_922_000L, trace.getTimestampMillis());
    assertEquals(7L, trace.getEpoch());
    assertEquals("readboard", trace.getSource());
    assertEquals("ctx:8f3a2c11", trace.getRemoteContextFingerprint());
    assertEquals("8f3a2c11", trace.getSnapshotHash());
    assertEquals(40, trace.getRecoveryMoveNumber());
    assertEquals(42, trace.getResolvedSnapshotMoveNumber());
    assertEquals("SNAPSHOT", trace.getResolvedSnapshotKind());
    assertEquals("HOLD", trace.getResult());
    assertEquals("conflict_hold", trace.getReasonCode());
    assertEquals(3, trace.getChangedStoneCount());
    assertEquals(0, trace.getRemovedStoneCount());
  }

  @Test
  void defaultsRecoveryMoveNumberSeparatelyFromResolvedSnapshotMoveNumber() {
    SyncDecisionTrace trace =
        SyncDecisionTrace.builder("NO_CHANGE", "snapshot_matches_current")
            .resolvedSnapshotMoveNumber(123)
            .build();

    assertEquals(-1, trace.getRecoveryMoveNumber());
    assertEquals(123, trace.getResolvedSnapshotMoveNumber());
  }

  @Test
  void snapshotAndReportUseNonNullEmptyPlaceholdersAndImmutableMaps() {
    Map<String, String> syncFlags = new LinkedHashMap<>();
    syncFlags.put("awaitingFirstSyncFrame", "true");

    SyncDiagnosticsSnapshot sync =
        SyncDiagnosticsSnapshot.builder()
            .readBoardAttached(true)
            .source("readboard")
            .latestDecisionTrace(null)
            .stateFlags(syncFlags)
            .build();
    syncFlags.put("awaitingFirstSyncFrame", "false");

    assertNotNull(sync.getLatestDecisionTrace());
    assertTrue(sync.getLatestDecisionTrace().isEmpty());
    assertEquals("true", sync.getStateFlags().get("awaitingFirstSyncFrame"));
    assertThrows(UnsupportedOperationException.class, () -> sync.getStateFlags().put("x", "y"));

    YikeSessionDiagnosticsSnapshot yike =
        YikeSessionDiagnosticsSnapshot.builder()
            .listenerEnabled(true)
            .currentRouteKind("live-room")
            .activeSessionKey("room-a")
            .activeSyncReady(false)
            .activeGeometryReady(true)
            .effectiveGeometrySessionKey("room-a")
            .placementGeometryAllowed(false)
            .timestampMillis(11L)
            .source("online-dialog")
            .build();

    SyncDiagnosticsReport report =
        SyncDiagnosticsReport.builder()
            .syncSnapshot(sync)
            .yikeSnapshot(yike)
            .latestDecisionTrace(null)
            .capturedAtMillis(12L)
            .source("recorder")
            .build();

    assertNotNull(report.getSyncSnapshot());
    assertNotNull(report.getYikeSnapshot());
    assertNotNull(report.getLatestDecisionTrace());
    assertTrue(report.getLatestDecisionTrace().isEmpty());
    assertEquals(12L, report.getCapturedAtMillis());
    assertEquals("recorder", report.getSource());
  }

  @Test
  void hashSnapshotCodesIsStableAndDoesNotExposeFullBoard() {
    int[] snapshotCodes = {1, 2, 3, 4, 5, 6};

    String hash = SyncDecisionTrace.hashSnapshotCodes(snapshotCodes);
    snapshotCodes[0] = 99;

    assertEquals(hash, SyncDecisionTrace.hashSnapshotCodes(new int[] {1, 2, 3, 4, 5, 6}));
    assertEquals(8, hash.length());
    assertFalse(hash.equals(SyncDecisionTrace.hashSnapshotCodes(new int[] {6, 5, 4, 3, 2, 1})));
    assertFalse(hash.contains("1, 2, 3, 4, 5, 6"));
    assertEquals("none", SyncDecisionTrace.hashSnapshotCodes(null));
    assertEquals("none", SyncDecisionTrace.hashSnapshotCodes(new int[0]));
  }

  private static void assertKeepsSnapshotFields(String result, String reasonCode) {
    SyncDecisionTrace trace =
        SyncDecisionTrace.builder(result, reasonCode)
            .platform("YIKE")
            .windowKind("LIVE_ROOM")
            .changedStoneCount(3)
            .removedStoneCount(0)
            .snapshotHash("8f3a2c11")
            .timestampMillis(1_780_147_922_000L)
            .source("readboard")
            .build();

    assertEquals(result, trace.getResult());
    assertEquals(reasonCode, trace.getReasonCode());
    assertEquals("YIKE", trace.getPlatform());
    assertEquals("LIVE_ROOM", trace.getWindowKind());
    assertEquals(3, trace.getChangedStoneCount());
    assertEquals(0, trace.getRemovedStoneCount());
    assertEquals("8f3a2c11", trace.getSnapshotHash());
    assertEquals(1_780_147_922_000L, trace.getTimestampMillis());
  }
}
