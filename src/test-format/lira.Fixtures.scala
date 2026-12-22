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

import scala.language.unsafeNulls

import anticipation.*
import contingency.*
import fulminate.*
import gossamer.*
import hieroglyph.*
import probably.*
import rudiments.*
import stratiform.*
import symbolism.*
import turbulence.*
import vacuous.*

import scala.unsafeExceptions.canThrowAny
import denominative.*
import proscenium.dysasymptotics.{linearAccess, linearSize}
import rudiments.sortingAlgorithms.timsort

import monotonous.*
import strategies.throwUnsafely
import errorDiagnostics.stackTracesDiagnostics
import alphabets.hexLowerCase
import Tel.given

// Test fixtures are a few entries long.
import proscenium.dysasymptotics.linearEdit

// Releases made to order for tests outside this module, which is compiled without capture
// checking and so can build them from loose bytes.
object Fixtures:
  // A release of `library` whose API is the first list and whose other content is the second:
  // adding to the first is a minor step, changing the second a patch, and removing from the
  // first a major one.
  def release(api: List[(Text, Text)], extra: List[(Text, Text)]): Lira = Lira.read(bytes(api, extra))

  // The same release as the bytes of its file.
  def bytes(api: List[(Text, Text)], extra: List[(Text, Text)]): Data =
    def encode(text: Text): Data = codepages.utf8Codepage.encoded(text)
    def hash(data: Data): Lira.Hash = Lira.Hash(Lira.Hash.Domain.Blob, data)
    val registry = Discipline.Registry(List())
    val apiItems = api.map { pair => (TreePath(pair(0)), encode(pair(1))) }
    val extraItems = extra.map { pair => (TreePath(pair(0)), encode(pair(1))) }
    val atomizations = registry.atomize(apiItems, Discipline.Context(t"jvm"))
    val atomsData = AtomsBlob.encode(atomizations.head.assume)

    val tree = Lira.Tree.of:
      (apiItems + extraItems).map { pair => TreeEntry(pair(0), hash(pair(1)).bytes) }

    val manifest = Lira.Manifest
      ( module    = t"library",
        lineage   = List(Snapshot(atomizations)),
        toolchain = List(Lira.Manifest.Tool(t"scala", t"3.9.0")),
        api       = List(Lira.Manifest.Api(t"opaque/1", hash(atomsData))),
        section   = List(Section(t"jvm", tree = hash(tree.encode))),
        payload   = Lira.Manifest.Payload(t"brotli", 0L, hash(encode(t"-"))) )

    val blobs = (apiItems + extraItems).map { pair => pair(1) }
    Lira.assemble(manifest, blobs :+ tree.encode :+ atomsData)
