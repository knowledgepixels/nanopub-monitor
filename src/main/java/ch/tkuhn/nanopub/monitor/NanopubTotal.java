package ch.tkuhn.nanopub.monitor;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The nanopublications the monitored services hold, added up over the sets they serve. Services
 * that copy one another count once, by the largest count among them: the live registries, and the
 * legacy nanopub servers. Each read-only store counts once, however many directories and
 * registries serve it, told apart by the checksum of its content. Query services, which load
 * what the registries hold, and test instances are left out.
 * <p>
 * Those sets can still overlap, so the total can include duplicates. The largest of them is the
 * number of distinct nanopublications there surely are.
 *
 * @param total         the counts of all sets added up
 * @param atLeastUnique the count of the largest set
 */
public record NanopubTotal(long total, long atLeastUnique) implements Serializable {

    /**
     * Add up the nanopublications of the given services.
     *
     * @param servers the services
     * @return the total, or null if no service reports a count
     */
    public static NanopubTotal of(Collection<ServerData> servers) {
        Long liveRegistries = null;
        Long legacyServers = null;
        Map<String, Long> stores = new HashMap<>();
        for (ServerData d : servers) {
            if (d.isTestInstance()) {
                continue;
            }
            Long count = d.getNanopubCount();
            if (d.hasServiceTypePrefix(NanopubService.NANOPUB_REGISTRY_TYPE_IRI)) {
                if (d.isDirectory()) {
                    stores.putAll(d.getStoreNanopubCounts());
                } else if (d.isReadOnly()) {
                    if (count != null) {
                        stores.put(d.getStoreChecksum() != null ? d.getStoreChecksum() : d.getServiceId(), count);
                    }
                } else {
                    liveRegistries = max(liveRegistries, count);
                }
            } else if (d.hasServiceType(NanopubService.NANOPUB_SERVER_TYPE_IRI)) {
                legacyServers = max(legacyServers, count);
            }
        }
        List<Long> sets = new ArrayList<>(stores.values());
        if (liveRegistries != null) {
            sets.add(liveRegistries);
        }
        if (legacyServers != null) {
            sets.add(legacyServers);
        }
        if (sets.isEmpty()) {
            return null;
        }
        long total = 0;
        long largest = 0;
        for (long count : sets) {
            total += count;
            largest = Math.max(largest, count);
        }
        return new NanopubTotal(total, largest);
    }

    private static Long max(Long a, Long b) {
        if (a == null) {
            return b;
        }
        return b == null ? a : Math.max(a, b);
    }

    /**
     * Whether some of the counted nanopublications might be duplicates, which is so when more than
     * one set is counted.
     *
     * @return true if the total can be larger than the number of distinct nanopublications
     */
    public boolean mightIncludeDuplicates() {
        return total > atLeastUnique;
    }

}
