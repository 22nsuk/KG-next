package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.AppLocale;
import featurecat.lizzie.Lizzie;
import java.util.ResourceBundle;
import org.junit.jupiter.api.Test;

class CommentDisplayRendererTest {
  @Test
  void rendersOrdinaryCommentAsEscapedPlainText() {
    String html = CommentDisplayRenderer.render("Line 1  aligned\n<script>bad()</script> & text");

    assertTrue(html.contains("Line 1 &nbsp;aligned"));
    assertTrue(html.contains("&lt;script&gt;bad()&lt;/script&gt; &amp; text"));
    assertFalse(html.contains("<script>"));
  }

  @Test
  void hidesSavedCommentaryMarkersAndMetadataAndShowsItsTextAsPlainText() {
    String stored =
        savedComment(
            "User <comment>\n\nSecond line",
            "# Review\n- **Good** move\n`D4` & <img src=x>",
            "test-model");

    String html = renderWithBundle(AppLocale.ENGLISH.loadBundle(), stored, false);

    assertTrue(html.contains("User &lt;comment&gt;"));
    assertTrue(html.contains("<div class='ai-commentary-title'><strong>AI Commentary</strong>"));
    assertTrue(html.contains("<div># Review</div><div>- **Good** move</div>"));
    assertTrue(html.contains("<div>`D4` &amp; &lt;img src=x&gt;</div>"));
    assertFalse(html.contains("<img"));
    assertFalse(html.contains("<h1>"));
    assertFalse(html.contains("LizzieYzy AI Commentary"));
    assertFalse(html.contains("generatedAt="));
    assertFalse(html.contains("model=test-model"));
  }

  @Test
  void titlesSavedCommentaryInTheCurrentLanguage() {
    String html =
        renderWithBundle(
            AppLocale.KOREAN.loadBundle(), savedComment("", "D4가 좋습니다.", "m"), false);

    assertTrue(html.contains("<strong>AI 해설</strong>"));
    assertTrue(html.contains("<div>D4가 좋습니다.</div>"));
  }

  @Test
  void preservesEmptyLinesInPlainComments() {
    String html = CommentDisplayRenderer.render("first\n\nlast");

    assertTrue(html.contains("<div>first</div><div>&nbsp;</div><div>last</div>"));
  }

  @Test
  void preservesUserWhitespaceAroundSavedCommentary() {
    String stored = savedComment("User line  \n", "# Review", "test");

    String html = CommentDisplayRenderer.render(stored);

    assertTrue(html.contains("<div>User line &nbsp;</div><div>&nbsp;</div>"));
    assertTrue(html.contains("<div># Review</div>"));
  }

  @Test
  void readsSavedCommentaryWrittenWithWindowsLineEnds() {
    String stored = savedComment("note", "first\nsecond", "m").replace("\n", "\r\n");

    String html = CommentDisplayRenderer.render(stored);

    assertTrue(html.contains("<div>first</div><div>second</div>"));
    assertFalse(html.contains("generatedAt="));
  }

  @Test
  void unmatchedMarkersStayVisibleAsUserText() {
    String comment = "Keep this [LizzieYzy AI Commentary BEGIN] fragment";

    String html = CommentDisplayRenderer.render(comment);

    assertTrue(html.contains("Keep this [LizzieYzy AI Commentary BEGIN] fragment"));
    assertFalse(html.contains("ai-commentary"));
    assertEquals(comment, CommentDisplayRenderer.withoutSavedCommentary(comment));
  }

  @Test
  void showsTheLastCompleteBlockAndHidesEveryBlockFromTheUserText() {
    String twice = savedComment(savedComment("note", "old answer", "m1"), "new answer", "m2");

    String html = CommentDisplayRenderer.render(twice);

    assertTrue(html.contains("<div>new answer</div>"));
    assertFalse(html.contains("old answer"));
    assertEquals("note", CommentDisplayRenderer.withoutSavedCommentary(twice));
  }

  @Test
  void showsEscapedMarkersInsideSavedTextLiterally() {
    String stored =
        savedComment("note", "Explanation [LizzieYzy AI Commentary END escaped] continues", "m");

    String html = CommentDisplayRenderer.render(stored);

    assertTrue(
        html.contains("<div>Explanation [LizzieYzy AI Commentary END escaped] continues</div>"));
  }

  @Test
  void separatesEnglishPersonalCommentaryFromMatchInfoWithDivider() {
    String html =
        renderWithBundle(
            AppLocale.ENGLISH.loadBundle(),
            "Looks like a fight.\n\n" + ENGLISH_KATA_MATCH_INFO);

    int personalAt = html.indexOf("Looks like a fight.");
    int dividerAt = html.indexOf("match-info-divider");
    int winRateAt = html.indexOf("win rate");
    assertTrue(personalAt >= 0);
    assertTrue(dividerAt > personalAt);
    assertTrue(winRateAt > dividerAt);
    assertTrue(html.contains("lead:"));
    assertTrue(html.contains("visits"));
    assertTrue(html.contains("komi:"));
  }

  @Test
  void separatesChinesePersonalCommentaryFromMatchInfoWithDivider() {
    String html =
        renderWithBundle(
            AppLocale.SIMPLIFIED_CHINESE.loadBundle(),
            "这手可以。\n\n" + CHINESE_KATA_MATCH_INFO);

    int personalAt = html.indexOf("这手可以。");
    int dividerAt = html.indexOf("match-info-divider");
    int winRateAt = html.indexOf("胜率");
    assertTrue(personalAt >= 0);
    assertTrue(dividerAt > personalAt);
    assertTrue(winRateAt > dividerAt);
    assertTrue(html.contains("领先"));
    assertTrue(html.contains("计算量"));
    assertTrue(html.contains("贴目"));
  }

  @Test
  void rendersMatchInfoWithoutDividerWhenThereIsNoPersonalCommentary() {
    String html = renderWithBundle(AppLocale.ENGLISH.loadBundle(), ENGLISH_KATA_MATCH_INFO);

    assertTrue(html.contains("win rate"));
    assertTrue(html.contains("lead:"));
    assertTrue(html.contains("visits"));
    assertTrue(html.contains("komi:"));
    assertFalse(html.contains("match-info-divider"));
  }

  @Test
  void keepsSavedCommentaryAfterPersonalCommentaryAndMatchInfo() {
    String stored = savedComment("My note\n\n" + ENGLISH_KATA_MATCH_INFO, "# Review", "test-model");

    String html = renderWithBundle(AppLocale.ENGLISH.loadBundle(), stored);

    int personalAt = html.indexOf("My note");
    int dividerAt = html.indexOf("match-info-divider");
    int winRateAt = html.indexOf("win rate");
    int savedAt = html.indexOf("ai-commentary");
    int reviewAt = html.indexOf("<div># Review</div>");
    assertTrue(personalAt >= 0);
    assertTrue(dividerAt > personalAt);
    assertTrue(winRateAt > dividerAt);
    assertTrue(savedAt > winRateAt);
    assertTrue(reviewAt > savedAt);
    assertFalse(html.contains("LizzieYzy AI Commentary BEGIN"));
  }

  @Test
  void keepsMixedCommentUnsplitWhenMatchInfoSeparationIsDisabled() {
    String mixed = "Looks like a fight.\n\n" + ENGLISH_KATA_MATCH_INFO;
    String html = renderWithBundle(AppLocale.ENGLISH.loadBundle(), mixed, false);

    assertTrue(html.contains("Looks like a fight."));
    assertTrue(html.contains("win rate"));
    assertFalse(html.contains("match-info-divider"));
  }

  /**
   * The exact layout the retired AI commentary feature appended to a node comment. Keep it literal:
   * saved games written by released builds must keep rendering the same way.
   */
  static String savedComment(String userComment, String commentary, String model) {
    String block =
        "[LizzieYzy AI Commentary BEGIN]\n"
            + "generatedAt=2026-11-26T09:30:00Z\n"
            + "model="
            + model
            + "\n\n"
            + commentary
            + "\n[LizzieYzy AI Commentary END]";
    return userComment.isEmpty() ? block : userComment + "\n\n" + block;
  }

  private static final String ENGLISH_KATA_MATCH_INFO =
      "White win rate: 38.9% (-22.2%)\n"
          + "lead: -8.9 (-2.8) stdev: 13.4\n"
          + "(Transformer11BFlagship / 4.5k visits)\n"
          + "komi: 7.5";

  private static final String CHINESE_KATA_MATCH_INFO =
      "白棋 胜率: 38.9% (-22.2%)\n"
          + "领先: -8.9 (-2.8) 不确定度: 13.4\n"
          + "(Transformer11BFlagship / 4.5k 计算量)\n"
          + "贴目: 7.5";

  private static String renderWithBundle(ResourceBundle bundle, String comment) {
    return renderWithBundle(bundle, comment, true);
  }

  private static String renderWithBundle(
      ResourceBundle bundle, String comment, boolean separateMatchInfo) {
    ResourceBundle previous = Lizzie.resourceBundle;
    Lizzie.resourceBundle = bundle;
    try {
      return CommentDisplayRenderer.render(comment, separateMatchInfo);
    } finally {
      Lizzie.resourceBundle = previous;
    }
  }
}
