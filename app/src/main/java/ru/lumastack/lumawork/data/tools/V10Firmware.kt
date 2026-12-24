package ru.lumastack.lumawork.data.tools

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

internal const val V10_FTP = "/VTB_TO/TO/Vendor/MoreFun/Android/ПО для V10"
internal const val V10_ZIP = "V10_00.00.27.zip"

internal enum class V10Stage(val title: String, val file: String, val size: Int, val sha256: String) {
    Boot("Загрузчик 1.00.11", "vos_update_boot_1.00.11.bin", 160596,
        "c26ba6352a697386a314dd2fadc8b0f1afd250a81ebf922b464e12cf4f83c2c5"),
    Vos("ОС VOS 1.05.01", "V10_master_VOS_MH1903_Hw3.1_Hw4.1_SensorON_V1.05.01_Release_20240723.bin", 664260,
        "ce470a1851e56d7d09719ff2240c329a0b3c14ca24b633bd13b4b238e62ff931"),
    App("Приложение 00.00.27", "tc_aisino_v10pinpad_00.00.27_sign.bin", 265208,
        "d23999f1ff1ea334304119abd60f64fe92dc1667fee4546a394301b07992ce70"),
}

private val appName = Regex("""tc_aisino_v10pinpad_(\d{2}\.\d{2}\.\d{2})_sign\.bin""", RegexOption.IGNORE_CASE)

internal data class V10App(val version: String, val file: String, val size: Int, val digest: String) {
    fun title(stage: V10Stage) = if (stage == V10Stage.App) "Приложение $version" else stage.title
    fun file(stage: V10Stage) = if (stage == V10Stage.App) file else stage.file
    fun size(stage: V10Stage) = if (stage == V10Stage.App) size else stage.size
}

internal class V10Firmware private constructor(val app: V10App, private val blocks: Map<V10Stage, List<ByteArray>>) {
    operator fun get(stage: V10Stage) = blocks.getValue(stage)

    companion object {
        private fun application(name: String, bytes: ByteArray): V10App {
            val version = requireNotNull(appName.matchEntire(name)).groupValues[1]
            val hash = mtkSha256(bytes)
            if (version == "00.00.27") {
                require(hash == V10Stage.App.sha256) { "Контрольная сумма $name не совпадает с эталоном." }
            } else {
                // Check the VM20 image layout and embedded model/version independently of the ZIP name.
                val text = bytes.toString(Charsets.ISO_8859_1)
                require(hash != V10Stage.App.sha256 && bytes.size > 448 && ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(16) == bytes.size - 448 &&
                    text.endsWith("SIGNED.VERSION01") && text.contains("APICORE_VER\u0000V10") &&
                    text.contains("$version\u0000")) { "Формат или версия $name не соответствует приложению V10." }
            }
            return V10App(version, name, bytes.size, hash)
        }

        // Auxiliary tools and documents in the ZIP are skipped, never extracted to disk.
        fun unpack(input: InputStream, report: (String) -> Unit = {}): V10Firmware {
            val images = mutableMapOf<V10Stage, ByteArray>()
            var app: V10App? = null
            ZipInputStream(input.buffered(), Charsets.ISO_8859_1).use { zip ->
                var remaining = 16 * 1024 * 1024
                var count = 0
                val buffer = ByteArray(16384)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    require(++count <= 128) { "Слишком много файлов в ZIP V10." }
                    val name = entry.name.replace('\\', '/').substringAfterLast('/')
                    val stage = if (appName.matches(name)) V10Stage.App
                        else V10Stage.entries.singleOrNull { it.file.equals(name, true) }
                    require(stage == null || stage !in images) { "Повтор файла $name." }
                    val output = stage?.let { ByteArrayOutputStream() }
                    val limit = if (stage == V10Stage.App) 2 * 1024 * 1024 else stage?.size ?: remaining
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        remaining -= read
                        require(remaining >= 0) { "Превышен размер комплекта V10." }
                        if (output != null) {
                            require(output.size() + read <= limit) { "Неверный размер $name." }
                            output.write(buffer, 0, read)
                        }
                    }
                    if (stage != null && output != null) {
                        val bytes = output.toByteArray()
                        if (stage == V10Stage.App) app = application(name, bytes)
                        else require(bytes.size == stage.size && mtkSha256(bytes) == stage.sha256) {
                            "Размер или SHA-256 $name не совпадает с эталоном V10."
                        }
                        report("$name · ${bytes.size} байт")
                        images[stage] = bytes
                    }
                }
            }
            val application = requireNotNull(app) { "В ZIP отсутствует приложение tc_aisino_v10pinpad для V10." }
            for (stage in V10Stage.entries) require(stage in images) { "В ZIP отсутствует ${stage.file}." }
            report("Подготовка блоков VOS")
            val blocks = images.mapValues { (stage, image) ->
                (image.indices step 8192).map { offset ->
                    val raw = image.copyOfRange(offset, minOf(image.size, offset + 8192))
                    if (stage == V10Stage.Vos) V10Compression().compress(raw) else raw
                }
            }
            // Reference digest of all 82 compressed payloads from the VM20 transfer.
            val compressed = blocks.getValue(V10Stage.Vos)
            val stream = ByteArrayOutputStream()
            compressed.forEach { stream.write(it) }
            require(mtkSha256(stream.toByteArray()) == "a6360422956fe520337d0d89bf2e95f6b21b24baf7e2d61a0f1ef7d3fc1d8b19") {
                "Контрольная сумма блоков VOS не совпала."
            }
            return V10Firmware(application, blocks)
        }
    }
}
