package com.jhonju.ps3netsrv.server;

import android.content.ContentResolver;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.commands.GetDirSizeCommand;
import com.jhonju.ps3netsrv.server.commands.ICommand;
import com.jhonju.ps3netsrv.server.commands.OpenDirCommand;
import com.jhonju.ps3netsrv.server.commands.OpenFileCommand;
import com.jhonju.ps3netsrv.server.commands.ReadCD2048Command;
import com.jhonju.ps3netsrv.server.commands.ReadDirCommand;
import com.jhonju.ps3netsrv.server.commands.ReadDirEntryCommand;
import com.jhonju.ps3netsrv.server.commands.ReadDirEntryCommandV2;
import com.jhonju.ps3netsrv.server.commands.ReadFileCommand;
import com.jhonju.ps3netsrv.server.commands.ReadFileCriticalCommand;
import com.jhonju.ps3netsrv.server.commands.StatFileCommand;
import com.jhonju.ps3netsrv.server.commands.WriteFileCommand;
import com.jhonju.ps3netsrv.server.commands.CreateFileCommand;
import com.jhonju.ps3netsrv.server.commands.MakeDirCommand;
import com.jhonju.ps3netsrv.server.commands.DeleteFileCommand;
import com.jhonju.ps3netsrv.server.enums.ENetIsoCommand;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.utils.BinaryUtils;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public class ContextHandler extends Thread {
  private static final byte IDX_OP_CODE = 0;
  private static final byte IDX_CMD_DATA_1 = 2;
  private static final byte IDX_CMD_DATA_2 = 4;
  private static final byte IDX_CMD_DATA_3 = 8;
  private static final byte CMD_DATA_SIZE = 16;
  private final Socket socket;
  private final List<String> folderPaths;
  private final ContentResolver contentResolver;
  private final android.content.Context androidContext;
  private static final AtomicInteger simultaneousConnections = new AtomicInteger(0);
  private boolean connectionReserved;
  private final Consumer<ContextHandler> onClosed;
  private final int requestTimeoutMs;

  @Override
  public synchronized void start() {
    startIfCapacity(0);
  }

  /** Reserve before starting the worker; zero keeps the unlimited setting. */
  public synchronized boolean startIfCapacity(int limit) {
    if (getState() != State.NEW) {
      throw new IllegalThreadStateException(androidContext.getString(R.string.error_client_handler_already_started));
    }
    int current;
    do {
      current = simultaneousConnections.get();
      if (limit > 0 && current >= limit) {
        return false;
      }
    } while (!simultaneousConnections.compareAndSet(current, current + 1));
    connectionReserved = true;
    try {
      super.start();
      return true;
    } catch (RuntimeException | Error e) {
      closeSocket();
      releaseConnection();
      throw e;
    }
  }

  private synchronized void releaseConnection() {
    if (connectionReserved) {
      connectionReserved = false;
      simultaneousConnections.decrementAndGet();
    }
  }

  private void closeSocket() {
    try {
      socket.close();
    } catch (IOException e) {
      FileLogger.logWarning(androidContext.getString(R.string.error_close_client_socket), e);
    }
  }

  public static int getSimultaneousConnections() {
    return simultaneousConnections.get();
  }

  void shutdown() {
    closeSocket();
  }

  public ContextHandler(Socket socket, List<String> folderPaths,
      ContentResolver contentResolver, Thread.UncaughtExceptionHandler exceptionHandler,
      android.content.Context androidContext) {
    this(socket, folderPaths, contentResolver, exceptionHandler, androidContext, null);
  }

  ContextHandler(Socket socket, List<String> folderPaths,
      ContentResolver contentResolver, Thread.UncaughtExceptionHandler exceptionHandler,
      android.content.Context androidContext, Consumer<ContextHandler> onClosed) {
    this(socket, folderPaths, contentResolver, exceptionHandler, androidContext, onClosed, Context.REQUEST_TIMEOUT_MS);
  }

  ContextHandler(Socket socket, List<String> folderPaths,
      ContentResolver contentResolver, Thread.UncaughtExceptionHandler exceptionHandler,
      android.content.Context androidContext, Consumer<ContextHandler> onClosed, int requestTimeoutMs) {
    super();
    setUncaughtExceptionHandler(exceptionHandler);
    this.socket = socket;
    this.folderPaths = folderPaths;
    this.contentResolver = contentResolver;
    this.androidContext = androidContext;
    this.onClosed = onClosed;
    this.requestTimeoutMs = requestTimeoutMs;
  }

  @Override
  public void run() {
    com.jhonju.ps3netsrv.server.Context ctx = null;
    try {
      ctx = new Context(socket, folderPaths, contentResolver, androidContext, requestTimeoutMs);
      while (ctx.isSocketConnected()) {
        try {
          ByteBuffer packet = ctx.readRequestHeader(CMD_DATA_SIZE);
          if (packet == null)
            break;
          if (BinaryUtils.isByteArrayEmpty(packet.array()))
            continue;
          handleContext(ctx, packet);
        } catch (PS3NetSrvException e) {
          getUncaughtExceptionHandler().uncaughtException(this, e);
        }
      }
    } catch (IOException e) {
      if (!socket.isClosed()) {
        Objects.requireNonNull(getUncaughtExceptionHandler()).uncaughtException(this, e);
      }
    } finally {
      try {
        if (ctx != null) {
          ctx.close();
        } else {
          closeSocket();
        }
      } finally {
        releaseConnection();
        if (onClosed != null) onClosed.accept(this);
      }
    }
  }

  private void handleContext(com.jhonju.ps3netsrv.server.Context ctx, ByteBuffer buffer)
      throws PS3NetSrvException, IOException {
    final ICommand command;
    ENetIsoCommand opCode = ENetIsoCommand.valueOf(buffer.getShort(IDX_OP_CODE));

    if (opCode == null) {
      throw new IOException(
          ctx.getAndroidContext().getString(R.string.error_invalid_opcode, buffer.getShort(IDX_OP_CODE)));
    }
    FileLogger.logCommand(opCode.name(), buffer.array());
    switch (opCode) {
      case NETISO_CMD_OPEN_DIR:
        command = new OpenDirCommand(ctx, buffer.getShort(IDX_CMD_DATA_1));
        break;
      case NETISO_CMD_READ_DIR:
        command = new ReadDirCommand(ctx);
        break;
      case NETISO_CMD_STAT_FILE:
        command = new StatFileCommand(ctx, buffer.getShort(IDX_CMD_DATA_1));
        break;
      case NETISO_CMD_OPEN_FILE:
        command = new OpenFileCommand(ctx, buffer.getShort(IDX_CMD_DATA_1));
        break;
      case NETISO_CMD_READ_FILE:
        command = new ReadFileCommand(ctx, buffer.getInt(IDX_CMD_DATA_2), buffer.getLong(IDX_CMD_DATA_3));
        break;
      case NETISO_CMD_READ_FILE_CRITICAL:
        command = new ReadFileCriticalCommand(ctx, buffer.getInt(IDX_CMD_DATA_2), buffer.getLong(IDX_CMD_DATA_3));
        break;
      case NETISO_CMD_READ_CD_2048_CRITICAL:
        command = new ReadCD2048Command(ctx, buffer.getInt(IDX_CMD_DATA_2), buffer.getInt(IDX_CMD_DATA_3));
        break;
      case NETISO_CMD_CREATE_FILE:
        command = new CreateFileCommand(ctx, buffer.getShort(IDX_CMD_DATA_1));
        break;
      case NETISO_CMD_WRITE_FILE:
        command = new WriteFileCommand(ctx, buffer.getInt(IDX_CMD_DATA_2));
        break;
      case NETISO_CMD_MKDIR:
        command = new MakeDirCommand(ctx, buffer.getShort(IDX_CMD_DATA_1));
        break;
      case NETISO_CMD_RMDIR:
        command = new DeleteFileCommand(ctx, buffer.getShort(IDX_CMD_DATA_1), true);
        break;
      case NETISO_CMD_DELETE_FILE:
        command = new DeleteFileCommand(ctx, buffer.getShort(IDX_CMD_DATA_1), false);
        break;
      case NETISO_CMD_GET_DIR_SIZE:
        command = new GetDirSizeCommand(ctx, buffer.getShort(IDX_CMD_DATA_1));
        break;
      case NETISO_CMD_READ_DIR_ENTRY:
        command = new ReadDirEntryCommand(ctx);
        break;
      case NETISO_CMD_READ_DIR_ENTRY_V2:
        command = new ReadDirEntryCommandV2(ctx);
        break;
      default:
        throw new IOException(
            ctx.getAndroidContext().getString(R.string.error_opcode_not_implemented, opCode.name()));
    }
    command.executeTask();
  }
}
