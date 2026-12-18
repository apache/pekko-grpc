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

# Release Notes (1.3.x)

## 1.3.0

Release notes for Apache Pekko gRPC 1.3.0. See [GitHub Milestone for 1.3.0](https://github.com/apache/pekko-grpc/milestone/10?closed=1) for a fuller list of changes.
This release also includes the changes that were planned for 1.2.1 ([GitHub Milestone for 1.2.1](https://github.com/apache/pekko-grpc/milestone/9?closed=1)), which was not released.

@@@ warning

Pekko gRPC 1.3.0 limits the size of inbound gRPC messages to 4 MiB by default, on both the client and the server.
Messages over the limit are rejected with `RESOURCE_EXHAUSTED`. If your services send or receive larger messages,
raise `pekko.grpc.server.max-inbound-message-size` on the server and `pekko.grpc.client."*".max-inbound-message-size`
(or `GrpcClientSettings.withMaxInboundMessageSize`) on the client. See the @ref:[server](../server/details.md) and
@ref:[client](../client/configuration.md) documentation.

The default gRPC-Web CORS settings no longer allow credentials while any origin is allowed. If your gRPC-Web clients
send cookies or HTTP authentication, restrict the allowed origins, or set
`pekko.grpc.server.grpc-web.allow-credentials-from-any-origin = true` to restore the behaviour of 1.2.x and earlier.
See @ref:[gRPC-Web](../server/grpc-web.md#cors-and-credentials).

@@@

### Security Hardening

* Limit the size of inbound messages, including the size of gzip-compressed messages after decompression, to protect clients and servers from memory exhaustion ([PR1012](https://github.com/apache/pekko-grpc/pull/1012), backport of [PR818](https://github.com/apache/pekko-grpc/pull/818) and [PR877](https://github.com/apache/pekko-grpc/pull/877))
    * The `Codec.uncompress` overloads that do not bound the decompressed size are deprecated
* Stop the default gRPC-Web CORS settings from allowing credentials from any origin, and add `pekko.grpc.server.grpc-web.allow-credentials-from-any-origin` to restore the old behaviour ([PR1019](https://github.com/apache/pekko-grpc/pull/1019), backport of [PR871](https://github.com/apache/pekko-grpc/pull/871))

### Changes

* Fix `Codecs.negotiate()` ignoring supported encodings when the `grpc-accept-encoding` header has whitespace after the commas, so most gRPC clients fell back to no compression ([PR851](https://github.com/apache/pekko-grpc/pull/851))
* Add tests that the pekko-http client backend verifies the server hostname against its TLS certificate ([PR859](https://github.com/apache/pekko-grpc/pull/859))
* Publish the sbt plugin in the legacy Maven style as well, so that it works with sbt versions older than 1.9.0 again ([PR543](https://github.com/apache/pekko-grpc/pull/543))
* Ship a complete LICENSE and NOTICE in the assembly jars ([PR866](https://github.com/apache/pekko-grpc/pull/866))
* Publish the scaladoc root as `apiURL`, so that downstream scaladoc links to Pekko gRPC classes resolve ([PR896](https://github.com/apache/pekko-grpc/pull/896), backport of [PR891](https://github.com/apache/pekko-grpc/pull/891))

### Dependency Changes

* grpc-java 1.86.0
* protobuf-java 3.25.9
* Scala 2.12.21, 2.13.18 and 3.3.7

Pekko gRPC 1.3.x is tested with Pekko Core and Pekko HTTP 1.1. The latest Pekko Core and Pekko HTTP 1.x releases are recommended,
but any 1.1 or later 1.x release of each is expected to work.
