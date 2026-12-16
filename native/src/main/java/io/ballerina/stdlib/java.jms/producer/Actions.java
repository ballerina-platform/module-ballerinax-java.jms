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

package io.ballerina.stdlib.java.jms.producer;

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.stdlib.java.jms.BallerinaJmsException;
import io.ballerina.stdlib.java.jms.Util;
import io.ballerina.stdlib.java.jms.observability.JmsDestination;
import io.ballerina.stdlib.java.jms.observability.JmsEventObserver;
import io.ballerina.stdlib.java.jms.observability.JmsObservabilityConstants;
import io.ballerina.stdlib.java.jms.observability.JmsSessionObserver;
import io.ballerina.stdlib.java.jms.observability.JmsTracingUtil;

import java.util.concurrent.CompletableFuture;

import javax.jms.Destination;
import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.MessageProducer;
import javax.jms.Session;

import static io.ballerina.stdlib.java.jms.CommonUtils.createError;
import static io.ballerina.stdlib.java.jms.CommonUtils.getDestination;
import static io.ballerina.stdlib.java.jms.CommonUtils.getDestinationOrNull;
import static io.ballerina.stdlib.java.jms.Constants.JMS_ERROR;
import static io.ballerina.stdlib.java.jms.Constants.NATIVE_PRODUCER;
import static io.ballerina.stdlib.java.jms.Constants.NATIVE_SESSION;

/**
 * Representation of {@link javax.jms.MessageProducer} with utility methods to invoke as inter-op functions.
 */
public class Actions {
    private static final String NATIVE_DESTINATION = "JmsProducerDestination";

    /**
     * Creates a {@link javax.jms.MessageProducer} object with given {@link javax.jms.Session}.
     *
     * @param producer    Ballerina producer object
     * @param session     Ballerina session object
     * @param destination Relevant JMS destination
     * @return A Ballerina `jms:Error` if the JMS provider fails to create the MessageProducer due to some
     * internal error
     */
    public static Object init(BObject producer, BObject session, Object destination) {
        Session nativeSession = (Session) session.getNativeData(NATIVE_SESSION);
        try {
            Destination jmsDestination = getDestinationOrNull(nativeSession, destination);
            MessageProducer jmsProducer = nativeSession.createProducer(jmsDestination);
            producer.addNativeData(NATIVE_PRODUCER, jmsProducer);
            JmsSessionObserver.of(session).shareWith(producer);
            producer.addNativeData(NATIVE_DESTINATION,
                    jmsDestination == null ? JmsDestination.UNKNOWN : JmsDestination.of(jmsDestination));
        } catch (BallerinaJmsException exception) {
            return createError(JMS_ERROR, exception.getMessage(), exception);
        } catch (JMSException exception) {
            return createError(JMS_ERROR,
                    String.format("Error occurred while initializing the JMS MessageProducer: %s",
                            exception.getMessage()), exception);
        }
        return null;
    }

    /**
     * Sends a message using the {@code MessageProducer}'s default delivery mode, priority, and time to live.
     *
     * @param env Ballerina runtime environment
     * @param producer Ballerina producer object
     * @param message  The JMS message
     * @param balMessage The Ballerina message the JMS message was built from
     * @return A Ballerina `jms:Error` if the JMS MessageProducer fails to send the message due to some error
     */
    public static Object send(Environment env, BObject producer, Message message, BMap<BString, Object> balMessage) {
        MessageProducer nativeProducer = (MessageProducer) producer.getNativeData(NATIVE_PRODUCER);
        JmsSessionObserver observer = JmsSessionObserver.of(producer);
        JmsDestination destination = producerDestination(producer);
        ObserverContext observerContext = JmsTracingUtil.startCall(env, observer.connection(), destination,
                JmsObservabilityConstants.NONE);
        JmsTracingUtil.injectTraceContext(observerContext, message);
        CompletableFuture<Object> balFuture = new CompletableFuture<>();
        Thread.startVirtualThread(() -> {
            try {
                nativeProducer.send(message);
                sent(observer, observerContext, message, destination, balMessage, null);
                balFuture.complete(null);
            } catch (UnsupportedOperationException | JMSException exception) {
                sent(observer, observerContext, message, destination, balMessage, exception);
                BError bError = createError(JMS_ERROR,
                        String.format("Error occurred while sending a message to the JMS provider: %s",
                                exception.getMessage()), exception);
                balFuture.complete(bError);
            }
        });
        return Util.getResult(balFuture);
    }

    /**
     * Sends a message to a destination for an unidentified message producer using the {@code MessageProducer}'s
     * default delivery mode, priority, and time to live.
     *
     * @param env Ballerina runtime environment
     * @param producer    Ballerina producer object
     * @param session     Ballerina session object
     * @param destination Relevant JMS destination
     * @param message     The JMS message
     * @param balMessage  The Ballerina message the JMS message was built from
     * @return A Ballerina `jms:Error` if the JMS MessageProducer fails to send the message due to some error
     */
    public static Object sendTo(Environment env, BObject producer, BObject session, BMap<BString, Object> destination,
                                Message message, BMap<BString, Object> balMessage) {
        MessageProducer nativeProducer = (MessageProducer) producer.getNativeData(NATIVE_PRODUCER);
        Session nativeSession = (Session) session.getNativeData(NATIVE_SESSION);
        JmsSessionObserver observer = JmsSessionObserver.of(producer);
        JmsDestination observedDestination = JmsDestination.of(destination);
        ObserverContext observerContext = JmsTracingUtil.startCall(env, observer.connection(), observedDestination,
                JmsObservabilityConstants.NONE);
        JmsTracingUtil.injectTraceContext(observerContext, message);
        CompletableFuture<Object> balFuture = new CompletableFuture<>();
        Thread.startVirtualThread(() -> {
            try {
                Destination jmsDestination = getDestination(nativeSession, destination);
                nativeProducer.send(jmsDestination, message);
                sent(observer, observerContext, message, observedDestination, balMessage, null);
                balFuture.complete(null);
            } catch (BallerinaJmsException exception) {
                sent(observer, observerContext, message, observedDestination, balMessage, exception);
                BError bError = createError(JMS_ERROR, exception.getMessage(), exception);
                balFuture.complete(bError);
            } catch (UnsupportedOperationException | JMSException exception) {
                sent(observer, observerContext, message, observedDestination, balMessage, exception);
                BError bError = createError(JMS_ERROR,
                        String.format("Error occurred while sending a message to the JMS provider: %s",
                                exception.getMessage()), exception);
                balFuture.complete(bError);
            }
        });
            return Util.getResult(balFuture);
    }

    /**
     * Closes the message producer.
     *
     * @param env Ballerina runtime environment
     * @param producer Ballerina producer object
     * @return A Ballerina `jms:Error` if the JMS provider fails to close the producer due to some internal error.
     */
    public static Object close(Environment env, BObject producer) {
        MessageProducer nativeProducer = (MessageProducer) producer.getNativeData(NATIVE_PRODUCER);
        JmsEventObserver observer = JmsSessionObserver.of(producer).connection();
        observer.tagRuntimeCall(env, producerDestination(producer).template());
        try {
            nativeProducer.close();
        } catch (JMSException exception) {
            observer.failed(exception);
            return createError(JMS_ERROR,
                    String.format("Error occurred while closing the message produce: %s", exception.getMessage()),
                    exception);
        }
        return null;
    }

    private static void sent(JmsSessionObserver observer, ObserverContext observerContext, Message message,
                             JmsDestination destination, BMap<BString, Object> balMessage, Throwable error) {
        long size = JmsEventObserver.needsPayloadSize() ? JmsEventObserver.sizeOf(balMessage) : 0;
        observer.published(destination, size, error,
                error == null ? JmsTracingUtil.tracePublish(observerContext, message, destination, size) : null);
    }

    private static JmsDestination producerDestination(BObject producer) {
        Object destination = producer.getNativeData(NATIVE_DESTINATION);
        return destination instanceof JmsDestination jmsDestination ? jmsDestination : JmsDestination.UNKNOWN;
    }
}
