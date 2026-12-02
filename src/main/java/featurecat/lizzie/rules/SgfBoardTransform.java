package featurecat.lizzie.rules;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Applies the same board orientation to stones and to SGF properties with known point types. */
record SgfBoardTransform(int type, int width, int height) {
  private static final Set<String> POINT_LISTS =
      Set.of("AB", "AW", "AE", "CR", "DD", "MA", "SL", "SQ", "TR", "TB", "TW", "VW",
          "M", "L");

  boolean exchangesColors() {
    return type == 6;
  }

  int[] point(int x, int y) {
    return switch (type) {
      case 1 -> new int[] {width - 1 - y, x};
      case 2 -> new int[] {y, height - 1 - x};
      case 3 -> new int[] {width - 1 - x, y};
      case 4 -> new int[] {x, height - 1 - y};
      default -> new int[] {x, y};
    };
  }

  void updateProperties(BoardData data) {
    var properties = data.getProperties();
    // Game type and analysis belong to the old position. Preserve opaque foreign values verbatim.
    properties.keySet().removeIf(key -> key.equals("DZ") || key.equals("FIT") || SGFParser.isAnalysisTag(key));
    if (exchangesColors()) {
      properties.keySet().removeAll(List.of("PB", "PW", "BR", "WR", "BT", "WT", "RE", "HA", "V"));
      swap(properties, "AB", "AW");
      swap(properties, "TB", "TW");
      swap(properties, "GB", "GW");
      swap(properties, "BL", "WL");
      swap(properties, "OB", "OW");
      if (properties.containsKey("PL")) data.setProperty("PL", data.blackToPlay ? "B" : "W");
    } else {
      properties.replaceAll((key, values) ->
          POINT_LISTS.contains(key) || key.equals("LB") || key.equals("AR") || key.equals("LN")
              ? values.stream().map(value -> transformValue(key, value)).toList() : values);
    }
  }

  private static void swap(Map<String, List<String>> properties, String black, String white) {
    var blackValues = properties.remove(black);
    var whiteValues = properties.remove(white);
    if (whiteValues != null) properties.put(black, whiteValues);
    if (blackValues != null) properties.put(white, blackValues);
  }

  private String transformValue(String key, String value) {
    int colon = value.indexOf(':');
    int[] first = transformedPoint(colon < 0 ? value : value.substring(0, colon));
    if (first == null) return value;
    if (colon < 0) return coordinate(first[0], first[1]);
    if (key.equals("LB")) return coordinate(first[0], first[1]) + value.substring(colon);
    int[] last = transformedPoint(value.substring(colon + 1));
    if (last == null) return value;
    if (key.equals("AR") || key.equals("LN"))
      return coordinate(first[0], first[1]) + ":" + coordinate(last[0], last[1]);
    // The opposite corners of a compressed point list must stay in increasing order.
    return coordinate(Math.min(first[0], last[0]), Math.min(first[1], last[1])) + ":"
        + coordinate(Math.max(first[0], last[0]), Math.max(first[1], last[1]));
  }

  private int[] transformedPoint(String value) {
    int[] original = SgfDocument.parseBoardPoint(value, width, height);
    return original == null ? null : point(original[0], original[1]);
  }

  private String coordinate(int x, int y) {
    return SgfDocument.asCoord(x, y, width, height);
  }
}
