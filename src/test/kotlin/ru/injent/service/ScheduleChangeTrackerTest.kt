package ru.injent.service

import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import ru.injent.database.ScheduleFileApprovalsTable
import ru.injent.service.workbook.scheduleFingerprint
import java.nio.file.Files
import kotlin.test.*

class ScheduleChangeTrackerTest {
    @Test
    fun `approval survives restart and tracks edits and restored files`() {
        val path = Files.createTempFile("schedule-approvals-", ".db")
        try {
            val database = Database.connect("jdbc:sqlite:$path", driver = "org.sqlite.JDBC")
            transaction(database) { SchemaUtils.create(ScheduleFileApprovalsTable) }
            val tracker = ScheduleChangeTracker(database)
            assertTrue(tracker.isChanged("a", "v1"))
            tracker.approve(mapOf("a" to "v1", "b" to "v1"), setOf("a", "b"))
            val restarted = ScheduleChangeTracker(database)
            assertFalse(restarted.isChanged("a", "v1"))
            assertTrue(restarted.isChanged("a", "v2"))
            assertFalse(restarted.isChanged("b", "v1"))
            // Only acknowledge the version actually sent: a later edit stays dirty.
            restarted.approve(mapOf("a" to "v2"), setOf("a", "b"))
            assertTrue(restarted.isChanged("a", "v3"))
            assertFalse(restarted.isChanged("b", "v1"))
            restarted.approve(emptyMap(), setOf("b"))
            assertTrue(restarted.isChanged("a", "v2"))
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun `fingerprint ignores validation decoration but detects schedule edits`() {
        XSSFWorkbook().use { workbook ->
            val sheet = workbook.createSheet("Расписание")
            val cell = sheet.createRow(0).createCell(0)
            cell.setCellValue("Математика")
            val original = workbook.scheduleFingerprint("file.xlsx")
            cell.cellStyle = workbook.createCellStyle().apply { fillPattern = FillPatternType.SOLID_FOREGROUND }
            assertEquals(original, workbook.scheduleFingerprint("file.xlsx"))
            cell.setCellValue("Физика")
            assertNotEquals(original, workbook.scheduleFingerprint("file.xlsx"))
            cell.setCellValue("Математика")
            assertEquals(original, workbook.scheduleFingerprint("file.xlsx"))
            assertNotEquals(original, workbook.scheduleFingerprint("renamed.xlsx"))
            sheet.addMergedRegion(CellRangeAddress(0, 1, 0, 0))
            assertNotEquals(original, workbook.scheduleFingerprint("file.xlsx"))
        }
    }
}
