package ch.tkuhn.nanopub.monitor;

import org.apache.wicket.markup.html.list.ListView;
import org.apache.wicket.util.tester.WicketTester;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Renders the monitor page and its exports in the real application, with the scanner daemon off.
 */
class MonitorPageTest {

    private static final String REGISTRY_TYPE = "https://w3id.org/np/o/service/terms/nanopub-registry-1.0";
    private static final String REGISTRY_NEXT_TYPE = "https://w3id.org/np/o/service/terms/nanopub-registry-1.1";
    private static final String QUERY_TYPE = "https://w3id.org/np/o/service/terms/nanopub-query-1.1";

    private static final String REGISTRY_ROWS = "tablecontainer:sections:0:rows:";
    private static final String QUERY_ROWS = "tablecontainer:sections:1:rows:";

    private WicketTester tester;

    /**
     * Start the application with the scanner daemon off and an empty server list.
     */
    @BeforeEach
    void setUp() {
        ServerScanner.setDaemonEnabled(false);
        TestServers.serverList();
        tester = new WicketTester(new MonitorApplication(), "src/main/webapp");
    }

    /**
     * Stop the application and allow the scanner daemon again.
     */
    @AfterEach
    void tearDown() {
        tester.destroy();
        ServerScanner.setDaemonEnabled(true);
    }

    /**
     * Get the server data of a tracked service.
     *
     * @param url  the service URL
     * @param type the service type IRI
     * @return its server data
     */
    private static ServerData tracked(String url, String type) {
        return ServerList.get().getServerData(TestServers.service(url, type));
    }

    /**
     * Render the page and get its markup.
     *
     * @return the rendered markup
     */
    private String render() {
        tester.startPage(MonitorPage.class);
        tester.assertRenderedPage(MonitorPage.class);
        return tester.getLastResponseAsString();
    }

    /**
     * A page with no servers renders empty counts and no sections.
     */
    @Test
    void aPageWithoutServersRendersEmpty() {
        render();

        tester.assertLabel("counts:server-count", "0");
        tester.assertLabel("counts:server-ip-count", "0");
        tester.assertInvisible("counts:nanopubs");
        tester.assertVisible("map");
        assertEquals(0, ((ListView<?>) tester.getComponentFromLastRenderedPage("tablecontainer:sections")).size());
    }

    /**
     * The headline tells how many nanopublications the services hold, and how many of them at
     * least are unique where some might be duplicates.
     */
    @Test
    void theHeadlineCountsTheNanopublications() {
        TestServers.serverList(
                TestServers.service("https://a.example.org/", REGISTRY_TYPE),
                TestServers.service("https://stores.example.org/", REGISTRY_TYPE));
        tracked("https://a.example.org/", REGISTRY_TYPE).setNanopubCount(1000L);

        render();

        tester.assertLabel("counts:nanopubs:nanopub-total", String.format("%,d", 1000L));
        tester.assertInvisible("counts:nanopubs:nanopub-unique-note");

        ServerData directory = tracked("https://stores.example.org/", REGISTRY_TYPE);
        directory.setReadOnly(true);
        directory.setDirectory(true);
        directory.setStoreNanopubCounts(Map.of("checksum-aa", 1471012L, "checksum-bb", 98185L));

        render();

        tester.assertLabel("counts:nanopubs:nanopub-total", String.format("%,d", 1570197L));
        tester.assertLabel("counts:nanopubs:nanopub-unique-note:nanopub-unique", String.format("%,d", 1471012L));
    }

    /**
     * Registries are summarized, ordered by attention and shown with their trust state and peers.
     */
    @Test
    void registriesShowTheirTrustStateAndPeers() {
        TestServers.serverList(
                TestServers.service("https://a.example.org/", REGISTRY_TYPE),
                TestServers.service("https://b.example.org/", REGISTRY_TYPE),
                TestServers.service("https://c.example.org/", REGISTRY_NEXT_TYPE));
        for (String url : new String[]{"https://a.example.org/", "https://b.example.org/"}) {
            ServerData sd = tracked(url, REGISTRY_TYPE);
            sd.setCurrentSetting("RAcurrent0123");
            sd.setTrustStateHash("hash-majority-0123");
            sd.setVersion("1.4.0");
            sd.reportTestSuccess(20);
        }
        ServerData outlier = tracked("https://c.example.org/", REGISTRY_NEXT_TYPE);
        outlier.setOriginalSetting("RAoriginal0123");
        outlier.setCurrentSetting("RAcurrent0123");
        outlier.setTrustStateHash("hash-other");
        outlier.setTestInstance(true);
        outlier.reportTestSuccess(20);

        String markup = render();

        tester.assertLabel("tablecontainer:summary:0:title", "Registry");
        tester.assertLabel("tablecontainer:summary:0:ok", "3");
        tester.assertLabel("tablecontainer:summary:0:total", "3");
        tester.assertLabel("tablecontainer:summary:0:attention:attention-count", "1 need attention");
        tester.assertLabel("tablecontainer:summary-bar:0:tally", "3/3");
        tester.assertLabel("tablecontainer:sections:0:instances", "3 instances");
        tester.assertLabel(REGISTRY_ROWS + "2:urllink:url", "c.example.org");
        tester.assertVisible(REGISTRY_ROWS + "2:testchip");
        tester.assertVisible(REGISTRY_ROWS + "2:row-type");
        tester.assertLabel(REGISTRY_ROWS + "2:trust:setting", "RAoriginal → RAcurrent0");
        tester.assertLabel(REGISTRY_ROWS + "2:trust:trust-group", "outlier");
        assertEquals(1, markup.split("class=\"test-instance\"", -1).length - 1, "Only the test instance's row is greyed out");
        tester.assertLabel(REGISTRY_ROWS + "1:trust:trust-group", "consensus");
        tester.assertLabel(REGISTRY_ROWS + "1:trust:trust-hash", "hash-majorit");
        tester.assertLabel(REGISTRY_ROWS + "1:version", "v1.4.0");
        tester.assertInvisible(REGISTRY_ROWS + "1:testchip");
        tester.assertInvisible(REGISTRY_ROWS + "1:modechip");
        tester.assertInvisible(REGISTRY_ROWS + "1:checksum");
        tester.assertVisible("tablecontainer:sections:0:trust-header");
        tester.assertInvisible("tablecontainer:sections:0:sync-header");
        assertTrue(markup.contains("href=\"#nanopub-registry\""), "The summary card links to its section");
    }

    /**
     * Every static asset the page refers to carries the version of its current content, so a
     * changed file is never served from a browser's cache.
     */
    @Test
    void assetReferencesCarryTheVersionOfTheirContent() throws Exception {
        String markup = render();

        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:href|src)=\"([\\w./-]+\\.(?:css|js|svg))(\\?v=(\\w+))?\"").matcher(markup);
        int references = 0;
        while (m.find()) {
            if (m.group(1).contains("wicket/resource/")) {
                // Wicket versions the resources it serves itself.
                continue;
            }
            references++;
            try (java.io.InputStream content = java.nio.file.Files.newInputStream(java.nio.file.Path.of("src/main/webapp", m.group(1)))) {
                assertEquals(AssetVersions.versionOf(content), m.group(3), "Version of " + m.group(1));
            }
        }
        assertEquals(7, references, "The stylesheet, the icon and the five scripts");
    }

    /**
     * A registry with no trust state says so.
     */
    @Test
    void aRegistryWithoutTrustStateSaysSo() {
        TestServers.serverList(TestServers.service("https://a.example.org/", REGISTRY_TYPE));

        render();

        tester.assertLabel(REGISTRY_ROWS + "0:trust:trust-hash", "no trust state");
        tester.assertInvisible(REGISTRY_ROWS + "0:trust:trust-group");
        tester.assertInvisible(REGISTRY_ROWS + "0:row-type");
        tester.assertInvisible(REGISTRY_ROWS + "0:version");
        tester.assertLabel(REGISTRY_ROWS + "0:ok-ratio", "not tested yet");
        tester.assertInvisible(REGISTRY_ROWS + "0:resp-time");
        tester.assertInvisible(REGISTRY_ROWS + "0:last-seen");
        tester.assertLabel(REGISTRY_ROWS + "0:place", "unknown city, unknown country");
        tester.assertLabel(REGISTRY_ROWS + "0:region", "unknown region");
    }

    /**
     * A registry whose trust calculation is switched off is shown as such, without a trust
     * hash or a peer label, next to live registries with the same setting.
     */
    @Test
    void registriesWithoutTrustCalculationAreShownAsSuch() {
        TestServers.serverList(
                TestServers.service("https://a.example.org/", REGISTRY_TYPE),
                TestServers.service("https://b.example.org/", REGISTRY_TYPE));
        ServerData live = tracked("https://a.example.org/", REGISTRY_TYPE);
        live.setCurrentSetting("RAcurrent0123");
        live.setTrustStateHash("hash-live-0123456789");
        live.reportTestSuccess(20);
        ServerData noCalculation = tracked("https://b.example.org/", REGISTRY_TYPE);
        noCalculation.setCurrentSetting("RAcurrent0123");
        noCalculation.setTrustStateHash("hash-of-no-accounts");
        noCalculation.setTrustCalculationEnabled(false);
        noCalculation.reportTestSuccess(20);

        render();

        tester.assertLabel(REGISTRY_ROWS + "0:urllink:url", "a.example.org");
        tester.assertLabel(REGISTRY_ROWS + "0:trust:trust-hash", "hash-live-01");
        tester.assertLabel(REGISTRY_ROWS + "0:trust:trust-group", "consensus");
        tester.assertLabel(REGISTRY_ROWS + "1:urllink:url", "b.example.org");
        tester.assertLabel(REGISTRY_ROWS + "1:status", "OK");
        tester.assertLabel(REGISTRY_ROWS + "1:trust:trust-hash", "no trust calculation");
        tester.assertInvisible(REGISTRY_ROWS + "1:trust:trust-group");
    }

    /**
     * A read-only registry and a directory are shown as what they are: with a chip, without a
     * trust state hash or a peer label, after the live registry, and the directory with its stores.
     */
    @Test
    void readOnlyRegistriesAndDirectoriesAreShownAsSuch() {
        TestServers.serverList(
                TestServers.service("https://a.example.org/", REGISTRY_TYPE),
                TestServers.service("https://b.example.org/", REGISTRY_TYPE),
                TestServers.service("https://c.example.org/", REGISTRY_TYPE));
        ServerData directory = tracked("https://a.example.org/", REGISTRY_TYPE);
        directory.setReadOnly(true);
        directory.setDirectory(true);
        directory.setStoreCounts(3, 1, 150000L);
        directory.setNanopubCount(110000L);
        directory.reportTestSuccess(20);
        directory.reportDegraded();
        ServerData readOnly = tracked("https://b.example.org/", REGISTRY_TYPE);
        readOnly.setReadOnly(true);
        readOnly.setCurrentSetting("RAcurrent0123");
        readOnly.setTrustStateHash("hash-of-an-empty-trust-state");
        readOnly.setNanopubCount(4200L);
        readOnly.reportTestSuccess(20);
        ServerData live = tracked("https://c.example.org/", REGISTRY_TYPE);
        live.setCurrentSetting("RAcurrent0123");
        live.setTrustStateHash("hash-live-0123456789");
        live.setNanopubCount(5000L);
        live.reportTestSuccess(20);

        String markup = render();

        tester.assertLabel(REGISTRY_ROWS + "0:urllink:url", "c.example.org");
        tester.assertInvisible(REGISTRY_ROWS + "0:modechip");
        tester.assertLabel(REGISTRY_ROWS + "0:trust:trust-hash", "hash-live-01");
        tester.assertLabel(REGISTRY_ROWS + "0:trust:trust-group", "consensus");
        tester.assertInvisible(REGISTRY_ROWS + "0:count:count-duplicates");
        tester.assertInvisible(REGISTRY_ROWS + "0:count:count-largest");
        tester.assertInvisible(REGISTRY_ROWS + "0:count:count-stores");

        tester.assertLabel(REGISTRY_ROWS + "1:urllink:url", "a.example.org");
        tester.assertLabel(REGISTRY_ROWS + "1:modechip", "DIRECTORY");
        tester.assertLabel(REGISTRY_ROWS + "1:status", "DEGRADED");
        tester.assertLabel(REGISTRY_ROWS + "1:trust:setting", "");
        tester.assertLabel(REGISTRY_ROWS + "1:trust:trust-hash", "read-only");
        tester.assertInvisible(REGISTRY_ROWS + "1:trust:trust-group");
        tester.assertLabel(REGISTRY_ROWS + "1:count:count-value", String.format("%,d", 150000L));
        tester.assertLabel(REGISTRY_ROWS + "1:count:count-duplicates", "might include duplicates");
        tester.assertLabel(REGISTRY_ROWS + "1:count:count-largest", "largest store: " + String.format("%,d", 110000L));
        tester.assertLabel(REGISTRY_ROWS + "1:count:count-stores", "1 of 3 stores unavailable");

        tester.assertLabel(REGISTRY_ROWS + "2:urllink:url", "b.example.org");
        tester.assertLabel(REGISTRY_ROWS + "2:modechip", "READ-ONLY");
        tester.assertLabel(REGISTRY_ROWS + "2:status", "OK");
        tester.assertLabel(REGISTRY_ROWS + "2:trust:setting", "RAcurrent0");
        tester.assertLabel(REGISTRY_ROWS + "2:trust:trust-hash", "read-only");
        tester.assertInvisible(REGISTRY_ROWS + "2:trust:trust-group");
        tester.assertInvisible(REGISTRY_ROWS + "2:count:count-duplicates");
        tester.assertInvisible(REGISTRY_ROWS + "2:count:count-largest");
        tester.assertInvisible(REGISTRY_ROWS + "2:count:count-stores");

        tester.assertLabel("tablecontainer:summary:0:ok", "2");
        tester.assertLabel("tablecontainer:summary:0:attention:attention-count", "1 need attention");
        assertTrue(markup.contains("badge warn"), "A degraded directory is a warning, in:\n" + markup);
        assertTrue(!markup.contains("hash-of-an-e"), "The hash of an empty trust state is not shown");
    }

    /**
     * A query instance behind its registry with a stalled loader is flagged in both columns.
     */
    @Test
    void aStalledQueryInstanceIsFlagged() {
        TestServers.serverList(
                TestServers.service("https://registry.example.org/", REGISTRY_TYPE),
                TestServers.service("https://query.example.org/", QUERY_TYPE));
        ServerData query = tracked("https://query.example.org/", QUERY_TYPE);
        query.setLoadedNanopubChecksum("checksum0123456789");
        query.setNanopubCount(900L);
        query.updateSyncHealth(1000L, SyncHealth.LOADER_STALL_SECONDS + 60);
        query.reportTestSuccess(10);
        query.reportTestFailure("DOWN");
        query.reportTestFailure("DOWN");

        String markup = render();

        tester.assertLabel("tablecontainer:sections:1:title", "Query");
        tester.assertLabel("tablecontainer:sections:1:instances", "1 instance");
        tester.assertLabel(QUERY_ROWS + "0:checksum:checksum-hash", "checksum0123");
        tester.assertLabel(QUERY_ROWS + "0:checksum:checksum-group", "consensus");
        tester.assertLabel(QUERY_ROWS + "0:sync", "100 behind");
        tester.assertVisible(QUERY_ROWS + "0:loader");
        tester.assertLabel(QUERY_ROWS + "0:status", "DOWN");
        tester.assertVisible(QUERY_ROWS + "0:resp-time");
        tester.assertVisible(QUERY_ROWS + "0:last-seen");
        tester.assertVisible("tablecontainer:summary-bar:1:attention");
        assertEquals(3, markup.split("text-bad", -1).length - 1,
                "The lag, the loader age and the low OK ratio are each flagged, in:\n" + markup);
    }

    /**
     * A located server shows its place, and its distance from the monitor in the tooltip.
     */
    @Test
    void aLocatedServerShowsWhereItIs() {
        TestServers.locate("https://registry.helsinki.example.org/", TestServers.HELSINKI);
        TestServers.serverList(
                TestServers.service("https://registry.helsinki.example.org/", REGISTRY_TYPE),
                TestServers.service("https://registry.example.org/", REGISTRY_TYPE));
        ServerData helsinki = tracked("https://registry.helsinki.example.org/", REGISTRY_TYPE);
        helsinki.reportTestSuccess(10);

        String markup = render();

        tester.assertLabel("counts:server-ip-count", "2");
        assertTrue(markup.contains("Helsinki, Finland"));
        assertTrue(markup.contains("title=\"192.0.2.20\""));
        assertTrue(markup.contains("Last seen OK " + MonitorPage.formatDate(helsinki.getLastSeenDate()) + " · "
                                   + helsinki.getDistanceString() + " from monitor"));
    }

    /**
     * A service or a service type whose IRI is not an HTTP(S) one is shown, but not as a link.
     */
    @Test
    void onlyHttpUrlsBecomeLinks() {
        TestServers.serverList();
        ServerList.resetTo(List.of(
                TestServers.service("https://a.example.org/", REGISTRY_TYPE),
                TestServers.service("javascript:void(0)", "javascript:void(1)//terms/nanopub-script")));

        String markup = render();

        assertTrue(markup.contains("href=\"https://a.example.org/\""), "An HTTP(S) service is a link, in:\n" + markup);
        assertTrue(markup.contains("href=\"" + REGISTRY_TYPE + "\""), "An HTTP(S) type is a link, in:\n" + markup);
        assertTrue(markup.contains("nanopub-script"), "The other type is still shown, in:\n" + markup);
        assertTrue(markup.contains("javascript:void(0)"), "The other service is still shown, in:\n" + markup);
        assertTrue(!markup.toLowerCase().contains("href=\"javascript:"), "Nothing but HTTP(S) is linked, in:\n" + markup);
    }

    /**
     * The page keeps nothing on the server for a visitor: a request without a cookie, as
     * from a crawler or a script, leaves no session and no stored page behind.
     */
    @Test
    void thePageIsStatelessAndBindsNoSession() {
        TestServers.serverList(TestServers.service("https://a.example.org/", REGISTRY_TYPE));

        render();

        assertTrue(tester.getLastRenderedPage().isPageStateless(), "The page has a stateful component or behavior");
        assertTrue(tester.getSession().isTemporary(), "Rendering the page bound a session");
        assertEquals(null, tester.getLastResponse().getRedirectLocation(), "The page is answered without a redirect");
    }

    /**
     * The browser refreshes the live parts itself: the page names the script that fetches
     * it again, and gives the two parts the script takes over the ids it looks for.
     */
    @Test
    void thePageCarriesWhatTheRefreshScriptNeeds() {
        TestServers.serverList(TestServers.service("https://a.example.org/", REGISTRY_TYPE));

        String markup = render();

        assertTrue(markup.matches("(?s).*<script src=\"refresh\\.js(\\?v=[^\"]*)?\" defer[^>]*></script>.*"), "No refresh script, in:\n" + markup);
        assertTrue(markup.matches("(?s).*<p class=\"counts\" id=\"counts\".*"), "No id on the counts, in:\n" + markup);
        assertTrue(markup.matches("(?s).*<div class=\"servertable\" id=\"services\".*"), "No id on the tables, in:\n" + markup);
        assertTrue(!markup.contains("wicket-ajax"), "The page still loads the Ajax library, in:\n" + markup);
    }

    /**
     * A second request shows what has changed since the first, which is what the refresh
     * script relies on.
     */
    @Test
    void aSecondRequestShowsTheCurrentServices() {
        render();
        tester.assertLabel("counts:server-count", "0");
        TestServers.serverList(TestServers.service("https://a.example.org/", REGISTRY_TYPE));

        String markup = render();

        tester.assertLabel("counts:server-count", "1");
        assertTrue(markup.contains("href=\"https://a.example.org/\""), "The new service is not in:\n" + markup);
    }

    /**
     * Every response names the monitor's version.
     */
    @Test
    void everyResponseNamesTheMonitorVersion() {
        render();

        assertEquals(MonitorVersion.get(), tester.getLastResponse().getHeader("Nanopub-Monitor-Version"));
    }

    /**
     * The exports are served at their mounted paths.
     */
    @Test
    void theExportsAreMounted() {
        TestServers.serverList(TestServers.service("https://a.example.org/", REGISTRY_TYPE));

        tester.executeUrl(".csv");
        assertTrue(tester.getLastResponseAsString().startsWith("\"URL\""));

        tester.executeUrl(".json");
        assertTrue(tester.getLastResponseAsString().contains("\"monitorVersion\""));

        tester.executeUrl(".map.json");
        assertTrue(tester.getLastResponseAsString().contains("\"points\""));
    }

    /**
     * Dates are shown to the second, and an unknown date as nothing.
     */
    @Test
    void datesAreShownToTheSecond() {
        assertEquals("", MonitorPage.formatDate(null));
        assertTrue(MonitorPage.formatDate(new Date()).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"));
    }

    /**
     * A row says who announces its service, by name, with the agents' IRIs in the tooltip. A
     * name is what an agent calls itself, so it is shown as text whatever it contains.
     */
    @Test
    void aRowSaysWhoAnnouncesItsService() {
        NanopubService announced = TestServers.service("https://a.example.org/", REGISTRY_TYPE);
        NanopubService unchecked = TestServers.service("https://b.example.org/", REGISTRY_TYPE);
        TestServers.serverList(announced, unchecked);
        ServerList.resetTo(new ServerList.ServiceSource() {
            @Override
            public List<NanopubService> fetchServices() {
                return List.of(announced, unchecked);
            }

            @Override
            public List<ApprovedAccounts.Announcer> announcersOf(NanopubService service) {
                return service.equals(announced)
                        ? List.of(new ApprovedAccounts.Announcer("https://orcid.org/0000-0000-0000-0001", "Ada <b>Lovelace</b>"))
                        : List.of();
            }
        });

        String markup = render();

        assertTrue(markup.contains("announced by Ada &lt;b&gt;Lovelace&lt;/b&gt;"), "The name as text, in:\n" + markup);
        assertTrue(markup.contains("title=\"Announced by https://orcid.org/0000-0000-0000-0001\""), "The IRI, in:\n" + markup);
        assertEquals(1, markup.split("announced by ", -1).length - 1, "Nothing for a service without announcers, in:\n" + markup);
    }

}
