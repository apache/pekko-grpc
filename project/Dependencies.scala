/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

package org.apache.pekko.grpc

import sbt._
import sbt.Keys._
import buildinfo.BuildInfo
import com.github.sbt.junit.jupiter.sbt.Import.JupiterKeys

object Dependencies {
  object Versions {
    // Update the .github workflows when these scala versions change
    val scala212 = "2.12.21"
    val scala213 = "2.13.18"
    val scala3 = "3.3.9"
    val scala3Next = "3.9.0"
    // The Scala 3 version used to build the sbt 2.x plugin. It must not be newer than the
    // Scala version sbt 2.x itself is built with (sbt 2.1.x uses 3.9.0), otherwise sbt cannot
    // read the plugin's TASTy files and loading a build that uses the plugin fails with
    // "Forward incompatible TASTy file". Keep in sync with sbt 2.x, not with scala3Next.
    // It must also not be older than the Scala version sbt-protoc's sbt 2.x artifact is built
    // with (sbt-protoc 1.1.0-RC3 is built with 3.9.0 for sbt 2.1.0).
    val scala3ForSbtPlugin = "3.9.0"

    // the order in the list is important because the head will be considered the default.
    val CrossScalaForLib = Seq(scala213, scala3)
    val CrossScalaForPlugin = Seq(scala212, scala3)
    val CrossScalaForSbtPlugin = Seq(scala212, scala3ForSbtPlugin)
    val CrossScalaAll = Seq(scala212, scala213, scala3)

    // We don't force Pekko updates because downstream projects can upgrade
    // themselves. For more information see
    // https://pekko.apache.org/docs/pekko/current/project/downstream-upgrade-strategy.html
    val pekko = PekkoCoreDependency.version
    val pekkoBinary = pekko.take(3)
    val pekkoHttp = PekkoHttpDependency.version
    val pekkoHttpBinary = pekkoHttp.take(3)

    val grpc = "1.86.0" // checked synced by VersionSyncCheckPlugin
    // Even referenced explicitly in the sbt-plugin's sbt-tests
    // If changing this, remember to update protoc plugin version to align in
    // maven-plugin/src/main/maven/plugin.xml and org.apache.pekko.grpc.sbt.PekkoGrpcPlugin
    val googleProtoc = "4.36.2" // checked synced by VersionSyncCheckPlugin
    val googleProtobufJava = "4.37.0"

    val scalaTest = "3.2.20"

    val maven = "3.10.2"

    // for the ML-KEM key exchange examples, which run as tests
    val bouncyCastle = "1.87"
    val conscrypt = "2.10.0"
  }

  object Compile {
    val scalapbCompilerPlugin = "com.thesamet.scalapb" %% "compilerplugin" % scalapb.compiler.Version.scalapbVersion
    val scalapbRuntime = ("com.thesamet.scalapb" %% "scalapb-runtime" % scalapb.compiler.Version.scalapbVersion)
      .exclude("io.grpc", "grpc-netty")
    val scalapbRuntimeProtobuf = "com.thesamet.scalapb" %% "scalapb-runtime" % scalapb.compiler.Version.scalapbVersion %
      "protobuf"

    val grpcCore = "io.grpc" % "grpc-core" % Versions.grpc
    val grpcProtobuf = "io.grpc" % "grpc-protobuf" % Versions.grpc
    val grpcNettyShaded = "io.grpc" % "grpc-netty-shaded" % Versions.grpc
    val grpcStub = "io.grpc" % "grpc-stub" % Versions.grpc

    // Excluding grpc-alts works around a complex resolution bug
    // Details are in https://github.com/akka/akka-grpc/pull/469
    val grpcInteropTesting = ("io.grpc" % "grpc-interop-testing" % Versions.grpc)
      .exclude("io.grpc", "grpc-alts")
      .exclude("io.grpc", "grpc-xds")
      .exclude("io.opentelemetry", "opentelemetry-exporter-prometheus")

    val slf4jApi = "org.slf4j" % "slf4j-api" % "2.0.20"
    val mavenPluginApi = "org.apache.maven" % "maven-plugin-api" % Versions.maven
    val mavenCore = "org.apache.maven" % "maven-core" % Versions.maven
    val protocJar = "io.github.blackrock" % "protoc-jar" % "3.0.0"

    val plexusBuildApi = "org.sonatype.plexus" % "plexus-build-api" % "0.0.7" % "optional"
  }

  object Test {
    final val Test = sbt.Test
    val scalaTest = "org.scalatest" %% "scalatest" % Versions.scalaTest % Test
    val scalaTestPlusJunit = "org.scalatestplus" %% "junit-4-13" % (Versions.scalaTest + ".0") % Test

    // for the ML-KEM key exchange examples, which run as tests
    val bcprov = "org.bouncycastle" % "bcprov-jdk18on" % Versions.bouncyCastle % Test
    val bctls = "org.bouncycastle" % "bctls-jdk18on" % Versions.bouncyCastle % Test
    val bcpkix = "org.bouncycastle" % "bcpkix-jdk18on" % Versions.bouncyCastle % Test
    val conscrypt = "org.conscrypt" % "conscrypt-openjdk-uber" % Versions.conscrypt % Test
  }

  // JUnit Jupiter dependencies - versions derived from the sbt-jupiter-interface plugin settings
  lazy val junitJupiterTestDeps: Def.Initialize[Seq[ModuleID]] = Def.setting {
    Seq(
      "com.github.sbt.junit" % "jupiter-interface" % JupiterKeys.jupiterVersion.value % sbt.Test,
      "org.junit.jupiter" % "junit-jupiter-api" % JupiterKeys.junitJupiterVersion.value % sbt.Test,
      "org.junit.jupiter" % "junit-jupiter-engine" % JupiterKeys.junitJupiterVersion.value % sbt.Test,
      "org.junit.platform" % "junit-platform-launcher" % JupiterKeys.junitPlatformVersion.value % sbt.Test)
  }

  object Runtime {
    val logback = "ch.qos.logback" % "logback-classic" % "1.6.8" % "runtime"
  }

  object Protobuf {
    val protobufJava = "com.google.protobuf" % "protobuf-java" % Versions.googleProtobufJava
    val googleCommonProtos = "com.google.protobuf" % "protobuf-java" % Versions.googleProtobufJava % "protobuf"
  }

  object Plugins {
    val sbtProtoc = "com.thesamet" % "sbt-protoc" % BuildInfo.sbtProtocVersion
    val sbt2Compat = "com.github.sbt" % "sbt2-compat" % "0.2.0"
  }

  private lazy val l = libraryDependencies

  lazy val codegen = l ++= Seq(
    Compile.scalapbCompilerPlugin,
    Protobuf.protobufJava, // or else scalapb pulls older version in transitively
    Compile.grpcProtobuf,
    Test.scalaTest)

  lazy val scalapbProtocPlugin = l ++= Seq(
    Compile.scalapbCompilerPlugin,
    Protobuf.protobufJava) // or else scalapb pulls older version in transitively

  lazy val runtime = l ++= Seq(
    Compile.scalapbRuntime,
    Protobuf.protobufJava, // or else scalapb pulls older version in transitively
    Compile.grpcProtobuf,
    Compile.grpcCore,
    Compile.grpcStub % Provided, // comes from the generators
    Compile.grpcNettyShaded,
    Test.scalaTest) ++ junitJupiterTestDeps.value

  lazy val mavenPlugin = l ++= Seq(
    Compile.slf4jApi,
    Compile.mavenPluginApi,
    Compile.mavenCore,
    Compile.protocJar,
    Compile.plexusBuildApi,
    Test.scalaTest)

  lazy val sbtPlugin = Seq(
    l += Compile.scalapbCompilerPlugin,
    // we depend on it in the settings of the plugin since we set keys of the sbt-protoc plugin
    addSbtPlugin(Plugins.sbtProtoc),
    addSbtPlugin(Plugins.sbt2Compat))

  lazy val interopTests = l ++= Seq(
    Compile.grpcInteropTesting,
    Compile.grpcInteropTesting % "protobuf", // gets the proto files for interop tests
    // grpc drags in an older protobuf-java; make sure the google/protobuf/*.proto we compile
    // against match the protobuf-java we run against
    Protobuf.googleCommonProtos,
    Runtime.logback,
    Test.scalaTest.withConfigurations(Some("compile"))) ++ Def.setting {
    Seq(
      "com.github.sbt.junit" % "jupiter-interface" % JupiterKeys.jupiterVersion.value % "compile",
      "org.junit.jupiter" % "junit-jupiter-api" % JupiterKeys.junitJupiterVersion.value % "compile",
      "org.junit.jupiter" % "junit-jupiter-engine" % JupiterKeys.junitJupiterVersion.value % "compile",
      "org.junit.platform" % "junit-platform-launcher" % JupiterKeys.junitPlatformVersion.value % "compile")
  }.value

  lazy val pluginTester = l ++= Seq(
    // usually automatically added by `suggestedDependencies`, which doesn't work with ReflectiveCodeGen
    Compile.grpcStub,
    Runtime.logback,
    Test.scalaTest,
    Test.scalaTestPlusJunit,
    Test.bcprov,
    Test.bctls,
    Test.bcpkix,
    Test.conscrypt,
    Protobuf.googleCommonProtos) ++ junitJupiterTestDeps.value

  lazy val benchmarks = l ++= Seq(
    Compile.scalapbRuntime,
    Compile.scalapbRuntimeProtobuf,
    Protobuf.protobufJava
  )
}
