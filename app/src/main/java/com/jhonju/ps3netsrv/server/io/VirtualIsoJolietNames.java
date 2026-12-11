package com.jhonju.ps3netsrv.server.io;

import java.nio.ByteBuffer;
import java.util.Set;

final class VirtualIsoJolietNames {
  private static final int MAX_IDENTIFIER_LENGTH = 64;
  private static final String FILE_VERSION = ";1";

  private VirtualIsoJolietNames() {
  }

  // Allocate these names first so generated aliases cannot take a sibling's original name.
  static boolean canPreserve(String name, boolean directory) {
    if (name.isEmpty() || name.endsWith(".") || name.length() > nameLimit(directory)) {
      return false;
    }
    for (int i = 0; i < name.length(); i++) {
      if (needsEscape(name.charAt(i))) {
        return false;
      }
    }
    return true;
  }

  // Files and directories share the visible namespace after the file version is removed.
  static byte[] identifier(String name, boolean directory, Set<String> usedNames) {
    int maxLength = nameLimit(directory);
    String candidate = name.isEmpty() ? "~empty~" : escape(name, Integer.MAX_VALUE);
    if (candidate.length() > maxLength || !usedNames.add(candidate)) {
      String suffix = "~" + nameHash(name);
      candidate = alias(name, directory, maxLength, suffix);
      for (int number = 1; !usedNames.add(candidate); number++) {
        candidate = alias(name, directory, maxLength, suffix + "~" + number);
      }
    }

    return encode(directory ? candidate : candidate + FILE_VERSION);
  }

  static byte[] volumeIdentifier(String name, int maxLength) {
    return encode(escape(name, maxLength, false));
  }

  private static int nameLimit(boolean directory) {
    return directory ? MAX_IDENTIFIER_LENGTH : MAX_IDENTIFIER_LENGTH - FILE_VERSION.length();
  }

  private static String alias(String name, boolean directory, int maxLength, String suffix) {
    int stemLength = maxLength - suffix.length();
    int dot = name.lastIndexOf('.');
    if (!directory && dot > 0 && dot < name.length() - 1) {
      String extension = escape(name.substring(dot), Integer.MAX_VALUE);
      if (extension.length() < stemLength) {
        return escape(name.substring(0, dot), stemLength - extension.length()) + suffix + extension;
      }
    }
    return escape(name, stemLength) + suffix;
  }

  private static String nameHash(String name) {
    // FNV-1a over the original UTF-16 code units in big-endian byte order.
    long hash = 0xcbf29ce484222325L;
    long prime = 0x100000001b3L;
    for (int i = 0; i < name.length(); i++) {
      char ch = name.charAt(i);
      hash = (hash ^ (ch >>> 8)) * prime;
      hash = (hash ^ (ch & 0xff)) * prime;
    }
    return Long.toHexString(hash);
  }

  private static String escape(String name, int maxLength) {
    return escape(name, maxLength, true);
  }

  private static String escape(String name, int maxLength, boolean escapeTrailingDots) {
    StringBuilder result = new StringBuilder();
    int trailingDots = name.length();
    // Readers such as Linux discard trailing periods from Joliet identifiers.
    while (escapeTrailingDots && trailingDots > 0 && name.charAt(trailingDots - 1) == '.') {
      trailingDots--;
    }
    for (int i = 0; i < name.length() && result.length() < maxLength;) {
      int codePoint = name.codePointAt(i);
      if (i >= trailingDots || needsEscape(codePoint)) {
        String hex = Integer.toHexString(codePoint);
        int digits = Math.max(4, hex.length());
        if (result.length() + digits + 2 > maxLength) {
          break;
        }
        result.append('~');
        for (int digit = hex.length(); digit < digits; digit++) {
          result.append('0');
        }
        result.append(hex).append('~');
      } else {
        result.append((char) codePoint);
      }
      i += Character.charCount(codePoint);
    }
    return result.toString();
  }

  private static byte[] encode(String value) {
    ByteBuffer result = ByteBuffer.allocate(value.length() * 2);
    for (int i = 0; i < value.length(); i++) {
      result.putChar(value.charAt(i));
    }
    return result.array();
  }

  private static boolean needsEscape(int codePoint) {
    return codePoint < 0x20 || codePoint > 0xffff
        || (codePoint >= 0xd800 && codePoint <= 0xdfff)
        || codePoint == '*' || codePoint == '/' || codePoint == ':'
        || codePoint == ';' || codePoint == '?' || codePoint == '\\';
  }
}
