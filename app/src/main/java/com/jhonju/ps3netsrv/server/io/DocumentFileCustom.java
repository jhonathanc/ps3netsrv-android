package com.jhonju.ps3netsrv.server.io;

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

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;

import androidx.annotation.RequiresApi;
import androidx.documentfile.provider.DocumentFile;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.enums.EEncryptionType;
import com.jhonju.ps3netsrv.server.utils.BinaryUtils;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.crypto.spec.SecretKeySpec;

public class DocumentFileCustom implements IFile {

  public final DocumentFile documentFile;
  private SecretKeySpec decryptionKey;
  private EEncryptionType encryptionType;
  private final ContentResolver contentResolver;
  private ParcelFileDescriptor pfd;
  private FileInputStream fis;
  private FileChannel fileChannel;
  private PS3RegionInfo[] regionInfos;
  private final byte[] iv = new byte[16];

  private String cachedName;
  private final Long cachedSize;
  private Boolean cachedIsDir;
  private boolean isInitialized = false;
  private boolean closed;
  private String[] cachedList = null;

  // Multipart ISO fields
  private boolean isMultipart = false;
  private FileChannel[] partChannels;
  private ParcelFileDescriptor[] partPfds;
  private FileInputStream[] partStreams;
  private int partCount = 0;
  private long partSize = 0;
  private long totalSize = 0;

  private final android.content.Context androidContext;
  private final DocumentFileCustom mountedParent;
  private Map<String, DocumentFileCustom> mountedChildren;

  public DocumentFileCustom(DocumentFile documentFile, ContentResolver contentResolver, android.content.Context context)
      throws IOException {
    this(documentFile, contentResolver, context, null, null, null, null);
    init();
  }

  public DocumentFileCustom(DocumentFile documentFile, ContentResolver contentResolver, android.content.Context context,
      String name, long size, boolean isDir) {
    this(documentFile, contentResolver, context, name, size, isDir, false);
  }

  public DocumentFileCustom(DocumentFile documentFile, ContentResolver contentResolver, android.content.Context context,
      String name, long size,
      boolean isDir, boolean initNow) {
    this(documentFile, contentResolver, context, name, size, isDir, null);
    if (initNow) {
      try {
        init();
      } catch (IOException e) {
        FileLogger.logError(e);
      }
    }
  }

  private DocumentFileCustom(DocumentFile documentFile, ContentResolver contentResolver, android.content.Context context,
      String name, Long size, Boolean isDir, DocumentFileCustom mountedParent) {
    this.documentFile = documentFile;
    this.contentResolver = contentResolver;
    this.cachedName = name;
    this.cachedSize = size;
    this.cachedIsDir = isDir;
    this.androidContext = context;
    this.mountedParent = mountedParent;
  }

  private void init() throws IOException {
    if (closed) throw new IOException(androidContext.getString(R.string.error_file_closed));
    if (isInitialized)
      return;

    byte[] encryptionKey = null;
    EEncryptionType detectedEncryptionType = EEncryptionType.NONE;
    PS3RegionInfo[] regions = null;
    byte[] sec0sec1 = null;

    try {
      if (documentFile != null && isFile()) {
        this.pfd = contentResolver.openFileDescriptor(documentFile.getUri(), READ_ONLY_MODE);
        if (pfd == null) throw new IOException(androidContext.getString(R.string.error_no_file_descriptor));
        this.fis = new FileInputStream(pfd.getFileDescriptor());
        this.fileChannel = fis.getChannel();

        // Check for multipart ISO (.iso.0)
        String fileName = getName();
        if (fileName != null && fileName.toLowerCase(Locale.US).endsWith(MULTIPART_ISO_SUFFIX)) {
          initMultipart();
          // Multipart ISOs skip encryption
        } else {
          // Directory scans already supplied metadata for ordinary game assets.
          // Only ISO images need parent lookups and disc-encryption detection.
          boolean isIsoFile = fileName != null && fileName.toLowerCase(Locale.US).endsWith(ISO_EXTENSION);
          DocumentFileCustom parent = isIsoFile ? getParentDocument() : null;
          String parentName = parent == null ? null : parent.getName();
          boolean isInPS3ISOFolder = parentName != null && parentName.equalsIgnoreCase(PS3ISO_FOLDER_NAME);

          // For PS3ISO files, read sec0sec1 early to check for watermarks and region info
          int sec0Sec1Length = SECTOR_SIZE * 2;
          if (isInPS3ISOFolder && length() >= sec0Sec1Length) {
            sec0sec1 = new byte[sec0Sec1Length];
            fileChannel.position(0);
            ByteBuffer header = ByteBuffer.wrap(sec0sec1);
            while (header.hasRemaining()) {
              if (fileChannel.read(header) <= 0) {
                throw new IOException(androidContext.getString(R.string.error_ps3_iso_header_incomplete));
              }
            }
          }

          // First try to get Redump key from external .dkey file
          encryptionKey = isInPS3ISOFolder ? getRedumpKey(parent, fileName) : null;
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
            regions = BinaryUtils.getRegionInfos(sec0sec1);
          }
        }
      }

      if (encryptionKey != null) {
        this.decryptionKey = new SecretKeySpec(encryptionKey, "AES");
        this.encryptionType = detectedEncryptionType;
      } else {
        this.decryptionKey = null;
        this.encryptionType = EEncryptionType.NONE;
      }
      this.regionInfos = regions != null ? regions : new PS3RegionInfo[0];
      this.isInitialized = true;
    } catch (IOException | RuntimeException | Error e) {
      close();
      throw e;
    } finally {
      if (encryptionKey != null) Arrays.fill(encryptionKey, (byte) 0);
      if (sec0sec1 != null) Arrays.fill(sec0sec1, (byte) 0);
    }
  }

  private void initMultipart() {
    isMultipart = true;
    partChannels = new FileChannel[MAX_ISO_PARTS];
    partPfds = new ParcelFileDescriptor[MAX_ISO_PARTS];
    partStreams = new FileInputStream[MAX_ISO_PARTS];

    // Part 0 is the already-opened file
    partChannels[0] = fileChannel;
    partPfds[0] = pfd;
    partStreams[0] = fis;
    partSize = mountedStorageLength();
    partCount = 1;
    totalSize = partSize;

    // Find sibling parts (.iso.1, .iso.2, ...) in the parent directory
    DocumentFileCustom parent = getParentDocument();
    if (parent == null)
      return;

    String fileName = getName();
    // Base name without the trailing "0" -> e.g. "game.iso."
    String baseName = fileName.substring(0, fileName.length() - 1);

    for (int i = 1; i < MAX_ISO_PARTS; i++) {
      String partName = baseName + i;
      DocumentFileCustom partDoc = parent.findRelatedDocument(partName);
      if (partDoc == null || !partDoc.exists() || !partDoc.isFile())
        break;

      try {
        ParcelFileDescriptor partPfd = contentResolver.openFileDescriptor(partDoc.documentFile.getUri(), READ_ONLY_MODE);
        FileInputStream partFis = new FileInputStream(partPfd.getFileDescriptor());
        FileChannel partChannel = partFis.getChannel();

        partPfds[i] = partPfd;
        partStreams[i] = partFis;
        partChannels[i] = partChannel;
        totalSize += partDoc.mountedStorageLength();
        partCount++;
      } catch (IOException e) {
        FileLogger.logError(androidContext.getString(R.string.error_open_iso_part, partName), e);
        break;
      }
    }
  }

  private byte[] getRedumpKey(DocumentFileCustom parent, String fileName) throws IOException {
    byte[] decryptionKey = null;
    if (parent != null) {
      String parentName = parent.getName();
      if (parentName != null && parentName.equalsIgnoreCase(PS3ISO_FOLDER_NAME)) {
        int pos = fileName == null ? -1 : fileName.lastIndexOf(DOT_STR);
        if (pos >= 0 && fileName.substring(pos).equalsIgnoreCase(ISO_EXTENSION)) {
          DocumentFileCustom documentFileAux = parent.findRelatedDocument(fileName.substring(0, pos) + DKEY_EXT);
          if (documentFileAux == null || documentFileAux.isDirectory()) {
            documentFileAux = parent.getParentDocument();
            if (documentFileAux != null) {
              documentFileAux = documentFileAux.findRelatedDocument(REDKEY_FOLDER_NAME);
              if (documentFileAux != null && documentFileAux.isDirectory()) {
                documentFileAux = documentFileAux
                    .findRelatedDocument(fileName.substring(0, pos) + DKEY_EXT);
              }
            }
          }
          if (documentFileAux != null && documentFileAux.isFile()) {
            decryptionKey = getKeyFromDocumentFile(documentFileAux.documentFile);
          }
        }
      }
    }
    return decryptionKey;
  }

  private byte[] getKeyFromDocumentFile(DocumentFile file) throws IOException {
    try (InputStream is = contentResolver.openInputStream(file.getUri())) {
      if (is == null) throw new IOException(androidContext.getString(R.string.error_no_input_stream));
      return EncryptionKeyHelper.parseKeyFromStream(is, androidContext);
    }
  }

  @Override
  public boolean exists() {
    return documentFile != null && documentFile.exists();
  }

  @Override
  public boolean isFile() {
    if (cachedIsDir != null)
      return !cachedIsDir;
    return documentFile.isFile();
  }

  @Override
  public boolean isDirectory() {
    if (cachedIsDir != null)
      return cachedIsDir;
    return documentFile.isDirectory();
  }

  @Override
  public boolean delete() {
    return documentFile.delete();
  }

  @Override
  public boolean deleteEmptyDirectory() throws IOException {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP || !isDirectory()) return false;
    try (Cursor children = queryChildren(DocumentsContract.Document.COLUMN_DOCUMENT_ID)) {
      requireCompleteChildren(children);
      if (children.moveToNext()) return false;
    } catch (RuntimeException e) {
      throw new IOException(androidContext.getString(R.string.error_inspect_directory_before_delete), e);
    }
    return documentFile.delete();
  }

  @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
  Cursor queryChildren(String... projection) {
    Uri uri = documentFile.getUri();
    Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, DocumentsContract.getDocumentId(uri));
    return contentResolver.query(children, projection, null, null, null);
  }

  @RequiresApi(api = Build.VERSION_CODES.KITKAT)
  static void requireCompleteChildren(Cursor children) throws IOException {
    if (children == null) {
      throw new IOException(getAppContext().getString(R.string.error_provider_no_directory_contents));
    }
    Bundle extras = children.getExtras();
    if (extras.getBoolean(DocumentsContract.EXTRA_LOADING) || extras.containsKey(DocumentsContract.EXTRA_ERROR)) {
      throw new IOException(getAppContext().getString(R.string.error_provider_incomplete_directory));
    }
  }

  DocumentFileCustom forMount(android.content.Context context) {
    // The caller's original handle may be reused after this mount is closed.
    return new DocumentFileCustom(documentFile, contentResolver, context, cachedName, cachedSize, cachedIsDir, null);
  }

  @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
  List<IFile> listChildrenForMount() throws IOException {
    Uri parentUri = documentFile.getUri();
    Set<String> documentIds = new HashSet<>();
    Map<String, DocumentFileCustom> byName = new HashMap<>();
    List<IFile> children = new ArrayList<>();
    try (Cursor cursor = queryChildren(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE)) {
      requireCompleteChildren(cursor);
      while (cursor.moveToNext()) {
        String id = cursor.getString(0);
        String name = cursor.getString(1);
        if (id == null || name == null || !documentIds.add(id)) {
          throw new IOException(androidContext.getString(R.string.error_invalid_mounted_document_metadata));
        }
        Uri uri = DocumentsContract.buildDocumentUriUsingTree(parentUri, id);
        // A single document preserves the full grant URI. Track its parent explicitly for related files.
        DocumentFile document = DocumentFile.fromSingleUri(androidContext, uri);
        boolean directory = DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2));
        Long size = cursor.isNull(3) ? null : cursor.getLong(3);
        DocumentFileCustom child = new DocumentFileCustom(document, contentResolver, androidContext, name,
            size, directory, this);
        byName.putIfAbsent(name, child);
        children.add(child);
      }
    }
    mountedChildren = byName;
    return children;
  }

  private DocumentFileCustom getParentDocument() {
    if (mountedParent != null) return mountedParent;
    DocumentFile parent = documentFile.getParentFile();
    return parent == null ? null : new DocumentFileCustom(parent, contentResolver, androidContext, null, null, null, null);
  }

  private DocumentFileCustom findRelatedDocument(String name) {
    if (mountedChildren != null) return mountedChildren.get(name);
    DocumentFile child = documentFile.findFile(name);
    return child == null ? null : new DocumentFileCustom(child, contentResolver, androidContext, null, null, null, null);
  }

  @Override
  public long length() {
    if (isMultipart) {
      return totalSize;
    }
    String name = getName();
    if (!isInitialized && isFile() && name != null
        && name.toLowerCase(Locale.US).endsWith(MULTIPART_ISO_SUFFIX)) {
      long size = mountedStorageLength();
      DocumentFileCustom parent = getParentDocument();
      if (parent != null) {
        String base = name.substring(0, name.length() - 1);
        for (int i = 1; i < MAX_ISO_PARTS; i++) {
          DocumentFileCustom part = parent.findRelatedDocument(base + i);
          if (part == null || !part.isFile()) break;
          size += part.mountedStorageLength();
        }
      }
      return size;
    }
    if (cachedSize != null && (mountedParent == null || cachedSize >= 0))
      return cachedSize;
    return storageLength();
  }

  @Override
  public IFile[] listFiles() throws IOException {
    DocumentFile[] filesAux = documentFile.listFiles();
    IFile[] files = new IFile[filesAux.length];
    int i = 0;
    for (DocumentFile fileAux : filesAux) {
      files[i] = new DocumentFileCustom(fileAux, contentResolver, androidContext,
          fileAux.getName(), fileAux.length(), fileAux.isDirectory());
      i++;
    }
    return files;
  }

  @Override
  public long storageLength() {
    return documentFile.length();
  }

  private long mountedStorageLength() {
    // The mount snapshot stores the physical length, even for the first part of a split ISO.
    return mountedParent != null && cachedSize != null && cachedSize >= 0 ? cachedSize : storageLength();
  }

  @Override
  public long lastModified() {
    return documentFile.lastModified();
  }

  @Override
  public String getName() {
    if (cachedName != null)
      return cachedName;
    return documentFile.getName();
  }

  @Override
  public String[] list() {
    if (cachedList != null)
      return cachedList;
    DocumentFile[] filesAux = documentFile.listFiles();
    String[] files = new String[filesAux.length];
    int i = 0;
    for (DocumentFile fileAux : filesAux) {
      files[i] = fileAux.getName();
      i++;
    }
    cachedList = files;
    return files;
  }

  @Override
  public IFile findFile(String fileName) throws IOException {
    return new DocumentFileCustom(documentFile.findFile(fileName), contentResolver, androidContext);
  }

  @Override
  public IFile openReadHandle() {
    return new DocumentFileCustom(documentFile, contentResolver, androidContext, getName(), mountedStorageLength(),
        isDirectory(), mountedParent);
  }

  @Override
  public int read(byte[] buffer, int offset, int length, long position) throws IOException {
    if (closed) throw new IOException(androidContext.getString(R.string.error_file_closed));
    if (!isInitialized)
      init();

    if (isMultipart) {
      return readMultipart(buffer, offset, length, position);
    }

    if (fileChannel == null) throw new IOException(androidContext.getString(R.string.error_not_regular_document));
    if (encryptionType == EEncryptionType.NONE) {
      return readRaw(buffer, offset, length, position);
    }
    return BinaryUtils.readEncryptedIso(this::readRaw, fileChannel.size(), decryptionKey,
        iv, regionInfos, buffer, offset, length, position);
  }

  private int readRaw(byte[] buffer, int offset, int length, long position) throws IOException {
    return fileChannel.read(ByteBuffer.wrap(buffer, offset, length), position);
  }

  private int readMultipart(byte[] buffer, int offset, int length, long position) throws IOException {
    int partIndex = (int) (position / partSize);
    long posInPart = position % partSize;

    if (partIndex >= partCount) {
      return -1;
    }

    partChannels[partIndex].position(posInPart);
    int bytesRead = partChannels[partIndex].read(ByteBuffer.wrap(buffer, offset, length));

    // Check if read spans into the next part
    if (bytesRead < length && (partIndex + 1) < partCount) {
      int remaining = length - bytesRead;
      int nextIndex = partIndex + 1;
      partChannels[nextIndex].position(0);
      int bytesRead2 = partChannels[nextIndex].read(ByteBuffer.wrap(buffer, offset + bytesRead, remaining));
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
    if (isMultipart) {
      // Close all multipart handles (part 0 is the main file's channel/pfd/fis)
      for (int i = 0; i < partCount; i++) {
        try {
          if (partChannels[i] != null)
            partChannels[i].close();
        } catch (Exception e) {
          FileLogger.logError(androidContext.getString(R.string.error_close_iso_part_channel, i), e);
        }
        try {
          if (partStreams[i] != null)
            partStreams[i].close();
        } catch (Exception e) {
          FileLogger.logError(androidContext.getString(R.string.error_close_iso_part_stream, i), e);
        }
        try {
          if (partPfds[i] != null)
            partPfds[i].close();
        } catch (Exception e) {
          FileLogger.logError(androidContext.getString(R.string.error_close_iso_part_descriptor, i), e);
        }
      }
      // Nullify the main references since they were closed above as part 0
      fileChannel = null;
      fis = null;
      pfd = null;
    } else {
      try {
        if (fileChannel != null)
          fileChannel.close();
      } catch (Exception e) {
        FileLogger.logError(androidContext.getString(R.string.error_close_file_channel), e);
      } finally {
        fileChannel = null;
      }

      try {
        if (fis != null)
          fis.close();
      } catch (Exception e) {
        FileLogger.logError(androidContext.getString(R.string.error_close_input_stream), e);
      } finally {
        fis = null;
      }

      try {
        if (pfd != null)
          pfd.close();
      } catch (Exception e) {
        FileLogger.logError(androidContext.getString(R.string.error_close_file_descriptor), e);
      } finally {
        pfd = null;
      }
    }
  }

  @Override
  public OutputStream openForWrite(String name) throws IOException {
    IFile.requireChildName(name);
    if (!isDirectory()) {
      throw new IOException(androidContext.getString(R.string.error_write_destination_not_directory));
    }
    DocumentFile child = documentFile.findFile(name);
    if (child == null) child = documentFile.createFile("application/octet-stream", name);
    if (child == null || !child.isFile() || !name.equals(child.getName())) {
      throw new IOException(androidContext.getString(R.string.error_file_not_writable));
    }
    OutputStream output = contentResolver.openOutputStream(child.getUri(), "wt");
    if (output == null) throw new IOException(androidContext.getString(R.string.error_open_output_stream));
    return output;
  }

  @Override
  public void write(byte[] buffer) throws IOException {
    if (documentFile != null && documentFile.isFile()) {
      try (OutputStream os = contentResolver.openOutputStream(documentFile.getUri())) {
        if (os != null) {
          os.write(buffer);
        } else {
          throw new IOException(androidContext.getString(R.string.error_open_output_stream));
        }
      }
    } else {
      throw new IOException(androidContext.getString(R.string.error_file_not_writable));
    }
  }

  @Override
  public boolean createDirectory(String name) {
    return documentFile != null && documentFile.createDirectory(name) != null;
  }

  @Override
  public boolean createFile(String name) {
    return documentFile != null && documentFile.createFile(null, name) != null;
  }
}
