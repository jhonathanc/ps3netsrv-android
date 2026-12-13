package com.jhonju.ps3netsrv.server.benchmark;

import android.content.Context;
import android.content.res.AssetManager;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.app.SettingsService;
import com.jhonju.ps3netsrv.server.io.IFile;
import com.jhonju.ps3netsrv.server.io.ParamSfoParser;
import com.jhonju.ps3netsrv.server.io.VirtualIsoFile;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Random;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

/** A PS3 disc backed by small APK resources and deterministic, memory-only payloads. */
public final class BenchmarkDisc extends VirtualIsoFile {
  public static final String NETISO_DIRECTORY = "PS3ISO";
  public static final String NAME = "PS3NetSrv Network Benchmark.iso";
  public static final String PATH = NETISO_DIRECTORY + "/" + NAME;
  public static final int DATA_FILE_COUNT = 8;
  public static final long DATA_FILE_BYTES = 3L * 1024 * 1024 * 1024;
  private static final int MAX_ASSET_BYTES = 8 * 1024 * 1024;
  private static final int PATTERN_BYTES = 4 * 1024 * 1024;
  private static final long MODIFIED_MILLIS = 1_700_000_000_000L;

  private static AssetManager loadedFrom;
  private static MemoryFile discTree;
  private final long syntheticStart;
  private final long syntheticEnd;

  private BenchmarkDisc(MemoryFile root, Context context) throws IOException {
    super(root, context, true);
    IFile[] data = root.findFile("PS3_GAME").findFile("USRDIR").findFile("DATA").listFiles();
    syntheticStart = getFileOffset(data[0]);
    syntheticEnd = syntheticStart + DATA_FILE_COUNT * DATA_FILE_BYTES;
    // Every data file is sector aligned. Verify the shared interval against the actual layout.
    for (int i = 1; i < data.length; i++) {
      if (getFileOffset(data[i]) != syntheticStart + i * DATA_FILE_BYTES) {
        close();
        throw new IllegalStateException("Benchmark data extents must be contiguous");
      }
    }
  }

  public static boolean isAvailable(Context context) {
    return getDiscTree(context) != null;
  }

  /** Returns only the synthetic entry for a read-side lookup in the NETISO namespace. */
  public static IFile resolve(Context context, String path) throws IOException {
    if (PATH.equals(path)) {
      MemoryFile tree = getDiscTree(context);
      if (tree != null) return new BenchmarkDisc(tree, context);
    } else if (path.isEmpty() || NETISO_DIRECTORY.equals(path)) {
      if (isAvailable(context)) return new CatalogDirectory(context, path.isEmpty());
    }
    return null;
  }

  /** Intersection with payload extents. Socket writes can start/end mid-sector. */
  public int syntheticBytes(long position, int length) {
    long start = Math.max(position, syntheticStart);
    long end = position + Math.min((long) length, Long.MAX_VALUE - position);
    return (int) Math.max(0, Math.min(end, syntheticEnd) - start);
  }

  @Override
  public int read(byte[] buffer, int offset, int length, long position) throws IOException {
    if (position < 0 || offset < 0 || length < 0 || offset > buffer.length - length) {
      throw new IndexOutOfBoundsException();
    }
    return super.read(buffer, offset, length, position);
  }

  private static synchronized MemoryFile getDiscTree(Context context) {
    Context app = context.getApplicationContext();
    AssetManager assets = (app == null ? context : app).getAssets();
    if (loadedFrom != assets) {
      discTree = null;
      loadedFrom = assets;
      try {
        MemoryFile[] payloads = new MemoryFile[DATA_FILE_COUNT];
        for (int i = 0; i < payloads.length; i++) {
          String name = String.format(Locale.US, "BENCHMARK_%02d.DAT", i);
          payloads[i] = new MemoryFile(name, null, null, i * 257);
        }
        discTree = directory(NAME.substring(0, NAME.length() - 4),
            asset(context, assets, "", "PS3_DISC.SFB"),
            directory("LICENSES",
                asset(context, assets, "LICENSES/", "DEJAVU.TXT"),
                asset(context, assets, "LICENSES/", "NOTOCJK.TXT")),
            directory("PS3_GAME",
                asset(context, assets, "PS3_GAME/", "PARAM.SFO"),
                asset(context, assets, "PS3_GAME/", "ICON0.PNG"),
                directory("USRDIR",
                    asset(context, assets, "PS3_GAME/USRDIR/", "EBOOT.BIN"),
                    directory("DATA", payloads))));
        if (ParamSfoParser.getTitleId(discTree) == null) {
          discTree = null;
          throw new IOException(context.getString(R.string.error_benchmark_assets));
        }
      } catch (IOException e) {
        FileLogger.logWarning(context.getString(R.string.error_benchmark_assets), e);
      }
    }
    return discTree;
  }

  private static MemoryFile directory(String name, MemoryFile... children) {
    return new MemoryFile(name, null, children, 0);
  }

  private static MemoryFile asset(Context context, AssetManager assets, String directory, String name)
      throws IOException {
    try (InputStream input = assets.open("benchmark/" + directory + name);
         ByteArrayOutputStream output = new ByteArrayOutputStream()) {
      byte[] buffer = new byte[8192];
      int count;
      while ((count = input.read(buffer)) != -1) {
        if (count > MAX_ASSET_BYTES - output.size()) {
          throw new IOException(context.getString(R.string.error_benchmark_assets));
        }
        output.write(buffer, 0, count);
      }
      if (output.size() == 0) throw new IOException(context.getString(R.string.error_benchmark_assets));
      return new MemoryFile(name, output.toByteArray(), null, 0);
    }
  }

  /** Java's fixed Random algorithm gives the same data on every server and every connection. */
  private static final class Pattern {
    static final byte[] BYTES = create();

    private static byte[] create() {
      byte[] bytes = new byte[PATTERN_BYTES];
      new Random(0x5053334e45544953L).nextBytes(bytes);
      return bytes;
    }
  }

  private static class MemoryFile implements IFile {
    private final String name;
    private final byte[] data;
    private final MemoryFile[] children;
    private final int phase;

    MemoryFile(String name, byte[] data, MemoryFile[] children, int phase) {
      this.name = name;
      this.data = data;
      this.children = children;
      this.phase = phase;
    }

    @Override public String getName() { return name; }
    @Override public long lastModified() { return MODIFIED_MILLIS; }
    @Override public boolean isDirectory() { return children != null; }
    @Override public boolean isFile() { return !isDirectory(); }
    @Override public boolean exists() { return true; }
    @Override public boolean delete() { return false; }
    @Override public boolean createDirectory(String name) { return false; }
    @Override public boolean createFile(String name) { return false; }
    @Override public void close() {}

    @Override
    public void write(byte[] buffer) throws IOException {
      throw new IOException(getAppContext().getString(R.string.error_virtual_iso_read_only));
    }

    @Override
    public long length() {
      if (isDirectory()) return 0;
      return data == null ? DATA_FILE_BYTES : data.length;
    }

    @Override
    public long storageLength() {
      return data == null ? 0 : data.length;
    }

    @Override
    public IFile[] listFiles() throws IOException {
      return children == null ? null : children.clone();
    }

    @Override
    public String[] list() {
      if (children == null) return null;
      String[] names = new String[children.length];
      for (int i = 0; i < names.length; i++) names[i] = children[i].getName();
      return names;
    }

    @Override
    public IFile findFile(String childName) {
      if (children != null) {
        for (MemoryFile child : children) {
          if (child.getName().equals(childName)) return child;
        }
      }
      return null;
    }

    @Override
    public int read(byte[] buffer, int offset, int length, long position) {
      int count = (int) Math.min(length, Math.max(0, length() - position));
      if (count == 0) return 0;
      if (data != null) {
        System.arraycopy(data, (int) position, buffer, offset, count);
      } else {
        byte[] pattern = Pattern.BYTES;
        int patternOffset = (int) ((position + phase) % pattern.length);
        int remaining = count;
        while (remaining > 0) {
          int part = Math.min(remaining, pattern.length - patternOffset);
          System.arraycopy(pattern, patternOffset, buffer, offset, part);
          remaining -= part;
          offset += part;
          patternOffset = 0;
        }
      }
      return count;
    }
  }

  /** Overlay contributes only the benchmark. Existing directories keep lookup priority. */
  private static final class CatalogDirectory extends MemoryFile {
    private final Context context;
    private final boolean root;

    CatalogDirectory(Context context, boolean root) {
      super(root ? "" : NETISO_DIRECTORY, null, new MemoryFile[0], 0);
      this.context = context;
      this.root = root;
    }

    @Override
    public IFile[] listFiles() throws IOException {
      if (!SettingsService.isBenchmarkEnabled()) return new IFile[0];
      if (root) return new IFile[] {new CatalogDirectory(context, false)};
      IFile image = resolve(context, PATH);
      return image == null ? new IFile[0] : new IFile[] {image};
    }
  }
}
