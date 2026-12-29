package org.yanoproject.runtime.sync.validation;

import org.yanoproject.runtime.blockproducer.LedgerStakeDataProvider;
import org.yanoproject.api.genesis.GenesisBootstrapData;
import org.yanoproject.ledgerstate.DefaultAccountStateStore;
import java.math.BigInteger;
import java.util.function.Supplier;
import org.yanoproject.runtime.ledger.canonical.CanonicalStateGate;
import org.yanoproject.runtime.ledger.canonical.CanonicalLedgerView;
import org.yanoproject.runtime.ledger.canonical.SnapshotPurpose;
import org.yanoproject.runtime.ledger.canonical.TickedLedgerView;
import org.yanoproject.ledger.rules.view.LedgerStateUnavailableException;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.common.Constants;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.account.AccountStateReadStore;
import org.yanoproject.api.account.LedgerStateProvider;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Header-validation ledger view backed by Yano's account-state read APIs.
 */
public final class LedgerStateHeaderValidationLedgerViewProvider implements HeaderValidationLedgerViewProvider {
    private final LedgerStateProvider ledgerStateProvider;
    private final EpochParamProvider epochParamProvider;
    private final boolean strictOpCertCounter;
    private final LedgerStakeDataProvider stake;
    private final Supplier<GenesisBootstrapData> genesis;
    private final CanonicalStateGate gate;
    private final PendingOpCertCounters pendingCounters;
    private final boolean testnet;

    public LedgerStateHeaderValidationLedgerViewProvider(LedgerStateProvider ledgerStateProvider,
                                                         AccountStateReadStore accountStateReadStore,
                                                         EpochParamProvider epochParamProvider) {
        this(ledgerStateProvider, accountStateReadStore, epochParamProvider, false);
    }

    public LedgerStateHeaderValidationLedgerViewProvider(LedgerStateProvider ledgerStateProvider,
                                                         AccountStateReadStore accountStateReadStore,
                                                         EpochParamProvider epochParamProvider,
                                                         boolean strictOpCertCounter) {
        this(ledgerStateProvider, accountStateReadStore, epochParamProvider, strictOpCertCounter, null, null,
                Constants.MAINNET_PROTOCOL_MAGIC);
    }

    public LedgerStateHeaderValidationLedgerViewProvider(LedgerStateProvider ledgerStateProvider,
                                                         AccountStateReadStore accountStateReadStore,
                                                         EpochParamProvider epochParamProvider,
                                                         boolean strictOpCertCounter,
                                                         Supplier<GenesisBootstrapData> genesis,
                                                         ChainState chainState,
                                                         long protocolMagic) {
        this.testnet = protocolMagic != Constants.MAINNET_PROTOCOL_MAGIC;
        this.genesis = genesis;
        this.gate = chainState == null ? null : CanonicalStateGate.of(chainState);
        this.pendingCounters = chainState == null ? null : new PendingOpCertCounters(chainState);
        this.stake = new LedgerStakeDataProvider(accountStateReadStore);
        this.ledgerStateProvider = Objects.requireNonNull(ledgerStateProvider, "ledgerStateProvider");
        this.epochParamProvider = Objects.requireNonNull(epochParamProvider, "epochParamProvider");
        this.strictOpCertCounter = strictOpCertCounter;
    }

    @Override
    public boolean isTestnet() {
        return testnet;
    }

    @Override
    public Optional<LeaderStakeView> leaderStakeFor(ShelleyHeaderView header) {
        int epoch = epochParamProvider.getEpochSlotCalc().slotToEpoch(header.slot());
        String poolHash = poolHash(header);
        if (epoch == 0 && genesis != null) {
            var initial = genesis.get().shelley();
            var pools = DefaultAccountStateStore.genesisPoolStake(initial);
            var total = pools.values().stream().reduce(BigInteger.ZERO, BigInteger::add);
            return initial.pools().stream().filter(pool -> poolHash.equals(pool.poolHash())).findFirst()
                    .map(pool -> new LeaderStakeView(poolHash, normalize(pool.vrfKeyHash()),
                            pools.getOrDefault(poolHash, BigInteger.ZERO), total,
                            BigDecimal.valueOf(epochParamProvider.getActiveSlotsCoeff())));
        }
        Optional<LedgerStateProvider.PoolParams> poolParams = ledgerStateProvider.getPoolParams(poolHash, epoch);
        if (poolParams.isEmpty()) {
            return Optional.empty();
        }

        var poolStake = stake.getPoolStake(poolHash, epoch);
        var totalStake = stake.getTotalStake(epoch);
        if (poolStake == null || totalStake == null) {
            return Optional.empty();
        }

        return Optional.of(new LeaderStakeView(
                poolHash,
                normalize(poolParams.orElseThrow().vrfKeyHash()),
                poolStake,
                totalStake,
                BigDecimal.valueOf(epochParamProvider.getActiveSlotsCoeff())));
    }

    @Override
    public Optional<ProtocolView> protocolViewFor(ShelleyHeaderView header) {
        int epoch = epochParamProvider.getEpochSlotCalc().slotToEpoch(header.slot());
        // Header sync can cross the fork before the first body of the new epoch ticks the ledger.
        // A Conway genesis seeds governance at the first boundary. No prior vote can enact there.
        if (gate != null && epoch > 1 && epoch > gate.tip().ledgerEpoch()) {
            try (var snapshot = gate.acquireSnapshot(SnapshotPurpose.BLOCK_BUILD).require("header forecast");
                 var base = CanonicalLedgerView.over(snapshot);
                 var ticked = TickedLedgerView.of(base, header.slot())) {
                // A hard fork invalidates the old-era transaction view. The boundary itself
                // still supplies the enacted header protocol and size limit.
                if (snapshot.tip().ledgerEpoch() < epoch) {
                    var boundary = ticked.boundaryPreview().require("header boundary");
                    return boundary.headerParams().map(p -> new ProtocolView(epoch, p.major(),
                            p.minor(), p.maxHeaderSize()));
                }
                var params = ticked.protocolParams().require("header forecast parameters");
                return Optional.of(new ProtocolView(epoch, params.getProtocolMajorVer(),
                        params.getProtocolMinorVer(), params.getMaxBlockHeaderSize()));
            } catch (LedgerStateUnavailableException unavailable) {
                return Optional.empty();
            }
        }
        return Optional.of(new ProtocolView(
                epoch,
                epochParamProvider.getProtocolMajor(epoch),
                epochParamProvider.getProtocolMinor(epoch),
                epochParamProvider.getMaxBlockHeaderSize(epoch)));
    }

    @Override
    public Optional<OpCertStateView> opCertStateFor(ShelleyHeaderView header) {
        String poolHash = poolHash(header);
        int epoch = epochParamProvider.getEpochSlotCalc().slotToEpoch(header.slot());
        if (pendingCounters != null) {
            Long pending = pendingCounters.forParent(header.blockNumber(), header.previousHash(), epoch, poolHash);
            if (pending != null) return Optional.of(new OpCertStateView(poolHash, pending));
        }
        var counter = ledgerStateProvider.getOpCertCounter(poolHash);
        if (counter.isPresent()) {
            return Optional.of(new OpCertStateView(poolHash, counter.getAsLong()));
        }
        if (!strictOpCertCounter) {
            return Optional.empty();
        }

        return ledgerStateProvider.getPoolParams(poolHash, epoch)
                .map(ignored -> new OpCertStateView(poolHash, 0L));
    }

    private static String poolHash(ShelleyHeaderView header) {
        return poolHash(header.issuerVkey());
    }

    static String poolHash(byte[] issuerVkey) {
        return HexUtil.encodeHexString(Blake2bUtil.blake2bHash224(issuerVkey));
    }

    static String vrfKeyHash(ShelleyHeaderView header) {
        return HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(header.vrfVkey()));
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT);
    }
}
