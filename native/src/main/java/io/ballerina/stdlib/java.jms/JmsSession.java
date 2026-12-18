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

package io.ballerina.stdlib.java.jms;

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.stdlib.java.jms.observability.JmsEventObserver;
import io.ballerina.stdlib.java.jms.observability.JmsObservabilityConstants;
import io.ballerina.stdlib.java.jms.observability.JmsSessionObserver;
import io.ballerina.stdlib.java.jms.observability.JmsTracingUtil;

import javax.jms.Connection;
import javax.jms.JMSException;
import javax.jms.Session;

import static io.ballerina.stdlib.java.jms.CommonUtils.createError;
import static io.ballerina.stdlib.java.jms.Constants.JMS_ERROR;
import static io.ballerina.stdlib.java.jms.Constants.NATIVE_CONNECTION;
import static io.ballerina.stdlib.java.jms.Constants.NATIVE_SESSION;

/**
 * Representation of {@link javax.jms.Session} with utility methods to invoke as inter-op functions.
 */
public class JmsSession {
    private static final String TEXT = "TEXT";
    private static final String MAP = "MAP";

    /**
     * Creates a {@link javax.jms.Session} object with given {@link javax.jms.Connection}.
     *
     * @param session Ballerina session object
     * @param connection Ballerina connection object
     * @param ackMode Acknowledgment mode
     * @return A Ballerina `jms:Error` if the JMS provider fails to create the connection due to some internal error
     */
    public static Object init(Environment env, BObject session, BObject connection, BString ackMode) {
        int sessionAckMode = getSessionAckMode(ackMode.getValue());
        JmsEventObserver observer = JmsEventObserver.of(connection);
        observer.tagRuntimeCall(env, JmsObservabilityConstants.NONE);
        try {
            Connection nativeConnection = (Connection) connection.getNativeData(NATIVE_CONNECTION);
            boolean transacted = Session.SESSION_TRANSACTED == sessionAckMode;
            Session jmsSession = nativeConnection.createSession(transacted, sessionAckMode);
            session.addNativeData(NATIVE_SESSION, jmsSession);
            JmsSessionObserver.attach(session, connection, sessionAckMode);
        } catch (JMSException e) {
            observer.failed(e);
            return createError(JMS_ERROR, String.format("Error while creating session: %s", e.getMessage()), e);
        }
        return null;
    }

    private static int getSessionAckMode(String ackMode) {
        if (Constants.SESSION_TRANSACTED_MODE.equals(ackMode)) {
            return Session.SESSION_TRANSACTED;
        } else if (Constants.AUTO_ACKNOWLEDGE_MODE.equals(ackMode)) {
            return Session.AUTO_ACKNOWLEDGE;
        } else if (Constants.CLIENT_ACKNOWLEDGE_MODE.equals(ackMode)) {
            return Session.CLIENT_ACKNOWLEDGE;
        } else {
            return Session.DUPS_OK_ACKNOWLEDGE;
        }
    }

    /**
     * Unsubscribes a durable subscription that has been created by a client.
     *
     * @param session Ballerina session object
     * @param subscriptionId Subscriber ID
     * @return A Ballerina `jms:Error` if the session fails to unsubscribe to the durable subscription due to some
     * internal error.
     */
    public static Object unsubscribe(Environment env, BObject session, BString subscriptionId) {
        Session nativeSession = (Session) session.getNativeData(NATIVE_SESSION);
        JmsEventObserver observer = JmsSessionObserver.of(session).connection();
        observer.tagRuntimeCall(env, JmsObservabilityConstants.NONE);
        try {
            nativeSession.unsubscribe(subscriptionId.getValue());
        } catch (JMSException exception) {
            observer.failed(exception);
            return createError(JMS_ERROR,
                    String.format("Error while unsubscribing from the subscription session: %s",
                            exception.getMessage()), exception);
        }
        return null;
    }

    /**
     * Creates a JMS message.
     *
     * @param session Ballerina session object
     * @param messageType JMS message type
     * @return {@link javax.jms.Message} or Ballerina `jms:Error` if the JMS provider fails to create this message due
     * to some internal error.
     */
    public static Object createJmsMessage(BObject session, BString messageType) {
        Session nativeSession = (Session) session.getNativeData(NATIVE_SESSION);
        String jmsMessageType = messageType.getValue();
        try {
            // currently ballerina JMS only support `Text`, `Map` and, `Bytes` message types
            if (TEXT.equals(jmsMessageType)) {
                return nativeSession.createTextMessage();
            } else if (MAP.equals(jmsMessageType)) {
                return nativeSession.createMapMessage();
            } else {
                return nativeSession.createBytesMessage();
            }
        } catch (JMSException exception) {
            return createError(JMS_ERROR,
                    String.format("Error while creating JMS message: %s", exception.getMessage()), exception);
        }
    }

    /**
     * Commits all messages done in this transaction and releases any locks currently held.
     *
     * @param session Ballerina session object
     * @return {@link javax.jms.Message} or Ballerina `jms:Error` if the session is not using a local transaction or
     * else the JMS provider fails to commit the transaction due to some internal error.
     */
    public static Object commit(Environment env, BObject session) {
        return commit(env, (Session) session.getNativeData(NATIVE_SESSION), JmsSessionObserver.of(session));
    }

    /**
     * Commits a session's transaction and records what it settled.
     *
     * @param env Ballerina runtime environment
     * @param nativeSession JMS session
     * @param observer observer of the session
     * @return A Ballerina `jms:Error` if the commit fails
     */
    public static Object commit(Environment env, Session nativeSession, JmsSessionObserver observer) {
        ObserverContext observerContext = JmsTracingUtil.startSessionCall(env, observer);
        try {
            nativeSession.commit();
            JmsTracingUtil.traceSettlement(observerContext, JmsTracingUtil.commitOutcome(), observer.committed(null),
                    true);
        } catch (JMSException exception) {
            JmsSessionObserver.Settlement settled = observer.committed(exception);
            if (observer.isTransacted()) {
                // A session with no transaction rejects the commit and has nothing to roll back
                JmsTracingUtil.traceFailedCommit(observerContext, settled);
            }
            return createError(JMS_ERROR,
                    String.format("Error while committing the JMS transaction: %s", exception.getMessage()), exception);
        }
        return null;
    }

    /**
     * Rolls back any messages done in this transaction and releases any locks currently held.
     *
     * @param session Ballerina session object
     * @return {@link javax.jms.Message} or Ballerina `jms:Error` if the session is not using a local transaction or
     * else the JMS provider fails to roll back the transaction due to some internal error.
     */
    public static Object rollback(Environment env, BObject session) {
        return rollback(env, (Session) session.getNativeData(NATIVE_SESSION), JmsSessionObserver.of(session));
    }

    /**
     * Rolls back a session's transaction and records what it settled.
     *
     * @param env Ballerina runtime environment
     * @param nativeSession JMS session
     * @param observer observer of the session
     * @return A Ballerina `jms:Error` if the rollback fails
     */
    public static Object rollback(Environment env, Session nativeSession, JmsSessionObserver observer) {
        ObserverContext observerContext = JmsTracingUtil.startSessionCall(env, observer);
        try {
            nativeSession.rollback();
            JmsTracingUtil.traceSettlement(observerContext, JmsTracingUtil.rollbackOutcome(),
                    observer.rolledBack(null), true);
        } catch (JMSException exception) {
            observer.rolledBack(exception);
            return createError(JMS_ERROR,
                    String.format("Error while rolling back the JMS transaction: %s", exception.getMessage()),
                    exception);
        }
        return null;
    }

    /**
     * Closes the session.
     *
     * @param session Ballerina session object
     * @return {@link javax.jms.Message} or Ballerina `jms:Error` iif the JMS provider fails to close the session due
     * to some internal error.
     */
    public static Object close(Environment env, BObject session) {
        Session nativeSession = (Session) session.getNativeData(NATIVE_SESSION);
        JmsSessionObserver observer = JmsSessionObserver.of(session);
        JmsTracingUtil.startSessionCall(env, observer);
        try {
            nativeSession.close();
        } catch (JMSException exception) {
            observer.connection().failed(exception);
            return createError(JMS_ERROR,
                    String.format("Error while closing the JMS session: %s", exception.getMessage()), exception);
        } finally {
            // A session that failed to close is not used again either, so its unsettled messages are released
            observer.closed();
        }
        return null;
    }
}
