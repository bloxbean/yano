package org.yanoproject.ledgerstate.governance.epoch;

import com.bloxbean.cardano.yaci.core.model.DrepVoteThresholds;
import com.bloxbean.cardano.yaci.core.model.PoolVotingThresholds;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.era.EraProvider;
import org.yanoproject.ledgerstate.EpochParamTracker;
import org.yanoproject.ledgerstate.governance.GovernanceStateStore;
import org.yanoproject.ledgerstate.governance.GovernanceCborCodec.CommitteeThreshold;
import org.yanoproject.ledgerstate.governance.model.CommitteeMemberRecord;
import org.yanoproject.ledgerstate.test.TestRocksDBHelper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class GovernanceEpochProcessorTest {

    @TempDir Path tempDir;

    @Test
    void replayRestoresConwayCommitteeAfterDiscardedFirstBoundary() throws Exception {
        Path genesis = tempDir.resolve("conway.json");
        Files.writeString(genesis, """
                {"committee":{"members":{},"threshold":{"numerator":0,"denominator":1}}}
                """);
        try (var rocks = TestRocksDBHelper.create(tempDir); var options = new WriteOptions()) {
            var store = rocks.governanceStore();
            var processor = new GovernanceEpochProcessor(rocks.db(), rocks.cfState(), rocks.cfDelta(), store,
                    null, null, null, null, null, zeroProvider(), null, null, null, null, genesis.toString());
            processor.setEraProvider(new EraProvider() {
                @Override public Integer resolveFirstConwayEpochOrNull() { return 0; }
            });
            try (var discarded = new WriteBatch()) {
                processor.bootstrapConway(1, discarded, new ArrayList<>());
            }
            assertThat(store.getCommitteeThreshold()).isEmpty();
            try (var replay = new WriteBatch()) {
                processor.bootstrapConway(1, replay, new ArrayList<>());
                rocks.db().write(options, replay);
            }
            assertThat(store.getCommitteeThreshold()).contains(new CommitteeThreshold(BigInteger.ZERO, BigInteger.ONE));
            try (var later = new WriteBatch()) {
                processor.bootstrapConway(2, later, new ArrayList<>());
                assertThat(later.count()).isZero();
            }
        }
    }

    @Test
    @DisplayName("Governance reward archive rows preserve same-account proposal sources")
    void governanceRewardArchiveRows_preserveSameAccountProposalSources() {
        String transaction = "11".repeat(32);
        String rewardAccount = "e0" + "22".repeat(28);
        BigInteger deposit = BigInteger.valueOf(100_000_000_000L);

        var first = GovernanceEpochProcessor.governanceArchiveRow(
                "governance-refund", new GovActionId(transaction, 0), rewardAccount, deposit);
        var second = GovernanceEpochProcessor.governanceArchiveRow(
                "governance-refund", new GovActionId(transaction, 1), rewardAccount, deposit);

        assertThat(first.rewardAccount()).isEqualTo(second.rewardAccount());
        assertThat(first.amount()).isEqualTo(deposit);
        assertThat(second.amount()).isEqualTo(deposit);
        assertThat(first.sourceId()).isEqualTo("governance-refund:" + transaction + "#0");
        assertThat(second.sourceId()).isEqualTo("governance-refund:" + transaction + "#1");
    }

    @Test
    @DisplayName("Ratification active check uses previous epoch boundary semantics")
    void drepActiveForRatification_usesPreviousEpoch() {
        assertThat(GovernanceEpochProcessor.isDRepActiveForRatification(961, 962, 10)).isTrue();
        assertThat(GovernanceEpochProcessor.isDRepActiveForRatification(960, 962, 10)).isFalse();
        assertThat(GovernanceEpochProcessor.isDRepActiveForRatification(961, 962, 12)).isFalse();
        assertThat(GovernanceEpochProcessor.isDRepActiveForRatification(962, 962, 12)).isTrue();
    }

    @Test
    @DisplayName("Export active check expires after the expiry epoch")
    void drepActiveForExport_expiresAfterExpiryEpoch() {
        assertThat(GovernanceEpochProcessor.isDRepActiveForExport(961, 961)).isTrue();
        assertThat(GovernanceEpochProcessor.isDRepActiveForExport(961, 962)).isFalse();
        assertThat(GovernanceEpochProcessor.isDRepActiveForExport(962, 962)).isTrue();
    }

    @Test
    @DisplayName("Dormant flush does not revive already-expired DReps")
    void dormantFlush_nonRevivalGuard() {
        // Already-expired DRep: actualExpiry 960 < currentEpoch 962 → keep stored.
        assertThat(GovernanceEpochProcessor.applyDormantFlushNonRevivalGuard(959, 1, 962)).isEqualTo(959);
        // Preview-967 drift pattern: stored=960, numDormant=1 at boundary 961→962
        // (currentEpoch = newEpoch = 962 per Haskell Certs.hs). actualExpiry 961 < 962 → keep 960.
        assertThat(GovernanceEpochProcessor.applyDormantFlushNonRevivalGuard(960, 1, 962)).isEqualTo(960);
        // Still-active DRep: actualExpiry ≥ currentEpoch → bump proceeds.
        assertThat(GovernanceEpochProcessor.applyDormantFlushNonRevivalGuard(961, 1, 961)).isEqualTo(962);
    }

    @Test
    @DisplayName("Committee size params use effective tracker values before genesis fallback")
    void committeeSizeParams_trackerWins() {
        EpochParamProvider genesisProvider = new EpochParamProvider() {
            @Override
            public BigInteger getKeyDeposit(long epoch) {
                return BigInteger.ZERO;
            }

            @Override
            public BigInteger getPoolDeposit(long epoch) {
                return BigInteger.ZERO;
            }

            @Override
            public int getCommitteeMinSize(long epoch) {
                return 7;
            }

            @Override
            public int getCommitteeMaxTermLength(long epoch) {
                return 146;
            }
        };
        EpochParamTracker tracker = new EpochParamTracker(genesisProvider, true) {
            @Override
            public int getCommitteeMinSize(long epoch) {
                return 3;
            }

            @Override
            public int getCommitteeMaxTermLength(long epoch) {
                return 90;
            }
        };
        GovernanceEpochProcessor processor = new GovernanceEpochProcessor(
                null, null, null, null, null, null, null, null, null,
                genesisProvider, tracker, null, null, null, null);

        assertThat(processor.resolveCommitteeMinSize(251)).isEqualTo(3);
        assertThat(processor.resolveCommitteeMaxTermLength(251)).isEqualTo(90);
    }

    @Test
    @DisplayName("Committee state stays normal for present committee even when all members are inactive")
    void committeeState_presentButInactiveIsNormal() throws Exception {
        GovernanceEpochProcessor processor = new GovernanceEpochProcessor(
                null, null, null, null, null, null, null, null, null,
                zeroProvider(), null, null, null, null, null);
        Map<GovernanceStateStore.CredentialKey, CommitteeMemberRecord> members = new HashMap<>();
        members.put(new GovernanceStateStore.CredentialKey(0, "cold"),
                new CommitteeMemberRecord(0, "hot", 232, true));

        Method method = GovernanceEpochProcessor.class.getDeclaredMethod("resolveCommitteeState", Map.class, int.class);
        method.setAccessible(true);

        assertThat(method.invoke(processor, members, 232)).isEqualTo("NORMAL");
        assertThat(method.invoke(processor, members, 233)).isEqualTo("NORMAL");
    }

    @Test
    @DisplayName("Committee state follows explicit committeePresent flag")
    void committeeState_absentFlagIsNoConfidence() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            GovernanceStateStore store = rocks.governanceStore();
            try (WriteBatch batch = new WriteBatch(); var writeOptions = new org.rocksdb.WriteOptions()) {
                store.storeCommitteePresent(false, batch, new ArrayList<>());
                rocks.db().write(writeOptions, batch);
            }

            GovernanceEpochProcessor processor = new GovernanceEpochProcessor(
                    rocks.db(), rocks.cfState(), rocks.cfDelta(), store,
                    null, null, null, null, null,
                    zeroProvider(), null, null, null, null, null);

            Method method = GovernanceEpochProcessor.class.getDeclaredMethod("resolveCommitteeState", Map.class, int.class);
            method.setAccessible(true);

            assertThat(method.invoke(processor, Map.of(), 3)).isEqualTo("NO_CONFIDENCE");
        }
    }

    @Test
    @DisplayName("Empty committee member set is not itself no-confidence")
    void committeeState_emptyMembersNormal() throws Exception {
        GovernanceEpochProcessor processor = new GovernanceEpochProcessor(
                null, null, null, null, null, null, null, null, null,
                zeroProvider(), null, null, null, null, null);

        Method method = GovernanceEpochProcessor.class.getDeclaredMethod("resolveCommitteeState", Map.class, int.class);
        method.setAccessible(true);

        assertThat(method.invoke(processor, Map.of(), 3)).isEqualTo("NORMAL");
    }

    /**
     * Regression guard: the preview epoch-967 bug was caused by a hardcoded 0.67 literal
     * in resolveDRepThresholds' fallback branch being used instead of the Conway genesis
     * ppGovGroup (0.75). This source-level test fails the build if any hardcoded numeric
     * BigDecimal threshold value creeps back into GovernanceEpochProcessor.
     * <p>
     * The only allowed BigDecimal literals in this file are constants sourced from other
     * code (BigDecimal.ZERO / ONE / TEN), never "0.67" / "0.75" / "0.60" etc.
     */
    @Test
    @DisplayName("GovernanceEpochProcessor source must not contain hardcoded threshold literals")
    void governanceEpochProcessor_hasNoHardcodedThresholdLiterals() throws Exception {
        Path src = Paths.get("src/main/java/org/yanoproject/ledgerstate/governance/epoch/GovernanceEpochProcessor.java");
        if (!Files.exists(src)) {
            // running from repo root vs module dir
            src = Paths.get("ledger-state").resolve(src);
        }
        assertThat(Files.exists(src))
                .as("source file must be resolvable from either repo root or module dir; " +
                        "a silent miss would let hardcoded literals slip past the guard")
                .isTrue();
        String source = Files.readString(src);

        // Detect any 'new BigDecimal("0.xx")' or 'new BigDecimal("0.60")' etc. literals
        // that look like voting-threshold values (0.40–0.99). Also catches the
        // committee-threshold shape "0.667" (2/3) — see preview-967 bug-class.
        Pattern pattern = Pattern.compile("new\\s+BigDecimal\\s*\\(\\s*\"(0\\.[4-9]\\d{0,3})\"");
        Matcher m = pattern.matcher(source);
        StringBuilder offenders = new StringBuilder();
        while (m.find()) {
            offenders.append("  ").append(m.group()).append('\n');
        }
        assertThat(offenders.toString())
                .as("No threshold-shaped BigDecimal literals allowed in GovernanceEpochProcessor. " +
                        "Thresholds must come from Conway genesis / EpochParamTracker / governanceStore, " +
                        "not hardcoded fallbacks. Offending literals:\n" + offenders)
                .isEmpty();
    }

    // ============================================================
    // Behavioral tests for buildDRepThresholdMap / buildSPOThresholdMap
    //
    // These are the pure thresholds-resolution helpers. The instance methods
    // resolveDRepThresholds / resolveSPOThresholds delegate to these after
    // looking up effective thresholds from tracker → provider.
    // ============================================================

    @Test
    @DisplayName("buildDRepThresholdMap: bootstrap phase returns 0 for every action type")
    void buildDRepThresholdMap_bootstrap_allZero() {
        Map<GovActionType, BigDecimal> map = GovernanceEpochProcessor.buildDRepThresholdMap(
                /*isBootstrapPhase*/ true, null);
        for (GovActionType type : GovActionType.values()) {
            assertThat(map.get(type))
                    .as("bootstrap threshold for " + type)
                    .isEqualByComparingTo("0");
        }
    }

    @Test
    @DisplayName("buildDRepThresholdMap: non-bootstrap + null thresholds → every action 1.0 (fail-safe)")
    void buildDRepThresholdMap_nullThresholds_failSafe() {
        Map<GovActionType, BigDecimal> map = GovernanceEpochProcessor.buildDRepThresholdMap(
                /*isBootstrapPhase*/ false, null);
        for (GovActionType type : GovActionType.values()) {
            assertThat(map.get(type))
                    .as("fail-safe threshold for " + type +
                            " must be 1.0 — reverting to hardcoded 0.67 would regress preview-967")
                    .isEqualByComparingTo("1");
        }
    }

    @Test
    @DisplayName("buildDRepThresholdMap: real preview thresholds produce exact Cardano spec values")
    void buildDRepThresholdMap_previewThresholds_correctValues() {
        // These are the exact values from preview's conway-genesis.json (verified by
        // ConwayGenesisParserTest.realPreviewConwayGenesisFilesAreParseable).
        DrepVoteThresholds preview = DrepVoteThresholds.builder()
                .dvtMotionNoConfidence(ratio(67, 100))      // 0.67
                .dvtCommitteeNormal(ratio(67, 100))         // 0.67
                .dvtCommitteeNoConfidence(ratio(6, 10))     // 0.6
                .dvtUpdateToConstitution(ratio(75, 100))    // 0.75
                .dvtHardForkInitiation(ratio(6, 10))        // 0.6
                .dvtPPNetworkGroup(ratio(67, 100))          // 0.67
                .dvtPPEconomicGroup(ratio(67, 100))         // 0.67
                .dvtPPTechnicalGroup(ratio(67, 100))        // 0.67
                .dvtPPGovGroup(ratio(75, 100))              // 0.75 — the preview-967 fix
                .dvtTreasuryWithdrawal(ratio(67, 100))      // 0.67
                .build();

        Map<GovActionType, BigDecimal> map = GovernanceEpochProcessor.buildDRepThresholdMap(
                /*isBootstrapPhase*/ false, preview);

        assertThat(map.get(GovActionType.NO_CONFIDENCE)).isEqualByComparingTo("0.67");
        assertThat(map.get(GovActionType.UPDATE_COMMITTEE)).isEqualByComparingTo("0.67");
        assertThat(map.get(GovActionType.NEW_CONSTITUTION)).isEqualByComparingTo("0.75");
        assertThat(map.get(GovActionType.HARD_FORK_INITIATION_ACTION)).isEqualByComparingTo("0.6");
        assertThat(map.get(GovActionType.TREASURY_WITHDRAWALS_ACTION)).isEqualByComparingTo("0.67");
        // Preview-967 regression guard: PARAMETER_CHANGE_ACTION placeholder is ppGovGroup (0.75),
        // NOT the old 0.67 hardcoded fallback.
        assertThat(map.get(GovActionType.PARAMETER_CHANGE_ACTION))
                .as("PARAMETER_CHANGE_ACTION placeholder must be dvtPPGovGroup (0.75), " +
                        "not hardcoded 0.67 — regression guard for preview-967")
                .isEqualByComparingTo("0.75");
    }

    @Test
    @DisplayName("buildDRepThresholdMap: UpdateCommittee uses no-confidence threshold when committee absent")
    void buildDRepThresholdMap_updateCommitteeNoConfidenceThreshold() {
        DrepVoteThresholds thresholds = DrepVoteThresholds.builder()
                .dvtCommitteeNormal(ratio(67, 100))
                .dvtCommitteeNoConfidence(ratio(6, 10))
                .build();

        Map<GovActionType, BigDecimal> normalMap = GovernanceEpochProcessor.buildDRepThresholdMap(
                false, thresholds, true);
        Map<GovActionType, BigDecimal> noConfidenceMap = GovernanceEpochProcessor.buildDRepThresholdMap(
                false, thresholds, false);

        assertThat(normalMap.get(GovActionType.UPDATE_COMMITTEE)).isEqualByComparingTo("0.67");
        assertThat(noConfidenceMap.get(GovActionType.UPDATE_COMMITTEE)).isEqualByComparingTo("0.6");
    }

    @Test
    @DisplayName("buildSPOThresholdMap: null thresholds → every action 1.0 (fail-safe)")
    void buildSPOThresholdMap_nullThresholds_failSafe() {
        Map<GovActionType, BigDecimal> map = GovernanceEpochProcessor.buildSPOThresholdMap(null);
        assertThat(map.get(GovActionType.NO_CONFIDENCE)).isEqualByComparingTo("1");
        assertThat(map.get(GovActionType.UPDATE_COMMITTEE)).isEqualByComparingTo("1");
        assertThat(map.get(GovActionType.HARD_FORK_INITIATION_ACTION)).isEqualByComparingTo("1");
        assertThat(map.get(GovActionType.PARAMETER_CHANGE_ACTION)).isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("buildSPOThresholdMap: real preview thresholds produce exact Cardano spec values")
    void buildSPOThresholdMap_previewThresholds_correctValues() {
        PoolVotingThresholds preview = PoolVotingThresholds.builder()
                .pvtMotionNoConfidence(ratio(51, 100))
                .pvtCommitteeNormal(ratio(51, 100))
                .pvtCommitteeNoConfidence(ratio(51, 100))
                .pvtHardForkInitiation(ratio(51, 100))
                .pvtPPSecurityGroup(ratio(51, 100))
                .build();

        Map<GovActionType, BigDecimal> map = GovernanceEpochProcessor.buildSPOThresholdMap(preview);

        assertThat(map.get(GovActionType.NO_CONFIDENCE)).isEqualByComparingTo("0.51");
        assertThat(map.get(GovActionType.UPDATE_COMMITTEE)).isEqualByComparingTo("0.51");
        assertThat(map.get(GovActionType.HARD_FORK_INITIATION_ACTION)).isEqualByComparingTo("0.51");
        // SPO PARAMETER_CHANGE_ACTION uses pvtPPSecurityGroup specifically
        assertThat(map.get(GovActionType.PARAMETER_CHANGE_ACTION)).isEqualByComparingTo("0.51");
    }

    @Test
    @DisplayName("buildSPOThresholdMap: UpdateCommittee uses no-confidence threshold when committee absent")
    void buildSPOThresholdMap_updateCommitteeNoConfidenceThreshold() {
        PoolVotingThresholds thresholds = PoolVotingThresholds.builder()
                .pvtCommitteeNormal(ratio(67, 100))
                .pvtCommitteeNoConfidence(ratio(4, 10))
                .build();

        Map<GovActionType, BigDecimal> normalMap = GovernanceEpochProcessor.buildSPOThresholdMap(thresholds, true);
        Map<GovActionType, BigDecimal> noConfidenceMap = GovernanceEpochProcessor.buildSPOThresholdMap(thresholds, false);

        assertThat(normalMap.get(GovActionType.UPDATE_COMMITTEE)).isEqualByComparingTo("0.67");
        assertThat(noConfidenceMap.get(GovActionType.UPDATE_COMMITTEE)).isEqualByComparingTo("0.4");
    }

    @Test
    @DisplayName("Phase 2 threshold resolution uses post-enactment committee state")
    void phase2Thresholds_usePostEnactmentCommitteeState() {
        EpochParamProvider provider = new EpochParamProvider() {
            @Override
            public BigInteger getKeyDeposit(long epoch) {
                return BigInteger.ZERO;
            }

            @Override
            public BigInteger getPoolDeposit(long epoch) {
                return BigInteger.ZERO;
            }

            @Override
            public DrepVoteThresholds getDrepVotingThresholds(long epoch) {
                return DrepVoteThresholds.builder()
                        .dvtCommitteeNormal(ratio(67, 100))
                        .dvtCommitteeNoConfidence(ratio(6, 10))
                        .build();
            }

            @Override
            public PoolVotingThresholds getPoolVotingThresholds(long epoch) {
                return PoolVotingThresholds.builder()
                        .pvtCommitteeNormal(ratio(67, 100))
                        .pvtCommitteeNoConfidence(ratio(4, 10))
                        .build();
            }
        };
        GovernanceEpochProcessor processor = new GovernanceEpochProcessor(
                null, null, null, null, null, null, null, null, null,
                provider, null, null, null, null, null);

        Map<GovActionType, BigDecimal> drepThresholds =
                processor.resolveDRepThresholds(false, 3, "NO_CONFIDENCE");
        Map<GovActionType, BigDecimal> spoThresholds =
                processor.resolveSPOThresholds(3, "NO_CONFIDENCE");

        assertThat(drepThresholds.get(GovActionType.UPDATE_COMMITTEE)).isEqualByComparingTo("0.6");
        assertThat(spoThresholds.get(GovActionType.UPDATE_COMMITTEE)).isEqualByComparingTo("0.4");
    }

    @Test
    @DisplayName("buildDRepThresholdMap: handles partial thresholds (some sub-fields null)")
    void buildDRepThresholdMap_partialThresholds() {
        // DrepVoteThresholds object present but with only ppGovGroup set — sub-field nulls
        // must map to 0 via ratioToBigDecimal, not blow up or return fail-safe 1.0.
        DrepVoteThresholds partial = DrepVoteThresholds.builder()
                .dvtPPGovGroup(ratio(75, 100))
                .build();

        Map<GovActionType, BigDecimal> map = GovernanceEpochProcessor.buildDRepThresholdMap(
                /*isBootstrapPhase*/ false, partial);

        assertThat(map.get(GovActionType.PARAMETER_CHANGE_ACTION)).isEqualByComparingTo("0.75");
        // Other unpopulated fields → 0 (per ratioToBigDecimal null handling). This means
        // those action types would fail ratification trivially, which is the safer default.
        assertThat(map.get(GovActionType.NO_CONFIDENCE)).isEqualByComparingTo("0");
    }

    // ============================================================
    // decideCommitteeThreshold — pure helper. Ensures a missing or
    // malformed committee threshold fail-safes to BigDecimal.ONE
    // (never the old 0.667 hardcode). Preview-967 regression guard.
    // ============================================================

    @Test
    @DisplayName("Committee threshold: stored value wins (3/4 → 0.75)")
    void committeeThreshold_storedValueWins() {
        assertThat(GovernanceEpochProcessor.decideCommitteeThreshold(
                Optional.of(new CommitteeThreshold(BigInteger.valueOf(3), BigInteger.valueOf(4)))))
                .isEqualByComparingTo("0.75");
    }

    @Test
    @DisplayName("Committee threshold: absent store → fail-safe BigDecimal.ONE (not hardcoded 2/3)")
    void committeeThreshold_empty_failSafe() {
        assertThat(GovernanceEpochProcessor.decideCommitteeThreshold(Optional.empty()))
                .as("Empty store must fail-safe to 1.0, not 0.667 — preview-967 regression guard")
                .isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("Committee threshold: zero denominator → fail-safe BigDecimal.ONE")
    void committeeThreshold_zeroDenom_failSafe() {
        assertThat(GovernanceEpochProcessor.decideCommitteeThreshold(
                Optional.of(new CommitteeThreshold(BigInteger.ONE, BigInteger.ZERO))))
                .isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("Committee threshold: negative denominator → fail-safe BigDecimal.ONE")
    void committeeThreshold_negativeDenom_failSafe() {
        // Makes the signum() > 0 guard's intent explicit — malformed store data
        // must never be divided through; fall to fail-safe.
        assertThat(GovernanceEpochProcessor.decideCommitteeThreshold(
                Optional.of(new CommitteeThreshold(BigInteger.ONE, BigInteger.valueOf(-3)))))
                .isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("Committee threshold: spec default 2/3 round-trips to Cardano spec value")
    void committeeThreshold_twoThirds() {
        // Preview/preprod/mainnet conway-genesis.json all ship {numerator:2, denominator:3}.
        // Verify the happy path produces the exact Cardano quorum value.
        BigDecimal got = GovernanceEpochProcessor.decideCommitteeThreshold(
                Optional.of(new CommitteeThreshold(BigInteger.valueOf(2), BigInteger.valueOf(3))));
        // 2/3 in DECIMAL128 — compare to reasonable precision, not string match.
        assertThat(got.doubleValue()).isCloseTo(0.6666666666666667, org.assertj.core.data.Offset.offset(1e-15));
    }

    @Test
    @DisplayName("Tracked Yano devnet Conway genesis uses empty committee threshold 0/1")
    void devnetConwayGenesis_emptyCommitteeThresholdZero() throws Exception {
        Path src = Paths.get("app/config/network/devnet/conway-genesis.json");
        if (!Files.exists(src)) {
            src = Paths.get("..").resolve(src);
        }
        assertThat(Files.exists(src)).isTrue();
        String source = Files.readString(src);

        Pattern pattern = Pattern.compile(
                "\"committee\"\\s*:\\s*\\{\\s*\"members\"\\s*:\\s*\\{\\s*}\\s*,\\s*" +
                        "\"threshold\"\\s*:\\s*\\{\\s*\"numerator\"\\s*:\\s*(\\d+)\\s*,\\s*" +
                        "\"denominator\"\\s*:\\s*(\\d+)\\s*}\\s*}",
                Pattern.DOTALL);
        Matcher matcher = pattern.matcher(source);

        assertThat(matcher.find()).isTrue();
        assertThat(matcher.group(1)).isEqualTo("0");
        assertThat(matcher.group(2)).isEqualTo("1");
    }

    private static UnitInterval ratio(long num, long denom) {
        return new UnitInterval(BigInteger.valueOf(num), BigInteger.valueOf(denom));
    }

    private static EpochParamProvider zeroProvider() {
        return new EpochParamProvider() {
            @Override
            public BigInteger getKeyDeposit(long epoch) {
                return BigInteger.ZERO;
            }

            @Override
            public BigInteger getPoolDeposit(long epoch) {
                return BigInteger.ZERO;
            }
        };
    }
}
