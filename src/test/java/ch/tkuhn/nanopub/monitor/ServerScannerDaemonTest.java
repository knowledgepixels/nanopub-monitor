package ch.tkuhn.nanopub.monitor;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks how the scanner daemon is started, restarted and stopped. The daemon scans an empty
 * server list here, so it requests nothing.
 */
class ServerScannerDaemonTest {

    /**
     * Give the daemon an empty list to scan.
     */
    @BeforeEach
    void setUp() {
        TestServers.serverList();
    }

    /**
     * Stop the daemon, so that it does not scan the lists of the tests that follow.
     */
    @AfterEach
    void tearDown() {
        ServerScanner.stopDaemon();
    }

    /**
     * Count the threads of running scanner tasks.
     *
     * @return the number of live threads named like the scanner's task
     */
    private static long scannerThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().startsWith("server-scanner Task"))
                .count();
    }

    /**
     * Wait for the scanner tasks that earlier tests stopped to have ended, which they do a
     * moment after being told to.
     *
     * @throws InterruptedException if the wait is interrupted
     */
    private static void awaitNoScannerThreads() throws InterruptedException {
        long giveUpAt = System.currentTimeMillis() + 10 * 1000;
        while (scannerThreads() > 0 && System.currentTimeMillis() < giveUpAt) {
            Thread.sleep(10);
        }
        assertEquals(0, scannerThreads(), "A stopped scanner task ends");
    }

    /**
     * However many callers start the daemon at the same moment, one scanner is started.
     *
     * @throws InterruptedException if waiting for the callers is interrupted
     */
    @Test
    void startingTheDaemonFromManyThreadsStartsOneScanner() throws InterruptedException {
        awaitNoScannerThreads();
        Set<ServerScanner> seen = ConcurrentHashMap.newKeySet();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> callers = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            Thread caller = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException ex) {
                    return;
                }
                ServerScanner.initDaemon();
                seen.add(ServerScanner.current());
            });
            callers.add(caller);
            caller.start();
        }

        go.countDown();
        for (Thread caller : callers) {
            caller.join();
        }

        assertEquals(1, seen.size(), "Every caller finds the same scanner");
        assertEquals(1, scannerThreads());
    }

    /**
     * A scanner that shows signs of life is left alone.
     */
    @Test
    void aLivingScannerIsLeftAlone() {
        ServerScanner.initDaemon();
        ServerScanner scanner = ServerScanner.current();

        ServerScanner.ensureRunning(System.currentTimeMillis() + ServerScanner.RESTART_AFTER_MS / 2);

        assertSame(scanner, ServerScanner.current());
        assertFalse(scanner.isShutDown());
    }

    /**
     * A scanner that has shown no sign of life for too long is shut down and replaced.
     */
    @Test
    void aScannerWithoutSignsOfLifeIsShutDownAndReplaced() {
        ServerScanner.initDaemon();
        ServerScanner stuck = ServerScanner.current();

        ServerScanner.ensureRunning(System.currentTimeMillis() + ServerScanner.RESTART_AFTER_MS + 60 * 1000);

        assertTrue(stuck.isShutDown(), "The old scanner's threads and connections are not left behind");
        assertNotNull(ServerScanner.current());
        assertNotSame(stuck, ServerScanner.current());
        assertFalse(ServerScanner.current().isShutDown());
    }

    /**
     * Stopping the daemon shuts its scanner down and ends its task, and it can be started again.
     *
     * @throws InterruptedException if waiting for the task to end is interrupted
     */
    @Test
    void theDaemonCanBeStoppedAndStartedAgain() throws InterruptedException {
        ServerScanner.initDaemon();
        ServerScanner first = ServerScanner.current();

        ServerScanner.stopDaemon();

        assertTrue(first.isShutDown());
        assertNull(ServerScanner.current());
        awaitNoScannerThreads();

        ServerScanner.initDaemon();

        assertNotNull(ServerScanner.current());
        assertNotSame(first, ServerScanner.current());
    }

    /**
     * A daemon that is switched off is not started.
     */
    @Test
    void aDaemonSwitchedOffIsNotStarted() {
        ServerScanner.setDaemonEnabled(false);
        try {
            ServerScanner.initDaemon();

            assertNull(ServerScanner.current());
        } finally {
            ServerScanner.setDaemonEnabled(true);
        }
    }

}
