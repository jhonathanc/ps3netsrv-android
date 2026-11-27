package com.jhonju.ps3netsrv.server.io;

import java.io.EOFException;
import java.io.IOException;

/** MSB-first bit input with zero padding for Huffman lookahead only. */
final class ChdBits {
  interface Bytes {
    int get(long index) throws IOException;
  }

  private final Bytes bytes;
  private final long length;
  private long position;
  private long nextByte;
  private long buffer;
  private int available;

  ChdBits(byte[] bytes, int start, int length) {
    this(index -> bytes[start + (int) index] & 0xff, length);
  }

  ChdBits(Bytes bytes, long length) {
    this.bytes = bytes;
    this.length = length;
  }

  long position() { return position; }

  void seek(long position) throws IOException {
    this.position = position & ~7L;
    nextByte = position >>> 3;
    available = 0;
    buffer = 0;
    read((int) (position & 7));
  }

  int peek(int count) throws IOException {
    while (available < count) {
      int value = nextByte < length ? bytes.get(nextByte++) : 0;
      buffer = (buffer << 8) | value;
      available += 8;
    }
    return (int) ((buffer >>> (available - count)) & ((1L << count) - 1));
  }

  int read(int count) throws IOException {
    if (length * 8 - position < count) throw new EOFException("Truncated CHD bitstream");
    int value = peek(count);
    available -= count;
    position += count;
    return value;
  }

  int signed(int count) throws IOException {
    if (count == 0) return 0;
    return (read(count) << (32 - count)) >> (32 - count);
  }

  int unary(int max) throws IOException {
    int zeros = 0;
    while (read(1) == 0) {
      if (++zeros > max) throw new IOException("Invalid CHD unary code");
    }
    return zeros;
  }

  void align() throws IOException {
    if (read((int) (-position & 7)) != 0) throw new IOException("Invalid CHD byte padding");
  }
}
