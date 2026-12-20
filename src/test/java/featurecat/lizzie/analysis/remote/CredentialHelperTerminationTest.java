package featurecat.lizzie.analysis.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.util.DelayedTerminationProcess;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** An SSH engine start reads its saved password before it connects; exit waits for that start. */
class CredentialHelperTerminationTest {
  @ParameterizedTest
  @ValueSource(strings = {"timeout", "interrupt"})
  void abandonedHelperFailsOnlyAfterItsChildExits(String outcome, @TempDir Path directory)
      throws Exception {
    try (DelayedTerminationProcess child = new DelayedTerminationProcess(directory)) {
      PlatformCredentialStore.ProcessCommandRunner runner =
          new PlatformCredentialStore.ProcessCommandRunner(ignored -> new OpenStdinProcess(child));
      FutureTask<PlatformCredentialStore.CommandResult> result =
          new FutureTask<>(
              () ->
                  runner.run(
                      List.of("secret-tool", "lookup"),
                      "",
                      Duration.ofMillis(outcome.equals("timeout") ? 25 : 10_000)));
      AtomicBoolean interruptKept = new AtomicBoolean();
      Thread worker =
          new Thread(
              () -> {
                result.run();
                interruptKept.set(Thread.currentThread().isInterrupted());
              },
              "credential-helper-" + outcome);
      worker.setDaemon(true);
      try {
        worker.start();
        if (outcome.equals("interrupt")) worker.interrupt();

        assertTrue(
            child.awaitTerminationRequest(5, TimeUnit.SECONDS), "abandoned helper was not ended");
        assertThrows(
            TimeoutException.class,
            () -> result.get(200, TimeUnit.MILLISECONDS),
            "helper failure returned while its child was still running");
        assertTrue(child.isAlive(), "fixture must still hold actual child termination");

        child.finishTermination();
        ExecutionException failure =
            assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
        IOException helperFailure = assertInstanceOf(IOException.class, failure.getCause());
        assertEquals(
            outcome.equals("timeout")
                ? "System credential storage timed out."
                : "System credential storage was interrupted.",
            helperFailure.getMessage());
        assertFalse(child.isAlive());
        worker.join(5_000);
        assertFalse(worker.isAlive());
        assertEquals(outcome.equals("interrupt"), interruptKept.get());
      } finally {
        child.finishTermination();
        worker.interrupt();
        worker.join(5_000);
      }
    }
  }

  /** The runner closes stdin after writing; the fixture child would otherwise exit at once. */
  private static final class OpenStdinProcess extends Process {
    private final DelayedTerminationProcess child;

    private OpenStdinProcess(DelayedTerminationProcess child) {
      this.child = child;
    }

    @Override
    public OutputStream getOutputStream() {
      return OutputStream.nullOutputStream();
    }

    @Override
    public InputStream getInputStream() {
      return child.getInputStream();
    }

    @Override
    public InputStream getErrorStream() {
      return child.getErrorStream();
    }

    @Override
    public int waitFor() throws InterruptedException {
      return child.waitFor();
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
      return child.waitFor(timeout, unit);
    }

    @Override
    public int exitValue() {
      return child.exitValue();
    }

    @Override
    public boolean isAlive() {
      return child.isAlive();
    }

    @Override
    public void destroy() {
      child.destroy();
    }

    @Override
    public Process destroyForcibly() {
      child.destroyForcibly();
      return this;
    }
  }
}
