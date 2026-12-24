package org.yanoproject.runtime.server;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosProtocolConstants;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockRequest;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.LeiosNotifyAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.LeiosNotifyState;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgCanceled;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgDone;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgLeiosBlockAnnouncement;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgLeiosBlockOffer;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgLeiosBlockTxsOffer;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgLeiosNotificationRequestNext;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgQuit;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgLeiosVotes;
import io.netty.channel.Channel;
import org.yanoproject.runtime.chain.EndorserStore;

import java.time.Instant;
import java.util.Objects;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.LongUnaryOperator;

/** Consensus 11b9ebb2, LeiosNotify/Client/State.hs requires a prior announcement on this session. */
public final class LeiosNotifyResponder extends LeiosResponder<LeiosNotifyAgentListener> {
    // cardano-node 11.3.0 starts with 1,000 pipelined RequestNext messages.
    // Count credits only. No per-request task or payload is retained.
    private static final int WINDOW = 1000;
    // LeiosNotify/Client/Announcements/Validation.hs, defaultLeiosAnnouncementAgeLimits.
    private static final long MAX_SEND_AGE_SECONDS = 300;
    private final LongUnaryOperator slotToUnixTime;
    private int outstanding;
    private final EndorserStore store;
    private final Executor worker;
    private final int referenceBytes;
    private LeiosPoint latest;
    private enum Stage { ANNOUNCEMENT, BODY, TRANSACTIONS, VOTE }
    private Stage stage = Stage.ANNOUNCEMENT;
    private LeiosPoint current;
    private boolean reading;
    private boolean writing;
    private boolean quitting;
    private boolean drainingCancellations;
    private boolean checkingTip;
    private boolean tipChanged;
    private LeiosPoint lastOffered;
    private LeiosPoint lastVoted;

    public LeiosNotifyResponder(EndorserStore store, Executor worker, int referenceBytes,
                                LongUnaryOperator slotToUnixTime) {
        this.slotToUnixTime = Objects.requireNonNull(slotToUnixTime);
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
                || latest != null || current != null) return;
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
            var point = store.availableTip().orElse(null);
            boolean voting = point != null && store.pendingVote(point).isPresent();
            synchronized (this) {
                if (point == null || latest != null || reading || current != null || quitting || isDone()) return;
                if (voting && point.equals(lastOffered) && !point.equals(lastVoted)) {
                    current = point;
                    stage = Stage.VOTE;
                    dispatch();
                } else offer(point);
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

    /** Coalesce newer hints while finishing the current announcement and offers. Never enqueue transaction payloads. */
    public synchronized void offer(LeiosPoint point) {
        if (quitting || isDone() || point.equals(current)
                || (lastOffered != null && point.getSlot() <= lastOffered.getSlot())) return;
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
            // Netty can complete writes inline. Drain those in this frame and let an
            // asynchronous completion or writability change resume the remaining credits.
            if (drainingCancellations) return;
            drainingCancellations = true;
            try {
                while (!writing && !isDone() && channel.isWritable()) {
                    if (outstanding == 0) {
                        currentState = LeiosNotifyState.StQuit;
                        send(new MsgDone());
                        break;
                    }
                    send(new MsgCanceled());
                }
            } finally {
                drainingCancellations = false;
            }
            return;
        }
        if (reading || currentState != LeiosNotifyState.StBusy) return;
        if (current == null) {
            if (latest == null) return;
            current = latest;
            latest = null;
        }
        var point = current;
        var next = stage;
        reading = true;
        try {
            worker.execute(() -> checkRetained(point, next));
        } catch (RuntimeException rejected) {
            abort();
        }
    }

    private void checkRetained(LeiosPoint point, Stage next) {
        try {
            long age = Instant.now().getEpochSecond() - slotToUnixTime.applyAsLong(point.getSlot());
            if (age < 0 || age > MAX_SEND_AGE_SECONDS) {
                synchronized (this) {
                    reading = false;
                    current = null;
                    stage = Stage.ANNOUNCEMENT;
                    dispatch();
                }
                return;
            }
            // Recheck the selected companion for each credit, including after rollback or pruning.
            if (next == Stage.VOTE) {
                var vote = store.pendingVote(point);
                if (vote.isPresent()) ready(point, new MsgLeiosVotes(List.of(vote.get())));
                else synchronized (this) {
                    reading = false;
                    current = null;
                    stage = Stage.ANNOUNCEMENT;
                    onNewDataAvailable();
                }
            } else if (next == Stage.ANNOUNCEMENT) {
                ready(point, new MsgLeiosBlockAnnouncement(store.announcement(point)));
            } else {
                var refs = store.references(new MsgLeiosBlockRequest(point), referenceBytes);
                ready(point, next == Stage.BODY
                        ? new MsgLeiosBlockOffer(point, refs.getEndorserBlock().getCbor().length)
                        : new MsgLeiosBlockTxsOffer(point));
            }
        } catch (RuntimeException unavailable) {
            synchronized (this) {
                if (!quitting && !isDone()) abort();
            }
        }
    }

    private synchronized void ready(LeiosPoint point, Message message) {
        reading = false;
        if (quitting || isDone() || !getChannel().isActive()) return;
        if (!getChannel().isWritable()) return;
        switch (stage) {
            case ANNOUNCEMENT -> {
                lastOffered = point;
                stage = Stage.BODY;
            }
            case BODY -> stage = Stage.TRANSACTIONS;
            case TRANSACTIONS, VOTE -> {
                if (stage == Stage.VOTE) lastVoted = point;
                current = null;
                stage = Stage.ANNOUNCEMENT;
            }
        }
        send(message);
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
                    if (!quitting) onNewDataAvailable();
                    dispatch();
                }
            }
        });
    }

    @Override
    public synchronized void shutdown() {
        currentState = LeiosNotifyState.StDone;
        latest = null;
        current = null;
    }
}
