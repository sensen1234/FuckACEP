package core.io

import core.exception.IllegalFileException
import core.external.Zstd
import core.model.DEFAULT_BPM
import core.model.DEFAULT_METER_HIGH
import core.model.DEFAULT_METER_LOW
import core.model.ExportNotification
import core.model.ExportResult
import core.model.Feature
import core.model.FeatureConfig
import core.model.Format
import core.model.ImportParams
import core.model.ImportWarning
import core.model.Note
import core.model.Pitch
import core.model.Project
import core.model.Tempo
import core.model.TimeSignature
import core.model.Track
import core.model.contains
import core.process.pitch.getRelativeData
import core.process.validateNotes
import core.util.nameWithoutExtension
import core.util.readText
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Uint8Array
import org.khronos.webgl.get
import org.w3c.files.Blob
import org.w3c.files.BlobPropertyBag
import org.w3c.files.File

@Suppress("SpellCheckingInspection")
object Acep {
    suspend fun parse(
        file: File,
        params: ImportParams,
    ): Project {
        val innerJson = tryParseInnerJson(file)

        val warnings = mutableListOf<ImportWarning>()

        val timeSignatures =
            innerJson.timeSignatures
                .map { ts ->
                    TimeSignature(
                        measurePosition = ts.barPos.toInt(),
                        numerator = ts.numerator,
                        denominator = ts.denominator,
                    )
                }.takeIf { it.isNotEmpty() }
                ?: listOf(TimeSignature.default).also {
                    warnings.add(ImportWarning.TimeSignatureNotFound)
                }

        val tempos =
            innerJson.tempos
                .map { tempo ->
                    Tempo(
                        tickPosition = tempo.position.toLong(),
                        bpm = tempo.bpm,
                    )
                }.takeIf { it.isNotEmpty() }
                ?: listOf(Tempo(tickPosition = 0, bpm = DEFAULT_BPM)).also {
                    warnings.add(ImportWarning.TempoNotFound)
                }

        val singTracks = innerJson.tracks.filter { it.type == TRACK_TYPE_SING }

        val tracks =
            singTracks.mapIndexed { index, track ->
                parseTrack(index, track, params)
            }

        return Project(
            format = format,
            inputFiles = listOf(file),
            name = file.nameWithoutExtension,
            tracks = tracks,
            timeSignatures = timeSignatures,
            tempos = tempos,
            measurePrefix = 0,
            importWarnings = warnings,
        )
    }

    private fun parseTrack(
        index: Int,
        track: AcepTrack,
        params: ImportParams,
    ): Track {
        val name = track.name.takeIf { it.isNotBlank() } ?: "Track ${index + 1}"
        val allNotes =
            track.patterns
                .flatMap { pattern ->
                    pattern.notes.map { note ->
                        val absolutePos = pattern.pos + note.pos
                        Note(
                            id = 0,
                            key = note.pitch,
                            lyric = note.lyric.takeIf { it.isNotBlank() && it != LYRIC_REST } ?: params.defaultLyric,
                            tickOn = absolutePos.toLong(),
                            tickOff = (absolutePos + note.dur).toLong(),
                        )
                    }
                }.sortedBy { it.tickOn }

        val pitch =
            if (params.simpleImport) {
                null
            } else {
                parsePitch(track)
            }

        return Track(
            id = index,
            name = name,
            notes = allNotes,
            pitch = pitch,
        ).validateNotes()
    }

    private fun parsePitch(track: AcepTrack): Pitch? {
        val pitchPoints = mutableListOf<Pair<Long, Double?>>()

        for (pattern in track.patterns) {
            val pitchDeltaList = pattern.parameters?.pitchDelta ?: continue
            val patternPos = pattern.pos.toLong()

            for (pitchDelta in pitchDeltaList) {
                val offset = pitchDelta.offset.toLong()
                val values = pitchDelta.values
                for (tickIndex in values.indices) {
                    val centValue = values[tickIndex]
                    // Skip extreme negative values that indicate silence
                    if (centValue <= SILENCE_CENT_THRESHOLD) continue
                    val absoluteTick = patternPos + offset + tickIndex
                    val semitoneValue = centValue / CENTS_PER_SEMITONE
                    pitchPoints.add(absoluteTick to semitoneValue)
                }
            }
        }

        if (pitchPoints.isEmpty()) return null

        // Merge same-tick points and sort
        val merged =
            pitchPoints
                .groupBy { it.first }
                .map { (tick, points) ->
                    val nonNullValues = points.mapNotNull { it.second }
                    tick to nonNullValues.averageOrNull()
                }.sortedBy { it.first }

        return Pitch(merged, isAbsolute = false).takeIf { it.data.isNotEmpty() }
    }

    /**
     * Try to parse the ACEP file in multiple ways:
     * 1. Outer JSON with base64-encoded zstd content (standard format)
     * 2. Raw zstd-compressed JSON (some ACEP files)
     * 3. Plain uncompressed JSON (some ACEP files)
     */
    private suspend fun tryParseInnerJson(file: File): AcepInner {
        // Strategy 1: Try outer JSON with base64 zstd content
        val outerText = file.readText()
        try {
            val outerJson = jsonSerializer.decodeFromString(AcepOuter.serializer(), outerText)
            if (outerJson.compressMethod == COMPRESS_METHOD_ZSTD) {
                val compressedBytes = base64ToUint8Array(outerJson.content)
                val decompressedBytes = Zstd.decompress(compressedBytes)
                val innerText = uint8ArrayToString(decompressedBytes)
                return jsonSerializer.decodeFromString(AcepInner.serializer(), innerText)
            }
        } catch (_: Exception) {
            // Not a valid outer JSON, try other strategies
        }

        // Strategy 2: Try reading as binary and zstd-decompress
        try {
            val fileBytes = readFileAsUint8Array(file)
            val decompressedBytes = Zstd.decompress(fileBytes)
            val innerText = uint8ArrayToString(decompressedBytes)
            return jsonSerializer.decodeFromString(AcepInner.serializer(), innerText)
        } catch (_: Exception) {
            // Not raw zstd compressed, try next strategy
        }

        // Strategy 3: Try parsing as plain JSON (AcepInner directly)
        try {
            return jsonSerializer.decodeFromString(AcepInner.serializer(), outerText)
        } catch (_: Exception) {
            // All strategies failed
        }

        throw IllegalFileException.IllegalAcepFile()
    }

    private suspend fun readFileAsUint8Array(file: File): Uint8Array {
        val arrayBuffer = readBlobAsArrayBuffer(file)
        return Uint8Array(arrayBuffer)
    }

    private suspend fun readBlobAsArrayBuffer(blob: Blob): ArrayBuffer =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val reader = js("new FileReader()")
            reader.onload = {
                val result: ArrayBuffer = reader.result as ArrayBuffer
                cont.resumeWith(Result.success(result))
            }
            reader.onerror = {
                cont.resumeWith(Result.failure(Exception("Failed to read file as ArrayBuffer")))
            }
            reader.readAsArrayBuffer(blob)
        }

    fun generate(
        project: Project,
        features: List<FeatureConfig>,
    ): ExportResult {
        val innerJson = generateInnerJson(project, features)
        val innerText = jsonSerializer.encodeToString(AcepInner.serializer(), innerJson)

        // Encode: string → UTF-8 bytes → zstd compress → base64
        val innerBytes = stringToUint8Array(innerText)
        val compressedBytes = Zstd.compress(innerBytes)
        val contentBase64 = uint8ArrayToBase64(compressedBytes)

        val outerJson =
            AcepOuter(
                compressMethod = COMPRESS_METHOD_ZSTD,
                content = contentBase64,
                version = ACEP_VERSION,
            )
        val outerText = jsonSerializer.encodeToString(AcepOuter.serializer(), outerJson)

        val blob = Blob(arrayOf(outerText), BlobPropertyBag("application/octet-stream"))
        val name = format.getFileName(project.name)
        val notifications = mutableListOf<ExportNotification>()
        if (features.contains(Feature.ConvertPitch)) {
            notifications.add(ExportNotification.PitchDataExported)
        }
        return ExportResult(blob, name, notifications)
    }

    private fun generateInnerJson(
        project: Project,
        features: List<FeatureConfig>,
    ): AcepInner {
        val tracks =
            project.tracks.map { track ->
                generateTrack(track, project, features)
            }

        val tempos =
            project.tempos.map { tempo ->
                AcepTempo(
                    bpm = tempo.bpm,
                    position = tempo.tickPosition.toDouble(),
                )
            }

        val timeSignatures =
            project.timeSignatures.map { ts ->
                AcepTimeSignature(
                    barPos = ts.measurePosition.toDouble(),
                    numerator = ts.numerator,
                    denominator = ts.denominator,
                )
            }

        val lastTickOff = project.tracks.flatMap { it.notes }.maxOfOrNull { it.tickOff } ?: 0L

        return AcepInner(
            tracks = tracks,
            tempos = tempos,
            timeSignatures = timeSignatures,
            duration = lastTickOff.toDouble(),
        )
    }

    private fun generateTrack(
        track: Track,
        project: Project,
        features: List<FeatureConfig>,
    ): AcepTrack {
        // All notes go into a single pattern starting at tick 0
        val notes =
            track.notes.map { note ->
                AcepNote(
                    pos = note.tickOn.toDouble(),
                    dur = note.length.toDouble(),
                    pitch = note.key,
                    lyric =
                        if (note.lyric ==
                            project.tracks
                                .firstOrNull()
                                ?.notes
                                ?.firstOrNull()
                                ?.lyric
                        ) {
                            note.lyric
                        } else {
                            note.lyric
                        },
                )
            }

        val lastTickOff = track.notes.lastOrNull()?.tickOff ?: 0L

        val parameters = generateParameters(track, features)

        val pattern =
            AcepPattern(
                pos = 0.0,
                dur = lastTickOff.toDouble(),
                clipPos = 0.0,
                clipDur = lastTickOff.toDouble(),
                notes = notes,
                parameters = parameters,
            )

        return AcepTrack(
            type = TRACK_TYPE_SING,
            name = track.name,
            patterns = listOf(pattern),
        )
    }

    private fun generateParameters(
        track: Track,
        features: List<FeatureConfig>,
    ): AcepParameters? {
        if (!features.contains(Feature.ConvertPitch)) return null

        val pitchData = track.pitch?.getRelativeData(track.notes) ?: return null
        if (pitchData.isEmpty()) return null

        // Convert relative pitch data (semitones) to cent values for ACEP
        // One value per tick
        val firstTick = pitchData.first().first
        val lastTick = pitchData.last().first

        if (lastTick <= firstTick) return null

        // Sample pitch at each tick position
        val values = mutableListOf<Double>()
        var dataIndex = 0
        for (tick in firstTick..lastTick) {
            // Advance to the right pitch segment
            while (dataIndex < pitchData.size - 1 && pitchData[dataIndex + 1].first <= tick) {
                dataIndex++
            }
            val centValue = pitchData[dataIndex].second * CENTS_PER_SEMITONE
            values.add(centValue)
        }

        if (values.isEmpty()) return null

        val pitchDelta =
            listOf(
                AcepPitchDelta(
                    offset = firstTick.toDouble(),
                    type = PITCH_DELTA_TYPE_DATA,
                    values = values,
                ),
            )

        return AcepParameters(pitchDelta = pitchDelta)
    }

    private fun base64ToUint8Array(base64: String): Uint8Array {
        val binaryString: dynamic = js("globalThis").atob(base64)
        val len = binaryString.length as Int
        val bytes = ByteArray(len) { i -> (binaryString.charCodeAt(i) as Int).toByte() }
        return Uint8Array(bytes.toTypedArray())
    }

    private fun uint8ArrayToString(data: Uint8Array): String {
        val len = data.length
        val bytes = ByteArray(len) { i -> (data[i].toInt() and 0xFF).toByte() }
        return bytes.decodeToString()
    }

    private fun stringToUint8Array(text: String): Uint8Array {
        val bytes = text.encodeToByteArray()
        return Uint8Array(bytes.toTypedArray())
    }

    private fun uint8ArrayToBase64(data: Uint8Array): String {
        val len = data.length
        val bytes = ByteArray(len) { i -> (data[i].toInt() and 0xFF).toByte() }
        // Build a binary string from bytes, then use btoa
        val binaryString =
            bytes.joinToString("") { b ->
                val code = b.toInt() and 0xFF
                js("String.fromCharCode(code)") as String
            }
        return js("globalThis.btoa(binaryString)") as String
    }

    private val jsonSerializer =
        Json {
            isLenient = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    private const val COMPRESS_METHOD_ZSTD = "zstd"
    private const val TRACK_TYPE_SING = "sing"
    private const val LYRIC_REST = "-"
    private const val ACEP_VERSION = 2
    private const val CENTS_PER_SEMITONE = 100.0
    private const val SILENCE_CENT_THRESHOLD = -75.0
    private const val PITCH_DELTA_TYPE_DATA = "data"

    private val format = Format.Acep

    @Serializable
    private data class AcepOuter(
        val compressMethod: String = "",
        val content: String = "",
        val version: Int = 0,
    )

    @Serializable
    private data class AcepInner(
        val tracks: List<AcepTrack> = listOf(),
        val tempos: List<AcepTempo> = listOf(),
        val timeSignatures: List<AcepTimeSignature> = listOf(),
        val duration: Double = 0.0,
    )

    @Serializable
    private data class AcepTrack(
        val type: String = "",
        val name: String = "",
        val patterns: List<AcepPattern> = listOf(),
    )

    @Serializable
    private data class AcepPattern(
        val pos: Double = 0.0,
        val dur: Double = 0.0,
        val clipPos: Double = 0.0,
        val clipDur: Double = 0.0,
        val color: String = "",
        val enabled: Boolean = true,
        val name: String = "",
        val notes: List<AcepNote> = listOf(),
        val parameters: AcepParameters? = null,
    )

    @Serializable
    private data class AcepNote(
        val pos: Double = 0.0,
        val dur: Double = 0.0,
        val pitch: Int = 0,
        val lyric: String = "",
    )

    @Serializable
    private data class AcepTempo(
        val bpm: Double = DEFAULT_BPM,
        val position: Double = 0.0,
    )

    @Serializable
    private data class AcepTimeSignature(
        val barPos: Double = 0.0,
        val numerator: Int = DEFAULT_METER_HIGH,
        val denominator: Int = DEFAULT_METER_LOW,
    )

    @Serializable
    private data class AcepParameters(
        val pitchDelta: List<AcepPitchDelta> = listOf(),
    )

    @Serializable
    private data class AcepPitchDelta(
        val offset: Double = 0.0,
        val type: String = "",
        val values: List<Double> = listOf(),
    )
}

private fun List<Double>.averageOrNull(): Double? = if (isEmpty()) null else average()
