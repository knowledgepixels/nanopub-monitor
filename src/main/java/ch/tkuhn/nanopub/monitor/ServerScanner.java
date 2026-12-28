package ch.tkuhn.nanopub.monitor;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.opencsv.CSVReader;
import com.opencsv.exceptions.CsvValidationException;
import org.apache.commons.lang.time.StopWatch;
import org.apache.http.Header;
import org.apache.http.HttpResponse;
import org.apache.http.client.HttpClient;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.utils.HttpClientUtils;
import org.apache.http.config.ConnectionConfig;
import org.apache.http.config.MessageConstraints;
import org.apache.http.conn.DnsResolver;
import org.apache.http.impl.conn.SystemDefaultDnsResolver;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.wicket.util.thread.ICode;
import org.apache.wicket.util.thread.Task;
import org.nanopub.extra.server.NanopubServerUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/**
 * A daemon task that periodically scans all registered nanopublication servers to check their status.
 */
public class ServerScanner implements ICode {

    private static ServerScanner singleton;
    private static Task scanTask;
    private static ScheduledExecutorService watchdog;
    private static Random random = new Random();
    private static volatile boolean daemonEnabled = true;
    private static volatile Long lastScanCompletedAt;

    /**
     * How long the scanner daemon may show no sign of life before it is restarted, on top of
     * the time it rests between two scans.
     */
    static final long RESTART_AFTER_MS = 10 * 60 * 1000;

    /**
     * How long a single probe may take from its request to the end of its response. The connect
     * and socket timeouts only limit the wait for the connection and for each read, so a server
     * that keeps sending, however slowly, would otherwise hold a scanner worker for as long as
     * it likes. Far above what a healthy service needs, which answers within a second or two.
     */
    static final long PROBE_DEADLINE_MS = 30 * 1000;

    /**
     * How much of a response body a probe reads at most. The largest body a probe reads in full
     * is a registry directory's info, with about 1 to 2 kB for each store it lists, so this
     * leaves room for a directory of around a thousand stores; all others are far smaller.
     */
    static final int MAX_BODY_BYTES = 2 * 1024 * 1024;

    /**
     * How many redirects a probe follows; the client's own default is 50. A working service
     * sends more than one might expect: a Nanodash behind a proxy has been seen to send four
     * in a row (to its page with a version number, by plain http, back to https, and on to
     * the next version), so three was too few. Every hop has to lead to a public address,
     * so this only limits how long a chain can keep a probe busy.
     */
    static final int MAX_REDIRECTS = 10;

    /**
     * How long a value a server reports about itself (version, hash, setting, status) may be;
     * anything beyond is cut off. These values are kept, shown on the page and exported. The
     * longest real ones are hashes and setting URIs, of well under a hundred characters.
     */
    static final int MAX_REPORTED_LENGTH = 200;

    /**
     * The longest response header line and the largest number of headers a probe accepts, as
     * the HTTP client would otherwise read headers of any size into memory.
     */
    private static final int MAX_HEADER_LINE_LENGTH = 16 * 1024;
    private static final int MAX_HEADER_COUNT = 200;

    /**
     * Allow or prevent {@link #initDaemon()} from starting the scanner daemon. Starting the
     * application starts the daemon, so tests that start it switch the daemon off to stay off
     * the network.
     *
     * @param enabled false to make {@link #initDaemon()} do nothing
     */
    static void setDaemonEnabled(boolean enabled) {
        daemonEnabled = enabled;
    }

    /**
     * Initialize and start the server scanner daemon if not already running, together with a
     * watchdog that restarts it if it has not shown signs of life for 10 minutes.
     */
    public static void initDaemon() {
        ensureRunning(System.currentTimeMillis());
    }

    /**
     * Start the scanner daemon unless it is running, or restart it if it has shown no sign of
     * life for {@link #RESTART_AFTER_MS}. Synchronized, so that concurrent callers cannot start
     * several scanners.
     *
     * @param now the current time, in milliseconds since the epoch
     */
    static synchronized void ensureRunning(long now) {
        if (!daemonEnabled) {
            return;
        }
        if (singleton != null) {
            // The scanner shows no sign of life while it rests between two scans either, which
            // the watchdog, checking every minute, must not take for a scanner that is stuck.
            long restMs = MonitorConf.get().getScanFreq() * 1000L;
            if (singleton.aliveAtTime + restMs + RESTART_AFTER_MS < now) {
                singleton.logger.info("Server-scanner daemon has shown no sign of life for over 10 minutes (last alive at {}); restarting it", new Date(singleton.aliveAtTime));
                // Stop the old scanner for good, rather than leaving its threads and its
                // connections behind, stuck wherever they were.
                scanTask.interrupt();
                singleton.shutdown();
                singleton = null;
            } else {
                return;
            }
        }
        scanTask = new Task("server-scanner");
        scanTask.setDaemon(true);
        singleton = new ServerScanner();
        scanTask.run(Duration.ofSeconds(MonitorConf.get().getScanFreq()), singleton);
        if (watchdog == null) {
            // Checks on the scanner every minute, whether or not anybody looks at the page.
            watchdog = Executors.newSingleThreadScheduledExecutor(r -> daemonThread(r, "server-scanner-watchdog"));
            watchdog.scheduleWithFixedDelay(ServerScanner::checkDaemon, 1, 1, TimeUnit.MINUTES);
        }
    }

    private static void checkDaemon() {
        try {
            initDaemon();
        } catch (RuntimeException ex) {
            // An exception would end the schedule, and with it the watchdog.
            LoggerFactory.getLogger(ServerScanner.class).error("Could not check on the server-scanner daemon", ex);
        }
    }

    /**
     * Stop the scanner daemon and its watchdog, if they are running.
     */
    static synchronized void stopDaemon() {
        if (watchdog != null) {
            watchdog.shutdownNow();
            watchdog = null;
        }
        if (singleton != null) {
            scanTask.interrupt();
            singleton.shutdown();
            singleton = null;
        }
    }

    /**
     * Get the scanner the daemon is running.
     *
     * @return the scanner, or null if the daemon is not running
     */
    static synchronized ServerScanner current() {
        return singleton;
    }

    /**
     * Get the time the last full scan cycle finished: every server on the list was probed. A
     * time that lies far back means the statuses are stale, whatever they say.
     *
     * @return the time in milliseconds since the epoch, or null if no cycle has finished yet
     */
    static Long getLastScanCompletedAt() {
        return lastScanCompletedAt;
    }

    private static Thread daemonThread(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    private Logger logger = LoggerFactory.getLogger(ServerScanner.class);
    private volatile long aliveAtTime;
    private final DnsResolver dnsResolver;
    private final long probeDeadlineMs;
    private final ScheduledThreadPoolExecutor deadlines;
    private volatile CloseableHttpClient client;
    private volatile ExecutorService workers;
    private volatile boolean shutDown;

    /**
     * Creates a scanner that logs to its own class logger until {@link #run(Logger)} hands it the task's.
     */
    ServerScanner() {
        this(configuredResolver(MonitorConf.get().probePrivateAddresses()), PROBE_DEADLINE_MS);
    }

    /**
     * The resolver for the hosts to probe: the one that refuses addresses that are not public,
     * unless the monitor is set up to watch a network of its own.
     *
     * @param probePrivateAddresses the 'probe-private-addresses' setting
     * @return the resolver
     */
    static DnsResolver configuredResolver(boolean probePrivateAddresses) {
        return probePrivateAddresses ? SystemDefaultDnsResolver.INSTANCE : PublicAddressResolver.INSTANCE;
    }

    /**
     * Creates a scanner that resolves hosts and limits its probes as given.
     *
     * @param dnsResolver     how to resolve the hosts to probe; outside of tests, the resolver
     *                        that refuses addresses that are not public
     * @param probeDeadlineMs how long a single probe may take, in milliseconds
     */
    ServerScanner(DnsResolver dnsResolver, long probeDeadlineMs) {
        this.dnsResolver = dnsResolver;
        this.probeDeadlineMs = probeDeadlineMs;
        deadlines = new ScheduledThreadPoolExecutor(1, r -> daemonThread(r, "server-scanner-deadlines"));
        deadlines.setRemoveOnCancelPolicy(true);
        stillAlive();
    }

    @Override
    public void run(Logger logger) {
        this.logger = logger;
        if (shutDown) {
            return;
        }
        logger.info("Starting nanopub server scan cycle");
        ServerList.get().refresh();
        stillAlive();
        // Looked up here and by the workers below, and never while answering a web request.
        ServerList.get().refreshMonitorIpInfo();
        // A fresh client per cycle, so each probe's response time includes setting up the
        // connection, as it always has. Closing it at the end closes every connection it opened;
        // an abandoned client keeps them until it is garbage-collected, which left thousands of
        // sockets in CLOSE_WAIT (#103).
        CloseableHttpClient c = newHttpClient(dnsResolver);
        client = c;
        try {
            if (shutDown) {
                return;
            }
            discoverTestInstances(candidate -> isTestInstance(c, candidate));
            stillAlive();
            logger.debug("Server list refreshed: {} servers known, beginning tests", ServerList.get().getServerCount());
            testServers(c);
        } finally {
            HttpClientUtils.closeQuietly(c);
            client = null;
        }
    }

    /**
     * Stop this scanner for good: end the probes that are under way by closing their
     * connections, and stop its threads. Used when the daemon is stopped or replaced.
     */
    void shutdown() {
        shutDown = true;
        HttpClientUtils.closeQuietly(client);
        ExecutorService w = workers;
        if (w != null) {
            w.shutdownNow();
        }
        deadlines.shutdownNow();
    }

    /**
     * Whether {@link #shutdown()} has stopped this scanner.
     *
     * @return true if it has been shut down
     */
    boolean isShutDown() {
        return shutDown;
    }

    /**
     * Creates the HTTP client a scan cycle probes the servers with. The caller closes it when
     * the cycle is over.
     *
     * @return a client with the scanner's connect and socket timeouts, which connects to public
     * addresses only
     */
    static CloseableHttpClient newHttpClient() {
        return newHttpClient(PublicAddressResolver.INSTANCE);
    }

    /**
     * Creates the HTTP client a scan cycle probes the servers with, resolving hosts as given.
     * The URLs it requests are announced by anybody, so it follows a few redirects at most,
     * and it limits the size of the response headers it reads. Redirects are followed because
     * a service that sends one (http to https, a missing slash) works for its users, and
     * showing it as down would take it out of the router's choice. Where a redirect leads is
     * resolved by the same resolver as the announced URL, on every hop, so a redirect cannot
     * reach an address that an announced URL could not.
     *
     * @param dnsResolver how to resolve the hosts to probe
     * @return a client with the scanner's connect and socket timeouts
     */
    static CloseableHttpClient newHttpClient(DnsResolver dnsResolver) {
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectTimeout(10 * 1000)
                .setSocketTimeout(15 * 1000)
                .setMaxRedirects(MAX_REDIRECTS)
                .build();
        ConnectionConfig connectionConfig = ConnectionConfig.custom()
                .setMessageConstraints(MessageConstraints.custom()
                        .setMaxLineLength(MAX_HEADER_LINE_LENGTH)
                        .setMaxHeaderCount(MAX_HEADER_COUNT)
                        .build())
                .build();
        return HttpClientBuilder.create()
                .setDefaultRequestConfig(requestConfig)
                .setDefaultConnectionConfig(connectionConfig)
                .setDnsResolver(dnsResolver)
                .build();
    }

    /**
     * The time limit of one probe. The request that is run under it is aborted once the time
     * is up, which closes its connection and so ends whatever read the probe is waiting on.
     */
    private final class Deadline implements AutoCloseable {

        private final ScheduledFuture<?> timer = deadlines.schedule(this::pass, probeDeadlineMs, TimeUnit.MILLISECONDS);
        private HttpRequestBase request;
        private boolean passed;

        /**
         * Run a request that is aborted when the time is up.
         *
         * @param c       the HTTP client to run it with
         * @param request the request
         * @return the response
         * @throws IOException if the request fails, or the time is up
         */
        HttpResponse execute(HttpClient c, HttpRequestBase request) throws IOException {
            synchronized (this) {
                if (passed) {
                    throw new IOException("The probe ran out of time");
                }
                this.request = request;
            }
            return c.execute(request);
        }

        private void pass() {
            HttpRequestBase running;
            synchronized (this) {
                passed = true;
                running = request;
            }
            if (running != null) {
                running.abort();
            }
        }

        /**
         * @return true if the time is up
         */
        synchronized boolean hasPassed() {
            return passed;
        }

        @Override
        public void close() {
            timer.cancel(false);
        }
    }

    /**
     * A response body that fails once more than {@link #MAX_BODY_BYTES} have been read from it.
     * Closing it drops the connection first: closing the HTTP client's own stream reads the
     * rest of the body, to no end if the server keeps sending.
     */
    private static final class BoundedBody extends FilterInputStream {

        private final HttpResponse resp;
        private long count;

        BoundedBody(HttpResponse resp) throws IOException {
            super(resp.getEntity().getContent());
            this.resp = resp;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                count(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                count(n);
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = super.skip(n);
            count(skipped);
            return skipped;
        }

        private void count(long n) throws IOException {
            count += n;
            if (count > MAX_BODY_BYTES) {
                throw new IOException("The response body is larger than " + MAX_BODY_BYTES + " bytes");
            }
        }

        @Override
        public void close() throws IOException {
            release(resp);
            try {
                super.close();
            } catch (IOException ex) {
                // The stream has nothing left to close once its connection is gone.
            }
        }
    }

    /**
     * Open the body of a response for reading at most {@link #MAX_BODY_BYTES} of it.
     *
     * @param resp the response
     * @return its body
     * @throws IOException if the body cannot be opened
     */
    private static InputStream body(HttpResponse resp) throws IOException {
        return new BoundedBody(resp);
    }

    /**
     * Hand back the connection of a response. A body that was not read to its end is not read
     * any further: the connection is closed instead, so that a server cannot keep a probe busy
     * by sending without end.
     *
     * @param resp the response, or null if the request got none
     */
    private static void release(HttpResponse resp) {
        if (resp instanceof Closeable closeable) {
            try {
                closeable.close();
            } catch (IOException ex) {
                // Nothing is left to hand back then.
            }
        }
    }

    /**
     * Cut off a value a server reports about itself at {@link #MAX_REPORTED_LENGTH}.
     */
    private static String truncate(String s) {
        return s == null || s.length() <= MAX_REPORTED_LENGTH ? s : s.substring(0, MAX_REPORTED_LENGTH);
    }

    /**
     * Look for test instances of the registries and Query instances the network announces, and
     * add the ones that answer. Test deployments are not announced in service intro
     * nanopublications, so they cannot be queried for; the list proposes where to look and the
     * services themselves confirm what is found.
     *
     * @param probe the probe to confirm a candidate with
     */
    void discoverTestInstances(ServerList.TestInstanceProbe probe) {
        int found = ServerList.get().addTestInstances(probe);
        if (found > 0) {
            logger.info("Discovered {} test instance(s) mirroring announced services", found);
        }
    }

    /**
     * Probe a candidate for a service of its type that reports itself as a test instance: a
     * registry at its status URL, a Query instance at its own URL. Anything else — nothing
     * listening, an error status, or a service that does not claim to be a test instance — is
     * not one.
     *
     * @param c         the HTTP client to probe with
     * @param candidate the candidate test instance, with the type of the service it mirrors
     * @return true if a service of that type answers there and reports itself as a test instance
     */
    boolean isTestInstance(HttpClient c, NanopubService candidate) {
        String serviceUrl = candidate.getServiceIri().stringValue();
        if (candidate.hasTypePrefix(NanopubService.NANOPUB_QUERY_TYPE_IRI)) {
            return probeForTestInstance(c, serviceUrl, ServerScanner::saysQueryTestInstance);
        }
        return probeForTestInstance(c, serviceUrl + ".json", ServerScanner::saysTestInstance);
    }

    /**
     * Request a status URL and ask the response whether it comes from a test instance.
     *
     * @param c                the HTTP client to probe with
     * @param statusUrl        the URL to request
     * @param saysTestInstance whether a response comes from a test instance
     * @return true if the request went through and the response says so
     */
    private boolean probeForTestInstance(HttpClient c, String statusUrl, Predicate<HttpResponse> saysTestInstance) {
        logger.debug("Probing {} for a test instance...", statusUrl);
        try (Deadline deadline = new Deadline()) {
            HttpResponse resp = deadline.execute(c, new HttpGet(statusUrl));
            try {
                return saysTestInstance.test(resp);
            } finally {
                release(resp);
            }
        } catch (Exception ex) {
            logger.debug("No test instance at '{}': {}", statusUrl, ex.getMessage());
            return false;
        }
    }

    /**
     * Read past a table's header row to its first data row. A table that ends before it — no
     * rows at all, only the header, or a body cut off before the first data row — has none.
     *
     * @param csvReader the reader positioned at the start of the table
     * @return the first data row, or null if the table has none
     * @throws IOException            if the table cannot be read
     * @throws CsvValidationException if a row is not valid CSV
     */
    static String[] firstDataRow(CSVReader csvReader) throws IOException, CsvValidationException {
        if (csvReader.readNext() == null) {
            return null;
        }
        return csvReader.readNext();
    }

    /**
     * Whether a response comes from a registry calling itself a test instance.
     *
     * @param resp the response to a registry status request
     * @return true if the request succeeded and the test-instance header says so
     */
    static boolean saysTestInstance(HttpResponse resp) {
        if (!wasSuccessful(resp)) {
            return false;
        }
        return "true".equalsIgnoreCase(headerValue(resp, "Nanopub-Registry-Test-Instance"));
    }

    /**
     * Whether a response comes from a Query instance that is a test instance in either
     * sense: it declares itself one via {@code Nanopub-Query-Test-Instance}, or the
     * registry it loads from declares itself one, which Query forwards as
     * {@code Nanopub-Query-Registry-Test-Instance}. Both are needed, because a staging
     * instance normally mirrors a production registry and can therefore only say so
     * itself (knowledgepixels/nanopub-query#200), while a Query instance paired with a
     * test registry only has the forwarded header.
     *
     * @param resp the response to a Query status request
     * @return true if the request succeeded and either header says so
     */
    static boolean saysQueryTestInstance(HttpResponse resp) {
        if (!wasSuccessful(resp)) {
            return false;
        }
        return "true".equalsIgnoreCase(headerValue(resp, "Nanopub-Query-Test-Instance"))
                || "true".equalsIgnoreCase(headerValue(resp, "Nanopub-Query-Registry-Test-Instance"));
    }

    private void testServers(HttpClient c) {
        int threads = Math.max(1, MonitorConf.get().getScanThreads());
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> daemonThread(r, "server-scanner-worker"));
        workers = pool;
        List<ServerData> servers = ServerList.get().getServerData();
        boolean complete = true;
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (ServerData d : servers) {
                futures.add(pool.submit(() -> {
                    d.refreshIpInfo();
                    testServer(c, d);
                }));
            }
            // Each probe ends by its own deadline, so this limit on the whole cycle is never
            // reached unless something else gets stuck. It is what a cycle takes if every probe
            // uses up its deadline and every server's location lookup its timeouts as well.
            long waitUntil = System.currentTimeMillis()
                    + (servers.size() / threads + 1) * (probeDeadlineMs + ServerData.IP_LOOKUP_LIMIT_MS);
            for (Future<?> f : futures) {
                if (!complete) {
                    break;
                }
                try {
                    f.get(Math.max(0, waitUntil - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    // The daemon is being stopped or restarted.
                    Thread.currentThread().interrupt();
                    complete = false;
                } catch (TimeoutException ex) {
                    logger.error("Scan cycle is taking too long; giving up on the probes still under way");
                    complete = false;
                } catch (ExecutionException ex) {
                    logger.error("Unexpected error in server test task (this indicates a bug, since testServer() should catch its own exceptions)", ex.getCause());
                }
            }
        } finally {
            // Nothing is left to stop after a complete cycle. After one cut short, this drops
            // the probes not yet started, and closing the client ends those under way.
            pool.shutdownNow();
            workers = null;
        }
        if (!complete || shutDown) {
            logger.warn("Scan cycle cut short");
            return;
        }
        lastScanCompletedAt = System.currentTimeMillis();
        logger.info("Scan cycle complete: tested {} servers", ServerList.get().getServerCount());
    }

    /**
     * Probe one server in the way its service type calls for, and record the outcome and
     * whatever it reports about itself in its server data. Each probe releases its response in
     * a finally block, whether it read the body or not: a response that is not released keeps
     * its connection leased and open (#103). The probe is cut off once it has taken
     * {@link #PROBE_DEADLINE_MS}.
     *
     * @param c the HTTP client to probe with
     * @param d the server data to probe and update
     */
    void testServer(HttpClient c, ServerData d) {
        if (shutDown) {
            return;
        }
        try (Deadline deadline = new Deadline()) {
            testServer(c, d, deadline);
        }
    }

    private void testServer(HttpClient c, ServerData d, Deadline deadline) {
        logger.info("Testing server {}...", d.getServiceId());
        stillAlive();
//			if (d.hasServiceType(NanopubService.NANOPUB_SERVER_TYPE_IRI)) {
//				ServerInfo i = (ServerInfo) d.getServerInfo();
//				if (i == null) {
//					d.reportTestFailure("DOWN");
//					continue;
//				}
//				if (i.getNextNanopubNo() == 0) continue;
//				try {
//					long npNo = (long) (random.nextDouble() * (i.getNextNanopubNo()));
//					logger.info("Trying to retrieve nanopub number " + npNo);
//					int pageNo = (int) (npNo / i.getPageSize()) + 1;
//					int rowNo = (int) (npNo % i.getPageSize());
//					int r = 0;
//					for (String nanopubUri : NanopubServerUtils.loadNanopubUriList(i, pageNo)) {
//						if (rowNo < r) {
//							r++;
//							continue;
//						}
//						String ac = TrustyUriUtils.getArtifactCode(nanopubUri);
//						HttpGet get = new HttpGet(i.getPublicUrl() + ac);
//						get.setHeader("Accept", "application/trig");
//						StopWatch watch = new StopWatch();
//						watch.start();
//						HttpResponse resp = c.execute(get);
//						watch.stop();
//						if (!wasSuccessful(resp)) {
//							logger.info("Test failed. HTTP code " + resp.getStatusLine().getStatusCode());
//							d.reportTestFailure("DOWN");
//						} else {
//							InputStream in = resp.getEntity().getContent();
//							Nanopub np = new NanopubImpl(in, RDFFormat.TRIG);
//							if (TrustyNanopubUtils.isValidTrustyNanopub(np)) {
//								d.reportTestSuccess(watch.getTime());
//							} else {
//								logger.info("Test failed. Not a trusty nanopub: " + np.getUri());
//								d.reportTestFailure("BROKEN");
//							}
//						}
//						break;
//					}
//				} catch (Exception ex) {
//					ex.printStackTrace();
//					d.reportTestFailure("INACCESSIBLE");
//				}
//			} else
        if (d.hasServiceType(NanopubService.GRLC_SERVICE_TYPE_IRI) || d.hasServiceType(NanopubService.SIGNED_GRLC_SERVICE_TYPE_IRI)) {
            logger.info("Trying to access {}get_nanopub_count...", d.getServiceId());
            HttpResponse resp = null;
            try {
                HttpGet get = new HttpGet(d.getServiceId() + "get_nanopub_count");
                get.setHeader("Accept", "text/csv");
                StopWatch watch = new StopWatch();
                watch.start();
                resp = deadline.execute(c, get);
                watch.stop();
                if (!wasSuccessful(resp)) {
                    logger.info("Test failed for server '{}'. HTTP code {}", d.getServiceId(), resp.getStatusLine().getStatusCode());
                    d.reportTestFailure("DOWN");
                } else {
                    CSVReader csvReader = null;
                    try {
                        csvReader = new CSVReader(new BufferedReader(new InputStreamReader(body(resp))));
                        String[] row = firstDataRow(csvReader);
                        if (row != null && row[0].matches("[0-9]{5,}")) {
                            d.reportTestSuccess(watch.getTime());
                        } else {
                            d.reportTestFailure("BROKEN");
                        }
                    } catch (Exception ex) {
                        logger.info("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                        d.reportTestFailure("BROKEN");
                    } finally {
                        if (csvReader != null) {
                            csvReader.close();
                        }
                    }
                }
            } catch (Exception ex) {
                logger.error("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                d.reportTestFailure("INACCESSIBLE");
            } finally {
                release(resp);
            }
        } else if (d.hasServiceType(NanopubService.LDF_SERVICE_TYPE_IRI) || d.hasServiceType(NanopubService.SIGNED_LDF_SERVICE_TYPE_IRI)) {
            logger.info("Trying to access {}?object=http%3A%2F%2Fwww.nanopub.org%2Fnschema%23Nanopublication...", d.getServiceId());
            HttpResponse resp = null;
            try {
                HttpGet get = new HttpGet(d.getServiceId() + "?object=http%3A%2F%2Fwww.nanopub.org%2Fnschema%23Nanopublication");
                get.setHeader("Accept", "application/n-quads");
                StopWatch watch = new StopWatch();
                watch.start();
                resp = deadline.execute(c, get);
                watch.stop();
                if (!wasSuccessful(resp)) {
                    logger.info("Test failed for server '{}'. HTTP code {}", d.getServiceId(), resp.getStatusLine().getStatusCode());
                    d.reportTestFailure("DOWN");
                } else {
                    BufferedReader reader = null;
                    try {
                        reader = new BufferedReader(new InputStreamReader(body(resp)));
                        String line = null;
                        int count = 0;
                        while ((line = reader.readLine()) != null) {
                            if (line.contains(" <http://www.nanopub.org/nschema#Nanopublication> ")) {
                                count = count + 1;
                            }
                        }
                        if (count >= 100) {
                            d.reportTestSuccess(watch.getTime());
                        } else {
                            d.reportTestFailure("BROKEN");
                        }
                    } catch (Exception ex) {
                        logger.info("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                        d.reportTestFailure("BROKEN");
                    } finally {
                        if (reader != null) {
                            reader.close();
                        }
                    }
                }
            } catch (Exception ex) {
                logger.error("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                d.reportTestFailure("INACCESSIBLE");
            } finally {
                release(resp);
            }
        } else if (d.hasServiceType(NanopubService.SIGNED_SPARQL_SERVICE_TYPE_IRI)) {
            String urlSuffix = "?query=select+%3Fx+where+%7B%3Fx+a+%3Fc%7D+limit+100&format=text%2Fcsv";
            logger.info("Trying to access {}{}...", d.getServiceId(), urlSuffix);
            HttpResponse resp = null;
            try {
                HttpGet get = new HttpGet(d.getServiceId() + urlSuffix);
                get.setHeader("Accept", "text/csv");
                StopWatch watch = new StopWatch();
                watch.start();
                resp = deadline.execute(c, get);
                watch.stop();
                if (!wasSuccessful(resp)) {
                    logger.info("Test failed for server '{}'. HTTP code {}", d.getServiceId(), resp.getStatusLine().getStatusCode());
                    d.reportTestFailure("DOWN");
                } else {
                    CSVReader csvReader = null;
                    try {
                        csvReader = new CSVReader(new BufferedReader(new InputStreamReader(body(resp))));
                        String[] line;
                        int count = 0;
                        while ((csvReader.readNext()) != null) {
                            count++;
                        }
                        if (count >= 100) {
                            d.reportTestSuccess(watch.getTime());
                        } else {
                            d.reportTestFailure("BROKEN");
                        }
                    } catch (Exception ex) {
                        logger.error("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                        d.reportTestFailure("BROKEN");
                    } finally {
                        if (csvReader != null) {
                            csvReader.close();
                        }
                    }
                }
            } catch (Exception ex) {
                logger.error("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                d.reportTestFailure("INACCESSIBLE");
            } finally {
                release(resp);
            }
        } else if (d.hasServiceType(NanopubService.NANOPUB_MONITOR_TYPE_IRI)) {
            logger.info("Trying to access {}.csv...", d.getServiceId());
            HttpResponse resp = null;
            try {
                HttpGet get = new HttpGet(d.getServiceId() + ".csv");
                get.setHeader("Accept", "text/csv");
                StopWatch watch = new StopWatch();
                watch.start();
                resp = deadline.execute(c, get);
                watch.stop();
                if (!wasSuccessful(resp)) {
                    logger.info("Test failed for server '{}'. HTTP code {}", d.getServiceId(), resp.getStatusLine().getStatusCode());
                    d.reportTestFailure("DOWN");
                } else {
                    d.setVersion(headerValue(resp, "Nanopub-Monitor-Version"));
                    CSVReader csvReader = null;
                    try {
                        csvReader = new CSVReader(new BufferedReader(new InputStreamReader(body(resp))));
                        String[] row = firstDataRow(csvReader);
                        if (row != null && row[0].startsWith("http")) {
                            d.reportTestSuccess(watch.getTime());
                        } else {
                            d.reportTestFailure("BROKEN");
                        }
                    } catch (Exception ex) {
                        logger.info("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                        d.reportTestFailure("BROKEN");
                    } finally {
                        if (csvReader != null) {
                            csvReader.close();
                        }
                    }
                }
            } catch (Exception ex) {
                logger.error("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                d.reportTestFailure("INACCESSIBLE");
            } finally {
                release(resp);
            }
        } else if (d.hasServiceTypePrefix(NanopubService.NANOPUB_REGISTRY_TYPE_IRI)) {
            logger.info("Probing registry status at {}.json...", d.getServiceId());
            HttpResponse resp = null;
            try {
                HttpGet get = new HttpGet(d.getServiceId() + ".json");
                StopWatch watch = new StopWatch();
                watch.start();
                resp = deadline.execute(c, get);
                watch.stop();
                if (!wasSuccessful(resp)) {
                    logger.info("Test failed for server '{}'. HTTP code {}", d.getServiceId(), resp.getStatusLine().getStatusCode());
                    d.reportTestFailure("DOWN");
                } else {
                    d.setVersion(headerValue(resp, "Nanopub-Registry-Version"));
                    d.setTrustStateHash(headerValue(resp, "Nanopub-Registry-Trust-State-Hash"));
                    d.setTrustNetworkHash(presentOrNull(headerValue(resp, "Nanopub-Registry-Trust-Network-Hash")));
                    d.setNanopubCount(parseLongOrNull(headerValue(resp, "Nanopub-Registry-Nanopub-Count")));
                    d.setTestInstance("true".equalsIgnoreCase(headerValue(resp, "Nanopub-Registry-Test-Instance")));
                    // A directory of stores is read-only by nature, whether or not it says so.
                    boolean directory = "true".equalsIgnoreCase(headerValue(resp, "Nanopub-Registry-Directory"));
                    d.setDirectory(directory);
                    d.setReadOnly(directory || "true".equalsIgnoreCase(headerValue(resp, "Nanopub-Registry-Read-Only")));
                    d.setStoreCounts(null, null, null);
                    d.setStoreNanopubCounts(Map.of());
                    d.setStoreChecksum(presentOrNull(headerValue(resp, "Nanopub-Registry-Store-Checksum")));
                    // Taken as switched on unless the registry says otherwise: older versions
                    // do not report it, and neither does an answer that cannot be read.
                    d.setTrustCalculationEnabled(true);
                    try (Reader r = new InputStreamReader(body(resp))) {
                        JsonObject body = JsonParser.parseReader(r).getAsJsonObject();
                        d.setCurrentSetting(jsonString(body, "currentSetting"));
                        d.setOriginalSetting(jsonString(body, "originalSetting"));
                        d.setTrustCalculationEnabled(!saysFalse(body, "trustCalculationEnabled"));
                        if (directory) {
                            readStores(body, d);
                        }
                    } catch (Exception ex) {
                        if (deadline.hasPassed()) {
                            // Not just a body that cannot be read: the server did not get to
                            // the end of its answer in time, which is a failed test.
                            throw ex;
                        }
                        logger.info("Could not parse registry JSON body for server '{}': {}", d.getServiceId(), ex.getMessage());
                    }
                    String headerStatus = headerValue(resp, "Nanopub-Registry-Status");
                    if (!NanopubServerUtils.isReadyRegistryStatus(headerStatus)) {
                        d.reportTestFailure("STATUS: " + (headerStatus == null ? "missing" : headerStatus));
                    } else {
                        d.reportTestSuccess(watch.getTime());
                        // The directory answers, so this is no failure of its own; it overrides
                        // the status only after the success is recorded, as a stall does.
                        if (d.hasUnavailableStores()) {
                            d.reportDegraded();
                        }
                    }
                }
            } catch (Exception ex) {
                logger.error("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                d.reportTestFailure("INACCESSIBLE");
            } finally {
                release(resp);
            }
        } else if (d.hasServiceTypePrefix(NanopubService.NANOPUB_QUERY_TYPE_IRI)) {
            logger.info("Probing query status at {}...", d.getServiceId());
            HttpResponse resp = null;
            try {
                HttpGet get = new HttpGet(d.getServiceId());
                StopWatch watch = new StopWatch();
                watch.start();
                resp = deadline.execute(c, get);
                watch.stop();
                if (!wasSuccessful(resp)) {
                    logger.info("Test failed for server '{}'. HTTP code {}", d.getServiceId(), resp.getStatusLine().getStatusCode());
                    d.reportTestFailure("DOWN");
                } else {
                    d.setVersion(headerValue(resp, "Nanopub-Query-Version"));
                    d.setNanopubCount(parseLongOrNull(headerValue(resp, "Nanopub-Query-Loaded-Nanopub-Count")));
                    d.setLoadedNanopubChecksum(headerValue(resp, "Nanopub-Query-Loaded-Nanopub-Checksum"));
                    // Both counts come from the same response, so one request tells us how far
                    // this instance trails its own registry — no cross-instance comparison, and
                    // so still meaningful when every instance is equally behind. The loader-age
                    // header is absent on instances predating it; the column stays empty there.
                    d.updateSyncHealth(
                            parseLongOrNull(headerValue(resp, "Nanopub-Query-Registry-Nanopub-Count")),
                            parseLongOrNull(headerValue(resp, "Nanopub-Query-Loader-Last-Success-Age-Seconds")));
                    d.setTestInstance(saysQueryTestInstance(resp));
                    String headerStatus = headerValue(resp, "Nanopub-Query-Status");
                    if (headerStatus == null || !headerStatus.equalsIgnoreCase("READY")) {
                        d.reportTestFailure("STATUS: " + (headerStatus == null ? "missing" : headerStatus));
                    } else {
                        d.reportTestSuccess(watch.getTime());
                        // A stalled instance still reports READY and still answers quickly —
                        // that is exactly why the 2026-07-31 stall went unnoticed for hours.
                        // Overrides the status only after the success is recorded, so the OK
                        // ratio keeps measuring availability.
                        if (d.isSyncStalled()) {
                            d.reportStalled();
                        }
                    }
                }
            } catch (Exception ex) {
                logger.error("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                d.reportTestFailure("INACCESSIBLE");
            } finally {
                release(resp);
            }
        } else if (d.hasServiceType(NanopubService.NANOPUB_SERVER_TYPE_IRI)) {
            logger.info("Probing nanopub-server info at {}...", d.getServiceId());
            HttpResponse resp = null;
            try {
                HttpGet get = new HttpGet(d.getServiceId());
                get.setHeader("Accept", "application/json");
                StopWatch watch = new StopWatch();
                watch.start();
                resp = deadline.execute(c, get);
                watch.stop();
                if (!wasSuccessful(resp)) {
                    logger.info("Test failed for server '{}'. HTTP code {}", d.getServiceId(), resp.getStatusLine().getStatusCode());
                    d.reportTestFailure("DOWN");
                } else {
                    try (Reader r = new InputStreamReader(body(resp))) {
                        JsonObject body = JsonParser.parseReader(r).getAsJsonObject();
                        if (body.has("nextNanopubNo") && !body.get("nextNanopubNo").isJsonNull()) {
                            d.setNanopubCount(body.get("nextNanopubNo").getAsLong());
                        }
                        d.setVersion(jsonString(body, "protocolVersion"));
                    } catch (Exception ex) {
                        if (deadline.hasPassed()) {
                            throw ex;
                        }
                        logger.info("Could not parse nanopub-server JSON body for server '{}': {}", d.getServiceId(), ex.getMessage());
                    }
                    d.reportTestSuccess(watch.getTime());
                }
            } catch (Exception ex) {
                logger.error("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                d.reportTestFailure("INACCESSIBLE");
            } finally {
                release(resp);
            }
        } else if (d.hasServiceTypePrefix(NanopubService.NANODASH_TYPE_IRI)) {
            logger.info("Probing Nanodash status at {}...", d.getServiceId());
            HttpResponse resp = null;
            try {
                HttpGet get = new HttpGet(d.getServiceId());
                StopWatch watch = new StopWatch();
                watch.start();
                resp = deadline.execute(c, get);
                watch.stop();
                if (!wasSuccessful(resp)) {
                    logger.info("Test failed for server '{}'. HTTP code {}", d.getServiceId(), resp.getStatusLine().getStatusCode());
                    d.reportTestFailure("DOWN");
                } else {
                    d.setVersion(headerValue(resp, "Nanodash-Version"));
                    d.reportTestSuccess(watch.getTime());
                }
            } catch (Exception ex) {
                logger.error("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                d.reportTestFailure("INACCESSIBLE");
            } finally {
                release(resp);
            }
        } else if (d.hasServiceTypePrefix(NanopubService.NANOPUB_ROUTER_TYPE_IRI)) {
            // Probed at /status.json, which answers 200 with a JSON summary for as long as the
            // process is serving, so the status column measures the router itself.
            //
            // Deliberately not /healthz: that endpoint reports whether the router still holds a
            // fresh copy of *this monitor's* feed, and turns 503 when it does not. Grading routers
            // on it would make a monitor outage look like every router failing, and would report
            // that verdict from the very service that was down.
            String statusUrl = d.getServiceId() + (d.getServiceId().endsWith("/") ? "" : "/") + "status.json";
            logger.info("Probing router status at {}...", statusUrl);
            HttpResponse resp = null;
            try {
                HttpGet get = new HttpGet(statusUrl);
                StopWatch watch = new StopWatch();
                watch.start();
                resp = deadline.execute(c, get);
                watch.stop();
                // Read before the status check: the router sets the version header on every
                // response, so a failing instance can still be identified by build.
                d.setVersion(headerValue(resp, "Nanopub-Router-Version"));
                if (!wasSuccessful(resp)) {
                    logger.info("Test failed for server '{}'. HTTP code {}", d.getServiceId(), resp.getStatusLine().getStatusCode());
                    d.reportTestFailure("DOWN");
                } else {
                    d.reportTestSuccess(watch.getTime());
                }
            } catch (Exception ex) {
                logger.error("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                d.reportTestFailure("INACCESSIBLE");
            } finally {
                release(resp);
            }
        } else {
            logger.info("Trying to access {}...", d.getServiceId());
            HttpResponse resp = null;
            try {
                HttpGet get = new HttpGet(d.getServiceId());
                StopWatch watch = new StopWatch();
                watch.start();
                resp = deadline.execute(c, get);
                watch.stop();
                if (!wasSuccessful(resp)) {
                    logger.info("Test failed for server '{}'. HTTP code {}", d.getServiceId(), resp.getStatusLine().getStatusCode());
                    d.reportTestFailure("DOWN");
                } else {
                    d.reportTestSuccess(watch.getTime());
                }
            } catch (Exception ex) {
                logger.error("Test failed for server '{}': {}", d.getServiceId(), ex.getMessage(), ex);
                d.reportTestFailure("INACCESSIBLE");
            } finally {
                release(resp);
            }
        }
    }

    /**
     * Record what a directory's info says about its stores: how many it lists, how many of them
     * do not answer, and the nanopublication counts of the others: the largest one as the
     * directory's count, and their sum, in which a nanopublication held by several stores is
     * counted once for each. Info without a list of stores leaves all of this unknown.
     *
     * @param body the directory's info
     * @param d    the server data to update
     */
    static void readStores(JsonObject body, ServerData d) {
        if (!body.has("stores") || !body.get("stores").isJsonArray()) {
            return;
        }
        int stores = 0;
        int unavailable = 0;
        Long largest = null;
        long sum = 0;
        Map<String, Long> counts = new HashMap<>();
        for (JsonElement el : body.getAsJsonArray("stores")) {
            stores++;
            if (!el.isJsonObject()) {
                continue;
            }
            JsonObject store = el.getAsJsonObject();
            if ("unavailable".equalsIgnoreCase(jsonString(store, "status"))) {
                unavailable++;
            }
            Long count = parseLongOrNull(jsonString(store, "nanopubCount"));
            if (count != null) {
                largest = largest == null ? count : Math.max(largest, count);
                sum += count;
                // The checksum identifies the content, wherever the store is served; a store
                // without one can only be told apart by where it is.
                String checksum = presentOrNull(jsonString(store, "storeChecksum"));
                counts.put(checksum != null ? checksum : d.getServiceId() + "#" + stores, count);
            }
        }
        // Stores can overlap, so the largest count is what the directory surely serves, and the
        // sum what it serves at most. Unknown if no store reports a count; nothing if it lists none.
        if (stores == 0) {
            largest = 0L;
        }
        d.setStoreCounts(stores, unavailable, largest == null ? null : sum);
        d.setStoreNanopubCounts(counts);
        d.setNanopubCount(largest);
    }

    private static boolean wasSuccessful(HttpResponse resp) {
        int c = resp.getStatusLine().getStatusCode();
        return c >= 200 && c < 300;
    }

    private static String headerValue(HttpResponse resp, String name) {
        Header h = resp.getFirstHeader(name);
        return h == null ? null : truncate(h.getValue());
    }

    /**
     * Return a header value only if it holds one. A registry leaves this header out when it has
     * nothing to report, but one that sent it empty, or as the text "null", has nothing either.
     */
    private static String presentOrNull(String s) {
        if (s == null || s.isBlank() || "null".equals(s.trim())) {
            return null;
        }
        return s.trim();
    }

    private static Long parseLongOrNull(String s) {
        if (s == null) {
            return null;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String jsonString(JsonObject obj, String key) {
        if (!obj.has(key)) {
            return null;
        }
        JsonElement el = obj.get(key);
        return el.isJsonNull() ? null : truncate(el.getAsString());
    }

    /**
     * Whether a JSON object states the given key as false.
     *
     * @param obj the object
     * @param key the key
     * @return true if the key is there with the boolean value false
     */
    private static boolean saysFalse(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean() && !el.getAsBoolean();
    }

    private void stillAlive() {
        aliveAtTime = System.currentTimeMillis();
    }

}
