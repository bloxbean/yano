package org.yanoproject.runtime.server;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosProtocolConstants;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.LeiosFetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.LeiosFetchState;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgClientDone;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockRequest;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxsRequest;
import io.netty.channel.Channel;
import org.yanoproject.runtime.chain.EndorserStore;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * One W49 LeiosFetch responder per connection. The caller owns the off-loop executor.
 * Registration stays disabled until the other V16 protocols and role gates are ready.
 */
public final class LeiosFetchResponder extends LeiosResponder<LeiosFetchAgentListener> {
    private final EndorserStore store;
    private final Executor worker;
    private final int referenceBytes;
    private final int transactionBytes;
    private final ArrayDeque<Message> pending = new ArrayDeque<>();
    private boolean writing;

    public LeiosFetchResponder(EndorserStore store, Executor worker, int referenceBytes, int transactionBytes) {
        this.store = Objects.requireNonNull(store);
        this.worker = Objects.requireNonNull(worker);
        if (referenceBytes <= 0 || transactionBytes <= 0) throw new IllegalArgumentException("Invalid reply limits");
        this.referenceBytes = referenceBytes;
        this.transactionBytes = transactionBytes;
        currentState = LeiosFetchState.StIdle;
    }

    @Override public int getProtocolId() { return LeiosProtocolConstants.LEIOS_FETCH_PROTOCOL_ID; }
    @Override public boolean isDone() { return currentState == LeiosFetchState.StDone; }

    // Yaci's default receiveResponse transitions immediately. A pipelined request must
    // instead wait for the preceding reply's last mux segment before taking agency.
    @Override
    protected void processResponse(Message message) {
        if (message instanceof MsgClientDone && pending.isEmpty()) {
            shutdown();
            return;
        }
        if (!(message instanceof MsgLeiosBlockRequest || message instanceof MsgLeiosBlockTxsRequest txs
                && txs.getEncoding() == MsgLeiosBlockTxsRequest.BitmapEncoding.BYTE_STRING)
                || pending.size() >= PipelinedLeiosFetchAgent.DEFAULT_MAX_IN_FLIGHT) {
            abort();
            return;
        }
        pending.add(message);
        dispatch();
    }

    @Override
    public synchronized void onChannelWritabilityChanged(Channel channel) {
        if (channel == getChannel()) dispatch();
    }

    private void dispatch() {
        var channel = getChannel();
        if (writing || isDone() || pending.isEmpty() || channel == null || !channel.isWritable()) return;
        var request = pending.element();
        currentState = currentState.nextState(request);
        writing = true;
        try {
            worker.execute(() -> serve(channel, request));
        } catch (RuntimeException rejected) {
            abort();
        }
    }

    private void serve(Channel channel, Message request) {
        try {
            if (isDone() || !channel.isActive()) return;
            Message reply = request instanceof MsgLeiosBlockRequest refs
                    ? store.references(refs, referenceBytes)
                    : store.transactions((MsgLeiosBlockTxsRequest) request, transactionBytes);
            if (isDone() || !channel.isActive()) return;
            writeMessage(channel, reply, () -> completed(reply));
        } catch (RuntimeException unavailable) {
            // W49 defines no missing-data response. Never substitute an empty or partial reply.
            abort();
        }
    }

    private synchronized void completed(Message reply) {
        if (isDone()) return;
        currentState = currentState.nextState(reply);
        pending.remove();
        writing = false;
        dispatch();
    }

    @Override
    public synchronized void shutdown() {
        currentState = LeiosFetchState.StDone;
        pending.clear();
    }
}
