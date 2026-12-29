package org.yanoproject.runtime.devnet;

import org.yanoproject.api.model.FundResult;
import org.yanoproject.api.utxo.StakeCredentialExtractor;
import org.yanoproject.runtime.utxo.UtxoStoreWriter;

import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Devnet faucet operations over the runtime UTXO writer.
 */
public final class DevnetFaucetService {
    private final BooleanSupplier devMode;
    private final BooleanSupplier blockProductionAvailable;
    private final Supplier<UtxoStoreWriter> utxoStoreSupplier;
    private final MaintenanceFailureReporter failureReporter;

    public DevnetFaucetService(BooleanSupplier devMode,
                               BooleanSupplier blockProductionAvailable,
                               Supplier<UtxoStoreWriter> utxoStoreSupplier) {
        this(devMode, blockProductionAvailable, utxoStoreSupplier, MaintenanceFailureReporter.noop());
    }

    public DevnetFaucetService(BooleanSupplier devMode,
                               BooleanSupplier blockProductionAvailable,
                               Supplier<UtxoStoreWriter> utxoStoreSupplier,
                               MaintenanceFailureReporter failureReporter) {
        this.devMode = Objects.requireNonNull(devMode, "devMode");
        this.blockProductionAvailable = Objects.requireNonNull(blockProductionAvailable, "blockProductionAvailable");
        this.utxoStoreSupplier = Objects.requireNonNull(utxoStoreSupplier, "utxoStoreSupplier");
        this.failureReporter = failureReporter != null ? failureReporter : MaintenanceFailureReporter.noop();
    }

    public FundResult fundAddress(String address, long lovelace) {
        requireDevMode();

        UtxoStoreWriter utxoStore = utxoStoreSupplier.get();
        if (utxoStore == null || !utxoStore.isEnabled()) {
            throw new IllegalStateException("Faucet requires UTXO store to be enabled");
        }
        if (address == null || address.isBlank()) {
            throw new IllegalArgumentException("Address must not be empty");
        }
        if (lovelace <= 0) {
            throw new IllegalArgumentException("Lovelace amount must be positive");
        }

        // Use the same Shelley parser as the stake index before entering the mutation section.
        // A malformed payment address is a client error. A null result is valid for Byron.
        StakeCredentialExtractor.parseAddressOrNull(address);
        utxoStore.requireIndexMaintenanceAllowed("Faucet injection");
        try {
            String txHash = utxoStore.injectFaucetUtxo(address, lovelace);
            return new FundResult(txHash, 0, lovelace);
        } catch (RuntimeException | Error e) {
            failureReporter.markDegraded(
                    "devnet faucet",
                    "Devnet faucet failed while injecting UTXO state; restart required",
                    e);
            throw e;
        }
    }

    private void requireDevMode() {
        if (!devMode.getAsBoolean()) {
            throw new IllegalStateException("Faucet requires dev mode (yano.dev-mode=true)");
        }
        if (!blockProductionAvailable.getAsBoolean()) {
            throw new IllegalStateException("Faucet requires block producer to be running");
        }
    }
}
