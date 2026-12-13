package com.jhonju.ps3netsrv.server.utils;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.charset.StandardCharsets;
import com.jhonju.ps3netsrv.server.io.PS3RegionInfo;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

public class BinaryUtils {

  public static final int SHORT_CAPACITY = 2;
  public static final int INT_CAPACITY = 4;
  public static final int LONG_CAPACITY = 8;
  public static final short SECTOR_SIZE = 2048;
  public static final String DOT_STR = ".";
  public static final String DKEY_EXT = ".dkey";
  public static final String PS3ISO_FOLDER_NAME = "PS3ISO";
  public static final String REDKEY_FOLDER_NAME = "REDKEY";
  public static final String ISO_EXTENSION = ".iso";
  public static final String MULTIPART_ISO_SUFFIX = ".iso.0";
  public static final int MAX_ISO_PARTS = 64;
  public static final String READ_ONLY_MODE = "r";
  public static final int _3K3Y_KEY_OFFSET = 0xF80;
  public static final int _3K3Y_WATERMARK_OFFSET = 0xF70;
  public static final int ENCRYPTION_KEY_SIZE = 16;
  public static final int BUFFER_SIZE = 4 * 1048576; // 4MB

  // 3k3y watermarks: "Encrypted 3K BLD" and "Dncrypted 3K BLD"
  public static final byte[] _3K3Y_ENCRYPTED_WATERMARK = {
      0x45, 0x6E, 0x63, 0x72, 0x79, 0x70, 0x74, 0x65,
      0x64, 0x20, 0x33, 0x4B, 0x20, 0x42, 0x4C, 0x44
  };
  public static final byte[] _3K3Y_DECRYPTED_WATERMARK = {
      0x44, 0x6E, 0x63, 0x72, 0x79, 0x70, 0x74, 0x65,
      0x64, 0x20, 0x33, 0x4B, 0x20, 0x42, 0x4C, 0x44
  };

  // Keys for D1 to decryption key conversion
  public static final byte[] _3K3Y_D1_KEY = {
      0x38, 0x0B, (byte) 0xCF, 0x0B, 0x53, 0x45, 0x5B, 0x3C,
      0x78, 0x17, (byte) 0xAB, 0x4F, (byte) 0xA3, (byte) 0xBA, (byte) 0x90, (byte) 0xED
  };
  public static final byte[] _3K3Y_D1_IV = {
      0x69, 0x47, 0x47, 0x72, (byte) 0xAF, 0x6F, (byte) 0xDA, (byte) 0xB3,
      0x42, 0x74, 0x3A, (byte) 0xEF, (byte) 0xAA, 0x18, 0x62, (byte) 0x87
  };

  public static byte[] charArrayToByteArray(char[] chars) {
    CharBuffer charBuffer = CharBuffer.wrap(chars);
    ByteBuffer byteBuffer = StandardCharsets.UTF_8.encode(charBuffer);
    byte[] bytes = new byte[byteBuffer.remaining()];
    byteBuffer.get(bytes);
    Arrays.fill(byteBuffer.array(), (byte) 0); // clear sensitive data
    return bytes;
  }

  public static byte[] longToBytesBE(final long value) {
    ByteBuffer bb = ByteBuffer.allocate(LONG_CAPACITY).order(ByteOrder.BIG_ENDIAN);
    bb.putLong(value);
    return bb.array();
  }

  public static byte[] intToBytesBE(final int value) {
    ByteBuffer bb = ByteBuffer.allocate(INT_CAPACITY).order(ByteOrder.BIG_ENDIAN);
    bb.putInt(value);
    return bb.array();
  }

  public static byte[] shortToBytesBE(final short value) {
    ByteBuffer bb = ByteBuffer.allocate(SHORT_CAPACITY).order(ByteOrder.BIG_ENDIAN);
    bb.putShort(value);
    return bb.array();
  }

  public static boolean isByteArrayEmpty(byte[] byteArray) {
    for (byte value : byteArray) {
      if (value != 0) return false;
    }
    return true;
  }

  public static ByteBuffer readCommandData(InputStream in, int size) throws IOException {
    if (size < 0 || size > BUFFER_SIZE) {
      throw new IOException(getAppContext().getString(R.string.error_command_payload_size, size));
    }
    byte[] data = new byte[size];
    int bytesRead = 0;
    while (bytesRead < size) {
      int result = in.read(data, bytesRead, size - bytesRead);
      if (result == -1) {
        if (bytesRead == 0)
          return null;
        throw new EOFException(getAppContext().getString(R.string.error_command_payload_incomplete));
      }
      if (result == 0) {
        throw new IOException(getAppContext().getString(R.string.error_command_payload_no_progress));
      }
      bytesRead += result;
    }
    return ByteBuffer.wrap(data);
  }

  public static int BytesBEToInt(byte[] value) {
    return ByteBuffer.wrap(value).order(ByteOrder.BIG_ENDIAN).getInt();
  }

  public static PS3RegionInfo[] getRegionInfos(byte[] sec0sec1) throws IOException {
    if (sec0sec1 == null || sec0sec1.length < 16) {
      throw new IOException(getAppContext().getString(R.string.error_ps3_iso_region_table_missing));
    }
    ByteBuffer header = ByteBuffer.wrap(sec0sec1).order(ByteOrder.BIG_ENDIAN);
    long count = 2L * header.getInt(0) - 1;
    if (count < 1 || count > (sec0sec1.length - 12) / INT_CAPACITY) {
      throw new IOException(getAppContext().getString(R.string.error_ps3_iso_region_count));
    }
    int regionCount = (int) count;
    PS3RegionInfo[] regionInfos = new PS3RegionInfo[regionCount];
    long firstSector = 0;
    for (int i = 0; i < regionCount; ++i) {
      int offset = 12 + (i * INT_CAPACITY);
      boolean encrypted = (i & 1) != 0;
      long lastSector = (header.getInt(offset) & 0xffffffffL) - (encrypted ? 1 : 0);
      if (lastSector < firstSector) {
        throw new IOException(getAppContext().getString(R.string.error_ps3_iso_region_order));
      }
      regionInfos[i] = new PS3RegionInfo(encrypted, firstSector * SECTOR_SIZE,
          (lastSector + 1) * SECTOR_SIZE - 1);
      firstSector = lastSector + 1;
    }
    return regionInfos;
  }

  @FunctionalInterface
  public interface PositionedRead {
    int read(byte[] buffer, int offset, int length, long position) throws IOException;
  }

  public static int readEncryptedIso(PositionedRead source, long fileSize, SectorDecryptor decryptor,
      PS3RegionInfo[] regions, byte[] target, int offset, int length, long position)
      throws IOException {
    if (position < 0) throw new IOException(getAppContext().getString(R.string.error_iso_read_position));
    if (length == 0) return 0;
    if (position >= fileSize) return -1;

    int available = (int) Math.min(length, fileSize - position);
    int remaining = available;
    int nextRegion = 0;
    while (remaining > 0) {
      while (nextRegion < regions.length && position > regions[nextRegion].getLastAddress()) {
        nextRegion++;
      }
      PS3RegionInfo region = nextRegion < regions.length ? regions[nextRegion] : null;
      int count = region == null ? remaining
          : (int) Math.min(remaining, region.getLastAddress() - position + 1L);
      if (region == null || !region.isEncrypted()) {
        readFully(source, target, offset, count, position);
      } else {
        int inSector = (int) (position % SECTOR_SIZE);
        if (inSector != 0 || count < SECTOR_SIZE) {
          count = Math.min(count, SECTOR_SIZE - inSector);
          decryptor.readPartialSector(source, target, offset, count, position, inSector);
        } else {
          count -= count % SECTOR_SIZE;
          readFully(source, target, offset, count, position);
          decryptor.decryptSectors(target, offset, count / SECTOR_SIZE, position / SECTOR_SIZE);
        }
      }
      remaining -= count;
      offset += count;
      position += count;
    }
    return available;
  }

  private static void readFully(PositionedRead source, byte[] target, int offset, int length,
      long position) throws IOException {
    while (length > 0) {
      int count = source.read(target, offset, length, position);
      if (count <= 0) throw new EOFException(getAppContext().getString(R.string.error_iso_sector_incomplete));
      length -= count;
      offset += count;
      position += count;
    }
  }

  /** Reuse the cipher for reads from one opened encrypted ISO. */
  public static final class SectorDecryptor {
    private final SecretKeySpec key;
    private final ByteBuffer iv = ByteBuffer.allocate(16);
    private final byte[] encryptedSector = new byte[SECTOR_SIZE];
    private final byte[] decryptedSector = new byte[SECTOR_SIZE];
    private Cipher cipher;

    public SectorDecryptor(byte[] key) {
      this.key = new SecretKeySpec(key, "AES");
    }

    private synchronized void decryptSectors(byte[] data, int dataOffset, int sectorCount, long startLba)
        throws IOException {
      for (int i = 0; i < sectorCount; ++i) {
        int offset = dataOffset + SECTOR_SIZE * i;
        // Limit native providers to sector-sized arrays. Separate buffers avoid overlap copies.
        System.arraycopy(data, offset, encryptedSector, 0, SECTOR_SIZE);
        decryptSector(startLba + i);
        System.arraycopy(decryptedSector, 0, data, offset, SECTOR_SIZE);
      }
    }

    private synchronized void readPartialSector(PositionedRead source, byte[] data, int offset, int length,
        long position, int inSector) throws IOException {
      readFully(source, encryptedSector, 0, SECTOR_SIZE, position - inSector);
      decryptSector(position / SECTOR_SIZE);
      System.arraycopy(decryptedSector, inSector, data, offset, length);
    }

    private void decryptSector(long lba) throws IOException {
      try {
        if (cipher == null) cipher = Cipher.getInstance("AES/CBC/NoPadding");
        // The IV has twelve zero bytes followed by the sector's 32-bit LBA in big-endian order.
        iv.putInt(12, (int) lba);
        cipher.init(Cipher.DECRYPT_MODE, key, new IvParameterSpec(iv.array()));
        cipher.doFinal(encryptedSector, 0, SECTOR_SIZE, decryptedSector, 0);
      } catch (Exception e) {
        cipher = null;
        throw new IOException(e);
      }
    }
  }

  private static final char[] HEX_ARRAY = "0123456789ABCDEF".toCharArray();

  public static String bytesToHex(byte[] bytes) {
    if (bytes == null)
      return "";
    char[] hexChars = new char[bytes.length * 2];
    for (int i = 0; i < bytes.length; i++) {
      int v = bytes[i] & 0xFF;
      hexChars[i * 2] = HEX_ARRAY[v >>> 4];
      hexChars[i * 2 + 1] = HEX_ARRAY[v & 0x0F];
    }
    return new String(hexChars);
  }

  /**
   * Check if the sec0sec1 data contains the 3k3y encrypted watermark at offset
   * 0xF70.
   * This watermark is "Encrypted 3K BLD".
   */
  public static boolean has3K3YEncryptedWatermark(byte[] sec0sec1) {
    if (sec0sec1 == null || sec0sec1.length < _3K3Y_KEY_OFFSET + ENCRYPTION_KEY_SIZE) {
      return false;
    }
    for (int i = 0; i < ENCRYPTION_KEY_SIZE; i++) {
      if (sec0sec1[_3K3Y_WATERMARK_OFFSET + i] != _3K3Y_ENCRYPTED_WATERMARK[i]) {
        return false;
      }
    }
    return true;
  }

  /**
   * Check if the sec0sec1 data contains the 3k3y decrypted watermark at offset
   * 0xF70.
   * This watermark is "Dncrypted 3K BLD" (already decrypted, no key needed).
   */
  public static boolean has3K3YDecryptedWatermark(byte[] sec0sec1) {
    if (sec0sec1 == null || sec0sec1.length < _3K3Y_WATERMARK_OFFSET + ENCRYPTION_KEY_SIZE) {
      return false;
    }
    for (int i = 0; i < ENCRYPTION_KEY_SIZE; i++) {
      if (sec0sec1[_3K3Y_WATERMARK_OFFSET + i] != _3K3Y_DECRYPTED_WATERMARK[i]) {
        return false;
      }
    }
    return true;
  }

  /**
   * Extract the D1 key from sec0sec1 data and convert it to the actual decryption
   * key.
   * The D1 value at offset 0xF80 needs to be encrypted with a specific key/IV to
   * get the real key.
   */
  public static byte[] convertD1ToKey(byte[] sec0sec1) throws IOException {
    if (sec0sec1 == null || sec0sec1.length < _3K3Y_KEY_OFFSET + ENCRYPTION_KEY_SIZE) {
      return null;
    }

    // Convert D1 to decryption key using AES encryption with the magic key/IV
    try {
      Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
      SecretKeySpec keySpec = new SecretKeySpec(_3K3Y_D1_KEY, "AES");
      IvParameterSpec ivSpec = new IvParameterSpec(_3K3Y_D1_IV);
      cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec);
      return cipher.doFinal(sec0sec1, _3K3Y_KEY_OFFSET, ENCRYPTION_KEY_SIZE);
    } catch (Exception e) {
      throw new IOException(getAppContext().getString(R.string.error_d1_key_conversion), e);
    }
  }

}
