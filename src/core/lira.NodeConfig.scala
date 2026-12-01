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
import filesystemBackends.javaBaseFilesystem
import filesystemOptions.createParents
import filesystemOptions.deleteRecursively
import filesystemOptions.moveAtomically
import filesystemOptions.overwritePreexisting
import filesystemOptions.preserveSymlinks
import logging.silentLogging

// Anything that stops a node from starting or a peer exchange from making sense: a config line
// that does not parse, a key file that is not one, a message that is malformed.
case class NodeError(detail: Text)(using Diagnostics) extends Error(m"node: $detail"):
  override def bolt: fulminate.Bolt = fulminate.Bolt(Lira.letter, 8, 3)

// Small text helpers shared by the node's files: every message and record on the wire is
// keyword-led lines (design/node.md §4), valid TEL text, rendered and read here by hand.
object Lines:
  def of(text: Text): scala.List[Text] =
    val parts = text.s.split("\n").nn

    scala.List.tabulate(parts.length) { index => parts(index).nn.tt }.filter(_.length > 0)

  // `keyword rest-of-line`; a keyword alone has an empty value.
  def split(line: Text): (Text, Text) =
    val string = line.s.trim.nn
    val space = string.indexOf(' ')
    if space < 0 then (string.tt, t"")
    else (string.substring(0, space).nn.tt, string.substring(space + 1).nn.trim.nn.tt)

  def words(text: Text): scala.List[Text] =
    val parts = text.s.trim.nn.split("\\s+").nn

    scala.List.tabulate(parts.length) { index => parts(index).nn.tt }.filter(_.length > 0)

  def hex(text: Text): Optional[Data] = safely(text.deserialize[Hex])

  def long(text: Text): Optional[Long] = safely(text.s.toLong)

  def bytes(text: Text): Data = codepages.utf8Codepage.encoded(text)

  // Writes a whole file, replacing what was there; a short write is an `Io.Error` like any other.
  def write(path: Path on Linux, data: Data): Unit raises Io.Error =
    path.create[File](CreateFlag.Parents, CreateFlag.Replace): handle ?=>
      mitigate:
        case error: Truncation.Error =>
          given Diagnostics = error.diagnostics
          Io.Error(path, Io.Error.Operation.Write, Io.Error.Reason.Physical)

      . protect(handle.write(Chain(data)))

// ML-DSA-65 keys for node, operator and writer identities (design/node.md §4), through the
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
    val hex = path.read[Data].utf8.s.trim.nn.tt
    NodeKey(Lines.hex(hex).lest(NodeError(t"${path.encode} is not a key file")))

  def save(path: Path on Linux, identity: NodeKey): Unit raises Io.Error =
    Lines.write(path, Lines.bytes(t"${identity.privateKey.serialize[Hex]}\n"))

  def loadPublic(path: Path on Linux): Data raises Io.Error raises NodeError =
    val hex = path.read[Data].utf8.s.trim.nn.tt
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
    var advertise = scala.List[Text]()
    var keyFile = child(dir, t"node.key")
    var seeds = scala.List[Text]()
    var operators = scala.List[Data]()
    var writers = scala.List[Data]()
    var parent: Optional[(Text, Text)] = Unset
    var putTimeout = 10000L
    var gossipInterval = 15000L
    var syncInterval = 60000L
    var maxObject = 268435456L
    var admissionFile = child(dir, t"admission.tel")

    def number(value: Text, what: Text): Long = Lines.long(value).lest(NodeError(t"bad $what $value"))

    def millis(value: Text): Long =
      val string = value.s

      if string.endsWith("ms") then number(string.dropRight(2).tt, t"duration")
      else if string.endsWith("s") then number(string.dropRight(1).tt, t"duration")*1000L
      else number(value, t"duration")

    def listenLine(value: Text, line: Text): Unit = Lines.words(value) match
      case scala.List(host, portText) =>
        listen = host
        port = number(portText, t"port").toInt

      case scala.List(host) =>
        listen = host

      case _ =>
        abort(NodeError(t"bad listen line: $line"))

    def parentLine(value: Text, line: Text): Unit = Lines.words(value) match
      case scala.List(url, zone) => parent = (url, zone)
      case _                     => abort(NodeError(t"bad parent line: $line"))

    Lines.of(path.read[Data].utf8).each: line =>
      if !line.starts(t"#") then Lines.split(line) match
        case (t"lira-node", _)           => ()
        case (t"listen", value)          => listenLine(value, line)
        case (t"advertise", value)       => advertise = advertise :+ value
        case (t"key", value)             => keyFile = resolve(value)
        case (t"seed", value)            => seeds = seeds :+ value
        case (t"operator", value)        => operators = operators :+ NodeKey.loadPublic(resolve(value))
        case (t"writer", value)          => writers = writers :+ NodeKey.loadPublic(resolve(value))
        case (t"admission", value)       => admissionFile = resolve(value)
        case (t"parent", value)          => parentLine(value, line)
        case (t"put-timeout", value)     => putTimeout = millis(value)
        case (t"gossip-interval", value) => gossipInterval = millis(value)
        case (t"sync-interval", value)   => syncInterval = millis(value)
        case (t"max-object", value)      => maxObject = number(value, t"size")
        case (keyword, _)                => abort(NodeError(t"unknown setting $keyword"))

    NodeConfig(listen, port, advertise, keyFile, seeds, operators, writers, parent, putTimeout,
        gossipInterval, syncInterval, maxObject, admissionFile)

case class NodeConfig
  ( listen:         Text,
    port:           Int,
    advertise:      scala.List[Text],
    keyFile:        Path on Linux,
    seeds:          scala.List[Text],
    operators:      scala.List[Data],
    writers:        scala.List[Data],
    parent:         Optional[(Text, Text)],
    putTimeout:     Long,
    gossipInterval: Long,
    syncInterval:   Long,
    maxObject:      Long,
    admissionFile:  Path on Linux )
