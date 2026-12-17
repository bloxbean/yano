package org.yanoproject.runtime.ledger.canonical;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import com.bloxbean.cardano.yaci.core.model.governance.actions.GovAction;
import com.bloxbean.cardano.yaci.core.model.governance.actions.InfoAction;
import com.bloxbean.cardano.yaci.core.model.governance.actions.ParameterChangeAction;
import com.bloxbean.cardano.yaci.core.model.serializers.governance.GovActionSerializer;
import com.bloxbean.cardano.yaci.core.types.NonNegativeInterval;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.governance.GovernanceAnchor;
import org.yanoproject.ledger.rules.shadow.ViewReadCodec;
import org.yanoproject.ledger.rules.view.Lookup;
import org.yanoproject.ledger.rules.view.RecordingLedgerView;
import org.yanoproject.ledger.rules.view.model.ProposalState;
import org.yanoproject.ledgerstate.governance.GovernanceSnapshotReader.StoredProposal;
import org.yanoproject.ledgerstate.governance.model.GovActionRecord;

import java.math.BigInteger;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-057 Phase B deviation 4 / ADR-056 step 1d: the canonical view reads a pending ParameterChange's
 * {@code protocol_param_update} keys from the stored action bytes (yaci's re-serialisation), including the
 * Conway keys CCL cannot represent.
 */
class CanonicalParamUpdateKeysTest {

    private static final String TX = "aa".repeat(32);

    @Test
    void activeProposalsUseEffectOrderWithinOneDijkstraSlot() throws Exception {
        String hex = "8106";
        byte[] bytes = HexUtil.decodeHexString(hex);
        var unordered = List.of(2, 1).stream().map(i -> {
            var record = new GovActionRecord(BigInteger.ONE, "e0" + "11".repeat(28), 10, 16,
                    GovActionType.INFO_ACTION, null, null, new InfoAction(), 1234L, i, Era.Dijkstra, hex, null);
            return new StoredProposal(i == 1 ? TX : "00".repeat(32), 0, record, bytes);
        }).toList();
        var proposals = CanonicalLedgerView.activeProposals(unordered).require("proposals");
        assertThat(proposals).extracting(p -> p.id().txHashHex()).containsExactly(TX, "00".repeat(32));
    }

    @Test
    void dijkstraProposalRetainsItsSubmissionEraAndOriginalBytesThroughShadowReplay() throws Exception {
        String hex = "8400f6a3182218011826f6183503f6";
        byte[] bytes = HexUtil.decodeHexString(hex);
        var record = new GovActionRecord(BigInteger.ONE, "e0" + "11".repeat(28), 10, 16,
                GovActionType.PARAMETER_CHANGE_ACTION, null, null,
                GovActionSerializer.INSTANCE.deserialize(bytes, Era.Dijkstra), 1234L, 2, Era.Dijkstra, hex,
                new GovernanceAnchor("https://example.org/proposal", "12".repeat(32)));
        var state = CanonicalLedgerView.toProposalState(new StoredProposal(TX, 0, record, bytes));
        var read = new RecordingLedgerView.Read(RecordingLedgerView.PROPOSAL, TX + "#0", Lookup.present(state));
        var encoded = ViewReadCodec.encode(read);
        var replay = ViewReadCodec.decode(encoded);
        var decoded = (ProposalState) replay.result().require("proposal");
        assertThat(decoded.anchor()).isEqualTo(record.anchor());
        assertThat(decoded.withParamUpdateKeys(Set.of(38)).anchor()).isEqualTo(record.anchor());
        assertThat(decoded.originalActionHex()).isEqualTo(hex);
        assertThat(decoded.sourceEra()).isEqualTo(Era.Dijkstra);
        assertThat(decoded.paramUpdateKeys()).containsExactlyInAnyOrder(34, 38, 53);
        assertThat(decoded.anyInSecurityGroup()).isTrue();
        assertThat(decoded.withParamUpdateKeys(Set.of(38, 39)).anyInSecurityGroup()).isFalse();
        for (int key = 34; key <= 56; key++) {
            assertThat(decoded.withParamUpdateKeys(Set.of(key)).anyInSecurityGroup())
                    .as("parameter %s", key).isEqualTo(key != 38 && key != 39);
        }
        var update = ((com.bloxbean.cardano.client.transaction.spec.governance.actions.ParameterChangeAction)
                decoded.action()).getProtocolParamUpdate();
        assertThat(update.getMaxRefScriptSizePerBlock()).isEqualTo(1L);
        assertThat(update.getMaxPledgeLeverage()).isEmpty();
        assertThat(ViewReadCodec.encode(replay)).isEqualTo(encoded);
    }

    @Test
    void conwaySecurityGroupKeysSurviveYacisReserialisation() throws Exception {
        ParameterChangeAction action = new ParameterChangeAction(null, ProtocolParamUpdate.builder()
                .govActionDeposit(BigInteger.valueOf(100_000_000_000L))               // key 30
                .minFeeRefScriptCostPerByte(new NonNegativeInterval(BigInteger.valueOf(15), BigInteger.ONE)) // key 33
                .build(), null);
        StoredProposal stored = stored(action, GovActionType.PARAMETER_CHANGE_ACTION);

        assertThat(CanonicalLedgerView.paramUpdateKeys(stored)).containsExactlyInAnyOrder(30, 33);
        ProposalState state = CanonicalLedgerView.toProposalState(stored);
        assertThat(state.paramUpdateKeys()).containsExactlyInAnyOrder(30, 33);
        assertThat(state.anyInSecurityGroup()).isTrue();
    }

    @Test
    void nonSecurityKeysAreNotInTheSecurityGroup() throws Exception {
        ParameterChangeAction action = new ParameterChangeAction(null, ProtocolParamUpdate.builder()
                .govActionLifetime(12)                                                  // key 29
                .drepDeposit(BigInteger.valueOf(500_000_000L))                          // key 31
                .build(), null);
        ProposalState state = CanonicalLedgerView.toProposalState(stored(action,
                GovActionType.PARAMETER_CHANGE_ACTION));

        assertThat(state.paramUpdateKeys()).isEqualTo(Set.of(29, 31));
        assertThat(state.anyInSecurityGroup()).isFalse();
    }

    @Test
    void otherActionsAndMissingPayloadsCarryNoKeys() throws Exception {
        assertThat(CanonicalLedgerView.paramUpdateKeys(stored(new InfoAction(), GovActionType.INFO_ACTION)))
                .isNull();
        StoredProposal noPayload = new StoredProposal(TX, 1, record(GovActionType.PARAMETER_CHANGE_ACTION, null),
                null);
        assertThat(CanonicalLedgerView.paramUpdateKeys(noPayload)).isNull();
        assertThat(CanonicalLedgerView.toProposalState(noPayload).anyInSecurityGroup()).isNull();
    }

    private static StoredProposal stored(GovAction action,
                                         GovActionType type) {
        byte[] cbor = GovActionSerializer.INSTANCE.serialize(action);
        return new StoredProposal(TX, 0, record(type, action), cbor);
    }

    private static GovActionRecord record(GovActionType type,
                                          GovAction action) {
        return new GovActionRecord(BigInteger.valueOf(100_000_000_000L), "e0" + "11".repeat(28), 10, 16, type, null,
                null, action, 1234L);
    }
}
