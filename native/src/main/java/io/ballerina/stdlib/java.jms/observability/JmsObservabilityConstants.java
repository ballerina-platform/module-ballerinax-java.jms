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

/**
 * Metric names, tag keys and tag values of the Observability Standard for Event Integrations.
 *
 * @since 1.3.0
 */
public final class JmsObservabilityConstants {

    // No module prefix: the module is a tag, so one query spans every event connector
    static final String[] METRIC_EVENTS = {"event_total", "Events finishing each stage of their lifecycle"};
    static final String[] METRIC_EVENT_BYTES_TRANSFERRED = {
            "event_bytes_transferred_total", "Total payload bytes moved"};
    static final String[] METRIC_DATABINDING_DURATION = {
            "event_databinding_duration_seconds", "Time taken to bind a received message to the handler parameters"};
    static final String[] METRIC_INPROGRESS = {
            "event_inprogress", "Events taken from the source but not yet finished"};
    static final String[] METRIC_LINKS_ACTIVE = {
            "event_links_active", "Connections to the JMS provider that are currently up"};

    // Universal tags
    static final String TAG_ERROR_TYPE = "error.type";
    static final String TAG_SERVER_ADDRESS = "server.address";
    static final String TAG_SERVER_PORT = "server.port";

    // Identity tags
    static final String TAG_MODULE = "module";
    static final String TAG_PROTOCOL = "protocol";
    static final String TAG_TYPE = "type";
    static final String TAG_DIRECTION = "direction";
    static final String TAG_HOST = "host";

    // Destination tags
    static final String TAG_DESTINATION_TEMPLATE = "destination.template";
    static final String TAG_DESTINATION_KIND = "destination.kind";
    static final String TAG_DESTINATION_NAME = "destination.name";
    static final String TAG_CONSUMER_GROUP = "consumer.group";
    static final String TAG_DESTINATION_PARTITION = "destination.partition";

    // Classification tags
    static final String TAG_EVENT_STAGE = "event.stage";
    static final String TAG_EVENT_OUTCOME = "event.outcome";
    static final String TAG_EVENT_OUTCOME_REASON = "event.outcome_reason";
    static final String TAG_HANDLER_NAME = "handler.name";
    static final String TAG_EVENT_TYPE = "event.type";
    static final String TAG_INPROGRESS_KIND = "inprogress.kind";
    static final String TAG_LINK_KIND = "link.kind";
    static final String TAG_EVENT_BACKFILL = "event.backfill";

    // Event-scoped tags, recorded on spans only
    static final String TAG_EVENT_ID = "event.id";
    static final String TAG_EVENT_CORRELATION_ID = "event.correlation_id";
    static final String TAG_EVENT_SIZE = "event.size";
    static final String TAG_EVENT_KEY = "event.key";
    static final String TAG_EVENT_CREATED = "event.created";
    static final String TAG_EVENT_REDELIVERY_COUNT = "event.redelivery_count";
    static final String TAG_EVENT_BATCH_SIZE = "event.batch_size";

    /** Value of a tag that does not apply, so every increment of a metric has the same keys. */
    public static final String NONE = "none";
    static final String OTHER_ERROR = "_OTHER";

    static final String MODULE_JMS = "java.jms";
    // JMS is an API over the provider's own wire protocol, which the connector cannot see
    static final String PROTOCOL_JMS = "jms";
    public static final String TYPE_CLIENT = "client";
    public static final String TYPE_LISTENER = "listener";
    static final String DESTINATION_KIND_QUEUE = "queue";
    static final String DESTINATION_KIND_TOPIC = "topic";
    // Temporary destinations get provider-generated names, so they share one template
    static final String DESTINATION_TEMPORARY = "temporary";
    static final String EVENT_TYPE_MESSAGE = "message";
    public static final String HANDLER_ON_MESSAGE = "onMessage";

    static final String DIRECTION_INBOUND = "inbound";
    static final String DIRECTION_OUTBOUND = "outbound";

    static final String STAGE_RECEIVED = "received";
    static final String STAGE_PUBLISHED = "published";
    static final String STAGE_SETTLED = "settled";

    static final String OUTCOME_SUCCESS = "success";
    static final String OUTCOME_FAILURE = "failure";
    static final String OUTCOME_SKIPPED = "skipped";
    // AMQP 1.0 terminal outcomes
    static final String OUTCOME_ACCEPTED = "accepted";
    static final String OUTCOME_RELEASED = "released";
    static final String OUTCOME_REJECTED = "rejected";
    // Outcomes of a transaction, recorded on spans only
    static final String OUTCOME_COMMITTED = "committed";
    static final String OUTCOME_ROLLED_BACK = "rolled_back";

    static final String REASON_VALIDATION_FAILED = "validation_failed";
    static final String REASON_ACK_FAILED = "ack_failed";
    static final String REASON_COMMIT_FAILED = "commit_failed";

    static final String INPROGRESS_INFLIGHT = "inflight";
    static final String LINK_CONNECTION = "connection";

    static final int MAX_SPAN_LINKS = 128;

    private JmsObservabilityConstants() {
    }
}
