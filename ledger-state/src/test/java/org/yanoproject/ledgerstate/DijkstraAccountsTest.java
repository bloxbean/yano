package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.model.*;
import com.bloxbean.cardano.yaci.core.model.certs.*;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.account.AccountStateStore;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.events.RollbackEvent;
import org.yanoproject.ledgerstate.test.TestRocksDBHelper;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static java.math.BigInteger.*;
import static org.assertj.core.api.Assertions.*;

class DijkstraAccountsTest {
    private static final String KEY = "ab".repeat(28);
    private static final String REWARD = "e0" + KEY;

    @Test
    void persistent(@TempDir Path dir) throws Exception {
        try (var rocks = TestRocksDBHelper.create(dir)) {
            exercise(new DefaultAccountStateStore(rocks.db(), rocks.cfSupplier(),
                    LoggerFactory.getLogger(DijkstraAccountsTest.class), true));
        }
    }

    @Test
    void inMemory() {
        exercise(new InMemoryAccountStateStore());
    }

    private void exercise(AccountStateStore store) {
        var reg = RegCert.builder().stakeCredential(StakeCredential.builder()
                .type(StakeCredType.ADDR_KEYHASH).hash(KEY).build()).coin(ONE).build();
        var initial = TransactionBody.builder().txHash("01".repeat(32)).certificates(List.of(reg))
                .directDeposits(Map.of(REWARD, TEN)).build();
        store.applyBlock(event(1, initial, false));
        assertThat(store.getRewardBalance(0, KEY)).contains(TEN);
        var child = TransactionBody.builder().txHash("02".repeat(32))
                .withdrawals(Map.of(REWARD, TWO)).directDeposits(Map.of(REWARD, ONE)).build();
        var parent = TransactionBody.builder().txHash("03".repeat(32))
                .subTransactions(List.of(SubTransaction.builder().body(child).build()))
                .startingAccountBalanceIntervals(Map.of(REWARD, AccountBalanceInterval.builder().exact(TEN).build()))
                .accountBalanceIntervals(Map.of(REWARD, AccountBalanceInterval.builder()
                        .inclusiveLower(valueOf(9)).exclusiveUpper(TEN).build()))
                .withdrawals(Map.of(REWARD, ONE)).build();
        store.applyBlock(event(2, parent, true));
        assertThat(store.getRewardBalance(0, KEY)).contains(TEN);
        store.applyBlock(event(3, parent, false));
        assertThat(store.getRewardBalance(0, KEY)).contains(valueOf(8));
        store.rollbackTo(new RollbackEvent(new Point(2, "hash2"), true));
        assertThat(store.getRewardBalance(0, KEY)).contains(TEN);
        var outside = parent.toBuilder().accountBalanceIntervals(Map.of(REWARD,
                AccountBalanceInterval.builder().exclusiveUpper(valueOf(9)).build())).build();
        assertThatThrownBy(() -> store.applyBlock(event(3, outside, false)))
                .hasStackTraceContaining("outside requested interval");
        assertThat(store.getRewardBalance(0, KEY)).contains(TEN);
        var excess = parent.toBuilder().withdrawals(Map.of(REWARD, valueOf(9))).build();
        assertThatThrownBy(() -> store.applyBlock(event(3, excess, false)))
                .hasStackTraceContaining("exceeds starting balance");
        assertThat(store.getRewardBalance(0, KEY)).contains(TEN);

        // A zero withdrawal keeps the direct deposit, including when a child changes the balance.
        var zero = TransactionBody.builder().txHash("04".repeat(32)).withdrawals(Map.of(REWARD, ZERO)).build();
        store.applyBlock(event(3, zero, false));
        assertThat(store.getRewardBalance(0, KEY)).contains(TEN);
        store.applyBlock(event(4, parent.toBuilder().withdrawals(Map.of(REWARD, ZERO)).build(), false));
        assertThat(store.getRewardBalance(0, KEY)).contains(valueOf(9));
        store.rollbackTo(new RollbackEvent(new Point(3, "hash3"), true));
        assertThat(store.getRewardBalance(0, KEY)).contains(TEN);
    }

    private BlockAppliedEvent event(int n, TransactionBody tx, boolean invalid) {
        var block = Block.builder().era(Era.Dijkstra).transactionBodies(List.of(tx))
                .invalidTransactions(invalid ? List.of(0) : List.of()).build();
        return new BlockAppliedEvent(Era.Dijkstra, n, n, "hash" + n, block);
    }
}
