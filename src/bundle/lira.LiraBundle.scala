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

import java.nio.file as jnf

import scala.jdk.CollectionConverters.IteratorHasAsScala

import ambience.systems.javaBaseSystem
import anticipation.*
import murmuration.{exists, filter, map}
import rudiments.order
import rudiments.sortingAlgorithms.timsort
import contingency.*
import gossamer.*
import anthology.*
import anthology.Toolchain.Universe
import anthology.Toolchain.Universe

// Reads compilation outputs into `LiraAssembler` section inputs. Each universe's section
// carries its IR alongside the TASTy interface files: the shared interface is stored once by
// the root section's tree, and files that differ between universes' compilations (the TASTy
// attributes a universe's flags pickle; never the run itself, since the compiler derives the
// TASTy UUID from the file's own content) surface as minimal overlays — while the atoms, which
// are semantic, stay identical (↯/a.1.8).
object LiraBundle:
  // Each universe knows its own LIRA section label and the filename suffixes of its stored
  // representations, so one method serves all three.
  def apply[universe <: Universe & Singleton: ValueOf](compilation: Compilation[universe])
  :   LiraAssembler.SectionInput raises Lira.Error =

    val universe: Universe = valueOf[universe]
    section(universe.section, compilation.out.encode, universe.suffixes)

  // The toolchain record for a compilation (§14): the compiler version and the
  // universe-selecting flags of its emission.
  def tool[universe <: Universe](version: Text)(using emission: Universe.Emission[universe])
  :   Lira.Manifest.Tool =

    Lira.Manifest.Tool(t"scala", version, emission.flags)

  private def section(universe: Text, out: Text, suffixes: List[Text])
  :   LiraAssembler.SectionInput raises Lira.Error =

    val root = jnf.Paths.get(out.s).nn

    def wanted(path: jnf.Path): Boolean =
      suffixes.exists: suffix => path.toString.endsWith(suffix.s)

    // The walk is a JDK stream; its paths cross to a native `List` here, at the boundary.
    val paths: List[jnf.Path] = jnf.Files.walk(root).nn.iterator.nn.asScala.to(List)

    val files: List[(TreePath, Data)] = paths.filter(wanted).map: path =>
      val relative = Text(root.relativize(path).nn.toString)
      val data = Array.unsafeFrozen(jnf.Files.readAllBytes(path).nn)
      (TreePath(relative), data)

    val content: List[(TreePath, Data)] = files.order(_(0).text.s)

    LiraAssembler.SectionInput(universe, content)
