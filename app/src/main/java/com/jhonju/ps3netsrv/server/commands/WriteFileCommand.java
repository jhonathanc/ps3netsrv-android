package com.jhonju.ps3netsrv.server.commands;

import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.utils.BinaryUtils;
import com.jhonju.ps3netsrv.R;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;

public class WriteFileCommand extends AbstractCommand {

  private final int numBytes;

  public WriteFileCommand(Context ctx, int numBytes) {
    super(ctx);
    this.numBytes = numBytes;
  }

  @Override
  public void executeTask() throws IOException, PS3NetSrvException {
    if (numBytes < 0 || numBytes > BinaryUtils.BUFFER_SIZE) {
      send(ERROR_CODE_BYTEARRAY);
      // The payload has not been consumed; do not parse it as another command.
      throw new IOException(
          ctx.getAndroidContext().getString(R.string.error_write_file_size, numBytes, BinaryUtils.BUFFER_SIZE));
    }

    ByteBuffer buffer = BinaryUtils.readCommandData(ctx.getInputStream(), numBytes);
    if (buffer == null) {
      throw new java.io.EOFException(ctx.getAndroidContext().getString(R.string.error_write_file_null));
    }

    if (ctx.isReadOnly()) {
      ctx.setWriteStream(null);
      send(ERROR_CODE_BYTEARRAY);
      throw new PS3NetSrvException(ctx.getAndroidContext().getString(R.string.error_write_file_readonly));
    }
    OutputStream destination = ctx.getWriteStream();
    if (destination == null) {
      send(ERROR_CODE_BYTEARRAY);
      return;
    }
    try {
      destination.write(buffer.array());
      destination.flush();
    } catch (IOException e) {
      ctx.setWriteStream(null);
      send(ERROR_CODE_BYTEARRAY);
      throw new PS3NetSrvException(e.getMessage());
    }
    send(BinaryUtils.intToBytesBE(numBytes));
  }
}
