package org.yanoproject.runtime.chain;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.CertKind;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawCertificate;
import com.bloxbean.cardano.client.transaction.raw.RawHeader;
import com.bloxbean.cardano.client.transaction.raw.RawInput;
import com.bloxbean.cardano.client.transaction.raw.RawOutput;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.yanoproject.api.genesis.GenesisUtxos;
import org.yanoproject.api.utxo.StakeCredentialExtractor;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.fixtures.blueprint.CborReader;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot;
import org.yanoproject.runtime.genesis.DijkstraGenesis;
import org.yanoproject.runtime.genesis.ShelleyGenesisParser;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.sync.validation.EndorserLimits;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;
import org.yanoproject.runtime.validation.shadowsync.SyncBlock;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.bloxbean.cardano.client.util.HexUtil.encodeHexString;
import static org.junit.jupiter.api.Assertions.*;
import static org.yanoproject.runtime.sync.validation.LeiosVoteFixture.musashiEpoch;

/** Opt-in W49a archive replay. Stake distribution and enacted parameters come from cardano-cli. */
@EnabledIfEnvironmentVariable(named = "YANO_MUSASHI_HISTORY", matches = ".+")
class MusashiHistoryTest {
    private static final String ENDORSER = "SELECT body, txs, txWritten FROM ebs WHERE ebSlot=? AND ebHashBytes=?";
    private final Path root = Path.of(System.getenv("YANO_MUSASHI_HISTORY"));
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<TxInRef, byte[]> utxo = new HashMap<>();
    private record Registration(String key, String proof, Integer since, String vrf, BigInteger pledge, BigInteger cost) {}
    private final Map<String, Registration> active = new HashMap<>();
    private final Map<String, Registration> pending = new HashMap<>();
    private final Map<String, BigInteger> accounts = new HashMap<>();
    private final Map<String, BigInteger> representatives = new HashMap<>();
    private final Map<String, String> delegations = new HashMap<>();
    private BigInteger keyDeposit;
    private final Map<String, Long> retirements = new HashMap<>();
    private Map<String, Registration> mark = Map.of();
    private Map<String, Registration> voting;
    private RawHeader previous;
    private LeiosCommittee committee;
    private ProtocolParamUpdate params;
    private int epoch = -1;
    private long transactions;
    private int certificates;
    private long fees;
    private long priorFees;
    private Map<String, Integer> blocks = new HashMap<>();
    private Map<String, Integer> priorBlocks;

    @Test
    void fromGenesisThroughReferencePoint() throws Exception {
        var genesis = ShelleyGenesisParser.parse(root.resolve("shelley-genesis.json").toFile());
        assertEquals(164, genesis.networkMagic());
        keyDeposit = BigInteger.valueOf(genesis.keyDeposit());
        for (var pool : genesis.bootstrap().pools()) {
            active.put(pool.poolHash(), new Registration(null, null, null, pool.vrfKeyHash(), pool.pledge(), pool.cost()));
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
        String url = "jdbc:sqlite:" + history.resolve("leios.imm.db").toUri() + "?mode=ro&immutable=1";
        try (var db = DriverManager.getConnection(url);
             var eb = db.prepareStatement(ENDORSER)) {
            for (int i = 0; previous == null || previous.blockNumber() < height; i++) {
                var base = history.resolve("immutable/%05d".formatted(i));
                if (!Files.exists(Path.of(base + ".chunk"))) {
                    replayTail(history, tip);
                    break;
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
                        apply(Arrays.copyOfRange(bytes, start, end), hash, slot, eb);
                    } catch (Exception | AssertionError failure) {
                        throw new AssertionError("Musashi slot " + slot, failure);
                    }
                    if (previous.blockNumber() == height) break;
                }
            }
        }
        assertEquals(tip.required("hash").asText(), encodeHexString(previous.hash()));
        assertEquals(tip.required("slot").longValue(), previous.slot());
        assertTrue(certificates > 0);
        assertEquals(height, previous.blockNumber());
        assertEquals(epoch, tip.required("epoch").intValue());
        int count = utxo.size();
        var stake = new HashMap<String, BigInteger>();
        var reader = new CborReader(Files.readAllBytes(root.resolve("utxo.cbor")));
        long size = reader.readMap();
        for (int i = 0; reader.hasNext(size, i); i++) {
            var input = TxInRef.from(RawInput.of(CborSpan.of(reader.readRaw())));
            var expected = RawOutput.of(CborSpan.of(reader.readRaw()));
            var bytes = utxo.remove(input);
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
        assertEquals(0, utxo.size());
        var ledger = mapper.readTree(root.resolve("ledger.json").toFile());
        assertEquals(epoch, ledger.required("lastEpoch").intValue());
        assertEquals(ledger.required("blocksBefore"), mapper.valueToTree(priorBlocks));
        assertEquals(ledger.required("blocksCurrent"), mapper.valueToTree(blocks));
        var state = ledger.required("stateBefore");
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
        var dreps = delegationState.required("vstate").required("dreps");
        assertEquals(0, utxoState.required("ppups").required("proposals").size(),
                "The Musashi deposit comparison needs a point with no outstanding proposal deposits");
        var deposits = BigInteger.valueOf(genesis.poolDeposit()).multiply(BigInteger.valueOf(active.size()))
                .add(checkDeposits(accounts, registered)).add(checkDeposits(representatives, dreps));
        assertEquals(utxoState.required("deposited").bigIntegerValue(), deposits);
        accounts.keySet().forEach(key ->
                assertEquals(registered.required(key).required("spool").asText(null), delegations.get(key), key));
        assertEquals(state.required("esSnapshots").required("feeSS").longValue(), priorFees);
        assertEquals(utxoState.required("fees").longValue(), Math.addExact(priorFees, fees));
        var credentials = utxoState.required("stake").required("credentials");
        assertEquals(credentials.size(), stake.size());
        stake.forEach((key, coin) -> assertEquals(credentials.required(key).bigIntegerValue(), coin, key));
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
                    if (header.blockNumber() > previous.blockNumber()) {
                        available.put(encodeHexString(header.hash()), bytes);
                    }
                }
            }
        }
        var tail = new ArrayList<byte[]>();
        var hash = tip.required("hash").asText();
        while (!hash.equals(encodeHexString(previous.hash()))) {
            var bytes = available.remove(hash);
            assertNotNull(bytes, hash);
            tail.add(bytes);
            hash = encodeHexString(RawBlock.of(bytes).rawHeader().prevHash().orElseThrow());
        }
        String url = "jdbc:sqlite:" + history.resolve("leios.vol.db").toUri() + "?mode=ro&immutable=1";
        try (var db = DriverManager.getConnection(url);
             var eb = db.prepareStatement(ENDORSER)) {
            for (var bytes : tail.reversed()) {
                var header = RawBlock.of(bytes).rawHeader();
                apply(bytes, header.hash(), header.slot(), eb);
            }
        }
    }

    private void apply(byte[] bytes, byte[] hash, long slot, PreparedStatement eb) throws Exception {
        var block = RawBlock.of(bytes);
        var header = block.rawHeader();
        assertEquals(previous == null ? 0 : previous.blockNumber() + 1, header.blockNumber());
        assertArrayEquals(previous == null ? null : previous.hash(), header.prevHash().orElse(null));
        assertEquals(slot, header.slot());
        assertTrue(previous == null || previous.slot() < slot);
        assertArrayEquals(hash, header.hash());
        assertEquals(header.blockNumber() < 9727 ? Era.Conway : Era.Dijkstra, block.era());
        if (epoch != musashiEpoch(slot)) {
            epoch = musashiEpoch(slot);
            // W49 EPOCH reaps retiring pools before SNAP and promotes replacements afterwards.
            retirements.entrySet().removeIf(entry -> {
                if (entry.getValue() != epoch) return false;
                active.remove(entry.getKey());
                delegations.values().removeIf(entry.getKey()::equals);
                pending.remove(entry.getKey());
                return true;
            });
            voting = mark;
            mark = Map.copyOf(active);
            active.putAll(pending);
            pending.clear();
            committee = null;
            priorFees = fees;
            fees = 0;
            priorBlocks = blocks;
            blocks = new HashMap<>();
            System.out.printf("Musashi epoch %d, height %d, %d transactions, %d UTxOs%n",
                    epoch, header.blockNumber(), transactions, utxo.size());
        }
        blocks.merge(encodeHexString(Blake2bUtil.blake2bHash224(header.issuerVkey())), 1, Integer::sum);
        if (block.era() == Era.Conway) {
            var digest = SyncBlock.parse(bytes).body();
            assertTrue(digest.hashMatches() && digest.sizeMatches());
        } else {
            DijkstraBody.read(block).verifiedHeader();
            if (block.leiosCertificate().isPresent()) {
                if (committee == null) loadCommittee();
                committee.verify(previous, block, params, 1000, LeiosVoteFixture::musashiEpoch);
                eb.setLong(1, previous.slot());
                eb.setBytes(2, previous.ebReferencesAnnouncement().orElseThrow().hash());
                try (var row = eb.executeQuery()) {
                    assertTrue(row.next());
                    var refs = row.getBytes(1);
                    EndorserLimits.checkReferences(refs.length, params);
                    var txs = EndorserData.readTransactions(previous, refs, ByteBuffer.wrap(row.getBytes(2)));
                    var available = row.getBytes(3);
                    assertEquals(txs.size(), available.length);
                    for (byte flag : available) assertEquals(1, flag);
                    EndorserLimits.checkTransactions(txs, params);
                    for (var tx : txs) apply(RawTx.of(tx), block.era());
                    certificates++;
                }
            }
        }
        for (int i = 0; i < block.txCount(); i++) apply(block.tx(i), block.era());
        previous = header;
    }

    private void apply(RawTx tx, Era era) {
        transactions++;
        var body = tx.body(era);
        String id = encodeHexString(tx.txId());
        boolean valid = tx.isValid();
        if (valid) {
            if (era == Era.Dijkstra) {
                for (var child : body.subTransactions()) apply(child, era);
            }
            for (var cert : body.certificates()) apply(cert, era);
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

    private void apply(RawCertificate cert, Era era) {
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
                    encodeHexString(cert.vrfKeyHash()), cert.pledge(), cert.cost());
            if (active.putIfAbsent(pool, registration) != null) pending.put(pool, registration);
        }
    }

    private static String credential(RawCertificate cert) {
        var credential = cert.credential();
        return (credential.isScript() ? "scriptHash-" : "keyHash-") + encodeHexString(credential.hash());
    }

    private static void register(Map<String, BigInteger> deposits, RawCertificate cert, BigInteger amount) {
        var key = credential(cert);
        assertNull(deposits.putIfAbsent(key, amount), key);
    }

    private void loadCommittee() throws IOException {
        var dir = root.resolve("reference/e" + epoch);
        assertEquals(epoch, mapper.readTree(dir.resolve("tip.json").toFile()).required("epoch").intValue());
        params = DijkstraGenesis.load(dir.resolve("protocol-parameters.json").toString());
        var pools = mapper.readTree(dir.resolve("stake-snapshot.json").toFile()).required("pools");
        var seats = mapper.readTree(dir.resolve("leios-committee.json").toFile()).required("currentLeiosCommittee");
        var stake = new HashMap<String, BigInteger>();
        pools.fields().forEachRemaining(entry -> {
            var amount = entry.getValue().required("stakeSet").bigIntegerValue();
            if (amount.signum() > 0) stake.put(entry.getKey(), amount);
        });
        var total = stake.values().stream().reduce(BigInteger.ZERO, BigInteger::add);
        assertTrue(voting.keySet().containsAll(stake.keySet()));
        var candidates = voting.entrySet().stream().map(entry -> {
            var pool = entry.getValue();
            var amount = stake.getOrDefault(entry.getKey(), BigInteger.ZERO);
            return new LeiosVoteFixture.Pool(entry.getKey(), amount, pool.key(), pool.since(), pool.proof()).candidate();
        }).toList();
        var selected = LeiosVoteFixture.selected(candidates, params.getLeiosCommitteeSize());
        assertEquals(seats.size(), selected.size());
        for (int i = 0; i < selected.size(); i++) {
            var candidate = selected.get(i);
            var seat = seats.get(i);
            assertEquals(seat.required("seatVKey").asText(null), candidate.registration().blsPublicKey(), candidate.poolId());
            var weight = seat.required("seatWeight");
            assertEquals(total.multiply(weight.required("numerator").bigIntegerValue()),
                    candidate.stake().multiply(weight.required("denominator").bigIntegerValue()));
        }
        committee = new LeiosCommittee(new LeiosStakeSnapshot(epoch, 374, params.getLeiosCommitteeSize(), candidates));
    }
}
