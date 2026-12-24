package ru.injent.service.workbook

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.Workbook
import org.apache.poi.ss.usermodel.WorkbookFactory
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import ru.injent.domain.FileStatus
import ru.injent.service.validator.CellError
import ru.injent.service.validator.GroupHeaderCell
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.time.Instant

@Serializable
internal data class StoredSchedule(
    val id: String,
    val name: String,
    val uploadedAt: Instant,
    val modifiedAt: Instant,
    val status: FileStatus,
    val revision: String,
    val extension: String,
    val fingerprint: String,
    val headers: List<GroupHeaderCell>,
    val errors: List<CellError>,
    val undoRevisions: List<String> = emptyList(),
)

internal class ScheduleWorkbookStore(val root: Path) {
    private val slots = root.resolve("workbooks")
    private val imports = root.resolve("import")

    fun readEntries(): List<StoredSchedule> {
        Files.createDirectories(slots)
        return Files.list(slots).use { directories ->
            directories.filter { it.isDirectory() }.sorted().toList().mapNotNull { slot ->
                val manifest = slot.resolve("schedule.json")
                if (!manifest.isRegularFile()) return@mapNotNull null
                Json.decodeFromString<StoredSchedule>(Files.readString(manifest)).also {
                    require(it.id == slot.name && it.extension in supportedExtensions && UUID.fromString(it.revision).toString() == it.revision)
                    require(it.undoRevisions.size <= MAX_UNDO_ACTIONS && it.undoRevisions.all { revision ->
                        UUID.fromString(revision).toString() == revision && revision != it.revision
                    })
                    check(path(it).isRegularFile()) { "Файл расписания «${it.name}» отсутствует" }
                }
            }
        }
    }

    fun importDirectories(): List<Path> {
        if (!imports.isDirectory()) return emptyList()
        return Files.list(imports).use { it.filter { path -> path.isDirectory() }.sorted().toList() }
    }

    fun importFile(directory: Path): Path? {
        if (!fileIdPattern.matches(directory.name)) return null
        return Files.list(directory).use { files ->
            files.filter { it.isRegularFile() && it.extension.lowercase() in supportedExtensions }.toList().singleOrNull()
        }
    }

    fun path(entry: StoredSchedule, revision: String = entry.revision): Path =
        slotPath(entry.id).resolve("$revision.${entry.extension}")

    private fun slotPath(id: String): Path {
        require(fileIdPattern.matches(id))
        return slots.resolve(id)
    }

    fun save(entry: StoredSchedule, previous: StoredSchedule?, writeContent: ((Path) -> Unit)? = null) {
        val slot = Files.createDirectories(slotPath(entry.id))
        if (writeContent != null) {
            atomicWrite(path(entry), writeContent)
        }
        try {
            atomicWrite(slot.resolve("schedule.json")) { Files.writeString(it, Json.encodeToString(entry)) }
        } catch (error: Exception) {
            if (writeContent != null) runCatching { Files.deleteIfExists(path(entry)) }
            throw error
        }
        // The manifest is the commit point. Keep the current workbook and its undo history.
        if (previous?.revision != entry.revision) {
            runCatching {
                val retained = entry.undoRevisions.mapTo(mutableSetOf(path(entry))) { path(entry, it) }
                Files.list(slot).use { files ->
                    files.filter { it !in retained && (it.extension in supportedExtensions || it.extension == "tmp") }
                        .forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }

    fun scratch(suffix: String): Path = Files.createTempFile(root, "schedule-", suffix)

    private fun atomicWrite(target: Path, writer: (Path) -> Unit) {
        val tmp = Files.createTempFile(target.parent, "schedule-", ".tmp")
        try {
            writer(tmp)
            FileChannel.open(tmp, StandardOpenOption.WRITE).use { it.force(true) }
            Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            runCatching { FileChannel.open(target.parent, StandardOpenOption.READ).use { it.force(true) } }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}

internal const val MAX_INPUT_BYTES = 50L * 1024 * 1024
internal const val MAX_UNDO_ACTIONS = 75
private const val MAX_EXPANDED_BYTES = 64L * 1024 * 1024
private val supportedExtensions = setOf("xls", "xlsx")
private val fileIdPattern = Regex("[A-Za-z0-9_-]{1,128}")

internal fun inspectUpload(file: Path): String {
    require(Files.size(file) in 1..MAX_INPUT_BYTES) { "Размер файла должен быть не больше 50 МБ" }
    val isZip = Files.newInputStream(file).use { it.read() == 'P'.code && it.read() == 'K'.code }
    if (!isZip) return "xls"
    ZipFile(file.toFile()).use { zip ->
        var size = 0L
        val entries = zip.entries()
        require(zip.size() <= 2_000) { "Слишком много компонентов XLSX" }
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            require(entry.size in 0..MAX_EXPANDED_BYTES)
            size += entry.size
            require(size <= MAX_EXPANDED_BYTES) { "Содержимое XLSX превышает 64 МБ" }
        }
    }
    return "xlsx"
}

internal fun openWorkbook(path: Path, readOnly: Boolean = true): Workbook =
    WorkbookFactory.create(path.toFile(), null, readOnly)

internal fun Workbook.excelExtension(): String = when (this) {
    is HSSFWorkbook -> "xls"
    is XSSFWorkbook -> { require(!isMacroEnabled) { "Книги с макросами XLSM не поддерживаются" }; "xlsx" }
    else -> error("Неизвестный формат Excel")
}
