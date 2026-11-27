import java.io.*;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.commands.GetDirSizeCommand;
import com.jhonju.ps3netsrv.server.commands.IResult;
import com.jhonju.ps3netsrv.server.commands.OpenDirCommand;
import com.jhonju.ps3netsrv.server.commands.OpenFileCommand;
import com.jhonju.ps3netsrv.server.commands.ReadCD2048Command;
import com.jhonju.ps3netsrv.server.commands.ReadDirEntryCommand;
import com.jhonju.ps3netsrv.server.commands.ReadDirEntryCommandV2;
import com.jhonju.ps3netsrv.server.commands.ReadFileCommand;
import com.jhonju.ps3netsrv.server.commands.ReadFileCriticalCommand;
import com.jhonju.ps3netsrv.server.commands.StatFileCommand;
import com.jhonju.ps3netsrv.server.io.*;

public class ModernizationRegressionTest extends TestSupport {
  static Object construct(String name, Class<?>[] types, Object... args) throws Exception {
    Constructor<?> constructor = Class.forName("com.jhonju.ps3netsrv.server.commands." + name)
        .getDeclaredConstructor(types);
    constructor.setAccessible(true);
    return constructor.newInstance(args);
  }

  static byte[] expected(long[] numbers, Short nameLength, Boolean directory, String name) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(bytes);
    for (long number : numbers) out.writeLong(number);
    if (nameLength != null) out.writeShort(nameLength);
    if (directory != null) out.writeBoolean(directory);
    if (name != null) out.write(name.getBytes(StandardCharsets.UTF_8));
    return bytes.toByteArray();
  }

  static void wireFormats() throws Exception {
    IResult opened = (IResult) construct("OpenFileCommand$OpenFileResult",
        new Class<?>[]{long.class, long.class}, 0x0102030405060708L, 1234567L);
    check(Arrays.equals(opened.toByteArray(), expected(new long[]{0x0102030405060708L, 1234567L}, null, null, null)),
        "OPEN_FILE preserves the exact 16-byte big-endian response");
    IResult missing = (IResult) construct("OpenFileCommand$OpenFileResult", new Class<?>[0]);
    check(Arrays.equals(missing.toByteArray(), expected(new long[]{-1, -1}, null, null, null)),
        "OPEN_FILE preserves failure sentinels");
    IResult stat = (IResult) construct("StatFileCommand$StatFileResult",
        new Class<?>[]{long.class, long.class, long.class, long.class, boolean.class},
        0x100000001L, 10L, 20L, 30L, false);
    check(Arrays.equals(stat.toByteArray(), expected(new long[]{0x100000001L, 10, 20, 30}, null, false, null)),
        "STAT_FILE preserves 64-bit sizes and its 33-byte response");

    String name = "ação.iso";
    short nameBytes = (short) name.getBytes(StandardCharsets.UTF_8).length;
    IResult entry = (IResult) construct("ReadDirEntryCommand$ReadDirEntryResult",
        new Class<?>[]{long.class, boolean.class, String.class}, 7L, false, name);
    check(Arrays.equals(entry.toByteArray(), expected(new long[]{7}, nameBytes, false, name)),
        "READ_DIR_ENTRY preserves the header and UTF-8 payload without extra padding");
    IResult entryV2 = (IResult) construct("ReadDirEntryCommandV2$ReadDirEntryResultV2",
        new Class<?>[]{long.class, long.class, long.class, long.class, boolean.class, String.class},
        7L, 10L, 20L, 30L, true, name);
    check(Arrays.equals(entryV2.toByteArray(), expected(new long[]{7, 10, 20, 30}, nameBytes, true, name)),
        "READ_DIR_ENTRY_V2 preserves timestamps, directory flag and UTF-8 payload");
    IResult empty = (IResult) construct("ReadDirEntryCommand$ReadDirEntryResult", new Class<?>[0]);
    IResult emptyV2 = (IResult) construct("ReadDirEntryCommandV2$ReadDirEntryResultV2", new Class<?>[0]);
    check(Arrays.equals(empty.toByteArray(), expected(new long[]{-1}, (short) 0, false, null))
        && Arrays.equals(emptyV2.toByteArray(), expected(new long[]{-1, 0, 0, 0}, (short) 0, false, null)),
        "both directory entry versions mark end of directory with size -1");

    Object record = construct("ReadDirCommand$ReadDirEntry",
        new Class<?>[]{long.class, long.class, boolean.class, String.class}, 7L, 10L, false, name);
    IResult listing = (IResult) construct("ReadDirCommand$ReadDirResult",
        new Class<?>[]{List.class}, Collections.singletonList(record));
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    bytes.write(expected(new long[]{1, 7, 10}, null, false, null));
    byte[] paddedName = new byte[512];
    byte[] encoded = name.getBytes(StandardCharsets.UTF_8);
    System.arraycopy(encoded, 0, paddedName, 0, encoded.length);
    bytes.write(paddedName);
    check(Arrays.equals(listing.toByteArray(), bytes.toByteArray()),
        "READ_DIR writes its count and fixed records directly without changing any bytes");
  }

  static class TrackedFile extends FileCustom {
    int closeCount;
    final Map<String, IFile> children = new HashMap<>();
    TrackedFile(File file) throws IOException { super(file); }
    public IFile findFile(String name) throws IOException {
      return children.containsKey(name) ? children.get(name) : super.findFile(name);
    }
    public void close() throws IOException { closeCount++; super.close(); }
  }

  static void sfoOwnership(Path base) throws Exception {
    Path game = directory(base, "sfo-game");
    Path ps3 = directory(game, "PS3_GAME");
    Path path = ps3.resolve("PARAM.SFO");
    byte[] data = new byte[55];
    ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0, 0x46535000).putInt(8, 36).putInt(12, 45).putInt(16, 1).putInt(24, 10);
    System.arraycopy("TITLE_ID\0".getBytes(StandardCharsets.US_ASCII), 0, data, 36, 9);
    System.arraycopy("BCES00104\0".getBytes(StandardCharsets.US_ASCII), 0, data, 45, 10);
    for (boolean valid : new boolean[]{true, false}) {
      Files.write(path, valid ? data : new byte[12]);
      TrackedFile sfo = new TrackedFile(path.toFile());
      TrackedFile directory = new TrackedFile(ps3.toFile());
      directory.children.put("PARAM.SFO", sfo);
      try (TrackedFile root = new TrackedFile(game.toFile())) {
        root.children.put("PS3_GAME", directory);
        String title = ParamSfoParser.getTitleId(root);
        check(valid ? "BCES00104".equals(title) : title == null, "SFO parsing valid=" + valid);
        check(sfo.closeCount == 1 && directory.closeCount == 1 && root.closeCount == 0,
            "SFO parser closes owned handles and retains the caller's root, valid=" + valid);
      }
    }
    Files.write(path, data);
    try (IFile root = FileRegressionTest.document(game)) {
      check("BCES00104".equals(ParamSfoParser.getTitleId(root)), "SFO parsing works through SAF");
      check(android.os.ParcelFileDescriptor.openCount == 0, "SFO parser releases SAF descriptors immediately");
    }
  }

  static void directorySizesAndPaths(Path base) throws Exception {
    Path first = directory(base, "size-first"), second = directory(base, "size-second");
    Files.write(first.resolve("a.bin"), new byte[5]);
    Files.write(directory(first, "nested").resolve("b.bin"), new byte[7]);
    Files.write(second.resolve("c.bin"), new byte[3]);
    for (boolean saf : new boolean[]{false, true}) {
      String prefix = saf ? "content:" : "";
      MemorySocket socket = new MemorySocket("/");
      try (Context ctx = context(socket, prefix + first, prefix + second)) {
        new GetDirSizeCommand(ctx, (short) 1).executeTask();
        check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == 15,
            "directory size sums nested files and multiple roots, SAF=" + saf);
      }
      check(android.os.ParcelFileDescriptor.openCount == 0, "directory size releases SAF descriptors");
    }
    Path split = directory(first, "split");
    Files.write(split.resolve("game.iso.0"), new byte[6]);
    Files.write(split.resolve("game.iso.1"), new byte[4]);
    for (boolean saf : new boolean[]{false, true}) {
      String root = (saf ? "content:" : "") + first;
      MemorySocket splitSize = new MemorySocket("/split");
      try (Context ctx = context(splitSize, root)) {
        new GetDirSizeCommand(ctx, (short) 6).executeTask();
        check(ByteBuffer.wrap(splitSize.output.toByteArray()).getLong() == 10,
            "directory size counts each ISO part once, SAF=" + saf);
      }
      MemorySocket missingSize = new MemorySocket("/absent");
      try (Context ctx = context(missingSize, root)) {
        new GetDirSizeCommand(ctx, (short) 7).executeTask();
        check(ByteBuffer.wrap(missingSize.output.toByteArray()).getLong() == -1,
            "missing directory returns the error sentinel, SAF=" + saf);
      }
    }
    Files.write(first.resolve("shared.bin"), new byte[5]);
    Files.write(second.resolve("shared.bin"), new byte[3]);
    MemorySocket sizeSocket = new MemorySocket("/shared.bin");
    try (Context ctx = context(sizeSocket, first.toString(), second.toString())) {
      new GetDirSizeCommand(ctx, (short) 11).executeTask();
      check(ByteBuffer.wrap(sizeSocket.output.toByteArray()).getLong() == 8,
          "size traversal sums file matches instead of replacing the previous total");
    }
    for (String path : new String[]{"/a.bin\0\0", "/a.bin"}) {
      try (Context ctx = context(new MemorySocket(path), first.toString())) {
        Set<IFile> files = new ProbeCommand(ctx, path).resolve();
        ctx.setFile(files);
        check(files.size() == 1 && files.iterator().next().length() == 5,
            "path normalization accepts an optional trailing NUL suffix");
      }
    }
  }

  static void metadataBackedPayloadRead(Path base) throws Exception {
    Path path=base.resolve("payload.bundle");byte[] expected={9,8,7,6};Files.write(path,expected);
    androidx.documentfile.provider.DocumentFile provider=new androidx.documentfile.provider.DocumentFile(path.toFile()) {
      public boolean isFile() { throw new AssertionError("Payload type was already supplied by the directory query"); }
      public String getName() { throw new AssertionError("Payload name was already supplied by the directory query"); }
      public androidx.documentfile.provider.DocumentFile getParentFile() {
        throw new AssertionError("Ordinary game assets must not query their parent for ISO encryption");
      }
    };
    android.content.Context app=new android.content.Context();
    try(IFile file=new DocumentFileCustom(provider,app.getContentResolver(),app,"payload.bundle",expected.length,false)) {
      byte[] actual=new byte[expected.length];
      check(file.read(actual,0)==actual.length&&Arrays.equals(actual,expected),
          "SAF payload with known metadata reads exact bytes without metadata or parent queries");
    }
    check(android.os.ParcelFileDescriptor.openCount==0,"metadata-backed payload closes its descriptor");
  }

  static void independentReadAndDirectoryState(Path base) throws Exception {
    Files.write(base.resolve("opened.iso"), new byte[]{42});
    Files.write(base.resolve("info.iso"), new byte[]{7});
    MemorySocket socket = new MemorySocket("/opened.iso/info.iso/");
    try (Context ctx = context(socket, base.toString())) {
      new OpenFileCommand(ctx, (short) 11).executeTask();
      new StatFileCommand(ctx, (short) 9).executeTask();
      new OpenDirCommand(ctx, (short) 1).executeTask();
      socket.output.reset();
      new ReadFileCriticalCommand(ctx, 1, 0).executeTask();
      check(Arrays.equals(socket.output.toByteArray(), new byte[]{42}),
          "STAT_FILE and OPEN_DIR preserve the opened file");
      check(ctx.getDirectories().iterator().next().isDirectory(),
          "file reads preserve the opened directory");
    }
  }

  static void directoryEntryIteration(Path base) throws Exception {
    Path first = directory(base, "entry-first"), second = directory(base, "entry-second");
    String prioritized = "ação.iso";
    Files.write(first.resolve(prioritized), new byte[5]);
    Files.write(second.resolve(prioritized), new byte[6]);
    Files.write(second.resolve("other.iso"), new byte[7]);

    MemorySocket socket = new MemorySocket("/");
    try (Context ctx = context(socket, first.toString(), second.toString())) {
      new OpenDirCommand(ctx, (short) 1).executeTask();
      socket.output.reset();
      new ReadDirEntryCommand(ctx).executeTask();
      byte[] firstReply = socket.output.toByteArray();
      check(Arrays.equals(firstReply, expected(new long[]{5},
          (short) prioritized.getBytes(StandardCharsets.UTF_8).length, false, prioritized)),
          "first directory entry reports the file size and UTF-8 byte length");
      socket.output.reset();
      new ReadDirEntryCommandV2(ctx).executeTask();
      byte[] secondReply = socket.output.toByteArray();
      check(ByteBuffer.wrap(secondReply).getLong() == 7
          && new String(secondReply, 35, secondReply.length - 35, StandardCharsets.UTF_8).equals("other.iso"),
          "both entry commands advance one shared cursor and skip lower-priority duplicates");
      socket.output.reset();
      new ReadDirEntryCommand(ctx).executeTask();
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == -1 && ctx.getDirectories() == null,
          "the last directory entry is followed by an end marker and resource cleanup");
    }
  }

  static void redumpKeyParsing() throws Exception {
    class KeyInput extends ByteArrayInputStream {
      byte[] workBuffer;

      KeyInput(byte[] data) { super(data); }

      @Override
      public synchronized int read(byte[] output, int offset, int length) {
        workBuffer = output;
        return super.read(output, offset, Math.min(3, length));
      }

      boolean cleared() {
        return Arrays.equals(workBuffer, new byte[workBuffer.length]);
      }
    }

    byte[] expected = {0x01, 0x23, 0x45, 0x67, (byte) 0x89, (byte) 0xab, (byte) 0xcd, (byte) 0xef,
        (byte) 0xfe, (byte) 0xdc, (byte) 0xba, (byte) 0x98, 0x76, 0x54, 0x32, 0x10};
    KeyInput raw = new KeyInput(expected);
    KeyInput hex = new KeyInput(" \t0123456789aBCDefFEDCba9876543210\r\n".getBytes(StandardCharsets.US_ASCII));
    check(Arrays.equals(expected, EncryptionKeyHelper.parseKeyFromStream(raw)) && raw.cleared(),
        "Redump accepts fragmented raw keys and clears the parser buffer");
    check(Arrays.equals(expected, EncryptionKeyHelper.parseKeyFromStream(hex)) && hex.cleared(),
        "Redump accepts trimmed mixed-case hex keys and clears the parser buffer");

    KeyInput invalid = new KeyInput("0123456789abcdeffedcba987654321g".getBytes(StandardCharsets.US_ASCII));
    fails(IOException.class, () -> EncryptionKeyHelper.parseKeyFromStream(invalid), "Redump rejects invalid hex");
    check(invalid.cleared(), "Redump clears the parser buffer on invalid hex");
  }

  static void lazyReadBuffer(Path base) throws Exception {
    Path path = base.resolve("buffer.bin");
    Files.write(path, new byte[]{42});
    MemorySocket socket = new MemorySocket("");
    try (Context ctx = context(socket)) {
      ctx.setFile(Collections.singleton(new FileCustom(path.toFile())));
      check(field(ctx, "outputBuffer") == null, "opening a connection and file leaves the read buffer unallocated");
      new ReadFileCommand(ctx, 0, 0).executeTask();
      new ReadFileCriticalCommand(ctx, 0, 0).executeTask();
      new ReadCD2048Command(ctx, 0, 0).executeTask();
      check(field(ctx, "outputBuffer") == null && Arrays.equals(socket.output.toByteArray(), new byte[4]),
          "empty reads preserve their replies without allocating the read buffer");
      new ReadFileCommand(ctx, 1, 0).executeTask();
      Object buffer = field(ctx, "outputBuffer");
      new ReadFileCriticalCommand(ctx, 1, 0).executeTask();
      check(buffer != null && buffer == field(ctx, "outputBuffer"),
          "normal and critical reads reuse the same lazily allocated buffer");
    }
  }

  public static void main(String[] args) throws Exception {
    Path base = Files.createTempDirectory(Paths.get(args[0]), "modernization-");
    wireFormats();
    sfoOwnership(base);
    directorySizesAndPaths(base);
    metadataBackedPayloadRead(base);
    independentReadAndDirectoryState(base);
    directoryEntryIteration(base);
    redumpKeyParsing();
    lazyReadBuffer(base);
  }
}
