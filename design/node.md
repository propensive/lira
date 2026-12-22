# The `lira` Node: a Replicated, Append-Only Filestore

How `lira serve` makes the content-addressed store of [`tool.md`](tool.md) §2 a network service:
a **zone** of nodes that converge on one published set, serve any object by hash, accept
publications from authorised writers, and look upward to a parent zone for what they lack.
This is the *host* role of tool.md §6 built out; the directory, mirror and witness roles, and
the naming/resolution layer above the filestore, are untouched here and are designed to be
additive to it. Naming is designed in [`naming.md`](naming.md).

The base layer is deliberately the easiest thing there is to replicate. A zone's state is a
grow-only set of self-verifying objects: merge is union, two sides of a partition reconcile by
each pulling what the other has, and no ordering machinery is needed. The one piece of state
with real conflict semantics — who belongs to the zone — is a two-phase set signed by the
zone's key (§4). Everything else is a consequence.

## 1. Zones

A zone is a set of admitted nodes sharing one published set. Zones form a shallow hierarchy
through `parent` links (§7): a user's per-computer instance below an organisation's or a home
network's cluster, below the public cluster. **One model all the way down**: a per-computer
instance is a one-node zone (its own key, quorum one, a parent); a home cluster is the same
zone with more machines admitted; the public cluster is a zone with no parent. Nothing is
special-cased as "local".

Objects are zone-agnostic — the same hash is the same object everywhere — so publishing *into* a
zone decides only where the bytes are replicated and visible. A later publication upward (an
object re-`PUT` into the parent zone by a writer for it) is the same operation at the next
level; how streams in different zones relate belongs to naming (naming.md §5, §6).

## 2. Objects and keys

Every object on the wire is named by a **self-verifying key**, `<domain>:<hex>`, where the hex
is the lowercase BLAKE3 digest of the bytes under the spec's domain-separated scheme (spec
§7.1): `BLAKE3(utf8(domain) ++ 0x00 ++ bytes)`. A node holding nothing but bytes and a key can
check one against the other, which is what makes a node trusted for nothing. The domains are:

| Domain                  | Store tier       | Bytes                                   |
| ----------------------- | ---------------- | --------------------------------------- |
| `lira/1:manifest-bytes` | `manifest/`      | the head of a `.lira` file (tool.md §2.2) |
| `lira/1:payload-bytes`  | `payload-bytes/` | the compressed payload envelope, whole  |
| `lira/1:blob`           | `blob/`          | one decompressed blob                   |
| `lira/1:derivative`     | `derivative/`    | a canonical derivative artifact         |
| `lira/1:name`           | `name/`          | a name record (naming.md §2)            |
| `lira/1:name-certificate` | `certificate/` | a majority's votes for a name record (naming.md §4) |

`payload.hash` (spec §8.4) is over the *decompressed* stream and needs a manifest to verify, so
it is not a wire key. The envelope therefore carries a second name, `lira/1:payload-bytes`, and
the store keeps it under both: `payload/<payload.hash>` for the local tool and
`payload-bytes/<envelope hash>` for the network, one hard link where the filesystem allows. The
link from `payload.hash` to envelope hash is a naming-layer concern: a name record carries both
(naming.md §2).

On the wire the object route carries the domain, slashes and all:
`/lira/v1/objects/lira/1:blob/<hex>`.

## 3. The set commitment

A zone's published set is committed as a **hash-prefix Merkle trie**, fan-out 16 — the third
Merkle structure of tool.md principle 5, refining its "tree over the sorted hashes":

- the leaf of a key is `BLAKE3("lira/1:set-leaf" ++ 0x00 ++ utf8(key))`;
- a key's position is given by the successive hex digits of its *leaf hash*, so keys are
  uniformly spread and the trie is balanced without rebalancing;
- a subtree holding exactly one key *is* that leaf; one holding more is a branch whose hash is
  `BLAKE3("lira/1:set-node" ++ 0x00 ++ sixteen 32-byte child hashes)`, an absent child
  contributing zeros; the empty set's root is thirty-two zero bytes.

The shape depends only on the set, so two nodes holding the same keys compute the same root in
whatever order they learned them; an insert copies one path (O(depth), ~log₁₆ n); and finding
the difference between two sets is a descent that enters only the children whose hashes differ.
A balanced tree over a sorted list would have shifted O(n) of its nodes on every insert, which
is why the trie replaces it.

**The trie covers the zone's published set, not everything a node holds.** An object obtained
from the parent zone (§7) is cached, LRU-evictable, and never replicated to peers; a published
object is never evicted. The trie is persisted under the store as a cache of itself —
`set/root`, branches content-addressed under `set/nodes/`, leaves (as key text) under
`set/leaves/` — and the leaves are the record of what the zone published: a rebuild reads them,
never the tiers.

## 4. Identity, admission and authority

Three kinds of ML-DSA-65 key, all fingerprinted by `lira/1:key` (spec §15.3) and written as hex:

- a **node key**, generated on first `serve`, identifying a member of a zone;
- the **zone's key**, whose public half is named in node configuration and which signs
  admission records. It is the zone's root: nothing a node holds can stand in for it, so its
  private half is needed only to admit or retire a node and can be kept offline;
- **writer keys**, named in node configuration, which may publish into the zone. A writer need
  not be a node: a CI job holds a writer key and publishes into the zone it shares with its
  user, without stable identity or uptime.

The **admitted set** is a two-phase set of records signed by the zone's key, `admit` (node
fingerprint, public key) and `retire` (fingerprint), each the exact bytes of a keyword-led body
and identified by the `lira/1:admission` hash of those bytes. Its members are the admitted
nodes not since retired; a retired node may be re-admitted by a later record. The **zone's
identity is the fingerprint of its key**, which every record names — so a zone is
self-certifying, needs no registry, and records of one zone never merge into another. It is
also the one thing anyone outside the zone needs in order to trust it: the key vouches for the
nodes, and the nodes for what the zone accepts. Nodes accept only records their configured zone
key signed.

**A zone that names no key is its one node's own**: that node's key is the zone's, its
fingerprint is the zone's identity, and nobody is admitted. This is every machine's `local`
zone, and the simplest zone anyone can serve.

The admitted set is the **quorum denominator** (§5). Gossip (§6) carries endpoints and liveness,
never authority: adding a machine is `lira node admit`, and nothing a peer says can change the
majority.

Requests prove their origin two ways. A **writer** signs the key text of the object it puts
(`Lira-Writer`, `Lira-Writer-Signature`); a replay only re-stores content-addressed bytes, so
the signature need cover nothing more. A **peer** signs the method, path, time and body hash of
a replication or gossip request (`Lira-Node`, `Lira-Time`, `Lira-Signature`), accepted from a
member within a five-minute window. Reads are open.

## 5. The HTTP surface

Operations stay abstract (tool.md §7); HTTP is the first transport for all of them, and a
framed-channel transport can be added beside it. Structured bodies are keyword-led lines —
valid TEL text, rendered and read by hand for now — and objects and trie nodes travel as raw
bytes, verified by recomputation.

| Method | Path                           | Answer                                                             |
| ------ | ------------------------------ | ------------------------------------------------------------------ |
| `GET`  | `/lira/v1/node`                | fingerprint, public key, zone, root, time, advertised endpoints    |
| `GET`/`HEAD` | `/lira/v1/objects/<key>` | 200 the bytes; 404 not held (after the parent, §7); 400 bad key    |
| `PUT`  | `/lira/v1/objects/<key>`       | 201 created / 200 held, with a receipt; 400 bytes do not hash to key; 401 no writer headers; 403 not a writer or bad signature; 413 over `max-object`; **503 quorum not reached** (receipt; object kept) |
| `PUT`  | `/lira/v1/replicate/<key>`     | a member's push: peer-authenticated, writer re-verified, never fans out |
| `GET`  | `/lira/v1/set/root`            | the trie root, hex                                                 |
| `GET`  | `/lira/v1/set/nodes/<hex>`     | a branch (512 bytes of child hashes) or a leaf (its key text), verified by hashing |
| `POST` | `/lira/v1/set/leaves`          | the keys under the subtree hashes posted, capped, for collapsing small subtrees in one round trip |
| `POST` | `/lira/v1/gossip`              | peer-authenticated push-pull of §6                                 |
| `GET`  | `/lira/v1/admission`           | the admitted set's records                                         |
| `GET`/`PUT` | `/lira/v1/names/<name>`   | a name's chains, and binding a name record (naming.md §10)         |

**The quorum put.** The receiving node verifies the writer and the bytes, publishes locally,
pushes to every other member whose endpoint it knows, in parallel, and counts
acknowledgements until `put-timeout`. With ⌊n/2⌋+1 of the admitted set holding the object the
client gets 201 (or 200 if it was already held) and a receipt naming who stored it; otherwise
503 with the same receipt. The object is kept either way: anti-entropy will spread it, and a
client holding the bytes can simply put again.

## 6. Gossip and anti-entropy

**Membership is static seeds plus gossip.** A node's configuration names seed endpoints; every
`gossip-interval` it exchanges a push-pull message with one known endpoint (seeds until peers
are known): its fingerprint, root, zone and advertised endpoints, every peer it knows with when
it last heard from them, and its admission records. The receiver merges — endpoints by union,
`seen` by maximum, admission by verified union — and answers in kind. A peer heard from within
three intervals is live; liveness only chooses sync targets and skips dead endpoints quickly.

**Anti-entropy** runs against every live member every `sync-interval`, and at once whenever
gossip reports a root unlike ours: compare roots; descend only into children whose hashes
differ; take each missing leaf's key; fetch the object; verify it by recomputation; publish it.
A node never deletes, so every node's published set converges on the zone's union — including
after a partition, where each side simply pulls what the other gained.

## 7. Delegation to the parent zone

Configuration may name one `parent <url> <zone-id>`. A `GET` the node cannot answer locally is
asked of the parent; a hit is verified, **cached** (never published, §3) and served. Since the
parent does the same with its own parent, the chain resolves recursively. Peers within a zone
are never consulted on a miss: replication converges on its own, and a miss there is a 404.
Publishing upward — putting an object into the parent zone with a writer key for it — is
`lira publish` (§8), which targets the parent by default; republishing what a child zone already
holds, as a set, is still to come.

## 8. Configuration, commands and process

`~/.config/lira/node.tel` (or `--config <file>`) has one role: this machine as a LIRA node.

```text
lira-node 1
listen 0.0.0.0 7471
advertise https://a.example:7471
key node.key
seed https://b.example:7471
zone keys/zone.pub
writer keys/ci.pub
parent https://public.example:7471 <zone-id> public
put-timeout 10s   gossip-interval 15s   sync-interval 60s   max-object 268435456
```

Paths resolve against the file's directory; the admitted set lives beside it as `admission.tel`.

- `lira serve [--config <file>]` — run as a node, foreground; generates the node key on first
  use and, where the configuration names a zone key, refuses to start until that key has
  admitted it.
- `lira sync <url> [--config <file>]` — one-shot anti-entropy into the local store.
- `lira node admit <public-key-file> --zone-key <key-file>` / `lira node retire <fingerprint>
  --zone-key <key-file>` / `lira node ls` — the admitted set. The key must be the one the
  configuration's `zone` line names.
- `lira key gen <file>` — a key pair (`<file>`, `<file>.pub`) for a node, a zone or a writer.
- `lira publish <file> [--to <url>] [--writer <key-file>]` — put a file into a node's zone as one
  `lira/1:blob` object and print its key. The node defaults to the configured parent and the
  writer key to the node's own, which the receiving node must name as a `writer`. A 503 (§5) is
  reported as a failure, with the key, since the node keeps the object.
- `lira fetch <key> [--from <url>] [--out <file>]` — get one object by key, or by a blob's bare
  hash, from the local store or else from a node (the parent by default); verify it, keep it in
  the store, and write it to `--out` or print its store path.

A published file is only bytes under a hash: a `.lira` file is not decomposed into its manifest,
envelope and blobs, and nothing records a name for it. Both belong to the naming layer:
`lira publish <file> <name>` does both (naming.md §10).

`lira serve` runs inside the Ethereal daemon today and stops on the forwarded signal; because
`lira quit` would also stop it, a plain entry point without Ethereal is the intended shape for
systemd and launchd (tool.md §8), and is still to be added.

## 9. Decisions recorded

Kept here so they are not relitigated; the section that explains each is in brackets. Choices
marked † were the non-recommended option, chosen deliberately.

1. Wire keys are uniform and self-verifying, `<domain>:<hex>`; the envelope gets the companion
   domain `lira/1:payload-bytes`; the `payload.hash` ↔ envelope link is naming's (§2).
2. Full replication within a zone: every node converges on the union (§6).
3. † A put is acknowledged only on a majority of the admitted set; otherwise it fails with 503
   and the object is kept for anti-entropy (§5).
4. Writes are authorised by allowlisted ML-DSA writer keys signing the key text; reads are
   open; peers sign their requests with node keys (§4).
5. † Membership is static seeds plus gossip; resolved with: the admitted set is the quorum
   denominator and gossip carries endpoints and liveness only (§4, §6).
6. HTTP is the first transport for everything, operations kept abstract (§5).
7. Nodes reuse `lira.Store`; published content is never evicted; delegated content may be (§3).
8. The set commitment is a hash-prefix Merkle trie, fan-out 16, under `lira/1:set-leaf` and
   `lira/1:set-node` (§3).
9. A miss among peers is a 404 — no lateral fetch-through (§7).
10. This document, with this log, is the record; tool.md points here.
11. The trie covers the zone's published set only (§3).
12. One model all the way down: a per-computer instance is a one-node zone (§1).
13. A zone's identity is the fingerprint of its key, which signs the admitted set; a zone
    naming no key is its one node's own (§4; naming.md decision 17). This supersedes operator
    keys and the genesis record's id.
14. Delegation to the parent is a cached read path; upward publishing is `lira publish`, one
    object at a time (§7, §8). Publishing and promoting a *named* release is naming.md's (§4, §5
    there).

## 10. Open questions

- Structured bodies as BinTEL under a `lira-node` schema, replacing the hand-rendered TEL text.
- TLS between nodes: certificates bound to node keys (a self-signed certificate whose
  fingerprint the node signs, pinned by clients), as Fury's `fury.md` §8 intends for the swarm.
- The plain entry point for `serve` outside Ethereal (§8).
- The `listen` address: the listener currently binds all interfaces when not loopback.
- Upward publishing of a set. What the naming layer records about an object's zone is answered
  by the name record's `zone` field (naming.md §2); promotion is designed there (§5) and not
  yet built.
