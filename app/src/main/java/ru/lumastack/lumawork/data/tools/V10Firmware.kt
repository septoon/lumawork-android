package ru.lumastack.lumawork.data.tools

import java.io.InputStream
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

internal class V10Firmware private constructor(private val blocks: Map<V10Stage, List<ByteArray>>) {
    operator fun get(stage: V10Stage) = blocks.getValue(stage)

    companion object {
        // The vendor ZIP includes a RAR and a Russian DOCX. Only the three pinned images enter memory.
        fun unpack(input: InputStream, report: (String) -> Unit = {}): V10Firmware {
            val images = mutableMapOf<V10Stage, ByteArray>()
            ZipInputStream(input.buffered(), Charsets.ISO_8859_1).use { zip ->
                var remaining = 16 * 1024 * 1024
                var count = 0
                val buffer = ByteArray(16384)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    require(++count <= 128) { "Слишком много файлов в ZIP V10." }
                    val name = entry.name.replace('\\', '/').substringAfterLast('/')
                    val stage = V10Stage.entries.singleOrNull { it.file.equals(name, true) }
                    require(stage == null || stage !in images) { "Повтор файла $name." }
                    val bytes = stage?.let { ByteArray(it.size) }
                    var size = 0
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        remaining -= read
                        require(remaining >= 0) { "Превышен размер комплекта V10." }
                        if (bytes != null) {
                            require(size + read <= bytes.size) { "Неверный размер $name." }
                            buffer.copyInto(bytes, size, 0, read)
                        }
                        size += read
                    }
                    if (stage != null && bytes != null) {
                        require(size == stage.size && mtkSha256(bytes) == stage.sha256) { "Размер или SHA-256 $name не совпадает с V10 00.00.27." }
                        report("$name · $size байт · SHA-256 проверен")
                        images[stage] = bytes
                    }
                }
            }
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
            val stream = java.io.ByteArrayOutputStream()
            compressed.forEach { stream.write(it) }
            require(mtkSha256(stream.toByteArray()) == "a6360422956fe520337d0d89bf2e95f6b21b24baf7e2d61a0f1ef7d3fc1d8b19") {
                "Контрольная сумма блоков VOS не совпала."
            }
            return V10Firmware(blocks)
        }
    }
}
