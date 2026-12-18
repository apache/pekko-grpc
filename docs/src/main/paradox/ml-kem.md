<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  contributor license agreements. See the NOTICE file distributed with
  this work for additional information regarding copyright ownership.
  The ASF licenses this file to You under the Apache License, Version 2.0
  (the "License"); you may not use this file except in compliance with
  the License. You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
-->

# ML-KEM key exchange

A hybrid ML-KEM key exchange for TLS 1.3 ([RFC 10024](https://www.rfc-editor.org/rfc/rfc10024.html)), such as
`X25519MLKEM768`, protects recorded traffic against being decrypted later by a quantum computer.

Whether you need to do anything depends on the TLS implementation that a server or a client uses:

 * A **server** is bound with Apache Pekko HTTP and uses the TLS implementation (the JSSE provider) of your Java
   runtime.
 * A client with the **`pekko-http` backend** uses the JSSE provider of your Java runtime as well.
 * A client with the **`netty` backend**, which is the default, uses the BoringSSL library that is bundled with
   `grpc-netty-shaded` on the platforms it is available for, and the JSSE provider of your Java runtime otherwise.
   The BoringSSL bundled with gRPC $grpc.version$ offers `X25519MLKEM768` first, together with classical groups.
   The server chooses the group, so the connection uses an ML-KEM key exchange when the server selects it, and a
   classical key exchange otherwise. The client does not require ML-KEM: a server without it is still connected to.
   This does not apply once you set an `SSLContext` or `ssl-provider = "jdk"`, which make the `netty` backend use a
   JSSE provider.

Whether the JSSE provider of your Java runtime supports the hybrid groups depends on the vendor and the build, not
only on the major version. JDK 27 supports them and prefers `X25519MLKEM768` by default
([JEP 527](https://openjdk.org/jeps/527)), and some vendors have backported the support to update releases of earlier
JDKs. Check the release notes of the build you run. Apache Pekko gRPC itself only requires Java 17 and does not
depend on this support.

If your runtime does not support the hybrid groups, you can use another, compatible JSSE provider. Apache Pekko gRPC
takes an `SSLContext`, so this needs no additional module. Being able to pass a provider's `SSLContext` does not make
every provider work, though. The provider has to:

 * support the hybrid groups over TLS 1.3, and
 * negotiate `h2` with ALPN, which gRPC over TLS needs for HTTP/2
   ([RFC 9113, section 3.2](https://www.rfc-editor.org/rfc/rfc9113.html#section-3.2)).

The examples below for [Bouncy Castle](#bouncy-castle) and [Conscrypt](#conscrypt) are complete and can be copied
into your project. They are run as tests in the Apache Pekko gRPC build, with the versions of the libraries named
below, for the server and for clients of both backends. Other providers, or other versions of these, may also work,
but they are not tested.

Only the key exchange changes with these examples. Certificates and their signatures are the ones in your key store.

## Bouncy Castle

[Bouncy Castle](https://www.bouncycastle.org/) has a TLS implementation (BCJSSE) that is written in Java and supports
the hybrid groups `X25519MLKEM768`, `SecP256r1MLKEM768` and `SecP384r1MLKEM1024`. Add its TLS and provider artifacts to
your project. The examples are tested with version $bouncycastle.version$:

@@dependency [sbt,Gradle,Maven] {
  group="org.bouncycastle"
  artifact="bctls-jdk18on"
  version="$bouncycastle.version$"
  group2="org.bouncycastle"
  artifact2="bcprov-jdk18on"
  version2="$bouncycastle.version$"
}

Copy this @scala[object]@java[class] into your project:

Scala
:  @@snip [BouncyCastleTls.scala](/plugin-tester-scala/src/test/scala/example/myapp/helloworld/tls/BouncyCastleTls.scala) { #bouncy-castle }

Java
:  @@snip [BouncyCastleTls.java](/plugin-tester-java/src/test/java/example/myapp/helloworld/tls/BouncyCastleTls.java) { #bouncy-castle }

### Server

Bind the service with the @apidoc[HttpsConnectionContext] that `httpsServer` creates:

Scala
:  @@snip [MlKemTlsExamplesSpec.scala](/plugin-tester-scala/src/test/scala/example/myapp/helloworld/tls/MlKemTlsExamplesSpec.scala) { #bouncy-castle-server }

Java
:  @@snip [MlKemTlsExamplesDocTest.java](/plugin-tester-java/src/test/java/example/myapp/helloworld/tls/MlKemTlsExamplesDocTest.java) { #bouncy-castle-server }

### Client

A gRPC client is given an `SSLContext` with @apidoc[GrpcClientSettings] and creates the TLS engines itself, so there
is no place to configure each engine. The `clientSslContext` method of the example therefore wraps the `SSLContext`
of Bouncy Castle in one that sets the named groups on every engine it creates. Pass the result to `withSslContext`.
This works the same way for the `netty` and the `pekko-http` backend:

Scala
:  @@snip [MlKemTlsExamplesSpec.scala](/plugin-tester-scala/src/test/scala/example/myapp/helloworld/tls/MlKemTlsExamplesSpec.scala) { #bouncy-castle-client }

Java
:  @@snip [MlKemTlsExamplesDocTest.java](/plugin-tester-java/src/test/java/example/myapp/helloworld/tls/MlKemTlsExamplesDocTest.java) { #bouncy-castle-client }

### Choosing the named groups

The list of named groups and the TLS version give you two policies:

 * **Prefer ML-KEM, with classical fallback.** The ML-KEM groups are listed first and the classical groups stay
   enabled. A peer without ML-KEM, or one that only supports TLS 1.2, can still connect and then uses a classical key
   exchange. This expresses a preference, not a guarantee: the server chooses the group, and a peer that supports both
   kinds can select a classical one (see the order of the list below). For the server this is
   @scala[`PreferMlKemGroups`]@java[`PREFER_ML_KEM_GROUPS`] with `tls13Only` off. For the client, pass the same list
   to `clientSslContext`, or use the `SSLContext` of Bouncy Castle as it is: its default groups include the ML-KEM
   ones.
 * **Require ML-KEM.** The handshake with any peer that does not support TLS 1.3 with one of the ML-KEM groups fails.
   Only this policy guarantees an ML-KEM key exchange.
   For the server this is @scala[`MlKemGroups`]@java[`ML_KEM_GROUPS`] with `tls13Only` on. For the client, pass the
   same list to `clientSslContext` and set @ref[`withMinimumTlsVersion("TLSv1.3")`](client/configuration.md#minimum-tls-version),
   as the client example above does.

The order of the list matters, and it works differently on the two sides:

 * The server decides which group is used. By default, Bouncy Castle selects the first group of the *client's* list
   that the server also accepts, so a server that merely lists the ML-KEM groups first does not prefer them. The
   example server calls `setUseNamedGroupsOrder(true)`, which makes it select the first group of *its own* list that
   the client supports. Keep this call if the order of your list is meant as a preference.
 * The client offers its groups in the order of the list, and the server chooses. A client cannot force a group other
   than by offering nothing else.

A list of named groups is not a statement about the TLS version. The hybrid groups are only defined for TLS 1.3, and
a TLS 1.2 connection never uses them. Restrict the TLS version as well when you want to require ML-KEM.

### Things to be aware of with Bouncy Castle

 * Create the key managers with the `KeyManagerFactory` of Bouncy Castle, as the example does. With an `SSLContext`
   of Bouncy Castle and key managers of the JDK's own TLS provider, handshakes work for RSA keys and fail for EC keys.
 * By default, Bouncy Castle only matches a host name against the subject alternative names of a certificate, in line
   with [RFC 9525](https://www.rfc-editor.org/rfc/rfc9525.html). A certificate that only carries the host name in its
   common name is rejected by the client. Bouncy Castle documents a system property that restores the legacy
   behaviour; the example does not set or override it.
 * Both client backends verify the host name of the server with an `SSLContext` set this way, unless you switch that
   off for the `pekko-http` backend with @ref[`verify-hostname`](client/configuration.md#tls-hostname-verification).
 * An `SSLContext` cannot be combined with a trust manager set on @apidoc[GrpcClientSettings], or with an
   `ssl-provider` other than `jdk`. The certificates to trust are part of the `SSLContext`.
 * The example does not register the Bouncy Castle providers with `java.security.Security`, so the rest of the
   process keeps using the providers of the JDK. The Bouncy Castle providers still read the system and security
   properties that Bouncy Castle documents, such as `jdk.tls.namedGroups`, so their policy is not independent of the
   configuration of the process.
 * Bouncy Castle does not report which group a connection negotiated. To check your deployment, connect with a
   client that only offers the group you expect, or to a server that only accepts it.

## Conscrypt

[Conscrypt](https://github.com/google/conscrypt) is a JSSE provider backed by the native BoringSSL library, and an
alternative when performance matters. Recent versions offer `X25519MLKEM768` by default, listed before the classical
groups, which stay enabled. The examples are tested with version $conscrypt.version$:

@@dependency [sbt,Gradle,Maven] {
  group="org.conscrypt"
  artifact="conscrypt-openjdk-uber"
  version="$conscrypt.version$"
}

Copy this @scala[object]@java[class] into your project:

Scala
:  @@snip [ConscryptTls.scala](/plugin-tester-scala/src/test/scala/example/myapp/helloworld/tls/ConscryptTls.scala) { #conscrypt }

Java
:  @@snip [ConscryptTls.java](/plugin-tester-java/src/test/java/example/myapp/helloworld/tls/ConscryptTls.java) { #conscrypt }

Bind the service with an @apidoc[HttpsConnectionContext] of its `SSLContext`:

Scala
:  @@snip [MlKemTlsExamplesSpec.scala](/plugin-tester-scala/src/test/scala/example/myapp/helloworld/tls/MlKemTlsExamplesSpec.scala) { #conscrypt-server }

Java
:  @@snip [MlKemTlsExamplesDocTest.java](/plugin-tester-java/src/test/java/example/myapp/helloworld/tls/MlKemTlsExamplesDocTest.java) { #conscrypt-server }

and pass its `SSLContext` to the client, for either backend:

Scala
:  @@snip [MlKemTlsExamplesSpec.scala](/plugin-tester-scala/src/test/scala/example/myapp/helloworld/tls/MlKemTlsExamplesSpec.scala) { #conscrypt-client }

Java
:  @@snip [MlKemTlsExamplesDocTest.java](/plugin-tester-java/src/test/java/example/myapp/helloworld/tls/MlKemTlsExamplesDocTest.java) { #conscrypt-client }

### Things to be aware of with Conscrypt

 * Create the trust managers with the `TrustManagerFactory` of Conscrypt, as the example does. With the trust
   managers of the JDK's own provider, TLS 1.3 handshakes fail.
 * Like Bouncy Castle, Conscrypt only matches a host name against the subject alternative names of a certificate.
 * This example offers ML-KEM with classical fallback and does not require it: a peer that only offers classical
   groups still connects.
   To change the named groups of an `SSLEngine`, Conscrypt relies on `SSLParameters.setNamedGroups`, which needs
   JDK 20 or later. On older JDKs you get the default groups of Conscrypt and cannot refuse peers without ML-KEM.
 * `conscrypt-openjdk-uber` contains native code for several platforms. See the Conscrypt documentation for the
   artifacts of single platforms and for the JVM options that native code needs on recent JDKs.
