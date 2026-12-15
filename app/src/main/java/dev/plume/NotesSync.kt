package dev.plume

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.Base64

internal data class TodoItem(
    val id: String,
    val text: String,
    val done: Boolean,
    val createdAt: Long
)

internal data class NoteItem(
    val id: String,
    val title: String,
    val body: String,
    val updatedAt: Long
)

internal data class NotesState(
    val updatedAt: Long = 0L,
    val todos: List<TodoItem> = emptyList(),
    val notes: List<NoteItem> = emptyList()
)

internal object NotesSync {
    const val PREF_TARGET = "notes_sync_target"
    const val PREF_TOKEN = "notes_sync_token"
    private const val PREF_CACHE = "notes_cache_json"
    private const val PREF_SHA = "notes_remote_sha"
    const val WEB_APP_URL = "https://jigrdfsgrdgrd.github.io/Plume_Launcher/"

    fun isConfigured(prefs: SharedPreferences): Boolean =
        !prefs.getString(PREF_TARGET, null).isNullOrBlank() &&
            !prefs.getString(PREF_TOKEN, null).isNullOrBlank()

    fun saveConfig(prefs: SharedPreferences, target: String, token: String) {
        prefs.edit()
            .putString(PREF_TARGET, target.trim())
            .putString(PREF_TOKEN, token.trim())
            .remove(PREF_SHA)
            .apply()
    }

    fun loadCached(prefs: SharedPreferences): NotesState {
        val raw = prefs.getString(PREF_CACHE, null) ?: return NotesState()
        return parseJson(raw)
    }

    fun saveCached(prefs: SharedPreferences, state: NotesState) {
        prefs.edit().putString(PREF_CACHE, toJson(state)).apply()
    }

    fun parseJson(raw: String): NotesState {
        return try {
            val obj = JSONObject(raw)
            val updatedAt = obj.optLong("updatedAt", 0L)
            val todosArr = obj.optJSONArray("todos") ?: JSONArray()
            val todos = ArrayList<TodoItem>(todosArr.length())
            for (i in 0 until todosArr.length()) {
                val t = todosArr.optJSONObject(i) ?: continue
                val text = t.optString("text", "").trim()
                if (text.isEmpty()) continue
                todos += TodoItem(
                    id = t.optString("id", "t_$i"),
                    text = text,
                    done = t.optBoolean("done", false),
                    createdAt = t.optLong("createdAt", 0L)
                )
            }
            val notesArr = obj.optJSONArray("notes") ?: JSONArray()
            val notes = ArrayList<NoteItem>(notesArr.length())
            for (i in 0 until notesArr.length()) {
                val n = notesArr.optJSONObject(i) ?: continue
                notes += NoteItem(
                    id = n.optString("id", "n_$i"),
                    title = n.optString("title", "").ifBlank { "Notiz" },
                    body = n.optString("body", ""),
                    updatedAt = n.optLong("updatedAt", 0L)
                )
            }
            NotesState(updatedAt, todos, notes)
        } catch (_: Exception) {
            NotesState()
        }
    }

    fun toJson(state: NotesState): String {
        val todosArr = JSONArray()
        state.todos.forEach { t ->
            todosArr.put(JSONObject().apply {
                put("id", t.id)
                put("text", t.text)
                put("done", t.done)
                put("createdAt", t.createdAt)
            })
        }
        val notesArr = JSONArray()
        state.notes.forEach { n ->
            notesArr.put(JSONObject().apply {
                put("id", n.id)
                put("title", n.title)
                put("body", n.body)
                put("updatedAt", n.updatedAt)
            })
        }
        return JSONObject().apply {
            put("version", 1)
            put("updatedAt", state.updatedAt)
            put("todos", todosArr)
            put("notes", notesArr)
        }.toString(2)
    }

    private fun merge(remote: NotesState, local: NotesState): NotesState {
        val todoMap = LinkedHashMap<String, TodoItem>()
        remote.todos.forEach { todoMap[it.id] = it }
        local.todos.forEach { todoMap[it.id] = it }
        val noteMap = LinkedHashMap<String, NoteItem>()
        remote.notes.forEach { noteMap[it.id] = it }
        local.notes.forEach { n ->
            val prev = noteMap[n.id]
            if (prev == null || n.updatedAt >= prev.updatedAt) noteMap[n.id] = n
        }
        return NotesState(
            updatedAt = maxOf(remote.updatedAt, local.updatedAt, System.currentTimeMillis()),
            todos = todoMap.values.toList(),
            notes = noteMap.values.sortedByDescending { it.updatedAt }
        )
    }

    fun pull(prefs: SharedPreferences): NotesState? {
        val target = prefs.getString(PREF_TARGET, null)?.trim().orEmpty()
        val token = prefs.getString(PREF_TOKEN, null)?.trim().orEmpty()
        if (target.isEmpty() || token.isEmpty()) return null

        val fetched = fetchRemote(target, token) ?: return null
        fetched.second?.let { prefs.edit().putString(PREF_SHA, it).apply() }
        val state = fetched.first ?: return loadCached(prefs)
        saveCached(prefs, state)
        return state
    }

    fun push(prefs: SharedPreferences, state: NotesState, retry: Boolean = true): Boolean {
        saveCached(prefs, state)
        val target = prefs.getString(PREF_TARGET, null)?.trim().orEmpty()
        val token = prefs.getString(PREF_TOKEN, null)?.trim().orEmpty()
        if (target.isEmpty() || token.isEmpty()) return true

        val jsonText = toJson(state)
        return try {
            if (target.startsWith("gist:", ignoreCase = true)) {
                val id = target.substring(5).trim()
                val body = JSONObject().apply {
                    put("files", JSONObject().apply {
                        put("notes.json", JSONObject().apply { put("content", jsonText) })
                    })
                }.toString()
                val conn = openConn("https://api.github.com/gists/${URLEncoder.encode(id, "UTF-8")}", "PATCH", token)
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            } else {
                var sha = prefs.getString(PREF_SHA, null)
                if (sha.isNullOrBlank()) {
                    val cur = fetchRemote(target, token)
                    sha = cur?.second
                }
                val payload = JSONObject().apply {
                    put("message", "Sync Plume Notes (TV)")
                    put("content", Base64.getEncoder().encodeToString(jsonText.toByteArray(Charsets.UTF_8)))
                    if (!sha.isNullOrBlank()) put("sha", sha)
                }.toString()
                val conn = openConn("https://api.github.com/repos/$target/contents/notes.json", "PUT", token)
                conn.doOutput = true
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code == 409 && retry) {
                    conn.disconnect()
                    val latest = fetchRemote(target, token)
                    if (latest != null) {
                        latest.second?.let { prefs.edit().putString(PREF_SHA, it).apply() }
                        val merged = latest.first?.let { merge(it, state) } ?: state
                        return push(prefs, merged, retry = false)
                    }
                    return false
                }
                val respText = try {
                    (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                } catch (_: Exception) { "" }
                conn.disconnect()
                if (code in 200..299) {
                    val newSha = try { JSONObject(respText).optJSONObject("content")?.optString("sha") } catch (_: Exception) { null }
                    if (!newSha.isNullOrBlank()) prefs.edit().putString(PREF_SHA, newSha).apply()
                    true
                } else {
                    false
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("PlumeNotes", "Push failed: ${e.message}")
            false
        }
    }

    private fun fetchRemote(target: String, token: String): Pair<NotesState?, String?>? {
        return try {
            if (target.startsWith("gist:", ignoreCase = true)) {
                val id = target.substring(5).trim()
                val conn = openConn("https://api.github.com/gists/${URLEncoder.encode(id, "UTF-8")}", "GET", token)
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    return null
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val root = JSONObject(text)
                val files = root.optJSONObject("files") ?: return NotesState() to null
                val fileObj = files.optJSONObject("notes.json") ?: files.keys().asSequence().firstOrNull()?.let { files.optJSONObject(it) }
                val content = fileObj?.optString("content").orEmpty()
                (if (content.isBlank()) NotesState() else parseJson(content)) to root.optString("updated_at")
            } else {
                val conn = openConn("https://api.github.com/repos/$target/contents/notes.json", "GET", token)
                val code = conn.responseCode
                if (code == 404) {
                    conn.disconnect()
                    return null to null
                }
                if (code !in 200..299) {
                    conn.disconnect()
                    return null
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val root = JSONObject(text)
                val sha = root.optString("sha", "")
                val b64 = root.optString("content", "").replace("\n", "").replace("\r", "")
                val decoded = String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
                parseJson(decoded) to sha.ifBlank { null }
            }
        } catch (e: Exception) {
            android.util.Log.w("PlumeNotes", "Fetch failed: ${e.message}")
            null
        }
    }

    private fun openConn(url: String, method: String, token: String): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = 15_000
            useCaches = false
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "Plume-Launcher")
        }
    }

    fun decodePairingCode(codeOrJson: String): Pair<String, String>? {
        val raw = codeOrJson.trim()
        if (raw.isEmpty()) return null
        val jsonStr = if (raw.startsWith("{")) raw else try {
            String(Base64.getDecoder().decode(raw), Charsets.UTF_8)
        } catch (_: Exception) {
            return null
        }
        return try {
            val obj = JSONObject(jsonStr)
            val target = obj.optString("target", "").trim()
            val token = obj.optString("token", "").trim()
            if (target.isNotEmpty() && token.isNotEmpty()) target to token else null
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Local LAN one-page QR pairing server for connecting Plume Notes (phone/laptop) to Plume TV.
 * Runs only while the QR pairing page is open and validates the random /<code> path.
 */
internal class NotesPairServer(
    val code: String,
    private val currentTarget: String,
    private val onPaired: (target: String, token: String) -> Boolean
) {
    private val socket = try {
        ServerSocket(8082)
    } catch (_: IOException) {
        ServerSocket(0)
    }
    val port get() = socket.localPort

    init {
        Thread(::serve, "notes-pair").start()
    }

    fun stop() = try { socket.close() } catch (_: Exception) {}

    private fun serve() {
        while (!socket.isClosed) {
            val s = try { socket.accept() } catch (_: IOException) { return }
            try {
                s.use { handle(it) }
            } catch (e: Exception) {
                android.util.Log.w("PlumeNotes", "pair request failed: ${e.message}")
            }
        }
    }

    private fun handle(s: Socket) {
        s.soTimeout = 20_000
        val input = BufferedInputStream(s.getInputStream())
        val out = s.getOutputStream()
        val request = readLine(input) ?: return
        val headers = generateSequence { readLine(input)?.takeIf { it.isNotEmpty() } }
            .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        val method = request.substringBefore(' ')
        val path = request.substringAfter(' ').substringBefore(' ')
        when {
            path != "/$code" -> reply(out, 404, "text/plain", "Code abgelaufen. Bitte QR-Code am TV erneut scannen.")
            method == "GET" -> reply(out, 200, "text/html; charset=utf-8", renderPage())
            method == "POST" -> {
                val length = headers["content-length"]?.toIntOrNull() ?: -1
                if (length !in 1..16_384) return reply(out, 400, "text/plain", "Ungültige Anfrage.")
                val buf = ByteArray(length)
                var read = 0
                while (read < length) {
                    val n = input.read(buf, read, length - read)
                    if (n < 0) break
                    read += n
                }
                val body = String(buf, 0, read, Charsets.UTF_8)
                val parsed = try {
                    val obj = JSONObject(body)
                    val tvCode = obj.optString("code", "").trim()
                    if (tvCode.isNotEmpty()) {
                        NotesSync.decodePairingCode(tvCode)
                    } else {
                        val t = obj.optString("target", "").trim()
                        val tok = obj.optString("token", "").trim()
                        if (t.isNotEmpty() && tok.isNotEmpty()) t to tok else null
                    }
                } catch (_: Exception) {
                    null
                }
                if (parsed == null) {
                    reply(out, 400, "text/plain", "Bitte gültigen TV-Code oder Ziel + Token eingeben.")
                } else {
                    val ok = onPaired(parsed.first, parsed.second)
                    if (ok) reply(out, 200, "text/plain", "Verbunden! Deine To-Do-Liste ist jetzt auf dem TV.")
                    else reply(out, 400, "text/plain", "Verbindung zu GitHub fehlgeschlagen. Ziel & Token prüfen.")
                }
            }
            else -> reply(out, 405, "text/plain", "Method not allowed")
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 8192) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
        throw IOException("header too long")
    }

    private fun reply(out: OutputStream, status: Int, type: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        out.write("HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(bytes)
        out.flush()
    }

    private fun renderPage(): String {
        val escapedTarget = currentTarget.replace("\"", "&quot;")
        return """
            <!doctype html>
            <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Plume Notes · TV verbinden</title>
            <style>
              body{font:16px -apple-system,system-ui,sans-serif;margin:0;padding:28px 20px;background:#07090e;color:#f5f7fa}
              .card{max-width:440px;margin:0 auto;background:rgba(44,50,62,.55);border:1px solid rgba(255,255,255,.16);border-radius:22px;padding:22px}
              h1{font-size:21px;margin:0 0 6px} p{opacity:.7;font-size:14px;line-height:1.45;margin:0 0 18px}
              label{display:block;font-size:12.5px;opacity:.75;margin:12px 0 6px}
              input{width:100%;box-sizing:border-box;padding:12px 14px;border-radius:12px;border:1px solid rgba(255,255,255,.18);background:rgba(255,255,255,.08);color:#fff;font:inherit}
              button{width:100%;margin-top:16px;padding:14px;border:0;border-radius:14px;background:#fff;color:#0b0d12;font:600 15px inherit;cursor:pointer}
              a{color:#93c5fd;text-decoration:none}
              .msg{margin-top:14px;font-size:14px;min-height:20px}
              .sep{text-align:center;opacity:.45;font-size:12px;margin:14px 0 4px}
            </style></head>
            <body><div class="card">
              <h1>Plume Notes mit TV verbinden</h1>
              <p>Kopiere in der <a href="${NotesSync.WEB_APP_URL}" target="_blank">Plume Notes Web-App</a> unter <b>Sync-Setup → TV-Code kopieren</b> deinen Code oder gib Ziel &amp; Token ein.</p>
              <label>TV-Sync-Code (empfohlen)</label>
              <input id="code" placeholder="Kopierten TV-Code einfügen…" autocomplete="off" />
              <div class="sep">— oder manuell —</div>
              <label>GitHub Ziel (owner/repo oder gist:ID)</label>
              <input id="target" value="$escapedTarget" placeholder="benutzer/plume-notes-data" autocomplete="off" />
              <label>GitHub Token</label>
              <input id="token" type="password" placeholder="ghp_… oder github_pat_…" autocomplete="off" />
              <button id="btn">Mit TV verbinden</button>
              <div class="msg" id="msg"></div>
            </div>
            <script>
              document.getElementById('btn').onclick = async () => {
                const msg = document.getElementById('msg');
                msg.textContent = 'Verbinde…';
                const payload = {
                  code: document.getElementById('code').value.trim(),
                  target: document.getElementById('target').value.trim(),
                  token: document.getElementById('token').value.trim()
                };
                try {
                  const res = await fetch(location.pathname, { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify(payload) });
                  msg.textContent = await res.text();
                } catch (e) {
                  msg.textContent = 'Fehler: ' + e;
                }
              };
            </script></body></html>
        """.trimIndent()
    }
}
