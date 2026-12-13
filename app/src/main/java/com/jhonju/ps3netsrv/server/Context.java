package com.jhonju.ps3netsrv.server;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.benchmark.BenchmarkDisc;
import com.jhonju.ps3netsrv.server.benchmark.BenchmarkMonitor;
import com.jhonju.ps3netsrv.server.charset.StandardCharsets;
import com.jhonju.ps3netsrv.server.enums.CDSectorSize;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.utils.BinaryUtils;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import android.content.ContentResolver;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

/**
 * Context manages the server-side state for a single PS3 client connection.
 * 
 * This class encapsulates:
 * - Socket connection to the client
 * - Accessible root directories
 * - Open file handles
 * - CD sector size configuration
 * - Read-only mode status
 * 
 * @author JCorrêa
 */
public class Context implements Closeable {
  static final int REQUEST_TIMEOUT_MS = 30_000;
  private static final int MAX_DIRECTORY_ENTRY_NAME_BYTES = 255;
  private static final int BENCHMARK_WRITE_BYTES = 256 * 1024;
  private Socket socket;
  private final ContentResolver contentResolver;
  private final android.content.Context androidContext;
  private final long requestTimeoutNanos;
  private RequestInputStream requestInput;
  private byte[] outputBuffer;

  private final List<String> rootDirectories;
  private Set<IFile> file;
  private BenchmarkDisc benchmarkDisc;
  private BenchmarkMonitor.Session benchmarkSession;
  private Set<IFile> directories;
  private Iterator<IFile> directoryIterator = Collections.<IFile>emptyList().iterator();
  private Iterator<IFile> directoryEntries = Collections.<IFile>emptyList().iterator();
  private final Set<String> listedNames = new HashSet<>();
  private OutputStream writeStream;
  private CDSectorSize cdSectorSize = CDSectorSize.CD_SECTOR_2352;
  private int cdDataOffset = 24;

  /**
   * Constructs a Context for a new client connection.
   * 
   * @param socket The TCP socket connection to the PS3 client
   * @param rootDirectories List of root directories accessible to this client
   * @param contentResolver Android ContentResolver for file access
   */
  public Context(Socket socket, List<String> rootDirectories, ContentResolver contentResolver, android.content.Context androidContext) {
    this(socket, rootDirectories, contentResolver, androidContext, REQUEST_TIMEOUT_MS);
  }

  Context(Socket socket, List<String> rootDirectories, ContentResolver contentResolver,
      android.content.Context androidContext, int requestTimeoutMs) {
    this.rootDirectories = java.util.Objects.requireNonNull(rootDirectories, "rootDirectories");
    this.socket = java.util.Objects.requireNonNull(socket, "socket");
    this.contentResolver = java.util.Objects.requireNonNull(contentResolver, "contentResolver");
    this.androidContext = java.util.Objects.requireNonNull(androidContext, "androidContext");
    if (requestTimeoutMs <= 0) {
      throw new IllegalArgumentException(androidContext.getString(R.string.error_request_timeout_positive));
    }
    this.requestTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(requestTimeoutMs);
  }

  /**
   * Gets the list of accessible root directories for this client.
   * 
   * @return List of root directory paths
   */
  public List<String> getRootDirectories() {
    return rootDirectories;
  }

  /**
   * Gets the Android ContentResolver for file operations.
   * 
   * @return ContentResolver instance
   */
  public ContentResolver getContentResolver() {
    return contentResolver;
  }

  public android.content.Context getAndroidContext() {
    return androidContext;
  }

  public byte[] getOutputBuffer() {
    if (outputBuffer == null) outputBuffer = new byte[BinaryUtils.BUFFER_SIZE];
    return outputBuffer;
  }

  /**
   * Checks if the socket connection is still active.
   * 
   * @return true if socket is connected, false otherwise
   */
  public boolean isSocketConnected() {
    return socket != null && socket.isConnected();
  }

  /**
   * Gets the current CD sector size configuration.
   * 
   * @return CDSectorSize enum value
   */
  public CDSectorSize getCdSectorSize() {
    return cdSectorSize;
  }

  /**
   * Sets the CD sector size configuration.
   * 
   * @param cdSectorSize The new sector size
   */
  public void setCdSectorSize(CDSectorSize cdSectorSize, int dataOffset) {
    this.cdSectorSize = cdSectorSize;
    this.cdDataOffset = dataOffset;
  }

  public int getCdDataOffset() {
    return cdDataOffset;
  }

  /**
   * Gets the input stream from the client socket.
   * Used to receive commands from the PS3.
   * 
   * @return InputStream for reading client data
   * @throws IOException If socket communication fails
   */
  public InputStream getInputStream() throws IOException {
    if (socket == null) {
      throw new IOException(androidContext.getString(R.string.error_socket_not_connected));
    }
    return socket.getInputStream();
  }

  ByteBuffer readRequestHeader(int size) throws IOException {
    if (requestInput == null) requestInput = new RequestInputStream(getInputStream());
    // Mounted discs can remain idle while the PS3 uses cached data or the XMB.
    requestInput.setTimeout(0);
    requestInput.waitingForHeader = true;
    return readRequestData(size);
  }

  /** Receive request bytes using the same deadline as the header. */
  public ByteBuffer readRequestData(int size) throws IOException {
    return BinaryUtils.readCommandData(requestInput == null ? getInputStream() : requestInput, size);
  }

  private final class RequestInputStream extends FilterInputStream {
    private boolean waitingForHeader;
    private long deadlineNanos;
    private int timeoutMs = -1;

    RequestInputStream(InputStream input) {
      super(input);
    }

    private void setTimeout(int milliseconds) throws IOException {
      if (milliseconds == timeoutMs) return;
      socket.setSoTimeout(milliseconds);
      timeoutMs = milliseconds;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      if (waitingForHeader) {
        int received = in.read(buffer, offset, length);
        if (received > 0) {
          waitingForHeader = false;
          deadlineNanos = System.nanoTime() + requestTimeoutNanos;
        }
        return received;
      }

      long remainingNanos = deadlineNanos - System.nanoTime();
      if (remainingNanos <= 0) {
        throw new SocketTimeoutException(androidContext.getString(R.string.error_netiso_timeout));
      }
      // Round up because zero would disable the socket timeout.
      setTimeout((int) (TimeUnit.NANOSECONDS.toMillis(remainingNanos - 1) + 1));
      try {
        return in.read(buffer, offset, length);
      } catch (SocketTimeoutException cause) {
        SocketTimeoutException error =
            new SocketTimeoutException(androidContext.getString(R.string.error_netiso_timeout));
        error.initCause(cause);
        throw error;
      }
    }
  }

  /**
   * Gets the output stream to the client socket.
   * Used to send responses to the PS3.
   * 
   * @return OutputStream for writing response data
   * @throws IOException If socket communication fails
   */
  public OutputStream getOutputStream() throws IOException {
    if (socket == null) {
      throw new IOException(androidContext.getString(R.string.error_socket_not_connected));
    }
    return socket.getOutputStream();
  }

  /**
   * Sets the file set for current operation.
   * These are the files being accessed in the current command.
   * 
   * @param files Set of IFile objects
   */
  public void setFile(Set<IFile> files) {
    IFile selected = files == null || files.isEmpty() ? null : files.iterator().next();
    if (selected != benchmarkDisc) {
      if (benchmarkSession != null) BenchmarkMonitor.getInstance().close(benchmarkSession);
      benchmarkDisc = selected instanceof BenchmarkDisc ? (BenchmarkDisc) selected : null;
      benchmarkSession = benchmarkDisc == null ? null
          : BenchmarkMonitor.getInstance().open(socket.getInetAddress().getHostAddress());
    }
    if (file != null) {
      for (IFile previous : file) {
        if (previous != null && (files == null || !files.contains(previous))) {
          closeFile(previous);
        }
      }
    }
    this.file = files;
  }

  public long startBenchmarkTransfer() {
    return benchmarkSession == null ? 0 : System.nanoTime();
  }

  public void writeFilePayload(OutputStream out, byte[] buffer, long position, int length, long started)
      throws IOException {
    if (benchmarkSession == null) {
      out.write(buffer, 0, length);
      return;
    }
    // Sample shorter writes so a single large request cannot hold up the byte counter.
    for (int offset = 0; offset < length; ) {
      int count = Math.min(BENCHMARK_WRITE_BYTES, length - offset);
      out.write(buffer, offset, count);
      long now = System.nanoTime();
      benchmarkSession.record(started, now, count, benchmarkDisc.syntheticBytes(position + offset, count));
      started = now;
      offset += count;
    }
  }

  public static void closeFile(IFile file) {
    if (file != null) {
      try {
        file.close();
      } catch (IOException e) {
        FileLogger.logWarning(getAppContext().getString(R.string.error_close_file), e);
      }
    }
  }

  public static void closeFiles(Iterable<IFile> files) {
    if (files != null) {
      for (IFile file : files) closeFile(file);
    }
  }

  /**
   * Gets the file set from the current operation.
   * 
   * @return Set of IFile objects, or null if not set
   */
  public Set<IFile> getFile() {
    return file;
  }

  public void setDirectories(Set<IFile> directories) {
    while (directoryEntries.hasNext()) closeFile(directoryEntries.next());
    closeFiles(this.directories);
    this.directories = directories;
    this.directoryIterator = directories != null
        ? directories.iterator() : Collections.<IFile>emptyList().iterator();
    this.directoryEntries = Collections.<IFile>emptyList().iterator();
    listedNames.clear();
  }

  public Set<IFile> getDirectories() {
    return directories;
  }

  public IFile nextDirectoryEntry() throws IOException {
    while (true) {
      while (directoryEntries.hasNext()) {
        IFile entry = directoryEntries.next();
        boolean selected = false;
        try {
          String name = entry.getName();
          selected = name != null && !name.isEmpty() && !name.equals(".") && !name.equals("..")
              && name.indexOf('\0') < 0
              && name.getBytes(StandardCharsets.UTF_8).length <= MAX_DIRECTORY_ENTRY_NAME_BYTES
              && listedNames.add(name);
          if (selected) return entry;
        } finally {
          if (!selected) closeFile(entry);
        }
      }
      if (!directoryIterator.hasNext()) {
        setDirectories(null);
        return null;
      }
      IFile[] entries = directoryIterator.next().listFiles();
      if (entries != null) directoryEntries = Arrays.asList(entries).iterator();
    }
  }

  public void setWriteStream(OutputStream stream) {
    OutputStream previous = writeStream;
    writeStream = stream;
    if (previous != null) {
      try {
        previous.close();
      } catch (IOException e) {
        FileLogger.logWarning(androidContext.getString(R.string.error_close_write_stream), e);
      }
    }
  }

  public OutputStream getWriteStream() {
    return writeStream;
  }

  /**
   * Checks if the server is in read-only mode.
   * 
   * @return true if operations should not modify files
   */
  public boolean isReadOnly() {
    return com.jhonju.ps3netsrv.app.SettingsService.isReadOnly();
  }

  /**
   * Closes all resources associated with this context.
   * 
   * Proper resource cleanup sequence:
   * 1. Close all open file handles
   * 2. Close the socket connection
   * 3. Clear references
   * 
   * This method is idempotent - it can be called multiple times safely.
   * This method is called automatically when using try-with-resources statement.
   */
  @Override
  public void close() {
    // Close all open files
    setFile(null);
    setDirectories(null);
    setWriteStream(null);

    // Close the socket connection
    if (socket != null && !socket.isClosed()) {
      try {
        socket.close();
        FileLogger.logInfo("Client socket closed");
      } catch (IOException e) {
        FileLogger.logWarning(androidContext.getString(R.string.error_close_socket), e);
      } finally {
        socket = null;
      }
    }
  }
}
