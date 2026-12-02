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
import dysasymptotics.linearAccess
import dysasymptotics.linearSize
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
      ( seeds:     List[Text],
        operators: List[Data],
        writers:   List[Data],
        parent:    Optional[(Text, Text)] )
    :   NodeConfig =

      NodeConfig(t"127.0.0.1", port, List(url), store.root / "node.key", seeds, operators,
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

    def member(): Member = new Member(tempStore(), NodeKey.generate(), freePort())
    val a = member()
    val b = member()
    val c = member()
    val members = List(a, b, c)
    val now = soundness.now().long

    import Admission.Kind.{Admit, Retire}

    def admit(member: Member, time: Long, by: NodeKey, zone: Optional[Text]): Admission.Record =
      Admission.Record.make(Admit, member.key.fingerprint, member.key.publicKey, time, by, zone)

    // The genesis record admits A and names the zone; B and C are admitted into it.
    val genesis = admit(a, now, operator, Unset)
    val zone = genesis.id
    val admitted = Admission.Set(List(genesis, admit(b, now + 1, operator, zone), admit(c, now + 2, operator, zone)))
    val all = Set(a.key.fingerprint, b.key.fingerprint, c.key.fingerprint)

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
          _ == (t"127.0.0.1", 7999, List(t"http://a.example:7999"),
              List(t"http://b.example:7471"), (t"http://up.example:7471", t"ab"*32))

      test(m"Durations are read in seconds, milliseconds or bare milliseconds"):
        (config.putTimeout, config.gossipInterval, config.syncInterval, config.maxObject)
      . assert(_ == (3000L, 250L, 9000L, 1024L))

      test(m"Key files resolve beside the configuration"):
        (config.operators.map(NodeKey.fingerprint), config.keyFile.encode)
      . assert(_ == (List(operator.fingerprint), (dir / "node.key").encode))

      test(m"An unknown setting is refused"):
        Lines.write(dir / "bad.tel", Lines.bytes(t"lira-node 1\nlisten 127.0.0.1\nfrobnicate yes\n"))
        safely(NodeConfig.read(dir / "bad.tel")).absent

      . assert(identity)

    suite(m"Admission (design/node.md §4)"):
      def withRecord(record: Admission.Record): Admission.Set =
        admitted.merge(Admission.Set(List(record))).verified(List(operator.publicKey))

      test(m"A record renders and parses back to itself"):
        Admission.Record.parse(genesis.render).let(parsed => (parsed.id, parsed.node, parsed.kind))

      . assert(_ == (genesis.id, a.key.fingerprint, Admit))

      test(m"The zone is the genesis record's id and the members are the admitted nodes"):
        (admitted.zone, admitted.members.keys, admitted.quorum)
      . assert(_ == (zone, all, 2))

      test(m"Verification keeps records by configured operators only"):
        val forged = Admission.Record.make
          (Admit, stranger.fingerprint, stranger.publicKey, now + 3, stranger, zone)

        withRecord(forged).members.keys

      . assert(_ == all)

      test(m"A later retire wins over an earlier admit"):
        val retire = Admission.Record.make(Retire, c.key.fingerprint, Unset, now + 10, operator, zone)
        withRecord(retire).members.keys

      . assert(_ == Set(a.key.fingerprint, b.key.fingerprint))

      test(m"Records of another zone are dropped"):
        val other = Admission.Record.make
          (Admit, stranger.fingerprint, stranger.publicKey, now + 4, operator, t"ff"*32)

        withRecord(other).members.defines(stranger.fingerprint)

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

      val operators = List(operator.publicKey)
      val writers = List(writer.publicKey)

      members.each: member =>
        val config = member.config(seeds, operators, writers, Unset)
        member.node = ZoneNode(member.store, member.key, config, admitted)
        member.start()

      // One round of gossip in each direction teaches every node its peers' endpoints.
      members.each: member =>
        members.each { other => if other != member then member.node.gossipWith(other.url) }

      def putTo(member: Member, key: ObjectKey, data: Data, headers: List[Http.Header])
      :   Optional[PeerClient.Reply] =

        PeerClient.put(t"${member.url}${ZoneNode.objectPath(key)}", headers, data)

      def status(reply: Optional[PeerClient.Reply]): Int = reply.let(_.status).or(0)
      def signed(key: ObjectKey): List[Http.Header] = PeerClient.writerHeaders(writer, key)

      def headOn(member: Member, key: ObjectKey): Int =
        PeerClient.head(t"${member.url}${ZoneNode.objectPath(key)}").let(_.status).or(0)

      suite(m"Gossip (design/node.md §6)"):
        test(m"Every node knows every other member's endpoint"):
          members.all(_.node.memberEndpoints.size == 2)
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
          status(putTo(a, key1, data1, List()))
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
          val headers = PeerClient.peerHeaders(stranger, t"PUT", path, data) + signed(key)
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
          val fresh = List.tabulate(30) { n => blob(t"bulk $n") }
          fresh.each { (key, data) => b.node.publish(key, data) }
          val fetched = a.node.pull(b.url)
          val held = fresh.all { (key, _) => a.node.store.hasObject(key) }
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
        val config = child.config(List(), List(childOperator.publicKey), writers, (a.url, zone))
        child.node = ZoneNode(child.store, child.key, config, Admission.Set(List(childGenesis)))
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

      suite(m"Names (design/naming.md)"):
        def release(api: List[(Text, Text)], extra: List[(Text, Text)]): Lira =
          Fixtures.release(api, extra)

        val one = List((t"a/A.class", t"alpha one"))
        val two = one + List((t"a/B.class", t"beta"))
        val other = List((t"a/C.class", t"gamma"))
        def docs(text: Text): List[(Text, Text)] = List((t"doc/readme.md", text))
        val name = t"example.com/library"
        val team = NodeKey.generate()

        // The `group` zone: one node, served, with the team's key as its writer.
        val g = new Member(tempStore(), NodeKey.generate(), freePort())
        val groupOperator = NodeKey.generate()
        val groupGenesis = admit(g, now, groupOperator, Unset)
        val group = groupGenesis.id

        g.node = ZoneNode
          ( g.store, g.key, g.config(List(), List(groupOperator.publicKey), List(team.publicKey), Unset),
            Admission.Set(List(groupGenesis)) )

        g.start()

        // The `local` zone: in process, never served, its own key its only writer.
        val l = new Member(tempStore(), NodeKey.generate(), freePort())

        val local = ZoneNode
          ( l.store, l.key, l.config(List(), List(), List(), (g.url, group)).trusting(l.key.publicKey),
            Admission.Set.empty )

        val client = tempStore()

        def toGroup(release: Lira, intent: Names.Intent = Names.Intent()): Names.Record =
          Publishing.remote(client, g.url, team, release, name, intent)

        // A record made by hand for a release given `version` whatever its changes, with its
        // objects already put: what a writer who ignored the algebra would send.
        def forged(release: Lira, version: Semver, previous: Optional[Text]): Names.Record =
          val manifest = release.manifest.copy(version = version)
          val bytes = Publishing.signedFile(release, manifest, team)
          val ingested = client.ingest(bytes)
          val view = Names.View(List(Names.Chain(group, List())))
          val made = Publishing.record(name, view, Lira.read(bytes), ingested.manifestHex, team)
          val head = client.fetch(Store.Tier.Manifest, ingested.manifestHex)
          PeerClient.publish(g.url, team, made.manifestKey, head)
          PeerClient.publish(g.url, team, made.envelopeKey, Lira.read(bytes).compressed)

          Names.Record.make(name, version, made.snapshot, made.manifest, made.payload, made.envelope,
              previous, Unset, group, now, team)

        test(m"A name is segments joined by dots and slashes"):
          List(t"example.com/library", t"a", t"a..b", t"/a", t"a/", t"A/b", t"a:b").map(Names.validName(_))
        . assert(_ == List(true, true, false, false, false, false, false))

        test(m"A record survives rendering and reading, and verifies by its writer alone"):
          val record = Names.Record.make(name, Semver(1, 2, 3), t"aa"*32, t"bb"*32, t"cc"*32, t"dd"*32,
              t"ee"*32, Unset, group, now, team)

          val back = Names.Record.parse(record.render)

          (back.let(_.id) == record.id, back.let(_.verifies(team.publicKey)),
              back.let(_.verifies(stranger.publicKey)))

        . assert(_ == (true, true, false))

        test(m"A record whose text is altered no longer verifies"):
          val record = Names.Record.make(name, Semver(1, 2, 3), t"aa"*32, t"bb"*32, t"cc"*32, t"dd"*32,
              Unset, Unset, group, now, team)

          Names.Record.parse(record.render.sub(t"version 1.2.3", t"version 1.2.4"))
          . let(_.verifies(team.publicKey))

        . assert(_ == false)

        test(m"A name's first release is 1.0.0"):
          toGroup(release(one, List())).version
        . assert(_ == Semver(1, 0, 0))

        test(m"A change outside the API is the next patch"):
          toGroup(release(one, docs(t"first"))).version
        . assert(_ == Semver(1, 0, 1))

        test(m"An addition to the API is the next minor"):
          toGroup(release(two, List())).version
        . assert(_ == Semver(1, 1, 0))

        test(m"A removal is refused unless a major is asked for"):
          capture[Lira.Error](toGroup(release(other, List()))).reason match
            case Lira.Error.Reason.UngradedSuccessor(_) => true
            case _                                     => false

        . assert(identity)

        test(m"A removal with --major begins the next major"):
          toGroup(release(other, List()), Names.Intent(major = true)).version
        . assert(_ == Semver(2, 0, 0))

        test(m"--patch refuses a release whose API has changed"):
          val changed = other + List((t"a/D.class", t"delta"))
          capture[NodeError](toGroup(release(changed, List()), Names.Intent(patch = true))).detail

        . assert(_.contains(t"--patch"))

        test(m"--onto extends an older series with a patch"):
          val intent = Names.Intent(onto = Names.Series(1, 1))
          toGroup(release(two, docs(t"second")), intent).version

        . assert(_ == Semver(1, 1, 1))

        test(m"--onto refuses a release that would fork the lineage"):
          val intent = Names.Intent(onto = Names.Series(1, 0))
          capture[NodeError](toGroup(release(two, docs(t"third")), intent)).detail

        . assert(_.contains(t"fork"))

        test(m"A publication by a stranger is refused"):
          capture[NodeError]:
            Publishing.remote(client, g.url, stranger, release(other, docs(t"x")), name, Names.Intent())

          . detail

        . assert(_.contains(t"403"))

        test(m"The zone derives the version itself, and refuses a record that disagrees"):
          val head: Optional[Text] = g.node.chain(name).last.let(_.id)
          val record = forged(release(other, docs(t"forged")), Semver(2, 5, 0), head)
          val reply = PeerClient.bind(g.url, record)
          (status(reply), reply.let(_.text.contains(t"2.0.1")).or(false))

        . assert(_ == (400, true))

        test(m"A record that does not name the chain's head is a conflict"):
          val record = forged(release(other, docs(t"stale")), Semver(2, 0, 1), Unset)
          status(PeerClient.bind(g.url, record))

        . assert(_ == 409)

        test(m"The chain is the zone's releases in order"):
          g.node.chain(name).map(_.version)
        . assert(_ == List(Semver(1, 0, 0), Semver(1, 0, 1), Semver(1, 1, 0), Semver(2, 0, 0), Semver(1, 1, 1)))

        test(m"A lost index is rebuilt from the records"):
          java.nio.file.Files.delete:
            java.nio.file.Path.of(t"${g.store.root.encode}/coord/$name/@chain".s)

          Names.chain(g.store, g.node.admission, name).size

        . assert(_ == 5)

        test(m"A view survives the wire"):
          PeerClient.view(g.url, name).let { view => (view.chains.size, view.chains.head.let(_.zone)) }
        . assert(_ == (1, group))

        test(m"A name resolves through the parent zone, the latest release by default"):
          val view = local.view(name)

          (view.resolve(Semver(1, 1, 0)).let(_.record.zone), view.resolve(Unset).let(_.record.version))

        . assert(_ == (group, Semver(2, 0, 0)))

        test(m"The release a name resolves to is fetched through the parent and is what it says"):
          val record = local.view(name).resolve(Semver(1, 1, 1)).let(_.record).or(panic(m"unresolved"))
          val bytes = Publishing.file(record, local.fetch(record.manifestKey), local.fetch(record.envelopeKey))
          Lira.read(bytes).manifest.version

        . assert(_ == Semver(1, 1, 1))

        val mine = Publishing.local(local, release(other, docs(t"mine")), name, Names.Intent())

        test(m"A local release is graded against the outer zone's and names the head it saw"):
          (mine.version, mine.zone, mine.base == g.node.chain(name).last.let(_.id), local.chain(name).size,
              g.node.chain(name).size)

        . assert(_ == (Semver(2, 0, 1), Unset, true, 1, 5))

        test(m"The local release resolves, undiverged, until the outer zone moves"):
          local.view(name).resolve(Semver(2, 0, 1)).let { resolution => (resolution.record.id, resolution.diverged) }
        . assert(_ == (mine.id, false))

        val theirs = toGroup(release(other, docs(t"theirs")))

        test(m"When the outer zone binds the same version later, the later binding wins, flagged"):
          local.view(name).resolve(Semver(2, 0, 1)).let: resolution =>
            (resolution.record.id, resolution.displaced.let(_.id))

        . assert(_ == (theirs.id, mine.id))

        val again = Publishing.local(local, release(other, docs(t"mine again")), name, Names.Intent())

        test(m"The next local release is graded against the outer zone's later one"):
          again.version
        . assert(_ == Semver(2, 0, 2))

        def promote(record: Names.Record): (Names.Record, Boolean) =
          Publishing.promote
            ( local.store, g.url, team, record, local.fetch(record.manifestKey).or(Data()),
              local.fetch(record.envelopeKey).or(Data()), Names.Intent() )

        val promoted = promote(again)

        test(m"A release the outer zone would number the same is promoted as it is"):
          (promoted(0).version, promoted(1), promoted(0).manifest == again.manifest, promoted(0).zone,
              promoted(0).verifies(team.publicKey))

        . assert(_ == (Semver(2, 0, 2), false, true, group, true))

        test(m"A promoted release is no divergence"):
          local.view(name).resolve(Semver(2, 0, 2)).let { resolution => (resolution.record.id, resolution.diverged) }
        . assert(_ == (again.id, false))

        test(m"Promoting it again changes nothing"):
          (promote(again)(0).id, g.node.chain(name).size)
        . assert(_ == (promoted(0).id, 7))

        test(m"A release whose version was taken is assigned again, its payload untouched"):
          val moved = promote(mine)
          (moved(0).version, moved(1), moved(0).payload == mine.payload, moved(0).manifest == mine.manifest)

        . assert(_ == (Semver(2, 0, 3), true, true, false))

        // The zone of three nodes: a name is bound by a majority's votes (design/naming.md §4).
        val shared = t"example.org/library"

        def toZone(member: Member, release: Lira): Names.Record =
          Publishing.remote(client, member.url, writer, release, shared, Names.Intent())

        def chains: List[List[Semver]] = members.map(_.node.chain(shared).map(_.version))
        val first = toZone(a, release(one, List()))

        test(m"A name bound in a zone of several nodes is in every node's chain"):
          members.map(_.node.chain(shared).map(_.id))
        . assert(_ == List(List(first.id), List(first.id), List(first.id)))

        test(m"Its certificate carries a majority's votes, and the other nodes hold it"):
          val certificates: List[Optional[Names.Certificate]] =
            b.store.keys().filter(_.domain == ObjectKey.Domain.Certificate).map: key =>
              b.store.getObject(key).let { data => Names.Certificate.parse(data.utf8) }

          certificates.compact.filter(_.record == first.id).map: certificate =>
            (certificate.valid(admitted), certificate.voters(admitted).size >= 2)

        . assert(_ == List((true, true)))

        test(m"A certificate without a majority is not one"):
          val vote = Names.Certificate.vote(first.id, a.key)
          val forgery = Names.Certificate.vote(first.id, stranger)
          Names.Certificate(first.id, zone, List(vote, forgery)).valid(admitted)

        . assert(!_)

        test(m"Any member takes the next publication"):
          (toZone(b, release(one, docs(t"from b"))).version, chains.distinct.size)
        . assert(_ == (Semver(1, 0, 1), 1))

        test(m"A proposer that has been outbid bids again, higher"):
          val head: Optional[Text] = a.node.chain(shared).last.let(_.id)
          c.node.promise(shared, head, Names.Ballot(40, stranger.fingerprint))
          b.node.promise(shared, head, Names.Ballot(40, stranger.fingerprint))
          (toZone(a, release(one, docs(t"outbid"))).version, chains.distinct.size)

        . assert(_ == (Semver(1, 0, 2), 1))

        // Nodes are stopped and started here rather than inside a test: starting one needs the
        // supervisor.
        c.stop()
        val minor = toZone(a, release(two, List())).version
        val behind = c.node.chain(shared).size
        c.start()
        c.node.pull(a.url)

        test(m"A majority is enough, and the node that missed it catches up by anti-entropy"):
          (minor, behind, c.node.chain(shared).size)
        . assert(_ == (Semver(1, 1, 0), 3, 4))

        b.stop()
        c.stop()
        val refusal = capture[NodeError](toZone(a, release(two, docs(t"half way")))).detail
        b.start()
        c.start()

        test(m"Without a majority nothing is bound"):
          (refusal.contains(t"majority"), a.node.chain(shared).size)
        . assert(_ == (true, 4))

        // A record two of the three nodes have accepted, whose proposer then stopped: nobody
        // was told it was committed, and nobody may now choose another for its slot.
        val stranded: Names.Record =
          val view = a.node.view(shared)
          val previous = view.base(Unset).let(a.node.release(_))
          val dev = release(two, docs(t"half way"))
          val bytes = Publishing.signedFile(dev, Names.assign(shared, dev, view, Names.Intent(), previous), writer)
          val ingested = client.ingest(bytes)
          val made = Publishing.record(shared, view, Lira.read(bytes), ingested.manifestHex, writer)
          PeerClient.publish(a.url, writer, made.manifestKey, client.fetch(Store.Tier.Manifest, ingested.manifestHex))
          PeerClient.publish(a.url, writer, made.envelopeKey, Lira.read(bytes).compressed)
          val ballot = Names.Ballot(90, a.key.fingerprint)
          a.node.promise(shared, made.previous, ballot)
          b.node.promise(shared, made.previous, ballot)
          a.node.accept(ballot, made)
          b.node.accept(ballot, made)
          made

        test(m"A record accepted but never committed is in no chain"):
          chains.map(_.size)
        . assert(_ == List(4, 4, 4))

        test(m"A publication left half way is finished by the next proposer, ahead of its own"):
          val outcome = capture[NodeError](toZone(c, release(two, docs(t"the next")))).detail
          (outcome.contains(t"meanwhile"), members.map(_.node.chain(shared).last.let(_.id)))

        . assert(_ == (true, List(stranded.id, stranded.id, stranded.id)))

        test(m"After which the next publication goes through"):
          toZone(c, release(two, docs(t"the next"))).version
        . assert(_ == Semver(1, 1, 2))

        test(m"A pin is a name, a version and a manifest's hash; other lines are not read"):
          val text = t"local 1\npin example.com/library:1.7.3 ${t"ab"*32}\npin example.com/other ../other\nstore /tmp\n"
          Names.Pin.parse(text).map { pin => (pin.reference, pin.manifest) }

        . assert(_ == List((t"example.com/library:1.7.3", t"ab"*32)))

        test(m"A pinned reference is the release the store holds under that hash, whatever its version"):
          val store = tempStore()
          val dev = release(one, docs(t"unpublished"))
          val ingested = store.ingest(Fixtures.bytes(one, docs(t"unpublished")))

          val pin = Names.Pin(name, Semver(1, 7, 3), ingested.manifestHex)
          Lira.read(Publishing.pinned(store, pin)).manifest.payload.hash == dev.manifest.payload.hash

        . assert(identity)

        test(m"A pin to a release the store lacks is an error"):
          capture[NodeError](Publishing.pinned(tempStore(), Names.Pin(name, Semver(1, 7, 3), t"ab"*32))).detail
        . assert(_.contains(t"not in the store"))

        test(m"The parent line may give the parent zone an alias"):
          val dir = tempStore().root
          Lines.write(dir / "node.tel", Lines.bytes(t"lira-node 1\nparent http://up.example:7471 ${t"ab"*32} group\n"))
          NodeConfig.read(dir / "node.tel").parentAlias

        . assert(_ == t"group")

        g.stop()

      members.each(_.stop())
