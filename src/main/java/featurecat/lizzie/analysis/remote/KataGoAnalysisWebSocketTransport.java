package featurecat.lizzie.analysis.remote;

import featurecat.lizzie.analysis.EngineSetup;
import featurecat.lizzie.analysis.GtpCommandText;
import featurecat.lizzie.analysis.KataGoRules;
import featurecat.lizzie.logging.NetworkEndpointCategory;
import featurecat.lizzie.logging.NetworkObservation;
import featurecat.lizzie.util.NetworkProxy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

/** Adapts KaTrain-compatible KataGo Analysis Engine WebSocket links to Lizzie's GTP flow. */
public class KataGoAnalysisWebSocketTransport implements EngineTransport {
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(20);
  private static final Duration STOP_TIMEOUT = Duration.ofSeconds(20);
  private static final int DEFAULT_BOARD_SIZE = 19;
  private static final int LIVE_ANALYSIS_MAX_VISITS = 10_000_000;
  private static final double DEFAULT_MOVE_MAX_TIME = 1e20;
  private static final long DEFAULT_MOVE_MAX_VISITS = 256;
  private static final long MAX_MOVE_MAX_VISITS = 1L << 50;
  private static final double DEFAULT_PLAYOUT_DOUBLING_ADVANTAGE = 0.0;
  private static final double DEFAULT_ANALYSIS_WIDE_ROOT_NOISE = 0.04;
  private static final String CHINESE_RULES =
      KataGoRules.parse("chinese").orElseThrow().toGtpArgument();
  private static final String SGF_COORD_ALPHABET =
      "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
  private static final Pattern SNAPSHOT_SGF_PATTERN =
      Pattern.compile(
          "^\\(;FF\\[4\\]GM\\[1\\]CA\\[UTF-8\\]SZ\\[(\\d+(?::\\d+)?)\\]"
              + "(?:KM\\[([-+]?(?:\\d+(?:\\.\\d*)?|\\.\\d+))\\])?PL\\[([BW])\\]"
              + "((?:AB\\[[^\\]]+\\])*(?:AW\\[[^\\]]+\\])*)\\)$");
  private static final Pattern SNAPSHOT_STONE_PATTERN = Pattern.compile("(AB|AW)\\[([^\\]]+)\\]");

  private final URI remoteUri;
  private final HttpClient httpClient;
  private final BlockingByteInputStream stdout = new BlockingByteInputStream();
  private final BlockingByteInputStream stderr = new BlockingByteInputStream();
  private final GtpCommandOutputStream stdin = new GtpCommandOutputStream();
  private final AtomicLong queryCounter = new AtomicLong();
  private final AtomicBoolean open = new AtomicBoolean(false);
  // Only socket ownership and terminal state use this lock. Never hold it for commands,
  // observers or socket I/O: abort must remain independent of a blocked command/close callback.
  private final Object socketLifecycle = new Object();
  private boolean gracefulCloseStarted;
  private boolean abortStarted;
  private final StringBuilder incomingText = new StringBuilder();
  private final List<Move> initialStones = new ArrayList<>();
  private final List<Move> moves = new ArrayList<>();

  private volatile WebSocket webSocket;
  private int boardWidth = DEFAULT_BOARD_SIZE;
  private int boardHeight = DEFAULT_BOARD_SIZE;
  private double komi = 7.5;
  private String rules = CHINESE_RULES;
  private QueryParameters queryParameters = QueryParameters.defaults();
  private volatile ActiveQuery activeQuery;
  private String snapshotInitialPlayer = "";

  public KataGoAnalysisWebSocketTransport(String remoteUrl) throws IOException {
    this(
        remoteUrl,
        NetworkProxy.configure(HttpClient.newBuilder()).connectTimeout(CONNECT_TIMEOUT).build());
  }

  KataGoAnalysisWebSocketTransport(String remoteUrl, HttpClient httpClient) throws IOException {
    String normalized = RemoteComputeConfig.normalizeCustomWebSocketUrl(remoteUrl);
    if (!RemoteComputeConfig.isCustomWebSocketUrl(normalized)) {
      throw new IOException("自建算力链接必须以 ws:// 或 wss:// 开头。");
    }
    this.remoteUri = URI.create(normalized);
    this.httpClient = httpClient;
  }

  public static KataGoAnalysisWebSocketTransport fromSavedConfig() throws IOException {
    RemoteComputeConfig.State state = RemoteComputeConfig.load();
    return new KataGoAnalysisWebSocketTransport(state.customRemoteCode);
  }

  @Override
  public void start() throws IOException {
    start(ignored -> {});
  }

  @Override
  public void start(Consumer<CompletableFuture<Void>> pendingStartup) throws IOException {
    long started = System.nanoTime();
    boolean recorded = false;
    CompletableFuture<Void> connectionSettled = new CompletableFuture<>();
    CompletableFuture<Void> waiterSettled = new CompletableFuture<>();
    CompletableFuture<Void> settled = CompletableFuture.allOf(connectionSettled, waiterSettled);
    CompletableFuture<Void> connected = null;
    try {
      // The caller owns this completion before connecting can create any resource. A timed-out
      // or interrupted waiter must not retire that ownership while buildAsync can still succeed.
      pendingStartup.accept(settled);
      connected =
          httpClient
              .newWebSocketBuilder()
              .connectTimeout(CONNECT_TIMEOUT)
              .buildAsync(remoteUri, new Listener())
              .handle((socket, failure) -> {
                if (failure != null) {
                  connectionSettled.complete(null);
                  throw new CompletionException(failure);
                }
                boolean accepted;
                try {
                  accepted = publishConnectedSocket(socket);
                } catch (RuntimeException | Error cleanupFailure) {
                  connectionSettled.completeExceptionally(cleanupFailure);
                  throw cleanupFailure;
                }
                connectionSettled.complete(null);
                if (!accepted) {
                  throw new CompletionException(new IOException("自建算力在连接完成前已断开。"));
                }
                return null;
              });
      connected.get(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      recordConnect("ok", started);
      recorded = true;
      writeStderrLine(
          java.text.MessageFormat.format(
              RemoteComputeConfig.localizedText(
                  "RemoteCompute.status.customConnected", "Custom compute connected: {0}"),
              RemoteComputeConfig.displayNameForCustomWebSocketUrl(remoteUri.toString())));
    } catch (Exception e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      try {
        abort();
      } catch (RuntimeException cleanupFailure) {
        waiterSettled.completeExceptionally(cleanupFailure);
        e.addSuppressed(cleanupFailure);
      } catch (Error cleanupFailure) {
        waiterSettled.completeExceptionally(cleanupFailure);
        throw cleanupFailure;
      }
      if (connected == null) connectionSettled.complete(null);
      if (!recorded) {
        recordConnect("failed", started);
      }
      throw new IOException("连接自建算力失败，请检查 ws/wss 链接是否可用。", e);
    } finally {
      waiterSettled.complete(null);
    }
  }

  private boolean publishConnectedSocket(WebSocket connected) {
    boolean accepted;
    synchronized (socketLifecycle) {
      accepted = !gracefulCloseStarted && !abortStarted;
      if (accepted) {
        webSocket = connected;
        open.set(true);
      }
    }
    if (!accepted) {
      // The completion callback still owns this rejected socket, even if start() has returned.
      // Only finish its startup completion after the physical channel has been aborted.
      connected.abort();
    }
    return accepted;
  }

  @Override
  public InputStream stdout() {
    return stdout;
  }

  @Override
  public OutputStream stdin() {
    return stdin;
  }

  @Override
  public InputStream stderr() {
    return stderr;
  }

  @Override
  public boolean isOpen() {
    return open.get() && webSocket != null;
  }

  @Override
  public String description() {
    return RemoteComputeConfig.displayNameForCustomWebSocketUrl(remoteUri.toString());
  }

  @Override
  public void close() {
    WebSocket current;
    synchronized (socketLifecycle) {
      if (abortStarted || gracefulCloseStarted) {
        return;
      }
      gracefulCloseStarted = true;
      open.set(false);
      // Keep the exact socket reachable while a graceful handshake is pending, so abort
      // can take ownership even if command completion or sendClose is blocked.
      current = webSocket;
    }
    terminateTransport(current, true);
  }

  @Override
  public void abort() {
    WebSocket current;
    synchronized (socketLifecycle) {
      if (abortStarted) {
        return;
      }
      abortStarted = true;
      open.set(false);
      current = webSocket;
      webSocket = null;
    }
    terminateTransport(current, false);
  }

  private void terminateTransport(WebSocket current, boolean sendClose) {
    if (!sendClose) {
      // The hard-abort path must not wait for a synchronized command/close callback that may itself
      // be stalled in sendClose. Socket ownership was already detached under socketLifecycle.
      ActiveQuery query = activeQuery;
      if (query != null) {
        cancelStopTimeout(query);
        query.completed = true;
        if (activeQuery == query) {
          activeQuery = null;
        }
      }
      try {
        if (current != null) {
          current.abort();
        }
      } finally {
        stdout.finish();
        stderr.finish();
      }
      return;
    }
    synchronized (this) {
      ActiveQuery query = activeQuery;
      if (query != null) {
        completeActiveQuery(query);
      }
    }
    if (current != null) {
      try {
        current.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
      } catch (Exception ignored) {
      }
    }
    stdout.finish();
    stderr.finish();
  }

  private synchronized void handleCommandLine(String rawLine) {
    GtpCommandText parsed = GtpCommandText.parse(rawLine);
    if (parsed.payload().isEmpty() && parsed.wireId().isEmpty()) {
      return;
    }
    if (!parsed.hasSupportedId()) {
      writeError("", "invalid GTP command ID");
      return;
    }
    String responseId = parsed.id() == GtpCommandText.NO_ID ? "" : Integer.toString(parsed.id());
    String line = parsed.payload();
    String lower = line.toLowerCase(Locale.ROOT);
    // Even a rejected rules write is a drain boundary for the GUI. Keep subsequent commands
    // ordered behind it, including readbacks and stop, until both terminal events arrive.
    // quit still tears down immediately; failure/close discards the deferred work.
    if (!lower.equals("quit") && activeQuery != null
        && (parsed.mutatesRules() || !activeQuery.commandsAfterQuery.isEmpty())) {
      activeQuery.commandsAfterQuery.addLast(rawLine);
      requestStop(null);
      return;
    }
    try {
      if (line.isEmpty()) {
        writeError(responseId, "empty command");
      } else if (lower.equals("name")) {
        writeOk(responseId, "KataGo");
      } else if (lower.equals("protocol_version")) {
        writeOk(responseId, "2");
      } else if (lower.equals("version")) {
        // This is the GTP contract implemented here, not the remote Analysis API backend's version.
        writeOk(responseId, "1.18.2+kg-next-analysis-adapter");
      } else if (lower.equals("list_commands")) {
        writeOk(
            responseId,
            "protocol_version\nname\nversion\nlist_commands\nboardsize\nrectangular_boardsize\n"
                + "komi\nkata-get-rules\nkata-get-param\nkata-get-param-state\n"
                + "kata-set-param\nkata-set-params\nkata-set-rules\n"
                + "clear_board\nset_position\nkg-set-player-to-move\nloadsgf\nplay\nundo\n"
                + "kata-analyze\n"
                + "kata-genmove_analyze\n"
                + "genmove\nkata-list_time_settings\nkata-time_settings\nstop\nquit");
      } else if (lower.equals("kata-list_time_settings")) {
        writeOk(responseId, "none");
      } else if (lower.startsWith("boardsize ")) {
        int size = parseIntToken(line, 1, DEFAULT_BOARD_SIZE);
        boardWidth = Math.max(1, size);
        boardHeight = Math.max(1, size);
        initialStones.clear();
        moves.clear();
        snapshotInitialPlayer = "";
        writeOk(responseId, "");
      } else if (lower.startsWith("rectangular_boardsize ")) {
        boardWidth = Math.max(1, parseIntToken(line, 1, DEFAULT_BOARD_SIZE));
        boardHeight = Math.max(1, parseIntToken(line, 2, DEFAULT_BOARD_SIZE));
        initialStones.clear();
        moves.clear();
        snapshotInitialPlayer = "";
        writeOk(responseId, "");
      } else if (lower.startsWith("komi ")) {
        komi = parseDoubleToken(line, 1, komi);
        writeOk(responseId, "");
      } else if (lower.equals("kata-get-rules")) {
        writeOk(responseId, rules);
      } else if (lower.equals("kata-get-param") || lower.startsWith("kata-get-param ")) {
        writeKnownKataGoParam(responseId, line);
      } else if (lower.equals("kata-get-param-state") || lower.startsWith("kata-get-param-state ")) {
        writeKataGoParamState(responseId, line);
      } else if (lower.startsWith("kata-set-rules ")) {
        rules = normalizeRules(line.substring(line.indexOf(' ') + 1).trim());
        writeOk(responseId, "");
      } else if (lower.equals("kata-set-param") || lower.startsWith("kata-set-param ")) {
        setKataGoParam(responseId, line);
      } else if (lower.equals("kata-set-params") || lower.startsWith("kata-set-params ")) {
        setKataGoParams(responseId, line);
      } else if (lower.equals("kata-time_settings none")) {
        writeOk(responseId, "");
      } else if (lower.equals("kata-time_settings") || lower.startsWith("kata-time_settings ")) {
        writeError(responseId, "websocket analysis adapter supports only kata-time_settings none");
      } else if (lower.equals("time_settings") || lower.startsWith("time_settings ")) {
        writeError(responseId, "time_settings unsupported by websocket analysis adapter");
      } else if (lower.equals("time_left") || lower.startsWith("time_left ")) {
        writeError(responseId, "time_left unsupported by websocket analysis adapter");
      } else if (lower.equals("clear_board")) {
        initialStones.clear();
        moves.clear();
        snapshotInitialPlayer = "";
        writeOk(responseId, "");
      } else if (lower.equals("set_position") || lower.startsWith("set_position ")) {
        List<Move> position = parseSetPosition(line);
        initialStones.clear();
        initialStones.addAll(position);
        moves.clear();
        snapshotInitialPlayer = "";
        writeOk(responseId, "");
      } else if (parsed.verb().equals("kg-set-player-to-move")) {
        setPlayerToMove(responseId, line);
      } else if (parsed.verb().equalsIgnoreCase("loadsgf")) {
        // This adapter opens a local file, not an ASCII GTP engine path. Preserve Unicode and
        // '#' in existing snapshot paths while sharing the ID/verb interpretation above.
        String[] literal = GtpCommandText.literalPayload(rawLine).split("\\s+", 2);
        loadSnapshotSgf(literal.length == 2 ? literal[1] : "");
        writeOk(responseId, "");
      } else if (lower.startsWith("play ")) {
        String color = normalizeColor(token(line, 1, ""));
        String move = token(line, 2, "");
        if (color.isEmpty() || move.isEmpty()) {
          writeError(responseId, "invalid play command");
        } else {
          moves.add(new Move(color, move));
          writeOk(responseId, "");
        }
      } else if (lower.equals("undo")) {
        if (!moves.isEmpty()) {
          moves.remove(moves.size() - 1);
        }
        writeOk(responseId, "");
      } else if (lower.startsWith("kata-raw-nn")) {
        writeError(responseId, "kata-raw-nn unsupported by websocket analysis adapter");
      } else if (parsed.verb().equalsIgnoreCase("kata-analyze")) {
        startAnalysis(responseId, line, false);
      } else if (lower.startsWith("kata-genmove_analyze ") || lower.startsWith("genmove ")) {
        startAnalysis(responseId, line, true);
      } else if (lower.equals("stop") || lower.equals("stop-ponder")) {
        requestStop(responseId);
      } else if (lower.equals("quit")) {
        writeOk(responseId, "");
        close();
      } else {
        writeError(responseId, "unknown command");
      }
    } catch (Exception e) {
      writeError(
          responseId,
          e.getLocalizedMessage() == null ? e.getClass().getSimpleName() : e.getLocalizedMessage());
    }
  }

  private void startAnalysis(String responseId, String command, boolean genmove)
      throws IOException {
    WebSocket current = webSocket;
    if (!open.get() || current == null) {
      throw new IOException("自建算力未连接。");
    }
    if (activeQuery != null) {
      throw new IOException("another websocket analysis query is still active");
    }
    long querySequence = queryCounter.incrementAndGet();
    String queryId = "lz-ws-" + querySequence;
    String player = playerToken(command, genmove);
    QueryParameters parameterSnapshot = queryParameters;
    ActiveQuery queryContext =
        new ActiveQuery(querySequence, queryId, responseId, genmove, player, parameterSnapshot);
    activeQuery = queryContext;
    boolean ownership = command.toLowerCase(Locale.ROOT).contains("ownership true");
    int intervalCentisec = Math.max(10, analyzeIntervalCentisec(command, genmove));
    JSONObject query =
        buildAnalysisQuery(
            queryId, genmove, ownership, intervalCentisec, player, queryContext.parameterSnapshot);
    try {
      String payload = query.toString();
      NetworkObservation.traceWebSocketFrame(true, payload.length());
      current
          .sendText(payload, true)
          .whenComplete((ignored, failure) -> completeAnalysisSend(queryContext, failure));
    } catch (RuntimeException failure) {
      failActiveQuery(queryContext, "发送分析请求失败：" + summarize(failure.getMessage()));
    }
  }

  private synchronized void completeAnalysisSend(ActiveQuery query, Throwable failure) {
    if (activeQuery != query || query.completed) {
      return;
    }
    if (failure != null) {
      failActiveQuery(query, "发送分析请求失败：" + summarize(failure.getMessage()));
      return;
    }
    query.sendCompleted = true;
    while (!query.pendingResponses.isEmpty()
        && !isAnalysisPayload(query, query.pendingResponses.get(0))) {
      processWebSocketResponse(query.pendingResponses.remove(0));
      if (activeQuery != query || query.completed) {
        return;
      }
    }
    if (!query.genmove) {
      appendStdout("=" + safeResponseId(query.gtpResponseId) + "\n");
      query.responseStarted = true;
    }
    while (!query.pendingResponses.isEmpty() && activeQuery == query && !query.completed) {
      processWebSocketResponse(query.pendingResponses.remove(0));
    }
  }

  private void writeKnownKataGoParam(String responseId, String command) {
    String param = token(command, 1, "");
    if ("maxTime".equals(param)) {
      writeOk(responseId, Double.toString(queryParameters.moveMaxTime()));
    } else if ("maxVisits".equals(param)) {
      writeOk(responseId, Long.toString(queryParameters.moveMaxVisits()));
    } else if ("playoutDoublingAdvantage".equals(param)) {
      writeOk(responseId, Double.toString(queryParameters.playoutDoublingAdvantage()));
    } else if ("analysisWideRootNoise".equals(param)) {
      writeOk(responseId, Double.toString(queryParameters.analysisWideRootNoise()));
    } else {
      writeError(responseId, "unknown parameter");
    }
  }

  private void setKataGoParam(String responseId, String command) {
    String param = token(command, 1, "");
    String value = token(command, 2, "");
    if (!token(command, 3, "").isEmpty()) {
      throw new IllegalArgumentException("invalid parameter value");
    }
    queryParameters = updatedKataGoParam(queryParameters, param, value, false);
    writeOk(responseId, "");
  }

  private void writeKataGoParamState(String responseId, String command) {
    String param = token(command, 1, "");
    if (param.isEmpty() || !token(command, 2, "").isEmpty()) {
      throw new IllegalArgumentException("expected one parameter name");
    }
    double value;
    if ("playoutDoublingAdvantage".equals(param)) {
      value = queryParameters.playoutDoublingAdvantage();
    } else if ("analysisWideRootNoise".equals(param)) {
      value = queryParameters.analysisWideRootNoise();
    } else {
      throw new IllegalArgumentException("unknown parameter");
    }
    // Each query explicitly carries these values, so the adapter's configured state is numeric.
    writeOk(
        responseId,
        new JSONObject()
            .put("value", value)
            .put("configuredValue", Double.toString(value))
            .toString());
  }

  private void setKataGoParams(String responseId, String command) {
    int separator = command.indexOf(' ');
    if (separator < 0) {
      throw new IllegalArgumentException("expected parameter JSON object");
    }
    JSONTokener tokens = new JSONTokener(command.substring(separator + 1));
    JSONObject values = new JSONObject(tokens);
    if (tokens.nextClean() != 0) {
      throw new IllegalArgumentException("invalid parameter JSON object");
    }
    QueryParameters updated = queryParameters;
    for (String param : values.keySet()) {
      Object value = values.get(param);
      if (!(value instanceof String) && !(value instanceof Number)) {
        throw new IllegalArgumentException("invalid value for " + param);
      }
      updated = updatedKataGoParam(updated, param, value.toString(), true);
    }
    // Validate the entire batch before publishing one immutable snapshot to subsequent queries.
    queryParameters = updated;
    writeOk(responseId, "");
  }

  private static QueryParameters updatedKataGoParam(
      QueryParameters parameters, String param, String value, boolean resetCustomizations) {
    if ("maxTime".equals(param)) {
      double parsed =
          value.isEmpty()
              ? DEFAULT_MOVE_MAX_TIME
              : parseFiniteDouble(value, "maxTime", 0.0, DEFAULT_MOVE_MAX_TIME);
      return parameters.withMoveMaxTime(parsed);
    } else if ("maxVisits".equals(param)) {
      long parsed =
          value.isEmpty()
              ? DEFAULT_MOVE_MAX_VISITS
              : parseIntegralValue(value, "maxVisits", 1, MAX_MOVE_MAX_VISITS);
      return parameters.withMoveMaxVisits(parsed);
    } else if ("playoutDoublingAdvantage".equals(param)) {
      return parameters.withPlayoutDoublingAdvantage(
          value.isEmpty() && resetCustomizations
              ? DEFAULT_PLAYOUT_DOUBLING_ADVANTAGE
              : parseFiniteDouble(value, "playoutDoublingAdvantage", -3.0, 3.0));
    } else if ("analysisWideRootNoise".equals(param)) {
      return parameters.withAnalysisWideRootNoise(
          value.isEmpty() && resetCustomizations
              ? DEFAULT_ANALYSIS_WIDE_ROOT_NOISE
              : parseFiniteDouble(value, "analysisWideRootNoise", 0.0, 5.0));
    } else {
      throw new IllegalArgumentException("unknown parameter");
    }
  }

  private static double parseFiniteDouble(String value, String param, double min, double max) {
    final double parsed;
    try {
      parsed = Double.parseDouble(value);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("invalid value for " + param);
    }
    if (!Double.isFinite(parsed) || parsed < min || parsed > max) {
      throw new IllegalArgumentException("invalid value for " + param);
    }
    return parsed;
  }

  private static long parseIntegralValue(String value, String param, long min, long max) {
    double parsed = parseFiniteDouble(value, param, min, max);
    if (parsed != Math.rint(parsed)) {
      throw new IllegalArgumentException("invalid value for " + param);
    }
    return (long) parsed;
  }

  JSONObject buildAnalysisQuery(
      String queryId,
      boolean genmove,
      boolean ownership,
      int intervalCentisec,
      String reportWinrateAs) {
    return buildAnalysisQuery(
        queryId, genmove, ownership, intervalCentisec, reportWinrateAs, queryParameters);
  }

  private JSONObject buildAnalysisQuery(
      String queryId,
      boolean genmove,
      boolean ownership,
      int intervalCentisec,
      String reportWinrateAs,
      QueryParameters parameterSnapshot) {
    JSONObject query = new JSONObject();
    query.put("id", queryId);
    String queryRules = rules == null || rules.isBlank() ? CHINESE_RULES : rules;
    query.put("rules", queryRules.startsWith("{") ? new JSONObject(queryRules) : queryRules);
    query.put("priority", genmove ? 2 : 0);
    query.put("analyzeTurns", new JSONArray().put(moves.size()));
    query.put("maxVisits", genmove ? parameterSnapshot.moveMaxVisits() : LIVE_ANALYSIS_MAX_VISITS);
    query.put("komi", komi);
    query.put("boardXSize", boardWidth);
    query.put("boardYSize", boardHeight);
    query.put("includeOwnership", ownership && !genmove);
    query.put("includeMovesOwnership", ownership && !genmove);
    query.put("includePolicy", true);
    JSONArray jsonInitialStones = new JSONArray();
    for (Move stone : initialStones) {
      jsonInitialStones.put(new JSONArray().put(stone.color).put(stone.point));
    }
    query.put("initialStones", jsonInitialStones);
    query.put(
        "initialPlayer",
        moves.isEmpty()
            ? (snapshotInitialPlayer.isEmpty() ? reportWinrateAs : snapshotInitialPlayer)
            : moves.get(0).color);
    JSONArray jsonMoves = new JSONArray();
    for (Move move : moves) {
      jsonMoves.put(new JSONArray().put(move.color).put(move.point));
    }
    query.put("moves", jsonMoves);
    JSONObject overrides = new JSONObject();
    overrides.put("reportAnalysisWinratesAs", "B".equals(reportWinrateAs) ? "BLACK" : "WHITE");
    // The analysis engine reads search parameters only from overrideSettings; a top-level
    // playoutDoublingAdvantage is reported as an unused field and dropped.
    overrides.put("playoutDoublingAdvantage", parameterSnapshot.playoutDoublingAdvantage());
    if (genmove) {
      overrides.put("maxTime", parameterSnapshot.moveMaxTime());
    } else {
      overrides.put("wideRootNoise", parameterSnapshot.analysisWideRootNoise());
    }
    query.put("overrideSettings", overrides);
    if (!genmove) {
      query.put("reportDuringSearchEvery", Math.max(0.1, intervalCentisec / 100.0));
    }
    return query;
  }

  private String normalizeRules(String value) {
    String trimmed = value == null ? "" : value.trim();
    KataGoRules parsed =
        KataGoRules.parse(trimmed)
            .orElseThrow(() -> new IllegalArgumentException("unsupported rules: " + value));
    return trimmed.startsWith("{") ? trimmed : parsed.toGtpArgument();
  }

  private List<Move> parseSetPosition(String line) {
    String[] tokens = line.trim().split("\\s+");
    if ((tokens.length - 1) % 2 != 0) {
      throw new IllegalArgumentException("invalid set_position command");
    }
    List<Move> position = new ArrayList<>();
    EngineSetup setup = new EngineSetup(boardWidth, boardHeight);
    for (int i = 1; i < tokens.length; i += 2) {
      String color = normalizeColor(tokens[i]);
      String point = tokens[i + 1].toUpperCase(Locale.ROOT);
      if (color.isEmpty() || !isBoardPoint(point)) {
        throw new IllegalArgumentException("invalid set_position command");
      }
      int[] coords = pointCoordinates(point);
      if (!setup.add(coords[0], coords[1], color.equals("B"))) {
        throw new IllegalArgumentException("invalid set_position command");
      }
      position.add(new Move(color, point));
    }
    if (setup.hasGroupWithoutLiberty()) {
      throw new IllegalArgumentException("invalid set_position command");
    }
    return position;
  }

  private void loadSnapshotSgf(String fileName) throws IOException {
    if (fileName.isEmpty()) {
      throw new IllegalArgumentException("loadsgf requires a snapshot file");
    }
    SnapshotPosition snapshot = parseSnapshotSgf(Files.readString(Path.of(fileName)));
    boardWidth = snapshot.width;
    boardHeight = snapshot.height;
    if (snapshot.komi != null) {
      komi = snapshot.komi;
    }
    initialStones.clear();
    initialStones.addAll(snapshot.stones);
    moves.clear();
    snapshotInitialPlayer = snapshot.player;
  }

  private SnapshotPosition parseSnapshotSgf(String sgf) {
    Matcher matcher = SNAPSHOT_SGF_PATTERN.matcher(sgf == null ? "" : sgf.trim());
    if (!matcher.matches()) {
      throw new IllegalArgumentException("unsupported loadsgf snapshot");
    }
    int[] size = parseSnapshotBoardSize(matcher.group(1));
    Double snapshotKomi = matcher.group(2) == null ? null : Double.valueOf(matcher.group(2));
    List<Move> stones = new ArrayList<>();
    EngineSetup setup = new EngineSetup(size[0], size[1]);
    Matcher stoneMatcher = SNAPSHOT_STONE_PATTERN.matcher(matcher.group(4));
    while (stoneMatcher.find()) {
      int[] coords = snapshotCoordinates(stoneMatcher.group(2), size[0], size[1]);
      boolean black = "AB".equals(stoneMatcher.group(1));
      if (!setup.add(coords[0], coords[1], black)) {
        throw new IllegalArgumentException("invalid loadsgf snapshot");
      }
      stones.add(new Move(black ? "B" : "W", snapshotPoint(coords[0], coords[1], size[0], size[1])));
    }
    if (setup.hasGroupWithoutLiberty()) throw new IllegalArgumentException("invalid loadsgf snapshot");
    return new SnapshotPosition(size[0], size[1], snapshotKomi, matcher.group(3), stones);
  }

  private int[] parseSnapshotBoardSize(String value) {
    String[] dimensions = value.split(":", -1);
    if (dimensions.length > 2) {
      throw new IllegalArgumentException("invalid loadsgf board size");
    }
    int width = Integer.parseInt(dimensions[0]);
    int height = dimensions.length == 1 ? width : Integer.parseInt(dimensions[1]);
    if (width <= 0 || height <= 0) {
      throw new IllegalArgumentException("invalid loadsgf board size");
    }
    return new int[] {width, height};
  }

  private int[] snapshotCoordinates(String value, int width, int height) {
    int x;
    int y;
    if (width >= 52 || height >= 52) {
      String[] coordinates = value.split("_", -1);
      if (coordinates.length != 2) {
        throw new IllegalArgumentException("invalid loadsgf coordinate");
      }
      x = Integer.parseInt(coordinates[0]);
      y = Integer.parseInt(coordinates[1]);
    } else {
      if (value.length() != 2) {
        throw new IllegalArgumentException("invalid loadsgf coordinate");
      }
      x = SGF_COORD_ALPHABET.indexOf(value.charAt(0));
      y = SGF_COORD_ALPHABET.indexOf(value.charAt(1));
    }
    if (x < 0 || x >= width || y < 0 || y >= height) {
      throw new IllegalArgumentException("invalid loadsgf coordinate");
    }
    return new int[] {x, y};
  }

  private String snapshotPoint(int x, int y, int width, int height) {
    if (width > 25 || height > 25) {
      return "(" + x + "," + y + ")";
    }
    char column = (char) ('A' + x + (x >= 8 ? 1 : 0));
    return String.valueOf(column) + (height - y);
  }

  private int[] pointCoordinates(String point) {
    char columnName = point.charAt(0);
    int column = columnName - 'A' - (columnName > 'I' ? 1 : 0);
    return new int[] {column, Integer.parseInt(point.substring(1)) - 1};
  }

  private boolean isBoardPoint(String point) {
    if (point == null || point.length() < 2) {
      return false;
    }
    char columnName = point.charAt(0);
    if (columnName < 'A' || columnName > 'Z' || columnName == 'I') {
      return false;
    }
    try {
      int[] coordinates = pointCoordinates(point);
      int column = coordinates[0];
      int row = coordinates[1] + 1;
      return column >= 0 && column < boardWidth && row >= 1 && row <= boardHeight;
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  private synchronized void handleWebSocketMessage(String text) {
    for (String line : splitJsonLines(text)) {
      if (line.isBlank()) {
        continue;
      }
      JSONObject response;
      try {
        response = new JSONObject(line);
      } catch (Exception e) {
        failProtocol("自建算力返回了无法解析的 JSON：" + summarize(line));
        return;
      }
      ActiveQuery query = activeQuery;
      if (isRetiredQueryId(response.optString("id", ""), query)) {
        continue;
      }
      if (query != null && !query.sendCompleted) {
        query.pendingResponses.add(response);
        continue;
      }
      processWebSocketResponse(response);
    }
  }

  private void processWebSocketResponse(JSONObject response) {
    String queryId = response.optString("id", "");
    ActiveQuery query = activeQuery;
    if (response.has("error")) {
      if (query != null) {
        failActiveQuery(query, "自建算力错误：" + response.optString("error"));
      } else {
        failProtocol("自建算力错误：" + response.optString("error"));
      }
      return;
    }
    if (query == null) {
      failProtocol("自建算力返回了没有活动查询的响应：" + summarize(response.toString()));
      return;
    }
    if (queryId.isEmpty()) {
      failActiveQuery(query, "自建算力响应缺少查询 ID。");
      return;
    }
    if (queryId.equals(query.terminateQueryId)) {
      if (!"terminate".equals(response.optString("action", ""))
          || !query.queryId.equals(response.optString("terminateId", ""))) {
        failActiveQuery(query, "自建算力返回了不完整的停止回执。");
        return;
      }
      query.terminateAcknowledged = true;
      completeStoppedQueryIfReady(query);
      return;
    }
    if (!queryId.equals(query.queryId)) {
      failActiveQuery(query, "自建算力返回了错误的查询 ID：" + summarize(queryId));
      return;
    }
    if (response.has("warning")) {
      writeStderrLine("自建算力警告：" + response.optString("warning"));
      return;
    }
    if (!query.sendCompleted || (!query.genmove && !query.responseStarted)) {
      failActiveQuery(query, "自建算力在查询发送完成前返回了响应。");
      return;
    }
    if (query.analysisFinalReceived) {
      return;
    }
    Object duringSearch = response.opt("isDuringSearch");
    if (!(duringSearch instanceof Boolean)) {
      failActiveQuery(query, "自建算力分析响应缺少 isDuringSearch。");
      return;
    }
    String infoLine = toGtpInfoLine(response);
    if (!infoLine.isEmpty()) {
      appendStdout(infoLine + "\n");
    }
    boolean partial = (Boolean) duringSearch;
    if (!partial && query.genmove) {
      String move = firstMove(response);
      if (!move.isEmpty()) {
        moves.add(new Move(query.genmoveColor, move));
        writeOk(query.gtpResponseId, move);
      }
      query.analysisFinalReceived = true;
      completeStoppedQueryIfReady(query);
      if (!query.stopRequested) {
        completeActiveQuery(query);
      }
    } else if (!partial && !query.analysisFinalReceived) {
      appendStdout("\n");
      query.analysisFinalReceived = true;
      completeStoppedQueryIfReady(query);
      if (!query.stopRequested) {
        completeActiveQuery(query);
      }
    }
  }

  private static boolean isAnalysisPayload(ActiveQuery query, JSONObject response) {
    return !response.has("error")
        && !response.has("warning")
        && query.queryId.equals(response.optString("id", ""))
        && response.opt("isDuringSearch") instanceof Boolean;
  }

  static String toGtpInfoLine(JSONObject response) {
    JSONArray moveInfos = response.optJSONArray("moveInfos");
    if (moveInfos == null || moveInfos.length() == 0) {
      return "";
    }
    StringBuilder line = new StringBuilder();
    for (int i = 0; i < moveInfos.length(); i++) {
      JSONObject move = moveInfos.optJSONObject(i);
      if (move == null) {
        continue;
      }
      if (line.length() > 0) {
        line.append(" info ");
      } else {
        line.append("info ");
      }
      appendMoveInfo(line, move, i);
    }
    JSONArray ownership = response.optJSONArray("ownership");
    if (ownership != null && ownership.length() > 0) {
      line.append(" ownership");
      int limit = Math.min(ownership.length(), 19 * 19);
      for (int i = 0; i < limit; i++) {
        line.append(' ').append(formatDouble(ownership.optDouble(i, 0.0)));
      }
    }
    return line.toString();
  }

  private static void appendMoveInfo(StringBuilder line, JSONObject move, int fallbackOrder) {
    line.append("move ").append(move.optString("move", "pass"));
    line.append(" visits ").append(Math.max(0, move.optInt("visits", 0)));
    if (move.has("winrate")) {
      line.append(" winrate ").append(formatDouble(move.optDouble("winrate", 0.5)));
    }
    if (move.has("scoreLead")) {
      line.append(" scoreLead ").append(formatDouble(move.optDouble("scoreLead", 0.0)));
    } else if (move.has("scoreMean")) {
      line.append(" scoreLead ").append(formatDouble(move.optDouble("scoreMean", 0.0)));
    }
    if (move.has("prior")) {
      line.append(" prior ").append(formatDouble(move.optDouble("prior", 0.0)));
    }
    if (move.has("lcb")) {
      line.append(" lcb ").append(formatDouble(move.optDouble("lcb", 0.0)));
    }
    line.append(" order ").append(move.optInt("order", fallbackOrder));
    JSONArray pv = move.optJSONArray("pv");
    if (pv != null && pv.length() > 0) {
      line.append(" pv");
      for (int i = 0; i < pv.length(); i++) {
        String point = pv.optString(i, "");
        if (!point.isBlank()) {
          line.append(' ').append(point);
        }
      }
    }
  }

  private static String firstMove(JSONObject response) {
    JSONArray moveInfos = response.optJSONArray("moveInfos");
    if (moveInfos == null || moveInfos.length() == 0) {
      return "";
    }
    JSONObject move = moveInfos.optJSONObject(0);
    return move == null ? "" : move.optString("move", "");
  }

  private void requestStop(String responseId) {
    ActiveQuery query = activeQuery;
    if (query == null) {
      writeOk(responseId, "");
      return;
    }
    if (query.stopRequested) {
      return;
    }
    query.stopRequested = true;
    query.stopGtpResponseId = responseId;
    query.terminateQueryId = "terminate-" + query.queryId;
    query.stopTimeout = new Timer("websocket-analysis-stop", true);
    query.stopTimeout.schedule(new TimerTask() {
      @Override
      public void run() {
        expireStop(query);
      }
    }, STOP_TIMEOUT.toMillis());
    WebSocket current = webSocket;
    if (current != null && open.get()) {
      JSONObject terminate = new JSONObject();
      terminate.put("id", query.terminateQueryId);
      terminate.put("action", "terminate");
      terminate.put("terminateId", query.queryId);
      try {
        String payload = terminate.toString();
        NetworkObservation.traceWebSocketFrame(true, payload.length());
        current
            .sendText(payload, true)
            .whenComplete((ignored, failure) -> completeTerminateSend(query, failure));
      } catch (RuntimeException failure) {
        completeTerminateSend(query, failure);
      }
    } else {
      completeTerminateSend(query, new IOException("websocket transport is closed"));
    }
  }

  private synchronized void expireStop(ActiveQuery query) {
    if (activeQuery == query && !query.completed && query.stopRequested) {
      writeStderrLine("Timed out waiting for websocket analysis termination.");
      abort();
    }
  }

  private static void cancelStopTimeout(ActiveQuery query) {
    Timer timer = query.stopTimeout;
    if (timer != null) timer.cancel();
  }

  private synchronized void completeTerminateSend(ActiveQuery query, Throwable failure) {
    if (failure == null || activeQuery != query || query.completed) {
      return;
    }
    failActiveQuery(query, "发送停止请求失败：" + summarize(failure.getMessage()));
  }

  private void failActiveQuery(ActiveQuery query, String diagnostic) {
    if (activeQuery != query || query.completed) {
      return;
    }
    writeStderrLine(diagnostic);
    if (!query.responseStarted) {
      writeError(query.gtpResponseId, diagnostic);
    }
    completeActiveQuery(query);
    close();
  }

  private void failProtocol(String diagnostic) {
    ActiveQuery query = activeQuery;
    if (query != null) {
      failActiveQuery(query, diagnostic);
      return;
    }
    writeStderrLine(diagnostic);
    close();
  }

  private void completeStoppedQueryIfReady(ActiveQuery query) {
    if (activeQuery != query
        || query.completed
        || !query.stopRequested
        || !query.analysisFinalReceived
        || !query.terminateAcknowledged) {
      return;
    }
    if (query.stopGtpResponseId != null) writeOk(query.stopGtpResponseId, "");
    completeActiveQuery(query);
    while (isOpen() && !query.commandsAfterQuery.isEmpty()) {
      handleCommandLine(query.commandsAfterQuery.removeFirst());
    }
  }

  private void completeActiveQuery(ActiveQuery query) {
    if (activeQuery != query || query.completed) {
      return;
    }
    cancelStopTimeout(query);
    query.completed = true;
    activeQuery = null;
  }

  private boolean isRetiredQueryId(String queryId, ActiveQuery query) {
    long sequence = querySequence(queryId);
    if (sequence <= 0) {
      return false;
    }
    return query == null ? sequence <= queryCounter.get() : sequence < query.sequence;
  }

  private static long querySequence(String queryId) {
    String normalized = queryId;
    if (normalized.startsWith("terminate-")) {
      normalized = normalized.substring("terminate-".length());
    }
    if (!normalized.startsWith("lz-ws-")) {
      return -1;
    }
    try {
      return Long.parseLong(normalized.substring("lz-ws-".length()));
    } catch (NumberFormatException ex) {
      return -1;
    }
  }

  /**
   * KG's KataGo fork command: names the first player of a position without moves, which
   * set_position leaves to Black. Its arguments, errors and same-color no-op follow the fork's
   * kg-set-player-to-move and PlayerIO::tryParsePlayer, not this adapter's lenient color reader.
   */
  private void setPlayerToMove(String responseId, String line) {
    int separator = line.indexOf(' ');
    String arguments = separator < 0 ? "" : line.substring(separator + 1);
    String[] pieces = arguments.isEmpty() ? new String[0] : arguments.split(" ", -1);
    String player = pieces.length == 1 ? parseGtpPlayer(pieces[0]) : "";
    if (player.isEmpty()) {
      writeError(
          responseId, "Expected one argument, the color to move, but got '" + arguments + "'");
    } else if (!moves.isEmpty()) {
      writeError(responseId, "cannot set the player to move after a move has been played");
    } else {
      if (!player.equals(firstPlayer())) {
        snapshotInitialPlayer = player;
      }
      writeOk(responseId, "");
    }
  }

  private String firstPlayer() {
    return snapshotInitialPlayer.isEmpty() ? "B" : snapshotInitialPlayer;
  }

  private String nextPlayer() {
    String firstPlayer = firstPlayer();
    return moves.size() % 2 == 0 ? firstPlayer : ("B".equals(firstPlayer) ? "W" : "B");
  }

  private String playerToken(String command, boolean genmove) {
    String player = normalizeColor(token(command, 1, ""));
    return player.isEmpty() ? nextPlayer() : player;
  }

  private int analyzeIntervalCentisec(String command, boolean genmove) {
    int index = normalizeColor(token(command, 1, "")).isEmpty() ? 1 : 2;
    return parseIntToken(command, index, genmove ? 50 : 50);
  }

  private void writeOk(String responseId, String body) {
    appendStdout(
        "="
            + safeResponseId(responseId)
            + (body == null || body.isEmpty() ? "" : " " + body)
            + "\n\n");
  }

  private void writeError(String responseId, String body) {
    appendStdout("?" + safeResponseId(responseId) + " " + (body == null ? "error" : body) + "\n\n");
  }

  private void appendStdout(String text) {
    stdout.append(text.getBytes(StandardCharsets.UTF_8));
  }

  private void writeStderrLine(String line) {
    stderr.append(("[remote-ws] " + line + "\n").getBytes(StandardCharsets.UTF_8));
  }

  private void recordConnect(String outcome, long startedNanos) {
    NetworkObservation.recordNetwork(
        "WS",
        remoteUri.getHost(),
        NetworkEndpointCategory.PROTOCOL,
        null,
        Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)),
        outcome,
        NetworkObservation.newRequestIdentity());
  }

  private static String safeResponseId(String responseId) {
    return responseId == null || responseId.isBlank() ? "" : responseId;
  }

  private static int parseIntToken(String command, int index, int fallback) {
    try {
      return Integer.parseInt(token(command, index, String.valueOf(fallback)));
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static double parseDoubleToken(String command, int index, double fallback) {
    try {
      return Double.parseDouble(token(command, index, String.valueOf(fallback)));
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static String token(String command, int index, String fallback) {
    if (command == null) {
      return fallback;
    }
    String[] tokens = command.trim().split("\\s+");
    return index >= 0 && index < tokens.length ? tokens[index] : fallback;
  }

  /** PlayerIO::tryParsePlayer: b, black, w or white in any case; anything else is not a player. */
  private static String parseGtpPlayer(String token) {
    return switch (token.toLowerCase(Locale.ROOT)) {
      case "b", "black" -> "B";
      case "w", "white" -> "W";
      default -> "";
    };
  }

  private static String normalizeColor(String color) {
    if (color == null || color.isBlank()) {
      return "";
    }
    String upper = color.trim().substring(0, 1).toUpperCase(Locale.ROOT);
    return "B".equals(upper) || "W".equals(upper) ? upper : "";
  }

  private static List<String> splitJsonLines(String text) {
    List<String> lines = new ArrayList<>();
    if (text == null || text.isBlank()) {
      return lines;
    }
    for (String line : text.split("\\R")) {
      String trimmed = line.trim();
      if (!trimmed.isEmpty()) {
        lines.add(trimmed);
      }
    }
    return lines;
  }

  private static String formatDouble(double value) {
    return String.format(Locale.US, "%.6f", value);
  }

  private static String summarize(String text) {
    String normalized = text == null ? "" : text.replaceAll("\\s+", " ").trim();
    return normalized.length() <= 180 ? normalized : normalized.substring(0, 180) + "...";
  }

  private record QueryParameters(
      double moveMaxTime,
      long moveMaxVisits,
      double playoutDoublingAdvantage,
      double analysisWideRootNoise) {
    private static QueryParameters defaults() {
      return new QueryParameters(
          DEFAULT_MOVE_MAX_TIME,
          DEFAULT_MOVE_MAX_VISITS,
          DEFAULT_PLAYOUT_DOUBLING_ADVANTAGE,
          DEFAULT_ANALYSIS_WIDE_ROOT_NOISE);
    }

    private QueryParameters withMoveMaxTime(double value) {
      return new QueryParameters(
          value, moveMaxVisits, playoutDoublingAdvantage, analysisWideRootNoise);
    }

    private QueryParameters withMoveMaxVisits(long value) {
      return new QueryParameters(
          moveMaxTime, value, playoutDoublingAdvantage, analysisWideRootNoise);
    }

    private QueryParameters withPlayoutDoublingAdvantage(double value) {
      return new QueryParameters(moveMaxTime, moveMaxVisits, value, analysisWideRootNoise);
    }

    private QueryParameters withAnalysisWideRootNoise(double value) {
      return new QueryParameters(moveMaxTime, moveMaxVisits, playoutDoublingAdvantage, value);
    }
  }

  private static final class SnapshotPosition {
    private final int width;
    private final int height;
    private final Double komi;
    private final String player;
    private final List<Move> stones;

    private SnapshotPosition(int width, int height, Double komi, String player, List<Move> stones) {
      this.width = width;
      this.height = height;
      this.komi = komi;
      this.player = player;
      this.stones = stones;
    }
  }

  private static final class ActiveQuery {
    private final long sequence;
    private final String queryId;
    private final String gtpResponseId;
    private final boolean genmove;
    private final String genmoveColor;
    private final QueryParameters parameterSnapshot;
    private volatile Timer stopTimeout;
    private String terminateQueryId = "";
    private String stopGtpResponseId = "";
    private final ArrayDeque<String> commandsAfterQuery = new ArrayDeque<>();
    private final List<JSONObject> pendingResponses = new ArrayList<>();
    private boolean sendCompleted;
    private boolean responseStarted;
    private boolean stopRequested;
    private boolean analysisFinalReceived;
    private boolean terminateAcknowledged;
    private boolean completed;

    private ActiveQuery(
        long sequence,
        String queryId,
        String gtpResponseId,
        boolean genmove,
        String genmoveColor,
        QueryParameters parameterSnapshot) {
      this.sequence = sequence;
      this.queryId = queryId;
      this.gtpResponseId = gtpResponseId;
      this.genmove = genmove;
      this.genmoveColor = genmoveColor;
      this.parameterSnapshot = parameterSnapshot;
    }
  }

  private final class GtpCommandOutputStream extends OutputStream {
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

    @Override
    public synchronized void write(int b) {
      if (b == '\n') {
        flushLine();
      } else if (b != '\r') {
        buffer.write(b);
      }
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) {
      if (b == null) {
        return;
      }
      for (int i = off; i < off + len; i++) {
        write(b[i]);
      }
    }

    @Override
    public synchronized void flush() {
      flushLine();
    }

    private void flushLine() {
      if (buffer.size() == 0) {
        return;
      }
      String line = buffer.toString(StandardCharsets.UTF_8);
      buffer.reset();
      handleCommandLine(line);
    }
  }

  private final class Listener implements WebSocket.Listener {
    @Override
    public void onOpen(WebSocket webSocket) {
      WebSocket.Listener.super.onOpen(webSocket);
      webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
      synchronized (incomingText) {
        incomingText.append(data);
        if (last) {
          String message = incomingText.toString();
          incomingText.setLength(0);
          NetworkObservation.traceWebSocketFrame(false, message.length());
          handleWebSocketMessage(message);
        }
      }
      webSocket.request(1);
      return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
      writeStderrLine("自建算力连接已断开：" + statusCode + " " + reason);
      abort();
      return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
      writeStderrLine("自建算力连接错误：" + (error == null ? "unknown" : error.getMessage()));
      abort();
    }
  }

  private static final class Move {
    private final String color;
    private final String point;

    private Move(String color, String point) {
      this.color = color;
      this.point = point == null || point.isBlank() ? "pass" : point;
    }
  }
}
