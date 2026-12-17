package org.yanoproject.ledgerstate.governance;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;
import org.yanoproject.ledgerstate.governance.model.CommitteeMemberRecord;
import org.yanoproject.ledgerstate.test.TestRocksDBHelper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConwayGenesisBootstrapTest {

    private static final String COLD = "c1".repeat(28);

    @TempDir
    Path tempDir;

    private TestRocksDBHelper rocks;

    @BeforeEach
    void setUp() throws Exception {
        rocks = TestRocksDBHelper.create(tempDir);
    }

    @AfterEach
    void tearDown() {
        rocks.close();
    }

    @Test
    void genesisCommitteeMemberWithTermZeroIsAConfigurationError() throws Exception {
        // Yano tells a member from a pre-enrollment placeholder (term 0) by its term; on-chain terms are >= 1.
        ConwayGenesisBootstrap bootstrap = bootstrapFor(0);

        try (WriteBatch batch = new WriteBatch()) {
            assertThatThrownBy(() -> bootstrap.bootstrap(0, batch, new ArrayList<>()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("keyHash-" + COLD)
                    .hasMessageContaining("at least 1");
        }
    }

    @Test
    void genesisCommitteeMemberWithATermIsStored() throws Exception {
        ConwayGenesisBootstrap bootstrap = bootstrapFor(100);

        try (WriteBatch batch = new WriteBatch()) {
            assertThat(bootstrap.bootstrap(0, batch, new ArrayList<>())).isTrue();
        }
    }

    @Test
    void directStartPreservesFirstEpochHotKey() throws Exception {
        assertBootstrapPreserves(CommitteeMemberRecord.noHotKey(0).withHotKey(1, "be".repeat(28)));
    }

    @Test
    void directStartPreservesFirstEpochResignation() throws Exception {
        assertBootstrapPreserves(CommitteeMemberRecord.noHotKey(0).asResigned());
    }

    private void assertBootstrapPreserves(CommitteeMemberRecord prior) throws Exception {
        var bootstrap = bootstrapFor(100);
        var store = rocks.governanceStore();
        try (var options = new WriteOptions(); var first = new WriteBatch(); var boundary = new WriteBatch()) {
            store.storeCommitteeMember(0, COLD, prior, first, new ArrayList<>());
            rocks.db().write(options, first);
            assertThat(bootstrap.bootstrap(0, boundary, new ArrayList<>())).isTrue();
            rocks.db().write(options, boundary);
        }
        assertThat(store.getCommitteeMember(0, COLD)).contains(
                new CommitteeMemberRecord(prior.hotCredType(), prior.hotHash(), 100, prior.resigned()));
    }

    private ConwayGenesisBootstrap bootstrapFor(int term) throws Exception {
        Path genesis = tempDir.resolve("conway-genesis.json");
        Files.writeString(genesis, """
                {"committee": {"members": {"keyHash-%s": %d}, "threshold": {"numerator": 2, "denominator": 3}}}
                """.formatted(COLD, term));
        return new ConwayGenesisBootstrap(rocks.governanceStore(), genesis.toString());
    }
}
