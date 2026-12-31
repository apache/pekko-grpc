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

package org.apache.pekko.grpc
import org.apache.pekko
import pekko.grpc.internal.{ Codecs, Deflate, GrpcProtocolNative, GrpcResponseHelpers, Gzip, Identity }
import pekko.grpc.scaladsl.headers
import pekko.http.scaladsl.model.{ HttpEntity, HttpRequest }
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.util.ByteString
import io.grpc.Status
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.scalatest.TryValues

class CodecsSpec extends AnyWordSpec with Matchers with TryValues {

  private def accept(encodings: String*): HttpRequest =
    HttpRequest(headers = Seq(headers.`Message-Accept-Encoding`(encodings.mkString(","))))

  private def enc(encodings: String*): HttpRequest =
    HttpRequest(headers = Seq(headers.`Message-Encoding`(encodings.mkString(","))))

  "Negotiating message encoding with remote client" should {

    "default to Identity if no encoding provided" in {
      Codecs.negotiate(HttpRequest()) should be(Identity)
    }

    "accept explicit Identity" in {
      Codecs.negotiate(accept(Identity.name)) should be(Identity)
    }

    "accept explicit Gzip" in {
      Codecs.negotiate(accept(Gzip.name)) should be(Gzip)
    }

    "use client preference with multiple known encodings" in {
      Codecs.negotiate(accept(Gzip.name, Identity.name)) should be(Gzip)
      Codecs.negotiate(accept(Identity.name, Gzip.name)) should be(Identity)
    }

    "use first known encoding" in {
      Codecs.negotiate(accept("xxxxx", Gzip.name, Identity.name)) should be(Gzip)
    }

    "use default encoding if unknown encodings specified" in {
      Codecs.negotiate(accept("xxxxx")) should be(Identity)
    }

    // Regression test: akka-grpc #1897 — request.header[T] silently returns None for
    // ModeledCustomHeader types, which would break compression negotiation.
    // Negotiation must recognize raw headers by name as well.
    "negotiate gzip from raw headers (not typed custom headers)" in {
      val request = HttpRequest(headers = Seq(RawHeader("grpc-accept-encoding", "gzip")))
      Codecs.negotiate(request) should be(Gzip)
    }

    "negotiate from raw headers with multiple encodings" in {
      val request = HttpRequest(headers = Seq(RawHeader("grpc-accept-encoding", "gzip,identity")))
      Codecs.negotiate(request) should be(Gzip)
    }

    "negotiate gzip when grpc-accept-encoding uses comma+space separators (as sent by grpc-go/grpc-python/grpcurl)" in {
      val request = HttpRequest(headers = Seq(RawHeader("grpc-accept-encoding", "snappy, gzip")))
      Codecs.negotiate(request) should be(Gzip)
    }

    "accept explicit Deflate" in {
      Codecs.negotiate(accept(Deflate.name)) should be(Deflate)
    }

    "respect the order of the client's encodings" in {
      Codecs.negotiate(accept(Deflate.name, Gzip.name)) should be(Deflate)
      Codecs.negotiate(accept(Gzip.name, Deflate.name)) should be(Gzip)
      // as sent by gRPC C-core based clients
      Codecs.negotiate(accept(Identity.name, Deflate.name, Gzip.name)) should be(Identity)
      Codecs.negotiate(accept("xxxxx", Deflate.name, Gzip.name)) should be(Deflate)
    }

    "respect the order of the client's encodings with comma+space separators" in {
      val request = HttpRequest(headers = Seq(RawHeader("grpc-accept-encoding", "deflate, gzip")))
      Codecs.negotiate(request) should be(Deflate)
    }

    "respect the order of encodings across multiple grpc-accept-encoding headers" in {
      val gzipInSecondHeader = HttpRequest(headers = Seq(
        RawHeader("grpc-accept-encoding", "xxxxx"),
        RawHeader("grpc-accept-encoding", "gzip")))
      Codecs.negotiate(gzipInSecondHeader) should be(Gzip)

      val request = HttpRequest(headers = Seq(
        RawHeader("grpc-accept-encoding", "xxxxx"),
        RawHeader("grpc-accept-encoding", "deflate, gzip")))
      Codecs.negotiate(request) should be(Deflate)

      val gzipFirst = HttpRequest(headers = Seq(
        RawHeader("grpc-accept-encoding", "gzip"),
        RawHeader("grpc-accept-encoding", "deflate")))
      Codecs.negotiate(gzipFirst) should be(Gzip)
    }

  }

  "Protocol negotiation" should {
    "choose the request and response codecs independently without changing the advertised order" in {
      Codecs.acceptEncoding shouldBe "gzip,deflate,identity"
      val request = HttpRequest(
        entity = HttpEntity.Strict(GrpcProtocolNative.contentType, ByteString.empty),
        headers = List(
          RawHeader("grpc-encoding", "gzip"),
          RawHeader("grpc-accept-encoding", "identity"),
          RawHeader("grpc-accept-encoding", "gzip")))
      val (reader, writer) = GrpcProtocol.negotiate(request).get
      reader.success.value.messageEncoding shouldBe Gzip
      writer.messageEncoding shouldBe Identity
    }

    "preserve ordering for a single value and a comma-separated field" in {
      for ((accepted, expected) <- Seq("gzip" -> Gzip, "gzip, identity" -> Gzip, "identity, gzip" -> Identity)) {
        val request = HttpRequest(
          entity = HttpEntity.Strict(GrpcProtocolNative.contentType, ByteString.empty),
          headers = List(RawHeader("grpc-accept-encoding", accepted)))
        val (reader, writer) = GrpcProtocol.negotiate(request).get
        reader.success.value.messageEncoding shouldBe Identity
        writer.messageEncoding shouldBe expected
      }
    }
  }

  "Detecting message encoding from remote" should {

    "default to Identity if not specified" in {
      Codecs.detect(HttpRequest()).success.value should be(Identity)
    }

    "accept explicit Identity" in {
      Codecs.detect(enc(Identity.name)).success.value should be(Identity)
    }

    "accept explicit Gzip" in {
      Codecs.detect(enc(Gzip.name)).success.value should be(Gzip)
    }

    "accept explicit Deflate" in {
      Codecs.detect(enc(Deflate.name)).success.value should be(Deflate)
    }

    "fail with unknown encoding" in {
      val detected = Codecs.detect(enc("xxxxxxx"))
      detected.failure.exception shouldBe a[GrpcServiceException]
      detected.failure.exception.asInstanceOf[GrpcServiceException].status.getCode should be(
        Status.UNIMPLEMENTED.getCode)
    }

    "list the supported encodings when failing with an unknown encoding" in {
      val exception = Codecs.detect(enc("xxxxxxx")).failure.exception.asInstanceOf[GrpcServiceException]

      exception.status.getDescription should include("xxxxxxx")
      exception.metadata.getText("grpc-accept-encoding") should be(Some("gzip,deflate,identity"))
      // and they reach the response the client gets
      val response = GrpcResponseHelpers.status(Trailers(exception.status, exception.metadata))(
        GrpcProtocolNative.newWriter(Identity))
      headers.`Message-Accept-Encoding`.findIn(response.headers).toSeq should be(Seq("gzip", "deflate", "identity"))
    }

    // Regression test: same as akka-grpc #1897 but for detect path
    "detect encoding from raw headers (not typed custom headers)" in {
      val request = HttpRequest(headers = Seq(RawHeader("grpc-encoding", "gzip")))
      Codecs.detect(request).success.value should be(Gzip)
    }
  }

}
