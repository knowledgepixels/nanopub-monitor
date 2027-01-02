package ch.tkuhn.nanopub.monitor;

import ch.tkuhn.nanopub.monitor.ApprovedAccounts.Announcer;
import com.opencsv.CSVWriter;
import org.apache.wicket.request.resource.ByteArrayResource;
import org.apache.wicket.request.resource.IResource;
import org.danekja.java.util.function.serializable.SerializableSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.StringWriter;
import java.util.stream.Collectors;

/**
 * Provides a CSV representation of the current server data.
 */
public class CsvTable implements SerializableSupplier<IResource> {

    private static final long serialVersionUID = 7196507056520414804L;

    private static final Logger logger = LoggerFactory.getLogger(CsvTable.class);
    private static final CsvTable instance = new CsvTable();

    /**
     * Get the singleton instance of CsvTable.
     *
     * @return the CsvTable instance
     */
    public static CsvTable instance() {
        return instance;
    }

    private CsvTable() {
    }

    /**
     * Generates a CSV resource containing the current server data.
     *
     * @return an IResource representing the CSV data
     */
    @Override
    public IResource get() {
        return new ByteArrayResource("text/csv", toCsv(ServerList.get()).getBytes());
    }

    /**
     * Writes one CSV row per server, after a header row.
     *
     * @param sl the server list to export
     * @return the CSV text
     */
    static String toCsv(ServerList sl) {
        logger.debug("Generating CSV export of current server data");
        StringWriter sw = new StringWriter();
        CSVWriter w = new CSVWriter(sw);
        w.writeNext(new String[]{"URL", "Type", "Version", "Test Instance", "Status", "Current Setting", "Original Setting", "Trust State Hash", "Hash Group", "Loaded Nanopub Checksum", "Nanopub Count", "Registry Nanopub Count", "Sync Lag", "Loader Age (s)", "OK Ratio", "Resp Time", "Dist", "Last Seen OK", "IP Address", "Region", "Server Location", "Trust Network Hash", "Read Only", "Directory", "Store Count", "Unavailable Stores", "Nanopub Count Sum", "Announced By"});
        int rowCount = 0;
        for (ServerData sd : sl.getSortedServerData()) {
            Float sr = sd.getSuccessRatio();
            Integer rt = sd.getAvgResponseTimeInMs();
            Integer dist = sd.getDistanceInKm();
            ServerIpInfo i = sd.getIpInfo();
            String hash = sd.getTrustStateHash();
            String group = sl.getHashGroupLabel(sd);
            String checksum = sd.getLoadedNanopubChecksum();
            Long npc = sd.getNanopubCount();
            Long rnpc = sd.getRegistryNanopubCount();
            Long lag = sd.getSyncLag();
            Long loaderAge = sd.getLoaderLastSuccessAgeSeconds();
            w.writeNext(safeCells(new String[]{
                    sd.getServiceId(),
                    sd.getService().getTypeIri().stringValue(),
                    (sd.getVersion() == null ? "" : sd.getVersion()),
                    sd.isTestInstance() ? "true" : "",
                    sd.getStatusString(),
                    (sd.getCurrentSetting() == null ? "" : sd.getCurrentSetting()),
                    (sd.getOriginalSetting() == null ? "" : sd.getOriginalSetting()),
                    (hash == null ? "" : hash),
                    (group == null ? "" : group),
                    (checksum == null ? "" : checksum),
                    (npc == null ? "" : npc.toString()),
                    (rnpc == null ? "" : rnpc.toString()),
                    (lag == null ? "" : lag.toString()),
                    (loaderAge == null ? "" : loaderAge.toString()),
                    (sr == null ? "" : sr + ""),
                    (rt == null ? "" : rt + ""),
                    (dist == null ? "" : dist + ""),
                    MonitorPage.formatDate(sd.getLastSeenDate()),
                    (i == null ? "" : i.getIp()),
                    (i == null ? "" : i.getRegionName()),
                    (i == null ? "" : i.getCity() + ", " + i.getCountryName()),
                    // Appended last, each in the order it was added, so the columns before keep
                    // their positions.
                    (sd.getTrustNetworkHash() == null ? "" : sd.getTrustNetworkHash()),
                    sd.isReadOnly() ? "true" : "",
                    sd.isDirectory() ? "true" : "",
                    (sd.getStoreCount() == null ? "" : sd.getStoreCount().toString()),
                    (sd.getUnavailableStoreCount() == null ? "" : sd.getUnavailableStoreCount().toString()),
                    (sd.getNanopubCountSum() == null ? "" : sd.getNanopubCountSum().toString()),
                    sl.getAnnouncers(sd.getService()).stream().map(Announcer::agent).collect(Collectors.joining(" ")),
            }));
            rowCount++;
        }
        try {
            w.close();
            sw.close();
        } catch (IOException ex) {
            logger.error("Failed to close CSV writer after writing {} server rows", rowCount, ex);
        }
        logger.debug("CSV export complete: wrote {} server rows", rowCount);
        return sw.getBuffer().toString();
    }

    /**
     * Make the cells of a row safe to open in a spreadsheet. Much of a row is what a server
     * reports about itself, and a spreadsheet runs a cell that starts with one of these
     * characters as a formula; a single quote in front makes it take the cell as text.
     *
     * @param cells the cells of a row
     * @return the same cells, those that would be taken as a formula with a single quote in front
     */
    static String[] safeCells(String[] cells) {
        for (int i = 0; i < cells.length; i++) {
            String cell = cells[i];
            if (!cell.isEmpty() && "=+-@\t\r".indexOf(cell.charAt(0)) >= 0) {
                cells[i] = "'" + cell;
            }
        }
        return cells;
    }

}
