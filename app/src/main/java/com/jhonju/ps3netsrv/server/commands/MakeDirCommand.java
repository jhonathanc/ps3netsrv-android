package com.jhonju.ps3netsrv.server.commands;

import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.utils.FileLogger;
import com.jhonju.ps3netsrv.R;
import java.io.IOException;

public class MakeDirCommand extends FileCommand {

  public MakeDirCommand(Context ctx, short filePathLength) {
    super(ctx, filePathLength);
  }

  @Override
  public void executeTask() throws PS3NetSrvException, IOException {
    String path = receivePath();
    if (ctx.isReadOnly()) {
      send(ERROR_CODE_BYTEARRAY);
      throw new PS3NetSrvException(ctx.getAndroidContext().getString(R.string.error_make_dir_readonly));
    }

    boolean success = false;
    synchronized (MUTATION_LOCK) {
      try (IFile parent = path.isEmpty() ? null : resolveFirstPath(path, true)) {
        if (parent != null && parent.isDirectory()) {
          IFile.requireChildName(fileName);
          success = parent.createDirectory(fileName);
        }
      } catch (IOException | SecurityException e) {
        FileLogger.logWarning(ctx.getAndroidContext().getString(R.string.error_create_directory, path), e);
      }
    }

    send(success ? SUCCESS_CODE_BYTEARRAY : ERROR_CODE_BYTEARRAY);
  }
}
