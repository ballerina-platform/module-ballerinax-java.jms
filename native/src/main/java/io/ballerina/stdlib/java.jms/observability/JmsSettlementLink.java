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
import io.ballerina.runtime.observability.tracer.BSpan;

import java.util.Map;

/**
 * The spans a settlement links to for one message: the span that handed the message out (a receive or a handler
 * run) or that sent it inside a transaction, and the span that published it.
 *
 * @since 1.3.0
 */
public final class JmsSettlementLink {

    // A trace context, or the observer context of a handler run, whose span exists only once the runtime starts it
    private final Object operation;
    private final Map<String, String> publishContext;
    private final Map<String, String> attributes;

    JmsSettlementLink(Object operation, Map<String, String> publishContext, Map<String, String> attributes) {
        this.operation = operation;
        this.publishContext = publishContext == null ? Map.of() : Map.copyOf(publishContext);
        this.attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }

    @SuppressWarnings("unchecked")
    Map<String, String> operationContext() {
        if (operation instanceof ObserverContext observerContext) {
            BSpan span = observerContext.getSpan();
            return span == null ? Map.of() : span.extractContextAsHttpHeaders();
        }
        return operation instanceof Map<?, ?> context ? (Map<String, String>) context : Map.of();
    }

    Map<String, String> publishContext() {
        return publishContext;
    }

    Map<String, String> attributes() {
        return attributes;
    }
}
