package featurecat.lizzie.gui;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFormattedTextField;
import javax.swing.JTextField;

/** The window of the AI's times for a test without a screen. */
public final class AiTimesWindow {
  private AiTimesWindow() {}

  /**
   * What the button of the window does with these limits, 2 seconds for an ordinary game and the
   * clock that the engine has of its own.
   */
  public static boolean confirm(String time, String total, String first) throws Exception {
    SetAiTimes window = allocate(SetAiTimes.class);
    window.chkUseNormal = new JCheckBox();
    window.chkUseAdvTime = new JCheckBox();
    window.chkUseKataTime = new JCheckBox();
    window.chkUseEngineOwned = new JCheckBox("", true);
    window.rdoPonder = new JFontRadioButton();
    window.rdoPonder.setSelected(true);
    window.kataTimeComboBox = new JComboBox<>();
    for (String clock :
        List.of(
            "txtKataTimeSaveMins",
            "txtKataTimeByoyomiSecs",
            "txtKataTimeByoyomiTimes",
            "txtKataTimeFisherIncrementSecs")) {
      field(clock).set(window, new JTextField("1"));
    }
    field("txtSetTime").set(window, new JFormattedTextField("2"));
    field("txtAnaGameTime").set(window, entered(time));
    field("txtAnaGmaePlayouts").set(window, entered(total));
    field("txtAnaGmaeFirstPlayouts").set(window, entered(first));
    Method apply = SetAiTimes.class.getDeclaredMethod("applyChange");
    apply.setAccessible(true);
    return (boolean) apply.invoke(window);
  }

  @SuppressWarnings("unchecked")
  static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }

  private static JFontTextField entered(String text) {
    JFontTextField field = new JFontTextField();
    field.setText(text);
    return field;
  }

  private static Field field(String name) throws Exception {
    Field field = SetAiTimes.class.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }
}
