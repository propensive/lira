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
// releases decide what a release is graded against, the algebra decides its grade, the release's
// two objects are put exactly as they were built, and the release record — signed by the writer
// and put last — is what makes it published. Nothing is written into the release. A zone is
// either this machine's own, worked on in process as a `ZoneNode` that is not serving, or a node
// spoken to over HTTP.
object Publishing:
  // The record for a release graded as `derivation` against `predecessor`. Its `previous` is the
  // head of the zone's own chain for the stream; its `base` is the record it was graded against,
  // when that is not the same one.
  def record
    ( name:        Text,
      view:        Names.View,
      release:     Lira,
      manifest:    Text,
      stream:      Text,
      derivation:  Names.Derivation,
      predecessor: Optional[Names.Record],
      writer:      NodeKey )
  :   Names.Record =

    val envelope = ObjectKey.of(ObjectKey.Domain.PayloadBytes, release.compressed).hex
    val previous: Optional[Text] = view.own(stream).let(_.head).let(_.id)

    val base: Optional[Text] = predecessor.let: predecessor =>
      if previous.let(_ == predecessor.id).or(false) then Unset else predecessor.id

    Names.Record.make(name, stream, derivation.api, manifest, Names.hex(release.manifest.payload.hash),
        envelope, derivation.grade, derivation.satisfies, previous, base, view.zone, now().long, writer)

  private def refused(what: Text, reply: Optional[PeerClient.Reply], endpoint: Text)
  :   Unit raises NodeError =

    reply.lay(abort(NodeError(t"no answer from $endpoint"))): reply =>
      if !reply.ok && reply.status != 503
      then abort(NodeError(t"$endpoint refused $what (${reply.status}): ${reply.text.trim}"))

  // A release's record for a zone, as that zone's view has it: graded against `previous`, the
  // record of `Names.predecessor` there and its release. A release the zone's own chain already
  // has is not released twice.
  private def prepare
    ( store:    Store,
      bytes:    Data,
      name:     Text,
      view:     Names.View,
      intent:   Names.Intent,
      writer:   NodeKey,
      previous: Optional[(Names.Record, Lira)],
      where:    Text )
  :   (Names.Record, Data, Lira) raises Io.Error raises StoreError raises Lira.Error raises NodeError =

    val release = Lira.read(bytes)
    val predecessor: Optional[Names.Record] = previous.let(_(0))
    val derivation = Names.assign(name, release, intent, previous)
    val ingested = store.ingest(bytes)

    if view.own(intent.stream).let(_.records.exists(_.manifest == ingested.manifestHex)).or(false)
    then abort(NodeError(t"this release is already in $name:${intent.stream}$where"))

    val made = record(name, view, release, ingested.manifestHex, intent.stream, derivation, predecessor, writer)
    (made, store.fetch(Store.Tier.Manifest, ingested.manifestHex), release)

  // Into this machine's own zone; the node's key signs the record.
  def local(node: ZoneNode, bytes: Data, name: Text, intent: Names.Intent)
  :   Names.Record raises Io.Error raises StoreError raises Lira.Error raises NodeError =

    val view = node.view(name)

    val previous: Optional[(Names.Record, Lira)] = Names.predecessor(view, intent).let: record =>
      (record, node.release(record).lest(NodeError(t"${record.reference} cannot be read")))

    val (made, head, release) = prepare(node.store, bytes, name, view, intent, node.identity, previous, t"")

    node.publish(made.manifestKey, head)
    node.publish(made.envelopeKey, release.compressed)
    val outcome = node.bind(made)

    if outcome.status != Http.Created && outcome.status != Http.Ok
    then abort(NodeError(t"the local zone refused the name: ${outcome.body.utf8.trim}"))

    made

  // Into a node's zone, as one of its writers. The release is kept in the local store as well.
  def remote(store: Store, endpoint: Text, writer: NodeKey, bytes: Data, name: Text, intent: Names.Intent)
  :   Names.Record raises Io.Error raises StoreError raises Lira.Error raises NodeError =

    val view = PeerClient.view(endpoint, name).lest(NodeError(t"no answer from $endpoint"))

    def held(key: ObjectKey): Optional[Data] =
      safely[Io.Error | StoreError](store.getObject(key)).or(PeerClient.fetch(endpoint, key))

    def read(record: Names.Record): Optional[Lira] =
      held(record.manifestKey).let: head =>
        held(record.envelopeKey).let { envelope => safely[Lira.Error](Lira.read(Names.file(head, envelope))) }

    val previous: Optional[(Names.Record, Lira)] = Names.predecessor(view, intent).let: record =>
      (record, read(record).lest(NodeError(t"${record.reference} cannot be read from $endpoint")))

    val (made, head, release) = prepare(store, bytes, name, view, intent, writer, previous, t" at $endpoint")
    deliver(endpoint, writer, made, head, release.compressed)
    made

  // The release's two objects, then the record: the commit point (design/naming.md §4).
  private def deliver(endpoint: Text, writer: NodeKey, made: Names.Record, head: Data, envelope: Data)
  :   Unit raises NodeError =

    refused(t"the manifest", PeerClient.publish(endpoint, writer, made.manifestKey, head), endpoint)
    refused(t"the payload", PeerClient.publish(endpoint, writer, made.envelopeKey, envelope), endpoint)

    PeerClient.bind(endpoint, made).lay(abort(NodeError(t"no answer from $endpoint"))): reply =>
      if reply.status == 409
      then abort(NodeError(t"${made.streamReference} gained a release at $endpoint meanwhile; publish again"))
      else if reply.status == 503
      then abort(NodeError(t"a majority of the zone at $endpoint did not answer; publish again"))
      else if !reply.ok
      then abort(NodeError(t"$endpoint refused the name (${reply.status}): ${reply.text.trim}"))

  // Promotion (design/naming.md §5): a release of one zone is released in a wider one. The file
  // goes as it is, byte for byte, and the wider zone gets a record of its own, signed by one of
  // its writers and graded against the head of the stream there. A release the wider zone's
  // stream already has is left as it is, and its record there is the answer.
  def promote
    ( store:    Store,
      endpoint: Text,
      writer:   NodeKey,
      record:   Names.Record,
      head:     Data,
      envelope: Data,
      intent:   Names.Intent )
  :   Names.Record raises Io.Error raises StoreError raises Lira.Error raises NodeError =

    val bytes = file(record, head, envelope)
    val view = PeerClient.view(endpoint, record.name).lest(NodeError(t"no answer from $endpoint"))
    val there: Optional[Names.Record] = view.own(record.stream).let(_.records.seek(_.manifest == record.manifest))

    there.or(remote(store, endpoint, writer, bytes, record.name, intent.copy(stream = record.stream)))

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

  // The release a pin names, as a file. A pin is satisfied from the store alone: it stands for
  // something this checkout already has, a build not yet published anywhere.
  def pinned(store: Store, pin: Names.Pin): Data raises Io.Error raises StoreError raises NodeError =
    val key = ObjectKey(ObjectKey.Domain.ManifestBytes, pin.manifest)
    val absent: Text = t"${pin.reference} is pinned to ${pin.manifest}, which is not in the store"
    val head = store.getObject(key).lest(NodeError(absent))
    val manifest = store.decodeHead(head).lest(NodeError(t"${pin.manifest} is not a manifest"))

    if !Names.names(pin.name, manifest.module)
    then abort(NodeError(t"${pin.reference} is pinned to a release of ${manifest.module}"))

    val payload = store.objectPath(Store.Tier.Payload, Names.hex(manifest.payload.hash))
    if !payload.existent() then abort(NodeError(absent))
    Names.file(head, payload.read[Data])

