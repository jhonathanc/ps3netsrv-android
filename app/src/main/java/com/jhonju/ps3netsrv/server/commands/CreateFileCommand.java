package com.jhonju.ps3netsrv.server.commands;

import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.R;

import java.io.IOException;
import java.io.OutputStream;

public class CreateFileCommand extends FileCommand {

  public CreateFileCommand(Context ctx, short filePathLength) {
    super(ctx, filePathLength);
  }

  @Override
  public void executeTask() throws PS3NetSrvException, IOException {
    String path = receivePath();
    ctx.setWriteStream(null);
    if (ctx.isReadOnly()) {
      send(ERROR_CODE_BYTEARRAY);
      throw new PS3NetSrvException(ctx.getAndroidContext().getString(R.string.error_create_file_readonly));
    }

    try {
      synchronized (MUTATION_LOCK) {
        try (IFile parent = path.isEmpty() ? null : resolveFirstPath(path, true)) {
          if (parent == null || !parent.isDirectory()) {
            throw new IOException(ctx.getAndroidContext().getString(R.string.error_create_file_generic, path));
          }
          OutputStream destination = parent.openForWrite(fileName);
          ctx.setWriteStream(destination);
        }
      }
    } catch (IOException ex) {
      ctx.setWriteStream(null);
      send(ERROR_CODE_BYTEARRAY);
      throw new PS3NetSrvException(ex.getMessage());
    }
    send(SUCCESS_CODE_BYTEARRAY);
  }
}
