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

// #bouncy-castle
import java.security.{ KeyStore, Provider, SecureRandom }
import javax.net.ssl.{
  KeyManager,
  KeyManagerFactory,
  SSLContext,
  SSLContextSpi,
  SSLEngine,
  SSLParameters,
  SSLServerSocketFactory,
  SSLSessionContext,
  SSLSocketFactory,
  TrustManager,
  TrustManagerFactory
}

import scala.collection.immutable

import org.apache.pekko.http.scaladsl.{ ConnectionContext, HttpsConnectionContext }

import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.jsse.BCSSLEngine
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider

/**
 * TLS with the Bouncy Castle provider (BCJSSE), for a hybrid ML-KEM key exchange.
 */
object BouncyCastleTls {

  /** The hybrid ML-KEM groups for TLS 1.3. */
  val MlKemGroups: immutable.Seq[String] =
    List("X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024")

  /** The ML-KEM groups, then classical groups for peers that do not support ML-KEM. */
  val PreferMlKemGroups: immutable.Seq[String] =
    MlKemGroups ++ List("x25519", "secp256r1", "secp384r1")

  // The providers are passed to the factories below, they are not registered with java.security.Security.
  private val provider: Provider = new BouncyCastleJsseProvider(new BouncyCastleProvider)

  /**
   * @param keyStore the key and certificate chain to present, or null to present none (usual for a client)
   * @param trustStore the certificates to trust, or null to use the default trust store of the JDK
   */
  def sslContext(keyStore: KeyStore, keyPassword: Array[Char], trustStore: KeyStore): SSLContext = {
    // Use the key managers of Bouncy Castle: with those of the JDK's provider, handshakes fail for EC keys.
    val keyManagers: Array[KeyManager] =
      if (keyStore eq null) null
      else {
        val factory = KeyManagerFactory.getInstance("PKIX", provider)
        factory.init(keyStore, keyPassword)
        factory.getKeyManagers
      }
    val trustManagerFactory = TrustManagerFactory.getInstance("PKIX", provider)
    trustManagerFactory.init(trustStore)

    val context = SSLContext.getInstance("TLS", provider)
    context.init(keyManagers, trustManagerFactory.getTrustManagers, null)
    context
  }

  /**
   * For the server: pass the result to `Http().newServerAt(...).enableHttps`.
   *
   * @param namedGroups the key exchange groups to accept, in the server's order of preference
   * @param tls13Only whether to refuse TLS 1.2, which cannot use the ML-KEM groups
   */
  def httpsServer(
      sslContext: SSLContext, namedGroups: immutable.Seq[String], tls13Only: Boolean): HttpsConnectionContext =
    ConnectionContext.httpsServer(() => {
      val engine = sslContext.createSSLEngine()
      engine.setUseClientMode(false)
      if (tls13Only) engine.setEnabledProtocols(Array("TLSv1.3"))
      // select the group by the order of namedGroups, by default Bouncy Castle follows the client's order
      configure(engine, namedGroups, useNamedGroupsOrder = true)
    })

  /**
   * For the client: pass the result to `GrpcClientSettings.withSslContext`. A gRPC client takes an
   * `SSLContext` and creates the engines itself, so the named groups are set by a context that wraps
   * the one of Bouncy Castle.
   *
   * @param namedGroups the key exchange groups to offer, in order of preference
   */
  def clientSslContext(sslContext: SSLContext, namedGroups: immutable.Seq[String]): SSLContext =
    new SSLContext(
      new SSLContextSpi {
        override def engineCreateSSLEngine(): SSLEngine =
          configure(sslContext.createSSLEngine(), namedGroups, useNamedGroupsOrder = false)
        override def engineCreateSSLEngine(host: String, port: Int): SSLEngine =
          configure(sslContext.createSSLEngine(host, port), namedGroups, useNamedGroupsOrder = false)

        // everything else is left to the context of Bouncy Castle
        override def engineInit(
            keyManagers: Array[KeyManager], trustManagers: Array[TrustManager], random: SecureRandom): Unit =
          sslContext.init(keyManagers, trustManagers, random)
        override def engineGetSocketFactory(): SSLSocketFactory = sslContext.getSocketFactory
        override def engineGetServerSocketFactory(): SSLServerSocketFactory = sslContext.getServerSocketFactory
        override def engineGetServerSessionContext(): SSLSessionContext = sslContext.getServerSessionContext
        override def engineGetClientSessionContext(): SSLSessionContext = sslContext.getClientSessionContext
        override def engineGetDefaultSSLParameters(): SSLParameters = sslContext.getDefaultSSLParameters
        override def engineGetSupportedSSLParameters(): SSLParameters = sslContext.getSupportedSSLParameters
      }, sslContext.getProvider, sslContext.getProtocol) {}

  private def configure(
      engine: SSLEngine, namedGroups: immutable.Seq[String], useNamedGroupsOrder: Boolean): SSLEngine = {
    val bcEngine = engine.asInstanceOf[BCSSLEngine]
    val params = bcEngine.getParameters
    params.setNamedGroups(namedGroups.toArray)
    params.setUseNamedGroupsOrder(useNamedGroupsOrder)
    bcEngine.setParameters(params)
    engine
  }
}
// #bouncy-castle
