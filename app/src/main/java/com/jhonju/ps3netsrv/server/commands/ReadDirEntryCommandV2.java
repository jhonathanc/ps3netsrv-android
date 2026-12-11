package com.jhonju.ps3netsrv.server.commands;

import android.os.Build;

import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.charset.StandardCharsets;
import com.jhonju.ps3netsrv.server.io.FileCustom;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.io.chd.ChdFile;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;

public class ReadDirEntryCommandV2 extends ReadDirEntryCommand {
  private static final int HEADER_LENGTH = 35;

  public ReadDirEntryCommandV2(Context ctx) {
    super(ctx);
  }

  private static class ReadDirEntryResultV2 implements IResult {
    private final long size;
    private final long modifiedTime;
    private final long creationTime;
    private final long accessedTime;
    private final boolean directory;
    private final byte[] name;

    ReadDirEntryResultV2() {
      this(ERROR_CODE, 0L, 0L, 0L, false, "");
    }

    ReadDirEntryResultV2(long size, long modifiedTime, long creationTime, long accessedTime,
        boolean directory, String name) {
      this.size = size;
      this.modifiedTime = modifiedTime;
      this.creationTime = creationTime;
      this.accessedTime = accessedTime;
      this.directory = directory;
      this.name = name.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public byte[] toByteArray() {
      return ByteBuffer.allocate(HEADER_LENGTH + name.length)
          .putLong(size).putLong(modifiedTime).putLong(creationTime).putLong(accessedTime)
          .putShort((short) name.length).put((byte) (directory ? 1 : 0)).put(name).array();
    }
  }

  @Override
  protected IResult resultFor(IFile entry) {
    if (entry == null) return new ReadDirEntryResultV2();

    long modified = entry.lastModified() / MILLISECONDS_IN_SECOND;
    long created = 0;
    long accessed = 0;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && entry instanceof FileCustom) {
      try {
        BasicFileAttributes attrs = Files.readAttributes(((FileCustom) entry).getRealFile().toPath(),
            BasicFileAttributes.class);
        modified = attrs.lastModifiedTime().toMillis() / MILLISECONDS_IN_SECOND;
        created = attrs.creationTime().toMillis() / MILLISECONDS_IN_SECOND;
        accessed = attrs.lastAccessTime().toMillis() / MILLISECONDS_IN_SECOND;
      } catch (IOException | SecurityException e) {
        FileLogger.logError(e);
      }
    }

    boolean directory = entry.isDirectory();
    return new ReadDirEntryResultV2(directory ? EMPTY_SIZE : ChdFile.listedLength(entry), modified,
        created != 0 ? created : modified, accessed != 0 ? accessed : modified, directory, entry.getName());
  }
}
