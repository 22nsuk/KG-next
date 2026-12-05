package featurecat.lizzie.util;

/**
 * The saved form of an engine command the user chose to hide in the engine editor: {@code
 * encryption||<blob>}. The blob is the command under a key every copy of the application holds, so
 * neither it nor any part of it is a summary of the command. User configuration stores this form,
 * so it never changes.
 */
public final class HiddenEngineCommand {
  private static final String PREFIX = "encryption||";

  private HiddenEngineCommand() {}

  /** Whether a saved command is in the hidden form. */
  public static boolean isHidden(String savedCommand) {
    return savedCommand != null && savedCommand.startsWith(PREFIX);
  }

  /** The command to launch: a hidden command decoded, any other saved command as it is. */
  public static String decode(String savedCommand) {
    return isHidden(savedCommand)
        ? Utils.doDecrypt2(savedCommand.substring(PREFIX.length()))
        : savedCommand;
  }

  /** The hidden form of a command. */
  public static String encode(String command) {
    return PREFIX + Utils.doEncrypt2(command);
  }
}
