package ru.injent.service.workbook

import io.ktor.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.poi.ss.usermodel.Workbook
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.util.CellReference
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import ru.injent.domain.FileStatus
import ru.injent.domain.ScheduleFile
import ru.injent.service.ScheduleChangeTracker
import ru.injent.service.ScheduleGroupService
import ru.injent.service.copySheet
import ru.injent.service.mcp.McpCellChange
import ru.injent.service.mcp.McpCellEdit
import ru.injent.service.mcp.McpCellError
import ru.injent.service.mcp.McpFileEdits
import ru.injent.service.mcp.McpDuplicateGroup
import ru.injent.service.mcp.McpGroupCopy
import ru.injent.service.mcp.McpGroupReplacement
import ru.injent.service.mcp.McpScheduleChange
import ru.injent.service.mcp.McpScheduleErrors
import ru.injent.service.mcp.McpScheduleFile
import ru.injent.service.mcp.McpSavedFileEdits
import ru.injent.service.validator.GroupHeaderCell
import ru.injent.service.writeSheetDiff
import ru.injent.service.validator.CellError
import ru.injent.service.validator.LegendValidator
import ru.injent.service.validator.LessonValidator
import ru.injent.service.validator.SheetValidatorScope
import ru.injent.service.validator.TeacherValidator
import ru.injent.service.validator.UNKNOWN_TEACHER_MESSAGE
import ru.injent.service.validator.groupHeaderCells
import ru.injent.util.scheduleGroupIdentity
import ru.injent.util.removeSpreadsheetExtension
import ru.injent.util.scheduleFileNameKey
import ru.injent.web.dto.EditorCellChange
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

internal data class EditorFileState(
    val file: ScheduleFile,
    val revision: String?,
    val errors: Map<Pair<Int, Int>, String>,
)

class LocalScheduleService(
    directory: Path,
    private val logger: Logger,
    private val ioDispatcher: CoroutineDispatcher,
    legendValidator: LegendValidator,
    lessonValidator: LessonValidator,
    private val teacherValidator: TeacherValidator,
    private val scheduleGroupService: ScheduleGroupService,
    private val changeTracker: ScheduleChangeTracker,
) {
    private val validators = listOf(legendValidator, lessonValidator, teacherValidator)
    private val store = ScheduleWorkbookStore(directory)
    private val scheduleOperation = Mutex()
    private val workbookAccess = Mutex()
    private val entries = linkedMapOf<String, StoredSchedule>()
    private val currentFiles = MutableStateFlow<List<ScheduleFile>>(emptyList())
    private val editorStates = MutableStateFlow<Map<String, EditorFileState>>(emptyMap())
    private val loaded = MutableStateFlow(false)
    private val progress = MutableStateFlow(FileValidationProgress())
    private val groupsVersion = MutableStateFlow(0)

    val files: StateFlow<List<ScheduleFile>> = currentFiles.asStateFlow()
    val filesLoaded: StateFlow<Boolean> = loaded.asStateFlow()
    val processingProgress: FileValidationProgress get() = progress.value
    val scheduleUpdates: Flow<List<ScheduleFile>>
        get() = merge(files, loaded.map { files.value }, progress.map { files.value }, groupsVersion.map { files.value })

    internal fun editorFileUpdates(fileId: String): Flow<ScheduleFile> =
        editorUpdates(fileId).map { it.file }

    internal fun editorUpdates(fileId: String): Flow<EditorFileState> =
        editorStates.mapNotNull { it[fileId] }.distinctUntilChanged()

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

    suspend fun revalidateTeacherErrors() {
        filesLoaded.first { it }
        withScheduleOperation {
            val candidates = access {
                entries.values.filter { entry ->
                    entry.status == FileStatus.INVALID && entry.errors.any { it.comment == UNKNOWN_TEACHER_MESSAGE }
                }
            }
            if (candidates.isEmpty()) return@withScheduleOperation

            var changed = false
            progress.value = FileValidationProgress(total = candidates.size)
            try {
                candidates.forEachIndexed { index, entry ->
                    resulting("revalidate teachers in schedule '${entry.id}'") {
                        access {
                            val teacherErrors = openWorkbook(store.path(entry)).use { workbook ->
                                val scope = SheetValidatorScope(workbook.editorSheets().first().validationRows())
                                with(teacherValidator) { scope.validate() }
                                scope.getAccumulatedErrors()
                            }
                            val errors = entry.errors.filterNot { it.comment == UNKNOWN_TEACHER_MESSAGE } + teacherErrors
                            if (errors != entry.errors) {
                                persist(entry.withValidationErrors(errors), entry)
                                changed = true
                            }
                        }
                    }
                    progress.value = FileValidationProgress(total = candidates.size, completed = index + 1)
                }
            } finally {
                try {
                    if (changed) withContext(NonCancellable) { access { publishState() } }
                } finally {
                    progress.value = FileValidationProgress()
                }
            }
        }
    }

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
                        syncEntry(trashEntry(existing))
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
        editorSnapshot(activeEntry(fileId))
    }

    suspend fun updateEditorWorkbook(fileId: String, request: EditorUpdateRequest): EditorWorkbook = withScheduleOperation {
        access { editWorkbook(activeEntry(fileId), request) }
    }

    private fun editWorkbook(
        current: StoredSchedule,
        request: EditorUpdateRequest,
        columns: List<Int> = emptyList(),
        preserveMergedValues: Boolean = false,
        onCellChange: ((McpCellChange) -> Unit)? = null,
        verify: (StoredSchedule) -> Unit = {},
    ): EditorWorkbook {
        if (request.revision != current.revision) throw WorkbookRevisionConflictException()
        val hasChanges = columns.isNotEmpty() || request.changes.isNotEmpty() || request.layoutChanges.isNotEmpty() ||
            request.formatChanges.isNotEmpty() || request.mergeChange != null
        if (request.undo) {
            if (hasChanges) throw InvalidWorkbookChangesException("Отмена должна выполняться отдельно от изменений")
            return undoEditorChange(current)
        }
        if (!hasChanges) return editorSnapshot(current)
        if (request.mergeChange != null && (columns.isNotEmpty() || request.layoutChanges.isNotEmpty())) {
            throw InvalidWorkbookChangesException("Объединяйте и разъединяйте ячейки отдельно от изменений размеров листа")
        }
        if (request.changes.size > 200_000 || request.layoutChanges.size > 2_000 || request.formatChanges.size > 2_000) {
            throw InvalidWorkbookChangesException("Слишком много изменений")
        }
        val working = store.scratch(".${current.extension}")
        try {
            Files.copy(store.path(current), working, REPLACE_EXISTING)
            return openWorkbook(working, readOnly = false).use { workbook ->
                val sheets = workbook.editorSheets()
                val coordinateSet = mutableSetOf<Triple<Int, Int, Int>>()
                for (change in request.changes) {
                    if (change.sheet != 0 || !sheets.first().canEdit(change.row, change.col)) {
                        throw InvalidWorkbookChangesException("Эту ячейку нельзя изменить")
                    }
                    if (!coordinateSet.add(Triple(change.sheet, change.row, change.col))) {
                        throw InvalidWorkbookChangesException("Ячейка указана несколько раз")
                    }
                    if (change.text.length > 32_767 || change.text.hasInvalidExcelCharacters()) {
                        throw InvalidWorkbookChangesException("Текст ячейки слишком длинный или содержит недопустимые символы")
                    }
                }
                var edited = false
                request.changes.forEach { change ->
                    val sheet = sheets[change.sheet]
                    val before = onCellChange?.let { sheet.cellText(change.row, change.col) }
                    if (sheet.write(change)) {
                        edited = true
                        if (before != null) {
                            onCellChange(McpCellChange(change.row, change.col, cellAddress(change.row, change.col), before, change.text))
                        }
                    }
                }
                if (sheets.first().applyFormatChanges(request.formatChanges)) edited = true
                val layoutEdited = when {
                    columns.isNotEmpty() -> {
                        sheets.first().deleteColumns(columns, preserveMergedValues)
                        true
                    }
                    request.mergeChange != null -> sheets.first().applyMergeChange(request.mergeChange)
                    else -> sheets.first().applyLayoutChanges(request.layoutChanges)
                }
                if (!edited && !layoutEdited) return sheets.snapshot(current, editorErrors(current.id))
                if (workbook.any { sheet -> sheet.any { row -> row.any { it.cellType == CellType.FORMULA } } }) {
                    workbook.forceFormulaRecalculation = true
                }
                val updatedSheets = if (layoutEdited) workbook.editorSheets() else sheets
                val updated = validate(
                    workbook, updatedSheets,
                    current.copy(
                        revision = UUID.randomUUID().toString(),
                        modifiedAt = Clock.System.now(),
                        undoRevisions = (current.undoRevisions + current.revision).takeLast(MAX_UNDO_ACTIONS),
                    ),
                )
                verify(updated)
                persist(updated, current) { path ->
                    Files.newOutputStream(path).buffered().use(workbook::write)
                }
                syncAndPublish(updated)
                updatedSheets.snapshot(updated, editorErrors(updated.id))
            }
        } finally {
            Files.deleteIfExists(working)
        }
    }

    internal suspend fun mcpFiles(): List<McpScheduleFile> = access {
        requireScheduleLoaded()
        entries.values.filter { it.status != FileStatus.EMPTY }
            .sortedByDescending { it.uploadedAt }.map { it.mcpFile() }
    }

    internal suspend fun mcpErrors(fileId: String, offset: Int, limit: Int): McpScheduleErrors = access {
        requireScheduleLoaded()
        val entry = activeEntry(fileId)
        val errors = editorErrors(entry.id).entries
            .sortedWith(compareBy({ it.key.first }, { it.key.second }))
        openWorkbook(store.path(entry)).use { workbook ->
            val sheet = PoiSheet(workbook.getSheetAt(0))
            val page = errors.drop(offset).take(limit).map { (position, message) ->
                val (row, column) = position
                McpCellError(row, column, cellAddress(row, column), sheet.cellText(row, column), message.lines())
            }
            McpScheduleErrors(entry.mcpFile(), sheet.sheet.sheetName, page, errors.size,
                (offset + page.size).takeIf { it < errors.size })
        }
    }

    internal suspend fun mcpEditCells(fileId: String, revision: String, edits: List<McpCellEdit>): McpScheduleChange =
        withScheduleOperation { applyMcpCellEdits(McpFileEdits(fileId, revision, edits)) }

    internal suspend fun mcpEditCellsBatch(files: List<McpFileEdits>): List<Result<McpSavedFileEdits>> =
        withScheduleOperation {
            val results = files.map { file ->
                try {
                    Result.success(applyMcpCellEdits(file))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Result.failure(error)
                }
            }
            results.map { result ->
                result.map { change -> McpSavedFileEdits(change, editorErrors(change.file.fileId).size) }
            }
        }

    private suspend fun applyMcpCellEdits(edits: McpFileEdits): McpScheduleChange = access {
        requireScheduleLoaded()
        val current = activeEntry(edits.fileId)
        val changes = mutableListOf<McpCellChange>()
        val request = EditorUpdateRequest(edits.revision, edits.changes.map { EditorCellChange(0, it.row, it.column, it.value) })
        val workbook = editWorkbook(current, request, onCellChange = changes::add)
        val updated = activeEntry(edits.fileId)
        McpScheduleChange(updated.mcpFile(), edits.revision, cellChanges = changes, removedGroups = removedGroups(current, updated),
            sheetName = workbook.sheets.first().name)
    }

    internal suspend fun mcpDeleteColumns(fileId: String, revision: String, columns: List<Int>): McpScheduleChange =
        withScheduleOperation {
            access {
                requireScheduleLoaded()
                val current = activeEntryAtRevision(fileId, revision)
                val affectedGroups = readGroupHeaders(current).filter { header ->
                    columns.any { it in header.column..header.lastColumn }
                }
                val workbook = editWorkbook(current, EditorUpdateRequest(revision), columns)
                val updated = activeEntry(fileId)
                McpScheduleChange(updated.mcpFile(), revision, deletedColumns = columns.sorted(),
                    removedGroups = removedGroups(current, updated), sheetName = workbook.sheets.first().name,
                    affectedGroupHeaders = affectedGroups)
            }
        }

    internal suspend fun mcpDuplicateGroups(groupName: String? = null): List<McpDuplicateGroup> = access {
        requireScheduleLoaded()
        val freshHeaders = mutableMapOf<String, List<GroupHeaderCell>>()
        val requestedIdentity = groupName?.scheduleGroupIdentity()
        activeFilesByGroup().filter { (identity, files) ->
            files.size > 1 && (requestedIdentity == null || requestedIdentity == identity)
        }.toSortedMap().map { (identity, files) ->
            val newest = files.maxOf { it.uploadedAt }
            McpDuplicateGroup(
                identity,
                files.singleOrNull { it.uploadedAt == newest }?.id,
                files.sortedByDescending { it.uploadedAt }.flatMap { entry ->
                    freshHeaders.getOrPut(entry.id) { readGroupHeaders(entry) }
                        .filter { it.name.scheduleGroupIdentity() == identity }
                        .map { McpGroupCopy(entry.mcpFile(), it) }
                },
            )
        }
    }

    internal suspend fun mcpResolveDuplicates(fileId: String, revision: String): McpScheduleChange =
        withScheduleOperation {
            access {
                requireScheduleLoaded()
                val current = activeEntryAtRevision(fileId, revision)
                val headers = readGroupHeaders(current)
                val replacements = newerGroupReplacements(current, headers)
                require(replacements.isNotEmpty()) { "No group in this file has a replacement in a newer file." }
                val columns = replacements.flatMap { it.removed.column..it.removed.lastColumn }.distinct().sorted()
                val retained = headers - replacements.map { it.removed }.toSet()
                require(retained.none { group -> columns.any { it in group.column..group.lastColumn } }) {
                    "Duplicate columns overlap a retained group."
                }
                val workbook = editWorkbook(current, EditorUpdateRequest(revision), columns, preserveMergedValues = true) { updated ->
                    require(updated.headers.map { it.name } == retained.map { it.name }) {
                        "Deleting these columns would alter the retained group headers."
                    }
                }
                McpScheduleChange(activeEntry(fileId).mcpFile(), revision, deletedColumns = columns,
                    removedGroups = replacements.map { it.removed.name }.distinct(), replacements = replacements,
                    sheetName = workbook.sheets.first().name, affectedGroupHeaders = replacements.map { it.removed })
            }
        }

    internal suspend fun mcpDeleteFile(fileId: String, revision: String): McpScheduleChange = withScheduleOperation {
        access {
            requireScheduleLoaded()
            val current = activeEntryAtRevision(fileId, revision)
            val headers = readGroupHeaders(current)
            val replacements = newerGroupReplacements(current, headers)
            require(replacements.size == headers.size) { "This file still contains groups without a newer replacement." }
            val deleted = trashEntry(current)
            syncAndPublish(deleted)
            McpScheduleChange(deleted.mcpFile(), revision, removedGroups = headers.map { it.name }.distinct(),
                replacements = replacements, deletedFile = true)
        }
    }

    private fun activeEntryAtRevision(fileId: String, revision: String): StoredSchedule =
        activeEntry(fileId).also { if (it.revision != revision) throw WorkbookRevisionConflictException() }

    private fun trashEntry(entry: StoredSchedule): StoredSchedule =
        entry.copy(status = FileStatus.EMPTY, modifiedAt = Clock.System.now()).also { persist(it, entry) }

    private fun requireScheduleLoaded() = check(loaded.value) { "Schedule files are still loading." }

    private fun readGroupHeaders(entry: StoredSchedule): List<GroupHeaderCell> = openWorkbook(store.path(entry)).use {
        SheetValidatorScope(PoiSheet(it.getSheetAt(0)).validationRows()).groupHeaderCells()
    }

    private fun newerGroupReplacements(current: StoredSchedule, headers: List<GroupHeaderCell>): List<McpGroupReplacement> {
        val filesByGroup = activeFilesByGroup()
        return headers.mapNotNull { header ->
            val identity = header.name.scheduleGroupIdentity()
            val candidates = filesByGroup[identity].orEmpty().filter { it.uploadedAt > current.uploadedAt }
            val newest = candidates.maxOfOrNull { it.uploadedAt } ?: return@mapNotNull null
            val keep = candidates.singleOrNull { it.uploadedAt == newest } ?: return@mapNotNull null
            val keepName = keep.headers.first { it.name.scheduleGroupIdentity() == identity }.name
            McpGroupReplacement(header, keep.mcpFile(), keepName)
        }
    }

    private fun removedGroups(before: StoredSchedule, after: StoredSchedule): List<String> =
        (before.headers.map { it.name }.toSet() - after.headers.map { it.name }.toSet()).toList()

    private fun StoredSchedule.mcpFile() = McpScheduleFile(id, name, revision, uploadedAt, status,
        if (status == FileStatus.EMPTY) emptyList() else headers.map { it.name }.distinct())

    private fun cellAddress(row: Int, column: Int): String = CellReference(row, column).formatAsString()

    private fun editorSnapshot(entry: StoredSchedule): EditorWorkbook = openWorkbook(store.path(entry)).use {
        it.editorSheets().snapshot(entry, editorErrors(entry.id))
    }

    private fun undoEditorChange(current: StoredSchedule): EditorWorkbook {
        val revision = current.undoRevisions.lastOrNull() ?: return editorSnapshot(current)
        val source = store.path(current, revision)
        val (restored, snapshot) = openWorkbook(source).use { workbook ->
            val sheets = workbook.editorSheets()
            val restored = validate(workbook, sheets, current.copy(
                revision = UUID.randomUUID().toString(),
                modifiedAt = Clock.System.now(),
                undoRevisions = current.undoRevisions.dropLast(1),
            ))
            restored to sheets.snapshot(restored, editorErrors(restored, activeFilesByGroup()))
        }
        persist(restored, current) { target -> Files.copy(source, target, REPLACE_EXISTING) }
        syncAndPublish(restored)
        return snapshot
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

    suspend fun markScheduleApproved(sentFiles: List<ScheduleFile>, activeFileIds: Set<String>) = access {
        val fingerprints = sentFiles.associate { it.fileId to requireNotNull(it.contentFingerprint) }
        scheduleGroupService.deleteSupersededFileGroups(entries.keys)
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
                        copyWithNormalizedXlsxColors(source, export)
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
        var normalized: Path? = null
        try {
            val entry = try {
                val expected = inspectUpload(file)
                if (expected == "xlsx") {
                    val prepared = store.scratch(".xlsx")
                    normalized = prepared
                    copyWithNormalizedXlsxColors(file, prepared)
                }
                openWorkbook(normalized ?: file).use { workbook ->
                    val extension = workbook.excelExtension()
                    require(extension == expected) { "Содержимое файла не соответствует формату Excel" }
                    val now = Clock.System.now()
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
            persist(entry, entries[id]) { target ->
                val prepared = normalized
                if (prepared != null) Files.move(prepared, target, REPLACE_EXISTING)
                else Files.copy(file, target, REPLACE_EXISTING)
            }
            return entry
        } finally {
            normalized?.let { Files.deleteIfExists(it) }
        }
    }

    private fun validate(workbook: Workbook, sheets: List<PoiSheet>, entry: StoredSchedule): StoredSchedule {
        val scope = SheetValidatorScope(sheets.first().validationRows())
        validators.forEach { validator -> with(validator) { scope.validate() } }
        return entry.withValidationErrors(scope.getAccumulatedErrors()).copy(
            fingerprint = workbook.scheduleFingerprint(entry.name),
            headers = scope.groupHeaderCells(),
        )
    }

    private fun StoredSchedule.withValidationErrors(errors: List<CellError>): StoredSchedule =
        copy(status = if (errors.isEmpty()) FileStatus.VALID else FileStatus.INVALID, errors = errors)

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
        val filesByGroup = activeFilesByGroup()
        val files = entries.values.map { entry ->
            val groups = if (entry.status == FileStatus.EMPTY) emptyList() else entry.headers
                .map { it.name }.distinct().filter { group ->
                    filesByGroup[group.scheduleGroupIdentity()].orEmpty().size > 1
                }.sorted()
            ScheduleFile(
                entry.id, entry.name, entry.modifiedAt, entry.uploadedAt, entry.status, false,
                contentFingerprint = entry.fingerprint,
                hasChanges = changeTracker.isChanged(entry.id, entry.fingerprint),
                conflictGroups = groups,
            )
        }
        editorStates.value = files.associate { file ->
            val entry = entries.getValue(file.fileId)
            file.fileId to EditorFileState(
                file,
                entry.revision.takeIf { entry.status != FileStatus.EMPTY },
                if (entry.status == FileStatus.EMPTY) emptyMap() else editorErrors(entry, filesByGroup),
            )
        }
        currentFiles.value = files
    }

    private fun editorErrors(fileId: String): Map<Pair<Int, Int>, String> =
        editorStates.value[fileId]?.errors.orEmpty()

    private fun activeFilesByGroup(): Map<String, List<StoredSchedule>> = entries.values.asSequence()
        .filter { it.status != FileStatus.EMPTY }
        .flatMap { entry -> entry.headers.map { it.name.scheduleGroupIdentity() }.distinct().map { it to entry } }
        .groupBy({ it.first }, { it.second })

    private fun editorErrors(entry: StoredSchedule, filesByGroup: Map<String, List<StoredSchedule>>): Map<Pair<Int, Int>, String> {
        val errors = entry.errors.groupBy { it.rowIdx to it.colIdx }
            .mapValues { (_, errors) -> errors.map { it.comment }.distinct().joinToString("\n") }
            .toMutableMap()
        for (header in entry.headers) {
            val duplicates = filesByGroup[header.name.scheduleGroupIdentity()].orEmpty().filter { it.id != entry.id }
                .map { it.name }.distinct().sorted()
            if (duplicates.isNotEmpty()) {
                val message = GROUP_CONFLICT_NOTE_PREFIX + duplicates.joinToString(", ")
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
