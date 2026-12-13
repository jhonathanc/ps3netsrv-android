package com.jhonju.ps3netsrv.app;

import android.content.SharedPreferences;
import android.os.Environment;

import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONException;

import com.jhonju.ps3netsrv.R;

import java.io.File;
import java.util.HashSet;
import java.util.Set;

public class SettingsService {
  private static final int MIN_PORT = 1024;
  private static final int MAX_PORT = 65535;
  private static final String settings = "settings";
  private static final String FILTER_MODE_KEY = "filter_mode";
  private static final String FILTER_NONE = "none";
  private static final String FILTER_ALLOWED = "allowed";
  private static final String FILTER_BLOCKED = "blocked";
  // IDs emitted by the previous APKs that persisted resource identifiers.
  private static final int LEGACY_ALLOWED_ID = 0x7f09013e;
  private static final int LEGACY_BLOCKED_ID = 0x7f09013f;
  private static final int LEGACY_NONE_ID = 0x7f090140;
  private static final SharedPreferences spPort = PS3NetSrvApp.getAppContext().getSharedPreferences("PORT", 0);
  private static final SharedPreferences spFolder = PS3NetSrvApp.getAppContext().getSharedPreferences("FOLDER", 0);
  private static final SharedPreferences spFolders = PS3NetSrvApp.getAppContext().getSharedPreferences("FOLDERS", 0);
  private static final SharedPreferences spIps = PS3NetSrvApp.getAppContext().getSharedPreferences("IPS", 0);
  private static final SharedPreferences spListType = PS3NetSrvApp.getAppContext().getSharedPreferences("LIST_TYPE", 0);
  private static final SharedPreferences spMaxConnections = PS3NetSrvApp.getAppContext()
      .getSharedPreferences("MAX_CONNECTIONS", 0);
  private static final SharedPreferences spReadOnly = PS3NetSrvApp.getAppContext().getSharedPreferences("READ_ONLY", 0);
  private static final SharedPreferences spLog = PS3NetSrvApp.getAppContext().getSharedPreferences("LOG", 0);
  private static final SharedPreferences spBenchmark =
      PS3NetSrvApp.getAppContext().getSharedPreferences("NETWORK_BENCHMARK", 0);

  private static Integer cachedPort = null;
  private static Set<String> cachedIps = null;
  private static Integer cachedMaxConnections = null;
  private static Boolean cachedLogErrors = null;
  private static Boolean cachedLogCommands = null;
  private static List<String> cachedFolders = null;

  public static int getPort() {
    if (cachedPort == null) {
      cachedPort = spPort.getInt(settings, PS3NetSrvApp.getAppContext().getResources().getInteger(R.integer.defaultPort));
    }
    return cachedPort;
  }

  public static Set<String> getIps() {
    if (cachedIps == null) {
      cachedIps = normalizeIps(spIps.getStringSet(settings, new HashSet<>()));
    }
    return new HashSet<>(cachedIps);
  }

  public static String normalizeIpv4(String address) {
    if (address == null) return null;
    String[] octets = address.trim().split("\\.", -1);
    if (octets.length != 4) return null;
    StringBuilder normalized = new StringBuilder();
    for (String octet : octets) {
      if (!octet.matches("[0-9]{1,3}")) return null;
      int value = Integer.parseInt(octet);
      if (value > 255) return null;
      if (normalized.length() > 0) normalized.append('.');
      normalized.append(value);
    }
    return normalized.toString();
  }

  private static Set<String> normalizeIps(Set<String> addresses) {
    Set<String> normalized = new HashSet<>();
    for (String address : addresses) {
      String ip = normalizeIpv4(address);
      if (ip != null) normalized.add(ip);
    }
    return normalized;
  }

  public static int getListType() {
    String mode = spListType.getString(FILTER_MODE_KEY, null);
    if (mode == null) {
      int previous = spListType.getInt(settings, 0);
      switch (previous) {
        case LEGACY_ALLOWED_ID:
          mode = FILTER_ALLOWED;
          break;
        case LEGACY_BLOCKED_ID:
          mode = FILTER_BLOCKED;
          break;
        case LEGACY_NONE_ID:
          mode = FILTER_NONE;
          break;
        default:
          if (previous == R.id.rbAllowed) {
            mode = FILTER_ALLOWED;
          } else if (previous == R.id.rbNone || previous <= 0) {
            mode = FILTER_NONE;
          } else {
            // Unknown legacy IDs previously used the blocked-list behavior.
            mode = FILTER_BLOCKED;
          }
      }
      spListType.edit().putString(FILTER_MODE_KEY, mode).apply();
    }
    if (FILTER_ALLOWED.equals(mode)) return R.id.rbAllowed;
    if (FILTER_BLOCKED.equals(mode)) return R.id.rbBlocked;
    return R.id.rbNone;
  }

  public static int getMaxConnections() {
    if (cachedMaxConnections == null) {
      cachedMaxConnections = spMaxConnections.getInt(settings, 0);
    }
    return cachedMaxConnections;
  }

  public static boolean isReadOnly() {
    return spReadOnly.getBoolean(settings, true);
  }

  public static void setReadOnly(boolean readOnly) {
    SharedPreferences.Editor editor = spReadOnly.edit();
    editor.putBoolean(settings, readOnly);
    editor.apply();
  }

  public static boolean isBenchmarkEnabled() {
    return spBenchmark.getBoolean(settings, false);
  }

  public static void setBenchmarkEnabled(boolean enabled) {
    spBenchmark.edit().putBoolean(settings, enabled).apply();
  }

  private static String getDefaultFolder() {
    String state = Environment.getExternalStorageState();
    if (Environment.MEDIA_MOUNTED.equals(state)) {
      File baseDirFile = PS3NetSrvApp.getAppContext().getExternalFilesDir(null);
      if (baseDirFile == null) {
        return PS3NetSrvApp.getAppContext().getFilesDir().getAbsolutePath();
      } else {
        return baseDirFile.getAbsolutePath();
      }
    } else {
      return PS3NetSrvApp.getAppContext().getFilesDir().getAbsolutePath();
    }
  }

  public static void setPort(int port) {
    if (!isValidPort(port)) {
      throw new IllegalArgumentException(
          PS3NetSrvApp.getAppContext().getString(R.string.error_port_range, MIN_PORT, MAX_PORT));
    }
    cachedPort = port;
    SharedPreferences.Editor editor = spPort.edit();
    editor.putInt(settings, port);
    editor.apply();
  }

  public static boolean isValidPort(int port) {
    return port >= MIN_PORT && port <= MAX_PORT;
  }

  public static List<String> getFolders() {
    if (cachedFolders != null) {
      return new ArrayList<>(cachedFolders);
    }
    if (!spFolders.contains("FOLDERS_JSON") && !spFolders.contains(settings)) {
      // Migration logic: Check if old SET exists
      if (spFolder.contains(settings)) {
        // Very old single folder setting
        List<String> folders = new ArrayList<>();
        folders.add(spFolder.getString(settings, getDefaultFolder()));
        setFolders(folders);
        return folders;
      }
      // Check if Set<String> exists in the same preference key (might throw
      // ClassCastException if we change type directly)
      // To be safe, we use a new key name for the List, or handle the error.
      // Given SharedPreferences limitations, it's SAFER to use a NEW KEY for the
      // ordered list.
      // Let's call it "FOLDERS_ORDERED".
    }

    String jsonLink = spFolders.getString("FOLDERS_JSON", null);
    List<String> folders = new ArrayList<>();

    if (jsonLink == null) {
      // Try to migrate from the old StringSet if it exists
      Set<String> oldSet = spFolders.getStringSet(settings, null);
      if (oldSet != null) {
        folders.addAll(oldSet);
        setFolders(folders); // Save as JSON
        // Optional: remove old key? spFolders.edit().remove(settings).apply();
      } else {
        // Default
        folders.add(getDefaultFolder());
      }
    } else {
      try {
        JSONArray jsonArray = new JSONArray(jsonLink);
        for (int i = 0; i < jsonArray.length(); i++) {
          folders.add(jsonArray.getString(i));
        }
      } catch (JSONException e) {
        e.printStackTrace();
        folders.add(getDefaultFolder());
      }
    }
    cachedFolders = new ArrayList<>(folders);
    return folders;
  }

  public static void setFolders(List<String> folders) {
    cachedFolders = new ArrayList<>(folders);
    SharedPreferences.Editor editor = spFolders.edit();
    JSONArray jsonArray = new JSONArray();
    for (String folder : folders) {
      jsonArray.put(folder);
    }
    editor.putString("FOLDERS_JSON", jsonArray.toString());
    // Also save to the old key for backward compatibility or safety if needed?
    // No, let's switch to the new one.
    editor.apply();
  }

  public static void setIps(Set<String> ips) {
    cachedIps = normalizeIps(ips);
    SharedPreferences.Editor editor = spIps.edit();
    editor.putStringSet(settings, cachedIps);
    editor.apply();
  }

  public static void setListType(int listType) {
    String mode = FILTER_NONE;
    if (listType == R.id.rbAllowed) {
      mode = FILTER_ALLOWED;
    } else if (listType == R.id.rbBlocked) {
      mode = FILTER_BLOCKED;
    }
    spListType.edit().putString(FILTER_MODE_KEY, mode).apply();
  }

  public static void setMaxConnections(int maxConnections) {
    if (maxConnections < 0) maxConnections = 0; // Negative limit makes no sense
    cachedMaxConnections = maxConnections;
    SharedPreferences.Editor editor = spMaxConnections.edit();
    editor.putInt(settings, maxConnections);
    editor.apply();
  }

  public static boolean isLogErrors() {
    if (cachedLogErrors == null) {
      cachedLogErrors = spLog.getBoolean("LOG_ERRORS", false);
    }
    return cachedLogErrors;
  }

  public static void setLogErrors(boolean logErrors) {
    cachedLogErrors = logErrors;
    SharedPreferences.Editor editor = spLog.edit();
    editor.putBoolean("LOG_ERRORS", logErrors);
    editor.apply();
  }

  public static boolean isLogCommands() {
    if (cachedLogCommands == null) {
      cachedLogCommands = spLog.getBoolean("LOG_COMMANDS", false);
    }
    return cachedLogCommands;
  }

  public static void setLogCommands(boolean logCommands) {
    cachedLogCommands = logCommands;
    SharedPreferences.Editor editor = spLog.edit();
    editor.putBoolean("LOG_COMMANDS", logCommands);
    editor.apply();
  }
}
