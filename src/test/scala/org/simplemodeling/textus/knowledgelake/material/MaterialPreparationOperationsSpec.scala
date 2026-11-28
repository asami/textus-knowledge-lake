package org.simplemodeling.textus.knowledgelake.material

import io.circe.Json
import org.goldenport.observation.Taxonomy
import org.scalacheck.{Gen, Prop, Test}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/* Public CNCF operations, native SQL persistence and a controlled producer.
 * This specification supplies no live processing-provider qualification.
 * @since   Nov. 27, 2026
 * @version Nov. 27, 2026
 */
@org.scalatest.tags.Slow
final class MaterialPreparationOperationsSpec extends AnyWordSpec with Matchers with GivenWhenThen
    with MaterialRegistrationPostgresqlSpec {
  import MaterialRegistrationPersistenceFixture.*
  import MaterialRegistrationOperationsFixture.{prepare, replace}
  import MaterialPreparationFixture.*

  "Located Material preparation" should {
    "execute the local worker through ordinary public dispatch and reopen owning PNG evidence" in {
      Given("a controlled read-only PDF workspace, separate metadata and prepared workspaces, and a scoped process peer")
      val root = java.nio.file.Files.createTempDirectory("located-worker-controlled-")
      val source = java.nio.file.Files.createDirectory(root.resolve("source"))
      val metadata = java.nio.file.Files.createDirectory(root.resolve("metadata"))
      val derived = java.nio.file.Files.createDirectory(root.resolve("prepared"))
      val original = source.resolve("original.pdf")
      java.nio.file.Files.write(original, pdf.toArray)
      try withDatabase(native_container) { database =>
        createTable(database)
        val pending = withSession(database, localWorkerParameters, prepare = localWorkerPlan(source, metadata, derived)) { session =>
          val created = MaterialReferenceFixture.record(session.query("createMaterialRegistration", Vector("contribution" -> localWorkerContribution)))
          val registrationid = created.getString("registrationId").orElse(created.getString("registration_id")).get
          val registered = MaterialReferenceFixture.record(session.query("materializeMaterial", Vector("registrationId" -> registrationid)))
          val reference = registered.getString("materialRef").orElse(registered.getString("material_ref")).get
          val requested = preparation(session.query("prepareMaterial", fields(reference)))
          val peer = installWorkerPeer(session, workerReceipt(requested))
          When("an ordinary foreign caller attempts execution, followed by the admitted completion subject")
          val arguments = selector(requested) :+ ("revision" -> requested.hcursor.get[Long]("revision").toOption.get)
          session.query("runMaterialPreparation", arguments, session = Some("foreign-session")).isFaillure shouldBe true
          peer.driver.executions shouldBe empty
          val result = preparation(session.query("runMaterialPreparation", arguments))
          Then("the canonical v1 completion contains ordered controlled evidence and one real ProcessExec intent")
          result.hcursor.get[Boolean]("ready").toOption shouldBe Some(true)
          result.hcursor.downField("completion").get[Vector[Json]]("units").toOption.get
            .flatMap(_.hcursor.downField("location").focus) shouldBe selection(reference).hcursor.get[Vector[Json]]("locations").toOption.get
          peer.driver.executions should have size 1
          session.query("runMaterialPreparation", arguments).isFaillure shouldBe true
          peer.driver.executions should have size 1
          java.nio.file.Files.readAllBytes(original).toVector shouldBe pdf
          result
        }
        Given("a fresh native runtime reopening the exact SQL and prepared workspace")
        withSession(database, localWorkerParameters, prepare = localWorkerPlan(source, metadata, derived)) { reopened =>
          When("the owner reads its ready result and the owned evidence reference")
          preparation(reopened.query("getMaterialPreparation", selector(pending))) shouldBe pending
          val reference = pending.hcursor.downField("completion").get[Vector[Json]]("units").toOption.get.head
            .hcursor.get[Vector[String]]("visualReferences").toOption.get.head
          val evidencefields = selector(pending) :+ ("evidenceRef" -> reference)
          val result = reopened.query("readPreparedEvidence", evidencefields).TAKE
          Then("the owning operation serves actual stored PNG while foreign callers and unowned references are denied")
          result match {
            case org.goldenport.protocol.operation.OperationResponse.Http(response: org.goldenport.http.HttpResponse.Binary) =>
              scala.util.Using.resource(response.bag.openInputStream())(_.readAllBytes().toVector) shouldBe
                java.util.Base64.getDecoder.decode(workerPngBase64).toVector
            case other => fail("Expected PNG response, got " + other)
          }
          val bundlepath = MaterialPreparationWorker.path(pending.hcursor.get[String]("processingRunId").toOption.get).TAKE
          val physical = derived.resolve(bundlepath.value)
          val stored = java.nio.file.Files.readString(physical)
          val malformed = io.circe.parser.parse(stored).toOption.get.mapObject { fields =>
            fields.add("units", Json.fromValues(fields("units").get.asArray.get.zipWithIndex.map { case (unit, index) =>
              if (index == 0) unit.mapObject(_.add("pngBase64", Json.fromString("iVBORw0KGgo=")))
              else unit
            }))
          }
          java.nio.file.Files.writeString(physical, malformed.noSpaces)
          reopened.query("readPreparedEvidence", evidencefields).isFaillure shouldBe true
          val mismatch = io.circe.parser.parse(stored).toOption.get.mapObject { fields =>
            fields.add("completion", Json.obj())
          }
          java.nio.file.Files.writeString(physical, mismatch.noSpaces)
          reopened.query("readPreparedEvidence", evidencefields).isFaillure shouldBe true
          java.nio.file.Files.writeString(physical, stored)
          reopened.query("readPreparedEvidence", evidencefields, session = Some("foreign-session")).isFaillure shouldBe true
          reopened.query("readPreparedEvidence", selector(pending) :+ ("evidenceRef" -> "unowned")).isFaillure shouldBe true
          java.nio.file.Files.write(original, Vector[Byte](1, 2, 3).toArray)
          reopened.query("getMaterialPreparation", selector(pending)).isFaillure shouldBe true
          reopened.query("readPreparedEvidence", evidencefields).isFaillure shouldBe true
        }
      } finally {
        import scala.jdk.CollectionConverters.*
        scala.util.Using.resource(java.nio.file.Files.walk(root)) { paths =>
          paths.iterator.asScala.toVector.sortBy(_.getNameCount).reverse.foreach(java.nio.file.Files.deleteIfExists)
        }
      }
    }

    "retain truthful capability availability" which {
      "persist unavailable without a run and reopen the same request without original writes" in {
        Given("a registered controlled PDF, ordinary SQL and no admitted completion processor")
        withDatabase(native_container) { database =>
          createTable(database)
          val provider = peer(database)
          val retained = withSession(database, parameters(withProcessor = false), prepare = prepare()) { session =>
            val reference = register(session, provider)
            val originals = provider.confirmed
            val prior = provider.effects.size
            When("the caller explicitly locates the original and repeats that same intent")
            val result = preparation(session.query("prepareMaterial", fields(reference), driver = Some(provider)))
            val repeated = preparation(session.query("prepareMaterial", fields(reference), driver = Some(provider)))
            Then("native correlation returns one unavailable preparation with no ProcessingRun or invented provenance")
            repeated shouldBe result
            result.hcursor.get[String]("state").toOption shouldBe Some("unavailable")
            result.hcursor.get[Boolean]("ready").toOption shouldBe Some(false)
            result.hcursor.downField("processingRunId").focus shouldBe None
            result.hcursor.downField("completion").focus shouldBe None
            result.hcursor.downField("selection").focus shouldBe Some(selection(reference))
            saved(database) should have size 1
            provider.confirmed shouldBe originals
            provider.effects.drop(prior).map(_.method).distinct shouldBe Vector("GET")
            result
          }
          Given("a new native component and interpreter opening the same committed SQL")
          withSession(database, parameters(withProcessor = false), prepare = prepare()) { reopened =>
            val before = saved(database)
            When("the original caller reopens through the generated public query")
            val result = preparation(reopened.query("getMaterialPreparation", selector(retained), driver = Some(provider)))
            Then("the unavailable lifecycle and ordered location identities survive without a new write or run")
            result shouldBe retained
            saved(database) shouldBe before
          }
        }
      }

      "keep a readable unversioned source unavailable even with a configured processor" in {
        Given("a controlled registered PDF with no observed provider source version")
        withDatabase(native_container) { database =>
          createTable(database)
          val provider = peer(database)
          withSession(database, parameters(), prepare = prepare()) { session =>
            val reference = register(session, provider)
            provider.setObservedVersion(None)
            When("preparation completes an original read without an established unchanged source version")
            val result = preparation(session.query("prepareMaterial", fields(reference), driver = Some(provider)))
            Then("unknown source provenance stays unverified and cannot be promoted to pending processing")
            result.hcursor.get[String]("state").toOption shouldBe Some("unavailable")
            result.hcursor.get[String]("reason").toOption shouldBe Some("source-unverified")
            result.hcursor.downField("sourceObservation").downField("observation").get[String]("retrievalState").toOption shouldBe Some("unverified")
            result.hcursor.downField("sourceObservation").downField("observation").get[String]("revision").toOption shouldBe None
            result.hcursor.downField("processingRunId").focus shouldBe None
          }
        }
      }
    }

    "accept completion only from the admitted producer" which {
      "preserve ordered located evidence through separately authorized completion and a fresh public read" in {
        Given("an authorized source and a host binding to a distinct provider-authenticated producer")
        withDatabase(native_container) { database =>
          createTable(database)
          val provider = peer(database)
          val pending = withSession(database, parameters(), prepare = prepare()) { session =>
            val reference = register(session, provider)
            When("the source owner requests explicit located preparation")
            val result = preparation(session.query("prepareMaterial", fields(reference), driver = Some(provider)))
            Then("the native run is pending and a generic same-caller request cannot assert ready")
            result.hcursor.get[String]("state").toOption shouldBe Some("pending")
            result.hcursor.get[Boolean]("ready").toOption shouldBe Some(false)
            result.hcursor.get[String]("processingRunId").toOption should not be empty
            val denied = session.query("completeMaterialPreparation", completionFields(result), driver = Some(provider))
            failure(denied).observation.taxonomy shouldBe Taxonomy.securityPermissionDenied
            saved(database).head.hcursor.downField("completion").focus shouldBe None
            result
          }
          Given("explicit native ACL grants to the distinct trusted producer and that producer's own controlled connection")
          grantProducer(database, pending)
          val originals = provider.confirmed
          val completed = withSession(database, parameters(), prepare = prepare("wrong-owner")) { producer =>
            val before = saved(database)
            val valid = completion(pending)
            val units = valid.hcursor.get[Vector[Json]]("units").toOption.get
            val invalid = Vector(
              replace(valid, "processingRunId", Json.fromString("unrelated-run")),
              replace(valid, "sourceObservation", Json.obj()),
              replace(valid, "pageCount", Json.fromInt(2)),
              replace(valid, "units", Json.fromValues(units.reverse)),
              replace(valid, "units", Json.fromValues(units.drop(1))),
              replace(valid, "units", Json.fromValues(units.map(unit => replace(replace(unit, "visualReferences", Json.arr()), "derivedReferences", Json.arr()))))
            ) ++ Vector("imported-analysis", "raw-inspection", "preview").map(kind => replace(valid, "kind", Json.fromString(kind)))
            invalid.foreach { body =>
              When("the admitted producer submits evidence with a wrong run, observation, page bound, order, output or origin")
              val result = producer.query("completeMaterialPreparation", completionFields(pending, Some(body)),
                session = Some("foreign-session"), driver = Some(provider))
              Then("malformed completion cannot change readiness or the retained request")
              failure(result).observation.taxonomy shouldBe Taxonomy.argumentInvalid
              saved(database) shouldBe before
            }
            When("the admitted producer returns its exact controlled processing result for the observed revision")
            val result = preparation(producer.query("completeMaterialPreparation", completionFields(pending),
              session = Some("foreign-session"), driver = Some(provider)))
            Then("only validated located evidence becomes ready at the next native revision")
            result shouldBe pending.mapObject(_.add("state", Json.fromString("ready"))
              .add("ready", Json.fromBoolean(true)).add("revision", Json.fromLong(2L)).add("completion", valid))
            result.hcursor.get[String]("state").toOption shouldBe Some("ready")
            result.hcursor.get[Long]("revision").toOption shouldBe Some(2L)
            result.hcursor.get[Boolean]("ready").toOption shouldBe Some(true)
            result.hcursor.downField("completion").focus shouldBe Some(valid)
            result.hcursor.downField("completion").downField("provenance").focus shouldBe None
            result.hcursor.downField("completion").get[Vector[Json]]("units").toOption.get
              .flatMap(_.hcursor.downField("location").focus) shouldBe selection(
                pending.hcursor.downField("selection").get[String]("materialRef").toOption.get)
                .hcursor.get[Vector[Json]]("locations").toOption.get
            result.noSpaces should include("8650 / 9650; R-7 / R-1")
            result.noSpaces should include("unreviewed discrepant readings")
            provider.confirmed shouldBe originals
            And("the old pending revision cannot complete the same request again")
            val replay = producer.query("completeMaterialPreparation", completionFields(pending),
              session = Some("foreign-session"), driver = Some(provider))
            failure(replay).observation.taxonomy shouldBe Taxonomy(Taxonomy.Category.Operation, Taxonomy.Symptom.Conflict)
            result
          }
          Given("the requesting owner opens a fresh interpreter and ordinary owning source connection")
          withSession(database, parameters(), prepare = prepare()) { reopened =>
            val before = saved(database)
            When("public get and same-intent prepare inspect the already completed preparation")
            val read = preparation(reopened.query("getMaterialPreparation", selector(completed), driver = Some(provider)))
            val reference = completed.hcursor.downField("selection").get[String]("materialRef").toOption.get
            val repeated = preparation(reopened.query("prepareMaterial", fields(reference), driver = Some(provider)))
            Then("both operations return the same durable identity, run, evidence and readiness")
            read shouldBe completed
            repeated shouldBe completed
            saved(database) shouldBe before
            provider.confirmed shouldBe originals
          }
        }
      }

      "retain producer-declared unavailable and failed outcomes without inventing a ready result" in {
        Given("controlled pending requests with an explicitly admitted producer")
        withDatabase(native_container) { database =>
          createTable(database)
          val provider = peer(database)
          val requests = withSession(database, parameters(), prepare = prepare()) { session =>
            val reference = register(session, provider)
            Vector("unavailable", "failed").map { state =>
              state -> preparation(session.query("prepareMaterial", fields(reference, state), driver = Some(provider)))
            }
          }
          requests.foreach { case (state, pending) => grantProducer(database, pending) }
          withSession(database, parameters(), prepare = prepare("wrong-owner")) { producer =>
            requests.foreach { case (state, pending) =>
              val body = replace(replace(replace(completion(pending), "state", Json.fromString(state)),
                "units", Json.arr()), "reason", Json.fromString("controlled processor outcome"))
              When("the trusted producer reports an actual nonready outcome")
              val result = preparation(producer.query("completeMaterialPreparation", completionFields(pending, Some(body)),
                session = Some("foreign-session"), driver = Some(provider)))
              Then("the terminal outcome remains distinct from processing readiness")
              result.hcursor.get[String]("state").toOption shouldBe Some(state)
              result.hcursor.get[Boolean]("ready").toOption shouldBe Some(false)
              result.hcursor.downField("completion").focus shouldBe Some(body)
            }
          }
        }
      }
    }

    "retain native completion acknowledgement outcomes" which {
      Vector(false, true).foreach { aftercommit =>
        s"reopen actual durable state after completion acknowledgement failure with afterCommit $aftercommit" in {
          Given("a pending request and native grants for the separately authenticated controlled producer")
          withDatabase(native_container) { database =>
            createTable(database)
            val provider = peer(database)
            val pending = withSession(database, parameters(), prepare = prepare()) { session =>
              val reference = register(session, provider)
              preparation(session.query("prepareMaterial", fields(reference), driver = Some(provider)))
            }
            grantProducer(database, pending)
            val originals = provider.confirmed
            withSession(database, parameters(), prepare = prepare("wrong-owner")) { producer =>
              producer.store.failAfter(1, afterCommit = aftercommit)
              When("the native completion update loses its acknowledgement before or after the actual SQL commit")
              val result = producer.query("completeMaterialPreparation", completionFields(pending),
                session = Some("foreign-session"), driver = Some(provider))
              Then("the exact native failure propagates without interpreting the acknowledgement as readiness")
              failure(result) should be theSameInstanceAs failure(
                if (aftercommit) producer.store.unknown else producer.store.rejected)
              saved(database).head.hcursor.downField("completion").focus shouldBe
                (if (aftercommit) Some(completion(pending)) else None)
              provider.confirmed shouldBe originals
            }
            Given("a fresh owner interpreter on the same database and original")
            withSession(database, parameters(), prepare = prepare()) { reopened =>
              val before = saved(database)
              val effects = provider.effects.size
              When("public get inspects the retained preparation without replaying completion")
              val result = preparation(reopened.query("getMaterialPreparation", selector(pending), driver = Some(provider)))
              Then("the actual committed state and revision are returned without a second write or new run")
              result.hcursor.get[String]("state").toOption shouldBe Some(if (aftercommit) "ready" else "pending")
              result.hcursor.get[Long]("revision").toOption shouldBe Some(if (aftercommit) 2L else 1L)
              result.hcursor.downField("processingRunId").focus shouldBe pending.hcursor.downField("processingRunId").focus
              saved(database) shouldBe before
              provider.effects.drop(effects).map(_.method).distinct shouldBe Vector("GET")
              provider.confirmed shouldBe originals
            }
          }
        }
      }
    }

    "preserve source and request boundaries" which {
      "refuse changed intent, foreign readers, changed sources and unavailable originals without source mutation" in {
        Given("a durable pending request on an exact controlled original")
        withDatabase(native_container) { database =>
          createTable(database)
          val provider = peer(database)
          val pending = withSession(database, parameters(), prepare = prepare()) { session =>
            val reference = register(session, provider)
            val result = preparation(session.query("prepareMaterial", fields(reference), driver = Some(provider)))
            val before = saved(database)
            val originals = provider.confirmed
            When("the same requestId is reused with a changed ordered selection")
            val changed = replace(selection(reference), "locations", Json.arr(location("other", 2)))
            val conflict = session.query("prepareMaterial", Vector("requestId" -> "located-01", "selection" -> changed), driver = Some(provider))
            Then("the retained intent is not overwritten")
            failure(conflict).observation.taxonomy shouldBe Taxonomy(Taxonomy.Category.Operation, Taxonomy.Symptom.Conflict)
            saved(database) shouldBe before
            When("another caller tries the original or preparation before any shared ACL is granted")
            val effects = provider.effects.size
            val denied = session.query("prepareMaterial", fields(reference, "foreign"), session = Some("foreign-session"), driver = Some(provider))
            val hidden = session.query("getMaterialPreparation", selector(result), session = Some("foreign-session"), driver = Some(provider))
            Then("native authorization withholds the original and preparation before physical reads")
            denied.isSuccess shouldBe false
            hidden.isSuccess shouldBe false
            provider.effects.size shouldBe effects
            When("the observed source version changes")
            provider.setObservedVersion(Some("2"))
            val stale = session.query("getMaterialPreparation", selector(result), driver = Some(provider))
            Then("the caller receives a structured conflict instead of stale readiness")
            failure(stale).observation.taxonomy shouldBe Taxonomy(Taxonomy.Category.Operation, Taxonomy.Symptom.Conflict)
            saved(database) shouldBe before
            provider.confirmed shouldBe originals
            provider.setObservedVersion(Some("1"))
            result
          }
          Given("the same saved request with its original connection unavailable")
          withSession(database, parameters(), prepare = prepare("absent")) { session =>
            val before = saved(database)
            val originals = provider.confirmed
            When("public get rechecks actual original availability")
            val unavailable = session.query("getMaterialPreparation", selector(pending), driver = Some(provider))
            Then("source failure propagates without changing durable readiness or writing an original")
            unavailable.isSuccess shouldBe false
            saved(database) shouldBe before
            provider.confirmed shouldBe originals
          }
          grantProducer(database, pending)
          withSession(database, parameters(), prepare = prepare("wrong-owner")) { producer =>
            val before = saved(database)
            provider.setObservedVersion(Some("2"))
            When("completion arrives after an observed source change")
            val stale = producer.query("completeMaterialPreparation", completionFields(pending),
              session = Some("foreign-session"), driver = Some(provider))
            Then("even trusted producer evidence cannot promote changed originals")
            failure(stale).observation.taxonomy shouldBe Taxonomy(Taxonomy.Category.Operation, Taxonomy.Symptom.Conflict)
            saved(database) shouldBe before
          }
        }
      }

      "reject unsupported original formats and raster page indices before preparation reads" in {
        Given("registered originals whose format or requested raster page is outside the located preparation contract")
        Vector("text/plain", "image/png").foreach { media =>
          withDatabase(native_container) { database =>
            createTable(database)
            val provider = if (media == "image/png") new MaterialRegistrationOperationsFixture.HttpPeer(database,
              observedVersion = Some("1")) else new MaterialRegistrationOperationsFixture.HttpPeer(database,
              originalBodies = bodies, sourceMediaType = media, observedVersion = Some("1"))
            val document = if (media == "image/png") MaterialRegistrationOperationsFixture.contribution else contributionFor(media)
            withSession(database, parameters(), prepare = prepare()) { session =>
              val reference = register(session, provider, document)
              val effects = provider.effects.size
              When("the caller requests the unsupported format or page three of a raster original")
              val result = session.query("prepareMaterial", fields(reference), driver = Some(provider))
              Then("the bounded public contract refuses it before reading or creating preparation")
              failure(result).observation.taxonomy shouldBe Taxonomy.argumentInvalid
              provider.effects.size shouldBe effects
              saved(database) shouldBe empty
            }
          }
        }
      }

      "reject malformed and missing original selections before processing" in {
        Given("one registered PDF and no existing preparation")
        withDatabase(native_container) { database =>
          createTable(database)
          val provider = peer(database)
          withSession(database, parameters(), prepare = prepare()) { session =>
            val reference = register(session, provider)
            val invalid = Vector(
              replace(selection(reference), "materialRef", Json.fromString("urn:missing")),
              replace(selection(reference), "resourceId", Json.fromString("review")),
              replace(selection(reference), "locations", Json.arr()),
              replace(selection(reference), "locations", Json.arr(location("zero", 0))),
              replace(selection(reference), "locations", Json.arr(location("same", 1), location("same", 2))),
              replace(selection(reference), "locations", Json.arr(replace(location("bad", 1), "kind", Json.fromString("unknown"))))
            )
            val effects = provider.effects.size
            invalid.foreach { selected =>
              When("a public request cannot resolve an exact authorized original and valid ordered locations")
              val result = session.query("prepareMaterial", Vector("requestId" -> "invalid", "selection" -> selected), driver = Some(provider))
              Then("no preparation or physical processing effect is created")
              result.isSuccess shouldBe false
              saved(database) shouldBe empty
              provider.effects.size shouldBe effects
            }
          }
        }
      }
    }

    "interpret location geometry" which {
      "accept arbitrary positive one-based pages while rejecting out-of-bounds normalized regions" in {
        Given("generated positive page indices and valid normalized top-left regions")
        val pages = Gen.choose(1, Int.MaxValue)
        When("the public selection vocabulary admits generated page values and mutated regions")
        val checked = Test.check(Test.Parameters.default.withMinSuccessfulTests(100), Prop.forAll(pages) { page =>
          val valid = replace(selection("urn:controlled"), "locations", Json.arr(location("unit", page)))
          val unit = location("unit", page)
          val region = unit.hcursor.downField("region").focus.get
          val invalidregions = Vector(replace(region, "x", Json.fromInt(-1)), replace(region, "width", Json.fromInt(0)),
            replace(region, "height", Json.fromDoubleOrNull(0.9)), replace(region, "origin", Json.fromString("bottom-left")),
            replace(region, "rotation", Json.fromInt(45)))
          MaterialPreparation.selectionC(valid).toOption.exists(_.locations.head.page == page) && invalidregions.forall { invalid =>
            MaterialPreparation.selectionC(replace(valid, "locations", Json.arr(replace(unit, "region", invalid)))).isSuccess == false
          }
        })
        Then("selection admission preserves page meaning and enforces geometry without claiming observed page count")
        checked.passed shouldBe true
        checked.succeeded should be >= 100
      }
    }
  }
}
