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
import java.security.SecureRandom
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.{ KeyManager, SSLContext, SSLEngine, TrustManager }

import scala.concurrent.duration.{ DurationLong, FiniteDuration }
import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.jdk.FutureConverters._
import scala.util.control.NonFatal
import scala.util.{ Failure, Success }

import io.grpc.{ CallOptions, MethodDescriptor, Status, StatusRuntimeException }

import org.apache.pekko
import pekko.actor.ClassicActorSystemProvider
import pekko.annotation.InternalApi
import pekko.discovery.Lookup
import pekko.event.LoggingAdapter
import pekko.grpc.GrpcProtocol.GrpcProtocolReader
import pekko.grpc.scaladsl.headers
import pekko.grpc.scaladsl.headers.PercentEncoding
import pekko.grpc.{ GrpcClientSettings, GrpcResponseMetadata, GrpcSingleResponse, ProtobufSerializer, SSLContextUtils }
import pekko.http.scaladsl.model.HttpEntity.{ Chunk, Chunked, LastChunk, Strict }
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.http.scaladsl.settings.ClientConnectionSettings
import pekko.http.scaladsl.util.FastFuture
import pekko.http.scaladsl.{ ClientTransport, ConnectionContext, Http, HttpsConnectionContext }
import pekko.stream.scaladsl.{ Keep, Sink, Source }
import pekko.stream.{ Materializer, QueueOfferResult }
import pekko.util.ByteString
import pekko.{ Done, NotUsed }

/**
 * INTERNAL API
 */
@InternalApi
object PekkoHttpClientUtils {

  private val RpcMethodName =
    java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*/[A-Za-z_][A-Za-z0-9_]*")

  /**
   * INTERNAL API
   */
  @InternalApi
  def createChannel(settings: GrpcClientSettings, log: LoggingAdapter)(
      implicit sys: ClassicActorSystemProvider): InternalChannel = {
    implicit val ec = sys.classicSystem.dispatcher

    log.debug("Creating gRPC client channel")

    // https://github.com/grpc/grpc/blob/master/doc/compression.md
    // since a client can't assume what algorithms a server supports, the
    // compression setting defaults to no compression.
    // Configuring compression per call could be a future power API feature.
    implicit val writer = GrpcProtocolNative.newWriter(
      settings.compression.flatMap(Codecs.byName).getOrElse(Identity))

    // TODO FIXME adapt to new API's for discovery, loadbalancing etc
    // https://github.com/akka/akka-grpc/issues/1196
    // https://github.com/akka/akka-grpc/issues/1197

    @volatile var roundRobin: Int = 0
    val lookedUpBefore = new AtomicBoolean(false)
    val clientConnectionSettings =
      ClientConnectionSettings(sys).withTransport(ClientTransport.withCustomResolver((host, _) => {
        checkAuthority(host, settings)
        // the same lookup as the netty backend makes, see PekkoDiscoveryNameResolver
        val lookup = Lookup(settings.serviceName, settings.servicePortName, settings.serviceProtocol)
        // Every lookup after the first is for a connection that replaces one that failed or was closed.
        // The discovery method is then asked to resolve again rather than answer from its cache, as a
        // cached answer may be what led to the lost connection.
        val query = if (lookedUpBefore.getAndSet(true)) lookup.withDiscardCache else lookup
        settings.serviceDiscovery.lookup(query, settings.resolveTimeout).map { resolved =>
          if (resolved.addresses.isEmpty)
            throw new IllegalStateException(
              s"Service discovery for '${settings.serviceName}' returned no addresses")
          // quasi-roundrobin is nicer than random selection: somewhat lower chance of making
          // an 'unlucky choice' multiple times in a row.
          roundRobin += 1
          val target = resolved.addresses(math.abs(roundRobin % resolved.addresses.size))
          target.address match {
            case Some(address) =>
              new InetSocketAddress(address, target.port.getOrElse(settings.defaultPort))
            case None =>
              new InetSocketAddress(target.host, target.port.getOrElse(settings.defaultPort))
          }
        }
      }))

    val builder = Http()
      .connectionTo(settings.overrideAuthority.getOrElse(settings.serviceName))
      .withClientConnectionSettings(clientConnectionSettings)

    val http2client =
      if (settings.useTls) {
        builder.withCustomHttpsConnectionContext(connectionContext(settings, log)).managedPersistentHttp2()
      } else {
        builder.managedPersistentHttp2WithPriorKnowledge()
      }

    val (queue, doneFuture) =
      Source
        .queue[HttpRequest](4242)
        .via(http2client)
        .toMat(Sink.foreach { res =>
          res.attribute(ResponsePromise.Key).get.promise.trySuccess(res)
        })(Keep.both)
        .run()

    def singleRequest(request: HttpRequest): Future[HttpResponse] = {
      val p = Promise[HttpResponse]()
      queue.offer(request.addAttribute(ResponsePromise.Key, ResponsePromise(p))) match {
        case QueueOfferResult.Enqueued =>
          p.future
        case QueueOfferResult.Dropped =>
          Future.failed(
            new StatusRuntimeException(
              Status.RESOURCE_EXHAUSTED.withDescription("Too many concurrent requests, buffer is full")))
        case QueueOfferResult.QueueClosed =>
          Future.failed(new StatusRuntimeException(Status.UNAVAILABLE.withDescription("Request queue closed")))
        case QueueOfferResult.Failure(cause) =>
          Future.failed(new StatusRuntimeException(Status.UNAVAILABLE.withCause(cause)))
      }
    }

    implicit def serializerFromMethodDescriptor[I, O](descriptor: MethodDescriptor[I, O]): ProtobufSerializer[I] =
      descriptor.getRequestMarshaller.asInstanceOf[WithProtobufSerializer[I]].protobufSerializer

    implicit def deserializerFromMethodDescriptor[I, O](descriptor: MethodDescriptor[I, O]): ProtobufSerializer[O] =
      descriptor.getResponseMarshaller.asInstanceOf[WithProtobufSerializer[O]].protobufSerializer

    new InternalChannel() {
      override def shutdown(): Unit = queue.complete()

      override def done: Future[Done] = doneFuture

      override def invoke[I, O](
          request: I,
          headers: MetadataImpl,
          descriptor: MethodDescriptor[I, O],
          options: CallOptions): Future[O] =
        invokeWithMetadata(request, headers, descriptor, options).map(_.value)

      override def invokeWithMetadata[I, O](
          request: I,
          headers: MetadataImpl,
          descriptor: MethodDescriptor[I, O],
          options: CallOptions): Future[GrpcSingleResponse[O]] = {
        val src =
          invokeWithMetadata(Source.single(request), headers, descriptor, streamingResponse = false, options)
        val (metadataFuture, resultFuture) = src.toMat(Sink.head)(Keep.both).run()
        metadataFuture.zip(resultFuture).map {
          case (metadata, result) =>
            new GrpcSingleResponse[O] {
              def value: O = result

              def getValue(): O = result

              def headers = metadata.headers

              def getHeaders() = metadata.getHeaders()

              def trailers = metadata.trailers

              def getTrailers() = metadata.getTrailers()
            }
        }
      }

      override def invokeWithMetadata[I, O](
          source: Source[I, NotUsed],
          headers: MetadataImpl,
          descriptor: MethodDescriptor[I, O],
          streamingResponse: Boolean,
          options: CallOptions): Source[O, Future[GrpcResponseMetadata]] = {
        implicit val serializer: ProtobufSerializer[I] = descriptor
        val deserializer: ProtobufSerializer[O] = descriptor
        val scheme = if (settings.useTls) "https" else "http"
        val rpcMethod = descriptor.getFullMethodName
        val httpRequest = GrpcRequestHelpers(
          Uri(
            s"${scheme}://${settings.overrideAuthority.getOrElse(settings.serviceName)}/" +
            rpcMethod),
          GrpcEntityHelpers.metadataHeaders(headers.entries) ++ timeoutHeader(options),
          source)
        applyDeadline(
          responseToSourceWithDiagnostics(
            singleRequest(httpRequest),
            deserializer,
            settings.maxInboundMessageSize,
            streamingResponse,
            rpcMethod,
            log),
          options)
      }
    }
  }

  /**
   * INTERNAL API
   *
   * The `grpc-timeout` header for a call, so the server can stop work the client has given up
   * on. `applyDeadline` only bounds the wait on this side; without this header the server has
   * no way to know there is a deadline at all.
   *
   * An expired deadline sends no header: `applyDeadline` fails such a call outright, and a
   * zero or negative timeout is not representable on the wire.
   */
  @InternalApi
  private[internal] def timeoutHeader(options: CallOptions): List[HttpHeader] =
    Option(options.getDeadline) match {
      case None           => Nil
      case Some(deadline) =>
        val remaining = deadline.timeRemaining(TimeUnit.NANOSECONDS)
        if (remaining <= 0) Nil
        else List(headers.`Timeout`(FiniteDuration(remaining, TimeUnit.NANOSECONDS)))
    }

  /**
   * INTERNAL API
   */
  @InternalApi
  private[internal] def applyDeadline[O](source: Source[O, Future[GrpcResponseMetadata]], options: CallOptions)
      : Source[O, Future[GrpcResponseMetadata]] = {
    val deadline = options.getDeadline
    if (deadline == null) source
    else {
      val remaining = deadline.timeRemaining(java.util.concurrent.TimeUnit.MILLISECONDS)
      if (remaining <= 0) {
        val ex = Status.DEADLINE_EXCEEDED
          .withDescription(s"Deadline expired ${-remaining} ms ago")
          .asRuntimeException()
        Source.failed(ex).mapMaterializedValue(_ => Future.failed(ex))
      } else {
        source.completionTimeout(remaining.millis).recoverWithRetries(
          1,
          {
            case _: pekko.stream.CompletionTimeoutException =>
              val ex = Status.DEADLINE_EXCEEDED
                .withDescription(s"Deadline of ${remaining}ms exceeded")
                .asRuntimeException()
              Source.failed(ex)
          })
      }
    }
  }

  /**
   * INTERNAL API
   *
   * Checks that the host being resolved is the authority this client was configured for.
   *
   * An `IllegalArgumentException` rather than `assert`: an `AssertionError` is an `Error`, so it
   * passes through handlers that catch `Exception`, and `assert` is elided entirely under
   * `-Xdisable-assertions`, which is the calling application's compiler flag to set rather than
   * ours. The message names both hosts, where `assert` reported only "assertion failed".
   */
  @InternalApi
  private[internal] def checkAuthority(host: String, settings: GrpcClientSettings): Unit =
    settings.overrideAuthority.foreach { authority =>
      if (host != authority)
        throw new IllegalArgumentException(
          s"Unexpected host [$host] for gRPC client '${settings.serviceName}', " +
          s"expected the configured override-authority [$authority]")
    }

  /**
   * INTERNAL API
   *
   * The `SSLContext` to use for the pekko-http backend, from the explicitly configured context,
   * the configured trust manager, or the JVM default.
   *
   * When `minimum-tls-version` is set the context is wrapped so that every `SSLEngine` it
   * creates enables only protocols at or above that version. Applying it here rather than at
   * one of the call sites means both the verifying and the `verify-hostname = false`
   * connection contexts inherit the floor.
   */
  @InternalApi
  private[grpc] def sslContextFor(settings: GrpcClientSettings): SSLContext = {
    val base = settings.sslContext.getOrElse {
      settings.trustManager match {
        case None               => SSLContext.getDefault
        case Some(trustManager) =>
          val ctx: SSLContext = SSLContext.getInstance("TLS")
          ctx.init(Array[KeyManager](), Array[TrustManager](trustManager), new SecureRandom)
          ctx
      }
    }
    settings.minimumTlsVersion.fold(base)(SSLContextUtils.withMinimumTlsVersion(base, _))
  }

  /**
   * INTERNAL API
   *
   * Builds the `SSLEngine` used when hostname verification is switched off.
   *
   * Client mode has to be set here: `Http.sslTlsStage` leaves the engine entirely to this
   * function, so nothing downstream would set it on the HTTP/1.1 path.
   */
  @InternalApi
  private[grpc] def insecureSslEngineCreator(sslContext: SSLContext): (String, Int) => SSLEngine =
    (hostname, port) => {
      val engine = sslContext.createSSLEngine(hostname, port)
      engine.setUseClientMode(true)
      engine
    }

  /**
   * INTERNAL API
   *
   * The HTTPS connection context for the pekko-http backend.
   *
   * When hostname verification is on (the default) this delegates to
   * `ConnectionContext.httpsClient(SSLContext)`, which sets both client mode and the `https`
   * endpoint identification algorithm. Hand-rolling that is what the opt-out path is for:
   * `ConnectionContext.httpsClient((host, port) => ...)` is `@ApiMayChange` and documented as
   * leaving SNI and hostname verification to the caller, so the secure default should not
   * depend on us reproducing it correctly.
   */
  @InternalApi
  private[grpc] def connectionContext(settings: GrpcClientSettings, log: LoggingAdapter): HttpsConnectionContext = {
    val sslContext = sslContextFor(settings)
    if (settings.verifyHostname) ConnectionContext.httpsClient(sslContext)
    else {
      log.warning(
        "TLS hostname verification is disabled for pekko-http client '{}'. " +
        "This is insecure and should only be used for testing. " +
        "Remove verify-hostname = false from your configuration to restore the default. " +
        "Note: the netty backend always verifies hostnames.",
        settings.serviceName)
      ConnectionContext.httpsClient(insecureSslEngineCreator(sslContext))
    }
  }

  /**
   * INTERNAL API
   */
  @InternalApi
  def responseToSource[O](
      response: Future[HttpResponse],
      deserializer: ProtobufSerializer[O],
      maxInboundMessageSize: Int = AbstractGrpcProtocol.DefaultMaxInboundMessageSize,
      streamingResponse: Boolean = false)(
      implicit ec: ExecutionContext,
      mat: Materializer): Source[O, Future[GrpcResponseMetadata]] =
    responseToSourceWithDiagnostics(response, deserializer, maxInboundMessageSize, streamingResponse, "",
      pekko.event.NoLogging)

  private def responseToSourceWithDiagnostics[O](
      response: Future[HttpResponse],
      deserializer: ProtobufSerializer[O],
      maxInboundMessageSize: Int,
      streamingResponse: Boolean,
      rpcMethod: String,
      log: LoggingAdapter)(
      implicit ec: ExecutionContext,
      mat: Materializer): Source[O, Future[GrpcResponseMetadata]] = {
    Source.lazyFutureSource[O, Future[GrpcResponseMetadata]](() => {
      response.map { response =>
        {
          if (response.status != StatusCodes.OK) {
            response.entity.discardBytes()
            val failure = mapToStatusException(response, Seq.empty, rpcMethod, log)
            Source.failed(failure).mapMaterializedValue(_ => FastFuture.failed(failure))
          } else {
            Codecs.detect(response) match {
              case Success(codec) =>
                implicit val reader: GrpcProtocolReader =
                  GrpcProtocolNative.newReader(codec, maxInboundMessageSize)
                val trailerPromise = Promise[Seq[HttpHeader]]()
                // Completed with success or failure based on grpc-status and grpc-message trailing headers
                val completionFuture: Future[Unit] =
                  trailerPromise.future.flatMap(trailers => parseResponseStatus(response, trailers, rpcMethod, log))

                val responseData =
                  response.entity match {
                    case Chunked(_, chunks) =>
                      chunks
                        .map {
                          case Chunk(data, _) =>
                            data
                          case LastChunk(_, trailer) =>
                            trailerPromise.trySuccess(trailer)
                            ByteString.empty
                        }
                        .watchTermination((_, done) =>
                          done.onComplete(_ => trailerPromise.trySuccess(Seq.empty)))
                    case Strict(_, data) =>
                      val rawTrailers =
                        response.attribute(AttributeKeys.trailer).map(_.headers).getOrElse(Seq.empty)
                      val trailers = rawTrailers.map(h => RawHeader(h._1, h._2))
                      trailerPromise.success(trailers)
                      Source.single[ByteString](data)
                    case _ =>
                      response.entity.discardBytes()
                      throw mapToStatusException(response, Seq.empty, rpcMethod, log)
                  }
                val baseFlow = responseData
                  // This never adds any data to the stream, but makes sure it fails with the correct error code if applicable
                  .concat(
                    Source
                      .maybe[ByteString]
                      .mapMaterializedValue(promise => promise.completeWith(completionFuture.map(_ => None))))
                val flow =
                  if (streamingResponse) {
                    // Cancellation must reach the server, otherwise the server stream is never stopped
                    baseFlow
                  } else {
                    // Make sure we continue reading to get the trailing header even if we're no longer interested in the rest of the body
                    baseFlow.via(new CancellationBarrierGraphStage)
                  }
                flow
                  .via(reader.dataFrameDecoder)
                  .map(deserializer.deserialize)
                  .mapMaterializedValue(_ =>
                    FastFuture.successful(new GrpcResponseMetadata() {
                      override def headers: pekko.grpc.scaladsl.Metadata =
                        new HeaderMetadataImpl(response.headers)

                      override def getHeaders(): pekko.grpc.javadsl.Metadata =
                        new JavaMetadataImpl(new HeaderMetadataImpl(response.headers))

                      override def trailers: Future[pekko.grpc.scaladsl.Metadata] =
                        trailerPromise.future.map(new HeaderMetadataImpl(_))

                      override def getTrailers(): CompletionStage[pekko.grpc.javadsl.Metadata] =
                        trailerPromise.future
                          .map[pekko.grpc.javadsl.Metadata](h =>
                            new JavaMetadataImpl(new HeaderMetadataImpl(h)))
                          .asJava
                    }))
              case Failure(e) =>
                Source.failed[O](e).mapMaterializedValue(_ => FastFuture.failed(e))
            }
          }
        }
      }
    })
  }.mapMaterializedValue(_.flatten)

  private def parseResponseStatus(
      response: HttpResponse,
      trailers: Seq[HttpHeader],
      rpcMethod: String,
      log: LoggingAdapter): Future[Unit] = {
    val allHeaders = response.headers ++ trailers
    allHeaders.find(_.name == "grpc-status").map(_.value) match {
      case Some("0") =>
        FastFuture.successful(())
      case _ =>
        FastFuture.failed(mapToStatusException(response, trailers, rpcMethod, log))
    }
  }

  private def mapToStatusException(
      response: HttpResponse,
      trailers: Seq[HttpHeader],
      rpcMethod: String,
      log: LoggingAdapter): StatusRuntimeException = {
    val allHeaders = response.headers ++ trailers
    val metadata: io.grpc.Metadata = metadataOf(allHeaders)
    val status = allHeaders.find(_.name == "grpc-status").map(_.value) match {
      case None =>
        mapHttpStatus(response).withDescription("No grpc-status found")
      case Some(statusCode) =>
        // grpc-message travels UTF-8 percent-encoded on the wire, so it has to be decoded
        // before it reaches the caller. The server side encodes it in `Status-Message`.
        val description =
          allHeaders.find(_.name == "grpc-message").map(h => PercentEncoding.Decoder.decode(h.value))
        statusCodeOf(statusCode) match {
          case Some(code) =>
            Status.fromCodeValue(code).withDescription(description.orNull)
          case None =>
            // a peer that sends a non-numeric grpc-status is broken, but that is a protocol
            // error to report, not an exception to throw at the caller
            Status.INTERNAL.withDescription(s"Invalid grpc-status [$statusCode] in response")
        }
    }
    // The URI and response details may be sensitive. Log only a protobuf service/method
    // identifier and the status code, and keep the original exception unchanged.
    if (log.isDebugEnabled && RpcMethodName.matcher(rpcMethod).matches())
      log.debug("gRPC call [{}] failed with status [{}]", rpcMethod, status.getCode)
    new StatusRuntimeException(status, metadata)
  }

  /**
   * The response metadata, or empty metadata if a header cannot be represented.
   *
   * Binary headers are base64-decoded here, which throws on a malformed value. That is
   * reachable from any peer, and it happens while building the metadata for an error that is
   * already being reported, so it must not replace that error with an exception of its own.
   */
  private def metadataOf(allHeaders: Seq[HttpHeader]): io.grpc.Metadata =
    try new MetadataImpl(new HeaderMetadataImpl(allHeaders).asList).toGoogleGrpcMetadata()
    catch {
      case NonFatal(_) => new io.grpc.Metadata()
    }

  private def statusCodeOf(value: String): Option[Int] =
    try Some(value.toInt)
    catch {
      case _: NumberFormatException => None
    }

  /**
   * See https://github.com/grpc/grpc/blob/master/doc/http-grpc-status-mapping.md
   */
  private def mapHttpStatus(response: HttpResponse): Status = {
    response.status match {
      case StatusCodes.BadRequest         => Status.INTERNAL
      case StatusCodes.Unauthorized       => Status.UNAUTHENTICATED
      case StatusCodes.Forbidden          => Status.PERMISSION_DENIED
      case StatusCodes.NotFound           => Status.UNIMPLEMENTED
      case StatusCodes.TooManyRequests    => Status.UNAVAILABLE
      case StatusCodes.BadGateway         => Status.UNAVAILABLE
      case StatusCodes.ServiceUnavailable => Status.UNAVAILABLE
      case StatusCodes.GatewayTimeout     => Status.UNAVAILABLE
      case _                              => Status.UNKNOWN
    }
  }

  case class ResponsePromise(promise: Promise[HttpResponse]) extends RequestResponseAssociation
  object ResponsePromise {
    val Key = AttributeKey[ResponsePromise]("association-handle")
  }
}
