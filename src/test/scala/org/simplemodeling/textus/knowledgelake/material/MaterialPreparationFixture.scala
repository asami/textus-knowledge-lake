package org.simplemodeling.textus.knowledgelake.material

import java.nio.charset.StandardCharsets
import scala.util.Using
import io.circe.{Json, parser}
import org.goldenport.cncf.cli.RunMode
import org.goldenport.cncf.protocol.OperationResponseFormatter
import org.goldenport.protocol.{Property, Request, Response}
import org.goldenport.protocol.operation.OperationResponse
import org.goldenport.Consequence
import org.simplemodeling.model.datatype.EntityId
import org.goldenport.cncf.datastore.DataStore

/* Controlled three-page PDF and producer evidence, never report-414/live-provider evidence.
 * @since   Nov. 27, 2026
 * @version Nov. 27, 2026
 */
private[material] object MaterialPreparationFixture {
  import MaterialRegistrationPersistenceFixture.*
  import MaterialRegistrationOperationsFixture.{replace, sourceKeys, HttpPeer}
  val table: String = DataStore.CollectionId.EntityStore(MaterialPreparationEntity.collectionId).collectionName
  val processorOwner: String = "controlled-pdf-producer"

  /** A small valid PDF; page count is independently declared by the controlled producer below. */
  val pdf: Vector[Byte] = {
    val objects = Vector("<< /Type /Catalog /Pages 2 0 R >>", "<< /Type /Pages /Kids [3 0 R 4 0 R 5 0 R] /Count 3 >>") ++
      Vector.fill(3)("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 400] /Resources << >> >>")
    val body = new StringBuilder("%PDF-1.4\n")
    val offsets = objects.zipWithIndex.map { case (value, index) =>
      val offset = body.length
      body.append(s"${index + 1} 0 obj\n$value\nendobj\n")
      offset
    }
    val start = body.length
    body.append("xref\n0 6\n0000000000 65535 f \n")
    offsets.foreach(offset => body.append(f"$offset%010d 00000 n \n"))
    body.append(s"trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n$start\n%%EOF\n")
    body.toString.getBytes(StandardCharsets.US_ASCII).toVector
  }
  val bodies: Map[String, Vector[Byte]] = sourceKeys.map(_ -> pdf).toMap
  def contribution: Json = contributionFor("application/pdf")
  def contributionFor(mediaType: String): Json = MaterialRegistrationOperationsFixture.contribution.mapObject { fields =>
    fields.add("title", Json.fromString("Controlled three-page PDF")).add("originals", Json.fromValues(
      fields("originals").get.asArray.get.map { original => original.mapObject { attributes =>
        attributes.add("mediaType", Json.fromString(mediaType)).add("byteLength", Json.fromInt(pdf.size))
          .add("sourceReference", attributes("sourceReference").get.mapObject { reference =>
            reference.add("original", reference("original").get.mapObject(_.add("mediaType", Json.fromString(mediaType))
              .add("byteLength", Json.fromInt(pdf.size))))
          })
      }}))
  }
  def processor(subject: String = foreign): String = Json.obj(
    "schema" -> Json.fromString("textus.material-preparation-processor/1"), "ownerRef" -> Json.fromString(processorOwner),
    "completionSubject" -> Json.fromString(subject), "mediaTypes" -> Json.arr(Json.fromString("application/pdf"))).noSpaces
  def parameters(withProcessor: Boolean = true, subject: String = foreign): Map[String, String] =
    MaterialRegistrationOperationsFixture.parameters() ++ Option.when(withProcessor)(
      MaterialPreparationProcessor.configurationKey.name -> processor(subject))
  def peer(database: Database): HttpPeer = new HttpPeer(database, originalBodies = bodies,
    sourceMediaType = "application/pdf", observedVersion = Some("1"))
  def preparation(result: Consequence[OperationResponse]): Json = result.TAKE match {
    case response @ OperationResponse.Json(payload) =>
      val request = Request.ofOperation("materialPreparation").copy(properties = List(
        Property("textus.output.format", "json", None), Property("textus.output.shape", "data", None)))
      val rendered = OperationResponseFormatter.toResponse(request, response, RunMode.Server) match {
        case Response.Json(text) => parser.parse(text).fold(error => throw new AssertionError(error.message), identity)
        case other => throw new AssertionError("Native JSON formatter returned " + other)
      }
      if (rendered != payload) throw new AssertionError("Native JSON formatter changed the preparation representation")
      val envelope = rendered.asObject.getOrElse(throw new AssertionError("Preparation envelope must be an object"))
      if (envelope.keys.toVector != Vector("preparation")) throw new AssertionError("Exact preparation envelope is required")
      val value = envelope("preparation").get
      val cursor = value.hcursor
      if (!value.isObject || cursor.get[String]("schema").toOption != Some("textus.located-material-preparation/1") ||
        cursor.get[String]("preparedMaterialId").toOption.isEmpty || cursor.get[Long]("revision").toOption.isEmpty ||
        cursor.get[String]("requestId").toOption.isEmpty || cursor.get[String]("state").toOption.isEmpty ||
        cursor.get[Boolean]("ready").toOption.isEmpty || !cursor.downField("selection").focus.exists(_.isObject) ||
        !cursor.downField("selection").downField("locations").focus.exists(_.isArray) ||
        !cursor.downField("sourceObservation").focus.exists(_.isObject))
        throw new AssertionError("Native preparation fields have incorrect JSON shapes")
      value
    case _ => throw new AssertionError("Native JSON preparation response is required")
  }
  def register(session: Session, peer: HttpPeer, document: Json = contribution): String = {
    val created = MaterialReferenceFixture.record(session.query("createMaterialRegistration",
      Vector("contribution" -> document), driver = Some(peer)))
    val identity = created.getString("registrationId").orElse(created.getString("registration_id")).get
    val registered = MaterialReferenceFixture.record(session.query("materializeMaterial",
      Vector("registrationId" -> identity), driver = Some(peer)))
    registered.getString("materialRef").orElse(registered.getString("material_ref")).get
  }
  def location(unitId: String, page: Int, kind: String = "apparatus"): Json = Json.obj(
    "unitId" -> Json.fromString(unitId), "kind" -> Json.fromString(kind), "page" -> Json.fromInt(page),
    "pageLabel" -> Json.fromString("printed " + page), "region" -> Json.obj("x" -> Json.fromDoubleOrNull(0.1),
      "y" -> Json.fromDoubleOrNull(0.2), "width" -> Json.fromDoubleOrNull(0.5), "height" -> Json.fromDoubleOrNull(0.4),
      "origin" -> Json.fromString("top-left"), "rotation" -> Json.fromInt(90)))
  def selection(reference: String): Json = Json.obj("schema" -> Json.fromString("textus.located-material-selection/1"),
    "materialRef" -> Json.fromString(reference), "resourceId" -> Json.fromString("detail"),
    "locations" -> Json.arr(location("apparatus", 3), location("table", 1, "table"), location("graph", 2, "graph")))
  def fields(reference: String, request: String = "located-01"): Vector[(String, Any)] =
    Vector("requestId" -> request, "selection" -> selection(reference))
  def completion(prepared: Json): Json = Json.obj("state" -> Json.fromString("ready"), "kind" -> Json.fromString("processed"),
    "processingRunId" -> prepared.hcursor.downField("processingRunId").focus.get,
    "sourceObservation" -> prepared.hcursor.downField("sourceObservation").focus.get, "pageCount" -> Json.fromInt(3),
    "units" -> Json.fromValues(prepared.hcursor.downField("selection").get[Vector[Json]]("locations").toOption.get.map { location =>
      Json.obj("location" -> location, "visualReferences" -> Json.arr(Json.fromString("controlled:visual:" + location.hcursor.get[String]("unitId").toOption.get)),
        "derivedReferences" -> Json.arr(Json.fromString("controlled:derived:" + location.hcursor.get[String]("unitId").toOption.get)),
        "caption" -> Json.fromString("Controlled caption"), "context" -> Json.fromString("Controlled surrounding text"),
        "ocrReadings" -> Json.arr(Json.obj("text" -> Json.fromString("8650 / 9650; R-7 / R-1"),
          "uncertainty" -> Json.fromString("unreviewed discrepant readings"))), "uncertainty" -> Json.fromString("unreviewed"))
    }))
  def completionFields(prepared: Json, body: Option[Json] = None): Vector[(String, Any)] = Vector(
    "preparedMaterialId" -> prepared.hcursor.get[String]("preparedMaterialId").toOption.get,
    "revision" -> prepared.hcursor.get[Long]("revision").toOption.get, "completion" -> body.getOrElse(completion(prepared)))
  def selector(prepared: Json): Vector[(String, Any)] = Vector("preparedMaterialId" -> prepared.hcursor.get[String]("preparedMaterialId").toOption.get)

  def createTable(database: Database): Unit = database.statement("CREATE TABLE " + quote(table) + " (" +
    columns.map(name => quote(name) + (if (name == revisionName) " BIGINT NOT NULL" else " TEXT") +
      (if (name == "id") " PRIMARY KEY" else "")).mkString(",") + ")")
  /** Test-owned native ACL grants for a separately authenticated completion producer. */
  def grantProducer(database: Database, prepared: Json): Unit = {
    val shared = ownerPermission.replace("\"other\":{\"read\":false,\"write\":false", "\"other\":{\"read\":true,\"write\":true")
    val reference = prepared.hcursor.downField("selection").get[String]("materialRef").toOption.get
    database.connection { connection =>
      Vector(table -> ("id", prepared.hcursor.get[String]("preparedMaterialId").toOption.get),
        tableName -> ("materialRef", reference)).foreach { case (target, (key, value)) =>
        Using.resource(connection.prepareStatement("UPDATE " + quote(target) + " SET permission=? WHERE " + quote(key) + "=?")) { statement =>
          statement.setString(1, shared); statement.setString(2, value)
          if (statement.executeUpdate() != 1) throw new AssertionError("Exactly one test-owned native ACL must be granted")
        }
      }
    }
  }
  def saved(database: Database): Vector[Json] = database.connection { connection =>
    Using.resource(connection.createStatement()) { statement =>
      Using.resource(statement.executeQuery("SELECT document FROM " + quote(table) + " ORDER BY id")) { result =>
        val documents = Vector.newBuilder[Json]
        while (result.next()) documents += parser.parse(result.getString(1)).toOption.get
        documents.result()
      }
    }
  }
}
