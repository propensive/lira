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

// See the note in `lira.LiraTool.scala`: the collection types come straight from Proscenium.
import proscenium.{List, Nil}
import alphabets.hexLowerCase
import codepages.utf8Codepage
import errorDiagnostics.stackTracesDiagnostics
import filesystemBackends.javaBaseFilesystem
import filesystemOptions.createParents
import filesystemOptions.deleteRecursively
import filesystemOptions.moveAtomically
import filesystemOptions.overwritePreexisting
import filesystemOptions.preserveSymlinks
import frontends.threadPerConnectionFrontend
import logging.silentLogging
import probates.awaitProbate
import strategies.throwUnsafely
import threads.platformThreads
import webserverErrorPages.minimalErrorPage

// The node (design/node.md) exercised in-process: a zone of three nodes on loopback, each over
// its own temporary store, with quorum writes, replication, anti-entropy, gossip, delegation
// to a parent zone, and the admitted set's rules. Intervals are long so that nothing happens
// in the background; every exchange is driven explicitly. Run with `make test` or
// `make test-plain`.
object NodeTests extends Suite(m"LIRA node tests"):

  def tempStore(): Store =
    val root = java.nio.file.Files.createTempDirectory("lira-node").nn.toString.tt
    Store(root.as[Path on Linux])

  def freePort(): Int =
    val socket = java.net.ServerSocket(0)
    val port = socket.getLocalPort
    socket.close()
    port

  def blob(text: Text): (ObjectKey, Data) =
    val data = utf8Codepage.encoded(text)
    (ObjectKey.of(ObjectKey.Domain.Blob, data), data)

  // Mutable through atomics rather than `var`s, which a plain class may not hold; the service
  // crosses as a neutral `AnyRef`, the idiom scintillate itself uses for a capability it stores.
  class Member(val store: Store, val key: NodeKey, val port: Int):
    val url: Text = t"http://127.0.0.1:$port"
    private val nodeRef = java.util.concurrent.atomic.AtomicReference[ZoneNode]()
    private val serviceRef = java.util.concurrent.atomic.AtomicReference[AnyRef]()

    def node: ZoneNode = nodeRef.get.nn
    def node_=(node: ZoneNode): Unit = nodeRef.set(node)

    def config
      ( seeds:     scala.List[Text],
        operators: scala.List[Data],
        writers:   scala.List[Data],
        parent:    Optional[(Text, Text)] )
    :   NodeConfig =

      NodeConfig(t"127.0.0.1", port, scala.List(url), store.root / "node.key", seeds, operators,
          writers, parent, 2000L, 3600000L, 3600000L, 268435456L, store.root / "admission.tel")

    def start()(using Monitor): Unit =
      val service = SocketServer(port, local = true).handle(node.response(request))
      serviceRef.set(service.asInstanceOf[AnyRef])

    def stop(): Unit =
      val service = serviceRef.getAndSet(null)
      if service != null then service.asInstanceOf[Service].cancel()

  def run(): Unit =
    val operator = NodeKey.generate()
    val writer = NodeKey.generate()
    val stranger = NodeKey.generate()

    val members = scala.List.fill(3)(new Member(tempStore(), NodeKey.generate(), freePort()))
    val a = members(0)
    val b = members(1)
    val c = members(2)
    val now = soundness.now().long

    import Admission.Kind.{Admit, Retire}

    def admit(member: Member, time: Long, by: NodeKey, zone: Optional[Text]): Admission.Record =
      Admission.Record.make(Admit, member.key.fingerprint, member.key.publicKey, time, by, zone)

    // The genesis record admits A and names the zone; B and C are admitted into it.
    val genesis = admit(a, now, operator, Unset)
    val zone = genesis.id
    val admitted = Admission.Set(scala.List(genesis, admit(b, now + 1, operator, zone), admit(c, now + 2, operator, zone)))
    val all = scala.collection.immutable.Set(a.key.fingerprint, b.key.fingerprint, c.key.fingerprint)

    suite(m"Configuration (design/node.md §8)"):
      val dir = tempStore().root
      NodeKey.savePublic(dir / "alice.pub", operator.publicKey)

      val text =
        t"lira-node 1\n# a comment\nlisten 127.0.0.1 7999\nadvertise http://a.example:7999\n" +
        t"seed http://b.example:7471\noperator alice.pub\n" +
        t"parent  http://up.example:7471\t${t"ab"*32}\n" +
        t"put-timeout 3s\ngossip-interval 250ms\nsync-interval 9000\nmax-object 1024\n"

      Lines.write(dir / "node.tel", Lines.bytes(text))
      val config = NodeConfig.read(dir / "node.tel")

      test(m"The listener, endpoints and parent are read"):
        (config.listen, config.port, config.advertise, config.seeds, config.parent)

      . assert:
          _ == (t"127.0.0.1", 7999, scala.List(t"http://a.example:7999"),
              scala.List(t"http://b.example:7471"), (t"http://up.example:7471", t"ab"*32))

      test(m"Durations are read in seconds, milliseconds or bare milliseconds"):
        (config.putTimeout, config.gossipInterval, config.syncInterval, config.maxObject)
      . assert(_ == (3000L, 250L, 9000L, 1024L))

      test(m"Key files resolve beside the configuration"):
        (config.operators.map(NodeKey.fingerprint), config.keyFile.encode)
      . assert(_ == (scala.List(operator.fingerprint), (dir / "node.key").encode))

      test(m"An unknown setting is refused"):
        Lines.write(dir / "bad.tel", Lines.bytes(t"lira-node 1\nlisten 127.0.0.1\nfrobnicate yes\n"))
        safely(NodeConfig.read(dir / "bad.tel")).absent

      . assert(identity)

    suite(m"Admission (design/node.md §4)"):
      def withRecord(record: Admission.Record): Admission.Set =
        admitted.merge(Admission.Set(scala.List(record))).verified(scala.List(operator.publicKey))

      test(m"A record renders and parses back to itself"):
        Admission.Record.parse(genesis.render).let(parsed => (parsed.id, parsed.node, parsed.kind))

      . assert(_ == (genesis.id, a.key.fingerprint, Admit))

      test(m"The zone is the genesis record's id and the members are the admitted nodes"):
        (admitted.zone, admitted.members.keys.toSet, admitted.quorum)
      . assert(_ == (zone, all, 2))

      test(m"Verification keeps records by configured operators only"):
        val forged = Admission.Record.make
          (Admit, stranger.fingerprint, stranger.publicKey, now + 3, stranger, zone)

        withRecord(forged).members.keys.toSet

      . assert(_ == all)

      test(m"A later retire wins over an earlier admit"):
        val retire = Admission.Record.make(Retire, c.key.fingerprint, Unset, now + 10, operator, zone)
        withRecord(retire).members.keys.toSet

      . assert(_ == all - c.key.fingerprint)

      test(m"Records of another zone are dropped"):
        val other = Admission.Record.make
          (Admit, stranger.fingerprint, stranger.publicKey, now + 4, operator, t"ff"*32)

        withRecord(other).members.contains(stranger.fingerprint)

      . assert(!_)

      test(m"A set renders and parses back whole"):
        Admission.Set.parse(admitted.render).records.map(_.id)
      . assert(_ == admitted.records.map(_.id))

      test(m"A tampered record does not verify"):
        val tampered = genesis.copy(body = utf8Codepage.encoded(t"${genesis.body.utf8}x"))
        tampered.verifies(operator.publicKey)

      . assert(!_)

    supervise:
      val seeds = members.map(_.url)

      val operators = scala.List(operator.publicKey)
      val writers = scala.List(writer.publicKey)

      members.each: member =>
        val config = member.config(seeds, operators, writers, Unset)
        member.node = ZoneNode(member.store, member.key, config, admitted)
        member.start()

      // One round of gossip in each direction teaches every node its peers' endpoints.
      members.each: member =>
        members.each { other => if other != member then member.node.gossipWith(other.url) }

      def putTo(member: Member, key: ObjectKey, data: Data, headers: scala.List[Http.Header])
      :   Optional[PeerClient.Reply] =

        PeerClient.put(t"${member.url}${ZoneNode.objectPath(key)}", headers, data)

      def status(reply: Optional[PeerClient.Reply]): Int = reply.let(_.status).or(0)
      def signed(key: ObjectKey): scala.List[Http.Header] = PeerClient.writerHeaders(writer, key)

      def headOn(member: Member, key: ObjectKey): Int =
        PeerClient.head(t"${member.url}${ZoneNode.objectPath(key)}").let(_.status).or(0)

      suite(m"Gossip (design/node.md §6)"):
        test(m"Every node knows every other member's endpoint"):
          members.forall(_.node.memberEndpoints.length == 2)
        . assert(identity)

        test(m"A node reports its identity and zone"):
          PeerClient.get(t"${a.url}/lira/v1/node").let(_.text).or(t"")

        . assert: text =>
            text.contains(t"node ${a.key.fingerprint}") && text.contains(t"zone $zone")

        test(m"Gossip from a stranger is refused"):
          val path = t"/lira/v1/gossip"
          val body = utf8Codepage.encoded(t"gossip 1\nfrom ${stranger.fingerprint}\n")
          val headers = PeerClient.peerHeaders(stranger, t"POST", path, body)
          status(PeerClient.post(t"${a.url}$path", headers, body))

        . assert(_ == 403)

      suite(m"Quorum writes (design/node.md §5)"):
        val (key1, data1) = blob(t"first object")

        test(m"A put without writer headers is unauthorized"):
          status(putTo(a, key1, data1, scala.List()))
        . assert(_ == 401)

        test(m"A put by a stranger is forbidden"):
          status(putTo(a, key1, data1, PeerClient.writerHeaders(stranger, key1)))
        . assert(_ == 403)

        test(m"A put whose bytes do not hash to the key is rejected"):
          status(putTo(a, key1, utf8Codepage.encoded(t"other"), signed(key1)))
        . assert(_ == 400)

        test(m"A put with all members up is created and replicated everywhere"):
          val reply = putTo(a, key1, data1, signed(key1))
          val receipt = reply.let(_.text).or(t"")
          (status(reply), headOn(b, key1), headOn(c, key1), receipt.contains(t"stored ${b.key.fingerprint}"))

        . assert(_ == (201, 200, 200, true))

        test(m"Putting the same object again is OK, not Created"):
          status(putTo(a, key1, data1, signed(key1)))
        . assert(_ == 200)

        test(m"The object is served by hash and verifies"):
          PeerClient.get(t"${b.url}${ZoneNode.objectPath(key1)}").let(reply => key1.verify(reply.body))
        . assert(_ == true)

        test(m"An object nobody holds is not found"):
          val (key, _) = blob(t"never put")
          headOn(a, key)

        . assert(_ == 404)

        test(m"Replication by a stranger is forbidden"):
          val (key, data) = blob(t"smuggled")
          val path = ZoneNode.objectPath(key).sub(t"/objects/", t"/replicate/")
          val headers = PeerClient.peerHeaders(stranger, t"PUT", path, data) ++ signed(key)
          status(PeerClient.put(t"${a.url}$path", headers, data))

        . assert(_ == 403)

        val (key2, data2) = blob(t"second object")
        val (key3, data3) = blob(t"third object")

        test(m"With one member down, a majority still acknowledges"):
          c.stop()
          status(putTo(a, key2, data2, signed(key2)))

        . assert(_ == 201)

        test(m"With two members down, the put fails but the object is kept"):
          b.stop()
          (status(putTo(a, key3, data3, signed(key3))), headOn(a, key3))

        . assert(_ == (503, 200))

        b.start()
        c.start()

        test(m"Members catch up by anti-entropy when they return"):
          val pulled = (b.node.pull(a.url), c.node.pull(a.url))
          val roots = (b.node.trie.rootHex == a.node.trie.rootHex, c.node.trie.rootHex == a.node.trie.rootHex)
          (pulled, headOn(b, key3), headOn(c, key2), roots)

        . assert(_ == ((1, 2), 200, 200, (true, true)))

      suite(m"Anti-entropy (design/node.md §6)"):
        test(m"Objects published on one node reach another by pull"):
          val fresh = scala.List.tabulate(30) { n => blob(t"bulk $n") }
          fresh.foreach { (key, data) => b.node.publish(key, data) }
          val fetched = a.node.pull(b.url)
          val held = fresh.forall { (key, _) => a.node.store.hasObject(key) }
          (fetched, held, a.node.trie.rootHex == b.node.trie.rootHex)

        . assert(_ == (30, true, true))

        test(m"The set trie's nodes are served and verify"):
          val root = a.node.trie.rootHex

          PeerClient.get(t"${a.url}/lira/v1/set/nodes/$root").let: reply =>
            Store.domainHash(SetTrie.nodeDomain, reply.body).serialize[Hex]

        . assert(_ == a.node.trie.rootHex)

      suite(m"Publish and fetch (design/node.md §8)"):
        val (key, data) = blob(t"a shared file")

        test(m"A file published to one node is fetched, verified, from another"):
          val reply = PeerClient.publish(a.url, writer, key, data)
          (status(reply), PeerClient.fetch(b.url, key).let(_.utf8))

        . assert(_ == (201, t"a shared file"))

        test(m"A publication by a stranger is refused"):
          val (key, data) = blob(t"not shared")
          (status(PeerClient.publish(a.url, stranger, key, data)), PeerClient.fetch(a.url, key).absent)

        . assert(_ == (403, true))

        test(m"An object the node lacks is not fetched"):
          PeerClient.fetch(a.url, blob(t"never published")(0)).absent
        . assert(identity)

        test(m"An answer that does not hash to the key is not accepted"):
          val other = ObjectKey(ObjectKey.Domain.Derivative, key.hex)
          c.node.cache(ObjectKey.of(ObjectKey.Domain.Derivative, data), data)
          PeerClient.fetch(c.url, other).absent

        . assert(identity)

      suite(m"Peers that do not answer"):
        test(m"A peer that accepts a connection and says nothing is given up on"):
          // Bound and never accepted: the connection is made in the backlog, and nothing replies.
          val silent = java.net.ServerSocket(0)
          val started = soundness.now().long
          val reply = PeerClient.get(t"http://127.0.0.1:${silent.getLocalPort}/lira/v1/node")
          val elapsed = soundness.now().long - started
          silent.close()
          (reply.absent, elapsed >= PeerClient.timeout - 1000, elapsed < 2*PeerClient.timeout)

        . assert(_ == (true, true, true))

        test(m"A peer that refuses the connection is no answer"):
          PeerClient.get(t"http://127.0.0.1:${freePort()}/lira/v1/node").absent
        . assert(identity)

      suite(m"Delegation to a parent zone (design/node.md §7)"):
        val child = new Member(tempStore(), NodeKey.generate(), freePort())
        val childOperator = NodeKey.generate()
        val childGenesis = admit(child, now, childOperator, Unset)
        val config = child.config(scala.List(), scala.List(childOperator.publicKey), writers, (a.url, zone))
        child.node = ZoneNode(child.store, child.key, config, Admission.Set(scala.List(childGenesis)))
        child.start()

        val (key1, _) = blob(t"first object")

        test(m"A one-node zone has quorum one"):
          child.node.admission.quorum
        . assert(_ == 1)

        test(m"A miss is answered from the parent and cached, not published"):
          val status = headOn(child, key1)
          (status, child.node.store.hasObject(key1), child.node.trie.contains(key1))

        . assert(_ == (200, true, false))

        test(m"A fetch from the child resolves through its parent"):
          val (key, data) = blob(t"a shared file")
          PeerClient.fetch(child.url, key).let(_.length)

        . assert(_ == blob(t"a shared file")(1).length)

        test(m"What the parent lacks is not found"):
          val (key, _) = blob(t"nowhere")
          headOn(child, key)

        . assert(_ == 404)

        test(m"A put into the child zone is acknowledged by the child alone"):
          val (key, data) = blob(t"child's own")
          (status(putTo(child, key, data, signed(key))), headOn(a, key))

        . assert(_ == (201, 404))

        child.stop()

      members.each(_.stop())
