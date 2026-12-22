# LIRA — Library IR Archive

A language-agnostic artifact format: one `.lira` file carries every compiled representation of
a library release (e.g. JVM classfiles + TASTy + Scala.js IR + Scala Native IR), deduplicated,
with a canonical binary [TEL](https://github.com/propensive/tel) manifest (BinTEL) — rendered
as readable TEL text by any conforming tool — verifiable
API-derived versioning, and quantum-safe signatures. The same format and algebra extend to
deploy time: a deployable service publishes one `.lira` release carrying its closed artifact
(or an OCI pin to one) whose atoms are the network surface it serves, and deployability into a
running environment is checked from manifests alone. A `.lira` file is data, never executable;
the `lira` tool presents, verifies, and analyses it.

Focus languages: **Scala**, **Kotlin**, **TypeScript**, **Rust**; also Java and JavaScript.

- [`spec/introduction.md`](spec/introduction.md) — an informative introduction: the problems,
  the abstractions, and how they fit together; start here.
- [`spec/lira.md`](spec/lira.md) — the format specification (working draft).
- [`spec/increment.md`](spec/increment.md) — the increment format: transferring a release
  relative to one the receiver already holds, changed blobs compressed against their
  predecessors.
- [`spec/tasty.md`](spec/tasty.md) — the normative Scala discipline.
- [`spec/classfile.md`](spec/classfile.md) — the normative JVM bytecode discipline.
- [`spec/dts.md`](spec/dts.md) — the normative TypeScript declaration discipline.
- [`spec/openapi.md`](spec/openapi.md) — the normative OpenAPI discipline, for HTTP service
  contracts and deployable self-descriptions.
- [`spec/jvm.md`](spec/jvm.md) — the normative JVM ecosystem profile.
- [`spec/hosts.md`](spec/hosts.md) — host contracts, the `host` realm, `requires`, and the
  `capability/1` discipline.
- [`spec/services.md`](spec/services.md) — deployable releases, the `app` realm, environment
  validity, and deployment.
- [`spec/environments.md`](spec/environments.md) — environment releases, the `env` realm,
  bindings and addresses, the `environment/1` discipline, and provisioning.
- [`spec/tels.md`](spec/tels.md) — the normative TEL schema discipline, `tels/2`: schema
  releases graded by TEL's own prefix theorem, so schema versions are computed, never chosen.
- [`spec/webidl.md`](spec/webidl.md) — the normative Web IDL discipline, for browser host
  contracts.
- [`spec/wit.md`](spec/wit.md) — the normative WIT discipline, for WASI worlds and, ahead, the
  `wasmc` universe.
- [`spec/cheader.md`](spec/cheader.md) — the normative C header discipline, for shared-library
  host contracts.
- [`spec/kotlin.md`](spec/kotlin.md) — the normative Kotlin metadata discipline.
- [`spec/jsig.md`](spec/jsig.md) — the normative Java signature-surface discipline, for the
  `jdk` and `android` host contracts.
- [`design/universes.md`](design/universes.md) — the taxonomy of formats, universes, hosts and
  deliverables; the pipeline DAG; what belongs in a `.lira` file.
- [`design/compatibility.md`](design/compatibility.md) — per-language compatibility
  (discipline) designs.
- [`design/integrations.md`](design/integrations.md) — one release carrying several dependency
  vectors: the section matrix, the one-API rule, and buildpath resolution as a search.
- [`design/distribution.md`](design/distribution.md) — the index service: DNS-verified
  namespaces, transparency log, single-packet UDP resolution, GitHub Releases hosting.
- [`design/execution.md`](design/execution.md) — the derivation, now adopted as
  [`spec/environments.md`](spec/environments.md): extending the algebra to long-running
  execution, with the environment manifest as desired state, bindings and addresses, drift,
  and the runtime as a third consumer of manifests.
- [`design/builds.md`](design/builds.md) — the planned build tool audited against the
  format: `.lira` files as verifiable build caches, source-or-artifact substitution, variant
  packaging, and the build-to-deployment continuum.
- [`design/tool.md`](design/tool.md) — the unified `lira` tool: the content-addressed store,
  cache and retention, the command surface, and node roles.
- [`design/node.md`](design/node.md) — the `lira` node: zones, self-verifying object keys, the
  set trie, admission signed by the zone's key, quorum writes, gossip and anti-entropy, delegation.

The build tool that consumes and produces `.lira` files is
[Fury](https://github.com/propensive/fury), with [Fever](https://github.com/propensive/fever)
as its Scala compiler service. Each keeps its design in its own repository:
[`fury.md`](https://github.com/propensive/fury/blob/main/doc/fury.md) and
[`fever.md`](https://github.com/propensive/fever/blob/main/doc/fever.md).

Status: specification and implementation in progress. The language-blind core — container,
compatibility algebra, buildpath validation, signing, and canonical derivative artifacts — is
implemented in this repository's `format` and `derive` modules, beside the disciplines: `tasty/2`,
`classfile/1` and `jsig/1`, and the foreign surfaces `dts/1`, `webidl/1`, `wit/1`, `cheader/1`
and `kotlin-metadata/1`. They were Soundness's `reliquary` module and its `lira` adapter
components until they moved here. The `lira` command-line tool covers the artifact commands
today, with its full design — store, cache, and node — in [`design/tool.md`](design/tool.md).

## Building the `lira` tool

The format is six modules: `format`, the language-blind implementation of the specification;
`derive`, derivative artifacts and release assembly; and the disciplines, in `tasty`, `classfile`,
`foreign` and `bundle` (an anthology compilation as release input). `core` adds the store, zones
and their nodes, naming and publication, and increments. Those seven are the library, published
together as one jar, `dev.propensive:lira`, which a build tool depends on and which brings no
command line with it. The commands are `cli`, published as `dev.propensive:lira-cli`, and the
plugin contract is beside them as `dev.propensive:lira-tool`. `launcher` is the one-line
invocation point, and `test`, with `test-format`, holds the suites. It depends on Soundness alone and is not a
Pyrocosm application. The Soundness release it builds against is pinned in
[`etc/refs`](etc/refs), and the tools it runs (fume, flare) in [`etc/tools`](etc/tools).

```sh
make sync-deps   # install the pinned Soundness release into ~/.ivy2/local
make tools       # install fume and flare
make test        # run the suite with fume  (make test-plain uses plain java)
make lira        # build the native executable for this machine
make install     # copy it to ~/.local/bin, which is what a `.lira` file's `#!` line resolves
make check       # check the sources with flare
```

A release — the `lira` and `lira-tool` jars, then the per-platform executables built from them — is
published to GitHub Releases by a signed tag on a commit CI has passed, exactly as fume, flare
and flame are released; the tag is the only place the version is declared:

```sh
git tag -s X.Y.Z && git push --tags
```

`lira delta` writes a delta file — a release carried relative to a cached predecessor
([`spec/increment.md`](spec/increment.md)) — and `lira add` ingests whole files and deltas
alike, reconstructing a delta's release from its cached base. Two commands are narrower than
[`design/tool.md`](design/tool.md) describes, because the tool does not yet depend on the
`foreign` module that implements the other disciplines: `lira atoms` names `classfile/1`,
`jsig/1`, `tasty/2` and `capability/1` only, and `lira harvest` takes `jdk` and `android` but not
`dts` or `wit`. Both are marked in the source, to be restored once it does.
