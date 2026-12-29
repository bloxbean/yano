package org.yanoproject.testkit.devnet;

import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.SubTransaction;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.Value;
import com.bloxbean.cardano.client.transaction.spec.VkeyWitness;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.client.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.model.FundResult;
import org.yanoproject.runtime.blockproducer.TransactionValidationException;

import java.math.BigInteger;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YanoDijkstraTest {
    @Test
    void clientCanSubmitIndependentlySignedBatch() throws Exception {
        var config = YanoDevnetTestConfig.builder().dijkstra().blockTimeMillis(500).build();
        try (var kit = YanoDevnetTestKit.devnet(config)) {
            kit.start();
            kit.await().untilBlockAtLeast(1);
            assertEquals(12, kit.queries().protocolParameters(0).orElseThrow().protocolMajorVer());
            var payer = kit.wallets().deterministicWallet(0);
            var sender = kit.wallets().deterministicWallet(1);
            var parentInput = kit.faucet().fund(payer, 10_000_000);
            var childInput = kit.faucet().fund(sender, 5_000_000);
            var child = SubTransaction.builder().body(payment(childInput, payer, 0)).build();
            var childBody = child.serialize(Era.Dijkstra).getDataItems().getFirst();
            byte[] childId = Blake2bUtil.blake2bHash256(CborSerializationUtil.serialize(childBody));
            var key = sender.account().hdKeyPair();
            byte[] vkey = key.getPublicKey().getKeyData();
            byte[] signature = CryptoConfiguration.INSTANCE.getSigningProvider()
                    .signExtended(childId, key.getPrivateKey().getKeyData(), vkey);

            var parent = payment(parentInput, sender, 1_000_000);
            parent.setSubTransactions(List.of(child));
            var batch = Transaction.builder().body(parent).build();
            batch.setEra(Era.Dijkstra);
            byte[] unsignedChild = payer.account().sign(batch).serialize();
            assertThrows(TransactionValidationException.class, () -> kit.transactions().submit(unsignedChild));

            child.getWitnessSet().getVkeyWitnesses().add(new VkeyWitness(vkey, signature));
            byte[] bytes = payer.account().sign(batch).serialize();
            String id = kit.transactions().submitAndAwait(bytes);
            assertEquals(TransactionUtil.getTxHash(bytes), id);
            var state = kit.queries().utxoState();
            assertEquals(BigInteger.valueOf(9_000_000), state.getUtxo(id, 0).orElseThrow().lovelace());
            assertEquals(BigInteger.valueOf(5_000_000),
                    state.getUtxo(HexUtil.encodeHexString(childId), 0).orElseThrow().lovelace());
            assertTrue(state.getUtxo(parentInput.txHash(), parentInput.index()).isEmpty());
            assertTrue(state.getUtxo(childInput.txHash(), childInput.index()).isEmpty());
            // Outputs can become visible before the mempool publishes the committed block.
            // While the batch is still pending, submitting it again is an idempotent duplicate.
            kit.await().until(() -> kit.queries().status().getMempoolSize() == 0, "confirmed batch to leave the mempool");
            var replay = assertThrows(TransactionValidationException.class, () -> kit.transactions().submit(bytes));
            assertTrue(replay.getErrors().stream().anyMatch(error -> "AllInputsAreSpent".equals(error.rule())));
        }
    }

    private static TransactionBody payment(FundResult input, TestWallet recipient, long fee) {
        var output = TransactionOutput.builder().address(recipient.address())
                .value(Value.fromCoin(BigInteger.valueOf(input.lovelace() - fee))).build();
        return TransactionBody.builder().inputs(List.of(new TransactionInput(input.txHash(), input.index())))
                .outputs(List.of(output)).fee(BigInteger.valueOf(fee)).build();
    }
}
