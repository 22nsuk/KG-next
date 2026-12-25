package featurecat.lizzie.logging;

import featurecat.lizzie.util.Utils;
import java.util.ArrayList;
import java.util.List;

/**
 * A command without its account, as every log, diagnostic, export and window takes it. The command
 * is read once, so all of them agree on what belongs to the account. Only the code that starts a
 * process uses the original.
 *
 * <p>An account among KataGo overrides hides everything after it: a stray quote can split it, and
 * its rest can look like an option. The account of another option is that option's one value.
 */
public final class SharedCommand {
  private static final String REDACTED = "<redacted>";

  private final List<String> arguments;
  private final boolean holdsAccount;
  private final String text;

  private SharedCommand(List<String> command, String typed) {
    List<String> shared = new ArrayList<>(command.size());
    boolean overrides = false;
    boolean valueFollows = false;
    boolean restHidden = false;
    boolean found = false;
    for (String element : command) {
      String argument = element == null ? "" : element;
      boolean accountOption = ExportSanitizer.isAccountOption(argument);
      if (restHidden || valueFollows) {
        shared.add(REDACTED);
      } else {
        int value = accountOption ? -1 : PersistenceSanitizer.accountValueStart(argument);
        String known = value < 0 ? argument : argument.substring(0, value);
        overrides |=
            PersistenceSanitizer.overridesStart(known) >= 0
                || PersistenceSanitizer.holdsContributionEntry(known);
        shared.add(value < 0 ? argument : known + REDACTED);
        // One argument can be a whole command for a shell, with spaces before its account.
        restHidden = value >= 0 && (overrides || known.indexOf(' ') >= 0);
        found |= accountOption || value >= 0;
      }
      valueFollows = accountOption;
    }
    arguments = List.copyOf(shared);
    holdsAccount = found;
    text = found || typed == null ? Utils.joinCommand(arguments) : typed;
  }

  public static SharedCommand of(String command) {
    String typed = command == null ? "" : command;
    return new SharedCommand(Utils.splitCommand(typed), typed);
  }

  public static SharedCommand of(List<String> command) {
    return new SharedCommand(command, null);
  }

  public boolean holdsAccount() {
    return holdsAccount;
  }

  public List<String> arguments() {
    return arguments;
  }

  /** As typed if it holds no account; else written from {@link #arguments()}. */
  public String text() {
    return text;
  }
}
