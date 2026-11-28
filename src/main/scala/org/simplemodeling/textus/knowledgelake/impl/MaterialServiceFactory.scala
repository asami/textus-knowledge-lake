package org.simplemodeling.textus.knowledgelake.impl

import cats.syntax.all.*
import io.circe.{Json, parser}
import org.goldenport.record.io.RecordEncoder
import java.util.Locale
import org.goldenport.{Consequence, ConsequenceT}
import org.goldenport.bag.{Bag, BagBackend, BinaryBag}
import org.goldenport.cncf.action.ActionCall
import org.goldenport.cncf.entity.EntitySnapshot
import org.goldenport.cncf.filestore.{FileStoreKind, FileStoreRef, GoogleDriveCredentials, GoogleDriveFileStore, GoogleDriveConnectionRuntime}
import org.goldenport.cncf.security.SecuritySubject
import org.goldenport.cncf.unitofwork.ExecUowM
import org.goldenport.cncf.workspace.{FileObservedReadResult, FileSourceStability}
import org.goldenport.datatype.{ContentType, MimeType}
import org.goldenport.http.{HttpResponse, HttpStatus}
import org.goldenport.protocol.operation.OperationResponse
import org.goldenport.record.Record
import org.simplemodeling.textus.knowledgelake.KnowledgeLakeComponent
import org.simplemodeling.textus.knowledgelake.material.*
import org.simplemodeling.textus.knowledgelake.{value => dto}
import org.simplemodeling.model.datatype.EntityId

/*
 * @since   Oct. 21, 2026
 *  version Oct. 28, 2026
 *  version Nov.  6, 2026
 *  version Nov. 12, 2026
 * @version Nov. 27, 2026
 */
private[knowledgelake] final class MaterialServiceFactory extends KnowledgeLakeComponent.MaterialServiceFactory {
  import KnowledgeLakeComponent.MaterialService.*
  import MaterialServiceFactory.*
  override def createRunMaterialPreparationActionCall(core: ActionCall.Core, action: MaterialPreparationRunCommand): RunMaterialPreparationActionCall =
    RunMaterialPreparationCall(core, action)
  override def createReadPreparedEvidenceActionCall(core: ActionCall.Core, action: MaterialPreparedEvidenceQuery): ReadPreparedEvidenceActionCall =
    ReadPreparedEvidenceCall(core, action)
  override def createPrepareMaterialActionCall(core: ActionCall.Core, action: MaterialPreparationCommand): PrepareMaterialActionCall =
    PrepareMaterialCall(core, action)
  override def createGetMaterialPreparationActionCall(core: ActionCall.Core, action: MaterialPreparationQuery): GetMaterialPreparationActionCall =
    GetMaterialPreparationCall(core, action)
  override def createCompleteMaterialPreparationActionCall(core: ActionCall.Core,
    action: MaterialPreparationCompletionCommand): CompleteMaterialPreparationActionCall = CompleteMaterialPreparationCall(core, action)
  override def createSearchMaterialsActionCall(core: ActionCall.Core, action: MaterialSearchQuery): SearchMaterialsActionCall =
    SearchCall(core, action)
  override def createGetMaterialActionCall(core: ActionCall.Core, action: MaterialSelectionQuery): GetMaterialActionCall =
    GetCall(core, action)
  override def createReadOriginalActionCall(core: ActionCall.Core, action: OriginalSelectionQuery): ReadOriginalActionCall =
    ReadCall(core, action)
  override def createCreateMaterialRegistrationActionCall(core: ActionCall.Core,
    action: MaterialRegistrationCreateCommand): CreateMaterialRegistrationActionCall = CreateRegistrationCall(core, action)
  override def createGetMaterialRegistrationActionCall(core: ActionCall.Core,
    action: MaterialRegistrationSelectionQuery): GetMaterialRegistrationActionCall = GetRegistrationCall(core, action)
  override def createMaterializeMaterialActionCall(core: ActionCall.Core,
    action: MaterialRegistrationMaterializeCommand): MaterializeMaterialActionCall = MaterializeCall(core, action)
}

private[knowledgelake] object MaterialServiceFactory {
  import KnowledgeLakeComponent.MaterialService.*

  private trait PreparationSource extends MaterialPreparationSupport {
    private def _worker: Consequence[MaterialPreparationWorkerConfiguration] = core.component.collect {
      case runtime: MaterialPreparationRuntime => runtime._material_preparation_worker
    }.flatten.fold[Consequence[MaterialPreparationWorkerConfiguration]](
      Consequence.serviceUnavailable("Located preparation worker is unavailable"))(Consequence.success)

    protected final def run_preparation(identity: String, revision: Long): ExecUowM[Json] = for {
      subject <- exec_from(preparation_subject())
      processor <- exec_from(preparation_processor.fold[Consequence[MaterialPreparationProcessor]](
        Consequence.serviceUnavailable("Preparation processor is unavailable"))(Consequence.success))
      _ <- exec_from(if (subject == processor.completionSubject) Consequence.unit
        else Consequence.securityPermissionDenied("Caller is not the admitted preparation processor"))
      loaded <- load_preparation(identity)
      document = loaded.entity.document
      _ <- exec_from(if (loaded.revision.value == revision && document.state == MaterialPreparationState.Pending &&
        document.processingOwner.contains(processor.ownerRef)) Consequence.unit
        else Consequence.operationConflict("runMaterialPreparation", Vector(org.goldenport.observation.Descriptor.Facet.Reason("preparation-not-pending-or-stale"))))
      registrationid <- exec_from(EntityId.parse(document.registrationId))
      registration <- get_material_registration(registrationid)
      original = registration.entity
      _ <- exec_from(if (original.document.status == MaterialRegistrationDocument.Status.Registered &&
        original.document.location.urn == document.selection.materialRef) Consequence.unit
        else Consequence.operationConflict("runMaterialPreparation", Vector(org.goldenport.observation.Descriptor.Facet.Reason("material-registration-changed"))))
      media <- exec_from(preparation_media(original, document.selection))
      _ <- exec_from(if (processor.mediaTypes.contains(media)) Consequence.unit
        else Consequence.serviceUnavailable("Processor media capability is unavailable"))
      configuration <- exec_from(_local_configuration(core).fold[Consequence[MaterialReferenceStorage]](
        Consequence.serviceUnavailable("Exact original-byte binding is unavailable for this source"))(Consequence.success))
      worker <- exec_from(_worker)
      // Check all admitted source roots, including unused originals, before any derived write.
      _ <- configuration.bindings.foldLeft(exec_from(Consequence.unit)) { (previous, binding) => for {
        _ <- previous
        _ <- file_separate_roots(binding.target, worker.destination)
      } yield () }
      path <- exec_from(MaterialPreparationWorker.path(document.processingRunId.get))
      attemptpath <- exec_from(org.goldenport.cncf.workspace.WorkspaceFilePath.parseC(path.value + ".attempt.json"))
      previous <- file_read_text(worker.destination, attemptpath, org.goldenport.cncf.workspace.FileReadPolicy(
        org.goldenport.cncf.resource.ResourceReadLimits(MaterialPreparationWorker.maximumOutputBytes)))
      _ <- exec_from(if (previous.text.isEmpty) Consequence.unit else Consequence.operationConflict("runMaterialPreparation", Vector(org.goldenport.observation.Descriptor.Facet.Reason("processing-run-already-attempted"))))
      observation <- observe_PreparationSource(original, document.selection.resourceId)
      _ <- exec_from(if (observation == document.sourceObservation) Consequence.unit else Consequence.operationConflict("runMaterialPreparation", Vector(org.goldenport.observation.Descriptor.Facet.Reason("source-observation-changed"))))
      observed <- observe_referenced_original(original.document, document.selection.resourceId, configuration)
      bytes <- exec_from(observed._2.bytes.filter(value => value.size.toLong ==
        document.sourceObservation.hcursor.get[Long]("byteLength").toOption.getOrElse(-1L) &&
        MaterialContentIntegrity.compare(Some(observed._1.baseline), Some(value)) == MaterialContentIntegrity.Comparison.Matched &&
        observed._2.stability != FileSourceStability.Changed).fold[Consequence[Vector[Byte]]](
          Consequence.resourceInvalid("Original bytes are unavailable or changed"))(Consequence.success))
      request <- exec_from(MaterialPreparationWorker.requestC(worker, document, media, bytes))
      // Native CreateNew serializes this exact run across callers and survives uncertain launch/acknowledgement.
      attempt = Json.obj("schema" -> Json.fromString("textus.located-preparation-attempt/1"),
        "preparedMaterialId" -> Json.fromString(identity), "revision" -> Json.fromLong(revision),
        "processingRunId" -> Json.fromString(document.processingRunId.get)).noSpaces
      claimed <- file_write_text(worker.destination, attemptpath, attempt, org.goldenport.cncf.workspace.FileWriteMode.CreateNew)
      _ <- exec_from(if (claimed.outcome == org.goldenport.cncf.workspace.FileWriteOutcome.Created) Consequence.unit
        else Consequence.operationConflict("runMaterialPreparation", Vector(org.goldenport.observation.Descriptor.Facet.Reason("processing-run-claim-conflict"))))
      executed <- process_exec(request)
      bundle <- exec_from(MaterialPreparationWorker.outputC(executed, document, media))
      // Reobserve before storing derivatives; completion reauthorizes/reobserves once more.
      current <- observe_PreparationSource(original, document.selection.resourceId)
      _ <- exec_from(if (current == document.sourceObservation) Consequence.unit else Consequence.operationConflict("runMaterialPreparation", Vector(org.goldenport.observation.Descriptor.Facet.Reason("source-observation-changed"))))
      payload = bundle.noSpaces
      written <- file_write_text(worker.destination, path, payload, org.goldenport.cncf.workspace.FileWriteMode.CreateNew,
        org.goldenport.cncf.workspace.FileWritePolicy(org.goldenport.cncf.resource.ResourceReadLimits(MaterialPreparationWorker.maximumOutputBytes)))
      _ <- exec_from(if (written.outcome == org.goldenport.cncf.workspace.FileWriteOutcome.Created) Consequence.unit
        else Consequence.operationConflict("runMaterialPreparation", Vector(org.goldenport.observation.Descriptor.Facet.Reason("prepared-evidence-create-conflict"))))
      reopened <- file_read_text(worker.destination, path, org.goldenport.cncf.workspace.FileReadPolicy(
        org.goldenport.cncf.resource.ResourceReadLimits(MaterialPreparationWorker.maximumOutputBytes)))
      _ <- exec_from(if (reopened.text.contains(payload)) Consequence.unit
        else Consequence.resourceInvalid("Prepared evidence storage could not be confirmed"))
      result <- complete_material_preparation(identity, revision, bundle.hcursor.downField("completion").focus.get)
    } yield result

    protected final def read_prepared_evidence(identity: String, reference: String): ExecUowM[Vector[Byte]] = for {
      // Owner read applies ordinary native and exact source authorization and reobservation.
      _ <- get_material_preparation(identity)
      loaded <- load_preparation(identity)
      document = loaded.entity.document
      _ <- exec_from(if (document.state == MaterialPreparationState.Ready) Consequence.unit
        else Consequence.resourceNotFound("Prepared evidence is not ready"))
      worker <- exec_from(_worker)
      run <- exec_from(document.processingRunId.fold[Consequence[String]](
        Consequence.resourceInvalid("Prepared processing run is absent"))(Consequence.success))
      index <- exec_from(document.selection.locations.toVector.indices.find(index =>
        document.completion.exists(_.units(index).hcursor.get[Vector[String]]("visualReferences").toOption.exists(_.contains(reference)))).fold[Consequence[Int]](
          Consequence.resourceNotFound("Prepared evidence reference was not found"))(Consequence.success))
      _ <- exec_from(if (MaterialPreparationWorker.reference(run, index) == reference) Consequence.unit
        else Consequence.resourceNotFound("Prepared evidence reference is not canonical for this run and location"))
      path <- exec_from(MaterialPreparationWorker.path(run))
      stored <- file_read_text(worker.destination, path, org.goldenport.cncf.workspace.FileReadPolicy(
        org.goldenport.cncf.resource.ResourceReadLimits(MaterialPreparationWorker.maximumOutputBytes)))
      bundle <- exec_from(stored.text.flatMap(parser.parse(_).toOption).filter(value =>
        document.completion.exists(result => value.hcursor.downField("completion").focus.contains(result.json)))
        .fold[Consequence[Json]](Consequence.resourceInvalid("Prepared evidence is missing or changed"))(Consequence.success))
      text <- exec_from(bundle.hcursor.get[Vector[Json]]("units").toOption.flatMap(_.lift(index)).filter(value =>
        value.hcursor.downField("location").focus.contains(document.selection.locations.toVector(index).json))
        .flatMap(_.hcursor.get[String]("pngBase64").toOption).fold[Consequence[String]](
          Consequence.resourceInvalid("Prepared PNG is missing"))(Consequence.success))
      bytes <- exec_from(MaterialPreparationWorker.pngC(text))
    } yield bytes

    protected def observe_PreparationSource(record: MaterialRegistrationRecord, resourceId: String): ExecUowM[Json] = for {
      original <- exec_from(record.document.contribution.originals.find(_.resourceId == resourceId)
        .fold[Consequence[MaterialOriginalContribution]](Consequence.resourceNotFound("Material original was not found"))(Consequence.success))
      evidence <- if (record.document.references.isDefined) for {
        configuration <- exec_from(_local_configuration(core).fold[Consequence[MaterialReferenceStorage]](
          Consequence.serviceUnavailable("Material source binding is unavailable"))(Consequence.success))
        observed <- observe_referenced_original(record.document, resourceId, configuration)
        _ <- exec_from(if (observed._2.bytes.isEmpty) Consequence.resourceNotFound("Material original is unavailable")
          else if (MaterialContentIntegrity.compare(Some(observed._1.baseline), observed._2.bytes) !=
            MaterialContentIntegrity.Comparison.Matched || observed._2.stability == FileSourceStability.Changed)
              Consequence.operationConflict("materialPreparation", Vector(org.goldenport.observation.Descriptor.Facet.Reason("original-changed")))
          else Consequence.unit)
      } yield Json.fromFields(Vector("contentState" -> Json.fromString("matched"), "sourceIdentity" -> Json.fromString("unknown"),
        "readStability" -> Json.fromString("unknown"), "limitation" -> Json.fromString(
          "Complete original matched the registered byte baseline; source identity and stable reading remain unknown.")) ++
        observed._2.before.map(value => "before" -> MaterialReferencedOriginal.Version(value.size, value.modifiedMillis, value.createdMillis).json) ++
        observed._2.after.map(value => "after" -> MaterialReferencedOriginal.Version(value.size, value.modifiedMillis, value.createdMillis).json))
      else for {
        selected <- exec_from(_registered_resource(core, record, resourceId))
        _ <- exec_from(_connection_configured(core, "Material original connection is unavailable"))
        credentials <- exec_from(GoogleDriveCredentials.managedConnectionC(selected._1.storage.connectionid))
        store <- exec_from(GoogleDriveFileStore.createC(selected._2, credentials))
        observation <- MaterialEvidenceObservation.observe(record.document.location.urn, selected._1, store)
        json <- exec_from(parser.parse(RecordEncoder.json(observation)).fold(
          _ => Consequence.resourceInvalid("Invalid Material source observation"), Consequence.success))
      } yield json
    } yield Json.obj("mediaType" -> Json.fromString(original.mediaType), "byteLength" -> Json.fromLong(original.byteLength),
      "observation" -> evidence)
  }
  private final case class RunMaterialPreparationCall(core: ActionCall.Core, override val action: MaterialPreparationRunCommand)
      extends RunMaterialPreparationActionCall with PreparationSource {
    protected def build_Program: ExecUowM[OperationResponse] = for {
      _ <- exec_from(_registration_mode(core))
      query <- exec_from(dto.MaterialPreparationRunCommand.createC(action.request.toRecord))
      result <- run_preparation(query.preparedMaterialId, query.revision)
    } yield OperationResponse.Json(result)
  }
  private final case class ReadPreparedEvidenceCall(core: ActionCall.Core, override val action: MaterialPreparedEvidenceQuery)
      extends ReadPreparedEvidenceActionCall with PreparationSource {
    protected def build_Program: ExecUowM[OperationResponse] = for {
      _ <- exec_from(_registration_mode(core))
      query <- exec_from(dto.MaterialPreparedEvidenceQuery.createC(action.request.toRecord))
      bytes <- read_prepared_evidence(query.preparedMaterialId, query.evidenceRef)
      binary = BinaryBag.Instance(Bag.Instance(BagBackend.InMemory(bytes.toArray)))
    } yield OperationResponse.Http(HttpResponse.Binary(HttpStatus.Ok, ContentType(MimeType("image/png"), None), binary,
      Record.data("Cache-Control" -> "private, no-store", "X-Content-Type-Options" -> "nosniff",
        "Content-Disposition" -> "attachment; filename=\"prepared.png\"")))
  }
  private final case class PrepareMaterialCall(core: ActionCall.Core, override val action: MaterialPreparationCommand)
      extends PrepareMaterialActionCall with PreparationSource {
    protected def build_Program: ExecUowM[OperationResponse] = for {
      _ <- exec_from(_registration_mode(core))
      query <- exec_from(dto.MaterialPreparationCommand.createC(action.request.toRecord))
      result <- prepare_material(query.requestId, query.selection)
    } yield OperationResponse.Json(result)
  }
  private final case class GetMaterialPreparationCall(core: ActionCall.Core, override val action: MaterialPreparationQuery)
      extends GetMaterialPreparationActionCall with PreparationSource {
    protected def build_Program: ExecUowM[OperationResponse] = for {
      _ <- exec_from(_registration_mode(core))
      query <- exec_from(dto.MaterialPreparationQuery.createC(action.request.toRecord))
      result <- get_material_preparation(query.preparedMaterialId)
    } yield OperationResponse.Json(result)
  }
  private final case class CompleteMaterialPreparationCall(core: ActionCall.Core, override val action: MaterialPreparationCompletionCommand)
      extends CompleteMaterialPreparationActionCall with PreparationSource {
    protected def build_Program: ExecUowM[OperationResponse] = for {
      _ <- exec_from(_registration_mode(core))
      query <- exec_from(dto.MaterialPreparationCompletionCommand.createC(action.request.toRecord))
      result <- complete_material_preparation(query.preparedMaterialId, query.revision, query.completion)
    } yield OperationResponse.Json(result)
  }

  private def _registration_mode(core: ActionCall.Core): Consequence[Unit] = _mode(core).flatMap {
    case MaterialReferenceRuntime.Mode.Registered => Consequence.unit
    case MaterialReferenceRuntime.Mode.Bootstrap | MaterialReferenceRuntime.Mode.Packages =>
      Consequence.serviceUnavailable("Material registration requires registered mode")
  }
  private def _registration_configuration(core: ActionCall.Core): Consequence[MaterialRegistrationConfiguration] =
    core.component.collect { case runtime: MaterialRegistrationRuntime => runtime }
      .flatMap(_._material_registration_configuration).fold[Consequence[MaterialRegistrationConfiguration]](
        Consequence.serviceUnavailable("Material registration is unavailable"))(Consequence.success)
  private def _local_configuration(core: ActionCall.Core): Option[MaterialReferenceStorage] =
    core.component.collect { case runtime: MaterialRegistrationRuntime => runtime }
      .flatMap(_._material_local_reference_configuration)
  private def _local_subject(core: ActionCall.Core, configuration: MaterialReferenceStorage): Consequence[Unit] =
    if (configuration.allowedSubjects.contains(SecuritySubject.from(core.executionContext.security).subjectId)) Consequence.unit
    else Consequence.securityPermissionDenied("Material registration caller is not admitted")
  private def _registration_subject(core: ActionCall.Core, configuration: MaterialRegistrationConfiguration): Consequence[Unit] =
    if (configuration.allowedsubjects.contains(SecuritySubject.from(core.executionContext.security).subjectId)) Consequence.unit
    else Consequence.securityPermissionDenied("Material registration caller is not admitted")
  private def _registration_result(snapshot: EntitySnapshot[MaterialRegistrationRecord]): OperationResponse =
    OperationResponse.RecordResponse(dto.MaterialRegistrationResult(snapshot.entity.id.value, snapshot.revision.value,
      snapshot.entity.document.status.value, snapshot.entity.document.location.urn).toRecord())

  private final case class CreateRegistrationCall(core: ActionCall.Core, override val action: MaterialRegistrationCreateCommand)
      extends CreateMaterialRegistrationActionCall with MaterialRegistrationSupport {
    protected def build_Program: ExecUowM[OperationResponse] = for {
      _ <- exec_from(_registration_mode(core))
      snapshot <- _local_configuration(core) match {
        case Some(configuration) => for {
          _ <- exec_from(_local_subject(core, configuration))
          contribution <- exec_from(MaterialContribution.parseC(action.contribution))
          _ <- exec_from(reference_bindings(contribution, configuration))
          result <- create_material_registration(contribution, configuration.lake, configuration.logicalParent, configuration.id)
        } yield result
        case None => for {
          configuration <- exec_from(_registration_configuration(core))
          _ <- exec_from(_registration_subject(core, configuration))
          contribution <- exec_from(MaterialContribution.parseC(action.contribution))
          _ <- exec_from(MaterialRegistrationSource._admit(contribution, configuration))
          result <- create_material_registration(contribution, configuration.lake, configuration.logicalparent, configuration.id)
        } yield result
      }
    } yield _registration_result(snapshot)
  }
  private final case class GetRegistrationCall(core: ActionCall.Core, override val action: MaterialRegistrationSelectionQuery)
      extends GetMaterialRegistrationActionCall with MaterialRegistrationSupport {
    protected def build_Program: ExecUowM[OperationResponse] = for {
      _ <- exec_from(_registration_mode(core))
      query <- exec_from(dto.MaterialRegistrationSelectionQuery.createC(action.request.toRecord))
      identity <- exec_from(EntityId.parse(query.registrationId))
      snapshot <- get_material_registration(identity)
    } yield _registration_result(snapshot)
  }
  private final case class MaterializeCall(core: ActionCall.Core, override val action: MaterialRegistrationMaterializeCommand)
      extends MaterializeMaterialActionCall with MaterialRegistrationSupport {
    protected def build_Program: ExecUowM[OperationResponse] = for {
      _ <- exec_from(_registration_mode(core))
      query <- exec_from(dto.MaterialRegistrationMaterializeCommand.createC(action.request.toRecord))
      identity <- exec_from(EntityId.parse(query.registrationId))
      loaded <- get_material_registration(identity)
      _ <- exec_from(loaded.entity.document.beginC)
      snapshot <- _local_configuration(core) match {
        case Some(configuration) => for {
          _ <- exec_from(_local_subject(core, configuration))
          result <- materialize_referenced_registration(identity, configuration)
        } yield result
        case None => _materialize_copy(identity, loaded)
      }
    } yield _registration_result(snapshot)

    private def _materialize_copy(identity: EntityId, loaded: EntitySnapshot[MaterialRegistrationRecord]): ExecUowM[EntitySnapshot[MaterialRegistrationRecord]] = for {
      configuration <- exec_from(_registration_configuration(core))
      _ <- exec_from(_registration_subject(core, configuration))
      document = loaded.entity.document
      _ <- exec_from(if (document.storageBinding == configuration.id && document.location.lake == configuration.lake &&
        document.location.logicalPath.split("/", -1).dropRight(1).mkString("/") == configuration.logicalparent)
          Consequence.unit else Consequence.resourceInvalid("Material registration does not match its configured destination"))
      originals <- exec_from(MaterialRegistrationSource._admit(document.contribution, configuration))
      _ <- exec_from(_connection_configured(core, "Material registration connection is unavailable"))
      credentials <- exec_from(GoogleDriveCredentials.managedConnectionC(configuration.connectionid))
      store <- exec_from(GoogleDriveFileStore.createC(configuration.storename, credentials))
      writer <- exec_from(MaterialPackageWriter.createC(store, configuration.lake, configuration.logicalparent,
        FileStoreRef(store.name, configuration.destinationparentkey)))
      source = MaterialRegistrationSource._create(configuration, store, originals)
      snapshot <- materialize_material_registration(identity, writer, source)
    } yield snapshot
  }

  private def _mode(core: ActionCall.Core): Consequence[MaterialReferenceRuntime.Mode] =
    MaterialParticipantAdmission.forComponentC(core.component, core.executionContext.security).flatMap { _ =>
    val subject = SecuritySubject.from(core.executionContext.security)
    if (!subject.isProviderAuthenticated) Consequence.securityPermissionDenied("Material caller authentication is required")
    else core.component.collect { case runtime: MaterialReferenceRuntime => runtime }
      .fold[Consequence[MaterialReferenceRuntime.Mode]](Consequence.serviceUnavailable("Material reference runtime is unavailable"))(
        runtime => Consequence.success(runtime._material_reference_mode))
  }
  private def _catalog(core: ActionCall.Core): Consequence[(String, MaterialCatalog)] =
    MaterialParticipantAdmission.forComponentC(core.component, core.executionContext.security).flatMap { _ =>
    val subject = SecuritySubject.from(core.executionContext.security)
    if (!subject.isProviderAuthenticated) Consequence.securityPermissionDenied("Material caller authentication is required")
    else core.component.collect { case runtime: MaterialReferenceRuntime => runtime }.flatMap(_.materialCatalog)
      .fold[Consequence[(String, MaterialCatalog)]](Consequence.serviceUnavailable("Material reference catalog is unavailable"))(
        catalog => Consequence.success(subject.subjectId -> catalog))
  }
  private def _selector(value: String, maximum: Int): Consequence[Unit] =
    if (MaterialCatalog.validText(value, maximum)) Consequence.unit
    else Consequence.argumentInvalid("Material selection is invalid")

  private def _packages(core: ActionCall.Core): Consequence[(String, MaterialPackageReadCatalog)] =
    core.component.collect { case runtime: MaterialReferenceRuntime => runtime }.flatMap(_._material_package_catalog)
      .fold[Consequence[(String, MaterialPackageReadCatalog)]](
        Consequence.serviceUnavailable("Material package read configuration is unavailable"))(
        catalog => Consequence.success(SecuritySubject.from(core.executionContext.security).subjectId -> catalog))

  private def _package_snapshot(core: ActionCall.Core,
    binding: MaterialPackageReadCatalog.Binding): ExecUowM[MaterialPackageReader.Snapshot] = for {
    _ <- _package_pure(_connection_configured(core, "Material package connection is unavailable"))
    credentials <- _package_pure(GoogleDriveCredentials.managedConnectionC(binding.connectionid))
    store <- _package_pure(GoogleDriveFileStore.createC(binding.storename, credentials))
    snapshot <- MaterialPackageReader._read(binding, store)
  } yield snapshot

  private def _package_search(core: ActionCall.Core, query: dto.MaterialSearchQuery): ExecUowM[Record] = for {
    admitted <- _package_pure(_packages(core))
    snapshots <- admitted._2.authorized(admitted._1).foldLeft(
      _package_pure(Consequence.success(Vector.empty[MaterialPackageReader.Snapshot]))) { (previous, binding) => for {
        accumulated <- previous
        snapshot <- _package_snapshot(core, binding)
      } yield accumulated :+ snapshot
    }
  } yield {
    val needle = query.text.getOrElse("").toLowerCase(Locale.ROOT)
    val matches = snapshots.filter(value => value.title.toLowerCase(Locale.ROOT).contains(needle) ||
      value.materialref.toLowerCase(Locale.ROOT).contains(needle)).sortBy(_.materialref)
    val offset = query.offset.getOrElse(0)
    val limit = query.limit.getOrElse(20)
    Record.data("items" -> matches.slice(offset, (offset.toLong + limit).min(Int.MaxValue).toInt).map(_.summary),
      "offset" -> offset, "limit" -> limit, "hasMore" -> (offset.toLong + limit < matches.size.toLong))
  }

  private def _package_get(core: ActionCall.Core, reference: String): ExecUowM[MaterialPackageReader.Snapshot] = for {
    admitted <- _package_pure(_packages(core))
    binding <- _package_pure(admitted._2.resolve(admitted._1, reference))
    snapshot <- _package_snapshot(core, binding)
  } yield snapshot

  private def _package_pure[A](value: Consequence[A]): ExecUowM[A] = ConsequenceT.fromConsequence(value)

  private def _registered_metadata(record: MaterialRegistrationRecord): Record = {
    val document = record.document
    Record.data("materialRef" -> document.location.urn, "title" -> document.contribution.title,
      "resources" -> document.contribution.originals.map(original => Record.data("resourceId" -> original.resourceId,
        "role" -> original.role, "mediaType" -> original.mediaType, "byteLength" -> original.byteLength)),
      "provenance" -> Vector(Record.data("kind" -> "registration", "reference" -> record.id.value)))
  }

  private def _local_evidence(materialref: String, resourceid: String, reference: MaterialReferencedOriginal,
    observed: FileObservedReadResult): Record = {
    val comparison = MaterialContentIntegrity.compare(Some(reference.baseline), observed.bytes) match {
      case MaterialContentIntegrity.Comparison.Matched => "matched"
      case MaterialContentIntegrity.Comparison.Changed => "changed"
      case MaterialContentIntegrity.Comparison.Unverified => "unverified"
      case MaterialContentIntegrity.Comparison.Unavailable => "unavailable"
    }
    val stability = observed.stability match {
      case FileSourceStability.Changed => "changed"
      case FileSourceStability.Unknown => "unknown"
    }
    Record.data("materialRef" -> materialref, "resourceId" -> resourceid,
      "contentState" -> comparison, "sourceIdentity" -> "unknown", "readStability" -> stability,
      "limitation" -> "Content equality does not establish source identity, stable reading, approval, or prior evidence readiness")
  }

  private def _selected_resources(ids: Vector[String], resources: Vector[MaterialResourceBinding]):
      Consequence[Vector[MaterialResourceBinding]] = {
    ids.foldLeft(Consequence.success(Vector.empty[MaterialResourceBinding]): Consequence[Vector[MaterialResourceBinding]]) {
      (previous, id) => for {
        selected <- previous
        resource <- resources.find(_.resourceid == id).fold[Consequence[MaterialResourceBinding]](
          Consequence.resourceNotFound("Material resource was not found"))(Consequence.success)
      } yield selected :+ resource
    }
  }

  private def _registered_resource(core: ActionCall.Core, record: MaterialRegistrationRecord, resourceid: String):
      Consequence[(MaterialResourceBinding, String)] = {
    val document = record.document
    for {
      index <- Option(document.contribution.originals.indexWhere(_.resourceId == resourceid)).filter(_ >= 0)
        .fold[Consequence[Int]](Consequence.resourceNotFound("Material resource was not found"))(Consequence.success)
      binding <- core.component.collect { case runtime: MaterialReferenceRuntime => runtime }
        .flatMap(_._material_read_binding(document.storageBinding))
        .fold[Consequence[MaterialReferenceRuntime.ReadBinding]](
          Consequence.serviceUnavailable("Registered Material original access is unavailable"))(Consequence.success)
      stored <- document.stored.fold[Consequence[MaterialRegistrationDocument.Stored]](_invalid)(Consequence.success)
      _ <- if ((Vector(stored.root, stored.manifest) ++ stored.files.flatMap(file => Vector(file.reference, file.parent)))
        .forall(_.store == binding.storename)) Consequence.unit else _invalid
      file <- stored.files.lift(index).fold[Consequence[MaterialRegistrationDocument.File]](_invalid)(Consequence.success)
      original = document.contribution.originals(index)
    } yield MaterialResourceBinding(original.resourceId, original.mediaType, Some(original.byteLength),
      MaterialStorage(binding.connectionid, file.reference.key, file.parent.key)) -> binding.storename
  }

  private def _observed_metadata(core: ActionCall.Core, materialref: String, metadata: Record,
      resources: Vector[(MaterialResourceBinding, String)]): ExecUowM[Record] = {
    if (resources.isEmpty) _package_pure(Consequence.success(metadata))
    else for {
      _ <- _package_pure(_connection_configured(core, "Material original connection is unavailable"))
      observed <- resources.foldLeft(_package_pure(Consequence.success(Vector.empty[Record]))) {
        case (previous, (resource, storename)) => for {
          accumulated <- previous
          credentials <- _package_pure(GoogleDriveCredentials.managedConnectionC(resource.storage.connectionid))
          store <- _package_pure(GoogleDriveFileStore.createC(storename, credentials))
          observation <- MaterialEvidenceObservation.observe(materialref, resource, store)
        } yield accumulated :+ observation
      }
    } yield metadata ++ Record.data("observedEvidence" -> observed)
  }

  private final case class SearchCall(core: ActionCall.Core, override val action: MaterialSearchQuery)
      extends SearchMaterialsActionCall with MaterialRegistrationSupport {
    protected def build_Program: ExecUowM[OperationResponse] = for {
      query <- exec_from(dto.MaterialSearchQuery.createC(action.request.toRecord))
      _ <- exec_from(if (query.text.forall(text => text.length <= 256 && !text.exists(Character.isISOControl)) &&
          query.offset.forall(_ >= 0) && query.limit.forall(limit => limit >= 1 && limit <= 100)) Consequence.unit
        else Consequence.argumentInvalid("Material search parameters are invalid"))
      mode <- exec_from(_mode(core))
      result <- mode match {
        case MaterialReferenceRuntime.Mode.Bootstrap => exec_from(_catalog(core)).map(admitted =>
          admitted._2.search(admitted._1, query.text, query.offset.getOrElse(0), query.limit.getOrElse(20)))
        case MaterialReferenceRuntime.Mode.Registered =>
          search_registered_materials(query.text, query.offset.getOrElse(0), query.limit.getOrElse(20))
        case MaterialReferenceRuntime.Mode.Packages => _package_search(core, query)
      }
    } yield OperationResponse.RecordResponse(result)
  }
  private final case class GetCall(core: ActionCall.Core, override val action: MaterialSelectionQuery)
      extends GetMaterialActionCall with MaterialRegistrationSupport {
    protected def build_Program: ExecUowM[OperationResponse] = for {
      query <- exec_from(dto.MaterialSelectionQuery.createC(action.request.toRecord))
      _ <- exec_from(_selector(query.materialRef, 2048))
      ids <- exec_from(MaterialEvidenceObservation.selectionC(query.evidenceResourceIds))
      mode <- exec_from(_mode(core))
      result <- mode match {
        case MaterialReferenceRuntime.Mode.Bootstrap => for {
          admitted <- exec_from(_catalog(core))
          entry <- exec_from(admitted._2.resolve(admitted._1, query.materialRef))
          resources <- exec_from(_selected_resources(ids, entry.resources))
          metadata <- _observed_metadata(core, query.materialRef, entry.metadata, resources.map(_ -> "knowledge-lake-originals"))
        } yield metadata
        case MaterialReferenceRuntime.Mode.Registered => for {
          record <- get_registered_material(query.materialRef)
          _ <- exec_from(if (ids.forall(id => record.document.contribution.originals.exists(_.resourceId == id))) Consequence.unit
            else Consequence.resourceNotFound("Material resource was not found"))
          metadata <- if (record.document.references.isDefined) _local_metadata(record, ids)
          else for {
            resources <- exec_from(ids.foldLeft[Consequence[Vector[(MaterialResourceBinding, String)]]](
              Consequence.success(Vector.empty)) { (previous, id) => for {
              selected <- previous
              resource <- _registered_resource(core, record, id)
            } yield selected :+ resource })
            value <- _observed_metadata(core, query.materialRef, _registered_metadata(record), resources)
          } yield value
        } yield metadata
        case MaterialReferenceRuntime.Mode.Packages => for {
          snapshot <- _package_get(core, query.materialRef)
          resources <- exec_from(_selected_resources(ids, snapshot.originals.map(_.binding)))
          metadata <- _observed_metadata(core, query.materialRef, snapshot.metadata,
            resources.map(resource => resource -> snapshot.originals.find(_.resourceid == resource.resourceid).get.reference.store))
        } yield metadata
      }
    } yield OperationResponse.RecordResponse(result)

    private def _local_metadata(record: MaterialRegistrationRecord, ids: Vector[String]): ExecUowM[Record] = for {
      configuration <- exec_from(_local_configuration(core).fold[Consequence[MaterialReferenceStorage]](
        Consequence.serviceUnavailable("Material source binding is unavailable"))(Consequence.success))
      observations <- ids.foldLeft(exec_from(Consequence.success(Vector.empty[Record]))) { (previous, id) => for {
        accumulated <- previous
        observed <- observe_referenced_original(record.document, id, configuration)
      } yield accumulated :+ _local_evidence(record.document.location.urn, id, observed._1, observed._2) }
    } yield _registered_metadata(record) ++ Record.data("observedEvidence" -> observations)
  }
  private final case class ReadCall(core: ActionCall.Core, override val action: OriginalSelectionQuery)
      extends ReadOriginalActionCall with MaterialRegistrationSupport {
    protected def build_Program: ExecUowM[OperationResponse] = for {
      query <- exec_from(dto.OriginalSelectionQuery.createC(action.request.toRecord))
      _ <- exec_from(_selector(query.materialRef, 2048))
      _ <- exec_from(_selector(query.resourceId, 256))
      mode <- exec_from(_mode(core))
      result <- mode match {
        case MaterialReferenceRuntime.Mode.Bootstrap => _read_bootstrap(query)
        case MaterialReferenceRuntime.Mode.Registered => _read_registered(query)
        case MaterialReferenceRuntime.Mode.Packages => _read_package(query)
      }
    } yield result

    private def _read_bootstrap(query: dto.OriginalSelectionQuery): ExecUowM[OperationResponse] = for {
      admitted <- exec_from(_catalog(core))
      entry <- exec_from(admitted._2.resolve(admitted._1, query.materialRef))
      resource <- exec_from(entry.resources.find(_.resourceid == query.resourceId)
        .fold[Consequence[MaterialResourceBinding]](Consequence.resourceNotFound("Material resource was not found"))(Consequence.success))
      result <- _read_resource(resource, "knowledge-lake-originals")
    } yield result

    private def _read_registered(query: dto.OriginalSelectionQuery): ExecUowM[OperationResponse] = for {
      record <- get_registered_material(query.materialRef)
      result <- if (record.document.references.isDefined) _read_local(record, query.resourceId)
        else for {
          selected <- exec_from(_registered_resource(core, record, query.resourceId))
          value <- _read_resource(selected._1, selected._2)
        } yield value
    } yield result

    private def _read_local(record: MaterialRegistrationRecord, resourceid: String): ExecUowM[OperationResponse] = for {
      configuration <- exec_from(_local_configuration(core).fold[Consequence[MaterialReferenceStorage]](
        Consequence.serviceUnavailable("Material source binding is unavailable"))(Consequence.success))
      original <- exec_from(record.document.contribution.originals.find(_.resourceId == resourceid)
        .fold[Consequence[MaterialOriginalContribution]](Consequence.resourceNotFound("Material resource was not found"))(Consequence.success))
      observed <- observe_referenced_original(record.document, resourceid, configuration)
      bytes <- exec_from(observed._2.bytes.fold[Consequence[Vector[Byte]]](
        Consequence.resourceNotFound("Material original is unavailable"))(Consequence.success))
      _ <- exec_from(if (MaterialContentIntegrity.compare(Some(observed._1.baseline), Some(bytes)) ==
        MaterialContentIntegrity.Comparison.Matched && observed._2.stability != FileSourceStability.Changed) Consequence.unit
        else Consequence.operationConflict("readOriginal", Vector(org.goldenport.observation.Descriptor.Facet.Reason("original-changed"))))
      binary = BinaryBag.Instance(Bag.Instance(BagBackend.InMemory(bytes.toArray)))
    } yield OperationResponse.Http(HttpResponse.Binary(HttpStatus.Ok, ContentType(MimeType(original.mediaType), None), binary,
      Record.data("Cache-Control" -> "private, no-store", "X-Content-Type-Options" -> "nosniff",
        "Content-Security-Policy" -> "default-src 'none'; sandbox", "Content-Disposition" -> "attachment; filename=\"original\"",
        "X-Material-Content-State" -> "matched", "X-Material-Source-Identity" -> "unknown",
        "X-Material-Read-Stability" -> "unknown")))

    private def _read_package(query: dto.OriginalSelectionQuery): ExecUowM[OperationResponse] = for {
      _ <- exec_from(if (query.resourceId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) Consequence.unit
        else Consequence.argumentInvalid("Material selection is invalid"))
      snapshot <- _package_get(core, query.materialRef)
      original <- exec_from(snapshot.originals.find(_.resourceid == query.resourceId)
        .fold[Consequence[MaterialPackageReader.Original]](
          Consequence.resourceNotFound("Material resource was not found"))(Consequence.success))
      result <- _read_resource(original.binding, original.reference.store)
    } yield result

    private def _read_resource(resource: MaterialResourceBinding, storename: String): ExecUowM[OperationResponse] = for {
      _ <- exec_from(_connection_configured(core, "Material original connection is unavailable"))
      credentials <- exec_from(GoogleDriveCredentials.managedConnectionC(resource.storage.connectionid))
      store <- exec_from(GoogleDriveFileStore.createC(storename, credentials))
      reference = FileStoreRef(store.name, resource.storage.resourcekey)
      metadata <- store.stat(reference)
      _ <- exec_from(if (metadata.kind == FileStoreKind.File &&
          metadata.parents.contains(FileStoreRef(store.name, resource.storage.parentkey)) &&
          metadata.mediaType.value == resource.mediatype && resource.bytelength.forall(value => metadata.byteLength.contains(value)))
        Consequence.unit else _invalid)
      content <- store.read(reference)
      binary <- exec_from(if (content.mediaType.value == resource.mediatype &&
          resource.bytelength.forall(value => content.content.metadata.size.contains(value))) content.content match {
        case bag: BinaryBag => Consequence.success(bag)
        case _ => _invalid
      } else _invalid)
    } yield OperationResponse.Http(HttpResponse.Binary(HttpStatus.Ok, ContentType(MimeType(resource.mediatype), None), binary,
      Record.data("Cache-Control" -> "private, no-store", "X-Content-Type-Options" -> "nosniff",
        "Content-Security-Policy" -> "default-src 'none'; sandbox", "Content-Disposition" -> "attachment; filename=\"original\"")))
  }
  private def _connection_configured(core: ActionCall.Core, message: String): Consequence[Unit] =
    core.component match {
      case Some(runtime: GoogleDriveConnectionRuntime) if runtime.hasGoogleDriveConfiguration => Consequence.unit
      case _ => Consequence.serviceUnavailable(message)
    }

  private def _invalid[A]: Consequence[A] = Consequence.resourceInvalid("Material original does not match its configured resource")
}
