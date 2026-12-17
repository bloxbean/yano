package org.yanoproject.ledger.conformance.blueprint;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.ledger.rules.effects.LedgerChange;
import org.yanoproject.ledger.rules.effects.TxEffects;
import org.yanoproject.ledger.rules.fixtures.blueprint.NewEpochStateDecoder;
import org.yanoproject.ledger.rules.view.LedgerView;
import org.yanoproject.ledger.rules.view.Lookup;
import org.yanoproject.ledger.rules.view.model.AccountState;
import org.yanoproject.ledger.rules.view.model.CommitteeMemberState;
import org.yanoproject.ledger.rules.view.model.CredentialKey;
import org.yanoproject.ledger.rules.view.model.DRepState;
import org.yanoproject.ledger.rules.view.model.DRepTarget;
import org.yanoproject.ledger.rules.view.model.GovActionId;
import org.yanoproject.ledger.rules.view.model.PoolId;
import org.yanoproject.ledger.rules.view.model.PoolKeys;
import org.yanoproject.ledger.rules.view.model.PoolState;
import org.yanoproject.ledger.rules.view.model.ProposalState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Compares the state the harness reached (the initial state plus every applied transaction's {@code TxEffects} in an
 * {@code OverlayLedgerView}) with the vector's final {@code NewEpochState}, for vectors that stay in one epoch: then the
 * only changes between the two states are the transactions', so every difference is a difference in the effects the
 * Java side derives ({@code TxEffectsDeriver}, {@code OverlayLedgerView}) from what Haskell applied.
 *
 * <p>Compared: every unspent output (presence and the whole output), every account (deposit, reward balance, pool and
 * DRep delegation), pool (deposit, VRF key, pending retirement, staged re-registration), DRep (deposit, expiry), the
 * committee state (hot keys, resignations, terms) and the proposals (ids in order, epochs, deposit, type, parent).
 * Keys come from both sides: the final state's, the initial state's and every key an applied transaction touched.</p>
 *
 * <p>The Dijkstra replay also checks inline datum bytes, proposal action bytes, return accounts, changed parameter keys
 * and active and pending pool terms, plus proposal and DRep anchors.
 * It compares pool and DRep delegator sets with the resulting accounts.
 * Its caller checks votes and pot deltas separately.
 * <p>Outside this comparison are Conway anchors, the committee threshold,
 * the constitution anchor, the deposit, fee and donation totals, the stake distribution and snapshots (the Java rules
 * do not read these, and the view model does not hold them), and the treasury, the enacted roots and the dormant-epoch
 * count (the rules read them, but only an epoch boundary changes them, and a compared vector crosses none).</p>
 */
final class FinalStateCheck {

    /** The keys the harness touched: the initial state's and those of every applied transaction. */
    static final class Touched {
        final Set<Outpoint> utxo = new LinkedHashSet<>();
        final Set<CredentialKey> accounts = new LinkedHashSet<>();
        final Set<PoolId> pools = new LinkedHashSet<>();
        final Set<CredentialKey> dreps = new LinkedHashSet<>();

        void add(NewEpochStateDecoder.Keys keys) {
            utxo.addAll(keys.utxo());
            accounts.addAll(keys.accounts());
            pools.addAll(keys.pools());
            dreps.addAll(keys.dreps());
        }

        void add(TxEffects effects) {
            utxo.addAll(effects.consumed());
            effects.produced().forEach(e -> utxo.add(e.outpoint()));
            for (LedgerChange change : effects.changes()) {
                switch (change) {
                    case LedgerChange.AccountRegistered c -> accounts.add(c.credential());
                    case LedgerChange.AccountUnregistered c -> accounts.add(c.credential());
                    case LedgerChange.StakeDelegated c -> accounts.add(c.credential());
                    case LedgerChange.VoteDelegated c -> accounts.add(c.credential());
                    case LedgerChange.RewardWithdrawn c -> accounts.add(c.credential());
                    case LedgerChange.AccountBalanceDelta c -> accounts.add(c.credential());
                    case LedgerChange.PoolRegistered c -> pools.add(c.pool());
                    case LedgerChange.PoolReregistered c -> pools.add(c.pool());
                    case LedgerChange.PoolRetirementScheduled c -> pools.add(c.pool());
                    case LedgerChange.DRepRegistered c -> dreps.add(c.credential());
                    case LedgerChange.DRepUpdated c -> dreps.add(c.credential());
                    case LedgerChange.DRepUnregistered c -> dreps.add(c.credential());
                    case LedgerChange.DRepActivityUpdated c -> dreps.add(c.credential());
                    default -> {
                    }
                }
            }
        }
    }

    private static final int MAX_REPORTED = 5;

    private FinalStateCheck() {
    }

    /** @return the differences between Haskell's final state and the harness's (empty when they agree) */
    static List<String> compare(NewEpochStateDecoder.Decoded expected, LedgerView actual, Touched touched, Era era) {
        LedgerView haskell = expected.view();
        List<String> diffs = new ArrayList<>();
        Set<Outpoint> utxo = union(expected.keys().utxo(), touched.utxo);
        for (Outpoint op : utxo) {
            compare(diffs, "utxo " + op.txHash() + "#" + op.index(), haskell.utxo(op), actual.utxo(op),
                    // UtxoEntry equality also checks the original inline datum bytes.
                    entry -> era == Era.Dijkstra ? entry : entry.output());
        }
        var accounts = union(expected.keys().accounts(), touched.accounts);
        if (era == Era.Dijkstra) {
            accounts.addAll(expected.poolDelegations().keySet());
            accounts.addAll(expected.drepDelegations().keySet());
        }
        for (CredentialKey c : accounts) {
            var account = actual.account(c);
            compare(diffs, "account " + c, haskell.account(c), account, Function.identity());
            if (era == Era.Dijkstra) {
                compare(diffs, "pool delegator " + c, Lookup.ofNullable(expected.poolDelegations().get(c)),
                        account.map(AccountState::delegatedPool), Function.identity());
                compare(diffs, "DRep delegator " + c, Lookup.ofNullable(expected.drepDelegations().get(c)),
                        account.map(AccountState::drepDelegation).map(DRepTarget::credential), Function.identity());
            }
        }
        for (PoolId p : union(expected.keys().pools(), touched.pools)) {
            compare(diffs, "pool " + p, haskell.pool(p), actual.pool(p), pool -> poolSummary(pool, era == Era.Dijkstra));
        }
        for (CredentialKey d : union(expected.keys().dreps(), touched.dreps)) {
            compare(diffs, "drep " + d, haskell.drep(d), actual.drep(d), Function.identity());
        }
        Set<CommitteeMemberState> committeeHaskell = new HashSet<>(haskell.committeeMembers().require("committee"));
        Set<CommitteeMemberState> committeeActual = new HashSet<>(actual.committeeMembers().require("committee"));
        if (!committeeHaskell.equals(committeeActual)) {
            diffs.add("committee: Haskell " + committeeHaskell + ", harness " + committeeActual);
        }
        List<GovActionId> proposalsHaskell = expected.keys().proposals();
        List<GovActionId> proposalsActual = actual.activeProposals().require("proposals").stream()
                .map(ProposalState::id).toList();
        if (!proposalsHaskell.equals(proposalsActual)) {
            diffs.add("proposals: Haskell " + proposalsHaskell + ", harness " + proposalsActual);
        } else {
            for (GovActionId id : proposalsHaskell) {
                compare(diffs, "proposal " + id, haskell.proposal(id), actual.proposal(id),
                        FinalStateCheck::proposalSummary);
            }
        }
        return diffs.size() <= MAX_REPORTED ? diffs
                : List.copyOf(concat(diffs.subList(0, MAX_REPORTED), "… " + (diffs.size() - MAX_REPORTED) + " more"));
    }

    private static <T> void compare(List<String> diffs, String what, Lookup<T> haskell, Lookup<T> actual,
                                    Function<? super T, ?> summary) {
        Object h = haskell.orElseThrowUnavailable().map(summary).orElse(null);
        Object a = actual.orElseThrowUnavailable().map(summary).orElse(null);
        if (!Objects.equals(h, a)) {
            diffs.add(what + ": Haskell " + (h == null ? "absent" : h) + ", harness " + (a == null ? "absent" : a));
        }
    }

    // W49 retains the active BLS key but discards its registration proof. PoolKeys covers
    // the VRF and BLS keys. The remaining fields should survive registration and promotion.
    static List<?> poolTerms(PoolRegistration params) {
        if (params == null) return List.of();
        return Arrays.asList(params.getPledge(), params.getCost(), params.getMargin(), params.getRewardAccount(),
                params.getPoolOwners(), params.getRelays(), params.getPoolMetadataUrl(), params.getPoolMetadataHash());
    }

    private static Object poolSummary(PoolState p, boolean dijkstra) {
        var summary = List.of(p.deposit(), PoolKeys.from(p, null), String.valueOf(p.retiringEpoch()),
                p.futureParams() != null ? "future params" : "no future params");
        return dijkstra ? List.of(summary, poolTerms(p.params()), poolTerms(p.futureParams())) : summary;
    }

    private static Object proposalSummary(ProposalState p) {
        var summary = List.of(p.type(), p.proposedEpoch(), p.expiresAfterEpoch(), p.deposit(),
                String.valueOf(p.prevActionId()));
        return p.sourceEra() == Era.Dijkstra
                ? List.of(summary, p.returnAddress(), Optional.ofNullable(p.paramUpdateKeys()), p.originalActionHex(),
                        Optional.ofNullable(p.anchor()))
                : summary;
    }

    private static <T> Set<T> union(Set<T> a, Set<T> b) {
        Set<T> all = new LinkedHashSet<>(a);
        all.addAll(b);
        return all;
    }

    private static List<String> concat(List<String> list, String last) {
        List<String> result = new ArrayList<>(list);
        result.add(last);
        return result;
    }
}
