package ch.tkuhn.nanopub.monitor;

import ch.tkuhn.nanopub.monitor.ApprovedAccounts.Announcer;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.apache.wicket.request.resource.ByteArrayResource;
import org.apache.wicket.request.resource.IResource;
import org.danekja.java.util.function.serializable.SerializableSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Provides a JSON representation of the current server data, intended for
 * machine consumption (e.g. by the nanopub-router).
 */
public class JsonStatus implements SerializableSupplier<IResource> {

    private static final long serialVersionUID = 1L;

    private static final Logger logger = LoggerFactory.getLogger(JsonStatus.class);
    private static final Gson gson = new GsonBuilder().serializeNulls().create();
    private static final JsonStatus instance = new JsonStatus();

    /**
     * Get the singleton instance of JsonStatus.
     *
     * @return the JsonStatus instance
     */
    public static JsonStatus instance() {
        return instance;
    }

    private JsonStatus() {
    }

    /**
     * Generates a JSON resource describing the monitor and every server it tracks.
     *
     * @return an IResource representing the JSON status
     */
    @Override
    public IResource get() {
        logger.debug("Generating JSON status export of current server data");
        Map<String, Object> root = statusOf(ServerList.get());
        List<?> servers = (List<?>) root.get("servers");

        byte[] body;
        try {
            body = gson.toJson(root).getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException ex) {
            logger.error("Failed to serialize JSON status for {} servers", servers.size(), ex);
            throw ex;
        }
        logger.debug("JSON status export complete: serialized {} servers, {} bytes", servers.size(), body.length);
        return new ByteArrayResource("application/json", body);
    }

    /**
     * Describes the monitor and every server it tracks, in the shape the JSON export serializes.
     *
     * @param sl the server list to describe
     * @return the status, with the monitor version, the generation time, the time the last scan
     * finished, whether only services of approved announcers are listed, and one entry per server
     */
    static Map<String, Object> statusOf(ServerList sl) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("monitorVersion", MonitorVersion.get());
        root.put("generatedAt", java.time.Instant.now().toString());
        // "generatedAt" is the time of the request, and so always recent. This is how old the
        // statuses below really are: null until the first scan has finished, and standing
        // still if the scanner does.
        Long lastScan = ServerScanner.getLastScanCompletedAt();
        root.put("lastScanCompletedAt", lastScan == null ? null : java.time.Instant.ofEpochMilli(lastScan).toString());
        // Whether the servers below are only those that approved accounts announce. If not,
        // "announcedBy" is empty for each of them, which then says nothing about the server.
        root.put("approvedAnnouncersOnly", MonitorConf.get().approvedAnnouncersOnly());

        List<Map<String, Object>> servers = new ArrayList<>();
        for (ServerData sd : sl.getSortedServerData()) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("url", sd.getServiceId());
            s.put("type", sd.getService().getTypeIri().stringValue());
            s.put("typeLabel", sd.getService().getTypeLabel());
            s.put("version", sd.getVersion());
            s.put("testInstance", sd.isTestInstance());
            // The agents whose approved accounts announce the service, for a consumer that
            // trusts some announcers more than others. A test instance has those of the
            // service it mirrors.
            s.put("announcedBy", sl.getAnnouncers(sd.getService()).stream().map(Announcer::agent).toList());
            s.put("readOnly", sd.isReadOnly());
            s.put("directory", sd.isDirectory());
            s.put("storeCount", sd.getStoreCount());
            s.put("unavailableStoreCount", sd.getUnavailableStoreCount());
            s.put("nanopubCountSum", sd.getNanopubCountSum());
            s.put("status", sd.getStatusString());
            s.put("currentSetting", sd.getCurrentSetting());
            s.put("originalSetting", sd.getOriginalSetting());
            s.put("trustStateHash", sd.getTrustStateHash());
            s.put("trustNetworkHash", sd.getTrustNetworkHash());
            // With "readOnly", what a consumer needs to form the consensus among the servers it
            // trusts by itself: a registry that is read-only or has this off has no say in it.
            s.put("trustCalculation", sd.isTrustCalculationEnabled());
            s.put("hashGroup", sl.getHashGroupLabel(sd));
            s.put("loadedNanopubChecksum", sd.getLoadedNanopubChecksum());
            s.put("nanopubCount", sd.getNanopubCount());
            s.put("registryNanopubCount", sd.getRegistryNanopubCount());
            s.put("syncLag", sd.getSyncLag());
            s.put("loaderAgeSeconds", sd.getLoaderLastSuccessAgeSeconds());
            s.put("okRatio", sd.getSuccessRatio());
            s.put("respTimeMs", sd.getAvgResponseTimeInMs());
            s.put("distanceKm", sd.getDistanceInKm());
            s.put("lastSeenOk", sd.getLastSeenDate() == null ? null : sd.getLastSeenDate().toInstant().toString());
            ServerIpInfo i = sd.getIpInfo();
            s.put("ip", i == null ? null : i.getIp());
            s.put("region", i == null ? null : i.getRegionName());
            s.put("country", i == null ? null : i.getCountryName());
            s.put("city", i == null ? null : i.getCity());
            servers.add(s);
        }
        root.put("servers", servers);
        return root;
    }

}
