package com.jhonju.ps3netsrv.server.io.chd;

import com.jhonju.ps3netsrv.R;

import java.io.EOFException;
import java.io.IOException;
import java.util.Arrays;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

/** Raw LZMA1 with CHD's fixed lc=3, lp=0 and pb=2. Each hunk starts a new dictionary. */
final class Lzma {
  private static final int POSITION_STATES = 4;
  private static final int STATES = 12;
  private static final int LITERAL_CONTEXTS = 8;
  private static final int LITERAL_PROBABILITIES = 0x300;

  private final short[] isMatch = new short[STATES * POSITION_STATES];
  private final short[] isRep = new short[STATES];
  private final short[] isRep0 = new short[STATES];
  private final short[] isRep1 = new short[STATES];
  private final short[] isRep2 = new short[STATES];
  private final short[] isShortRep = new short[STATES * POSITION_STATES];
  private final short[] literals = new short[LITERAL_CONTEXTS * LITERAL_PROBABILITIES];
  private final short[] distanceSlots = new short[4 * 64];
  private final short[] distanceBits = new short[114];
  private final short[] alignment = new short[16];
  private final LengthModel matchLength = new LengthModel();
  private final LengthModel repLength = new LengthModel();

  void decode(byte[] input, int start, int inputSize, byte[] output) throws IOException {
    reset(isMatch, isRep, isRep0, isRep1, isRep2, isShortRep, literals, distanceSlots, distanceBits, alignment);
    matchLength.reset();
    repLength.reset();
    Range range = new Range(input, start, inputSize);
    int state = 0;
    int rep0 = 0, rep1 = 0, rep2 = 0, rep3 = 0;
    int position = 0;
    while (position < output.length) {
      int posState = position & (POSITION_STATES - 1);
      int stateAndPosition = state * POSITION_STATES + posState;
      if (range.bit(isMatch, stateAndPosition) == 0) {
        int previous = position == 0 ? 0 : output[position - 1] & 0xff;
        int match = state < 7 ? -1 : history(output, position, rep0);
        output[position++] = (byte) literal(range, previous, match);
        state = state < 4 ? 0 : state < 10 ? state - 3 : state - 6;
        continue;
      }

      int length;
      if (range.bit(isRep, state) == 0) {
        length = matchLength.read(range, posState);
        rep3 = rep2;
        rep2 = rep1;
        rep1 = rep0;
        rep0 = distance(range, length);
        state = state < 7 ? 7 : 10;
      } else {
        boolean mostRecent = range.bit(isRep0, state) == 0;
        // A repeated match uses one of the four most recent distances.
        if (!mostRecent) {
          int selected;
          if (range.bit(isRep1, state) == 0) {
            selected = rep1;
          } else {
            if (range.bit(isRep2, state) == 0) {
              selected = rep2;
            } else {
              selected = rep3;
              rep3 = rep2;
            }
            rep2 = rep1;
          }
          rep1 = rep0;
          rep0 = selected;
        }
        if (mostRecent && range.bit(isShortRep, stateAndPosition) == 0) {
          length = 1;
          state = state < 7 ? 9 : 11;
        } else {
          length = repLength.read(range, posState);
          state = state < 7 ? 8 : 11;
        }
      }
      if (rep0 < 0 || rep0 >= position || length > output.length - position) {
        throw new IOException(getAppContext().getString(R.string.error_lzma_match));
      }
      int from = position - rep0 - 1;
      for (int i = 0; i < length; i++) output[position++] = output[from++];
    }

    if (!range.isFinished()) {
      // CHD encoders can omit the end marker because the hunk size is known.
      int posState = position & (POSITION_STATES - 1);
      if (range.bit(isMatch, state * POSITION_STATES + posState) == 0
          || range.bit(isRep, state) != 0
          || distance(range, matchLength.read(range, posState)) != -1
          || !range.isFinished()) {
        throw new IOException(getAppContext().getString(R.string.error_lzma_hunk_termination));
      }
    }
  }

  private static int history(byte[] output, int position, int distance) throws IOException {
    if (distance < 0 || distance >= position) {
      throw new IOException(getAppContext().getString(R.string.error_lzma_literal_history));
    }
    return output[position - distance - 1] & 0xff;
  }

  private int literal(Range range, int previous, int match) throws IOException {
    int base = (previous >>> 5) * LITERAL_PROBABILITIES;
    int symbol = 1;
    if (match >= 0) {
      for (int shift = 7; shift >= 0; shift--) {
        int predicted = (match >>> shift) & 1;
        int bit = range.bit(literals, base + ((1 + predicted) << 8) + symbol);
        symbol = (symbol << 1) | bit;
        if (bit != predicted) break;
      }
    }
    while (symbol < 256) symbol = (symbol << 1) | range.bit(literals, base + symbol);
    return symbol - 256;
  }

  private int distance(Range range, int length) throws IOException {
    int slot = range.tree(distanceSlots, Math.min(length - 2, 3) * 64, 6);
    if (slot < 4) return slot;
    int bits = (slot >>> 1) - 1;
    int base = (2 | (slot & 1)) << bits;
    if (slot < 14) return base + range.reverseTree(distanceBits, base - slot - 1, bits);
    return base + (range.direct(bits - 4) << 4) + range.reverseTree(alignment, 0, 4);
  }

  private static void reset(short[]... probabilities) {
    for (short[] model : probabilities) Arrays.fill(model, (short) 1024);
  }

  private static final class LengthModel {
    private final short[] choice = new short[2];
    private final short[] low = new short[8 * POSITION_STATES];
    private final short[] middle = new short[8 * POSITION_STATES];
    private final short[] high = new short[256];

    void reset() { Lzma.reset(choice, low, middle, high); }

    int read(Range range, int posState) throws IOException {
      if (range.bit(choice, 0) == 0) return 2 + range.tree(low, posState * 8, 3);
      if (range.bit(choice, 1) == 0) return 10 + range.tree(middle, posState * 8, 3);
      return 18 + range.tree(high, 0, 8);
    }
  }

  private static final class Range {
    private final byte[] input;
    private final int end;
    private int position;
    private long range = 0xffffffffL;
    private long code;

    Range(byte[] input, int start, int count) throws IOException {
      this.input = input;
      position = start;
      end = start + count;
      if (nextByte() != 0) throw new IOException(getAppContext().getString(R.string.error_lzma_range_header));
      for (int i = 0; i < 4; i++) code = (code << 8) | nextByte();
    }

    boolean isFinished() throws IOException {
      normalize();
      return code == 0 && position == end;
    }

    int bit(short[] model, int index) throws IOException {
      normalize();
      int probability = model[index];
      long split = (range >>> 11) * probability;
      if (code < split) {
        range = split;
        model[index] = (short) (probability + ((2048 - probability) >>> 5));
        return 0;
      }
      range -= split;
      code -= split;
      model[index] = (short) (probability - (probability >>> 5));
      return 1;
    }

    int tree(short[] model, int base, int bits) throws IOException {
      int symbol = 1;
      for (int i = 0; i < bits; i++) symbol = (symbol << 1) | bit(model, base + symbol);
      return symbol - (1 << bits);
    }

    int reverseTree(short[] model, int base, int bits) throws IOException {
      int symbol = 1;
      int value = 0;
      for (int i = 0; i < bits; i++) {
        int next = bit(model, base + symbol);
        value |= next << i;
        symbol = (symbol << 1) | next;
      }
      return value;
    }

    int direct(int bits) throws IOException {
      int value = 0;
      for (int i = 0; i < bits; i++) {
        normalize();
        range >>>= 1;
        value <<= 1;
        if (code >= range) {
          code -= range;
          value |= 1;
        }
      }
      return value;
    }

    private void normalize() throws IOException {
      if (range < (1 << 24)) {
        range <<= 8;
        code = (code << 8) | nextByte();
      }
    }

    private int nextByte() throws IOException {
      if (position == end) throw new EOFException(getAppContext().getString(R.string.error_lzma_hunk_truncated));
      return input[position++] & 0xff;
    }
  }
}
