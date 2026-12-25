package featurecat.lizzie.analysis;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.EngineFailedMessage;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.gui.RemoteEngineData;
import featurecat.lizzie.gui.SgfSaveCoordinator;
import featurecat.lizzie.gui.SgfSaveCoordinator.ContributionFile;
import featurecat.lizzie.logging.EngineBootstrapFacts;
import featurecat.lizzie.logging.EngineObservation;
import featurecat.lizzie.logging.ExportSanitizer;
import featurecat.lizzie.logging.SharedCommand;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.GameEditSnapshot;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.util.CommandLaunchHelper;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.OsPlatform;
import featurecat.lizzie.util.Utils;
import featurecat.lizzie.util.katago.tuning.WindowsCommandLine;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class ContributeEngine {
  private static final java.util.regex.Pattern STARTING_GAME =
      java.util.regex.Pattern.compile(
          "(?:\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}[^ ]*: )?Starting game \\d+.*");
  private static final org.slf4j.Logger LOG =
      org.slf4j.LoggerFactory.getLogger(ContributeEngine.class);
  private static final String SAVE_FAILURE = "Could not save contribution SGF";

  // KataGo ends rating records at the path and appends a status to training records.
  private static final java.util.regex.Pattern FINISHED_GAME_SGF =
      java.util.regex.Pattern.compile(
          "\\bFinished game \\d+ .*?\\bsgf (.+?\\.sgf)(?= and training data | since it's an empty game|$)");

  // A native open on a stalled shared mount can outlive cancellation. Reserve local workers
  // across launches. Each finished game's lookup can wait in its source queue until its deadline.
  private static final ThreadPoolExecutor SHARED_RESULT_READS = resultWorkers("shared");
  private static final ThreadPoolExecutor LOCAL_RESULT_READS = resultWorkers("local");

  private static ThreadPoolExecutor resultWorkers(String source) {
    return new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> {
      Thread worker = new Thread(task, "contribution-result-" + source);
      worker.setDaemon(true);
      return worker;
    });
  }

  private ArrayList<ContributeGameInfo> contributeGames;
  public int watchingGameIndex = -1;
  private GameEditSnapshot startupBoard;
  private Timer watchTimer;
  private BoardHistoryNode lastAutoPlayNode;
  private long lastAutoPlayNanos;
  private ContributeGameInfo currentWatchGame;
  private BoardHistoryList watchedHistory;
  private Map<ContributeGameInfo, PendingGameSave> pendingGameSaves;
  private CompletableFuture<Void> allGamesSave;

  private record GameSaveVersion(
      boolean complete, CompletableFuture<String> result,
      List<ContributeMoveInfo> initial, List<ContributeMoveInfo> moves, int moveCount) {
    // Appends change the count. Historical analysis and setup corrections publish new lists.
    static GameSaveVersion capture(ContributeGameInfo game, CompletableFuture<String> result) {
      return new GameSaveVersion(game.complete, result, game.initMoveList, game.moveList,
          game.moveList == null ? 0 : game.moveList.size());
    }

    boolean matches(ContributeGameInfo game) {
      return complete == game.complete
          && (game.pendingResult != null ? game.pendingResult == result
              : Objects.equals(result.getNow(null), game.gameResult))
          && initial == game.initMoveList && moves == game.moveList
          && (moves == null || moves.size() == moveCount);
    }
  }

  // EDT-owned across sessions. Include deferred watched histories until disk publication.
  private static final int MAX_WATCHED_CAPTURES = 16;
  private static final Set<CompletableFuture<Path>> watchedCaptures =
      new HashSet<>();

  private record SaveSource(BoardHistoryList displayed, CompletableFuture<String> result,
      ContributionFile replay) {}

  /** A queue reservation owns its position from request to publication, including deferred capture. */
  private final class PendingGameSave {
    final CompletableFuture<ContributionFile> file = new CompletableFuture<>();
    final CompletableFuture<Path> completion;
    GameSaveVersion version;
    SaveSource deferred;
    boolean sshSource;

    PendingGameSave(ContributeGameInfo game, LizzieFrame owner, String prefix,
        GameSaveVersion version) {
      this.version = version;
      Path directory = contributionSaveDirectory();
      sshSource = game.sshSource;
      completion = SgfSaveCoordinator.reserveContribution(prefix, file, () -> ownsSaveUi(owner),
          path -> {
            if (this.version.complete() && this.version.matches(game) && !game.hasPendingMoves()) {
              game.saved = true;
            }
          }, failure -> sharedVisibility(sshSource)
              .logFailure(LOG, SAVE_FAILURE, directory, failure));
    }
  }

  private boolean isNormalEnd = false;

  private String engineCommand;
  private final ScheduledExecutorService lifecycle =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread thread = new Thread(r, "contribution-lifecycle");
            thread.setDaemon(true);
            return thread;
          });
  private List<String> commands;

  private volatile EngineStartupDiagnostics.Attempt currentAttempt;
  private volatile Launch active;
  private volatile boolean stopped;
  private int launches;
  private final ExportSanitizer sanitizer = new ExportSanitizer();

  private enum Failure {
    OTHER,
    DISTRIBUTED_UNSUPPORTED,
    BUILD_REJECTED,
    CA_CERTIFICATES
  }

  private static final class Launch {
    final EngineStartupDiagnostics.Attempt diagnostic;
    final LocalEngineFailureOutput localFailureOutput;
    final File workingDirectory;
    // The two pipe readers can deliver a finish before the first move for its game.
    // Text-only launches never supply move records. Bound their unmatched IDs by KataGo's
    // maximum supported number of simultaneous contribution games.
    private static final int MAX_UNMATCHED_FINISHES = 16_000;
    final LinkedHashMap<String, String> finishesBeforeMoves = new LinkedHashMap<>();

    Process process;
    ContributeSSHController ssh;
    OutputStream stdin;
    final CompletableFuture<Void> inputReady = new CompletableFuture<>();
    private CompletableFuture<Void> controlTail = inputReady;
    boolean paused; // Owned by this launch's ordered control commands.
    volatile boolean slowQuitting;
    BufferedReader stdout;
    BufferedReader stderr;
    boolean stdoutEnded;
    boolean stderrEnded;
    boolean draining;
    volatile boolean terminal;
    boolean terminated;
    boolean presented;
    int pendingUi;
    Failure failure = Failure.OTHER;
    String error = "";

    Launch(EngineStartupDiagnostics.Attempt diagnostic, File workingDirectory) {
      this.workingDirectory = workingDirectory;
      this.diagnostic = diagnostic;
      localFailureOutput =
          diagnostic.isSsh() ? new LocalEngineFailureOutput(EngineCommandVisibility.VISIBLE) : null;
    }

    void rememberFinish(String id, String path) {
      finishesBeforeMoves.putIfAbsent(id, path);
      if (finishesBeforeMoves.size() > MAX_UNMATCHED_FINISHES) {
        finishesBeforeMoves.remove(finishesBeforeMoves.keySet().iterator().next());
      }
    }

    boolean sendControlCommand(String command) {
      if (stdin == null) return false;
      try {
        stdin.write((command + "\n").getBytes(StandardCharsets.UTF_8));
        stdin.flush();
        return true;
      } catch (IOException failure) {
        sharedVisibility(diagnostic.isSsh())
            .logFailure(LOG, "Could not send contribution " + command, failure);
        return false;
      }
    }

    CompletableFuture<String> readGameResult(String reportedPath) {
      if (ssh != null) return CompletableFuture.completedFuture("");
      var result = new CompletableFuture<String>();
      var workers = diagnostic.isSsh() ? SHARED_RESULT_READS : LOCAL_RESULT_READS;
      var read = new FutureTask<>(() -> {
        try {
          Path root = workingDirectory == null ? Path.of("") : workingDirectory.toPath();
          String sgf = diagnostic.isSsh() ? ContributionResultFile.readSharedPrefix(root, reportedPath)
              : ContributionResultFile.readLocalPrefix(root, reportedPath);
          result.complete(SGFParser.parseResult(sgf));
        } catch (NoSuchFileException absent) {
          result.complete("");
        } catch (IOException | RuntimeException | LinkageError failure) {
          result.completeExceptionally(failure);
        }
      }, null);
      workers.execute(read);
      return result.orTimeout(10, TimeUnit.SECONDS).exceptionally(failure -> {
        if (failure instanceof TimeoutException) {
          read.cancel(true);
          workers.remove(read);
        }
        sharedVisibility(diagnostic.isSsh())
            .logFailure(LOG, "Could not read contribution result", failure);
        return "";
      });
    }

    boolean permanent() {
      return failure == Failure.DISTRIBUTED_UNSUPPORTED || failure == Failure.BUILD_REJECTED;
    }
  }

  private boolean useJavaSSH = false;
  private String ip;
  private String port;
  private String userName;
  private String password;
  private boolean useKeyGen;
  private String keyGenPath;
  public boolean javaSSHClosed;
  private String timeStamp;
  private final boolean pureCommand =
      Lizzie.config.contributeUseCommand && Lizzie.config.contributeUsePureCommand;
  private boolean addCacerts = false;
  // private boolean useProcessHandler = false;
  private boolean getVersion = false;

  public volatile boolean paused;
  private long lastPauseResumeTime;

  public ContributeEngine() {
    RemoteEngineData remoteData = Utils.getContributeRemoteEngineData();
    this.useJavaSSH = usesJavaSsh(Lizzie.config, remoteData);
    engineCommand = startCommand(Lizzie.config, remoteData, OsPlatform.isWindows());
    this.ip = remoteData.ip;
    this.port = remoteData.port;
    this.userName = remoteData.userName;
    this.password = remoteData.password;
    this.useKeyGen = remoteData.useKeyGen;
    this.keyGenPath = remoteData.keyGenPath;
    if (!this.useJavaSSH && KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()) {
      return;
    }

    contributeGames = new ArrayList<ContributeGameInfo>();
    timeStamp = new SimpleDateFormat("yyyy-MM-dd-HH").format(new Date());
    Lizzie.frame.isContributing = true;
    Lizzie.board.clearWithoutPrimaryEngineForwarding();
    startupBoard = GameEditSnapshot.capture(Lizzie.board);
    Menu.engineMenu.setText(Lizzie.resourceBundle.getString("Contribute.engineMenu.contributing"));
    Lizzie.frame.refresh();
    startEngine();
  }

  private static boolean usesJavaSsh(Config config, RemoteEngineData remoteData) {
    return config.contributeUseCommand && remoteData.useJavaSSH;
  }

  /** The command that starts the contribution, on this computer or through SSH. */
  static String startCommand(Config config, RemoteEngineData remoteData, boolean windows) {
    String command;
    if (config.contributeUseCommand) {
      command = config.contributeCommand;
      if (!config.contributeUsePureCommand) {
        if (!command.contains("-override")) command += " -override-config ";
        if (!command.contains(" -config")) {
          command += " \"serverUrl=https://katagotraining.org/\",";
        }
      }
    } else {
      command = config.contributeEnginePath + " contribute";
      boolean useConfigFile = config.contributeConfigPath.trim().length() > 0;
      if (useConfigFile) command += " -config " + config.contributeConfigPath;
      command += " -override-config ";
      if (!useConfigFile) command += "\"serverUrl=https://katagotraining.org/\",";
    }

    if (!config.contributeUseCommand || !config.contributeUsePureCommand) {
      command += "\"maxSimultaneousGames=" + config.contributeBatchGames + "\",";
      command +=
          "\"includeOwnership=" + (config.contributeShowEstimate ? "true" : "false") + "\",";
      if (config.contributeDisableRatingMatches) command += "\"maxRatingMatches=0\",";
      command += "\"logGamesAsJson=true\",";
      // Records hide everything from the account on, so it comes last.
      command +=
          accountOverrides(
              config.contributeUserName,
              config.contributePassword,
              windows,
              usesJavaSsh(config, remoteData));
    }
    return command;
  }

  /**
   * The last {@code -override-config} entries, which give KataGo both values as typed. Through
   * {@code javaSsh} the command goes to a remote shell, not to a process of this computer, so
   * {@code windows} does not matter there.
   */
  static String accountOverrides(
      String userName, String password, boolean windows, boolean javaSsh) {
    boolean windowsLine = windows && !javaSsh;
    String writtenName = overrideValue(userName);
    String writtenPassword = overrideValue(password);
    String entries =
        overrideEntry("username", writtenName, windowsLine)
            + ","
            + overrideEntry("password", writtenPassword, windowsLine);
    // KataGo before 1.19 cuts a quoted value at its comma and keeps the quotes of one without, so
    // it would log in with another value. Give it an entry it always stops on. That entry comes
    // before the account, as KataGo reads in order and repeats the text it stops on.
    return writtenName.startsWith("\"") || writtenPassword.startsWith("\"")
        ? overrideEntry("quotedValuesRequired", overrideValue("yes,no"), windowsLine)
            + ","
            + entries
        : entries;
  }

  /** {@code value} as KataGo 1.19 reads it back; in double quotes only when it needs them. */
  private static String overrideValue(String value) {
    String written = value.trim();
    // A value typed between double quotes has always been sent without them.
    if (written.length() >= 2
        && written.startsWith("\"")
        && written.indexOf('"', 1) == written.length() - 1) {
      written = written.substring(1, written.length() - 1);
    }
    return written.indexOf(',') >= 0 || written.startsWith("\"")
        ? '"' + written.replace("\\", "\\\\").replace("\"", "\\\"") + '"'
        : written;
  }

  private static String overrideEntry(String key, String writtenValue, boolean windowsLine) {
    String entry = key + "=" + writtenValue;
    return Utils.quoteCommandArgument(
        windowsLine ? WindowsCommandLine.withQuotesEscaped(entry) : entry);
  }

  /** The contribution command shows every transport except this engine's own Java SSH session. */
  private EngineStartupDiagnostics.Transport launchTransport() {
    return EngineStartupDiagnostics.Transport.forLaunch(engineCommand, useJavaSSH);
  }

  private synchronized void startEngine() {
    if (stopped) return;
    launches++;
    hasEternalTip = false;
    getVersion = false;
    CommandLaunchHelper.LaunchSpec launchSpec =
        CommandLaunchHelper.prepare(Utils.splitCommand(engineCommand));
    commands = launchSpec.getCommandParts();
    if (!this.useJavaSSH && KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()) {
      return;
    }
    var transport = launchTransport();
    SharedCommand sharedCommand = SharedCommand.of(engineCommand);
    EngineCommandVisibility sharedVisibility =
        transport.sharedVisibility(EngineCommandVisibility.VISIBLE);
    String engineId =
        EngineObservation.restartInstance(
            this,
            "CONTRIBUTE",
            EngineBootstrapFacts.fromLaunch(
                sharedCommand, "CONTRIBUTE", sharedVisibility, !useJavaSSH, launchSpec));
    EngineStartupDiagnostics.Attempt attempt =
        EngineStartupDiagnostics.getDefault()
            .begin(
                engineId,
                "CONTRIBUTE",
                commands,
                !useJavaSSH,
                EngineCommandVisibility.VISIBLE,
                transport);
    this.currentAttempt = attempt;
    Launch launch = new Launch(attempt, launchSpec.getWorkingDirectory());
    active = launch;
    if (this.useJavaSSH) {
      launch.ssh = new ContributeSSHController(this, ip, port);
      lifecycle.execute(() -> connectSsh(launch));
      return;
    }
    ProcessBuilder processBuilder = new ProcessBuilder(commands);
    CommandLaunchHelper.configureProcessBuilder(processBuilder, launchSpec);
    processBuilder.redirectErrorStream(false);
    attempt.capture(processBuilder);
    try {
      Process process = processBuilder.start();
      launch.process = process;
      attempt.attachProcess(process);
      AnalysisResourceCoordinator.processStarted(
          this,
          AnalysisResourceCoordinator.Purpose.OTHER,
          sharedCommand,
          process,
          true,
          sharedVisibility,
          launchSpec);
    } catch (IOException e) {
      launch.error = e.toString();
      attempt.fail("process-create", launch.error);
      beginDrain(launch);
      return;
    }
    launch.stdout = new BufferedReader(new InputStreamReader(launch.process.getInputStream()));
    launch.stdin = launch.process.getOutputStream();
    launch.stderr = new BufferedReader(new InputStreamReader(launch.process.getErrorStream()));
    startReaders(launch);
  }

  private void connectSsh(Launch launch) {
    // The controller owns cancellation while authentication or channel setup is in flight.
    boolean connected = useKeyGen
        ? launch.ssh.loginByFileKey(engineCommand, userName, new File(keyGenPath))
        : launch.ssh.login(engineCommand, userName, password);
    synchronized (this) {
      if (stopped || active != launch || launch.terminated) return;
      javaSSHClosed = !connected;
      if (!connected) {
        launch.error = "SSH login failed";
        launch.diagnostic.fail("process-create", launch.error);
        beginDrain(launch);
        return;
      }
      launch.stdout = new BufferedReader(new InputStreamReader(launch.ssh.getStdout()));
      launch.stdin = launch.ssh.getStdin();
      launch.stderr = new BufferedReader(new InputStreamReader(launch.ssh.getSterr()));
      launch.diagnostic.attachRemoteStreams(launches);
      startReaders(launch);
    }
  }

  private void startReaders(Launch launch) {
    isNormalEnd = false;
    reader(launch, launch.stdout, false);
    reader(launch, launch.stderr, true);
    if (launch.process != null) launch.process.onExit().thenRun(() -> beginDrain(launch));
    publish(launch, () -> {
      if (!launch.terminal) {
        showPaused(false);
        setTip(Lizzie.resourceBundle.getString("ContributeView.lblTip"));
      }
    });
    launch.inputReady.complete(null);
  }

  private void reader(Launch launch, BufferedReader reader, boolean stderr) {
    Thread thread =
        new Thread(
            () -> {
              String error = null;
              try {
                String line;
                while ((line = reader.readLine()) != null) {
                  synchronized (ContributeEngine.this) {
                    boolean timely =
                        launch.diagnostic.output(
                            stderr ? "stderr" : "stdout", line, launch.localFailureOutput);
                    if (active == launch && !stopped && !launch.terminal && !launch.permanent())
                      consumeOutput(launch, line, stderr, timely);
                  }
                }
              } catch (Exception failure) {
                error = failure.toString();
              } finally {
                synchronized (ContributeEngine.this) {
                  launch.diagnostic.streamEnded(stderr ? "stderr" : "stdout", error);
                  if (stderr) launch.stderrEnded = true;
                  else launch.stdoutEnded = true;
                  // Redirected or closed stderr can reach EOF while contribution continues.
                  // Keep stdout EOF, reader failures and the process onExit callback terminal.
                  if (!stderr || error != null) beginDrain(launch);
                }
              }
            },
            stderr ? "contribution-stderr" : "contribution-stdout");
    thread.setDaemon(true);
    thread.start();
  }

  private void consumeOutput(Launch launch, String line, boolean stderr, boolean timely) {
    JSONObject json = null;
    String trimmed = line.trim();
    if (trimmed.startsWith("{")) {
      try {
        json = new JSONObject(trimmed);
      } catch (JSONException malformed) {
        return;
      }
      if (timely && json.has("error")) {
        classify(launch, json.optString("error", line), true);
      }
    } else if (timely) {
      classify(launch, line, false);
      // Lifecycle decisions must not wait for EDT delivery of the exit notification.
      if (!launch.permanent() && isNormalExitLine(line)) isNormalEnd = true;
      if (!launch.permanent() && STARTING_GAME.matcher(line).matches()) launch.diagnostic.ready();
    }
    if (launch.permanent()) return;
    JSONObject outputJson = json;
    launch.pendingUi++;
    SwingUtilities.invokeLater(
        () -> {
          Runnable notification = null;
          synchronized (ContributeEngine.this) {
            try {
              // Records accepted before rejection still belong to this game. A rejected
              // launch may no longer become ready or publish live status from those lines.
              if (ownsOutput(launch))
                notification = consumeUiOutput(launch, line, stderr, outputJson,
                    timely && !launch.permanent());
            } finally {
              launch.pendingUi--;
            }
          }
          if (notification != null) notification.run();
        });
  }

  private Runnable consumeUiOutput(
      Launch launch, String line, boolean stderr, JSONObject json, boolean timely) {
    if (json != null) {
      if (json.has("error")) {
        Lizzie.frame.addContributeLine(sanitizer.sanitize(line), !stderr);
        return null;
      }
      if (!json.has("gameId") || !json.has("initialStones") || !json.has("moves")
          || !json.has("move") || !json.has("moveInfos")) return null;
      int index = applyGameUpdate(json, contributeGames);
      if (index < 0) return null;
      // A live game's moves remain usable even if the terminal evidence window has closed.
      if (timely) launch.diagnostic.ready();
      if (startupBoard != null) {
        boolean stillEmpty = startupBoard.hasSameGame(Lizzie.board);
        startupBoard = null;
        if (stillEmpty) watchGame(0, false);
      }
      ContributeGameInfo game = contributeGames.get(index);
      String finishedPath = launch.finishesBeforeMoves.remove(game.gameId);
      if (finishedPath != null) completeGame(launch, index, finishedPath);
      else autoSaveCompletedGame(game, index);
      setViewGames();
      return null;
    }
    return parseLine(line, launch, stderr, timely);
  }

  private void classify(Launch launch, String line, boolean jsonError) {
    if (launch.permanent()) return;
    String key = null;
    if (line.contains("Compile with -DBUILD_DISTRIBUTED")) {
      launch.failure = Failure.DISTRIBUTED_UNSUPPORTED;
      key = "Contribute.tips.useOfficialEngineSupportDistributedTraining";
    } else if (line.contains("This version of KataGo is not enabled for distributed")) {
      launch.failure = Failure.BUILD_REJECTED;
      key = "Contribute.tips.buildRejected";
    } else if (line.contains("not find CA certs")) {
      launch.failure = Failure.CA_CERTIFICATES;
      key = "Contribute.tips.noCAcerts";
    }
    if (key != null) launch.error = Lizzie.resourceBundle.getString(key);
    else if (jsonError || line.toLowerCase(java.util.Locale.ROOT).contains("error")
        || line.startsWith("This "))
      launch.error = EngineStartupDiagnostic.bounded(sanitizer.sanitize(line), 4096);
    if (launch.permanent()) {
      launch.diagnostic.fail("startup-output", launch.error);
      beginDrain(launch);
      lifecycle.execute(() -> terminate(launch));
    }
  }

  private synchronized void beginDrain(Launch launch) {
    if (active != launch || stopped || launch.terminal) return;
    launch.diagnostic.beginOutputDrain();
    if (launch.draining) return;
    launch.draining = true;
    lifecycle.execute(() -> finishWhenDrained(launch));
  }

  private synchronized void finishWhenDrained(Launch launch) {
    if (active != launch || stopped || launch.terminal) return;
    boolean complete =
        (launch.process == null || !launch.process.isAlive())
            && (launch.stdout == null || launch.stdoutEnded)
            && (launch.stderr == null || launch.stderrEnded);
    // Give already queued game parsing its normal EOF ordering, but never wait indefinitely
    // for UI dispatch. Permanent failures have already been recorded by the readers.
    if ((!complete || (!launch.permanent() && launch.pendingUi > 0))
        && !launch.diagnostic.outputDeadlineReached()) {
      lifecycle.schedule(() -> finishWhenDrained(launch), 20, TimeUnit.MILLISECONDS);
      return;
    }
    launch.terminal = true;
    String message =
        launch.error.isEmpty()
            ? Lizzie.resourceBundle.getString("Leelaz.engineEndUnormalHint")
            : launch.error;
    boolean normal = !launch.permanent() && (isNormalEnd || launch.slowQuitting);
    if (!normal) launch.diagnostic.fail("startup-exit", message);
    terminate(launch);
    if (!complete && launch.process != null && launch.process.isAlive())
      launch.process.destroyForcibly();
    if (!normal && !launch.permanent() && launches < 4) {
      if (launch.failure == Failure.CA_CERTIFICATES && !pureCommand && !addCacerts) {
        addCacerts = true;
        engineCommand =
            certificateRecoveryCommand(engineCommand, commands.get(0), useJavaSSH, pureCommand);
      }
      startEngine();
    } else {
      presentWhenCaptured(launch, message, normal);
    }
  }

  static String certificateRecoveryCommand(
      String command, String executable, boolean remote, boolean pure) {
    if (remote || pure) return command;
    return command
        + " -cacerts "
        + Utils.quoteCommandArgument(
            new File(new File(executable).getAbsoluteFile().getParentFile(), "cacert.pem")
                .toString());
  }

  private synchronized void presentWhenCaptured(Launch launch, String message, boolean normal) {
    if (active != launch || stopped) return;
    if (launch.diagnostic.snapshot() != null && launch.diagnostic.collectingOutput()) {
      lifecycle.schedule(
          () -> presentWhenCaptured(launch, message, normal), 20, TimeUnit.MILLISECONDS);
      return;
    }
    publish(
        launch,
        () -> {
          Lizzie.frame.isContributing = false;
          Menu.engineMenu.setText(Lizzie.resourceBundle.getString("Menu.noEngine"));
          if (Lizzie.frame.contributeView != null) Lizzie.frame.contributeView.exitedAfterSignal();
          if (!normal) tryToDignostic(message, launch.diagnostic);
        });
    lifecycle.shutdown();
  }

  private synchronized void terminate(Launch launch) {
    if (launch.terminated) return;
    launch.terminated = true;
    launch.inputReady.complete(null);
    launch.diagnostic.beforeTermination();
    AnalysisResourceCoordinator.processStopped(
        this, AnalysisResourceCoordinator.Purpose.OTHER, launch.process);
    if (launch.process != null) launch.process.destroy();
    if (launch.ssh != null) launch.ssh.close();
  }

  private void publish(Launch launch, Runnable action) {
    SwingUtilities.invokeLater(
        () -> {
          synchronized (ContributeEngine.this) {
            if (active == launch
                && !stopped
                && (Lizzie.frame.contributeEngine == null || Lizzie.frame.contributeEngine == this))
              action.run();
          }
        });
  }

  private boolean ownsOutput(Launch launch) {
    return active == launch
        && !stopped
        && (Lizzie.frame.contributeEngine == null || Lizzie.frame.contributeEngine == this);
  }

  private Runnable outputNotification(Launch launch, String message, boolean quitAfterDismissal) {
    return () -> {
      synchronized (ContributeEngine.this) {
        if (!ownsOutput(launch)) return;
      }
      // A modal dialog runs a nested EDT loop. Readers and lifecycle cleanup must stay free,
      // and dismissal must not act on an owner replaced inside that nested loop.
      Utils.showMsg(message);
      if (quitAfterDismissal) {
        synchronized (ContributeEngine.this) {
          if (!ownsOutput(launch) || launch.terminal || launch.permanent()) return;
          normalQuit();
          if (Lizzie.frame.contributeView != null)
            Lizzie.frame.contributeView.setVisible(false);
        }
      }
    };
  }

  private Runnable parseLine(String line, Launch launch, boolean stderr, boolean timely) {
    Runnable notification = null;
    // 2022-03-14 09:00:41+0800: KataGo v1.10.0
    if (!stderr && timely && !getVersion && line.contains("KataGo")) {
      String params[] = line.split(" ");
      if (params.length == 4 && params[3].startsWith("v")) {
        String version[] = params[3].split("\\.");
        if (version.length == 3) {
          try {
            int ver1 = Integer.parseInt(version[0].substring(1));
            int ver2 = Integer.parseInt(version[1]);
            if (ver1 <= 1 && ver2 < 11) {
              notification = outputNotification(
                  launch,
                  Lizzie.resourceBundle.getString("Contribute.version.outOfDate")
                      + " ("
                      + params[3]
                      + "), "
                      + Lizzie.resourceBundle.getString("Contribute.version.outOfDate2"),
                  true);
            }
          } catch (NumberFormatException e) {
            if (launch.diagnostic.isSsh()) {
              EngineObservation.recordVersionUnparsed(
                  EngineObservation.identityFor(this), EngineCommandVisibility.HIDDEN.errorText(e));
            } else {
              e.printStackTrace();
            }
          }
          getVersion = true;
        }
      }
    }
    Lizzie.frame.addContributeLine(sanitizer.sanitize(line), !stderr);
    var finished = FINISHED_GAME_SGF.matcher(line);
    if (finished.find()) {
      String path = finished.group(1);
      String id = path.substring(getLastIndexOfFileSep(path) + 1, path.lastIndexOf("."));
      int index = gameIndex(contributeGames, id);
      if (index < 0) launch.rememberFinish(id, path);
      else if (!contributeGames.get(index).complete) {
        completeGame(launch, index, path);
        setViewGames();
      }
    }
    Runnable tipNotification = timely ? parseTips(line, launch) : null;
    return notification == null ? tipNotification : notification;
  }

  private void completeGame(Launch launch, int index, String path) {
    ContributeGameInfo game = contributeGames.get(index);
    game.complete = true;
    if (isWatchedHistory(game) && !game.moveList.isEmpty()) {
      var last = game.moveList.get(game.moveList.size() - 1);
      if (!last.isPass || !nodeMatchesMove(watchedHistory.getMainEnd().getData(), last)) {
        ContributionReplay.appendMove(watchedHistory, game, last);
      }
    }
    var result = launch.readGameResult(path);
    game.pendingResult = result;
    LizzieFrame owner = Lizzie.frame;
    result.thenAcceptAsync(value -> finishGameResult(owner, game, result, value),
        SwingUtilities::invokeLater);
    game.saved = false;
    autoSaveCompletedGame(game, index);
  }

  private void autoSaveCompletedGame(ContributeGameInfo game, int index) {
    if (Lizzie.config.contributeAutoSave && game.complete && !game.saved) saveGame(game, index);
  }

  private synchronized void finishGameResult(LizzieFrame owner, ContributeGameInfo game,
      CompletableFuture<String> result, String value) {
    if (game.pendingResult != result) return;
    game.pendingResult = null;
    if (!ownsSaveUi(owner)) return;
    String previousResult = game.gameResult;
    game.gameResult = value;
    if (isWatchedHistory(game)) {
      GameInfo info = watchedHistory.getGameInfo();
      // Preserve a result edited on the board while the engine's lookup was pending.
      if (Objects.equals(info.getResult(), previousResult)) info.setResult(value);
    }
    if (game == currentWatchGame) setResultToView(value);
  }

  private boolean isWatchedHistory(ContributeGameInfo game) {
    return currentWatchGame == game && isShowingGame();
  }

  public boolean isShowingGame() {
    return !stopped && watchedHistory != null && watchedHistory == Lizzie.board.getHistory();
  }

  private void setViewGames() {
    int finishedGames = 0;
    int playingGames = 0;
    for (ContributeGameInfo game : contributeGames) {
      if (game.complete) finishedGames++;
      else playingGames++;
    }
    if (Lizzie.frame.contributeView != null)
      Lizzie.frame.contributeView.setGames(finishedGames, playingGames);
  }

  private static boolean isNormalExitLine(String line) {
    return line.contains("Exited cleanly after signal") || line.contains("All cleaned up, quitting");
  }

  private Runnable parseTips(String line, Launch launch) {
    Runnable notification = null;
    if (STARTING_GAME.matcher(line).matches()) {
      setTip(Lizzie.resourceBundle.getString("Contribute.tips.startingNewGame"));
    }
    if (line.toLowerCase().contains("predownload")) {
      setTip(Lizzie.resourceBundle.getString("Contribute.tips.predownload")); // ("预先下载权重中...");
    } else if (line.toLowerCase().contains("download")) {
      setTip(Lizzie.resourceBundle.getString("Contribute.tips.download")); // ("正在下载权重...");
    }
    if (line.contains("Invalid username/password")) {
      setTip(
          Lizzie.resourceBundle.getString(
              "Contribute.tips.invalidUserNamePassword")); // ("错误的用户名或密码");
      active.error =
          Lizzie.resourceBundle.getString(
              "Contribute.tips.invalidUserNamePassword"); //// "错误的用户名或密码";
    }
    if (line.contains("No response from server")) {
      setTip(
          Lizzie.resourceBundle.getString("Contribute.tips.noResponseFromServer")); // ("服务器无回应");
      active.error =
          Lizzie.resourceBundle.getString("Contribute.tips.noResponseFromServer"); // //"服务器无回应";
    }
    if (line.contains("Error connecting to server")) {
      setTip(
          Lizzie.resourceBundle.getString(
              "Contribute.tips.errorConnectingToServer")); // ("服务器连接失败");
      active.error =
          Lizzie.resourceBundle.getString("Contribute.tips.errorConnectingToServer"); // "服务器连接失败";
    }
    if (line.contains(" When uploading")) {
      setTip(Lizzie.resourceBundle.getString("Contribute.tips.uploadError")); // ("上传数据出错,请查看控制台");
      active.error =
          Lizzie.resourceBundle.getString("Contribute.tips.uploadError"); // "上传数据出错,请查看控制台";
    }
    if (line.contains("status 200 for initial query")) {
      setTip(Lizzie.resourceBundle.getString("Contribute.tips.initialQuery")); // ("初始化错误,请查看控制台");
      active.error =
          Lizzie.resourceBundle.getString("Contribute.tips.initialQuery"); // "初始化错误,请查看控制台";
    }
    if (line.contains("Could not parse serverUrl")) {
      setTip(
          Lizzie.resourceBundle.getString(
              "Contribute.tips.couldNotParseServerUrl")); // ("无法解析服务器地址");
      active.error =
          Lizzie.resourceBundle.getString("Contribute.tips.couldNotParseServerUrl"); // "无法解析服务器地址";
    }
    if (line.contains("Did you verify your email address")) {
      setTip(
          Lizzie.resourceBundle.getString(
              "Contribute.tips.didYouVerifyYourEmailAddress")); // ("请确认用户是否经过邮箱验证!");
      active.error =
          Lizzie.resourceBundle.getString(
              "Contribute.tips.didYouVerifyYourEmailAddress"); // "请确认用户是否经过邮箱验证!";
    }
    if (line.contains("Model file was incompletely downloaded")) {
      setTip(
          Lizzie.resourceBundle.getString(
              "Contribute.tips.modelFileWasIncompletelyDownloaded")); // ("权重未完全下载");
      active.error =
          Lizzie.resourceBundle.getString(
              "Contribute.tips.modelFileWasIncompletelyDownloaded"); // 权重未完全下载";
    }
    if (line.contains("Signal to stop")) {
      setEternalTip(Lizzie.resourceBundle.getString("Contribute.tips.signalToStop"));
    }
    if (isNormalExitLine(line)) {
      notification = outputNotification(
          launch, Lizzie.resourceBundle.getString("Contribute.tips.exitedAfterSignal"), false);
      Menu.engineMenu.setText(Lizzie.resourceBundle.getString("Menu.noEngine"));
      if (Lizzie.frame.contributeView != null) Lizzie.frame.contributeView.exitedAfterSignal();
    }
    if (line.contains("Pausing contribute")) {
      setTip(Lizzie.resourceBundle.getString("Contribute.tips.PauseHaveSent"), true);
    }
    if (line.contains("Resuming contribute")) {
      setTip(Lizzie.resourceBundle.getString("Contribute.tips.ResumeHaveSent"), true);
    }
    return notification;
  }

  private boolean hasEternalTip = false;

  private void setTip(String text) {
    setTip(text, false);
  }

  private void setTip(String text, boolean isPauseAndResume) {
    if (hasEternalTip && !isPauseAndResume) return;
    if (Lizzie.frame.contributeView != null) Lizzie.frame.contributeView.setTip(text);
  }

  private void setEternalTip(String text) {
    hasEternalTip = true;
    if (Lizzie.frame.contributeView != null) Lizzie.frame.contributeView.setTip(text);
  }

  private void setResultToView(String result) {
    if (Lizzie.frame.contributeView != null) Lizzie.frame.contributeView.setResult(result);
  }

  private void setTypeAndKomiToView(boolean isRatingGame, double komi) {
    if (Lizzie.frame.contributeView != null) {
      Lizzie.frame.contributeView.setKomi(komi);
      Lizzie.frame.contributeView.setType(
          isRatingGame
              ? Lizzie.resourceBundle.getString("contributeView.gameType.ratingGame")
              : Lizzie.resourceBundle.getString("contributeView.gameType.trainingGame"));
    }
  }

  private int getLastIndexOfFileSep(String path) {
    return Math.max(path.lastIndexOf("/"), path.lastIndexOf("\\"));
  }

  private void enqueueControl(Consumer<Launch> command) {
    Launch launch = active;
    if (launch == null || stopped) return;
    // A click during login belongs to that launch. Serialize writes after its streams open.
    synchronized (launch) {
      launch.controlTail = launch.controlTail.thenRunAsync(() -> {
        if (active == launch && !stopped) command.accept(launch);
      }).exceptionally(failure -> {
        sharedVisibility(launch.diagnostic.isSsh())
            .logFailure(LOG, "Could not process contribution control", failure);
        return null;
      });
    }
  }

  public void slowQuit() {
    enqueueControl(launch -> {
      if (launch.slowQuitting) {
        SwingUtilities.invokeLater(() -> {
          if (ownsOutput(launch) && !launch.terminal)
            Utils.showMsg(Lizzie.resourceBundle.getString("Contribute.slowQuit.repeatedly"));
        });
        return;
      }
      if (launch.paused) togglePause(launch);
      launch.slowQuitting = launch.sendControlCommand("quit");
    });
  }

  public void togglePause() {
    enqueueControl(launch -> {
      if (!launch.slowQuitting) togglePause(launch);
    });
  }

  private void togglePause(Launch launch) {
    boolean pause = !launch.paused;
    if (!launch.sendControlCommand(pause ? "pause" : "resume")) return;
    launch.paused = pause;
    publish(launch, () -> {
      if (!launch.terminal) showPaused(pause);
    });
  }

  private void showPaused(boolean pause) {
    paused = pause;
    Lizzie.frame.isContributing = !pause;
    Menu.engineMenu.setText(Lizzie.resourceBundle.getString(
        pause ? "Menu.noEngine" : "Contribute.engineMenu.contributing"));
    if (Lizzie.frame.contributeView != null) Lizzie.frame.contributeView.setBtnPauseResume(pause);
  }

  public void pauseAndResume() {
    if (System.currentTimeMillis() - lastPauseResumeTime < 2000) {
      Utils.showMsg(Lizzie.resourceBundle.getString("Contribute.pauseResumeTooFrequently"));
      return;
    }
    lastPauseResumeTime = System.currentTimeMillis();
    togglePause();
  }

  public synchronized void normalQuit() {
    stopped = true;
    isNormalEnd = true;
    if (active != null) {
      active.diagnostic.cancel();
      terminate(active);
    }
    // terminate() cancels SSH login. Let an exec already sent finish its owned remote cleanup.
    lifecycle.shutdown();
    if (watchTimer != null) watchTimer.stop();
    Runnable update =
        () -> {
          // Closing releases the board to its editor. Freeze the latest requested watched
          // version before later edits, even if the preceding write is still on disk.
          flushAutomaticFollowUp(currentWatchGame, watchingGameIndex);
          if (Lizzie.frame.contributeEngine != null && Lizzie.frame.contributeEngine != this)
            return;
          Lizzie.frame.isContributing = false;
          Menu.engineMenu.setText(Lizzie.resourceBundle.getString("Menu.noEngine"));
          if (Lizzie.frame.contributeView != null) Lizzie.frame.contributeView.exitedAfterSignal();
          if (Lizzie.frame.contributeEngine == this) Lizzie.frame.contributeEngine = null;
        };
    if (SwingUtilities.isEventDispatchThread()) update.run();
    else SwingUtilities.invokeLater(update);
  }

  /** What a game took from an SSH contribution engine is shared only as structure. */
  private static EngineCommandVisibility sharedVisibility(boolean sshSource) {
    return sshSource ? EngineCommandVisibility.HIDDEN : EngineCommandVisibility.VISIBLE;
  }

  public boolean getJsonGameInfo(JSONObject jsonInfo, ArrayList<ContributeGameInfo> games) {
    return applyGameUpdate(jsonInfo, games) >= 0;
  }

  private static int gameIndex(List<ContributeGameInfo> games, String id) {
    for (int i = 0; i < games.size(); i++) {
      if (id.equals(games.get(i).gameId)) return i;
    }
    return -1;
  }

  private int applyGameUpdate(JSONObject jsonInfo, ArrayList<ContributeGameInfo> games) {
    if (jsonInfo == null) return -1;
    try {
      boolean sshSource =
          active != null
              ? active.diagnostic.isSsh()
              : launchTransport().isSsh();
      String gameId = jsonInfo.getString("gameId");
      int index = gameIndex(games, gameId);
      boolean newGame = index < 0;
      ContributeGameInfo game = newGame ? readGame(jsonInfo, gameId) : games.get(index);
      game.sshSource |= sshSource;
      if (!newGame && !Lizzie.config.contributeAutoSave) flushAutomaticFollowUp(game, index);
      var previousSetup = game.initMoveList;
      var previousMoves = game.moveList;
      var report = readMoveReport(jsonInfo, game);
      if (!game.acceptMove(report)) return -1;
      if (newGame) {
        games.add(game);
        return games.size() - 1;
      }
      if (isWatchedHistory(game)) {
        if (game.moveList != previousMoves) {
          updateWatchedAnalysis(game, report.history().size());
          return index;
        }
        if (game.initMoveList != previousSetup) watchedHistory = null;
        setGameToBoard(game, watchingGameIndex, false);
        if (Lizzie.config.contributeWatchAlwaysLastMove) {
          var next = Lizzie.board.getHistory().getCurrentHistoryNode().next();
          if (next.isPresent() && next.get().next().isEmpty()) Lizzie.board.nextMove(true);
        }
      }
      return index;
    } catch (Exception e) {
      return -1;
    }
  }

  private ContributeGameInfo readGame(JSONObject json, String id) {
    var game = new ContributeGameInfo();
    game.gameId = id;
    game.blackPlayer = getModelName(json.getString("blackPlayer"));
    game.whitePlayer = getModelName(json.getString("whitePlayer"));
    game.sizeX = json.getInt("boardXSize");
    game.sizeY = json.getInt("boardYSize");
    game.rules = json.getJSONObject("rules");
    game.komi = game.rules.getDouble("komi");
    game.isRatingGame = !game.blackPlayer.equals(game.whitePlayer);
    return game;
  }

  private static ContributeGameInfo.MoveReport readMoveReport(
      JSONObject json, ContributeGameInfo game) {
    var move = readPosition(json.getJSONArray("move"), game.sizeY);
    move.candidates =
        Utils.getBestMovesFromJsonArray(json.getJSONArray("moveInfos"), false, move.isBlack);
    if (json.has("ownership")) {
      move.ownershipArray = Utils.getOwnershipArrayFromJsonArray(
          json.getJSONArray("ownership"), move.isBlack,
          failure -> sharedVisibility(game.sshSource)
              .logFailure(LOG, "Invalid contribution ownership", failure));
      move.hasOwnership = move.ownershipArray != null;
    }
    return new ContributeGameInfo.MoveReport(
        readPositions(json.getJSONArray("moves"), game.sizeY),
        readPositions(json.getJSONArray("initialStones"), game.sizeY), move);
  }

  private static ArrayList<ContributeMoveInfo> readPositions(JSONArray positions, int height) {
    var moves = new ArrayList<ContributeMoveInfo>(positions.length());
    for (int i = 0; i < positions.length(); i++) {
      moves.add(readPosition(positions.getJSONArray(i), height));
    }
    return moves;
  }

  private static ContributeMoveInfo readPosition(JSONArray entry, int height) {
    var move = new ContributeMoveInfo();
    move.isBlack = "B".equals(entry.getString(0));
    move.pos = Board.convertNameToCoordinates(entry.getString(1), height);
    move.isPass = move.pos[0] < 0;
    return move;
  }

  private String getModelName(String string) {
    // TODO Auto-generated method stub
    String reulst = string;
    try {
      if (string.contains("-")) reulst = string.substring(string.indexOf("-") + 1);
      if (reulst.contains("-d")) reulst = reulst.substring(0, reulst.indexOf("-d"));
    } catch (Exception e) {
      e.printStackTrace();
    }
    return reulst;
  }

  public synchronized void setGameToBoard(ContributeGameInfo game, int index, boolean saveGame) {
    ArrayList<ContributeMoveInfo> remainList = new ArrayList<ContributeMoveInfo>();
    if (isWatchedHistory(game)
        && Board.boardWidth == currentWatchGame.sizeX
        && Board.boardHeight == currentWatchGame.sizeY
        && isContributeGameAndCurrentBoardSame(game, remainList)) {
      if (remainList != null && remainList.size() > 0) {
        ContributionReplay.appendMoves(watchedHistory, game, remainList);
        if (Lizzie.config.contributeWatchAlwaysLastMove) {
          Lizzie.frame.lastMove();
          Lizzie.frame.renderVarTree(0, 0, true, true);
        } else {
          Lizzie.frame.redrawTree = true;
          Lizzie.frame.refresh();
        }
      }
    } else {
      currentWatchGame = game;
      if (Lizzie.frame.contributeView != null)
        Lizzie.frame.contributeView.setWathGameIndex(watchingGameIndex + 1);
      Lizzie.board.clear(false);
      Lizzie.board.reopen(currentWatchGame.sizeX, currentWatchGame.sizeY);
      watchedHistory = Lizzie.board.getHistory();
      Lizzie.board.isKataBoard = true;
      if (game.isRatingGame) {
        Lizzie.board.isPkBoard = true;
        Lizzie.board.isPkBoardKataB = true;
      }
      String rules = rulesText(game);
      ContributionReplay.populateWatchedHistory(watchedHistory, game, rules);
      watchedHistory.getGameInfo().refreshKomiDisplay();
      if (game.complete) Lizzie.frame.setResult(game.gameResult);
      setTypeAndKomiToView(game.isRatingGame, game.komi);
      if (Lizzie.frame.contributeView != null) Lizzie.frame.contributeView.setRulesText(rules);
      setResultToView(game.complete ? game.gameResult : "");
      boolean moved = false;
      while (Lizzie.board.getHistory().getCurrentHistoryNode().getData().getPlayouts() <= 0) {
        if (Lizzie.board.nextMove(false)) moved = true;
        else break;
      }
      if (moved) {
        Lizzie.frame.redrawTree = true;
        Lizzie.frame.refresh();
        Lizzie.frame.renderVarTree(0, 0, false, false);
        new Thread() {
          public void run() {
            try {
              Thread.sleep(300);
            } catch (InterruptedException e1) {
              // TODO Auto-generated catch block
              e1.printStackTrace();
            }
            Lizzie.frame.renderVarTree(0, 0, true, false);
          }
        }.start();
      }
      if (!saveGame) autoSaveCompletedGame(game, index);
    }
  }

  private static String rulesText(ContributeGameInfo game) {
    return Utils.getRuleString(game.rules, failure ->
        sharedVisibility(game.sshSource).logFailure(LOG, "Invalid contribution rules", failure));
  }

  public void saveAllGames() {
    LizzieFrame owner = Lizzie.frame;
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(() -> saveAllGamesOnEdt(owner));
      return;
    }
    saveAllGamesOnEdt(owner);
  }

  private synchronized void saveAllGamesOnEdt(LizzieFrame owner) {
    if (!ownsSaveUi(owner)) return;
    if (allGamesSave != null && !allGamesSave.isDone()) return;
    if (contributeGames == null || contributeGames.isEmpty()) {
      Utils.showMsg(Lizzie.resourceBundle.getString("Contribute.tips.noGameToSave"));
      return;
    }
    Path directory = contributionSaveDirectory();
    List<CompletableFuture<Path>> writes = new ArrayList<>();
    for (int i = 0; i < contributeGames.size(); i++) {
      ContributeGameInfo game = contributeGames.get(i);
      try {
        writes.add(submitCapturedGame(game, i, saveSource(game, i), owner));
      } catch (IOException | RuntimeException failure) {
        sharedVisibility(game.sshSource).logFailure(LOG, SAVE_FAILURE, directory, failure);
        writes.add(CompletableFuture.failedFuture(failure));
        if (failure instanceof RejectedExecutionException) showWatchedSaveBusy();
      }
    }
    allGamesSave = CompletableFuture.allOf(writes.toArray(CompletableFuture<?>[]::new));
    // Let write completions and shutdown waiters settle before opening the modal dialog.
    allGamesSave.whenCompleteAsync((ignored, failure) -> {
      if (!ownsSaveUi(owner)) return;
      Utils.showMsg(failure == null
          ? Lizzie.resourceBundle.getString("EngineGameInfo.engineGameEndHintKifuPos") + directory
          : Lizzie.resourceBundle.getString("LizzieFrame.saveFileFailed"));
    }, SwingUtilities::invokeLater);
  }

  private void saveGame(ContributeGameInfo game, int index) {
    LizzieFrame owner = Lizzie.frame;
    if (!SwingUtilities.isEventDispatchThread()) {
      // Capture the displayed history and save options on the EDT.
      SwingUtilities.invokeLater(() -> saveGameOnEdt(game, index, owner));
      return;
    }
    saveGameOnEdt(game, index, owner);
  }

  private synchronized void saveGameOnEdt(ContributeGameInfo game, int index, LizzieFrame owner) {
    if (!ownsSaveUi(owner)) return;
    try {
      requestAutomaticSave(game, index, owner);
    } catch (IOException | RuntimeException failure) {
      sharedVisibility(game.sshSource)
          .logFailure(LOG, SAVE_FAILURE, contributionSaveDirectory(), failure);
      if (failure instanceof RejectedExecutionException) showWatchedSaveBusy();
    }
  }

  private void requestAutomaticSave(ContributeGameInfo game, int index, LizzieFrame owner)
      throws IOException {
    PendingGameSave previous = pendingGameSaves == null ? null : pendingGameSaves.get(game);
    if (previous == null) {
      submitCapturedGame(game, index, saveSource(game, index), owner);
      return;
    }
    if (previous.version.matches(game)) return;

    SaveSource source = saveSource(game, index);
    GameSaveVersion version = GameSaveVersion.capture(game, source.result());
    checkWatchedCapacity(source, previous.deferred == null ? null : previous);
    if (previous.deferred != null) {
      trackWatchedCapture(previous, source);
      SgfSaveCoordinator.renewContribution(previous.completion);
      previous.version = version;
      previous.deferred = source;
      return;
    }
    // Player names may change before capture. The game number and ID are already fixed.
    PendingGameSave next = reserveGameSave(game, index, owner, gameFilePrefix(game, index), version);
    trackWatchedCapture(next, source);
    next.deferred = source;
    previous.completion.whenComplete((path, failure) -> freezeFollowUp(game, index, next));
  }

  private void flushAutomaticFollowUp(ContributeGameInfo game, int index) {
    if (pendingGameSaves != null) freezeFollowUp(game, index, pendingGameSaves.get(game));
  }

  private void freezeFollowUp(ContributeGameInfo game, int index, PendingGameSave pending) {
    if (pending == null || pending.deferred == null) return;
    SaveSource source = pending.deferred;
    pending.deferred = null;
    try {
      pending.sshSource |= game.sshSource;
      ContributionFile file = captureGameSave(game, index, source);
      if (source.displayed() != null) pending.version = GameSaveVersion.capture(game, source.result());
      pending.file.complete(file);
    } catch (IOException | RuntimeException failure) {
      pending.file.completeExceptionally(failure);
    }
  }

  private SaveSource saveSource(ContributeGameInfo game, int index) {
    var result = game.pendingResult;
    if (result == null) result = CompletableFuture.completedFuture(game.gameResult);
    if (isWatchedHistory(game)) return new SaveSource(watchedHistory, result, null);
    var replay = new ContributionReplay(game, rulesText(game));
    String prefix = gameFileName(game, index, game.blackPlayer.replace(" ", ""),
        game.whitePlayer.replace(" ", ""));
    return new SaveSource(null, result, new ContributionFile(contributionSaveDirectory(), prefix,
        game.complete ? result : CompletableFuture.completedFuture(""), replay::prepare));
  }

  private ContributionFile captureGameSave(ContributeGameInfo game, int index, SaveSource source)
      throws IOException {
    if (source.replay() != null) return source.replay();
    var history = source.displayed();
    var info = history.getGameInfo();
    String prefix = gameFileName(game, index, info.getPlayerBlack(), info.getPlayerWhite());
    var frozen = SGFParser.captureSnapshot(Lizzie.board, history, false, false, false);
    return new ContributionFile(contributionSaveDirectory(), prefix,
        game.complete ? source.result() : CompletableFuture.completedFuture(info.getResult()),
        () -> frozen);
  }

  private String gameFileName(ContributeGameInfo game, int index, String black, String white) {
    return gameFilePrefix(game, index) + getShortName(black) + "_VS_" + getShortName(white);
  }

  private static void checkWatchedCapacity(SaveSource source, PendingGameSave reuse) {
    if (source.displayed() != null && watchedCaptures.size() >= MAX_WATCHED_CAPTURES
        && (reuse == null || !watchedCaptures.contains(reuse.completion))) {
      throw new RejectedExecutionException("Watched SGF save queue is full");
    }
  }

  private static void trackWatchedCapture(PendingGameSave pending, SaveSource source) {
    if (source.displayed() == null) watchedCaptures.remove(pending.completion);
    else watchedCaptures.add(pending.completion);
  }

  private void showWatchedSaveBusy() {
    String message = Lizzie.resourceBundle.getString("Contribute.tips.watchedSaveBusy");
    if (Lizzie.frame.contributeView != null && Lizzie.frame.contributeView.isShowing()) {
      Lizzie.frame.contributeView.setTip(message);
    } else {
      Utils.showMsgNoModal(message);
    }
  }

  private static String gameFilePrefix(ContributeGameInfo game, int index) {
    return (index + 1) + "_" + game.gameId + "_";
  }

  private Path contributionSaveDirectory() {
    // The filesystem resolves the same working-directory path without an EDT canonical lookup.
    return Path.of("").toAbsolutePath().normalize().resolve("ContributeGames").resolve(timeStamp);
  }

  private boolean ownsSaveUi(LizzieFrame owner) {
    return !stopped && Lizzie.frame == owner && owner != null && owner.contributeEngine == this;
  }

  private CompletableFuture<Path> submitCapturedGame(ContributeGameInfo game, int index,
      SaveSource source, LizzieFrame owner) throws IOException {
    GameSaveVersion version = GameSaveVersion.capture(game, source.result());
    PendingGameSave pending = pendingGameSaves == null ? null : pendingGameSaves.get(game);
    checkWatchedCapacity(source, pending != null && pending.deferred != null ? pending : null);
    ContributionFile file = captureGameSave(game, index, source);
    if (pending != null && pending.deferred != null) {
      // Save All replaces an unfrozen automatic request at the explicit request's position.
      SgfSaveCoordinator.renewContribution(pending.completion);
      pending.deferred = null;
      pending.sshSource |= game.sshSource;
      pending.version = version;
    } else {
      pending = reserveGameSave(game, index, owner, file.namePrefix() + "(", version);
    }
    trackWatchedCapture(pending, source);
    pending.file.complete(file);
    return pending.completion;
  }

  private PendingGameSave reserveGameSave(ContributeGameInfo game, int index, LizzieFrame owner,
      String prefix, GameSaveVersion version) {
    if (pendingGameSaves == null) pendingGameSaves = new IdentityHashMap<>();
    var pending = new PendingGameSave(game, owner, prefix, version);
    pendingGameSaves.put(game, pending);
    pending.completion.whenComplete((ignored, failure) -> {
      watchedCaptures.remove(pending.completion);
      pending.deferred = null;
      if (!pendingGameSaves.remove(game, pending)) return;
      if (failure == null && ownsSaveUi(owner) && Lizzie.config.contributeAutoSave
          && game.complete && !game.saved && !pending.version.matches(game)) {
        // A completed game must not inherit the saved flag from an older partial snapshot.
        saveGame(game, index);
      }
    });
    return pending;
  }


  private String getShortName(String name) {
    if (name.length() > 19) return name.substring(0, 19);
    else return name;
  }

  private void updateWatchedAnalysis(ContributeGameInfo game, int turn) {
    var node = watchedHistory.getStart();
    for (int i = 0; i <= turn; i++) {
      var next = nextHistoryActionNode(node);
      if (next.isEmpty() || !nodeMatchesMove(next.get().getData(), game.moveList.get(i))) return;
      if (i == turn) {
        // Augment this position in place; the displayed board may contain authored comments.
        ContributionReplay.applyMoveAnalysis(watchedHistory, node, game, game.moveList.get(i),
            node.getData().comment.isEmpty());
        Lizzie.frame.refresh();
        return;
      }
      node = next.get();
    }
  }

  private boolean isContributeGameAndCurrentBoardSame(
      ContributeGameInfo game, ArrayList<ContributeMoveInfo> remainList) {
    var node = nextHistoryActionNode(Lizzie.board.getHistory().getStart());
    for (int i = 0; game.moveList != null && i < game.moveList.size(); i++) {
      if (node.isEmpty()) {
        remainList.addAll(game.moveList.subList(i, game.moveList.size()));
        break;
      }
      if (!nodeMatchesMove(node.get().getData(), game.moveList.get(i))) return false;
      node = nextHistoryActionNode(node.get());
    }
    return true;
  }

  private boolean nodeMatchesMove(BoardData nodeData, ContributeMoveInfo move) {
    if (!isReplayableHistoryAction(nodeData)) {
      return false;
    }
    if (nodeData.isMoveNode() && nodeData.lastMove.isPresent() && !move.isPass) {
      return nodeData.lastMoveColor.isBlack() == move.isBlack
          && nodeData.lastMove.get()[0] == move.pos[0]
          && nodeData.lastMove.get()[1] == move.pos[1];
    }
    return nodeData.isPassNode() && move.isPass && nodeData.lastMoveColor.isBlack() == move.isBlack;
  }

  private Optional<BoardHistoryNode> nextHistoryActionNode(BoardHistoryNode startNode) {
    Optional<BoardHistoryNode> nextNode = startNode.next();
    while (nextNode.isPresent() && !isReplayableHistoryAction(nextNode.get().getData())) {
      nextNode = nextNode.get().next();
    }
    return nextNode;
  }

  private boolean isReplayableHistoryAction(BoardData nodeData) {
    return nodeData.isMoveNode() || (nodeData.isPassNode() && !nodeData.dummy);
  }

  public void tryToDignostic(String message) {
    tryToDignostic(message, this.currentAttempt);
  }

  public void tryToDignostic(String message, EngineStartupDiagnostics.Attempt attempt) {
    if (active == null || attempt != currentAttempt || stopped) return;
    Launch launch = active;
    if (!launch.terminal) {
      launch.error = message;
      attempt.fail("process-create", message);
      beginDrain(launch);
      return;
    }
    if (!SwingUtilities.isEventDispatchThread()) {
      publish(launch, () -> tryToDignostic(message, attempt));
      return;
    }
    if (launch.presented) return;
    launch.presented = true;
    if (attempt.snapshot() == null) attempt.fail("startup-exit", message);
    EngineFailedMessage.showContributionFailure(
        commands != null ? commands : Utils.splitCommand(engineCommand),
        engineCommand,
        message,
        sanitizer,
        attempt.isSsh(),
        !attempt.isSsh() && OsPlatform.isWindows(),
        dialog -> {
          if (attempt != null && attempt == this.currentAttempt) {
            dialog.bindStartupDiagnostic(
                attempt,
                launch.localFailureOutput == null
                    ? null
                    : () -> launch.localFailureOutput.appendTo(message));
          }
        });
  }

  private void resetAutoPlay() {
    lastAutoPlayNode = watchedHistory.getCurrentHistoryNode();
    lastAutoPlayNanos = System.nanoTime();
  }

  // Timer ticks, file opens and incoming moves all decide board ownership on the EDT.
  private void advanceWatchedGame() {
    if (!Lizzie.config.contributeWatchAutoPlay || Lizzie.frame.contributeEngine != this
        || !isShowingGame()) return;
    if (System.nanoTime() - lastAutoPlayNanos < Lizzie.config.contributeWatchAutoPlayInterval * 1e9) {
      return;
    }
    if (lastAutoPlayNode == watchedHistory.getCurrentHistoryNode()) {
      boolean advanced = Lizzie.board.nextMove(true);
      if (!advanced && currentWatchGame.complete && Lizzie.config.contributeWatchAutoPlayNextGame
          && watchingGameIndex < getGameMaxIndex()) {
        int next = watchingGameIndex + 1;
        while (next < getGameMaxIndex() && Lizzie.config.contributeWatchSkipNone19
            && (contributeGames.get(next).sizeX != 19 || contributeGames.get(next).sizeY != 19)) {
          next++;
        }
        setWatchGame(next);
        return;
      }
    }
    resetAutoPlay();
  }

  public void setWatchGame(int index) {
    if (stopped || index < 0 || contributeGames == null || contributeGames.isEmpty()) return;
    int selected = Math.min(index, getGameMaxIndex());
    var game = contributeGames.get(selected);
    if (selected == watchingGameIndex && isWatchedHistory(game)) return;
    watchGame(selected, Lizzie.config.contributeWatchAlwaysLastMove);
  }

  private void watchGame(int index, boolean goToLastMove) {
    watchingGameIndex = index;
    setGameToBoard(contributeGames.get(index), index, false);
    if (goToLastMove) Lizzie.frame.lastMove();
    resetAutoPlay();
    if (watchTimer == null) {
      watchTimer = new Timer(50, event -> advanceWatchedGame());
      watchTimer.start();
    }
  }

  public int getGameMaxIndex() {
    // TODO Auto-generated method stub
    if (contributeGames == null || contributeGames.size() == 0) return 0;
    return contributeGames.size() - 1;
  }

  //  public boolean canSlowClose() {
  //    return useProcessHandler;
  //  }
}
