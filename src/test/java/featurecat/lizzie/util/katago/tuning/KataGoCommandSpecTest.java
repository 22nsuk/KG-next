package featurecat.lizzie.util.katago.tuning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    // runs to the closing quote; \" and \\ are escapes and any other backslash stays.
    List<String> command =
        List.of(
            "katago",
            "gtp",
            "-override-config",
            "logDir = \"C:\\kg logs\\a,useFP16=false\" ,name=\"say \\\"hi\\\", \\\\ok\","
                + "numSearchThreads=4");
    KataGoCommandSpec spec = KataGoCommandSpec.parse(command);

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
    assertEquals(read, KataGoCommandSpec.parse(forced).effectiveOverrides());
    // So is a value another command inherits.
    assertEquals(
        List.of(
            "katago",
            "analysis",
            "-override-config",
            "logDir=\"C:\\kg logs\\a,useFP16=false\",name=\"say \\\"hi\\\", \\\\ok\","
                + "numSearchThreads=4"),
        KataGoCommandSpec.parse(List.of("katago", "analysis"))
            .withInheritedOverrides(spec, key -> true));
  }

  @Test
  void suppliedValueIsQuotedOnlyWhereKataGoWouldReadItOtherwise() {
    Map<String, String> forced = new LinkedHashMap<>();
    forced.put("logDir", "C:\\kg,logs\\");
    forced.put("name", "\"quoted\" start");
    forced.put("plain", "C:\\dir\\a\"b.txt");

    List<String> command =
        KataGoCommandSpec.parse(List.of("katago", "gtp")).withForcedOverrides(forced);

    assertEquals(
        List.of(
            "katago",
            "gtp",
            "-override-config",
            "logDir=\"C:\\\\kg,logs\\\\\",name=\"\\\"quoted\\\" start\",plain=C:\\dir\\a\"b.txt"),
        command);
    assertEquals(forced, KataGoCommandSpec.parse(command).effectiveOverrides());
  }

  @Test
  void entryKataGoRefusesIsWrittenBackAsTheCommandHadIt() {
    // KataGo stops on each of these; the engine, not KG-next, reports it.
    for (String group : List.of("logDir=\"a,b", "logDir=\"a\" b,c=1", "flag,c=1")) {
      List<String> command = List.of("katago", "gtp", "-override-config", group);
      assertEquals(
          List.of("katago", "gtp", "-override-config", group + ",numSearchThreads=1"),
          KataGoCommandSpec.parse(command).withForcedOverrides(Map.of("numSearchThreads", "1")),
          group);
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
