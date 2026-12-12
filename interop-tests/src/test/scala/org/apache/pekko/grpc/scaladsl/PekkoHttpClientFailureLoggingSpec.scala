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

package org.apache.pekko.grpc.scaladsl

import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.concurrent.duration.DurationInt

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.ActorSystem
import pekko.event.Logging
import pekko.grpc.{ GrpcClientSettings, GrpcServiceException }
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{ HttpRequest, HttpResponse, StatusCodes }
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit.{ TestKit, TestProbe }
import com.typesafe.config.ConfigFactory
import example.myapp.helloworld.grpc.helloworld._
import io.grpc.{ Metadata => JavaMetadata, Status, StatusRuntimeException }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }
import org.scalatest.wordspec.AnyWordSpecLike

class PekkoHttpClientFailureLoggingSpec
    extends TestKit(
      ActorSystem(
        "PekkoHttpClientFailureLoggingSpec",
        ConfigFactory
          .parseString("""
              |pekko.loglevel = DEBUG
              |pekko.http.server.enable-http2 = on
              |pekko.http.client.http2.log-frames = off
              |""".stripMargin)
          .withFallback(ConfigFactory.load())))
    with AnyWordSpecLike
    with Matchers
    with BeforeAndAfterAll
    with ScalaFutures {

  implicit val ec: ExecutionContext = system.dispatcher
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(10, Seconds), Span(50, Millis))

  override def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  private def withClient(handler: HttpRequest => Future[HttpResponse])(check: GreeterServiceClient => Unit): Unit = {
    val binding = Http().newServerAt("127.0.0.1", 0).bind(handler).futureValue
    try {
      val client = GreeterServiceClient(
        GrpcClientSettings.connectToServiceAt("127.0.0.1", binding.localAddress.getPort)
          .withTls(false)
          .withBackend("pekko-http"))
      try check(client)
      finally client.close().futureValue
    } finally binding.unbind().futureValue
  }

  private def withLogProbe(check: TestProbe => Unit): Unit = {
    val probe = TestProbe()
    system.eventStream.subscribe(probe.ref, classOf[Logging.Debug])
    try check(probe)
    finally system.eventStream.unsubscribe(probe.ref)
  }

  private def failureMessage(probe: TestProbe): String =
    probe.fishForSpecificMessage(5.seconds) {
      case event: Logging.Debug if event.message.toString.startsWith("gRPC call [") => event.message.toString
    }

  "The Pekko HTTP gRPC client" should {

    "log a server-streaming failure without changing the description or trailing metadata" in {
      val reply = HelloReply(message = "first reply")
      val description = "temporarily unavailable"
      val trailers = new MetadataBuilder().addText("x-test-trailer", "preserved").build()
      val failAfterReply = Promise[HelloReply]()
      val handler = GreeterServiceHandler(new GreeterService {
        override def sayHello(in: HelloRequest): Future[HelloReply] = ???
        override def itKeepsTalking(in: Source[HelloRequest, NotUsed]): Future[HelloReply] = ???
        override def streamHellos(in: Source[HelloRequest, NotUsed]): Source[HelloReply, NotUsed] = ???
        override def itKeepsReplying(in: HelloRequest): Source[HelloReply, NotUsed] =
          Source.single(reply).concat(Source.future(failAfterReply.future))
      })

      withLogProbe { log =>
        withClient(handler) { client =>
          val subscriber = client.itKeepsReplying(HelloRequest.defaultInstance).runWith(TestSink[HelloReply]())
          subscriber.request(2).expectNext(reply)
          failAfterReply.failure(new GrpcServiceException(Status.UNAVAILABLE.withDescription(description), trailers))

          val failure = subscriber.expectError().asInstanceOf[StatusRuntimeException]
          failure.getStatus.getCode shouldBe Status.Code.UNAVAILABLE
          failure.getStatus.getDescription shouldBe description
          val key = JavaMetadata.Key.of("x-test-trailer", JavaMetadata.ASCII_STRING_MARSHALLER)
          failure.getTrailers.get(key) shouldBe "preserved"
          failureMessage(log) shouldBe
          "gRPC call [helloworld.GreeterService/ItKeepsReplying] failed with status [UNAVAILABLE]"
        }
      }
    }

    "log the logical method for an HTTP error without changing its gRPC status mapping" in {
      withLogProbe { log =>
        withClient(_ => Future.successful(HttpResponse(StatusCodes.NotFound))) { client =>
          val failure =
            client.sayHello(HelloRequest.defaultInstance).failed.futureValue.asInstanceOf[StatusRuntimeException]
          failure.getStatus.getCode shouldBe Status.Code.UNIMPLEMENTED
          failure.getStatus.getDescription shouldBe "No grpc-status found"
          failureMessage(log) shouldBe
          "gRPC call [helloworld.GreeterService/SayHello] failed with status [UNIMPLEMENTED]"
        }
      }
    }
  }
}
