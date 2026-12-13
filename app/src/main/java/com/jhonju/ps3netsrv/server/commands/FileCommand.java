package com.jhonju.ps3netsrv.server.commands;

import android.net.Uri;

import androidx.documentfile.provider.DocumentFile;

import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.app.SettingsService;
import com.jhonju.ps3netsrv.server.benchmark.BenchmarkDisc;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.io.DocumentFileCustom;
import com.jhonju.ps3netsrv.server.io.FileCustom;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.io.chd.Cuesheet;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.Collections;
import java.util.LinkedHashSet;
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
    return resolvePath(formattedPath, resolveParent, false, ctx.getRootDirectories());
  }

  protected IFile resolveFirstPath(String formattedPath, boolean resolveParent) throws IOException {
    return firstFile(resolvePath(formattedPath, resolveParent, true, ctx.getRootDirectories()));
  }

  protected Set<IFile> resolveReadPath(String path) throws IOException {
    if (virtualIsoPs3Mode == null && Cuesheet.matches(path)) {
      return Cuesheet.resolve(path, ctx.getRootDirectories(), (root, candidate) ->
          firstFile(resolvePath(candidate, false, true, Collections.singleton(root))));
    }
    Set<IFile> files = resolvePath(path, false);
    return files.isEmpty() ? appendBenchmarkEntry(path, files, false) : files;
  }

  protected Set<IFile> resolveDirectoryPath(String path) throws IOException {
    return appendBenchmarkEntry(path, resolvePath(path, false), true);
  }

  private Set<IFile> appendBenchmarkEntry(String path, Set<IFile> files, boolean directoryLookup) throws IOException {
    boolean isoPath = BenchmarkDisc.PATH.equals(path);
    boolean root = path.isEmpty();
    boolean overlayPath = root || BenchmarkDisc.NETISO_DIRECTORY.equals(path) || (isoPath && !directoryLookup);
    if (virtualIsoPs3Mode != null || !overlayPath || !SettingsService.isBenchmarkEnabled()) {
      return files;
    }
    try {
      if (isoPath || root) {
        // A physical file at PS3ISO takes precedence over the synthetic directory.
        try (IFile parent = resolveFirstPath(BenchmarkDisc.NETISO_DIRECTORY, false)) {
          if (parent != null && (root || !parent.isDirectory())) return files;
        }
      } else if (!files.isEmpty()) {
        // Use normal path resolution so case-insensitive providers agree on the advertised name.
        if (!files.iterator().next().isDirectory()) return files;
        try (IFile existing = resolveFirstPath(BenchmarkDisc.PATH, false)) {
          if (existing != null) return files;
        }
      }
      IFile entry = BenchmarkDisc.resolve(ctx.getAndroidContext(), path);
      if (entry != null) files.add(entry);
      return files;
    } catch (IOException | RuntimeException | Error e) {
      Context.closeFiles(files);
      throw e;
    }
  }

  private static IFile firstFile(Set<IFile> files) {
    return files.isEmpty() ? null : files.iterator().next();
  }

  private Set<IFile> resolvePath(String formattedPath, boolean resolveParent, boolean firstOnly,
      Iterable<String> roots) throws IOException {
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
      for (String rootDirectory : roots) {
        if (rootDirectory.startsWith("content:")) {
          // Use SAF (DocumentFile)
          androidx.documentfile.provider.DocumentFile documentFile = androidx.documentfile.provider.DocumentFile
              .fromTreeUri(ctx.getAndroidContext(), Uri.parse(rootDirectory));
          if (documentFile == null || !documentFile.exists()) {
            continue;
          }

          if (!formattedPath.isEmpty()) {
            String[] paths = formattedPath.split("/");
            for (String s : paths) {
              DocumentFile found = findFileSafely(documentFile, s);
              if (found == null) {
                documentFile = null;
                break;
              }
              documentFile = found;
            }
          }

          if (documentFile != null && documentFile.exists()) {
            if (firstOnly) {
              files.add(new DocumentFileCustom(documentFile, ctx.getContentResolver(), ctx.getAndroidContext(),
                  documentFile.getName(), documentFile.length(), documentFile.isDirectory()));
            } else {
              files.add(new DocumentFileCustom(documentFile, ctx.getContentResolver(), ctx.getAndroidContext()));
            }
          }
        } else {
          // Use Standard File I/O
          java.io.File rootDir = new java.io.File(rootDirectory);
          java.io.File targetFile;
          if (formattedPath.isEmpty()) {
            targetFile = rootDir;
          } else {
            targetFile = new java.io.File(rootDir, formattedPath);
          }

          // Final security check: Ensure the canonical path still starts with the root directory
          try {
            String rootCanonical = rootDir.getCanonicalPath();
            String targetCanonical = targetFile.getCanonicalPath();

            String rootPrefix = rootCanonical.endsWith(java.io.File.separator)
                ? rootCanonical : rootCanonical + java.io.File.separator;
            if (!targetCanonical.equals(rootCanonical) && !targetCanonical.startsWith(rootPrefix)) {
              FileLogger.logWarning(ctx.getAndroidContext().getString(
                  R.string.error_path_outside_root, formattedPath, targetCanonical));
              continue;
            }

            if (targetFile.exists()) {
              files.add(firstOnly ? FileCustom.openMetadata(targetFile, ctx.getAndroidContext())
                  : new FileCustom(targetFile, ctx.getAndroidContext()));
            }
          } catch (IOException e) {
            FileLogger.logError(ctx.getAndroidContext().getString(R.string.error_resolve_path), e);
          }
        }
        if (firstOnly && !files.isEmpty()) break;
      }
      return files;
    } catch (IOException | RuntimeException | Error e) {
      Context.closeFiles(files);
      throw e;
    }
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
