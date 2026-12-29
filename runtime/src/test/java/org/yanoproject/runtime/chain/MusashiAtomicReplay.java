package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.RocksDB;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;
import org.yanoproject.runtime.blockproducer.ProtocolParamsMapper;
import org.yanoproject.runtime.ledger.canonical.RocksCanonicalSnapshotSource;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.ledgerstate.AccountStateCfNames;
import org.yanoproject.ledgerstate.DefaultAccountStateStore;
import org.yanoproject.ledgerstate.EpochParamTracker;
import org.yanoproject.ledgerstate.MusashiCheckpoint;
import org.yanoproject.ledgerstate.EpochBoundaryProcessor;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;

import java.math.BigInteger;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.runtime.chain.MusashiUtxoReplay.*;

/** Keep the selected header and checked ledger database separate from the availability store. */
final class MusashiAtomicReplay {
    private MusashiAtomicReplay() {}

    private static DefaultAccountStateStore accounts(DirectRocksDBChainState chain) {
        var params = new EpochParamProvider() {
            @Override public int getProtocolMajor(long epoch) { return 12; }
            @Override public long getEpochLength() { return 21_600; }
            @Override public BigInteger getKeyDeposit(long epoch) { return BigInteger.valueOf(2_000_000); }
            @Override public BigInteger getPoolDeposit(long epoch) { return BigInteger.valueOf(500_000_000); }
        };
        var accounts = new DefaultAccountStateStore((RocksDB) chain.getDb(),
                name -> (ColumnFamilyHandle) chain.getColumnFamilyHandle(name),
                LoggerFactory.getLogger(MusashiAtomicReplay.class), true, params);
        accounts.setNetworkMagic(164);
        accounts.setParamTracker(new EpochParamTracker(params, true, (RocksDB) chain.getDb(),
                (ColumnFamilyHandle) chain.getColumnFamilyHandle(AccountStateCfNames.EPOCH_PARAMS)));
        return accounts;
    }

    static void verify(Path path, EndorserStore source) throws Exception {
        Map<String, BigInteger> deposits;
        Map<Outpoint, UtxoEntry> fixed;
        try (var chain = new DirectRocksDBChainState(path.toString()); var utxos = open(chain)) {
            var state = accounts(chain);
            var first = source.getBlockByNumber(FIRST);
            var initial = RawBlock.of(first);
            var parent = initial.rawHeader();
            chain.forceStoreBlockHeader(parent.hash(), FIRST, parent.slot(), initial.header().bytes());
            chain.forceStoreBlock(parent.hash(), FIRST, parent.slot(), first);
            var inputs = inputs();
            inputs.addAll(bootstrap(readOnlyFixture().get(0)));
            utxos.injectBootstrapUtxos(inputs, FIRST, START.getSlot(), START.getHash());
            // Only count the issuer and fee delta after the authenticated starting point.
            state.applyBlock(new BlockAppliedEvent(Era.Dijkstra, START.getSlot(), FIRST, START.getHash(),
                    Block.builder().era(Era.Dijkstra).build()));
            var ledger = new MusashiLedgerReplay(utxos);
            fixed = ledger.fixedInputs();
            assertThat(fixed).hasSize(11);
            deposits = ledger.scriptDeposits();
            var params = ProtocolParamsMapper.fromNodeProtocolParamSnapshot(Files.readString(LeiosVoteFixture.parametersPath()), 30);
            var gate = chain.canonicalStateGate();
            gate.configureEpochCalculator(LeiosVoteFixture::musashiEpoch);
            gate.configureLedgerEpochReader(() -> RocksCanonicalSnapshotSource.completedBoundaryEpoch(state));
            gate.installSnapshotSource(new RocksCanonicalSnapshotSource(() -> (RocksDB) chain.getDb(),
                    () -> state, () -> utxos, epoch -> epoch == 30 ? Optional.of(params) : Optional.empty(), () -> false));
            gate.refreshTip();
            compare(utxos, FIRST, 21_812, INPUTS, fixed);
            state.getParamTracker().applyEnactedParamChange(30, LeiosVoteFixture.enactedParameters());
            MusashiCheckpoint.seed((RocksDB) chain.getDb(),
                    (ColumnFamilyHandle) chain.getColumnFamilyHandle(AccountStateCfNames.ACCT_STATE),
                    (ColumnFamilyHandle) chain.getColumnFamilyHandle(AccountStateCfNames.EPOCH_DELEG_SNAPSHOT),
                    LeiosVoteFixture.epoch30Snapshot(), deposits);
            for (long n = FIRST + 1; n <= LAST; n++) {
                var bytes = source.getBlockByNumber(n);
                var raw = RawBlock.of(bytes);
                var header = raw.rawHeader();
                var data = source.companion(header.hash());
                chain.storeBlockHeader(header.hash(), n, header.slot(), raw.header().bytes());
                if (n == FIRST + 1) {
                    var previous = parent;
                    state.setBoundaryStep(30, EpochBoundaryProcessor.STEP_STARTED);
                    assertThatThrownBy(() -> ledger.commit(previous, bytes, data, chain, state, utxos))
                            .hasMessageContaining("Incomplete epoch");
                    state.setBoundaryStep(30, EpochBoundaryProcessor.STEP_COMPLETE);
                }
                if (n == 31399) {
                    var previous = parent;
                    var generation = gate.generation();
                    var fees = state.getEpochFees(30);
                    var corrupt = Arrays.copyOf(data, data.length);
                    corrupt[corrupt.length - 1] ^= 1;
                    assertThatThrownBy(() -> ledger.commit(previous, bytes, corrupt, chain, state, utxos))
                            .isInstanceOf(IllegalArgumentException.class);
                    assertThat(gate.generation()).isEqualTo(generation);
                    assertThat(gate.liveSnapshotCount()).isZero();
                    assertThat(chain.getBlock(header.hash())).isNull();
                    assertThat(chain.companion(header.hash())).isNull();
                    assertThat(state.getEpochFees(30)).isEqualTo(fees);
                }
                ledger.commit(parent, bytes, data, chain, state, utxos);
                assertThat(gate.liveSnapshotCount()).isZero();
                assertThat(chain.getTip().getBlockNumber()).isEqualTo(n);
                assertThat(chain.companion(header.hash())).isEqualTo(data);
                assertThat(state.getLatestAppliedSlot()).isEqualTo(header.slot());
                assertThat(utxos.getLastAppliedBlock()).isEqualTo(n);
                parent = header;
            }
            ledger.compare(utxos);
        }
        try (var chain = new DirectRocksDBChainState(path.toString()); var utxos = open(chain)) {
            var state = accounts(chain);
            assertThat(chain.getTip().getBlockNumber()).isEqualTo(LAST);
            assertThat(state.getParamTracker().getProtocolMajor(30)).isEqualTo(12);
            assertThat(state.leiosStakeForVotingEpoch(30).pools()).hasSize(LeiosVoteFixture.epoch30Snapshot().pools().size());
            deposits.forEach((hash, deposit) -> {
                assertThat(state.getStakeDeposit(1, hash)).contains(deposit);
                assertThat(state.getRewardBalance(1, hash)).contains(BigInteger.ZERO);
            });
            assertThat(state.getLatestAppliedSlot()).isEqualTo(chain.getTip().getSlot());
            assertThat(state.getEpochFees(30)).isEqualTo(BigInteger.valueOf(34_942_263_446L));
            assertThat(state.getPoolBlockCounts(30).values().stream().mapToLong(Long::longValue).sum()).isEqualTo(108);
            compare(utxos, LAST, 22_632, OUTPUTS, fixed);
            state.rollbackToSlot(START.getSlot());
            utxos.rollbackToPoint(START);
            chain.rollbackTo(START);
            assertThat(state.getEpochFees(30)).isZero();
            assertThat(state.getPoolBlockCounts(30)).isEmpty();
            assertThat(state.getLatestAppliedSlot()).isEqualTo(START.getSlot());
            compare(utxos, FIRST, 21_812, INPUTS, fixed);
        }
    }
}
