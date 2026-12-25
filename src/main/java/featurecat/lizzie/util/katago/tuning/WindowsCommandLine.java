package featurecat.lizzie.util.katago.tuning;

import java.io.File;
import java.util.Optional;

/**
 * What a Windows child process receives for one argument KG-next gives it.
 *
 * <p>A Windows process does not get its arguments one by one. The JDK writes them into one
 * command line, and the child splits that line again; KataGo does it with CommandLineToArgvW
 * (mainargs.cpp). With its default settings, as in the runtime KG-next ships (ProcessImpl of JDK
 * 21.0.13), the JDK writes an argument after the program name unchanged unless it contains
 * whitespace, and then puts it between double quotes, doubling only its trailing backslashes; a
 * quote inside it is not escaped, and an argument that already starts and ends with a quote is
 * written unchanged. An argument without a double quote therefore arrives as it is. One with a
 * double quote does not: CommandLineToArgvW reads {@code \"} as a quote and every other quote as
 * the start or end of a quoted part, which it removes, and a part left open runs into the next
 * argument.
 *
 * <p>This class follows that path for the arguments after the program name. It answers only
 * where the outcome is certain: it declines an argument that would not arrive as exactly one
 * argument and a {@code ""} inside a quoted part (Windows parsers disagree on it). JDK releases
 * disagree on whether whitespace other than space and tab gets an argument quoted, and
 * CommandLineToArgvW does not split there, so such an argument is read only when it arrives the
 * same either way.
 */
public final class WindowsCommandLine {
  private WindowsCommandLine() {}

  /** Whether the child processes of this JVM receive their arguments through a Windows line. */
  static boolean inUse() {
    return File.separatorChar == '\\';
  }

  /**
   * Returns what a child that splits its command line as KataGo does receives for {@code
   * argument}, or empty when it would not receive exactly that one argument or the outcome is not
   * certain (see the class comment).
   */
  static Optional<String> received(String argument) {
    if (argument.indexOf('"') < 0) {
      return Optional.of(argument);
    }
    boolean quoted = argument.length() >= 2 && argument.endsWith("\"") && argument.startsWith("\"");
    if (quoted) {
      return splitOne(argument);
    }
    boolean spaceOrTab = false;
    boolean otherWhitespace = false;
    for (int i = 0; i < argument.length(); i++) {
      char c = argument.charAt(i);
      if (c == ' ' || c == '\t') {
        spaceOrTab = true;
      } else if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
        otherWhitespace = true;
      }
    }
    if (spaceOrTab) {
      return splitOne(quotedByTheJdk(argument));
    }
    Optional<String> unquoted = splitOne(argument);
    if (!otherWhitespace) {
      return unquoted;
    }
    return unquoted.equals(splitOne(quotedByTheJdk(argument))) ? unquoted : Optional.empty();
  }

  /** {@code argument} as the JDK writes it when it quotes it for whitespace. */
  private static String quotedByTheJdk(String argument) {
    int trailing = 0;
    while (trailing < argument.length()
        && argument.charAt(argument.length() - 1 - trailing) == '\\') {
      trailing++;
    }
    return '"' + argument + "\\".repeat(trailing) + '"';
  }

  /**
   * Returns an argument the JDK writes so that such a child receives exactly {@code text}: the
   * text itself when it has no double quote, which then arrives unchanged, and otherwise the text
   * quoted as CommandLineToArgvW reads it back.
   */
  static String argumentFor(String text) {
    if (text.indexOf('"') < 0) {
      return text;
    }
    int trailing = 0;
    while (trailing < text.length() && text.charAt(text.length() - 1 - trailing) == '\\') {
      trailing++;
    }
    return '"' + withQuotesEscaped(text) + "\\".repeat(trailing) + '"';
  }

  /**
   * Returns {@code text}, part of a longer argument that does not both start and end with a
   * double quote, with its double quotes written so that such a child receives them.
   */
  public static String withQuotesEscaped(String text) {
    StringBuilder argument = new StringBuilder(text.length() + 8);
    int backslashes = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '\\') {
        backslashes++;
        continue;
      }
      if (c == '"') {
        argument.append("\\".repeat(2 * backslashes + 1));
      } else {
        argument.append("\\".repeat(backslashes));
      }
      argument.append(c);
      backslashes = 0;
    }
    return argument.append("\\".repeat(backslashes)).toString();
  }

  /**
   * Splits {@code written} as CommandLineToArgvW splits the arguments after the program name.
   * Returns the argument when there is exactly one and it ends outside a quoted part.
   */
  private static Optional<String> splitOne(String written) {
    StringBuilder value = new StringBuilder(written.length());
    boolean inQuotes = false;
    boolean ended = false;
    int i = 0;
    while (i < written.length()) {
      char c = written.charAt(i);
      if (ended) {
        if (c != ' ' && c != '\t') {
          return Optional.empty();
        }
        i++;
      } else if (c == '\\') {
        int run = 0;
        while (i < written.length() && written.charAt(i) == '\\') {
          run++;
          i++;
        }
        boolean quoteFollows = i < written.length() && written.charAt(i) == '"';
        value.append("\\".repeat(quoteFollows ? run / 2 : run));
        if (quoteFollows && run % 2 == 1) {
          value.append('"');
          i++;
        }
      } else if (c == '"') {
        if (inQuotes && i + 1 < written.length() && written.charAt(i + 1) == '"') {
          return Optional.empty();
        }
        inQuotes = !inQuotes;
        i++;
      } else if ((c == ' ' || c == '\t') && !inQuotes) {
        ended = true;
        i++;
      } else {
        value.append(c);
        i++;
      }
    }
    return inQuotes ? Optional.empty() : Optional.of(value.toString());
  }
}
