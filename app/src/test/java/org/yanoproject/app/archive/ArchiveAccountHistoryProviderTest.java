package org.yanoproject.app.archive;

import org.yanoproject.archive.api.ArchiveBackend;
import org.yanoproject.archive.api.ArchiveCoverage;
import org.yanoproject.archive.api.ArchiveDatasetId;
import org.yanoproject.archive.api.ArchivePageCursor;
import org.yanoproject.archive.api.ArchiveQuery;
import org.yanoproject.archive.api.ArchiveQueryResult;
import org.yanoproject.archive.api.ArchiveReadSession;
import org.yanoproject.archive.api.ArchiveRecord;
import org.yanoproject.archive.api.ArchiveRepository;
import org.yanoproject.archive.api.ArchiveRepositorySet;
import org.yanoproject.archive.api.EpochRange;
import org.yanoproject.archive.api.internal.JdbcArchiveRepositorySet;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ArchiveAccountHistoryProviderTest {

    @Test
    void rewardHistoryFetchesOnlyTheRequestedPage() {
        var service = mock(HistoryArchiveService.class);
        var backend = mock(ArchiveBackend.class);
        var read = mock(ArchiveReadSession.class);
        var repos = mock(ArchiveRepositorySet.class);
        @SuppressWarnings("unchecked")
        ArchiveRepository<ArchiveRecord> rewards = mock(ArchiveRepository.class);
        var range = new EpochRange(1, 1526);
        var coverage = new ArchiveCoverage(ArchiveDatasetId.REWARD, 4, 1, List.of(range));
        when(service.backend()).thenReturn(Optional.of(backend));
        when(backend.openReadSession()).thenReturn(read);
        when(backend.coverage(read, ArchiveDatasetId.REWARD)).thenReturn(coverage);
        when(backend.repositories()).thenReturn(repos);
        when(repos.records(ArchiveDatasetId.REWARD)).thenReturn(rewards);
        when(rewards.query(eq(read), any())).thenAnswer(call -> {
            ArchiveQuery query = call.getArgument(1);
            assertThat(query.order()).isEqualTo(ArchivePageCursor.Order.DESC);
            assertThat(query.filters()).containsEntry(JdbcArchiveRepositorySet.OFFSET_FILTER, 200L);
            assertThat(query.limit()).isEqualTo(100);
            var payment = new ArchiveRecord("rewards", Map.of("epoch", 1524L, "amount", 491L,
                    "reward_type", "leader", "boundary_slot", 131846405L));
            return new ArchiveQueryResult<>(List.of(payment), coverage, true, Optional.empty());
        });
        var provider = new ArchiveAccountHistoryProvider(service);
        var result = provider.getRewards(0, "00".repeat(28), 3, 100, "desc");
        assertThat(result).singleElement().satisfies(row -> assertThat(row.earnedEpoch()).isEqualTo(1524));
        verify(rewards).query(eq(read), any());
        verifyNoMoreInteractions(rewards);
    }

    @Test
    void anEmptyCoverageIsReportedRatherThanAnsweredAsAbsent() {
        HistoryArchiveService service = mock(HistoryArchiveService.class);
        ArchiveBackend backend = mock(ArchiveBackend.class);
        ArchiveReadSession read = mock(ArchiveReadSession.class);
        HistoryArchiveService.QueryLease lease = mock(HistoryArchiveService.QueryLease.class);

        when(service.openQueryLease()).thenReturn(lease);
        when(service.backend()).thenReturn(Optional.of(backend));
        when(backend.openReadSession()).thenReturn(read);
        when(backend.coverage(read, ArchiveDatasetId.REWARD)).thenReturn(
                new ArchiveCoverage(ArchiveDatasetId.REWARD, 4, 1, List.of()));
        ArchiveAccountHistoryProvider provider = new ArchiveAccountHistoryProvider(service);

        assertThatThrownBy(() -> provider.getRewards(0, "00".repeat(28), 1, 20, "asc"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("history coverage is incomplete");
        // ADR-039 Phase 7a removed hot-history promotion. There is no near-tip buffer to
        // consult, so an uncovered range must surface as "incomplete" rather than as no rows.
    }
}
