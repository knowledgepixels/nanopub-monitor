package ch.tkuhn.nanopub.monitor;

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.util.Values;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link NanopubTotal}: what the monitored services hold, added up.
 */
class NanopubTotalTest {

    private static final IRI REGISTRY = Values.iri("https://w3id.org/np/o/service/terms/nanopub-registry-1.0");
    private static final IRI REGISTRY_NEXT = Values.iri("https://w3id.org/np/o/service/terms/nanopub-registry-1.1");
    private static final IRI QUERY = Values.iri("https://w3id.org/np/o/service/terms/nanopub-query-1.1");
    private static final IRI LEGACY = NanopubService.NANOPUB_SERVER_TYPE_IRI;

    private static ServerData counted(String url, IRI type, Long count) {
        ServerData d = TestServers.serverData(url, type);
        d.setNanopubCount(count);
        return d;
    }

    private static ServerData directory(String url, Map<String, Long> stores) {
        ServerData d = counted(url, REGISTRY, stores.values().stream().max(Long::compare).orElse(null));
        d.setReadOnly(true);
        d.setDirectory(true);
        d.setStoreNanopubCounts(stores);
        return d;
    }

    private static ServerData readOnly(String url, String checksum, long count) {
        ServerData d = counted(url, REGISTRY, count);
        d.setReadOnly(true);
        d.setStoreChecksum(checksum);
        return d;
    }

    /**
     * Nothing is added up while no service reports a count.
     */
    @Test
    void thereIsNoTotalWithoutCounts() {
        assertNull(NanopubTotal.of(List.of()));
        assertNull(NanopubTotal.of(List.of(counted("https://a.example.org/", REGISTRY, null))));
    }

    /**
     * Live registries copy one another and count once, by the largest count among them, however
     * they announce themselves; their test instances and the query services are left out.
     */
    @Test
    void liveRegistriesCountOnce() {
        ServerData test = counted("https://test.a.example.org/", REGISTRY, 900L);
        test.setTestInstance(true);
        NanopubTotal total = NanopubTotal.of(List.of(
                counted("https://a.example.org/", REGISTRY, 1000L),
                counted("https://b.example.org/", REGISTRY, 1003L),
                counted("https://b.example.org/", REGISTRY_NEXT, 1003L),
                counted("https://c.example.org/", REGISTRY, null),
                test,
                counted("https://query.example.org/", QUERY, 5000L)));

        assertEquals(new NanopubTotal(1003L, 1003L), total);
        assertFalse(total.mightIncludeDuplicates());
    }

    /**
     * The legacy nanopub servers count once too, apart from the registries: they might hold the
     * same nanopublications, so only the larger is sure to be unique.
     */
    @Test
    void legacyServersCountOnceApartFromRegistries() {
        NanopubTotal total = NanopubTotal.of(List.of(
                counted("https://a.example.org/", REGISTRY, 1000L),
                counted("https://np.example.org/", LEGACY, 20000L),
                counted("https://np.example.com/", LEGACY, 19999L)));

        assertEquals(new NanopubTotal(21000L, 20000L), total);
        assertTrue(total.mightIncludeDuplicates());
    }

    /**
     * A store counts once, however many directories and read-only registries serve it; stores with
     * different content each count.
     */
    @Test
    void identicalStoresCountOnce() {
        NanopubTotal total = NanopubTotal.of(List.of(
                counted("https://a.example.org/", REGISTRY, 1000L),
                directory("https://stores.example.org/", Map.of("checksum-big", 5000L, "checksum-small", 70L)),
                directory("https://stores.example.com/", Map.of("checksum-big", 5000L)),
                readOnly("https://small.example.org/", "checksum-small", 70L),
                readOnly("https://other.example.org/", "checksum-other", 300L),
                readOnly("https://unknown.example.org/", null, 5L)));

        assertEquals(new NanopubTotal(1000L + 5000L + 70L + 300L + 5L, 5000L), total);
    }

    /**
     * A directory counts by its stores, not by its own count, which is that of its largest store.
     */
    @Test
    void aDirectoryCountsByItsStoresOnly() {
        ServerData d = directory("https://stores.example.org/", Map.of());
        d.setNanopubCount(5000L);

        assertNull(NanopubTotal.of(List.of(d)));
    }

}
