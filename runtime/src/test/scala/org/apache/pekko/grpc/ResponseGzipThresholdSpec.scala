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

package org.apache.pekko.grpc

import java.util.concurrent.{ CompletableFuture, TimeUnit }
import java.util.zip.GZIPInputStream

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration._

import com.google.protobuf.StringValue
import com.typesafe.config.ConfigFactory
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.grpc.GrpcProtocol.DataFrame
import pekko.grpc.internal.{ GrpcProtocolNative, GrpcProtocolWeb }
import pekko.http.scaladsl.model.HttpEntity.{ Chunked, LastChunk, Strict }
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.model.{ HttpEntity, HttpRequest, HttpResponse }
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.testkit.TestKit
import pekko.util.ByteString

class ResponseGzipThresholdSpec extends TestKit(ActorSystem()) with AnyWordSpecLike with Matchers
    with BeforeAndAfterAll {
  override def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  private val serializer: ProtobufSerializer[StringValue] =
    new javadsl.GoogleProtobufSerializer(StringValue.parser())

  // A one-byte field tag and a one-byte length give serialized sizes of 3, 4 and 5.
  private val small = StringValue.of("a")
  private val exact = StringValue.of("ab")
  private val large = StringValue.of("abc")
  private val configured = GrpcServerSettings.fromConfig(ConfigFactory.parseString("response-gzip-min-size = 4"))
  private val request = HttpRequest(entity = HttpEntity.Strict(GrpcProtocolNative.contentType, ByteString.empty))

  private def unary(accept: String, settings: GrpcServerSettings, message: StringValue): Seq[HttpResponse] = {
    val req = request.addHeader(RawHeader("grpc-accept-encoding", accept))
    val scalaReply = scaladsl.GrpcMarshalling.negotiated(req, settings,
      (_, writer) => Future.successful(scaladsl.GrpcMarshalling.marshal(message)(serializer, writer, system)))
    val javaReply = javadsl.GrpcMarshalling.negotiated(req, settings,
      (_, writer) =>
        CompletableFuture.completedFuture(javadsl.GrpcMarshalling.marshal(message, serializer, writer, system)))
    Seq(Await.result(scalaReply.get, 3.seconds),
      javaReply.get.toCompletableFuture.get(3, TimeUnit.SECONDS).asInstanceOf[HttpResponse])
  }

  private def encoding(response: HttpResponse): String =
    response.headers.find(_.is("grpc-encoding")).get.value()

  private def check(data: ByteString, flag: Int, expected: StringValue): Unit = {
    data.head.toInt shouldBe flag
    data.asByteBuffer.getInt(1) shouldBe (data.size - 5)
    val payload = data.drop(5).asInputStream
    val in = if (flag == 1) new GZIPInputStream(payload) else payload
    try StringValue.parseFrom(in) shouldBe expected
    finally in.close()
  }

  "Native gzip responses" should {
    "keep compressing small messages by default, including when the key is absent" in {
      Seq(GrpcServerSettings(system), GrpcServerSettings.fromConfig(ConfigFactory.empty())).foreach { settings =>
        settings.responseGzipMinSize shouldBe 0
        unary("gzip", settings, small).foreach { response =>
          encoding(response) shouldBe "gzip"
          check(response.entity.asInstanceOf[Strict].data, 1, small)
        }
      }
    }

    "preserve identity when it is the first supported encoding" in {
      unary("identity,gzip", configured, large).foreach { response =>
        encoding(response) shouldBe "identity"
        check(response.entity.asInstanceOf[Strict].data, 0, large)
      }
    }

    "apply the cutoff to the serialized message, excluding the frame header" in {
      val settings = GrpcServerSettings.create(system).withResponseGzipMinSize(4)
        .withEnforceDeadline(false).withMaxInboundMessageSize(1024)
      settings.responseGzipMinSize shouldBe 4
      for ((message, flag) <- Seq(small -> 0, exact -> 1, large -> 1);
        response <- unary("gzip,identity", settings, message)) {
        encoding(response) shouldBe "gzip"
        check(response.entity.asInstanceOf[Strict].data, flag, message)
      }
    }

    "mix compressed and plain messages on one stream without changing its trailers" in {
      val req = request.addHeader(RawHeader("grpc-accept-encoding", "gzip,identity"))
      val messages = Source(List(small, exact, large, small))
      val scalaReply = scaladsl.GrpcMarshalling.negotiated(req, configured,
        (_, writer) => Future.successful(scaladsl.GrpcMarshalling.marshalStream(messages)(serializer, writer, system)))
      val javaReply = javadsl.GrpcMarshalling.negotiated(req, configured,
        (_, writer) =>
          CompletableFuture.completedFuture(
            javadsl.GrpcMarshalling.marshalStream(messages.asJava, serializer, writer, system)))
      val responses = Seq(Await.result(scalaReply.get, 3.seconds),
        javaReply.get.toCompletableFuture.get(3, TimeUnit.SECONDS).asInstanceOf[HttpResponse])
      responses.foreach { response =>
        encoding(response) shouldBe "gzip"
        val chunks = Await.result(response.entity.asInstanceOf[Chunked].chunks.runWith(Sink.seq), 3.seconds)
        chunks.size shouldBe 5
        check(chunks(0).data, 0, small)
        check(chunks(1).data, 1, exact)
        check(chunks(2).data, 1, large)
        check(chunks(3).data, 0, small)
        chunks.last.asInstanceOf[LastChunk].trailer.find(_.is("grpc-status")).get.value() shouldBe "0"
      }
    }

    "also handle already-serialized frames" in {
      val req = request.addHeader(RawHeader("grpc-accept-encoding", "gzip"))
      val writer = GrpcProtocol.negotiate(req, configured).get._2
      check(writer.encodeFrame(DataFrame(ByteString(small.toByteArray))).data, 0, small)
      check(writer.encodeFrame(DataFrame(ByteString(exact.toByteArray))).data, 1, exact)
    }

    "leave the existing fallback, deflate and gRPC-Web writers alone" in {
      val deflate = request.addHeader(RawHeader("grpc-accept-encoding", "deflate,gzip"))
      val web = request.withEntity(HttpEntity.Strict(GrpcProtocolWeb.contentType, ByteString.empty))
        .addHeader(RawHeader("grpc-accept-encoding", "gzip"))
      Seq(request, deflate, web).foreach { req =>
        (GrpcProtocol.negotiate(req, configured).get._2 should be).theSameInstanceAs(GrpcProtocol.negotiate(req).get._2)
      }
    }
  }
}
