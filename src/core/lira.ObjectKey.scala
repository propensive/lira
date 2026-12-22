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

// The wire identity of a store object (design/node.md §2): `<domain>:<hex>`, where the hex is
// the lowercase BLAKE3 digest of the bytes under that domain. Only *self-verifying* domains
// appear here — those whose digest recomputes from the stored bytes alone — so a node holding
// nothing but bytes and a key can check the one against the other. The decompressed-stream
// payload domain (`payload.hash`, spec §8.4) is deliberately absent: it needs a manifest to
// verify, and the envelope travels under `lira/1:payload-bytes` instead.
object ObjectKey:
  object Domain:
    // No predef, so the cases are listed rather than taken from `values` (an `Array`).
    val all: List[Domain] = List(ManifestBytes, PayloadBytes, Blob, Derivative, Name, Certificate)

    def parse(text: Text): Optional[Domain] = all.seek(_.text == text)

    // The self-verifying tiers, in their wire domains; `Store.Tier.Payload` has none.
    def ofTier(tier: Store.Tier): Optional[Domain] = all.seek(_.tier == tier)

  enum Domain(val text: Text, val tier: Store.Tier) derives Discernible:
    case ManifestBytes extends Domain(t"lira/1:manifest-bytes", Store.Tier.Manifest)
    case PayloadBytes  extends Domain(t"lira/1:payload-bytes",  Store.Tier.PayloadBytes)
    case Blob          extends Domain(t"lira/1:blob",           Store.Tier.Blob)
    case Derivative    extends Domain(t"lira/1:derivative",     Store.Tier.Derivative)
    case Name          extends Domain(t"lira/1:name",           Store.Tier.Name)
    case Certificate   extends Domain(t"lira/1:name-certificate", Store.Tier.Certificate)

  val hexLength: Int = 64

  def hash(domain: Domain, data: Data): Data = Store.domainHash(domain.text, data)

  def of(domain: Domain, data: Data): ObjectKey =
    ObjectKey(domain, hash(domain, data).serialize[Hex])

  def validHex(hex: Text): Boolean =
    hex.length == hexLength && hex.s.forall: char =>
      (char >= '0' && char <= '9') || (char >= 'a' && char <= 'f')

  // Domains contain `:` themselves (`lira/1:blob`), so the key splits at its *last* colon.
  def parse(text: Text): Optional[ObjectKey] =
    text.offsetOf(t":", Rtl).let: colon =>
      val hex = text.skip(colon.n0 + 1)

      if !validHex(hex) then Unset else
        Domain.parse(text.keep(colon.n0)).let: domain =>
          ObjectKey(domain, hex)

case class ObjectKey(domain: ObjectKey.Domain, hex: Text) derives Discernible:
  def text: Text = t"${domain.text}:$hex"
  def verify(data: Data): Boolean = ObjectKey.hash(domain, data).serialize[Hex] == hex
