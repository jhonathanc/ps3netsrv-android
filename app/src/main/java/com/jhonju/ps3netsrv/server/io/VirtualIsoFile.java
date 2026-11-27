package com.jhonju.ps3netsrv.server.io;

import android.os.Build;

import androidx.annotation.RequiresApi;
import androidx.documentfile.provider.DocumentFile;

import com.jhonju.ps3netsrv.server.charset.StandardCharsets;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * VirtualIsoFile constructs and serves a virtual ISO 9660 filesystem image
 * on-the-fly from a normal directory structure. It acts as an IFile
 * implementation,
 * rendering transparent ISO sector streams upon read requests and fully
 * supporting
 * multipart or segmented content mapping.
 */
public class VirtualIsoFile implements IFile {

  private static final int SECTOR_SIZE = 2048;
  private static final int OPEN_FILE_CACHE_SIZE = 8;
  private static final int FIRST_PATH_TABLE_LBA = 20;
  private static final int FIRST_DIRECTORY_LBA = 32;
  private static final byte[] CURRENT_DIRECTORY = {0};
  private static final byte[] PARENT_DIRECTORY = {1};

  private static final int MAX_DIRECTORY_COUNT = 0xffff;
  private static final int MAX_DIRECTORY_RECORD_SIZE = 254;
  private static final int RECORD_HEADER_SIZE = 33;
  private static final int SYSTEM_USE_BYTES = 6;

  // Multi-extent support - max size per extent (~4GB, sector-aligned)
  private static final long MULTIEXTENT_PART_SIZE = 0xFFFFF800L;

  // ISO 9660 file flags
  private static final byte ISO_FILE = 0x00;
  private static final byte ISO_DIRECTORY = 0x02;

  private static final byte ISO_MULTIEXTENT = (byte) 0x80;

  // Multipart file pattern (.66600, .66601, etc.)
  private static final String MULTIPART_SUFFIX_PATTERN = ".66600";

  private final IFile rootFile;

  private final android.content.Context context;
  private final String volumeName;

  // PS3 Mode fields
  private final boolean ps3Mode;
  private final String titleId;

  private ByteBuffer fsBuf;
  private int fsBufSize;
  private long totalSize;

  private List<FileEntry> allFiles;

  private final List<IFile> sources = new ArrayList<>();
  private final Map<IFile, IFile> openFiles = new LinkedHashMap<>(OPEN_FILE_CACHE_SIZE, 0.75f, true);

  /**
   * Represents a mapped file within the virtual ISO filesystem.
   * Encapsulates physical file details, tracking multipart components where
   * applicable,
   * alongside logical block addressing (rlba) properties.
   */
  private static class FileEntry {
    String name;
    String sourceName;
    long size;
    long rlba;
    long startOffset;
    long endOffset;

    // Multipart support - list of file parts
    final List<IFile> fileParts = new ArrayList<>();
    boolean isMultipart;

    // Multi-extent support - number of extent parts for files > 4GB
    int extentParts = 1;
  }

  /**
   * Represents a directory list within the ISO 9660 hierarchy.
   * Tracks structural tree pointers such as parent nodes, hierarchy index,
   * LBA positions, and its internal lists of child file entries.
   */
  private static class DirList {
    String name;
    String sourceName;
    DirList parent;
    final List<FileEntry> files = new ArrayList<>();
  }

  private static class DirectoryLayout {
    final DirList source;
    final DirectoryLayout parent;
    final List<DirectoryRecord> records = new ArrayList<>();
    byte[] identifier;
    int number;
    int lba;
    int size;

    DirectoryLayout(DirList source, DirectoryLayout parent) {
      this.source = source;
      this.parent = parent == null ? this : parent;
    }
  }

  private static class DirectoryRecord {
    final FileEntry file;
    final DirectoryLayout directory;
    byte[] identifier;

    DirectoryRecord(FileEntry file, DirectoryLayout directory) {
      this.file = file;
      this.directory = directory;
    }

    String name(boolean joliet) {
      if (file != null) return joliet ? file.sourceName : file.name;
      return joliet ? directory.source.sourceName : directory.source.name;
    }

    int extents() {
      return file == null ? 1 : file.extentParts;
    }

    void setIdentifier(byte[] identifier) {
      this.identifier = identifier;
      if (directory != null) directory.identifier = identifier;
    }
  }

  private static final Comparator<String> NAME_ORDER =
      Comparator.nullsFirst(String.CASE_INSENSITIVE_ORDER);
  private static final Comparator<IFile> FILE_ORDER = Comparator.comparing(IFile::getName, NAME_ORDER);
  private static final Comparator<DirList> DIRECTORY_ORDER = Comparator.comparing(dir -> dir.name, NAME_ORDER);
  private static final Comparator<FileEntry> ENTRY_ORDER = Comparator.comparing(file -> file.name, NAME_ORDER);

  public VirtualIsoFile(IFile rootDir, android.content.Context context) throws IOException {
    this(rootDir, context, null);
  }

  /** Explicit protocol mode, or null to retain automatic PS3_GAME detection. */
  public VirtualIsoFile(IFile rootDir, android.content.Context context, Boolean requestedPs3Mode) throws IOException {
    if (rootDir == null) {
      throw new IOException("root dir should not be null");
    }
    this.context = context;
    this.rootFile = rootDir;
    IFile scanRoot = rootDir instanceof FileCustom ? ((FileCustom) rootDir).scopedToTree() : rootDir;

    // The original server uses the protocol prefix to select DVD or PS3 mode.
    String detectedTitleId = Boolean.FALSE.equals(requestedPs3Mode) ? null : ParamSfoParser.getTitleId(scanRoot);
    if (Boolean.TRUE.equals(requestedPs3Mode) && detectedTitleId == null) {
      throw new IOException("Missing PS3 title ID for virtual PS3 ISO");
    }
    this.ps3Mode = requestedPs3Mode != null ? requestedPs3Mode : detectedTitleId != null;
    this.titleId = detectedTitleId;

    if (ps3Mode) {
      this.volumeName = "PS3VOLUME";
    } else {
      String name = rootDir.getName();
      this.volumeName = name == null ? "DVDVIDEO" : name;
    }
    if (scanRoot != rootDir) sources.add(scanRoot);
    try {
      build(scanRoot);
    } catch (IOException | RuntimeException | Error e) {
      close();
      throw e;
    }
  }

  private void build(IFile scanRoot) throws IOException {
    allFiles = new ArrayList<>();
    DirList root = new DirList();
    List<DirList> allDirs = new ArrayList<>();
    allDirs.add(root);
    scanDirectory(scanRoot, root, allDirs);

    Map<DirList, List<DirList>> childrenMap = new HashMap<>();
    for (DirList dir : allDirs) {
      if (dir.parent != null) {
        childrenMap.computeIfAbsent(dir.parent, parent -> new ArrayList<>()).add(dir);
      }
    }
    long fileSectors = scanFilesDFS(root, 0, allFiles, childrenMap);
    List<DirectoryLayout> primary = layoutDirectories(root, childrenMap, false);
    List<DirectoryLayout> joliet = layoutDirectories(root, childrenMap, true);
    int primaryTableSize = pathTableSize(primary);
    int jolietTableSize = pathTableSize(joliet);
    int primaryTableSectors = (int) sectors(primaryTableSize);
    int jolietTableSectors = (int) sectors(jolietTableSize);
    int jolietTableLba = FIRST_PATH_TABLE_LBA + 2 * primaryTableSectors;
    int primaryDirectoryLba = Math.max(FIRST_DIRECTORY_LBA, jolietTableLba + 2 * jolietTableSectors);
    int jolietDirectoryLba = placeDirectories(primary, primaryDirectoryLba);
    int filesStartLba = placeDirectories(joliet, jolietDirectoryLba);
    long usedSectors = filesStartLba + fileSectors;
    long finalVolumeSize = ((usedSectors + 31) & ~31L) + 32;
    if (finalVolumeSize > 0xffffffffL) throw new IOException("Virtual ISO exceeds the supported volume size");

    fsBufSize = filesStartLba * SECTOR_SIZE;
    fsBuf = ByteBuffer.allocate(fsBufSize).order(ByteOrder.LITTLE_ENDIAN);
    totalSize = finalVolumeSize * SECTOR_SIZE;
    if (ps3Mode) writePS3Sectors(fsBuf, (int) finalVolumeSize);

    writePathTable(primary, FIRST_PATH_TABLE_LBA, ByteOrder.LITTLE_ENDIAN);
    writePathTable(primary, FIRST_PATH_TABLE_LBA + primaryTableSectors, ByteOrder.BIG_ENDIAN);
    writePathTable(joliet, jolietTableLba, ByteOrder.LITTLE_ENDIAN);
    writePathTable(joliet, jolietTableLba + jolietTableSectors, ByteOrder.BIG_ENDIAN);

    byte[] date = directoryDate();
    writeDirectories(primary, filesStartLba, date);
    writeDirectories(joliet, filesStartLba, date);
    VirtualIsoDescriptors.write(fsBuf, volumeName, (int) finalVolumeSize,
        rootRecord(primary.get(0), date), rootRecord(joliet.get(0), date),
        primaryTableSize, FIRST_PATH_TABLE_LBA, primaryTableSectors,
        jolietTableSize, jolietTableLba, jolietTableSectors);

    for (FileEntry file : allFiles) {
      file.startOffset = (filesStartLba + file.rlba) * SECTOR_SIZE;
      file.endOffset = file.startOffset + file.size;
    }
  }

  /**
   * Write PS3-specific sectors 0 and 1.
   * Sector 0: DiscRangesSector - unencrypted sector ranges
   * Sector 1: DiscInfoSector - "PlayStation3" + product ID
   */
  private void writePS3Sectors(ByteBuffer bb, int volumeSizeSectors) {
    // Sector 0: DiscRangesSector
    bb.position(0);
    bb.order(ByteOrder.BIG_ENDIAN);
    bb.putInt(1); // numRanges
    bb.putInt(0); // zero
    // Range 0: entire disc is unencrypted
    bb.putInt(0); // startSector
    bb.putInt(volumeSizeSectors - 1); // endSector

    // Sector 1: DiscInfoSector
    bb.position(SECTOR_SIZE);
    // Console ID: "PlayStation3\0\0\0\0"
    byte[] consoleId = "PlayStation3".getBytes(StandardCharsets.US_ASCII);
    bb.put(consoleId);
    for (int i = consoleId.length; i < 0x10; i++) {
      bb.put((byte) 0);
    }

    // Product ID: "XXXX-XXXXX " format (32 bytes, space-padded)
    byte[] productId = new byte[0x20];
    Arrays.fill(productId, (byte) ' ');
    if (titleId != null && titleId.length() >= 9) {
      // Format: "BCES-00104" -> "BCES-00104 "
      byte[] tid = titleId.getBytes(StandardCharsets.US_ASCII);
      // Copy first 4 chars
      System.arraycopy(tid, 0, productId, 0, Math.min(4, tid.length));
      productId[4] = '-';
      // Copy remaining chars (typically 5)
      if (tid.length > 4) {
        System.arraycopy(tid, 4, productId, 5, Math.min(tid.length - 4, 5));
      }
    }
    bb.put(productId);

    // Zeros (0x10 bytes)
    for (int i = 0; i < 0x10; i++) {
      bb.put((byte) 0);
    }

    // Info (0x1B0 bytes) - random data
    byte[] info = new byte[0x1B0];
    new SecureRandom().nextBytes(info);
    bb.put(info);

    // Hash (0x10 bytes) - random data (we don't compute real hash)
    byte[] hash = new byte[0x10];
    new SecureRandom().nextBytes(hash);
    bb.put(hash);

    bb.order(ByteOrder.LITTLE_ENDIAN);
  }

  /*
   * Abstracted scanDirectory to use IFile with DocumentFile optimization
   */
  private void scanDirectory(IFile dir, DirList dirEntry, List<DirList> allDirs) throws IOException {
    // Optimization for DocumentFileCustom to avoid slow listFiles()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && dir instanceof DocumentFileCustom) {
      scanDirectoryOptimized((DocumentFileCustom) dir, dirEntry, allDirs);
      return;
    }

    IFile[] files = dir.listFiles();
    if (files == null) {
      throw new IOException("Could not list the mounted directory");
    }

    scanEntries(Arrays.asList(files), dirEntry, allDirs);
  }

  private void scanEntries(List<IFile> files, DirList dirEntry, List<DirList> allDirs) throws IOException {
    sources.addAll(files);
    files.sort(FILE_ORDER);
    Map<String, IFile> siblings = new HashMap<>();
    for (IFile file : files) {
      String name = file.getName();
      if (name != null && siblings.put(name, file) != null) {
        throw new IOException("Multiple entries named " + name + " in the mounted directory");
      }
    }
    for (IFile file : files) {
      processFile(file, file.getName(), dirEntry, allDirs, siblings);
    }
  }

  private void processFile(IFile f, String name, DirList dirEntry, List<DirList> allDirs,
      Map<String, IFile> siblings) throws IOException {
    if (name == null)
      return;

    if (f.isDirectory()) {
      DirList child = new DirList();
      child.name = primaryName(name);
      child.sourceName = name;
      child.parent = dirEntry;
      allDirs.add(child);
      scanDirectory(f, child, allDirs);
    } else if (f.isFile()) {
      // Check for multipart files (.66600, .66601, etc.)
      if (isMultipartFile(name)) {
        // Skip non-first parts (.66601, .66602, etc.)
        if (!name.endsWith(MULTIPART_SUFFIX_PATTERN)) {
          return;
        }

        // This is the first part (.66600), process the whole set
        String baseName = name.substring(0, name.length() - 6); // Remove ".66600"
        FileEntry fe = createMultipartFileEntry(siblings, baseName, f);
        dirEntry.files.add(fe);
      } else {
        // Regular single file
        FileEntry fe = new FileEntry();
        fe.name = primaryName(name);
        fe.sourceName = name;
        fe.size = f.length();
        fe.fileParts.add(f);
        fe.isMultipart = false;
        dirEntry.files.add(fe);
      }
    }
  }

  // Visited set prevents infinite loops
  private final Set<String> visitedDocIds = new HashSet<>();

  @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
  private void scanDirectoryOptimized(DocumentFileCustom dir, DirList dirEntry, List<DirList> allDirs)
      throws IOException {
    android.net.Uri currentUri = dir.documentFile.getUri();
    String dirDocId = android.provider.DocumentsContract.getDocumentId(currentUri);

    if (!visitedDocIds.add(dirDocId)) throw new IOException("Cycle in the mounted document tree");

    android.content.ContentResolver resolver = context.getContentResolver();
    List<IFile> filesList = new ArrayList<>();

    String[] projection = new String[] {
        android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE,
        android.provider.DocumentsContract.Document.COLUMN_SIZE
    };

    try {
      // Keep the TreeDocumentFile handles so nested folders and split files retain their parent.
      Map<String, DocumentFile> documents = new HashMap<>();
      for (DocumentFile child : dir.documentFile.listFiles()) {
        documents.put(android.provider.DocumentsContract.getDocumentId(child.getUri()), child);
      }
      try (android.database.Cursor cursor = dir.queryChildren(projection)) {
        DocumentFileCustom.requireCompleteChildren(cursor);
        while (cursor.moveToNext()) {
          DocumentFile child = documents.remove(cursor.getString(0));
          String name = cursor.getString(1);
          if (child == null || name == null) {
            throw new IOException("Could not match document metadata in the mounted directory");
          }
          boolean directory = android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2));
          filesList.add(new DocumentFileCustom(child, resolver, context, name, cursor.getLong(3), directory));
        }
        if (!documents.isEmpty()) throw new IOException("Mounted directory changed during listing");
      }

      scanEntries(filesList, dirEntry, allDirs);
    } catch (RuntimeException e) {
      throw new IOException("Could not read mounted directory", e);
    } finally {
      visitedDocIds.remove(dirDocId);
    }
  }

  /**
   * Check if a filename matches the multipart pattern (.666XX)
   */
  private boolean isMultipartFile(String name) {
    if (name == null || name.length() < 7) {
      return false;
    }
    // Check for .666XX pattern (XX = 00-99)
    int dotPos = name.length() - 6;
    if (name.charAt(dotPos) != '.' ||
        name.charAt(dotPos + 1) != '6' ||
        name.charAt(dotPos + 2) != '6' ||
        name.charAt(dotPos + 3) != '6') {
      return false;
    }
    char d1 = name.charAt(dotPos + 4);
    char d2 = name.charAt(dotPos + 5);
    return Character.isDigit(d1) && Character.isDigit(d2);
  }

  /**
   * Create a FileEntry for multipart files, merging all parts (.66600, .66601,
   * etc.)
   */
  private FileEntry createMultipartFileEntry(Map<String, IFile> siblings, String baseName, IFile firstPart)
      throws IOException {
    FileEntry fe = new FileEntry();
    fe.name = primaryName(baseName);
    fe.sourceName = baseName;
    fe.isMultipart = true;
    fe.size = 0;

    // Add first part
    fe.fileParts.add(firstPart);
    fe.size += firstPart.length();

    // Find and add subsequent parts
    for (int i = 1; i < 100; i++) {
      String partName = baseName + String.format(Locale.US, ".666%02d", i);
      IFile part = siblings.get(partName);
      if (part == null || !part.isFile()) {
        break;
      }
      fe.fileParts.add(part);
      fe.size += part.length();
    }

    return fe;
  }

  private static String primaryName(String name) {
    StringBuilder identifier = new StringBuilder(name.length());
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      if (c >= 0x20 && c <= 0x7e) {
        identifier.append(Character.toUpperCase(c));
      } else {
        identifier.append("_U").append(Integer.toHexString(c).toUpperCase(Locale.US)).append('_');
      }
    }
    return identifier.toString();
  }

  private static long scanFilesDFS(DirList dir, long currentSectorOffset, List<FileEntry> fileList,
      Map<DirList, List<DirList>> childrenMap) throws IOException {
    List<FileEntry> files = new ArrayList<>(dir.files);
    files.sort(ENTRY_ORDER);
    for (FileEntry file : files) {
      file.rlba = currentSectorOffset;
      currentSectorOffset += sectors(file.size);
      if (currentSectorOffset > 0xffffffffL) throw new IOException("Virtual ISO exceeds the supported volume size");
      fileList.add(file);
      if (file.size > MULTIEXTENT_PART_SIZE) {
        file.extentParts = (int) ((file.size - 1) / MULTIEXTENT_PART_SIZE + 1);
      }
    }

    List<DirList> children = childrenMap.get(dir);
    if (children != null) {
      children.sort(DIRECTORY_ORDER);
      for (DirList child : children) {
        currentSectorOffset = scanFilesDFS(child, currentSectorOffset, fileList, childrenMap);
      }
    }
    return currentSectorOffset;
  }

  private static List<DirectoryLayout> layoutDirectories(DirList root,
      Map<DirList, List<DirList>> childrenMap, boolean joliet) throws IOException {
    DirectoryLayout rootLayout = new DirectoryLayout(root, null);
    rootLayout.identifier = CURRENT_DIRECTORY;
    rootLayout.number = 1;
    List<DirectoryLayout> directories = new ArrayList<>();
    directories.add(rootLayout);

    for (int i = 0; i < directories.size(); i++) {
      DirectoryLayout dir = directories.get(i);
      for (FileEntry file : dir.source.files) dir.records.add(new DirectoryRecord(file, null));
      List<DirList> children = childrenMap.get(dir.source);
      if (children != null) {
        for (DirList child : children) {
          dir.records.add(new DirectoryRecord(null, new DirectoryLayout(child, dir)));
        }
      }

      assignIdentifiers(dir.records, joliet);
      for (DirectoryRecord record : dir.records) {
        if (record.directory != null) {
          if (directories.size() == MAX_DIRECTORY_COUNT) {
            throw new IOException("Too many directories for the ISO 9660 path table");
          }
          record.directory.number = directories.size() + 1;
          directories.add(record.directory);
        }
      }
    }
    return directories;
  }

  private static void assignIdentifiers(List<DirectoryRecord> records, boolean joliet) {
    records.sort(Comparator.comparing((DirectoryRecord record) -> record.name(joliet))
        .thenComparing(record -> record.name(true)));
    Set<String> used = new HashSet<>();
    if (joliet) {
      for (DirectoryRecord record : records) {
        String name = record.name(true);
        boolean directory = record.directory != null;
        if (VirtualIsoJolietNames.canPreserve(name, directory) && !used.contains(name)) {
          record.setIdentifier(VirtualIsoJolietNames.identifier(name, directory, used));
        }
      }
      for (DirectoryRecord record : records) {
        if (record.identifier == null) {
          record.setIdentifier(VirtualIsoJolietNames.identifier(record.name(true), record.directory != null, used));
        }
      }
      records.sort((left, right) -> compareIdentifiers(left.identifier, right.identifier));
    } else {
      // Reserve existing ASCII identifiers before assigning aliases to expanded or colliding names.
      for (DirectoryRecord record : records) {
        String identifier = record.name(false) + (record.file == null ? "" : ";1");
        if (recordLength(identifier.length(), SYSTEM_USE_BYTES) <= MAX_DIRECTORY_RECORD_SIZE
            && used.add(identifier)) {
          record.setIdentifier(identifier.getBytes(StandardCharsets.US_ASCII));
        }
      }
      int aliasNumber = 1;
      for (DirectoryRecord record : records) {
        if (record.identifier != null) continue;
        String name = record.name(false);
        String version = record.file == null ? "" : ";1";
        int nameLimit = MAX_DIRECTORY_RECORD_SIZE - RECORD_HEADER_SIZE - SYSTEM_USE_BYTES - version.length();
        String identifier;
        do {
          String suffix = "_" + aliasNumber++;
          int prefixLength = Math.min(name.length(), nameLimit - suffix.length());
          identifier = name.substring(0, prefixLength) + suffix + version;
        } while (!used.add(identifier));
        record.setIdentifier(identifier.getBytes(StandardCharsets.US_ASCII));
      }
      // Keep the primary tree's existing sort by basename for PS3 clients.
      records.sort((left, right) -> compareIdentifiers(left.identifier, left.file == null ? 0 : 2,
          right.identifier, right.file == null ? 0 : 2));
    }
  }

  private static int compareIdentifiers(byte[] left, byte[] right) {
    return compareIdentifiers(left, 0, right, 0);
  }

  private static int compareIdentifiers(byte[] left, int leftVersionLength, byte[] right, int rightVersionLength) {
    int leftLength = left.length - leftVersionLength;
    int rightLength = right.length - rightVersionLength;
    int length = Math.min(leftLength, rightLength);
    for (int i = 0; i < length; i++) {
      int difference = (left[i] & 0xff) - (right[i] & 0xff);
      if (difference != 0) return difference;
    }
    return leftLength - rightLength;
  }

  private static long sectors(long bytes) {
    return bytes / SECTOR_SIZE + ((bytes % SECTOR_SIZE == 0) ? 0 : 1);
  }

  private static int pathTableSize(List<DirectoryLayout> directories) {
    int size = 0;
    for (DirectoryLayout dir : directories) {
      int length = dir.identifier.length;
      size += 8 + length + (length & 1);
    }
    return size;
  }

  private void writePathTable(List<DirectoryLayout> directories, int lba, ByteOrder order) {
    ByteBuffer table = fsBuf.duplicate().order(order);
    table.position(lba * SECTOR_SIZE);
    for (DirectoryLayout dir : directories) {
      byte[] name = dir.identifier;
      table.put((byte) name.length).put((byte) 0);
      table.putInt(dir.lba).putShort((short) dir.parent.number);
      table.put(name);
      if ((name.length & 1) != 0) table.put((byte) 0);
    }
  }

  private static int placeDirectories(List<DirectoryLayout> directories, int lba) throws IOException {
    for (DirectoryLayout dir : directories) {
      long size = 2L * recordLength(1, SYSTEM_USE_BYTES);
      for (DirectoryRecord record : dir.records) {
        int length = recordLength(record.identifier.length, SYSTEM_USE_BYTES);
        int extents = record.extents();
        for (int i = 0; i < extents; i++) size = recordOffset(size, length) + length;
      }
      long count = sectors(size);
      if (lba + count > Integer.MAX_VALUE / SECTOR_SIZE) {
        throw new IOException("Virtual ISO metadata exceeds the supported buffer size");
      }
      dir.lba = lba;
      dir.size = (int) (count * SECTOR_SIZE);
      lba += (int) count;
    }
    return lba;
  }

  private void writeDirectories(List<DirectoryLayout> directories, int filesStartLba, byte[] date) {
    ByteBuffer buffer = fsBuf.duplicate();
    for (DirectoryLayout dir : directories) {
      buffer.position(dir.lba * SECTOR_SIZE);
      writeDirectoryRecord(buffer, dir, CURRENT_DIRECTORY, date, SYSTEM_USE_BYTES);
      writeDirectoryRecord(buffer, dir.parent, PARENT_DIRECTORY, date, SYSTEM_USE_BYTES);
      for (DirectoryRecord record : dir.records) {
        if (record.directory != null) {
          writeDirectoryRecord(buffer, record.directory, record.identifier, date, SYSTEM_USE_BYTES);
        } else {
          writeFileRecords(buffer, record, filesStartLba, date);
        }
      }
    }
  }

  private static void writeFileRecords(ByteBuffer buffer, DirectoryRecord record, int filesStartLba, byte[] date) {
    FileEntry file = record.file;
    long lba = filesStartLba + file.rlba;
    long remaining = file.size;
    for (int i = 0; i < file.extentParts; i++) {
      boolean last = i == file.extentParts - 1;
      long length = last ? remaining : MULTIEXTENT_PART_SIZE;
      writeRecord(buffer, (int) lba, (int) length, last ? ISO_FILE : ISO_MULTIEXTENT,
          record.identifier, date, SYSTEM_USE_BYTES);
      lba += sectors(length);
      remaining -= length;
    }
  }

  private static byte[] rootRecord(DirectoryLayout dir, byte[] date) {
    ByteBuffer buffer = ByteBuffer.allocate(recordLength(1, 0));
    writeDirectoryRecord(buffer, dir, CURRENT_DIRECTORY, date, 0);
    return buffer.array();
  }

  private static void writeDirectoryRecord(ByteBuffer buffer, DirectoryLayout dir, byte[] identifier,
      byte[] date, int systemUseBytes) {
    writeRecord(buffer, dir.lba, dir.size, ISO_DIRECTORY, identifier, date, systemUseBytes);
  }

  private static int recordLength(int nameLength, int systemUseBytes) {
    int size = RECORD_HEADER_SIZE + nameLength + systemUseBytes;
    return size + (size & 1);
  }

  private static long recordOffset(long position, int length) {
    long inSector = position % SECTOR_SIZE;
    return inSector + length > SECTOR_SIZE ? position + SECTOR_SIZE - inSector : position;
  }

  private static void writeRecord(ByteBuffer buffer, int lba, int size, byte flags, byte[] identifier,
      byte[] date, int systemUseBytes) {
    int length = recordLength(identifier.length, systemUseBytes);
    int position = (int) recordOffset(buffer.position(), length);
    buffer.position(position);
    buffer.put((byte) length).put((byte) 0);
    buffer.order(ByteOrder.LITTLE_ENDIAN).putInt(lba);
    buffer.order(ByteOrder.BIG_ENDIAN).putInt(lba);
    buffer.order(ByteOrder.LITTLE_ENDIAN).putInt(size);
    buffer.order(ByteOrder.BIG_ENDIAN).putInt(size);
    buffer.put(date).put(flags).putShort((short) 0);
    buffer.putShort((short) 0x0100).putShort((short) 1);
    buffer.put((byte) identifier.length).put(identifier);
    buffer.position(position + length);
  }

  private static byte[] directoryDate() {
    Calendar now = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
    return new byte[] {
        (byte) (now.get(Calendar.YEAR) - 1900),
        (byte) (now.get(Calendar.MONTH) + 1),
        (byte) now.get(Calendar.DAY_OF_MONTH),
        (byte) now.get(Calendar.HOUR_OF_DAY),
        (byte) now.get(Calendar.MINUTE),
        (byte) now.get(Calendar.SECOND),
        0
    };
  }

  /**
   * Binary search to find the file entry containing the given position.
   * Returns the index of the file entry, or -1 if not found in file data area.
   */
  private int findFileEntryIndex(long position) {
    if (allFiles == null || allFiles.isEmpty()) {
      return -1;
    }

    int low = 0;
    int high = allFiles.size() - 1;

    while (low <= high) {
      int mid = (low + high) >>> 1;
      FileEntry entry = allFiles.get(mid);
      long fileAreaEnd = entry.startOffset + ((entry.size + SECTOR_SIZE - 1) / SECTOR_SIZE) * SECTOR_SIZE;

      if (position < entry.startOffset) {
        high = mid - 1;
      } else if (position >= fileAreaEnd) {
        low = mid + 1;
      } else {
        // Position is within this file's allocated area
        return mid;
      }
    }

    return -1;
  }

  @Override
  public boolean exists() {
    return true;
  }

  @Override
  public boolean isFile() {
    return true;
  }

  @Override
  public boolean isDirectory() {
    return false;
  }

  @Override
  public boolean delete() {
    return false;
  }

  @Override
  public long length() {
    return totalSize;
  }

  @Override
  public IFile[] listFiles() {
    return null;
  }

  @Override
  public long lastModified() {
    return rootFile.lastModified();
  }

  @Override
  public String getName() {
    return rootFile.getName() + ".iso";
  }

  @Override
  public String[] list() {
    return null;
  }

  @Override
  public IFile findFile(String fileName) {
    return null;
  }

  @Override
  public synchronized int read(byte[] buffer, int offset, int length, long position) throws IOException {
    if (fsBuf == null) throw new IOException("Virtual ISO is closed");
    long remaining = length;
    int r = 0;
    int bufOffset = offset;

    if (position >= totalSize)
      return 0;

    // 1. Read from the metadata buffer.
    if (position < fsBufSize) {
      int toRead = (int) Math.min(fsBufSize - position, remaining);
      // Safety check
      if (position + toRead > fsBuf.capacity())
        toRead = fsBuf.capacity() - (int) position;

      fsBuf.position((int) position);
      fsBuf.get(buffer, bufOffset, toRead);

      remaining -= toRead;
      r += toRead;
      bufOffset += toRead;
      position += toRead;
    }

    if (remaining == 0 || position >= totalSize)
      return r;

    // 2. Read from files using binary search
    while (remaining > 0 && position < totalSize) {
      int fileIdx = findFileEntryIndex(position);
      if (fileIdx < 0) {
        // In padding area at end - return zeros
        int toRead = (int) Math.min(totalSize - position, remaining);
        Arrays.fill(buffer, bufOffset, bufOffset + toRead, (byte) 0);
        r += toRead;
        break;
      }

      FileEntry f = allFiles.get(fileIdx);
      long fileAreaEnd = f.startOffset + ((f.size + SECTOR_SIZE - 1) / SECTOR_SIZE) * SECTOR_SIZE;

      // In this file's allocated area
      if (position < f.endOffset) {
        // Real data - read from file parts
        long offsetInFile = position - f.startOffset;
        int toRead = (int) Math.min(f.endOffset - position, remaining);

        int readCount;
        if (f.isMultipart) {
          readCount = readFromMultipartFile(f, offsetInFile, buffer, bufOffset, toRead);
        } else {
          // Single file - read directly using zero-copy
          readCount = readHandle(f.fileParts.get(0)).read(buffer, bufOffset, toRead, offsetInFile);
        }

        if (readCount > 0) {
          r += readCount;
          remaining -= readCount;
          bufOffset += readCount;
          position += readCount;
        } else {
          // EOF or Read Error - break to avoid infinite loop
          break;
        }
      }

      // Padding (zeros after file content to sector boundary)
      if (remaining > 0 && position >= f.endOffset && position < fileAreaEnd) {
        int pad = (int) Math.min(fileAreaEnd - position, remaining);
        Arrays.fill(buffer, bufOffset, bufOffset + pad, (byte) 0);
        r += pad;
        remaining -= pad;
        bufOffset += pad;
        position += pad;
      }
    }

    return r;
  }

  /**
   * Read from a multipart file (.66600, .66601, etc.), handling boundaries.
   */
  private int readFromMultipartFile(FileEntry f, long offsetInFile, byte[] buffer, int bufOffset, int toRead)
      throws IOException {
    int totalRead = 0;
    long currentOffset = offsetInFile;
    int currentBufOffset = bufOffset;
    int remainingToRead = toRead;

    // Find first part containing the offset
    long partStartOffset = 0;
    for (int partIdx = 0; partIdx < f.fileParts.size() && remainingToRead > 0; partIdx++) {
      IFile part = f.fileParts.get(partIdx);
      long partSize = part.length();
      long partEndOffset = partStartOffset + partSize;

      if (currentOffset >= partStartOffset && currentOffset < partEndOffset) {
        // Read from this part
        long offsetInPart = currentOffset - partStartOffset;
        int bytesToReadFromPart = (int) Math.min(partEndOffset - currentOffset, remainingToRead);

        // Direct zero-copy read
        int readCount = readHandle(part).read(buffer, currentBufOffset, bytesToReadFromPart, offsetInPart);

        if (readCount > 0) {
          totalRead += readCount;
          currentOffset += readCount;
          currentBufOffset += readCount;
          remainingToRead -= readCount;
        } else {
          break; // Read error
        }
      }

      partStartOffset = partEndOffset;
    }

    return totalRead;
  }

  private IFile readHandle(IFile source) throws IOException {
    IFile opened = openFiles.get(source);
    if (opened != null) return opened;
    if (openFiles.size() == OPEN_FILE_CACHE_SIZE) {
      Iterator<IFile> handles = openFiles.values().iterator();
      IFile oldest = handles.next();
      handles.remove();
      closeFile(oldest);
    }
    opened = source.openReadHandle();
    if (opened != source) openFiles.put(source, opened);
    return opened;
  }

  @Override
  public synchronized void close() {
    for (IFile opened : openFiles.values()) closeFile(opened);
    openFiles.clear();
    for (IFile source : sources) closeFile(source);
    sources.clear();
    fsBuf = null;
    allFiles = null;
  }

  private static void closeFile(IFile file) {
    try {
      file.close();
    } catch (IOException e) {
      FileLogger.logWarning("Could not close virtual ISO source", e);
    }
  }

  @Override
  public void write(byte[] buffer) throws IOException {
    throw new IOException("ReadOnly");
  }

  @Override
  public boolean createDirectory(String name) {
    return false;
  }

  @Override
  public boolean createFile(String name) {
    return false;
  }
}
