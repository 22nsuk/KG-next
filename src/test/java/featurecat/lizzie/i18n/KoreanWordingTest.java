package featurecat.lizzie.i18n;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.Locale;
import java.util.ResourceBundle;
import org.junit.jupiter.api.Test;

class KoreanWordingTest {
  private final ResourceBundle ko = ResourceBundle.getBundle("l10n.DisplayStrings", Locale.KOREAN);

  @Test void resumeAndDrawingAreNotTranslatedAsResumeDocumentOrTiedGame() {
    assertEquals("재개", ko.getString("ContributeView.btnResume"));
    assertEquals("그리기", ko.getString("Controller.btnDrawPainting"));
    assertEquals("무승부", ko.getString("HumanSlGame.draw"));
  }
  @Test void rulesKeepMathematicalSymbolsAndScoringMeaning() {
    assertEquals("N", ko.getString("ContributeView.rules.whiteHandicapBonus.N"));
    assertEquals("N-1", ko.getString("SetKataRules.rdoHandicapKomiN1"));
    assertEquals("빅", ko.getString("SetKataRules.rdoSeKiTax"));
    assertEquals("영역 계가", ko.getString("SetKataRules.rdoArea"));
    assertEquals("집 계가", ko.getString("SetKataRules.rdoTerritory"));
  }
  @Test void translatedDownloadMessageKeepsItsFormattingArgument() {
    String message = String.format(ko.getString("AutoSetup.cleanTensorRtCacheConfirm"), "100 MiB");
    assertTrue(message.contains("100 MiB"));
    assertTrue(message.contains("다운로드의 재개 정보"));
  }
  @Test void statusLineUsesTheWordsOfTheMenuThatTogglesIt() {
    String pondering = ko.getString("LizzieFrame.display.pondering") + " ";
    String hotkey = ko.getString("LizzieFrame.display.space");
    assertEquals(
        "생각 켜짐  단축키=Space", pondering + ko.getString("LizzieFrame.display.on") + hotkey);
    assertEquals(
        "생각 꺼짐  단축키=Space", pondering + ko.getString("LizzieFrame.display.off") + hotkey);
    assertTrue(ko.getString("Menu.togglePonder").startsWith(pondering));
  }
  @Test void movesAndPointsReadAsGoCountsWhereTheyJoinNumbers() {
    assertEquals("흑승3.5집", ko.getString("ScoreResult.blackWin") + 3.5 + ko.getString("ScoreResult.points"));
    assertEquals(
        "5집 12수,>10집 3수)",
        5 + ko.getString("Movelistframe.pts") + 12 + ko.getString("Movelistframe.movesAnd>")
            + 10 + ko.getString("Movelistframe.pts") + 3
            + ko.getString("Movelistframe.movesAndRightBrackets"));
    assertEquals("12수 평균 3.2", 12 + ko.getString("Movelistframe.movedAndAverage") + 3.2);
    assertEquals(
        "대국 종료, 최대 수순 초과",
        ko.getString("EngineGameInfo.gameFinished") + ko.getString("EngineGameInfo.finishedByMoves"));
  }
  @Test void gameStagesReadAsOneSentenceForBothSides() {
    for (String side : new String[] {"black", "white"}) {
      assertEquals(
          (side.equals("black") ? "B" : "W") + ": 초반(<5% 3수) 중반(<5% 2수) 종반(<5% 1수)",
          ko.getString("Movelistframe." + side + "Open") + "5% 3"
              + ko.getString("Movelistframe.movesAndMiddle") + "5% 2"
              + ko.getString("Movelistframe.movesAndEnd") + "5% 1"
              + ko.getString("Movelistframe.movesAndRightBrackets"));
    }
  }
  @Test void statesConditionsAndCommandsKeepTheirMeaning() {
    assertEquals("표시", ko.getString("Menu.visible"));
    assertEquals("숨김", ko.getString("Menu.inVisible"));
    assertEquals("1/100초", ko.getString("LizzieConfig.title.centisecond"));
    assertTrue(ko.getString("AnalysisSettings.example").contains(
        "katago analysis -model model.bin.gz -config analysis.cfg -quit-without-waiting"));
    assertTrue(ko.getString("AnalysisEngineCommandHelper.generatedConfig").startsWith("analysis.cfg"));
    assertTrue(ko.getString("SpinAndMirror.noneSquareError").contains("정사각형이 아닌"));
    assertTrue(ko.getString("WholeGameAnalysis.progress").contains("목표"));
    assertTrue(ko.getString("SetAnaGameRandomStart.lblVisits.text").contains("하한: 최대 방문수"));
    assertTrue(ko.getString("EnginePkConfig.lblresignGenmove").contains("엔진 파라미터에서 설정"));
  }
  @Test void experimentalBuildsAreNotCalledOfficialInAnyLanguage() {
    for (String tag : new String[] {"", "en-US", "ko", "ja-JP", "th-TH", "zh-CN", "zh-HK", "zh-TW"}) {
      String hint = java.util.ResourceBundle.getBundle("l10n.DisplayStrings", Locale.forLanguageTag(tag),
          java.util.ResourceBundle.Control.getNoFallbackControl(
              java.util.ResourceBundle.Control.FORMAT_PROPERTIES))
          .getString("AutoSetup.experimentalBackendHint");
      assertTrue(hint.contains("v" + featurecat.lizzie.util.KataGoAssetCatalog.get().katagoVersion()), tag);
      for (String official : new String[] {"official", "공식", "公式", "官方", "ทางการ"}) {
        assertFalse(hint.contains(official), tag);
      }
    }
  }
  @Test void restrictionTooltipDistinguishesNativeCapabilityFromTheGui() {
    assertTrue(ko.getString("RightClickMenu.reuseRootTreeUnavailable").contains("패치 엔진"));
    assertTrue(ko.getString("RightClickMenu.reuseRootTree").contains("이후 수순"));
  }
  @Test void int8OptInNamesItsConditionsAndItsCost() {
    assertTrue(ko.getString("AutoSetup.cudaInt8Use").contains("덜 정확"));
    String notice = ko.getString("AutoSetup.cudaInt8Notice");
    assertTrue(notice.contains("616.92"));
    assertTrue(notice.contains("RTX 40"));
    assertTrue(notice.contains("INT8이 저절로 꺼집니다"));
    assertTrue(notice.contains("모델에 따라 다릅니다"));
    assertFalse(notice.contains("조금"));
    assertTrue(ko.getString("AutoSetup.cudaInt8Status.off_driver").contains("616.92"));
    for (featurecat.lizzie.util.katago.CudaKernelOptions.Int8Decision decision :
        featurecat.lizzie.util.katago.CudaKernelOptions.Int8Decision.values()) {
      String key = featurecat.lizzie.util.katago.CudaInt8Support.reasonKey(decision);
      assertTrue(ko.containsKey(key), key);
    }
  }
  @Test void aboutLinksIdentifyTheRenamedProjectAndKeepItsUpstreamCredit() {
    String about = ko.getString("LizzieConfig.about.lblLizzieInfo");
    assertTrue(about.contains("https://github.com/22nsuk/KG-next/releases"));
    assertTrue(about.contains("https://github.com/22nsuk/KG-next/issues"));
    assertTrue(ko.getString("LizzieConfig.about.lblOriginLizzieInfo2")
        .contains("https://github.com/wimi321/lizzieyzy-next"));
    assertTrue(ko.getString("LizzieConfig.lizzie.contributorsTitle")
        .contains("href=\"https://github.com/22nsuk/KG-next/graphs/contributors\""));
  }
}
