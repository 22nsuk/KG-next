package featurecat.lizzie.analysis;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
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
  private boolean goesOn;
  private String breadth = "0.04";
  private String advantage = "0";

  private GameGtpFixture(Path directory, String name, String program) {
    this.directory = directory;
    this.name = name;
    this.program = program;
    streams = program.equals("KataGo") || program.equals("Sayuri");
  }

  /** Arguments: the directory shared with the test, the name of the entry, the GTP name. */
  public static void main(String[] args) throws Exception {
    new GameGtpFixture(Path.of(args[0]), args[1], args[2]).run();
  }

  static Path log(Path directory, String name) {
    return directory.resolve(name + ".log");
  }

  static Path position(Path directory, String name) {
    return directory.resolve(name + ".position");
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

  /** With this file, an analysis goes on until the next command, and names the reply as best move. */
  static Path analysis(Path directory, String name) {
    return directory.resolve(name + ".analysis");
  }

  /** Has an engine that is held go on until the next {@code name}, and takes the file away. */
  static Path goOn(Path directory, String name) {
    return directory.resolve(name + ".goOn");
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
      if (Files.exists(commands(directory, name)) && !listedCommands().contains(words[0])) {
        out.print("?" + id + " unknown command\n\n");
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
      while (!goesOn && isHeld(words[0])) {
        goesOn = Files.deleteIfExists(goOn(directory, name));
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
        case "kata-set-param" -> set(words[1], words[2]);
        case "kata-set-params" -> {
          Matcher found = Pattern.compile("\"(\\w+)\":\"?([-.\\d]+)").matcher(command);
          while (found.find()) set(found.group(1), found.group(2));
        }
        case "fixed_handicap", "place_free_handicap" -> {
          if (handicapStones().equals("exit")) System.exit(1);
          for (String point : handicapStones().split(" ")) play(point, "B");
        }
        case "loadsgf" -> load(Files.readString(Path.of(command.substring(8).trim())));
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
                  default -> "";
                };
            case "kata-get-param-state" -> {
              String value = words[1].equals("analysisWideRootNoise") ? breadth : advantage;
              yield " {\"value\":" + value + ",\"configuredValue\":\"" + value + "\"}";
            }
            case "fixed_handicap", "place_free_handicap" -> " " + handicapStones();
            case "list_commands" -> " " + String.join("\n", listedCommands());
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

  private boolean isHeld(String command) throws IOException {
    try {
      String held = Files.readString(hold(directory, name));
      return held.isEmpty() || List.of(held.split(" ")).contains(command);
    } catch (NoSuchFileException released) {
      return false;
    }
  }

  private List<String> listedCommands() throws IOException {
    Path listed = commands(directory, name);
    return Files.exists(listed) ? Files.readAllLines(listed) : List.of("protocol_version");
  }

  private String handicapStones() throws IOException {
    Path chosen = handicap(directory, name);
    return Files.exists(chosen) ? Files.readString(chosen) : HANDICAP;
  }

  private String awaitMove() throws Exception {
    Path reply = reply(directory, name);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (!Files.exists(reply)) {
      if (System.nanoTime() > deadline) System.exit(1);
      Thread.sleep(5L);
    }
    String move = Files.readString(reply).trim();
    Files.delete(reply);
    return move;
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

  private void writePosition() throws IOException {
    Files.writeString(position(directory, name), stones.toString());
  }
}
