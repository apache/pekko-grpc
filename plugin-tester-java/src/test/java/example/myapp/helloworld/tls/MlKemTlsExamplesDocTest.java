/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package example.myapp.helloworld.tls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import example.myapp.helloworld.GreeterServiceImpl;
import example.myapp.helloworld.grpc.GreeterServiceClient;
import example.myapp.helloworld.grpc.GreeterServiceHandlerFactory;
import example.myapp.helloworld.grpc.HelloRequest;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.grpc.GrpcClientSettings;
import org.apache.pekko.http.javadsl.ConnectionContext;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.HttpsConnectionContext;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.stream.Materializer;
import org.apache.pekko.stream.SystemMaterializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Runs the Java ML-KEM examples of the documentation, with a gRPC client of each backend. The Scala
 * examples have the wider tests, in MlKemTlsExamplesSpec of plugin-tester-scala.
 */
public class MlKemTlsExamplesDocTest {
  private static final List<String> BACKENDS = List.of("netty", "pekko-http");
  private static final List<String> CLASSICAL_GROUPS = List.of("x25519", "secp256r1");

  private static ActorSystem system;
  private static Materializer materializer;
  private static char[] keyPassword;
  private static KeyStore keyStore;
  private static KeyStore trustStore;

  @BeforeAll
  public static void setUp() throws Exception {
    // HTTP/2 is enabled for the server in application.conf
    system = ActorSystem.create("MlKemTlsExamplesDocTest");
    materializer = SystemMaterializer.get(system).materializer();
    MlKemTestCertificates certificates = new MlKemTestCertificates();
    keyPassword = MlKemTestCertificates.PASSWORD;
    keyStore = certificates.keyStore();
    trustStore = certificates.trustStore();
  }

  @AfterAll
  public static void tearDown() throws Exception {
    system.terminate();
    system.getWhenTerminated().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  @Test
  public void useBouncyCastle() throws Exception {
    // #bouncy-castle-server
    SSLContext serverSslContext = BouncyCastleTls.sslContext(keyStore, keyPassword, null);
    // lists the ML-KEM groups first and still accepts clients that do not support them
    HttpsConnectionContext serverContext =
        BouncyCastleTls.httpsServer(serverSslContext, BouncyCastleTls.PREFER_ML_KEM_GROUPS, false);

    CompletionStage<ServerBinding> binding =
        Http.get(system)
            .newServerAt("localhost", 0)
            .enableHttps(serverContext)
            .bind(
                GreeterServiceHandlerFactory.create(new GreeterServiceImpl(materializer), system));
    // #bouncy-castle-server
    ServerBinding serverBinding = binding.toCompletableFuture().get(10, TimeUnit.SECONDS);
    int port = serverBinding.localAddress().getPort();
    try {
      // #bouncy-castle-client
      SSLContext clientSslContext =
          BouncyCastleTls.clientSslContext(
              BouncyCastleTls.sslContext(null, null, trustStore), BouncyCastleTls.ML_KEM_GROUPS);
      // only connects over TLS 1.3 with an ML-KEM key exchange
      GrpcClientSettings settings =
          GrpcClientSettings.connectToServiceAt("localhost", port, system)
              .withSslContext(clientSslContext)
              .withMinimumTlsVersion("TLSv1.3");
      // #bouncy-castle-client
      for (String backend : BACKENDS) {
        assertEquals("Hello, Alice", sayHello(settings.withBackend(backend)));
      }
    } finally {
      serverBinding.unbind();
    }
  }

  @Test
  public void useConscrypt() throws Exception {
    // #conscrypt-server
    HttpsConnectionContext serverContext =
        ConnectionContext.httpsServer(ConscryptTls.sslContext(keyStore, keyPassword, null));

    CompletionStage<ServerBinding> binding =
        Http.get(system)
            .newServerAt("localhost", 0)
            .enableHttps(serverContext)
            .bind(
                GreeterServiceHandlerFactory.create(new GreeterServiceImpl(materializer), system));
    // #conscrypt-server
    ServerBinding serverBinding = binding.toCompletableFuture().get(10, TimeUnit.SECONDS);
    int port = serverBinding.localAddress().getPort();
    try {
      // #conscrypt-client
      GrpcClientSettings settings =
          GrpcClientSettings.connectToServiceAt("localhost", port, system)
              .withSslContext(ConscryptTls.sslContext(null, null, trustStore));
      // #conscrypt-client
      for (String backend : BACKENDS) {
        assertEquals("Hello, Alice", sayHello(settings.withBackend(backend)));
      }
    } finally {
      serverBinding.unbind();
    }
  }

  @Test
  public void requiringClientNeedsAServerThatAcceptsMlKem() throws Exception {
    SSLContext clientSslContext =
        BouncyCastleTls.clientSslContext(
            BouncyCastleTls.sslContext(null, null, trustStore), BouncyCastleTls.ML_KEM_GROUPS);
    for (String backend : BACKENDS) {
      // a server that accepts nothing but ML-KEM over TLS 1.3
      assertEquals(
          "Hello, Alice",
          sayHello(
              bouncyCastleServer(BouncyCastleTls.ML_KEM_GROUPS, true),
              clientSslContext,
              "TLSv1.3",
              backend));
      assertThrows(
          ExecutionException.class,
          () ->
              sayHello(
                  bouncyCastleServer(CLASSICAL_GROUPS, false),
                  clientSslContext,
                  "TLSv1.3",
                  backend));
    }
  }

  @Test
  public void requiringServerNeedsAClientThatOffersMlKem() throws Exception {
    SSLContext bouncyCastle = BouncyCastleTls.sslContext(null, null, trustStore);
    SSLContext classicalOnly = BouncyCastleTls.clientSslContext(bouncyCastle, CLASSICAL_GROUPS);
    for (String backend : BACKENDS) {
      HttpsConnectionContext requiringServer =
          bouncyCastleServer(BouncyCastleTls.ML_KEM_GROUPS, true);
      assertThrows(
          ExecutionException.class, () -> sayHello(requiringServer, classicalOnly, null, backend));
      // Conscrypt, and Bouncy Castle without clientSslContext, offer ML-KEM by default
      assertEquals("Hello, Alice", sayHello(requiringServer, bouncyCastle, null, backend));
      assertEquals(
          "Hello, Alice",
          sayHello(
              requiringServer, ConscryptTls.sslContext(null, null, trustStore), null, backend));
    }
  }

  @Test
  public void clientsThatDoNotSetTheNamedGroupsFallBackToClassicalGroups() throws Exception {
    for (String backend : BACKENDS) {
      HttpsConnectionContext classicalServer = bouncyCastleServer(CLASSICAL_GROUPS, false);
      assertEquals(
          "Hello, Alice",
          sayHello(
              classicalServer, BouncyCastleTls.sslContext(null, null, trustStore), null, backend));
      assertEquals(
          "Hello, Alice",
          sayHello(
              classicalServer, ConscryptTls.sslContext(null, null, trustStore), null, backend));
    }
  }

  private static HttpsConnectionContext bouncyCastleServer(List<String> groups, boolean tls13Only)
      throws Exception {
    return BouncyCastleTls.httpsServer(
        BouncyCastleTls.sslContext(keyStore, keyPassword, null), groups, tls13Only);
  }

  /** Binds the greeter service with the given TLS setup, and greets it with the given client. */
  private static String sayHello(
      HttpsConnectionContext server,
      SSLContext clientSslContext,
      String minimumTlsVersion,
      String backend)
      throws Exception {
    ServerBinding binding =
        Http.get(system)
            .newServerAt("localhost", 0)
            .enableHttps(server)
            .bind(GreeterServiceHandlerFactory.create(new GreeterServiceImpl(materializer), system))
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
    try {
      GrpcClientSettings settings =
          GrpcClientSettings.connectToServiceAt(
                  "localhost", binding.localAddress().getPort(), system)
              .withSslContext(clientSslContext)
              .withBackend(backend);
      return sayHello(
          minimumTlsVersion == null ? settings : settings.withMinimumTlsVersion(minimumTlsVersion));
    } finally {
      binding.unbind();
    }
  }

  private static String sayHello(GrpcClientSettings settings) throws Exception {
    GreeterServiceClient client = GreeterServiceClient.create(settings, system);
    try {
      return client
          .sayHello(HelloRequest.newBuilder().setName("Alice").build())
          .toCompletableFuture()
          .get(10, TimeUnit.SECONDS)
          .getMessage();
    } finally {
      client.close();
    }
  }
}
