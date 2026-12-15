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

import io.ballerina.runtime.observability.ObserverContext;

import static io.ballerina.stdlib.java.jms.observability.JmsObservabilityConstants.NONE;

/**
 * Observer context of an {@code event_*} metric, with the identity and server tags set.
 *
 * @since 1.3.0
 */
class JmsEventObserverContext extends ObserverContext {

    JmsEventObserverContext(String type, String serverAddress, String serverPort) {
        addTag(JmsObservabilityConstants.TAG_MODULE, JmsObservabilityConstants.MODULE_JMS);
        addTag(JmsObservabilityConstants.TAG_PROTOCOL, JmsObservabilityConstants.PROTOCOL_JMS);
        addTag(JmsObservabilityConstants.TAG_TYPE, type);
        addTag(JmsObservabilityConstants.TAG_SERVER_ADDRESS, serverAddress != null ? serverAddress : NONE);
        addTag(JmsObservabilityConstants.TAG_SERVER_PORT, serverPort != null ? serverPort : NONE);
    }

    JmsEventObserverContext(String type, String serverAddress, String serverPort, JmsDestination destination) {
        this(type, serverAddress, serverPort);
        addTag(JmsObservabilityConstants.TAG_DESTINATION_TEMPLATE, destination.template());
        addTag(JmsObservabilityConstants.TAG_DESTINATION_KIND, destination.kind());
    }
}
