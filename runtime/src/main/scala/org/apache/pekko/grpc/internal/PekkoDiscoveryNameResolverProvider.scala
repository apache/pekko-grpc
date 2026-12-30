/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2021 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.grpc.internal

import java.net.URI

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.FiniteDuration

import io.grpc.{ NameResolver, NameResolverProvider }

import org.apache.pekko.discovery.ServiceDiscovery

class PekkoDiscoveryNameResolverProvider(
    discovery: ServiceDiscovery,
    defaultPort: Int,
    serviceName: String,
    portName: Option[String],
    protocol: Option[String],
    resolveTimeout: FiniteDuration,
    refreshInterval: Option[FiniteDuration])(implicit ec: ExecutionContext)
    extends NameResolverProvider {

  def this(
      discovery: ServiceDiscovery,
      defaultPort: Int,
      serviceName: String,
      portName: Option[String],
      protocol: Option[String],
      resolveTimeout: FiniteDuration)(implicit ec: ExecutionContext) =
    this(discovery, defaultPort, serviceName, portName, protocol, resolveTimeout, None)

  override def isAvailable: Boolean = true

  override def priority(): Int = 5

  override def getDefaultScheme: String = "http"

  override def newNameResolver(targetUri: URI, args: NameResolver.Args): PekkoDiscoveryNameResolver =
    new PekkoDiscoveryNameResolver(
      discovery,
      defaultPort,
      serviceName,
      portName,
      protocol,
      resolveTimeout,
      // the channel's own scheduler, so that no thread has to be owned and shut down here
      refreshInterval.map(interval => (interval, args.getScheduledExecutorService)))

}
