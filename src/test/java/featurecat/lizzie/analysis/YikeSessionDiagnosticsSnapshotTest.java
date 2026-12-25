package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class YikeSessionDiagnosticsSnapshotTest {
  @Test
  void emptySnapshotKeepsReadinessUnknownInsteadOfFalse() {
    YikeSessionDiagnosticsSnapshot snapshot = YikeSessionDiagnosticsSnapshot.empty();

    assertNull(snapshot.getListenerEnabled());
    assertNull(snapshot.getActiveSyncReady());
    assertNull(snapshot.getActiveGeometryReady());
    assertNull(snapshot.getPendingSyncReady());
    assertNull(snapshot.getPendingGeometryReady());
    assertNull(snapshot.getEffectiveGeometryReady());
    assertNull(snapshot.getPlacementGeometryAllowed());

    assertEquals("none", snapshot.getActiveSessionKey());
    assertEquals("none", snapshot.getPendingSessionKey());
    assertEquals("not captured", snapshot.getSummary());
  }

  @Test
  void keepsPendingGeometryReadyBeforeSyncReadyAndPlacementDenied() {
    YikeSessionDiagnosticsSnapshot snapshot =
        YikeSessionDiagnosticsSnapshot.builder()
            .listenerEnabled(true)
            .currentRouteKind("live-room")
            .currentSessionKey("room-current")
            .eventSessionKey("room-event")
            .activeSessionKey("room-active")
            .activeSyncReady(true)
            .activeGeometryReady(true)
            .activeBoardSize(19)
            .pendingSessionKey("room-pending")
            .pendingSyncReady(false)
            .pendingGeometryReady(true)
            .pendingBoardSize(19)
            .effectiveGeometrySessionKey("room-pending")
            .effectiveGeometryReady(true)
            .placementGeometryAllowed(false)
            .lastGeometryClearReason("route-change")
            .lastSessionSwitchReason("pending-not-sync-ready")
            .lastYikeDebugEventSummary("geometry-captured")
            .eventTimeMillis(22L)
            .source("online-dialog")
            .build();

    assertEquals(Boolean.FALSE, snapshot.getPendingSyncReady());
    assertEquals(Boolean.TRUE, snapshot.getPendingGeometryReady());
    assertEquals(Boolean.FALSE, snapshot.getPlacementGeometryAllowed());
    assertEquals("room-event", snapshot.getEventSessionKey());
    assertEquals(22L, snapshot.getEventTimeMillis());

    assertEquals("room-active", snapshot.getActiveSessionKey());
    assertEquals(Boolean.TRUE, snapshot.getActiveSyncReady());
    assertEquals(Boolean.TRUE, snapshot.getActiveGeometryReady());
    assertEquals("room-pending", snapshot.getPendingSessionKey());
    assertEquals("room-pending", snapshot.getEffectiveGeometrySessionKey());
    assertEquals(Boolean.TRUE, snapshot.getEffectiveGeometryReady());
    assertEquals("pending-not-sync-ready", snapshot.getLastSessionSwitchReason());
    assertEquals("geometry-captured", snapshot.getLastYikeDebugEventSummary());
  }
}
