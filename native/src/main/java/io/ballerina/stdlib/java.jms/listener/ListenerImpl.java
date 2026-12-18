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

package io.ballerina.stdlib.java.jms.listener;

import io.ballerina.runtime.api.Runtime;
import io.ballerina.runtime.api.concurrent.StrandMetadata;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.types.MethodType;
import io.ballerina.runtime.api.types.ObjectType;
import io.ballerina.runtime.api.types.Parameter;
import io.ballerina.runtime.api.types.Type;
import io.ballerina.runtime.api.types.TypeTags;
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.stdlib.java.jms.BallerinaJmsException;
import io.ballerina.stdlib.java.jms.Constants;
import io.ballerina.stdlib.java.jms.ModuleUtils;
import io.ballerina.stdlib.java.jms.Util;
import io.ballerina.stdlib.java.jms.observability.JmsConsumerScope;
import io.ballerina.stdlib.java.jms.observability.JmsEventObserver;
import io.ballerina.stdlib.java.jms.observability.JmsSessionObserver;
import io.ballerina.stdlib.java.jms.observability.JmsTracingUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.MessageListener;
import javax.jms.Session;

import static io.ballerina.stdlib.java.jms.CommonUtils.getBallerinaMessage;
import static io.ballerina.stdlib.java.jms.Constants.NATIVE_SESSION;
import static io.ballerina.stdlib.java.jms.Constants.SERVICE_RESOURCE_ON_MESSAGE;
import static io.ballerina.stdlib.java.jms.ModuleUtils.getProperties;

/**
 * A {@link javax.jms.MessageListener} implementation.
 */
public class ListenerImpl implements MessageListener {
    private static final Logger LOGGER = LoggerFactory.getLogger(ListenerImpl.class);

    private final BObject consumerService;
    private final Runtime ballerinaRuntime;
    private final Session session;
    private final JmsSessionObserver observer;
    private final JmsConsumerScope scope;

    public ListenerImpl(BObject consumerService, Runtime ballerinaRuntime, Session session) {
        this(consumerService, ballerinaRuntime, session, JmsSessionObserver.of((BObject) null),
                new JmsConsumerScope(null, null, SERVICE_RESOURCE_ON_MESSAGE));
    }

    public ListenerImpl(BObject consumerService, Runtime ballerinaRuntime, Session session,
                        JmsSessionObserver observer, JmsConsumerScope scope) {
        this.consumerService = consumerService;
        this.ballerinaRuntime = ballerinaRuntime;
        this.session = session;
        this.observer = observer;
        this.scope = scope;
    }

    @Override
    public void onMessage(Message message) {
        // Each delivery runs on a new virtual thread, so the runtime takes the observer context of every handler
        // run from its strand properties, not only the first one's
        Thread.startVirtualThread(() -> {
            try {
                ObjectType serviceType = (ObjectType) TypeUtils.getReferredType(TypeUtils.getType(consumerService));
                boolean isConcurrentSafe = serviceType.isIsolated() &&
                        serviceType.isIsolated(SERVICE_RESOURCE_ON_MESSAGE);
                HandlerCall call = bind(serviceType, message);
                Map<String, Object> properties = getProperties(SERVICE_RESOURCE_ON_MESSAGE);
                if (call.observerContext() != null) {
                    properties.put(ObservabilityConstants.KEY_OBSERVER_CONTEXT, call.observerContext());
                }
                StrandMetadata metadata = new StrandMetadata(isConcurrentSafe, properties);
                Object result = ballerinaRuntime.callMethod(consumerService, SERVICE_RESOURCE_ON_MESSAGE,
                        metadata, call.params());
                Util.notifySuccess(result);
            } catch (JMSException | BallerinaJmsException e) {
                LOGGER.error("Unexpected error occurred while async message processing", e);
            } catch (BError bError) {
                Util.notifyFailure(bError);
            }
        });
    }

    // Builds the handler arguments and records the delivery, whether or not the message binds
    private HandlerCall bind(ObjectType serviceType, Message message) throws JMSException, BallerinaJmsException {
        long size = JmsEventObserver.needsPayloadSize() ? JmsEventObserver.sizeOf(message) : 0;
        long startNanos = System.nanoTime();
        Object[] params;
        try {
            params = methodParameters(serviceType, message);
        } catch (JMSException | BallerinaJmsException | RuntimeException e) {
            observer.bound(scope, startNanos, e);
            observer.delivered(scope, size, false, null);
            throw e;
        }
        observer.bound(scope, startNanos, null);
        ObserverContext handlerContext = JmsTracingUtil.createHandlerContext(observer.connection(), scope, message,
                size);
        observer.delivered(scope, size, true,
                JmsTracingUtil.handlerLink(handlerContext, message, scope.destination()));
        return new HandlerCall(params, handlerContext);
    }

    /**
     * The arguments of a handler run, and the observer context the runtime starts its span from.
     *
     * @param params          the handler arguments
     * @param observerContext the observer context of the handler run, or {@code null}
     */
    private record HandlerCall(Object[] params, ObserverContext observerContext) {
    }

    private Object[] methodParameters(ObjectType serviceType, Message message)
            throws JMSException, BallerinaJmsException {
        Optional<MethodType> onMessageFuncOpt = Stream.of(serviceType.getMethods())
                .filter(methodType -> SERVICE_RESOURCE_ON_MESSAGE.equals(methodType.getName()))
                .findFirst();
        if (onMessageFuncOpt.isPresent()) {
            MethodType onMessageFunction = onMessageFuncOpt.get();
            Parameter[] parameters = onMessageFunction.getParameters();
            Object[] args = new Object[parameters.length];
            int idx = 0;
            for (Parameter param: parameters) {
                Type referredType = TypeUtils.getReferredType(param.type);
                switch (referredType.getTag()) {
                    case TypeTags.OBJECT_TYPE_TAG:
                        args[idx++] = getCaller();
                        break;
                    case TypeTags.RECORD_TYPE_TAG:
                        BMap<?, ?> ballerinaMessage = getBallerinaMessage(message);
                        observer.shareWith(ballerinaMessage);
                        args[idx++] = ballerinaMessage;
                        break;
                    default:
                        throw new BallerinaJmsException(
                                String.format("Unknown service method parameter type: %s", referredType));
                }
            }
            return args;
        }
        throw new BallerinaJmsException("Required method `onMessage` not found in the service");
    }

    private BObject getCaller() {
        BObject caller = ValueCreator.createObjectValue(ModuleUtils.getModule(), Constants.CALLER);
        caller.addNativeData(NATIVE_SESSION, session);
        observer.shareWith(caller);
        return caller;
    }
}
