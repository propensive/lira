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

import soundness.*

import backstops.silentBackstop
import charsets.utf8Charset
import classloaders.threadContextClassloader
import dysasymptotics.linearSize
import environments.daemonClientEnvironment
import hyphenations.englishHyphenation
import interpreters.posixInterpreter
import logging.silentLogging
import sortingAlgorithms.timsort
import systems.javaBaseSystem
import textSanitizers.strictSanitizer
import threads.platformThreads

// The `lira` command-line tool (LIRA specification §5.1): the PATH-resolved handler that the
// interpreter directive of every `.lira` file invokes. It runs as an Ethereal daemon — the
// first invocation starts a background JVM; every later one attaches over a socket, giving
// millisecond startup and live tab-completions.
// The three groups of design/tool.md §5, which is how the commands were always described; the
// help output now renders them under these headings rather than as one alphabetical run.
val Artifacts =
  CommandGroup("Artifact commands", "Reading, comparing and versioning `.lira` releases")

val StoreCommands =
  CommandGroup("Store commands", "The content-addressed store: ingest, retention and audit")

val Housekeeping = CommandGroup("Housekeeping", "The daemon and the shell it runs in")

val NodeGroup =
  CommandGroup("Node commands", "Serving the store to a zone and replicating it (design/node.md)")

val Verify = Subcommand("verify", "verify a .lira file (install grade)", group = Artifacts)

val Harvest =
  Subcommand
   ("harvest", "harvest a host's surface into tagged .lira contracts", group = Artifacts)

val Jar = Subcommand("jar", "write a section's canonical derivative JAR", group = Artifacts)

val Assign =
  Subcommand
   ("assign", "assign the next derived version to a development release", group = Artifacts)

val Diff =
  Subcommand
   ("diff", "show what changed between two releases, and its grade", group = Artifacts)

val Delta =
  Subcommand
   ("delta", "write a delta carrying one cached release relative to another", group = Artifacts)

val AtomsCmd =
  Subcommand
   ("atoms", "list the atoms of a release, or of a bare artifact", group = Artifacts)

val Id =
  Subcommand("id", "identify a bare artifact by its derivative hash", group = Artifacts)

val Add =
  Subcommand
   ("add", "add a .lira file, or a delta against a cached base, to the store", group = StoreCommands)

val Cache =
  Subcommand
   ("cache", "manage the content-addressed store (add/ls/rm/path)", group = StoreCommands)

val Pin =
  Subcommand
   ("pin", "pin a cached release, exempting it from eviction", group = StoreCommands)

val Unpin = Subcommand("unpin", "unpin a cached release", group = StoreCommands)

val Gc =
  Subcommand
   ("gc", "collect unreferenced objects; evict to the byte budget", group = StoreCommands)

val Fsck =
  Subcommand
   ("fsck", "re-verify every store object; quarantine mismatches", group = StoreCommands)

val Serve = Subcommand("serve", "run this machine as a node of its zone", group = NodeGroup)
val Sync = Subcommand("sync", "fetch what a peer has published that this store lacks", group = NodeGroup)
val NodeCmd = Subcommand("node", "manage the zone's admitted set (admit/retire/ls)", group = NodeGroup)
val Publish = Subcommand("publish", "publish a file into a zone, by its key or under a name", group = NodeGroup)
val Fetch = Subcommand("fetch", "fetch an object by its key, or a release by its name, into the store", group = NodeGroup)
val Promote = Subcommand("promote", "publish a locally named release in a wider zone", group = NodeGroup)
val Resolve = Subcommand("resolve", "show the release a name and version resolve to", group = NodeGroup)
val Key = Subcommand("key", "generate a node, zone or writer key (gen)", group = NodeGroup)

val Install =
  Subcommand("install", "install tab-completions into the shell", group = Housekeeping)

val Help = Subcommand("help", "show usage information", group = Housekeeping)
val Quit = Subcommand("quit", "shut down the background daemon", group = Housekeeping)

// `upgrade` is always accepted, but suggested only while a newer release is known: the hidden
// twin is what the dispatch matches against otherwise (see `SelfUpgrade`).
val UpgradeCommand =
  Subcommand("upgrade", "replace this executable with the newest release", group = Housekeeping)

val HiddenUpgrade =
  Subcommand
   ("upgrade", "replace this executable with the newest release", group = Housekeeping,
    hidden = true)
val Major = Flag[Unit]("major", false, Nil, "permit a release that breaks with the one before it")
val Budget = Flag[Text]("budget", false, Nil, "byte budget for unpinned cached releases")
val DeltaBlob = Flag[Text]("blob", false, Nil, "also write the delta blob to this path")
val Output = Flag[Text]("out", false, Nil, "write the delta file, or the fetched object, to this path")
val Realm = Flag[Text]("realm", false, Nil, "the realm to atomize a bare artifact in")
val Classpath = Flag[Text]("classpath", false, Nil, "dependency classpath for membership keying")
val Only = Flag[Text]("discipline", false, Nil, "restrict the listing to one discipline")
val Owner = Flag[Text]("owner", false, Nil, "restrict the listing to keys with this prefix")
val Config = Flag[Text]("config", false, Nil, "the node configuration file (default ~/.config/lira/node.tel)")
val ZoneKey = Flag[Text]("zone-key", false, Nil, "the zone's key file, which signs an admission record")
val To = Flag[Text]("to", false, Nil, "the URL of the node to publish to (default: the parent zone)")
val From = Flag[Text]("from", false, Nil, "the URL of the node to fetch from (default: the parent zone)")
val Writer = Flag[Text]("writer", false, Nil, "the writer key file that signs a publication (default: the node key)")
val Zone = Flag[Text]("zone", false, Nil, "the zone to publish into or resolve from: local, or the parent's alias")
val Stream = Flag[Text]("stream", false, Nil, "the stream a named release joins (default: main)")
val Fork = Flag[Text]("fork", false, Nil, "the release a new stream begins from, as a stream or #<hash>")
val Patch = Flag[Unit]("patch", false, Nil, "refuse a named release whose API has changed")

// Every flag lira declares that takes a value, and takes exactly one.
private val valueFlags: List[Flag] =
  List(Budget, DeltaBlob, Output, Realm, Classpath, Only, Owner, Config, ZoneKey, To,
      From, Writer, Zone, Stream, Fork)

// The POSIX interpreter's own reading of the commandline. `arguments` is the raw list, flags and
// all, so a command matching an exact arity would fail the moment a flag appeared among them;
// `Commandline.positional` is what remains once the flags are accounted for.
//
// The interpreter gives a flag *every* argument that follows it until the next flag, since in
// general a flag may be repeatable or variadic. None of lira's are: each takes one operand, so
// the surplus is not the flag's — it is the command's, and returning it (in the order it was
// typed) is what lets `diff a.lira --blob out b.lira` mean what it plainly says.
private def positional(using cli: Cli, interpreter: Interpreter { type Topic = Commandline })
:   List[Argument] =

  val commandline = interpreter.interpret(cli.arguments)

  val surplus = valueFlags.flatMap: flag =>
    interpreter.find(commandline, flag).skip(1)

  (commandline.positional + surplus).order(_.position)

// A value-taking flag's operand. `flag()` is called for its side effect as much as its result: it
// registers the flag with the `Cli`, which is what puts it in this subcommand's completions, and
// it is where an `Interpretable` richer than `Text` would do its work. It reads `Unset` when the
// interpreter handed the flag more operands than it takes, so the first operand stands in.
private def flagText(flag: Flag of Text, label: Text)
    (using cli: Cli, interpreter: Interpreter { type Topic = Commandline })
:   Optional[Text] =

  // The operand's display name in `help` — `--blob <file>` rather than `--blob <value>` — is read
  // from the `Interpretable` when the flag registers, so naming it is a matter of supplying one.
  given (Text is Interpretable) = new Interpretable:
    type Self = Text
    override def placeholder: Optional[Text] = label

    def interpret(arguments: List[Argument]): Optional[Text] =
      arguments.head.let(_())

  // In the pure section — which is where every flag is read, so that it registers in time to
  // appear in this subcommand's completions — `Flag#apply` yields a `Prospective` handle rather
  // than the value: resolution is eager, and `value` is the `Optional` it resolved to. Applying
  // the handle would need the `Effectful` capability only an `execute` block has.
  flag().value.or:
    val commandline = interpreter.interpret(cli.arguments)
    interpreter.find(commandline, flag).head.let(_())

// Each branch reads its flags *before* `execute`: reading a flag registers it (`Cli.register`),
// which is what puts it in the completions for the subcommand it belongs to, and what lets a
// value-taking flag be understood rather than mistaken for a positional argument. Reading them
// inside the `execute` block would register them too late to appear, and reading every flag up
// front would offer `--major` to `verify`.
//
// The tool's entry point, as an object rather than a bare `@main`: the `@main` itself lives in
// the `launcher` module (src/launcher/lira_launcher.scala), which wraps this call in burdock's
// `externalize` so the released executable downloads its dependencies on demand rather than
// carrying them. Keeping the dispatch here — in the published `lira` jar — is what lets the
// launcher be the four lines it is.
// It declares its use of the global `threads` the completions executive supervises under and the
// `Watcher` the daemon watches its state files with, as whatever names it must too.
object LiraTool uses parasite.threads, surveillance.Watcher:
  def run(): Unit =
    // The completions executive supervises under the global `threads`, a capability it declares it
    // uses; `cli` takes a pure executive, so it is vouched pure here.
    given executive: exoskeleton.executives.CompletionsExecutive =
      scala.caps.unsafe.unsafeAssumePure(executives.completionsExecutive)

    cli:
      // `Pathname` resolves a relative argument against the ambient `WorkingDirectory`, and under the
      // daemon the ambient one is the daemon's — which is wherever it happened to be started. The
      // client's is forwarded on the `Cli`, and is the only one a user's relative path can mean.
      given WorkingDirectory = summon[Cli].workingDirectory
      // Sealed for `help` below, which only reads from it (the environment, directory, streams and
      // login the usage tree is rendered with): the lazy `help` would otherwise capture the
      // invocation's `Cli`, and a `usage` arm handed to `execute` would then hide the very
      // capability `execute` is given, which separation checking rejects.
      val cli0: Cli^{} = scala.caps.unsafe.unsafeAssumePure(summon[Cli])

      // The dispatch is a named block because the usage text is derived from it: `Executive.help`
      // re-runs it in tab-completion mode against synthesized argument prefixes, discovering the
      // subcommands and their flags from the same patterns that dispatch them. `execute` takes its
      // body as a context function and evaluates nothing in completion mode, so those runs do no IO
      // and this does not recur into itself.
      //
      // A method rather than a lazy value, computed only when the usage is printed: building the
      // tree walks every subcommand, and a command that never prints usage never pays for it.
      def help: Optional[Help] =
        executives.completionsExecutive.help
          (t"lira", cli0.environment, cli0.workingDirectory, cli0.stdio, cli0.login)(dispatch)

      // No `using Cli` of its own: the block's is in scope, and taking it again as an argument
      // overlaps with the capture, which separation checking rejects.

      def dispatch: Execution =
        // How a `usage` arm reaches `help`: `dispatch`, which `help` re-runs in completion mode,
        // uses the invocation's `Cli`, so a block capturing `help` would hide the capability
        // `execute` is given, which separation checking rejects. The thunk is sealed, since that
        // re-run does no IO; a local of this method, as a block-level value could neither refer
        // forward to `help` nor be referred to from it.
        val usageHelp: () -> Optional[Help] = scala.caps.unsafe.unsafeAssumePure(() => help)

        val upgrade = if SelfUpgrade.available.present then UpgradeCommand else HiddenUpgrade

        positional match
        case upgrade() :: _ => execute(SelfUpgrade.upgrade())
        case Verify() :: Pathname(file) :: Nil => execute(verify(file))
        case Jar() :: universe :: Pathname(file) :: Nil => execute(storeJar(universe(), file))
        case Add() :: rest if !rest.nil => execute(addCommand(rest.map(_())))
        case Cache() :: rest          => execute(cache(rest.map(_())))
        case Pin() :: target :: Nil   => execute(pin(target(), true))
        case Unpin() :: target :: Nil => execute(pin(target(), false))

        case Gc() :: _                =>
          val budget = flagText(Budget, t"bytes")
          execute(gcCommand(budget))

        case Fsck() :: _              => execute(fsck())
        case Id() :: Pathname(file) :: Nil => execute(identify(file))

        // The flags are read against the subcommand itself, not inside a branch that needs every
        // operand present: a flag registers where it is read, so reading it here is what puts it in
        // the completions from `lira assign <TAB>` onwards, and what lets `Executive.help` find it
        // when it probes this subcommand with no operands at all.
        case Assign() :: rest =>
          val major = Major()

          rest match
            case Pathname(file) :: Nil => execute(assign(file, Unset, major.present))

            case Pathname(file) :: Pathname(previous) :: Nil =>
              execute(assign(file, previous, major.present))

            case _ => execute(usage(usageHelp(), Exit.Fail(1)))

        case Diff() :: rest =>
          val blob = flagText(DeltaBlob, t"file")

          rest match
            case Pathname(previous) :: Pathname(next) :: Nil =>
              execute(_root_.lira.diff(previous, next, blob))

            case _ => execute(usage(usageHelp(), Exit.Fail(1)))

        case Delta() :: rest =>
          val out = flagText(Output, t"file")

          rest match
            case coord :: from :: to :: Nil => execute(deltaCommand(coord(), from(), to(), out))
            case _                          => execute(usage(usageHelp(), Exit.Fail(1)))

        case AtomsCmd() :: rest =>
          val realm = flagText(Realm, t"realm")
          val classpath = flagText(Classpath, t"a:b")
          val discipline = flagText(Only, t"discipline")
          val owner = flagText(Owner, t"prefix")

          rest match
            case Pathname(file) :: Nil =>
              execute(atomsCommand(file, realm, classpath, discipline, owner))

            case _ => execute(usage(usageHelp(), Exit.Fail(1)))

        case Harvest() :: kind :: Pathname(out) :: rest =>
          execute(harvest(kind(), out, rest.map(_())))

        case Serve() :: _ =>
          val config = flagText(Config, t"file")
          execute(serveNode(config))

        case Sync() :: endpoint :: Nil =>
          val config = flagText(Config, t"file")
          execute(sync(endpoint(), config))

        case NodeCmd() :: rest =>
          val config = flagText(Config, t"file")
          val zoneKey = flagText(ZoneKey, t"key-file")
          execute(nodeCommand(rest.map(_()), zoneKey, config))

        case Key() :: gen :: Pathname(file) :: Nil if gen() == t"gen" => execute(keyGen(file.encode))

        case Publish() :: rest =>
          val to = flagText(To, t"url")
          val writer = flagText(Writer, t"key-file")
          val config = flagText(Config, t"file")

          val zone = flagText(Zone, t"zone")
          val stream = flagText(Stream, t"stream")
          val fork = flagText(Fork, t"release")
          val major = Major().present
          val patch = Patch().present

          rest match
            case Pathname(file) :: Nil =>
              execute(publishFile(file.encode, to, writer, config))

            case Pathname(file) :: name :: Nil =>
              val origin = fork.let(Names.Selector.parse(_))

              if fork.present && origin.absent then execute(usage(usageHelp(), Exit.Fail(1))) else
                val intent = Names.Intent(major, patch, stream.or(Names.mainStream), origin)
                execute(publishNamed(file.encode, name(), zone, to, writer, intent, config))

            case _ =>
              execute(usage(usageHelp(), Exit.Fail(1)))

        case Fetch() :: rest =>
          val from = flagText(From, t"url")
          val out = flagText(Output, t"file")
          val config = flagText(Config, t"file")

          val zone = flagText(Zone, t"zone")

          // A key or a blob's bare hash is an object; anything else is a name.
          rest match
            case hash :: Nil if objectKeyOf(hash()).present =>
              execute(fetchObject(hash(), from, out, config))

            case reference :: Nil =>
              execute(resolveName(reference(), zone, from, out, true, config))

            case _ =>
              execute(usage(usageHelp(), Exit.Fail(1)))

        case Promote() :: rest =>
          val to = flagText(To, t"url")
          val writer = flagText(Writer, t"key-file")
          val config = flagText(Config, t"file")
          val zone = flagText(Zone, t"zone")
          val intent = Names.Intent(Major().present, Patch().present)

          rest match
            case reference :: Nil => execute(promoteName(reference(), zone, to, writer, intent, config))
            case _                => execute(usage(usageHelp(), Exit.Fail(1)))

        case Resolve() :: rest =>
          val from = flagText(From, t"url")
          val zone = flagText(Zone, t"zone")
          val config = flagText(Config, t"file")

          rest match
            case reference :: Nil => execute(resolveName(reference(), zone, from, Unset, false, config))
            case _                => execute(usage(usageHelp(), Exit.Fail(1)))

        case Install() :: _           => execute(installCompletions())
        case Help() :: _              => execute(usage(usageHelp(), Exit.Ok))
        case Quit() :: _              => execute(quit())

        // The interpreter directive's own case (§5.1): `lira <file.lira>` with no subcommand. Since
        // Soundness #1784, `Pathname` composes its suggestions with the subcommands' rather than
        // replacing them, so the first word completes as both.
        case Pathname(file) :: Nil =>
          execute(manifest(file))

        case _ => execute(usage(usageHelp(), Exit.Fail(1)))

      // What the launcher did with an upgrade staged earlier, and the daily check for a newer
      // release: for a real invocation only, never for a tab-completion.
      summon[Cli] match
        case _: Invocation =>
          SelfUpgrade.report()
          SelfUpgrade.check()

        case _ =>
          ()

      dispatch

// `helpTree` builds the tree from the *suggestions* each argument position offers, and a position
// taking a path offers the working directory's contents — indistinguishable, at that point, from
// a subcommand. Left alone the tree lists `Makefile` and `readme.md` among the commands and
// descends into each. Every subcommand lira declares belongs to a `CommandGroup` and no file
// suggestion does, so that is the test.
private def prune(help: Help): Help =
  val children = help.subcommands.filter(_.group.present)
  help.copy(subcommands = children.map { child => prune(child) })

// The usage text is the dispatch's own structure, discovered by re-running it in tab-completion
// mode (`Executive.help`), so a subcommand or flag cannot be added without appearing here, and
// the descriptions are the ones the completions already show. What no tree can carry are the
// conventions that are not subcommands or flags — the operands each subcommand takes, and
// `harvest`'s `+<tag>` sanction — so those are stated below it.
private def usage(help: Optional[Help], exit: Exit)(using cli: Cli): Exit =
  given Stdio = cli.stdio

  // Rendered at an explicit width rather than through `Help is Printable`, which takes its width
  // from the termcap: Ethereal's per-invocation `Termcap` (ethereal_core.scala) overrides `ansi`
  // and `color` but not `width`, so it inherits `Int.MaxValue` and nothing ever wraps — even
  // though the launcher detects the terminal's size and forwards `COLUMNS`. `tableWidth` applies
  // the same bound the tables use. The `hyphenations.englishHyphenation` import is what makes the
  // wrapping break words rather than only spaces.
  help.lay(Out.println(t"lira: the command structure could not be determined")):
    help => Out.println(prune(help).teletype(tableWidth))

  Out.println(t"")
  Out.println(t"Operands:")
  Out.println(t"  verify, atoms, id, jar   a .lira file, or for `atoms` and `id` a bare artifact")
  Out.println(t"  diff                     two .lira files, previous first")
  Out.println(t"  delta                    a module, then the cached base and target versions;")
  Out.println(t"                           writes <name>-<base>-<target>.lira unless --out is given")
  Out.println(t"  add                      .lira files, or deltas whose base is already cached")
  Out.println(t"  assign                   a .lira file, optionally its predecessor")
  Out.println(t"  harvest                  jdk|android|dts|wit, an output directory, then the")
  Out.println(t"                           sources; `dts` and `wit` take a module name first,")
  Out.println(t"                           then one source per release, in succession order")
  Out.println(t"  cache                    add|ls|rm|path; pin and unpin take a hash prefix")
  Out.println(t"  serve                    nothing; --config names the node file (design/node.md §8)")
  Out.println(t"  sync                     a peer's URL, e.g. http://host:7471")
  Out.println(t"  node                     admit <public-key-file>|retire <fingerprint>|ls; admit and")
  Out.println(t"                           retire take --zone-key <key-file>")
  Out.println(t"  key                      gen <file>; writes <file> and <file>.pub")
  Out.println(t"  publish                  a file; --to names the node and --writer the key that signs.")
  Out.println(t"                           With a name after it (example.com/library), a .lira file is")
  Out.println(t"                           given the next version in --zone (default local): --major")
  Out.println(t"                           permits a breaking release, --patch refuses an API change,")
  Out.println(t"                           and --onto extends an older series (design/naming.md §4)")
  Out.println(t"  fetch                    a key, a blob's bare hash, or a name with an optional")
  Out.println(t"                           :version; --from names the node, --zone a zone, and")
  Out.println(t"                           --out a file to write, else the store path is printed")
  Out.println(t"  resolve                  a name with an optional :version; prints its name record")
  Out.println(t"  promote                  a name with an optional :version, bound in the local zone;")
  Out.println(t"                           --zone or --to names the wider zone (default: the parent)")
  Out.println(t"")
  Out.println(t"A `+<tag>` argument to `harvest` sanctions that release as a major — a removal")
  Out.println(t"in the vendor's history — beginning a fresh lineage.")
  exit

private def quit()(using service: Resident, cli: Cli): Exit =
  given Stdio = cli.stdio
  Out.println(t"lira: shutting down")
  service.shutdown()
  Exit.Ok

private def installCompletions()(using cli: Cli, service: Resident)
  ( using erased effectful: Effectful )
:   Exit =

  given Stdio = cli.stdio
  import errorDiagnostics.stackTracesDiagnostics
  import workingDirectories.javaBaseWorkingDirectory

  given entrypoint: (Entrypoint^{service}) = service

  // The one `try` left in the tool, and deliberately: Contingency tracks `Hazard`s, and what this
  // guards against is everything that is not one — a `NoClassDefFoundError` from a jar rebuilt
  // under a running daemon is the case that motivated it (see `parasite` #1743). Installation
  // classloads late and lazily, in the daemon's long-lived JVM, and a `Throwable` that escapes
  // here reaches the worker's failure path, where it is easy to lose entirely. `Install.Error` —
  // an error, and therefore trackable — is recovered, not caught.
  try
    recover:
      case error: exoskeleton.Install.Error =>
        Out.println(t"lira: could not install tab-completions")
        Exit.Fail(2)

    . protect:
        Completions.ensure(force = true).each(Out.println(_))
        Exit.Ok

  catch case error: Throwable =>
    error.printStackTrace()
    Out.println(t"lira: fatal: ${Text(error.toString)}")
    Exit.Fail(3)

// Every command runs inside this: the errors it can raise are tracked, and each is answered here
// with a message and an exit code. It replaces a `try`/`catch` over `strategies.throwUnsafely`,
// which converted every raised error into an untyped throw — so the compiler could not tell which
// errors a command actually had to answer for, a `case` could name an error no call site raises,
// and an error nobody named was caught by a blanket `case error: Exception` and reported as an
// unexplained string.
//
// The types named below are exactly the errors lira's own code and the libraries it calls can
// raise; adding a call that raises something else is a compile error until it is handled here or
// in the command itself, which is the point.
private def command(using cli: Cli)
    ( block: (Tactic[Lira.Error], Tactic[StoreError], Tactic[DeltaError], Tactic[Io.Error],
              Tactic[Path.Error], Tactic[Discipline.Error], Tactic[Name.Error],
              Tactic[Truncation.Error], Tactic[NodeError]) ?->{cli} Exit )
:   Exit =

  given Stdio = cli.stdio

  recover:
    case error: Lira.Error      => report(error.labelled)
    case error: StoreError      => report(error.labelled)
    case error: DeltaError      => report(error.labelled)
    case error: Io.Error         => report(error.labelled)
    case error: Path.Error      => report(error.labelled)
    case error: Discipline.Error => report(error.labelled)
    case error: Name.Error      => report(error.labelled)
    case error: Truncation.Error     => report(error.labelled)
    case error: NodeError       => report(error.labelled)

  . protect(block)

private def report(message: fulminate.Message)(using Stdio): Exit =
  Out.println(t"lira: $message")
  Exit.Fail(1)

// `Pathname` resolves an argument against the *client's* working directory, which the launcher
// forwards — never the daemon's own — so a path that reaches these helpers is already absolute.
// A path a flag carries as text is not, and resolves the same way here.
// These three raise rather than resolving unsafely: a missing file, an unwritable directory or a
// path a filesystem will not admit are ordinary outcomes of a command, and the command's own
// handler is where they belong. `unsafely` here would throw past every tracked handler, and the
// caller would see nothing at all.
private def resolve(file: Text)(using cli: Cli)(using Tactic[Path.Error]): Path on Local =
  safely(file.as[Path on Local]).or:
    t"${cli.workingDirectory.directory()}/$file".as[Path on Local]

private def load(file: Path on Local)(using Cli)(using Tactic[Io.Error], Tactic[Truncation.Error])
:   Data =
  import filesystemBackends.javaBaseFilesystem
  file.read[Data]

private def save(file: Path on Local, data: Data)(using Cli)(using Tactic[Io.Error]): Unit =
  import filesystemBackends.javaBaseFilesystem
  import filesystemOptions.createParents
  import filesystemOptions.overwritePreexisting

  file.create[File](CreateFlag.Parents, CreateFlag.Replace): handle ?=>
    mitigate:
      case error: Truncation.Error =>
        given Diagnostics = error.diagnostics
        Io.Error(file, Io.Error.Operation.Write, Io.Error.Reason.Physical)

    . protect(handle.write(Chain(data)))

private def stem(file: Path on Local): Text =
  val name = file.encode
  if name.s.endsWith(".lira") then Text(name.s.dropRight(5)) else name

// The manifest is everything before the first `##` line; §5.2 fixes the byte layout so this
// needs no TEL parsing, and the author's formatting is preserved exactly.
private def manifest(file: Path on Local)(using cli: Cli): Exit = command:
  given Stdio = cli.stdio
  val data = load(file)
  var index = 0
  var found = -1

  // Read unchecked: the loop condition keeps all four indices within the data.
  while found < 0 && index + 4 <= data.length do
    if data.readUnchecked(index) == '\n' && data.readUnchecked(index + 1) == '#'
        && data.readUnchecked(index + 2) == '#' && data.readUnchecked(index + 3) == '\n'
    then found = index
    index += 1

  if found < 0 then
    Out.println(t"lira: the file has no document separator")
    Exit.Fail(1)
  else
    Out.println(Text(String(Array.unsafeJvm(data), 0, found + 1, "UTF-8")))
    Exit.Ok

private def verify(file: Path on Local)(using cli: Cli): Exit = command:
  given Stdio = cli.stdio
  val lira = Lira.read(load(file))
  val report = Verification.install(lira)
  val manifest = lira.manifest

  val version: Text =
    if manifest.development then t"development release"
    else manifest.version.let { version => t"$version" }.or(t"unversioned")

  // `Verification.install` has checked that the lineage ends in this release's snapshot.
  val snapshot = manifest.lineage.last.lest(Lira.Error(Lira.Error.Reason.LineageMismatch))

  val advisories: List[(Text, Text)] =
    report.advisories.map { advisory => (t"advisory", Text(advisory.toString)) }

  facts(List
    ( (t"module", manifest.module),
      (t"version", version),
      (t"snapshot", Lira.Hash.text(snapshot)),
      (t"payload", Lira.Hash.text(manifest.payload.hash)),
      (t"sections", manifest.section.map(_.realm).join(t", ")),
      (t"lineage", t"${manifest.lineage.size} snapshots") ) + advisories)

  Out.println(t"")
  Out.println(t"verified (install grade)")
  Exit.Ok

private def assign(file: Path on Local, previous: Optional[Path on Local], forceMajor: Boolean)
    (using cli: Cli)
:   Exit =

  command:
    given Stdio = cli.stdio
    val release = Lira.read(load(file))
    val before = previous.let { path => Lira.read(load(path)) }
    val published = before.let { lira => proscenium.List(lira.manifest) }.or(proscenium.List())
    val manifest = Publication.assign(release, before, published, forceMajor)

    val stream = Lira.Payload.decompress
      (release.compressed, release.manifest.payload.length, release.manifest.payload.hash)

    val blobs = BlobStream.read(stream).blobs.map(_.data)
    val version = manifest.version.let { version => t"$version" }.or(t"unversioned")
    val target = resolve(t"${stem(file)}-$version.lira")
    save(target, Lira.assemble(manifest, blobs))
    Out.println(t"assigned $version -> ${target.encode}")
    Exit.Ok

// Harvests a host's surface into its contract lineages (LIRA hosts.md, jsig.md): where the
// vendor modularizes — the JDK — one contract module per platform module, coordinated across a
// vendor release by a shared tag (hosts.md §3, "Granularity"); for a flat platform — Android —
// one contract module. Majors — the removals in a vendor's history — require explicit `+<tag>`
// sanction (↯/a.1.10), applied per module wherever that vendor release removed surface. Emitted
// files carry the executable bit, as §5.1 requires of producers.
//
// The `dts` and `wit` kinds harvest declaration carriers (`.d.ts`, `.wit`) rather than stub
// archives: a module name, then one source — a directory or single file — per vendor release,
// in the vendor's succession order, each tagged by its basename. The command-line order is the
// lineage order: filename sorting misorders version numbers (`0.2.10` before `0.2.9`), and
// vendor succession is exactly what the operator states by listing.
private def harvest(kind: Text, out: Path on Local, extra: proscenium.List[Text])
    (using cli: Cli)
:   Exit =

  command:
    given Stdio = cli.stdio

    val majors = extra.filter(_.s.startsWith("+")).map { tag => Text(tag.s.substring(1).nn) }
    val sources = extra.filter { arg => !arg.s.startsWith("+") }
    val directory = jnf.Paths.get(out.encode.s).nn

    // One module's failure is not the harvest's: a vendor release that removes surface stops that
    // module's lineage and the rest carry on, so `Lira.Error` is recovered here rather than
    // reaching the command's own handler. Recovering it locally also *narrows* what the rest of
    // the loop may raise, which is the property a `catch` could not state.
    def emit
      ( module:     Text,
        releases:   proscenium.List[HostRelease],
        discipline: Discipline = JsigDiscipline )
    :   Boolean =
      val contracts: Optional[proscenium.List[(Text, Data)]] =
        recover:
          case error: Lira.Error =>
            error.reason match
              case Lira.Error.Reason.UngradedSuccessor(tag) =>
                Out.println(t"lira: $module: ${error.bolt.label} $tag grades as a major over its")
                Out.println(t"      predecessor (a removal in the vendor's history); sanction it")
                Out.println(t"      with +$tag")

              case _ => Out.println(t"lira: $module: ${error.labelled}")

            Unset

        . protect:
            HostContracts.assemble(
              module,
              releases,
              toolchain  = proscenium.List(Lira.Manifest.Tool(t"lira", t"0.1")),
              discipline = discipline,
              allowMajor = { tag => majors.has(tag) })

      contracts.lay(false): contracts =>
        val target = directory.resolve(module.s).nn
        jnf.Files.createDirectories(target)

        contracts.each: (tag, bytes) =>
          val file = target.resolve(s"$tag.lira").nn
          jnf.Files.write(file, Array.unsafeJvm(bytes))
          file.toFile.nn.setExecutable(true, false)

          val manifest = Lira.read(bytes).manifest
          val version = manifest.version.let { v => t"$v" }.or(t"unversioned")

          Out.println(t"$module $tag -> ${Text(file.toString)} ($version, lineage of ${manifest
              .lineage.size})")

        true

    kind.s match
      case "jdk" =>
        val path = sources.head.or:
          CtSym.location().or:
            Out.println(t"lira: no ct.sym found; pass its path explicitly")
            return Exit.Fail(1)

        val resolved = Text(resolve(path).toString)

        val perModule = scala.collection.mutable.LinkedHashMap
            [Text, scala.collection.mutable.ListBuffer[HostRelease]]()

        CtSym.releases(resolved).each: release =>
          val tag = Text(s"jdk-$release")
          val modules = CtSym.modules(resolved, release)
          Out.println(t"harvested $tag (${modules.size} modules)")

          modules.each: (module, content) =>
            perModule.getOrElseUpdate(module, scala.collection.mutable.ListBuffer())
              += HostRelease(tag, content)

        var good = true

        perModule.foreach: (module, releases) =>
          if !emit(module, releases.to(List)) then good = false

        if good then Exit.Ok else Exit.Fail(1)

      case "android" =>
        if sources.nil then
          Out.println(t"lira: pass one android.jar per API level")
          return Exit.Fail(1)

        val level = java.util.regex.Pattern.compile("android-([0-9]+)").nn

        val parsed = sources.map: jar =>
          val matcher = level.matcher(jar.s).nn

          val tag =
            if matcher.find() then Text(s"android-${matcher.group(1)}")
            else
              val name = resolve(jar).name
              Text(name.s.stripSuffix(".jar").nn)

          val surface = HostArchive.surface(Text(resolve(jar).toString))
          Out.println(t"harvested $tag (${surface.size} classes)")
          (tag, surface)

        val releases =
          parsed.order { pair => pair(0).s }.map { pair => HostRelease(pair(0), pair(1)) }

        if emit(t"android", releases) then Exit.Ok else Exit.Fail(1)

      // `harvest dts` and `harvest wit` belong here — declaration carriers, one contract
      // module: `.d.ts` under `dts/1` (a Node-builtins contract), `.wit` under `wit/1` (a WASI
      // world). Both are specified (spec/dts.md, spec/wit.md) and their disciplines live in
      // `src/foreign`, which this module does not yet depend on, and a harvested contract's atoms
      // must be exactly what a verifier recomputes — which only the real atomizer can produce.
      // Restore the branch, and `dts` and `wit` below, once it does.

      case other =>
        Out.println(t"lira: unknown host kind '$other' (expected jdk or android)")
        Exit.Fail(1)
