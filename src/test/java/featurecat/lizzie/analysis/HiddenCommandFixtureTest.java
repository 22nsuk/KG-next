package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class HiddenCommandFixtureTest {
  /** A record from a local CI run on 2026-12-20 whose proof tag happened to contain "u7x". */
  private static final String RECORD =
      "2026-12-20 05:07:35.168 INFO proof=d6q32Ht1BP1u7xUlQ4X8c8kY60EEPjlPcSMynOGMG8I"
          + "  session=a5496395-05de-44ac-b43a-513f9102fe84 [lizzie.config] config"
          + " operation=save source=sections changedKeys=3 outcome=success";

  /** Text shaped like a proof field, carrying the fragment, outside any record header. */
  private static final String PROOF_SHAPED = " proof=" + "A".repeat(20) + "u7x" + "A".repeat(20);

  private static final List<String> FRAGMENT = List.of("u7x");

  @Test
  void aFragmentInAnAppLogRecordProofIsNotALeak() {
    assertDoesNotThrow(() -> HiddenCommandFixture.assertNoFragmentInAppLog(RECORD, FRAGMENT));
  }

  @Test
  void aFragmentElsewhereInAnAppLogIsALeak() {
    assertLeak(
        () -> HiddenCommandFixture.assertNoFragmentInAppLog(RECORD + " command=u7x", FRAGMENT));
    assertLeak(
        () ->
            HiddenCommandFixture.assertNoFragmentInAppLog(
                RECORD.replace("GMG8I  session", "GMG8Iu7x session"), FRAGMENT));
    assertLeak(
        () ->
            HiddenCommandFixture.assertNoFragmentInAppLog(
                RECORD + " detail" + PROOF_SHAPED, FRAGMENT));
  }

  @Test
  void textThatIsNotAnAppLogIsCheckedAsWritten() {
    // A status or console text may carry a line shaped like a record header: nothing is skipped.
    assertLeak(() -> HiddenCommandFixture.assertNoFragment("Engine output:\n" + RECORD, FRAGMENT));
    assertLeak(
        () ->
            HiddenCommandFixture.assertNoFragment(
                "Engine failed to start:" + PROOF_SHAPED, FRAGMENT));
  }

  private static void assertLeak(Executable check) {
    assertThrows(AssertionError.class, check);
  }
}
