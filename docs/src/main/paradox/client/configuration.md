<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Configuration

A gRPC client is configured with a @apidoc[GrpcClientSettings] instance. There are a number of ways of creating one and the API
docs are the best reference. An `ActorSystem` is always required as it is used for default configuration and service discovery.

## By Code

The simplest way to create a client is to provide a static host and port.

Scala
:  @@snip [GrpcClientSettingsCompileOnly](/runtime/src/test/scala/docs/org/apache/pekko/grpc/client/GrpcClientSettingsCompileOnly.scala) { #simple }

Java
:  @@snip [GrpcClientSettingsCompileOnly](/runtime/src/test/java/jdocs/org/apache/pekko/grpc/client/GrpcClientSettingsCompileOnly.java) { #simple }

Further settings can be added via the `with` methods

Scala
:  @@snip [GrpcClientSettingsCompileOnly](/runtime/src/test/scala/docs/org/apache/pekko/grpc/client/GrpcClientSettingsCompileOnly.scala) { #simple-programmatic }

Java
:  @@snip [GrpcClientSettingsCompileOnly](/runtime/src/test/java/jdocs/org/apache/pekko/grpc/client/GrpcClientSettingsCompileOnly.java) { #simple-programmatic }

## By Configuration

Instead a client can be defined in configuration. All client configurations need to be under `pekko.grpc.client`

Scala
:  @@snip [GrpcClientSettingsSpec](/runtime/src/test/scala/org/apache/pekko/grpc/GrpcClientSettingsSpec.scala) { #client-config }

Java
:  @@snip [GrpcClientSettingsSpec](/runtime/src/test/scala/org/apache/pekko/grpc/GrpcClientSettingsSpec.scala) { #client-config }

Clients defined in configuration pick up defaults from `reference.conf`:

`reference.conf`
:  @@snip [reference](/runtime/src/main/resources/reference.conf) { #defaults }

## TLS hostname verification

When TLS is enabled the client verifies that the server's certificate matches the hostname it
connected to (RFC 2818), so a certificate that is otherwise valid and trusted is still rejected if
it was issued for a different host. This is controlled by `verify-hostname`, which defaults to
`true`:

```hocon
pekko.grpc.client."*" {
  verify-hostname = true
}
```

or programmatically:

Scala
:   ```scala
    val settings = GrpcClientSettings.connectToServiceAt("localhost", 8080)
      .withVerifyHostname(true)
    ```

Java
:   ```java
    GrpcClientSettings settings = GrpcClientSettings.connectToServiceAt("localhost", 8080, system)
        .withVerifyHostname(true);
    ```

The hostname that is checked is the authority the client connects to — that is
`override-authority` when it is set, otherwise the service name — not the address that service
discovery resolved to. This matches how gRPC treats an overridden authority, and it is what lets a
client reach a server by IP while still verifying the certificate it expects.

@@@ warning

Setting `verify-hostname = false` accepts any trusted certificate regardless of which host it was
issued for, which removes the protection against a man-in-the-middle that holds any certificate
your trust store accepts. It exists for testing against certificates that do not carry a matching
name, and should not be used in production. The client logs a warning on every channel it creates
while it is disabled.

The setting only applies to the `pekko-http` backend. The `netty` backend always verifies the
hostname and offers no switch to turn it off, so setting `verify-hostname = false` there has no
effect and is logged as a warning.

@@@

## Minimum TLS version

By default the client negotiates whichever TLS versions the JDK enables, which on a supported JDK
is TLSv1.2 and above. To require a higher floor, set `minimum-tls-version`. The accepted values are
`TLSv1.2` and `TLSv1.3`; any other value is rejected when the settings are created.
The setting only narrows the versions the JDK enables: it never re-enables a version the JDK has
disabled, for example through `jdk.tls.client.protocols` or `jdk.tls.disabledAlgorithms`.

```hocon
pekko.grpc.client."*" {
  minimum-tls-version = "TLSv1.3"
}
```

or programmatically:

Scala
:   ```scala
    val settings = GrpcClientSettings.connectToServiceAt("localhost", 8080)
      .withMinimumTlsVersion("TLSv1.3")
    ```

Java
:   ```java
    GrpcClientSettings settings = GrpcClientSettings.connectToServiceAt("localhost", 8080, system)
        .withMinimumTlsVersion("TLSv1.3");
    ```

The setting applies to both the `netty` and the `pekko-http` backend, including when you supply your
own `SSLContext` with `withSslContext`.

To set a floor for every TLS client in the JVM rather than per gRPC client, the JDK's
`jdk.tls.client.protocols` system property (for example `-Djdk.tls.client.protocols=TLSv1.3`) does
that. It only applies to the JDK's own TLS implementation, so it is ignored when the `netty` backend
uses the OpenSSL provider (`ssl-provider = "openssl"`).

## ML-KEM key exchange

Whether a client can use a hybrid ML-KEM key exchange depends on its backend and on the TLS implementation of your
Java runtime. See @ref[ML-KEM key exchange](../ml-kem.md) for what each backend does by default, and for how to
prefer or require ML-KEM with the `SSLContext` of another JSSE provider.

## Maximum inbound message size

Inbound gRPC messages are limited to 4 MiB by default, matching the grpc-java default; larger messages
are rejected with `RESOURCE_EXHAUSTED`. The limit applies to both the `netty` and the `pekko-http`
backend, and covers the decompressed size, so a compressed response that inflates past the limit is
rejected while it is being decompressed.

Set it in configuration:

```hocon
pekko.grpc.client."*" {
  max-inbound-message-size = 8388608  # 8 MiB
}
```

or programmatically:

Scala
:   ```scala
    val settings = GrpcClientSettings.connectToServiceAt("localhost", 8080)
      .withMaxInboundMessageSize(8 * 1024 * 1024)
    ```

Java
:   ```java
    GrpcClientSettings settings = GrpcClientSettings.connectToServiceAt("localhost", 8080, system)
        .withMaxInboundMessageSize(8 * 1024 * 1024);
    ```

## Request compression

By default the client does not compress requests: a client can't know which message encodings a server
supports, so it should only compress requests to servers known to support the encoding. The `gzip` and
`deflate` encodings are supported, with both the `netty` and the `pekko-http` backend.

Set it in configuration:

```hocon
pekko.grpc.client."*" {
  compression = "gzip"
}
```

or programmatically:

Scala
:   ```scala
    val settings = GrpcClientSettings.connectToServiceAt("localhost", 8080)
      .withCompression("gzip")
    ```

Java
:   ```java
    GrpcClientSettings settings = GrpcClientSettings.connectToServiceAt("localhost", 8080, system)
        .withCompression("gzip");
    ```

Responses are decompressed whichever encoding the server chooses from the ones the client accepts.

## Using Pekko Discovery for Endpoint Discovery

The examples above all use a hard coded host and port for the location of the gRPC service which is the default if you do not configure a `service-discovery-mechanism`.
Alternatively @extref[Pekko Discovery](pekko:discovery/index.html) can be used.
This allows a gRPC client to switch between discovering services via DNS, config, Kubernetes and Consul and others by just changing
the configuration (see [Discovery methods in Pekko Management](https://pekko.apache.org/docs/pekko-management/current/discovery/index.html)).

To see how to config a particular service discovery mechanism see the @extref[Pekko Discovery docs](pekko:discovery/index.html).
Once it is configured a service discovery mechanism name can either be passed into settings or put in the client's configuration.

Scala
:  @@snip [GrpcClientSettingsSpec](/runtime/src/test/scala/org/apache/pekko/grpc/GrpcClientSettingsSpec.scala) { #config-service-discovery }

Java
:  @@snip [GrpcClientSettingsSpec](/runtime/src/test/scala/org/apache/pekko/grpc/GrpcClientSettingsSpec.scala) { #config-service-discovery }

The above example configures the client `project.WithConfigServiceDiscovery` to use `config` based service discovery.

Then to create the `GrpcClientSettings`:

Scala
:  @@snip [GrpcClientSettingsSpec](/runtime/src/test/scala/org/apache/pekko/grpc/GrpcClientSettingsSpec.scala) { #sd-settings }

Java
:  @@snip [GrpcClientSettingsCompileOnly](/runtime/src/test/java/jdocs/org/apache/pekko/grpc/client/GrpcClientSettingsCompileOnly.java) { #sd-settings }

Alternatively if a default instance is available (configured by `pekko.discovery.method`) in your system it can be use like this:

Scala
:  @@snip [GrpcClientSettingsCompileOnly](/runtime/src/test/scala/docs/org/apache/pekko/grpc/client/GrpcClientSettingsCompileOnly.scala) { #provide-sd }

Java
:  @@snip [GrpcClientSettingsCompileOnly](/runtime/src/test/java/jdocs/org/apache/pekko/grpc/client/GrpcClientSettingsCompileOnly.java) { #provide-sd }

 
Currently service discovery is only queried on creation of the client. A client can be automatically re-created, and go via service discovery again,
 if a connection can't be established, see the lifecycle section.
 
## Debug logging

To enable fine grained debug running the following logging configuration can be used.

Put this in a file `grpc-debug-logging.properties`:

```
handlers=java.util.logging.ConsoleHandler
io.grpc.netty.level=FINE
java.util.logging.ConsoleHandler.level=FINE
java.util.logging.ConsoleHandler.formatter=java.util.logging.SimpleFormatter
```

Run with `-Djava.util.logging.config.file=/path/to/grpc-debug-logging.properties`.
