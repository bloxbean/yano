package org.yanoproject.ledgerstate;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.ledgerstate.AccountStateCborCodec.PoolRegistrationData;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** The mark taken after epoch E becomes the voting set in E + 2. */
public record LeiosStakeSnapshot(int votingEpoch, int maxKeyAge, int committeeSize, List<Candidate> pools) {
    public record Candidate(String poolId, BigInteger stake, PoolRegistrationData registration) {}

    public LeiosStakeSnapshot {
        if (votingEpoch < 0 || maxKeyAge < 2 || committeeSize < 0 || committeeSize > 65535)
            throw new IllegalArgumentException("Invalid Leios snapshot parameters");
        pools = List.copyOf(pools);
    }

    // Five-byte keys stay in the existing epoch deletion range and cannot be delegation or pool-major rows.
    static byte[] key(int sourceEpoch) {
        return ByteBuffer.allocate(5).putInt(sourceEpoch).put((byte) 0xfe).array();
    }

    static int maxKeyAge(EpochParamProvider genesis) {
        long periods = genesis.getMaxKESEvolutions();
        long slots = genesis.getSlotsPerKESPeriod();
        long length = genesis.getEpochLength();
        if (periods <= 0 || slots <= 0 || length <= 0)
            throw new IllegalArgumentException("Invalid KES or epoch length");
        long lifetime = Math.multiplyExact(periods, slots);
        return Math.addExact(Math.toIntExact(Math.ceilDiv(lifetime, length)), 2);
    }

    byte[] encode() {
        var rows = new Array();
        for (var pool : pools) {
            rows.add(new Array().add(new ByteString(HexUtil.decodeHexString(pool.poolId())))
                    .add(new UnsignedInteger(pool.stake()))
                    .add(new ByteString(AccountStateCborCodec.encodePoolRegistration(pool.registration()))));
        }
        return CborSerializationUtil.serialize(new Array().add(new UnsignedInteger(1))
                .add(new UnsignedInteger(votingEpoch)).add(new UnsignedInteger(maxKeyAge))
                .add(new UnsignedInteger(committeeSize)).add(rows), true);
    }

    static LeiosStakeSnapshot decode(byte[] bytes, int expectedEpoch) {
        var data = ((Array) CborSerializationUtil.deserializeOne(bytes)).getDataItems();
        if (data.size() != 5 || unsigned(data.get(0)) != 1 || unsigned(data.get(1)) != expectedEpoch)
            throw new IllegalStateException("Wrong Leios snapshot version or voting epoch");
        var pools = new ArrayList<Candidate>();
        for (var item : ((Array) data.get(4)).getDataItems()) {
            var row = ((Array) item).getDataItems();
            if (row.size() != 3) throw new IllegalStateException("Malformed pool snapshot");
            pools.add(new Candidate(HexUtil.encodeHexString(((ByteString) row.get(0)).getBytes()),
                    ((UnsignedInteger) row.get(1)).getValue(),
                    AccountStateCborCodec.decodePoolRegistration(((ByteString) row.get(2)).getBytes())));
        }
        return new LeiosStakeSnapshot(expectedEpoch, unsigned(data.get(2)), unsigned(data.get(3)), pools);
    }

    private static int unsigned(DataItem item) {
        return ((UnsignedInteger) item).getValue().intValueExact();
    }
}
