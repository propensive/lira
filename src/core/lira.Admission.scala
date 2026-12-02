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
import sortingAlgorithms.timsort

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
        List[Optional[Text]]
          ( t"admission 1", t"kind ${kind.text}", t"node $node",
            publicKey.let { key => t"key ${key.serialize[Hex]}" }, t"issued $issued",
            t"operator $operator", zone.let { zone => t"zone $zone" } )

      lines.compact.map { line => t"$line\n" }.join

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
      val bodyLines = lines.keep { line => Lines.split(line)(0) != t"signature" }
      val signatureLine: Optional[Text] = lines.skip(bodyLines.size).head

      def kindOf(text: Text): Optional[Kind] =
        if text == t"admit" then Kind.Admit else if text == t"retire" then Kind.Retire else Unset

      // A field named twice has its last value.
      val pairs = bodyLines.map(Lines.split).reverse
      def field(name: Text): Optional[Text] = pairs.seek(_(0) == name).let(_(1))
      val bodyText = bodyLines.map { line => t"$line\n" }.join

      signatureLine.let { line => Lines.hex(Lines.split(line)(1)) }.let: signature =>
        if field(t"admission") != t"1" then Unset else
          field(t"kind").let(kindOf).let: kind =>
            field(t"node").let: node =>
              field(t"issued").let(Lines.long).let: issued =>
                field(t"operator").let: operator =>
                  Record(kind, node, field(t"key").let(Lines.hex), issued, operator, field(t"zone"),
                      Lines.bytes(bodyText), signature)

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
    val empty: Set = Set(List())

    def parse(text: Text): Set =
      // A record begins at each `admission 1` line and runs to the next; lines before the first
      // belong to no record.
      val chunks = Lines.of(text).fold(List[List[Text]]()): (chunks, line) =>
        if line == t"admission 1" then List(line) :: chunks else chunks match
          case chunk :: earlier => (line :: chunk) :: earlier
          case _                => chunks

      Set:
        chunks.reverse.map { chunk => Record.parse(chunk.reverse.map { line => t"$line\n" }.join) }
        . compact

    def load(path: Path on Linux): Set raises Io.Error =
      if path.existent() then parse(path.read[Data].utf8) else empty

    def save(path: Path on Linux, set: Set): Unit raises Io.Error =
      Lines.write(path, Lines.bytes(set.render))

  // A set renders as its records one after another; each begins with `admission 1`.
  case class Set(records: List[Record]):
    lazy val genesis: Optional[Record] =
      records.filter { record => record.kind == Kind.Admit && record.zone.absent }
      . order(_.issued).head

    lazy val zone: Optional[Text] = genesis.let(_.id)

    // Retire wins over admit (two-phase); a retired node can be re-admitted only by a later
    // admit, so the comparison is by time of issue.
    lazy val members: Map[Text, Data] =
      val admitted: List[Optional[(Text, Data)]] = records.map(_.node).distinct.map: node =>
        val history = records.filter(_.node == node).order(_.issued)

        history.last.let: record =>
          if record.kind != Kind.Admit then Unset
          else history.map(_.publicKey).compact.last.let { key => (node, key) }

      val present: List[(Text, Data)] = admitted.compact
      present.to[Map]

    def member(node: Text): Boolean = members.defines(node)
    def quorum: Int = members.size/2 + 1

    def merge(other: Set): Set =
      val known = records.map(_.id).to[soundness.Set]
      Set(records + other.records.filter { record => !known.has(record.id) })

    // Keeps only records signed by a configured operator and belonging to this set's zone.
    def verified(operators: List[Data]): Set =
      val signed = records.filter { record => operators.seek { key => record.verifies(key) }.present }
      val zone = Set(signed).zone

      Set:
        signed.filter: record =>
          record.zone.absent && zone == record.id || record.zone == zone

    def render: Text = records.map(_.render).join
