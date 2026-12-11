import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.commands.OpenDirCommand;
import com.jhonju.ps3netsrv.server.commands.OpenFileCommand;
import com.jhonju.ps3netsrv.server.commands.ReadCD2048Command;
import com.jhonju.ps3netsrv.server.commands.ReadDirCommand;
import com.jhonju.ps3netsrv.server.commands.ReadDirEntryCommandV2;
import com.jhonju.ps3netsrv.server.commands.ReadFileCommand;
import com.jhonju.ps3netsrv.server.commands.StatFileCommand;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

class ChdRegressionTest extends TestSupport {
  private static final String IMAGE = "/PSXISO/disc.Chd";
  private static final String CUE = "/PSXISO/disc.cue";
  private static final String BIN_CUE = "FILE \"disc.bin\" BINARY\r\n  TRACK 01 MODE2/2352\r\n    INDEX 01 00:00:00\r\n";
  private static final int DISC_BYTES = 40 * 2352;

  private static void exerciseProtocol(Path root, boolean saf) throws Exception {
    String shared = saf ? "content:" + root : root.toString();
    String paths = IMAGE + IMAGE + "/PSXISO" + "/PSXISO" + CUE + CUE;
    MemorySocket socket = new MemorySocket(paths);
    try (Context context = context(socket, shared)) {
      new StatFileCommand(context, (short) IMAGE.length()).executeTask();
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == DISC_BYTES, "CHD STAT reports decoded size, SAF=" + saf);
      socket.output.reset();
      new OpenFileCommand(context, (short) IMAGE.length()).executeTask();
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == DISC_BYTES, "CHD OPEN reports decoded size, SAF=" + saf);
      socket.output.reset();

      new ReadCD2048Command(context, 16, 2).executeTask();
      byte[] sectors = socket.output.toByteArray();
      check(sectors.length == 4096 && new String(sectors, 1, 5, StandardCharsets.US_ASCII).equals("CD001")
          && sectors[2047] == 17 && sectors[2048] == 18, "CHD CD2048 returns Mode 2 payloads, SAF=" + saf);
      socket.output.reset();

      new ReadFileCommand(context, 20, 19 * 2352 - 2).executeTask();
      byte[] boundary = socket.output.toByteArray();
      check(ByteBuffer.wrap(boundary).getInt() == 20 && Arrays.equals(Arrays.copyOfRange(boundary, 6, 14),
          new byte[] {0, 0, 0, 0, (byte) 0xae, 4, (byte) 0x94, 3}),
          "CHD reads across the CD track padding and restores audio byte order, SAF=" + saf);
      socket.output.reset();

      new OpenDirCommand(context, (short) "/PSXISO".length()).executeTask();
      socket.output.reset();
      new ReadDirCommand(context).executeTask();
      ByteBuffer listing = ByteBuffer.wrap(socket.output.toByteArray());
      check(listing.getLong() == 1 && listing.getLong() == DISC_BYTES, "CHD READ_DIR reports decoded size once, SAF=" + saf);
      socket.output.reset();
      new OpenDirCommand(context, (short) "/PSXISO".length()).executeTask();
      socket.output.reset();
      new ReadDirEntryCommandV2(context).executeTask();
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == DISC_BYTES, "CHD READ_DIR_ENTRY reports decoded size, SAF=" + saf);
      socket.output.reset();

      new StatFileCommand(context, (short) CUE.length()).executeTask();
      int cueSize = (int) ByteBuffer.wrap(socket.output.toByteArray()).getLong();
      socket.output.reset();
      new OpenFileCommand(context, (short) CUE.length()).executeTask();
      check(cueSize > 0 && ByteBuffer.wrap(socket.output.toByteArray()).getLong() == cueSize,
          "CHD cuesheet can be stat'ed and opened, SAF=" + saf);
      socket.output.reset();
      new ReadFileCommand(context, cueSize, 0).executeTask();
      String cue = new String(socket.output.toByteArray(), 4, cueSize, StandardCharsets.UTF_8);
      check(cue.contains("TRACK 02 AUDIO\r\n    INDEX 00 00:00:19\r\n    INDEX 01 00:00:22"),
          "CHD cuesheet preserves the stored audio pregap and start of the track, SAF=" + saf);
    }
    check(android.os.ParcelFileDescriptor.openCount == 0, "CHD closes all SAF descriptors");
  }

  private static void exerciseBadMap(Path root) throws Exception {
    Path file = root.resolve("broken.chd");
    byte[] data = Files.readAllBytes(root.resolve(IMAGE.substring(1)));
    int map = (int) ByteBuffer.wrap(data).getLong(40);
    data[map + 10] ^= 1;
    Files.write(file, data);
    MemorySocket socket = new MemorySocket("/broken.chd" + IMAGE);
    try (Context context = context(socket, root.toString())) {
      fails(PS3NetSrvException.class, () -> new OpenFileCommand(context, (short) "/broken.chd".length()).executeTask(),
          "CHD rejects a bad map checksum");
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == -1 && context.getFile() == null,
          "Invalid CHD returns the NETISO OPEN error");
      socket.output.reset();
      new OpenFileCommand(context, (short) IMAGE.length()).executeTask();
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == DISC_BYTES, "Valid CHD opens after a failed OPEN");
    }
  }

  private static void exerciseSessionMetadata(Path root, Path fixture) throws Exception {
    byte[] source = Files.readAllBytes(fixture);
    byte[] firstSession = "SESSION:1 TRACK:1\0".getBytes(StandardCharsets.US_ASCII);
    byte[] secondSession = "SESSION:2 TRACK:2\0".getBytes(StandardCharsets.US_ASCII);
    ByteBuffer data = ByteBuffer.allocate(source.length + 2 * 16 + firstSession.length + secondSession.length);
    data.put(source);
    long originalMetadata = data.getLong(48);
    data.putLong(48, source.length);
    // A CHSE entry names the first track of each session.
    data.putInt(0x43485345).putInt(firstSession.length).putLong(originalMetadata).put(firstSession);

    String singleSession = "/single-session.chd";
    Files.write(root.resolve(singleSession.substring(1)), Arrays.copyOf(data.array(), data.position()));
    data.putLong(source.length + 8, data.position());
    data.putInt(0x43485345).putInt(secondSession.length).putLong(originalMetadata).put(secondSession);
    String multiSession = "/multi-session.chd";
    Files.write(root.resolve(multiSession.substring(1)), data.array());

    MemorySocket socket = new MemorySocket(singleSession + multiSession + multiSession);
    try (Context context = context(socket, root.toString())) {
      new StatFileCommand(context, (short) singleSession.length()).executeTask();
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == DISC_BYTES, "CHD accepts single-session metadata");
      socket.output.reset();
      new StatFileCommand(context, (short) multiSession.length()).executeTask();
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == -1, "Multisession CHD fails STAT");
      socket.output.reset();
      fails(PS3NetSrvException.class, () -> new OpenFileCommand(context, (short) multiSession.length()).executeTask(),
          "Multisession CHD fails OPEN");
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == -1 && context.getFile() == null,
          "Multisession CHD sends the NETISO OPEN error");
    }
  }

  private static void exerciseUnsupportedCodec(Path build, Path fixture, boolean saf) throws Exception {
    Path root = Files.createTempDirectory(build, "chd-unsupported-");
    byte[] data = Files.readAllBytes(fixture);
    // Replace the first codec in the v5 header with cdzs (CD Zstandard).
    ByteBuffer.wrap(data).putInt(16, 0x63647a73);
    Path image = root.resolve(IMAGE.substring(1));
    Files.createDirectories(image.getParent());
    Files.write(image, data);

    MemorySocket socket = new MemorySocket(IMAGE + IMAGE + CUE + CUE + "/PSXISO");
    try (Context context = context(socket, sharedRoot(root, saf))) {
      new StatFileCommand(context, (short) IMAGE.length()).executeTask();
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == -1, "Unsupported CHD fails STAT, SAF=" + saf);
      socket.output.reset();
      fails(PS3NetSrvException.class, () -> new OpenFileCommand(context, (short) IMAGE.length()).executeTask(),
          "Unsupported CHD fails OPEN, SAF=" + saf);
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == -1, "Unsupported CHD sends the OPEN error");
      socket.output.reset();

      new StatFileCommand(context, (short) CUE.length()).executeTask();
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == -1, "Unsupported CHD has no generated CUE to stat");
      socket.output.reset();
      fails(PS3NetSrvException.class, () -> new OpenFileCommand(context, (short) CUE.length()).executeTask(),
          "Unsupported CHD has no generated CUE to open");
      check(ByteBuffer.wrap(socket.output.toByteArray()).getLong() == -1, "Missing generated CUE sends the OPEN error");
      socket.output.reset();

      new OpenDirCommand(context, (short) "/PSXISO".length()).executeTask();
      socket.output.reset();
      new ReadDirCommand(context).executeTask();
      ByteBuffer listing = ByteBuffer.wrap(socket.output.toByteArray());
      check(listing.getLong() == 1 && listing.getLong() == data.length,
          "Unsupported CHD keeps its physical size in directory listings, SAF=" + saf);
    }
    check(android.os.ParcelFileDescriptor.openCount == 0, "Unsupported CHD releases its SAF descriptors");
  }

  private static void exerciseCuePriority(Path firstRoot, Path secondRoot, boolean saf) throws Exception {
    String[] roots = {sharedRoot(firstRoot, saf), sharedRoot(secondRoot, saf)};
    String cue = statAndReadCue(CUE, roots);
    check(cue.startsWith("FILE \"disc.Chd\" BINARY") && cue.contains("INDEX 01 00:00:22"),
        "Generated CUE matches the first CHD despite a physical CUE in another root, SAF=" + saf);
    check(statAndReadCue(CUE, roots[1], roots[0]).equals(BIN_CUE),
        "Physical BIN/CUE in the first root takes precedence over a CHD in another root, SAF=" + saf);

    String conventional = "/PSXISO/standalone.cue";
    check(statAndReadCue(conventional, roots).contains("FILE \"standalone.bin\" BINARY"),
        "Physical CUE still opens when there is no matching CHD, SAF=" + saf);
  }

  private static String statAndReadCue(String path, String... roots) throws Exception {
    MemorySocket socket = new MemorySocket(path + path);
    try (Context context = context(socket, roots)) {
      new StatFileCommand(context, (short) path.length()).executeTask();
      long size = ByteBuffer.wrap(socket.output.toByteArray()).getLong();
      socket.output.reset();
      new OpenFileCommand(context, (short) path.length()).executeTask();
      check(size > 0 && ByteBuffer.wrap(socket.output.toByteArray()).getLong() == size, "CUE STAT and OPEN agree for " + path);
      socket.output.reset();
      new ReadFileCommand(context, (int) size, 0).executeTask();
      return new String(socket.output.toByteArray(), 4, (int) size, StandardCharsets.UTF_8);
    }
  }

  private static String sharedRoot(Path root, boolean saf) {
    return saf ? "content:" + root : root.toString();
  }

  public static void main(String[] args) throws Exception {
    Path build = Paths.get(args[0]).toAbsolutePath();
    Path root = Files.createTempDirectory(build, "chd-");
    Path image = root.resolve(IMAGE.substring(1));
    Files.createDirectories(image.getParent());
    Path fixture = build.getParent().getParent().resolve("app/src/androidTest/assets/chd/cd-cdlz.chd");
    Files.copy(fixture, image);
    exerciseProtocol(root, false);
    exerciseProtocol(root, true);
    exerciseBadMap(root);
    exerciseSessionMetadata(root, fixture);
    exerciseUnsupportedCodec(build, fixture, false);
    exerciseUnsupportedCodec(build, fixture, true);

    Path secondRoot = Files.createTempDirectory(build, "chd-secondary-");
    Path secondCue = secondRoot.resolve(CUE.substring(1));
    Files.createDirectories(secondCue.getParent());
    Files.write(secondCue, BIN_CUE.getBytes(StandardCharsets.US_ASCII));
    Files.write(secondCue.resolveSibling("disc.bin"), new byte[2352]);
    Files.write(secondCue.resolveSibling("standalone.cue"), "FILE \"standalone.bin\" BINARY\r\n".getBytes(StandardCharsets.US_ASCII));
    exerciseCuePriority(root, secondRoot, false);
    exerciseCuePriority(root, secondRoot, true);

    String original = "FILE \"disc.Chd\" BINARY\r\n  TRACK 01 MODE2/2352\r\n    INDEX 01 00:00:00\r\n";
    Files.write(root.resolve(CUE.substring(1)), original.getBytes(StandardCharsets.US_ASCII));
    for (boolean saf : new boolean[] {false, true}) {
      check(statAndReadCue(CUE, sharedRoot(root, saf), sharedRoot(secondRoot, saf)).equals(original),
          "A physical CUE from the CHD's own root takes precedence, SAF=" + saf);
    }
    check(android.os.ParcelFileDescriptor.openCount == 0, "CUE resolution releases all SAF descriptors");
  }
}
