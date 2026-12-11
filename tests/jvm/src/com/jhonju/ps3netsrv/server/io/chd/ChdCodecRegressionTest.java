package com.jhonju.ps3netsrv.server.io.chd;

import java.io.IOException;
import java.util.Arrays;
import java.util.Base64;

public final class ChdCodecRegressionTest {
  public static void main(String[] args) throws IOException {
    // Both streams decode to a single all-zero 4096-byte hunk.
    // chdman omits the end marker, while xz --format=raw --lzma1 includes it.
    verifyTermination("without end marker", "AABv/f//o7f/Rz5IFXI5YVG4kijmo4SeKUY=");
    verifyTermination("with end marker", "AABv/f//o7f/Rz5IFXI5YVG4kijmo4VeDoL//7UwAAA=");
  }

  private static void verifyTermination(String mode, String encoded) throws IOException {
    byte[] compressed = Base64.getDecoder().decode(encoded);
    byte[] output = new byte[4096];
    Arrays.fill(output, (byte) 1);
    Lzma decoder = new Lzma();
    decoder.decode(compressed, 0, compressed.length, output);
    if (!Arrays.equals(output, new byte[output.length])) throw new AssertionError("Decoded LZMA hunk " + mode);

    verifyInvalid(decoder, output, Arrays.copyOf(compressed, compressed.length - 1), "truncated " + mode);
    verifyInvalid(decoder, output, Arrays.copyOf(compressed, compressed.length + 1), "extra byte " + mode);
  }

  private static void verifyInvalid(Lzma decoder, byte[] output, byte[] input, String condition) {
    try {
      decoder.decode(input, 0, input.length, output);
    } catch (IOException expected) {
      return;
    }
    throw new AssertionError("Accepted invalid LZMA hunk " + condition);
  }
}
