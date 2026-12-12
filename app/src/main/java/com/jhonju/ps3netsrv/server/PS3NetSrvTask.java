package com.jhonju.ps3netsrv.server;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.enums.EListType;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.List;
import java.util.Set;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * PS3NetSrvTask handles the main server loop for the ps3netsrv protocol.
 * 
 * This class is responsible for:
 * - Listening on a specified port for incoming connections
 * - Validating incoming connections based on IP whitelist/blacklist rules
 * - Creating a new ContextHandler for each accepted connection
 * - Properly shutting down the server socket
 * 
 * @author JCorrêa
 */
public class PS3NetSrvTask implements Runnable {
  private final Thread.UncaughtExceptionHandler exceptionHandler;
  private final int port;
  private final android.content.ContentResolver contentResolver;
  private final List<String> folderPaths;
  private final int maxConnections;
  private final EListType listType;
  private final Set<String> filterAddresses;
  private volatile ServerSocket serverSocket;
  private volatile boolean isRunning = true;
  private Runnable onStarted;
  private final Set<ContextHandler> clients = Collections.newSetFromMap(new ConcurrentHashMap<>());
  private final android.content.Context androidContext;
  private final Predicate<InetAddress> localAddressAllowed;

  /**
   * Checks if the server is currently running.
   * 
   * @return true if server is running, false otherwise
   */
  public boolean isRunning() {
    return isRunning;
  }

  /** Set before submitting this task; invoked only after the listening port is bound. */
  public void setOnStarted(Runnable onStarted) {
    this.onStarted = onStarted;
  }

  /**
   * Constructs a PS3NetSrvTask with the specified configuration.
   * 
   * @param port The port to listen on
   * @param folderPaths List of folder paths to serve files from
   * @param maxConnections Maximum number of concurrent connections allowed
   * @param filterAddresses Set of IP addresses for whitelist/blacklist filtering
   * @param listType The type of filtering (NONE, ALLOWED, BLOCKED)
   * @param exceptionHandler Handler for uncaught exceptions
   * @param contentResolver Android ContentResolver for file access
   */
  public PS3NetSrvTask(int port, List<String> folderPaths, int maxConnections, Set<String> filterAddresses,
      EListType listType, Thread.UncaughtExceptionHandler exceptionHandler,
      android.content.ContentResolver contentResolver, android.content.Context androidContext) {
    this(port, folderPaths, maxConnections, filterAddresses, listType, exceptionHandler, contentResolver,
        androidContext, address -> true);
  }

  public PS3NetSrvTask(int port, List<String> folderPaths, int maxConnections, Set<String> filterAddresses,
      EListType listType, Thread.UncaughtExceptionHandler exceptionHandler,
      android.content.ContentResolver contentResolver, android.content.Context androidContext,
      Predicate<InetAddress> localAddressAllowed) {
    this.port = port;
    this.contentResolver = contentResolver;
    this.folderPaths = folderPaths;
    this.maxConnections = maxConnections;
    this.filterAddresses = filterAddresses;
    this.listType = listType;
    this.exceptionHandler = exceptionHandler;
    this.androidContext = androidContext;
    this.localAddressAllowed = localAddressAllowed;
  }

  private void closeSocket(Socket clientSocket) {
    try {
      clientSocket.close();
    } catch (IOException e) {
      FileLogger.logWarning(androidContext.getString(R.string.error_close_socket), e);
    } finally {
      clientSocket = null;
    }
  }

  /**
   * Main server loop that accepts and handles incoming client connections.
   * 
   * This method:
   * 1. Creates a ServerSocket on the specified port
   * 2. Accepts incoming connections in a loop
   * 3. Validates each connection against whitelist/blacklist rules
   * 4. Creates a new ContextHandler thread for each valid connection
   * 5. Logs all significant events for debugging purposes
   */
  @Override
  public void run() {
    try {
      final ServerSocket listener;
      synchronized (this) {
        // A stop can arrive before the executor begins this task.
        if (!isRunning) return;
        listener = new ServerSocket();
        serverSocket = listener;
        listener.setReuseAddress(true);
        listener.bind(new java.net.InetSocketAddress(port));
        FileLogger.logInfo("PS3NetSrv server started listening on port: " + port);
        if (onStarted != null) onStarted.run();
      }

      while (isRunning) {
        try {
          Socket clientSocket = listener.accept();
          String hostAddress = clientSocket.getInetAddress().getHostAddress();

          if (!localAddressAllowed.test(clientSocket.getLocalAddress())) {
            closeSocket(clientSocket);
            continue;
          }

          if (!allowIncomingConnection(hostAddress)) {
            FileLogger.logWarning(
                androidContext.getString(R.string.error_connection_filtered, hostAddress, listType));
            exceptionHandler.uncaughtException(null, new PS3NetSrvException(
                androidContext.getString(R.string.error_blocked_connection, hostAddress)));
            closeSocket(clientSocket);
            continue;
          }

          try {
            // Healthy mounts may sit idle. Let TCP detect an unreachable peer without timing out idle reads.
            clientSocket.setKeepAlive(true);
          } catch (SocketException e) {
            FileLogger.logWarning(androidContext.getString(R.string.error_enable_keepalive, hostAddress), e);
          }
          synchronized (this) {
            if (!isRunning) {
              closeSocket(clientSocket);
              break;
            }
            if (maxConnections > 0 && clients.size() >= maxConnections) {
              FileLogger.logWarning(
                  androidContext.getString(R.string.error_connection_limit_for_client, hostAddress, maxConnections));
              closeSocket(clientSocket);
              continue;
            }
            FileLogger.logInfo("Client connected from IP: " + hostAddress);
            ContextHandler handler = new ContextHandler(clientSocket, folderPaths, contentResolver,
                exceptionHandler, androidContext, clients::remove);
            clients.add(handler);
            handler.start();
          }
        } catch (IOException e) {
          if (isRunning) {
            String message = androidContext.getString(R.string.error_accept_connection);
            FileLogger.logError(message, e);
            exceptionHandler.uncaughtException(null, new PS3NetSrvException(message, e));
          }
          break;
        }
      }
    } catch (IOException e) {
      if (isRunning) {
        String message = androidContext.getString(R.string.error_start_server_port, port);
        FileLogger.logError(message, e);
        exceptionHandler.uncaughtException(null, new PS3NetSrvException(message, e));
      }
    } finally {
      shutdown();
    }
  }

  /**
   * Determines whether an incoming connection from the specified IP address should be accepted.
   * 
   * Logic:
   * - LIST_TYPE_NONE: Accept all connections
   * - LIST_TYPE_ALLOWED: Accept only if IP is in the whitelist
   * - LIST_TYPE_BLOCKED: Accept all except those in the blacklist
   * 
   * @param hostAddress The IP address of the incoming connection
   * @return true if connection should be accepted, false if it should be rejected
   */
  private boolean allowIncomingConnection(String hostAddress) {
    if (listType == EListType.LIST_TYPE_NONE) {
      return true;
    }
    
    if (filterAddresses == null || filterAddresses.isEmpty()) {
      return (listType == EListType.LIST_TYPE_BLOCKED);
    }
    
    boolean addressExists = filterAddresses.contains(hostAddress);
    
    if (listType == EListType.LIST_TYPE_ALLOWED) {
      return addressExists;
    }
    
    return !addressExists;
  }

  /**
   * Gracefully shuts down the server.
   * 
   * This method:
   * 1. Sets isRunning flag to false to stop accepting new connections
   * 2. Closes the server socket
   * 3. Logs the shutdown event
   * 4. Handles any IOException that occurs during socket closure
   */
  public synchronized void shutdown() {
    isRunning = false;
    try {
      if (serverSocket != null && !serverSocket.isClosed()) {
        serverSocket.close();
        FileLogger.logInfo("PS3NetSrv server socket closed");
      }
    } catch (IOException e) {
      FileLogger.logError(androidContext.getString(R.string.error_close_server_socket), e);
    } finally {
      serverSocket = null;
      for (ContextHandler client : clients) client.shutdown();
      clients.clear();
    }
  }
}
