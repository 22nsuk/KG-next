package featurecat.lizzie.util.katago.tuning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Checks how KG-next reads {@code -override-config} groups against KataGo's own reading.
 *
 * <p>Each vector is what ConfigParser::parseCommaSeparated of the bundled engine reads from one
 * group, the keys and values or that it stops on the group, compiled from KataGo's source by
 * {@code scripts/generate_katago_override_vectors.py}. Regenerate the vectors with that script
 * instead of editing them.
 */
class KataGoCommandSpecVectorTest {
  private static final String VECTORS = "katago-override-config-vectors.json";

  /** What a launch forces and manages, as the engine slot does; a vector may set the same keys. */
  private static final Map<String, String> FORCED = Map.of("numSearchThreads", "4");

  private static final Map<String, String> MANAGED = Map.of("nnMaxBatchSize", "2");

  /** A group and what KataGo reads from it: its overrides, or null when KataGo stops on it. */
  record Vector(String name, String input, Map<String, String> overrides) {
    boolean refused() {
      return overrides == null;
    }

    /** What KG-next reads: KataGo's overrides, and nothing from a group KataGo refuses. */
    Map<String, String> read() {
      return refused() ? Map.of() : overrides;
    }

    @Override
    public String toString() {
      return name;
    }
  }

  static List<Vector> vectors() throws IOException {
    List<Vector> vectors = new ArrayList<>();
    JSONArray array = document().getJSONArray("vectors");
    for (int index = 0; index < array.length(); index++) {
      JSONObject vector = array.getJSONObject(index);
      JSONObject read = vector.optJSONObject("overrides");
      Map<String, String> overrides = null;
      if (read != null) {
        overrides = new LinkedHashMap<>();
        for (String key : read.keySet()) {
          overrides.put(key, read.getString(key));
        }
      }
      vectors.add(new Vector(vector.getString("name"), vector.getString("input"), overrides));
    }
    return vectors;
  }

  @Test
  void vectorsComeFromTheBundledCudaEngine() throws IOException {
    String pinned;
    try (InputStream assets =
        KataGoCommandSpecVectorTest.class.getResourceAsStream("/katago-assets.json")) {
      assertNotNull(assets, "katago-assets.json");
      pinned =
          new JSONObject(new String(assets.readAllBytes(), StandardCharsets.UTF_8))
              .getJSONObject("assets")
              .getJSONObject("windows-nvidia")
              .getString("katagoSourceCommit");
    }
    assertEquals(
        pinned,
        document().getString("kataGoCommit"),
        "the engine pin moved: regenerate the vectors with"
            + " scripts/generate_katago_override_vectors.py");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void readsEachGroupAsKataGoDoes(Vector vector) {
    KataGoCommandSpec spec = parse(vector.input());

    assertEquals(!vector.refused(), spec.readable(), "read only what KataGo reads");
    assertEquals(vector.read(), spec.effectiveOverrides());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void aRewrittenGroupIsReadAsBefore(Vector vector) {
    KataGoCommandSpec spec = parse(vector.input());

    Map<String, String> forced = new LinkedHashMap<>(vector.read());
    forced.putAll(FORCED);
    assertRereadAs(vector, forced, spec.withForcedOverrides(FORCED));
    Map<String, String> managed = new LinkedHashMap<>(MANAGED);
    managed.putAll(vector.read());
    assertRereadAs(vector, managed, spec.withManagedOverrides(MANAGED));
  }

  private static void assertRereadAs(
      Vector vector, Map<String, String> expected, List<String> command) {
    KataGoCommandSpec reread = KataGoCommandSpec.parse(command, false);
    String rewritten = "rewritten as " + reread.overrideArguments();

    assertEquals(expected, reread.effectiveOverrides(), rewritten);
    assertEquals(!vector.refused(), reread.readable(), rewritten);
    if (vector.refused()) {
      // The engine still stops on, and reports, the group as it was written.
      assertTrue(reread.overrideArguments().contains(vector.input()), rewritten);
    }
  }

  private static KataGoCommandSpec parse(String group) {
    return KataGoCommandSpec.parse(List.of("katago", "gtp", "-override-config", group), false);
  }

  private static JSONObject document() throws IOException {
    try (InputStream vectors = KataGoCommandSpecVectorTest.class.getResourceAsStream(VECTORS)) {
      assertNotNull(vectors, VECTORS);
      return new JSONObject(new String(vectors.readAllBytes(), StandardCharsets.UTF_8));
    }
  }
}
