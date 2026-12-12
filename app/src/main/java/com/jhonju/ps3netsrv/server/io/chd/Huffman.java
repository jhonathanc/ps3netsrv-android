package com.jhonju.ps3netsrv.server.io.chd;

import com.jhonju.ps3netsrv.R;

import java.io.IOException;
import java.util.Arrays;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

/** Canonical Huffman codes used in the CHD map and huff codec. */
final class Huffman {
  private final int maxBits;
  private final int[] table;

  private Huffman(int[] lengths, int limit) throws IOException {
    int deepest = 0;
    for (int length : lengths) {
      if (length > limit) throw new IOException(getAppContext().getString(R.string.error_chd_huffman_length));
      deepest = Math.max(deepest, length);
    }
    if (deepest == 0) throw new IOException(getAppContext().getString(R.string.error_chd_huffman_empty_tree));
    maxBits = deepest;
    table = new int[1 << maxBits];
    int[] counts = new int[maxBits + 1];
    for (int length : lengths) counts[length]++;
    int start = 0;
    for (int length = maxBits; length > 0; length--) {
      int end = start + counts[length];
      if (end > (1 << length) || (length > 1 && (end & 1) != 0)) {
        throw new IOException(getAppContext().getString(R.string.error_chd_huffman_tree));
      }
      counts[length] = start;
      start = end >>> 1;
    }
    for (int symbol = 0; symbol < lengths.length; symbol++) {
      int length = lengths[symbol];
      if (length == 0) continue;
      int shift = maxBits - length;
      int first = counts[length]++ << shift;
      Arrays.fill(table, first, first + (1 << shift), symbol << 5 | length);
    }
  }

  static Huffman readMapTree(Bits bits) throws IOException {
    int[] lengths = new int[16];
    int index = 0;
    while (index < lengths.length) {
      int length = bits.read(4);
      if (length == 1) {
        length = bits.read(4);
        if (length != 1) {
          int count = bits.read(4) + 3;
          fill(lengths, index, count, length);
          index += count;
          continue;
        }
      }
      lengths[index++] = length;
    }
    return new Huffman(lengths, 8);
  }

  static void decode(byte[] input, int size, byte[] output) throws IOException {
    Bits bits = new Bits(input, 0, size);
    int[] lengths = new int[24];
    lengths[0] = bits.read(3);
    int start = bits.read(3) + 1;
    for (int i = start; i < lengths.length; i++) {
      int length = bits.read(3);
      if (length == 7) break;
      lengths[i] = length;
    }
    Huffman lengthsTree = new Huffman(lengths, 6);
    int[] symbolLengths = new int[256];
    int previous = 0;
    for (int i = 0; i < symbolLengths.length;) {
      int code = lengthsTree.read(bits);
      if (code == 0) {
        int count = bits.read(3) + 2;
        if (count == 9) count += bits.read(8);
        // The last run can extend past the final symbol.
        count = Math.min(count, symbolLengths.length - i);
        fill(symbolLengths, i, count, previous);
        i += count;
      } else {
        previous = code - 1;
        symbolLengths[i++] = previous;
      }
    }
    Huffman tree = new Huffman(symbolLengths, 16);
    for (int i = 0; i < output.length; i++) output[i] = (byte) tree.read(bits);
  }

  int read(Bits bits) throws IOException {
    int entry = table[bits.peek(maxBits)];
    if (entry == 0) throw new IOException(getAppContext().getString(R.string.error_chd_huffman_code));
    bits.read(entry & 31);
    return entry >>> 5;
  }

  private static void fill(int[] array, int index, int count, int value) throws IOException {
    if (count > array.length - index) {
      throw new IOException(getAppContext().getString(R.string.error_chd_huffman_run));
    }
    Arrays.fill(array, index, index + count, value);
  }
}
