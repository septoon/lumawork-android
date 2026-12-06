package ru.lumastack.lumawork.data.network

import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.URLEncoder
import java.util.Locale

internal class CableHttp(
    private val session: CableSession,
    private val host: String,
    private val inbox: File,
    private val onReceive: (CableFile) -> Boolean,
) {
    fun handle(raw: InputStream, output: OutputStream, peer: InetAddress) {
        val input = BufferedInputStream(raw)
        val request = CableRequest.read(input) ?: return
        val response = CableResponse(output)
        if (request.headers["host"] != host) return response.text(421, "Неверный адрес")
        if (!session.alive()) return response.text(410, "Сеанс завершён")
        if (request.method == "POST" && request.headers["origin"] != "http://$host") {
            return response.text(403, "Недопустимый источник запроса")
        }
        if (request.method == "POST" && request.path == "/pair") {
            val body = request.smallBody(input, 48) ?: return response.text(400, "Неверный запрос")
            val code = body.removePrefix("code=")
            val token = session.pair(peer, code) ?: return response.html(403, pairingPage("Код неверный или истёк."))
            return response.redirect(token)
        }
        val token = request.headers["cookie"]?.split(';')?.map(String::trim)?.singleOrNull { it.startsWith("cable=") }
            ?.removePrefix("cable=")
        if (!session.authorized(peer, token)) {
            return if (request.method == "GET" && request.path == "/") response.html(200, pairingPage())
            else response.text(403, "Сначала введите код с телефона")
        }
        when {
            request.method == "GET" && request.path == "/" -> response.html(200, connectedPage(session.outgoing(peer, token)))
            request.method == "GET" && request.path == "/app.js" -> response.reply(200, "text/javascript; charset=utf-8", browserScript)
            request.method == "GET" && request.path.startsWith("/download/") -> {
                val file = session.download(peer, token, request.path.removePrefix("/download/"))
                    ?: return response.text(404, "Файл недоступен")
                file.file.inputStream().use {
                    response.bytes(200, "application/octet-stream", file.size, "Content-Disposition: attachment; filename*=UTF-8''${encodeUrl(file.name)}\r\n")
                    copyCableBytes(it, output, file.size, CABLE_FILE_LIMIT, session::alive)
                }
            }
            request.method == "POST" && request.path == "/offer" -> {
                val body = request.smallBody(input, 1024)?.split('\n', limit = 2)
                val size = body?.firstOrNull()?.toLongOrNull()
                val name = body?.getOrNull(1)
                val offer = if (name != null && size != null) session.offer(peer, token, name, size) else null
                if (offer == null) response.text(409, "Файл слишком большой или другой файл уже ожидает решения")
                else response.text(200, offer.id)
            }
            request.method == "GET" && request.path.startsWith("/offer/") -> {
                val id = request.path.removePrefix("/offer/")
                val offer = session.state.value.offer?.takeIf { it.id == id }
                response.text(200, when { offer == null -> "closed"; offer.approved -> "approved"; else -> "waiting" })
            }
            request.method == "POST" && request.path.startsWith("/upload/") -> {
                val id = request.path.removePrefix("/upload/")
                val offer = request.length?.let { session.beginUpload(peer, token, id, it) }
                    ?: return response.text(409, "На телефоне требуется подтвердить этот файл")
                var staged: File? = null
                var delivered = false
                try {
                    staged = File.createTempFile("incoming-", ".part", inbox)
                    staged.outputStream().buffered().use { copyCableBytes(input, it, offer.size, CABLE_FILE_LIMIT, session::alive) }
                    val complete = session.finishUpload(id, complete = true)
                    if (complete && session.alive()) delivered = onReceive(CableFile(id, offer.name, staged, offer.size))
                    response.text(if (delivered) 200 else 410, if (delivered) "Файл получен. Сохраните его на телефоне." else "Сеанс завершён")
                } finally {
                    if (!delivered) {
                        staged?.delete()
                        session.finishUpload(id, complete = false)
                    }
                }
            }
            request.method == "POST" && request.path == "/peer-internet" && session.mode == CableMode.Diagnostics -> {
                val result = when (request.smallBody(input, 24)) {
                    "reached" -> CablePeerInternet.Reached
                    "unreachable" -> CablePeerInternet.Unreachable
                    else -> CablePeerInternet.Untested
                }
                session.reportInternet(peer, token, result)
                response.text(200, "Готово")
            }
            else -> response.text(404, "Страница недоступна")
        }
        output.flush()
    }

    private fun pairingPage(error: String = "") = page(
        "Подключение к телефону",
        """<p>Соединение идёт по Ethernet через обычный HTTP. Используйте только прямой кабель и доверенное устройство.</p>
            <p role="status">${html(error)}</p>
            <form method="post" action="/pair">
            <label for="code">Одноразовый код с телефона</label>
            <input id="code" name="code" type="text" inputmode="numeric" pattern="[0-9]{6}" maxlength="6" required autocomplete="off">
            <button>Подключиться</button></form>""",
    )

    private fun connectedPage(files: List<CableFile>): String = if (session.mode == CableMode.Diagnostics) page(
        "Связь по кабелю подтверждена",
        """<p>Этот браузер получил ответ от телефона через Ethernet.</p>
            <p>Отдельная проверка проверит доступ браузера к контрольному адресу. Какой маршрут выбрал ноутбук, телефону неизвестно.</p>
            <button id="internet">Проверить интернет в браузере</button>
            <p id="message" role="status">Интернет на ноутбуке ещё не проверен.</p>""",
        script = true,
    ) else {
        val listing = if (files.isEmpty()) "<p>На телефоне не выбраны файлы для скачивания.</p>" else
            files.joinToString("", "<ul>", "</ul>") { "<li><a href=\"/download/${it.id}\">${html(it.name)}</a></li>" }
        page("Файлы по кабелю", """<h2>С телефона</h2>$listing
            <h2>На телефон</h2><label for="file">Выберите один файл до 32 МБ</label>
            <input type="file" id="file">
            <button id="offer">Запросить приём файла</button>
            <button id="upload" disabled>Отправить после подтверждения</button>
            <p id="message" role="status">Подтвердите приём на телефоне.</p>""", script = true)
    }

    private fun page(title: String, body: String, script: Boolean = false) = """<!doctype html>
        <html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
        <title>$title</title><style>
        body{max-width:38rem;margin:2rem auto;padding:0 1rem;font:1rem system-ui;color:#17242b;background:#f2f6f5}
        main{background:#fff;border:1px solid #d5e1dc;border-radius:1rem;padding:1.4rem;overflow-wrap:anywhere}
        input,button{display:block;margin:.65rem 0;padding:.65rem;font:inherit;max-width:100%;box-sizing:border-box}
        button{background:#21664b;color:#fff;border:0;border-radius:.6rem;cursor:pointer}button:disabled{opacity:.55}
        a{color:#185a43}li{margin:.6rem 0}
        </style><main><h1>$title</h1>$body</main>${if (script) "<script src=\"/app.js\" defer></script>" else ""}</html>"""
}

private data class CableRequest(val method: String, val path: String, val headers: Map<String, String>, val length: Long?) {
    fun smallBody(input: InputStream, limit: Long): String? {
        val size = length?.takeIf { it in 0..limit }?.toInt() ?: return null
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = input.read(bytes, offset, size - offset)
            if (read <= 0) return null
            offset += read
        }
        return bytes.toString(Charsets.UTF_8)
    }

    companion object {
        fun read(input: InputStream): CableRequest? {
            var remaining = 8192
            fun line(): String? {
                val result = StringBuilder()
                while (remaining-- > 0) {
                    val byte = input.read()
                    if (byte == 13) {
                        remaining--
                        return if (input.read() == 10) result.toString() else null
                    }
                    if (byte !in 32..126) return null
                    result.append(byte.toChar())
                }
                return null
            }
            val fields = line()?.split(' ') ?: return null
            if (fields.size != 3 || fields[0] !in setOf("GET", "POST") || fields[2] != "HTTP/1.1" ||
                !fields[1].startsWith('/') || fields[1].length > 200) return null
            val headers = mutableMapOf<String, String>()
            while (true) {
                val header = line() ?: return null
                if (header.isEmpty()) break
                if (':' !in header) return null
                val key = header.substringBefore(':').lowercase(Locale.ROOT)
                if (key.isEmpty() || key.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' } ||
                    headers.put(key, header.substringAfter(':').trim()) != null) return null
            }
            if ("transfer-encoding" in headers || "expect" in headers) return null
            val length = headers["content-length"]?.let { value ->
                if (value.isEmpty() || value.any { it !in '0'..'9' }) return null
                value.toLongOrNull()?.takeIf { it <= CABLE_FILE_LIMIT } ?: return null
            }
            if (fields[0] == "POST" && length == null || fields[0] == "GET" && length != null && length != 0L) return null
            return CableRequest(fields[0], fields[1], headers, length)
        }
    }
}

private class CableResponse(private val output: OutputStream) {
    fun text(status: Int, message: String) = reply(status, "text/plain; charset=utf-8", message)
    fun html(status: Int, message: String) = reply(status, "text/html; charset=utf-8", message)

    fun redirect(token: String) = bytes(303, "text/plain", 0,
        "Location: /\r\nSet-Cookie: cable=$token; HttpOnly; SameSite=Strict; Path=/\r\n")

    fun reply(status: Int, type: String, message: String) {
        val payload = message.toByteArray(Charsets.UTF_8)
        bytes(status, type, payload.size.toLong())
        output.write(payload)
    }

    fun bytes(status: Int, type: String, size: Long, extra: String = "") {
        val reason = when (status) {
            200 -> "OK"; 303 -> "See Other"; 400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"
            409 -> "Conflict"; 410 -> "Gone"; 421 -> "Misdirected Request"; else -> "Error"
        }
        val headers = "HTTP/1.1 $status $reason\r\nContent-Type: $type\r\nContent-Length: $size\r\n" +
            "Connection: close\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
            "X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\n" +
            "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'self'; connect-src 'self' https://connectivitycheck.gstatic.com; form-action 'self'; frame-ancestors 'none'; base-uri 'none'\r\n" +
            extra + "\r\n"
        output.write(headers.toByteArray(Charsets.US_ASCII))
    }
}

private fun html(value: String): String = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\"", "&quot;").replace("'", "&#39;")
private fun encodeUrl(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

internal fun copyCableBytes(
    input: InputStream,
    output: OutputStream,
    expected: Long?,
    limit: Long,
    active: () -> Boolean = { true },
): Long {
    val buffer = ByteArray(32 * 1024)
    var written = 0L
    while (expected == null || written < expected) {
        if (!active()) throw java.io.IOException("Transfer ended")
        val max = minOf(buffer.size.toLong(), (expected ?: limit + 1) - written).toInt()
        val count = input.read(buffer, 0, max)
        if (count < 0) break
        if (count == 0) throw java.io.IOException("Transfer made no progress")
        written += count
        if (written > limit) throw java.io.IOException("File too large")
        output.write(buffer, 0, count)
    }
    if (expected != null && written != expected) throw java.io.IOException("Incomplete file")
    return written
}

private val browserScript = """
    const element = id => document.getElementById(id);
    const message = text => { element('message').textContent = text; };
    const request = (path, body) => fetch(path, body === undefined ? {} : {method:'POST',body});
    let ticket, selected;
    if (element('offer')) {
      element('offer').onclick = async () => {
        selected = element('file').files[0];
        if (!selected || selected.size > 32 * 1024 * 1024) { message('Выберите один файл до 32 МБ.'); return; }
        try {
          const reply = await request('/offer', selected.size + '\n' + selected.name);
          if (reply.ok) {
            ticket = await reply.text();
            element('upload').disabled = false;
            message('Подтвердите файл на телефоне, затем нажмите «Отправить после подтверждения».');
          } else { message(await reply.text()); }
        } catch { message('Сеанс недоступен.'); }
      };
      element('upload').onclick = async () => {
        element('upload').disabled = true;
        try {
          const status = await request('/offer/' + ticket);
          const value = await status.text();
          if (value === 'waiting') { message('Телефон ещё не подтвердил приём.'); element('upload').disabled = false; return; }
          if (value !== 'approved') { message('Запрос отклонён или истёк. Выберите файл заново.'); return; }
          message('Передаём файл…');
          const reply = await request('/upload/' + ticket, selected);
          message(await reply.text());
        } catch { message('Передача прервана.'); }
      };
    }
    if (element('internet')) {
      element('internet').onclick = async () => {
        element('internet').disabled = true;
        message('Проверяем контрольный адрес…');
        let result = 'unreachable';
        try {
          await fetch('https://connectivitycheck.gstatic.com/generate_204',
            {mode:'no-cors', credentials:'omit', cache:'no-store', redirect:'error',
              referrerPolicy:'no-referrer', signal:AbortSignal.timeout(5000)});
          result = 'reached';
        } catch {}
        message(result === 'reached' ? 'Контрольный адрес ответил браузеру.' : 'Контрольный адрес не ответил браузеру.');
        try { await request('/peer-internet', result); } catch {}
        element('internet').disabled = false;
      };
    }
""".trimIndent()
