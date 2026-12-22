package org.yanoproject.runtime.peer;

import org.yanoproject.api.config.YanoPropertyKeys;
import org.yanoproject.runtime.config.ResourceProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PeerSessionResourceProfileTest {

    @Test
    void headerBatchMustFitInTheRemainingNonceForecast() {
        assertThat(PeerSession.canBatchHeaders(6)).isFalse(); // k=4, f=1, 12-slot forecast
        assertThat(PeerSession.canBatchHeaders(99)).isFalse();
        assertThat(PeerSession.canBatchHeaders(100)).isTrue();
        assertThat(PeerSession.canBatchHeaders(3_240)).isTrue(); // Musashi
        assertThat(PeerSession.canBatchHeaders(Long.MAX_VALUE)).isTrue();
    }

    @AfterEach
    void clearProperty() {
        System.clearProperty(YanoPropertyKeys.BodyFetch.MAX_BATCH_SIZE);
    }

    @Test
    void lowMemoryProfileReducesBodyFetchBatchAndExplicitValueWins() {
        assertThat(PeerSession.configuredBodyFetchBatchSize(ResourceProfile.DEFAULT))
                .isEqualTo(5000);
        assertThat(PeerSession.configuredBodyFetchBatchSize(ResourceProfile.LOW_MEMORY))
                .isEqualTo(1000);

        System.setProperty(YanoPropertyKeys.BodyFetch.MAX_BATCH_SIZE, "256");
        assertThat(PeerSession.configuredBodyFetchBatchSize(ResourceProfile.LOW_MEMORY))
                .isEqualTo(256);
    }
}
