package ch.tkuhn.nanopub.monitor;

import ch.tkuhn.nanopub.monitor.ApprovedAccounts.Announcer;
import com.google.common.collect.ImmutableList;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.nanopub.extra.services.ApiResponse;
import org.nanopub.extra.services.ApiResponseEntry;
import org.nanopub.extra.services.QueryAccess;
import org.nanopub.extra.services.QueryRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Serializable;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A list of nanopublication servers, fetched from a central registry API. Unless the monitor
 * is set up otherwise, a service is on it only if an approved account announces it.
 */
public class ServerList implements Serializable {

    private static final long serialVersionUID = -6272932136983159574L;
    private static final Logger logger = LoggerFactory.getLogger(ServerList.class);

    private static ServerList serverList;

    /**
     * Get the singleton instance of the ServerList.
     *
     * @return the ServerList instance
     */
    public static synchronized ServerList get() {
        if (serverList == null) {
            serverList = new ServerList();
        }
        return serverList;
    }

    private static final Map<NanopubService, ServerData> servers = new ConcurrentHashMap<>();

    private ServerList() {
        refresh();
    }

    /**
     * Where the list learns which services the network announces. Implemented by the registry API
     * query outside of tests.
     */
    @FunctionalInterface
    interface ServiceSource {

        /**
         * @return the announced services
         * @throws Exception if they cannot be fetched
         */
        List<NanopubService> fetchServices() throws Exception;

        /**
         * Say who announces a service that the latest {@link #fetchServices()} returned.
         *
         * @param service the service
         * @return the agents whose approved accounts announce it; empty if the source does not
         * check who announces a service
         */
        default List<Announcer> announcersOf(NanopubService service) {
            return List.of();
        }
    }

    private static final String SERVICES_QUERY_ID = "RAorkjih6fAwpfjDtvCaIyIkqGNHqBOqukILXGbWfhMpI/get-services";

    private static volatile ServiceSource serviceSource = new ApiServiceSource();

    /**
     * Replace the singleton with a list that learns its services from the given source instead of
     * the registry API, and forget which test-instance candidates were probed.
     *
     * @param source where every later refresh fetches the services from
     * @return the new ServerList instance, filled from the source
     */
    static synchronized ServerList resetTo(ServiceSource source) {
        servers.clear();
        announcers.clear();
        testInstanceProbedAt.clear();
        unannouncedSince.clear();
        serviceSource = source;
        serverList = new ServerList();
        return serverList;
    }

    /**
     * Replace the singleton with a list of exactly the given services, as announced by a source
     * that keeps announcing them.
     *
     * @param services the services to track
     * @return the new ServerList instance
     */
    static ServerList resetTo(List<NanopubService> services) {
        return resetTo(() -> services);
    }

    /**
     * Get the tracked data of the given service.
     *
     * @param ns the service
     * @return its server data, or null if the service is not tracked
     */
    ServerData getServerData(NanopubService ns) {
        return servers.get(ns);
    }

    /**
     * Get an immutable list of all server data entries.
     *
     * @return list of ServerData
     */
    public List<ServerData> getServerData() {
        return ImmutableList.copyOf(servers.values());
    }

    /**
     * Get a sorted list of all server data entries.
     * Sorting is done by service type IRI (descending), then test instances after the others,
     * then read-only registries after the live ones, then by IP address (ascending), then by
     * service IRI (ascending).
     *
     * @return sorted list of ServerData
     */
    public List<ServerData> getSortedServerData() {
        List<ServerData> s = new ArrayList<ServerData>(servers.values());
        Collections.sort(s, new Comparator<ServerData>() {
            @Override
            public int compare(ServerData o1, ServerData o2) {
                if (!o1.getService().getTypeIri().equals(o2.getService().getTypeIri())) {
                    return o2.getService().getTypeIri().toString().compareTo(o1.getService().getTypeIri().toString());
                }
                if (o1.isTestInstance() != o2.isTestInstance()) {
                    return o1.isTestInstance() ? 1 : -1;
                }
                if (o1.isReadOnly() != o2.isReadOnly()) {
                    return o1.isReadOnly() ? 1 : -1;
                }
                if (o1.getIpInfo() == null || o1.getIpInfo().getIp() == null) return -1;
                if (o2.getIpInfo() == null || o2.getIpInfo().getIp() == null) return 1;
                if (o1.getIpInfo().getIp().equals(o2.getIpInfo().getIp())) {
                    return o1.getServiceId().compareTo(o2.getServiceId());
                }
                return o1.getIpInfo().getIp().compareTo(o2.getIpInfo().getIp());
            }
        });
        return s;
    }

    /**
     * Get the number of servers in the list.
     *
     * @return the server count
     */
    public int getServerCount() {
        return servers.size();
    }

    /**
     * Get the hash reported by the largest number of registries running the given setting,
     * where a registry's hash is the one it is compared by
     * ({@link ServerData#getComparableTrustHash()}: its trust network hash, or its trust state
     * hash if it reports no network hash). Used as the consensus value within a setting cohort:
     * registries with the same setting but a different hash are flagged as outliers. Comparing
     * hashes across different settings is not meaningful, so the calculation is scoped per setting.
     * <p>
     * A read-only registry has no say in it, whatever it reports. It computes no trust state and
     * publishes the hash of an empty one, the same on every read-only registry, so a few of them
     * built with the setting of a live registry would otherwise tie with it or outvote it.
     * The same goes for a registry whose trust calculation is switched off: its hash covers
     * the accounts it was given by hand and not the network of the setting.
     *
     * @param setting the registry setting (trusty URI); if null, the result is null
     * @return the majority hash for the cohort, or null if the cohort has none
     */
    public String getMajorityTrustStateHashForSetting(String setting) {
        if (setting == null) return null;
        Map<String, Integer> counts = new HashMap<>();
        for (ServerData sd : servers.values()) {
            if (!sd.hasServiceTypePrefix(NanopubService.NANOPUB_REGISTRY_TYPE_IRI)) continue;
            if (!sd.isComparedByTrustHash()) continue;
            if (!setting.equals(sd.getCurrentSetting())) continue;
            String h = sd.getComparableTrustHash();
            if (h == null) continue;
            counts.merge(h, 1, Integer::sum);
        }
        return majorityKey(counts);
    }

    /**
     * Get the loaded-nanopub checksum reported by the largest number of query instances in the
     * given test cohort. Used as the consensus value for query instances: those with the same
     * test-instance status but a different checksum are flagged as outliers. Query instances do
     * not expose a setting, so consensus is scoped by test-instance status instead — test and
     * non-test instances load from different networks, so comparing their checksums across that
     * boundary is not meaningful.
     *
     * @param testInstance whether to consider the test cohort (true) or the non-test cohort (false)
     * @return the majority loaded-nanopub checksum for the cohort, or null if the cohort has none
     */
    public String getMajorityLoadedNanopubChecksum(boolean testInstance) {
        Map<String, Integer> counts = new HashMap<>();
        for (ServerData sd : servers.values()) {
            if (!sd.hasServiceTypePrefix(NanopubService.NANOPUB_QUERY_TYPE_IRI)) continue;
            if (sd.isTestInstance() != testInstance) continue;
            String h = sd.getLoadedNanopubChecksum();
            if (h == null) continue;
            counts.merge(h, 1, Integer::sum);
        }
        return majorityKey(counts);
    }

    /**
     * Return the key with the strictly highest count in the given map, or null if the map is
     * empty or its highest count is shared. A cohort that splits evenly has no majority to
     * measure its members against, and picking one of the tied values would label the others
     * outliers on nothing more than map iteration order.
     */
    static String majorityKey(Map<String, Integer> counts) {
        String majority = null;
        int best = 0;
        boolean tied = false;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (e.getValue() > best) {
                best = e.getValue();
                majority = e.getKey();
                tied = false;
            } else if (e.getValue() == best) {
                tied = true;
            }
        }
        return tied ? null : majority;
    }

    /**
     * Classify a server's reported hash against the consensus of its cohort. For registries, the
     * hash is the trust network hash (or, for a registry that reports none, the trust state hash)
     * and the cohort is registries running the same setting; for query
     * instances, the hash is the loaded-nanopub checksum and the cohort is query instances with the
     * same test-instance status. Returns "consensus" if it matches the cohort majority, "outlier"
     * if it differs, or null if the server reports no comparable hash (or, for registries, no
     * setting). A read-only registry is never compared, as it computes no trust state, and
     * neither is one whose trust calculation is switched off.
     *
     * @param sd the server data
     * @return "consensus", "outlier", or null
     */
    public String getHashGroupLabel(ServerData sd) {
        if (sd.hasServiceTypePrefix(NanopubService.NANOPUB_REGISTRY_TYPE_IRI)) {
            if (!sd.isComparedByTrustHash()) return null;
            String h = sd.getComparableTrustHash();
            if (h == null) return null;
            String setting = sd.getCurrentSetting();
            if (setting == null) return null;
            String majority = getMajorityTrustStateHashForSetting(setting);
            if (majority == null) return null;
            return h.equals(majority) ? "consensus" : "outlier";
        }
        if (sd.hasServiceTypePrefix(NanopubService.NANOPUB_QUERY_TYPE_IRI)) {
            String h = sd.getLoadedNanopubChecksum();
            if (h == null) return null;
            String majority = getMajorityLoadedNanopubChecksum(sd.isTestInstance());
            if (majority == null) return null;
            return h.equals(majority) ? "consensus" : "outlier";
        }
        return null;
    }

    /**
     * Get the IP information of the monitor server, as last looked up by
     * {@link #refreshMonitorIpInfo()}. This never looks anything up itself: it is called while
     * answering web requests, which must not wait for ip-api.com.
     *
     * @return the ServerIpInfo of the monitor server (never null; empty if it is not known yet)
     */
    public ServerIpInfo getMonitorIpInfo() {
        return ServerData.knownIpInfo("");
    }

    /**
     * Look up the IP information of the monitor server, until it is known with coordinates.
     * Each call until then fetches it again, which {@link ServerData#fetchIpInfo(String)}
     * throttles. Called by the scanner at the start of a scan cycle.
     */
    void refreshMonitorIpInfo() {
        if (getMonitorIpInfo().hasCoordinates()) {
            return;
        }
        try {
            ServerData.fetchIpInfo("");
        } catch (Exception ex) {
            logger.error("Could not fetch monitor IP info", ex);
        }
    }

    private static boolean isSameTestableKind(NanopubService a, NanopubService b) {
        for (IRI kind : List.of(NanopubService.NANOPUB_REGISTRY_TYPE_IRI, NanopubService.NANOPUB_QUERY_TYPE_IRI)) {
            if (a.hasTypePrefix(kind) && b.hasTypePrefix(kind)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Refresh the server list by fetching data from the central registry API.
     * This method updates the internal list of servers: it starts tracking the newly announced
     * services and stops tracking those that have not been announced for
     * {@link #DROP_UNANNOUNCED_AFTER_MS}.
     */
    public void refresh() {
        refresh(System.currentTimeMillis());
    }

    /**
     * How long a tracked service may go unannounced before the list stops tracking it. A service
     * stops being announced when the nanopublication that introduced it is retracted, for
     * example to replace it with one that introduces the service under a corrected URL. Each
     * refresh asks one randomly chosen Query instance, and one that has not yet loaded a newly
     * introduced service leaves it out while the others announce it, so a service is dropped
     * only if every refresh over this whole period leaves it out.
     */
    static final long DROP_UNANNOUNCED_AFTER_MS = 10 * 60 * 1000;

    private static final Map<NanopubService, Long> unannouncedSince = new ConcurrentHashMap<>();

    private static final Map<NanopubService, List<Announcer>> announcers = new ConcurrentHashMap<>();

    /**
     * Get the agents who announce a service, as the latest refresh that announced it said. A
     * test instance is never announced itself (see {@link #addTestInstances(TestInstanceProbe)}),
     * so it has the announcers of the services it mirrors.
     *
     * @param service the service
     * @return the agents, in the order of their IRIs; empty if the monitor does not check who
     * announces a service
     */
    public List<Announcer> getAnnouncers(NanopubService service) {
        List<Announcer> direct = announcers.get(service);
        if (direct != null) {
            return direct;
        }
        String url = service.getServiceIri().stringValue();
        Map<String, Announcer> mirrored = new TreeMap<>();
        for (Map.Entry<NanopubService, List<Announcer>> entry : announcers.entrySet()) {
            NanopubService announced = entry.getKey();
            // Of the same kind, whatever the version of the type: services announced under two
            // versions of a type share one test instance (see testInstanceCandidates()).
            if (!isSameTestableKind(announced, service)) {
                continue;
            }
            if (url.equals(testInstanceUrl(announced.getServiceIri().stringValue()))) {
                for (Announcer a : entry.getValue()) {
                    mirrored.putIfAbsent(a.agent(), a);
                }
            }
        }
        return List.copyOf(mirrored.values());
    }

    /**
     * Refresh the server list as of the given time. An answer that announces no services at all
     * is not taken as the network having none: a Query instance that lacks the data answers with
     * an empty result rather than an error, so such an answer adds nothing and drops nothing.
     *
     * @param now the current time, in milliseconds since the epoch
     */
    void refresh(long now) {
        List<NanopubService> announced;
        try {
            announced = serviceSource.fetchServices();
        } catch (Exception ex) {
            logger.error("Could not refresh server list from API query '{}'", SERVICES_QUERY_ID, ex);
            return;
        }
        if (announced.isEmpty()) {
            logger.warn("API query '{}' announced no services; keeping the {} known ones", SERVICES_QUERY_ID, servers.size());
            return;
        }
        int newCount = 0;
        for (NanopubService ns : announced) {
            if (addIfNew(ns)) {
                newCount++;
            }
            if (servers.containsKey(ns)) {
                announcers.put(ns, serviceSource.announcersOf(ns));
            }
        }
        if (servers.size() >= MAX_SERVICES) {
            logger.warn("Monitoring {} services, which is the most this monitor takes on; any further ones announced are left out", servers.size());
        }
        int droppedCount = dropUnannounced(announced, now);
        logger.debug("Server list refreshed from '{}': {} new servers found, {} dropped, {} total", SERVICES_QUERY_ID,
                newCount, droppedCount, servers.size());
    }

    /**
     * Stop tracking the services that no refresh has announced for
     * {@link #DROP_UNANNOUNCED_AFTER_MS}, and note since when the others still tracked have been
     * missing. A test instance is never announced itself, so it counts as announced for as long
     * as the service it mirrors is.
     *
     * @param announced the services the latest refresh announced
     * @param now       the current time, in milliseconds since the epoch
     * @return the number of services no longer tracked
     */
    private static int dropUnannounced(List<NanopubService> announced, long now) {
        Set<NanopubService> announcedSet = new HashSet<>(announced);
        Set<String> mirroredUrls = new HashSet<>();
        for (NanopubService ns : announced) {
            if (mayHaveTestInstance(ns)) {
                String url = testInstanceUrl(ns.getServiceIri().stringValue());
                if (url != null) {
                    mirroredUrls.add(url);
                }
            }
        }
        int droppedCount = 0;
        for (NanopubService ns : servers.keySet()) {
            if (announcedSet.contains(ns) || mirroredUrls.contains(ns.getServiceIri().stringValue())) {
                unannouncedSince.remove(ns);
                continue;
            }
            long since = unannouncedSince.computeIfAbsent(ns, k -> now);
            if (now - since >= DROP_UNANNOUNCED_AFTER_MS) {
                servers.remove(ns);
                announcers.remove(ns);
                unannouncedSince.remove(ns);
                droppedCount++;
                logger.info("No longer monitoring {}: not announced for {} minutes", ns, (now - since) / 60000);
            }
        }
        if (droppedCount > 0) {
            // Keep the locations of the hosts still monitored, and that of the monitor itself.
            Set<String> hosts = new HashSet<>();
            hosts.add("");
            for (ServerData sd : servers.values()) {
                if (sd.getHost() != null) {
                    hosts.add(sd.getHost());
                }
            }
            ServerData.retainIpInfo(hosts);
        }
        return droppedCount;
    }

    /**
     * Asks whether a service of the candidate's type is running at its URL and says it is a
     * test instance. Implemented by the scanner, which owns the HTTP client.
     */
    @FunctionalInterface
    interface TestInstanceProbe {

        /**
         * @param candidate the candidate test instance, with the type of the service it mirrors
         * @return true if a service of that type answers there and reports itself as a test instance
         */
        boolean isTestInstance(NanopubService candidate);
    }

    /**
     * How long to leave a candidate alone after a probe found nothing there. A discovered test
     * instance joins the server list for good, so this only paces the misses: most services
     * have no test counterpart, and their candidate URL would otherwise be probed every scan.
     */
    private static final long TEST_INSTANCE_PROBE_INTERVAL_MS = 10 * 60 * 1000;

    /**
     * How long one pass may go on starting new probes for test instances. The candidates are
     * probed one after the other before the scan of the known servers, and their URLs derive
     * from announced ones, so a number of them that answer slowly could otherwise hold up every
     * scan. The candidates a pass does not get to are probed by the next ones.
     */
    static final long TEST_INSTANCE_DISCOVERY_BUDGET_MS = 30 * 1000;

    private static final Map<String, Long> testInstanceProbedAt = new ConcurrentHashMap<>();

    /**
     * Add the test instances of the registries and Query instances the network announces. A
     * test deployment is
     * deliberately not announced in a service intro nanopublication — it would then be
     * indistinguishable from a production service to everything reading that list — so it
     * cannot be found by the query above. It is reachable by convention, at the announced
     * service's URL with "test." in front of the host, and the probe keeps only those
     * candidates where a service of the same type answers and reports itself as a test
     * instance. The convention only proposes where to look; the service itself decides what
     * is added.
     *
     * @param probe the probe to confirm a candidate with
     * @return the number of test instances newly added to the list
     */
    int addTestInstances(TestInstanceProbe probe) {
        return addTestInstances(probe, TEST_INSTANCE_DISCOVERY_BUDGET_MS);
    }

    /**
     * Add the test instances as {@link #addTestInstances(TestInstanceProbe)} does, starting no
     * further probe once the given time has been spent.
     *
     * @param probe    the probe to confirm a candidate with
     * @param budgetMs how long to go on starting probes, in milliseconds
     * @return the number of test instances newly added to the list
     */
    int addTestInstances(TestInstanceProbe probe, long budgetMs) {
        int newCount = 0;
        int probedCount = 0;
        long startedAt = System.currentTimeMillis();
        List<NanopubService> candidates = testInstanceCandidates(servers.keySet());
        // Forget the probes of what is no candidate any more, so that they do not pile up.
        Set<String> candidateUrls = new HashSet<>();
        for (NanopubService candidate : candidates) {
            candidateUrls.add(candidate.getServiceIri().stringValue());
        }
        testInstanceProbedAt.keySet().retainAll(candidateUrls);
        for (NanopubService candidate : candidates) {
            String url = candidate.getServiceIri().stringValue();
            Long probedAt = testInstanceProbedAt.get(url);
            if (probedAt != null && System.currentTimeMillis() - probedAt < TEST_INSTANCE_PROBE_INTERVAL_MS) {
                continue;
            }
            // Never before the first probe, so that every pass gets somewhere.
            if (probedCount > 0 && System.currentTimeMillis() - startedAt >= budgetMs) {
                break;
            }
            probedCount++;
            testInstanceProbedAt.put(url, System.currentTimeMillis());
            if (!probe.isTestInstance(candidate)) {
                continue;
            }
            if (addIfNew(candidate)) {
                newCount++;
                logger.info("Monitoring test instance {}, found from the announced service it mirrors", url);
            }
        }
        return newCount;
    }

    /**
     * The test-instance URLs worth probing, given the services already known: one per announced
     * registry or Query instance, minus the ones already in the list and minus the services that
     * are themselves test instances. Each candidate keeps the service type of the service it was
     * derived from.
     *
     * @param known the services already in the list
     * @return the candidates to probe, without duplicates
     */
    static List<NanopubService> testInstanceCandidates(Collection<NanopubService> known) {
        Set<String> knownUrls = new HashSet<>();
        for (NanopubService ns : known) {
            knownUrls.add(ns.getServiceIri().stringValue());
        }
        List<NanopubService> candidates = new ArrayList<>();
        Set<String> proposed = new HashSet<>();
        for (NanopubService ns : known) {
            if (!mayHaveTestInstance(ns)) {
                continue;
            }
            String url = testInstanceUrl(ns.getServiceIri().stringValue());
            // Candidates are deduplicated by URL rather than by service: services announced
            // under two versions of the type IRI share one host, and so one test instance.
            if (url == null || knownUrls.contains(url) || !proposed.add(url)) {
                continue;
            }
            candidates.add(new NanopubService(vf.createIRI(url), ns.getTypeIri()));
        }
        return candidates;
    }

    /**
     * Whether a service is of a kind whose test instances can be discovered: a registry or a
     * Query instance, the two that say in their responses whether they are test instances.
     *
     * @param service the announced service
     * @return true if its test counterpart is worth probing for
     */
    static boolean mayHaveTestInstance(NanopubService service) {
        return service.hasTypePrefix(NanopubService.NANOPUB_REGISTRY_TYPE_IRI)
                || service.hasTypePrefix(NanopubService.NANOPUB_QUERY_TYPE_IRI);
    }

    /**
     * Where a service's test counterpart is deployed by convention: the same URL with "test." in
     * front of the host.
     *
     * @param serviceUrl the announced service URL
     * @return the candidate URL, or null if the service is already a test instance or its URL
     * names no host to prefix
     */
    static String testInstanceUrl(String serviceUrl) {
        try {
            URI uri = new URI(serviceUrl);
            String host = uri.getHost();
            if (host == null || host.startsWith("test.")) {
                return null;
            }
            return new URI(uri.getScheme(), uri.getUserInfo(), "test." + host, uri.getPort(),
                    uri.getPath(), uri.getQuery(), uri.getFragment()).toString();
        } catch (URISyntaxException ex) {
            logger.warn("Could not derive a test-instance URL from '{}'", serviceUrl, ex);
            return null;
        }
    }

    private static final ValueFactory vf = SimpleValueFactory.getInstance();

    /**
     * Start tracking the given service unless it is already known.
     *
     * @param ns the service
     * @return true if it was added, false if it was already in the list
     */
    private static boolean addIfNew(NanopubService ns) {
        if (servers.containsKey(ns)) {
            return false;
        }
        if (servers.size() >= MAX_SERVICES) {
            return false;
        }
        return servers.putIfAbsent(ns, new ServerData(ns, null)) == null;
    }

    /**
     * The services the network announces, as the registry API lists them. Unless the monitor
     * is set up to list whatever is announced, it keeps the services announced with a key of an
     * approved account and remembers whose they are.
     */
    private static final class ApiServiceSource implements ServiceSource {

        private volatile Map<NanopubService, List<Announcer>> latest = Map.of();

        @Override
        public List<NanopubService> fetchServices() throws Exception {
            if (!MonitorConf.get().approvedAnnouncersOnly()) {
                latest = Map.of();
                return toServices(QueryAccess.get(new QueryRef(SERVICES_QUERY_ID)));
            }
            // Before the query, so that without an account list the query is not made at all.
            ApprovedAccounts accounts = ApprovedAccounts.get(System.currentTimeMillis());
            Map<NanopubService, List<Announcer>> announced =
                    toAnnouncedServices(QueryAccess.get(new QueryRef(SERVICES_QUERY_ID)), accounts);
            latest = announced;
            return new ArrayList<>(announced.keySet());
        }

        @Override
        public List<Announcer> announcersOf(NanopubService service) {
            return latest.getOrDefault(service, List.of());
        }
    }

    /**
     * The largest number of services the monitor tracks. Anybody can announce a service, and
     * each one is probed in every scan, so their number has to have a limit. The network
     * announces a few dozen, which leaves this far out of reach of normal operation. Services
     * already tracked are never pushed out by newly announced ones: once the limit is reached,
     * it is the new ones that are left out.
     */
    static final int MAX_SERVICES = 500;

    /**
     * The longest service or service type IRI the monitor accepts. Real ones have well under a
     * hundred characters.
     */
    static final int MAX_IRI_LENGTH = 500;

    private static volatile int lastIgnoredCount;
    private static volatile int lastUnapprovedCount;

    /**
     * Read the services out of a response to the services query, keeping those that an
     * approved account announces. Anybody can publish a nanopublication that announces a
     * service, and the router sends requests to what the monitor lists, so a row counts only
     * if the key that signed its nanopublication belongs to an account the network approves.
     * A service that several nanopublications announce is kept if one of them counts.
     *
     * @param resp     the API response, with a "service", a "serviceType" and a "pubkey" column
     * @param accounts the approved accounts
     * @return the services in the order of their first row that counts, each with the agents
     * who announce it, in the order of their IRIs
     */
    static Map<NanopubService, List<Announcer>> toAnnouncedServices(ApiResponse resp, ApprovedAccounts accounts) {
        Map<NanopubService, Map<String, Announcer>> found = new LinkedHashMap<>();
        Set<NanopubService> unapproved = new HashSet<>();
        int ignoredCount = 0;
        for (ApiResponseEntry e : resp.getData()) {
            NanopubService service;
            try {
                service = toService(e.get("service"), e.get("serviceType"));
            } catch (Exception ex) {
                ignoredCount++;
                logger.debug("Ignoring an announced service: {}", ex.getMessage());
                continue;
            }
            List<Announcer> by = accounts.announcersOf(e.get("pubkey"));
            if (by.isEmpty()) {
                unapproved.add(service);
                logger.debug("Leaving out an announcement of {}: its key belongs to no approved account", service);
                continue;
            }
            Map<String, Announcer> agents = found.computeIfAbsent(service, k -> new TreeMap<>());
            for (Announcer a : by) {
                agents.putIfAbsent(a.agent(), a);
            }
        }
        reportIgnored(ignoredCount, resp.getData().size());
        unapproved.removeAll(found.keySet());
        if (unapproved.size() != lastUnapprovedCount) {
            // Said only when it changes, like the count above.
            if (!unapproved.isEmpty()) {
                logger.warn("Leaving out {} announced services, which no approved account announces", unapproved.size());
            }
            lastUnapprovedCount = unapproved.size();
        }
        Map<NanopubService, List<Announcer>> services = new LinkedHashMap<>();
        for (Map.Entry<NanopubService, Map<String, Announcer>> entry : found.entrySet()) {
            services.put(entry.getKey(), List.copyOf(entry.getValue().values()));
        }
        return services;
    }

    private static void reportIgnored(int ignoredCount, int rowCount) {
        if (ignoredCount != lastIgnoredCount) {
            // Said only when it changes: the same rows come back with every refresh.
            if (ignoredCount > 0) {
                logger.warn("Ignoring {} of the {} announced services, which are not valid", ignoredCount, rowCount);
            }
            lastIgnoredCount = ignoredCount;
        }
    }

    /**
     * Read the services out of a response to the services query. The rows come from
     * nanopublications that anybody can publish, so each one is checked on its own and left
     * out if it does not describe a service at an HTTP(S) URL: one bad row must not make the
     * whole answer unusable.
     *
     * @param resp the API response, with a "service" and a "serviceType" column
     * @return one service per valid row
     */
    static List<NanopubService> toServices(ApiResponse resp) {
        List<NanopubService> services = new ArrayList<>();
        int ignoredCount = 0;
        for (ApiResponseEntry e : resp.getData()) {
            try {
                services.add(toService(e.get("service"), e.get("serviceType")));
            } catch (Exception ex) {
                ignoredCount++;
                logger.debug("Ignoring an announced service: {}", ex.getMessage());
            }
        }
        reportIgnored(ignoredCount, resp.getData().size());
        return services;
    }

    /**
     * Read one service out of a row of the services query.
     *
     * @param service     the service IRI
     * @param serviceType the service type IRI
     * @return the service
     * @throws IllegalArgumentException if either is not an HTTP(S) IRI of acceptable length, or
     *                                  the service IRI names no host or comes with user info
     */
    static NanopubService toService(String service, String serviceType) {
        URI serviceUri = httpUri(service, "service");
        if (serviceUri.getHost() == null) {
            throw new IllegalArgumentException("service IRI '" + service + "' names no host");
        }
        if (serviceUri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("service IRI for host '" + serviceUri.getHost() + "' comes with user info");
        }
        httpUri(serviceType, "service type");
        return new NanopubService(vf.createIRI(service), vf.createIRI(serviceType));
    }

    private static URI httpUri(String iri, String what) {
        if (iri == null) {
            throw new IllegalArgumentException("no " + what + " IRI");
        }
        if (iri.length() > MAX_IRI_LENGTH) {
            throw new IllegalArgumentException(what + " IRI of " + iri.length() + " characters is too long");
        }
        URI uri;
        try {
            uri = new URI(iri);
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException(what + " IRI '" + iri + "' is not valid", ex);
        }
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException(what + " IRI '" + iri + "' is not an HTTP(S) IRI");
        }
        return uri;
    }

}
