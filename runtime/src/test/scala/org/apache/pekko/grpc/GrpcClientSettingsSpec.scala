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

import com.typesafe.config.ConfigFactory

import scala.concurrent.duration._
import scala.collection.{ immutable => im }
import scala.concurrent.Future

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.discovery.{ Lookup, ServiceDiscovery }
import pekko.discovery.ServiceDiscovery.{ Resolved, ResolvedTarget }
import pekko.discovery.config.ConfigServiceDiscovery
import pekko.testkit.TestKit

import org.scalatest.concurrent.ScalaFutures
import org.scalatest._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class GrpcClientSettingsSpec extends AnyWordSpec with Matchers with ScalaFutures with BeforeAndAfterAll {
  val clientWithServiceDiscovery = ConfigFactory.parseString("""
        //#config-service-discovery
        pekko.grpc.client {
          "project.WithConfigServiceDiscovery" {
            service-discovery {
              mechanism = "config"
              service-name = "from-config"
              # optional for discovery
              protocol = "tcp"
              port-name = "http"
            }
            port = 43
          }
        }
        //#config-service-discovery

        pekko.discovery.config.services = {
           from-config {
             endpoints = [
               {
                 host = "cat"
                 port = 1234
               }
             ]
           },
           from-config-no-port  {
              endpoints = [
                {
                  host = "dog"
                }
              ]
           }
         }
        """)

  val clientWithNoServiceName = ConfigFactory.parseString("""
        pekko.grpc.client {
          "project.WithNoServiceName" {
            service-discovery {
              mechanism = "config"
            }
            port = 43
          }
        }
        """)

  implicit val sys: ActorSystem = ActorSystem(
    "test",
    ConfigFactory
      .parseString("""
        //#client-config
        pekko.grpc.client {
          "project.WithSpecificConfiguration" {
            service-discovery {
              service-name = "my-service"
            }
            host = "my-host"
            port = 42
            override-authority = "google.fr"
            deadline = 10m
            user-agent = "Pekko-gRPC"
          }
        }
        //#client-config
      """)
      .withFallback(clientWithServiceDiscovery)
      .withFallback(clientWithNoServiceName)
      .withFallback(ConfigFactory.load()))

  "The gRPC client settings spec" should {
    def sysWithCert(certFileName: String) = {
      val clientConfig = ConfigFactory.parseString(s"""
        pekko.grpc.client {
          "project.WithSpecificConfiguration" {
            service-discovery {
              service-name = "my-service"
            }
            host = "my-host"
            port = 42
            override-authority = "google.fr"
            trusted = certs/$certFileName
            deadline = 10m
            user-agent = "Pekko-gRPC"
          }
        }
      """)

      val defaultConfig = ConfigFactory.load()
      ActorSystem("test", clientConfig.withFallback(defaultConfig).withFallback(clientWithServiceDiscovery))
    }

    "convert a Java deadline" in {
      val settings = GrpcClientSettings.connectToServiceAt("host.com", 8080)

      settings.withDeadline(java.time.Duration.ofMillis(1500)).deadline should be(1500.millis)
      settings.withDeadline(java.time.Duration.ofNanos(1)).deadline should be(1.nano)
      settings.withDeadline(null: java.time.Duration).deadline should be(Duration.Inf)
    }

    "treat a Java deadline too long for a FiniteDuration as no deadline" in {
      val settings = GrpcClientSettings.connectToServiceAt("host.com", 8080)

      settings.withDeadline(java.time.Duration.ofDays(365L * 1000)).deadline should be(Duration.Inf)
      settings.withDeadline(java.time.Duration.ofSeconds(Long.MaxValue)).deadline should be(Duration.Inf)
      internal.RequestBuilderImpl.toScalaDeadline(java.time.Duration.ofSeconds(Long.MaxValue)) should be(Duration.Inf)
    }

    "treat a Java deadline too negative for a FiniteDuration as already expired" in {
      GrpcClientSettings
        .connectToServiceAt("host.com", 8080)
        .withDeadline(java.time.Duration.ofSeconds(Long.MinValue))
        .deadline should be(Duration.Zero)
    }

    "default to the same maximum inbound message size as grpc-java" in {
      GrpcClientSettings.connectToServiceAt("host.com", 8080).maxInboundMessageSize should be(4 * 1024 * 1024)
    }

    "support overriding the maximum inbound message size" in {
      GrpcClientSettings
        .connectToServiceAt("host.com", 8080)
        .withMaxInboundMessageSize(8388608)
        .maxInboundMessageSize should be(8388608)
    }

    "reject a non-positive maximum inbound message size" in {
      intercept[IllegalArgumentException](
        GrpcClientSettings.connectToServiceAt("host.com", 8080).withMaxInboundMessageSize(0))
      intercept[IllegalArgumentException](
        GrpcClientSettings.connectToServiceAt("host.com", 8080).withMaxInboundMessageSize(-1))
    }

    "read the maximum inbound message size from config" in {
      val config = ConfigFactory
        .parseString("""
          host = "host.com"
          port = 8080
          max-inbound-message-size = 8388608
        """)
        .withFallback(sys.settings.config.getConfig("""pekko.grpc.client."*""""))

      GrpcClientSettings.fromConfig(config).maxInboundMessageSize should be(8388608)
    }

    "fall back on the default maximum inbound message size for a Config without the key" in {
      // fromConfig(Config) is public API and is called with hand-assembled Configs
      val config = ConfigFactory
        .parseString("""
          host = "host.com"
          port = 8080
        """)
        .withFallback(sys.settings.config.getConfig("""pekko.grpc.client."*""""))
        .withoutPath("max-inbound-message-size")

      GrpcClientSettings.fromConfig(config).maxInboundMessageSize should be(4 * 1024 * 1024)
    }

    "default to no request compression" in {
      GrpcClientSettings.connectToServiceAt("host.com", 8080).compression should be(None)
    }

    "support setting the request compression" in {
      val settings = GrpcClientSettings.connectToServiceAt("host.com", 8080)
      settings.withCompression("gzip").compression should be(Some("gzip"))
      settings.withCompression("deflate").compression should be(Some("deflate"))
      settings.withCompression("gzip").withCompression("identity").compression should be(None)
    }

    "reject an unsupported request compression" in {
      val e = intercept[IllegalArgumentException] {
        GrpcClientSettings.connectToServiceAt("host.com", 8080).withCompression("snappy")
      }
      e.getMessage should include("snappy")
    }

    "read the request compression from config" in {
      val config = ConfigFactory
        .parseString("""
          host = "host.com"
          port = 8080
          compression = "deflate"
        """)
        .withFallback(sys.settings.config.getConfig("""pekko.grpc.client."*""""))

      GrpcClientSettings.fromConfig(config).compression should be(Some("deflate"))
    }

    "fall back on no request compression for a Config without the key" in {
      val config = ConfigFactory
        .parseString("""
          host = "host.com"
          port = 8080
        """)
        .withFallback(sys.settings.config.getConfig("""pekko.grpc.client."*""""))
        .withoutPath("compression")

      GrpcClientSettings.fromConfig(config).compression should be(None)
    }

    "default to no periodic discovery refresh" in {
      GrpcClientSettings.connectToServiceAt("host.com", 8080).discoveryRefreshInterval should be(None)
    }

    "support setting the discovery refresh interval" in {
      val settings = GrpcClientSettings.connectToServiceAt("host.com", 8080)
      settings.withDiscoveryRefreshInterval(30.seconds).discoveryRefreshInterval should be(Some(30.seconds))
      settings
        .withDiscoveryRefreshInterval(java.time.Duration.ofSeconds(45))
        .discoveryRefreshInterval should be(Some(45.seconds))
    }

    "reject a non-positive discovery refresh interval" in {
      intercept[IllegalArgumentException](
        GrpcClientSettings.connectToServiceAt("host.com", 8080).withDiscoveryRefreshInterval(Duration.Zero))
    }

    "read the discovery refresh interval from config" in {
      val config = ConfigFactory
        .parseString("""
          host = "host.com"
          port = 8080
          service-discovery.refresh-interval = 1 minute
        """)
        .withFallback(sys.settings.config.getConfig("""pekko.grpc.client."*""""))

      GrpcClientSettings.fromConfig(config).discoveryRefreshInterval should be(Some(1.minute))
    }

    "fall back on no discovery refresh for a Config without the key" in {
      val config = ConfigFactory
        .parseString("""
          host = "host.com"
          port = 8080
        """)
        .withFallback(sys.settings.config.getConfig("""pekko.grpc.client."*""""))
        .withoutPath("service-discovery.refresh-interval")

      GrpcClientSettings.fromConfig(config).discoveryRefreshInterval should be(None)
    }

    "use static service discovery for connectToServiceAt" in {
      val settings = GrpcClientSettings.connectToServiceAt("host.com", 8080)
      val resolved = settings.serviceDiscovery.lookup("any", 1.second).futureValue
      resolved.addresses should be(Seq(ResolvedTarget("host.com", Some(8080), None)))
    }

    "uses host for static service discovery" in {
      val parsed = GrpcClientSettings.fromConfig("project.WithSpecificConfiguration")
      parsed.serviceName should be("my-host")
      val Seq(discovered) = parsed.serviceDiscovery.lookup(parsed.serviceName, 1.second).futureValue.addresses
      discovered.host should be("my-host")
      discovered.port should be(Some(42))
      parsed.overrideAuthority should be(Some("google.fr"))
      parsed.deadline should be(10.minutes)
      parsed.userAgent should be(Some("Pekko-gRPC"))
      parsed.useTls should be(true)
    }

    "load a user defined service discovery mechanism" in {
      // #sd-settings
      // an implicit ActorSystem is required to be in scope for service discovery
      val settings = GrpcClientSettings.fromConfig(clientName = "project.WithConfigServiceDiscovery")
      // #sd-settings

      settings.serviceDiscovery shouldBe a[ConfigServiceDiscovery]

      val resolvedWithPort = settings.serviceDiscovery.lookup("from-config", 1.second).futureValue
      resolvedWithPort should be(Resolved("from-config", im.Seq(ResolvedTarget("cat", Some(1234), None))))

      val resolvedWithNoPort = settings.serviceDiscovery.lookup("from-config-no-port", 1.second).futureValue
      resolvedWithNoPort should be(Resolved("from-config-no-port", im.Seq(ResolvedTarget("dog", None, None))))

      settings.servicePortName should be(Some("http"))
      settings.serviceProtocol should be(Some("tcp"))
    }

    "fail to parse configuration with non-existent certificate" in {
      val system = sysWithCert("no-such-cert.pem")
      try {
        val thrown = the[Exception] thrownBy
          GrpcClientSettings.fromConfig("project.WithSpecificConfiguration")(system)
        // We want a good message since missing classpath resources are difficult to debug
        thrown.getMessage should include("certs/no-such-cert.pem")
      } finally TestKit.shutdownActorSystem(system)
    }

    "provide a useful error message if configuration missing" in {
      intercept[IllegalArgumentException] {
        GrpcClientSettings.fromConfig("project.MissingConfiguration")
      }.getMessage should be(
        "requirement failed: Config path `pekko.grpc.client.project.MissingConfiguration` does not exist")
    }

    "fail fast if no service name" in {
      intercept[IllegalArgumentException] {
        GrpcClientSettings.fromConfig("project.WithNoServiceName")
      }.getMessage should be("requirement failed: Configuration must contain a service-name")
    }
    "fail fast when no service discovery is configured on the actor system" in {
      intercept[IllegalArgumentException] {
        GrpcClientSettings.usingServiceDiscovery("a-downstream-service")
      }
    }

    "use the service discovery configured on the actor system" in {
      // given an ActorSystem with a ServiceDiscovery method configured
      val sdConfig =
        s"""
          |pekko.discovery {
          |  method = "fake-discovery"
          |  fake-discovery.class = "${classOf[FakeServiceDiscovery].getName}"
          |}
        """.stripMargin
      val actorSystem = ActorSystem("test-with-service-discovery", ConfigFactory.parseString(sdConfig))

      try {
        // invoking usingServiceDiscovery provides a GrpcClientSettings instance
        // that uses the ServiceDiscovery in the ActorSystem
        val settings = GrpcClientSettings.usingServiceDiscovery("a-downstream-service")(actorSystem)
        settings.serviceDiscovery should not be null
      } finally TestKit.shutdownActorSystem(actorSystem)
    }
  }

  override def afterAll(): Unit = {
    TestKit.shutdownActorSystem(sys)
    super.afterAll()
  }
}
class FakeServiceDiscovery extends ServiceDiscovery {
  override def lookup(lookup: Lookup, resolveTimeout: FiniteDuration): Future[Resolved] = ???
}
