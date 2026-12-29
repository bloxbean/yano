package org.yanoproject.runtime.server;

import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.AgentListener;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2NVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import io.netty.channel.Channel;

/** W49 responders own one negotiated connection and advance agency only on completed writes. */
abstract class LeiosResponder<L extends AgentListener> extends Agent<L> {
    LeiosResponder() {
        super(false);
    }

    @Override protected final Message buildNextMessage() { return null; }

    @Override
    public final synchronized void setChannel(Channel channel) {
        if (getChannel() != null && channel != getChannel())
            throw new IllegalStateException("Leios responders are connection-scoped");
        super.setChannel(channel);
    }

    @Override
    public final synchronized void receiveResponse(Channel source, Message message) {
        if (source == getChannel()) receiveResponse(message);
    }

    @Override
    public final synchronized void receiveResponse(Message message) {
        var accepted = getProtocolVersion();
        if (isDone() || accepted == null || accepted.getVersionNumber() != N2NVersionTableConstant.PROTOCOL_V16
                || !(accepted.getVersionData() instanceof N2NVersionData version)
                || Boolean.TRUE.equals(version.getQuery())) {
            abort();
            return;
        }
        processResponse(message);
    }

    final synchronized void abort() {
        shutdown();
        if (getChannel() != null) getChannel().close();
    }

    @Override
    public final void disconnected() {
        shutdown();
        super.disconnected();
    }
}
