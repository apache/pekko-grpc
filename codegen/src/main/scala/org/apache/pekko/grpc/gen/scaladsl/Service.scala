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

import scala.collection.immutable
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

  // These names affect the generated Scala API, not the proto RPC names used for dispatch.
  def requestMethodName(method: Method): String =
    methodAliases.get(method.grpcName).fold(method.nameSafe)(_._1)

  def liftedMethodName(method: Method): String =
    methodAliases.get(method.grpcName).fold(method.nameSafe)(_._2)

  private lazy val methodAliases: Map[String, (String, String)] = {
    // All streaming inputs erase to Source, regardless of their message type.
    def erasedParameter(method: Method): Option[String] =
      if (method.inputStreaming) None else Some(method.inputTypeUnboxed)

    val aliases = for {
      (name, group) <- methods.groupBy(_.nameSafe).iterator
      if group.lengthCompare(1) > 0 && group.exists(_.usesReservedMethodNameSuffix) && group.exists(_.name == name)
      overloads <- group.groupBy(erasedParameter).valuesIterator
      method <- overloads.iterator
    } yield {
      // A proto identifier cannot contain '-'. Its exact RPC spelling makes the Scala alias unique and stable.
      val alias = s"`$name-rpc-${method.grpcName}`"
      // Neither RPC owns an ambiguous signature. Keep only request overloads that can be distinguished by input type.
      val requestName = if (overloads.lengthCompare(1) == 0) name else alias
      method.grpcName -> (requestName -> alias)
    }
    aliases.toMap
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
