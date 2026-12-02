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

// The naming layer of design/naming.md: a zone binds a coordinate and a derived version to one
// release by a writer-signed **name record**, and the records of one coordinate in one zone form
// a chain, each naming its predecessor. A record is the exact bytes of its rendering, stored as
// a self-verifying `lira/1:name` object, so it joins the zone's published set and replicates
// like anything else; its id is that object's hex.
//
// Everything here is pure or works on a `Store`: the node (`ZoneNode`) and the in-process
// `local` zone (`NodeCommands`) both go through `assign`, `check` and `commit`, so each policy
// — which release a new one is graded against, what a diverged version resolves to — is stated
// once.
object Names:
  val first: Semver = Semver(1, 0, 0)

  // A coordinate is kebab-case segments joined by `/` or `.` (spec §14, `module-name`), which is
  // also what makes it safe as a relative path under the store.
  def validName(name: Text): Boolean =
    val chars = name.s

    def separator(char: Char): Boolean = char == '/' || char == '.'

    def admissible(char: Char): Boolean =
      (char >= 'a' && char <= 'z') || (char >= '0' && char <= '9') || char == '-' || separator(char)

    def doubled(index: Int): Boolean = separator(chars.charAt(index)) && separator(chars.charAt(index - 1))

    chars.length > 0 && chars.forall(admissible(_)) && !separator(chars.charAt(0))
    && !separator(chars.charAt(chars.length - 1)) && !(1 until chars.length).exists(doubled(_))

  def version(text: Text): Optional[Semver] =
    safely(text.as[Semver]).let { version => if Versioning.numeric(version) then version else Unset }

  def before(left: Semver, right: Semver): Boolean =
    left.major < right.major || left.major == right.major
    && (left.minor < right.minor || left.minor == right.minor && left.patch < right.patch)

  def hex(hash: Lira.Hash): Text = hash.bytes.serialize[Hex]

  // A manifest carries a bare module name and the domain lives at resolution (glossary,
  // *coordinate*): a release may be bound under its module name, or under that name in a domain.
  def names(name: Text, module: Text): Boolean = name == module || name.ends(t"/$module")

  object Record:
    private def body
      ( name:     Text,
        version:  Semver,
        snapshot: Text,
        manifest: Text,
        payload:  Text,
        envelope: Text,
        previous: Optional[Text],
        base:     Optional[Text],
        zone:     Optional[Text],
        issued:   Long,
        writer:   Text )
    :   Text =

      val lines =
        List[Optional[Text]]
          ( t"name-record 1", t"name $name", t"version $version", t"snapshot $snapshot",
            t"manifest $manifest", t"payload $payload", t"envelope $envelope",
            previous.let { id => t"previous $id" }, base.let { id => t"base $id" },
            zone.let { zone => t"zone $zone" }, t"issued $issued", t"writer $writer" )

      lines.compact.map { line => t"$line\n" }.join

    def make
      ( name:     Text,
        version:  Semver,
        snapshot: Text,
        manifest: Text,
        payload:  Text,
        envelope: Text,
        previous: Optional[Text],
        base:     Optional[Text],
        zone:     Optional[Text],
        issued:   Long,
        writer:   NodeKey )
    :   Record =

      val text = body(name, version, snapshot, manifest, payload, envelope, previous, base, zone,
          issued, writer.fingerprint)

      val bytes = Lines.bytes(text)

      Record(name, version, snapshot, manifest, payload, envelope, previous, base, zone, issued,
          writer.fingerprint, bytes, writer.sign(bytes))

    // Reads one record from its rendering: every line before `signature` is the signed body,
    // byte for byte.
    def parse(text: Text): Optional[Record] =
      val lines = Lines.of(text)
      val bodyLines = lines.keep { line => Lines.split(line)(0) != t"signature" }
      val signatureLine: Optional[Text] = lines.skip(bodyLines.size).head
      val pairs = bodyLines.map(Lines.split).reverse
      def field(name: Text): Optional[Text] = pairs.seek(_(0) == name).let(_(1))
      def hash(name: Text): Optional[Text] = field(name).let { hex => if ObjectKey.validHex(hex) then hex else Unset }
      val bodyText = bodyLines.map { line => t"$line\n" }.join

      signatureLine.let { line => Lines.hex(Lines.split(line)(1)) }.let: signature =>
        if field(t"name-record") != t"1" then Unset else
          field(t"name").let { name => if validName(name) then name else Unset }.let: name =>
            field(t"version").let(version(_)).let: version =>
              hash(t"snapshot").let: snapshot =>
                hash(t"manifest").let: manifest =>
                  hash(t"payload").let: payload =>
                    hash(t"envelope").let: envelope =>
                      field(t"issued").let(Lines.long).let: issued =>
                        field(t"writer").let: writer =>
                          Record(name, version, snapshot, manifest, payload, envelope,
                              field(t"previous"), field(t"base"), field(t"zone"), issued, writer,
                              Lines.bytes(bodyText), signature)

  case class Record
    ( name:      Text,
      version:   Semver,
      snapshot:  Text,
      manifest:  Text,
      payload:   Text,
      envelope:  Text,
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
    def reference: Text = t"$name:$version"

    def verifies(writerKey: Data): Boolean =
      NodeKey.fingerprint(writerKey) == writer && NodeKey.verify(body, signature, writerKey)

    // What a record says of a release must be what the release says of itself.
    def describes(lira: Lira): Boolean =
      lira.manifest.version.let(_ == version).or(false)
      && lira.manifest.lineage.last.let(hex(_) == snapshot).or(false)
      && hex(lira.manifest.payload.hash) == payload
      && ObjectKey.of(ObjectKey.Domain.PayloadBytes, lira.compressed).hex == envelope

  // One zone's records for a coordinate, oldest first.
  case class Chain(zone: Optional[Text], records: List[Record]):
    def head: Optional[Record] = records.last

  // What a version resolves to: the record, and — when an outer zone's later binding displaced
  // a nearer one (design/naming.md §7) — the record that lost, which needs re-assigning.
  case class Resolution(record: Record, displaced: Optional[Record]):
    def diverged: Boolean = displaced.present

  object View:
    // The wire form: each zone's chain behind a `chain <zone>` line, nearest zone first.
    def parse(text: Text): View =
      var chains: List[Chain] = List()
      var zone: Optional[Text] = Unset
      var records: List[Record] = List()
      var lines: List[Text] = List()
      var open = false

      def close(): Unit =
        if open then chains = Chain(zone, records.reverse) :: chains
        records = List()

      Lines.of(text).each: line =>
        Lines.split(line) match
          case (t"chain", value) =>
            close()
            zone = if value == t"-" then Unset else value
            open = true

          case (t"signature", _) =>
            Record.parse((line :: lines).reverse.map { line => t"$line\n" }.join).let: record =>
              records = record :: records

            lines = List()

          case _ =>
            lines = line :: lines

      close()
      View(chains.reverse)

  // The chains visible from a zone, nearest first: its own, then each ancestor's.
  case class View(chains: List[Chain]):
    def render: Text =
      chains.map: chain =>
        t"chain ${chain.zone.or(t"-")}\n${chain.records.map(_.render).join}"

      . join

    // One resolution per bound version. Walking from the outermost zone inward, a nearer record
    // for a version already bound stands in for the outer one when it names the same manifest
    // (a promotion), and loses to it when it does not: an inner zone assigns against the outer
    // history it can see, so a clash means the outer binding came later, and the most recent
    // wins (decision 8).
    lazy val resolutions: List[Resolution] =
      chains.reverse.fold(List[Resolution]()): (bound, chain) =>
        chain.records.fold(bound): (bound, record) =>
          bound.seek(_.record.version == record.version).lay(Resolution(record, Unset) :: bound):
            outer =>
              val others = bound.filter(_.record.version != record.version)

              if outer.record.manifest == record.manifest then Resolution(record, Unset) :: others
              else Resolution(outer.record, record) :: others

    def resolve(version: Optional[Semver]): Optional[Resolution] = version match
      case version: Semver => resolutions.seek(_.record.version == version)
      case _               => latest(resolutions)

    def bound(version: Semver): Boolean = resolve(version).present

    private def latest(candidates: List[Resolution]): Optional[Resolution] =
      candidates.fold[Optional[Resolution]](Unset): (best, next) =>
        best.lay(next) { best => if before(best.record.version, next.record.version) then next else best }

    // The release a new one is graded against: the latest of all, or of the series `--onto`
    // names (a major, or a major and minor).
    def base(onto: Optional[Series]): Optional[Record] =
      latest(resolutions.filter { resolution => onto.lay(true)(_.holds(resolution.record.version)) })
      . let(_.record)

    // The release a given version must have been graded against: the latest one below it.
    def predecessor(version: Semver): Optional[Record] =
      latest(resolutions.filter { resolution => before(resolution.record.version, version) })
      . let(_.record)

    // The outermost zone's head for this coordinate, which an inner record names as its `base`.
    def outerHead: Optional[Record] = chains.skip(1).reverse.seek(!_.records.nil).let(_.head)

  object Series:
    def parse(text: Text): Optional[Series] = text.cut(t".") match
      case List(major)        => Lines.long(major).let(Series(_, Unset))
      case List(major, minor) => Lines.long(major).let { major => Lines.long(minor).let(Series(major, _)) }
      case _                  => Unset

  case class Series(major: Long, minor: Optional[Long]):
    def holds(version: Semver): Boolean =
      version.major == major && minor.lay(true)(_ == version.minor)

    def text: Text = minor.lay(t"$major") { minor => t"$major.$minor" }

  // What the publisher asked for (decision 9): by default a patch or a minor onto the latest
  // release; `major` permits a breaking release, `patch` requires an unchanged API, and `onto`
  // picks an older series to extend.
  case class Intent(major: Boolean = false, patch: Boolean = false, onto: Optional[Series] = Unset)

  // The version and lineage the algebra gives a release graded against `previous` (spec §12.5).
  // A coordinate's first release is 1.0.0 with a lineage of its own snapshot.
  def derive(release: Lira, previous: Optional[Lira], forceMajor: Boolean)
  :   (Semver, List[Lira.Hash], Optional[Grade]) raises Lira.Error =

    val atoms = Verification.install(release).atomizations
    val snapshot = Snapshot(atoms)

    previous match
      case previous: Lira =>
        val grade = Grade.between(Verification.install(previous).atomizations, atoms)

        val before =
          previous.manifest.version.or(abort(Lira.Error(Lira.Error.Reason.VersionRequired)))

        val lineage =
          Versioning.extendLineage(previous.manifest.lineage, snapshot, grade, forceMajor)

        (Versioning.expected(before, grade), lineage, grade)

      case _ =>
        (first, List(snapshot), Unset)

  // Assigns a release its version in a zone: graded against `previous`, the release of
  // `view.base(intent.onto)`, which the caller has loaded. Refused if the grade is more than
  // the intent allows, or if the version it derives is taken — which is what extending an older
  // series beyond a patch, or past a later major, comes to: a fork the lineage cannot number.
  def assign(name: Text, release: Lira, view: View, intent: Intent, previous: Optional[Lira])
  :   Lira.Manifest raises Lira.Error raises NodeError =

    if !names(name, release.manifest.module)
    then abort(NodeError(t"the release is of module ${release.manifest.module}, which $name does not name"))

    intent.onto.let: series =>
      if previous.absent then abort(NodeError(t"no release in the ${series.text} series to extend"))

    val (version, lineage, grade) = derive(release, previous, intent.major)

    if intent.patch && grade.let(_ != Grade.Patch).or(false)
    then abort(NodeError(t"--patch was asked for, but the API has changed since the last release"))

    if view.bound(version)
    then abort(NodeError(t"$version is already assigned; this release would fork the lineage"))

    release.manifest.copy(version = version, lineage = lineage)

  // Whether a release already assigned elsewhere can enter a zone as it is (design/naming.md §5):
  // its version is free there, and grading it against `previous` — the release of
  // `view.predecessor` of its version — gives the version and lineage it already carries.
  def fastForward(lira: Lira, view: View, previous: Optional[Lira]): Boolean raises Lira.Error =
    lira.manifest.version.lay(false): version =>
      !view.bound(version) && {
        val (derived, lineage, _) = derive(lira, previous, true)
        derived == version && lineage.map(hex(_)) == lira.manifest.lineage.map(hex(_))
      }

  // The receiving zone's own derivation (design/naming.md §4): a record is accepted only if the
  // release is what it says, its version is free, and grading it against `previous` — the
  // release of `view.predecessor(record.version)` — gives exactly that version and lineage. A
  // major is permitted here: the writer signed for it.
  def check
    ( record:    Record,
      lira:      Lira,
      view:      View,
      previous:  Optional[Lira],
      published: List[Lira.Manifest] )
  :   Unit raises Lira.Error raises NodeError =

    if !record.describes(lira)
    then abort(NodeError(t"the record does not describe the release it names"))

    if !names(record.name, lira.manifest.module)
    then abort(NodeError(t"the release is of module ${lira.manifest.module}, which ${record.name} does not name"))

    if view.bound(record.version)
    then abort(NodeError(t"${record.version} is already assigned to another release"))

    val (version, lineage, _) = derive(lira, previous, true)

    if version != record.version
    then abort(NodeError(t"this release is $version by its changes, not ${record.version}"))

    if lineage.map(hex(_)) != lira.manifest.lineage.map(hex(_))
    then abort(NodeError(t"the release's lineage does not extend its predecessor's"))

    Buildpath.publishable(lira.manifest, published)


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
            text.offsetOf(t"name-record 1").let { start => Record.parse(text.skip(start.n0)) }.let((ballot, _))

  // What a node has promised and accepted for the slot after `previous`; it is kept on disk, so
  // a restart does not let the node vote twice.
  case class Slot(previous: Optional[Text], promised: Optional[Ballot], accepted: Optional[(Ballot, Text)]):
    def render: Text =
      val lines = List[Optional[Text]]
        ( t"previous ${previous.or(t"-")}", promised.let { ballot => t"promised ${ballot.text}" },
          accepted.let { (ballot, record) => t"accepted ${ballot.text} $record" } )

      lines.compact.map { line => t"$line\n" }.join

  private def slotPath(store: Store, name: Text): Path on Linux =
    unsafely(t"${store.root.encode}/coord/$name/@slot".as[Path on Linux])

  // The slot after `head`; whatever was kept for an earlier slot is spent.
  def slot(store: Store, name: Text, head: Optional[Text]): Slot raises Io.Error =
    val path = slotPath(store, name)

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

  def keep(store: Store, name: Text, slot: Slot): Unit raises Io.Error =
    Lines.write(slotPath(store, name), Lines.bytes(slot.render))

  def record(store: Store, id: Text): Optional[Record] = load(store, id)

  // ---- Pins (design/naming.md §8) -------------------------------------------------------------

  // A pin says what a reference means on this checkout, whatever any zone says: `pin
  // <name>:<version> <hash>` in the project's `local.tel`, the hash being the manifest's. Lines
  // of any other shape — the file has other records, and fury's pins name paths and commits —
  // are not ours to read.
  case class Pin(name: Text, version: Semver, manifest: Text):
    def reference: Text = t"$name:$version"

  object Pin:
    def parse(text: Text): List[Pin] =
      val pins: List[Optional[Pin]] = Lines.of(text).map(Lines.split).filter(_(0) == t"pin").map: pair =>
        Lines.words(pair(1)) match
          case List(reference, hash) if ObjectKey.validHex(hash) => reference.cut(t":") match
            case List(name, number) if validName(name) => version(number).let(Pin(name, _, hash))
            case _                                     => Unset

          case _ =>
            Unset

      pins.compact

  // ---- The chain in a store ------------------------------------------------------------------

  // The index stand-in (decision 4): the ids of one zone's chain for a coordinate, oldest first,
  // in a file of their own. It is a cache of the records, checked against them on every read and
  // rebuilt from them when it does not hold up.
  private def indexPath(store: Store, name: Text): Path on Linux =
    unsafely(t"${store.root.encode}/coord/$name/@chain".as[Path on Linux])

  private def linked(records: List[Record]): Boolean =
    records.fold[(Boolean, Optional[Text])]((true, Unset)): (state, record) =>
      (state(0) && record.previous == state(1), record.id)

    . apply(0)

  private def load(store: Store, id: Text): Optional[Record] =
    if !ObjectKey.validHex(id) then Unset else
      safely[Io.Error | StoreError](store.getObject(ObjectKey(ObjectKey.Domain.Name, id)))
      . let { data => Record.parse(data.utf8) }

  // Follows `previous` links from the first record; records left over belong to no chain. Where
  // the zone has admitted members, only a record with a valid certificate is in the chain.
  private def rebuild(store: Store, admission: Admission.Set, name: Text)
  :   List[Record] raises Io.Error =

    val zone = admission.zone
    val keys = store.keys()

    val certified: List[Text] =
      keys.filter(_.domain == ObjectKey.Domain.Certificate).map: key =>
        safely[Io.Error | StoreError](store.getObject(key)).let { data => Certificate.parse(data.utf8) }

      . compact.filter(_.valid(admission)).map(_.record)

    val all: List[Record] =
      keys.filter(_.domain == ObjectKey.Domain.Name).map { key => load(store, key.hex) }
      . compact.filter: record =>
          record.name == name && record.zone == zone
          && (admission.members.size == 0 || certified.has(record.id))

    def follow(chain: List[Record]): List[Record] =
      val head: Optional[Text] = chain.head.let(_.id)
      all.seek(_.previous == head).lay(chain) { next => follow(next :: chain) }

    follow(List()).reverse

  def chain(store: Store, admission: Admission.Set, name: Text): List[Record] raises Io.Error =
    val path = indexPath(store, name)
    val zone = admission.zone

    val indexed: Optional[List[Record]] =
      if !path.existent() then Unset else
        val records = Lines.of(path.read[Data].utf8).map(load(store, _))
        if records.exists(_.absent) then Unset else records.compact

    indexed.let { records => if linked(records) && records.all(_.zone == zone) then records else Unset }.or:
      val records = rebuild(store, admission, name)
      if !records.nil then index(store, name, records)
      records

  // Forgets the index of a name, so that the next reading rebuilds it: what a node does when a
  // record or a certificate reaches it by replication rather than by a commit.
  def invalidate(store: Store, name: Text): Unit raises Io.Error =
    val path = indexPath(store, name)
    if path.existent() then path.delete()

  private def index(store: Store, name: Text, records: List[Record]): Unit raises Io.Error =
    Lines.write(indexPath(store, name), Lines.bytes(records.map { record => t"${record.id}\n" }.join))

  // Appends a record already accepted to its chain's index; the record object itself is put by
  // the caller, which also publishes it into the zone's set.
  def extend(store: Store, records: List[Record], record: Record): Unit raises Io.Error =
    index(store, record.name, records + List(record))

  // A release as a file again: the manifest head and the payload envelope, which is all a
  // `.lira` file is (design/tool.md §2.2).
  def file(head: Data, envelope: Data): Data =
    val buffer = Array.allocate[Byte](head.length + envelope.length)
    buffer.place(head, 0, 0, head.length)
    buffer.place(envelope, 0, head.length, envelope.length)
    Array.freeze(buffer)
