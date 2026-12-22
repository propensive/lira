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
        zoneKey:   Optional[Data],
        writers:   List[Data],
        parent:    Optional[(Text, Text)] )
    :   NodeConfig =

      NodeConfig(t"127.0.0.1", port, List(url), store.root / "node.key", seeds, zoneKey,
          writers, parent, 2000L, 3600000L, 3600000L, 268435456L, store.root / "admission.tel")

    def start()(using Monitor): Unit =
      val service = SocketServer(port, local = true).handle(node.response(request))
      serviceRef.set(service.asInstanceOf[AnyRef])

    def stop(): Unit =
      val service = serviceRef.getAndSet(null)
      if service != null then service.asInstanceOf[Service].cancel()

  def run(): Unit =
    val zoneKey = NodeKey.generate()
    val writer = NodeKey.generate()
    val stranger = NodeKey.generate()

    def member(): Member = new Member(tempStore(), NodeKey.generate(), freePort())
    val a = member()
    val b = member()
    val c = member()
    val members = List(a, b, c)
    val now = soundness.now().long

    import Admission.Kind.{Admit, Retire}

    def admit(member: Member, time: Long, by: NodeKey): Admission.Record =
      Admission.Record.make(Admit, member.key.fingerprint, member.key.publicKey, time, by)

    // The zone is its key's fingerprint; the key admits A, B and C.
    val genesis = admit(a, now, zoneKey)
    val zone = zoneKey.fingerprint
    val admitted = Admission.Set(List(genesis, admit(b, now + 1, zoneKey), admit(c, now + 2, zoneKey)))
    val all = Set(a.key.fingerprint, b.key.fingerprint, c.key.fingerprint)

    suite(m"Configuration (design/node.md §8)"):
      val dir = tempStore().root
      NodeKey.savePublic(dir / "zone.pub", zoneKey.publicKey)

      val text =
        t"lira-node 1\n# a comment\nlisten 127.0.0.1 7999\nadvertise http://a.example:7999\n" +
        t"seed http://b.example:7471\nzone zone.pub\n" +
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
        (config.zoneKey.let(NodeKey.fingerprint(_)), config.keyFile.encode)
      . assert(_ == (zoneKey.fingerprint, (dir / "node.key").encode))

      test(m"An unknown setting is refused"):
        Lines.write(dir / "bad.tel", Lines.bytes(t"lira-node 1\nlisten 127.0.0.1\nfrobnicate yes\n"))
        safely(NodeConfig.read(dir / "bad.tel")).absent

      . assert(identity)

    suite(m"Admission (design/node.md §4)"):
      def withRecord(record: Admission.Record): Admission.Set =
        admitted.merge(Admission.Set(List(record))).verified(zoneKey.publicKey, a.key.fingerprint)

      test(m"A record renders and parses back to itself"):
        Admission.Record.parse(genesis.render).let(parsed => (parsed.id, parsed.node, parsed.kind))

      . assert(_ == (genesis.id, a.key.fingerprint, Admit))

      test(m"The zone is its key's fingerprint and the members are the admitted nodes"):
        (admitted.zone, admitted.members.keys, admitted.quorum)
      . assert(_ == (zone, all, 2))

      test(m"Verification keeps only the records the zone's key signed"):
        val forged = Admission.Record.make
          (Admit, stranger.fingerprint, stranger.publicKey, now + 3, stranger)

        withRecord(forged).members.keys

      . assert(_ == all)

      test(m"A later retire wins over an earlier admit"):
        val retire = Admission.Record.make(Retire, c.key.fingerprint, Unset, now + 10, zoneKey)
        withRecord(retire).members.keys

      . assert(_ == Set(a.key.fingerprint, b.key.fingerprint))

      test(m"Records of another zone are dropped"):
        val elsewhere = NodeKey.generate()

        val other = Admission.Record.make
          (Admit, stranger.fingerprint, stranger.publicKey, now + 4, elsewhere)

        (other.verifies(elsewhere.publicKey), withRecord(other).members.defines(stranger.fingerprint))

      . assert(_ == (true, false))

      test(m"A set renders and parses back whole"):
        Admission.Set.parse(admitted.render).records.map(_.id)
      . assert(_ == admitted.records.map(_.id))

      test(m"A tampered record does not verify"):
        val tampered = genesis.copy(body = utf8Codepage.encoded(t"${genesis.body.utf8}x"))
        tampered.verifies(zoneKey.publicKey)

      . assert(!_)

    supervise:
      val seeds = members.map(_.url)

      val writers = List(writer.publicKey)

      members.each: member =>
        val config = member.config(seeds, zoneKey.publicKey, writers, Unset)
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
        val childZone = NodeKey.generate()
        val childGenesis = admit(child, now, childZone)
        val config = child.config(List(), childZone.publicKey, writers, (a.url, zone))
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
        def file(api: List[(Text, Text)], extra: List[(Text, Text)]): Data = Fixtures.bytes(api, extra)
        def digest(data: Data): Text = ObjectKey.of(ObjectKey.Domain.Blob, data).hex

        val one = List((t"a/A.class", t"alpha one"))
        val two = one + List((t"a/B.class", t"beta"))
        val three = two + List((t"a/E.class", t"epsilon"))
        val other = List((t"a/C.class", t"gamma"))
        def docs(text: Text): List[(Text, Text)] = List((t"doc/readme.md", text))
        val name = t"example.com/library"
        val main = Names.mainStream
        val team = NodeKey.generate()

        // The `group` zone: one node, served, with the team's key as its writer.
        val g = new Member(tempStore(), NodeKey.generate(), freePort())
        val groupZone = NodeKey.generate()
        val groupGenesis = admit(g, now, groupZone)
        val group = groupZone.fingerprint

        g.node = ZoneNode
          ( g.store, g.key, g.config(List(), groupZone.publicKey, List(team.publicKey), Unset),
            Admission.Set(List(groupGenesis)) )

        g.start()

        // The `local` zone: in process, never served, its own key its only writer.
        val l = new Member(tempStore(), NodeKey.generate(), freePort())

        val local = ZoneNode
          ( l.store, l.key, l.config(List(), Unset, List(), (g.url, group)).trusting(l.key.publicKey),
            Admission.Set.empty.verified(Unset, l.key.fingerprint) )

        val client = tempStore()

        def toGroup(bytes: Data, intent: Names.Intent = Names.Intent()): Names.Record =
          Publishing.remote(client, g.url, team, bytes, name, intent)

        def groupHead: Optional[Text] = g.node.chain(name, main).last.let(_.id)

        // A record made by hand for a release, stating `grade` whatever its changes, with its
        // objects already put: what a writer who ignored the algebra would send.
        def forged(bytes: Data, grade: Optional[Grade], previous: Optional[Text]): Names.Record =
          val lira = Lira.read(bytes)
          val ingested = client.ingest(bytes)
          val api = lira.manifest.lineage.last.let(Names.hex(_)).or(t"")
          val envelope = ObjectKey.of(ObjectKey.Domain.PayloadBytes, lira.compressed).hex

          val made = Names.Record.make(name, main, api, ingested.manifestHex,
              Names.hex(lira.manifest.payload.hash), envelope, grade, List(api), previous, Unset, group,
              now, team)

          PeerClient.publish(g.url, team, made.manifestKey, client.fetch(Store.Tier.Manifest, ingested.manifestHex))
          PeerClient.publish(g.url, team, made.envelopeKey, lira.compressed)
          made

        test(m"A name is segments joined by dots and slashes"):
          List(t"example.com/library", t"a", t"a..b", t"/a", t"a/", t"A/b", t"a:b").map(Names.validName(_))
        . assert(_ == List(true, true, false, false, false, false, false))

        test(m"A stream is one kebab-case word beginning with a letter"):
          List(t"main", t"lts-1", t"1-lts", t"a/b", t"").map(Names.validStream(_))
        . assert(_ == List(true, true, false, false, false))

        test(m"A reference names a stream's head, or one release by the start of its hash"):
          List(t"example.com/library", t"example.com/library:lts-1", t"example.com/library#0123abcd",
              t"example.com/library#0123", t"example.com/library:1.8.7").map(Names.reference(_))

        . assert(_ == List((name, Names.Selector.Stream(main)), (name, Names.Selector.Stream(t"lts-1")),
            (name, Names.Selector.Release(t"0123abcd")), Unset, Unset))

        test(m"A record survives rendering and reading, and verifies by its writer alone"):
          val record = Names.Record.make(name, main, t"aa"*32, t"bb"*32, t"cc"*32, t"dd"*32, Grade.Minor,
              List(t"ff"*32, t"aa"*32), t"ee"*32, Unset, group, now, team)

          val back = Names.Record.parse(record.render)

          (back.let(_.id) == record.id, back.let(_.grade), back.let(_.satisfies.size),
              back.let(_.verifies(team.publicKey)), back.let(_.verifies(stranger.publicKey)))

        . assert(_ == (true, Grade.Minor, 2, true, false))

        test(m"A record whose text is altered no longer verifies"):
          val record = Names.Record.make(name, main, t"aa"*32, t"bb"*32, t"cc"*32, t"dd"*32, Grade.Minor,
              List(t"aa"*32), Unset, Unset, group, now, team)

          Names.Record.parse(record.render.sub(t"grade minor", t"grade patch")).let(_.verifies(team.publicKey))

        . assert(_ == false)

        val firstBytes = file(one, List())
        val first = toGroup(firstBytes)

        test(m"A name's first release has no grade, and satisfies its own API alone"):
          (first.grade, first.satisfies == List(first.api), first.previous, first.stream)
        . assert(_ == (Unset, true, Unset, main))

        test(m"A released file is the file that was built, byte for byte, and names no version"):
          val head = PeerClient.fetch(g.url, first.manifestKey).or(Data())
          val envelope = PeerClient.fetch(g.url, first.envelopeKey).or(Data())
          val back = Names.file(head, envelope)
          (digest(back) == digest(firstBytes), Lira.read(back).manifest.version.absent)

        . assert(_ == (true, true))

        test(m"A change outside the API is a patch, satisfying what its predecessor did"):
          val patch = toGroup(file(one, docs(t"first")))
          (patch.grade, patch.satisfies == first.satisfies, patch.previous == first.id)

        . assert(_ == (Grade.Patch, true, true))

        val minor = toGroup(file(two, List()))

        test(m"An addition to the API is a minor, satisfying its own API and its predecessor's"):
          (minor.grade, minor.satisfies == List(first.api, minor.api))
        . assert(_ == (Grade.Minor, true))

        test(m"A removal is refused unless a major is asked for"):
          capture[Lira.Error](toGroup(file(other, List()))).reason match
            case Lira.Error.Reason.UngradedSuccessor(_) => true
            case _                                     => false

        . assert(identity)

        val major = toGroup(file(other, List()), Names.Intent(major = true))

        test(m"A removal with --major is a major, satisfying its own API alone"):
          (major.grade, major.satisfies == List(major.api))
        . assert(_ == (Grade.Major, true))

        test(m"--patch refuses a release whose API has changed"):
          val changed = other + List((t"a/D.class", t"delta"))
          capture[NodeError](toGroup(file(changed, List()), Names.Intent(patch = true))).detail

        . assert(_.contains(t"--patch"))

        val lts = t"lts"
        val fork = Names.Selector.Release(minor.manifest.keep(12))
        val branched = toGroup(file(two, docs(t"lts")), Names.Intent(stream = lts, fork = fork))

        test(m"A new stream begins from the release it forks, and is graded against it"):
          (branched.grade, branched.base == minor.id, branched.previous, branched.satisfies == minor.satisfies)
        . assert(_ == (Grade.Patch, true, Unset, true))

        test(m"A stream takes changes of its own, whatever another stream has since taken"):
          val added = toGroup(file(three, List()), Names.Intent(stream = lts))
          (added.grade, added.satisfies.size, added.previous == branched.id, groupHead == major.id)

        . assert(_ == (Grade.Minor, 3, true, true))

        test(m"A stream that has releases cannot be begun again"):
          capture[NodeError](toGroup(file(two, docs(t"again")), Names.Intent(stream = lts, fork = fork))).detail
        . assert(_.contains(t"begun again"))

        test(m"A stream cannot fork from a release nobody can see"):
          val nowhere = Names.Selector.Release(t"0123456789ab")
          capture[NodeError](toGroup(file(two, docs(t"x")), Names.Intent(stream = t"other", fork = nowhere))).detail

        . assert(_.contains(t"fork from"))

        test(m"A release is not released twice in one stream"):
          capture[NodeError](toGroup(file(other, List()))).detail
        . assert(_.contains(t"already"))

        test(m"A publication by a stranger is refused"):
          capture[NodeError]:
            Publishing.remote(client, g.url, stranger, file(other, docs(t"x")), name, Names.Intent())

          . detail

        . assert(_.contains(t"403"))

        test(m"The zone derives the grade itself, and refuses a record that disagrees"):
          val record = forged(file(one, docs(t"forged")), Grade.Patch, groupHead)
          val reply = PeerClient.bind(g.url, record)
          (status(reply), reply.let(_.text.contains(t"major")).or(false))

        . assert(_ == (400, true))

        test(m"A record that does not name the chain's head is a conflict"):
          val record = forged(file(other, docs(t"stale")), Grade.Patch, Unset)
          status(PeerClient.bind(g.url, record))

        . assert(_ == 409)

        test(m"Each stream's chain is its releases in order"):
          (g.node.chain(name, main).map(_.grade), g.node.chain(name, lts).map(_.grade))
        . assert(_ == (List(Unset, Grade.Patch, Grade.Minor, Grade.Major), List(Grade.Patch, Grade.Minor)))

        test(m"Lost indexes are rebuilt from the records"):
          List(t"@chain.main", t"@chain.lts", t"@streams").each: index =>
            java.nio.file.Files.delete(java.nio.file.Path.of(t"${g.store.root.encode}/coord/$name/$index".s))

          val admission = g.node.admission

          (Names.streams(g.store, admission, name).size, Names.chain(g.store, admission, name, main).size,
              Names.chain(g.store, admission, name, lts).size)

        . assert(_ == (2, 4, 2))

        test(m"A view survives the wire"):
          PeerClient.view(g.url, name).let { view => (view.chains.size, view.zone, view.streams.size) }
        . assert(_ == (2, group, 2))

        test(m"A name resolves through the parent zone: a stream's head, or one release"):
          val view = local.view(name)

          (view.head(main).let(_.record.id) == major.id, view.head(lts).let(_.record.zone),
              view.resolve(Names.Selector.Release(first.manifest.keep(8))).let(_.record.id) == first.id)

        . assert(_ == (true, group, true))

        test(m"The release a name resolves to is fetched through the parent and is what it says"):
          val bytes = Publishing.file(first, local.fetch(first.manifestKey), local.fetch(first.envelopeKey))
          digest(bytes) == digest(firstBytes)

        . assert(identity)

        val mine = Publishing.local(local, file(other, docs(t"mine")), name, Names.Intent())

        test(m"A local release is graded against the outer zone's head, and names it as its base"):
          (mine.grade, mine.zone, mine.base == major.id, mine.previous, local.chain(name, main).size,
              g.node.chain(name, main).size)

        . assert(_ == (Grade.Patch, l.key.fingerprint, true, Unset, 1, 4))

        test(m"The local release is the stream's head, undiverged, until the outer zone moves"):
          local.view(name).head(main).let { resolution => (resolution.record.id, resolution.diverged) }
        . assert(_ == (mine.id, false))

        val theirs = toGroup(file(other, docs(t"theirs")))

        test(m"When the outer zone's stream moves on, its head wins, and the local one is flagged"):
          local.view(name).head(main).let { resolution => (resolution.record.id, resolution.displaced.let(_.id)) }
        . assert(_ == (theirs.id, mine.id))

        val again = Publishing.local(local, file(other, docs(t"mine again")), name, Names.Intent())

        test(m"The next local release is graded against the outer zone's later one, and leads again"):
          (again.base == theirs.id, again.previous == mine.id,
              local.view(name).head(main).let { resolution => (resolution.record.id, resolution.diverged) })

        . assert(_ == (true, true, (again.id, false)))

        def promote(record: Names.Record): Names.Record =
          Publishing.promote
            ( local.store, g.url, team, record, local.fetch(record.manifestKey).or(Data()),
              local.fetch(record.envelopeKey).or(Data()), Names.Intent() )

        val promoted = promote(again)

        test(m"A promoted release is the same file under a record of the wider zone's own"):
          (promoted.manifest == again.manifest, promoted.id == again.id, promoted.zone, promoted.grade,
              promoted.previous == theirs.id, promoted.verifies(team.publicKey))

        . assert(_ == (true, false, group, Grade.Patch, true, true))

        test(m"A promoted release is no divergence"):
          local.view(name).head(main).let { resolution => (resolution.record.id, resolution.diverged) }
        . assert(_ == (again.id, false))

        test(m"Promoting it again changes nothing"):
          (promote(again).id == promoted.id, g.node.chain(name, main).size)
        . assert(_ == (true, 6))

        test(m"A release whose stream moved on is promoted as it is, onto the wider zone's head"):
          val moved = promote(mine)
          (moved.manifest == mine.manifest, moved.payload == mine.payload, moved.previous == promoted.id)

        . assert(_ == (true, true, true))

        // The zone of three nodes: a name is bound by a majority's votes (design/naming.md §4).
        val shared = t"example.org/library"

        def toZone(member: Member, bytes: Data): Names.Record =
          Publishing.remote(client, member.url, writer, bytes, shared, Names.Intent())

        def chains: List[List[Text]] = members.map(_.node.chain(shared, main).map(_.id))
        val initial = toZone(a, file(one, List()))

        test(m"A name bound in a zone of several nodes is in every node's chain"):
          chains
        . assert(_ == List(List(initial.id), List(initial.id), List(initial.id)))

        test(m"Its certificate carries a majority's votes, and the other nodes hold it"):
          val certificates: List[Optional[Names.Certificate]] =
            b.store.keys().filter(_.domain == ObjectKey.Domain.Certificate).map: key =>
              b.store.getObject(key).let { data => Names.Certificate.parse(data.utf8) }

          certificates.compact.filter(_.record == initial.id).map: certificate =>
            (certificate.valid(admitted), certificate.voters(admitted).size >= 2)

        . assert(_ == List((true, true)))

        test(m"A certificate without a majority is not one"):
          val vote = Names.Certificate.vote(initial.id, a.key)
          val forgery = Names.Certificate.vote(initial.id, stranger)
          Names.Certificate(initial.id, zone, List(vote, forgery)).valid(admitted)

        . assert(!_)

        test(m"Any member takes the next publication"):
          (toZone(b, file(one, docs(t"from b"))).grade, chains.distinct.size)
        . assert(_ == (Grade.Patch, 1))

        test(m"A proposer that has been outbid bids again, higher"):
          val head: Optional[Text] = a.node.chain(shared, main).last.let(_.id)
          c.node.promise(shared, main, head, Names.Ballot(40, stranger.fingerprint))
          b.node.promise(shared, main, head, Names.Ballot(40, stranger.fingerprint))
          (toZone(a, file(one, docs(t"outbid"))).grade, chains.distinct.size)

        . assert(_ == (Grade.Patch, 1))

        // Nodes are stopped and started here rather than inside a test: starting one needs the
        // supervisor.
        c.stop()
        val added = toZone(a, file(two, List())).grade
        val behind = c.node.chain(shared, main).size
        c.start()
        c.node.pull(a.url)

        test(m"A majority is enough, and the node that missed it catches up by anti-entropy"):
          (added, behind, c.node.chain(shared, main).size)
        . assert(_ == (Grade.Minor, 3, 4))

        b.stop()
        c.stop()
        val refusal = capture[NodeError](toZone(a, file(two, docs(t"half way")))).detail
        b.start()
        c.start()

        test(m"Without a majority nothing is bound"):
          (refusal.contains(t"majority"), a.node.chain(shared, main).size)
        . assert(_ == (true, 4))

        // A record two of the three nodes have accepted, whose proposer then stopped: nobody
        // was told it was committed, and nobody may now choose another for its slot.
        val stranded: Names.Record =
          val view = a.node.view(shared)
          val head = view.head(main).let(_.record).or(panic(m"no head"))
          val previous = (head, a.node.release(head).or(panic(m"unreadable")))
          val bytes = file(two, docs(t"half way"))
          val dev = Lira.read(bytes)
          val derivation = Names.assign(shared, dev, Names.Intent(), previous)
          val ingested = client.ingest(bytes)
          val made = Publishing.record(shared, view, dev, ingested.manifestHex, main, derivation, head, writer)
          PeerClient.publish(a.url, writer, made.manifestKey, client.fetch(Store.Tier.Manifest, ingested.manifestHex))
          PeerClient.publish(a.url, writer, made.envelopeKey, dev.compressed)
          val ballot = Names.Ballot(90, a.key.fingerprint)
          a.node.promise(shared, main, made.previous, ballot)
          b.node.promise(shared, main, made.previous, ballot)
          a.node.accept(ballot, made)
          b.node.accept(ballot, made)
          made

        test(m"A record accepted but never committed is in no chain"):
          chains.map(_.size)
        . assert(_ == List(4, 4, 4))

        test(m"A publication left half way is finished by the next proposer, ahead of its own"):
          val outcome = capture[NodeError](toZone(c, file(two, docs(t"the next")))).detail
          (outcome.contains(t"meanwhile"), members.map(_.node.chain(shared, main).last.let(_.id)))

        . assert(_ == (true, List(stranded.id, stranded.id, stranded.id)))

        test(m"After which the next publication goes through"):
          toZone(c, file(two, docs(t"the next"))).grade
        . assert(_ == Grade.Patch)

        test(m"A pin is a name, perhaps a stream, and a manifest's hash; other lines are not read"):
          val text = t"local 1\npin example.com/library ${t"ab"*32}\npin example.com/library:lts ${t"cd"*32}\npin example.com/other ../other\nstore /tmp\n"
          Names.Pin.parse(text).map { pin => (pin.reference, pin.manifest) }

        . assert(_ == List((t"example.com/library:main", t"ab"*32), (t"example.com/library:lts", t"cd"*32)))

        test(m"A pinned reference is the release the store holds under that hash"):
          val store = tempStore()
          val bytes = file(one, docs(t"unpublished"))
          val ingested = store.ingest(bytes)
          digest(Publishing.pinned(store, Names.Pin(name, main, ingested.manifestHex))) == digest(bytes)

        . assert(identity)

        test(m"A pin to a release the store lacks is an error"):
          capture[NodeError](Publishing.pinned(tempStore(), Names.Pin(name, main, t"ab"*32))).detail
        . assert(_.contains(t"not in the store"))

        test(m"The parent line may give the parent zone an alias"):
          val dir = tempStore().root
          Lines.write(dir / "node.tel", Lines.bytes(t"lira-node 1\nparent http://up.example:7471 ${t"ab"*32} group\n"))
          NodeConfig.read(dir / "node.tel").parentAlias

        . assert(_ == t"group")

        g.stop()

      members.each(_.stop())
