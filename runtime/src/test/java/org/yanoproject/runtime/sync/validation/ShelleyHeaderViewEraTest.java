package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.util.HexUtil;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The era of a chain-sync header envelope, {@code [variant, header bytes]}, by which {@code HaskellPolicy} picks the
 * header's length rule: the hard-fork combinator's variant counts from Byron at 0, CCL's era value from Byron at 1.
 */
class ShelleyHeaderViewEraTest {

    private static Era eraOf(String variant) {
        return ShelleyHeaderView.eraOf(CborSpan.of(HexUtil.decodeHexString(variant)));
    }

    @Test
    void theVariantNamesTheEraFromShelley() {
        assertThat(eraOf("01")).isEqualTo(Era.Shelley);
        assertThat(eraOf("04")).isEqualTo(Era.Alonzo);
        assertThat(eraOf("05")).isEqualTo(Era.Babbage);
        assertThat(eraOf("06")).isEqualTo(Era.Conway);
        assertThat(eraOf("07")).isEqualTo(Era.Dijkstra);
    }

    /** An era after the ones CCL knows is read as the newest, so never as Conway. */
    @Test
    void aLaterVariantIsTheNewestEra() {
        assertThat(eraOf("08")).isEqualTo(Era.Dijkstra);
        assertThat(eraOf("1b7fffffffffffffff")).isEqualTo(Era.Dijkstra);
    }

    @Test
    void aByronVariantIsNotAShelleyHeader() {
        assertThatThrownBy(() -> eraOf("00")).isInstanceOf(HeaderValidationFailure.class).hasMessageContaining("Byron");
    }
}
