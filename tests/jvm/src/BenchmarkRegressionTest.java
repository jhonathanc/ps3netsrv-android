import com.jhonju.ps3netsrv.app.PS3NetSrvApp;
import com.jhonju.ps3netsrv.app.SettingsService;
import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.ContextHandler;
import com.jhonju.ps3netsrv.server.benchmark.BenchmarkDisc;
import com.jhonju.ps3netsrv.server.benchmark.BenchmarkMonitor;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.commands.ReadFileCriticalCommand;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

public final class BenchmarkRegressionTest extends TestSupport {
  private static final android.content.Context ANDROID = PS3NetSrvApp.getAppContext();
  private static final String PATH = "/" + BenchmarkDisc.PATH;
  private static final String DIRECTORY = "/" + BenchmarkDisc.NETISO_DIRECTORY;
  private static final int SECTOR = 2048;
  private static final int PERIOD = 4 * 1024 * 1024;
  private static final long FILE_BYTES = BenchmarkDisc.DATA_FILE_BYTES;

  public static void main(String[] args) throws Exception {
    Path base = Files.createTempDirectory(Paths.get(args[0]), "benchmark-");
    Path assets = Files.createDirectory(base.resolve("assets"));
    createAssets(assets);
    ANDROID.getAssets().setBenchmarkAssets(assets);
    check(BenchmarkDisc.isAvailable(ANDROID), "benchmark PS3 metadata is available");
    Path physicalRoot = Files.createDirectory(base.resolve("physical"));
    Files.write(physicalRoot.resolve("game.iso"), new byte[] {9, 8, 7});
    try (BenchmarkDisc disc = (BenchmarkDisc) BenchmarkDisc.resolve(ANDROID, BenchmarkDisc.PATH)) {
      long firstPayload = validateDisc(disc);
      validateReads(disc, firstPayload);
      validateNetiso(disc, firstPayload, physicalRoot);
      failedSocketWrite(firstPayload);
      measureLocalRead(disc, firstPayload);
    } finally {
      SettingsService.setBenchmarkEnabled(false);
    }
  }

  private static void createAssets(Path assets) throws IOException {
    Path game = Files.createDirectories(assets.resolve("PS3_GAME/USRDIR")).getParent();
    // Purpose-built fixture. Real executables are verified separately on the integrated APK.
    byte[] sfo = ByteBuffer.allocate(55).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0x46535000).putInt(0x101).putInt(36).putInt(45).putInt(1)
        .putShort((short) 0).putShort((short) 0x0204).putInt(10).putInt(10).putInt(0)
        .put("TITLE_ID\0PSNB00001\0".getBytes(StandardCharsets.US_ASCII)).array();
    Files.write(game.resolve("PARAM.SFO"), sfo);
    Files.write(game.resolve("ICON0.PNG"), new byte[] {1, 2, 3});
    Files.write(game.resolve("USRDIR/EBOOT.BIN"), new byte[] {4, 5, 6});
    Files.write(assets.resolve("PS3_DISC.SFB"), new byte[] {7, 8, 9});
    Path licenses = Files.createDirectory(assets.resolve("LICENSES"));
    Files.write(licenses.resolve("DEJAVU.TXT"), new byte[] {10, 11, 12});
    Files.write(licenses.resolve("NOTOCJK.TXT"), new byte[] {13, 14, 15});
  }

  private static long validateDisc(BenchmarkDisc disc) throws IOException {
    check(disc.length() > 24L * 1024 * 1024 * 1024, "benchmark has a 24 GiB synthetic payload");
    byte[] header = bytes(disc, 0, 17 * SECTOR);
    check(ByteBuffer.wrap(header).getInt() == 1
        && ByteBuffer.wrap(header).getInt(12) == disc.length() / SECTOR - 1
        && new String(header, SECTOR, 12, StandardCharsets.US_ASCII).equals("PlayStation3"),
        "PS3 unencrypted region covers the complete disc");
    check(new String(header, 16 * SECTOR + 1, 5, StandardCharsets.US_ASCII).equals("CD001"),
        "disc has an ISO 9660 primary volume descriptor");
    long root = unsignedInt(header, 16 * SECTOR + 158) * SECTOR;
    check(Arrays.equals(bytes(disc, extent(disc, root, "PS3_DISC.SFB"), 3), new byte[] {7, 8, 9}),
        "ISO directory locates PS3_DISC.SFB");
    long licenses = extent(disc, root, "LICENSES");
    check(Arrays.equals(bytes(disc, extent(disc, licenses, "DEJAVU.TXT"), 3), new byte[] {10, 11, 12})
        && Arrays.equals(bytes(disc, extent(disc, licenses, "NOTOCJK.TXT"), 3), new byte[] {13, 14, 15}),
        "ISO includes both font notices");
    long game = extent(disc, root, "PS3_GAME");
    long usrdir = extent(disc, game, "USRDIR");
    check(Arrays.equals(bytes(disc, extent(disc, usrdir, "EBOOT.BIN"), 3), new byte[] {4, 5, 6}),
        "ISO directory locates the homebrew executable");
    long data = extent(disc, usrdir, "DATA");
    long first = extent(disc, data, "BENCHMARK_00.DAT");
    long last = extent(disc, data, "BENCHMARK_07.DAT");
    check(last - first == 7 * FILE_BYTES && (first % SECTOR == 0),
        "all eight declared data regions are contiguous and sector aligned");
    return first;
  }

  private static long extent(BenchmarkDisc disc, long directory, String name) throws IOException {
    byte[] records = bytes(disc, directory, SECTOR);
    for (int offset = 0; offset < records.length && records[offset] != 0; offset += records[offset] & 0xff) {
      String identifier = new String(records, offset + 33, records[offset + 32] & 0xff, StandardCharsets.US_ASCII);
      if (identifier.equals(name) || identifier.equals(name + ";1")) {
        return unsignedInt(records, offset + 2) * SECTOR;
      }
    }
    throw new AssertionError("Missing ISO extent for " + name);
  }

  private static long unsignedInt(byte[] source, int offset) {
    return ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN).getInt(offset) & 0xffffffffL;
  }

  private static byte[] bytes(BenchmarkDisc disc, long position, int length) throws IOException {
    byte[] data = new byte[length];
    int read = disc.read(data, 0, data.length, position);
    if (read != length) throw new AssertionError("Short ISO read (" + read + "/" + length + ") at " + position);
    return data;
  }

  private static void validateReads(BenchmarkDisc disc, long first) throws Exception {
    byte[] pattern = new byte[PERIOD];
    new Random(0x5053334e45544953L).nextBytes(pattern);
    long[] positions = {0, 13, PERIOD - 3L, FILE_BYTES - 9, FILE_BYTES + 513, (1L << 32) + 511, 7 * FILE_BYTES + 29};
    for (long position : positions) {
      byte[] buffer = new byte[300];
      int offset = 3;
      int count = 283;
      if (disc.read(buffer, offset, count, first + position) != count) throw new AssertionError("short read");
      for (int i = 0; i < count; i++) {
        long address = position + i;
        long phase = (address / FILE_BYTES) * 257;
        int withinPattern = (int) ((address % FILE_BYTES + phase) % PERIOD);
        if (buffer[offset + i] != pattern[withinPattern]) throw new AssertionError("mismatched data at " + address);
      }
    }
    check(true, "random, unaligned, sequential and buffer/extent-crossing reads are deterministic above 4 GiB");
    byte[] buffer = new byte[16];
    check(disc.read(buffer, 0, 16, disc.length() - 7) == 7
        && disc.read(buffer, 0, 16, disc.length()) == 0
        && disc.read(buffer, 0, 16, Long.MAX_VALUE) == 0, "disc bounds clip at EOF without offset overflow");
    fails(IndexOutOfBoundsException.class, () -> disc.read(buffer, 0, 1, -1), "negative disc position is rejected");
    fails(IndexOutOfBoundsException.class, () -> disc.read(buffer, Integer.MAX_VALUE, 16, 0),
        "overflowing buffer range is rejected");
  }

  private static void validateNetiso(BenchmarkDisc disc, long first, Path root) throws Exception {
    SettingsService.setBenchmarkEnabled(false);
    try (Netiso one = new Netiso(root); Netiso two = new Netiso(root)) {
      check(one.openDirectory(DIRECTORY) == -1, "benchmark is absent while disabled");
      SettingsService.setBenchmarkEnabled(true);
      check(one.openDirectory("/") == 0 && one.containsEntry(BenchmarkDisc.NETISO_DIRECTORY, true, -1),
          "benchmark directory is enumerated without a physical PS3ISO folder");
      check(one.openDirectory(DIRECTORY) == 0 && one.containsEntry(BenchmarkDisc.NAME, false, disc.length()),
          "NETISO lists benchmark with the full virtual size");
      check(one.openDirectory(DIRECTORY) == 0 && one.isBenchmarkEntry(false, disc.length())
          && one.openDirectory(DIRECTORY) == 0 && one.isBenchmarkEntry(true, disc.length()),
          "both NETISO incremental directory commands enumerate the benchmark");
      Path gameDirectory = Files.createDirectory(root.resolve(BenchmarkDisc.NETISO_DIRECTORY));
      Files.write(gameDirectory.resolve("other.iso"), new byte[] {1, 2});
      check(one.openDirectory(DIRECTORY) == 0 && one.containsEntry("other.iso", false, 2)
          && one.openDirectory(DIRECTORY) == 0 && one.containsEntry(BenchmarkDisc.NAME, false, disc.length()),
          "the overlay merges with an existing PS3ISO directory");
      Path conflictingIso = Files.write(gameDirectory.resolve(BenchmarkDisc.NAME), new byte[] {1, 2, 3});
      check(one.openDirectory(DIRECTORY) == 0 && one.containsEntry(BenchmarkDisc.NAME, false, 3)
          && one.open(PATH) == 3,
          "a physical ISO with the benchmark name retains listing and open priority");
      one.open("/CLOSEFILE");
      Files.delete(conflictingIso);
      Files.delete(gameDirectory.resolve("other.iso"));
      Files.delete(gameDirectory);
      Files.write(gameDirectory, new byte[] {1, 2});
      check(one.openDirectory("/") == 0 && one.containsEntry(BenchmarkDisc.NETISO_DIRECTORY, false, 2)
          && one.openDirectory(DIRECTORY) == -1 && one.open(PATH) == -1,
          "a physical file named PS3ISO takes precedence over the complete overlay");
      Files.delete(gameDirectory);
      check(one.stat(PATH) == disc.length() && one.open(PATH) == disc.length(),
          "NETISO STAT_FILE and OPEN_FILE agree on the benchmark size");
      long dataPosition = first + (1L << 32) + 7;
      int size = 512 * 1024;
      check(two.open(PATH) == disc.length(), "two clients mount the disc independently");
      CompletableFuture<byte[]> parallel = CompletableFuture.supplyAsync(() -> {
        try {
          return two.critical(dataPosition, size);
        } catch (IOException e) {
          throw new CompletionException(e);
        }
      });
      check(Arrays.equals(one.critical(dataPosition, size), parallel.get(10, TimeUnit.SECONDS)),
          "concurrent NETISO critical reads return identical bytes above 4 GiB");
      byte[] combined = one.normal(first - 13, 25);
      check(Arrays.equals(combined, bytes(disc, first - 13, 25)), "normal NETISO read crosses asset and data regions");
      check(Arrays.equals(one.cd(first / SECTOR), bytes(disc, first, SECTOR)),
          "2048-byte sector read maps to benchmark ISO sectors");
      check(one.normal(disc.length() - 3, 20).length == 3 && one.normal(disc.length(), 1).length == 0
          && one.readCount(-1, 1) == -1, "normal NETISO returns exact EOF counts and rejects a negative offset");

      // The second client open, then use a request/reply barrier on both worker threads.
      one.stat(PATH);
      two.stat(PATH);
      List<BenchmarkMonitor.Snapshot> snapshots = BenchmarkMonitor.getInstance().snapshots();
      check(snapshots.size() == 2 && snapshots.get(1).active && snapshots.get(1).mountBytes == 16
          && snapshots.get(1).syntheticBytes == size + 12 + SECTOR
          && snapshots.get(0).mountBytes == 0 && snapshots.get(0).syntheticBytes == size,
          "socket statistics account per client and split metadata, padding and synthetic bytes");
      SettingsService.setBenchmarkEnabled(false);
      check(one.openDirectory(DIRECTORY) == -1 && one.normal(first, 37).length == 37,
          "disabling removes enumeration immediately and leaves an open mount readable");
      check(two.open(PATH) == -1, "disabling also prevents fresh opens");
      check(two.open("/game.iso") == 3 && Arrays.equals(two.normal(0, 3), new byte[] {9, 8, 7}),
          "physical ISO open and read work unchanged");
      check(BenchmarkMonitor.getInstance().snapshots().size() == 2,
          "ordinary ISO traffic does not add a benchmark session");
      SettingsService.setBenchmarkEnabled(true);
      check(two.open(PATH) == disc.length(), "reenabling allows a new benchmark session");
      fails(EOFException.class, () -> two.critical(Long.MAX_VALUE, 1),
          "overflowing critical NETISO request closes the connection");
    }
    long active = BenchmarkMonitor.getInstance().snapshots().stream().filter(snapshot -> snapshot.active).count();
    check(active == 0, "benchmark sessions are finalized on disconnect");
  }

  private static void failedSocketWrite(long first) throws Exception {
    try (Context ctx = new Context(new Socket() {
      @Override public InetAddress getInetAddress() { return InetAddress.getLoopbackAddress(); }
      @Override public OutputStream getOutputStream() {
        return new OutputStream() {
          private boolean received;
          @Override public void write(int value) throws IOException { throw new IOException("fixture failure"); }
          @Override public void write(byte[] buffer, int offset, int length) throws IOException {
            if (received) throw new IOException("fixture disconnects after one completed write");
            received = true;
          }
        };
      }
    }, Collections.emptyList(), ANDROID.getContentResolver(), ANDROID)) {
      ctx.setFile(Collections.singleton(BenchmarkDisc.resolve(ANDROID, BenchmarkDisc.PATH)));
      fails(IOException.class, () -> new ReadFileCriticalCommand(ctx, 512 * 1024, first).executeTask(),
          "socket failure reaches the worker");
      check(BenchmarkMonitor.getInstance().snapshots().get(0).syntheticBytes == 256 * 1024,
          "failed socket writes preserve the count from earlier completed chunks");
    }
  }

  private static void measureLocalRead(BenchmarkDisc disc, long first) throws IOException {
    byte[] buffer = new byte[512 * 1024];
    for (int i = 0; i < 64; i++) disc.read(buffer, 0, buffer.length, first + (long) i * buffer.length);
    long start = System.nanoTime();
    long bytes = 0;
    int checksum = 0;
    for (int i = 0; i < 512; i++) {
      bytes += disc.read(buffer, 0, buffer.length, first + (long) i * buffer.length);
      checksum += buffer[i];
    }
    System.out.printf("Virtual ISO local read throughput: %.0f MB/s (%d bytes, checksum %d)%n",
        bytes * 1000.0 / (System.nanoTime() - start), bytes, checksum);
  }

  private static final class Netiso implements AutoCloseable {
    private final Socket client;
    private final Thread worker;
    private final DataInputStream in;
    private final OutputStream out;

    Netiso(Path root) throws IOException {
      try (ServerSocket listener = new ServerSocket(0)) {
        client = new Socket("127.0.0.1", listener.getLocalPort());
        client.setSoTimeout(10000);
        worker = new ContextHandler(listener.accept(), Collections.singletonList(root.toString()),
            ANDROID.getContentResolver(), (thread, error) -> {
              if (!(error instanceof IOException) && !(error instanceof PS3NetSrvException)) error.printStackTrace();
            }, ANDROID);
        worker.start();
      }
      in = new DataInputStream(client.getInputStream());
      out = client.getOutputStream();
    }

    private void request(int opcode, int auxiliary, int count, long position) throws IOException {
      out.write(ByteBuffer.allocate(16).putShort((short) opcode).putShort((short) auxiliary)
          .putInt(count).putLong(position).array());
    }

    private void path(int opcode, String path) throws IOException {
      byte[] encoded = path.getBytes(StandardCharsets.UTF_8);
      request(opcode, encoded.length, 0, 0);
      out.write(encoded);
    }

    long open(String path) throws IOException {
      path(0x1224, path);
      long length = in.readLong();
      in.readLong();
      return length;
    }

    int openDirectory(String path) throws IOException {
      path(0x122a, path);
      return in.readInt();
    }

    boolean containsEntry(String name, boolean directory, long length) throws IOException {
      request(0x1232, 0, 0, 0);
      long count = in.readLong();
      boolean found = false;
      for (int i = 0; i < count; i++) {
        long size = in.readLong();
        in.readLong();
        boolean dir = in.readBoolean();
        byte[] encoded = receive(512);
        int end = 0;
        while (encoded[end] != 0) end++;
        if (name.equals(new String(encoded, 0, end, StandardCharsets.UTF_8))) {
          found = dir == directory && (directory || size == length);
        }
      }
      return found;
    }

    long stat(String path) throws IOException {
      path(0x1230, path);
      long length = in.readLong();
      receive(25);
      return length;
    }

    boolean isBenchmarkEntry(boolean v2, long length) throws IOException {
      request(v2 ? 0x122f : 0x122b, 0, 0, 0);
      long size = in.readLong();
      if (v2) receive(24);
      int nameLength = in.readUnsignedShort();
      boolean directory = in.readBoolean();
      String name = new String(receive(nameLength), StandardCharsets.UTF_8);
      return size == length && !directory && BenchmarkDisc.NAME.equals(name);
    }

    byte[] cd(long sector) throws IOException {
      request(0x1226, 0, (int) sector, 1L << 32);
      return receive(SECTOR);
    }

    byte[] critical(long position, int length) throws IOException {
      request(0x1225, 0, length, position);
      return receive(length);
    }

    int readCount(long position, int length) throws IOException {
      request(0x1227, 0, length, position);
      return in.readInt();
    }

    byte[] normal(long position, int length) throws IOException {
      return receive(readCount(position, length));
    }

    private byte[] receive(int length) throws IOException {
      byte[] bytes = new byte[length];
      in.readFully(bytes);
      return bytes;
    }

    @Override
    public void close() throws Exception {
      client.close();
      worker.join(10000);
      if (worker.isAlive()) throw new AssertionError("NETISO test worker did not stop");
    }
  }
}
