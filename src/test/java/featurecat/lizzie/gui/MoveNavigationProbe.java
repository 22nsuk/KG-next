package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.enginegame.EngineGameSnapshotFixtures;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.NodeInfo;
import featurecat.lizzie.rules.SGFParser;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.KeyEvent;
import java.awt.event.KeyListener;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.swing.JDialog;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;

/**
 * Real clicks on the analysis window and the move field, in games with setup nodes and branches.
 * Run by {@link AnalysisTableRefreshDesktopTest}.
 */
final class MoveNavigationProbe {
  private static final int GRAPH_TAB = 0;
  private static final int[] DIFFERENCE_TABS = {2, 3};
  private static final int MATCH_TAB = 1;
  private static final int MISTAKE_TAB = 7;
  private static final int MAIN_TRUNK = 0;
  private static final int CURRENT_BRANCH = 1;

  private MoveNavigationProbe() {}

  public static void main(String[] args) {
    try {
      runProbe(Path.of(args[0]), Path.of(args[1]));
      System.exit(0);
    } catch (Throwable failure) {
      failure.printStackTrace();
      System.exit(1);
    }
  }

  private static void runProbe(Path work, Path result) throws Exception {
    System.setProperty("lizzie.work.dir", work.toString());
    Files.writeString(
        work.resolve("config.txt"),
        "{\"leelaz\":{\"engine-settings-list\":[]},\"logging\":{\"diagnostics-enabled\":false},"
            + "\"ui\":{\"autoload-empty\":true,\"first-time-load\":false,\"use-language\":3,"
            + "\"auto-check-engine-alive\":false,\"auto-quick-analyze-on-load\":false,"
            + "\"analysis-engine-preload\":false,\"play-sound\":false,"
            + "\"show-suggestions-frame\":false,\"show-badmoves-frame\":false}}");
    DesktopProbeProcess.phase(result, "application-starting");
    Lizzie.main(new String[0]);
    Leelaz engine = new Leelaz("");
    MoveListFrame[] opened = new MoveListFrame[1];
    SwingUtilities.invokeAndWait(
        () -> {
          for (Window window : Window.getWindows()) if (window instanceof JDialog) window.dispose();
          Lizzie.engineManager.autoCheckEngineAlive(false);
          Lizzie.setPrimaryEngine(engine);
          EngineManager.isEmpty = true;
          opened[0] = new MoveListFrame(1);
          opened[0].timer.stop();
          opened[0].setBounds(50, 50, 900, 700);
          opened[0].setVisible(true);
        });
    // Resizing lays the graph out in a later event.
    SwingUtilities.invokeAndWait(() -> opened[0].validate());
    MoveListFrame frame = opened[0];
    DesktopProbeProcess.phase(result, "graph");
    SwingUtilities.invokeAndWait(() -> checkGraph(frame));
    DesktopProbeProcess.phase(result, "graph-from-a-branch");
    SwingUtilities.invokeAndWait(() -> checkGraphFromABranch(frame));
    DesktopProbeProcess.phase(result, "difference-bars");
    SwingUtilities.invokeAndWait(() -> checkDifferenceBars(frame));
    DesktopProbeProcess.phase(result, "match-rate");
    SwingUtilities.invokeAndWait(() -> checkMatchRate(frame));
    DesktopProbeProcess.phase(result, "mistakes");
    SwingUtilities.invokeAndWait(() -> checkMistakes(frame));
    DesktopProbeProcess.phase(result, "move-field");
    SwingUtilities.invokeAndWait(MoveNavigationProbe::checkMoveField);
    SwingUtilities.invokeAndWait(
        () -> {
          frame.dispose();
          Lizzie.frame.dispose();
        });
    Files.writeString(result, "PASS");
  }

  private static void checkGraph(MoveListFrame frame) {
    frame.showBranch.setSelectedIndex(MAIN_TRUNK);
    // Score text would cover the markers.
    frame.isKatago = false;
    // Nodes: 0 root, 1-4 moves, 5-6 setup, 7 move 5, 8 move 6. Moves 1 and 2 get no marker.
    List<BoardHistoryNode> line =
        load("(;SZ[19];B[dd];W[pp];B[dp];W[pd];AB[jj];AB[kk];B[qf];W[cf])");
    for (int i = 1; i < line.size(); i++) measure(line.get(i), 30 + 5 * i);
    frame.selectedIndex = GRAPH_TAB;
    int lastX = -1;
    for (int shown : new int[] {3, 4, 5, 6, 7, 8}) {
      BoardHistoryNode node = line.get(shown);
      int move = node.getData().moveNumber;
      BoardHistoryNode played = move <= 4 ? line.get(move) : line.get(move + 2);
      setHead(node);
      int x = dot(frame, Color.MAGENTA);
      if (played == node) assertNotEquals(lastX, x, "each move has its own place");
      else assertEquals(lastX, x, "setup shares the place of the move before it");
      lastX = x;
      for (BoardHistoryNode from : List.of(line.get(0), line.get(5), line.get(8))) {
        String context = "node " + shown + " from node " + line.indexOf(from);
        setHead(from);
        paint(frame);
        mouse(frame, MouseEvent.MOUSE_MOVED, x);
        if (played != from) assertEquals(x, dot(frame, Color.YELLOW), "hover " + context);
        mouse(frame, MouseEvent.MOUSE_PRESSED, x);
        assertSame(played, current(), "click " + context);
        mouse(frame, MouseEvent.MOUSE_EXITED, x);
      }
    }

    // The unanalyzed setup node sits between two analyzed nodes with the same number.
    line = load("(;SZ[19];B[dd];W[pp];B[dp];W[pd];AB[jj];AB[kk];B[qf])");
    for (int i = 1; i < line.size(); i++) if (i != 5) measure(line.get(i), 30 + 5 * i);
    for (boolean kata : new boolean[] {false, true}) {
      frame.isKatago = kata;
      for (BoardHistoryNode node : line) {
        setHead(node);
        for (int tab = GRAPH_TAB; tab < 4; tab++) {
          frame.selectedIndex = tab;
          paint(frame);
        }
      }
    }
  }

  private static void checkGraphFromABranch(MoveListFrame frame) {
    frame.selectedIndex = GRAPH_TAB;
    frame.isKatago = false;
    for (String branchMoves : List.of("W[dq];B[qq];W[qd];B[cc];W[cf]", "W[dq]")) {
      List<BoardHistoryNode> trunk =
          load("(;SZ[19];B[dd](;W[pp];B[dp];W[pd];B[qf];W[qn])(;" + branchMoves + "))");
      List<BoardHistoryNode> branch = new ArrayList<>(trunk.subList(0, 2));
      branch.addAll(line(trunk.get(1).getVariation(1).orElseThrow()));
      BoardHistoryNode end = branch.get(branch.size() - 1);
      for (int i = 1; i < trunk.size(); i++) measure(trunk.get(i), 30 + 5 * i);
      for (int i = 2; i < branch.size(); i++) measure(branch.get(i), 80 - 5 * i);
      frame.showBranch.setSelectedIndex(MAIN_TRUNK);
      int[] places = new int[trunk.size()];
      for (int move = 3; move < trunk.size(); move++) {
        setHead(trunk.get(move));
        places[move] = dot(frame, Color.MAGENTA);
      }

      for (int view : new int[] {MAIN_TRUNK, CURRENT_BRANCH}) {
        frame.showBranch.setSelectedIndex(view);
        List<BoardHistoryNode> shown = view == MAIN_TRUNK ? trunk : branch;
        for (int move = 3; move < shown.size() - 1; move++) {
          String context = "view " + view + " move " + move;
          setHead(end);
          paint(frame);
          mouse(frame, MouseEvent.MOUSE_MOVED, places[move]);
          assertEquals(places[move], dot(frame, Color.YELLOW), "hover " + context);
          mouse(frame, MouseEvent.MOUSE_PRESSED, places[move]);
          assertSame(shown.get(move), current(), "click " + context);
          setHead(end);
          mouse(frame, MouseEvent.MOUSE_DRAGGED, places[move]);
          assertSame(shown.get(move), current(), "drag " + context);
          mouse(frame, MouseEvent.MOUSE_EXITED, places[move]);
        }
      }

      frame.showBranch.setSelectedIndex(MAIN_TRUNK);
      setHead(end);
      paint(frame);
      EngineGameSnapshotFixtures.publishPlaying();
      try {
        mouse(frame, MouseEvent.MOUSE_PRESSED, places[3]);
        assertSame(end, current(), "a running engine game keeps its position");
      } finally {
        EngineGameSnapshotFixtures.publishIdle();
      }
    }
  }

  private static void checkDifferenceBars(MoveListFrame frame) {
    frame.showBranch.setSelectedIndex(MAIN_TRUNK);
    // Setup right before move 5, then a game whose bars do not divide the width evenly.
    StringBuilder longGame = new StringBuilder("(;SZ[19]");
    for (int i = 0; i < 67; i++) {
      if (i == 30) longGame.append(";AB[ss]");
      longGame.append(i % 2 == 0 ? ";B[" : ";W[").append((char) ('a' + i % 17));
      longGame.append((char) ('a' + i / 17 * 2)).append(']');
    }
    int firstMove = Lizzie.config.matchAiFirstMove;
    try {
      for (String game :
          List.of(
              "(;SZ[19];B[dd];W[pp];B[dp];W[pd];AB[jj];B[qf];W[cf])",
              // Black plays twice in a row across setup, so its bars overlap.
              "(;SZ[19];B[dd];W[pp];B[dp];AB[jj]PL[B];B[pd];W[cf];B[qf])",
              // The bar of move 1 reaches into the left margin.
              "(;SZ[19];AB[jj]PL[B];B[dd];W[pp];B[dp];W[pd];B[qf];W[cf])",
              longGame + ")")) {
        List<BoardHistoryNode> line = load(game);
        for (int first : new int[] {-1, 3}) {
          Lizzie.config.matchAiFirstMove = first;
          for (int tab : DIFFERENCE_TABS) {
            frame.selectedIndex = tab;
            checkBars(frame, line, true, true);
            checkBars(frame, line, true, false);
            checkBars(frame, line, false, true);
          }
        }
      }
    } finally {
      Lizzie.config.matchAiFirstMove = firstMove;
      frame.checkBlack.setSelected(true);
      frame.checkWhite.setSelected(true);
    }
  }

  /**
   * Paints one bar at a time to find its real edges, then clicks inside both of them. Last, paints
   * all bars together, with neighbors of different heights, and clicks every bar where it shows.
   */
  private static void checkBars(
      MoveListFrame frame, List<BoardHistoryNode> line, boolean black, boolean white) {
    frame.checkBlack.setSelected(black);
    frame.checkWhite.setSelected(white);
    BoardHistoryNode root = line.get(0);
    setHead(root);
    BufferedImage empty = paint(frame);
    List<BoardHistoryNode> barMoves = new ArrayList<>();
    List<BufferedImage> alone = new ArrayList<>();
    for (int i = 2; i < line.size(); i++) {
      BoardHistoryNode played = line.get(i);
      if (!played.getData().isMoveNode()) continue;
      int move = played.getData().moveNumber;
      NodeInfo info = line.get(i - 1).nodeInfoMain;
      mistake(info, played);
      info.diffWinrate = info.scoreMeanDiff = -30;
      setHead(root);
      BufferedImage painted = paint(frame);
      info.analyzed = false;
      int left = -1;
      int right = -1;
      for (int x = 0; x < painted.getWidth(); x++) {
        boolean changed = false;
        for (int y = 0; y < painted.getHeight() && !changed; y++) {
          changed = painted.getRGB(x, y) != empty.getRGB(x, y);
        }
        if (changed && left < 0) left = x;
        if (changed) right = x;
      }
      boolean shown = info.isBlack ? black : white;
      if (!shown || move <= Lizzie.config.matchAiFirstMove) {
        assertEquals(-1, left, "no bar for move " + move);
        continue;
      }
      assertTrue(left >= 0, "bar painted for move " + move);
      barMoves.add(played);
      for (int x : new int[] {left, left + (right - left) / 10, (left + right) / 2, right}) {
        for (int input : new int[] {MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_DRAGGED}) {
          setHead(root);
          mouse(frame, input, x);
          assertSame(
              played,
              current(),
              "tab "
                  + frame.selectedIndex
                  + " black "
                  + black
                  + " white "
                  + white
                  + " move "
                  + move
                  + " bar "
                  + left
                  + "-"
                  + right
                  + " at "
                  + x);
        }
      }
    }
    assertFalse(barMoves.isEmpty(), "bars painted");

    for (int i = 0; i < barMoves.size(); i++) {
      BoardHistoryNode played = barMoves.get(i);
      NodeInfo info = played.previous().orElseThrow().nodeInfoMain;
      info.diffWinrate = info.scoreMeanDiff = i % 2 == 0 ? -8 : -30;
      setHead(root);
      for (int j = 0; j < barMoves.size(); j++) {
        barMoves.get(j).previous().orElseThrow().nodeInfoMain.analyzed = i == j;
      }
      alone.add(paint(frame));
    }
    for (BoardHistoryNode played : barMoves) {
      played.previous().orElseThrow().nodeInfoMain.analyzed = true;
    }
    setHead(root);
    paint(frame);
    int height = empty.getHeight();
    for (int x = 0; x < empty.getWidth(); x++) {
      for (int y = 2; y < height; y += 24) {
        for (int i = 0; i < alone.size(); i++) { // earlier moves are painted on top
          if (alone.get(i).getRGB(x, y) == empty.getRGB(x, y)) continue;
          setHead(root);
          mouse(frame, MouseEvent.MOUSE_PRESSED, x, y);
          assertSame(
              barMoves.get(i),
              current(),
              "tab "
                  + frame.selectedIndex
                  + " black "
                  + black
                  + " white "
                  + white
                  + " all bars at "
                  + x
                  + ","
                  + y);
          break;
        }
      }
    }
    for (BoardHistoryNode played : barMoves) {
      played.previous().orElseThrow().nodeInfoMain.analyzed = false;
    }

    BoardHistoryNode last = line.get(line.size() - 1);
    setHead(last);
    mouse(frame, MouseEvent.MOUSE_DRAGGED, 100, -20);
    assertSame(last, current(), "dragging out of the graph keeps the position");
  }

  /** Each color has one match rate at a time, so its line must not run in two places at once. */
  private static void checkMatchRate(MoveListFrame frame) {
    frame.selectedIndex = MATCH_TAB;
    frame.showBranch.setSelectedIndex(MAIN_TRUNK);
    for (String game :
        List.of(
            "(;SZ[19];B[dd];W[pp];B[dp];W[pd];B[qf];W[cf])",
            "(;SZ[19];B[dd];W[pp];B[dp];AB[jj]PL[B];B[pd])",
            "(;SZ[19];B[dd];W[pp];B[dp];AB[jj]PL[B];B[pd];W[cf];B[qf];W[qn])",
            "(;SZ[19];B[dd];W[pp];B[dp];W[pd];AB[jj]PL[W];W[qf];B[cf];W[qn])",
            "(;SZ[19];B[dd];W[pp];B[dp];AB[jj]PL[B];AW[kk]PL[W];AB[jk]PL[W];W[pd];B[qf];W[cf])")) {
      List<BoardHistoryNode> line = load(game);
      BoardHistoryNode root = line.get(0);
      setHead(root);
      BufferedImage empty = paint(frame);
      for (boolean black : new boolean[] {true, false}) {
        int moves = 0;
        for (BoardHistoryNode played : line) {
          if (!played.getData().isMoveNode()) continue;
          BoardHistoryNode before = played.previous().orElseThrow();
          before.nodeInfoMain.analyzedMatchValue = before.getData().blackToPlay == black;
          if (!before.nodeInfoMain.analyzedMatchValue) continue;
          before.nodeInfoMain.percentsMatch = moves++ == 0 ? 0 : 1;
        }
        setHead(root);
        BufferedImage painted = paint(frame);
        int drawn = 0;
        for (int x = 0; x < painted.getWidth(); x++) {
          int last = -1;
          for (int y = 0; y < painted.getHeight(); y++) {
            if (painted.getRGB(x, y) == empty.getRGB(x, y)) continue;
            // A white line does not show on the 1 pixel white grid lines.
            assertTrue(last < 0 || y - last <= 3, game + " black " + black + " twice at " + x);
            last = y;
          }
          if (last >= 0) drawn++;
        }
        assertTrue(drawn > 10, game + " black " + black + " line painted");
      }
    }
  }

  private static void checkMistakes(MoveListFrame frame) {
    frame.selectedIndex = MISTAKE_TAB;
    for (String branchMoves : List.of("W[dq];B[qq];W[qd];B[cc]", "W[dq]")) {
      List<BoardHistoryNode> trunk =
          load("(;SZ[19];B[dd](;W[pp];B[dp];W[pd];B[qf])(;" + branchMoves + "))");
      List<BoardHistoryNode> branch = new ArrayList<>(trunk.subList(0, 2));
      branch.addAll(line(trunk.get(1).getVariation(1).orElseThrow()));
      BoardHistoryNode end = branch.get(branch.size() - 1);
      for (int i = 1; i < trunk.size(); i++) mistake(trunk.get(i - 1).nodeInfoMain, trunk.get(i));
      for (int i = 1; i < branch.size(); i++) mistake(branch.get(i - 1).nodeInfo, branch.get(i));

      for (int view : new int[] {MAIN_TRUNK, CURRENT_BRANCH}) {
        frame.showBranch.setSelectedIndex(view);
        List<BoardHistoryNode> shown = view == MAIN_TRUNK ? trunk : branch;
        for (int move = 2; move < shown.size(); move++) {
          setHead(end);
          paint(frame);
          clickMistake(frame, move);
          assertSame(shown.get(move - 1), current(), "view " + view + " mistake " + move);
        }
      }

      frame.showBranch.setSelectedIndex(MAIN_TRUNK);
      setHead(end);
      paint(frame);
      EngineGameSnapshotFixtures.publishPlaying();
      try {
        clickMistake(frame, 2);
        assertSame(end, current(), "a running engine game keeps its position");
      } finally {
        EngineGameSnapshotFixtures.publishIdle();
      }
    }
  }

  private static void checkMoveField() {
    List<BoardHistoryNode> line = load("(;SZ[19];B[dd];W[pp];AB[jj];B[dp];W[pd])");
    BoardHistoryNode end = line.get(line.size() - 1);
    for (boolean button : new boolean[] {true, false}) {
      assertSame(line.get(0), enter("0", end, button));
      assertSame(line.get(2), enter("2", end, button));
      for (String ignored : List.of("", "abc", "-1")) {
        assertSame(end, enter(ignored, end, button), "input '" + ignored + "'");
      }
    }
  }

  private static BoardHistoryNode enter(String text, BoardHistoryNode from, boolean button) {
    BottomToolbar toolbar = LizzieFrame.toolbar;
    setHead(from);
    toolbar.txtMoveNumber.setText(text);
    if (button) {
      ActionEvent event = new ActionEvent(toolbar.gotomove, ActionEvent.ACTION_PERFORMED, "");
      for (ActionListener listener : toolbar.gotomove.getActionListeners()) {
        listener.actionPerformed(event);
      }
    } else {
      KeyEvent event =
          new KeyEvent(toolbar.txtMoveNumber, KeyEvent.KEY_PRESSED, 0, 0, KeyEvent.VK_ENTER, '\n');
      for (KeyListener listener : toolbar.txtMoveNumber.getKeyListeners()) {
        listener.keyPressed(event);
      }
    }
    return current();
  }

  private static List<BoardHistoryNode> load(String sgf) {
    Lizzie.board.setHistory(SGFParser.parseSgf(sgf, true));
    return line(Lizzie.board.getHistory().getStart());
  }

  private static List<BoardHistoryNode> line(BoardHistoryNode first) {
    List<BoardHistoryNode> nodes = new ArrayList<>();
    for (BoardHistoryNode node = first; node != null; node = node.next().orElse(null)) {
      nodes.add(node);
    }
    return nodes;
  }

  private static BoardHistoryNode current() {
    return Lizzie.board.getHistory().getCurrentHistoryNode();
  }

  private static void setHead(BoardHistoryNode node) {
    Lizzie.board.getHistory().setHead(node);
  }

  private static void measure(BoardHistoryNode node, double winrate) {
    node.getData().setPlayoutsForce(100);
    node.getData().winrate = winrate;
    node.getData().bestMoves = List.of(new MoveData());
    node.getData().scoreMean = winrate - 50;
  }

  private static void mistake(NodeInfo info, BoardHistoryNode move) {
    BoardData data = move.getData();
    info.analyzed = true;
    info.moveNum = data.moveNumber;
    info.coords = data.lastMove.orElseThrow();
    info.isBlack = !data.blackToPlay;
    info.winrate = 50;
    info.diffWinrate = -5 * data.moveNumber;
  }

  /** Mistakes are laid out in move order. Every move here is one, but the tab leaves out move 1. */
  private static void clickMistake(MoveListFrame frame, int move) {
    int width = frame.matchPanel.getWidth() - 5;
    mouse(frame, MouseEvent.MOUSE_PRESSED, width / 20 + (move - 2) * (width / 10));
  }

  private static void mouse(MoveListFrame frame, int id, int x) {
    mouse(frame, id, x, frame.matchPanel.getHeight() / 2);
  }

  private static void mouse(MoveListFrame frame, int id, int x, int y) {
    JPanel panel = frame.matchPanel;
    int button = id == MouseEvent.MOUSE_PRESSED ? MouseEvent.BUTTON1 : MouseEvent.NOBUTTON;
    panel.dispatchEvent(new MouseEvent(panel, id, 0, 0, x, y, 1, false, button));
  }

  private static BufferedImage paint(MoveListFrame frame) {
    JPanel panel = frame.matchPanel;
    BufferedImage image =
        new BufferedImage(panel.getWidth(), panel.getHeight(), BufferedImage.TYPE_INT_RGB);
    Graphics2D graphics = image.createGraphics();
    try {
      panel.paint(graphics);
    } finally {
      graphics.dispose();
    }
    return image;
  }

  /** Center of the marker painted in this color: the only place with a solid 5x5 square of it. */
  private static int dot(MoveListFrame frame, Color color) {
    BufferedImage image = paint(frame);
    int best = -1;
    int bestCount = 0;
    for (int x = 2; x < image.getWidth() - 2; x++) {
      for (int y = 2; y < image.getHeight() - 2; y++) {
        int count = 0;
        for (int dx = -2; dx <= 2; dx++) {
          for (int dy = -2; dy <= 2; dy++) {
            if (image.getRGB(x + dx, y + dy) == color.getRGB()) count++;
          }
        }
        if (count > bestCount) {
          bestCount = count;
          best = x;
        }
      }
    }
    assertTrue(bestCount >= 15, "marker not painted: " + color);
    return best;
  }
}
