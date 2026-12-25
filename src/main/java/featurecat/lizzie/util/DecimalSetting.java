package featurecat.lizzie.util;

import java.math.BigDecimal;

/** The rule for decimal numbers that settings accept, typed or saved. */
public final class DecimalSetting {
  private DecimalSetting() {}

  /**
   * Returns the number, or null if a double cannot hold it as written: the text is no number, too
   * large, or has more digits than a double tells apart. Up to 15 significant digits always fit.
   */
  public static Double parse(String text) {
    try {
      BigDecimal written = new BigDecimal(text.trim());
      double value = written.doubleValue();
      return Double.isFinite(value) && BigDecimal.valueOf(value).compareTo(written) == 0
          ? Double.valueOf(value)
          : null;
    } catch (NumberFormatException invalid) {
      return null;
    }
  }

  /** The saved value, or the fallback if it is NaN or infinite. */
  public static double savedOr(double saved, double fallback) {
    return parse(String.valueOf(saved)) == null ? fallback : saved;
  }
}
