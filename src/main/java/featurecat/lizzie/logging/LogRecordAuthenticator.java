package featurecat.lizzie.logging;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.regex.Matcher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;

/** Proves which runtime and stream emitted a complete record in a shared rolling log. */
final class LogRecordAuthenticator {
  private static final String FIELD = " proof=";
  private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();
  // Unpadded base64url of a 256-bit HMAC.
  private static final int TAG_LENGTH = 43;
  static final int FIELD_BYTES = FIELD.length() + TAG_LENGTH;

  private final Mac mac;

  LogRecordAuthenticator() {
    try {
      mac = Mac.getInstance("HmacSHA256");
      mac.init(KeyGenerator.getInstance("HmacSHA256").generateKey());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Cannot authenticate application log records", e);
    }
  }

  String sign(String record) {
    Matcher header = SanitizingEncoder.RECORD_HEADER.matcher(record);
    if (!header.lookingAt()) return record;
    int offset = header.end();
    // The export reader converts CRLF line terminators to LF, preserving other CR characters.
    String tag = tag(record.replace("\r\n", "\n"));
    return record.substring(0, offset) + FIELD + tag + record.substring(offset);
  }

  /** Returns the original record only when the writer signed the header and every continuation. */
  String verify(String record) {
    Matcher header = SanitizingEncoder.RECORD_HEADER.matcher(record);
    if (!header.lookingAt()) return null;
    int offset = header.end();
    int end = offset + FIELD_BYTES;
    if (!record.startsWith(FIELD, offset) || end >= record.length()) return null;
    String original = record.substring(0, offset) + record.substring(end);
    String actual = record.substring(offset + FIELD.length(), end);
    return MessageDigest.isEqual(
            tag(original).getBytes(StandardCharsets.US_ASCII),
            actual.getBytes(StandardCharsets.US_ASCII))
        ? original
        : null;
  }

  private synchronized String tag(String record) {
    return BASE64URL.encodeToString(mac.doFinal(record.getBytes(StandardCharsets.UTF_8)));
  }
}
