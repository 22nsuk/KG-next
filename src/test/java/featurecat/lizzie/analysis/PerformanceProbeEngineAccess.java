package featurecat.lizzie.analysis;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Test-only access to the production command acknowledgement; no polling UI flags as an ACK. */
public final class PerformanceProbeEngineAccess {
  /** A reply to the launch's reuse probe is not a result of the measured stage. */
  public static final String TURN_REUSE_PROBE_ID = AnalysisEngine.TurnReuseProbe.ID;

  private PerformanceProbeEngineAccess() {}

  public static Process process(Leelaz engine) throws ReflectiveOperationException {
    java.lang.reflect.Field process = Leelaz.class.getDeclaredField("process");
    process.setAccessible(true);
    return (Process) process.get(engine);
  }

  public static CompletableFuture<Void> confirmPosition(Leelaz engine) {
    CompletableFuture<Void> confirmed = new CompletableFuture<>();
    engine.confirmBoardSynchronization(
        () -> confirmed.complete(null),
        detail -> confirmed.completeExceptionally(new IllegalStateException(detail)));
    return confirmed;
  }

  public static void barrier(Leelaz engine, String command)
      throws InterruptedException, ReflectiveOperationException {
    // Production callbacks settle both '=' and '?' responses. Read their scoped result while the
    // callback is active, before Leelaz resets it; receiving an error is never successful
    // preparation.
    AtomicReference<String> failure = new AtomicReference<>();
    CountDownLatch response = new CountDownLatch(1);
    engine.sendCommandWithResponseForTest(
        command,
        () -> {
          String line = engine.rawCommandResponseLine();
          if (!line.startsWith("="))
            failure.set("Engine command was not successful: " + command + ": " + line);
          response.countDown();
        });
    if (!response.await(30, TimeUnit.SECONDS)) {
      throw new AssertionError("Engine acknowledgement timeout: " + command);
    }
    if (failure.get() != null) throw new AssertionError(failure.get());
  }
}
