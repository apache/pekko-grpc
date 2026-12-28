<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Details

## Client Lifecycle

Instances of the generated client may be long-lived and can be used concurrently.
You can keep the client running until your system terminates, or close it earlier. To
avoid leaking in the latter case, you should call `.close()` on the client.

When the connection breaks, the client will try reconnecting to the server automatically.  On each reconnection 
attempt, If a connection the `ServiceDiscovery` will be used and a new host may be found.

When using client-side @ref[load balancing](details.md#load-balancing) the reconnection loop will run indefinitely.

When using a direct client (not load balanced) when the connection breaks you can set up a maximum number 
of reconnection attempts.  If that limit is reached, the client will shutdown.  The default number of attempts to 
reconnect is infinite and configurable via `GrpcClientSettings`'s `connectionAttempts`.

The client offers a method `closed()` that returns a @scala[`Future`]@java[`CompletionStage`] 
that will complete once the client is explicitly closed after invoking `close()`.  The returned @scala[`Future`]@java[`CompletionStage`]
will complete with a failure when the maximum number of `connectionAttempts` (which causes a shutdown).

## Shared Channels

By default, each instance of a generated client creates a separate HTTP connection to the server. If the server
supports multiple services, you may want to allow multiple generated clients to share a single connection.

To do this, create a @apidoc[GrpcChannel] by passing @apidoc[GrpcClientSettings] to the apply method. You can then
use the GrpcChannel instance to create multiple generated clients; each client will use the provided channel to 
communicate with the server.

When using a shared channel, the client lifecycle changes slightly. Like the generated client, `GrpcChannel` offers 
`close` and `closed` methods; these can be used to explicitly close the connection to the server and detect when the
connection has been closed or shutdown due to errors, respectively. When you are done communicating with the server,
you should call `close` on the channel, rather than the individual clients. Calling `close` on a generated client 
that was created with a shared channel will throw a @apidoc[GrpcClientCloseException].

## Rediscovery after a lost connection

The service is looked up through @extref[Pekko Discovery](pekko:discovery/index.html) when the client
first connects, and again each time it has to replace a connection that failed or was closed. Since 2.1.0,
those later lookups ask the discovery method to bypass its cache (`Lookup.withDiscardCache`), as a cached
answer may be what led to the lost connection. DNS discovery honours this and queries the DNS server again
instead of answering from its cache until the records expire; other discovery methods may ignore it.
Expect a DNS query for every reconnect attempt where earlier versions served cached records.

## Load balancing

When multiple endpoints are discovered for a gRPC client, currently one is
selected and used for all outgoing calls.

This approach, while naïve, in fact works well in many cases: when there
are multiple nodes available to handle requests, a server-side load balancer
is better-positioned to make decisions than any single client, as it can
take into account information from multiple clients, and sometimes even
lifecycle information (e.g. not forward requests to nodes that are scheduled
to shut down).

Client-side load balancing is desirable when you are using the default
`static` or the `grpc-dns` discovery mechanism. You can set the
`load-balancing-policy` client configuration option to `round_robin` to enable
the round_robin client-side load balancing strategy provided by grpc-java.

With client-side load balancing, the endpoints are discovered when the client starts and again when
a connection fails. Endpoints that are added later are not noticed while the known ones keep working.
To pick those up, set `service-discovery.refresh-interval` to a duration (or use
`GrpcClientSettings.withDiscoveryRefreshInterval`), which makes the client look the service up again at
that interval. These periodic lookups ask the discovery method to bypass its cache, which DNS discovery
honours. A periodic lookup that fails or finds no endpoints is ignored: the client keeps the endpoints it
knows, and only looks for others when its connections to those fail.
The setting is off by default and is only effective for the netty backend.

Note that load balancing is marked as [experimental](https://github.com/grpc/grpc-java/issues/1771) in grpc-java.

Client-side load balancing for other discovery mechanisms is
[not yet supported](https://github.com/akka/akka-grpc/issues/809).

## Request Metadata

Default request metadata, for example for authentication, can be provided through the
@apidoc[GrpcClientSettings] passed to the client when it is created, it will be the base metadata used for each request.

In some cases you will want to provide specific metadata to a single request, this can be done through the "lifted"
client API, each method of the service has an empty parameter list version (`.sayHello()`) on the client returning a @apidoc[SingleResponseRequestBuilder] or @apidoc[StreamResponseRequestBuilder].

@scala[An RPC named `Close` normally generates `closeMethod`, leaving `close()` available to close the client.
If the service also declares `CloseMethod`, use ``client.`closeMethod-rpc-Close`()`` and ``client.`closeMethod-rpc-CloseMethod`()`` for the two request builders.
Methods that take a request keep the overloaded name `closeMethod` when their parameter types differ after JVM erasure; otherwise they use the same aliases as the builders.
When an added RPC makes a signature ambiguous, update calls to that signature after regenerating the code. Adding `CloseMethod2` does not change either alias. The RPC names on the wire are unchanged.]

After adding the required metadata the request is done by calling `invoke` with the request parameters.

Notice: method `addHeader` return a new object, you should use it like `String` or use it in the chain structure.

Scala
:  @@snip [GreeterClient.scala](/plugin-tester-scala/src/main/scala/example/myapp/helloworld/LiftedGreeterClient.scala) { #with-metadata }

Java
:  @@snip [GreeterClient.java](/plugin-tester-java/src/main/java/example/myapp/helloworld/LiftedGreeterClient.java) { #with-metadata }

## Deadlines

A default deadline for every call can be set with `withDeadline` on the @apidoc[GrpcClientSettings]
(or the `deadline` setting in the client configuration).

A deadline for a single call can be set with `setDeadline` on the request builder of the "lifted" client API.
It replaces the deadline of the client settings for that call, and is counted from when the call is invoked.
A call that does not complete in time fails with a `StatusRuntimeException` with status `DEADLINE_EXCEEDED`.
`Duration.Inf` (Scala) or `null` (Java) means no deadline for the call.

Scala
:  @@snip [PerCallDeadlineSpec.scala](/interop-tests/src/test/scala/org/apache/pekko/grpc/scaladsl/PerCallDeadlineSpec.scala) { #per-call-deadline }

Java
:  @@snip [PerCallDeadlineTest.java](/interop-tests/src/test/java/example/myapp/helloworld/grpc/PerCallDeadlineTest.java) { #per-call-deadline }

## Rich error model

Beyond status codes you can also use the [Rich error model](https://grpc.io/docs/guides/error/#richer-error-model). Currently there is no particular support for consuming such error objects (such as the ones based on the [common protobuf](https://google.aip.dev/193), but you can obtain them 'manually'.

Extract the `StatusRuntimeException` and parse the Rich error model to access `code`, `message` and `details`. Then find the details you are looking for based on their `typeUrl` and unpack them:

Scala
:  @@snip [GreeterClient.scala](/interop-tests/src/test/scala/org/apache/pekko/grpc/scaladsl/RichErrorModelSpec.scala) { #client_request }

Java
:  @@snip[RichErrorModelSpec](/interop-tests/src/test/java/example/myapp/helloworld/grpc/RichErrorModelTest.java) { #client_request }

Please look @ref[here](../server/details.md) how to create errors with such details on the server side.
