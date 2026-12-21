package featurecat.lizzie.util.katago.tuning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class KataGoCommandSpecTest {
  private static final String INDIVIDUAL_RULES =
      "koRule=SIMPLE,scoringRule=AREA,multiStoneSuicideLegal=false";

  @Test
  void laterOverrideGroupsWinAndEachGroupKeepsItsPlace() {
    KataGoCommandSpec spec =
        KataGoCommandSpec.parse(
            List.of(
                "katago",
                "analysis",
                "--keep",
                "untouched",
                "-override-config",
                "threads=1,shared=first,,",
                "--override-config",
                "shared=second,newKey=newValue",
                "-model",
                "model.bin"));

    assertEquals("1", spec.overrideValue("threads").orElseThrow());
    assertEquals("second", spec.overrideValue("shared").orElseThrow());
    assertEquals("newValue", spec.overrideValue("newKey").orElseThrow());
    assertTrue(spec.hasOverrideMatching(key -> key.startsWith("new")));
    assertFalse(spec.hasOverrideMatching(key -> key.equals("missing")));
    assertEquals(
        Map.of("threads", "1", "shared", "second", "newKey", "newValue"),
        spec.effectiveOverrides());
    assertEquals(
        List.of(
            "katago",
            "analysis",
            "--keep",
            "untouched",
            "-override-config",
            "threads=1,shared=first",
            "-override-config",
            "shared=second,newKey=newValue",
            "-model",
            "model.bin"),
        spec.withManagedOverrides(Map.of()));
  }

  @Test
  void managedOverridesKeepExplicitValuesAndAddOnlyMissingKeys() {
    KataGoCommandSpec spec =
        KataGoCommandSpec.parse(
            List.of(
                "katago",
                "gtp",
                "-override-config",
                "numSearchThreads=2,userSetting=keep",
                "-config",
                "gtp.cfg"));
    Map<String, String> managed = new LinkedHashMap<>();
    managed.put("numSearchThreads", "8");
    managed.put("numNNServerThreadsPerModel", "4");

    assertEquals(
        List.of(
            "katago",
            "gtp",
            "-override-config",
            "numSearchThreads=2,userSetting=keep,numNNServerThreadsPerModel=4",
            "-config",
            "gtp.cfg"),
        spec.withManagedOverrides(managed));
  }

  @Test
  void forcedOverridesReplaceEffectiveValuesAndRetainUnknownData() {
    KataGoCommandSpec spec =
        KataGoCommandSpec.parse(
            List.of(
                "katago",
                "benchmark",
                "-override-config",
                "unknown=value,numSearchThreads=1",
                "--diagnostic",
                "yes",
                "--override-config",
                "numSearchThreads=2"));
    Map<String, String> forced = new LinkedHashMap<>();
    forced.put("numSearchThreads", "16");
    forced.put("metalDeviceToUseThread0", "0");

    assertEquals(
        List.of(
            "katago",
            "benchmark",
            "-override-config",
            "unknown=value",
            "--diagnostic",
            "yes",
            "-override-config",
            "numSearchThreads=16,metalDeviceToUseThread0=0"),
        spec.withForcedOverrides(forced));
  }

  @Test
  void forcedOverridesKeepRuleGroupsApartAndLandInTheLastGroup() {
    // KataGo applies each group in turn and drops the other side of `rules` per group, so these
    // two groups start, while one group holding both sides stops the engine.
    for (List<String> groups :
        List.of(
            List.of("rules=japanese", INDIVIDUAL_RULES),
            List.of(INDIVIDUAL_RULES, "rules=japanese"))) {
      KataGoCommandSpec spec =
          KataGoCommandSpec.parse(
              List.of(
                  "katago",
                  "gtp",
                  "-override-config",
                  groups.get(0),
                  "-config",
                  "gtp.cfg",
                  "-override-config",
                  groups.get(1)));

      assertEquals(
          List.of(
              "katago",
              "gtp",
              "-override-config",
              groups.get(0),
              "-config",
              "gtp.cfg",
              "-override-config",
              groups.get(1) + ",numSearchThreads=8"),
          spec.withForcedOverrides(Map.of("numSearchThreads", "8")),
          groups.toString());
    }
  }

  @Test
  void forcedKeyFromAnEarlierGroupMovesToTheLastGroup() {
    // A later group could drop an earlier forced value (numSearchThreads and its analysis alias
    // are a mutex pair in newer engines), so the forced key is kept once, in the group applied last.
    KataGoCommandSpec spec =
        KataGoCommandSpec.parse(
            List.of(
                "katago",
                "gtp",
                "-override-config",
                "numSearchThreads=4,rules=japanese",
                "-override-config",
                INDIVIDUAL_RULES));
    assertEquals(
        List.of(
            "katago",
            "gtp",
            "-override-config",
            "rules=japanese",
            "-override-config",
            INDIVIDUAL_RULES + ",numSearchThreads=8"),
        spec.withForcedOverrides(Map.of("numSearchThreads", "8")));

    KataGoCommandSpec emptied =
        KataGoCommandSpec.parse(
            List.of(
                "katago",
                "gtp",
                "-override-config",
                "numSearchThreads=4",
                "-config",
                "gtp.cfg",
                "-override-config",
                "rules=japanese"));
    assertEquals(
        List.of(
            "katago",
            "gtp",
            "-config",
            "gtp.cfg",
            "-override-config",
            "rules=japanese,numSearchThreads=8"),
        emptied.withForcedOverrides(Map.of("numSearchThreads", "8")));
  }

  @Test
  void managedOverridesFillTheFirstGroupAndKeepLaterUserValues() {
    KataGoCommandSpec spec =
        KataGoCommandSpec.parse(
            List.of(
                "katago",
                "gtp",
                "-override-config",
                "rules=japanese",
                "-override-config",
                INDIVIDUAL_RULES + ",nnMaxBatchSize=9"));
    Map<String, String> managed = new LinkedHashMap<>();
    managed.put("numNNServerThreadsPerModel", "2");
    managed.put("nnMaxBatchSize", "4");

    assertEquals(
        List.of(
            "katago",
            "gtp",
            "-override-config",
            "rules=japanese,numNNServerThreadsPerModel=2",
            "-override-config",
            INDIVIDUAL_RULES + ",nnMaxBatchSize=9"),
        spec.withManagedOverrides(managed));
  }

  @Test
  void commandsWithOneGroupOrNoneRenderAsBefore() {
    KataGoCommandSpec single =
        KataGoCommandSpec.parse(
            List.of("katago", "gtp", "--override-config", " a=1,,flag , b = 2 ", "-model", "m"));
    Map<String, String> forced = new LinkedHashMap<>();
    forced.put("c", "4");
    forced.put("b", "3");
    assertEquals(
        List.of("katago", "gtp", "-override-config", "a=1,flag,b=3,c=4", "-model", "m"),
        single.withForcedOverrides(forced));
    Map<String, String> managed = new LinkedHashMap<>();
    managed.put("d", "5");
    managed.put("b", "9");
    assertEquals(
        List.of("katago", "gtp", "-override-config", "a=1,flag,b=2,d=5", "-model", "m"),
        single.withManagedOverrides(managed));

    KataGoCommandSpec empty =
        KataGoCommandSpec.parse(List.of("katago", "gtp", "-override-config", "", "-model", "m"));
    assertEquals(List.of("katago", "gtp", "-model", "m"), empty.withManagedOverrides(Map.of()));
    assertEquals(
        List.of("katago", "gtp", "-override-config", "k=v", "-model", "m"),
        empty.withForcedOverrides(Map.of("k", "v")));
  }

  @Test
  void quotedValueIsOneEntryWithItsCommasAsKataGoReadsIt() {
    // ConfigParser::parseCommaSeparated (KataGo 1.19.0): a value that starts with a double quote
    // runs to the closing quote; \" and \\ are escapes and any other backslash stays. These
    // groups reach KataGo as they are, as on Linux and macOS.
    List<String> command =
        List.of(
            "katago",
            "gtp",
            "-override-config",
            "logDir = \"C:\\kg logs\\a,useFP16=false\" ,name=\"say \\\"hi\\\", \\\\ok\","
                + "numSearchThreads=4");
    KataGoCommandSpec spec = KataGoCommandSpec.parse(command, false);

    Map<String, String> read = new LinkedHashMap<>();
    read.put("logDir", "C:\\kg logs\\a,useFP16=false");
    read.put("name", "say \"hi\", \\ok");
    read.put("numSearchThreads", "4");
    assertEquals(read, spec.effectiveOverrides());
    assertFalse(spec.overrideValue("useFP16").isPresent());
    // A value KG-next read is written back as the command had it.
    List<String> forced = spec.withForcedOverrides(Map.of("numSearchThreads", "1"));
    assertEquals(
        List.of(
            "katago",
            "gtp",
            "-override-config",
            "logDir=\"C:\\kg logs\\a,useFP16=false\",name=\"say \\\"hi\\\", \\\\ok\","
                + "numSearchThreads=1"),
        forced);
    read.put("numSearchThreads", "1");
    assertEquals(read, KataGoCommandSpec.parse(forced, false).effectiveOverrides());
    // So is a value another command inherits.
    assertEquals(
        List.of(
            "katago",
            "analysis",
            "-override-config",
            "logDir=\"C:\\kg logs\\a,useFP16=false\",name=\"say \\\"hi\\\", \\\\ok\","
                + "numSearchThreads=4"),
        KataGoCommandSpec.parse(List.of("katago", "analysis"), false)
            .withInheritedOverrides(spec, key -> true));
  }

  @Test
  void onlyTheWhitespaceKataGoTrimsLeavesAValue() {
    // ConfigParser::parseCommaSeparated skips and trims ASCII whitespace only (Global::trim), so a
    // value keeps an ideographic space at its start, and one before a quote makes it unquoted.
    String group = "logDir=\u3000kg logs ,name= \u3000\"x\",dir=\t\"y\"";
    KataGoCommandSpec spec =
        KataGoCommandSpec.parse(List.of("katago", "gtp", "-override-config", group), false);

    Map<String, String> read = new LinkedHashMap<>();
    read.put("logDir", "\u3000kg logs");
    read.put("name", "\u3000\"x\"");
    read.put("dir", "y");
    assertEquals(read, spec.effectiveOverrides());
    // The engine slot's thread count is forced into the group, which rewrites it.
    List<String> rewritten = spec.withForcedOverrides(Map.of("numSearchThreads", "4"));
    assertEquals(
        List.of(
            "katago",
            "gtp",
            "-override-config",
            "logDir=\u3000kg logs,name=\u3000\"x\",dir=\"y\",numSearchThreads=4"),
        rewritten);
    read.put("numSearchThreads", "4");
    assertEquals(read, KataGoCommandSpec.parse(rewritten, false).effectiveOverrides());
  }

  @Test
  void suppliedValueIsQuotedOnlyWhereKataGoWouldReadItOtherwise() {
    Map<String, String> forced = new LinkedHashMap<>();
    forced.put("logDir", "C:\\kg,logs\\");
    forced.put("name", "\"quoted\" start");
    forced.put("plain", "C:\\dir\\a\"b.txt");

    List<String> command =
        KataGoCommandSpec.parse(List.of("katago", "gtp"), false).withForcedOverrides(forced);

    assertEquals(
        List.of(
            "katago",
            "gtp",
            "-override-config",
            "logDir=\"C:\\\\kg,logs\\\\\",name=\"\\\"quoted\\\" start\",plain=C:\\dir\\a\"b.txt"),
        command);
    assertEquals(forced, KataGoCommandSpec.parse(command, false).effectiveOverrides());
  }

  @Test
  void entryKataGoRefusesIsWrittenBackAsTheCommandHadIt() {
    // KataGo stops on each of these; the engine, not KG-next, reports it.
    for (String group : List.of("logDir=\"a,b", "logDir=\"a\" b,c=1", "flag,c=1")) {
      List<String> command = List.of("katago", "gtp", "-override-config", group);
      assertEquals(
          List.of("katago", "gtp", "-override-config", group + ",numSearchThreads=1"),
          KataGoCommandSpec.parse(command, false)
              .withForcedOverrides(Map.of("numSearchThreads", "1")),
          group);
    }
  }

  @Test
  void onWindowsEachGroupIsReadAsKataGoReceivesIt() {
    // The JDK writes the arguments into one command line and KataGo splits it again: \" arrives
    // as a quote, and a bare quote only marks a quoted part (see WindowsCommandLineTest).
    KataGoCommandSpec escaped =
        KataGoCommandSpec.parse(
            List.of("katago", "gtp", "-override-config", "logDir=\\\"run,useFP16=false,trial\\\""),
            true);
    assertEquals(Map.of("logDir", "run,useFP16=false,trial"), escaped.effectiveOverrides());
    KataGoCommandSpec bare =
        KataGoCommandSpec.parse(
            List.of("katago", "gtp", "-override-config", "logDir=\"run,useFP16=false\""), true);
    assertEquals(Map.of("logDir", "run", "useFP16", "false"), bare.effectiveOverrides());
    assertTrue(escaped.readable());
    // A group that would run into the next argument, or split, stays unread.
    for (String group : List.of("logDir=\"a", "logDir=\"kg logs,useFP16=false\"")) {
      KataGoCommandSpec unread =
          KataGoCommandSpec.parse(List.of("katago", "gtp", "-override-config", group), true);
      assertFalse(unread.readable(), group);
      assertEquals(Map.of(), unread.effectiveOverrides(), group);
      assertEquals(List.of(group), unread.overrideArguments(), group);
    }
  }

  @Test
  void onWindowsAnUnreadGroupKeepsItsPlaceBetweenTheKeysKgNextAdds() {
    // Windows parsers disagree on "" inside a quoted part, so what KataGo gets here is unknown.
    String unread = "logDir=\"a\"\"b\"";
    KataGoCommandSpec spec =
        KataGoCommandSpec.parse(
            List.of("katago", "gtp", "-override-config", unread, "-model", "m.bin.gz"), true);
    assertFalse(spec.readable());

    // KataGo applies the groups in order and a later value replaces an earlier one, so whatever
    // the group sets wins over KG-next's defaults and loses to KG-next's forced keys.
    assertEquals(
        List.of(
            "katago",
            "gtp",
            "-override-config",
            "cudaUseFusedFFN=false",
            "-override-config",
            unread,
            "-model",
            "m.bin.gz"),
        spec.withManagedOverrides(Map.of("cudaUseFusedFFN", "false")));
    assertEquals(
        List.of(
            "katago",
            "gtp",
            "-override-config",
            unread,
            "-model",
            "m.bin.gz",
            "-override-config",
            "numSearchThreads=1"),
        spec.withForcedOverrides(Map.of("numSearchThreads", "1")));
    // Its keys cannot be picked, so a benchmark that inherits the groups gets it as it is.
    assertEquals(
        List.of("katago", "benchmark", "-override-config", unread),
        KataGoCommandSpec.parse(List.of("katago", "benchmark"), true)
            .withInheritedOverrides(spec, key -> !"numSearchThreads".equals(key)));
  }

  @Test
  void onWindowsAGroupLeftAloneKeepsItsArgumentAndAChangedOneArrivesAsWritten() {
    String typed = "logDir=\\\"run,useFP16=false,trial\\\"";
    KataGoCommandSpec spec =
        KataGoCommandSpec.parse(
            List.of(
                "katago", "gtp", "-override-config", typed, "-override-config", "rules=japanese"),
            true);

    List<String> forced = spec.withForcedOverrides(Map.of("numSearchThreads", "1"));
    assertEquals(typed, forced.get(3));
    assertEquals("rules=japanese,numSearchThreads=1", forced.get(5));

    List<String> managed = spec.withManagedOverrides(Map.of("cudaUseInt8", "true"));
    assertEquals("\"logDir=\\\"run,useFP16=false,trial\\\",cudaUseInt8=true\"", managed.get(3));
    assertEquals(
        Optional.of("logDir=\"run,useFP16=false,trial\",cudaUseInt8=true"),
        WindowsCommandLine.received(managed.get(3)));
    assertEquals(
        Map.of("logDir", "run,useFP16=false,trial", "rules", "japanese", "cudaUseInt8", "true"),
        KataGoCommandSpec.parse(managed, true).effectiveOverrides());
    // A value KG-next supplies with a comma arrives quoted for KataGo.
    List<String> home =
        KataGoCommandSpec.parse(List.of("katago", "gtp"), true)
            .withForcedOverrides(Map.of("homeDataDir", "C:\\kg,data"));
    assertEquals(
        Optional.of("C:\\kg,data"),
        KataGoCommandSpec.parse(home, true).overrideValue("homeDataDir"));
    assertEquals(
        Optional.of("homeDataDir=\"C:\\\\kg,data\""), WindowsCommandLine.received(home.get(3)));
  }

  @Test
  void overrideArgumentsCarryTheGroupsToAnotherCommand() {
    for (boolean windows : List.of(false, true)) {
      KataGoCommandSpec spec =
          KataGoCommandSpec.parse(
              List.of(
                  "katago",
                  "gtp",
                  "-override-config",
                  "logDir=\\\"a,b\\\"",
                  "-override-config",
                  "",
                  "--override-config",
                  "rules=japanese"),
              windows);
      List<String> carried = new ArrayList<>(List.of("katago", "benchmark"));
      for (String group : spec.overrideArguments()) {
        carried.addAll(List.of("-override-config", group));
      }
      KataGoCommandSpec copy = KataGoCommandSpec.parse(carried, windows);

      assertEquals(List.of("logDir=\\\"a,b\\\"", "rules=japanese"), spec.overrideArguments());
      assertEquals(spec.overrideArguments(), copy.overrideArguments());
      assertEquals(spec.effectiveOverrides(), copy.effectiveOverrides());
    }
  }

  @Test
  void missingManagedKeysHaveDeterministicOrder() {
    KataGoCommandSpec spec = KataGoCommandSpec.parse(List.of("katago", "analysis"));
    Map<String, String> managed = new LinkedHashMap<>();
    managed.put("zeta", "last");
    managed.put("alpha", "first");

    assertEquals(
        List.of("katago", "analysis", "-override-config", "alpha=first,zeta=last"),
        spec.withManagedOverrides(managed));
  }
}
