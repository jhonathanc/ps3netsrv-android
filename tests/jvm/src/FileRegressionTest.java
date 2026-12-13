import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;
import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.commands.*;
import com.jhonju.ps3netsrv.server.io.*;
import com.jhonju.ps3netsrv.server.utils.BinaryUtils;
import androidx.documentfile.provider.DocumentFile;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class FileRegressionTest extends TestSupport {
  private static final int ISO_SECTOR = 2048;
  private static final int PRIMARY_DESCRIPTOR = 16 * ISO_SECTOR;
  private static final int JOLIET_DESCRIPTOR = 17 * ISO_SECTOR;
  private static final int ROOT_RECORD_OFFSET = 156;

  static IFile document(Path path) throws Exception {
    android.content.Context app = new android.content.Context();
    return new DocumentFileCustom(DocumentFile.fromTreeUri(app, android.net.Uri.parse("content:" + path)),
        app.getContentResolver(), app);
  }
  static byte[] critical(IFile file, int length, long offset) throws Exception {
    MemorySocket socket = new MemorySocket("");
    try (Context ctx = context(socket)) {
      ctx.setFile(Collections.singleton(file));
      new ReadFileCriticalCommand(ctx, length, offset).executeTask();
      return socket.output.toByteArray();
    }
  }
  static Map<String,Long> listing(Context ctx, MemorySocket socket) throws Exception {
    new ReadDirCommand(ctx).executeTask();
    byte[] bytes = socket.output.toByteArray(); ByteBuffer buffer=ByteBuffer.wrap(bytes);
    long count=buffer.getLong(); check(bytes.length == 8 + count*529, "directory records are exactly 529 bytes");
    Map<String,Long> entries=new HashMap<>();
    for(int i=0;i<count;i++) {
      long size=buffer.getLong();buffer.getLong();buffer.get();byte[] name=new byte[512];buffer.get(name);
      int end=0;while(end<512&&name[end]!=0)end++;
      check(end<512, "directory name is null terminated");
      entries.put(new String(name,0,end,StandardCharsets.UTF_8),size);
    }
    return entries;
  }

  private static int isoExtent(byte[] image, int record) {
    return ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN).getInt(record + 2) * ISO_SECTOR;
  }

  private static Map<String, Integer> isoDirectory(byte[] image, int directoryRecord, Charset encoding) {
    int start = isoExtent(image, directoryRecord);
    int size = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN).getInt(directoryRecord + 10);
    Map<String, Integer> entries = new LinkedHashMap<>();
    int record = start;
    while (record < start + size) {
      int length = Byte.toUnsignedInt(image[record]);
      if (length == 0) {
        record = (record / ISO_SECTOR + 1) * ISO_SECTOR;
        continue;
      }
      int nameLength = Byte.toUnsignedInt(image[record + 32]);
      int nameStart = record + 33;
      if (nameLength != 1 || (image[nameStart] != 0 && image[nameStart] != 1)) {
        String name = new String(image, nameStart, nameLength, encoding);
        if (entries.put(name, record) != null) {
          throw new AssertionError("Duplicate ISO directory entry: " + name);
        }
      }
      record += length;
    }
    return entries;
  }

  private static int entryExtent(byte[] image, Map<String, Integer> entries, String name) {
    Integer record = entries.get(name);
    if (record == null) {
      throw new AssertionError("Missing ISO directory entry: " + name + " in " + entries.keySet());
    }
    return isoExtent(image, record);
  }

  static void virtualDirectoryMounts(Path base) throws Exception {
    Path share=directory(base,"virtual-mounts");
    Path pkg=directory(share,"PKG");
    byte[] payload={31,32,33,34};Files.write(pkg.resolve("test.pkg"),payload);
    byte[] unicodePayload = {35, 36};
    Files.write(pkg.resolve("Ação漢.pkg"), unicodePayload);
    Path game=directory(share,"GAMES/Test"),ps3=directory(game,"PS3_GAME");
    byte[] sfo=new byte[55];
    ByteBuffer.wrap(sfo).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0,0x46535000).putInt(8,36).putInt(12,45).putInt(16,1).putInt(24,10);
    System.arraycopy("TITLE_ID\0".getBytes(StandardCharsets.US_ASCII),0,sfo,36,9);
    System.arraycopy("BCES00104\0".getBytes(StandardCharsets.US_ASCII),0,sfo,45,10);
    Files.write(ps3.resolve("PARAM.SFO"),sfo);
    for(boolean saf:new boolean[]{false,true}) {
      String root=(saf?"content:":"")+share;
      for(String path:new String[]{"/***DVD***/PKG","/***DVD***/PKG\0",
          "/***DVD***/GAMES/Test","/***PS3***/GAMES/Test","/GAMES/Test"}) {
        MemorySocket socket=new MemorySocket(path);
        try(Context ctx=context(socket,root)) {
          new OpenFileCommand(ctx,(short)path.getBytes(StandardCharsets.UTF_8).length).executeTask();
          byte[] opened=socket.output.toByteArray();
          check(opened.length==16,"virtual mount OPEN retains its 16-byte reply");
          long size=ByteBuffer.wrap(opened).getLong();
          check(size>=17*2048&&size%2048==0,"virtual mount exposes sector-aligned ISO size: "+path+", SAF="+saf);
          socket.output.reset();
          new ReadFileCriticalCommand(ctx,(int)size,0).executeTask();
          byte[] image=socket.output.toByteArray();
          check(image.length==size&&new String(image,16*2048+1,5,StandardCharsets.US_ASCII).equals("CD001"),
              "virtual mount serves a readable ISO9660 descriptor: "+path+", SAF="+saf);
          check(image[16 * 2048 + 156] == 34 && image[16 * 2048 + 881] == 1,
              "virtual mount writes the ECMA-119 primary descriptor layout");
          check(image[JOLIET_DESCRIPTOR] == 2
              && new String(image, JOLIET_DESCRIPTOR + 1, 5, StandardCharsets.US_ASCII).equals("CD001")
              && image[JOLIET_DESCRIPTOR + 6] == 1
              && new String(image, JOLIET_DESCRIPTOR + 88, 3, StandardCharsets.US_ASCII).equals("%/E")
              && image[JOLIET_DESCRIPTOR + ROOT_RECORD_OFFSET] == 34 && image[JOLIET_DESCRIPTOR + 881] == 1,
              "virtual mount writes the Joliet level 3 supplementary descriptor");
          int terminator = 18 * ISO_SECTOR;
          check(Byte.toUnsignedInt(image[terminator]) == 255
              && new String(image, terminator + 1, 5, StandardCharsets.US_ASCII).equals("CD001")
              && image[terminator + 6] == 1, "Joliet descriptor precedes the volume descriptor terminator");
          String system=new String(image,2048,12,StandardCharsets.US_ASCII);
          check(path.startsWith("/***DVD***/")?!system.equals("PlayStation3"):system.equals("PlayStation3"),
              "explicit DVD/PS3 mode is respected while plain GAMES retains detection: "+path);
          if(path.contains("PKG")) {
            Map<String, Integer> primary = isoDirectory(image, PRIMARY_DESCRIPTOR + ROOT_RECORD_OFFSET,
                StandardCharsets.US_ASCII);
            Map<String, Integer> joliet = isoDirectory(image, JOLIET_DESCRIPTOR + ROOT_RECORD_OFFSET,
                StandardCharsets.UTF_16BE);
            int data = entryExtent(image, primary, "TEST.PKG;1");
            check(data == entryExtent(image, joliet, "test.pkg;1")
                && Arrays.equals(Arrays.copyOfRange(image, data, data + payload.length), payload),
                "ISO 9660 and Joliet share the original PKG payload, SAF=" + saf);
            int unicodeData = entryExtent(image, joliet, "Ação漢.pkg;1");
            check(Arrays.equals(Arrays.copyOfRange(image, unicodeData, unicodeData + unicodePayload.length),
                unicodePayload), "Joliet preserves Unicode and case in PKG names, SAF=" + saf);
          }
        }
        check(android.os.ParcelFileDescriptor.openCount==0,"virtual mount releases SAF descriptors");
      }
      try(Context ctx=context(new MemorySocket("/PKG"),root)) {
        Set<IFile> files=new ProbeCommand(ctx,"/PKG").resolve();ctx.setFile(files);
        check(files.iterator().next().isDirectory(),"ordinary PKG lookup remains a directory, SAF="+saf);
      }
      for (String path : new String[]{"/CLOSEFILE", "/CLOSEFILE\0"}) {
        MemorySocket close = new MemorySocket(path);
        try (Context ctx = context(close, root)) {
          ctx.setFile(Collections.singleton(new FileCustom(pkg.resolve("test.pkg").toFile())));
          new OpenFileCommand(ctx, (short) path.length()).executeTask();
          ByteBuffer reply = ByteBuffer.wrap(close.output.toByteArray());
          check(reply.getLong() == -1 && reply.getLong() == 0 && ctx.getFile() == null,
              "CLOSEFILE accepts optional trailing NUL without an error, SAF=" + saf);
        }
      }
      for(String path:new String[]{"/***PS3***/PKG","/***DVD***/PKG/test.pkg","/PKG"}) {
        MemorySocket socket=new MemorySocket(path);
        try(Context ctx=context(socket,root)) {
          fails(com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException.class,
              ()->new OpenFileCommand(ctx,(short)path.length()).executeTask(),
              "invalid file source fails OPEN: "+path+", SAF="+saf);
          byte[] reply=socket.output.toByteArray();
          check(reply.length==16&&ByteBuffer.wrap(reply).getLong()==-1&&ctx.getFile()==null,
              "invalid virtual ISO source returns the normal OPEN failure response");
        }
        check(android.os.ParcelFileDescriptor.openCount==0,"failed virtual mount releases SAF descriptors");
      }
    }
  }

  static void longVirtualNames(Path base) throws Exception {
    Path root = directory(base, "long-names");
    String directoryName = "a-virtual-iso-should-accept-this-long-directory-name-123456";
    Path child = directory(root, directoryName);
    Files.write(child.resolve("Straße.txt"), new byte[]{1});
    Files.write(child.resolve("Strasse.txt"), new byte[]{2});
    char[] commonPrefix = new char[72];
    Arrays.fill(commonPrefix, 'x');
    Files.write(child.resolve(new String(commonPrefix) + "-first.txt"), new byte[]{3});
    Files.write(child.resolve(new String(commonPrefix) + "-second.txt"), new byte[]{4});
    char[] veryLongName = new char[108];
    Arrays.fill(veryLongName, 'z');
    Path longDirectory = directory(root, new String(veryLongName));
    Files.write(longDirectory.resolve("marker.bin"), new byte[]{5});
    char[] unicodeStem = new char[40];
    Arrays.fill(unicodeStem, '\u6f22');
    String unicodeName = new String(unicodeStem) + ".bin";
    Files.write(child.resolve(unicodeName), new byte[]{6});
    try (IFile source = new FileCustom(root.toFile());
         VirtualIsoFile iso = new VirtualIsoFile(source, new android.content.Context(), false)) {
      byte[] image = new byte[(int) iso.length()];
      check(iso.read(image, 0) == image.length, "long and Unicode names mount without overflowing metadata");
      ByteBuffer metadata = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN);
      int table = metadata.getInt(16 * 2048 + 140) * 2048;
      int nameLength = Byte.toUnsignedInt(image[table + 10]);
      check(nameLength == directoryName.length(), "long ISO path table identifier has the correct byte count");
      int childLba = metadata.getInt(table + 12);
      String directory = new String(image, childLba * 2048, 2048, StandardCharsets.US_ASCII);
      check(directory.contains("STRA_UDF_E.TXT;1") && directory.contains("STRASSE.TXT;1"),
          "non-ASCII ISO identifier does not collide with an existing ASCII name");

      Map<String, Integer> rootEntries = isoDirectory(image, JOLIET_DESCRIPTOR + ROOT_RECORD_OFFSET,
          StandardCharsets.UTF_16BE);
      check(rootEntries.containsKey(directoryName), "Joliet preserves the long directory name and its case");
      check(rootEntries.size() == 2, "Joliet lists both long subdirectories");
      for (Map.Entry<String, Integer> entry : rootEntries.entrySet()) {
        if (!entry.getKey().equals(directoryName)) {
          Map<String, Integer> files = isoDirectory(image, entry.getValue(), StandardCharsets.UTF_16BE);
          check(entry.getKey().length() <= 64 && image[entryExtent(image, files, "marker.bin;1")] == 5,
              "a directory beyond the Joliet name limit can be mounted and read through its alias");
        }
      }
      int jolietDirRecord = rootEntries.get(directoryName);
      int jolietDir = isoExtent(image, jolietDirRecord);
      int jolietTableL = metadata.getInt(JOLIET_DESCRIPTOR + 140) * ISO_SECTOR;
      ByteBuffer metadataBe = ByteBuffer.wrap(image);
      int jolietTableM = metadataBe.getInt(JOLIET_DESCRIPTOR + 148) * ISO_SECTOR;
      for (int pathTable : new int[]{jolietTableL, jolietTableM}) {
        int entry = pathTable + 10;
        int identifierLength = Byte.toUnsignedInt(image[entry]);
        int lba = (pathTable == jolietTableL ? metadata : metadataBe).getInt(entry + 2);
        check(identifierLength == directoryName.length() * 2 && lba * ISO_SECTOR == jolietDir
            && new String(image, entry + 8, identifierLength, StandardCharsets.UTF_16BE).equals(directoryName),
            "Joliet path table points to the directory using its UCS-2 name");
      }
      Map<String, Integer> joliet = isoDirectory(image, jolietDirRecord, StandardCharsets.UTF_16BE);
      check(image[entryExtent(image, joliet, "Straße.txt;1")] == 1
          && image[entryExtent(image, joliet, "Strasse.txt;1")] == 2,
          "Joliet preserves colliding-looking names and their payloads");
      check(image[entryExtent(image, joliet, unicodeName + ";1")] == 6,
          "Joliet preserves Unicode even when the escaped primary name exceeds the record limit");
      Set<Byte> aliasedPayloads = new HashSet<>();
      Set<String> originalNames = new HashSet<>(Arrays.asList("Straße.txt;1", "Strasse.txt;1", unicodeName + ";1"));
      for (Map.Entry<String, Integer> entry : joliet.entrySet()) {
        if (!originalNames.contains(entry.getKey())) {
          check(entry.getKey().length() <= 64, "long names stay within the Joliet identifier limit");
          aliasedPayloads.add(image[isoExtent(image, entry.getValue())]);
        }
      }
      check(aliasedPayloads.equals(new HashSet<>(Arrays.asList((byte) 3, (byte) 4))),
          "Joliet gives long files with a shared prefix distinct, readable aliases");
    }
  }

  static void virtualIsoReadHandles(Path base) throws Exception {
    Path root = directory(base, "virtual-saf-read-handles");
    Path nested = directory(root, "nested");
    for (int i = 0; i < 24; i++) {
      Files.write(root.resolve(String.format(Locale.US, "part%02d.bin", i)), new byte[]{(byte) i});
    }
    Files.write(nested.resolve("joined.bin.66600"), new byte[]{41, 42});
    Files.write(nested.resolve("joined.bin.66601"), new byte[]{43});
    Files.write(nested.resolve("split.iso.0"), new byte[]{51, 52});
    Files.write(nested.resolve("split.iso.1"), new byte[]{53});
    int previousSdk = android.os.Build.VERSION.SDK_INT;
    android.os.Build.VERSION.SDK_INT = 21;
    android.content.Context app = new android.content.Context();
    android.content.ContentResolver resolver = app.getContentResolver();
    int lengthCalls = DocumentFile.lengthCalls;
    int lastModifiedCalls = DocumentFile.lastModifiedCalls;
    int listFilesCalls = DocumentFile.listFilesCalls;
    DocumentFile document = DocumentFile.fromTreeUri(app, android.net.Uri.parse("content:" + root));
    try (IFile source = new DocumentFileCustom(document, resolver, app);
         VirtualIsoFile iso = new VirtualIsoFile(source, app, false)) {
      check(android.os.ParcelFileDescriptor.openCount == 0, "virtual ISO scans without opening payload handles");
      check(resolver.queryCount == 2 && DocumentFile.listFilesCalls == listFilesCalls
          && DocumentFile.lengthCalls == lengthCalls
          && DocumentFile.lastModifiedCalls == lastModifiedCalls,
          "both ISO hierarchies share one provider query per directory with no extra metadata calls");
      List<?> entries = (List<?>) field(iso, "allFiles");
      byte[] one = new byte[1];
      long firstOffset = (Long) field(entries.get(0), "startOffset");
      for (int i = 0; i < 24; i++) {
        long offset = (Long) field(entries.get(i), "startOffset");
        if (iso.read(one, offset) != 1 || one[0] != i || android.os.ParcelFileDescriptor.openCount > 8) {
          throw new AssertionError("invalid payload or too many open virtual ISO files: " + i);
        }
      }
      check(iso.read(one, firstOffset) == 1 && one[0] == 0, "evicted virtual ISO files can be reopened");
      check(DocumentFile.lengthCalls == lengthCalls, "virtual ISO reuses SAF file lengths on cache misses");
      byte[] joined = new byte[3];
      long joinedOffset = (Long) field(entries.get(24), "startOffset");
      check(iso.read(joined, joinedOffset) == 3 && Arrays.equals(joined, new byte[]{41, 42, 43}),
          "virtual ISO assembles split files in nested SAF directories");
      check(DocumentFile.lengthCalls == lengthCalls, "virtual ISO reuses SAF file lengths for .666xx parts");
      long splitOffset = (Long) field(entries.get(25), "startOffset");
      check(iso.read(joined, splitOffset) == 3 && Arrays.equals(joined, new byte[]{51, 52, 53}),
          "virtual ISO finds the sibling of an ISO part in a nested SAF directory");
      check(resolver.queryCount == 2 && DocumentFile.listFilesCalls == listFilesCalls,
          "virtual ISO reads multipart files without relisting their parent");
    } finally {
      android.os.Build.VERSION.SDK_INT = previousSdk;
    }
    check(android.os.ParcelFileDescriptor.openCount == 0, "virtual ISO closes every cached payload handle");
  }

  static void virtualMultipartShortReads(Path base) throws Exception {
    Path root = directory(base, "virtual-short-parts");
    byte[][] parts = {{}, {11, 22}, {}, {33, 44}, {}};
    IFile[] files = new IFile[parts.length];
    int[] sizeQueries = {0};
    for (int index = 0; index < parts.length; ++index) {
      Path part = root.resolve(String.format(Locale.ROOT, "split.bin.666%02d", index));
      Files.write(part, parts[index]);
      files[index] = new FileCustom(part.toFile()) {
        @Override public long length() {
          sizeQueries[0]++;
          return super.length();
        }

        @Override public IFile openReadHandle() { return this; }

        @Override public int read(byte[] buffer, int offset, int length, long position) throws IOException {
          return super.read(buffer, offset, Math.min(1, length), position);
        }
      };
    }
    try (FileCustom source = new FileCustom(root.toFile()) {
      @Override public FileCustom scopedToTree() { return this; }
      @Override public IFile[] listFiles() { return files.clone(); }
    }; VirtualIsoFile iso = new VirtualIsoFile(source, new android.content.Context(), false)) {
      List<?> entries = (List<?>) field(iso, "allFiles");
      long offset = (Long) field(entries.get(0), "startOffset");
      int mountQueries = sizeQueries[0];
      byte[] output = new byte[5];
      check(iso.read(output, offset) == output.length && Arrays.equals(output, new byte[]{11, 22, 33, 44, 0}),
          "virtual multipart reads short chunks across empty parts and pads the last sector");
      check(iso.read(output, 1, 2, offset + 2) == 2 && output[1] == 33 && output[2] == 44,
          "virtual multipart can start exactly at a part boundary");
      check(sizeQueries[0] == mountQueries, "virtual multipart does not query part lengths during reads");
    }
  }

  static void virtualIsoWithoutSafSize(Path base) throws Exception {
    Path root = directory(base, "virtual-saf-without-sizes");
    byte[] payload = {9, 8, 7};
    Files.write(root.resolve("file.bin"), payload);
    android.content.Context app = new android.content.Context();
    android.content.ContentResolver resolver = app.getContentResolver();
    resolver.omitQuerySizes = true;
    DocumentFile document = DocumentFile.fromTreeUri(app, android.net.Uri.parse("content:" + root));
    try (IFile source = new DocumentFileCustom(document, resolver, app);
         VirtualIsoFile iso = new VirtualIsoFile(source, app, false)) {
      List<?> entries = (List<?>) field(iso, "allFiles");
      long offset = (Long) field(entries.get(0), "startOffset");
      byte[] output = new byte[payload.length];
      check(iso.read(output, offset) == output.length && Arrays.equals(output, payload),
          "virtual ISO can read SAF files whose provider omits the size column value");
    }
  }

  static void encryptedIsoReads(Path base, boolean threeK3y) throws Exception {
    String format = threeK3y ? "3k3y" : "Redump";
    Path ps3iso = directory(base, "PS3ISO");
    Path image = ps3iso.resolve(format + ".iso");
    int firstEncryptedSector = 256;
    int firstTrailingClearSector = firstEncryptedSector + 128;
    byte[] key = new byte[16];
    byte[] plain = new byte[(firstTrailingClearSector + 1) * ISO_SECTOR];
    Random random = new Random(31);
    random.nextBytes(key);
    random.nextBytes(plain);
    ByteBuffer.wrap(plain).putInt(0, 2).putInt(12, firstEncryptedSector - 1)
        .putInt(16, firstTrailingClearSector).putInt(20, firstTrailingClearSector);
    Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
    if (threeK3y) {
      System.arraycopy(BinaryUtils._3K3Y_ENCRYPTED_WATERMARK, 0, plain, BinaryUtils._3K3Y_WATERMARK_OFFSET, 16);
      System.arraycopy(key, 0, plain, BinaryUtils._3K3Y_KEY_OFFSET, 16);
      cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(BinaryUtils._3K3Y_D1_KEY, "AES"),
          new IvParameterSpec(BinaryUtils._3K3Y_D1_IV));
      key = cipher.doFinal(key);
    } else {
      Files.write(ps3iso.resolve(format + ".dkey"), key);
    }

    SecretKeySpec discKey = new SecretKeySpec(key, "AES");
    byte[] disc = plain.clone();
    byte[] iv = new byte[16];
    ByteBuffer ivBytes = ByteBuffer.wrap(iv);
    for (int sector = firstEncryptedSector; sector < firstTrailingClearSector; ++sector) {
      ivBytes.putInt(12, sector);
      cipher.init(Cipher.ENCRYPT_MODE, discKey, new IvParameterSpec(iv));
      int offset = sector * ISO_SECTOR;
      cipher.doFinal(plain, offset, ISO_SECTOR, disc, offset);
    }
    Files.write(image, disc);

    int firstEncryptedByte = firstEncryptedSector * ISO_SECTOR;
    int firstTrailingClearByte = firstTrailingClearSector * ISO_SECTOR;
    for (boolean saf : new boolean[]{false, true}) {
      String storage = format + " (SAF=" + saf + ")";
      IFile encrypted = saf ? document(image) : new FileCustom(image.toFile());
      check(Arrays.equals(critical(encrypted, firstTrailingClearByte - firstEncryptedByte, firstEncryptedByte),
          Arrays.copyOfRange(plain, firstEncryptedByte, firstTrailingClearByte)), "aligned 256 KiB read " + storage);

      try (IFile file = saf ? document(image) : new FileCustom(image.toFile())) {
        int[] positions = {firstTrailingClearByte - 31, firstEncryptedByte - 13, firstEncryptedByte + ISO_SECTOR + 2};
        byte[] output = new byte[91];
        for (int position : positions) {
          Arrays.fill(output, (byte) 0x7F);
          check(file.read(output, 7, 73, position) == 73
                  && Arrays.equals(Arrays.copyOfRange(output, 7, 80), Arrays.copyOfRange(plain, position, position + 73))
                  && output[6] == 0x7F && output[80] == 0x7F,
              "unaligned read into destination offset " + storage + " at " + position);
        }
      }
    }
  }

  static void safLookupListsEachDirectoryOnce(Path base) throws Exception {
    Path root = directory(base, "saf-path-lookup");
    Path child = directory(root, "Games");
    Files.write(child.resolve("Game.bin"), new byte[]{42});
    String path = "/games/game.bin";
    int listCalls = DocumentFile.listFilesCalls;
    try (Context ctx = context(new MemorySocket(path), "content:" + root)) {
      Set<IFile> files = new ProbeCommand(ctx, path).resolve();
      ctx.setFile(files);
      check(files.size() == 1 && "Game.bin".equals(files.iterator().next().getName()),
          "SAF lookup returns the original display name after a case-insensitive match");
      check(DocumentFile.listFilesCalls - listCalls == 2,
          "SAF lookup lists each directory once during case-insensitive path resolution");
    }
  }

  public static void main(String[] args) throws Exception {
    Path base=Files.createTempDirectory(Paths.get(args[0]),"files-");
    Path first=directory(base,"first"),second=directory(base,"first-backup");
    Files.write(first.resolve("same.iso"),new byte[]{1});Files.write(second.resolve("same.iso"),new byte[]{2,2});
    Files.write(first.resolve("ação.iso"),new byte[]{3});Files.write(second.resolve("游戏.iso"),new byte[]{4});
    char[] longName=new char[180];Arrays.fill(longName,'游');
    IFile oversized=new FileCustom(first.resolve("same.iso").toFile()) {
      public String getName() { return new String(longName); }
    };
    IFile normal=new FileCustom(first.resolve("same.iso").toFile());
    IFile syntheticDir=new FileCustom(first.toFile()) {
      public IFile[] listFiles() { return new IFile[]{oversized,normal}; }
    };
    MemorySocket namesSocket=new MemorySocket("");
    try(Context ctx=context(namesSocket)) {
      ctx.setDirectories(Collections.singleton(syntheticDir));
      Map<String,Long> entries=listing(ctx,namesSocket);
      check(entries.size()==1&&entries.containsKey("same.iso"),"unrepresentable UTF-8 names are skipped without truncating aliases");
      fails(IOException.class,()->oversized.read(new byte[1],0),"skipped directory child is closed");
      fails(IOException.class,()->normal.read(new byte[1],0),"listed directory child is closed");
    }
    for(int i=0;i<200;i++) {
      try(Context ctx=context(new MemorySocket("/same.iso"),first.toString(),second.toString())) {
        Set<IFile> files=new ProbeCommand(ctx,"/same.iso").resolve();ctx.setFile(files);
        if(files.iterator().next().length()!=1)throw new AssertionError("root priority");
      }
    }
    check(true,"first root wins 200 repeated lookups");
    MemorySocket socket=new MemorySocket("/");
    try(Context ctx=context(socket,first.toString(),second.toString())) {
      ctx.setDirectories(new ProbeCommand(ctx,"/").resolve());Map<String,Long> entries=listing(ctx,socket);
      check(entries.size()==3&&entries.get("same.iso")==1&&entries.containsKey("ação.iso")&&entries.containsKey("游戏.iso"),
          "merged listing preserves UTF-8 names and first-root metadata");
    }
    FileCustom a=new FileCustom(first.resolve("same.iso").toFile());
    FileCustom b=new FileCustom(second.resolve("same.iso").toFile());
    try(Context ctx=context(new MemorySocket(""))) {
      ctx.setFile(Collections.<IFile>singleton(a));ctx.setFile(Collections.<IFile>singleton(a));
      check(a.read(new byte[1],0)==1,"retained file remains readable");
      ctx.setFile(Collections.<IFile>singleton(b));
      fails(IOException.class,()->a.read(new byte[1],0),"replaced file is closed");
    }
    fails(IOException.class,()->b.read(new byte[1],0),"context closes current file");
    try(Context ctx=context(new MemorySocket("/../second/same.iso"),first.toString())) {
      fails(com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException.class,
          ()->new ProbeCommand(ctx,"/../second/same.iso").resolve(),"parent traversal rejected");
    }
    Path link=first.resolve("outside");
    try {
      if(!Files.exists(link))Files.createSymbolicLink(link,second.toAbsolutePath());
      try(Context ctx=context(new MemorySocket("/outside/same.iso"),first.toString())) {
        Set<IFile> files=new ProbeCommand(ctx,"/outside/same.iso").resolve();ctx.setFile(files);
        check(files.isEmpty(),"external symlink rejected");
      }
    } catch(FileSystemException | UnsupportedOperationException e) {
      System.out.println("SKIP symlinks: host does not permit creating them (Linux CI exercises this)");
    }
    Path multipart=directory(base,"multipart");
    Files.write(multipart.resolve("disc.iso.0"),new byte[]{1,2,3,4});
    Files.write(multipart.resolve("disc.iso.1"),new byte[]{5,6});
    for(boolean saf:new boolean[]{false,true}) {
      IFile root=saf?document(multipart):new FileCustom(multipart.toFile());
      IFile[] children=root.listFiles();IFile multi=null;
      for(IFile child:children) {
        if(child.getName().endsWith(".0"))multi=child;
        if(!saf)check(field(child,"randomAccessFile")==null,"filesystem listing does not open content handles");
      }
      check(android.os.ParcelFileDescriptor.openCount==0,"SAF listing does not open content handles");
      check(multi!=null&&multi.length()==6,"lazy multipart metadata retains aggregate size (SAF="+saf+")");
      check(Arrays.equals(critical(multi,4,2),new byte[]{3,4,5,6}),"critical multipart boundary (SAF="+saf+")");
      Context.closeFiles(Arrays.asList(children));
      IFile[] again=root.listFiles();check(again[0]!=children[0],"repeated listing returns independently owned wrappers");
      Context.closeFiles(Arrays.asList(again));root.close();
      check(android.os.ParcelFileDescriptor.openCount==0,"multipart descriptors released");
    }
    Path game=directory(base,"game");byte[] payload={20,21,22,23};Files.write(game.resolve("data.bin"),payload);
    for(int sdk:new int[]{14,21}) {
      android.os.Build.VERSION.SDK_INT=sdk;
      for(boolean saf:new boolean[]{false,true}) {
        if(saf&&sdk<21)continue;
        IFile root=saf?document(game):new FileCustom(game.toFile());
        VirtualIsoFile iso=new VirtualIsoFile(root,new android.content.Context());root.close();
        List<?> entries=(List<?>)field(iso,"allFiles");long offset=(Long)field(entries.get(0),"startOffset");
        check(Arrays.equals(critical(iso,4,offset),payload),"virtual ISO payload SDK="+sdk+", SAF="+saf);
        check(android.os.ParcelFileDescriptor.openCount==0,"virtual ISO closes payload handles");
      }
    }
    encryptedIsoReads(base, false);
    encryptedIsoReads(base, true);
    check(android.os.ParcelFileDescriptor.openCount==0,"all provider descriptors released");
    safLookupListsEachDirectoryOnce(base);
    virtualDirectoryMounts(base);
    virtualMultipartShortReads(base);
    virtualIsoWithoutSafSize(base);
    longVirtualNames(base);
    virtualIsoReadHandles(base);
  }
}
