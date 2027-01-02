package org.yanoproject.ledger.rules.conway;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.common.model.SlotConfig;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import org.yanoproject.api.model.ReferenceScriptParams;
import org.yanoproject.ledger.rules.fixtures.tx.TestKey;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.rules.conway.tx.RawScript;
import org.yanoproject.ledger.rules.EngineContext;
import org.yanoproject.ledger.rules.EpochProtocolParamsSupplier;
import org.yanoproject.ledger.rules.LedgerValidationEngine;
import org.yanoproject.ledger.rules.LedgerValidationEngines;
import org.yanoproject.ledger.rules.NetworkParameters;
import org.yanoproject.ledger.rules.SlotConfigSupplier;
import org.yanoproject.ledger.rules.TxValidationRequest;
import org.yanoproject.ledger.rules.TxValidationOutcome;
import org.yanoproject.ledger.rules.conway.EngineTestSupport.StubEvaluator;
import org.yanoproject.ledger.rules.fixtures.tx.MutationWorld;
import org.yanoproject.ledger.rules.dijkstra.DijkstraChecks;
import org.yanoproject.ledger.rules.phase2.DijkstraScript;
import org.yanoproject.ledger.rules.phase2.ScriptPhaseEvaluator;
import org.yanoproject.ledger.rules.phase2.ScriptPhaseResult;
import org.yanoproject.ledger.rules.view.LedgerView;
import org.yanoproject.ledger.rules.view.OverlayLedgerView;
import org.yanoproject.ledger.rules.view.model.GovActionId;
import org.yanoproject.ledger.rules.view.model.Outpoints;
import org.yanoproject.ledger.rules.view.model.AccountState;
import org.yanoproject.ledger.rules.view.model.CommitteeMemberState;
import org.yanoproject.ledger.rules.view.model.CredentialKey;
import org.yanoproject.ledger.rules.view.model.DRepState;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;

import supranational.blst.P1;
import supranational.blst.P2;
import supranational.blst.SecretKey;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JavaEngineFactoriesTest {
    // These inputs carry their own zero-of-zero native reference so unrelated checks can run unsigned.
    private static final String PARENT_INPUT = "a1".repeat(32);
    private static final String CHILD_INPUT = "b1".repeat(32);
    private static final String FREE_SCRIPT = "83030080";
    private static final String FREE_HASH = nativeHash(FREE_SCRIPT);

    private static TransactionOutput nativeInput(boolean reference) {
        var address = new Address(HexFormat.of().parseHex("70" + FREE_HASH));
        var output = MutationWorld.output(address.toBech32(), BigInteger.valueOf(10_000_000));
        if (reference) output.setScriptRef(HexFormat.of().parseHex("8200" + FREE_SCRIPT));
        return output;
    }

    private static final String V4_INPUT = "a2".repeat(32);
    private static final String V4_CHILD_INPUT = "b2".repeat(32);
    private static final String COLLATERAL = "0d81825820" + "11".repeat(32) + "00";

    private static TransactionOutput v4Input() {
        byte[] script = HexFormat.of().parseHex("820446450102002499");
        var address = new Address(HexFormat.of().parseHex("70" + RawScript.fromScriptRef(script, Era.Dijkstra).hashHex()));
        var output = MutationWorld.output(address.toBech32(), BigInteger.valueOf(10_000_000));
        output.setScriptRef(script);
        return output;
    }

    private static final String INVALID_FLAG_AFTER_NATIVE = "UTXOS.ValidationTagMismatch";
    private static final String ONE_INPUT_FEE = "021a00989680";
    private static final String TWO_INPUT_FEE = "021a01312d00";

    @Test
    void batchEffectsUseMemberIdsPreserveDatumBytesAndRollbackTogether() {
        var hex = HexFormat.of();
        var params = replayParams();
        var key = TestKey.DEV_42;
        var address = key.enterpriseAddress(MutationWorld.NETWORK);
        var account = MutationWorld.credentialKey(key);
        var base = MutationWorld.builder(params).account(funded(account))
                .utxo(PARENT_INPUT, 0, MutationWorld.output(address, BigInteger.valueOf(10_000_000)))
                .utxo(CHILD_INPUT, 0, MutationWorld.output(address, BigInteger.valueOf(10_000_000))).build();
        String dest = "581d60" + key.keyHash();
        String child = "a30081825820" + CHILD_INPUT + "000181a300" + dest + "011a004c4b40028201d818439f01ff"
                + "1819a1581de0" + key.keyHash() + "1a000f4240";
        String parent = "a50081825820" + PARENT_INPUT + "00018182" + dest + "1a00b71b00021a000f4240161a000f4240"
                + "178183" + child + witness(child) + "f6";
        var bytes = hex.parseHex("84" + parent + witness(parent) + "f5f6");
        var engine = new JavaLedgerValidationEngine(null);
        var env = MutationWorld.env(12);
        var request = TxValidationRequest.dijkstraSync(bytes, base, env);
        var result = engine.validate(request);
        assertThat(result).isInstanceOf(TxValidationOutcome.Valid.class);
        var valid = (TxValidationOutcome.Valid) result;
        var applied = valid.dijkstra();
        assertThat(valid.effects()).isSameAs(applied.effects());
        assertThat(valid.validated().txIdHex()).isEqualTo(applied.effects().txId());
        assertThat(valid.validated().txCbor()).containsExactly(bytes);
        assertThat(valid.validated().resolvedInputsDigest()).isNull();
        assertThat(valid.reapplied()).isFalse();
        for (var origin : TxValidationRequest.Origin.values()) {
            for (var rule : TxValidationRequest.Rule.values()) {
                if (origin == request.origin() && rule == request.rule()) continue;
                var other = new TxValidationRequest(bytes, base, env, rule, origin, valid.validated());
                assertThat(engine.validate(other).isValid()).as("%s %s", origin, rule).isFalse();
            }
        }
        assertThat(engine.validate(TxValidationRequest.dijkstraSync(bytes, base, MutationWorld.env(11)))
                .isValid()).isFalse();
        params.setProtocolMajorVer(null);
        assertThat(EngineTestSupport.names(engine.validate(request))).containsExactly("ENGINE.LedgerStateUnavailable");
        params.setProtocolMajorVer(12);
        assertThat(applied.fee()).isEqualTo(1_000_000);
        assertThat(applied.donation()).isEqualTo(1_000_000);
        var effects = applied.effects();
        var parentId = hex.formatHex(Blake2bUtil.blake2bHash256(hex.parseHex(parent)));
        var childId = hex.formatHex(Blake2bUtil.blake2bHash256(hex.parseHex(child)));
        assertThat(effects.txId()).isEqualTo(parentId);
        assertThat(effects.consumed()).containsExactly(Outpoints.of(CHILD_INPUT, 0), Outpoints.of(PARENT_INPUT, 0));
        var after = OverlayLedgerView.over(base).apply(effects);
        var spent = new TxValidationRequest(bytes, after, env, request.rule(), request.origin(), valid.validated());
        assertThat(engine.validate(spent).isValid()).isFalse();
        assertThat(after.account(account).require("account").rewardBalance()).isEqualTo(11_000_000);
        assertThat(after.utxo(Outpoints.of(childId, 0)).require("child").inlineDatumCbor())
                .containsExactly(hex.parseHex("9f01ff"));
        assertThat(after.utxo(Outpoints.of(parentId, 0)).require("parent").output().getValue().getCoin()).isEqualTo(12_000_000);
        var before = after.truncateTo(0);
        assertThat(before.account(account).require("account").rewardBalance()).isEqualTo(10_000_000);
        assertThat(before.utxo(Outpoints.of(childId, 0)).isAbsent()).isTrue();
        assertThat(before.utxo(Outpoints.of(parentId, 0)).isAbsent()).isTrue();
        assertThat(before.utxo(Outpoints.of(CHILD_INPUT, 0))).isEqualTo(base.utxo(Outpoints.of(CHILD_INPUT, 0)));
    }

    @Test
    void proposalEffectPreservesDijkstraActionAndVotingGroup() {
        var params = replayParams();
        var base = MutationWorld.builder(params).account(funded(CredentialKey.key("00".repeat(28)))).build();
        String action = "8400f6a1182401f6";
        String body = proposal(action);
        var bytes = HexFormat.of().parseHex("84" + body + witness(body) + "f5f6");
        var result = DijkstraChecks.assess(bytes, MutationWorld.env(12), base, params, null);
        assertThat(result).isInstanceOf(DijkstraChecks.Applied.class);
        var effects = ((DijkstraChecks.Applied) result).effects();
        var state = OverlayLedgerView.over(base).apply(effects);
        var proposal = state.proposal(new GovActionId(effects.txId(), 0)).require("proposal");
        assertThat(proposal.sourceEra()).isEqualTo(Era.Dijkstra);
        assertThat(proposal.originalActionHex()).isEqualTo(action);
        assertThat(proposal.anyInSecurityGroup()).isTrue();
    }

    private static ProtocolParams replayParams() {
        var params = MutationWorld.protocolParams(12);
        params.setProtocolMinorVer(0);
        params.setRefScriptCostStride(25_600);
        params.setRefScriptCostMultiplier(new BigDecimal("1.2"));
        return params;
    }

    @Test
    void eachDijkstraBodyCommitsToItsOwnOriginalAuxiliaryBytes() {
        var hex = HexFormat.of();
        String original = "bf0102ff";
        String canonical = "a10102";
        String hash = "075820" + hex.formatHex(Blake2bUtil.blake2bHash256(hex.parseHex(original)));
        String prefix = "0081825820" + PARENT_INPUT + "000180";
        String body = prefix + ONE_INPUT_FEE;
        assertPv12("a4" + body + hash, "UTXOW.MissingTxMetadata");
        assertAux("a3" + body, original, "UTXOW.MissingTxBodyMetadataHash");
        assertAux("a4" + body + hash, canonical, "UTXOW.ConflictingMetadataHash");
        assertAux("a4" + body + hash, original, "ENGINE.EraNotSupported");

        String batch = "a5" + prefix + TWO_INPUT_FEE + hash + "178183";
        String child = "0081825820" + CHILD_INPUT + "000180";
        assertAux(batch + "a2" + child + "a0" + original, original, "SUBUTXOW.SubMissingTxBodyMetadataHash");
        String hashed = batch + "a3" + child + hash + "a0";
        assertAux(hashed + "f6", original, "SUBUTXOW.SubMissingTxMetadata");
        assertAux(hashed + canonical, original, "SUBUTXOW.SubConflictingMetadataHash");
        assertAux(hashed + original, canonical, "UTXOW.ConflictingMetadataHash");
        assertAux(hashed + original, original, "ENGINE.EraNotSupported");
    }

    private void assertAux(String body, String auxiliary, String expected) {
        assertPv12(body, expected, null, "a0", true, EngineTestSupport.params(12), auxiliary);
    }

    @Test
    void dijkstraChecksOriginalGuardsWithoutApprovingOrRunningConway() {
        String credential = "8200581c" + TestKey.DEV_42.keyHash();
        String prefix = "0081825820" + PARENT_INPUT + "000180";
        String body = prefix + ONE_INPUT_FEE;
        String required = "1818a1" + credential;
        String child = "178183a30081825820" + CHILD_INPUT + "000180" + required + "f6a0f6";
        assertPv12("a4" + body + child, "UTXOW.MissingRequiredGuards");
        String guarded = "a5" + prefix + TWO_INPUT_FEE + "0e81" + credential + child;
        assertPv12(guarded, "UTXOW.MissingVKeyWitnessesUTXOW");
        assertSigned(guarded, witness(guarded), "ENGINE.EraNotSupported");
        assertPv12("a4" + body + required + "f6", "UTXOW.MissingRequiredGuards");
        assertKeySigned("a5" + body + "0e81" + credential + required + "01", "UTXOW.MalformedGuardDatums");
        String guardedParent = "a5" + body + "0e81" + credential + required + "f6";
        assertSigned(guardedParent, witness(guardedParent), "ENGINE.EraNotSupported");
        assertPv12("a4" + body + "0300", "UTXO.OutsideValidityIntervalUTxO");
        assertPv12("a4" + body + "04818200" + credential, "ENGINE.DecodingFailure");
        assertPv12("a380", "ENGINE.DecodingFailure");
    }

    @Test
    void pv12ProposalChecksApplyNewParameterTableAndConstitutionWithoutApprovingTransactions() {
        String script = FREE_HASH;
        String policy = "581c" + script;
        for (String update : new String[]{"a0", "a10700", "a10800", "a11100", "a11826d81e820102"}) {
            assertPv12(proposal("8400f6" + update + "f6"), "GOV.MalformedProposal");
        }
        for (String update : new String[]{"a11826d81e820100", "a1182400", "a11825d81e820001",
                "a11826d81e82010100", "a118351b0000000100000000", "a21826f61826f6"}) {
            assertPv12(proposal("8400f6" + update + "f6"), "ENGINE.DecodingFailure");
        }
        for (String update : new String[]{"a11826f6", "a11826d81e820101", "a21826d81e8203021835f6"}) {
            assertKeySigned(proposal("8400f6" + update + "f6"), "ENGINE.EraNotSupported");
            assertPv12(proposal("8400f6" + update + policy), "GOV.InvalidGuardrailsScriptHash");
            assertGuardrailSigned(proposal("8400f6" + update + policy));
        }
        String withdrawal = "8302a1581de0" + "42".repeat(28) + "01";
        assertPv12(proposal(withdrawal + "f6"), "GOV.InvalidGuardrailsScriptHash", script);
        assertGuardrailSigned(proposal(withdrawal + policy));
    }

    @Test
    void treasuryIsCheckedForEveryMemberEvenIfPhaseTwoIsMarkedInvalid() {
        String parent = "a40081825820" + PARENT_INPUT + "000180";
        String wrong = parent + ONE_INPUT_FEE + "1501";
        assertPv12(wrong, "LEDGER.DijkstraTreasuryValueMismatch");
        assertPv12(wrong, "LEDGER.DijkstraTreasuryValueMismatch", null, "a0", false);
        assertPv12(parent + ONE_INPUT_FEE + "151b%016x".formatted(MutationWorld.TREASURY),
                "ENGINE.EraNotSupported");
        String child = parent + TWO_INPUT_FEE + "178183a30081825820" + CHILD_INPUT + "0001801501a0f6";
        assertPv12(child, "SUBLEDGER.SubTreasuryValueMismatch");
        assertPv12(child, "SUBLEDGER.SubTreasuryValueMismatch", null, "a0", false);
    }

    @Test
    void proposalAccountsDepositsNetworksAndAncestryAreCheckedAfterCertificates() {
        String info = proposal("8106");
        assertPv12(info.replace("e800581de0", "e801581de0"), "GOV.ProposalDepositIncorrect");
        assertPv12(info.replace("581de0", "581de1"), "GOV.ProposalProcedureNetworkIdMismatch");
        assertPv12(info.replace("581de000", "581de001"), "GOV.ProposalReturnAccountDoesNotExist");
        assertPv12(proposal("8302a1581de0" + "43".repeat(28) + "01f6"),
                "GOV.TreasuryWithdrawalReturnAccountsDoNotExist");
        assertPv12(proposal("8302a1581de1" + "42".repeat(28) + "01f6"),
                "GOV.TreasuryWithdrawalsNetworkIdMismatch");
        assertPv12(proposal("8302a1581de0" + "42".repeat(28) + "00f6"), "GOV.ZeroTreasuryWithdrawals");
        assertPv12(proposal("8203825820" + "ee".repeat(32) + "00"), "GOV.InvalidPrevGovActionId");
        assertPv12(proposal("8301f6820c00"), "GOV.ProposalCantFollow");
        assertKeySigned(proposal("8301f6820d00"), "ENGINE.EraNotSupported");
        String invalid = info.replace("e800581de0", "e801581de0");
        assertPv12(invalid, "UTXOS.ValidationTagMismatch", null, witness(invalid), false);
    }

    @Test
    void votesRequireAnEligibleVoterAndAKnownActionInTheMemberThatCastsThem() {
        String parent = "a40081825820" + PARENT_INPUT + "000180";
        String unknown = "13a18202581c" + TestKey.DEV_42.keyHash() + "a1825820" + "c0".repeat(32) + "008201f6";
        assertPv12(parent + ONE_INPUT_FEE + unknown, "GOV.VotersDoNotExist");
        String unelected = unknown.replace("8202581c" + TestKey.DEV_42.keyHash(), "8200581c" + TestKey.DEV_AA.keyHash());
        assertPv12(parent + ONE_INPUT_FEE + unelected, "GOV.UnelectedCommitteeVoters");
        String pool = unknown.replace("8202581c" + TestKey.DEV_42.keyHash(), "8204581c" + TestKey.DEV_77.keyHash());
        assertPv12(parent + ONE_INPUT_FEE + pool.replace("008201f6", "018201f6"), "GOV.DisallowedVoters");
        assertPv12(parent + ONE_INPUT_FEE + pool.replace("008201f6", "028201f6"), "GOV.GovActionsDoNotExist");
        String child = parent + TWO_INPUT_FEE + "178183a30081825820" + CHILD_INPUT + "000180";
        assertPv12(child + unknown + "a0f6", "SUBGOV.VotersDoNotExist");
    }

    private static String proposal(String action) {
        return "a40081825820" + "11".repeat(32) + "080180021b00000022ecb25c0014d9010281841b000000174876e800581de0" + "00".repeat(28)
                + action + "82605820" + "00".repeat(32);
    }

    @Test
    void childSchemaForbidsParentOnlyKeysBeforeTypedAccessorsCanDropThem() {
        String input = "81825820" + CHILD_INPUT + "00";
        String body = "a40081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE + "17";
        String child = "83a200" + input + "0180a0f6";
        for (String field : new String[]{"0200", "0d" + input, "1000", "1100", "1780", "181ba0", "181c00"}) {
            assertPv12(body + "8183a300" + input + "0180" + field + "a0f6", "ENGINE.DecodingFailure");
        }
        assertPv12(body + "8183a100" + input + "a0f6", "ENGINE.DecodingFailure");
        assertPv12(body + "82" + child + child, "ENGINE.DecodingFailure");
        assertPv12(body + "81" + child, "ENGINE.EraNotSupported");
    }

    // W49 Dijkstra/Imp/MempoolSpec.hs submits directly to MEMPOOL outside the LEDGER export hook.
    @Test
    void dijkstraMempoolChecksOnlyParentSpendingInputsBeforeLedger() {
        var base = MutationWorld.builder(replayParams())
                .utxo(PARENT_INPUT, 0, nativeInput(true)).utxo(CHILD_INPUT, 0, nativeInput(true)).build();
        String parent = "825820" + PARENT_INPUT + "00";
        String child = "825820" + CHILD_INPUT + "00";
        String spent = "825820" + "00".repeat(32) + "00";
        String spent2 = "825820" + "01".repeat(32) + "00";
        String duplicate = "MEMPOOL.AllInputsAreSpent";
        assertMempool(base, "a3008001800200", duplicate);
        assertMempool(base, "a30082" + spent + spent2 + "01800200", duplicate);
        String batch = "a40081" + spent + "0180" + TWO_INPUT_FEE + "178183a20081" + child + "0180a0f6";
        assertMempool(base, batch, duplicate);
        String wrongNetwork = "0180" + TWO_INPUT_FEE + "178183a30081" + child + "01800f01a0f6";
        assertMempool(base, "a40081" + spent + wrongNetwork, duplicate);
        assertMempool(base, "a40081" + parent + wrongNetwork, "SUBUTXO.SubWrongNetworkInTxBody");
        assertMempool(base, "a30082" + parent + spent + "01800200", "UTXO.BadInputsUTxO", "UTXO.BadInputsUTxO");
        assertMempool(base, "a40081" + parent + "01800200178183a20081" + spent + "0180a0f6",
                "SUBUTXO.SubBadInputsUTxO", "UTXO.BadInputsUTxO");
        var unavailable = MutationWorld.builder(replayParams()).unavailableKey(Outpoints.of(PARENT_INPUT, 0)).build();
        assertMempool(unavailable, "a30081" + parent + "01800200", "ENGINE.LedgerStateUnavailable");
        // The same bytes still run LEDGER when checking a block.
        assertPv12Failures(batch, true, "UTXO.BadInputsUTxO", "UTXO.BadInputsUTxO");
    }

    @Test
    void dijkstraMempoolRechecksTheOverlayAfterApplicationAndRollback() {
        var params = replayParams();
        var address = TestKey.DEV_42.enterpriseAddress(MutationWorld.NETWORK);
        var base = MutationWorld.builder(params)
                .utxo(PARENT_INPUT, 0, MutationWorld.output(address, BigInteger.valueOf(10_000_000))).build();
        var body = "a30081825820" + PARENT_INPUT + "000180" + ONE_INPUT_FEE;
        var bytes = HexFormat.of().parseHex("84" + body + witness(body) + "f5f6");
        var result = DijkstraChecks.assess(bytes, MutationWorld.env(12), base, params, null,
                TxValidationRequest.Rule.MEMPOOL);
        assertThat(result).isInstanceOf(DijkstraChecks.Applied.class);
        var after = OverlayLedgerView.over(base).apply(((DijkstraChecks.Applied) result).effects());
        assertThat(after.utxo(Outpoints.of(PARENT_INPUT, 0)).isAbsent()).isTrue();
        // Without a configured genesis, assessment alone never authorizes admission.
        assertMempool(base, bytes, "ENGINE.EraNotSupported");
        assertMempool(after, bytes, "MEMPOOL.AllInputsAreSpent");
        assertMempool(after.truncateTo(0), bytes, "ENGINE.EraNotSupported");

        var wire = HexFormat.of().parseHex("83" + body + witness(body) + "f6");
        assertMempool(base, wire, "ENGINE.EraNotSupported");
        var engine = new JavaLedgerValidationEngine(null);
        engine.enableDijkstraAdmission();
        for (var origin : List.of(TxValidationRequest.Origin.PEER, TxValidationRequest.Origin.LOCAL)) {
            var request = new TxValidationRequest(wire, base, MutationWorld.env(12),
                    TxValidationRequest.Rule.MEMPOOL, origin, null);
            var accepted = (TxValidationOutcome.Valid) engine.validate(request);
            assertThat(accepted.dijkstra()).isNull();
            assertThat(accepted.validated().txCbor()).isEqualTo(wire);
            assertThat(accepted.validated().origin()).isEqualTo(origin);
            assertThat(accepted.reapplied()).isFalse();
            var spent = engine.validate(new TxValidationRequest(wire, after, request.env(), request.rule(),
                    origin, accepted.validated()));
            assertThat(EngineTestSupport.names(spent)).containsExactly("MEMPOOL.AllInputsAreSpent");
            assertThat(engine.validate(new TxValidationRequest(wire, after.truncateTo(0), request.env(),
                    request.rule(), origin, accepted.validated())).isValid()).isTrue();
            assertThat(engine.validate(new TxValidationRequest(bytes, base, request.env(), request.rule(),
                    origin, null)).isValid()).isFalse();
        }
    }

    private void assertMempool(LedgerView view, String body, String... expected) {
        assertMempool(view, HexFormat.of().parseHex("84" + body + "a0f5f6"), expected);
    }

    private void assertMempool(LedgerView view, byte[] bytes, String... expected) {
        var result = new JavaLedgerValidationEngine(null).validate(new TxValidationRequest(
                bytes, view, MutationWorld.env(12), TxValidationRequest.Rule.MEMPOOL,
                TxValidationRequest.Origin.PEER, null));
        assertThat(EngineTestSupport.names(result)).as("%s", result).containsExactly(expected);
    }

    @Test
    void originalViewSuppliesReferencesButAChildSpendCannotBeRepeated() {
        String parentInput = "81825820" + PARENT_INPUT + "00";
        String childInput = "81825820" + CHILD_INPUT + "00";
        String missing = "81825820" + "00".repeat(32) + "00";
        String child = "178183a200" + childInput + "0180a0f6";
        assertPv12Failures("a400" + childInput + "01800200" + child, true, "UTXO.BadInputsUTxO", "UTXO.ValueNotConservedUTxO");
        assertPv12("a500" + parentInput + "0180" + TWO_INPUT_FEE + "12" + childInput + child, "ENGINE.EraNotSupported");
        assertPv12("a500" + parentInput + "0180020012" + missing + child, "UTXO.BadInputsUTxO");
        assertPv12("a400" + parentInput + "018002000d" + missing, "UTXO.BadInputsUTxO");
        assertPv12Failures("a300" + missing + "01800200", true, "UTXO.BadInputsUTxO", "UTXO.BadInputsUTxO");
    }

    // W49 SubUtxoSpec: original vs threaded UTxO and the phase-2 invalid branch.
    @Test
    void childSpendFailuresBelongToTheMemberThatCannotSpend() {
        String top = "a40081825820" + PARENT_INPUT + "000180021a01c9c38017";
        String input = "81825820" + CHILD_INPUT + "00";
        String absent = "81825820" + "00".repeat(32) + "00";
        String first = "83a200" + input + "0180a0f6";
        String second = "83a300" + input + "01800f00a0f6";
        assertPv12(top + "82" + first + second, "SUBUTXO.SubBadInputsUTxO");
        assertPv12Failures(top + "8183a200" + absent + "0180a0f6", true, "SUBUTXO.SubBadInputsUTxO", "UTXO.BadInputsUTxO");
        assertPv12(top + "8183a300" + input + "018012" + absent + "a0f6", "UTXO.BadInputsUTxO");
        // With a false tag neither child consumes the input. A later tag check still rejects this native batch.
        assertPv12(top + "82" + first + second, INVALID_FLAG_AFTER_NATIVE, null, "a0", false);
    }

    @Test
    void invalidChildOutputsPrecedeOriginalBatchInputFailure() {
        String parent = "a40081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE + "1781";
        String child = "83a50081825820" + CHILD_INPUT + "00018182581d61" + TestKey.DEV_42.keyHash()
                + "0103000f011281825820" + "00".repeat(32) + "00a0f6";
        assertPv12Failures(parent + child, true, "SUBUTXO.SubOutsideValidityIntervalUTxO",
                "SUBUTXO.SubBabbageOutputTooSmallUTxO", "SUBUTXO.SubWrongNetwork",
                "SUBUTXO.SubWrongNetworkInTxBody", "UTXO.BadInputsUTxO");
    }

    @Test
    void onlyEarlierValidChildrenProduceOutputsForTheThreadedCheck() {
        String top = "a40081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE + "1782";
        String body = "a20081825820" + CHILD_INPUT + "00018182581d60" + TestKey.DEV_42.keyHash() + "1a001e8480";
        String producing = "83" + body + "a0f6";
        var hex = HexFormat.of();
        String hash = hex.formatHex(Blake2bUtil.blake2bHash256(hex.parseHex(body)));
        String spending = "83a20081825820" + hash + "000180a0f6";
        assertPv12(top + producing + spending, "UTXO.BadInputsUTxO");
        assertPv12Failures(top + spending + producing, true, "SUBUTXO.SubBadInputsUTxO", "UTXO.BadInputsUTxO");
        assertPv12Failures(top + producing + spending, false, "SUBUTXO.SubBadInputsUTxO", "UTXO.BadInputsUTxO");
        String missingIndex = "83a20081825820" + hash + "010180a0f6";
        assertPv12Failures(top + producing + missingIndex, true, "SUBUTXO.SubBadInputsUTxO", "UTXO.BadInputsUTxO");
    }

    @Test
    void inspectsNewPlutusProgramsUnderTheirDeclaringBody() {
        String prefix = "0081825820" + PARENT_INPUT + "000180";
        String parent = "a3" + prefix + ONE_INPUT_FEE;
        String nested = "a4" + prefix + TWO_INPUT_FEE + "178183a20081825820" + CHILD_INPUT + "000180";
        for (String key : new String[]{"03", "06", "07", "08"}) {
            String malformed = "a1" + key + "814101";
            assertSigned(parent, malformed, "UTXOW.MalformedScriptWitnesses");
            assertPv12(nested + malformed + "f6", "SUBUTXOW.SubMalformedScriptWitnesses");
        }
        String ref = "a300581d60" + "00".repeat(28) + "011a001e848003d8184482044101";
        assertPv12("a4" + prefix + ONE_INPUT_FEE + "10" + ref, "UTXOW.MalformedReferenceScripts");
        String subOutput = "a40081825820" + PARENT_INPUT + "000180021a0112a880178183a20081825820"
                + CHILD_INPUT + "000181" + ref + "a0f6";
        assertPv12(subOutput, "SUBUTXOW.SubMalformedReferenceScripts");

        var hex = HexFormat.of();
        for (String program : new String[]{"4101", "46450102002499"}) {
            String auxiliary = "d90103a10581" + program;
            String hash = hex.formatHex(Blake2bUtil.blake2bHash256(hex.parseHex(auxiliary)));
            assertAux("a4" + prefix + ONE_INPUT_FEE + "075820" + hash, auxiliary,
                    program.equals("4101") ? "UTXOW.InvalidMetadata" : "ENGINE.EraNotSupported");
            String childAux = "a4" + prefix + TWO_INPUT_FEE + "178183a30081825820" + CHILD_INPUT
                    + "000180075820" + hash + "a0" + auxiliary;
            assertPv12(childAux, program.equals("4101") ? "SUBUTXOW.SubInvalidMetadata" : "ENGINE.EraNotSupported");
        }
    }

    @Test
    void guardsHaveOneRepresentationAndUseScriptsProvidedByTheBatch() {
        String prefix = "0081825820" + PARENT_INPUT + "000180";
        String parent = prefix + ONE_INPUT_FEE;
        String bare = "581c" + TestKey.DEV_42.keyHash();
        assertPv12("a4" + parent + "0e80", "ENGINE.DecodingFailure");
        assertPv12("a4" + parent + "0e82" + bare + "8200581c" + "13".repeat(28), "ENGINE.DecodingFailure");
        String keyGuard = "a4" + parent + "0e81" + bare;
        assertSigned(keyGuard, witness(keyGuard), "ENGINE.EraNotSupported");
        String program = "46450102002499";
        byte[] ref = HexFormat.of().parseHex("8204" + program);
        assertThatThrownBy(() -> RawScript.fromScriptRef(ref)).hasMessageContaining("Conway");
        var v4 = RawScript.fromScriptRef(ref, Era.Dijkstra);
        assertThat(v4.languageName()).isEqualTo("PlutusV4");
        String script = "8201581c" + v4.hashHex();
        assertPv12("a4" + parent + "0e81" + script, "UTXOW.MissingScriptWitnessesUTXOW");
        String child = "178183a20081825820" + CHILD_INPUT + "000180a10881" + program + "f6";
        String batch = "a6" + prefix + TWO_INPUT_FEE + "0e81" + script + child + "1818a1" + script;
        assertPv12Failures(batch + "f6", true, "UTXOW.MissingRedeemers", "UTXOW.MalformedGuardDatums", "UTXOS.CollectErrors");
        assertPv12Failures(batch + "01", true, "UTXOW.MissingRedeemers", "UTXOS.CollectErrors");
        String redeemer = "a105a18206008201820000";
        assertSigned(batch + "01", redeemer, "UTXOW.ScriptIntegrityHashMismatch");
        // blake2b256(a18206008201820000 a103f6). Only the parent uses the child's V4 program.
        String integrity = "0b5820a4151b313ceb7173251c24fae7da1a6664d1841c0639b21656d701e8ac6ac82c";
        String guarded = "a8" + prefix + TWO_INPUT_FEE + integrity + COLLATERAL + "0e81" + script + child
                + "1818a1" + script + "01";
        assertSignedWithRedeemer(guarded, redeemer, "ENGINE.EraNotSupported");
        var params = EngineTestSupport.params(12);
        params.getCostModelsRaw().put("PlutusV4", List.of(1L, -2L));
        assertPv12(guarded, "UTXOW.ScriptIntegrityHashMismatch", null, withSignature(guarded, redeemer), true, params);
        String repriced = guarded.replace(integrity, "0b582037d72b1c0fc1ed9e530b31d276c9922f16537d3b23b282ee4704ca3cc298932b");
        assertPv12(repriced, "ENGINE.EraNotSupported", null, withSignature(repriced, redeemer), true, params);
        String collateral = "10a300581d60" + "00".repeat(28) + "011a001e848003d818498204" + program;
        String withReference = "a6" + parent + "0e81" + script + collateral + "1818a1" + script;
        assertPv12Failures(withReference + "f6", true, "UTXOW.MissingRedeemers", "UTXOW.MalformedGuardDatums",
                "UTXOS.CollectErrors");
        assertSigned(withReference + "01", redeemer, "UTXOW.ScriptIntegrityHashMismatch");
        assertSignedWithRedeemer("a8" + parent + integrity + COLLATERAL + "0e81" + script + collateral
                + "1818a1" + script + "01", redeemer, "ENGINE.EraNotSupported");
    }

    @Test
    void nativeGuardUsesOnlyTheExecutingBodysCredentialsEvenForSharedScripts() {
        String always = "820180";
        String target = nativeCredential(always);
        String requires = "8206" + target;
        String requiring = nativeCredential(requires);
        String parent = "a50081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE + "0e81" + target + "178183";
        String child = "a30081825820" + CHILD_INPUT + "0001800e";
        String scripts = "a10182" + always + requires;
        String missing = parent + child + "81" + requiring + "a0f6";
        String present = parent + child + "82" + requiring + target + "a0f6";
        String failed = "SUBUTXOW.SubScriptWitnessNotValidatingUTXOW";
        assertSigned(missing, scripts, failed);
        assertSigned(present, scripts, "ENGINE.EraNotSupported");
        assertSigned(parent + child + "81" + requiring + scripts + "f6", "a0", failed);
    }

    private static String nativeCredential(String script) {
        return "8201581c" + nativeHash(script);
    }

    private static String nativeHash(String script) {
        byte[] ref = HexFormat.of().parseHex("8200" + script);
        return RawScript.fromScriptRef(ref, Era.Dijkstra).hashHex();
    }

    @Test
    void checksWitnessCoverageOnceAcrossMembersAndExecutesNativeWithdrawalsLocally() {
        String parent = "0081825820" + PARENT_INPUT + "000180";
        String single = "a3" + parent + ONE_INPUT_FEE;
        // The spending input supplies its own script. Repeating that script is an extra witness.
        assertSigned(single, "a10181" + FREE_SCRIPT, "UTXOW.ExtraneousScriptWitnessesUTXOW");
        String unused = "820180";
        String child = "178183a20081825820" + CHILD_INPUT + "000180";
        assertPv12("a4" + parent + TWO_INPUT_FEE + child + "a10181" + unused + "f6",
                "UTXOW.ExtraneousScriptWitnessesUTXOW");
        String needsKey = "8200581c" + TestKey.DEV_42.keyHash();
        String account = "581df0" + nativeHash(needsKey);
        String recipient = "a4" + parent + "021a0098968105a1" + account + "01";
        assertPv12(recipient, "UTXOW.MissingScriptWitnessesUTXOW");
        String requires = "a10181" + needsKey;
        String failed = "UTXOW.ScriptWitnessNotValidatingUTXOW";
        assertSigned(recipient, requires, failed);
        assertSigned(recipient, "a2" + witness(recipient).substring(2) + requires.substring(2), "ENGINE.EraNotSupported");
        String batch = "a5" + parent + "021a01312d0105a1" + account + "01" + child + requires + "f6";
        assertPv12(batch, failed);
        assertKeySigned(batch, "ENGINE.EraNotSupported");
    }

    @Test
    void collateralReturnSuppliesAChildScriptEvenWhenCollateralIsNotCollected() {
        String always = "820180";
        String parent = "0081825820" + PARENT_INPUT + "000180021a01312d01";
        String child = "178183a30081825820" + CHILD_INPUT + "00018005a1581df0" + nativeHash(always) + "01";
        String reference = "10a300581d60" + "00".repeat(28) + "011a001e848003d818458200" + always;
        assertPv12("a4" + parent + child + "a0f6", "UTXOW.MissingScriptWitnessesUTXOW");
        assertPv12("a5" + parent + reference + child + "a0f6", "ENGINE.EraNotSupported");
        assertPv12("a5" + parent + reference + child + "a10181" + always + "f6",
                "UTXOW.ExtraneousScriptWitnessesUTXOW");
    }

    @Test
    void malformedGuardDatumsReportAllCredentialsIncludingEqualKeyAndScriptHashes() {
        var params = replayParams();
        var base = MutationWorld.builder(params)
                .utxo(PARENT_INPUT, 0, nativeInput(true)).utxo(CHILD_INPUT, 0, nativeInput(true)).build();
        String script = "820180";
        String hash = nativeHash(script);
        String requirements = "1818a28200581c" + hash + "01" + nativeCredential(script) + "02";
        String child = "a30081825820" + CHILD_INPUT + "000180" + requirements;
        String parent = "a40081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE + "178183" + child + "a0f6";
        var bytes = HexFormat.of().parseHex("84" + parent + "a10181" + script + "f5f6");
        var assessment = DijkstraChecks.assess(bytes, MutationWorld.env(12), base, params, null);
        assertThat(assessment).isInstanceOf(DijkstraChecks.Rejected.class);
        assertThat(((DijkstraChecks.Rejected) assessment).failures()).singleElement().satisfies(failure -> {
            assertThat(failure.qualifiedName()).isEqualTo("SUBUTXOW.SubMalformedGuardDatums");
            assertThat(failure.detail()).isEqualTo("[key:" + hash + ", script:" + hash + "]");
        });
    }

    @Test
    void childWitnessFailuresKeepTheirRuleAndMissingScriptsRemainBatchScoped() {
        String credential = "8200581c" + TestKey.DEV_42.keyHash();
        String prefix = "a40081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE
                + "178183a30081825820" + CHILD_INPUT + "000180";
        assertPv12(prefix + "0e81" + credential + "a0f6", "SUBUTXOW.SubMissingVKeyWitnessesUTXOW");
        assertPv12(prefix + "1818a1" + credential + "01a0f6", "SUBUTXOW.SubMalformedGuardDatums");
        assertPv12(prefix + "0e81" + nativeCredential("820180") + "a0f6", "UTXOW.MissingScriptWitnessesUTXOW");
    }

    @Test
    void spendingAndCollateralKeysBelongToTheirMemberAndReferencesDoNotRequirePaymentKeys() {
        String input = "825820" + "11".repeat(32) + "00";
        String paid = "a30081" + input + "0180021a05f5e100";
        assertPv12(paid, "UTXOW.MissingVKeyWitnessesUTXOW");
        assertSigned(paid, witness(paid), "ENGINE.EraNotSupported");
        String parent = "0081825820" + PARENT_INPUT + "000180";
        String child = "a20081" + input + "0180";
        String batch = "a4" + parent + "021a068e7780178183" + child;
        String unsigned = batch + "a0f6";
        assertSigned(unsigned, witness(unsigned), "SUBUTXOW.SubMissingVKeyWitnessesUTXOW");
        assertPv12(batch + witness(child) + "f6", "ENGINE.EraNotSupported");
        assertPv12("a4" + parent + ONE_INPUT_FEE + "1281" + input, "ENGINE.EraNotSupported");
        String collateral = "a4" + parent + ONE_INPUT_FEE + "0d81" + input;
        assertPv12(collateral, "UTXOW.MissingVKeyWitnessesUTXOW");
        assertPv12(collateral, "UTXOW.MissingVKeyWitnessesUTXOW", null, "a0", false);
        assertSigned(collateral, witness(collateral), "ENGINE.EraNotSupported");
    }

    @Test
    void bootstrapAddressRootCommitsToTheChainCodeAndAttributes() {
        String body = "a30081825820" + "11".repeat(32) + "010180" + ONE_INPUT_FEE;
        String signed = witness(body);
        assertSigned(body, signed, "UTXOW.MissingVKeyWitnessesUTXOW");
        String bootstrap = "a1028184" + signed.substring("a1008182".length()) + "5820" + "00".repeat(32);
        assertSigned(body, bootstrap + "44a1024101", "ENGINE.EraNotSupported");
        assertSigned(body, bootstrap + "44a1024102", "UTXOW.MissingVKeyWitnessesUTXOW");
    }

    @Test
    void verifiesEachSignatureOverItsOwnOriginalBody() {
        String child = "a20081825820" + CHILD_INPUT + "000180";
        String parent = "a40081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE + "178183";
        String signed = parent + child + witness(child) + "f6";
        assertSigned(signed, witness(signed), "ENGINE.EraNotSupported");
        assertSigned(signed, witness(child), "UTXOW.InvalidWitnessesUTXOW");
        String substituted = parent + child + witness(signed) + "f6";
        assertSigned(substituted, witness(substituted), "SUBUTXOW.SubInvalidWitnessesUTXOW");
    }

    @Test
    void balancesTheWholeBatchIncludingDirectDepositsMintAndExplicitRefunds() {
        String parent = "0081825820" + PARENT_INPUT + "0001";
        String member = "a30081825820" + CHILD_INPUT + "000180";
        String child = "178183" + member;
        String account = "581de0" + TestKey.DEV_42.keyHash();
        String deposit = child + "1819a1" + account + "1a00989680a0f6";
        String balanced = "a4" + parent + "80" + ONE_INPUT_FEE + deposit;
        assertPv12(balanced, "ENGINE.EraNotSupported");
        assertPv12("a4" + parent + "80" + TWO_INPUT_FEE + deposit, "UTXO.ValueNotConservedUTxO");
        assertKeySigned("a5" + parent + "80" + TWO_INPUT_FEE + "05a1" + account + "1a00989680" + deposit,
                "ENGINE.EraNotSupported");

        String policy = "a1581c" + FREE_HASH + "a140";
        String mint = child + "09" + policy + "01a0f6";
        assertPv12("a4" + parent + "80" + TWO_INPUT_FEE + mint, "UTXO.ValueNotConservedUTxO");
        assertPv12("a5" + parent + "80" + TWO_INPUT_FEE + "09" + policy + "20" + mint, "ENGINE.EraNotSupported");
        String destination = "8182581d60" + "34".repeat(28);
        String output = destination + "821a00989680" + policy;
        assertPv12("a4" + parent + output + "01" + ONE_INPUT_FEE + mint, "ENGINE.EraNotSupported");
        assertPv12("a4" + parent + output + "02" + ONE_INPUT_FEE + mint, "UTXO.ValueNotConservedUTxO");

        String credential = "8200581c" + TestKey.DEV_77.keyHash();
        String refund = member + "04818308" + credential + "1a001e8480";
        String reg = "a5" + parent + "80" + TWO_INPUT_FEE + "04818307" + credential + "1a001e8480178183";
        assertKeySigned(reg + refund + "a0f6", "SUBUTXOW.SubMissingVKeyWitnessesUTXOW");
        String signed = reg + refund + witness(refund, TestKey.DEV_77) + "f6";
        assertPv12(signed, "UTXOW.MissingVKeyWitnessesUTXOW");
        assertSigned(signed, witness(signed, TestKey.DEV_77), "ENGINE.EraNotSupported");
        String wrong = refund.replace("1a001e8480", "01");
        String bad = reg + wrong + witness(wrong, TestKey.DEV_77) + "f6";
        assertSigned(bad, witness(bad, TestKey.DEV_77), "SUBDELEG.RefundIncorrectDELEG",
                "DELEG.DelegAccountAlreadyRegistered", "UTXO.ValueNotConservedUTxO");
    }

    @Test
    void checksWithdrawalAndVoterKeysButDoesNotRequireSignaturesFromScriptCredentials() {
        String prefix = "a40081825820" + PARENT_INPUT + "000180";
        String withdrawal = prefix + "021a0098968105a1581de0" + TestKey.DEV_42.keyHash() + "01";
        assertPv12(withdrawal, "UTXOW.MissingVKeyWitnessesUTXOW");
        assertKeySigned(withdrawal, "ENGINE.EraNotSupported");
        assertPv12(withdrawal.replace("581de0" + TestKey.DEV_42.keyHash(), "581df0" + FREE_HASH), "ENGINE.EraNotSupported");
        for (int tag = 0; tag <= 4; tag++) {
            var key = tag == 2 || tag == 4 ? TestKey.DEV_77 : TestKey.DEV_42;
            String voter = tag == 1 || tag == 3 ? FREE_HASH : key.keyHash();
            String vote = prefix + ONE_INPUT_FEE + "13a1820" + tag + "581c" + voter
                    + "a1825820" + "c0".repeat(32) + "008201f6";
            assertPv12(vote, tag == 1 || tag == 3 ? "ENGINE.EraNotSupported" : "UTXOW.MissingVKeyWitnessesUTXOW");
            assertSigned(vote, witness(vote, key), "ENGINE.EraNotSupported");
        }
    }

    @Test
    void distinguishesStartingAndCurrentBalancesAndRejectsEmptyIntervals() {
        String account = "581de0" + TestKey.DEV_42.keyHash();
        String inputs = "0081825820" + PARENT_INPUT + "000180";
        String child = "178183a30081825820" + CHILD_INPUT + "0001801819a1" + account + "01a0f6";
        String prefix = "a6" + inputs + "021a01312cff" + child;
        String current = "181aa1" + account;
        String original = "181ba1" + account;
        String exact = original + "1a00989680";
        assertPv12(prefix + current + "1a00989681" + exact, "ENGINE.EraNotSupported");
        assertPv12(prefix + current + "821a009896811a00989682" + exact, "ENGINE.EraNotSupported");
        assertPv12(prefix + current + "82f61a00989681" + exact, "ENTITIES.BalancesOutsideAccountBalanceIntervals");
        assertPv12(prefix + current + "821a00989682f6" + exact, "ENTITIES.BalancesOutsideAccountBalanceIntervals");
        assertPv12(prefix + current + "1a00989681" + original + "1a00989681",
                "ENTITIES.BalancesOutsideStartingAccountBalanceIntervals");
        assertPv12(prefix + current + "82f6f6" + exact, "ENGINE.DecodingFailure");
        String standalone = "a4" + inputs + ONE_INPUT_FEE;
        assertPv12(standalone + original.replace("581de0", "581de1") + "00",
                "ENTITIES.WrongNetworkInStartingAccountBalanceIntervals");
        assertPv12(standalone + "181aa1581de0" + "55".repeat(28) + "00",
                "ENTITIES.MissingAccountsInAccountBalanceIntervals");
        String sub = "a4" + inputs + TWO_INPUT_FEE + "178183a30081825820" + CHILD_INPUT + "000180";
        assertPv12(sub + current + "00a0f6", "SUBENTITIES.SubBalancesOutsideAccountBalanceIntervals");
        assertPv12(sub + current + "00a0f6", INVALID_FLAG_AFTER_NATIVE, null, "a0", false);
    }

    @Test
    void partialWithdrawalsShareTheOriginalLimitEvenAfterDeposits() {
        String account = "581de0" + TestKey.DEV_42.keyHash();
        String parent = "0081825820" + PARENT_INPUT + "000180";
        String withdraw = "05a1" + account;
        String child = "a30081825820" + CHILD_INPUT + "000180" + withdraw + "1a00989680";
        String signed = "178183" + child + witness(child) + "f6";
        assertKeySigned("a5" + parent + "021a01c9c381" + withdraw + "01" + signed,
                "ENTITIES.WithdrawalAmountsExceedingOriginalBalance");
        String deposit = "178183a30081825820" + CHILD_INPUT + "0001801819a1" + account + "01a0f6";
        assertKeySigned("a5" + parent + "021a01c9c380" + withdraw + "1a00989681" + deposit,
                "ENTITIES.WithdrawalAmountsExceedingOriginalBalance");
        assertKeySigned("a4" + parent + "021a00989681" + withdraw.replace("581de0", "581de1") + "01",
                "ENTITIES.WithdrawalAddressesWithWrongNetwork", "ENTITIES.WithdrawalAccountsMissingFromOriginal");
        String missing = "a4" + parent + "021a0098968105a1581de0" + TestKey.DEV_AA.keyHash() + "01";
        assertSigned(missing, witness(missing, TestKey.DEV_AA), "ENTITIES.WithdrawalAccountsMissingFromOriginal");
        assertPv12("a4" + parent + "021a0098967f1819a1581de0" + "55".repeat(28) + "01",
                "ENTITIES.DirectDepositAccountsMissing");
        assertPv12Failures("a4" + parent + "021a0098967f1819a1581de1" + "55".repeat(28) + "01", true,
                "ENTITIES.DirectDepositAddressesWithWrongNetwork", "ENTITIES.DirectDepositAccountsMissing");
    }

    @Test
    void legacyWithdrawalAllowsZeroOrDrainsTheBalanceLeftByTheChildren() {
        var params = EngineTestSupport.params(12);
        params.getCostModelsRaw().put("PlutusV3", List.of(1L, -2L));
        String prefix = "a60081825820" + "22".repeat(32) + "000180";
        String withdraw = "05a1581de0" + TestKey.DEV_42.keyHash();
        String fields = "0b58204000b50f449bb7fd400b2b59aeb9c21408a904d8b0d6bd1d5b9946e7fdc1dbe1" + COLLATERAL;
        String witnesses = "a205a18200008201820000078146450101002499";
        String zero = prefix + ONE_INPUT_FEE + withdraw + "00" + fields;
        assertLegacyBalance(zero, witnesses, 10_000_000);
        assertPv12(zero, "UTXOW.MissingVKeyWitnessesUTXOW", null, witnesses, true, params);
        String wrongNetwork = zero.replace("581de0", "581de1");
        assertPv12(wrongNetwork, "ENTITIES.WithdrawalAddressesWithWrongNetwork", null, witnesses, true, params);
        String missing = zero.replace(TestKey.DEV_42.keyHash(), TestKey.DEV_AA.keyHash());
        assertPv12(missing, "ENTITIES.WithdrawalAccountsMissing", null, witnesses, true, params);
        String partial = prefix + "021a00989681" + withdraw + "01" + fields;
        assertPv12(partial, "ENTITIES.WithdrawalPositiveNonDrainingAmountsInLegacyMode", null,
                withSignature(partial, witnesses), true, params);
        String full = prefix + TWO_INPUT_FEE + withdraw + "1a00989680" + fields;
        assertPv12(full, "ENGINE.EraNotSupported", null, withSignature(full, witnesses), true, params);
        String deposit = "178183a30081825820" + CHILD_INPUT + "00018182581d60" + "34".repeat(28)
                + "1a0098967f1819a1581de0" + TestKey.DEV_42.keyHash() + "01a0f6";
        String batch = "a7" + prefix.substring(2) + "021a01312d01" + withdraw + "1a00989681" + fields + deposit;
        assertLegacyBalance(batch, witnesses, 0);
        String zeroParent = "a7" + zero.substring(2);
        assertLegacyBalance(zeroParent + deposit, witnesses, 10_000_001);
        String child = "a30081825820" + CHILD_INPUT + "00018182581d60" + "34".repeat(28)
                + "1a00989681" + withdraw + "01";
        assertLegacyBalance(zeroParent + "178183" + child + witness(child) + "f6", witnesses, 9_999_999);
    }

    // A legacy parent may drain the post-child balance or leave it intact with a zero withdrawal (#6362).
    private void assertLegacyBalance(String body, String witnesses, long expectedBalance) {
        var params = replayParams();
        params.getCostModelsRaw().put("PlutusV3", List.of(1L, -2L));
        var account = MutationWorld.credentialKey(TestKey.DEV_42);
        var base = MutationWorld.builder(params).account(funded(account))
                .utxo(CHILD_INPUT, 0, nativeInput(true)).build();
        var evaluator = new StubEvaluator() {
            @Override
            public ScriptPhaseResult evaluateDijkstra(byte[] bytes, List<DijkstraScript> scripts, List<UtxoEntry> inputs,
                                                       ProtocolParams pp, SlotConfig slots) {
                evaluations++;
                return result;
            }
        };
        var engine = new JavaLedgerValidationEngine(evaluator);
        String signed = body + withSignature(body, witnesses);
        var bytes = HexFormat.of().parseHex("84" + signed + "f5f6");
        var env = EngineTestSupport.env(12);
        var result = engine.validate(TxValidationRequest.dijkstraSync(bytes, base, env));
        assertThat(result).isInstanceOf(TxValidationOutcome.Valid.class);
        assertThat(evaluator.evaluations).isOne();
        var valid = (TxValidationOutcome.Valid) result;
        assertThat(valid.dijkstra().legacyMode()).isTrue();
        var after = OverlayLedgerView.over(base).apply(valid.effects());
        assertThat(after.account(account).require("account").rewardBalance()).isEqualTo(expectedBalance);

        engine.enableDijkstraAdmission();
        var wire = HexFormat.of().parseHex("83" + signed + "f6");
        for (var origin : List.of(TxValidationRequest.Origin.LOCAL, TxValidationRequest.Origin.PEER)) {
            var admission = new TxValidationRequest(wire, base, env, TxValidationRequest.Rule.MEMPOOL, origin, null);
            assertThat(engine.validate(admission)).isInstanceOf(TxValidationOutcome.Valid.class);
        }
        var candidate = new TxValidationRequest(wire, base, env, TxValidationRequest.Rule.LEDGER,
                TxValidationRequest.Origin.BLOCK_BUILD, null);
        assertThat(EngineTestSupport.names(engine.validate(candidate))).containsExactly("ENGINE.EraNotSupported");
        engine.enableDijkstraBlockSelection();
        var selected = (TxValidationOutcome.Valid) engine.validate(candidate);
        assertThat(selected.dijkstra().referenceScriptBytes()).isEqualTo(valid.dijkstra().referenceScriptBytes());
        assertThat(engine.validate(new TxValidationRequest(bytes, base, env, candidate.rule(),
                candidate.origin(), null)).isValid()).isFalse();
    }

    @Test
    void appliesChildRegistrationBeforeItsDepositAndChecksDelegationAndRepRefunds() {
        String key = TestKey.DEV_AA.keyHash();
        String cred = "8200581c" + key;
        String child = "a40081825820" + CHILD_INPUT + "00018004818307" + cred + "1a001e84801819a1581de0" + key + "01";
        String prefix = "0081825820" + PARENT_INPUT + "000180";
        String batch = "a5" + prefix + "021a0112a87f178183" + child + witness(child, TestKey.DEV_AA)
                + "f6181aa1581de0" + key + "01";
        assertPv12(batch, "ENGINE.EraNotSupported");
        assertPv12(batch.replace("181aa1", "181ba1"), "ENTITIES.MissingAccountsInStartingAccountBalanceIntervals");
        String cert = "a4" + prefix + ONE_INPUT_FEE + "0481";
        String unknown = cert + "8302" + cred + "581c" + "64".repeat(28);
        assertSigned(unknown, witness(unknown, TestKey.DEV_AA),
                "DELEG.DelegateeStakePoolNotRegisteredDELEG", "DELEG.StakeKeyNotRegisteredDELEG");
        String refund = cert + "8311" + cred + "01";
        assertSigned(refund, witness(refund, TestKey.DEV_AA), "GOVCERT.DijkstraDRepNotRegistered", "UTXO.ValueNotConservedUTxO");
        String present = cert + "83118200581c" + TestKey.DEV_77.keyHash() + "01";
        assertSigned(present, witness(present, TestKey.DEV_77), "GOVCERT.DijkstraDRepIncorrectRefund", "UTXO.ValueNotConservedUTxO");
        String duplicate = cert + "83078200581c" + TestKey.DEV_42.keyHash() + "1a001e8480";
        assertKeySigned(duplicate, "DELEG.DelegAccountAlreadyRegistered", "UTXO.ValueNotConservedUTxO");
    }

    @Test
    void checksPoolOwnersOnlyForPhaseTwoValidRegistrationsAndAlwaysRequiresTheOperator() {
        String registration = "a40081825820" + PARENT_INPUT + "000180" + ONE_INPUT_FEE
                + "04818a03581c" + TestKey.DEV_42.keyHash() + "5820" + "46".repeat(32)
                + "0000d81e820001581de0" + "56".repeat(28) + "81581c" + "37".repeat(28) + "80f6";
        assertKeySigned(registration, "UTXOW.MissingVKeyWitnessesUTXOW");
        assertPv12(registration, "UTXOW.MissingVKeyWitnessesUTXOW", null, "a0", false);
        assertPv12(registration, INVALID_FLAG_AFTER_NATIVE, null, witness(registration), false);
    }

    private static String registration(TestKey operator, String vrf, int keyId, int signerId) {
        var key = new P2(blsSecret(keyId));
        var proof = new P1().hash_to(key.compress(), "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_")
                .sign_with(blsSecret(signerId));
        var hex = HexFormat.of();
        return "8b03581c" + operator.keyHash() + "5820" + vrf.repeat(32)
                + "8258c0" + hex.formatHex(key.serialize()) + "5860" + hex.formatHex(proof.serialize())
                + "0000d81e820001581de0" + "56".repeat(28) + "8080f6";
    }

    private static SecretKey blsSecret(int keyId) {
        var key = new SecretKey();
        byte[] seed = new byte[32];
        seed[0] = (byte) keyId;
        key.keygen(seed);
        return key;
    }

    @Test
    void poolProofMustCoverTheRegisteredKeyAndBeValidInItsOwnMember() {
        String prefix = "a40081825820" + "11".repeat(32) + "070180021a59682f000481";
        String valid = registration(TestKey.DEV_42, "46", 1, 1);
        String invalid = registration(TestKey.DEV_42, "46", 1, 2);
        assertKeySigned(prefix + valid, "ENGINE.EraNotSupported");
        assertKeySigned(prefix + invalid, "POOL.BlsKeyInvalidProofOfPossession");
        String offCurve = valid.substring(0, valid.indexOf("8258c0") + 6) + "00".repeat(192)
                + valid.substring(valid.indexOf("8258c0") + 6 + 384);
        assertKeySigned(prefix + offCurve, "POOL.BlsKeyInvalidProofOfPossession");
        String child = "a40081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE
                + "178183a30081825820" + CHILD_INPUT + "0001800481" + invalid + "a0f6";
        assertPv12Failures(child, true, "SUBPOOL.BlsKeyInvalidProofOfPossession", "UTXO.ValueNotConservedUTxO");
    }

    @Test
    void replacingPendingKeysReleasesOnlyTheSupersededPair() {
        String prefix = "a40081825820" + PARENT_INPUT + "000180" + ONE_INPUT_FEE + "04";
        String active = registration(TestKey.DEV_42, "46", 1, 1);
        String pending = registration(TestKey.DEV_42, "47", 2, 2);
        String next = registration(TestKey.DEV_42, "48", 3, 3);
        String other = registration(TestKey.DEV_AA, "49", 2, 2);
        assertPv12Failures(prefix + "83" + active + pending + other, true, "POOL.BlsKeyAlreadyRegistered", "UTXO.ValueNotConservedUTxO");
        assertPv12(prefix + "84" + active + pending + next + other, "UTXOW.MissingVKeyWitnessesUTXOW");
        assertPv12Failures(prefix + "84" + active + pending + next + registration(TestKey.DEV_AA, "49", 1, 1), true,
                "POOL.BlsKeyAlreadyRegistered", "UTXO.ValueNotConservedUTxO");
        assertPv12Failures(prefix + "83" + active + pending + registration(TestKey.DEV_AA, "46", 2, 2), true,
                "POOL.VRFKeyHashAlreadyRegistered", "POOL.BlsKeyAlreadyRegistered", "UTXO.ValueNotConservedUTxO");
    }

    @Test
    void chargesOneNewPoolDepositAcrossMembersAndSkipsBalanceForAnInvalidBatch() {
        String pool = "04818a03581c" + TestKey.DEV_42.keyHash() + "5820" + "46".repeat(32)
                + "0000d81e820001581de0" + "56".repeat(28) + "8080f6";
        String member = "a30081825820" + CHILD_INPUT + "000180" + pool;
        String child = "178183" + member + witness(member) + "f6";
        String prefix = "a50081825820" + "11".repeat(32) + "070180021a";
        String once = prefix + "5a00c580" + pool + child;
        String twice = prefix + "3c336080" + pool + child;
        assertKeySigned(once, "ENGINE.EraNotSupported");
        assertKeySigned(twice, "UTXO.ValueNotConservedUTxO");
        assertPv12(twice, INVALID_FLAG_AFTER_NATIVE, null, witness(twice), false);
    }

    @Test
    void usesEncodedOutputSizeAndDistinguishesChildAndCollateralFailures() {
        String parent = "a30081825820" + PARENT_INPUT + "000181";
        String address = "581d60" + "34".repeat(28);
        String output = "82" + address;
        // 37-byte output and 160-byte overhead at 4,310 lovelace per byte.
        int minimum = 197 * 4310;
        String exact = parent + output + "1a%08x021a%08x".formatted(minimum, 10_000_000 - minimum);
        assertPv12(exact, "ENGINE.EraNotSupported");
        assertPv12(parent + output + "1a%08x021a%08x".formatted(minimum - 1, 10_000_001 - minimum),
                "UTXO.BabbageOutputTooSmallUTxO");
        assertPv12(exact.replace("581d60", "581d61"), "UTXO.WrongNetwork");
        String batch = "a40081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE + "178183a30081825820"
                + CHILD_INPUT + "000180";
        assertPv12(batch + "0f01a0f6", "SUBUTXO.SubWrongNetworkInTxBody");
        assertPv12(batch + "0300a0f6", "SUBUTXO.SubOutsideValidityIntervalUTxO");
        String collateral = "a40081825820" + PARENT_INPUT + "000180" + ONE_INPUT_FEE + "10";
        assertPv12(collateral + output + "01", "UTXO.BabbageOutputTooSmallUTxO");
        assertPv12(collateral + "82582040" + "34".repeat(28) + "0000001a001e8480",
                "UTXO.PtrPresentInCollateralReturn");
    }

    @Test
    void integrityCommitsToTheOriginalDatumSetEncodingOfEachMember() {
        // blake2b256(a0 d9010281182a a0). Removing tag 258 preserves the data but changes the hash.
        String hash = "0b582046b7a61a02a263786a6caa08ba28f512939dbd24f705663f693e4ee0d24818ac";
        String inputs = "0081825820" + PARENT_INPUT + "000180";
        String reference = "1281825820" + "bb".repeat(32) + "00";
        String body = "a5" + inputs + ONE_INPUT_FEE + hash + reference;
        String tagged = "a104d9010281182a";
        String altered = "a10481182a";
        assertSigned(body, tagged, "ENGINE.EraNotSupported");
        assertSigned(body, altered, "UTXOW.ScriptIntegrityHashMismatch");
        assertPv12(body, "UTXOW.ScriptIntegrityHashMismatch");
        String batch = "a4" + inputs + TWO_INPUT_FEE + "178183a40081825820" + CHILD_INPUT
                + "000180" + hash + reference;
        assertPv12(batch + tagged + "f6", "ENGINE.EraNotSupported");
        assertPv12(batch + altered + "f6", "SUBUTXOW.SubScriptIntegrityHashMismatch");
    }

    @Test
    void requiresSpendingDatumsAndAppliesSupplementalScopePerMember() {
        String prefix = "0081825820";
        String v2 = "a106814746010000222499";
        String v3 = "a1078146450101002499";
        String tagged = "a104d9010281182a";
        String v3WithDatum = "a204d9010281182a078146450101002499";
        String v2Spend = prefix + "aa".repeat(32) + "000180";
        String v3Spend = prefix + "bb".repeat(32) + "000180";
        assertSigned("a3" + v2Spend + ONE_INPUT_FEE, v2, "UTXOW.UnspendableUTxONoDatumHash");
        assertSigned("a3" + v3Spend + ONE_INPUT_FEE, v3, "UTXOW.MissingRequiredDatums");
        assertSigned("a3" + v3Spend + ONE_INPUT_FEE, v3WithDatum, "UTXOW.MissingRedeemers", "UTXOS.CollectErrors");
        String parent = prefix + PARENT_INPUT + "000180";
        String child = prefix + CHILD_INPUT + "000180";
        String reference = "1281825820" + "bb".repeat(32) + "00";
        String hash = "0b582046b7a61a02a263786a6caa08ba28f512939dbd24f705663f693e4ee0d24818ac";
        assertSigned("a4" + parent + ONE_INPUT_FEE + hash, tagged, "UTXOW.NotAllowedSupplementalDatums");
        String batch = "a5" + parent + TWO_INPUT_FEE + hash + "178183a3" + child + reference + "a0f6";
        assertSigned(batch, tagged, "ENGINE.EraNotSupported");
        String reverse = "a5" + parent + TWO_INPUT_FEE + reference + "178183a3" + child + hash + tagged + "f6";
        assertPv12(reverse, "SUBUTXOW.SubNotAllowedSupplementalDatums");
        String legacy = "a4" + prefix + "22".repeat(32) + "000180" + TWO_INPUT_FEE
                + "178183a3" + child + reference + "a0f6";
        assertSigned(legacy, v3WithDatum, "UTXOW.NotAllowedSupplementalDatums");
        String noWitnesses = "a4" + parent + TWO_INPUT_FEE + "178183a2" + v3Spend + "a0f6";
        assertPv12Failures(noWitnesses, null, v3, true, EngineTestSupport.params(12), "f6",
                "SUBUTXOW.SubMissingRequiredDatums", "SUBUTXOW.SubMissingRedeemers", "UTXOS.CollectErrors");
        // Isolate the missing datum with a present spending redeemer. V3 cannot translate child contexts.
        var params = EngineTestSupport.params(12);
        params.getCostModelsRaw().put("PlutusV3", List.of(1L, -2L));
        String subSpend = "a4" + parent + TWO_INPUT_FEE + "178183a3" + v3Spend
                + "0b58204000b50f449bb7fd400b2b59aeb9c21408a904d8b0d6bd1d5b9946e7fdc1dbe1a105a18200008201820000f6";
        assertPv12Failures(subSpend, null, v3, true, params, "f6",
                "SUBUTXOW.SubMissingRequiredDatums", "UTXOS.CollectErrors");
    }

    @Test
    void childPlutusV3DoesNotNarrowTheParentsSupplementalScope() {
        var params = EngineTestSupport.params(12);
        params.getCostModelsRaw().put("PlutusV3", List.of(1L, -2L));
        // The child runs V3 and references a datum. The parent supplies both that program and the datum.
        String parent = "a60081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE
                + "0b582046b7a61a02a263786a6caa08ba28f512939dbd24f705663f693e4ee0d24818ac" + COLLATERAL;
        String child = "178183a40081825820" + "22".repeat(32) + "000180"
                + "0b58204000b50f449bb7fd400b2b59aeb9c21408a904d8b0d6bd1d5b9946e7fdc1dbe1"
                + "1281825820" + "bb".repeat(32) + "00a105a18200008201820000f6";
        String witnesses = "a204d9010281182a078146450101002499";
        String batch = parent + child;
        assertPv12(batch, "ENGINE.EraNotSupported", null, withSignature(batch, witnesses), true, params);
        String changed = batch.replace("bb".repeat(32), "11".repeat(32));
        assertPv12(changed, "UTXOW.NotAllowedSupplementalDatums", null, withSignature(changed, witnesses), true, params);
        String spend = "a50081825820" + "bb".repeat(32) + "000180" + ONE_INPUT_FEE
                + "0b5820c8fe4dc248c082232f78b10153a8685eb31f0ea6bfe4db9ae7ebbf6c242a5566" + COLLATERAL;
        String spendWitness = "a304d9010281182a05a18200008201820000078146450101002499";
        assertPv12(spend, "ENGINE.EraNotSupported", null, withSignature(spend, spendWitness), true, params);
    }

    @Test
    void validatesEachRedeemerMapBeforeLookingUpPurposes() {
        String parent = "0081825820" + PARENT_INPUT + "000180";
        String item = "8206008201820000";
        String child = "178183a20081825820" + CHILD_INPUT + "000180";
        for (String map : List.of("a0", "a2" + item + item, "a2" + item + "82180618008202820000",
                "a18207008201820000", "a182061b00000001000000008201820000")) {
            assertSigned("a3" + parent + ONE_INPUT_FEE, "a105" + map, "ENGINE.DecodingFailure");
            assertPv12("a4" + parent + TWO_INPUT_FEE + child + "a105" + map + "f6", "ENGINE.DecodingFailure");
        }
        assertSigned("a3" + parent + ONE_INPUT_FEE, "a105a1" + item, "UTXOW.ExtraRedeemers");
    }

    @Test
    void oneV4ScriptNeedsSeparateSpendingAndGuardingPointersIncludingKeyPositions() {
        var hash = RawScript.fromScriptRef(v4Input().getScriptRef(), Era.Dijkstra).hashHex();
        String guard = "0e828200581c" + TestKey.DEV_42.keyHash() + "8201581c" + hash;
        String base = "0081825820" + V4_INPUT + "000180" + ONE_INPUT_FEE;
        String spending = "8200008201820000";
        String guarding = "8206018201820000";
        String onlySpend = "a105a1" + spending;
        String both = "a105a2" + spending + guarding;
        String body = "a6" + base + redeemerHash(both) + COLLATERAL + guard;
        assertSignedWithRedeemer(body, both, "ENGINE.EraNotSupported");
        assertSignedWithRedeemer(body, onlySpend, "UTXOW.MissingRedeemers", "UTXOS.CollectErrors");
        assertSignedWithRedeemer(body, "a105a1" + guarding, "UTXOW.MissingRedeemers", "UTXOS.CollectErrors");
        assertSignedWithRedeemer(body, both.replace("820601", "820600"),
                "UTXOW.ExtraRedeemers", "UTXOW.MissingRedeemers", "UTXOS.CollectErrors");
    }

    @Test
    void childCannotUseParentRedeemersAndNativeScriptsNeedNone() {
        String parent = "a40081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE + "178183a30081825820";
        String spend = "a105a18200008201820000";
        String missing = parent + V4_CHILD_INPUT + "0001800b582037aafb87c0e9daa979f1314a2692fb12d206fbc59c336a5c271dde1c0fa459aea0f6";
        assertPv12Failures(missing, null, spend, true, EngineTestSupport.params(12), "f6",
                "SUBUTXOW.SubMissingRedeemers", "UTXOS.CollectErrors");
        String strayMint = "a105a282000082018200008201028201820000";
        String mixed = parent + V4_CHILD_INPUT + "000180" + redeemerHash(strayMint) + strayMint + "f6";
        assertPv12Failures(mixed, true, "SUBUTXOW.SubExtraRedeemers", "UTXOS.CollectErrors");
        String extra = parent + CHILD_INPUT + "0001800b5820294e39c8fe9bd80046e8ad6a1b0bb58fe53b3ae8557b995acb2cd5ecc2052348";
        assertPv12(extra + spend + "f6", "SUBUTXOW.SubExtraRedeemers");
    }

    @Test
    void onlyLegacyParentsMustSelfBalanceAfterTheWholeBatchBalances() {
        var params = EngineTestSupport.params(12);
        params.getCostModelsRaw().put("PlutusV3", List.of(1L, -2L));
        String prefix = "0081825820" + "22".repeat(32) + "000180";
        String fields = "0b58204000b50f449bb7fd400b2b59aeb9c21408a904d8b0d6bd1d5b9946e7fdc1dbe1" + COLLATERAL;
        String witnesses = "a205a18200008201820000078146450101002499";
        String child = "0081825820" + CHILD_INPUT + "0001";
        String empty = "178183a2" + child + "80a0f6";
        String output = "8182581d60" + "34".repeat(28) + "1a00989680";
        String shared = "a6" + prefix + TWO_INPUT_FEE + fields + empty;
        assertPv12(shared, "UTXO.ValueNotConservedInLegacyMode", null, withSignature(shared, witnesses), true, params);
        assertPv12(shared, "ENGINE.EraNotSupported", null, withSignature(shared, witnesses), false, params);
        String unbalanced = "a6" + prefix + ONE_INPUT_FEE + fields + empty;
        assertPv12(unbalanced, "UTXO.ValueNotConservedUTxO", null, withSignature(unbalanced, witnesses), true, params);
        String independent = "a6" + prefix + ONE_INPUT_FEE + fields + "178183a2" + child + output + "a0f6";
        assertPv12(independent, "ENGINE.EraNotSupported", null, withSignature(independent, witnesses), true, params);
        String asset = "09a1581c" + FREE_HASH + "a140";
        String burn = "a7" + prefix + ONE_INPUT_FEE + asset + "20" + fields + "178183a3" + child + output
                + asset + "01a0f6";
        assertPv12(burn, "UTXO.ValueNotConservedInLegacyMode", null, withSignature(burn, witnesses), true, params);
        // The child pays the new pool deposit. Its parent only re-registers the same pool.
        String pool = "04818a03581c" + TestKey.DEV_42.keyHash() + "5820" + "46".repeat(32)
                + "001a1443fd00d81e820001581de0" + "56".repeat(28) + "8080f6";
        String registration = "a30081825820" + "11".repeat(32) + "07018182581d60" + "34".repeat(28)
                + "1a59682f00" + pool;
        String again = "a7" + prefix + ONE_INPUT_FEE + pool + fields + "178183" + registration
                + witness(registration) + "f6";
        assertPv12(again, "ENGINE.EraNotSupported", null, withSignature(again, witnesses), true, params);
        String modern = "a60081825820" + V4_INPUT + "000180" + TWO_INPUT_FEE
                + "0b58206b90d925594858120adcabdeb781882a411549dec500f545dde8ff1825e4d149" + COLLATERAL + empty;
        assertSignedWithRedeemer(modern, "a105a18200008201820000", "ENGINE.EraNotSupported");
    }

    @Test
    void aggregatesExecutionLimitsAcrossParentAndChild() {
        String redeemer = "a105a18200008201821a%08x1b%016x";
        String half = redeemer.formatted(7_000_000, 5_000_000_000L);
        checkBatchLimits(half, half, "ENGINE.EraNotSupported");
        checkBatchLimits(redeemer.formatted(7_000_001, 5_000_000_000L), half, "UTXO.ExUnitsTooBigUTxO");
        checkBatchLimits(half, redeemer.formatted(7_000_000, 5_000_000_001L), "UTXO.ExUnitsTooBigUTxO");
    }

    private void checkBatchLimits(String top, String child, String expected) {
        String parent = "a60081825820" + V4_INPUT + "000180" + TWO_INPUT_FEE + redeemerHash(top)
                + "0d81825820" + "11".repeat(32) + "00178183a30081825820" + V4_CHILD_INPUT + "000180";
        assertSignedWithRedeemer(parent + redeemerHash(child) + child + "f6", top, expected);
    }

    private static String redeemerHash(String witnesses) {
        var hex = HexFormat.of();
        byte[] preimage = hex.parseHex(witnesses.substring(4) + "a103f6");
        return "0b5820" + hex.formatHex(Blake2bUtil.blake2bHash256(preimage));
    }

    @Test
    void checksThreeItemFeeSizeValueSizeAndCollateralCount() {
        var params = EngineTestSupport.params(12);
        String body = "a30081825820" + PARENT_INPUT + "00018182581d60" + "34".repeat(28)
                + "1a004c4b40021a004c4b40";
        int size = body.length() / 2 + 3;
        params.setMaxTxSize(size);
        params.setMaxValSize("5");
        assertPv12(body, "ENGINE.EraNotSupported", null, "a0", true, params);
        params.setMaxTxSize(size - 1);
        assertPv12(body, "UTXO.MaxTxSizeUTxO", null, "a0", true, params);
        params.setMaxValSize("4");
        assertPv12(body, "UTXO.OutputTooBigUTxO", null, "a0", true, params);
        String collateral = "a40081825820" + PARENT_INPUT + "000180" + ONE_INPUT_FEE
                + "0d84825820" + "11".repeat(32) + "00825820" + "11".repeat(32)
                + "07825820" + "11".repeat(32) + "08825820" + CHILD_INPUT + "00";
        assertKeySigned(collateral, "UTXO.TooManyCollateralInputs");
    }

    @Test
    void childRedeemersRequireTheParentsOriginalCollateralEvenInInvalidBatches() {
        String prefix = "0081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE;
        String inputs = "0081825820" + V4_CHILD_INPUT + "000180";
        String redeemer = "a105a18200008201820000";
        String child = "178183a3" + inputs + redeemerHash(redeemer) + redeemer + "f6";
        String collateral = "0d81825820" + "11".repeat(32) + "00";
        assertPv12Failures("a4" + prefix + child, true, "UTXO.InsufficientCollateral", "UTXO.NoCollateralInputs");
        assertPv12Failures("a4" + prefix + child, false, "UTXO.InsufficientCollateral", "UTXO.NoCollateralInputs");
        assertKeySigned("a5" + prefix + collateral + child, "ENGINE.EraNotSupported");
        assertKeySigned("a5" + prefix + "0d81825820" + "44".repeat(32) + "00" + child, "UTXO.ScriptsNotPaidUTxO", "UTXO.InsufficientCollateral");
        assertKeySigned("a5" + prefix + "0d81825820" + "55".repeat(32) + "00" + child, "UTXO.CollateralContainsNonADA", "UTXO.InsufficientCollateral");
        String returned = "a7" + prefix + collateral + "1082581d60" + "32".repeat(28);
        // 100 ADA input, 70 ADA return, 150 percent of 20 ADA is exactly 30 ADA.
        assertKeySigned(returned + "1a042c1d80111a01c9c380" + child, "ENGINE.EraNotSupported");
        assertKeySigned(returned + "1a042c1d81111a01c9c37f" + child, "UTXO.InsufficientCollateral");
        assertKeySigned(returned + "1a042c1d80111a01c9c381" + child, "UTXO.IncorrectTotalCollateralField");
        String withToken = "a7" + prefix + "0d82825820" + "11".repeat(32) + "00825820" + "55".repeat(32)
                + "001082581d60" + "32".repeat(28) + "821a047868c0a1581c" + MutationWorld.TOKEN_POLICY + "a143410000";
        assertKeySigned(withToken + "01111a01c9c380" + child, "ENGINE.EraNotSupported");
        assertKeySigned(withToken + "02111a01c9c380" + child, "UTXO.CollateralContainsNonADA");
        String noRedeemer = "178183a20081825820" + CHILD_INPUT + "000180a0f6";
        assertKeySigned("a6" + prefix + collateral + "1101" + noRedeemer, "ENGINE.EraNotSupported");
    }

    private static final String V4_REFERENCE = "1281825820" + "11".repeat(32) + "09";

    private static String sharedReferenceBatch() {
        String child = "178183a30081825820" + CHILD_INPUT + "000180" + V4_REFERENCE + "a0f6";
        return "a50081825820" + PARENT_INPUT + "000180" + TWO_INPUT_FEE + V4_REFERENCE + child;
    }

    @Test
    void chargesTheSameV4ReferenceOncePerBodyAndFloorsTheCombinedTierPrice() {
        var params = EngineTestSupport.params(12);
        params.setMinFeeA(0);
        String single = "a40081825820" + PARENT_INPUT + "000180" + ONE_INPUT_FEE + V4_REFERENCE;
        String batch = sharedReferenceBatch();
        assertReferenceFee(batch, params, "ENGINE.LedgerStateUnavailable");
        params.setRefScriptCostStride(3);
        params.setRefScriptCostMultiplier(new BigDecimal("1.2"));
        // Four script bytes cost 3 * 15 + 18. Eight bytes cost floor(45 + 54 + 43.2).
        params.setMinFeeB(10_000_000 - 63);
        assertReferenceFee(single, params, "ENGINE.EraNotSupported");
        params.setMinFeeB(10_000_000 - 62);
        assertReferenceFee(single, params, "UTXO.FeeTooSmallUTxO");
        params.setMinFeeB(20_000_000 - 142);
        assertReferenceFee(batch, params, "ENGINE.EraNotSupported");
        params.setMinFeeB(20_000_000 - 141);
        assertReferenceFee(batch, params, "UTXO.FeeTooSmallUTxO");
    }

    @Test
    void checksTheEnactedReferenceLimitAcrossTheBatchBeforeChargingFees() {
        var params = EngineTestSupport.params(12);
        params.setMinFeeA(0);
        String single = "a40081825820" + PARENT_INPUT + "000180" + ONE_INPUT_FEE + V4_REFERENCE;
        String batch = sharedReferenceBatch();
        // At 4/3 the last byte costs exactly 20. Truncating to 1.333... loses one lovelace.
        var four = new ReferenceScriptParams(4, 3, BigInteger.valueOf(4), BigInteger.valueOf(3));
        params.setMinFeeB(10_000_000 - 65);
        assertReferenceFee(single, params, four, "ENGINE.EraNotSupported");
        params.setMinFeeB(10_000_000 - 64);
        assertReferenceFee(single, params, four, "UTXO.FeeTooSmallUTxO");
        assertReferenceFee(batch, params, four, "LEDGER.DijkstraTxRefScriptsSizeTooBig");
        assertReferenceFee(batch, params, new ReferenceScriptParams(7, 3, BigInteger.ONE, BigInteger.ONE),
                "LEDGER.DijkstraTxRefScriptsSizeTooBig");
        assertReferenceFee(batch, params, new ReferenceScriptParams(8, 3, BigInteger.ONE, BigInteger.ONE),
                "ENGINE.EraNotSupported");
    }

    private void assertReferenceFee(String body, ProtocolParams params, String expected) {
        assertReferenceFee(body, params, null, expected);
    }

    private void assertReferenceFee(String body, ProtocolParams params, ReferenceScriptParams reference, String expected) {
        var view = referenceView(params, reference);
        var result = new JavaLedgerValidationEngine(new StubEvaluator()).validate(new TxValidationRequest(
                HexFormat.of().parseHex("84" + body + "a10181" + FREE_SCRIPT + "f5f6"), view, EngineTestSupport.env(12),
                TxValidationRequest.Rule.LEDGER, TxValidationRequest.Origin.SYNC, null));
        assertThat(EngineTestSupport.names(result)).as("%s", result).containsExactly(expected);
    }

    @Test
    void selectionAndSyncChargeTheSameV4ReferenceForBothMembers() {
        var params = EngineTestSupport.params(12);
        var view = referenceView(params, new ReferenceScriptParams(8, 3, BigInteger.ONE, BigInteger.ONE));
        String signed = sharedReferenceBatch() + "a10181" + FREE_SCRIPT;
        var env = EngineTestSupport.env(12);
        var engine = new JavaLedgerValidationEngine(new StubEvaluator());
        engine.enableDijkstraAdmission();
        engine.enableDijkstraBlockSelection();
        var wire = HexFormat.of().parseHex("83" + signed + "f6");
        var candidate = new TxValidationRequest(wire, view, env, TxValidationRequest.Rule.LEDGER,
                TxValidationRequest.Origin.BLOCK_BUILD, null);
        var blockTx = HexFormat.of().parseHex("84" + signed + "f5f6");
        var selected = (TxValidationOutcome.Valid) engine.validate(candidate);
        var synced = (TxValidationOutcome.Valid) engine.validate(TxValidationRequest.dijkstraSync(blockTx, view, env));
        assertThat(selected.dijkstra().referenceScriptBytes()).isEqualTo(8)
                .isEqualTo(synced.dijkstra().referenceScriptBytes());
        for (var origin : List.of(TxValidationRequest.Origin.LOCAL, TxValidationRequest.Origin.PEER)) {
            var request = new TxValidationRequest(wire, view, env, TxValidationRequest.Rule.MEMPOOL, origin, null);
            var admission = (TxValidationOutcome.Valid) engine.validate(request);
            assertThat(admission.dijkstra()).isNull();
            assertThatThrownBy(() -> new TxValidationOutcome.Valid(selected.effects(), admission.validated(),
                    false, selected.dijkstra())).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private LedgerView referenceView(ProtocolParams params, ReferenceScriptParams reference) {
        var output = MutationWorld.output(MutationWorld.scriptAddress(), BigInteger.TEN);
        output.setScriptRef(HexFormat.of().parseHex("82044401020304"));
        var builder = MutationWorld.builder(params).utxo("11".repeat(32), 9, output)
                .utxo(PARENT_INPUT, 0, nativeInput(false)).utxo(CHILD_INPUT, 0, nativeInput(false));
        if (reference != null) builder.referenceScripts(reference);
        return builder.build();
    }

    private static String witness(String body) {
        return witness(body, TestKey.DEV_42);
    }

    private static String witness(String body, TestKey key) {
        var hex = HexFormat.of();
        var id = Blake2bUtil.blake2bHash256(hex.parseHex(body));
        var signature = CryptoConfiguration.INSTANCE.getSigningProvider().sign(id, key.secretKey().getBytes());
        return "a10081825820" + hex.formatHex(key.verificationKey()) + "5840" + hex.formatHex(signature);
    }

    private void assertSignedWithRedeemer(String body, String redeemerMap, String... expected) {
        assertSigned(body, withSignature(body, redeemerMap), expected);
    }

    private static String withSignature(String body, String witnesses) {
        int fields = Integer.parseInt(witnesses.substring(1, 2), 16);
        return "a" + (fields + 1) + witness(body).substring(2) + witnesses.substring(2);
    }

    private void assertKeySigned(String body, String... expected) {
        assertSigned(body, witness(body), expected);
    }

    private void assertGuardrailSigned(String body) {
        assertPv12(body, "ENGINE.EraNotSupported", FREE_HASH, "a2" + witness(body).substring(2) + "0181" + FREE_SCRIPT);
    }

    private void assertSigned(String body, String witnesses, String... expected) {
        assertPv12Failures(body, null, witnesses, true, EngineTestSupport.params(12), "f6", expected);
    }

    private void assertPv12(String body, String expected) {
        assertPv12(body, expected, null);
    }

    private void assertPv12(String body, String expected, String guardrail) {
        assertPv12(body, expected, guardrail, "a0");
    }

    private void assertPv12(String body, String expected, String guardrail, String witnesses) {
        assertPv12(body, expected, guardrail, witnesses, true);
    }

    private void assertPv12(String body, String expected, String guardrail, String witnesses, boolean valid) {
        assertPv12(body, expected, guardrail, witnesses, valid, EngineTestSupport.params(12));
    }

    private void assertPv12(String body, String expected, String guardrail, String witnesses, boolean valid,
                            ProtocolParams params) {
        assertPv12(body, expected, guardrail, witnesses, valid, params, "f6");
    }

    private static AccountState funded(CredentialKey key) {
        return AccountState.registered(key, MutationWorld.KEY_DEPOSIT).withRewardBalance(BigInteger.valueOf(10_000_000));
    }

    private void assertPv12(String body, String expected, String guardrail, String witnesses, boolean valid,
                            ProtocolParams params, String auxiliary) {
        assertPv12Failures(body, guardrail, witnesses, valid, params, auxiliary, expected);
    }

    private void assertPv12Failures(String body, boolean valid, String... expected) {
        assertPv12Failures(body, null, "a0", valid, EngineTestSupport.params(12), "f6", expected);
    }

    private void assertPv12Failures(String body, String guardrail, String witnesses, boolean valid,
                                    ProtocolParams params, String auxiliary, String... expected) {
        params.setProtocolMinorVer(0);
        params.setRefScriptCostStride(25_600);
        params.setRefScriptCostMultiplier(new BigDecimal("1.2"));
        var bytes = HexFormat.of().parseHex("84" + body + witnesses + (valid ? "f5" : "f4") + auxiliary);
        var result = new JavaLedgerValidationEngine(new StubEvaluator()).validate(new TxValidationRequest(bytes,
                MutationWorld.builder(params).guardrailScriptHash(guardrail)
                        .account(funded(CredentialKey.key("00".repeat(28))))
                        .account(funded(CredentialKey.key("42".repeat(28))))
                        .drep(new DRepState(CredentialKey.script(FREE_HASH), MutationWorld.DREP_DEPOSIT, MutationWorld.DREP_EXPIRY))
                        .committeeMember(new CommitteeMemberState(MutationWorld.credentialKey(TestKey.DEV_CC),
                                CredentialKey.script(FREE_HASH), false, MutationWorld.COMMITTEE_TERM))
                        .account(funded(MutationWorld.credentialKey(TestKey.DEV_42)))
                        .account(funded(CredentialKey.script(FREE_HASH)))
                        .account(funded(CredentialKey.script(nativeHash("820180"))))
                        .account(funded(CredentialKey.script(nativeHash("8200581c" + TestKey.DEV_42.keyHash()))))
                        .utxo(PARENT_INPUT, 0, nativeInput(true)).utxo(CHILD_INPUT, 0, nativeInput(true))
                        .utxo(V4_INPUT, 0, v4Input()).utxo(V4_CHILD_INPUT, 0, v4Input())
                        .build(), EngineTestSupport.env(12),
                TxValidationRequest.Rule.LEDGER, TxValidationRequest.Origin.SYNC, null));
        assertThat(EngineTestSupport.names(result)).as("%s", result).containsExactly(expected);
    }

    @Test
    void isDiscoveredAndTheFormerJavaIdIsRefused() {
        LedgerValidationEngines engines = LedgerValidationEngines.discover(getClass().getClassLoader());
        assertThat(engines.available()).contains("java-julc", "java-scalus").doesNotContain("java");
        assertThatThrownBy(() -> engines.factory("java")).hasMessageContaining("Unknown validation engine 'java'")
                .hasMessageContaining("java-julc").hasMessageContaining("java-scalus");
    }

    @Test
    void createsTheEngineWithoutAnOptIn() {
        LedgerValidationEngine engine = new JavaJulcEngineFactory().create(context(null, new StubEvaluator()));
        assertThat(engine.name()).isEqualTo("java-julc");
        assertThat(engine).isInstanceOf(JavaLedgerValidationEngine.class);
    }

    @Test
    void refusesProtocolVersionsOutsideConwayNineToEleven() {
        byte[] cbor = EngineTestSupport.build(MutationWorld.simpleSpec()).cbor();
        for (int major : new int[]{9, 10, 11}) {
            var outcome = new JavaLedgerValidationEngine(new StubEvaluator()).validate(new TxValidationRequest(cbor,
                    MutationWorld.builder(EngineTestSupport.params(major)).build(), EngineTestSupport.env(major),
                    TxValidationRequest.Rule.LEDGER, TxValidationRequest.Origin.SYNC, null));
            assertThat(EngineTestSupport.names(outcome)).as("PV %d", major).containsExactly("Valid");
        }
        for (int major : new int[]{8, 12}) {
            var outcome = new JavaLedgerValidationEngine(new StubEvaluator()).validate(new TxValidationRequest(cbor,
                    MutationWorld.builder(EngineTestSupport.params(major)).build(), EngineTestSupport.env(major),
                    TxValidationRequest.Rule.LEDGER, TxValidationRequest.Origin.SYNC, null));
            assertThat(EngineTestSupport.names(outcome)).as("PV %d", major).containsExactly("ENGINE.EraNotSupported");
        }
    }

    /**
     * ADR-056 Phase 7c: engine {@code java-julc} runs Plutus on the julc evaluator and stops startup without it; engine
     * {@code java-scalus} runs the same rules on the node's Scalus evaluator.
     */
    @Test
    void javaJulcUsesTheJulcEvaluatorAndJavaScalusTheScalusOne() {
        StubEvaluator scalus = new StubEvaluator();
        StubEvaluator julc = new StubEvaluator();
        LedgerValidationEngines engines = LedgerValidationEngines.discover(getClass().getClassLoader());

        var javaJulc = (JavaLedgerValidationEngine) engines.factory("java-julc").create(context(scalus, julc));
        assertThat(javaJulc.name()).isEqualTo("java-julc");
        assertThat(javaJulc.evaluator()).isSameAs(julc);
        assertThatThrownBy(() -> engines.factory("java-julc").create(context(scalus, null)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("julc phase-2 evaluator");

        var javaScalus = (JavaLedgerValidationEngine) engines.factory("java-scalus").create(context(scalus, julc));
        assertThat(javaScalus.name()).isEqualTo("java-scalus");
        assertThat(javaScalus.evaluator()).isSameAs(scalus);
        assertThat(javaScalus.withConstants(ConwayLedgerConstants.HASKELL).name()).isEqualTo("java-scalus");
    }

    @Test
    void undecodableBytesAreADecodingFailure() {
        var outcome = EngineTestSupport.validate(new StubEvaluator(), new byte[]{(byte) 0x84, 0x01});
        assertThat(EngineTestSupport.names(outcome)).containsExactly("ENGINE.DecodingFailure");
    }

    private static EngineContext context(ScriptPhaseEvaluator scalus, ScriptPhaseEvaluator julc) {
        return new EngineContext() {
            @Override
            public Supplier<NetworkParameters> network() {
                return () -> null;
            }

            @Override
            public EpochProtocolParamsSupplier protocolParams() {
                return slot -> null;
            }

            @Override
            public SlotConfigSupplier slotConfig() {
                return () -> null;
            }

            @Override
            public LongSupplier currentSlot() {
                return () -> -1;
            }

            @Override
            public ScriptPhaseEvaluator scriptPhaseEvaluator() {
                return scalus;
            }

            @Override
            public ScriptPhaseEvaluator julcScriptPhaseEvaluator() {
                return julc;
            }
        };
    }
}
