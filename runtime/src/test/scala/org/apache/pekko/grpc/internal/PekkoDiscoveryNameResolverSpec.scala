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

import java.net.InetSocketAddress
import java.util
import java.util.concurrent.{ Executors, LinkedBlockingQueue, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.discovery.{ Lookup, ServiceDiscovery }
import pekko.discovery.ServiceDiscovery.{ Resolved, ResolvedTarget }
import pekko.grpc.{ GrpcClientSettings, GrpcServiceException }
import pekko.testkit.TestKit
import io.grpc.{ Attributes, EquivalentAddressGroup, NameResolver, Status }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.{ Eventually, ScalaFutures }
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }
import org.scalatest.wordspec.AnyWordSpecLike

import scala.jdk.CollectionConverters._
import scala.concurrent.{ ExecutionContext, Future }
import scala.concurrent.duration._

class StaticDiscovery(targets: ResolvedTarget*) extends ServiceDiscovery {
  def lookup(lookup: Lookup, resolveTimeout: FiniteDuration): Future[Resolved] =
    Future.successful(Resolved(lookup.serviceName, targets.toList))
}

/** Records, for every lookup it is asked for, whether that lookup asked to bypass the cache. */
class RecordingDiscovery(target: ResolvedTarget) extends ServiceDiscovery {
  val discardCacheFlags = new LinkedBlockingQueue[java.lang.Boolean]()

  def lookup(lookup: Lookup, resolveTimeout: FiniteDuration): Future[Resolved] = {
    discardCacheFlags.add(lookup.discardCache)
    Future.successful(Resolved(lookup.serviceName, List(target)))
  }
}

/**
 * Answers the first lookup, the one made on start, with the target. Every later lookup gets
 * what `later` gives, which may also throw.
 */
class FirstThenDiscovery(target: ResolvedTarget, later: Lookup => Future[Resolved]) extends ServiceDiscovery {
  val lookups = new AtomicInteger()

  def lookup(lookup: Lookup, resolveTimeout: FiniteDuration): Future[Resolved] =
    if (lookups.incrementAndGet() == 1) Future.successful(Resolved(lookup.serviceName, List(target)))
    else later(lookup)
}

class PekkoDiscoveryNameResolverSpec
    extends TestKit(ActorSystem())
    with AnyWordSpecLike
    with Matchers
    with ScalaFutures
    with Eventually
    with BeforeAndAfterAll {
  override def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  implicit val ex: ExecutionContext = system.dispatcher
  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = scaled(Span(2, Seconds)), interval = scaled(Span(5, Millis)))

  "The PekkoDiscovery-backed NameResolver" should {
    "correctly report an error for an unknown hostname" in {
      val host = "example.invalid"
      val resolver = PekkoDiscoveryNameResolver(GrpcClientSettings.connectToServiceAt(host, 80))
      val probe = new NameResolverListenerProbe()

      resolver.start(probe)

      val exception = probe.future.failed.futureValue.asInstanceOf[GrpcServiceException]
      exception shouldBe an[GrpcServiceException]
      exception.status.getCode shouldBe Status.UNKNOWN.getCode
      // FIXME: This description is not portable - it arises from native function response, which differs by OS
      // exception.status.getDescription should equal(host + ": Name or service not known")
    }

    "skip unresolvable hosts and keep the resolvable ones" in {
      val discovery = new StaticDiscovery(
        ResolvedTarget("example.invalid", Some(1234), None),
        ResolvedTarget("localhost", Some(4040), None))
      val resolver = new PekkoDiscoveryNameResolver(discovery, 80, "service", None, None, 1.second)
      val probe = new NameResolverListenerProbe()

      resolver.start(probe)

      val addresses = probe.future.futureValue.flatMap(_.getAddresses.asScala)
      addresses match {
        case Seq(address: InetSocketAddress) =>
          address.getPort should be(4040)
          address.getAddress.getHostName should be("localhost")
        case other =>
          fail(s"Expected only the resolvable address, got $other")
      }
    }

    "report an error when no host can be resolved" in {
      val discovery = new StaticDiscovery(
        ResolvedTarget("example.invalid", Some(1234), None),
        ResolvedTarget("other.invalid", Some(5678), None))
      val resolver = new PekkoDiscoveryNameResolver(discovery, 80, "service", None, None, 1.second)
      val probe = new NameResolverListenerProbe()

      resolver.start(probe)

      val exception = probe.future.failed.futureValue.asInstanceOf[GrpcServiceException]
      exception.status.getCode shouldBe Status.UNKNOWN.getCode
    }

    "bypass the discovery cache when asked to refresh, but not on start" in {
      val discovery = new RecordingDiscovery(ResolvedTarget("localhost", Some(4040), None))
      val resolver = new PekkoDiscoveryNameResolver(discovery, 80, "service", None, None, 1.second)

      resolver.start(new NameResolverListenerProbe())
      discovery.discardCacheFlags.poll(2, TimeUnit.SECONDS) shouldBe false

      resolver.refresh()
      discovery.discardCacheFlags.poll(2, TimeUnit.SECONDS) shouldBe true
    }

    "look the service up again at the refresh interval, bypassing the discovery cache" in {
      val discovery = new RecordingDiscovery(ResolvedTarget("localhost", Some(4040), None))
      val scheduler = Executors.newSingleThreadScheduledExecutor()
      try {
        val resolver = new PekkoDiscoveryNameResolver(
          discovery,
          80,
          "service",
          None,
          None,
          1.second,
          Some((20.millis, scheduler)))
        val updates = new LinkedBlockingQueue[util.List[EquivalentAddressGroup]]()
        val listener = new NameResolver.Listener {
          override def onAddresses(servers: util.List[EquivalentAddressGroup], attributes: Attributes): Unit =
            updates.add(servers)
          override def onError(error: Status): Unit = ()
        }

        resolver.start(listener)

        // the lookup made on start may be answered from the cache, the periodic ones may not
        discovery.discardCacheFlags.poll(2, TimeUnit.SECONDS) shouldBe false
        discovery.discardCacheFlags.poll(2, TimeUnit.SECONDS) shouldBe true
        discovery.discardCacheFlags.poll(2, TimeUnit.SECONDS) shouldBe true
        // each lookup is passed on to the channel
        (1 to 3).foreach(_ => updates.poll(2, TimeUnit.SECONDS) should not be null)

        resolver.shutdown()
        // let a lookup that was already running when the resolver shut down finish
        scheduler.submit((() => ()): Runnable).get(2, TimeUnit.SECONDS)
        discovery.discardCacheFlags.clear()
        discovery.discardCacheFlags.poll(200, TimeUnit.MILLISECONDS) shouldBe null
      } finally scheduler.shutdownNow()
    }

    def periodicLookupsKeepTheKnownAddresses(later: Lookup => Future[Resolved]): Unit = {
      val discovery = new FirstThenDiscovery(ResolvedTarget("localhost", Some(4040), None), later)
      val scheduler = Executors.newSingleThreadScheduledExecutor()
      try {
        val resolver = new PekkoDiscoveryNameResolver(
          discovery,
          80,
          "service",
          None,
          None,
          1.second,
          Some((10.millis, scheduler)))
        // "addresses" for every onAddresses call, with their number, and "error" for every onError call
        val events = new LinkedBlockingQueue[String]()
        val listener = new NameResolver.Listener {
          override def onAddresses(servers: util.List[EquivalentAddressGroup], attributes: Attributes): Unit =
            events.add(s"addresses ${servers.size}")
          override def onError(error: Status): Unit = events.add("error")
        }

        resolver.start(listener)

        events.poll(2, TimeUnit.SECONDS) shouldBe "addresses 1"
        // the periodic lookups go on, also after one of them failed
        eventually(discovery.lookups.get should be >= 5)
        // and the channel heard of none of them
        events.poll(100, TimeUnit.MILLISECONDS) shouldBe null

        // a refresh requested by the channel does report what it finds
        resolver.refresh()
        events.poll(2, TimeUnit.SECONDS) should not be null

        resolver.shutdown()
      } finally scheduler.shutdownNow()
    }

    "keep the known addresses when a periodic lookup fails" in
    periodicLookupsKeepTheKnownAddresses(_ => Future.failed(new RuntimeException("discovery is down")))

    "keep the known addresses when a periodic lookup finds nothing" in
    periodicLookupsKeepTheKnownAddresses(lookup => Future.successful(Resolved(lookup.serviceName, Nil)))

    "keep the known addresses when a periodic lookup finds only unresolvable hosts" in
    periodicLookupsKeepTheKnownAddresses(lookup =>
      Future.successful(Resolved(lookup.serviceName, List(ResolvedTarget("example.invalid", Some(1234), None)))))

    "keep the known addresses, and keep refreshing, when a periodic lookup throws" in
    periodicLookupsKeepTheKnownAddresses(_ => throw new RuntimeException("discovery is broken"))

    "not look the service up periodically without a refresh interval" in {
      val discovery = new RecordingDiscovery(ResolvedTarget("localhost", Some(4040), None))
      val resolver = new PekkoDiscoveryNameResolver(discovery, 80, "service", None, None, 1.second)

      resolver.start(new NameResolverListenerProbe())

      discovery.discardCacheFlags.poll(2, TimeUnit.SECONDS) shouldBe false
      discovery.discardCacheFlags.poll(200, TimeUnit.MILLISECONDS) shouldBe null
    }

    "support serving a static host/port" in {
      val host = "localhost"
      val port = 4040
      val resolver = PekkoDiscoveryNameResolver(GrpcClientSettings.connectToServiceAt(host, port))
      val probe = new NameResolverListenerProbe()

      resolver.start(probe)

      val addresses = probe.future.futureValue match {
        case Seq(addressGroup) => addressGroup.getAddresses
        case _                 => fail("Expected a single address group")
      }
      addresses.asScala.toSeq match {
        case Seq(address: InetSocketAddress) =>
          address.getPort should be(port)
          address.getAddress.getHostName should be(host)
        case other =>
          fail(s"Expected a single InetSocketAddress, got $other")
      }
    }
  }
}
