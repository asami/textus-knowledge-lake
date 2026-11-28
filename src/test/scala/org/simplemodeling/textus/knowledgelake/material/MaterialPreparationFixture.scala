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
  val workerConfiguration: String = Json.obj("schema" -> Json.fromString("textus.material-preparation-worker/1"),
    "capability" -> Json.fromString("controlled-located-worker"), "destinationWorkspace" -> Json.fromString("prepared")).noSpaces
  val workerPngBase64: String = {
    val image = new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB)
    val output = new java.io.ByteArrayOutputStream
    javax.imageio.ImageIO.write(image, "png", output)
    java.util.Base64.getEncoder.encodeToString(output.toByteArray)
  }
  def workerOutput(locations: Vector[Json], pageCount: Int): Json = Json.obj(
    "schema" -> Json.fromString("textus.located-preparation-worker-output/1"), "pageCount" -> Json.fromInt(pageCount),
    "engine" -> Json.fromString("controlled portable peer"), "profile" -> Json.fromString("controlled, not Apple/live qualification"),
    "units" -> Json.fromValues(locations.map(value => Json.obj("location" -> value,
      "pngBase64" -> Json.fromString(workerPngBase64), "ocrReadings" -> Json.arr(Json.obj(
        "text" -> Json.fromString("8650 / 9650; R-7 / R-1"), "uncertainty" -> Json.fromString("controlled, unreviewed")))))))
  def installWorkerPeer(session: Session, result: org.goldenport.cncf.processexecution.ProcessExecutionResult):
      org.goldenport.cncf.processexecution.ProcessExecutionTestProfile = {
    import org.goldenport.cncf.processexecution.*
    import org.goldenport.cncf.context.{ExecutionContext, ScopeContext, ScopeKind}
    val capability = ProcessCapabilityId.parseC("controlled-located-worker").TAKE
    val profile = ProcessExecutionTestProfile(Map(capability -> result))
    val limits = ProcessExecutionLimits(Some(1000), Some(120000), Some(1000),
      Some(MaterialPreparationWorker.maximumInputBytes.toLong), Some(MaterialPreparationWorker.maximumOutputBytes.toLong),
      Some(65536), Some(10), Some(1024), Some(1), Some(1), Some(1))
    val definition = ProcessProgramDefinition.fromRuntimeC(capability, "controlled-worker", "controlled-unopened-location",
      Vector.empty, ProcessArgumentPolicy(Vector.empty, Set.empty), limits, Set.empty).TAKE
    val admission = ProcessExecutionAdmission.createC(ProcessExecutionPolicy.createC(Vector(definition)).TAKE,
      Vector(ProcessExecutionGrant(capability))).TAKE
    val parent = session.component.scopeContext
    session.component.withScopeContext(ScopeContext(ScopeKind.Runtime, "controlled-located-worker", Some(parent),
      ExecutionContext.create().observability, processexecutiondriveroption = Some(profile.driver),
      processexecutionadmissionoption = Some(admission)))
    profile
  }
  def workerReceipt(prepared: Json, pageCount: Int = 3): org.goldenport.cncf.processexecution.ProcessExecutionResult = {
    import org.goldenport.cncf.processexecution.*
    val text = workerOutput(prepared.hcursor.downField("selection").get[Vector[Json]]("locations").toOption.get,
      pageCount).noSpaces.getBytes(StandardCharsets.UTF_8).toVector
    ProcessExecutionResult(ProcessExecutionTermination.Exited(0), ProcessExecutionCapture(text, text.size.toLong, false),
      ProcessExecutionCapture(Vector.empty, 0, false), Vector.empty, 1, "controlled-worker")
  }
  def localWorkerParameters: Map[String, String] = Map(
    MaterialReferenceRuntime.modeKey.name -> "registered", MaterialPreparationProcessor.configurationKey.name -> processor(principal),
    MaterialPreparationWorker.configurationKey.name -> workerConfiguration,
    MaterialReferenceStorage.configurationKey.name -> Json.obj("schema" -> Json.fromString("textus.material-local-reference/1"),
      "id" -> Json.fromString("controlled-worker-source"), "allowedSubjects" -> Json.arr(Json.fromString(principal)),
      "lake" -> Json.fromString(lake), "logicalParent" -> Json.fromString(logicalParent),
      "destinationWorkspace" -> Json.fromString("metadata"), "maximumBytes" -> Json.fromInt(40000000),
      "bindings" -> Json.arr(Json.obj("id" -> Json.fromString("original"), "workspace" -> Json.fromString("source"),
        "path" -> Json.fromString("original.pdf")))).noSpaces)
  def localWorkerContribution: Json = Json.obj("schema" -> Json.fromString("textus.material-contribution/1"),
    "title" -> Json.fromString("Controlled local PDF"), "createdAt" -> Json.fromString("2026-11-28"),
    "classifications" -> Json.arr(), "provenance" -> Json.obj(), "documents" -> Json.arr(),
    "originals" -> Json.arr(Json.obj("resourceId" -> Json.fromString("detail"), "role" -> Json.fromString("original"),
      "mediaType" -> Json.fromString("application/pdf"), "byteLength" -> Json.fromInt(pdf.size),
      "sourceReference" -> Json.obj("schema" -> Json.fromString("textus.material-source-binding/1"),
        "bindingId" -> Json.fromString("original"), "workspace" -> Json.fromString("source"), "path" -> Json.fromString("original.pdf")))))
  def localWorkerPlan(source: java.nio.file.Path, metadata: java.nio.file.Path, prepared: java.nio.file.Path)(
    directory: java.nio.file.Path): Map[String, String] = {
    val owner = org.simplemodeling.textus.knowledgelake.KnowledgeLakeComponent.componentId.name
    val workspaces = Vector("source" -> source, "metadata" -> metadata, "prepared" -> prepared)
    val plan = Json.obj("schema" -> Json.fromString("cncf.runtime-process-execution.v3"),
      "programs" -> Json.arr(), "grants" -> Json.arr(), "sbtPrograms" -> Json.arr(), "gitPrograms" -> Json.arr(),
      "workspaces" -> Json.fromValues(workspaces.map { case (id, path) => Json.obj(
        "identity" -> Json.fromString(id), "root" -> Json.fromString(path.toString)) }),
      "workspaceGrants" -> Json.fromValues(workspaces.map { case (id, _) => Json.obj("componentId" -> Json.fromString(owner),
        "workspaceId" -> Json.fromString(id), "access" -> Json.fromString(if (id == "source") "read-only" else "manage")) }))
    val path = directory.resolve(".textus/config.json")
    val existing = parser.parse(java.nio.file.Files.readString(path, StandardCharsets.UTF_8)).toOption.get
    java.nio.file.Files.writeString(path, existing.mapObject(_.add(
      org.goldenport.cncf.config.CncfConfigurationParameterCatalog.SUBSYSTEM_PROCESS_EXECUTION_PLAN_KEY,
      Json.fromString(plan.noSpaces))).noSpaces, StandardCharsets.UTF_8)
    Map.empty
  }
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
