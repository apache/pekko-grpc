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

// #bouncy-castle
import java.security.GeneralSecurityException;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.Provider;
import java.security.SecureRandom;
import java.util.List;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import org.apache.pekko.http.javadsl.ConnectionContext;
import org.apache.pekko.http.javadsl.HttpsConnectionContext;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.jsse.BCSSLEngine;
import org.bouncycastle.jsse.BCSSLParameters;
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider;

/** TLS with the Bouncy Castle provider (BCJSSE), for a hybrid ML-KEM key exchange. */
public final class BouncyCastleTls {

  /** The hybrid ML-KEM groups for TLS 1.3. */
  public static final List<String> ML_KEM_GROUPS =
      List.of("X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024");

  /** The ML-KEM groups, then classical groups for peers that do not support ML-KEM. */
  public static final List<String> PREFER_ML_KEM_GROUPS =
      List.of(
          "X25519MLKEM768",
          "SecP256r1MLKEM768",
          "SecP384r1MLKEM1024",
          "x25519",
          "secp256r1",
          "secp384r1");

  // The providers are passed to the factories below, they are not registered with
  // java.security.Security.
  private static final Provider PROVIDER = new BouncyCastleJsseProvider(new BouncyCastleProvider());

  private BouncyCastleTls() {}

  /**
   * @param keyStore the key and certificate chain to present, or null to present none (usual for a
   *     client)
   * @param trustStore the certificates to trust, or null to use the default trust store of the JDK
   */
  public static SSLContext sslContext(KeyStore keyStore, char[] keyPassword, KeyStore trustStore)
      throws GeneralSecurityException {
    // Use the key managers of Bouncy Castle: with those of the JDK's provider, handshakes fail
    // for EC keys.
    KeyManager[] keyManagers = null;
    if (keyStore != null) {
      KeyManagerFactory factory = KeyManagerFactory.getInstance("PKIX", PROVIDER);
      factory.init(keyStore, keyPassword);
      keyManagers = factory.getKeyManagers();
    }
    TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance("PKIX", PROVIDER);
    trustManagerFactory.init(trustStore);

    SSLContext context = SSLContext.getInstance("TLS", PROVIDER);
    context.init(keyManagers, trustManagerFactory.getTrustManagers(), null);
    return context;
  }

  /**
   * For the server: pass the result to {@code Http.get(system).newServerAt(...).enableHttps}.
   *
   * @param namedGroups the key exchange groups to accept, in the server's order of preference
   * @param tls13Only whether to refuse TLS 1.2, which cannot use the ML-KEM groups
   */
  public static HttpsConnectionContext httpsServer(
      SSLContext sslContext, List<String> namedGroups, boolean tls13Only) {
    return ConnectionContext.httpsServer(
        () -> {
          SSLEngine engine = sslContext.createSSLEngine();
          engine.setUseClientMode(false);
          if (tls13Only) {
            engine.setEnabledProtocols(new String[] {"TLSv1.3"});
          }
          // select the group by the order of namedGroups, by default Bouncy Castle follows the
          // client's order
          return configure(engine, namedGroups, true);
        });
  }

  /**
   * For the client: pass the result to {@code GrpcClientSettings.withSslContext}. A gRPC client
   * takes an {@code SSLContext} and creates the engines itself, so the named groups are set by a
   * context that wraps the one of Bouncy Castle.
   *
   * @param namedGroups the key exchange groups to offer, in order of preference
   */
  public static SSLContext clientSslContext(SSLContext sslContext, List<String> namedGroups) {
    SSLContextSpi spi =
        new SSLContextSpi() {
          @Override
          protected SSLEngine engineCreateSSLEngine() {
            return configure(sslContext.createSSLEngine(), namedGroups, false);
          }

          @Override
          protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return configure(sslContext.createSSLEngine(host, port), namedGroups, false);
          }

          // everything else is left to the context of Bouncy Castle
          @Override
          protected void engineInit(
              KeyManager[] keyManagers, TrustManager[] trustManagers, SecureRandom random)
              throws KeyManagementException {
            sslContext.init(keyManagers, trustManagers, random);
          }

          @Override
          protected SSLSocketFactory engineGetSocketFactory() {
            return sslContext.getSocketFactory();
          }

          @Override
          protected SSLServerSocketFactory engineGetServerSocketFactory() {
            return sslContext.getServerSocketFactory();
          }

          @Override
          protected SSLSessionContext engineGetServerSessionContext() {
            return sslContext.getServerSessionContext();
          }

          @Override
          protected SSLSessionContext engineGetClientSessionContext() {
            return sslContext.getClientSessionContext();
          }

          @Override
          protected SSLParameters engineGetDefaultSSLParameters() {
            return sslContext.getDefaultSSLParameters();
          }

          @Override
          protected SSLParameters engineGetSupportedSSLParameters() {
            return sslContext.getSupportedSSLParameters();
          }
        };
    return new SSLContext(spi, sslContext.getProvider(), sslContext.getProtocol()) {};
  }

  private static SSLEngine configure(
      SSLEngine engine, List<String> namedGroups, boolean useNamedGroupsOrder) {
    BCSSLEngine bcEngine = (BCSSLEngine) engine;
    BCSSLParameters params = bcEngine.getParameters();
    params.setNamedGroups(namedGroups.toArray(new String[0]));
    params.setUseNamedGroupsOrder(useNamedGroupsOrder);
    bcEngine.setParameters(params);
    return engine;
  }
}
// #bouncy-castle
