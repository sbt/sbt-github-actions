/*
 * Copyright 2020-2021 Daniel Spiewak
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package sbtghactions

import sbt.Keys._
import sbt.{given, _}

import java.nio.file.FileSystems
import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration

object GenerativePlugin extends AutoPlugin {

  override def requires = plugins.JvmPlugin
  override def trigger = allRequirements

  object autoImport extends GenerativeKeys {
    type WorkflowJob = sbtghactions.WorkflowJob
    val WorkflowJob = sbtghactions.WorkflowJob

    type JobContainer = sbtghactions.JobContainer
    val JobContainer = sbtghactions.JobContainer

    type WorkflowStep = sbtghactions.WorkflowStep
    val WorkflowStep = sbtghactions.WorkflowStep

    type RefPredicate = sbtghactions.RefPredicate
    val RefPredicate = sbtghactions.RefPredicate

    type Ref = sbtghactions.Ref
    val Ref = sbtghactions.Ref

    type UseRef = sbtghactions.UseRef
    val UseRef = sbtghactions.UseRef

    type PREventType = sbtghactions.PREventType
    val PREventType = sbtghactions.PREventType

    type MatrixInclude = sbtghactions.MatrixInclude
    val MatrixInclude = sbtghactions.MatrixInclude

    type MatrixExclude = sbtghactions.MatrixExclude
    val MatrixExclude = sbtghactions.MatrixExclude

    type Paths = sbtghactions.Paths
    val Paths = sbtghactions.Paths

    type JavaSpec = sbtghactions.JavaSpec
    val JavaSpec = sbtghactions.JavaSpec

    type Permissions = sbtghactions.Permissions
    val Permissions = sbtghactions.Permissions

    type PermissionScope = sbtghactions.PermissionScope
    val PermissionScope = sbtghactions.PermissionScope

    type PermissionValue = sbtghactions.PermissionValue
    val PermissionValue = sbtghactions.PermissionValue

    type Graalvm = sbtghactions.Graalvm
    val Graalvm = sbtghactions.Graalvm
  }

  import autoImport._

  private def indent(output: String, level: Int): String = {
    val space = (0 until level * 2).map(_ => ' ').mkString
    (space + output.replace("\n", s"\n$space")).replaceAll("""\n[ ]+\n""", "\n\n")
  }

  private def isSafeString(str: String): Boolean =
    !(str.indexOf(':') >= 0 ||    // pretend colon is illegal everywhere for simplicity
      str.indexOf('#') >= 0 ||    // same for comment
      str.indexOf('!') == 0 ||
      str.indexOf('*') == 0 ||
      str.indexOf('-') == 0 ||
      str.indexOf('?') == 0 ||
      str.indexOf('{') == 0 ||
      str.indexOf('}') == 0 ||
      str.indexOf('[') == 0 ||
      str.indexOf(']') == 0 ||
      str.indexOf(',') == 0 ||
      str.indexOf('|') == 0 ||
      str.indexOf('>') == 0 ||
      str.indexOf('@') == 0 ||
      str.indexOf('`') == 0 ||
      str.indexOf('"') == 0 ||
      str.indexOf('\'') == 0 ||
      str.indexOf('&') == 0)

  private def wrap(str: String): String =
    if (str.indexOf('\n') >= 0)
      "|\n" + indent(str, 1)
    else if (isSafeString(str))
      str
    else
      s"'${str.replace("'", "''")}'"

  def compileList(items: List[String], level: Int): String = {
    val rendered = items.map(wrap)
    if (rendered.map(_.length).sum < 40)   // just arbitrarily...
      rendered.mkString(" [", ", ", "]")
    else
      "\n" + indent(rendered.map("- " + _).mkString("\n"), level)
  }

  def compileListOfSimpleDicts(items: List[Map[String, String]]): String =
    items map { dict =>
      val rendered = dict map {
        case (key, value) => s"$key: $value"
      } mkString "\n"

      "-" + indent(rendered, 1).substring(1)
    } mkString "\n"

  def compilePREventType(tpe: PREventType): String = {
    import PREventType._

    tpe match {
      case Assigned => "assigned"
      case Unassigned => "unassigned"
      case Labeled => "labeled"
      case Unlabeled => "unlabeled"
      case Opened => "opened"
      case Edited => "edited"
      case Closed => "closed"
      case Reopened => "reopened"
      case Synchronize => "synchronize"
      case ReadyForReview => "ready_for_review"
      case Locked => "locked"
      case Unlocked => "unlocked"
      case ReviewRequested => "review_requested"
      case ReviewRequestRemoved => "review_request_removed"
    }
  }

  def compileRef(ref: Ref): String = ref match {
    case Ref.Branch(name) => s"refs/heads/$name"
    case Ref.Tag(name) => s"refs/tags/$name"
  }

  def compileBranchPredicate(target: String, pred: RefPredicate): String = pred match {
    case RefPredicate.Equals(ref) =>
      s"$target == '${compileRef(ref)}'"

    case RefPredicate.Contains(Ref.Tag(name)) =>
      s"(startsWith($target, 'refs/tags/') && contains($target, '$name'))"

    case RefPredicate.Contains(Ref.Branch(name)) =>
      s"(startsWith($target, 'refs/heads/') && contains($target, '$name'))"

    case RefPredicate.StartsWith(ref) =>
      s"startsWith($target, '${compileRef(ref)}')"

    case RefPredicate.EndsWith(Ref.Tag(name)) =>
      s"(startsWith($target, 'refs/tags/') && endsWith($target, '$name'))"

    case RefPredicate.EndsWith(Ref.Branch(name)) =>
      s"(startsWith($target, 'refs/heads/') && endsWith($target, '$name'))"
  }

  def compileEnvironment(environment: JobEnvironment): String =
    environment.url match {
      case Some(url) =>
        val fields = s"""name: ${wrap(environment.name)}
           |url: ${wrap(url.toString)}""".stripMargin
        s"""environment:
           |${indent(fields, 1)}""".stripMargin
      case None =>
        s"environment: ${wrap(environment.name)}"
    }

  def compileEnv(env: Map[String, String], prefix: String = "env", ignoreWhiteSpace: Boolean = false): String =
    if (env.isEmpty) {
      ""
    } else {
      val rendered = env map {
        case (key, value) =>
          val whitSpaceValidation = if(ignoreWhiteSpace) false else key.indexOf(' ') >= 0

          if (!isSafeString(key) || whitSpaceValidation)
            sys.error(s"'$key' is not a valid environment variable name")

          s"""$key: ${wrap(value)}"""
      }
s"""$prefix:
${indent(rendered.mkString("\n"), 1)}"""
    }

  def compilePermissionScope(permissionScope: PermissionScope): String = permissionScope match {
    case PermissionScope.Actions => "actions"
    case PermissionScope.Attestations => "attestations"
    case PermissionScope.Checks => "checks"
    case PermissionScope.Contents => "contents"
    case PermissionScope.Deployments => "deployments"
    case PermissionScope.IdToken => "id-token"
    case PermissionScope.Issues => "issues"
    case PermissionScope.Discussions => "discussions"
    case PermissionScope.Packages => "packages"
    case PermissionScope.Pages => "pages"
    case PermissionScope.PullRequests => "pull-requests"
    case PermissionScope.RepositoryProjects => "repository-projects"
    case PermissionScope.SecurityEvents => "security-events"
    case PermissionScope.Statuses => "statuses"
  }

  def compilePermissionsValue(permissionValue: PermissionValue): String = permissionValue match {
    case PermissionValue.Read => "read"
    case PermissionValue.Write => "write"
    case PermissionValue.None => "none"
  }

  def compilePermissions(permissions: Option[Permissions]): String = {
    permissions match {
      case Some(perms) =>
        val rendered = perms match {
          case Permissions.ReadAll => " read-all"
          case Permissions.WriteAll => " write-all"
          case Permissions.None => " {}"
          case Permissions.Specify(permMap) =>
            val map = permMap.map{
              case (key, value) =>
                s"${compilePermissionScope(key)}: ${compilePermissionsValue(value)}"
            }
            "\n" + indent(map.mkString("\n"), 1)
        }
        s"permissions:$rendered"

      case None => ""
    }
  }

  def compileTimeout(timeout: Option[FiniteDuration], prefix: String = ""): String = {
    timeout.map(_.toMinutes.toString).map(s"${prefix}timeout-minutes: " + _ + "\n").getOrElse("")
  }

  def compileStep(
    step: WorkflowStep,
    sbt: String,
    sbtStepPreamble: List[String] = WorkflowStep.DefaultSbtStepPreamble,
    declareShell: Boolean = false
  ): String = {
    import WorkflowStep._

    val renderedName = step.name.map(wrap).map("name: " + _ + "\n").getOrElse("")
    val renderedId = step.id.map(wrap).map("id: " + _ + "\n").getOrElse("")
    val renderedCond = step.cond.map(wrap).map("if: " + _ + "\n").getOrElse("")
    val renderedShell = if (declareShell) "shell: bash\n" else ""
    val renderedTimeout = compileTimeout(step.timeout)

    val renderedEnvPre = compileEnv(step.env)
    val renderedEnv = if (renderedEnvPre.isEmpty)
      ""
    else
      renderedEnvPre + "\n"

    val preamblePre = renderedName + renderedId + renderedCond + renderedEnv + renderedTimeout

    val preamble = if (preamblePre.isEmpty)
      ""
    else
      preamblePre

    val body = step match {
      case run: Run =>
        renderRunBody(run.commands, run.params, renderedShell)

      case sbtStep: Sbt =>
        import sbtStep.commands

        // Arguments starting with '-' (-D..., -J..., -v) are options for the sbt launcher, not
        // commands; inside the command string sbt would try to run them, so they stay separate.
        val (launcherOptions, sbtCommands) = (sbtStepPreamble ::: commands).partition(_.startsWith("-"))
        val renderedOptions = launcherOptions.map(o => if (o.indexOf(' ') >= 0) s"'$o'" else o)
        val multi = sbtCommands match {
          case x :: Nil => x
          case xs       => s"'${xs.mkString("; ")}'"
        }
        renderRunBody(
          commands = List((sbt :: renderedOptions ::: List(multi)).mkString(" ")),
          params = sbtStep.params,
          renderedShell = renderedShell
        )

      case use: Use =>
        import use.{ref, params}

        val decl = ref match {
          case UseRef.Public(owner, repo, ref) =>
            s"uses: $owner/$repo@$ref"

          case UseRef.Local(path) =>
            val cleaned = if (path.startsWith("./"))
              path
            else
              "./" + path

            s"uses: $cleaned"

          case UseRef.Docker(image, tag, Some(host)) =>
            s"uses: docker://$host/$image:$tag"

          case UseRef.Docker(image, tag, None) =>
            s"uses: docker://$image:$tag"
        }

        decl + renderParams(params)
    }

    indent(preamble + body, 1).updated(0, '-')
  }

  def renderRunBody(commands: List[String], params: Map[String, String], renderedShell: String) =
      renderedShell + "run: " + wrap(commands.mkString("\n")) + renderParams(params)

  def renderParams(params: Map[String, String]): String = {
    val renderedParamsPre = compileEnv(params, prefix = "with", ignoreWhiteSpace = true)
    val renderedParams = if (renderedParamsPre.isEmpty)
      ""
    else
      "\n" + renderedParamsPre

    renderedParams
  }


  def compileJob(job: WorkflowJob, sbt: String): String = {
    val renderedNeeds = if (job.needs.isEmpty)
      ""
    else
      s"\nneeds: [${job.needs.mkString(", ")}]"

    val renderedEnvironment = job.environment.map(compileEnvironment).map("\n" + _).getOrElse("")
    val renderedTimeout = compileTimeout(job.timeout, prefix = "\n")

    val renderedCond = job.cond.map(wrap).map("\nif: " + _).getOrElse("")

    val renderedContainer = job.container match {
      case Some(JobContainer(image, credentials, env, volumes, ports, options)) =>
        if (credentials.isEmpty && env.isEmpty && volumes.isEmpty && ports.isEmpty && options.isEmpty) {
          "\n" + s"container: ${wrap(image)}"
        } else {
          val renderedImage = s"image: ${wrap(image)}"

          val renderedCredentials = credentials match {
            case Some((username, password)) =>
              s"\ncredentials:\n${indent(s"username: ${wrap(username)}\npassword: ${wrap(password)}", 1)}"

            case None =>
              ""
          }

          val renderedEnv = if (!env.isEmpty)
            "\n" + compileEnv(env)
          else
            ""

          val renderedVolumes = if (!volumes.isEmpty)
            s"\nvolumes:${compileList(volumes.toList map { case (l, r) => s"$l:$r" }, 1)}"
          else
            ""

          val renderedPorts = if (!ports.isEmpty)
            s"\nports:${compileList(ports.map(_.toString), 1)}"
          else
            ""

          val renderedOptions = if (!options.isEmpty)
            s"\noptions: ${wrap(options.mkString(" "))}"
          else
            ""

          s"\ncontainer:\n${indent(renderedImage + renderedCredentials + renderedEnv + renderedVolumes + renderedPorts + renderedOptions, 1)}"
        }

      case None =>
        ""
    }

    val renderedServicesPre = job.services.map{ case JobService(id, image, credentials, env, volumes, ports, options)  =>
        if (credentials.isEmpty && env.isEmpty && volumes.isEmpty && ports.isEmpty && options.isEmpty) {
          s"container: ${wrap(image)}"
        } else {
          val renderedImage = s"image: ${wrap(image)}"

          val renderedCredentials = credentials match {
            case Some((username, password)) =>
              s"\ncredentials:\n${indent(s"username: ${wrap(username)}\npassword: ${wrap(password)}", 1)}"

            case None =>
              ""
          }

          val renderedEnv = if (!env.isEmpty)
            "\n" + compileEnv(env)
          else
            ""

          val renderedVolumes = if (!volumes.isEmpty)
            s"\nvolumes:${compileList(volumes.toList map { case (l, r) => s"$l:$r" }, 1)}"
          else
            ""

          val renderedPorts = if (!ports.isEmpty)
            s"\nports:${compileList(ports.map(_.toString), 1)}"
          else
            ""

          val renderedOptions = if (!options.isEmpty)
            s"\noptions: ${wrap(options.mkString(" "))}"
          else
            ""

          s"$id:\n${indent(renderedImage + renderedCredentials + renderedEnv + renderedVolumes + renderedPorts + renderedOptions, 1)}"
        }
    }

    val renderedServices = if(renderedServicesPre.isEmpty) ""  else  s"\nservices:\n${indent(renderedServicesPre.mkString("\n"),1)}"


    val renderedEnvPre = compileEnv(job.env)
    val renderedEnv = if (renderedEnvPre.isEmpty)
      ""
    else
      "\n" + renderedEnvPre

    val renderedPermPre = compilePermissions(job.permissions)
    val renderedPerm = if (renderedPermPre.isEmpty)
      ""
    else
      "\n" + renderedPermPre

    List("include", "exclude") foreach { key =>
      if (job.matrixAdds.contains(key)) {
        sys.error(s"key `$key` is reserved and cannot be used in an Actions matrix definition")
      }
    }

    val renderedMatricesPre = job.matrixAdds map {
      case (key, values) => s"$key: ${values.map(wrap).mkString("[", ", ", "]")}"
    } mkString "\n"

    // TODO refactor all of this stuff to use whitelist instead
    val whitelist = Map("os" -> job.oses, "scala" -> job.scalas, "java" -> job.javas.map(_.render)) ++ job.matrixAdds

    def checkMatching(matching: Map[String, String]): Unit = {
      matching foreach {
        case (key, value) =>
          if (!whitelist.contains(key)) {
            sys.error(s"inclusion key `$key` was not found in matrix")
          }

          if (!whitelist(key).contains(value)) {
            sys.error(s"inclusion key `$key` was present in matrix, but value `$value` was not in ${whitelist(key)}")
          }
      }
    }

    val renderedIncludesPre = if (job.matrixIncs.isEmpty) {
      renderedMatricesPre
    } else {
      job.matrixIncs.foreach(inc => checkMatching(inc.matching))

      val rendered = compileListOfSimpleDicts(job.matrixIncs.map(i => i.matching ++ i.additions))

      val renderedMatrices = if (renderedMatricesPre.isEmpty)
        ""
      else
        renderedMatricesPre + "\n"

      s"${renderedMatrices}include:\n${indent(rendered, 1)}"
    }

    val renderedExcludesPre = if (job.matrixExcs.isEmpty) {
      renderedIncludesPre
    } else {
      job.matrixExcs.foreach(exc => checkMatching(exc.matching))

      val rendered = compileListOfSimpleDicts(job.matrixExcs.map(_.matching))

      val renderedIncludes = if (renderedIncludesPre.isEmpty)
        ""
      else
        renderedIncludesPre + "\n"

      s"${renderedIncludes}exclude:\n${indent(rendered, 1)}"
    }

    val renderedMatrices = if (renderedExcludesPre.isEmpty)
      ""
    else
      "\n" + indent(renderedExcludesPre, 2)

    val declareShell = job.oses.exists(_.contains("windows"))

    val runsOn = if (job.runsOnExtraLabels.isEmpty)
      s"$${{ matrix.os }}"
    else
      job.runsOnExtraLabels.mkString(s"""[ "$${{ matrix.os }}", """, ", ", " ]" )

    val renderedFailFast = job.matrixFailFast.fold("")("\n  fail-fast: " + _)

    val body = s"""name: ${wrap(job.name)}${renderedNeeds}${renderedCond}
strategy:${renderedFailFast}
  matrix:
    os:${compileList(job.oses, 3)}
    scala:${compileList(job.scalas, 3)}
    java:${compileList(job.javas.map(_.render), 3)}${renderedMatrices}
runs-on: ${runsOn}${renderedEnvironment}${renderedContainer}${renderedServices}${renderedTimeout}${renderedPerm}${renderedEnv}
steps:
${indent(job.steps.map(compileStep(_, sbt, job.sbtStepPreamble, declareShell = declareShell)).mkString("\n\n"), 1)}"""

    s"${job.id}:\n${indent(body, 1)}"
  }

  def compileWorkflow(
      name: String,
      branches: List[String],
      tags: List[String],
      paths: Paths,
      prEventTypes: List[PREventType],
      permissions: Option[Permissions],
      env: Map[String, String],
      jobs: List[WorkflowJob],
      sbt: String)
      : String = {

    val renderedPermissionsPre = compilePermissions(permissions)
    val renderedEnvPre = compileEnv(env)
    val renderedEnv = if (renderedEnvPre.isEmpty)
      ""
    else
      renderedEnvPre + "\n\n"
    val renderedPerm = if (renderedPermissionsPre.isEmpty)
      ""
    else
      renderedPermissionsPre + "\n\n"

    val renderedTypesPre = prEventTypes.map(compilePREventType).mkString("[", ", ", "]")
    val renderedTypes = if (prEventTypes.sortBy(_.toString) == PREventType.Defaults)
      ""
    else
      "\n" + indent("types: " + renderedTypesPre, 2)

    val renderedTags = if (tags.isEmpty)
      ""
    else
s"""
    tags: [${tags.map(wrap).mkString(", ")}]"""

    val renderedPaths = paths match {
      case Paths.None =>
        ""
      case Paths.Include(paths) =>
        "\n" + indent(s"""paths: [${paths.map(wrap).mkString(", ")}]""", 2)
      case Paths.Ignore(paths) =>
        "\n" + indent(s"""paths-ignore: [${paths.map(wrap).mkString(", ")}]""", 2)
    }

    s"""# This file was automatically generated by sbt-github-actions using the
# githubWorkflowGenerate task. You should add and commit this file to
# your git repository. It goes without saying that you shouldn't edit
# this file by hand! Instead, if you wish to make changes, you should
# change your sbt build configuration to revise the workflow description
# to meet your needs, then regenerate this file.

name: ${wrap(name)}

on:
  pull_request:
    branches: [${branches.map(wrap).mkString(", ")}]$renderedTypes$renderedPaths
  push:
    branches: [${branches.map(wrap).mkString(", ")}]$renderedTags$renderedPaths

${renderedPerm}${renderedEnv}jobs:
${indent(jobs.map(compileJob(_, sbt)).mkString("\n\n"), 1)}
"""
}

  val settingDefaults = Seq(
    githubWorkflowSbtCommand := "sbt",
    githubWorkflowIncludeClean := false,
    // This is currently set to false because of https://github.com/sbt/sbt/issues/6468. When a new SBT version is
    // released that fixes this issue then check for that SBT version (or higher) and set to true.
    githubWorkflowUseSbtThinClient := false,

    githubWorkflowBuildMatrixFailFast := None,
    githubWorkflowBuildMatrixAdditions := Map(),
    githubWorkflowBuildMatrixInclusions := Seq(),
    githubWorkflowBuildMatrixExclusions := Seq(),
    githubWorkflowBuildRunsOnExtraLabels := Seq(),

    githubWorkflowBuildPreamble := Seq(),
    githubWorkflowBuildPostamble := Seq(),
    githubWorkflowBuildSbtStepPreamble := WorkflowStep.DefaultSbtStepPreamble,
    githubWorkflowBuildTimeout := None,
    githubWorkflowBuild := Seq(WorkflowStep.Sbt(List("test"), name = Some("Build project"))),

    githubWorkflowPublishPreamble := Seq(),
    githubWorkflowPublishPostamble := Seq(),
    githubWorkflowPublishSbtStepPreamble := Seq(),
    githubWorkflowPublish := Seq(WorkflowStep.Sbt(List("+publish"), name = Some("Publish project"))),
    githubWorkflowPublishTargetBranches := Seq(RefPredicate.Equals(Ref.Branch("main"))),
    githubWorkflowPublishCond := None,
    githubWorkflowPublishTimeout := None,

    githubWorkflowJavaVersions := Seq(JavaSpec.zulu("8")),
    githubWorkflowPublishJavaVersion := githubWorkflowJavaVersions.value.head,
    githubWorkflowScalaVersions := crossScalaVersions.value,
    githubWorkflowOSes := Seq("ubuntu-latest"),
    githubWorkflowTargetBranches := Seq("**"),
    githubWorkflowTargetTags := Seq(),
    githubWorkflowTargetPaths := Paths.None,

    githubWorkflowEnv := Map("GITHUB_TOKEN" -> s"$${{ secrets.GITHUB_TOKEN }}"),
    githubWorkflowPermissions := None,
    githubWorkflowAddedJobs := Seq(),
    githubWorkflowWindowsPagefileFix := Some(
      windows.PagefileFix("2GB", "8GB")
    )
  )

  private lazy val internalTargetAggregation = settingKey[Seq[File]]("Aggregates target directories from all subprojects")

  private val windowsGuard = Some("contains(runner.os, 'windows')")

  private val PlatformSep = FileSystems.getDefault.getSeparator
  private def normalizeSeparators(pathStr: String): String = {
    pathStr.replace(PlatformSep, "/")   // *force* unix separators
  }

  /**
   * The nearest ancestor of `target` which is not specific to `scalaVersion`, or `target`
   * itself when it does not sit inside a Scala version directory.
   *
   * sbt 2 lays a project's target out as `target/out/<platform>/scala-<scalaVersion>/<module>`,
   * so only the currently loaded Scala version's directory exists. Aggregating it verbatim
   * would bake that version into the generated workflow, which `githubWorkflowCheck` would
   * then reject on every other row of the build matrix.
   *
   * Targets which are already independent of the Scala version are returned unchanged: sbt 1's
   * `<project>/target`, and sbt 2's `target/out/<platform>/u/<module>`, which is the layout
   * used when `crossPaths` is `false`.
   */
  private[sbtghactions] def scalaVersionIndependentTarget(target: File, scalaVersion: String): File = {
    val versionDirName = s"scala-$scalaVersion"

    @tailrec
    def parentOfVersionDir(candidate: File): Option[File] =
      if (candidate == null)
        None
      else if (candidate.getName == versionDirName)
        Option(candidate.getParentFile)
      else
        parentOfVersionDir(candidate.getParentFile)

    parentOfVersionDir(target).getOrElse(target)
  }

  private val pathStrs = Def setting {
    val base = (ThisBuild / baseDirectory).value.toPath

    internalTargetAggregation.value.distinct map { file =>
      val path = file.toPath

      if (path.isAbsolute)
        normalizeSeparators(base.relativize(path).toString)
      else
        normalizeSeparators(path.toString)
    }
  }

  override def globalSettings = Seq(
    internalTargetAggregation := Seq(),
    githubWorkflowArtifactUpload := true)

  override def buildSettings = settingDefaults ++ Seq(
    githubWorkflowPREventTypes := PREventType.Defaults,

    githubWorkflowGeneratedUploadSteps := {
      if (githubWorkflowArtifactUpload.value) {
        val sanitized = pathStrs.value map { str =>
          if (str.indexOf(' ') >= 0)    // TODO be less naive
            s"'$str'"
          else
            str
        }

        val tar = WorkflowStep.Run(
          List(s"tar chf targets.tar ${sanitized.mkString(" ")} project/target"),
          name = Some("Compress target directories"))

        val upload = WorkflowStep.Use(
          Action.upload,
          name = Some(s"Upload target directories"),
          params = Map(
            "name" -> s"target-$${{ matrix.os }}-$${{ matrix.scala }}-$${{ matrix.java }}",
            "path" -> "targets.tar",
            // The artifacts only pass state between the jobs of a single run
            "retention-days" -> "1"))

        Seq(tar, upload)
      } else {
        Seq()
      }
    },

    githubWorkflowGeneratedDownloadSteps := {
      val scalas = githubWorkflowScalaVersions.value

      if (githubWorkflowArtifactUpload.value) {
        scalas flatMap { v =>
          val download = WorkflowStep.Use(
            Action.download,
            name = Some(s"Download target directories ($v)"),
            params = Map(
              "name" -> s"target-$${{ matrix.os }}-$v-$${{ matrix.java }}"))

          val untar = WorkflowStep.Run(
            List(
              "tar xf targets.tar",
              "rm targets.tar"),
            name = Some(s"Inflate target directories ($v)"))

          Seq(download, untar)
        }
      } else {
        Seq()
      }
    },

    githubWorkflowGeneratedCacheSteps := Nil,

    githubWorkflowJobSetup := {
      val autoCrlfOpt = if (githubWorkflowOSes.value.exists(_.contains("windows"))) {
        val optionalPagefileFix = githubWorkflowWindowsPagefileFix.value.map(pageFileFix =>
          WorkflowStep.Use(
            name = Some("Configure pagefile for Windows"),
            ref = Action.configurePagefile,
            params = Map(
              "minimum-size" -> s"${pageFileFix.minSize}",
              "maximum-size" -> s"${pageFileFix.maxSize}"
            ) ++ pageFileFix.diskRoot.map(diskRoot =>
              Map("disk-root" -> s"$diskRoot")
            ).getOrElse(Map.empty),
            cond = windowsGuard
          )
        ).toList

        List(
          WorkflowStep.Run(
            List("git config --global core.autocrlf false"),
            name = Some("Ignore line ending differences in git"),
            cond = windowsGuard)
        ) ++ optionalPagefileFix
      } else {
        Nil
      }

      autoCrlfOpt :::
        List(WorkflowStep.CheckoutFull) :::
        WorkflowStep.SetupJava(githubWorkflowJavaVersions.value.toList) :::
        List(WorkflowStep.SetupSbt()) :::
        githubWorkflowGeneratedCacheSteps.value.toList
    },

    githubWorkflowGeneratedCI := {
      val publicationCondPre =
        githubWorkflowPublishTargetBranches.value.map(compileBranchPredicate("github.ref", _)).mkString("(", " || ", ")")

      val publicationCond = githubWorkflowPublishCond.value match {
        case Some(cond) => publicationCondPre + " && (" + cond + ")"
        case None => publicationCondPre
      }

      val uploadStepsOpt = if (githubWorkflowPublishTargetBranches.value.isEmpty && githubWorkflowAddedJobs.value.isEmpty)
        Nil
      else
        githubWorkflowGeneratedUploadSteps.value.toList

      val publishJobOpt = Seq(
        WorkflowJob(
          "publish",
          "Publish Artifacts",
          githubWorkflowJobSetup.value.toList :::
            githubWorkflowGeneratedDownloadSteps.value.toList :::
            githubWorkflowPublishPreamble.value.toList :::
            githubWorkflowPublish.value.toList :::
            githubWorkflowPublishPostamble.value.toList,
          sbtStepPreamble = githubWorkflowPublishSbtStepPreamble.value.toList,
          oses = List(githubWorkflowOSes.value.headOption.getOrElse("ubuntu-latest")),
          cond = Some(s"github.event_name != 'pull_request' && $publicationCond"),
          scalas = List(scalaVersion.value),
          javas = List(githubWorkflowPublishJavaVersion.value),
          needs = List("build"),
          timeout = githubWorkflowPublishTimeout.value)).filter(_ => !githubWorkflowPublishTargetBranches.value.isEmpty)

      Seq(
        WorkflowJob(
          "build",
          "Build and Test",
          githubWorkflowJobSetup.value.toList :::
            githubWorkflowBuildPreamble.value.toList :::
            WorkflowStep.Sbt(
              List("githubWorkflowCheck"),
              name = Some("Check that workflows are up to date")) ::
            githubWorkflowBuild.value.toList :::
            githubWorkflowBuildPostamble.value.toList :::
            uploadStepsOpt,
          sbtStepPreamble = githubWorkflowBuildSbtStepPreamble.value.toList,
          oses = githubWorkflowOSes.value.toList,
          scalas = githubWorkflowScalaVersions.value.toList,
          javas = githubWorkflowJavaVersions.value.toList,
          matrixFailFast = githubWorkflowBuildMatrixFailFast.value,
          matrixAdds = githubWorkflowBuildMatrixAdditions.value,
          matrixIncs = githubWorkflowBuildMatrixInclusions.value.toList,
          matrixExcs = githubWorkflowBuildMatrixExclusions.value.toList,
          runsOnExtraLabels = githubWorkflowBuildRunsOnExtraLabels.value.toList,
          timeout = githubWorkflowBuildTimeout.value)) ++ publishJobOpt ++ githubWorkflowAddedJobs.value
    })

  private val generateCiContents = Def task {
    val sbt = if (githubWorkflowUseSbtThinClient.value) {
      githubWorkflowSbtCommand.value + " --client"
    } else {
      githubWorkflowSbtCommand.value
    }
    compileWorkflow(
      "Continuous Integration",
      githubWorkflowTargetBranches.value.toList,
      githubWorkflowTargetTags.value.toList,
      githubWorkflowTargetPaths.value,
      githubWorkflowPREventTypes.value.toList,
      githubWorkflowPermissions.value,
      githubWorkflowEnv.value,
      githubWorkflowGeneratedCI.value.toList,
      sbt)
  }

  private def generateCleanContents(runsOnOs: String) = {
    val first =
      """|# This file was automatically generated by sbt-github-actions using the
         |# githubWorkflowGenerate task. You should add and commit this file to
         |# your git repository. It goes without saying that you shouldn't edit
         |# this file by hand! Instead, if you wish to make changes, you should
         |# change your sbt build configuration to revise the workflow description
         |# to meet your needs, then regenerate this file.
         |
         |name: Clean
         |
         |on: push
         |
         |permissions:
         |  actions: write
         |
         |jobs:
         |  delete-artifacts:
         |    name: Delete Artifacts
         |""".stripMargin

    val last =
      """
        |    env:
        |      GITHUB_TOKEN: ${{ secrets.GITHUB_TOKEN }}
        |    steps:
        |      - name: Delete artifacts
        |        shell: bash {0}
        |        run: |
        |          # Customize those three lines with your repository and credentials:
        |          REPO=${GITHUB_API_URL}/repos/${{ github.repository }}
        |
        |          # A shortcut to call GitHub API.
        |          ghapi() { curl --silent --location --user _:$GITHUB_TOKEN "$@"; }
        |
        |          # A temporary file which receives HTTP response headers.
        |          TMPFILE=$(mktemp)
        |
        |          # An associative array, key: artifact name, value: number of artifacts of that name.
        |          declare -A ARTCOUNT
        |
        |          # Process all artifacts on this repository, loop on returned "pages".
        |          URL=$REPO/actions/artifacts
        |          while [[ -n "$URL" ]]; do
        |
        |            # Get current page, get response headers in a temporary file.
        |            JSON=$(ghapi --dump-header $TMPFILE "$URL")
        |
        |            # Get URL of next page. Will be empty if we are at the last page.
        |            URL=$(grep '^Link:' "$TMPFILE" | tr ',' '\n' | grep 'rel="next"' | head -1 | sed -e 's/.*<//' -e 's/>.*//')
        |            rm -f $TMPFILE
        |
        |            # Number of artifacts on this page:
        |            COUNT=$(( $(jq <<<$JSON -r '.artifacts | length') ))
        |
        |            # Loop on all artifacts on this page.
        |            for ((i=0; $i < $COUNT; i++)); do
        |
        |              # Get name of artifact and count instances of this name.
        |              name=$(jq <<<$JSON -r ".artifacts[$i].name?")
        |              ARTCOUNT[$name]=$(( $(( ${ARTCOUNT[$name]} )) + 1))
        |
        |              id=$(jq <<<$JSON -r ".artifacts[$i].id?")
        |              size=$(( $(jq <<<$JSON -r ".artifacts[$i].size_in_bytes?") ))
        |              printf "Deleting '%s' #%d, %'d bytes\n" $name ${ARTCOUNT[$name]} $size
        |              ghapi -X DELETE $REPO/actions/artifacts/$id
        |            done
        |          done
        |""".stripMargin
    first + s"    runs-on: $runsOnOs" ++ last
  }

  /**
   * Deletes a clean.yml left over from when it was still included in the build, since it would
   * otherwise keep deleting artifacts. A clean.yml not generated by this plugin is kept.
   */
  private def deleteGeneratedClean(cleanYml: File, log: Logger): Unit =
    if (cleanYml.exists() &&
      IO.read(cleanYml).startsWith("# This file was automatically generated by sbt-github-actions")) {
      log.info(s"Deleting ${cleanYml.getName}, as githubWorkflowIncludeClean is false")
      IO.delete(cleanYml)
    }

  private val workflowsDirTask = Def task {
    val githubDir = githubWorkflowDir.value
    val workflowsDir = githubDir / "workflows"

    if (!githubDir.exists()) {
      githubDir.mkdir()
    }

    if (!workflowsDir.exists()) {
      workflowsDir.mkdir()
    }

    workflowsDir
  }

  private val ciYmlFile = Def task {
    workflowsDirTask.value / "ci.yml"
  }

  private val cleanYmlFile = Def task {
    workflowsDirTask.value / "clean.yml"
  }

  override def projectSettings = Seq(
    Global / internalTargetAggregation ++= {
      if (githubWorkflowArtifactUpload.value)
        Seq(scalaVersionIndependentTarget(target.value, scalaVersion.value))
      else
        Seq()
    },

    githubWorkflowGenerate / aggregate := false,
    githubWorkflowUpdate / aggregate := false,
    githubWorkflowCheck / aggregate := false,

    githubWorkflowGenerate := {
      val ciContents = generateCiContents.value
      val includeClean = githubWorkflowIncludeClean.value
      val cleanContents = generateCleanContents(githubWorkflowOSes.value.head)

      val ciYml = ciYmlFile.value
      val cleanYml = cleanYmlFile.value

      IO.write(ciYml, ciContents)

      if(includeClean)
        IO.write(cleanYml, cleanContents)
      else
        deleteGeneratedClean(cleanYml, state.value.log)
    },

    githubWorkflowUpdate := {
      val ciContents = generateCiContents.value
      val includeClean = githubWorkflowIncludeClean.value
      val cleanContents = generateCleanContents(githubWorkflowOSes.value.head)

      val ciYml = ciYmlFile.value
      val cleanYml = cleanYmlFile.value

      def updateAndWrite(yml: File, contents: String) = {
        val existingContents = IO.read(yml)
        val hashRefPattern = "uses: ([-a-zA-Z0-9]+/[-a-zA-Z0-9]+)@([a-z0-9]{40}.*)".r
        val existingHashes = hashRefPattern.findAllMatchIn(existingContents)
        val updatedContents = existingHashes.foldLeft(contents)((acc, action) =>
            acc.replaceAll(
              s"uses: ${action.group(1)}@.*",
              s"uses: ${action.group(1)}@${action.group(2)}"
            )
          )
        IO.write(yml, updatedContents)
      }

      updateAndWrite(ciYml, ciContents)
      if(includeClean)
        updateAndWrite(cleanYml, cleanContents)
      else
        deleteGeneratedClean(cleanYml, state.value.log)
    },

    githubWorkflowCheck := {
      val expectedCiContents = generateCiContents.value
      val includeClean = githubWorkflowIncludeClean.value
      val expectedCleanContents = generateCleanContents(githubWorkflowOSes.value.head)

      val ciYml = ciYmlFile.value
      val cleanYml = cleanYmlFile.value

      val log = state.value.log

      val usedActions = githubWorkflowGeneratedCI.value
        .flatMap(_.steps)
        .flatMap {
          case use: WorkflowStep.Use =>
            use.ref match {
              case action: UseRef.Public => Some(action)
              case _ => None
            }
          case _ =>
            None
        }

      def reportMismatch(file: File, expected: String, actual: String): Unit = {
        log.error(s"Differences between ${file.getName} (-) and the generated workflow (+):")
        log.error(colorDiff(diff(actual, expected)))
        sys.error(s"${file.getName} does not contain contents that would have been generated by sbt-github-actions; try running githubWorkflowGenerate")
      }

      def compare(file: File, expected: String): Unit = {
        val actual = IO.read(file)
        // If the workflow refers to different tags, we want to report a
        // mismatch.
        // However, if it refers to actions by hash, we want to allow this
        // (and consider it the responsibility of the project to keep those hashes updated)

        // To achieve this, we replace any hash with the expected version:
        val cleanedActual =
          usedActions.foldLeft(actual)((acc, action) =>
            acc.replaceAll(
              s"uses: ${action.owner}/${action.repo}@[a-z0-9]{40}.*",
              s"uses: ${action.owner}/${action.repo}@${action.ref}"
            )
          )
        if (expected != cleanedActual) {
          reportMismatch(file, expected, cleanedActual)
        }
      }

      compare(ciYml, expectedCiContents)

      if (includeClean)
        compare(cleanYml, expectedCleanContents)
    },
    githubWorkflowDir := baseDirectory.value / ".github")

  /**
   * The hunks of a unified diff of `from` to `to`, with three unchanged lines
   * of context around each change. Lines are compared including their line
   * terminators, so line ending differences show up as changed lines. Empty
   * if `from` and `to` are equal.
   */
  private[sbtghactions] def diff(from: String, to: String): String = {
    val context = 3
    val fromLines = from.linesWithSeparators.toVector
    val toLines = to.linesWithSeparators.toVector

    // longestCommon(i)(j) is the length of the longest common subsequence of
    // fromLines.drop(i) and toLines.drop(j)
    val longestCommon = Array.ofDim[Int](fromLines.length + 1, toLines.length + 1)
    for (i <- fromLines.indices.reverse; j <- toLines.indices.reverse)
      longestCommon(i)(j) =
        if (fromLines(i) == toLines(j)) longestCommon(i + 1)(j + 1) + 1
        else math.max(longestCommon(i + 1)(j), longestCommon(i)(j + 1))

    // Each edit is a line prefixed with ' ' (unchanged), '-' (only in from) or
    // '+' (only in to), along with the index of the next line in from and in to
    @tailrec
    def edits(i: Int, j: Int, acc: Vector[(String, Int, Int)]): Vector[(String, Int, Int)] =
      if (i < fromLines.length && j < toLines.length && fromLines(i) == toLines(j))
        edits(i + 1, j + 1, acc :+ ((" " + fromLines(i).stripLineEnd, i, j)))
      else if (i < fromLines.length && (j == toLines.length || longestCommon(i + 1)(j) >= longestCommon(i)(j + 1)))
        edits(i + 1, j, acc :+ (("-" + fromLines(i).stripLineEnd, i, j)))
      else if (j < toLines.length)
        edits(i, j + 1, acc :+ (("+" + toLines(j).stripLineEnd, i, j)))
      else
        acc

    val allEdits = edits(0, 0, Vector.empty)
    val changes = allEdits.indices.filterNot(allEdits(_)._1.startsWith(" "))

    // Changes whose context would overlap are shown in the same hunk
    val hunks = changes.foldLeft(Vector.empty[(Int, Int)]) {
      case (init :+ ((first, last)), change) if change - last <= 2 * context + 1 =>
        init :+ ((first, change))
      case (acc, change) =>
        acc :+ ((change, change))
    }

    hunks.flatMap { case (first, last) =>
      val hunk = allEdits.slice(math.max(first - context, 0), last + context + 1)
      val (_, fromStart, toStart) = hunk.head
      val fromCount = hunk.count(!_._1.startsWith("+"))
      val toCount = hunk.count(!_._1.startsWith("-"))
      // As in diff -u, an empty range starts at the line before it
      def start(index: Int, count: Int) = if (count == 0) index else index + 1
      s"@@ -${start(fromStart, fromCount)},$fromCount +${start(toStart, toCount)},$toCount @@" +:
        hunk.map(_._1)
    }.mkString("\n")
  }

  /** Colors the lines of a [[diff]] the way git does. */
  private[sbtghactions] def colorDiff(diff: String): String = {
    import scala.Console.{CYAN, GREEN, RED, RESET}
    diff.linesIterator.map { line =>
      line.headOption match {
        case Some('-') => s"$RED$line$RESET"
        case Some('+') => s"$GREEN$line$RESET"
        case Some('@') => s"$CYAN$line$RESET"
        case _ => line
      }
    }.mkString("\n")
  }
}
