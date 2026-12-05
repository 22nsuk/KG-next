package featurecat.lizzie.analysis;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Why a confirmed engine-game participant command failed, as shown to the user. Engine responses
 * and GTP command lines are only ever arguments, never translated.
 */
final class EngineGameCommandFailure {
  private static final Logger LOG = LoggerFactory.getLogger(EngineGameCommandFailure.class);

  /** The GTP command a stop fence sends. */
  static final String FENCE = "name";

  private EngineGameCommandFailure() {}

  static String timeout() {
    return EngineGameParameterSession.text("EngineGameCommand.timeout");
  }

  /** The command could not be queued or written; {@code command} null means the stop fence. */
  static String notSent(String command, EngineCommandVisibility visibility) {
    return notSent(command, null, visibility);
  }

  /** A protected engine can echo its command in either the exception or its cause. */
  static String notSent(String command, RuntimeException cause, EngineCommandVisibility visibility) {
    String sharedCommand = command == null ? FENCE : visibility.engineOutput(command);
    if (cause != null) {
      if (visibility.isHidden()) {
        LOG.warn(
            "Engine-game command {} could not be sent: {}", sharedCommand, cause.getClass().getName());
      } else {
        LOG.warn("Engine-game command {} could not be sent", sharedCommand, cause);
      }
    }
    return EngineGameParameterSession.text("EngineGameCommand.notSent", sharedCommand);
  }

  static String rejected(String command, String response) {
    return EngineGameParameterSession.text("EngineGameCommand.rejected", command, response);
  }

  static String readerChanged() {
    return EngineGameParameterSession.text("EngineGameCommand.readerChanged");
  }

  static String transactionLost() {
    return EngineGameParameterSession.text("EngineGameParameters.transactionLost");
  }

  static String positionFailed() {
    return EngineGameParameterSession.text("EngineGameCommand.positionFailed");
  }
}
