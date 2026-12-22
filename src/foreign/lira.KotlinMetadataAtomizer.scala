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

import scala.jdk.CollectionConverters.*

import anticipation.*
import contingency.*
import fulminate.*
import gossamer.*
import kotlin.metadata.*
import kotlin.metadata.jvm.*
import murmuration.to
import rudiments.*
import symbolism.*
import vacuous.*

// The canonical encoding writes an explicit element count before every folded sequence, so
// `List#size` is genuinely required here; the lists are declaration-sized.
import proscenium.dysasymptotics.linearSize
import denominative.{nil, size}
import rudiments.sortingAlgorithms.timsort

// The atomization rules of `kotlin-metadata/1` (`kotlin.md`): the Kotlin declaration surface
// carried by the `@Metadata` annotation, read through the same published metadata library the
// Kotlin toolchain uses — never the bytecode.
//
// Keying is by membership: a Kotlin call site resolves members through the receiver, so a
// type's contract surface includes what it presents through its *Kotlin* supertype closure. A
// supertype carrying no metadata — a Java class, or a virtual builtin such as `kotlin.Any` —
// contributes nothing here: its surface is a classfile-level concern, not this carrier's.
object KotlinMetadataAtomizer:
  val id: Text = t"kotlin-metadata/1"

  private def malformed(detail: Text): Discipline.Error =
    import errorDiagnostics.emptyDiagnostics
    Discipline.Error(id, Discipline.Error.Reason.Malformed(detail))

  // --- canonical binary encoding -------------------------------------------------------------

  private def uvarint(out: Scribe[Byte], value0: Long): Unit =
    var value = value0

    while value >= 0x80L do
      out.append(((value & 0x7f) | 0x80).toByte)
      value >>>= 7

    out.append(value.toByte)

  private def utf8(out: Scribe[Byte], text: Text): Unit =
    val bytes = Array.unsafeFrozen(text.s.getBytes("UTF-8").nn)
    uvarint(out, bytes.length.toLong)
    out.append(bytes)

  private def tag(out: Scribe[Byte], char: Char): Unit = out.append(char.toByte)

  private def flag(out: Scribe[Byte], value: Boolean): Unit =
    if value then out.append(1) else out.append(0)

  private def hash(encode: Scribe[Byte] => Unit): Data =
    Lira.Hash(Lira.Hash.Domain.Atom(id), Array.collect[Byte]()(encode)).bytes

  // --- type rendering -------------------------------------------------------------------------

  // Kotlin spelling with nullability marks; type parameters as `#<id>` (metadata ids are
  // already declaration-order indices, so binder names never enter a hash).
  private def render(tpe: KmType): Text =
    val base = tpe.classifier match
      case classifier: KmClassifier.Class =>
        val name = classifier.getName.nn.replace("/", ".").nn

        val arguments: List[Text] = tpe.getArguments.nn.asScala.to(List).map: projection =>
          Optional(projection.getType).let { inner => render(inner) }.or(t"*")

        if arguments.nil then name else s"$name<${arguments.join(t",")}>"

      case classifier: KmClassifier.TypeAlias =>
        classifier.getName.nn.replace("/", ".").nn

      case classifier: KmClassifier.TypeParameter => s"#${classifier.getId}"
      case _                                      => "*"

    if Attributes.isNullable(tpe) then Text(s"$base?") else Text(base)

  private def parameterTypes(function: KmFunction): Text =
    val types: List[Text] = function.getValueParameters.nn.asScala.to(List).map: parameter =>
      render(parameter.getType.nn)

    types.join(t",")

  // --- member atoms ---------------------------------------------------------------------------

  private def visible(visibility: Visibility): Boolean =
    visibility == Visibility.PUBLIC || visibility == Visibility.PROTECTED

  private def functionKey(owner: Text, function: KmFunction): Text =
    t"$owner#${function.getName.nn.tt}(${parameterTypes(function)})"

  private def functionAtom(owner: Text, function: KmFunction, static: Boolean): Atom =
    Atom(functionKey(owner, function), Atom.Class.Rigid, hash: out =>
      tag(out, 'f')
      utf8(out, owner)
      utf8(out, function.getName.nn.tt)
      flag(out, static)
      flag(out, Attributes.isSuspend(function))
      flag(out, Attributes.isOperator(function))
      flag(out, Attributes.isInfix(function))
      flag(out, Attributes.isInline(function))
      uvarint(out, Attributes.getVisibility(function).ordinal.toLong)
      uvarint(out, Attributes.getModality(function).ordinal.toLong)

      Optional(function.getReceiverParameterType)
      . lay(tag(out, '0')) { receiver => tag(out, '1'); utf8(out, render(receiver)) }

      val parameters = function.getValueParameters.nn.asScala.to(List)
      uvarint(out, parameters.size.toLong)

      // Parameter names are named-argument surface, and a default's *existence* is call
      // surface; both fold (`kotlin.md` §6).
      parameters.foreach: parameter =>
        utf8(out, parameter.getName.nn.tt)
        flag(out, Attributes.getDeclaresDefaultValue(parameter))
        utf8(out, render(parameter.getType.nn))

      utf8(out, render(function.getReturnType.nn)))

  private def propertyAtom(owner: Text, property: KmProperty, static: Boolean): Atom =
    Atom(t"$owner.${property.getName.nn.tt}", Atom.Class.Rigid, hash: out =>
      tag(out, 'p')
      utf8(out, owner)
      utf8(out, property.getName.nn.tt)
      flag(out, static)
      flag(out, Attributes.isVar(property))
      uvarint(out, Attributes.getVisibility(property).ordinal.toLong)
      uvarint(out, Attributes.getModality(property).ordinal.toLong)

      Optional(property.getReceiverParameterType)
      . lay(tag(out, '0')) { receiver => tag(out, '1'); utf8(out, render(receiver)) }

      utf8(out, render(property.getReturnType.nn)))

  private def constructorAtom(owner: Text, constructor: KmConstructor): Atom =
    val types: List[Text] = constructor.getValueParameters.nn.asScala.to(List).map: parameter =>
      render(parameter.getType.nn)

    Atom(t"$owner#constructor(${types.join(t",")})", Atom.Class.Rigid, hash: out =>
      tag(out, 'c')
      utf8(out, owner)
      uvarint(out, Attributes.getVisibility(constructor).ordinal.toLong)

      val parameters = constructor.getValueParameters.nn.asScala.to(List)
      uvarint(out, parameters.size.toLong)

      parameters.foreach: parameter =>
        utf8(out, parameter.getName.nn.tt)
        flag(out, Attributes.getDeclaresDefaultValue(parameter))
        utf8(out, render(parameter.getType.nn)))

  private def aliasAtom(owner: Text, alias: KmTypeAlias): Atom =
    Atom(t"$owner.${alias.getName.nn.tt}", Atom.Class.Rigid, hash: out =>
      tag(out, 'a')
      utf8(out, owner)
      utf8(out, alias.getName.nn.tt)
      utf8(out, render(alias.getUnderlyingType.nn)))

  // --- membership -----------------------------------------------------------------------------

  // The presented member set of one class: its own visible functions and properties, then those
  // of its Kotlin supertype closure, nearest first, the first occurrence of each selector
  // winning — an override shadows what it overrides.
  private def presented
    ( kmClass: KmClass,
      resolve: Text => Optional[KmClass] )
  :   (List[KmFunction], List[KmProperty]) =

    val seenFunctions = scala.collection.mutable.LinkedHashSet[String]()
    val seenProperties = scala.collection.mutable.LinkedHashSet[String]()
    val functions = scala.collection.mutable.ListBuffer[KmFunction]()
    val properties = scala.collection.mutable.ListBuffer[KmProperty]()
    val visited = scala.collection.mutable.HashSet[String]()

    def walk(current: KmClass): Unit =
      if visited.add(current.getName.nn) then
        current.getFunctions.nn.asScala.foreach: function =>
          if visible(Attributes.getVisibility(function))
          && seenFunctions.add(s"${function.getName}(${parameterTypes(function)})")
          then functions += function

        current.getProperties.nn.asScala.foreach: property =>
          if visible(Attributes.getVisibility(property))
          && seenProperties.add(property.getName.nn)
          then properties += property

        current.getSupertypes.nn.asScala.foreach: supertype =>
          supertype.classifier match
            case classifier: KmClassifier.Class =>
              resolve(classifier.getName.nn.tt).let(walk(_))

            case _ => ()

    walk(kmClass)
    (functions.to(List), properties.to(List))

  // --- class atoms ----------------------------------------------------------------------------

  private def classAtoms
    ( kmClass: KmClass,
      resolve: Text => Optional[KmClass] )
  :   List[Atom] =

    val owner = kmClass.getName.nn.replace("/", ".").nn.tt
    val atoms = scala.collection.mutable.ListBuffer[Atom]()
    val (functions, properties) = presented(kmClass, resolve)

    functions.foreach { function => atoms += functionAtom(owner, function, false) }
    properties.foreach { property => atoms += propertyAtom(owner, property, false) }

    kmClass.getConstructors.nn.asScala.foreach: constructor =>
      if visible(Attributes.getVisibility(constructor))
      then atoms += constructorAtom(owner, constructor)

    val modality = Attributes.getModality(kmClass)

    // Iff the class is open to subclassing, the sorted key list of its abstract members folds
    // into its own atom — the rule of `tasty.md` §8 rule 5, transposed (`kotlin.md` §6).
    val abstracts: List[Text] =
      if modality == Modality.FINAL then Nil else
        val functionKeys: List[Text] =
          functions.filter { function => Attributes.getModality(function) == Modality.ABSTRACT }
          . map { function => functionKey(owner, function) }

        val propertyKeys: List[Text] =
          properties
          . filter { property => Attributes.getModality(property) == Modality.ABSTRACT }
          . map { property => Text(s"$owner.${property.getName}") }

        (functionKeys + propertyKeys).order(_.s)

    // A data class's constructor parameters fold into the class atom: `copy`'s signature
    // changes when any is added, so the addition is correctly major.
    val dataParameters: List[Text] =
      if !Attributes.isData(kmClass) then Nil else
        kmClass.getConstructors.nn.asScala.to(List)
        . filter { constructor => !Attributes.isSecondary(constructor) }
        . flatMap: constructor =>
            constructor.getValueParameters.nn.asScala.to(List).map: parameter =>
              Text(s"${parameter.getName}:${render(parameter.getType.nn)}")

    atoms += Atom(owner, Atom.Class.Rigid, hash: out =>
      tag(out, 'K')
      utf8(out, owner)
      uvarint(out, Attributes.getKind(kmClass).ordinal.toLong)
      uvarint(out, modality.ordinal.toLong)
      uvarint(out, Attributes.getVisibility(kmClass).ordinal.toLong)
      flag(out, Attributes.isData(kmClass))
      flag(out, Attributes.isValue(kmClass))

      val typeParameters = kmClass.getTypeParameters.nn.asScala.to(List)
      uvarint(out, typeParameters.size.toLong)

      typeParameters.foreach: parameter =>
        uvarint(out, parameter.getVariance.nn.ordinal.toLong)
        val bounds: List[Text] = parameter.getUpperBounds.nn.asScala.to(List).map(render(_))
        utf8(out, bounds.join(t","))

      // Supertypes keep declaration order (linearization is semantic); sealed subclasses and
      // abstract-member keys sort; enum entries keep declaration order (ordinals are surface).
      val supertypes: List[Text] = kmClass.getSupertypes.nn.asScala.to(List).map(render(_))
      uvarint(out, supertypes.size.toLong)
      supertypes.foreach { supertype => utf8(out, supertype) }

      val sealedList: List[Text] = kmClass.getSealedSubclasses.nn.asScala.to(List)
        . map { subclass => Text(subclass.toString.replace("/", ".").nn) }
        . order(_.s)

      uvarint(out, sealedList.size.toLong)
      sealedList.foreach { subclass => utf8(out, subclass) }

      val entries = kmClass.getEnumEntries.nn.asScala.to(List)
      uvarint(out, entries.size.toLong)
      entries.foreach { entry => utf8(out, Text(entry.toString)) }

      uvarint(out, abstracts.size.toLong)
      abstracts.foreach { key => utf8(out, key) }

      uvarint(out, dataParameters.size.toLong)
      dataParameters.foreach { parameter => utf8(out, parameter) })

    atoms.to(List)

  private def packageAtoms(owner: Text, kmPackage: KmPackage): List[Atom] =
    val atoms = scala.collection.mutable.ListBuffer[Atom]()

    kmPackage.getFunctions.nn.asScala.foreach: function =>
      if visible(Attributes.getVisibility(function))
      then atoms += functionAtom(owner, function, true)

    kmPackage.getProperties.nn.asScala.foreach: property =>
      if visible(Attributes.getVisibility(property))
      then atoms += propertyAtom(owner, property, true)

    kmPackage.getTypeAliases.nn.asScala.foreach: alias =>
      if visible(Attributes.getVisibility(alias))
      then atoms += aliasAtom(owner, alias)

    atoms.to(List)

  // --- entry point ----------------------------------------------------------------------------

  // Atomizes the metadata-carrying classes among `content`, resolving supertypes through the
  // release's own classes first and the classpath second.
  def atomize(content: List[(Text, Data)], classpath: List[Text])
  :   List[Atom] raises Discipline.Error =

    // This is the JVM class-loading boundary: the lookup map is read from inside a
    // `java.net.URLClassLoader` subclass, and the URLs become a `java.net.URL[]`.
    val own: Map[Text, Data] = content.to[Map]

    def urls(): scala.Array[java.net.URL | Null] =
      val array = new scala.Array[java.net.URL | Null](classpath.size)

      classpath.indexed.each: (entry, index) =>
        array(index.n0) = java.io.File(entry.s).toURI.nn.toURL.nn

      array

    val loader: ClassLoader =
      new java.net.URLClassLoader(urls(), getClass.getClassLoader):
        override def findClass(name: String | Null): Class[?] =
          own.at(name.nn.tt).lay(super.findClass(name).nn): bytes =>
            defineClass(name, Array.unsafeJvm(bytes), 0, bytes.length).nn

    def load(binary: String): Optional[Class[?]] =
      try Class.forName(binary, false, loader).nn catch case _: Throwable => Unset

    // A metadata class name (`a/b/Outer.Inner`) resolves by trying each nesting split.
    def loadMetadataName(name: Text): Optional[Class[?]] =
      val dotted = name.s.replace("/", ".").nn

      def attempt(candidate: String): Optional[Class[?]] = load(candidate)

      def variants(name: String): List[String] =
        val indices: List[Int] = name.indices.to(List).filter(name.charAt(_) == '.').reverse
        name :: indices.map { index => name.updated(index, '$') }

      def search(candidates: List[String]): Optional[Class[?]] =
        candidates.head.let: candidate =>
          attempt(candidate).or(search(candidates.skip(1)))

      search(variants(dotted))

    val metadataCache = scala.collection.mutable.HashMap[String, Optional[KmClass]]()

    def kmClassOf(metadataName: Text): Optional[KmClass] =
      metadataCache.getOrElseUpdate(metadataName.s,
        loadMetadataName(metadataName).let: cls =>
          Optional(cls.getAnnotation(classOf[kotlin.Metadata])).let: annotation =>
            try
              KotlinClassMetadata.readStrict(annotation).nn match
                case metadata: KotlinClassMetadata.Class => metadata.getKmClass.nn
                case _                                   => Unset

            catch case _: Exception => Unset)

    val atoms = scala.collection.mutable.ListBuffer[Atom]()

    content.each: (binary, data) =>
      load(binary.s).let: cls =>
        Optional(cls.getAnnotation(classOf[kotlin.Metadata])).let: annotation =>
          val metadata =
            try KotlinClassMetadata.readStrict(annotation).nn catch case error: Exception =>
              abort(malformed(t"the metadata of $binary is unreadable"))

          metadata match
            case metadata: KotlinClassMetadata.Class =>
              classAtoms(metadata.getKmClass.nn, kmClassOf(_)).each(atoms += _)

            case metadata: KotlinClassMetadata.FileFacade =>
              packageAtoms(binary, metadata.getKmPackage.nn).each(atoms += _)

            case metadata: KotlinClassMetadata.MultiFileClassPart =>
              val facade = metadata.getFacadeClassName.nn.replace("/", ".").nn.tt
              packageAtoms(facade, metadata.getKmPackage.nn).each(atoms += _)

            // The multi-file facade's parts carry its content, and a synthetic class carries
            // none: claimed, but contributing no atoms.
            case _ => ()

    atoms.to(List)
