package ru.lumastack.lumawork.ui.requests

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.location.Location
import java.io.File
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest
import okio.ByteString.Companion.toByteString
import ru.lumastack.lumawork.domain.requests.ambiguousMapLocality

/** OSM lookup.py keys. Preserve the complete house and its letter. No base-number fallback. */
internal data class CrimeaAddress(val locality: String, val street: String, val alternate: String,
                                  val house: String, val originalHouse: String) {
    val identity get() = listOf(locality, minOf(street, alternate), house).joinToString("|")

    companion object {
        private val types = mapOf(
            "ул" to "улица", "улица" to "улица", "пер" to "переулок", "переулок" to "переулок",
            "просп" to "проспект", "пр-т" to "проспект", "пр-кт" to "проспект", "проспект" to "проспект",
            "ш" to "шоссе", "шоссе" to "шоссе", "наб" to "набережная", "набережная" to "набережная",
            "бул" to "бульвар", "б-р" to "бульвар", "бульвар" to "бульвар", "пл" to "площадь",
            "площадь" to "площадь", "туп" to "тупик", "тупик" to "тупик", "проезд" to "проезд", "пр-д" to "проезд",
        )
        private val suffix = Regex("""(?:,\s*|\s+)(?:дом|д)?\.?\s*(\d+\s*[а-яa-z]?(?:\s*[/\-]\s*\d+[а-яa-z]?)*(?:[, ]*(?:корпус|корп|к|строение|стр|с)\.?\s*\d+[а-яa-z]?(?:[/\-]\d+[а-яa-z]?)*)*)$""")
        private val prefix = Regex("""^(?:г|город|с|село|п|пгт|поселок|пос)(?:\.\s*|\s+)""")
        private val streetStart = Regex("""\s+(?=(?:ул|улица|пер|переулок|просп|проспект|пр-т|пр-кт|наб|ш|б-р|бул|пл|туп|пр-д|проезд)(?:\.|\s)\s*\S)""")
        private val invalidName = Regex("""\b(район|округ|р-н|ул|улица)\b""")
        private val separators = Regex("""[^\p{L}\p{N}/-]+""")
        private val corpus = Regex(""",?(?:корпус|корп|к)\.?(?=\d)""")
        private val building = Regex(""",?(?:строение|стр|с)\.?(?=\d)""")

        fun parse(normalized: String): CrimeaAddress? {
            val text = normalized.lowercase().replace('ё', 'е')
            val match = suffix.find(text) ?: return null
            val number = match.groupValues[1].filterNot(Char::isWhitespace)
            val house = number.replace(corpus, "к").replace(building, "стр.")
            val parts = text.take(match.range.first).split(',').map { it.trim() }.toMutableList()
            val tail = parts.removeLastOrNull() ?: return null
            parts.addAll(tail.split(streetStart, limit = 2))
            val road = parts.removeLastOrNull() ?: return null
            val name = parts.removeLastOrNull()?.replace(prefix, "") ?: return null
            if (name.isBlank() || ambiguousMapLocality(name) || invalidName.containsMatchIn(name)) return null
            val words = road.split(separators).filter { it.isNotBlank() }.toMutableList()
            if (words.isEmpty()) return null
            val kind = types[words.first()]
            val last = types[words.last()]
            if (words.size == 2 && kind != null && last != null) {
                words[0] = last
                words[1] = kind
            } else if (kind != null) {
                words.removeAt(0)
                words.add(kind)
            } else types[words.last()]?.let { words[words.lastIndex] = it }
            val street = words.joinToString(" ")
            val alternate = if (words.size == 2 && words.all { it in types }) words.reversed().joinToString(" ") else street
            return CrimeaAddress(name, street, alternate, house, number)
        }
    }
}

// The versioned cache is disposable. User overrides are kept separately in SharedPreferences.
internal class CrimeaAddressIndex(private val context: Context) : java.io.Closeable {
    private companion object {
        const val FILE = "crimea-addresses-20261229.sqlite"
        const val SHA = "8ef19a0031372cc61a89d8467d5731b5e32c0621c81cfdb43021251bdc5dd71e"
        const val QUERY = """
            SELECT locality_key, latitude, longitude, geometry_source
            FROM address
            WHERE locality_key IN (SELECT ? UNION SELECT locality_key FROM locality_alias WHERE alias_key=?)
              AND street_key IN (?,?) AND house_key IN (?,?)
            ORDER BY locality_source!='explicit', geometry_source!='polygon', osm_id
        """
    }

    private fun open(): SQLiteDatabase? = try {
        val file = File(context.codeCacheDir, FILE)
        if (!file.exists()) {
            val temp = File.createTempFile("request-map", ".tmp", context.codeCacheDir)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                DigestInputStream(context.assets.open("request-map/$FILE"), digest).use { input ->
                    temp.outputStream().use { input.copyTo(it, 65536) }
                }
                if (digest.digest().toByteString().hex() != SHA || !temp.renameTo(file)) throw IOException("Invalid OSM index")
            } finally {
                temp.delete()
            }
        }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
    } catch (_: IOException) { null } catch (_: SQLiteException) { null }

    private val connection = lazy { open() }
    override fun close() { if (connection.isInitialized()) connection.value?.close() }

    fun lookup(address: CrimeaAddress): RequestPoint? {
        val db = connection.value ?: return null
        val args = with(address) { arrayOf(locality, locality, street, alternate, house, originalHouse) }
        return try {
            db.rawQuery(QUERY, args).use { cursor ->
                val points = mutableListOf<RequestPoint>()
                val distance = FloatArray(1)
                var locality: String? = null
                while (cursor.moveToNext()) {
                    val key = cursor.getString(0)
                    val geometry = cursor.getString(3)
                    val point = RequestPoint(cursor.getDouble(1), cursor.getDouble(2))
                    if (geometry != "polygon" && geometry != "point" || !point.valid ||
                        locality != null && locality != key || ambiguousMapLocality(key)) return null
                    for (previous in points) {
                        Location.distanceBetween(previous.latitude, previous.longitude, point.latitude, point.longitude, distance)
                        if (distance[0] > 25f) return null
                    }
                    locality = key
                    points.add(point)
                }
                points.firstOrNull()
            }
        } catch (_: SQLiteException) { null }
    }
}
