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

import scala.collection.mutable

import anticipation.*
import rudiments.*
import vacuous.*

// How alike two byte strings are, judged without regard to their names, by winnowing (Schleimer,
// Wilkerson and Aiken, 2003): every `gram`-byte substring is hashed, and the least hash of each
// `span` consecutive ones is kept as a fingerprint, so that two strings sharing a run of
// `gram + span - 1` bytes share a fingerprint wherever in each the run falls. The more
// fingerprints two records share, the more of one a compressor will find in the other.
//
// It decides the order a payload's records are stored in (`Arrangement`, spec §8.1) and which
// record of a base release a changed record is encoded against (increment.md §8). Neither use is
// normative, so the method and its constants may change between versions of the tool.
object Winnowing:
  private val gram = 16
  private val span = 32

  // A fingerprint that very many records carry says little about any of them, and would cost a
  // vote for each: only the first few records to carry one are remembered for it.
  val cap = 64

  private val prime = 1099511628211L

  private def mix(hash: Long): Long = hash ^ (hash >>> 29)

  def fingerprints(data: Data): mutable.HashSet[Long] =
    val found = mutable.HashSet[Long]()
    val bytes: scala.Array[Byte] = Array.unsafeJvm(data)
    val size = bytes.length

    if size > 0 && size < gram then
      var hash = 0L
      var index = 0

      while index < size do
        hash = hash*prime + (bytes(index) & 0xff)
        index += 1

      found += mix(hash)
    else if size >= gram then
      // The hash of every `gram`-byte substring, rolled along the record.
      val count = size - gram + 1
      val hashes = new scala.Array[Long](count)
      var leading = 1L
      var index = 1

      while index < gram do
        leading *= prime
        index += 1

      var hash = 0L
      index = 0

      while index < gram do
        hash = hash*prime + (bytes(index) & 0xff)
        index += 1

      hashes(0) = mix(hash)
      index = 1

      while index < count do
        hash = (hash - (bytes(index - 1) & 0xff)*leading)*prime + (bytes(index + gram - 1) & 0xff)
        hashes(index) = mix(hash)
        index += 1

      // The least of each `span` consecutive hashes, the rightmost where several are equal.
      val width = if count < span then count else span
      var least = -1
      var end = width - 1

      while end < count do
        val start = end - width + 1

        if least < start then
          least = start
          var scan = start + 1

          while scan <= end do
            if hashes(scan) <= hashes(least) then least = scan
            scan += 1

          found += hashes(least)
        else if hashes(end) <= hashes(least) then
          least = end
          found += hashes(least)

        end += 1

    found

  // For each target, the base record sharing most fingerprints with it, as an ordinal into
  // `base`, or `Unset` where none shares any. Of several sharing equally many, the target's
  // `preferred` one if it is among them, and otherwise the first.
  def nearest(base: List[Blob], targets: List[(Blob, Optional[Int])]): List[Optional[Int]] =
    val holders = mutable.HashMap[Long, mutable.ArrayBuffer[Int]]()
    var size = 0

    base.each: blob =>
      val ordinal = size

      fingerprints(blob.data).foreach: print =>
        val known = holders.getOrElseUpdate(print, mutable.ArrayBuffer[Int]())
        if known.length < cap then known += ordinal

      size += 1

    val votes = new scala.Array[Int](size)
    val voted = mutable.ArrayBuffer[Int]()

    targets.map: (blob, preferred) =>
      fingerprints(blob.data).foreach: print =>
        holders.get(print).foreach: found =>
          found.foreach: holder =>
            if votes(holder) == 0 then voted += holder
            votes(holder) += 1

      var best = -1

      voted.foreach: holder =>
        val more = best < 0 || votes(holder) > votes(best)
        if more || votes(holder) == votes(best) && holder < best then best = holder

      val favoured: Int = preferred.or(-1)
      val known = best >= 0 && favoured >= 0 && favoured < size
      if known && votes(favoured) == votes(best) then best = favoured
      voted.foreach: holder => votes(holder) = 0
      voted.clear()
      val result: Optional[Int] = if best < 0 then Unset else best
      result
