package com.jhonju.ps3netsrv.server.commands;

import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.benchmark.BenchmarkDisc;
import com.jhonju.ps3netsrv.server.charset.StandardCharsets;
import com.jhonju.ps3netsrv.server.enums.CDSectorSize;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.io.VirtualIsoFile;
import com.jhonju.ps3netsrv.server.io.chd.ChdFile;
import com.jhonju.ps3netsrv.server.utils.FileLogger;
import com.jhonju.ps3netsrv.R;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;

public class OpenFileCommand extends FileCommand {

  private static final int RESULT_LENGTH = 16;
  private static final long CD_MAXIMUM_SIZE = 0x35000000L;
  private static final int FIRST_VOLUME_DESCRIPTOR = 16;
  private static final int[] CD_DATA_OFFSETS = {0, 4, 8, 12, 16, 24};
  private static final int MAX_CD_HEADER = 44;
  private static final String PLAYSTATION_IDENTIFIER = "PLAYSTATION ";
  private static final String CD001_IDENTIFIER = "CD001";

  public OpenFileCommand(Context ctx, short filePathLength) {
    super(ctx, filePathLength);
  }

  private static class OpenFileResult implements IResult {
    private long aFileSize = ERROR_CODE;
    private long bModifiedTime = ERROR_CODE;

    public OpenFileResult() {
    }

    public OpenFileResult(long fileSize, long modifiedTime) {
      this.aFileSize = fileSize;
      this.bModifiedTime = modifiedTime;
    }

    public byte[] toByteArray() throws IOException {
      return ByteBuffer.allocate(RESULT_LENGTH)
          .putLong(aFileSize).putLong(bModifiedTime).array();
    }
  }

  @Override
  protected void sendPathError() throws IOException, PS3NetSrvException {
    send(new OpenFileResult());
  }

  @Override
  public void executeTask() throws IOException, PS3NetSrvException {
    String path = receivePath();
    ctx.setFile(null);
    if (virtualIsoPs3Mode == null && "CLOSEFILE".equals(path)) {
      send(new OpenFileResult(ERROR_CODE, 0));
      return;
    }
    Set<IFile> files = resolveReadPath(path);
    if (files.isEmpty()) {
      send(new OpenFileResult());
      throw new PS3NetSrvException(ctx.getAndroidContext().getString(R.string.error_open_file_not_exists));
    }

    // Use the first file in the set, or iterate if needed.
    // For OpenFile, we typically expect one valid file.
    IFile file = files.iterator().next();

    String upperPath = requestedPath == null ? "" : requestedPath.toUpperCase(Locale.US);
    boolean isGamesFolder = upperPath.startsWith("/GAMES/") || upperPath.startsWith("GAMES/");

    if (virtualIsoPs3Mode != null || (isGamesFolder && file.isDirectory())) {
      try {
        if (!file.isDirectory()) {
          throw new IOException(ctx.getAndroidContext().getString(R.string.error_virtual_iso_source_not_directory));
        }
        file = new VirtualIsoFile(file, ctx.getAndroidContext(), virtualIsoPs3Mode);
      } catch (IOException e) {
        FileLogger.logError(e);
        ctx.setFile(null);
        send(new OpenFileResult());
        throw new PS3NetSrvException(e.getMessage());
      } finally {
        Context.closeFiles(files);
      }

      Set<IFile> newFiles = new java.util.HashSet<>();
      newFiles.add(file);
      files = newFiles;
    } else if (!file.isFile()) {
      Context.closeFiles(files);
      send(new OpenFileResult());
      throw new PS3NetSrvException(ctx.getAndroidContext().getString(R.string.error_open_file_not_exists));
    } else {
      if (files.size() > 1) {
        files.remove(file);
        Context.closeFiles(files);
      }
      if (ChdFile.hasExtension(file.getName())) {
        try {
          file = ChdFile.open(file);
        } catch (IOException | SecurityException e) {
          Context.closeFile(file);
          FileLogger.logError(ctx.getAndroidContext().getString(R.string.error_open_chd, path), e);
          send(new OpenFileResult());
          throw new PS3NetSrvException(e.getMessage());
        }
      }
      files = Collections.singleton(file);
    }

    ctx.setFile(files);

    try {
      determineCdSectorSize(file);
    } catch (IOException e) {
      FileLogger.logError(e);
      ctx.setFile(null);
      send(new OpenFileResult());
      throw new PS3NetSrvException(ctx.getAndroidContext().getString(R.string.error_cd_sector_size));
    }

    send(new OpenFileResult(file.length(), file.lastModified() / MILLISECONDS_IN_SECOND));
  }

  private void determineCdSectorSize(IFile file) throws IOException {
    if (file instanceof BenchmarkDisc) {
      ctx.setCdSectorSize(CDSectorSize.CD_SECTOR_2048, 0);
      return;
    }
    if (file instanceof ChdFile) {
      ChdFile chd = (ChdFile) file;
      ctx.setCdSectorSize(chd.getSectorSize(), chd.getDataOffset());
      return;
    }
    ctx.setCdSectorSize(CDSectorSize.CD_SECTOR_2352, 24);
    long fileLength = file.length();
    if (fileLength > CD_MAXIMUM_SIZE) return;

    byte[] header = new byte[MAX_CD_HEADER];
    for (CDSectorSize cdSec : CDSectorSize.values()) {
      long descriptor = (long) cdSec.cdSectorSize * FIRST_VOLUME_DESCRIPTOR;
      if (descriptor >= fileLength) continue;
      int count = 0;
      while (count < header.length) {
        int read = file.read(header, count, header.length - count, descriptor + count);
        if (read <= 0) break;
        count += read;
      }
      for (int dataOffset : CD_DATA_OFFSETS) {
        if (dataOffset + 2048 > cdSec.cdSectorSize) break;
        boolean iso = count >= dataOffset + 6 && CD001_IDENTIFIER.equals(
            new String(header, dataOffset + 1, 5, StandardCharsets.US_ASCII));
        boolean playstation = count >= dataOffset + 20 && PLAYSTATION_IDENTIFIER.equals(
            new String(header, dataOffset + 8, 12, StandardCharsets.US_ASCII));
        if (iso || playstation) {
          ctx.setCdSectorSize(cdSec, dataOffset);
          return;
        }
      }
    }
  }
}
