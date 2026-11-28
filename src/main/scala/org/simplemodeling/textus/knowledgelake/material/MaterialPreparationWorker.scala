package org.simplemodeling.textus.knowledgelake.material

import java.nio.charset.StandardCharsets
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import javax.imageio.ImageIO
import java.util.Base64
import scala.util.Try
import io.circe.{Json, parser}
import org.goldenport.Consequence
import org.goldenport.cncf.config.ComponentParameterKey
import org.goldenport.cncf.processexecution.*
import org.goldenport.cncf.workspace.*

/** Bounded local processor wire contract. No paths, originals or artifacts are written by the process.
 * @since Nov. 28, 2026
 */
private[knowledgelake] final case class MaterialPreparationWorkerConfiguration(capability: ProcessCapabilityId, destination: FileTarget)
private[knowledgelake] object MaterialPreparationWorker {
  val configurationKey: ComponentParameterKey[String] = ComponentParameterKey.optionalString("material.preparation.worker.configuration")
  val maximumOriginalBytes: Int = 40000000
  val maximumOutputBytes: Int = 32 * 1024 * 1024
  val maximumInputBytes: Int = 56 * 1024 * 1024
  def configurationC(text: String): Consequence[MaterialPreparationWorkerConfiguration] = {
    val parsed = for {
      json <- parser.parse(text).toOption
      obj <- json.asObject.filter(_.keys.toSet == Set("schema", "capability", "destinationWorkspace"))
      _ <- obj("schema").filter(_.asString.contains("textus.material-preparation-worker/1"))
      capability <- json.hcursor.get[String]("capability").toOption.flatMap(ProcessCapabilityId.parseC(_).toOption)
      workspace <- json.hcursor.get[String]("destinationWorkspace").toOption.flatMap(WorkspaceId.parseC(_).toOption)
    } yield MaterialPreparationWorkerConfiguration(capability, FileTarget(workspace))
    parsed.fold[Consequence[MaterialPreparationWorkerConfiguration]](
      Consequence.configurationInvalid("Invalid located preparation worker configuration"))(Consequence.success)
  }
  def path(run: String): Consequence[WorkspaceFilePath] = WorkspaceFilePath.parseC(
    "preparation-" + Base64.getUrlEncoder.withoutPadding.encodeToString(run.getBytes(StandardCharsets.UTF_8)) + ".json")
  def reference(run: String, index: Int): String = "lake-prepared:" +
    Base64.getUrlEncoder.withoutPadding.encodeToString(run.getBytes(StandardCharsets.UTF_8)) + ":" + index
  def requestC(configuration: MaterialPreparationWorkerConfiguration, document: MaterialPreparationDocument,
    mediaType: String, bytes: Vector[Byte]): Consequence[ProcessExecutionRequest] = {
    if (bytes.isEmpty || bytes.size > maximumOriginalBytes) Consequence.resourceInvalid("Original exceeds preparation worker input bounds")
    else {
      val input = Json.obj("schema" -> Json.fromString("textus.located-preparation-worker-input/1"),
        "mediaType" -> Json.fromString(mediaType), "originalBase64" -> Json.fromString(Base64.getEncoder.encodeToString(bytes.toArray)),
        "locations" -> Json.fromValues(document.selection.locations.toVector.map(_.json))).noSpaces.getBytes(StandardCharsets.UTF_8).toVector
      if (input.size > maximumInputBytes) Consequence.resourceInvalid("Preparation worker request exceeds input bounds")
      else Consequence.success(ProcessExecutionRequest(configuration.capability, input = ProcessExecutionInput.Bytes(input),
        requestedLimits = ProcessExecutionLimits(executionTimeoutMillis = Some(120000), stdinBytes = Some(maximumInputBytes.toLong),
          stdoutBytes = Some(maximumOutputBytes.toLong), stderrBytes = Some(65536))))
    }
  }
  def pngC(text: String): Consequence[Vector[Byte]] = Try {
    val bytes = Base64.getDecoder.decode(text)
    val header = bytes.length >= 24 && bytes.take(8).toVector == Vector(137,80,78,71,13,10,26,10).map(_.toByte)
    if (!header) None
    else {
      val width = ByteBuffer.wrap(bytes, 16, 4).getInt
      val height = ByteBuffer.wrap(bytes, 20, 4).getInt
      if (width <= 0 || height <= 0 || width > 2048 || height > 2048) None
      else Option(ImageIO.read(new ByteArrayInputStream(bytes))).filter(image =>
        image.getWidth == width && image.getHeight == height).map(_ => bytes.toVector)
    }
  }.toOption.flatten.fold[Consequence[Vector[Byte]]](
    Consequence.resourceInvalid("Invalid prepared PNG evidence"))(Consequence.success)
  private def _location_matches(actual: Json, expected: Json): Boolean = {
    val coordinates = Vector("x", "y", "width", "height")
    (actual.asObject, expected.asObject) match {
      case (Some(left), Some(right)) if left.remove("region") == right.remove("region") =>
        (left("region"), right("region")) match {
          case (None, None) => true
          case (Some(a), Some(b)) =>
            (a.asObject, b.asObject) match {
              case (Some(ar), Some(br)) if ar.keys.toSet == Set("x", "y", "width", "height", "origin", "rotation") &&
                br.keys.toSet == ar.keys.toSet && coordinates.foldLeft(ar)((obj, key) => obj.remove(key)) ==
                  coordinates.foldLeft(br)((obj, key) => obj.remove(key)) =>
                coordinates.forall { key =>
                  val values = for {
                    x <- ar(key).flatMap(_.asNumber).map(_.toDouble).filter(java.lang.Double.isFinite)
                    y <- br(key).flatMap(_.asNumber).map(_.toDouble).filter(java.lang.Double.isFinite)
                  } yield x == y
                  values.contains(true)
                }
              case _ => false
            }
          case _ => false
        }
      case _ => false
    }
  }
  def outputC(result: ProcessExecutionResult, document: MaterialPreparationDocument, mediaType: String): Consequence[Json] = {
    val parsed = for {
      _ <- Option.when(result.termination == ProcessExecutionTermination.Exited(0) && !result.stdout.truncated &&
        !result.stderr.truncated && result.stdout.byteCount == result.stdout.content.size.toLong && result.stdout.content.size <= maximumOutputBytes)(())
      json <- parser.parse(new String(result.stdout.content.toArray, StandardCharsets.UTF_8)).toOption
      obj <- json.asObject.filter(_.keys.toSet == Set("schema", "pageCount", "engine", "profile", "units"))
      _ <- obj("schema").filter(_.asString.contains("textus.located-preparation-worker-output/1"))
      count <- json.hcursor.get[Int]("pageCount").toOption.filter(_ > 0)
      engine <- json.hcursor.get[String]("engine").toOption.filter(MaterialPreparation.text)
      profile <- json.hcursor.get[String]("profile").toOption.filter(MaterialPreparation.text)
      units <- json.hcursor.get[Vector[Json]]("units").toOption
      _ <- Option.when(units.size == document.selection.locations.length && units.zip(document.selection.locations.toVector).forall {
        case (unit, location) => unit.asObject.exists(_.keys.toSet == Set("location", "pngBase64", "ocrReadings")) &&
          unit.hcursor.downField("location").focus.exists(_location_matches(_, location.json)) &&
          unit.hcursor.get[String]("pngBase64").toOption.exists(pngC(_).isSuccess)
      })(())
      run <- document.processingRunId
      canonicalunits = units.zip(document.selection.locations.toVector).map { case (unit, location) =>
        unit.mapObject(_.add("location", location.json))
      }
      completion = Json.obj("state" -> Json.fromString("ready"), "kind" -> Json.fromString("processed"),
        "processingRunId" -> Json.fromString(run), "sourceObservation" -> document.sourceObservation,
        "pageCount" -> Json.fromInt(count), "provenance" -> Json.obj("engine" -> Json.fromString(engine), "profile" -> Json.fromString(profile)),
        "units" -> Json.fromValues(canonicalunits.zipWithIndex.map { case (unit, index) => Json.obj(
          "location" -> unit.hcursor.downField("location").focus.get,
          "visualReferences" -> Json.arr(Json.fromString(reference(run, index))), "derivedReferences" -> Json.arr(),
          "ocrReadings" -> unit.hcursor.downField("ocrReadings").focus.getOrElse(Json.Null)) }))
      _ <- MaterialPreparation.completionC(completion, document, mediaType).toOption
    } yield Json.obj("completion" -> completion, "units" -> Json.fromValues(canonicalunits))
    parsed.fold[Consequence[Json]](Consequence.resourceInvalid("Preparation worker did not return valid bounded observed evidence"))(Consequence.success)
  }
}
