package ru.lumastack.lumawork.demo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.ZoneOffset
import java.time.format.TextStyle
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ru.lumastack.lumawork.data.ftp.FtpTransfer
import ru.lumastack.lumawork.data.ftp.FtpTransferGateway
import ru.lumastack.lumawork.data.ftp.FtpTransferProgress
import ru.lumastack.lumawork.data.ftp.FtpTransferState
import ru.lumastack.lumawork.data.simpleone.ClosedRequestsXlsxExport

internal class DemoDocuments(private val context: Context) {
    private val directory = File(context.cacheDir, "training-documents").apply { mkdirs() }
    val car: ByteArray? by lazy { runCatching { context.assets.open(DEMO_CAR_ASSET).use { it.readBytes() } }.getOrNull() }
    val pdf by lazy {
        ByteArrayOutputStream().use { output ->
            val document = PdfDocument()
            try {
                val page = document.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create())
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(20, 53, 80); textSize = 26f }
                page.canvas.drawText("Учебный документ", 56f, 90f, paint)
                paint.textSize = 15f
                page.canvas.drawText("Синтетический пример для руководства «Инженер».", 56f, 132f, paint)
                page.canvas.drawText("Без реквизитов и персональных данных.", 56f, 167f, paint)
                document.finishPage(page)
                document.writeTo(output)
            } finally {
                document.close()
            }
            output.toByteArray()
        }
    }
    val cover by lazy {
        val bitmap = Bitmap.createBitmap(1200, 700, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, 1200f, 700f, Color.rgb(12, 40, 59), Color.rgb(25, 105, 95), Shader.TileMode.CLAMP)
        canvas.drawPaint(paint)
        paint.shader = null
        paint.color = Color.argb(64, 218, 255, 217)
        paint.strokeWidth = 3f
        for (line in 1..8) canvas.drawLine(660f, line * 84f, 1200f, line * 84f - 120f, paint)
        paint.color = Color.rgb(211, 245, 229)
        paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        paint.textSize = 38f
        canvas.drawText("УЧЕБНЫЙ ВЫПУСК", 80f, 176f, paint)
        paint.textSize = 83f
        canvas.drawText("Маршруты", 80f, 309f, paint)
        canvas.drawText("и отчёты", 80f, 402f, paint)
        ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
            output.toByteArray()
        }
    }
    fun document(id: String, title: String): JsonObject = buildJsonObject {
        put("id", id); put("title", title); put("fileName", "$title.pdf")
        put("mimeType", "application/pdf"); put("sizeBytes", pdf.size)
    }

    fun receipts(state: DemoState) = listOf("fiscal" to "Учебный фискальный чек", "bank" to "Учебный банковский чек").mapIndexed { index, (kind, title) ->
        val timestamp = state.today.atTime(12, 0).toInstant(ZoneOffset.UTC).toString()
        JsonObject(document("00000000-0000-4000-8000-00000000000" + (index + 1), title) + buildJsonObject {
            put("month", state.month.toString()); put("kind", kind); put("createdAt", timestamp); put("updatedAt", timestamp)
        })
    }

    fun uri(name: String, bytes: ByteArray): Uri {
        val file = File(directory, name.replace('/', '_').replace(92.toChar(), '_'))
        file.writeBytes(bytes)
        return FileProvider.getUriForFile(context, context.packageName + ".files", file)
    }

    fun gsWorkbook(state: DemoState): ByteArray {
        val period = state.month.minusMonths(1)
        val monthName = period.month.getDisplayName(TextStyle.FULL_STANDALONE, Locale.forLanguageTag("ru"))
        val pl = mapOf("M3" to monthName, "Q3" to period.year.toString(),
            "E5" to "Корнеев Артём, старший инженер, Демо-служба", "E6" to HOME_ADDRESS,
            "Q8" to "на конец периода", "AE8" to DEMO_ODOMETER.toString(), "C11" to "Мастер Демо Учебный",
            "C12" to "ФИО уполномоченного сотрудника", "D15" to "DEMO-POS", "AJ15" to "POS",
            "D16" to "DEMO-ARM", "AJ16" to "АРМ", "J7" to DEMO_CAR, "AE7" to DEMO_PLATE,
            "AC5" to "УЧЕБНОЕ", "AC6" to "DEMO-FUEL-01")
        val sz = mapOf("C3" to "Сотрудник", "Q3" to "Корнеев А.")
        val fuel = mapOf("A3" to "Корнеев Артём", "C3" to "8,5", "A5" to "Вид топлива",
            "A6" to "АИ-95", "B6" to "13,5", "A9" to "ФИО Корнеев А.")
        return workbook(linkedMapOf("ПЛ-ТК" to pl, "СЗ-ТК" to sz, "Отчет по ТК" to fuel))
    }

    private fun workbook(sheets: Map<String, Map<String, String>>): ByteArray {
        // Each sheet comes from the same OOXML table writer used by archive export.
        val parts = linkedMapOf<String, ByteArray>()
        for ((index, entry) in sheets.entries.withIndex()) {
            val (name, cells) = entry
            val table = List(20) { r -> List(36) { c ->
                val column = if (c < 26) ('A' + c).toString() else "A" + ('A' + c - 26)
                cells[column + (r + 1)].orEmpty()
            } }
            val book = ClosedRequestsXlsxExport.createTable(name, table.first(), table.drop(1))
            ZipInputStream(book.inputStream()).use { input ->
                while (true) {
                    val part = input.nextEntry ?: break
                    val bytes = input.readBytes()
                    if (part.name == "xl/worksheets/sheet1.xml") {
                        parts["xl/worksheets/sheet" + (index + 1) + ".xml"] = bytes
                    } else if (index == 0) parts[part.name] = bytes
                }
            }
        }
        fun addXml(path: String, closing: String, content: String) {
            parts[path] = parts.getValue(path).decodeToString().replace(closing, content + closing).encodeToByteArray()
        }
        for ((offset, name) in sheets.keys.drop(1).withIndex()) {
            val id = offset + 2
            addXml("xl/workbook.xml", "</sheets>", """<sheet name="$name" sheetId="$id" r:id="rId$id"/>""")
            addXml("xl/_rels/workbook.xml.rels", "</Relationships>", """<Relationship Id="rId$id" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet$id.xml"/>""")
            addXml("[Content_Types].xml", "</Types>", """<Override PartName="/xl/worksheets/sheet$id.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""")
        }
        return ByteArrayOutputStream().use { output ->
            ZipOutputStream(output).use { zip ->
                for ((name, bytes) in parts) {
                    zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            output.toByteArray()
        }
    }
}

internal class DemoFtpGateway(context: Context, private val documents: DemoDocuments) : FtpTransferGateway {
    private val directory = File(context.cacheDir, "ftp-downloads")
    private val started = ConcurrentHashMap<String, Long>()
    private fun target(record: FtpTransfer) = File(File(directory, record.id), record.fileName)

    override suspend fun enqueue(token: String, record: FtpTransfer): Long = withContext(Dispatchers.IO) {
        check(token == DEMO_TOKEN)
        val file = target(record)
        check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
        if (record.folderArchive) ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("Учебная памятка.pdf"))
            zip.write(documents.pdf)
            zip.closeEntry()
        } else file.writeBytes(documents.pdf)
        started[record.id] = SystemClock.elapsedRealtime()
        1L
    }

    override suspend fun progress(record: FtpTransfer): FtpTransferProgress? = withContext(Dispatchers.IO) {
        val file = target(record)
        if (!file.isFile) return@withContext null
        val time = started[record.id]?.let { SystemClock.elapsedRealtime() - it } ?: 4_000
        val state = if (time >= 4_000) FtpTransferState.Completed else FtpTransferState.Downloading
        FtpTransferProgress(state, file.length() * time.coerceAtMost(4_000) / 4_000, file.length())
    }

    override suspend fun remove(record: FtpTransfer) {
        withContext(Dispatchers.IO) { target(record).delete(); started.remove(record.id) }
    }

    override suspend fun file(record: FtpTransfer): File? = withContext(Dispatchers.IO) { target(record).takeIf(File::isFile) }

    override suspend fun saveToFolder(record: FtpTransfer, destinationCreated: suspend (String) -> Unit, isActive: suspend () -> Boolean): String =
        error("В учебной сборке файлы сохраняются внутри приложения.")
}
