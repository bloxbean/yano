package org.yanoproject.ledger.rules.fixtures.blueprint;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.CertKind;
import com.bloxbean.cardano.client.transaction.raw.RawCertificate;
import com.bloxbean.cardano.client.transaction.raw.RawProposal;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.cert.BlsKey;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.transaction.spec.governance.ProposalProcedure;
import com.bloxbean.cardano.client.transaction.spec.governance.Vote;
import com.bloxbean.cardano.client.transaction.spec.governance.actions.GovAction;
import com.bloxbean.cardano.client.transaction.spec.governance.actions.HardForkInitiationAction;
import com.bloxbean.cardano.client.transaction.spec.governance.actions.NewConstitution;
import com.bloxbean.cardano.client.transaction.spec.governance.actions.NoConfidence;
import com.bloxbean.cardano.client.transaction.spec.governance.actions.ParameterChangeAction;
import com.bloxbean.cardano.client.transaction.spec.governance.actions.UpdateCommittee;
import com.bloxbean.cardano.client.util.HexUtil;

import org.yanoproject.api.governance.GovernanceAnchor;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.ledger.rules.fixtures.blueprint.DijkstraLedgerDecoder.Input;
import org.yanoproject.ledger.rules.fixtures.amaru.AmaruScenarioLoader;
import org.yanoproject.ledger.rules.util.ProposalParamUpdateKeys;
import org.yanoproject.ledger.rules.view.InMemoryLedgerView;
import org.yanoproject.ledger.rules.view.model.AccountState;
import org.yanoproject.ledger.rules.view.model.CommitteeMemberState;
import org.yanoproject.ledger.rules.view.model.CredentialKey;
import org.yanoproject.ledger.rules.view.model.CredentialType;
import org.yanoproject.ledger.rules.view.model.DRepState;
import org.yanoproject.ledger.rules.view.model.DRepTarget;
import org.yanoproject.ledger.rules.view.model.EnactedRoots;
import org.yanoproject.ledger.rules.view.model.GovActionId;
import org.yanoproject.ledger.rules.view.model.Outpoints;
import org.yanoproject.ledger.rules.view.model.PoolId;
import org.yanoproject.ledger.rules.view.model.PoolState;
import org.yanoproject.ledger.rules.view.model.ProposalState;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;
import org.yanoproject.ledger.rules.view.model.Voter;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Decodes a Conway {@code NewEpochState} (as dumped into the cardano-blueprint ledger conformance vectors) into an
 * {@link InMemoryLedgerView} with everything the Java rules read (ADR-056 §8, Phase 7b).
 *
 * <p><b>Ground truth.</b> The {@code EncCBOR} instances of cardano-ledger. The vectors were produced by a ledger from
 * before cardano-ledger {@code 38c76760b} (2025-07-18, the {@code Accounts} refactor), so the certificate state uses
 * the {@code UMap} and the four-map {@code PState} of that time; the decoder reads that layout and, for the
 * account map, also the later one (a map of {@code ConwayAccountState}, ADR-056's pin {@code f649f975}). Every other
 * part has the same encoding at both revisions:</p>
 * <pre>
 * NewEpochState    = [epoch, blocksMadePrev, blocksMadeCur, EpochState, pulsingRewUpdate, poolDistr, stashedAVVM]
 * EpochState       = [[treasury, reserves], LedgerState, snapshots, nonMyopic]
 * LedgerState      = [ConwayCertState, UTxOState]                       (Shelley/LedgerState/Types.hs)
 * ConwayCertState  = [VState, PState, DState]                           (Conway/State/CertState.hs)
 * VState           = [{DRep cred => DRepState}, {cold => CommitteeAuthorization}, numDormantEpochs]
 * DRepState        = [expiry, StrictMaybe anchor, deposit, delegators]  (DRep.hs)
 * CommitteeAuthorization = [0, hot credential] / [1, StrictMaybe anchor]
 * PState           = [{pool => PoolParams}, {pool => future PoolParams}, {pool => retiring epoch}, {pool => deposit}]
 * DState           = [UMap, futureGenDelegs, genDelegs, InstantaneousRewards]
 * UMap             = [{stake cred => UMElem}, {ptr => stake cred}]      (UMap.hs)
 * UMElem           = [StrictMaybe [reward, deposit], ptrs, StrictMaybe pool, StrictMaybe DRep]
 * UTxOState        = [{TxIn => TxOut}, deposited, fees, ConwayGovState, instantStake, donation]
 * ConwayGovState   = [Proposals, StrictMaybe Committee, Constitution, curPParams, prevPParams, futurePParams,
 *                     drepPulsingState]                                 (Conway/Governance.hs)
 * Proposals        = [[4 x StrictMaybe GovActionId roots], [GovActionState]]
 * GovActionState   = [id, ccVotes, drepVotes, spoVotes, ProposalProcedure, proposedIn, expiresAfter]
 * Committee        = [{cold => expiry epoch}, threshold]
 * Constitution     = [anchor, guardrail script hash / null]
 * </pre>
 * <p>StrictMaybe is {@code []} or {@code [x]}. The blueprint vectors store each protocol-parameter record by its
 * hash (a 32-byte string resolved through {@code pparams/}); an inline record is decoded as well.</p>
 *
 * <p><b>Fail closed.</b> A part the decoder cannot read (a MemPack-encoded UTxO entry, a later {@code PState}
 * layout, a missing parameter record, a malformed item) is reported in {@link Decoded#unsupported()} and the view is
 * not built, so the caller skips the vector with the reason instead of validating against a guessed state. Parts the
 * rules never read (blocks made, snapshots, the reward pulser, the stake distribution, the DRep pulser, the MIR pots)
 * are skipped by their item boundaries without inspection.</p>
 */
public final class NewEpochStateDecoder {

    /**
     * The decoded state.
     *
     * @param view        the ledger view; {@code null} when {@link #unsupported()} is not empty
     * @param params      the current protocol parameters, or {@code null} when they could not be decoded
     * @param epoch       the state's epoch ({@code nesEL})
     * @param populated   per decoded part, its number of entries (only non-empty parts), e.g. {@code utxo=1}
     * @param unsupported why a part could not be decoded (empty when the view was built)
     * @param keys        the keys of the decoded state (for comparing a whole state with another view)
     * @param poolDelegations stake credentials indexed from W49 pools' delegator sets
     * @param drepDelegations stake credentials indexed from W49 registered DReps' delegator sets
     * @param votes       choices by action and voter, including existing choices that a new vote may replace
     * @param notes       approximations the decoder made in parts the transaction rules do not read (a rounded
     *                    voting threshold, see {@link ConwayPParamsDecoder})
     */
    public record Decoded(InMemoryLedgerView view, ProtocolParams params, long epoch, Map<String, Integer> populated,
                          List<String> unsupported, Keys keys, List<String> notes, Map<Ballot, Vote> votes,
                          Map<CredentialKey, PoolId> poolDelegations, Map<CredentialKey, CredentialKey> drepDelegations) {
        public Decoded {
            populated = Collections.unmodifiableMap(new LinkedHashMap<>(populated));
            unsupported = List.copyOf(unsupported);
            notes = List.copyOf(notes);
            votes = Map.copyOf(votes);
            poolDelegations = Map.copyOf(poolDelegations);
            drepDelegations = Map.copyOf(drepDelegations);
        }

        public boolean ok() {
            return unsupported.isEmpty();
        }
    }

    public record Ballot(GovActionId action, Voter voter) {}

    /**
     * The keys of a decoded state, in state order: what an {@link InMemoryLedgerView} can look up but not enumerate.
     *
     * @param utxo      the unspent outputs
     * @param accounts  the registered stake credentials
     * @param pools     the registered pools
     * @param dreps     the registered DReps
     * @param proposals the proposals in {@code Proposals}
     */
    public record Keys(Set<Outpoint> utxo, Set<CredentialKey> accounts, Set<PoolId> pools, Set<CredentialKey> dreps,
                       List<GovActionId> proposals) {
        public Keys {
            utxo = Collections.unmodifiableSet(new LinkedHashSet<>(utxo));
            accounts = Collections.unmodifiableSet(new LinkedHashSet<>(accounts));
            pools = Collections.unmodifiableSet(new LinkedHashSet<>(pools));
            dreps = Collections.unmodifiableSet(new LinkedHashSet<>(dreps));
            proposals = List.copyOf(proposals);
        }
    }

    private final Function<String, Optional<byte[]>> pparamsByHash;

    /** @param pparamsByHash resolves a protocol-parameter record from its hash (lowercase hex) */
    public NewEpochStateDecoder(Function<String, Optional<byte[]>> pparamsByHash) {
        this.pparamsByHash = Objects.requireNonNull(pparamsByHash, "pparamsByHash");
    }

    /** Decodes a {@code NewEpochState}; never throws for malformed input (see {@link Decoded#unsupported()}). */
    public Decoded decode(byte[] cbor) {
        return new Run(pparamsByHash).decode(cbor);
    }

    /** Portable UTxO captured at the start of an Imp block. */
    public static InMemoryLedgerView dijkstraUtxo(byte[] encoded) {
        var run = new Run(ignored -> Optional.empty());
        run.part("UTxO", encoded, run::utxo);
        if (!run.unsupported.isEmpty()) throw new IllegalArgumentException(String.join(", ", run.unsupported));
        return run.view.build();
    }

    /** Reuse the account decoder for NEWEPOCH without constructing a synthetic LedgerEnv. */
    public static Map<CredentialKey, AccountState> dijkstraAccounts(byte[] encoded) {
        var run = new Run(ignored -> Optional.empty());
        run.part("DState", encoded, run::dState);
        if (!run.unsupported.isEmpty()) throw new IllegalArgumentException(String.join(", ", run.unsupported));
        var view = run.view.build();
        var accounts = new LinkedHashMap<CredentialKey, AccountState>();
        for (var key : run.accountKeys) accounts.put(key, view.account(key).orElseThrowUnavailable().orElseThrow());
        return Map.copyOf(accounts);
    }

    /** The same PState projection for NEWEPOCH, which has no LedgerEnv. */
    public static Map<PoolId, PoolState> dijkstraPoolState(byte[] encoded) {
        var run = new Run(ignored -> Optional.empty());
        run.part("PState", encoded, run::dijkstraPools);
        if (!run.unsupported.isEmpty()) throw new IllegalArgumentException(String.join(", ", run.unsupported));
        var view = run.view.build();
        var pools = new LinkedHashMap<PoolId, PoolState>();
        for (var id : run.poolKeys) pools.put(id, view.pool(id).orElseThrowUnavailable().orElseThrow());
        return Map.copyOf(pools);
    }

    /** W49 keeps the Conway account, vote, proposal and committee representations. */
    static Decoded dijkstraView(Input input, byte[] certificates, byte[] governance, byte[] utxo) {
        var run = new Run(ignored -> Optional.empty());
        run.part("certificate state", certificates, r -> run.certState(r, Era.Dijkstra));
        run.part("governance state", governance, r -> {
            run.governanceFields(r);
            // The LEDGER environment supplies the parameters effective for this exact step.
            for (int i = 0; i < 4; i++) r.skip();
        });
        run.part("UTxO", utxo, run::utxo);
        run.params = input.params();
        run.epoch = input.env().currentEpoch();
        run.view.treasury(input.treasury()).referenceScripts(input.referenceScripts());
        var result = run.finish(Era.Dijkstra);
        if (!result.ok()) throw new IllegalArgumentException(String.join(", ", result.unsupported()));
        return result;
    }

    /** One decode: collects the builder, the counts and the failures. */
    private static final class Run {
        private final Function<String, Optional<byte[]>> pparamsByHash;
        private final InMemoryLedgerView.Builder view = InMemoryLedgerView.builder();
        private final Map<String, Integer> populated = new LinkedHashMap<>();
        private final List<String> unsupported = new ArrayList<>();
        private final List<String> notes = new ArrayList<>();
        private ProtocolParams params;
        private long epoch = -1;
        // Parts read in one place and joined in another.
        private final Map<CredentialKey, Long> committeeTerms = new LinkedHashMap<>();
        /** Cold credential → authorised hot credential, or {@code null} when the member resigned. */
        private final Map<CredentialKey, CredentialKey> committeeAuth = new LinkedHashMap<>();
        private final Map<CredentialKey, PoolId> poolDelegations = new LinkedHashMap<>();
        private final Map<CredentialKey, CredentialKey> drepDelegations = new LinkedHashMap<>();
        private final Map<Ballot, Vote> votes = new LinkedHashMap<>();
        private final List<ProposalCandidate> proposals = new ArrayList<>();
        private final Set<Outpoint> utxoKeys = new LinkedHashSet<>();
        private final Set<CredentialKey> accountKeys = new LinkedHashSet<>();
        private final Set<PoolId> poolKeys = new LinkedHashSet<>();
        private final Set<CredentialKey> drepKeys = new LinkedHashSet<>();

        Run(Function<String, Optional<byte[]>> pparamsByHash) {
            this.pparamsByHash = pparamsByHash;
        }

        Decoded decode(byte[] cbor) {
            try {
                CborReader r = new CborReader(cbor);
                r.readArray(7, "NewEpochState");
                epoch = r.readUint();
                r.skip(); // blocks made, previous epoch
                r.skip(); // blocks made, current epoch
                byte[] epochState = r.readRaw();
                r.skip(); // pulsing reward update: rewards reach accounts only at the boundary
                r.skip(); // pool distribution (stake), not read by the rules
                r.skip(); // stashed AVVM addresses (Shelley only)
                if (!r.atEnd()) {
                    unsupported.add("NewEpochState: trailing bytes");
                }
                epochState(epochState);
            } catch (RuntimeException e) {
                unsupported.add("NewEpochState: " + e.getMessage());
            }
            return finish(Era.Conway);
        }

        private Decoded finish(Era era) {
            if (params == null && unsupported.isEmpty()) {
                unsupported.add("protocol parameters: missing");
            }
            if (params != null) {
                view.protocolParams(params);
            }
            if (unsupported.isEmpty()) {
                joinCommittee();
                joinProposals(era);
            }
            return new Decoded(unsupported.isEmpty() ? view.build() : null, params, epoch, populated, unsupported,
                    new Keys(utxoKeys, accountKeys, poolKeys, drepKeys,
                            proposals.stream().map(ProposalCandidate::id).toList()), notes, votes, poolDelegations, drepDelegations);
        }

        private void epochState(byte[] bytes) {
            CborReader r = new CborReader(bytes);
            r.readArray(4, "EpochState");
            part("chain account state", r.readRaw(), this::accountState);
            r.readArray(2, "LedgerState");
            byte[] certState = r.readRaw();
            byte[] utxoState = r.readRaw();
            part("cert state", certState, reader -> certState(reader, Era.Conway));
            part("UTxO state", utxoState, this::utxoState);
            // snapshots and non-myopic member rewards follow; the rules read neither
        }

        /** Runs one part's decoder; a failure is recorded against the part, and the rest of the state is still read. */
        private void part(String name, byte[] bytes, Consumer<CborReader> decoder) {
            try {
                CborReader r = new CborReader(bytes);
                decoder.accept(r);
                if (!r.atEnd()) {
                    unsupported.add(name + ": trailing bytes at offset " + r.position());
                }
            } catch (RuntimeException e) {
                unsupported.add(name + ": " + e.getMessage());
            }
        }

        private void count(String part, int n) {
            if (n > 0) {
                populated.merge(part, n, Integer::sum);
            }
        }

        // ----------------------------------------------------------------------------------------- pots

        private void accountState(CborReader r) {
            r.readArray(2, "ChainAccountState");
            BigInteger treasury = r.readBigInteger();
            r.readBigInteger(); // reserves
            view.treasury(treasury);
            count("treasury", treasury.signum() != 0 ? 1 : 0);
        }

        // ----------------------------------------------------------------------------------- cert state

        private void certState(CborReader r, Era era) {
            r.readArray(3, "ConwayCertState");
            part("VState", r.readRaw(), votes -> vState(votes, era));
            part("PState", r.readRaw(), era == Era.Dijkstra ? this::dijkstraPools : this::pState);
            part("DState", r.readRaw(), this::dState);
        }

        // A stake credential may occur in only one set per delegation kind.
        private static <T> void delegators(CborReader r, T target, Map<CredentialKey, T> index) {
            long tag = r.readOptionalTag();
            if (tag != -1 && tag != 258) throw new IllegalArgumentException("Unexpected delegator set tag " + tag);
            long size = r.readArray();
            for (long i = 0; r.hasNext(size, i); i++) {
                var stake = credential(r);
                if (index.putIfAbsent(stake, target) != null)
                    throw new IllegalArgumentException("Duplicate delegator " + stake);
            }
        }

        private void vState(CborReader r, Era era) {
            r.readArray(3, "VState");
            long dreps = r.readMap();
            int n = 0;
            for (long i = 0; r.hasNext(dreps, i); i++, n++) {
                CredentialKey credential = credential(r);
                r.readArray(4, "DRepState");
                long expiry = r.readUint();
                GovernanceAnchor anchor = null;
                if (era == Era.Dijkstra) {
                    if (r.readStrictMaybeHeader()) anchor = anchor(r);
                } else r.skip();
                BigInteger deposit = r.readBigInteger();
                if (era == Era.Dijkstra) delegators(r, credential, drepDelegations);
                else r.skip();
                view.drep(new DRepState(credential, deposit, expiry, anchor));
                drepKeys.add(credential);
            }
            count("dreps", n);
            long committee = r.readMap();
            n = 0;
            for (long i = 0; r.hasNext(committee, i); i++, n++) {
                CredentialKey cold = credential(r);
                r.readArray(2, "CommitteeAuthorization");
                int kind = r.readInt();
                switch (kind) {
                    case 0 -> committeeAuth.put(cold, credential(r));
                    case 1 -> {
                        r.skip(); // StrictMaybe anchor
                        committeeAuth.put(cold, null);
                    }
                    default -> throw new IllegalArgumentException("CommitteeAuthorization: unknown tag " + kind);
                }
            }
            count("committee hot keys and resignations", n);
            long dormant = r.readUint();
            view.dormantEpochs(dormant);
            count("dormant epochs", dormant > 0 ? 1 : 0);
        }

        // W49 StakePoolState stores a reward credential and an active key with its registration epoch.
        // Reconstruct the registration fields for the existing CCL decoder. Only pending updates carry proofs.
        private void dijkstraPools(CborReader r) {
            r.readArray(5, "W49 PState");
            r.skip(); // VRF index, derived from active and pending parameters by the view
            Map<PoolId, PoolRegistration> params = new LinkedHashMap<>();
            Map<PoolId, BigInteger> deposits = new LinkedHashMap<>();
            long size = r.readMap();
            for (long i = 0; r.hasNext(size, i); i++) {
                var bytes = r.readBytes();
                var id = PoolId.of(bytes);
                r.readArray(11, "StakePoolState");
                var fields = new ByteArrayOutputStream();
                fields.writeBytes(new byte[]{(byte) 0x89, 0x58, 28});
                fields.writeBytes(bytes);
                fields.writeBytes(r.readRaw()); // VRF
                BlsKey key = null;
                if (r.readStrictMaybeHeader()) {
                    r.readArray(2, "registered BLS key");
                    key = new BlsKey(r.readBytes(), null);
                    r.readUint(); // registration epoch
                }
                for (int j = 0; j < 3; j++) fields.writeBytes(r.readRaw()); // pledge, cost, margin
                r.readArray(2, "reward credential");
                int kind = r.readInt();
                if (kind != 0 && kind != 1) throw new IllegalArgumentException("Unknown reward credential");
                fields.writeBytes(new byte[]{0x58, 29, (byte) (0xe0 | (kind << 4))}); // Imp is Testnet
                fields.writeBytes(r.readBytes());
                fields.writeBytes(r.readRaw()); // owners
                fields.writeBytes(r.readRaw()); // relays
                if (r.readStrictMaybeHeader()) fields.writeBytes(r.readRaw());
                else fields.write(0xf6);
                var pool = poolParams(fields.toByteArray(), false);
                pool.setBlsKey(key);
                params.put(id, pool);
                deposits.put(id, r.readBigInteger());
                delegators(r, id, poolDelegations);
            }
            var pending = poolParamsMap(r.readRaw(), "pending pools", true);
            var retiring = retirements(r.readRaw());
            r.skip(); // BLS index, derived from the same registrations
            addPools(params, pending, retiring, deposits);
        }

        private void pState(CborReader r) {
            r.readArray(4, "PState");
            // The four maps of the vectors' ledger: registered params, future params, retiring, deposits. The later
            // layout starts with the VRF-key index ({vrf hash32 => count}); it is recognised only to fail closed.
            byte[] registered = r.readRaw();
            byte[] future = r.readRaw();
            byte[] retiring = r.readRaw();
            byte[] deposits = r.readRaw();
            Map<PoolId, PoolRegistration> params = poolParamsMap(registered, "registered pool params", false);
            Map<PoolId, PoolRegistration> futureParams = poolParamsMap(future, "future pool params", false);
            Map<PoolId, BigInteger> depositOf = new LinkedHashMap<>();
            CborReader dr = new CborReader(deposits);
            long size = dr.readMap();
            for (long i = 0; dr.hasNext(size, i); i++) {
                depositOf.put(PoolId.of(dr.readBytes()), dr.readBigInteger());
            }
            addPools(params, futureParams, retirements(retiring), depositOf);
        }

        private Map<PoolId, Long> retirements(byte[] retiring) {
            Map<PoolId, Long> retiringAt = new LinkedHashMap<>();
            CborReader rr = new CborReader(retiring);
            long size = rr.readMap();
            for (long i = 0; rr.hasNext(size, i); i++) {
                retiringAt.put(PoolId.of(rr.readBytes()), rr.readUint());
            }
            return retiringAt;
        }

        private void addPools(Map<PoolId, PoolRegistration> params, Map<PoolId, PoolRegistration> futureParams,
                              Map<PoolId, Long> retiringAt, Map<PoolId, BigInteger> depositOf) {
            for (Map.Entry<PoolId, PoolRegistration> pool : params.entrySet()) {
                BigInteger deposit = depositOf.get(pool.getKey());
                if (deposit == null) {
                    throw new IllegalArgumentException("pool " + pool.getKey() + " has no deposit entry");
                }
                view.pool(new PoolState(pool.getKey(), deposit, HexUtil.encodeHexString(pool.getValue().getVrfKeyHash()),
                        retiringAt.get(pool.getKey()), pool.getValue(), futureParams.get(pool.getKey())));
                poolKeys.add(pool.getKey());
            }
            for (PoolId id : futureParams.keySet()) {
                if (!params.containsKey(id)) {
                    throw new IllegalArgumentException("future params for unregistered pool " + id);
                }
            }
            for (PoolId id : retiringAt.keySet()) {
                if (!params.containsKey(id)) {
                    throw new IllegalArgumentException("retirement of unregistered pool " + id);
                }
            }
            count("pools", params.size());
            count("future pool params", futureParams.size());
            count("retiring pools", retiringAt.size());
        }

        private Map<PoolId, PoolRegistration> poolParamsMap(byte[] bytes, String what, boolean dijkstra) {
            CborReader r = new CborReader(bytes);
            long size = r.readMap();
            Map<PoolId, PoolRegistration> result = new LinkedHashMap<>();
            for (long i = 0; r.hasNext(size, i); i++) {
                byte[] key = r.readBytes();
                if (key.length != 28) {
                    throw new IllegalArgumentException(what + ": a " + key.length + "-byte key (the later PState "
                            + "layout, which starts with the VRF-key index, is not supported)");
                }
                result.put(PoolId.of(key), poolParams(r.readRaw(), dijkstra));
            }
            return result;
        }

        /**
         * {@code PoolParams} is encoded as the nine fields of a {@code pool_registration} certificate
         * ({@code CBORGroup}); CCL decodes it as the certificate {@code [3, ...fields]}.
         */
        private PoolRegistration poolParams(byte[] raw, boolean dijkstra) {
            CborReader r = new CborReader(raw);
            long fields = r.readArray();
            if (fields != 9 && !(dijkstra && fields == 10))
                throw new IllegalArgumentException("Invalid pool parameter count " + fields);
            int fieldsStart = r.position();
            byte[] cert = new byte[2 + raw.length - fieldsStart];
            cert[0] = (byte) (0x80 + fields + 1);
            cert[1] = 0x03;        // pool_registration
            System.arraycopy(raw, fieldsStart, cert, 2, raw.length - fieldsStart);
            try {
                if (dijkstra) return (PoolRegistration) Certificate.from(
                        RawCertificate.lenient(CertKind.POOL_REGISTRATION, CborSpan.of(cert), Era.Dijkstra));
                return PoolRegistration.deserialize(CborSerializationUtil.deserialize(cert));
            } catch (Exception e) {
                throw new IllegalArgumentException("CCL cannot decode PoolParams " + HexUtil.encodeHexString(raw), e);
            }
        }

        private void dState(CborReader r) {
            r.readArray(4, "DState");
            int major = r.peekMajor();
            int n = 0;
            if (major == 4) {
                // UMap: [{stake credential => UMElem}, {ptr => stake credential}]
                r.readArray(2, "UMap");
                long size = r.readMap();
                for (long i = 0; r.hasNext(size, i); i++) {
                    CredentialKey credential = credential(r);
                    r.readArray(4, "UMElem");
                    BigInteger reward = null;
                    BigInteger deposit = null;
                    if (r.readStrictMaybeHeader()) {
                        r.readArray(2, "RDPair");
                        reward = r.readBigInteger();
                        deposit = r.readBigInteger();
                    }
                    r.skip(); // pointers
                    PoolId pool = r.readStrictMaybeHeader() ? PoolId.of(r.readBytes()) : null;
                    DRepTarget drep = r.readStrictMaybeHeader() ? drep(r) : null;
                    if (reward != null) {
                        // An element without a reward/deposit pair is not a registration (pointer-only leftovers).
                        view.account(new AccountState(credential, deposit, reward, pool, drep));
                        accountKeys.add(credential);
                        n++;
                    }
                }
                r.skip(); // pointers
            } else if (major == 5) {
                // ConwayAccounts (cardano-ledger f649f975): {stake credential => [balance, deposit, pool / null, drep / null]}
                long size = r.readMap();
                for (long i = 0; r.hasNext(size, i); i++, n++) {
                    CredentialKey credential = credential(r);
                    r.readArray(4, "ConwayAccountState");
                    BigInteger balance = r.readBigInteger();
                    BigInteger deposit = r.readBigInteger();
                    PoolId pool = null;
                    if (r.peekNull()) {
                        r.readNull();
                    } else {
                        pool = PoolId.of(r.readBytes());
                    }
                    DRepTarget drep = null;
                    if (r.peekNull()) {
                        r.readNull();
                    } else {
                        drep = drep(r);
                    }
                    view.account(new AccountState(credential, deposit, balance, pool, drep));
                    accountKeys.add(credential);
                }
            } else {
                throw new IllegalArgumentException("DState accounts: unexpected major type " + major);
            }
            count("accounts", n);
            // future genesis delegations, genesis delegations, instantaneous rewards: not read by Conway rules
            r.skip();
            r.skip();
            r.skip();
        }

        // ------------------------------------------------------------------------------------ UTxO state

        private void utxoState(CborReader r) {
            r.readArray(6, "UTxOState");
            part("UTxO", r.readRaw(), this::utxo);
            r.skip(); // deposited (the total; the per-item deposits are read from the cert state)
            r.skip(); // fees
            part("governance state", r.readRaw(), this::govState);
            r.skip(); // instant stake
            r.skip(); // donation
        }

        private void utxo(CborReader r) {
            long size = r.readMap();
            int n = 0;
            for (long i = 0; r.hasNext(size, i); i++, n++) {
                if (r.peekMajor() == 2) {
                    throw new IllegalArgumentException("MemPack-encoded TxIn keys are not supported (the pinned "
                            + "vectors use the CBOR TxIn encoding)");
                }
                r.readArray(2, "TxIn");
                String txId = r.readBytesHex();
                int index = r.readInt();
                if (r.peekMajor() == 2) {
                    throw new IllegalArgumentException("MemPack-encoded TxOut values are not supported (the pinned "
                            + "vectors use the CBOR TxOut encoding)");
                }
                byte[] output = r.readRaw();
                TransactionOutput decoded;
                try {
                    decoded = TransactionOutput.deserialize(CborSerializationUtil.deserialize(output));
                } catch (Exception e) {
                    throw new IllegalArgumentException("CCL cannot decode TxOut " + HexUtil.encodeHexString(output), e);
                }
                Outpoint outpoint = Outpoints.of(txId, index);
                view.utxo(new UtxoEntry(outpoint, decoded, AmaruScenarioLoader.inlineDatumBytes(output)));
                utxoKeys.add(outpoint);
            }
            count("utxo", n);
        }

        // ------------------------------------------------------------------------------ governance state

        private void governanceFields(CborReader r) {
            r.readArray(7, "ConwayGovState");
            part("proposals", r.readRaw(), this::proposals);
            part("committee", r.readRaw(), this::committee);
            part("constitution", r.readRaw(), this::constitution);
        }

        private void govState(CborReader r) {
            governanceFields(r);
            part("current protocol parameters", r.readRaw(), pp -> params = protocolParams(pp));
            r.skip(); // previous protocol parameters
            byte[] future = r.readRaw();
            CborReader fr = new CborReader(future);
            fr.readArray();
            count("future protocol parameters", fr.readInt() != 0 ? 1 : 0);
            r.skip(); // DRep pulsing state: ratification input, not read by the transaction rules
        }

        private ProtocolParams protocolParams(CborReader r) {
            if (r.peekMajor() == 2) {
                String hash = r.readBytesHex();
                byte[] record = pparamsByHash.apply(hash).orElseThrow(() ->
                        new IllegalArgumentException("no protocol-parameter record for hash " + hash));
                return ConwayPParamsDecoder.decode(record, notes);
            }
            return ConwayPParamsDecoder.decode(r, notes);
        }

        private void proposals(CborReader r) {
            r.readArray(2, "Proposals");
            r.readArray(4, "proposal roots");
            GovActionId pparams = optionalGovActionId(r);
            GovActionId hardFork = optionalGovActionId(r);
            GovActionId committee = optionalGovActionId(r);
            GovActionId constitution = optionalGovActionId(r);
            view.enactedRoots(new EnactedRoots(pparams, hardFork, committee, constitution));
            count("enacted roots", (int) Stream.of(pparams, hardFork, committee, constitution)
                    .filter(Objects::nonNull).count());
            long size = r.readArray();
            for (long i = 0; r.hasNext(size, i); i++) {
                r.readArray(7, "GovActionState");
                GovActionId id = govActionId(r);
                votes(r, id, Voter.Role.CONSTITUTIONAL_COMMITTEE);
                votes(r, id, Voter.Role.DREP);
                votes(r, id, Voter.Role.STAKE_POOL);
                byte[] procedure = r.readRaw();
                long proposedIn = r.readUint();
                long expiresAfter = r.readUint();
                proposals.add(new ProposalCandidate(id, procedure, proposedIn, expiresAfter));
            }
            count("proposals", proposals.size());
        }

        private void votes(CborReader r, GovActionId id, Voter.Role role) {
            long count = r.readMap();
            for (long i = 0; r.hasNext(count, i); i++) {
                var key = role == Voter.Role.STAKE_POOL
                        ? new CredentialKey(CredentialType.KEY, r.readBytesHex()) : credential(r);
                var ballot = new Ballot(id, new Voter(role, key));
                var choice = switch (r.readInt()) {
                    case 0 -> Vote.NO;
                    case 1 -> Vote.YES;
                    case 2 -> Vote.ABSTAIN;
                    default -> throw new IllegalArgumentException("Unknown vote for " + ballot);
                };
                if (votes.put(ballot, choice) != null) throw new IllegalArgumentException("Duplicate " + ballot);
            }
        }

        private void committee(CborReader r) {
            if (!r.readStrictMaybeHeader()) {
                return;
            }
            r.readArray(2, "Committee");
            long size = r.readMap();
            for (long i = 0; r.hasNext(size, i); i++) {
                committeeTerms.put(credential(r), r.readUint());
            }
            r.readRational(); // threshold: ratification only
            count("committee members", committeeTerms.size());
        }

        private void constitution(CborReader r) {
            r.readArray(2, "Constitution");
            r.skip(); // anchor
            if (r.peekNull()) {
                r.readNull();
            } else {
                view.guardrailScriptHash(r.readBytesHex());
                count("guardrail script", 1);
            }
        }

        /** Elected members (with their term) joined with the committee state (hot keys and resignations). */
        private void joinCommittee() {
            Map<CredentialKey, CommitteeMemberState> members = new LinkedHashMap<>();
            committeeTerms.forEach((cold, term) -> members.put(cold, new CommitteeMemberState(cold, null, false, term)));
            committeeAuth.forEach((cold, hot) -> {
                Long term = committeeTerms.get(cold);
                members.put(cold, new CommitteeMemberState(cold, hot, hot == null, term));
            });
            members.values().forEach(view::committeeMember);
        }

        private void joinProposals(Era era) {
            for (ProposalCandidate p : proposals) {
                try {
                    view.proposal(p.toState(era));
                } catch (RuntimeException e) {
                    unsupported.add("proposal " + p.id() + ": " + e.getMessage());
                }
            }
        }
    }

    private static GovernanceAnchor anchor(CborReader r) {
        r.readArray(2, "Anchor");
        return new GovernanceAnchor(r.readText(), r.readBytesHex());
    }

    /** A proposal read from the state; its procedure is decoded with CCL once the whole state has been read. */
    private record ProposalCandidate(GovActionId id, byte[] procedure, long proposedIn, long expiresAfter) {

        ProposalState toState(Era era) {
            CborReader r = new CborReader(procedure);
            r.readArray(4, "ProposalProcedure");
            r.skip(); // deposit
            r.skip(); // return address
            byte[] actionBytes = r.readRaw();
            ProposalProcedure decoded;
            try {
                decoded = era == Era.Dijkstra
                        ? ProposalProcedure.from(RawProposal.of(CborSpan.of(procedure), era))
                        : ProposalProcedure.deserialize(CborSerializationUtil.deserialize(procedure));
            } catch (Exception e) {
                throw new IllegalArgumentException("CCL cannot decode the proposal procedure", e);
            }
            GovAction action = Objects.requireNonNull(decoded.getGovAction(), "gov action");
            Set<Integer> keys = ProposalParamUpdateKeys.fromGovAction(actionBytes, era);
            return new ProposalState(id, action.getType(), action, prevActionId(action), proposedIn, expiresAfter,
                    decoded.getDeposit(), decoded.getRewardAccount(), keys, era,
                    era == Era.Dijkstra ? HexUtil.encodeHexString(actionBytes) : null,
                    era == Era.Dijkstra ? anchor(r) : null);
        }
    }

    /** The parent in the purpose's lineage, as {@code TxEffectsDeriver} records it for a new proposal. */
    static GovActionId prevActionId(GovAction action) {
        return GovActionId.of(switch (action) {
            case ParameterChangeAction a -> a.getPrevGovActionId();
            case HardForkInitiationAction a -> a.getPrevGovActionId();
            case NoConfidence a -> a.getPrevGovActionId();
            case UpdateCommittee a -> a.getPrevGovActionId();
            case NewConstitution a -> a.getPrevGovActionId();
            default -> null;
        });
    }

    // ------------------------------------------------------------------------------------ small items

    /** {@code credential = [0, hash28] / [1, hash28]}. */
    public static CredentialKey credential(CborReader r) {
        r.readArray(2, "credential");
        CredentialType type = CredentialType.fromTag(r.readInt());
        byte[] hash = r.readBytes();
        if (hash.length != 28) {
            throw new IllegalArgumentException("credential hash of " + hash.length + " bytes");
        }
        return new CredentialKey(type, HexUtil.encodeHexString(hash));
    }

    /** {@code DRep = [0, keyhash] / [1, scripthash] / [2] / [3]}. */
    static DRepTarget drep(CborReader r) {
        long length = r.readArray();
        int kind = r.readInt();
        return switch (kind) {
            case 0, 1 -> {
                if (length != 2) {
                    throw new IllegalArgumentException("DRep credential: expected 2 fields");
                }
                byte[] hash = r.readBytes();
                yield DRepTarget.credential(new CredentialKey(CredentialType.fromTag(kind),
                        HexUtil.encodeHexString(hash)));
            }
            case 2 -> DRepTarget.ALWAYS_ABSTAIN;
            case 3 -> DRepTarget.ALWAYS_NO_CONFIDENCE;
            default -> throw new IllegalArgumentException("unknown DRep kind " + kind);
        };
    }

    /** {@code gov_action_id = [transaction_id, index]}. */
    public static GovActionId govActionId(CborReader r) {
        r.readArray(2, "GovActionId");
        return new GovActionId(r.readBytesHex(), r.readInt());
    }

    /** A StrictMaybe {@code GovPurposeId}: {@code []} or {@code [gov_action_id]}. */
    static GovActionId optionalGovActionId(CborReader r) {
        return r.readStrictMaybeHeader() ? govActionId(r) : null;
    }
}
