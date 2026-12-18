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

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

import javax.jms.BytesMessage;
import javax.jms.Destination;
import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.Queue;
import javax.jms.TemporaryQueue;
import javax.jms.TemporaryTopic;
import javax.jms.TextMessage;
import javax.jms.Topic;

/**
 * Minimal JMS messages and destinations for the observability tests, backed by maps.
 */
final class FakeJms {

    private FakeJms() {
    }

    /**
     * A text message with the given text, headers and properties. Header keys are the JMS getter names without
     * {@code get}, such as {@code JMSMessageID}.
     */
    static TextMessage textMessage(String text, Map<String, Object> headers, Map<String, Object> properties) {
        return (TextMessage) message(TextMessage.class, text, 0, headers, properties);
    }

    static BytesMessage bytesMessage(long bodyLength) {
        return (BytesMessage) message(BytesMessage.class, null, bodyLength, Map.of(), Map.of());
    }

    static Message plainMessage(Map<String, Object> properties) {
        return message(Message.class, null, 0, Map.of(), properties);
    }

    private static Message message(Class<? extends Message> type, String text, long bodyLength,
                                   Map<String, Object> headers, Map<String, Object> properties) {
        Map<String, Object> props = new HashMap<>(properties);
        return (Message) Proxy.newProxyInstance(FakeJms.class.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "getText":
                            return text;
                        case "getBodyLength":
                            return bodyLength;
                        case "getObjectProperty":
                        case "getStringProperty":
                            return props.get((String) args[0]);
                        case "propertyExists":
                            return props.containsKey((String) args[0]);
                        case "setStringProperty":
                        case "setObjectProperty":
                            props.put((String) args[0], args[1]);
                            return null;
                        case "getJMSTimestamp":
                            return headers.getOrDefault("JMSTimestamp", 0L);
                        case "getJMSRedelivered":
                            return headers.getOrDefault("JMSRedelivered", false);
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        case "toString":
                            return "FakeMessage";
                        default:
                            if (name.startsWith("get")) {
                                return headers.get(name.substring(3));
                            }
                            return null;
                    }
                });
    }

    static Queue queue(String name) {
        return destination(Queue.class, name);
    }

    static Topic topic(String name) {
        return destination(Topic.class, name);
    }

    static TemporaryQueue temporaryQueue(String name) {
        return destination(TemporaryQueue.class, name);
    }

    static TemporaryTopic temporaryTopic(String name) {
        return destination(TemporaryTopic.class, name);
    }

    static Destination otherDestination() {
        return destination(Destination.class, null);
    }

    @SuppressWarnings("unchecked")
    private static <T extends Destination> T destination(Class<T> type, String name) {
        return (T) Proxy.newProxyInstance(FakeJms.class.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getQueueName", "getTopicName" -> name;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "FakeDestination";
                    default -> null;
                });
    }

    /**
     * A text message whose getters all fail, as a provider's message can once its session is closed.
     */
    static TextMessage unreadableMessage() {
        return (TextMessage) Proxy.newProxyInstance(FakeJms.class.getClassLoader(), new Class<?>[]{TextMessage.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "UnreadableMessage";
                    default -> throw new JMSException("The session is closed");
                });
    }

    /**
     * A queue whose name cannot be read.
     */
    static Queue unreadableQueue() {
        return (Queue) Proxy.newProxyInstance(FakeJms.class.getClassLoader(), new Class<?>[]{Queue.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "UnreadableQueue";
                    default -> throw new JMSException("The connection is closed");
                });
    }

    static Map<String, Object> headers(Object... keyValues) {
        Map<String, Object> headers = new HashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            headers.put((String) keyValues[i], keyValues[i + 1]);
        }
        return headers;
    }
}
