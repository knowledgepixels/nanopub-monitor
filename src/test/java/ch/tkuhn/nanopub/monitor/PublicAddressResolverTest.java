package ch.tkuhn.nanopub.monitor;

import org.apache.http.conn.DnsResolver;
import org.junit.jupiter.api.Test;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks which hosts the scanner agrees to connect to. Addresses are given as literals and names
 * are resolved by a stand-in, so nothing here asks a name server.
 */
class PublicAddressResolverTest {

    /**
     * Read an IP address literal.
     *
     * @param literal the address
     * @return the address
     */
    private static InetAddress address(String literal) {
        try {
            return InetAddress.getByName(literal);
        } catch (UnknownHostException ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    private final List<String> resolved = new ArrayList<>();

    /**
     * Build a resolver on top of a stand-in for name resolution.
     *
     * @param names the addresses each known name resolves to
     * @return the resolver
     */
    private PublicAddressResolver resolverKnowing(Map<String, List<String>> names) {
        DnsResolver standIn = host -> {
            resolved.add(host);
            if (!names.containsKey(host)) {
                throw new UnknownHostException(host);
            }
            return names.get(host).stream().map(PublicAddressResolverTest::address).toArray(InetAddress[]::new);
        };
        return new PublicAddressResolver(standIn);
    }

    /**
     * Addresses on the public internet are accepted, including those next to the private ranges.
     */
    @Test
    void publicAddressesAreAccepted() {
        for (String literal : List.of("8.8.8.8", "142.132.146.213", "11.0.0.1", "172.15.255.255", "172.32.0.1",
                "192.167.1.1", "192.169.1.1", "100.63.255.255", "100.128.0.1", "169.253.1.1", "198.17.1.1",
                "198.20.1.1", "223.255.255.255", "2001:4860:4860::8888", "2a01:4f8::1", "64:ff9b::808:808")) {
            assertTrue(PublicAddressResolver.isPublic(address(literal)), literal);
        }
    }

    /**
     * Loopback, private, link-local, shared, multicast, unspecified and reserved IPv4 addresses
     * are refused.
     */
    @Test
    void internalIpv4AddressesAreRefused() {
        for (String literal : List.of("127.0.0.1", "127.1.2.3", "10.0.0.1", "10.255.255.255", "172.16.0.1",
                "172.31.255.255", "192.168.0.1", "192.168.255.255", "169.254.1.1", "100.64.0.1",
                "100.127.255.255", "0.0.0.0", "0.1.2.3", "198.18.0.1", "198.19.255.255", "224.0.0.1",
                "239.255.255.255", "240.0.0.1", "255.255.255.255")) {
            assertFalse(PublicAddressResolver.isPublic(address(literal)), literal);
        }
    }

    /**
     * Loopback, link-local, site-local, unique-local, multicast and unspecified IPv6 addresses
     * are refused.
     */
    @Test
    void internalIpv6AddressesAreRefused() {
        for (String literal : List.of("::1", "::", "fe80::1", "fec0::1", "fc00::1", "fd12:3456:789a::1", "ff02::1")) {
            assertFalse(PublicAddressResolver.isPublic(address(literal)), literal);
        }
    }

    /**
     * An IPv6 address that stands for an IPv4 address is judged by that address.
     */
    @Test
    void ipv6AddressesCarryingAnInternalIpv4AddressAreRefused() {
        assertInstanceOf(Inet4Address.class, address("::ffff:10.0.0.1"), "Java reads a mapped address as IPv4");
        for (String literal : List.of("::ffff:10.0.0.1", "::ffff:127.0.0.1", "::10.0.0.1", "::127.0.0.1",
                "64:ff9b::a00:1", "64:ff9b::7f00:1", "64:ff9b::c0a8:101")) {
            assertFalse(PublicAddressResolver.isPublic(address(literal)), literal);
        }
    }

    /**
     * A name that resolves to public addresses is resolved to exactly those.
     *
     * @throws UnknownHostException if the name is refused
     */
    @Test
    void aPublicNameResolvesToItsAddresses() throws UnknownHostException {
        PublicAddressResolver resolver = resolverKnowing(Map.of("registry.example.org", List.of("8.8.8.8", "2001:4860:4860::8888")));

        assertArrayEquals(new InetAddress[]{address("8.8.8.8"), address("2001:4860:4860::8888")},
                resolver.resolve("registry.example.org"));
    }

    /**
     * A public name that points at an internal address is refused, even if it has a public
     * address as well.
     */
    @Test
    void aPublicNamePointingAtAnInternalAddressIsRefused() {
        PublicAddressResolver resolver = resolverKnowing(Map.of(
                "internal.example.org", List.of("10.0.0.5"),
                "linklocal.example.org", List.of("169.254.1.1"),
                "both.example.org", List.of("8.8.8.8", "172.17.0.2"),
                "v6.example.org", List.of("fd00::5")));

        for (String host : List.of("internal.example.org", "linklocal.example.org", "both.example.org", "v6.example.org")) {
            UnknownHostException ex = assertThrows(UnknownHostException.class, () -> resolver.resolve(host), host);
            assertTrue(ex.getMessage().contains("not a public address"), ex.getMessage());
        }
    }

    /**
     * A name without a dot is refused without being resolved: such names only mean something
     * on the local network.
     */
    @Test
    void singleLabelNamesAreRefusedUnresolved() {
        PublicAddressResolver resolver = resolverKnowing(Map.of("rdf4j", List.of("8.8.8.8"), "loki.", List.of("8.8.8.8")));

        for (String host : List.of("localhost", "rdf4j", "loki.", "2130706433", "")) {
            assertThrows(UnknownHostException.class, () -> resolver.resolve(host), host);
        }
        assertEquals(List.of(), resolved);
    }

    /**
     * An unknown name stays unknown.
     */
    @Test
    void anUnknownNameIsUnknown() {
        assertThrows(UnknownHostException.class, () -> resolverKnowing(Map.of()).resolve("nowhere.example.org"));
        assertEquals(List.of("nowhere.example.org"), resolved);
    }

    /**
     * The scanner's own resolver refuses internal addresses given as literals, in any spelling.
     */
    @Test
    void theScannersResolverRefusesInternalAddressLiterals() {
        for (String host : List.of("127.0.0.1", "10.0.0.5", "192.168.1.1", "169.254.1.1", "0.0.0.0",
                "[::1]", "[fd00::5]", "[::ffff:127.0.0.1]")) {
            assertThrows(UnknownHostException.class, () -> PublicAddressResolver.INSTANCE.resolve(host), host);
        }
    }

}
