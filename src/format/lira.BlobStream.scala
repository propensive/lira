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

import anticipation.*
import contingency.*
import fulminate.*
import gossamer.*
import murmuration.to
import rudiments.*
import rudiments.sortingAlgorithms.timsort
import stratiform.*
import symbolism.*
import vacuous.*

import Lira.Error.Reason

// The blob stream of a `.lira` file (§8.2): a sequence of `uvarint(length) ++ bytes` records in
// ascending bytewise order of their blob hashes, with no duplicates. Hashes are never stored: a
// reader recomputes them while scanning, and that recomputation is the integrity check. Writing
// is deterministic: any permutation of the same blobs serializes identically.
//
// That is the canonical stream, which every identity is over. What a file *stores* is an
// arrangement of it (§8.1): the same records, in whatever order its producer found compressed
// best. `arrange` makes one and `canonical` restores the stream from one.
object BlobStream:
  private given Blob is Comparable =
    (left, right) => Comparison(Blob.compare(left.hash, right.hash))

  // The distinct blobs, in hash order.
  private def sorted(blobs: List[Data]): List[Blob] =
    val distinct = scala.collection.mutable.LinkedHashMap[Text, Blob]()

    blobs.each: data =>
      val hash = Lira.Hash(Lira.Hash.Domain.Blob, data).bytes
      distinct.getOrElseUpdate(Lira.Hash.text(hash), Blob(hash, data))

    distinct.values.to(List).sort

  private def serialize(blobs: List[Blob]): Data =
    val lengths: List[Data] = blobs.map: blob => Varint.encode(blob.data.length.toLong)

    val sizes: List[Int] =
      blobs.zip(lengths).map: (blob, length) => blob.data.length + length.length

    val total = sizes.total
    val buffer = Array.allocate[Byte](total)
    var offset = 0

    blobs.zip(lengths).each: (blob, length) =>
      System.arraycopy(Array.unsafeJvm(length), 0, buffer.raw, offset, length.length)
      offset += length.length
      System.arraycopy(Array.unsafeJvm(blob.data), 0, buffer.raw, offset, blob.data.length)
      offset += blob.data.length

    Array.freeze(buffer)

  def write(blobs: List[Data]): Data = serialize(sorted(blobs))

  // The same records as `write` gives, in the order they are to be stored (§8.1).
  def arrange(blobs: List[Data]): Data = serialize(Arrangement.order(sorted(blobs)))

  // The canonical stream of an arrangement: its records, sorted. Two records with one hash are
  // as invalid stored as they are in the stream (↯/a.1.3).
  def canonical(arranged: Data): Data raises Lira.Error =
    val found = records(arranged)
    var ordered = true
    var previous: Optional[Data] = Unset

    found.each: blob =>
      val before: Optional[Data] = previous
      before.let: hash => if Blob.compare(hash, blob.hash) >= 0 then ordered = false
      previous = blob.hash

    if ordered then arranged else
      val result = found.sort
      var last: Optional[Data] = Unset

      result.each: blob =>
        val before: Optional[Data] = last

        before.let: hash =>
          if Blob.compare(hash, blob.hash) == 0
          then abort(Lira.Error(Reason.InvalidBlobStream(t"two records have equal hashes")))

        last = blob.hash

      serialize(result)

  def read(data: Data): Blobstore raises Lira.Error =
    val blobs = records(data)
    var previous: Optional[Data] = Unset

    blobs.each: blob =>
      val before: Optional[Data] = previous

      before.let: hash =>
        val order = Blob.compare(hash, blob.hash)

        if order == 0
        then abort(Lira.Error(Reason.InvalidBlobStream(t"two records have equal hashes")))

        if order > 0
        then abort(Lira.Error(Reason.InvalidBlobStream(t"records are not in ascending hash order")))

      previous = blob.hash

    Blobstore(blobs)

  // The records of a stream or of an arrangement of one, in the order they are found.
  private def records(data: Data): List[Blob] raises Lira.Error =
    val blobs = scala.collection.mutable.ListBuffer[Blob]()
    var offset = 0

    while offset < data.length do
      val decoded =
        import errorDiagnostics.emptyDiagnostics

        mitigate:
          case _: Varint.Error =>
            Lira.Error(Reason.MalformedPayload(t"a record length is malformed"))

        . protect(Varint.decode(data, offset))

      val length = decoded.value

      if length > Int.MaxValue.toLong || decoded.next + length.toInt > data.length
      then abort(Lira.Error(Reason.MalformedPayload(t"a record overruns the end of the stream")))

      val content = Array.allocate[Byte](length.toInt)
      System.arraycopy(Array.unsafeJvm(data), decoded.next, content.raw, 0, length.toInt)
      val bytes = Array.freeze(content)
      blobs += Blob(Lira.Hash(Lira.Hash.Domain.Blob, bytes).bytes, bytes)
      offset = decoded.next + length.toInt

    blobs.to(List)
