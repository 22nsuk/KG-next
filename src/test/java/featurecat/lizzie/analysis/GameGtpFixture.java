package featurecat.lizzie.analysis;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fake GTP engine that plays. It keeps the stones that it was told, and thinks about a move until
 * the test writes that move for it. Like a real engine it reads nothing else in the meantime.
 */
public final class GameGtpFixture {
  private static final Pattern SGF_STONES = Pattern.compile("\\b(A?)([BW])((?:\\[[a-s]{2}\\])+)");

  /** What an engine that knows little more than GTP itself can do. */
  static final List<String> BASIC_COMMANDS =
      List.of(
          "boardsize", "clear_board", "genmove", "komi", "list_commands", "name", "play", "quit",
          "undo", "version");

  /** The stones of a handicap game, unless the test names others. */
  private static final String HANDICAP = "D4 Q16";

  private final Path directory;
  private final String name;
  private final String program;

  /** The reply begins at once, and the move follows in a line of its own. */
  private final boolean streams;

  private final Map<String, String> stones = new TreeMap<>();
  private final Deque<String> moves = new ArrayDeque<>();
  private String writtenMoves;
  private String writtenPosition;
  private boolean goesOn;
  private String breadth = "0.04";
  private String advantage = "0";
  private String rules =
      "{\"ko\":\"POSITIONAL\",\"scoring\":\"AREA\",\"tax\":\"NONE\",\"suicide\":true"
          + ",\"hasButton\":false,\"whiteHandicapBonus\":\"0\",\"friendlyPassOk\":false}";

  private GameGtpFixture(Path directory, String name, String program) {
    this.directory = directory;
    this.name = name;
    this.program = program;
    streams = program.equals("KataGo") || program.equals("Sayuri");
  }

  /** Arguments: the directory shared with the test, the name of the entry, the GTP name. */
  public static void main(String[] args) throws Exception {
    Runtime.getRuntime().addShutdownHook(new Thread(() -> stay(Path.of(args[0]), args[1])));
    try {
      new GameGtpFixture(Path.of(args[0]), args[1], args[2]).run();
    } catch (Exception failure) {
      String place = "";
      for (StackTraceElement frame : failure.getStackTrace()) {
        if (!frame.getClassName().equals(GameGtpFixture.class.getName())) continue;
        place = " at " + frame;
        break;
      }
      try {
        Files.writeString(failure(Path.of(args[0]), args[1]), failure + place);
      } catch (IOException unwritten) {
        failure.addSuppressed(unwritten);
      }
      throw failure;
    }
  }

  private static void stay(Path directory, String name) {
    try {
      Path file = stays(directory, name);
      String self = String.valueOf(ProcessHandle.current().pid());
      while (Files.exists(file) && Files.readString(file).equals(self)) Thread.sleep(20L);
    } catch (IOException | InterruptedException ended) {
      // The test is over.
    }
  }

  static Path log(Path directory, String name) {
    return directory.resolve(name + ".log");
  }

  static Path position(Path directory, String name) {
    return directory.resolve(name + ".position");
  }

  /** The moves that the engine knows, passes included, the last one first. */
  static Path moves(Path directory, String name) {
    return directory.resolve(name + ".moves");
  }

  /** Why the engine has ended, if no test asked it to. */
  static Path failure(Path directory, String name) {
    return directory.resolve(name + ".failure");
  }

  static Path reply(Path directory, String name) {
    return directory.resolve(name + ".reply");
  }

  /** While this file exists, the engine answers a request for a move with an error. */
  static Path refusal(Path directory, String name) {
    return directory.resolve(name + ".refusal");
  }

  /** While this file exists, the game is over for the engine after a pass: it refuses another. */
  static Path refusedPass(Path directory, String name) {
    return directory.resolve(name + ".refusedPass");
  }

  /** The stones that the engine chooses for a handicap game, or {@code exit} to end instead. */
  static Path handicap(Path directory, String name) {
    return directory.resolve(name + ".handicap");
  }

  /**
   * While this file exists, the engine carries out nothing but requests for a move. If it names
   * commands, the engine goes on until the first of these.
   */
  static Path hold(Path directory, String name) {
    return directory.resolve(name + ".hold");
  }

  /** While this file names the process of the engine, that ignores every request to end. */
  static Path stays(Path directory, String name) {
    return directory.resolve(name + ".stays");
  }

  /** With this file, an analysis goes on until the next command, and names the reply as best move. */
  static Path analysis(Path directory, String name) {
    return directory.resolve(name + ".analysis");
  }

  /** While this file exists, the engine writes a line to its error stream before it is held. */
  static Path diagnostic(Path directory, String name) {
    return directory.resolve(name + ".diagnostic");
  }

  /** Has an engine that is held go on until the next {@code name}, and takes the file away. */
  static Path goOn(Path directory, String name) {
    return directory.resolve(name + ".goOn");
  }

  /**
   * How the engine is odd about a command, for example {@code refuses kata-get-rules}. It can also
   * be that it {@code ignores} the command, or {@code ends} at it once.
   */
  static Path odd(Path directory, String name) {
    return directory.resolve(name + ".odd");
  }

  /**
   * The commands that the engine lists, one in a line. It refuses all others. Without this file it
   * lists a single one and refuses none.
   */
  static Path commands(Path directory, String name) {
    return directory.resolve(name + ".commands");
  }

  private void run() throws Exception {
    PrintStream out = new PrintStream(System.out, false, StandardCharsets.UTF_8);
    BufferedReader in =
        new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    for (String line; (line = in.readLine()) != null; ) {
      Matcher numbered = Pattern.compile("(\\d+) (.*)").matcher(line);
      String id = numbered.matches() ? numbered.group(1) : "";
      String command = id.isEmpty() ? line : numbered.group(2);
      String[] words = command.split(" ");
      Files.writeString(
          log(directory, name),
          command + "\n",
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
      String known = read(commands(directory, name));
      if (known != null && known.lines().noneMatch(words[0]::equals)) {
        out.print("?" + id + " unknown command\n\n");
        out.flush();
        continue;
      }
      String odd = read(odd(directory, name));
      if (odd != null && odd.endsWith(" " + words[0])) {
        if (odd.startsWith("ends")) {
          Files.delete(odd(directory, name));
          System.exit(1);
        }
        if (odd.startsWith("refuses")) out.print("?" + id + " no\n\n");
        out.flush();
        continue;
      }
      if (words[0].contains("genmove")) {
        if (Files.exists(refusal(directory, name))) {
          out.print("?" + id + " no move\n\n");
          out.flush();
          continue;
        }
        String color = words[1].toUpperCase();
        if (streams) {
          out.print("=" + id + "\n");
          out.flush();
        }
        String move = awaitMove();
        if (move.equals("exit")) System.exit(1);
        if (move.equals("?")) {
          out.print("?" + id + " no move\n\n");
          out.flush();
          continue;
        }
        if (!move.equals("resign")) play(move, color);
        writePosition();
        out.print(streams ? "play " + move + "\n\n" : "=" + id + " " + move + "\n\n");
        out.flush();
        continue;
      }
      if (words[0].endsWith("analyze") && Files.exists(analysis(directory, name))) {
        out.print("=" + id + "\n");
        out.flush();
        while (!in.ready()) {
          if (Files.exists(reply(directory, name))) {
            String move = awaitMove();
            String half = words[0].startsWith("kata") ? "0.5" : "5000";
            out.print(
                ("info move " + move + " visits 100 winrate " + half + " scoreMean 0 scoreStdev 1")
                    + (" prior " + half + " lcb " + half + " order 0 pv " + move + "\n"));
            out.flush();
          }
          Thread.sleep(5L);
        }
        out.print("\n");
        out.flush();
        continue;
      }
      if (words[0].equals("name")) goesOn = false;
      if (Files.exists(diagnostic(directory, name)) && isHeld(words[0])) {
        System.err.println("a diagnostic");
        System.err.flush();
      }
      while (!goesOn && isHeld(words[0])) {
        goesOn = take(goOn(directory, name)) != null;
        Thread.sleep(5L);
      }
      if (command.startsWith("play ")
          && words[2].equalsIgnoreCase("pass")
          && "pass".equalsIgnoreCase(moves.peek())
          && Files.exists(refusedPass(directory, name))) {
        out.print("?" + id + " the game is over\n\n");
        out.flush();
        continue;
      }
      switch (words[0]) {
        case "clear_board", "boardsize" -> clear();
        case "play" -> play(words[2].toUpperCase(), words[1].toUpperCase());
        case "undo" -> stones.remove(moves.isEmpty() ? "" : moves.pop());
        case "kata-set-param" -> {
          // Without a value the engine goes back to its own one.
          if (words.length > 2) set(words[1], words[2]);
        }
        case "kata-set-params" -> {
          Matcher found = Pattern.compile("\"(\\w+)\":\"?([-.\\d]+)").matcher(command);
          while (found.find()) set(found.group(1), found.group(2));
        }
        case "fixed_handicap", "place_free_handicap" -> {
          if (handicapStones().equals("exit")) System.exit(1);
          for (String point : handicapStones().split(" ")) play(point, "B");
        }
        case "loadsgf" -> load(Files.readString(Path.of(command.substring(8).trim())));
        case "kata-set-rules" -> rules = command.substring("kata-set-rules ".length());
        default -> {}
      }
      writePosition();
      String body =
          switch (words[0]) {
            case "name" -> " " + program;
            case "version" -> " 1.18.2";
            case "kata-get-param" ->
                switch (words[1]) {
                  case "analysisWideRootNoise" -> " " + breadth;
                  case "playoutDoublingAdvantage" -> " " + advantage;
                  case "maxTime" -> " 1e20";
                  case "maxPlayouts" -> " 1125899906842624";
                  case "maxVisits" -> " 500";
                  default -> "";
                };
            case "kata-get-param-state" -> {
              String value = words[1].equals("analysisWideRootNoise") ? breadth : advantage;
              yield " {\"value\":" + value + ",\"configuredValue\":\"" + value + "\"}";
            }
            case "kata-get-rules" -> " " + rules;
            case "fixed_handicap", "place_free_handicap" -> " " + handicapStones();
            case "list_commands" ->
                " "
                    + (known == null
                        ? "protocol_version"
                        : String.join("\n", known.lines().toList()));
            default -> "";
          };
      out.print("=" + id + body + "\n\n");
      out.flush();
      if (words[0].equals("quit")) return;
    }
  }

  private void set(String parameter, String value) {
    if (parameter.equals("analysisWideRootNoise")) breadth = value;
    if (parameter.equals("playoutDoublingAdvantage")) advantage = value;
  }

  /**
   * What the test has written there, or null without such a file. Windows denies access to a file
   * that is being deleted until that is done. A file that stays denied is an error.
   */
  private static String read(Path file) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (true) {
      try {
        return Files.readString(file);
      } catch (NoSuchFileException absent) {
        return null;
      } catch (AccessDeniedException denied) {
        if (System.nanoTime() > deadline) throw denied;
        Thread.sleep(5L);
      }
    }
  }

  /** Reads the file and takes it away. */
  private static String take(Path file) throws Exception {
    String text = read(file);
    if (text != null) Files.delete(file);
    return text;
  }

  private boolean isHeld(String command) throws Exception {
    String held = read(hold(directory, name));
    return held != null && (held.isEmpty() || List.of(held.split(" ")).contains(command));
  }

  private String handicapStones() throws Exception {
    String chosen = read(handicap(directory, name));
    return chosen != null ? chosen : HANDICAP;
  }

  private String awaitMove() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    String move;
    while ((move = take(reply(directory, name))) == null) {
      if (System.nanoTime() > deadline) throw new IllegalStateException("no reply from the test");
      Thread.sleep(5L);
    }
    return move.trim();
  }

  /** Captures are left out, as no test needs them. */
  private void play(String move, String color) {
    moves.push(move);
    if (!move.equalsIgnoreCase("pass")) stones.put(move, color);
  }

  private void clear() {
    stones.clear();
    moves.clear();
  }

  private void load(String sgf) {
    clear();
    Matcher found = SGF_STONES.matcher(sgf);
    while (found.find()) {
      for (String point : found.group(3).substring(1).split("\\]\\[?")) {
        String column = "ABCDEFGHJKLMNOPQRST".substring(point.charAt(0) - 'a').substring(0, 1);
        play(column + (19 - (point.charAt(1) - 'a')), found.group(2));
      }
    }
  }

  /**
   * Writing empties a file first. A command that changes no move or no stone leaves the file of it
   * alone, so that a test can read it as soon as the log names such a command.
   */
  private void writePosition() throws IOException {
    String played = String.join(" ", moves).toUpperCase();
    if (!played.equals(writtenMoves)) Files.writeString(moves(directory, name), played);
    writtenMoves = played;
    String position = stones.toString();
    if (position.equals(writtenPosition)) return;
    Files.writeString(position(directory, name), position);
    writtenPosition = position;
  }
}
