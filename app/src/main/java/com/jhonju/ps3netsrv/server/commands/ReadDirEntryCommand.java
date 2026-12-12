package com.jhonju.ps3netsrv.server.commands;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.charset.StandardCharsets;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.io.chd.ChdFile;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.IOException;
import java.nio.ByteBuffer;

public class ReadDirEntryCommand extends AbstractCommand {
  private static final int HEADER_LENGTH = 11;

  public ReadDirEntryCommand(Context ctx) {
    super(ctx);
  }

  private static class ReadDirEntryResult implements IResult {
    private final long size;
    private final boolean directory;
    private final byte[] name;

    ReadDirEntryResult() {
      this(ERROR_CODE, false, "");
    }

    ReadDirEntryResult(long size, boolean directory, String name) {
      this.size = size;
      this.directory = directory;
      this.name = name.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public byte[] toByteArray() {
      return ByteBuffer.allocate(HEADER_LENGTH + name.length)
          .putLong(size).putShort((short) name.length)
          .put((byte) (directory ? 1 : 0)).put(name).array();
    }
  }

  @Override
  public void executeTask() throws IOException, PS3NetSrvException {
    IFile entry;
    try {
      entry = ctx.nextDirectoryEntry();
    } catch (IOException | SecurityException e) {
      FileLogger.logWarning(ctx.getAndroidContext().getString(R.string.error_list_directory), e);
      ctx.setDirectories(null);
      entry = null;
    }
    try {
      send(resultFor(entry));
    } finally {
      Context.closeFile(entry);
    }
  }

  protected IResult resultFor(IFile entry) {
    if (entry == null) return new ReadDirEntryResult();
    boolean directory = entry.isDirectory();
    return new ReadDirEntryResult(directory ? EMPTY_SIZE : ChdFile.listedLength(entry), directory, entry.getName());
  }
}
