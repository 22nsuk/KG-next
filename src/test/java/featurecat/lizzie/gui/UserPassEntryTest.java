package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** An engine game takes no pass of the user, so every key and button asks for one in the same way. */
class UserPassEntryTest {
  private static final Path GUI = Path.of("src/main/java/featurecat/lizzie/gui");
  private static final Path READ_BOARD =
      Path.of("src/main/java/featurecat/lizzie/analysis/ReadBoard.java");
  private static final Pattern COMMENT = Pattern.compile("/\\*.*?\\*/|//[^\\n]*", Pattern.DOTALL);

  @Test
  void theUserPassesOnlyWhereAnEngineGameIsRespected() throws IOException {
    assertEquals(
        Map.of("Input.java", 1, "InputIndependentMainBoard.java", 1, "Menu.java", 2),
        calls("\\bboard\\s*\\.\\s*passOfTheUser\\("));
    // The window of the board recognition has a button for the turn as well.
    assertEquals(
        Map.of("Menu.java", 1, "ReadBoard.java", 1),
        calls("\\bboard\\s*\\.\\s*changeNextTurnForTheUser\\("));
    // The console refuses all commands during an engine game, and AI Coach does not run beside one.
    assertEquals(
        Map.of("GtpConsolePane.java", 1, "HumanSlGameController.java", 1),
        calls("\\bboard\\s*\\.\\s*(pass|changeNextTurn)\\("));
  }

  private static Map<String, Integer> calls(String call) throws IOException {
    Map<String, Integer> found = new TreeMap<>();
    List<Path> sources = new ArrayList<>(List.of(READ_BOARD));
    try (var files = Files.walk(GUI)) {
      files.filter(file -> file.toString().endsWith(".java")).forEach(sources::add);
    }
    for (Path source : sources) {
      Matcher calls =
          Pattern.compile(call).matcher(COMMENT.matcher(Files.readString(source)).replaceAll(""));
      while (calls.find()) found.merge(source.getFileName().toString(), 1, Integer::sum);
    }
    return found;
  }
}
