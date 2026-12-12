package com.jhonju.ps3netsrv.server.io;

import com.jhonju.ps3netsrv.R;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

public interface IFile extends Closeable {
    boolean exists();
    boolean isFile();
    boolean isDirectory();
    boolean delete();
    default boolean deleteEmptyDirectory() throws IOException {
        return false;
    }
    long length();
    default long storageLength() {
        return length();
    }
    IFile[] listFiles() throws IOException;
    long lastModified();
    String getName();
    String[] list();
    IFile findFile(String fileName) throws IOException;
    /** Returns a read handle independent of this metadata object when the storage supports it. */
    default IFile openReadHandle() throws IOException {
        return this;
    }
    default int read(byte[] buffer, long position) throws IOException {
        return read(buffer, 0, buffer.length, position);
    }
    int read(byte[] buffer, int offset, int length, long position) throws IOException;
    default OutputStream openForWrite(String name) throws IOException {
        throw new IOException(getAppContext().getString(R.string.error_directory_not_writable));
    }
    static void requireChildName(String name) throws IOException {
        if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            throw new IOException(getAppContext().getString(R.string.error_invalid_child_name));
        }
    }
    void write(byte[] buffer) throws IOException;
    boolean createDirectory(String name);
    boolean createFile(String name);
}
