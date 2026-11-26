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

  private static final int MAX_DIRECTORY_COUNT = 0xffff;
  private static final int MAX_DIRECTORY_RECORD_SIZE = 254;
  private static final int RECORD_HEADER_SIZE = 33;
  private static final int SYSTEM_USE_BYTES = 6;

  // Multi-extent support - max size per extent (~4GB, sector-aligned)
  private static final long MULTIEXTENT_PART_SIZE = 0xFFFFF800L;

  // ISO 9660 file flags
  private static final byte ISO_FILE = 0x00;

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

  private DirList rootList;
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
    long size;
    int rlba;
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
    DirList parent;
    int idx;
    int lba;
    int sizeBytes;
    byte[] content;
    final List<FileEntry> files = new ArrayList<>();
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
      this.volumeName = rootDir.getName() != null ? rootDir.getName().toUpperCase(Locale.US) : "DVDVIDEO";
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
    rootList = new DirList();
    rootList.name = "";
    rootList.parent = rootList;
    rootList.idx = 1;

    List<DirList> allDirs = new ArrayList<>();
    allDirs.add(rootList);

    scanDirectory(scanRoot, rootList, allDirs);

    // 1.5. Map parents to children for DFS/BFS traversals
    // This is needed for both DFS file layout (Phase 2) and BFS Path Table (Phase
    // 4)
    Map<DirList, List<DirList>> childrenMap = new HashMap<>();
    for (DirList dir : allDirs) {
      if (dir.parent != null && dir != rootList) {
        childrenMap.computeIfAbsent(dir.parent, parent -> new ArrayList<>()).add(dir);
      }
    }

    // 2. Calculate sizes and assign Relative LBAs for files
    // Use DFS Traversal to match C++ makeps3iso behavior (recursive walk)
    // This ensures physical file order matches the reference implementation.
    // NOTE: passing 'filesStartLba' not possible here as it is not calculated yet.
    // However, rlba must be aligned relative to filesStartLba.
    // We can assume filesStartLba will be aligned to 32 sectors (Phase 5).
    // So if we align rlba to 32 sectors, the absolute lba will also be aligned.
    int currentFileSectorOffset = 0;
    allFiles = new ArrayList<>();
    currentFileSectorOffset = scanFilesDFS(rootList, currentFileSectorOffset, allFiles, childrenMap);

    int filesSizeSectors = currentFileSectorOffset;

    // 4. Generate Path Tables

    // ISO 9660 requires Path Table to be sorted by:
    // 1. Parent Directory Number (Ascending)
    // 2. Directory Identifier (Ascending)
    // To achieve this, we must traverse the directory tree in Level Order (BFS),
    // and sort siblings by name.

    // childrenMap is already built in Phase 1.5

    // Now perform BFS to rebuild allDirs in correct order
    List<DirList> sortedDirs = new ArrayList<>();

    // Queue for BFS
    List<DirList> queue = new ArrayList<>();
    queue.add(rootList);

    // Initial root setup
    rootList.idx = 1;
    sortedDirs.add(rootList);

    // We use a simple pointer instead of actual Queue to avoid auto-boxing
    // overhead/complexity
    int queuePtr = 0;
    while (queuePtr < queue.size()) {
      DirList parent = queue.get(queuePtr++);

      List<DirList> children = childrenMap.get(parent);
      if (children != null) {
        // Sort siblings by name
        children.sort(DIRECTORY_ORDER);

        for (DirList child : children) {
          // Assign index based on position in the FINAL sorted list
          // (sortedDirs size + 1 because ISO indices are 1-based)
          child.idx = sortedDirs.size() + 1;
          sortedDirs.add(child);
          queue.add(child);
        }
      }
    }

    // Replace the original list with the sorted one
    allDirs.clear();
    allDirs.addAll(sortedDirs);

    byte[] pathTableL = generatePathTable(allDirs, false);
    //byte[] pathTableM = generatePathTable(allDirs, true);
    byte[] pathTableM;

    int pathTableSize = pathTableL.length;
    int pathTableSectors = (pathTableSize + SECTOR_SIZE - 1) / SECTOR_SIZE;

    // 5. Calculate Layout
    // PS3 ISO Layout (based on makeps3iso.c):
    // 0-15: System Area / Unused
    // 16: PVD
    // 17-19: Unused / Terminator (17)
    // 20: Path Table L
    // ..: Path Table M
    // >=32: Directories

    int lba = 20; // Force Path Table L at LBA 20
    int pathTableL_LBA = lba;
    lba += pathTableSectors;

    // Path Table M follows immediately
    int pathTableM_LBA = lba;
    lba += pathTableSectors;

    // Directories start after Path Tables, but at least at LBA 32
    if (lba < 32) {
      lba = 32;
    }

    for (DirList dir : allDirs) {
      dir.lba = lba;
      byte[] content = generateDirectoryContent(dir, allDirs, 0);
      dir.content = content;
      dir.sizeBytes = content.length;
      int sectors = (content.length + SECTOR_SIZE - 1) / SECTOR_SIZE;
      lba += sectors;
    }

    int filesStartLba = lba;

    // 7. Fixup Directory Records
    for (DirList dir : allDirs) {
      dir.content = generateDirectoryContent(dir, allDirs, filesStartLba);
    }

    int volumeSize = filesStartLba + filesSizeSectors;
    int padSectors = 0x20;
    if ((volumeSize & 0x1F) != 0) {
      padSectors += (0x20 - (volumeSize & 0x1F));
    }

    // Ensure total size is a multiple of 32
    int finalVolumeSize = volumeSize + padSectors;
    if ((finalVolumeSize & 0x1F) != 0) {
      finalVolumeSize = (finalVolumeSize + 0x1F) & ~0x1F;
    }

    // 7. Build fsBuf
    fsBufSize = filesStartLba * SECTOR_SIZE;
    fsBuf = ByteBuffer.allocate(fsBufSize);
    fsBuf.order(ByteOrder.LITTLE_ENDIAN);

    Arrays.fill(fsBuf.array(), (byte) 0);

    // Write PS3-specific sectors 0 and 1 if in PS3 mode
    if (ps3Mode) {
      writePS3Sectors(fsBuf, finalVolumeSize);
    }

    writePVD(fsBuf, pathTableSize, pathTableL_LBA, pathTableM_LBA, rootList, finalVolumeSize);

    // Terminator
    fsBuf.put(17 * SECTOR_SIZE, (byte) 255);
    fsBuf.put(17 * SECTOR_SIZE + 1, (byte) 'C');
    fsBuf.put(17 * SECTOR_SIZE + 2, (byte) 'D');
    fsBuf.put(17 * SECTOR_SIZE + 3, (byte) '0');
    fsBuf.put(17 * SECTOR_SIZE + 4, (byte) '0');
    fsBuf.put(17 * SECTOR_SIZE + 5, (byte) '1');
    fsBuf.put(17 * SECTOR_SIZE + 6, (byte) 1);

    pathTableL = generatePathTable(allDirs, false);
    pathTableM = generatePathTable(allDirs, true);

    fsBuf.position(pathTableL_LBA * SECTOR_SIZE);
    fsBuf.put(pathTableL);

    fsBuf.position(pathTableM_LBA * SECTOR_SIZE);
    fsBuf.put(pathTableM);

    for (DirList dir : allDirs) {
      fsBuf.position(dir.lba * SECTOR_SIZE);
      fsBuf.put(dir.content);
    }

    totalSize = (long) finalVolumeSize * SECTOR_SIZE;

    // Update file entry cached offsets
    long filesAreaStartOffset = (long) filesStartLba * SECTOR_SIZE;
    for (FileEntry f : allFiles) {
      f.startOffset = filesAreaStartOffset + ((long) f.rlba * SECTOR_SIZE);
      f.endOffset = f.startOffset + f.size;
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
      child.name = isoIdentifier(name, true);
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
        fe.name = isoIdentifier(name, false);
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
    fe.name = isoIdentifier(baseName, false);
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

  private static String isoIdentifier(String name, boolean directory) throws IOException {
    StringBuilder identifier = new StringBuilder(name.length());
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      if (c >= 0x20 && c <= 0x7e) {
        identifier.append(Character.toUpperCase(c));
      } else {
        identifier.append("_U").append(Integer.toHexString(c).toUpperCase(Locale.US)).append('_');
      }
    }
    int length = identifier.length() + (directory ? 0 : 2);
    if (recordLength(length, SYSTEM_USE_BYTES) > MAX_DIRECTORY_RECORD_SIZE) {
      throw new IOException("Name is too long for ISO 9660: " + name);
    }
    return identifier.toString();
  }

  private byte[] generatePathTable(List<DirList> dirs, boolean msb) throws IOException {
    if (dirs.size() > MAX_DIRECTORY_COUNT) {
      throw new IOException("Too many directories for the ISO 9660 path table");
    }
    int size = 0;
    for (DirList dir : dirs) {
      int length = dir == rootList ? 1 : dir.name.length();
      size += 8 + length + (length & 1);
    }
    ByteBuffer bb = ByteBuffer.allocate(size);
    bb.order(msb ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN);

    for (DirList d : dirs) {
      byte[] name = d == rootList ? new byte[]{0} : d.name.getBytes(StandardCharsets.US_ASCII);
      bb.put((byte) name.length);
      bb.put((byte) 0);
      bb.putInt(d.lba);
      bb.putShort((short) d.parent.idx);
      bb.put(name);
      if ((name.length & 1) != 0) bb.put((byte) 0);
    }
    return bb.array();
  }

  private byte[] generateDirectoryContent(DirList dir, List<DirList> allDirs, int filesStartLba) throws IOException {
    // ISO 9660: Strict Alphabetical Order (Files and Dirs mixed)
    // PS3 likely relies on this for binary search.
    // Previous "Files First" attempt violated this for EBOOT.BIN (E) vs DOWNLOADED
    // (D).

    List<Object> allEntries = new ArrayList<>(dir.files);
    for (DirList d : allDirs) {
      if (d.parent == dir && d != dir && d != rootList)
        allEntries.add(d);
    }

    allEntries.sort((o1, o2) -> {
      String n1 = (o1 instanceof FileEntry) ? ((FileEntry) o1).name : ((DirList) o1).name;
      String n2 = (o2 instanceof FileEntry) ? ((FileEntry) o2).name : ((DirList) o2).name;
      return n1.compareTo(n2);
    });

    long length = 2L * recordLength(1, SYSTEM_USE_BYTES);
    Set<String> identifiers = new HashSet<>();
    for (Object entry : allEntries) {
      boolean directory = entry instanceof DirList;
      String name = directory ? ((DirList) entry).name : ((FileEntry) entry).name + ";1";
      if (!identifiers.add(name)) throw new IOException("Duplicate ISO 9660 identifier: " + name);
      int size = recordLength(name.length(), SYSTEM_USE_BYTES);
      int records = directory ? 1 : ((FileEntry) entry).extentParts;
      for (int i = 0; i < records; i++) {
        int used = (int) (length % SECTOR_SIZE);
        if (used + size > SECTOR_SIZE) length += SECTOR_SIZE - used;
        length += size;
      }
    }
    length = ((length + SECTOR_SIZE - 1) / SECTOR_SIZE) * SECTOR_SIZE;
    if (length > Integer.MAX_VALUE) throw new IOException("ISO 9660 directory is too large");
    ByteBuffer bb = ByteBuffer.allocate((int) length).order(ByteOrder.LITTLE_ENDIAN);
    writeDirRecord(bb, dir, ".");
    writeDirRecord(bb, dir.parent, "..");

    for (Object o : allEntries) {
      if (o instanceof FileEntry) {
        FileEntry f = (FileEntry) o;
        writeFileRecord(bb, f, filesStartLba);
      } else {
        DirList sub = (DirList) o;
        writeDirRecord(bb, sub, sub.name);
      }
    }

    return bb.array();
  }

  /**
   * Recursive helper to populate allFiles in DFS order and assign LBAs.
   */
  private int scanFilesDFS(DirList dir, int currentSectorOffset, List<FileEntry> fileList,
      java.util.Map<DirList, List<DirList>> childrenMap) {
    // Process Files in THIS directory first (alphabetical order)
    List<FileEntry> sortedFiles = new ArrayList<>(dir.files);

    sortedFiles.sort(ENTRY_ORDER);

    for (FileEntry file : sortedFiles) {
      file.rlba = currentSectorOffset;
      int sectors = (int) ((file.size + SECTOR_SIZE - 1) / SECTOR_SIZE);

      currentSectorOffset += sectors;

      fileList.add(file);

      if (file.size > MULTIEXTENT_PART_SIZE) {
        file.extentParts = (int) ((file.size + MULTIEXTENT_PART_SIZE - 1) / MULTIEXTENT_PART_SIZE);
      }
    }

    // Then recurse into subdirectories (alphabetical order)
    List<DirList> children = childrenMap.get(dir);
    if (children != null) {
      List<DirList> sortedChildren = new ArrayList<>(children);
      sortedChildren.sort(DIRECTORY_ORDER);

      for (DirList child : sortedChildren) {
        currentSectorOffset = scanFilesDFS(child, currentSectorOffset, fileList, childrenMap);
      }
    }

    return currentSectorOffset;
  }

  private static int recordLength(int nameLength, int systemUseBytes) {
    int size = RECORD_HEADER_SIZE + nameLength + systemUseBytes;
    return size + (size & 1);
  }

  private void writeDirRecord(ByteBuffer bb, DirList target, String name) {
    writeDirRecord(bb, target, name, SYSTEM_USE_BYTES);
  }

  private void writeDirRecord(ByteBuffer bb, DirList target, String name, int systemUseBytes) {
    // ISO 9660: '.' and '..' are 1 byte (0x00 and 0x01).
    int nameLen = (name.equals(".") || name.equals("..")) ? 1 : name.length();

    int recordLen = recordLength(nameLen, systemUseBytes);

    int pos = bb.position();
    // Strict sector boundary check: if (current_offset + record_len > 2048)
    if ((pos % SECTOR_SIZE) + recordLen > SECTOR_SIZE) {
      int pad = (((pos / SECTOR_SIZE) + 1) * SECTOR_SIZE) - pos;
      for (int i = 0; i < pad; i++)
        bb.put((byte) 0);
    }

    bb.put((byte) recordLen);
    bb.put((byte) 0);

    int lba = target.lba;
    putBothEndianInt(bb, lba);

    int size = target.sizeBytes;
    putBothEndianInt(bb, size);

    putDate(bb);

    bb.put((byte) 2);
    bb.put((byte) 0);
    bb.put((byte) 0);

    putBothEndianShort(bb, (short) 1);

    bb.put((byte) nameLen);

    if (name.equals("."))
      bb.put((byte) 0);
    else if (name.equals(".."))
      bb.put((byte) 1);
    else
      bb.put(name.getBytes(StandardCharsets.US_ASCII));

    // Fill remaining bytes with 0 padding
    int bytesWritten = 33 + nameLen;
    while (bytesWritten < recordLen) {
      bb.put((byte) 0);
      bytesWritten++;
    }
  }

  private void writeFileRecord(ByteBuffer bb, FileEntry f, int filesStartLba) {
    // For multi-extent files (>4GB), we need to write multiple records
    if (f.extentParts > 1) {
      writeMultiExtentFileRecords(bb, f, filesStartLba);
      return;
    }

    // Standard single-extent file record
    String name = f.name;
    // PS3 compatibility: makeps3iso logic.
    int nameLen = name.length();
    int nameLenWithSuffix = nameLen + 2; // +2 for ";1"

    // makeps3iso compatibility: +6 bytes overhead
    int recordLen = recordLength(nameLenWithSuffix, SYSTEM_USE_BYTES);

    int pos = bb.position();
    // Strict sector boundary check
    if ((pos % SECTOR_SIZE) + recordLen > SECTOR_SIZE) {
      int pad = (((pos / SECTOR_SIZE) + 1) * SECTOR_SIZE) - pos;
      for (int i = 0; i < pad; i++)
        bb.put((byte) 0);
    }

    bb.put((byte) recordLen);
    bb.put((byte) 0);

    int lba = filesStartLba + f.rlba;

    putBothEndianInt(bb, lba);

    // Use int cast for size (works for files <= 4GB)
    putBothEndianInt(bb, (int) f.size);

    putDate(bb);

    bb.put(ISO_FILE);
    bb.put((byte) 0);
    bb.put((byte) 0);
    putBothEndianShort(bb, (short) 1);

    // Length of File Identifier includes suffix
    bb.put((byte) nameLenWithSuffix);
    bb.put(name.getBytes(StandardCharsets.US_ASCII));
    bb.put((byte) ';');
    bb.put((byte) '1');

    // Fill remaining bytes with 0 padding
    int bytesWritten = 33 + nameLenWithSuffix;
    while (bytesWritten < recordLen) {
      bb.put((byte) 0);
      bytesWritten++;
    }
  }

  /**
   * Write multiple directory records for a multi-extent file (>4GB).
   * Each extent is limited to MULTIEXTENT_PART_SIZE bytes.
   */
  private void writeMultiExtentFileRecords(ByteBuffer bb, FileEntry f, int filesStartLba) {
    String name = f.name;
    int nameLenWithSuffix = name.length() + 2;

    // makeps3iso logic (+6 byte overhead)
    int recordLen = recordLength(nameLenWithSuffix, SYSTEM_USE_BYTES);

    int lba = filesStartLba + f.rlba;
    long remainingSize = f.size;

    for (int part = 0; part < f.extentParts; part++) {
      long currentSize = Math.min(remainingSize, MULTIEXTENT_PART_SIZE);

      // Alignment check (same as single record)
      int pos = bb.position();
      // Strict sector boundary check
      if ((pos % SECTOR_SIZE) + recordLen > SECTOR_SIZE) {
        int pad = (((pos / SECTOR_SIZE) + 1) * SECTOR_SIZE) - pos;
        for (int i = 0; i < pad; i++)
          bb.put((byte) 0);
      }

      bb.put((byte) recordLen);
      bb.put((byte) 0);

      putBothEndianInt(bb, lba);
      putBothEndianInt(bb, (int) currentSize);
      putDate(bb);

      byte flags = ISO_FILE;
      if (part < f.extentParts - 1) {
        flags |= ISO_MULTIEXTENT;
      }

      bb.put(flags);
      bb.put((byte) 0);
      bb.put((byte) 0);
      putBothEndianShort(bb, (short) 1);

      bb.put((byte) nameLenWithSuffix);
      bb.put(name.getBytes(StandardCharsets.US_ASCII));
      bb.put((byte) ';');
      bb.put((byte) '1');

      // Fill remaining bytes with 0 padding
      int bytesWritten = 33 + nameLenWithSuffix;
      while (bytesWritten < recordLen) {
        bb.put((byte) 0);
        bytesWritten++;
      }

      lba += (int) ((currentSize + SECTOR_SIZE - 1) / SECTOR_SIZE);
      remainingSize -= currentSize;
    }
  }

  // Helpers
  private void putBothEndianInt(ByteBuffer bb, int val) {
    bb.order(ByteOrder.LITTLE_ENDIAN);
    bb.putInt(val);
    bb.order(ByteOrder.BIG_ENDIAN);
    bb.putInt(val);
    bb.order(ByteOrder.LITTLE_ENDIAN);
  }

  private void putBothEndianShort(ByteBuffer bb, short val) {
    bb.order(ByteOrder.LITTLE_ENDIAN);
    bb.putShort(val);
    bb.order(ByteOrder.BIG_ENDIAN);
    bb.putShort(val);
    bb.order(ByteOrder.LITTLE_ENDIAN);
  }

  private void putDate(ByteBuffer bb) {
    Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
    bb.put((byte) (c.get(Calendar.YEAR) - 1900));
    bb.put((byte) (c.get(Calendar.MONTH) + 1));
    bb.put((byte) c.get(Calendar.DAY_OF_MONTH));
    bb.put((byte) c.get(Calendar.HOUR_OF_DAY));
    bb.put((byte) c.get(Calendar.MINUTE));
    bb.put((byte) c.get(Calendar.SECOND));
    bb.put((byte) 0);
  }

  private void writePVD(ByteBuffer bb, int pathTableSize, int ptL, int ptM, DirList root, int volumeSizeSectors) {
    bb.position(32768);
    bb.put((byte) 1);
    bb.put("CD001".getBytes(StandardCharsets.US_ASCII));
    bb.put((byte) 1);
    bb.put((byte) 0);

    fill(bb, 32, ' ');

    byte[] volBytes = volumeName.getBytes(StandardCharsets.US_ASCII);
    bb.put(volBytes, 0, Math.min(volBytes.length, 32));
    fill(bb, 32 - Math.min(volBytes.length, 32), ' ');

    fill(bb, 8, 0);

    putBothEndianInt(bb, volumeSizeSectors);

    fill(bb, 32, 0);

    putBothEndianShort(bb, (short) 1);
    putBothEndianShort(bb, (short) 1);

    putBothEndianShort(bb, (short) SECTOR_SIZE);

    putBothEndianInt(bb, pathTableSize);

    bb.putInt(ptL);
    bb.putInt(0);
    bb.order(ByteOrder.BIG_ENDIAN);
    bb.putInt(ptM);
    bb.putInt(0);
    bb.order(ByteOrder.LITTLE_ENDIAN);

    // Unlike records within a directory, the root record in the descriptor has no system-use field.
    writeDirRecord(bb, root, ".", 0);
    fill(bb, 4 * 128 + 3 * 37, ' '); // Unspecified identifiers.
    for (int date = 0; date < 4; date++) {
      fill(bb, 16, '0'); // Unspecified timestamp.
      bb.put((byte) 0); // UTC offset.
    }
    bb.put((byte) 1); // File structure version.
  }

  private void fill(ByteBuffer bb, int count, int value) {
    for (int i = 0; i < count; i++)
      bb.put((byte) value);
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
