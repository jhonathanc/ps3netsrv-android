package com.jhonju.ps3netsrv.server.commands;

import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.io.chd.ChdFile;
import com.jhonju.ps3netsrv.server.utils.BinaryUtils;
import com.jhonju.ps3netsrv.R;

import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Set;

public class ReadCD2048Command extends AbstractCommand {
  private static final int MAX_SECTORS = BinaryUtils.BUFFER_SIZE / BinaryUtils.SECTOR_SIZE;

  private final int startSector;
  private final int sectorCount;

  public ReadCD2048Command(Context ctx, int startSector, int sectorCount) {
    super(ctx);
    this.startSector = startSector;
    this.sectorCount = sectorCount;
  }

  @Override
  public void executeTask() throws IOException {
    if (sectorCount < 0 || sectorCount > MAX_SECTORS) {
      throw new IOException(ctx.getAndroidContext().getString(R.string.error_too_many_sectors));
    }
    Set<IFile> files = ctx.getFile();
    if (files == null || files.isEmpty()) {
      throw new IOException(ctx.getAndroidContext().getString(R.string.error_file_null));
    }
    if (sectorCount == 0) {
      ctx.getOutputStream().flush();
      return;
    }
    IFile file = files.iterator().next();
    int sectorSize = ctx.getCdSectorSize().cdSectorSize;
    long firstSector = startSector & 0xffffffffL;
    final int dataSize = BinaryUtils.SECTOR_SIZE;
    byte[] buffer = ctx.getOutputBuffer();
    long started = ctx.startBenchmarkTransfer();
    for (int sector = 0; sector < sectorCount; sector++) {
      long sectorNumber = firstSector + sector;
      int dataOffset = file instanceof ChdFile ? ((ChdFile) file).getDataOffset(sectorNumber) : ctx.getCdDataOffset();
      long offset = sectorNumber * sectorSize + dataOffset;
      int count = 0;
      int bufferOffset = sector * dataSize;
      while (count < dataSize) {
        int read = file.read(buffer, bufferOffset + count, dataSize - count, offset + count);
        if (read <= 0) {
          throw new EOFException(ctx.getAndroidContext().getString(R.string.error_read_file_eof));
        }
        count += read;
      }
    }
    OutputStream os = ctx.getOutputStream();
    ctx.writeFilePayload(os, buffer, firstSector * sectorSize, sectorCount * dataSize, started);
    os.flush();
  }
}
