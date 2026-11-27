package androidx.documentfile.provider;
import android.content.*;
import android.net.Uri;
import java.io.*;
public class DocumentFile {
  public static int lengthCalls;
  public static int lastModifiedCalls;
  public static int listFilesCalls;
  private final File file;
  private final boolean single;
  public DocumentFile(File file) { this(file, false); }
  private DocumentFile(File file, boolean single) { this.file=file; this.single=single; }
  public static DocumentFile fromTreeUri(Context ctx,Uri uri) { return new DocumentFile(ContentResolver.file(uri)); }
  public static DocumentFile fromSingleUri(Context ctx,Uri uri) { return new DocumentFile(ContentResolver.file(uri), true); }
  public boolean exists() { return file.exists(); }
  public boolean isFile() { return file.isFile(); }
  public boolean isDirectory() { return file.isDirectory(); }
  public boolean delete() { return file.delete(); }
  public long length() { lengthCalls++; return file.length(); }
  public long lastModified() { lastModifiedCalls++; return file.lastModified(); }
  public String getName() { return file.getName(); }
  public Uri getUri() { return Uri.parse(file.getAbsolutePath()); }
  public DocumentFile getParentFile() { return single || file.getParentFile()==null ? null : new DocumentFile(file.getParentFile()); }
  public DocumentFile findFile(String name) {
    if(single) throw new UnsupportedOperationException();
    File child=new File(file,name); return child.exists() ? new DocumentFile(child) : null;
  }
  public DocumentFile[] listFiles() {
    if(single) throw new UnsupportedOperationException();
    listFilesCalls++;
    File[] files=file.listFiles(); if(files==null)return new DocumentFile[0];
    DocumentFile[] result=new DocumentFile[files.length];
    for(int i=0;i<files.length;i++)result[i]=new DocumentFile(files[i]); return result;
  }
  public DocumentFile createDirectory(String name) { File child=new File(file,name); return child.mkdir() ? new DocumentFile(child) : null; }
  public DocumentFile createFile(String mime,String name) {
    File child=new File(file,name);
    try { return child.createNewFile() ? new DocumentFile(child) : null; } catch(IOException e) { return null; }
  }
}
