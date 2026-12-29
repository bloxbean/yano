package org.yanoproject.runtime.sync.validation;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.BlockEnvelope;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockHeaderSerializer;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.runtime.validation.shadowsync.SyncBlock;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.runtime.sync.validation.HeaderValidationPipeline.STAGE_PROTOCOL_VIEW;

class DijkstraBlockTest {
    private static final String ANNOUNCING = "musashi-w49/block-31395";
    private static final String CERTIFYING = "musashi-w49/block-31396";
    private static final String INLINE = "musashi-w49/block-31573";
    private static final String SPEND = "devnet-11.2.0/spend";

    @Test
    void rankingBlockCountIsBoundedBeforeLedgerExecution() throws IOException {
        var root = CborSpan.of(fixture(INLINE));
        var transactions = root.get(1).get(1).get(0);
        for (var prefix : List.of("99ffff", "9f")) {
            boolean indefinite = prefix.equals("9f");
            String item = "84a3008001800200a0f6f5";
            String suffix = indefinite ? "ff" : "";
            byte[] limit = HexUtil.decodeHexString(prefix + item.repeat(65_535) + suffix);
            byte[] excess = HexUtil.decodeHexString((indefinite ? prefix : "9a00010000") + item.repeat(65_536) + suffix);
            var atLimit = root.replacing(List.of(transactions), List.of(limit));
            var overLimit = root.replacing(List.of(transactions), List.of(excess));
            DijkstraBody.read(RawBlock.of(atLimit));
            assertThatThrownBy(() -> DijkstraBody.read(RawBlock.of(overLimit))).hasMessageContaining("65535");
        }
        DijkstraBody.checkEnvelope(12, false, false, false, 0);
    }

    @Test
    void referenceHeadersAndBodiesVerifyAcrossTheForkAndBothLayouts() throws IOException {
        var signatures = HeaderValidationPipeline.forProfile("header-signature", 129600, 62);
        for (String name : List.of("devnet-11.2.0/before", "devnet-11.2.0/after", SPEND,
                "dijkstranet-11.2.0/block-64739", ANNOUNCING, CERTIFYING, INLINE)) {
            byte[] bytes = fixture(name);
            var raw = RawBlock.of(bytes);
            var header = raw.header().bytes();
            int index = raw.era() == Era.Dijkstra ? 7 : 6;
            var result = validate(signatures, header, index);
            assertThat(result.accepted()).as("%s %s", name, result).isTrue();
            assertThat(result.acceptedStages()).contains("kes-signature", "opcert-signature");
            if (index == 7) DijkstraBody.verify(bytes, HexUtil.encodeHexString(raw.rawHeader().hash()));
            var parsed = SyncBlock.parse(bytes);
            assertThat(parsed.body().hashMatches()).isTrue();
            assertThat(parsed.body().sizeMatches()).isTrue();
        }
    }

    @Test
    void producerSupportIsALowerBoundOnLeiosAndConwayCanAdvertiseDijkstra() throws IOException {
        var protocol = protocolView(12, 0);
        for (int major : List.of(11, 12, 13)) {
            byte[] header = RawBlock.of(fixture(INLINE)).header().bytes();
            var root = CborSpan.of(header);
            header = root.replacing(List.of(root.get(0).get(9)), List.of(new byte[]{(byte) 0x82, (byte) major, 7}));
            var result = validate(protocol, header, 7);
            assertThat(result.accepted()).as("%s", result).isEqualTo(major >= 12);
            assertThat(validate(protocolView(10, 0), header, 7).accepted()).isFalse();
        }
        var before = RawBlock.of(getClass().getResourceAsStream("/dijkstra/testnet-64738.cbor").readAllBytes());
        assertThat(before.rawHeader().protocolMajor()).isEqualTo(12);
        assertThat(validate(protocolView(11, 0), before.header().bytes(), 6).accepted()).isTrue();
        assertThat(validate(protocolView(10, 0), before.header().bytes(), 6).accepted()).isFalse();
        var legacy = RawBlock.of(fixture(SPEND)).header().bytes();
        assertThat(validate(protocolView(11, 0), legacy, 7).accepted()).isFalse();
    }

    @Test
    void ordinaryHeadersCanAdvertiseDifferentSoftwareVersionsAcrossTheFork() throws IOException {
        var signatures = HeaderValidationPipeline.forProfile("header-signature", 129600, 62);
        // Dijkstra testnet block 0 advertises 11.2 while the published Shelley genesis sets 11.0.
        var conway = RawBlock.of(fixture("testnet-0")).header().bytes();
        assertThat(validate(signatures, conway, 6).accepted()).isTrue();
        assertThat(validate(protocolView(11, 0), conway, 6).accepted()).isTrue();
        assertThat(validate(protocolView(12, 0), conway, 6).accepted()).isFalse();

        // At block 64,973 the ordinary Dijkstra header reports 12.69 under ledger protocol 12.0.
        var dijkstra = RawBlock.of(fixture("testnet-64973")).header().bytes();
        assertThat(validate(signatures, dijkstra, 7).accepted()).isTrue();
        assertThat(validate(protocolView(12, 0), dijkstra, 7).accepted()).isTrue();
        assertThat(validate(protocolView(11, 0), dijkstra, 7).accepted()).isFalse();
    }

    @Test
    void onlyDijkstraAcceptsIndefinitePraosRecordsAcrossTheFork() throws IOException {
        // Both sides advertise PV12. The enclosing era chooses the decoder.
        for (String name : List.of("testnet-64738", "testnet-64973")) {
            var header = RawBlock.of(fixture(name)).header();
            var body = header.get(0);
            var indefiniteBody = header.replacing(List.of(body), List.of(indefiniteArray(body)));
            for (byte[] encoded : List.of(indefiniteArray(header), indefiniteBody)) {
                assertThat(validate(protocolView(11, 0), encoded, 6).accepted()).isFalse();
                assertThat(validate(protocolView(12, 0), encoded, 7).accepted()).isTrue();
            }
        }
    }

    @Test
    void dijkstraAllowsAnIndefiniteVrfPairButRequiresExactly64OutputBytes() throws IOException {
        var header = RawBlock.of(fixture("testnet-64973")).header();
        var vrf = header.get(0).get(5);
        var encoded = header.replacing(List.of(vrf), List.of(indefiniteArray(vrf)));
        assertThat(DijkstraBody.readHeader(CborSpan.of(encoded)).vrfResult().orElseThrow().output()).hasSize(64);
        for (int length : List.of(63, 65)) {
            var output = new byte[length + 2];
            output[0] = 0x58;
            output[1] = (byte) length;
            var invalid = header.replacing(List.of(vrf.get(0)), List.of(output));
            assertThatThrownBy(() -> DijkstraBody.readHeader(CborSpan.of(invalid)))
                    .hasMessageContaining("VRF output of " + length + " bytes");
        }
    }

    @Test
    void dijkstraStillRequiresDefiniteByteStringsForKeys() throws IOException {
        // cardano-ledger-binary 1.10.3.0, Decoder.hs:354-362. The older PV12 dataset allows chunks.
        var header = RawBlock.of(fixture("testnet-64973")).header();
        var key = header.get(0).get(4);
        byte[] chunked = HexUtil.decodeHexString("5f" + HexUtil.encodeHexString(key.bytes()) + "ff");
        byte[] encoded = header.replacing(List.of(key), List.of(chunked));
        assertThatThrownBy(() -> DijkstraBody.readHeader(CborSpan.of(encoded)))
                .hasMessageContaining("indefinite-length byte string");
    }

    private static byte[] indefiniteArray(CborSpan array) {
        byte[] encoded = Arrays.copyOf(array.bytes(), array.length() + 1);
        encoded[0] = (byte) 0x9f;
        encoded[encoded.length - 1] = (byte) 0xff;
        return encoded;
    }

    @Test
    void rejectsWrongChainSyncEraAndDamagedSignature() throws IOException {
        byte[] header = RawBlock.of(fixture(ANNOUNCING)).header().bytes();
        var signatures = HeaderValidationPipeline.forProfile("header-signature", 129600, 62);
        for (int index : List.of(6, 8)) assertThat(validate(signatures, header, index).accepted()).isFalse();
        header[header.length - 1] ^= 1;
        assertThat(validate(signatures, header, 7).stage()).isEqualTo("kes-signature");
    }

    @Test
    void bareUnifiedBlockNeedsItsEraAndKeepsTheOriginalTransactionAndFlag() throws IOException {
        byte[] bytes = fixture(SPEND);
        byte[] bare = BlockEnvelope.of(bytes).block().bytes();
        assertThatThrownBy(() -> SyncBlock.parse(bare)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SyncBlock.parse(bytes, Era.Conway)).isInstanceOf(IllegalArgumentException.class);
        var parsed = SyncBlock.parse(bare, Era.Dijkstra);
        assertThat(parsed.txIds()).containsExactly("c302d1c921362818bdf846f6faea6ed55a54188836d0f696b12c210b6b08b8e1");
        var raw = RawBlock.of(bytes);
        assertThat(parsed.txs().getFirst()).isEqualTo(raw.transaction(0).bytes());
        assertThat(parsed.phase2Invalid(0)).isFalse();
        var point = HexUtil.encodeHexString(raw.rawHeader().hash());
        int flag = raw.transaction(0).get(3).offset();
        bytes[flag] = (byte) 0xf4;
        assertThat(SyncBlock.parse(bytes).phase2Invalid(0)).isTrue();
        assertThat(SyncBlock.parse(bytes).body().hashMatches()).isFalse();
        assertThatThrownBy(() -> DijkstraBody.verify(bytes, point)).hasMessageContaining("body hash");
        bytes[flag] = (byte) 0xf6;
        assertThatThrownBy(() -> SyncBlock.parse(bytes)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void certifierCommitsToItsOwnBodyAndCannotCarryInlineTransactions() throws IOException {
        byte[] bytes = fixture(CERTIFYING);
        var block = SyncBlock.parse(bytes);
        assertThat(block.body().actualSize()).isEqualTo(73);
        assertThat(block.txs()).isEmpty();
        var root = CborSpan.of(bytes);
        var header = root.get(1).get(0).get(0);
        var body = root.get(1).get(1);
        var txs = BlockEnvelope.of(fixture(INLINE)).block().get(1).get(0);
        byte[] mixed = root.replacing(List.of(body.get(0)), List.of(txs.bytes()));
        assertThatThrownBy(() -> SyncBlock.parse(mixed)).hasMessageContaining("inline");
        bytes[header.get(10).offset()] = (byte) 0xf4;
        assertThatThrownBy(() -> SyncBlock.parse(bytes)).hasMessageContaining("flag");
        bytes[header.get(10).offset()] = (byte) 0xf5;
        bytes[body.get(1).get(1).offset() + 3] ^= 1;
        assertThat(SyncBlock.parse(bytes).body().hashMatches()).isFalse();
    }

    @Test
    void announcedCertificateCannotBeMissingEvenWithAValidInlineBody() throws IOException {
        var bytes = fixture(INLINE);
        var header = CborSpan.of(bytes).get(1).get(0).get(0);
        assertThat(header.get(10).asBoolean()).isFalse();
        bytes[header.get(10).offset()] = (byte) 0xf5;
        assertThatThrownBy(() -> SyncBlock.parse(bytes)).hasMessageContaining("flag");
    }

    // BbodySpec records the latest announcement, including a new one carried by a certifying block.
    @Test
    void successorAnnouncesItsOwnReferencesAndAnInlineBlockCanClearTheAnnouncement() throws Exception {
        var first = RawBlock.of(fixture(ANNOUNCING));
        var next = RawBlock.of(fixture(CERTIFYING));
        var prior = DijkstraBody.read(first).verifiedHeader();
        var successor = DijkstraBody.read(next).verifiedHeader();
        assertThat(successor.prevHash().orElseThrow()).containsExactly(prior.hash());
        assertThat(next.leiosCertificate()).isPresent();
        assertThat(successor.ebReferencesAnnouncement().orElseThrow().hash())
                .isNotEqualTo(prior.ebReferencesAnnouncement().orElseThrow().hash());
        var inline = RawBlock.of(fixture(INLINE));
        var header = DijkstraBody.read(inline).verifiedHeader();
        assertThat(header.ebReferencesAnnouncement()).isEmpty();
        var committee = new LeiosCommittee(LeiosVoteFixture.epoch30Snapshot());
        assertThatThrownBy(() -> committee.certify(inline, header.slot() + 1, List.of(),
                LeiosVoteFixture.enactedParameters(), 1000, LeiosVoteFixture::musashiEpoch))
                .hasMessageContaining("No announcement");
    }

    @Test
    void aCertificateNeedsAnAnnouncementEvenWhenItsParentHashMatches() throws Exception {
        // Exercise the committee check after header validation. Keep both body commitments intact.
        var parentBytes = CborSpan.of(fixture(ANNOUNCING));
        var announcement = parentBytes.get(1).get(0).get(0).get(11);
        var parent = RawBlock.of(parentBytes.replacing(List.of(announcement), List.of(new byte[]{(byte) 0xf6})));
        var childBytes = CborSpan.of(fixture(CERTIFYING));
        var previous = childBytes.get(1).get(0).get(0).get(2);
        var child = RawBlock.of(childBytes.replacing(List.of(previous),
                List.of(CborSerializationUtil.serialize(new ByteString(parent.rawHeader().hash())))));
        assertThat(child.rawHeader().prevHash().orElseThrow()).containsExactly(parent.rawHeader().hash());
        var committee = new LeiosCommittee(LeiosVoteFixture.epoch30Snapshot());
        assertThatThrownBy(() -> committee.verify(parent, child, LeiosVoteFixture.enactedParameters(),
                1000, LeiosVoteFixture::musashiEpoch)).hasMessageContaining("Wrong announcing block");
    }

    @Test
    void malformedAnnouncementAndCertificateLengthsFailBeforeLedgerValidation() throws IOException {
        var parent = CborSpan.of(fixture(ANNOUNCING));
        var hash = parent.get(1).get(0).get(0).get(11).get(0);
        byte[] badParent = parent.replacing(List.of(hash), List.of(new byte[]{0x41, 0}));
        assertThatThrownBy(() -> SyncBlock.parse(badParent)).isInstanceOf(IllegalArgumentException.class);
        var child = CborSpan.of(fixture(CERTIFYING));
        var signature = child.get(1).get(1).get(1).get(1);
        byte[] badChild = child.replacing(List.of(signature), List.of(new byte[]{0x41, 0}));
        assertThatThrownBy(() -> SyncBlock.parse(badChild)).hasMessageContaining("certificate length");
    }

    @Test
    void sizeAndPointAreCheckedIndependently() throws IOException {
        byte[] bytes = fixture(INLINE);
        assertThatThrownBy(() -> DijkstraBody.verify(bytes, "00")).hasMessageContaining("header hash");
        var size = RawBlock.of(bytes).rawHeader().bodySpan().get(6);
        bytes[size.offset() + size.length() - 1] ^= 1;
        String point = HexUtil.encodeHexString(RawBlock.of(bytes).rawHeader().hash());
        assertThat(SyncBlock.parse(bytes).body().sizeMatches()).isFalse();
        assertThatThrownBy(() -> DijkstraBody.verify(bytes, point)).hasMessageContaining("body size");
    }

    private static HeaderValidator protocolView(int major, int minor) {
        return HeaderValidationPipeline.builder().ledgerViewProvider(new HeaderValidationLedgerViewProvider() {
            @Override
            public Optional<ProtocolView> protocolViewFor(ShelleyHeaderView header) {
                return Optional.of(new ProtocolView(1, major, minor, null));
            }
        }).useDefault(STAGE_PROTOCOL_VIEW).build();
    }

    private static HeaderValidationResult validate(HeaderValidator validator, byte[] header, int index) {
        var inner = new ByteString(header);
        inner.setTag(24);
        var wrapper = new Array().add(new UnsignedInteger(index)).add(inner);
        return validator.validateShelley(BlockHeaderSerializer.INSTANCE.deserializeDI(inner),
                CborSerializationUtil.serialize(wrapper));
    }

    private static byte[] fixture(String name) throws IOException {
        try (var stream = DijkstraBlockTest.class.getResourceAsStream("/dijkstra/" + name + ".cbor")) {
            return stream.readAllBytes();
        }
    }
}
