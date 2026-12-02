                                                                                                  /*
┏━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━┓
┃                                                                                                  ┃
┃                                 ╭───╮╭───╮                                                       ┃
┃                                 │   ││   │                                                       ┃
┃                                 │   │╰───╯                                                       ┃
┃                                 │   │╭───╮╭───╮╌────╮╭─────────╮                                 ┃
┃                                 │   ││   ││   ╭──╮  ││   ╭─╮   │                                 ┃
┃                                 │   ││   ││   │  ╰──╯│   │ │   │                                 ┃
┃                                 │   ││   ││   │      │   │ │   │                                 ┃
┃                                 │   ││   ││   │      │   ╰─╯   │                                 ┃
┃                                 ╰───╯╰───╯╰───╯      ╰─────╌╰──╯                                 ┃
┃                                                                                                  ┃
┃    LIRA, version 0.1.0.                                                                          ┃
┃    © Copyright 2026 Jon Pretty, Propensive OÜ.                                                   ┃
┃                                                                                                  ┃
┃    The primary distribution site is:                                                             ┃
┃                                                                                                  ┃
┃        https://lira.nexus/                                                                       ┃
┃                                                                                                  ┃
┃    Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file     ┃
┃    except in compliance with the License. You may obtain a copy of the License at                ┃
┃                                                                                                  ┃
┃        https://www.apache.org/licenses/LICENSE-2.0                                               ┃
┃                                                                                                  ┃
┃    Unless required by applicable law or agreed to in writing,  software distributed under the    ┃
┃    License is distributed on an "AS IS" BASIS,  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,    ┃
┃    either express or implied. See the License for the specific language governing permissions    ┃
┃    and limitations under the License.                                                            ┃
┃                                                                                                  ┃
┗━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━┛
                                                                                                  */
package lira

import soundness.*

import alphabets.hexLowerCase
import dysasymptotics.linearAccess
import dysasymptotics.linearSize
import filesystemBackends.javaBaseFilesystem
import filesystemOptions.createParents
import filesystemOptions.deleteRecursively
import filesystemOptions.moveAtomically
import filesystemOptions.overwritePreexisting
import filesystemOptions.preserveSymlinks
import logging.silentLogging

// A named publication, end to end (design/naming.md §4, §5), and its reverse. The zone's visible
// releases decide what a release is graded against, the algebra decides its version, the writer
// signs the manifest that carries it, the release's two objects are put, and the name record —
// put last — is what makes it published. A zone is either this machine's own, worked on in
// process as a `ZoneNode` that is not serving, or a node spoken to over HTTP.
object Publishing:
  private def blobsOf(release: Lira): List[Data] raises Lira.Error =
    val stream = Lira.Payload.decompress
      (release.compressed, release.manifest.payload.length, release.manifest.payload.hash)

    BlobStream.read(stream).blobs.map(_.data)

  // An assigned manifest signed by the writer, as a file again. Signatures the development
  // release carried were over a manifest without this version, so they do not survive.
  def signedFile(release: Lira, manifest: Lira.Manifest, writer: NodeKey)
  :   Data raises Lira.Error =

    val signed = ManifestSigning.sign
      (manifest.copy(signature = List()), writer.fingerprint, NodeKey.algorithm, NodeKey.scheme,
       writer.privateKey, writer.publicKey)

    Lira.assemble(signed, blobsOf(release))

  def record(name: Text, view: Names.View, assigned: Lira, head: Text, writer: NodeKey)
  :   Names.Record =

    val version = assigned.manifest.version.or(Names.first)
    val snapshot = assigned.manifest.lineage.last.let(Names.hex(_)).or(t"")
    val envelope = ObjectKey.of(ObjectKey.Domain.PayloadBytes, assigned.compressed).hex
    val own = view.chains.head

    Names.Record.make(name, version, snapshot, head, Names.hex(assigned.manifest.payload.hash),
        envelope, own.let(_.head).let(_.id), view.outerHead.let(_.id), own.let(_.zone), now().long,
        writer)

  private def refused(what: Text, reply: Optional[PeerClient.Reply], endpoint: Text)
  :   Unit raises NodeError =

    reply.lay(abort(NodeError(t"no answer from $endpoint"))): reply =>
      if !reply.ok && reply.status != 503
      then abort(NodeError(t"$endpoint refused $what (${reply.status}): ${reply.text.trim}"))

  // Into this machine's own zone; the node's key signs.
  def local(node: ZoneNode, release: Lira, name: Text, intent: Names.Intent)
  :   Names.Record raises Io.Error raises StoreError raises Lira.Error raises NodeError =

    val view = node.view(name)

    val previous: Optional[Lira] = view.base(intent.onto).let: record =>
      node.release(record).lest(NodeError(t"${record.reference} cannot be read"))

    val manifest = Names.assign(release, view, intent, previous)
    val bytes = signedFile(release, manifest, node.identity)
    val ingested = node.store.ingest(bytes)
    val assigned = Lira.read(bytes)
    val made = record(name, view, assigned, ingested.manifestHex, node.identity)
    node.publish(made.manifestKey, node.store.fetch(Store.Tier.Manifest, ingested.manifestHex))
    node.publish(made.envelopeKey, assigned.compressed)
    val outcome = node.bind(made)

    if outcome.status != Http.Created && outcome.status != Http.Ok
    then abort(NodeError(t"the local zone refused the name: ${outcome.body.utf8.trim}"))

    made

  // Into a node's zone, as one of its writers. The release is kept in the local store as well.
  def remote
    ( store: Store, endpoint: Text, writer: NodeKey, release: Lira, name: Text, intent: Names.Intent )
  :   Names.Record raises Io.Error raises StoreError raises Lira.Error raises NodeError =

    val view = PeerClient.view(endpoint, name).lest(NodeError(t"no answer from $endpoint"))

    def held(key: ObjectKey): Optional[Data] =
      store.getObject(key).or(PeerClient.fetch(endpoint, key))

    val previous: Optional[Lira] = view.base(intent.onto).let: record =>
      val lira: Optional[Lira] = held(record.manifestKey).let: head =>
        held(record.envelopeKey).let { envelope => Lira.read(Names.file(head, envelope)) }

      lira.lest(NodeError(t"${record.reference} cannot be read from $endpoint"))

    val manifest = Names.assign(release, view, intent, previous)
    val bytes = signedFile(release, manifest, writer)
    val ingested = store.ingest(bytes)
    val assigned = Lira.read(bytes)
    val made = record(name, view, assigned, ingested.manifestHex, writer)
    val head = store.fetch(Store.Tier.Manifest, ingested.manifestHex)
    refused(t"the manifest", PeerClient.publish(endpoint, writer, made.manifestKey, head), endpoint)

    refused
      (t"the payload", PeerClient.publish(endpoint, writer, made.envelopeKey, assigned.compressed),
       endpoint)

    PeerClient.bind(endpoint, made).lay(abort(NodeError(t"no answer from $endpoint"))): reply =>
      if reply.status == 409
      then abort(NodeError(t"$name gained a release at $endpoint meanwhile; publish again"))
      else if !reply.ok
      then abort(NodeError(t"$endpoint refused the name (${reply.status}): ${reply.text.trim}"))

    made

  // The release a record names, as a file: its two objects, joined, read, and compared with the
  // record. Whoever supplied the record and the bytes is trusted for neither.
  def file(record: Names.Record, head: Optional[Data], envelope: Optional[Data])
  :   Data raises Lira.Error raises NodeError =

    val bytes = Names.file
      ( head.lest(NodeError(t"the manifest of ${record.reference} was not found")),
        envelope.lest(NodeError(t"the payload of ${record.reference} was not found")) )

    if !record.describes(Lira.read(bytes))
    then abort(NodeError(t"the release found is not the one the record for ${record.reference} names"))

    bytes
