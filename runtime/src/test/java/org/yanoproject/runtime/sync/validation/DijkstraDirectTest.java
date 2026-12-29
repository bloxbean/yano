package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.client.transaction.raw.RawLeiosCertificate;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.rules.conway.utxo.BlockRefScriptSize;
import org.yanoproject.ledger.rules.dijkstra.ExecutionUnitTotal;
import org.yanoproject.ledger.rules.fixtures.blueprint.CborReader;
import org.yanoproject.ledger.rules.fixtures.blueprint.NewEpochStateDecoder;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot.Candidate;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture.Pool;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** W49 Imp uses unsigned TestBlockHeader values, so compare the individual BBODY and EB checks. */
class DijkstraDirectTest {
    private static final HexFormat HEX = HexFormat.of();

    record Corpus(String revision, int seed, String patch, List<Signal> signals, List<Genesis> genesis) {}
    record Genesis(String name, int size, int age, List<Pool> pools, List<List<BigInteger>> weights) {}
    record Announcement(String hash, long size, long slot, String header, boolean applied) {}
    record Signal(String name, List<String> failures, byte[] outcome, long slot, int epoch, Announcement prior,
                  Announcement result, byte[] utxo, int major, BigInteger[] units, long scripts, long[] periods,
                  int size, BigInteger[] quorum, long refBytes, long txBytes, BigInteger[] ebUnits, long ebScripts,
                  boolean validate, byte[] refs, byte[] body, long blockSlot, long headerMajor, boolean flag,
                  Announcement announcement, int bodySize, String bodyHash, List<Pool> pools, int age) {
        ProtocolParamUpdate params() {
            return ProtocolParamUpdate.builder().leiosAnnouncementPeriodLength(periods[0])
                    .leiosVotePeriodLength(periods[1]).leiosDiffusionPeriodLength(periods[2])
                    .leiosQuorumStakeThreshold(new UnitInterval(quorum[0], quorum[1]))
                    .maxEndorserBlockReferencesSize(refBytes).maxEndorserBlockTxsSize(txBytes)
                    .maxEndorserBlockExMem(ebUnits[0]).maxEndorserBlockExSteps(ebUnits[1]).build();
        }
    }

    @Test
    void directSignals() throws Exception {
        Corpus corpus;
        try (var in = new GZIPInputStream(getClass().getResourceAsStream("/dijkstra/w49-direct.json.gz"))) {
            var data = in.readAllBytes();
            assertThat(HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(data)))
                    .isEqualTo("47b33d600eb69d37a01e94f4d79e7a2555ea68406f34fcc3646247fc0dff01a5");
            corpus = new ObjectMapper().readValue(data, Corpus.class);
        }
        assertThat(corpus.revision()).isEqualTo("7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f");
        assertThat(corpus.seed()).isEqualTo(490012);
        try (var patch = getClass().getResourceAsStream("/dijkstra/w49-direct.patch")) {
            assertThat(HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(patch.readAllBytes())))
                    .isEqualTo(corpus.patch());
        }
        assertThat(corpus.genesis()).hasSize(2);
        for (var genesis : corpus.genesis()) {
            var candidates = genesis.pools().stream().map(Pool::candidate).toList();
            var selected = LeiosCommittee.select(candidates, genesis.size()).toList();
            var total = candidates.stream().map(Candidate::stake).reduce(BigInteger.ZERO, BigInteger::add);
            assertThat(genesis.age()).isEqualTo(1862);
            assertThat(selected).hasSize(3).hasSameSizeAs(genesis.weights());
            for (int i = 0; i < selected.size(); i++) {
                var weight = genesis.weights().get(i);
                assertThat(selected.get(i).stake().multiply(weight.get(1))).isEqualTo(total.multiply(weight.get(0)));
            }
        }
        assertThat(corpus.signals()).hasSize(84);
        assertThat(corpus.signals().stream().filter(s -> s.refs() != null)).hasSize(31);
        assertThat(corpus.signals().stream().filter(s -> !s.failures().isEmpty())).hasSize(32);
        for (var signal : corpus.signals()) {
            try {
                assertThat(signal.major()).isEqualTo(12);
                var failures = signal.refs() == null ? ranking(signal) : endorser(signal);
                assertThat(failures).as(signal.name()).hasSameSizeAs(signal.failures());
                for (int i = 0; i < failures.size(); i++)
                    assertThat(signal.failures().get(i)).as(signal.name()).contains(failures.get(i));
                if (failures.isEmpty()) {
                    var prior = signal.prior();
                    var expected = signal.refs() == null ? signal.announcement()
                            : new Announcement(prior.hash(), prior.size(), prior.slot(), prior.header(), true);
                    assertThat(signal.result()).as(signal.name()).isEqualTo(expected);
                } else {
                    assertThat(signal.outcome()).isNotEmpty();
                }
            } catch (Exception problem) {
                throw new IllegalStateException(signal.name(), problem);
            }
        }
    }

    private static List<String> ranking(Signal s) throws Exception {
        assertThat(s.body().length).isEqualTo(s.bodySize());
        assertThat(HEX.formatHex(Blake2bUtil.blake2bHash256(s.body()))).isEqualTo(s.bodyHash());
        var r = new CborReader(s.body());
        r.readArray(3, "ranking block body");
        var txs = transactions(r);
        var cert = r.peekNull() ? null : RawLeiosCertificate.of(CborSpan.of(r.readRaw()));
        if (cert == null) r.readNull();
        boolean peras = !r.peekNull();
        r.skip();
        assertThat(r.atEnd()).isTrue();
        try {
            DijkstraBody.checkEnvelope(s.headerMajor(), peras, s.flag(), cert != null, txs.size());
            if (cert == null) return limits(s, txs);
            var a = s.prior();
            if (a == null) return List.of("LeiosCertWithoutEbAnnouncement");
            if (!a.applied()) return List.of("LeiosCertEbNotApplied");
            var committee = new LeiosCommittee(s.epoch(), s.age(), s.size(),
                    s.pools().stream().map(Pool::candidate).toList());
            committee.checkRound(a.slot(), s.blockSlot(), s.params(), 1000, slot -> (int) (slot / 4320));
            committee.verifySigners(cert.signers(), cert.signature(), HEX.parseHex(a.header()), s.params());
            return List.of();
        } catch (IllegalArgumentException failure) {
            return List.of(switch (failure.getMessage()) {
                case "PerasCertValidationFailed", "HeaderProtVerTooLow" -> failure.getMessage();
                case "Leios certificate flag disagrees with body" -> "LeiosCertMissing";
                case "Certifier carries inline transactions" -> "LeiosCertBlockBodyHasTxs";
                case "Announcement and certificate must share the committee epoch" -> "LeiosCertAnnouncedInPreviousEpoch";
                case "Leios certificate too early" -> "LeiosCertTooEarly";
                case "Insufficient quorum weight" -> "LeiosCertInsufficientWeight";
                case "Invalid Leios signature" -> "LeiosCertInvalidSignature";
                case "Signer without key" -> "LeiosCertSignersWithoutKey";
                default -> throw failure;
            });
        }
    }

    private static List<String> endorser(Signal s) throws Exception {
        var refs = RawEbReferences.of(s.refs());
        var failures = new ArrayList<String>();
        try {
            EndorserLimits.checkReferences(s.refs().length, s.params());
        } catch (IllegalArgumentException tooLarge) {
            failures.add("EbReferencesSizeTooBig");
        }
        var a = s.prior();
        if (a == null) return List.of("EbWasNotAnnounced");
        if (!HEX.formatHex(refs.hash()).equals(a.hash())) failures.add("EbAnnouncementHashMismatch");
        if (s.refs().length != a.size()) failures.add("EbAnnouncementSizeMismatch");
        if (s.validate() && s.slot() != a.slot()) failures.add("EbAnnouncementSlotMismatch");
        if (a.applied()) failures.add("EbAlreadyApplied");
        if (!failures.isEmpty()) return failures;

        var r = new CborReader(s.body());
        var txs = transactions(r);
        assertThat(r.atEnd()).isTrue();
        assertThat(txs).hasSameSizeAs(refs.entries());
        int index = 0;
        for (var ref : refs.entries()) {
            var tx = txs.get(index++);
            assertThat(ref.size()).isEqualTo(tx.length);
            assertThat(ref.txHash()).isEqualTo(Blake2bUtil.blake2bHash256(tx));
        }
        try {
            EndorserLimits.checkTransactions(txs, s.params());
        } catch (IllegalArgumentException failure) {
            return List.of(switch (failure.getMessage()) {
                case "Endorser transaction byte limit" -> "EbTxsSizeTooBig";
                case "Endorser execution unit limit" -> "EbExUnitsTooBig";
                default -> throw failure;
            });
        }
        return limits(s, txs);
    }

    private static List<byte[]> transactions(CborReader r) {
        var txs = new ArrayList<byte[]>();
        long n = r.readArray();
        for (long i = 0; r.hasNext(n, i); i++) txs.add(r.readRaw());
        return txs;
    }

    private static List<String> limits(Signal s, List<byte[]> transactions) throws Exception {
        boolean eb = s.refs() != null;
        var scripts = BlockRefScriptSize.over(NewEpochStateDecoder.dijkstraUtxo(s.utxo()), s.major());
        var memory = BigInteger.ZERO;
        var steps = BigInteger.ZERO;
        for (var bytes : transactions) {
            var tx = RawTx.of(bytes);
            var body = Transaction.deserialize(bytes, Era.Dijkstra).getBody();
            var size = scripts.measure(body).require("reference bytes");
            scripts.addDijkstra(tx, body, size);
            if (scripts.total() > (eb ? s.ebScripts() : s.scripts()))
                return List.of(eb ? "EbRefScriptsSizeTooBig" : "BodyRefScriptsSizeTooBig");
            if (!eb) {
                var units = ExecutionUnitTotal.dijkstra(tx);
                memory = memory.add(units.memory());
                steps = steps.add(units.steps());
                if (memory.compareTo(s.units()[0]) > 0 || steps.compareTo(s.units()[1]) > 0)
                    return List.of("TooManyExUnits");
            }
        }
        return List.of();
    }
}
