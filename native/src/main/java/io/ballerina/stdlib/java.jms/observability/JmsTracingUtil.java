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

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.jms.JMSException;
import javax.jms.Message;

import static io.ballerina.stdlib.java.jms.observability.JmsObservabilityConstants.NONE;

/**
 * Distributed tracing of the JMS connector. Failures are logged at debug level and never affect messaging.
 *
 * @since 1.3.0
 */
public final class JmsTracingUtil {

    private static final Logger log = LoggerFactory.getLogger(JmsTracingUtil.class);

    static final String TRACEPARENT = "traceparent";
    static final List<String> TRACE_HEADERS = List.of(TRACEPARENT, "tracestate", "baggage");
    private static final String JMSX_GROUP_ID = "JMSXGroupID";
    private static final String JMSX_DELIVERY_COUNT = "JMSXDeliveryCount";

    private JmsTracingUtil() {
    }

    /**
     * Tags the client call running now with a destination and returns its observer context. Call it before the
     * call blocks, as the context belongs to the calling strand.
     */
    public static ObserverContext startCall(Environment env, JmsEventObserver observer, JmsDestination destination,
                                            String consumerGroup) {
        try {
            ObserverContext context = observer.tagRuntimeCall(env, destination.template());
            BSpan span = spanOf(context);
            if (span != null) {
                span.addTags(standardSpanTags(observer, destination, consumerGroup));
            }
            return context;
        } catch (Throwable t) {
            log.debug("Failed to tag a JMS call", t);
            return null;
        }
    }

    /**
     * Tags a call of a session, a Caller or a connection that is not about one destination: an acknowledge, a
     * commit, a rollback or a close. The destinations are those the session has not settled yet.
     */
    public static ObserverContext startSessionCall(Environment env, JmsSessionObserver session) {
        try {
            return startCall(env, session.connection(),
                    new JmsDestination(NONE, session.destinationTemplate(), NONE), NONE);
        } catch (Throwable t) {
            log.debug("Failed to tag a JMS session call", t);
            return null;
        }
    }

    /**
     * Adds the trace context of the call to the properties of an outgoing message. Properties the application set
     * win.
     */
    public static void injectTraceContext(ObserverContext context, Message message) {
        BSpan span = spanOf(context);
        if (span == null || message == null) {
            return;
        }
        try {
            injectHeaders(span.extractContextAsHttpHeaders(), message);
        } catch (Throwable t) {
            log.debug("Failed to inject the trace context into a JMS message", t);
        }
    }

    // Sets each header as a string property, unless the message already has that property
    static void injectHeaders(Map<String, String> headers, Message message) throws JMSException {
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (header.getValue() != null && !message.propertyExists(header.getKey())) {
                message.setStringProperty(header.getKey(), header.getValue());
            }
        }
    }

    /**
     * Tags the span of a send with the message it sent, and returns what a commit of the transaction links to, or
     * {@code null} when tracing is off.
     */
    public static JmsSettlementLink tracePublish(ObserverContext context, Message message, JmsDestination destination,
                                                 long size) {
        BSpan span = spanOf(context);
        if (span == null || message == null) {
            return null;
        }
        try {
            Map<String, String> tags = new HashMap<>();
            tags.put(JmsObservabilityConstants.TAG_EVENT_SIZE, String.valueOf(size));
            putIfPresent(tags, JmsObservabilityConstants.TAG_DESTINATION_NAME, destination.name());
            // The provider assigns the id as it sends
            putIfPresent(tags, JmsObservabilityConstants.TAG_EVENT_ID, message.getJMSMessageID());
            putIfPresent(tags, JmsObservabilityConstants.TAG_EVENT_CORRELATION_ID, message.getJMSCorrelationID());
            putIfPresent(tags, JmsObservabilityConstants.TAG_EVENT_KEY, stringProperty(message, JMSX_GROUP_ID));
            span.addTags(tags);
            return new JmsSettlementLink(span.extractContextAsHttpHeaders(), Map.of(), linkAttributes(message,
                    destination));
        } catch (Throwable t) {
            log.debug("Failed to trace a JMS publish", t);
            return null;
        }
    }

    /**
     * Tags the span of a receive with the message it returned and links it to the span that published the message.
     * A link is used because the receive span already has its own parent. Returns what a settlement of the message
     * links to, or {@code null} when tracing is off.
     */
    public static JmsSettlementLink traceReceive(ObserverContext context, Message message, JmsDestination destination,
                                                 long size) {
        BSpan span = spanOf(context);
        if (span == null || message == null) {
            return null;
        }
        try {
            span.addTags(deliveryTags(message, destination, size));
            Map<String, String> publishContext = traceHeadersOf(message);
            Map<String, String> attributes = linkAttributes(message, destination);
            if (!publishContext.isEmpty()) {
                new JmsSpanLink(publishContext, attributes).addTo(span);
            }
            return new JmsSettlementLink(span.extractContextAsHttpHeaders(), publishContext, attributes);
        } catch (Throwable t) {
            log.debug("Failed to trace a JMS receive", t);
            return null;
        }
    }

    /**
     * Creates the observer context of a listener handler run, for the strand properties under
     * {@code KEY_OBSERVER_CONTEXT}. The runtime starts the handler span from it, as a child of the span that
     * published the message. With tracing off it only carries the tags of the runtime's handler metrics.
     */
    public static ObserverContext createHandlerContext(JmsEventObserver observer, JmsConsumerScope scope,
                                                       Message message, long size) {
        if (!ObserveUtils.isObservabilityEnabled()) {
            return null;
        }
        try {
            ObserverContext context;
            if (ObserveUtils.isTracingEnabled()) {
                Map<String, String> spanTags = standardSpanTags(observer, scope.destination(), scope.consumerGroup());
                if (message != null) {
                    spanTags.putAll(deliveryTags(message, scope.destination(), size));
                }
                context = new JmsDeliveryObserverContext(spanTags, traceHeadersOf(message));
            } else {
                context = new ObserverContext();
            }
            observer.tagRuntimeContext(context, scope.destination().template());
            context.addTag(JmsObservabilityConstants.TAG_HANDLER_NAME, scope.handlerName());
            return context;
        } catch (Throwable t) {
            log.debug("Failed to create the observer context of a JMS handler", t);
            return null;
        }
    }

    /**
     * Returns what a settlement of a message given to a handler links to: the handler span, whose context exists
     * once the runtime starts it, and the span that published the message. {@code null} when tracing is off.
     */
    public static JmsSettlementLink handlerLink(ObserverContext handlerContext, Message message,
                                                JmsDestination destination) {
        if (!(handlerContext instanceof JmsDeliveryObserverContext) || !ObserveUtils.isTracingEnabled()) {
            return null;
        }
        try {
            return new JmsSettlementLink(handlerContext, traceHeadersOf(message),
                    linkAttributes(message, destination));
        } catch (Throwable t) {
            log.debug("Failed to keep the span of a JMS handler", t);
            return null;
        }
    }

    /**
     * Tags the span of an acknowledge, commit or rollback with what it settled, and links it to the span that
     * handed out or sent each message and to the span that published it, unless that span is its parent.
     *
     * @param outcome     the outcome to record: {@code accepted} or {@code released} for an acknowledge,
     *                    {@code committed} or {@code rolled_back} for a transaction
     * @param transaction whether the call ends a transaction, whose batch size is recorded even for one message
     */
    public static void traceSettlement(ObserverContext context, String outcome, JmsSessionObserver.Settlement settled,
                                       boolean transaction) {
        traceSettlement(context, outcome, null, settled, transaction);
    }

    /**
     * Tags the span of a failed commit: the provider rolls the transaction back, so it is recorded as
     * {@code rolled_back} with the reason {@code commit_failed}.
     */
    public static void traceFailedCommit(ObserverContext context, JmsSessionObserver.Settlement settled) {
        traceSettlement(context, JmsObservabilityConstants.OUTCOME_ROLLED_BACK,
                JmsObservabilityConstants.REASON_COMMIT_FAILED, settled, true);
    }

    private static void traceSettlement(ObserverContext context, String outcome, String reason,
                                        JmsSessionObserver.Settlement settled, boolean transaction) {
        BSpan span = spanOf(context);
        // An acknowledge that found nothing to settle settled nothing. A commit or rollback ends the transaction
        // even when it is empty, so it is still tagged
        if (span == null || settled == null || (!transaction && settled.count() == 0)) {
            return;
        }
        try {
            Map<String, String> tags = new HashMap<>();
            tags.put(JmsObservabilityConstants.TAG_EVENT_STAGE, JmsObservabilityConstants.STAGE_SETTLED);
            tags.put(JmsObservabilityConstants.TAG_EVENT_OUTCOME, outcome);
            if (reason != null) {
                tags.put(JmsObservabilityConstants.TAG_EVENT_OUTCOME_REASON, reason);
            }
            if (settled.count() > 1 || (transaction && settled.count() > 0)) {
                tags.put(JmsObservabilityConstants.TAG_EVENT_BATCH_SIZE, String.valueOf(settled.count()));
            }
            span.addTags(tags);
            Map<String, String> parentContext = traceContextOfParent(context);
            int links = 0;
            for (JmsSettlementLink link : settled.links()) {
                for (Map<String, String> linked : List.of(link.operationContext(), link.publishContext())) {
                    if (links >= JmsObservabilityConstants.MAX_SPAN_LINKS) {
                        return;
                    }
                    if (!linked.isEmpty() && !JmsSpanLink.sameSpan(linked, parentContext)) {
                        new JmsSpanLink(linked, link.attributes()).addTo(span);
                        links++;
                    }
                }
            }
        } catch (Throwable t) {
            log.debug("Failed to trace a JMS settlement", t);
        }
    }

    /**
     * Returns the outcome to record on the span of an acknowledge.
     */
    public static String acknowledgeOutcome(Throwable error) {
        return error == null ? JmsObservabilityConstants.OUTCOME_ACCEPTED : JmsObservabilityConstants.OUTCOME_RELEASED;
    }

    public static String commitOutcome() {
        return JmsObservabilityConstants.OUTCOME_COMMITTED;
    }

    public static String rollbackOutcome() {
        return JmsObservabilityConstants.OUTCOME_ROLLED_BACK;
    }

    static Map<String, String> standardSpanTags(JmsEventObserver observer, JmsDestination destination,
                                                String consumerGroup) {
        Map<String, String> tags = new HashMap<>();
        tags.put(JmsObservabilityConstants.TAG_SERVER_ADDRESS, observer.getServerAddress());
        tags.put(JmsObservabilityConstants.TAG_SERVER_PORT, observer.getServerPort());
        if (!NONE.equals(destination.kind())) {
            tags.put(JmsObservabilityConstants.TAG_DESTINATION_KIND, destination.kind());
        }
        if (!NONE.equals(destination.name())) {
            tags.put(JmsObservabilityConstants.TAG_DESTINATION_NAME, destination.name());
        }
        if (consumerGroup != null && !NONE.equals(consumerGroup)) {
            tags.put(JmsObservabilityConstants.TAG_CONSUMER_GROUP, consumerGroup);
        }
        tags.put(JmsObservabilityConstants.TAG_EVENT_TYPE, JmsObservabilityConstants.EVENT_TYPE_MESSAGE);
        return tags;
    }

    static Map<String, String> deliveryTags(Message message, JmsDestination destination, long size) {
        Map<String, String> tags = new HashMap<>();
        tags.put(JmsObservabilityConstants.TAG_EVENT_SIZE, String.valueOf(size));
        putIfPresent(tags, JmsObservabilityConstants.TAG_DESTINATION_NAME, destination.name());
        try {
            putIfPresent(tags, JmsObservabilityConstants.TAG_EVENT_ID, message.getJMSMessageID());
            putIfPresent(tags, JmsObservabilityConstants.TAG_EVENT_CORRELATION_ID, message.getJMSCorrelationID());
            putIfPresent(tags, JmsObservabilityConstants.TAG_EVENT_KEY, stringProperty(message, JMSX_GROUP_ID));
            if (message.getJMSTimestamp() > 0) {
                tags.put(JmsObservabilityConstants.TAG_EVENT_CREATED, String.valueOf(message.getJMSTimestamp()));
            }
            String redeliveries = redeliveryCount(message);
            if (redeliveries != null) {
                tags.put(JmsObservabilityConstants.TAG_EVENT_REDELIVERY_COUNT, redeliveries);
            }
        } catch (Throwable t) {
            log.debug("Failed to read the headers of a JMS message", t);
        }
        return tags;
    }

    /**
     * Returns the redeliveries so far: {@code JMSXDeliveryCount} minus one when the provider sets it, 0 for a
     * message that is not redelivered, or {@code null} when it is redelivered and the provider does not count.
     */
    static String redeliveryCount(Message message) {
        try {
            Object deliveryCount = message.getObjectProperty(JMSX_DELIVERY_COUNT);
            if (deliveryCount instanceof Number number) {
                return String.valueOf(Math.max(0, number.longValue() - 1));
            }
            return message.getJMSRedelivered() ? null : "0";
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Returns the W3C trace context carried in a message's properties, or an empty map when it has no
     * {@code traceparent}.
     */
    static Map<String, String> traceHeadersOf(Message message) {
        Map<String, String> traceHeaders = new HashMap<>();
        if (message == null) {
            return traceHeaders;
        }
        try {
            if (message.getObjectProperty(TRACEPARENT) == null) {
                return traceHeaders;
            }
            for (String key : TRACE_HEADERS) {
                Object value = message.getObjectProperty(key);
                if (value != null) {
                    traceHeaders.put(key, value instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8)
                            : String.valueOf(value));
                }
            }
        } catch (Throwable t) {
            log.debug("Failed to read the trace context of a JMS message", t);
            traceHeaders.clear();
        }
        return traceHeaders;
    }

    private static Map<String, String> linkAttributes(Message message, JmsDestination destination) {
        Map<String, String> attributes = new HashMap<>();
        putIfPresent(attributes, JmsObservabilityConstants.TAG_DESTINATION_NAME, destination.name());
        try {
            putIfPresent(attributes, JmsObservabilityConstants.TAG_EVENT_ID, message.getJMSMessageID());
        } catch (Throwable t) {
            log.debug("Failed to read the id of a JMS message", t);
        }
        return attributes;
    }

    private static String stringProperty(Message message, String name) {
        try {
            Object value = message.getObjectProperty(name);
            return value == null ? null : String.valueOf(value);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void putIfPresent(Map<String, String> tags, String key, String value) {
        if (value != null && !value.isEmpty() && !NONE.equals(value)) {
            tags.put(key, value);
        }
    }

    private static Map<String, String> traceContextOfParent(ObserverContext context) {
        BSpan parentSpan = spanOf(context.getParent());
        return parentSpan == null ? Map.of() : parentSpan.extractContextAsHttpHeaders();
    }

    // Null when tracing is off or the call is not observed. A new context is never created: one without a span
    // becomes the parent of the next observed call on the strand, which then fails to start.
    private static BSpan spanOf(ObserverContext context) {
        return context == null || !ObserveUtils.isTracingEnabled() ? null : context.getSpan();
    }
}
