package com.jhonju.ps3netsrv.server.io;

import com.jhonju.ps3netsrv.server.charset.StandardCharsets;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.Locale;
import java.util.TimeZone;

/** Serializes the ISO 9660 and Joliet descriptors for a virtual disc. */
final class VirtualIsoDescriptors {
  private static final int SECTOR_SIZE = 2048;
  private static final int PRIMARY_DESCRIPTOR_LBA = 16;
  private static final int JOLIET_DESCRIPTOR_LBA = 17;
  private static final int TERMINATOR_LBA = 18;
  private static final int VOLUME_IDENTIFIER_OFFSET = 0x28;
  private static final int VOLUME_IDENTIFIER_SIZE = 32;
  private static final int ROOT_DIRECTORY_OFFSET = 0x9c;
  private static final int ROOT_DIRECTORY_SIZE = 34;
  private static final int VOLUME_SET_IDENTIFIER_OFFSET = 0xbe;
  private static final int VOLUME_CREATION_TIME_OFFSET = 0x32d;
  private static final int VOLUME_MODIFICATION_TIME_OFFSET = 0x33e;
  private static final int VOLUME_EXPIRATION_TIME_OFFSET = 0x34f;
  private static final int VOLUME_EFFECTIVE_TIME_OFFSET = 0x360;
  private static final int FILE_STRUCTURE_VERSION_OFFSET = 0x371;
  private static final byte[] STANDARD_ID = "CD001".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] JOLIET_ESCAPE_SEQUENCE = "%/E".getBytes(StandardCharsets.US_ASCII);
  private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

  private VirtualIsoDescriptors() {
  }

  static void write(ByteBuffer buffer, String volumeName, int volumeSectors,
      byte[] primaryRootRecord, byte[] jolietRootRecord, int primaryPathTableSize, int primaryPathTableLba,
      int primaryPathTableSectors, int jolietPathTableSize, int jolietPathTableLba, int jolietPathTableSectors) {
    ByteBuffer image = buffer.duplicate();
    Calendar creationTime = new GregorianCalendar(UTC);
    byte[] primaryName = volumeName.toUpperCase(Locale.US).getBytes(StandardCharsets.US_ASCII);
    byte[] jolietName = VirtualIsoJolietNames.volumeIdentifier(volumeName, VOLUME_IDENTIFIER_SIZE / 2);

    image.position(PRIMARY_DESCRIPTOR_LBA * SECTOR_SIZE);
    image.put(volumeDescriptor(false, primaryName, volumeSectors, primaryRootRecord, primaryPathTableSize,
        primaryPathTableLba, primaryPathTableSectors, creationTime));
    image.position(JOLIET_DESCRIPTOR_LBA * SECTOR_SIZE);
    image.put(volumeDescriptor(true, jolietName, volumeSectors, jolietRootRecord, jolietPathTableSize,
        jolietPathTableLba, jolietPathTableSectors, creationTime));
    image.position(TERMINATOR_LBA * SECTOR_SIZE);
    ByteBuffer terminator = ByteBuffer.allocate(SECTOR_SIZE);
    terminator.put((byte) 0xff).put(STANDARD_ID).put((byte) 1);
    image.put(terminator.array());
  }

  private static byte[] volumeDescriptor(boolean joliet, byte[] volumeName, int volumeSectors, byte[] rootRecord,
      int pathTableSize, int pathTableLba, int pathTableSectors, Calendar creationTime) {
    ByteBuffer descriptor = ByteBuffer.allocate(SECTOR_SIZE);
    byte[] fields = descriptor.array();
    descriptor.put((byte) (joliet ? 2 : 1)).put(STANDARD_ID).put((byte) 1);
    if (joliet) {
      descriptor.position(0x58);
      descriptor.put(JOLIET_ESCAPE_SEQUENCE);
    } else {
      // ECMA-119 uses spaces for primary text fields and zeros for Joliet text fields.
      Arrays.fill(fields, 0x08, VOLUME_IDENTIFIER_OFFSET + VOLUME_IDENTIFIER_SIZE, (byte) ' ');
      Arrays.fill(fields, VOLUME_SET_IDENTIFIER_OFFSET, VOLUME_CREATION_TIME_OFFSET, (byte) ' ');
    }

    System.arraycopy(volumeName, 0, fields, VOLUME_IDENTIFIER_OFFSET, Math.min(volumeName.length, VOLUME_IDENTIFIER_SIZE));
    descriptor.order(ByteOrder.LITTLE_ENDIAN).putInt(0x50, volumeSectors);
    descriptor.order(ByteOrder.BIG_ENDIAN).putInt(0x54, volumeSectors);
    descriptor.order(ByteOrder.LITTLE_ENDIAN).putShort(0x78, (short) 1);
    descriptor.order(ByteOrder.BIG_ENDIAN).putShort(0x7a, (short) 1);
    descriptor.order(ByteOrder.LITTLE_ENDIAN).putShort(0x7c, (short) 1);
    descriptor.order(ByteOrder.BIG_ENDIAN).putShort(0x7e, (short) 1);
    descriptor.order(ByteOrder.LITTLE_ENDIAN).putShort(0x80, (short) SECTOR_SIZE);
    descriptor.order(ByteOrder.BIG_ENDIAN).putShort(0x82, (short) SECTOR_SIZE);
    descriptor.order(ByteOrder.LITTLE_ENDIAN).putInt(0x84, pathTableSize).putInt(0x8c, pathTableLba);
    descriptor.order(ByteOrder.BIG_ENDIAN).putInt(0x88, pathTableSize).putInt(0x94, pathTableLba + pathTableSectors);

    System.arraycopy(rootRecord, 0, fields, ROOT_DIRECTORY_OFFSET, ROOT_DIRECTORY_SIZE);
    fields[ROOT_DIRECTORY_OFFSET] = ROOT_DIRECTORY_SIZE;

    descriptor.position(VOLUME_CREATION_TIME_OFFSET);
    int year = creationTime.get(Calendar.YEAR);
    writeTwoDigits(descriptor, year / 100);
    writeTwoDigits(descriptor, year % 100);
    writeTwoDigits(descriptor, creationTime.get(Calendar.MONTH) + 1);
    writeTwoDigits(descriptor, creationTime.get(Calendar.DAY_OF_MONTH));
    writeTwoDigits(descriptor, creationTime.get(Calendar.HOUR_OF_DAY));
    writeTwoDigits(descriptor, creationTime.get(Calendar.MINUTE));
    writeTwoDigits(descriptor, creationTime.get(Calendar.SECOND));
    writeTwoDigits(descriptor, creationTime.get(Calendar.MILLISECOND) / 10);
    descriptor.put((byte) 0); // UTC offset, in 15-minute increments.
    Arrays.fill(fields, VOLUME_MODIFICATION_TIME_OFFSET, VOLUME_MODIFICATION_TIME_OFFSET + 16, (byte) '0');
    Arrays.fill(fields, VOLUME_EXPIRATION_TIME_OFFSET, VOLUME_EXPIRATION_TIME_OFFSET + 16, (byte) '0');
    Arrays.fill(fields, VOLUME_EFFECTIVE_TIME_OFFSET, VOLUME_EFFECTIVE_TIME_OFFSET + 16, (byte) '0');
    fields[FILE_STRUCTURE_VERSION_OFFSET] = 1;
    return fields;
  }

  private static void writeTwoDigits(ByteBuffer descriptor, int value) {
    descriptor.put((byte) ('0' + value / 10)).put((byte) ('0' + value % 10));
  }
}
