package featurecat.lizzie.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SharedDiagnosticLogsTest {
  private static final String FIRST =
      "2026-12-20 05:07:35.168 INFO  session=s1 [lizzie.config] config outcome=success\n";

  /** A record whose message and continuation carry text shaped like a proof field. */
  private static final String SECOND =
      "2026-12-20 05:07:35.170 WARN  session=s1 [lizzie.engine] engine event=failed proof="
          + "A".repeat(43)
          + "\n continuation proof="
          + "B".repeat(43)
          + "\n";

  @Test
  void removesOnlyTheProofTheWriterPutsAfterEachRecordHeader() {
    LogRecordAuthenticator authenticator = new LogRecordAuthenticator();
    String signed = authenticator.sign(FIRST) + authenticator.sign(SECOND);

    assertNotEquals(FIRST + SECOND, signed, "the writer no longer signs these records");
    assertEquals(FIRST + SECOND, SharedDiagnosticLogs.withoutRecordProofs(signed));
  }

  @Test
  void aRecordHeaderWithoutAProofFails() {
    AssertionError error =
        assertThrows(AssertionError.class, () -> SharedDiagnosticLogs.withoutRecordProofs(FIRST));

    assertTrue(error.getMessage().contains(FIRST.strip()), error.getMessage());
  }
}
