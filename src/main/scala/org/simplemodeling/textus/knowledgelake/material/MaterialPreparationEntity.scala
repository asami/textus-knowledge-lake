package org.simplemodeling.textus.knowledgelake.material

import java.nio.charset.StandardCharsets
import java.time.Instant
import io.circe.{Json, Printer, parser}
import org.goldenport.Consequence
import org.goldenport.cncf.entity.{EntityPersistent, EntityPersistentCreate, EntityRevisionBinding, EntityRevisionRepresentation}
import org.goldenport.record.Record
import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId, EntityRevision}

/* Native Entity persistence, correlation and optimistic revision ownership.
 * @since   Nov. 27, 2026
 * @version Nov. 27, 2026
 */
private[knowledgelake] final case class MaterialPreparationRecord(
  id: EntityId, revision: EntityRevision, document: MaterialPreparationDocument, attributes: Record
) {
  override def toString: String = "MaterialPreparationRecord(<private>)"
}
private[knowledgelake] final case class MaterialPreparationDraft(id: EntityId, document: MaterialPreparationDocument)

private[knowledgelake] object MaterialPreparationEntity {
  val collectionId: EntityCollectionId = EntityCollectionId("textus", "knowledge_lake", "PreparedMaterial")
  val runCollectionId: EntityCollectionId = EntityCollectionId("textus", "knowledge_lake", "ProcessingRun")
  val ownerName: String = "PreparedMaterial"
  val revisionBinding: EntityRevisionBinding = EntityRevisionBinding(EntityRevisionRepresentation.Embedded)
  private val _domain = Set("id", "revision", "document")
  private val _printer = Printer.noSpaces.copy(escapeNonAscii = true)

  /** Existing native bridge for explicit caller/request correlation; no content-derived identity. */
  def correlationC(subject: String, requestId: String): Consequence[EntityId] = {
    if (MaterialPreparation.text(subject) && subject.length <= 256 && requestId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) {
      val bytes = (subject.length.toString + ":" + subject + ":" + requestId).getBytes(StandardCharsets.UTF_8)
      val entropy = bytes.map(value => Integer.toHexString((value & 0xff) | 0x100).substring(1)).mkString
      EntityId.bridgeFromParts(collectionId.major, collectionId.minor, collectionId, Instant.EPOCH, entropy)
    } else Consequence.argumentInvalid("Invalid Material preparation request correlation")
  }

  val persistent: EntityPersistent[MaterialPreparationRecord] = new EntityPersistent[MaterialPreparationRecord] {
    def id(entity: MaterialPreparationRecord): EntityId = entity.id
    def toRecord(entity: MaterialPreparationRecord): Record =
      Record(entity.attributes.fields.filterNot(field => _domain(field.key))) ++ Record.dataAuto(
        "id" -> entity.id, "revision" -> entity.revision.value, "document" -> entity.document.json)
    def fromRecord(record: Record): Consequence[MaterialPreparationRecord] = {
      val parsed = for {
        _ <- Option.when(_domain.forall(key => record.fields.count(_.key == key) == 1))(())
        identity <- record.getAny("id").flatMap {
          case value: EntityId => EntityId.parse(value.value).toOption
          case value: String => EntityId.parse(value).toOption
          case _ => None
        }.filter(_.collection == collectionId)
        revision <- revisionBinding.revision(record).toOption
        json <- record.getAny("document").collect { case value: Json => value }
        document <- MaterialPreparation.documentC(json).toOption
        expected <- correlationC(document.owner, document.requestId).toOption
        _ <- Option.when(identity == expected)(())
        _ <- EntityId.parse(document.registrationId).toOption.filter(_.collection == MaterialRegistrationEntity.collectionId)
        _ <- Option.when(document.processingRunId.forall(value => EntityId.parse(value).toOption.exists(_.collection == runCollectionId)))(())
      } yield MaterialPreparationRecord(identity, revision, document, Record(record.fields.filterNot(field => _domain(field.key))))
      parsed.fold[Consequence[MaterialPreparationRecord]](
        Consequence.resourceInvalid("Invalid stored Material preparation Entity"))(Consequence.success)
    }
    override def toStoreRecord(entity: MaterialPreparationRecord): Record = toRecord(entity)
      .upsertSingle("id", entity.id.value).upsertSingle("document", _printer.print(entity.document.json))
    override def fromStoreRecord(record: Record): Consequence[MaterialPreparationRecord] = record.getAny("document") match {
      case Some(text: String) if record.fields.count(_.key == "document") == 1 =>
        parser.parse(text).fold(_ => Consequence.resourceInvalid("Invalid stored Material preparation Entity"),
          json => fromRecord(record.upsertSingle("document", json)))
      case _ => Consequence.resourceInvalid("Invalid stored Material preparation Entity")
    }
  }
  val createPersistent: EntityPersistentCreate[MaterialPreparationDraft] = new EntityPersistentCreate[MaterialPreparationDraft] {
    def id(entity: MaterialPreparationDraft): Option[EntityId] = Some(entity.id)
    def collection(entity: MaterialPreparationDraft): EntityCollectionId = collectionId
    def toRecord(entity: MaterialPreparationDraft): Record = Record.dataAuto("document" -> entity.document.json)
    override def toStoreRecord(entity: MaterialPreparationDraft): Record =
      toRecord(entity).upsertSingle("document", _printer.print(entity.document.json))
  }
}
