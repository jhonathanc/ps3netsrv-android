package com.jhonju.ps3netsrv.server.io.chd;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

/** Resolves physical and generated PS1 cuesheets in shared-root order. */
public final class Cuesheet {
  private Cuesheet() {}

  public static boolean matches(String path) {
    String upper = path.toUpperCase(Locale.US);
    return upper.endsWith(".CUE") && (upper.startsWith("PSXISO/") || upper.startsWith("PSXGAMES/"));
  }

  @FunctionalInterface
  public interface PathLookup {
    IFile resolve(String root, String path) throws IOException;
  }

  public static Set<IFile> resolve(String path, Iterable<String> roots, PathLookup lookup) throws IOException {
    int slash = path.lastIndexOf('/');
    String directoryPath = path.substring(0, slash);
    String cueName = path.substring(slash + 1);
    String imageName = cueName.substring(0, cueName.length() - 4) + ".chd";
    for (String root : roots) {
      IFile cue = lookup.resolve(root, path);
      if (cue != null) return Collections.singleton(cue);

      String[] names;
      try (IFile directory = lookup.resolve(root, directoryPath)) {
        if (directory == null || !directory.isDirectory()) continue;
        names = directory.list();
      }
      if (names == null) continue;

      // Use the listed spelling for the image name written to the generated cuesheet.
      cue = findCaseVariant(root, directoryPath, names, cueName, lookup);
      if (cue != null) return Collections.singleton(cue);
      IFile image = Arrays.asList(names).contains(imageName)
          ? findFile(root, directoryPath + "/" + imageName, lookup) : null;
      if (image == null) image = findCaseVariant(root, directoryPath, names, imageName, lookup);
      if (image == null) continue;

      // Once an image wins, a cuesheet from a later root could refer to a different disc.
      IFile generated = null;
      try {
        generated = ChdFile.openCue(image, cueName);
        if (generated != null) return Collections.singleton(generated);
      } catch (IOException | SecurityException e) {
        FileLogger.logWarning(getAppContext().getString(R.string.error_resolve_chd_cue, path), e);
      } finally {
        if (generated == null) Context.closeFile(image);
      }
      return Collections.emptySet();
    }
    return Collections.emptySet();
  }

  private static IFile findCaseVariant(String root, String parent, String[] names, String target, PathLookup lookup)
      throws IOException {
    for (String name : names) {
      if (target.equals(name) || !target.equalsIgnoreCase(name)) continue;
      IFile file = findFile(root, parent + "/" + name, lookup);
      if (file != null) return file;
    }
    return null;
  }

  private static IFile findFile(String root, String path, PathLookup lookup) throws IOException {
    IFile file = lookup.resolve(root, path);
    if (file != null && file.isFile()) return file;
    Context.closeFile(file);
    return null;
  }
}
