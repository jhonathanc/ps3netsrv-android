package com.jhonju.ps3netsrv.server.commands;

import android.net.Uri;

import androidx.documentfile.provider.DocumentFile;

import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.io.ChdFile;
import com.jhonju.ps3netsrv.server.io.DocumentFileCustom;
import com.jhonju.ps3netsrv.server.io.FileCustom;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

import com.jhonju.ps3netsrv.server.charset.StandardCharsets;

import com.jhonju.ps3netsrv.R;

public abstract class FileCommand extends AbstractCommand {
  protected static final Object MUTATION_LOCK = new Object();
  protected final int filePathLength;
  protected String fileName;
  protected String requestedPath;
  // null: no virtual ISO prefix; true: PS3 image; false: data DVD image.
  protected Boolean virtualIsoPs3Mode;

  public FileCommand(Context ctx, short filePathLength) {
    super(ctx);
    this.filePathLength = filePathLength & 0xffff;
  }

  private static String normalizePath(String path) {
    int end = path.length();
    while (end > 0 && path.charAt(end - 1) == '\0') end--;
    if (end == 0) return null;
    StringBuilder normalized = new StringBuilder(end);
    for (String segment : path.substring(0, end).split("/")) {
      if (segment.equals("..") || segment.indexOf('\0') >= 0) return null;
      if (segment.isEmpty() || segment.equals(".")) continue;
      if (normalized.length() > 0) normalized.append('/');
      normalized.append(segment);
    }
    return normalized.toString();
  }

  protected Set<IFile> getFile() throws IOException, PS3NetSrvException {
    return getFile(false);
  }

  protected Set<IFile> getFile(boolean resolveParent) throws IOException, PS3NetSrvException {
    return resolvePath(receivePath(), resolveParent);
  }

  protected String receivePath() throws IOException, PS3NetSrvException {
    ByteBuffer buffer = ctx.readRequestData(this.filePathLength);
    if (buffer == null) {
      sendPathError();
      throw new PS3NetSrvException(ctx.getAndroidContext().getString(R.string.error_receiving_filename));
    }

    String path;
    try {
      path = StandardCharsets.UTF_8.newDecoder().decode(buffer).toString();
    } catch (CharacterCodingException e) {
      sendPathError();
      throw new PS3NetSrvException(ctx.getAndroidContext().getString(R.string.error_invalid_path));
    }

    // Strip Virtual ISO prefixes if present (based on C++ ps3netsrv implementation)
    if (path.startsWith("/***PS3***/")) {
      virtualIsoPs3Mode = true;
      path = path.substring(10);
    } else if (path.startsWith("/***DVD***/")) {
      virtualIsoPs3Mode = false;
      path = path.substring(10);
    }
    String formattedPath = normalizePath(path);
    if (formattedPath == null) {
      sendPathError();
      throw new PS3NetSrvException(ctx.getAndroidContext().getString(R.string.error_invalid_path));
    }
    requestedPath = formattedPath;
    return formattedPath;
  }

  protected void sendPathError() throws IOException, PS3NetSrvException {
    send(ERROR_CODE_BYTEARRAY);
  }

  protected Set<IFile> resolvePath(String formattedPath, boolean resolveParent) throws IOException {
    return resolvePath(formattedPath, resolveParent, false);
  }

  protected IFile resolveFirstPath(String formattedPath, boolean resolveParent) throws IOException {
    Set<IFile> files = resolvePath(formattedPath, resolveParent, true);
    return files.isEmpty() ? null : files.iterator().next();
  }

  protected Set<IFile> resolveReadPath(String path) throws IOException {
    String upper = path.toUpperCase(Locale.US);
    if (virtualIsoPs3Mode != null || !upper.endsWith(".CUE")
        || !(upper.startsWith("PSXISO/") || upper.startsWith("PSXGAMES/"))) return resolvePath(path, false);

    int slash = path.lastIndexOf('/');
    String parent = path.substring(0, slash);
    String cueName = path.substring(slash + 1);
    String chdName = cueName.substring(0, cueName.length() - 4) + ".chd";
    for (String root : ctx.getRootDirectories()) {
      String[] names;
      try (IFile directory = resolveRootPath(root, parent, true)) {
        if (directory == null || !directory.isDirectory()) continue;
        names = directory.list();
      }
      if (names == null) continue;

      IFile source = findSiblingFile(root, parent, names, chdName);
      if (source == null) continue;

      // A cuesheet belongs to the winning CHD, even if another root has a real CUE.
      Set<IFile> files = new LinkedHashSet<>();
      ChdFile generatedCue = null;
      try {
        IFile physicalCue = findSiblingFile(root, parent, names, cueName);
        if (physicalCue != null) {
          files.add(physicalCue);
        } else {
          generatedCue = ChdFile.openCue(source, cueName);
          if (generatedCue != null) files.add(generatedCue);
        }
      } catch (IOException | SecurityException e) {
        FileLogger.logWarning("Unable to resolve CHD cuesheet for " + path, e);
      } finally {
        if (generatedCue == null) Context.closeFile(source);
      }
      return files;
    }
    return resolvePath(path, false);
  }

  private IFile findSiblingFile(String root, String parent, String[] names, String requestedName) throws IOException {
    for (String name : names) {
      if (!requestedName.equals(name)) continue;
      IFile file = resolveRootPath(root, parent + "/" + name, true);
      if (file != null && file.isFile()) return file;
      Context.closeFile(file);
      break;
    }
    for (String name : names) {
      if (requestedName.equals(name) || !requestedName.equalsIgnoreCase(name)) continue;
      IFile file = resolveRootPath(root, parent + "/" + name, true);
      if (file != null && file.isFile()) return file;
      Context.closeFile(file);
    }
    return null;
  }

  private Set<IFile> resolvePath(String formattedPath, boolean resolveParent, boolean firstOnly) throws IOException {
    if (resolveParent) {
      int lastSlash = formattedPath.lastIndexOf('/');
      if (lastSlash >= 0) {
        fileName = formattedPath.substring(lastSlash + 1);
        formattedPath = formattedPath.substring(0, lastSlash);
      } else {
        fileName = formattedPath;
        formattedPath = "";
      }
    }

    LinkedHashSet<IFile> files = new LinkedHashSet<>();
    try {
      for (String rootDirectory : ctx.getRootDirectories()) {
        IFile file = resolveRootPath(rootDirectory, formattedPath, firstOnly);
        if (file == null) continue;
        files.add(file);
        if (firstOnly) break;
      }
      return files;
    } catch (IOException | RuntimeException | Error e) {
      Context.closeFiles(files);
      throw e;
    }
  }

  private IFile resolveRootPath(String rootDirectory, String path, boolean metadataOnly) throws IOException {
    if (rootDirectory.startsWith("content:")) {
      DocumentFile documentFile = DocumentFile.fromTreeUri(ctx.getAndroidContext(), Uri.parse(rootDirectory));
      if (documentFile == null || !documentFile.exists()) return null;
      if (!path.isEmpty()) {
        for (String segment : path.split("/")) {
          documentFile = findFileSafely(documentFile, segment);
          if (documentFile == null) return null;
        }
      }
      if (!documentFile.exists()) return null;
      if (metadataOnly) {
        return new DocumentFileCustom(documentFile, ctx.getContentResolver(), ctx.getAndroidContext(),
            documentFile.getName(), documentFile.length(), documentFile.isDirectory());
      }
      return new DocumentFileCustom(documentFile, ctx.getContentResolver(), ctx.getAndroidContext());
    }

    File rootDir = new File(rootDirectory);
    File targetFile = path.isEmpty() ? rootDir : new File(rootDir, path);
    try {
      String rootCanonical = rootDir.getCanonicalPath();
      String targetCanonical = targetFile.getCanonicalPath();
      String rootPrefix = rootCanonical.endsWith(File.separator) ? rootCanonical : rootCanonical + File.separator;
      if (!targetCanonical.equals(rootCanonical) && !targetCanonical.startsWith(rootPrefix)) {
        FileLogger.logWarning("Path outside the shared root: " + path + " resolves to " + targetCanonical);
        return null;
      }
      if (targetFile.exists()) {
        return metadataOnly ? FileCustom.openMetadata(targetFile, ctx.getAndroidContext())
            : new FileCustom(targetFile, ctx.getAndroidContext());
      }
    } catch (IOException e) {
      FileLogger.logError("Error resolving canonical path", e);
    }
    return null;
  }

  private DocumentFile findFileSafely(DocumentFile parent, String name) {
    if (parent == null) return null;

    // DocumentFile.findFile also lists the directory. Keep the first case-insensitive match
    // while looking for the first exact match from the same provider response.
    DocumentFile fallback = null;
    boolean sawExactMatch = false;
    for (DocumentFile child : parent.listFiles()) {
      String childName = child.getName();
      if (!name.equalsIgnoreCase(childName)) continue;
      if (fallback == null) fallback = child;
      if (!sawExactMatch && name.equals(childName)) {
        sawExactMatch = true;
        if (child.exists()) return child;
      }
    }
    return fallback;
  }
}
