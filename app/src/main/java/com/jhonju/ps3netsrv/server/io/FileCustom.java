package com.jhonju.ps3netsrv.server.io;

import android.content.Context;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;
import static com.jhonju.ps3netsrv.server.utils.BinaryUtils.DKEY_EXT;
import static com.jhonju.ps3netsrv.server.utils.BinaryUtils.DOT_STR;
import static com.jhonju.ps3netsrv.server.utils.BinaryUtils.ISO_EXTENSION;
import static com.jhonju.ps3netsrv.server.utils.BinaryUtils.MAX_ISO_PARTS;
import static com.jhonju.ps3netsrv.server.utils.BinaryUtils.MULTIPART_ISO_SUFFIX;
import static com.jhonju.ps3netsrv.server.utils.BinaryUtils.PS3ISO_FOLDER_NAME;
import static com.jhonju.ps3netsrv.server.utils.BinaryUtils.READ_ONLY_MODE;
import static com.jhonju.ps3netsrv.server.utils.BinaryUtils.REDKEY_FOLDER_NAME;
import static com.jhonju.ps3netsrv.server.utils.BinaryUtils.SECTOR_SIZE;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.enums.EEncryptionType;
import com.jhonju.ps3netsrv.server.utils.BinaryUtils;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.crypto.spec.SecretKeySpec;

public class FileCustom implements IFile {

  private final File file;
  private final File treeRoot;
  private final boolean openContent;
  private final Context androidContext;
  private FileCustom openedFile;
  private boolean closed;
  private final SecretKeySpec decryptionKey;
  private final EEncryptionType encryptionType;
  private final RandomAccessFile randomAccessFile;

  private final PS3RegionInfo[] regionInfos;
  private final byte[] iv = new byte[16];

  // Multipart ISO fields
  private final boolean isMultipart;
  private final RandomAccessFile[] parts;
  private final int partCount;
  private final long partSize;
  private final long totalSize;

  public File getRealFile() {
    return file;
  }

  public FileCustom(File file) throws IOException {
    this(file, null);
  }

  public FileCustom(File file, Context androidContext) throws IOException {
    this(file, true, null, androidContext);
  }

  public static FileCustom openMetadata(File file) throws IOException {
    return openMetadata(file, null);
  }

  public static FileCustom openMetadata(File file, Context androidContext) throws IOException {
    return new FileCustom(file, false, null, androidContext);
  }

  /** An independent wrapper whose descendants stay inside this directory. */
  public FileCustom scopedToTree() throws IOException {
    File root = file.getCanonicalFile();
    return new FileCustom(root, false, root, androidContext);
  }

  // Directory entries expose metadata without keeping every file descriptor open.
  private FileCustom(File file, boolean openContent, File treeRoot, Context androidContext) throws IOException {
    this.file = file;
    this.treeRoot = treeRoot;
    this.openContent = openContent;
    this.androidContext = androidContext;
    if (openContent && !isTreePath(file)) {
      throw new IOException(getAppContext().getString(R.string.error_file_outside_mount));
    }
    byte[] encryptionKey = null;
    EEncryptionType detectedEncryptionType = EEncryptionType.NONE;
    RandomAccessFile randomAccessFile = null;
    PS3RegionInfo[] regionInfos = null;
    byte[] sec0sec1 = null;

    // Multipart ISO detection
    boolean multipart = false;
    RandomAccessFile[] multiParts = null;
    int multiPartCount = 0;
    long multiPartSize = 0;
    long multiTotalSize = 0;

    try {
      // java.io supplies all metadata needed here on every supported API level.
      if (openContent && file.isFile()) {
        long fileSize = file.length();
        randomAccessFile = new RandomAccessFile(file, READ_ONLY_MODE);

        // Check for multipart ISO (.iso.0)
        String fileName = file.getName();
        if (fileName.toLowerCase(Locale.US).endsWith(MULTIPART_ISO_SUFFIX)) {
          multipart = true;
          multiParts = new RandomAccessFile[MAX_ISO_PARTS];
          multiParts[0] = randomAccessFile;
          multiPartSize = fileSize; // All parts except the last must be this size
          multiPartCount = 1;
          multiTotalSize = fileSize;

          String basePath = file.getAbsolutePath();
          String baseIsoPath = basePath.substring(0, basePath.length() - 1); // Remove trailing "0"

          for (int i = 1; i < MAX_ISO_PARTS; i++) {
            File partFile = new File(baseIsoPath + i);
            if (!isTreePath(partFile) || !partFile.isFile())
              break;
            multiParts[i] = new RandomAccessFile(partFile, READ_ONLY_MODE);
            multiTotalSize += partFile.length();
            multiPartCount++;
          }
          // Multipart ISOs skip encryption
        } else {
          boolean isInPS3ISOFolder = file.getParentFile() != null
              && file.getParentFile().getName().equalsIgnoreCase(PS3ISO_FOLDER_NAME);

          // For PS3ISO files, read sec0sec1 early to check for watermarks and region info
          int sec0Sec1Length = SECTOR_SIZE * 2;
          if (isInPS3ISOFolder && fileSize >= sec0Sec1Length) {
            sec0sec1 = new byte[sec0Sec1Length];
            randomAccessFile.seek(0);
            randomAccessFile.readFully(sec0sec1);
          }

          // First try to get Redump key from external .dkey file
          encryptionKey = getRedumpKey(file.getParentFile(), file.getAbsolutePath(), file.getName());
          if (encryptionKey != null) {
            detectedEncryptionType = EEncryptionType.REDUMP;
          } else if (BinaryUtils.has3K3YEncryptedWatermark(sec0sec1)) {
            // If no Redump key, check for 3k3y watermark and extract key if found
            encryptionKey = BinaryUtils.convertD1ToKey(sec0sec1);
            if (encryptionKey != null) {
              detectedEncryptionType = EEncryptionType._3K3Y;
            }
          }

          // Parse region info from sec0sec1 if we have encryption
          if (encryptionKey != null) {
            regionInfos = BinaryUtils.getRegionInfos(sec0sec1);
          }
        }
      }

      this.randomAccessFile = randomAccessFile;
      this.isMultipart = multipart;
      this.parts = multiParts;
      this.partCount = multiPartCount;
      this.partSize = multiPartSize;
      this.totalSize = multipart ? multiTotalSize : 0;

      if (encryptionKey != null) {
        this.decryptionKey = new SecretKeySpec(encryptionKey, "AES");
        this.encryptionType = detectedEncryptionType;
      } else {
        this.decryptionKey = null;
        this.encryptionType = EEncryptionType.NONE;
      }
      this.regionInfos = regionInfos != null ? regionInfos : new PS3RegionInfo[0];
    } catch (IOException | RuntimeException | Error e) {
      if (multiParts != null) {
        for (RandomAccessFile part : multiParts) {
          closeHandle(part);
        }
      } else {
        closeHandle(randomAccessFile);
      }
      throw e;
    } finally {
      if (encryptionKey != null) Arrays.fill(encryptionKey, (byte) 0);
      if (sec0sec1 != null) Arrays.fill(sec0sec1, (byte) 0);
    }
  }

  private byte[] getRedumpKey(File parent, String path, String fileName) throws IOException {
    byte[] decryptionKey = null;
    if (parent != null && parent.getName().equalsIgnoreCase(PS3ISO_FOLDER_NAME)) {
      int pos = path.lastIndexOf(DOT_STR);
      if (pos >= 0 && path.substring(pos).equalsIgnoreCase(ISO_EXTENSION)) {
        File decryptionKeyFile = new File(path.substring(0, pos) + DKEY_EXT);
        if (!isTreePath(decryptionKeyFile) || !decryptionKeyFile.isFile()) {
          File redKeyFolder = new File(parent.getParentFile(), REDKEY_FOLDER_NAME);
          if (isTreePath(redKeyFolder) && redKeyFolder.isDirectory()) {
            decryptionKeyFile = new File(redKeyFolder, fileName.substring(0, fileName.lastIndexOf(DOT_STR)) + DKEY_EXT);
          }
        }
        if (isTreePath(decryptionKeyFile) && decryptionKeyFile.isFile()) {
          decryptionKey = getKeyFromDocumentFile(decryptionKeyFile);
        }
      }
    }
    return decryptionKey;
  }

  private byte[] getKeyFromDocumentFile(File file) throws IOException {
    try (FileInputStream fis = new FileInputStream(file)) {
      return EncryptionKeyHelper.parseKeyFromStream(fis, androidContext);
    }
  }

  private boolean isTreePath(File child) throws IOException {
    if (treeRoot == null) return true;
    String rootPath = treeRoot.getPath();
    String prefix = rootPath.endsWith(File.separator) ? rootPath : rootPath + File.separator;
    return (child.equals(treeRoot) || child.getPath().startsWith(prefix))
        && child.equals(child.getCanonicalFile());
  }

  @Override
  public boolean exists() {
    return this.file.exists();
  }

  @Override
  public boolean isFile() {
    return this.file.isFile();
  }

  @Override
  public boolean isDirectory() {
    return file.isDirectory();
  }

  @Override
  public boolean delete() {
    return file.delete();
  }

  @Override
  public boolean deleteEmptyDirectory() {
    return file.isDirectory() && file.delete();
  }

  @Override
  public long length() {
    if (!openContent && file.isFile()
        && file.getName().toLowerCase(Locale.US).endsWith(MULTIPART_ISO_SUFFIX)) {
      long size = file.length();
      String base = file.getAbsolutePath();
      base = base.substring(0, base.length() - 1);
      for (int i = 1; i < MAX_ISO_PARTS; i++) {
        File part = new File(base + i);
        try {
          if (!isTreePath(part) || !part.isFile()) break;
        } catch (IOException e) {
          FileLogger.logWarning(getAppContext().getString(R.string.error_inspect_iso_part), e);
          break;
        }
        size += part.length();
      }
      return size;
    }
    if (isMultipart) {
      return totalSize;
    }
    return file.length();
  }

  @Override
  public IFile[] listFiles() throws IOException {
    if (!isTreePath(file)) {
      throw new IOException(getAppContext().getString(R.string.error_directory_outside_mount));
    }
    File[] children = file.listFiles();
    if (children == null) return null;
    List<IFile> files = new ArrayList<>(children.length);
    for (File child : children) {
      // Exclude all symbolic links, including links back to an ancestor in the mounted tree.
      if (isTreePath(child)) files.add(new FileCustom(child, false, treeRoot, androidContext));
    }
    return files.toArray(new IFile[0]);
  }

  @Override
  public long storageLength() {
    return file.length();
  }

  @Override
  public long lastModified() {
    return file.lastModified();
  }

  @Override
  public String getName() {
    return file.getName();
  }

  @Override
  public String[] list() {
    return file.list();
  }

  @Override
  public IFile findFile(String fileName) throws IOException {
    if (treeRoot == null) {
      return new FileCustom(new File(file.getCanonicalPath() + "/" + fileName), androidContext);
    }
    IFile.requireChildName(fileName);
    File child = new File(file, fileName);
    return isTreePath(child) && child.exists() ? new FileCustom(child, false, treeRoot, androidContext) : null;
  }

  @Override
  public IFile openReadHandle() throws IOException {
    return new FileCustom(file, true, treeRoot, androidContext);
  }

  @Override
  public int read(byte[] buffer, int offset, int length, long position) throws IOException {
    if (closed) throw new IOException(getAppContext().getString(R.string.error_file_closed));
    if (!openContent) {
      if (openedFile == null) openedFile = new FileCustom(file, true, treeRoot, androidContext);
      return openedFile.read(buffer, offset, length, position);
    }
    if (randomAccessFile == null) {
      throw new IOException(getAppContext().getString(R.string.error_not_regular_file));
    }
    if (isMultipart) {
      return readMultipart(buffer, offset, length, position);
    }

    if (encryptionType == EEncryptionType.NONE) {
      return readRaw(buffer, offset, length, position);
    }
    return BinaryUtils.readEncryptedIso(this::readRaw, randomAccessFile.length(), decryptionKey,
        iv, regionInfos, buffer, offset, length, position);
  }

  private int readRaw(byte[] buffer, int offset, int length, long position) throws IOException {
    randomAccessFile.seek(position);
    return randomAccessFile.read(buffer, offset, length);
  }

  private int readMultipart(byte[] buffer, int offset, int length, long position) throws IOException {
    int partIndex = (int) (position / partSize);
    long posInPart = position % partSize;

    if (partIndex >= partCount) {
      return -1;
    }

    parts[partIndex].seek(posInPart);
    int bytesRead = parts[partIndex].read(buffer, offset, length);

    // Check if read spans into the next part
    if (bytesRead < length && (partIndex + 1) < partCount) {
      int remaining = length - bytesRead;
      int nextIndex = partIndex + 1;
      parts[nextIndex].seek(0);
      int bytesRead2 = parts[nextIndex].read(buffer, offset + bytesRead, remaining);
      if (bytesRead2 > 0) {
        bytesRead += bytesRead2;
      }
    }

    return bytesRead;
  }

  @Override
  public void close() throws IOException {
    if (closed) return;
    closed = true;
    IOException failure = null;
    if (openedFile != null) {
      try {
        openedFile.close();
      } catch (IOException e) {
        failure = e;
      }
    }
    if (isMultipart) {
      for (int i = 0; i < partCount; i++) {
        if (parts[i] != null) {
          try {
            parts[i].close();
          } catch (IOException e) {
            failure = e;
          }
        }
      }
    } else if (randomAccessFile != null) {
      randomAccessFile.close();
    }
    if (failure != null) throw failure;
  }

  private static void closeHandle(RandomAccessFile handle) {
    if (handle != null) {
      try {
        handle.close();
      } catch (IOException e) {
        FileLogger.logWarning(getAppContext().getString(R.string.error_close_partial_file), e);
      }
    }
  }

  @Override
  public OutputStream openForWrite(String name) throws IOException {
    IFile.requireChildName(name);
    if (!file.isDirectory()) {
      throw new IOException(getAppContext().getString(R.string.error_write_destination_not_directory));
    }
    File parent = file.getCanonicalFile();
    File child = new File(parent, name);
    if (!child.getCanonicalFile().equals(child) || (child.exists() && !child.isFile())) {
      throw new IOException(getAppContext().getString(R.string.error_write_destination_not_regular_child));
    }
    return new FileOutputStream(child);
  }

  @Override
  public void write(byte[] buffer) throws IOException {
    try (FileOutputStream fos = new FileOutputStream(file)) {
      fos.write(buffer);
    }
  }

  @Override
  public boolean createDirectory(String name) {
    return new File(file, name).mkdir();
  }

  @Override
  public boolean createFile(String name) {
    try {
      return new File(file, name).createNewFile();
    } catch (IOException e) {
      return false;
    }
  }
}
