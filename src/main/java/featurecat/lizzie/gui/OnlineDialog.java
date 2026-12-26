package featurecat.lizzie.gui;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.GameInfo;
import featurecat.lizzie.analysis.SyncDiagnosticsRecorder;
import featurecat.lizzie.analysis.YikeSessionDiagnosticsSnapshot;
import featurecat.lizzie.enginegame.EngineGameSnapshot;
import featurecat.lizzie.logging.EngineObservation;
import featurecat.lizzie.logging.ReadBoardObservation;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.GameEditSnapshot;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.util.AjaxHttpRequest;
import featurecat.lizzie.util.NetworkProxy;
import featurecat.lizzie.util.Utils;
import featurecat.lizzie.util.YikeSyncDebugLog;
import io.socket.client.Ack;
import io.socket.client.IO;
import io.socket.client.Socket;
import io.socket.emitter.Emitter;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.text.NumberFormat;
import java.util.AbstractMap.SimpleImmutableEntry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.Objects;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.imageio.ImageIO;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFormattedTextField;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.text.AttributeSet;
import javax.swing.text.BadLocationException;
import javax.swing.text.DocumentFilter;
import javax.swing.text.InternationalFormatter;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.exceptions.WebsocketNotConnectedException;
import org.java_websocket.handshake.ServerHandshake;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class OnlineDialog extends JDialog {
  private static final int MIN_SECONDS_BETWEEN_CONNECTIONS = 5;
  private final ResourceBundle resourceBundle = Lizzie.resourceBundle;
  private ScheduledExecutorService online = Executors.newScheduledThreadPool(1);
  private ScheduledFuture<?> schedule = null;
  private final YikeApiClient yikeApiClient = new YikeApiClient();
  private static WebSocketClient client;
  private Socket sio;
  private int type = 0;
  private JFormattedTextField txtRefreshTime;
  private JLabel lblError;
  private int refreshTime;
  private JTextField txtUrl;
  private String ajaxUrl = "";
  private PublishedYikeGame publishedYikeGame;
  private boolean unitePollingComplete;
  private UniteRequest lastUniteRecord;
  private UniteRequest lastUniteStatus;
  private Map queryMap = null;
  private String query = "";
  private String whitePlayer = "";
  private String blackPlayer = "";
  private long wuid = 0;
  private long buid = 0;
  private String wTime = "";
  private String bTime = "";
  private int seqs = 0;
  private boolean done = false;
  private BoardHistoryList history = null;
  private BoardHistoryList socketPublishedHistory;
  // Fork the authoritative feed only when desktop review or a setup edit first diverges.
  private BoardHistoryList socketServerRecord;
  // The binary feed numbers moves after its initial sequence of fixed handicap stones.
  private int binaryHandicapMoves;
  private int boardSize = 19;
  private boolean hasResolvedYikeBoardSize = false;
  private YikeGeometrySnapshot lastYikeGeometry = null;
  private YikeSessionState activeYikeSession = YikeSessionState.empty();
  private YikeSessionState pendingYikeSession = YikeSessionState.empty();
  /** The session key of the room that was opened last, also before that room is the active one. */
  private String openedYikeRoom = "";

  /** The komi that was chosen before the room was opened. It is for the game before. */
  private Object komiChoiceBeforeRoom;

  private long lastYikeSyncApplyAtMillis = 0L;
  private String lastYikeGeometryClearReason = "none";
  private String lastYikeSessionSwitchReason = "none";
  private String lastYikeDebugEventSummary = "none";
  // proc() advances this generation for every sync, including ordinary SGF URLs.
  private int yikeLiveSessionId = 0;
  private long userId = -1000000;
  private long roomId = 0;
  // static AjaxHttpRequest ajax;
  private boolean firstTime = true;
  static boolean isStoped = false;
  static boolean fromBrowser = false;
  static Timer timer;
  private boolean chineseFlag = false;
  private int chineseRule = 1;
  private boolean shouldMoveForward = false;
  private final Map<Integer, Set<Integer>> branchIds = new HashMap<>();
  private byte[] b = {
    119, 115, 115, 58, 47, 47, 104, 108, 119, 115, 46, 104, 117, 97, 110, 108, 101, 46, 113, 113,
    46, 99, 111, 109, 47, 119, 113, 98, 114, 111, 97, 100, 99, 97, 115, 116, 108, 111, 116, 117, 115
  };
  private byte[] b2 = {
    119, 115, 58, 47, 47, 119, 115, 104, 97, 108, 108, 46, 104, 117, 97, 110, 108, 101, 46, 113,
    113, 46, 99, 111, 109, 47, 78, 101, 119, 69, 97, 103, 108, 101, 69, 121, 101, 76, 111, 116, 117,
    115
  };
  private byte[] b3 = {
    104, 116, 116, 112, 115, 58, 47, 47, 119, 101, 105, 113, 105, 46, 113, 113, 46, 99, 111, 109,
    47, 111, 112, 101, 110, 113, 105, 112, 117, 47, 103, 101, 116, 113, 105, 112, 117, 63, 99, 97,
    108, 108, 98, 97, 99, 107, 61, 106, 81, 117, 101, 114, 121, 49, 38, 103, 97, 109, 101, 99, 111,
    100, 101, 61
  };
  private byte[] b4 = {104, 117, 97, 110, 108, 101, 46, 113, 113, 46, 99, 111, 109};

  private byte[] c1 = {
    104, 116, 116, 112, 115, 58, 47, 47, 114, 116, 103, 97, 109, 101, 46, 121, 105, 107, 101, 119,
    101, 105, 113, 105, 46, 99, 111, 109
  };

  private static final class YikeGeometrySnapshot {
    private final int left;
    private final int top;
    private final int width;
    private final int height;
    private final Double firstX;
    private final Double firstY;
    private final Double cellX;
    private final Double cellY;
    private final int score;
    private final String node;
    private final String reason;

    private YikeGeometrySnapshot(
        int left,
        int top,
        int width,
        int height,
        Double firstX,
        Double firstY,
        Double cellX,
        Double cellY,
        int score,
        String node,
        String reason) {
      this.left = left;
      this.top = top;
      this.width = width;
      this.height = height;
      this.firstX = firstX;
      this.firstY = firstY;
      this.cellX = cellX;
      this.cellY = cellY;
      this.score = score;
      this.node = node;
      this.reason = reason;
    }
  }

  static final class YikeSessionState {
    private final String sessionKey;
    private final boolean syncReady;
    private final boolean geometryReady;
    private final int resolvedBoardSize;
    private final YikeGeometrySnapshot geometry;

    private YikeSessionState(
        String sessionKey,
        boolean syncReady,
        boolean geometryReady,
        int resolvedBoardSize,
        YikeGeometrySnapshot geometry) {
      this.sessionKey = sessionKey == null ? "" : sessionKey;
      this.syncReady = syncReady;
      this.geometryReady = geometryReady;
      this.resolvedBoardSize = resolvedBoardSize;
      this.geometry = geometry;
    }

    static YikeSessionState empty() {
      return new YikeSessionState("", false, false, 0, null);
    }

    static YikeSessionState active(String sessionKey) {
      return new YikeSessionState(sessionKey, true, true, 19, null);
    }

    static YikeSessionState pending(String sessionKey) {
      return new YikeSessionState(sessionKey, false, false, 0, null);
    }

    YikeSessionState withSyncReady(boolean ready) {
      return new YikeSessionState(sessionKey, ready, geometryReady, resolvedBoardSize, geometry);
    }

    YikeSessionState withGeometryReady(boolean ready) {
      return new YikeSessionState(sessionKey, syncReady, ready, resolvedBoardSize, geometry);
    }

    YikeSessionState withResolvedBoardSize(int size) {
      return new YikeSessionState(sessionKey, size > 0, geometryReady, size, geometry);
    }

    YikeSessionState withGeometry(YikeGeometrySnapshot value) {
      return new YikeSessionState(sessionKey, syncReady, value != null, resolvedBoardSize, value);
    }

    boolean hasSessionKey() {
      return !Utils.isBlank(sessionKey);
    }

    boolean matches(String otherSessionKey) {
      return !Utils.isBlank(otherSessionKey) && otherSessionKey.equals(sessionKey);
    }
  }

  static final class LiveKomi {
    final double value;
    final boolean manuallyChanged;
    private final String room;

    private LiveKomi(double value, boolean manuallyChanged, String room) {
      this.value = value;
      this.manuallyChanged = manuallyChanged;
      this.room = room;
    }

    /** The game of the room is on the board, or about to be put there. */
    void applyTo(GameInfo game) {
      game.setKomiNoMenu(value);
      game.startOtherGame(manuallyChanged);
      if (manuallyChanged && !game.changedKomi) game.changeKomi();
      game.setOnlineRoom(room);
    }
  }

  private record PublishedYikeGame(String feedUrl, long roomId, int session, BoardData root, YikeRecord record) {}

  private boolean isPublishedYikeGame(BoardHistoryList game) {
    return publishedYikeGame != null && Objects.equals(publishedYikeGame.feedUrl(), ajaxUrl)
        && publishedYikeGame.roomId() == roomId && game != null
        && game.getStart().getData().sharesOnlinePublicationWith(publishedYikeGame.root());
  }

  /** The authoritative main line and metadata that can change between polls. */
  private record YikeRecord(String sgf, String black, String white, Double komi, Integer handicap,
      boolean finished, String result) {
    String finalResult(GameInfo info) {
      return finished ? confirmedResult(result, info.getResult()) : "";
    }

    static YikeRecord from(String sgf, JSONObject live) {
      if (live == null) return new YikeRecord(sgf, "", "", null, null, false, "");
      boolean finished = "3".equals(live.optString("Status")) || live.optInt("status", 0) == 3;
      String black =
          firstNonBlank(live.optString("BlackPlayer"), live.optString("black_name"), live.optString("blackName"));
      String white =
          firstNonBlank(live.optString("WhitePlayer"), live.optString("white_name"), live.optString("whiteName"));
      String result = finished
          ? confirmedResult(live.optString("GameResult"), live.optString("game_result"), live.optString("resultDesc"))
          : "";
      return new YikeRecord(sgf, black, white, live.optDoubleObject("komi", null),
          live.optIntegerObject("handicap", null), finished, result);
    }
  }

  public OnlineDialog(Window owner) {
    super(owner);
    yikeDebugLog("OnlineDialog created");
    setTitle(resourceBundle.getString("OnlineDialog.title.config"));
    setModalityType(ModalityType.APPLICATION_MODAL);
    setAlwaysOnTop(Lizzie.frame.isAlwaysOnTop());
    // setType(Type.POPUP);
    // setBounds(100, 100, 790, 207);
    Lizzie.setFrameSize(this, 730, 172);
    this.setResizable(false);
    try {
      this.setIconImage(ImageIO.read(MoreEngines.class.getResourceAsStream("/assets/logo.png")));
    } catch (IOException e) {
      e.printStackTrace();
    }
    getContentPane().setLayout(new BorderLayout());
    JPanel buttonPane = new JPanel();
    getContentPane().add(buttonPane, BorderLayout.CENTER);
    JButton okButton = new JButton(resourceBundle.getString("OnlineDialog.button.ok"));
    okButton.setBounds(129, 105, 74, 29);
    okButton.addActionListener(
        new ActionListener() {
          public void actionPerformed(ActionEvent e) {
            applyChange();
          }
        });
    buttonPane.setLayout(null);
    okButton.setActionCommand("OK");
    buttonPane.add(okButton);
    getRootPane().setDefaultButton(okButton);

    JButton interruptButton =
        new JButton(resourceBundle.getString("OnlineDialog.button.interrupt"));
    interruptButton.setBounds(218, 105, 74, 29);
    interruptButton.addActionListener(
        new ActionListener() {
          public void actionPerformed(ActionEvent e) {
            stopSync();
          }
        });
    buttonPane.add(interruptButton);
    interruptButton.setMargin(new Insets(0, 0, 0, 0));

    JButton cancelButton = new JButton(resourceBundle.getString("OnlineDialog.button.cancel"));
    cancelButton.setBounds(307, 105, 74, 29);
    cancelButton.addActionListener(
        new ActionListener() {
          public void actionPerformed(ActionEvent e) {
            setVisible(false);
          }
        });
    cancelButton.setActionCommand("Cancel");
    buttonPane.add(cancelButton);

    JLabel lblUrl = new JLabel(resourceBundle.getString("OnlineDialog.title.url"));
    lblUrl.setBounds(10, 58, 56, 14);
    buttonPane.add(lblUrl);
    lblUrl.setHorizontalAlignment(SwingConstants.LEFT);

    NumberFormat nf = NumberFormat.getIntegerInstance();
    nf.setGroupingUsed(false);

    txtUrl = new JTextField();
    txtUrl.addFocusListener(
        new FocusAdapter() {
          @Override
          public void focusGained(FocusEvent e) {
            txtUrl.selectAll();
          }
        });
    txtUrl.setBounds(69, 55, 639, 20);
    buttonPane.add(txtUrl);
    txtUrl.setColumns(10);
    AccessibilitySupport.labelFor(
        lblUrl, txtUrl, resourceBundle.getString("OnlineDialog.title.url"));

    JLabel lblRefresh = new JLabel(resourceBundle.getString("OnlineDialog.title.refresh"));
    lblRefresh.setBounds(10, 80, 56, 14);
    buttonPane.add(lblRefresh);

    JLabel lblRefreshTime = new JLabel(resourceBundle.getString("OnlineDialog.title.refreshTime"));
    lblRefreshTime.setBounds(119, 80, 81, 14);
    buttonPane.add(lblRefreshTime);

    txtRefreshTime =
        new JFormattedTextField(
            new InternationalFormatter(nf) {
              protected DocumentFilter getDocumentFilter() {
                return filter;
              }

              private DocumentFilter filter = new DigitOnlyFilter();
            });
    txtRefreshTime.setBounds(69, 79, 36, 20);
    txtRefreshTime.setText("1");
    buttonPane.add(txtRefreshTime);
    txtRefreshTime.setColumns(10);
    AccessibilitySupport.labelFor(
        lblRefresh, txtRefreshTime, resourceBundle.getString("OnlineDialog.title.refresh"));
    JLabel lblPrompt1 = new JLabel(resourceBundle.getString("OnlineDialog.lblPrompt1.text"));
    lblPrompt1.setBounds(10, 6, 398, 14);
    buttonPane.add(lblPrompt1);

    JLabel lblPrompt2 =
        new JLabel(
            resourceBundle.getString("OnlineDialog.lblPrompt2.text")
                + "https://home.yikeweiqi.com/#/live/room/18328/1/15630642"); // 支持弈客直播，例如
    lblPrompt2.setBounds(10, 30, 475, 14);
    // buttonPane.add(lblPrompt2);
    //    JLabel lblPrompt3 =
    //        new JLabel(
    //
    // "支持野狐(腾讯围棋)分享链接，例如:http://share.foxwq.com/index.html?gameid=369&showtype=1&showid=83&chessid=383699091456898&status=0&createtime=1559816204&title=%E9%9F%A9%E5%9B%BD%E5%9B%B4%E6%A3%8BTV%E6%9D%AF32%E5%BC%BA%E6%88%98&chatid=880&support=1");
    //    lblPrompt3.setBounds(10, 50, 755, 14);
    //    buttonPane.add(lblPrompt3);
    //
    //    JLabel lblPrompt4 =
    //        new JLabel(
    //
    // "或:http://huanle.qq.com/act/a20170110wq/index-share.html?srctype=2&svrid=2404&roomid=20&tableid=6354&gametag=S2404R20T6354t5D06F6ECS82&title=%E8%85%BE%E8%AE%AF%E5%9B%B4%E6%A3%8B%E5%9C%A8%E7%BA%BF%E5%AF%B9%E5%BC%88&uin=643324524&support=0");
    //    lblPrompt4.setBounds(10, 65, 755, 14);
    //    buttonPane.add(lblPrompt4);

    lblError = new JLabel(resourceBundle.getString("OnlineDialog.lblError.text"));
    lblError.setForeground(Color.RED);
    lblError.setBounds(171, 80, 316, 16);
    lblError.setVisible(false);
    buttonPane.add(lblError);

    txtUrl.selectAll();

    AccessibilitySupport.applyToTree(getContentPane());
    AccessibilitySupport.installEscapeToClose(getRootPane(), this);

    setLocationRelativeTo(getOwner());
    paste();
  }

  public void paste() {
    String pastContent =
        Optional.ofNullable(Toolkit.getDefaultToolkit().getSystemClipboard().getContents(null))
            .filter(cc -> cc.isDataFlavorSupported(DataFlavor.stringFlavor))
            .flatMap(
                cc -> {
                  try {
                    return Optional.of((String) cc.getTransferData(DataFlavor.stringFlavor));
                  } catch (UnsupportedFlavorException e) {
                    e.printStackTrace();
                  } catch (IOException e) {
                    e.printStackTrace();
                  }
                  return Optional.empty();
                })
            .orElse("");
    txtUrl.setText(pastContent);
  }

  private void applyChange() {
    //
    if (LizzieFrame.urlSgf) {
      if (client != null && client.isOpen()) {
        client.close();
        client = null;
      }
    }
    type = checkUrl();
    isStoped = false;
    chineseRule = 1;
    chineseFlag = false;
    firstTime = true;
    LizzieFrame.urlSgf = true;
    Lizzie.frame.setCommentPaneOrArea(false);
    if (type > 0) {
      lblError.setVisible(false);
      setVisible(false);
      try {
        Lizzie.frame.setResult("");
        proc();
      } catch (IOException | URISyntaxException e) {
        e.printStackTrace();
        if (e instanceof IOException) {
          showNetworkProxyConfigWarning((IOException) e);
        }
      }
    } else {
      showError();
    }
    Lizzie.frame.syncLiveBoardStat();
  }

  private class DigitOnlyFilter extends DocumentFilter {
    @Override
    public void insertString(FilterBypass fb, int offset, String string, AttributeSet attr)
        throws BadLocationException {
      String newStr = string != null ? string.replaceAll("\\D++", "") : "";
      if (!newStr.isEmpty()) {
        fb.insertString(offset, newStr, attr);
      }
    }

    @Override
    public void replace(FilterBypass fb, int offset, int length, String text, AttributeSet attrs)
        throws BadLocationException {
      String newStr = text != null ? text.replaceAll("\\D++", "") : "";
      if (!newStr.isEmpty()) {
        fb.replace(offset, length, newStr, attrs);
      }
    }
  }

  /**
   * Opens this window after the work in progress. It waits for the user and handles other events
   * meanwhile, so the user could stop or open another room before that work changes the board.
   */
  private void showError() {
    BooleanSupplier stillFollowed = whileFollowing(type, yikeLiveSessionId);
    SwingUtilities.invokeLater(
        () -> {
          if (!stillFollowed.getAsBoolean() || (!isVisible() && fromBrowser)) return;
          if (Lizzie.frame.browserFrame == null || !Lizzie.frame.browserFrame.isVisible()) {
            lblError.setVisible(true);
            setVisible(true);
          }
        });
  }

  private boolean showNetworkProxyConfigWarning(IOException e) {
    if (!(e.getCause() instanceof NetworkProxy.InvalidNetworkProxyConfigException)) {
      return false;
    }
    SwingUtilities.invokeLater(
        () ->
            JOptionPane.showMessageDialog(
                this, e.getMessage(), "网络代理设置", JOptionPane.WARNING_MESSAGE));
    return true;
  }

  private boolean isYikeSyncType() {
    return type == YikeUrlInfo.TYPE_OLD_LIVE_ROOM
        || type == YikeUrlInfo.TYPE_OLD_LIVE_BOARD
        || type == YikeUrlInfo.TYPE_GAME_ROOM
        || type == YikeUrlInfo.TYPE_NEW_LIVE_ROOM
        || type == YikeUrlInfo.TYPE_UNITE_ROOM;
  }

  private String currentYikeSourceUrl() {
    return txtUrl == null ? "" : txtUrl.getText().trim();
  }

  private String currentYikeSessionKey() {
    return yikeSessionKey(currentYikeSourceUrl());
  }

  private boolean hasActiveYikeSession() {
    return activeYikeSession != null && activeYikeSession.hasSessionKey();
  }

  private void beginPendingYikeSession(String sourceUrl) {
    String sessionKey = yikeSessionKey(sourceUrl);
    if (Utils.isBlank(sessionKey)) {
      String clearedSessionKey =
          pendingYikeSession == null ? "" : pendingYikeSession.sessionKey;
      pendingYikeSession = YikeSessionState.empty();
      publishYikeSessionSwitchDiagnostics("begin-pending-cleared", clearedSessionKey);
      return;
    }
    if (activeYikeSession.matches(sessionKey) || pendingYikeSession.matches(sessionKey)) {
      return;
    }
    pendingYikeSession = YikeSessionState.pending(sessionKey);
    publishYikeDiagnostics("begin-pending-session", sessionKey);
  }

  private void markYikeSyncReady(String sessionKey, int resolvedBoardSize) {
    if (Utils.isBlank(sessionKey)) {
      return;
    }
    if (pendingYikeSession.matches(sessionKey)) {
      pendingYikeSession = pendingYikeSession.withResolvedBoardSize(resolvedBoardSize);
      if (!promotePendingYikeSessionIfReady()) {
        publishYikeDiagnostics("sync-ready", sessionKey);
      }
      return;
    }
    if (activeYikeSession.matches(sessionKey)) {
      activeYikeSession = activeYikeSession.withResolvedBoardSize(resolvedBoardSize);
      applyActiveYikeSessionState();
      publishYikeDiagnostics("active-sync-ready", sessionKey);
      return;
    }
    pendingYikeSession =
        YikeSessionState.pending(sessionKey).withResolvedBoardSize(resolvedBoardSize);
    if (!promotePendingYikeSessionIfReady()) {
      publishYikeDiagnostics("sync-ready-new-pending", sessionKey);
    }
  }

  private void markYikeGeometryReady(String sessionKey, YikeGeometrySnapshot geometry) {
    if (Utils.isBlank(sessionKey) || geometry == null) {
      return;
    }
    if (pendingYikeSession.matches(sessionKey)) {
      pendingYikeSession = pendingYikeSession.withGeometry(geometry);
      if (!promotePendingYikeSessionIfReady()) {
        publishYikeDiagnostics("geometry-ready", sessionKey);
      }
      return;
    }
    if (activeYikeSession.matches(sessionKey)) {
      activeYikeSession = activeYikeSession.withGeometry(geometry);
      applyActiveYikeSessionState();
      publishYikeDiagnostics("active-geometry-ready", sessionKey);
      return;
    }
    pendingYikeSession = YikeSessionState.pending(sessionKey).withGeometry(geometry);
    if (!promotePendingYikeSessionIfReady()) {
      publishYikeDiagnostics("geometry-ready-new-pending", sessionKey);
    }
  }

  private boolean promotePendingYikeSessionIfReady() {
    if (!shouldPromotePendingSession(activeYikeSession, pendingYikeSession)) {
      return false;
    }
    String sessionKey = pendingYikeSession.sessionKey;
    activeYikeSession = pendingYikeSession;
    pendingYikeSession = YikeSessionState.empty();
    applyActiveYikeSessionState();
    publishYikeSessionSwitchDiagnostics("pending-promoted", sessionKey);
    return true;
  }

  private void applyActiveYikeSessionState() {
    hasResolvedYikeBoardSize =
        activeYikeSession != null
            && activeYikeSession.syncReady
            && activeYikeSession.resolvedBoardSize > 0;
    if (hasResolvedYikeBoardSize) {
      boardSize = activeYikeSession.resolvedBoardSize;
    }
    lastYikeGeometry =
        activeYikeSession != null && activeYikeSession.geometryReady
            ? activeYikeSession.geometry
            : null;
    sendYikeGeometryToReadBoard();
  }

  private void invalidateYikePlacementGeometry() {
    String sessionKey = activeYikeSession != null ? activeYikeSession.sessionKey : "";
    if (activeYikeSession != null && activeYikeSession.hasSessionKey()) {
      activeYikeSession = activeYikeSession.withGeometry(null);
    }
    pendingYikeSession = YikeSessionState.empty();
    lastYikeGeometry = null;
    clearYikeGeometryToReadBoard();
    publishYikeGeometryClearDiagnostics("placement-geometry-invalidated", sessionKey);
  }

  private void resetYikeSessions() {
    String resetSessionKey =
        activeYikeSession != null && activeYikeSession.hasSessionKey()
            ? activeYikeSession.sessionKey
            : pendingYikeSession != null && pendingYikeSession.hasSessionKey()
                ? pendingYikeSession.sessionKey
                : currentYikeSessionKey();
    activeYikeSession = YikeSessionState.empty();
    pendingYikeSession = YikeSessionState.empty();
    openedYikeRoom = "";
    lastYikeGeometry = null;
    hasResolvedYikeBoardSize = false;
    lastYikeSyncApplyAtMillis = 0L;
    publishYikeClearAndSessionSwitchDiagnostics("sessions-reset", resetSessionKey);
  }

  private void publishYikeDiagnostics(String reason, String sessionId) {
    ReadBoardObservation.inContext(
        EngineObservation.identityFor(Lizzie.leelaz),
        null,
        sessionId,
        () ->
            SyncDiagnosticsRecorder.getDefault()
                .updateYikeSession(buildYikeDiagnosticsSnapshot(reason, sessionId)));
  }

  private void recordYikeFailure(String reason, String sessionId, Throwable error) {
    ReadBoardObservation.inContext(
        EngineObservation.identityFor(Lizzie.leelaz),
        null,
        sessionId,
        () -> ReadBoardObservation.recordFailure(reason, error));
  }

  private void publishYikeGeometryClearDiagnostics(String reason, String sessionId) {
    lastYikeGeometryClearReason = yikeDiagnosticsReason(reason);
    publishYikeDiagnostics(reason, sessionId);
  }

  private void publishYikeSessionSwitchDiagnostics(String reason, String sessionId) {
    lastYikeSessionSwitchReason = yikeDiagnosticsReason(reason);
    publishYikeDiagnostics(reason, sessionId);
  }

  private void publishYikeClearAndSessionSwitchDiagnostics(String reason, String sessionId) {
    String safeReason = yikeDiagnosticsReason(reason);
    lastYikeGeometryClearReason = safeReason;
    lastYikeSessionSwitchReason = safeReason;
    publishYikeDiagnostics(safeReason, sessionId);
  }

  private YikeSessionDiagnosticsSnapshot buildYikeDiagnosticsSnapshot(
      String reason, String eventSessionId) {
    String routeKind = yikeRouteKind(currentYikeSourceUrl());
    YikeSessionState active =
        activeYikeSession == null ? YikeSessionState.empty() : activeYikeSession;
    YikeSessionState pending =
        pendingYikeSession == null ? YikeSessionState.empty() : pendingYikeSession;
    boolean effectiveGeometryReady =
        active.hasSessionKey() && active.geometryReady && lastYikeGeometry != null;
    String effectiveGeometrySessionKey = effectiveGeometryReady ? active.sessionKey : "";
    return YikeSessionDiagnosticsSnapshot.builder()
        .listenerEnabled(!isStoped)
        .currentRouteKind(routeKind)
        .currentSessionKey(currentYikeSessionKey())
        .eventSessionKey(eventSessionId)
        .activeSessionKey(active.sessionKey)
        .activeSyncReady(active.syncReady)
        .activeGeometryReady(active.geometryReady)
        .activeBoardSize(active.resolvedBoardSize)
        .pendingSessionKey(pending.sessionKey)
        .pendingSyncReady(pending.syncReady)
        .pendingGeometryReady(pending.geometryReady)
        .pendingBoardSize(pending.resolvedBoardSize)
        .effectiveGeometrySessionKey(effectiveGeometrySessionKey)
        .effectiveGeometryReady(effectiveGeometryReady)
        .placementGeometryAllowed(isBoardYikeRouteKind(routeKind) && effectiveGeometryReady)
        .lastGeometryClearReason(lastYikeGeometryClearReason)
        .lastSessionSwitchReason(lastYikeSessionSwitchReason)
        .lastYikeDebugEventSummary(lastYikeDebugEventSummary)
        .eventTimeMillis(System.currentTimeMillis())
        .source("OnlineDialog")
        .summary(yikeDiagnosticsReason(reason))
        .build();
  }

  private static String yikeDiagnosticsReason(String reason) {
    if (Utils.isBlank(reason)) {
      return "unknown";
    }
    String safe = reason.trim().replaceAll("[^A-Za-z0-9_.:-]+", "-");
    return safe.length() <= 80 ? safe : safe.substring(0, 80);
  }

  private String currentBrowserYikeUrl() {
    if (Lizzie.frame == null || Lizzie.frame.browserFrame == null) {
      return "";
    }
    try {
      return Lizzie.frame.browserFrame.currentBrowserUrlForSync();
    } catch (Exception ignored) {
      return "";
    }
  }

  private boolean shouldApplyYikeClearEnvelope(String clearHref, String syncHref) {
    String browserHref = currentBrowserYikeUrl();
    long elapsedMs =
        lastYikeSyncApplyAtMillis <= 0
            ? Long.MAX_VALUE
            : (System.currentTimeMillis() - lastYikeSyncApplyAtMillis);
    return shouldApplyYikeClearEnvelope(clearHref, browserHref, syncHref, elapsedMs);
  }

  private void updateYikeSyncStatus(String url, String status) {
    if (isYikeSyncType()) {
      Lizzie.frame.updateYikeLiveSyncStatus(url, status);
    }
  }

  private String text(String key, String fallback) {
    try {
      return resourceBundle.getString(key);
    } catch (MissingResourceException e) {
      return fallback;
    }
  }

  private int checkUrl() {
    String id = null;
    chineseRule = 1;
    chineseFlag = false;
    String url = txtUrl.getText().trim();
    Optional<YikeUrlInfo> yikeUrlInfo = YikeUrlParser.parse(url);
    if (yikeUrlInfo.isPresent()) {
      YikeUrlInfo info = yikeUrlInfo.get();
      roomId = info.getRoomId();
      ajaxUrl = info.getAjaxUrl();
      return info.getType();
    }
    if (url.endsWith("/0/0")) {
      url = url.substring(0, url.length() - 4);
    }
    Pattern up =
        Pattern.compile(
            "https*://(?s).*?([^\\./]+\\.[^\\./]+)/(?s).*?(live/[a-zA-Z]+/)([^/]+)/[0-9]+/([^/]+)[^\\n]*");
    Matcher um = up.matcher(url);
    if (um.matches() && um.groupCount() >= 4) {
      int type = 1;
      id = um.group(3);
      try {
        roomId = Long.parseLong(um.group(4));
      } catch (NumberFormatException e) {
        roomId = Long.parseLong(id);
        type = 2;
      }
      if (!Utils.isBlank(id) && roomId > 0) {
        ajaxUrl = "https://api." + um.group(1) + "/golive/dtl?id=" + id + "&flag=1";
        return type;
      }
    }
    up = Pattern.compile("https*://(?s).*?([^\\./]+\\.[^\\./]+)/(?s).*?(live/[a-zA-Z]+/)([^/]+)");
    um = up.matcher(url);
    if (um.matches() && um.groupCount() >= 3) {
      id = um.group(3);
      if (!Utils.isBlank(id)) {
        ajaxUrl = "https://api." + um.group(1) + "/golive/dtl?id=" + id;
        return 2;
      }
    }

    up =
        Pattern.compile(
            "https*://(?s).*?([^\\./]+\\.[^\\./]+)/(?s).*?(game/[a-zA-Z]+/)[0-9]+/([^/]+)");
    um = up.matcher(url);
    if (um.matches() && um.groupCount() >= 3) {
      roomId = Long.parseLong(um.group(3));
      if (roomId > 0) { // !Utils.isBlank(id)) {
        ajaxUrl = "https://api." + um.group(1) + "/golive/dtl?id=" + roomId;
        return 5;
      }
    }

    up =
        Pattern.compile(
            "https*://(?s).*?([^\\./]+\\.[^\\./]+)/(?s).*?(room=)([0-9]+)(&hall)(?s).*?");
    um = up.matcher(url);
    if (um.matches() && um.groupCount() >= 3) {
      roomId = Long.parseLong(um.group(3));
      if (roomId > 0) { // !Utils.isBlank(id)) {
        ajaxUrl = "https://api." + um.group(1) + "/golive/dtl?id=" + roomId;
        return 5;
      }
    }

    try {
      URI uri = new URI(url);
      queryMap = splitQuery(uri);
      if (queryMap != null) {
        if (queryMap.get("gameid") != null && queryMap.get("createtime") != null) {
          return 3;
        } else if (queryMap.get("gametag") != null && queryMap.get("uin") != null) {
          query = uri.getRawQuery();
          ajaxUrl =
              "http://wshall."
                  + new String(b4) // uri.getHost()
                  + "/wxnseed/Broadcast/RequestBroadcast?callback=jQuery1&"
                  + query;
          return 4;
        }
      }
    } catch (URISyntaxException e) {
      e.printStackTrace();
    }

    // Try
    ajaxUrl = url;
    return 99;
  }

  private void proc() throws IOException, URISyntaxException {
    refreshTime = Utils.txtFieldValue(txtRefreshTime);
    refreshTime = (refreshTime > 0 ? refreshTime : 10);
    final int syncType = type;
    final long syncRoomId = roomId;
    final String syncAjaxUrl = ajaxUrl;
    final int syncRefreshTime = refreshTime;
    final String syncSourceUrl = currentYikeSourceUrl();
    final int syncSessionId = nextYikeLiveSessionId();
    YikeSyncDebugLog.log(
        "OnlineDialog.proc type="
            + syncType
            + " roomId="
            + syncRoomId
            + " ajaxUrl="
            + syncAjaxUrl
            + " refreshTime="
            + syncRefreshTime);
    // if (!online.isShutdown()) {
    // online.shutdown();
    // }
    if (schedule != null && !schedule.isCancelled() && !schedule.isDone()) {
      schedule.cancel(false);
    }
    ensureOnlineExecutor();
    done = false;
    history = null;
    binaryHandicapMoves = 0;
    socketPublishedHistory = null;
    socketServerRecord = null;
    beginPendingYikeSession(syncSourceUrl);
    unitePollingComplete = false;
    lastUniteRecord = null;
    lastUniteStatus = null;
    if (Lizzie.frame != null && Lizzie.frame.browserFrame != null) {
      try {
        Lizzie.frame.browserFrame.stopYikeUnitePoller();
      } catch (Exception ignored) {
      }
    }
    prepareBoardForSync(syncType);
    switch (syncType) {
      case 1:
      case 5:
        online.execute(
            new Runnable() {
              @Override
              public void run() {
                BooleanSupplier stillFollowed = whileFollowing(syncType, syncSessionId);
                try {
                  req2(false, stillFollowed);
                } catch (URISyntaxException e) {
                  e.printStackTrace();
                  onRoomData(stillFollowed, OnlineDialog.this::showError, () -> {});
                }
              }
            });
        break;
      case 6:
        reqNewYikeRoom(
            false, syncAjaxUrl, syncRoomId, syncRefreshTime, syncSourceUrl, syncType, syncSessionId);
        break;
      case 7:
        startYikeUnitePolling(syncRoomId, syncSessionId, syncRefreshTime);
        break;
      case 2:
        refresh("(?s).*?(\\\"Content\\\":\\\")(.+)(\\\",\\\")(?s).*");
        break;
      case 3:
        req(true);
        break;
      case 4:
        req0();
        break;
      case 99:
        get(syncAjaxUrl, syncType, syncSessionId);
        break;
      default:
        break;
    }
  }

  private void ensureOnlineExecutor() {
    if (online == null || online.isShutdown() || online.isTerminated()) {
      online = Executors.newScheduledThreadPool(1);
    }
  }

  /**
   * A komi that the user chose stays while the same room is opened again, not in another one. The
   * board may show the previous game until the first record of the new room. That game keeps its komi
   * if the record never arrives, but one that the user chooses from now on is for the new room.
   */
  private void prepareBoardForSync(int syncType) {
    String room = currentYikeSessionKey();
    boolean sameRoom = !Utils.isBlank(room) && room.equals(openedYikeRoom);
    GameInfo displayed = Lizzie.board.getHistory().getGameInfo();
    openedYikeRoom = room;
    if (shouldClearBoardBeforeSync(hasActiveYikeSession(), syncType)) {
      Lizzie.board.clearForOnline();
    } else if (displayed.isOfOnlineRoom(room)) {
      // Another room was asked for in between, but the game of this one is still on the board.
      komiChoiceBeforeRoom = null;
    } else if (syncType != 99 && !sameRoom) {
      komiChoiceBeforeRoom = displayed.komiChoice();
    }
  }

  private boolean isKomiChosenForRoom(GameInfo current) {
    return current != null && current.changedKomi && current.komiChoice() != komiChoiceBeforeRoom;
  }

  private LiveKomi displayedKomi(GameInfo current) {
    return new LiveKomi(current.getKomi(), isKomiChosenForRoom(current), openedYikeRoom);
  }

  static boolean shouldClearBoardBeforeSync(boolean hasActiveSession, int syncType) {
    // Raw SGF URLs replace the board only after the shared import preparation succeeds.
    return !hasActiveSession && syncType != YikeUrlInfo.TYPE_NEW_LIVE_ROOM && syncType != 99;
  }

  private int nextYikeLiveSessionId() {
    yikeLiveSessionId++;
    return yikeLiveSessionId;
  }

  private void invalidateYikeLiveSession() {
    yikeLiveSessionId++;
  }

  static int normalizeYikeRefreshSeconds(int refreshTime) {
    return refreshTime > 0 ? refreshTime : 1;
  }

  static boolean shouldAcceptYikeLiveFetchResult(
      boolean stopped,
      boolean urlSgf,
      int currentType,
      int expectedType,
      int activeSessionId,
      int requestSessionId) {
    return !stopped && urlSgf && currentType == expectedType && activeSessionId == requestSessionId;
  }

  /**
   * Whether the sync that asks for something now is still the one that is followed when the answer
   * comes. A sync starts and stops on the event thread, so only a check there holds until the board
   * is changed. Reconnecting the socket of a room does not start another sync.
   */
  private BooleanSupplier whileFollowing(int expectedType, int requestSessionId) {
    return () ->
        shouldAcceptYikeLiveFetchResult(
            isStoped, LizzieFrame.urlSgf, type, expectedType, yikeLiveSessionId, requestSessionId);
  }

  /** Uses what a room sent, in the order it came, unless the user left the room. */
  private static void onRoomData(BooleanSupplier stillFollowed, Runnable update, Runnable close) {
    SwingUtilities.invokeLater(() -> useRoomData(stillFollowed, update, close));
  }

  private static void useRoomData(BooleanSupplier stillFollowed, Runnable update, Runnable close) {
    if (!stillFollowed.getAsBoolean()) {
      close.run();
      return;
    }
    if (isUserGameStarting()) holdRoomData();
    if (heldForGame == null) update.run();
    // A periodic request is the same step each time, and one of them is enough later.
    else heldForGame.putIfAbsent(update, () -> useRoomData(stillFollowed, update, close));
  }

  /**
   * A game takes the board, or the move that it goes on from, before its engines are ready, and it
   * may still fail to start. What the room sends meanwhile waits here. Event thread only, and null
   * at any other time.
   */
  private static Map<Runnable, Runnable> heldForGame;

  /**
   * Follows the state of the engine game, which changes under a lock of that game. So this never
   * waits, and the room is left or goes on in a later event.
   */
  public static void engineGameChanged(EngineGameSnapshot before, EngineGameSnapshot now) {
    if (now.starting()) {
      if (SwingUtilities.isEventDispatchThread()) holdRoomData();
      else SwingUtilities.invokeLater(OnlineDialog::holdRoomData);
    } else if (before.starting()) {
      SwingUtilities.invokeLater(() -> releaseRoomData(now.playing()));
    }
  }

  /**
   * A game against the user has started or will not start. If it has left the room, what waited is
   * dropped, and otherwise it is used, both in a later event.
   */
  static void userGameStartEnded() {
    SwingUtilities.invokeLater(() -> releaseRoomData(false));
  }

  private static boolean isUserGameStarting() {
    return Lizzie.frame != null && Lizzie.frame.isUserGameStarting();
  }

  private static void holdRoomData() {
    if (heldForGame == null) heldForGame = new LinkedHashMap<>();
  }

  private static void releaseRoomData(boolean engineGameStarted) {
    if (engineGameStarted) stopFollowing();
    // The user can start another game before this event.
    if (Lizzie.engineGame.current().starting()) return;
    var held = heldForGame;
    heldForGame = null;
    if (held == null) return;
    for (Runnable update : held.values()) {
      try {
        update.run();
      } catch (RuntimeException unusable) {
        // One packet that cannot be used does not take the others with it, as in events of their own.
        unusable.printStackTrace();
      }
    }
  }

  /** Leaves the room, if one is followed, because the board now belongs to a game of the user. */
  static void stopFollowing() {
    if (LizzieFrame.urlSgf && LizzieFrame.onlineDialog != null) LizzieFrame.onlineDialog.stopSync();
  }

  private static void onSocketData(Socket socket, BooleanSupplier stillFollowed, Runnable update) {
    onRoomData(stillFollowed, update, socket::close);
  }

  LiveKomi resolveLiveKomi(GameInfo currentGameInfo, double remoteKomi) {
    return isKomiChosenForRoom(currentGameInfo)
        ? displayedKomi(currentGameInfo)
        : new LiveKomi(remoteKomi, false, openedYikeRoom);
  }

  private static GameInfo currentLiveGameInfo() {
    if (Lizzie.board == null || Lizzie.board.getHistory() == null) {
      return null;
    }
    return Lizzie.board.getHistory().getGameInfo();
  }

  private boolean shouldSyncYikeMainlineOnly() {
    return type == YikeUrlInfo.TYPE_OLD_LIVE_ROOM
        || type == YikeUrlInfo.TYPE_OLD_LIVE_BOARD
        || type == YikeUrlInfo.TYPE_GAME_ROOM
        || type == YikeUrlInfo.TYPE_NEW_LIVE_ROOM
        || type == YikeUrlInfo.TYPE_UNITE_ROOM;
  }

  private boolean shouldReplaceYikeMainline() {
    return type == YikeUrlInfo.TYPE_NEW_LIVE_ROOM || type == YikeUrlInfo.TYPE_UNITE_ROOM;
  }

  /** Filter the received evaluations before overlaying compatible desktop analysis. */
  private static void prepareServerAnalysis(SGFParser.OnlineSgf parsed, BoardHistoryList rulesOwner,
      LiveKomi komi) {
    var incoming = parsed.history();
    var info = incoming.getGameInfo();
    if (Double.compare(parsed.analysisKomi(), komi.value) != 0
        || parsed.analysisHandicap() != info.getHandicap()
        || !rulesOwner.acceptsDeclaredOnlineAnalysis(incoming)) {
      incoming.clearOnlineAnalysis();
    }
    komi.applyTo(info);
  }

  private static void prepareMergedRecord(SGFParser.OnlineSgf parsed, BoardHistoryList current,
      LiveKomi komi) {
    prepareServerAnalysis(parsed, current, komi);
    var displayed = current.getGameInfo();
    komi.applyTo(displayed);
    displayed.setHandicap(parsed.history().getGameInfo().getHandicap());
  }

  static void preserveYikeReview(BoardHistoryList existing, BoardHistoryList incoming,
      boolean keepSideVariations, boolean compatibleRules) {
    BoardHistoryNode existingNode = existing.getStart();
    BoardHistoryNode incomingNode = incoming.getStart();
    if (!Arrays.equals(SGFParser.resolveHistoryBoardSize(existing),
        SGFParser.resolveHistoryBoardSize(incoming))) {
      return;
    }
    // Authored review follows the common position history; evaluations also depend on scoring.
    boolean keepAnalysis = compatibleRules
        && existing.getGameInfo().hasSameKomiAndHandicap(incoming.getGameInfo());
    while (existingNode != null
        && incomingNode != null
        && existingNode.sameRecordedPosition(incomingNode)) {
      keepAnalysis &= existingNode.getData().blackToPlay == incomingNode.getData().blackToPlay;
      if (keepAnalysis) incomingNode.preserveStrongerAnalysisFrom(existingNode);
      incomingNode.getData().preserveOnlineAnnotationsFrom(existingNode.getData());
      if (keepSideVariations) incomingNode.copySideVariationsFrom(existingNode, keepAnalysis);
      existingNode = existingNode.next(true).orElse(null);
      incomingNode = incomingNode.next(true).orElse(null);
    }
  }

  static int countMissingYikeCurveNodes(BoardHistoryList history) {
    if (history == null || history.getCurrentHistoryNode() == null) {
      return 0;
    }
    int count = 0;
    BoardHistoryNode node = history.getCurrentHistoryNode();
    while (node.previous().isPresent()) node = node.previous().get();
    while (node.next().isPresent()) {
      node = node.next().get();
      BoardData data = node.getData();
      if (isYikeCurveAnalysisNode(data)
          && (data.hasRestrictedPrimaryAnalysis() || !data.hasDisplayablePrimaryAnalysis())) {
        count++;
      }
    }
    return count;
  }

  private static boolean isYikeCurveAnalysisNode(BoardData data) {
    return data != null && (data.isMoveNode() || (data.isPassNode() && !data.dummy));
  }

  public void parseSgf(String data, String format, int num, boolean decode, boolean first) {
    parseSgf(data, format, num, decode, first, null);
  }

  /** Returns true when this call synchronously applied or confirmed the current game record. */
  @SuppressWarnings("deprecation")
  private boolean parseSgf(
      String data,
      String format,
      int num,
      boolean decode,
      boolean first,
      BooleanSupplier stillCurrent) {
    YikeSyncDebugLog.log(
        "OnlineDialog.parseSgf entry edt="
            + SwingUtilities.isEventDispatchThread()
            + " type="
            + type
            + " first="
            + first
            + " dataLen="
            + (data == null ? -1 : data.length())
            + " formatBlank="
            + Utils.isBlank(format));
    if (!SwingUtilities.isEventDispatchThread()) {
      onRoomData(
          stillCurrent == null ? () -> true : stillCurrent,
          () -> parseSgf(data, format, num, decode, first, stillCurrent),
          () -> {});
      return false;
    }
    if (stillCurrent != null && !stillCurrent.getAsBoolean()) {
      return false;
    }
    JSONObject o = null;
    JSONObject live = null;
    try {
      o = new JSONObject(data);
      o = o.optJSONObject("Result");
      if (o != null) {
        live = o.optJSONObject("live");
      }
      if (live == null) {
        JSONObject root = new JSONObject(data);
        live = root.optJSONObject("result");
      }
    } catch (JSONException e) {
    }
    String sgf = "";
    if (live != null) {
      sgf = live.optString("Content");
      if (Utils.isBlank(sgf)) {
        sgf = firstNonBlank(live.optString("sgf"), live.optString("clean_sgf"));
      }
      if (Utils.isBlank(sgf)) {
        YikeSyncDebugLog.log("OnlineDialog.parseSgf no sgf in live payload");
        String sourceUrl = currentYikeSourceUrl();
        String status = text("YikeLiveDialog.syncNoSgf", "No SGF is available yet.");
        updateYikeSyncStatus(sourceUrl, status);
        Lizzie.frame.revealYikeLiveSyncStatus(sourceUrl, status);
        return false;
      }
    }
    if (Utils.isBlank(sgf)) {
      if (!Utils.isBlank(format)) {
        Pattern sp = Pattern.compile(format);
        Matcher sm = sp.matcher(data);
        if (sm.matches() && sm.groupCount() >= num) {
          sgf = sm.group(num);
          if (decode) {
            sgf = URLDecoder.decode(sgf);
          }
        }
      } else {
        sgf = data;
        // This is read on another thread, and a game can take the board meanwhile.
        Lizzie.frame.loadSgfStringAsync(sgf, 0, Lizzie.config.readKomi, false, null,
            () -> heldForGame == null && !isUserGameStarting()
                && (stillCurrent == null || stillCurrent.getAsBoolean()));
        return false;
      }
    }
    try {
      if (shouldSyncYikeMainlineOnly()) {
        sgf = YikeSgfMainline.withoutVariations(sgf);
      }
      var record = YikeRecord.from(sgf, live);
      boolean replace = shouldReplaceYikeMainline();
      if (replace && ((publishedYikeGame != null && publishedYikeGame.session() == yikeLiveSessionId
              && record.equals(publishedYikeGame.record()))
          || (type == YikeUrlInfo.TYPE_UNITE_ROOM && unitePollingComplete))) return true;
      YikeSyncDebugLog.log("OnlineDialog.parseSgf parsing sgf len=" + sgf.length());
      var parsed = SGFParser.parseOnlineSgf(sgf, first || (replace && Lizzie.config.readKomi),
          record.komi(), record.handicap());
      if (parsed != null) {
        BoardHistoryList liveNode = parsed.history();
        YikeSyncDebugLog.log("OnlineDialog.parseSgf liveNode move=" + liveNode.getMoveNumber()
            + " boardWidth=" + Board.boardWidth + " replace=" + replace);
        boardSize = SGFParser.resolveHistoryBoardSize(liveNode)[0];
        onYikeBoardSizeResolved();
        GameInfo info = liveNode.getGameInfo();
        blackPlayer = firstNonBlank(record.black(), info.getPlayerBlack());
        whitePlayer = firstNonBlank(record.white(), info.getPlayerWhite());
        double komi = record.komi() != null ? record.komi() : info.getKomi();
        GameInfo currentInfo = currentLiveGameInfo();
        LiveKomi liveKomi;
        if (replace && !Lizzie.config.readKomi) {
          boolean sameGame = isPublishedYikeGame(Lizzie.board.getHistory());
          liveKomi =
              displayedKomi(sameGame || isKomiChosenForRoom(currentInfo) ? currentInfo : info);
        } else {
          liveKomi = resolveLiveKomi(currentInfo, komi);
        }
        if (replace) {
          replaceYikeMainline(parsed, record, liveKomi);
          return true;
        }
        String finalResult = record.finalResult(info);
        if (!record.result().isEmpty()) liveNode.getMainEnd().getData().prependOnlineResult(record.result());
        int diffMove = Lizzie.board.syncOnlineHistory(liveNode,
            current -> {
              GameInfo displayed = current.getGameInfo();
              LiveKomi effective =
                  first && Lizzie.config.readKomi ? liveKomi : displayedKomi(displayed);
              prepareMergedRecord(parsed, current, effective);
              if (!finalResult.isEmpty()) displayed.setResultNoUI(finalResult);
              return null;
            });
        YikeSyncDebugLog.log(
            "OnlineDialog.parseSgf synced diffMove="
                + diffMove
                + " currentMove="
                + Lizzie.board.getHistory().getMoveNumber());
        sendYikeContextToReadBoard(liveNode != null ? liveNode.getMoveNumber() : 0);
        if (Utils.isBlank(blackPlayer)) {
          Pattern spb =
              Pattern.compile("(?s).*?(\\\"BlackPlayer\\\":\\\")([^\"]+)(\\\",\\\")(?s).*");
          Matcher smb = spb.matcher(data);
          if (smb.matches() && smb.groupCount() >= 2) {
            blackPlayer = smb.group(2);
          }
        }
        if (Utils.isBlank(whitePlayer)) {
          Pattern spw =
              Pattern.compile("(?s).*?(\\\"WhitePlayer\\\":\\\")([^\\\"]+)(\\\",\\\")(?s).*");
          Matcher smw = spw.matcher(data);
          if (smw.matches() && smw.groupCount() >= 2) {
            whitePlayer = smw.group(2);
          }
        }
        if (first) {
          Lizzie.frame.setPlayers(whitePlayer, blackPlayer);
          Lizzie.board.getHistory().getGameInfo().setPlayerBlack(blackPlayer);
          Lizzie.board.getHistory().getGameInfo().setPlayerWhite(whitePlayer);
          if (Lizzie.config.readKomi) {
            Lizzie.board.getHistory().getGameInfo().refreshKomiDisplay();
          }
          firstTime = false;
        }
        if (!finalResult.isEmpty()) {
          if (schedule != null) schedule.cancel(false);
          Lizzie.frame.setResult(finalResult);
        }
        if (first || !finalResult.isEmpty()) {
          Lizzie.frame.refresh();
        }
        scheduleYikeCurveCompletionIfNeeded();
        return true;
      } else {
        YikeSyncDebugLog.log("OnlineDialog.parseSgf SGFParser returned null");
        updateYikeSyncStatus(
            currentYikeSourceUrl(), text("YikeLiveDialog.syncFailed", "Yike sync failed."));
        showError();
      }
    } catch (RuntimeException e) {
      YikeSyncDebugLog.log("OnlineDialog.parseSgf runtime error: " + e.toString());
      updateYikeSyncStatus(
          currentYikeSourceUrl(),
          text("YikeLiveDialog.syncFailed", "Yike sync failed.") + ": " + e.getMessage());
      showError();
    }
    return false;
  }

  private void replaceYikeMainline(
      SGFParser.OnlineSgf parsed, YikeRecord record, LiveKomi liveKomi) {
    BoardHistoryList liveNode = parsed.history();
    BoardHistoryNode tip = liveNode.getMainEndWithPass();
    liveNode.setHead(tip);
    GameInfo info = liveNode.getGameInfo();
    info.setPlayerBlack(blackPlayer);
    info.setPlayerWhite(whitePlayer);
    Lizzie.board.replaceOnlineHistory(liveNode, current -> {
      boolean sameGame = isPublishedYikeGame(current);
      boolean compatibleRules = sameGame && current.transferRulesToOnlineReplacement(liveNode);
      prepareServerAnalysis(parsed, liveNode, liveKomi);
      for (BoardHistoryNode node = liveNode.getStart(); node != null; node = node.next(true).orElse(null)) {
        node.getData().rememberOnlineAnnotations(node == tip ? record.result() : "");
      }
      if (sameGame) {
        boolean unite = type == YikeUrlInfo.TYPE_UNITE_ROOM;
        preserveYikeReview(current, liveNode, unite, compatibleRules);
        if (unite && current.getCurrentHistoryNode() != current.getMainEnd()) {
          liveNode.setHead(current.getCurrentHistoryNode().correspondingOnlineCursor(liveNode.getStart()));
        }
      }
      if (!Utils.isBlank(record.result())) {
        info.setResultNoUI(record.result());
        tip.getData().prependOnlineResult(record.result());
      }
      return sameGame;
    });
    publishedYikeGame = new PublishedYikeGame(ajaxUrl, roomId, yikeLiveSessionId, liveNode.getStart().getData(), record);
    firstTime = false;
    // The result may arrive one poll after the terminal status.
    if (!record.finalResult(info).isEmpty()) {
      if (type == YikeUrlInfo.TYPE_UNITE_ROOM) {
        unitePollingComplete = true;
        if (Lizzie.frame.browserFrame != null) Lizzie.frame.browserFrame.stopYikeUnitePoller();
      } else if (schedule != null) {
        schedule.cancel(false);
      }
    }
    if (Lizzie.config.readKomi) info.refreshKomiDisplay();
    Lizzie.frame.setPlayers(whitePlayer, blackPlayer);
    Lizzie.frame.setResult(info.getResult());
    Lizzie.frame.refresh();
    sendYikeContextToReadBoard(tip.getData().moveNumber);
    YikeSyncDebugLog.log(
        "OnlineDialog.replaceYikeMainline done currentMove="
            + Lizzie.board.getHistory().getMoveNumber());
    scheduleYikeCurveCompletionIfNeeded();
  }

  private void scheduleYikeCurveCompletionIfNeeded() {
    if (isYikeSyncType() && Lizzie.frame != null) {
      Lizzie.frame.scheduleYikeLiveCurveCompletion(currentYikeSourceUrl());
    }
  }

  public void get() throws IOException {
    get(ajaxUrl, type, yikeLiveSessionId);
  }

  private void get(String requestAjaxUrl, int expectedType, int requestSessionId) throws IOException {
    BooleanSupplier stillCurrent = whileFollowing(expectedType, requestSessionId);
    new Thread() {
      public void run() {
        try {
          URL url = URI.create(requestAjaxUrl).toURL();
          HttpURLConnection con = (HttpURLConnection) NetworkProxy.openConnection(url);

          con.setRequestMethod("GET");
          con.setRequestProperty(
              "User-Agent",
              "Mozilla/5.0 (Linux; U; Android 2.3.6; zh-cn; GT-S5660 Build/GINGERBREAD) AppleWebKit/533.1 (KHTML, like Gecko) Version/4.0 Mobile Safari/533.1 MicroMessenger/4.5.255");
          con.setConnectTimeout(10 * 1000);
          con.setReadTimeout(10 * 1000);
          con.getResponseCode();

          BufferedReader in =
              new BufferedReader(new InputStreamReader(con.getInputStream(), "UTF-8"));
          StringBuffer response = new StringBuffer();
          String line;
          while ((line = in.readLine()) != null) {
            response.append(line);
            response.append((char) 10);
          }
          in.close();
          String sgf = response.toString();
          parseSgf(sgf, "", 0, false, true, stillCurrent);
        } catch (IOException e) {
          // TODO Auto-generated catch block
          e.printStackTrace();
          showNetworkProxyConfigWarning(e);
        }
      }
    }.start();
  }

  private void reqNewYikeRoom(
      boolean clear,
      String requestAjaxUrl,
      long requestRoomId,
      int requestRefreshTime,
      String sourceUrl,
      int expectedType,
      int requestSessionId) {
    YikeSyncDebugLog.log(
        "OnlineDialog.reqNewYikeRoom clear="
            + clear
            + " ajaxUrl="
            + requestAjaxUrl
            + " roomId="
            + requestRoomId
            + " expectedType="
            + expectedType
            + " currentType="
            + type
            + " requestSessionId="
            + requestSessionId
            + " activeSessionId="
            + yikeLiveSessionId
            + " refreshTime="
            + requestRefreshTime);
    if (clear) Lizzie.board.clearForOnline();
    ensureOnlineExecutor();
    final int refreshSeconds = normalizeYikeRefreshSeconds(requestRefreshTime);
    AtomicBoolean invalidProxyConfig = new AtomicBoolean();
    BooleanSupplier stillCurrent = whileFollowing(expectedType, requestSessionId);
    Runnable fetch =
        new Runnable() {
          @Override
          public void run() {
            if (invalidProxyConfig.get()) {
              return;
            }
            if (!stillCurrent.getAsBoolean()) {
              YikeSyncDebugLog.log(
                  "OnlineDialog.reqNewYikeRoom skipped state stopped="
                      + isStoped
                      + " urlSgf="
                      + LizzieFrame.urlSgf
                      + " expectedType="
                      + expectedType
                      + " actualType="
                      + type
                      + " requestSessionId="
                      + requestSessionId
                      + " activeSessionId="
                      + yikeLiveSessionId);
              return;
            }
            try {
              YikeSyncDebugLog.log("OnlineDialog.reqNewYikeRoom fetch start");
              String response = yikeApiClient.fetch(requestAjaxUrl);
              if (!stillCurrent.getAsBoolean()) {
                YikeSyncDebugLog.log(
                    "OnlineDialog.reqNewYikeRoom drop stale fetch result expectedType="
                        + expectedType
                        + " actualType="
                        + type
                        + " requestSessionId="
                        + requestSessionId
                        + " activeSessionId="
                        + yikeLiveSessionId);
                return;
              }
              YikeApiClient.YikeLiveDetail detail = YikeApiClient.parseLiveDetail(response);
              YikeSyncDebugLog.log(
                  "OnlineDialog.reqNewYikeRoom fetched status="
                      + detail.getStatus()
                      + " sgfLen="
                      + (detail.getSgf() == null ? -1 : detail.getSgf().length()));
              // A stop or another room can come between the check above and this point.
              onRoomData(
                  stillCurrent,
                  () -> useYikeRoomAnswer(response, detail, sourceUrl, stillCurrent),
                  () -> {});
            } catch (IOException | JSONException e) {
              YikeSyncDebugLog.log("OnlineDialog.reqNewYikeRoom error: " + e.toString());
              onRoomData(
                  stillCurrent,
                  () -> {
                    recordYikeFailure("yike-fetch", yikeSessionKey(sourceUrl), e);
                    if (e instanceof IOException
                        && showNetworkProxyConfigWarning((IOException) e)) {
                      invalidProxyConfig.set(true);
                    }
                    updateYikeSyncStatus(
                        sourceUrl,
                        text("YikeLiveDialog.syncFailed", "Yike sync failed.")
                            + ": "
                            + e.getMessage());
                    showError();
                  },
                  () -> {});
            }
          }
        };
    online.execute(fetch);
    schedule =
        online.scheduleWithFixedDelay(fetch, refreshSeconds, refreshSeconds, TimeUnit.SECONDS);
  }

  private void useYikeRoomAnswer(
      String response,
      YikeApiClient.YikeLiveDetail detail,
      String sourceUrl,
      BooleanSupplier stillCurrent) {
    if (detail.getStatus() > 3 && schedule != null) schedule.cancel(false);
    if (Utils.isBlank(detail.getSgf())) {
      String noSgfStatus = text("YikeLiveDialog.syncNoSgf", "No SGF is available yet.");
      updateYikeSyncStatus(sourceUrl, noSgfStatus);
      Lizzie.frame.revealYikeLiveSyncStatus(sourceUrl, noSgfStatus);
      return;
    }
    // A record that cannot be used reports that after this, so its status is the one that stays.
    updateYikeSyncStatus(
        sourceUrl,
        detail.getStatus() >= 3
            ? text("YikeLiveDialog.syncedFinished", "Synced. This game has finished.")
            : text("YikeLiveDialog.syncedWatching", "Synced. Watching for updates."));
    parseSgf(response, "", 0, false, firstTime, stillCurrent);
  }

  public void refresh(String format) throws IOException {
    refresh(format, 2, true, false);
  }

  public void refresh(String format, int num, boolean needSchedule, boolean decode)
      throws IOException {
    Map params = new HashMap();
    final AjaxHttpRequest ajax = new AjaxHttpRequest();
    BooleanSupplier stillCurrent = whileFollowing(type, yikeLiveSessionId);

    ajax.setReadyStateChangeListener(
        new AjaxHttpRequest.ReadyStateChangeListener() {
          public void onReadyStateChange() {
            int readyState = ajax.getReadyState();
            if (readyState == AjaxHttpRequest.STATE_COMPLETE) {
              String sgf = ajax.getResponseText();
              parseSgf(sgf, format, num, decode, firstTime, stillCurrent);
            }
          }
        });

    if (needSchedule && !isStoped && type == 101) { // 弈客暂时不需要刷新了
      timer =
          new Timer(
              refreshTime * 1000,
              new ActionListener() {
                public void actionPerformed(ActionEvent evt) {
                  if (!LizzieFrame.urlSgf) {
                    timer.stop();
                    ajax.abort();
                  } else {
                    try {
                      ajax.open("GET", ajaxUrl, true);
                      ajax.send(params);
                    } catch (IOException e) {
                      e.printStackTrace();
                      if (showNetworkProxyConfigWarning(e)) {
                        timer.stop();
                      }
                    }
                  }
                }
              });
      timer.start();
    } else {
      try {
        ajax.open("GET", ajaxUrl, true);
        ajax.send(params);
      } catch (IOException e) {
        e.printStackTrace();
        showNetworkProxyConfigWarning(e);
      }
    }
  }

  public void getSgf(String chessid) {
    if (!Utils.isBlank(chessid)) {
      ajaxUrl = new String(b3) + chessid;
      try {
        refresh("(jQuery1\\(\\\")([^\\\"]+)(?s).*", 2, false, true);
      } catch (IOException e) {
        e.printStackTrace();
        showNetworkProxyConfigWarning(e);
      }
    }
  }

  public void req0() {
    recordWithoutRoom = null;
    rememberRecordWithoutRoom();
    askForFeed(true);
  }

  private void askForFeed(boolean firstRequest) {
    String address = ajaxUrl;
    BooleanSupplier stillFollowed = whileFollowing(type, yikeLiveSessionId);
    new Thread(() -> askForFeed(address, firstRequest, stillFollowed), "online-room-feed").start();
  }

  /** The first answer of these rooms tells which feed to open. Without it, it is asked for again. */
  private void askForFeed(String address, boolean firstRequest, BooleanSupplier stillFollowed) {
    try {
      Matcher answer = Pattern.compile("jQuery[^\\(]*\\(((?s).*?)\\)").matcher(answerOf(address));
      if (answer.matches()) {
        var room = new JSONObject(answer.group(1));
        onRoomData(stillFollowed, () -> openAnnouncedFeed(room, firstRequest), () -> {});
        return;
      }
    } catch (IOException e) {
      e.printStackTrace();
      if (showNetworkProxyConfigWarning(e)) return;
    } catch (JSONException unreadable) {
      unreadable.printStackTrace();
    }
    onRoomData(stillFollowed, () -> askForFeedLater(stillFollowed), () -> {});
  }

  private static String answerOf(String address) throws IOException {
    var answer = new AtomicReference<>("");
    var ajax = new AjaxHttpRequest();
    ajax.setReadyStateChangeListener(
        new AjaxHttpRequest.ReadyStateChangeListener() {
          public void onReadyStateChange() {
            // The character set of the answer is known only until the request has ended.
            if (ajax.getReadyState() == AjaxHttpRequest.STATE_COMPLETE) {
              answer.set(ajax.getResponseText());
            }
          }
        });
    ajax.open("GET", address, false);
    ajax.send(new HashMap<>());
    return answer.get();
  }

  private void askForFeedLater(BooleanSupplier stillFollowed) {
    schedule =
        online.schedule(
            () -> onRoomData(stillFollowed, () -> askForFeed(false), () -> {}),
            Math.max(refreshTime, MIN_SECONDS_BETWEEN_CONNECTIONS),
            TimeUnit.SECONDS);
  }

  @SuppressWarnings("unchecked")
  private void openAnnouncedFeed(JSONObject room, boolean clear) {
    if (0 == room.optInt("result") && 0 == room.optInt("ResultID")) {
      chineseRule = 0;
    }
    queryMap.put("gameid", List.of("369"));
    queryMap.put("showtype", List.of(room.optString("ShowType")));
    queryMap.put("showid", List.of(room.optString("ShowID")));
    queryMap.put("createtime", List.of(room.optString("CreateTime")));
    reReq(clear);
  }

  private void reReq(boolean clear) {
    try {
      req(clear);
    } catch (IOException | URISyntaxException e) {
      e.printStackTrace();
      if (e instanceof IOException) {
        showNetworkProxyConfigWarning((IOException) e);
      }
    }
  }

  /**
   * What the board said when a binary room was last heard. The room may come back long after the user
   * took it for closed and went on alone. Null while the room is heard. Event thread only.
   */
  private GameEditSnapshot recordWithoutRoom;

  private void rememberRecordWithoutRoom() {
    if (recordWithoutRoom == null) recordWithoutRoom = GameEditSnapshot.capture(Lizzie.board);
  }

  /** Opening the feed again clears the board, so what the user added meanwhile ends the room. */
  private void useOpenedFeed(WebSocketClient feed, boolean cleared) {
    if (!cleared) {
      if (!recordWithoutRoom.hasSameRecord(Lizzie.board)) {
        stopSync();
        return;
      }
      Lizzie.board.clearForOnline();
    }
    recordWithoutRoom = null;
    askForRoom(feed);
  }

  /**
   * @param clear whether to clear the board now. Otherwise the board keeps its record until the feed
   *     is open, because the server can be away for a while.
   */
  private void req(boolean clear) throws IOException, URISyntaxException {
    seqs = 0;
    URI uri = new URI(new String(type == 3 ? b : b2));

    if (clear) {
      Lizzie.board.clearForOnline();
      recordWithoutRoom = null;
    }
    rememberRecordWithoutRoom();
    closeFeed();
    BooleanSupplier stillFollowed = whileFollowing(type, yikeLiveSessionId);
    client =
        new WebSocketClient(uri) {
          /** What a replaced feed still sends is dropped. The next one sends the record from its start. */
          private final BooleanSupplier stillUsed =
              () -> client == this && stillFollowed.getAsBoolean();

          public void onOpen(ServerHandshake arg0) {
            onRoomData(stillUsed, () -> useOpenedFeed(this, clear), this::close);
          }

          public void onMessage(String arg0) {
            // System.out.println("socket message" + arg0);
          }

          public void onError(Exception arg0) {
            // arg0.printStackTrace();
            // System.out.println("socket error");
          }

          public void onClose(int arg0, String arg1, boolean arg2) {
            // System.out.println("socket close:" + arg0 + ":" + arg1 + ":" + arg2);
            // Also called when the feed could not connect.
            onRoomData(stillUsed, OnlineDialog.this::openAgainLater, () -> {});
          }

          public void onMessage(ByteBuffer bytes) {
            // System.out.println("socket message ByteBuffer" +
            // byteArrayToHexString(bytes.array()));
            onRoomData(stillUsed, () -> use(bytes), this::close);
          }

          private void use(ByteBuffer bytes) {
            try {
              parseReq(bytes);
            } catch (RuntimeException unreadable) {
              // The library does the same with what onMessage throws, and keeps reading the feed.
              onError(unreadable);
            }
          }
        };

    NetworkProxy.configure(client);
    client.connect();
  }

  /** Does nothing to a feed that is still connecting; that one is closed when it opens. */
  private static void closeFeed() {
    WebSocketClient feed = client;
    client = null;
    if (feed != null) feed.close();
  }

  private void askForRoom(WebSocketClient feed) {
    send(
        feed,
        req1(
            90,
            ++seqs,
            23406,
            Utils.intOfMap(queryMap, "gameid"),
            Utils.intOfMap(queryMap, "showtype"),
            Utils.intOfMap(queryMap, "showid"),
            Utils.intOfMap(queryMap, "createtime")));
  }

  private void askForUpdates() {
    // The event thread can be behind by more than one of these, and the first may stop the others.
    if (schedule.isCancelled()) return;
    if (client != null && client.isOpen()) {
      send(
          client,
          req2(
              54,
              ++seqs,
              23413,
              Utils.intOfMap(queryMap, "gameid"),
              Utils.intOfMap(queryMap, "showtype"),
              Utils.intOfMap(queryMap, "showid"),
              Utils.intOfMap(queryMap, "createtime")));
    } else {
      schedule.cancel(false);
      if (!done) {
        reReq(false);
      }
    }
  }

  /** The periodic requests open a closed feed again. Without an answer of the room none run yet. */
  private void openAgainLater() {
    if (done) return;
    rememberRecordWithoutRoom();
    if (!isAskingPeriodically()) {
      askPeriodically(Math.max(refreshTime, MIN_SECONDS_BETWEEN_CONNECTIONS));
    }
  }

  private boolean isAskingPeriodically() {
    return schedule != null && !schedule.isDone();
  }

  private void askPeriodically(int firstDelay) {
    BooleanSupplier stillFollowed = whileFollowing(type, yikeLiveSessionId);
    Runnable ask = this::askForUpdates;
    schedule =
        online.scheduleAtFixedRate(
            () -> onRoomData(stillFollowed, ask, () -> {}),
            firstDelay,
            refreshTime,
            TimeUnit.SECONDS);
  }

  private static void send(WebSocketClient feed, byte[] request) {
    try {
      feed.send(request);
    } catch (WebsocketNotConnectedException closedMeanwhile) {
      // The feed is opened again, see openAgainLater.
    }
  }

  public byte[] req1(int len, int seq, int msgID, int gameId, int showType, int showId, int time) {
    ByteBuffer bytes = ByteBuffer.allocate(len);
    bytes.putShort((short) len);
    bytes.putShort((short) 1);
    bytes.putInt(seq);
    bytes.putShort((short) -4);
    bytes.putInt(50000);
    bytes.put((byte) 0);
    bytes.put((byte) 0);
    bytes.putShort((short) msgID);
    bytes.putShort((short) 0);
    bytes.putInt(1000);
    bytes.put((byte) 0);
    bytes.put((byte) 234);
    bytes.putShort((short) 0);
    bytes.putShort((short) 0);
    bytes.putShort((short) 60);
    bytes.putInt(0);
    bytes.putInt(gameId);
    bytes.putInt(showType);
    bytes.putInt(showId);
    bytes.putInt(0);
    bytes.putInt(-1);
    bytes.putInt(0);
    bytes.putShort((short) 0);
    bytes.putInt(3601);
    bytes.putInt(time);
    bytes.putInt(0);
    bytes.putInt(0);
    bytes.putInt(0);
    bytes.putInt(0);
    bytes.putInt(1);
    return bytes.array();
  }

  public byte[] req2(int len, int seq, int msgID, int gameId, int showType, int showId, int time) {
    ByteBuffer bytes = ByteBuffer.allocate(len);
    bytes.putShort((short) len);
    bytes.putShort((short) 1);
    bytes.putInt(seq);
    bytes.putShort((short) -4);
    bytes.putInt(50000);
    bytes.put((byte) 0);
    bytes.put((byte) 0);
    bytes.putShort((short) msgID);
    bytes.putShort((short) 0);
    bytes.putInt(1000);
    bytes.put((byte) 0);
    bytes.put((byte) 234);
    bytes.putShort((short) 0);
    bytes.putShort((short) 0);
    bytes.putShort((short) 24);
    bytes.putInt(0);
    bytes.putInt(gameId);
    bytes.putInt(showType);
    bytes.putInt(showId);
    bytes.putShort((short) 0);
    bytes.putInt(3601);
    return bytes.array();
  }

  public void parseReq(ByteBuffer res) {
    res.get();
    res.get();
    int msgID = res.getShort();
    // System.out.println("recv msgID:" + msgID);
    if (msgID == 23406) {
      res.getShort();
      res.getInt();
      res.get();
      res.get();
      res.getShort();
      res.getShort();
      res.getShort();

      int resultId = res.getInt();
      res.getInt();
      res.getInt();
      res.getInt();
      res.getInt();
      int showFragmentNum = res.getInt();
      List<Fragment> fragmentList = new ArrayList<Fragment>();
      if (showFragmentNum > 0) {
        for (int i = 0; i < showFragmentNum; i++) {
          int len = res.getShort();
          byte[] frag = new byte[len];
          res.get(frag, res.arrayOffset(), len);
          fragmentList.add(new Fragment(len, frag));
        }

        processFrag(fragmentList);
      }

      if (resultId == 23409 || resultId == 23412) {
        done = true;
        getSgf(Utils.stringOfMap(queryMap, "chessid"));
      }

      res.getInt();
      res.getInt();
      res.getInt();
      int transparentLen = res.getShort();
      // TODO
      if (transparentLen > 0) {
        // Transparent
      } else {
        res.get();
      }
      if (type == 3) {
        res.getInt();
        res.getInt();
        res.getInt();
      }

      if (!done && !isAskingPeriodically()) askPeriodically(1);
    } else if (msgID == 23407) {
      res.getShort();
      res.getInt();
      res.get();
      res.get();
      res.getShort();
      res.getShort();
      res.getShort();

      res.getInt();
      res.getInt();
      res.getInt();
      res.getInt();
      int showFragmentNum = res.getInt();
      List<Fragment> fragmentList = new ArrayList<Fragment>();
      if (showFragmentNum > 0) {
        for (int i = 0; i < showFragmentNum; i++) {
          int len = res.getShort();
          byte[] frag = new byte[len];
          res.get(frag, res.arrayOffset(), len);
          fragmentList.add(new Fragment(len, frag));
        }
        processFrag(fragmentList);
      }

    } else if (msgID == 23413) {
      res.getShort();
      res.getInt();
      res.get();
      res.get();
      res.getShort();
      res.getShort();
      res.getShort();

      res.getInt();
      res.getInt();
      res.getInt();
      res.getInt();
      res.getInt();
      res.getInt();
      int tipsLen = res.getInt();
      if (tipsLen > 0) {
        for (int i = 0; i < tipsLen; i++) {
          int len = res.getShort();
          byte[] tips = new byte[len];
          res.get(tips, res.arrayOffset(), len);
          // TODO
        }
      }
      res.getInt();
      int transparentLen = res.getShort();
      // TODO
      if (transparentLen > 0) {
        // Transparent
      }
      if (type == 3) {
        res.getInt();
        res.getInt();
        res.getInt();
      }
    } else if (msgID == 23414) {
      res.getShort();
      res.getInt();
      res.get();
      res.get();
      res.getShort();
      res.getShort();
      res.getShort();

      res.getInt();
      res.getInt();
      res.getInt();
      res.getInt();
      res.getInt();
      int transparentDataLen = res.getShort();
      List<Fragment> fragmentList = new ArrayList<Fragment>();
      if (transparentDataLen > 0) {
        byte[] frag = new byte[transparentDataLen];
        res.get(frag, res.arrayOffset(), transparentDataLen);
        fragmentList.add(new Fragment(transparentDataLen, frag));
        processFrag(fragmentList);
      }
    }
  }

  private void processFrag(List<Fragment> fragmentList) {
    var changes = new ArrayList<SocketChange>();
    boolean initialRecord = false;

    for (Fragment f : fragmentList) {
      if (f != null) {
        // System.out.println("Msg:" + f.type + ":" + (f.line != null ?
        // f.line.toString() :
        // ""));
        if (f.type == 20032) {
          int size = ((JSONObject) f.line.opt("AAA307")).optInt("AAA16");
          int handicap = ((JSONObject) f.line.opt("AAA307")).optInt("AAA4");
          if (size > 0) {
            boardSize = size;
            onYikeBoardSizeResolved();
            Lizzie.board.reopenForOnline(
                boardSize, boardSize, isKomiChosenForRoom(currentLiveGameInfo()));
            changes.clear();
            initialRecord = true;
            history = new BoardHistoryList(BoardData.empty(size, size)); // TODO boardSize
            JSONObject a309 = ((JSONObject) f.line.opt("AAA309"));
            blackPlayer =
                a309 == null
                    ? ""
                    : ("86".equals(a309.optString("AAA227"))
                        ? a309.optString("AAA225")
                        : a309.optString("AAA224"));
            JSONObject a308 = ((JSONObject) f.line.opt("AAA308"));
            whitePlayer =
                a308 == null
                    ? ""
                    : ("86".equals(a308.optString("AAA227"))
                        ? a308.optString("AAA225")
                        : a308.optString("AAA224"));
            Lizzie.frame.setPlayers(whitePlayer, blackPlayer);
            Lizzie.board.getHistory().getGameInfo().setPlayerBlack(blackPlayer);
            Lizzie.board.getHistory().getGameInfo().setPlayerWhite(whitePlayer);
            history.getGameInfo().setHandicap(handicap > 1 ? handicap : 0);

            if (size == 19) {
              switch (handicap) {
                case 2:
                  history.place(15, 3, Stone.BLACK, false, false);
                  history.place(3, 15, Stone.BLACK, false, false);
                  break;
                case 3:
                  history.place(3, 3, Stone.BLACK);
                  history.place(15, 3, Stone.BLACK);
                  history.place(3, 15, Stone.BLACK);
                  break;
                case 4:
                  history.place(3, 3, Stone.BLACK);
                  history.place(3, 15, Stone.BLACK);
                  history.place(15, 3, Stone.BLACK);
                  history.place(15, 15, Stone.BLACK);
                  break;
                case 5:
                  history.place(3, 3, Stone.BLACK);
                  history.place(3, 15, Stone.BLACK);
                  history.place(15, 3, Stone.BLACK);
                  history.place(15, 15, Stone.BLACK);
                  history.place(9, 9, Stone.BLACK);
                  break;
                case 6:
                  history.place(3, 3, Stone.BLACK);
                  history.place(3, 15, Stone.BLACK);
                  history.place(15, 3, Stone.BLACK);
                  history.place(15, 15, Stone.BLACK);
                  history.place(3, 9, Stone.BLACK);
                  history.place(15, 9, Stone.BLACK);
                  break;
                case 7:
                  history.place(3, 3, Stone.BLACK);
                  history.place(3, 15, Stone.BLACK);
                  history.place(15, 3, Stone.BLACK);
                  history.place(15, 15, Stone.BLACK);
                  history.place(3, 9, Stone.BLACK);
                  history.place(15, 9, Stone.BLACK);
                  history.place(9, 9, Stone.BLACK);
                  break;
                case 8:
                  history.place(3, 3, Stone.BLACK);
                  history.place(3, 15, Stone.BLACK);
                  history.place(15, 3, Stone.BLACK);
                  history.place(15, 15, Stone.BLACK);
                  history.place(9, 3, Stone.BLACK);
                  history.place(9, 15, Stone.BLACK);
                  history.place(3, 9, Stone.BLACK);
                  history.place(15, 9, Stone.BLACK);
                  break;
                case 9:
                  history.place(3, 3, Stone.BLACK);
                  history.place(3, 15, Stone.BLACK);
                  history.place(15, 3, Stone.BLACK);
                  history.place(15, 15, Stone.BLACK);
                  history.place(9, 3, Stone.BLACK);
                  history.place(9, 15, Stone.BLACK);
                  history.place(3, 9, Stone.BLACK);
                  history.place(15, 9, Stone.BLACK);
                  history.place(9, 9, Stone.BLACK);
                  break;
              }
            }
            binaryHandicapMoves = history.getMoveNumber();
            double komi = Lizzie.board.getHistory().getGameInfo().getKomi();
            int a5 = ((JSONObject) f.line.opt("AAA307")).optInt("AAA5");
            int a10 = ((JSONObject) f.line.opt("AAA307")).optInt("AAA10");
            if (handicap == 0 && a5 == 0) {
              komi = 6.5;
            } else if (1 == a10 && 1 == chineseRule) {
              chineseFlag = true;
              komi = ((double) a5 / 100 * 2);
            } else {
              komi = ((double) a5 / 100);
            }
            if (Lizzie.config.readKomi) {
              GameInfo displayed = Lizzie.board.getHistory().getGameInfo();
              resolveLiveKomi(displayed, komi).applyTo(displayed);
              displayed.refreshKomiDisplay();
            }
          } else {
            break;
          }
        } else if (f.type == 4116) {
          long tu = wuid;
          wuid = buid;
          buid = tu;
          String tt = wTime;
          wTime = bTime;
          bTime = tt;
          String t = whitePlayer;
          whitePlayer = blackPlayer;
          blackPlayer = t;
          Lizzie.frame.setPlayers(whitePlayer, blackPlayer);
          Lizzie.board.getHistory().getGameInfo().setPlayerBlack(blackPlayer);
          Lizzie.board.getHistory().getGameInfo().setPlayerWhite(whitePlayer);
        } else if (f.type == 7005) {
          long uid = f.line.optLong("AAA303");
          Stone color = ((f.line.optInt("AAA158") & 3) == 1) ? Stone.WHITE : Stone.BLACK;
          if (uid > 0) {
            if (Stone.BLACK.equals(color)) {
              buid = uid;
            } else {
              wuid = uid;
            }
          }
          int index = f.line.optInt("AAA106");
          int[] coord = asCoord(Stone.BLACK.equals(color) ? index : index - 1024);
          int number = f.line.optInt("AAA102");
          int recordNumber = number == 0 ? 0 : number + binaryHandicapMoves;
          changes.add(SocketChange.binaryMove(recordNumber, coord, color));
        } else if (f.type == 7045) {
          changes.add(SocketChange.binaryMove(0, null, null));
        } else if (f.type == 7198) {
          long uid = f.line.optLong("AAA303");
          int time = f.line.optInt("AAA196");
          int readCount = f.line.optInt("AAA197");
          int readTime = f.line.optInt("AAA198");
          if (uid > 0) {
            if (uid == buid) {
              bTime =
                  String.format(
                      "%d:%02d %d %d", (int) (time / 60), (int) (time % 60), readCount, readTime);
            } else {
              wTime =
                  String.format(
                      "%d:%02d %d %d", (int) (time / 60), (int) (time % 60), readCount, readTime);
            }
          }
          // Lizzie.frame.updateBasicInfo(bTime, wTime);
        } else if (f.type == 8005) {
          int num = f.line.optInt("AAA72");
          String comment = f.line.optString("AAA37");
          if (num > 0 && !Utils.isBlank(comment)) {
            changes.add(SocketChange.atMove(num, record -> record.getData().appendOnlineComment(comment)));
          }
        } else if (f.type == 8185) {
          JSONObject branch = f.line.optJSONObject("AAA79");
          changes.add(SocketChange.annotation(record -> appendOnlineVariation(record, branch)));
        } else if (f.type == 7185 || f.type == 7186) {
          done = true;
          if (schedule != null && !schedule.isCancelled() && !schedule.isDone()) {
            schedule.cancel(false);
          }
          if (client != null && client.isOpen()) {
            client.close();
          }
          String result = result(f.type, f.line);
          changes.add(SocketChange.finish(result));
          Lizzie.board.getHistory().getGameInfo().setResult(result);
        }
      }
    }
    if (!initialRecord && changes.isEmpty()) return;
    syncSocketRecord(initialRecord, false, () -> changes);
  }

  @FunctionalInterface
  private interface SocketChange {
    /** False when this setup cannot represent a numbered main-line update. */
    boolean apply(BoardHistoryList tree);

    static SocketChange binaryMove(int number, int[] point, Stone stone) {
      return new SocketChange() {
        private int move;
        private Stone color;

        @Override public boolean apply(BoardHistoryList tree) {
          // Resolve implicit numbers and pass colors on the feed before replaying the packet
          // on the displayed or undoable setup, whose review may extend beyond the live tip.
          if (color == null) {
            move = number == 0 ? tree.getMoveNumber() + 1 : number;
            color = stone != null ? stone
                : (tree.getLastMoveColor() == Stone.WHITE ? Stone.BLACK : Stone.WHITE);
          }
          return tree.playOnlineMove(move, point, color);
        }
      };
    }

    static SocketChange finish(String result) {
      return new SocketChange() {
        private int serverDepth = -1;

        @Override public boolean apply(BoardHistoryList tree) {
          // The server record receives the packet first. A local line may extend past its tip,
          // and a terminal setup node can have the same move number as the preceding move.
          var root = tree.getStart();
          int depth = root.getDepth();
          if (serverDepth < 0) serverDepth = depth;
          if (depth < serverDepth) return false;
          root.childAtDepth(serverDepth).getData().prependOnlineResult(result);
          return true;
        }
      };
    }

    static SocketChange atMove(int number, Consumer<BoardHistoryList> edit) {
      return annotation(tree -> onlineMoveCursor(tree, number).ifPresent(edit));
    }

    static SocketChange annotation(Consumer<BoardHistoryList> edit) {
      return tree -> {
        edit.accept(tree);
        return true;
      };
    }
  }

  private static boolean applySocketChanges(BoardHistoryList tree, List<SocketChange> changes) {
    tree.setHead(tree.getMainEnd());
    boolean accepted = true;
    for (SocketChange change : changes) accepted &= change.apply(tree);
    return accepted;
  }

  /** The binary and Socket.IO feeds both apply deltas to their last published game. */
  private void syncSocketRecord(boolean initialRecord, boolean socketIo,
      Supplier<List<SocketChange>> packet) {
    BoardHistoryList record = history;
    if (record == null) return;
    Lizzie.board.syncOnlineHistory(record, current -> {
      boolean sameGame = !initialRecord && socketPublishedHistory != null
          && socketPublishedHistory.getGameInfo() == current.getGameInfo();
      if (initialRecord) {
        socketServerRecord = null;
        displayedKomi(current.getGameInfo()).applyTo(current.getGameInfo());
      }
      if (sameGame && (socketServerRecord != null
          || !record.getStart().matchesOnlineRecord(current.getStart()))) {
        if (socketServerRecord == null) socketServerRecord = record.copyOnlineRecord();
        // Comments and variations can change in place between any two packets.
        record.toStart();
        record.rebaseFromLiveHistory(current);
      }
      var changes = packet.get();
      boolean serverAccepted = socketServerRecord == null || applySocketChanges(socketServerRecord, changes);
      boolean displayedAccepted = changes.isEmpty() || applySocketChanges(record, changes);
      if (socketServerRecord != null) {
        if (!serverAccepted && displayedAccepted) {
          // The packet confirms a move playable only on the edited setup. Future packets
          // must start from the record that actually contains it.
          socketServerRecord = null;
        } else if (!record.includesOnlineActions(socketServerRecord)) {
          record.toStart();
          record.getStart().recoverOnlineRecord(socketServerRecord.getStart());
          sameGame = false;
        }
      }
      if (socketIo) {
        record.toStart();
      } else {
        if (!sameGame) current.getGameInfo().setHandicap(record.getGameInfo().getHandicap());
        record.setHead(record.getMainEnd());
      }
      socketPublishedHistory = current;
      return sameGame ? tree -> applySocketChanges(tree, changes) : null;
    });
  }

  static void appendOnlineVariation(BoardHistoryList live, JSONObject branch) {
    if (branch == null) return;
    int moveNumber = branch.optInt("AAA20") - 1;
    JSONArray moves = branch.optJSONArray("AAA106");
    if (moveNumber <= 0 || moves == null || moves.isEmpty()) return;
    BoardHistoryList history = onlineMoveCursor(live, moveNumber).orElse(null);
    if (history == null) return;
    for (int i = 0; i < moves.length(); i++) {
      Stone color = history.getLastMoveColor() == Stone.WHITE ? Stone.BLACK : Stone.WHITE;
      int index = moves.getInt(i);
      int[] coord = asCoord(color == Stone.BLACK ? index : index - 1024);
      if (!history.appendVariationMove(coord[0], coord[1], color, i == 0)) break;
      if (i == 0) history.getData().appendOnlineComment(branch.optString("AAA283"));
    }
  }

  /** Resolve a feed annotation from the packet's main-line cursor without moving it. */
  private static Optional<BoardHistoryList> onlineMoveCursor(BoardHistoryList tree, int number) {
    BoardHistoryNode node = tree.getCurrentHistoryNode();
    // A later setup node can repeat the preceding move number.
    while (node.previous().isPresent() && node.previous().get().getData().moveNumber >= number) {
      node = node.previous().get();
    }
    while (node != null && node.getData().moveNumber < number) {
      node = node.next().orElse(null);
    }
    if (node == null || node.getData().moveNumber != number) return Optional.empty();
    var cursor = tree.shallowCopy();
    cursor.setHead(node);
    return Optional.of(cursor);
  }

  private String decimalToFraction(double e) {
    if (e == 0.0) return "";
    int c = 0;
    int b = 10;
    while (e != Math.floor(e)) {
      e *= b;
      c++;
    }
    b = (int) Math.pow(b, c);
    int nor = (int) e;
    int gcd = gcd(nor, b);

    return String.valueOf(nor / gcd) + "/" + String.valueOf(b / gcd);
  }

  private int gcd(int a, int b) {
    if (a == 0) {
      return b;
    }
    return gcd(b % a, a);
  }

  private String result(long type, JSONObject i) {
    String F = "";
    if (type == 7185) {
      if (i.optDouble("AAA167") > 0) {
        double w = i.optDouble("AAA167") / 100;
        if (1 == i.optInt("AAA166")) {
          int I = (int) w;
          double b = w - I;
          String C = decimalToFraction(b);
          F =
              chineseFlag
                  ? (0 != I ? "黑胜" + I + (Utils.isBlank(C) ? "" : "又" + C) + "子" : "黑胜" + C + "子")
                  : "黑胜" + w + "目";
        } else if (2 == i.optInt("AAA166")) {
          int E = (int) w;
          double d = w - E;
          String D = decimalToFraction(d);
          F =
              chineseFlag
                  ? (0 != E ? "白胜" + E + (Utils.isBlank(D) ? "" : "又" + D) + "子" : "白胜" + D + "子")
                  : "白胜" + w + "目";
        } else {
          F = "和棋";
        }
      } else {
        F = (1 == i.optInt("AAA166") ? "黑中盘胜" : (2 == i.optInt("AAA166") ? "白中盘胜" : "和棋"));
      }
    } else if (type == 7186) {
      F = "";
      if (i.optDouble("AAA167") > 0) {
        String[] w = String.valueOf(i.optDouble("AAA167") / 100).split(".");
        String w1 = w.length >= 2 ? "半" : "";
        F =
            (1 == i.optInt("AAA166")
                ? "黑" + w[0] + "目" + w1 + "胜"
                : (2 == i.optInt("AAA166") ? "白" + w[0] + "目" + w1 + "胜" : "和棋"));
      } else {
        F = (1 == i.optInt("AAA166") ? "黑中盘胜" : (2 == i.optInt("AAA166") ? "白中盘胜" : "和棋"));
      }
    }
    return F;
  }

  private static int[] asCoord(int index) {
    int[] coord = new int[2];
    if (index >= 1024) {
      int i = index - 1024;
      coord[0] = i % 32;
      coord[1] = i / 32;
    }
    return coord;
  }

  private class Fragment {
    public long type;
    public JSONObject line;

    public Fragment(int len, byte[] frag) {
      Proto o = parseProto(frag);
      // System.out.println("type:" + o.type);
      // System.out.println("raw:" + byteArrayToHexString(o.raw));
      this.type = o.type;
      if (o.type == 20032) {
        line = decode52(ByteBuffer.wrap(o.raw));
      } else if (o.type == 4116) {
        line = decode53(ByteBuffer.wrap(o.raw));
      } else if (o.type == 7005) {
        line = decode20(ByteBuffer.wrap(o.raw));
      } else if (o.type == 8005) {
        line = decode7(ByteBuffer.wrap(o.raw));
      } else if (o.type == 7025) {
        // TODO AA23
        o.type = 0;
      } else if (o.type == 8185) {
        line = decode17(ByteBuffer.wrap(o.raw));
      } else if (o.type == 7185) {
        line = decode35(ByteBuffer.wrap(o.raw));
      } else if (o.type == 7198) {
        line = decode42(ByteBuffer.wrap(o.raw));
      }
    }

    private JSONObject decode52(ByteBuffer buf) {
      JSONObject m = new JSONObject();
      while (buf.position() < buf.array().length) {
        long t = uint32(buf);
        t = t >>> 3;
        if (t == 1) {
          m.put("AAA311", uint32(buf));
        } else if (t == 2) {
          m.put("AAA303", uint64(buf));
        } else if (t == 3) {
          m.put("AAA312", uint32(buf));
        } else if (t == 4) {
          m.put("AAA305", uint64(buf));
        } else if (t == 5) {
          m.put("AAA306", uint64(buf));
        } else if (t == 6) {
          int len = (int) uint32(buf);
          byte[] newB = new byte[len];
          buf.get(newB, 0, len);
          m.put("AAA307", decode1(ByteBuffer.wrap(newB)));
        } else if (t == 7) {
          int len = (int) uint32(buf);
          byte[] newB = new byte[len];
          buf.get(newB, 0, len);
          m.put("AAA308", decode48(ByteBuffer.wrap(newB)));
        } else if (t == 8) {
          int len = (int) uint32(buf);
          byte[] newB = new byte[len];
          buf.get(newB, 0, len);
          m.put("AAA309", decode48(ByteBuffer.wrap(newB)));
        } else if (t == 9) {
          m.put("AAA310", uint64(buf));
        } else {
          // TODO
          break;
          // skipType(buf, (int) (t & 7));
        }
      }
      return m;
    }

    private JSONObject decode1(ByteBuffer buf) {
      JSONObject m = new JSONObject();
      while (buf.position() < buf.array().length) {
        long tl = uint32(buf);
        int t = (int) (tl >>> 3);
        switch (t) {
          case 1:
            m.put("AAA1", uint64(buf));
            break;
          case 2:
            m.put("AAA2", uint64(buf));
            break;
          case 3:
            m.put("AAA3", uint32(buf));
            break;
          case 4:
            m.put("AAA4", uint32(buf));
            break;
          case 5:
            m.put("AAA5", uint32(buf));
            break;
          case 6:
            m.put("AAA6", uint32(buf));
            break;
          case 7:
            m.put("AAA7", uint32(buf));
            break;
          case 8:
            m.put("AAA8", uint32(buf));
            break;
          case 9:
            m.put("AAA9", uint32(buf));
            break;
          case 10:
            m.put("AAA10", uint32(buf));
            break;
          case 11:
            m.put("AAA11", uint32(buf));
            break;
          case 12:
            m.put("AAA12", uint32(buf));
            break;
          case 13:
            m.put("AAA13", uint32(buf));
            break;
          case 14:
            m.put("AAA14", uint32(buf));
            break;
          case 15:
            m.put("AAA15", uint32(buf));
            break;
          case 16:
            m.put("AAA16", uint32(buf));
            break;
          case 17:
            m.put("AAA17", uint32(buf));
            break;
          default:
            // skipType(buf, (int) (t & 7));
            break;
        }
      }
      return m;
    }

    private JSONObject decode48(ByteBuffer buf) {
      JSONObject m = new JSONObject();
      while (buf.position() < buf.array().length) {
        long tl = uint32(buf);
        int t = (int) (tl >>> 3);
        switch (t) {
          case 1:
            m.put("AAA224", readString(buf));
            break;
          case 2:
            m.put("AAA225", readString(buf));
            break;
          case 3:
            m.put("AAA226", uint32(buf));
            break;
          case 4:
            m.put("AAA227", uint32(buf));
            break;
          case 5:
            m.put("AAA228", uint32(buf));
            break;
          case 6:
            m.put("AAA234", uint32(buf));
            break;
          case 7:
            m.put("AAA248", uint32(buf));
            break;
          case 8:
            m.put("AAA249", uint32(buf));
            break;
          case 9:
            m.put("AAA250", uint64(buf));
            break;
          case 10:
            m.put("AAA251", readString(buf));
            break;
          default:
            // skipType(buf, (int) (t & 7));
            break;
        }
      }
      return m;
    }

    private JSONObject decode20(ByteBuffer buf) {
      JSONObject m = new JSONObject();
      while (buf.position() < buf.array().length) {
        long tl = uint32(buf);
        int t = (int) (tl >>> 3);
        switch (t) {
          case 1:
            m.put("AAA311", uint32(buf));
            break;
          case 2:
            m.put("AAA303", uint64(buf));
            break;
          case 3:
            m.put("AAA312", uint32(buf));
            break;
          case 4:
            m.put("AAA106", uint32(buf));
            break;
          case 5:
            m.put("AAA168", uint32(buf));
            break;
          case 6:
            m.put("AAA158", uint32(buf));
            break;
          case 7:
            m.put("AAA109", uint32(buf));
            break;
          case 8:
            m.put("AAA102", uint32(buf));
            break;
          default:
            // r.skipType(t&7)
            // break;
            return m;
        }
      }
      return m;
    }

    private JSONObject decode35(ByteBuffer buf) {
      JSONObject m = new JSONObject();
      while (buf.position() < buf.array().length) {
        long tl = uint32(buf);
        int t = (int) (tl >>> 3);
        switch (t) {
          case 1:
            m.put("AAA311", uint32(buf));
            break;
          case 2:
            m.put("AAA303", uint64(buf));
            break;
          case 3:
            m.put("AAA312", uint32(buf));
            break;
          case 4:
            m.put("AAA166", uint32(buf));
            break;
          case 5:
            m.put("AAA167", (int) uint32(buf));
            break;
          case 6:
            m.put("AAA168", uint32(buf));
            break;
          default:
            // r.skipType(t&7)
            // break;
            return m;
        }
      }
      return m;
    }

    private JSONObject decode53(ByteBuffer buf) {
      JSONObject m = new JSONObject();
      while (buf.position() < buf.array().length) {
        long tl = uint32(buf);
        int t = (int) (tl >>> 3);
        switch (t) {
          case 1:
            m.put("AAA311", uint32(buf));
            break;
          case 2:
            m.put("AAA312", uint32(buf));
            break;
          default:
            // r.skipType(t&7)
            // break;
            return m;
        }
      }
      return m;
    }

    private JSONObject decode7(ByteBuffer buf) {
      JSONObject m = new JSONObject();
      while (buf.position() < buf.array().length) {
        long tl = uint32(buf);
        int t = (int) (tl >>> 3);
        switch (t) {
          case 1:
            m.put("AAA311", uint32(buf));
            break;
          case 2:
            m.put("AAA303", uint64(buf));
            break;
          case 3:
            m.put("AAA312", uint32(buf));
            break;
          case 4:
            m.put("AAA72", uint32(buf));
            break;
          case 5:
            m.put("AAA37", readString(buf));
            break;
          case 6:
            m.put("AAA38", uint32(buf));
            break;
          default:
            // r.skipType(t&7)
            // break;
            return m;
        }
      }
      return m;
    }

    private JSONObject decode17(ByteBuffer buf) {
      JSONObject m = new JSONObject();
      while (buf.position() < buf.array().length) {
        long tl = uint32(buf);
        int t = (int) (tl >>> 3);
        switch (t) {
          case 1:
            m.put("AAA311", uint32(buf));
            break;
          case 2:
            m.put("AAA303", uint64(buf));
            break;
          case 3:
            m.put("AAA312", uint32(buf));
            break;
          case 4:
            m.put("AAA77", uint32(buf));
            break;
          case 5:
            m.put("AAA78", uint32(buf));
            break;
          case 6:
            int len = (int) uint32(buf);
            byte[] newB = new byte[len];
            buf.get(newB, 0, len);
            m.put("AAA79", decode2(ByteBuffer.wrap(newB)));
            break;
          case 7:
            // TODO AAA80
            break;
          default:
            // r.skipType(t&7)
            // break;
            return m;
        }
      }
      return m;
    }

    private JSONObject decode2(ByteBuffer buf) {
      JSONObject m = new JSONObject();
      while (buf.position() < buf.array().length) {
        long tl = uint32(buf);
        int t = (int) (tl >>> 3);
        switch (t) {
          case 1:
            if (m.optJSONArray("AAA106") == null) {
              m.put("AAA106", new JSONArray("[]"));
            }
            m.getJSONArray("AAA106").put(uint32(buf));
            break;
          case 2:
            m.put("AAA19", uint32(buf));
            break;
          case 3:
            m.put("AAA20", uint32(buf));
            break;
          case 4:
            m.put("AAA283", readString(buf));
            break;
          case 5:
            if (m.optJSONArray("AAA37") == null) {
              m.put("AAA37", new JSONArray("[]"));
            }
            m.getJSONArray("AAA37").put(readString(buf));
            break;
          default:
            // r.skipType(t&7)
            // break;
            return m;
        }
      }
      return m;
    }

    public JSONObject decode42(ByteBuffer buf) {
      JSONObject m = new JSONObject();
      while (buf.position() < buf.array().length) {
        long tl = uint32(buf);
        int t = (int) (tl >>> 3);
        switch (t) {
          case 1:
            m.put("AAA311", uint32(buf));
            break;
          case 2:
            m.put("AAA303", uint64(buf));
            break;
          case 3:
            m.put("AAA312", uint32(buf));
            break;
          case 4:
            m.put("AAA196", uint32(buf));
            break;
          case 5:
            m.put("AAA197", uint32(buf));
            break;
          case 6:
            m.put("AAA198", uint32(buf));
            break;
          default:
            // r.skipType(t&7)
            // break;
            return m;
        }
      }
      return m;
    }

    private long uint32(ByteBuffer buf) {
      long i = 0;
      long b = buf.get() & 0xFF;
      i = (127 & b) >>> 0;
      if (b < 128) return i;
      b = buf.get() & 0xFF;
      i = (i | (127 & b) << 7) >>> 0;
      if (b < 128) return i;
      b = buf.get() & 0xFF;
      i = (i | (127 & b) << 14) >>> 0;
      if (b < 128) return i;
      b = buf.get() & 0xFF;
      i = (i | (127 & b) << 21) >>> 0;
      if (b < 128) return i;
      b = buf.get() & 0xFF;
      i = (i | (15 & b) << 28) >>> 0;
      if (b < 128) return i;
      b = buf.get() & 0xFF;
      // TODO
      return i;
    }

    private long uint64(ByteBuffer buf) {
      Uint64 e = u(buf);
      if (e != null && ((e.hi >>> 31) != 0)) {
        long t = 1 + ~e.lo >>> 0;
        long o = ~e.hi >>> 0;
        if (t == 0) {
          o = o + 1 >>> 0;
          return -(t + 4294967296L * o);
        }
        return t;
      }
      return e.lo + 4294967296L * e.hi;
    }

    private Uint64 u(ByteBuffer buf) {
      int t = 0;
      Uint64 e = new Uint64();
      long b = 0;
      if (!(buf.array().length - buf.position() > 4)) {
        for (; t < 3; ++t) {
          if (buf.position() >= buf.array().length) return e;
          b = buf.get() & 0xFF;
          e.lo = (e.lo | (127 & b) << 7 * t) >>> 0;
          if (b < 128) return e;
        }
        b = buf.get() & 0xFF;
        e.lo = (e.lo | (127 & b) << 7 * t) >>> 0;
        return e;
      }
      for (; t < 4; ++t) {
        b = buf.get() & 0xFF;
        e.lo = (e.lo | (127 & b) << 7 * t) >>> 0;
        if (b < 128) return e;
      }
      b = buf.get() & 0xFF;
      e.lo = (e.lo | (127 & b) << 28) >>> 0;
      e.hi = (e.hi | (127 & b) >> 4) >>> 0;
      if (b < 128) return e;
      t = 0;
      if (buf.array().length - buf.position() > 4) {
        for (; t < 5; ++t) {
          b = buf.get() & 0xFF;
          e.hi = (e.hi | (127 & b) << 7 * t + 3) >>> 0;
          if (b < 128) return e;
        }
      } else
        for (; t < 5; ++t) {
          if (buf.position() >= buf.array().length) break;
          b = buf.get() & 0xFF;
          e.hi = (e.hi | (127 & b) << 7 * t + 3) >>> 0;
          if (b < 128) return e;
        }
      // TODO Error
      return e;
    }

    private class Uint64 {
      public long lo = 0;
      public long hi = 0;
    }

    private byte[] bytes(ByteBuffer buf) {
      long e = uint32(buf);
      long t = buf.position();
      long o = t + e;
      if (o > buf.array().length) return null;
      byte[] b = new byte[(int) e];
      for (int i = 0; i < e; i++) {
        b[i] = buf.get();
      }
      return b;
    }

    @SuppressWarnings("unchecked")
    private String readString(ByteBuffer buf) {
      byte[] e = bytes(buf);
      if (e == null || e.length <= 0) return "";
      List<Long> s = new ArrayList();
      StringBuilder i = new StringBuilder();
      int t = 0;
      int o = e.length;
      long r;
      for (; t < o; ) {
        r = e[t++] & 0xFF;
        if (r < 128) {
          s.add(r);
        } else if (r > 191 && r < 224) {
          s.add((31 & r) << 6 | 63 & (e[t++] & 0xFF));
        } else if (r > 239 && r < 365) {
          r =
              ((7 & r) << 18
                      | (63 & (e[t++] & 0xFF)) << 12
                      | (63 & (e[t++] & 0xFF)) << 6
                      | 63 & (e[t++] & 0xFF))
                  - 65536;
          s.add(55296 + (r >> 10));
          s.add(56320 + (1023 & r));
        } else {
          s.add((15 & r) << 12 | (63 & (e[t++] & 0xFF)) << 6 | 63 & (e[t++] & 0xFF));
          // n > 8191;
          for (long l : s) {
            String str = fromCharCode((int) l);
            i.append(str);
          }
          s = new ArrayList();
        }
      }

      if (i.length() == 0 || s.size() > 0) {
        for (long l : s) {
          String str = fromCharCode((int) l);
          i.append(str);
        }
      }

      return i.toString();
    }

    private Proto parseProto(byte[] e) {
      int o = e.length;
      if (o <= 2) return null;
      int r = 0;
      long i = (long) (256 * (e[r] & 0xFF)) + (long) (e[r + 1] & 0xFF);
      r += 2;
      o -= 2;
      long s = 0;
      if (32768 == i) {
        if (o <= 4) return null;
        s =
            (long) (256 * (e[r] & 0xFF) * 256 * 256)
                + (long) (256 * (e[r + 1] & 0xFF) * 256)
                + (long) (256 * (e[r + 2] & 0xFF))
                + (long) ((e[r + 3] & 0xFF));
        r += 4;
        o -= 4;
      } else {
        s = i;
      }
      if (s < 7 || Integer.compareUnsigned((int) s, 0x80000000) >= 0) return null;
      if (o < s) return null;
      long n = (long) (256 * (e[r] & 0xFF)) + (long) (e[r + 1] & 0xFF);
      o -= 2;
      r += 2; // TODO
      o -= 1;
      byte[] a = new byte[e.length - 4 - r - 1];
      for (int p = ++r; p < e.length - 4; p++) a[p - r] = e[p];
      return new Proto(n, a);
    }
  }

  private class Proto {
    public long type;
    public byte[] raw;

    public Proto(long type, byte[] raw) {
      this.type = type;
      this.raw = raw;
      ByteBuffer.wrap(raw);
    }
  }

  public static String byteArrayToHexString(byte[] a) {
    if (a == null) return "null";
    int iMax = a.length - 1;
    if (iMax == -1) return "[]";

    StringBuilder b = new StringBuilder();
    b.append('[');
    for (int i = 0; ; i++) {
      b.append(String.format((a[i] & 0xFF) < 16 ? "0x0%X" : "0x%X", a[i]));
      if (i == iMax) return b.append(']').toString();
      b.append(", ");
    }
  }

  public static byte[] hexStringToByteArray(String s) {
    int len = s.length();
    byte[] data = new byte[len / 2];
    for (int i = 0; i < len; i += 2) {
      data[i / 2] =
          (byte) ((Character.digit(s.charAt(i), 16) << 4) + Character.digit(s.charAt(i + 1), 16));
    }
    return data;
  }

  public static String fromCharCode(int... codePoints) {
    return new String(codePoints, 0, codePoints.length);
  }

  public Map<String, List<String>> splitQuery(URI uri) {
    if (uri.getQuery() == null) {
      return Collections.emptyMap();
    }
    return Arrays.stream(uri.getQuery().split("&"))
        .map(this::splitQueryParameter)
        .collect(
            Collectors.groupingBy(
                SimpleImmutableEntry::getKey,
                LinkedHashMap::new,
                Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
  }

  public SimpleImmutableEntry<String, String> splitQueryParameter(String it) {
    final int idx = it.indexOf("=");
    final String key = idx > 0 ? it.substring(0, idx) : it;
    final String value = idx > 0 && it.length() > idx + 1 ? it.substring(idx + 1) : null;
    return new SimpleImmutableEntry<>(key, value);
  }

  /** SGF RE[?] means the result is still unknown, even after the server reports game over. */
  private static String confirmedResult(String... values) {
    for (String value : values) {
      if (!Utils.isBlank(value) && !"?".equals(value.trim())) return value;
    }
    return "";
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      if (!Utils.isBlank(value)) return value;
    }
    return "";
  }

  private void req2(boolean clear, BooleanSupplier stillFollowed) throws URISyntaxException {
    yikeDebugLog("req2 start, clear=" + clear);
    if (clear) Lizzie.board.clearForOnline();
    seqs = 0;
    URI uri = new URI(new String(c1));
    yikeDebugLog("req2 uri=" + uri);
    Socket socket = IO.socket(uri);
    socket.on(
            Socket.EVENT_CONNECT,
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                yikeDebugLog("Socket.IO connected");
                onSocketData(socket, stillFollowed, () -> login());
              }
            })
        .on(
            "message",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:message");
              }
            })
        .on(
            Socket.EVENT_DISCONNECT,
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:disconnect");
              }
            })
        .on(
            "error",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:error");
              }
            })
        .on(
            "ping",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:ping");
              }
            })
        .on(
            "pong",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:pong");
              }
            })
        .on(
            Socket.EVENT_CONNECT_ERROR,
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                yikeDebugLog(
                    "Socket.IO connect error: "
                        + (args == null || args.length == 0 ? "?" : String.valueOf(args[0])));
              }
            })
        .on(
            "connect_timeout",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                yikeDebugLog("Socket.IO connect timeout");
              }
            })
        .on(
            "connecting",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:EVENT_CONNECTING");
              }
            })
        .on(
            "reconnect",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:EVENT_RECONNECT");
              }
            })
        .on(
            "reconnect_attempt",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:EVENT_RECONNECT_ATTEMPT");
              }
            })
        .on(
            "reconnect_failed",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:EVENT_RECONNECT_FAILED");
              }
            })
        .on(
            "reconnect_error",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:EVENT_RECONNECT_ERROR");
              }
            })
        .on(
            "reconnecting",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:EVENT_RECONNECTING");
              }
            })
        .on(
            "heartbeat",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:heartbeat:" + strJson(args));
              }
            })
        .on(
            "userinfo",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:userinfo:" + strJson(args));
                // System.out.println(
                // "io:userinfo:userid:"
                // + (args == null || args.length < 1
                // ? ""
                // : ((JSONObject) args[0]).opt("user_id").toString()));
                onSocketData(
                    socket,
                    stillFollowed,
                    () -> {
                      userId =
                          (args == null || args.length < 1
                              ? userId
                              : ((JSONObject) args[0]).optLong("user_id"));
                      entry();
                    });
              }
            })
        .on(
            "init",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                yikeDebugLog(
                    "Socket.IO init event received, args=" + (args == null ? "null" : args.length));
                onSocketData(
                    socket,
                    stillFollowed,
                    () -> initData(args == null || args.length < 1 ? null : ((JSONObject) args[0])));
              }
            })
        .on(
            "move",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:move:" + strJson(args));
                onSocketData(
                    socket,
                    stillFollowed,
                    () -> {
                      move(args == null || args.length < 1 ? null : (JSONObject) args[0]);
                      if (shouldMoveForward) {
                        shouldMoveForward = false;
                        Lizzie.frame.lastMove();
                      }
                    });
              }
            })
        .on(
            "update_game",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:update_game:" + strJson(args));
                onSocketData(
                    socket,
                    stillFollowed,
                    () -> updateGame(args == null || args.length < 1 ? null : (JSONObject) args[0]));
              }
            })
        .on(
            "move_delete",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:move_delete:" + strJson(args));
                onSocketData(socket, stillFollowed, () -> moveDelete());
              }
            })
        .on(
            "comments",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:comments:" + strJson(args));
                JSONObject comment = args == null || args.length < 1 ? null : (JSONObject) args[0];
                onSocketData(socket, stillFollowed, () -> procComments(comment));
              }
            })
        .on(
            "notice",
            new Emitter.Listener() {
              @Override
              public void call(Object... args) {
                // System.out.println("io:notice:" + strJson(args));
              }
            });
    // The user may have left the room while its socket was made. Then it is not opened.
    onSocketData(
        socket,
        stillFollowed,
        () -> {
          if (sio != null) sio.close();
          sio = socket;
          socket.connect();
        });
  }

  private void login() {
    JSONObject data = new JSONObject();
    data.put("hall", "1");
    data.put("room", roomId);
    data.put("token", -1);
    data.put("user_id", userId);
    data.put("platform", 3);
    sendData(
        "login",
        data,
        new Ack() {
          @Override
          public void call(Object... args) {
            // entry();
          }
        });
  }

  private void entry() {
    JSONObject data = new JSONObject();
    data.put("hall", "1");
    data.put("room", roomId);
    data.put("platform", 3);
    data.put("user_id", userId);
    sendData(
        "entry_room",
        data,
        new Ack() {
          @Override
          public void call(Object... args) {
            channel();
          }
        });
  }

  private void initData(JSONObject data) {
    yikeDebugLog("initData called, data=" + (data == null ? "null" : "present"));
    if (data == null) return;
    JSONObject info = data.optJSONObject("game_info");
    int size = info.optInt("boardSize", 19);
    boardSize = size;
    onYikeBoardSizeResolved();
    GameInfo preSyncGameInfo = currentLiveGameInfo();
    Lizzie.board.reopenForOnline(boardSize, boardSize, isKomiChosenForRoom(preSyncGameInfo));
    blackPlayer = info.optString("blackName");
    whitePlayer = info.optString("whiteName");
    String result = confirmedResult(info.optString("resultDesc"));
    boolean finished = info.optInt("status") == 3 && !result.isEmpty();
    String sgf = info.optString("sgf");
    if (shouldSyncYikeMainlineOnly()) {
      sgf = YikeSgfMainline.withoutVariations(sgf);
    }
    var parsed = SGFParser.parseOnlineSgf(sgf, true,
        info.optDoubleObject("komi", null), info.optIntegerObject("handicap", null));
    history = parsed == null ? null : parsed.history();
    if (parsed != null) {
      if (finished) history.getMainEnd().getData().prependOnlineResult(result);
      boolean readKomi = Lizzie.config.readKomi;
      Lizzie.board.syncOnlineHistory(parsed.history(), current -> {
        GameInfo feed = parsed.history().getGameInfo();
        GameInfo displayed = current.getGameInfo();
        LiveKomi komi = readKomi
            ? resolveLiveKomi(preSyncGameInfo, info.optDouble("komi", feed.getKomi()))
            : displayedKomi(displayed);
        prepareMergedRecord(parsed, current, komi);
        if (finished) current.getGameInfo().setResultNoUI(result);
        socketServerRecord = null;
        branchIds.clear();
        socketPublishedHistory = current;
        return null;
      });
      if (readKomi) Lizzie.board.getHistory().getGameInfo().refreshKomiDisplay();
      sendYikeContextToReadBoard();
      if (finished) Lizzie.frame.setResult(result);
    }
    if (history == null) {
      //      error(true);
      sio.close();
      if (!result.isEmpty() && (type == 1 || type == 5)) {
        try {
          refresh("(?s).*?(\\\"Content\\\":\\\")(.+)(\\\",\\\")(?s).*", 2, false, false);
        } catch (IOException e) {
          e.printStackTrace();
          showNetworkProxyConfigWarning(e);
        }
      }
    }
    Lizzie.frame.setPlayers(whitePlayer, blackPlayer);
    Lizzie.board.getHistory().getGameInfo().setPlayerBlack(blackPlayer);
    Lizzie.board.getHistory().getGameInfo().setPlayerWhite(whitePlayer);
    Lizzie.frame.renderVarTree(0, 0, false, true);
    scheduleYikeCurveCompletionIfNeeded();
  }

  private void channel() {
    JSONObject data = new JSONObject();
    data.put("hall", "1");
    data.put("room", roomId);
    data.put("platform", 3);
    data.put("channel", "chat_1_" + roomId); // channel);
    sendData(
        "channel/add",
        data,
        new Ack() {
          @Override
          public void call(Object... args) {
            listen();
          }
        });
  }

  private void listen() {
    JSONObject data = new JSONObject();
    data.put("hall", "1");
    data.put("room", roomId);
    data.put("platform", 3);
    sendData(
        "comment/listen",
        data,
        new Ack() {
          @Override
          public void call(Object... args) {
            // System.out.println(
            // "listen callback:"
            // + (args == null || args.length <= 0 ? "null" :
            // args[0].toString()));
            listenBack(args == null || args.length <= 0 ? null : (JSONArray) args[0]);
          }
        });
  }

  private void listenBack(JSONArray data) {
    if (data == null) return;
    syncSocketDelta(() -> {
      var changes = new ArrayList<SocketChange>();
      for (Object o : data) collectCommentChange(changes, (JSONObject) o, true);
      return changes;
    });
  }

  private void syncSocketDelta(Supplier<List<SocketChange>> packet) {
    if (history == null) return;
    syncSocketRecord(false, true, packet);
    sendYikeContextToReadBoard();
    scheduleYikeCurveCompletionIfNeeded();
  }

  public void handleYikeGeometryProbe(String payload) {
    if (Utils.isBlank(payload)) {
      return;
    }
    try {
      JSONObject envelope = new JSONObject(payload);
      String tag = envelope.optString("tag");
      String href = envelope.optString("href", "");
      String sourceUrl = Utils.isBlank(href) ? currentYikeSourceUrl() : href;
      if ("clear".equals(tag)) {
        SwingUtilities.invokeLater(() -> clearYikeGeometry(envelope, sourceUrl));
        return;
      }
      if ("gridProbe".equals(tag)) {
        yikeDebugLog(
            "gridProbe node="
                + envelope.optString("node")
                + " reason="
                + envelope.optString("candidateReason")
                + " scope="
                + envelope.optString("scope")
                + " rect="
                + envelope.optJSONObject("rect")
                + " bounds="
                + envelope.optJSONObject("bounds")
                + " line="
                + envelope.optJSONObject("line")
                + " structured="
                + envelope.optJSONObject("structured")
                + " svgLines="
                + envelope.optJSONObject("svgLines")
                + " canvasPixels="
                + envelope.optJSONObject("canvasPixels")
                + " wgoInstance="
                + envelope.optJSONObject("wgoInstance")
                + " stones="
                + envelope.optJSONObject("stones")
                + " smallCount="
                + envelope.optInt("smallCount", -1)
                + " sampleNodes="
                + envelope.optJSONArray("sampleNodes")
                + " domDump="
                + envelope.optJSONArray("domDump")
                + " allCanvasSvg="
                + envelope.optJSONArray("allCanvasSvg")
                + " iframes="
                + envelope.optJSONArray("iframes")
                + " centerStack="
                + envelope.optJSONArray("centerStack"));
        return;
      }
      if (!"probe".equals(tag)) {
        return;
      }
      JSONArray candidates = envelope.optJSONArray("candidates");
      JSONObject viewport = envelope.optJSONObject("viewport");
      int viewportWidth = viewport == null ? 0 : (int) Math.round(viewport.optDouble("width", 0d));
      int viewportHeight =
          viewport == null ? 0 : (int) Math.round(viewport.optDouble("height", 0d));
      YikeGeometrySnapshot geometry = pickBestYikeGeometry(candidates, sourceUrl);
      if (geometry == null) {
        return;
      }
      if (!isAcceptableYikeGeometry(geometry, viewportWidth, viewportHeight)) {
        yikeDebugLog(
            "rejectYikeGeometry node="
                + geometry.node
                + " reason="
                + geometry.reason
                + " rect="
                + geometry.left
                + ","
                + geometry.top
                + ","
                + geometry.width
                + "x"
                + geometry.height
                + " score="
                + geometry.score
                + " viewport="
                + viewportWidth
                + "x"
                + viewportHeight);
        return;
      }
      geometry = attachExplicitYikeGrid(geometry, envelope.optJSONObject("grid"));
      YikeGeometrySnapshot ready = normalizeYikeGeometry(geometry);
      SwingUtilities.invokeLater(
          () -> markYikeGeometryReady(resolveYikeGeometrySessionKey(href), ready));
    } catch (JSONException e) {
      yikeDebugLog("handleYikeGeometryProbe JSON error: " + e);
    }
  }

  private void clearYikeGeometry(JSONObject envelope, String sourceUrl) {
    boolean invalidate = shouldApplyYikeClearEnvelope(sourceUrl, currentYikeSourceUrl());
    if (invalidate) {
      invalidateYikePlacementGeometry();
    }
    yikeDebugLog(
        "clearYikeGeometry reason="
            + envelope.optString("reason")
            + " href="
            + sourceUrl
            + " browserHref="
            + currentBrowserYikeUrl()
            + " syncHref="
            + currentYikeSourceUrl()
            + " sessionKey="
            + resolveYikeGeometrySessionKey(envelope.optString("href", ""))
            + " invalidate="
            + invalidate);
  }

  private String resolveYikeGeometrySessionKey(String href) {
    String sessionKey = yikeSessionKey(href);
    if (!Utils.isBlank(sessionKey)) {
      return sessionKey;
    }
    return currentYikeSessionKey();
  }

  static String describeBestYikeGeometry(JSONArray candidates) {
    YikeGeometrySnapshot geometry = pickBestYikeGeometry(candidates);
    if (geometry == null) {
      return null;
    }
    return geometry.node + "|" + geometry.reason;
  }

  static String describeAcceptedYikeGeometry(
      JSONArray candidates, int viewportWidth, int viewportHeight) {
    return describeAcceptedYikeGeometry(candidates, viewportWidth, viewportHeight, "");
  }

  static String describeAcceptedYikeGeometry(
      JSONArray candidates, int viewportWidth, int viewportHeight, String href) {
    YikeGeometrySnapshot geometry = pickBestYikeGeometry(candidates, href);
    if (!isAcceptableYikeGeometry(geometry, viewportWidth, viewportHeight)) {
      return null;
    }
    return geometry.node + "|" + geometry.reason;
  }

  static String describeAcceptedYikeGeometryCommand(
      JSONArray candidates, JSONObject grid, int viewportWidth, int viewportHeight, int boardSize) {
    YikeGeometrySnapshot geometry = pickBestYikeGeometry(candidates, "");
    if (!isAcceptableYikeGeometry(geometry, viewportWidth, viewportHeight)) {
      return null;
    }
    geometry = attachExplicitYikeGrid(geometry, grid);
    geometry =
        geometry == null || hasExplicitGrid(geometry)
            ? geometry
            : normalizeYikeBoardRectSnapshot(geometry);
    return buildYikeGeometryCommand(geometry, boardSize);
  }

  private static YikeGeometrySnapshot normalizeYikeBoardRectSnapshot(
      YikeGeometrySnapshot geometry) {
    if (geometry == null) {
      return null;
    }
    Rectangle normalized =
        normalizeYikeBoardRect(geometry.left, geometry.top, geometry.width, geometry.height);
    if (normalized.x == geometry.left
        && normalized.y == geometry.top
        && normalized.width == geometry.width
        && normalized.height == geometry.height) {
      return geometry;
    }
    return new YikeGeometrySnapshot(
        normalized.x,
        normalized.y,
        normalized.width,
        normalized.height,
        geometry.firstX,
        geometry.firstY,
        geometry.cellX,
        geometry.cellY,
        geometry.score,
        geometry.node,
        geometry.reason);
  }

  private static YikeGeometrySnapshot pickBestYikeGeometry(JSONArray candidates) {
    return pickBestYikeGeometry(candidates, "");
  }

  private static YikeGeometrySnapshot pickBestYikeGeometry(JSONArray candidates, String href) {
    if (candidates == null || candidates.length() <= 0) {
      return null;
    }
    YikeGeometrySnapshot best = null;
    StringBuilder topCandidatesLog = new StringBuilder();
    for (int i = 0; i < candidates.length(); i++) {
      JSONObject candidate = candidates.optJSONObject(i);
      if (candidate == null) {
        continue;
      }
      JSONObject rect = candidate.optJSONObject("rect");
      if (rect == null) {
        continue;
      }
      int left = (int) Math.round(rect.optDouble("left", 0d));
      int top = (int) Math.round(rect.optDouble("top", 0d));
      int width = (int) Math.round(rect.optDouble("width", 0d));
      int height = (int) Math.round(rect.optDouble("height", 0d));
      if (width < 40 || height < 40) {
        continue;
      }
      if (!isYikeRouteCompatibleCandidate(candidate, href)) {
        continue;
      }
      String node = candidate.optString("node", "");
      String reason = candidate.optString("reason", "");
      String scope = candidate.optString("scope", "");
      int score = scoreYikeGeometryCandidate(candidate, width, height);
      YikeGeometrySnapshot current =
          new YikeGeometrySnapshot(
              left, top, width, height, null, null, null, null, score, node, reason);
      if (i < 8) {
        if (topCandidatesLog.length() > 0) {
          topCandidatesLog.append(" | ");
        }
        topCandidatesLog
            .append("#")
            .append(i + 1)
            .append(" score=")
            .append(score)
            .append(" rect=")
            .append(left)
            .append(",")
            .append(top)
            .append(",")
            .append(width)
            .append("x")
            .append(height)
            .append(" node=")
            .append(node)
            .append(" reason=")
            .append(reason);
        if (!scope.isEmpty()) {
          topCandidatesLog.append(" scope=").append(scope);
        }
      }
      if (best == null || current.score > best.score) {
        best = current;
      } else if (current.score == best.score && width * height > best.width * best.height) {
        best = current;
      }
    }
    if (topCandidatesLog.length() > 0) {
      yikeDebugLog("pickBestYikeGeometry candidates " + topCandidatesLog);
    }
    if (best != null) {
      yikeDebugLog(
          "pickBestYikeGeometry chose node="
              + best.node
              + " reason="
              + best.reason
              + " rect="
              + best.left
              + ","
              + best.top
              + ","
              + best.width
              + "x"
              + best.height
              + " score="
              + best.score);
    }
    return best;
  }

  private static boolean isYikeRouteCompatibleCandidate(JSONObject candidate, String href) {
    if (candidate == null || Utils.isBlank(href)) {
      return true;
    }
    String routeKind = yikeRouteKind(href);
    if (Utils.isBlank(routeKind)) {
      return true;
    }
    String text =
        (candidate.optString("scope", "") + " " + candidate.optString("node", ""))
            .toLowerCase(Locale.ROOT);
    if ("live-list".equals(routeKind)) {
      return false;
    }
    if ("game-lobby".equals(routeKind)) {
      return false;
    }
    if ("live-room".equals(routeKind)
        && (text.contains("#board_width") || text.contains("board_detail_new"))) {
      return false;
    }
    return !"unite-board".equals(routeKind)
        || (!text.contains("board_content")
            && !text.contains("room_list_box")
            && !text.contains(".live"));
  }

  static boolean shouldPromotePendingSession(
      YikeSessionState activeSession, YikeSessionState pendingSession) {
    return pendingSession != null
        && pendingSession.hasSessionKey()
        && pendingSession.syncReady
        && pendingSession.geometryReady
        && (activeSession == null || !pendingSession.matches(activeSession.sessionKey));
  }

  static boolean shouldInvalidateYikePlacementGeometry(String href) {
    String routeKind = yikeRouteKind(href);
    return !"live-room".equals(routeKind) && !"unite-board".equals(routeKind);
  }

  static boolean isBoardYikeRouteKind(String routeKind) {
    return "live-room".equals(routeKind) || "unite-board".equals(routeKind);
  }

  static boolean isWaitingYikeRouteKind(String routeKind) {
    return "live-list".equals(routeKind) || "game-lobby".equals(routeKind);
  }

  static boolean shouldApplyYikeClearEnvelope(
      String clearHref, String browserHref, String syncHref, long elapsedSinceSyncStartMs) {
    if (!shouldInvalidateYikePlacementGeometry(clearHref)) {
      return false;
    }
    String browserKind = yikeRouteKind(browserHref);
    if (isBoardYikeRouteKind(browserKind)) {
      return false;
    }
    String clearKind = yikeRouteKind(clearHref);
    String syncKind = yikeRouteKind(syncHref);
    if (isWaitingYikeRouteKind(clearKind)
        && isBoardYikeRouteKind(syncKind)
        && elapsedSinceSyncStartMs >= 0
        && elapsedSinceSyncStartMs < 5000) {
      return false;
    }
    return true;
  }

  static boolean isGeometryForCurrentSession(String currentSessionKey, String geometrySessionKey) {
    return !Utils.isBlank(currentSessionKey) && currentSessionKey.equals(geometrySessionKey);
  }

  static String yikeSessionKey(String href) {
    if (Utils.isBlank(href)) {
      return "";
    }
    String routeKind = yikeRouteKind(href);
    if (!"live-room".equals(routeKind) && !"unite-board".equals(routeKind)) {
      return "";
    }
    Optional<YikeUrlInfo> parsed = YikeUrlParser.parse(href);
    if (!parsed.isPresent()) {
      return "";
    }
    YikeUrlInfo info = parsed.get();
    long parsedRoomId = info.getRoomId();
    if (parsedRoomId > 0) {
      return routeKind + ":" + parsedRoomId;
    }
    if (!Utils.isBlank(info.getId())) {
      return routeKind + ":" + info.getId();
    }
    return "";
  }

  static String yikeRouteKind(String href) {
    if (Utils.isBlank(href)) {
      return "";
    }
    String route = href.toLowerCase(Locale.ROOT);
    if (route.contains("#/live/new-room/") || route.contains("#/live/room/")) {
      return "live-room";
    }
    if (route.contains("#/live")) {
      return "live-list";
    }
    if (route.contains("#/unite/") || route.contains("#/game/play/")) {
      return "unite-board";
    }
    if (route.contains("#/game")) {
      return "game-lobby";
    }
    return "";
  }

  private static int scoreYikeGeometryCandidate(JSONObject candidate, int width, int height) {
    String node = candidate.optString("node", "");
    String reason = candidate.optString("reason", "");
    int score = 0;
    if (node.contains("#board")) score += 120;
    if (node.contains("wgo-board")) score += 100;
    if (node.contains("wgo-player-board")) score += 90;
    if (node.startsWith("canvas")) score += 110;
    if (node.startsWith("svg")) score += 110;
    if (reason.contains("wgo-instance")) score += 300;
    if (reason.startsWith("selector:")) score += 40;
    if (reason.contains(":inner-media")) score += 95;
    if (reason.contains(":hit")) score += 70;
    if (reason.contains(":content-box")) score -= 60;
    if (node.startsWith("div")
        && reason.startsWith("selector:")
        && !reason.contains(":content-box")
        && !reason.contains(":hit")
        && !reason.contains(":inner-media")) score -= 25;
    int diff = Math.abs(width - height);
    if (diff <= Math.max(12, width / 12)) score += 40;
    else score -= Math.min(60, diff);
    return score;
  }

  private static boolean isAcceptableYikeGeometry(
      YikeGeometrySnapshot geometry, int viewportWidth, int viewportHeight) {
    if (geometry == null) {
      return false;
    }
    if (geometry.score < 60) {
      return false;
    }
    boolean hasBoardSignal = hasBoardSignal(geometry.node, geometry.reason);
    if (geometry.reason.startsWith("square-candidate") && !hasBoardSignal) {
      return false;
    }
    if (viewportWidth > 0 && viewportHeight > 0) {
      double viewportArea = viewportWidth * (double) viewportHeight;
      double geometryArea = geometry.width * (double) geometry.height;
      if (geometryArea >= viewportArea * 0.72d && !hasBoardSignal) {
        return false;
      }
    }
    return true;
  }

  private static boolean hasBoardSignal(String node, String reason) {
    String nodeText = node == null ? "" : node.toLowerCase();
    String reasonText = reason == null ? "" : reason.toLowerCase();
    return nodeText.startsWith("canvas")
        || nodeText.startsWith("svg")
        || nodeText.contains("board")
        || nodeText.contains("goban")
        || nodeText.contains("chess")
        || nodeText.contains("weiqi")
        || reasonText.contains("[class*=board]")
        || reasonText.contains("[id*=board]")
        || reasonText.contains("[class*=goban]")
        || reasonText.contains("[id*=goban]")
        || reasonText.contains("[class*=chess]")
        || reasonText.contains("[class*=weiqi]")
        || reasonText.contains(":content-box")
        || reasonText.contains(":inner-media")
        || reasonText.contains(":hit");
  }

  static Rectangle normalizeYikeBoardRect(int left, int top, int width, int height) {
    int size = Math.min(width, height);
    if (size <= 0) {
      return new Rectangle(left, top, width, height);
    }
    int normalizedLeft = left + Math.max(0, (width - size) / 2);
    int normalizedTop = top + Math.max(0, (height - size) / 2);
    return new Rectangle(normalizedLeft, normalizedTop, size, size);
  }

  private YikeGeometrySnapshot normalizeYikeGeometry(YikeGeometrySnapshot geometry) {
    if (geometry == null) {
      return null;
    }
    if (hasExplicitGrid(geometry)) {
      return geometry;
    }
    Rectangle normalized =
        normalizeYikeBoardRect(geometry.left, geometry.top, geometry.width, geometry.height);
    if (normalized.x == geometry.left
        && normalized.y == geometry.top
        && normalized.width == geometry.width
        && normalized.height == geometry.height) {
      return geometry;
    }
    yikeDebugLog(
        "normalizeYikeGeometry left="
            + geometry.left
            + " top="
            + geometry.top
            + " width="
            + geometry.width
            + " height="
            + geometry.height
            + " => left="
            + normalized.x
            + " top="
            + normalized.y
            + " width="
            + normalized.width
            + " height="
            + normalized.height);
    return new YikeGeometrySnapshot(
        normalized.x,
        normalized.y,
        normalized.width,
        normalized.height,
        geometry.firstX,
        geometry.firstY,
        geometry.cellX,
        geometry.cellY,
        geometry.score,
        geometry.node,
        geometry.reason);
  }

  private static YikeGeometrySnapshot attachExplicitYikeGrid(
      YikeGeometrySnapshot geometry, JSONObject grid) {
    if (geometry == null || grid == null) {
      return geometry;
    }
    Double firstX = optFiniteDouble(grid, "firstX");
    Double firstY = optFiniteDouble(grid, "firstY");
    Double cellX = optFiniteDouble(grid, "cellX");
    Double cellY = optFiniteDouble(grid, "cellY");
    if (firstX == null || firstY == null || cellX == null || cellY == null) {
      return geometry;
    }
    if (cellX <= 0d || cellY <= 0d) {
      return geometry;
    }
    int left = geometry.left;
    int top = geometry.top;
    int width = geometry.width;
    int height = geometry.height;
    Double boardLeft = optFiniteDouble(grid, "boardLeft");
    Double boardTop = optFiniteDouble(grid, "boardTop");
    Double boardWidth = optFiniteDouble(grid, "boardWidth");
    Double boardHeight = optFiniteDouble(grid, "boardHeight");
    if (boardLeft != null
        && boardTop != null
        && boardWidth != null
        && boardHeight != null
        && boardWidth > 40
        && boardHeight > 40) {
      left = (int) Math.round(boardLeft);
      top = (int) Math.round(boardTop);
      width = (int) Math.round(boardWidth);
      height = (int) Math.round(boardHeight);
    }
    return new YikeGeometrySnapshot(
        left,
        top,
        width,
        height,
        firstX,
        firstY,
        cellX,
        cellY,
        geometry.score,
        geometry.node,
        geometry.reason);
  }

  private static Double optFiniteDouble(JSONObject object, String key) {
    if (object == null || !object.has(key)) {
      return null;
    }
    double value = object.optDouble(key, Double.NaN);
    if (Double.isNaN(value) || Double.isInfinite(value)) {
      return null;
    }
    return value;
  }

  private static boolean hasExplicitGrid(YikeGeometrySnapshot geometry) {
    return geometry != null
        && geometry.firstX != null
        && geometry.firstY != null
        && geometry.cellX != null
        && geometry.cellY != null;
  }

  private void onYikeBoardSizeResolved() {
    markYikeSyncReady(currentYikeSessionKey(), boardSize);
  }

  private static void yikeDebugLog(String msg) {
    YikeSyncDebugLog.log("OnlineDialog " + msg);
  }

  private void sendYikeContextToReadBoard() {
    sendYikeContextToReadBoard(history != null ? history.getMoveNumber() : 0);
  }

  private void reportSyncStatus(String text) {
    if (Lizzie.frame != null && Lizzie.frame.browserFrame != null) {
      Lizzie.frame.browserFrame.setSyncStatus(text);
    }
  }

  private void sendYikeContextToReadBoard(int moveNumber) {
    try {
      if (Lizzie.frame == null || Lizzie.frame.readBoard == null) {
        yikeDebugLog("sendYike: readBoard is null move=" + moveNumber);
        return;
      }
      StringBuilder sb = new StringBuilder("yike");
      if (roomId > 0) sb.append(" room=").append(roomId);
      if (moveNumber > 0) sb.append(" move=").append(moveNumber);
      String cmd = sb.toString();
      yikeDebugLog("sendYike: " + cmd);
      Lizzie.frame.readBoard.sendCommand(cmd);
      sendYikeGeometryToReadBoard();
    } catch (Exception e) {
      yikeDebugLog("sendYike error: " + e.toString());
    }
  }

  private void sendYikeGeometryToReadBoard() {
    try {
      if (!hasResolvedYikeBoardSize || lastYikeGeometry == null) {
        yikeDebugLog(
            "sendYikeGeometry skipped hasBoardSize="
                + hasResolvedYikeBoardSize
                + " geometry="
                + (lastYikeGeometry != null));
        return;
      }
      if (Lizzie.frame == null || Lizzie.frame.readBoard == null) {
        return;
      }
      String cmd = buildYikeGeometryCommand(lastYikeGeometry, boardSize);
      Lizzie.frame.readBoard.sendCommand(cmd);
      yikeDebugLog(
          "sendYikeGeometry: "
              + cmd
              + " node="
              + lastYikeGeometry.node
              + " reason="
              + lastYikeGeometry.reason
              + " score="
              + lastYikeGeometry.score);
    } catch (Exception e) {
      yikeDebugLog("sendYikeGeometry error: " + e);
    }
  }

  private static String buildYikeGeometryCommand(YikeGeometrySnapshot geometry, int boardSize) {
    if (geometry == null) {
      return null;
    }
    StringBuilder sb =
        new StringBuilder("yikeGeometry left=")
            .append(geometry.left)
            .append(" top=")
            .append(geometry.top)
            .append(" width=")
            .append(geometry.width)
            .append(" height=")
            .append(geometry.height)
            .append(" board=")
            .append(boardSize);
    if (hasExplicitGrid(geometry)) {
      sb.append(" firstX=").append(formatProtocolDouble(geometry.firstX));
      sb.append(" firstY=").append(formatProtocolDouble(geometry.firstY));
      sb.append(" cellX=").append(formatProtocolDouble(geometry.cellX));
      sb.append(" cellY=").append(formatProtocolDouble(geometry.cellY));
    }
    return sb.toString();
  }

  private static String formatProtocolDouble(Double value) {
    if (value == null) {
      return "0";
    }
    String text = String.format(Locale.US, "%.6f", value.doubleValue());
    while (text.contains(".") && (text.endsWith("0") || text.endsWith("."))) {
      text = text.substring(0, text.length() - 1);
    }
    return text;
  }

  private void clearYikeGeometryToReadBoard() {
    try {
      if (Lizzie.frame == null || Lizzie.frame.readBoard == null) {
        return;
      }
      Lizzie.frame.readBoard.sendCommand("yikeGeometry");
    } catch (Exception e) {
      yikeDebugLog("clearYikeGeometry error: " + e);
    }
  }

  private void startYikeUnitePolling(long targetRoomId, int sessionId, int targetRefreshTime) {
    if (targetRoomId <= 0) {
      yikeDebugLog("startYikeUnitePolling: roomId<=0");
      return;
    }
    if (Lizzie.frame.browserFrame == null) {
      yikeDebugLog("startYikeUnitePolling: browserFrame is null");
      return;
    }
    int intervalMs = Math.max(targetRefreshTime, 5) * 1000;
    yikeDebugLog(
        "startYikeUnitePolling room="
            + targetRoomId
            + " intervalMs="
            + intervalMs
            + " sessionId="
            + sessionId);
    Lizzie.frame.browserFrame.installYikeUnitePoller(targetRoomId, sessionId, intervalMs);
  }

  /** 由 BrowserFrame 在浏览器内 fetch game-server API 后通过 cefQuery 回传调用。 */
  public void handleYikeUniteSgf(String envelope) {
    if (envelope == null || envelope.isEmpty()) return;
    yikeDebugLog(
        "handleYikeUniteSgf envelope len="
            + envelope.length()
            + " head="
            + envelope.substring(0, Math.min(envelope.length(), 200)));
    JSONObject env;
    long sourceRoom;
    int sourceSession;
    try {
      env = new JSONObject(envelope);
      sourceRoom = env.getLong("roomId");
      sourceSession = env.getInt("sessionId");
    } catch (JSONException e) {
      yikeDebugLog("yikeUnite missing poller identity: " + e);
      return;
    }
    var request = new UniteRequest(env.optLong("pageId", 0), env.optLong("requestId", 0));
    Runnable update = decodeYikeUniteUpdate(env, request);
    if (update == null || request.page <= 0 || request.id <= 0) return;
    // Check where the UI and poller are mutated, after both the CEF worker and EDT queues.
    BooleanSupplier stillFollowed = () ->
        !isStoped && !unitePollingComplete && type == YikeUrlInfo.TYPE_UNITE_ROOM
            && roomId == sourceRoom && yikeLiveSessionId == sourceSession;
    if (SwingUtilities.isEventDispatchThread()) useRoomData(stillFollowed, update, () -> {});
    else onRoomData(stillFollowed, update, () -> {});
  }

  private record UniteRequest(long page, long id) {
    boolean after(UniteRequest other) {
      return other == null || page > other.page || (page == other.page && id > other.id);
    }
  }

  private void reportUniteStatus(UniteRequest request, String message) {
    // The page can report a replay setup error after delivering this same request's record.
    if (lastUniteStatus == null || !lastUniteStatus.after(request)) {
      lastUniteStatus = request;
      reportSyncStatus(message);
    }
  }

  private Runnable decodeYikeUniteUpdate(JSONObject env, UniteRequest request) {
    try {
      String tag = env.optString("tag");
      if ("ping".equals(tag)) {
        yikeDebugLog("yikeUnite ping: " + env.optString("body"));
        return null;
      }
      if ("error".equals(tag)) {
        yikeDebugLog("yikeUnite fetch error: " + env.optString("body"));
        return () -> reportUniteStatus(request, "拉取异常: " + env.optString("body"));
      }
      if (!"resp".equals(tag)) {
        yikeDebugLog("yikeUnite unknown tag=" + tag);
        return null;
      }
      JSONObject body = env.optJSONObject("body");
      if (body == null) {
        yikeDebugLog("yikeUnite resp has no body");
        return null;
      }
      int status = body.optInt("status", -1);
      String text = body.optString("body", "");
      yikeDebugLog("yikeUnite resp status=" + status + " len=" + body.optInt("len"));
      if (status != 200) {
        return () -> reportUniteStatus(request, "game-server 响应 HTTP " + status);
      }
      if (Utils.isBlank(text)) return null;
      JSONObject root = new JSONObject(text);
      JSONObject data = root.optJSONObject("data");
      if (data == null) {
        yikeDebugLog("yikeUnite resp: no data field, root keys=" + root.keySet());
        return null;
      }
      String sgf = data.optString("sgf");
      if (Utils.isBlank(sgf)) {
        yikeDebugLog("yikeUnite resp: sgf is blank");
        return null;
      }
      JSONObject wrapper = new JSONObject();
      wrapper.put("result", data);
      String record = wrapper.toString();
      int hands = data.optInt("hands_count", -1);
      return () -> {
        if (!request.after(lastUniteRecord)) return;
        if (parseSgf(record, "", 0, false, firstTime, null)) {
          // Failed requests can update the status without superseding this game record.
          lastUniteRecord = request;
          reportUniteStatus(request, syncStatusPrefix() + "第 " + (hands >= 0 ? hands : "?") + " 手");
        } else {
          reportUniteStatus(request, text("YikeLiveDialog.syncFailed", "Yike sync failed."));
        }
      };
    } catch (JSONException e) {
      yikeDebugLog("handleYikeUniteSgf JSON error: " + e.toString());
      return () -> reportUniteStatus(request, "解析响应失败: " + e.getMessage());
    } catch (RuntimeException e) {
      yikeDebugLog("handleYikeUniteSgf error: " + e.toString());
      return () -> reportUniteStatus(request, "处理响应异常: " + e.getMessage());
    }
  }

  private void procComments(JSONObject event) {
    if (event == null) return;
    String type = event.optString("type");
    if (!"add".equals(type) && !"update".equals(type)) return;
    syncSocketDelta(() -> {
      var changes = new ArrayList<SocketChange>(1);
      collectCommentChange(changes, event.optJSONObject("content"), "add".equals(type));
      return changes;
    });
  }

  /** Resolve event IDs once; the resulting tree changes can also replay on a restored setup. */
  private void collectCommentChange(
      List<SocketChange> changes, JSONObject data, boolean add) {
    if (data == null) return;
    int move = data.optInt("handsCount");
    String content = data.optString("content");
    switch (data.optInt("type")) {
      case 1:
        if (move > 0 && !Utils.isBlank(content)
            && branchIds.computeIfAbsent(move, ignored -> new HashSet<>()).add(data.optInt("id"))) {
          changes.add(SocketChange.atMove(move, record -> addBranch(record, content)));
        }
        break;
      case 2:
        String extend = data.optString("extend");
        String member;
        try {
          member = new JSONObject(extend).optString("LiveMember");
        } catch (org.json.JSONException invalidComment) {
          return;
        }
        String comment = Utils.isBlank(member) ? content : member + "：" + content;
        if (!Utils.isBlank(comment)) {
          changes.add(SocketChange.atMove(move, record -> {
            if (add) record.getData().appendOnlineComment(comment);
            else record.getData().setAuthoredComment(comment + "\n");
          }));
        }
        break;
    }
  }

  private static void addBranch(BoardHistoryList history, String sgf) {
    if (history.getCurrentHistoryNode().numberOfChildren() == 0) {
      Stone color = history.getLastMoveColor() == Stone.WHITE ? Stone.BLACK : Stone.WHITE;
      history.pass(color, false, true);
      history.previous();
    }
    SGFParser.parseBranch(history, sgf);
  }

  private void move(JSONObject d) {
    if (d == null || d.opt("move") == null || history == null) return;
    JSONObject m = (JSONObject) d.get("move");
    int move = m.optInt("mcnt");
    if (move <= 0) return;
    int[] point = {m.optInt("x"), m.optInt("y")};
    Stone color = m.optInt("c") == -1 ? Stone.WHITE : Stone.BLACK;
    syncSocketDelta(() -> List.of(record -> record.playOnlineMove(move, point, color)));
  }

  public void moveDelete() {
    if (LizzieFrame.urlSgf) {
      if (client != null && client.isOpen()) {
        client.close();
        client = null;
      }
    }
    type = checkUrl();
    isStoped = false;
    chineseRule = 1;
    chineseFlag = false;
    LizzieFrame.urlSgf = true;
    Lizzie.frame.setCommentPaneOrArea(false);
    if (type > 0) {
      lblError.setVisible(false);
      setVisible(false);
      try {
        Lizzie.frame.setResult("");
        proc();
      } catch (IOException | URISyntaxException e) {
        e.printStackTrace();
        if (e instanceof IOException) {
          showNetworkProxyConfigWarning((IOException) e);
        }
      }
    } else {
      showError();
    }
    Lizzie.frame.syncLiveBoardStat();
    // Lizzie.board.moveToAnyPosition(Lizzie.board.getHistory().getMainEnd());
    // Lizzie.board.deleteMove();
    //  shouldMoveForward = true;
  }

  private void updateGame(JSONObject game) {
    if (game == null || game.optInt("status") != 3) return;
    sio.close();
    String result = confirmedResult(game.optString("resultDesc"));
    if (result.isEmpty() || history == null) return;
    syncSocketDelta(() -> {
      Lizzie.board.getHistory().getGameInfo().setResultNoUI(result);
      return List.of(SocketChange.finish(result));
    });
    Lizzie.frame.setResult(result);
    Lizzie.frame.lastMove();
    Lizzie.frame.refresh();
  }

  private void sendData(String id, JSONObject data, final Ack ack) { // callback i
    if (data == null) data = new JSONObject();
    Ack reply =
        new Ack() {
          @Override
          public void call(Object... args) {
            Object t = null;
            if (args != null && args.length > 0) {
              JSONObject e = (JSONObject) args[0];
              switch ((int) e.get("code")) {
                case 0:
                  if (e.opt("data") instanceof JSONArray) {
                    t = (JSONArray) e.opt("data");
                  } else {
                    t = (JSONObject) e.opt("data");
                  }
                  break;
                case 1:
                case 2:
                  if (e.opt("message") instanceof JSONArray) {
                    t = (JSONArray) e.opt("message");
                  } else {
                    t = (JSONObject) e.opt("message");
                  }
                  break;
                case 10:
                  sio.disconnect();
              }
            }
            if (ack != null) {
              if (t == null) {
                ack.call();
              } else {
                ack.call(t);
              }
            }
          }
        };
    Socket socket = sio;
    BooleanSupplier stillFollowed = whileFollowing(type, yikeLiveSessionId);
    Ack whenReplied = args -> onSocketData(socket, stillFollowed, () -> reply.call(args));
    socket.emit(id, data, whenReplied);
  }

  public void stopSync() {
    if (Lizzie.frame != null) {
      Lizzie.frame.cancelYikeLiveCurveCompletion();
    }
    LizzieFrame.urlSgf = false;
    Lizzie.frame.setCommentPaneOrArea(true);
    isStoped = true;
    invalidateYikeLiveSession();
    if (schedule != null && !schedule.isCancelled() && !schedule.isDone()) {
      schedule.cancel(false);
    }
    if (online != null && !online.isShutdown()) {
      online.shutdownNow();
    }
    if (Lizzie.frame.browserFrame != null) {
      try {
        Lizzie.frame.browserFrame.stopYikeUnitePoller();
      } catch (Exception ignored) {
      }
    }
    closeFeed();
    recordWithoutRoom = null;
    txtUrl.setText("");
    checkUrl();
    //  type = 1;
    //    try {
    //      procNoClear();
    //    } catch (IOException e) {
    //      // TODO Auto-generated catch block
    //      e.printStackTrace();
    //    } catch (URISyntaxException e) {
    //      // TODO Auto-generated catch block
    //      e.printStackTrace();
    //    }
    if (sio != null) {
      sio.close();
    }
    resetYikeSessions();
    clearYikeGeometryToReadBoard();
    setVisible(false);
    reportSyncStatus("已停止同步");
    //  Lizzie.frame.onlineDialog.dispose();
  }

  public void applyChangeWeb(String url) {
    yikeDebugLog("applyChangeWeb url=" + url);
    //
    isStoped = false;
    fromBrowser = true;
    firstTime = true;
    txtUrl.setText(url);
    type = checkUrl();
    yikeDebugLog("applyChangeWeb type=" + type + " roomId=" + roomId + " ajaxUrl=" + ajaxUrl);
    LizzieFrame.urlSgf = true;
    Lizzie.frame.setCommentPaneOrArea(false);
    if (type > 0) {
      setVisible(false);
      try {
        lastYikeSyncApplyAtMillis = System.currentTimeMillis();
        Lizzie.frame.setResult("");
        proc();
        reportSyncStatus(syncStatusPrefix() + "已启动");
      } catch (IOException | URISyntaxException e) {
        yikeDebugLog("applyChangeWeb proc error: " + e.toString());
        recordYikeFailure("yike-start", yikeSessionKey(url), e);
        if (e instanceof IOException) {
          showNetworkProxyConfigWarning((IOException) e);
        }
        reportSyncStatus("同步启动失败: " + e.getMessage());
      } catch (RuntimeException e) {
        yikeDebugLog("applyChangeWeb proc runtime error: " + e.toString());
        recordYikeFailure("yike-start", yikeSessionKey(url), e);
        reportSyncStatus("同步启动失败: " + e.getMessage());
      }
    } else {
      reportSyncStatus("URL 无法识别");
    }
  }

  private String syncStatusPrefix() {
    String label;
    switch (type) {
      case YikeUrlInfo.TYPE_UNITE_ROOM:
        label = "弈客对弈";
        break;
      case YikeUrlInfo.TYPE_NEW_LIVE_ROOM:
        label = "弈客直播(新)";
        break;
      case YikeUrlInfo.TYPE_OLD_LIVE_ROOM:
      case YikeUrlInfo.TYPE_OLD_LIVE_BOARD:
        label = "弈客直播";
        break;
      case YikeUrlInfo.TYPE_GAME_ROOM:
        label = "弈客对局";
        break;
      default:
        label = "同步";
    }
    return roomId > 0 ? label + " 房间 " + roomId + " " : label + " ";
  }
}
