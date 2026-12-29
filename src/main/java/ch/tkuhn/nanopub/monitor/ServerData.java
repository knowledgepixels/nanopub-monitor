package ch.tkuhn.nanopub.monitor;

import com.google.gson.Gson;
import org.eclipse.rdf4j.model.IRI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Serializable;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.Date;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Data about a nanopublication server, including its service description, IP-based geolocation info,
 * and monitoring statistics.
 */
public class ServerData implements Serializable {

    private static final long serialVersionUID = 1383338443824756632L;

    private static final Logger logger = LoggerFactory.getLogger(ServerData.class);

    private NanopubService service;
    private Object info;
    private String host;
    private Date lastSeenOk;
    private String status = "NOT SEEN";
    private String distanceString = null;
    private long totalResponseTime = 0;
    private String trustStateHash;
    private String trustNetworkHash;
    private String loadedNanopubChecksum;
    private String currentSetting;
    private String originalSetting;
    private Long nanopubCount;
    private Long registryNanopubCount;
    private Long loaderLastSuccessAgeSeconds;
    private Long behindSinceMs;
    private boolean testInstance;
    private boolean readOnly;
    private boolean trustCalculationEnabled = true;
    private boolean directory;
    private Integer storeCount;
    private Integer unavailableStoreCount;
    private Long nanopubCountSum;
    private Map<String, Long> storeNanopubCounts = Map.of();
    private String storeChecksum;
    private String version;

    int countSuccess = 0;
    int countFailure = 0;

    /**
     * Query ip-api.com for a given host at most once per this interval (10 minutes).
     */
    private static final long IP_INFO_TTL_MS = 10 * 60 * 1000;

    private static final int IP_LOOKUP_TIMEOUT_MS = 10 * 1000;

    /**
     * How long a lookup at ip-api.com takes at most, unless its answer comes in a trickle: its
     * connect and its read timeout.
     */
    static final long IP_LOOKUP_LIMIT_MS = 2 * IP_LOOKUP_TIMEOUT_MS;

    /**
     * Creates a new ServerData instance for the given nanopublication service and optional server info.
     *
     * @param service the nanopublication service
     * @param info    optional additional server info (might be null)
     */
    public ServerData(NanopubService service, Object info) {
        this.service = service;
        this.host = hostOf(service.getServiceIri().stringValue());
        update(info);
    }

    private static String hostOf(String url) {
        try {
            return new URI(url).getHost();
        } catch (URISyntaxException ex) {
            return null;
        }
    }

    /**
     * Update the server info.
     *
     * @param info new server info (might be null)
     */
    public void update(Object info) {
        if (info != null) {
            this.info = info;
        }
    }

    /**
     * Get the nanopublication service associated with this server data.
     *
     * @return the nanopublication service
     */
    public NanopubService getService() {
        return service;
    }

    /**
     * Get the service ID (IRI string) of the nanopublication service.
     *
     * @return the service ID as a string
     */
    public String getServiceId() {
        return service.getServiceIri().stringValue();
    }

    /**
     * Check if the service has the specified type.
     *
     * @param type the IRI of the service type to check
     * @return true if the service has the specified type, false otherwise
     */
    public boolean hasServiceType(IRI type) {
        return service.getTypeIri().equals(type);
    }

    /**
     * Check if the service type IRI starts with the given prefix IRI.
     * Used to match versioned service type IRIs (e.g. {@code nanopub-registry-1.0}
     * against the unversioned {@code nanopub-registry} prefix).
     *
     * @param prefix the prefix IRI
     * @return true if the service type starts with the prefix, false otherwise
     */
    public boolean hasServiceTypePrefix(IRI prefix) {
        return service.hasTypePrefix(prefix);
    }

    /**
     * Get additional server info.
     *
     * @return the server info object (might be null)
     */
    public Object getServerInfo() {
        return info;
    }

    /**
     * Get the host of the service URL.
     *
     * @return the host name or IP address, or null if the URL names none
     */
    String getHost() {
        return host;
    }

    /**
     * Get the IP-based geolocation info of the server, as last looked up by
     * {@link #refreshIpInfo()}. This never looks anything up itself: it is called while
     * answering web requests, which must not wait for ip-api.com.
     *
     * @return the ServerIpInfo object (never null; might be empty)
     */
    public ServerIpInfo getIpInfo() {
        return knownIpInfo(host);
    }

    /**
     * Look up the IP-based geolocation info of the server, unless that was done within the last
     * 10 minutes. Called by the scanner before it probes the server.
     */
    void refreshIpInfo() {
        if (host == null) {
            return;
        }
        try {
            // (re)load at most every 10 minutes; the actual ip-api.com call is throttled in fetchIpInfo
            fetchIpInfo(host);
        } catch (Exception ex) {
            logger.error("Could not load IP info for server '{}'", getServiceId(), ex);
        }
    }

    /**
     * Get the date when the server was last seen as OK.
     *
     * @return the last seen OK date (might be null if never seen OK)
     */
    public Date getLastSeenDate() {
        return lastSeenOk;
    }

    /**
     * Report a test failure with the given message.
     *
     * @param message the failure message
     */
    public void reportTestFailure(String message) {
        status = message;
        countFailure++;
        logger.info("Test result: {} {}", service.getServiceIri(), getStatusString());
    }

    /**
     * Report a test success with the given response time in milliseconds.
     *
     * @param responseTime the response time in milliseconds
     */
    public void reportTestSuccess(long responseTime) {
        lastSeenOk = new Date();
        status = "OK";
        totalResponseTime += responseTime;
        countSuccess++;
        logger.info("Test result: {} {} {}ms", service.getServiceIri(), getStatusString(), responseTime);
    }

    /**
     * Get the current status string of the server.
     *
     * @return the status string
     */
    public String getStatusString() {
        return status;
    }

    /**
     * Get the average response time in milliseconds, or null if there are no successful tests.
     *
     * @return the average response time in milliseconds, or null
     */
    public Integer getAvgResponseTimeInMs() {
        if (countSuccess == 0) {
            return null;
        }
        return (int) (totalResponseTime / (float) countSuccess);
    }

    /**
     * Get the average response time as a formatted string, or "?" if unknown.
     *
     * @return the average response time string
     */
    public String getAvgResponseTimeString() {
        Integer respTime = getAvgResponseTimeInMs();
        if (respTime == null) {
            return "?";
        } else {
            return respTime + " ms";
        }
    }

    /**
     * Get the success ratio as a float between 0 and 1, or null if there are no tests.
     *
     * @return the success ratio, or null
     */
    public Float getSuccessRatio() {
        if (countSuccess + countFailure > 0) {
            return (float) countSuccess / (countSuccess + countFailure);
        } else {
            return null;
        }
    }

    /**
     * Get the success ratio as a percentage string, or "?" if unknown.
     *
     * @return the success ratio string
     */
    public String getSuccessRatioString() {
        if (countSuccess + countFailure > 0) {
            return (((float) countSuccess / (countSuccess + countFailure)) * 100) + "%";
        } else {
            return "?";
        }
    }

    /**
     * Get the Nanopub-Registry trust state hash last reported by this server, or null if unknown
     * (e.g. for non-registry types, or if the server has not yet been scanned).
     *
     * @return the trust state hash, or null
     */
    public String getTrustStateHash() {
        return trustStateHash;
    }

    /**
     * Set the Nanopub-Registry trust state hash for this server.
     *
     * @param hash the trust state hash (might be null)
     */
    public void setTrustStateHash(String hash) {
        this.trustStateHash = hash;
    }

    /**
     * Get a short prefix of the trust state hash suitable for display, or "" if unknown.
     *
     * @return the short hash, or ""
     */
    public String getTrustStateHashShort() {
        return shortHash(trustStateHash);
    }

    /**
     * Get the Nanopub-Registry trust network hash last reported by this server, or null if it
     * reported none. A registry reports it from the version on that separates it from the trust
     * state hash; it covers the trust paths alone and is the value meant for comparing registries.
     *
     * @return the trust network hash, or null
     */
    public String getTrustNetworkHash() {
        return trustNetworkHash;
    }

    /**
     * Set the Nanopub-Registry trust network hash for this server.
     *
     * @param hash the trust network hash (null if the server reports none)
     */
    public void setTrustNetworkHash(String hash) {
        this.trustNetworkHash = hash;
    }

    /**
     * Get the hash by which this registry is compared with others running the same setting: the
     * trust network hash if it reports one, otherwise the trust state hash.
     * <p>
     * The trust state hash of a registry that reports a network hash also covers what is local to
     * it (quotas, loading progress), so two registries can differ in it while computing the same
     * network. A registry on an older version reports only the trust state hash, which there is
     * still computed from the trust paths and equals the network hash of a newer registry with
     * the same network, as long as the older one has no granted quotas and no capped or still
     * loading accounts. The fallback therefore keeps a cohort on mixed versions comparable.
     *
     * @return the hash to compare, or null if the server reported neither
     */
    public String getComparableTrustHash() {
        return trustNetworkHash != null ? trustNetworkHash : trustStateHash;
    }

    /**
     * Get a short prefix of the hash this registry is compared by, or "" if unknown.
     *
     * @return the short hash, or ""
     */
    public String getComparableTrustHashShort() {
        return shortHash(getComparableTrustHash());
    }

    /**
     * Get the checksum of loaded nanopubs last reported by this server, or null if unknown
     * (e.g. for non-query types, or if the server has not yet been scanned). Reported by
     * nanopub-query instances via the {@code Nanopub-Query-Loaded-Nanopub-Checksum} header.
     *
     * @return the loaded-nanopub checksum, or null
     */
    public String getLoadedNanopubChecksum() {
        return loadedNanopubChecksum;
    }

    /**
     * Set the checksum of loaded nanopubs for this server.
     *
     * @param checksum the loaded-nanopub checksum (might be null)
     */
    public void setLoadedNanopubChecksum(String checksum) {
        this.loadedNanopubChecksum = checksum;
    }

    /**
     * Get a short prefix of the loaded-nanopub checksum suitable for display, or "" if unknown.
     *
     * @return the short checksum, or ""
     */
    public String getLoadedNanopubChecksumShort() {
        return shortHash(loadedNanopubChecksum);
    }

    /**
     * Short prefix of a hash/checksum string for compact display, or "" if null.
     *
     * @param hash the hash or checksum
     * @return the first 12 characters, the whole value if shorter, or ""
     */
    private static String shortHash(String hash) {
        if (hash == null) {
            return "";
        }
        return hash.length() < 12 ? hash : hash.substring(0, 12);
    }

    /**
     * Get the trusty URI of the registry's current setting, or null if unknown.
     *
     * @return the current setting, or null
     */
    public String getCurrentSetting() {
        return currentSetting;
    }

    /**
     * Set the current setting trusty URI.
     *
     * @param setting the setting URI (might be null)
     */
    public void setCurrentSetting(String setting) {
        this.currentSetting = setting;
    }

    /**
     * Get the trusty URI of the registry's original setting (the one it was initialized with),
     * or null if unknown.
     *
     * @return the original setting, or null
     */
    public String getOriginalSetting() {
        return originalSetting;
    }

    /**
     * Set the original setting trusty URI.
     *
     * @param setting the setting URI (might be null)
     */
    public void setOriginalSetting(String setting) {
        this.originalSetting = setting;
    }

    /**
     * Short prefix of a setting URI for compact display, or "" if null.
     *
     * @param setting the setting URI
     * @return the short prefix, or ""
     */
    public static String shortSetting(String setting) {
        if (setting == null) {
            return "";
        }
        return setting.length() > 10 ? setting.substring(0, 10) : setting;
    }

    /**
     * Get the nanopub count last reported by this server, or null if unknown.
     *
     * @return the nanopub count, or null
     */
    public Long getNanopubCount() {
        return nanopubCount;
    }

    /**
     * Set the nanopub count for this server.
     *
     * @param count the nanopub count (might be null)
     */
    public void setNanopubCount(Long count) {
        this.nanopubCount = count;
    }

    /**
     * Get the nanopub count formatted with thousand separators, or "" if unknown.
     *
     * @return the formatted count, or ""
     */
    public String getNanopubCountString() {
        if (nanopubCount == null) {
            return "";
        }
        return String.format("%,d", nanopubCount);
    }

    /**
     * Record the sync-health headers from a nanopub-query scan.
     *
     * <p>Also maintains the "behind since" mark that {@link #isSyncStalled()} reads, so a
     * momentary lag between an instance's registry poll and its batch landing is not
     * reported as a stall. The mark clears as soon as the instance is level again.
     *
     * @param registryCount    nanopubs the instance's own registry reports holding, or null
     * @param loaderAgeSeconds seconds since the instance's loader last completed a tick, or
     *                         null when the instance does not report it
     */
    public void updateSyncHealth(Long registryCount, Long loaderAgeSeconds) {
        this.registryNanopubCount = registryCount;
        this.loaderLastSuccessAgeSeconds = loaderAgeSeconds;
        Long lag = getSyncLag();
        if (lag == null || lag == 0L) {
            behindSinceMs = null;
        } else if (behindSinceMs == null) {
            behindSinceMs = System.currentTimeMillis();
        }
    }

    /**
     * Get the nanopub count reported by this instance's own registry, or null if unknown
     * (non-query types, or not yet scanned). Reported via the
     * {@code Nanopub-Query-Registry-Nanopub-Count} header.
     *
     * @return the registry's nanopub count, or null
     */
    public Long getRegistryNanopubCount() {
        return registryNanopubCount;
    }

    /**
     * Get the seconds since this instance's loader last completed a tick, or null if
     * unknown. Reported via the {@code Nanopub-Query-Loader-Last-Success-Age-Seconds}
     * header; instances predating that header simply leave this empty.
     *
     * @return the loader age in seconds, or null
     */
    public Long getLoaderLastSuccessAgeSeconds() {
        return loaderLastSuccessAgeSeconds;
    }

    /**
     * How far this instance trails its own registry, or null if either count is unknown.
     *
     * @return the lag in nanopubs, or null
     */
    public Long getSyncLag() {
        return SyncHealth.lag(registryNanopubCount, nanopubCount);
    }

    /**
     * Get the sync lag as a display string, or "" if unknown.
     *
     * @return "in sync", "N behind", or ""
     */
    public String getSyncLagString() {
        return SyncHealth.formatLag(getSyncLag());
    }

    /**
     * Get the loader age as a display string, or "" if unknown.
     *
     * @return e.g. "2s ago", "2h 04m ago", or ""
     */
    public String getLoaderAgeString() {
        return SyncHealth.formatAge(loaderLastSuccessAgeSeconds);
    }

    /**
     * Whether this instance is behind its registry at all, however briefly.
     *
     * @return true if the lag is known and non-zero
     */
    public boolean isBehind() {
        Long lag = getSyncLag();
        return lag != null && lag > 0L;
    }

    /**
     * Whether this instance is reachable but has stopped keeping up with its registry.
     *
     * @return true if it has been out of sync long enough to report
     */
    public boolean isSyncStalled() {
        return SyncHealth.isStalled(behindSinceMs, System.currentTimeMillis(), loaderLastSuccessAgeSeconds);
    }

    /**
     * Report that this instance answers requests but is no longer ingesting.
     *
     * <p>Deliberately does not touch the success/failure counters: the instance really is
     * up, and during the 2026-07-31 stall it served queries in ~0.1 s throughout. Folding
     * this into the failure count would corrupt the OK ratio, which measures availability.
     * Call after {@link #reportTestSuccess(long)}, which resets the status to OK.
     */
    public void reportStalled() {
        status = "STALLED";
        logger.info("Test result: {} STALLED (lag {}, loader {})",
                service.getServiceIri(), getSyncLagString(), getLoaderAgeString());
    }

    /**
     * Report that this directory answers, but that some of the stores it lists do not.
     *
     * <p>Like {@link #reportStalled()}, this leaves the success/failure counters alone: the
     * directory itself is up, and the OK ratio measures that. Call after
     * {@link #reportTestSuccess(long)}, which resets the status to OK.
     */
    public void reportDegraded() {
        status = "DEGRADED";
        logger.info("Test result: {} DEGRADED ({} of {} stores unavailable)",
                service.getServiceIri(), unavailableStoreCount, storeCount);
    }

    /**
     * Get the server software version reported by this server, or null if unknown.
     *
     * @return the version, or null
     */
    public String getVersion() {
        return version;
    }

    /**
     * Set the server software version.
     *
     * @param version the version string (might be null)
     */
    public void setVersion(String version) {
        this.version = version;
    }

    /**
     * Whether this server is flagged as a test instance.
     *
     * @return true if it is a test instance
     */
    public boolean isTestInstance() {
        return testInstance;
    }

    /**
     * Set whether this server is a test instance.
     *
     * @param testInstance true if it is a test instance
     */
    public void setTestInstance(boolean testInstance) {
        this.testInstance = testInstance;
    }

    /**
     * Whether this registry is read-only: it serves fixed sets of nanopublications from files,
     * takes no new ones and computes no trust state. A directory of stores is read-only too.
     *
     * @return true if it reports itself as read-only
     */
    public boolean isReadOnly() {
        return readOnly;
    }

    /**
     * Set whether this registry is read-only.
     *
     * @param readOnly true if it reports itself as read-only
     */
    public void setReadOnly(boolean readOnly) {
        this.readOnly = readOnly;
    }

    /**
     * Whether this registry calculates the trust network of its setting. One that has this
     * switched off only knows the accounts it was given by hand, if any.
     *
     * @return false if it reports that its trust calculation is switched off, true otherwise
     */
    public boolean isTrustCalculationEnabled() {
        return trustCalculationEnabled;
    }

    /**
     * Set whether this registry calculates the trust network of its setting.
     *
     * @param trustCalculationEnabled false if it reports that its trust calculation is switched off
     */
    public void setTrustCalculationEnabled(boolean trustCalculationEnabled) {
        this.trustCalculationEnabled = trustCalculationEnabled;
    }

    /**
     * Whether this registry has a trust hash that says something about how it sees the trust
     * network of its setting, and so can be compared with that of others. A read-only registry
     * has none, and neither has one whose trust calculation is switched off: what it reports
     * is the hash of the accounts it was given by hand, or of none.
     *
     * @return true if it is compared with the other registries of its setting
     */
    public boolean isComparedByTrustHash() {
        return !readOnly && trustCalculationEnabled;
    }

    /**
     * Whether this registry is a directory: it lists stores and serves each one as a registry
     * of its own, and holds no nanopublications at its root.
     *
     * @return true if it reports itself as a directory
     */
    public boolean isDirectory() {
        return directory;
    }

    /**
     * Set whether this registry is a directory of stores.
     *
     * @param directory true if it reports itself as a directory
     */
    public void setDirectory(boolean directory) {
        this.directory = directory;
    }

    /**
     * Get the number of stores this directory lists, or null if unknown or not a directory.
     *
     * @return the number of stores, or null
     */
    public Integer getStoreCount() {
        return storeCount;
    }

    /**
     * Get the number of listed stores that do not answer, or null if unknown or not a directory.
     *
     * @return the number of unavailable stores, or null
     */
    public Integer getUnavailableStoreCount() {
        return unavailableStoreCount;
    }

    /**
     * Get the nanopublication counts of this directory's stores added up, or null if unknown or
     * not a directory. Stores can overlap, so a nanopublication in several of them is counted
     * once for each: the directory serves between {@link #getNanopubCount()}, the largest
     * store's count, and this many distinct nanopublications.
     *
     * @return the summed count, or null
     */
    public Long getNanopubCountSum() {
        return nanopubCountSum;
    }

    /**
     * Set what a directory reports about its stores.
     *
     * @param storeCount            the number of stores it lists, or null if unknown
     * @param unavailableStoreCount how many of them do not answer, or null if unknown
     * @param nanopubCountSum       their nanopublication counts added up, or null if unknown
     */
    public void setStoreCounts(Integer storeCount, Integer unavailableStoreCount, Long nanopubCountSum) {
        this.storeCount = storeCount;
        this.unavailableStoreCount = unavailableStoreCount;
        this.nanopubCountSum = nanopubCountSum;
    }

    /**
     * Get the nanopublication counts of this directory's stores that report one, each under what
     * identifies the store's content, so that a store served by several directories can be counted
     * once.
     *
     * @return the counts by store, empty if not a directory or none is known
     */
    public Map<String, Long> getStoreNanopubCounts() {
        return storeNanopubCounts;
    }

    /**
     * Set the nanopublication counts of this directory's stores.
     *
     * @param storeNanopubCounts the counts by what identifies each store's content
     */
    public void setStoreNanopubCounts(Map<String, Long> storeNanopubCounts) {
        this.storeNanopubCounts = Map.copyOf(storeNanopubCounts);
    }

    /**
     * Get the checksum of what this read-only registry serves, which identifies its content, or
     * null if it reports none: a live registry does not.
     *
     * @return the store checksum, or null
     */
    public String getStoreChecksum() {
        return storeChecksum;
    }

    /**
     * Set the checksum of what this read-only registry serves.
     *
     * @param storeChecksum the store checksum, or null
     */
    public void setStoreChecksum(String storeChecksum) {
        this.storeChecksum = storeChecksum;
    }

    /**
     * Whether some of the stores this directory lists do not answer.
     *
     * @return true if the number of unavailable stores is known and not zero
     */
    public boolean hasUnavailableStores() {
        return unavailableStoreCount != null && unavailableStoreCount > 0;
    }

    /**
     * Whether this directory's count is shown as the sum of several stores' counts.
     *
     * @return true if it lists at least two stores and their summed count is known
     */
    public boolean hasSummedCount() {
        return storeCount != null && storeCount >= 2 && nanopubCountSum != null;
    }

    /**
     * Describe the stores of a directory where its count does not already say it, or "" if their
     * number is unknown. With a summed count, only stores that do not answer are mentioned.
     *
     * @return e.g. "in 1 store", "3 stores, 1 unavailable" or "1 of 3 stores unavailable"
     */
    public String getStoresString() {
        if (storeCount == null) {
            return "";
        }
        if (hasSummedCount()) {
            return hasUnavailableStores() ? unavailableStoreCount + " of " + storeCount + " stores unavailable" : "";
        }
        String stores = switch (storeCount) {
            case 0 -> "no stores";
            case 1 -> "in 1 store";
            default -> storeCount + " stores";
        };
        return hasUnavailableStores() ? stores + ", " + unavailableStoreCount + " unavailable" : stores;
    }

    /**
     * Format the summed nanopublication count of a directory with several stores, or "" if it has
     * fewer or the sum is unknown: with one store, the sum is that store's count.
     *
     * @return e.g. "1,569,197"
     */
    public String getNanopubCountSumString() {
        if (!hasSummedCount()) {
            return "";
        }
        return String.format("%,d", nanopubCountSum);
    }

    /**
     * Get the distance from the monitor to the server as a formatted string, or "?" if unknown.
     * Only a known distance is cached, so an unknown one is retried once both locations are known.
     *
     * @return the distance string
     */
    public String getDistanceString() {
        if (distanceString == null) {
            Integer distKm = getDistanceInKm();
            if (distKm == null) {
                return "?";
            }
            distanceString = distKm + " km";
        }
        return distanceString;
    }

    /**
     * Get the distance from the monitor to the server in kilometers, or null if unknown.
     *
     * @return the distance in kilometers, or null
     */
    public Integer getDistanceInKm() {
        return distanceInKm(getIpInfo(), ServerList.get().getMonitorIpInfo());
    }

    /**
     * Get the distance between two locations in kilometers, or null if either location lacks coordinates.
     *
     * @param serverIpInfo  the server's location info (might be null)
     * @param monitorIpInfo the monitor's location info (might be null)
     * @return the distance in kilometers, or null
     */
    static Integer distanceInKm(ServerIpInfo serverIpInfo, ServerIpInfo monitorIpInfo) {
        if (serverIpInfo == null || monitorIpInfo == null || !serverIpInfo.hasCoordinates() || !monitorIpInfo.hasCoordinates()) {
            return null;
        }
        return (int) calculateDistance(serverIpInfo.getLatitude(), serverIpInfo.getLongitude(),
                monitorIpInfo.getLatitude(), monitorIpInfo.getLongitude());
    }

    /**
     * The ip-api.com fields to ask for. The parameter is needed for "continent", which ip-api
     * leaves out of its default response; asking for anything at all then means asking for
     * everything {@link ServerIpInfo} reads, so the rest of the list has to stay in step with
     * that class.
     */
    private static final String IP_API_FIELDS = "status,message,continent,country,city,lat,lon,query";

    /**
     * The ip-api.com request for a host, asking for exactly the fields {@link ServerIpInfo}
     * reads.
     *
     * @param host the hostname or IP address to look up
     * @return the request URL
     */
    static String ipApiUrl(String host) {
        return ipApiBaseUrl + host + "?fields=" + IP_API_FIELDS;
    }

    private static final String DEFAULT_IP_API_BASE_URL = "http://ip-api.com/json/";

    private static volatile String ipApiBaseUrl = DEFAULT_IP_API_BASE_URL;

    /**
     * Send geolocation lookups to another ip-api.com compatible service.
     *
     * @param baseUrl the URL the host is appended to, or null for ip-api.com itself
     */
    static void setIpApiBaseUrl(String baseUrl) {
        ipApiBaseUrl = baseUrl == null ? DEFAULT_IP_API_BASE_URL : baseUrl;
    }

    private static final Map<String, ServerIpInfo> ipInfoMap = new ConcurrentHashMap<>();
    private static final Map<String, Long> ipInfoFetchedAt = new ConcurrentHashMap<>();

    /**
     * Record the geolocation info of a host as if it had just been fetched, so that
     * {@link #fetchIpInfo(String)} answers from the cache for the next {@link #IP_INFO_TTL_MS}
     * instead of asking ip-api.com.
     *
     * @param host the hostname or IP address
     * @param info the geolocation info to answer with
     */
    static void cacheIpInfo(String host, ServerIpInfo info) {
        ipInfoMap.put(host, info);
        ipInfoFetchedAt.put(host, System.currentTimeMillis());
    }

    /**
     * Get the geolocation info last looked up for a host, without looking anything up.
     *
     * @param host the hostname or IP address, or null
     * @return the geolocation info (never null; empty if none was obtained yet)
     */
    static ServerIpInfo knownIpInfo(String host) {
        ServerIpInfo known = host == null ? null : ipInfoMap.get(host);
        return known == null ? ServerIpInfo.empty : known;
    }

    /**
     * Forget the geolocation info of all hosts but the given ones, so that hosts that are no
     * longer monitored do not pile up: anybody can announce any number of them over time.
     *
     * @param hosts the hosts to keep the geolocation info of
     */
    static void retainIpInfo(Set<String> hosts) {
        ipInfoMap.keySet().retainAll(hosts);
        ipInfoFetchedAt.keySet().retainAll(hosts);
    }

    /**
     * Fetch IP-based geolocation info for the given host using the ip-api.com service.
     * <p>
     * The result is cached per host and the remote service is queried at most once per host
     * per {@link #IP_INFO_TTL_MS} (10 minutes). The attempt timestamp is recorded up front, so
     * a failed lookup (e.g. when ip-api.com rate-limits us) is throttled the same way and is not
     * retried on every scan; within the throttle window the last known value is returned, or
     * {@link ServerIpInfo#empty} if none was obtained yet.
     *
     * @param host the hostname or IP address to look up
     * @return the ServerIpInfo object with geolocation data (never null)
     * @throws IOException        if an I/O error occurs
     * @throws URISyntaxException if the constructed URI is invalid
     */
    public static ServerIpInfo fetchIpInfo(String host) throws IOException, URISyntaxException {
        if (!MonitorConf.get().isGeoIpInfoEnabled()) {
            return ServerIpInfo.empty;
        }
        Long fetchedAt = ipInfoFetchedAt.get(host);
        if (fetchedAt != null && System.currentTimeMillis() - fetchedAt < IP_INFO_TTL_MS) {
            ServerIpInfo cached = ipInfoMap.get(host);
            logger.debug("Using cached IP info for host '{}' (last fetched {} ms ago)", host, System.currentTimeMillis() - fetchedAt);
            return cached == null ? ServerIpInfo.empty : cached;
        }
        ipInfoFetchedAt.put(host, System.currentTimeMillis());
        ServerIpInfo serverIpInfo;
        URL geoipUrl = new URI(ipApiUrl(host)).toURL();
        HttpURLConnection con = null;
        try {
            con = (HttpURLConnection) geoipUrl.openConnection();
            con.setConnectTimeout(IP_LOOKUP_TIMEOUT_MS);
            con.setReadTimeout(IP_LOOKUP_TIMEOUT_MS);
            serverIpInfo = new Gson().fromJson(new InputStreamReader(con.getInputStream()), ServerIpInfo.class);
            ipInfoMap.put(host, serverIpInfo);
            logger.debug("Fetched fresh IP info for host '{}'", host);
        } finally {
            if (con != null) {
                con.disconnect();
            }
        }
        return serverIpInfo;
    }

    private static double calculateDistance(double lat1, double lng1, double lat2, double lng2) {
        double earthRadius = 6371.0;
        double latD = Math.toRadians(lat2 - lat1);
        double lngD = Math.toRadians(lng2 - lng1);
        double sinLatD = Math.sin(latD / 2);
        double sinLngD = Math.sin(lngD / 2);
        double a = Math.pow(sinLatD, 2) + Math.pow(sinLngD, 2) * Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2));
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return earthRadius * c;
    }

}
