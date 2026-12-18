package org.yanoproject.runtime.server;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosProtocolConstants;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockRequest;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.LeiosNotifyAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.LeiosNotifyState;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgCanceled;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgDone;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgLeiosBlockOffer;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgLeiosBlockTxsOffer;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgLeiosNotificationRequestNext;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgQuit;
import io.netty.channel.Channel;
import org.yanoproject.runtime.chain.EndorserStore;

import java.util.Objects;
import java.util.concurrent.Executor;

/** W49 availability hints for retained companions. */
public final class LeiosNotifyResponder extends LeiosResponder<LeiosNotifyAgentListener> {
    // W49a cardano-node starts with 1,000 pipelined RequestNext messages.
    // Count credits only. No per-request task or payload is retained.
    private static final int WINDOW = 1000;
    private int outstanding;
    private final EndorserStore store;
    private final Executor worker;
    private final int referenceBytes;
    private LeiosPoint latest;
    private LeiosPoint transactions;
    private boolean reading;
    private boolean writing;
    private boolean quitting;
    private boolean checkingTip;
    private boolean tipChanged;
    private LeiosPoint lastOffered;

    public LeiosNotifyResponder(EndorserStore store, Executor worker, int referenceBytes) {
        this.store = Objects.requireNonNull(store);
        this.worker = Objects.requireNonNull(worker);
        if (referenceBytes <= 0) throw new IllegalArgumentException("Invalid reference limit");
        this.referenceBytes = referenceBytes;
        currentState = LeiosNotifyState.StIdle;
    }

    @Override public int getProtocolId() { return LeiosProtocolConstants.LEIOS_NOTIFY_PROTOCOL_ID; }
    @Override public boolean isDone() { return currentState == LeiosNotifyState.StDone; }

    @Override
    public synchronized void onNewDataAvailable() {
        // Only an accepted V16 RequestNext can enter Busy. Idle peers pay no read cost.
        if (currentState != LeiosNotifyState.StBusy || reading || writing || quitting
                || latest != null || transactions != null) return;
        if (checkingTip) {
            tipChanged = true;
            return;
        }
        checkingTip = true;
        try {
            worker.execute(this::checkTip);
        } catch (RuntimeException rejected) {
            checkingTip = false;
            abort();
        }
    }

    private void checkTip() {
        try {
            var point = store.certifiedTip().orElse(null);
            synchronized (this) {
                if (point != null && !point.equals(lastOffered) && latest == null && !reading) offer(point);
            }
        } catch (RuntimeException unavailable) {
            synchronized (this) {
                if (!quitting && !isDone()) abort();
            }
        } finally {
            synchronized (this) {
                checkingTip = false;
                if (tipChanged) {
                    tipChanged = false;
                    onNewDataAvailable();
                }
            }
        }
    }

    /** Coalesce newer hints while finishing an advertised pair. Never enqueue transaction payloads. */
    public synchronized void offer(LeiosPoint point) {
        if (quitting || isDone() || point.equals(transactions)) return;
        latest = point;
        dispatch();
    }

    @Override
    protected void processResponse(Message message) {
        if (quitting) {
            abort();
        } else if (message instanceof MsgQuit) {
            quitting = true;
            dispatch();
        } else if (message instanceof MsgLeiosNotificationRequestNext && outstanding < WINDOW) {
            if (++outstanding > 1) return;
            currentState = LeiosNotifyState.StBusy;
            onNewDataAvailable();
            dispatch();
        } else {
            abort();
        }
    }

    @Override
    public synchronized void onChannelWritabilityChanged(Channel channel) {
        if (channel == getChannel()) dispatch();
    }

    private synchronized void dispatch() {
        var channel = getChannel();
        if (writing || isDone() || channel == null || !channel.isWritable()) return;
        if (quitting) {
            if (currentState == LeiosNotifyState.StBusy) send(new MsgCanceled());
            else {
                currentState = LeiosNotifyState.StQuit;
                send(new MsgDone());
            }
            return;
        }
        if (reading || currentState != LeiosNotifyState.StBusy) return;
        var point = transactions != null ? transactions : latest;
        if (point == null) return;
        if (transactions == null) latest = null;
        reading = true;
        try {
            worker.execute(() -> checkRetained(point));
        } catch (RuntimeException rejected) {
            abort();
        }
    }

    private void checkRetained(LeiosPoint point) {
        try {
            // Recheck selection and availability for each half, including after rollback or pruning.
            var refs = store.references(new MsgLeiosBlockRequest(point), referenceBytes);
            ready(point, refs.getEndorserBlock().getCbor().length);
        } catch (RuntimeException unavailable) {
            synchronized (this) {
                if (!quitting && !isDone()) abort();
            }
        }
    }

    private synchronized void ready(LeiosPoint point, int size) {
        reading = false;
        if (quitting || isDone() || !getChannel().isActive()) return;
        if (!getChannel().isWritable()) {
            if (transactions == null && latest == null) latest = point;
            return;
        }
        if (transactions == null) {
            transactions = point;
            lastOffered = point;
            if (point.equals(latest)) latest = null;
            send(new MsgLeiosBlockOffer(point, size));
        } else {
            transactions = null;
            send(new MsgLeiosBlockTxsOffer(point));
        }
    }

    private void send(Message reply) {
        writing = true;
        writeMessage(reply, () -> {
            synchronized (this) {
                if (isDone()) return;
                writing = false;
                if (reply instanceof MsgDone) shutdown();
                else {
                    currentState = --outstanding == 0 ? LeiosNotifyState.StIdle : LeiosNotifyState.StBusy;
                    if (quitting && outstanding > 0) {
                        // Avoid a chain of synchronous write callbacks on a large cancellation.
                        getChannel().eventLoop().execute(this::dispatch);
                    } else {
                        onNewDataAvailable();
                        dispatch();
                    }
                }
            }
        });
    }

    @Override
    public synchronized void shutdown() {
        currentState = LeiosNotifyState.StDone;
        latest = null;
        transactions = null;
    }
}
