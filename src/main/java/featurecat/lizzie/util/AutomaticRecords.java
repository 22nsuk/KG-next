package featurecat.lizzie.util;

import featurecat.lizzie.Config;
import featurecat.lizzie.rules.SGFParser;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.json.JSONObject;
import org.slf4j.LoggerFactory;

/**
 * Decides which automatic records must be kept before one is replaced, and keeps them. Every way of
 * replacing one asks here: the final save, the periodic save and the promotion at startup. Used on
 * the shared save worker. Each record is read once. Who replaces one then asks {@link
 * #requireUnchanged}, because the decision says nothing about a file that came later.
 */
public final class AutomaticRecords {
  private enum State {
    ABSENT,
    DELETED,
    EMPTY,
    GAME,
    /** Its beginning is missing. It opens, but must not replace a game. */
    FRAGMENT,
    DAMAGED,
    UNREADABLE
  }

  private static final Set<State> IN_DOUBT =
      Set.of(State.FRAGMENT, State.DAMAGED, State.UNREADABLE);
  private static final Pattern SGF_BEGINNING = Pattern.compile("\\uFEFF?\\s*\\(\\s*;");
  private static final Set<String> FORMAT_PROPERTIES =
      Set.of(
          "FF", "GM", "CA", "AP", "ST", "SZ", "KM", "HA", "RU", "DT", "DZ", "KO", "PL", "KGCM",
          "LZ", "LZ2", "LZOP", "LZOP2", "KGP");
  /**
   * Text that says nothing while it is blank: every SimpleText and Text property of FF[1] to FF[4]
   * (https://www.red-bean.com/sgf/proplist_ff.html) that is not listed above, and the time limit.
   * Labels and figures also name a point or a diagram, so they and all others count while blank.
   */
  private static final Set<String> TEXT_PROPERTIES =
      Set.of(
          "C", "N", "PB", "PW", "RE", "GC", "GN", "EV", "RO", "PC", "ON", "OT", "US", "SO", "AN",
          "CP", "BR", "WR", "BT", "WT", "TM", "ID", "AS", "IP", "IY", "SU");

  /**
   * What nobody can see in a text: every kind of space, control characters, the characters that
   * Unicode calls default ignorable, such as those of no width, and the empty Braille pattern.
   */
  private static final Pattern NOTHING_VISIBLE =
      Pattern.compile(
          "[\\p{IsWhite_Space}\\p{Cc}\\x{AD}\\x{34F}\\x{61C}\\x{115F}\\x{1160}\\x{17B4}\\x{17B5}"
              + "\\x{180B}-\\x{180F}\\x{200B}-\\x{200F}\\x{202A}-\\x{202E}\\x{2060}-\\x{206F}\\x{2800}"
              + "\\x{3164}\\x{FE00}-\\x{FE0F}\\x{FEFF}\\x{FFA0}\\x{FFF0}-\\x{FFF8}"
              + "\\x{1BCA0}-\\x{1BCA3}\\x{1D173}-\\x{1D17A}\\x{E0000}-\\x{E0FFF}]*+");

  private final Path directory;
  private final JSONObject metadata;
  private final SGFParser.ParseOptions options;
  private final Files files;
  private final Known known;
  private int intended;
  private boolean undecided;
  private Path damagedByIntent;
  private boolean intentUnreadable;
  private Config.SavedBoardSave manifest;
  private AutomaticRecord.ChangedException change;
  private final State[] states = new State[3];
  /** What {@link #states} was read from, so that both speak of the same content. */
  private final AutomaticRecord[] readings = new AutomaticRecord[3];

  /** The files themselves. */
  public interface Files {
    AutomaticRecord read(Path record);

    /** Keeps a record under another name. False when it must not be replaced yet. */
    boolean keep(AutomaticRecord record, boolean makesWay)
        throws AutomaticRecord.ChangedException;
  }

  /**
   * What this session itself has put into the records or seen there, as {@link
   * AutomaticRecord#content} names it.
   *
   * @param opened the record that was opened, or null
   * @param written what each slot got from the last save of this session
   */
  public record Known(String opened, Map<Integer, String> written) {
    private boolean isNothing() {
      return opened == null && written.isEmpty();
    }

    private boolean contains(String content) {
      return content != null && (content.equals(opened) || written.containsValue(content));
    }
  }

  /**
   * @param promoted what is about to replace the exit record, or null. It counts as what the
   *     periodic record holds, so that no other content is judged in its place
   */
  public AutomaticRecords(
      Path directory, JSONObject metadata, SGFParser.ParseOptions options, Files files,
      Known known, AutomaticRecord promoted) {
    this.directory = directory;
    this.metadata = metadata;
    this.options = options;
    this.files = files;
    this.known = known;
    readings[2] = promoted;
    try {
      AutomaticSaveIntent intent = AutomaticSaveIntent.read(directory);
      if (intent != null && intent.matchingSgf(reading(intent.index())) != null) {
        intended = intent.index();
      }
    } catch (DamagedRecordException damaged) {
      undecided = true;
      damagedByIntent = damaged.record().toAbsolutePath().normalize();
    } catch (IOException unreadable) {
      undecided = true;
      intentUnreadable = true;
    }
  }

  /**
   * Keeps what a new game must not replace yet. A record that could not be kept stays listed in the
   * manifest, also for the next start, and must not be replaced.
   *
   * @param lastUnopened whether the user expects the last game to open and has not seen it
   * @param resumes whether the next start opens the last game
   * @param forNewGame whether a new game is waiting. Only then is a record moved that cannot be read
   * @param recovered whether the recovery succeeded. Otherwise a manifest that cannot be written must
   *     stop the save before it touches a record
   */
  public void keep(
      Config.SavedBoardSave manifest, boolean lastUnopened, boolean resumes, boolean forNewGame,
      boolean recovered) throws IOException {
    Set<Integer> worth = worthKeeping(lastUnopened, resumes, forNewGame);
    if (!forNewGame
        && (intentUnreadable || worth.stream().anyMatch(i -> state(i) == State.UNREADABLE))) {
      throw new IOException("An automatic record cannot be read now: " + directory);
    }
    boolean listed = isUnkept(metadata, 1) || isUnkept(metadata, 2);
    if (!worth.isEmpty() || listed || !recovered) {
      // Listed first: when this stops halfway, the next start still knows what to keep.
      withUnkept(manifest, worth).write();
      try {
        for (var rest = worth.iterator(); rest.hasNext(); ) {
          int index = rest.next();
          if (!files.keep(reading(index), makesWay(index, forNewGame))) continue;
          forgetIfMovedAside(index);
          rest.remove();
        }
      } catch (AutomaticRecord.ChangedException changed) {
        change = changed;
      }
      this.manifest = withUnkept(manifest, worth);
      // Judged again, a record that was moved is gone. Only the list still says why to keep the other.
      if (change != null) return;
    }
    if (undecided || forNewGame) {
      try {
        AutomaticSaveIntent.settle(directory);
      } catch (IOException held) {
        // What is left of it stops every save by itself. The list above must still be published.
        LoggerFactory.getLogger(AutomaticRecords.class)
            .warn("The automatic-save intent cannot be settled now", held);
      }
    }
  }

  /** The manifest to publish after {@link #keep}, or null when it did not change. */
  public Config.SavedBoardSave manifest() {
    return manifest;
  }

  /** Not null when a record changed before it was kept: all must be judged again. */
  public AutomaticRecord.ChangedException change() {
    return change;
  }

  /** Keeping a record may have moved it. Then its place is expected to be free. */
  private void forgetIfMovedAside(int index) {
    AutomaticRecord now = AutomaticRecord.read(record(index));
    if (now.isAbsent()) readings[index] = now;
  }

  /**
   * To be asked right before a record is replaced. Both must be as they were judged: a new game in
   * one of them may be the last good one.
   */
  public void requireUnchanged() throws AutomaticRecord.ChangedException {
    for (AutomaticRecord reading : readings) {
      if (reading != null && !reading.isUnchanged()) {
        throw new AutomaticRecord.ChangedException(reading.path());
      }
    }
  }

  /**
   * While the last game is whole, replacing it or an older one is ordinary, unless the user still
   * waits for it. When it is damaged, unreadable or unknown, any record may be the last good one.
   * That this session wrote it does not help while it is unreadable: it may have changed since.
   */
  private Set<Integer> worthKeeping(boolean lastUnopened, boolean resumes, boolean forNewGame) {
    int newest =
        intended != 0 ? intended : metadata.optInt("save-auto-game-index2", -1) == -5 ? 2 : 1;
    State newestState = state(newest);
    int last =
        newestState == State.ABSENT || newestState == State.EMPTY ? 3 - newest : newest;
    boolean settled = !undecided && !IN_DOUBT.contains(state(last));
    // Something else has replaced it since. The next start would open it, but this session did not.
    boolean replaced = forNewGame && resumes && !known.isNothing()
        && !known.contains(reading(last).content());
    Set<Integer> worth = new TreeSet<>();
    for (int index = 1; index <= 2; index++) {
      boolean unkept = isUnkept(metadata, index);
      if (!unkept && settled && !(index == last && (lastUnopened || replaced))) continue;
      // Without a new game only the damaged one makes way. The other one is opened next.
      if (!unkept && !undecided && !forNewGame && index != last) continue;
      State state = state(index);
      if (state == State.ABSENT || state == State.DELETED || state == State.EMPTY) continue;
      // It opens by itself, and nothing is about to replace it.
      if (!unkept && !undecided && !forNewGame && state == State.FRAGMENT) continue;
      if (isAsWritten(index)) continue;
      boolean seen = state == State.GAME && known.contains(reading(index).content());
      if (unkept || !seen) worth.add(index);
    }
    return worth;
  }

  /**
   * A damaged record is renamed instead of copied. A fragment can still be opened, so it stays until a
   * new game is waiting.
   */
  private boolean makesWay(int index, boolean forNewGame) {
    return state(index) == State.DAMAGED || (state(index) == State.FRAGMENT && forNewGame);
  }

  /** Also when the manifest lists it: it was held for a moment then. */
  private boolean isAsWritten(int index) {
    String written = known.written().get(index);
    return written != null && written.equals(reading(index).content());
  }

  private State state(int index) {
    if (states[index] == null) states[index] = readState(index);
    return states[index];
  }

  private AutomaticRecord reading(int index) {
    if (readings[index] == null) readings[index] = files.read(record(index));
    return readings[index];
  }

  private State readState(int index) {
    AutomaticRecord record = reading(index);
    if (record.isAbsent()) return State.ABSENT;
    if (record.isUnreadable()) return State.UNREADABLE;
    if (record.path().toAbsolutePath().normalize().equals(damagedByIntent)) return State.DAMAGED;
    // One that is listed may have been saved again after its deletion.
    if (!undecided && index != intended && !isUnkept(metadata, index)
        && DeletedAutomaticRecord.isDeleted(metadata, index, record)) {
      return State.DELETED;
    }
    if (isAsWritten(index)) return State.GAME;
    String sgf = record.sgf();
    SGFParser.PreparedGame game = open(sgf, options);
    if (game == null) return State.DAMAGED;
    if (!hasBeginning(sgf)) return State.FRAGMENT;
    if (!game.holdsNoGame()) return State.GAME;
    // An empty board that opens in place of moves or text would hide that something is wrong.
    return saysNothing(sgf) ? State.EMPTY : State.DAMAGED;
  }

  private Path record(int index) {
    return directory.resolve("save").resolve("autoGame" + index + ".sgf");
  }

  /** Opening a file also accepts a fragment without its beginning. That must not replace a game. */
  public static boolean isWholeGame(String sgf, SGFParser.ParseOptions options) {
    return hasBeginning(sgf) && open(sgf, options) != null;
  }

  private static boolean hasBeginning(String sgf) {
    return SGF_BEGINNING.matcher(sgf).lookingAt();
  }

  /** Null when it does not open. */
  private static SGFParser.PreparedGame open(String sgf, SGFParser.ParseOptions options) {
    try {
      return SGFParser.prepareFileGame(SGFParser.prepareFileContent(sgf), options);
    } catch (RuntimeException invalidSgf) {
      return null;
    }
  }

  /**
   * Older versions also saved empty boards. The board that the record opens as decides, by the same
   * rule as the board on the screen.
   */
  public static boolean holdsNoGame(String sgf, SGFParser.ParseOptions options) {
    SGFParser.PreparedGame game = open(sgf, options);
    return game != null && game.holdsNoGame();
  }

  private static boolean saysNothing(String sgf) {
    // Reading stops at the last parenthesis, which is inside a text when the end is missing.
    return showsNothing(sgf.substring(sgf.lastIndexOf(')') + 1)) && SGFParser.prepareFileContent(sgf).events().stream()
        .allMatch(event -> event.name().isEmpty() || saysNothing(event.name(), event.legacyValue()));
  }

  /** Whether a property says nothing that somebody made. An engine comments on the start, too. */
  public static boolean saysNothing(String property, String value) {
    if (FORMAT_PROPERTIES.contains(property)) return true;
    // The application marks a placeholder with it. In the standard it dims points.
    if (property.equals("DD")) return "true".equals(value);
    if (!TEXT_PROPERTIES.contains(property)) return false;
    return value == null || showsNothing(value)
        || (property.equals("C") && showsNothing(SGFParser.splitWinrateComment(value).personalComment));
  }

  private static boolean showsNothing(String text) {
    return NOTHING_VISIBLE.matcher(text).matches();
  }

  /** Such a record could not be kept yet, for example because another program holds it. */
  public static boolean isUnkept(JSONObject metadata, int index) {
    return metadata.optBoolean(unkeptKey(index), false);
  }

  static void forgetUnkept(JSONObject metadata, int index) {
    metadata.remove(unkeptKey(index));
  }

  private Config.SavedBoardSave withUnkept(Config.SavedBoardSave manifest, Set<Integer> unkept) {
    JSONObject candidate = new JSONObject(metadata.toString());
    for (int index = 1; index <= 2; index++) {
      if (unkept.contains(index)) candidate.put(unkeptKey(index), true);
      else forgetUnkept(candidate, index);
    }
    return manifest.withSave(candidate);
  }

  private static String unkeptKey(int index) {
    return "save-auto-game-unkept-" + index;
  }
}
