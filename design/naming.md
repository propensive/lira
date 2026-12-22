# Naming: Zones, Release Records and Streams

How a release gets a name. [`node.md`](node.md) makes the store a replicated filestore: a
**zone** of nodes converges on one set of self-verifying objects, and a miss is asked of the
parent zone. Nothing there has a name; a published file is bytes under a hash. This document is
the layer above it: a zone is also an **authority for names**, releasing an artifact under a
reference such as `propensive.dev/jiku` by a signed **release record**, and passing what it
cannot resolve to the zone outside it.

Three rules carry the design:

- **An artifact is never changed by being released.** A `.lira` file is what its build made.
  It names its module, its API, the API states it requires of other modules, and its payload; it
  does not name a version, and nothing is written into it afterwards. Its hash before release is
  its hash after.
- **A release is a separate, signed, scoped statement about that artifact**: in this zone, this
  key says the artifact with this hash is the next release of this name in this stream.
- **There are no version numbers.** Compatibility is decided on hashes of API states, which say
  more than a number can; order is the order of a stream's records; and the grade of each
  release — patch, minor or major — is stated in its record. A number could be derived from a
  stream for people to read (§12), but nothing is decided on one.

A dependency still records an API state, never a build: a `dependency` names a module and the
hash of the API it was compiled against (the specification's *snapshot*, §12.1 there), and is
satisfied by any release that satisfies that state. The compatibility algebra of the
specification stands as it is.

## 1. Zones as authorities for names

Zones nest exactly as node.md §1 has them, one model all the way down. Three positions have
conventional names, and they are the **scopes** a release can be signed in:

- **`local`** — this machine's own zone: one node, quorum one. It needs no server running; the
  tool works on the store directly.
- **intermediate zones** — any number, each run by whoever shares it and named by them. `group`
  is the conventional name for a team's, or for one a CI service shares with its user.
- **`public`** — the outermost zone, the one with no parent.

A zone's identity is the fingerprint of its key (node.md §4). The names are **aliases, and
aliases are local configuration**: an optional word on the `parent` line of `node.tel`, by which
this machine refers to the zone it delegates to. `local` always means the machine's own zone.

**Resolution asks the nearest zone, which delegates outward.** A reference is looked up in
`local`; what `local` does not have it asks of its parent, which does the same, so the chain
resolves recursively — the read path of node.md §7, applied to names. A caller may instead
**require resolution at a named zone** (`--zone group`, `--zone public`), which skips the zones
inside it.

`universe` is not a zone: it keeps its spec meaning, a realm in which libraries compose (`jvm`,
`sjsir`, `nir`). `world`, which already has two meanings elsewhere, is not used.

## 2. The release record

A release record releases one artifact, under one coordinate, in one stream, in one zone. Like
an admission record (node.md §4) it is the exact bytes of a keyword-led body, signed:

```text
name-record 2
name propensive.dev/jiku
stream main
api <hex>
manifest <manifest-bytes hex>
payload <hex>
envelope <payload-bytes hex>
grade minor
satisfies <hex>
satisfies <hex>
previous <id>
base <id>
zone <zone-id>
issued <ms>
writer <fingerprint>
signature <hex>
```

- `name` and `stream` say what is being released into (§3).
- `manifest` is the artifact's identity: the hash of the head of the `.lira` file under
  `lira/1:manifest-bytes`, which covers everything the file says, and through `payload.hash`
  everything it carries. `envelope` is the wire key of the compressed payload
  (`lira/1:payload-bytes`); the two are what make the release fetchable (node.md §2).
- `api` is the artifact's API state — the hash of its atoms — and `payload` its `payload.hash`.
- `grade` is `first`, `patch`, `minor` or `major`: how the artifact stands against the release
  before it in the stream (spec §12.3).
- `satisfies`, one line for each, lists the API states this release satisfies: its own, and —
  unless it is a major — every state its predecessor satisfied. It is what a dependency is
  checked against, and it replaces the manifest's `lineage`: the same relation, held in the
  record so that the artifact need not change to state it, and as a set rather than a line, so
  that it does not forbid a fork.
- `previous` is the id of this stream's prior record **in this zone**, absent for the first.
  The records of one stream therefore form a **chain**, and its last record is the stream's
  **head**.
- `base` is the id of the record the release was graded against **when that is not
  `previous`**: the stream's head in an ancestor zone, or the release a new stream forks from.
- `zone` names the zone, so a record of one zone is never taken for another's.
- `writer` is the fingerprint of the key that signed the body; `signature` is over every line
  before it, byte for byte.

A record is stored as a self-verifying object under the domain `lira/1:name` — the hash of its
whole rendering, signature included — and **its id is that object's hex**. Records therefore
join the zone's published set and **replicate by the existing anti-entropy** with no new
machinery.

## 3. Streams, grades and intent

A **stream** is a named line of releases of one coordinate: `main` unless another is named.
Publishing into a stream grades the artifact against the stream's head as the target zone sees
it (§6), and appends a record.

1. find the stream's head — or, for a stream with no release yet, the release it forks from;
2. compute the grade against it (`Grade.between`);
3. derive what the release satisfies;
4. sign the record.

**Intent is stated by flags, with a safe default.** The publisher says what kind of release they
mean, and `lira` rejects a file that is not one:

- by default a **patch or a minor** onto the head is accepted and a major refused;
- `--major` permits a major;
- `--patch` requires that the API has not changed;
- `--stream <name>` releases into another stream;
- `--fork <release>` begins a new stream from an existing release, named as a stream (its head)
  or as `#<hash>`.

**Forks are streams.** A line of numbers cannot say "a different breaking change after the
same release", or "one more addition to last year's API"; a stream can. `--stream lts-1 --fork
'#1a2b3c4d'` begins `lts-1` at that release, and from then on `lts-1` and `main` each take
patches, minors and majors of their own. Two releases in different streams that both extend
one API state both satisfy it, and a consumer built against that state may use either; nothing
orders them against each other, because nothing needs to.

A stream that has releases cannot be begun again, and a release is not released twice in one
stream.

**The zone checks; it does not take the publisher's word.** The node receiving a record grades
the release itself against the same predecessor — the stream's head as it sees it, or the
record's `base` for a stream's first release — and rejects a record whose grade or `satisfies`
is not what that gives. A major is accepted at this point: the writer signed for it.

## 4. Publication as a transaction

Publishing by name is three writes, and only the last one matters:

1. the manifest object and the envelope object are put, as node.md §5 puts any object, **exactly
   as the build made them**. They are content-addressed, so a repeat is harmless and a failure
   leaves nothing to undo;
2. the release record is put. **This is the single commit point.** The node accepts it only if
   the writer is authorised and the signature verifies, both objects are already held and are
   what the record describes, the grade and `satisfies` are what the node derives, no
   dependency is pinned to a build, every API state the artifact requires is satisfied by a
   release visible from the zone (a dependency's module is looked up as a coordinate in the
   same zone and its ancestors, which is the closure of §5), and `previous` is the stream's
   current head.

The last condition is a **compare-and-swap**. Two publishers racing for the same stream both
name the same `previous`; one is accepted and the other is told the head has moved, and must
publish again against it.

**In a zone of several nodes** one node's acceptance is not enough to be authoritative. A
record **commits when a majority of the admitted set signs it**; those signatures are a
**certificate** that anyone knowing the admitted set can check offline. Publications to
different coordinates, or to different streams of one, never contend.

The votes are gathered by **single-decree Paxos on the slot after the chain's head**, the node
that received the record acting as proposer:

1. it sends every member a ballot for the slot, and a member **promises** to accept nothing
   lower, reporting any record it has already accepted there;
2. with a majority's promises it proposes its own record — or, if any promise reported one, the
   record accepted under the highest ballot — and each member that checks the record for itself
   (as §3 has it) and has promised nothing higher **accepts**, answering with its signature over
   the record's id;
3. with a majority's signatures it has the certificate. It commits, and tells the others, who
   check the certificate and commit.

A proposer that is outbid bids again, higher. One that cannot reach a majority answers 503 and
nothing is bound. One that stops between steps 2 and 3 leaves a record a majority may have
accepted: the next proposer for that slot finds it in the promises and commits *it*, and its own
publisher is told the head has moved — exactly as if it had arrived a moment later. Two records
can therefore never both be certified for one slot, which settles the split vote.

What a node has promised and accepted is kept on disk beside the chain's index, so a restart
does not let it vote twice. The certificate is a self-verifying object under
`lira/1:name-certificate`, published beside the record, so anti-entropy carries both, and a node
that missed the commit builds the same chain from them: **in a zone with admitted members, a
record is in the chain only if a valid certificate for it is held.** A machine's own zone that
has never been given an admitted set has no certificates; its one node's word is all there is.

## 5. Promotion

Promotion releases, in a wider zone, an artifact already released in a narrower one. **The file
goes as it is, byte for byte, always**; the wider zone gets a record of its own, signed by one
of its writers and graded against the head of the stream *there*. Nothing is re-assigned,
because there is nothing in the artifact to re-assign.

**Promotion closure.** A release may enter zone Z only if every API state it requires is
satisfied by a release in Z or in an ancestor of Z. This is ↯/a.1.19 with "published" read as
"released in a zone", and it is what stops a public release depending on something only a team
can see.

The case this is designed for. Alice releases a build of `propensive.dev/jiku` into `group`.
Bob builds against it; his artifact records the API state of Jiku he compiled against. Alice
promotes to `public`: the same file, a new record. Whatever else `public` has taken in the
meantime, her release still satisfies the state Bob requires, and neither of them rebuilds
anything. Bob can release to `public` once that state is satisfied by a release there, and not
before.

`lira promote <reference>` does this from the local zone to the parent, or to the zone or node
named. The wider zone checks a promoted record as it checks any other. A release the wider
stream already has is left as it is.

## 6. Divergence

A stream is **diverged** when a nearer zone has releases the stream's outer head does not
follow from. A nearer zone always grades against the outer head it can see, and names it as its
`base`, so this arises only when the outer stream moves on *afterwards*.

**The most recent wins, and the result is flagged**, decided causally and not by clocks. Seen
from a zone, the head of a stream is the nearer zone's head when its chain **goes on from** the
outer head — one of its records names that head as its `base`, or is the very artifact the
outer head names, which is a promotion seen from inside — and is the outer head otherwise. In
the second case the nearer head is reported as displaced, with every resolution of the stream:
it is still reachable by hash, and wants releasing again onto the new head.

The next release made in the nearer zone is graded against the outer head and names it as its
`base`, after which the nearer chain leads again.

A lockfile holds hashes, so a locked build does not move.

## 7. Signing

A release in a zone rests on two signed statements, and a third is optional:

- **the publisher signs the release record**: this artifact belongs under this name, in this
  stream, at this grade. This is the release. Releasing in an outer zone always needs a new
  record;
- **the zone signs its acceptance**: the record was legitimately taken into the zone's index as
  the stream's next. The zone's key is its root and is kept offline (node.md §4): it signs the
  admission of node keys, and the admitted nodes sign the acceptance — the commit certificate
  of §4. Someone who trusts the zone's key can therefore check an acceptance offline: the key
  vouches for the nodes, the nodes for the record;
- a **builder may sign the manifest** (spec §15): this module, this API, these requirements,
  this payload. It is made when the artifact is, travels with the file, and means the same
  everywhere. It is provenance. A zone verifies any such signature made by a key it knows, and
  leaves the others alone; it does not require one.

**Who may be a publisher depends on the zone.** In an intermediate zone it is the zone's list
of writers. At the outermost zone there is no list: the publisher's key must be one that DNS
binds to the name's domain (distribution.md §2), and the zone makes that check when it accepts
— so its acceptance is also what vouches for the DNS answer, which nobody could check again
later. `local` is its machine's own.

**In an inner zone any writer of the zone may release under any coordinate**, and no DNS check
is made. A team trusts its own zone, and this is what lets it publish a patched build of
someone else's library to itself. Records are signed, so who released what is always visible.

**At the public zone only**, three rules of [`distribution.md`](distribution.md) apply in
addition: DNS proof that the publisher controls the domain (§2 there); the prior-key rule, that
extending an existing coordinate needs a key already bound to it (§2, §3); and a transparency
log, here over release records (§4). The public zone holds both the bytes and the names, so it
takes over that document's hosting and directory planes.

## 8. Pins

A pin overrides resolution for one checkout: a line in the project's `local.tel` such as

```text
pin propensive.dev/jiku <manifest hash, 64 hex digits>
pin propensive.dev/jiku:lts-1 <manifest hash, 64 hex digits>
```

says that when `lira` is asked for the head of that stream here it serves the artifact with
that hash, without asking any zone. `lira resolve` and `lira fetch` read `local.tel` in the
working directory and say when a pin answered.

A pin is satisfied **from the store alone** (`lira add` the file first): it stands for a build
this checkout already has. It is the `pin` record of [`fury.md`][fury] §11 with a hash as its
origin; pins whose origin is a path or a commit are Fury's to read and are passed over here. A
release built against a pin is unpublishable until the pin is lifted (↯/a.1.18), with no new
rule — recording the build pin in a dependent's manifest is the build tool's part, and is not
done here.

## 9. Storage

**The signed records are the truth.** They are content-addressed objects in the store, verified
on every read, and everything else about names can be rebuilt from them. This is the rule
distribution.md §8 already states for resolvers: a store's coordinate index is a cache, never an
authority.

The intended index over them is a **memory-mapped RaTEL file**, and it is a rebuildable cache
for a reason: RaTEL version 1 has no crash-safe in-place updates. Until Soundness has an
implementation, the store keeps small files per coordinate: `coord/<name>/@streams`, the names
of its streams, and `coord/<name>/@chain.<stream>`, the ids of the zone's chain for each, in
order. They are checked against the records on every read and rebuilt from them.

## 10. Commands and routes

**Built:**

- `lira publish <file> <name> [--stream <name>] [--fork <release>] [--major] [--patch]
  [--zone local|<alias>] [--to <url>] [--writer <key-file>]` — gather the coordinate's records
  visible from the target zone, grade the file against its stream's head, check the intent, put
  the two objects as they are and then the record; print what the record says. Without a name,
  `publish` is as node.md §8 has it.
- `lira resolve <reference> [--zone …] [--from <url>]` — print the record a reference resolves
  to, with a warning if it displaced a nearer one. A reference is `<name>` (the head of `main`),
  `<name>:<stream>` (the head of another stream), or `<name>#<hash>` (one release, by at least
  the first eight digits of its manifest's hash).
- `lira fetch <reference> [--zone …] [--from <url>] [--out <file>]` — resolve, fetch the
  release, check it against the record, and keep it in the store. An argument that is an object
  key or a bare hash is still fetched as an object.
- `lira promote <reference> [--major] [--patch] [--zone <alias>] [--to <url>]
  [--writer <key-file>]` — promotion, §5.
- an optional third word on the `parent` line of `node.tel`: the parent zone's alias.
- pins in `local.tel`, §8.
- **the `local` zone is worked on in process**, with no server: the store, the machine's key
  (generated on first use, and a writer of its own zone by definition), and `node.tel` if there
  is one for its parent.

| Method | Path                    | Answer                                                           |
| ------ | ----------------------- | ---------------------------------------------------------------- |
| `PUT`  | `/lira/v1/names/<name>` | 201 released (200 if it already was); 409 the head has moved, with the head; 403 not a writer; 400 the record is malformed, its objects are not held, or the zone derives another grade; 503 a majority of the zone did not answer |
| `GET`  | `/lira/v1/names/<name>` | the zone's chains for the name, one for each stream, then each ancestor's as its parent reports them, each behind a `chain <zone-id> <stream>` line; always 200 |
| `POST` | `/lira/v1/names-prepare/<name>` | a member's ballot for the slot after a stream's head: 200 promised, with any record already accepted; 409 the head has moved, or a higher ballot is promised |
| `POST` | `/lira/v1/names-accept/<name>` | a member's proposal, ballot and record: 200 this node's vote; otherwise as a `PUT` would refuse it |
| `POST` | `/lira/v1/names-commit/<name>` | a certificate and its record: 200 committed; 403 the certificate shows no majority |

The three `POST`s are peer-authenticated, as replication is (node.md §4). The name is the whole
coordinate, slashes and all. A client checks what it is given: the manifest and envelope bytes
against the record's keys, and that the release they make is the one the record describes.
Beyond that it trusts its parent's answer about an ancestor zone's records (§12). Ancestors'
records are relayed, not cached, so a name published outside is not resolvable offline.

In code: `Names` (records, views, grading, the zone's check, the chains in a store),
`Publishing` (a named publication end to end), `ZoneNode.bind` (the commit point).

**Still to come:** the specification's side of this (§12); a client's own check of a record's
signature and certificate; the public zone's DNS rules and transparency log (§7); the RaTEL
index (§9).

## 11. Decisions recorded

Kept here so they are not relitigated by accident; the section that explains each is in
brackets. Choices marked † were the non-recommended option, chosen deliberately.

1. Every zone releases for itself, relative to the releases visible from it; "published" in
   ↯/a.1.18–19 means released in a zone (§4, §5).
2. **There are no version numbers.** Releases are identified by hash and ordered by their
   stream; nothing is decided on a number (Jon, 2026-12-18: "let's go with your recommendation,
   and we drop numbered versions"). This supersedes the earlier decision that every zone assigns
   a derived version, and with it re-assignment on promotion and the `1.0.0`-or-`0.1.0` question.
3. **Patch, minor and major stay**, as the grade a record states of its release (Jon: "we
   should keep the concept of patch/minor/major releases, and the concept of publishing and
   streams") (§2, §3).
4. **An artifact does not name its own version and is never rewritten.** A release is a
   separate signed record (Jon: "a .lira file should not name its own version") (§2, §4).
5. **Dependencies stay as hashes of the API required**, as the specification has them; the
   compatibility work already done stands (Jon: "the work we already did deciding how
   compatibility is expressed should stand").
6. **Forks are streams** (§3). This answers the earlier open question on LTS and branch
   streams, and Jon's that a different major over the same release had no number to take.
7. Records form a hash chain for each stream, committed by a majority of the admitted set
   whose signatures are a certificate checkable offline (§2, §4).
8. † A diverged stream resolves to the most recent head, flagged; decided causally through
   `base`, not by clocks (§6).
9. Intent is stated by flags with a safe default: patch or minor onto the head; `--major`,
   `--patch`, `--stream`, `--fork` (§3).
10. The signed records are the truth; RaTEL is a rebuildable index over them (§9).
11. The outermost zone replaces the index of distribution.md: it holds bytes and names, and DNS
    namespace proof, the prior-key rule and a transparency log apply there only (§7).
12. Zones are named `local`, an operator-chosen alias such as `group`, and `public` (§1).
13. Any writer of an inner zone may release under any coordinate in it (§7).
14. **The record's signature is enough to release.** A zone does not require the manifest to
    carry a builder's signature; one that is there is provenance (Jon, 2026-12-18: "I think the
    record's signature should be enough") (§7).
15. **A release carries two signed statements**: the publisher's, against a domain name
    validated through DNS, "that confirms the artifact rightfully belongs in that domain name";
    and one "that confirms the artifact has been legitimately accepted into the index". "Each
    zone would need its own Public and Private key" (Jon, 2026-12-18). How this is realised is
    open (§12).
16. **The DNS check is made for releases into the outermost zone only** (Jon, 2026-12-18: "The
    DNS check should only be run for global-zone releases"). Inner zones and `local` make none,
    so decision 13 stands (§7).
17. **A zone's key is its root, kept offline.** Its fingerprint is the zone's identity and the
    one thing a client configures to trust; it signs the admission of node keys, taking the
    place of operator keys; the admitted nodes sign acceptances (Jon, 2026-12-18, to this
    recommendation: "Let's go with your recommendation"). The alternative, a zone key that signs
    every acceptance itself, would put the key on every node (§7).
18. **A zone's writer list stays for intermediate zones and is dropped at the outermost**, where
    DNS alone decides who may release under a domain (Jon, 2026-12-18: "Yes, agreed") (§7).

## 12. Open questions

- **What is not yet built of the two signatures** (decisions 15 to 18). The zone's key and
  its admission of nodes are built. Not built: the DNS check at the outermost zone, and with it
  a zone that takes publishers from DNS rather than from a writer list; an acceptance in a zone
  of one node, which today is that node holding the record and no signed certificate; a client's
  own check of a record against a zone key it trusts; and replacing a zone's key, which today
  would be a new zone.
- **The specification's side.** The manifest schema still has optional `version` and `lineage`
  fields, a dependency still has a `version` hint, `lira assign` still writes a version into a
  file, and spec §12.2, §12.5, §12.6 and §13.2 still describe lineage and derived versions.
  Buildpath validation outside a zone still reads `lineage` from manifests. All of this is to be
  brought into line: the fields removed, satisfaction stated over what a release's record says
  it satisfies, and `lira assign` removed or made a report. `lira harvest`, which writes
  versioned host-contract files with no zone involved, needs deciding with it.
- **A convenient way for people to refer to releases.** `<name>#<hash>` is exact and
  unambiguous, and not memorable. Candidates, none built: the position in a stream
  (`jiku:main~3`, three before the head, or `jiku:main/37`); a number derived from the stream's
  grades for display only (`2.4.1`, meaning nothing across streams); or the manifest's `tag`
  (spec §12.6), which is already a human name for one release and is set at build time. Jon:
  "it seems like it wouldn't be essential to the strict compatibility guarantees".
- **Satisfaction without a record.** A record's `satisfies` is a statement its zone has checked.
  Deciding it afresh needs both releases' atom listings, which are in their payloads; whether a
  client should ever recompute rather than rely on a certified record.
- **An ancestor zone's authority.** A node checks certificates against its own zone's admitted
  set. A client does not yet check a record's signature against writers it trusts, nor an
  ancestor zone's certificates.
- **Publishing several modules at once.** Modules released together need each other's API
  states released, in order, and a chain for each coordinate gives no transaction across them.
- **Promoting a forked stream.** A stream begun by `--fork` in a nearer zone is promoted as a
  stream with no fork point unless `--fork` is given again.
- **Input identity.** A manifest is to record the hash of its build's inputs, and a zone to
  answer "what was built from these inputs"; neither is designed here yet.
- **What is still loose.** A release may be bound under its module name alone or under that
  name in a domain, and nothing yet says which domain is whose outside the public zone's rules;
  publishing into `local` in process while `lira serve` runs on the same store is not
  coordinated; and a node rebuilds a chain's index by reading every record it holds.

[fury]: https://github.com/propensive/fury/blob/main/doc/fury.md
