package featurecat.lizzie.analysis.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class BlockingByteInputStreamTest {
  @Test
  void outputSurvivesShortLivedWriterThread() throws Exception {
    BlockingByteInputStream stream = new BlockingByteInputStream();
    Thread writer =
        new Thread(() -> stream.append("= list_commands\n".getBytes(StandardCharsets.UTF_8)));
    writer.start();
    writer.join();

    assertEquals(
        "= list_commands\n",
        new String(stream.readNBytes("= list_commands\n".length()), StandardCharsets.UTF_8));
    assertEquals(0, stream.available());
  }

  @Test
  void returnsEofAfterClose() throws Exception {
    InputStream stream = new BlockingByteInputStream();

    stream.close();

    assertEquals(-1, stream.read());
  }
}
