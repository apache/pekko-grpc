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

package org.apache.pekko.grpc.scaladsl

import java.net.InetSocketAddress

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.grpc.GrpcClientSettings
import pekko.grpc.internal.ClientConnectionException
import pekko.grpc.scaladsl.tools.MutableServiceDiscovery
import pekko.http.scaladsl.Http
import pekko.stream.{ Materializer, SystemMaterializer }
import com.typesafe.config.{ Config, ConfigFactory }
import example.myapp.helloworld.grpc.helloworld._
import io.grpc.Status.Code
import io.grpc.StatusRuntimeException
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.{ Eventually, ScalaFutures }
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Span
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.concurrent.duration._

class LoadBalancingIntegrationSpecNetty extends LoadBalancingIntegrationSpec()

// TODO FIXME enable this test when we can use a pool interface in PekkoHttpClientUtils
// https://github.com/akka/akka-grpc/issues/1196
// https://github.com/akka/akka-grpc/issues/1197
//class LoadBalancingIntegrationSpecPekkoHttp
//    extends LoadBalancingIntegrationSpec(
//      ConfigFactory.parseString("""pekko.grpc.client."*".backend = "pekko-http" """).withFallback(ConfigFactory.load()))

class LoadBalancingIntegrationSpec(config: Config = ConfigFactory.load())
    extends AnyWordSpec
    with Matchers
    with BeforeAndAfterAll
    with ScalaFutures
    with Eventually {
  implicit val system: ActorSystem = ActorSystem("LoadBalancingIntegrationSpec", config)
  implicit val mat: Materializer = SystemMaterializer(system).materializer
  implicit val ec: ExecutionContext = system.dispatcher

  // Exercise connection failures, not DNS failures. Port 0 cannot be a listening endpoint.
  private val unreachableEndpoint = new InetSocketAddress("127.0.0.1", 0)

  override implicit val patienceConfig: PatienceConfig = PatienceConfig(5.seconds, Span(10, org.scalatest.time.Millis))

  "Client-side loadbalancing" should {
    "send requests to multiple endpoints" in {
      val service1 = new CountingGreeterServiceImpl()
      val service2 = new CountingGreeterServiceImpl()

      val server1 = Http().newServerAt("127.0.0.1", 0).bind(GreeterServiceHandler(service1)).futureValue
      val server2 = Http().newServerAt("127.0.0.1", 0).bind(GreeterServiceHandler(service2)).futureValue

      val discovery = MutableServiceDiscovery(List(server1, server2))
      val client = GreeterServiceClient(
        GrpcClientSettings
          .usingServiceDiscovery("greeter", discovery)
          .withTls(false)
          .withLoadBalancingPolicy("round_robin"))
      for (i <- 1 to 100) {
        client.sayHello(HelloRequest(s"Hello $i")).futureValue
      }

      service1.greetings.get + service2.greetings.get should be(100)
      service1.greetings.get should be > 0
      service2.greetings.get should be > 0
    }

    "re-discover endpoints on failure" in {
      val service1materializer = Materializer(system)
      val service1 = new CountingGreeterServiceImpl()
      val service2 = new CountingGreeterServiceImpl()

      val server1 =
        Http()
          .newServerAt("127.0.0.1", 0)
          .withMaterializer(service1materializer)
          .bind(GreeterServiceHandler(service1))
          .futureValue
      val server2 = Http().newServerAt("127.0.0.1", 0).bind(GreeterServiceHandler(service2)).futureValue

      val discovery = MutableServiceDiscovery(List(server1))
      val client = GreeterServiceClient(
        GrpcClientSettings
          .usingServiceDiscovery("greeter", discovery)
          .withTls(false)
          .withLoadBalancingPolicy("round_robin"))

      val requestsPerServer = 2

      for (i <- 1 to requestsPerServer) {
        client.sayHello(HelloRequest(s"Hello $i")).futureValue
      }

      discovery.setServices(List(server2.localAddress))

      server1.unbind().futureValue
      server1.terminate(hardDeadline = 3.seconds).futureValue
      // Unfortunately `terminate` currently only waits for the HTTP/1.1 connections
      // to terminate, https://github.com/akka/akka-http/issues/3580
      service1materializer.shutdown()
      Thread.sleep(5000)

      for (i <- 1 to requestsPerServer) {
        client.sayHello(HelloRequest(s"Hello $i")).futureValue
      }

      service1.greetings.get + service2.greetings.get should be(2 * requestsPerServer)
      service1.greetings.get should be(requestsPerServer)
      service2.greetings.get should be(requestsPerServer)
    }

    "discover an added endpoint through the periodic refresh" in {
      val service1 = new CountingGreeterServiceImpl()
      val service2 = new CountingGreeterServiceImpl()

      val server1 = Http().newServerAt("127.0.0.1", 0).bind(GreeterServiceHandler(service1)).futureValue
      val server2 = Http().newServerAt("127.0.0.1", 0).bind(GreeterServiceHandler(service2)).futureValue

      val discovery = MutableServiceDiscovery(List(server1))
      val client = GreeterServiceClient(
        GrpcClientSettings
          .usingServiceDiscovery("greeter", discovery)
          .withTls(false)
          .withLoadBalancingPolicy("round_robin")
          .withDiscoveryRefreshInterval(100.millis))

      client.sayHello(HelloRequest("Hello 1")).futureValue
      service1.greetings.get should be(1)

      // server1 stays up, so nothing but the periodic refresh makes the client look again
      discovery.setServices(List(server1.localAddress, server2.localAddress))

      eventually {
        client.sayHello(HelloRequest("Hello again")).futureValue
        service2.greetings.get should be > 0
      }
      client.close().futureValue
    }

    "keep using a working endpoint when the periodic refresh fails or finds nothing" in {
      val service = new CountingGreeterServiceImpl()
      val server = Http().newServerAt("127.0.0.1", 0).bind(GreeterServiceHandler(service)).futureValue

      val discovery = MutableServiceDiscovery(List(server))
      // the default load balancing policy (pick_first) closes its connection when it is told of a
      // name resolution error or of an empty list of addresses
      val client = GreeterServiceClient(
        GrpcClientSettings
          .usingServiceDiscovery("greeter", discovery)
          .withTls(false)
          .withDiscoveryRefreshInterval(20.millis))

      client.sayHello(HelloRequest("Hello")).futureValue

      def requestsSucceedOverSeveralRefreshes(): Unit = {
        val lookupsBefore = discovery.lookups.size
        eventually(discovery.lookups.size should be >= lookupsBefore + 5)
        for (i <- 1 to 10) client.sayHello(HelloRequest(s"Hello $i")).futureValue
        eventually(discovery.lookups.size should be >= lookupsBefore + 10)
        for (i <- 1 to 10) client.sayHello(HelloRequest(s"Hello again $i")).futureValue
      }

      discovery.services = Future.failed(new RuntimeException("discovery is down"))
      requestsSucceedOverSeveralRefreshes()

      discovery.setServices(Nil)
      requestsSucceedOverSeveralRefreshes()

      service.greetings.get should be(41)
      client.close().futureValue
    }

    "select the reachable endpoint among unreachable ones" in {
      val service = new CountingGreeterServiceImpl()
      val server = Http().newServerAt("127.0.0.1", 0).bind(GreeterServiceHandler(service)).futureValue
      val discovery =
        new MutableServiceDiscovery(
          List(
            unreachableEndpoint,
            server.localAddress,
            unreachableEndpoint))
      val client = GreeterServiceClient(
        GrpcClientSettings
          .usingServiceDiscovery("greeter", discovery)
          .withTls(false)
          .withLoadBalancingPolicy("round_robin"))

      for (i <- 1 to 100) {
        client.sayHello(HelloRequest(s"Hello $i")).futureValue
      }

      service.greetings.get should be(100)
    }

    "fail when no reachable endpoints are provided (don't retry) when max attempts is set to '1'" in {
      val discovery =
        new MutableServiceDiscovery(
          List(unreachableEndpoint, unreachableEndpoint))
      val client = GreeterServiceClient(
        GrpcClientSettings
          .usingServiceDiscovery("greeter", discovery)
          .withTls(false)
          .withLoadBalancingPolicy("round_robin")
          // Low value to speed up the test
          .withConnectionAttempts(1))

      val failure =
        client.sayHello(HelloRequest(s"Hello friend")).failed.futureValue.asInstanceOf[StatusRuntimeException]
      failure.getStatus.getCode should be(Code.UNAVAILABLE)

      client.closed.failed.futureValue shouldBe a[ClientConnectionException]
    }

    "not fail when no reachable endpoints are provided (retry indefinitely) when max attempts is set to another positive value" in {
      val discovery =
        new MutableServiceDiscovery(
          List(unreachableEndpoint, unreachableEndpoint))
      val client = GreeterServiceClient(
        GrpcClientSettings
          .usingServiceDiscovery("greeter", discovery)
          .withTls(false)
          .withLoadBalancingPolicy("round_robin")
          // Low value to speed up the test
          .withConnectionAttempts(2))

      val failure =
        client.sayHello(HelloRequest(s"Hello friend")).failed.futureValue.asInstanceOf[StatusRuntimeException]
      failure.getStatus.getCode should be(Code.UNAVAILABLE)

      intercept[java.util.concurrent.TimeoutException] {
        Await.ready(client.closed, 5.seconds)
      }

    }

  }

  override def afterAll(): Unit = {
    Await.result(system.terminate(), 10.seconds)
  }
}
