package com.jhonju.ps3netsrv.server.commands;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.IOException;
import java.util.Set;

public class DeleteFileCommand extends FileCommand {
  private final boolean directory;

  public DeleteFileCommand(Context ctx, short filePathLength, boolean directory) {
    super(ctx, filePathLength);
    this.directory = directory;
  }

  @Override
  public void executeTask() throws PS3NetSrvException, IOException {
    if (ctx.isReadOnly()) {
      send(ERROR_CODE_BYTEARRAY);
      throw new PS3NetSrvException(ctx.getAndroidContext().getString(R.string.error_delete_file_readonly));
    }
    String path = receivePath();
    if (path.isEmpty()) {
      send(ERROR_CODE_BYTEARRAY);
      return;
    }

    boolean deleted = false;
    synchronized (MUTATION_LOCK) {
      try {
        Set<IFile> files = resolvePath(path, false);
        try {
          for (IFile file : files) {
            deleted |= directory ? file.deleteEmptyDirectory() : file.isFile() && file.delete();
          }
        } finally {
          Context.closeFiles(files);
        }
      } catch (IOException | SecurityException e) {
        FileLogger.logWarning("Unable to delete " + path, e);
      }
    }
    send(deleted ? SUCCESS_CODE_BYTEARRAY : ERROR_CODE_BYTEARRAY);
  }
}
