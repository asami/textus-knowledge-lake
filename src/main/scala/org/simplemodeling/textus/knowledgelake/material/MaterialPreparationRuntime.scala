package org.simplemodeling.textus.knowledgelake.material

import io.circe.jawn.JawnParser
import org.goldenport.Consequence
import org.goldenport.cncf.component.{Component, ComponentInit}
import org.goldenport.cncf.config.ComponentParameterKey
import org.goldenport.cncf.entity.*
import org.goldenport.cncf.entity.runtime.*

/* Host-admitted completion authority, independent of a client's preparation request.
 * @since   Nov. 27, 2026
 * @version Nov. 27, 2026
 */
private[knowledgelake] final case class MaterialPreparationProcessor(ownerRef: String, completionSubject: String, mediaTypes: Vector[String])
private[knowledgelake] object MaterialPreparationProcessor {
  val configurationKey: ComponentParameterKey[String] = ComponentParameterKey.optionalString("material.preparation.configuration")
  private val _parser = new JawnParser(Some(16384), false)
  def parseC(text: String): Consequence[MaterialPreparationProcessor] = {
    val parsed = for {
      json <- _parser.parse(text).toOption
      fields <- json.asObject.filter(_.keys.toSet == Set("schema", "ownerRef", "completionSubject", "mediaTypes"))
      _ <- fields("schema").filter(_.asString.contains("textus.material-preparation-processor/1"))
      owner <- json.hcursor.get[String]("ownerRef").toOption.filter(MaterialPreparation.text)
      subject <- json.hcursor.get[String]("completionSubject").toOption.filter(MaterialPreparation.text)
      media <- json.hcursor.get[Vector[String]]("mediaTypes").toOption.filter(values =>
        values.nonEmpty && values.distinct.size == values.size && values.forall(MaterialPreparation.mediaTypes))
    } yield MaterialPreparationProcessor(owner, subject, media)
    parsed.fold[Consequence[MaterialPreparationProcessor]](
      Consequence.configurationInvalid("Invalid Material preparation processor configuration"))(Consequence.success)
  }
}

private[knowledgelake] trait MaterialPreparationRuntime extends Component {
  self: MaterialReferenceRuntime =>
  private var _preparation_worker: Option[MaterialPreparationWorkerConfiguration] = None
  private[knowledgelake] final def _material_preparation_worker = _preparation_worker
  private var _preparation_processor: Option[MaterialPreparationProcessor] = None
  private[knowledgelake] final def _material_preparation_processor: Option[MaterialPreparationProcessor] = _preparation_processor

  override protected def initialize_component_c(params: ComponentInit): Consequence[Unit] = for {
    _ <- super.initialize_component_c(params)
    resolved <- initializationParameters.resolve(MaterialPreparationProcessor.configurationKey)
    processor <- resolved.value match {
      case None => Consequence.success(Option.empty[MaterialPreparationProcessor])
      case Some(text) if _material_reference_mode == MaterialReferenceRuntime.Mode.Registered =>
        MaterialPreparationProcessor.parseC(text).map(Some(_))
      case Some(_) => Consequence.configurationInvalid("Material preparation requires registered mode")
    }
    workerconfig <- initializationParameters.resolve(MaterialPreparationWorker.configurationKey)
    worker <- workerconfig.value match {
      case None => Consequence.success(Option.empty[MaterialPreparationWorkerConfiguration])
      case Some(text) if processor.nonEmpty => MaterialPreparationWorker.configurationC(text).map(Some(_))
      case Some(_) => Consequence.configurationInvalid("Preparation worker requires an admitted completion processor")
    }
    _ <- Consequence {
      val persistent = MaterialPreparationEntity.persistent
      val realm = new EntityRealm[MaterialPreparationRecord](MaterialPreparationEntity.ownerName,
        EntityLoader[MaterialPreparationRecord](_ => None), new MaterialRealmStateRef[MaterialPreparationRecord])(using persistent)
      val collection = new EntityCollection(EntityDescriptor(MaterialPreparationEntity.collectionId,
        EntityRuntimePlan[MaterialPreparationRecord](MaterialPreparationEntity.ownerName, EntityMemoryPolicy.StoreOnly, None,
          partitionStrategy = PartitionStrategy.byOrganizationMonthUTC, maxPartitions = 4, maxEntitiesPerPartition = 16,
          concurrencyPolicy = EntityConcurrencyPolicy.Optimistic), persistent, Some(MaterialPreparationEntity.revisionBinding)),
        EntityStorage(realm, None))
      entitySpace.registerEntity(MaterialPreparationEntity.ownerName, collection)
      ()
    }
  } yield { _preparation_processor = processor; _preparation_worker = worker }
}
