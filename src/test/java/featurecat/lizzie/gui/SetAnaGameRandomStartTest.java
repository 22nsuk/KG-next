package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import java.nio.file.Path;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SetAnaGameRandomStartTest {
  @TempDir private Path directory;
  private Config previous;

  @BeforeEach
  void useOwnSettings() throws Exception {
    previous = Lizzie.config;
    Lizzie.config = ConfigTestHelper.createForTests(directory);
    Lizzie.config.uiConfig = new JSONObject();
    apply(false, "20", "0.5", "5", true);
  }

  @AfterEach
  void restoreSettings() {
    Lizzie.config = previous;
  }

  @ParameterizedTest
  @CsvSource({
    "x, 1.5, 30", "'', 1.5, 30", "10, x, 30", "10, 1.5, x", "10, 1.5, ''", "10, NaN, 30",
    "10, 1.5, 1e999", "10, 1.5, 21.600000000000001"
  })
  void oneWrongFieldChangesNoSetting(String moves, String winrate, String visits) {
    apply(true, moves, winrate, visits, false);
    assertSettings(false, 20, 0.5, 5);
  }

  @Test
  void rightFieldsChangeEverySetting() {
    apply(true, "10", "1.5", "30", true);
    assertSettings(true, 10, 1.5, 30);
  }

  private static void apply(
      boolean enabled, String moves, String winrate, String visits, boolean accepted) {
    assertEquals(accepted, SetAnaGameRandomStart.applyChange(enabled, moves, winrate, visits));
  }

  private static void assertSettings(boolean enabled, int moves, double winrate, double visits) {
    Config config = Lizzie.config;
    assertEquals(enabled, config.enableAnaGameRamdonStart);
    assertEquals(moves, config.anaGameRandomMove);
    assertEquals(winrate, config.anaGameRandomWinrateDiff);
    assertEquals(visits, config.anaGameRandomPlayoutsDiff);
    assertEquals(enabled, config.uiConfig.getBoolean("enable-anagame-randomstart"));
    assertEquals(moves, config.uiConfig.getInt("anagame-random-move"));
    assertEquals(winrate, config.uiConfig.getDouble("anagame-random-winratediff"));
    assertEquals(visits, config.uiConfig.getDouble("anagame-random-playoutdiff"));
  }
}
