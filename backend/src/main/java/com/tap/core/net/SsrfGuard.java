package com.tap.core.net;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Validates destinations of user-configured HTTP actions so they cannot reach the
 * platform's own network: loopback, private ranges, link-local (including the
 * 169.254.169.254 cloud metadata endpoint), carrier-grade NAT, multicast and IPv6
 * unique-local addresses are all refused. Every redirect hop must be validated again.
 *
 * <p>Known limitation: the HTTP client resolves the host again after this check, so a
 * DNS-rebinding attacker could in theory answer differently the second time. Closing
 * that gap needs a client that connects to the already-validated address; see
 * documentation/architecture/security.md.
 */
public final class SsrfGuard {

    @FunctionalInterface
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    public static final class BlockedDestinationException extends RuntimeException {
        public BlockedDestinationException(String message) {
            super(message);
        }
    }

    private static final Set<String> BLOCKED_HOSTS = Set.of(
            "localhost", "metadata.google.internal", "metadata", "instance-data", "kubernetes.default");

    private final Resolver resolver;
    private final boolean allowPrivateNetworks;
    private final Set<Integer> blockedPorts;

    public SsrfGuard(Resolver resolver, boolean allowPrivateNetworks, Set<Integer> blockedPorts) {
        this.resolver = resolver;
        this.allowPrivateNetworks = allowPrivateNetworks;
        this.blockedPorts = blockedPorts;
    }

    public static SsrfGuard strict() {
        return new SsrfGuard(InetAddress::getAllByName, false, Set.of(22, 23, 25, 2375, 2376, 5432, 5672, 6379, 9092, 15672));
    }

    /** Returns the validated URI or throws {@link BlockedDestinationException}. */
    public URI validate(String url) {
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            throw new BlockedDestinationException("Invalid URL");
        }
        return validate(uri);
    }

    public URI validate(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new BlockedDestinationException("Only http and https URLs are allowed");
        }
        if (uri.getUserInfo() != null) {
            throw new BlockedDestinationException("Credentials in the URL are not allowed; use an integration connection");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new BlockedDestinationException("URL has no host");
        }
        host = host.toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        int port = uri.getPort();
        if (port != -1 && blockedPorts.contains(port)) {
            throw new BlockedDestinationException("Port " + port + " is not allowed");
        }
        if (allowPrivateNetworks) {
            return uri;
        }
        if (BLOCKED_HOSTS.contains(host) || host.endsWith(".localhost") || host.endsWith(".internal")
                || host.endsWith(".local")) {
            throw new BlockedDestinationException("Host is not allowed: " + host);
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException e) {
            throw new BlockedDestinationException("Host could not be resolved: " + host);
        }
        if (addresses == null || addresses.length == 0) {
            throw new BlockedDestinationException("Host could not be resolved: " + host);
        }
        for (InetAddress address : addresses) {
            if (isInternal(address)) {
                throw new BlockedDestinationException("Destination resolves to a private or reserved address");
            }
        }
        return uri;
    }

    public static boolean isInternal(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet4Address) {
            int first = b[0] & 0xff;
            int second = b[1] & 0xff;
            return first == 0                                   // 0.0.0.0/8
                    || first == 127
                    || (first == 100 && second >= 64 && second <= 127)  // 100.64.0.0/10 CGNAT
                    || (first == 169 && second == 254)          // link-local / metadata
                    || (first == 192 && second == 0 && (b[2] & 0xff) == 0) // 192.0.0.0/24
                    || (first == 198 && (second == 18 || second == 19))    // benchmarking
                    || first >= 224;                            // multicast + reserved
        }
        if (address instanceof Inet6Address) {
            int first = b[0] & 0xff;
            if ((first & 0xfe) == 0xfc) {                       // fc00::/7 unique local
                return true;
            }
            if (first == 0xfe && (b[1] & 0xc0) == 0x80) {        // fe80::/10
                return true;
            }
            if (isIpv4Mapped(b)) {
                try {
                    InetAddress v4 = InetAddress.getByAddress(new byte[]{b[12], b[13], b[14], b[15]});
                    return isInternal(v4);
                } catch (UnknownHostException e) {
                    return true;
                }
            }
            return first == 0x00 && allZeroPrefix(b);           // ::/96 and similar
        }
        return true;
    }

    private static boolean isIpv4Mapped(byte[] b) {
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
    }

    private static boolean allZeroPrefix(byte[] b) {
        for (int i = 0; i < 12; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    public static List<String> describeBlockedRanges() {
        return List.of("127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16",
                "100.64.0.0/10", "0.0.0.0/8", "224.0.0.0/3", "::1", "fc00::/7", "fe80::/10");
    }
}
