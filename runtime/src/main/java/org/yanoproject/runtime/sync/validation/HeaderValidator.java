package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.yaci.core.model.BlockHeader;

/**
 * Pluggable upstream header validation boundary.
 */
public interface HeaderValidator {
    HeaderValidationResult validateShelley(BlockHeader blockHeader, byte[] originalHeaderBytes);

    HeaderValidationSnapshot snapshot();

    default boolean requiresNonceForecast() {
        String level = snapshot().level();
        return HeaderValidationPipeline.PROFILE_PRAOS_LEDGER.equals(level)
                || HeaderValidationPipeline.PROFILE_PRAOS_LITE.equals(level);
    }

    static HeaderValidator none() {
        return new HeaderValidator() {
            @Override
            public HeaderValidationResult validateShelley(BlockHeader blockHeader, byte[] originalHeaderBytes) {
                return HeaderValidationResult.accepted("none");
            }

            @Override
            public HeaderValidationSnapshot snapshot() {
                return HeaderValidationSnapshot.none();
            }
        };
    }
}
