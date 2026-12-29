package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.common.model.SlotConfig;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.spec.NetworkId;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawHeader;
import com.bloxbean.cardano.client.transaction.raw.RawOutput;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosTxBitmap;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxsRequest;
import org.yanoproject.api.util.EpochSlotCalc;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.ledger.rules.TxValidationOutcome;
import org.yanoproject.ledger.rules.TxValidationRequest;
import org.yanoproject.ledger.rules.conway.JavaLedgerValidationEngine;
import org.yanoproject.ledger.rules.ValidationEnv;
import org.yanoproject.ledger.rules.conway.tx.RawRedeemer;
import org.yanoproject.ledger.rules.conway.tx.RawScript;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.dijkstra.DijkstraChecks;
import org.yanoproject.ledger.rules.phase2.DijkstraScript;
import org.yanoproject.ledger.rules.phase2.ForecastHorizon;
import org.yanoproject.ledger.rules.phase2.ScriptPhaseEvaluator;
import org.yanoproject.ledger.rules.phase2.ScriptPhaseResult;
import org.yanoproject.ledger.rules.view.InMemoryLedgerView;
import org.yanoproject.ledger.rules.view.OverlayLedgerView;
import org.yanoproject.ledger.rules.view.model.AccountState;
import org.yanoproject.ledger.rules.view.model.CredentialKey;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;
import org.yanoproject.ledger.scripteval.phase2.JulcScriptPhaseEvaluator;
import org.yanoproject.runtime.blockproducer.ProtocolParamsMapper;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;
import org.yanoproject.ledgerstate.DefaultAccountStateStore;
import org.yanoproject.runtime.utxo.DefaultUtxoStore;
import org.yanoproject.runtime.validation.UtxoConversions;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/** A second state machine starting at the immutable point. Only checked effects may advance its UTxO. */
final class MusashiLedgerReplay {
    private static final SlotConfig SLOTS = new SlotConfig(1000, 0, Instant.parse("2026-12-03T00:00:00Z").toEpochMilli());
    private final Map<Outpoint, UtxoEntry> fixed = new HashMap<>();
    private final Set<Outpoint> live = new HashSet<>();
    private final ProtocolParams params;
    private final ExecutionCounter evaluator = new ExecutionCounter();
    private final JavaLedgerValidationEngine engine = new JavaLedgerValidationEngine(evaluator);
    private final Map<String, Integer> blocks = new TreeMap<>();
    private final Map<CredentialKey, BigInteger> stake = new HashMap<>();
    private final Set<AccountState> accounts = new HashSet<>();
    private OverlayLedgerView view;
    private BigInteger fees = BigInteger.ZERO;
    private int count;

    MusashiLedgerReplay(DefaultUtxoStore store) throws Exception {
        String json = Files.readString(LeiosVoteFixture.parametersPath());
        var snapshot = ProtocolParamsMapper.fromNodeProtocolParamSnapshot(json, 30);
        params = ProtocolParamsMapper.fromSnapshot(snapshot);
        assertThat(snapshot.referenceScripts().maxBytesPerTx()).isEqualTo(204_800);
        assertThat(params.getKeyDeposit()).isEqualTo("2000000");
        assertThat(params.getProtocolMajorVer()).isEqualTo(12);
        var base = InMemoryLedgerView.builder().protocolParams(params).referenceScripts(snapshot.referenceScripts());
        for (var area : InMemoryLedgerView.Area.values()) {
            if (area != InMemoryLedgerView.Area.UTXO && area != InMemoryLedgerView.Area.PARAMS
                    && area != InMemoryLedgerView.Area.ACCOUNTS) base.unavailable(area);
        }
        var hex = HexFormat.of();
        var extra = MusashiUtxoReplay.readOnlyFixture();
        // Fixed collateral and references must survive. Never add them to the set allowed to be spent.
        for (var item : extra.get(0).entries()) {
            var key = item.getKey();
            var point = new Outpoint(hex.formatHex(key.get(0).byteString()), Math.toIntExact(key.get(1).asLong()));
            var entry = toEntry(point, item.getValue().bytes());
            fixed.put(point, entry);
            base.utxo(entry);
        }
        for (var item : extra.get(1).entries()) {
            var credential = CredentialKey.script(hex.formatHex(item.getKey().byteString()));
            accounts.add(AccountState.registered(credential, BigInteger.valueOf(item.getValue().asLong())));
        }
        accounts.forEach(base::account);
        store.forEachUtxoRecord(utxo -> {
            if (fixed.containsKey(utxo.outpoint())) return;
            live.add(utxo.outpoint());
            base.utxo(UtxoConversions.toEntry(utxo.outpoint(), utxo));
        });
        view = OverlayLedgerView.over(base.build());
    }

    static UtxoEntry toEntry(Outpoint point, byte[] bytes) throws Exception {
        var output = TransactionOutput.deserialize(CborSerializationUtil.deserialize(bytes));
        var raw = RawOutput.of(CborSpan.of(bytes));
        return new UtxoEntry(point, output, raw.inlineDatumBytes().orElse(null));
    }

    static List<byte[]> endorsed(EndorserStore db, LeiosPoint point, int count) {
        var all = new MsgLeiosBlockTxsRequest(point, LeiosTxBitmap.firstN(count),
                MsgLeiosBlockTxsRequest.BitmapEncoding.BYTE_STRING);
        var txs = db.transactions(all, 2_100_000).getTransactions();
        assertThat(txs).hasSize(count);
        return txs;
    }

    Map<Outpoint, UtxoEntry> fixedInputs() {
        return Map.copyOf(fixed);
    }

    Map<String, BigInteger> scriptDeposits() {
        var result = new HashMap<String, BigInteger>();
        accounts.forEach(account -> result.put(account.credential().hashHex(), account.deposit()));
        assertThat(result).hasSize(7);
        return result;
    }

    static ValidationEnv environment(RawHeader header) {
        return new ValidationEnv(header.slot(), LeiosVoteFixture.musashiEpoch(header.slot()), 12, 0,
                NetworkId.TESTNET, SLOTS, new byte[32]);
    }

    Block apply(RawHeader parent, byte[] bytes, byte[] companion, ProtocolParamUpdate limits, LeiosCommittee committee) {
        var header = RawBlock.of(bytes).rawHeader();
        var transition = new DijkstraBlockTransition(engine, LeiosVoteFixture::musashiEpoch);
        var checked = transition.check(parent, bytes, companion, view, environment(header), limits, committee);
        recordBlock(header, checked.transactions());
        assertThat(checked.after().layerCount()).isEqualTo(view.layerCount());
        view = checked.after();
        return checked.block();
    }

    void commit(RawHeader parent, byte[] bytes, byte[] companion, DirectRocksDBChainState chain,
                DefaultAccountStateStore state, DefaultUtxoStore utxos) {
        var header = RawBlock.of(bytes).rawHeader();
        var transition = new DijkstraBlockTransition(engine, LeiosVoteFixture::musashiEpoch);
        recordBlock(header, transition.checkAndCommit(chain, state, utxos, parent, bytes, companion, environment(header)));
    }

    private void recordBlock(RawHeader header, List<DijkstraChecks.Applied> transactions) {
        var issuer = Blake2bUtil.blake2bHash224(header.issuerVkey());
        blocks.merge(HexFormat.of().formatHex(issuer), 1, Integer::sum);
        for (var step : transactions) apply(step);
    }

    DijkstraChecks.Assessment assess(byte[] bytes, long slot, long basis) {
        int epoch = LeiosVoteFixture.musashiEpoch(slot);
        assertThat(epoch).isEqualTo(30);
        var env = new ValidationEnv(slot, epoch, 12, 0, NetworkId.TESTNET, SLOTS, new byte[32], basis);
        return switch (engine.validate(TxValidationRequest.dijkstraSync(bytes, view, env))) {
            case TxValidationOutcome.Valid valid -> valid.dijkstra();
            case TxValidationOutcome.Invalid invalid -> new DijkstraChecks.Rejected(invalid.failures());
        };
    }

    private void apply(DijkstraChecks.Applied applied) {
        var effects = applied.effects();
        for (var input : effects.consumed()) {
            assertThat(live.remove(input)).as("consume %s", input).isTrue();
            updateStake(view.utxo(input).require("spent output"), -1);
        }
        for (var output : effects.produced()) {
            assertThat(live.add(output.outpoint())).isTrue();
            updateStake(output, 1);
        }
        view = view.apply(effects);
        fees = fees.add(applied.fee());
        count++;
    }

    private void updateStake(UtxoEntry entry, int direction) {
        var output = entry.output();
        AddressProvider.getDelegationCredential(new Address(output.getAddress())).ifPresent(credential ->
                stake.merge(CredentialKey.of(credential), output.getValue().getCoin().multiply(BigInteger.valueOf(direction)),
                        BigInteger::add));
    }

    void checkExecutions(int transactions, int scripts) {
        assertThat(evaluator.transactions).isEqualTo(transactions);
        assertThat(evaluator.executions).isEqualTo(scripts);
    }

    void compare(DefaultUtxoStore store) throws Exception {
        checkExecutions(2_053, 33_091);
        var digest = MessageDigest.getInstance("SHA-256");
        blocks.forEach((id, n) -> digest.update((id + " " + n + "\n").getBytes(StandardCharsets.US_ASCII)));
        assertThat(HexFormat.of().formatHex(digest.digest()))
                .isEqualTo("585ce0cdb4ac470079339f9be388ce143c69b5bbab16df01d36a0e10a21d00a8");
        stake.values().removeIf(BigInteger.ZERO::equals);
        assertThat(stake).isEqualTo(Map.of(
                CredentialKey.key("a82c54a071d3b583ef5b14bc4601a50f0626aded2a96d96b9e2453e9"),
                BigInteger.valueOf(-12_874_894_161L)));
        for (var account : accounts) assertThat(view.account(account.credential()).require("account")).isEqualTo(account);
        assertThat(count).isEqualTo(32_521);
        assertThat(fees).isEqualTo(BigInteger.valueOf(34_942_263_446L));
        assertThat(live).hasSize(22_632);
        store.forEachUtxoRecord(utxo -> {
            if (fixed.containsKey(utxo.outpoint())) return;
            assertThat(live.remove(utxo.outpoint())).isTrue();
            assertThat(view.utxo(utxo.outpoint()).require("live output")).isEqualTo(UtxoConversions.toEntry(utxo.outpoint(), utxo));
        });
        assertThat(live).isEmpty();
    }

    record Cost(String scriptHash, long memory, long steps) {}

    List<Cost> lastCosts() {
        return evaluator.lastCosts;
    }

    // Deliberately unbalanced mint examples are phase-two vectors only. Never apply their effects.
    Cost mintCost(int language, byte[] bytes) {
        var tx = RawTx.of(bytes);
        var input = TxInRef.from(tx.body(Era.Dijkstra).inputs().getFirst());
        var entry = view.utxo(input.outpoint()).require("mint vector input");
        var witness = tx.witnessSet(Era.Dijkstra);
        var script = RawScript.accepted(witness.scripts().getFirst());
        assertThat(script.language()).isEqualTo(language);
        var redeemer = RawRedeemer.from(witness.redeemers().orElseThrow().getFirst());
        var task = new DijkstraScript(HexFormat.of().formatHex(tx.txId()), OptionalInt.empty(), redeemer, script);
        var result = evaluator.julc.evaluateDijkstra(bytes, List.of(task), List.of(entry), params, SLOTS);
        assertThat(result).as("mint V%s", language).isInstanceOf(ScriptPhaseResult.Passed.class);
        var outcome = ((ScriptPhaseResult.Passed) result).scripts().getFirst();
        return new Cost(script.hashHex(), outcome.mem(), outcome.steps());
    }

    static final class ExecutionCounter implements ScriptPhaseEvaluator {
        // W49a Shelley genesis has k=108, f=0.05 and 21,600 slots per epoch.
        private final JulcScriptPhaseEvaluator julc = new JulcScriptPhaseEvaluator(
                ForecastHorizon.of(() -> 6_480, new EpochSlotCalc(21_600, 21_600, 0)));
        private int transactions;
        private int executions;
        private final List<Cost> lastCosts = new ArrayList<>();

        int executions() { return executions; }

        @Override
        public long forecastHorizonSlot(long basisSlot) {
            return julc.forecastHorizonSlot(basisSlot);
        }

        @Override
        public ScriptPhaseResult evaluateDijkstra(byte[] bytes, List<DijkstraScript> scripts, List<UtxoEntry> inputs,
                                                   ProtocolParams params, SlotConfig slots) {
            lastCosts.clear();
            var result = julc.evaluateDijkstra(bytes, scripts, inputs, params, slots);
            if (result instanceof ScriptPhaseResult.Passed passed) {
                assertThat(scripts).allMatch(task -> task.script().language() == 3);
                assertThat(passed.scripts()).hasSize(scripts.size())
                        .allMatch(outcome -> outcome.success() && outcome.mem() > 0 && outcome.steps() > 0);
                for (int i = 0; i < scripts.size(); i++) {
                    var outcome = passed.scripts().get(i);
                    lastCosts.add(new Cost(scripts.get(i).script().hashHex(), outcome.mem(), outcome.steps()));
                }
                executions += passed.scripts().size();
                transactions++;
            }
            return result;
        }

        @Override
        public ScriptPhaseResult evaluate(byte[] bytes, Transaction tx, Map<Outpoint, UtxoEntry> inputs,
                                          ProtocolParams params, SlotConfig slots) {
            throw new AssertionError("Unexpected Conway evaluator");
        }
    }
}
