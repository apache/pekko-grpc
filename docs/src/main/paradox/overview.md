<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Overview

## gRPC

[gRPC](https://grpc.io) is a transport mechanism for request/response and (non-persistent) streaming use cases. See
@ref[Why gRPC?](whygrpc.md) for more information about when to use gRPC as your transport.

gRPC APIs are useful instead of (or as a complement to) JSON/REST-based API.

## Pekko gRPC

Pekko gRPC provides support for building streaming gRPC servers and clients on top
of @extref[Pekko Streams](pekko:stream/) and @extref[Pekko HTTP](pekko-http:).

It features:

 * A generator, that starts from a protobuf service definitions, for:
    - Model classes
    - The service API as a @scala[Scala trait]@java[Java interface] using Pekko Stream `Source`s
    - On the @ref[server side](server/index.md), code to create a Pekko HTTP route based on your implementation of the service
    - On the @ref[client side](client/index.md) side, a client for the service
 * gRPC runtime implementation that uses:
    - @extref[Pekko HTTP/2 support](pekko-http:server-side/http2.html) on the server side.
    - `grpc-netty-shaded` by default on the client side, with an experimental Pekko HTTP backend available.
 * Support for @ref[sbt](buildtools/sbt.md), @ref[gradle](buildtools/gradle.md), @ref[Maven](buildtools/maven.md),
   and the [Play Framework](https://github.com/playframework/play-grpc).

## Project Information

@@project-info{ projectId="runtime" }

## Project Status

Pekko gRPC is still under development.

Both client- and server-side APIs are based on Pekko Streams.

To try the experimental Pekko HTTP backend for one client, set
`pekko.grpc.client."<client-name>".backend = "pekko-http"`, replacing `<client-name>` with the
client's configuration name. To change the default, set
`pekko.grpc.client."*".backend = "pekko-http"`.

If you configure a client in code, call `settings.withBackend("pekko-http")` on its
`GrpcClientSettings`. See the @ref[client configuration guide](client/configuration.md).
