package featurecat.lizzie.util;

import java.nio.file.Path;
import org.json.JSONObject;

/**
 * Deleting an automatic record from the saved-game list leaves its file. The index alone cannot tell
 * whether that file is still the deleted one: a save may have replaced it without reaching the
 * manifest, and older versions wrote no more than the index. So the deletion names the content.
 */
public final class DeletedAutomaticRecord {
  private static final int DELETED = -2;

  private DeletedAutomaticRecord() {}

  /** Called on the shared save worker. A record that cannot be read now stays protected. */
  public static void mark(JSONObject metadata, int index, Path record) {
    metadata.put(indexKey(index), DELETED);
    metadata.remove(contentKey(index));
    // Without the content nobody can tell later what was deleted.
    String content = AutomaticRecord.read(record).content();
    if (content == null) return;
    metadata.put(contentKey(index), content);
    AutomaticRecords.forgetUnkept(metadata, index);
  }

  /** Whether the record certainly held what the user deleted. When in doubt it did not. */
  public static boolean isDeleted(JSONObject metadata, int index, AutomaticRecord record) {
    if (metadata.optInt(indexKey(index), 0) != DELETED) return false;
    String content = metadata.optString(contentKey(index), "");
    return !content.isEmpty() && content.equals(record.content());
  }

  private static String indexKey(int index) {
    return "save-auto-game-index" + index;
  }

  private static String contentKey(int index) {
    return "save-auto-game-deleted-sha256-" + index;
  }
}
