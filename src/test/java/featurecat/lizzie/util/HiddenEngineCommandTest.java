package featurecat.lizzie.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HiddenEngineCommandTest {
  /** The prefix user configuration stores, written out so the helper cannot drift from it. */
  private static final String STORED_PREFIX = "encryption||";

  private static final String COMMAND = "katago gtp -model /opt/kata/model.bin.gz -config gtp.cfg";

  @Test
  void encodedCommandIsTheStoredFormAndDecodesBack() {
    String saved = HiddenEngineCommand.encode(COMMAND);

    assertEquals(STORED_PREFIX + Utils.doEncrypt2(COMMAND), saved);
    assertTrue(HiddenEngineCommand.isHidden(saved));
    assertEquals(COMMAND, HiddenEngineCommand.decode(saved));
  }

  @Test
  void commandSavedInTheStoredFormDecodes() {
    String saved = STORED_PREFIX + Utils.doEncrypt2(COMMAND);

    assertTrue(HiddenEngineCommand.isHidden(saved));
    assertEquals(COMMAND, HiddenEngineCommand.decode(saved));
  }

  @Test
  void anyOtherSavedCommandIsLaunchedAsItIs() {
    assertFalse(HiddenEngineCommand.isHidden(COMMAND));
    assertEquals(COMMAND, HiddenEngineCommand.decode(COMMAND));
    assertFalse(HiddenEngineCommand.isHidden(""));
    assertEquals("", HiddenEngineCommand.decode(""));
    assertFalse(HiddenEngineCommand.isHidden(null));
    assertNull(HiddenEngineCommand.decode(null));
  }

  @Test
  void onlyTheExactLeadingPrefixMarksAHiddenCommand() {
    String blob = Utils.doEncrypt2(COMMAND);

    assertFalse(HiddenEngineCommand.isHidden("ENCRYPTION||" + blob));
    assertFalse(HiddenEngineCommand.isHidden("encryption|" + blob));
    // Callers that accept edited text trim it before asking.
    assertFalse(HiddenEngineCommand.isHidden(" " + STORED_PREFIX + blob));
    assertFalse(HiddenEngineCommand.isHidden("katago " + STORED_PREFIX + blob));
  }
}
