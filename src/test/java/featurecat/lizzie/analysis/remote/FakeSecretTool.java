package featurecat.lizzie.analysis.remote;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Answers like libsecret 0.21.4's secret-tool (tool/secret-tool.c): an unknown first argument
 * prints usage and exits with 2; lookup and clear exit with 1 and print nothing when no item
 * matches, and exit with 1 after printing "secret-tool: message" when the Secret Service fails.
 * Items are matched on the exact attribute list, which is how PlatformCredentialStore passes them.
 */
final class FakeSecretTool implements PlatformCredentialStore.CredentialCommandRunner {
  static final String USAGE = "usage: secret-tool store --label='label' attribute value ...\n";
  static final String SERVICE_ERROR = "secret-tool: Could not connect: No such file or directory\n";

  final Map<List<String>, String> items = new LinkedHashMap<>();
  final List<List<String>> commands = new ArrayList<>();
  final List<String> inputs = new ArrayList<>();
  boolean installed = true;
  boolean serviceReachable = true;

  FakeSecretTool put(CredentialStore.Kind kind, String account, String secret) {
    items.put(attributes(kind, account), secret);
    return this;
  }

  static List<String> attributes(CredentialStore.Kind kind, String account) {
    return List.of("application", "lizzieyzy-next", "kind", kind.id(), "account", account);
  }

  @Override
  public PlatformCredentialStore.CommandResult run(
      List<String> command, String input, Duration timeout) throws IOException {
    commands.add(List.copyOf(command));
    inputs.add(input == null ? "" : input);
    if (!installed || command.isEmpty() || !"secret-tool".equals(command.get(0))) {
      throw new IOException("Cannot run program \"" + String.join(" ", command) + "\"");
    }
    if (command.size() < 2) {
      return result(2, USAGE);
    }
    List<String> attributes = new ArrayList<>();
    for (String argument : command.subList(2, command.size())) {
      if (!argument.startsWith("--")) {
        attributes.add(argument);
      }
    }
    switch (command.get(1)) {
      case "store":
        if (!serviceReachable) return result(1, SERVICE_ERROR);
        // secret-tool stores standard input as it is, including a trailing line break.
        items.put(List.copyOf(attributes), input == null ? "" : input);
        return result(0, "");
      case "lookup":
        if (!serviceReachable) return result(1, SERVICE_ERROR);
        String secret = items.get(attributes);
        return secret == null ? result(1, "") : result(0, secret);
      case "clear":
        if (!serviceReachable) return result(1, SERVICE_ERROR);
        return items.remove(attributes) == null ? result(1, "") : result(0, "");
      default:
        return result(2, USAGE);
    }
  }

  String flattenedCommands() {
    StringBuilder out = new StringBuilder();
    for (List<String> command : commands) {
      if (out.length() > 0) {
        out.append('\n');
      }
      out.append(String.join(" ", command));
    }
    return out.toString();
  }

  private static PlatformCredentialStore.CommandResult result(int exitCode, String output) {
    return new PlatformCredentialStore.CommandResult(exitCode, output);
  }
}
