package com.jhonju.ps3netsrv.server.io.chd;

import com.jhonju.ps3netsrv.R;

import java.io.IOException;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

/** Codecs used by chdman's default CD and DVD compression profiles. */
final class Codecs {
  private static final int ZLIB = 0x7a6c6962;
  private static final int LZMA = 0x6c7a6d61;
  private static final int HUFF = 0x68756666;
  private static final int FLAC = 0x666c6163;
  private static final int CD_ZLIB = 0x63647a6c;
  private static final int CD_LZMA = 0x63646c7a;
  private static final int CD_FLAC = 0x6364666c;
  private static final int CD_DATA = 2352;
  private static final int CD_SUBCODE = 96;
  private static final int CD_FRAME = CD_DATA + CD_SUBCODE;

  private static final int[] ECC_FORWARD = new int[256];
  private static final int[] ECC_BACKWARD = new int[256];

  static {
    for (int i = 0; i < 256; i++) {
      int doubled = (i << 1) ^ (i < 128 ? 0 : 0x11d);
      ECC_FORWARD[i] = doubled;
      ECC_BACKWARD[i ^ doubled] = i;
    }
  }

  private Inflater inflater;
  private Lzma lzma;
  private Flac flac;
  private byte[] cdData;
  private byte[] cdSubcode;

  void decode(int codec, byte[] input, int size, byte[] output) throws IOException {
    switch (codec) {
      case ZLIB:
        inflate(input, 0, size, output);
        break;
      case LZMA:
        lzma(input, 0, size, output);
        break;
      case HUFF:
        Huffman.decode(input, size, output);
        break;
      case FLAC:
        if (size == 0 || (input[0] != 'B' && input[0] != 'L') || output.length % 4 != 0
            || flac().decode(input, 1, size - 1, output, input[0] == 'L') != size) {
          throw new IOException(getAppContext().getString(R.string.error_chd_flac_hunk));
        }
        break;
      case CD_ZLIB:
      case CD_LZMA:
      case CD_FLAC:
        decodeCd(codec, input, size, output);
        break;
      default:
        throw new IOException(getAppContext().getString(R.string.error_chd_codec, codecName(codec)));
    }
  }

  private void decodeCd(int codec, byte[] input, int size, byte[] output) throws IOException {
    if (output.length % CD_FRAME != 0) {
      throw new IOException(getAppContext().getString(R.string.error_chd_cd_hunk_size));
    }
    int frames = output.length / CD_FRAME;
    if (cdData == null) {
      cdData = new byte[frames * CD_DATA];
      cdSubcode = new byte[frames * CD_SUBCODE];
    }
    int subcodeStart;
    if (codec == CD_FLAC) {
      subcodeStart = flac().decode(input, 0, size, cdData, false);
    } else {
      int flagsBytes = (frames + 7) / 8;
      int dataStart = flagsBytes + (output.length < 65536 ? 2 : 3);
      if (size < dataStart) {
        throw new IOException(getAppContext().getString(R.string.error_chd_cd_header_truncated));
      }
      int compressedSize = 0;
      for (int i = flagsBytes; i < dataStart; i++) compressedSize = (compressedSize << 8) | (input[i] & 0xff);
      subcodeStart = dataStart + compressedSize;
      if (compressedSize == 0 || subcodeStart > size) {
        throw new IOException(getAppContext().getString(R.string.error_chd_cd_payload_size));
      }
      if (codec == CD_LZMA) {
        lzma(input, dataStart, compressedSize, cdData);
      } else {
        inflate(input, dataStart, compressedSize, cdData);
      }
    }
    inflate(input, subcodeStart, size - subcodeStart, cdSubcode);
    for (int frame = 0; frame < frames; frame++) {
      int offset = frame * CD_FRAME;
      System.arraycopy(cdData, frame * CD_DATA, output, offset, CD_DATA);
      System.arraycopy(cdSubcode, frame * CD_SUBCODE, output, offset + CD_DATA, CD_SUBCODE);
      if (codec != CD_FLAC && (input[frame / 8] & (1 << (frame % 8))) != 0) restoreEcc(output, offset);
    }
  }

  private static void restoreEcc(byte[] output, int offset) {
    output[offset] = 0;
    Arrays.fill(output, offset + 1, offset + 11, (byte) 0xff);
    output[offset + 11] = 0;
    boolean mode2 = output[offset + 15] == 2;
    writeParity(output, offset + 12, offset + 2076, 86, 24, 2, 86, mode2);
    writeParity(output, offset + 12, offset + 2248, 52, 43, 86, 88, mode2);
  }

  private static void writeParity(byte[] data, int start, int dest, int rows, int columns,
      int rowStride, int columnStride, boolean mode2) {
    int size = rows * columns;
    for (int row = 0; row < rows; row++) {
      int index = (row / 2) * rowStride + (row & 1);
      int parity = 0;
      int sum = 0;
      for (int column = 0; column < columns; column++) {
        int value = mode2 && index < 4 ? 0 : data[start + index] & 0xff;
        sum ^= value;
        parity = ECC_FORWARD[parity ^ value];
        index += columnStride;
        if (index >= size) index -= size;
      }
      parity = ECC_BACKWARD[ECC_FORWARD[parity] ^ sum];
      data[dest + row] = (byte) parity;
      data[dest + rows + row] = (byte) (parity ^ sum);
    }
  }

  private void inflate(byte[] input, int start, int size, byte[] output) throws IOException {
    if (inflater == null) inflater = new Inflater(true);
    inflater.reset();
    inflater.setInput(input, start, size);
    int written = 0;
    try {
      while (written < output.length) {
        int count = inflater.inflate(output, written, output.length - written);
        if (count == 0) break;
        written += count;
      }
      if (!inflater.finished() || written != output.length || inflater.getRemaining() != 0) {
        throw new IOException(getAppContext().getString(R.string.error_chd_deflate_hunk));
      }
    } catch (DataFormatException e) {
      throw new IOException(getAppContext().getString(R.string.error_chd_deflate_data), e);
    }
  }

  private void lzma(byte[] input, int start, int size, byte[] output) throws IOException {
    if (lzma == null) lzma = new Lzma();
    lzma.decode(input, start, size, output);
  }

  private Flac flac() {
    if (flac == null) flac = new Flac();
    return flac;
  }

  void close() {
    if (inflater != null) inflater.end();
  }

  static boolean supports(int codec) {
    switch (codec) {
      case 0:
      case ZLIB:
      case LZMA:
      case HUFF:
      case FLAC:
      case CD_ZLIB:
      case CD_LZMA:
      case CD_FLAC:
        return true;
      default:
        return false;
    }
  }

  static String codecName(int codec) {
    return new String(new char[] {(char) (codec >>> 24), (char) ((codec >>> 16) & 255),
        (char) ((codec >>> 8) & 255), (char) (codec & 255)});
  }
}
