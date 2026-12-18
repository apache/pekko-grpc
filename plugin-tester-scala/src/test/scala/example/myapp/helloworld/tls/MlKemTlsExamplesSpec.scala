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

package example.myapp.helloworld.tls

import javax.net.ssl.{ KeyManagerFactory, SSLContext, TrustManagerFactory }

import scala.collection.immutable
import scala.concurrent.{ ExecutionContext, Future }
import scala.concurrent.duration._

import com.typesafe.config.ConfigFactory
import example.myapp.helloworld.GreeterServiceImpl
import example.myapp.helloworld.grpc.{ GreeterServiceClient, GreeterServiceHandler, HelloRequest }
import io.grpc.netty.shaded.io.netty.handler.ssl.OpenSsl
import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.grpc.GrpcClientSettings
import pekko.http.scaladsl.{ ConnectionContext, Http, HttpsConnectionContext }
import org.junit.runner.RunWith
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Span }
import org.scalatest.wordspec.AnyWordSpecLike
import org.scalatestplus.junit.JUnitRunner

// The JUnit runner lets Gradle discover these suites, as for the other specs of this project.
@RunWith(classOf[JUnitRunner])
class MlKemTlsExamplesSpecNetty extends MlKemTlsExamplesSpec("netty")
@RunWith(classOf[JUnitRunner])
class MlKemTlsExamplesSpecPekkoHttp extends MlKemTlsExamplesSpec("pekko-http")

/**
 * Runs the ML-KEM examples of the documentation with a gRPC client of the given backend.
 *
 * Bouncy Castle does not report which group a connection negotiated, so the tests show that an ML-KEM key
 * exchange took place with a peer that accepts nothing else, and that the handshake fails where the two sides
 * have no group in common. Where a peer accepts both kinds of group, they only show that the handshake succeeds:
 * they are capability and fallback coverage, not proof of which group a provider selects.
 */
abstract class MlKemTlsExamplesSpec(backend: String)
    extends AnyWordSpecLike
    with Matchers
    with BeforeAndAfterAll
    with ScalaFutures {

  implicit val patience: PatienceConfig = PatienceConfig(10.seconds, Span(50, Millis))

  implicit val system: ActorSystem = ActorSystem(
    s"MlKemTlsExamplesSpec-$backend",
    ConfigFactory.parseString("pekko.http.server.enable-http2 = on").withFallback(ConfigFactory.load()))
  implicit val ec: ExecutionContext = system.dispatcher

  override def afterAll(): Unit = system.terminate().futureValue

  private val keyPassword = MlKemTestCertificates.password
  private val keyStore = MlKemTestCertificates.keyStore()
  private val trustStore = MlKemTestCertificates.trustStore()

  private val ClassicalGroups = List("x25519", "secp256r1")

  private val handler = GreeterServiceHandler(new GreeterServiceImpl())

  /** Binds the greeter service with the given TLS setup, and greets it with a client of the given settings. */
  private def sayHello(server: HttpsConnectionContext, host: String = "localhost")(
      client: GrpcClientSettings => GrpcClientSettings): Future[String] = {
    val binding = Http().newServerAt("localhost", 0).enableHttps(server).bind(handler).futureValue
    val greeter = GreeterServiceClient(
      client(GrpcClientSettings.connectToServiceAt(host, binding.localAddress.getPort).withBackend(backend)))
    val result = greeter.sayHello(HelloRequest("Alice")).map(_.message)
    result.onComplete { _ =>
      greeter.close()
      binding.unbind()
    }
    result
  }

  private val serverSslContext = BouncyCastleTls.sslContext(keyStore, keyPassword, null)
  private val clientSslContext = BouncyCastleTls.sslContext(null, null, trustStore)

  private def server(groups: immutable.Seq[String], tls13Only: Boolean = false): HttpsConnectionContext =
    BouncyCastleTls.httpsServer(serverSslContext, groups, tls13Only)

  private val preferringServer = server(BouncyCastleTls.PreferMlKemGroups)
  private val requiringServer = server(BouncyCastleTls.MlKemGroups, tls13Only = true)
  private val classicalServer = server(ClassicalGroups)

  /** A client that offers the given groups. */
  private def client(groups: immutable.Seq[String])(settings: GrpcClientSettings): GrpcClientSettings =
    settings.withSslContext(BouncyCastleTls.clientSslContext(clientSslContext, groups))

  /** A client that only connects over TLS 1.3 with an ML-KEM key exchange. */
  private def requiringClient(settings: GrpcClientSettings): GrpcClientSettings =
    client(BouncyCastleTls.MlKemGroups)(settings).withMinimumTlsVersion("TLSv1.3")

  /** A server of the JDK's own TLS provider that only speaks TLS 1.2. */
  private val jdkTls12Server: HttpsConnectionContext = {
    val keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    keyManagerFactory.init(keyStore, keyPassword)
    val context = SSLContext.getInstance("TLSv1.2")
    context.init(keyManagerFactory.getKeyManagers, null, null)
    ConnectionContext.httpsServer(() => {
      val engine = context.createSSLEngine()
      engine.setUseClientMode(false)
      engine.setEnabledProtocols(Array("TLSv1.2"))
      engine
    })
  }

  s"The Bouncy Castle example with a $backend client" should {
    "list the ML-KEM groups first when preferring them" in {
      BouncyCastleTls.PreferMlKemGroups.take(3) shouldEqual BouncyCastleTls.MlKemGroups
      BouncyCastleTls.MlKemGroups shouldEqual List("X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024")
    }

    "complete a call when the client requires ML-KEM" in {
      sayHello(preferringServer)(requiringClient).futureValue shouldEqual "Hello, Alice"
      sayHello(requiringServer)(requiringClient).futureValue shouldEqual "Hello, Alice"
    }

    // capability coverage: each ML-KEM group works on its own
    for (group <- BouncyCastleTls.MlKemGroups)
      s"complete a call when server and client only allow $group" in {
        sayHello(server(List(group)))(client(List(group))).futureValue shouldEqual "Hello, Alice"
      }

    "fail the call when the client only offers ML-KEM groups and the server does not accept one" in {
      sayHello(classicalServer)(client(BouncyCastleTls.MlKemGroups)).failed.futureValue
      sayHello(classicalServer)(requiringClient).failed.futureValue
    }

    "fail the call when the server only accepts ML-KEM groups and the client does not offer one" in {
      sayHello(server(BouncyCastleTls.MlKemGroups))(client(ClassicalGroups)).failed.futureValue
      sayHello(requiringServer)(client(ClassicalGroups)).failed.futureValue
    }

    "complete a call without ML-KEM when the preferring server meets a client that does not offer it" in {
      sayHello(preferringServer)(client(ClassicalGroups)).futureValue shouldEqual "Hello, Alice"
    }

    "offer ML-KEM with classical fallback when the client does not set the named groups" in {
      // the context of Bouncy Castle as it is, not wrapped by clientSslContext
      sayHello(requiringServer)(_.withSslContext(clientSslContext)).futureValue shouldEqual "Hello, Alice"
      sayHello(classicalServer)(_.withSslContext(clientSslContext)).futureValue shouldEqual "Hello, Alice"
    }

    "refuse a TLS 1.2 server when requiring ML-KEM" in {
      // the server accepts a client that offers ML-KEM with classical fallback
      sayHello(jdkTls12Server)(client(BouncyCastleTls.PreferMlKemGroups)).futureValue shouldEqual "Hello, Alice"
      sayHello(jdkTls12Server)(requiringClient).failed.futureValue
    }

    "verify the server's host name" in {
      // the certificate is issued for localhost only
      sayHello(requiringServer, host = "127.0.0.1")(requiringClient).failed.futureValue
    }

    "not register the Bouncy Castle providers with the JVM" in {
      java.security.Security.getProvider("BC") shouldBe null
      java.security.Security.getProvider("BCJSSE") shouldBe null
    }

    "show how to use it" in {
      // #bouncy-castle-server
      val serverSslContext: SSLContext = BouncyCastleTls.sslContext(keyStore, keyPassword, null)
      // lists the ML-KEM groups first and still accepts clients that do not support them
      val serverContext: HttpsConnectionContext =
        BouncyCastleTls.httpsServer(serverSslContext, BouncyCastleTls.PreferMlKemGroups, tls13Only = false)

      val binding: Future[Http.ServerBinding] =
        Http().newServerAt("localhost", 0).enableHttps(serverContext)
          .bind(GreeterServiceHandler(new GreeterServiceImpl()))
      // #bouncy-castle-server
      val port = binding.futureValue.localAddress.getPort

      // #bouncy-castle-client
      val clientSslContext: SSLContext = BouncyCastleTls.clientSslContext(
        BouncyCastleTls.sslContext(null, null, trustStore), BouncyCastleTls.MlKemGroups)
      // only connects over TLS 1.3 with an ML-KEM key exchange
      val settings: GrpcClientSettings = GrpcClientSettings.connectToServiceAt("localhost", port)
        .withSslContext(clientSslContext)
        .withMinimumTlsVersion("TLSv1.3")
      // #bouncy-castle-client
      val client = GreeterServiceClient(settings.withBackend(backend))
      try client.sayHello(HelloRequest("Alice")).futureValue.message shouldEqual "Hello, Alice"
      finally {
        client.close().futureValue
        binding.futureValue.unbind().futureValue
      }
    }
  }

  s"The Conscrypt example with a $backend client" should {
    val conscryptServer = ConnectionContext.httpsServer(ConscryptTls.sslContext(keyStore, keyPassword, null))
    def conscryptClient(settings: GrpcClientSettings): GrpcClientSettings =
      settings.withSslContext(ConscryptTls.sslContext(null, null, trustStore))

    "use an ML-KEM key exchange with a server that requires it" in {
      sayHello(requiringServer)(conscryptClient).futureValue shouldEqual "Hello, Alice"
    }

    "complete a call when the server does not accept ML-KEM" in {
      // Conscrypt offers ML-KEM and keeps its classical groups enabled as a fallback
      sayHello(classicalServer)(conscryptClient).futureValue shouldEqual "Hello, Alice"
    }

    "serve a Bouncy Castle client that requires ML-KEM" in {
      sayHello(conscryptServer)(requiringClient).futureValue shouldEqual "Hello, Alice"
    }

    "serve a client that does not offer ML-KEM" in {
      sayHello(conscryptServer)(client(ClassicalGroups)).futureValue shouldEqual "Hello, Alice"
    }

    "verify the server's host name" in {
      sayHello(conscryptServer, host = "127.0.0.1")(conscryptClient).failed.futureValue
    }

    "show how to use it" in {
      // #conscrypt-server
      val serverContext: HttpsConnectionContext =
        ConnectionContext.httpsServer(ConscryptTls.sslContext(keyStore, keyPassword, null))

      val binding: Future[Http.ServerBinding] =
        Http().newServerAt("localhost", 0).enableHttps(serverContext)
          .bind(GreeterServiceHandler(new GreeterServiceImpl()))
      // #conscrypt-server
      val port = binding.futureValue.localAddress.getPort

      // #conscrypt-client
      val settings: GrpcClientSettings = GrpcClientSettings.connectToServiceAt("localhost", port)
        .withSslContext(ConscryptTls.sslContext(null, null, trustStore))
      // #conscrypt-client
      val client = GreeterServiceClient(settings.withBackend(backend))
      try client.sayHello(HelloRequest("Alice")).futureValue.message shouldEqual "Hello, Alice"
      finally {
        client.close().futureValue
        binding.futureValue.unbind().futureValue
      }
    }
  }

  if (backend == "netty")
    "A netty client with its default TLS provider" should {
      "offer X25519MLKEM768 when it uses the bundled BoringSSL" in {
        // without tcnative for this platform the client falls back to the TLS provider of the JDK
        assume(OpenSsl.isAvailable, "the bundled BoringSSL is not available on this platform")
        val trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
        trustManagerFactory.init(trustStore)
        val trustManager = trustManagerFactory.getTrustManagers.head

        sayHello(server(List("X25519MLKEM768"), tls13Only = true))(
          _.withTrustManager(trustManager)).futureValue shouldEqual "Hello, Alice"
        // it offers ML-KEM with classical fallback and does not require it
        sayHello(classicalServer)(_.withTrustManager(trustManager)).futureValue shouldEqual "Hello, Alice"
      }
    }
}
