package featurecat.lizzie.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeletedAutomaticRecordTest {
  @TempDir Path directory;

  @Test
  void onlyTheContentThatWasDeletedCountsAsDeleted() throws Exception {
    Path record = Files.writeString(directory.resolve("autoGame1.sgf"), "(;C[deleted])");
    JSONObject metadata = new JSONObject().put("save-auto-game-index1", 1);
    assertFalse(DeletedAutomaticRecord.isDeleted(metadata, 1, AutomaticRecord.read(record)));

    DeletedAutomaticRecord.mark(metadata, 1, record);

    assertEquals(-2, metadata.getInt("save-auto-game-index1"), "older versions read this");
    assertTrue(DeletedAutomaticRecord.isDeleted(metadata, 1, AutomaticRecord.read(record)));
    assertFalse(DeletedAutomaticRecord.isDeleted(metadata, 2, AutomaticRecord.read(record)));
    Files.writeString(record, "(;C[newer])");
    assertFalse(DeletedAutomaticRecord.isDeleted(metadata, 1, AutomaticRecord.read(record)));
    Files.delete(record);
    assertFalse(DeletedAutomaticRecord.isDeleted(metadata, 1, AutomaticRecord.read(record)));
  }

  @Test
  void aRecordThatCannotBeReadStaysProtected() throws Exception {
    Path record = Files.writeString(directory.resolve("autoGame1.sgf"), "(;C[first])");
    JSONObject metadata = new JSONObject();
    DeletedAutomaticRecord.mark(metadata, 1, record);
    Files.delete(record);
    Files.createDirectory(record);
    DeletedAutomaticRecord.mark(metadata, 1, record);
    Files.delete(record);
    Files.writeString(record, "(;C[first])");
    assertFalse(DeletedAutomaticRecord.isDeleted(metadata, 1, AutomaticRecord.read(record)));
  }
}
