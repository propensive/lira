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
import denominative.nil
import hieroglyph.*
import murmuration.to
import rudiments.*
import stratiform.*
import turbulence.*
import vacuous.*

import Lira.Error.Reason

// The Atoms metadata blob (§10.4): one discipline's atom listing, one row per atom in ascending
// value-hash order, with the key in human-readable form for diagnostics (the key text
// participates in no hash, but it is what assembly-time reference resolution matches against).
object AtomsBlob:

  def encode(atomization: Atomization): Data =
    // The row text is built by a named `def` rather than inline in the `map` lambda: a `t"…"`
    // interpolation as a combinator lambda's direct body trips the `wildApprox` assertion.
    def row(atom: Atom): Text =
      t"atom ${atom.atomClass.keyword}  ${Lira.Hash.text(atom.valueHash)}  ${atom.key}"

    val rows: List[Text] = atomization.atoms.map(row)
    val body = rows.join(t"\n")
    val header = s"tel 1.0 ${Lira.Schemas.atomsSignature}\n\ndiscipline ${atomization.discipline}"
    val text = Text(if rows.nil then s"$header\n" else s"$header\n\n$body\n")
    codepages.utf8Codepage.encoded(text)

  def decode(data: Data): Atomization raises Lira.Error =
    import Tels.Decoder.validate

    val document =
      import errorDiagnostics.emptyDiagnostics

      mitigate:
        case Tel.Error(reason, _) =>
          Lira.Error(Reason.InvalidManifest(t"the atoms blob is invalid: $reason"))

      . protect:
          val tel = data.read[Tel]
          tel.validate(using Lira.Schemas.atoms, Lira.Validators.registry)
          tel

    val discipline =
      document.childCompounds.to[List].seek(_.keyword == t"discipline")
      . let: compound => atomTexts(compound).head
      . or(abort(badBlob(t"the discipline identifier is missing")))

    val rows = document.childCompounds.to[List].filter(_.keyword == t"atom")

    val atoms: List[Atom] = rows.map: compound =>
      val (className, hashText, key) = atomTexts(compound) match
        case List(className, hashText, key) => (className, hashText, key)
        case _ => abort(badBlob(t"an atom row does not have exactly three atoms"))

      val atomClass = Atom.Class.parse(className) match
        case atomClass: Atom.Class => atomClass
        case _                    => abort(badBlob(t"an atom class is malformed"))

      val hash =
        import errorDiagnostics.emptyDiagnostics

        mitigate:
          case Base256.Error(_) => badBlob(t"an atom hash is malformed")

        . protect(Base256.decodeStrict(hashText))

      Atom(key, atomClass, hash)

    var previous: Optional[Atom] = Unset

    atoms.each: atom =>
      previous.let: last =>
        if Blob.compare(last.valueHash, atom.valueHash) > 0
        then abort(badBlob(t"rows are not in ascending value-hash order"))

      previous = atom

    import errorDiagnostics.emptyDiagnostics

    mitigate:
      case Discipline.Error(_, reason) => badBlob(t"the listing is inconsistent: $reason")

    . protect(Atomization.of(discipline, atoms))

  private def badBlob(detail: Text): Lira.Error =
    import errorDiagnostics.emptyDiagnostics
    Lira.Error(Reason.InvalidManifest(t"the atoms blob is invalid: $detail"))

  private def atomTexts(compound: Tel.Compound): List[Text] =
    compound.atoms.to[List].sweep:
      case Tel.Atom.Inline(text, _)  => text
      case Tel.Atom.Source(text)     => text
      case Tel.Atom.Literal(_, text) => text
