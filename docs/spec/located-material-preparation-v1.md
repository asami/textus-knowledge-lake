# Located Material preparation v1

Owner: `org.simplemodeling.textus.KnowledgeLake`, service `Material`.
Status: implementation contract; native validation and independent review pending.

## Purpose and ownership

Workbench needs a durable preparation identity and the actual processing evidence
for an explicitly selected original. Lake owns this correspondence through a
native `PreparedMaterial` aggregate, whose optional native `ProcessingRun`
identity records an admitted processing request. The run identity is allocated
by CNCF and retained with that request; it does not assert execution or substitute
for the producer's optional observed run reference. Original resources remain
read-only. Workbench retains these public references and coordinates editing;
processing readiness grants neither human approval nor Information admission.

This additive contract supports native registered Materials. Bootstrap catalogs
and stored-package mode retain their existing read operations. No implicit
registration, private Workbench storage, OpenClaw worker, processing dispatch,
retry loop or provider fallback is introduced. An admitted producer completes an
explicit retained request through the operation below. Qualifying an actual
capable processor remains separate from exercising that completion contract.

## Public operations

All operations require provider authentication and normal CNCF admission. Table 1
maps the logical inputs to the generated public operation contract. Results have
one `preparation: json` field; the versioned JSON vocabulary preserves its exact
camelCase property names and explicit ordered arrays.

| Operation | Kind | Input | Result |
| --- | --- | --- | --- |
| `prepareMaterial` | COMMAND | `MaterialPreparationCommand(requestId: string, selection: json)` | `MaterialPreparationResult(preparation: json)` |
| `getMaterialPreparation` | QUERY | `MaterialPreparationQuery(preparedMaterialId: string)` | `MaterialPreparationResult(preparation: json)` |
| `completeMaterialPreparation` | COMMAND | `MaterialPreparationCompletionCommand(preparedMaterialId: string, revision: long, completion: json)` | `MaterialPreparationResult(preparation: json)` |

Table 1. Located preparation operations in the existing Material service.

`prepareMaterial` resolves the exact opaque Material reference through registered
Material's existing native owner/read authorization, selects an original resource
and observes it through the owning source boundary. Missing, denied, malformed,
changed or unavailable originals preserve structured Conclusions. Unsupported
media is argument-invalid. No caller supplies a physical location or observation.

`requestId` matches `[A-Za-z0-9][A-Za-z0-9_-]{0,127}`. The existing native bridge
encodes the explicit authenticated subject/request pair for claim-or-load; it
uses no digest or content identity. Native claim/read authorization and datastore
uniqueness own concurrent claims. The same caller/request and exact selection
reopens the retained preparation. Changed selection, resource incarnation or
source observation yields operation-conflict. A request made while unavailable
stays unavailable on retry; a newly admitted capability requires a new explicit
request. No automatic execution or replay follows a request or query.

`getMaterialPreparation` loads the exact native identity with ordinary read
permission and verifies its requesting owner. It resolves and observes the same
original again. Changed observation returns operation-conflict; missing,
unavailable and denied sources retain their native Conclusions. This query
neither starts processing nor mutates a stored result. A stored ready result
therefore remains a historical result for its observed source; the public read
must revalidate that source before returning readiness.

## Ordered selection and location meaning

The selection schema is `textus.located-material-selection/1` with exactly
`schema`, `materialRef`, `resourceId` and `locations`. Material references are
nonempty, at most 2048 characters; resource IDs are nonempty, at most 256. These
identifiers and other bounded nonempty strings contain no control characters.
Locations form an ordered nonempty collection of at most 128 units. Unit IDs
are distinct; page order and repeated pages are preserved without sorting.

Each location contains `unitId`, `kind`, `page`, optional `pageLabel` and optional
`region`. Kinds are `page`, `image`, `figure`, `apparatus`, `table`, `graph` and
`text`. PDF page numbers are one-based physical pages; a printed label is an
independent optional string. A region has exactly `x`, `y`, `width`, `height`,
`origin: "top-left"` and `rotation` (0, 90, 180 or 270). Coordinates are finite,
normalized to the rendered page: x/y are nonnegative, width/height positive,
and x+width/y+height at most one. These are explicit requested locations, never
machine-observed rectangles. Omission selects the whole page.

Admitted media are PDF, PNG, JPEG, WebP and TIFF. Raster selection uses page one
and completion must report pageCount one; multi-page raster processing is not
part of this contract. PDF's actual upper page bound is established by the
trusted producer's completion. The request cannot assert a measured page count.
A ready completion whose observed page count excludes any selection is rejected.

## Source observation and capability availability

The result schema is `textus.located-material-preparation/1`. It contains
`preparedMaterialId`, positive native `revision`, `requestId`, `state`, `ready`,
`selection` and `sourceObservation`. Pending/processed requests also retain
`processingOwner` and native `processingRunId`. Unknown optional provenance is
absent. No original bytes, custody, native ACL or provider path is exposed.

`sourceObservation` contains the registered original's `mediaType`, `byteLength`
and `observation`. For managed originals, observation is the existing
[Material evidence observation](material-evidence-observation-v1.md), including
its actual source version only when observed unchanged around a complete read.
An unversioned read remains `unverified`, creates an unavailable preparation
with reason `source-unverified`, and allocates no processing run. Provider source
versions remain distinct from native preparation/registration revisions.

For local referenced originals, the existing observed workspace read must match
the registration's retained complete-byte baseline and must not report Changed.
The observation retains contentState matched, sourceIdentity unknown,
readStability unknown, actual optional before/after filesystem observations and
an explicit limitation. Matching content does not establish source identity or
stable reading. This reuses registered-original integrity checks; it creates no
new hash, identity digest or original store. Source re-observation must match the
captured observation at completion and public reopening.

Without a processor binding for that media, preparation is durably `unavailable`,
ready false, reason `processing-capability-unavailable`, with no run or completion.
An admitted binding creates `pending`, ready false, and a native run identity.
This records a request that a producer may process; it claims no actual engine
execution, successful live provider call or available derived resource.

## Trusted completion and persistence

The optional host-owned component parameter `material.preparation.configuration`
is strict JSON with exactly `schema: "textus.material-preparation-processor/1"`,
`ownerRef`, `completionSubject` and a nonempty distinct `mediaTypes` array from
the supported types. `ownerRef` identifies the admitted processing owner;
`completionSubject` is an exact provider-authenticated subject. Client input
cannot choose this binding. Missing binding makes completion service-unavailable;
configuration in a nonregistered mode is configuration-invalid.

Completion first verifies the actual caller against completionSubject, then
loads the native aggregate with ordinary read/write permissions. The producer
must also have ordinary native read permission for the retained registration
and access to that exact original through its own admitted Lake connection or
workspace. A reference or processor configuration grants neither permission.
The request owner's context is never replaced by an application-made privileged
caller. Deployments must provision producer access through the existing host,
provider and native authorization facilities; this contract installs no grants.
A generic requesting client cannot promote readiness without separately admitted
processor authority and the required native/source permissions.

The exact current revision must be pending and its retained processingOwner must
match the host binding. Completion JSON has `state`, `kind`, `processingRunId`,
`sourceObservation`, `units`, optional `pageCount`, optional `provenance` and
optional `reason`. Its run and observation must match the retained request.
States are `ready`, `unavailable` or `failed`; kinds are `processed`,
`imported-analysis`, `raw-inspection` or `preview`. Only processed may be ready.
Nonready completions require a reason and empty units, so imported/raw/preview
outcomes cannot be represented as processing readiness.

Ready requires a positive actual pageCount and one unit per selected location,
in the same order with exact location JSON correspondence. Each unit has
`location`, ordered `visualReferences`, ordered `derivedReferences`, ordered
`ocrReadings`, optional `caption`, `context` and `uncertainty`. At least one visual
or derived reference is required per ready unit; these are producer-observed
opaque references, not URLs to fetch in the coordinator. OCR entries have `text`
and optional `uncertainty`; discrepancies remain unreviewed. No value is silently
corrected or human-approved. Optional provenance contains only observed `engine`,
`profile` and/or `runRef`; missing values remain absent, including unknown run
provenance even when a native processing request identity exists. Strings are
nonempty and at most 4096 characters, reference arrays at most 128 and OCR entries
at most 1024 per unit.

After validating source and completion, the native optimistic Entity update
persists the lifecycle and exact evidence at the observed revision. A stale or
repeated terminal completion returns operation-conflict; a native concurrent
update retains the platform's revision conflict. Native datastore and uncertain
acknowledgement failures propagate without retry, reset or original mutation.
`getMaterialPreparation` and same-intent prepare inspect committed state after
uncertainty. PreparedMaterial and its embedded canonical ProcessingRun identity,
owner, requested/terminal state and actual optional provider provenance reopen
through the existing CNCF application datastore. No second database is added.

## Executable contract and qualification

`MaterialPreparationOperationsSpec` exercises generated public operations,
normal caller dispatch, native SQL persistence, fresh-runtime reopening, exact
selection/order, geometry properties, unavailable/unverified processing, trusted
producer completion, source change, denial, malformed evidence, stale completion,
repeat conflict, native completion acknowledgement failures before/after SQL commit,
public reopening of actual durable state and no original writes. Its valid three-page PDF and producer
output are controlled portable fixtures containing apparatus/table/graph units;
they are not observations of report 414 or an actual capable processing provider.
The OCR discrepancies `8650/9650` and `R-7/R-1` remain unreviewed.

The implementation worker has authored this specification without executing it.
Actual compile, focused specification, full compatibility tests and independent
review are native runtime gates. Producer source revision, accepted public ABI
and admitted development artifact evidence are required before Workbench adoption.
Live processing feasibility and report-414 observations retain their separate
owning qualification conditions.
