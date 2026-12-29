package org.yanoproject.archive.core.source;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.certs.*;
import com.bloxbean.cardano.yaci.core.model.governance.Drep;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.api.chain.BlockTransactions;
import org.yanoproject.api.CanonicalBlockReference;
import org.yanoproject.api.util.StoredBlockUtil;
import org.yanoproject.archive.api.ArchiveStoreException;
import org.yanoproject.archive.core.dataset.*;

import java.math.BigInteger;
import java.time.Instant;
import java.util.*;
import java.util.function.LongFunction;
import java.util.function.LongUnaryOperator;

/** Pure canonical-block decoder for resolver-independent block datasets. */
public final class YaciBlockArchiveDecoder implements CanonicalBlockDecoder<ArchiveBlockFacts> {
    private final LongUnaryOperator slotToEpoch;
    private final LongUnaryOperator slotToUnixTime;
    private final YaciBlockDecoder blockDecoder;

    public YaciBlockArchiveDecoder(LongUnaryOperator slotToEpoch, LongUnaryOperator slotToUnixTime) {
        this(slotToEpoch, slotToUnixTime, ignored -> null);
    }

    public YaciBlockArchiveDecoder(LongUnaryOperator slotToEpoch, LongUnaryOperator slotToUnixTime,
                                   LongFunction<Era> storedEra) {
        this.slotToEpoch = Objects.requireNonNull(slotToEpoch, "slotToEpoch");
        this.slotToUnixTime = Objects.requireNonNull(slotToUnixTime, "slotToUnixTime");
        this.blockDecoder = new YaciBlockDecoder(slotToEpoch, slotToUnixTime, storedEra);
    }

    @Override
    public BlockSourceContext<ArchiveBlockFacts> decode(long blockNumber,
                                                        CanonicalBlockReference reference,
                                                        byte[] body) {
        try {
            BlockSourceContext<Block> decoded = blockDecoder.decode(blockNumber, reference, body);
            return decodeBlock(blockNumber, reference, decoded.block());
        } catch (ArchiveStoreException e) {
            throw e;
        } catch (Exception e) {
            throw new ArchiveStoreException("cannot decode canonical block " + blockNumber, e);
        }
    }

    /** Derives dataset facts from a block already parsed by the shared archive source. */
    public BlockSourceContext<ArchiveBlockFacts> project(BlockSourceContext<Block> decoded) {
        Objects.requireNonNull(decoded, "decoded");
        return decodeBlock(decoded.blockNumber(),
                new CanonicalBlockReference(decoded.blockNumber(), decoded.slot(), decoded.blockHash()),
                decoded.block());
    }

    BlockSourceContext<ArchiveBlockFacts> decodeBlock(long blockNumber,
                                                      CanonicalBlockReference reference,
                                                      Block block) {
        try {
            if (block == null || block.getHeader() == null || block.getHeader().getHeaderBody() == null) {
                throw new ArchiveStoreException("canonical block body has no header");
            }
            StoredBlockUtil.requireComplete(block);
            long slot = block.getHeader().getHeaderBody().getSlot();
            byte[] parent = decodeNullable(block.getHeader().getHeaderBody().getPrevHash());
            List<TransactionFact> transactions = new ArrayList<>();
            List<AccountEventFact> accountEvents = new ArrayList<>();
            long epoch = slotToEpoch.applyAsLong(slot);
            for (var effect : BlockTransactions.effects(block, block.getEra())) {
                int txIndex = effect.effectIndex();
                TransactionBody tx = effect.body();
                byte[] txHash = requiredHash(tx.getTxHash(), "transaction hash");
                boolean valid = !effect.invalid();
                BigInteger archivedFee = effect.fee();
                transactions.add(new TransactionFact(txHash, txIndex, valid,
                        exactLongNullable(archivedFee, valid ? "fee" : "total collateral")));
                if (valid) deriveAccountEvents(tx, txHash, txIndex, epoch, accountEvents);
            }
            return new BlockSourceContext<>(blockNumber, slot, epoch,
                    Instant.ofEpochSecond(slotToUnixTime.applyAsLong(slot)), reference.blockHash(), parent,
                    new ArchiveBlockFacts(transactions, accountEvents));
        } catch (ArchiveStoreException e) {
            throw e;
        } catch (Exception e) {
            throw new ArchiveStoreException("cannot decode canonical block " + blockNumber, e);
        }
    }

    private static int balanceEvents(Map<String, BigInteger> amounts, String type, byte[] txHash, int txIndex,
                                     int eventIndex, List<AccountEventFact> sink) {
        if (amounts != null) {
            for (var entry : amounts.entrySet()) {
                Credential credential = rewardCredential(entry.getKey());
                if (credential != null && entry.getValue() != null) {
                    sink.add(event(credential, type, txHash, txIndex, eventIndex,
                            null, null, null, exactLong(entry.getValue(), type)));
                }
                eventIndex++;
            }
        }
        return eventIndex;
    }

    private static void deriveAccountEvents(TransactionBody tx, byte[] txHash, int txIndex, long epoch,
                                            List<AccountEventFact> sink) {
        int eventIndex = balanceEvents(tx.getWithdrawals(), "withdrawal", txHash, txIndex, 0, sink);
        balanceEvents(tx.getDirectDeposits(), "direct_deposit", txHash, txIndex, eventIndex, sink);
        if (tx.getCertificates() == null) return;
        for (int certificateIndex = 0; certificateIndex < tx.getCertificates().size(); certificateIndex++) {
            Certificate certificate = tx.getCertificates().get(certificateIndex);
            long index = ((long) certificateIndex) << 32;
            switch (certificate) {
                case StakeRegistration value -> addRegistration(sink, value.getStakeCredential(), "registration",
                        txHash, txIndex, index, null);
                case RegCert value -> addRegistration(sink, value.getStakeCredential(), "registration",
                        txHash, txIndex, index, value.getCoin());
                case StakeDeregistration value -> addRegistration(sink, value.getStakeCredential(), "deregistration",
                        txHash, txIndex, index, BigInteger.ZERO);
                case UnregCert value -> addRegistration(sink, value.getStakeCredential(), "deregistration",
                        txHash, txIndex, index, value.getCoin());
                case StakeDelegation value -> addDelegation(sink, value.getStakeCredential(),
                        value.getStakePoolId() == null ? null : value.getStakePoolId().getPoolKeyHash(),
                        txHash, txIndex, index);
                case StakeVoteDelegCert value -> {
                    addDelegation(sink, value.getStakeCredential(), value.getPoolKeyHash(),
                            txHash, txIndex, index);
                    addDrepDelegation(sink, value.getStakeCredential(), value.getDrep(),
                            txHash, txIndex, index + 1);
                }
                case VoteDelegCert value -> addDrepDelegation(sink, value.getStakeCredential(), value.getDrep(),
                        txHash, txIndex, index);
                case StakeRegDelegCert value -> {
                    addRegistration(sink, value.getStakeCredential(), "registration", txHash, txIndex, index,
                            value.getCoin());
                    addDelegation(sink, value.getStakeCredential(), value.getPoolKeyHash(),
                            txHash, txIndex, index + 1);
                }
                case StakeVoteRegDelegCert value -> {
                    addRegistration(sink, value.getStakeCredential(), "registration", txHash, txIndex, index,
                            value.getCoin());
                    addDelegation(sink, value.getStakeCredential(), value.getPoolKeyHash(),
                            txHash, txIndex, index + 1);
                    addDrepDelegation(sink, value.getStakeCredential(), value.getDrep(),
                            txHash, txIndex, index + 2);
                }
                case VoteRegDelegCert value -> {
                    addRegistration(sink, value.getStakeCredential(), "registration", txHash, txIndex, index,
                            value.getCoin());
                    addDrepDelegation(sink, value.getStakeCredential(), value.getDrep(),
                            txHash, txIndex, index + 1);
                }
                case MoveInstataneous value -> addMir(sink, value, txHash, txIndex, index, epoch);
                default -> { }
            }
        }
    }

    private static void addRegistration(List<AccountEventFact> sink, StakeCredential value, String type,
                                        byte[] txHash, int txIndex, long eventIndex, BigInteger amount) {
        Credential credential = credential(value);
        if (credential != null) sink.add(event(credential, type, txHash, txIndex, eventIndex,
                null, null, null, amount == null ? null : exactLong(amount, type)));
    }

    private static void addDelegation(List<AccountEventFact> sink, StakeCredential value, String poolHash,
                                      byte[] txHash, int txIndex, long eventIndex) {
        Credential credential = credential(value);
        if (credential != null && poolHash != null && !poolHash.isBlank()) {
            sink.add(event(credential, "delegation", txHash, txIndex, eventIndex,
                    requiredHash(poolHash, "pool hash"), null, null, null));
        }
    }

    private static void addDrepDelegation(List<AccountEventFact> sink, StakeCredential stakeCredential,
                                          Drep drep, byte[] txHash, int txIndex, long eventIndex) {
        Credential credential = credential(stakeCredential);
        if (credential == null || drep == null || drep.getType() == null) return;
        String drepType = switch (drep.getType()) {
            case ADDR_KEYHASH -> "key";
            case SCRIPTHASH -> "script";
            case ABSTAIN -> "always_abstain";
            case NO_CONFIDENCE -> "always_no_confidence";
        };
        byte[] drepCredential = drep.getHash() == null || drep.getHash().isBlank()
                ? null : requiredHash(drep.getHash(), "DRep credential");
        sink.add(event(credential, "drep_delegation", txHash, txIndex, eventIndex,
                null, drepType, drepCredential, null));
    }

    private static void addMir(List<AccountEventFact> sink, MoveInstataneous value, byte[] txHash,
                               int txIndex, long baseIndex, long epoch) {
        if (value.getStakeCredentialCoinMap() == null) return;
        int item = 0;
        for (var entry : value.getStakeCredentialCoinMap().entrySet()) {
            Credential credential = credential(entry.getKey());
            BigInteger amount = entry.getValue();
            if (credential != null && amount != null && amount.signum() != 0) {
                String type = value.isTreasury() ? "mir_treasury" : "mir_reserves";
                // Epoch is retained in the enclosing block columns. The event
                // index is unbounded and collision-free across certificate rows.
                sink.add(event(credential, type, txHash, txIndex, baseIndex + item,
                        null, null, null, exactLong(amount, "MIR amount")));
            }
            item++;
        }
    }

    private static AccountEventFact event(Credential credential, String type, byte[] txHash,
                                          int txIndex, long eventIndex, byte[] poolHash,
                                          String drepType, byte[] drepCredential, Long amount) {
        return new AccountEventFact(credential.hash(), credential.type(), type, txHash, txIndex,
                eventIndex, poolHash, drepType, drepCredential, amount);
    }

    private static Credential credential(StakeCredential credential) {
        if (credential == null || credential.getHash() == null || credential.getHash().isBlank()) return null;
        return new Credential(credential.getType().name().equals("ADDR_KEYHASH") ? "key" : "script",
                requiredHash(credential.getHash(), "stake credential"));
    }

    private static Credential rewardCredential(String rewardAddressHex) {
        try {
            byte[] address = HexUtil.decodeHexString(rewardAddressHex);
            if (address.length != 29) return null;
            return new Credential((address[0] & 0x10) == 0 ? "key" : "script",
                    Arrays.copyOfRange(address, 1, 29));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static byte[] requiredHash(String hex, String field) {
        try {
            byte[] value = HexUtil.decodeHexString(hex);
            if (value.length == 0) throw new IllegalArgumentException();
            return value;
        } catch (Exception e) {
            throw new ArchiveStoreException(field + " is not valid hex", e);
        }
    }

    private static byte[] decodeNullable(String hex) {
        return hex == null || hex.isBlank() ? new byte[0] : requiredHash(hex, "parent hash");
    }

    private static long exactLong(BigInteger value, String field) {
        if (value == null) return 0;
        try {
            return value.longValueExact();
        } catch (ArithmeticException e) {
            throw new ArchiveStoreException(field + " exceeds signed 64-bit schema", e);
        }
    }

    private static Long exactLongNullable(BigInteger value, String field) {
        return value == null ? null : exactLong(value, field);
    }

    private record Credential(String type, byte[] hash) { }
}
