package com.jhonju.ps3netsrv.server.commands;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.io.FileCustom;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.utils.BinaryUtils;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.IOException;
import java.util.Arrays;
import java.util.Set;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

public class GetDirSizeCommand extends FileCommand {

  public GetDirSizeCommand(Context ctx, short filePathLength) {
    super(ctx, filePathLength);
    ERROR_CODE_BYTEARRAY = BinaryUtils.longToBytesBE(ERROR_CODE);
  }

  @Override
  public void executeTask() throws IOException, PS3NetSrvException {
    Set<IFile> files = getFile();
    long size = files.isEmpty() ? ERROR_CODE : 0;
    try {
      for (IFile file : files) {
        if (file instanceof FileCustom && file.isDirectory()) {
          try (IFile root = ((FileCustom) file).scopedToTree()) {
            size += calculateFileSize(root);
          }
        } else {
          size += calculateFileSize(file);
        }
      }
    } catch (IOException e) {
      FileLogger.logWarning(ctx.getAndroidContext().getString(R.string.error_directory_size), e);
      size = ERROR_CODE;
    } finally {
      Context.closeFiles(files);
    }
    send(BinaryUtils.longToBytesBE(size));
  }

  private static long calculateFileSize(IFile file) throws IOException {
    if (!file.isDirectory()) return file.storageLength();
    IFile[] children = file.listFiles();
    if (children == null) {
      throw new IOException(getAppContext().getString(R.string.error_list_directory_named, file.getName()));
    }
    try {
      long size = 0;
      for (IFile child : children) {
        size += calculateFileSize(child);
      }
      return size;
    } finally {
      Context.closeFiles(Arrays.asList(children));
    }
  }
}
