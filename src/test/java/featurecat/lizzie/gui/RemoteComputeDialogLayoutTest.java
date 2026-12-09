package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.remote.RemoteComputeConfig;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.util.concurrent.atomic.AtomicReference;
import javax.accessibility.AccessibleContext;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import org.junit.jupiter.api.Test;

class RemoteComputeDialogLayoutTest {
  @Test
  void currentProviderStatusUsesTheActiveEngineInsteadOfSavedPreference() throws Exception {
    RemoteComputeConfig.State state = new RemoteComputeConfig.State();
    state.provider = RemoteComputeConfig.PROVIDER_LOCAL;
    Leelaz activeCustom = new Leelaz(RemoteComputeConfig.COMMAND_CUSTOM_WS);

    assertEquals(
        RemoteComputeConfig.PROVIDER_CUSTOM,
        RemoteComputeDialog.activeProviderForStatus(activeCustom, state));

    state.provider = RemoteComputeConfig.PROVIDER_CUSTOM;
    Leelaz activeLocal = new Leelaz("katago analysis -config analysis.cfg");
    assertEquals(
        RemoteComputeConfig.PROVIDER_LOCAL,
        RemoteComputeDialog.activeProviderForStatus(activeLocal, state));
  }

  @Test
  void remoteComputePagesKeepBothColumnsUsableAtWindowsHighDpi() {
    JPanel left = new JPanel();
    JPanel right = new JPanel();
    JPanel page = RemoteComputeDialog.createTwoColumnPage(left, right);

    page.setSize(900, 520);
    page.doLayout();

    assertEquals(left.getWidth(), right.getWidth());
    assertEquals(18, right.getX() - left.getWidth());
    assertTrue(left.getWidth() >= 400);
    assertEquals(520, left.getHeight());
    assertEquals(520, right.getHeight());
  }

  @Test
  void customDeploymentCardKeepsTheOneClickPathVisible() {
    JButton button = new JButton("View one-click setup");
    JPanel card =
        RemoteComputeDialog.createCustomDeploymentGuideCard(
            button,
            "No remote link yet?",
            "Run one command on a Linux NVIDIA GPU server to get a WSS link and QR code.");

    assertTrue(card.getPreferredSize().height >= 122);
    assertEquals(card.getPreferredSize().height, card.getMaximumSize().height);

    card.setSize(430, card.getPreferredSize().height);
    layoutTree(card);

    assertWithinParent(findByName(card, "customDeploymentGlyph"));
    assertWithinParent(findByName(card, "customDeploymentTitle"));
    assertWithinParent(findByName(card, "customDeploymentDescription"));
    Component action = findByName(card, "customDeploymentAction");
    assertWithinParent(action);
    assertTrue(action.getHeight() >= 42);
  }

  @Test
  void customDeploymentCardAdaptsToLargeWindowsFontsWithoutClipping() {
    JButton button = new JButton("View one-click setup for remote compute");
    button.setFont(button.getFont().deriveFont(22F));
    JPanel card =
        RemoteComputeDialog.createCustomDeploymentGuideCard(
            button,
            "No remote link yet?",
            "Run one command on a Linux NVIDIA GPU server to get a WSS link and QR code.");

    card.setSize(520, card.getPreferredSize().height);
    layoutTree(card);

    assertWithinParent(findByName(card, "customDeploymentTitle"));
    assertWithinParent(findByName(card, "customDeploymentDescription"));
    assertWithinParent(findByName(card, "customDeploymentAction"));
  }

  @Test
  void customActionCardFitsConstrainedWindowsWorkAreaWithoutClippingDeploymentGuide() {
    JButton useButton = new JButton("Enable custom compute");
    useButton.setName("enableCustom");
    JButton localButton = new JButton("Switch to local engine");
    localButton.setName("switchCustomToLocal");
    JButton guideButton = new JButton("View one-click setup");
    JPanel deploymentCard =
        RemoteComputeDialog.createCustomDeploymentGuideCard(
            guideButton,
            "No remote link yet?",
            "Run one command on a Linux NVIDIA GPU server to get a WSS link and QR code.");
    JPanel card =
        RemoteComputeDialog.createCustomActionCardLayout(
            useButton, localButton, deploymentCard);

    Dimension usePreferred = useButton.getPreferredSize();
    Dimension localPreferred = localButton.getPreferredSize();
    card.setSize(520, 417);
    layoutTree(card);

    assertWithinParent(useButton);
    assertWithinParent(localButton);
    assertWithinParent(deploymentCard);
    assertWithinParent(findByName(card, "customDeploymentTitle"));
    assertWithinParent(findByName(card, "customDeploymentDescription"));
    assertWithinParent(findByName(card, "customDeploymentAction"));
    assertTrue(useButton.getHeight() >= usePreferred.height);
    assertTrue(localButton.getHeight() >= localPreferred.height);
  }

  @Test
  void statusChangesRemainAvailableAfterTheLiveAnnouncement() {
    JLabel status = new JLabel("Custom compute enabled");
    JPanel indicator = new JPanel();
    AtomicReference<Object> announcedValue = new AtomicReference<>();
    status
        .getAccessibleContext()
        .addPropertyChangeListener(
            event -> {
              if (AccessibleContext.ACCESSIBLE_VISIBLE_DATA_PROPERTY.equals(
                  event.getPropertyName())) {
                announcedValue.set(event.getNewValue());
              }
            });

    RemoteComputeDialog.updateStatusAccessibility(
        status,
        indicator,
        "Connection status",
        "Connection indicator",
        "Connecting to custom compute");

    assertEquals("Connection status", status.getAccessibleContext().getAccessibleName());
    assertEquals(
        "Custom compute enabled", status.getAccessibleContext().getAccessibleDescription());
    assertEquals(
        "Custom compute enabled", indicator.getAccessibleContext().getAccessibleDescription());
    assertEquals("Custom compute enabled", announcedValue.get());
  }

  private static void layoutTree(Container container) {
    container.doLayout();
    for (Component child : container.getComponents()) {
      if (child instanceof Container) {
        layoutTree((Container) child);
      }
    }
  }

  private static Component findByName(Container container, String name) {
    for (Component child : container.getComponents()) {
      if (name.equals(child.getName())) {
        return child;
      }
      if (child instanceof Container) {
        Component match = findByName((Container) child, name);
        if (match != null) {
          return match;
        }
      }
    }
    return null;
  }

  private static void assertWithinParent(Component component) {
    assertNotNull(component);
    assertTrue(component.getX() >= 0);
    assertTrue(component.getY() >= 0);
    assertTrue(component.getX() + component.getWidth() <= component.getParent().getWidth());
    assertTrue(component.getY() + component.getHeight() <= component.getParent().getHeight());
  }
}
