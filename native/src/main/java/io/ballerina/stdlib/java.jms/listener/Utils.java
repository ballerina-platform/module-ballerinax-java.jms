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

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.Runtime;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.stdlib.java.jms.JmsSession;
import io.ballerina.stdlib.java.jms.observability.JmsConsumerScope;
import io.ballerina.stdlib.java.jms.observability.JmsObservabilityConstants;
import io.ballerina.stdlib.java.jms.observability.JmsSessionObserver;

import javax.jms.JMSException;
import javax.jms.MessageConsumer;
import javax.jms.Session;

import static io.ballerina.stdlib.java.jms.CommonUtils.createError;
import static io.ballerina.stdlib.java.jms.Constants.JMS_ERROR;
import static io.ballerina.stdlib.java.jms.Constants.NATIVE_CONSUMER;
import static io.ballerina.stdlib.java.jms.Constants.NATIVE_SESSION;

/**
 * Provides utility functionalities related to setting up a {@link javax.jms.MessageListener} for a given
 * message consumer.
 */
public class Utils {

    public static Object setMessageListener(Environment environment, BObject consumer,
                                            BObject serviceObject) {
        MessageConsumer nativeConsumer = (MessageConsumer) consumer.getNativeData(NATIVE_CONSUMER);
        Session nativeSession = (Session) consumer.getNativeData(NATIVE_SESSION);
        Runtime bRuntime = environment.getRuntime();
        JmsConsumerScope scope = JmsConsumerScope.of(consumer)
                .forHandler(JmsObservabilityConstants.HANDLER_ON_MESSAGE);
        try {
            nativeConsumer.setMessageListener(new ListenerImpl(serviceObject, bRuntime, nativeSession,
                    JmsSessionObserver.of(consumer), scope));
        } catch (JMSException e) {
            return createError(JMS_ERROR,
                    String.format("Error occurred while setting the message listener: %s", e.getMessage()), e);
        }
        return null;
    }

    public static Object commit(Environment env, BObject caller) {
        Session nativeSession = (Session) caller.getNativeData(NATIVE_SESSION);
        return JmsSession.commit(env, nativeSession, JmsSessionObserver.of(caller));
    }

    public static Object rollback(Environment env, BObject caller) {
        Session nativeSession = (Session) caller.getNativeData(NATIVE_SESSION);
        return JmsSession.rollback(env, nativeSession, JmsSessionObserver.of(caller));
    }
}
