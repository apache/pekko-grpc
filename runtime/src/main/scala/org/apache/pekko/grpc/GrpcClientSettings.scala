/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2018-2021 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.grpc

import javax.net.ssl.{ SSLContext, TrustManager }

import scala.concurrent.duration.{ Duration, _ }
import scala.jdk.DurationConverters._

import io.grpc.CallCredentials
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.netty.handler.ssl.SslProvider

import org.apache.pekko
import pekko.actor.ClassicActorSystemProvider
import pekko.annotation.{ ApiMayChange, InternalApi }
import pekko.discovery.ServiceDiscovery.{ Resolved, ResolvedTarget }
import pekko.discovery.{ Discovery, ServiceDiscovery }
import pekko.grpc.internal.{ AbstractGrpcProtocol, Codecs, HardcodedServiceDiscovery, Identity }
import pekko.util.Helpers

import com.typesafe.config.{ Config, ConfigValueFactory }

object GrpcClientSettings {

  /**
   * INTERNAL API
   *
   * Converts a Java API deadline. `null` means no deadline, as `Duration.Inf` does in the Scala API.
   * A duration too long for a `FiniteDuration` (about 292 years) also means no deadline, and one too
   * negative for it has already expired.
   */
  @InternalApi
  private[grpc] def javaDeadline(deadline: java.time.Duration): Duration =
    if (deadline == null) Duration.Inf
    else
      try deadline.toScala
      catch {
        case _: IllegalArgumentException => if (deadline.isNegative) Duration.Zero else Duration.Inf
      }

  /**
   * Create a client that uses a static host and port. Default configuration
   * is loaded from reference.conf
   */
  def connectToServiceAt(host: String, port: Int)(
      implicit actorSystem: ClassicActorSystemProvider): GrpcClientSettings = {
    val system = actorSystem.classicSystem
    // default is static
    val defaultServiceConfig = system.settings.config
      .getConfig("pekko.grpc.client")
      .getConfig("\"*\"")
      .withValue("host", ConfigValueFactory.fromAnyRef(host))
      .withValue("port", ConfigValueFactory.fromAnyRef(port))
    GrpcClientSettings.fromConfig(defaultServiceConfig)
  }

  /**
   * Look up client settings from an ActorSystem's configuration. Client configuration
   * must be under `pekko.grpc.client`. Each client configuration falls back to the
   * defaults defined in reference.conf
   *
   * @param clientName of the client configuration to lookup config from the ActorSystem's config
   */
  def fromConfig(clientName: String)(implicit actorSystem: ClassicActorSystemProvider): GrpcClientSettings = {
    val system = actorSystem.classicSystem
    val pekkoGrpcClientConfig = system.settings.config.getConfig("pekko.grpc.client")
    val clientConfig = {
      // Use config named "*" by default
      val defaultServiceConfig = pekkoGrpcClientConfig.getConfig("\"*\"")
      require(
        pekkoGrpcClientConfig.hasPath(s""""$clientName""""),
        s"Config path `pekko.grpc.client.$clientName` does not exist")
      pekkoGrpcClientConfig.getConfig(s""""$clientName"""").withFallback(defaultServiceConfig)
    }

    GrpcClientSettings.fromConfig(clientConfig)
  }

  /**
   * Configure the client to lookup a valid hostname:port from a service registry accessed via the `ServiceDiscovery`
   * instance registered in the `actorSystem` provided. When invoking a lookup operation on the service registry, a
   * name is required and optionally a port name and a protocol. This factory method only requires a `serviceName`.
   * Use `withServicePortName` and `withServiceProtocol` to refine the lookup on the service registry.
   *
   * @param serviceName name of the remote service to lookup.
   */
  def usingServiceDiscovery(serviceName: String)(
      implicit actorSystem: ClassicActorSystemProvider): GrpcClientSettings = {
    val clientConfiguration: Config =
      actorSystem.classicSystem.settings.config.getConfig("pekko.grpc.client").getConfig("\"*\"")
    val resolveTimeout = clientConfiguration.getDuration("service-discovery.resolve-timeout").toScala
    val discovery = Discovery.get(actorSystem).discovery
    withConfigDefaults(serviceName, discovery, -1, resolveTimeout, clientConfiguration)
  }

  /**
   * Configure the client to lookup a valid hostname:port from a service registry accessed via the provided `ServiceDiscovery`.
   * When invoking a lookup operation on the service registry, a
   * name is required and optionally a port name and a protocol. This factory method only requires a `serviceName`.
   * Use `withServicePortName` and `withServiceProtocol` to refine the lookup on the service registry.
   *
   * @param serviceName name of the remote service to lookup.
   */
  def usingServiceDiscovery(serviceName: String, discovery: ServiceDiscovery)(
      implicit actorSystem: ClassicActorSystemProvider): GrpcClientSettings = {
    val clientConfiguration: Config =
      actorSystem.classicSystem.settings.config.getConfig("pekko.grpc.client").getConfig("\"*\"")
    val resolveTimeout = clientConfiguration.getDuration("service-discovery.resolve-timeout").toScala
    withConfigDefaults(serviceName, discovery, -1, resolveTimeout, clientConfiguration)
  }

  /**
   * Configure client via the provided Config. See reference.conf for configuration properties.
   */
  def fromConfig(clientConfiguration: Config)(implicit sys: ClassicActorSystemProvider): GrpcClientSettings = {
    val serviceDiscoveryMechanism = clientConfiguration.getString("service-discovery.mechanism")
    var serviceName = clientConfiguration.getString("service-discovery.service-name")
    val port = clientConfiguration.getInt("port")
    val resolveTimeout = clientConfiguration.getDuration("service-discovery.resolve-timeout").toScala
    val sd = serviceDiscoveryMechanism match {
      case "static" | "grpc-dns" =>
        val host = clientConfiguration.getString("host")
        require(host.nonEmpty, "host can't be empty when service-discovery-mechanism is set to static or grpc-dns")
        // Required by the Discovery infrastructure, set to host as we use static or grpc-dns discovery.
        serviceName = host
        staticServiceDiscovery(host, port)
      case other =>
        require(serviceName.nonEmpty, "Configuration must contain a service-name")
        Discovery(sys).loadServiceDiscovery(other)
    }
    withConfigDefaults(serviceName, sd, port, resolveTimeout, clientConfiguration)
  }

  /**
   * Given a base GrpcClientSettings, it generates a new instance with all values provided in config.
   */
  private def withConfigDefaults(
      serviceName: String,
      serviceDiscovery: ServiceDiscovery,
      defaultPort: Int,
      resolveTimeout: FiniteDuration,
      clientConfiguration: Config): GrpcClientSettings =
    new GrpcClientSettings(
      serviceName,
      serviceDiscovery,
      defaultPort,
      resolveTimeout,
      getOptionalString(clientConfiguration, "service-discovery.port-name"),
      getOptionalString(clientConfiguration, "service-discovery.protocol"),
      getOptionalInt(clientConfiguration, "connection-attempts"),
      None,
      getOptionalString(clientConfiguration, "override-authority"),
      getOptionalString(clientConfiguration, "ssl-provider").map {
        case "jdk"            => SslProvider.JDK
        case "openssl"        => SslProvider.OPENSSL
        case "openssl_refcnt" => SslProvider.OPENSSL_REFCNT
        case other            =>
          throw new IllegalArgumentException(
            s"ssl-provider: expected empty, 'jdk', 'openssl' or 'openssl_refcnt', but got [$other]")
      },
      None,
      getOptionalString(clientConfiguration, "trusted").map(SSLContextUtils.trustManagerFromResource),
      getPotentiallyInfiniteDuration(clientConfiguration, "deadline"),
      getOptionalString(clientConfiguration, "user-agent"),
      clientConfiguration.getBoolean("use-tls"),
      getOptionalString(clientConfiguration, "load-balancing-policy"),
      clientConfiguration.getString("backend"),
      maxInboundMessageSize = getIntWithDefault(
        clientConfiguration,
        "max-inbound-message-size",
        AbstractGrpcProtocol.DefaultMaxInboundMessageSize),
      verifyHostname = clientConfiguration.getBoolean("verify-hostname"),
      minimumTlsVersion =
        getOptionalString(clientConfiguration, "minimum-tls-version").map(SSLContextUtils.requireKnownTlsVersion),
      compression = getCompression(clientConfiguration),
      discoveryRefreshInterval = getDiscoveryRefreshInterval(clientConfiguration))

  // like max-inbound-message-size, a missing key must not fail for a hand-assembled Config
  private def getDiscoveryRefreshInterval(config: Config): Option[FiniteDuration] = {
    val path = "service-discovery.refresh-interval"
    if (!config.hasPath(path)) None
    else
      Helpers.toRootLowerCase(config.getString(path)) match {
        case "off" | "false" | "" => None
        case _                    => Some(config.getDuration(path).toScala)
      }
  }

  // like max-inbound-message-size, a missing key must not fail for a hand-assembled Config
  private def getCompression(config: Config): Option[String] =
    if (config.hasPath("compression")) compressionName(config.getString("compression")) else None

  /** No compression is expressed as `None`, whether it was configured as "" or as "identity". */
  private def compressionName(value: String): Option[String] =
    value match {
      case "" | Identity.name => None
      case other              => Some(other)
    }

  // `fromConfig(Config)` is public API and is called with hand-assembled Configs that do not
  // necessarily fall back on `pekko.grpc.client."*"`, so a missing key must not fail.
  private def getIntWithDefault(config: Config, path: String, default: Int): Int =
    if (config.hasPath(path)) config.getInt(path) else default

  private def getOptionalString(config: Config, path: String): Option[String] =
    config.getString(path) match {
      case ""    => None
      case other => Some(other)
    }

  private def getOptionalInt(config: Config, path: String): Option[Int] =
    config.getInt(path) match {
      case -1    => None // retry forever
      case other => Some(other)
    }

  private def getPotentiallyInfiniteDuration(underlying: Config, path: String): Duration =
    Helpers.toRootLowerCase(underlying.getString(path)) match {
      case "infinite" => Duration.Inf
      case _          => Duration.fromNanos(underlying.getDuration(path).toNanos)
    }

  /**
   * INTERNAL API
   */
  @InternalApi
  private[grpc] def staticServiceDiscovery(host: String, port: Int) =
    new HardcodedServiceDiscovery(Resolved(host, Seq(ResolvedTarget(host, Some(port), None))))

}

@ApiMayChange
final class GrpcClientSettings private (
    val serviceName: String,
    val serviceDiscovery: ServiceDiscovery,
    val defaultPort: Int,
    val resolveTimeout: FiniteDuration,
    val servicePortName: Option[String],
    val serviceProtocol: Option[String],
    val connectionAttempts: Option[Int],
    val callCredentials: Option[CallCredentials],
    val overrideAuthority: Option[String],
    val sslProvider: Option[SslProvider],
    val sslContext: Option[SSLContext],
    val trustManager: Option[TrustManager],
    val deadline: Duration,
    val userAgent: Option[String],
    val useTls: Boolean,
    val loadBalancingPolicy: Option[String],
    val backend: String,
    val channelBuilderOverrides: NettyChannelBuilder => NettyChannelBuilder = identity,
    val maxInboundMessageSize: Int,
    val verifyHostname: Boolean,
    val minimumTlsVersion: Option[String],
    val compression: Option[String],
    val discoveryRefreshInterval: Option[FiniteDuration]) {
  require(
    sslContext.isEmpty || trustManager.isEmpty,
    "Configuring the sslContext or the trustManager is mutually exclusive")
  require(
    if (sslContext.isDefined) sslProvider.forall(_ == SslProvider.JDK) else true,
    "When sslContext is configured, sslProvider must not set to something different than JDK")
  require(backend == "netty" || backend == "pekko-http", "backend should be 'netty' or 'pekko-http'")
  require(
    maxInboundMessageSize > 0,
    s"maxInboundMessageSize must be positive, was [$maxInboundMessageSize]")
  require(
    compression.forall(Codecs.byName(_).isDefined),
    s"compression should be one of ${Codecs.supportedCodecs.map(_.name).mkString("'", "', '", "'")}, " +
    s"but was [${compression.getOrElse("")}]")

  require(
    discoveryRefreshInterval.forall(_ > Duration.Zero),
    s"discoveryRefreshInterval must be positive, was [${discoveryRefreshInterval.getOrElse("")}]")

  /**
   * If using ServiceDiscovery and no port is returned use this one.
   */
  def withDefaultPort(value: Int): GrpcClientSettings = copy(defaultPort = value)
  def withCallCredentials(value: CallCredentials): GrpcClientSettings = copy(callCredentials = Option(value))
  def withOverrideAuthority(value: String): GrpcClientSettings = copy(overrideAuthority = Option(value))
  def withSslProvider(sslProvider: SslProvider): GrpcClientSettings =
    Option(sslProvider).fold(this)(sslProvider => copy(useTls = true, sslProvider = Some(sslProvider)))

  /**
   * Prefer using `withContextManager`: withSslContext forces the ssl-provider 'jdk'.
   */
  def withSslContext(sslContext: SSLContext): GrpcClientSettings =
    Option(sslContext).fold(this)(sslContext => copy(useTls = true, sslContext = Option(sslContext)))
  def withTrustManager(trustManager: TrustManager): GrpcClientSettings =
    Option(trustManager).fold(this)(trustManager => copy(useTls = true, trustManager = Option(trustManager)))

  def withResolveTimeout(value: FiniteDuration): GrpcClientSettings = copy(resolveTimeout = value)

  /**
   * Java API: How long to wait for service discovery to resolve the service.
   */
  def withResolveTimeout(value: java.time.Duration): GrpcClientSettings = copy(resolveTimeout = value.toScala)

  /**
   * Look the service up again at this interval, so that endpoints that were added or removed are noticed
   * while the already known ones keep working. Without it, discovery only happens when the client
   * starts and when a connection fails. The periodic lookups ask the discovery method to bypass its cache
   * (`Lookup.withDiscardCache`), which DNS discovery honours.
   * Only effective for the netty backend. Off by default.
   * @since 2.1.0
   */
  def withDiscoveryRefreshInterval(value: FiniteDuration): GrpcClientSettings =
    copy(discoveryRefreshInterval = Some(value))

  /**
   * Java API: Look the service up again at this interval, so that endpoints that were added or removed are
   * noticed while the already known ones keep working. Without it, discovery only happens when the client
   * starts and when a connection fails. The periodic lookups ask the discovery method to bypass its cache
   * (`Lookup.withDiscardCache`), which DNS discovery honours.
   * Only effective for the netty backend. Off by default.
   * @since 2.1.0
   */
  def withDiscoveryRefreshInterval(value: java.time.Duration): GrpcClientSettings =
    copy(discoveryRefreshInterval = Some(value.toScala))

  /**
   * When using service discovery, port name is the optional parameter to filter the requests. Looking up a service
   * may return multiple ports (http/https/...) if the remote process only serves the grpc service on a specific port
   * you must use this setting.
   */
  def withServicePortName(servicePortName: String): GrpcClientSettings = copy(servicePortName = Some(servicePortName))
  def withServiceProtocol(serviceProtocol: String): GrpcClientSettings = copy(serviceProtocol = Some(serviceProtocol))

  /**
   * Each call will have this deadline.
   */
  def withDeadline(value: Duration): GrpcClientSettings = copy(deadline = value)

  /**
   * Each call will have this deadline.
   */
  def withDeadline(value: java.time.Duration): GrpcClientSettings =
    copy(deadline = GrpcClientSettings.javaDeadline(value))

  /**
   * Provides a custom `User-Agent` for the application.
   *
   * It's an optional parameter. The library will provide a user agent independent of this
   * option. If provided, the given agent will prepend the library's user agent information.
   */
  def withUserAgent(value: String): GrpcClientSettings = copy(userAgent = Option(value))

  /**
   * Set to false to use unencrypted HTTP/2. This should not be used in production system.
   */
  def withTls(enabled: Boolean): GrpcClientSettings =
    copy(useTls = enabled)

  def withLoadBalancingPolicy(loadBalancingPolicy: String): GrpcClientSettings =
    copy(loadBalancingPolicy = Some(loadBalancingPolicy))

  /**
   * Set the minimum TLS protocol version to use. Accepted values: "TLSv1.2", "TLSv1.3".
   * On older JDKs that do not support the specified version, the connection will fail.
   * @throws IllegalArgumentException if `version` is not one of the accepted values
   * @since 2.0.0
   */
  def withMinimumTlsVersion(version: String): GrpcClientSettings =
    copy(minimumTlsVersion = Some(SSLContextUtils.requireKnownTlsVersion(version)))

  /**
   * How many times to retry establishing a connection before failing the client
   * Failure can be monitored using client.stopped and monitoring the Future/CompletionStage.
   * An exponentially increasing backoff is used between attempts.
   */
  def withConnectionAttempts(value: Int): GrpcClientSettings =
    copy(connectionAttempts = Some(value))

  /**
   * To override any default channel configurations used by netty. Only for power users.
   * API may change when io.grpc:grpc-netty-shaded is replaced by io.grpc:grpc-core and Pekko HTTP.
   */
  @ApiMayChange
  def withChannelBuilderOverrides(builderOverrides: NettyChannelBuilder => NettyChannelBuilder): GrpcClientSettings =
    copy(channelBuilderOverrides = builderOverrides)

  @ApiMayChange
  def withBackend(value: String): GrpcClientSettings =
    copy(backend = value)

  /**
   * Maximum allowed size for inbound gRPC messages (in bytes).
   * Applies to the decompressed message size. Messages exceeding this limit
   * will be rejected with RESOURCE_EXHAUSTED status.
   * @since 1.3.0
   */
  def withMaxInboundMessageSize(value: Int): GrpcClientSettings =
    copy(maxInboundMessageSize = value)

  /**
   * Whether to verify the server's hostname against its TLS certificate (RFC 2818).
   * When false, the client accepts any valid certificate regardless of hostname.
   * This is insecure and should only be used for testing.
   * Only effective for the pekko-http backend; the netty backend always verifies.
   * @since 2.0.0
   */
  def withVerifyHostname(value: Boolean): GrpcClientSettings =
    copy(verifyHostname = value)

  /**
   * The message encoding to compress requests with: `gzip`, `deflate`, or `identity` for no compression,
   * which is the default. A client can't know which encodings a server supports, so only enable compression
   * for servers known to support it.
   * Applies to both the netty and the pekko-http backend.
   * @since 2.0.0
   */
  def withCompression(value: String): GrpcClientSettings =
    copy(compression = GrpcClientSettings.compressionName(value))

  private def copy(
      serviceName: String = serviceName,
      servicePortName: Option[String] = servicePortName,
      serviceProtocol: Option[String] = serviceProtocol,
      defaultPort: Int = defaultPort,
      callCredentials: Option[CallCredentials] = callCredentials,
      overrideAuthority: Option[String] = overrideAuthority,
      sslProvider: Option[SslProvider] = sslProvider,
      sslContext: Option[SSLContext] = sslContext,
      trustManager: Option[TrustManager] = trustManager,
      deadline: Duration = deadline,
      userAgent: Option[String] = userAgent,
      useTls: Boolean = useTls,
      resolveTimeout: FiniteDuration = resolveTimeout,
      connectionAttempts: Option[Int] = connectionAttempts,
      loadBalancingPolicy: Option[String] = loadBalancingPolicy,
      backend: String = backend,
      channelBuilderOverrides: NettyChannelBuilder => NettyChannelBuilder = channelBuilderOverrides,
      maxInboundMessageSize: Int = maxInboundMessageSize,
      verifyHostname: Boolean = verifyHostname,
      minimumTlsVersion: Option[String] = minimumTlsVersion,
      compression: Option[String] = compression,
      discoveryRefreshInterval: Option[FiniteDuration] = discoveryRefreshInterval)
      : GrpcClientSettings =
    new GrpcClientSettings(
      callCredentials = callCredentials,
      serviceDiscovery = serviceDiscovery,
      servicePortName = servicePortName,
      serviceProtocol = serviceProtocol,
      deadline = deadline,
      serviceName = serviceName,
      overrideAuthority = overrideAuthority,
      defaultPort = defaultPort,
      sslProvider = sslProvider,
      sslContext = sslContext,
      trustManager = trustManager,
      userAgent = userAgent,
      useTls = useTls,
      resolveTimeout = resolveTimeout,
      connectionAttempts = connectionAttempts,
      loadBalancingPolicy = loadBalancingPolicy,
      backend = backend,
      channelBuilderOverrides = channelBuilderOverrides,
      maxInboundMessageSize = maxInboundMessageSize,
      verifyHostname = verifyHostname,
      minimumTlsVersion = minimumTlsVersion,
      compression = compression,
      discoveryRefreshInterval = discoveryRefreshInterval)
}
