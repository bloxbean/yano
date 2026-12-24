package org.yanoproject.testkit.devnet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.yanoproject.testkit.ccl.YanoBackendService;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DijkstraBackendTest {
    @RegisterExtension
    final YanoDevnetExtension yano = YanoDevnetExtension.devnet().dijkstra().startNode();

    @Test
    void exposesDijkstraParametersToClient(YanoDevnetTestKit kit) throws Exception {
        kit.await().untilBlockAtLeast(1);
        var epochs = YanoBackendService.from(kit).getEpochService();
        var current = epochs.getProtocolParameters().getValue();
        var genesis = epochs.getProtocolParameters(0).getValue();
        assertEquals(12, current.getProtocolMajorVer());
        assertEquals(12, genesis.getProtocolMajorVer());
        assertEquals(369, genesis.getCostModelsRaw().get("PlutusV4").size());
        assertEquals(genesis.getCostModelsRaw(), current.getCostModelsRaw());
    }
}
