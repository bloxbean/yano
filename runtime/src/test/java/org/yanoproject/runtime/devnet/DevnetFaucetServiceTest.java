package org.yanoproject.runtime.devnet;

import com.bloxbean.cardano.yaci.core.storage.ChainState;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.events.RollbackEvent;
import org.yanoproject.runtime.blockproducer.BlockProducerService;
import org.yanoproject.runtime.producer.ProducerSubsystem;
import org.yanoproject.runtime.utxo.UtxoStoreWriter;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DevnetFaucetServiceTest {
    private static final String PAYMENT_ADDRESS =
            "addr_test1qz2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer3jcu5d8ps7zex2k2xt3uqxgjqnnj83ws8lhrn648jjxtwq2ytjqp";

    @Test
    void malformedShelleyAddressDoesNotMutateOrDegradeTheDevnet() {
        var store = FakeUtxoStore.enabled();
        var service = new DevnetFaucetService(() -> true, () -> true, () -> store,
                (operation, message, failure) -> { throw new AssertionError("Bad input degraded the node", failure); });
        String bad = "addr_test1qpzry9x8gf2tvdw0s3jn54khce6mua7lg5f0u37t9k0cc6qf9s6q";
        var error = assertThrows(IllegalArgumentException.class, () -> service.fundAddress(bad, 1));
        assertEquals("Malformed Shelley payment address: " + bad, error.getMessage());
        assertEquals(null, store.address);
        assertEquals("tx", service.fundAddress(PAYMENT_ADDRESS, 1).txHash());
    }

    @Test
    void fundAddressInjectsFaucetUtxoAndReturnsReference() {
        FakeUtxoStore store = new FakeUtxoStore(true, "abc123");
        DevnetFaucetService service = new DevnetFaucetService(() -> true, () -> true, () -> store);

        var result = service.fundAddress(PAYMENT_ADDRESS, 42L);

        assertEquals("abc123", result.txHash());
        assertEquals(0, result.index());
        assertEquals(42L, result.lovelace());
        assertEquals(PAYMENT_ADDRESS, store.address);
        assertEquals(42L, store.lovelace);
    }

    @Test
    void requiresDevMode() {
        DevnetFaucetService service = new DevnetFaucetService(() -> false, () -> true, FakeUtxoStore::enabled);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> service.fundAddress("addr", 1));

        assertEquals("Faucet requires dev mode (yano.dev-mode=true)", error.getMessage());
    }

    @Test
    void requiresDevnetProduction() {
        DevnetFaucetService service = new DevnetFaucetService(() -> true, () -> false, FakeUtxoStore::enabled);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> service.fundAddress("addr", 1));

        assertEquals("Faucet requires block producer to be running", error.getMessage());
    }

    @Test
    void allowsDevModeSlotLeaderProduction() {
        ProducerSubsystem producerSubsystem = new ProducerSubsystem();
        producerSubsystem.installSlotLeader(new FakeBlockProducer());
        FakeUtxoStore store = new FakeUtxoStore(true, "slotleader-tx");
        DevnetFaucetService service = new DevnetFaucetService(
                () -> true,
                producerSubsystem::hasProduction,
                () -> store);

        var result = service.fundAddress(PAYMENT_ADDRESS, 7L);

        assertEquals("slotleader-tx", result.txHash());
        assertEquals(7L, result.lovelace());
    }

    @Test
    void requiresEnabledUtxoStore() {
        DevnetFaucetService service = new DevnetFaucetService(() -> true, () -> true,
                () -> new FakeUtxoStore(false, "ignored"));

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> service.fundAddress("addr", 1));

        assertEquals("Faucet requires UTXO store to be enabled", error.getMessage());
    }

    @Test
    void rejectsInvalidInput() {
        DevnetFaucetService service = new DevnetFaucetService(() -> true, () -> true, FakeUtxoStore::enabled);

        assertEquals("Address must not be empty",
                assertThrows(IllegalArgumentException.class, () -> service.fundAddress(" ", 1)).getMessage());
        assertEquals("Lovelace amount must be positive",
                assertThrows(IllegalArgumentException.class, () -> service.fundAddress("addr", 0)).getMessage());
    }

    @Test
    void contributorPreflightRejectionDoesNotMarkRuntimeDegraded() {
        FakeUtxoStore store = FakeUtxoStore.enabled();
        store.rejectMaintenance = true;
        DevnetFaucetService service = new DevnetFaucetService(() -> true, () -> true, () -> store,
                (operation, message, failure) -> { throw new AssertionError("Preflight must not degrade runtime"); });
        assertThrows(IllegalStateException.class, () -> service.fundAddress("addr", 1));
        assertEquals(null, store.address);
    }

    private static final class FakeUtxoStore implements UtxoStoreWriter {
        private final boolean enabled;
        private final String txHash;
        private String address;
        private long lovelace;
        private boolean rejectMaintenance;

        private FakeUtxoStore(boolean enabled, String txHash) {
            this.enabled = enabled;
            this.txHash = txHash;
        }

        static FakeUtxoStore enabled() {
            return new FakeUtxoStore(true, "tx");
        }

        @Override
        public void applyBlock(BlockAppliedEvent e) {
        }

        @Override
        public void rollbackTo(RollbackEvent e) {
        }

        @Override
        public void reconcile(ChainState chainState) {
        }

        @Override
        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public String injectFaucetUtxo(String address, long lovelace) {
            this.address = address;
            this.lovelace = lovelace;
            return txHash;
        }

        @Override
        public void requireIndexMaintenanceAllowed(String operation) {
            if (rejectMaintenance) throw new IllegalStateException("Unsupported with contributors");
        }
    }

    private static final class FakeBlockProducer implements BlockProducerService {
        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public boolean isRunning() {
            return false;
        }

        @Override
        public void resetToChainTip() {
        }
    }
}
