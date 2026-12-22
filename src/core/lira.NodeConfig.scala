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
import dysasymptotics.linearSize
import filesystemBackends.javaBaseFilesystem
import filesystemOptions.createParents
import filesystemOptions.deleteRecursively
import filesystemOptions.moveAtomically
import filesystemOptions.overwritePreexisting
import filesystemOptions.preserveSymlinks
import logging.silentLogging

// A configuration's lists are a few lines long.
import dysasymptotics.linearEdit

// Anything that stops a node from starting or a peer exchange from making sense: a config line
// that does not parse, a key file that is not one, a message that is malformed.
case class NodeError(detail: Text)(using Diagnostics) extends Error(m"node: $detail"):
  override def bolt: fulminate.Bolt = fulminate.Bolt(Lira.letter, 8, 3)

// Small text helpers shared by the node's files: every message and record on the wire is
// keyword-led lines (design/node.md §4), valid TEL text, rendered and read here by hand.
object Lines:
  def of(text: Text): List[Text] =
    text.cut(t"\n").filter(_.length > 0)

  // `keyword rest-of-line`; a keyword alone has an empty value.
  def split(line: Text): (Text, Text) =
    val trimmed = line.trim

    trimmed.offsetOf(t" ").lay((trimmed, t"")): space =>
      (trimmed.keep(space.n0), trimmed.skip(space.n0 + 1).trim)

  def words(text: Text): List[Text] =
    text.sub(t"\t", t" ").cut(t" ").filter(_.length > 0)

  def hex(text: Text): Optional[Data] = safely(text.deserialize[Hex])

  def long(text: Text): Optional[Long] = safely(text.as[Long])

  def bytes(text: Text): Data = codepages.utf8Codepage.encoded(text)

  // Writes a whole file, replacing what was there; a short write is an `Io.Error` like any other.
  def write(path: Path on Linux, data: Data): Unit raises Io.Error =
    path.create[File](CreateFlag.Parents, CreateFlag.Replace): handle ?=>
      mitigate:
        case error: Truncation.Error =>
          given Diagnostics = error.diagnostics
          Io.Error(path, Io.Error.Operation.Write, Io.Error.Reason.Physical)

      . protect(handle.write(Chain(data)))

// ML-DSA-65 keys for node, zone and writer identities (design/node.md §4), through the
// raw-`Data` face enigmatic gives `ManifestSigning`. Fingerprints are `lira/1:key` hashes of
// the SPKI encoding, written on the wire as lowercase hex.
object NodeKey:
  val scheme: enigmatic.MlDsa[65] =
    import gastronomy.providers.javaBaseProvider
    summon[enigmatic.MlDsa[65]]

  val algorithm: Text = t"ml-dsa-65"

  def fingerprint(publicKey: Data): Text =
    ManifestSigning.fingerprint(publicKey).bytes.serialize[Hex]

  def verify(data: Data, signature: Data, publicKey: Data): Boolean =
    try scheme.verify(data, signature, publicKey) catch case _: Exception => false

  def generate(): NodeKey = NodeKey(scheme.genKey())

  // A private key file is the raw key bytes in hex; its public half is derivable.
  def load(path: Path on Linux): NodeKey raises Io.Error raises NodeError =
    val hex = path.read[Data].utf8.trim
    NodeKey(Lines.hex(hex).lest(NodeError(t"${path.encode} is not a key file")))

  def save(path: Path on Linux, identity: NodeKey): Unit raises Io.Error =
    Lines.write(path, Lines.bytes(t"${identity.privateKey.serialize[Hex]}\n"))

  def loadPublic(path: Path on Linux): Data raises Io.Error raises NodeError =
    val hex = path.read[Data].utf8.trim
    Lines.hex(hex).lest(NodeError(t"${path.encode} is not a public key file"))

  def savePublic(path: Path on Linux, publicKey: Data): Unit raises Io.Error =
    Lines.write(path, Lines.bytes(t"${publicKey.serialize[Hex]}\n"))

case class NodeKey(privateKey: Data):
  lazy val publicKey: Data = NodeKey.scheme.privateToPublic(privateKey)
  lazy val fingerprint: Text = NodeKey.fingerprint(publicKey)
  def sign(data: Data): Data = NodeKey.scheme.sign(data, privateKey)

// A node's configuration (design/node.md §8), `~/.config/lira/node.tel` by default: one file
// with one role — this machine as a LIRA node. Keyword-led lines; paths resolve against the
// file's own directory.
object NodeConfig:
  val defaultPort: Int = 7471

  def defaultPath()(using Environment, System): Path on Linux raises Path.Error =
    Directories.configHome[Path on Linux] / "lira" / "node.tel"

  private def child(parent: Path on Linux, name: Text): Path on Linux =
    unsafely(t"${parent.encode}/$name".as[Path on Linux])

  def read(path: Path on Linux): NodeConfig raises Io.Error raises NodeError =
    val dir = path.parent.lest(NodeError(t"${path.encode} has no parent directory"))

    def resolve(name: Text): Path on Linux =
      if name.starts(t"/") then unsafely(name.as[Path on Linux]) else child(dir, name)

    var listen = t"0.0.0.0"
    var port = defaultPort
    var advertise = List[Text]()
    var keyFile = child(dir, t"node.key")
    var seeds = List[Text]()
    var zoneKey: Optional[Data] = Unset
    var writers = List[Data]()
    var parent: Optional[(Text, Text)] = Unset
    var parentAlias: Optional[Text] = Unset
    var putTimeout = 10000L
    var gossipInterval = 15000L
    var syncInterval = 60000L
    var maxObject = 268435456L
    var admissionFile = child(dir, t"admission.tel")

    def number(value: Text, what: Text): Long = Lines.long(value).lest(NodeError(t"bad $what $value"))

    def millis(value: Text): Long =
      if value.ends(t"ms") then number(value.keep(value.length - 2), t"duration")
      else if value.ends(t"s") then number(value.keep(value.length - 1), t"duration")*1000L
      else number(value, t"duration")

    def listenLine(value: Text, line: Text): Unit = Lines.words(value) match
      case List(host, portText) =>
        listen = host
        port = number(portText, t"port").toInt

      case List(host) =>
        listen = host

      case _ =>
        abort(NodeError(t"bad listen line: $line"))

    def parentLine(value: Text, line: Text): Unit = Lines.words(value) match
      case List(url, zone) =>
        parent = (url, zone)

      case List(url, zone, alias) =>
        parent = (url, zone)
        parentAlias = alias

      case _ =>
        abort(NodeError(t"bad parent line: $line"))

    Lines.of(path.read[Data].utf8).each: line =>
      if !line.starts(t"#") then Lines.split(line) match
        case (t"lira-node", _)           => ()
        case (t"listen", value)          => listenLine(value, line)
        case (t"advertise", value)       => advertise = advertise :+ value
        case (t"key", value)             => keyFile = resolve(value)
        case (t"seed", value)            => seeds = seeds :+ value
        case (t"zone", value)            => zoneKey = NodeKey.loadPublic(resolve(value))
        case (t"writer", value)          => writers = writers :+ NodeKey.loadPublic(resolve(value))
        case (t"admission", value)       => admissionFile = resolve(value)
        case (t"parent", value)          => parentLine(value, line)
        case (t"put-timeout", value)     => putTimeout = millis(value)
        case (t"gossip-interval", value) => gossipInterval = millis(value)
        case (t"sync-interval", value)   => syncInterval = millis(value)
        case (t"max-object", value)      => maxObject = number(value, t"size")
        case (keyword, _)                => abort(NodeError(t"unknown setting $keyword"))

    NodeConfig(listen, port, advertise, keyFile, seeds, zoneKey, writers, parent, putTimeout,
        gossipInterval, syncInterval, maxObject, admissionFile, parentAlias)

case class NodeConfig
  ( listen:         Text,
    port:           Int,
    advertise:      List[Text],
    keyFile:        Path on Linux,
    seeds:          List[Text],
    zoneKey:        Optional[Data],
    writers:        List[Data],
    parent:         Optional[(Text, Text)],
    putTimeout:     Long,
    gossipInterval: Long,
    syncInterval:   Long,
    maxObject:      Long,
    admissionFile:  Path on Linux,
    parentAlias:    Optional[Text] = Unset ):

  // The same node, with one more key allowed to write: how a machine's own key comes to be a
  // writer of its own zone when it is worked on in process (design/naming.md §2).
  def trusting(writer: Data): NodeConfig =
    NodeConfig(listen, port, advertise, keyFile, seeds, zoneKey, writer :: writers, parent,
        putTimeout, gossipInterval, syncInterval, maxObject, admissionFile, parentAlias)
