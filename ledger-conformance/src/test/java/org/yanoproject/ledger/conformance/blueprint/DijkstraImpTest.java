package org.yanoproject.ledger.conformance.blueprint;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.luben.zstd.ZstdInputStream;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.conway.tx.TxDecodingException;
import org.yanoproject.ledger.rules.dijkstra.DijkstraChecks;
import org.yanoproject.ledger.rules.effects.LedgerChange;
import org.yanoproject.ledger.rules.fixtures.blueprint.DijkstraLedgerDecoder;
import org.yanoproject.ledger.rules.fixtures.blueprint.DijkstraLedgerDecoder.State;
import org.yanoproject.ledger.rules.fixtures.blueprint.NewEpochStateDecoder.Ballot;
import org.yanoproject.ledger.rules.view.OverlayLedgerView;
import org.yanoproject.ledger.rules.view.model.Voter;
import org.yanoproject.ledger.scripteval.phase2.JulcScriptPhaseEvaluator;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Differential replay of the W49 Haskell LEDGER steps. Each step gets its actual pre-state. */
class DijkstraImpTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final Pattern AMOUNT = Pattern.compile("-?[0-9]+");
    private static final Pattern COIN = Pattern.compile("Coin (-?[0-9]+)");
    private static final Pattern COLLECTION_REASON = Pattern.compile(
            "NoRedeemer|UnsupportedScriptInSubTx PlutusV[123]|RedeemerPointerPointsToNothing"
                    + "|ScriptHashNotFoundForPurpose|ReferenceInputsNotDisjointFromInputs"
                    + "|NoCostModel PlutusV[1234]|ByronTxOutInContext|InlineDatumsNotSupported|CertificateNotSupported"
                    + "|CurrentTreasuryFieldNotSupported|VotingProceduresFieldNotSupported"
                    + "|ProposalProceduresFieldNotSupported|TreasuryDonationFieldNotSupported");
    private static final String NATIVE = "ENGINE.EraNotSupported Dijkstra native evaluator unavailable";
    private static final String JULC = "ENGINE.EraNotSupported JuLC lacks PV12 arguments";
    private final JulcScriptPhaseEvaluator evaluator = new JulcScriptPhaseEvaluator();

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String OUT_OF_ERA = "ENGINE.EraNotSupported PV12 required";
    private static final String BAD_METADATA = "decode: bytes .size (0..64): bytestring exceeds 64 bytes";

    record Corpus(String revision, String patch, int seed, List<Suite> suites) {}
    record Suite(String suite, int examples, int steps, String sha256) {}
    record Example(List<String> path, String status, int steps) {}
    record Step(String rule, String formal, boolean expectedException, String globals,
                List<String> failures, Map<String, Integer> cbor) {
        String expected() {
            return switch (rule) {
                case "NEWEPOCH" -> "epoch projection";
                case "LEDGER" -> failures.isEmpty() ? "apply" : failures.stream()
                        .map(DijkstraImpTest::constructor).collect(Collectors.joining(", "));
                default -> throw new IllegalArgumentException("Unexpected rule " + rule);
            };
        }
    }

    private InputStream resource(String name) throws IOException {
        var in = getClass().getResourceAsStream("/dijkstra/" + name);
        if (in == null) throw new IOException("Missing W49 resource " + name);
        return in;
    }

    private Map<String, String> boundaries() throws IOException {
        var gaps = new LinkedHashMap<String, String>();
        // ConwayDELEG deliberately changes protocol version inside a Dijkstra scenario.
        for (int index : List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 15, 40, 41))
            gaps.put("Imp-ConwayDELEG/15/" + index, OUT_OF_ERA);
        // Shelley submits oversized metadata in memory. Yano must reject the corresponding wire bytes.
        gaps.put("Imp-ShelleyUTXOW/9/1", BAD_METADATA);
        if (!Boolean.getBoolean("yano.nativeGuardEvaluator")) addMissing(gaps, "native", NATIVE);
        if (!Boolean.getBoolean("yano.qualifyJulcDijkstra")) addMissing(gaps, "julc", JULC);
        return gaps;
    }

    private void addMissing(Map<String, String> gaps, String engine, String reason) throws IOException {
        try (var in = resource("w49-" + engine + "-unavailable.txt")) {
            for (var id : new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList())
                assertThat(gaps.put(id, reason)).as(id).isNull();
        }
    }

    @Test
    void compareW49LedgerSteps() throws IOException, NoSuchAlgorithmException {
        var hash = MessageDigest.getInstance("SHA-256");
        Corpus corpus;
        try (var manifest = resource("w49-imp/manifest.json")) {
            var bytes = manifest.readAllBytes();
            assertThat(HEX.formatHex(hash.digest(bytes)))
                    .isEqualTo("b8ae31cc28566beb311f99e5ae24610c00c20cdadd2d8ba32e06f5f9a70be80e");
            corpus = JSON.readValue(bytes, Corpus.class);
        }
        assertThat(corpus.revision()).isEqualTo("7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f");
        try (var patch = resource("w49-imp.patch")) {
            assertThat(HEX.formatHex(hash.digest(patch.readAllBytes()))).isEqualTo(corpus.patch());
        }
        assertThat(corpus.seed()).isEqualTo(490012);
        assertThat(corpus.suites()).hasSize(50);
        var gaps = boundaries();
        var report = new ImpReport();
        for (var suite : corpus.suites()) {
            String file = suite.suite().replace('/', '-');
            hash.reset();
            try (var raw = new ZstdInputStream(resource("w49-imp/" + file + ".bin.zst"));
                 var in = new DataInputStream(new BufferedInputStream(new DigestInputStream(raw, hash)))) {
                for (int i = 1; i <= suite.examples(); i++) {
                    var example = JSON.readValue(read(in, in.readInt()), Example.class);
                    var name = String.join(" / ", example.path().subList(4, example.path().size()));
                    assertThat(example.status()).as(name).isEqualTo("Success");
                    report.example(file + "/" + i, name, example.steps());
                    for (int j = 1; j <= example.steps(); j++) {
                        var step = JSON.readValue(read(in, in.readInt()), Step.class);
                        String id = file + "/" + i + "/" + j;
                        var fields = new LinkedHashMap<String, byte[]>();
                        for (var part : step.cbor().entrySet()) fields.put(part.getKey(), read(in, part.getValue()));
                        String actual;
                        try {
                            actual = replay(step, fields);
                        } catch (TxDecodingException bad) {
                            actual = "decode: " + bad.getMessage();
                        } catch (RuntimeException problem) {
                            throw new IllegalStateException(id + " " + name, problem);
                        }
                        report.record(id, name, step, actual, gaps.remove(id));
                    }
                }
                assertThat(in.read()).isEqualTo(-1);
            }
            assertThat(HEX.formatHex(hash.digest())).as(file).isEqualTo(suite.sha256());
            report.finish(suite);
        }
        report.write(corpus);
        assertThat(gaps).as("Unvisited exceptions").isEmpty();
    }

    private static byte[] read(DataInputStream in, int length) throws IOException {
        if (length <= 0 || length > 16 * 1024 * 1024) throw new IOException("Invalid fixture length " + length);
        var bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }

    private String replay(Step step, Map<String, byte[]> refs) {
        if (step.rule().equals("NEWEPOCH")) return DijkstraEpochCheck.compare(refs, step.globals());
        var input = DijkstraLedgerDecoder.input(refs.get("env"));
        State before = DijkstraLedgerDecoder.state(input, refs.get("before"), refs.get("utxo-before"));
        var result = DijkstraChecks.assess(refs.get("signal"), input.env(), before.ledger().view(),
                input.params(), evaluator);
        if (result instanceof DijkstraChecks.Rejected rejected)
            return rejected.failures().stream().map(DijkstraImpTest::observed).collect(Collectors.joining(", "));
        if (!step.failures().isEmpty()) return "apply";
        var applied = (DijkstraChecks.Applied) result;
        var after = DijkstraLedgerDecoder.state(input, refs.get("after"), refs.get("utxo-after"));
        var deposits = before.deposits();
        var votes = new LinkedHashMap<>(before.ledger().votes());
        for (LedgerChange change : applied.effects().changes()) {
            if (change instanceof LedgerChange.VoteCast cast)
                votes.put(new Ballot(cast.actionId(), cast.voter()), cast.vote());
            if (change instanceof LedgerChange.DRepUnregistered retired) {
                var voter = new Voter(Voter.Role.DREP, retired.credential());
                votes.keySet().removeIf(ballot -> ballot.voter().equals(voter));
            }
            deposits = deposits.add(switch (change) {
                case LedgerChange.AccountRegistered c -> c.deposit();
                case LedgerChange.AccountUnregistered c -> c.refund().negate();
                case LedgerChange.DRepRegistered c -> c.deposit();
                case LedgerChange.DRepUnregistered c -> c.refund().negate();
                case LedgerChange.PoolRegistered c -> c.deposit();
                case LedgerChange.ProposalSubmitted c -> c.proposal().deposit();
                default -> BigInteger.ZERO;
            });
        }
        if (!votes.equals(after.ledger().votes())) return "vote difference";
        if (!deposits.equals(after.deposits())) return "deposit difference";
        if (!after.fees().subtract(before.fees()).equals(applied.fee())) return "fee difference";
        if (!after.donation().subtract(before.donation()).equals(applied.donation())) return "donation difference";
        var touched = new FinalStateCheck.Touched();
        touched.add(before.ledger().keys());
        touched.add(applied.effects());
        var actual = OverlayLedgerView.over(before.ledger().view()).apply(applied.effects());
        var differences = FinalStateCheck.compare(after.ledger(), actual, touched);
        return differences.isEmpty() ? "apply" : String.join(", ", differences);
    }

    private static String observed(LedgerFailure failure) {
        String name = failure.qualifiedName();
        if (name.equals("ENGINE.EraNotSupported")) return name + " " + failure.detail();
        return withDetail(name, failure.detail());
    }

    private static String withDetail(String name, String detail) {
        if (name.endsWith("TreasuryValueMismatch") || name.equals("LEDGER.DijkstraTxRefScriptsSizeTooBig")) {
            var pair = AMOUNT.matcher(detail).results().map(match -> match.group()).toList();
            if (pair.size() != 2) throw new IllegalArgumentException("Unexpected mismatch " + detail);
            return name + " " + pair;
        }
        if (name.equals("UTXO.ValueNotConservedUTxO") || name.equals("UTXO.ValueNotConservedInLegacyMode")) {
            // W49 reports consumed and produced values. The Java rule reports their difference.
            var coins = COIN.matcher(detail).results().map(match -> new BigInteger(match.group(1))).toList();
            if (coins.size() != (detail.contains("Mismatch") ? 2 : 1))
                throw new IllegalArgumentException("Unexpected value mismatch " + detail);
            return name + " delta " + (coins.size() == 1 ? coins.getFirst() : coins.getFirst().subtract(coins.getLast()));
        }
        if (!name.equals("UTXOS.CollectErrors")) return name;
        String reasons = COLLECTION_REASON.matcher(detail).results().map(match -> match.group())
                .collect(Collectors.joining(", "));
        if (reasons.isEmpty()) throw new IllegalArgumentException("Unrecognized collection error " + detail);
        return name + " (" + reasons + ")";
    }

    // Follow the W49 injection path to the reporting rule. Inspect nested script collection reasons separately.
    private static String constructor(String failure) {
        String rule = "LEDGER";
        for (String token : failure.split("[() ]+")) {
            switch (token) {
                case "DijkstraEntitiesFailure" -> rule = "ENTITIES";
                case "SubEntitiesFailure" -> rule = "SUBENTITIES";
                case "CertsFailure", "CertFailure", "SubCertsFailure", "SubCertFailure",
                     "DijkstraSubDelegPredFailure", "DijkstraSubPoolPredFailure", "DijkstraSubGovCertPredFailure",
                     "DijkstraSubGovPredFailure" -> { }
                case "DelegFailure" -> rule = "DELEG";
                case "SubDelegFailure" -> rule = "SUBDELEG";
                case "PoolFailure" -> rule = "POOL";
                case "SubPoolFailure" -> rule = "SUBPOOL";
                case "GovCertFailure" -> rule = "GOVCERT";
                case "SubGovCertFailure" -> rule = "SUBGOVCERT";
                case "DijkstraGovFailure" -> rule = "GOV";
                case "SubGovFailure" -> rule = "SUBGOV";
                case "DijkstraSubLedgersFailure" -> rule = "SUBLEDGERS";
                case "SubLedgerFailure" -> rule = "SUBLEDGER";
                case "SubUtxowFailure" -> rule = "SUBUTXOW";
                case "SubUtxoFailure" -> rule = "SUBUTXO";
                case "DijkstraUtxowFailure" -> rule = "UTXOW";
                case "UtxoFailure" -> rule = "UTXO";
                case "UtxosFailure" -> rule = "UTXOS";
                default -> { return withDetail(rule + "." + token, failure); }
            }
        }
        throw new IllegalArgumentException("Unrecognized failure " + failure);
    }
}
