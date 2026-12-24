package featurecat.lizzie.util;

import java.util.List;
import java.util.Set;

/**
 * A KataGo command pasted over several lines. {@link Utils#splitCommand} separates arguments only
 * at spaces, so a line break or tab joins two of them and KataGo does not start.
 */
public final class PastedKataGoCommand {
  private static final Set<String> SUBCOMMANDS = Set.of("gtp", "analysis");

  /** The options of both subcommands that take a value; {@code -weights} is KataGo's old name. */
  private static final Set<String> VALUED =
      Set.of(
          "model", "weights", "human-model", "config", "override-config", "override-version",
          "analysis-threads");

  private PastedKataGoCommand() {}

  /**
   * Returns {@code command} with its line breaks and tabs outside quotes written so that they
   * separate arguments, when KataGo cannot read the arguments as they are and can read them then.
   * Any other command comes back unchanged: a line break may already work, as inside an
   * {@code -override-config} value, or be meant for a shell or for another program.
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
        || !SUBCOMMANDS.contains(arguments.get(1))) {
      return false;
    }
    for (int i = 2; i < arguments.size(); i++) {
      String option = arguments.get(i).replaceFirst("^--?", "");
      if (option.equals(arguments.get(i))) return false;
      if (option.equals("quit-without-waiting")) continue;
      if (!VALUED.contains(option) || ++i == arguments.size()) return false;
    }
    return true;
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
        // Overrides written one to a line stay one argument.
        boolean insideList =
            hasBreak(gap)
                && (i > 0 && command.charAt(i - 1) == ','
                    || end < command.length() && command.charAt(end) == ',');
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
