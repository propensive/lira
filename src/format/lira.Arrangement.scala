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
import murmuration.to
import rudiments.*

// The order a producer stores a payload's records in (§8.1). The blob stream is canonical —
// sorted by hash — and every identity is over that; but the records may be *stored* in any
// order, and the order decides how well they compress, because a compressor finds one record's
// bytes in another only while the other is still within its window. Hash order scatters like
// content at random. This order gathers it: each record is attached to the earlier record it
// shares most content with, and the resulting tree is written depth-first, so that a record
// follows what it resembles.
//
// Likeness is judged by winnowed fingerprints (`Winnowing`), not by names, so a renamed or
// moved file is found as readily as one that kept its path.
//
// Nothing here is normative: a reader restores hash order whatever it is given (§8.1), so the
// method and its constants may change between versions of the tool. It is deterministic — the
// records are taken in hash order, and every tie goes to the earlier — which is all §8.1 asks.
object Arrangement:
  // The records in the order they are to be stored. They are given in hash order.
  def order(sorted: List[Blob]): List[Blob] =
    val blobs = mutable.ArrayBuffer[Blob]()
    sorted.each: blob => blobs += blob
    val size = blobs.length
    val holders = mutable.HashMap[Long, mutable.ArrayBuffer[Int]]()
    val children = scala.Array.fill(size)(mutable.ArrayBuffer[Int]())
    val roots = mutable.ArrayBuffer[Int]()
    val votes = new scala.Array[Int](size)
    val voted = mutable.ArrayBuffer[Int]()
    var ordinal = 0

    while ordinal < size do
      val prints = Winnowing.fingerprints(blobs(ordinal).data)

      prints.foreach: print =>
        holders.get(print).foreach: earlier =>
          earlier.foreach: holder =>
            if votes(holder) == 0 then voted += holder
            votes(holder) += 1

      // The earlier record sharing most fingerprints, and of several, the first.
      var parent = -1

      voted.foreach: holder =>
        val more = parent < 0 || votes(holder) > votes(parent)
        if more || votes(holder) == votes(parent) && holder < parent then parent = holder

      voted.foreach: holder => votes(holder) = 0
      voted.clear()
      if parent < 0 then roots += ordinal else children(parent) += ordinal

      prints.foreach: print =>
        val known = holders.getOrElseUpdate(print, mutable.ArrayBuffer[Int]())
        if known.length < Winnowing.cap then known += ordinal

      ordinal += 1

    // Depth-first, a record before its children, and children in hash order.
    val result = mutable.ListBuffer[Blob]()
    val pending = mutable.ArrayBuffer[Int]()
    roots.reverseIterator.foreach: root => pending += root

    while pending.nonEmpty do
      val next = pending.remove(pending.length - 1)
      result += blobs(next)
      children(next).reverseIterator.foreach: child => pending += child

    result.to(List)
