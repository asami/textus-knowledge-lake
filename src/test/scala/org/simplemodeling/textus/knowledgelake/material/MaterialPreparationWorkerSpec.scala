package org.simplemodeling.textus.knowledgelake.material

import java.nio.charset.StandardCharsets
import io.circe.Json
import org.goldenport.cncf.processexecution.*
import org.goldenport.cncf.context.{ExecutionContext, ScopeContext, ScopeKind}
import org.goldenport.cncf.action.Behavior
import org.goldenport.cncf.unitofwork.{ExecUowM, UnitOfWork, UnitOfWorkInterpreter}
import org.scalacheck.{Gen, Prop, Test}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** Controlled CNCF process peers are portable contract evidence, never actual Apple/provider qualification. */
final class MaterialPreparationWorkerSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import MaterialPreparationFixture.*
  private val _configuration = MaterialPreparationWorker.configurationC(workerConfiguration).TAKE
  private def _document(pages: Vector[Int]): MaterialPreparationDocument = {
    val selected = selection("urn:material:controlled").mapObject(_.add("locations",
      Json.fromValues(pages.zipWithIndex.map { case (page, index) => location("unit-" + index, page) })))
    MaterialPreparationDocument("owner", "request", "registration", MaterialPreparation.selectionC(selected).TAKE,
      Json.obj("mediaType" -> Json.fromString("application/pdf")), Some(processorOwner), Some("controlled-run"), None)
  }
  private def _result(document: MaterialPreparationDocument, pagecount: Int): ProcessExecutionResult = {
    val output = workerOutput(document.selection.locations.toVector.map(_.json), pagecount).noSpaces.getBytes(StandardCharsets.UTF_8).toVector
    ProcessExecutionResult(ProcessExecutionTermination.Exited(0), ProcessExecutionCapture(output, output.size.toLong, false),
      ProcessExecutionCapture(Vector.empty, 0, false), Vector.empty, 1, "controlled-worker")
  }

  "Located preparation worker" should {
    "route an in-memory original once through the scoped CNCF capability" in {
      Given("a host-admitted controlled process peer and an ordered retained request")
      val document = _document(Vector(3, 1, 2))
      val result = _result(document, 3)
      val capability = _configuration.capability
      val profile = ProcessExecutionTestProfile(Map(capability -> result))
      val limits = ProcessExecutionLimits(Some(1000), Some(120000), Some(1000), Some(MaterialPreparationWorker.maximumInputBytes),
        Some(MaterialPreparationWorker.maximumOutputBytes), Some(65536), Some(10), Some(1024), Some(1), Some(1), Some(1))
      val definition = ProcessProgramDefinition.fromRuntimeC(capability, "controlled-worker", "controlled-unopened-location",
        Vector.empty, ProcessArgumentPolicy(Vector.empty, Set.empty), limits, Set.empty).TAKE
      val policy = ProcessExecutionPolicy.createC(Vector(definition)).TAKE
      val admission = ProcessExecutionAdmission.createC(policy, Vector(ProcessExecutionGrant(capability))).TAKE
      org.goldenport.cncf.context.GlobalContext.set(org.goldenport.cncf.context.GlobalContext(
        org.goldenport.cncf.workarea.WorkAreaSpace.create(org.goldenport.cncf.config.RuntimeConfig.default)))
      val base = ExecutionContext.create()
      val scope = ScopeContext(ScopeKind.Runtime, "controlled-located-worker", None, base.observability,
        processexecutiondriveroption = Some(profile.driver), processexecutionadmissionoption = Some(admission))
      val context = base.withScope(scope)
      val behavior = new MaterialPreparationWorkerBehavior(Behavior.Core(context, None, None))
      val request = MaterialPreparationWorker.requestC(_configuration, document, "application/pdf", pdf).TAKE
      When("the ordinary UnitOfWork interpreter executes the admitted request")
      val executed = new UnitOfWorkInterpreter(new UnitOfWork(context)).run(behavior.run(request)).TAKE
      val output = MaterialPreparationWorker.outputC(executed, document, "application/pdf").TAKE
      Then("one recorded process intent contains only bytes and exact ordered locations, and actual controlled PNG/OCR maps to v1 completion")
      profile.driver.executions should have size 1
      profile.driver.executions.head.request shouldBe request
      request.arguments shouldBe empty
      request.outputs shouldBe empty
      request.inputFiles shouldBe empty
      request.resourceTrees shouldBe empty
      output.hcursor.downField("completion").get[Int]("pageCount").toOption shouldBe Some(3)
      val units = output.hcursor.downField("completion").get[Vector[Json]]("units").toOption.get
      units.flatMap(_.hcursor.downField("location").focus) shouldBe document.selection.locations.toVector.map(_.json)
      units.head.hcursor.get[Vector[Json]]("ocrReadings").toOption.get.head.hcursor.get[String]("text").toOption shouldBe Some("8650 / 9650; R-7 / R-1")
    }

    "reject every selected physical page beyond observed bounds while preserving arbitrary requested order" in {
      Given("ordered controlled selections including repeated physical pages")
      val property = Prop.forAll(Gen.nonEmptyListOf(Gen.choose(1, 8)).map(_.take(12).toVector)) { pages =>
        val document = _document(pages)
        When("the producer reports an actual bound below the largest selection")
        val invalid = MaterialPreparationWorker.outputC(_result(document, pages.max - 1), document, "application/pdf")
        val valid = MaterialPreparationWorker.outputC(_result(document, pages.max), document, "application/pdf")
        Then("invalid bounds stay structured nonready and valid evidence preserves the entire ordered selection")
        invalid.isFaillure && valid.isSuccess && valid.TAKE.hcursor.downField("completion").get[Vector[Json]]("units").toOption.get
          .flatMap(_.hcursor.downField("location").focus) == document.selection.locations.toVector.map(_.json)
      }
      Test.check(Test.Parameters.default.withMinSuccessfulTests(60), property).passed shouldBe true
    }

    "accept equivalent worker decimals while retaining canonical locations and rejecting changed evidence" in {
      Given("an admitted region and a Swift-style decimal reserialization on all four axes")
      val canonical = io.circe.parser.parse("""{"x":0.07,"y":0.07,"width":0.07,"height":0.07,"origin":"top-left","rotation":90}""").toOption.get
      val echoed = io.circe.parser.parse("""{"x":0.070000000000000007,"y":0.070000000000000007,"width":0.070000000000000007,"height":0.070000000000000007,"origin":"top-left","rotation":90}""").toOption.get
      val selected = selection("urn:material:controlled").mapObject(_.add("locations", Json.arr(
        location("first", 1).mapObject(_.add("region", canonical)), location("second", 1))))
      val document = MaterialPreparationDocument("owner", "request", "registration", MaterialPreparation.selectionC(selected).TAKE,
        Json.obj("mediaType" -> Json.fromString("application/pdf")), Some(processorOwner), Some("controlled-run"), None)
      val locations = document.selection.locations.toVector.map(_.json)
      val observed = locations.updated(0, locations.head.mapObject(_.add("region", echoed)))
      def _output_(values: Vector[Json]): org.goldenport.Consequence[Json] = {
        val bytes = workerOutput(values, 1).noSpaces.getBytes(StandardCharsets.UTF_8).toVector
        val result = _result(document, 1).copy(stdout = ProcessExecutionCapture(bytes, bytes.size.toLong, false))
        MaterialPreparationWorker.outputC(result, document, "application/pdf")
      }
      When("the controlled worker returns equivalent decimals")
      val output = _output_(observed).TAKE
      Then("both completion and bundle retain the admitted ordered locations")
      Vector(output.hcursor.downField("completion"), output.hcursor).foreach { cursor =>
        cursor.get[Vector[Json]]("units").toOption.get.flatMap(_.hcursor.downField("location").focus) shouldBe locations
      }
      When("the worker changes a coordinate, metadata, or location structure")
      val changedregions = Vector(
        echoed.mapObject(_.add("x", Json.fromDoubleOrNull(0.071))),
        echoed.mapObject(_.add("y", Json.fromString("0.07"))),
        echoed.mapObject(_.remove("width")), echoed.mapObject(_.add("extra", Json.True)),
        echoed.mapObject(_.add("origin", Json.fromString("bottom-left"))),
        echoed.mapObject(_.add("rotation", Json.fromInt(0))))
      val changedlocations = changedregions.map(region => observed.head.mapObject(_.add("region", region))) ++ Vector(
        observed.head.mapObject(_.add("unitId", Json.fromString("other"))),
        observed.head.mapObject(_.add("page", Json.fromInt(2))),
        observed.head.mapObject(_.add("pageLabel", Json.fromString("other"))),
        observed.head.mapObject(_.add("kind", Json.fromString("page"))),
        observed.head.mapObject(_.add("extra", Json.True)), observed.head.mapObject(_.remove("region")))
      Then("each mismatch is rejected")
      changedlocations.foreach(value => _output_(observed.updated(0, value)).isFaillure shouldBe true)
      _output_(observed.reverse).isFaillure shouldBe true
    }

    "retain nonready outcomes for every uncertain or malformed process result" in {
      Given("a controlled valid retained request and portable process receipt")
      val document = _document(Vector(1))
      val result = _result(document, 1)
      val terminations = Vector(ProcessExecutionTermination.NotStarted, ProcessExecutionTermination.LaunchFailed,
        ProcessExecutionTermination.Exited(2), ProcessExecutionTermination.TimedOut, ProcessExecutionTermination.Cancelled,
        ProcessExecutionTermination.TerminationUnconfirmed, ProcessExecutionTermination.ArtifactLimitExceeded)
      When("execution is unsuccessful, truncated, malformed or returns corrupt PNG data")
      val rejected = terminations.map(value => result.copy(termination = value)) ++ Vector(
        result.copy(stdout = result.stdout.copy(truncated = true)),
        result.copy(stdout = ProcessExecutionCapture(Vector(1), 1, false)))
      Then("none can construct a ready completion")
      rejected.foreach(value => MaterialPreparationWorker.outputC(value, document, "application/pdf").isFaillure shouldBe true)
      MaterialPreparationWorker.pngC("iVBORw0KGgo=").isFaillure shouldBe true
      MaterialPreparationWorker.requestC(_configuration, document, "application/pdf", Vector.empty).isFaillure shouldBe true
    }
  }
}
private final class MaterialPreparationWorkerBehavior(val behaviorCore: Behavior.Core) extends Behavior {
  def run(request: ProcessExecutionRequest): ExecUowM[ProcessExecutionResult] = process_exec(request)
}
