package org.yanoproject.runtime.chain;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.CertKind;
import com.bloxbean.cardano.client.transaction.raw.GovActionKind;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawCertificate;
import com.bloxbean.cardano.client.transaction.raw.RawHeader;
import com.bloxbean.cardano.client.transaction.raw.RawInput;
import com.bloxbean.cardano.client.transaction.raw.RawOutput;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockHeaderSerializer;
import com.bloxbean.cardano.yaci.core.model.governance.actions.ParameterChangeAction;
import com.bloxbean.cardano.yaci.core.model.serializers.governance.GovActionSerializer;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.yanoproject.api.genesis.GenesisUtxos;
import org.yanoproject.api.utxo.StakeCredentialExtractor;
import org.yanoproject.ledger.rules.conway.JavaLedgerValidationEngine;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.fixtures.blueprint.CborReader;
import org.yanoproject.ledger.rules.view.InMemoryLedgerView;
import org.yanoproject.ledger.rules.view.OverlayLedgerView;
import org.yanoproject.ledger.rules.view.model.AccountState;
import org.yanoproject.ledger.rules.view.model.CredentialKey;
import org.yanoproject.ledger.rules.view.model.DRepState;
import org.yanoproject.ledger.rules.view.model.DRepTarget;
import org.yanoproject.ledger.rules.view.model.PoolId;
import org.yanoproject.ledger.rules.view.model.PoolState;
import org.yanoproject.ledgerstate.EpochParamTracker;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot;
import org.yanoproject.ledgerstate.RewardReplay.Pool;
import org.yanoproject.ledgerstate.RewardReplay.Ratio;
import org.yanoproject.ledgerstate.RewardReplay;
import org.yanoproject.runtime.blockproducer.EpochNonceState;
import org.yanoproject.runtime.blockproducer.ProtocolParamsMapper;
import org.yanoproject.runtime.config.DefaultEpochParamProvider;
import org.yanoproject.runtime.config.NetworkGenesisConfig;
import org.yanoproject.runtime.genesis.DijkstraGenesis;
import org.yanoproject.runtime.genesis.ShelleyGenesisData;
import org.yanoproject.runtime.genesis.ShelleyGenesisParser;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.sync.validation.EndorserLimits;
import org.yanoproject.runtime.sync.validation.HeaderValidationLedgerViewProvider;
import org.yanoproject.runtime.sync.validation.HeaderValidationPipeline;
import org.yanoproject.runtime.sync.validation.ShelleyHeaderView;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;
import org.yanoproject.runtime.validation.shadowsync.SyncBlock;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.bloxbean.cardano.client.util.HexUtil.encodeHexString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.yanoproject.runtime.sync.validation.LeiosVoteFixture.musashiEpoch;

/** Opt-in W49a archive replay. Use CLI stake and committee captures only as comparison targets. */
@EnabledIfEnvironmentVariable(named = "YANO_MUSASHI_HISTORY", matches = ".+")
class MusashiHistoryTest implements HeaderValidationLedgerViewProvider {
    static final String ENDORSER = "SELECT body, txs, txWritten FROM ebs WHERE ebSlot=? AND ebHashBytes=?";
    private final Path root = Path.of(System.getenv("YANO_MUSASHI_HISTORY"));
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<TxInRef, byte[]> utxo = new HashMap<>();
    private record Registration(String key, String proof, Integer since, String vrf, BigInteger pledge, BigInteger cost,
                                Ratio margin, Set<String> owners, String reward, PoolRegistration registration) {}
    private record Snapshot(Map<String, Registration> pools, Map<String, Map<String, BigInteger>> members) {
        BigInteger stake(String pool) {
            return members.getOrDefault(pool, Map.of()).values().stream().reduce(BigInteger.ZERO, BigInteger::add);
        }
    }
    private ShelleyGenesisData genesis;
    private MusashiGovernance governance;
    private int dijkstraEpoch = Integer.MAX_VALUE;
    private BigInteger treasury = BigInteger.ZERO;
    private BigInteger donations = BigInteger.ZERO;
    private BigInteger reserves;
    private final Map<String, BigInteger> balances = new HashMap<>();
    private final Map<String, Registration> active = new HashMap<>();
    private final Map<String, Registration> pending = new HashMap<>();
    private final Map<String, BigInteger> accounts = new HashMap<>();
    private final Map<String, BigInteger> representatives = new HashMap<>();
    private final Map<String, String> delegations = new HashMap<>();
    private BigInteger keyDeposit;
    private final Map<String, Long> retirements = new HashMap<>();
    private Snapshot mark = new Snapshot(Map.of(), Map.of());
    private Snapshot voting = mark;
    private Snapshot go = mark;
    private MusashiForkTest.Node node;
    private RawHeader previous;
    private byte[] lastBlock;
    private EpochNonceState nonce;
    private HeaderValidationPipeline praos;
    private final Map<String, Long> counters = new HashMap<>();
    private BigInteger leaderTotal;
    private final Map<String, BigInteger> leaderStake = new HashMap<>();
    private LeiosCommittee committee;
    private ProtocolParamUpdate params;
    private EpochParamTracker tracker;
    private int epoch = -1;
    private long transactions;
    private long subTransactions;
    private int certificates;
    private long fees;
    private long priorFees;
    private Map<String, Integer> blocks = new HashMap<>();
    private Map<String, Integer> priorBlocks;

    @Test
    @Timeout(value = 60, unit = TimeUnit.MINUTES)
    void fromGenesisThroughReferencePoint(@TempDir Path temp) throws Exception {
        runHistory(temp, null);
    }

    void runHistory(Path temp, MusashiForkTest.Node node) throws Exception {
        this.node = node;
        RocksDB.loadLibrary();
        try (var db = RocksDB.open(temp.resolve("votes").toString())) {
            governance = new MusashiGovernance(root.resolve("conway-genesis.json"), db);
            replay();
            if (Boolean.getBoolean("yano.musashi")) {
                var cache = System.getenv("YANO_MUSASHI_RELAY_DB");
                Path path = cache == null ? temp.resolve("relay") : Path.of(cache);
                followRelay(path);
                String reference = System.getenv("YANO_MUSASHI_EPOCH60");
                if (node != null && reference != null) followToEpoch60(path, Path.of(reference));
            }
        }
    }

    private void replay() throws Exception {
        genesis = ShelleyGenesisParser.parse(root.resolve("shelley-genesis.json").toFile());
        assertEquals(164, genesis.networkMagic());
        assertEquals(21_600, genesis.epochLength());
        assertEquals(108, genesis.securityParam());
        assertEquals(45_000_000_000_000_000L, genesis.maxLovelaceSupply());
        nonce = new EpochNonceState(genesis.epochLength(), genesis.securityParam(), genesis.activeSlotsCoeff());
        nonce.setShelleyStartSlot(0);
        nonce.initFromGenesis(Files.readAllBytes(root.resolve("shelley-genesis.json")));
        assertEquals("a0aac062aed85247f04533125d9863e8a1d6c919626b4c8689cde7ca9363a79b",
                encodeHexString(nonce.getEpochNonce()));
        praos = HeaderValidationPipeline.forProfile(HeaderValidationPipeline.PROFILE_PRAOS_LEDGER,
                genesis.slotsPerKESPeriod(), genesis.maxKESEvolutions(), slot -> nonce.getEpochNonce(), this);
        keyDeposit = BigInteger.valueOf(genesis.keyDeposit());
        reserves = BigInteger.valueOf(genesis.maxLovelaceSupply()).subtract(
                genesis.initialFunds().values().stream().reduce(BigInteger.ZERO, BigInteger::add));
        var network = NetworkGenesisConfig.fromInMemory(genesis, null, null);
        tracker = new EpochParamTracker(DefaultEpochParamProvider.fromNetworkGenesisConfig(network, 0), true);
        params = DijkstraGenesis.load(Path.of(getClass().getResource("/dijkstra/musashi-w49a-genesis.json")
                .toURI()).toString());
        for (var pool : genesis.bootstrap().pools()) {
            active.put(pool.poolHash(), new Registration(null, null, null, pool.vrfKeyHash(), pool.pledge(), pool.cost(),
                    new Ratio(pool.marginNumerator(), pool.marginDenominator()),
                    pool.owners().stream().map(k -> "keyHash-" + k).collect(Collectors.toSet()),
                    rewardAccount(HexUtil.decodeHexString(pool.rewardAccount())), null));
        }
        for (var delegation : genesis.bootstrap().delegations()) {
            var key = "keyHash-" + delegation.stakeCredentialHash();
            accounts.put(key, keyDeposit);
            delegations.put(key, delegation.poolHash());
        }
        genesis.initialFunds().forEach((address, coin) -> {
            var entry = GenesisUtxos.shelley(address, coin, 164, 0, 0, "");
            put(new TxInRef(entry.txHash(), 0), CborSerializationUtil.serialize(
                    new Array().add(new ByteString(HexUtil.decodeHexString(address))).add(new UnsignedInteger(coin))));
        });
        var tip = mapper.readTree(root.resolve("tip.json").toFile());
        long height = tip.required("block").longValue();
        var history = root.resolve("history");
        try (var db = openArchive(history.resolve("leios.imm.db"));
             var eb = db.prepareStatement(ENDORSER)) {
            boolean complete = readImmutable(history, (bytes, hash, slot) -> {
                apply(bytes, hash, slot, eb);
                return previous.blockNumber() == height;
            });
            if (!complete) replayTail(history, tip);
        }
        compareReference(root, tip);
    }

    @FunctionalInterface
    interface BlockVisitor {
        boolean visit(byte[] bytes, byte[] hash, long slot) throws Exception;
    }

    static boolean readImmutable(Path history, BlockVisitor visitor) throws Exception {
        for (int i = 0; ; i++) {
            var base = history.resolve("immutable/%05d".formatted(i));
            if (!Files.exists(Path.of(base + ".chunk"))) {
                return false;
            }
            var bytes = Files.readAllBytes(Path.of(base + ".chunk"));
            var index = ByteBuffer.wrap(Files.readAllBytes(Path.of(base + ".secondary")));
            // W49 secondary entries are 56 bytes. Each offset names the start of one full block.
            while (index.hasRemaining()) {
                int start = Math.toIntExact(index.getLong());
                index.getLong(); // header offset, header length and CRC
                byte[] hash = new byte[32];
                index.get(hash);
                long slot = index.getLong();
                int end = index.hasRemaining() ? Math.toIntExact(index.getLong(index.position())) : bytes.length;
                try {
                    if (visitor.visit(Arrays.copyOfRange(bytes, start, end), hash, slot)) return true;
                } catch (Exception | AssertionError failure) {
                    throw new AssertionError("Archive slot " + slot, failure);
                }
            }
        }
    }

    private void compareReference(Path directory, JsonNode tip) throws Exception {
        long height = tip.required("block").longValue();
        assertEquals(tip.required("hash").asText(), encodeHexString(previous.hash()));
        assertEquals(tip.required("slot").longValue(), previous.slot());
        assertTrue(certificates > 0);
        assertEquals(height, previous.blockNumber());
        assertEquals(height + 1, praos.snapshot().acceptedHeaders());
        assertEquals(0, praos.snapshot().rejectedHeaders());
        assertEquals(epoch, tip.required("epoch").intValue());
        assertEquals(9, dijkstraEpoch);
        int count = utxo.size();
        var unverified = new HashSet<>(utxo.keySet());
        var stake = new HashMap<String, BigInteger>();
        var reader = new CborReader(Files.readAllBytes(directory.resolve("utxo.cbor")));
        long size = reader.readMap();
        for (int i = 0; reader.hasNext(size, i); i++) {
            var input = TxInRef.from(RawInput.of(CborSpan.of(reader.readRaw())));
            var expected = RawOutput.of(CborSpan.of(reader.readRaw()));
            assertTrue(unverified.remove(input), input::toString);
            var bytes = utxo.get(input);
            assertNotNull(bytes, input::toString);
            var output = RawOutput.of(CborSpan.of(bytes));
            // The CLI can serialize a map output in the compact legacy array form.
            var address = output.addressBytes().orElseThrow();
            assertArrayEquals(expected.addressBytes().orElseThrow(), address, input::toString);
            if (!Arrays.equals(expected.value().bytes(), output.value().bytes())) {
                // Multi-asset maps can also be reordered on export.
                assertEquals(expected.amount().orElseThrow().coin(), output.amount().orElseThrow().coin(), input::toString);
                assertEquals(assets(expected), assets(output), input::toString);
            }
            assertArrayEquals(expected.datumHash().orElse(null), output.datumHash().orElse(null), input::toString);
            assertArrayEquals(expected.inlineDatumBytes().orElse(null), output.inlineDatumBytes().orElse(null), input::toString);
            assertArrayEquals(expected.scriptRefBytes().orElse(null), output.scriptRefBytes().orElse(null), input::toString);
            var credential = StakeCredentialExtractor.extractNonPointer(new Address(address));
            if (credential != null) {
                String prefix = credential.credentialType() == 0 ? "keyHash-" : "scriptHash-";
                stake.merge(prefix + encodeHexString(credential.credentialHash()),
                        output.amount().orElseThrow().coin(), BigInteger::add);
            }
        }
        assertTrue(reader.atEnd());
        assertTrue(unverified.isEmpty());
        var ledger = mapper.readTree(directory.resolve("ledger.json").toFile());
        assertEquals(epoch, ledger.required("lastEpoch").intValue());
        assertEquals(ledger.required("blocksBefore"), mapper.valueToTree(priorBlocks));
        assertEquals(ledger.required("blocksCurrent"), mapper.valueToTree(blocks));
        var state = ledger.required("stateBefore");
        var pots = state.required("esChainAccountState");
        assertEquals(pots.required("reserves").bigIntegerValue(), reserves, "reserves");
        assertEquals(pots.required("treasury").bigIntegerValue(), treasury, "treasury");
        var ledgerState = state.required("esLState");
        var delegationState = ledgerState.required("delegationState");
        var poolState = delegationState.required("pstate");
        var registrations = poolState.required("stakePools");
        assertEquals(active.size(), registrations.size());
        active.forEach((id, pool) -> {
            var entry = registrations.required(id);
            assertEquals(genesis.poolDeposit(), entry.required("spsDeposit").longValue());
            assertEquals(pool.vrf(), entry.required("spsVrf").asText());
            assertEquals(pool.pledge(), entry.required("spsPledge").bigIntegerValue());
            assertEquals(pool.cost(), entry.required("spsCost").bigIntegerValue());
            var bls = entry.required("spsBlsKey");
            assertEquals(pool.key(), bls.path("bksKey").asText(null), id);
            if (pool.key() != null) assertEquals(pool.since().intValue(), bls.required("bksRegisteredIn").intValue(), id);
        });
        var future = poolState.required("futureStakePoolParams");
        assertEquals(pending.size(), future.size());
        pending.keySet().forEach(future::required);
        assertEquals(retirements.size(), poolState.required("retiring").size());
        retirements.forEach((id, e) -> assertEquals(e.longValue(), poolState.required("retiring").required(id).longValue()));
        var utxoState = ledgerState.required("utxoState");
        var registered = delegationState.required("dstate").required("accounts");
        accounts.keySet().forEach(key -> assertEquals(registered.required(key).required("balance").bigIntegerValue(),
                balances.getOrDefault(key, BigInteger.ZERO), key));
        var dreps = delegationState.required("vstate").required("dreps");
        governance.compare(utxoState.required("ppups"), delegationState.required("vstate"), epoch);
        assertEquals(0, utxoState.required("ppups").required("proposals").size(),
                "The Musashi deposit comparison needs a point with no outstanding proposal deposits");
        var deposits = BigInteger.valueOf(genesis.poolDeposit()).multiply(BigInteger.valueOf(active.size()))
                .add(checkDeposits(accounts, registered)).add(checkDeposits(representatives, dreps));
        assertEquals(utxoState.required("deposited").bigIntegerValue(), deposits);
        accounts.keySet().forEach(key -> {
            var account = registered.required(key);
            assertEquals(account.required("spool").asText(null), delegations.get(key), key);
            var drep = governance.voteDelegation(key);
            String target = drep == null ? null : switch (drep.drepType()) {
                case 0 -> "drep-keyHash-" + drep.drepHash();
                case 1 -> "drep-scriptHash-" + drep.drepHash();
                case 2 -> "drep-alwaysAbstain";
                case 3 -> "drep-alwaysNoConfidence";
                default -> throw new IllegalArgumentException(drep.toString());
            };
            assertEquals(account.required("drep").asText(null), target, key);
        });
        assertEquals(state.required("esSnapshots").required("feeSS").longValue(), priorFees);
        assertEquals(utxoState.required("fees").longValue(), Math.addExact(priorFees, fees));
        var credentials = utxoState.required("stake").required("credentials");
        assertEquals(credentials.size(), stake.size());
        stake.forEach((key, coin) -> assertEquals(credentials.required(key).bigIntegerValue(), coin, key));
        if (node != null) {
            // A batch is a single engine verdict even when it applies child bodies.
            assertEquals(height == 62914 ? 32 : 29, subTransactions);
            assertEquals(transactions - subTransactions, node.transactions);
            assertEquals(certificates, node.certificates);
            node.checkEpochEnd(tip.required("hash").asText(), deposits.longValueExact(), fees,
                    treasury.longValueExact(), reserves.longValueExact());
            if (height == 59003) {
                MusashiUtxoReplay.compare(node.utxo, height, count, "24e81f9a9b0580fedd35fa7b81478b65d0ae12d9ce115944565c8ef0fd260b3c");
                node.checkAccounts(registered.size(), "6e754b4f96c4bfcb3e210da279aff6bcbc9478039409a8ad77052c5cded60ab4");
            } else if (height == 59752) {
                MusashiUtxoReplay.compare(node.utxo, height, count, "3fcbb8c0f14acf3785e5034a3f1b9d99ee34f1a5a0fbf0eea904c30277af45e4");
                node.checkAccounts(registered.size(), "d11aeca4b9b98e6dc5a79b15f2425ac64d3793e93eb17784e765148214383afa");
            } else {
                assertEquals(62914, height);
                MusashiUtxoReplay.compare(node.utxo, height, count, "651552641178fac7abb2c1e05342f7b0a65f94767206d562558a31c03d67c942");
                node.checkAccounts(registered.size(), "06dc5c966a17eae1be5e67726d363cf3b1d64ab7009924788ef560c7e4921e10");
            }
        }
        System.out.printf("Musashi through %d: %d certs, %d transactions, %d UTxOs%n",
                height, certificates, transactions, count);
    }

    private static BigInteger checkDeposits(Map<String, BigInteger> deposits, JsonNode records) {
        assertEquals(records.size(), deposits.size());
        deposits.forEach((key, deposit) -> assertEquals(records.required(key).required("deposit").bigIntegerValue(),
                deposit, key));
        return deposits.values().stream().reduce(BigInteger.ZERO, BigInteger::add);
    }

    private static Map<String, BigInteger> assets(RawOutput output) {
        var amounts = new HashMap<String, BigInteger>();
        for (var policy : output.amount().orElseThrow().multiAssets()) {
            for (var asset : policy.assets()) {
                var id = encodeHexString(policy.policyId()) + "." + encodeHexString(asset.name());
                assertNull(amounts.put(id, asset.quantity()), id);
            }
        }
        return amounts;
    }

    private void replayTail(Path history, JsonNode tip) throws Exception {
        try (var db = openArchive(history.resolve("leios.vol.db"));
             var eb = db.prepareStatement(ENDORSER)) {
            for (var bytes : readTail(history, previous, tip.required("hash").asText())) {
                var header = RawBlock.of(bytes).rawHeader();
                apply(bytes, header.hash(), header.slot(), eb);
            }
        }
    }

    static List<byte[]> readTail(Path history, RawHeader parent, String tipHash) throws Exception {
        // Volatile files include forks and already immutable records. Follow the CLI hash backwards.
        var available = new HashMap<String, byte[]>();
        try (var files = Files.newDirectoryStream(history.resolve("volatile"), "blocks-*.dat")) {
            for (var file : files) {
                var data = Files.readAllBytes(file);
                for (int offset = 0; offset < data.length;) {
                    var item = CborSpan.at(data, offset);
                    byte[] bytes = item.bytes();
                    offset += item.length();
                    var header = RawBlock.of(bytes).rawHeader();
                    if (header.blockNumber() > parent.blockNumber()) {
                        available.put(encodeHexString(header.hash()), bytes);
                    }
                }
            }
        }
        var tail = new ArrayList<byte[]>();
        var hash = tipHash;
        while (!hash.equals(encodeHexString(parent.hash()))) {
            var bytes = available.remove(hash);
            assertNotNull(bytes, hash);
            tail.add(bytes);
            hash = encodeHexString(RawBlock.of(bytes).rawHeader().prevHash().orElseThrow());
        }
        return tail.reversed();
    }

    private static CredentialKey credentialKey(String key) {
        var parts = key.split("-");
        return switch (parts[0]) {
            case "scriptHash" -> CredentialKey.script(parts[1]);
            case "keyHash" -> CredentialKey.key(parts[1]);
            default -> throw new IllegalArgumentException(key);
        };
    }

    private PoolState poolState(String id, Registration pool) {
        var next = pending.get(id);
        return new PoolState(new PoolId(id), BigInteger.valueOf(genesis.poolDeposit()), pool.vrf(),
                retirements.get(id), pool.registration(), next == null ? null : next.registration());
    }

    private AccountState accountState(String key, BigInteger deposit) {
        var credential = credentialKey(key);
        var account = AccountState.registered(credential, deposit)
                .withRewardBalance(balances.getOrDefault(key, BigInteger.ZERO));
        if (delegations.containsKey(key)) account = account.withDelegatedPool(new PoolId(delegations.get(key)));
        var target = governance.voteDelegation(key);
        if (target != null) account = account.withDRepDelegation(switch (target.drepType()) {
            case 0 -> DRepTarget.credential(CredentialKey.key(target.drepHash()));
            case 1 -> DRepTarget.credential(CredentialKey.script(target.drepHash()));
            case 2 -> DRepTarget.ALWAYS_ABSTAIN;
            case 3 -> DRepTarget.ALWAYS_NO_CONFIDENCE;
            default -> throw new IllegalArgumentException(target.toString());
        });
        return account;
    }

    private OverlayLedgerView checkedBase() throws Exception {
        var file = root.resolve("reference/e" + epoch + "/protocol-parameters.json");
        var snapshot = ProtocolParamsMapper.fromNodeProtocolParamSnapshot(Files.readString(file), epoch);
        var base = InMemoryLedgerView.builder().protocolParams(ProtocolParamsMapper.fromSnapshot(snapshot))
                .referenceScripts(snapshot.referenceScripts()).treasury(treasury);
        for (var area : List.of(InMemoryLedgerView.Area.COMMITTEE, InMemoryLedgerView.Area.PROPOSALS,
                InMemoryLedgerView.Area.GOVERNANCE))
            base.unavailable(area);
        for (var entry : utxo.entrySet()) base.utxo(MusashiLedgerReplay.toEntry(entry.getKey().outpoint(), entry.getValue()));
        active.forEach((id, pool) -> base.pool(poolState(id, pool)));
        representatives.forEach((key, deposit) ->
                base.drep(new DRepState(credentialKey(key), deposit, governance.expiry(key))));
        accounts.forEach((key, deposit) -> base.account(accountState(key, deposit)));
        return OverlayLedgerView.over(base.build());
    }

    /** Continue the compared epoch 57 ledger with a fixed V16 suffix from the public relay. */
    private void followRelay(Path path) throws Exception {
        assertEquals(59003, previous.blockNumber(), "Live extension requires the frozen epoch 57 reference");
        assertEquals("da9163efb4abf90b01918f5916dcb4343136a52bbcf82938d8b594ed9a4c6152", encodeHexString(previous.hash()));
        long target = 59752;
        int prior = certificates;
        var evaluator = new MusashiLedgerReplay.ExecutionCounter();
        var transition = new DijkstraBlockTransition(new JavaLedgerValidationEngine(evaluator), LeiosVoteFixture::musashiEpoch);
        var view = checkedBase();
        var live = utxo.keySet().stream().map(TxInRef::outpoint).collect(Collectors.toSet());
        long start = transactions;
        long checkedTransactions = 0;
        long initialFees = fees;
        long checkedFees = initialFees;
        int announcements = 0;
        try (var db = new DirectRocksDBChainState(path.toString())) {
            var seed = RawBlock.of(lastBlock);
            assertTrue(seed.leiosCertificate().isEmpty());
            if (db.getTip() == null && db.getHeaderTip() == null) {
                db.forceStoreBlockHeader(previous.hash(), previous.blockNumber(), previous.slot(), seed.header().bytes());
                db.forceStoreBlock(previous.hash(), previous.blockNumber(), previous.slot(), lastBlock);
            }
            assertArrayEquals(lastBlock, db.getBlockByNumber(previous.blockNumber()), "Wrong Musashi relay checkpoint");
            MusashiSyncTest.follow(db, target, Duration.ofMinutes(15));
        }
        try (var db = new DirectRocksDBChainState(path.toString())) {
            for (long n = previous.blockNumber() + 1; n <= target; n++) {
                var bytes = db.getBlockByNumber(n);
                var raw = RawBlock.of(bytes);
                var header = raw.rawHeader();
                assertEquals(epoch, musashiEpoch(header.slot()));
                verifyBlock(raw, bytes);
                if (header.ebReferencesAnnouncement().isPresent()) announcements++;
                var companion = db.companion(header.hash());
                if (raw.leiosCertificate().isPresent() && committee == null) loadCommittee();
                var checked = transition.check(previous, bytes, companion, view,
                        MusashiLedgerReplay.environment(header), params, committee);
                if (node != null) {
                    int applied = node.commitDijkstra(previous, raw, bytes, companion);
                    assertEquals(checked.transactions().size(), applied);
                    node.transactions += applied;
                    if (companion != null) node.certificates++;
                }
                view = checked.after();
                checkedTransactions += checked.transactions().size();
                for (var step : checked.transactions()) {
                    checkedFees = Math.addExact(checkedFees, step.fee().longValueExact());
                    for (var input : step.effects().consumed()) assertTrue(live.remove(input), input::toString);
                    for (var output : step.effects().produced())
                        assertTrue(live.add(output.outpoint()), output::toString);
                }
                if (companion != null) {
                    var data = EndorserData.decode(bytes, companion);
                    for (var tx : data.transactions()) apply(RawTx.of(tx), raw.era(), previous.slot());
                    certificates++;
                }
                if (n % 50 == 0) System.out.printf("Checked through %d: %d transactions%n", n, checkedTransactions);
                advance(raw, bytes);
                assertEquals(transactions - start, checkedTransactions);
                assertEquals(fees, checkedFees);
                assertEquals(utxo.size(), live.size());
            }
        }
        assertEquals("454017670a294bf1f634ed14a8f8614750fd4312e617faa97e5c27671ba00d5a", encodeHexString(previous.hash()));
        assertEquals(492, announcements);
        assertEquals(249, certificates - prior);
        assertEquals(1_143_951, checkedTransactions);
        assertEquals(1_073_571_633_284L, checkedFees - initialFees);
        for (var entry : utxo.entrySet()) {
            assertTrue(live.remove(entry.getKey().outpoint()), entry.getKey()::toString);
            var expected = MusashiLedgerReplay.toEntry(entry.getKey().outpoint(), entry.getValue());
            assertEquals(expected, view.utxo(entry.getKey().outpoint()).require("relay output"), entry.getKey()::toString);
        }
        assertTrue(live.isEmpty());
        for (var entry : accounts.entrySet()) {
            var expected = accountState(entry.getKey(), entry.getValue());
            assertEquals(expected, view.account(expected.credential()).require("stake account"), entry.getKey());
        }
        for (var entry : active.entrySet()) {
            var expected = poolState(entry.getKey(), entry.getValue());
            assertEquals(expected, view.pool(expected.id()).require("pool registration"), entry.getKey());
        }
        System.out.printf("Checked relay transactions %d, scripts %d%n", checkedTransactions, evaluator.executions());
        var reference = root.resolve("relay");
        compareReference(reference, mapper.readTree(reference.resolve("tip.json").toFile()));
    }

    /** Replay the next three boundaries from the durable V16 range. No intermediate CLI snapshots. */
    private void followToEpoch60(Path path, Path reference) throws Exception {
        var tip = mapper.readTree(reference.resolve("tip.json").toFile());
        assertEquals(62914, tip.required("block").longValue());
        assertEquals("90f76eee8015a32711446f3453fa277d90da96c7d2ecd65c75c315c4f370a889", tip.required("hash").asText());
        try (var db = new DirectRocksDBChainState(path.toString())) {
            assertArrayEquals(lastBlock, db.getBlockByNumber(previous.blockNumber()));
            MusashiSyncTest.follow(db, 62914, Duration.ofHours(2));
        }
        try (var db = new DirectRocksDBChainState(path.toString())) {
            for (long n = previous.blockNumber() + 1; n <= 62914; n++) {
                var bytes = db.getBlockByNumber(n);
                var raw = RawBlock.of(bytes);
                verifyBlock(raw, bytes);
                var header = raw.rawHeader();
                var companion = db.companion(header.hash());
                node.tickDijkstra(header);
                int applied = node.commitDijkstra(previous, raw, bytes, companion);
                node.transactions += applied;
                if (companion != null) {
                    if (committee == null) committee = buildCommittee(committeeCandidates());
                    committee.verify(previous, raw, params, 1000, LeiosVoteFixture::musashiEpoch);
                    var data = EndorserData.decode(bytes, companion);
                    assertEquals(data.transactions().size(), applied);
                    for (var tx : data.transactions()) apply(RawTx.of(tx), raw.era(), previous.slot());
                    certificates++;
                    node.certificates++;
                } else {
                    assertEquals(raw.txCount(), applied);
                }
                advance(raw, bytes);
                if (n % 100 == 0) System.out.printf("Checked through %d, %d transactions%n", n, transactions);
            }
        }
        compareReference(reference, tip);
    }

    private void verifyBlock(RawBlock block, byte[] bytes) throws Exception {
        var header = block.rawHeader();
        assertEquals(previous == null ? 0 : previous.blockNumber() + 1, header.blockNumber());
        assertArrayEquals(previous == null ? null : previous.hash(), header.prevHash().orElse(null));
        long slot = header.slot();
        assertTrue(previous == null || previous.slot() < slot);
        if (header.blockNumber() == 9727) assertEquals(Era.Dijkstra, block.era());
        if (epoch != musashiEpoch(slot)) enterEpoch(header);
        assertEquals(epoch >= dijkstraEpoch ? Era.Dijkstra : Era.Conway, block.era());
        validateHeader(block, header);
        if (block.era() == Era.Conway) {
            var digest = SyncBlock.parse(bytes).body();
            assertTrue(digest.hashMatches() && digest.sizeMatches());
        } else {
            DijkstraBody.read(block).verifiedHeader();
        }
    }

    static Connection openArchive(Path file) throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + file.toUri() + "?mode=ro&immutable=1");
    }

    record Endorsement(byte[] references, List<byte[]> transactions) {}

    static Endorsement readEndorser(PreparedStatement eb, RawHeader parent, ProtocolParamUpdate params)
            throws SQLException {
        eb.setLong(1, parent.slot());
        eb.setBytes(2, parent.ebReferencesAnnouncement().orElseThrow().hash());
        try (var row = eb.executeQuery()) {
            assertTrue(row.next());
            var refs = row.getBytes(1);
            EndorserLimits.checkReferences(refs.length, params);
            var txs = EndorserData.readTransactions(parent, refs, ByteBuffer.wrap(row.getBytes(2)));
            var available = row.getBytes(3);
            assertEquals(txs.size(), available.length);
            for (byte flag : available) assertEquals(1, flag);
            EndorserLimits.checkTransactions(txs, params);
            return new Endorsement(refs, txs);
        }
    }

    private void apply(byte[] bytes, byte[] hash, long slot, PreparedStatement eb) throws Exception {
        var block = RawBlock.of(bytes);
        assertEquals(slot, block.rawHeader().slot());
        assertArrayEquals(hash, block.rawHeader().hash());
        verifyBlock(block, bytes);
        if (node != null) {
            if (block.era() == Era.Conway) {
                if (node.visit(bytes, hash, slot)) node.checkPoint(false);
            } else {
                node.transactions += node.applyDijkstra(bytes, eb);
            }
            assertArrayEquals(hash, node.chain.getTip().getBlockHash());
        }
        if (block.era() == Era.Dijkstra && block.leiosCertificate().isPresent()) {
            if (committee == null) loadCommittee();
            committee.verify(previous, block, params, 1000, LeiosVoteFixture::musashiEpoch);
            var data = readEndorser(eb, previous, params);
            for (var tx : data.transactions()) apply(RawTx.of(tx), block.era(), previous.slot());
            certificates++;
        }
        advance(block, bytes);
    }

    private void advance(RawBlock block, byte[] bytes) throws RocksDBException, CborDeserializationException {
        var header = block.rawHeader();
        var slot = header.slot();
        lastBlock = bytes;
        for (int i = 0; i < block.txCount(); i++) apply(block.tx(i), block.era(), slot);
        previous = header;
    }

    private void validateHeader(RawBlock block, RawHeader header) {
        var era = block.era() == Era.Dijkstra ? com.bloxbean.cardano.yaci.core.model.Era.Dijkstra
                : com.bloxbean.cardano.yaci.core.model.Era.Conway;
        nonce.advanceEpochIfNeeded(header.slot(), null, era);
        var bytes = block.header().bytes();
        var inner = new ByteString(bytes);
        inner.setTag(24);
        var result = praos.validateShelley(BlockHeaderSerializer.INSTANCE.deserializeDI(inner), bytes);
        assertTrue(result.accepted(), () -> "Praos at block " + header.blockNumber() + " " + result);
        assertEquals(7, result.acceptedStages().size());
        nonce.onBlockObserved(header.slot(), header.prevHash().orElse(null), header.vrfResult().orElseThrow().output(), era);
        var issuer = issuer(header.issuerVkey());
        counters.put(issuer, header.sequenceNumber());
        blocks.merge(issuer, 1, Integer::sum);
    }

    private static String issuer(byte[] key) {
        return encodeHexString(Blake2bUtil.blake2bHash224(key));
    }

    @Override
    public Optional<LeaderStakeView> leaderStakeFor(ShelleyHeaderView header) {
        var id = issuer(header.issuerVkey());
        var pool = voting.pools().get(id);
        if (pool == null) return Optional.empty();
        return Optional.of(new LeaderStakeView(id, pool.vrf(), leaderStake.getOrDefault(id, BigInteger.ZERO), leaderTotal,
                BigDecimal.valueOf(genesis.activeSlotsCoeff())));
    }

    @Override
    public Optional<ProtocolView> protocolViewFor(ShelleyHeaderView header) {
        // This W49a producer set advertises version 12 from genesis, including its Conway headers.
        // The separate enactment check still requires Conway until the fork takes effect.
        return Optional.of(new ProtocolView(epoch, 12, 0, genesis.maxBlockHeaderSize()));
    }

    @Override
    public Optional<OpCertStateView> opCertStateFor(ShelleyHeaderView header) {
        var id = issuer(header.issuerVkey());
        return Optional.of(new OpCertStateView(id, counters.getOrDefault(id, 0L)));
    }

    private void enterEpoch(RawHeader header) throws RocksDBException {
        epoch = musashiEpoch(header.slot());
        if (epoch >= 2) rewards();
        treasury = treasury.add(donations);
        donations = BigInteger.ZERO;
        // W49 EPOCH reaps retiring pools before SNAP and promotes replacements afterwards.
        retirements.entrySet().removeIf(entry -> {
            if (entry.getValue() != epoch) return false;
            var pool = active.remove(entry.getKey());
            credit(pool.reward(), BigInteger.valueOf(genesis.poolDeposit()));
            delegations.values().removeIf(entry.getKey()::equals);
            pending.remove(entry.getKey());
            return true;
        });
        go = voting;
        voting = mark;
        var refund = governance.enact(epoch);
        if (refund != null && refund.govAction().kind() == GovActionKind.HARD_FORK_INITIATION) {
            var version = refund.govAction().protocolVersion();
            assertEquals(12, version.major());
            assertEquals(BigInteger.ZERO, version.minor());
            dijkstraEpoch = epoch;
        }
        tracker.finalizeEpoch(epoch);
        if (epoch == dijkstraEpoch) {
            tracker.applyEnactedParamChange(epoch, params);
            tracker.applyEnactedParamChange(epoch, ProtocolParamUpdate.builder().protocolMajorVer(12).protocolMinorVer(0).build());
        }
        if (refund != null && refund.govAction().kind() == GovActionKind.PARAMETER_CHANGE) {
            var action = (ParameterChangeAction) GovActionSerializer.INSTANCE.read(refund.govAction());
            tracker.applyEnactedParamChange(epoch, action.getProtocolParamUpdate());
        }
        // Dijkstra EPOCH includes the refund in this mark. Conway SNAP precedes the refund.
        if (epoch >= dijkstraEpoch && refund != null) credit(rewardAccount(refund.rewardAccount()), refund.deposit());
        var amounts = stakeBalances();
        mark = snapshot(amounts);
        if (epoch == 0) {
            voting = mark;
            go = mark;
        }
        if (epoch < dijkstraEpoch && refund != null) credit(rewardAccount(refund.rewardAccount()), refund.deposit());
        if (epoch >= dijkstraEpoch) params = tracker.getResolvedParams(epoch);
        var poolStake = new HashMap<String, BigInteger>();
        var poolRewards = new HashMap<String, String>();
        mark.pools().keySet().forEach(pool -> poolStake.put(pool, mark.stake(pool)));
        // The pulser uses MARK stake with the reward accounts after POOLUPDATE.
        active.putAll(pending);
        pending.clear();
        active.forEach((pool, registration) -> poolRewards.put(pool, registration.reward()));
        governance.ratify(epoch, epoch >= dijkstraEpoch ? 12 : 11, amounts, poolStake, poolRewards,
                delegations, treasury);
        leaderStake.clear();
        voting.pools().keySet().forEach(id -> {
            var amount = voting.stake(id);
            if (amount.signum() > 0) leaderStake.put(id, amount);
        });
        leaderTotal = leaderStake.values().stream().reduce(BigInteger.ZERO, BigInteger::add);
        committee = null;
        priorFees = fees;
        fees = 0;
        priorBlocks = blocks;
        blocks = new HashMap<>();
        System.out.printf("Musashi epoch %d, height %d, %d transactions, %d UTxOs%n",
                epoch, header.blockNumber(), transactions, utxo.size());
    }

    private void apply(RawTx tx, Era era, long slot) throws RocksDBException, CborDeserializationException {
        transactions++;
        var body = tx.body(era);
        String id = encodeHexString(tx.txId());
        boolean valid = tx.isValid();
        if (valid) {
            if (era == Era.Dijkstra) {
                for (var child : body.subTransactions()) {
                    subTransactions++;
                    apply(child, era, slot);
                }
            }
            for (var debit : body.withdrawals())
                balances.merge(rewardAccount(debit.rewardAccount()), debit.coin().negate(), BigInteger::add);
            for (var cert : body.certificates()) apply(cert, era);
            if (era == Era.Dijkstra) {
                for (var deposit : body.directDeposits())
                    balances.merge(rewardAccount(deposit.rewardAccount()), deposit.coin(), BigInteger::add);
            }
            governance.apply(id, body, era, slot, epoch);
            donations = donations.add(body.donation().orElse(BigInteger.ZERO));
        }
        long collateral = 0;
        for (var input : valid ? body.inputs() : body.collateral().orElse(List.of())) {
            var ref = TxInRef.from(input);
            var spent = utxo.remove(ref);
            if (spent == null) fail("Missing " + ref + " for " + id);
            if (!valid) collateral = Math.addExact(collateral,
                    RawOutput.of(CborSpan.of(spent)).amount().orElseThrow().coin().longValueExact());
        }
        var outputs = body.outputs();
        if (valid) {
            fees = Math.addExact(fees, body.fee().orElse(BigInteger.ZERO).longValueExact());
            for (int i = 0; i < outputs.size(); i++) put(new TxInRef(id, i), outputs.get(i).span().bytes());
        } else {
            long returned = body.collateralReturn().map(o -> o.amount().orElseThrow().coin().longValueExact()).orElse(0L);
            fees = Math.addExact(fees, Math.subtractExact(collateral, returned));
            body.collateralReturn().ifPresent(out -> put(new TxInRef(id, outputs.size()), out.span().bytes()));
        }
    }

    private void put(TxInRef ref, byte[] bytes) {
        if (utxo.putIfAbsent(ref, bytes) != null) fail("Duplicate " + ref);
    }

    private void apply(RawCertificate cert, Era era) throws CborDeserializationException {
        governance.certificate(cert, epoch);
        switch (cert.kind()) {
            case STAKE_REGISTRATION -> register(accounts, cert, keyDeposit);
            case REG_CERT, VOTE_REG_DELEG_CERT -> register(accounts, cert, cert.coin());
            case STAKE_REG_DELEG_CERT, STAKE_VOTE_REG_DELEG_CERT -> {
                register(accounts, cert, cert.coin());
                delegations.put(credential(cert), encodeHexString(cert.poolKeyHash()));
            }
            case STAKE_DELEGATION, STAKE_VOTE_DELEG_CERT ->
                    delegations.put(credential(cert), encodeHexString(cert.poolKeyHash()));
            case STAKE_DEREGISTRATION, UNREG_CERT -> {
                var deposit = accounts.remove(credential(cert));
                assertNotNull(deposit);
                if (cert.kind() == CertKind.UNREG_CERT) assertEquals(deposit, cert.coin());
                delegations.remove(credential(cert));
                assertEquals(BigInteger.ZERO, balances.getOrDefault(credential(cert), BigInteger.ZERO));
                balances.remove(credential(cert));
            }
            case REG_DREP_CERT -> register(representatives, cert, cert.coin());
            case UNREG_DREP_CERT -> assertEquals(representatives.remove(credential(cert)), cert.coin());
            default -> { }
        }
        if (cert.kind() == CertKind.POOL_RETIREMENT) {
            retirements.put(encodeHexString(cert.poolKeyHash()), cert.epoch());
        } else if (cert.kind() == CertKind.POOL_REGISTRATION) {
            var pool = encodeHexString(cert.poolKeyHash());
            retirements.remove(pool);
            var bls = era == Era.Dijkstra ? cert.blsKey().orElse(null) : null;
            String key = bls == null ? null : encodeHexString(bls.publicKey());
            String proof = bls == null ? null : encodeHexString(bls.proofOfPossession());
            var current = active.get(pool);
            Integer since = null;
            if (key != null) {
                // POOLUPDATE preserves the original age or dates a rotation to its first mark.
                if (current == null) since = epoch;
                else since = key.equals(current.key()) ? current.since() : epoch + 2;
            }
            var registration = new Registration(key, proof, since,
                    encodeHexString(cert.vrfKeyHash()), cert.pledge(), cert.cost(),
                    new Ratio(cert.margin().getNumerator(), cert.margin().getDenominator()),
                    cert.poolOwners().stream().map(k -> "keyHash-" + encodeHexString(k)).collect(Collectors.toSet()),
                    rewardAccount(cert.rewardAccount()), (PoolRegistration) Certificate.from(cert));
            if (active.putIfAbsent(pool, registration) != null) pending.put(pool, registration);
        }
    }

    static String credential(RawCertificate cert) {
        var credential = cert.credential();
        return (credential.isScript() ? "scriptHash-" : "keyHash-") + encodeHexString(credential.hash());
    }

    private static void register(Map<String, BigInteger> deposits, RawCertificate cert, BigInteger amount) {
        var key = credential(cert);
        assertNull(deposits.putIfAbsent(key, amount), key);
    }

    static String rewardAccount(byte[] address) {
        return ((address[0] & 0x10) == 0 ? "keyHash-" : "scriptHash-") + encodeHexString(address).substring(2);
    }

    private static Ratio ratio(BigDecimal n) {
        return new Ratio(n.unscaledValue(), BigInteger.TEN.pow(n.scale()));
    }

    private void credit(String key, BigInteger coin) {
        if (accounts.containsKey(key)) balances.merge(key, coin, BigInteger::add);
        else treasury = treasury.add(coin);
    }

    private Map<String, BigInteger> stakeBalances() {
        var amounts = new HashMap<>(balances);
        for (var bytes : utxo.values()) {
            var output = RawOutput.of(CborSpan.of(bytes));
            var credential = StakeCredentialExtractor.extractNonPointer(new Address(output.addressBytes().orElseThrow()));
            if (credential == null) continue;
            var prefix = credential.credentialType() == 0 ? "keyHash-" : "scriptHash-";
            amounts.merge(prefix + encodeHexString(credential.credentialHash()),
                    output.amount().orElseThrow().coin(), BigInteger::add);
        }
        return amounts;
    }

    private Snapshot snapshot(Map<String, BigInteger> amounts) {
        var members = new HashMap<String, Map<String, BigInteger>>();
        delegations.forEach((key, pool) -> {
            if (active.containsKey(pool)) members.computeIfAbsent(pool, ignored -> new HashMap<>())
                    .put(key, amounts.getOrDefault(key, BigInteger.ZERO));
        });
        return new Snapshot(Map.copyOf(active), members);
    }

    private void rewards() {
        var pools = new ArrayList<Pool>();
        priorBlocks.forEach((id, count) -> {
            var p = go.pools().get(id);
            if (p != null) pools.add(new Pool(id, count, p.owners(), p.pledge(), p.cost(), p.margin(), p.reward(),
                    go.members().getOrDefault(id, Map.of())));
        });
        var stake = go.members().keySet().stream().map(go::stake).reduce(BigInteger.ZERO, BigInteger::add);
        int count = priorBlocks.values().stream().mapToInt(Integer::intValue).sum();
        var floor = params.getMinPoolMargin();
        boolean dijkstra = epoch > dijkstraEpoch;
        var update = new RewardReplay(treasury, reserves, BigInteger.valueOf(priorFees), count, stake,
                pools, dijkstra ? 12 : 11, genesis.nOpt(), ratio(genesis.a0()), ratio(genesis.rho()),
                ratio(genesis.tau()), dijkstra ? BigInteger.valueOf(genesis.minPoolCost()) : BigInteger.ZERO, null,
                new Ratio(floor.getNumerator(), floor.getDenominator()));
        var network = RewardReplay.network(Math.toIntExact(genesis.networkMagic()),
                Math.toIntExact(genesis.epochLength()), genesis.activeSlotsCoeff());
        var result = update.calculate(epoch - 1, Set.of(), accounts.keySet(), network);
        treasury = result.treasury();
        reserves = result.reserves();
        result.credits().forEach(this::credit);
        // Early checkpoints from independent W49a immutable-prefix replays, before the first certificate.
        if (epoch == 2) {
            assertEquals(BigInteger.valueOf(14_990_999_102_468_368L), reserves);
            assertEquals(BigInteger.valueOf(9_000_500_149_784L), treasury);
        }
        if (epoch == 11) {
            assertEquals(BigInteger.valueOf(14_911_392_368_130_623L), reserves);
            assertEquals(BigInteger.valueOf(88_365_003_838_267L), treasury);
        }
    }

    private void loadCommittee() throws IOException {
        var dir = root.resolve("reference/e" + epoch);
        assertEquals(epoch, mapper.readTree(dir.resolve("tip.json").toFile()).required("epoch").intValue());
        var source = dir.resolve("protocol-parameters.json");
        assertThat(params).usingRecursiveComparison().ignoringExpectedNullFields()
                .isEqualTo(LeiosVoteFixture.enactedParameters(source));
        var enacted = mapper.readTree(source.toFile());
        assertEquals(12, enacted.required("protocolVersion").required("major").intValue());
        assertEquals(mapper.readTree(params.getCostModels().get(3)),
                enacted.required("costModels").required("PlutusV4"));
        var pools = mapper.readTree(dir.resolve("stake-snapshot.json").toFile()).required("pools");
        var seats = mapper.readTree(dir.resolve("leios-committee.json").toFile()).required("currentLeiosCommittee");
        var stake = new HashMap<String, BigInteger>();
        pools.fields().forEachRemaining(entry -> {
            var amount = entry.getValue().required("stakeSet").bigIntegerValue();
            if (amount.signum() > 0) stake.put(entry.getKey(), amount);
        });
        assertEquals(stake, leaderStake, "SET stake " + epoch);
        var candidates = committeeCandidates();
        var selected = LeiosVoteFixture.selected(candidates, params.getLeiosCommitteeSize());
        assertEquals(seats.size(), selected.size());
        for (int i = 0; i < selected.size(); i++) {
            var candidate = selected.get(i);
            var seat = seats.get(i);
            assertEquals(seat.required("seatVKey").asText(null), candidate.registration().blsPublicKey(), candidate.poolId());
            var weight = seat.required("seatWeight");
            assertEquals(leaderTotal.multiply(weight.required("numerator").bigIntegerValue()),
                    candidate.stake().multiply(weight.required("denominator").bigIntegerValue()));
        }
        committee = buildCommittee(candidates);
    }

    private List<LeiosStakeSnapshot.Candidate> committeeCandidates() {
        return voting.pools().entrySet().stream().map(entry -> {
            var pool = entry.getValue();
            var amount = leaderStake.getOrDefault(entry.getKey(), BigInteger.ZERO);
            return new LeiosVoteFixture.Pool(entry.getKey(), amount, pool.key(), pool.since(), pool.proof()).candidate();
        }).toList();
    }

    private LeiosCommittee buildCommittee(List<LeiosStakeSnapshot.Candidate> candidates) {
        int maxAge = Math.toIntExact(Math.ceilDiv(genesis.maxKESEvolutions() * genesis.slotsPerKESPeriod(),
                genesis.epochLength())) + 2;
        return new LeiosCommittee(new LeiosStakeSnapshot(epoch, maxAge, params.getLeiosCommitteeSize(), candidates));
    }
}
