package featurecat.lizzie.rules;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Server-authored values before local review. These snapshots can be shared by history copies. */
final class OnlineReviewAnnotations {
  private record Mark(String property, String value) {}

  private final String comment;
  private final Map<String, List<Mark>> marksByPoint;
  private final String resultPrefix;

  private OnlineReviewAnnotations(String comment, Map<String, List<Mark>> marksByPoint, String resultPrefix) {
    this.comment = comment;
    this.marksByPoint = marksByPoint;
    this.resultPrefix = resultPrefix;
  }

  static OnlineReviewAnnotations capture(BoardData data, String result) {
    String comment = data.authoredComment();
    Map<String, List<Mark>> marks = data.getProperties().isEmpty() ? Map.of() : new LinkedHashMap<>();
    data.getProperties().forEach((property, values) -> {
      if (SGFParser.isMarkupProperty(property)) {
        for (String value : values) {
          String point = value.split(":", 2)[0];
          marks.computeIfAbsent(point, ignored -> new ArrayList<>()).add(new Mark(property, value));
        }
      }
    });
    String prefix = result.isBlank() ? "" : result + "\n";
    return new OnlineReviewAnnotations(comment, marks.isEmpty() ? Map.of() : marks, prefix);
  }

  /** Retain local changes wherever the server has left the same comment or marked point alone. */
  void mergeLocalEdits(BoardData local, OnlineReviewAnnotations incoming, BoardData target) {
    var edits = capture(local, "");
    String editedComment = edits.comment;
    // A previous terminal publication prepended the result to the tip for display and save.
    if (!resultPrefix.isEmpty() && editedComment != null && editedComment.startsWith(resultPrefix)) {
      editedComment = editedComment.substring(resultPrefix.length());
    }
    if (Objects.equals(comment, incoming.comment) && !Objects.equals(comment, editedComment)) {
      target.setAuthoredComment(editedComment);
    }
    if (marksByPoint.equals(edits.marksByPoint)) return;
    var points = new LinkedHashSet<>(marksByPoint.keySet());
    points.addAll(edits.marksByPoint.keySet());
    for (String point : points) {
      var original = marksByPoint.get(point);
      var edited = edits.marksByPoint.get(point);
      if (Objects.equals(original, edited) || !Objects.equals(original, incoming.marksByPoint.get(point))) {
        continue;
      }
      if (original != null) target.removeMarkupAt(point);
      if (edited != null) {
        for (Mark mark : edited) target.addProperty(mark.property(), mark.value());
      }
    }
  }
}
