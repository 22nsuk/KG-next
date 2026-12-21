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

  @Test
  void fragmentInsideARecordProofIsNotALeak() {
    assertDoesNotThrow(() -> HiddenCommandFixture.assertNoFragment(RECORD, List.of("u7x")));
  }

  @Test
  void fragmentOutsideARecordProofIsStillALeak() {
    assertThrows(
        AssertionError.class,
        () -> HiddenCommandFixture.assertNoFragment(RECORD + " command=u7x", List.of("u7x")));
    assertThrows(
        AssertionError.class,
        () ->
            HiddenCommandFixture.assertNoFragment(
                RECORD.replace("GMG8I  session", "GMG8Iu7x session"), List.of("u7x")));
  }
}
