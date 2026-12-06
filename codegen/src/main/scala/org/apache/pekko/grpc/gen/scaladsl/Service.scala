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

package org.apache.pekko.grpc.gen.scaladsl

import scala.collection.{ immutable, mutable }
import scala.jdk.CollectionConverters._
import com.google.protobuf.Descriptors._
import protocgen.CodeGenRequest
import scalapb.compiler.{ DescriptorImplicits, GeneratorParams }

case class Service(
    descriptor: String,
    packageName: String,
    name: String,
    grpcName: String,
    methods: immutable.Seq[Method],
    serverPowerApi: Boolean,
    usePlayActions: Boolean,
    options: com.google.protobuf.DescriptorProtos.ServiceOptions,
    comment: Option[String] = None,
    scalaCompatConstants: ScalaCompatConstants) {
  def serializers: Seq[Serializer] = (methods.map(_.deserializer) ++ methods.map(_.serializer)).distinct
  def packageDir = packageName.replace('.', '/')

  // These names affect only Scala source. Descriptors and handlers keep the proto RPC name.
  def requestMethodName(method: Method): String =
    methodAliases.get(method.grpcName).fold(method.nameSafe)(_._1)

  def liftedMethodName(method: Method): String =
    methodAliases.get(method.grpcName).fold(method.nameSafe)(_._2)

  private lazy val methodAliases: Map[String, (String, String)] = {
    val collisions = methods
      .groupBy(_.nameSafe)
      .iterator
      .filter {
        case (name, group) =>
          group.exists(_.name == name) && group.exists(_.usesReservedMethodNameSuffix)
      }
      .toVector
      .sortBy(_._1)

    if (collisions.isEmpty) Map.empty
    else {
      val occupied = mutable.Set.empty[String] ++ methods.iterator.map(_.nameSafe)

      def allocate(base: String): String = {
        var suffix = 2
        var candidate = s"$base$suffix"
        while (!occupied.add(candidate)) {
          suffix += 1
          candidate = s"$base$suffix"
        }
        candidate
      }

      val aliases = Map.newBuilder[String, (String, String)]
      collisions.foreach {
        case (name, group) =>
          val seenParameters = mutable.Set.empty[Option[String]]
          // Keep the literal RPC's name. A reserved RPC is using a fallback.
          group.sortBy(method => (method.usesReservedMethodNameSuffix, method.grpcName)).zipWithIndex.foreach {
            case (method, index) =>
              // All streaming inputs erase to Source, regardless of their message type.
              val parameter = if (method.inputStreaming) None else Some(method.inputTypeUnboxed)
              val requestName = if (seenParameters.add(parameter)) name else allocate(name)
              // Preserve existing server overloads. The client's no-arg methods cannot overload.
              val liftedName = if (index == 0 || requestName != name) requestName else allocate(name)
              aliases += method.grpcName -> (requestName -> liftedName)
          }
      }
      aliases.result()
    }
  }
}

object Service {
  def apply(
      request: CodeGenRequest,
      generatorParams: GeneratorParams,
      fileDesc: FileDescriptor,
      serviceDescriptor: ServiceDescriptor,
      serverPowerApi: Boolean,
      usePlayActions: Boolean): Service = {
    implicit val ops: DescriptorImplicits =
      DescriptorImplicits.fromCodeGenRequest(generatorParams, request)
    import ops._

    val serviceClassName = serviceDescriptor.getName

    Service(
      fileDesc.fileDescriptorObject.fullName + ".javaDescriptor",
      trimRootPackage(fileDesc.scalaPackage.fullName),
      serviceClassName,
      (if (fileDesc.getPackage.isEmpty) "" else fileDesc.getPackage + ".") + serviceDescriptor.getName,
      serviceDescriptor.getMethods.asScala.map(method => Method(method)).toList,
      serverPowerApi,
      usePlayActions,
      serviceDescriptor.getOptions,
      serviceDescriptor.comment,
      new ScalaCompatConstants(fileDesc.emitScala3Sources))
  }

  private def trimRootPackage(packageName: String): String = {
    val prefix = "_root_."
    if (packageName.startsWith(prefix)) packageName.substring(prefix.length)
    else packageName
  }
}
