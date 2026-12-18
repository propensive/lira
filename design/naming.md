# Naming: Zones, Name Records and Derived Versions

How a release gets a name. [`node.md`](node.md) makes the store a replicated filestore: a
**zone** of nodes converges on one set of self-verifying objects, and a miss is asked of the
parent zone. Nothing there has a name; a published file is bytes under a hash. This document is
the layer above it: a zone is also an **authority for names**, binding a reference such as
`propensive.dev/jiku:1.8.7` to one release by a signed **name record**, deriving the version
itself from the compatibility algebra, and passing what it cannot resolve to the zone outside
it.

Three facts of the specification carry the design, and none of them is new here:

- **A dependency records a snapshot hash, not a version.** A `dependency` names a module and the
  API identity it was compiled against, and is satisfied by any release whose lineage contains
  that snapshot; its `version` is a hint that can only warn (spec §13.2).
- **The version is a manifest field.** `payload.hash` does not cover it. Nothing in the payload
  changes when a version is assigned or changed.
- **Assignment re-signs the manifest and never rebuilds** (spec §12.5). The signed manifest —
  module, version, lineage, snapshot and payload hash under one signature — is the assignment
  record.

So a release can be given a version in one zone and a different one in another without a
rebuild, and without anything built against it noticing. Everything below follows from that.

## 1. Zones as authorities for names

Zones nest exactly as node.md §1 has them, one model all the way down. Three positions have
conventional names:

- **`local`** — this machine's own zone: one node, quorum one. It needs no server running; the
  tool works on the store directly.
- **intermediate zones** — any number, each run by whoever shares it and named by them. `group`
  is the conventional name for a team's.
- **`public`** — the outermost zone, the one with no parent.

A zone's identity is still its genesis record's id (node.md §4). The names are **aliases, and
aliases are local configuration**: an optional word on the `parent` line of `node.tel`, by which
this machine refers to the zone it delegates to. `local` always means the machine's own zone.

**Resolution asks the nearest zone, which delegates outward.** A reference is looked up in
`local`; what `local` does not bind it asks of its parent, which does the same, so the chain
resolves recursively and each answer is cached on the way back — the read path of node.md §7,
applied to names. A caller may instead **require resolution at a named zone** (`--zone group`,
`--zone public`), which skips the zones inside it.

`universe` is not a zone: it keeps its spec meaning, a realm in which libraries compose (`jvm`,
`sjsir`, `nir`). `world`, which already has two meanings elsewhere, is not used.

## 2. The name record

A name record binds one version of one coordinate, in one zone, to one release. Like an
admission record (node.md §4) it is the exact bytes of a keyword-led body, signed:

```text
name-record 1
name propensive.dev/jiku
version 1.7.4
snapshot <hex>
manifest <manifest-bytes hex>
payload <hex>
envelope <payload-bytes hex>
previous <id>
base <id>
zone <zone-id>
issued <ms>
writer <fingerprint>
signature <hex>
```

- `name` and `version` are the reference being bound.
- `snapshot` is the release's API identity; `payload` its implementation identity
  (`payload.hash`).
- `manifest` and `envelope` are the wire keys (node.md §2) of the two objects that make the
  release fetchable: the head of the `.lira` file under `lira/1:manifest-bytes`, and the
  compressed payload under `lira/1:payload-bytes`. This is the `payload.hash` ↔ envelope link
  node.md §2 left to naming.
- `previous` is the id of this module's prior record **in this zone**, absent for the first. The
  records of one module therefore form a **chain**, and its last record is the module's **head**.
- `base` is the id of the head the assignment saw **in an ancestor zone**, absent if no ancestor
  bound the module. It is what lets divergence be decided without clocks (§6).
- `zone` names the zone, so a record of one zone is never taken for another's.
- `writer` is the fingerprint of the key that signed the body; `signature` is over every line
  before it, byte for byte.

A record is stored as a self-verifying object under the domain `lira/1:name` — the hash of its
whole rendering, signature included — and **its id is that object's hex**. Records therefore
join the zone's published set and **replicate by the existing anti-entropy** with no new
machinery. (The first line is `name-record`, not `binding`: the glossary already uses *binding*
for an environment record.)

## 3. Assignment and intent

**Every zone assigns versions.** Publishing a release by name into a zone assigns it the next
version the algebra dictates relative to the releases *visible from that zone*: its own records
and its ancestors'. The spec's publication rules ↯/a.1.17–20 are read with "published" meaning
**published in a zone**: a required snapshot must be in a lineage published in the target zone
or an ancestor of it (§5).

The steps are those of spec §12.5:

1. choose the release to extend — the module's head, or the head of an older series (below);
2. compute the grade against it (`Grade.between`);
3. derive the version — a patch increments `z`, a minor increments `y`, a major increments `x`;
4. extend the lineage, and re-sign the manifest.

A module's **first release is `1.0.0`**, as the spec says. The existing `Publication.assign`, and
so `lira assign`, gives `0.1.0` and exempts the 0 series from ↯/a.1.20. That is a disagreement
between code and spec; it is recorded here, the named path follows the spec, and `lira assign` is
left alone for now (§12).

**Intent is stated by flags, with a safe default.** The publisher says what kind of release they
mean, and `lira` rejects a file that is not one:

- by default a **patch or a minor** onto the latest release is accepted and a major refused;
- `--major` permits a major;
- `--patch` requires that the API has not changed;
- `--onto <x.y>` extends an older series instead of the latest: a patch onto `1.7.x` when `1.8`
  exists, or (`--onto <x>`) a minor onto major `1` when `2` exists.

An `--onto` that would **fork a major's lineage** — a minor onto `1.3` when `1.4` exists — is
refused: the lineage of a major is one line, and the fork has no number. That is the LTS
question of §12.

**The zone checks; it does not take the publisher's word.** The node receiving a record
grades the release itself against the release of the **latest version below the record's** —
which is the release an honest publisher graded against, whether or not `--onto` was used, so
the node need not be told the intent — and rejects a record whose version or lineage is not what
that gives. A major is accepted at this point: the writer signed for it. A version already bound
is refused, which is how a fork shows itself: extending `1.0` with an addition derives `1.1.0`,
and `1.1.0` is taken.

## 4. Publication as a transaction

Publishing by name is three writes, and only the last one matters:

1. the manifest object and the envelope object are put, as node.md §5 puts any object. They are
   content-addressed, so a repeat is harmless and a failure leaves nothing to undo;
2. the name record is put. **This is the single commit point.** The node accepts it only if the
   writer is authorised and the signature verifies, both objects are already held, the manifest
   agrees with the record and is itself signed by a writer of the zone, the version is the one
   the node derives, the publication rules hold (a dependency's module is looked up as a
   coordinate in the same zone and its ancestors, which is the closure of §5), and `previous` is
   the module's current head.

The last condition is a **compare-and-swap**. Two publishers racing for the same next version
both name the same `previous`; one is accepted and the other is told the head has moved, and
must assign again against it.

**In a zone of several nodes** one node's acceptance is not enough to be authoritative. The
design is a per-module chain in which a record **commits when a majority of the admitted set
signs it**; those signatures are a **certificate** that anyone knowing the admitted set can check
offline. Publications to different modules never contend.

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

Promotion makes a release bound in one zone bound in a wider one. It is a **fast-forward**:

- if the release's lineage **extends the outer zone's head** for its series, the outer zone
  would have assigned the same version. The manifest is carried up **byte for byte** and a new
  name record is signed for the outer zone, by a writer of that zone;
- otherwise someone else has taken that version, or moved the series on, in the meantime. The
  release is **re-assigned** against the outer head: a new manifest, the payload untouched.

**Promotion closure.** A release may enter zone Z only if every snapshot it requires is
published in Z or in an ancestor of Z. This is ↯/a.1.19 with "published" read as in §3, and it
is what stops a public release depending on something only a team can see.

The case this is designed for. Alice publishes a build of `propensive.dev/jiku` into `group`,
where it becomes `1.7.4`. Bob builds against it; his release records Jiku's *snapshot*. Alice
promotes to `public`:

- if `public` still ends at `1.7.3`, her release is `1.7.4` there too, the same file;
- if someone published a different `1.7.4` to `public` first, hers is re-assigned — `1.7.5`,
  say. Its manifest changes. Its payload does not, and neither does anything of Bob's: his
  dependency names a snapshot, which her release still has in its lineage. The `version` hint in
  his manifest is now stale, which is a warning and never an error (spec §12.5).

Neither of them rebuilds anything. Bob can publish to `public` once the snapshot he requires is
in a lineage published there, and not before.

`lira promote <name>[:<version>]` does this from the local zone to the parent, or to the zone
or node named. The wider zone checks a promoted record as it checks any other. Since the
manifest arrives as its first zone signed it, signatures by keys the wider zone does not know
are left alone, and those it does know must verify; what authorises the publication there is the
record's signature, by one of its writers. A release that cannot go as it is is assigned again
under the publisher's intent (`--major`, `--patch`), and the command says so.

## 6. Divergence

A version is **diverged** when an inner zone and a zone outside it bind it to different
releases. An inner zone always assigns against the outer history it can see, so this arises only
when the outer zone binds the same version *afterwards*.

**The most recent binding wins, and the result is flagged.** "Most recent" is decided causally,
not by comparing clocks: the inner record's `base` names the outer head it was assigned against,
and an outer record for the same version that is not at or before that head came later. That
outer binding takes over the name as soon as the inner zone learns of it. The first slice applies
this in its plainest form — an outer zone's record for a version wins over a nearer record
naming a different manifest, since an honest inner zone never assigns a version it can see is
taken — and records `base` as the evidence without yet consulting it. A nearer record naming the
*same* manifest is a promotion seen from inside, and is no divergence. The inner release
stays reachable by hash, is reported as needing re-assignment, and every resolution of the
version says so.

A lockfile holds hashes, so a locked build does not move. An unlocked build that asked for the
version by name gets the outer release, with the warning.

## 7. Signing

Three signatures, with three meanings:

- the **publisher signs the manifest** (spec §15): this module, this version, this lineage, this
  payload. It travels with the file and means the same in every zone;
- a **zone writer signs the name record**: this zone binds this reference to that manifest.
  Releasing a named release to an outer zone always needs a new signature, by a writer of that
  zone, even when the manifest is unchanged;
- **nodes sign the commit certificate** (§4): a majority of this zone holds the record as the
  module's next.

**In an inner zone any writer of the zone may bind any coordinate.** A team trusts its own zone,
and this is what lets it publish a patched build of someone else's library to itself. Records are
signed, so who bound what is always visible.

**At the public zone only**, three rules of [`distribution.md`](distribution.md) apply in
addition: DNS proof that the publisher controls the domain (§2 there); the prior-key rule, that
extending an existing module's lineage needs a key already bound to it (§2, §3); and a
transparency log, here over name records (§4). The public zone holds both the bytes and the
names, so it takes over that document's hosting and directory planes.

## 8. Pins

A pin overrides resolution for one checkout: a line in the project's `local.tel` such as

```text
pin propensive.dev/jiku:1.7.3 <manifest hash, 64 hex digits>
```

says that when `lira` is asked for that version here it serves the release with that hash,
whatever version — if any — the release itself carries, and without asking any zone. A public
release is then simply that version resolving with the pin removed. `lira resolve` and
`lira fetch` read `local.tel` in the working directory and say when a pin answered.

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
for a reason: RaTEL version 1 has no crash-safe in-place updates — an interrupted session leaves
the file dirty, with no recovery (tel repository, `spec/ratel.md` §1). A node that finds its
index dirty discards it and rebuilds from the records. There is also no RaTEL implementation in
Soundness 0.80.0 yet, so the first slice keeps one small file per module,
`coord/<name>/@chain` under the store, listing the ids of the zone's chain in order. It is
checked against the records on every read and rebuilt from them in the same way.

## 10. Commands and routes

**Built:**

- `lira publish <file> <name> [--zone local|<alias>] [--to <url>] [--writer <key-file>]
  [--major] [--patch] [--onto <x>|<x.y>]` — gather the module's records visible from the target
  zone, assign, check the intent, sign the manifest, put the two objects and then the record;
  print the reference, the record's id and the manifest's key. Without a name, `publish` is as
  node.md §8 has it. The zone is `local` by default; `--zone <alias>` is the parent under the
  alias its `parent` line gives it; `--to` names any node by URL.
- `lira resolve <name>[:<version>] [--zone …] [--from <url>]` — print the name record a
  reference resolves to (the latest version if none is given), with a warning if it displaced a
  nearer one.
- `lira fetch <name>[:<version>] [--zone …] [--from <url>] [--out <file>]` — resolve, fetch the
  release, check it against the record, and keep it in the store. An argument that is an object
  key or a bare hash is still fetched as an object.
- an optional third word on the `parent` line of `node.tel`: the parent zone's alias.
- `lira promote <name>[:<version>] [--zone <alias>] [--to <url>] [--writer <key-file>]` —
  promotion, §5.
- pins in `local.tel`, §8.
- **the `local` zone is worked on in process**, with no server: the store, the machine's key
  (generated on first use, and a writer of its own zone by definition), and `node.tel` if there
  is one for its parent.

| Method | Path                    | Answer                                                           |
| ------ | ----------------------- | ---------------------------------------------------------------- |
| `PUT`  | `/lira/v1/names/<name>` | 201 bound (200 if it already was); 409 the head has moved, with the head; 403 not a writer; 400 the record is malformed, its objects are not held, or the zone derives another version; 503 a majority of the zone did not answer |
| `GET`  | `/lira/v1/names/<name>` | the zone's chain for the name, then each ancestor's as its parent reports them, each behind a `chain <zone-id>` line; always 200 |

| `POST` | `/lira/v1/names-prepare/<name>` | a member's ballot for the slot after a head: 200 promised, with any record already accepted; 409 the head has moved, or a higher ballot is promised |
| `POST` | `/lira/v1/names-accept/<name>` | a member's proposal, ballot and record: 200 this node's vote; otherwise as a `PUT` would refuse it |
| `POST` | `/lira/v1/names-commit/<name>` | a certificate and its record: 200 committed; 403 the certificate shows no majority |

The three `POST`s are peer-authenticated, as replication is (node.md §4). The name is the whole coordinate, slashes and all. A client checks what it is given: the
manifest and envelope bytes against the record's keys, and that the release they make is the one
the record describes. Beyond that, in the slice, it trusts its parent's answer about an ancestor
zone's records (§12). Ancestors' records are relayed, not cached, so a name published outside is
not resolvable offline.

In code: `Names` (records, views, assignment, the zone's check, the chain in a store),
`Publishing` (a named publication end to end), `ZoneNode.bind` (the commit point).

**Still to come:** the public zone's DNS rules and transparency log (§7); the RaTEL index (§9);
a client's own check of a certificate (§12).

## 11. Decisions recorded

Kept here so they are not relitigated by accident; the section that explains each is in
brackets. Choices marked † were the non-recommended option, chosen deliberately. Jon has said he
intends to revisit these once something is working — his note is under decision 10 — so this log
is the record of where the design stands, not a claim that it is settled.

1. Every zone assigns versions, relative to the releases visible from it; "published" in
   ↯/a.1.17–20 means published in a zone (§3).
2. Promotion is a fast-forward: an unchanged manifest and a new record when the lineage extends
   the outer head, re-assignment with the payload untouched otherwise (§5).
3. Name records form a per-module hash chain, committed by a majority of the admitted set whose
   signatures are a certificate checkable offline (§2, §4).
4. The signed records are the truth; RaTEL is a rebuildable index over them (§9).
5. The outermost zone replaces the index of distribution.md: it holds bytes and names, and DNS
   namespace proof, the prior-key rule and a transparency log apply there only (§7).
6. Zones are named `local`, an operator-chosen alias such as `group`, and `public`. `universe`
   keeps its spec meaning and `world` is dropped (§1).
7. Any writer of an inner zone may bind any coordinate in it (§7).
8. † A diverged version resolves to the most recent binding, flagged; decided causally through
   `base`, not by clocks (§6). Jon's note: "Perhaps "most recent wins" would be better?"
9. Intent is stated by flags with a safe default: patch or minor onto the latest release;
   `--major`, `--patch`, `--onto <x.y>` (§3).
10. The deliverable is this document, then a first slice. Jon's note: "Let's build something.
    But I am open to reviewing many of the design decisions. I feel like it's not obvious my
    choices are the right ones, so I plan to iterate on the design once something is working."

## 12. Open questions

- **LTS and branch streams.** A lineage is the distinct snapshots of one major series, in one
  line, and the minor number is the count of minor steps in it (↯/a.1.20). A minor onto `1.3`
  when `1.4` exists is a second line out of the same point: it cannot be `1.4.0`, which is taken,
  and no other number projects from its lineage. A long-term-support stream that keeps taking
  changes — even major ones, but different major ones — needs a way to name such a branch in a
  version. This needs careful thought and nothing here decides it; until then the fork is
  refused (§3).
- **An ancestor zone's authority.** A node checks certificates against its own zone's admitted
  set. A client does not yet check an ancestor zone's: it checks a release against its record
  and otherwise trusts its parent. To do more it must learn that zone's admitted set and be able
  to verify it, and an admission record names its operator only by fingerprint; certificates are
  not yet on the wire to clients either (§10).
- **Pins.** Whether a pin may name a release the store does not hold, whether a bare name
  should honour a pin, and a user-global `local.tel` beside the project's (§8).
- **Publishing several modules at once.** Modules released together need each other's snapshots
  published, in order, and a per-module chain gives no transaction across modules
  (gaps.md §5 question 4).
- **`1.0.0` or `0.1.0`.** The spec begins at `1.0.0` and admits no 0 series; `Publication.assign`
  begins at `0.1.0` and exempts it (§3). One of them should change.
- **A version baked into a binary.** A build that writes its own version into its payload defeats
  re-assignment: the number in the binary is then wrong after promotion. Whether such a program
  should read its version from the manifest at run time instead is undecided.
- **What is still loose.** A release may be bound under its module name alone or under that
  name in a domain, and nothing yet says which domain is whose outside the public zone's rules;
  a machine with no admission records has a `local` zone with no id, so its records name no
  zone; publishing into `local` in process while `lira serve` runs on the same store is not
  coordinated; and a node rebuilds a chain's index by reading every record it holds.

[fury]: https://github.com/propensive/fury/blob/main/doc/fury.md
