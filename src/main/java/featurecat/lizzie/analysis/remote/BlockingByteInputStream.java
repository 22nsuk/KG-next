package featurecat.lizzie.analysis.remote;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.Arrays;

/** Engine output received from a socket callback and read by the GTP reader thread. */
final class BlockingByteInputStream extends InputStream {
  private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
  private int firstChunkOffset;
  private int availableBytes;
  private boolean closed;

  synchronized void append(byte[] bytes) {
    if (closed || bytes == null || bytes.length == 0) {
      return;
    }
    chunks.add(Arrays.copyOf(bytes, bytes.length));
    availableBytes += bytes.length;
    notifyAll();
  }

  @Override
  public synchronized int read() throws IOException {
    waitForData();
    if (availableBytes == 0) {
      return -1;
    }
    byte[] chunk = chunks.peek();
    int value = chunk[firstChunkOffset] & 0xff;
    firstChunkOffset++;
    availableBytes--;
    discardConsumedChunkIfNeeded(chunk);
    return value;
  }

  @Override
  public synchronized int read(byte[] buffer, int offset, int length) throws IOException {
    if (buffer == null) {
      throw new NullPointerException("buffer");
    }
    if (offset < 0 || length < 0 || length > buffer.length - offset) {
      throw new IndexOutOfBoundsException();
    }
    if (length == 0) {
      return 0;
    }
    waitForData();
    if (availableBytes == 0) {
      return -1;
    }
    int total = 0;
    while (length > 0 && availableBytes > 0) {
      byte[] chunk = chunks.peek();
      int count = Math.min(length, chunk.length - firstChunkOffset);
      System.arraycopy(chunk, firstChunkOffset, buffer, offset, count);
      firstChunkOffset += count;
      availableBytes -= count;
      offset += count;
      length -= count;
      total += count;
      discardConsumedChunkIfNeeded(chunk);
    }
    return total;
  }

  @Override
  public synchronized int available() {
    return availableBytes;
  }

  @Override
  public synchronized void close() {
    closed = true;
    chunks.clear();
    firstChunkOffset = 0;
    availableBytes = 0;
    notifyAll();
  }

  synchronized void finish() {
    closed = true;
    notifyAll();
  }

  private void waitForData() throws IOException {
    while (availableBytes == 0 && !closed) {
      try {
        wait();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        InterruptedIOException interrupted =
            new InterruptedIOException("Interrupted while waiting for remote output.");
        interrupted.initCause(e);
        throw interrupted;
      }
    }
  }

  private void discardConsumedChunkIfNeeded(byte[] chunk) {
    if (firstChunkOffset < chunk.length) {
      return;
    }
    chunks.remove();
    firstChunkOffset = 0;
  }
}
