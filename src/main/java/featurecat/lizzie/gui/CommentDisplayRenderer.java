package featurecat.lizzie.gui;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.SGFParser.WinrateCommentSplit;
import java.util.Optional;

/**
 * Builds trusted HTML for displaying SGF comments as escaped plain text.
 *
 * <p>The retired AI commentary feature saved its answers inside the node comment between {@link
 * #SAVED_COMMENTARY_BEGIN} and {@link #SAVED_COMMENTARY_END}. Those blocks stay in the SGF untouched;
 * the display hides the markers and the stored metadata and shows the saved text as plain text under
 * a title.
 */
public final class CommentDisplayRenderer {
  static final String SAVED_COMMENTARY_BEGIN = "[LizzieYzy AI Commentary BEGIN]";
  static final String SAVED_COMMENTARY_END = "[LizzieYzy AI Commentary END]";
  private static final String SAVED_COMMENTARY_TITLE_KEY = "Comment.aiCommentaryTitle";

  private CommentDisplayRenderer() {}

  public static String render(String rawComment) {
    return render(rawComment, false);
  }

  public static String render(String rawComment, boolean separateMatchInfo) {
    String userComment = withoutSavedCommentary(rawComment);
    Optional<String> savedCommentary = savedCommentary(rawComment);
    String personalComment = userComment;
    String matchInfo = "";
    if (separateMatchInfo) {
      WinrateCommentSplit split = SGFParser.splitWinrateComment(userComment);
      personalComment = split.personalComment;
      matchInfo = split.matchInfo;
    }
    StringBuilder body = new StringBuilder("<html><body>");
    if (!personalComment.isEmpty()) {
      appendSgfComment(body, personalComment);
    }
    if (!personalComment.isEmpty() && !matchInfo.isEmpty()) {
      body.append("<div class='match-info-divider'>&nbsp;</div>");
    }
    if (!matchInfo.isEmpty()) {
      appendSgfComment(body, matchInfo);
    }
    boolean hasSgfText = !personalComment.isEmpty() || !matchInfo.isEmpty();
    if (savedCommentary.isPresent()) {
      if (hasSgfText) {
        body.append("<div class='comment-spacer'>&nbsp;</div>");
      }
      body.append("<div class='ai-commentary'>")
          .append("<div class='ai-commentary-title'><strong>")
          .append(escape(savedCommentaryTitle()))
          .append("</strong></div>")
          .append(plainTextToBodyHtml(savedCommentary.get()))
          .append("</div>");
    }
    return body.append("</body></html>").toString();
  }

  /** The text of the last complete saved block, without its markers and metadata lines. */
  static Optional<String> savedCommentary(String comment) {
    String source = normalizeLineEnds(comment);
    int searchFrom = source.length();
    while (searchFrom > 0) {
      int start = source.lastIndexOf(SAVED_COMMENTARY_BEGIN, searchFrom - 1);
      if (start < 0) {
        return Optional.empty();
      }
      int end = source.indexOf(SAVED_COMMENTARY_END, start + SAVED_COMMENTARY_BEGIN.length());
      if (end >= 0) {
        String block = source.substring(start + SAVED_COMMENTARY_BEGIN.length(), end).trim();
        int separator = block.indexOf("\n\n");
        String content = separator >= 0 ? block.substring(separator + 2).trim() : block;
        return content.isEmpty() ? Optional.empty() : Optional.of(content);
      }
      searchFrom = start;
    }
    return Optional.empty();
  }

  /** The comment with every complete saved block removed; unmatched markers stay as user text. */
  static String withoutSavedCommentary(String comment) {
    String remaining = comment == null ? "" : comment;
    int searchFrom = remaining.length();
    while (searchFrom > 0) {
      int start = remaining.lastIndexOf(SAVED_COMMENTARY_BEGIN, searchFrom - 1);
      if (start < 0) {
        break;
      }
      int end = remaining.indexOf(SAVED_COMMENTARY_END, start + SAVED_COMMENTARY_BEGIN.length());
      if (end < 0) {
        searchFrom = start;
        continue;
      }
      int after = end + SAVED_COMMENTARY_END.length();
      int removeStart =
          start >= 2 && remaining.charAt(start - 2) == '\n' && remaining.charAt(start - 1) == '\n'
              ? start - 2
              : start;
      remaining = remaining.substring(0, removeStart) + remaining.substring(after);
      searchFrom = removeStart;
    }
    return remaining;
  }

  private static String savedCommentaryTitle() {
    if (Lizzie.resourceBundle != null
        && Lizzie.resourceBundle.containsKey(SAVED_COMMENTARY_TITLE_KEY)) {
      return Lizzie.resourceBundle.getString(SAVED_COMMENTARY_TITLE_KEY);
    }
    return "AI Commentary";
  }

  private static void appendSgfComment(StringBuilder body, String text) {
    body.append("<div class='sgf-comment'>").append(plainTextToBodyHtml(text)).append("</div>");
  }

  private static String plainTextToBodyHtml(String text) {
    if (text == null || text.isEmpty()) {
      return "";
    }
    StringBuilder html = new StringBuilder();
    for (String line : normalizeLineEnds(text).split("\n", -1)) {
      html.append("<div>");
      if (line.isEmpty()) {
        html.append("&nbsp;");
      } else {
        appendEscapedPreservingWhitespace(html, line);
      }
      html.append("</div>");
    }
    return html.toString();
  }

  private static String escape(String text) {
    StringBuilder html = new StringBuilder();
    String source = text == null ? "" : text;
    for (int index = 0; index < source.length(); index++) {
      appendEscaped(html, source.charAt(index));
    }
    return html.toString();
  }

  private static void appendEscapedPreservingWhitespace(StringBuilder html, String text) {
    int consecutiveSpaces = 0;
    for (int index = 0; index < text.length(); index++) {
      char character = text.charAt(index);
      if (character == ' ') {
        consecutiveSpaces++;
        html.append(consecutiveSpaces == 1 ? " " : "&nbsp;");
      } else if (character == '\t') {
        consecutiveSpaces = 0;
        html.append("&nbsp;&nbsp;&nbsp;&nbsp;");
      } else {
        consecutiveSpaces = 0;
        appendEscaped(html, character);
      }
    }
  }

  private static void appendEscaped(StringBuilder html, char character) {
    switch (character) {
      case '&':
        html.append("&amp;");
        break;
      case '<':
        html.append("&lt;");
        break;
      case '>':
        html.append("&gt;");
        break;
      case '"':
        html.append("&quot;");
        break;
      case '\'':
        html.append("&#39;");
        break;
      default:
        html.append(character);
        break;
    }
  }

  private static String normalizeLineEnds(String value) {
    return value == null ? "" : value.replace("\r\n", "\n").replace('\r', '\n');
  }
}
