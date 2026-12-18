# Changelog
This file contains all the notable changes done to the Ballerina WebSubHub package through the releases.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- [Introduce JMS transaction support for JMS listener service model](https://github.com/ballerina-platform/ballerina-library/issues/8696)
- Add the `event_*` metrics of the Observability Standard for Event Integrations (`event_total`, `event_bytes_transferred_total`, `event_databinding_duration_seconds`, `event_inprogress`, `event_links_active`), counting each message as it is published, received and settled by an acknowledge, commit, rollback or session close. With `AUTO_ACKNOWLEDGE` or `DUPS_OK_ACKNOWLEDGE` the provider settles a message when it is delivered, so it is counted as `settled` with `accepted` even when the listener's handler returns an error or panics; use `CLIENT_ACKNOWLEDGE` or `SESSION_TRANSACTED` to settle a message only after it is handled
- Add distributed tracing: the trace context is propagated in the `traceparent`, `tracestate` and `baggage` message properties, a listener's handler span continues the trace of the message's publisher, and receive, acknowledge, commit and rollback spans link to the messages they concern
- Tag the runtime's own client and handler metrics with `module`, `protocol`, `type`, `destination.template` and `host`

### Changed
- Build against Ballerina 2201.14.2 and Java 25, which span links need
- `jms:Listener` `gracefulStop` and `immediateStop` now also close the connection the listener created, and with it its session, instead of only closing the consumer

## [1.1.0] - 2025-02-18

### Added
- [Add observability support to the JMS module](https://github.com/ballerina-platform/ballerina-library/issues/5932)

### Fixed
- [JMS message retrieval fails for JMS 1.x unsupported properties](https://github.com/ballerina-platform/ballerina-library/issues/6204)

## [0.1.0] - 2023-07-24

### Changed
- [Update the `java.jms` repository to the ballerina swanlake standards](https://github.com/ballerina-platform/ballerina-standard-library/issues/4669)
