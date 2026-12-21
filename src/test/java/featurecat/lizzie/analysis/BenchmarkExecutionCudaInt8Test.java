package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.katago.CudaInt8Support;
import featurecat.lizzie.util.katago.CudaKernelOptions;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** An engine slot's benchmark that ran with INT8 and failed turns INT8 off, as Auto Setup does. */
class BenchmarkExecutionCudaInt8Test {
  private static final String DRIVER = "lizzie.opencl.nvidiaDriverVersion";
  private static final String CAPABILITIES = CudaInt8Support.COMPUTE_CAPABILITIES_PROPERTY;
  private static final String FAILURE = "ERROR: NN server thread failed: Got nonfinite for policy";

  @TempDir Path root;
  private Config previousConfig;
  private String previousOsName;
  private String previousDriver;
  private String previousCapabilities;
  private Path enginePath;

  @BeforeEach
  void simulateAnInt8Benchmark() throws Exception {
    previousConfig = Lizzie.config;
    previousOsName = System.getProperty("os.name");
    previousDriver = System.getProperty(DRIVER);
    previousCapabilities = System.getProperty(CAPABILITIES);
    System.setProperty("os.name", "Windows 11");
    System.setProperty(DRIVER, "616.92");
    System.setProperty(CAPABILITIES, "8.9");
    Lizzie.config = ConfigTestHelper.createForTests(root.resolve("runtime-root"));
    Lizzie.config.katagoCudaInt8Experimental = true;
    enginePath = root.resolve("engines/katago/windows-x64-nvidia/katago.exe");
    Files.createDirectories(enginePath.getParent());
    Files.write(enginePath, new byte[0]);
  }

  @AfterEach
  void restore() {
    restoreProperty("os.name", previousOsName);
    restoreProperty(DRIVER, previousDriver);
    restoreProperty(CAPABILITIES, previousCapabilities);
    Lizzie.config = previousConfig;
  }

  @Test
  void failureLineSplitAcrossReadsTurnsInt8OffAndTheResultSaysSo() throws Exception {
    BenchmarkExecution execution = execution(CudaKernelOptions.Int8Decision.ACTIVE);
    // The 512-character read ends inside the failure text: "Got no" | "nfinite for policy".
    read(execution, "y".repeat(505) + "\nGot nonfinite for policy\nmore output\n");

    BenchmarkExecution.Snapshot result = settle(execution, 1);

    assertEquals(BenchmarkExecution.State.FAILED, result.state());
    assertTrue(result.detail().startsWith("exit code 1. "), result.detail());
    assertTrue(result.detail().length() > "exit code 1. ".length(), result.detail());
    CudaInt8Support.DisableMarker marker =
        CudaInt8Support.disableMarker(KataGoRuntimeHelper.cudaInt8DisableSignature(enginePath))
            .orElseThrow();
    assertEquals(CudaInt8Support.FailureReason.BENCHMARK_FAILED, marker.reason());
    assertTrue(marker.evidence().contains("Got nonfinite for policy"), marker.evidence());
    // The next benchmark on this engine, driver and GPU runs without INT8.
    assertEquals(
        CudaKernelOptions.Int8Decision.OFF_FAILED,
        KataGoRuntimeHelper.cachedCudaInt8Decision(
            enginePath,
            List.of(enginePath.toString(), "benchmark"),
            CudaKernelOptions.Choice.current(),
            KataGoRuntimeHelper.LaunchPurpose.BENCHMARK));
  }

  @Test
  void lastLineWithoutItsEndStillCounts() throws Exception {
    BenchmarkExecution execution = execution(CudaKernelOptions.Int8Decision.ACTIVE);
    read(execution, "startup\n" + FAILURE);

    assertEquals(BenchmarkExecution.State.FAILED, settle(execution, 1).state());
    assertEquals(1, CudaInt8Support.disableMarkers().size());
  }

  @Test
  void cleanExitsRunsWithoutInt8OtherFailuresAndCancellationLeaveInt8Alone() throws Exception {
    BenchmarkExecution clean = execution(CudaKernelOptions.Int8Decision.ACTIVE);
    read(clean, FAILURE + "\n");
    assertEquals(BenchmarkExecution.State.SUCCEEDED, settle(clean, 0).state());

    BenchmarkExecution withoutInt8 = execution(CudaKernelOptions.Int8Decision.OFF_DRIVER);
    read(withoutInt8, FAILURE + "\n");
    assertEquals("exit code 1", settle(withoutInt8, 1).detail());

    BenchmarkExecution other = execution(CudaKernelOptions.Int8Decision.ACTIVE);
    read(other, "out of memory\n");
    assertEquals("exit code 1", settle(other, 1).detail());

    BenchmarkExecution cancelled = execution(CudaKernelOptions.Int8Decision.ACTIVE);
    read(cancelled, FAILURE + "\n");
    setField(cancelled, "cancelled", true);
    assertEquals(BenchmarkExecution.State.CANCELLED, settle(cancelled, 1).state());

    assertTrue(CudaInt8Support.disableMarkers().isEmpty());
  }

  private BenchmarkExecution execution(CudaKernelOptions.Int8Decision decision) throws Exception {
    BenchmarkExecution execution =
        new BenchmarkExecution(
            new Leelaz(""),
            0,
            true,
            "\"" + enginePath + "\" benchmark",
            EngineCommandVisibility.VISIBLE);
    setField(execution, "kernelChoice", CudaKernelOptions.Choice.current().withInt8(decision));
    setField(execution, "engineExecutable", enginePath);
    return execution;
  }

  private static void read(BenchmarkExecution execution, String output) throws Exception {
    Method method = BenchmarkExecution.class.getDeclaredMethod("readStream", InputStream.class);
    method.setAccessible(true);
    method.invoke(execution, new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8)));
  }

  private static BenchmarkExecution.Snapshot settle(BenchmarkExecution execution, int exitCode)
      throws Exception {
    Method method = BenchmarkExecution.class.getDeclaredMethod("settle", Integer.class);
    method.setAccessible(true);
    method.invoke(execution, Integer.valueOf(exitCode));
    return execution.completion().get(5, TimeUnit.SECONDS);
  }

  private static void setField(BenchmarkExecution execution, String name, Object value)
      throws Exception {
    Field field = BenchmarkExecution.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(execution, value);
  }

  private static void restoreProperty(String name, String previousValue) {
    if (previousValue == null) {
      System.clearProperty(name);
    } else {
      System.setProperty(name, previousValue);
    }
  }
}
