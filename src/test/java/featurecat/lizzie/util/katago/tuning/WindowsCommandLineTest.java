package featurecat.lizzie.util.katago.tuning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Windows argument path: JDK 21 writes the command line (ProcessImpl, legacy quoting) and the
 * child splits it with CommandLineToArgvW, as KataGo does. The expectations follow those two
 * rules by hand; on Windows a real child checks them.
 */
class WindowsCommandLineTest {
  private static final String NEXT = "next";

  /** Java arguments with a double quote, and what KataGo receives for each. */
  private static final Map<String, String> ARRIVES = new LinkedHashMap<>();

  /** Java arguments that would run into the next argument or split. */
  private static final List<String> RUNS_ON =
      List.of(
          "logDir=\"a",
          // Quoted by the JDK for its space, which the inner quotes leave outside.
          "logDir=\"kg logs,useFP16=false\"",
          // \" is a literal quote, and the last quote opens a part that never closes.
          "C:\\dir\\\"x\"");

  static {
    // The engine command logDir=\"...\": the backslashes go, the quotes stay.
    ARRIVES.put("logDir=\\\"run,useFP16=false,trial\\\"", "logDir=\"run,useFP16=false,trial\"");
    // Bare quotes only mark a quoted part and go.
    ARRIVES.put("logDir=\"run,useFP16=false\"", "logDir=run,useFP16=false");
    // Space or tab: the JDK quotes the whole argument, so they stay inside it.
    ARRIVES.put("x=\\\"a b\\\"", "x=\"a b\"");
    ARRIVES.put("x=\\\"a\tb\\\"", "x=\"a\tb\"");
    // The JDK doubles the trailing backslash it puts before its closing quote.
    ARRIVES.put("x=\\\"a b\\\" C:\\dir\\", "x=\"a b\" C:\\dir\\");
    // An argument that starts and ends with a quote is written as it is.
    ARRIVES.put("\"a b\"", "a b");
    // An even run of backslashes before a quote halves, and the quote marks a part.
    ARRIVES.put("a\\\\\"b\"", "a\\b");
    // CommandLineToArgvW does not split at other whitespace, such as an ideographic space, so
    // whether the JDK quotes the argument for it changes nothing here.
    ARRIVES.put("logDir=\"C:\\kg\u3000logs\"", "logDir=C:\\kg\u3000logs");
    ARRIVES.put("logDir=\\\"C:\\kg\u3000logs\\\"", "logDir=\"C:\\kg\u3000logs\"");
    ARRIVES.put("a\u00a0\"b\"", "a\u00a0b");
  }

  @Test
  void argumentWithoutAQuoteArrivesAsItIs() {
    for (String argument : List.of("", "a b", "C:\\dir\\", "a\tb", "x\u00a0y", "\\\\")) {
      assertEquals(Optional.of(argument), WindowsCommandLine.received(argument), argument);
      assertEquals(argument, WindowsCommandLine.argumentFor(argument));
    }
  }

  @Test
  void argumentWithAQuoteArrivesAsCommandLineToArgvWReadsIt() {
    ARRIVES.forEach(
        (argument, received) ->
            assertEquals(Optional.of(received), WindowsCommandLine.received(argument), argument));
  }

  @Test
  void argumentThatWouldNotArriveAloneOrWhoseArrivalIsUncertainIsDeclined() {
    List<String> declined = new ArrayList<>(RUNS_ON);
    // Windows parsers disagree on "" inside a quoted part.
    declined.add("\"a\"\"b\"");
    // JDK releases disagree on whether to quote for whitespace other than space and tab, and
    // here that decides whether a "" falls inside a quoted part.
    declined.add("x=a\"\"b\u3000");
    declined.add("x=\"a\"\"b\"\u3000");
    for (String argument : declined) {
      assertEquals(Optional.empty(), WindowsCommandLine.received(argument), argument);
    }
  }

  @Test
  void writtenArgumentArrivesAsTheText() {
    assertEquals(
        "\"logDir=\\\"run,useFP16=false,trial\\\",cudaUseInt8=true\"",
        WindowsCommandLine.argumentFor("logDir=\"run,useFP16=false,trial\",cudaUseInt8=true"));
    assertEquals("\"x=\\\"y\\\" z\\\\\"", WindowsCommandLine.argumentFor("x=\"y\" z\\"));
    for (String text : roundTrips()) {
      assertEquals(
          Optional.of(text),
          WindowsCommandLine.received(WindowsCommandLine.argumentFor(text)),
          text);
    }
  }

  @Test
  @EnabledOnOs(OS.WINDOWS)
  void realChildReceivesWhatTheModelSays(@TempDir Path work) throws Exception {
    List<String> command = new ArrayList<>(List.of("program"));
    List<String> expected = new ArrayList<>();
    for (Map.Entry<String, String> arrives : ARRIVES.entrySet()) {
      command.addAll(List.of(arrives.getKey(), NEXT));
      expected.addAll(List.of(arrives.getValue(), NEXT));
    }
    for (String text : roundTrips()) {
      command.addAll(List.of(WindowsCommandLine.argumentFor(text), NEXT));
      expected.addAll(List.of(text, NEXT));
    }

    assertEquals(expected, ReceivedArguments.of(command, work));
    for (String argument : RUNS_ON) {
      List<String> received = ReceivedArguments.of(List.of("program", argument, NEXT), work);
      assertFalse(
          received.size() == 2 && received.get(1).equals(NEXT), argument + " -> " + received);
    }
  }

  private static List<String> roundTrips() {
    return List.of(
        "logDir=\"run,useFP16=false,trial\",cudaUseInt8=true",
        "homeDataDir=\"C:\\\\kg,data\"",
        "a \"b\" c",
        "\"",
        "\"\"",
        "x=\"C:\\dir\\\\\"",
        "x=\"y\" z\\",
        "tab\t\"q\"",
        "\\\"",
        "\\\\\"",
        "a\u00a0\"b\"");
  }
}
