package ch.tkuhn.nanopub.monitor;

import ch.tkuhn.nanopub.monitor.ApprovedAccounts.Announcer;
import com.sun.net.httpserver.HttpServer;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.conn.SystemDefaultDnsResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.nanopub.extra.server.NanopubServerUtils;

import java.io.IOException;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Checks which accounts of a registry's account list count as approved, and how the list is
 * fetched and kept.
 */
class ApprovedAccountsTest {

    private static final String ADA = "https://orcid.org/0000-0000-0000-0001";
    private static final String ALAN = "https://orcid.org/0000-0000-0000-0002";

    private static final String ADA_KEY = "key-of-ada";
    private static final String ALAN_KEY = "key-of-alan";
    private static final String SHARED_KEY = "key-of-both";
    private static final String OTHER_KEY = "key-of-nobody";

    @AfterEach
    void fetchFromTheRegistriesAgain() {
        ApprovedAccounts.resetToRegistries();
    }

    /**
     * Write one account as a registry's account list has it.
     *
     * @param agent  the agent IRI
     * @param key    the public key, which the list names by its hash
     * @param status the account status
     * @param name   the agent's name, or null to leave it out
     * @return the JSON object
     */
    private static String account(String agent, String key, String status, String name) {
        return "{\"agent\":\"" + agent + "\",\"pubkey\":\"" + ApprovedAccounts.hashOf(key) + "\",\"depth\":2,"
                + "\"status\":\"" + status + "\"" + (name == null ? "" : ",\"name\":\"" + name + "\"") + "}";
    }

    private static ApprovedAccounts parse(String... accounts) throws IOException {
        return ApprovedAccounts.parse(new StringReader("[" + String.join(",", accounts) + "]"));
    }

    /**
     * A registry names a key by the SHA-256 of the key as the signature states it.
     */
    @Test
    void aKeyIsNamedByItsSha256() {
        assertEquals("2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae", ApprovedAccounts.hashOf("foo"));
    }

    /**
     * A loaded account is approved, and is found by the key itself.
     */
    @Test
    void aLoadedAccountIsApproved() throws IOException {
        ApprovedAccounts accounts = parse(account(ADA, ADA_KEY, "loaded", "Ada Lovelace"));

        assertEquals(List.of(new Announcer(ADA, "Ada Lovelace")), accounts.announcersOf(ADA_KEY));
        assertEquals(1, accounts.size());
    }

    /**
     * An account that is approved but not loaded in full, or not loaded yet, counts as well.
     */
    @Test
    void anApprovedAccountThatIsNotLoadedInFullCounts() throws IOException {
        ApprovedAccounts accounts = parse(account(ADA, ADA_KEY, "capped", null), account(ALAN, ALAN_KEY, "toLoad", null),
                account(ADA, SHARED_KEY, "approved", null));

        assertEquals(3, accounts.size());
    }

    /**
     * A key that belongs to no account is approved for nobody, and neither is no key at all.
     */
    @Test
    void anUnknownKeyIsApprovedForNobody() throws IOException {
        ApprovedAccounts accounts = parse(account(ADA, ADA_KEY, "loaded", null));

        assertTrue(accounts.announcersOf(OTHER_KEY).isEmpty());
        assertTrue(accounts.announcersOf(null).isEmpty());
        assertTrue(accounts.announcersOf("").isEmpty());
    }

    /**
     * An account that several agents claim, or that the registry does not serve, is not
     * approved, and neither is the entry that stands for the setting.
     */
    @Test
    void contestedAndSkippedAccountsDoNotCount() throws IOException {
        ApprovedAccounts accounts = parse(
                "{\"pubkey\":\"$\",\"agent\":\"$\",\"depth\":0,\"status\":\"loaded\"}",
                account(ADA, SHARED_KEY, "contested", "Ada Lovelace"),
                account(ALAN, SHARED_KEY, "contested", "Alan Turing"),
                account(ALAN, ALAN_KEY, "skipped", "Alan Turing"),
                account(ADA, OTHER_KEY, "some-later-status", null));

        assertEquals(0, accounts.size());
        assertTrue(accounts.announcersOf(SHARED_KEY).isEmpty());
        assertTrue(accounts.announcersOf(ALAN_KEY).isEmpty());
        assertTrue(accounts.announcersOf("$").isEmpty());
    }

    /**
     * Entries that are no accounts are left out, and the accounts around them are still read.
     */
    @Test
    void entriesThatAreNoAccountsAreLeftOut() throws IOException {
        ApprovedAccounts accounts = parse(
                "\"text\"", "17", "null", "[]", "{}",
                "{\"agent\":\"" + ADA + "\",\"status\":\"loaded\"}",
                "{\"agent\":\"" + ADA + "\",\"pubkey\":\"not-a-hash\",\"status\":\"loaded\"}",
                "{\"agent\":\"" + ADA + "\",\"pubkey\":17,\"status\":\"loaded\"}",
                "{\"agent\":\"urn:example:agent\",\"pubkey\":\"" + ApprovedAccounts.hashOf(OTHER_KEY) + "\",\"status\":\"loaded\"}",
                "{\"agent\":\"https://example.org/" + "a".repeat(ApprovedAccounts.MAX_VALUE_LENGTH) + "\",\"pubkey\":\""
                        + ApprovedAccounts.hashOf(OTHER_KEY) + "\",\"status\":\"loaded\"}",
                account(ADA, ADA_KEY, "loaded", null));

        assertEquals(1, accounts.size());
        assertEquals(List.of(new Announcer(ADA, null)), accounts.announcersOf(ADA_KEY));
    }

    /**
     * A registry gives the name with some of an agent's accounts only, so the name of one
     * approved account serves for the agent's others. A name on an account that is not approved
     * is not used.
     */
    @Test
    void anAgentsNameServesForAllItsAccounts() throws IOException {
        ApprovedAccounts accounts = parse(
                account(ADA, ADA_KEY, "loaded", null),
                account(ADA, SHARED_KEY, "loaded", "Ada Lovelace"),
                account(ALAN, ALAN_KEY, "loaded", null),
                account(ALAN, OTHER_KEY, "skipped", "Not Approved"));

        assertEquals("Ada Lovelace", accounts.announcersOf(ADA_KEY).getFirst().name());
        assertEquals(null, accounts.announcersOf(ALAN_KEY).getFirst().name());
    }

    /**
     * A key that is approved for several agents names them all, in the order of their IRIs.
     */
    @Test
    void aKeyOfSeveralAgentsNamesThemInAStableOrder() throws IOException {
        ApprovedAccounts accounts = parse(account(ALAN, SHARED_KEY, "loaded", null), account(ADA, SHARED_KEY, "loaded", null));

        assertEquals(List.of(new Announcer(ADA, null), new Announcer(ALAN, null)), accounts.announcersOf(SHARED_KEY));
    }

    /**
     * An agent is shown by name, or by the last part of the IRI where the registry has no name.
     */
    @Test
    void anAgentWithoutANameIsShownByTheEndOfItsIri() {
        assertEquals("Ada Lovelace", new Announcer(ADA, "Ada Lovelace").label());
        assertEquals("0000-0000-0000-0001", new Announcer(ADA, null).label());
        assertEquals("0000-0000-0000-0001", new Announcer(ADA, "  ").label());
        assertEquals("some-bot", new Announcer("https://w3id.org/np/RA123/some-bot", null).label());
    }

    /**
     * An answer that is no JSON array is not an account list.
     */
    @Test
    void anAnswerThatIsNoArrayIsNoAccountList() {
        assertThrows(IOException.class, () -> ApprovedAccounts.parse(new StringReader("{\"accounts\":[]}")));
        assertThrows(IOException.class, () -> ApprovedAccounts.parse(new StringReader("<html>Not Found</html>")));
        assertThrows(IOException.class, () -> ApprovedAccounts.parse(new StringReader("[{\"agent\":")));
    }

    /**
     * The accounts are fetched once and then used until they are due again.
     */
    @Test
    void theAccountsAreKeptUntilTheyAreDue() throws IOException {
        AtomicInteger fetches = new AtomicInteger();
        ApprovedAccounts.resetTo(() -> {
            fetches.incrementAndGet();
            return parse(account(ADA, ADA_KEY, "loaded", null));
        });

        ApprovedAccounts first = ApprovedAccounts.get(1_000_000);
        assertSame(first, ApprovedAccounts.get(1_000_000 + ApprovedAccounts.REFRESH_INTERVAL_MS - 1));
        assertEquals(1, fetches.get());

        ApprovedAccounts.get(1_000_000 + ApprovedAccounts.REFRESH_INTERVAL_MS);
        assertEquals(2, fetches.get());
    }

    /**
     * Without any account list there is nothing to check an announcement against, which is an
     * error and not the same as no approved accounts.
     */
    @Test
    void withoutAnAccountListThereAreNoAccountsToGet() {
        ApprovedAccounts.resetTo(() -> {
            throw new IOException("unreachable");
        });

        assertThrows(IOException.class, () -> ApprovedAccounts.get(1_000_000));
    }

    /**
     * A fetch that fails leaves the accounts known in use, and is tried again soon.
     */
    @Test
    void aFailedFetchKeepsTheAccountsKnown() throws IOException {
        AtomicInteger fetches = new AtomicInteger();
        ApprovedAccounts.resetTo(() -> {
            if (fetches.incrementAndGet() == 2) {
                throw new IOException("unreachable");
            }
            return parse(account(ADA, ADA_KEY, fetches.get() == 1 ? "loaded" : "capped", null),
                    account(ALAN, ALAN_KEY, "loaded", null));
        });
        ApprovedAccounts first = ApprovedAccounts.get(1_000_000);
        long due = 1_000_000 + ApprovedAccounts.REFRESH_INTERVAL_MS;

        assertSame(first, ApprovedAccounts.get(due), "The failed fetch changes nothing");
        assertSame(first, ApprovedAccounts.get(due + ApprovedAccounts.RETRY_INTERVAL_MS - 1));
        assertEquals(2, fetches.get(), "Not tried again right away");

        ApprovedAccounts later = ApprovedAccounts.get(due + ApprovedAccounts.RETRY_INTERVAL_MS);
        assertEquals(3, fetches.get());
        assertFalse(later == first);
    }

    /**
     * A list without a single approved account is what a registry shows while it has no trust
     * state, so it does not replace the accounts known.
     */
    @Test
    void aListWithoutApprovedAccountsReplacesNothing() throws IOException {
        AtomicInteger fetches = new AtomicInteger();
        ApprovedAccounts.resetTo(() -> fetches.incrementAndGet() == 1
                ? parse(account(ADA, ADA_KEY, "loaded", null)) : parse());
        ApprovedAccounts first = ApprovedAccounts.get(1_000_000);

        assertSame(first, ApprovedAccounts.get(1_000_000 + ApprovedAccounts.REFRESH_INTERVAL_MS));
        assertEquals(2, fetches.get());
    }

    /**
     * The account list is asked of the bootstrap registries of the default setting, never of
     * the registries the network announces.
     */
    @Test
    void theAccountListComesFromTheBootstrapRegistries() {
        assumeTrue(NanopubServerUtils.getRegistryInstancesOverride() == null, "Registries are configured here");

        assertEquals(NanopubServerUtils.getBootstrapServerList(), ApprovedAccounts.registryUrls());
        assertFalse(ApprovedAccounts.registryUrls().isEmpty());
    }

    /**
     * Run a registry that answers requests for its account list as given.
     *
     * @param status the HTTP status
     * @param body   the body
     * @return the server, started
     */
    private static HttpServer registry(int status, String body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/list.json", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static String urlOf(HttpServer server) {
        return "http://" + server.getAddress().getAddress().getHostAddress() + ":" + server.getAddress().getPort() + "/";
    }

    /**
     * The account list is the registry's 'list.json'.
     */
    @Test
    void theAccountListIsFetchedFromARegistry() throws IOException {
        HttpServer server = registry(200, "[" + account(ADA, ADA_KEY, "loaded", "Ada Lovelace") + "]");
        try (CloseableHttpClient client = ServerScanner.newHttpClient(SystemDefaultDnsResolver.INSTANCE)) {
            ApprovedAccounts accounts = ApprovedAccounts.fetchFrom(client, urlOf(server), ApprovedAccounts.MAX_BODY_BYTES);

            assertEquals(List.of(new Announcer(ADA, "Ada Lovelace")), accounts.announcersOf(ADA_KEY));
            // A registry URL without the slash at its end works as well.
            String withoutSlash = urlOf(server).replaceFirst("/$", "");
            assertEquals(1, ApprovedAccounts.fetchFrom(client, withoutSlash, ApprovedAccounts.MAX_BODY_BYTES).size());
        } finally {
            server.stop(0);
        }
    }

    /**
     * A registry that answers with an error has no account list to give.
     */
    @Test
    void anErrorAnswerIsNoAccountList() throws IOException {
        HttpServer server = registry(503, "[" + account(ADA, ADA_KEY, "loaded", null) + "]");
        try (CloseableHttpClient client = ServerScanner.newHttpClient(SystemDefaultDnsResolver.INSTANCE)) {
            assertThrows(IOException.class,
                    () -> ApprovedAccounts.fetchFrom(client, urlOf(server), ApprovedAccounts.MAX_BODY_BYTES));
        } finally {
            server.stop(0);
        }
    }

    /**
     * An account list is read up to a limit and no further.
     */
    @Test
    void anAccountListLargerThanTheLimitIsNotRead() throws IOException {
        String list = "[" + account(ADA, ADA_KEY, "loaded", null) + "," + account(ALAN, ALAN_KEY, "loaded", null) + "]";
        HttpServer server = registry(200, list);
        try (CloseableHttpClient client = ServerScanner.newHttpClient(SystemDefaultDnsResolver.INSTANCE)) {
            assertThrows(IOException.class, () -> ApprovedAccounts.fetchFrom(client, urlOf(server), list.length() - 1));
            assertEquals(2, ApprovedAccounts.fetchFrom(client, urlOf(server), list.length()).size());
        } finally {
            server.stop(0);
        }
    }

}
