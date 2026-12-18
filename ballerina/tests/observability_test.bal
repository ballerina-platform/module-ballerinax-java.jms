// Copyright (c) 2026, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
//
// WSO2 LLC. licenses this file to you under the Apache License,
// Version 2.0 (the "License"); you may not use this file except
// in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

import ballerina/lang.runtime;
import ballerina/observe;
import ballerina/observe.mockextension;
import ballerina/test;

// Each test uses its own queues, so the series it asserts are its own
const OBS_AUTO_QUEUE = "obs-auto-queue";
const OBS_CLIENT_ACK_QUEUE = "obs-client-ack-queue";
const OBS_TX_QUEUE = "obs-tx-queue";
const OBS_LISTENER_QUEUE = "obs-listener-queue";
const OBS_BINDING_QUEUE = "obs-binding-queue";
const OBS_TRACED_QUEUE = "obs-traced-queue";
const OBS_HANDLER_ERROR_QUEUE = "obs-handler-error-queue";
const OBS_STOP_QUEUE = "obs-stop-queue";
const OBS_EMPTY_ACK_QUEUE = "obs-empty-ack-queue";

const BROKER_URL = "tcp://localhost:61616";
const ACTIVEMQ_ICF = "org.apache.activemq.jndi.ActiveMQInitialContextFactory";

const string[] IDENTITY_TAGS = ["module", "protocol", "type", "server.address", "server.port"];
const string[] DESTINATION_TAGS = ["destination.template", "destination.kind"];
const string[] EVENT_SCOPED_TAGS = ["event.id", "event.position", "event.size", "event.created", "event.key",
    "event.correlation_id", "event.redelivery_count", "destination.name"];

final Connection obsConnection = check new (initialContextFactory = ACTIVEMQ_ICF, providerUrl = BROKER_URL);

isolated int obsListenerReceived = 0;
isolated int obsBindingHandlerCalls = 0;
isolated int obsTracedReceived = 0;
isolated int obsHandlerErrorCalls = 0;
isolated int obsStopReceived = 0;

// Declared with a name, so the mock tracer keeps its handler spans under a known service name
listener Listener obsTracedListener = new (
    connectionConfig = {initialContextFactory: ACTIVEMQ_ICF, providerUrl: BROKER_URL},
    consumerOptions = {destination: {'type: QUEUE, name: OBS_TRACED_QUEUE}}
);

service Service "obs-traced" on obsTracedListener {
    remote function onMessage(Message message) returns error? {
        if message is TextMessage {
            lock {
                obsTracedReceived += 1;
            }
        }
    }
}

@test:BeforeGroups {
    value: ["observability"]
}
function beforeObservabilityTests() returns error? {
    // Drain what a killed earlier run left on the queues
    Session session = check obsConnection->createSession(AUTO_ACKNOWLEDGE);
    // Drained before the listener tests attach their listeners to them
    foreach string queue in [OBS_AUTO_QUEUE, OBS_CLIENT_ACK_QUEUE, OBS_TX_QUEUE, OBS_LISTENER_QUEUE,
            OBS_BINDING_QUEUE, OBS_HANDLER_ERROR_QUEUE, OBS_STOP_QUEUE, OBS_EMPTY_ACK_QUEUE] {
        MessageConsumer consumer = check session.createConsumer(destination = {'type: QUEUE, name: queue});
        Message? leftover = check consumer->receive(200);
        while leftover is Message {
            leftover = check consumer->receive(200);
        }
        check consumer->close();
    }
    check session->close();
}

@test:Config {
    groups: ["observability"]
}
function testClientPublishAndReceiveMetrics() returns error? {
    Session session = check obsConnection->createSession(AUTO_ACKNOWLEDGE);
    MessageProducer producer = check session.createProducer({'type: QUEUE, name: OBS_AUTO_QUEUE});
    MessageConsumer consumer = check session.createConsumer(destination = {'type: QUEUE, name: OBS_AUTO_QUEUE});
    map<string> queue = {"destination.template": OBS_AUTO_QUEUE, "type": "client"};
    float published = eventTotal(queue, {"event.stage": "published", "event.outcome": "success"});
    float received = eventTotal(queue, {"event.stage": "received", "event.outcome": "success"});
    float accepted = eventTotal(queue, {"event.stage": "settled", "event.outcome": "accepted"});
    float outbound = metricSum("event_bytes_transferred_total", queue, {"direction": "outbound"});
    float inbound = metricSum("event_bytes_transferred_total", queue, {"direction": "inbound"});

    foreach int i in 1 ... 3 {
        check producer->send(<TextMessage>{content: string `message ${i}`});
    }
    foreach int i in 1 ... 3 {
        Message? message = check consumer->receive(5000);
        test:assertTrue(message is TextMessage, "Expected a text message");
    }

    test:assertEquals(eventTotal(queue, {"event.stage": "published", "event.outcome": "success"}) - published,
            3.0);
    test:assertEquals(eventTotal(queue, {"event.stage": "received", "event.outcome": "success",
                "handler.name": "none", "consumer.group": "none"}) - received, 3.0);
    // The provider acknowledges an AUTO_ACKNOWLEDGE delivery itself
    test:assertEquals(eventTotal(queue, {"event.stage": "settled", "event.outcome": "accepted"}) - accepted,
            3.0);
    test:assertTrue(metricSum("event_bytes_transferred_total", queue, {"direction": "outbound"}) - outbound
            >= 27.0, "Outbound bytes not recorded");
    test:assertTrue(metricSum("event_bytes_transferred_total", queue, {"direction": "inbound"}) - inbound
            >= 27.0, "Inbound bytes not recorded");
    test:assertTrue(metricsNamed("event_databinding_duration_seconds",
            queue, {"handler.name": "none", "error.type": "none"}).length() > 0,
            "Data binding duration not recorded");

    // The runtime's own client metrics carry the connector's identity tags
    observe:Metric[] requests = metricsNamed("requests_total",
            {"module": "java.jms", "protocol": "jms", "type": "client", "destination.template": OBS_AUTO_QUEUE});
    test:assertTrue(requests.length() > 0, "The runtime's client metrics are not tagged");
    test:assertTrue(requests[0].tags.hasKey("host"), "The runtime's client metrics have no host tag");

    check consumer->close();
    check producer->close();
    check session->close();
}

@test:Config {
    groups: ["observability"]
}
function testClientAcknowledgeSettlesTheSession() returns error? {
    Session session = check obsConnection->createSession(CLIENT_ACKNOWLEDGE);
    MessageProducer producer = check session.createProducer({'type: QUEUE, name: OBS_CLIENT_ACK_QUEUE});
    MessageConsumer consumer = check session.createConsumer(
        destination = {'type: QUEUE, name: OBS_CLIENT_ACK_QUEUE});
    map<string> queue = {"destination.template": OBS_CLIENT_ACK_QUEUE, "type": "client"};
    float inflight = metricSum("event_inprogress", queue, {"inprogress.kind": "inflight"});
    float accepted = eventTotal(queue, {"event.stage": "settled", "event.outcome": "accepted"});

    check producer->send(<TextMessage>{content: "first"});
    check producer->send(<TextMessage>{content: "second"});
    Message? first = check consumer->receive(5000);
    Message? second = check consumer->receive(5000);
    test:assertTrue(first is Message && second is Message, "Expected two messages");
    test:assertEquals(metricSum("event_inprogress", queue, {"inprogress.kind": "inflight"}) - inflight, 2.0);
    test:assertEquals(eventTotal(queue, {"event.stage": "settled"}) - accepted, 0.0);

    // One acknowledge settles every message the session consumed, and only once
    if second is Message {
        check consumer->acknowledge(second);
        check consumer->acknowledge(second);
    }
    test:assertEquals(metricSum("event_inprogress", queue, {"inprogress.kind": "inflight"}), inflight);
    test:assertEquals(eventTotal(queue, {"event.stage": "settled", "event.outcome": "accepted"}) - accepted,
            2.0);

    // A message still in flight when its session closes goes back to the provider
    float released = eventTotal(queue, {"event.stage": "settled", "event.outcome": "released"});
    check producer->send(<TextMessage>{content: "third"});
    Message? third = check consumer->receive(5000);
    test:assertTrue(third is Message, "Expected a third message");
    check consumer->close();
    check producer->close();
    check session->close();
    test:assertEquals(eventTotal(queue, {"event.stage": "settled", "event.outcome": "released"}) - released,
            1.0);
    test:assertEquals(metricSum("event_inprogress", queue, {"inprogress.kind": "inflight"}), inflight);
}

@test:Config {
    groups: ["observability"]
}
function testTransactionMetrics() returns error? {
    Session session = check obsConnection->createSession(SESSION_TRANSACTED);
    MessageProducer producer = check session.createProducer({'type: QUEUE, name: OBS_TX_QUEUE});
    MessageConsumer consumer = check session.createConsumer(destination = {'type: QUEUE, name: OBS_TX_QUEUE});
    map<string> queue = {"destination.template": OBS_TX_QUEUE, "type": "client"};
    float published = eventTotal(queue, {"event.stage": "published", "event.outcome": "success"});

    // Sends in a transaction are published when it commits
    check producer->send(<TextMessage>{content: "one"});
    check producer->send(<TextMessage>{content: "two"});
    test:assertEquals(eventTotal(queue, {"event.stage": "published", "event.outcome": "success"}) - published,
            0.0);
    check session->'commit();
    test:assertEquals(eventTotal(queue, {"event.stage": "published", "event.outcome": "success"}) - published,
            2.0);

    // A rollback releases what the transaction received; the redelivery is accepted when it commits
    float released = eventTotal(queue, {"event.stage": "settled", "event.outcome": "released"});
    float accepted = eventTotal(queue, {"event.stage": "settled", "event.outcome": "accepted"});
    Message? message = check consumer->receive(5000);
    test:assertTrue(message is Message, "Expected a message");
    check session->'rollback();
    test:assertEquals(eventTotal(queue, {"event.stage": "settled", "event.outcome": "released"}) - released,
            1.0);
    Message? redelivered = check consumer->receive(5000);
    while redelivered is Message {
        redelivered = check consumer->receive(2000);
    }
    check session->'commit();
    test:assertEquals(eventTotal(queue, {"event.stage": "settled", "event.outcome": "accepted"}) - accepted,
            2.0);

    check consumer->close();
    check producer->close();
    check session->close();
}

@test:Config {
    groups: ["observability"]
}
function testFailedSend() returns error? {
    Session session = check obsConnection->createSession(AUTO_ACKNOWLEDGE);
    MessageProducer producer = check session.createProducer({'type: QUEUE, name: OBS_AUTO_QUEUE});
    map<string> queue = {"destination.template": OBS_AUTO_QUEUE, "type": "client", "event.stage": "published"};
    float failed = eventTotal(queue, {"event.outcome": "failure"});
    float succeeded = eventTotal(queue, {"event.outcome": "success"});
    check producer->close();
    Error? result = producer->send(<TextMessage>{content: "after close"});
    test:assertTrue(result is Error, "A send on a closed producer should fail");
    test:assertEquals(eventTotal(queue, {"event.outcome": "failure"}) - failed, 1.0);
    test:assertEquals(eventTotal(queue, {"event.outcome": "success"}), succeeded);
    check session->close();
}

@test:Config {
    groups: ["observability"]
}
function testLinkGauge() returns error? {
    map<string> link = {"type": "client", "link.kind": "connection", "server.address": "localhost",
        "server.port": "61616"};
    float before = metricSum("event_links_active", link);
    Connection connection = check new (initialContextFactory = ACTIVEMQ_ICF, providerUrl = BROKER_URL);
    Session session = check connection->createSession();
    test:assertEquals(metricSum("event_links_active", link) - before, 1.0);
    check session->close();
    check connection->close();
    test:assertEquals(metricSum("event_links_active", link), before);
}

@test:Config {
    groups: ["observability"]
}
function testListenerMetrics() returns error? {
    Listener obsListener = check new (
        connectionConfig = {initialContextFactory: ACTIVEMQ_ICF, providerUrl: BROKER_URL},
        consumerOptions = {destination: {'type: QUEUE, name: OBS_LISTENER_QUEUE}}
    );
    check obsListener.attach(service object {
        remote function onMessage(Message message) returns error? {
            if message is TextMessage {
                lock {
                    obsListenerReceived += 1;
                }
            }
        }
    });
    map<string> queue = {"destination.template": OBS_LISTENER_QUEUE, "type": "listener"};
    float received = eventTotal(queue, {"event.stage": "received", "event.outcome": "success",
        "handler.name": "onMessage"});
    float accepted = eventTotal(queue, {"event.stage": "settled", "event.outcome": "accepted"});

    Session session = check obsConnection->createSession(AUTO_ACKNOWLEDGE);
    MessageProducer producer = check session.createProducer({'type: QUEUE, name: OBS_LISTENER_QUEUE});
    foreach int i in 1 ... 3 {
        check producer->send(<TextMessage>{content: string `listener message ${i}`});
    }
    test:assertTrue(waitUntil(isolated function() returns boolean {
        lock {
            return obsListenerReceived >= 3;
        }
    }), "The listener did not get three messages");

    test:assertEquals(eventTotal(queue, {"event.stage": "received", "event.outcome": "success",
                "handler.name": "onMessage"}) - received, 3.0);
    test:assertEquals(eventTotal(queue, {"event.stage": "settled", "event.outcome": "accepted"}) - accepted,
            3.0);
    test:assertTrue(metricSum("event_links_active", {"type": "listener", "link.kind": "connection"}) >= 1.0,
            "The listener's connection is not up");
    test:assertTrue(metricsNamed("event_databinding_duration_seconds",
            queue, {"handler.name": "onMessage", "error.type": "none"}).length() > 0,
            "The listener's data binding is not recorded");
    test:assertTrue(metricsNamed("requests_total", {"module": "java.jms", "type": "listener",
            "destination.template": OBS_LISTENER_QUEUE}).length() > 0,
            "The runtime's handler metrics are not tagged");

    check producer->close();
    check session->close();
    check obsListener.gracefulStop();
}

@test:Config {
    groups: ["observability"]
}
function testListenerBindingFailure() returns error? {
    Listener obsListener = check new (
        connectionConfig = {initialContextFactory: ACTIVEMQ_ICF, providerUrl: BROKER_URL},
        consumerOptions = {destination: {'type: QUEUE, name: OBS_BINDING_QUEUE}}
    );
    // The listener cannot supply a string argument, so no message reaches this handler
    check obsListener.attach(service object {
        remote function onMessage(Message message, string unsupported) returns error? {
            lock {
                obsBindingHandlerCalls += 1;
            }
            test:assertFail(string `Unexpected message ${message.toString()} ${unsupported}`);
        }
    });
    map<string> queue = {"destination.template": OBS_BINDING_QUEUE, "type": "listener",
        "event.outcome_reason": "validation_failed"};
    float skipped = eventTotal(queue, {"event.stage": "received", "event.outcome": "skipped"});
    float rejected = eventTotal(queue, {"event.stage": "settled", "event.outcome": "rejected"});

    Session session = check obsConnection->createSession(AUTO_ACKNOWLEDGE);
    MessageProducer producer = check session.createProducer({'type: QUEUE, name: OBS_BINDING_QUEUE});
    check producer->send(<TextMessage>{content: "cannot bind"});
    test:assertTrue(waitUntil(isolated function() returns boolean {
        return eventTotal({"destination.template": OBS_BINDING_QUEUE, "event.stage": "settled",
            "event.outcome": "rejected"}) > 0.0;
    }), "The binding failure was not recorded");

    test:assertEquals(eventTotal(queue, {"event.stage": "received", "event.outcome": "skipped"}) - skipped, 1.0);
    test:assertEquals(eventTotal(queue, {"event.stage": "settled", "event.outcome": "rejected"}) - rejected, 1.0);
    test:assertTrue(metricsNamed("event_databinding_duration_seconds", {"destination.template": OBS_BINDING_QUEUE,
            "error.type": "BallerinaJmsException"}).length() > 0, "The binding failure's error type is not recorded");
    lock {
        test:assertEquals(obsBindingHandlerCalls, 0);
    }

    check producer->close();
    check session->close();
    check obsListener.gracefulStop();
}

@test:Config {
    groups: ["observability"],
    dependsOn: [testClientPublishAndReceiveMetrics, testClientAcknowledgeSettlesTheSession, testTransactionMetrics,
        testLinkGauge, testListenerMetrics, testListenerBindingFailure, testFailedSend]
}
function testMetricTagSets() {
    string[] eventTotalTags = [...IDENTITY_TAGS, ...DESTINATION_TAGS, "consumer.group", "destination.partition",
        "event.stage", "event.outcome", "event.outcome_reason", "handler.name", "event.type", "event.backfill"];
    assertTagSet("event_total", eventTotalTags);
    assertTagSet("event_bytes_transferred_total", [...IDENTITY_TAGS, ...DESTINATION_TAGS, "direction"]);
    assertTagSet("event_databinding_duration_seconds",
            [...IDENTITY_TAGS, ...DESTINATION_TAGS, "handler.name", "error.type"]);
    assertTagSet("event_inprogress",
            [...IDENTITY_TAGS, ...DESTINATION_TAGS, "consumer.group", "destination.partition", "inprogress.kind"]);
    assertTagSet("event_links_active", [...IDENTITY_TAGS, "link.kind", "destination.template"]);
}

@test:Config {
    groups: ["observability", "observability-spans"]
}
function testSpansOfEveryDelivery() returns error? {
    final int before = tracedReceived();
    Session session = check obsConnection->createSession(AUTO_ACKNOWLEDGE);
    MessageProducer producer = check session.createProducer({'type: QUEUE, name: OBS_TRACED_QUEUE});
    foreach int i in 1 ... 3 {
        check producer->send(<TextMessage>{content: string `traced message ${i}`});
    }
    test:assertTrue(waitUntil(isolated function() returns boolean => tracedReceived() >= before + 3),
            "The listener did not get three messages");
    // A handler span ends only after its handler returns, so wait for one per sent message
    mockextension:Span[] sends = finishedSpans().filter(span => span.tags["destination.name"] == OBS_TRACED_QUEUE
            && span.tags["type"] == "client" && span.tags.hasKey("event.id"));
    final readonly & string[] sentIds = sends.map(send => send.tags["event.id"] ?: "").cloneReadOnly();
    test:assertTrue(waitUntil(isolated function() returns boolean => handlerSpansFinished(sentIds)),
            "The handler spans of the deliveries did not finish");

    mockextension:Span[] spans = finishedSpans();
    mockextension:Span[] handlers = spans.filter(span => span.tags["destination.name"] == OBS_TRACED_QUEUE
            && span.tags["handler.name"] == "onMessage");
    test:assertEquals(sends.length(), 3, "Expected a send span per message");
    foreach mockextension:Span send in sends {
        // Every delivery, not only the first, gets a handler span with the connector's tags. The mock tracer
        // propagates no trace context, so the handler span's parent is checked against a real tracer instead.
        mockextension:Span[] ofSend = handlers.filter(handler => handler.tags["event.id"] == send.tags["event.id"]);
        test:assertEquals(ofSend.length(), 1, "A delivery has no handler span");
        mockextension:Span handler = ofSend[0];
        test:assertEquals(handler.tags["module"], "java.jms");
        test:assertEquals(handler.tags["type"], "listener");
        test:assertEquals(handler.tags["server.address"], "localhost");
        test:assertEquals(handler.tags["destination.template"], OBS_TRACED_QUEUE);
        test:assertTrue(handler.tags.hasKey("event.size"), "A handler span has no event.size");
        test:assertTrue(handler.tags.hasKey("event.created"), "A handler span has no event.created");
        test:assertEquals(send.tags["module"], "java.jms");
        test:assertEquals(send.tags["destination.template"], OBS_TRACED_QUEUE);
    }

    check producer->close();
    check session->close();
}

@test:Config {
    groups: ["observability", "observability-spans"],
    dependsOn: [testClientAcknowledgeSettlesTheSession, testTransactionMetrics]
}
function testSettlementSpans() {
    mockextension:Span[] spans = finishedSpans();
    test:assertTrue(spans.some(span => span.operationName.endsWith("MessageConsumer:acknowledge")
            && span.tags["destination.template"] == OBS_CLIENT_ACK_QUEUE && span.tags["event.stage"] == "settled"
            && span.tags["event.outcome"] == "accepted" && span.tags["event.batch_size"] == "2"),
            "No acknowledge span settling the session's two messages");
    test:assertTrue(spans.some(span => span.operationName.endsWith("Session:commit")
            && span.tags["destination.template"] == OBS_TX_QUEUE && span.tags["event.stage"] == "settled"
            && span.tags["event.outcome"] == "committed" && span.tags["event.batch_size"] == "2"),
            "No commit span with the transaction's two operations");
    test:assertTrue(spans.some(span => span.operationName.endsWith("Session:rollback")
            && span.tags["destination.template"] == OBS_TX_QUEUE && span.tags["event.outcome"] == "rolled_back"
            && span.tags["event.batch_size"] == "1"), "No rollback span with the transaction's receive");
}

@test:Config {
    groups: ["observability"]
}
function testListenerHandlerErrorsInAutoAcknowledge() returns error? {
    Listener obsListener = check new (
        connectionConfig = {initialContextFactory: ACTIVEMQ_ICF, providerUrl: BROKER_URL},
        consumerOptions = {destination: {'type: QUEUE, name: OBS_HANDLER_ERROR_QUEUE}}
    );
    check obsListener.attach(service object {
        remote function onMessage(Message message) returns error? {
            lock {
                obsHandlerErrorCalls += 1;
            }
            if message is TextMessage && message.content == "panic" {
                panic error("The handler panicked");
            }
            return error("The handler failed");
        }
    });
    map<string> queue = {"destination.template": OBS_HANDLER_ERROR_QUEUE, "type": "listener"};
    float received = eventTotal(queue, {"event.stage": "received", "event.outcome": "success"});
    float accepted = eventTotal(queue, {"event.stage": "settled", "event.outcome": "accepted"});

    Session session = check obsConnection->createSession(AUTO_ACKNOWLEDGE);
    MessageProducer producer = check session.createProducer({'type: QUEUE, name: OBS_HANDLER_ERROR_QUEUE});
    check producer->send(<TextMessage>{content: "error"});
    check producer->send(<TextMessage>{content: "panic"});
    test:assertTrue(waitUntil(isolated function() returns boolean {
        lock {
            return obsHandlerErrorCalls >= 2;
        }
    }), "The handler did not run for both messages");

    // The provider settled both on delivery, so the handler's error or panic does not change their outcome
    test:assertEquals(eventTotal(queue, {"event.stage": "received", "event.outcome": "success"}) - received, 2.0);
    test:assertEquals(eventTotal(queue, {"event.stage": "settled", "event.outcome": "accepted"}) - accepted, 2.0);

    check producer->close();
    check session->close();
    check obsListener.gracefulStop();
}

@test:Config {
    groups: ["observability"]
}
function testListenerStopReleasesItsLinkAndMessages() returns error? {
    map<string> link = {"type": "listener", "link.kind": "connection"};
    map<string> inflight = {"destination.template": OBS_STOP_QUEUE, "inprogress.kind": "inflight"};
    map<string> queue = {"destination.template": OBS_STOP_QUEUE, "type": "listener"};
    float links = metricSum("event_links_active", link);
    float inflightBefore = metricSum("event_inprogress", inflight);
    float released = eventTotal(queue, {"event.stage": "settled", "event.outcome": "released"});

    Listener obsListener = check new (
        connectionConfig = {initialContextFactory: ACTIVEMQ_ICF, providerUrl: BROKER_URL},
        acknowledgementMode = CLIENT_ACKNOWLEDGE,
        consumerOptions = {destination: {'type: QUEUE, name: OBS_STOP_QUEUE}}
    );
    // Never acknowledges, so the messages stay in flight until the listener stops
    check obsListener.attach(service object {
        remote function onMessage(Message message) returns error? {
            lock {
                obsStopReceived += 1;
            }
        }
    });
    test:assertEquals(metricSum("event_links_active", link) - links, 1.0);

    Session session = check obsConnection->createSession(AUTO_ACKNOWLEDGE);
    MessageProducer producer = check session.createProducer({'type: QUEUE, name: OBS_STOP_QUEUE});
    check producer->send(<TextMessage>{content: "held 1"});
    check producer->send(<TextMessage>{content: "held 2"});
    test:assertTrue(waitUntil(isolated function() returns boolean {
        lock {
            return obsStopReceived >= 2;
        }
    }), "The listener did not get both messages");
    test:assertEquals(metricSum("event_inprogress", inflight) - inflightBefore, 2.0);

    check obsListener.gracefulStop();
    test:assertEquals(metricSum("event_links_active", link), links, "The listener's link is still up after stop");
    test:assertEquals(metricSum("event_inprogress", inflight), inflightBefore,
            "The listener's messages are still in flight after stop");
    test:assertEquals(eventTotal(queue, {"event.stage": "settled", "event.outcome": "released"}) - released, 2.0);

    check producer->close();
    check session->close();
}

@test:Config {
    groups: ["observability", "observability-spans"]
}
function testFailedCommitAndEmptyAcknowledgeSpans() returns error? {
    // A commit on a session that is not transacted fails, and there is no transaction to report as rolled back
    Session clientAck = check obsConnection->createSession(CLIENT_ACKNOWLEDGE);
    Error? committed = clientAck->'commit();
    test:assertTrue(committed is Error, "A commit on a session that is not transacted succeeded");

    // A second acknowledge finds nothing left to settle
    MessageProducer producer = check clientAck.createProducer({'type: QUEUE, name: OBS_EMPTY_ACK_QUEUE});
    MessageConsumer consumer = check clientAck.createConsumer(
            destination = {'type: QUEUE, name: OBS_EMPTY_ACK_QUEUE});
    check producer->send(<TextMessage>{content: "acknowledged twice"});
    Message? message = check consumer->receive(5000);
    if message !is Message {
        test:assertFail("No message to acknowledge");
    }
    check consumer->acknowledge(message);
    check consumer->acknowledge(message);
    check producer->close();
    check consumer->close();
    check clientAck->close();

    mockextension:Span[] spans = finishedSpans();
    test:assertFalse(spans.some(span => span.operationName.endsWith("Session:commit")
            && span.tags["event.outcome"] == "rolled_back" && span.tags["destination.template"] == "none"),
            "A failed commit without a transaction is reported as a rollback");
    test:assertEquals(spans.filter(span => span.operationName.endsWith("MessageConsumer:acknowledge")
            && span.tags["destination.template"] == OBS_EMPTY_ACK_QUEUE
            && span.tags["event.stage"] == "settled").length(), 1, "The acknowledge settling the message");
    test:assertFalse(spans.some(span => span.operationName.endsWith("MessageConsumer:acknowledge")
            && span.tags["destination.template"] == "none" && span.tags.hasKey("event.stage")),
            "An acknowledge that settled nothing is tagged as a settlement");
}

isolated function eventTotal(map<string> filter, map<string> moreTags = {}) returns float =>
    metricSum("event_total", filter, moreTags);

isolated function metricSum(string name, map<string> filter, map<string> moreTags = {}) returns float {
    float total = 0.0;
    foreach observe:Metric metric in metricsNamed(name, filter, moreTags) {
        int|float value = metric.value;
        total += value is int ? <float>value : value;
    }
    return total;
}

// The connector's metrics with the given name whose tags include both filters
isolated function metricsNamed(string name, map<string> filter, map<string> moreTags = {})
        returns observe:Metric[] {
    observe:Metric[] matching = [];
    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.name == name && metric.tags["module"] == "java.jms" && hasTags(metric, filter)
                && hasTags(metric, moreTags) {
            matching.push(metric);
        }
    }
    return matching;
}

isolated function hasTags(observe:Metric metric, map<string> tags) returns boolean {
    foreach [string, string] [key, value] in tags.entries() {
        if metric.tags[key] != value {
            return false;
        }
    }
    return true;
}

isolated function assertTagSet(string name, string[] expected) {
    observe:Metric[] metrics = metricsNamed(name, {});
    test:assertTrue(metrics.length() > 0, string `No ${name} series`);
    foreach observe:Metric metric in metrics {
        test:assertEquals(metric.tags.keys().sort(), expected.sort(), string `Unexpected tags on ${name}`);
        foreach string tag in EVENT_SCOPED_TAGS {
            test:assertFalse(metric.tags.hasKey(tag), string `${name} carries the event-scoped tag ${tag}`);
        }
    }
}

// Whether a finished handler span exists for each of the given message ids
isolated function handlerSpansFinished(readonly & string[] eventIds) returns boolean {
    mockextension:Span[] handlers = finishedSpans().filter(span => span.tags["handler.name"] == "onMessage");
    foreach string eventId in eventIds {
        if !handlers.some(handler => handler.tags["event.id"] == eventId) {
            return false;
        }
    }
    return true;
}

isolated function tracedReceived() returns int {
    lock {
        return obsTracedReceived;
    }
}

// The mock tracer keeps spans per service: client calls made by tests under the default service name, handler runs
// under the name of their service
isolated function finishedSpans() returns mockextension:Span[] {
    return [...mockextension:getFinishedSpans("Ballerina"), ...mockextension:getFinishedSpans("obs-traced")];
}

isolated function waitUntil(isolated function () returns boolean condition, decimal timeoutSeconds = 15)
        returns boolean {
    decimal waited = 0;
    while waited < timeoutSeconds {
        if condition() {
            return true;
        }
        runtime:sleep(0.2);
        waited += 0.2d;
    }
    return condition();
}
