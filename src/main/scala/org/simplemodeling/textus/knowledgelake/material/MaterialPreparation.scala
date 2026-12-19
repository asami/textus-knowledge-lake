package org.simplemodeling.textus.knowledgelake.material

import cats.data.NonEmptyVector
import io.circe.Json
import org.goldenport.Consequence

/* Located preparation wire admission and durable meaning.
 * @since   Nov. 27, 2026
 * @version Nov. 27, 2026
 */
private[knowledgelake] enum MaterialPreparationState(val value: String) {
  case Pending extends MaterialPreparationState("pending")
  case Unavailable extends MaterialPreparationState("unavailable")
  case Ready extends MaterialPreparationState("ready")
  case Failed extends MaterialPreparationState("failed")
}

private[knowledgelake] final case class MaterialPreparationLocation(
  unitId: String, kind: String, page: Int, pageLabel: Option[String], region: Option[Json]
) {
  def json: Json = Json.fromFields(Vector("unitId" -> Json.fromString(unitId), "kind" -> Json.fromString(kind),
    "page" -> Json.fromInt(page)) ++ pageLabel.map("pageLabel" -> Json.fromString(_)) ++ region.map("region" -> _))
}

private[knowledgelake] final case class MaterialPreparationSelection(
  materialRef: String, resourceId: String, locations: NonEmptyVector[MaterialPreparationLocation]
) {
  def json: Json = Json.obj("schema" -> Json.fromString("textus.located-material-selection/1"),
    "materialRef" -> Json.fromString(materialRef), "resourceId" -> Json.fromString(resourceId),
    "locations" -> Json.fromValues(locations.toVector.map(_.json)))
}

private[knowledgelake] final case class MaterialPreparationCompletion(
  state: MaterialPreparationState, kind: String, processingRunId: String, sourceObservation: Json,
  pageCount: Option[Int], units: Vector[Json], provenance: Option[Json], reason: Option[String]
) {
  def json: Json = Json.fromFields(Vector("state" -> Json.fromString(state.value), "kind" -> Json.fromString(kind),
    "processingRunId" -> Json.fromString(processingRunId), "sourceObservation" -> sourceObservation,
    "units" -> Json.fromValues(units)) ++ pageCount.map("pageCount" -> Json.fromInt(_)) ++
    provenance.map("provenance" -> _) ++ reason.map("reason" -> Json.fromString(_)))
}

private[knowledgelake] final case class MaterialPreparationDocument(
  owner: String, requestId: String, registrationId: String, selection: MaterialPreparationSelection,
  sourceObservation: Json, processingOwner: Option[String], processingRunId: Option[String],
  completion: Option[MaterialPreparationCompletion]
) {
  def state: MaterialPreparationState = completion.map(_.state).getOrElse(
    if (processingOwner.isDefined) MaterialPreparationState.Pending else MaterialPreparationState.Unavailable)
  def json: Json = Json.fromFields(Vector("schema" -> Json.fromString("textus.material-preparation/1"),
    "owner" -> Json.fromString(owner), "requestId" -> Json.fromString(requestId),
    "registrationId" -> Json.fromString(registrationId), "selection" -> selection.json,
    "sourceObservation" -> sourceObservation) ++ processingOwner.map("processingOwner" -> Json.fromString(_)) ++
    processingRunId.map("processingRunId" -> Json.fromString(_)) ++ completion.map("completion" -> _.json))
}

private[knowledgelake] object MaterialPreparation {
  private val _kinds = Set("page", "image", "figure", "apparatus", "table", "graph", "text")
  val mediaTypes: Set[String] = Set("application/pdf", "image/png", "image/jpeg", "image/webp", "image/tiff")
  def text(value: String): Boolean = value.nonEmpty && value.length <= 4096 && !value.exists(Character.isISOControl)
  private def _string(json: Json, key: String): Option[String] = json.hcursor.get[String](key).toOption.filter(text)
  private def _strings(json: Json, key: String): Option[Vector[String]] = json.hcursor.get[Vector[String]](key).toOption
    .filter(values => values.size <= 128 && values.forall(text))
  private def _optional_string(json: Json, key: String): Option[Option[String]] =
    if (json.hcursor.downField(key).succeeded) _string(json, key).map(Some(_)) else Some(None)
  private def _sequence[A](values: Vector[Option[A]]): Option[Vector[A]] = MaterialContribution._sequence(values)
  private def _keys(json: Json, required: Set[String], optional: Set[String] = Set.empty): Boolean =
    json.asObject.exists(fields => required.subsetOf(fields.keys.toSet) && fields.keys.forall(required ++ optional))
  private def _region(json: Json): Boolean = {
    val coordinates = Vector("x", "y", "width", "height").map(key => json.hcursor.get[Double](key).toOption)
    _keys(json, Set("x", "y", "width", "height", "origin", "rotation")) && coordinates.forall(_.exists(_.isFinite)) &&
      (for { x <- coordinates(0); y <- coordinates(1); width <- coordinates(2); height <- coordinates(3) }
        yield x >= 0 && y >= 0 && width > 0 && height > 0 && x + width <= 1 && y + height <= 1).contains(true) &&
      json.hcursor.get[String]("origin").toOption.contains("top-left") &&
      json.hcursor.get[Int]("rotation").toOption.exists(Set(0, 90, 180, 270))
  }
  private def _location(json: Json): Option[MaterialPreparationLocation] = for {
    _ <- Option.when(_keys(json, Set("unitId", "kind", "page"), Set("pageLabel", "region")))(())
    identity <- _string(json, "unitId")
    kind <- _string(json, "kind").filter(_kinds)
    page <- json.hcursor.get[Int]("page").toOption.filter(_ >= 1)
    label <- _optional_string(json, "pageLabel")
    region <- json.hcursor.downField("region").focus match {
      case None => Some(None)
      case Some(value) if _region(value) => Some(Some(value))
      case _ => None
    }
  } yield MaterialPreparationLocation(identity, kind, page, label, region)

  def selectionC(json: Json): Consequence[MaterialPreparationSelection] = {
    val parsed = for {
      _ <- Option.when(_keys(json, Set("schema", "materialRef", "resourceId", "locations")) &&
        json.hcursor.get[String]("schema").toOption.contains("textus.located-material-selection/1"))(())
      reference <- _string(json, "materialRef").filter(_.length <= 2048)
      resource <- _string(json, "resourceId").filter(_.length <= 256)
      values <- json.hcursor.get[Vector[Json]]("locations").toOption.filter(_.size <= 128)
      locations <- _sequence(values.map(_location))
      _ <- Option.when(locations.map(_.unitId).distinct.size == locations.size)(())
      nonempty <- NonEmptyVector.fromVector(locations)
    } yield MaterialPreparationSelection(reference, resource, nonempty)
    parsed.fold[Consequence[MaterialPreparationSelection]](
      Consequence.argumentInvalid("Invalid located Material selection"))(Consequence.success)
  }

  private def _unit(json: Json): Boolean = _keys(json, Set("location", "visualReferences", "derivedReferences", "ocrReadings"),
    Set("caption", "context", "uncertainty")) && json.hcursor.downField("location").focus.flatMap(_location).isDefined &&
    _strings(json, "visualReferences").isDefined && _strings(json, "derivedReferences").isDefined &&
    Vector("caption", "context", "uncertainty").forall(key => _optional_string(json, key).isDefined) &&
    json.hcursor.get[Vector[Json]]("ocrReadings").toOption.exists(values => values.size <= 1024 && values.forall(value =>
      _keys(value, Set("text"), Set("uncertainty")) && _string(value, "text").isDefined &&
        _optional_string(value, "uncertainty").isDefined))

  def completionC(json: Json, document: MaterialPreparationDocument, mediaType: String): Consequence[MaterialPreparationCompletion] = {
    val parsed = for {
      _ <- Option.when(_keys(json, Set("state", "kind", "processingRunId", "sourceObservation", "units"),
        Set("pageCount", "provenance", "reason")))(())
      state <- _string(json, "state").flatMap(value => MaterialPreparationState.values.find(item =>
        item.value == value && item != MaterialPreparationState.Pending))
      kind <- _string(json, "kind").filter(Set("processed", "imported-analysis", "raw-inspection", "preview"))
      run <- _string(json, "processingRunId").filter(value => document.processingRunId.contains(value))
      observation <- json.hcursor.downField("sourceObservation").focus.filter(_ == document.sourceObservation)
      pagecount <- if (json.hcursor.downField("pageCount").succeeded)
        json.hcursor.get[Int]("pageCount").toOption.filter(_ > 0).map(Some(_)) else Some(None)
      units <- json.hcursor.get[Vector[Json]]("units").toOption.filter(values => values.size <= 128 && values.forall(_unit))
      provenance <- json.hcursor.downField("provenance").focus match {
        case None => Some(None)
        case Some(value) if value.asObject.exists(_.nonEmpty) && _keys(value, Set.empty, Set("engine", "profile", "runRef")) &&
          Vector("engine", "profile", "runRef").forall(key => _optional_string(value, key).isDefined) => Some(Some(value))
        case _ => None
      }
      reason <- _optional_string(json, "reason")
      _ <- Option.when(if (state == MaterialPreparationState.Ready) kind == "processed" &&
        pagecount.exists(count => document.selection.locations.toVector.forall(_.page <= count) &&
          (mediaType == "application/pdf" || count == 1)) &&
        units.flatMap(_.hcursor.downField("location").focus) == document.selection.locations.toVector.map(_.json) &&
        units.forall(value => _strings(value, "visualReferences").exists(_.nonEmpty) ||
          _strings(value, "derivedReferences").exists(_.nonEmpty))
        else units.isEmpty && reason.isDefined)(())
    } yield MaterialPreparationCompletion(state, kind, run, observation, pagecount, units, provenance, reason)
    parsed.fold[Consequence[MaterialPreparationCompletion]](
      Consequence.argumentInvalid("Invalid located Material preparation completion"))(Consequence.success)
  }

  def documentC(json: Json): Consequence[MaterialPreparationDocument] = {
    val parsed = for {
      _ <- Option.when(_keys(json, Set("schema", "owner", "requestId", "registrationId", "selection", "sourceObservation"),
        Set("processingOwner", "processingRunId", "completion")) &&
        json.hcursor.get[String]("schema").toOption.contains("textus.material-preparation/1"))(())
      owner <- _string(json, "owner")
      request <- _string(json, "requestId")
      registration <- _string(json, "registrationId")
      selection <- json.hcursor.downField("selection").focus.flatMap(selectionC(_).toOption)
      observation <- json.hcursor.downField("sourceObservation").focus.filter(_.isObject)
      processingowner <- _optional_string(json, "processingOwner")
      run <- _optional_string(json, "processingRunId")
      _ <- Option.when(processingowner.isDefined == run.isDefined)(())
      initial = MaterialPreparationDocument(owner, request, registration, selection, observation, processingowner, run, None)
      completion <- json.hcursor.downField("completion").focus match {
        case None => Some(None)
        case Some(value) => observation.hcursor.get[String]("mediaType").toOption
          .flatMap(media => completionC(value, initial, media).toOption).map(Some(_))
      }
    } yield initial.copy(completion = completion)
    parsed.fold[Consequence[MaterialPreparationDocument]](
      Consequence.resourceInvalid("Invalid stored Material preparation"))(Consequence.success)
  }
}
