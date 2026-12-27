package featurecat.lizzie.analysis;

import featurecat.lizzie.rules.Board;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** Test-only transport that exercises Leelaz's real command queue and response routing. */
public final class ExactSnapshotRestoreProtocolFixture {
  private ExactSnapshotRestoreProtocolFixture() {}

  public static Transport install(Leelaz engine, CommandBehavior behavior) {
    return install(engine, false, behavior);
  }

  static Transport install(Leelaz engine, boolean freshReader, CommandBehavior behavior) {
    Transport transport = new Transport(engine, behavior, false);
    if (freshReader) engine.installFreshCommandOutputForTest(transport);
    else engine.installCommandOutputForTest(transport);
    return transport;
  }

  public static Transport installAsync(Leelaz engine, CommandBehavior behavior) {
    Transport transport = new Transport(engine, behavior, true);
    engine.installCommandOutputForTest(transport);
    return transport;
  }

  /**
   * All boards share the worker that sends them, so a test that leaves it waiting for an engine that
   * does not reply holds up the ones that run next. Fails here instead, also when an earlier test
   * left the worker waiting.
   */
  public static void awaitRestoreWorker() throws Exception {
    Field field = Board.class.getDeclaredField("HISTORY_RESTORE_EXECUTOR");
    field.setAccessible(true);
    try {
      // Less than the time that a restore waits for an engine that does not reply.
      ((ExecutorService) field.get(null)).submit(() -> {}).get(5, TimeUnit.SECONDS);
    } catch (TimeoutException stillWaiting) {
      throw new AssertionError(
          "a restore by this test or an earlier one still waits for its engine", stillWaiting);
    }
  }

  @FunctionalInterface
  public interface CommandBehavior {
    Response onCommand(String command) throws Exception;
  }

  public static final class Response {
    private final char prefix;
    private final String detail;

    private Response(char prefix, String detail) {
      this.prefix = prefix;
      this.detail = detail;
    }

    public static Response success() {
      return new Response('=', "");
    }

    public static Response success(String payload) {
      return new Response('=', payload == null ? "" : payload);
    }

    public static Response error(String detail) {
      return new Response('?', detail == null ? "" : detail);
    }
  }

  public static final class Transport extends OutputStream {
    private final Leelaz engine;
    private final CommandBehavior behavior;
    private final ByteArrayOutputStream current = new ByteArrayOutputStream();
    private final List<String> commands = new ArrayList<>();
    private final List<String> rawCommands = new ArrayList<>();
    private final ExecutorService responseReader;
    private final AtomicReference<Throwable> responseFailure = new AtomicReference<>();

    private Transport(Leelaz engine, CommandBehavior behavior, boolean asynchronous) {
      this.engine = engine;
      this.behavior = behavior;
      responseReader =
          asynchronous
              ? Executors.newSingleThreadExecutor(
                  task -> {
                    Thread thread = new Thread(task, "snapshot-fixture-reader");
                    thread.setDaemon(true);
                    return thread;
                  })
              : null;
    }

    @Override
    public synchronized void write(int value) {
      current.write(value);
    }

    @Override
    public synchronized void flush() throws IOException {
      String commandLine = current.toString(StandardCharsets.UTF_8).trim();
      current.reset();
      if (commandLine.isEmpty()) {
        return;
      }
      rawCommands.add(commandLine);
      commands.add(commandPayload(commandLine));
      try {
        Response response = behavior.onCommand(commandPayload(commandLine));
        if (response != null) {
          respond(responseLine(commandLine, response));
        }
      } catch (IOException failure) {
        throw failure;
      } catch (Exception failure) {
        throw new IOException(failure.getMessage(), failure);
      }
    }

    public synchronized List<String> commands() {
      return List.copyOf(commands);
    }

    public synchronized List<String> rawCommands() {
      return List.copyOf(rawCommands);
    }

    /**
     * Waits for the writer of the commands seen so far. A command is visible here as soon as it is
     * written, but only then does the engine retire the payload of the previous analysis, and it
     * drops an info line that comes before. The writer holds the engine's output stream for both.
     */
    void awaitWriter() {
      try {
        Field field = Leelaz.class.getDeclaredField("outputStream");
        field.setAccessible(true);
        Object output = field.get(engine);
        if (output == null) return; // The write failed, and the writer has already let go.
        synchronized (output) {
          // Nothing else to wait for.
        }
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    }

    public void replaceReader() {
      engine.installFreshCommandOutputForTest(this);
    }

    public void acknowledgeLastCommand() {
      List<String> sent = rawCommands();
      respond(responseLine(sent.get(sent.size() - 1), Response.success()));
    }

    public void emitAnalysisInfo(String line) {
      engine.parseAnalysisLineForTest(line);
    }

    public void respond(String responseLine) {
      if (responseReader == null) {
        engine.processCommandResponseLineForTest(responseLine);
      } else {
        // Real engine responses arrive on a reader, never inside the physical write lock.
        responseReader.execute(
            () -> {
              try {
                engine.processCommandResponseLineForTest(responseLine);
              } catch (Throwable failure) {
                responseFailure.compareAndSet(null, failure);
              }
            });
      }
    }

    @Override
    public void close() throws IOException {
      if (responseReader == null) return;
      responseReader.shutdown();
      try {
        if (!responseReader.awaitTermination(3, TimeUnit.SECONDS)) {
          responseReader.shutdownNow();
          throw new IOException("Snapshot fixture reader did not terminate");
        }
      } catch (InterruptedException interrupted) {
        responseReader.shutdownNow();
        Thread.currentThread().interrupt();
        throw new IOException(interrupted);
      }
      if (responseFailure.get() != null) {
        throw new IOException("Snapshot fixture reader failed", responseFailure.get());
      }
    }

    public void awaitResponses() throws Exception {
      if (responseReader != null) {
        responseReader.submit(() -> {}).get(3, TimeUnit.SECONDS);
      }
      if (responseFailure.get() != null) {
        throw new AssertionError("Snapshot fixture reader failed", responseFailure.get());
      }
    }

    private static String commandPayload(String commandLine) {
      int split = commandLine.indexOf(' ');
      if (split <= 0 || !isDigits(commandLine.substring(0, split))) {
        return commandLine;
      }
      return commandLine.substring(split + 1);
    }

    private static String responseLine(String commandLine, Response response) {
      int split = commandLine.indexOf(' ');
      String id =
          split > 0 && isDigits(commandLine.substring(0, split))
              ? commandLine.substring(0, split)
              : "";
      return response.prefix + id + (response.detail.isEmpty() ? "" : " " + response.detail);
    }

    private static boolean isDigits(String value) {
      if (value.isEmpty()) {
        return false;
      }
      for (int index = 0; index < value.length(); index++) {
        if (!Character.isDigit(value.charAt(index))) {
          return false;
        }
      }
      return true;
    }
  }
}
