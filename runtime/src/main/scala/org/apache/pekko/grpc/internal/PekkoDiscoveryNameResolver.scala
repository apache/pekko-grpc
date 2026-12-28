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

import java.net.{ InetAddress, InetSocketAddress, UnknownHostException }
import java.util.concurrent.{ ScheduledExecutorService, ScheduledFuture, TimeUnit }
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.util.{ Failure, Success }
import scala.util.control.NonFatal

import io.grpc.NameResolver.Listener
import io.grpc.{ Attributes, EquivalentAddressGroup, NameResolver, Status }

import org.apache.pekko
import pekko.discovery.ServiceDiscovery.ResolvedTarget
import pekko.discovery.{ Lookup, ServiceDiscovery }
import pekko.grpc.GrpcClientSettings

class PekkoDiscoveryNameResolver(
    discovery: ServiceDiscovery,
    defaultPort: Int,
    serviceName: String,
    portName: Option[String],
    protocol: Option[String],
    resolveTimeout: FiniteDuration,
    periodicRefresh: Option[(FiniteDuration, ScheduledExecutorService)])(implicit val ec: ExecutionContext)
    extends NameResolver {

  def this(
      discovery: ServiceDiscovery,
      defaultPort: Int,
      serviceName: String,
      portName: Option[String],
      protocol: Option[String],
      resolveTimeout: FiniteDuration)(implicit ec: ExecutionContext) =
    this(discovery, defaultPort, serviceName, portName, protocol, resolveTimeout, None)

  override def getServiceAuthority: String = serviceName

  val listener: Promise[Listener] = Promise()

  private val refreshTask = new AtomicReference[Option[ScheduledFuture[?]]](None)
  @volatile private var stopped = false

  override def start(l: Listener): Unit = {
    listener.trySuccess(l)
    lookup(l)
    periodicRefresh.foreach {
      case (interval, scheduler) =>
        val task = scheduler.scheduleWithFixedDelay(
          () =>
            // scheduleWithFixedDelay stops running a task that throws
            try if (!stopped) lookup(l, discardCache = true, periodic = true)
            catch { case NonFatal(_) => },
          interval.toNanos,
          interval.toNanos,
          TimeUnit.NANOSECONDS)
        refreshTask.getAndSet(Some(task)).foreach(_.cancel(false))
        // shutdown may have run between the scheduling and the set above
        if (stopped) refreshTask.getAndSet(None).foreach(_.cancel(false))
    }
  }

  /**
   * Called by grpc-java when the addresses it has may be stale, typically because a connection failed.
   * The discovery method is asked to resolve again rather than answer from its cache, as a cached
   * answer may be what led to the failed connection.
   */
  override def refresh(): Unit =
    listener.future.onComplete {
      case Success(l) => lookup(l, discardCache = true, periodic = false)
      case Failure(_) => // We never fail this promise
    }

  def lookup(listener: Listener): Unit = lookup(listener, discardCache = false, periodic = false)

  /**
   * @param discardCache asks the discovery method to resolve again rather than answer from a cache.
   *                     Used by `refresh` and by the periodic refresh, which would otherwise keep
   *                     seeing the cached result of a discovery method (such as DNS) that caches
   *                     for a long time.
   * @param periodic     whether this is a lookup of the periodic refresh. Such a lookup only ever
   *                     passes addresses on: when it fails or finds nothing the channel is not told,
   *                     so that it keeps the addresses it has. Reporting an error (or no addresses)
   *                     makes some load balancing policies, among them the default `pick_first`,
   *                     drop connections that still work. If the known addresses did go away, the
   *                     connections to them fail and the channel asks for a refresh, which does
   *                     report errors.
   */
  private def lookup(listener: Listener, discardCache: Boolean, periodic: Boolean): Unit = {
    val query = Lookup(serviceName, portName, protocol)
    val resolved =
      try discovery.lookup(if (discardCache) query.withDiscardCache else query, resolveTimeout)
      catch { case NonFatal(e) => Future.failed(e) }
    resolved.onComplete {
      case _ if stopped                                            => // the channel no longer wants updates from this resolver
      case Failure(_) if periodic                                  => // keep the known addresses
      case Success(result) if periodic && result.addresses.isEmpty => // keep the known addresses
      case Success(result)                                         =>
        try {
          listener.onAddresses(addresses(result.addresses), Attributes.EMPTY)
        } catch {
          case _: UnknownHostException if periodic => // keep the known addresses
          case e: UnknownHostException             =>
            // TODO at least log
            listener.onError(Status.UNKNOWN.withDescription(e.getMessage))
        }
      case Failure(e) =>
        // TODO at least log
        listener.onError(Status.UNKNOWN.withDescription(e.getMessage))
    }
  }

  /**
   * Resolves each target to an address group. Targets whose host cannot be resolved are skipped,
   * so that one unresolvable host does not prevent the remaining targets from being used. Only
   * when every target fails to resolve is the first failure rethrown.
   */
  @throws[UnknownHostException]
  private def addresses(addresses: Seq[ResolvedTarget]) = {
    import scala.jdk.CollectionConverters._
    var firstFailure: Option[UnknownHostException] = None
    val groups = addresses.flatMap { target =>
      val port = target.port.getOrElse(defaultPort)
      try {
        val address = target.address.getOrElse(InetAddress.getByName(target.host))
        Some(new EquivalentAddressGroup(new InetSocketAddress(address, port)))
      } catch {
        case e: UnknownHostException =>
          if (firstFailure.isEmpty) firstFailure = Some(e)
          None
      }
    }
    firstFailure match {
      case Some(e) if groups.isEmpty => throw e
      case _                         => groups.asJava
    }
  }

  override def shutdown(): Unit = {
    stopped = true
    refreshTask.getAndSet(None).foreach(_.cancel(false))
  }
}

object PekkoDiscoveryNameResolver {
  def apply(settings: GrpcClientSettings)(implicit ec: ExecutionContext): PekkoDiscoveryNameResolver =
    new PekkoDiscoveryNameResolver(
      settings.serviceDiscovery,
      settings.defaultPort,
      settings.serviceName,
      settings.servicePortName,
      settings.serviceProtocol,
      settings.resolveTimeout)
}
