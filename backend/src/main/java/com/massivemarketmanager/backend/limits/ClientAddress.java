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
   * one set of limits, ten times as high: a mistake in the proxy must neither switch the limits off
   * nor stop everybody at once.
   */
  public static final String UNKNOWN = "unknown";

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
    return parsed instanceof Inet6Address ? HexFormat.of().formatHex(bytes, 0, 8) : parsed.getHostAddress();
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
