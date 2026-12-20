package featurecat.lizzie.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WindowsRegistryPathQueryTest {
  private static final String USER_ENVIRONMENT = "HKCU\\Environment";

  @Test
  void finishedQueryStillReadsItsOutputAndExitCode() {
    String output =
        "HKEY_CURRENT_USER\\Environment\n    Path    REG_EXPAND_SZ    C:\\Tools;C:\\Bin\n";

    assertEquals(
        "C:\\Tools;C:\\Bin",
        CommandLaunchHelper.readWindowsRegistryPathForTest(
            USER_ENVIRONMENT, ignored -> new FinishedProcess(0, output), 5_000L));
    assertEquals(
        "",
        CommandLaunchHelper.readWindowsRegistryPathForTest(
            USER_ENVIRONMENT, ignored -> new FinishedProcess(1, output), 5_000L));
  }

  /** The first local launch can be an auxiliary start that application exit waits for. */
  @ParameterizedTest
  @ValueSource(strings = {"timeout", "interrupt"})
  void abandonedQueryReturnsOnlyAfterItsChildExits(String outcome, @TempDir Path directory)
      throws Exception {
    try (DelayedTerminationProcess query = new DelayedTerminationProcess(directory)) {
      FutureTask<String> result =
          new FutureTask<>(
              () ->
                  CommandLaunchHelper.readWindowsRegistryPathForTest(
                      USER_ENVIRONMENT,
                      ignored -> query,
                      outcome.equals("timeout") ? 25L : 10_000L));
      AtomicBoolean interruptKept = new AtomicBoolean();
      Thread worker =
          new Thread(
              () -> {
                result.run();
                interruptKept.set(Thread.currentThread().isInterrupted());
              },
              "registry-query-" + outcome);
      worker.setDaemon(true);
      try {
        worker.start();
        if (outcome.equals("interrupt")) worker.interrupt();

        assertTrue(
            query.awaitTerminationRequest(5, TimeUnit.SECONDS), "abandoned query was not ended");
        assertThrows(
            TimeoutException.class,
            () -> result.get(200, TimeUnit.MILLISECONDS),
            "query returned while its child was still running");
        assertTrue(query.isAlive(), "fixture must still hold actual child termination");

        query.finishTermination();
        assertEquals("", result.get(5, TimeUnit.SECONDS));
        assertFalse(query.isAlive());
        worker.join(5_000);
        assertFalse(worker.isAlive());
        assertEquals(outcome.equals("interrupt"), interruptKept.get());
      } finally {
        query.finishTermination();
        worker.interrupt();
        worker.join(5_000);
      }
    }
  }

  private static final class FinishedProcess extends Process {
    private final int exitCode;
    private final byte[] output;

    private FinishedProcess(int exitCode, String output) {
      this.exitCode = exitCode;
      this.output = output.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public OutputStream getOutputStream() {
      return OutputStream.nullOutputStream();
    }

    @Override
    public InputStream getInputStream() {
      return new ByteArrayInputStream(output);
    }

    @Override
    public InputStream getErrorStream() {
      return InputStream.nullInputStream();
    }

    @Override
    public int waitFor() {
      return exitCode;
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) {
      return true;
    }

    @Override
    public int exitValue() {
      return exitCode;
    }

    @Override
    public boolean isAlive() {
      return false;
    }

    @Override
    public void destroy() {}
  }
}
