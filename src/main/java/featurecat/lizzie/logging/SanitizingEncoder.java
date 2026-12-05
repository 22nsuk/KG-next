package featurecat.lizzie.logging;

import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.encoder.EncoderBase;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class SanitizingEncoder extends EncoderBase<ILoggingEvent> {
  // Shared with the exporter so message continuations cannot become independent records.
  static final Pattern RECORD_HEADER =
      Pattern.compile(
          "^(\\S{10}\\s+\\S{12})\\s+(?:TRACE|DEBUG|INFO|WARN|ERROR)\\b", Pattern.MULTILINE);
  static final String TRUNCATION_MARKER = "\n[event-truncated]\n";
  private static final byte[] TRUNCATION_MARKER_BYTES =
      TRUNCATION_MARKER.getBytes(StandardCharsets.UTF_8);

  private final PatternLayout layout = new PatternLayout();
  private PersistenceSanitizer sanitizer = new PersistenceSanitizer();
  private LogStream stream = LogStream.APP;
  private String writerSession;
  private LogRecordAuthenticator authenticator;
  // Keep correlation metadata separate from the logger and formatted message.
  private String pattern = "%d{yyyy-MM-dd HH:mm:ss.SSS} %-5level %corr [%logger] %msg%n%ex";

  void setPattern(String pattern) {
    this.pattern = pattern;
  }

  void setSanitizer(PersistenceSanitizer sanitizer) {
    this.sanitizer = sanitizer == null ? new PersistenceSanitizer() : sanitizer;
  }

  void setLogStream(LogStream stream) {
    this.stream = stream == null ? LogStream.APP : stream;
  }

  LogStream logStream() {
    return stream;
  }

  /**
   * The application log session of the runtime this encoder writes for. Every record it writes is
   * attributed to that session, whichever thread logged it: the MDC that otherwise carries the
   * session is per thread, and only the thread that started logging installs it.
   */
  void setWriterSession(String session) {
    this.writerSession = session == null || session.isEmpty() ? null : session;
  }

  void setRecordAuthenticator(LogRecordAuthenticator authenticator) {
    this.authenticator = authenticator;
  }

  @Override
  public void start() {
    layout.setContext(context);
    String session = writerSession;
    layout.getInstanceConverterMap().put("corr", () -> new CorrelationConverter(session));
    layout.setPattern(pattern);
    layout.start();
    super.start();
  }

  @Override
  public void stop() {
    super.stop();
    layout.stop();
  }

  @Override
  public byte[] headerBytes() {
    return new byte[0];
  }

  @Override
  public byte[] footerBytes() {
    return new byte[0];
  }

  @Override
  public byte[] encode(ILoggingEvent event) {
    try {
      String record = frameContinuations(sanitizer.sanitize(layout.doLayout(event)));
      // Redacting a terminal credential can consume the layout's newline along with the value.
      if (!record.endsWith("\n")) {
        record += System.lineSeparator();
      }
      byte[] encoded = record.getBytes(StandardCharsets.UTF_8);
      int limit =
          LoggingLimits.MAX_PERSISTED_EVENT_BYTES
              - (authenticator == null ? 0 : LogRecordAuthenticator.FIELD_BYTES);
      if (encoded.length > limit) {
        int prefixLength = limit - TRUNCATION_MARKER_BYTES.length;
        while (prefixLength > 0 && (encoded[prefixLength] & 0xc0) == 0x80) {
          prefixLength--;
        }
        record = new String(encoded, 0, prefixLength, StandardCharsets.UTF_8) + TRUNCATION_MARKER;
      } else if (authenticator == null) {
        return encoded;
      }
      if (authenticator != null) {
        record = authenticator.sign(record);
      }
      return record.getBytes(StandardCharsets.UTF_8);
    } catch (RuntimeException e) {
      addError("encoder redaction failed", e);
      return (PersistenceSanitizer.FAILURE_MARKER + System.lineSeparator())
          .getBytes(StandardCharsets.UTF_8);
    }
  }

  /** Keep timestamp-shaped message and exception lines inside their actual writer's record. */
  static String frameContinuations(String formatted) {
    Matcher header = RECORD_HEADER.matcher(formatted);
    StringBuilder framed = null;
    int copied = 0;
    while (header.find()) {
      if (header.start() == 0) continue;
      if (framed == null) framed = new StringBuilder(formatted.length() + 16);
      framed.append(formatted, copied, header.start()).append(' ');
      copied = header.start();
    }
    return framed == null ? formatted : framed.append(formatted, copied, formatted.length()).toString();
  }
}
