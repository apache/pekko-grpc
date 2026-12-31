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

package org.apache.pekko.grpc.internal

import scala.annotation.nowarn

import org.apache.pekko
import pekko.grpc.GrpcProtocol._
import pekko.http.scaladsl.model.HttpEntity.{ Chunk, ChunkStreamPart, LastChunk }
import pekko.http.scaladsl.model.{
  AttributeKey,
  AttributeKeys,
  HttpEntity,
  HttpHeader,
  HttpProtocols,
  HttpResponse,
  StatusCodes,
  Trailer
}
import pekko.util.ByteString

/**
 * Implementation of the gRPC (`application/grpc+proto`) protocol:
 *
 * Protocol:
 *  - Data frames are encoded to a stream of `Chunk` as per the gRPC specification
 *  - Trailer frames are encoded to `LastChunk`, to be rendered into the underlying HTTP/2 transport
 */
object GrpcProtocolNative extends AbstractGrpcProtocol("grpc") {

  override protected def writer(codec: Codec) =
    AbstractGrpcProtocol.writer(this, codec, encodeFrame(codec, _), encodeDataToResponse(codec))

  // Keep gzip as the response encoding. Only the compressed flag and bytes of
  // each data frame vary; the negotiated writer still handles the trailers.
  private[grpc] def gzipWriterWithThreshold(minSize: Int): GrpcProtocolWriter = {
    val gzip = newWriter(Gzip)
    val plain = newWriter(Identity)
    def select(frame: OutboundFrame): GrpcProtocolWriter = frame match {
      case DataFrame(data) if data.length < minSize                                               => plain
      case DeferredDataFrame(element, serializer) if serializer.serializedSize(element) < minSize => plain
      case _                                                                                      => gzip
    }
    gzip.copy(
      encodeFrame = frame => select(frame).encodeFrame(frame),
      encodeDataToResponse = (frame, headers, trailer) => select(frame).encodeDataToResponse(frame, headers, trailer))
  }

  override protected def reader(codec: Codec, maxInboundMessageSize: Int): GrpcProtocolReader =
    AbstractGrpcProtocol.reader(codec, decodeFrame, maxInboundMessageSize = maxInboundMessageSize)

  @inline
  private def decodeFrame(@nowarn("msg=is never used") frameType: Int, data: ByteString) = DataFrame(data)

  @inline
  private def encodeFrame(codec: Codec, frame: OutboundFrame): ChunkStreamPart =
    frame match {
      case data: OutboundDataFrame => Chunk(AbstractGrpcProtocol.encodeDataFrame(codec, data))
      case TrailerFrame(headers)   => LastChunk(trailer = headers)
    }

  @inline
  private def encodeDataToResponse(
      codec: Codec)(frame: OutboundDataFrame, headers: Seq[HttpHeader], trailer: Trailer): HttpResponse =
    new HttpResponse(
      status = StatusCodes.OK,
      headers = headers,
      entity = HttpEntity(contentType, AbstractGrpcProtocol.encodeDataFrame(codec, frame)),
      protocol = HttpProtocols.`HTTP/1.1`,
      attributes = Map.empty[AttributeKey[?], Any].updated(AttributeKeys.trailer, trailer))

}
