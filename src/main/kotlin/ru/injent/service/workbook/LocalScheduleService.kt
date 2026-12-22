package ru.injent.service.workbook

import io.ktor.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.poi.ss.usermodel.Workbook
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import ru.injent.domain.FileStatus
import ru.injent.domain.SheetsFile
import ru.injent.service.ScheduleChangeTracker
import ru.injent.service.ScheduleGroupService
import ru.injent.service.copySheet
import ru.injent.service.writeSheetDiff
import ru.injent.service.validator.LegendValidator
import ru.injent.service.validator.LessonValidator
import ru.injent.service.validator.SheetValidatorScope
import ru.injent.service.validator.TeacherValidator
import ru.injent.service.validator.groupHeaderCells
import ru.injent.util.normalizedGroupName
import ru.injent.util.removeSpreadsheetExtension
import ru.injent.util.scheduleFileNameKey
import ru.injent.web.dto.EditorUpdateRequest
import ru.injent.web.dto.EditorWorkbook
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.name
import kotlin.time.Clock

class WorkbookNotFoundException : NoSuchElementException("Файл расписания не найден")
class WorkbookRevisionConflictException : IllegalStateException("Файл расписания изменился")
class InvalidWorkbookChangesException(message: String) : IllegalArgumentException(message)
class InvalidScheduleWorkbookException(message: String, cause: Exception) : IllegalArgumentException(message, cause)

class LocalScheduleService(
    directory: Path,
    private val logger: Logger,
    private val ioDispatcher: CoroutineDispatcher,
    legendValidator: LegendValidator,
    lessonValidator: LessonValidator,
    teacherValidator: TeacherValidator,
    private val scheduleGroupService: ScheduleGroupService,
    private val changeTracker: ScheduleChangeTracker,
) {
    private val validators = listOf(legendValidator, lessonValidator, teacherValidator)
    private val store = ScheduleWorkbookStore(directory)
    private val scheduleOperation = Mutex()
    private val workbookAccess = Mutex()
    private val entries = linkedMapOf<String, StoredSchedule>()
    private val currentFiles = MutableStateFlow<List<SheetsFile>>(emptyList())
    private val loaded = MutableStateFlow(false)
    private val progress = MutableStateFlow(FileValidationProgress())
    private val groupsVersion = MutableStateFlow(0)

    val files: StateFlow<List<SheetsFile>> = currentFiles.asStateFlow()
    val filesLoaded: StateFlow<Boolean> = loaded.asStateFlow()
    val processingProgress: FileValidationProgress get() = progress.value
    val scheduleUpdates: Flow<List<SheetsFile>>
        get() = merge(files, loaded.map { files.value }, progress.map { files.value }, groupsVersion.map { files.value })

    suspend fun loadFiles(): Result<Unit> = withScheduleOperation {
        resulting("load local schedules") {
            access {
                entries.clear()
                store.readEntries().forEach { entries[it.id] = it }
                for (directory in store.importDirectories()) {
                    if (directory.name in entries) continue
                    val path = store.importFile(directory)
                    if (path == null) {
                        logger.warn("Import folder '${directory.name}' must contain one Excel workbook and be named for its file ID")
                        continue
                    }
                    try {
                        saveIncoming(directory.name, path.name.removeSpreadsheetExtension(), path)
                    } catch (error: InvalidScheduleWorkbookException) {
                        logger.error("Unable to import schedule '${path.name}' with ID '${directory.name}'", error)
                    }
                }
                // Legacy file IDs remain in SQLite so they can be reconciled when imported.
                syncGroups()
                publishState()
                loaded.value = true
            }
        }
    }

    suspend fun <T> withScheduleOperation(block: suspend () -> T): T = scheduleOperation.withLock { block() }

    suspend fun upload(name: String, file: Path) = withScheduleOperation {
        access {
            check(filesLoaded.value) { "Расписание ещё загружается" }
            val key = name.scheduleFileNameKey()
            val active = entries.values.firstOrNull { it.status != FileStatus.EMPTY && it.name.scheduleFileNameKey() == key }
            val reusable = entries.values.firstOrNull { it.status == FileStatus.EMPTY && it.name.scheduleFileNameKey() == key }
            val id = active?.id ?: reusable?.id ?: UUID.randomUUID().toString()
            progress.value = FileValidationProgress(total = 1)
            try {
                syncAndPublish(saveIncoming(id, name, file))
            } finally {
                progress.value = FileValidationProgress()
            }
        }
    }

    suspend fun freeFiles(fileIds: Collection<String>): Result<Unit> = withScheduleOperation {
        resulting("remove local schedules") {
            access {
                try {
                    fileIds.distinct().forEach { id ->
                        val existing = entries[id] ?: throw WorkbookNotFoundException()
                        if (existing.status == FileStatus.EMPTY) return@forEach
                        val deleted = existing.copy(status = FileStatus.EMPTY, modifiedAt = Clock.System.now())
                        persist(deleted, existing)
                        syncEntry(deleted)
                    }
                } finally {
                    publishState()
                }
            }
        }
    }

    suspend fun restore(fileId: String): Result<Unit> = withScheduleOperation {
        resulting("restore local schedule '$fileId'") {
            access {
                val deleted = entries[fileId]?.takeIf { it.status == FileStatus.EMPTY } ?: throw WorkbookNotFoundException()
                check(entries.values.none {
                    it.status != FileStatus.EMPTY && it.name.scheduleFileNameKey() == deleted.name.scheduleFileNameKey()
                }) { "Файл с таким именем уже загружен" }
                val restored = openWorkbook(store.path(deleted)).use { workbook ->
                    validate(workbook, workbook.editorSheets(), deleted.copy(modifiedAt = Clock.System.now()))
                }
                persist(restored, deleted)
                syncAndPublish(restored)
            }
        }
    }

    suspend fun getEditorWorkbook(fileId: String): EditorWorkbook = access {
        val entry = activeEntry(fileId)
        openWorkbook(store.path(entry)).use {
            it.editorSheets().snapshot(entry.revision, editorErrors(entry))
        }
    }

    suspend fun updateEditorWorkbook(fileId: String, request: EditorUpdateRequest): EditorWorkbook = withScheduleOperation {
        access {
            val current = activeEntry(fileId)
            if (request.revision != current.revision) throw WorkbookRevisionConflictException()
            if (request.changes.isEmpty()) {
                return@access openWorkbook(store.path(current)).use {
                    it.editorSheets().snapshot(current.revision, editorErrors(current))
                }
            }
            if (request.changes.size > 200_000) throw InvalidWorkbookChangesException("Слишком много изменений")
            val working = store.scratch(".${current.extension}")
            try {
                Files.copy(store.path(current), working, REPLACE_EXISTING)
                openWorkbook(working, readOnly = false).use { workbook ->
                    val sheets = workbook.editorSheets()
                    val coordinateSet = mutableSetOf<Triple<Int, Int, Int>>()
                    for (change in request.changes) {
                        val sheet = sheets.getOrNull(change.sheet)
                        if (sheet?.canEdit(change) != true) throw InvalidWorkbookChangesException("Эту ячейку нельзя изменить")
                        if (!coordinateSet.add(Triple(change.sheet, change.row, change.col))) {
                            throw InvalidWorkbookChangesException("Ячейка указана несколько раз")
                        }
                        if (change.text.length > 32_767 || change.text.hasInvalidExcelCharacters()) {
                            throw InvalidWorkbookChangesException("Текст ячейки слишком длинный или содержит недопустимые символы")
                        }
                    }
                    var edited = false
                    request.changes.forEach { change -> if (sheets[change.sheet].write(change)) edited = true }
                    if (!edited) return@access sheets.snapshot(current.revision, editorErrors(current))
                    if (workbook.any { sheet -> sheet.any { row -> row.any { it.cellType == CellType.FORMULA } } }) {
                        workbook.forceFormulaRecalculation = true
                    }
                    val updated = validate(
                        workbook, sheets,
                        current.copy(revision = UUID.randomUUID().toString(), modifiedAt = Clock.System.now()),
                    )
                    persist(updated, current) { path ->
                        Files.newOutputStream(path).buffered().use(workbook::write)
                    }
                    syncAndPublish(updated)
                    sheets.snapshot(updated.revision, editorErrors(updated))
                }
            } finally {
                Files.deleteIfExists(working)
            }
        }
    }

    suspend fun refreshScheduleGroups(): Result<Unit> = resulting("sync schedule groups") {
        access {
            syncGroups()
            publishState()
        }
    }

    suspend fun groupsToRemove(): List<String> = access { scheduleGroupService.groupsToRemove(entries.keys) }

    suspend fun deleteSyncedGroups(normalizedGroupNames: Collection<String>) = access {
        scheduleGroupService.deleteSyncedGroups(normalizedGroupNames)
        groupsVersion.value++
    }

    suspend fun markScheduleApproved(sentFiles: List<SheetsFile>, activeFileIds: Set<String>) = access {
        val fingerprints = sentFiles.associate { it.fileId to requireNotNull(it.contentFingerprint) }
        changeTracker.approve(fingerprints, activeFileIds)
        publishState()
    }

    suspend fun exportAsXlsxTo(fileId: String, output: OutputStream): Result<Unit> = resulting("download '$fileId'") {
        withXlsxExports(listOf(fileId)) { exports ->
            Files.copy(exports.getValue(fileId), output)
        }
    }

    suspend fun exportAsZipTo(fileNamesById: Map<String, String>, output: OutputStream): Result<Unit> = resulting("export schedule archive") {
        withXlsxExports(fileNamesById.keys) { exports ->
            ZipOutputStream(output).use { zip ->
                fileNamesById.forEach { (id, name) ->
                    zip.putNextEntry(ZipEntry(name))
                    Files.copy(exports.getValue(id), zip)
                    zip.closeEntry()
                }
            }
        }
    }

    internal suspend fun compare(fileId: String, incoming: Path, destination: Path) {
        withXlsxExports(listOf(fileId)) { exports ->
            access {
                val fresh = try {
                    inspectUpload(incoming)
                    openWorkbook(incoming).also { book ->
                        try {
                            book.editorSheets()
                        } catch (error: Exception) {
                            book.close()
                            throw error
                        }
                    }
                } catch (error: Exception) {
                    throw InvalidScheduleWorkbookException("Не удалось прочитать Excel", error)
                }
                fresh.use {
                    XSSFWorkbook(exports.getValue(fileId).toFile()).use { original ->
                        Files.newOutputStream(destination).buffered().use { output ->
                            writeSheetDiff(original, fresh, output)
                        }
                    }
                }
            }
        }
    }

    internal suspend fun <T> withXlsxExports(fileIds: Collection<String>, block: suspend (Map<String, Path>) -> T): T {
        val exports = linkedMapOf<String, Path>()
        try {
            access {
                for (id in fileIds.distinct()) {
                    val entry = activeEntry(id)
                    val export = store.scratch(".xlsx")
                    exports[id] = export
                    val source = store.path(entry)
                    if (entry.extension == "xlsx") {
                        Files.copy(source, export, REPLACE_EXISTING)
                    } else {
                        openWorkbook(source).use { legacy ->
                            XSSFWorkbook().use { converted ->
                                val targets = legacy.map { converted.createSheet(it.sheetName) }
                                legacy.forEachIndexed { index, sheet ->
                                    copySheet(sheet, targets[index], preserveFormulas = true, preserveComments = true)
                                    converted.setSheetVisibility(index, legacy.getSheetVisibility(index))
                                }
                                converted.setActiveSheet(legacy.activeSheetIndex)
                                if (legacy.forceFormulaRecalculation) converted.forceFormulaRecalculation = true
                                Files.newOutputStream(export).buffered().use(converted::write)
                            }
                        }
                    }
                }
            }
            return withContext(ioDispatcher) { block(exports) }
        } finally {
            withContext(NonCancellable + ioDispatcher) {
                exports.values.forEach { export -> runCatching { Files.deleteIfExists(export) } }
            }
        }
    }

    private fun saveIncoming(id: String, name: String, file: Path): StoredSchedule {
        require(name.isNotBlank()) { "Имя файла расписания пустое" }
        val now = Clock.System.now()
        val entry = try {
            val expected = inspectUpload(file)
            openWorkbook(file).use { workbook ->
                val extension = workbook.excelExtension()
                require(extension == expected) { "Содержимое файла не соответствует формату Excel" }
                val candidate = StoredSchedule(
                    id, name, now, now, FileStatus.PROCESSING, UUID.randomUUID().toString(), extension,
                    fingerprint = "", headers = emptyList(), errors = emptyList(),
                )
                validate(workbook, workbook.editorSheets(), candidate)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw InvalidScheduleWorkbookException("Не удалось прочитать Excel «$name»: ${error.message.orEmpty()}", error)
        }
        persist(entry, entries[id]) { target -> Files.copy(file, target, REPLACE_EXISTING) }
        return entry
    }

    private fun validate(workbook: Workbook, sheets: List<PoiSheet>, entry: StoredSchedule): StoredSchedule {
        val scope = SheetValidatorScope(sheets.first().validationRows())
        validators.forEach { validator -> with(validator) { scope.validate() } }
        val errors = scope.getAccumulatedErrors()
        return entry.copy(
            status = if (errors.isEmpty()) FileStatus.VALID else FileStatus.INVALID,
            fingerprint = workbook.scheduleFingerprint(entry.name),
            headers = scope.groupHeaderCells(),
            errors = errors,
        )
    }

    private fun syncAndPublish(entry: StoredSchedule) {
        try {
            syncEntry(entry)
        } finally {
            publishState()
        }
    }

    private fun persist(entry: StoredSchedule, previous: StoredSchedule?, writeContent: ((Path) -> Unit)? = null) {
        store.save(entry, previous, writeContent)
        entries[entry.id] = entry
    }

    private fun activeEntry(id: String): StoredSchedule =
        entries[id]?.takeIf { it.status != FileStatus.EMPTY } ?: throw WorkbookNotFoundException()

    private fun syncEntry(entry: StoredSchedule) {
        if (entry.status == FileStatus.EMPTY) scheduleGroupService.markFilesDeleted(listOf(entry.id))
        else scheduleGroupService.syncGroups(entry.id, entry.headers.map { it.name })
        groupsVersion.value++
    }

    private fun syncGroups() {
        progress.value = FileValidationProgress(total = entries.size)
        try {
            entries.values.forEachIndexed { index, entry ->
                syncEntry(entry)
                progress.value = FileValidationProgress(total = entries.size, completed = index + 1)
            }
        } finally {
            progress.value = FileValidationProgress()
        }
    }

    private fun publishState() {
        val active = entries.values.filter { it.status != FileStatus.EMPTY }
        val filesByGroup = active.flatMap { entry ->
            entry.headers.map { it.name.normalizedGroupName() to entry.id }
        }.groupBy({ it.first }, { it.second })
        currentFiles.value = entries.values.map { entry ->
            val groups = if (entry.status == FileStatus.EMPTY) emptyList() else entry.headers
                .map { it.name }.distinct().filter { group ->
                    filesByGroup[group.normalizedGroupName()].orEmpty().distinct().size > 1
                }.sorted()
            SheetsFile(
                entry.id, entry.name, entry.modifiedAt, entry.uploadedAt, entry.status, false,
                contentFingerprint = entry.fingerprint,
                hasChanges = changeTracker.isChanged(entry.id, entry.fingerprint),
                conflictGroups = groups,
            )
        }
    }

    private fun editorErrors(entry: StoredSchedule): Map<Pair<Int, Int>, String> {
        val errors = entry.errors.groupBy { it.rowIdx to it.colIdx }
            .mapValues { (_, errors) -> errors.map { it.comment }.distinct().joinToString("\n") }
            .toMutableMap()
        val otherFiles = entries.values.filter { it.id != entry.id && it.status != FileStatus.EMPTY }
        for (header in entry.headers) {
            val name = header.name.normalizedGroupName()
            val duplicates = otherFiles.filter { file -> file.headers.any { it.name.normalizedGroupName() == name } }
                .map { it.name }.distinct().sorted()
            if (duplicates.isNotEmpty()) {
                val message = "Такая группа уже есть в файле ${duplicates.joinToString(", ")}"
                errors.merge(header.row to header.column, message) { existing, duplicate -> "$existing\n$duplicate" }
            }
        }
        return errors
    }

    private suspend fun <T> access(block: () -> T): T =
        workbookAccess.withLock { withContext(ioDispatcher) { block() } }

    private suspend fun <T> resulting(operation: String, block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        logger.error("Schedule operation failed: $operation", error)
        Result.failure(error)
    }
}

private fun String.hasInvalidExcelCharacters(): Boolean = codePoints().anyMatch {
    (it < 0x20 && it != 0x09 && it != 0x0A && it != 0x0D) || it in 0xD800..0xDFFF || it == 0xFFFE || it == 0xFFFF
}
