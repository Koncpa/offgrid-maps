package cz.offgrid.maps.data.tracking

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import cz.offgrid.maps.domain.model.TrackPoint
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.Reader
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.SAXParserFactory
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Summary statistics parsed from a saved GPX route/track file.
 */
data class GpxRouteSummary(
    val pointCount: Int,
    val distanceKm: Double,
    val ascentMeters: Int
)

/**
 * Result of a single-pass GPX import containing both the persisted internal file and its parsed route points.
 */
data class ImportedGpxRoute(
    val file: File,
    val points: List<TrackPoint>
)

/**
 * Exporter, importer, and parser for standard GPX 1.1 files (compatible with Mapy.com, Garmin, Strava, Komoot).
 */
object GpxExporter {

    private const val RECOVERY_FILE_NAME = ".active_recovery.gpx"

    /** Hard cap (10 MB) for untrusted GPX imports to prevent watch OOM or flash exhaustion. */
    internal const val MAX_IMPORT_BYTES = 10L * 1024L * 1024L

    private val invalidExternalTrackSignatures: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Saves recorded track points atomically to a non-colliding `.gpx` file in private internal storage
     * (`/files/tracks/`). Public export to `Download/OffGridMaps/` happens only on explicit user share/export.
     */
    fun saveTrackToGpx(context: Context, points: List<TrackPoint>, prefix: String = "hike"): File? {
        if (points.isEmpty()) return null

        val tracksDir = getTracksDir(context)
        val fileTimestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val gpxFile = resolveNonCollidingGpxFile(tracksDir, "${prefix}_$fileTimestamp")
        val tmpFile = File(tracksDir, ".${gpxFile.name}.tmp")

        val xmlContent = buildGpxXml("Hike $fileTimestamp", points)
        tmpFile.writeText(xmlContent)
        if (!tmpFile.renameTo(gpxFile)) {
            gpxFile.writeText(xmlContent)
            tmpFile.delete()
        }
        if (!gpxFile.exists() || gpxFile.length() == 0L) {
            return null
        }

        clearRecoveryCheckpoint(context)
        return gpxFile
    }

    /**
     * Periodically checkpoints the active track to disk atomically so a sudden power loss
     * mid-write never corrupts or truncates the previous checkpoint.
     */
    fun saveRecoveryCheckpoint(context: Context, points: List<TrackPoint>) {
        if (points.isEmpty()) return
        val tracksDir = getTracksDir(context)
        val tmpFile = File(tracksDir, "$RECOVERY_FILE_NAME.tmp")
        val recoveryFile = File(tracksDir, RECOVERY_FILE_NAME)
        tmpFile.writeText(buildGpxXml("Recovered hike", points))
        if (!tmpFile.renameTo(recoveryFile)) {
            recoveryFile.writeText(tmpFile.readText())
            tmpFile.delete()
        }
    }

    /**
     * Removes the temporary recovery checkpoint file after a clean track save.
     */
    fun clearRecoveryCheckpoint(context: Context) {
        val tracksDir = getTracksDir(context)
        listOf(RECOVERY_FILE_NAME, "$RECOVERY_FILE_NAME.tmp").forEach { name ->
            val file = File(tracksDir, name)
            if (file.exists()) {
                file.delete()
            }
        }
    }

    /**
     * Checks at app startup whether an unfinished track checkpoint exists on disk (e.g. after battery depletion)
     * and atomically promotes it to a permanent private `.gpx` file without risking data loss on rename failure.
     */
    fun recoverUnfinishedTrackIfAny(context: Context): File? {
        if (TrackingManager.isTracking.value) return null
        val tracksDir = getTracksDir(context)
        val recoveryFile = File(tracksDir, RECOVERY_FILE_NAME)
        if (!recoveryFile.exists()) return null

        val points = parseGpxFile(recoveryFile)
        if (points.isEmpty()) {
            recoveryFile.delete()
            return null
        }

        val fileTimestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(recoveryFile.lastModified()))
        val recoveredFile = resolveNonCollidingGpxFile(tracksDir, "recovered_$fileTimestamp")
        val xmlContent = recoveryFile.readText()
        if (!recoveryFile.renameTo(recoveredFile)) {
            recoveredFile.writeText(xmlContent)
            if (recoveredFile.exists() && recoveredFile.length() > 0L) {
                recoveryFile.delete()
            } else {
                return null
            }
        }
        return if (recoveredFile.exists() && recoveredFile.length() > 0L) recoveredFile else null
    }

    /**
     * Reads UTF-8 text from [input] up to [maxBytes], returning `null` if the stream exceeds the cap.
     */
    internal fun readBoundedUtf8(input: InputStream, maxBytes: Long = MAX_IMPORT_BYTES): String? {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            if (n > 0) baos.write(buf, 0, n)
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    /**
     * Picks a non-colliding `.gpx` destination inside [tracksDir] so imports and rapid saves
     * never silently overwrite existing hikes.
     */
    internal fun resolveNonCollidingGpxFile(tracksDir: File, baseName: String): File {
        val first = File(tracksDir, "$baseName.gpx")
        if (!first.exists()) return first
        for (suffix in 2..999) {
            val candidate = File(tracksDir, "${baseName}_$suffix.gpx")
            if (!candidate.exists()) return candidate
        }
        return File(tracksDir, "${baseName}_${System.currentTimeMillis()}.gpx")
    }

    /**
     * Guards against Confused Deputy `file://` or self-FileProvider URI attacks attempting to read
     * private application storage (`files/`, `shared_prefs/`, `databases/`, `/proc/`, `/sys/`).
     */
    internal fun isSafeImportUri(context: Context, uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        return when (scheme) {
            "content" -> {
                val authority = uri.authority?.lowercase(Locale.US) ?: ""
                authority != "${context.packageName.lowercase(Locale.US)}.fileprovider"
            }
            "file" -> {
                val rawPath = uri.path ?: return false
                val canonical = try {
                    File(rawPath).canonicalPath
                } catch (_: Exception) {
                    return false
                }
                if (canonical.startsWith("/proc/") || canonical.startsWith("/sys/")) {
                    return false
                }
                val dataDir = context.applicationInfo?.dataDir?.let { File(it) } ?: context.filesDir.parentFile
                val protectedDirs = buildList {
                    add(context.filesDir)
                    add(context.noBackupFilesDir)
                    if (dataDir != null) {
                        add(File(dataDir, "shared_prefs"))
                        add(File(dataDir, "databases"))
                        add(File(dataDir, "code_cache"))
                    }
                }
                protectedDirs.none { dir ->
                    try {
                        val dirCanonical = dir.canonicalPath
                        val prefix = if (dirCanonical.endsWith(File.separator)) dirCanonical else dirCanonical + File.separator
                        canonical == dirCanonical || canonical.startsWith(prefix)
                    } catch (_: Exception) {
                        true
                    }
                }
            }
            else -> false
        }
    }

    /**
     * Single-pass GPX import from [uri] returning both the saved internal [File] and already-parsed [TrackPoint] list.
     */
    fun importGpxRouteFromUri(
        context: Context,
        uri: Uri,
        maxBytes: Long = MAX_IMPORT_BYTES
    ): ImportedGpxRoute? {
        if (!isSafeImportUri(context, uri)) return null
        return try {
            val content = context.contentResolver.openInputStream(uri)?.use { stream ->
                readBoundedUtf8(stream, maxBytes)
            } ?: return null
            val points = parseGpxContent(content)
            if (points.isEmpty()) return null

            val rawName = resolveDisplayName(context, uri)
                ?.removeSuffix(".gpx")
                ?.removeSuffix(".GPX")
                ?.replace(Regex("""[^a-zA-Z0-9_\-ěščřžýáíéúůťďňĚŠČŘŽÝÁÍÉÚŮŤĎŇ ]"""), "_")
                ?.trim()
                ?.take(80)
                ?.takeIf { it.isNotEmpty() }
                ?: "import_${SimpleDateFormat("MMdd_HHmm", Locale.US).format(Date())}"

            val targetFile = resolveNonCollidingGpxFile(getTracksDir(context), rawName)
            targetFile.writeText(content)
            ImportedGpxRoute(file = targetFile, points = points)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Imports a .gpx file from a Uri (e.g. system file picker or Bluetooth / Quick Share).
     * Enforces [maxBytes] size cap, Confused Deputy URI validation, and non-colliding filenames.
     */
    fun importGpxFromUri(context: Context, uri: Uri, maxBytes: Long = MAX_IMPORT_BYTES): File? =
        importGpxRouteFromUri(context, uri, maxBytes)?.file

    fun summarizeGpxFile(file: File): GpxRouteSummary = summarizePoints(parseGpxFile(file))

    internal fun summarizePoints(points: List<TrackPoint>): GpxRouteSummary {
        if (points.size < 2) {
            return GpxRouteSummary(pointCount = points.size, distanceKm = 0.0, ascentMeters = 0)
        }
        var distMeters = 0.0
        var ascent = 0.0
        for (i in 0 until points.size - 1) {
            val a = points[i]
            val b = points[i + 1]
            distMeters += TrackingManager.calculateDistanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)
            val altA = a.altitudeMeters
            val altB = b.altitudeMeters
            if (altA != null && altB != null && altB > altA) {
                ascent += (altB - altA)
            }
        }
        return GpxRouteSummary(
            pointCount = points.size,
            distanceKm = distMeters / 1000.0,
            ascentMeters = ascent.roundToInt()
        )
    }

    /**
     * Copies a saved .gpx file to the public `Download/OffGridMaps/` folder.
     */
    fun exportGpxBackup(context: Context, file: File): Boolean {
        if (!file.exists()) return false
        return try {
            exportToPublicDownloads(context, file.name, file.readText())
        } catch (_: Exception) {
            false
        }
    }

    private fun resolveShareIntent(context: Context, file: File): Intent? {
        val uri = try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (_: Exception) {
            return null
        }
        val mimeCandidates = arrayOf("application/gpx+xml", "application/octet-stream", "*/*")
        for (mime in mimeCandidates) {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (intent.resolveActivity(context.packageManager) != null) {
                return intent
            }
        }
        return null
    }

    fun hasShareTarget(context: Context, file: File): Boolean {
        return file.exists() && resolveShareIntent(context, file) != null
    }

    fun launchSystemShareIfAvailable(context: Context, file: File): Boolean {
        if (!file.exists()) return false
        val shareIntent = resolveShareIntent(context, file) ?: return false
        return try {
            val chooser = Intent.createChooser(shareIntent, "Share GPX").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Exports a .gpx file to `Download/OffGridMaps/` and opens the system share sheet
     * if a compatible transfer receiver exists on the watch.
     */
    fun shareAndExportGpxFile(context: Context, file: File): Boolean {
        if (!file.exists()) return false
        val exportedToDownloads = exportGpxBackup(context, file)
        return launchSystemShareIfAvailable(context, file) || exportedToDownloads
    }

    /**
     * Writes a copy of the .gpx file to the public `Download/OffGridMaps/` folder (permissionless on Android 10+).
     */
    private fun exportToPublicDownloads(context: Context, fileName: String, xmlContent: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val contentValues = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/gpx+xml")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/OffGridMaps")
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        out.write(xmlContent.toByteArray(Charsets.UTF_8))
                    }
                    true
                } else {
                    false
                }
            } else {
                @Suppress("DEPRECATION")
                val dlDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "OffGridMaps")
                if (!dlDir.exists()) dlDir.mkdirs()
                File(dlDir, fileName).writeText(xmlContent)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    internal fun buildGpxXml(trackName: String, points: List<TrackPoint>): String {
        val isoFormatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val sb = StringBuilder()
        sb.appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        sb.appendLine("""<gpx version="1.1" creator="OffGrid Maps Wear OS" xmlns="http://www.topografix.com/GPX/1/1">""")
        sb.appendLine("""  <trk>""")
        sb.appendLine("""    <name>${escapeXml(trackName)}</name>""")
        sb.appendLine("""    <trkseg>""")

        for (pt in points) {
            sb.append("""      <trkpt lat="${pt.latitude}" lon="${pt.longitude}">""")
            val ele = pt.altitudeMeters
            if (ele != null && ele.isFinite()) {
                sb.append("<ele>")
                appendFixed1Decimal(sb, ele)
                sb.append("</ele>")
            }
            val timeStr = isoFormatter.format(Date(pt.timestampMillis))
            sb.append("""<time>$timeStr</time>""")
            sb.appendLine("""</trkpt>""")
        }

        sb.appendLine("""    </trkseg>""")
        sb.appendLine("""  </trk>""")
        sb.appendLine("""</gpx>""")
        return sb.toString()
    }

    internal fun appendFixed1Decimal(sb: StringBuilder, value: Double) {
        val scaled = (value * 10.0).roundToLong()
        if (scaled < 0L) sb.append('-')
        val absScaled = abs(scaled)
        sb.append(absScaled / 10L)
        sb.append('.')
        sb.append(absScaled % 10L)
    }

    private fun escapeXml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    /**
     * Returns all saved .gpx routes (automatically syncing any .gpx files placed in Download or external files).
     */
    fun listSavedGpxFiles(context: Context): List<File> {
        val dir = getTracksDir(context)
        cleanupLegacySampleTracks(dir)
        syncExternalGpxDirectories(context, dir)
        return dir.listFiles { f ->
            f.isFile && !f.name.startsWith(".") && f.extension.equals("gpx", ignoreCase = true)
        }?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    /**
     * Scans the public Download folder and external app storage (`/sdcard/Android/data/cz.offgrid.maps/files/tracks`)
     * and automatically imports newly added valid `.gpx` routes unless previously deleted by the user.
     */
    private fun syncExternalGpxDirectories(context: Context, internalTracksDir: File) {
        val deletedNames = getDeletedTrackNames(internalTracksDir)
        val candidateDirs = mutableListOf<File>()
        context.getExternalFilesDir("tracks")?.let { candidateDirs.add(it) }
        context.getExternalFilesDir(null)?.let { candidateDirs.add(it) }
        @Suppress("DEPRECATION")
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)?.let { dl ->
            candidateDirs.add(dl)
            candidateDirs.add(File(dl, "OffGridMaps"))
        }

        for (extDir in candidateDirs) {
            val files = try {
                extDir.listFiles { f ->
                    f.isFile && !f.name.startsWith(".") && f.extension.equals("gpx", ignoreCase = true)
                }
            } catch (_: Exception) {
                null
            } ?: continue

            for (extFile in files) {
                if (deletedNames.contains(extFile.name)) continue
                val target = File(internalTracksDir, extFile.name)
                if (!target.exists() && extFile.length() in 1L..MAX_IMPORT_BYTES) {
                    val signature = "${extFile.absolutePath}:${extFile.lastModified()}:${extFile.length()}"
                    if (invalidExternalTrackSignatures.contains(signature)) continue
                    if (parseGpxFile(extFile).isEmpty()) {
                        invalidExternalTrackSignatures.add(signature)
                        continue
                    }
                    try {
                        extFile.copyTo(target, overwrite = false)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    /**
     * Parses route points from a GPX 1.1 file via streaming [XmlPullParser]
     * (supports both `<trkpt>` and `<rtept>` from Mapy.com, O(N), zero ReDoS, XXE-safe).
     */
    fun parseGpxFile(file: File): List<TrackPoint> {
        if (!file.exists() || file.length() > MAX_IMPORT_BYTES) return emptyList()
        return try {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                parseGpxStream(reader)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Parses route points from GPX 1.1 XML content via streaming [XmlPullParser]
     * (independent of lat/lon attribute order, namespaces, or line breaks).
     */
    fun parseGpxContent(xmlContent: String): List<TrackPoint> {
        if (xmlContent.isBlank()) return emptyList()
        return parseGpxStream(StringReader(xmlContent))
    }

    internal fun parseGpxStream(reader: Reader): List<TrackPoint> {
        val points = mutableListOf<TrackPoint>()
        try {
            val factory = SAXParserFactory.newInstance().apply {
                isNamespaceAware = false
                isValidating = false
                listOf(
                    "http://apache.org/xml/features/disallow-doctype-decl" to true,
                    "http://xml.org/sax/features/external-general-entities" to false,
                    "http://xml.org/sax/features/external-parameter-entities" to false,
                    "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false
                ).forEach { (feature, value) ->
                    try {
                        setFeature(feature, value)
                    } catch (_: Exception) {
                    }
                }
            }
            val parser = factory.newSAXParser()
            val handler = object : DefaultHandler() {
                private var inPointTag = false
                private var currentLat: Double? = null
                private var currentLon: Double? = null
                private var currentEle: Double? = null
                private var inEleTag = false
                private val eleBuf = StringBuilder(16)

                override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
                    return InputSource(StringReader(""))
                }

                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    val name = qName ?: localName ?: return
                    if (name.equals("trkpt", ignoreCase = true) || name.equals("rtept", ignoreCase = true)) {
                        var lat: Double? = null
                        var lon: Double? = null
                        if (attributes != null) {
                            for (i in 0 until attributes.length) {
                                val attrName = attributes.getQName(i)
                                if (attrName.equals("lat", ignoreCase = true)) {
                                    lat = attributes.getValue(i)?.trim()?.toDoubleOrNull()
                                } else if (attrName.equals("lon", ignoreCase = true)) {
                                    lon = attributes.getValue(i)?.trim()?.toDoubleOrNull()
                                }
                            }
                        }
                        if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                            inPointTag = true
                            currentLat = lat
                            currentLon = lon
                            currentEle = null
                        } else {
                            inPointTag = false
                        }
                    } else if (inPointTag && name.equals("ele", ignoreCase = true)) {
                        inEleTag = true
                        eleBuf.setLength(0)
                    }
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (inEleTag) {
                        eleBuf.append(ch, start, length)
                    }
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    val name = qName ?: localName ?: return
                    if (inEleTag && name.equals("ele", ignoreCase = true)) {
                        currentEle = eleBuf.toString().trim().toDoubleOrNull()?.takeIf { it.isFinite() }
                        inEleTag = false
                    } else if (inPointTag && (name.equals("trkpt", ignoreCase = true) || name.equals("rtept", ignoreCase = true))) {
                        val lat = currentLat
                        val lon = currentLon
                        if (lat != null && lon != null) {
                            points.add(
                                TrackPoint(
                                    latitude = lat,
                                    longitude = lon,
                                    altitudeMeters = currentEle,
                                    timestampMillis = 0L
                                )
                            )
                        }
                        inPointTag = false
                        inEleTag = false
                    }
                }
            }
            parser.parse(InputSource(reader), handler)
        } catch (_: Exception) {
            // Gracefully return any valid points parsed before malformed XML / security rejection
        }
        return points
    }

    /**
     * Deletes a saved .gpx file from internal storage, removes any matching exported copy from
     * `Download/OffGridMaps` (including Android 10+ [MediaStore.Downloads]), and records its
     * deletion in `.deleted_tracks` so it is not re-imported during folder sync.
     */
    fun deleteGpxFile(file: File, context: Context? = null): Boolean {
        file.parentFile?.let { dir ->
            recordDeletedTrackName(dir, file.name)
        }
        if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                context.contentResolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                    arrayOf(file.name)
                )
            } catch (_: Exception) {
            }
        }
        // Also remove any direct filesystem backup copy in public Download/OffGridMaps
        try {
            @Suppress("DEPRECATION")
            val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            File(dlDir, file.name).takeIf { it.exists() }?.delete()
            File(File(dlDir, "OffGridMaps"), file.name).takeIf { it.exists() }?.delete()
        } catch (_: Exception) {
        }
        return if (file.exists()) file.delete() else false
    }

    private fun getDeletedTrackNames(tracksDir: File): Set<String> {
        val registry = File(tracksDir, ".deleted_tracks")
        if (!registry.exists()) return emptySet()
        return try {
            registry.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun recordDeletedTrackName(tracksDir: File, fileName: String) {
        try {
            val current = getDeletedTrackNames(tracksDir).toMutableSet()
            if (current.add(fileName)) {
                File(tracksDir, ".deleted_tracks").writeText(current.joinToString("\n"))
            }
        } catch (_: Exception) {
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "content") {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        }
        return uri.lastPathSegment
    }

    private fun getTracksDir(context: Context): File {
        return File(context.filesDir, "tracks").apply {
            if (!exists()) mkdirs()
        }
    }

    private fun cleanupLegacySampleTracks(tracksDir: File) {
        val cleanupMarker = File(tracksDir, ".sample_cleanup_v6")
        if (cleanupMarker.exists()) return
        cleanupMarker.writeText("1")

        val legacySeedMarker = File(tracksDir, ".sample_seeded_v5")
        if (legacySeedMarker.exists()) {
            File(tracksDir, "Udoli_Oslava.gpx").takeIf { it.exists() }?.delete()
            legacySeedMarker.delete()
        }
    }
}
