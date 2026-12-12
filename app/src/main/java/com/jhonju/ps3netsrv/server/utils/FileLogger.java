package com.jhonju.ps3netsrv.server.utils;

import android.util.Log;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.charset.StandardCharsets;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

public class FileLogger {

  private static final String ERROR_LOG_FILE = "ps3netsrv_error.log";
  private static final String COMMAND_LOG_FILE = "ps3netsrv_commands.log";
  private static final int MAX_LOG_BYTES = 2 * 1024 * 1024;
  private static final int MAX_MESSAGE_LENGTH = 32 * 1024;
  private static final SimpleDateFormat DATE_FORMAT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
  private static final ThreadPoolExecutor writer = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
      new ArrayBlockingQueue<>(256), task -> {
        Thread thread = new Thread(task, "PS3NetSrv diagnostics");
        thread.setDaemon(true);
        return thread;
      }, new ThreadPoolExecutor.DiscardPolicy());
  private static Supplier<File> logDirectory;
  private static volatile BooleanSupplier commandsEnabled = () -> false;
  private static volatile BooleanSupplier errorsEnabled = () -> false;

  public static synchronized void initialize(Supplier<File> directory, BooleanSupplier commands,
      BooleanSupplier errors) {
    logDirectory = directory;
    commandsEnabled = commands;
    errorsEnabled = errors;
  }

  public static void logInfo(String message) {
    if (!commandsEnabled.getAsBoolean())
      return;
    writeLog(ERROR_LOG_FILE, "INFO: " + message);
  }

  public static void logWarning(String message) {
    if (!errorsEnabled.getAsBoolean())
      return;
    writeLog(ERROR_LOG_FILE, "WARNING: " + message);
  }

  public static void logWarning(String message, Throwable t) {
    if (!errorsEnabled.getAsBoolean())
      return;
    StringBuilder sb = new StringBuilder();
    sb.append(message).append("\n");
    sb.append(t.toString()).append("\n");
    for (StackTraceElement element : t.getStackTrace()) {
      sb.append("\tat ").append(element.toString()).append("\n");
    }
    writeLog(ERROR_LOG_FILE, "WARNING: " + sb);
  }

  public static void logError(String message) {
    if (!errorsEnabled.getAsBoolean())
      return;
    writeLog(ERROR_LOG_FILE, "ERROR: " + message);
  }

  public static void logError(String message, Throwable t) {
    if (!errorsEnabled.getAsBoolean())
      return;
    StringBuilder sb = new StringBuilder();
    sb.append(message).append("\n");
    sb.append(t.toString()).append("\n");
    for (StackTraceElement element : t.getStackTrace()) {
      sb.append("\tat ").append(element.toString()).append("\n");
    }
    writeLog(ERROR_LOG_FILE, "ERROR: " + sb);
  }

  public static void logError(Throwable t) {
    if (!errorsEnabled.getAsBoolean())
      return;
    StringBuilder sb = new StringBuilder();
    sb.append(t.toString()).append("\n");
    for (StackTraceElement element : t.getStackTrace()) {
      sb.append("\tat ").append(element.toString()).append("\n");
    }
    writeLog(ERROR_LOG_FILE, "EXCEPTION: " + sb);
  }

  public static void logCommand(String opcodeName, byte[] commandData) {
    if (!commandsEnabled.getAsBoolean())
      return;
    // Format: [OPCODE] HEX_DATA
    String dataHex = commandData != null ? BinaryUtils.bytesToHex(commandData) : "null";
    writeLog(COMMAND_LOG_FILE, "[" + opcodeName + "] " + dataHex);
  }

  private static void writeLog(String fileName, String content) {
    String message = content.length() > MAX_MESSAGE_LENGTH
        ? content.substring(0, MAX_MESSAGE_LENGTH) + " [truncated]" : content;
    Date time = new Date();
    writer.execute(() -> appendLog(fileName, time, message));
  }

  private static synchronized void appendLog(String fileName, Date time, String message) {
    File logFile = getLogFile(fileName);
    byte[] record = ("[" + DATE_FORMAT.format(time) + "] " + message + "\n").getBytes(StandardCharsets.UTF_8);
    boolean append = true;
    if (logFile.length() + record.length > MAX_LOG_BYTES) {
      File previous = getLogFile(fileName + ".1");
      // If rotation cannot finish, cap the active file by starting it over.
      append = (!previous.exists() || previous.delete()) && logFile.renameTo(previous);
    }

    try (FileOutputStream out = new FileOutputStream(logFile, append)) {
      out.write(record);
    } catch (IOException e) {
      Log.e("FileLogger", getAppContext().getString(R.string.error_write_log, fileName), e);
    }
  }

  private static File getLogDirectory() {
    return logDirectory.get();
  }

  private static File getLogFile(String fileName) {
    return new File(getLogDirectory(), fileName);
  }

  public static synchronized void migrateLegacyLogs(File externalFiles, File internalFiles) {
    migrateLegacyLogs(externalFiles, "external");
    migrateLegacyLogs(internalFiles, "internal");
  }

  private static void migrateLegacyLogs(File sourceDir, String storage) {
    if (sourceDir == null) return;
    for (String name : new String[]{ERROR_LOG_FILE, COMMAND_LOG_FILE}) {
      File source = new File(sourceDir, name);
      if (!source.isFile()) continue;
      File destination = getLogFile("legacy-" + storage + "-" + name);
      if (!destination.exists() && source.renameTo(destination)) continue;

      File temporary = null;
      try {
        temporary = File.createTempFile("legacy-", ".tmp", getLogDirectory());
        try (FileInputStream in = new FileInputStream(source);
             FileOutputStream out = new FileOutputStream(temporary)) {
          byte[] buffer = new byte[8192];
          int length;
          while ((length = in.read(buffer)) != -1) out.write(buffer, 0, length);
        }
        if (!temporary.renameTo(destination) || !source.delete()) {
          Log.w("FileLogger", getAppContext().getString(R.string.error_move_legacy_log, source));
        }
      } catch (IOException e) {
        Log.w("FileLogger", getAppContext().getString(R.string.error_move_legacy_log, source), e);
      } finally {
        if (temporary != null) temporary.delete();
      }
    }
  }
}
