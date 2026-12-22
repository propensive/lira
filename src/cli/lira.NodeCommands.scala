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
import environments.daemonClientEnvironment
import filesystemBackends.javaBaseFilesystem
import filesystemOptions.createParents
import filesystemOptions.deleteRecursively
import filesystemOptions.moveAtomically
import filesystemOptions.overwritePreexisting
import filesystemOptions.preserveSymlinks
import logging.silentLogging
import sortingAlgorithms.timsort
import systems.javaBaseSystem

// Command handlers for the node group (design/node.md §8): `serve`, `sync`, `node admit|retire|ls`
// and `key gen`. Relative paths resolve against the client's working directory, as everywhere.
// The default lives under the XDG config home, whose path is admissible by construction.
private def configPathOf(config: Optional[Text])(using cli: Cli): Path on Linux =
  config.let(clientPath(_)).or(unsafely(NodeConfig.defaultPath()))

private val zoneKeyRequired: Text = t"--zone-key <key-file> is required"

private def publicPath(keyFile: Path on Linux): Path on Linux =
  unsafely(t"${keyFile.encode}.pub".as[Path on Linux])

private def keyGen(file: Text)(using cli: Cli): Exit = command:
  given Stdio = cli.stdio
  val path = clientPath(file)
  val key = NodeKey.generate()
  NodeKey.save(path, key)
  NodeKey.savePublic(publicPath(path), key.publicKey)
  Out.println(t"wrote ${path.encode} and ${publicPath(path).encode}")
  Out.println(t"fingerprint ${key.fingerprint}")
  Exit.Ok

// The zone's key, which must be the one the configuration names: a record signed by any other
// would be dropped by every node that read it.
private def zoneKeyOf(settings: NodeConfig, key: NodeKey): NodeKey raises NodeError =
  val fingerprint: Text = key.fingerprint
  val named: Optional[Text] = settings.zoneKey.let(NodeKey.fingerprint(_))

  if named != fingerprint
  then abort(NodeError(t"the configuration's `zone` line does not name the key $fingerprint"))

  key

private def nodeAdmit(publicFile: Text, zoneKeyFile: Optional[Text], config: Optional[Text])
    (using cli: Cli)
:   Exit = command:

  given Stdio = cli.stdio
  val settings = NodeConfig.read(configPathOf(config))
  val zoneKeyPath = clientPath(zoneKeyFile.lest(NodeError(zoneKeyRequired)))
  val zoneKey = zoneKeyOf(settings, NodeKey.load(zoneKeyPath))
  val publicKey = NodeKey.loadPublic(clientPath(publicFile))
  val set = Admission.Set.load(settings.admissionFile)
  val fingerprint = NodeKey.fingerprint(publicKey)
  val now = soundness.now().long

  val record =
    Admission.Record.make(Admission.Kind.Admit, fingerprint, publicKey, now, zoneKey)

  Admission.Set.save(settings.admissionFile, set.merge(Admission.Set(List(record))))
  Out.println(t"admitted $fingerprint")
  Out.println(t"zone ${zoneKey.fingerprint}")
  Exit.Ok

private def nodeRetire(fingerprint: Text, zoneKeyFile: Optional[Text], config: Optional[Text])
    (using cli: Cli)
:   Exit = command:

  given Stdio = cli.stdio
  val settings = NodeConfig.read(configPathOf(config))
  val zoneKeyPath = clientPath(zoneKeyFile.lest(NodeError(zoneKeyRequired)))
  val zoneKey = zoneKeyOf(settings, NodeKey.load(zoneKeyPath))
  val set = Admission.Set.load(settings.admissionFile)
  val now = soundness.now().long

  val record =
    Admission.Record.make(Admission.Kind.Retire, fingerprint, Unset, now, zoneKey)

  Admission.Set.save(settings.admissionFile, set.merge(Admission.Set(List(record))))
  Out.println(t"retired $fingerprint")
  Exit.Ok

private def nodeList(config: Optional[Text])(using cli: Cli): Exit = command:
  given Stdio = cli.stdio
  val settings = NodeConfig.read(configPathOf(config))
  val own = nodeKey(settings).fingerprint
  val set = Admission.Set.load(settings.admissionFile).verified(settings.zoneKey, own)
  Out.println(t"zone ${set.zone.or(own)}")
  if settings.zoneKey.absent then Out.println(t"the zone names no key: it is this node's own")

  Out.println(t"quorum ${set.quorum} of ${set.members.size}")
  val members: List[Text] = set.members.keys.to[List]
  members.order(_.s).each { member => Out.println(t"member $member") }
  Exit.Ok

private def nodeCommand(arguments: List[Text], zoneKey: Optional[Text], config: Optional[Text])
    (using cli: Cli)
:   Exit =

  given Stdio = cli.stdio

  arguments match
    case List(t"admit", file)         => nodeAdmit(file, zoneKey, config)
    case List(t"retire", fingerprint) => nodeRetire(fingerprint, zoneKey, config)
    case List(t"ls")                  => nodeList(config)

    case _ =>
      Out.println(t"usage: lira node admit <public-key-file> --zone-key <key-file>")
      Out.println(t"       lira node retire <fingerprint> --zone-key <key-file>")
      Out.println(t"       lira node ls")
      Exit.Fail(1)

// Loads the node's key, generating one on first use so that `lira serve` can print the
// fingerprint the zone's key must admit.
private def nodeKey(settings: NodeConfig)(using Stdio)
:   NodeKey raises Io.Error raises NodeError =

  if settings.keyFile.existent() then NodeKey.load(settings.keyFile) else
    val key = NodeKey.generate()
    NodeKey.save(settings.keyFile, key)
    NodeKey.savePublic(publicPath(settings.keyFile), key.publicKey)
    Out.println(t"generated ${settings.keyFile.encode}")
    key

private def serveNode(config: Optional[Text])(using cli: Cli): Exit = command:
  given Stdio = cli.stdio
  val settings = NodeConfig.read(configPathOf(config))
  val key = nodeKey(settings)
  val admission =
    Admission.Set.load(settings.admissionFile).verified(settings.zoneKey, key.fingerprint)

  // A zone that names no key is this node's own, and needs no admission.
  if settings.zoneKey.present && !admission.member(key.fingerprint) then
    val publicKey = publicPath(settings.keyFile).encode
    Out.println(t"lira: this node, ${key.fingerprint}, is not admitted to the zone")
    Out.println(t"lira: run `lira node admit $publicKey --zone-key <key-file>`")
    Exit.Fail(1)
  else
    val node = ZoneNode(Store.default(), key, settings, admission)

    import threads.platformThreads
    import probates.awaitProbate
    // A thread per connection, not the reactor: a put blocks on its peers for up to `put-timeout`,
    // which must not stall a selector lane.
    import frontends.threadPerConnectionFrontend
    import webserverErrorPages.minimalErrorPage

    val stopped = java.util.concurrent.CountDownLatch(1)

    // Both signals are forwarded from the client the user is watching (Ethereal), so Ctrl-C
    // there stops the node here.
    trap:
      case _ =>
        stopped.countDown()
        Signal.Response.Accept

    import errorDiagnostics.emptyDiagnostics

    mitigate:
      case Httpd.Error(port)  => NodeError(t"could not listen on port $port")
      case Async.Error(reason) => NodeError(t"the server's supervisor failed: $reason")

    . protect:
        supervise:
          val service = SocketServer(settings.port, local = false).handle(node.response(request))
          node.start()
          val zone = node.zone.or(t"?")
          Out.println(t"lira: node ${key.fingerprint} serving zone $zone on port ${service.port}")
          stopped.await()
          node.stop()
          service.cancel()

    Exit.Ok

// One-shot anti-entropy from a peer into the local store: a zone's node catching up, or a
// cache being primed, are the same operation (design/tool.md §5).
private def sync(endpoint: Text, config: Optional[Text])(using cli: Cli): Exit = command:
  given Stdio = cli.stdio
  val path = configPathOf(config)

  val settings =
    if path.existent() then NodeConfig.read(path) else
      NodeConfig(t"127.0.0.1", 0, List(), path, List(endpoint), Unset,
          List(), Unset, 10000L, 15000L, 60000L, 268435456L, path)

  val key =
    if settings.keyFile.existent() then NodeKey.load(settings.keyFile) else NodeKey.generate()

  val node = ZoneNode(Store.default(), key, settings, Admission.Set.load(settings.admissionFile))
  val fetched = node.pull(endpoint)
  Out.println(t"fetched $fetched objects from $endpoint; root ${node.trie.rootHex}")
  Exit.Ok

// The node configuration, if this machine has one: `publish` and `fetch` are clients, and work
// without it when their flags name the node and the key.
private def settingsAt(path: Path on Linux): Optional[NodeConfig] raises Io.Error raises NodeError =
  if path.existent() then NodeConfig.read(path) else Unset

// A trailing slash on a node's URL would double the one the routes begin with.
private def endpointOf(url: Text): Text = if url.ends(t"/") then url.keep(url.length - 1) else url

// A key as it is printed, `lira/1:blob:<hex>`, or the bare hex of a blob, which is what a
// published file is.
private def objectKeyOf(text: Text): Optional[ObjectKey] =
  if ObjectKey.validHex(text) then ObjectKey(ObjectKey.Domain.Blob, text) else ObjectKey.parse(text)

// Publishes a file into a node's zone as one blob (design/node.md §8). The file is whatever
// bytes it is — a `.lira` file is not decomposed here; that belongs with naming — and its key is
// all that identifies it, so the key is what is printed.
private def publishFile
  ( file: Text, to: Optional[Text], writerFile: Optional[Text], config: Optional[Text] )
  ( using cli: Cli )
:   Exit = command:

  given Stdio = cli.stdio
  val settings = settingsAt(configPathOf(config))

  val endpoint = endpointOf:
    to.or(settings.let(_.parent).let(_(0))).lest:
      NodeError(t"--to <url> is required: no parent zone is configured")

  val keyFile = writerFile.let(clientPath(_)).or(settings.let(_.keyFile)).lest:
    NodeError(t"--writer <key-file> is required: no node key is configured")

  val writer = NodeKey.load(keyFile)
  val data = clientPath(file).read[Data]
  val key = ObjectKey.of(ObjectKey.Domain.Blob, data)
  Store.default().putObject(key, data)

  PeerClient.publish(endpoint, writer, key, data).lay(abort(NodeError(t"no answer from $endpoint"))):
    reply =>
      if reply.ok then
        Out.println(key.text)
        Exit.Ok
      else if reply.status == 503 then
        Out.println(key.text)
        Out.println(t"lira: $endpoint holds the object, but a majority of its zone does not yet")
        Exit.Fail(1)
      else
        abort(NodeError(t"$endpoint refused the object (${reply.status}): ${reply.text.trim}"))

// Fetches one object by key into the local store (design/node.md §8), from the store itself if
// it is already held, and writes it out if a file is named; otherwise its path in the store is
// printed.
private def fetchObject
  ( hash: Text, from: Optional[Text], out: Optional[Text], config: Optional[Text] )
  ( using cli: Cli )
:   Exit = command:

  given Stdio = cli.stdio
  val key = objectKeyOf(hash).lest(NodeError(t"$hash is not an object key or a blob's hash"))
  val store = Store.default()

  val data = store.getObject(key).or:
    val endpoint = endpointOf:
      from.or(settingsAt(configPathOf(config)).let(_.parent).let(_(0))).lest:
        NodeError(t"--from <url> is required: no parent zone is configured")

    val fetched = PeerClient.fetch(endpoint, key).lest:
      NodeError(t"$endpoint did not answer with ${key.text}")

    store.putObject(key, fetched)
    fetched

  out.let(clientPath(_)).lay(Out.println(store.objectPath(key.domain.tier, key.hex).encode)):
    target =>
      Lines.write(target, data)
      Out.println(t"wrote ${target.encode}")

  Exit.Ok

// ---- Names (design/naming.md §11) ------------------------------------------------------------

// Where a named command is aimed: this machine's own zone, worked on in process, or a node.
private enum ZoneTarget:
  case Local
  case Remote(endpoint: Text)

// `--to`/`--from` name a node outright; `--zone` names a zone this machine knows: `local`, or the
// alias its configuration gives the parent.
private def zoneTarget(zone: Optional[Text], url: Optional[Text], settings: Optional[NodeConfig])
:   ZoneTarget raises NodeError =

  url.let { url => ZoneTarget.Remote(endpointOf(url)) }.or:
    zone.lay(ZoneTarget.Local): zone =>
      if zone == t"local" then ZoneTarget.Local else
        val parent: Optional[Text] =
          settings.let { settings => if settings.parentAlias == zone then settings.parent.let(_(0)) else Unset }

        ZoneTarget.Remote:
          endpointOf(parent.lest(NodeError(t"$zone is not a zone this machine knows; name a node by its URL")))

// This machine's own zone, as a node that is not serving: the store, the configuration if there
// is one, and the machine's key — generated on first use — which is a writer here by definition.
private def localZone(store: Store, path: Path on Linux)(using Stdio)
:   ZoneNode raises Io.Error raises NodeError =

  val settings = settingsAt(path)
  val dir = path.parent.lest(NodeError(t"${path.encode} has no parent directory"))
  def beside(name: Text): Path on Linux = unsafely(t"${dir.encode}/$name".as[Path on Linux])

  val base = settings.or:
    NodeConfig(t"127.0.0.1", NodeConfig.defaultPort, List(), beside(t"node.key"), List(), Unset,
        List(), Unset, 10000L, 15000L, 60000L, 268435456L, beside(t"admission.tel"))

  val key = nodeKey(base)
  val admission = Admission.Set.load(base.admissionFile).verified(base.zoneKey, key.fingerprint)
  ZoneNode(store, key, base.trusting(key.publicKey), admission)

// Publishes a release under a name (design/naming.md §4, §5): the zone's visible releases decide
// what it is graded against, the algebra decides its grade, the file goes as it was built, and
// the release record — signed by the writer and put last — is what makes it published.
private def publishNamed
  ( file:       Text,
    name:       Text,
    zone:       Optional[Text],
    to:         Optional[Text],
    writerFile: Optional[Text],
    intent:     Names.Intent,
    config:     Optional[Text] )
  ( using cli: Cli )
:   Exit = command:

  given Stdio = cli.stdio
  if !Names.validName(name) then abort(NodeError(t"$name is not a name such as example.com/library"))
  val bytes = clientPath(file).read[Data]
  val settings = settingsAt(configPathOf(config))

  val bound: Names.Record = zoneTarget(zone, to, settings) match
    case ZoneTarget.Local =>
      Publishing.local(localZone(Store.default(), configPathOf(config)), bytes, name, intent)

    case ZoneTarget.Remote(endpoint) =>
      val keyFile = writerFile.let(clientPath(_)).or(settings.let(_.keyFile)).lest:
        NodeError(t"--writer <key-file> is required: no node key is configured")

      Publishing.remote(Store.default(), endpoint, NodeKey.load(keyFile), bytes, name, intent)

  describe(bound)
  Exit.Ok

// What a release record says, as every named command prints it.
private def describe(record: Names.Record)(using Stdio): Unit =
  Out.println(record.reference)
  Out.println(t"stream ${record.stream}")
  Out.println(t"grade ${Names.gradeText(record.grade)}")
  Out.println(t"record ${record.id}")
  Out.println(t"zone ${record.zone.or(t"-")}")
  Out.println(t"manifest ${record.manifestKey.text}")
  Out.println(t"payload ${record.payload}")

// A reference as it is written: `<name>`, `<name>:<stream>` or `<name>#<hash>`.
private def referenceOf(text: Text): (Text, Names.Selector) raises NodeError =
  Names.reference(text).lest:
    NodeError(t"$text is not a reference such as example.com/library, example.com/library:lts-1 or example.com/library#1a2b3c4d")

// Resolves a reference through the zones (design/naming.md §2, §7): the nearest zone answers
// for itself and its ancestors. With `fetching`, the release is brought into the store, checked
// against the record that named it, and written out if a file is named.
private def resolveName
  ( reference: Text,
    zone:      Optional[Text],
    from:      Optional[Text],
    out:       Optional[Text],
    fetching:  Boolean,
    config:    Optional[Text] )
  ( using cli: Cli )
:   Exit = command:

  given Stdio = cli.stdio
  val (name, selector) = referenceOf(reference)
  val pins = clientPath(t"local.tel")

  val pin: Optional[Names.Pin] =
    if !pins.existent() then Unset
    else Names.Pin.parse(pins.read[Data].utf8).seek { pin => pin.name == name && selector == Names.Selector.Stream(pin.stream) }

  pin.lay(resolveZones(name, selector, reference, zone, from, out, fetching, config)): pin =>
    val store = Store.default()
    val bytes = Publishing.pinned(store, pin)
    Out.println(pin.reference)
    Out.println(t"pinned ${pin.manifest}")
    Out.println(t"lira: ${pin.reference} is pinned by ${pins.encode}; no zone was asked")

    if fetching then
      out.let(clientPath(_)).lay(Out.println(store.objectPath(Store.Tier.Manifest, pin.manifest).encode)):
        file =>
          Lines.write(file, bytes)
          Out.println(t"wrote ${file.encode}")

    Exit.Ok

private def resolveZones
  ( name:      Text,
    selector:  Names.Selector,
    reference: Text,
    zone:      Optional[Text],
    from:      Optional[Text],
    out:       Optional[Text],
    fetching:  Boolean,
    config:    Optional[Text] )
  ( using cli: Cli )
:   Exit = command:

  given Stdio = cli.stdio
  val settings = settingsAt(configPathOf(config))
  val target = zoneTarget(zone, from, settings)

  val node: Optional[ZoneNode] = target match
    case ZoneTarget.Local => localZone(Store.default(), configPathOf(config))
    case _                => Unset

  val view: Names.View = target match
    case ZoneTarget.Remote(endpoint) =>
      PeerClient.view(endpoint, name).lest(NodeError(t"no answer from $endpoint"))

    case ZoneTarget.Local =>
      node.let(_.view(name)).or(Names.View(List()))

  val resolution = view.resolve(selector).lest(NodeError(t"nothing is published as $reference"))
  val record = resolution.record
  describe(record)

  resolution.displaced.let: displaced =>
    Out.println:
      t"lira: warning: ${displaced.reference} in zone ${displaced.zone.or(t"-")} (record ${displaced.id}) "
      + t"was released before ${record.streamReference} moved on outside it; it needs releasing again"

  if fetching then
    val store = Store.default()

    def held(key: ObjectKey): Optional[Data] = target match
      case ZoneTarget.Remote(endpoint) => store.getObject(key).or(PeerClient.fetch(endpoint, key))
      case ZoneTarget.Local            => node.let(_.fetch(key))

    val bytes = Publishing.file(record, held(record.manifestKey), held(record.envelopeKey))
    store.ingest(bytes)

    out.let(clientPath(_)).lay(Out.println(store.objectPath(Store.Tier.Manifest, record.manifest).encode)):
      file =>
        Lines.write(file, bytes)
        Out.println(t"wrote ${file.encode}")

  Exit.Ok

// Promotes a release from this machine's zone to a wider one (design/naming.md §5): the parent
// by default, or the zone or node named.
private def promoteName
  ( reference:  Text,
    zone:       Optional[Text],
    to:         Optional[Text],
    writerFile: Optional[Text],
    intent:     Names.Intent,
    config:     Optional[Text] )
  ( using cli: Cli )
:   Exit = command:

  given Stdio = cli.stdio
  val (name, selector) = referenceOf(reference)
  val settings = settingsAt(configPathOf(config))

  val endpoint: Text = zoneTarget(zone, to.or(if zone.absent then settings.let(_.parent).let(_(0)) else Unset), settings) match
    case ZoneTarget.Remote(endpoint) => endpoint
    case ZoneTarget.Local            => abort(NodeError(t"--to <url> is required: no parent zone is configured"))

  val keyFile = writerFile.let(clientPath(_)).or(settings.let(_.keyFile)).lest:
    NodeError(t"--writer <key-file> is required: no node key is configured")

  val node = localZone(Store.default(), configPathOf(config))

  // Only what this machine's own zone has released is its to promote.
  val own = Names.View(node.view(name).chains.filter(_.zone == node.zone))

  val record = own.resolve(selector).let(_.record).lest:
    NodeError(t"nothing is published as $reference in the local zone")

  val head = node.fetch(record.manifestKey).lest(NodeError(t"the manifest of $reference was not found"))
  val envelope = node.fetch(record.envelopeKey).lest(NodeError(t"the payload of $reference was not found"))
  val made = Publishing.promote(node.store, endpoint, NodeKey.load(keyFile), record, head, envelope, intent)
  describe(made)
  Exit.Ok
