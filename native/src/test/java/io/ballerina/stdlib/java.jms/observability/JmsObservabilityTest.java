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

import io.ballerina.runtime.api.creators.ErrorCreator;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.stdlib.java.jms.LoggingExceptionListener;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.io.EOFException;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import javax.jms.Destination;
import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.Session;
import javax.jms.TextMessage;

/**
 * Tests the parts of the JMS observability that do not need a broker. Metrics are off in these tests, so the
 * bookkeeping runs without reaching the metric registry.
 */
public class JmsObservabilityTest {

    private static final String TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final String URL = "tcp://localhost:61616";

    private static final JmsConsumerScope ORDERS = new JmsConsumerScope(
            new JmsDestination("orders", "orders", "queue"), null, null);
    private static final JmsConsumerScope AUDIT = new JmsConsumerScope(
            new JmsDestination("audit", "audit", "topic"), "audit-sub", "onMessage");

    // Server parsing

    @Test
    public void testServerOfTcpUrl() {
        Assert.assertEquals(JmsEventObserver.parseServer("tcp://Broker.Example.com:61617"),
                new String[]{"broker.example.com", "61617"});
    }

    @Test
    public void testDefaultPortOfScheme() {
        Assert.assertEquals(JmsEventObserver.parseServer("tcp://localhost"), new String[]{"localhost", "61616"});
        Assert.assertEquals(JmsEventObserver.parseServer("amqp://localhost"), new String[]{"localhost", "5672"});
        Assert.assertEquals(JmsEventObserver.parseServer("vm://localhost?broker.persistent=false"),
                new String[]{"localhost", "none"});
    }

    @Test
    public void testCredentialsAreNotInServer() {
        String[] server = JmsEventObserver.parseServer("tcp://admin:s3cret@localhost:61616?password=s3cret");
        Assert.assertEquals(server, new String[]{"localhost", "61616"});
        Assert.assertFalse(String.join(",", server).contains("s3cret"));
    }

    @Test
    public void testUserInfoWithDelimitersIsNotInServer() {
        Assert.assertEquals(JmsEventObserver.parseServer("tcp://user;secret@Broker.Example:61616"),
                new String[]{"broker.example", "61616"});
        Assert.assertEquals(JmsEventObserver.parseServer("tcp://us,er:p)w@host:61617"),
                new String[]{"host", "61617"});
        // An '@' in the path or query is not user info, and a ';' parameter still ends the authority
        Assert.assertEquals(JmsEventObserver.parseServer("tcp://host:61616?jms.user=a@b"),
                new String[]{"host", "61616"});
        Assert.assertEquals(JmsEventObserver.parseServer("tcp://host:61618;transport.trace=false"),
                new String[]{"host", "61618"});
        Assert.assertEquals(JmsEventObserver.parseServer("failover:(tcp://a:61616,tcp://u@b:61617)"),
                new String[]{"a", "61616"});
    }

    @Test
    public void testAtSignBeforeThePathIsAlwaysTakenAsUserInfo() {
        // "u;p@h" and "h:1;p=x@b" cannot be told apart by URI syntax. Text up to the last '@' is always dropped, so
        // a user name never becomes the server; a ';' parameter holding '@' (which no supported provider uses) gives
        // the text after it
        Assert.assertEquals(JmsEventObserver.parseServer("tcp://user;p=x@host:61618"),
                new String[]{"host", "61618"});
        Assert.assertEquals(JmsEventObserver.parseServer("tcp://host:61618;p=a@b"), new String[]{"b", "61616"});
    }

    @Test
    public void testFirstBrokerOfFailoverUrl() {
        Assert.assertEquals(JmsEventObserver.parseServer("failover:(tcp://a.example:61616,tcp://b.example:61617)"
                + "?randomize=false"), new String[]{"a.example", "61616"});
        Assert.assertEquals(JmsEventObserver.parseServer("failover://(ssl://c.example:61618,tcp://d:1)"),
                new String[]{"c.example", "61618"});
    }

    @Test
    public void testFirstBrokerOfWso2MbUrl() {
        String[] server = JmsEventObserver.parseServer(
                "amqp://admin:admin@clientID/carbon?brokerlist='tcp://mb.example:5673'");
        Assert.assertEquals(server, new String[]{"mb.example", "5673"});
    }

    @Test
    public void testIpv6Server() {
        Assert.assertEquals(JmsEventObserver.parseServer("tcp://[::1]:61616"), new String[]{"::1", "61616"});
        Assert.assertEquals(JmsEventObserver.parseServer("tcp://[::1]"), new String[]{"::1", "61616"});
    }

    @Test
    public void testServerWithoutScheme() {
        Assert.assertEquals(JmsEventObserver.parseServer("localhost:61616"), new String[]{"localhost", "61616"});
        Assert.assertEquals(JmsEventObserver.parseServer("localhost"), new String[]{"localhost", "none"});
    }

    @Test
    public void testUnknownServer() {
        Assert.assertEquals(JmsEventObserver.parseServer(null), new String[]{"none", "none"});
        Assert.assertEquals(JmsEventObserver.parseServer("  "), new String[]{"none", "none"});
        Assert.assertEquals(JmsEventObserver.parseServer("file:/opt/jndi/bindings"), new String[]{"none", "none"});
        Assert.assertEquals(JmsEventObserver.parseServer("tcp://[::1"), new String[]{"none", "none"});
        Assert.assertEquals(JmsEventObserver.parseServer("tcp://host:port"), new String[]{"host", "61616"});
    }

    // Errors

    @Test
    public void testErrorType() {
        Assert.assertEquals(JmsEventObserver.errorType(null), "none");
        Assert.assertEquals(JmsEventObserver.errorType(new IllegalStateException()), "IllegalStateException");
        Assert.assertEquals(JmsEventObserver.errorType(new Exception() { }), "_OTHER");
        // A Ballerina error is named by its type
        Assert.assertEquals(JmsEventObserver.errorType(ErrorCreator.createError(StringUtils.fromString("failed"))),
                "error");
    }

    @Test
    public void testConnectionError() {
        Assert.assertTrue(JmsEventObserver.isConnectionError(new IOException("reset")));
        Assert.assertTrue(JmsEventObserver.isConnectionError(new RuntimeException(new EOFException())));
        JMSException linked = new JMSException("failed");
        linked.setLinkedException(new IOException("broken pipe"));
        Assert.assertTrue(JmsEventObserver.isConnectionError(linked));
        Assert.assertFalse(JmsEventObserver.isConnectionError(new JMSException("not allowed")));
        Assert.assertFalse(JmsEventObserver.isConnectionError(null));
    }

    // Destinations and scopes

    @Test
    public void testDestinationOfJmsDestination() {
        Assert.assertEquals(JmsDestination.of(FakeJms.queue("orders")), new JmsDestination("orders", "orders",
                "queue"));
        Assert.assertEquals(JmsDestination.of(FakeJms.topic("prices")), new JmsDestination("prices", "prices",
                "topic"));
        Assert.assertEquals(JmsDestination.of(FakeJms.temporaryQueue("ID:abc:1")),
                new JmsDestination("ID:abc:1", "temporary", "queue"));
        Assert.assertEquals(JmsDestination.of(FakeJms.temporaryTopic("ID:abc:2")),
                new JmsDestination("ID:abc:2", "temporary", "topic"));
        Assert.assertEquals(JmsDestination.of(FakeJms.otherDestination()), JmsDestination.UNKNOWN);
        Assert.assertEquals(JmsDestination.of((Destination) null), JmsDestination.UNKNOWN);
    }

    @Test
    public void testDestinationDefaults() {
        JmsDestination destination = new JmsDestination(null, "", null);
        Assert.assertEquals(destination, JmsDestination.UNKNOWN);
    }

    @Test
    public void testConsumerScopeDefaults() {
        JmsConsumerScope scope = new JmsConsumerScope(null, "", null);
        Assert.assertEquals(scope.destination(), JmsDestination.UNKNOWN);
        Assert.assertEquals(scope.consumerGroup(), "none");
        Assert.assertEquals(scope.handlerName(), "none");
        Assert.assertEquals(scope.forHandler("onMessage").handlerName(), "onMessage");
        Assert.assertEquals(JmsConsumerScope.of(null).destination(), JmsDestination.UNKNOWN);
    }

    // Messages

    @Test
    public void testSizeOfMessages() {
        Assert.assertEquals(JmsEventObserver.sizeOf(FakeJms.textMessage("héllo", Map.of(), Map.of())), 6);
        Assert.assertEquals(JmsEventObserver.sizeOf(FakeJms.textMessage(null, Map.of(), Map.of())), 0);
        Assert.assertEquals(JmsEventObserver.sizeOf(FakeJms.bytesMessage(42)), 42);
        Assert.assertEquals(JmsEventObserver.sizeOf(FakeJms.plainMessage(Map.of())), 0);
        Assert.assertEquals(JmsEventObserver.sizeOf((Message) null), 0);
    }

    @Test
    public void testTraceHeadersNeedTraceparent() {
        Assert.assertTrue(JmsTracingUtil.traceHeadersOf(FakeJms.plainMessage(Map.of("tracestate", "a=b"))).isEmpty());
        Assert.assertTrue(JmsTracingUtil.traceHeadersOf(null).isEmpty());
    }

    @Test
    public void testTraceHeadersAreRead() {
        Message message = FakeJms.plainMessage(Map.of("traceparent", TRACEPARENT, "tracestate",
                "vendor=value".getBytes(java.nio.charset.StandardCharsets.UTF_8), "orderId", 42));
        Map<String, String> traceHeaders = JmsTracingUtil.traceHeadersOf(message);
        Assert.assertEquals(traceHeaders, Map.of("traceparent", TRACEPARENT, "tracestate", "vendor=value"));
    }

    @Test
    public void testInjectionKeepsPropertiesTheApplicationSet() throws JMSException {
        TextMessage message = FakeJms.textMessage("x", Map.of(), Map.of("traceparent", "set-by-app"));
        JmsTracingUtil.injectHeaders(Map.of("traceparent", TRACEPARENT, "tracestate", "a=b"), message);
        Assert.assertEquals(message.getStringProperty("traceparent"), "set-by-app");
        Assert.assertEquals(message.getStringProperty("tracestate"), "a=b");
    }

    @Test
    public void testInjectionIntoMessageWithoutProperties() throws JMSException {
        TextMessage message = FakeJms.textMessage("x", Map.of(), Map.of());
        JmsTracingUtil.injectHeaders(Map.of("traceparent", TRACEPARENT), message);
        Assert.assertEquals(message.getStringProperty("traceparent"), TRACEPARENT);
    }

    @Test
    public void testRedeliveryCount() {
        Assert.assertEquals(JmsTracingUtil.redeliveryCount(FakeJms.plainMessage(Map.of("JMSXDeliveryCount", 3))),
                "2");
        Assert.assertEquals(JmsTracingUtil.redeliveryCount(FakeJms.plainMessage(Map.of("JMSXDeliveryCount", 0))),
                "0");
        Assert.assertEquals(JmsTracingUtil.redeliveryCount(FakeJms.plainMessage(Map.of())), "0");
        Message redelivered = FakeJms.textMessage("x", FakeJms.headers("JMSRedelivered", true), Map.of());
        Assert.assertNull(JmsTracingUtil.redeliveryCount(redelivered));
    }

    @Test
    public void testDeliveryTags() {
        TextMessage message = FakeJms.textMessage("hello", FakeJms.headers("JMSMessageID", "ID:1",
                "JMSCorrelationID", "corr-1", "JMSTimestamp", 1700000000000L),
                Map.of("JMSXGroupID", "group-a", "JMSXDeliveryCount", 1));
        Map<String, String> tags = JmsTracingUtil.deliveryTags(message, ORDERS.destination(), 5);
        Assert.assertEquals(tags.get("event.id"), "ID:1");
        Assert.assertEquals(tags.get("event.correlation_id"), "corr-1");
        Assert.assertEquals(tags.get("event.key"), "group-a");
        Assert.assertEquals(tags.get("event.created"), "1700000000000");
        Assert.assertEquals(tags.get("event.redelivery_count"), "0");
        Assert.assertEquals(tags.get("event.size"), "5");
        Assert.assertEquals(tags.get("destination.name"), "orders");
    }

    @Test
    public void testDeliveryTagsLeaveOutWhatIsMissing() {
        Map<String, String> tags = JmsTracingUtil.deliveryTags(FakeJms.textMessage("x", Map.of(), Map.of()),
                JmsDestination.UNKNOWN, 1);
        Assert.assertFalse(tags.containsKey("event.id"));
        Assert.assertFalse(tags.containsKey("event.created"));
        Assert.assertFalse(tags.containsKey("destination.name"));
    }

    @Test
    public void testStandardSpanTags() {
        JmsEventObserver connection = new JmsEventObserver(true, URL);
        Map<String, String> tags = JmsTracingUtil.standardSpanTags(connection, AUDIT.destination(), "audit-sub");
        Assert.assertEquals(tags.get("server.address"), "localhost");
        Assert.assertEquals(tags.get("server.port"), "61616");
        Assert.assertEquals(tags.get("destination.kind"), "topic");
        Assert.assertEquals(tags.get("consumer.group"), "audit-sub");
        Assert.assertFalse(JmsTracingUtil.standardSpanTags(connection, JmsDestination.UNKNOWN, "none")
                .containsKey("consumer.group"));
    }

    @Test
    public void testOutcomes() {
        Assert.assertEquals(JmsTracingUtil.acknowledgeOutcome(null), "accepted");
        Assert.assertEquals(JmsTracingUtil.acknowledgeOutcome(new JMSException("x")), "released");
        Assert.assertEquals(JmsTracingUtil.commitOutcome(), "committed");
        Assert.assertEquals(JmsTracingUtil.rollbackOutcome(), "rolled_back");
    }

    // Span links

    @Test
    public void testSameSpan() {
        Map<String, String> context = Map.of("traceparent", TRACEPARENT);
        Assert.assertTrue(JmsSpanLink.sameSpan(context, Map.of("traceparent",
                "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-00")));
        Assert.assertFalse(JmsSpanLink.sameSpan(context, Map.of("traceparent",
                "00-0af7651916cd43dd8448eb211c80319c-00f067aa0ba902b7-01")));
        Assert.assertFalse(JmsSpanLink.sameSpan(context, Map.of()));
        Assert.assertFalse(JmsSpanLink.sameSpan(null, context));
        Assert.assertFalse(JmsSpanLink.sameSpan(Map.of("traceparent", "bad"), context));
    }

    @Test
    public void testLinksAreSkippedOnRuntimeWithoutThem() {
        boolean supported = JmsSpanLink.isSupported();
        try {
            JmsSpanLink.setSupported(false);
            // Returns before touching the span, as a runtime before 2201.14.2 has no BSpan.addLink
            new JmsSpanLink(Map.of("traceparent", TRACEPARENT), Map.of()).addTo(null);
        } finally {
            JmsSpanLink.setSupported(supported);
        }
    }

    @Test
    public void testSettlementLinkContexts() {
        JmsSettlementLink link = new JmsSettlementLink(Map.of("traceparent", TRACEPARENT), null, null);
        Assert.assertEquals(link.operationContext().get("traceparent"), TRACEPARENT);
        Assert.assertTrue(link.publishContext().isEmpty());
        Assert.assertTrue(link.attributes().isEmpty());
        Assert.assertTrue(new JmsSettlementLink(null, Map.of(), Map.of()).operationContext().isEmpty());
        Assert.assertTrue(new JmsSettlementLink(new io.ballerina.runtime.observability.ObserverContext(), null,
                null).operationContext().isEmpty());
    }

    // Settlement bookkeeping

    @Test
    public void testAutoAcknowledgeSettlesOnDelivery() {
        JmsSessionObserver session = session(Session.AUTO_ACKNOWLEDGE);
        session.delivered(ORDERS, 10, true, null);
        session.delivered(ORDERS, 10, false, null);
        Assert.assertEquals(session.inflight(), 0);
        Assert.assertEquals(session.acknowledged(null), JmsSessionObserver.Settlement.EMPTY);
        Assert.assertEquals(session(Session.DUPS_OK_ACKNOWLEDGE).acknowledged(null).count(), 0);
    }

    @Test
    public void testClientAcknowledgeSettlesEveryMessageOfTheSessionOnce() {
        JmsSessionObserver session = session(Session.CLIENT_ACKNOWLEDGE);
        session.delivered(ORDERS, 10, true, null);
        session.delivered(ORDERS, 10, true, null);
        session.delivered(AUDIT, 10, true, null);
        Assert.assertEquals(session.inflight(), 3);
        Assert.assertEquals(session.destinationTemplate(), "audit,orders");
        JmsSessionObserver.Settlement settled = session.acknowledged(null);
        Assert.assertEquals(settled.received(), 3);
        Assert.assertEquals(session.inflight(), 0);
        Assert.assertEquals(session.acknowledged(null).count(), 0);
        Assert.assertEquals(session.destinationTemplate(), "none");
    }

    @Test
    public void testUnboundMessageIsNotHeldForSettlement() {
        for (int ackMode : new int[]{Session.CLIENT_ACKNOWLEDGE, Session.SESSION_TRANSACTED}) {
            JmsSessionObserver session = session(ackMode);
            session.delivered(ORDERS, 10, false, null);
            Assert.assertEquals(session.inflight(), 0);
            Assert.assertEquals(session.acknowledged(null).count() + session.committed(null).count(), 0);
            Assert.assertEquals(session.rolledBack(null).count(), 0);
        }
    }

    @Test
    public void testFailedAcknowledgeIsCountedOnce() {
        JmsSessionObserver session = session(Session.CLIENT_ACKNOWLEDGE);
        session.delivered(ORDERS, 10, true, null);
        Assert.assertEquals(session.acknowledged(new JMSException("failed")).received(), 1);
        Assert.assertEquals(session.acknowledged(null).received(), 0);
    }

    @Test
    public void testNothingIsSettledAfterClose() {
        JmsSessionObserver session = session(Session.CLIENT_ACKNOWLEDGE);
        session.delivered(ORDERS, 10, true, null);
        session.closed();
        Assert.assertEquals(session.inflight(), 0);
        Assert.assertEquals(session.acknowledged(null).count(), 0);
        session.delivered(ORDERS, 10, true, null);
        Assert.assertEquals(session.inflight(), 0);
        // A second close counts nothing again
        session.closed();
    }

    @Test
    public void testCommitSettlesReceivesAndPublishesSends() {
        JmsSessionObserver session = session(Session.SESSION_TRANSACTED);
        session.delivered(ORDERS, 10, true, null);
        session.published(AUDIT.destination(), 20, null, null);
        session.published(AUDIT.destination(), 20, null, null);
        session.published(AUDIT.destination(), 0, new JMSException("rejected"), null);
        Assert.assertEquals(session.inflight(), 1);
        Assert.assertEquals(session.pendingPublishes(), 2);
        JmsSessionObserver.Settlement settled = session.committed(null);
        Assert.assertEquals(settled.received(), 1);
        Assert.assertEquals(settled.published(), 2);
        Assert.assertEquals(settled.count(), 3);
        Assert.assertEquals(session.pendingPublishes(), 0);
        Assert.assertEquals(session.committed(null).count(), 0);
    }

    @Test
    public void testFailedCommitEndsTheTransaction() {
        JmsSessionObserver session = session(Session.SESSION_TRANSACTED);
        session.delivered(ORDERS, 10, true, null);
        session.published(ORDERS.destination(), 5, null, null);
        Assert.assertEquals(session.committed(new JMSException("failed", "x")).count(), 2);
        Assert.assertEquals(session.inflight(), 0);
        Assert.assertEquals(session.pendingPublishes(), 0);
    }

    @Test
    public void testRollback() {
        JmsSessionObserver session = session(Session.SESSION_TRANSACTED);
        session.delivered(ORDERS, 10, true, null);
        session.published(ORDERS.destination(), 5, null, null);
        // A failed rollback leaves the transaction as it was
        Assert.assertEquals(session.rolledBack(new JMSException("failed")).count(), 0);
        Assert.assertEquals(session.inflight(), 1);
        JmsSessionObserver.Settlement settled = session.rolledBack(null);
        Assert.assertEquals(settled.received(), 1);
        Assert.assertEquals(settled.published(), 1);
        Assert.assertEquals(session.inflight(), 0);
        Assert.assertEquals(session.pendingPublishes(), 0);
    }

    @Test
    public void testTransactionCallsOutsideTheirMode() {
        JmsSessionObserver session = session(Session.CLIENT_ACKNOWLEDGE);
        session.delivered(ORDERS, 10, true, null);
        Assert.assertEquals(session.committed(null).count(), 0);
        Assert.assertEquals(session.rolledBack(null).count(), 0);
        Assert.assertEquals(session.inflight(), 1);
        JmsSessionObserver transacted = session(Session.SESSION_TRANSACTED);
        transacted.delivered(ORDERS, 10, true, null);
        Assert.assertEquals(transacted.acknowledged(null).count(), 0);
        Assert.assertEquals(transacted.inflight(), 1);
    }

    @Test
    public void testSendOutsideATransactionIsNotHeld() {
        JmsSessionObserver session = session(Session.AUTO_ACKNOWLEDGE);
        session.published(ORDERS.destination(), 5, null, null);
        Assert.assertEquals(session.pendingPublishes(), 0);
    }

    @Test
    public void testLinksAreCappedButCountsAreExact() {
        JmsSessionObserver session = session(Session.SESSION_TRANSACTED);
        JmsSettlementLink link = new JmsSettlementLink(Map.of("traceparent", TRACEPARENT), Map.of(), Map.of());
        for (int i = 0; i < 200; i++) {
            session.delivered(ORDERS, 1, true, link);
            session.published(AUDIT.destination(), 1, null, link);
        }
        JmsSessionObserver.Settlement settled = session.committed(null);
        Assert.assertEquals(settled.received(), 200);
        Assert.assertEquals(settled.published(), 200);
        // Received and sent candidates are capped apart; the span takes at most MAX_SPAN_LINKS of them
        Assert.assertEquals(settled.links().size(), 2 * JmsObservabilityConstants.MAX_SPAN_LINKS);
    }

    @Test
    public void testSendsAreNotCrowdedOutByAFullBatchOfReceives() {
        JmsSessionObserver session = session(Session.SESSION_TRANSACTED);
        JmsSettlementLink received = new JmsSettlementLink(Map.of("traceparent", TRACEPARENT), Map.of(), Map.of());
        for (int i = 0; i < JmsObservabilityConstants.MAX_SPAN_LINKS; i++) {
            session.delivered(ORDERS, 1, true, received);
        }
        JmsSettlementLink sent = new JmsSettlementLink(Map.of(), Map.of("traceparent", TRACEPARENT), Map.of());
        session.published(AUDIT.destination(), 1, null, sent);
        Assert.assertTrue(session.committed(null).links().contains(sent));
    }

    @Test
    public void testClosingTheConnectionClosesItsSessions() {
        JmsEventObserver connection = new JmsEventObserver(true, URL);
        JmsSessionObserver first = new JmsSessionObserver(connection, Session.CLIENT_ACKNOWLEDGE);
        JmsSessionObserver second = new JmsSessionObserver(connection, Session.SESSION_TRANSACTED);
        connection.sessionOpened(first);
        connection.sessionOpened(second);
        first.delivered(ORDERS, 1, true, null);
        second.delivered(ORDERS, 1, true, null);
        connection.closed();
        Assert.assertEquals(first.inflight(), 0);
        Assert.assertEquals(second.inflight(), 0);
        Assert.assertEquals(first.acknowledged(null).count(), 0);
        Assert.assertFalse(connection.isUp());
    }

    @Test
    public void testSessionOpenedAfterCloseIsClosed() {
        JmsEventObserver connection = new JmsEventObserver(true, URL);
        connection.closed();
        JmsSessionObserver late = new JmsSessionObserver(connection, Session.CLIENT_ACKNOWLEDGE);
        connection.sessionOpened(late);
        late.delivered(ORDERS, 1, true, null);
        Assert.assertEquals(late.inflight(), 0);
        Assert.assertEquals(late.acknowledged(null).count(), 0);
    }

    // Link state

    @Test
    public void testLinkIsUpOnceTheConnectionStarts() {
        JmsEventObserver connection = new JmsEventObserver(true, URL);
        Assert.assertFalse(connection.isUp());
        connection.started();
        Assert.assertTrue(connection.isUp());
        Assert.assertEquals(connection.getType(), "client");
        // The listener's mark moves the link to the listener series and keeps it up
        connection.markListener();
        Assert.assertEquals(connection.getType(), "listener");
        Assert.assertTrue(connection.isUp());
        connection.markListener();
        Assert.assertEquals(connection.getType(), "listener");
        connection.linkState(false);
        Assert.assertFalse(connection.isUp());
        connection.failed(new IOException("reset"));
        connection.linkState(true);
        Assert.assertTrue(connection.isUp());
        connection.failed(new JMSException("not allowed"));
        Assert.assertTrue(connection.isUp());
        connection.connectionFailed();
        Assert.assertFalse(connection.isUp());
    }

    @Test
    public void testFailureDuringStartIsNotHidden() {
        JmsEventObserver connection = new JmsEventObserver(true, URL);
        connection.connectionFailed();
        connection.started();
        Assert.assertFalse(connection.isUp());
        // A later operation that reaches the provider brings it up
        connection.linkState(true);
        Assert.assertTrue(connection.isUp());
    }

    @Test
    public void testFailureRacingStartNeverLeavesTheLinkUp() throws Exception {
        // Whichever of start() and the provider's failure callback runs first, a failed connection ends down
        for (int round = 0; round < 2000; round++) {
            JmsEventObserver connection = new JmsEventObserver(true, URL);
            java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(2);
            Thread starter = Thread.ofPlatform().start(() -> {
                await(barrier);
                connection.started();
            });
            Thread failure = Thread.ofPlatform().start(() -> {
                await(barrier);
                connection.connectionFailed();
            });
            starter.join();
            failure.join();
            Assert.assertFalse(connection.isUp(), "A connection that failed during start is up in round " + round);
        }
    }

    private static void await(java.util.concurrent.CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    public void testClosedLinkStaysClosed() {
        JmsEventObserver connection = new JmsEventObserver(true, URL);
        connection.started();
        connection.closed();
        connection.linkState(true);
        connection.started();
        connection.markListener();
        Assert.assertFalse(connection.isUp());
        Assert.assertEquals(connection.getType(), "client");
    }

    @Test
    public void testDeliveryRecordedAfterCloseIsNotLeftInFlight() {
        JmsSessionObserver session = session(Session.CLIENT_ACKNOWLEDGE);
        session.closed();
        session.delivered(ORDERS, 10, true, null);
        Assert.assertEquals(session.inflight(), 0);
        Assert.assertEquals(session.acknowledged(null).count(), 0);
    }

    @Test
    public void testDisabledObserversRecordNothing() {
        JmsEventObserver connection = JmsEventObserver.of(null);
        connection.markListener();
        connection.started();
        connection.connectionFailed();
        connection.linkState(true);
        connection.closed();
        Assert.assertFalse(connection.isUp());
        Assert.assertNull(connection.tagRuntimeCall(null, "none"));
        connection.tagRuntimeContext(null, "none");
        JmsSessionObserver session = JmsSessionObserver.of((io.ballerina.runtime.api.values.BObject) null);
        session.delivered(ORDERS, 1, true, null);
        session.published(ORDERS.destination(), 1, null, null);
        session.bound(ORDERS, System.nanoTime(), null);
        session.closed();
        session.shareWith((io.ballerina.runtime.api.values.BObject) null);
        Assert.assertEquals(session.acknowledged(null), JmsSessionObserver.Settlement.EMPTY);
        Assert.assertEquals(session.committed(null), JmsSessionObserver.Settlement.EMPTY);
        Assert.assertEquals(session.rolledBack(null), JmsSessionObserver.Settlement.EMPTY);
        Assert.assertEquals(session.destinationTemplate(), "none");
        Assert.assertNull(JmsSessionObserver.of((io.ballerina.runtime.api.values.BMap<?, ?>) null));
        Assert.assertSame(session.connection(), connection);
    }

    @Test
    public void testTracingIsANoOpWhenOff() {
        TextMessage message = FakeJms.textMessage("x", Map.of(), Map.of());
        JmsTracingUtil.injectTraceContext(null, message);
        Assert.assertNull(JmsTracingUtil.tracePublish(null, message, ORDERS.destination(), 1));
        Assert.assertNull(JmsTracingUtil.traceReceive(null, message, ORDERS.destination(), 1));
        Assert.assertNull(JmsTracingUtil.handlerLink(null, message, ORDERS.destination()));
        Assert.assertNull(JmsTracingUtil.createHandlerContext(new JmsEventObserver(true, URL), ORDERS, message, 1));
        JmsTracingUtil.traceSettlement(null, "accepted", JmsSessionObserver.Settlement.EMPTY, false);
    }

    // Observability never breaks messaging

    @Test
    public void testFailuresInsideTheConnectionObserverAreContained() {
        JmsEventObserver connection = new JmsEventObserver(true, URL);
        // A null scope or destination makes each recording fail inside its own guard
        connection.published(null, 1, true, 10);
        connection.received(null, 10);
        connection.skipped(null, JmsObservabilityConstants.REASON_VALIDATION_FAILED);
        connection.settled(null, JmsObservabilityConstants.OUTCOME_ACCEPTED, JmsObservabilityConstants.NONE, 1);
        connection.inflight(null, 1);
        connection.bound(null, System.nanoTime(), null);
        Assert.assertTrue(connection.isEnabled());
    }

    @Test
    public void testDisabledObserverRecordsNothing() {
        JmsEventObserver connection = JmsEventObserver.disabled();
        connection.published(ORDERS.destination(), 1, true, 10);
        connection.received(ORDERS, 10);
        connection.skipped(ORDERS, JmsObservabilityConstants.REASON_VALIDATION_FAILED);
        connection.settled(ORDERS, JmsObservabilityConstants.OUTCOME_ACCEPTED, JmsObservabilityConstants.NONE, 1);
        connection.inflight(ORDERS, 1);
        connection.bound(ORDERS, System.nanoTime(), null);
        connection.started();
        connection.markListener();
        connection.connectionFailed();
        connection.closed();
        JmsSessionObserver session = new JmsSessionObserver(connection, Session.CLIENT_ACKNOWLEDGE);
        connection.sessionOpened(session);
        session.delivered(ORDERS, 10, true, null);
        Assert.assertEquals(session.inflight(), 0);
        Assert.assertEquals(session.acknowledged(null), JmsSessionObserver.Settlement.EMPTY);
        Assert.assertFalse(connection.isUp());
    }

    @Test
    public void testAttachWithoutAConnectionGivesADisabledObserver() {
        JmsEventObserver observer = JmsEventObserver.attach(null, URL);
        Assert.assertFalse(observer.isEnabled());
        // A session observer that cannot be attached is not an error either
        JmsSessionObserver.attach(null, null, Session.AUTO_ACKNOWLEDGE);
        Assert.assertEquals(JmsSessionObserver.of((BObject) null).inflight(), 0);
    }

    @Test
    public void testUnreadableMessageGivesSafeDefaults() {
        TextMessage message = FakeJms.unreadableMessage();
        Assert.assertEquals(JmsEventObserver.sizeOf(message), 0);
        Assert.assertTrue(JmsTracingUtil.traceHeadersOf(message).isEmpty());
        Assert.assertNull(JmsTracingUtil.redeliveryCount(message));
        Map<String, String> tags = JmsTracingUtil.deliveryTags(message, ORDERS.destination(), 5);
        Assert.assertEquals(tags.get(JmsObservabilityConstants.TAG_EVENT_SIZE), "5");
        Assert.assertFalse(tags.containsKey(JmsObservabilityConstants.TAG_EVENT_ID));
    }

    @Test
    public void testUnreadableDestinationIsUnknown() {
        Assert.assertEquals(JmsDestination.of(FakeJms.unreadableQueue()), JmsDestination.UNKNOWN);
        Assert.assertEquals(JmsDestination.of((Destination) null), JmsDestination.UNKNOWN);
        Assert.assertEquals(JmsDestination.of((BMap<BString, Object>) null), JmsDestination.UNKNOWN);
    }

    @Test
    public void testScopeDefaults() {
        JmsConsumerScope scope = new JmsConsumerScope(null, null, "");
        Assert.assertEquals(scope.destination(), JmsDestination.UNKNOWN);
        Assert.assertEquals(scope.consumerGroup(), JmsObservabilityConstants.NONE);
        Assert.assertEquals(scope.handlerName(), JmsObservabilityConstants.NONE);
        Assert.assertEquals(scope.forHandler(null).handlerName(), JmsObservabilityConstants.NONE);
        Assert.assertEquals(JmsConsumerScope.of(null).destination(), JmsDestination.UNKNOWN);
        // Attaching to no consumer is ignored
        scope.attachTo(null);
    }

    @Test
    public void testHandlerContextCarriesThePublisherTraceContext() {
        Map<String, String> publishContext = Map.of("traceparent", TRACEPARENT);
        JmsDeliveryObserverContext context = new JmsDeliveryObserverContext(new HashMap<>(), publishContext);
        Assert.assertEquals(context.getProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES), publishContext);
        Assert.assertNull(new JmsDeliveryObserverContext(new HashMap<>(), Map.of())
                .getProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES));
        // Without a span there is nothing to tag
        context.setSpan(null);
        Assert.assertNull(context.getSpan());
    }

    @Test
    public void testExceptionListenerWithoutAConnection() {
        // The no-argument listener has no connection, so the failure is only logged
        new LoggingExceptionListener().onException(new JMSException("down"));
        new LoggingExceptionListener(null).onException(new JMSException("down"));
    }

    private static JmsSessionObserver session(int ackMode) {
        JmsEventObserver connection = new JmsEventObserver(true, URL);
        JmsSessionObserver session = new JmsSessionObserver(connection, ackMode);
        connection.sessionOpened(session);
        return session;
    }
}
