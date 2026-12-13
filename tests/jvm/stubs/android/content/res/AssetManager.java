package android.content.res;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

public class AssetManager {
  private Path benchmarkAssets;

  public void setBenchmarkAssets(Path benchmarkAssets) {
    this.benchmarkAssets = benchmarkAssets;
  }

  public InputStream open(String name) throws IOException {
    if (benchmarkAssets == null || !name.startsWith("benchmark/")) throw new FileNotFoundException(name);
    return Files.newInputStream(benchmarkAssets.resolve(name.substring("benchmark/".length())));
  }
}
