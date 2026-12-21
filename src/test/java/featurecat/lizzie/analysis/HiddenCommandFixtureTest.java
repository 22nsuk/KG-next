package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class HiddenCommandFixtureTest {
  /** A record from a local CI run on 2026-12-20 whose proof tag happened to contain "u7x". */
  private static final String RECORD =
      "2026-12-20 05:07:35.168 INFO proof=d6q32Ht1BP1u7xUlQ4X8c8kY60EEPjlPcSMynOGMG8I"
          + "  session=a5496395-05de-44ac-b43a-513f9102fe84 [lizzie.config] config"
          + " operation=save source=sections changedKeys=3 outcome=success";

  /** Text shaped like a proof field, carrying the fragment, outside any record header. */
  private static final String PROOF_SHAPED = " proof=" + "A".repeat(20) + "u7x" + "A".repeat(20);

  @Test
  void fragmentInsideARecordProofIsNotALeak() {
    assertDoesNotThrow(() -> HiddenCommandFixture.assertNoFragment(RECORD, List.of("u7x")));
    // An application log holds many records: a header on a later line is skipped too.
    assertDoesNotThrow(
        () -> HiddenCommandFixture.assertNoFragment("earlier record\n" + RECORD, List.of("u7x")));
  }

  @Test
  void fragmentOutsideARecordProofIsStillALeak() {
    assertLeak(RECORD + " command=u7x");
    assertLeak(RECORD.replace("GMG8I  session", "GMG8Iu7x session"));
    // Only the header field is skipped: the same shape in a record's message or in text that is
    // not a log record, such as an engine status message, is checked as written.
    assertLeak(RECORD + " detail" + PROOF_SHAPED);
    assertLeak("Engine failed to start:" + PROOF_SHAPED);
  }

  private static void assertLeak(String text) {
    assertThrows(
        AssertionError.class, () -> HiddenCommandFixture.assertNoFragment(text, List.of("u7x")));
  }
}
