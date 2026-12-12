package com.jhonju.ps3netsrv.server.io.chd;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.enums.CDSectorSize;
import com.jhonju.ps3netsrv.server.io.FileCustom;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

/** A read-only NETISO view over a CHD or its generated cuesheet. */
public final class ChdFile implements IFile {
  private static final String EXTENSION = ".chd";
  private final IFile source;
  private final Layout layout;
  private final String name;
  private final byte[] cue;
  private final byte[] hunk;
  private final Hunks hunks;
  private int cachedHunk = -1;
  private int trackIndex;
  private boolean closed;

  public static boolean hasExtension(String name) {
    return name != null && name.length() > EXTENSION.length()
        && name.regionMatches(true, name.length() - EXTENSION.length(), EXTENSION, 0, EXTENSION.length());
  }

  public static long listedLength(IFile file) {
    if (hasExtension(file.getName()) && file.isFile()) {
      try {
        // Directory entries may include filesystem links. Only probe CHD content in that directory.
        if (file instanceof FileCustom) {
          File path = ((FileCustom) file).getRealFile().getAbsoluteFile();
          if (!path.getParentFile().getCanonicalFile().equals(path.getCanonicalFile().getParentFile())) {
            return file.length();
          }
        }
        IFile source = file.openReadHandle();
        try {
          return decodedLength(source);
        } finally {
          if (source != file) source.close();
        }
      } catch (IOException | SecurityException e) {
        FileLogger.logWarning(getAppContext().getString(R.string.error_read_chd_metadata, file.getName()), e);
      }
    }
    return file.length();
  }

  public static long decodedLength(IFile source) throws IOException {
    return Layout.read(source).length;
  }

  /** Takes ownership of source on success. */
  public static ChdFile open(IFile source) throws IOException {
    return new ChdFile(source, Layout.read(source), source.getName(), null);
  }

  /** Takes ownership of source only when a cuesheet is returned. */
  static ChdFile openCue(IFile source, String name) throws IOException {
    Layout layout = Layout.read(source);
    byte[] cue = layout.cue(source.getName());
    return cue == null ? null : new ChdFile(source, layout, name, cue);
  }

  private ChdFile(IFile source, Layout layout, String name, byte[] cue) throws IOException {
    this.source = source;
    this.layout = layout;
    this.name = name;
    this.cue = cue;
    hunk = cue == null ? new byte[layout.hunkBytes] : null;
    hunks = cue == null ? new Hunks(source, layout) : null;
  }

  public CDSectorSize getSectorSize() {
    return cue == null ? layout.sectorSize : CDSectorSize.CD_SECTOR_2352;
  }

  public int getDataOffset() {
    return cue == null ? layout.dataOffset : 24;
  }

  public int getDataOffset(long sector) {
    return cue == null && layout.tracks != null ? findTrack(sector).type.dataOffset : getDataOffset();
  }

  @Override
  public int read(byte[] buffer, int offset, int length, long position) throws IOException {
    if (closed) throw new IOException(getAppContext().getString(R.string.error_chd_closed));
    if (offset < 0 || length < 0 || offset > buffer.length - length) throw new IndexOutOfBoundsException();
    if (position < 0) throw new IOException(getAppContext().getString(R.string.error_chd_read_position));
    if (length == 0) return 0;
    if (position >= length()) return -1;
    int count = (int) Math.min(length, length() - position);
    if (cue != null) {
      System.arraycopy(cue, (int) position, buffer, offset, count);
      return count;
    }
    return layout.tracks == null ? readRaw(buffer, offset, count, position) : readCd(buffer, offset, count, position);
  }

  private int readRaw(byte[] buffer, int offset, int count, long position) throws IOException {
    for (int copied = 0; copied < count;) {
      int inHunk = loadHunk(position + copied);
      int size = Math.min(count - copied, hunk.length - inHunk);
      System.arraycopy(hunk, inHunk, buffer, offset + copied, size);
      copied += size;
    }
    return count;
  }

  private int readCd(byte[] buffer, int offset, int count, long position) throws IOException {
    int sectorSize = layout.sectorSize.cdSectorSize;
    for (int copied = 0; copied < count;) {
      long sector = position / sectorSize;
      int inSector = (int) (position % sectorSize);
      int size = Math.min(count - copied, sectorSize - inSector);
      Layout.Track track = findTrack(sector);
      if (sector < track.dataStart || sector >= track.dataEnd) {
        Arrays.fill(buffer, offset + copied, offset + copied + size, (byte) 0);
      } else {
        int inHunk = loadHunk(track.storedOffset(sector)) + inSector;
        if (track.type == Layout.TrackType.AUDIO) {
          // CHD stores CD audio in big-endian order. BIN/CUE uses little endian.
          for (int i = 0; i < size; i++) buffer[offset + copied + i] = hunk[(inHunk + i) ^ 1];
        } else {
          System.arraycopy(hunk, inHunk, buffer, offset + copied, size);
        }
      }
      position += size;
      copied += size;
    }
    return count;
  }

  private Layout.Track findTrack(long sector) {
    if (trackIndex > 0 && sector < layout.tracks.get(trackIndex - 1).dataEnd) trackIndex = 0;
    while (trackIndex + 1 < layout.tracks.size() && sector >= layout.tracks.get(trackIndex).dataEnd) {
      trackIndex++;
    }
    return layout.tracks.get(trackIndex);
  }

  private int loadHunk(long position) throws IOException {
    int index = (int) (position / hunk.length);
    if (index != cachedHunk) {
      cachedHunk = -1;
      hunks.read(index, hunk);
      cachedHunk = index;
    }
    return (int) (position % hunk.length);
  }

  @Override
  public void close() throws IOException {
    if (closed) return;
    closed = true;
    if (hunks != null) hunks.close();
    source.close();
  }

  @Override public long length() { return cue == null ? layout.length : cue.length; }
  @Override public long lastModified() { return source.lastModified(); }
  @Override public String getName() { return name; }
  @Override public boolean exists() { return source.exists(); }
  @Override public boolean isFile() { return true; }
  @Override public boolean isDirectory() { return false; }
  @Override public boolean delete() { return false; }
  @Override public boolean createFile(String name) { return false; }
  @Override public boolean createDirectory(String name) { return false; }
  @Override public IFile findFile(String name) { return null; }
  @Override public IFile[] listFiles() { return null; }
  @Override public String[] list() { return null; }
  @Override public void write(byte[] buffer) throws IOException {
    throw new IOException(getAppContext().getString(R.string.error_chd_read_only));
  }

}
