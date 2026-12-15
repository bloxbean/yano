package org.yanoproject.runtime.server;

import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import org.yanoproject.runtime.chain.InMemoryChainState;
import org.yanoproject.runtime.era.EraBoundary;
import org.yanoproject.runtime.tx.TransactionAdmission;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNull;

class ServeSubsystemTest {

    @Test
    void capsCardanoAtV15WithoutRemovingAppProtocols() {
        var cardano = ServeSubsystem.supportedVersions(42L, 1, false).getVersionDataMap();
        var mixed = ServeSubsystem.supportedVersions(42L, 1, true).getVersionDataMap();
        assertTrue(cardano.containsKey(15L));
        assertTrue(cardano.keySet().stream().allMatch(version -> version <= 15));
        assertTrue(mixed.containsKey(100L));
        assertTrue(mixed.keySet().containsAll(cardano.keySet()));
        assertFalse(mixed.containsKey(16L));
    }

    @Test
    void liveRelayPausesAtUnsupportedBodyAndResumesOnlyAfterRewind() throws Exception {
        var state = new InMemoryChainState();
        var boundary = state.canonicalStateGate().eraBoundary();
        var server = new ServeSubsystem(0, 42, state, noopTransactionAdmission(), true,
                LoggerFactory.getLogger(ServeSubsystemTest.class));
        try {
            server.start();
            assertTrue(server.isRunning());
            var worker = (Thread) getField(server, "serverThread");
            assertThrows(EraBoundary.UnsupportedEra.class, () -> boundary.checkEffectiveProtocol(12, 60));
            assertNull(server.server());
            assertFalse(server.notifyNewDataAvailable());
            assertTrue(server.health().message().contains("protocol 12"));
            worker.join(10000);
            assertFalse(worker.isAlive());
            server.start();
            assertFalse(server.isRunning());
            state.rollbackToOrigin();
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (!server.isRunning() && System.nanoTime() < deadline) Thread.sleep(20);
            assertTrue(server.isRunning());
        } finally {
            server.stop();
        }
    }

    @Test
    void operatorStopWhilePausedCancelsAutomaticResume() {
        var state = new InMemoryChainState();
        var boundary = state.canonicalStateGate().eraBoundary();
        var server = new ServeSubsystem(0, 42, state, noopTransactionAdmission(), true,
                LoggerFactory.getLogger(ServeSubsystemTest.class));
        assertThrows(EraBoundary.UnsupportedEra.class, () -> boundary.checkEffectiveProtocol(12, 1));
        server.start();
        assertFalse(server.isRunning());
        server.stop();
        state.rollbackToOrigin();
        assertTrue(boundary.ready());
        assertFalse(server.isRunning());
    }

    @Test
    void stopAndAwaitRetainsHandlesWhenServerThreadDoesNotStop() throws Exception {
        ChainState chainState = new InMemoryChainState();
        ServeSubsystem subsystem = new ServeSubsystem(
                0,
                42L,
                chainState,
                noopTransactionAdmission(),
                false,
                LoggerFactory.getLogger(ServeSubsystemTest.class));
        TestNodeServer server = new TestNodeServer(chainState);
        CountDownLatch release = new CountDownLatch(1);
        Thread serverThread = new Thread(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "ServeSubsystemTest-blocked-server");
        serverThread.setDaemon(true);
        serverThread.start();

        setField(subsystem, "nodeServer", server);
        setField(subsystem, "serverThread", serverThread);
        running(subsystem).set(true);

        try {
            assertFalse(subsystem.stopAndAwait(Duration.ofMillis(10)));
            assertSame(server, getField(subsystem, "nodeServer"));
            assertSame(serverThread, getField(subsystem, "serverThread"));
            assertFalse(subsystem.isRunning());
            assertTrue(server.shutdownCalled);
        } finally {
            release.countDown();
            serverThread.join(1000);
        }
    }

    private static AtomicBoolean running(ServeSubsystem subsystem) throws Exception {
        return (AtomicBoolean) getField(subsystem, "running");
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static TransactionAdmission noopTransactionAdmission() {
        return new TransactionAdmission() {
            @Override
            public String admitTransaction(byte[] txCbor, String origin) {
                return "tx";
            }

            @Override
            public int mempoolSize() {
                return 0;
            }
        };
    }

    private static final class TestNodeServer extends NodeServer {
        private boolean shutdownCalled;

        private TestNodeServer(ChainState chainState) {
            super(0, N2NVersionTableConstant.v11AndAbove(42L, false, 0, false), chainState);
        }

        @Override
        public void shutdown() {
            shutdownCalled = true;
        }
    }
}
