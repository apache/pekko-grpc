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

package example.myapp.helloworld

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.grpc.GrpcClientSettings
import org.apache.pekko.grpc.scaladsl.{ Metadata, SingleResponseRequestBuilder }
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.{ HttpRequest, HttpResponse }
import org.apache.pekko.stream.{ Materializer, SystemMaterializer }
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }
import org.scalatest.wordspec.AnyWordSpecLike

import example.myapp.helloworld.grpc.{
  HelloReply,
  HelloRequest,
  RpcNameCloseOnlyClient,
  RpcNameCollision,
  RpcNameCollisionClient,
  RpcNameCollisionHandler,
  RpcNameLiteralOnlyClient,
  RpcNameOverload,
  RpcNameOverloadClient,
  RpcNameOverloadHandler,
  RpcNamePair,
  RpcNamePairClient,
  RpcNamePairHandler,
  RpcNameStreamingCollision,
  RpcNameStreamingCollisionClient,
  RpcNameStreamingCollisionPowerApi,
  RpcNameStreamingCollisionPowerApiHandler
}

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

class RpcMethodNameCollisionSpec
    extends ScalaTestWithActorTestKit("pekko.http.server.enable-http2 = true")
    with AnyWordSpecLike
    with Matchers
    with ScalaFutures {

  override implicit val patienceConfig: PatienceConfig = PatienceConfig(Span(10, Seconds), Span(50, Millis))

  "Generated Scala RPC methods" should {
    "remove an ambiguous signature rather than change the wire RPC that an existing caller invokes" in {
      for (original <- List[Class[?]](classOf[RpcNameCloseOnlyClient], classOf[RpcNameLiteralOnlyClient])) {
        original.getMethod("closeMethod", classOf[HelloRequest]).getReturnType shouldBe classOf[Future[?]]
        original.getMethod("closeMethod").getReturnType shouldBe classOf[SingleResponseRequestBuilder[?, ?]]
      }
      for (extended <- List[Class[?]](classOf[RpcNamePairClient], classOf[RpcNameCollisionClient])) {
        intercept[NoSuchMethodException](extended.getMethod("closeMethod", classOf[HelloRequest]))
        intercept[NoSuchMethodException](extended.getMethod("closeMethod"))
      }
    }

    "keep both collision aliases bound to their original wire methods when CloseMethod2 is added" in {
      val server = new RpcNamePair with RpcNameCollision {
        override def `closeMethod-rpc-Close`(in: HelloRequest): Future[HelloReply] =
          Future.successful(HelloReply(s"close:${in.name}"))

        override def `closeMethod-rpc-CloseMethod`(in: HelloRequest): Future[HelloReply] =
          Future.successful(HelloReply(s"close method:${in.name}"))

        override def closeMethod2(in: HelloRequest): Future[HelloReply] =
          Future.successful(HelloReply(s"close method 2:${in.name}"))
      }

      val request = HelloRequest("hello")
      val before = withServer(RpcNamePairHandler(server)) { settings =>
        val client = RpcNamePairClient(settings)
        try {
          client.`closeMethod-rpc-Close`(request).futureValue.message shouldBe "close:hello"
          client.`closeMethod-rpc-Close`().invoke(request).futureValue.message shouldBe "close:hello"
          client.`closeMethod-rpc-CloseMethod`(request).futureValue.message shouldBe "close method:hello"
          client.`closeMethod-rpc-CloseMethod`().invoke(request).futureValue.message shouldBe "close method:hello"
        } finally client.close().futureValue
      }
      before shouldBe Vector("/helloworld.RpcNamePair/Close", "/helloworld.RpcNamePair/Close",
        "/helloworld.RpcNamePair/CloseMethod", "/helloworld.RpcNamePair/CloseMethod")

      val after = withServer(RpcNameCollisionHandler(server)) { settings =>
        val client = RpcNameCollisionClient(settings)
        try {
          client.`closeMethod-rpc-Close`(request).futureValue.message shouldBe "close:hello"
          client.`closeMethod-rpc-Close`().invoke(request).futureValue.message shouldBe "close:hello"
          client.`closeMethod-rpc-CloseMethod`(request).futureValue.message shouldBe "close method:hello"
          client.`closeMethod-rpc-CloseMethod`().invoke(request).futureValue.message shouldBe "close method:hello"
          client.closeMethod2(request).futureValue.message shouldBe "close method 2:hello"
          client.closeMethod2().invoke(request).futureValue.message shouldBe "close method 2:hello"
        } finally client.close().futureValue
      }

      after shouldBe Vector("/helloworld.RpcNameCollision/Close", "/helloworld.RpcNameCollision/Close",
        "/helloworld.RpcNameCollision/CloseMethod", "/helloworld.RpcNameCollision/CloseMethod",
        "/helloworld.RpcNameCollision/CloseMethod2", "/helloworld.RpcNameCollision/CloseMethod2")

      val descriptors = RpcNameCollision.MethodDescriptors
      descriptors.closeDescriptor.getFullMethodName shouldBe "helloworld.RpcNameCollision/Close"
      descriptors.closeMethodDescriptor.getFullMethodName shouldBe "helloworld.RpcNameCollision/CloseMethod"
      descriptors.closeMethod2Descriptor.getFullMethodName shouldBe "helloworld.RpcNameCollision/CloseMethod2"
    }

    "preserve request-bearing overloads and disambiguate only the lifted client methods" in {
      val server = new RpcNameOverload {
        override def closeMethod(in: HelloRequest): Future[HelloReply] =
          Future.successful(HelloReply(s"request:${in.name}"))

        override def closeMethod(in: HelloReply): Future[HelloReply] =
          Future.successful(HelloReply(s"reply:${in.message}"))
      }

      val request = HelloRequest("hello")
      val reply = HelloReply("hello")
      withServer(RpcNameOverloadHandler(server)) { settings =>
        val client = RpcNameOverloadClient(settings)
        try {
          client.closeMethod(request).futureValue.message shouldBe "request:hello"
          client.closeMethod(reply).futureValue.message shouldBe "reply:hello"
          client.`closeMethod-rpc-Close`().invoke(request).futureValue.message shouldBe "request:hello"
          client.`closeMethod-rpc-CloseMethod`().invoke(reply).futureValue.message shouldBe "reply:hello"
        } finally client.close().futureValue
      }
    }

    "disambiguate erased client-streaming signatures in the power API" in {
      implicit val materializer: Materializer = SystemMaterializer(system).materializer

      val server = new RpcNameStreamingCollisionPowerApi {
        override def `closeMethod-rpc-Close`(in: Source[HelloRequest, NotUsed], metadata: Metadata)
            : Future[HelloReply] =
          in.map(item => HelloReply(s"request:${item.name}:${metadata.getText("x-rpc-test").getOrElse("")}"))
            .runWith(Sink.last)

        override def `closeMethod-rpc-CloseMethod`(in: Source[HelloReply, NotUsed], metadata: Metadata)
            : Future[HelloReply] =
          in.map(item => HelloReply(s"reply:${item.message}:${metadata.getText("x-rpc-test").getOrElse("")}"))
            .runWith(Sink.last)
      }

      withServer(RpcNameStreamingCollisionPowerApiHandler(server)) { settings =>
        val client = RpcNameStreamingCollisionClient(settings)
        try {
          client.`closeMethod-rpc-Close`().addHeader("x-rpc-test", "first").invoke(Source.single(HelloRequest("one")))
            .futureValue.message shouldBe "request:one:first"
          client.`closeMethod-rpc-CloseMethod`().addHeader("x-rpc-test", "second").invoke(
            Source.single(HelloReply("two")))
            .futureValue.message shouldBe "reply:two:second"
        } finally client.close().futureValue
      }

      val descriptors = RpcNameStreamingCollision.MethodDescriptors
      descriptors.closeDescriptor.getFullMethodName shouldBe "helloworld.RpcNameStreamingCollision/Close"
      descriptors.closeMethodDescriptor.getFullMethodName shouldBe "helloworld.RpcNameStreamingCollision/CloseMethod"
    }
  }

  private def withServer(handler: HttpRequest => Future[HttpResponse])(
      run: GrpcClientSettings => Unit): Vector[String] = {
    val paths = new ConcurrentLinkedQueue[String]()
    val binding = Http().newServerAt("127.0.0.1", 0).bind { request =>
      paths.add(request.uri.path.toString)
      handler(request)
    }.futureValue
    try {
      run(GrpcClientSettings.connectToServiceAt("127.0.0.1", binding.localAddress.getPort).withTls(false))
      paths.iterator().asScala.toVector
    } finally binding.unbind().futureValue
  }
}
