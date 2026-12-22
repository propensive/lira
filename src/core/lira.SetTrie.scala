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
import filesystemBackends.javaBaseFilesystem
import filesystemOptions.createParents
import filesystemOptions.deleteRecursively
import filesystemOptions.moveAtomically
import filesystemOptions.overwritePreexisting
import filesystemOptions.preserveSymlinks
import logging.silentLogging

// The set commitment of design/node.md §3: a zone's published set as a hash-prefix Merkle trie
// with fan-out 16, positioned by the hex digits of each key's *leaf hash*, so that the shape
// depends only on the set — two nodes holding the same keys compute the same root whatever
// order they learned them in — and an insert copies one path. A subtree holding exactly one
// key is that key's leaf; a subtree holding more is a branch whose hash covers its sixteen
// children, an absent child contributing thirty-two zero bytes. The empty set's root is
// likewise all zeros. Domains `lira/1:set-leaf` and `lira/1:set-node` are the spec's (§7.1).
object SetTrie:
  val leafDomain: Text = t"lira/1:set-leaf"
  val nodeDomain: Text = t"lira/1:set-node"
  val fanout: Int = 16
  val hashSize: Int = 32

  val zeros: Data = Array.freeze(Array.allocate[Byte](hashSize))
  val zerosHex: Text = zeros.serialize[Hex]

  def leafHash(key: ObjectKey): Data =
    Store.domainHash(leafDomain, codepages.utf8Codepage.encoded(key.text))

  object Node:
    def leaf(key: ObjectKey): Leaf = Leaf(key, leafHash(key))

    // The wire form of a branch: its sixteen child hashes, 512 bytes, which is also what its
    // own hash covers.
    def encode(children: Sequence[Optional[Node]]): Data =
      val buffer = Array.allocate[Byte](fanout*hashSize)

      children.indexed.each: (child, index) =>
        buffer.place(child.let(_.hash).or(zeros), 0, index.n0*hashSize, hashSize)

      Array.freeze(buffer)

    def branch(children: Sequence[Optional[Node]]): Branch =
      Branch(children, Store.domainHash(nodeDomain, encode(children)))

    // Reads a branch's wire form back into its child hashes; `Unset` for a wrong length.
    def childHashes(encoded: Data): Optional[List[Text]] =
      if encoded.length != fanout*hashSize then Unset else
        List.tabulate(fanout): index =>
          val buffer = Array.allocate[Byte](hashSize)
          buffer.place(encoded, index*hashSize, 0, hashSize)
          Array.freeze(buffer).serialize[Hex]

  enum Node(val hash: Data):
    case Leaf(key: ObjectKey, leafHash: Data) extends Node(leafHash)
    case Branch(children: Sequence[Optional[Node]], branchHash: Data) extends Node(branchHash)

    def hex: Text = hash.serialize[Hex]

    def keys: List[ObjectKey] = this match
      case Leaf(key, _)         => List(key)
      case Branch(children, _)  => children.to[List].flatMap(_.let(_.keys).or(List()))

    def size: Int = this match
      case Leaf(_, _)          => 1
      case Branch(children, _) => children.map(_.let(_.size).or(0)).total

  // The child slot a leaf hash occupies at a depth: its `depth`th hex digit.
  def slot(leafHex: Text, depth: Int): Int = java.lang.Character.digit(leafHex.s.charAt(depth), 16)

  // A branch with no children yet.
  val empty: Sequence[Optional[Node]] = List.fill[Optional[Node]](fanout)(Unset).to[Sequence]

  private def insert(node: Optional[Node], leaf: Node.Leaf, depth: Int): Node = node match
    case Unset =>
      leaf

    case existing: Node.Leaf =>
      if existing.key == leaf.key then existing
      else
        // Two leaves share this subtree: push both down until their hashes diverge.
        val first = insert(Unset, existing, depth + 1)
        val index = slot(existing.hex, depth)
        val children = empty.define(index.z, first)
        val index2 = slot(leaf.hex, depth)

        if index == index2 then Node.branch(children.define(index.z, insert(first, leaf, depth + 1)))
        else Node.branch(children.define(index2.z, leaf))

    case Node.Branch(children, _) =>
      val index = slot(leaf.hex, depth)
      Node.branch(children.define(index.z, insert(children.at(index.z), leaf, depth + 1)))

  def apply(): SetTrie = new SetTrie(Unset, Map())

  private def child(parent: Path on Linux, name: Text): Path on Linux =
    unsafely(t"${parent.encode}/$name".as[Path on Linux])

  def setDir(store: Store): Path on Linux = child(store.root, t"set")
  def rootPath(store: Store): Path on Linux = child(setDir(store), t"root")

  def nodePath(store: Store, hex: Text): Path on Linux =
    child(child(child(setDir(store), t"nodes"), hex.keep(2)), hex)

  def leafPath(store: Store, hex: Text): Path on Linux =
    child(child(child(setDir(store), t"leaves"), hex.keep(2)), hex)

  // Reconstructs the trie from the saved leaves alone (their hashes are recomputed, so a
  // tampered leaf file is simply a different key). This is the `fsck` path and the fallback
  // when `set/root` is missing or does not load.
  def rebuild(store: Store): SetTrie raises Io.Error =
    val dir = child(setDir(store), t"leaves")

    if !dir.existent() then SetTrie() else
      val keys: List[Optional[ObjectKey]] =
        dir.children.flatMap(_.children).map { path => ObjectKey.parse(path.read[Data].utf8) }
        . to[List]

      build(keys.compact)

  // Loads the saved trie by walking from `set/root`; any missing or mismatching node falls
  // back to a rebuild from the leaves.
  def load(store: Store): SetTrie raises Io.Error =
    val rootFile = rootPath(store)

    if !rootFile.existent() then rebuild(store) else
      val rootHex = rootFile.read[Data].utf8

      def walk(hex: Text): Optional[Node] =
        if hex == zerosHex then Unset else
          val nodeFile = nodePath(store, hex)
          val leafFile = leafPath(store, hex)

          if nodeFile.existent() then
            Node.childHashes(nodeFile.read[Data]).let: hashes =>
              val branch = Node.branch(hashes.map(walk).to[Sequence])
              if branch.hex == hex then branch else Unset
          else if leafFile.existent() then
            ObjectKey.parse(leafFile.read[Data].utf8).let(Node.leaf).let: leaf =>
              if leaf.hex == hex then leaf else Unset
          else
            Unset

      walk(rootHex) match
        case Unset =>
          if rootHex == zerosHex then SetTrie() else rebuild(store)

        case node: Node =>
          val trie = build(node.keys)
          if trie.rootHex == rootHex then trie else rebuild(store)

  def build(keys: List[ObjectKey]): SetTrie = keys.fold(SetTrie())(_.insert(_))

  // The keys `theirs` commits to that `ours` does not: the pure form of the descent a node runs
  // against a peer (design/node.md §5), walked here over two in-memory tries.
  def missing(theirs: SetTrie, ours: SetTrie): List[ObjectKey] =
    def walk(a: Optional[Node], b: Optional[Node]): List[ObjectKey] = (a, b) match
      case (Unset, _)                               => List()
      case (a: Node, b: Node) if a.hex == b.hex     => List()
      case (Node.Branch(as, _), Node.Branch(bs, _)) => as.zip(bs).to[List].flatMap { (a, b) => walk(a, b) }
      case (a: Node, _)                             => a.keys.filter(!ours.contains(_))

    walk(theirs.root, ours.root)

// Immutable; the index maps every node hash the trie has ever had to its node, so a peer part
// way through a descent from an earlier root still finds what it asks for.
class SetTrie
  ( val root:  Optional[SetTrie.Node],
    val index: Map[Text, SetTrie.Node] ):

  import SetTrie.*

  def rootHex: Text = root.let(_.hex).or(zerosHex)
  def size: Int = root.let(_.size).or(0)
  def keys: List[ObjectKey] = root.let(_.keys).or(List())
  def node(hex: Text): Optional[Node] = index.at(hex)

  def contains(key: ObjectKey): Boolean =
    val leafHex = leafHash(key).serialize[Hex]

    def descend(node: Optional[Node], depth: Int): Boolean = node match
      case Unset                    => false
      case Node.Leaf(found, _)      => found == key
      case Node.Branch(children, _) => descend(children.at(slot(leafHex, depth).z), depth + 1)

    descend(root, 0)

  def insert(key: ObjectKey): SetTrie =
    if contains(key) then this else
      val leaf = Node.leaf(key)
      val newRoot = SetTrie.insert(root, leaf, 0)

      type Found = List[(Text, Node)]

      // The nodes on the new path (and the pushed-down leaf's new branches) that the index lacks.
      def collect(node: Optional[Node], found: Found): Found = node match
        case Unset => found

        case node: Node =>
          if index.defines(node.hex) || found.exists(_(0) == node.hex) then found else node match
            case Node.Leaf(_, _) => (node.hex, node) :: found

            case Node.Branch(children, _) =>
              children.fold((node.hex, node) :: found) { (found, child) => collect(child, found) }

      // The index is a frozen map, which is copied whole to be added to: once for an insertion,
      // whatever the length of the path.
      new SetTrie(newRoot, index + collect(newRoot, List()).to[Map])

  // Persistence under the store (design/node.md §3): `set/root` names the root; branches live
  // content-addressed under `set/nodes/`, leaves (as key text) under `set/leaves/`. The leaves
  // are the record of what this zone has published, so a rebuild reads them, never the tiers.
  def save(store: Store): Unit raises Io.Error =
    index.values.each:
      case Node.Leaf(key, hash) =>
        val target = SetTrie.leafPath(store, hash.serialize[Hex])
        if !target.existent() then write(target, codepages.utf8Codepage.encoded(key.text))

      case Node.Branch(children, hash) =>
        val target = SetTrie.nodePath(store, hash.serialize[Hex])
        if !target.existent() then write(target, Node.encode(children))

    write(SetTrie.rootPath(store), codepages.utf8Codepage.encoded(rootHex))

  private def write(target: Path on Linux, data: Data): Unit raises Io.Error =
    Lines.write(target, data)

