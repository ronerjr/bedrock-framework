# Scope of Bedrock Java

Bedrock is an **educational** web framework. Its purpose is to let a developer read every layer
of a web stack and understand it: routing, dependency injection, JSON, JDBC, and the WebSocket
protocol. This document says what the project promises, and what it does not, so decisions about
new features have a reference point.

## Who it is for

- Developers learning how the JVM and web frameworks work underneath.
- Teachers preparing material on HTTP, RFC 6455, SOLID, and Project Loom.
- Anyone who wants a small codebase to read end to end, with no dependencies beyond the JDK.

## What Bedrock promises

- **Readable code.** Each mechanism lives in one place and is explained in a comment or Javadoc.
- **Zero runtime dependencies** in `bedrock-core`. The JDK is enough.
- **Explicit wiring.** Routes and components are registered in code. No classpath scanning.
- **Secure defaults.** Loopback binding, body and message size limits, timeouts, origin checks,
  no internal details in error responses. Every default can be changed in code, and the change is
  visible at the call site.
- **Tested behaviour.** Protocol rules and security rules have regression tests.

## What Bedrock does not promise

- **Production readiness.** Bedrock has not been through an independent security review or
  production load testing. Use Spring, Quarkus, or Helidon for production systems.
- **Authentication and authorization.** No sessions, cookies, or identity providers. A future
  educational JWT module would carry an explicit warning about hand-rolled cryptography.
- **Connection pooling and ORM features.** `BedrockJdbc` opens a connection per operation. This is
  deliberate: it keeps the JDBC lifecycle visible.
- **Full HTTP/1.1 and HTTP/2 coverage.** Bedrock serves the subset needed for its lessons.
- **Compatibility with the Servlet or Jakarta ecosystem.**

## How to decide on a new feature

A feature belongs in Bedrock if all of these hold:

1. It teaches a mechanism a student can read in one sitting.
2. It can be built on the JDK alone.
3. It comes with a tutorial note in the code and a test that proves the behaviour.
4. Its non-goals are written down next to it, as in this document.

If a feature fails the first two rules, it belongs in a production framework instead.
