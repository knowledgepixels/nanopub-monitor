package ch.tkuhn.nanopub.monitor;

import org.junit.jupiter.api.Test;
import ch.tkuhn.nanopub.monitor.ApprovedAccounts.Announcer;
import org.nanopub.extra.services.ApiResponse;
import org.nanopub.extra.services.ApiResponseEntry;

import java.io.IOException;
import java.io.StringReader;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the server list's ordering, its consensus labels and its discovery of test instances.
 */
class ServerListStateTest {

    private static final String REGISTRY_TYPE = "https://w3id.org/np/o/service/terms/nanopub-registry-1.0";
    private static final String QUERY_TYPE = "https://w3id.org/np/o/service/terms/nanopub-query-1.1";
    private static final String NANODASH_TYPE = "https://w3id.org/np/o/service/terms/nanodash-2.x";

    /**
     * Track registries at the given URLs.
     *
     * @param urls the registry URLs
     * @return the server list
     */
    private static ServerList registries(String... urls) {
        NanopubService[] services = new NanopubService[urls.length];
        for (int i = 0; i < urls.length; i++) {
            services[i] = TestServers.service(urls[i], REGISTRY_TYPE);
        }
        return TestServers.serverList(services);
    }

    /**
     * Report a registry's setting and trust state hash.
     *
     * @param sl      the server list
     * @param url     the registry URL
     * @param setting the setting it runs
     * @param hash    the trust state hash it reports
     * @return its server data
     */
    private static ServerData report(ServerList sl, String url, String setting, String hash) {
        ServerData sd = sl.getServerData(TestServers.service(url, REGISTRY_TYPE));
        sd.setCurrentSetting(setting);
        sd.setTrustStateHash(hash);
        return sd;
    }

    /**
     * Report a query instance's checksum and test status.
     *
     * @param sl           the server list
     * @param url          the query instance URL
     * @param checksum     the loaded-nanopub checksum it reports
     * @param testInstance whether it is a test instance
     * @return its server data
     */
    private static ServerData reportQuery(ServerList sl, String url, String checksum, boolean testInstance) {
        ServerData sd = sl.getServerData(TestServers.service(url, QUERY_TYPE));
        sd.setLoadedNanopubChecksum(checksum);
        sd.setTestInstance(testInstance);
        return sd;
    }

    /**
     * The list tracks exactly the services it was given.
     */
    @Test
    void theListTracksTheGivenServices() {
        ServerList sl = registries("https://a.example.org/", "https://b.example.org/");

        assertSame(sl, ServerList.get());
        assertEquals(2, sl.getServerCount());
        assertEquals(2, sl.getServerData().size());
        assertNull(sl.getServerData(TestServers.service("https://c.example.org/", REGISTRY_TYPE)));
    }

    /**
     * Servers are sorted by type, descending, then by IP address and then by URL.
     */
    @Test
    void serversAreSortedByTypeThenAddressThenUrl() {
        TestServers.locate("https://z.located.example.org/", TestServers.HELSINKI);
        ServerList sl = TestServers.serverList(
                TestServers.service("https://b.example.org/", REGISTRY_TYPE),
                TestServers.service("https://a.example.org/", REGISTRY_TYPE),
                TestServers.service("https://z.located.example.org/", REGISTRY_TYPE),
                TestServers.service("https://query.example.org/", QUERY_TYPE));

        List<String> order = new ArrayList<>();
        sl.getSortedServerData().forEach(sd -> order.add(sd.getServiceId()));

        assertEquals(List.of("https://z.located.example.org/", "https://a.example.org/", "https://b.example.org/",
                "https://query.example.org/"), order);
    }

    /**
     * Within a type, test instances are sorted after the others.
     */
    @Test
    void testInstancesAreSortedLastWithinTheirType() {
        ServerList sl = TestServers.serverList(
                TestServers.service("https://a.example.org/", REGISTRY_TYPE),
                TestServers.service("https://b.example.org/", REGISTRY_TYPE),
                TestServers.service("https://query.example.org/", QUERY_TYPE));
        sl.getServerData(TestServers.service("https://a.example.org/", REGISTRY_TYPE)).setTestInstance(true);

        List<String> order = new ArrayList<>();
        sl.getSortedServerData().forEach(sd -> order.add(sd.getServiceId()));

        assertEquals(List.of("https://b.example.org/", "https://a.example.org/", "https://query.example.org/"), order);
    }

    /**
     * Within a type, read-only registries are sorted after the live ones, and test instances
     * after both.
     */
    @Test
    void readOnlyRegistriesAreSortedAfterTheLiveOnes() {
        ServerList sl = registries("https://a.example.org/", "https://b.example.org/", "https://c.example.org/");
        sl.getServerData(TestServers.service("https://a.example.org/", REGISTRY_TYPE)).setTestInstance(true);
        sl.getServerData(TestServers.service("https://b.example.org/", REGISTRY_TYPE)).setReadOnly(true);

        List<String> order = new ArrayList<>();
        sl.getSortedServerData().forEach(sd -> order.add(sd.getServiceId()));

        assertEquals(List.of("https://c.example.org/", "https://b.example.org/", "https://a.example.org/"), order);
    }

    /**
     * Read-only registries have no say in the consensus of a setting and get no label, although
     * they all report the same hash, that of an empty trust state, and may name the setting of a
     * live registry. Here they would otherwise outvote the one live registry.
     */
    @Test
    void readOnlyRegistriesAreKeptOutOfTheConsensus() {
        ServerList sl = registries("https://a.example.org/", "https://b.example.org/", "https://c.example.org/");
        ServerData live = report(sl, "https://a.example.org/", "RAsetting", "hash-live");
        ServerData readOnly = report(sl, "https://b.example.org/", "RAsetting", "hash-empty");
        readOnly.setReadOnly(true);
        ServerData alsoReadOnly = report(sl, "https://c.example.org/", "RAsetting", "hash-empty");
        alsoReadOnly.setReadOnly(true);

        assertEquals("hash-live", sl.getMajorityTrustStateHashForSetting("RAsetting"));
        assertEquals("consensus", sl.getHashGroupLabel(live));
        assertNull(sl.getHashGroupLabel(readOnly));
        assertNull(sl.getHashGroupLabel(alsoReadOnly));
    }

    /**
     * A registry whose trust calculation is switched off has no say in the consensus of its
     * setting and gets no label: its hash covers the accounts it was given by hand, not the
     * trust network of the setting. Here it would otherwise tie with the one live registry.
     */
    @Test
    void registriesWithoutTrustCalculationAreKeptOutOfTheConsensus() {
        ServerList sl = registries("https://a.example.org/", "https://b.example.org/");
        ServerData live = report(sl, "https://a.example.org/", "RAsetting", "hash-live");
        ServerData noCalculation = report(sl, "https://b.example.org/", "RAsetting", "hash-of-no-accounts");
        noCalculation.setTrustCalculationEnabled(false);

        assertEquals("hash-live", sl.getMajorityTrustStateHashForSetting("RAsetting"));
        assertEquals("consensus", sl.getHashGroupLabel(live));
        assertNull(sl.getHashGroupLabel(noCalculation));
    }

    /**
     * Once such a registry calculates the trust network again, it is compared like the others.
     */
    @Test
    void aRegistryIsComparedAgainOnceItCalculatesTrust() {
        ServerList sl = registries("https://a.example.org/", "https://b.example.org/", "https://c.example.org/");
        ServerData live = report(sl, "https://a.example.org/", "RAsetting", "hash-live");
        report(sl, "https://b.example.org/", "RAsetting", "hash-live");
        ServerData other = report(sl, "https://c.example.org/", "RAsetting", "hash-other");
        other.setTrustCalculationEnabled(false);
        assertNull(sl.getHashGroupLabel(other));

        other.setTrustCalculationEnabled(true);

        assertEquals("consensus", sl.getHashGroupLabel(live));
        assertEquals("outlier", sl.getHashGroupLabel(other));
    }

    /**
     * A setting that only read-only registries name has no consensus at all.
     */
    @Test
    void aSettingOfReadOnlyRegistriesAloneHasNoConsensus() {
        ServerList sl = registries("https://a.example.org/");
        ServerData readOnly = report(sl, "https://a.example.org/", "RAsetting", "hash-empty");
        readOnly.setReadOnly(true);

        assertNull(sl.getMajorityTrustStateHashForSetting("RAsetting"));
        assertNull(sl.getHashGroupLabel(readOnly));
    }

    /**
     * Registries that compute the same trust network agree, whatever they publish about it: a
     * registry that separates the two reports a trust state hash of its own, which depends on its
     * local configuration, and a registry on an older version reports the network as its trust
     * state hash.
     */
    @Test
    void registriesWithTheSameNetworkAgreeAcrossVersionsAndConfigurations() {
        ServerList sl = registries("https://a.example.org/", "https://b.example.org/", "https://c.example.org/",
                "https://d.example.org/");
        ServerData a = report(sl, "https://a.example.org/", "RAsetting", "state-of-a");
        a.setTrustNetworkHash("network-1");
        ServerData b = report(sl, "https://b.example.org/", "RAsetting", "state-of-b");
        b.setTrustNetworkHash("network-1");
        ServerData older = report(sl, "https://c.example.org/", "RAsetting", "network-1");
        ServerData other = report(sl, "https://d.example.org/", "RAsetting", "state-of-d");
        other.setTrustNetworkHash("network-2");

        assertEquals("network-1", sl.getMajorityTrustStateHashForSetting("RAsetting"));
        assertEquals("consensus", sl.getHashGroupLabel(a));
        assertEquals("consensus", sl.getHashGroupLabel(b));
        assertEquals("consensus", sl.getHashGroupLabel(older));
        assertEquals("outlier", sl.getHashGroupLabel(other));
    }

    /**
     * Within a setting, the registry reporting a different hash from the majority is the outlier.
     */
    @Test
    void theRegistryDisagreeingWithItsSettingCohortIsTheOutlier() {
        ServerList sl = registries("https://a.example.org/", "https://b.example.org/", "https://c.example.org/",
                "https://d.example.org/");
        ServerData a = report(sl, "https://a.example.org/", "RAsetting", "hash-1");
        report(sl, "https://b.example.org/", "RAsetting", "hash-1");
        ServerData c = report(sl, "https://c.example.org/", "RAsetting", "hash-2");
        ServerData d = report(sl, "https://d.example.org/", "RAother", "hash-3");

        assertEquals("hash-1", sl.getMajorityTrustStateHashForSetting("RAsetting"));
        assertEquals("consensus", sl.getHashGroupLabel(a));
        assertEquals("outlier", sl.getHashGroupLabel(c));
        assertEquals("consensus", sl.getHashGroupLabel(d), "A registry alone in its setting agrees with itself");
    }

    /**
     * A registry without a hash, without a setting, or in an evenly split cohort gets no label.
     */
    @Test
    void aRegistryWithNothingToCompareGetsNoLabel() {
        ServerList sl = registries("https://a.example.org/", "https://b.example.org/", "https://c.example.org/",
                "https://d.example.org/");
        ServerData noHash = report(sl, "https://a.example.org/", "RAsetting", null);
        ServerData noSetting = report(sl, "https://b.example.org/", null, "hash-1");
        ServerData split = report(sl, "https://c.example.org/", "RAsplit", "hash-1");
        report(sl, "https://d.example.org/", "RAsplit", "hash-2");

        assertNull(sl.getHashGroupLabel(noHash));
        assertNull(sl.getHashGroupLabel(noSetting));
        assertNull(sl.getHashGroupLabel(split), "Two registries disagreeing have no majority");
        assertNull(sl.getMajorityTrustStateHashForSetting(null));
    }

    /**
     * Query instances are compared with the other instances of their own test cohort.
     */
    @Test
    void queryInstancesAreComparedWithinTheirTestCohort() {
        ServerList sl = TestServers.serverList(
                TestServers.service("https://q1.example.org/", QUERY_TYPE),
                TestServers.service("https://q2.example.org/", QUERY_TYPE),
                TestServers.service("https://q3.example.org/", QUERY_TYPE),
                TestServers.service("https://test.q.example.org/", QUERY_TYPE),
                TestServers.service("https://q4.example.org/", QUERY_TYPE));
        ServerData q1 = reportQuery(sl, "https://q1.example.org/", "sum-1", false);
        reportQuery(sl, "https://q2.example.org/", "sum-1", false);
        ServerData q3 = reportQuery(sl, "https://q3.example.org/", "sum-2", false);
        ServerData test = reportQuery(sl, "https://test.q.example.org/", "sum-2", true);
        ServerData unknown = reportQuery(sl, "https://q4.example.org/", null, false);

        assertEquals("sum-1", sl.getMajorityLoadedNanopubChecksum(false));
        assertEquals("consensus", sl.getHashGroupLabel(q1));
        assertEquals("outlier", sl.getHashGroupLabel(q3));
        assertEquals("consensus", sl.getHashGroupLabel(test));
        assertNull(sl.getHashGroupLabel(unknown));
    }

    /**
     * Services that report no hashes are never labelled.
     */
    @Test
    void otherServicesAreNeverLabelled() {
        ServerList sl = TestServers.serverList(TestServers.service("https://nanodash.example.org/", NANODASH_TYPE));
        ServerData nanodash = sl.getServerData(TestServers.service("https://nanodash.example.org/", NANODASH_TYPE));
        nanodash.setTrustStateHash("hash-1");

        assertNull(sl.getHashGroupLabel(nanodash));
    }

    /**
     * A confirmed test instance joins the list, and a missed candidate is not probed again soon.
     */
    @Test
    void confirmedTestInstancesJoinAndMissesWait() {
        ServerList sl = registries("https://found.example.org/", "https://missed.example.org/");
        TestServers.locate("https://test.found.example.org/", ServerIpInfo.empty);
        List<String> probed = new ArrayList<>();
        ServerList.TestInstanceProbe probe = candidate -> {
            String url = candidate.getServiceIri().stringValue();
            probed.add(url);
            return url.contains("found");
        };

        assertEquals(1, sl.addTestInstances(probe));
        assertEquals(3, sl.getServerCount());
        assertNotNull(sl.getServerData(TestServers.service("https://test.found.example.org/", REGISTRY_TYPE)));
        assertEquals(2, probed.size());

        assertEquals(0, sl.addTestInstances(probe));
        assertEquals(2, probed.size(), "Neither candidate should be probed again so soon, got " + probed);
    }

    /**
     * A Query instance's confirmed test instance joins the list under the Query type.
     */
    @Test
    void aConfirmedQueryTestInstanceJoinsAsAQueryInstance() {
        ServerList sl = TestServers.serverList(TestServers.service("https://query.example.org/", QUERY_TYPE));
        TestServers.locate("https://test.query.example.org/", ServerIpInfo.empty);
        List<NanopubService> probed = new ArrayList<>();

        assertEquals(1, sl.addTestInstances(candidate -> probed.add(candidate)));
        assertEquals(List.of(TestServers.service("https://test.query.example.org/", QUERY_TYPE)), probed);
        assertNotNull(sl.getServerData(TestServers.service("https://test.query.example.org/", QUERY_TYPE)));
    }

    /**
     * The monitor's own location is the one looked up for it.
     */
    @Test
    void theMonitorKnowsWhereItIs() {
        ServerList sl = TestServers.serverList();

        assertTrue(sl.getMonitorIpInfo().hasCoordinates());
    }

    /**
     * A refresh adds the services the source newly announces and keeps the known ones.
     */
    @Test
    void aRefreshAddsNewlyAnnouncedServices() {
        NanopubService first = TestServers.service("https://first.example.org/", REGISTRY_TYPE);
        NanopubService second = TestServers.service("https://second.example.org/", REGISTRY_TYPE);
        TestServers.serverList(first, second);
        List<NanopubService> announced = new ArrayList<>(List.of(first));
        ServerList sl = ServerList.resetTo(() -> announced);
        sl.getServerData(first).reportTestSuccess(5);

        announced.add(second);
        sl.refresh();

        assertEquals(2, sl.getServerCount());
        assertEquals("OK", sl.getServerData(first).getStatusString(), "A known service keeps its data");
    }

    /**
     * A source that fails leaves the list as it was.
     */
    @Test
    void aFailingSourceLeavesTheListAsItWas() {
        ServerList sl = registries("https://a.example.org/");
        ServerList failing = ServerList.resetTo(() -> {
            throw new IllegalStateException("registry API unreachable");
        });

        failing.refresh();

        assertEquals(0, failing.getServerCount());
        assertSame(failing, ServerList.get());
        assertNotNull(sl);
    }

    /**
     * A service that stops being announced, as when its intro is retracted, is dropped once it has
     * gone unannounced for the whole grace period, and the others keep their data.
     */
    @Test
    void aServiceUnannouncedForTheGracePeriodIsDropped() {
        NanopubService kept = TestServers.service("https://kept.example.org/", REGISTRY_TYPE);
        NanopubService retracted = TestServers.service("https://retracted.example.org/", REGISTRY_TYPE);
        TestServers.serverList(kept, retracted);
        List<NanopubService> announced = new ArrayList<>(List.of(kept, retracted));
        ServerList sl = ServerList.resetTo(() -> announced);
        sl.getServerData(kept).reportTestSuccess(5);

        announced.remove(retracted);
        sl.refresh(1000);
        sl.refresh(1000 + ServerList.DROP_UNANNOUNCED_AFTER_MS - 1);

        assertNotNull(sl.getServerData(retracted), "Still tracked within the grace period");

        sl.refresh(1000 + ServerList.DROP_UNANNOUNCED_AFTER_MS);

        assertNull(sl.getServerData(retracted));
        assertEquals(1, sl.getServerCount());
        assertEquals("OK", sl.getServerData(kept).getStatusString(), "A service still announced keeps its data");
    }

    /**
     * A service that one refresh leaves out and a later one announces again, as when a lagging
     * Query instance answers in between, is kept and starts its grace period afresh next time.
     */
    @Test
    void aServiceAnnouncedAgainWithinTheGracePeriodIsKept() {
        NanopubService a = TestServers.service("https://a.example.org/", REGISTRY_TYPE);
        NanopubService b = TestServers.service("https://b.example.org/", REGISTRY_TYPE);
        TestServers.serverList(a, b);
        List<NanopubService> announced = new ArrayList<>(List.of(a, b));
        ServerList sl = ServerList.resetTo(() -> announced);
        sl.getServerData(b).reportTestSuccess(5);
        long grace = ServerList.DROP_UNANNOUNCED_AFTER_MS;

        announced.remove(b);
        sl.refresh(1000);
        announced.add(b);
        sl.refresh(1000 + grace / 2);
        announced.remove(b);
        sl.refresh(1000 + grace);
        sl.refresh(1000 + grace + grace / 2);

        assertNotNull(sl.getServerData(b), "Missing for only half the grace period since it was last announced");
        assertEquals("OK", sl.getServerData(b).getStatusString());
    }

    /**
     * An answer that announces no services at all drops none of the known ones.
     */
    @Test
    void anEmptyAnswerDropsNothing() {
        NanopubService a = TestServers.service("https://a.example.org/", REGISTRY_TYPE);
        TestServers.serverList(a);
        List<NanopubService> announced = new ArrayList<>(List.of(a));
        ServerList sl = ServerList.resetTo(() -> announced);

        announced.clear();
        sl.refresh(1000);
        sl.refresh(1000 + 2 * ServerList.DROP_UNANNOUNCED_AFTER_MS);

        assertNotNull(sl.getServerData(a));
    }

    /**
     * A test instance, which is never announced itself, is kept while the service it mirrors is
     * announced, and dropped along with it.
     */
    @Test
    void aTestInstanceIsKeptExactlyAsLongAsTheServiceItMirrors() {
        NanopubService mirrored = TestServers.service("https://mirrored.example.org/", REGISTRY_TYPE);
        NanopubService other = TestServers.service("https://other.example.org/", QUERY_TYPE);
        NanopubService test = TestServers.service("https://test.mirrored.example.org/", REGISTRY_TYPE);
        TestServers.serverList(mirrored, other);
        TestServers.locate("https://test.mirrored.example.org/", ServerIpInfo.empty);
        TestServers.locate("https://test.other.example.org/", ServerIpInfo.empty);
        List<NanopubService> announced = new ArrayList<>(List.of(mirrored, other));
        ServerList sl = ServerList.resetTo(() -> announced);
        sl.addTestInstances(candidate -> candidate.equals(test));
        long grace = ServerList.DROP_UNANNOUNCED_AFTER_MS;

        sl.refresh(1000);
        sl.refresh(1000 + grace);

        assertNotNull(sl.getServerData(test), "Its service is still announced");

        announced.remove(mirrored);
        sl.refresh(1000 + grace);
        sl.refresh(1000 + 2 * grace);

        assertNull(sl.getServerData(mirrored));
        assertNull(sl.getServerData(test));
        assertEquals(1, sl.getServerCount());
    }

    /**
     * Each row of the services query becomes a service of its type.
     */
    @Test
    void eachRowOfTheServicesQueryBecomesAService() {
        ApiResponse resp = new ApiResponse();
        ApiResponseEntry entry = new ApiResponseEntry();
        entry.add("service", "https://registry.example.org/");
        entry.add("serviceType", REGISTRY_TYPE);
        resp.add(entry);

        assertEquals(List.of(TestServers.service("https://registry.example.org/", REGISTRY_TYPE)),
                ServerList.toServices(resp));
    }

    /**
     * Build a row of the services query.
     *
     * @param service     the "service" column, or null to leave it out
     * @param serviceType the "serviceType" column, or null to leave it out
     * @return the row
     */
    private static ApiResponseEntry row(String service, String serviceType) {
        ApiResponseEntry entry = new ApiResponseEntry();
        if (service != null) {
            entry.add("service", service);
        }
        if (serviceType != null) {
            entry.add("serviceType", serviceType);
        }
        return entry;
    }

    /**
     * Anybody can publish a nanopublication that announces a service, so a row that does not
     * describe a service at an HTTP(S) URL is left out, and the rows around it are still read.
     */
    @Test
    void rowsThatDescribeNoHttpServiceAreLeftOut() {
        ApiResponse resp = new ApiResponse();
        resp.add(row("https://first.example.org/", REGISTRY_TYPE));
        resp.add(row("https://not-an-iri-type.example.org/", "x"));
        resp.add(row("https://script-type.example.org/", "javascript:void(0)"));
        resp.add(row("https://urn-type.example.org/", "urn:example:type"));
        resp.add(row("https://no-type.example.org/", null));
        resp.add(row(null, REGISTRY_TYPE));
        resp.add(row("x", REGISTRY_TYPE));
        resp.add(row("javascript:void(0)", REGISTRY_TYPE));
        resp.add(row("ftp://files.example.org/", REGISTRY_TYPE));
        resp.add(row("file:///etc/passwd", REGISTRY_TYPE));
        resp.add(row("urn:example:service", REGISTRY_TYPE));
        resp.add(row("http:///no-host", REGISTRY_TYPE));
        resp.add(row("https://not a url.example.org/", REGISTRY_TYPE));
        resp.add(row("https://user:secret@credentials.example.org/", REGISTRY_TYPE));
        resp.add(row("https://long.example.org/" + "a".repeat(ServerList.MAX_IRI_LENGTH), REGISTRY_TYPE));
        resp.add(row("https://long-type.example.org/", REGISTRY_TYPE + "a".repeat(ServerList.MAX_IRI_LENGTH)));
        resp.add(row("http://last.example.org:8080/query/", QUERY_TYPE));

        assertEquals(List.of(TestServers.service("https://first.example.org/", REGISTRY_TYPE),
                TestServers.service("http://last.example.org:8080/query/", QUERY_TYPE)), ServerList.toServices(resp));
    }

    /**
     * An IRI of exactly the longest accepted length is still a service.
     */
    @Test
    void anIriOfTheLongestAcceptedLengthIsAccepted() {
        String url = "https://long.example.org/";
        String longest = url + "a".repeat(ServerList.MAX_IRI_LENGTH - url.length());

        assertEquals(TestServers.service(longest, REGISTRY_TYPE), ServerList.toService(longest, REGISTRY_TYPE));
    }

    /**
     * The list takes on no more than its limit of services, and a service it already tracks is
     * not pushed out by any number of newly announced ones.
     */
    @Test
    void theListTracksNoMoreThanItsLimitOfServices() {
        NanopubService known = TestServers.service("https://known.example.org/", REGISTRY_TYPE);
        List<NanopubService> announced = new ArrayList<>(List.of(known));
        NanopubService[] flood = new NanopubService[ServerList.MAX_SERVICES + 20];
        for (int i = 0; i < flood.length; i++) {
            flood[i] = TestServers.service("https://flood" + i + ".example.org/", REGISTRY_TYPE);
        }
        TestServers.serverList(flood);
        ServerList sl = ServerList.resetTo(() -> announced);
        sl.getServerData(known).reportTestSuccess(5);

        announced.clear();
        announced.addAll(List.of(flood));
        announced.add(known);
        sl.refresh(1000);

        assertEquals(ServerList.MAX_SERVICES, sl.getServerCount());
        assertEquals("OK", sl.getServerData(known).getStatusString(), "A known service keeps its place and its data");
        assertEquals(0, sl.addTestInstances(candidate -> true), "A full list takes on no test instances either");
        assertEquals(ServerList.MAX_SERVICES, sl.getServerCount());
    }

    /**
     * When a service is dropped, the location of its host is forgotten, and those of the hosts
     * still monitored and of the monitor itself are kept.
     */
    @Test
    void theLocationOfADroppedServicesHostIsForgotten() {
        TestServers.locate("https://kept.located.example.org/", TestServers.HELSINKI);
        TestServers.locate("https://dropped.located.example.org/", TestServers.HELSINKI);
        NanopubService kept = TestServers.service("https://kept.located.example.org/", REGISTRY_TYPE);
        NanopubService dropped = TestServers.service("https://dropped.located.example.org/", REGISTRY_TYPE);
        TestServers.serverList(kept, dropped);
        List<NanopubService> announced = new ArrayList<>(List.of(kept, dropped));
        ServerList sl = ServerList.resetTo(() -> announced);
        assertSame(TestServers.HELSINKI, ServerData.knownIpInfo("dropped.located.example.org"));

        announced.remove(dropped);
        sl.refresh(1000);
        sl.refresh(1000 + ServerList.DROP_UNANNOUNCED_AFTER_MS);

        assertSame(ServerIpInfo.empty, ServerData.knownIpInfo("dropped.located.example.org"));
        assertSame(TestServers.HELSINKI, sl.getServerData(kept).getIpInfo());
        assertSame(TestServers.ZURICH, sl.getMonitorIpInfo());
    }

    /**
     * One pass starts no further probe for a test instance once its time is up, and the passes
     * after it get to the candidates it left out.
     */
    @Test
    void discoveryLeavesCandidatesToLaterPassesOnceItsTimeIsUp() {
        ServerList sl = registries("https://slow-a.example.org/", "https://slow-b.example.org/", "https://slow-c.example.org/");
        List<String> probed = new ArrayList<>();
        ServerList.TestInstanceProbe slowProbe = candidate -> {
            probed.add(candidate.getServiceIri().stringValue());
            try {
                Thread.sleep(20);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return false;
        };

        sl.addTestInstances(slowProbe, 1);

        assertEquals(1, probed.size(), "The first probe used up the time, got " + probed);

        sl.addTestInstances(slowProbe, 1);
        sl.addTestInstances(slowProbe, 1);
        sl.addTestInstances(slowProbe, 1);

        assertEquals(3, probed.size(), "Each candidate is probed once, got " + probed);
        assertEquals(3, probed.stream().distinct().count());
    }

    /**
     * A candidate that stops being one, as its service is dropped, is no longer remembered as
     * probed: it is probed right away should its service be announced again.
     */
    @Test
    void aFormerCandidateIsNotRememberedAsProbed() {
        NanopubService a = TestServers.service("https://former-a.example.org/", REGISTRY_TYPE);
        NanopubService b = TestServers.service("https://former-b.example.org/", REGISTRY_TYPE);
        TestServers.serverList(a, b);
        List<NanopubService> announced = new ArrayList<>(List.of(a, b));
        ServerList sl = ServerList.resetTo(() -> announced);
        List<String> probed = new ArrayList<>();
        ServerList.TestInstanceProbe probe = candidate -> {
            probed.add(candidate.getServiceIri().stringValue());
            return false;
        };
        sl.addTestInstances(probe);
        assertEquals(2, probed.size());

        announced.remove(a);
        sl.refresh(1000);
        sl.refresh(1000 + ServerList.DROP_UNANNOUNCED_AFTER_MS);
        sl.addTestInstances(probe);
        assertEquals(2, probed.size(), "The remaining candidate was probed just now");

        announced.add(a);
        sl.refresh(1000 + ServerList.DROP_UNANNOUNCED_AFTER_MS + 1);
        sl.addTestInstances(probe);

        assertEquals(List.of("https://test.former-a.example.org/"), probed.subList(2, probed.size()));
    }

    private static final String ADA = "https://orcid.org/0000-0000-0000-0001";
    private static final String ALAN = "https://orcid.org/0000-0000-0000-0002";

    /**
     * The approved accounts of Ada, with the key "key-of-ada", and of Alan, with "key-of-alan".
     *
     * @return the accounts
     */
    private static ApprovedAccounts adaAndAlan() {
        try {
            return ApprovedAccounts.parse(new StringReader("["
                    + "{\"agent\":\"" + ADA + "\",\"pubkey\":\"" + ApprovedAccounts.hashOf("key-of-ada")
                    + "\",\"status\":\"loaded\",\"name\":\"Ada Lovelace\"},"
                    + "{\"agent\":\"" + ALAN + "\",\"pubkey\":\"" + ApprovedAccounts.hashOf("key-of-alan")
                    + "\",\"status\":\"loaded\"}]"));
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * Build a row of the services query, signed with the given key.
     *
     * @param service     the "service" column
     * @param serviceType the "serviceType" column
     * @param pubkey      the "pubkey" column, or null to leave it out
     * @return the row
     */
    private static ApiResponseEntry row(String service, String serviceType, String pubkey) {
        ApiResponseEntry entry = row(service, serviceType);
        if (pubkey != null) {
            entry.add("pubkey", pubkey);
        }
        return entry;
    }

    /**
     * Anybody can publish a nanopublication that announces a service, so only the services that
     * an approved account announces are kept, each with who announces it.
     */
    @Test
    void onlyServicesOfApprovedAccountsAreKept() {
        ApiResponse resp = new ApiResponse();
        resp.add(row("https://registry.example.org/", REGISTRY_TYPE, "key-of-ada"));
        resp.add(row("https://other.example.org/", REGISTRY_TYPE, "key-of-nobody"));
        resp.add(row("https://unsigned.example.org/", REGISTRY_TYPE, null));
        resp.add(row("https://query.example.org/", QUERY_TYPE, "key-of-alan"));

        Map<NanopubService, List<Announcer>> services = ServerList.toAnnouncedServices(resp, adaAndAlan());

        assertEquals(List.of(TestServers.service("https://registry.example.org/", REGISTRY_TYPE),
                TestServers.service("https://query.example.org/", QUERY_TYPE)), List.copyOf(services.keySet()));
        assertEquals(List.of(new Announcer(ADA, "Ada Lovelace")),
                services.get(TestServers.service("https://registry.example.org/", REGISTRY_TYPE)));
        assertEquals(List.of(new Announcer(ALAN, null)),
                services.get(TestServers.service("https://query.example.org/", QUERY_TYPE)));
    }

    /**
     * A service that several nanopublications announce is kept if one of them counts, and is
     * announced by those that count alone.
     */
    @Test
    void aServiceIsAnnouncedByItsApprovedAnnouncersAlone() {
        ApiResponse resp = new ApiResponse();
        resp.add(row("https://registry.example.org/", REGISTRY_TYPE, "key-of-nobody"));
        resp.add(row("https://registry.example.org/", REGISTRY_TYPE, "key-of-alan"));
        resp.add(row("https://registry.example.org/", REGISTRY_TYPE, "key-of-ada"));
        resp.add(row("https://registry.example.org/", REGISTRY_TYPE, "key-of-ada"));

        Map<NanopubService, List<Announcer>> services = ServerList.toAnnouncedServices(resp, adaAndAlan());

        assertEquals(List.of(new Announcer(ADA, "Ada Lovelace"), new Announcer(ALAN, null)),
                services.get(TestServers.service("https://registry.example.org/", REGISTRY_TYPE)),
                "Each announcer once, in the order of their IRIs");
    }

    /**
     * A service is a URL together with a type, so an approved announcement of a URL under one
     * type does not let in what somebody else announces at that URL under another type.
     */
    @Test
    void anAnnouncementCountsForItsOwnTypeOnly() {
        ApiResponse resp = new ApiResponse();
        resp.add(row("https://query.example.org/", QUERY_TYPE, "key-of-ada"));
        resp.add(row("https://query.example.org/", REGISTRY_TYPE, "key-of-nobody"));

        Map<NanopubService, List<Announcer>> services = ServerList.toAnnouncedServices(resp, adaAndAlan());

        assertEquals(List.of(TestServers.service("https://query.example.org/", QUERY_TYPE)), List.copyOf(services.keySet()));
    }

    /**
     * A row that describes no service at an HTTP(S) URL is left out whoever signed it.
     */
    @Test
    void anApprovedAccountCannotAnnounceWhatIsNoService() {
        ApiResponse resp = new ApiResponse();
        resp.add(row("javascript:void(0)", REGISTRY_TYPE, "key-of-ada"));
        resp.add(row("https://user:secret@credentials.example.org/", REGISTRY_TYPE, "key-of-ada"));

        assertTrue(ServerList.toAnnouncedServices(resp, adaAndAlan()).isEmpty());
    }

    /**
     * A source that says who announces its services, which a test can change between refreshes.
     */
    private static final class AnnouncingSource implements ServerList.ServiceSource {

        private final Map<NanopubService, List<Announcer>> announced = new LinkedHashMap<>();

        @Override
        public List<NanopubService> fetchServices() {
            return new ArrayList<>(announced.keySet());
        }

        @Override
        public List<Announcer> announcersOf(NanopubService service) {
            return announced.getOrDefault(service, List.of());
        }
    }

    /**
     * The list knows who announces each service, as of the latest refresh.
     */
    @Test
    void theListKnowsWhoAnnouncesAService() {
        NanopubService registry = TestServers.service("https://registry.example.org/", REGISTRY_TYPE);
        TestServers.serverList(registry);
        AnnouncingSource source = new AnnouncingSource();
        source.announced.put(registry, List.of(new Announcer(ADA, "Ada Lovelace")));
        ServerList sl = ServerList.resetTo(source);

        assertEquals(List.of(new Announcer(ADA, "Ada Lovelace")), sl.getAnnouncers(registry));

        source.announced.put(registry, List.of(new Announcer(ALAN, null)));
        sl.refresh();

        assertEquals(List.of(new Announcer(ALAN, null)), sl.getAnnouncers(registry));
    }

    /**
     * A source that does not check who announces a service names nobody.
     */
    @Test
    void aSourceThatChecksNoAnnouncersNamesNone() {
        NanopubService registry = TestServers.service("https://registry.example.org/", REGISTRY_TYPE);
        ServerList sl = TestServers.serverList(registry);

        assertTrue(sl.getAnnouncers(registry).isEmpty());
    }

    /**
     * A test instance is not announced itself, so it is announced by whoever announces the
     * service it mirrors.
     */
    @Test
    void aTestInstanceHasTheAnnouncersOfTheServiceItMirrors() {
        NanopubService registry = TestServers.service("https://registry.example.org/", REGISTRY_TYPE);
        NanopubService nanodash = TestServers.service("https://registry.example.org/", NANODASH_TYPE);
        NanopubService otherRegistry = TestServers.service("https://other.example.org/", REGISTRY_TYPE);
        NanopubService test = TestServers.service("https://test.registry.example.org/", REGISTRY_TYPE);
        TestServers.serverList(registry, nanodash, otherRegistry, test);
        AnnouncingSource source = new AnnouncingSource();
        source.announced.put(registry, List.of(new Announcer(ADA, "Ada Lovelace")));
        source.announced.put(nanodash, List.of(new Announcer(ALAN, null)));
        source.announced.put(otherRegistry, List.of(new Announcer(ALAN, null)));
        ServerList sl = ServerList.resetTo(source);
        sl.addTestInstances(candidate -> candidate.equals(test));

        assertNotNull(sl.getServerData(test));
        assertEquals(List.of(new Announcer(ADA, "Ada Lovelace")), sl.getAnnouncers(test),
                "Those of the registry it mirrors, and not those of another kind of service at that URL");
    }

    /**
     * A service whose announcer is no longer approved is no longer announced, and drops off the
     * list like any other that is not.
     */
    @Test
    void aServiceWhoseAnnouncerIsNoLongerApprovedDropsOff() {
        NanopubService kept = TestServers.service("https://kept.example.org/", REGISTRY_TYPE);
        NanopubService gone = TestServers.service("https://gone.example.org/", REGISTRY_TYPE);
        TestServers.serverList(kept, gone);
        AnnouncingSource source = new AnnouncingSource();
        source.announced.put(kept, List.of(new Announcer(ADA, "Ada Lovelace")));
        source.announced.put(gone, List.of(new Announcer(ALAN, null)));
        ServerList sl = ServerList.resetTo(source);
        long start = System.currentTimeMillis();

        source.announced.remove(gone);
        sl.refresh(start);
        assertNotNull(sl.getServerData(gone), "Not at once: one refresh may miss a service");
        sl.refresh(start + ServerList.DROP_UNANNOUNCED_AFTER_MS);

        assertNull(sl.getServerData(gone));
        assertTrue(sl.getAnnouncers(gone).isEmpty());
        assertEquals(List.of(new Announcer(ADA, "Ada Lovelace")), sl.getAnnouncers(kept));
    }

}
