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
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.jms.BytesMessage;
import javax.jms.Message;
import javax.jms.TextMessage;

import static io.ballerina.stdlib.java.jms.observability.JmsObservabilityConstants.NONE;

/**
 * Records the {@code event_*} metrics of one JMS connection and of the sessions, producers and consumers created
 * from it. A connection is one link to the provider.
 *
 * @since 1.3.0
 */
public final class JmsEventObserver {

    private static final Logger log = LoggerFactory.getLogger(JmsEventObserver.class);

    private static final String NATIVE_DATA_KEY = "JmsEventObserver";
    private static final BString CONTENT = StringUtils.fromString("content");
    private static final JmsEventObserver DISABLED = new JmsEventObserver(false, null);
    private static final String BROKER_LIST = "brokerlist=";
    // Ports of the schemes whose default port is known; a scheme not listed here gets none
    private static final Map<String, String> DEFAULT_PORTS = Map.of(
            "tcp", "61616",
            "nio", "61616",
            "amqp", "5672",
            "amqps", "5671",
            "stomp", "61613",
            "stomp+ssl", "61614",
            "mqtt", "1883",
            "ws", "80",
            "wss", "443");

    private enum LinkState { NEW, UP, DOWN, CLOSED }

    private final boolean enabled;
    private final String serverAddress;
    private final String serverPort;
    private final Set<JmsSessionObserver> sessions = ConcurrentHashMap.newKeySet();

    // A connection is a client's until the listener that created it marks it
    private volatile String type = JmsObservabilityConstants.TYPE_CLIENT;
    // Guarded by this
    private LinkState linkState = LinkState.NEW;
    // Whether the provider reported a failure before the connection was up, which start() must not hide
    private boolean failedBeforeUp = false;
    // Guarded by this. Set when close() takes its final snapshot of the sessions
    private boolean closing = false;

    JmsEventObserver(boolean enabled, String providerUrl) {
        this.enabled = enabled;
        String[] server = parseServer(providerUrl);
        this.serverAddress = server[0];
        this.serverPort = server[1];
    }

    /**
     * Creates the observer of a connection and attaches it to the Ballerina object, before the connection's
     * exception listener is installed, so that no failure callback is lost. Its link series is registered at 0.
     *
     * @return the observer, or one that records nothing
     */
    public static JmsEventObserver attach(BObject connection, String providerUrl) {
        try {
            JmsEventObserver observer = new JmsEventObserver(ObserveUtils.isObservabilityEnabled(), providerUrl);
            if (observer.enabled) {
                JmsMetricsUtil.reportLinksActive(observer.context(), 0);
            }
            connection.addNativeData(NATIVE_DATA_KEY, observer);
            return observer;
        } catch (Throwable t) {
            log.debug("Failed to attach the JMS connection observer", t);
            return new JmsEventObserver(false, null);
        }
    }

    /**
     * Records the connection having started, unless the provider already reported it failed.
     */
    public void started() {
        if (!enabled) {
            return;
        }
        // The check and the transition hold the same lock as connectionFailed(), so a failure reported during start
        // is either seen here or recorded after the link went up, which then takes it down again
        synchronized (this) {
            if (!failedBeforeUp) {
                linkState(true);
            }
        }
    }

    /**
     * Returns the observer attached to a connection, or one that records nothing.
     */
    public static JmsEventObserver of(BObject connection) {
        Object observer = connection == null ? null : connection.getNativeData(NATIVE_DATA_KEY);
        return observer instanceof JmsEventObserver jmsEventObserver ? jmsEventObserver : DISABLED;
    }

    static JmsEventObserver disabled() {
        return DISABLED;
    }

    /**
     * Marks the connection as the one a listener created, moving its link from the client series to the listener
     * series. The listener calls it right after it creates the connection, before any session exists.
     */
    public void markListener() {
        if (!enabled) {
            return;
        }
        try {
            synchronized (this) {
                if (JmsObservabilityConstants.TYPE_LISTENER.equals(type) || linkState == LinkState.CLOSED) {
                    return;
                }
                boolean up = linkState == LinkState.UP;
                if (up) {
                    JmsMetricsUtil.reportLinksActive(context(), -1);
                }
                type = JmsObservabilityConstants.TYPE_LISTENER;
                JmsMetricsUtil.reportLinksActive(context(), 0);
                if (up) {
                    JmsMetricsUtil.reportLinksActive(context(), 1);
                }
            }
        } catch (Throwable t) {
            log.debug("Failed to mark a JMS connection as a listener's", t);
        }
    }

    boolean isEnabled() {
        return enabled;
    }

    String getType() {
        return type;
    }

    String getServerAddress() {
        return serverAddress;
    }

    String getServerPort() {
        return serverPort;
    }

    void sessionOpened(JmsSessionObserver session) {
        if (!enabled) {
            return;
        }
        boolean late;
        synchronized (this) {
            late = closing;
            if (!late) {
                sessions.add(session);
            }
        }
        if (late) {
            // The connection closed after the session was created: closing it closed this session too
            session.closed();
        }
    }

    void sessionClosed(JmsSessionObserver session) {
        sessions.remove(session);
    }

    /**
     * Records one message published, or one that failed to publish.
     */
    void published(JmsDestination destination, long count, boolean success, long bytes) {
        if (!enabled) {
            return;
        }
        try {
            JmsMetricsUtil.reportEventStage(eventContext(destination, NONE),
                    JmsObservabilityConstants.STAGE_PUBLISHED,
                    success ? JmsObservabilityConstants.OUTCOME_SUCCESS : JmsObservabilityConstants.OUTCOME_FAILURE,
                    NONE, NONE, count);
            if (success) {
                JmsMetricsUtil.reportBytesTransferred(destinationContext(destination),
                        JmsObservabilityConstants.DIRECTION_OUTBOUND, bytes);
            }
        } catch (Throwable t) {
            log.debug("Failed to record a JMS publish", t);
        }
    }

    void received(JmsConsumerScope scope, long bytes) {
        if (!enabled) {
            return;
        }
        try {
            JmsMetricsUtil.reportEventStage(eventContext(scope.destination(), scope.consumerGroup()),
                    JmsObservabilityConstants.STAGE_RECEIVED, JmsObservabilityConstants.OUTCOME_SUCCESS, NONE,
                    scope.handlerName(), 1);
            JmsMetricsUtil.reportBytesTransferred(destinationContext(scope.destination()),
                    JmsObservabilityConstants.DIRECTION_INBOUND, bytes);
        } catch (Throwable t) {
            log.debug("Failed to record a JMS receive", t);
        }
    }

    void skipped(JmsConsumerScope scope, String reason) {
        if (!enabled) {
            return;
        }
        try {
            JmsMetricsUtil.reportEventStage(eventContext(scope.destination(), scope.consumerGroup()),
                    JmsObservabilityConstants.STAGE_RECEIVED, JmsObservabilityConstants.OUTCOME_SKIPPED, reason,
                    scope.handlerName(), 1);
        } catch (Throwable t) {
            log.debug("Failed to record a skipped JMS message", t);
        }
    }

    void settled(JmsConsumerScope scope, String outcome, String reason, long count) {
        if (!enabled) {
            return;
        }
        try {
            JmsMetricsUtil.reportEventStage(eventContext(scope.destination(), scope.consumerGroup()),
                    JmsObservabilityConstants.STAGE_SETTLED, outcome, reason, scope.handlerName(), count);
        } catch (Throwable t) {
            log.debug("Failed to record a JMS settlement", t);
        }
    }

    // A delta, not a value: several consumers on one destination share the series
    void inflight(JmsConsumerScope scope, long delta) {
        if (!enabled || delta == 0) {
            return;
        }
        try {
            JmsEventObserverContext observerContext = destinationContext(scope.destination());
            observerContext.addTag(JmsObservabilityConstants.TAG_CONSUMER_GROUP, scope.consumerGroup());
            observerContext.addTag(JmsObservabilityConstants.TAG_DESTINATION_PARTITION, NONE);
            JmsMetricsUtil.reportInProgress(observerContext, JmsObservabilityConstants.INPROGRESS_INFLIGHT, delta);
        } catch (Throwable t) {
            log.debug("Failed to record the JMS messages in flight", t);
        }
    }

    void bound(JmsConsumerScope scope, long startNanos, Throwable error) {
        if (!enabled) {
            return;
        }
        try {
            JmsMetricsUtil.reportDatabindingDuration(destinationContext(scope.destination()), scope.handlerName(),
                    errorType(error), (System.nanoTime() - startNanos) / 1_000_000_000.0);
        } catch (Throwable t) {
            log.debug("Failed to record a JMS data binding", t);
        }
    }

    /**
     * Records a change of the connection's state seen by an operation that reached the provider.
     */
    public void linkState(boolean up) {
        if (!enabled) {
            return;
        }
        try {
            synchronized (this) {
                if (linkState == LinkState.CLOSED) {
                    return;
                }
                if (up && linkState != LinkState.UP) {
                    JmsMetricsUtil.reportLinksActive(context(), 1);
                    linkState = LinkState.UP;
                } else if (!up && linkState == LinkState.UP) {
                    JmsMetricsUtil.reportLinksActive(context(), -1);
                    linkState = LinkState.DOWN;
                }
            }
        } catch (Throwable t) {
            log.debug("Failed to record the JMS link state", t);
        }
    }

    /**
     * Records a failed operation. Only a failure that says the provider cannot be reached takes the link down.
     */
    public void failed(Throwable error) {
        if (isConnectionError(error)) {
            linkState(false);
        }
    }

    /**
     * Records the provider reporting a problem with the connection through its exception listener.
     */
    public void connectionFailed() {
        if (!enabled) {
            return;
        }
        synchronized (this) {
            if (linkState == LinkState.NEW) {
                failedBeforeUp = true;
            }
            linkState(false);
        }
    }

    /**
     * Records the connection being closed. Closing a connection closes its sessions, so messages they have not
     * settled go back to the provider.
     */
    public void closed() {
        if (!enabled) {
            return;
        }
        try {
            List<JmsSessionObserver> open;
            synchronized (this) {
                closing = true;
                open = List.copyOf(sessions);
            }
            for (JmsSessionObserver session : open) {
                session.closed();
            }
            synchronized (this) {
                if (linkState == LinkState.UP) {
                    JmsMetricsUtil.reportLinksActive(context(), -1);
                }
                linkState = LinkState.CLOSED;
            }
        } catch (Throwable t) {
            log.debug("Failed to record a JMS connection close", t);
        }
    }

    synchronized boolean isUp() {
        return linkState == LinkState.UP;
    }

    private JmsEventObserverContext context() {
        return new JmsEventObserverContext(type, serverAddress, serverPort);
    }

    private JmsEventObserverContext destinationContext(JmsDestination destination) {
        return new JmsEventObserverContext(type, serverAddress, serverPort, destination);
    }

    private JmsEventObserverContext eventContext(JmsDestination destination, String consumerGroup) {
        JmsEventObserverContext observerContext = destinationContext(destination);
        observerContext.addTag(JmsObservabilityConstants.TAG_CONSUMER_GROUP, consumerGroup);
        // JMS has no partitions
        observerContext.addTag(JmsObservabilityConstants.TAG_DESTINATION_PARTITION, NONE);
        return observerContext;
    }

    /**
     * Adds the standard tags to the runtime's observer context of a handler run or client call, so the runtime's
     * own metrics can be filtered like the {@code event_*} metrics.
     */
    public void tagRuntimeContext(ObserverContext context, String destinationTemplate) {
        if (context == null) {
            return;
        }
        context.addTag(JmsObservabilityConstants.TAG_MODULE, JmsObservabilityConstants.MODULE_JMS);
        context.addTag(JmsObservabilityConstants.TAG_PROTOCOL, JmsObservabilityConstants.PROTOCOL_JMS);
        context.addTag(JmsObservabilityConstants.TAG_TYPE, type);
        context.addTag(JmsObservabilityConstants.TAG_DESTINATION_TEMPLATE,
                destinationTemplate == null || destinationTemplate.isEmpty() ? NONE : destinationTemplate);
        String host = JmsMetricsUtil.getHost();
        if (host != null) {
            context.addTag(JmsObservabilityConstants.TAG_HOST, host);
        }
    }

    /**
     * Tags the observer context of the client call running now and returns it, or {@code null} when the call is
     * not observed. No context is created when there is none.
     */
    public ObserverContext tagRuntimeCall(Environment env, String destinationTemplate) {
        if (env == null || !ObserveUtils.isObservabilityEnabled()) {
            return null;
        }
        try {
            ObserverContext context = ObserveUtils.getObserverContextOfCurrentFrame(env);
            tagRuntimeContext(context, destinationTemplate);
            return context;
        } catch (Throwable t) {
            log.debug("Failed to tag a JMS client call", t);
            return null;
        }
    }

    /**
     * Whether metrics or tracing is on, so that a payload size is worth computing.
     */
    public static boolean needsPayloadSize() {
        return ObserveUtils.isMetricsEnabled() || ObserveUtils.isTracingEnabled();
    }

    /**
     * Returns the payload size of a received message: the UTF-8 length of a text message or the body length of a
     * bytes message. 0 for other messages, which have no serialized size the connector can see.
     */
    public static long sizeOf(Message message) {
        try {
            if (message instanceof TextMessage textMessage) {
                String text = textMessage.getText();
                return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
            }
            if (message instanceof BytesMessage bytesMessage) {
                return bytesMessage.getBodyLength();
            }
        } catch (Throwable t) {
            return 0;
        }
        return 0;
    }

    /**
     * Returns the payload size of an outgoing Ballerina {@code jms:Message}, read from its content, as the JMS
     * bytes message is write-only until it is sent.
     */
    public static long sizeOf(BMap<BString, Object> message) {
        try {
            Object content = message == null ? null : message.get(CONTENT);
            if (content instanceof BString text) {
                return text.getValue().getBytes(StandardCharsets.UTF_8).length;
            }
            if (content instanceof BArray bytes) {
                return bytes.size();
            }
        } catch (Throwable t) {
            return 0;
        }
        return 0;
    }

    static String errorType(Throwable error) {
        if (error == null) {
            return NONE;
        }
        if (error instanceof BError bError) {
            String name = TypeUtils.getType(bError).getName();
            return name == null || name.isEmpty() ? JmsObservabilityConstants.OTHER_ERROR : name;
        }
        String name = error.getClass().getSimpleName();
        return name.isEmpty() ? JmsObservabilityConstants.OTHER_ERROR : name;
    }

    /**
     * Whether a failure says that the provider cannot be reached: an I/O failure somewhere in its causes.
     */
    static boolean isConnectionError(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 10; depth++) {
            if (cause instanceof IOException) {
                return true;
            }
            Throwable next = cause.getCause();
            if (next == null && cause instanceof javax.jms.JMSException jmsException) {
                next = jmsException.getLinkedException();
            }
            cause = next == cause ? null : next;
        }
        return false;
    }

    /**
     * Returns the lower-cased host and the port of the first broker in a JNDI provider URL. User info, paths and
     * query parameters are never read, so no credential reaches a tag. A failover or composite URL gives its first
     * broker; a WSO2 MB URL gives the first broker of its {@code brokerlist}.
     */
    static String[] parseServer(String providerUrl) {
        String[] unknown = {NONE, NONE};
        if (providerUrl == null || providerUrl.isBlank()) {
            return unknown;
        }
        String url = providerUrl.trim();
        int brokerList = url.toLowerCase(Locale.ROOT).indexOf(BROKER_LIST);
        if (brokerList >= 0) {
            url = url.substring(brokerList + BROKER_LIST.length()).replaceFirst("^['\"]", "");
        }
        String scheme = null;
        int separator = url.indexOf("://");
        if (separator >= 0) {
            int start = separator;
            while (start > 0 && isSchemeChar(url.charAt(start - 1))) {
                start--;
            }
            scheme = url.substring(start, separator).toLowerCase(Locale.ROOT);
            url = url.substring(separator + 3);
            if (url.startsWith("(")) {
                // A composite URL such as failover://(tcp://a:61616,tcp://b:61616): its first broker
                return parseServer(url.substring(1));
            }
        } else if (url.matches("^[A-Za-z][A-Za-z0-9+.-]*:[/(].*")) {
            // An opaque URL such as file:/path, or a composite one with no broker URL inside
            return unknown;
        }
        // User info can hold any of the delimiters below except '/', '?' and '#', so it is dropped first, up to its
        // last '@' before the path or query
        int at = url.substring(0, indexOfAny(url, "/?# ")).lastIndexOf('@');
        if (at >= 0) {
            url = url.substring(at + 1);
        }
        String authority = url.substring(0, indexOfAny(url, "/?#,)'\"; "));
        String host;
        String port = null;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0) {
                return unknown;
            }
            host = authority.substring(1, close);
            if (authority.length() > close + 2 && authority.charAt(close + 1) == ':') {
                port = authority.substring(close + 2);
            }
        } else {
            int colon = authority.indexOf(':');
            if (colon >= 0 && colon == authority.lastIndexOf(':')) {
                host = authority.substring(0, colon);
                port = authority.substring(colon + 1);
            } else {
                host = authority;
            }
        }
        if (host.isEmpty()) {
            return unknown;
        }
        if (port == null || port.isEmpty() || !port.chars().allMatch(Character::isDigit)) {
            port = scheme == null ? NONE : DEFAULT_PORTS.getOrDefault(scheme, NONE);
        }
        return new String[]{host.toLowerCase(Locale.ROOT), port};
    }

    // Index of the first of the given characters in the text, or its length if none is in it
    private static int indexOfAny(String text, String characters) {
        for (int i = 0; i < text.length(); i++) {
            if (characters.indexOf(text.charAt(i)) >= 0) {
                return i;
            }
        }
        return text.length();
    }

    private static boolean isSchemeChar(char c) {
        return Character.isLetterOrDigit(c) || c == '+' || c == '-' || c == '.';
    }
}
