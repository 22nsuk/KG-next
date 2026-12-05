package featurecat.lizzie.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import java.util.regex.Pattern;
import org.slf4j.Logger;

/**
 * Keeps SSH library warnings and errors in the shared log without their text. SSHD formats session
 * identities, addresses and remote disconnect messages into both the message and the exception
 * text, so only the library's own vocabulary is recorded: the level, the logger and the exception
 * class names.
 */
final class SshLibraryEventAppender extends AppenderBase<ILoggingEvent> {
  static final String LIBRARY_LOGGER = "org.apache.sshd";

  private static final Pattern LIBRARY_CLASS =
      Pattern.compile("org\\.apache\\.sshd(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)*");
  private static final Pattern SIMPLE_NAME = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");

  private final Logger target;

  SshLibraryEventAppender(Logger target) {
    this.target = target;
  }

  @Override
  protected void append(ILoggingEvent event) {
    Level level = event.getLevel();
    if (level == null || !level.isGreaterOrEqual(Level.WARN)) return;
    String source = sourceOf(event.getLoggerName());
    String errorType = errorTypeOf(event.getThrowableProxy());
    if (level.isGreaterOrEqual(Level.ERROR)) {
      target.error("SSH library event level=ERROR source={} errorType={}", source, errorType);
    } else {
      target.warn("SSH library event level=WARN source={} errorType={}", source, errorType);
    }
  }

  /** SSHD names its loggers after its classes; any other name is not library vocabulary. */
  static String sourceOf(String loggerName) {
    return loggerName != null && LIBRARY_CLASS.matcher(loggerName).matches()
        ? loggerName
        : LIBRARY_LOGGER;
  }

  static String errorTypeOf(IThrowableProxy error) {
    if (error == null || error.getClassName() == null) return "none";
    String className = error.getClassName();
    String simpleName = className.substring(className.lastIndexOf('.') + 1);
    return SIMPLE_NAME.matcher(simpleName).matches() ? simpleName : "unknown";
  }
}
