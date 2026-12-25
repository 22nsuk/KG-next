package featurecat.lizzie.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class PersistenceSanitizerTest {
  private static final List<String> CANARIES =
      List.of(
          "CANARY_BARE_BEARER_01",
          "CANARY_ESCAPED_PASSWORD_02",
          "CANARY_UNICODE_COLON_03",
          "CANARY_UNICODE_EQUAL_04",
          "CANARY_RAW_QUOTED_SUFFIX_05",
          "CANARY_EMBEDDED_QUOTED_SUFFIX_06",
          "CANARY_UNICODE_NAME_07",
          "CANARY_DOUBLE_UNICODE_NAME_08",
          "CANARY_PERCENT_PASSWORD_09",
          "CANARY_PERCENT_KEY_10",
          "CANARY_PERCENT_DOUBLE_11",
          "CANARY_PERCENT_MIXED_HEX_12",
          "CANARY_PERCENT_OVERDEPTH_ASSIGNMENT_13",
          "CANARY_PERCENT_OVERDEPTH_KEY_14",
          "CANARY_PERCENT_OVERDEPTH_MIXED_HEX_15",
          "CANARY_PERCENT_OVERDEPTH_HEADER_16",
          "CANARY_CLI_API_KEY",
          "CANARY_CLI_QUOTED_KEY",
          "CANARY_PERCENT_OVERDEPTH_BOUNDARY_17");

  private static final List<String> PAYLOADS =
      List.of(
          "Bearer CANARY_BARE_BEARER_01",
          "payload={\\\"password\\\":\\\"CANARY_ESCAPED_PASSWORD_02\\\"}",
          "Authorization\\u003a Bearer CANARY_UNICODE_COLON_03",
          "password\\u003dCANARY_UNICODE_EQUAL_04",
          "payload={\"password\":\"prefix\\\"CANARY_RAW_QUOTED_SUFFIX_05\"}",
          escapedEmbeddedJson("CANARY_EMBEDDED_QUOTED_SUFFIX_06"),
          "passw\\u006frd=CANARY_UNICODE_NAME_07",
          "passw\\\\u006frd=CANARY_DOUBLE_UNICODE_NAME_08",
          "body=password%3DCANARY_PERCENT_PASSWORD_09",
          "body=%70assword=CANARY_PERCENT_KEY_10",
          "body=token%253DCANARY_PERCENT_DOUBLE_11",
          "body=passw%4Frd%3dCANARY_PERCENT_MIXED_HEX_12",
          "body=password%252525253DCANARY_PERCENT_OVERDEPTH_ASSIGNMENT_13",
          "body=%2525252570assword=CANARY_PERCENT_OVERDEPTH_KEY_14",
          "body=passw%254Frd%252525253dCANARY_PERCENT_OVERDEPTH_MIXED_HEX_15",
          "Authorization%252525253A Bearer CANARY_PERCENT_OVERDEPTH_HEADER_16",
          "engine.exe --api-key CANARY_CLI_API_KEY gtp",
          "engine.exe --api-key 'CANARY_CLI_QUOTED_KEY with spaces' gtp",
          "body=opaque%2525252520token=CANARY_PERCENT_OVERDEPTH_BOUNDARY_17");

  @Test
  void quotedFlagsAndControlCharactersUseLaunchArgumentBoundaries() {
    PersistenceSanitizer sanitizer = new PersistenceSanitizer();
    for (String flag : List.of("-pw", "\"-pw\"", "'-pw'")) {
      for (String value : List.of("CANARY&SUFFIX;END", "CANARY\tSUFFIX", "CANARY\nSUFFIX")) {
        String command = "plink " + flag + " " + value + " -P 22";
        assertEquals(value, featurecat.lizzie.util.Utils.splitCommand(command).get(2));
        assertEquals("plink " + flag + " <redacted> -P 22", sanitizer.sanitize(command));
      }
    }
  }

  @Test
  void plinkPasswordsAreWholeArgumentsRatherThanQueryValues() {
    PersistenceSanitizer sanitizer = new PersistenceSanitizer();
    for (String value : List.of(
        "CANARY_PW_SIMPLE",
        "\"CANARY_PW_SPACE tail\"",
        "'CANARY_PW_SINGLE tail'",
        "CANARY_PW_SPECIAL&suffix;end,rest}final",
        "\"CANARY_PW_ESCAPED\\\" suffix\"",
        "CANARY_PW_PREFIX\" spaced suffix\"",
        "CANARY_PW_ESCAPED\\ suffix")) {
      assertEquals(
          "command=plink user@host -P 22 -pw <redacted> ./start-engine.sh",
          sanitizer.sanitize("command=plink user@host -P 22 -pw " + value + " ./start-engine.sh"));
    }
    assertEquals("plink -pwfile file.txt -P 22", sanitizer.sanitize("plink -pwfile file.txt -P 22"));
  }

  @Test
  void passwordsWithQuotesStayRedactedAfterACommandIsJoinedAgain() {
    PersistenceSanitizer sanitizer = new PersistenceSanitizer();
    for (String password :
        List.of(
            "CANARY'SUFFIX", "CANARY\"SUFFIX", "CANARY\" 'SUFFIX tail", "CANARY\\\"MID' SUFFIX'")) {
      String command =
          featurecat.lizzie.util.Utils.joinCommand(
              List.of("plink", "user@host", "-pw", password, "-P", "22"));
      assertEquals("plink user@host -pw <redacted> -P 22", sanitizer.sanitize(command), password);
    }
    // The two readings of a backslash disagree here, so the longer one goes.
    assertEquals(
        "plink -pw <redacted>",
        sanitizer.sanitize(
            featurecat.lizzie.util.Utils.joinCommand(
                List.of("plink", "-pw", "CANARY\\\"MID\\ SUFFIX", "-P", "22"))));
  }

  @Test
  void structuredPlinkArgumentsRedactTheWholeValueWithoutMutatingInput() {
    org.json.JSONObject input = new org.json.JSONObject().put("arguments",
        new org.json.JSONArray(List.of("plink", "-pw", "CANARY_PW & suffix", "-P", "22")));
    org.json.JSONArray safe = new ExportSanitizer().sanitizeJsonObject(input).getJSONArray("arguments");
    assertEquals("<redacted>", safe.getString(2));
    assertEquals("-P", safe.getString(3));
    assertEquals("22", safe.getString(4));
    assertEquals("CANARY_PW & suffix", input.getJSONArray("arguments").getString(2));
  }

  @Test
  void structuredOverridesPreserveLiteralReplacementMetacharacters() {
    String argument = "runLabel=run$archive\\segment,password=CANARY secret,maxSimultaneousGames=1";
    org.json.JSONObject input = new org.json.JSONObject().put("arguments",
        new org.json.JSONArray(List.of("katago", "contribute", "-override-config", argument)));
    org.json.JSONArray safe = new ExportSanitizer().sanitizeJsonObject(input).getJSONArray("arguments");
    assertEquals("runLabel=run$archive\\segment,password=<redacted>",
        safe.getString(3));
    assertEquals(argument, input.getJSONArray("arguments").getString(3));
  }

  @Test
  void ordinaryCredentialFieldsPreserveFollowingDiagnosticContext() {
    String safe = new PersistenceSanitizer().sanitize(
        "token=CANARY_TOKEN password=CANARY_PASSWORD stage=install status=failed");
    assertFalse(safe.contains("CANARY"));
    assertTrue(safe.contains("stage=install status=failed"));
  }

  @Test
  void contributionPasswordAssignmentsAreCompletelyRedactedAcrossRawSplitAndRenderedForms() {
    PersistenceSanitizer sanitizer = new PersistenceSanitizer();
    String raw =
        "katago contribute -override-config"
            + " \"password=CANARY_CONTRIB space&suffix;end\",\"maxSimultaneousGames=1\"";
    assertEquals(
        "katago contribute -override-config \"password=<redacted>",
        sanitizer.sanitize(raw));

    List<String> splitTokens = featurecat.lizzie.util.Utils.splitCommand(raw);
    assertEquals("password=CANARY_CONTRIB space&suffix;end,maxSimultaneousGames=1", splitTokens.get(3));
    assertEquals(
        "password=<redacted>",
        sanitizer.sanitize(splitTokens.get(3)));
    assertEquals(
        "maxSimultaneousGames=1,password=<redacted>",
        sanitizer.sanitize("maxSimultaneousGames=1,password=CANARY_CONTRIB space&suffix;end"));
    assertEquals(
        "threads=4,password=<redacted>",
        sanitizer.sanitize("threads=4,password=CANARY_CONTRIB space&suffix;end,maxSimultaneousGames=1"));

    String rendered =
        "\"katago\" \"contribute\" \"-override-config\" \"password=CANARY_CONTRIB space&suffix;end,maxSimultaneousGames=1\"";
    assertEquals(
        "\"katago\" \"contribute\" \"-override-config\" \"password=<redacted>",
        sanitizer.sanitize(rendered));

    assertEquals(
        "-override-config \"maxSimultaneousGames=1,rules=chinese\"",
        sanitizer.sanitize("-override-config \"maxSimultaneousGames=1,rules=chinese\""));
    assertEquals(
        "-override-config \"maxSimultaneousGames=1\",\"rules=chinese\"",
        sanitizer.sanitize("-override-config \"maxSimultaneousGames=1\",\"rules=chinese\""));
  }

  @Test
  void contributionPasswordsStayRedactedWhateverQuotesAndCommasTheyHold() {
    for (String password :
        List.of(
            "PRE\"CANARY", "PRE,CANARY", "PRE\" CANARY", "PRE'CANARY", "PRE\",\"CANARY",
            "PRE,x=CANARY", "\"PRE,CANARY", "PRE\\\"CANARY", "PRE, -bCANARY", "PRE\" -config CANARY", "PRE' \"CANARY, CANARY",
            "PRE,maxSimultaneousGames=CANARY", "PRE\",\"maxSimultaneousGames=1\",\"x=CANARY",
            "PRE,includeOwnership=true,CANARY", "PRE \"maxRatingMatches=0\" CANARY",
            "PRE,logGamesAsJson=true\" CANARY", "PRE=,=CANARY", "PRE\" override-config password=CANARY",
            "<redacted> CANARY", "<redacted>,CANARY")) {
      String entries = "\",\"maxSimultaneousGames=1\",\"logGamesAsJson=true\" -cacerts \"a b.pem\"";
      String override = "katago contribute -override-config \"username=me\",";
      for (String command :
          List.of(
              override + "\"password=" + password + entries,
              override + featurecat.lizzie.util.Utils.quoteCommandArgument("password=" + password)
                  + entries.substring(1),
              override + featurecat.lizzie.util.Utils.quoteCommandArgument("password=" + password))) {
        List<String> arguments = featurecat.lizzie.util.Utils.splitCommand(command);
        StringBuilder rendered = new StringBuilder();
        for (String argument : arguments) {
          rendered.append(" \"")
              .append(argument.replace("\\", "\\\\").replace("\"", "\\\""))
              .append('"');
        }
        org.json.JSONObject captured =
            new org.json.JSONObject().put("arguments", new org.json.JSONArray(arguments));
        for (String safe :
            List.of(
                new PersistenceSanitizer().sanitize(command),
                new PersistenceSanitizer().sanitize(rendered.toString()),
                new ExportSanitizer().sanitize(command),
                new ExportSanitizer().sanitizeJsonObject(captured).toString())) {
          assertFalse(safe.contains("CANARY"), safe);
          assertTrue(safe.contains("<redacted>"), safe);
        }
      }
    }
  }

  @Test
  void aRedactedOverrideKeepsTheRestOfItsRecord() {
    String record =
        "{\"arguments\":[\"-override-config\",\"password=<redacted>\"],\"stage\":\"install\"}";
    assertEquals(record, new PersistenceSanitizer().sanitize(record));
    assertEquals(
        "-override-config \"password=<redacted>",
        new PersistenceSanitizer().sanitize("-override-config \"password=<redacted> CANARY\""));
    String failure =
        "{\"stderr\":\"Could not parse kv pair, could not find '=' in:<redacted>\",\"code\":134}";
    assertEquals(failure, new PersistenceSanitizer().sanitize(failure));
  }

  @Test
  void aCapturedOverrideIsRedactedToItsEndWhateverItHolds() {
    for (String password :
        List.of("PRE\nCANARY", "PRE\r\n,maxSimultaneousGames=CANARY", "PRE,logGamesAsJson=CANARY")) {
      for (String entries :
          List.of("username=me,password=" + password, "username=" + password + ",password=x")) {
        org.json.JSONArray safe =
            new ExportSanitizer()
                .sanitizeJsonObject(
                    new org.json.JSONObject()
                        .put(
                            "arguments",
                            new org.json.JSONArray(
                                List.of(
                                    "katago", "-override-config",
                                    "maxSimultaneousGames=1," + entries))))
                .getJSONArray("arguments");
        assertEquals("maxSimultaneousGames=1,username=<redacted>", safe.getString(2));
        String command = "katago -override-config \"maxSimultaneousGames=1\",\"" + entries + "\"";
        assertEquals(
            "katago -override-config \"maxSimultaneousGames=1\",\"username=<redacted>",
            new ExportSanitizer()
                .sanitizeJsonObject(new org.json.JSONObject().put("configuredCommand", command))
                .getString("configuredCommand"));
      }
    }
  }

  @Test
  void aCredentialBeforeTheOverrideOptionEndsAtItsOwnArgument() {
    String rest = " image katago gtp -model a.bin.gz -override-config numSearchThreads=4";
    assertEquals(
        "docker run -e TOKEN=<redacted>" + rest,
        new PersistenceSanitizer().sanitize("docker run -e TOKEN=CANARY" + rest));
    org.json.JSONArray arguments =
        new org.json.JSONArray(
            featurecat.lizzie.util.Utils.splitCommand("docker run -e TOKEN=CANARY" + rest));
    org.json.JSONArray safe =
        new ExportSanitizer()
            .sanitizeJsonObject(new org.json.JSONObject().put("arguments", arguments))
            .getJSONArray("arguments");
    assertEquals(arguments.put(3, "<<redacted-token>>").toString(), safe.toString());
  }

  @Test
  void everyArgumentAStrayQuoteSplitsFromAPasswordIsRedacted() {
    org.json.JSONArray safe =
        new ExportSanitizer()
            .sanitizeJsonObject(
                new org.json.JSONObject()
                    .put(
                        "arguments",
                        new org.json.JSONArray(
                            List.of(
                                "katago", "-override-config", "password=CANARY1", "CANARY2",
                                "-CANARY3", "CANARY4,maxSimultaneousGames=1", "-cacerts", "a.pem"))))
            .getJSONArray("arguments");
    assertEquals(
        List.of(
            "katago", "-override-config", "password=<redacted>", "<redacted>", "<redacted>",
            "<redacted>", "<redacted>", "<redacted>"),
        safe.toList());
  }

  @Test
  void aPasswordSplitFromACommandInsideOneArgumentIsRedacted() {
    org.json.JSONArray arguments =
        new org.json.JSONArray(
            featurecat.lizzie.util.Utils.splitCommand(
                "bash -c \"katago contribute -override-config 'username=me,password=PRE\""
                    + " CANARY' -config c.cfg\""));
    String safe =
        new ExportSanitizer()
            .sanitizeJsonObject(new org.json.JSONObject().put("arguments", arguments))
            .toString();
    assertTrue(arguments.length() > 3, arguments.toString());
    assertFalse(safe.contains("CANARY"), safe);
  }

  @Test
  void aContributionPasswordIsRedactedWithoutItsOptionAndBeforeIt() {
    for (String rest : List.of("", " -override-config numSearchThreads=4")) {
      String safe =
          new PersistenceSanitizer()
              .sanitize("password=PRE,x=1 \"CANARY,maxSimultaneousGames=1" + rest);
      assertEquals("password=<redacted>", safe);
    }
  }

  @Test
  void anOverridePasswordAfterALineBreakIsRedacted() {
    String safe =
        new PersistenceSanitizer()
            .sanitize("-override-config \"password=\n  CANARY'1,CANARY2\",\"logGamesAsJson=true\"");
    assertFalse(safe.contains("CANARY"), safe);
  }

  @Test
  void theProxyPasswordOfAContributionIsRedacted() {
    assertEquals(
        "proxyBasicAuthPassword=<redacted>",
        new PersistenceSanitizer().sanitize("proxyBasicAuthPassword=CANARY"));
  }

  @Test
  void longBlanksAroundACredentialAreReadOnce() {
    String blanks = " ".repeat(40_000);
    org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
        java.time.Duration.ofSeconds(5),
        () -> {
          for (String text :
              List.of(
                  "-override-config token=a" + blanks + "y",
                  "-override-config password=" + blanks + "x",
                  "password=" + blanks + "x",
                  "token" + blanks)) {
            new PersistenceSanitizer().sanitize(text);
          }
        });
  }

  @Test
  void theOverrideEntryKataGoCouldNotReadIsRedacted() {
    assertEquals(
        "Uncaught exception: Could not parse kv pair, could not find '=' in:<redacted>",
        new PersistenceSanitizer()
            .sanitize(
                "Uncaught exception: Could not parse kv pair, could not find '=' in:CANARY tail"));
  }

  @Test
  void contributionPasswordSupportsOrdinarySpacesPunctuationAndQuoteEscapes() {
    PersistenceSanitizer sanitizer = new PersistenceSanitizer();

    assertEquals(
        "\"password=<redacted>\"",
        sanitizer.sanitize("\"password=CANARY\\\"quote suffix\""));
    assertEquals(
        "\"password=<redacted>\"",
        sanitizer.sanitize("\"password=CANARY'single quote suffix\""));
    assertEquals(
        "'password=<redacted>'",
        sanitizer.sanitize("'password=CANARY single quote suffix'"));
    assertEquals(
        "'password=<redacted>'",
        sanitizer.sanitize("'password=CANARY\\'single quote suffix'"));
    assertEquals(
        "'password=<redacted>'",
        sanitizer.sanitize("'password=CANARY\\\"double quote suffix'"));
    assertEquals(
        "\"password=<redacted>\"",
        sanitizer.sanitize("\"password=CANARY\\\\path suffix\""));

    assertEquals(
        "\"password=<redacted>\"",
        sanitizer.sanitize("\"password=CANARY space&suffix;end#foo!bar?baz=123\""));
    assertEquals(
        "password=<redacted>",
        sanitizer.sanitize("password=CANARY space&suffix;end#foo!bar?baz=123,maxSimultaneousGames=1"));
    assertEquals(
        "maxSimultaneousGames=1,password=<redacted>",
        sanitizer.sanitize("maxSimultaneousGames=1,password=CANARY space&suffix;end#foo!bar?baz=123"));
  }

  @Test
  void pwCredentialAssignmentsAndArgumentsAreRedactedWithoutBreakingPwFlags() {
    PersistenceSanitizer sanitizer = new PersistenceSanitizer();

    String raw =
        "katago contribute -override-config"
            + " \"pw=CANARY_PW space&suffix;end\",\"maxSimultaneousGames=1\"";
    assertEquals(
        "katago contribute -override-config \"pw=<redacted>",
        sanitizer.sanitize(raw));
    assertEquals(
        "\"katago\" \"contribute\" \"-override-config\" \"pw=<redacted>",
        sanitizer.sanitize(
            "\"katago\" \"contribute\" \"-override-config\" \"pw=CANARY_PW space&suffix;end,maxSimultaneousGames=1\""));
    assertEquals(
        "pw=<redacted>",
        sanitizer.sanitize("pw=CANARY_PW space&suffix;end,maxSimultaneousGames=1"));
    assertEquals(
        "maxSimultaneousGames=1,pw=<redacted>",
        sanitizer.sanitize("maxSimultaneousGames=1,pw=CANARY_PW space&suffix;end"));

    assertEquals(
        "plink -pw <redacted> -P 22",
        sanitizer.sanitize("plink -pw \"CANARY_PW_SPACE tail\" -P 22"));
    assertEquals(
        "plink -pwfile file.txt -P 22",
        sanitizer.sanitize("plink -pwfile file.txt -P 22"));
  }

  @Test
  void encodedCredentialFormsAreRedactedWithoutCopyingCanaries() {
    assertSanitized(new PersistenceSanitizer());
  }

  @Test
  void percentCredentialMatchingPreservesEncodedPrefixAndNeverRewritesValue() {
    PersistenceSanitizer sanitizer = new PersistenceSanitizer();

    assertEquals(
        "body=password%3D<redacted>",
        sanitizer.sanitize("body=password%3DCANARY_PERCENT_PASSWORD_09"));
    assertEquals(
        "body=%70assword=<redacted>",
        sanitizer.sanitize("body=%70assword=CANARY_PERCENT_KEY_10"));
    assertEquals(
        "body=token%253D<redacted>",
        sanitizer.sanitize("body=token%253DCANARY_PERCENT_DOUBLE_11"));
    assertEquals(
        "body=passw%4Frd%3d<redacted>",
        sanitizer.sanitize("body=passw%4Frd%3dCANARY_PERCENT_MIXED_HEX_12"));
    assertEquals(
        "body=secret%2525253D<redacted>",
        sanitizer.sanitize("body=secret%2525253DCANARY_PERCENT_MAX_DEPTH"));
    assertEquals(
        "body=password%252525253D<redacted>",
        sanitizer.sanitize(
            "body=password%252525253DCANARY_PERCENT_OVERDEPTH_ASSIGNMENT_13"));
    assertEquals(
        "body=%2525252570assword=<redacted>",
        sanitizer.sanitize("body=%2525252570assword=CANARY_PERCENT_OVERDEPTH_KEY_14"));
    assertEquals(
        "body=passw%254Frd%252525253d<redacted>",
        sanitizer.sanitize(
            "body=passw%254Frd%252525253dCANARY_PERCENT_OVERDEPTH_MIXED_HEX_15"));
    assertEquals(
        "Authorization%252525253A <redacted>",
        sanitizer.sanitize(
            "Authorization%252525253A Bearer CANARY_PERCENT_OVERDEPTH_HEADER_16"));
    assertEquals(
        "body=opaque%2525252520token=<redacted>",
        sanitizer.sanitize(
            "body=opaque%2525252520token=CANARY_PERCENT_OVERDEPTH_BOUNDARY_17"));
  }

  @Test
  void percentCredentialScanLimitFailsClosedWithoutExposingTheValue() {
    String beyondScanLimit = "%" + "25".repeat(64) + "3D";
    String canary = "CANARY_PERCENT_BEYOND_SCAN_LIMIT_18";
    String sanitized =
        new PersistenceSanitizer().sanitize("body=token" + beyondScanLimit + canary);

    assertEquals(PersistenceSanitizer.FAILURE_MARKER, sanitized);
    assertFalse(sanitized.contains(canary));
  }

  @Test
  void exportSanitizerAlsoRedactsEncodedCredentialForms() {
    ExportSanitizer sanitizer = new ExportSanitizer();
    for (String payload : PAYLOADS) {
      String sanitized = sanitizer.sanitize(payload);
      assertNoCanary(sanitized);
      assertTrue(
          sanitized.contains("<redacted") || sanitized.contains("<redacted-credential>"),
          sanitized);
    }
  }

  @Test
  void nonCredentialPercentEncodingIsPreservedAndUrlPolicyIsUnchanged() {
    String ordinary = "progress=90%25 note=hello%20world code=%7Bplain%7D";
    String deepOrdinary = "opaque=%2525252541";
    String url = "https://example.invalid/a%2Fb?q=keep%20me";

    assertEquals(ordinary, new PersistenceSanitizer().sanitize(ordinary));
    assertEquals(deepOrdinary, new PersistenceSanitizer().sanitize(deepOrdinary));
    assertEquals(url, new PersistenceSanitizer().sanitize(url));

    ExportSanitizer export = new ExportSanitizer();
    assertEquals(ordinary, export.sanitize(ordinary));
    assertEquals(deepOrdinary, export.sanitize(deepOrdinary));
    String sanitizedUrl = export.sanitize(url);
    assertTrue(sanitizedUrl.contains("<redacted-url>"), sanitizedUrl);
    assertFalse(sanitizedUrl.contains("example.invalid"), sanitizedUrl);
  }

  private static void assertSanitized(PersistenceSanitizer sanitizer) {
    for (String payload : PAYLOADS) {
      String sanitized = sanitizer.sanitize(payload);
      assertNoCanary(sanitized);
      assertTrue(sanitized.contains("<redacted>"), sanitized);
    }
  }

  private static void assertNoCanary(String sanitized) {
    for (String canary : CANARIES) {
      assertFalse(sanitized.contains(canary), sanitized);
    }
  }

  private static String escapedEmbeddedJson(String canary) {
    String slash = "\\";
    String quote = "\"";
    return "payload={"
        + slash
        + quote
        + "password"
        + slash
        + quote
        + ":"
        + slash
        + quote
        + "prefix"
        + slash
        + slash
        + slash
        + quote
        + canary
        + slash
        + quote
        + "}";
  }
}
