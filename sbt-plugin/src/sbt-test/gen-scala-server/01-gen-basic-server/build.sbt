/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

scalacOptions += "-Xfatal-warnings"

scalaVersion := "2.13.18"

enablePlugins(PekkoGrpcPlugin)

// TODO remove this resolver when Pekko HTTP 2.1.0 is released
resolvers += Resolver.ApacheMavenStagingRepo

assembly / assemblyMergeStrategy := {
  // https://github.com/akka/akka/issues/29456
  case PathList("google", "protobuf", _*) => MergeStrategy.discard
  case PathList("META-INF", _*)           => MergeStrategy.discard
  case x                                  =>
    val oldStrategy = (assembly / assemblyMergeStrategy).value
    oldStrategy(x)
}
