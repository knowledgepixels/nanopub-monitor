package ch.tkuhn.nanopub.monitor;

import com.sun.net.httpserver.HttpServer;
import org.apache.http.conn.DnsResolver;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.conn.SystemDefaultDnsResolver;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.util.Values;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks what keeps a probe from being led astray or held up by the server it probes: which
 * addresses it connects to, how many redirects it follows, and how long and how much it reads.
 * The servers here are local ones that misbehave on purpose.
 */
class ServerScannerLimitsTest {

    private static final IRI REGISTRY_TYPE = Values.iri("https://w3id.org/np/o/service/terms/nanopub-registry-1.0");
    private static final IRI QUERY_TYPE = Values.iri("https://w3id.org/np/o/service/terms/nanopub-query-1.1");
    private static final IRI NANODASH_TYPE = Values.iri("https://w3id.org/np/o/service/terms/nanodash-2.x");

    /**
     * Far longer than any probe here may take, and short enough for a probe that hangs to fail
     * its test instead of the build.
     */
    private static final Duration WELL_WITHIN = Duration.ofSeconds(20);

    /**
     * What a misbehaving server does with a connection once it has read the request.
     */
    @FunctionalInterface
    private interface Answer {

        /**
         * @param out where to write the response
         * @throws IOException          when the client has closed the connection
         * @throws InterruptedException when the server is stopped
         */
        void write(OutputStream out) throws IOException, InterruptedException;
    }

    private final List<ServerSocket> servers = new CopyOnWriteArrayList<>();
    private final List<AutoCloseable> toClose = new ArrayList<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();

    /**
     * Stop the servers, and close the clients and scanners the test made.
     *
     * @throws Exception if one of them cannot be closed
     */
    @AfterEach
    void cleanUp() throws Exception {
        for (ServerSocket server : servers) {
            server.close();
        }
        for (AutoCloseable c : toClose) {
            c.close();
        }
    }

    /**
     * Start a server that reads each request and then answers it as given.
     *
     * @param answer what to do with each connection
     * @return the server's base URL, with a trailing slash
     * @throws IOException if the server cannot be started
     */
    private String serverAnswering(Answer answer) throws IOException {
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        servers.add(server);
        daemon(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    daemon(() -> serve(socket, answer));
                } catch (IOException ex) {
                    return;
                }
            }
        });
        return "http://127.0.0.1:" + server.getLocalPort() + "/";
    }

    private void serve(Socket socket, Answer answer) {
        try (socket) {
            BufferedReader request = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String line = request.readLine();
            if (line != null) {
                requests.add(line);
            }
            while (line != null && !line.isEmpty()) {
                line = request.readLine();
            }
            answer.write(socket.getOutputStream());
        } catch (IOException | InterruptedException ex) {
            // The client went away, which is what these tests are about.
        }
    }

    private static void daemon(Runnable r) {
        Thread thread = new Thread(r, "misbehaving-server");
        thread.setDaemon(true);
        thread.start();
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /**
     * Send a byte of the given text every 50 milliseconds, without end.
     */
    private static void drip(OutputStream out, String text) throws IOException, InterruptedException {
        while (true) {
            for (int i = 0; i < text.length(); i++) {
                write(out, text.substring(i, i + 1));
                Thread.sleep(50);
            }
        }
    }

    /**
     * Send a response of the given length, without regard to whether anybody still reads it.
     */
    private static void body(OutputStream out, String headers, String line, int length) throws IOException {
        write(out, "HTTP/1.1 200 OK\r\n" + headers + "Content-Length: " + length + "\r\n\r\n");
        byte[] chunk = line.repeat(64 * 1024 / line.length()).getBytes(StandardCharsets.US_ASCII);
        for (int sent = 0; sent < length; sent += chunk.length) {
            out.write(chunk, 0, Math.min(chunk.length, length - sent));
        }
        out.flush();
    }

    /**
     * Build a scanner that connects to the local servers, with the given time for each probe.
     *
     * @param probeDeadlineMs how long a probe may take, in milliseconds
     * @return the scanner
     */
    private ServerScanner localScanner(long probeDeadlineMs) {
        ServerScanner scanner = new ServerScanner(SystemDefaultDnsResolver.INSTANCE, probeDeadlineMs);
        toClose.add(scanner::shutdown);
        return scanner;
    }

    /**
     * Build a client that connects to the local servers.
     *
     * @return the client
     */
    private CloseableHttpClient localClient() {
        CloseableHttpClient client = ServerScanner.newHttpClient(SystemDefaultDnsResolver.INSTANCE);
        toClose.add(client);
        return client;
    }

    /**
     * Probe a service, failing if that takes anywhere near as long as a hanging probe would.
     *
     * @param scanner the scanner to probe with
     * @param client  the client to probe with
     * @param url     the service URL
     * @param type    the service type
     * @return the server data the probe updated
     */
    private static ServerData probe(ServerScanner scanner, CloseableHttpClient client, String url, IRI type) {
        ServerData d = TestServers.serverData(url, type);
        assertTimeoutPreemptively(WELL_WITHIN, () -> scanner.testServer(client, d), "probing " + url);
        return d;
    }

    /**
     * The scanner as it runs in production does not connect to a service on the machine it runs
     * on, whether that is named by its address or by a name without a dot.
     *
     * @throws IOException if the local server cannot be started
     */
    @Test
    void aServiceOnTheLocalMachineIsNotConnectedTo() throws IOException {
        String url = serverAnswering(out -> write(out, "HTTP/1.1 200 OK\r\nNanodash-Version: 3.0\r\nContent-Length: 0\r\n\r\n"));
        ServerScanner scanner = new ServerScanner();
        toClose.add(scanner::shutdown);
        CloseableHttpClient client = ServerScanner.newHttpClient();
        toClose.add(client);

        ServerData byAddress = probe(scanner, client, url, NANODASH_TYPE);
        ServerData byName = probe(scanner, client, url.replace("127.0.0.1", "localhost"), NANODASH_TYPE);
        NanopubService candidate = TestServers.service(url + "registry", REGISTRY_TYPE);

        assertEquals("INACCESSIBLE", byAddress.getStatusString());
        assertEquals("INACCESSIBLE", byName.getStatusString());
        assertFalse(scanner.isTestInstance(client, candidate));
        assertEquals(List.of(), requests, "No request reaches the local server");

        assertEquals("OK", probe(localScanner(ServerScanner.PROBE_DEADLINE_MS), localClient(), url, NANODASH_TYPE)
                .getStatusString(), "The server is there for a scanner that does connect to it");
    }

    /**
     * Start a local server whose /query/ redirects to the given location, and which answers
     * any other path as a query service that is ready.
     *
     * @param location where /query/ redirects to; "PORT" stands for the server's own port
     * @return the port the server listens on
     * @throws IOException if the local server cannot be started
     */
    private int redirectingServer(String location) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        toClose.add(() -> server.stop(0));
        int port = server.getAddress().getPort();
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().getPath());
            if (exchange.getRequestURI().getPath().equals("/query/")) {
                exchange.getResponseHeaders().add("Location", location.replace("PORT", String.valueOf(port)));
                exchange.sendResponseHeaders(302, -1);
            } else {
                exchange.getResponseHeaders().add("Nanopub-Query-Status", "READY");
                exchange.sendResponseHeaders(200, -1);
            }
            exchange.close();
        });
        server.start();
        return port;
    }

    /**
     * A redirect is followed, as before: a service that sends one works for its users, and
     * showing it as down would take it out of the router's choice.
     *
     * @throws IOException if the local server cannot be started
     */
    @Test
    void aRedirectIsFollowed() throws IOException {
        int port = redirectingServer("/elsewhere/");

        ServerData d = probe(localScanner(ServerScanner.PROBE_DEADLINE_MS), localClient(),
                "http://127.0.0.1:" + port + "/query/", QUERY_TYPE);

        assertEquals("OK", d.getStatusString());
        assertEquals(List.of("/query/", "/elsewhere/"), requests);
    }

    /**
     * Where a redirect leads is checked like the announced URL: a service at a public address
     * cannot send the monitor on to an address that is not public.
     *
     * @throws IOException if the local server cannot be started
     */
    @Test
    void aRedirectToAnAddressThatIsNotPublicIsNotFollowed() throws IOException {
        int port = redirectingServer("http://internal.example:PORT/elsewhere/");
        InetAddress[] local = {InetAddress.getLoopbackAddress()};
        // "announced.example" stands for a public host, which the local server plays; every
        // other name resolves to the local machine and goes through the production check.
        PublicAddressResolver production = new PublicAddressResolver(host -> local);
        DnsResolver resolver = host -> host.equals("announced.example") ? local : production.resolve(host);
        ServerScanner scanner = new ServerScanner(resolver, ServerScanner.PROBE_DEADLINE_MS);
        toClose.add(scanner::shutdown);
        CloseableHttpClient client = ServerScanner.newHttpClient(resolver);
        toClose.add(client);

        ServerData d = probe(scanner, client, "http://announced.example:" + port + "/query/", QUERY_TYPE);

        assertEquals("INACCESSIBLE", d.getStatusString());
        assertEquals(List.of("/query/"), requests, "The redirect's target is not requested");
    }

    /**
     * A chain of redirects is followed for a few hops only.
     *
     * @throws IOException if the local server cannot be started
     */
    @Test
    void anEndlessChainOfRedirectsIsGivenUp() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        toClose.add(() -> server.stop(0));
        server.createContext("/", exchange -> {
            // every answer redirects to a path not seen before
            requests.add(exchange.getRequestURI().getPath());
            exchange.getResponseHeaders().add("Location", "/hop" + requests.size() + "/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();

        ServerData d = probe(localScanner(ServerScanner.PROBE_DEADLINE_MS), localClient(),
                "http://127.0.0.1:" + server.getAddress().getPort() + "/query/", QUERY_TYPE);

        assertFalse("OK".equals(d.getStatusString()), d.getStatusString());
        assertEquals(ServerScanner.MAX_REDIRECTS + 1, requests.size(), requests.toString());
    }

    /**
     * A body larger than the limit is not read to its end: a probe that needs the whole body
     * fails, and a registry's info is left unknown.
     *
     * @throws IOException if the local server cannot be started
     */
    @Test
    void aBodyLargerThanTheLimitIsNotReadToItsEnd() throws IOException {
        int tooLarge = ServerScanner.MAX_BODY_BYTES + 1024 * 1024;
        String ldf = serverAnswering(out -> body(out, "",
                "<x> <y> <http://www.nanopub.org/nschema#Nanopublication> .\n", tooLarge));
        String registry = serverAnswering(out -> body(out, "Nanopub-Registry-Status: ready\r\n",
                "{\"currentSetting\": \"RAcurrent\", \"padding\": \"" + "a".repeat(100), tooLarge));
        ServerScanner scanner = localScanner(ServerScanner.PROBE_DEADLINE_MS);

        ServerData ldfData = probe(scanner, localClient(), ldf, NanopubService.LDF_SERVICE_TYPE_IRI);
        ServerData registryData = probe(scanner, localClient(), registry + "registry", REGISTRY_TYPE);

        assertEquals("BROKEN", ldfData.getStatusString());
        assertEquals("OK", registryData.getStatusString(), "A registry is judged by its status header");
        assertNull(registryData.getCurrentSetting());
    }

    /**
     * A body within the limit is read as before.
     *
     * @throws IOException if the local server cannot be started
     */
    @Test
    void aBodyWithinTheLimitIsRead() throws IOException {
        String line = "<x> <y> <http://www.nanopub.org/nschema#Nanopublication> .\n";
        String ldf = serverAnswering(out -> body(out, "", line, line.length() * 10000));

        ServerData d = probe(localScanner(ServerScanner.PROBE_DEADLINE_MS), localClient(), ldf, NanopubService.LDF_SERVICE_TYPE_IRI);

        assertEquals("OK", d.getStatusString());
    }

    /**
     * A server that sends its body a byte at a time, without end, holds a probe only until the
     * probe's time is up, and has then failed the test whatever its headers said.
     *
     * @throws IOException if the local server cannot be started
     */
    @Test
    void aBodySentWithoutEndIsCutOffWhenTheTimeIsUp() throws IOException {
        String ldf = serverAnswering(out -> {
            write(out, "HTTP/1.1 200 OK\r\n\r\n");
            drip(out, "<x> <y> <http://www.nanopub.org/nschema#Nanopublication> .\n");
        });
        String registry = serverAnswering(out -> {
            write(out, "HTTP/1.1 200 OK\r\nNanopub-Registry-Status: ready\r\nNanopub-Registry-Version: 1.4.0\r\n\r\n{\"stores\": [");
            drip(out, "{},");
        });
        String server = serverAnswering(out -> {
            write(out, "HTTP/1.1 200 OK\r\n\r\n[");
            drip(out, "1,");
        });
        ServerScanner scanner = localScanner(1000);

        ServerData ldfData = probe(scanner, localClient(), ldf, NanopubService.LDF_SERVICE_TYPE_IRI);
        ServerData registryData = probe(scanner, localClient(), registry + "registry", REGISTRY_TYPE);
        ServerData serverData = probe(scanner, localClient(), server, NanopubService.NANOPUB_SERVER_TYPE_IRI);

        assertEquals("BROKEN", ldfData.getStatusString());
        assertEquals("INACCESSIBLE", registryData.getStatusString());
        assertEquals(0.0f, registryData.getSuccessRatio(), "A registry that does not finish its answer has failed the test");
        assertEquals("INACCESSIBLE", serverData.getStatusString());
    }

    /**
     * A server that never gets to the end of its headers holds a probe only until the probe's
     * time is up, be it a test of a known service or the search for a test instance.
     *
     * @throws IOException if the local server cannot be started
     */
    @Test
    void headersSentWithoutEndAreCutOffWhenTheTimeIsUp() throws IOException {
        String url = serverAnswering(out -> {
            write(out, "HTTP/1.1 200 OK\r\n");
            drip(out, "X-Padding: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\r\n");
        });
        ServerScanner scanner = localScanner(1000);
        CloseableHttpClient client = localClient();

        ServerData d = probe(scanner, client, url, QUERY_TYPE);
        boolean testInstance = assertTimeoutPreemptively(WELL_WITHIN,
                () -> scanner.isTestInstance(client, TestServers.service(url, QUERY_TYPE)));

        assertEquals("INACCESSIBLE", d.getStatusString());
        assertFalse(testInstance);
    }

    /**
     * A body no probe reads, or the rest of one a probe has read enough of, is not waited for:
     * the probe is done once it has what it needs, even if the server would go on sending
     * forever. The bodies here announce their length, which is when handing back a connection
     * the usual way reads the body to its end.
     *
     * @throws IOException if the local server cannot be started
     */
    @Test
    void aBodyNoProbeNeedsIsNotWaitedFor() throws IOException {
        String query = serverAnswering(out -> {
            write(out, "HTTP/1.1 200 OK\r\nNanopub-Query-Status: READY\r\nNanopub-Query-Test-Instance: true\r\n"
                    + "Content-Length: 1000000000\r\n\r\n");
            drip(out, "<html>");
        });
        String grlc = serverAnswering(out -> {
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: 1000000000\r\n\r\ncount\n12345678\n");
            drip(out, "12345678\n");
        });
        String chunked = serverAnswering(out -> {
            write(out, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nf\r\ncount\n12345678\n\r\n");
            drip(out, "9\r\n12345678\n\r\n");
        });
        // The time each probe may take is far longer than this test may: it is not what ends them.
        ServerScanner scanner = localScanner(10 * WELL_WITHIN.toMillis());
        CloseableHttpClient client = localClient();

        ServerData queryData = probe(scanner, client, query, QUERY_TYPE);
        boolean testInstance = assertTimeoutPreemptively(WELL_WITHIN,
                () -> scanner.isTestInstance(client, TestServers.service(query, QUERY_TYPE)));
        ServerData grlcData = probe(scanner, client, grlc, NanopubService.GRLC_SERVICE_TYPE_IRI);
        ServerData chunkedData = probe(scanner, client, chunked, NanopubService.GRLC_SERVICE_TYPE_IRI);

        assertEquals("OK", queryData.getStatusString());
        assertTrue(testInstance);
        assertEquals("OK", grlcData.getStatusString());
        assertEquals("OK", chunkedData.getStatusString());
    }

    /**
     * What a server reports about itself is cut off at a length that is safe to keep and show.
     *
     * @throws IOException if the local server cannot be started
     */
    @Test
    void whatAServerReportsAboutItselfIsCutOff() throws IOException {
        String tooLong = "v".repeat(5000);
        String registry = serverAnswering(out -> {
            String json = "{\"currentSetting\": \"" + tooLong + "\", \"originalSetting\": \"RAoriginal\"}";
            write(out, "HTTP/1.1 200 OK\r\nNanopub-Registry-Status: ready\r\nNanopub-Registry-Version: " + tooLong
                    + "\r\nNanopub-Registry-Trust-State-Hash: " + tooLong + "\r\nNanopub-Registry-Trust-Network-Hash: " + tooLong
                    + "\r\nContent-Length: " + json.length() + "\r\n\r\n" + json);
        });
        String query = serverAnswering(out -> write(out, "HTTP/1.1 200 OK\r\nNanopub-Query-Status: " + tooLong
                + "\r\nNanopub-Query-Loaded-Nanopub-Checksum: " + tooLong + "\r\nContent-Length: 0\r\n\r\n"));
        ServerScanner scanner = localScanner(ServerScanner.PROBE_DEADLINE_MS);
        String cutOff = "v".repeat(ServerScanner.MAX_REPORTED_LENGTH);

        ServerData registryData = probe(scanner, localClient(), registry + "registry", REGISTRY_TYPE);
        ServerData queryData = probe(scanner, localClient(), query, QUERY_TYPE);

        assertEquals("OK", registryData.getStatusString());
        assertEquals(cutOff, registryData.getVersion());
        assertEquals(cutOff, registryData.getTrustStateHash());
        assertEquals(cutOff, registryData.getTrustNetworkHash());
        assertEquals(cutOff, registryData.getCurrentSetting());
        assertEquals("RAoriginal", registryData.getOriginalSetting());
        assertEquals("STATUS: " + cutOff, queryData.getStatusString());
        assertEquals(cutOff, queryData.getLoadedNanopubChecksum());
    }

    /**
     * Response headers beyond any reasonable size are not read: the service is inaccessible.
     *
     * @throws IOException if the local server cannot be started
     */
    @Test
    void oversizedHeadersAreNotRead() throws IOException {
        String longLine = serverAnswering(out -> write(out, "HTTP/1.1 200 OK\r\nNanodash-Version: " + "v".repeat(100 * 1000)
                + "\r\nContent-Length: 0\r\n\r\n"));
        String manyLines = serverAnswering(out -> write(out, "HTTP/1.1 200 OK\r\n" + "X-Padding: a\r\n".repeat(10 * 1000)
                + "Content-Length: 0\r\n\r\n"));
        ServerScanner scanner = localScanner(ServerScanner.PROBE_DEADLINE_MS);

        assertEquals("INACCESSIBLE", probe(scanner, localClient(), longLine, NANODASH_TYPE).getStatusString());
        assertEquals("INACCESSIBLE", probe(scanner, localClient(), manyLines, NANODASH_TYPE).getStatusString());
    }

    /**
     * A scan cycle that tested every server records when it finished.
     *
     * @throws IOException if the local server cannot be started
     */
    @Test
    void aFinishedScanCycleRecordsItsTime() throws IOException {
        String url = serverAnswering(out -> write(out, "HTTP/1.1 200 OK\r\nNanodash-Version: 3.0\r\nContent-Length: 0\r\n\r\n"));
        NanopubService nanodash = TestServers.service(url, NANODASH_TYPE);
        ServerList sl = TestServers.serverList(nanodash);
        long before = System.currentTimeMillis();

        assertTimeoutPreemptively(WELL_WITHIN,
                () -> localScanner(ServerScanner.PROBE_DEADLINE_MS).run(LoggerFactory.getLogger(ServerScannerLimitsTest.class)));

        assertEquals("OK", sl.getServerData(nanodash).getStatusString());
        assertNotNull(ServerScanner.getLastScanCompletedAt());
        assertTrue(ServerScanner.getLastScanCompletedAt() >= before);
        assertTrue(ServerScanner.getLastScanCompletedAt() <= System.currentTimeMillis());
    }

    /**
     * A scanner that has been shut down scans no more, and records no finished cycle.
     *
     * @throws Exception if waiting to tell the times apart is interrupted
     */
    @Test
    void aScannerThatWasShutDownScansNoMore() throws Exception {
        String url = serverAnswering(out -> write(out, "HTTP/1.1 200 OK\r\nNanodash-Version: 3.0\r\nContent-Length: 0\r\n\r\n"));
        NanopubService nanodash = TestServers.service(url, NANODASH_TYPE);
        ServerList sl = TestServers.serverList(nanodash);
        ServerScanner scanner = localScanner(ServerScanner.PROBE_DEADLINE_MS);
        scanner.run(LoggerFactory.getLogger(ServerScannerLimitsTest.class));
        Long finished = ServerScanner.getLastScanCompletedAt();
        int requestsSoFar = requests.size();
        Thread.sleep(5);

        scanner.shutdown();
        scanner.run(LoggerFactory.getLogger(ServerScannerLimitsTest.class));
        scanner.testServer(localClient(), sl.getServerData(nanodash));

        assertTrue(scanner.isShutDown());
        assertEquals(requestsSoFar, requests.size());
        assertEquals(finished, ServerScanner.getLastScanCompletedAt());
    }

}
