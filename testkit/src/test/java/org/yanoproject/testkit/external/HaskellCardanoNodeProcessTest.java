package org.yanoproject.testkit.external;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HaskellCardanoNodeProcessTest {
    @TempDir
    Path tempDir;

    @Test
    void defaultVersionTracksLatestHardForkCompatibleNode() {
        assertEquals("12.0.1", HaskellCardanoNodeProcess.DEFAULT_VERSION);
    }

    @Test
    void configurationUsesRelativeGenesisPaths() {
        HaskellCardanoNodeProcess process = new HaskellCardanoNodeProcess(
                tempDir, HaskellCardanoNodeProcess.DEFAULT_VERSION, tempDir.resolve("cache"));

        String config = process.buildConfigurationJson();

        assertFalse(config.contains("Experimental"));
        assertTrue(config.contains("\"ShelleyGenesisFile\": \"./haskell-genesis/shelley-genesis.json\""));
        assertTrue(config.contains("\"ByronGenesisFile\": \"./haskell-genesis/byron-genesis.json\""));
        assertTrue(config.contains("\"AlonzoGenesisFile\": \"./haskell-genesis/alonzo-genesis.json\""));
        assertTrue(config.contains("\"ConwayGenesisFile\": \"./haskell-genesis/conway-genesis.json\""));
        assertTrue(config.contains("\"DijkstraGenesisFile\": \"./haskell-genesis/dijkstra-genesis.json\""));
        assertTrue(config.contains("\"TestConwayHardForkAtEpoch\": 0"));
    }

    @Test
    void initialNode12ReleaseAlsoUsesStableProtocols() {
        var process = new HaskellCardanoNodeProcess(tempDir, "12.0.0", tempDir.resolve("cache"));
        assertFalse(process.buildConfigurationJson().contains("Experimental"));
    }

    @Test
    void topologyUsesYanoN2nPort() {
        HaskellCardanoNodeProcess process = new HaskellCardanoNodeProcess(
                tempDir, "11.0.1", tempDir.resolve("cache"));

        String topology = process.buildTopologyJson(30_001);

        assertTrue(topology.contains("\"port\": 30001"));
        assertTrue(topology.contains("\"bootstrapPeers\""));
        assertTrue(topology.contains("\"localRoots\""));
    }

    @Test
    void keepsLastAdoptedMachineTraceTipAcrossLogTruncation() {
        var node = new HaskellCardanoNodeProcess(tempDir, "11.3.0", tempDir.resolve("cache"));
        var trace = """
                {"ns":"ChainDB.AddBlockEvent.AddedToCurrentChain","data":{"newtip":"%s@42"}}
                """.formatted("ab".repeat(32));
        node.appendLogLine(trace.replace("AddedToCurrentChain", "ValidCandidate"));
        assertEquals(-1, node.latestSyncedSlot());
        node.appendLogLine(trace);
        node.appendLogLine("x".repeat(51_000));
        assertEquals(42, node.latestSyncedSlot());
        node.appendLogLine(trace.replace("AddedToCurrentChain", "SwitchedToAFork").replace("@42", "@17"));
        assertEquals(17, node.latestSyncedSlot());
    }

    @Test
    void latestSyncedSlotParsesLastChainExtendedSlot() {
        HaskellCardanoNodeProcess process = new HaskellCardanoNodeProcess(
                tempDir, "11.0.1", tempDir.resolve("cache"));
        process.appendLogLine("Chain extended, new tip at slot 10");
        process.appendLogLine("Chain extended something slot 7");
        process.appendLogLine("Chain extended, new tip at slot 42");
        process.appendLogLine("Chain extended after rollback slot 30");

        assertEquals(30, process.latestSyncedSlot());
        assertEquals(30, process.getLatestSyncedSlot());
    }

    @Test
    void configurationForNode11IncludesDijkstraGenesis() {
        HaskellCardanoNodeProcess process = new HaskellCardanoNodeProcess(
                tempDir, "11.0.1", tempDir.resolve("cache"));

        String config = process.buildConfigurationJson();

        assertTrue(config.contains("\"DijkstraGenesisFile\": \"./haskell-genesis/dijkstra-genesis.json\""));
    }

    @Test
    void node11WritesDefaultDijkstraGenesisWhenMissing() throws Exception {
        HaskellCardanoNodeProcess process = new HaskellCardanoNodeProcess(
                tempDir, "11.0.1", tempDir.resolve("cache"));

        process.ensureDijkstraGenesisIfNeeded();

        String dijkstra = Files.readString(
                process.genesisDir().resolve(YanoGenesisFiles.DIJKSTRA_GENESIS_FILE));
        assertTrue(dijkstra.contains("\"maxRefScriptSizePerBlock\": 1048576"));
        assertTrue(dijkstra.contains("\"refScriptCostMultiplier\": 1.2"));
    }

    @Test
    void node113KeepsTheSuppliedNetworkGenesis() throws Exception {
        var process = new HaskellCardanoNodeProcess(tempDir, "11.3.0", tempDir.resolve("cache"));
        process.ensureDijkstraGenesisIfNeeded();
        Path genesis = process.genesisDir().resolve(YanoGenesisFiles.DIJKSTRA_GENESIS_FILE);
        String template = Files.readString(genesis);
        assertTrue(template.contains("refInputsCostPerMultiAssetByte"));
        String custom = template + "\n";
        Files.writeString(genesis, custom);
        process.ensureDijkstraGenesisIfNeeded();
        assertEquals(custom, Files.readString(genesis));
    }

    @Test
    void releaseAssetsPreferLegacyNamesFor10AndArchQualifiedNamesFor11() {
        HaskellCardanoNodeProcess node10 = new HaskellCardanoNodeProcess(
                tempDir, "10.5.2", tempDir.resolve("cache"));
        HaskellCardanoNodeProcess node11 = new HaskellCardanoNodeProcess(
                tempDir, "11.0.1", tempDir.resolve("cache"));

        assertTrue(node10.releaseAssetNames().getFirst()
                .matches("cardano-node-10\\.5\\.2-(macos|linux)\\.tar\\.gz"));
        assertTrue(node11.releaseAssetNames().getFirst()
                .matches("cardano-node-11\\.0\\.1-(macos|linux)-(amd64|arm64)\\.tar\\.gz"));
    }
}
