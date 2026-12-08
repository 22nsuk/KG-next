package featurecat.lizzie.gui;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.Result;
import com.google.zxing.client.j2se.BufferedImageLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.remote.RemoteComputeConfig;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Frame;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridLayout;
import java.awt.RenderingHints;
import java.awt.datatransfer.StringSelection;
import java.awt.image.BufferedImage;
import java.io.File;
import java.net.URI;
import java.text.MessageFormat;
import java.util.Optional;
import javax.imageio.ImageIO;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

public class RemoteComputeDialog extends JDialog {
  private static final String CUSTOM_DEPLOYMENT_URL =
      "https://github.com/wimi321/katago-remote-one-click";

  private static Color BG_TOP() {
    return AppleStyleSupport.workspaceBackground();
  }

  private static Color CARD() {
    return AppleStyleSupport.workspaceSurface();
  }

  private static Color CARD_SOFT() {
    return AppleStyleSupport.workspaceBackground();
  }

  private static Color BORDER() {
    return AppleStyleSupport.workspaceBorder();
  }

  private static Color TEXT() {
    return AppleStyleSupport.dialogTextColor();
  }

  private static Color MUTED() {
    return AppleStyleSupport.workspaceMuted();
  }

  private static Color GREEN() {
    return AppleStyleSupport.workspaceAccent();
  }

  private static Color GOLD() {
    return AppleStyleSupport.workspaceMuted();
  }

  private static Color ERROR() {
    return AppleStyleSupport.workspaceError();
  }

  private final JLabel currentStatusLabel =
      new JLabel(text("RemoteCompute.current.local", "Currently using: Local engine"));
  private final JLabel statusLabel =
      new JLabel(text("RemoteCompute.chooseHint", "Choose a remote compute provider."));
  private final StatusDot statusDot = new StatusDot();
  private final JTextField linkCodeField = new JTextField();
  private final JButton importQrButton =
      secondaryButton(text("RemoteCompute.importQr", "Import QR code"));
  private final JButton useCustomButton =
      primaryButton(text("RemoteCompute.enableCustom", "Enable custom compute"));
  private final JButton localFromCustomButton =
      secondaryButton(text("RemoteCompute.backToLocal", "Switch to local engine"));
  private final JButton customDeploymentGuideButton =
      secondaryButton(text("RemoteCompute.deployGuide", "View one-click setup"));

  private boolean busy;
  private Timer engineSwitchMonitor;

  public RemoteComputeDialog(Frame owner) {
    super(owner, text("RemoteCompute.title", "Remote Compute"), false);
    setDefaultCloseOperation(DISPOSE_ON_CLOSE);
    setMinimumSize(new Dimension(900, 600));
    setPreferredSize(new Dimension(1120, 740));
    setContentPane(buildContent());
    AccessibilitySupport.installEscapeToClose(getRootPane(), this);
    initActions();
    configureAccessibility();
    loadState();
    pack();
    setLocationRelativeTo(owner);
    LizzieFrame.constrainWindowToAvailableWorkArea(this);
  }

  private JPanel buildContent() {
    RemoteRootPanel root = new RemoteRootPanel();
    root.setLayout(new BorderLayout(16, 16));
    root.setBorder(new EmptyBorder(20, 24, 16, 24));
    root.add(buildHeader(), BorderLayout.NORTH);
    root.add(buildCustomPage(), BorderLayout.CENTER);
    root.add(buildFooter(), BorderLayout.SOUTH);
    return root;
  }

  private JPanel buildHeader() {
    JPanel header = transparent(new BorderLayout(24, 0));
    JLabel title = new JLabel(text("RemoteCompute.title", "Remote Compute"));
    title.setForeground(TEXT());
    title.setFont(AppleStyleSupport.workspaceFont(Font.BOLD, 22F));
    header.add(title, BorderLayout.CENTER);
    return header;
  }

  static JPanel createTwoColumnPage(JPanel left, JPanel right) {
    JPanel page = transparent(new GridLayout(1, 2, 18, 0));
    page.add(left);
    page.add(right);
    return page;
  }

  private JPanel buildCustomPage() {
    return createTwoColumnPage(buildCustomConnectCard(), buildCustomActionCard());
  }

  private JPanel buildCustomConnectCard() {
    JPanel card =
        card(
            text("RemoteCompute.custom", "Custom Compute"),
            text(
                "RemoteCompute.customDescription",
                "Paste a KaTrain-compatible ws/wss link or import a QR code."));
    card.add(
        fieldRow(
            text("RemoteCompute.link", "Link"),
            linkCodeField,
            text("RemoteCompute.linkPlaceholder", "Paste a ws:// or wss:// link")));
    card.add(Box.createVerticalStrut(14));
    JPanel importRow = transparent(new FlowLayout(FlowLayout.LEFT, 10, 0));
    importRow.setAlignmentX(Component.LEFT_ALIGNMENT);
    importRow.add(importQrButton);
    JLabel hint =
        new JLabel(
            text(
                "RemoteCompute.qrHint",
                "Import a QR code image to read its remote link automatically."));
    hint.setForeground(MUTED());
    hint.setFont(AppleStyleSupport.workspaceFont(Font.BOLD, 13F));
    importRow.add(hint);
    card.add(importRow);
    card.add(Box.createVerticalStrut(22));
    card.add(
        infoBox(
            text("RemoteCompute.katrainCompatible", "KaTrain compatible"),
            text(
                "RemoteCompute.katrainDescription",
                "Accepts KaTrain KataGo Analysis WebSocket links over ws or wss.")));
    card.add(Box.createVerticalGlue());
    return card;
  }

  private JPanel buildCustomActionCard() {
    return createCustomActionCardLayout(
        useCustomButton,
        localFromCustomButton,
        createCustomDeploymentGuideCard(
            customDeploymentGuideButton,
            text("RemoteCompute.noLinkTitle", "No remote link yet?"),
            text(
                "RemoteCompute.noLinkDescription",
                "Run one command on a Linux NVIDIA GPU server to get a WSS link and QR code.")));
  }

  static JPanel createCustomActionCardLayout(
      JButton useButton, JButton localButton, JPanel deploymentCard) {
    JPanel card = compactActionCard(text("RemoteCompute.oneClickEnable", "One-click enable"));
    card.add(fullWidth(useButton, 48));
    card.add(Box.createVerticalStrut(6));
    card.add(fullWidth(localButton, 42));
    card.add(Box.createVerticalStrut(6));
    card.add(deploymentCard);
    card.add(Box.createVerticalGlue());
    return card;
  }

  private JPanel buildFooter() {
    JPanel footer = new RoundPanel(20, CARD(), BORDER());
    footer.setLayout(new BorderLayout(14, 0));
    footer.setBorder(new EmptyBorder(12, 18, 12, 18));
    footer.add(statusDot, BorderLayout.WEST);
    currentStatusLabel.setForeground(TEXT());
    currentStatusLabel.setFont(AppleStyleSupport.workspaceFont(Font.BOLD, 15F));
    footer.add(currentStatusLabel, BorderLayout.CENTER);
    statusLabel.setForeground(MUTED());
    statusLabel.setFont(AppleStyleSupport.workspaceFont(Font.BOLD, 13F));
    footer.add(statusLabel, BorderLayout.EAST);
    return footer;
  }

  private JPanel infoBox(String title, String body) {
    JPanel panel = new RoundPanel(22, CARD_SOFT(), BORDER());
    panel.setLayout(new BorderLayout(14, 0));
    panel.setBorder(new EmptyBorder(16, 16, 16, 16));
    panel.setAlignmentX(Component.LEFT_ALIGNMENT);
    JLabel icon = new JLabel("!");
    icon.setHorizontalAlignment(JLabel.CENTER);
    icon.setForeground(GOLD());
    icon.setFont(AppleStyleSupport.workspaceFont(Font.BOLD, 26F));
    panel.add(icon, BorderLayout.WEST);
    JLabel text = smallText("<html><b>" + title + "</b><br>" + body + "</html>");
    panel.add(text, BorderLayout.CENTER);
    return panel;
  }

  static JPanel createCustomDeploymentGuideCard(
      JButton guideButton, String titleText, String descriptionText) {
    JPanel panel = new RoundPanel(22, CARD_SOFT(), BORDER());
    panel.setLayout(new BorderLayout(12, 10));
    panel.setBorder(new EmptyBorder(14, 15, 14, 15));
    panel.setAlignmentX(Component.LEFT_ALIGNMENT);

    JPanel copy = transparent(new BorderLayout(12, 0));
    DeploymentGlyph glyph = new DeploymentGlyph();
    glyph.setName("customDeploymentGlyph");
    copy.add(glyph, BorderLayout.WEST);

    JPanel textPanel = transparent();
    textPanel.setLayout(new BoxLayout(textPanel, BoxLayout.Y_AXIS));
    JLabel title = new JLabel(titleText);
    title.setName("customDeploymentTitle");
    title.setForeground(TEXT());
    title.setFont(AppleStyleSupport.workspaceFont(Font.BOLD, 16F));
    title.setAlignmentX(Component.LEFT_ALIGNMENT);
    textPanel.add(title);
    textPanel.add(Box.createVerticalStrut(4));

    JTextArea description = new JTextArea(descriptionText, 2, 24);
    description.setName("customDeploymentDescription");
    description.setEditable(false);
    description.setFocusable(false);
    description.setOpaque(false);
    description.setLineWrap(true);
    description.setWrapStyleWord(true);
    description.setForeground(MUTED());
    description.setFont(AppleStyleSupport.workspaceFont(Font.BOLD, 12.5F));
    description.setBorder(null);
    description.setAlignmentX(Component.LEFT_ALIGNMENT);
    textPanel.add(description);
    copy.add(textPanel, BorderLayout.CENTER);
    panel.add(copy, BorderLayout.CENTER);

    guideButton.setName("customDeploymentAction");
    JPanel action = transparent(new BorderLayout());
    int actionHeight = Math.max(42, guideButton.getPreferredSize().height);
    action.setPreferredSize(new Dimension(0, actionHeight));
    action.setMinimumSize(new Dimension(0, actionHeight));
    action.add(guideButton, BorderLayout.CENTER);
    panel.add(action, BorderLayout.SOUTH);

    Dimension preferred = panel.getPreferredSize();
    int cardHeight = Math.max(122, preferred.height);
    panel.setPreferredSize(new Dimension(preferred.width, cardHeight));
    panel.setMinimumSize(new Dimension(0, cardHeight));
    panel.setMaximumSize(new Dimension(Integer.MAX_VALUE, cardHeight));
    return panel;
  }

  private void initActions() {
    linkCodeField
        .getDocument()
        .addDocumentListener(newChangeListener(this::updateCustomActionButtonState));
    importQrButton.addActionListener(e -> importQrCode());
    useCustomButton.addActionListener(e -> useCustomCompute());
    localFromCustomButton.addActionListener(e -> switchToLocalProvider());
    customDeploymentGuideButton.addActionListener(e -> openCustomDeploymentGuide());
  }

  private void loadState() {
    RemoteComputeConfig.State state = RemoteComputeConfig.load();
    linkCodeField.setText(state.customRemoteCode == null ? "" : state.customRemoteCode);
    updateCurrentStatus();
  }

  private void openCustomDeploymentGuide() {
    openExternalPage(
        CUSTOM_DEPLOYMENT_URL,
        text("RemoteCompute.status.deployGuideOpened", "One-click setup guide opened."),
        text(
            "RemoteCompute.status.deployGuideCopied",
            "Could not open a browser. The setup guide link was copied."),
        format(
            "RemoteCompute.deployGuideCopiedMessage",
            "Could not open a browser. The setup guide link was copied:\n{0}",
            CUSTOM_DEPLOYMENT_URL),
        text("RemoteCompute.deployGuideCopiedTitle", "Setup guide link copied"));
  }

  private void openExternalPage(
      String url,
      String openedStatus,
      String copiedStatus,
      String copiedMessage,
      String copiedTitle) {
    try {
      if (!Desktop.isDesktopSupported()
          || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
        throw new UnsupportedOperationException(
            text("RemoteCompute.error.browserUnsupported", "The system cannot open a browser."));
      }
      Desktop.getDesktop().browse(URI.create(url));
      updateStatus(openedStatus, true);
    } catch (Exception e) {
      ClipboardCopy.setContents(new StringSelection(url));
      updateStatus(copiedStatus, false);
      JOptionPane.showMessageDialog(
          this, copiedMessage, copiedTitle, JOptionPane.INFORMATION_MESSAGE);
    }
  }

  private void warmQuickAnalysisAfterRemoteSwitch() {
    if (Lizzie.frame != null) {
      Lizzie.frame.preloadQuickAnalysisEngineForKifuBrowsing();
    }
  }

  private void importQrCode() {
    JFileChooser chooser = new JFileChooser();
    chooser.setDialogTitle(
        text("RemoteCompute.qrChooserTitle", "Choose a custom compute QR code image"));
    int result = chooser.showOpenDialog(this);
    if (result != JFileChooser.APPROVE_OPTION) {
      return;
    }
    File file = chooser.getSelectedFile();
    try {
      BufferedImage image = ImageIO.read(file);
      if (image == null) {
        throw new IllegalArgumentException(
            text("RemoteCompute.error.invalidImage", "The selected file is not a valid image."));
      }
      BinaryBitmap bitmap =
          new BinaryBitmap(new HybridBinarizer(new BufferedImageLuminanceSource(image)));
      Result decoded = new MultiFormatReader().decode(bitmap);
      linkCodeField.setText(decoded.getText());
      updateStatus(text("RemoteCompute.status.qrRead", "Remote link read from the QR code."), true);
    } catch (Exception e) {
      String qrFailure =
          text(
              "RemoteCompute.error.qrNotRecognized",
              "No QR code was recognized. Copy and paste the ws/wss link manually.");
      updateStatus(qrFailure, false);
      JOptionPane.showMessageDialog(
          this,
          qrFailure + "\n\n" + e.getLocalizedMessage(),
          text("RemoteCompute.qrFailedTitle", "QR code recognition failed"),
          JOptionPane.WARNING_MESSAGE);
    }
  }

  private void useCustomCompute() {
    String code = RemoteComputeConfig.normalizeCustomWebSocketUrl(linkCodeField.getText());
    if (code.isEmpty()) {
      updateStatus(
          text(
              "RemoteCompute.error.linkRequired",
              "Enter a ws:// or wss:// link, or import a QR code."),
          false);
      return;
    }
    if (!RemoteComputeConfig.isCustomWebSocketUrl(code)) {
      updateStatus(
          text(
              "RemoteCompute.error.linkScheme",
              "The custom compute link must start with ws:// or wss://."),
          false);
      JOptionPane.showMessageDialog(
          this,
          text(
              "RemoteCompute.invalidLinkMessage",
              "Paste a KaTrain-compatible ws:// or wss:// remote engine link."),
          text("RemoteCompute.invalidLinkTitle", "Invalid custom compute link"),
          JOptionPane.WARNING_MESSAGE);
      return;
    }
    RemoteComputeConfig.State state = RemoteComputeConfig.load();
    state.provider = RemoteComputeConfig.PROVIDER_CUSTOM;
    state.customRemoteCode = code;
    RemoteComputeConfig.save(state);
    linkCodeField.setText(code);
    int index = RemoteComputeConfig.createOrUpdateCustomWebSocketEngine(true);
    switchPrimaryEngine(
        index,
        text("RemoteCompute.status.startingCustom", "Switching to custom compute..."),
        format(
            "RemoteCompute.status.customEnabled",
            "Custom compute enabled: {0}",
            RemoteComputeConfig.displayNameForCustomWebSocketUrl(code)),
        text(
            "RemoteCompute.error.engineSwitchFailed",
            "The engine switch did not complete. Finish the current game or other exclusive task and try again."),
        this::warmQuickAnalysisAfterRemoteSwitch);
    updateCurrentStatus();
  }

  private void switchToLocalProvider() {
    int localEngineIndex = RemoteComputeConfig.saveLocalProviderAndDefaultEngine();
    if (localEngineIndex >= 0 && Lizzie.engineManager != null) {
      switchPrimaryEngine(
          localEngineIndex,
          text("RemoteCompute.status.startingLocal", "Switching to the local engine..."),
          text(
              "RemoteCompute.status.localEnabled",
              "Switched to the local engine. It will remain selected next time."),
          text(
              "RemoteCompute.error.engineSwitchFailed",
              "The engine switch did not complete. Finish the current game or other exclusive task and try again."),
          this::warmQuickAnalysisAfterRemoteSwitch);
    } else {
      updateStatus(
          text(
              "RemoteCompute.error.localMissing",
              "No local engine was found. Add a local KataGo engine first."),
          false);
    }
    updateCurrentStatus();
  }

  private void switchPrimaryEngine(
      int engineIndex,
      String startingMessage,
      String successMessage,
      String failureMessage,
      Runnable afterActivation) {
    stopEngineSwitchMonitor();
    setBusy(true);
    updateStatus(startingMessage, true);
    Runnable submit =
        () -> {
          EngineManager manager = Lizzie.engineManager;
          if (manager == null
              || engineIndex < 0
              || engineIndex >= manager.engineList.size()) {
            finishEngineSwitch(false, failureMessage, null);
            return;
          }
          Leelaz target = manager.engineList.get(engineIndex);
          if (Lizzie.leelaz == target && target != null && target.isLoaded()) {
            finishEngineSwitch(true, successMessage, afterActivation);
            return;
          }
          Optional<EngineManager.EngineSwitchUiSnapshot> submitted =
              manager.switchEngineTrackedIfAvailable(engineIndex, true);
          if (submitted.isEmpty()) {
            finishEngineSwitch(false, failureMessage, null);
            return;
          }
          monitorEngineSwitch(
              manager,
              submitted.orElseThrow().token(),
              engineIndex,
              successMessage,
              failureMessage,
              afterActivation);
        };
    if (Lizzie.frame != null) {
      Lizzie.frame.runAfterAutomaticQuickAnalysisReleased(submit);
    } else {
      SwingUtilities.invokeLater(submit);
    }
  }

  private void monitorEngineSwitch(
      EngineManager manager,
      long token,
      int engineIndex,
      String successMessage,
      String failureMessage,
      Runnable afterActivation) {
    engineSwitchMonitor =
        new Timer(
            250,
            event -> {
              if (Lizzie.engineManager != manager) {
                finishEngineSwitch(false, failureMessage, null);
                return;
              }
              EngineManager.EngineSwitchUiSnapshot snapshot =
                  manager.engineSwitchUiSnapshot(true);
              if (snapshot.token() != token) {
                finishEngineSwitch(false, failureMessage, null);
                return;
              }
              if (snapshot.phase() == EngineManager.EngineSwitchUiPhase.ACTIVE
                  && snapshot.activeIndex() == engineIndex) {
                finishEngineSwitch(true, successMessage, afterActivation);
              } else if (snapshot.phase() == EngineManager.EngineSwitchUiPhase.FAILED) {
                String detail = snapshot.failureDetail().trim();
                finishEngineSwitch(
                    false,
                    detail.isEmpty() ? failureMessage : failureMessage + " " + detail,
                    null);
              }
            });
    engineSwitchMonitor.setInitialDelay(0);
    engineSwitchMonitor.start();
  }

  private void finishEngineSwitch(boolean success, String message, Runnable afterActivation) {
    stopEngineSwitchMonitor();
    setBusy(false);
    updateCurrentStatus();
    if (success && afterActivation != null) {
      afterActivation.run();
    }
    updateStatus(message, success);
  }

  private void stopEngineSwitchMonitor() {
    if (engineSwitchMonitor != null) {
      engineSwitchMonitor.stop();
      engineSwitchMonitor = null;
    }
  }

  @Override
  public void dispose() {
    stopEngineSwitchMonitor();
    super.dispose();
  }

  private void updateCurrentStatus() {
    RemoteComputeConfig.State state = RemoteComputeConfig.load();
    String activeProvider = activeProviderForStatus(Lizzie.leelaz, state);
    if (RemoteComputeConfig.PROVIDER_CUSTOM.equals(activeProvider)) {
      String fullName =
          RemoteComputeConfig.displayNameForCustomWebSocketUrl(state.customRemoteCode);
      currentStatusLabel.setText(
          text("RemoteCompute.current.custom", "Currently using: Custom compute"));
      currentStatusLabel.setToolTipText(
          format("RemoteCompute.currentValue", "Currently using: {0}", fullName));
      statusDot.setColor(GREEN());
    } else {
      currentStatusLabel.setText(
          text("RemoteCompute.current.local", "Currently using: Local engine"));
      currentStatusLabel.setToolTipText(
          text("RemoteCompute.current.local", "Currently using: Local engine"));
      statusDot.setColor(GREEN());
    }
    AccessibilitySupport.named(
        currentStatusLabel,
        text("RemoteCompute.currentStatus", "Current compute status"),
        currentStatusLabel.getToolTipText());
    updateCustomActionButtonState();
  }

  static String activeProviderForStatus(Leelaz engine, RemoteComputeConfig.State configuredState) {
    if (engine != null) {
      String command = engine.getEngineCommand();
      if (RemoteComputeConfig.isCustomWebSocketEngineCommand(command)) {
        return RemoteComputeConfig.PROVIDER_CUSTOM;
      }
      return RemoteComputeConfig.PROVIDER_LOCAL;
    }
    return configuredState == null || configuredState.provider == null
        ? RemoteComputeConfig.PROVIDER_LOCAL
        : configuredState.provider;
  }

  private void updateCustomActionButtonState() {
    RemoteComputeConfig.State state = RemoteComputeConfig.load();
    String code = RemoteComputeConfig.normalizeCustomWebSocketUrl(linkCodeField.getText());
    String savedCode = RemoteComputeConfig.normalizeCustomWebSocketUrl(state.customRemoteCode);
    boolean validCode = RemoteComputeConfig.isCustomWebSocketUrl(code);
    boolean usingCustom = RemoteComputeConfig.PROVIDER_CUSTOM.equals(state.provider);
    boolean sameCode = usingCustom && validCode && code.equals(savedCode);
    if (code.isEmpty()) {
      useCustomButton.setText(
          text("RemoteCompute.action.enterLink", "Enter a link to enable custom compute"));
      useCustomButton.setToolTipText(
          text(
              "RemoteCompute.action.enterLinkTip",
              "Paste a ws:// or wss:// link, or import a QR code."));
      useCustomButton.setEnabled(false);
    } else if (!validCode) {
      useCustomButton.setText(
          usingCustom
              ? text("RemoteCompute.action.validLinkToChange", "Enter a valid link to change")
              : text("RemoteCompute.action.validLinkToEnable", "Enter a valid link to enable"));
      useCustomButton.setToolTipText(
          text(
              "RemoteCompute.error.linkScheme",
              "The custom compute link must start with ws:// or wss://."));
      useCustomButton.setEnabled(false);
    } else if (sameCode) {
      useCustomButton.setText(text("RemoteCompute.action.customEnabled", "Custom compute enabled"));
      useCustomButton.setToolTipText(
          text(
              "RemoteCompute.action.alreadyEnabledTip",
              "This connection is active. Change the mode to enable a different one."));
      useCustomButton.setEnabled(false);
    } else if (usingCustom) {
      useCustomButton.setText(
          text("RemoteCompute.action.changeCustom", "Change custom compute link"));
      useCustomButton.setToolTipText(
          text(
              "RemoteCompute.action.changeCustomTip",
              "Switch the current engine to the new custom link."));
      useCustomButton.setEnabled(!busy);
    } else {
      useCustomButton.setText(text("RemoteCompute.enableCustom", "Enable custom compute"));
      useCustomButton.setToolTipText(
          text(
              "RemoteCompute.action.enableCustomTip",
              "Use this remote link as the current engine."));
      useCustomButton.setEnabled(!busy);
    }
    AccessibilitySupport.button(
        useCustomButton, useCustomButton.getText(), useCustomButton.getToolTipText());
  }

  private void updateStatus(String message, boolean ok) {
    String previous = statusLabel.getText();
    statusLabel.setText(message == null ? "" : message);
    statusLabel.setToolTipText(statusLabel.getText());
    statusLabel.setForeground(ok ? AppleStyleSupport.workspaceSuccess() : ERROR());
    statusDot.setColor(ok ? GREEN() : ERROR());
    updateStatusAccessibility(
        statusLabel,
        statusDot,
        text("RemoteCompute.connectionStatus", "Connection status"),
        text("RemoteCompute.connectionIndicator", "Connection indicator"),
        previous);
  }

  static void updateStatusAccessibility(
      JLabel statusLabel,
      JComponent statusIndicator,
      String statusName,
      String indicatorName,
      String previous) {
    String current = statusLabel == null ? "" : statusLabel.getText();
    AccessibilitySupport.named(statusLabel, statusName, current);
    AccessibilitySupport.named(statusIndicator, indicatorName, current);
    AccessibilitySupport.announce(statusLabel, previous, current);
  }

  private void setBusy(boolean busy) {
    this.busy = busy;
    linkCodeField.setEnabled(!busy);
    importQrButton.setEnabled(!busy);
    updateCustomActionButtonState();
    localFromCustomButton.setEnabled(!busy);
  }

  private void configureAccessibility() {
    AccessibilitySupport.button(importQrButton, importQrButton.getText(), importQrButton.getText());
    AccessibilitySupport.button(
        useCustomButton, useCustomButton.getText(), useCustomButton.getText());
    AccessibilitySupport.button(
        localFromCustomButton, localFromCustomButton.getText(), localFromCustomButton.getText());
    AccessibilitySupport.button(
        customDeploymentGuideButton,
        customDeploymentGuideButton.getText(),
        text(
            "RemoteCompute.deployGuideDescription",
            "Open the one-click setup guide for a Linux NVIDIA GPU server."));
    AccessibilitySupport.named(
        currentStatusLabel,
        text("RemoteCompute.currentStatus", "Current compute status"),
        currentStatusLabel.getText());
    AccessibilitySupport.named(
        statusLabel,
        text("RemoteCompute.connectionStatus", "Connection status"),
        statusLabel.getText());
    AccessibilitySupport.named(
        statusDot,
        text("RemoteCompute.connectionIndicator", "Connection indicator"),
        statusLabel.getText());
  }

  private static DocumentListener newChangeListener(Runnable action) {
    return new DocumentListener() {
      @Override
      public void insertUpdate(DocumentEvent e) {
        action.run();
      }

      @Override
      public void removeUpdate(DocumentEvent e) {
        action.run();
      }

      @Override
      public void changedUpdate(DocumentEvent e) {
        action.run();
      }
    };
  }

  private JPanel card(String title, String subtitle) {
    JPanel card = new RoundPanel(30, CARD(), BORDER());
    card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
    card.setBorder(new EmptyBorder(16, 16, 16, 16));
    JLabel titleLabel = new JLabel(title);
    titleLabel.setForeground(TEXT());
    titleLabel.setFont(AppleStyleSupport.workspaceFont(Font.BOLD, 18F));
    titleLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
    card.add(titleLabel);
    if (subtitle != null && !subtitle.trim().isEmpty()) {
      card.add(Box.createVerticalStrut(8));
      JLabel subtitleLabel = smallText("<html>" + subtitle + "</html>");
      subtitleLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
      card.add(subtitleLabel);
      card.add(Box.createVerticalStrut(24));
    } else {
      card.add(Box.createVerticalStrut(20));
    }
    return card;
  }

  private static JPanel compactActionCard(String title) {
    JPanel card = new RoundPanel(30, CARD(), BORDER());
    card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
    card.setBorder(new EmptyBorder(16, 16, 16, 16));
    JLabel titleLabel = new JLabel(title);
    titleLabel.setForeground(TEXT());
    titleLabel.setFont(AppleStyleSupport.workspaceFont(Font.BOLD, 18F));
    titleLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
    card.add(titleLabel);
    card.add(Box.createVerticalStrut(10));
    return card;
  }

  private JPanel fieldRow(String label, JTextField field, String placeholder) {
    styleTextField(field);
    field.putClientProperty("placeholder", placeholder);
    JPanel row = transparent(new BorderLayout(12, 0));
    row.setAlignmentX(Component.LEFT_ALIGNMENT);
    row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 48));
    JLabel labelView = new JLabel(label);
    labelView.setForeground(MUTED());
    labelView.setFont(AppleStyleSupport.workspaceFont(Font.BOLD, 14F));
    labelView.setPreferredSize(
        new Dimension(Math.max(58, Math.min(128, labelView.getPreferredSize().width + 10)), 44));
    AccessibilitySupport.labelFor(labelView, field, placeholder);
    row.add(labelView, BorderLayout.WEST);
    row.add(field, BorderLayout.CENTER);
    return row;
  }

  private void styleTextField(JTextField field) {
    field.setForeground(TEXT());
    field.setCaretColor(TEXT());
    field.setBackground(CARD());
    field.setBorder(
        BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(BORDER()), new EmptyBorder(10, 12, 10, 12)));
    field.setFont(AppleStyleSupport.workspaceFont(Font.BOLD, 14F));
  }

  private JLabel smallText(String text) {
    JLabel label = new JLabel(text);
    label.setForeground(MUTED());
    label.setFont(AppleStyleSupport.workspaceFont(Font.BOLD, 14F));
    return label;
  }

  private JButton primaryButton(String text) {
    return new RoundedButton(text, new Color(15, 118, 110), new Color(12, 98, 92), Color.WHITE, 12);
  }

  private JButton secondaryButton(String text) {
    return new RoundedButton(text, CARD(), BORDER(), TEXT(), 16);
  }

  private static Component fullWidth(JComponent component, int height) {
    JPanel wrapper = transparent(new BorderLayout());
    wrapper.setAlignmentX(Component.LEFT_ALIGNMENT);
    wrapper.setMaximumSize(new Dimension(Integer.MAX_VALUE, height));
    wrapper.add(component, BorderLayout.CENTER);
    return wrapper;
  }

  private static JPanel transparent() {
    return transparent(new FlowLayout());
  }

  private static JPanel transparent(java.awt.LayoutManager layout) {
    JPanel panel = new JPanel(layout);
    panel.setOpaque(false);
    return panel;
  }

  private static String text(String key, String fallback) {
    try {
      if (Lizzie.resourceBundle != null && Lizzie.resourceBundle.containsKey(key)) {
        return Lizzie.resourceBundle.getString(key);
      }
    } catch (Exception error) {
    }
    return fallback;
  }

  private static String format(String key, String fallback, Object... arguments) {
    return MessageFormat.format(text(key, fallback), arguments);
  }

  private static final class RemoteRootPanel extends JPanel {
    RemoteRootPanel() {
      setOpaque(false);
    }

    @Override
    protected void paintComponent(Graphics g) {
      Graphics2D g2 = (Graphics2D) g.create();
      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g2.setColor(BG_TOP());
      g2.fillRect(0, 0, getWidth(), getHeight());
      g2.dispose();
      super.paintComponent(g);
    }
  }

  private static final class RoundPanel extends JPanel {
    private final int arc;
    private final Color fill;
    private final Color border;

    RoundPanel(int arc, Color fill, Color border) {
      this.arc = Math.min(12, arc);
      this.fill = fill;
      this.border = border;
      setOpaque(false);
    }

    @Override
    protected void paintComponent(Graphics g) {
      Graphics2D g2 = (Graphics2D) g.create();
      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g2.setColor(fill);
      g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, arc, arc);
      g2.setColor(border);
      g2.setStroke(new BasicStroke(1.2F));
      g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, arc, arc);
      g2.dispose();
      super.paintComponent(g);
    }
  }

  static class RoundedButton extends JButton {
    private final Color fill;
    private final Color border;
    private final int arc;

    RoundedButton(String text, Color fill, Color border, Color foreground, int arc) {
      super(text);
      this.fill = fill;
      this.border = border;
      this.arc = Math.min(12, arc);
      setForeground(foreground);
      setBorder(new EmptyBorder(11, 20, 11, 20));
      setBorderPainted(false);
      setContentAreaFilled(false);
      setFocusPainted(false);
      setOpaque(false);
      setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
      setFont(getFont().deriveFont(Font.BOLD, 15F));
    }

    @Override
    protected void paintComponent(Graphics g) {
      Graphics2D g2 = (Graphics2D) g.create();
      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      Color paint = isEnabled() ? fill : CARD_SOFT();
      if (isEnabled() && getModel().isPressed()) {
        paint = paint.darker();
      } else if (isEnabled() && getModel().isRollover()) {
        paint =
            new Color(
                Math.min(255, paint.getRed() + 8),
                Math.min(255, paint.getGreen() + 8),
                Math.min(255, paint.getBlue() + 8));
      }
      g2.setColor(paint);
      g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, arc, arc);
      g2.setColor(isEnabled() ? border : BORDER());
      g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, arc, arc);
      g2.dispose();
      super.paintComponent(g);
    }
  }

  private static final class DeploymentGlyph extends JComponent {
    @Override
    public Dimension getPreferredSize() {
      return new Dimension(44, 44);
    }

    @Override
    protected void paintComponent(Graphics g) {
      Graphics2D g2 = (Graphics2D) g.create();
      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g2.setColor(new Color(43, 139, 90, 30));
      g2.fillOval(0, 0, getWidth(), getHeight());
      g2.setColor(GREEN());
      g2.setStroke(new BasicStroke(2F, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
      int left = 9;
      int right = getWidth() - 9;
      g2.drawRoundRect(left, 10, right - left, 9, 4, 4);
      g2.drawRoundRect(left, 25, right - left, 9, 4, 4);
      g2.fillOval(left + 4, 13, 3, 3);
      g2.fillOval(left + 4, 28, 3, 3);
      g2.setColor(GOLD());
      g2.drawLine(right - 8, 15, right - 3, 15);
      g2.drawLine(right - 8, 30, right - 3, 30);
      g2.dispose();
    }
  }

  private static final class StatusDot extends JComponent {
    private Color color = GREEN();

    void setColor(Color color) {
      this.color = color;
      repaint();
    }

    @Override
    public Dimension getPreferredSize() {
      return new Dimension(18, 18);
    }

    @Override
    protected void paintComponent(Graphics g) {
      Graphics2D g2 = (Graphics2D) g.create();
      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      int size = Math.min(getWidth(), getHeight()) - 4;
      g2.setColor(new Color(color.getRed(), color.getGreen(), color.getBlue(), 45));
      g2.fillOval((getWidth() - size) / 2 - 3, (getHeight() - size) / 2 - 3, size + 6, size + 6);
      g2.setColor(color);
      g2.fillOval((getWidth() - size) / 2, (getHeight() - size) / 2, size, size);
      g2.dispose();
    }
  }
}
