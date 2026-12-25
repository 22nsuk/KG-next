package featurecat.lizzie.util;

import featurecat.lizzie.Config;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.SgfDocument;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.json.JSONObject;
import org.slf4j.LoggerFactory;

/**
 * Decides which automatic records must be kept before one is replaced, and keeps them. Every way of
 * replacing one asks here: the final save, the periodic save and the promotion at startup. Used on
 * the shared save worker.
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
          "LZ", "LZ2", "LZOP", "LZOP2");
  private static final Set<String> NAMES_AND_RESULT = Set.of("PB", "PW", "RE");

  private final Path directory;
  private final JSONObject metadata;
  private final SGFParser.ParseOptions options;
  private final Keeper keeper;
  private int intended;
  private boolean undecided;
  private Path damagedByIntent;
  private boolean intentUnreadable;
  private final State[] states = new State[3];

  /** Keeps a record under another name. False when it must not be replaced yet. */
  public interface Keeper {
    boolean keep(Path record, boolean damaged);
  }

  public AutomaticRecords(
      Path directory, JSONObject metadata, SGFParser.ParseOptions options, Keeper keeper) {
    this.directory = directory;
    this.metadata = metadata;
    this.options = options;
    this.keeper = keeper;
    try {
      AutomaticSaveIntent intent = AutomaticSaveIntent.read(directory);
      if (intent != null && intent.readMatchingSgf() != null) intended = intent.index();
    } catch (DamagedRecordException damaged) {
      undecided = true;
      damagedByIntent = damaged.record();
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
   * @param opened the content of the record that was opened, or null
   * @param forNewGame whether a new game is waiting. Only then is a record moved that cannot be read
   * @param recovered whether the recovery succeeded. Otherwise a manifest that cannot be written must
   *     stop the save before it touches a record
   * @return the manifest to publish, or null when it did not change
   */
  public Config.SavedBoardSave keep(
      Config.SavedBoardSave manifest, boolean lastUnopened, String opened, boolean forNewGame,
      boolean recovered) throws IOException {
    Set<Integer> worth = worthKeeping(lastUnopened, opened, forNewGame);
    if (!forNewGame
        && (intentUnreadable || worth.stream().anyMatch(i -> state(i) == State.UNREADABLE))) {
      throw new IOException("An automatic record cannot be read now: " + directory);
    }
    boolean listed = isUnkept(metadata, 1) || isUnkept(metadata, 2);
    Config.SavedBoardSave kept = null;
    if (!worth.isEmpty() || listed || !recovered) {
      // Listed first: when this stops halfway, the next start still knows what to keep.
      withUnkept(manifest, worth).write();
      worth.removeIf(index -> keeper.keep(record(index), makesWay(index, forNewGame)));
      kept = withUnkept(manifest, worth);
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
    return kept;
  }

  /**
   * While the last game is whole, replacing it or an older one is ordinary, unless the user still
   * waits for it. When it is damaged, unreadable or unknown, any record may be the last good one.
   */
  private Set<Integer> worthKeeping(boolean lastUnopened, String opened, boolean forNewGame) {
    int newest =
        intended != 0 ? intended : metadata.optInt("save-auto-game-index2", -1) == -5 ? 2 : 1;
    State newestState = state(newest);
    int last =
        newestState == State.ABSENT || newestState == State.EMPTY ? 3 - newest : newest;
    boolean settled = !undecided && !IN_DOUBT.contains(state(last));
    Set<Integer> worth = new TreeSet<>();
    for (int index = 1; index <= 2; index++) {
      boolean unkept = isUnkept(metadata, index);
      if (!unkept && settled && !(lastUnopened && index == last)) continue;
      // Without a new game only the damaged one makes way. The other one is opened next.
      if (!unkept && !undecided && !forNewGame && index != last) continue;
      State state = state(index);
      if (state == State.ABSENT || state == State.DELETED || state == State.EMPTY) continue;
      // It opens by itself, and nothing is about to replace it.
      if (!unkept && !undecided && !forNewGame && state == State.FRAGMENT) continue;
      boolean seen = state == State.GAME && opened != null && opened.equals(content(record(index)));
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

  private State state(int index) {
    if (states[index] == null) states[index] = readState(index);
    return states[index];
  }

  private State readState(int index) {
    Path record = record(index);
    if (Files.notExists(record, LinkOption.NOFOLLOW_LINKS)) return State.ABSENT;
    String sgf;
    try {
      sgf = SgfFileReader.read(record);
    } catch (IOException unreadable) {
      return State.UNREADABLE;
    }
    if (record.toAbsolutePath().normalize().equals(damagedByIntent)) return State.DAMAGED;
    // One that is listed may have been saved again after its deletion.
    if (!undecided && index != intended && !isUnkept(metadata, index)
        && DeletedAutomaticRecord.isDeleted(metadata, index, record)) {
      return State.DELETED;
    }
    if (!opens(sgf, options)) return State.DAMAGED;
    if (!isWholeGame(sgf, options)) return State.FRAGMENT;
    return holdsNoGame(sgf) ? State.EMPTY : State.GAME;
  }

  private Path record(int index) {
    return directory.resolve("save").resolve("autoGame" + index + ".sgf");
  }

  /** Identifies what a record holds now; null when it cannot be read. */
  public static String content(Path record) {
    try {
      return AutomaticSaveIntent.digest(Files.readAllBytes(record));
    } catch (IOException unreadable) {
      return null;
    }
  }

  /** Opening a file also accepts a fragment without its beginning. That must not replace a game. */
  public static boolean isWholeGame(String sgf, SGFParser.ParseOptions options) {
    return SGF_BEGINNING.matcher(sgf).lookingAt() && opens(sgf, options);
  }

  private static boolean opens(String sgf, SGFParser.ParseOptions options) {
    try {
      return SGFParser.prepareFileGame(SGFParser.prepareFileContent(sgf), options) != null;
    } catch (RuntimeException invalidSgf) {
      return false;
    }
  }

  /** Older versions also saved empty boards. */
  public static boolean holdsNoGame(String sgf) {
    SgfDocument document = SGFParser.prepareFileContent(sgf);
    return document != null
        && document.events().stream()
            .allMatch(event -> event.name().isEmpty() || isFormat(event.name(), event.rawValue()));
  }

  /** Whether a property says nothing that somebody made. */
  public static boolean isFormat(String property, String value) {
    return FORMAT_PROPERTIES.contains(property)
        || (NAMES_AND_RESULT.contains(property) && value.isBlank());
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
