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

// The admitted set of a zone (design/node.md §4): operator-signed `admit` and `retire` records,
// a two-phase set whose members are the quorum denominator. A record is the exact bytes of its
// body — keyword-led lines — signed by an operator key; its id is the `lira/1:admission` hash of
// those bytes, and the zone's id is the id of its genesis record, the one admit that names no
// zone. Every later record names the zone, so records from different zones never merge.
object Admission:
  val domain: Text = t"lira/1:admission"

  enum Kind:
    case Admit, Retire

    def text: Text = this match
      case Admit  => t"admit"
      case Retire => t"retire"

  object Record:
    private def body
      ( kind:      Kind,
        node:      Text,
        publicKey: Optional[Data],
        issued:    Long,
        operator:  Text,
        zone:      Optional[Text] )
    :   Text =

      val lines =
        scala.List(t"admission 1", t"kind ${kind.text}", t"node $node") ++
        publicKey.let { key => scala.List(t"key ${key.serialize[Hex]}") }.or(scala.List()) ++
        scala.List(t"issued $issued", t"operator $operator") ++
        zone.let { zone => scala.List(t"zone $zone") }.or(scala.List())

      lines.map { line => t"$line\n" }.foldLeft(t"")(_ + _)

    def make
      ( kind:      Kind,
        node:      Text,
        publicKey: Optional[Data],
        issued:    Long,
        operator:  NodeKey,
        zone:      Optional[Text] )
    :   Record =

      val text = body(kind, node, publicKey, issued, operator.fingerprint, zone)
      val bytes = Lines.bytes(text)
      Record(kind, node, publicKey, issued, operator.fingerprint, zone, bytes, operator.sign(bytes))

    // Reads one record from its rendering: every line before `signature` is the signed body,
    // byte for byte.
    def parse(text: Text): Optional[Record] =
      val lines = Lines.of(text)
      val bodyLines = lines.takeWhile { line => Lines.split(line)(0) != t"signature" }
      val signatureLine = lines.drop(bodyLines.length).headOption

      def kindOf(text: Text): Option[Kind] =
        if text == t"admit" then Some(Kind.Admit)
        else if text == t"retire" then Some(Kind.Retire)
        else None

      signatureLine.flatMap { line => Lines.hex(Lines.split(line)(1)).option }.map: signature =>
        val fields = bodyLines.map(Lines.split).toMap
        val bodyText = bodyLines.map { line => t"$line\n" }.foldLeft(t"")(_ + _)

        for
          kindText <- fields.get(t"kind")
          kind     <- kindOf(kindText)
          node     <- fields.get(t"node")
          issued   <- fields.get(t"issued").flatMap(Lines.long(_).option)
          operator <- fields.get(t"operator")
                   if fields.get(t"admission").contains(t"1")
        yield
          val key = fields.get(t"key").flatMap(Lines.hex(_).option).getOrElse(Unset)
          val zone = fields.get(t"zone").getOrElse(Unset)
          Record(kind, node, key, issued, operator, zone, Lines.bytes(bodyText), signature)

      . flatten.getOrElse(Unset)

  case class Record
    ( kind:      Kind,
      node:      Text,
      publicKey: Optional[Data],
      issued:    Long,
      operator:  Text,
      zone:      Optional[Text],
      body:      Data,
      signature: Data ):

    lazy val id: Text = Store.domainHash(domain, body).serialize[Hex]

    def render: Text = t"${body.utf8}signature ${signature.serialize[Hex]}\n"

    def verifies(operatorKey: Data): Boolean =
      NodeKey.fingerprint(operatorKey) == operator && NodeKey.verify(body, signature, operatorKey)

  object Set:
    val empty: Set = Set(scala.List())

    def parse(text: Text): Set =
      // A record begins at each `admission 1` line and runs to the next; lines before the first
      // belong to no record.
      val chunks = Lines.of(text).foldLeft(scala.List[scala.List[Text]]()): (chunks, line) =>
        if line == t"admission 1" then scala.List(line) :: chunks
        else if chunks.isEmpty then chunks
        else (line :: chunks.head) :: chunks.tail

      Set:
        chunks.reverse.flatMap: chunk =>
          Record.parse(chunk.reverse.map { line => t"$line\n" }.foldLeft(t"")(_ + _)).option.toList

    def load(path: Path on Linux): Set raises Io.Error =
      if path.existent() then parse(path.read[Data].utf8) else empty

    def save(path: Path on Linux, set: Set): Unit raises Io.Error =
      Lines.write(path, Lines.bytes(set.render))

  // A set renders as its records one after another; each begins with `admission 1`.
  case class Set(records: scala.List[Record]):
    lazy val genesis: Optional[Record] =
      records.filter { record => record.kind == Kind.Admit && record.zone.absent }
        . sortBy(_.issued).headOption.getOrElse(Unset)

    lazy val zone: Optional[Text] = genesis.let(_.id)

    // Retire wins over admit (two-phase); a retired node can be re-admitted only by a later
    // admit, so the comparison is by time of issue.
    lazy val members: scala.collection.immutable.Map[Text, Data] =
      records.groupBy(_.node).flatMap: (node, history) =>
        history.sortBy(_.issued).lastOption match
          case Some(record) if record.kind == Kind.Admit =>
            history.flatMap(_.publicKey.option).lastOption.map { key => (node, key) }

          case _ =>
            None

    def member(node: Text): Boolean = members.contains(node)
    def quorum: Int = members.size/2 + 1

    def merge(other: Set): Set =
      val known = records.map(_.id).toSet
      Set(records ++ other.records.filter { record => !known.contains(record.id) })

    // Keeps only records signed by a configured operator and belonging to this set's zone.
    def verified(operators: scala.List[Data]): Set =
      val signed = records.filter { record => operators.exists(record.verifies) }
      val zone = Set(signed).zone

      Set:
        signed.filter: record =>
          record.zone.absent && zone == record.id || record.zone == zone

    def render: Text = records.map(_.render).foldLeft(t"")(_ + _)
