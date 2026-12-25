package featurecat.lizzie.util;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A KataGo command pasted over several lines. {@link Utils#splitCommand} separates arguments only
 * at spaces, so a line break or tab joins two of them and KataGo does not start.
 */
public final class PastedKataGoCommand {
  /** The options that take a value, for each subcommand the application starts. */
  private static final Map<String, Set<String>> VALUED =
      Map.of(
          "gtp",
          Set.of("-model", "-human-model", "-config", "-override-config", "-override-version"),
          "analysis",
          Set.of("-model", "-human-model", "-config", "-override-config", "-analysis-threads"));

  private PastedKataGoCommand() {}

  /**
   * Returns {@code command} with its line breaks and tabs outside quotes written so that they
   * separate arguments, when KataGo cannot read the arguments as they are and can read them then.
   * Any other command comes back unchanged: a line break may already work, as inside an
   * {@code -override-config} value, or be meant for a shell or for another program.
   *
   * <p>KataGo also starts when a version, or a setting it does not know, has the next option hidden
   * after a line break. That option had no effect, so it is separated too.
   */
  public static String onOneLine(String command) {
    if (runsKataGo(Utils.splitCommand(command))) return command;
    String oneLine = separated(command);
    return runsKataGo(Utils.splitCommand(oneLine)) ? oneLine : command;
  }

  /** Whether {@code arguments} name KataGo itself and have the form it accepts. */
  private static boolean runsKataGo(List<String> arguments) {
    if (arguments.size() < 2
        || hasBreak(arguments.get(0))
        || !KataGoAutoSetupHelper.looksLikeKataGoExecutable(arguments.get(0))
        || CommandLaunchHelper.isIndirectLauncher(arguments.get(0))
        || !VALUED.containsKey(arguments.get(1))) {
      return false;
    }
    Set<String> valued = VALUED.get(arguments.get(1));
    for (int i = 2; i < arguments.size(); i++) {
      String option = arguments.get(i);
      if (option.equals("-quit-without-waiting") && arguments.get(1).equals("analysis")) continue;
      if (!valued.contains(option) || ++i == arguments.size()) return false;
      if (!isReadable(option, arguments.get(i))) return false;
    }
    return true;
  }

  private static boolean isReadable(String option, String value) {
    return switch (option) {
      case "-override-config" ->
          Arrays.stream(value.split(",")).allMatch(PastedKataGoCommand::isOverride);
      // KataGo repeats it as it is. A break inside it is one before the next option.
      case "-override-version" -> !hasBreak(value.strip());
      // KataGo skips a break before a number, but not one after it.
      case "-analysis-threads" -> !hasBreak(value.stripLeading());
      default -> !hasBreak(value);
    };
  }

  /** KataGo skips an empty item, and trims the key and the value of any other. */
  private static boolean isOverride(String item) {
    int equals = item.indexOf('=');
    return item.isBlank()
        || equals >= 0
            && !hasBreak(item.substring(0, equals).strip())
            && !hasBreak(item.substring(equals + 1).strip());
  }

  private static boolean hasBreak(String text) {
    return text.chars().anyMatch(PastedKataGoCommand::isBreak);
  }

  private static boolean isBreak(int c) {
    return c == '\n' || c == '\r' || c == '\t';
  }

  private static String separated(String command) {
    StringBuilder result = new StringBuilder(command.length());
    char openQuote = 0;
    for (int i = 0; i < command.length(); i++) {
      char c = command.charAt(i);
      if (openQuote == 0 && (c == ' ' || isBreak(c))) {
        int end = i;
        while (end < command.length() && (command.charAt(end) == ' ' || isBreak(command.charAt(end))))
          end++;
        String gap = command.substring(i, end);
        // Overrides written one to a line stay one argument. The next option is not one of them.
        boolean insideList =
            hasBreak(gap)
                && end < command.length()
                && command.charAt(end) != '-'
                && (i > 0 && command.charAt(i - 1) == ',' || command.charAt(end) == ',');
        if (!insideList) result.append(hasBreak(gap) ? " " : gap);
        i = end - 1;
        continue;
      }
      if (openQuote != 0) {
        if (c == openQuote) openQuote = 0;
      } else if (c == '"' || c == '\'') {
        openQuote = c;
      }
      result.append(c);
    }
    return result.toString();
  }
}
