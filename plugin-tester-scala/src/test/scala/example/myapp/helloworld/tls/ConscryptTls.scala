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

// #conscrypt
import java.security.{ KeyStore, Provider }
import javax.net.ssl.{ KeyManager, KeyManagerFactory, SSLContext, TrustManagerFactory }

import org.conscrypt.Conscrypt

/**
 * TLS with the Conscrypt provider. By default it offers X25519MLKEM768 first, with classical groups as fallback.
 */
object ConscryptTls {
  private val conscrypt: Provider = Conscrypt.newProvider()

  /**
   * For the server, pass the result to `ConnectionContext.httpsServer`. For the client, pass it to
   * `GrpcClientSettings.withSslContext`.
   *
   * @param keyStore the key and certificate chain to present, or null to present none (usual for a client)
   * @param trustStore the certificates to trust, or null to use the default trust store
   */
  def sslContext(keyStore: KeyStore, keyPassword: Array[Char], trustStore: KeyStore): SSLContext = {
    val keyManagers: Array[KeyManager] =
      if (keyStore eq null) null
      else {
        val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
        factory.init(keyStore, keyPassword)
        factory.getKeyManagers
      }
    // Use the trust managers of Conscrypt: with those of the JDK's provider, TLS 1.3 handshakes fail.
    val trustManagerFactory = TrustManagerFactory.getInstance("PKIX", conscrypt)
    trustManagerFactory.init(trustStore)

    val context = SSLContext.getInstance("TLS", conscrypt)
    context.init(keyManagers, trustManagerFactory.getTrustManagers, null)
    context
  }
}
// #conscrypt
