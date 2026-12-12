package com.jhonju.ps3netsrv.server.io.chd;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.charset.StandardCharsets;
import com.jhonju.ps3netsrv.server.enums.CDSectorSize;
import com.jhonju.ps3netsrv.server.io.IFile;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

/** The disc layout can be read without decompressing the CHD hunk map. */
final class Layout {
  private static final long MAGIC = 0x4d436f6d70724844L; // MComprHD
  private static final int HEADER_BYTES = 124;
  private static final int CD_FRAME_BYTES = 2448;
  private static final int MAX_HUNK_BYTES = 1024 * 1024;
  private static final int MAX_HUNKS = 1 << 25;
  private static final int TRACK_METADATA = 0x43485452; // CHTR
  private static final int TRACK_METADATA_V2 = 0x43485432; // CHT2
  private static final int SESSION_METADATA = 0x43485345; // CHSE
  private static final int MAX_TRACKS = 99;
  private static final Pattern TRACK = Pattern.compile(
      "TRACK:(\\d+) TYPE:(\\S+) SUBTYPE:\\S+ FRAMES:(\\d+)"
          + "(?: PREGAP:(\\d+) PGTYPE:(\\S+) PGSUB:\\S+ POSTGAP:(\\d+))?");

  final int hunkBytes;
  final int hunkCount;
  final long mapOffset;
  final int[] codecs;
  final long length;
  final CDSectorSize sectorSize;
  final int dataOffset;
  final List<Track> tracks;

  private Layout(int hunkBytes, int hunkCount, long mapOffset, int[] codecs, long length,
      CDSectorSize sectorSize, int dataOffset, List<Track> tracks) {
    this.hunkBytes = hunkBytes;
    this.hunkCount = hunkCount;
    this.mapOffset = mapOffset;
    this.codecs = codecs;
    this.length = length;
    this.sectorSize = sectorSize;
    this.dataOffset = dataOffset;
    this.tracks = tracks;
  }

  static Layout read(IFile file) throws IOException {
    long fileSize = file.storageLength();
    ByteBuffer header = read(file, 0, HEADER_BYTES);
    if (header.getLong() != MAGIC || header.getInt() != HEADER_BYTES || header.getInt() != 5) {
      throw new IOException(getAppContext().getString(R.string.error_chd_version));
    }
    long logicalBytes = header.getLong(32);
    long mapOffset = header.getLong(40);
    long metadataOffset = header.getLong(48);
    int hunkBytes = header.getInt(56);
    int unitBytes = header.getInt(60);
    for (int i = 104; i < HEADER_BYTES; i++) {
      if (header.get(i) != 0) {
        throw new IOException(getAppContext().getString(R.string.error_chd_parent_unsupported));
      }
    }
    if (logicalBytes <= 0 || mapOffset < HEADER_BYTES || mapOffset >= fileSize
        || hunkBytes <= 0 || hunkBytes > MAX_HUNK_BYTES || unitBytes <= 0
        || hunkBytes % unitBytes != 0 || logicalBytes % unitBytes != 0) {
      throw new IOException(getAppContext().getString(R.string.error_chd_geometry));
    }

    long totalHunks = (logicalBytes - 1) / hunkBytes + 1;
    if (totalHunks > MAX_HUNKS) throw new IOException(getAppContext().getString(R.string.error_chd_hunk_limit));
    int hunkCount = (int) totalHunks;
    int[] codecs = { header.getInt(16), header.getInt(20), header.getInt(24), header.getInt(28) };
    for (int codec : codecs) {
      if (!Codecs.supports(codec)) {
        throw new IOException(getAppContext().getString(R.string.error_chd_codec, Codecs.codecName(codec)));
      }
    }
    if (unitBytes == CDSectorSize.CD_SECTOR_2048.cdSectorSize) {
      return new Layout(hunkBytes, hunkCount, mapOffset, codecs, logicalBytes, CDSectorSize.CD_SECTOR_2048, 0, null);
    }
    if (unitBytes != CD_FRAME_BYTES) {
      throw new IOException(getAppContext().getString(R.string.error_chd_sector_size, unitBytes));
    }

    List<Track> tracks = new ArrayList<>();
    long storedSector = 0;
    long discSector = 0;
    long storedFrames = logicalBytes / CD_FRAME_BYTES;
    CDSectorSize sectorSize = null;
    int sessions = 0;
    for (int entries = 0; metadataOffset != 0; entries++) {
      if (entries >= 256 || metadataOffset < HEADER_BYTES || metadataOffset > fileSize - 16) {
        throw new IOException(getAppContext().getString(R.string.error_chd_metadata_chain));
      }
      ByteBuffer entry = read(file, metadataOffset, 16);
      int tag = entry.getInt();
      int size = entry.getInt() & 0xffffff;
      long valueOffset = metadataOffset + 16;
      metadataOffset = entry.getLong();
      if (size > fileSize - valueOffset) {
        throw new IOException(getAppContext().getString(R.string.error_chd_metadata_truncated));
      }
      if (tag == SESSION_METADATA && ++sessions > 1) {
        throw new IOException(getAppContext().getString(R.string.error_chd_multisession_unsupported));
      }
      if (tag != TRACK_METADATA && tag != TRACK_METADATA_V2) continue;
      if (size == 0 || size > 256 || tracks.size() >= MAX_TRACKS) {
        throw new IOException(getAppContext().getString(R.string.error_chd_track_metadata_size));
      }

      String value = new String(read(file, valueOffset, size).array(), StandardCharsets.US_ASCII).trim();
      Matcher track = TRACK.matcher(value);
      if (!track.matches() || (track.group(4) != null) != (tag == TRACK_METADATA_V2)
          || number(track.group(1)) != tracks.size() + 1) {
        throw new IOException(getAppContext().getString(R.string.error_chd_track_metadata));
      }
      TrackType type = TrackType.parse(track.group(2));
      int frames = number(track.group(3));
      int pregap = number(track.group(4));
      String pregapType = track.group(5);
      int postgap = number(track.group(6));
      boolean first = tracks.isEmpty();
      boolean storedPregap = pregap > 0 && pregapType.startsWith("V");
      long paddedFrames = (frames + 3L) & ~3L;
      if (frames == 0 || paddedFrames > storedFrames - storedSector
          || (storedPregap && (pregap >= frames || TrackType.parse(pregapType.substring(1)) != type))) {
        throw new IOException(getAppContext().getString(R.string.error_chd_track_geometry));
      }
      if (first) sectorSize = type.sectorSize;
      if (type.sectorSize != sectorSize) {
        throw new IOException(getAppContext().getString(R.string.error_chd_mixed_sector_sizes));
      }

      // The first track starts at INDEX 01. Later synthetic gaps occupy disc sectors only.
      int skip = first && storedPregap ? pregap : 0;
      long dataStart = discSector + (!first && !storedPregap ? pregap : 0);
      long index = first ? 0 : discSector + pregap;
      long dataEnd = dataStart + frames - skip;
      tracks.add(new Track(type, discSector, dataStart, dataEnd, storedSector + skip, index));
      discSector = dataEnd + postgap;
      storedSector += paddedFrames;
    }
    if (tracks.isEmpty() || storedSector != storedFrames) {
      throw new IOException(getAppContext().getString(R.string.error_chd_tracks_incomplete));
    }
    return new Layout(hunkBytes, hunkCount, mapOffset, codecs, discSector * sectorSize.cdSectorSize, sectorSize,
        tracks.get(0).type.dataOffset, tracks);
  }

  byte[] cue(String imageName) {
    if (tracks == null || tracks.size() < 2 || tracks.get(0).type == TrackType.AUDIO) return null;
    StringBuilder cue = new StringBuilder("FILE \"")
        .append(imageName.replace('"', '_').replace('\r', '_').replace('\n', '_')).append("\" BINARY\r\n");
    for (int i = 0; i < tracks.size(); i++) {
      Track track = tracks.get(i);
      cue.append(String.format(Locale.US, "  TRACK %02d %s\r\n", i + 1, track.type.cueType));
      if (track.start < track.index) appendIndex(cue, 0, track.start);
      appendIndex(cue, 1, track.index);
    }
    return cue.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static void appendIndex(StringBuilder cue, int index, long sector) {
    cue.append(String.format(Locale.US, "    INDEX %02d %02d:%02d:%02d\r\n",
        index, sector / 4500, sector / 75 % 60, sector % 75));
  }

  private static ByteBuffer read(IFile file, long position, int length) throws IOException {
    byte[] buffer = new byte[length];
    readFully(file, position, buffer, length);
    return ByteBuffer.wrap(buffer);
  }

  static void readFully(IFile file, long position, byte[] buffer, int length) throws IOException {
    int count = 0;
    while (count < length) {
      int read = file.read(buffer, count, length - count, position + count);
      if (read <= 0) throw new EOFException(getAppContext().getString(R.string.error_chd_image_truncated));
      count += read;
    }
  }

  private static int number(String value) throws IOException {
    if (value == null) return 0;
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      throw new IOException(getAppContext().getString(R.string.error_chd_track_number), e);
    }
  }

  enum TrackType {
    MODE1(CDSectorSize.CD_SECTOR_2048, 0, "MODE1/2048"),
    MODE1_RAW(CDSectorSize.CD_SECTOR_2352, 16, "MODE1/2352"),
    MODE2(CDSectorSize.CD_SECTOR_2336, 8, "MODE2/2336"),
    MODE2_FORM1(CDSectorSize.CD_SECTOR_2048, 0, "MODE2/2048"),
    MODE2_FORM_MIX(CDSectorSize.CD_SECTOR_2336, 8, "MODE2/2336"),
    MODE2_RAW(CDSectorSize.CD_SECTOR_2352, 24, "MODE2/2352"),
    AUDIO(CDSectorSize.CD_SECTOR_2352, 0, "AUDIO");

    final CDSectorSize sectorSize;
    final int dataOffset;
    final String cueType;

    TrackType(CDSectorSize sectorSize, int dataOffset, String cueType) {
      this.sectorSize = sectorSize;
      this.dataOffset = dataOffset;
      this.cueType = cueType;
    }

    static TrackType parse(String value) throws IOException {
      try {
        return valueOf(value);
      } catch (IllegalArgumentException e) {
        throw new IOException(getAppContext().getString(R.string.error_chd_track_type, value), e);
      }
    }
  }

  static final class Track {
    final TrackType type;
    final long start;
    final long dataStart;
    final long dataEnd;
    final long storedStart;
    final long index;

    Track(TrackType type, long start, long dataStart, long dataEnd, long storedStart, long index) {
      this.type = type;
      this.start = start;
      this.dataStart = dataStart;
      this.dataEnd = dataEnd;
      this.storedStart = storedStart;
      this.index = index;
    }

    long storedOffset(long discSector) {
      return (storedStart + discSector - dataStart) * CD_FRAME_BYTES;
    }
  }
}
