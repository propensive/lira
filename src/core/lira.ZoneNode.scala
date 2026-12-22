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

import java.util.concurrent as juc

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

// A node of a zone (design/node.md): the store's network face. Objects are published into the
// zone by quorum `PUT`, replicated to every member by push and by anti-entropy over the set
// trie, served by hash to anyone, and — on a miss — looked for in the parent zone and cached.
// Every message is keyword-led lines (§4); the route table is §5.
object ZoneNode:
  val prefix: Text = t"/lira/v1"

  case class Peer(fingerprint: Text, endpoints: List[Text], seen: Long, root: Optional[Text])

  case class Receipt(key: ObjectKey, stored: List[Text], quorum: Int, members: Int):
    def render: Text =
      t"key ${key.text}\nquorum $quorum\nmembers $members\n" +
      stored.map { node => t"stored $node\n" }.join

  object Outcome:
    def text(status: Http.Status, text: Text): Outcome = Outcome(status, Lines.bytes(text))

  case class Outcome(status: Http.Status, body: Data, contentType: Text = t"text/plain")

  val plain: Text = t"text/plain"
  val octets: Text = t"application/octet-stream"
  val branchType: Text = t"application/vnd.lira.set-node"
  val leafType: Text = t"application/vnd.lira.set-leaf"

  // The timestamp window within which a signed peer request is accepted.
  val clockSkew: Long = 300000L

  def apply(store: Store, identity: NodeKey, config: NodeConfig, admission: Admission.Set)
  :   ZoneNode raises Io.Error =

    new ZoneNode(store, identity, config, admission, SetTrie.load(store))

  // The object route carries the domain, slashes and all, then the hex:
  // `objects/lira/1:blob/<hex>`.
  def objectPath(key: ObjectKey): Text = t"$prefix/objects/${key.domain.text}/${key.hex}"

  // The name route carries the coordinate, slashes and all: `names/propensive.dev/jiku`.
  def namePath(name: Text): Text = t"$prefix/names/$name"

  // The algorithms a manifest signature may name; ML-DSA-65 is the only one (spec §15.1).
  def signing(algorithm: Text): Optional[gastronomy.Signing] =
    if algorithm == NodeKey.algorithm then NodeKey.scheme else Unset

class ZoneNode
  ( val store:     Store,
    val identity:  NodeKey,
    val config:    NodeConfig,
    admission0:    Admission.Set,
    trie0:         SetTrie ):

  import ZoneNode.*

  private val trieRef = Atomic(trie0)
  private val admissionRef = Atomic(admission0)
  private val peersRef = Atomic(Map[Text, Peer]())
  private val running = Atomic(false)
  private val lock = new Object

  def trie: SetTrie = trieRef()
  def admission: Admission.Set = admissionRef()
  def peers: Map[Text, Peer] = peersRef()
  def zone: Optional[Text] = admission.zone
  def fingerprint: Text = identity.fingerprint

  // ---- Local state -------------------------------------------------------------------------

  // Publishes into the zone: the object lands in the store and its key in the set trie, which is
  // saved after every change (only new nodes are written).
  def publish(key: ObjectKey, data: Data): Boolean raises Io.Error raises StoreError =
    lock.synchronized:
      val fresh = store.putObject(key, data)

      if !trie.contains(key) then
        val next = trie.insert(key)
        next.save(store)
        trieRef() = next

      // A record or a certificate that is new here may extend a chain; whichever index covers
      // it is forgotten, and rebuilt from the records when next read (design/naming.md §9).
      if fresh then key.domain match
        case ObjectKey.Domain.Name =>
          Names.Record.parse(data.utf8).let: record =>
            Names.invalidate(store, admission, record.name, record.stream)

        case ObjectKey.Domain.Certificate =>
          Names.Certificate.parse(data.utf8).let(_.record).let(Names.record(store, _)).let: record =>
            Names.invalidate(store, admission, record.name, record.stream)

        case _ =>
          ()

      fresh

  // Caches without publishing (an object obtained from the parent zone, §7).
  def cache(key: ObjectKey, data: Data): Boolean raises Io.Error raises StoreError =
    lock.synchronized(store.putObject(key, data))

  def admit(records: Admission.Set): Unit =
    lock.synchronized:
      val merged = admission.merge(records).verified(config.zoneKey, fingerprint)
      admissionRef() = merged
      safely(Admission.Set.save(config.admissionFile, merged))

  def learn(peer: Peer): Unit =
    // A zone's peers are few, so the map is copied to change one.
    import dysasymptotics.linearEdit

    lock.synchronized:
      val known = peers.at(peer.fingerprint)
      val endpoints = (known.let(_.endpoints).or(List()) + peer.endpoints).distinct
      val seen = known.let(_.seen).or(0L).max(peer.seen)
      val root = peer.root.or(known.let(_.root))
      peersRef() = peers.define(peer.fingerprint, Peer(peer.fingerprint, endpoints, seen, root))

  def live(peer: Peer): Boolean =
    now().long - peer.seen < 3*config.gossipInterval

  // Endpoints of every other member we know how to reach.
  def memberEndpoints: List[(Text, Text)] =
    val reachable: List[Optional[(Text, Text)]] =
      admission.members.keys.to[List].filter(_ != fingerprint).map: member =>
        peers.at(member).let(_.endpoints.head).let((member, _))

    reachable.compact

  // ---- Reads ---------------------------------------------------------------------------------

  // A local hit, or the parent zone's answer, cached (§7). Peers are never consulted here: within
  // a zone, replication converges on its own.
  def fetch(key: ObjectKey): Optional[Data] raises Io.Error raises StoreError =
    store.getObject(key).or:
      config.parent.let: (url, _) =>
        PeerClient.get(t"$url${objectPath(key)}").let: reply =>
          if reply.ok && key.verify(reply.body) then
            cache(key, reply.body)
            reply.body
          else
            Unset

  // ---- Writes --------------------------------------------------------------------------------

  private def checkWriter(key: ObjectKey, writer: Optional[Text], signature: Optional[Data])
  :   Optional[Outcome] =

    (writer, signature) match
      case (writer: Text, signature: Data) =>
        val stranger: Optional[Outcome] =
          Outcome.text(Http.Forbidden, t"$writer is not a writer for this zone\n")

        config.writers.seek { candidate => NodeKey.fingerprint(candidate) == writer }.lay(stranger):
          publicKey =>
            if NodeKey.verify(Lines.bytes(key.text), signature, publicKey) then Unset
            else Outcome.text(Http.Forbidden, t"the writer signature does not verify\n")

      case _ =>
        Outcome.text(Http.Unauthorized, t"a put needs lira-writer and lira-writer-signature headers\n")

  private def checkObject(key: ObjectKey, data: Data): Optional[Outcome] =
    if data.length > config.maxObject
    then Outcome.text(Http.PayloadTooLarge, t"objects are limited to ${config.maxObject} bytes\n")
    else if !key.verify(data)
    then Outcome.text(Http.BadRequest, t"the bytes do not hash to ${key.text}\n")
    else Unset

  // A user's `PUT` (§5): verified, published locally, pushed to every reachable member in
  // parallel, and acknowledged only once a majority of the admitted set holds it; otherwise 503,
  // with the object kept for anti-entropy to spread (decision 3).
  def put
    ( key:           ObjectKey,
      data:          Data,
      writer:        Optional[Text],
      signature:     Optional[Data],
      writerHeaders: List[Http.Header] )
  :   Outcome raises Io.Error raises StoreError =

    checkWriter(key, writer, signature).or(checkObject(key, data)).or:
      val fresh = publish(key, data)
      val targets = memberEndpoints
      val executor = juc.Executors.newVirtualThreadPerTaskExecutor().nn
      val path = objectPath(key).sub(t"/objects/", t"/replicate/")

      val futures = targets.map: (member, endpoint) =>
        executor.submit[Optional[Text]]: () =>
          val headers = PeerClient.peerHeaders(identity, t"PUT", path, data) + writerHeaders
          PeerClient.put(t"$endpoint$path", headers, data).let(reply => if reply.ok then member else Unset)

        . nn

      val deadline = now().long + config.putTimeout

      val acks: List[Optional[Text]] = futures.map: future =>
        val remaining = (deadline - now().long).max(1L)

        try future.get(remaining, juc.TimeUnit.MILLISECONDS).nn
        catch case _: Exception => Unset

      executor.shutdownNow()

      val stored = fingerprint :: acks.compact
      val receipt = Receipt(key, stored, admission.quorum, admission.members.size)

      val status =
        if stored.size >= admission.quorum then (if fresh then Http.Created else Http.Ok)
        else Http.ServiceUnavailable

      Outcome.text(status, receipt.render)

  // A member's push (§5): the writer's authority is re-verified, nothing fans out.
  def replicate(key: ObjectKey, data: Data, writer: Optional[Text], signature: Optional[Data])
  :   Outcome raises Io.Error raises StoreError =

    checkWriter(key, writer, signature).or(checkObject(key, data)).or:
      val fresh = publish(key, data)
      val receipt = Receipt(key, List(fingerprint), admission.quorum, admission.members.size)
      Outcome.text(if fresh then Http.Created else Http.Ok, receipt.render)

  // ---- Names (design/naming.md) ---------------------------------------------------------------

  // This zone's chain for a stream of a coordinate, and the chains of its ancestors as the
  // parent reports them; an unreachable parent leaves only what is known here.
  def chain(name: Text, stream: Text): List[Names.Record] raises Io.Error =
    Names.chain(store, admission, name, stream)

  private def outer(name: Text): List[Names.Chain] =
    config.parent.let { (url, _) => PeerClient.view(url, name) }.let(_.chains).or(List())

  // The zone's own chains, one for each stream it has, and always one for the main stream, so
  // that a view's first chain says whose view it is.
  private def own(name: Text): List[Names.Chain] raises Io.Error =
    val streams = Names.streams(store, admission, name)
    val all = if streams.has(Names.mainStream) then streams else Names.mainStream :: streams
    all.map { stream => Names.Chain(zone, stream, chain(name, stream)) }

  def view(name: Text): Names.View raises Io.Error = Names.View(own(name) + outer(name))

  // The release a record names, read back from its two objects — here, or in the parent zone.
  def release(record: Names.Record): Optional[Lira] raises Io.Error raises StoreError =
    fetch(record.manifestKey).let: head =>
      fetch(record.envelopeKey).let: envelope =>
        safely[Lira.Error](Lira.read(Names.file(head, envelope)))

  private def manifests(view: Names.View): List[Lira.Manifest] raises Io.Error raises StoreError =
    view.records.map(_.manifestKey).distinct.map { key => fetch(key).let(store.decodeHead(_)) }.compact

  private def refuse(status: Http.Status, reason: Text): Outcome = Outcome.text(status, t"$reason\n")
  private def moved(head: Optional[Text]): Outcome = refuse(Http.Conflict, t"head ${head.or(t"-")}")

  // Whether this zone would have a record as the next in its chain (design/naming.md §4): from a
  // writer, of this zone, naming the chain's head, for a release that is held and is what the
  // record says, at the grade this zone derives for it. `Unset` is assent; anything else is the
  // refusal.
  private def objection(record: Names.Record): Optional[Outcome] raises Io.Error raises StoreError =
    if config.writers.seek { key => record.verifies(key) }.absent
    then refuse(Http.Forbidden, t"the record is not signed by a writer for this zone")
    else if record.zone != zone then refuse(Http.BadRequest, t"the record names another zone")
    else
      val missing = refuse(Http.BadRequest, t"put the release's manifest and envelope before its name")

      release(record).lay(missing): lira =>
        val head: Optional[Text] = chain(record.name, record.stream).last.let(_.id)

        if head != record.previous then moved(head) else
          recover:
            case error: Lira.Error => refuse(Http.BadRequest, t"${error.message}")
            case error: NodeError  => refuse(Http.BadRequest, t"${error.message}")

          . protect:
              val all = view(record.name)
              val expected = Names.expected(record, all)

              val previous: Optional[(Names.Record, Lira)] = expected.let: expected =>
                (expected, release(expected).lest(NodeError(t"the preceding release cannot be read")))

              // What the release requires of other modules, each looked up as a coordinate in
              // this zone and its ancestors, once.
              val required: List[(Text, Names.View)] =
                lira.manifest.dependency.map(_.module).distinct.map { module => (module, view(module)) }

              Names.check(record, lira, previous, manifests(all), required)

              // The manifest is as it was built, so its signatures are its builder's: those by
              // keys this zone knows must verify, and the rest are left alone. What authorises
              // the release here is the record's signature, checked above.
              val keyring = ManifestSigning.Keyring(config.writers)
              val known = lira.manifest.signature.filter { signature => keyring.find(signature.key).present }

              if !known.nil
              then ManifestSigning.verify(lira.manifest.copy(signature = known), keyring, signing(_))

              val assent: Optional[Outcome] = Unset
              assent

  // The acceptor's two answers (single-decree Paxos on the slot after the chain's head). A
  // promise carries the record this node has already accepted for the slot, if any, which a
  // proposer must then propose in place of its own.
  enum Promise:
    case Moved(head: Optional[Text])
    case Outbid(ballot: Names.Ballot)
    case Given(accepted: Optional[(Names.Ballot, Names.Record)])

  def promise(name: Text, stream: Text, previous: Optional[Text], ballot: Names.Ballot)
  :   Promise raises Io.Error =

    lock.synchronized:
      val head: Optional[Text] = chain(name, stream).last.let(_.id)

      if head != previous then Promise.Moved(head) else
        val slot = Names.slot(store, name, stream, head)
        val higher: Optional[Names.Ballot] = slot.promised.let { promised => if promised.exceeds(ballot) then promised else Unset }

        higher match
          case higher: Names.Ballot =>
            Promise.Outbid(higher)

          case _ =>
            Names.keep(store, name, stream, slot.copy(promised = ballot))
            Promise.Given(slot.accepted.let { (ballot, id) => Names.record(store, id).let((ballot, _)) })

  // A vote: this node's signature over the record's id, given once it has checked the record for
  // itself and bound itself to it for this slot.
  def accept(ballot: Names.Ballot, record: Names.Record)
  :   (Text, Data) | Outcome raises Io.Error raises StoreError =

    objection(record).or:
      lock.synchronized:
        val head: Optional[Text] = chain(record.name, record.stream).last.let(_.id)

        if head != record.previous then moved(head) else
          val slot = Names.slot(store, record.name, record.stream, head)

          if slot.promised.let(_.exceeds(ballot)).or(false)
          then refuse(Http.Conflict, t"ballot ${slot.promised.let(_.text).or(t"")}")
          else
            store.putObject(record.key, record.bytes)
            Names.keep(store, record.name, record.stream, Names.Slot(head, ballot, (ballot, record.id)))
            Names.Certificate.vote(record.id, identity)

  // A committed record enters the chain. Where the zone has admitted members the certificate is
  // what says so, and it is published beside the record so that anti-entropy carries both.
  def commit(record: Names.Record, certificate: Optional[Names.Certificate])
  :   Boolean raises Io.Error raises StoreError =

    val certified = certificate.let { certificate => certificate.record == record.id && certificate.valid(admission) }

    if admission.members.size > 0 && !certified.or(false) then false else
      lock.synchronized:
        val own = chain(record.name, record.stream)

        if !own.exists(_.id == record.id) then
          store.getObject(record.manifestKey).let(publish(record.manifestKey, _))
          store.getObject(record.envelopeKey).let(publish(record.envelopeKey, _))
          publish(record.key, record.bytes)
          certificate.let { certificate => publish(certificate.key, certificate.bytes) }

          if own.last.let(_.id) == record.previous then Names.extend(store, admission, own, record)
          else Names.invalidate(store, admission, record.name, record.stream)

        true

  // The same signed request to every other member at once, and whoever answered in time.
  private def ask(path: Text, body: Data): List[(Text, PeerClient.Reply)] =
    val executor = juc.Executors.newVirtualThreadPerTaskExecutor().nn

    val futures = memberEndpoints.map: (member, endpoint) =>
      executor.submit[Optional[(Text, PeerClient.Reply)]]: () =>
        val headers = PeerClient.peerHeaders(identity, t"POST", path, body)
        PeerClient.post(t"$endpoint$path", headers, body).let((member, _))

      . nn

    val deadline = now().long + config.putTimeout

    val replies: List[Optional[(Text, PeerClient.Reply)]] = futures.map: future =>
      try future.get((deadline - now().long).max(1L), juc.TimeUnit.MILLISECONDS).nn
      catch case _: Exception => Unset

    executor.shutdownNow()
    replies.compact

  // Whether this node's own word counts towards a majority: it does as a member, and in a zone
  // with no admitted set at all — a machine's own, never configured — it is the only word.
  private def voting: Boolean = admission.members.size == 0 || admission.member(fingerprint)

  // Binds a name (design/naming.md §4): the one commit point of a named publication, and the
  // proposer's side of the vote. The record is proposed for the slot after the chain's head; a
  // majority of the admitted set must promise and then accept it, and their votes are its
  // certificate. If a majority had already accepted another record for the slot — a proposer
  // that stopped half way — that record is the one committed, and this one is told the head has
  // moved, as it would have been had it arrived a moment later.
  def bind(record: Names.Record): Outcome raises Io.Error raises StoreError =
    val name = record.name
    val stream = record.stream
    val bound: Text = t"bound ${record.reference}\nrecord ${record.id}\n"
    val unreachable = refuse(Http.ServiceUnavailable, t"a majority of the zone did not answer")

    if chain(name, stream).exists(_.id == record.id) then Outcome.text(Http.Ok, bound) else
      objection(record).or:
        val previous = record.previous

        def attempt(counter: Long, tries: Int): Outcome =
          val ballot = Names.Ballot(counter, fingerprint)
          val prepare = Lines.bytes(t"stream $stream\nprevious ${previous.or(t"-")}\nballot ${ballot.text}\n")

          val mine: Optional[Promise] = if voting then promise(name, stream, previous, ballot) else Unset
          val theirs = ask(t"$prefix/names-prepare/$name", prepare)

          val granted: List[Optional[(Names.Ballot, Names.Record)]] =
            theirs.filter(_(1).status == 200).map { (_, reply) => Names.Proposal.parse(reply.text) }
            + mine.lay(List[Optional[(Names.Ballot, Names.Record)]]()):
                case Promise.Given(accepted) => List(accepted)
                case _                       => List()

          val outbid: List[Names.Ballot] =
            theirs.filter(_(1).status == 409).map { (_, reply) => Lines.split(reply.text.trim) }
            . filter(_(0) == t"ballot").map { pair => Names.Ballot.parse(pair(1)) }.compact
            + mine.lay(List[Names.Ballot]()):
                case Promise.Outbid(ballot) => List(ballot)
                case _                      => List()

          if granted.size < admission.quorum then
            val highest = outbid.fold(counter) { (most, ballot) => most.max(ballot.counter) }

            if tries > 0 && highest >= counter then attempt(highest + 1, tries - 1)
            else if mine.let(_.isInstanceOf[Promise.Moved]).or(false) then moved(chain(name, stream).last.let(_.id))
            else unreachable
          else
            val prior: Optional[(Names.Ballot, Names.Record)] =
              granted.compact.fold[Optional[(Names.Ballot, Names.Record)]](Unset): (best, next) =>
                best.lay(next) { best => if next(0).exceeds(best(0)) then next else best }

            val value: Names.Record = prior.let(_(1)).or(record)
            val proposal = Lines.bytes(t"ballot ${ballot.text}\n${value.render}")

            val own: Optional[(Text, Data)] =
              if !voting then Unset else accept(ballot, value) match
                case outcome: Outcome   => Unset
                case vote: (Text, Data) => vote

            val votes: List[Optional[(Text, Data)]] =
              ask(t"$prefix/names-accept/$name", proposal).map: (member, reply) =>
                if reply.status != 200 then Unset else Lines.words(reply.text) match
                  case List(t"vote", node, signature) if node == member => Lines.hex(signature).let((node, _))
                  case _                                                => Unset

            val certificate = Names.Certificate(value.id, zone, (own :: votes).compact)

            val enough =
              if admission.members.size == 0 then own.present else certificate.valid(admission)

            if !enough then unreachable else
              commit(value, if admission.members.size == 0 then Unset else certificate)
              ask(t"$prefix/names-commit/$name", Lines.bytes(t"${certificate.render}${value.render}"))

              if value.id == record.id then Outcome.text(Http.Created, bound) else moved(value.id)

        attempt(Names.slot(store, name, stream, previous).promised.let(_.counter).or(0L) + 1, 3)

  // ---- Gossip and anti-entropy ---------------------------------------------------------------

  private def zoneLine: Text = zone.let { zone => t"zone $zone\n" }.or(t"")

  private def advertiseLines: Text =
    config.advertise.map { url => t"advertise $url\n" }.join

  def info: Text =
    t"node $fingerprint\nkey ${identity.publicKey.serialize[Hex]}\n" + zoneLine +
    t"root ${trie.rootHex}\ntime ${now().long}\n" + advertiseLines

  // The push-pull message (§6): who we are, our root, every peer we know, and the admission
  // records we hold; the receiver merges and answers with the same.
  def gossipMessage: Text =
    val time = now().long

    val peerLines = peers.values.to[List].map: peer =>
      t"peer ${peer.fingerprint} ${peer.seen} ${peer.endpoints.join(t" ")}\n"

    t"gossip 1\nfrom $fingerprint\ntime $time\nroot ${trie.rootHex}\n" + zoneLine +
    advertiseLines + peerLines.join + admission.render

  // Merges a gossip message from `origin`, returning the sender's root if it differs from ours.
  def acceptGossip(text: Text, origin: Optional[Text]): Optional[Text] =
    val boundary = text.offsetOf(t"admission 1\n")
    val headerText = boundary.lay(text) { boundary => text.keep(boundary.n0) }
    val recordsText = boundary.lay(t"") { boundary => text.skip(boundary.n0) }

    val fields = Lines.of(headerText).map(Lines.split)
    val from = fields.reap { case (t"from", value) => value }
    val root = fields.reap { case (t"root", value) => value }
    val theirZone = fields.reap { case (t"zone", value) => value }
    val advertised = fields.sweep { case (t"advertise", value) => value } + origin.lay(List[Text]())(List(_))

    // Admission records of another zone are dropped by `verified`; so is gossip from one.
    if theirZone.present && zone.present && theirZone != zone then Unset else
      val records = Admission.Set.parse(recordsText)
      if !records.records.nil then admit(records)

      from.let: from =>
        learn(Peer(from, advertised, now().long, root))

      fields.each:
        case (t"peer", value) => Lines.words(value) match
          case fp :: seenText :: endpoints if fp != fingerprint =>
            learn(Peer(fp, endpoints, Lines.long(seenText).or(0L), Unset))

          case _ =>
            ()

        case _ =>
          ()

      root.let { root => if root != trie.rootHex then root else Unset }

  // One round of push-pull with an endpoint; returns the peer's root if it differs.
  def gossipWith(endpoint: Text): Optional[Text] =
    val path = t"$prefix/gossip"
    val body = Lines.bytes(gossipMessage)
    val headers = PeerClient.peerHeaders(identity, t"POST", path, body)

    PeerClient.post(t"$endpoint$path", headers, body).let: reply =>
      if reply.ok then acceptGossip(reply.text, endpoint) else Unset

  // Anti-entropy against one endpoint (§6): compare roots, descend only into differing
  // subtrees, fetch and publish what is missing. Returns the number of objects fetched.
  def pull(endpoint: Text): Int raises Io.Error raises StoreError =
    val theirRoot = PeerClient.get(t"$endpoint$prefix/set/root").let(_.text.trim)

    theirRoot.let: theirRoot =>
      if theirRoot == trie.rootHex then 0 else
        var wanted = List[ObjectKey]()

        def isBranch(body: Data, hex: Text): Boolean =
          body.length == SetTrie.fanout*SetTrie.hashSize &&
          Store.domainHash(SetTrie.nodeDomain, body).serialize[Hex] == hex

        def descend(theirs: Text, ours: Optional[SetTrie.Node]): Unit =
          if theirs != SetTrie.zerosHex && ours.let(_.hex) != theirs then
            PeerClient.get(t"$endpoint$prefix/set/nodes/$theirs").let: reply =>
              if reply.ok then
                if isBranch(reply.body, theirs) then
                  val ourChildren = ours match
                    case SetTrie.Node.Branch(children, _) => children
                    case _                                => SetTrie.empty

                  SetTrie.Node.childHashes(reply.body).let: hashes =>
                    hashes.indexed.each { (hash, index) => descend(hash, ourChildren.at(index)) }
                else
                  ObjectKey.parse(reply.text.trim).let: key =>
                    if SetTrie.leafHash(key).serialize[Hex] == theirs && !trie.contains(key)
                    then wanted = key :: wanted

        descend(theirRoot, trie.root)

        wanted.count: key =>
          PeerClient.get(t"$endpoint${objectPath(key)}").let: reply =>
            if reply.ok && key.verify(reply.body) then
              publish(key, reply.body)
              true
            else
              false

          . or(false)

    . or(0)

  // Background loops (§6): gossip with a random known endpoint every interval (seeds until
  // peers are known), and pull from every live member every sync interval or whenever gossip
  // reports a different root.
  def start(): Unit =
    if running.replace(false, true) then
      val random = java.util.Random()

      def endpoints: List[Text] =
        val known = peers.values.to[List].filter(live).flatMap(_.endpoints)
        if known.nil then config.seeds else (known + config.seeds).distinct

      Thread.ofVirtual().nn.start: () =>
        while running() do
          val candidates = endpoints

          if !candidates.nil then
            candidates.at(random.nextInt(candidates.size).z).let: endpoint =>
              val differs = gossipWith(endpoint)
              if differs.present then safely(pull(endpoint))

          Thread.sleep(config.gossipInterval)

      Thread.ofVirtual().nn.start: () =>
        while running() do
          Thread.sleep(config.syncInterval)
          peers.values.to[List].filter(live).each: peer =>
            peer.endpoints.head.let { endpoint => safely(pull(endpoint)) }

  def stop(): Unit = running() = false

  // ---- HTTP ----------------------------------------------------------------------------------

  private def header(request: Http.Request^, name: Text): Optional[Text] =
    request.textHeaders.seek(_.key.lower == name).let(_.value)

  // The signed peer headers of §4: a member's signature over method, path, time and body hash.
  private def peerAuthorized(request: Http.Request^, body: Data): Boolean =
    val node = header(request, t"lira-node")
    val time = header(request, t"lira-time").let(Lines.long(_))
    val signature = header(request, t"lira-signature").let(Lines.hex(_))

    (node, time, signature) match
      case (node: Text, time: Long, signature: Data) =>
        admission.members.at(node).lay(false): publicKey =>
          val method = request.method.show.upper
          val input = PeerClient.signingInput(method, request.location, time, body)

          (now().long - time).abs < clockSkew && NodeKey.verify(input, signature, publicKey)

      case _ =>
        false

  // The whole request body, or nothing if the connection closed before it was all read.
  private def bodyOf(request: Http.Request^): Optional[Data] = safely(request.body().memoize)

  def respond(request: Http.Request^): Outcome =
    val location = request.location
    if !location.starts(t"$prefix/") then Outcome.text(Http.NotFound, t"not found\n") else
      val rest = location.skip(prefix.length + 1)
      val method = request.method.show.upper

      // A store that fails underneath a request is a 500; the message stays on the server.
      val failed: Outcome = Outcome.text(Http.InternalServerError, t"the store failed\n")

      val malformed: Outcome = Outcome.text(Http.BadRequest, t"malformed object key\n")
      val truncated: Outcome = Outcome.text(Http.BadRequest, t"the request body was cut short\n")

      // The key's hex is the last segment; the domain, slashes and all, is what precedes it.
      def objectKey(path: Text): Optional[ObjectKey] =
        path.offsetOf(t"/", Rtl).let: slash =>
          val hex = path.skip(slash.n0 + 1)

          ObjectKey.Domain.parse(path.keep(slash.n0)).let: domain =>
            if ObjectKey.validHex(hex) then ObjectKey(domain, hex) else Unset

      (method, rest) match
        case (t"GET", t"node") => Outcome.text(Http.Ok, info)

        case (t"GET" | t"HEAD", path) if path.starts(t"objects/") =>
          objectKey(path.skip(8)).lay(malformed): key =>
            safely[Io.Error | StoreError]:
              fetch(key).lay(Outcome.text(Http.NotFound, t"no ${key.text} here\n")): data =>
                Outcome(Http.Ok, if method == t"HEAD" then Data() else data, octets)

            . or(failed)

        case (t"PUT", path) if path.starts(t"objects/") || path.starts(t"replicate/") =>
          val replicating = path.starts(t"replicate/")
          val keyPath = if replicating then path.skip(10) else path.skip(8)

          objectKey(keyPath).lay(malformed): key =>
            bodyOf(request).lay(truncated): body =>
              val writer = header(request, t"lira-writer")
              val signature = header(request, t"lira-writer-signature").let(Lines.hex(_))

              if replicating && !peerAuthorized(request, body)
              then Outcome.text(Http.Forbidden, t"replication needs a member's signed request\n")
              else
                safely[Io.Error | StoreError]:
                  if replicating then replicate(key, body, writer, signature) else
                    val writerHeaders =
                      request.textHeaders.filter(_.key.lower.starts(t"lira-writer"))

                    put(key, body, writer, signature, writerHeaders)

                . or(failed)

        case (t"GET", path) if path.starts(t"names/") =>
          val name = path.skip(6)

          if !Names.validName(name) then Outcome.text(Http.BadRequest, t"malformed name\n")
          else safely[Io.Error](Outcome.text(Http.Ok, view(name).render)).or(failed)

        case (t"PUT", path) if path.starts(t"names/") =>
          bodyOf(request).lay(truncated): body =>
            val malformedRecord = Outcome.text(Http.BadRequest, t"malformed name record\n")

            Names.Record.parse(body.utf8).lay(malformedRecord): record =>
              if record.name != path.skip(6) then malformedRecord
              else safely[Io.Error | StoreError](bind(record)).or(failed)

        case (t"POST", path) if path.starts(t"names-prepare/") =>
          bodyOf(request).lay(truncated): body =>
            if !peerAuthorized(request, body)
            then Outcome.text(Http.Forbidden, t"a proposal needs a member's signed request\n")
            else
              val pairs = Lines.of(body.utf8).map(Lines.split)
              def field(name: Text): Optional[Text] = pairs.seek(_(0) == name).let(_(1))
              val previous: Optional[Text] = field(t"previous").let { id => if id == t"-" then Unset else id }

              field(t"ballot").let(Names.Ballot.parse(_)).lay(malformed): ballot =>
                val stream = field(t"stream").or(Names.mainStream)

                safely[Io.Error](promise(path.skip(14), stream, previous, ballot)).lay(failed):
                  case Promise.Moved(head)     => moved(head)
                  case Promise.Outbid(ballot)  => refuse(Http.Conflict, t"ballot ${ballot.text}")
                  case Promise.Given(accepted) => Outcome.text(Http.Ok, Names.Proposal.render(accepted))

        case (t"POST", path) if path.starts(t"names-accept/") =>
          bodyOf(request).lay(truncated): body =>
            if !peerAuthorized(request, body)
            then Outcome.text(Http.Forbidden, t"a proposal needs a member's signed request\n")
            else
              Names.Proposal.parse(body.utf8).lay(malformed): (ballot, record) =>
                safely[Io.Error | StoreError](accept(ballot, record)).lay(failed):
                  case outcome: Outcome   => outcome
                  case vote: (Text, Data) => Outcome.text(Http.Ok, t"vote ${vote(0)} ${vote(1).serialize[Hex]}\n")

        case (t"POST", path) if path.starts(t"names-commit/") =>
          bodyOf(request).lay(truncated): body =>
            if !peerAuthorized(request, body)
            then Outcome.text(Http.Forbidden, t"a commit needs a member's signed request\n")
            else
              val text = body.utf8
              val certificate = Names.Certificate.parse(text)
              val record = text.offsetOf(Names.Record.pragma).let { start => Names.Record.parse(text.skip(start.n0)) }

              record.lay(malformed): record =>
                safely[Io.Error | StoreError](commit(record, certificate)).lay(failed): committed =>
                  if committed then Outcome.text(Http.Ok, t"committed\n")
                  else refuse(Http.Forbidden, t"the certificate does not show a majority")

        case (t"GET", t"set/root") =>
          Outcome.text(Http.Ok, t"${trie.rootHex}\n")

        case (t"GET", path) if path.starts(t"set/nodes/") =>
          trie.node(path.skip(10)).lay(Outcome.text(Http.NotFound, t"unknown set node\n")):
            case SetTrie.Node.Branch(children, _) =>
              Outcome(Http.Ok, SetTrie.Node.encode(children), branchType)

            case SetTrie.Node.Leaf(key, _) =>
              Outcome(Http.Ok, Lines.bytes(t"${key.text}\n"), leafType)

        case (t"POST", t"set/leaves") =>
          bodyOf(request).lay(truncated): body =>
            val hashes = Lines.of(body.utf8)
            val keys = hashes.flatMap { hex => trie.node(hex).let(_.keys).or(List()) }
            val limit = 4096
            val text = keys.keep(limit).map { key => t"${key.text}\n" }.join
            Outcome.text(Http.Ok, if keys.size > limit then t"${text}truncated\n" else text)

        case (t"POST", t"gossip") =>
          bodyOf(request).lay(truncated): body =>
            if !peerAuthorized(request, body)
            then Outcome.text(Http.Forbidden, t"gossip needs a member's signed request\n")
            else
              acceptGossip(body.utf8, Unset)
              Outcome.text(Http.Ok, gossipMessage)

        case (t"GET", t"admission") => Outcome.text(Http.Ok, admission.render)

        case _ => Outcome.text(Http.NotFound, t"not found\n")

  // The scintillate handler: an `Outcome` as a response with its content type.
  def response(request: Http.Request^): Http.Response =
    val outcome = respond(request)

    val headers = List
      ( Http.Header(t"content-type", outcome.contentType),
        Http.Header(t"content-length", t"${outcome.body.length}") )

    Http.Response.Protoresponse(outcome.status, headers)(Http.Body.Fixed(outcome.body))
