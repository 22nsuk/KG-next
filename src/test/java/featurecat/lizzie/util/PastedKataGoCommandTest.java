package featurecat.lizzie.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class PastedKataGoCommandTest {
  @Test
  void aCommandKataGoCannotReadIsSeparatedAtItsLineBreaks() {
    assertEquals(
        "katago gtp -model a.gz -config b.cfg",
        PastedKataGoCommand.onOneLine("katago\ngtp\r\n-model\ta.gz \n  -config b.cfg"));
    assertEquals(
        "\"C:\\my kg\\katago.exe\" gtp -model a.gz -config b.cfg -override-config a=1,b=2,c=3",
        PastedKataGoCommand.onOneLine(
            "\"C:\\my kg\\katago.exe\" gtp\n-model a.gz -config b.cfg\n"
                + "-override-config a=1,\nb=2\n  ,c=3"));
    assertEquals(
        "katago analysis -override-config \"a=1,\nb=2\" -quit-without-waiting",
        PastedKataGoCommand.onOneLine(
            "katago analysis\n-override-config \"a=1,\nb=2\"\n-quit-without-waiting"));
  }

  @Test
  void aLineBreakInsideAFileNameIsSeparatedToo() {
    for (String pasted :
        List.of(
            "katago gtp -model a.gz\n  -config b.cfg",
            "katago gtp -model a.gz\n-config\nb.cfg",
            "katago gtp -model \na.gz -config b.cfg",
            "katago gtp -model a.gz\t -config b.cfg")) {
      assertEquals(
          "katago gtp -model a.gz -config b.cfg", PastedKataGoCommand.onOneLine(pasted));
    }
    assertEquals(
        "katago analysis -config b.cfg -human-model h.gz -analysis-threads 2 -model a.gz",
        PastedKataGoCommand.onOneLine(
            "katago analysis -config b.cfg -human-model h.gz\n -analysis-threads 2\n -model a.gz"));
  }

  @Test
  void anyOtherCommandIsLeftAsItIs() {
    for (String command :
        List.of(
            "katago gtp -model a.gz -config b.cfg",
            // KataGo reads these four today.
            "katago gtp -model a.gz -config b.cfg -override-config logToStderr=true,\nnumSearchThreads=2",
            "katago gtp -model a.gz -override-config a=1\t,b=2 -config b.cfg",
            "katago gtp -model a.gz -override-config a=1,\nb=2\n -config b.cfg",
            "katago analysis -model a.gz -config b.cfg -analysis-threads \n2",
            "ssh host cd kg\n./katago gtp",
            "sshpass -p x ssh host cd kg\n./katago gtp",
            "env A=1 ssh host cd kg\n./katago gtp",
            "nohup ssh host cd kg\n./katago gtp",
            "powershell -Command Set-Location C:\\katago\n./katago gtp",
            "bash -c 'cd kg\n./katago gtp'",
            "katago.sh gtp\n-model a.gz",
            "ikatago --platform all\n--username me",
            "leelaz --gtp\n-w a.gz",
            // Still not a command KataGo reads.
            "katago gtp \\\n-model a.gz",
            "katago gtp\n-model a.gz -unknown x",
            "katago gtp\n-weights a.gz",
            "katago gtp\n--model a.gz",
            "katago gtp\n-model a.gz -quit-without-waiting",
            "katago analysis\n-model a.gz -override-version 1")) {
      assertEquals(command, PastedKataGoCommand.onOneLine(command));
    }
  }
}
