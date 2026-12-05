package featurecat.lizzie.rules;

import java.util.BitSet;

/** Encodes one recoloring snapshot for readers that can only place setup stones on empty points. */
final class SgfSetupRecolor {
  private static final String MARKER = "KGRC";
  private static final String VERSION = "KG-next/1";

  private SgfSetupRecolor() {}

  static String removalStage(BoardData data, BoardData parent, BitSet points, int width, int height) {
    StringBuilder stage = null;
    for (int i = points.nextSetBit(0); i >= 0; i = points.nextSetBit(i + 1)) {
      if (parent.stones[i] == Stone.EMPTY || data.stones[i] == Stone.EMPTY
          || data.stones[i] == parent.stones[i]) continue;
      if (stage == null) stage = new StringBuilder(MARKER + "[" + VERSION + "]AE");
      stage.append('[').append(SgfDocument.asCoord(i / height, i % height, width, height)).append(']');
    }
    // The caller already wrote the first semicolon. The second starts the editable setup node.
    return stage == null ? "" : stage.append(';').toString();
  }

  static boolean isRemovalStage(SgfDocument document, int start, int end, SgfCancellation cancel) {
    var events = document.events();
    if (end < start + 2 || start == 0 || events.get(start - 1).kind() != ';'
        || !MARKER.equals(events.get(start).name()) || !VERSION.equals(events.get(start).rawValue())
        || end + 1 >= events.size() || events.get(end).kind() != ';') return false;
    // A genuine authored snapshot always starts with PL on export, including one which happened
    // to contain the marker. Its annotations, branches and explicit removals stay distinct.
    var player = events.get(end + 1);
    if (!"PL".equals(player.name()) || !("B".equals(player.rawValue()) || "W".equals(player.rawValue()))) {
      return false;
    }
    BitSet cleared = new BitSet();
    for (int i = start + 1; i < end; i++) {
      cancel.checkEvery(i);
      var e = events.get(i);
      if (!"AE".equals(e.name())) return false;
      int index = pointIndex(e, document);
      if (index < 0 || cleared.get(index)) return false;
      cleared.set(index);
    }
    BitSet reassigned = new BitSet();
    for (int i = end + 2; i < events.size() && events.get(i).kind() == 'P'; i++) {
      cancel.checkEvery(i);
      var e = events.get(i);
      switch (e.name()) {
        case "B", "W", "PL" -> { return false; }
        case "DD" -> { if (e.rawValue().equals("true")) return false; }
        case "AB", "AW", "AE" -> {
          int index = pointIndex(e, document);
          if (index < 0) return false;
          if (cleared.get(index)) {
            if ("AE".equals(e.name()) || reassigned.get(index)) return false;
            reassigned.set(index);
          }
        }
        default -> { }
      }
    }
    return cleared.equals(reassigned);
  }

  private static int pointIndex(SgfDocument.Event event, SgfDocument document) {
    int[] point = SgfDocument.parseBoardPoint(event.rawValue(), document.width(), document.height());
    return point == null ? -1 : point[0] * document.height() + point[1];
  }
}
