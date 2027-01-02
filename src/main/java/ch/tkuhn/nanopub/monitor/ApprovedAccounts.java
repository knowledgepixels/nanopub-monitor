package ch.tkuhn.nanopub.monitor;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.nanopub.extra.server.NanopubServerUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The accounts the network approves: which agent each approved public key belongs to, as a
 * registry publishes it in its account list. The monitor lists a service only if the
 * nanopublication that announces it is signed with one of these keys.
 * <p>
 * An account is an agent together with one of the agent's public keys. A registry approves it
 * when the trust network of its setting leads to the agent's introduction of that key.
 */
final class ApprovedAccounts {

    private static final Logger logger = LoggerFactory.getLogger(ApprovedAccounts.class);

    /**
     * An agent who announces a service.
     *
     * @param agent the agent's IRI
     * @param name  the agent's name as the registry knows it, or null
     */
    record Announcer(String agent, String name) implements Serializable {

        /**
         * @return the name, or the last part of the IRI for an agent the registry has no name for
         */
        String label() {
            if (name != null && !name.isBlank()) {
                return name;
            }
            return agent.replaceFirst("^.*[/#]([^/#]+)/?$", "$1");
        }
    }

    /**
     * The account statuses that stand for an approved account: it is loaded, loaded as far as
     * its quota allows, or approved and waiting to be loaded. An account a registry lists as
     * 'contested' is claimed by more than one agent, and one it lists as 'skipped' is not
     * served by it, so neither counts.
     */
    private static final Set<String> APPROVED_STATUSES = Set.of("loaded", "capped", "toLoad", "approved");

    /**
     * How long an account list is used before it is fetched again. A newly approved key
     * therefore takes up to this long to count, and a list that a registry published in the
     * middle of an update is replaced well before {@link ServerList#DROP_UNANNOUNCED_AFTER_MS}
     * have passed.
     */
    static final long REFRESH_INTERVAL_MS = 3 * 60 * 1000;

    /**
     * How long to wait after a failed fetch before the next one.
     */
    static final long RETRY_INTERVAL_MS = 30 * 1000;

    /**
     * How much of an account list is read at most. An account takes about 400 bytes, so this
     * leaves room for around a hundred thousand of them.
     */
    static final int MAX_BODY_BYTES = 40 * 1024 * 1024;

    /**
     * How long an agent IRI or name may be; an account with a longer IRI is left out, and a
     * longer name is cut off.
     */
    static final int MAX_VALUE_LENGTH = 500;

    private final Map<String, List<Announcer>> byPubkeyHash;

    private ApprovedAccounts(Map<String, List<Announcer>> byPubkeyHash) {
        this.byPubkeyHash = byPubkeyHash;
    }

    /**
     * Read the approved accounts out of a registry's account list: a JSON array of accounts,
     * each with its 'agent', the hash of its 'pubkey' and its 'status'.
     *
     * @param json the account list
     * @return the approved accounts in it
     * @throws IOException if the list cannot be read or is no array of accounts
     */
    static ApprovedAccounts parse(Reader json) throws IOException {
        JsonElement root;
        try {
            root = JsonParser.parseReader(new JsonReader(json));
        } catch (RuntimeException ex) {
            throw new IOException("The account list is not valid JSON", ex);
        }
        if (!root.isJsonArray()) {
            throw new IOException("The account list is not a JSON array");
        }
        JsonArray entries = root.getAsJsonArray();
        // The names first: a registry lists the name with some of an agent's accounts only.
        Map<String, String> names = new HashMap<>();
        for (JsonElement e : entries) {
            if (!isApproved(e)) {
                continue;
            }
            String name = string(e.getAsJsonObject(), "name");
            if (name != null && !name.isBlank()) {
                names.putIfAbsent(string(e.getAsJsonObject(), "agent"), cut(name.trim()));
            }
        }
        Map<String, Map<String, Announcer>> accounts = new HashMap<>();
        for (JsonElement e : entries) {
            if (!isApproved(e)) {
                continue;
            }
            String agent = string(e.getAsJsonObject(), "agent");
            String pubkeyHash = string(e.getAsJsonObject(), "pubkey");
            // Sorted by agent, so that a key with several agents names them in a stable order.
            accounts.computeIfAbsent(pubkeyHash, k -> new TreeMap<>())
                    .put(agent, new Announcer(agent, names.get(agent)));
        }
        Map<String, List<Announcer>> byPubkeyHash = new HashMap<>();
        for (Map.Entry<String, Map<String, Announcer>> entry : accounts.entrySet()) {
            byPubkeyHash.put(entry.getKey(), List.copyOf(entry.getValue().values()));
        }
        return new ApprovedAccounts(byPubkeyHash);
    }

    /**
     * Whether an entry of the account list is an approved account of a named agent. The list
     * starts with an entry that stands for the setting itself, with "$" in place of both the
     * agent and the key, which is no account.
     */
    private static boolean isApproved(JsonElement entry) {
        if (!entry.isJsonObject()) {
            return false;
        }
        JsonObject account = entry.getAsJsonObject();
        String agent = string(account, "agent");
        String pubkeyHash = string(account, "pubkey");
        String status = string(account, "status");
        if (agent == null || pubkeyHash == null || status == null) {
            return false;
        }
        if (!pubkeyHash.matches("[0-9a-f]{64}") || agent.length() > MAX_VALUE_LENGTH) {
            return false;
        }
        if (!agent.startsWith("https://") && !agent.startsWith("http://")) {
            return false;
        }
        return APPROVED_STATUSES.contains(status);
    }

    private static String string(JsonObject object, String field) {
        JsonElement value = object.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            return null;
        }
        return value.getAsString();
    }

    private static String cut(String value) {
        return value.length() > MAX_VALUE_LENGTH ? value.substring(0, MAX_VALUE_LENGTH) : value;
    }

    /**
     * Get the agents a public key is approved for.
     *
     * @param pubkey the public key as a nanopublication's signature states it, or null
     * @return the agents, in the order of their IRIs; empty if the key belongs to no approved
     * account. More than one only where a registry approves the same key for several agents.
     */
    List<Announcer> announcersOf(String pubkey) {
        if (pubkey == null || pubkey.isEmpty()) {
            return List.of();
        }
        return byPubkeyHash.getOrDefault(hashOf(pubkey), List.of());
    }

    /**
     * @return the number of approved public keys
     */
    int size() {
        return byPubkeyHash.size();
    }

    /**
     * The hash a registry identifies a public key by: the SHA-256 of the key as a nanopublication's
     * signature states it, in lower-case hexadecimal digits.
     *
     * @param pubkey the public key
     * @return its hash
     */
    static String hashOf(String pubkey) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(pubkey.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * Where the account list comes from. Implemented by a request to a registry outside of tests.
     */
    @FunctionalInterface
    interface Source {

        /**
         * @return the approved accounts as published right now
         * @throws Exception if they cannot be fetched
         */
        ApprovedAccounts fetch() throws Exception;
    }

    private static volatile Source source = ApprovedAccounts::fetchFromRegistries;
    private static volatile ApprovedAccounts current;
    private static volatile long fetchedAt;
    private static volatile long triedAt;

    /**
     * Take the accounts from the given source from now on, and forget the ones known.
     *
     * @param newSource where every later fetch gets the accounts from
     */
    static synchronized void resetTo(Source newSource) {
        source = newSource;
        current = null;
        fetchedAt = 0;
        triedAt = 0;
    }

    /**
     * Take the accounts from the registries again, as outside of tests, and forget the ones known.
     */
    static void resetToRegistries() {
        resetTo(ApprovedAccounts::fetchFromRegistries);
    }

    /**
     * Get the approved accounts, fetched again if the ones known are older than
     * {@link #REFRESH_INTERVAL_MS}. If they cannot be fetched, the ones known stay in use: a
     * registry that is out of reach for a while should not empty the monitor's list.
     *
     * @param now the current time, in milliseconds since the epoch
     * @return the approved accounts
     * @throws IOException if none have been fetched so far
     */
    static synchronized ApprovedAccounts get(long now) throws IOException {
        boolean due = current == null || now - fetchedAt >= REFRESH_INTERVAL_MS;
        if (due && (triedAt == 0 || now - triedAt >= RETRY_INTERVAL_MS)) {
            triedAt = now;
            try {
                ApprovedAccounts fetched = source.fetch();
                if (fetched.size() == 0) {
                    // A registry without a trust state, or one caught in the middle of an update.
                    throw new IOException("The account list names no approved account");
                }
                if (current == null || current.size() != fetched.size()) {
                    logger.info("Fetched the account list: {} approved public keys", fetched.size());
                }
                current = fetched;
                fetchedAt = now;
            } catch (Exception ex) {
                if (current == null) {
                    logger.error("Could not fetch the account list", ex);
                } else {
                    logger.warn("Could not fetch the account list; using the one of {} minutes ago: {}",
                            (now - fetchedAt) / 60000, ex.toString());
                }
            }
        }
        if (current == null) {
            throw new IOException("No account list has been fetched yet");
        }
        return current;
    }

    /**
     * The registries to ask for the account list: those named with nanopub-java's
     * {@code NANOPUB_REGISTRY_INSTANCES} (or the system property of the same meaning), and
     * otherwise the bootstrap registries of the setting that nanopub-java ships with. Never the
     * registries the network announces, which are what the account list is there to check.
     *
     * @return the registry URLs
     */
    static List<String> registryUrls() {
        List<String> configured = NanopubServerUtils.getRegistryInstancesOverride();
        return configured != null ? configured : NanopubServerUtils.getBootstrapServerList();
    }

    /**
     * Fetch the account list from the first of the registries that answers with one, starting
     * with a different registry each time.
     */
    private static ApprovedAccounts fetchFromRegistries() throws IOException {
        List<String> urls = new ArrayList<>(registryUrls());
        if (urls.isEmpty()) {
            throw new IOException("No registry is configured to fetch the account list from");
        }
        Collections.rotate(urls, (int) (System.nanoTime() % urls.size()));
        IOException last = null;
        try (CloseableHttpClient client = ServerScanner.newHttpClient(
                ServerScanner.configuredResolver(MonitorConf.get().probePrivateAddresses()))) {
            for (String url : urls) {
                try {
                    return fetchFrom(client, url, MAX_BODY_BYTES);
                } catch (IOException | RuntimeException ex) {
                    logger.debug("Could not fetch the account list from {}: {}", url, ex.toString());
                    last = new IOException("Could not fetch the account list from " + url, ex);
                }
            }
        }
        throw last;
    }

    /**
     * Fetch the account list of one registry.
     *
     * @param client      the HTTP client to ask with
     * @param registryUrl the registry's URL
     * @param maxBytes    how much of the answer to read at most
     * @return the approved accounts in the list
     * @throws IOException if the registry does not answer with an account list of that size
     */
    static ApprovedAccounts fetchFrom(CloseableHttpClient client, String registryUrl, long maxBytes) throws IOException {
        String url = registryUrl + (registryUrl.endsWith("/") ? "" : "/") + "list.json";
        HttpGet get = new HttpGet(url);
        get.setHeader("Accept", "application/json");
        HttpResponse resp = client.execute(get);
        try {
            int status = resp.getStatusLine().getStatusCode();
            if (status != 200 || resp.getEntity() == null) {
                throw new IOException("HTTP " + status);
            }
            try (Reader reader = new InputStreamReader(new Limited(resp.getEntity().getContent(), maxBytes), StandardCharsets.UTF_8)) {
                return parse(reader);
            }
        } finally {
            // Drops the connection, so that a body that was not read to its end is not read on.
            get.abort();
        }
    }

    /**
     * A body that fails once more than the given number of bytes have been read from it.
     */
    private static final class Limited extends FilterInputStream {

        private final long maxBytes;
        private long count;

        Limited(InputStream in, long maxBytes) {
            super(in);
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                count(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                count(n);
            }
            return n;
        }

        private void count(long n) throws IOException {
            count += n;
            if (count > maxBytes) {
                throw new IOException("The account list is larger than " + maxBytes + " bytes");
            }
        }

        @Override
        public void close() {
            // Closed by dropping the connection; see fetchFrom().
        }
    }

}
