package featurecat.lizzie.util.katago;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.KataGoRuntimeHelper.LaunchPurpose;
import featurecat.lizzie.util.katago.tuning.KataGoCommandSpec;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Launch-time CUDA kernel switches for bundled KataGo CUDA engines.
 *
 * <p>Two switches exist. One turns KataGo's CUTLASS fused FFN kernel off; KG-next never forces it
 * on, since {@code cudaUseFusedFFN=true} stops engines without CUTLASS and GPUs below compute
 * capability 8.0 from starting. The other is the experimental INT8 opt-in: KG-next adds {@code
 * cudaUseInt8=true} only after {@link KataGoRuntimeHelper#resolveCudaKernelChoice} has checked the
 * platform, driver, GPUs and a probe of the engine and model (see {@link CudaInt8Support}). With
 * the default settings this class adds nothing, so launch commands stay byte-for-byte unchanged.
 */
public final class CudaKernelOptions {
  /** {@code config.txt} {@code ui} key; {@code true} means the fused FFN kernel is turned off. */
  public static final String FUSED_FFN_DISABLED_KEY = "katago-cuda-fused-ffn-disabled";

  /** {@code config.txt} {@code ui} key; {@code true} asks for the experimental INT8 kernels. */
  public static final String INT8_EXPERIMENTAL_KEY = "katago-cuda-int8-experimental";

  /**
   * {@code config.txt} {@code ui} key: {@link #INT8_GRAPHS_ENGINE_DEFAULT} or {@link
   * #INT8_GRAPHS_OFF}. Read only while INT8 is active.
   */
  public static final String INT8_GRAPHS_KEY = "katago-cuda-int8-graphs";

  public static final String INT8_GRAPHS_ENGINE_DEFAULT = "engine-default";
  public static final String INT8_GRAPHS_OFF = "off";

  static final String FUSED_FFN_OVERRIDE = "cudaUseFusedFFN";
  static final String INT8_OVERRIDE = "cudaUseInt8";
  static final String GRAPHS_OVERRIDE = "cudaUseCudaGraphs";

  /** The values KataGo's {@code enabled_t} parser reads as off, after trimming and lower case. */
  private static final Set<String> OFF_SPELLINGS = Set.of("0", "f", "false", "disabled", "n", "no");

  private static final String SIGNATURE_PREFIX = "|cudaOptions=";

  private CudaKernelOptions() {}

  /**
   * Whether a launch gets the INT8 kernels, and why not when it does not.
   *
   * <p>Only {@link #ACTIVE} adds {@code cudaUseInt8=true}. {@link #UNRESOLVED} is what {@link
   * Choice#current()} starts with: a launch path that skips the resolution step runs without INT8.
   * {@link #CACHED} is for checks that are not tied to a launch (saved-result status lines): it
   * reads the stored probe result, the disable marker and the GPU facts this process already
   * detected, and never starts a probe.
   */
  public enum Int8Decision {
    UNRESOLVED,
    CACHED,
    ACTIVE,
    /** The opt-in is off. */
    OFF_NOT_REQUESTED,
    /** Not a bundled CUDA engine, or a launch purpose INT8 does not apply to (AI Coach). */
    OFF_NOT_APPLICABLE,
    /** The engine command sets {@code cudaUseInt8} itself; that value wins. */
    OFF_USER_VALUE,
    /** A check without a launch found no stored probe result or GPU facts yet. */
    OFF_UNCHECKED,
    OFF_PLATFORM,
    OFF_DRIVER,
    OFF_DRIVER_UNKNOWN,
    OFF_GPU,
    OFF_GPU_UNKNOWN,
    OFF_ENGINE,
    OFF_MODEL,
    OFF_NO_GRAPHS,
    OFF_GRAPHS_MISMATCH,
    OFF_UNCONFIRMED,
    OFF_FAILED
  }

  /**
   * The kernel switches as one launch or measurement sees them.
   *
   * <p>Capture it once with {@link #current()} when a launch or measurement starts, resolve the
   * INT8 part once after the CUDA runtime check, and give the same value to every part of it: its
   * command, its CUDA compatibility probe, the saved results it checks and what it records.
   * Keeping the engine default is a choice too, so a change in KataGo Auto Setup halfway through
   * cannot leave those parts disagreeing.
   */
  public record Choice(
      boolean fusedFfnDisabled, boolean int8Requested, boolean int8GraphsOff, Int8Decision int8) {
    public Choice {
      int8 = int8 == null ? Int8Decision.UNRESOLVED : int8;
    }

    /** Only the fused FFN switch, with the INT8 opt-in off. */
    public Choice(boolean fusedFfnDisabled) {
      this(fusedFfnDisabled, false, false, Int8Decision.UNRESOLVED);
    }

    /** Reads the saved switches now; the INT8 part is not resolved yet. */
    public static Choice current() {
      Config config = Lizzie.config;
      return config == null
          ? new Choice(false)
          : new Choice(
              config.katagoCudaFusedFfnDisabled,
              config.katagoCudaInt8Experimental,
              config.katagoCudaInt8GraphsOff,
              Int8Decision.UNRESOLVED);
    }

    /**
     * Reads the saved switches now for a check that is not tied to a launch. Its INT8 part is
     * decided from stored results only (see {@link Int8Decision#CACHED}); it never runs a probe or
     * a GPU query, so it is safe on the event thread.
     */
    public static Choice currentCached() {
      return current().withInt8(Int8Decision.CACHED);
    }

    /**
     * Returns this choice with its INT8 part decided. Only {@link
     * KataGoRuntimeHelper#resolveCudaKernelChoice} and {@link #currentCached()} call this.
     */
    public Choice withInt8(Int8Decision decision) {
      return new Choice(fusedFfnDisabled, int8Requested, int8GraphsOff, decision);
    }

    /**
     * Returns the overrides KG-next adds when launching {@code executable} with {@code command}
     * for {@code purpose}.
     *
     * <p>Empty when the switches are at their defaults, when the executable is not a bundled CUDA
     * build (TensorRT, OpenCL, Metal and user-supplied engines are left alone), or when the command
     * already sets a key itself: a value the user typed into the engine command always wins. INT8
     * goes in only when its decision is {@link Int8Decision#ACTIVE}, and the CUDA graphs key only
     * together with INT8.
     */
    public Map<String, String> launchOverrides(
        Path executable, List<String> command, LaunchPurpose purpose) {
      if (!appliesTo(executable)) {
        return Map.of();
      }
      TreeMap<String, String> overrides = new TreeMap<>();
      if (fusedFfnDisabled && typedValue(command, FUSED_FFN_OVERRIDE).isEmpty()) {
        overrides.put(FUSED_FFN_OVERRIDE, "false");
      }
      if (injectsInt8(executable, command, purpose)) {
        overrides.put(INT8_OVERRIDE, "true");
        if (int8GraphsOff && typedValue(command, GRAPHS_OVERRIDE).isEmpty()) {
          overrides.put(GRAPHS_OVERRIDE, "false");
        }
      }
      return overrides.isEmpty() ? Map.of() : Collections.unmodifiableMap(overrides);
    }

    /** Returns whether a launch of {@code command} for {@code purpose} gets KG-next's INT8 key. */
    public boolean injectsInt8(Path executable, List<String> command, LaunchPurpose purpose) {
      if (!int8Requested
          || !isInt8Purpose(purpose)
          || !appliesTo(executable)
          || typedValue(command, INT8_OVERRIDE).isPresent()) {
        return false;
      }
      Int8Decision decision =
          int8 == Int8Decision.CACHED
              ? KataGoRuntimeHelper.cachedCudaInt8Decision(executable, command, this, purpose)
              : int8;
      return decision == Int8Decision.ACTIVE;
    }

    /**
     * Returns {@code command} with {@link #launchOverrides} added; the input is not changed.
     *
     * <p>Every existing argument keeps its place, and every {@code -override-config} group keeps
     * its boundary. KataGo applies the groups in turn and resolves its rules keys per group
     * ({@code rules} against {@code koRule} and the like), so merging groups can leave both and
     * stop an engine that starts today. The keys go at the end of the first group, sorted by name,
     * as KG-next adds its other launch keys, or into a new group when there is none.
     */
    public List<String> withLaunchOverrides(
        List<String> command, Path executable, LaunchPurpose purpose) {
      if (command == null || isMalformed(command)) {
        // A dangling -override-config is reported by KataGo itself; do not mask it here.
        return command;
      }
      Map<String, String> overrides = launchOverrides(executable, command, purpose);
      if (overrides.isEmpty()) {
        return command;
      }
      List<String> launch = new ArrayList<>(command);
      String added = joined(overrides);
      for (int i = 0; i + 1 < launch.size(); i++) {
        if (isOverrideOption(launch.get(i))) {
          String group = launch.get(i + 1);
          launch.set(i + 1, group.trim().isEmpty() ? added : group + "," + added);
          return launch;
        }
      }
      launch.add("-override-config");
      launch.add(added);
      return launch;
    }

    /**
     * Returns the network keys (see {@link #isNetworkKey}) a launch of {@code command} ends up
     * with: every one typed into the command, the last group winning, and the fused FFN key this
     * choice adds when the command does not set it. A CUDA compatibility probe runs with these and
     * its result is bound to them, so it tests the precision, device and kernels the engine will
     * use. {@code cudaUseInt8} is never here: the INT8 probe checks it separately, so a driver
     * check never fails because of INT8.
     */
    public Map<String, String> effectiveOverrides(Path executable, List<String> command) {
      if (!appliesTo(executable)) {
        return Map.of();
      }
      TreeMap<String, String> keys = new TreeMap<>(typedNetworkKeys(command));
      keys.remove(INT8_OVERRIDE);
      if (fusedFfnDisabled) {
        keys.putIfAbsent(FUSED_FFN_OVERRIDE, "false");
      }
      return Collections.unmodifiableMap(keys);
    }

    /**
     * Returns the keys an INT8 probe for {@code command} runs with besides {@code
     * cudaUseInt8=true}: those of {@link #effectiveOverrides}, and {@code cudaUseCudaGraphs=false}
     * when the graphs setting is off and the command does not set graphs itself. The probe result
     * is bound to these.
     */
    public Map<String, String> int8ProbeKernelKeys(Path executable, List<String> command) {
      TreeMap<String, String> keys = new TreeMap<>(effectiveOverrides(executable, command));
      if (int8GraphsOff) {
        keys.putIfAbsent(GRAPHS_OVERRIDE, "false");
      }
      return Collections.unmodifiableMap(keys);
    }

    /**
     * Returns whether an INT8 launch of {@code command} should run with CUDA graphs. A value typed
     * into the command decides, read the way KataGo reads it (the last group wins; {@code 0},
     * {@code f}, {@code false}, {@code disabled}, {@code n}, {@code no} are off). Without one, the
     * graphs setting decides. KG-next cannot see a value set in the {@code .cfg} file.
     */
    public boolean int8ExpectsGraphs(List<String> command) {
      Optional<String> typed = typedValue(command, GRAPHS_OVERRIDE);
      if (typed.isPresent()) {
        return !isOffSpelling(typed.get());
      }
      return !int8GraphsOff;
    }

    /** Returns whether the CUDA graphs value comes from the engine command. */
    public boolean graphsTypedInCommand(List<String> command) {
      return typedValue(command, GRAPHS_OVERRIDE).isPresent();
    }

    /** Returns whether the engine command sets {@code cudaUseInt8} itself. */
    public boolean int8TypedInCommand(List<String> command) {
      return typedValue(command, INT8_OVERRIDE).isPresent();
    }
  }

  /**
   * Returns the suffix that binds a CUDA compatibility probe result to the network keys it ran with
   * ({@link Choice#effectiveOverrides}), or an empty string when there are none, so probe markers
   * saved before these switches existed stay valid.
   */
  public static String probeSignatureSuffix(Map<String, String> kernelOverrides) {
    return kernelOverrides == null || kernelOverrides.isEmpty()
        ? ""
        : SIGNATURE_PREFIX + joined(kernelOverrides);
  }

  /** Returns whether the kernel switches can apply to {@code executable}. */
  public static boolean appliesTo(Path executable) {
    if (executable == null || !Config.isBundledKataGoExecutable(executable)) {
      return false;
    }
    String backend = KataGoRuntimeHelper.resolveNvidiaBackend(executable);
    if (backend == null) {
      return false;
    }
    String normalized = backend.toLowerCase(Locale.ROOT);
    return !normalized.equals("nvidia-tensorrt") && !normalized.equals("nvidia50-trt");
  }

  /**
   * Returns whether KataGo reads {@code key} to decide how the network runs: its precision, input
   * layout, device and kernels. These are the keys with the CUDA backend prefix {@code cuda},
   * which the backend reads itself (cudaandrocmbackend.inc), and the evaluator keys {@code
   * useFP16}, {@code inputsUseNHWC}, {@code deviceToUse} and {@code gpuToUse} in every per-model
   * and per-thread form KataGo looks up (setup.cpp). INT8 runs only in FP16, so {@code
   * useFP16=false} alone turns it off. Search, thread and batch keys are not among them, and
   * neither are the board-size buffer keys: those limit what a probe's benchmark can play rather
   * than which kernels run. The prefixes match with KataGo's letter case; a misspelled key that
   * still starts with one goes to the probe as typed, and KataGo ignores it there as in the launch.
   */
  static boolean isNetworkKey(String key) {
    return key != null
        && (key.startsWith("cuda")
            || key.startsWith("useFP16")
            || key.startsWith("inputsUseNHWC")
            || key.startsWith("deviceToUse")
            || key.startsWith("gpuToUse"));
  }

  /** The network keys typed into {@code command}, the last group winning as in KataGo. */
  private static Map<String, String> typedNetworkKeys(List<String> command) {
    if (command == null || command.isEmpty()) {
      return Map.of();
    }
    TreeMap<String, String> keys = new TreeMap<>();
    try {
      KataGoCommandSpec.parse(command)
          .effectiveOverrides()
          .forEach(
              (key, value) -> {
                if (isNetworkKey(key)) keys.put(key, value);
              });
    } catch (IllegalArgumentException malformed) {
      // As in typedValue: a command that cannot be read types no key.
      return Map.of();
    }
    return keys;
  }

  /** Returns whether INT8 can apply to a launch for {@code purpose}; AI Coach is left out. */
  public static boolean isInt8Purpose(LaunchPurpose purpose) {
    return purpose == LaunchPurpose.MAIN_GTP
        || purpose == LaunchPurpose.ANALYSIS
        || purpose == LaunchPurpose.BENCHMARK;
  }

  /** Saves the fused FFN switch; the next engine start uses it. */
  public static void setFusedFfnDisabled(boolean disabled) throws IOException {
    Config config = Lizzie.config;
    if (config == null || config.uiConfig == null) {
      return;
    }
    synchronized (config) {
      config.updateConfigSections((ui, leelaz) -> ui.put(FUSED_FFN_DISABLED_KEY, disabled));
      config.katagoCudaFusedFfnDisabled = disabled;
    }
  }

  /** Saves the INT8 opt-in; the next engine start uses it. */
  public static void setInt8Experimental(boolean requested) throws IOException {
    Config config = Lizzie.config;
    if (config == null || config.uiConfig == null) {
      return;
    }
    synchronized (config) {
      config.updateConfigSections((ui, leelaz) -> ui.put(INT8_EXPERIMENTAL_KEY, requested));
      config.katagoCudaInt8Experimental = requested;
    }
  }

  /** Saves the graphs setting used with INT8; the next engine start uses it. */
  public static void setInt8GraphsOff(boolean graphsOff) throws IOException {
    Config config = Lizzie.config;
    if (config == null || config.uiConfig == null) {
      return;
    }
    synchronized (config) {
      config.updateConfigSections(
          (ui, leelaz) ->
              ui.put(INT8_GRAPHS_KEY, graphsOff ? INT8_GRAPHS_OFF : INT8_GRAPHS_ENGINE_DEFAULT));
      config.katagoCudaInt8GraphsOff = graphsOff;
    }
  }

  static boolean isOffSpelling(String value) {
    return value != null && OFF_SPELLINGS.contains(value.trim().toLowerCase(Locale.ROOT));
  }

  private static String joined(Map<String, String> overrides) {
    List<String> keys = new ArrayList<>(overrides.keySet());
    keys.sort(null);
    StringBuilder joined = new StringBuilder();
    for (String key : keys) {
      if (joined.length() > 0) {
        joined.append(',');
      }
      joined.append(key).append('=').append(overrides.get(key));
    }
    return joined.toString();
  }

  private static boolean isOverrideOption(String token) {
    return "-override-config".equals(token) || "--override-config".equals(token);
  }

  private static boolean isMalformed(List<String> command) {
    try {
      KataGoCommandSpec.parse(command);
      return false;
    } catch (IllegalArgumentException malformed) {
      return true;
    }
  }

  /**
   * Returns the {@code key} value typed into {@code command}, the last group winning as in
   * KataGo. KataGo matches config keys exactly (ConfigParser keeps them in a std::map), so a key
   * spelled with other letter case is an unused key to the engine and is not the user's value here
   * either.
   */
  private static Optional<String> typedValue(List<String> command, String key) {
    if (command == null || command.isEmpty()) {
      return Optional.empty();
    }
    try {
      return KataGoCommandSpec.parse(command).overrideValue(key);
    } catch (IllegalArgumentException malformed) {
      return Optional.empty();
    }
  }
}
