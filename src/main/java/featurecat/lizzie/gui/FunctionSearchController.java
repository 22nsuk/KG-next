package featurecat.lizzie.gui;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.search.FunctionCatalog;
import featurecat.lizzie.search.FunctionSearch;
import featurecat.lizzie.util.NetworkProxy;
import java.awt.Component;
import java.awt.Dialog;
import java.awt.KeyEventDispatcher;
import java.awt.KeyboardFocusManager;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;

/** Main-window owner for search, shortcut isolation, and the final navigation admission. */
final class FunctionSearchController implements KeyEventDispatcher {
  private static final long FOCUS_RETURN_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(1);
  private static final int CHECKS_AFTER_LIMIT = 5;

  private final LizzieFrame owner;
  private final int shortcutMask = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
  private final int shortcutModifierKey =
      shortcutMask == InputEvent.META_DOWN_MASK ? KeyEvent.VK_META : KeyEvent.VK_CONTROL;
  private final Set<Integer> swallowedKeys = new HashSet<>();
  // The key whose further presses may be auto-repeat: the latest pressed key that repeats.
  private int repeatingKey = KeyEvent.VK_UNDEFINED;
  // Key locations, because the left and right modifier can be held at the same time.
  private final Set<Integer> heldShortcutModifiers = new HashSet<>();
  private FunctionSearch index;
  private FunctionSearchDialog dialog;
  private boolean openQueued;
  private javax.swing.JComponent highlightedTarget;
  private javax.swing.border.Border originalTargetBorder;
  private javax.swing.Timer highlightTimer;
  private javax.swing.Timer focusRestoreTimer;
  private long focusRestoreGeneration;
  private javax.swing.Timer pendingActivation;

  FunctionSearchController(LizzieFrame owner) {
    this.owner = owner;
    KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(this);
    owner.addWindowListener(
        new WindowAdapter() {
          @Override
          public void windowClosed(WindowEvent event) {
            openQueued = false;
            cancelFocusRestore();
            cancelPendingActivation();
            clearHighlight();
            if (dialog != null) dialog.dispose();
            swallowedKeys.clear();
            heldShortcutModifiers.clear();
            KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .removeKeyEventDispatcher(FunctionSearchController.this);
          }
        });
  }

  void open() {
    cancelFocusRestore();
    cancelPendingActivation();
    long focusGeneration = focusRestoreGeneration;
    if (!owner.isDisplayable()) return;
    if (dialog != null && dialog.isShowing()) {
      dialog.toFront();
      return;
    }
    if (hasOtherModal()) return;
    KeyboardFocusManager manager = KeyboardFocusManager.getCurrentKeyboardFocusManager();
    Component previousFocus = manager.getFocusOwner();
    Window anchor = manager.getFocusedWindow();
    if (anchor == null || (anchor != owner && anchor != owner.independentMainBoard)) anchor = owner;
    if (index == null) index = new FunctionSearch();
    FunctionSearchDialog current = new FunctionSearchDialog(owner, anchor, index, this);
    dialog = current;
    current.setVisible(true);
    // setVisible returns only after the application's modal block has ended.
    String selected = current.selectedTarget();
    // A search opened before this call returned has taken its place, selection and focus included.
    if (dialog != current) return;
    dialog = null;
    if (selected != null && owner.isDisplayable()) {
      activateAfterFocusReturns(selected, anchor, previousFocus);
    } else if (owner.isDisplayable()) {
      restoreFocus(previousFocus, anchor, focusGeneration);
    }
  }

  /**
   * Closing the search gives the focus back to its window, and Java then restores the focus owner
   * inside it. A target opened before that has finished loses its own focus to that restore.
   */
  private void activateAfterFocusReturns(
      String id, Window anchor, Component previousFocus) {
    cancelPendingActivation();
    long start = System.nanoTime();
    int[] checksAfterLimit = {0};
    pendingActivation =
        new javax.swing.Timer(
            20,
            event -> {
              if (event.getSource() != pendingActivation) return;
              // The window may never get the focus, for example behind another application.
              // After a long pause the focus events can still be waiting behind this one, so the
              // limit alone does not tell that they will not come.
              if (!focusReturned(anchor, previousFocus)
                  && (System.nanoTime() - start < FOCUS_RETURN_LIMIT_NANOS
                      || ++checksAfterLimit[0] < CHECKS_AFTER_LIMIT)) return;
              cancelPendingActivation();
              if (!owner.isDisplayable()) return;
              String reason = activate(id, anchor);
              if (reason != null)
                javax.swing.JOptionPane.showMessageDialog(
                    owner,
                    Lizzie.resourceBundle.getString(reason),
                    Lizzie.resourceBundle.getString("FunctionSearch.title"),
                    javax.swing.JOptionPane.INFORMATION_MESSAGE);
            });
    pendingActivation.start();
  }

  /** The focus is back where it was before the search, or at another component of the window. */
  private static boolean focusReturned(Window window, Component previousFocus) {
    Component focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
    return window.isFocused()
        && focus != null
        && (focus == previousFocus || SwingUtilities.getWindowAncestor(focus) == window);
  }

  private void cancelPendingActivation() {
    if (pendingActivation != null) pendingActivation.stop();
    pendingActivation = null;
  }

  private void restoreFocus(Component previousFocus, Window anchor, long generation) {
    if (!owner.isDisplayable() || generation != focusRestoreGeneration) return;
    Window targetWindow = anchor != null && anchor.isShowing() ? anchor : owner;
    Component target =
        previousFocus != null
                && !(previousFocus instanceof Window)
                && previousFocus.isShowing()
                && previousFocus.isFocusable()
                && SwingUtilities.getWindowAncestor(previousFocus) == targetWindow
            ? previousFocus
            : targetWindow == owner ? owner.mainPanel : targetWindow;
    targetWindow.toFront();
    // Ask for the target itself. The window is focusable too, so a request for the window can take
    // the focus back from the target after the activation has already restored it.
    target.requestFocus();
    int[] attempts = {0};
    focusRestoreTimer =
        new javax.swing.Timer(
            50,
            event -> {
              javax.swing.Timer timer = (javax.swing.Timer) event.getSource();
              if (generation != focusRestoreGeneration) {
                timer.stop();
                return;
              }
              if (++attempts[0] > 40
                  || !owner.isDisplayable()
                  || !target.isShowing()
                  || (dialog != null && dialog.isShowing())
                  || hasOtherModal()
                  || target.isFocusOwner()) {
                cancelFocusRestore();
                return;
              }
              if (!targetWindow.isFocused()) return;
              Component current =
                  KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
              // Do not take focus back after the user has already selected another control.
              if (current != null && !(current instanceof Window) && current.isShowing()) {
                cancelFocusRestore();
                return;
              }
              target.requestFocusInWindow();
            });
    focusRestoreTimer.start();
  }

  private void cancelFocusRestore() {
    focusRestoreGeneration++;
    if (focusRestoreTimer != null) focusRestoreTimer.stop();
    focusRestoreTimer = null;
  }

  String unavailableReason(String id) {
    if (!owner.isDisplayable()) return "FunctionSearch.unavailable.application";
    if (hasOtherModal()) return "FunctionSearch.unavailable.modal";
    FunctionCatalog.Entry entry = FunctionCatalog.entry(id);
    if (entry == null) return "FunctionSearch.unavailable.targetMissing";
    if (entry.targetType() == FunctionCatalog.TargetType.CONTEXT) return null;
    String reason = owner.functionEntryUnavailableReason(id);
    if (reason != null) return reason;
    if (entry.targetType() != FunctionCatalog.TargetType.ACTION) return null;
    javax.swing.JComponent control = currentActionTarget(id);
    return control instanceof javax.swing.AbstractButton target && !target.isEnabled()
        ? "FunctionSearch.unavailable.context"
        : null;
  }

  private javax.swing.JComponent currentActionTarget(String id) {
    java.util.List<javax.swing.JMenuItem> path = LizzieFrame.menu.refreshFunctionPath(id);
    javax.swing.JComponent control =
        path != null && !path.isEmpty()
            ? path.get(path.size() - 1)
            : owner.toolbar.functionTarget(id);
    return control != null ? control : LizzieFrame.menu.topFunctionTarget(id);
  }

  String dependencyReason(String id) {
    return switch (id) {
      case "config.proxy.manual-address" ->
          NetworkProxy.MODE_MANUAL.equals(
                  Lizzie.config.uiConfig.optString(
                      NetworkProxy.KEY_PROXY_MODE, NetworkProxy.DEFAULT_MODE))
              ? null
              : "FunctionSearch.dependency.manualProxy";
      case "config.play.comment-panel" ->
          Lizzie.config.isCommentPanelAutoHiddenByMode()
              ? "FunctionSearch.dependency.commentPanel"
              : null;
      case "config.theme.background-image",
          "config.theme.board-image",
          "config.theme.black-stone-image",
          "config.theme.white-stone-image" ->
          "FunctionSearch.dependency.themeImage";
      default -> null;
    };
  }

  String activate(String id) {
    return activate(id, owner);
  }

  String activate(String id, Window sourceBoard) {
    if (!SwingUtilities.isEventDispatchThread()) {
      throw new IllegalStateException("Function navigation requires the EDT");
    }
    cancelFocusRestore();
    String reason = unavailableReason(id);
    clearHighlight();
    if (reason != null) return reason;
    FunctionCatalog.Entry entry = FunctionCatalog.entry(id);
    if (entry.targetType() == FunctionCatalog.TargetType.CONTEXT) {
      return navigateBoard(entry, sourceBoard);
    }
    if (FunctionCatalog.configSettingTarget(id) != null) {
      if (!owner.openConfigDialog2AtSetting(id)) return "FunctionSearch.unavailable.targetMissing";
      return null;
    }
    switch (id) {
      case "weights.download" -> owner.openKataGoWeightDownload();
      case "engine.acceleration" -> owner.openKataGoAcceleration();
      case "game.komi" -> owner.editGameKomi();
      case "engine.rules" -> owner.setRulesAtEditor();
      case "game.ai-coach" -> owner.handleAiCoachToolbarAction();
      default -> {
        if (entry.targetType() == FunctionCatalog.TargetType.SETTING
            || entry.targetType() == FunctionCatalog.TargetType.NAVIGATION) {
          if (LizzieFrame.menu.functionPath(id) != null) {
            if (!LizzieFrame.menu.locateFunction(id))
              return "FunctionSearch.unavailable.targetMissing";
          } else if (owner.toolbar.functionTarget(id) != null) {
            if (!owner.toolbar.locateFunction(id)) return "FunctionSearch.unavailable.toolbar";
            highlight(owner.toolbar.functionTarget(id));
          } else {
            if (!LizzieFrame.menu.locateTopFunction(id))
              return "FunctionSearch.unavailable.toolbar";
            highlight(LizzieFrame.menu.topFunctionTarget(id));
          }
        } else {
          java.util.List<javax.swing.JMenuItem> path = LizzieFrame.menu.refreshFunctionPath(id);
          javax.swing.JComponent control =
              path != null && !path.isEmpty()
                  ? path.get(path.size() - 1)
                  : owner.toolbar.functionTarget(id);
          if (control == null) control = LizzieFrame.menu.topFunctionTarget(id);
          if (!(control instanceof javax.swing.AbstractButton target))
            return "FunctionSearch.unavailable.targetMissing";
          reason = unavailableReason(id);
          if (reason != null) return reason;
          if (!target.isEnabled()) return "FunctionSearch.unavailable.context";
          target.doClick(0);
        }
      }
    }
    return null;
  }

  private void highlight(javax.swing.JComponent target) {
    clearHighlight();
    if (target == null || !target.isShowing()) return;
    highlightedTarget = target;
    originalTargetBorder = target.getBorder();
    target.setBorder(
        javax.swing.BorderFactory.createCompoundBorder(
            javax.swing.BorderFactory.createLineBorder(new java.awt.Color(185, 156, 93), 2),
            originalTargetBorder));
    highlightTimer = new javax.swing.Timer(2400, event -> clearHighlight());
    highlightTimer.setRepeats(false);
    highlightTimer.start();
  }

  private void clearHighlight() {
    if (highlightTimer != null) highlightTimer.stop();
    highlightTimer = null;
    if (highlightedTarget != null) {
      highlightedTarget.setBorder(originalTargetBorder);
      highlightedTarget.repaint();
    }
    highlightedTarget = null;
    originalTargetBorder = null;
  }

  private String navigateBoard(FunctionCatalog.Entry entry, Window sourceBoard) {
    Window target = sourceBoard;
    if (target == owner && Lizzie.config.isFloatBoardMode()) target = owner.independentMainBoard;
    if (target == null
        || (target != owner && target != owner.independentMainBoard)
        || !target.isShowing()) return "FunctionSearch.unavailable.board";
    String boardName =
        Lizzie.resourceBundle.getString(
            target == owner ? "FunctionSearch.path.board" : "IndependentMainBoard.title");
    String path =
        entry.pathKeys().stream()
            .map(
                key ->
                    "FunctionSearch.path.board".equals(key)
                        ? boardName
                        : Lizzie.resourceBundle.getString(key))
            .collect(java.util.stream.Collectors.joining(" → "));
    javax.swing.JOptionPane.showMessageDialog(
        target,
        String.format(
            Lizzie.resourceBundle.getString("FunctionSearch.navigate.board"), boardName, path),
        Lizzie.resourceBundle.getString(entry.titleKey()),
        javax.swing.JOptionPane.INFORMATION_MESSAGE);
    if (target.isShowing()) {
      target.toFront();
      if (target == owner) owner.mainPanel.requestFocusInWindow();
      else target.requestFocus();
    }
    return null;
  }

  private boolean hasOtherModal() {
    for (Window window : Window.getWindows()) {
      if (window instanceof Dialog other
          && other.isShowing()
          && other.isModal()
          && window != dialog) return true;
    }
    return false;
  }

  /**
   * A release can be lost while the focus moves between windows. Without this, the key would stay
   * swallowed and its next real press would be mistaken for auto-repeat.
   */
  private void forgetLostRelease(int pressedKey) {
    switch (pressedKey) {
      case KeyEvent.VK_CONTROL,
          KeyEvent.VK_SHIFT,
          KeyEvent.VK_ALT,
          KeyEvent.VK_ALT_GRAPH,
          KeyEvent.VK_META,
          KeyEvent.VK_WINDOWS,
          KeyEvent.VK_CAPS_LOCK,
          KeyEvent.VK_NUM_LOCK,
          KeyEvent.VK_SCROLL_LOCK,
          KeyEvent.VK_KANA_LOCK,
          KeyEvent.VK_UNDEFINED -> {
        // These do not repeat on X11 (or are unknown), so an earlier held key goes on repeating and
        // must stay swallowed.
      }
      default -> {
        if (pressedKey != repeatingKey) swallowedKeys.remove(pressedKey);
        repeatingKey = pressedKey;
      }
    }
  }

  /** Only a modifier that goes from released to pressed starts a new shortcut. */
  private void trackShortcutModifier(KeyEvent event) {
    if (event.getKeyCode() != shortcutModifierKey) {
      // Corrects a lost modifier release. The modifier's own events cannot tell: on X11 they report
      // no modifier while the other one is held.
      if ((event.getModifiersEx() & shortcutMask) == 0) heldShortcutModifiers.clear();
      return;
    }
    int location = event.getKeyLocation();
    boolean tracked = heldShortcutModifiers.remove(location);
    if (event.getID() != KeyEvent.KEY_PRESSED) {
      // macOS reports the two keys as one: a press for the first and a release for the last. A
      // release at a location that was never pressed therefore means that both are up.
      if (!tracked) heldShortcutModifiers.clear();
      return;
    }
    if (heldShortcutModifiers.isEmpty() && repeatingKey == KeyEvent.VK_K) {
      repeatingKey = KeyEvent.VK_UNDEFINED;
    }
    heldShortcutModifiers.add(location);
  }

  @Override
  public boolean dispatchKeyEvent(KeyEvent event) {
    if (event.getID() == KeyEvent.KEY_PRESSED && (dialog == null || !dialog.isShowing())) {
      cancelFocusRestore();
    }
    int key = event.getKeyCode();
    trackShortcutModifier(event);
    if (event.getID() == KeyEvent.KEY_PRESSED) forgetLostRelease(key);
    if (event.getID() == KeyEvent.KEY_RELEASED && swallowedKeys.remove(key)) {
      // Let an open search finish its own Enter handling, but never deliver this release
      // to the board or to the target opened after the modal loop exits.
      if (dialog != null && dialog.isShowing()) return false;
      event.consume();
      return true;
    }
    Component source = event.getComponent();
    Window window =
        source instanceof Window
            ? (Window) source
            : source == null ? null : SwingUtilities.getWindowAncestor(source);
    if (dialog != null && dialog.isShowing()) {
      if (window == dialog && event.getID() == KeyEvent.KEY_PRESSED) swallowedKeys.add(key);
      return false;
    }
    if (event.getID() == KeyEvent.KEY_PRESSED && swallowedKeys.contains(key)) {
      event.consume();
      return true;
    }
    if (event.getID() != KeyEvent.KEY_PRESSED
        || key != KeyEvent.VK_K
        || event.getModifiersEx() != shortcutMask
        || (window != owner && window != owner.independentMainBoard)
        || source instanceof JTextComponent
        || hasOtherModal()) return false;
    swallowedKeys.add(key);
    event.consume();
    if (!openQueued) {
      openQueued = true;
      SwingUtilities.invokeLater(
          () -> {
            if (!openQueued) return;
            openQueued = false;
            open();
          });
    }
    return true;
  }
}
