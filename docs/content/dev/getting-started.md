---
title: Getting Started
description: Get started with the A2A Java SDK — overview, guides, and next steps.
layout: page
---

# Getting Started

The A2A Java SDK is a multi-module Maven library for implementing the [Agent2Agent (A2A) Protocol](https://a2a-protocol.org/) in Java. It provides both client and server support for agent communication over JSON-RPC, gRPC, and REST transports.

## SDK Release Support

The **1.x SDK release line** is actively supported. The legacy **0.3.x SDK
release line** is not actively supported. This refers to SDK releases, not
protocol versions: the 1.x SDK provides [compatibility modules](compatibility)
for communicating with A2A v0.3 clients and agents.

### Exact-version provisioning

Pin the SDK BOM to an **exact released version** — never a version range and
never a `SNAPSHOT` — so every module in your build resolves to one consistent
SDK build (see [BOMs](boms#usage)). Pin the runtime protocol independently:
the `A2A-Version` your clients send and your server accepts selects the
protocol contract, and a client that needs the 1.0 contract selects 1.0
explicitly rather than relying on a default (see
[Protocol version selection](client#protocol-version-selection)).

The documentation in this `dev` section describes the **A2A 1.1 release
candidate** capability set, labeled with the pinned RC revision
`78e1d6a1…` (`v1.1.0-rc`). Claims marked with that pin follow the RC revision
exactly; later upstream development is not part of the documented behavior.
Released SDK versions document their own frozen snapshots.

## What You Can Build

- **A2A Servers** — Expose your Java agent as an A2A-compliant service that other agents and clients can discover and communicate with.
- **A2A Clients** — Connect to any A2A-compliant agent, with streaming, push notifications, and task management.

## Quick Start

Add the reference server dependency to your Maven project:

```xml
<dependency>
    <groupId>org.a2aproject.sdk</groupId>
    <artifactId>a2a-java-sdk-reference-jsonrpc</artifactId>
    <version>$\{org.a2aproject.sdk.version}</version>
</dependency>
```

Then implement an `AgentExecutor` and define an `AgentCard`. See the [Server Guide](server) for the full walkthrough.

## Guides

| Guide | Description |
|-------|-------------|
| [Server Guide](server) | Run your Java application as an A2A server |
| [Client Guide](client) | Communicate with A2A-compliant agents |
| [Configuration](configuration) | Config properties, MicroProfile Config, custom providers |
| [Task Authorization](authorization) | Per-user access control for multi-user deployments |
| [Backward Compatibility](compatibility) | Serve v1.0 and v0.3 clients simultaneously |
| [Extras](extras) | Optional add-ons: database storage, OpenTelemetry, HTTP clients |
| [BOMs](boms) | Dependency management with Bill of Materials |
| [Examples](examples) | Hello World walkthroughs and sample applications |

## Requirements

- Java 17+
- Maven 3.8+

A2A 1.1 features require protocol 1.1 to be **selected on both the client and
the server**; a selected 1.0 or 0.3 participant never receives 1.1 extensions
(see [Protocol version selection](client#protocol-version-selection) and
[Backward Compatibility](compatibility)).
