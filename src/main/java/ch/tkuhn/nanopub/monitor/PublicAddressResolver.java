package ch.tkuhn.nanopub.monitor;

import org.apache.http.conn.DnsResolver;
import org.apache.http.impl.conn.SystemDefaultDnsResolver;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Resolves the hosts the scanner probes, and refuses those that are not on the public internet.
 * <p>
 * The services to probe are announced in nanopublications, which anybody can publish, so a
 * monitor of the public network only sends its requests to public addresses. The HTTP client
 * connects to exactly the addresses returned here, so the addresses that are checked are the
 * ones that are connected to.
 */
final class PublicAddressResolver implements DnsResolver {

    /**
     * The resolver the scanner uses, on top of the system's name resolution.
     */
    static final PublicAddressResolver INSTANCE = new PublicAddressResolver(SystemDefaultDnsResolver.INSTANCE);

    private final DnsResolver resolver;

    /**
     * @param resolver how to resolve a host name; the system's name resolution outside of tests
     */
    PublicAddressResolver(DnsResolver resolver) {
        this.resolver = resolver;
    }

    /**
     * Resolve a host to its addresses, all of which have to be public.
     *
     * @param host the host name or IP address of a URL to probe
     * @return the addresses to connect to
     * @throws UnknownHostException if the host cannot be resolved, is a single-label name, or
     *                              resolves to an address that is not public
     */
    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        if (isSingleLabel(host)) {
            // Names like "localhost" or "rdf4j" only mean something on the local network.
            throw new UnknownHostException("Refusing to probe '" + host + "': not a fully qualified host name");
        }
        InetAddress[] addresses = resolver.resolve(host);
        for (InetAddress address : addresses) {
            if (!isPublic(address)) {
                // Refused as a whole: the client would otherwise go on to the next address.
                throw new UnknownHostException("Refusing to probe '" + host + "': "
                        + address.getHostAddress() + " is not a public address");
            }
        }
        return addresses;
    }

    /**
     * Whether a host is a name without a dot, such as "localhost" or the name of a container.
     * An IPv6 address has no dots either, and is left for {@link #isPublic} to judge.
     *
     * @param host the host name or IP address
     * @return true if it is a single-label name, or empty
     */
    static boolean isSingleLabel(String host) {
        if (host.contains(":")) {
            return false;
        }
        String name = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        return !name.contains(".");
    }

    /**
     * Whether an address is one of the public internet: not loopback, private (10/8, 172.16/12,
     * 192.168/16), link-local, shared (100.64/10), unique-local, multicast, unspecified or
     * otherwise reserved.
     *
     * @param address the address a host resolves to
     * @return true if the scanner may connect to it
     */
    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet6Address) {
            if ((b[0] & 0xfe) == 0xfc) {
                return false; // fc00::/7, unique-local
            }
            // Addresses that carry an IPv4 address are judged by it: the deprecated
            // IPv4-compatible ones (::a.b.c.d) and the NAT64 prefix 64:ff9b::/96. IPv4-mapped
            // ones (::ffff:a.b.c.d) never get here, as Java turns them into IPv4 addresses.
            if (hasPrefix(b, new int[12]) || hasPrefix(b, new int[]{0x00, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0})) {
                return isPublicIpv4(b[12] & 0xff, b[13] & 0xff);
            }
            return true;
        }
        return isPublicIpv4(b[0] & 0xff, b[1] & 0xff);
    }

    /**
     * Whether an IPv4 address is public, going by its first two bytes.
     */
    private static boolean isPublicIpv4(int first, int second) {
        return !(first == 0 // 0/8, "this network"
                || first == 10 // 10/8, private
                || first == 127 // 127/8, loopback
                || (first == 100 && (second & 0xc0) == 64) // 100.64/10, shared (carrier-grade NAT)
                || (first == 169 && second == 254) // 169.254/16, link-local
                || (first == 172 && (second & 0xf0) == 16) // 172.16/12, private
                || (first == 192 && second == 168) // 192.168/16, private
                || (first == 198 && (second & 0xfe) == 18) // 198.18/15, benchmarking
                || first >= 224); // 224/4 multicast, 240/4 reserved and broadcast
    }

    private static boolean hasPrefix(byte[] address, int[] prefix) {
        for (int i = 0; i < prefix.length; i++) {
            if ((address[i] & 0xff) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

}
