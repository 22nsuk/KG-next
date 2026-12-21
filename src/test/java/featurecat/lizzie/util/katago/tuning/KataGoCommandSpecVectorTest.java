package featurecat.lizzie.util.katago.tuning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Checks how KG-next reads {@code -override-config} groups against KataGo's own reading.
 *
 * <p>Each vector is what ConfigParser::parseCommaSeparated of each bundled KataGo version reads
 * from one group, the keys and values or that it stops on the group, compiled from KataGo's source
 * by {@code scripts/generate_katago_override_vectors.py}. Regenerate the vectors with that script
 * instead of editing them.
 *
 * <p>KG-next reads a group as KataGo 1.19 does. A group 1.19 stops on is kept as written, and its
 * entries are what KataGo 1.18 reads, which the CPU, OpenCL and other bundled 1.18 engines run.
 */
class KataGoCommandSpecVectorTest {
  private static final String VECTORS = "katago-override-config-vectors.json";

  /** The KataGo version whose reading KG-next follows. */
  private static final String CURRENT = "1.19.0";

  /** The bundled KataGo version that reads a group CURRENT stops on. */
  private static final String OLDER = "1.18.2";

  /** What a launch forces and manages, as the engine slot does; a vector may set the same keys. */
  private static final Map<String, String> FORCED = Map.of("numSearchThreads", "4");

  private static final Map<String, String> MANAGED = Map.of("nnMaxBatchSize", "2");

  /**
   * A group and what each KataGo version reads from it: its overrides, or null when it stops on
   * the group.
   */
  record Vector(String name, String input, Map<String, String> current, Map<String, String> older) {
    /** Whether KataGo 1.19 reads the group, so that KG-next may rewrite it. */
    boolean readable() {
      return current != null;
    }

    /** What KG-next reads: KataGo 1.19's overrides, else 1.18's, else nothing. */
    Map<String, String> read() {
      return current != null ? current : older != null ? older : Map.of();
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
      JSONObject kataGo = vector.getJSONObject("kataGo");
      vectors.add(
          new Vector(
              vector.getString("name"),
              vector.getString("input"),
              overrides(kataGo.getJSONObject(CURRENT)),
              overrides(kataGo.getJSONObject(OLDER))));
    }
    return vectors;
  }

  @Test
  void vectorsComeFromTheBundledEngines() throws IOException {
    JSONObject assets;
    try (InputStream stream =
        KataGoCommandSpecVectorTest.class.getResourceAsStream("/katago-assets.json")) {
      assertNotNull(stream, "katago-assets.json");
      assets = new JSONObject(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
    }
    // Every commit each version is pinned to: the vectors hold one parser per version, so two
    // engines of one version on different commits must fail here, whichever is read last.
    Map<String, Set<String>> commits = new TreeMap<>();
    commits
        .computeIfAbsent(assets.getString("katagoVersion"), version -> new TreeSet<>())
        .add(assets.getString("katagoSourceCommit"));
    JSONObject entries = assets.getJSONObject("assets");
    for (String name : entries.keySet()) {
      JSONObject asset = entries.getJSONObject(name);
      if (asset.has("katagoSourceCommit")) {
        commits
            .computeIfAbsent(
                asset.optString("katagoVersion", assets.getString("katagoVersion")),
                version -> new TreeSet<>())
            .add(asset.getString("katagoSourceCommit"));
      }
    }
    Map<String, String> pinned = new TreeMap<>();
    for (Map.Entry<String, Set<String>> version : commits.entrySet()) {
      assertEquals(
          1,
          version.getValue().size(),
          "KataGo " + version.getKey() + " is pinned to " + version.getValue());
      pinned.put(version.getKey(), version.getValue().iterator().next());
    }
    Map<String, String> generated = new TreeMap<>();
    JSONArray parsers = document().getJSONArray("kataGoParsers");
    for (int index = 0; index < parsers.length(); index++) {
      JSONObject parser = parsers.getJSONObject(index);
      assertNull(
          generated.put(parser.getString("version"), parser.getString("commit")),
          "two parsers for KataGo " + parser.getString("version"));
    }

    assertEquals(
        pinned,
        generated,
        "an engine pin moved: regenerate the vectors with"
            + " scripts/generate_katago_override_vectors.py");
    assertEquals(Map.of(CURRENT, pinned.get(CURRENT), OLDER, pinned.get(OLDER)), pinned);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void readsEachGroupAsKataGoDoes(Vector vector) {
    KataGoCommandSpec spec = parse(vector.input());

    assertEquals(vector.readable(), spec.readable(), "read as KataGo 1.19 reads");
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

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void anInheritedGroupIsReadAsBefore(Vector vector) {
    List<String> command =
        KataGoCommandSpec.parse(List.of("katago", "benchmark"), false)
            .withInheritedOverrides(parse(vector.input()), key -> !FORCED.containsKey(key));
    KataGoCommandSpec reread = KataGoCommandSpec.parse(command, false);

    Map<String, String> inherited = new LinkedHashMap<>(vector.read());
    inherited.keySet().removeAll(FORCED.keySet());
    assertEquals(inherited, reread.effectiveOverrides(), "inherited as " + command);
  }

  private static void assertRereadAs(
      Vector vector, Map<String, String> expected, List<String> command) {
    KataGoCommandSpec reread = KataGoCommandSpec.parse(command, false);
    String rewritten = "rewritten as " + reread.overrideArguments();

    assertEquals(expected, reread.effectiveOverrides(), rewritten);
    assertEquals(vector.readable(), reread.readable(), rewritten);
    if (!vector.readable()) {
      // KataGo 1.19 still stops on, and reports, the group as it was written, and 1.18 still
      // reads it as before, with KG-next's keys in groups of their own.
      assertTrue(reread.overrideArguments().contains(vector.input()), rewritten);
    }
  }

  private static Map<String, String> overrides(JSONObject reading) {
    JSONObject read = reading.optJSONObject("overrides");
    if (read == null) {
      return null;
    }
    Map<String, String> overrides = new LinkedHashMap<>();
    for (String key : read.keySet()) {
      overrides.put(key, read.getString(key));
    }
    return overrides;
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
