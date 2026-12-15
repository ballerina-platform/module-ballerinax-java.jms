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

import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BString;

import javax.jms.Destination;
import javax.jms.Queue;
import javax.jms.TemporaryQueue;
import javax.jms.TemporaryTopic;
import javax.jms.Topic;

import static io.ballerina.stdlib.java.jms.observability.JmsObservabilityConstants.NONE;

/**
 * A JMS destination as the metrics and spans name it.
 *
 * @param name     the actual queue or topic name, for spans
 * @param template the low-cardinality name, for metrics: the name, or {@code temporary} for a temporary destination
 * @param kind     {@code queue}, {@code topic} or {@code none}
 * @since 1.3.0
 */
public record JmsDestination(String name, String template, String kind) {

    /** No destination, such as a producer created without one. */
    public static final JmsDestination UNKNOWN = new JmsDestination(NONE, NONE, NONE);

    private static final BString DESTINATION_TYPE = StringUtils.fromString("type");
    private static final BString DESTINATION_NAME = StringUtils.fromString("name");

    public JmsDestination {
        name = name == null || name.isEmpty() ? NONE : name;
        template = template == null || template.isEmpty() ? NONE : template;
        kind = kind == null || kind.isEmpty() ? NONE : kind;
    }

    /**
     * Describes a JMS destination. A temporary destination is checked first, as it is also a queue or a topic.
     */
    public static JmsDestination of(Destination destination) {
        try {
            if (destination instanceof TemporaryQueue temporaryQueue) {
                return new JmsDestination(temporaryQueue.getQueueName(),
                        JmsObservabilityConstants.DESTINATION_TEMPORARY,
                        JmsObservabilityConstants.DESTINATION_KIND_QUEUE);
            }
            if (destination instanceof TemporaryTopic temporaryTopic) {
                return new JmsDestination(temporaryTopic.getTopicName(),
                        JmsObservabilityConstants.DESTINATION_TEMPORARY,
                        JmsObservabilityConstants.DESTINATION_KIND_TOPIC);
            }
            if (destination instanceof Queue queue) {
                String name = queue.getQueueName();
                return new JmsDestination(name, name, JmsObservabilityConstants.DESTINATION_KIND_QUEUE);
            }
            if (destination instanceof Topic topic) {
                String name = topic.getTopicName();
                return new JmsDestination(name, name, JmsObservabilityConstants.DESTINATION_KIND_TOPIC);
            }
        } catch (Throwable t) {
            return UNKNOWN;
        }
        return UNKNOWN;
    }

    /**
     * Describes the Ballerina {@code jms:Destination} record, without creating the JMS destination.
     */
    public static JmsDestination of(BMap<BString, Object> destination) {
        if (destination == null) {
            return UNKNOWN;
        }
        try {
            Object type = destination.get(DESTINATION_TYPE);
            Object name = destination.get(DESTINATION_NAME);
            String typeName = type == null ? "" : type.toString();
            String destinationName = name == null ? null : name.toString();
            return switch (typeName) {
                case "QUEUE" -> new JmsDestination(destinationName, destinationName,
                        JmsObservabilityConstants.DESTINATION_KIND_QUEUE);
                case "TOPIC" -> new JmsDestination(destinationName, destinationName,
                        JmsObservabilityConstants.DESTINATION_KIND_TOPIC);
                case "TEMPORARY_QUEUE" -> new JmsDestination(null, JmsObservabilityConstants.DESTINATION_TEMPORARY,
                        JmsObservabilityConstants.DESTINATION_KIND_QUEUE);
                case "TEMPORARY_TOPIC" -> new JmsDestination(null, JmsObservabilityConstants.DESTINATION_TEMPORARY,
                        JmsObservabilityConstants.DESTINATION_KIND_TOPIC);
                default -> UNKNOWN;
            };
        } catch (Throwable t) {
            return UNKNOWN;
        }
    }
}
