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
import java.util.concurrent.atomic as juca

import soundness.*

import alphabets.hexLowerCase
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

  case class Peer(fingerprint: Text, endpoints: scala.List[Text], seen: Long, root: Optional[Text])

  case class Receipt(key: ObjectKey, stored: scala.List[Text], quorum: Int, members: Int):
    def render: Text =
      t"key ${key.text}\nquorum $quorum\nmembers $members\n" +
      stored.map { node => t"stored $node\n" }.foldLeft(t"")(_ + _)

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

class ZoneNode
  ( val store:     Store,
    val identity:  NodeKey,
    val config:    NodeConfig,
    admission0:    Admission.Set,
    trie0:         SetTrie ):

  import ZoneNode.*

  private val trieRef = juca.AtomicReference(trie0)
  private val admissionRef = juca.AtomicReference(admission0)
  private val peersRef = juca.AtomicReference(scala.collection.immutable.Map[Text, Peer]())
  private val running = juca.AtomicBoolean(false)
  private val lock = new Object

  def trie: SetTrie = trieRef.get.nn
  def admission: Admission.Set = admissionRef.get.nn
  def peers: scala.collection.immutable.Map[Text, Peer] = peersRef.get.nn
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
        trieRef.set(next)

      fresh

  // Caches without publishing (an object obtained from the parent zone, §7).
  def cache(key: ObjectKey, data: Data): Boolean raises Io.Error raises StoreError =
    lock.synchronized(store.putObject(key, data))

  def admit(records: Admission.Set): Unit =
    lock.synchronized:
      val merged = admission.merge(records).verified(config.operators)
      admissionRef.set(merged)
      safely(Admission.Set.save(config.admissionFile, merged))

  def learn(peer: Peer): Unit =
    lock.synchronized:
      val known = peers.get(peer.fingerprint)
      val endpoints = (known.map(_.endpoints).getOrElse(scala.List()) ++ peer.endpoints).distinct
      val seen = known.map(_.seen).getOrElse(0L).max(peer.seen)
      val root = peer.root.or(known.flatMap(_.root.option).getOrElse(Unset))
      peersRef.set(peers.updated(peer.fingerprint, Peer(peer.fingerprint, endpoints, seen, root)))

  def live(peer: Peer): Boolean =
    java.lang.System.currentTimeMillis - peer.seen < 3*config.gossipInterval

  // Endpoints of every other member we know how to reach.
  def memberEndpoints: scala.List[(Text, Text)] =
    admission.members.keys.toList.filter(_ != fingerprint).flatMap: member =>
      peers.get(member).flatMap(_.endpoints.headOption).map((member, _))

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
        config.writers.find { candidate => NodeKey.fingerprint(candidate) == writer } match
          case Some(publicKey) =>
            if NodeKey.verify(Lines.bytes(key.text), signature, publicKey) then Unset
            else Outcome.text(Http.Forbidden, t"the writer signature does not verify\n")

          case None =>
            Outcome.text(Http.Forbidden, t"$writer is not a writer for this zone\n")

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
      writerHeaders: scala.List[Http.Header] )
  :   Outcome raises Io.Error raises StoreError =

    checkWriter(key, writer, signature).or(checkObject(key, data)).or:
      val fresh = publish(key, data)
      val targets = memberEndpoints
      val executor = juc.Executors.newVirtualThreadPerTaskExecutor().nn
      val path = objectPath(key).s.replace("/objects/", "/replicate/").nn.tt

      val futures = targets.map: (member, endpoint) =>
        executor.submit[Optional[Text]]: () =>
          val headers = PeerClient.peerHeaders(identity, t"PUT", path, data) ++ writerHeaders
          PeerClient.put(t"$endpoint$path", headers, data).let(reply => if reply.ok then member else Unset)

        . nn

      val deadline = java.lang.System.currentTimeMillis + config.putTimeout

      val acks = futures.flatMap: future =>
        val remaining = (deadline - java.lang.System.currentTimeMillis).max(1L)

        try future.get(remaining, juc.TimeUnit.MILLISECONDS).nn.option.toList
        catch case _: Exception => scala.List()

      executor.shutdownNow()

      val stored = fingerprint :: acks
      val receipt = Receipt(key, stored, admission.quorum, admission.members.size)

      val status =
        if stored.length >= admission.quorum then (if fresh then Http.Created else Http.Ok)
        else Http.ServiceUnavailable

      Outcome.text(status, receipt.render)

  // A member's push (§5): the writer's authority is re-verified, nothing fans out.
  def replicate(key: ObjectKey, data: Data, writer: Optional[Text], signature: Optional[Data])
  :   Outcome raises Io.Error raises StoreError =

    checkWriter(key, writer, signature).or(checkObject(key, data)).or:
      val fresh = publish(key, data)
      val receipt = Receipt(key, scala.List(fingerprint), admission.quorum, admission.members.size)
      Outcome.text(if fresh then Http.Created else Http.Ok, receipt.render)

  // ---- Gossip and anti-entropy ---------------------------------------------------------------

  private def zoneLine: Text = zone.let { zone => t"zone $zone\n" }.or(t"")

  private def advertiseLines: Text =
    config.advertise.map { url => t"advertise $url\n" }.foldLeft(t"")(_ + _)

  def info: Text =
    t"node $fingerprint\nkey ${identity.publicKey.serialize[Hex]}\n" + zoneLine +
    t"root ${trie.rootHex}\ntime ${java.lang.System.currentTimeMillis}\n" + advertiseLines

  // The push-pull message (§6): who we are, our root, every peer we know, and the admission
  // records we hold; the receiver merges and answers with the same.
  def gossipMessage: Text =
    val now = java.lang.System.currentTimeMillis

    val peerLines = peers.values.toList.map: peer =>
      t"peer ${peer.fingerprint} ${peer.seen} ${peer.endpoints.mkString(" ")}\n"

    t"gossip 1\nfrom $fingerprint\ntime $now\nroot ${trie.rootHex}\n" + zoneLine +
    advertiseLines + peerLines.foldLeft(t"")(_ + _) + admission.render

  // Merges a gossip message from `origin`, returning the sender's root if it differs from ours.
  def acceptGossip(text: Text, origin: Optional[Text]): Optional[Text] =
    val string = text.s
    val boundary = string.indexOf("admission 1\n")
    val headerText = (if boundary < 0 then string else string.substring(0, boundary).nn).tt
    val recordsText = (if boundary < 0 then "" else string.substring(boundary).nn).tt

    val fields = Lines.of(headerText).map(Lines.split)
    val from = fields.collectFirst { case (t"from", value) => value }
    val root = fields.collectFirst { case (t"root", value) => value }
    val theirZone = fields.collectFirst { case (t"zone", value) => value }
    val advertised = fields.collect { case (t"advertise", value) => value } ++ origin.option.toList

    // Admission records of another zone are dropped by `verified`; so is gossip from one.
    if theirZone.isDefined && zone.present && theirZone != zone.option then Unset else
      val records = Admission.Set.parse(recordsText)
      if records.records.nonEmpty then admit(records)

      from.foreach: from =>
        learn(Peer(from, advertised, java.lang.System.currentTimeMillis, root.getOrElse(Unset)))

      fields.foreach:
        case (t"peer", value) => Lines.words(value) match
          case scala.List(fp, seenText, endpoints*) if fp != fingerprint =>
            learn(Peer(fp, endpoints.toList, Lines.long(seenText).or(0L), Unset))

          case _ =>
            ()

        case _ =>
          ()

      root.filter(_ != trie.rootHex).getOrElse(Unset)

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
    val theirRoot = PeerClient.get(t"$endpoint$prefix/set/root").let(_.text.s.trim.nn.tt)

    theirRoot.let: theirRoot =>
      if theirRoot == trie.rootHex then 0 else
        var wanted = scala.List[ObjectKey]()

        val none: scala.Vector[Optional[SetTrie.Node]] = scala.Vector.fill(SetTrie.fanout)(Unset)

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
                    case _                                => none

                  SetTrie.Node.childHashes(reply.body).let: hashes =>
                    hashes.zipWithIndex.foreach { (hash, index) => descend(hash, ourChildren(index)) }
                else
                  ObjectKey.parse(reply.text.s.trim.nn.tt).let: key =>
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
    if running.compareAndSet(false, true) then
      val random = java.util.Random()

      def endpoints: scala.List[Text] =
        val known = peers.values.toList.filter(live).flatMap(_.endpoints)
        if known.isEmpty then config.seeds else (known ++ config.seeds).distinct

      Thread.ofVirtual().nn.start: () =>
        while running.get do
          val candidates = endpoints

          if candidates.nonEmpty then
            val endpoint = candidates(random.nextInt(candidates.length))
            val differs = gossipWith(endpoint)
            if differs.present then safely(pull(endpoint))

          Thread.sleep(config.gossipInterval)

      Thread.ofVirtual().nn.start: () =>
        while running.get do
          Thread.sleep(config.syncInterval)
          peers.values.toList.filter(live).foreach: peer =>
            peer.endpoints.headOption.foreach { endpoint => safely(pull(endpoint)) }

  def stop(): Unit = running.set(false)

  // ---- HTTP ----------------------------------------------------------------------------------

  private def header(request: Http.Request^, name: Text): Optional[Text] =
    request.textHeaders.stdlib.find(_.key.lower == name).map(_.value).getOrElse(Unset)

  // The signed peer headers of §4: a member's signature over method, path, time and body hash.
  private def peerAuthorized(request: Http.Request^, body: Data): Boolean =
    val node = header(request, t"lira-node")
    val time = header(request, t"lira-time").let(Lines.long(_))
    val signature = header(request, t"lira-signature").let(Lines.hex(_))

    (node, time, signature) match
      case (node: Text, time: Long, signature: Data) =>
        admission.members.get(node) match
          case Some(publicKey) =>
            val method = request.method.show.upper
            val input = PeerClient.signingInput(method, request.location, time, body)

            (java.lang.System.currentTimeMillis - time).abs < clockSkew &&
            NodeKey.verify(input, signature, publicKey)

          case None =>
            false

      case _ =>
        false

  // The whole request body, or nothing if the connection closed before it was all read.
  private def bodyOf(request: Http.Request^): Optional[Data] = safely(request.body().memoize)

  def respond(request: Http.Request^): Outcome =
    val location = request.location
    if !location.starts(t"$prefix/") then Outcome.text(Http.NotFound, t"not found\n") else
      val rest = location.skip(prefix.length + 1).s
      val method = request.method.show.upper

      // A store that fails underneath a request is a 500; the message stays on the server.
      val failed: Outcome = Outcome.text(Http.InternalServerError, t"the store failed\n")

      val malformed: Outcome = Outcome.text(Http.BadRequest, t"malformed object key\n")
      val truncated: Outcome = Outcome.text(Http.BadRequest, t"the request body was cut short\n")

      def objectKey(path: String): Optional[ObjectKey] =
        val slash = path.lastIndexOf('/')

        if slash < 0 then Unset else
          val hex = path.substring(slash + 1).nn.tt

          ObjectKey.Domain.parse(path.substring(0, slash).nn.tt).let: domain =>
            if ObjectKey.validHex(hex) then ObjectKey(domain, hex) else Unset

      (method.s, rest) match
        case ("GET", "node") => Outcome.text(Http.Ok, info)

        case ("GET" | "HEAD", path) if path.startsWith("objects/") =>
          objectKey(path.drop(8)).lay(malformed): key =>
            safely[Io.Error | StoreError]:
              fetch(key).lay(Outcome.text(Http.NotFound, t"no ${key.text} here\n")): data =>
                Outcome(Http.Ok, if method == t"HEAD" then Data() else data, octets)

            . or(failed)

        case ("PUT", path) if path.startsWith("objects/") || path.startsWith("replicate/") =>
          val replicating = path.startsWith("replicate/")
          val keyPath = if replicating then path.drop(10) else path.drop(8)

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
                      request.textHeaders.stdlib.filter(_.key.lower.starts(t"lira-writer")).toList

                    put(key, body, writer, signature, writerHeaders)

                . or(failed)

        case ("GET", "set/root") =>
          Outcome.text(Http.Ok, t"${trie.rootHex}\n")

        case ("GET", path) if path.startsWith("set/nodes/") =>
          trie.node(path.drop(10).tt).lay(Outcome.text(Http.NotFound, t"unknown set node\n")):
            case SetTrie.Node.Branch(children, _) =>
              Outcome(Http.Ok, SetTrie.Node.encode(children), branchType)

            case SetTrie.Node.Leaf(key, _) =>
              Outcome(Http.Ok, Lines.bytes(t"${key.text}\n"), leafType)

        case ("POST", "set/leaves") =>
          bodyOf(request).lay(truncated): body =>
            val hashes = Lines.of(body.utf8)
            val keys = hashes.flatMap { hex => trie.node(hex).let(_.keys).or(scala.List()) }
            val limit = 4096
            val text = keys.take(limit).map { key => t"${key.text}\n" }.foldLeft(t"")(_ + _)
            Outcome.text(Http.Ok, if keys.length > limit then t"${text}truncated\n" else text)

        case ("POST", "gossip") =>
          bodyOf(request).lay(truncated): body =>
            if !peerAuthorized(request, body)
            then Outcome.text(Http.Forbidden, t"gossip needs a member's signed request\n")
            else
              acceptGossip(body.utf8, Unset)
              Outcome.text(Http.Ok, gossipMessage)

        case ("GET", "admission") => Outcome.text(Http.Ok, admission.render)

        case _ => Outcome.text(Http.NotFound, t"not found\n")

  // The scintillate handler: an `Outcome` as a response with its content type.
  def response(request: Http.Request^): Http.Response =
    val outcome = respond(request)

    val headers = List
      ( Http.Header(t"content-type", outcome.contentType),
        Http.Header(t"content-length", t"${outcome.body.length}") )

    Http.Response.Protoresponse(outcome.status, headers)(Http.Body.Fixed(outcome.body))
