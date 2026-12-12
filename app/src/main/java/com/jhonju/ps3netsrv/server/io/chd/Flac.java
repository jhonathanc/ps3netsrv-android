package com.jhonju.ps3netsrv.server.io.chd;

import com.jhonju.ps3netsrv.R;

import java.io.IOException;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

/** FLAC frames as used by CHD: stereo, 16-bit, with STREAMINFO omitted. */
final class Flac {
  private static final int[] FIXED_BLOCK_SIZES = {0, 192, 576, 1152, 2304, 4608};
  private static final int[][] FIXED_PREDICTORS = {{}, {1}, {2, -1}, {3, -3, 1}, {4, -6, 4, -1}};

  private int[] left = new int[0];
  private int[] right = new int[0];
  private final int[] coefficients = new int[32];

  /** Returns the first byte after the last frame (the start of CD subchannel data in cdfl). */
  int decode(byte[] input, int start, int size, byte[] output, boolean littleEndian) throws IOException {
    Bits bits = new Bits(input, start, size);
    int samples = output.length / 4;
    int written = 0;
    while (written < samples) {
      if (bits.read(15) != 0x7ffc) {
        throw new IOException(getAppContext().getString(R.string.error_flac_frame_sync));
      }
      bits.read(1); // Blocking strategy. Both strategies use a UTF-8-coded frame or sample number.
      int blockCode = bits.read(4);
      int rateCode = bits.read(4);
      int channels = bits.read(4);
      int sampleSize = bits.read(3);
      if (bits.read(1) != 0 || (channels != 1 && (channels < 8 || channels > 10))
          || (sampleSize != 0 && sampleSize != 4)) {
        throw new IOException(getAppContext().getString(R.string.error_chd_flac_frame_format));
      }
      skipFrameNumber(bits);
      int block = blockSize(bits, blockCode);
      if (block > samples - written) {
        throw new IOException(getAppContext().getString(R.string.error_flac_block_exceeds_hunk));
      }
      if (sampleRate(bits, rateCode) != 44100) {
        throw new IOException(getAppContext().getString(R.string.error_chd_flac_sample_rate));
      }
      bits.read(8); // Frame header CRC. The CHD layer verifies the full decoded hunk.
      if (left.length < block) {
        left = new int[block];
        right = new int[block];
      }
      readSubframe(bits, left, block, channels == 9 ? 17 : 16);
      readSubframe(bits, right, block, channels == 8 || channels == 10 ? 17 : 16);
      bits.align();
      bits.read(16); // Frame CRC.

      for (int i = 0; i < block; i++) {
        int l = left[i];
        int r = right[i];
        if (channels == 8) {
          r = l - r;
        } else if (channels == 9) {
          l += r;
        } else if (channels == 10) {
          int mid = left[i] * 2 + (r & 1);
          l = (mid + r) >> 1;
          r = (mid - r) >> 1;
        }
        int offset = (written + i) * 4;
        writeSample(output, offset, l, littleEndian);
        writeSample(output, offset + 2, r, littleEndian);
      }
      written += block;
    }
    return start + (int) (bits.position() >>> 3);
  }

  private static void skipFrameNumber(Bits bits) throws IOException {
    int first = bits.read(8);
    int continuation = 0;
    for (int mask = 128; (first & mask) != 0; mask >>>= 1) continuation++;
    if (continuation == 1 || continuation == 8) {
      throw new IOException(getAppContext().getString(R.string.error_flac_frame_number));
    }
    for (int i = 1; i < continuation; i++) {
      if ((bits.read(8) & 0xc0) != 0x80) {
        throw new IOException(getAppContext().getString(R.string.error_flac_frame_number));
      }
    }
  }

  private static int blockSize(Bits bits, int code) throws IOException {
    if (code == 0) throw new IOException(getAppContext().getString(R.string.error_flac_block_size));
    if (code < 6) return FIXED_BLOCK_SIZES[code];
    if (code == 6) return bits.read(8) + 1;
    if (code == 7) return bits.read(16) + 1;
    return 256 << (code - 8);
  }

  private static int sampleRate(Bits bits, int code) throws IOException {
    switch (code) {
      case 0: // Inherited from the CHD FLAC stream.
      case 9: return 44100;
      case 12: return bits.read(8) * 1000;
      case 13: return bits.read(16);
      case 14: return bits.read(16) * 10;
      default: throw new IOException(getAppContext().getString(R.string.error_chd_flac_sample_rate));
    }
  }

  private void readSubframe(Bits bits, int[] samples, int block, int sampleBits) throws IOException {
    if (bits.read(1) != 0) throw new IOException(getAppContext().getString(R.string.error_flac_subframe));
    int type = bits.read(6);
    int wasted = bits.read(1) == 0 ? 0 : bits.unary(sampleBits - 2) + 1;
    int width = sampleBits - wasted;
    if (type == 0) {
      int value = bits.signed(width);
      for (int i = 0; i < block; i++) samples[i] = value;
    } else if (type == 1) {
      for (int i = 0; i < block; i++) samples[i] = bits.signed(width);
    } else if ((type >= 8 && type <= 12) || type >= 32) {
      boolean fixed = type < 32;
      int order = fixed ? type - 8 : type - 31;
      if (order > block) throw new IOException(getAppContext().getString(R.string.error_flac_predictor_order));
      for (int i = 0; i < order; i++) samples[i] = bits.signed(width);
      int shift = 0;
      int[] predictor = fixed ? FIXED_PREDICTORS[order] : coefficients;
      if (!fixed) {
        int precision = bits.read(4) + 1;
        shift = bits.signed(5);
        if (precision == 16 || shift < 0) {
          throw new IOException(getAppContext().getString(R.string.error_flac_predictor_precision));
        }
        for (int i = 0; i < order; i++) predictor[i] = bits.signed(precision);
      }
      readResiduals(bits, samples, block, order);
      for (int i = order; i < block; i++) {
        long predicted = 0;
        for (int j = 0; j < order; j++) predicted += (long) predictor[j] * samples[i - j - 1];
        long value = samples[i] + (predicted >> shift);
        int limit = 1 << (width - 1);
        if (value < -limit || value >= limit) {
          throw new IOException(getAppContext().getString(R.string.error_flac_predictor_overflow));
        }
        samples[i] = (int) value;
      }
    } else {
      throw new IOException(getAppContext().getString(R.string.error_flac_subframe_unsupported));
    }
    if (wasted != 0) {
      for (int i = 0; i < block; i++) samples[i] <<= wasted;
    }
  }

  private static void readResiduals(Bits bits, int[] samples, int block, int order) throws IOException {
    int method = bits.read(2);
    int partitions = 1 << bits.read(4);
    int count = block / partitions;
    if (method > 1 || block % partitions != 0 || count < order || count == 0) {
      throw new IOException(getAppContext().getString(R.string.error_flac_residual_partitions));
    }
    int parameterBits = method + 4;
    int escape = (1 << parameterBits) - 1;
    int sample = order;
    for (int p = 0; p < partitions; p++) {
      int parameter = bits.read(parameterBits);
      int end = (p + 1) * count;
      if (parameter == escape) {
        int width = bits.read(5);
        while (sample < end) samples[sample++] = bits.signed(width);
      } else {
        while (sample < end) {
          int quotient = bits.unary(parameter == 0 ? Integer.MAX_VALUE : -1 >>> parameter);
          int value = (quotient << parameter) | bits.read(parameter);
          samples[sample++] = (value >>> 1) ^ -(value & 1);
        }
      }
    }
  }

  private static void writeSample(byte[] output, int offset, int sample, boolean littleEndian) throws IOException {
    if (sample < Short.MIN_VALUE || sample > Short.MAX_VALUE) {
      throw new IOException(getAppContext().getString(R.string.error_flac_sample));
    }
    output[offset + (littleEndian ? 1 : 0)] = (byte) (sample >> 8);
    output[offset + (littleEndian ? 0 : 1)] = (byte) sample;
  }
}
