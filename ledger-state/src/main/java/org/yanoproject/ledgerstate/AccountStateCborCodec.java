package org.yanoproject.ledgerstate;

import co.nstant.in.cbor.model.*;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.api.account.LedgerStateProvider.DepositObligations;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * CBOR codec for account state values stored in RocksDB.
 * Uses integer-keyed CBOR maps, same pattern as UtxoCborCodec.
 */
public final class AccountStateCborCodec {
    private AccountStateCborCodec() {}

    // --- Stake Account (prefix 0x01): {0: reward(uint), 1: deposit(uint)} ---

    static byte[] encodeStakeAccount(BigInteger reward, BigInteger deposit) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(reward));
        map.put(new UnsignedInteger(1), new UnsignedInteger(deposit));
        return CborSerializationUtil.serialize(map, true);
    }

    public record StakeAccount(BigInteger reward, BigInteger deposit) {}

    public static StakeAccount decodeStakeAccount(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        BigInteger reward = CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(0)));
        BigInteger deposit = CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(1)));
        return new StakeAccount(reward, deposit);
    }

    // --- Pool Delegation (prefix 0x02): {0: poolHash(bstr28), 1: slot(uint), 2: txIdx(uint), 3: certIdx(uint)} ---

    static byte[] encodePoolDelegation(String poolHash, long slot, int txIdx, int certIdx) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new ByteString(HexUtil.decodeHexString(poolHash)));
        map.put(new UnsignedInteger(1), new UnsignedInteger(slot));
        map.put(new UnsignedInteger(2), new UnsignedInteger(txIdx));
        map.put(new UnsignedInteger(3), new UnsignedInteger(certIdx));
        return CborSerializationUtil.serialize(map, true);
    }

    record PoolDelegation(String poolHash, long slot, int txIdx, int certIdx) {}

    static PoolDelegation decodePoolDelegation(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        String poolHash = HexUtil.encodeHexString(((ByteString) map.get(new UnsignedInteger(0))).getBytes());
        long slot = CborSerializationUtil.toLong(map.get(new UnsignedInteger(1)));
        int txIdx = CborSerializationUtil.toInt(map.get(new UnsignedInteger(2)));
        int certIdx = CborSerializationUtil.toInt(map.get(new UnsignedInteger(3)));
        return new PoolDelegation(poolHash, slot, txIdx, certIdx);
    }

    // --- DRep Delegation (prefix 0x03): {0: drepType(uint), 1: drepHash(bstr), 2: slot(uint), 3: txIdx(uint), 4: certIdx(uint)} ---

    static byte[] encodeDRepDelegation(int drepType, String drepHash, long slot, int txIdx, int certIdx) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(drepType));
        if (drepHash != null) {
            map.put(new UnsignedInteger(1), new ByteString(HexUtil.decodeHexString(drepHash)));
        }
        map.put(new UnsignedInteger(2), new UnsignedInteger(slot));
        map.put(new UnsignedInteger(3), new UnsignedInteger(txIdx));
        map.put(new UnsignedInteger(4), new UnsignedInteger(certIdx));
        return CborSerializationUtil.serialize(map, true);
    }

    public record DRepDelegationRecord(int drepType, String drepHash, long slot, int txIdx, int certIdx) {}

    public static DRepDelegationRecord decodeDRepDelegation(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        int drepType = CborSerializationUtil.toInt(map.get(new UnsignedInteger(0)));
        DataItem hashDi = map.get(new UnsignedInteger(1));
        String drepHash = (hashDi instanceof ByteString bs) ? HexUtil.encodeHexString(bs.getBytes()) : null;
        long slot = CborSerializationUtil.toLong(map.get(new UnsignedInteger(2)));
        int txIdx = CborSerializationUtil.toInt(map.get(new UnsignedInteger(3)));
        int certIdx = CborSerializationUtil.toInt(map.get(new UnsignedInteger(4)));
        return new DRepDelegationRecord(drepType, drepHash, slot, txIdx, certIdx);
    }

    // --- Pool Registration (prefix 0x10): {0: deposit, 1: marginNum, 2: marginDen, 3: cost, 4: pledge, 5: rewardAccount(bstr), 6: owners(array of bstr), 7: vrfKeyHash(bstr)} ---
    // Backward-compatible: old format had only {0: deposit}.

    public record PoolRegistrationData(BigInteger deposit, BigInteger marginNum, BigInteger marginDen,
                                BigInteger cost, BigInteger pledge, String rewardAccount, Set<String> owners,
                                String vrfKeyHash, String blsPublicKey, String blsProof, Integer blsRegisteredIn,
                                String certificateCbor) {
        public PoolRegistrationData(BigInteger deposit, BigInteger marginNum, BigInteger marginDen,
                                    BigInteger cost, BigInteger pledge, String rewardAccount, Set<String> owners,
                                    String vrfKeyHash, String blsPublicKey, String blsProof, Integer blsRegisteredIn) {
            this(deposit, marginNum, marginDen, cost, pledge, rewardAccount, owners, vrfKeyHash,
                    blsPublicKey, blsProof, blsRegisteredIn, null);
        }

        public PoolRegistrationData(BigInteger deposit, BigInteger marginNum, BigInteger marginDen,
                                    BigInteger cost, BigInteger pledge, String rewardAccount, Set<String> owners,
                                    String vrfKeyHash) {
            this(deposit, marginNum, marginDen, cost, pledge, rewardAccount, owners, vrfKeyHash, null, null, null);
        }

        public PoolRegistrationData(BigInteger deposit, BigInteger marginNum, BigInteger marginDen,
                                    BigInteger cost, BigInteger pledge, String rewardAccount, Set<String> owners) {
            this(deposit, marginNum, marginDen, cost, pledge, rewardAccount, owners, null);
        }
    }

    static byte[] encodePoolRegistration(PoolRegistrationData data) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(data.deposit()));
        map.put(new UnsignedInteger(1), new UnsignedInteger(data.marginNum()));
        map.put(new UnsignedInteger(2), new UnsignedInteger(data.marginDen()));
        map.put(new UnsignedInteger(3), new UnsignedInteger(data.cost()));
        map.put(new UnsignedInteger(4), new UnsignedInteger(data.pledge()));
        if (data.rewardAccount() != null && !data.rewardAccount().isEmpty()) {
            map.put(new UnsignedInteger(5), new ByteString(HexUtil.decodeHexString(data.rewardAccount())));
        }
        if (data.owners() != null && !data.owners().isEmpty()) {
            Array ownersArr = new Array();
            for (String owner : data.owners()) {
                ownersArr.add(new ByteString(HexUtil.decodeHexString(owner)));
            }
            map.put(new UnsignedInteger(6), ownersArr);
        }
        if (data.vrfKeyHash() != null && !data.vrfKeyHash().isBlank()) {
            map.put(new UnsignedInteger(7), new ByteString(HexUtil.decodeHexString(data.vrfKeyHash())));
        }
        if (data.blsPublicKey() != null) {
            map.put(new UnsignedInteger(8), new ByteString(HexUtil.decodeHexString(data.blsPublicKey())));
            map.put(new UnsignedInteger(9), new ByteString(HexUtil.decodeHexString(data.blsProof())));
            map.put(new UnsignedInteger(10), new UnsignedInteger(data.blsRegisteredIn()));
        }
        if (data.certificateCbor() != null) {
            map.put(new UnsignedInteger(11), new ByteString(HexUtil.decodeHexString(data.certificateCbor())));
        }
        return CborSerializationUtil.serialize(map, true);
    }

    public static PoolRegistrationData decodePoolRegistration(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        BigInteger deposit = CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(0)));

        // Backward-compatible: old format only has key 0
        DataItem marginNumDi = map.get(new UnsignedInteger(1));
        if (marginNumDi == null) {
            return new PoolRegistrationData(deposit, BigInteger.ZERO, BigInteger.ONE,
                    BigInteger.ZERO, BigInteger.ZERO, "", Set.of());
        }

        BigInteger marginNum = CborSerializationUtil.toBigInteger(marginNumDi);
        BigInteger marginDen = CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(2)));
        BigInteger cost = CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(3)));
        BigInteger pledge = CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(4)));

        DataItem rewardDi = map.get(new UnsignedInteger(5));
        String rewardAccount = (rewardDi instanceof ByteString bs)
                ? HexUtil.encodeHexString(bs.getBytes()) : "";

        DataItem ownersDi = map.get(new UnsignedInteger(6));
        Set<String> owners = new HashSet<>();
        if (ownersDi instanceof Array arr) {
            for (DataItem item : arr.getDataItems()) {
                if (item instanceof ByteString bs) {
                    owners.add(HexUtil.encodeHexString(bs.getBytes()));
                }
            }
        }
        DataItem vrfDi = map.get(new UnsignedInteger(7));
        String vrfKeyHash = (vrfDi instanceof ByteString bs)
                ? HexUtil.encodeHexString(bs.getBytes()) : null;
        var bls = (ByteString) map.get(new UnsignedInteger(8));
        var proof = (ByteString) map.get(new UnsignedInteger(9));
        var epoch = map.get(new UnsignedInteger(10));
        if ((bls == null) != (proof == null) || (bls == null) != (epoch == null)) {
            throw new IllegalArgumentException("Incomplete BLS pool registration");
        }
        return new PoolRegistrationData(deposit, marginNum, marginDen, cost, pledge,
                rewardAccount, owners, vrfKeyHash, bls == null ? null : HexUtil.encodeHexString(bls.getBytes()),
                proof == null ? null : HexUtil.encodeHexString(proof.getBytes()),
                epoch == null ? null : CborSerializationUtil.toInt(epoch),
                map.get(new UnsignedInteger(11)) instanceof ByteString cert ? HexUtil.encodeHexString(cert.getBytes()) : null);
    }

    /** Legacy decode: returns only the deposit from pool registration data (backward-compatible). */
    static BigInteger decodePoolDeposit(byte[] bytes) {
        return decodePoolRegistration(bytes).deposit();
    }

    // --- Pool Retirement (prefix 0x11): {0: retireEpoch(uint)} ---

    static byte[] encodePoolRetirement(long epoch) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(epoch));
        return CborSerializationUtil.serialize(map, true);
    }

    static long decodePoolRetirement(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        return CborSerializationUtil.toLong(map.get(new UnsignedInteger(0)));
    }

    // --- DRep Registration (prefix 0x20): {0: deposit(uint)} ---

    static byte[] encodeDRepRegistration(BigInteger deposit) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(deposit));
        return CborSerializationUtil.serialize(map, true);
    }

    static BigInteger decodeDRepDeposit(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        return CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(0)));
    }

    // --- Committee Hot Key (prefix 0x30): {0: credType(uint), 1: hotHash(bstr)} ---

    static byte[] encodeCommitteeHotKey(int hotCredType, String hotHash) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(hotCredType));
        map.put(new UnsignedInteger(1), new ByteString(HexUtil.decodeHexString(hotHash)));
        return CborSerializationUtil.serialize(map, true);
    }

    record CommitteeHotKey(int hotCredType, String hotHash) {}

    static CommitteeHotKey decodeCommitteeHotKey(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        int hotCredType = CborSerializationUtil.toInt(map.get(new UnsignedInteger(0)));
        String hotHash = HexUtil.encodeHexString(((ByteString) map.get(new UnsignedInteger(1))).getBytes());
        return new CommitteeHotKey(hotCredType, hotHash);
    }

    // --- Committee Resignation (prefix 0x31): empty marker value ---

    static byte[] encodeCommitteeResignation() {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(1)); // marker
        return CborSerializationUtil.serialize(map, true);
    }

    // --- MIR Instant Reward (prefix 0x40): {0: amount(uint)} ---
    // Accumulated per-credential instant reward from MIR certificates.

    static byte[] encodeMirReward(BigInteger amount) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(amount));
        return CborSerializationUtil.serialize(map, true);
    }

    static BigInteger decodeMirReward(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        return CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(0)));
    }

    // --- Epoch Delegation Snapshot (CF epoch_deleg_snapshot): {0: poolHash(bstr 28), 1: amount(uint)} ---

    static byte[] encodeEpochDelegSnapshot(String poolHash) {
        return encodeEpochDelegSnapshot(poolHash, BigInteger.ZERO);
    }

    static byte[] encodeEpochDelegSnapshot(String poolHash, BigInteger amount) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new ByteString(HexUtil.decodeHexString(poolHash)));
        if (amount != null && amount.signum() > 0) {
            map.put(new UnsignedInteger(1), new UnsignedInteger(amount));
        }
        return CborSerializationUtil.serialize(map, true);
    }

    public record EpochDelegSnapshot(String poolHash, BigInteger amount) {}

    public static EpochDelegSnapshot decodeEpochDelegSnapshot(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        String poolHash = HexUtil.encodeHexString(((ByteString) map.get(new UnsignedInteger(0))).getBytes());
        DataItem amountDi = map.get(new UnsignedInteger(1));
        BigInteger amount = (amountDi != null) ? CborSerializationUtil.toBigInteger(amountDi) : BigInteger.ZERO;
        return new EpochDelegSnapshot(poolHash, amount);
    }

    static byte[] decodeEpochDelegSnapshotPoolHash(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        return ((ByteString) map.get(new UnsignedInteger(0))).getBytes();
    }

    static byte[] encodePoolMajorStake(BigInteger amount) {
        return CborSerializationUtil.serialize(new UnsignedInteger(amount), true);
    }

    static BigInteger decodePoolMajorStake(byte[] bytes) {
        return CborSerializationUtil.toBigInteger(CborSerializationUtil.deserializeOne(bytes));
    }

    // --- Pool Block Count (prefix 0x50): {0: blockCount(uint)} ---

    static byte[] encodePoolBlockCount(long blockCount) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(blockCount));
        return CborSerializationUtil.serialize(map, true);
    }

    static long decodePoolBlockCount(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        return CborSerializationUtil.toLong(map.get(new UnsignedInteger(0)));
    }

    // --- Epoch Fees (prefix 0x51): {0: totalFees(uint)} ---

    static byte[] encodeEpochFees(BigInteger totalFees) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(totalFees));
        return CborSerializationUtil.serialize(map, true);
    }

    static BigInteger decodeEpochFees(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        return CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(0)));
    }

    // --- AdaPot (prefix 0x52): {0: treasury, 1: reserves, 2: deposits, 3: fees, 4: distributed, 5: undistributed,
    //     6: rewardsPot, 7: poolRewardsPot, 8: [stakeKeys, pools, dreps, proposals] (ADR-058; absent before)} ---

    /**
     * @param deposits           the deposit pot; {@code depositObligations.total()} once the boundary has finalised it
     * @param depositObligations the deposit pot by category (ADR-058), or {@code null} while the boundary has not
     *                           finalised it yet and for a pot written before ADR-058
     */
    public record AdaPot(BigInteger treasury, BigInteger reserves, BigInteger deposits, BigInteger fees,
                         BigInteger distributed, BigInteger undistributed, BigInteger rewardsPot,
                         BigInteger poolRewardsPot, DepositObligations depositObligations) {

        /** A pot whose deposit categories are not computed yet. */
        public AdaPot(BigInteger treasury, BigInteger reserves, BigInteger deposits, BigInteger fees,
                      BigInteger distributed, BigInteger undistributed, BigInteger rewardsPot,
                      BigInteger poolRewardsPot) {
            this(treasury, reserves, deposits, fees, distributed, undistributed, rewardsPot, poolRewardsPot, null);
        }

        /** This pot with its deposit pot set to the given obligations and their total. */
        public AdaPot withDepositObligations(DepositObligations obligations) {
            return new AdaPot(treasury, reserves, obligations.total(), fees, distributed, undistributed,
                    rewardsPot, poolRewardsPot, obligations);
        }
    }

    static byte[] encodeAdaPot(AdaPot pot) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(pot.treasury()));
        map.put(new UnsignedInteger(1), new UnsignedInteger(pot.reserves()));
        map.put(new UnsignedInteger(2), new UnsignedInteger(pot.deposits()));
        map.put(new UnsignedInteger(3), new UnsignedInteger(pot.fees()));
        map.put(new UnsignedInteger(4), new UnsignedInteger(pot.distributed()));
        map.put(new UnsignedInteger(5), new UnsignedInteger(pot.undistributed()));
        map.put(new UnsignedInteger(6), new UnsignedInteger(pot.rewardsPot()));
        map.put(new UnsignedInteger(7), new UnsignedInteger(pot.poolRewardsPot()));
        DepositObligations obligations = pot.depositObligations();
        if (obligations != null) {
            Array categories = new Array();
            categories.add(new UnsignedInteger(obligations.stakeKeys()));
            categories.add(new UnsignedInteger(obligations.pools()));
            categories.add(new UnsignedInteger(obligations.dreps()));
            categories.add(new UnsignedInteger(obligations.proposals()));
            map.put(new UnsignedInteger(8), categories);
        }
        return CborSerializationUtil.serialize(map, true);
    }

    static AdaPot decodeAdaPot(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        DepositObligations obligations = null;
        if (map.get(new UnsignedInteger(8)) instanceof Array categories) {
            List<DataItem> items = categories.getDataItems();
            obligations = new DepositObligations(
                    CborSerializationUtil.toBigInteger(items.get(0)),
                    CborSerializationUtil.toBigInteger(items.get(1)),
                    CborSerializationUtil.toBigInteger(items.get(2)),
                    CborSerializationUtil.toBigInteger(items.get(3)));
        }
        return new AdaPot(
                CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(0))),
                CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(1))),
                CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(2))),
                CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(3))),
                CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(4))),
                CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(5))),
                CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(6))),
                CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(7))),
                obligations
        );
    }

    // --- Stake Event (prefix 0x55): {0: eventType(uint)}  0=REGISTRATION, 1=DEREGISTRATION ---

    static final int EVENT_REGISTRATION = 0;
    static final int EVENT_DEREGISTRATION = 1;

    static byte[] encodeStakeEvent(int eventType) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(eventType));
        return CborSerializationUtil.serialize(map, true);
    }

    static int decodeStakeEvent(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        return CborSerializationUtil.toInt(map.get(new UnsignedInteger(0)));
    }

    // --- Accumulated Reward (prefix 0x54): {0: earnedEpoch(uint), 1: type(uint), 2: amount(uint), 3: poolHash(bstr)} ---

    record AccumulatedReward(int earnedEpoch, int type, BigInteger amount, String poolHash) {}

    static byte[] encodeAccumulatedReward(AccumulatedReward reward) {
        byte[] poolHash = reward.poolHash() != null
                ? HexUtil.decodeHexString(reward.poolHash()) : null;
        return encodeAccumulatedReward(
                reward.earnedEpoch(), reward.type(), reward.amount(), poolHash);
    }

    static byte[] encodeAccumulatedReward(
            int earnedEpoch, int type, BigInteger amount, byte[] poolHash) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(earnedEpoch));
        map.put(new UnsignedInteger(1), new UnsignedInteger(type));
        map.put(new UnsignedInteger(2), new UnsignedInteger(amount));
        if (poolHash != null) {
            map.put(new UnsignedInteger(3), new ByteString(poolHash));
        }
        return CborSerializationUtil.serialize(map, true);
    }

    static AccumulatedReward decodeAccumulatedReward(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        int earnedEpoch = CborSerializationUtil.toInt(map.get(new UnsignedInteger(0)));
        int type = CborSerializationUtil.toInt(map.get(new UnsignedInteger(1)));
        BigInteger amount = CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(2)));
        DataItem poolDi = map.get(new UnsignedInteger(3));
        String poolHash = (poolDi instanceof ByteString bs) ? HexUtil.encodeHexString(bs.getBytes()) : null;
        return new AccumulatedReward(earnedEpoch, type, amount, poolHash);
    }

    // --- Reward Rest (prefix 0x56): {0: amount(uint), 1: earnedEpoch(uint), 2: slot(uint)} ---

    public record RewardRest(BigInteger amount, int earnedEpoch, long slot) {}

    public static byte[] encodeRewardRest(BigInteger amount, int earnedEpoch, long slot) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(amount));
        map.put(new UnsignedInteger(1), new UnsignedInteger(earnedEpoch));
        map.put(new UnsignedInteger(2), new UnsignedInteger(slot));
        return CborSerializationUtil.serialize(map, true);
    }

    public static RewardRest decodeRewardRest(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        BigInteger amount = CborSerializationUtil.toBigInteger(map.get(new UnsignedInteger(0)));
        int earnedEpoch = CborSerializationUtil.toInt(map.get(new UnsignedInteger(1)));
        long slot = CborSerializationUtil.toLong(map.get(new UnsignedInteger(2)));
        return new RewardRest(amount, earnedEpoch, slot);
    }

    // --- Operational Certificate Counter (prefix 0x5a):
    // {0: version(uint), 1: counter(uint), 2: lastUpdatedSlot(uint),
    //  3: lastUpdatedBlockNumber(uint), 4: lastUpdatedBlockHash(bstr)}

    static final int OPCERT_COUNTER_VERSION = 1;

    public record OpCertCounterData(long counter,
                                    long lastUpdatedSlot,
                                    long lastUpdatedBlockNumber,
                                    String lastUpdatedBlockHash) {}

    static byte[] encodeOpCertCounter(OpCertCounterData data) {
        Map map = new Map();
        map.put(new UnsignedInteger(0), new UnsignedInteger(OPCERT_COUNTER_VERSION));
        map.put(new UnsignedInteger(1), new UnsignedInteger(data.counter()));
        map.put(new UnsignedInteger(2), new UnsignedInteger(data.lastUpdatedSlot()));
        map.put(new UnsignedInteger(3), new UnsignedInteger(data.lastUpdatedBlockNumber()));
        if (data.lastUpdatedBlockHash() != null && !data.lastUpdatedBlockHash().isBlank()) {
            map.put(new UnsignedInteger(4), new ByteString(HexUtil.decodeHexString(data.lastUpdatedBlockHash())));
        }
        return CborSerializationUtil.serialize(map, true);
    }

    static OpCertCounterData decodeOpCertCounter(byte[] bytes) {
        Map map = (Map) CborSerializationUtil.deserializeOne(bytes);
        int version = CborSerializationUtil.toInt(map.get(new UnsignedInteger(0)));
        if (version != OPCERT_COUNTER_VERSION) {
            throw new IllegalArgumentException("Unsupported op-cert counter version: " + version);
        }
        DataItem hashDi = map.get(new UnsignedInteger(4));
        String blockHash = hashDi instanceof ByteString bs ? HexUtil.encodeHexString(bs.getBytes()) : null;
        return new OpCertCounterData(
                CborSerializationUtil.toLong(map.get(new UnsignedInteger(1))),
                CborSerializationUtil.toLong(map.get(new UnsignedInteger(2))),
                CborSerializationUtil.toLong(map.get(new UnsignedInteger(3))),
                blockHash);
    }
}
