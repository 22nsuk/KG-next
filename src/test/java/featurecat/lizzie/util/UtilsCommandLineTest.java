package featurecat.lizzie.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class UtilsCommandLineTest {
  @Test
  void joinedCommandsSplitBackIntoTheSameArguments() {
    for (List<String> arguments :
        List.of(
            List.of("/home/O'Brien/katago", "analysis", "-model", "/home/O'Brien/model.bin.gz"),
            List.of("C:\\Program Files\\KataGo\\katago.exe", "gtp"),
            List.of("C:\\KataGo\\", "-config", "D:\\Go files\\", "gtp"),
            List.of("/srv/say \"hi\"/katago", "\"", "'", "\"'\"", "it's \"both\"", "gtp"),
            List.of("katago", "", "-override-config", "a=1,b=\"x, y\"", ""),
            List.of("katago", "tab\there", "\t", " ", " padded ", "line\nbreak\n"),
            List.of("엔진 폴더/카타고", "分析", "gtp"),
            List.<String>of())) {
      String command = Utils.joinCommand(arguments);
      assertEquals(arguments, Utils.splitCommand(command), command);
      assertEquals(command, Utils.joinCommand(Utils.splitCommand(command)));
    }
  }

  @Test
  void quotesOnlyArgumentsThatNeedIt() {
    assertEquals(
        "C:\\KataGo\\katago.exe gtp -override-config a=1,b=2",
        Utils.joinCommand(
            List.of("C:\\KataGo\\katago.exe", "gtp", "-override-config", "a=1,b=2")));
    assertEquals(
        "\"/home/O'Brien/katago\" \"\"",
        Utils.joinCommand(Arrays.asList("/home/O'Brien/katago", null)));
    assertEquals("\"plain\"", Utils.quoteCommandArgument("plain"));
  }
}
