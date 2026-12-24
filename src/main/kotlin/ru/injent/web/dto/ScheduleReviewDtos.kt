package ru.injent.web.dto

import kotlinx.serialization.Serializable

@Serializable
internal data class SiteScheduleUpdate(val name: String, val url: String)

@Serializable
internal data class SiteUpdatesResult(val added: Int, val errors: List<String>)

@Serializable
internal data class ScheduleReviewFile(
    val id: Long,
    val name: String,
    val createdTime: String,
    val createdTimeMillis: Long,
)
