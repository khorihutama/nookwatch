package id.nookwatch.camera.host

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * On-device SQLite persistence for standalone LAN mode: stores hashed viewer
 * tokens and an append-only audit log protected by SQLite UPDATE/DELETE triggers.
 */
class LocalSqliteStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "nookwatch_local.db", null, 1),
    LocalPersistence {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE viewers (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                token_hash BLOB NOT NULL,
                created_at TEXT NOT NULL,
                last_seen_at TEXT NOT NULL,
                revoked_at TEXT
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE audit_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                at TEXT NOT NULL,
                device_id TEXT NOT NULL,
                event TEXT NOT NULL,
                detail TEXT NOT NULL,
                ip TEXT NOT NULL,
                ua TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TRIGGER audit_log_no_update
            BEFORE UPDATE ON audit_log
            BEGIN
                SELECT RAISE(ABORT, 'audit_log is append-only');
            END
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TRIGGER audit_log_no_delete
            BEFORE DELETE ON audit_log
            BEGIN
                SELECT RAISE(ABORT, 'audit_log is append-only');
            END
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    override fun loadViewers(): List<LocalPersistence.StoredViewer> {
        val out = mutableListOf<LocalPersistence.StoredViewer>()
        readableDatabase.rawQuery(
            "SELECT id, name, token_hash, created_at, last_seen_at, revoked_at FROM viewers ORDER BY created_at ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out += LocalPersistence.StoredViewer(
                    id = c.getString(0),
                    name = c.getString(1),
                    tokenHash = c.getBlob(2),
                    createdAt = c.getString(3),
                    lastSeenAt = c.getString(4),
                    revokedAt = if (c.isNull(5)) null else c.getString(5),
                )
            }
        }
        return out
    }

    override fun insertViewer(viewer: LocalPersistence.StoredViewer) {
        val cv = ContentValues().apply {
            put("id", viewer.id)
            put("name", viewer.name)
            put("token_hash", viewer.tokenHash)
            put("created_at", viewer.createdAt)
            put("last_seen_at", viewer.lastSeenAt)
            if (viewer.revokedAt != null) put("revoked_at", viewer.revokedAt) else putNull("revoked_at")
        }
        writableDatabase.insertOrThrow("viewers", null, cv)
    }

    override fun touchViewer(id: String, at: String) {
        val cv = ContentValues().apply { put("last_seen_at", at) }
        writableDatabase.update("viewers", cv, "id = ?", arrayOf(id))
    }

    override fun revokeViewer(id: String, at: String): Boolean {
        val cv = ContentValues().apply { put("revoked_at", at) }
        return writableDatabase.update("viewers", cv, "id = ? AND revoked_at IS NULL", arrayOf(id)) > 0
    }

    override fun revokeAllViewers(at: String): Int {
        val cv = ContentValues().apply { put("revoked_at", at) }
        return writableDatabase.update("viewers", cv, "revoked_at IS NULL", null)
    }

    override fun appendAudit(at: String, deviceId: String, event: String, detail: String, ip: String, ua: String) {
        val cv = ContentValues().apply {
            put("at", at)
            put("device_id", deviceId)
            put("event", event)
            put("detail", detail)
            put("ip", ip)
            put("ua", ua)
        }
        writableDatabase.insert("audit_log", null, cv)
    }

    override fun recentAudit(limit: Int): List<LocalPersistence.StoredAudit> {
        val out = mutableListOf<LocalPersistence.StoredAudit>()
        readableDatabase.rawQuery(
            "SELECT id, at, device_id, event, detail FROM audit_log ORDER BY id DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 200).toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out += LocalPersistence.StoredAudit(
                    id = c.getLong(0),
                    at = c.getString(1),
                    deviceId = c.getString(2),
                    event = c.getString(3),
                    detail = c.getString(4),
                )
            }
        }
        return out
    }
}
