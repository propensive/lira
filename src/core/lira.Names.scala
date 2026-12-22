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
import filesystemOptions.deleteRecursively

// The naming layer of design/naming.md: a zone releases an artifact under a coordinate by a
// writer-signed **release record**, and the records of one stream of one coordinate in one zone
// form a chain, each naming its predecessor. A record is the exact bytes of its rendering,
// stored as a self-verifying `lira/1:name` object, so it joins the zone's published set and
// replicates like anything else; its id is that object's hex.
//
// Nothing here writes to a release: the file a record names is the file that was built, byte for
// byte, and a release is the record alone. There are no version numbers. A record says where
// its release stands in a stream — after which record, at what grade — and which API states it
// satisfies, which is all that compatibility is decided on.
//
// Everything here is pure or works on a `Store`: the node (`ZoneNode`) and the in-process
// `local` zone (`NodeCommands`) both go through `assign`, `check` and the chain, so each policy
// — which release a new one is graded against, what a diverged stream resolves to — is stated
// once.
object Names:
  val mainStream: Text = t"main"

  private def separator(char: Char): Boolean = char == '/' || char == '.'
  private def letter(char: Char): Boolean = char >= 'a' && char <= 'z'
  private def kebab(char: Char): Boolean = letter(char) || (char >= '0' && char <= '9') || char == '-'

  // A coordinate is kebab-case segments joined by `/` or `.` (spec §14, `module-name`), which is
  // also what makes it safe as a relative path under the store.
  def validName(name: Text): Boolean =
    val chars = name.s
    def admissible(char: Char): Boolean = kebab(char) || separator(char)
    def doubled(index: Int): Boolean = separator(chars.charAt(index)) && separator(chars.charAt(index - 1))

    chars.length > 0 && chars.forall(admissible(_)) && !separator(chars.charAt(0))
    && !separator(chars.charAt(chars.length - 1)) && !(1 until chars.length).exists(doubled(_))

  // A stream is one kebab-case word beginning with a letter.
  def validStream(stream: Text): Boolean =
    val chars = stream.s
    chars.length > 0 && letter(chars.charAt(0)) && chars.forall(kebab(_))

  def hex(hash: Lira.Hash): Text = hash.bytes.serialize[Hex]

  // A manifest carries a bare module name and the domain lives at resolution (glossary,
  // *coordinate*): a release may be bound under its module name, or under that name in a domain.
  def names(name: Text, module: Text): Boolean = name == module || name.ends(t"/$module")

  // Where a release stands against the one before it in its stream; the first has no grade.
  def gradeText(grade: Optional[Grade]): Text = grade.lay(t"first"):
    case Grade.Patch => t"patch"
    case Grade.Minor => t"minor"
    case Grade.Major => t"major"

  private def gradeOf(text: Text): Optional[Grade] = text match
    case t"patch" => Grade.Patch
    case t"minor" => Grade.Minor
    case t"major" => Grade.Major
    case _        => Unset

  // What picks a release out of a coordinate's records: the head of a stream, or one release by
  // the leading digits of its manifest's hash — at least eight, and as many as make it the only
  // one.
  enum Selector:
    case Stream(stream: Text)
    case Release(prefix: Text)

    def text: Text = this match
      case Stream(stream)  => t":$stream"
      case Release(prefix) => t"#$prefix"

  object Selector:
    private def hexDigits(text: Text): Boolean =
      text.s.forall { char => (char >= '0' && char <= '9') || (char >= 'a' && char <= 'f') }

    // `<stream>` or `#<hex>`, as `--fork` takes it and as a reference ends.
    def parse(text: Text): Optional[Selector] =
      if text.starts(t"#") then
        val prefix = text.skip(1)
        if prefix.length >= 8 && prefix.length <= 64 && hexDigits(prefix) then Release(prefix) else Unset
      else if validStream(text) then Stream(text)
      else Unset

  // A reference as it is written: `<name>`, the head of its main stream; `<name>:<stream>`, the
  // head of another; `<name>#<hex>`, one release.
  def reference(text: Text): Optional[(Text, Selector)] =
    def named(name: Text, selector: Optional[Selector]): Optional[(Text, Selector)] =
      if validName(name) then selector.let((name, _)) else Unset

    text.cut(t"#") match
      case List(name, prefix) => named(name, Selector.parse(t"#$prefix"))
      case List(_)            => text.cut(t":") match
        case List(name)         => named(name, Selector.Stream(mainStream))
        case List(name, stream) => named(name, Selector.parse(stream))
        case _                  => Unset

      case _ => Unset

  object Record:
    val pragma: Text = t"name-record 2"

    private def body
      ( name:      Text,
        stream:    Text,
        api:       Text,
        manifest:  Text,
        payload:   Text,
        envelope:  Text,
        grade:     Optional[Grade],
        satisfies: List[Text],
        previous:  Optional[Text],
        base:      Optional[Text],
        zone:      Optional[Text],
        issued:    Long,
        writer:    Text )
    :   Text =

      val opening =
        List[Optional[Text]]
          ( pragma, t"name $name", t"stream $stream", t"api $api", t"manifest $manifest",
            t"payload $payload", t"envelope $envelope", t"grade ${gradeText(grade)}" )

      val closing =
        List[Optional[Text]]
          ( previous.let { id => t"previous $id" }, base.let { id => t"base $id" },
            zone.let { zone => t"zone $zone" }, t"issued $issued", t"writer $writer" )

      val lines = opening.compact + satisfies.map { api => t"satisfies $api" } + closing.compact
      lines.map { line => t"$line\n" }.join

    def make
      ( name:      Text,
        stream:    Text,
        api:       Text,
        manifest:  Text,
        payload:   Text,
        envelope:  Text,
        grade:     Optional[Grade],
        satisfies: List[Text],
        previous:  Optional[Text],
        base:      Optional[Text],
        zone:      Optional[Text],
        issued:    Long,
        writer:    NodeKey )
    :   Record =

      val text = body(name, stream, api, manifest, payload, envelope, grade, satisfies, previous,
          base, zone, issued, writer.fingerprint)

      val bytes = Lines.bytes(text)

      Record(name, stream, api, manifest, payload, envelope, grade, satisfies, previous, base,
          zone, issued, writer.fingerprint, bytes, writer.sign(bytes))

    // Reads one record from its rendering: every line before `signature` is the signed body,
    // byte for byte.
    def parse(text: Text): Optional[Record] =
      val lines = Lines.of(text)
      val bodyLines = lines.keep { line => Lines.split(line)(0) != t"signature" }
      val signatureLine: Optional[Text] = lines.skip(bodyLines.size).head
      val ordered = bodyLines.map(Lines.split)
      val pairs = ordered.reverse
      def field(name: Text): Optional[Text] = pairs.seek(_(0) == name).let(_(1))
      def hash(name: Text): Optional[Text] = field(name).let { hex => if ObjectKey.validHex(hex) then hex else Unset }
      val bodyText = bodyLines.map { line => t"$line\n" }.join
      val satisfies = ordered.filter(_(0) == t"satisfies").map(_(1))
      val grade: Optional[Grade] = field(t"grade").let(gradeOf(_))
      val graded: Boolean = grade.present || field(t"grade").let(_ == t"first").or(false)

      signatureLine.let { line => Lines.hex(Lines.split(line)(1)) }.let: signature =>
        if bodyLines.head != pragma || !graded || !satisfies.all(ObjectKey.validHex(_)) then Unset else
          field(t"name").let { name => if validName(name) then name else Unset }.let: name =>
            field(t"stream").let { stream => if validStream(stream) then stream else Unset }.let: stream =>
              hash(t"api").let: api =>
                hash(t"manifest").let: manifest =>
                  hash(t"payload").let: payload =>
                    hash(t"envelope").let: envelope =>
                      field(t"issued").let(Lines.long).let: issued =>
                        field(t"writer").let: writer =>
                          Record(name, stream, api, manifest, payload, envelope, grade, satisfies,
                              field(t"previous"), field(t"base"), field(t"zone"), issued, writer,
                              Lines.bytes(bodyText), signature)

  case class Record
    ( name:      Text,
      stream:    Text,
      api:       Text,
      manifest:  Text,
      payload:   Text,
      envelope:  Text,
      grade:     Optional[Grade],
      satisfies: List[Text],
      previous:  Optional[Text],
      base:      Optional[Text],
      zone:      Optional[Text],
      issued:    Long,
      writer:    Text,
      body:      Data,
      signature: Data ):

    def render: Text = t"${body.utf8}signature ${signature.serialize[Hex]}\n"
    lazy val bytes: Data = Lines.bytes(render)
    lazy val key: ObjectKey = ObjectKey.of(ObjectKey.Domain.Name, bytes)
    def id: Text = key.hex
    def manifestKey: ObjectKey = ObjectKey(ObjectKey.Domain.ManifestBytes, manifest)
    def envelopeKey: ObjectKey = ObjectKey(ObjectKey.Domain.PayloadBytes, envelope)

    // The one release, however the stream moves on: the name and the first of its manifest's hash.
    def reference: Text = t"$name#${manifest.keep(12)}"
    def streamReference: Text = t"$name:$stream"

    def verifies(writerKey: Data): Boolean =
      NodeKey.fingerprint(writerKey) == writer && NodeKey.verify(body, signature, writerKey)

    // What a record says of a release must be what the release says of itself.
    def describes(lira: Lira): Boolean =
      lira.manifest.lineage.last.let(hex(_) == api).or(false)
      && hex(lira.manifest.payload.hash) == payload
      && ObjectKey.of(ObjectKey.Domain.PayloadBytes, lira.compressed).hex == envelope

  // One zone's records for one stream of a coordinate, oldest first.
  case class Chain(zone: Optional[Text], stream: Text, records: List[Record]):
    def head: Optional[Record] = records.last

    // Whether this chain goes on from a record of a zone outside it: one of its records was
    // graded against that record, or is the very release that record names — a promotion, seen
    // from inside.
    def continues(outer: Record): Boolean =
      records.exists { record => record.base.let(_ == outer.id).or(false) || record.manifest == outer.manifest }

  // What a reference resolves to: the record, and — when an outer zone's stream has moved on
  // from the point a nearer zone's releases were made against (design/naming.md §6) — the nearer
  // head that lost, which needs releasing again.
  case class Resolution(record: Record, displaced: Optional[Record]):
    def diverged: Boolean = displaced.present

  object View:
    // The wire form: each chain behind a `chain <zone> <stream>` line, the answering zone's own
    // chains first.
    def parse(text: Text): View =
      var chains: List[Chain] = List()
      var zone: Optional[Text] = Unset
      var stream: Text = mainStream
      var records: List[Record] = List()
      var lines: List[Text] = List()
      var open = false

      def close(): Unit =
        if open then chains = Chain(zone, stream, records.reverse) :: chains
        records = List()

      Lines.of(text).each: line =>
        Lines.split(line) match
          case (t"chain", value) =>
            close()

            Lines.words(value) match
              case List(id, name) =>
                zone = if id == t"-" then Unset else id
                stream = name
                open = true

              case _ =>
                open = false

          case (t"signature", _) =>
            Record.parse((line :: lines).reverse.map { line => t"$line\n" }.join).let: record =>
              records = record :: records

            lines = List()

          case _ =>
            lines = line :: lines

      close()
      View(chains.reverse)

  // The chains visible from a zone: its own, one per stream and first, then each ancestor's,
  // nearest zone first.
  case class View(chains: List[Chain]):
    def render: Text =
      chains.map: chain =>
        t"chain ${chain.zone.or(t"-")} ${chain.stream}\n${chain.records.map(_.render).join}"

      . join

    def zone: Optional[Text] = chains.head.let(_.zone)
    def records: List[Record] = chains.flatMap(_.records)
    def streams: List[Text] = chains.filter(!_.records.nil).map(_.stream).distinct

    // The viewing zone's own chain for a stream.
    def own(stream: Text): Optional[Chain] =
      chains.seek { chain => chain.zone == zone && chain.stream == stream }

    // The head of a stream. Walking from the outermost zone inward, a nearer zone's head stands
    // for the stream when its chain goes on from the outer head, and loses to it when it does
    // not: the outer stream moved on after the nearer releases were made, and the most recent
    // wins (decision 8).
    def head(stream: Text): Optional[Resolution] =
      chains.filter(_.stream == stream).reverse.fold[Optional[Resolution]](Unset): (outer, chain) =>
        chain.head.lay(outer): inner =>
          outer.lay(Resolution(inner, Unset)): outer =>
            if chain.continues(outer.record) then Resolution(inner, Unset)
            else Resolution(outer.record, inner)

    // The releases whose manifest's hash begins as given, nearest first, one record for each.
    def releases(prefix: Text): List[Record] =
      records.filter(_.manifest.starts(prefix)).fold(List[Record]()): (found, record) =>
        if found.exists(_.manifest == record.manifest) then found else found + List(record)

    def resolve(selector: Selector): Optional[Resolution] raises NodeError = selector match
      case Selector.Stream(stream) =>
        head(stream)

      case Selector.Release(prefix) =>
        releases(prefix) match
          case List()       => Unset
          case List(record) => Resolution(record, Unset)
          case several      => abort(NodeError(t"#$prefix is the start of ${several.size} releases; give more of it"))

    def record(id: Text): Optional[Record] = records.seek(_.id == id)

    // Whether some release visible here satisfies a required API state.
    def satisfies(api: Text): Boolean = records.exists(_.satisfies.has(api))

  // What the publisher asked for (decision 9): by default a patch or a minor onto the head of
  // the main stream; `major` permits a breaking release, `patch` requires an unchanged API,
  // `stream` names another stream, and `fork` says which release a new stream begins from.
  case class Intent
    ( major:  Boolean            = false,
      patch:  Boolean            = false,
      stream: Text               = mainStream,
      fork:   Optional[Selector] = Unset )

  // What the algebra says of a release against the one before it: its grade, its API state, and
  // the API states it satisfies — its own, and unless it broke with its predecessor, every one
  // its predecessor satisfied (spec §12.3).
  case class Derivation(grade: Optional[Grade], api: Text, satisfies: List[Text])

  def derive(release: Lira, previous: Optional[(Record, Lira)]): Derivation raises Lira.Error =
    val atoms = Verification.install(release).atomizations
    val api = hex(Snapshot(atoms))

    previous.lay(Derivation(Unset, api, List(api))): (record, lira) =>
      val grade = Grade.between(Verification.install(lira).atomizations, atoms)

      val satisfies =
        if grade == Grade.Major then List(api)
        else if record.satisfies.has(api) then record.satisfies
        else record.satisfies + List(api)

      Derivation(grade, api, satisfies)

  // The record a new release in a stream is graded against: the stream's head, or for a stream
  // with no release yet, the release `fork` names — if it names one.
  def predecessor(view: View, intent: Intent): Optional[Record] raises NodeError =
    val head = view.head(intent.stream).let(_.record)

    intent.fork.lay(head): fork =>
      if head.present
      then abort(NodeError(t"the stream ${intent.stream} has releases already, and cannot be begun again"))
      else view.resolve(fork).let(_.record).lest(NodeError(t"nothing is published as ${fork.text} to fork from"))

  // Grades a release for a stream: against `previous`, the record of `predecessor` and its
  // release, which the caller has loaded. Refused if the grade is more than the intent allows.
  def assign(name: Text, release: Lira, intent: Intent, previous: Optional[(Record, Lira)])
  :   Derivation raises Lira.Error raises NodeError =

    if !names(name, release.manifest.module)
    then abort(NodeError(t"the release is of module ${release.manifest.module}, which $name does not name"))

    if !validStream(intent.stream)
    then abort(NodeError(t"${intent.stream} is not a stream name such as main or lts-1"))

    val derivation = derive(release, previous)

    if derivation.grade == Grade.Major && !intent.major
    then abort(Lira.Error(Lira.Error.Reason.UngradedSuccessor(t"the release")))

    if intent.patch && derivation.grade.let(_ != Grade.Patch).or(false)
    then abort(NodeError(t"--patch was asked for, but the API has changed since the last release"))

    derivation

  // The record a zone must have graded a proposed record against (design/naming.md §4): the
  // head of its stream as the zone sees it, which the record names as its `base` unless it is
  // the zone's own; or, for a stream's first release, whichever visible record its `base` names.
  def expected(record: Record, view: View): Optional[Record] raises NodeError =
    val head: Optional[Record] = view.head(record.stream).let(_.record)

    head match
      case head: Record =>
        val own = record.previous.let(_ == head.id).or(false)
        val named: Optional[Text] = if own then record.previous else record.base

        if named.let(_ == head.id).or(false) && (!own || record.base.absent) then head
        else abort(NodeError(t"the record was not graded against the head of ${record.streamReference}"))

      case _ =>
        record.base.let: base =>
          view.record(base).lest(NodeError(t"the record forks from a release this zone cannot see"))

  // The receiving zone's own derivation (design/naming.md §4): a record is accepted only if the
  // release is what it says, and grading it against `previous` — the record of `expected` and
  // its release — gives exactly the grade and the satisfied API states it states. A major is
  // permitted here: the writer signed for it. Every API state the release requires of another
  // module must be satisfied by a release visible from this zone: `required` is the zone's view
  // of each such module.
  def check
    ( record:    Record,
      lira:      Lira,
      previous:  Optional[(Record, Lira)],
      published: List[Lira.Manifest],
      required:  List[(Text, View)] )
  :   Unit raises Lira.Error raises NodeError =

    if !record.describes(lira)
    then abort(NodeError(t"the record does not describe the release it names"))

    if !names(record.name, lira.manifest.module)
    then abort(NodeError(t"the release is of module ${lira.manifest.module}, which ${record.name} does not name"))

    val derivation = derive(lira, previous)

    if derivation.grade != record.grade
    then abort(NodeError(t"this release is ${gradeText(derivation.grade)} by its changes, not ${gradeText(record.grade)}"))

    if derivation.satisfies != record.satisfies
    then abort(NodeError(t"the record does not state the API states this release satisfies"))

    Buildpath.tagged(lira.manifest, published)

    lira.manifest.dependency.each: dependency =>
      // ↯/a.1.18: a release pinned to an exact build of a dependency is not for release.
      val build: Optional[Lira.Hash] = dependency.build
      build.let { _ => abort(Lira.Error(Lira.Error.Reason.BuildPinned(dependency.module))) }

      // ↯/a.1.19: what it requires must be satisfied by something released here or outside.
      val api = hex(dependency.api)

      if !required.seek(_(0) == dependency.module).let(_(1).satisfies(api)).or(false)
      then abort(Lira.Error(Lira.Error.Reason.UnpublishedDependency(dependency.module)))


  // ---- Quorum commit (design/naming.md §4) -----------------------------------------------------

  // A record is committed in a zone of several nodes when a majority of the admitted set has
  // voted for it, and their signatures over its id are its **certificate**: a self-verifying
  // object anyone who knows the admitted set can check. The votes are gathered by single-decree
  // Paxos on the slot after a chain's head, so two records can never both gain a majority there.
  object Certificate:
    def input(record: Text): Data = Store.domainHash(t"lira/1:name-vote", Lines.bytes(record))
    def vote(record: Text, node: NodeKey): (Text, Data) = (node.fingerprint, node.sign(input(record)))

    def parse(text: Text): Optional[Certificate] =
      val pairs = Lines.of(text).map(Lines.split)
      def field(name: Text): Optional[Text] = pairs.seek(_(0) == name).let(_(1))

      val votes: List[Optional[(Text, Data)]] = pairs.filter(_(0) == t"vote").map: pair =>
        Lines.words(pair(1)) match
          case List(node, signature) => Lines.hex(signature).let((node, _))
          case _                     => Unset

      if field(t"certificate") != t"1" then Unset
      else field(t"record").let(Certificate(_, field(t"zone"), votes.compact))

  case class Certificate(record: Text, zone: Optional[Text], votes: List[(Text, Data)]):
    def render: Text =
      val lines = List[Optional[Text]](t"certificate 1", t"record $record", zone.let { zone => t"zone $zone" })
      val voteLines = votes.map { (node, signature) => t"vote $node ${signature.serialize[Hex]}" }
      (lines.compact + voteLines).map { line => t"$line\n" }.join

    lazy val bytes: Data = Lines.bytes(render)
    lazy val key: ObjectKey = ObjectKey.of(ObjectKey.Domain.Certificate, bytes)

    // The members whose votes verify, each counted once.
    def voters(admission: Admission.Set): List[Text] =
      votes.map(_(0)).distinct.filter: node =>
        admission.members.at(node).lay(false): publicKey =>
          votes.exists { vote => vote(0) == node && NodeKey.verify(Certificate.input(record), vote(1), publicKey) }

    def valid(admission: Admission.Set): Boolean =
      zone == admission.zone && voters(admission).size >= admission.quorum

  object Ballot:
    def parse(text: Text): Optional[Ballot] = Lines.words(text) match
      case List(counter, node) => Lines.long(counter).let(Ballot(_, node))
      case _                   => Unset

  case class Ballot(counter: Long, node: Text):
    def text: Text = t"$counter $node"
    def exceeds(other: Ballot): Boolean =
      counter > other.counter || counter == other.counter && node.s.compareTo(other.node.s) > 0

  // A ballot and the record proposed, or already accepted, under it — as an accept request
  // carries them, and as a promise reports what its node had accepted.
  object Proposal:
    def render(accepted: Optional[(Ballot, Record)]): Text =
      accepted.lay(t"promised\n") { (ballot, record) => t"ballot ${ballot.text}\n${record.render}" }

    def parse(text: Text): Optional[(Ballot, Record)] =
      Lines.of(text).head.let(Lines.split(_)).let: first =>
        if first(0) != t"ballot" then Unset else
          Ballot.parse(first(1)).let: ballot =>
            text.offsetOf(Record.pragma).let { start => Record.parse(text.skip(start.n0)) }.let((ballot, _))

  // What a node has promised and accepted for the slot after `previous`; it is kept on disk, so
  // a restart does not let the node vote twice.
  case class Slot(previous: Optional[Text], promised: Optional[Ballot], accepted: Optional[(Ballot, Text)]):
    def render: Text =
      val lines = List[Optional[Text]]
        ( t"previous ${previous.or(t"-")}", promised.let { ballot => t"promised ${ballot.text}" },
          accepted.let { (ballot, record) => t"accepted ${ballot.text} $record" } )

      lines.compact.map { line => t"$line\n" }.join

  private def slotPath(store: Store, name: Text, stream: Text): Path on Linux =
    unsafely(t"${store.root.encode}/coord/$name/@slot.$stream".as[Path on Linux])

  // The slot after `head`; whatever was kept for an earlier slot is spent.
  def slot(store: Store, name: Text, stream: Text, head: Optional[Text]): Slot raises Io.Error =
    val path = slotPath(store, name, stream)

    val kept: Optional[Slot] =
      if !path.existent() then Unset else
        val pairs = Lines.of(path.read[Data].utf8).map(Lines.split)
        def field(name: Text): Optional[Text] = pairs.seek(_(0) == name).let(_(1))

        val accepted: Optional[(Ballot, Text)] = field(t"accepted").let: value =>
          Lines.words(value) match
            case List(counter, node, record) => Lines.long(counter).let { counter => (Ballot(counter, node), record) }
            case _                           => Unset

        field(t"previous").let: previous =>
          Slot(if previous == t"-" then Unset else previous, field(t"promised").let(Ballot.parse(_)), accepted)

    kept.let { slot => if slot.previous == head then slot else Unset }.or(Slot(head, Unset, Unset))

  def keep(store: Store, name: Text, stream: Text, slot: Slot): Unit raises Io.Error =
    Lines.write(slotPath(store, name, stream), Lines.bytes(slot.render))

  def record(store: Store, id: Text): Optional[Record] = load(store, id)

  // ---- Pins (design/naming.md §8) -------------------------------------------------------------

  // A pin says what a stream's head is on this checkout, whatever any zone says: `pin <name>
  // <hash>` or `pin <name>:<stream> <hash>` in the project's `local.tel`, the hash being the
  // manifest's. Lines of any other shape — the file has other records, and fury's pins name
  // paths and commits — are not ours to read.
  case class Pin(name: Text, stream: Text, manifest: Text):
    def reference: Text = t"$name:$stream"

  object Pin:
    def parse(text: Text): List[Pin] =
      val pins: List[Optional[Pin]] = Lines.of(text).map(Lines.split).filter(_(0) == t"pin").map: pair =>
        Lines.words(pair(1)) match
          case List(written, hash) if ObjectKey.validHex(hash) =>
            reference(written).let: (name, selector) =>
              selector match
                case Selector.Stream(stream) => Pin(name, stream, hash)
                case _                       => Unset

          case _ =>
            Unset

      pins.compact

  // ---- The chain in a store ------------------------------------------------------------------

  // The index stand-in (decision 4): the ids of one zone's chain for one stream of a coordinate,
  // oldest first, in a file of their own, and beside them the names of the coordinate's streams.
  // Both are caches of the records, checked against them on every read and rebuilt from them
  // when they do not hold up.
  private def indexPath(store: Store, name: Text, stream: Text): Path on Linux =
    unsafely(t"${store.root.encode}/coord/$name/@chain.$stream".as[Path on Linux])

  private def streamsPath(store: Store, name: Text): Path on Linux =
    unsafely(t"${store.root.encode}/coord/$name/@streams".as[Path on Linux])

  private def linked(records: List[Record]): Boolean =
    records.fold[(Boolean, Optional[Text])]((true, Unset)): (state, record) =>
      (state(0) && record.previous == state(1), record.id)

    . apply(0)

  private def load(store: Store, id: Text): Optional[Record] =
    if !ObjectKey.validHex(id) then Unset else
      safely[Io.Error | StoreError](store.getObject(ObjectKey(ObjectKey.Domain.Name, id)))
      . let { data => Record.parse(data.utf8) }

  // Every record this store holds for a coordinate in a zone. Where the zone has admitted
  // members, only a record with a valid certificate counts.
  private def held(store: Store, admission: Admission.Set, name: Text): List[Record] raises Io.Error =
    val zone = admission.zone
    val keys = store.keys()

    val certified: List[Text] =
      keys.filter(_.domain == ObjectKey.Domain.Certificate).map: key =>
        safely[Io.Error | StoreError](store.getObject(key)).let { data => Certificate.parse(data.utf8) }

      . compact.filter(_.valid(admission)).map(_.record)

    keys.filter(_.domain == ObjectKey.Domain.Name).map { key => load(store, key.hex) }
    . compact.filter: record =>
        record.name == name && record.zone == zone
        && (admission.members.size == 0 || certified.has(record.id))

  // Follows `previous` links from a stream's first record; records left over belong to no chain.
  private def rebuild(all: List[Record], stream: Text): List[Record] =
    val records = all.filter(_.stream == stream)

    def follow(chain: List[Record]): List[Record] =
      val head: Optional[Text] = chain.head.let(_.id)
      records.seek(_.previous == head).lay(chain) { next => follow(next :: chain) }

    follow(List()).reverse

  // The streams a coordinate has in this zone.
  def streams(store: Store, admission: Admission.Set, name: Text): List[Text] raises Io.Error =
    val path = streamsPath(store, name)

    if path.existent() then Lines.of(path.read[Data].utf8).filter(validStream(_)) else
      val found = held(store, admission, name).map(_.stream).distinct
      if !found.nil then Lines.write(path, Lines.bytes(found.map { stream => t"$stream\n" }.join))
      found

  private def note(store: Store, admission: Admission.Set, name: Text, stream: Text): Unit raises Io.Error =
    val known = streams(store, admission, name)

    if !known.has(stream)
    then Lines.write(streamsPath(store, name), Lines.bytes((known + List(stream)).map { stream => t"$stream\n" }.join))

  def chain(store: Store, admission: Admission.Set, name: Text, stream: Text)
  :   List[Record] raises Io.Error =

    val path = indexPath(store, name, stream)
    val zone = admission.zone

    val indexed: Optional[List[Record]] =
      if !path.existent() then Unset else
        val records = Lines.of(path.read[Data].utf8).map(load(store, _))
        if records.exists(_.absent) then Unset else records.compact

    def sound(records: List[Record]): Boolean =
      linked(records) && records.all { record => record.zone == zone && record.stream == stream }

    indexed.let { records => if sound(records) then records else Unset }.or:
      val records = rebuild(held(store, admission, name), stream)
      if !records.nil then index(store, admission, records)
      records

  // Forgets the index of a stream, so that the next reading rebuilds it: what a node does when a
  // record or a certificate reaches it by replication rather than by a commit.
  def invalidate(store: Store, admission: Admission.Set, name: Text, stream: Text): Unit raises Io.Error =
    note(store, admission, name, stream)
    val path = indexPath(store, name, stream)
    if path.existent() then path.delete()

  private def index(store: Store, admission: Admission.Set, records: List[Record]): Unit raises Io.Error =
    records.head.let: first =>
      note(store, admission, first.name, first.stream)

      Lines.write
        ( indexPath(store, first.name, first.stream),
          Lines.bytes(records.map { record => t"${record.id}\n" }.join) )

  // Appends a record already accepted to its chain's index; the record object itself is put by
  // the caller, which also publishes it into the zone's set.
  def extend(store: Store, admission: Admission.Set, records: List[Record], record: Record)
  :   Unit raises Io.Error =

    index(store, admission, records + List(record))

  // A release as a file again: the manifest head and the payload envelope, which is all a
  // `.lira` file is (design/tool.md §2.2).
  def file(head: Data, envelope: Data): Data =
    val buffer = Array.allocate[Byte](head.length + envelope.length)
    buffer.place(head, 0, 0, head.length)
    buffer.place(envelope, 0, head.length, envelope.length)
    Array.freeze(buffer)
