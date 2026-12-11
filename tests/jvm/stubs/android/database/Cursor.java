package android.database;
import android.os.Bundle;
public interface Cursor extends java.io.Closeable {
  boolean moveToNext();
  String getString(int index);
  long getLong(int index);
  default Bundle getExtras() { return Bundle.EMPTY; }
  void close();
}
