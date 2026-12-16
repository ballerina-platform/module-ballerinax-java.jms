/*
 * Copyright (c) 2023, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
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

package io.ballerina.stdlib.java.jms.consumer;

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.stdlib.java.jms.BallerinaJmsException;
import io.ballerina.stdlib.java.jms.Util;
import io.ballerina.stdlib.java.jms.observability.JmsConsumerScope;
import io.ballerina.stdlib.java.jms.observability.JmsDestination;
import io.ballerina.stdlib.java.jms.observability.JmsEventObserver;
import io.ballerina.stdlib.java.jms.observability.JmsObservabilityConstants;
import io.ballerina.stdlib.java.jms.observability.JmsSessionObserver;
import io.ballerina.stdlib.java.jms.observability.JmsTracingUtil;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import javax.jms.Destination;
import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.MessageConsumer;
import javax.jms.Session;
import javax.jms.Topic;

import static io.ballerina.stdlib.java.jms.CommonUtils.createError;
import static io.ballerina.stdlib.java.jms.CommonUtils.getBallerinaMessage;
import static io.ballerina.stdlib.java.jms.CommonUtils.getDestination;
import static io.ballerina.stdlib.java.jms.CommonUtils.getOptionalStringProperty;
import static io.ballerina.stdlib.java.jms.Constants.DESTINATION;
import static io.ballerina.stdlib.java.jms.Constants.JMS_ERROR;
import static io.ballerina.stdlib.java.jms.Constants.NATIVE_CONSUMER;
import static io.ballerina.stdlib.java.jms.Constants.NATIVE_MESSAGE;
import static io.ballerina.stdlib.java.jms.Constants.NATIVE_SESSION;

/**
 * Represents {@link javax.jms.MessageConsumer} related utility functions.
 */
public class Actions {
    private static final BString CONSUMER_TYPE = StringUtils.fromString("type");
    private static final BString MESSAGE_SELECTOR = StringUtils.fromString("messageSelector");
    private static final BString NO_LOCAL = StringUtils.fromString("noLocal");
    private static final BString SUBSCRIBER_NAME = StringUtils.fromString("subscriberName");
    private static final String DURABLE = "DURABLE";
    private static final String SHARED = "SHARED";
    private static final String SHARED_DURABLE = "SHARED_DURABLE";
    private static final String DEFAULT = "DEFAULT";

    /**
     * Creates a {@link javax.jms.MessageConsumer} object with given {@link javax.jms.Session}.
     *
     * @param consumer        Ballerina consumer object
     * @param session         Ballerina session object
     * @param consumerOptions JMS MessageConsumer configurations
     * @return A Ballerina `jms:Error` if the JMS provider fails to create the MessageConsumer due to some
     * internal error
     */
    public static Object init(BObject consumer, BObject session, BMap<BString, Object> consumerOptions) {
        Session nativeSession = (Session) session.getNativeData(NATIVE_SESSION);
        try {
            MessageConsumer jmsConsumer = createConsumer(nativeSession, consumerOptions);
            consumer.addNativeData(NATIVE_CONSUMER, jmsConsumer);
            consumer.addNativeData(NATIVE_SESSION, nativeSession);
            JmsSessionObserver.of(session).shareWith(consumer);
            consumerScope(consumerOptions).attachTo(consumer);
        } catch (BallerinaJmsException exception) {
            return createError(JMS_ERROR, exception.getMessage(), exception);
        } catch (JMSException exception) {
            return createError(JMS_ERROR,
                    String.format("Error occurred while initializing the JMS MessageConsumer: %s",
                            exception.getMessage()), exception);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static JmsConsumerScope consumerScope(BMap<BString, Object> consumerOptions) {
        BMap<BString, Object> destination = (BMap<BString, Object>) consumerOptions.getMapValue(DESTINATION);
        String consumerType = consumerOptions.getStringValue(CONSUMER_TYPE).getValue();
        // The subscription of a durable or shared consumer is what a consumer group is to a log
        String consumerGroup = DEFAULT.equals(consumerType) ? JmsObservabilityConstants.NONE
                : getOptionalStringProperty(consumerOptions, SUBSCRIBER_NAME).orElse(JmsObservabilityConstants.NONE);
        return new JmsConsumerScope(JmsDestination.of(destination), consumerGroup, JmsObservabilityConstants.NONE);
    }

    private static MessageConsumer createConsumer(Session session, BMap<BString, Object> consumerOptions)
            throws BallerinaJmsException, JMSException {
        BMap<BString, Object> destination = (BMap<BString, Object>) consumerOptions.getMapValue(DESTINATION);
        Destination jmsDestination = getDestination(session, destination);
        String consumerType = consumerOptions.getStringValue(CONSUMER_TYPE).getValue();
        String messageSelector = consumerOptions.getStringValue(MESSAGE_SELECTOR).getValue();
        boolean noLocal = consumerOptions.getBooleanValue(NO_LOCAL);
        Optional<String> subscriberNameOpt = getOptionalStringProperty(consumerOptions, SUBSCRIBER_NAME);
        if (!DEFAULT.equals(consumerType)) {
            if (subscriberNameOpt.isEmpty()) {
                throw new BallerinaJmsException(
                        String.format("Subscriber name cannot be empty for consumer type: %s", consumerType)
                );
            }
        }

        if (DEFAULT.equals(consumerType)) {
            return session.createConsumer(jmsDestination, messageSelector, noLocal);
        } else if (DURABLE.equals(consumerType)) {
            return session.createDurableSubscriber(
                    (Topic) jmsDestination, subscriberNameOpt.get(), messageSelector, noLocal);
        } else if (SHARED.equals(consumerType)) {
            return session.createSharedConsumer((Topic) jmsDestination, subscriberNameOpt.get(), messageSelector);
        } else {
            return session.createSharedDurableConsumer(
                    (Topic) jmsDestination, subscriberNameOpt.get(), messageSelector);
        }
    }

    /**
     * Receives the next message that arrives within the specified timeout interval.
     *
     * @param env Ballerina runtime environment
     * @param consumer Ballerina consumer object
     * @param timeout  The timeout value (in milliseconds)
     * @return A Ballerina `jms:Error` if the JMS MessageConsumer fails to receive the message due to some error
     * or else the next message produced for this message consumer, or null
     */
    public static Object receive(Environment env, BObject consumer, long timeout) {
        MessageConsumer nativeConsumer = (MessageConsumer) consumer.getNativeData(NATIVE_CONSUMER);
        return receive(env, consumer, () -> nativeConsumer.receive(timeout));
    }

    /**
     * Receives the next message if one is immediately available.
     *
     * @param env Ballerina runtime environment
     * @param consumer Ballerina consumer object
     * @return A Ballerina `jms:Error` if the JMS MessageConsumer fails to receive the message due to some error
     * or else the next message produced for this message consumer, or null
     */
    public static Object receiveNoWait(Environment env, BObject consumer) {
        MessageConsumer nativeConsumer = (MessageConsumer) consumer.getNativeData(NATIVE_CONSUMER);
        return receive(env, consumer, nativeConsumer::receiveNoWait);
    }

    private static Object receive(Environment env, BObject consumer, Receiver receiver) {
        JmsSessionObserver observer = JmsSessionObserver.of(consumer);
        JmsConsumerScope scope = JmsConsumerScope.of(consumer);
        ObserverContext observerContext = JmsTracingUtil.startCall(env, observer.connection(), scope.destination(),
                scope.consumerGroup());
        CompletableFuture<Object> balFuture = new CompletableFuture<>();
        Thread.startVirtualThread(() -> {
            try {
                Message message = receiver.receive();
                if (Objects.isNull(message)) {
                    balFuture.complete(null);
                } else {
                    BMap<BString, Object> ballerinaMsg = bind(observer, observerContext, scope, message);
                    balFuture.complete(ballerinaMsg);
                }
            } catch (JMSException exception) {
                observer.connection().failed(exception);
                BError bError = createError(JMS_ERROR,
                        String.format("Error occurred while receiving messages: %s", exception.getMessage()),
                        exception);
                balFuture.complete(bError);
            } catch (BallerinaJmsException exception) {
                balFuture.complete(createError(JMS_ERROR, exception.getMessage(), exception));
            } catch (Exception exception) {
                BError bError = createError(JMS_ERROR,
                        String.format("Unknown error occurred while processing the received messages: %s",
                                exception.getMessage()), exception);
                balFuture.complete(bError);
            }
        });
        return Util.getResult(balFuture);
    }

    // Converts a received message to a Ballerina message and records its delivery, whether or not it converts
    private static BMap<BString, Object> bind(JmsSessionObserver observer, ObserverContext observerContext,
                                              JmsConsumerScope scope, Message message)
            throws JMSException, BallerinaJmsException {
        long size = JmsEventObserver.needsPayloadSize() ? JmsEventObserver.sizeOf(message) : 0;
        long startNanos = System.nanoTime();
        BMap<BString, Object> ballerinaMsg;
        try {
            ballerinaMsg = getBallerinaMessage(message);
        } catch (JMSException | BallerinaJmsException | RuntimeException exception) {
            observer.bound(scope, startNanos, exception);
            observer.delivered(scope, size, false,
                    JmsTracingUtil.traceReceive(observerContext, message, scope.destination(), size));
            throw exception;
        }
        observer.bound(scope, startNanos, null);
        observer.delivered(scope, size, true,
                JmsTracingUtil.traceReceive(observerContext, message, scope.destination(), size));
        observer.shareWith(ballerinaMsg);
        return ballerinaMsg;
    }

    /**
     * Closes the message consumer.
     *
     * @param env Ballerina runtime environment
     * @param consumer Ballerina consumer object
     * @return A Ballerina `jms:Error` if the JMS provider fails to close the consumer due to some internal error
     */
    public static Object close(Environment env, BObject consumer) {
        MessageConsumer nativeConsumer = (MessageConsumer) consumer.getNativeData(NATIVE_CONSUMER);
        JmsEventObserver observer = JmsSessionObserver.of(consumer).connection();
        observer.tagRuntimeCall(env, JmsConsumerScope.of(consumer).destination().template());
        try {
            // Messages the consumer received stay with its session until the session settles or closes
            nativeConsumer.close();
        } catch (JMSException exception) {
            observer.failed(exception);
            return createError(JMS_ERROR,
                    String.format("Error occurred while closing the message consumer: %s", exception.getMessage()),
                    exception);
        }
        return null;
    }

    /**
     * Acknowledges all consumed messages of the session of this consumed message.
     *
     * @param env Ballerina runtime environment
     * @param self The Ballerina consumer or Caller the acknowledge is called on
     * @param message Ballerina JMS message
     * @return A Ballerina `jms:Error` if the JMS provider fails to acknowledge the messages due to some internal error.
     */
    public static Object acknowledge(Environment env, BObject self, BMap<BString, Object> message) {
        JmsSessionObserver observer = JmsSessionObserver.of(message);
        if (observer == null) {
            observer = JmsSessionObserver.of(self);
        }
        ObserverContext observerContext = JmsTracingUtil.startSessionCall(env, observer);
        try {
            Object nativeMessage = message.getNativeData(NATIVE_MESSAGE);
            if (Objects.nonNull(nativeMessage)) {
                ((Message) nativeMessage).acknowledge();
                if (observer.isClientAcknowledged()) {
                    JmsTracingUtil.traceSettlement(observerContext, JmsTracingUtil.acknowledgeOutcome(null),
                            observer.acknowledged(null), false);
                }
            }
        } catch (JMSException exception) {
            if (observer.isClientAcknowledged()) {
                JmsTracingUtil.traceSettlement(observerContext, JmsTracingUtil.acknowledgeOutcome(exception),
                        observer.acknowledged(exception), false);
            }
            return createError(JMS_ERROR,
                    String.format("Error occurred while sending acknowledgement for the message: %s",
                            exception.getMessage()), exception);
        }
        return null;
    }

    @FunctionalInterface
    private interface Receiver {
        Message receive() throws JMSException;
    }
}
