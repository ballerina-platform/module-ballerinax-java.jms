/*
 * Copyright (c) 2026, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.stdlib.java.jms.observability;

import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import javax.jms.Session;

import static io.ballerina.stdlib.java.jms.observability.JmsObservabilityConstants.NONE;

/**
 * Records the settlement of the messages of one JMS session. JMS settles per session: an acknowledge in
 * {@code CLIENT_ACKNOWLEDGE} mode acknowledges every message the session has consumed, and a commit or rollback in
 * {@code SESSION_TRANSACTED} mode ends every receive and send since the last one. In {@code AUTO_ACKNOWLEDGE} and
 * {@code DUPS_OK_ACKNOWLEDGE} mode the provider acknowledges a message as it is delivered.
 *
 * @since 1.3.0
 */
public final class JmsSessionObserver {

    private static final Logger log = LoggerFactory.getLogger(JmsSessionObserver.class);

    private static final String NATIVE_DATA_KEY = "JmsSessionObserver";
    private static final JmsSessionObserver DISABLED = new JmsSessionObserver(JmsEventObserver.disabled(),
            Session.AUTO_ACKNOWLEDGE);

    private final JmsEventObserver connection;
    private final int ackMode;
    private final boolean enabled;

    private final Object lock = new Object();
    // Guarded by lock. Counts are exact. The received and the publish links are each capped at MAX_SPAN_LINKS, and
    // the settlement span applies the same cap again after leaving out its own parent.
    private boolean closed = false;
    private final Map<JmsConsumerScope, Long> unsettled = new HashMap<>();
    private final List<JmsSettlementLink> receivedLinks = new ArrayList<>();
    private final Map<JmsDestination, long[]> pendingPublishes = new HashMap<>();
    private final List<JmsSettlementLink> publishLinks = new ArrayList<>();

    JmsSessionObserver(JmsEventObserver connection, int ackMode) {
        this.connection = connection;
        this.ackMode = ackMode;
        this.enabled = connection.isEnabled();
    }

    /**
     * Creates the observer of a session and attaches it to the Ballerina object.
     *
     * @param ackMode the session's {@link Session} acknowledge mode
     */
    public static void attach(BObject session, BObject connection, int ackMode) {
        try {
            JmsEventObserver connectionObserver = JmsEventObserver.of(connection);
            JmsSessionObserver observer = new JmsSessionObserver(connectionObserver, ackMode);
            connectionObserver.sessionOpened(observer);
            session.addNativeData(NATIVE_DATA_KEY, observer);
        } catch (Throwable t) {
            log.debug("Failed to attach the JMS session observer", t);
        }
    }

    /**
     * Returns the observer attached to a session, or shared with a producer, consumer or Caller, or one that
     * records nothing.
     */
    public static JmsSessionObserver of(BObject object) {
        Object observer = object == null ? null : object.getNativeData(NATIVE_DATA_KEY);
        return observer instanceof JmsSessionObserver jmsSessionObserver ? jmsSessionObserver : DISABLED;
    }

    /**
     * Returns the observer of the session that received a message, or {@code null} when the message has none.
     */
    public static JmsSessionObserver of(BMap<?, ?> message) {
        Object observer = message == null ? null : message.getNativeData(NATIVE_DATA_KEY);
        return observer instanceof JmsSessionObserver jmsSessionObserver ? jmsSessionObserver : null;
    }

    /**
     * Attaches this observer to an object that works in this session: a producer, a consumer or a Caller.
     */
    public void shareWith(BObject object) {
        if (object != null && this != DISABLED) {
            object.addNativeData(NATIVE_DATA_KEY, this);
        }
    }

    /**
     * Keeps this observer on a received message, so that its acknowledgement settles this session.
     */
    public void shareWith(BMap<?, ?> message) {
        if (message != null && this != DISABLED) {
            message.addNativeData(NATIVE_DATA_KEY, this);
        }
    }

    public JmsEventObserver connection() {
        return connection;
    }

    int getAckMode() {
        return ackMode;
    }

    boolean settlesOnDelivery() {
        return ackMode == Session.AUTO_ACKNOWLEDGE || ackMode == Session.DUPS_OK_ACKNOWLEDGE;
    }

    public boolean isTransacted() {
        return ackMode == Session.SESSION_TRANSACTED;
    }

    public boolean isClientAcknowledged() {
        return ackMode == Session.CLIENT_ACKNOWLEDGE;
    }

    /**
     * Records the time taken to bind a received message to what the application gets.
     */
    public void bound(JmsConsumerScope scope, long startNanos, Throwable error) {
        if (enabled) {
            connection.bound(scope, startNanos, error);
        }
    }

    /**
     * Records one message delivered to a consumer. In a session that the provider acknowledges on delivery it is
     * settled now; otherwise it is in flight until the session acknowledges, commits, rolls back or closes. A message
     * that could not be bound never reaches the application.
     *
     * @param bound whether the message was bound to what the application gets
     * @param link  the spans a settlement links to, or {@code null}
     */
    public void delivered(JmsConsumerScope scope, long bytes, boolean bound, JmsSettlementLink link) {
        if (!enabled) {
            return;
        }
        try {
            connection.received(scope, bytes);
            connection.linkState(true);
            if (!bound) {
                connection.skipped(scope, JmsObservabilityConstants.REASON_VALIDATION_FAILED);
                if (settlesOnDelivery()) {
                    // The provider has already taken it off the destination, and the application never got it
                    connection.settled(scope, JmsObservabilityConstants.OUTCOME_REJECTED,
                            JmsObservabilityConstants.REASON_VALIDATION_FAILED, 1);
                }
                // In a transacted or client-acknowledge session the connector cannot settle one message by itself:
                // the session's next commit, rollback or acknowledge decides it with the rest. It was never given to
                // the application, so it is not in flight, and it is counted as skipped only, never as settled
                return;
            }
            if (settlesOnDelivery()) {
                connection.settled(scope, JmsObservabilityConstants.OUTCOME_ACCEPTED, NONE, 1);
                return;
            }
            boolean lateForClose;
            synchronized (lock) {
                lateForClose = closed;
                if (!lateForClose) {
                    unsettled.merge(scope, 1L, Long::sum);
                    addLink(receivedLinks, link);
                }
            }
            if (lateForClose) {
                // The session closed while this delivery was being recorded, so the message goes back to the
                // provider like the ones the close released
                connection.settled(scope, JmsObservabilityConstants.OUTCOME_RELEASED, NONE, 1);
                return;
            }
            connection.inflight(scope, 1);
        } catch (Throwable t) {
            log.debug("Failed to record a JMS delivery", t);
        }
    }

    /**
     * Records one send. In a transacted session a successful send is published only when the session commits.
     */
    public void published(JmsDestination destination, long bytes, Throwable error, JmsSettlementLink link) {
        if (!enabled) {
            return;
        }
        try {
            if (error != null) {
                connection.published(destination, 1, false, 0);
                connection.failed(error);
                return;
            }
            connection.linkState(true);
            if (isTransacted()) {
                synchronized (lock) {
                    if (!closed) {
                        long[] pending = pendingPublishes.computeIfAbsent(destination, key -> new long[2]);
                        pending[0]++;
                        pending[1] += bytes;
                        addLink(publishLinks, link);
                    }
                }
                return;
            }
            connection.published(destination, 1, true, bytes);
        } catch (Throwable t) {
            log.debug("Failed to record a JMS send", t);
        }
    }

    /**
     * Records an acknowledge in {@code CLIENT_ACKNOWLEDGE} mode, which settles every message the session has
     * consumed. A failed acknowledge leaves the messages with the provider, which delivers them again.
     */
    public Settlement acknowledged(Throwable error) {
        if (!enabled || !isClientAcknowledged()) {
            return Settlement.EMPTY;
        }
        try {
            Drained drained = drain(false);
            if (error == null) {
                settleAll(drained.received, JmsObservabilityConstants.OUTCOME_ACCEPTED, NONE);
            } else {
                settleAll(drained.received, JmsObservabilityConstants.OUTCOME_RELEASED,
                        JmsObservabilityConstants.REASON_ACK_FAILED);
                connection.failed(error);
            }
            return new Settlement(count(drained.received), 0, drained.links);
        } catch (Throwable t) {
            log.debug("Failed to record a JMS acknowledge", t);
            return Settlement.EMPTY;
        }
    }

    /**
     * Records a commit. The messages received in the transaction are accepted and its sends published. When the
     * commit fails the transaction is rolled back: the messages go back to the provider and the sends are lost.
     */
    public Settlement committed(Throwable error) {
        if (!enabled || !isTransacted()) {
            return Settlement.EMPTY;
        }
        try {
            Drained drained = drain(true);
            if (error == null) {
                settleAll(drained.received, JmsObservabilityConstants.OUTCOME_ACCEPTED, NONE);
                drained.published.forEach((destination, pending) ->
                        connection.published(destination, pending[0], true, pending[1]));
                connection.linkState(true);
            } else {
                settleAll(drained.received, JmsObservabilityConstants.OUTCOME_RELEASED,
                        JmsObservabilityConstants.REASON_COMMIT_FAILED);
                drained.published.forEach((destination, pending) ->
                        connection.published(destination, pending[0], false, 0));
                connection.failed(error);
            }
            return new Settlement(count(drained.received), countPublished(drained.published), drained.links);
        } catch (Throwable t) {
            log.debug("Failed to record a JMS commit", t);
            return Settlement.EMPTY;
        }
    }

    /**
     * Records a rollback. The messages received in the transaction go back to the provider and its sends are
     * dropped, so they are not counted. A failed rollback leaves the transaction as it was.
     */
    public Settlement rolledBack(Throwable error) {
        if (!enabled || !isTransacted()) {
            return Settlement.EMPTY;
        }
        if (error != null) {
            connection.failed(error);
            return Settlement.EMPTY;
        }
        try {
            Drained drained = drain(true);
            settleAll(drained.received, JmsObservabilityConstants.OUTCOME_RELEASED, NONE);
            // A rollback is a round trip to the provider, so its success shows the link is up
            connection.linkState(true);
            return new Settlement(count(drained.received), countPublished(drained.published), drained.links);
        } catch (Throwable t) {
            log.debug("Failed to record a JMS rollback", t);
            return Settlement.EMPTY;
        }
    }

    /**
     * Records the session being closed, by itself or with its connection. Messages it has not settled go back to
     * the provider, and the sends of an open transaction are dropped. Nothing is counted for this session again.
     */
    public void closed() {
        if (!enabled) {
            return;
        }
        try {
            Drained drained;
            synchronized (lock) {
                if (closed) {
                    return;
                }
                drained = drain(true);
                closed = true;
            }
            settleAll(drained.received, JmsObservabilityConstants.OUTCOME_RELEASED, NONE);
            connection.sessionClosed(this);
        } catch (Throwable t) {
            log.debug("Failed to record a JMS session close", t);
        }
    }

    /**
     * Returns the sorted, comma-joined destinations the session has not settled yet, for the runtime's span and
     * metrics of a settlement, or {@code none}.
     */
    public String destinationTemplate() {
        if (!enabled) {
            return NONE;
        }
        TreeSet<String> destinations = new TreeSet<>();
        synchronized (lock) {
            unsettled.keySet().forEach(scope -> destinations.add(scope.destination().template()));
            pendingPublishes.keySet().forEach(destination -> destinations.add(destination.template()));
        }
        destinations.remove(NONE);
        return destinations.isEmpty() ? NONE : String.join(",", destinations);
    }

    long inflight() {
        synchronized (lock) {
            return unsettled.values().stream().mapToLong(Long::longValue).sum();
        }
    }

    long pendingPublishes() {
        synchronized (lock) {
            return pendingPublishes.values().stream().mapToLong(pending -> pending[0]).sum();
        }
    }

    private Drained drain(boolean includePublishes) {
        synchronized (lock) {
            Map<JmsConsumerScope, Long> received = new HashMap<>(unsettled);
            unsettled.clear();
            List<JmsSettlementLink> links = new ArrayList<>(receivedLinks);
            receivedLinks.clear();
            Map<JmsDestination, long[]> published = new HashMap<>();
            if (includePublishes) {
                published.putAll(pendingPublishes);
                pendingPublishes.clear();
                // Not capped together with the received links, so a full batch of receives does not crowd out the
                // sends before the settlement span has left out its parent
                links.addAll(publishLinks);
                publishLinks.clear();
            }
            return new Drained(received, published, links);
        }
    }

    private void settleAll(Map<JmsConsumerScope, Long> received, String outcome, String reason) {
        received.forEach((scope, count) -> {
            connection.settled(scope, outcome, reason, count);
            connection.inflight(scope, -count);
        });
    }

    private static void addLink(List<JmsSettlementLink> links, JmsSettlementLink link) {
        if (link != null && links.size() < JmsObservabilityConstants.MAX_SPAN_LINKS) {
            links.add(link);
        }
    }

    private static int count(Map<JmsConsumerScope, Long> received) {
        return (int) received.values().stream().mapToLong(Long::longValue).sum();
    }

    private static int countPublished(Map<JmsDestination, long[]> published) {
        return (int) published.values().stream().mapToLong(pending -> pending[0]).sum();
    }

    private record Drained(Map<JmsConsumerScope, Long> received, Map<JmsDestination, long[]> published,
                           List<JmsSettlementLink> links) {
    }

    /**
     * What one acknowledge, commit or rollback settled.
     *
     * @param received  messages received in the session that it settled
     * @param published sends of the transaction that it ended
     * @param links     the spans to link the settlement to: at most {@code MAX_SPAN_LINKS} received and as many sent;
     *                  the span takes at most {@code MAX_SPAN_LINKS} of them
     */
    public record Settlement(int received, int published, List<JmsSettlementLink> links) {

        static final Settlement EMPTY = new Settlement(0, 0, List.of());

        public Settlement {
            links = links == null ? List.of() : List.copyOf(links);
        }

        public int count() {
            return received + published;
        }
    }
}
