package ru.injent.database

import org.jetbrains.exposed.v1.core.Table

internal object ScheduleReviewTable : Table("schedule_review") {
    val id = long("id").autoIncrement()
    val name = text("name")
    val sourceUrl = text("source_url")
    val createdAt = long("created_at")
    val extension = varchar("extension", 4)
    val fingerprint = varchar("fingerprint", 64)
    val content = blob("content")
    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex(name, sourceUrl, fingerprint)
    }
}
