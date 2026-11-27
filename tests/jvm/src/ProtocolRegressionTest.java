import java.io.*;
import java.lang.reflect.Constructor;
import java.net.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import com.jhonju.ps3netsrv.app.SettingsService;
import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.ContextHandler;
import com.jhonju.ps3netsrv.server.commands.*;
import com.jhonju.ps3netsrv.server.enums.ENetIsoCommand;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.io.*;
import com.jhonju.ps3netsrv.server.utils.BinaryUtils;

public class ProtocolRegressionTest extends TestSupport {
  private static final int TEST_REQUEST_TIMEOUT_MS = 500;

  private static ContextHandler shortDeadlineWorker(Socket socket, Path base, AtomicReference<Throwable> failure)
      throws Exception {
    Constructor<ContextHandler> constructor = ContextHandler.class.getDeclaredConstructor(Socket.class, List.class,
        android.content.ContentResolver.class, Thread.UncaughtExceptionHandler.class, android.content.Context.class,
        Consumer.class, int.class);
    constructor.setAccessible(true);
    Thread.UncaughtExceptionHandler handler = (thread, error) -> failure.set(error);
    return constructor.newInstance(socket, Collections.singletonList(base.toString()),
        new android.content.ContentResolver(), handler, new android.content.Context(), null, TEST_REQUEST_TIMEOUT_MS);
  }

  static void idleMountedConnection(Path base) throws Exception {
    ContextHandler worker = null;
    AtomicReference<Throwable> failure = new AtomicReference<>();
    try (ServerSocket listener = new ServerSocket(0);
         Socket client = new Socket("127.0.0.1", listener.getLocalPort());
         Socket accepted = listener.accept()) {
      client.setSoTimeout(3000);
      worker = shortDeadlineWorker(accepted, base, failure);
      worker.start();
      byte[] path = "/small.bin".getBytes("UTF-8");
      OutputStream out = client.getOutputStream();
      DataInputStream in = new DataInputStream(client.getInputStream());
      out.write(ByteBuffer.allocate(16).putShort((short)0x1224).putShort((short)path.length).array());
      out.write(path); out.flush();
      byte[] reply = new byte[16]; in.readFully(reply);
      check(ByteBuffer.wrap(reply).getLong() == 3, "mounted file opens before idle pause");
      Thread.sleep(TEST_REQUEST_TIMEOUT_MS * 2L);
      out.write(ByteBuffer.allocate(16).putShort((short)0x1225).putShort((short)0).putInt(3).putLong(0).array());
      out.flush();
      byte[] payload = new byte[3];
      try { in.readFully(payload); }
      catch (IOException e) { throw new AssertionError("Mounted connection closed during an idle pause", failure.get()); }
      check(Arrays.equals(payload, new byte[]{1,2,3}), "mounted file still reads exact bytes after idle pause");
      client.shutdownOutput(); worker.join(3000);
      check(!worker.isAlive() && ContextHandler.getSimultaneousConnections() == 0 && failure.get() == null,
          "idle mounted connection releases worker and file on disconnect");
    } finally {
      if (worker != null) worker.join(3000);
    }
  }

  private static void assertSessionCloses(Path base, byte[] request, Class<? extends IOException> errorType,
      String message) throws Exception {
    ContextHandler worker = null;
    AtomicReference<Throwable> failure = new AtomicReference<>();
    try (ServerSocket listener = new ServerSocket(0);
         Socket client = new Socket("127.0.0.1", listener.getLocalPort());
         Socket accepted = listener.accept()) {
      client.setSoTimeout(3000);
      worker = shortDeadlineWorker(accepted, base, failure);
      check(worker.startIfCapacity(1), "worker reserves a slot before " + message);
      client.getOutputStream().write(request);
      client.getOutputStream().flush();
      check(client.getInputStream().read() == -1, message);
      worker.join(3000);
      check(!worker.isAlive() && ContextHandler.getSimultaneousConnections() == 0
          && errorType.isInstance(failure.get()), "worker reports the failure and releases the slot after " + message);
    } finally {
      if (worker != null) worker.join(3000);
    }
  }

  static void incompleteOrUnsupportedRequests(Path base) throws Exception {
    ByteBuffer partialPath = ByteBuffer.allocate(17)
        .putShort((short) ENetIsoCommand.NETISO_CMD_OPEN_FILE.value).putShort((short) 10);
    partialPath.put(16, (byte) '/');
    assertSessionCloses(base, Arrays.copyOf(partialPath.array(), 2), SocketTimeoutException.class,
        "incomplete header closes its TCP session");
    assertSessionCloses(base, partialPath.array(), SocketTimeoutException.class,
        "incomplete path closes its TCP session");

    ByteBuffer partialWrite = ByteBuffer.allocate(17)
        .putShort((short) ENetIsoCommand.NETISO_CMD_WRITE_FILE.value).putShort((short) 0).putInt(4);
    partialWrite.put(16, (byte) 1);
    assertSessionCloses(base, partialWrite.array(), SocketTimeoutException.class,
        "incomplete write payload closes its TCP session");
    for (int opcode : new int[]{0x7fff, ENetIsoCommand.NETISO_CMD_CUSTOM_0.value}) {
      byte[] header = ByteBuffer.allocate(16).putShort((short) opcode).array();
      assertSessionCloses(base, header, IOException.class,
          "command without a defined reply closes its TCP session");
    }
  }

  static void socketFailure(Path base) throws Exception {
    try(ServerSocket listener=new ServerSocket(0);
        Socket client=new Socket("127.0.0.1",listener.getLocalPort());
        Socket accepted=listener.accept()) {
      client.setSoTimeout(3000);
      ContextHandler worker=new ContextHandler(accepted,Collections.singletonList(base.toString()),
          new android.content.ContentResolver(),(t,e)->{},new android.content.Context());
      check(worker.startIfCapacity(1),"worker reserves connection slot");
      OutputStream out=client.getOutputStream();
      DataInputStream in = new DataInputStream(client.getInputStream());
      byte[] missing = "/missing.iso".getBytes("UTF-8");
      out.write(ByteBuffer.allocate(16).putShort((short) 0x1224).putShort((short) missing.length).array());
      out.write(missing);
      out.flush();
      check(in.readLong() == -1 && in.readLong() == -1, "missing OPEN_FILE returns the existing error response");

      byte[] path="/small.bin".getBytes("UTF-8");
      out.write(ByteBuffer.allocate(16).putShort((short)0x1224).putShort((short)path.length).array());
      out.write(path);out.flush();
      byte[] reply = new byte[16];
      in.readFully(reply);
      check(ByteBuffer.wrap(reply).getLong() == 3, "the same session can OPEN_FILE following an error");
      out.write(ByteBuffer.allocate(16).putShort((short)0x1225).putShort((short)0).putInt(8).putLong(0).array());out.flush();
      check(client.getInputStream().read()==-1,"incomplete critical reply closes actual TCP connection");
      worker.join(3000);
      check(!worker.isAlive()&&ContextHandler.getSimultaneousConnections()==0,"failed read releases worker slot");
    }
    MemorySocket socket=new MemorySocket("");
    ContextHandler worker=new ContextHandler(socket,null,new android.content.ContentResolver(),(t,e)->{},new android.content.Context());
    worker.start();worker.join(3000);
    check(socket.isClosed()&&ContextHandler.getSimultaneousConnections()==0,"context construction failure closes socket and releases slot");
  }

  static void writeBlocks(Path base) throws Exception {
    SettingsService.setReadOnly(false);
    Path destination = Files.write(base.resolve("write.bin"), new byte[]{1, 2, 3, 4, 5});
    byte[] request = new byte[]{'/', 'w', 'r', 'i', 't', 'e', '.', 'b', 'i', 'n', 9, 8, 7, 6, 5};
    MemorySocket socket = new MemorySocket(request);
    try (Context ctx = context(socket, base.toString())) {
      new CreateFileCommand(ctx, (short) 10).executeTask();
      new WriteFileCommand(ctx, 2).executeTask();
      new WriteFileCommand(ctx, 2).executeTask();
      ByteBuffer reply = ByteBuffer.wrap(socket.output.toByteArray());
      check(reply.getInt() == 0 && reply.getInt() == 2 && reply.getInt() == 2,
          "upload opens one destination and acknowledges each block");
      fails(EOFException.class, () -> new WriteFileCommand(ctx, 2).executeTask(),
          "truncated write payload is rejected");
      check(Arrays.equals(Files.readAllBytes(destination), new byte[]{9, 8, 7, 6}),
          "completed write blocks survive an interrupted block");
    }
    MemorySocket noDestination = new MemorySocket(new byte[]{9, 8});
    try (Context ctx = context(noDestination, base.toString())) {
      new WriteFileCommand(ctx, 2).executeTask();
      check(ByteBuffer.wrap(noDestination.output.toByteArray()).getInt() == -1,
          "write without a created destination returns an error");
    }
  }

  static void readOnlyRequestsKeepFrameBoundaries(Path base) throws Exception {
    SettingsService.setReadOnly(true);
    String path = "/small.bin";
    String newDirectory = "/new-dir";
    MemorySocket socket = new MemorySocket(newDirectory + path + path + "AB" + path);
    try (Context ctx = context(socket, base.toString())) {
      fails(PS3NetSrvException.class,
          () -> new MakeDirCommand(ctx, (short) newDirectory.length()).executeTask(),
          "read-only MKDIR consumes its path");
      fails(PS3NetSrvException.class,
          () -> new DeleteFileCommand(ctx, (short) path.length(), false).executeTask(),
          "read-only DELETE_FILE consumes its path");
      fails(PS3NetSrvException.class,
          () -> new CreateFileCommand(ctx, (short) path.length()).executeTask(),
          "read-only CREATE_FILE consumes its path");
      fails(PS3NetSrvException.class, () -> new WriteFileCommand(ctx, 2).executeTask(),
          "read-only WRITE_FILE consumes its data");
      socket.output.reset();
      new StatFileCommand(ctx, (short) path.length()).executeTask();
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == 3
          && !Files.exists(base.resolve("new-dir"))
          && Arrays.equals(Files.readAllBytes(base.resolve("small.bin")), new byte[]{1, 2, 3}),
          "read-only mutations leave the following STAT_FILE usable and data unchanged");
    } finally {
      SettingsService.setReadOnly(false);
    }
  }

  static void cdReadsUseDetectedLayout(Path base) throws Exception {
    byte[] cooked = new byte[17 * 2048];
    Arrays.fill(cooked, 0, 2048, (byte) 22);
    Arrays.fill(cooked, 2048, 4096, (byte) 71);
    byte[] descriptor = new byte[]{1, 'C', 'D', '0', '0', '1'};
    System.arraycopy(descriptor, 0, cooked, 16 * 2048, descriptor.length);
    Files.write(base.resolve("cooked.iso"), cooked);

    byte[] raw = new byte[17 * 2352];
    Arrays.fill(raw, 16, 16 + 2048, (byte) 42);
    System.arraycopy(descriptor, 0, raw, 16 * 2352 + 16, descriptor.length);
    Files.write(base.resolve("raw.bin"), raw);
    Files.write(base.resolve("unknown.bin"), new byte[4096]);

    String cookedPath = "/cooked.iso", rawPath = "/raw.bin", unknownPath = "/unknown.bin";
    MemorySocket socket = new MemorySocket(cookedPath + rawPath + unknownPath);
    try (Context ctx = context(socket, base.toString())) {
      new OpenFileCommand(ctx, (short) cookedPath.length()).executeTask();
      socket.output.reset();
      new ReadCD2048Command(ctx, 0, 2).executeTask();
      check(Arrays.equals(socket.output.toByteArray(), Arrays.copyOf(cooked, 4096)),
          "2048-byte sectors preserve the data at both sector boundaries");
      socket.output.reset();
      fails(EOFException.class, () -> new ReadCD2048Command(ctx, 16, 2).executeTask(),
          "short CD critical read is fatal");
      check(socket.output.size() == 0, "short CD critical read sends no incomplete sector");

      new OpenFileCommand(ctx, (short) rawPath.length()).executeTask();
      socket.output.reset();
      new ReadCD2048Command(ctx, 0, 1).executeTask();
      check(Arrays.equals(socket.output.toByteArray(), Arrays.copyOfRange(raw, 16, 16 + 2048)),
          "2352-byte raw sectors use the detected mode 1 payload offset");
      new OpenFileCommand(ctx, (short) unknownPath.length()).executeTask();
      check(ctx.getCdSectorSize().cdSectorSize == 2352 && ctx.getCdDataOffset() == 24,
          "opening an unidentified image resets the previous CD layout");
    }
  }
  public static void main(String[] args) throws Exception {
    byte[] packet = new byte[16]; Arrays.fill(packet, (byte)7);
    InputStream fragmented = new ByteArrayInputStream(packet) {
      public synchronized int read(byte[] b, int off, int len) { return super.read(b, off, Math.min(len, 3)); }
    };
    check(Arrays.equals(BinaryUtils.readCommandData(fragmented, 16).array(), packet), "fragmented command is reassembled");
    check(BinaryUtils.readCommandData(fragmented, 16) == null, "clean EOF ends session");
    fails(EOFException.class, () -> BinaryUtils.readCommandData(new ByteArrayInputStream(new byte[15]), 16), "partial header is rejected");
    for (int size : new int[]{-1, BinaryUtils.BUFFER_SIZE + 1}) {
      fails(IOException.class, () -> BinaryUtils.readCommandData(new ByteArrayInputStream(packet), size), "invalid allocation size " + size);
    }
    Path base = Files.createTempDirectory(Paths.get(args[0]), "protocol-");
    Path small = base.resolve("small.bin"); Files.write(small, new byte[]{1,2,3});
    MemorySocket socket = new MemorySocket("");
    try (Context ctx = context(socket)) {
      ctx.setFile(Collections.<IFile>singleton(new FileCustom(small.toFile())));
      Arrays.fill(ctx.getOutputBuffer(), (byte)99);
      fails(EOFException.class, () -> new ReadFileCriticalCommand(ctx, 8, 0).executeTask(), "critical EOF is fatal");
      check(socket.output.size() == 0, "critical EOF never sends stale buffer bytes");
      new ReadFileCriticalCommand(ctx, 3, 0).executeTask();
      check(Arrays.equals(socket.output.toByteArray(), new byte[]{1,2,3}), "critical reply has exact payload and no header");
      socket.output.reset(); new ReadFileCommand(ctx, 8, 0).executeTask();
      check(Arrays.equals(socket.output.toByteArray(), new byte[]{0,0,0,3,1,2,3}), "normal short read has actual length header");
      socket.output.reset(); new ReadFileCommand(ctx, 8, 3).executeTask();
      check(Arrays.equals(socket.output.toByteArray(), new byte[4]), "normal EOF returns zero length");
      socket.output.reset(); new ReadFileCommand(ctx, -1, 0).executeTask();
      check(ByteBuffer.wrap(socket.output.toByteArray()).getInt() == -1, "invalid normal read returns error header");
    }
    try (Context ctx = context(new MemorySocket(""))) {
      fails(IOException.class, () -> new ReadFileCriticalCommand(ctx, 1, 0).executeTask(), "critical read without file closes session");
    }
    int size = BinaryUtils.BUFFER_SIZE + 8192;
    byte[] large = new byte[size]; for (int i=0; i<size; i++) large[i]=(byte)(i%127);
    Path big = base.resolve("large.bin"); Files.write(big, large);
    socket = new MemorySocket("");
    try (Context ctx = context(socket)) {
      // Force short reads within every output chunk, exercising the fill loop.
      ctx.setFile(Collections.<IFile>singleton(new FileCustom(big.toFile()) {
        public int read(byte[] b, int off, int len, long pos) throws IOException {
          return super.read(b, off, Math.min(len, 511), pos);
        }
      }));
      new ReadFileCriticalCommand(ctx, size, 0).executeTask();
      check(Arrays.equals(socket.output.toByteArray(), large), "critical streaming above 4 MiB tolerates short reads");
    }
    writeBlocks(base);
    readOnlyRequestsKeepFrameBoundaries(base);
    cdReadsUseDetectedLayout(base);
    idleMountedConnection(base);
    incompleteOrUnsupportedRequests(base);
    socketFailure(base);
  }
}
