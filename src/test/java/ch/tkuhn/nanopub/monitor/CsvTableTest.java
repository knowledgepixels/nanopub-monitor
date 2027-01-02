package ch.tkuhn.nanopub.monitor;

import com.opencsv.CSVReader;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Checks the CSV export of the server table.
 */
class CsvTableTest {

    private static final String REGISTRY_TYPE = "https://w3id.org/np/o/service/terms/nanopub-registry-1.0";
    private static final String NANODASH_TYPE = "https://w3id.org/np/o/service/terms/nanodash-2.x";

    /**
     * Export the server list and read the CSV back.
     *
     * @param sl the server list
     * @return the rows, the header first
     * @throws Exception if the CSV cannot be read
     */
    private static List<String[]> export(ServerList sl) throws Exception {
        try (CSVReader reader = new CSVReader(new StringReader(CsvTable.toCsv(sl)))) {
            return reader.readAll();
        }
    }

    /**
     * An empty list exports the header alone.
     *
     * @throws Exception if the CSV cannot be read
     */
    @Test
    void anEmptyListExportsTheHeaderAlone() throws Exception {
        List<String[]> rows = export(TestServers.serverList());

        assertEquals(1, rows.size());
        assertArrayEquals(new String[]{"URL", "Type", "Version", "Test Instance", "Status", "Current Setting",
                "Original Setting", "Trust State Hash", "Hash Group", "Loaded Nanopub Checksum", "Nanopub Count",
                "Registry Nanopub Count", "Sync Lag", "Loader Age (s)", "OK Ratio", "Resp Time", "Dist",
                "Last Seen OK", "IP Address", "Region", "Server Location", "Trust Network Hash", "Read Only",
                "Directory", "Store Count", "Unavailable Stores", "Nanopub Count Sum", "Announced By"}, rows.get(0));
    }

    /**
     * A tested registry exports everything it reported.
     *
     * @throws Exception if the CSV cannot be read
     */
    @Test
    void aTestedRegistryExportsWhatItReported() throws Exception {
        TestServers.locate("https://registry.helsinki.example.org/", TestServers.HELSINKI);
        NanopubService service = TestServers.service("https://registry.helsinki.example.org/", REGISTRY_TYPE);
        ServerList sl = TestServers.serverList(service);
        ServerData sd = sl.getServerData(service);
        sd.setVersion("1.4.0");
        sd.setTestInstance(true);
        sd.setCurrentSetting("RAcurrent");
        sd.setOriginalSetting("RAoriginal");
        sd.setTrustStateHash("hash-1");
        sd.setTrustNetworkHash("network-1");
        sd.setNanopubCount(42L);
        sd.reportTestSuccess(30);

        String[] row = export(sl).get(1);

        assertArrayEquals(new String[]{"https://registry.helsinki.example.org/", REGISTRY_TYPE, "1.4.0", "true",
                "OK", "RAcurrent", "RAoriginal", "hash-1", "consensus", "", "42", "", "", "", "1.0", "30",
                String.valueOf(sd.getDistanceInKm()), MonitorPage.formatDate(sd.getLastSeenDate()), "192.0.2.20",
                "Europe", "Helsinki, Finland", "network-1", "", "", "", "", "", ""}, row);
    }

    /**
     * A directory exports that it is one, and its stores, in the last columns.
     *
     * @throws Exception if the CSV cannot be read
     */
    @Test
    void aDirectoryExportsItsStores() throws Exception {
        NanopubService service = TestServers.service("https://directory.example.org/", REGISTRY_TYPE);
        ServerList sl = TestServers.serverList(service);
        ServerData sd = sl.getServerData(service);
        sd.setReadOnly(true);
        sd.setDirectory(true);
        sd.setStoreCounts(3, 1, 150000L);
        sd.setNanopubCount(110000L);
        sd.reportTestSuccess(30);
        sd.reportDegraded();

        String[] row = export(sl).get(1);

        assertEquals("DEGRADED", row[4]);
        assertEquals("", row[8], "A directory is in no hash group");
        assertEquals("110000", row[10]);
        assertArrayEquals(new String[]{"true", "true", "3", "1", "150000"}, Arrays.copyOfRange(row, 22, 27));
        assertEquals(28, row.length);
    }

    /**
     * A service never tested exports empty cells where it reported nothing.
     *
     * @throws Exception if the CSV cannot be read
     */
    @Test
    void aServiceNeverTestedExportsEmptyCells() throws Exception {
        ServerList sl = TestServers.serverList(TestServers.service("https://nanodash.example.org/", NANODASH_TYPE));

        String[] row = export(sl).get(1);

        assertArrayEquals(new String[]{"https://nanodash.example.org/", NANODASH_TYPE, "", "", "NOT SEEN", "", "",
                "", "", "", "", "", "", "", "", "", "", "", "unknown IP", "unknown region",
                "unknown city, unknown country", "", "", "", "", "", "", ""}, row);
    }

    /**
     * What a server reports about itself is not run as a formula by a spreadsheet that opens
     * the export: a cell that starts like one gets a single quote in front.
     *
     * @throws Exception if the CSV cannot be read
     */
    @Test
    void cellsThatWouldRunAsFormulasAreQuoted() throws Exception {
        NanopubService service = TestServers.service("https://registry.example.org/", REGISTRY_TYPE);
        ServerList sl = TestServers.serverList(service);
        ServerData sd = sl.getServerData(service);
        sd.setVersion("=A1+A2");
        sd.setCurrentSetting("+1+1");
        sd.setOriginalSetting("-1+1");
        sd.setTrustStateHash("@SUM(A1)");
        sd.setTrustNetworkHash("\t=1+1");
        sd.setNanopubCount(-5L);

        String[] row = export(sl).get(1);

        assertEquals("https://registry.example.org/", row[0]);
        assertEquals("'=A1+A2", row[2]);
        assertEquals("'+1+1", row[5]);
        assertEquals("'-1+1", row[6]);
        assertEquals("'@SUM(A1)", row[7]);
        assertEquals("'-5", row[10]);
        assertEquals("'\t=1+1", row[21]);
    }

    /**
     * Only the cells that start like a formula are changed.
     */
    @Test
    void onlyCellsThatStartLikeAFormulaAreQuoted() {
        assertArrayEquals(new String[]{"'=1", "'+1", "'-1", "'@x", "'\tx", "'\rx", "", "1.0", "a=b", "OK", "'x"},
                CsvTable.safeCells(new String[]{"=1", "+1", "-1", "@x", "\tx", "\rx", "", "1.0", "a=b", "OK", "'x"}));
    }

    /**
     * The singleton serves the export as a resource.
     */
    @Test
    void theSingletonServesTheExport() {
        TestServers.serverList();

        assertSame(CsvTable.instance(), CsvTable.instance());
        assertNotNull(CsvTable.instance().get());
    }

    /**
     * The last column names the agents who announce the service.
     *
     * @throws Exception if the CSV cannot be read
     */
    @Test
    void theExportNamesWhoAnnouncesAService() throws Exception {
        NanopubService service = TestServers.service("https://registry.example.org/", REGISTRY_TYPE);
        TestServers.serverList(service);
        ServerList sl = ServerList.resetTo(new ServerList.ServiceSource() {
            @Override
            public List<NanopubService> fetchServices() {
                return List.of(service);
            }

            @Override
            public List<ApprovedAccounts.Announcer> announcersOf(NanopubService s) {
                return List.of(new ApprovedAccounts.Announcer("https://orcid.org/0000-0000-0000-0001", "Ada Lovelace"),
                        new ApprovedAccounts.Announcer("https://orcid.org/0000-0000-0000-0002", null));
            }
        });

        String[] row = export(sl).get(1);

        assertEquals("https://orcid.org/0000-0000-0000-0001 https://orcid.org/0000-0000-0000-0002", row[row.length - 1]);
    }

}
