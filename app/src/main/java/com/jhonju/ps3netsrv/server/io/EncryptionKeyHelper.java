package com.jhonju.ps3netsrv.server.io;

import android.content.Context;

import com.jhonju.ps3netsrv.R;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

import static com.jhonju.ps3netsrv.server.utils.BinaryUtils.ENCRYPTION_KEY_SIZE;

public final class EncryptionKeyHelper {
  private static final int HEX_KEY_LENGTH = ENCRYPTION_KEY_SIZE * 2;

  private EncryptionKeyHelper() {
    // Utility class, no instantiation
  }

  public static byte[] parseKeyFromStream(InputStream inputStream) throws IOException {
    return parseKeyFromStream(inputStream, null);
  }

  static byte[] parseKeyFromStream(InputStream inputStream, Context context) throws IOException {
    byte[] buffer = new byte[64];
    try {
      int bytesRead = 0;
      while (bytesRead < buffer.length) {
        int count = inputStream.read(buffer, bytesRead, buffer.length - bytesRead);
        if (count < 0) break;
        if (count == 0) {
          int value = inputStream.read();
          if (value < 0) break;
          buffer[bytesRead++] = (byte) value;
        } else {
          bytesRead += count;
        }
      }

      if (bytesRead == 0 || (bytesRead == buffer.length && inputStream.read() != -1)) {
        throw invalidKey(context);
      }
      if (bytesRead == ENCRYPTION_KEY_SIZE) {
        return Arrays.copyOf(buffer, ENCRYPTION_KEY_SIZE);
      }
      if (bytesRead >= HEX_KEY_LENGTH) {
        int start = 0;
        int end = bytesRead;
        // Match the ASCII trimming used for hex key files without copying the key into a String.
        while (start < end && (buffer[start] & 0xff) <= ' ') start++;
        while (end > start && (buffer[end - 1] & 0xff) <= ' ') end--;
        int hexLength = end - start;
        if (hexLength == HEX_KEY_LENGTH) {
          return decodeHexKey(buffer, start, context);
        }
        if (hexLength < HEX_KEY_LENGTH) {
          throw new IOException(context == null ? "Redump key hex string too short: " + hexLength
              : context.getString(R.string.error_redump_key_hex_short, hexLength));
        }
      }
      throw new IOException(context == null ? "Redump key has invalid size: " + bytesRead
          : context.getString(R.string.error_redump_key_size_invalid, bytesRead));
    } finally {
      Arrays.fill(buffer, (byte) 0);
    }
  }

  private static byte[] decodeHexKey(byte[] hex, int start, Context context) throws IOException {
    byte[] bytes = new byte[ENCRYPTION_KEY_SIZE];
    for (int i = 0; i < bytes.length; i++) {
      int index = start + i * 2;
      int high = Character.digit(hex[index], 16);
      int low = Character.digit(hex[index + 1], 16);
      if (high < 0 || low < 0) {
        Arrays.fill(bytes, (byte) 0);
        throw invalidKey(context);
      }
      bytes[i] = (byte) ((high << 4) | low);
    }
    return bytes;
  }

  private static IOException invalidKey(Context context) {
    return new IOException(context == null ? "Redump key is invalid" : context.getString(R.string.error_redump_key_invalid));
  }
}
