package ch.tkuhn.nanopub.monitor;

import org.junit.jupiter.api.Test;
import ch.tkuhn.nanopub.monitor.ApprovedAccounts.Announcer;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the JSON status export read by the nanopub-router.
 */
class JsonStatusTest {

    private static final String QUERY_TYPE = "https://w3id.org/np/o/service/terms/nanopub-query-1.1";

    /**
     * Get the entries of the servers in a status.
     *
     * @param status the status
     * @return the server entries
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> servers(Map<String, Object> status) {
        return (List<Map<String, Object>>) status.get("servers");
    }

    /**
     * The status names the monitor's version and when it was generated.
     */
    @Test
    void theStatusNamesTheMonitorAndItsTime() {
        Map<String, Object> status = JsonStatus.statusOf(TestServers.serverList());

        assertEquals(MonitorVersion.get(), status.get("monitorVersion"));
        assertNotNull(status.get("generatedAt"));
        assertTrue(servers(status).isEmpty());
    }

    /**
     * The status tells when the last scan finished, which is how old its statuses are: the time
     * it was generated at is always now.
     */
    @Test
    void theStatusTellsWhenTheLastScanFinished() {
        ServerList sl = TestServers.serverList();
        assertTrue(JsonStatus.statusOf(sl).containsKey("lastScanCompletedAt"), "Present even before any scan");
        ServerScanner scanner = new ServerScanner();
        Instant before = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        // A cycle over an empty list, which requests nothing.
        scanner.run(LoggerFactory.getLogger(JsonStatusTest.class));
        scanner.shutdown();
        Map<String, Object> status = JsonStatus.statusOf(sl);

        Instant lastScan = Instant.parse((String) status.get("lastScanCompletedAt"));
        assertFalse(lastScan.isBefore(before), lastScan + " is before " + before);
        assertFalse(lastScan.isAfter(Instant.parse((String) status.get("generatedAt"))));
        assertEquals(List.of("monitorVersion", "generatedAt", "lastScanCompletedAt", "approvedAnnouncersOnly", "servers"),
                List.copyOf(status.keySet()), "The fields there were stay as they were");
    }

    /**
     * A registry is described with both of its hashes: the one it is compared by, and the key
     * of the trust state it currently publishes.
     */
    @Test
    void aRegistryIsDescribedWithBothHashes() {
        NanopubService service = TestServers.service("https://registry.example.org/",
                "https://w3id.org/np/o/service/terms/nanopub-registry-1.0");
        ServerList sl = TestServers.serverList(service);
        ServerData sd = sl.getServerData(service);
        sd.setCurrentSetting("RAsetting");
        sd.setTrustStateHash("state-1");
        sd.setTrustNetworkHash("network-1");

        Map<String, Object> entry = servers(JsonStatus.statusOf(sl)).get(0);

        assertEquals("state-1", entry.get("trustStateHash"));
        assertEquals("network-1", entry.get("trustNetworkHash"));
        assertEquals("consensus", entry.get("hashGroup"));
    }

    /**
     * A live registry is described as neither read-only nor a directory, with no stores.
     */
    @Test
    void aLiveRegistryIsDescribedAsSuch() {
        NanopubService service = TestServers.service("https://registry.example.org/",
                "https://w3id.org/np/o/service/terms/nanopub-registry-1.0");
        ServerList sl = TestServers.serverList(service);

        Map<String, Object> entry = servers(JsonStatus.statusOf(sl)).get(0);

        assertEquals(false, entry.get("readOnly"));
        assertEquals(false, entry.get("directory"));
        assertTrue(entry.containsKey("storeCount"));
        assertNull(entry.get("storeCount"));
        assertNull(entry.get("unavailableStoreCount"));
        assertTrue(entry.containsKey("nanopubCountSum"));
        assertNull(entry.get("nanopubCountSum"));
    }

    /**
     * A directory is described as read-only, with its stores and without a hash group, whatever
     * setting and hash it might report.
     */
    @Test
    void aDirectoryIsDescribedWithItsStores() {
        NanopubService service = TestServers.service("https://registry.example.org/",
                "https://w3id.org/np/o/service/terms/nanopub-registry-1.0");
        ServerList sl = TestServers.serverList(service);
        ServerData sd = sl.getServerData(service);
        sd.setReadOnly(true);
        sd.setDirectory(true);
        sd.setStoreCounts(3, 1, 150000L);
        sd.setNanopubCount(110000L);
        sd.setCurrentSetting("RAsetting");
        sd.setTrustStateHash("hash-empty");
        sd.reportTestSuccess(10);
        sd.reportDegraded();

        Map<String, Object> entry = servers(JsonStatus.statusOf(sl)).get(0);

        assertEquals(true, entry.get("readOnly"));
        assertEquals(true, entry.get("directory"));
        assertEquals(3, entry.get("storeCount"));
        assertEquals(1, entry.get("unavailableStoreCount"));
        assertEquals(110000L, entry.get("nanopubCount"));
        assertEquals(150000L, entry.get("nanopubCountSum"));
        assertEquals("DEGRADED", entry.get("status"));
        assertNull(entry.get("hashGroup"));
    }

    /**
     * A tested query instance is described with what it reported.
     */
    @Test
    void aTestedQueryInstanceIsDescribed() {
        TestServers.locate("https://query.helsinki.example.org/", TestServers.HELSINKI);
        NanopubService service = TestServers.service("https://query.helsinki.example.org/", QUERY_TYPE);
        ServerList sl = TestServers.serverList(service);
        ServerData sd = sl.getServerData(service);
        sd.setVersion("1.9.0");
        sd.setLoadedNanopubChecksum("sum-1");
        sd.setNanopubCount(900L);
        sd.updateSyncHealth(1000L, 5L);
        sd.reportTestSuccess(40);

        Map<String, Object> entry = servers(JsonStatus.statusOf(sl)).get(0);

        assertEquals("https://query.helsinki.example.org/", entry.get("url"));
        assertEquals(QUERY_TYPE, entry.get("type"));
        assertEquals("nanopub-query-1.1", entry.get("typeLabel"));
        assertEquals("1.9.0", entry.get("version"));
        assertEquals(false, entry.get("testInstance"));
        assertEquals("OK", entry.get("status"));
        assertEquals("consensus", entry.get("hashGroup"));
        assertEquals("sum-1", entry.get("loadedNanopubChecksum"));
        assertEquals(900L, entry.get("nanopubCount"));
        assertEquals(1000L, entry.get("registryNanopubCount"));
        assertEquals(100L, entry.get("syncLag"));
        assertEquals(5L, entry.get("loaderAgeSeconds"));
        assertEquals(1.0f, entry.get("okRatio"));
        assertEquals(40, entry.get("respTimeMs"));
        assertEquals(sd.getDistanceInKm(), entry.get("distanceKm"));
        assertEquals(sd.getLastSeenDate().toInstant().toString(), entry.get("lastSeenOk"));
        assertEquals("192.0.2.20", entry.get("ip"));
        assertEquals("Europe", entry.get("region"));
        assertEquals("Finland", entry.get("country"));
        assertEquals("Helsinki", entry.get("city"));
    }

    /**
     * A service never seen OK has no last-seen time.
     */
    @Test
    void aServiceNeverSeenOkHasNoLastSeenTime() {
        ServerList sl = TestServers.serverList(TestServers.service("https://query.example.org/", QUERY_TYPE));

        Map<String, Object> entry = servers(JsonStatus.statusOf(sl)).get(0);

        assertNull(entry.get("lastSeenOk"));
        assertNull(entry.get("okRatio"));
    }

    /**
     * The singleton serves the status as a resource.
     */
    @Test
    void theSingletonServesTheStatus() {
        TestServers.serverList(TestServers.service("https://query.example.org/", QUERY_TYPE));

        assertSame(JsonStatus.instance(), JsonStatus.instance());
        assertNotNull(JsonStatus.instance().get());
    }

    /**
     * The status says who announces each server, for a consumer that trusts some announcers
     * more than others, and whether the monitor checks announcers at all.
     */
    @Test
    void theStatusSaysWhoAnnouncesAServer() {
        NanopubService announced = TestServers.service("https://query.example.org/", QUERY_TYPE);
        NanopubService unchecked = TestServers.service("https://other.example.org/", QUERY_TYPE);
        TestServers.serverList(announced, unchecked);
        ServerList sl = ServerList.resetTo(new ServerList.ServiceSource() {
            @Override
            public List<NanopubService> fetchServices() {
                return List.of(announced, unchecked);
            }

            @Override
            public List<Announcer> announcersOf(NanopubService service) {
                return service.equals(announced)
                        ? List.of(new Announcer("https://orcid.org/0000-0000-0000-0001", "Ada Lovelace"),
                        new Announcer("https://orcid.org/0000-0000-0000-0002", null)) : List.of();
            }
        });

        Map<String, Object> status = JsonStatus.statusOf(sl);

        assertEquals(MonitorConf.get().approvedAnnouncersOnly(), status.get("approvedAnnouncersOnly"));
        for (Map<String, Object> server : servers(status)) {
            List<String> expected = "https://query.example.org/".equals(server.get("url"))
                    ? List.of("https://orcid.org/0000-0000-0000-0001", "https://orcid.org/0000-0000-0000-0002") : List.of();
            assertEquals(expected, server.get("announcedBy"), "For " + server.get("url"));
        }
        assertEquals(2, servers(status).size());
    }

    /**
     * The status says whether a registry calculates its trust network, which a consumer needs
     * to tell which registries have a say in the consensus.
     */
    @Test
    void theStatusSaysWhetherARegistryCalculatesTrust() {
        NanopubService service = TestServers.service("https://registry.example.org/",
                "https://w3id.org/np/o/service/terms/nanopub-registry-1.0");
        ServerList sl = TestServers.serverList(service);

        assertEquals(true, servers(JsonStatus.statusOf(sl)).get(0).get("trustCalculation"));

        sl.getServerData(service).setTrustCalculationEnabled(false);

        assertEquals(false, servers(JsonStatus.statusOf(sl)).get(0).get("trustCalculation"));
    }

}
