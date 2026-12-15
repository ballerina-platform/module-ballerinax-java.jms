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

import io.ballerina.runtime.api.values.BObject;

import static io.ballerina.stdlib.java.jms.observability.JmsObservabilityConstants.NONE;

/**
 * What the metrics of one message consumer are tagged with: its destination, its subscription and the handler
 * that gets its messages.
 *
 * @param destination   the destination the consumer reads from
 * @param consumerGroup the subscription name of a durable or shared consumer, or {@code none}
 * @param handlerName   {@code onMessage} for a listener, {@code none} for a client that receives
 * @since 1.3.0
 */
public record JmsConsumerScope(JmsDestination destination, String consumerGroup, String handlerName) {

    private static final String NATIVE_DATA_KEY = "JmsConsumerScope";

    public JmsConsumerScope {
        destination = destination == null ? JmsDestination.UNKNOWN : destination;
        consumerGroup = consumerGroup == null || consumerGroup.isEmpty() ? NONE : consumerGroup;
        handlerName = handlerName == null || handlerName.isEmpty() ? NONE : handlerName;
    }

    /**
     * Keeps the scope of a consumer on its Ballerina object.
     */
    public void attachTo(BObject consumer) {
        if (consumer != null) {
            consumer.addNativeData(NATIVE_DATA_KEY, this);
        }
    }

    /**
     * Returns the scope kept on a consumer, or one with no destination.
     */
    public static JmsConsumerScope of(BObject consumer) {
        Object scope = consumer == null ? null : consumer.getNativeData(NATIVE_DATA_KEY);
        return scope instanceof JmsConsumerScope consumerScope ? consumerScope
                : new JmsConsumerScope(JmsDestination.UNKNOWN, NONE, NONE);
    }

    /**
     * Returns the same scope with messages given to a listener handler.
     */
    public JmsConsumerScope forHandler(String handler) {
        return new JmsConsumerScope(destination, consumerGroup, handler);
    }
}
