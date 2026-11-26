package com.jhonju.ps3netsrv.server.utils;

import android.content.Context;
import android.util.Log;

import com.jhonju.ps3netsrv.app.PS3NetSrvApp;
import com.jhonju.ps3netsrv.app.SettingsService;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class FileLogger {

  private static final String ERROR_LOG_FILE = "ps3netsrv_error.log";
  private static final String COMMAND_LOG_FILE = "ps3netsrv_commands.log";
  private static final SimpleDateFormat DATE_FORMAT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);

  public static void logInfo(String message) {
    if (!SettingsService.isLogCommands())
      return;
    writeLog(ERROR_LOG_FILE, "INFO: " + message);
  }

  public static void logWarning(String message) {
    if (!SettingsService.isLogErrors())
      return;
    writeLog(ERROR_LOG_FILE, "WARNING: " + message);
  }

  public static void logWarning(String message, Throwable t) {
    if (!SettingsService.isLogErrors())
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
    if (!SettingsService.isLogErrors())
      return;
    writeLog(ERROR_LOG_FILE, "ERROR: " + message);
  }

  public static void logError(String message, Throwable t) {
    if (!SettingsService.isLogErrors())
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
    if (!SettingsService.isLogErrors())
      return;
    StringBuilder sb = new StringBuilder();
    sb.append(t.toString()).append("\n");
    for (StackTraceElement element : t.getStackTrace()) {
      sb.append("\tat ").append(element.toString()).append("\n");
    }
    writeLog(ERROR_LOG_FILE, "EXCEPTION: " + sb);
  }

  public static void logCommand(String opcodeName, byte[] commandData) {
    if (!SettingsService.isLogCommands())
      return;
    // Format: [OPCODE] HEX_DATA
    String dataHex = commandData != null ? BinaryUtils.bytesToHex(commandData) : "null";
    writeLog(COMMAND_LOG_FILE, "[" + opcodeName + "] " + dataHex);
  }

  private static synchronized void writeLog(String fileName, String content) {
    File logFile = getLogFile(fileName);
    if (logFile == null)
      return;

    try (FileOutputStream fos = new FileOutputStream(logFile, true);
         OutputStreamWriter writer = new OutputStreamWriter(fos)) {

      String timestamp = DATE_FORMAT.format(new Date());
      writer.append("[").append(timestamp)
          .append("] ")
          .append(content)
          .append("\n");
    } catch (IOException e) {
      Log.e("FileLogger", "Failed to write to " + fileName, e);
    }
  }

  private static File getLogDirectory() {
    return PS3NetSrvApp.getAppContext().getDir("diagnostics", Context.MODE_PRIVATE);
  }

  private static File getLogFile(String fileName) {
    return new File(getLogDirectory(), fileName);
  }

  public static synchronized void migrateLegacyLogs() {
    Context app = PS3NetSrvApp.getAppContext();
    migrateLegacyLogs(app.getExternalFilesDir(null), "external");
    migrateLegacyLogs(app.getFilesDir(), "internal");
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
          Log.w("FileLogger", "Could not move legacy log " + source);
        }
      } catch (IOException e) {
        Log.w("FileLogger", "Could not move legacy log " + source, e);
      } finally {
        if (temporary != null) temporary.delete();
      }
    }
  }
}
