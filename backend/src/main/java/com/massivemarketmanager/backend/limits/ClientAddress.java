package com.massivemarketmanager.backend.limits;

import jakarta.servlet.http.HttpServletRequest;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.HexFormat;

/**
 * Who a request comes from, as far as limits are concerned. Tomcat has already replaced the address
 * of our reverse proxy by the one it reports (server.tomcat.remoteip.*), and only for that proxy.
 */
public final class ClientAddress {

  /**
   * No public address: the proxy did not report one (or something unreadable). All of these share
   * one set of limits, ten times as high: a proxy that forgets the address must neither switch the
   * limits off nor stop everybody at once. A proxy that passes on what the client wrote cannot be
   * noticed here; that has to be tested from outside.
   */
  public static final String UNKNOWN = "unknown";

  private static final String CLIENT_V6 = "v6/64:";
  private static final String NETWORK_V6 = "v6/48:";

  private ClientAddress() {
  }

  public static String of(HttpServletRequest request) {
    return key(request.getRemoteAddr());
  }

  static String key(String address) {
    InetAddress parsed;
    try {
      parsed = InetAddress.ofLiteral(address); // never asks DNS
    } catch (IllegalArgumentException | NullPointerException _) {
      return UNKNOWN;
    }
    byte[] bytes = parsed.getAddress();
    if (parsed.isLoopbackAddress() || parsed.isSiteLocalAddress() || parsed.isLinkLocalAddress()
        || parsed.isAnyLocalAddress() || parsed.isMulticastAddress() || isShared(bytes) || isUniqueLocal(bytes)) {
      return UNKNOWN;
    }
    // One IPv6 customer gets at least a /64: all its addresses count as one client.
    return parsed instanceof Inet6Address ? CLIENT_V6 + HexFormat.of().formatHex(bytes, 0, 8) : parsed.getHostAddress();
  }

  /**
   * The /48 an IPv6 client belongs to, else null. One customer can have a whole /48, that is 65,536
   * clients, so the network has limits of its own.
   */
  public static String networkOf(String client) {
    return client.startsWith(CLIENT_V6) ? NETWORK_V6 + client.substring(CLIENT_V6.length(), CLIENT_V6.length() + 12) : null;
  }

  /** How many times the ordinary limits apply. */
  static int factorOf(String key) {
    return key.equals(UNKNOWN) ? 10 : key.startsWith(NETWORK_V6) ? 4 : 1;
  }

  /** 100.64.0.0/10: used inside provider networks. */
  private static boolean isShared(byte[] b) {
    return b.length == 4 && b[0] == 100 && (b[1] & 0xC0) == 64;
  }

  /** fc00::/7: private IPv6 networks. */
  private static boolean isUniqueLocal(byte[] b) {
    return b.length == 16 && (b[0] & 0xFE) == 0xFC;
  }
}
