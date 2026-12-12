package com.jhonju.ps3netsrv.app.utils;

import android.annotation.TargetApi;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;

import static com.jhonju.ps3netsrv.app.PS3NetSrvApp.getAppContext;

public final class NetworkUtils {
  private NetworkUtils() {}

  public static Set<InetAddress> getLocalAddresses(Context context) {
    Set<InetAddress> addresses = new HashSet<>();
    try {
      collectLocalAddresses(context, addresses);
    } catch (SocketException e) {
      FileLogger.logWarning(getAppContext().getString(R.string.error_find_network_interfaces), e);
    }
    return addresses;
  }

  public static boolean hasLocalAddress(Context context) throws SocketException {
    Set<InetAddress> addresses = new HashSet<>();
    collectLocalAddresses(context, addresses);
    return !addresses.isEmpty();
  }

  private static void collectLocalAddresses(Context context, Set<InetAddress> addresses) throws SocketException {
    Set<String> lanInterfaces = new HashSet<>();
    Set<String> otherInterfaces = new HashSet<>();
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
      Api21.findInterfaces(context, lanInterfaces, otherInterfaces);
    }

    Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
    while (interfaces != null && interfaces.hasMoreElements()) {
      NetworkInterface network = interfaces.nextElement();
      String name = network.getName();
      boolean local = lanInterfaces.contains(name)
          || (!otherInterfaces.contains(name) && isLanInterfaceName(name));
      if (!local || !network.isUp() || network.isLoopback() || network.isPointToPoint()) continue;
      Enumeration<InetAddress> candidates = network.getInetAddresses();
      while (candidates.hasMoreElements()) {
        InetAddress address = candidates.nextElement();
        if (!address.isAnyLocalAddress() && !address.isLoopbackAddress() && !address.isMulticastAddress()) {
          addresses.add(address);
        }
      }
    }
  }

  private static boolean isLanInterfaceName(String name) {
    // Tethering interfaces and pre-API 21 devices may have no Network in ConnectivityManager.
    return name.startsWith("wlan") || name.startsWith("swlan") || name.startsWith("softap")
        || name.matches("ap[0-9_].*") || name.startsWith("p2p") || name.startsWith("eth")
        || name.startsWith("rndis") || name.startsWith("usb");
  }

  @TargetApi(Build.VERSION_CODES.LOLLIPOP)
  private static final class Api21 {
    static void findInterfaces(Context context, Set<String> lan, Set<String> other) {
      ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
      if (manager == null) return;
      for (Network network : manager.getAllNetworks()) {
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
        LinkProperties properties = manager.getLinkProperties(network);
        if (capabilities == null || properties == null || properties.getInterfaceName() == null) continue;
        boolean isLan = !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            && (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
        (isLan ? lan : other).add(properties.getInterfaceName());
      }
    }
  }
}
