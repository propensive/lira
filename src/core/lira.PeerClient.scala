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
import logging.silentLogging

// The node's HTTP client face (design/node.md §5): plain requests against a peer or parent
// endpoint, with the signed peer headers of §4 where a request must prove its origin. Every
// answer is an `Optional` status and body — a peer that is down, slow or wrong is an absent
// answer, never an exception, since anti-entropy will try again.
object PeerClient:
  case class Reply(status: Int, body: Data):
    def ok: Boolean = status >= 200 && status < 300
    def text: Text = body.utf8

  val timeout: Long = 10000L

  // A deliberately small HTTP/1.1 client over a plain socket: one request per connection,
  // `Content-Length` in both directions (chunked responses are decoded too), nothing kept
  // alive. Node-to-node traffic is a handful of small exchanges per interval and object
  // fetches, which this serves plainly; a streaming client can replace it when one is needed.
  //
  // Not telekinesis's `soundnessHttp`, which does everything this does but one thing: at
  // Soundness 0.80.0 its TCP connections are channels, on which `Socket.Option.Timeout` has no
  // effect (coaxial_jvm.scala), so a peer that accepts a connection and then says nothing holds
  // the request forever. `timeout` here is what bounds that, and NodeTests holds it to it.
  private def request
    ( url: Text, method: Http.Method, headers: List[Http.Header], body: Data )
  :   Optional[Reply] =

    try
      val uri = java.net.URI(url.s)
      val host = uri.getHost.nn
      val secure = uri.getScheme == "https"
      val port = if uri.getPort < 0 then (if secure then 443 else 80) else uri.getPort
      val path = Optional(uri.getRawPath).let(_.nn.tt).or(t"/")
      val query = Optional(uri.getRawQuery).let(_.nn.tt)
      val target = query.let { query => t"$path?$query" }.or(path)

      val socket =
        if secure then javax.net.ssl.SSLSocketFactory.getDefault.nn.createSocket(host, port).nn
        else java.net.Socket(host, port)

      socket.setSoTimeout(timeout.toInt)

      try
        val head = StringBuilder()
        head.append(s"${method.show.upper.s} ${target.s} HTTP/1.1\r\n")
        head.append(s"Host: $host\r\nConnection: close\r\nContent-Length: ${body.length}\r\n")
        headers.foreach { header => head.append(s"${header.key.s}: ${header.value.s}\r\n") }
        head.append("\r\n")


        val out = socket.getOutputStream.nn
        out.write(head.toString.getBytes("ISO-8859-1").nn)
        out.write(Array.unsafeJvm(body))
        out.flush()

        val in = java.io.BufferedInputStream(socket.getInputStream.nn)

        def line(): String =
          val buffer = java.io.ByteArrayOutputStream()
          var byte = in.read()

          while byte >= 0 && byte != '\n' do
            if byte != '\r' then buffer.write(byte)
            byte = in.read()

          String(buffer.toByteArray, "ISO-8859-1")

        def chunkSize(): Int = Integer.parseInt(line().trim.nn.split(";").nn(0).nn.trim.nn, 16)

        val parts = line().split(" ").nn
        val status = if parts.length > 1 then Lines.long(parts(1).nn.tt).or(0L).toInt else 0
        var length = -1
        var chunked = false
        var header = line()

        while header.nonEmpty do
          val colon = header.indexOf(':')

          if colon > 0 then
            val name = header.substring(0, colon).nn.trim.nn.toLowerCase.nn
            val value = header.substring(colon + 1).nn.trim.nn
            if name == "content-length" then length = value.toInt
            if name == "transfer-encoding" && value.toLowerCase.nn.contains("chunked") then chunked = true

          header = line()

        val buffer = java.io.ByteArrayOutputStream()

        if chunked then
          var size = chunkSize()

          while size > 0 do
            buffer.write(in.readNBytes(size))
            line()
            size = chunkSize()
        else if length >= 0 then
          buffer.write(in.readNBytes(length))
        else if method != Http.Head then
          buffer.write(in.readAllBytes())

        Reply(status, Array.unsafeFrozen(buffer.toByteArray.nn))
      finally socket.close()
    catch case _: Exception => Unset

  def get(url: Text): Optional[Reply] = request(url, Http.Get, List(), Data())
  def head(url: Text): Optional[Reply] = request(url, Http.Head, List(), Data())

  def put(url: Text, headers: List[Http.Header], body: Data): Optional[Reply] =
    request(url, Http.Put, headers, body)

  def post(url: Text, headers: List[Http.Header], body: Data): Optional[Reply] =
    request(url, Http.Post, headers, body)

  // The signed peer headers: the node proves it holds the admitted key by signing the method,
  // path, time and body hash; a receiver accepts a member's signature within a five-minute
  // window (design/node.md §4).
  def signingInput(method: Text, path: Text, time: Long, body: Data): Data =
    val bodyHash = Store.domainHash(t"lira/1:peer-request", body).serialize[Hex]
    Lines.bytes(t"$method $path\n$time\n$bodyHash")

  def peerHeaders(identity: NodeKey, method: Text, path: Text, body: Data)
  :   List[Http.Header] =

    val time = now().long
    val signature = identity.sign(signingInput(method, path, time, body))

    List
      ( Http.Header(t"lira-node", identity.fingerprint),
        Http.Header(t"lira-time", t"$time"),
        Http.Header(t"lira-signature", signature.serialize[Hex]) )

  def writerHeaders(writer: NodeKey, key: ObjectKey): List[Http.Header] =
    List
      ( Http.Header(t"lira-writer", writer.fingerprint),
        Http.Header(t"lira-writer-signature", writer.sign(Lines.bytes(key.text)).serialize[Hex]) )

  // A writer's put of one object into a node's zone (design/node.md §5): the node's answer —
  // a receipt on 201, 200 or 503, a reason otherwise — or nothing if it could not be reached.
  def publish(url: Text, writer: NodeKey, key: ObjectKey, data: Data): Optional[Reply] =
    put(t"$url${ZoneNode.objectPath(key)}", writerHeaders(writer, key), data)

  // One object by key, accepted only if its bytes hash to the key: the node is trusted for
  // nothing. A miss, an unreachable node and a wrong answer are all an absent object.
  def fetch(url: Text, key: ObjectKey): Optional[Data] =
    get(t"$url${ZoneNode.objectPath(key)}").let: reply =>
      if reply.ok && key.verify(reply.body) then reply.body else Unset

  // The chains a node can see for a coordinate — its own zone's and its ancestors' — as it
  // reports them (design/naming.md §3). The records are unverified testimony until the release
  // they name has been fetched and compared with them.
  def view(url: Text, name: Text): Optional[Names.View] =
    get(t"$url${ZoneNode.namePath(name)}").let: reply =>
      if reply.ok then Names.View.parse(reply.text) else Unset

  // A name record put to a node: it carries its own writer and signature.
  def bind(url: Text, record: Names.Record): Optional[Reply] =
    put(t"$url${ZoneNode.namePath(record.name)}", List(), record.bytes)
