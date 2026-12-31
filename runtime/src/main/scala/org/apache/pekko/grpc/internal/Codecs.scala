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

import scala.util.{ Failure, Success, Try }

import io.grpc.Status

import org.apache.pekko
import pekko.grpc.GrpcServiceException
import pekko.grpc.scaladsl.headers.{ `Message-Accept-Encoding`, `Message-Encoding` }
import pekko.grpc.scaladsl.{ Metadata, MetadataBuilder }
import pekko.http.javadsl.{ model => jm }
import pekko.http.scaladsl.{ model => sm }

object Codecs {
  // TODO should this list be made user-extensible?
  val supportedCodecs = Seq(Gzip, Deflate, Identity)
  private val supportedByName: Map[String, Codec] = supportedCodecs.map(c => c.name -> c).toMap

  /** The supported codec with this message encoding name, if any. */
  private[grpc] def byName(name: String): Option[Codec] = supportedByName.get(name)

  /** The `grpc-accept-encoding` value listing every supported encoding. */
  private[grpc] val acceptEncoding: String = supportedCodecs.map(_.name).mkString(",")

  private lazy val acceptEncodingMetadata: Metadata =
    new MetadataBuilder().addText(`Message-Accept-Encoding`.name, acceptEncoding).build()

  private def extractHeaders(request: jm.HttpMessage): Iterable[jm.HttpHeader] = {
    request match {
      case sReq: sm.HttpMessage =>
        sReq.headers
      case _ =>
        import scala.jdk.CollectionConverters._
        request.getHeaders.asScala
    }
  }

  /**
   * Determines the message encoding to use for a server response to a client.
   *
   * @param request the gRPC client request.
   * @return a codec to compress data frame bodies with: the first supported encoding in the order of the client's
   *         `grpc-accept-encoding` headers, or [[Identity]] if the client specifies no supported encoding.
   */
  def negotiate(request: jm.HttpRequest): Codec = {
    val headers = extractHeaders(request).iterator
    while (headers.hasNext) {
      val header = headers.next()
      if (header.is(`Message-Accept-Encoding`.name)) {
        val value = header.value()
        // A single supported value needs no CSV parsing. Otherwise let the header
        // parser handle lists and whitespace before considering the next field.
        val selected = supportedByName.get(value).orElse {
          new `Message-Accept-Encoding`(value).values.find(supportedByName.contains).map(supportedByName)
        }
        if (selected.isDefined) return selected.get
      }
    }
    Identity
  }

  /**
   * Determines the `Message-Encoding` specified in a message.
   *
   * @param message the gRPC message
   * @return the specified codec to uncompress data frame bodies with, [[Identity]] if no encoding was specified, or `Failure` if an unsupported encoding was specified.
   */
  def detect(message: jm.HttpMessage): Try[Codec] =
    detect(`Message-Encoding`.findIn(extractHeaders(message)))

  /**
   * Determines the `Message-Encoding` specified in a gRPC stream to be unmarshalled.
   *
   * @param encoding the specified message encoding.
   * @return the specified codec to uncompress data frame bodies with, [[Identity]] if no encoding was specified, or `Failure` if an unsupported encoding was specified.
   */
  def detect(encoding: Option[String]): Try[Codec] =
    encoding
      .map { codec =>
        supportedByName
          .get(codec)
          .map(Success(_))
          .getOrElse(Failure(new GrpcServiceException(
            Status.UNIMPLEMENTED.withDescription(s"Message Encoding $codec is not supported"),
            // the spec asks for the supported encodings here, so a client can fall back to one of them
            acceptEncodingMetadata)))
      }
      .getOrElse(Success(Identity))
}
