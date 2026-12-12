package com.jhonju.ps3netsrv.server.io.chd;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.io.IFile;

import java.io.Closeable;
import java.io.IOException;
import java.util.Arrays;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

/** Resolves hunk offsets and decodes a single hunk at a time. */
final class Hunks implements Closeable {
  private static final int RAW = 4;
  private static final int SELF = 5;
  private static final int PARENT = 6;
  private static final int RLE_SHORT = 7;
  private static final int RLE_LONG = 8;
  private static final int SELF_PREVIOUS = 9;
  private static final int SELF_NEXT = 10;
  private static final int PAGE_ENTRIES = 128;
  private static final int[] CRC16 = new int[256];

  static {
    for (int b = 0; b < 256; b++) {
      int crc = b << 8;
      for (int i = 0; i < 8; i++) crc = (crc << 1) ^ ((crc & 0x8000) == 0 ? 0 : 0x1021);
      CRC16[b] = crc & 0xffff;
    }
  }

  private final IFile file;
  private final Layout layout;
  private final long fileSize;
  private final Codecs codecs = new Codecs();
  private final byte[] compressed;
  private final Map map;

  Hunks(IFile file, Layout layout) throws IOException {
    this.file = file;
    this.layout = layout;
    fileSize = file.storageLength();
    if (layout.codecs[0] == 0) {
      if ((long) layout.hunkCount * 4 > fileSize - layout.mapOffset) {
        throw new IOException(getAppContext().getString(R.string.error_chd_raw_map_truncated));
      }
      compressed = new byte[4];
      map = null;
    } else {
      compressed = new byte[layout.hunkBytes];
      map = new Map();
    }
  }

  void read(int hunk, byte[] output) throws IOException {
    if (hunk < 0 || hunk >= layout.hunkCount) {
      throw new IOException(getAppContext().getString(R.string.error_chd_hunk_number));
    }
    if (map == null) {
      Layout.readFully(file, layout.mapOffset + hunk * 4L, compressed, 4);
      long block = number(compressed, 0, 4);
      if (block == 0) {
        Arrays.fill(output, (byte) 0);
      } else {
        long offset = block * layout.hunkBytes;
        checkExtent(offset, layout.hunkBytes, fileSize);
        Layout.readFully(file, offset, output, output.length);
      }
      return;
    }

    Entry entry = map.get(hunk);
    while (entry.type == SELF) {
      // References point to previously stored hunks, so this loop cannot cycle.
      hunk = (int) entry.offset;
      entry = map.get(hunk);
    }
    if (entry.type == RAW) {
      Layout.readFully(file, entry.offset, output, output.length);
    } else {
      Layout.readFully(file, entry.offset, compressed, entry.length);
      codecs.decode(layout.codecs[entry.type], compressed, entry.length, output);
    }
    int crc = 0xffff;
    for (byte value : output) crc = crcByte(crc, value);
    if (crc != entry.crc) throw new IOException(getAppContext().getString(R.string.error_chd_hunk_checksum));
  }

  @Override
  public void close() {
    codecs.close();
  }

  private final class Map {
    // Keep only the 4-bit types and a checkpoint per page. The large packed offset stream stays on disk.
    private final byte[] types;
    private final Checkpoint[] checkpoints;
    private final Entry[] page = new Entry[PAGE_ENTRIES];
    private final Bits bits;
    private final int lengthBits;
    private final int selfBits;
    private final long firstHunkOffset;
    private long nextOffset;
    private int previousSelf;
    private int loadedPage = -1;

    Map() throws IOException {
      byte[] header = new byte[16];
      Layout.readFully(file, layout.mapOffset, header, header.length);
      long size = number(header, 0, 4);
      firstHunkOffset = number(header, 4, 6);
      int expectedCrc = (int) number(header, 10, 2);
      lengthBits = header[12] & 0xff;
      selfBits = header[13] & 0xff;
      if (size == 0 || lengthBits > 24 || selfBits > 32) {
        throw new IOException(getAppContext().getString(R.string.error_chd_map_header));
      }
      long mapStart = layout.mapOffset + header.length;
      checkExtent(mapStart, size, fileSize);
      bits = new Bits(new MapBytes(file, mapStart, size), size);
      types = new byte[(layout.hunkCount + 1) / 2];
      checkpoints = new Checkpoint[(layout.hunkCount + PAGE_ENTRIES - 1) / PAGE_ENTRIES];
      readTypes();
      nextOffset = firstHunkOffset;
      int crc = 0xffff;
      Entry entry = new Entry();
      for (int i = 0; i < layout.hunkCount; i++) {
        if (i % PAGE_ENTRIES == 0) checkpoints[i / PAGE_ENTRIES] = new Checkpoint(bits.position(), nextOffset, previousSelf);
        readEntry(i, entry);
        crc = crcByte(crc, entry.type);
        crc = crcNumber(crc, entry.length, 3);
        crc = crcNumber(crc, entry.offset, 6);
        crc = crcNumber(crc, entry.crc, 2);
      }
      if (crc != expectedCrc) throw new IOException(getAppContext().getString(R.string.error_chd_map_checksum));
      for (int i = 0; i < page.length; i++) page[i] = new Entry();
    }

    private void readTypes() throws IOException {
      Huffman tree = Huffman.readMapTree(bits);
      int previous = 0;
      for (int i = 0; i < layout.hunkCount;) {
        int type = tree.read(bits);
        int repeat = 1;
        if (type == RLE_SHORT) {
          repeat = 3 + tree.read(bits);
        } else if (type == RLE_LONG) {
          repeat = 19 + (tree.read(bits) << 4) + tree.read(bits);
        } else {
          previous = type;
        }
        if (repeat > layout.hunkCount - i) {
          throw new IOException(getAppContext().getString(R.string.error_chd_map_type_run));
        }
        for (int end = i + repeat; i < end; i++) types[i / 2] |= previous << ((i & 1) * 4);
      }
    }

    private void readEntry(int hunk, Entry entry) throws IOException {
      int type = (types[hunk / 2] >>> ((hunk & 1) * 4)) & 15;
      if (type <= RAW) {
        if (type < RAW && layout.codecs[type] == 0) {
          throw new IOException(getAppContext().getString(R.string.error_chd_hunk_codec_missing));
        }
        int length = type == RAW ? layout.hunkBytes : bits.read(lengthBits);
        if (length == 0 || length > layout.hunkBytes) {
          throw new IOException(getAppContext().getString(R.string.error_chd_hunk_length));
        }
        checkExtent(nextOffset, length, fileSize);
        entry.set(type, nextOffset, length, bits.read(16));
        nextOffset += length;
      } else if (type == SELF || type == SELF_PREVIOUS || type == SELF_NEXT) {
        if (type == SELF) previousSelf = bits.read(selfBits);
        if (type == SELF_NEXT) previousSelf++;
        if (previousSelf < 0 || previousSelf >= hunk) {
          throw new IOException(getAppContext().getString(R.string.error_chd_hunk_reference));
        }
        entry.set(SELF, previousSelf, 0, 0);
      } else if (type == PARENT || (type >= 11 && type <= 13)) {
        throw new IOException(getAppContext().getString(R.string.error_chd_hunk_requires_parent));
      } else {
        throw new IOException(getAppContext().getString(R.string.error_chd_hunk_type));
      }
    }

    Entry get(int hunk) throws IOException {
      int wanted = hunk / PAGE_ENTRIES;
      if (loadedPage != wanted) {
        loadedPage = -1;
        Checkpoint checkpoint = checkpoints[wanted];
        bits.seek(checkpoint.bit);
        nextOffset = checkpoint.offset;
        previousSelf = checkpoint.previousSelf;
        int first = wanted * PAGE_ENTRIES;
        int end = Math.min(layout.hunkCount, first + PAGE_ENTRIES);
        for (int i = first; i < end; i++) readEntry(i, page[i - first]);
        loadedPage = wanted;
      }
      return page[hunk % PAGE_ENTRIES];
    }
  }

  private static final class MapBytes implements Bits.Bytes {
    private final IFile file;
    private final long start;
    private final long size;
    private final byte[] buffer = new byte[8192];
    private long bufferStart = -buffer.length;

    MapBytes(IFile file, long start, long size) {
      this.file = file;
      this.start = start;
      this.size = size;
    }

    @Override
    public int get(long index) throws IOException {
      if (index < bufferStart || index - bufferStart >= buffer.length) {
        long aligned = index / buffer.length * buffer.length;
        Layout.readFully(file, start + aligned, buffer, (int) Math.min(buffer.length, size - aligned));
        bufferStart = aligned;
      }
      return buffer[(int) (index - bufferStart)] & 0xff;
    }
  }

  private static final class Entry {
    int type;
    long offset;
    int length;
    int crc;

    void set(int type, long offset, int length, int crc) {
      this.type = type;
      this.offset = offset;
      this.length = length;
      this.crc = crc;
    }
  }

  private static final class Checkpoint {
    final long bit;
    final long offset;
    final int previousSelf;

    Checkpoint(long bit, long offset, int previousSelf) {
      this.bit = bit;
      this.offset = offset;
      this.previousSelf = previousSelf;
    }
  }

  private static void checkExtent(long offset, long size, long fileSize) throws IOException {
    if (offset < 124 || offset > fileSize || size > fileSize - offset) {
      throw new IOException(getAppContext().getString(R.string.error_chd_file_extent));
    }
  }

  private static long number(byte[] buffer, int offset, int count) {
    long value = 0;
    for (int i = 0; i < count; i++) value = value << 8 | (buffer[offset + i] & 255);
    return value;
  }

  private static int crcByte(int crc, int value) {
    return CRC16[(crc >>> 8 ^ value) & 255] ^ ((crc << 8) & 0xffff);
  }

  private static int crcNumber(int crc, long number, int size) {
    for (int shift = (size - 1) * 8; shift >= 0; shift -= 8) crc = crcByte(crc, (int) (number >>> shift));
    return crc;
  }
}
