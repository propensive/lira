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

private val operatorRequired: Text = t"--operator <key-file> is required"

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

private def nodeAdmit(publicFile: Text, operatorFile: Optional[Text], config: Optional[Text])
    (using cli: Cli)
:   Exit = command:

  given Stdio = cli.stdio
  val settings = NodeConfig.read(configPathOf(config))
  val operator = NodeKey.load(clientPath(operatorFile.lest(NodeError(operatorRequired))))
  val publicKey = NodeKey.loadPublic(clientPath(publicFile))
  val set = Admission.Set.load(settings.admissionFile)
  val fingerprint = NodeKey.fingerprint(publicKey)
  val now = soundness.now().long

  val record =
    Admission.Record.make(Admission.Kind.Admit, fingerprint, publicKey, now, operator, set.zone)

  val next = set.merge(Admission.Set(List(record)))
  Admission.Set.save(settings.admissionFile, next)
  Out.println(t"admitted $fingerprint")
  next.zone.let { zone => Out.println(t"zone $zone") }
  Exit.Ok

private def nodeRetire(fingerprint: Text, operatorFile: Optional[Text], config: Optional[Text])
    (using cli: Cli)
:   Exit = command:

  given Stdio = cli.stdio
  val settings = NodeConfig.read(configPathOf(config))
  val operator = NodeKey.load(clientPath(operatorFile.lest(NodeError(operatorRequired))))
  val set = Admission.Set.load(settings.admissionFile)
  if set.zone.absent then abort(NodeError(t"the zone has no genesis record yet"))
  val now = soundness.now().long

  val record =
    Admission.Record.make(Admission.Kind.Retire, fingerprint, Unset, now, operator, set.zone)

  Admission.Set.save(settings.admissionFile, set.merge(Admission.Set(List(record))))
  Out.println(t"retired $fingerprint")
  Exit.Ok

private def nodeList(config: Optional[Text])(using cli: Cli): Exit = command:
  given Stdio = cli.stdio
  val settings = NodeConfig.read(configPathOf(config))
  val set = Admission.Set.load(settings.admissionFile).verified(settings.operators)

  set.zone.let { zone => Out.println(t"zone $zone") }.or:
    Out.println(t"zone (none: no genesis record)")

  Out.println(t"quorum ${set.quorum} of ${set.members.size}")
  val members: List[Text] = set.members.keys.to[List]
  members.order(_.s).each { member => Out.println(t"member $member") }
  Exit.Ok

private def nodeCommand(arguments: List[Text], operator: Optional[Text], config: Optional[Text])
    (using cli: Cli)
:   Exit =

  given Stdio = cli.stdio

  arguments match
    case List(t"admit", file)         => nodeAdmit(file, operator, config)
    case List(t"retire", fingerprint) => nodeRetire(fingerprint, operator, config)
    case List(t"ls")                  => nodeList(config)

    case _ =>
      Out.println(t"usage: lira node admit <public-key-file> --operator <key-file>")
      Out.println(t"       lira node retire <fingerprint> --operator <key-file>")
      Out.println(t"       lira node ls")
      Exit.Fail(1)

// Loads the node's key, generating one on first use so that `lira serve` can print the
// fingerprint an operator must admit.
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
  val admission = Admission.Set.load(settings.admissionFile).verified(settings.operators)

  if !admission.member(key.fingerprint) then
    val publicKey = publicPath(settings.keyFile).encode
    Out.println(t"lira: this node, ${key.fingerprint}, is not admitted to the zone")
    Out.println(t"lira: run `lira node admit $publicKey --operator <key-file>`")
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
        SignalResponse.Accept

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
      NodeConfig(t"127.0.0.1", 0, List(), path, List(endpoint), List(),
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
