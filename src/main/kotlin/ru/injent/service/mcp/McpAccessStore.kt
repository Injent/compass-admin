package ru.injent.service.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import ru.injent.database.ServerSettingsTable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Clock

internal object McpAuditTable : LongIdTable("mcp_audit") {
    val timestamp = varchar("timestamp", 40)
    val action = text("action")
    val status = varchar("status", 16)
    val details = text("details")
}

@Serializable
internal data class McpAuditEntry(val id: Long, val timestamp: String, val action: String, val status: String, val details: String)

internal class McpAccessStore(private val database: Database) {
    private val random = SecureRandom()

    suspend fun enabled(): Boolean = withContext(Dispatchers.IO) { transaction(database) { storedDigest() != null } }

    suspend fun accepts(key: String): Boolean {
        if (key.length != 50 || !key.startsWith("cpmcp_")) return false
        return withContext(Dispatchers.IO) {
            transaction(database) {
                val expected = storedDigest() ?: return@transaction false
                MessageDigest.isEqual(Base64.getUrlDecoder().decode(expected), digest(key))
            }
        }
    }

    suspend fun rotate(admin: String): String = withContext(Dispatchers.IO) {
        val secret = "cpmcp_" + Base64.getUrlEncoder().encodeToString(ByteArray(32).also(random::nextBytes))
        transaction(database) {
            val action = if (storedDigest() == null) "Created MCP API key" else "Rotated MCP API key"
            ServerSettingsTable.upsert {
                it[key] = MCP_KEY_SETTING
                it[value] = Base64.getUrlEncoder().encodeToString(digest(secret))
            }
            McpAuditTable.insert {
                it[timestamp] = Clock.System.now().toString()
                it[McpAuditTable.action] = action
                it[status] = "Succeeded"
                it[details] = "Administrator: $admin"
            }
        }
        secret
    }

    suspend fun start(action: String, args: JsonObject): Long = withContext(Dispatchers.IO) {
        transaction(database) {
            McpAuditTable.insertAndGetId {
                it[timestamp] = Clock.System.now().toString()
                it[McpAuditTable.action] = action
                it[status] = "Started"
                it[details] = args.toString()
            }.value
        }
    }

    suspend fun finish(id: Long, outcome: String, details: JsonObject) = withContext(Dispatchers.IO) {
        transaction(database) {
            McpAuditTable.update({ McpAuditTable.id eq id }) {
                it[status] = outcome
                it[McpAuditTable.details] = details.toString()
            }
        }
    }

    suspend fun audit(before: Long?, limit: Int): List<McpAuditEntry> = withContext(Dispatchers.IO) {
        transaction(database) {
            val query = McpAuditTable.selectAll()
            if (before != null) query.where { McpAuditTable.id less before }
            query.orderBy(McpAuditTable.id to SortOrder.DESC).limit(limit).map { row ->
                McpAuditEntry(row[McpAuditTable.id].value, row[McpAuditTable.timestamp], row[McpAuditTable.action],
                    row[McpAuditTable.status], row[McpAuditTable.details])
            }
        }
    }

    private fun storedDigest(): String? = ServerSettingsTable.selectAll()
        .where { ServerSettingsTable.key eq MCP_KEY_SETTING }.singleOrNull()?.get(ServerSettingsTable.value)

    private fun digest(key: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
}

private const val MCP_KEY_SETTING = "mcp_key_digest"
