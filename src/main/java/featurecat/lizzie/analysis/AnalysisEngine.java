package featurecat.lizzie.analysis;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.AnalysisRequestBuilder.RequestRules;
import featurecat.lizzie.analysis.remote.EngineTransport;
import featurecat.lizzie.analysis.remote.RemoteComputeConfig;
import featurecat.lizzie.gui.AnalysisSettings;
import featurecat.lizzie.gui.EngineFailedMessage;
import featurecat.lizzie.gui.EngineFailedMessage.DiagnosticActionResult;
import featurecat.lizzie.gui.RemoteEngineData;
import featurecat.lizzie.gui.WaitForAnalysis;
import featurecat.lizzie.logging.EngineBootstrapFacts;
import featurecat.lizzie.logging.EngineObservation;
import featurecat.lizzie.logging.LogCategories;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.Movelist;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.util.AnalysisEngineCommandHelper;
import featurecat.lizzie.util.CommandLaunchHelper;
import featurecat.lizzie.util.EngineThreadPolicy;
import featurecat.lizzie.util.KataGoAutoSetupHelper;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.KataGoRuntimeHelper.TensorRtRepairContext;
import featurecat.lizzie.util.KataGoRuntimeHelper.TensorRtRuntimeException;
import featurecat.lizzie.util.OsPlatform;
import featurecat.lizzie.util.Utils;
import featurecat.lizzie.util.katago.CudaInt8Support;
import featurecat.lizzie.util.katago.CudaKernelOptions;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.Stack;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AnalysisEngine {
  private static final Logger LOG = LoggerFactory.getLogger(LogCategories.ENGINE);

  public enum Workload {
    STANDARD,
    WHOLE_GAME
  }

  enum SharedGtpOrder {
    OVERVIEW_FIRST,
    MAINLINE
  }

  @FunctionalInterface
  public interface ProgressListener {
    void onProgress(int completed, int total);
  }

  private static final int LOCAL_JSON_GROUP_LIMIT = 8;
  /**
   * A reuse chain runs on one engine worker, so a stage keeps at least this many chains. The
   * managed whole-game profile starts at most this many analysis threads.
   */
  private static final int LOCAL_JSON_REUSE_MIN_CHAINS = 8;
  private static final int REMOTE_GTP_SILENT_INTERVAL_CENTISEC = 1;
  private static final int REMOTE_GTP_SILENT_MAX_VISITS = 16;
  private static final int REMOTE_GTP_OVERVIEW_STRIDE = 8;
  private static final int REMOTE_GTP_OVERVIEW_THRESHOLD = 24;
  private static final int REMOTE_GTP_STOP_COMMAND_ID_BASE = 810000000;
  private static final int REMOTE_GTP_ANALYZE_COMMAND_ID_BASE = 820000000;
  private static final int REMOTE_GTP_SETUP_COMMAND_ID_BASE = 830000000;
  private static final long REMOTE_GTP_STOP_ACK_TIMEOUT_MILLIS = 1200L;
  private static final long REMOTE_GTP_ANALYZE_STALL_TIMEOUT_MILLIS = 8000L;
  private static final long REMOTE_GTP_SETUP_ACK_TIMEOUT_MILLIS = 8000L;
  private static final String CURRENT_FOREGROUND_RULES = "__current_foreground_rules__";
  /** Gives White the turn after set_position; only a session that advertised it receives it. */
  private static final String REMOTE_GTP_WHITE_TO_MOVE = "kg-set-player-to-move W";
  private static final Set<ReaderResources> ACTIVE_READER_RESOURCES = new LinkedHashSet<>();
  private static final Set<Startup> STARTING_ENGINES = new LinkedHashSet<>();
  private static boolean resourcesShuttingDown;
  public Process process;
  public volatile boolean isNormalEnd = false;
  private final ResourceBundle resourceBundle = Lizzie.resourceBundle;
  // The local process this engine started with KG-next's INT8 key, and whether an INT8 failure of
  // that launch was recorded. The next start reads the marker and runs without INT8.
  private volatile Process cudaInt8InjectedProcess;
  private volatile String cudaInt8DisableSignature;
  private final AtomicBoolean cudaInt8FailureRecorded = new AtomicBoolean(false);

  private BufferedOutputStream outputStream;
  private transient EngineTransport remoteTransport;
  private volatile ReaderResources readerResources;

  private String engineCommand;
  private List<String> commands;
  private boolean isPreLoad;
  // private HashMap<Integer, List<MoveData>> resultMap = new HashMap<Integer, List<MoveData>>();
  private Map<Integer, RequestPosition> analyzeMap = new ConcurrentHashMap<>();
  // Only dedicated whole-game JSON has wire ids that differ from logical position ids.
  private volatile Map<Integer, LocalJsonTurns> localJsonTurns;
  // Belongs to one launch of the dedicated whole-game JSON worker; null means no tree reuse.
  private volatile TurnReuseProbe turnReuseProbe;
  private int globalID;
  private volatile int resultCount;
  private volatile int responseCount;
  // private int analyzeNumberCount;
  // private BoardHistoryNode startAnalyzeNode;
  public WaitForAnalysis waitFrame;
  private volatile EngineStartupDiagnostics.Attempt startupDiagnosticAttempt;
  private EngineStartupDiagnostics.Attempt presentedStartupDiagnosticAttempt;
  private EngineFailedMessage engineFailedMessage;

  public EngineStartupDiagnostics.Attempt startupDiagnosticAttempt() {
    return startupDiagnosticAttempt;
  }

  public boolean useJavaSSH = false;
  public String ip;
  public String port;
  public String userName;
  public String password;
  public boolean useKeyGen;
  public String keyGenPath;
  public AnalysisEngineSSHController javaSSH;
  public boolean javaSSHClosed;
  public boolean useRemoteCompute = false;
  private boolean shouldRePonder = false;
  private volatile boolean isLoaded = false;
  private boolean silentProgress = false;
  private volatile boolean requestDispatchFailed = false;
  private String requestFailureMessageKey;
  private volatile boolean requestDispatchComplete = false;
  private volatile boolean shutdownRequested = false;
  private volatile Consumer<ForegroundRestoreResult> completionCallback;
  private volatile Consumer<ForegroundRestoreResult> failureCallback;
  private volatile ForegroundRestoreResult foregroundRestoreResult =
      ForegroundRestoreResult.NOT_REQUIRED;
  private volatile ProgressListener progressListener;
  private volatile boolean keepAliveAfterCurrentRequest = false;
  private volatile boolean preserveExistingAnalysis = false;
  private volatile boolean preserveBoardPositionOnCompletion = false;
  private volatile boolean protectForegroundCurrentNode = true;
  private volatile int explicitRequestTargetVisits = -1;
  private volatile boolean explicitRequestOwnershipRequested;
  private volatile Object requiredAnalysisRun;
  private volatile BoardHistoryNode requestHistoryRoot;
  private volatile BoardData requestRootData;
  private volatile int requestBoardWidth = -1;
  private volatile int requestBoardHeight = -1;
  private volatile double requestKomi = Double.NaN;
  private volatile RequestRules requestRules;
  private volatile String requestRulesSignature;
  private Map<BoardHistoryNode, WholeGameAnalysisPlan.PositionFingerprint>
      requestPositionFingerprints;
  private Map<Integer, AnalysisProvenance> requestProvenance;
  private final CurrentEngineAnalysisContext selectedCurrentEngine;
  private final Workload workload;
  private final AnalysisResourceCoordinator.Purpose purpose;
  private final boolean persistentPreload;
  private final boolean dedicatedLightweightQuickModel;
  private final String dedicatedLightweightQuickModelCommand;
  private ArrayDeque<RemoteGtpAnalyzeJob> remoteGtpQueue;
  private RemoteGtpAnalyzeJob remoteGtpActiveJob;
  private boolean remoteGtpWaitingForStopAck;
  private boolean remoteGtpStopSent;
  private int remoteGtpExpectedStopCommandId;
  private int remoteGtpNextStopCommandId = REMOTE_GTP_STOP_COMMAND_ID_BASE;
  private int remoteGtpExpectedAnalyzeCommandId;
  private int remoteGtpNextAnalyzeCommandId = REMOTE_GTP_ANALYZE_COMMAND_ID_BASE;
  private int remoteGtpExpectedRulesCommandId;
  private int remoteGtpExpectedSetupCommandId;
  private int remoteGtpLastSetupCommandId;
  private int remoteGtpNextSetupCommandId = REMOTE_GTP_SETUP_COMMAND_ID_BASE;
  // A worker waits for one phase at a time: rules, setup, or the two stop acknowledgments.
  private long remoteGtpAckGeneration;
  private ScheduledThreadPoolExecutor remoteGtpAckTimeoutExecutor;
  private ScheduledFuture<?> remoteGtpAckTimeout;
  private ArrayDeque<String> remoteGtpPendingCommands;
  private String sharedForegroundOriginalRules;
  private boolean remoteGtpAnalyzeResponseStarted;
  private boolean remoteGtpAnalyzeCompletionReceived;
  private boolean remoteGtpStopAckReceived;
  private RemoteGtpAnalyzeJob remoteGtpStoppingJob;
  private List<MoveData> remoteGtpStoppingMoves;
  private AnalysisRootInfo remoteGtpStoppingRootInfo;
  private long remoteGtpLastCompletionActivityNanos;
  private Leelaz sharedForegroundEngine;
  private boolean automaticPrimaryForegroundReuse;
  private final boolean missingAnalysisEngineFallback;
  private String automaticPrimaryForegroundCommand;
  private boolean sharedForegroundLeaseStarting;
  private boolean sharedForegroundLeaseActive;
  private Leelaz.ForegroundAnalysisLease sharedForegroundLease;
  private boolean sharedForegroundRestoreInProgress;
  private Runnable sharedForegroundRestoreCompletion;
  private Runnable sharedForegroundRestoreFailure;
  private Leelaz.ExclusiveGtpLeaseAvailability foregroundLeaseAvailability;

  public AnalysisEngine(boolean isPreLoad) throws IOException {
    this(
        isPreLoad,
        Workload.STANDARD,
        -1,
        isPreLoad
            ? AnalysisResourceCoordinator.Purpose.PRELOADED_QUICK_ANALYSIS
            : AnalysisResourceCoordinator.Purpose.USER_QUICK_ANALYSIS,
        isPreLoad,
        null);
  }

  public AnalysisEngine(boolean isPreLoad, Workload workload, int requestedMaxVisits)
      throws IOException {
    this(
        isPreLoad,
        workload,
        requestedMaxVisits,
        workload == Workload.WHOLE_GAME
            ? AnalysisResourceCoordinator.Purpose.WHOLE_GAME_ANALYSIS
            : (isPreLoad
                ? AnalysisResourceCoordinator.Purpose.PRELOADED_QUICK_ANALYSIS
                : AnalysisResourceCoordinator.Purpose.USER_QUICK_ANALYSIS),
        isPreLoad,
        null);
  }

  public static AnalysisEngine createAutomaticQuickAnalysis() throws IOException {
    return new AnalysisEngine(
        true,
        Workload.STANDARD,
        -1,
        AnalysisResourceCoordinator.Purpose.AUTO_QUICK_ANALYSIS,
        false,
        KataGoAutoSetupHelper.resolveQuickAnalysisEngineCommand().orElse(null));
  }

  /** Uses the engine selected by the user without changing the saved analysis-engine settings. */
  public static AnalysisEngine createCurrentEngineWholeGame(int visits, Leelaz expectedEngine)
      throws IOException {
    return new AnalysisEngine(
        false,
        Workload.WHOLE_GAME,
        visits,
        AnalysisResourceCoordinator.Purpose.WHOLE_GAME_ANALYSIS,
        false,
        null,
        new CurrentEngineAnalysisContext(expectedEngine));
  }

  private AnalysisEngine(
      boolean isPreLoad,
      Workload workload,
      int requestedMaxVisits,
      AnalysisResourceCoordinator.Purpose purpose,
      boolean persistentPreload,
      String commandOverride)
      throws IOException {
    this(isPreLoad, workload, requestedMaxVisits, purpose, persistentPreload, commandOverride, null);
  }

  private AnalysisEngine(
      boolean isPreLoad,
      Workload workload,
      int requestedMaxVisits,
      AnalysisResourceCoordinator.Purpose purpose,
      boolean persistentPreload,
      String commandOverride,
      CurrentEngineAnalysisContext selectedCurrentEngine)
      throws IOException {
    this.isPreLoad = isPreLoad;
    this.workload = workload == null ? Workload.STANDARD : workload;
    this.purpose =
        purpose == null ? AnalysisResourceCoordinator.Purpose.OTHER : purpose;
    this.persistentPreload = persistentPreload;
    this.selectedCurrentEngine = selectedCurrentEngine;
    boolean lightweightQuickModelRequested =
        commandOverride != null && !commandOverride.trim().isEmpty();
    this.missingAnalysisEngineFallback =
        this.purpose == AnalysisResourceCoordinator.Purpose.AUTO_QUICK_ANALYSIS
            && shouldFallbackToPrimaryForeground(lightweightQuickModelRequested);
    automaticPrimaryForegroundReuse =
        missingAnalysisEngineFallback
            || (this.purpose == AnalysisResourceCoordinator.Purpose.AUTO_QUICK_ANALYSIS
                && automaticallyReusesPrimaryBackend(lightweightQuickModelRequested));
    this.dedicatedLightweightQuickModel =
        this.purpose == AnalysisResourceCoordinator.Purpose.AUTO_QUICK_ANALYSIS
            && !automaticPrimaryForegroundReuse
            && lightweightQuickModelRequested;
    this.dedicatedLightweightQuickModelCommand =
        this.dedicatedLightweightQuickModel ? commandOverride.trim() : "";
    if (selectedCurrentEngine != null
        || Lizzie.config.analysisReuseCurrentEngine
        || automaticPrimaryForegroundReuse) {
      useRemoteCompute = true;
      sharedForegroundEngine =
          selectedCurrentEngine == null ? Lizzie.leelaz : selectedCurrentEngine.engine;
      automaticPrimaryForegroundCommand =
          automaticPrimaryForegroundReuse && sharedForegroundEngine != null
              ? sharedForegroundEngine.engineCommand()
              : null;
      foregroundLeaseAvailability =
          sharedForegroundEngine == null
              ? Leelaz.ExclusiveGtpLeaseAvailability.NO_FOREGROUND_ENGINE
              : sharedForegroundEngine.previewForegroundAnalysisLeaseAvailability();
      isLoaded =
          foregroundLeaseAvailability == Leelaz.ExclusiveGtpLeaseAvailability.AVAILABLE
              && (selectedCurrentEngine == null || selectedCurrentEngine.matchesCurrentEngine());
      if (missingAnalysisEngineFallback && isLoaded) {
        LOG.warn(
            "Automatic quick analysis uses the current engine because the configured local"
                + " analysis executable is missing");
      }
      isNormalEnd = false;
      engineCommand = "";
      return;
    }
    int maxVisits =
        requestedMaxVisits > 0
            ? requestedMaxVisits
            : (Lizzie.frame.isBatchAnalysisMode
                ? Math.max(2, Lizzie.config.batchAnalysisPlayouts)
                : Lizzie.config.analysisMaxVisits + 1);
    RemoteEngineData remoteData = Utils.getAnalysisEngineRemoteEngineData();
    this.useJavaSSH = remoteData.useJavaSSH;
    this.ip = remoteData.ip;
    this.port = remoteData.port;
    this.userName = remoteData.userName;
    this.password = remoteData.password;
    this.useKeyGen = remoteData.useKeyGen;
    this.keyGenPath = remoteData.keyGenPath;
    // Measured-profile validation can launch nvidia-smi while preparing the command.
    // Reserve startup ownership before that work, not just before the engine itself.
    startEngine(
        startup -> KataGoRuntimeHelper.optimizeAnalysisEngineCommand(
            resolveConfiguredAnalysisEngineCommand(commandOverride),
            maxVisits,
            Lizzie.frame.isBatchAnalysisMode,
            this.workload == Workload.WHOLE_GAME,
            () -> shutdownRequested, startup::trackProcess),
        ProcessBuilder::start);
  }

  private static String resolveConfiguredAnalysisEngineCommand(String commandOverride) {
    return commandOverride == null || commandOverride.trim().isEmpty()
        ? Lizzie.config.analysisEngineCommand
        : commandOverride;
  }

  /** Shared by admission and construction, including remote-only profiles without a local command. */
  public static boolean automaticallyReusesPrimaryForeground(boolean lightweightQuickModelRequested) {
    return shouldFallbackToPrimaryForeground(lightweightQuickModelRequested)
        || automaticallyReusesPrimaryBackend(lightweightQuickModelRequested);
  }

  /** Only automatic requests may use this fallback; explicit lightweight commands stay separate. */
  public static boolean shouldFallbackToPrimaryForeground(boolean lightweightQuickModelRequested) {
    if (Lizzie.config == null
        || Lizzie.config.analysisReuseCurrentEngine
        || lightweightQuickModelRequested) {
      return false;
    }
    JSONObject ssh =
        Lizzie.config.leelazConfig == null
            ? null
            : Lizzie.config.leelazConfig.optJSONObject("analysis-engine-ssh-info");
    return (ssh == null || !ssh.optBoolean("useJavaSSH", false))
        && AnalysisEngineCommandHelper.isMissingLocalExecutable(Lizzie.config.analysisEngineCommand);
  }

  private static boolean automaticallyReusesPrimaryBackend(boolean lightweightQuickModelRequested) {
    String command = Lizzie.leelaz == null ? null : Lizzie.leelaz.engineCommand();
    return shouldAutomaticallyReusePrimaryForeground(
        AnalysisResourceCoordinator.Purpose.AUTO_QUICK_ANALYSIS,
        RemoteComputeConfig.isRemoteComputeEngineCommand(command),
        KataGoRuntimeHelper.isBundledNvidiaCommand(command),
        KataGoRuntimeHelper.isBundledTensorRtCommand(command),
        lightweightQuickModelRequested);
  }

  static boolean shouldAutomaticallyReusePrimaryForeground(
      AnalysisResourceCoordinator.Purpose purpose,
      boolean remotePrimary,
      boolean bundledNvidiaPrimary,
      boolean bundledTensorRtPrimary,
      boolean lightweightQuickModelRequested) {
    return purpose == AnalysisResourceCoordinator.Purpose.AUTO_QUICK_ANALYSIS
        && ((remotePrimary && !lightweightQuickModelRequested)
            || (bundledNvidiaPrimary
                && (bundledTensorRtPrimary || !lightweightQuickModelRequested)));
  }

  static boolean shouldShowGeneratedConfigNotice(boolean isPreLoad, boolean generatedConfig) {
    return !isPreLoad && generatedConfig;
  }

  static boolean shouldOpenAnalysisSettingsAfterDiagnostic(
      boolean isPreLoad, DiagnosticActionResult result) {
    return !isPreLoad && (result == null || !result.directedRepairOpened);
  }

  public void startEngine(String engineCommand) {
    startEngine(engineCommand, ProcessBuilder::start);
  }

  @FunctionalInterface
  interface StartupFactory {
    Process start(ProcessBuilder builder) throws IOException;

    /**
     * Checks with the CUDA kernel choice this launch also passes to its command, then decides its
     * INT8 part; the launch uses the returned choice.
     */
    default CudaKernelOptions.Choice prepareRuntime(
        AnalysisEngine owner,
        Path executable,
        CudaKernelOptions.Choice kernelChoice,
        Consumer<Process> started)
        throws IOException {
      KataGoRuntimeHelper.ensureBundledRuntimeReady(
          executable,
          owner.commands,
          owner.engineCommand,
          Lizzie.frame,
          owner.startupDiagnosticAttempt == null
              ? null
              : owner.startupDiagnosticAttempt::runtimePreflight,
          kernelChoice,
          () -> owner.shutdownRequested,
          started);
      return KataGoRuntimeHelper.resolveCudaKernelChoice(
          executable,
          owner.commands,
          kernelChoice,
          KataGoRuntimeHelper.LaunchPurpose.ANALYSIS,
          () -> owner.shutdownRequested,
          started);
    }

    default EngineTransport createTransport(String command) throws IOException {
      return RemoteComputeConfig.createTransportForCommand(command);
    }

    default AnalysisEngineSSHController createSsh(AnalysisEngine owner) {
      return new AnalysisEngineSSHController(owner, owner.ip, owner.port, owner.isPreLoad);
    }
  }

  void startEngine(String engineCommand, StartupFactory factory) {
    startEngine(startup -> engineCommand, factory);
  }

  private void startEngine(Function<Startup, String> prepareCommand, StartupFactory factory) {
    Startup startup;
    synchronized (ACTIVE_READER_RESOURCES) {
      if (resourcesShuttingDown || shutdownRequested) {
        requestShutdown();
        isNormalEnd = true;
        isLoaded = false;
        return;
      }
      startup = new Startup();
      STARTING_ENGINES.add(startup);
    }
    boolean completed = false;
    try {
      String command = prepareCommand.apply(startup);
      if (shutdownRequested) return;
      startEngineInternal(command, factory, startup);
      completed = true;
    } catch (CancellationException cancelled) {
      requestShutdown();
      isNormalEnd = true;
      isLoaded = false;
    } finally {
      startup.finish(completed);
    }
  }

  private void startEngineInternal(String engineCommand, StartupFactory factory, Startup startup) {
    this.engineCommand = engineCommand;
    CommandLaunchHelper.LaunchSpec launchSpec =
        CommandLaunchHelper.prepare(Utils.splitCommand(engineCommand));
    commands = launchSpec.getCommandParts();
    boolean remoteCompute = RemoteComputeConfig.isRemoteComputeEngineCommand(engineCommand);
    this.useRemoteCompute = remoteCompute;
    if (remoteCompute) {
      this.useJavaSSH = false;
    }
    boolean isLocal = !remoteCompute && !useJavaSSH;
    var diagnosticTransport = launchTransport();
    EngineCommandVisibility sharedVisibility =
        diagnosticTransport.sharedVisibility(EngineCommandVisibility.VISIBLE);
    if (isLocal && KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()) {
      process = null;
      isLoaded = false;
      return;
    }
    Path engineExecutable = null;
    ProcessBuilder processBuilder = null;
    CommandLaunchHelper.LaunchSpec observedLaunch = launchSpec;
    if (isLocal) {
      engineExecutable = KataGoRuntimeHelper.resolveCommandExecutable(commands);
      processBuilder = KataGoRuntimeHelper.prepareEngineProcessBuilder(launchSpec, engineExecutable);
      observedLaunch = CommandLaunchHelper.LaunchSpec.fromProcessBuilder(processBuilder);
    }
    startupDiagnosticAttempt = null;
    String launchPurpose = purpose == null ? "OTHER" : purpose.name();
    String engineId =
        EngineObservation.restartInstance(
            this,
            launchPurpose,
            EngineBootstrapFacts.fromLaunch(
                engineCommand, launchPurpose, sharedVisibility, isLocal, observedLaunch));
    startupDiagnosticAttempt =
        EngineStartupDiagnostics.getDefault()
            .begin(
                engineId,
                launchPurpose,
                commands,
                isLocal,
                EngineCommandVisibility.VISIBLE,
                diagnosticTransport);
    if (remoteCompute) {
      this.useJavaSSH = false;
      process = null;
      try {
        remoteTransport = factory.createTransport(engineCommand);
        if (!startup.connecting(remoteTransport::abort)) return;
        remoteTransport.start(startup::trackCompletion);
        if (shutdownRequested) return;
        initializeStreams(
            remoteTransport.stdout(), remoteTransport.stdin(), remoteTransport.stderr());
        isLoaded = true;
      } catch (IOException e) {
        if (shutdownRequested) return;
        if (startupDiagnosticAttempt != null) {
          startupDiagnosticAttempt.fail("remote-connect", e);
        }
        showErrMsg(
            resourceBundle.getString("Leelaz.engineFailed")
                + ": "
                + (e.getLocalizedMessage() == null ? "远程算力连接失败" : e.getLocalizedMessage()));
        isLoaded = false;
        return;
      }
    } else if (!isLocal) {
      this.javaSSH = factory.createSsh(this);
      if (!startup.connecting(javaSSH::close)) return;
      boolean loginStatus = false;
      if (this.useKeyGen) {
        loginStatus =
            this.javaSSH
                .loginByFileKey(this.engineCommand, this.userName, new File(this.keyGenPath))
                .booleanValue();
      } else {
        loginStatus =
            this.javaSSH.login(this.engineCommand, this.userName, this.password).booleanValue();
      }
      if (shutdownRequested) return;
      if (loginStatus) {
        // close() clears the session under this monitor. Hand off all streams before it can do so.
        synchronized (javaSSH) {
          if (shutdownRequested) return;
          initializeStreams(
              this.javaSSH.getStdout(), this.javaSSH.getStdin(), this.javaSSH.getSterr());
          javaSSHClosed = false;
          isLoaded = true;
        }
      } else {
        javaSSHClosed = true;
        isLoaded = false;
        if (startupDiagnosticAttempt != null) {
          startupDiagnosticAttempt.fail("remote-connect", "ssh login failed");
        }
        return;
      }
    } else {
      if (KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()) {
        process = null;
        isLoaded = false;
        return;
      }
      // One CUDA kernel choice for this start: its CUDA check, INT8 decision and command.
      CudaKernelOptions.Choice kernelChoice = CudaKernelOptions.Choice.current();
      if (Config.isBundledKataGoCommand(engineCommand)) {
        try {
          kernelChoice =
              factory.prepareRuntime(this, engineExecutable, kernelChoice, startup::trackProcess);
        } catch (IOException e) {
          if (shutdownRequested) return;
          if (startupDiagnosticAttempt != null) {
            startupDiagnosticAttempt.fail("runtime-preflight", e.toString());
          }
          TensorRtRepairContext repairContext =
              e instanceof TensorRtRuntimeException
                  ? ((TensorRtRuntimeException) e).context
                  : null;
          showErrMsg(
              resourceBundle.getString("Leelaz.engineFailed") + ": " + e.getLocalizedMessage(),
              repairContext);
          process = null;
          isLoaded = false;
          return;
        }
      }
      if (shutdownRequested) return;
      List<String> launchCommands =
          KataGoRuntimeHelper.prepareBundledLaunchCommand(
              commands,
              engineExecutable,
              KataGoRuntimeHelper.LaunchPurpose.ANALYSIS,
              EngineCommandVisibility.VISIBLE,
              kernelChoice,
              () -> shutdownRequested,
              startup::trackProcess);
      processBuilder.command(launchCommands);
      KataGoRuntimeHelper.configureEngineEnvironment(processBuilder, launchSpec, engineExecutable);
      // KataGo can write diagnostic fragments while another thread emits a JSON result.
      // Merging these pipes can prefix/corrupt a response and leave the curve waiting forever.
      processBuilder.redirectErrorStream(false);
      if (startupDiagnosticAttempt != null) {
        startupDiagnosticAttempt.capture(processBuilder);
      }
      try {
        if (shutdownRequested) return;
        process = factory.start(processBuilder);
        if (kernelChoice.injectsInt8(
            engineExecutable, commands, KataGoRuntimeHelper.LaunchPurpose.ANALYSIS)) {
          cudaInt8DisableSignature = KataGoRuntimeHelper.cudaInt8DisableSignature(engineExecutable);
          cudaInt8FailureRecorded.set(false);
          cudaInt8InjectedProcess = process;
        } else {
          cudaInt8InjectedProcess = null;
        }
        if (startupDiagnosticAttempt != null) {
          startupDiagnosticAttempt.attachProcess(process);
        }
        isLoaded = true;
      } catch (IOException e) {
        if (startupDiagnosticAttempt != null) {
          startupDiagnosticAttempt.fail("process-create", e.toString());
        }
        showErrMsg(
            resourceBundle.getString("Leelaz.engineFailed") + ": " + e.getLocalizedMessage());
        process = null;
        isLoaded = false;
        return;
      }
      observedLaunch = CommandLaunchHelper.LaunchSpec.fromProcessBuilder(processBuilder);
      initializeStreams();
      readerResources.modelIdentity =
          AnalysisModelIdentity.local(
              launchCommands,
              processBuilder.directory() == null
                  ? Path.of("")
                  : processBuilder.directory().toPath());
    }
    if (shutdownRequested) return;
    isNormalEnd = false;
    AnalysisResourceCoordinator.processStarted(
        this,
        purpose,
        engineCommand,
        process,
        startupDiagnosticAttempt != null,
        sharedVisibility,
        observedLaunch);
    readerResources.start();
  }

  private void showErrMsg(String errMsg) {
    showErrMsg(errMsg, (TensorRtRepairContext) null);
  }

  private void showErrMsg(String errMsg, TensorRtRepairContext repairContext) {
    showErrMsg(errMsg, repairContext, startupDiagnosticAttempt);
  }

  private void showErrMsg(
      String errMsg, TensorRtRepairContext repairContext, EngineStartupDiagnostics.Attempt attempt) {
    if (!javax.swing.SwingUtilities.isEventDispatchThread()) {
      javax.swing.SwingUtilities.invokeLater(() -> showErrMsg(errMsg, repairContext, attempt));
      return;
    }
    if (attempt != null && attempt != startupDiagnosticAttempt) return;
    if (isNormalEnd || (Lizzie.frame != null && Lizzie.frame.analysisEngine != null
        && Lizzie.frame.analysisEngine != this)) return;
    if (isPreLoad) return;
    if (waitFrame != null) waitFrame.setVisible(false);
    DiagnosticActionResult diagnostic = tryToDignostic(errMsg, repairContext, attempt);
    if (shouldOpenAnalysisSettingsAfterDiagnostic(isPreLoad, diagnostic)) {
      AnalysisSettings analysisSettings = new AnalysisSettings(true, true);
      analysisSettings.setVisible(true);
    }
  }

  public DiagnosticActionResult tryToDignostic(String message) {
    return tryToDignostic(message, (TensorRtRepairContext) null);
  }

  public DiagnosticActionResult tryToDignostic(
      String message, TensorRtRepairContext repairContext) {
    return tryToDignostic(message, repairContext, startupDiagnosticAttempt);
  }

  public DiagnosticActionResult tryToDignostic(
      String message, TensorRtRepairContext repairContext, EngineStartupDiagnostics.Attempt attempt) {
    EngineStartupDiagnostics.Attempt diagnosticAttempt =
        attempt != null ? attempt : startupDiagnosticAttempt;
    if (engineFailedMessage != null
        && engineFailedMessage.isVisible()
        && presentedStartupDiagnosticAttempt == diagnosticAttempt) {
      return DiagnosticActionResult.of(engineFailedMessage);
    }
    if (diagnosticAttempt != null && diagnosticAttempt.snapshot() == null) {
      diagnosticAttempt.fail(
          !useJavaSSH && !useRemoteCompute ? "startup-exit" : "remote-connect", message);
    }
    ReaderResources diagnosticResources = readerResources;
    AtomicReference<EngineFailedMessage> dialog = new AtomicReference<>();
    EngineFailedMessage.showDialog(
        commands,
        engineCommand,
        // Analysis commands come from analysis settings, which never decode a hidden command.
        EngineCommandVisibility.VISIBLE,
        diagnosticAttempt != null ? diagnosticAttempt.isSsh() : usesSshDiagnostics(),
        message,
        !useJavaSSH && !useRemoteCompute && OsPlatform.isWindows(),
        false,
        false,
        true,
        repairContext,
        createdDialog -> {
          engineFailedMessage = createdDialog;
          presentedStartupDiagnosticAttempt = diagnosticAttempt;
          dialog.set(createdDialog);
          if (diagnosticAttempt != null) {
            createdDialog.bindStartupDiagnostic(
                diagnosticAttempt,
                diagnosticResources != null
                        && diagnosticResources.attempt == diagnosticAttempt
                        && diagnosticResources.localOutput != null
                    ? () -> diagnosticResources.localOutput.appendTo(message)
                    : null);
          }
        });
    return DiagnosticActionResult.of(dialog.get());
  }

  private void initializeStreams() {
    initializeStreams(
        process.getInputStream(), process.getOutputStream(), process.getErrorStream());
  }

  private void initializeStreams(InputStream stdout, OutputStream stdin, InputStream stderr) {
    ReaderResources resources =
        new ReaderResources(
            process,
            useJavaSSH ? javaSSH : null,
            useRemoteCompute ? remoteTransport : null,
            startupDiagnosticAttempt,
            stdout,
            stdin,
            stderr);
    if (useJavaSSH && resources.attempt != null) resources.attempt.attachRemoteStreams();
    turnReuseProbe = isLocalWholeGameJsonWorker() ? new TurnReuseProbe() : null;
    readerResources = resources;
    outputStream = resources.stdin;
    synchronized (ACTIVE_READER_RESOURCES) {
      ACTIVE_READER_RESOURCES.add(resources);
    }
  }

  /**
   * Closes launch admission and waits asynchronously for owned startup and cleanup, including
   * workers not yet attached to the frame or already detached by cancellation or replacement.
   */
  public static CompletableFuture<Void> shutdownAllResources() {
    List<ReaderResources> resources;
    List<Startup> startups;
    synchronized (ACTIVE_READER_RESOURCES) {
      resourcesShuttingDown = true;
      resources = new ArrayList<>(ACTIVE_READER_RESOURCES);
      startups = new ArrayList<>(STARTING_ENGINES);
    }
    List<CompletableFuture<?>> pendingCleanup = new ArrayList<>();
    for (Startup pending : startups) {
      pending.cancel();
      pendingCleanup.add(pending.finished);
    }
    for (ReaderResources pending : resources) {
      pending.closeForExit();
      pendingCleanup.add(pending.closed);
    }
    return CompletableFuture.allOf(pendingCleanup.toArray(CompletableFuture<?>[]::new));
  }

  /** Reserves exit waiting before launch work, then hands ownership to the existing readers. */
  private final class Startup {
    private final CompletableFuture<Void> finished = new CompletableFuture<>();
    private final List<CompletableFuture<?>> pendingWork = new ArrayList<>();
    private Runnable closeConnection;
    private CompletableFuture<Void> connectionClosed;

    /** The caller may time out before the OS has finished terminating its exact child. */
    private void trackProcess(Process process) {
      trackCompletion(process.onExit());
    }

    /** Result timeouts do not release ownership of an unfinished child or connection attempt. */
    private void trackCompletion(CompletableFuture<?> completion) {
      pendingWork.add(completion);
    }

    /** Register the exact backend before its blocking start, including a late creation after exit. */
    private synchronized boolean connecting(Runnable close) {
      closeConnection = close;
      if (!shutdownRequested) return true;
      closeConnectionAsync();
      return false;
    }

    private void cancel() {
      requestShutdown();
      isNormalEnd = true;
      isLoaded = false;
      closeConnectionAsync();
    }

    /** A duplicate backend close can return before the first one has finished releasing resources. */
    private synchronized CompletableFuture<Void> closeConnectionAsync() {
      if (closeConnection == null) return CompletableFuture.completedFuture(null);
      if (connectionClosed != null) return connectionClosed;
      CompletableFuture<Void> closed = new CompletableFuture<>();
      connectionClosed = closed;
      Runnable close = closeConnection;
      try {
        Thread cleanup = new Thread(() -> {
          try {
            close.run();
            closed.complete(null);
          } catch (RuntimeException | Error failure) {
            closed.completeExceptionally(failure);
          }
        }, "analysis-engine-startup-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();
      } catch (RuntimeException | Error failure) {
        closed.completeExceptionally(failure);
      }
      return closed;
    }

    private void finish(boolean completed) {
      CompletableFuture<Void> cleanup =
          CompletableFuture.allOf(pendingWork.toArray(CompletableFuture<?>[]::new));
      boolean applicationExit;
      boolean cleanupRequired;
      synchronized (ACTIVE_READER_RESOURCES) {
        applicationExit = resourcesShuttingDown;
        cleanupRequired = !completed || shutdownRequested || applicationExit;
      }
      if (cleanupRequired) {
        if (applicationExit) cancel();
        isLoaded = false;
        CompletableFuture<Void> connectionCleanup = closeConnectionAsync();
        ReaderResources resources = readerResources;
        if (resources == null) {
          // An unchecked startup failure can leave a backend without installed streams.
          resources =
              new ReaderResources(
                  process,
                  useJavaSSH ? javaSSH : null,
                  useRemoteCompute ? remoteTransport : null,
                  startupDiagnosticAttempt,
                  null,
                  null,
                  null);
          readerResources = resources;
        }
        resources.close(false);
        cleanup = CompletableFuture.allOf(cleanup, connectionCleanup, resources.closed);
      }
      // A result can return while a preparation child or asynchronous connection is still owned.
      cleanup.thenCompose(ignored -> {
        synchronized (ACTIVE_READER_RESOURCES) {
          // Exit may have captured this reservation after finish chose a normal handoff. In that
          // case wait for the first asynchronous abort, even if a duplicate reader close returned.
          if (resourcesShuttingDown || shutdownRequested) return closeConnectionAsync();
          STARTING_ENGINES.remove(this);
          return CompletableFuture.<Void>completedFuture(null);
        }
      }).whenComplete(
          (ignored, failure) -> {
            if (failure == null) {
              synchronized (ACTIVE_READER_RESOURCES) {
                STARTING_ENGINES.remove(this);
              }
              finished.complete(null);
            } else {
              // Preserve failed cleanup for later exit attempts, just like ReaderResources.
              finished.completeExceptionally(failure);
            }
          });
    }
  }

  /** Owns the pipes and readers of one launch, including cleanup after a stale reader exits. */
  private final class ReaderResources {
    private final Process process;
    private final AnalysisEngineSSHController ssh;
    private final EngineTransport transport;
    private final EngineStartupDiagnostics.Attempt attempt;
    private final LocalEngineFailureOutput localOutput;
    private final BufferedReader stdout;
    private final BufferedOutputStream stdin;
    private final BufferedReader stderr;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ExecutorService executorErr = Executors.newSingleThreadExecutor();
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private AnalysisModelIdentity.Lookup modelIdentity;
    private Thread cleanup;

    private ReaderResources(
        Process process,
        AnalysisEngineSSHController ssh,
        EngineTransport transport,
        EngineStartupDiagnostics.Attempt attempt,
        InputStream stdout,
        OutputStream stdin,
        InputStream stderr) {
      this.process = process;
      this.ssh = ssh;
      this.transport = transport;
      this.attempt = attempt;
      this.localOutput =
          attempt != null && attempt.isSsh()
              ? new LocalEngineFailureOutput(EngineCommandVisibility.VISIBLE)
              : null;
      // A startup that fails before installing streams still owns its backend for cleanup.
      this.stdout = stdout == null ? null : new BufferedReader(new InputStreamReader(stdout));
      this.stdin = stdin == null ? null : new BufferedOutputStream(stdin);
      this.stderr = stderr == null ? null : new BufferedReader(new InputStreamReader(stderr));
    }

    private synchronized void start() {
      if (cleanup != null) return;
      CountDownLatch started = new CountDownLatch(1);
      try {
        executor.execute(() -> runReader(started, () -> read(this)));
        executorErr.execute(() -> runReader(started, () -> readError(this)));
      } finally {
        // Neither EOF nor cancellation can leave a reader submitted to a closed executor.
        started.countDown();
      }
    }

    private void runReader(CountDownLatch started, Runnable reader) {
      try {
        started.await();
        reader.run();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        close(false);
      }
    }

    private synchronized void close(boolean preserveOutputTail) {
      if (modelIdentity != null) modelIdentity.close();
      // Do not interrupt or await the reader that may itself be completing an analysis.
      executor.shutdown();
      executorErr.shutdown();
      // A failure callback may close us again. Explicit retirement uses cancel().
      if (cleanup != null) return;
      if (!preserveOutputTail && attempt != null) attempt.cancel();
      cleanup = new Thread(() -> finishCleanup(preserveOutputTail), "analysis-engine-cleanup");
      cleanup.setDaemon(true);
      cleanup.start();
    }

    // Explicit retirement supersedes an SSH drain already claimed by the stdout reader.
    private synchronized void cancel() {
      if (cleanup != null && attempt != null && attempt.isSsh()) attempt.cancel();
      close(false);
    }

    private void closeForExit() {
      requestShutdown();
      isNormalEnd = true;
      isLoaded = false;
      cancel();
    }

    private void finishCleanup(boolean preserveOutputTail) {
      try {
        closeResources(preserveOutputTail);
        // destroyForcibly requests termination; application exit must also observe its completion.
        if (process != null) process.waitFor();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        closed.completeExceptionally(interrupted);
        return;
      } catch (RuntimeException | Error failure) {
        closed.completeExceptionally(failure);
        throw failure;
      }
      // Keep failures tracked so a later exit cannot mistake failed cleanup for completion.
      synchronized (ACTIVE_READER_RESOURCES) {
        ACTIVE_READER_RESOURCES.remove(this);
      }
      closed.complete(null);
    }

    private void closeResources(boolean preserveOutputTail) {
      try {
        if (preserveOutputTail && attempt != null && attempt.isSsh()) {
          attempt.awaitOutputCompletion();
        } else if (preserveOutputTail
            && process != null
            && attempt != null
            && attempt.collectingOutput()) {
          long budget =
              TimeUnit.MILLISECONDS.toNanos(
                  EngineStartupDiagnostics.Policy.production().deadlineMillis());
          long deadline = System.nanoTime() + budget;
          // Startup failures may close stdout before writing their final stderr and exit status.
          if (process.waitFor(budget, TimeUnit.NANOSECONDS)) {
            executorErr.awaitTermination(
                Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
          }
        } else if (preserveOutputTail
            && isCudaInt8Launch(process)
            && !cudaInt8FailureRecorded.get()) {
          // An INT8 engine that died after startup can write its failure line last. Let the
          // stderr reader see it before the stream closes, as Leelaz does before it recovers.
          executorErr.awaitTermination(
              CudaInt8Support.FAILURE_STDERR_SETTLE_MILLIS, TimeUnit.MILLISECONDS);
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } finally {
        try {
          closeBackend(process, ssh, transport, attempt);
        } finally {
          // Reader.close and the stdin flush can wait for I/O locks. Keep them off the EDT
          // and outside the AnalysisEngine monitor used by response parsing and handback.
          closeStream(stdin, attempt, "stdin");
          closeStream(stdout, attempt, "stdout");
          closeStream(stderr, attempt, "stderr");
        }
      }
    }
  }

  private static void closeStream(
      Closeable stream, EngineStartupDiagnostics.Attempt attempt, String streamName) {
    if (stream == null) return;
    try {
      stream.close();
    } catch (IOException failure) {
      reportReaderFailure(attempt, streamName, "shutdown-error", failure);
    }
  }

  private static void closeBackend(
      Process process,
      AnalysisEngineSSHController ssh,
      EngineTransport transport,
      EngineStartupDiagnostics.Attempt attempt) {
    if (attempt != null) attempt.beforeTermination();
    if (process != null && process.isAlive()) process.destroyForcibly();
    if (ssh != null) ssh.close();
    if (transport != null) transport.close();
  }

  private void closeReaderResources(boolean afterFailure) {
    ReaderResources resources = readerResources;
    if (resources != null) {
      if (afterFailure) resources.close(false);
      else resources.cancel();
    } else {
      // A failed connection may have a transport but no reader tasks yet.
      closeBackend(process, javaSSH, remoteTransport, startupDiagnosticAttempt);
    }
  }

  private void readError(ReaderResources resources) {
    EngineStartupDiagnostics.Attempt attempt = resources.attempt;
    String line = "";
    Throwable error = null;
    try {
      while ((line = resources.stderr.readLine()) != null) {
        observeCudaInt8FailureLine(resources.process, line);
        if (attempt != null) {
          boolean accepted = attempt.output("stderr", line, resources.localOutput);
          if (attempt != startupDiagnosticAttempt || (!accepted && attempt.isSsh())) continue;
        }
        try {
          parseLineForError(line);
        } catch (Exception e) {
          reportReaderFailure(attempt, "stderr", "reader-error", e);
        }
      }
    } catch (IOException e) {
      error = e;
      reportReaderFailure(attempt, "stderr", "io-error", e);
    } finally {
      if (attempt != null) {
        attempt.streamEnded("stderr", error == null ? null : error.toString());
      }
      // Stderr EOF alone does not end the stdout protocol or the engine process.
      resources.executorErr.shutdown();
    }
  }

  private void parseLineForError(String line) {
    Lizzie.gtpConsole.addErrorLine(line + "\n");
  }

  private boolean isCudaInt8Launch(Process source) {
    Process launched = cudaInt8InjectedProcess;
    return launched != null && source == launched && !useRemoteCompute;
  }

  private void observeCudaInt8FailureLine(Process source, String line) {
    if (!isCudaInt8Launch(source)) return;
    CudaInt8Support.classifyFailureLine(line)
        .ifPresent(reason -> recordCudaInt8Failure(reason, line));
  }

  /** Writes the disable marker once for this launch and tells the user once, without a dialog. */
  private void recordCudaInt8Failure(CudaInt8Support.FailureReason reason, String evidence) {
    if (!cudaInt8FailureRecorded.compareAndSet(false, true)) return;
    String signature = cudaInt8DisableSignature;
    boolean saved = true;
    if (signature != null) {
      try {
        CudaInt8Support.writeDisableMarker(signature, reason, evidence);
        if (reason == CudaInt8Support.FailureReason.STARTUP_REJECTED) {
          CudaInt8Support.forgetStoredProbes();
        }
      } catch (IOException | RuntimeException unsaved) {
        // INT8 stays off for this session; a later program start may turn it on again.
        unsaved.printStackTrace();
        saved = false;
      }
    }
    String disabled =
        resourceBundle != null && resourceBundle.containsKey("AnalysisEngine.cudaInt8Disabled")
            ? resourceBundle.getString("AnalysisEngine.cudaInt8Disabled")
            : "The experimental INT8 kernels failed in the analysis engine and are now off. The"
                + " next start runs without them.";
    String message =
        saved ? disabled : disabled + "\n" + KataGoRuntimeHelper.cudaInt8DisableNotSavedNotice();
    javax.swing.SwingUtilities.invokeLater(() -> Utils.showMsgNoModal(message));
  }

  /**
   * True when an INT8 launch returned a value no real game can produce: the result is dropped and
   * INT8 is turned off for the next start.
   */
  private boolean rejectsImplausibleCudaInt8Values(
      List<MoveData> moves, AnalysisRootInfo rootInfo, BoardData data) {
    if (!isCudaInt8Launch(process)) return false;
    Optional<String> evidence =
        CudaInt8Support.implausibleValue(
            moves,
            rootInfo == null ? Double.NaN : rootInfo.checkedWinrate(),
            rootInfo == null ? Double.NaN : rootInfo.checkedScoreLead(),
            Board.boardWidth,
            Board.boardHeight,
            data.getKomi());
    if (evidence.isEmpty()) return false;
    recordCudaInt8Failure(CudaInt8Support.FailureReason.RUNTIME_IMPLAUSIBLE_VALUE, evidence.get());
    return true;
  }

  private void read(ReaderResources resources) {
    EngineStartupDiagnostics.Attempt attempt = resources.attempt;
    Throwable error = null;
    try {
      String line = "";
      while ((line = resources.stdout.readLine()) != null) {
        if (attempt != null) {
          boolean accepted = attempt.output("stdout", line, resources.localOutput);
          if (attempt != startupDiagnosticAttempt || (!accepted && attempt.isSsh())) continue;
        }
        try {
          parseLine(line.toString());
        } catch (Exception ex) {
          reportReaderFailure(attempt, "stdout", "reader-error", ex);
        }
      }
      System.out.println("Flash analyze process ended.");
    } catch (IOException e) {
      error = e;
    } finally {
      try {
        if (attempt != null) {
          attempt.streamEnded("stdout", error == null ? null : error.toString());
        }
        readerEnded(resources, error);
      } finally {
        resources.close(readerResources == resources && !isNormalEnd);
      }
    }
  }

  private void readerEnded(ReaderResources resources, Throwable error) {
    if (readerResources != resources) return;
    EngineStartupDiagnostics.Attempt attempt = resources.attempt;
    if (!isNormalEnd && attempt != null) {
      if (attempt.isSsh()) attempt.beginOutputDrain();
      if (error != null) attempt.fail("startup-exit", error);
      else attempt.fail("startup-exit", resourceBundle.getString("Leelaz.engineEndUnormalHint"));
    }
    // Claim EOF cleanup before publishing failure: callers can immediately normalQuit() again.
    resources.close(!isNormalEnd);
    requestShutdown();
    if (this.useJavaSSH) javaSSHClosed = true;
    isLoaded = false;
    if (!isNormalEnd) {
      showErrMsg(resourceBundle.getString("Leelaz.engineEndUnormalHint"), null, attempt);
    }
    AnalysisResourceCoordinator.processStopped(this, purpose, resources.process);
    shutdownRemoteGtpAckTimeoutExecutor();
    releaseSharedForegroundLease();
    finishAbortedAnalysis();
  }

  /** A reader reports for the attempt it was started with, not the engine's current one. */
  private static void reportReaderFailure(
      EngineStartupDiagnostics.Attempt attempt, String stream, String reason, Throwable error) {
    if (attempt == null) {
      EngineCommandVisibility.VISIBLE.reportTransportFailure(null, stream, reason, error);
    } else {
      attempt.sharedVisibility().reportTransportFailure(attempt.engineId(), stream, reason, error);
    }
  }

  /** The analysis command shows every transport except this engine's own Java SSH session. */
  private EngineStartupDiagnostics.Transport launchTransport() {
    return EngineStartupDiagnostics.Transport.forLaunch(engineCommand, useJavaSSH);
  }

  private boolean usesSshDiagnostics() {
    // A shared foreground engine owns the connection, so it alone knows its transport.
    if (sharedForegroundEngine != null) return sharedForegroundEngine.isSshDiagnostic();
    return startupDiagnosticAttempt != null
        ? startupDiagnosticAttempt.isSsh()
        : launchTransport().isSsh();
  }

  private EngineCommandVisibility sharedDiagnosticVisibility() {
    if (sharedForegroundEngine != null) return sharedForegroundEngine.connectedDiagnosticVisibility();
    if (startupDiagnosticAttempt != null) return startupDiagnosticAttempt.sharedVisibility();
    return launchTransport().sharedVisibility(EngineCommandVisibility.VISIBLE);
  }

  /** A response is reported for the engine that answers it, which may be a shared foreground. */
  private void reportResponseFailure(String stream, String reason, Throwable error) {
    EngineStartupDiagnostics.Attempt attempt = startupDiagnosticAttempt;
    String engineId =
        sharedForegroundEngine != null
            ? EngineObservation.identityFor(sharedForegroundEngine)
            : attempt == null ? EngineObservation.identityFor(this) : attempt.engineId();
    sharedDiagnosticVisibility().reportTransportFailure(engineId, stream, reason, error);
  }

  private void parseLine(String line) {
    synchronized (this) {
      if (useRemoteCompute && handleRemoteGtpLine(line)) {
        return;
      }
      if (line.trim().startsWith("{")) {
        try {
          parseResult(line);
        } catch (Exception e) {
          reportResponseFailure("stdout", "reader-error", e);
          requestDispatchFailed = true;
          finishFailedRequestDispatch(!silentProgress);
        }
      } else Lizzie.gtpConsole.addLine(line);
    }
  }

  public void parseResult(String line) {
    JSONObject result = new JSONObject(line);
    String responseId = result.optString("id", "");
    TurnReuseProbe probe = turnReuseProbe;
    if (probe != null && TurnReuseProbe.ID.equals(responseId)) {
      probe.accept(result);
      return;
    }
    int id;
    try {
      id = Integer.parseInt(responseId);
    } catch (NumberFormatException e) {
      if (responseId.isEmpty() && result.has("error")) {
        reportJsonDiagnostic(result);
        requestDispatchFailed = true;
        finishFailedRequestDispatch(!silentProgress);
      }
      return;
    }
    // Snapshot the wire table before looking up the slot: a stage reset clears slots first.
    var groups = localJsonTurns;
    RequestPosition position = analyzeMap.get(id);
    if (position == null) return;
    var group = groups == null ? null : groups.get(id);
    if (groups != null
        && (group == null
            || group.pending.isEmpty()
            || !String.valueOf(id).equals(result.opt("id")))) {
      return;
    }
    KataGoAnalysisResponse.Kind kind = KataGoAnalysisResponse.kind(result);
    if (kind == KataGoAnalysisResponse.Kind.ACTION || kind == KataGoAnalysisResponse.Kind.PARTIAL) {
      return;
    }
    if (group != null
        && (kind == KataGoAnalysisResponse.Kind.FINAL
            || kind == KataGoAnalysisResponse.Kind.NO_RESULTS)) {
      // A malformed final for an active query cannot be credited to an arbitrary pending turn.
      Object value = result.opt("turnNumber");
      if (!(value instanceof Integer turn) || turn < group.firstTurn || turn > group.lastTurn) {
        requestDispatchFailed = true;
        finishFailedRequestDispatch(!silentProgress);
        return;
      }
      Integer slot = group.pending.remove(turn);
      if (slot == null) return; // Duplicate, even if another group is still outstanding.
      id = slot;
      position = analyzeMap.get(id);
    }
    if (kind == KataGoAnalysisResponse.Kind.WARNING
        || kind == KataGoAnalysisResponse.Kind.ERROR
        || kind == KataGoAnalysisResponse.Kind.NO_RESULTS) {
      reportJsonDiagnostic(result);
      if (kind != KataGoAnalysisResponse.Kind.WARNING
          || KataGoAnalysisResponse.warningChangesRequest(result)
          || (group != null && "analyzeTurns".equals(result.optString("field")))) {
        requestDispatchFailed = true;
        finishFailedRequestDispatch(!silentProgress);
      }
      return;
    }
    JSONArray moveInfos = result.getJSONArray("moveInfos");
    List<MoveData> moves = Utils.getBestMovesFromJsonArray(moveInfos, true, true);
    List<Double> ownershipArray = null;
    if (result.has("ownership")) {
      JSONArray ownership = result.getJSONArray("ownership");
      ownershipArray = new ArrayList<Double>(ownership.length());
      for (int index = 0; index < ownership.length(); index++) {
        ownershipArray.add(ownership.getDouble(index));
      }
    }
    AnalysisRootInfo root = jsonRootInfo(result.optJSONObject("rootInfo"));
    if (startupDiagnosticAttempt != null) {
      startupDiagnosticAttempt.ready();
    }
    if (!publishAnalysisResult(position, id, moves, ownershipArray, root)) {
      requestDispatchFailed = true;
      finishFailedRequestDispatch(false);
      return;
    }
    if (canFinalizeCurrentRequest() && responseCount == analyzeMap.size()) setResult();
  }

  private void reportJsonDiagnostic(JSONObject response) {
    String diagnostic = KataGoAnalysisResponse.diagnostic(response);
    LOG.warn("{}", sharedDiagnosticVisibility().engineOutput(diagnostic));
    if (Lizzie.gtpConsole != null) Lizzie.gtpConsole.addErrorLine(diagnostic);
  }

  private boolean handleRemoteGtpLine(String line) {
    String trimmed = line == null ? "" : line.trim();
    if (remoteGtpExpectedRulesCommandId > 0) {
      return handleRemoteGtpRulesResponse(trimmed);
    }
    if (remoteGtpExpectedSetupCommandId > 0) {
      return handleRemoteGtpSetupResponse(trimmed);
    }
    if (remoteGtpWaitingForStopAck) {
      if (trimmed.isEmpty()) {
        if (remoteGtpAnalyzeResponseStarted && !remoteGtpAnalyzeCompletionReceived) {
          remoteGtpLastCompletionActivityNanos = System.nanoTime();
          remoteGtpAnalyzeCompletionReceived = true;
          if (!remoteGtpStopAckReceived) {
            scheduleRemoteGtpAckTimeout(REMOTE_GTP_STOP_ACK_TIMEOUT_MILLIS, this::checkRemoteGtpStopAck);
          }
          finishRemoteGtpJobIfComplete();
        }
        return true;
      }
      if (trimmed.startsWith("info ")) {
        remoteGtpLastCompletionActivityNanos = System.nanoTime();
        if (!remoteGtpAnalyzeCompletionReceived) {
          rememberRemoteGtpStoppingResult(trimmed);
        }
        return true;
      }
      if (isExpectedRemoteGtpErrorResponse(trimmed, remoteGtpExpectedAnalyzeCommandId)
          || isExpectedRemoteGtpErrorResponse(trimmed, remoteGtpExpectedStopCommandId)) {
        requestDispatchFailed = true;
        finishFailedRequestDispatch(!silentProgress);
      } else if (isExpectedRemoteGtpAnalyzeResponse(trimmed)) {
        remoteGtpLastCompletionActivityNanos = System.nanoTime();
        remoteGtpAnalyzeResponseStarted = true;
      } else if (isExpectedRemoteGtpStopResponse(trimmed)) {
        remoteGtpLastCompletionActivityNanos = System.nanoTime();
        remoteGtpStopAckReceived = true;
        finishRemoteGtpJobIfComplete();
      }
      return trimmed.startsWith("info ") || trimmed.startsWith("=") || trimmed.startsWith("?");
    }
    RemoteGtpAnalyzeJob job = remoteGtpActiveJob;
    if (trimmed.isEmpty()) {
      if (remoteGtpAnalyzeResponseStarted) {
        requestDispatchFailed = true;
        finishFailedRequestDispatch(!silentProgress);
        return true;
      }
      return false;
    }
    if (isExpectedRemoteGtpErrorResponse(trimmed, remoteGtpExpectedAnalyzeCommandId)) {
      requestDispatchFailed = true;
      finishFailedRequestDispatch(!silentProgress);
      return true;
    }
    if (isExpectedRemoteGtpAnalyzeResponse(trimmed)) {
      remoteGtpAnalyzeResponseStarted = true;
      return true;
    }
    if (job == null || !trimmed.startsWith("info ")) {
      return false;
    }
    KataGoAnalysisPayload payload = KataGoAnalysisPayload.parse(trimmed);
    List<MoveData> moves = remoteGtpMoves(payload);
    AnalysisRootInfo rootInfo = remoteGtpRootInfo(payload);
    int playouts = payload.totalVisits();
    if (moves.isEmpty() || playouts <= 0) {
      return true;
    }
    if (playouts < job.targetVisits) {
      return true;
    }
    completeRemoteGtpJob(job, moves, rootInfo);
    return true;
  }

  private List<MoveData> remoteGtpMoves(KataGoAnalysisPayload payload) {
    for (MoveData move : payload.moves) {
      if ((move.variation == null || move.variation.isEmpty())
          && move.coordinate != null && !move.coordinate.isEmpty()) {
        move.variation = new ArrayList<>();
        move.variation.add(move.coordinate);
      }
    }
    return payload.moves;
  }

  private AnalysisRootInfo remoteGtpRootInfo(KataGoAnalysisPayload payload) {
    if (payload.rootVisits < 0) return null;
    return new AnalysisRootInfo(
        payload.rootVisits, payload.rootWinrate, payload.rootScoreMean);
  }

  private void completeRemoteGtpJob(
      RemoteGtpAnalyzeJob job, List<MoveData> moves, AnalysisRootInfo rootInfo) {
    if (remoteGtpStopSent) {
      return;
    }
    remoteGtpStopSent = true;
    remoteGtpActiveJob = null;
    remoteGtpStoppingJob = job;
    remoteGtpStoppingMoves = moves;
    remoteGtpStoppingRootInfo = rootInfo;
    int stopCommandId = nextRemoteGtpStopCommandId();
    remoteGtpExpectedStopCommandId = stopCommandId;
    remoteGtpAnalyzeCompletionReceived = false;
    remoteGtpStopAckReceived = false;
    remoteGtpLastCompletionActivityNanos = System.nanoTime();
    remoteGtpWaitingForStopAck = true;
    if (sendCommand(stopCommandId + " stop")) {
      // An inline reply may already have shortened the timeout or advanced to another job.
      if (remoteGtpWaitingForStopAck
          && remoteGtpExpectedStopCommandId == stopCommandId
          && !remoteGtpAnalyzeCompletionReceived) {
        scheduleRemoteGtpAckTimeout(
            REMOTE_GTP_ANALYZE_STALL_TIMEOUT_MILLIS, this::checkRemoteGtpStopAck);
      }
    } else {
      remoteGtpWaitingForStopAck = false;
      requestDispatchFailed = true;
      finishFailedRequestDispatch(!silentProgress);
    }
  }

  private void finishRemoteGtpJobIfComplete() {
    if (!remoteGtpWaitingForStopAck
        || !remoteGtpAnalyzeCompletionReceived
        || !remoteGtpStopAckReceived) {
      return;
    }
    cancelRemoteGtpAckTimeout();
    remoteGtpWaitingForStopAck = false;
    finishRemoteGtpJobAfterStopAck();
  }

  private boolean isExpectedRemoteGtpStopResponse(String line) {
    return isExpectedRemoteGtpResponse(line, remoteGtpExpectedStopCommandId);
  }

  private boolean isExpectedRemoteGtpAnalyzeResponse(String line) {
    return isExpectedRemoteGtpSuccessResponse(line, remoteGtpExpectedAnalyzeCommandId);
  }

  private static boolean isExpectedRemoteGtpResponse(String line, int commandId) {
    return isExpectedRemoteGtpSuccessResponse(line, commandId);
  }

  private static boolean isExpectedRemoteGtpSuccessResponse(String line, int commandId) {
    if (commandId <= 0 || line == null) {
      return false;
    }
    String successPrefix = "=" + commandId;
    return line.equals(successPrefix) || line.startsWith(successPrefix + " ");
  }

  private static boolean isExpectedRemoteGtpErrorResponse(String line, int commandId) {
    if (commandId <= 0 || line == null) {
      return false;
    }
    String errorPrefix = "?" + commandId;
    return line.equals(errorPrefix) || line.startsWith(errorPrefix + " ");
  }

  private int nextRemoteGtpStopCommandId() {
    if (remoteGtpNextStopCommandId < REMOTE_GTP_STOP_COMMAND_ID_BASE) {
      remoteGtpNextStopCommandId = REMOTE_GTP_STOP_COMMAND_ID_BASE;
    }
    return remoteGtpNextStopCommandId++;
  }

  private int nextRemoteGtpAnalyzeCommandId() {
    if (remoteGtpNextAnalyzeCommandId < REMOTE_GTP_ANALYZE_COMMAND_ID_BASE) {
      remoteGtpNextAnalyzeCommandId = REMOTE_GTP_ANALYZE_COMMAND_ID_BASE;
    }
    return remoteGtpNextAnalyzeCommandId++;
  }

  private int nextRemoteGtpSetupCommandId() {
    if (remoteGtpNextSetupCommandId < REMOTE_GTP_SETUP_COMMAND_ID_BASE) {
      remoteGtpNextSetupCommandId = REMOTE_GTP_SETUP_COMMAND_ID_BASE;
    }
    return remoteGtpNextSetupCommandId++;
  }

  private boolean handleRemoteGtpRulesResponse(String line) {
    int commandId = remoteGtpExpectedRulesCommandId;
    if (isExpectedRemoteGtpErrorResponse(line, commandId)) {
      failRemoteGtpSetup();
      return true;
    }
    if (!isExpectedRemoteGtpSuccessResponse(line, commandId)) {
      return line.isEmpty() || line.startsWith("=") || line.startsWith("?");
    }
    String payload = responsePayload(line, commandId);
    try {
      new JSONObject(payload);
    } catch (RuntimeException ex) {
      failRemoteGtpSetup();
      return true;
    }
    Leelaz engine = sharedForegroundEngine;
    Leelaz.ForegroundAnalysisLease lease = sharedForegroundLease;
    boolean restoreRulesCaptured = engine != null && lease != null && lease.setRestoreRules(payload);
    if (!restoreRulesCaptured) {
      failRemoteGtpSetup();
      return true;
    }
    remoteGtpExpectedRulesCommandId = 0;
    cancelRemoteGtpAckTimeout();
    sharedForegroundOriginalRules = payload;
    KataGoRules observed = KataGoRules.parse(payload).orElse(null);
    for (var job : remoteGtpQueue()) {
      if (CURRENT_FOREGROUND_RULES.equals(job.rules) && rejectScoring(job.scoring.conflict(observed, false))) {
        failRemoteGtpSetup();
        return true;
      }
    }
    if (startupDiagnosticAttempt != null) {
      startupDiagnosticAttempt.ready();
    }
    if (!startNextRemoteGtpJob()) {
      failRemoteGtpSetup();
    }
    return true;
  }

  private boolean handleRemoteGtpSetupResponse(String line) {
    int commandId = remoteGtpExpectedSetupCommandId;
    if (isExpectedRemoteGtpErrorResponse(line, commandId)) {
      failRemoteGtpSetup();
      return true;
    }
    if (!isExpectedRemoteGtpSuccessResponse(line, commandId)) {
      return line.isEmpty() || line.startsWith("=") || line.startsWith("?");
    }
    if (commandId < remoteGtpLastSetupCommandId) {
      scheduleRemoteGtpSetupAckTimeout(++remoteGtpExpectedSetupCommandId);
      return true;
    }
    remoteGtpExpectedSetupCommandId = 0;
    cancelRemoteGtpAckTimeout();
    if (startupDiagnosticAttempt != null) {
      startupDiagnosticAttempt.ready();
    }
    if (!sendRemoteGtpCommands()) {
      failRemoteGtpSetup();
    }
    return true;
  }

  private static String responsePayload(String line, int commandId) {
    String prefix = "=" + commandId;
    return line.length() <= prefix.length() ? "" : line.substring(prefix.length()).trim();
  }

  private void failRemoteGtpSetup() {
    requestDispatchFailed = true;
    finishFailedRequestDispatch(!silentProgress);
  }

  private void rememberRemoteGtpStoppingResult(String line) {
    if (remoteGtpStoppingJob == null) {
      return;
    }
    KataGoAnalysisPayload payload = KataGoAnalysisPayload.parse(line);
    List<MoveData> moves = remoteGtpMoves(payload);
    if (!moves.isEmpty() && payload.totalVisits() > 0) {
      remoteGtpStoppingMoves = moves;
      remoteGtpStoppingRootInfo = remoteGtpRootInfo(payload);
    }
  }

  private void finishRemoteGtpJobAfterStopAck() {
    remoteGtpStopSent = false;
    remoteGtpWaitingForStopAck = false;
    remoteGtpExpectedStopCommandId = 0;
    remoteGtpExpectedAnalyzeCommandId = 0;
    remoteGtpAnalyzeResponseStarted = false;
    remoteGtpAnalyzeCompletionReceived = false;
    remoteGtpStopAckReceived = false;
    if (!commitRemoteGtpStoppingResult()) {
      requestDispatchFailed = true;
      finishFailedRequestDispatch(!silentProgress);
      return;
    }
    if (canFinalizeCurrentRequest() && responseCount == analyzeMap.size()) {
      setResult();
      return;
    }
    if (!startNextRemoteGtpJob()) {
      finishFailedRequestDispatch(!silentProgress);
    }
  }

  private boolean commitRemoteGtpStoppingResult() {
    RemoteGtpAnalyzeJob job = remoteGtpStoppingJob;
    List<MoveData> moves = remoteGtpStoppingMoves;
    AnalysisRootInfo rootInfo = remoteGtpStoppingRootInfo;
    remoteGtpStoppingJob = null;
    remoteGtpStoppingMoves = null;
    remoteGtpStoppingRootInfo = null;
    if (job == null || moves == null || moves.isEmpty()) {
      return false;
    }
    return publishAnalysisResult(analyzeMap.get(job.id), job.id, moves, null, rootInfo);
  }

  private boolean publishAnalysisResult(
      RequestPosition position, int id, List<MoveData> moves, List<Double> ownership,
      AnalysisRootInfo rootInfo) {
    Board board = Lizzie.board;
    if (board == null || position == null) return false;
    boolean keepForeground;
    // Online history sync replaces BoardData and the move-list markers under this same lock.
    synchronized (board) {
      BoardHistoryNode node = position.node();
      BoardData data = position.data();
      if (board != Lizzie.board || !stillOwnsPosition(position) || !requestStillTargetsCurrentGame()) {
        return false;
      }
      keepForeground = !useRemoteCompute && shouldKeepForegroundAnalysis(node);
      if (keepForeground || applyAnalysisPayload(
          node, data, moves, ownership, rootInfo, requestProvenance().get(id))) {
        resultCount++;
      }
    }
    responseCount++;
    notifyProgress();
    if (!keepForeground) {
      Lizzie.frame.requestAnalysisSidebarRefresh();
      showProgress(sharedForegroundEngine == null || resultCount < analyzeMap.size());
    }
    return true;
  }

  private void checkRemoteGtpStopAck() {
    if (!remoteGtpWaitingForStopAck || !remoteGtpStopSent) return;
    long timeoutMillis =
        remoteGtpAnalyzeCompletionReceived
            ? REMOTE_GTP_STOP_ACK_TIMEOUT_MILLIS
            : REMOTE_GTP_ANALYZE_STALL_TIMEOUT_MILLIS;
    long idleMillis =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - remoteGtpLastCompletionActivityNanos);
    if (idleMillis < timeoutMillis) {
      scheduleRemoteGtpAckTimeout(timeoutMillis - idleMillis, this::checkRemoteGtpStopAck);
      return;
    }
    requestDispatchFailed = true;
    finishFailedRequestDispatch(!silentProgress);
  }

  private boolean applyAnalysisPayload(
      BoardHistoryNode node,
      BoardData data,
      List<MoveData> moves,
      List<Double> ownershipArray,
      AnalysisRootInfo rootInfo,
      AnalysisProvenance provenance) {
    if (moves == null || moves.isEmpty()) {
      return false;
    }
    MoveData firstMove = moves.get(0);
    int incomingPlayouts = rootInfo == null ? MoveData.getPlayouts(moves) : rootInfo.visits;
    if (firstMove == null
        || firstMove.coordinate == null
        || firstMove.coordinate.trim().isEmpty()
        || firstMove.playouts <= 0
        || !Double.isFinite(firstMove.winrate)
        || incomingPlayouts <= 0
        || (explicitRequestTargetVisits > 0 && incomingPlayouts < explicitRequestTargetVisits)
        || rejectsImplausibleCudaInt8Values(moves, rootInfo, data)) {
      return false;
    }
    synchronized (data) {
      WholeGameAnalysisPlan.PositionFingerprint fingerprint =
          requestPositionFingerprints().get(node);
      if (fingerprint != null && !fingerprint.matches(data)) {
        return false;
      }
      boolean ownershipRequired =
          explicitRequestTargetVisits > 0 && explicitRequestOwnershipRequested;
      if (preserveExistingAnalysis
          && data.hasReusablePrimaryAnalysis(
              explicitRequestTargetVisits, ownershipRequired, requiredAnalysisRun)) {
        return false;
      }
      if (preserveExistingAnalysis
          && ownershipRequired
          && data.hasReusablePrimaryAnalysis(
              explicitRequestTargetVisits, false, requiredAnalysisRun)
          && data.getPlayouts() > incomingPlayouts) {
        if (ownershipArray == null || ownershipArray.isEmpty()) {
          return false;
        }
        data.estimateArray = new ArrayList<Double>(ownershipArray);
        data.setPrimaryOwnershipProvenance(provenance);
        data.setGeneratedComment(() -> SGFParser.formatComment(node));
        Lizzie.board.updateMovelist(node);
        return data.hasReusablePrimaryAnalysis(
            explicitRequestTargetVisits, true, requiredAnalysisRun);
      }

      boolean retainOwnership =
          preserveExistingAnalysis
              && !data.isChanged
              && !data.hasRestrictedPrimaryOwnership()
              && ownershipArray == null
              && data.estimateArray != null
              && (requiredAnalysisRun == null
                  || data.hasReusablePrimaryAnalysis(1, true, requiredAnalysisRun));
      AnalysisProvenance ownershipProvenance =
          retainOwnership ? data.primaryOwnershipProvenance() : provenance;
      List<Double> ownershipToApply =
          retainOwnership ? data.estimateArray : ownershipArray;
      boolean payloadApplied =
          data.tryToSetBestMovesWithStatus(
              moves,
              resourceBundle.getString(
                  workload == Workload.WHOLE_GAME
                      ? "AnalysisEngine.wholeGameDeepAnalyze"
                      : "AnalysisEngine.flashAnalyze"),
              false,
              incomingPlayouts,
              ownershipToApply,
              preserveExistingAnalysis || Lizzie.config.analysisAlwaysOverride);
      if (!payloadApplied) {
        return false;
      }
      // The generic setter can accept an ownership-only backfill while retaining deeper moves.
      if (data.bestMoves == moves) {
        data.setPrimaryAnalysisProvenance(provenance);
        data.markPrimaryAnalysisRun(requiredAnalysisRun);
      }
      data.setPrimaryOwnershipProvenance(
          ownershipToApply == null || ownershipToApply.isEmpty() ? null : ownershipProvenance);
      boolean complete = explicitRequestTargetVisits <= 0
          || data.hasReusablePrimaryAnalysis(
              explicitRequestTargetVisits, ownershipRequired, requiredAnalysisRun);
      if (complete && data.bestMoves == moves && rootInfo != null) {
        data.rootVisits = rootInfo.visits;
        if (Double.isFinite(rootInfo.winrate)) data.winrate = rootInfo.winrate;
        if (Double.isFinite(rootInfo.scoreLead)) data.scoreMean = rootInfo.scoreLead;
      }
      data.setGeneratedComment(() -> SGFParser.formatComment(node));
      Lizzie.board.updateMovelist(node);
      return complete;
    }
  }

  /** Keeps the graph live even when a progress window is present or awaiting engine handback. */
  private void showProgress(boolean updateWindow) {
    if (waitFrame != null && updateWindow) {
      waitFrame.setProgress(resultCount, analyzeMap.size());
    }
    if (shouldRefreshProgressGraph(resultCount, analyzeMap.size())) {
      Lizzie.board.setMovelistAll();
      Lizzie.frame.refreshSilentAnalysisProgress();
    }
  }

  private static boolean shouldRefreshProgressGraph(int resultCount, int totalCount) {
    if (resultCount <= 0) {
      return false;
    }
    if (resultCount == totalCount) {
      return true;
    }
    if (resultCount <= 12) {
      return true;
    }
    if (resultCount <= 64) {
      return resultCount % 4 == 0;
    }
    return resultCount % 8 == 0;
  }

  private boolean shouldKeepForegroundAnalysis(BoardHistoryNode node) {
    return protectForegroundCurrentNode
        && silentProgress
        && Lizzie.leelaz != null
        && (Lizzie.leelaz.isPondering() || Lizzie.leelaz.isThinking)
        && Lizzie.board != null
        && Lizzie.board.getHistory() != null
        && node == Lizzie.board.getHistory().getCurrentHistoryNode();
  }

  private void setResult() {
    if (!requestStillTargetsCurrentGame()
        || analyzeMap.values().stream().anyMatch(position -> !stillOwnsPosition(position))) {
      requestDispatchFailed = true;
      finishFailedRequestDispatch(false);
      return;
    }
    Lizzie.board.clearPkBoardStat();
    Lizzie.board.isKataBoard = true;
    boolean oriEnableLizzieCache = Lizzie.config.enableLizzieCache;
    // A reevaluation owns one run across baseline/deep/retry stages. Restoring ordinary pondering
    // between stages could overwrite that run's payload before the next stage inspects it.
    boolean retainCurrentEngineLease =
        selectedCurrentEngine != null && keepAliveAfterCurrentRequest && sharedForegroundLeaseActive;
    if (Lizzie.config.analysisAlwaysOverride && !preserveExistingAnalysis) {
      Lizzie.config.enableLizzieCache = false;
    }
    try {
      Lizzie.frame.refreshCompletedAnalysisProgress();
      if (!preserveBoardPositionOnCompletion
          && Lizzie.board.getHistory().getCurrentHistoryNode()
              == Lizzie.board.getHistory().getStart()) Lizzie.board.nextMove(true);
      Lizzie.frame.refresh();
      Lizzie.frame.requestProblemListRefresh();
      boolean shouldKeepAlive =
          !isAutomaticBackgroundTask() && (persistentPreload || keepAliveAfterCurrentRequest);
      keepAliveAfterCurrentRequest = false;
      if ((Lizzie.config.analysisAutoQuit || isAutomaticBackgroundTask())
          && !Lizzie.frame.isBatchAna
          && !shouldKeepAlive
          && sharedForegroundEngine == null) {
        normalQuit();
      }
    } finally {
      if (Lizzie.config.analysisAlwaysOverride && !preserveExistingAnalysis)
        Lizzie.config.enableLizzieCache = oriEnableLizzieCache;
    }
    resumeForegroundAnalysisIfRequested();
    Lizzie.frame.renderVarTree(0, 0, false, false);
    Runnable finishSuccessfulRequest =
        () -> {
          if (sharedForegroundEngine != null && waitFrame != null) {
            waitFrame.setProgress(resultCount, analyzeMap.size());
          }
          runCompletionCallback();
        };
    if (retainCurrentEngineLease) {
      finishSuccessfulRequest.run();
    } else if (!releaseSharedForegroundLease(
        finishSuccessfulRequest, this::finishSharedForegroundRestoreFailure)) {
      finishForegroundRestore(finishSuccessfulRequest, this::finishSharedForegroundRestoreFailure);
    }
  }

  public void normalQuit() {
    normalQuit(null);
  }

  /**
   * Stops this worker and runs {@code afterRestore} once any shared foreground lease is restored.
   */
  public void normalQuit(Runnable afterRestore) {
    normalQuit(afterRestore, afterRestore);
  }

  /**
   * Stops this worker and reports the actual handback result, including an earlier restore failure.
   */
  public void normalQuitWithRestoreResult(Consumer<ForegroundRestoreResult> finished) {
    Runnable afterRestore = restoreCallback(finished);
    normalQuit(afterRestore, afterRestore);
  }

  /** A failure callback can release the worker while its EOF diagnostic still owns the readers. */
  public void closeAfterFailure(Consumer<ForegroundRestoreResult> finished) {
    Runnable afterRestore = restoreCallback(finished);
    normalQuit(afterRestore, afterRestore, true);
  }

  private Runnable restoreCallback(Consumer<ForegroundRestoreResult> finished) {
    return finished == null ? null : () -> finished.accept(foregroundRestoreResult);
  }

  /**
   * Stops this worker and reports whether the shared foreground lease restore succeeded. An earlier
   * restore failure remains a failure; dedicated workers use {@code afterRestore}.
   */
  public void normalQuit(Runnable afterRestore, Runnable afterRestoreFailure) {
    normalQuit(afterRestore, afterRestoreFailure, false);
  }

  private void normalQuit(
      Runnable afterRestore, Runnable afterRestoreFailure, boolean afterFailure) {
    requestShutdown();
    isNormalEnd = true;
    isLoaded = false;
    AnalysisResourceCoordinator.processStopped(this, purpose, process);
    closeReaderResources(afterFailure);
    shutdownRemoteGtpAckTimeoutExecutor();
    if (sharedForegroundEngine != null) {
      requestDispatchFailed = true;
      finishFailedRequestDispatch(false, afterRestore, afterRestoreFailure);
    } else {
      boolean restorePending = releaseSharedForegroundLease(afterRestore, afterRestoreFailure);
      if (!restorePending) {
        finishForegroundRestore(afterRestore, afterRestoreFailure);
      }
    }
    Lizzie.frame.requestProblemListRefresh();
  }

  private synchronized void finishAbortedAnalysis() {
    if (analyzeMap.isEmpty() && completionCallback == null && failureCallback == null) {
      releaseSharedForegroundLease();
      return;
    }
    analyzeMap.clear();
    localJsonTurns = null;
    remoteGtpQueue().clear();
    remoteGtpActiveJob = null;
    remoteGtpWaitingForStopAck = false;
    remoteGtpStopSent = false;
    remoteGtpExpectedStopCommandId = 0;
    remoteGtpExpectedAnalyzeCommandId = 0;
    resetRemoteGtpSetupState();
    remoteGtpAnalyzeResponseStarted = false;
    remoteGtpAnalyzeCompletionReceived = false;
    remoteGtpStopAckReceived = false;
    remoteGtpStoppingJob = null;
    remoteGtpStoppingMoves = null;
    remoteGtpStoppingRootInfo = null;
    resultCount = 0;
    responseCount = 0;
    requestDispatchComplete = false;
    Consumer<ForegroundRestoreResult> callback =
        failureCallback != null ? failureCallback : completionCallback;
    clearRequestCallbacks();
    Runnable finishAbort = () -> dispatchRequestCallback(callback);
    if (!releaseSharedForegroundLease(finishAbort, finishAbort)) {
      finishAbort.run();
    }
  }

  public void startRequestAllBranches() {
    startRequestAllBranches(true);
  }

  public void startRequestAllBranches(boolean showProgressDialog) {
    if (!isLoaded) return;
    startRequestAllBranchesNow(showProgressDialog);
    finishSuccessfulEmptyRequestIfNeeded();
  }

  private void startRequestAllBranchesNow(boolean showProgressDialog) {
    prepareRequestState(showProgressDialog);
    captureCurrentGameIdentity();
    BoardHistoryNode node = Lizzie.board.getHistory().getStart();
    List<BoardHistoryNode> selected = new ArrayList<>();
    Stack<BoardHistoryNode> stack = new Stack<>();
    stack.push(node);
    while (!stack.isEmpty()) {
      BoardHistoryNode cur = stack.pop();
      if (shouldAnalyzeBranchNode(cur)) selected.add(cur);
      if (cur.numberOfChildren() >= 1) {
        for (int i = cur.numberOfChildren() - 1; i >= 0; i--)
          stack.push(cur.getVariations().get(i));
      }
    }
    dispatchPositionBatch(selected, targetAnalysisVisits(), Lizzie.config.showKataGoEstimate);
    showRequestProgressOrContinueBatch(showProgressDialog);
  }

  public void startRequest(int startMove, int endMove) {
    startRequest(startMove, endMove, true);
  }

  public void startRequest(int startMove, int endMove, boolean showProgressDialog) {
    if (!isLoaded) return;
    startRequestNow(startMove, endMove, showProgressDialog);
    finishSuccessfulEmptyRequestIfNeeded();
  }

  private void startRequestNow(int startMove, int endMove, boolean showProgressDialog) {
    prepareRequestState(showProgressDialog);
    captureCurrentGameIdentity();
    int targetVisits = targetAnalysisVisitsForCurrentRequest(showProgressDialog);
    List<BoardHistoryNode> selected = selectMainlineNodes(
        (node, moveNum) -> shouldAnalyzeTurn(moveNum, startMove, endMove)
            && shouldAnalyzeNode(node, targetVisits));
    dispatchMainlineRequests(
        selected, targetVisits, Lizzie.config.showKataGoEstimate, SharedGtpOrder.OVERVIEW_FIRST);
    showRequestProgressOrContinueBatch(showProgressDialog);
  }


  private void finishSuccessfulEmptyRequestIfNeeded() {
    if (!requestDispatchFailed && analyzeMap.isEmpty()) {
      finishSuccessfulEmptyRequest();
    }
  }

  private void finishSuccessfulEmptyRequest() {
    Runnable finishSuccessfulRequest =
        () -> {
          WaitForAnalysis completedFrame = waitFrame;
          if (completedFrame != null) {
            javax.swing.SwingUtilities.invokeLater(() -> completedFrame.setVisible(false));
          }
          boolean shouldKeepAlive =
              !isAutomaticBackgroundTask() && (persistentPreload || keepAliveAfterCurrentRequest);
          keepAliveAfterCurrentRequest = false;
          if ((Lizzie.config.analysisAutoQuit || isAutomaticBackgroundTask())
              && !Lizzie.frame.isBatchAna
              && !shouldKeepAlive
              && sharedForegroundEngine == null) {
            normalQuit();
          }
          resumeForegroundAnalysisIfRequested();
          runCompletionCallback();
        };
    if (!releaseSharedForegroundLease(
        finishSuccessfulRequest, this::finishSharedForegroundRestoreFailure)) {
      finishForegroundRestore(finishSuccessfulRequest, this::finishSharedForegroundRestoreFailure);
    }
  }


  public int startRequestMissingMainline(boolean showProgressDialog) {
    if (!isLoaded || shutdownRequested) return -1;
    if (countMissingMainlineRequests() == 0) return 0;
    return startRequestMissingMainlineNow(showProgressDialog);
  }

  private int startRequestMissingMainlineNow(boolean showProgressDialog) {
    if (!isLoaded || shutdownRequested) return -1;
    prepareRequestState(showProgressDialog);
    // Background completion also runs on reusable preloaded workers, not just AUTO_QUICK_ANALYSIS.
    preserveBoardPositionOnCompletion = true;
    captureCurrentGameIdentity();
    List<BoardHistoryNode> selected =
        selectMainlineNodes((node, moveNum) -> shouldAnalyzeMissingNode(node));
    if (!useRemoteCompute) selected.forEach(this::captureRequestPosition);
    dispatchMainlineRequests(
        selected,
        targetAnalysisVisitsForCurrentRequest(showProgressDialog),
        Lizzie.config.showKataGoEstimate,
        SharedGtpOrder.OVERVIEW_FIRST);
    int requestCount = analyzeMap.size();
    boolean dispatchFailed = requestDispatchFailed;
    showRequestProgressOrContinueBatch(showProgressDialog);
    if (dispatchFailed) {
      return -1;
    }
    if (requestCount == 0) resumeForegroundAnalysisIfRequested();
    return requestCount;
  }

  private int countMissingMainlineRequests() {
    int requestCount = 0;
    BoardHistoryNode node = firstHistoryActionNode(Lizzie.board.getHistory().getStart());
    while (node != null) {
      if (shouldAnalyzeMissingNode(node)) {
        requestCount++;
      }
      node = nextHistoryActionNode(node);
    }
    return requestCount;
  }

  /** Starts a resumable, non-blocking whole-game stage with an explicit visit target. */
  public int startWholeGameRequest(
      List<BoardHistoryNode> requestedNodes, int targetVisits, boolean includeOwnership) {
    return startWholeGameRequest(requestedNodes, targetVisits, includeOwnership, null);
  }

  /** A non-null run token requires results produced by this explicit reevaluation. */
  public int startWholeGameRequest(
      List<BoardHistoryNode> requestedNodes,
      int targetVisits,
      boolean includeOwnership,
      Object requiredRunToken) {
    return startWholeGameRequest(
        requestedNodes, targetVisits, includeOwnership, requiredRunToken, SharedGtpOrder.OVERVIEW_FIRST);
  }

  int startWholeGameRequest(
      List<BoardHistoryNode> requestedNodes,
      int targetVisits,
      boolean includeOwnership,
      Object requiredRunToken,
      SharedGtpOrder sharedGtpOrder) {
    if (!isLoaded || shutdownRequested) return -1;
    if (selectedCurrentEngine != null && !selectedCurrentEngine.matchesCurrentEngine()) return -1;
    List<BoardHistoryNode> pendingNodes =
        collectWholeGameRequestNodes(
            requestedNodes,
            targetVisits,
            includeOwnership && supportsWholeGameOwnershipRequests(),
            requiredRunToken);
    if (pendingNodes.isEmpty()) return 0;
    return startWholeGameRequestNow(
        pendingNodes, targetVisits, includeOwnership, requiredRunToken, sharedGtpOrder);
  }

  private int startWholeGameRequestNow(
      List<BoardHistoryNode> requestedNodes,
      int targetVisits,
      boolean includeOwnership,
      Object requiredRunToken,
      SharedGtpOrder sharedGtpOrder) {
    prepareRequestState(false);
    if (shutdownRequested) {
      requestDispatchFailed = true;
      finishFailedRequestDispatch(false);
      return -1;
    }
    preserveExistingAnalysis = true;
    preserveBoardPositionOnCompletion = true;
    protectForegroundCurrentNode = false;
    explicitRequestTargetVisits = Math.max(1, targetVisits);
    explicitRequestOwnershipRequested = includeOwnership && supportsWholeGameOwnershipRequests();
    requiredAnalysisRun = requiredRunToken;
    captureCurrentGameIdentity();
    requestRules = resolveAnalysisRules();
    // A slow launch must not make edits or cache invalidations during the probe our new baseline.
    requestedNodes.forEach(this::captureRequestPosition);
    if (!awaitTurnReuseProbe()) return -1;

    List<BoardHistoryNode> selected = collectWholeGameRequestNodes(
        requestedNodes, explicitRequestTargetVisits, explicitRequestOwnershipRequested, requiredAnalysisRun);
    if (requestStillTargetsCurrentGame()) {
      dispatchMainlineRequests(
          selected, explicitRequestTargetVisits, explicitRequestOwnershipRequested, sharedGtpOrder);
    } else {
      requestDispatchFailed = true;
    }
    if (usesLocalWholeGameJson()) {
      // Serialize the dispatch/last-reply handoff with parseLine, never the blocking pipe writes.
      synchronized (this) {
        if (shutdownRequested) requestDispatchFailed = true;
        return finishWholeGameDispatch();
      }
    }
    return finishWholeGameDispatch();
  }

  private int finishWholeGameDispatch() {
    int requestCount = analyzeMap.size();
    boolean dispatchFailed = requestDispatchFailed;
    showRequestProgressOrContinueBatch(false);
    return dispatchFailed ? -1 : requestCount;
  }

  private static List<BoardHistoryNode> collectWholeGameRequestNodes(
      List<BoardHistoryNode> requestedNodes,
      int targetVisits,
      boolean ownershipRequested,
      Object requiredRunToken) {
    int normalizedTargetVisits = Math.max(1, targetVisits);
    Set<BoardHistoryNode> uniqueNodes = new LinkedHashSet<BoardHistoryNode>();
    if (requestedNodes != null) {
      for (BoardHistoryNode node : requestedNodes) {
        if (node != null
            && node.getData() != null
            && !node
                .getData()
                .hasReusablePrimaryAnalysis(
                    normalizedTargetVisits, ownershipRequested, requiredRunToken)) {
          uniqueNodes.add(node);
        }
      }
    }
    return new ArrayList<BoardHistoryNode>(uniqueNodes);
  }

  private void prepareRequestState(boolean showProgressDialog) {
    foregroundRestoreResult = ForegroundRestoreResult.NOT_REQUIRED;
    analyzeMap.clear();
    localJsonTurns = null;
    remoteGtpQueue().clear();
    remoteGtpActiveJob = null;
    remoteGtpWaitingForStopAck = false;
    remoteGtpStopSent = false;
    remoteGtpExpectedStopCommandId = 0;
    remoteGtpExpectedAnalyzeCommandId = 0;
    String retainedRules =
        selectedCurrentEngine != null && sharedForegroundLeaseActive
            ? sharedForegroundOriginalRules
            : null;
    resetRemoteGtpSetupState();
    sharedForegroundOriginalRules = retainedRules;
    remoteGtpAnalyzeResponseStarted = false;
    remoteGtpAnalyzeCompletionReceived = false;
    remoteGtpStopAckReceived = false;
    remoteGtpStoppingJob = null;
    remoteGtpStoppingMoves = null;
    remoteGtpStoppingRootInfo = null;
    if (globalID <= 0) globalID = 1;
    resultCount = 0;
    responseCount = 0;
    requestDispatchFailed = false;
    requestFailureMessageKey = null;
    requestDispatchComplete = false;
    silentProgress = !showProgressDialog;
    preserveExistingAnalysis = false;
    preserveBoardPositionOnCompletion = isAutomaticBackgroundTask();
    protectForegroundCurrentNode = true;
    explicitRequestTargetVisits = -1;
    explicitRequestOwnershipRequested = false;
    requiredAnalysisRun = null;
    requestHistoryRoot = null;
    requestRootData = null;
    requestBoardWidth = -1;
    requestBoardHeight = -1;
    requestKomi = Double.NaN;
    requestRules = null;
    requestRulesSignature = null;
    requestPositionFingerprints().clear();
    requestProvenance().clear();
    if (!showProgressDialog) waitFrame = null;
    pauseForegroundAnalysisForRequest(showProgressDialog);
  }

  private void captureRequestRoot() {
    requestHistoryRoot =
        Lizzie.board == null || Lizzie.board.getHistory() == null
            ? null
            : Lizzie.board.getHistory().getStart();
    requestRootData = requestHistoryRoot == null ? null : requestHistoryRoot.getData();
  }

  private void captureCurrentGameIdentity() {
    captureRequestRoot();
    requestBoardWidth = Board.boardWidth;
    requestBoardHeight = Board.boardHeight;
    requestKomi =
        Lizzie.board == null
                || Lizzie.board.getHistory() == null
                || Lizzie.board.getHistory().getGameInfo() == null
            ? Double.NaN
            : Lizzie.board.getHistory().getGameInfo().getKomi();
    requestRulesSignature = explicitRequestTargetVisits > 0 && selectedCurrentEngine != null
        ? null : currentAnalysisRulesSignature();
  }

  private void captureRequestPosition(BoardHistoryNode node) {
    if (node != null && node.getData() != null) {
      requestPositionFingerprints()
          .putIfAbsent(node, WholeGameAnalysisPlan.PositionFingerprint.capture(node.getData()));
    }
  }

  static boolean shouldPauseForegroundAnalysisForRequest(
      boolean sharedForegroundEngine, boolean showProgressDialog, boolean automaticBackgroundTask) {
    return !sharedForegroundEngine && (showProgressDialog || automaticBackgroundTask);
  }

  private void pauseForegroundAnalysisForRequest(boolean showProgressDialog) {
    shouldRePonder = false;
    if (Lizzie.leelaz == null
        || !shouldPauseForegroundAnalysisForRequest(
            sharedForegroundEngine != null, showProgressDialog, isAutomaticBackgroundTask())
        || !Lizzie.leelaz.isPondering()) {
      return;
    }
    Lizzie.leelaz.notPondering();
    Lizzie.leelaz.nameCmd();
    AnalysisResourceCoordinator.foregroundPausedForAuxiliary(Lizzie.leelaz, purpose());
    // Automatic requests resume through their completion/failure callback after results are stored.
    shouldRePonder = !isAutomaticBackgroundTask();
  }

  private void resumeForegroundAnalysisIfRequested() {
    if (sharedForegroundEngine != null
        || !shouldRePonder
        || Lizzie.leelaz == null
        || Lizzie.leelaz.isPondering()) {
      return;
    }
    shouldRePonder = false;
    Lizzie.leelaz.ponder();
  }

  private void showRequestProgressOrContinueBatch(boolean showProgressDialog) {
    requestDispatchComplete = true;
    if (requestDispatchFailed) {
      finishFailedRequestDispatch(showProgressDialog);
    } else if (analyzeMap.size() > 0) {
      notifyProgress();
      if (responseCount >= analyzeMap.size()) {
        setResult();
        return;
      }
      Lizzie.frame.requestProblemListRefresh();
      if (showProgressDialog) {
        if (waitFrame == null) waitFrame = new WaitForAnalysis();
        waitFrame.setProgress(0, analyzeMap.size());
        waitFrame.setLocationRelativeTo(Lizzie.frame != null ? Lizzie.frame : null);
        if (!waitFrame.isVisible()) waitFrame.setVisible(true);
      }
    }
  }

  private void finishFailedRequestDispatch(boolean showProgressDialog) {
    finishFailedRequestDispatch(showProgressDialog, null);
  }

  private void finishFailedRequestDispatch(
      boolean showProgressDialog, Runnable afterForegroundRestore) {
    finishFailedRequestDispatch(
        showProgressDialog, afterForegroundRestore, afterForegroundRestore);
  }

  private void finishFailedRequestDispatch(
      boolean showProgressDialog,
      Runnable afterForegroundRestore,
      Runnable afterForegroundRestoreFailure) {
    Consumer<ForegroundRestoreResult> failedRequestCallback = failureCallback;
    // A launch that fails with the reuse probe outstanding must not start the waiting stage.
    TurnReuseProbe probe = turnReuseProbe;
    if (probe != null) probe.fail();
    analyzeMap.clear();
    localJsonTurns = null;
    remoteGtpQueue().clear();
    remoteGtpActiveJob = null;
    remoteGtpWaitingForStopAck = false;
    remoteGtpStopSent = false;
    remoteGtpExpectedStopCommandId = 0;
    remoteGtpExpectedAnalyzeCommandId = 0;
    resetRemoteGtpSetupState();
    remoteGtpAnalyzeResponseStarted = false;
    remoteGtpAnalyzeCompletionReceived = false;
    remoteGtpStopAckReceived = false;
    remoteGtpStoppingJob = null;
    remoteGtpStoppingMoves = null;
    remoteGtpStoppingRootInfo = null;
    resultCount = 0;
    responseCount = 0;
    requestDispatchComplete = false;
    completionCallback = null;
    failureCallback = null;
    progressListener = null;
    Runnable deliverFailure =
        failedRequestCallback == null ? null : () -> dispatchRequestCallback(failedRequestCallback);
    Runnable finishRestore = chainCallbacks(deliverFailure, afterForegroundRestore);
    Runnable finishRestoreFailure =
        chainCallbacks(deliverFailure, afterForegroundRestoreFailure);
    boolean restorePending =
        releaseSharedForegroundLease(finishRestore, finishRestoreFailure);
    resumeForegroundAnalysisIfRequested();
    if (Lizzie.frame.analysisEngine == this && Lizzie.frame.isBatchAnalysisMode) {
      Lizzie.frame.isBatchAnalysisMode = false;
    }
    String failureKey = requestFailureMessageKey;
    if (waitFrame != null || showProgressDialog) {
      javax.swing.SwingUtilities.invokeLater(
          () -> {
            if (waitFrame != null) waitFrame.setVisible(false);
            if (showProgressDialog) {
              if (sharedForegroundEngine != null
                  && foregroundLeaseAvailability != null
                  && foregroundLeaseAvailability
                      != Leelaz.ExclusiveGtpLeaseAvailability.AVAILABLE) {
                Utils.showMsg(
                    resourceBundle.getString(
                        "AnalysisSettings.reuseStatus."
                            + foregroundLeaseAvailability.name().toLowerCase()));
              } else if (failureKey != null) {
                Utils.showMsg(resourceBundle.getString(failureKey));
              } else {
                Utils.showMsg(resourceBundle.getString("AnalysisEngine.requestDispatchFailed"));
              }
            }
          });
    }
    if (!restorePending) {
      finishForegroundRestore(finishRestore, finishRestoreFailure);
    }
  }

  private void finishForegroundRestore(Runnable afterRestore, Runnable afterRestoreFailure) {
    Runnable callback =
        foregroundRestoreResult == ForegroundRestoreResult.FAILED
            ? afterRestoreFailure
            : afterRestore;
    if (callback != null) {
      callback.run();
    }
  }

  private static Runnable chainCallbacks(Runnable first, Runnable second) {
    if (first == null) {
      return second;
    }
    if (second == null) {
      return first;
    }
    return () -> {
      try {
        first.run();
      } finally {
        second.run();
      }
    };
  }

  public boolean sendRequest(BoardHistoryNode analyzeNode) {
    if (requestHistoryRoot == null) captureRequestRoot();
    RequestPosition position = prepareRequestPosition(analyzeNode, selectedRequestRules());
    if (position == null) return false;
    int requestId = queueRequest(position, targetAnalysisVisits(), Lizzie.config.showKataGoEstimate);
    if (requestId < 0) return false;
    if (useRemoteCompute
        && remoteGtpActiveJob == null
        && !remoteGtpWaitingForStopAck
        && !startNextRemoteGtpJob()) {
      analyzeMap.remove(requestId);
      requestDispatchFailed = true;
      return false;
    }
    return true;
  }

  private record RequestPosition(BoardHistoryNode node, BoardData data, BoardHistoryNode anchor,
      RequestRules rules, SnapshotScoring scoring) {}

  private boolean stillOwnsPosition(RequestPosition position) {
    BoardHistoryNode node = position.node();
    return node.getData() == position.data() && node.isAttachedTo(requestHistoryRoot);
  }

  private RequestPosition prepareRequestPosition(BoardHistoryNode node, RequestRules rules) {
    BoardData data = node.getData();
    BoardHistoryNode anchor =
        usesJsonAnalysisPosition() ? jsonAnalysisAnchor(node) : node.findEngineSnapshotAnchor();
    if (shutdownRequested || isUnplayableAnchor(anchor)) {
      requestDispatchFailed = true;
      return null;
    }
    var anchorScoring = SnapshotScoring.at(anchor, Lizzie.board.getHistory().getGameInfo().getHandicap());
    var scoring = anchorScoring.afterReplay(anchor, node);
    if (scoring.restricted()) {
      // Foreground reuse reads the physical rules after acquiring its exclusive lease.
      if (CURRENT_FOREGROUND_RULES.equals(rules.value())) {
        if (sharedForegroundOriginalRules != null && rejectScoring(scoring.conflict(
            KataGoRules.parse(sharedForegroundOriginalRules).orElse(null), false))) return null;
      } else if (rejectScoring(scoring.requestConflict(rules.value()))) return null;
    }
    return new RequestPosition(node, data, anchor, rules, scoring);
  }

  private boolean usesJsonAnalysisPosition() {
    return !useRemoteCompute || RemoteComputeConfig.isCustomWebSocketEngineCommand(
        sharedForegroundEngine == null ? engineCommand : sharedForegroundEngine.engineCommand());
  }

  private RequestRules selectedRequestRules() {
    return explicitRequestTargetVisits > 0 && requestRules != null
        ? requestRules : resolveAnalysisRules();
  }

  private void protectOutputBeforeSending(RequestRules rules) {
    ReaderResources resources = readerResources;
    if (rules.protectedOutput() && resources != null && resources.attempt != null) {
      resources.attempt.protectSubsequentOutput();
    }
  }

  private boolean rejectScoring(SnapshotScoring.Conflict conflict) {
    if (conflict == null) return false;
    requestDispatchFailed = true;
    requestFailureMessageKey = conflict.messageKey;
    LOG.warn("{}", conflict.detail);
    return true;
  }

  private void dispatchPositionBatch(
      List<BoardHistoryNode> nodes, int maxVisits, boolean includeOwnership) {
    // JSON writes start searches immediately. Validate the entire selection before sending any.
    List<RequestPosition> positions = new ArrayList<>(nodes.size());
    RequestRules rules = selectedRequestRules();
    for (BoardHistoryNode node : nodes) {
      RequestPosition position = prepareRequestPosition(node, rules);
      if (position == null) return;
      positions.add(position);
    }
    if (usesLocalWholeGameJson()) {
      dispatchLocalJsonTurns(positions, maxVisits, includeOwnership);
      return;
    }
    for (RequestPosition position : positions) {
      if (requestDispatchFailed || shutdownRequested || !stillOwnsPosition(position)
          || (explicitRequestTargetVisits > 0 && !requestStillTargetsCurrentGame())) {
        requestDispatchFailed = true;
        return;
      }
      if (queueRequest(position, maxVisits, includeOwnership) < 0) return;
    }
    if (useRemoteCompute) startQueuedRemoteGtpBatch();
  }

  private boolean usesLocalWholeGameJson() {
    return explicitRequestTargetVisits > 0 && isLocalWholeGameJsonWorker();
  }

  private boolean isLocalWholeGameJsonWorker() {
    return workload == Workload.WHOLE_GAME
        && !isAutomaticBackgroundTask()
        && !useRemoteCompute
        && sharedForegroundEngine == null
        && !EngineThreadPolicy.isRemoteManaged(engineCommand, useJavaSSH);
  }

  /**
   * Asks one launch, by behavior and never by name or version, whether it reuses the search tree
   * across a turn group. Engines without the fork extension ignore the request field, so only
   * finals that carry the reuse counters, with no warning for the probe, count as support.
   */
  static final class TurnReuseProbe {
    static final String ID = "kg-turn-reuse-probe";
    private static final List<Integer> TURNS = List.of(0, 1);
    private final CompletableFuture<Boolean> supported = new CompletableFuture<>();
    private final AtomicBoolean sent = new AtomicBoolean();
    private final Set<Integer> pendingTurns = new LinkedHashSet<>(TURNS);

    TurnReuseProbe() {}

    static JSONObject request() {
      String move =
          Board.convertCoordinatesToName(Board.boardWidth / 2, Board.boardHeight / 2);
      return new JSONObject()
          .put("id", ID)
          .put("boardXSize", Board.boardWidth)
          .put("boardYSize", Board.boardHeight)
          .put("rules", "tromp-taylor")
          .put("komi", 7.5)
          .put("moves", new JSONArray().put(new JSONArray().put("B").put(move)))
          .put("analyzeTurns", new JSONArray(TURNS))
          .put("maxVisits", 2)
          .put("reuseTurnGroupSize", 2)
          .put("overrideSettings", new JSONObject().put("ignorePreRootHistory", false));
    }

    boolean supported() {
      return !supported.isCompletedExceptionally() && supported.getNow(false);
    }

    /** The reader holds the engine monitor, so replies arrive one at a time. */
    void accept(JSONObject response) {
      if (supported.isDone()) return;
      KataGoAnalysisResponse.Kind kind;
      try {
        kind = KataGoAnalysisResponse.kind(response);
      } catch (JSONException malformed) {
        resolve(false, "malformed reply");
        return;
      }
      if (kind == KataGoAnalysisResponse.Kind.ACTION
          || kind == KataGoAnalysisResponse.Kind.PARTIAL) {
        return;
      }
      if (kind == KataGoAnalysisResponse.Kind.FINAL) {
        if (!(response.opt("turnNumber") instanceof Integer turn) || !TURNS.contains(turn)) {
          resolve(false, "invalid probe turn");
          return;
        }
        if (!pendingTurns.remove(turn)) return;
      }
      JSONObject rootInfo = response.optJSONObject("rootInfo");
      if (kind != KataGoAnalysisResponse.Kind.FINAL
          || rootInfo == null
          || !(rootInfo.opt("retainedVisits") instanceof Integer)
          || !(rootInfo.opt("newPlayouts") instanceof Integer)) {
        // Older engines warn about the unused field; a capable engine warns when its own
        // configuration forces independent searches. Either way this launch does not reuse.
        resolve(
            false,
            switch (kind) {
              case WARNING -> "the engine answered with a warning";
              case ERROR -> "the engine answered with an error";
              case NO_RESULTS -> "the engine returned no results";
              default -> "no reuse counters";
            });
        return;
      }
      if (pendingTurns.isEmpty()) resolve(true, "both turns reported reuse counters");
    }

    void resolve(boolean value, String reason) {
      if (supported.complete(value)) {
        LOG.info("Whole-game turn-group tree reuse {}: {}", value ? "enabled" : "disabled", reason);
      }
    }

    /** Only an outstanding probe fails: an answer already given stands. */
    void fail() {
      if (sent.get()) supported.completeExceptionally(new IllegalStateException("unanswered"));
    }
  }

  /**
   * Blocks the caller, which is the session's dispatcher and never the reader, until this launch
   * has answered the reuse probe. An engine that is still loading answers it when it would answer
   * the stage.
   */
  private boolean awaitTurnReuseProbe() {
    TurnReuseProbe probe = turnReuseProbe;
    if (probe == null) return true;
    if (probe.sent.compareAndSet(false, true)) {
      if (!sendCommand(TurnReuseProbe.request().toString())) {
        probe.resolve(false, "probe was not sent");
      }
    }
    while (isLoaded && !shutdownRequested) {
      try {
        probe.supported.get(50, TimeUnit.MILLISECONDS);
        return true;
      } catch (TimeoutException stillLoading) {
        // Poll the flags above: EOF and cancellation do not answer the probe.
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return false;
      } catch (ExecutionException failedLaunch) {
        return false;
      }
    }
    return false;
  }

  /** One wire id owns a bounded interval of local turn numbers, each with its own result slot. */
  private static final class LocalJsonTurns {
    private final int firstTurn;
    private final int lastTurn;
    private final Map<Integer, Integer> pending = new HashMap<>();

    LocalJsonTurns(JSONObject request, int firstId, int count) {
      lastTurn = request.getJSONArray("moves").length();
      firstTurn = lastTurn - count + 1;
      JSONArray turns = new JSONArray();
      for (int i = 0; i < count; i++) {
        turns.put(firstTurn + i);
        pending.put(firstTurn + i, firstId + i);
      }
      request.put("analyzeTurns", turns);
    }
  }

  private void dispatchLocalJsonTurns(
      List<RequestPosition> positions, int maxVisits, boolean includeOwnership) {
    localJsonTurns = new ConcurrentHashMap<>();
    // Preserve total progress, even if the reader replies before the next write.
    int baseId = globalID;
    for (var position : positions) analyzeMap.put(globalID++, position);
    // Sample once so that every request of a stage uses the same NN history setting.
    var probe = turnReuseProbe;
    boolean turnReuse = probe != null && probe.supported();
    int chainLimit =
        Math.min(LOCAL_JSON_GROUP_LIMIT, positions.size() / LOCAL_JSON_REUSE_MIN_CHAINS);
    for (int start = 0; start < positions.size(); ) {
      int end = start + 1;
      while (end < positions.size()
          && end - start < LOCAL_JSON_GROUP_LIMIT
          && canAppendLocalTurn(positions.get(end - 1), positions.get(end))) {
        end++;
      }
      if (requestDispatchFailed
          || !requestStillTargetsCurrentGame()
          || positions.subList(start, end).stream().anyMatch(p -> !stillOwnsPosition(p))) {
        requestDispatchFailed = true;
        return;
      }
      // Serialize only the longest replay. Earlier targets are exact prefixes of this same path.
      int id = baseId + start;
      var tail = positions.get(end - 1);
      var request = jsonRequest(tail, id, maxVisits, includeOwnership);
      if (turnReuse) {
        // The engine reuses a tree only when the NN history does not change as the root moves.
        request.getJSONObject("overrideSettings").put("ignorePreRootHistory", false);
        int chain = Math.min(end - start, chainLimit);
        if (chain > 1) request.put("reuseTurnGroupSize", chain);
      }
      if (!sendJsonRequest(request, tail, id, end - start)) return;
      start = end;
    }
  }

  private static boolean canAppendLocalTurn(RequestPosition previous, RequestPosition next) {
    // A turn-zero query can have a different initialPlayer from its descendants. Also split at
    // saved gaps, siblings, setup edits and out-of-turn moves; moveNumber is not a replay index.
    if (previous.anchor() != next.anchor()
        || previous.node() == previous.anchor()
        || previous.node().previous().isEmpty()
        || !isRealHistoryAction(previous.data())
        || next.node().previous().orElse(null) != previous.node()
        || !isRealHistoryAction(next.data())
        || previous.data().blackToPlay != next.data().lastMoveColor.isBlack()) {
      return false;
    }
    if (next.data().isPassNode()) return true;
    // KataGo rejects the entire line for an illegal continuation. Do not fold such a suffix
    // into an earlier position that was independently playable.
    int[] move = next.data().lastMove.orElseThrow();
    if (!Board.isValid(move)) return false;
    int point = Board.getIndex(move[0], move[1]);
    return previous.data().stones[point].isEmpty()
        && next.data().stones[point] == next.data().lastMoveColor;
  }

  private int queueRequest(RequestPosition position, int maxVisits, boolean includeOwnership) {
    if (useRemoteCompute) {
      return enqueueRemoteGtpRequest(position, maxVisits, buildRemoteGtpSetupCommands(position));
    }
    int requestId = globalID++;
    JSONObject request = jsonRequest(position, requestId, maxVisits, includeOwnership);
    analyzeMap.put(requestId, position);
    if (sendJsonRequest(request, position, requestId, 1)) return requestId;
    analyzeMap.remove(requestId);
    requestProvenance().remove(requestId);
    return -1;
  }

  private JSONObject jsonRequest(
      RequestPosition position, int requestId, int maxVisits, boolean includeOwnership) {
    JSONObject request = new JSONObject();
    request.put("id", String.valueOf(requestId));
    request.put("maxVisits", maxVisits);
    request.put("includePVVisits", Lizzie.config.showPvVisits);
    request.put("includeOwnership", includeOwnership);
    request.put("includeMovesOwnership", includeOwnership && Lizzie.config.useMovesOwnership);
    AnalysisRequestBuilder.addAnalysisPosition(request, position.node(), position.anchor());
    request.put("rules", position.rules().value());
    request.put(
        "komi",
        explicitRequestTargetVisits > 0 && !Double.isNaN(requestKomi)
            ? requestKomi
            : Lizzie.board.getHistory().getGameInfo().getKomi());
    request.put(
        "boardXSize",
        explicitRequestTargetVisits > 0 && requestBoardWidth > 0
            ? requestBoardWidth
            : Board.boardWidth);
    request.put(
        "boardYSize",
        explicitRequestTargetVisits > 0 && requestBoardHeight > 0
            ? requestBoardHeight
            : Board.boardHeight);
    return request;
  }

  private boolean sendJsonRequest(
      JSONObject request, RequestPosition position, int requestId, int count) {
    if (shutdownRequested || requestDispatchFailed) {
      requestDispatchFailed = true;
      return false;
    }
    var provenance =
        captureRequestProvenance(request.get("rules").toString(), request.getDouble("komi"));
    for (int offset = 0; offset < count; offset++) {
      requestProvenance().put(requestId + offset, provenance);
    }
    var groups = localJsonTurns;
    if (groups != null) groups.put(requestId, new LocalJsonTurns(request, requestId, count));
    protectOutputBeforeSending(position.rules());
    if (!shutdownRequested
        && !requestDispatchFailed
        && sendCommand(request.toString())
        && !requestDispatchFailed) {
      return true;
    }
    requestDispatchFailed = true;
    return false;
  }

  static boolean isUnplayableAnchor(BoardHistoryNode anchor) {
    BoardHistoryNode initial = resolveInitialStateAnchor(anchor);
    if (initial != null) {
      return EngineSetup.hasGroupWithoutLiberty(initial.getData().stones, Board.boardWidth, Board.boardHeight);
    }
    if (!Lizzie.board.hasStartStone) return false;
    EngineSetup setup = new EngineSetup(Board.boardWidth, Board.boardHeight);
    for (Movelist move : Lizzie.board.startStonelist) {
      if (!move.ispass && !setup.add(move.x, move.y, move.isblack)) return true;
    }
    return setup.hasGroupWithoutLiberty();
  }

  private static List<BoardHistoryNode> selectMainlineNodes(MainlineSelector selector) {
    List<BoardHistoryNode> selectedNodes = new ArrayList<BoardHistoryNode>();
    BoardHistoryNode node = firstHistoryActionNode(Lizzie.board.getHistory().getStart());
    int moveNum = 1;
    while (node != null) {
      if (selector.shouldAnalyze(node, moveNum)) {
        selectedNodes.add(node);
      }
      node = nextHistoryActionNode(node);
      moveNum++;
    }
    return selectedNodes;
  }

  private void dispatchMainlineRequests(
      List<BoardHistoryNode> nodes,
      int targetVisits,
      boolean includeOwnership,
      SharedGtpOrder sharedGtpOrder) {
    if (useRemoteCompute) {
      enqueueRemoteGtpRequests(orderRemoteGtpMainlineNodes(nodes, sharedGtpOrder), targetVisits);
    } else {
      dispatchPositionBatch(nodes, targetVisits, includeOwnership);
    }
  }

  private void enqueueRemoteGtpRequests(List<BoardHistoryNode> orderedNodes, int targetVisits) {
    RequestPosition previous = null;
    RequestRules rules = selectedRequestRules();
    boolean jsonPosition = usesJsonAnalysisPosition();
    for (BoardHistoryNode selectedNode : orderedNodes) {
      BoardData data = selectedNode.getData();
      if (!requestStillTargetsCurrentGame() || (previous != null && !stillOwnsPosition(previous))) {
        requestDispatchFailed = true;
        return;
      }
      RequestPosition position;
      // A turn-zero JSON query is specific to its selected node. Its child needs real history again.
      boolean restart = previous == null || (jsonPosition
          && (needsJsonTurnSnapshot(selectedNode) || needsJsonTurnSnapshot(previous.node())));
      List<String> commands =
          restart ? null : buildRemoteGtpIncrementalCommands(previous.node(), selectedNode);
      if (commands == null) {
        position = prepareRequestPosition(selectedNode, rules);
        if (position == null) return;
        commands = buildRemoteGtpSetupCommands(position);
      } else {
        var scoring = previous.scoring().afterReplay(previous.node(), selectedNode);
        position = new RequestPosition(selectedNode, data, previous.anchor(), previous.rules(), scoring);
      }
      captureRequestPosition(selectedNode);
      enqueueRemoteGtpRequest(position, Math.max(1, targetVisits), commands);
      previous = position;
    }
    startQueuedRemoteGtpBatch();
  }

  private void startQueuedRemoteGtpBatch() {
    if (requestDispatchFailed) return;
    if (shutdownRequested
        || (!remoteGtpQueue().isEmpty() && !startNextRemoteGtpJob())) {
      requestDispatchFailed = true;
    }
  }

  private List<BoardHistoryNode> orderRemoteGtpMainlineNodes(
      List<BoardHistoryNode> selectedNodes, SharedGtpOrder sharedGtpOrder) {
    if (!silentProgress
        || selectedNodes.size() < REMOTE_GTP_OVERVIEW_THRESHOLD
        || (sharedGtpOrder == SharedGtpOrder.MAINLINE
            && usesSharedForegroundEngine()
            && !usesJsonAnalysisPosition())) {
      return selectedNodes;
    }
    Set<BoardHistoryNode> ordered = new LinkedHashSet<BoardHistoryNode>();
    for (int i = 0; i < selectedNodes.size(); i++) {
      int oneBasedIndex = i + 1;
      if (i == 0
          || i == selectedNodes.size() - 1
          || oneBasedIndex % REMOTE_GTP_OVERVIEW_STRIDE == 0) {
        ordered.add(selectedNodes.get(i));
      }
    }
    ordered.addAll(selectedNodes);
    return new ArrayList<BoardHistoryNode>(ordered);
  }

  private int enqueueRemoteGtpRequest(
      RequestPosition position, int targetVisits, List<String> commands) {
    int requestId = globalID++;
    analyzeMap.put(requestId, position);
    remoteGtpQueue()
        .addLast(
            new RemoteGtpAnalyzeJob(
                requestId,
                Math.max(1, targetVisits),
                commands,
                position.rules().value().toString(),
                position.scoring(),
                explicitRequestTargetVisits > 0 && !Double.isNaN(requestKomi)
                    ? requestKomi
                    : Lizzie.board.getHistory().getGameInfo().getKomi()));
    return requestId;
  }

  private synchronized boolean startNextRemoteGtpJob() {
    if (shutdownRequested
        || (selectedCurrentEngine != null && !selectedCurrentEngine.matchesCurrentEngine())) {
      requestDispatchFailed = true;
      return false;
    }
    if (remoteGtpActiveJob != null || remoteGtpWaitingForStopAck) {
      return true;
    }
    if (sharedForegroundEngine != null && !sharedForegroundLeaseActive) {
      return beginSharedForegroundLease();
    }
    if (sharedForegroundEngine != null && remoteGtpExpectedRulesCommandId > 0) {
      return true;
    }
    RemoteGtpAnalyzeJob job = remoteGtpQueue().pollFirst();
    if (job == null) {
      return true;
    }
    RequestPosition position = analyzeMap.get(job.id);
    if (position == null || !stillOwnsPosition(position) || !requestStillTargetsCurrentGame()) return false;
    remoteGtpActiveJob = job;
    remoteGtpStopSent = false;
    remoteGtpAnalyzeResponseStarted = false;
    remoteGtpAnalyzeCompletionReceived = false;
    remoteGtpStopAckReceived = false;
    remoteGtpPendingCommands = new ArrayDeque<>(remoteGtpCommandsForSession(job.commands));
    protectOutputBeforeSending(position.rules());
    if (sendRemoteGtpCommands()) return true;
    remoteGtpActiveJob = null;
    remoteGtpExpectedAnalyzeCommandId = 0;
    resetRemoteGtpSetupState();
    requestProvenance().remove(job.id);
    return false;
  }

  /**
   * The job's commands as the session that receives them takes them. The job was built before its
   * session existed; only a foreground lease whose own reader advertised kg-set-player-to-move gets
   * that line. A dedicated transport never reads list_commands, so its bytes stay as they were.
   */
  private List<String> remoteGtpCommandsForSession(List<String> commands) {
    if (!commands.contains(REMOTE_GTP_WHITE_TO_MOVE)) return commands;
    Leelaz.ForegroundAnalysisLease lease = sharedForegroundLease;
    if (sharedForegroundEngine != null && lease != null && lease.supportsPlayerToMove()) {
      return commands;
    }
    List<String> withoutPlayerToMove = new ArrayList<>(commands);
    withoutPlayerToMove.remove(REMOTE_GTP_WHITE_TO_MOVE);
    return withoutPlayerToMove;
  }

  private boolean sendRemoteGtpCommands() {
    if (shutdownRequested) return false;
    // Pipeline a dedicated engine's ordered GTP writes to avoid a network round trip per move.
    // A shared foreground lease stages each mutation individually for safe handback on failure.
    if (remoteGtpPendingCommands.size() > 1) {
      do {
        String command = resolveSharedForegroundSetupCommand(remoteGtpPendingCommands.removeFirst());
        int id = nextRemoteGtpSetupCommandId();
        if (remoteGtpExpectedSetupCommandId == 0) remoteGtpExpectedSetupCommandId = id;
        remoteGtpLastSetupCommandId = id;
        long generation = remoteGtpAckGeneration;
        if (!sendCommand(id + " " + command)) return false;
        // A synchronous ACK can drain this queue and arm the next phase before the write returns.
        if (generation != remoteGtpAckGeneration) return true;
      } while (sharedForegroundEngine == null && remoteGtpPendingCommands.size() > 1);
      scheduleRemoteGtpSetupAckTimeout(remoteGtpExpectedSetupCommandId);
      return true;
    }
    String analyzeCommand = remoteGtpPendingCommands.removeFirst();
    remoteGtpPendingCommands = null;
    int commandId = nextRemoteGtpAnalyzeCommandId();
    remoteGtpExpectedAnalyzeCommandId = commandId;
    captureRemoteRequestProvenance(remoteGtpActiveJob);
    return sendCommand(commandId + " " + analyzeCommand);
  }

  private void captureRemoteRequestProvenance(RemoteGtpAnalyzeJob job) {
    if (job == null) return;
    String rules =
        CURRENT_FOREGROUND_RULES.equals(job.rules) ? sharedForegroundOriginalRules : job.rules;
    requestProvenance().put(job.id, captureRequestProvenance(rules, job.komi));
  }

  /** Records dispatched conditions and only producer details known for this worker's carrier. */
  private AnalysisProvenance captureRequestProvenance(String rules, double komi) {
    AnalysisProvenance source =
        sharedForegroundEngine == null ? null : sharedForegroundEngine.captureAnalysisProvenance();
    ReaderResources resources = readerResources;
    AnalysisModelIdentity.FilesIdentity files =
        resources == null || resources.modelIdentity == null
            ? AnalysisModelIdentity.UNKNOWN
            : resources.modelIdentity.snapshot();
    return new AnalysisProvenance(
        source == null ? "" : source.engineName(),
        source == null ? "" : source.engineVersion(),
        source == null ? files.modelName() : source.modelName(),
        source == null ? files.modelSha256() : source.modelSha256(),
        source == null ? files.configSha256() : source.configSha256(),
        rules,
        komi,
        source == null ? null : source.pda(),
        source == null ? null : source.wrn(),
        source == null ? "" : source.humanSLProfile());
  }

  private String resolveSharedForegroundSetupCommand(String command) {
    if (("kata-set-rules " + CURRENT_FOREGROUND_RULES).equals(command)) {
      return "kata-set-rules " + sharedForegroundOriginalRules;
    }
    return command;
  }

  private void scheduleRemoteGtpSetupAckTimeout(int commandId) {
    if (!waitingForRemoteGtpSetup(commandId)) return;
    scheduleRemoteGtpAckTimeout(
        REMOTE_GTP_SETUP_ACK_TIMEOUT_MILLIS,
        () -> {
          if (waitingForRemoteGtpSetup(commandId)) failRemoteGtpSetup();
        });
  }

  private boolean waitingForRemoteGtpSetup(int commandId) {
    return commandId > 0
        && (remoteGtpExpectedRulesCommandId == commandId || remoteGtpExpectedSetupCommandId == commandId);
  }

  private synchronized void scheduleRemoteGtpAckTimeout(long delayMillis, Runnable onTimeout) {
    if (shutdownRequested) return;
    cancelRemoteGtpAckTimeout();
    long generation = remoteGtpAckGeneration;
    if (remoteGtpAckTimeoutExecutor == null) {
      remoteGtpAckTimeoutExecutor =
          new ScheduledThreadPoolExecutor(
              1,
              task -> {
                Thread thread = new Thread(task, "remote-gtp-ack-watchdog");
                thread.setDaemon(true);
                return thread;
              });
      remoteGtpAckTimeoutExecutor.setRemoveOnCancelPolicy(true);
    }
    remoteGtpAckTimeout =
        remoteGtpAckTimeoutExecutor.schedule(
            () -> {
              synchronized (AnalysisEngine.this) {
                // cancel(false) cannot stop a callback already waiting for the reader's lock.
                if (generation != remoteGtpAckGeneration || shutdownRequested) return;
                remoteGtpAckTimeout = null;
                onTimeout.run();
              }
            },
            delayMillis,
            TimeUnit.MILLISECONDS);
  }

  private synchronized void cancelRemoteGtpAckTimeout() {
    remoteGtpAckGeneration++;
    if (remoteGtpAckTimeout != null) {
      remoteGtpAckTimeout.cancel(false);
      remoteGtpAckTimeout = null;
    }
  }

  private synchronized void shutdownRemoteGtpAckTimeoutExecutor() {
    cancelRemoteGtpAckTimeout();
    if (remoteGtpAckTimeoutExecutor != null) {
      remoteGtpAckTimeoutExecutor.shutdownNow();
      remoteGtpAckTimeoutExecutor = null;
    }
  }

  private boolean beginSharedForegroundRulesCapture() {
    int commandId = nextRemoteGtpSetupCommandId();
    remoteGtpExpectedRulesCommandId = commandId;
    if (!sendCommand(commandId + " kata-get-rules")) {
      remoteGtpExpectedRulesCommandId = 0;
      return false;
    }
    scheduleRemoteGtpSetupAckTimeout(commandId);
    return true;
  }

  private synchronized boolean beginSharedForegroundLease() {
    if (shutdownRequested
        || (selectedCurrentEngine != null && !selectedCurrentEngine.matchesCurrentEngine())) {
      return false;
    }
    if (sharedForegroundLeaseActive || sharedForegroundLeaseStarting) {
      return true;
    }
    if (sharedForegroundEngine == null
        || !sharedForegroundEngine.isLoaded()
        || !sharedForegroundEngine.isStarted()) {
      return false;
    }
    sharedForegroundLeaseStarting = true;
    Leelaz.ForegroundAnalysisLeaseAcquisition acquisition =
        sharedForegroundEngine.acquireForegroundAnalysisLease(
            this::parseLine,
            lease -> {
              synchronized (AnalysisEngine.this) {
                if (sharedForegroundLease != lease || !sharedForegroundLeaseStarting) {
                  return;
                }
                sharedForegroundLeaseStarting = false;
                sharedForegroundLeaseActive = true;
                if (!beginSharedForegroundRulesCapture()) {
                  requestDispatchFailed = true;
                  finishFailedRequestDispatch(!silentProgress);
                }
              }
            },
            lease -> {
              synchronized (AnalysisEngine.this) {
                if (sharedForegroundLease != lease) {
                  return;
                }
                sharedForegroundLeaseStarting = false;
                sharedForegroundLeaseActive = false;
                sharedForegroundLease = null;
                requestDispatchFailed = true;
                finishFailedRequestDispatch(!silentProgress);
              }
            },
            shouldReportSharedForegroundRestoreFailure(purpose()));
    Leelaz.ExclusiveGtpLeaseAvailability availability = acquisition.availability();
    sharedForegroundLease = acquisition.lease();
    foregroundLeaseAvailability = availability;
    if (availability != Leelaz.ExclusiveGtpLeaseAvailability.AVAILABLE) {
      sharedForegroundLeaseStarting = false;
      sharedForegroundLease = null;
    }
    return availability == Leelaz.ExclusiveGtpLeaseAvailability.AVAILABLE;
  }

  static boolean shouldReportSharedForegroundRestoreFailure(
      AnalysisResourceCoordinator.Purpose purpose) {
    return purpose != AnalysisResourceCoordinator.Purpose.AUTO_QUICK_ANALYSIS;
  }

  private synchronized void releaseSharedForegroundLease() {
    releaseSharedForegroundLease(null);
  }

  private synchronized boolean releaseSharedForegroundLease(Runnable afterRestore) {
    return releaseSharedForegroundLease(afterRestore, null);
  }

  private synchronized boolean releaseSharedForegroundLease(
      Runnable afterRestore, Runnable afterRestoreFailure) {
    if (sharedForegroundRestoreInProgress) {
      sharedForegroundRestoreCompletion =
          chainCallbacks(sharedForegroundRestoreCompletion, afterRestore);
      sharedForegroundRestoreFailure =
          chainCallbacks(sharedForegroundRestoreFailure, afterRestoreFailure);
      return true;
    }
    Leelaz.ForegroundAnalysisLease lease = sharedForegroundLease;
    sharedForegroundLeaseStarting = false;
    sharedForegroundLeaseActive = false;
    sharedForegroundLease = null;
    if (lease == null) {
      return false;
    }
    sharedForegroundRestoreInProgress = true;
    sharedForegroundRestoreCompletion = afterRestore;
    sharedForegroundRestoreFailure = afterRestoreFailure;
    boolean restorePending =
        lease.release(
            () -> finishTrackedSharedForegroundRestore(true),
            () -> finishTrackedSharedForegroundRestore(false));
    if (!restorePending && sharedForegroundRestoreInProgress) {
      sharedForegroundRestoreInProgress = false;
      sharedForegroundRestoreCompletion = null;
      sharedForegroundRestoreFailure = null;
    }
    return restorePending;
  }

  private void finishTrackedSharedForegroundRestore(boolean successful) {
    Runnable callback;
    synchronized (this) {
      if (!sharedForegroundRestoreInProgress) {
        return;
      }
      foregroundRestoreResult =
          successful ? ForegroundRestoreResult.SUCCEEDED : ForegroundRestoreResult.FAILED;
      callback = successful ? sharedForegroundRestoreCompletion : sharedForegroundRestoreFailure;
      sharedForegroundRestoreInProgress = false;
      sharedForegroundRestoreCompletion = null;
      sharedForegroundRestoreFailure = null;
    }
    if (callback != null) {
      callback.run();
    }
  }

  private synchronized void finishSharedForegroundRestoreFailure() {
    requestDispatchFailed = true;
    finishFailedRequestDispatch(!silentProgress);
  }

  private List<String> buildRemoteGtpSetupCommands(RequestPosition request) {
    BoardHistoryNode analyzeNode = request.node();
    BoardHistoryNode snapshotAnchor = request.anchor();
    List<String> commands = new ArrayList<String>();
    int boardWidth =
        explicitRequestTargetVisits > 0 && requestBoardWidth > 0
            ? requestBoardWidth
            : Board.boardWidth;
    int boardHeight =
        explicitRequestTargetVisits > 0 && requestBoardHeight > 0
            ? requestBoardHeight
            : Board.boardHeight;
    double komi =
        explicitRequestTargetVisits > 0 && !Double.isNaN(requestKomi)
            ? requestKomi
            : Lizzie.board.getHistory().getGameInfo().getKomi();
    if (boardWidth == boardHeight) {
      commands.add("boardsize " + boardWidth);
    } else {
      commands.add("rectangular_boardsize " + boardWidth + " " + boardHeight);
    }
    commands.add("komi " + komi);
    commands.add("kata-set-rules " + request.rules().value());
    BoardHistoryNode initialStateAnchor = resolveInitialStateAnchor(snapshotAnchor);
    StringBuilder position = new StringBuilder("set_position");
    for (String[] stone : collectInitialStones(initialStateAnchor)) {
      position.append(" ").append(stone[0]).append(" ").append(stone[1]);
    }
    commands.add(position.toString());
    // set_position leaves Black to play. Naming White before the moves keeps a first search in turn,
    // so the next node can reuse its tree. The turn is that of the position whose stones were sent.
    if ("W".equals(collectInitialPlayer(initialStateAnchor))) {
      commands.add(REMOTE_GTP_WHITE_TO_MOVE);
    }
    for (String[] move : collectHistoryActions(analyzeNode, snapshotAnchor)) {
      commands.add("play " + move[0] + " " + move[1]);
    }
    commands.add(buildRemoteGtpAnalyzeCommand(analyzeNode));
    return commands;
  }

  private List<String> buildRemoteGtpIncrementalCommands(
      BoardHistoryNode previousAnalyzedNode, BoardHistoryNode analyzeNode) {
    List<String> commands = collectRemoteGtpAdvanceCommands(previousAnalyzedNode, analyzeNode);
    if (commands == null) {
      return null;
    }
    commands.add(buildRemoteGtpAnalyzeCommand(analyzeNode));
    return commands;
  }

  private String buildRemoteGtpAnalyzeCommand(BoardHistoryNode analyzeNode) {
    String player = analyzeNode.getData().blackToPlay ? "B" : "W";
    String command = "kata-analyze " + player + " " + remoteGtpAnalyzeInterval();
    return silentProgress && !isBatchAnalysisMode()
        ? command + " maxmoves 1 rootInfo true"
        : command;
  }

  private static boolean isBatchAnalysisMode() {
    return Lizzie.frame != null && Lizzie.frame.isBatchAnalysisMode;
  }

  private List<String> collectRemoteGtpAdvanceCommands(
      BoardHistoryNode previousAnalyzedNode, BoardHistoryNode analyzeNode) {
    if (previousAnalyzedNode == null
        || analyzeNode == null
        || previousAnalyzedNode == analyzeNode) {
      return null;
    }
    List<String> commands = new ArrayList<String>();
    BoardHistoryNode current = previousAnalyzedNode;
    while (current != analyzeNode) {
      if (!current.next().isPresent()) {
        return null;
      }
      current = current.next().get();
      if (current.requiresEngineSnapshot()) {
        return null;
      }
      BoardData data = current.getData();
      if (data.isMoveNode()) {
        int[] move = data.lastMove.get();
        commands.add(
            "play "
                + (data.lastMoveColor.isBlack() ? "B" : "W")
                + " "
                + Board.convertCoordinatesToName(move[0], move[1]));
      } else if (data.isPassNode() && !data.dummy) {
        commands.add("play " + (data.lastMoveColor.isBlack() ? "B" : "W") + " pass");
      }
    }
    return commands;
  }

  private int remoteGtpAnalyzeInterval() {
    if (silentProgress) {
      return REMOTE_GTP_SILENT_INTERVAL_CENTISEC;
    }
    int interval = Lizzie.config == null ? 50 : Lizzie.config.analyzeUpdateIntervalCentisec;
    return interval > 0 ? interval : 50;
  }

  private RequestRules resolveAnalysisRules() {
    Config config = Lizzie.config;
    if (selectedCurrentEngine != null
        || (sharedForegroundEngine != null && config != null && config.analysisUseCurrentRules)) {
      return new RequestRules(CURRENT_FOREGROUND_RULES, false);
    }
    return RequestRules.fromConfig(config, useRemoteCompute);
  }

  static String currentAnalysisRulesSignature() {
    Config config = Lizzie.config;
    if (config == null) {
      return "";
    }
    return config.analysisUseCurrentRules
        + "\u001f"
        + String.valueOf(config.analysisSpecificRules)
        + "\u001f"
        + String.valueOf(config.currentRulesReadback().line())
        + "\u001f"
        + config.autoLoadKataRules
        + "\u001f"
        + String.valueOf(config.kataRules);
  }

  private ArrayDeque<RemoteGtpAnalyzeJob> remoteGtpQueue() {
    if (remoteGtpQueue == null) {
      remoteGtpQueue = new ArrayDeque<RemoteGtpAnalyzeJob>();
    }
    return remoteGtpQueue;
  }

  private synchronized void resetRemoteGtpSetupState() {
    remoteGtpExpectedRulesCommandId = 0;
    remoteGtpExpectedSetupCommandId = 0;
    cancelRemoteGtpAckTimeout();
    remoteGtpPendingCommands = null;
    sharedForegroundOriginalRules = null;
  }

  private static BoardHistoryNode firstHistoryActionNode(BoardHistoryNode node) {
    if (isRealHistoryAction(node.getData())) {
      return node;
    }
    return nextHistoryActionNode(node);
  }

  private static BoardHistoryNode nextHistoryActionNode(BoardHistoryNode node) {
    BoardHistoryNode current = node;
    while (current.next().isPresent()) {
      current = current.next().get();
      if (isRealHistoryAction(current.getData())) {
        return current;
      }
    }
    return null;
  }

  private static boolean isRealHistoryAction(BoardData data) {
    return data != null && (data.isMoveNode() || (data.isPassNode() && !data.dummy));
  }

  static BoardHistoryNode jsonAnalysisAnchor(BoardHistoryNode target) {
    return needsJsonTurnSnapshot(target) ? target : target.findEngineSnapshotAnchor();
  }

  private static boolean needsJsonTurnSnapshot(BoardHistoryNode target) {
    for (BoardHistoryNode node = target; node.previous().isPresent() && !node.requiresEngineSnapshot();
        node = node.previous().get()) {
      BoardData data = node.getData();
      if (isRealHistoryAction(data)) {
        // KataGo analyzes the opponent of the last replayed move, even if the next move
        // has the same color. Only the selected position needs to restart at turn zero.
        return data.lastMoveColor.isBlack() == target.getData().blackToPlay;
      }
    }
    return false;
  }

  private static boolean shouldAnalyzeTurn(int moveNum, int startMove, int endMove) {
    boolean withinStart = startMove < 0 || moveNum >= startMove;
    boolean withinEnd = endMove < 0 || moveNum < endMove;
    return withinStart && withinEnd;
  }

  static BoardHistoryNode resolveInitialStateAnchor(BoardHistoryNode snapshotAnchor) {
    if (snapshotAnchor == null) {
      return null;
    }
    if (!Lizzie.board.hasStartStone || snapshotAnchor.previous().isPresent()) {
      return snapshotAnchor;
    }
    BoardData data = snapshotAnchor.getData();
    if (data.moveNumber > 0 || data.lastMove.isPresent()) {
      return snapshotAnchor;
    }
    for (Stone stone : data.stones) {
      if (stone.isBlack() || stone.isWhite()) {
        return snapshotAnchor;
      }
    }
    return null;
  }

  static ArrayList<String[]> collectInitialStones(BoardHistoryNode initialStateAnchor) {
    if (initialStateAnchor != null) {
      return collectSnapshotAnchorStones(initialStateAnchor.getData().stones);
    }
    if (Lizzie.board.hasStartStone) {
      return collectConfiguredStartStones();
    }
    return new ArrayList<String[]>();
  }

  private static ArrayList<String[]> collectConfiguredStartStones() {
    ArrayList<String[]> initialStoneList = new ArrayList<String[]>();
    for (Movelist mv : Lizzie.board.startStonelist) {
      if (!mv.ispass) {
        initialStoneList.add(
            new String[] {mv.isblack ? "B" : "W", Board.convertCoordinatesToName(mv.x, mv.y)});
      }
    }
    return initialStoneList;
  }

  private static ArrayList<String[]> collectSnapshotAnchorStones(Stone[] stones) {
    ArrayList<String[]> initialStoneList = new ArrayList<String[]>();
    for (int y = 0; y < Board.boardHeight; y++) {
      for (int x = 0; x < Board.boardWidth; x++) {
        Stone stone = stones[Board.getIndex(x, y)];
        if (stone.isBlack() || stone.isWhite()) {
          initialStoneList.add(
              new String[] {stone.isBlack() ? "B" : "W", Board.convertCoordinatesToName(x, y)});
        }
      }
    }
    return initialStoneList;
  }

  static String collectInitialPlayer(BoardHistoryNode initialStateAnchor) {
    if (initialStateAnchor != null) {
      return initialStateAnchor.getData().blackToPlay ? "B" : "W";
    }
    if (Lizzie.board.hasStartStone) {
      BoardHistoryNode root = Lizzie.board.getHistory().getStart();
      return root.getData().blackToPlay ? "B" : "W";
    }
    return null;
  }

  static ArrayList<String[]> collectHistoryActions(
      BoardHistoryNode analyzeNode, BoardHistoryNode snapshotAnchor) {
    ArrayList<String[]> reversedMoves = new ArrayList<String[]>();
    BoardHistoryNode node = analyzeNode;
    while (node != snapshotAnchor && node.previous().isPresent()) {
      if (node.getData().isMoveNode()) {
        int[] move = node.getData().lastMove.get();
        reversedMoves.add(
            new String[] {
              node.getData().lastMoveColor.isBlack() ? "B" : "W",
              Board.convertCoordinatesToName(move[0], move[1])
            });
      } else if (node.getData().isPassNode() && !node.getData().dummy) {
        reversedMoves.add(
            new String[] {node.getData().lastMoveColor.isBlack() ? "B" : "W", "pass"});
      }
      node = node.previous().get();
    }
    ArrayList<String[]> moveList = new ArrayList<String[]>();
    for (int i = reversedMoves.size() - 1; i >= 0; i--) {
      moveList.add(reversedMoves.get(i));
    }
    return moveList;
  }

  private static boolean shouldAnalyzeBranchNode(BoardHistoryNode node) {
    BoardData data = node == null ? null : node.getData();
    return isRealHistoryAction(data) && shouldAnalyzeNode(node, targetAnalysisVisits());
  }

  private static boolean shouldAnalyzeNode(BoardHistoryNode node, int targetVisits) {
    BoardData data = node == null ? null : node.getData();
    return isRealHistoryAction(data)
        && (Lizzie.config.analysisAlwaysOverride || data.hasRestrictedPrimaryAnalysis()
            || data.getPlayouts() < targetVisits);
  }

  private static boolean shouldAnalyzeMissingNode(BoardHistoryNode node) {
    BoardData data = node == null ? null : node.getData();
    return isRealHistoryAction(data)
        && (data.hasRestrictedPrimaryAnalysis() || !data.hasDisplayablePrimaryAnalysis());
  }

  public static int targetAnalysisVisits() {
    return isBatchAnalysisMode()
        ? Math.max(2, Lizzie.config.batchAnalysisPlayouts)
        : Lizzie.config.analysisMaxVisits + 1;
  }

  private int targetAnalysisVisitsForCurrentRequest(boolean showProgressDialog) {
    int targetVisits = targetAnalysisVisits();
    if (useRemoteCompute && !showProgressDialog && !isBatchAnalysisMode()) {
      return REMOTE_GTP_SILENT_MAX_VISITS;
    }
    return targetVisits;
  }

  public boolean matchesCurrentAnalysisBackend() {
    if (dedicatedLightweightQuickModel) {
      return KataGoAutoSetupHelper.resolveQuickAnalysisEngineCommand()
          .map(String::trim)
          .filter(dedicatedLightweightQuickModelCommand::equals)
          .isPresent();
    }
    if (sharedForegroundEngine != null) {
      boolean automaticReuseStillMatches =
          automaticPrimaryForegroundReuse
              && Lizzie.leelaz != null
              && automaticPrimaryForegroundCommand != null
              && automaticPrimaryForegroundCommand.equals(Lizzie.leelaz.engineCommand());
      return (Lizzie.config.analysisReuseCurrentEngine || automaticReuseStillMatches)
          && sharedForegroundEngine == Lizzie.leelaz;
    }
    if (Lizzie.config.analysisReuseCurrentEngine) {
      return false;
    }
    return useRemoteCompute
        == RemoteComputeConfig.isRemoteComputeEngineCommand(
            resolveConfiguredAnalysisEngineCommand(null));
  }

  public boolean usesSharedForegroundEngine() {
    return sharedForegroundEngine != null;
  }

  public boolean usesAutomaticPrimaryForegroundReuse() {
    return automaticPrimaryForegroundReuse;
  }

  /** This worker cannot be transferred to user-started analysis, which must diagnose its command. */
  public boolean usesMissingAnalysisEngineFallback() {
    return missingAnalysisEngineFallback;
  }

  public AnalysisResourceCoordinator.Purpose purpose() {
    return purpose == null ? AnalysisResourceCoordinator.Purpose.OTHER : purpose;
  }

  public boolean isAutomaticBackgroundTask() {
    return purpose() == AnalysisResourceCoordinator.Purpose.AUTO_QUICK_ANALYSIS;
  }

  public boolean usesDedicatedLightweightQuickModel() {
    return dedicatedLightweightQuickModel;
  }

  public boolean isLocalDedicatedProcess() {
    return sharedForegroundEngine == null
        && !useJavaSSH
        && !useRemoteCompute
        && process != null
        && process.isAlive();
  }

  /** Closes request admission immediately without waiting for background dispatch or handback. */
  public void requestShutdown() {
    shutdownRequested = true;
  }

  public void shutdown() {
    requestShutdown();
    isNormalEnd = true;
    isLoaded = false;
    AnalysisResourceCoordinator.processStopped(this, purpose, process);
    closeReaderResources(false);
    shutdownRemoteGtpAckTimeoutExecutor();
    releaseSharedForegroundLease();
  }

  public boolean isRunning() {
    if (isNormalEnd || !isLoaded()) {
      return false;
    }
    if (useJavaSSH) {
      return !javaSSHClosed;
    }
    if (useRemoteCompute) {
      if (sharedForegroundEngine != null) {
        return sharedForegroundEngine.isLoaded() && sharedForegroundEngine.isStarted();
      }
      return remoteTransport != null && remoteTransport.isOpen();
    }
    return process != null && process.isAlive();
  }

  public boolean sendCommand(String command) {
    if (EngineObservation.engineDiagnosticsEnabled()) {
      AnalysisResourceCoordinator.commandSent(this, purpose, command, sharedDiagnosticVisibility());
    }
    if (sharedForegroundEngine != null) {
      return sharedForegroundEngine.sendExclusiveGtpCommand(command);
    }
    try {
      outputStream.write((command + "\n").getBytes());
      outputStream.flush();
      return true;
    } catch (Exception e) {
      reportResponseFailure("stdin", "io-error", e);
      return false;
    }
  }

  public synchronized boolean isAnalysisInProgress() {
    return analyzeMap.size() > 0 && responseCount < analyzeMap.size();
  }

  /** Includes requests that are still acquiring or restoring a shared foreground-engine lease. */
  public synchronized boolean hasRequestLifecycleInProgress() {
    return sharedForegroundLeaseStarting
        || sharedForegroundLeaseActive
        || sharedForegroundRestoreInProgress
        || isAnalysisInProgress();
  }

  /** Silent analysis is safe to pause and resume when the user explicitly changes engines. */
  public synchronized boolean isSilentAnalysisInProgress() {
    return isAnalysisInProgress() && silentProgress;
  }

  /** Receives request completion on the EDT after any foreground restore has settled. */
  public void setCompletionCallback(Consumer<ForegroundRestoreResult> completionCallback) {
    this.completionCallback = completionCallback;
  }

  /**
   * Receives request failure on the EDT, separately reporting whether foreground handback was safe.
   */
  public void setFailureCallback(Consumer<ForegroundRestoreResult> failureCallback) {
    this.failureCallback = failureCallback;
  }

  public void setProgressListener(ProgressListener progressListener) {
    this.progressListener = progressListener;
  }

  public void clearRequestCallbacks() {
    completionCallback = null;
    failureCallback = null;
    progressListener = null;
  }

  public void setKeepAliveAfterCurrentRequest(boolean keepAliveAfterCurrentRequest) {
    this.keepAliveAfterCurrentRequest = keepAliveAfterCurrentRequest;
  }

  private void runCompletionCallback() {
    Consumer<ForegroundRestoreResult> callback = completionCallback;
    clearRequestCallbacks();
    dispatchRequestCallback(callback);
  }

  private void dispatchRequestCallback(Consumer<ForegroundRestoreResult> callback) {
    ForegroundRestoreResult restore = foregroundRestoreResult;
    if (callback != null) {
      javax.swing.SwingUtilities.invokeLater(() -> callback.accept(restore));
    }
  }

  private void notifyProgress() {
    ProgressListener listener = progressListener;
    if (listener != null) {
      listener.onProgress(resultCount, analyzeMap.size());
    }
  }

  private boolean requestStillTargetsCurrentGame() {
    return !shutdownRequested
        && (selectedCurrentEngine == null || selectedCurrentEngine.matchesCurrentEngine())
        && (requestHistoryRoot == null
            || (Lizzie.board != null
                && Lizzie.board.getHistory() != null
                && Lizzie.board.getHistory().getStart() == requestHistoryRoot
                && requestHistoryRoot.getData() == requestRootData
                && (requestBoardWidth < 0 || Board.boardWidth == requestBoardWidth)
                && (requestBoardHeight < 0 || Board.boardHeight == requestBoardHeight)
                && (Double.isNaN(requestKomi)
                    || (Lizzie.board.getHistory().getGameInfo() != null
                        && Double.compare(
                                Lizzie.board.getHistory().getGameInfo().getKomi(), requestKomi)
                            == 0))
                && (requestRulesSignature == null
                    || requestRulesSignature.equals(currentAnalysisRulesSignature()))
                && requestPositionsStillMatch()));
  }

  private Map<BoardHistoryNode, WholeGameAnalysisPlan.PositionFingerprint>
      requestPositionFingerprints() {
    if (requestPositionFingerprints == null) {
      requestPositionFingerprints =
          new ConcurrentHashMap<
              BoardHistoryNode, WholeGameAnalysisPlan.PositionFingerprint>();
    }
    return requestPositionFingerprints;
  }

  private Map<Integer, AnalysisProvenance> requestProvenance() {
    if (requestProvenance == null) requestProvenance = new ConcurrentHashMap<>();
    return requestProvenance;
  }

  private boolean requestPositionsStillMatch() {
    for (Map.Entry<BoardHistoryNode, WholeGameAnalysisPlan.PositionFingerprint> entry :
        requestPositionFingerprints().entrySet()) {
      BoardHistoryNode node = entry.getKey();
      if (node == null || !entry.getValue().matches(node.getData())) {
        return false;
      }
    }
    return true;
  }

  private boolean canFinalizeCurrentRequest() {
    return requestDispatchComplete;
  }

  boolean supportsWholeGameOwnershipRequests() {
    return !useRemoteCompute;
  }

  public boolean isLoaded() {
    return isLoaded;
  }

  public Leelaz.ExclusiveGtpLeaseAvailability getForegroundLeaseAvailability() {
    return foregroundLeaseAvailability;
  }

  public boolean usesRemoteBackend() {
    if (sharedForegroundEngine != null) {
      return EngineThreadPolicy.isRemoteManaged(sharedForegroundEngine);
    }
    return useRemoteCompute || useJavaSSH;
  }

  private static final class RemoteGtpAnalyzeJob {
    private final int id;
    private final int targetVisits;
    private final List<String> commands;
    private final String rules;
    private final SnapshotScoring scoring;
    private final double komi;

    private RemoteGtpAnalyzeJob(
        int id,
        int targetVisits,
        List<String> commands,
        String rules,
        SnapshotScoring scoring,
        double komi) {
      this.id = id;
      this.targetVisits = targetVisits;
      this.commands = commands;
      this.rules = rules;
      this.scoring = scoring;
      this.komi = komi;
    }
  }

  /**
   * The root of one result. {@code winrate} (percent) and {@code scoreLead} are shown when
   * finite; the INT8 value check reads {@code checkedWinrate} and {@code checkedScoreLead}, NaN
   * when the result has none.
   */
  private record AnalysisRootInfo(
      int visits,
      double winrate,
      double scoreLead,
      double checkedWinrate,
      double checkedScoreLead) {
    /** A root that is shown as it is checked. */
    AnalysisRootInfo(int visits, double winrate, double scoreLead) {
      this(visits, winrate, scoreLead, winrate, scoreLead);
    }
  }

  /**
   * The root of a JSON result. It is shown from the moves, as before; its own winrate (0 to 1)
   * and score lead still go to the INT8 value check, so a broken root alone is caught.
   */
  private static AnalysisRootInfo jsonRootInfo(JSONObject rootInfo) {
    if (rootInfo == null || !rootInfo.has("visits")) return null;
    return new AnalysisRootInfo(
        rootInfo.getInt("visits"),
        Double.NaN,
        Double.NaN,
        rootInfo.optDouble("winrate", Double.NaN) * 100.0,
        rootInfo.optDouble("scoreLead", Double.NaN));
  }

  private interface MainlineSelector {
    boolean shouldAnalyze(BoardHistoryNode node, int moveNum);
  }
}
