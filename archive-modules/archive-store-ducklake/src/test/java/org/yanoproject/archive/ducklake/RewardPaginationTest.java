package org.yanoproject.archive.ducklake;

import org.junit.jupiter.api.Test;
import org.yanoproject.archive.api.ArchiveDatasetId;
import org.yanoproject.archive.api.ArchivePageCursor;
import org.yanoproject.archive.api.ArchiveQuery;
import org.yanoproject.archive.api.ArchiveReadSession;
import org.yanoproject.archive.api.EpochRange;
import org.yanoproject.archive.api.internal.JdbcArchiveRepositorySet;

import java.sql.DriverManager;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class RewardPaginationTest {
    @Test
    void newestFirstAndCursorUseTheSameOrderEvenWhenOneEpochSpansPages() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:duckdb:"); var sql = db.createStatement()) {
            sql.execute("""
                    CREATE TABLE rewards AS SELECT 'x'::BLOB stake_credential, 'key' stake_credential_type,
                    'stake' stake_address, 'p'::BLOB pool_hash, 'leader' reward_type, e AS epoch,
                    e + 2 spendable_epoch, 1 amount, id source_id, 'h'::BLOB boundary_block_hash,
                    1 boundary_block_number, 1 boundary_slot, 1 boundary_block_time, uuid() archive_job_id
                    FROM (VALUES (17,'z'),(1524,'a'),(1524,'b'),(1524,'c')) AS payments(e,id)
                    """);
            sql.execute("CREATE TABLE coverage AS SELECT 1 projection_version, 'EPOCH' source_kind, 0 range_start,"
                    + " 1524 range_end, 'REWARD' dataset");
            var repo = new JdbcArchiveRepositorySet(ignored -> db, "", "coverage").records(ArchiveDatasetId.REWARD);
            var session = new ArchiveReadSession() {
                public long generation() { return 1; }
                public void close() {}
            };
            var range = new EpochRange(0, 1524);
            var desc = ArchivePageCursor.Order.DESC;
            var first = repo.query(session, new ArchiveQuery(range, Map.of(), desc, 2, Optional.empty()));
            assertThat(first.rows()).extracting(row -> row.value("source_id")).containsExactly("c", "b");
            var next = repo.query(session, new ArchiveQuery(range, Map.of(), desc, 2, first.nextCursor()));
            assertThat(next.rows()).extracting(row -> row.value("source_id")).containsExactly("a", "z");
            var offset = repo.query(session, new ArchiveQuery(range, Map.of(JdbcArchiveRepositorySet.OFFSET_FILTER, 2),
                    desc, 2, Optional.empty()));
            assertThat(offset.rows()).extracting(row -> row.value("source_id")).containsExactly("a", "z");
        }
    }
}
