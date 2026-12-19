package org.simplemodeling.textus.knowledgelake.material

import cats.syntax.all.*
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.entity.{EntityPersistent, EntityPersistentCreate, EntitySnapshot}
import org.goldenport.cncf.security.SecuritySubject
import org.goldenport.cncf.unitofwork.ExecUowM
import org.goldenport.observation.Descriptor
import org.simplemodeling.model.datatype.EntityId

/* Native persistence and authorized source observations; no original write program.
 * @since   Nov. 27, 2026
 * @version Nov. 27, 2026
 */
private[knowledgelake] trait MaterialPreparationSupport extends MaterialRegistrationSupport {
  protected def observe_PreparationSource(record: MaterialRegistrationRecord, resourceId: String): ExecUowM[Json]

  protected final def preparation_subject(): Consequence[String] = MaterialParticipantAdmission.forComponentC(
    core.component, execution_context.security).flatMap { _ =>
    val subject = SecuritySubject.from(execution_context.security)
    if (subject.isProviderAuthenticated) Consequence.success(subject.subjectId)
    else Consequence.securityAuthenticationRequired("Material preparation requires provider authentication")
  }
  protected final def preparation_processor: Option[MaterialPreparationProcessor] = core.component.collect {
    case runtime: MaterialPreparationRuntime => runtime._material_preparation_processor
  }.flatten
  private def _conflict[A](reason: String): Consequence[A] = Consequence.operationConflict("materialPreparation",
    Vector(Descriptor.Facet.Reason(reason)))
  private def _identity(value: String): Consequence[EntityId] = EntityId.parse(value).flatMap { identity =>
    if (identity.collection == MaterialPreparationEntity.collectionId) Consequence.success(identity)
    else Consequence.argumentInvalid("Invalid PreparedMaterial identity")
  }
  protected final def load_preparation(value: String): ExecUowM[EntitySnapshot[MaterialPreparationRecord]] = {
    given EntityPersistent[MaterialPreparationRecord] = MaterialPreparationEntity.persistent
    for {
      identity <- exec_from(_identity(value))
      _ <- use_component_application_datastore()
      snapshot <- entity_load_snapshot[MaterialPreparationRecord](identity)
    } yield snapshot
  }
  protected final def preparation_media(record: MaterialRegistrationRecord, selection: MaterialPreparationSelection): Consequence[String] =
    record.document.contribution.originals.find(_.resourceId == selection.resourceId)
      .fold[Consequence[String]](Consequence.resourceNotFound("Material original was not found")) { original =>
        if (!MaterialPreparation.mediaTypes(original.mediaType)) Consequence.argumentInvalid("Unsupported preparation media type")
        else if (original.mediaType != "application/pdf" && selection.locations.toVector.exists(_.page != 1))
          Consequence.argumentInvalid("Image preparation page must be one")
        else Consequence.success(original.mediaType)
      }

  protected final def prepare_material(requestId: String, selection: Json): ExecUowM[Json] = {
    given EntityPersistentCreate[MaterialPreparationDraft] = MaterialPreparationEntity.createPersistent
    given EntityPersistent[MaterialPreparationRecord] = MaterialPreparationEntity.persistent
    for {
      subject <- exec_from(preparation_subject())
      identity <- exec_from(MaterialPreparationEntity.correlationC(subject, requestId))
      admitted <- exec_from(MaterialPreparation.selectionC(selection))
      original <- get_registered_material(admitted.materialRef)
      media <- exec_from(preparation_media(original, admitted))
      observation <- observe_PreparationSource(original, admitted.resourceId)
      processor = preparation_processor.filter(_.mediaTypes.contains(media)).filter(_ =>
        observation.hcursor.downField("observation").get[String]("retrievalState").toOption.contains("available") ||
          observation.hcursor.downField("observation").get[String]("contentState").toOption.contains("matched"))
      run = processor.map(_ => entity_id(MaterialPreparationEntity.runCollectionId, "knowledge-lake.processing-run").value)
      document = MaterialPreparationDocument(subject, requestId, original.id.value, admitted, observation,
        processor.map(_.ownerRef), run, None)
      _ <- use_component_application_datastore()
      claimed <- entity_claim_or_load[MaterialPreparationDraft, MaterialPreparationRecord](MaterialPreparationDraft(identity, document))
      loaded <- load_preparation(claimed.id.value)
      _ <- exec_from(if (loaded.entity.document.owner == subject && loaded.entity.document.selection == admitted &&
        loaded.entity.document.registrationId == original.id.value) Consequence.unit else _conflict("request-selection-conflict"))
      _ <- exec_from(if (loaded.entity.document.sourceObservation == observation) Consequence.unit else _conflict("source-observation-changed"))
    } yield preparation_projection(loaded)
  }

  protected final def get_material_preparation(preparedMaterialId: String): ExecUowM[Json] = for {
    subject <- exec_from(preparation_subject())
    loaded <- load_preparation(preparedMaterialId)
    document = loaded.entity.document
    _ <- exec_from(if (document.owner == subject) Consequence.unit
      else Consequence.securityPermissionDenied("PreparedMaterial belongs to another caller"))
    original <- get_registered_material(document.selection.materialRef)
    _ <- exec_from(if (original.id.value == document.registrationId) Consequence.unit else _conflict("material-registration-changed"))
    _ <- exec_from(preparation_media(original, document.selection))
    observation <- observe_PreparationSource(original, document.selection.resourceId)
    _ <- exec_from(if (observation == document.sourceObservation) Consequence.unit else _conflict("source-observation-changed"))
  } yield preparation_projection(loaded)

  protected final def complete_material_preparation(preparedMaterialId: String, revision: Long, completion: Json): ExecUowM[Json] = {
    given EntityPersistent[MaterialPreparationRecord] = MaterialPreparationEntity.persistent
    for {
      subject <- exec_from(preparation_subject())
      processor <- exec_from(preparation_processor.fold[Consequence[MaterialPreparationProcessor]](
        Consequence.serviceUnavailable("Material preparation completion owner is unavailable"))(Consequence.success))
      _ <- exec_from(if (processor.completionSubject == subject) Consequence.unit
        else Consequence.securityPermissionDenied("Caller is not the admitted preparation completion owner"))
      loaded <- load_preparation(preparedMaterialId)
      document = loaded.entity.document
      _ <- exec_from(if (revision == loaded.revision.value && document.state == MaterialPreparationState.Pending &&
        document.processingOwner.contains(processor.ownerRef)) Consequence.unit else _conflict("preparation-not-pending-or-stale"))
      registrationid <- exec_from(EntityId.parse(document.registrationId))
      original <- get_material_registration(registrationid)
      _ <- exec_from(if (original.entity.document.location.urn == document.selection.materialRef &&
        original.entity.document.status == MaterialRegistrationDocument.Status.Registered) Consequence.unit
        else _conflict("material-registration-changed"))
      media <- exec_from(preparation_media(original.entity, document.selection))
      observation <- observe_PreparationSource(original.entity, document.selection.resourceId)
      _ <- exec_from(if (observation == document.sourceObservation) Consequence.unit else _conflict("source-observation-changed"))
      result <- exec_from(MaterialPreparation.completionC(completion, document, media))
      saved <- entity_update(loaded.entity.copy(document = document.copy(completion = Some(result))), loaded.revision)
    } yield preparation_projection(saved)
  }

  protected final def preparation_projection(snapshot: EntitySnapshot[MaterialPreparationRecord]): Json = {
    val document = snapshot.entity.document
    val result = Json.fromFields(Vector("schema" -> Json.fromString("textus.located-material-preparation/1"),
      "preparedMaterialId" -> Json.fromString(snapshot.entity.id.value), "revision" -> Json.fromLong(snapshot.revision.value),
      "requestId" -> Json.fromString(document.requestId), "state" -> Json.fromString(document.state.value),
      "ready" -> Json.fromBoolean(document.state == MaterialPreparationState.Ready), "selection" -> document.selection.json,
      "sourceObservation" -> document.sourceObservation) ++ document.processingOwner.map("processingOwner" -> Json.fromString(_)) ++
      document.processingRunId.map("processingRunId" -> Json.fromString(_)) ++ document.completion.map("completion" -> _.json) ++
      Option.when(document.processingOwner.isEmpty)("reason" -> Json.fromString(
        if (document.sourceObservation.hcursor.downField("observation").get[String]("retrievalState").toOption.contains("unverified"))
          "source-unverified" else "processing-capability-unavailable")))
    Json.obj("preparation" -> result)
  }
}
