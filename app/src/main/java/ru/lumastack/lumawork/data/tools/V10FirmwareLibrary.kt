package ru.lumastack.lumawork.data.tools

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class V10Archive(
    val id: String, val name: String, val version: String, val appDigest: String, val sourcePath: String? = null,
)

@Serializable
internal data class V10Library(val archives: List<V10Archive> = emptyList(), val selected: String? = null) {
    val current get() = archives.firstOrNull { it.id == selected }
    fun verified(app: V10App) = app.digest == V10Stage.App.sha256 ||
        archives.any { it.appDigest == app.digest && it.sourcePath?.startsWith("$V10_FTP/") == true }
}

internal class V10FirmwareLibrary(private val root: File) {
    private val index = File(root, "library.json")
    private val json = Json { ignoreUnknownKeys = true }

    fun read(): V10Library = synchronized(lock) {
        if (!index.exists()) return@synchronized V10Library()
        json.decodeFromString<V10Library>(index.readText()).also { library ->
            require(library.archives.all { it.id.matches(Regex("[0-9a-f]{64}")) })
        }
    }

    private fun replace(file: File, bytes: ByteArray) {
        val temp = File.createTempFile("v10-", ".tmp", root)
        try {
            temp.outputStream().use { it.write(bytes); it.fd.sync() }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    private fun save(state: V10Library) = replace(index, json.encodeToString(state).toByteArray())

    fun importZip(input: InputStream, name: String, source: String?, report: (String) -> Unit): Pair<V10Library, V10Firmware> {
        val bytes = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(32768)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(bytes.size() + count <= 16 * 1024 * 1024) { "ZIP V10 превышает 16 МиБ." }
            bytes.write(buffer, 0, count)
        }
        val raw = bytes.toByteArray()
        val id = mtkSha256(raw)
        val firmware = V10Firmware.unpack(raw.inputStream(), report)
        return synchronized(lock) {
            check(root.isDirectory || root.mkdirs()) { "Хранилище V10 недоступно." }
            val library = read()
            val previous = library.archives.find { it.id == id }
            val entry = V10Archive(id, name, firmware.app.version, firmware.app.digest, source ?: previous?.sourcePath)
            val state = V10Library(listOf(entry) + library.archives.filterNot { it.id == id }, id)
            val file = File(root, "$id.zip")
            replace(file, raw)
            try { save(state) } catch (error: Exception) {
                if (previous == null) file.delete()
                throw error
            }
            state to firmware
        }
    }

    fun select(id: String, report: (String) -> Unit): Pair<V10Library, V10Firmware> = synchronized(lock) {
        val library = read()
        require(library.archives.any { it.id == id }) { "Архив V10 не найден." }
        val file = File(root, "$id.zip")
        require(file.isFile && file.length() in 1..16L * 1024 * 1024) { "Сохранённый ZIP недоступен. Импортируйте его заново." }
        val raw = file.readBytes()
        require(mtkSha256(raw) == id) { "Сохранённый ZIP изменён. Импортируйте его заново." }
        val firmware = V10Firmware.unpack(raw.inputStream(), report)
        val state = library.copy(selected = id)
        if (state != library) save(state)
        state to firmware
    }

    private companion object { val lock = Any() }
}
