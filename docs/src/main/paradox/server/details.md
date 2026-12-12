<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Details

## Accessing request metadata

By default the generated service interfaces don't provide access to the request metadata, only to the request
body (via the RPC method input parameter). If your methods require access to the request  @apidoc[Metadata], you can configure
Pekko gRPC to generate server "power APIs" that extend the base service interfaces to provide an additional
request metadata parameter to each service method. See the detailed chapters on @ref[sbt](../buildtools/sbt.md), @ref[Gradle](../buildtools/gradle.md)
and @ref[Maven](../buildtools/maven.md) for how to set this build option. Note that this option doesn't effect the
generated client stubs.

@java[Notice: you need to change `GreeterServiceHandlerFactory` to `GreeterServiceHandlerFactoryPowerApiHandlerFactory`.]

@scala[Notice: you need to change `GreeterServiceHandler` to `GreeterServicePowerApiHandler`.]

Here's an example implementation of these server power APIs:

Scala
:  @@snip [PowerGreeterServiceImpl.scala](/plugin-tester-scala/src/main/scala/example/myapp/helloworld/PowerGreeterServiceImpl.scala) { #full-service-impl }

Java
:  @@snip [PowerGreeterServiceImpl.java](/plugin-tester-java/src/main/java/example/myapp/helloworld/PowerGreeterServiceImpl.java) { #full-service-impl }

## Status codes

To signal an error, you can fail the @scala[`Future`]@java[`CompletionStage`] or `Source` you are returning with a @apidoc[GrpcServiceException] containing the status code you want to return.

For an overview of gRPC status codes and their meaning see [statuscodes.md](https://github.com/grpc/grpc/blob/master/doc/statuscodes.md).

For unary responses:

Scala
:    @@snip[GrpcExceptionDefaultHandleSpec](/interop-tests/src/test/scala/org/apache/pekko/grpc/scaladsl/GrpcExceptionDefaultHandleSpec.scala) { #unary }

Java
:   @@snip[ExceptionGreeterServiceImpl](/interop-tests/src/test/java/example/myapp/helloworld/grpc/ExceptionGreeterServiceImpl.java) { #unary }

For streaming responses:

Scala
:    @@snip[GrpcExceptionDefaultHandleSpec](/interop-tests/src/test/scala/org/apache/pekko/grpc/scaladsl/GrpcExceptionDefaultHandleSpec.scala) { #streaming }

Java
:   @@snip[ExceptionGreeterServiceImpl](/interop-tests/src/test/java/example/myapp/helloworld/grpc/ExceptionGreeterServiceImpl.java) { #streaming }

## Rich error model
Beyond status codes you can also use the [Rich error model](https://grpc.io/docs/guides/error/#richer-error-model).  

This example uses an error model taken from [common protobuf](https://github.com/googleapis/googleapis/blob/master/google/rpc/error_details.proto) but every class that is based on `scalapb.GeneratedMessage` can be used. Build and return the error as a `PekkoGrpcException`:

Scala
:    @@snip[RichErrorModelSpec](/interop-tests/src/test/scala/org/apache/pekko/grpc/scaladsl/RichErrorModelSpec.scala) { #native_rich_error_model_unary }

Java
:    @@snip[RichErrorModelTest](/interop-tests/src/test/java/example/myapp/helloworld/grpc/RichErrorNativeImpl.java) { #rich_error_model_unary }

Please look @ref[here](../client/details.md) how to handle this on the client.

## Message compression

The server supports the `gzip` and `deflate` message encodings of the
[gRPC compression spec](https://github.com/grpc/grpc/blob/master/doc/compression.md), as well as `identity`.

* Requests compressed with a supported encoding (`grpc-encoding`) are decompressed. Other encodings are rejected
  with an `UNIMPLEMENTED` status.
* Responses use the first supported encoding in the order the client lists them in its
  `grpc-accept-encoding` headers, or not compressed when the client lists none. For example,
  `grpc-accept-encoding: deflate, gzip` gives `deflate` responses, and `identity, deflate, gzip` gives uncompressed
  responses.

### Skipping gzip for small responses

For native gRPC, set `pekko.grpc.server.response-gzip-min-size` to a non-negative
number of bytes, or pass `settings.withResponseGzipMinSize(1024)` to a handler to
use 1 KiB for that service. The default is zero: if gzip is negotiated, all
messages use gzip. Choose a cutoff based on your payloads and network costs.

The cutoff applies to each serialized message, before compression and excluding
the five-byte frame header. Smaller messages are sent uncompressed; messages
at or above the cutoff use gzip. Both can share a response with
`grpc-encoding: gzip`. This setting does not change which encoding is selected,
request decoding, other codecs or gRPC-Web.

## Maximum inbound message size

Inbound gRPC messages are limited to 4 MiB by default, matching the grpc-java default. A frame whose
declared length exceeds the limit is rejected before its payload is read, and a compressed frame that
inflates past the limit is rejected while it is being decompressed, so neither an oversized frame nor a
decompression bomb needs to be buffered in full. In both cases the peer sees a `RESOURCE_EXHAUSTED` status.

The limit is read from `pekko.grpc.server`:

`reference.conf`
:  @@snip [reference](/runtime/src/main/resources/reference.conf) { #server-defaults }

To raise it for every service in the actor system, override the setting in your `application.conf`:

```hocon
pekko.grpc.server {
  max-inbound-message-size = 8388608  # 8 MiB
}
```

To use a different limit for a single service, pass @apidoc[GrpcServerSettings] to the generated
handler's `partial` method:

Scala
:   ```scala
    val settings = GrpcServerSettings(system).withMaxInboundMessageSize(8 * 1024 * 1024)
    val handler = GreeterServiceHandler.partial(
      new GreeterServiceImpl(),
      settings = Some(settings))
    ```

Java
:   ```java
    GrpcServerSettings settings =
        GrpcServerSettings.create(system).withMaxInboundMessageSize(8 * 1024 * 1024);
    Function<HttpRequest, CompletionStage<HttpResponse>> handler =
        GreeterServiceHandlerFactory.partial(
            new GreeterServiceImpl(),
            GreeterService.name,
            SystemMaterializer.get(system).materializer(),
            GrpcExceptionHandler.defaultMapper(),
            settings,
            system);
    ```

@@@ note

The limit did not exist before 2.0.0, so a server that previously accepted messages larger than 4 MiB
will start rejecting them after upgrading. Raise `pekko.grpc.server.max-inbound-message-size` to keep
the old behaviour.

Handlers **generated before 2.0.0** call an entry point that has no access to the actor system's
configuration, so they fall back on the 4 MiB default and `pekko.grpc.server.max-inbound-message-size`
has no effect on them. Regenerate your sources against 2.0.0 to make the setting apply.

@@@

## Deadlines

A client can tell the server how long it is prepared to wait by sending the `grpc-timeout`
request header. Generated handlers honour it: when the deadline passes before the service has
replied, the call is completed with `DEADLINE_EXCEEDED` — the same status the client reports for
the same call. For a streamed response, the stream is ended with `DEADLINE_EXCEEDED` trailers once
the deadline passes, and the `Source` the service returned is cancelled.

Both clients send the header when a call has a deadline:

Scala
:   ```scala
    val settings = GrpcClientSettings.connectToServiceAt("localhost", 8080)
      .withDeadline(5.seconds)
    ```

@@@ note

A `Future` cannot be cancelled, so for a unary or client-streaming call the deadline bounds the
reply, not the work behind it: a service that has already started an expensive operation keeps
running it, and only its result is discarded. A streamed response is different, because its
`Source` is cancelled at the deadline.

@@@

A request that carries no `grpc-timeout`, or one whose value is malformed, is served without a
deadline. A malformed value is deliberately ignored rather than rejected: the timeout is a hint
from the peer, and refusing the request outright would be a worse outcome than serving it.

### Turning deadline enforcement off

Handlers before 2.0.0 ignored `grpc-timeout` and always ran a call to completion. To keep that
behaviour, for example for a service that relies on a streamed response running to its end, turn
enforcement off for every service in `application.conf`:

```
pekko.grpc.server.enforce-deadline = off
```

or for a single service by passing @apidoc[GrpcServerSettings] to the generated handler:

Scala
:   ```scala
    val settings = GrpcServerSettings(system).withEnforceDeadline(false)
    val handler = GreeterServiceHandler.partial(
      new GreeterServiceImpl(),
      settings = Some(settings))
    ```

Java
:   ```java
    GrpcServerSettings settings = GrpcServerSettings.create(system).withEnforceDeadline(false);
    Function<HttpRequest, CompletionStage<HttpResponse>> handler =
        GreeterServiceHandlerFactory.partial(
            new GreeterServiceImpl(),
            GreeterService.name,
            SystemMaterializer.get(system).materializer(),
            GrpcExceptionHandler.defaultMapper(),
            settings,
            system);
    ```

With enforcement off, the `grpc-timeout` header is ignored: a call that outlives the client's
deadline is not answered with `DEADLINE_EXCEEDED` and a streamed response is not cancelled. The
client still stops waiting at its own deadline.
