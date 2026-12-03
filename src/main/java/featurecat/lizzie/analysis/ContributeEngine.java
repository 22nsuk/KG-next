package featurecat.lizzie.analysis;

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
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.GameEditSnapshot;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.util.CommandLaunchHelper;
import featurecat.lizzie.util.EngineThreadPolicy;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.OsPlatform;
import featurecat.lizzie.util.Utils;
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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class ContributeEngine {
  private static final java.util.regex.Pattern STARTING_GAME =
      java.util.regex.Pattern.compile(
          "(?:\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}[^ ]*: )?Starting game \\d+.*");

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
  private ArrayList<ContributeUnParseGameInfo> unParseGameInfos;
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
    // Accepted move reports append to the same list. A revised setup publishes a new list.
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

  private record SaveSource(BoardHistoryList displayed, CompletableFuture<String> result) {}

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
            if (this.version.complete() && this.version.matches(game)) game.saved = true;
          }, failure -> logSaveFailure(directory, failure, sshSource));
    }
  }

  private Process process;
  private boolean isNormalEnd = false;

  private BufferedReader inputStream;
  private BufferedReader errorStream;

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
  private Launch active;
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
    volatile boolean slowQuitting;
    BufferedReader stdout;
    BufferedReader stderr;
    boolean stdoutEnded;
    boolean stderrEnded;
    boolean draining;
    boolean terminal;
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
        logFailure(diagnostic.isSsh(), "Could not send contribution " + command, failure);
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
        } catch (IOException | RuntimeException failure) {
          result.completeExceptionally(failure);
        }
      }, null);
      workers.execute(read);
      return result.orTimeout(10, TimeUnit.SECONDS).exceptionally(failure -> {
        if (failure instanceof TimeoutException) {
          read.cancel(true);
          workers.remove(read);
        }
        logFailure(diagnostic.isSsh(), "Could not read contribution result", failure);
        return "";
      });
    }

    boolean permanent() {
      return failure == Failure.DISTRIBUTED_UNSUPPORTED || failure == Failure.BUILD_REJECTED;
    }
  }

  private boolean useJavaSSH = false;
  private ContributeSSHController javaSSH;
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

  public boolean paused = false;
  private long lastPauseResumeTime;

  public ContributeEngine() {
    if (Lizzie.config.contributeUseCommand) {
      engineCommand = Lizzie.config.contributeCommand;
      if (!Lizzie.config.contributeUsePureCommand) {
        if (!engineCommand.contains("-override")) engineCommand += " -override-config ";
        if (!engineCommand.contains(" -config")) {
          engineCommand += " \"serverUrl=https://katagotraining.org/\",";
        }
      }
    } else {
      engineCommand = Lizzie.config.contributeEnginePath + " contribute";
      boolean useConfigFile = Lizzie.config.contributeConfigPath.trim().length() > 0;
      if (useConfigFile) engineCommand += " -config " + Lizzie.config.contributeConfigPath;
      engineCommand += " -override-config ";
      if (!useConfigFile) engineCommand += "\"serverUrl=https://katagotraining.org/\",";
    }

    if (!Lizzie.config.contributeUseCommand || !Lizzie.config.contributeUsePureCommand) {
      engineCommand += "\"username=" + Lizzie.config.contributeUserName + "\",";
      engineCommand += "\"password=" + Lizzie.config.contributePassword + "\",";
      engineCommand += "\"maxSimultaneousGames=" + Lizzie.config.contributeBatchGames + "\",";
      engineCommand +=
          "\"includeOwnership=" + (Lizzie.config.contributeShowEstimate ? "true" : "false") + "\",";
      if (Lizzie.config.contributeDisableRatingMatches) engineCommand += "\"maxRatingMatches=0\",";
      engineCommand += "\"logGamesAsJson=true\"";
    }
    RemoteEngineData remoteData = Utils.getContributeRemoteEngineData();
    this.useJavaSSH = Lizzie.config.contributeUseCommand && remoteData.useJavaSSH;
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
    unParseGameInfos = new ArrayList<ContributeUnParseGameInfo>();
    timeStamp = new SimpleDateFormat("yyyy-MM-dd-HH").format(new Date());
    Lizzie.frame.isContributing = true;
    Lizzie.board.clearWithoutPrimaryEngineForwarding();
    startupBoard = GameEditSnapshot.capture(Lizzie.board);
    Menu.engineMenu.setText(Lizzie.resourceBundle.getString("Contribute.engineMenu.contributing"));
    Lizzie.frame.refresh();
    startEngine();
  }

  private synchronized void startEngine() {
    if (stopped) return;
    launches++;
    hasEternalTip = false;
    getVersion = false;
    paused = false;
    CommandLaunchHelper.LaunchSpec launchSpec =
        CommandLaunchHelper.prepare(Utils.splitCommand(engineCommand));
    commands = launchSpec.getCommandParts();
    if (!this.useJavaSSH && KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()) {
      return;
    }
    boolean ssh = useJavaSSH || EngineThreadPolicy.isExternalSshCommand(engineCommand);
    EngineCommandVisibility sharedVisibility =
        ssh ? EngineCommandVisibility.HIDDEN : EngineCommandVisibility.VISIBLE;
    String engineId =
        EngineObservation.restartInstance(
            this,
            "CONTRIBUTE",
            EngineBootstrapFacts.fromLaunch(
                engineCommand, "CONTRIBUTE", sharedVisibility, !useJavaSSH, launchSpec));
    EngineStartupDiagnostics.Attempt attempt =
        EngineStartupDiagnostics.getDefault()
            .begin(
                engineId, "CONTRIBUTE", commands, !useJavaSSH, EngineCommandVisibility.VISIBLE, ssh);
    this.currentAttempt = attempt;
    Launch launch = new Launch(attempt, launchSpec.getWorkingDirectory());
    active = launch;
    if (this.useJavaSSH) {
      this.javaSSH = new ContributeSSHController(this, this.ip, this.port);
      launch.ssh = this.javaSSH;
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
      if (loginStatus) {
        this.inputStream = new BufferedReader(new InputStreamReader(this.javaSSH.getStdout()));
        launch.stdin = this.javaSSH.getStdin();
        this.errorStream = new BufferedReader(new InputStreamReader(this.javaSSH.getSterr()));
        attempt.attachRemoteStreams(launches);
        javaSSHClosed = false;
      } else {
        javaSSHClosed = true;
        launch.error = "SSH login failed";
        attempt.fail("process-create", launch.error);
        beginDrain(launch);
        return;
      }
    } else {
      ProcessBuilder processBuilder = new ProcessBuilder(commands);
      CommandLaunchHelper.configureProcessBuilder(processBuilder, launchSpec);
      processBuilder.redirectErrorStream(false);
      attempt.capture(processBuilder);
      try {
        process = processBuilder.start();
        launch.process = process;
        attempt.attachProcess(process);
        AnalysisResourceCoordinator.processStarted(
            this,
            AnalysisResourceCoordinator.Purpose.OTHER,
            engineCommand,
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
      inputStream = new BufferedReader(new InputStreamReader(process.getInputStream()));
      launch.stdin = process.getOutputStream();
      errorStream = new BufferedReader(new InputStreamReader(process.getErrorStream()));
    }
    launch.stdout = inputStream;
    launch.stderr = errorStream;
    isNormalEnd = false;
    reader(launch, launch.stdout, false);
    reader(launch, launch.stderr, true);
    if (launch.process != null) launch.process.onExit().thenRun(() -> beginDrain(launch));
    publish(launch, () -> setTip(Lizzie.resourceBundle.getString("ContributeView.lblTip")));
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
              // Process cleanup can finish before EDT dispatch; collected output still belongs
              // to this launch until stop/replacement or a permanent failure invalidates it.
              if (ownsOutput(launch) && !launch.permanent())
                notification = consumeUiOutput(launch, line, stderr, outputJson, timely);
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
      int index = applyGameUpdate(json, contributeGames, unParseGameInfos);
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
        + " -cacerts \""
        + new File(new File(executable).getAbsoluteFile().getParentFile(), "cacert.pem")
        + "\"";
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
      if (!last.isPass || watchedHistory.getMainEnd().getData().lastMoveColor.isBlack() != last.isBlack) {
        appendMove(watchedHistory, game, last);
      }
    }
    var result = launch.readGameResult(path);
    game.pendingResult = result;
    LizzieFrame owner = Lizzie.frame;
    result.thenAcceptAsync(value -> finishGameResult(owner, launch, game, result, value),
        SwingUtilities::invokeLater);
    game.saved = false;
    autoSaveCompletedGame(game, index);
  }

  private void autoSaveCompletedGame(ContributeGameInfo game, int index) {
    if (Lizzie.config.contributeAutoSave && game.complete && !game.saved) saveGame(game, index);
  }

  private synchronized void finishGameResult(LizzieFrame owner, Launch launch, ContributeGameInfo game,
      CompletableFuture<String> result, String value) {
    if (game.pendingResult != result) return;
    game.pendingResult = null;
    if (!ownsSaveUi(owner) || launch.permanent()) return;
    if (isWatchedHistory(game)) {
      GameInfo info = watchedHistory.getGameInfo();
      // Preserve a result edited on the board while the engine's lookup was pending.
      if (Objects.equals(info.getResult(), game.gameResult)) info.setResult(value);
    }
    game.gameResult = value;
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

  private synchronized Launch activeLaunch() {
    return active;
  }

  public void slowQuit() {
    Launch launch = activeLaunch();
    if (launch == null) return;
    if (launch.slowQuitting) {
      Utils.showMsg(Lizzie.resourceBundle.getString("Contribute.slowQuit.repeatedly"));
    } else {
      launch.slowQuitting = launch.sendControlCommand("quit");
    }
  }

  public void togglePause() {
    Launch launch = activeLaunch();
    if (launch == null || !launch.sendControlCommand(paused ? "resume" : "pause")) return;
    if (paused) {
      paused = false;
      Lizzie.frame.isContributing = true;
      Menu.engineMenu.setText(
          Lizzie.resourceBundle.getString("Contribute.engineMenu.contributing"));
    } else {
      paused = true;
      Lizzie.frame.isContributing = false;
      Menu.engineMenu.setText(Lizzie.resourceBundle.getString("Menu.noEngine"));
    }

    if (Lizzie.frame.contributeView != null) Lizzie.frame.contributeView.setBtnPauseResume(paused);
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
    lifecycle.shutdownNow();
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

  private static void logFailure(boolean sshSource, String description, Throwable failure) {
    if (sshSource) {
      org.slf4j.LoggerFactory.getLogger(ContributeEngine.class)
          .warn("{}: error={}", description, failure.getClass().getSimpleName());
    } else {
      failure.printStackTrace();
    }
  }


  public boolean getJsonGameInfo(
      JSONObject jsonInfo,
      ArrayList<ContributeGameInfo> games,
      ArrayList<ContributeUnParseGameInfo> unParseInfos) {
    return applyGameUpdate(jsonInfo, games, unParseInfos) >= 0;
  }

  private static int gameIndex(List<ContributeGameInfo> games, String id) {
    for (int i = 0; i < games.size(); i++) {
      if (id.equals(games.get(i).gameId)) return i;
    }
    return -1;
  }

  private int applyGameUpdate(JSONObject jsonInfo, ArrayList<ContributeGameInfo> games,
      ArrayList<ContributeUnParseGameInfo> unParseInfos) {
    if (jsonInfo == null) return -1;
    try {
      boolean sshSource =
          active != null
              ? active.diagnostic.isSsh()
              : useJavaSSH || EngineThreadPolicy.isExternalSshCommand(engineCommand);
      String gameId = jsonInfo.getString("gameId");
      int index = gameIndex(games, gameId);
      if (index >= 0) {
        ContributeGameInfo currentGame = games.get(index);
        // An update received after autosave was disabled belongs to a later, unsaved version.
        if (!Lizzie.config.contributeAutoSave) flushAutomaticFollowUp(currentGame, index);
        currentGame.sshSource |= sshSource;
        if (tryToParseJsonGame(currentGame, false, jsonInfo, unParseInfos, false)) {
          tryToUseUnParseGameInfos(currentGame, unParseInfos);
          // A finish on stderr can precede the last move updates on stdout.
          currentGame.saved = false;
          if (isWatchedHistory(currentGame)) {
            setGameToBoard(currentGame, watchingGameIndex, false);
            if (Lizzie.config.contributeWatchAlwaysLastMove)
              if (Lizzie.board.getHistory().getCurrentHistoryNode().next().isPresent()
                  && !Lizzie.board
                      .getHistory()
                      .getCurrentHistoryNode()
                      .next()
                      .get()
                      .next()
                      .isPresent()) Lizzie.board.nextMove(true);
          }
        } else return -1;
        return index;
      }
      ContributeGameInfo currentGame = new ContributeGameInfo();
      currentGame.sshSource = sshSource;
      if (!tryToParseJsonGame(currentGame, true, jsonInfo, unParseInfos, false)) return -1;
      games.add(currentGame);
      return games.size() - 1;
    } catch (Exception e) {
      return -1;
    }
  }

  private void tryToUseUnParseGameInfos(
      ContributeGameInfo currentGame, ArrayList<ContributeUnParseGameInfo> unParseInfos) {
    ContributeUnParseGameInfo unUsedParseInfo = null;
    if (!unParseInfos.isEmpty()) {
      for (ContributeUnParseGameInfo unParseInfo : unParseInfos) {
        if (unParseInfo.gameId.equals(currentGame.gameId)
            && !unParseInfo.used
            && !unParseInfo.skip) {
          unUsedParseInfo = unParseInfo;
          break;
        }
      }
    }
    if (unUsedParseInfo == null) return;
    if (tryToParseJsonGame(currentGame, false, unUsedParseInfo.gameInfo, unParseInfos, true)) {
      unUsedParseInfo.used = true;
      unParseInfos.remove(unUsedParseInfo);
      for (ContributeUnParseGameInfo info : unParseInfos) {
        if (info.gameId.equals(currentGame.gameId)) info.skip = false;
      }
    } else {
      unUsedParseInfo.skip = true;
      tryToUseUnParseGameInfos(currentGame, unParseInfos);
    }
  }

  private boolean tryToParseJsonGame(
      ContributeGameInfo currentGame,
      boolean newGame,
      JSONObject jsonInfo,
      ArrayList<ContributeUnParseGameInfo> unParseInfos,
      boolean fromUnParsedInfo) {
    boolean success = true;
    // 从jsonInfo中解析已有的一局,更新currentGame,如果isWatching,更新到界面上
    if (newGame) {
      currentGame.gameId = jsonInfo.getString("gameId");
      currentGame.blackPlayer = getModelName(jsonInfo.getString("blackPlayer"));
      currentGame.whitePlayer = getModelName(jsonInfo.getString("whitePlayer"));
      currentGame.sizeX = jsonInfo.getInt("boardXSize");
      currentGame.sizeY = jsonInfo.getInt("boardYSize");
      currentGame.rules = jsonInfo.getJSONObject("rules");
      currentGame.komi = currentGame.rules.getDouble("komi");
      currentGame.isRatingGame = !currentGame.blackPlayer.equals(currentGame.whitePlayer);
    }
    JSONArray initStones = jsonInfo.getJSONArray("initialStones");
    if (initStones.length() > 0) {
      ArrayList<ContributeMoveInfo> initStoneList = new ArrayList<ContributeMoveInfo>();
      for (int i = 0; i < initStones.length(); i++) {
        ContributeMoveInfo move = new ContributeMoveInfo();
        List<Object> moveInfo = initStones.getJSONArray(i).toList();
        move.isBlack = moveInfo.get(0).toString().equals("B");
        move.pos = Board.convertNameToCoordinates(moveInfo.get(1).toString(), currentGame.sizeY);
        move.isPass = move.pos[0] < 0;
        initStoneList.add(move);
      }
      currentGame.initMoveList = initStoneList;
    }
    JSONArray historyMoves = jsonInfo.getJSONArray("moves");
    ArrayList<ContributeMoveInfo> historyMoveList = new ArrayList<ContributeMoveInfo>();
    if (historyMoves.length() > 0) {
      for (int i = 0; i < historyMoves.length(); i++) {
        ContributeMoveInfo move = new ContributeMoveInfo();
        List<Object> moveInfo = historyMoves.getJSONArray(i).toList();
        move.isBlack = moveInfo.get(0).toString().equals("B");
        move.pos = Board.convertNameToCoordinates(moveInfo.get(1).toString(), currentGame.sizeY);
        move.isPass = move.pos[0] < 0;
        historyMoveList.add(move);
      }
    }
    if (newGame) {
      currentGame.moveList = historyMoveList;
    }
    if (newGame || (compareMoveList(historyMoveList, currentGame.moveList))) {
      // 成功,获取最后一手和bestmoves
      ContributeMoveInfo move = new ContributeMoveInfo();
      List<Object> lastMove = jsonInfo.getJSONArray("move").toList();
      move.isBlack = lastMove.get(0).toString().equals("B");
      move.pos = Board.convertNameToCoordinates(lastMove.get(1).toString(), currentGame.sizeY);
      move.isPass = move.pos[0] < 0;
      JSONArray moveInfos = jsonInfo.getJSONArray("moveInfos");
      move.candidates = Utils.getBestMovesFromJsonArray(moveInfos, false, move.isBlack);
      if (jsonInfo.has("ownership")) {
        JSONArray ownershipInfos = jsonInfo.getJSONArray("ownership");
        ArrayList<Double> ownershipArray =
            Utils.getOwnershipArrayFromJsonArray(
                ownershipInfos, move.isBlack, failure ->
                    logFailure(currentGame.sshSource, "Invalid contribution ownership", failure));
        if (ownershipArray != null) {
          move.hasOwnership = true;
          move.ownershipArray = ownershipArray;
        } else move.hasOwnership = false;
      }
      currentGame.moveList.add(move);
    } else if (!fromUnParsedInfo) {
      ContributeUnParseGameInfo unParseInfo = new ContributeUnParseGameInfo();
      unParseInfo.gameId = jsonInfo.getString("gameId");
      unParseInfo.gameInfo = jsonInfo;
      unParseInfos.add(unParseInfo);
      success = false;
    }
    return success;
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

  private boolean compareMoveList(
      ArrayList<ContributeMoveInfo> list1, ArrayList<ContributeMoveInfo> list2) {
    if (list1 == null && list2 == null) return true;
    if (list1 == null && list2 != null && list2.isEmpty()) return true;
    if (list1 != null && list1.isEmpty() && list2 == null) return true;
    if (list1 != null && list1.isEmpty() && list2 != null && list2.isEmpty()) return true;
    if (list1 == null && list2 != null || list1 != null && list2 == null) return false;
    if (list1.size() != list2.size()) return false;
    for (int i = 0; i < list1.size(); i++) {
      ContributeMoveInfo move1 = list1.get(i);
      ContributeMoveInfo move2 = list2.get(i);
      if (move1.isBlack != move2.isBlack
          || move1.isPass != move2.isPass
          || move1.pos[0] != move2.pos[0]
          || move1.pos[1] != move2.pos[1]) return false;
    }
    return true;
  }

  public synchronized void setGameToBoard(ContributeGameInfo game, int index, boolean saveGame) {
    ArrayList<ContributeMoveInfo> remainList = new ArrayList<ContributeMoveInfo>();
    if (isWatchedHistory(game)
        && Board.boardWidth == currentWatchGame.sizeX
        && Board.boardHeight == currentWatchGame.sizeY
        && isContributeGameAndCurrentBoardSame(game, remainList)) {
      if (remainList != null && remainList.size() > 0) {
        appendMoves(watchedHistory, game, remainList, !game.complete);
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
      String rules = populateGameHistory(watchedHistory, game);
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

  private String populateGameHistory(BoardHistoryList history, ContributeGameInfo game) {
    history.getStart().getData().addProperty("DZ", game.isRatingGame ? "KB" : "G");
    var info = history.getGameInfo();
    info.setPlayerBlack(game.blackPlayer.replace(" ", ""));
    info.setPlayerWhite(game.whitePlayer.replace(" ", ""));
    info.setKomiNoMenu(game.komi);
    if (game.complete) info.setResultNoUI(game.gameResult);
    String rules = Utils.getRuleString(game.rules, failure ->
        logFailure(game.sshSource, "Invalid contribution rules", failure));
    history.getStart().getData().comment =
        rules + "\r\n" + Lizzie.resourceBundle.getString("ContributeView.lblKomi") + game.komi;
    appendMoves(history, game, game.initMoveList, false);
    appendMoves(history, game, game.moveList, !game.complete);
    return rules;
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
        writes.add(submitCapturedGame(game, i, saveSource(game), owner));
      } catch (IOException | RuntimeException failure) {
        logSaveFailure(directory, failure, game.sshSource);
        writes.add(CompletableFuture.failedFuture(failure));
        break;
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
    PendingGameSave previous = pendingGameSaves == null ? null : pendingGameSaves.get(game);
    if (previous == null) {
      try {
        submitCapturedGame(game, index, saveSource(game), owner);
      } catch (IOException | RuntimeException failure) {
        logSaveFailure(contributionSaveDirectory(), failure, game.sshSource);
      }
      return;
    }
    if (previous.version.matches(game)) return;

    SaveSource source = saveSource(game);
    GameSaveVersion version = GameSaveVersion.capture(game, source.result());
    if (previous.deferred != null) {
      SgfSaveCoordinator.renewContribution(previous.completion);
      previous.version = version;
      previous.deferred = source;
      return;
    }
    // Player names may change before capture. The game number and ID are already fixed.
    PendingGameSave next = reserveGameSave(game, index, owner, gameFilePrefix(game, index), version);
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
      pending.version = GameSaveVersion.capture(game, source.result());
      pending.file.complete(file);
    } catch (IOException | RuntimeException failure) {
      pending.file.completeExceptionally(failure);
    }
  }

  private SaveSource saveSource(ContributeGameInfo game) {
    var result = game.pendingResult;
    if (result == null) result = CompletableFuture.completedFuture(game.gameResult);
    return new SaveSource(isWatchedHistory(game) ? watchedHistory : null, result);
  }

  private ContributionFile captureGameSave(ContributeGameInfo game, int index, SaveSource source)
      throws IOException {
    BoardHistoryList history = source.displayed();
    if (history == null) {
      history = new BoardHistoryList(BoardData.empty(game.sizeX, game.sizeY));
      populateGameHistory(history, game);
    }
    var info = history.getGameInfo();
    var result = source.result();
    String prefix = gameFilePrefix(game, index) + getShortName(info.getPlayerBlack())
        + "_VS_" + getShortName(info.getPlayerWhite());
    return new ContributionFile(contributionSaveDirectory(), prefix,
        game.complete ? result : CompletableFuture.completedFuture(info.getResult()),
        SGFParser.captureSnapshot(Lizzie.board, history, false, false, false));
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
    ContributionFile file = captureGameSave(game, index, source);
    GameSaveVersion version = GameSaveVersion.capture(game, source.result());
    PendingGameSave pending = pendingGameSaves == null ? null : pendingGameSaves.get(game);
    if (pending != null && pending.deferred != null) {
      // Save All replaces an unfrozen automatic request at the explicit request's position.
      SgfSaveCoordinator.renewContribution(pending.completion);
      pending.deferred = null;
      pending.sshSource |= game.sshSource;
      pending.version = version;
    } else {
      pending = reserveGameSave(game, index, owner, file.namePrefix() + "(", version);
    }
    pending.file.complete(file);
    return pending.completion;
  }

  private PendingGameSave reserveGameSave(ContributeGameInfo game, int index, LizzieFrame owner,
      String prefix, GameSaveVersion version) {
    if (pendingGameSaves == null) pendingGameSaves = new IdentityHashMap<>();
    var pending = new PendingGameSave(game, owner, prefix, version);
    pendingGameSaves.put(game, pending);
    pending.completion.whenComplete((ignored, failure) -> {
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

  private static void logSaveFailure(Path target, Throwable failure, boolean sshSource) {
    var logger = org.slf4j.LoggerFactory.getLogger(ContributeEngine.class);
    if (sshSource) {
      logger.warn("Could not save contribution SGF: error={}", failure.getClass().getSimpleName());
    } else {
      logger.warn("Could not save contribution SGF: {}", target, failure);
    }
  }

  private String getShortName(String name) {
    if (name.length() > 19) return name.substring(0, 19);
    else return name;
  }

  private static void appendMove(BoardHistoryList history, ContributeGameInfo game,
      ContributeMoveInfo move) {
    Stone color = move.isBlack ? Stone.BLACK : Stone.WHITE;
    if (move.isPass) {
      history.pass(color, false, false, false, true);
    } else {
      history.place(move.pos[0], move.pos[1], color, false, false, true,
          false, game.rules.optBoolean(KataGoRules.SUICIDE, false));
    }
  }

  private void appendMoves(BoardHistoryList history, ContributeGameInfo game,
      List<ContributeMoveInfo> moves, boolean holdLastMove) {
    if (moves == null) return;
    for (int i = 0; i < moves.size(); i++) {
      ContributeMoveInfo move = moves.get(i);
      if (move.candidates != null) {
        var node = history.getMainEnd();
        node.getData().tryToSetContributedBestMoves(
            move.candidates, game.analysisPlayer(move.isBlack), history,
            game.sshSource ? EngineCommandVisibility.HIDDEN : EngineCommandVisibility.VISIBLE,
            move.hasOwnership ? move.ownershipArray : null);
        if (node.getData().getPlayouts() > 0) {
          node.getData().setGeneratedComment(() -> SGFParser.formatCommentPk(node, history));
        }
      }
      if (!holdLastMove || i < moves.size() - 1) appendMove(history, game, move);
    }
  }

  class sameStatus {
    boolean isSame;
    boolean historyExhausted;
    BoardHistoryNode startNode;
  }

  private boolean isContributeGameAndCurrentBoardSame(
      ContributeGameInfo watchGame, ArrayList<ContributeMoveInfo> remainList) {
    sameStatus status = new sameStatus();
    status.isSame = true;
    status.startNode = skipStaticSnapshotAnchors(Lizzie.board.getHistory().getStart());
    if (watchGame.initMoveList != null && watchGame.initMoveList.size() > 0) {
      status = compareListAndNode(watchGame.initMoveList, status, remainList);
    }
    if (watchGame.moveList != null && watchGame.moveList.size() > 0) {
      status = compareListAndNode(watchGame.moveList, status, remainList);
    }
    return status.isSame;
  }

  private sameStatus compareListAndNode(
      ArrayList<ContributeMoveInfo> list,
      sameStatus status,
      ArrayList<ContributeMoveInfo> remainList) {
    if (status.historyExhausted) {
      getRemainList(list, remainList, 0);
      return status;
    }
    for (int i = 0; i < list.size(); i++) {
      ContributeMoveInfo move = list.get(i);
      status.startNode = skipStaticSnapshotAnchors(status.startNode);
      BoardData nodeData = status.startNode.getData();
      if (!isReplayableHistoryAction(nodeData)) {
        getRemainList(list, remainList, i);
        return status;
      }
      if (nodeMatchesMove(nodeData, move)) {
        Optional<BoardHistoryNode> nextNode = nextHistoryActionNode(status.startNode);
        if (nextNode.isPresent()) {
          status.startNode = nextNode.get();
        } else {
          status.historyExhausted = true;
          getRemainList(list, remainList, i + 1);
          return status;
        }
        continue;
      }
      status.isSame = false;
      return status;
    }
    return status;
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

  private BoardHistoryNode skipStaticSnapshotAnchors(BoardHistoryNode startNode) {
    BoardHistoryNode node = startNode;
    while (node.next().isPresent() && !isReplayableHistoryAction(node.getData())) {
      node = node.next().get();
    }
    return node;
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

  private void getRemainList(
      ArrayList<ContributeMoveInfo> list, ArrayList<ContributeMoveInfo> remainList, int i) {
    for (; i < list.size(); i++) {
      remainList.add(list.get(i));
    }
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
