package com.personal.smsorganizer

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

data class SmsRow(
    val id: Long,
    val sender: String,
    val displayName: String,
    val body: String,
    val category: SmsCategory,
    val otp: String?,
    val isRead: Boolean,
    val isStarred: Boolean,
    val isOutgoing: Boolean,
    val timestamp: Long
)

data class ThreadRow(
    val sender: String,
    val displayName: String,
    val lastBody: String,
    val category: SmsCategory,
    val otp: String?,
    val unreadCount: Int,
    val hasStarred: Boolean,
    val lastTimestamp: Long
)

data class TxnRow(
    val id: Long,
    val sender: String,
    val accountLast4: String,
    val amount: Double,
    val txnType: String,
    val balance: Double?,
    val merchant: String,
    val timestamp: Long
)

data class ReminderRow(
    val id: Long,
    val type: String,
    val title: String,
    val subtitle: String,
    val eventDate: String,
    val isDone: Boolean
)

data class AccountSummary(
    val account: String,
    val latestBalance: Double?,
    val totalSpent: Double
)

class LocalSmsDb(private val appContext: Context) : SQLiteOpenHelper(appContext, "sms_organizer_v2.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                dedup_key TEXT UNIQUE,
                sender TEXT,
                display_name TEXT,
                body TEXT,
                category TEXT,
                otp TEXT,
                is_read INTEGER DEFAULT 1,
                is_starred INTEGER DEFAULT 0,
                is_outgoing INTEGER DEFAULT 0,
                timestamp INTEGER
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE transactions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                dedup_key TEXT UNIQUE,
                sender TEXT,
                account_last4 TEXT,
                amount REAL,
                txn_type TEXT,
                balance REAL,
                merchant TEXT,
                timestamp INTEGER
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE reminders (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                dedup_key TEXT UNIQUE,
                type TEXT,
                title TEXT,
                subtitle TEXT,
                event_date TEXT,
                is_done INTEGER DEFAULT 0,
                timestamp INTEGER
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE sender_rules (
                sender TEXT PRIMARY KEY,
                category TEXT
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    fun resolveContactName(rawSender: String): String {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return rawSender
        }
        if (rawSender.contains("-")) return rawSender
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(rawSender))
            appContext.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) ?: rawSender else rawSender
            } ?: rawSender
        } catch (_: Exception) {
            rawSender
        }
    }

    fun getSenderRule(sender: String): SmsCategory? {
        readableDatabase.rawQuery("SELECT category FROM sender_rules WHERE sender = ?", arrayOf(sender)).use { c ->
            return if (c.moveToFirst()) SmsCategory.valueOf(c.getString(0)) else null
        }
    }

    fun setSenderRuleAndMove(sender: String, newCategory: SmsCategory) {
        val db = writableDatabase
        db.insertWithOnConflict("sender_rules", null, ContentValues().apply {
            put("sender", sender)
            put("category", newCategory.name)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        db.update("messages", ContentValues().apply { put("category", newCategory.name) }, "sender = ?", arrayOf(sender))
    }

    fun toggleStar(id: Long, starred: Boolean) {
        writableDatabase.update("messages", ContentValues().apply { put("is_starred", if (starred) 1 else 0) }, "id = ?", arrayOf(id.toString()))
    }

    fun markThreadRead(sender: String) {
        writableDatabase.update("messages", ContentValues().apply { put("is_read", 1) }, "sender = ?", arrayOf(sender))
    }

    fun purgeExpiredOtps(maxAgeHours: Long = 24L) {
        val cutoff = System.currentTimeMillis() - (maxAgeHours * 3600_000L)
        writableDatabase.delete("messages", "otp IS NOT NULL AND timestamp < ?", arrayOf(cutoff.toString()))
    }

    fun addManualReminder(title: String, subtitle: String, eventDate: String) {
        writableDatabase.insert("reminders", null, ContentValues().apply {
            put("dedup_key", "manual_${System.currentTimeMillis()}")
            put("type", "CUSTOM")
            put("title", title)
            put("subtitle", subtitle)
            put("event_date", eventDate)
            put("is_done", 0)
            put("timestamp", System.currentTimeMillis())
        })
    }

    fun dismissReminder(id: Long) {
        writableDatabase.update("reminders", ContentValues().apply { put("is_done", 1) }, "id = ?", arrayOf(id.toString()))
    }

    fun ingestSms(
        sender: String,
        body: String,
        timestamp: Long,
        isRead: Boolean,
        isOutgoing: Boolean = false
    ): AnalysisResult {
        val cleanSender = sender.trim()
        val dedup = "${cleanSender}_${timestamp / 2000}_${body.hashCode()}"
        val rule = getSenderRule(cleanSender)
        val result = SmsIntelligenceEngine.analyze(cleanSender, body, rule)
        val finalCategory = if (isOutgoing && rule == null) SmsCategory.PERSONAL else result.category
        val displayName = resolveContactName(cleanSender)
        val db = writableDatabase

        db.insertWithOnConflict("messages", null, ContentValues().apply {
            put("dedup_key", dedup)
            put("sender", cleanSender)
            put("display_name", displayName)
            put("body", body)
            put("category", finalCategory.name)
            put("otp", result.otp)
            put("is_read", if (isRead || isOutgoing) 1 else 0)
            put("is_outgoing", if (isOutgoing) 1 else 0)
            put("timestamp", timestamp)
        }, SQLiteDatabase.CONFLICT_IGNORE)

        result.txn?.let { t ->
            db.insertWithOnConflict("transactions", null, ContentValues().apply {
                put("dedup_key", dedup)
                put("sender", cleanSender)
                put("account_last4", t.accountLast4)
                put("amount", t.amount)
                put("txn_type", t.txnType)
                put("balance", t.balance)
                put("merchant", t.merchant)
                put("timestamp", timestamp)
            }, SQLiteDatabase.CONFLICT_IGNORE)
        }

        result.reminder?.let { r ->
            db.insertWithOnConflict("reminders", null, ContentValues().apply {
                put("dedup_key", dedup)
                put("type", r.type)
                put("title", r.title)
                put("subtitle", r.subtitle)
                put("event_date", r.eventDate)
                put("timestamp", timestamp)
            }, SQLiteDatabase.CONFLICT_IGNORE)
        }

        return result.copy(category = finalCategory)
    }

    fun syncFromDeviceInbox(context: Context) {
        val cursor = context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.READ, Telephony.Sms.TYPE),
            null, null, "${Telephony.Sms.DATE} DESC LIMIT 2000"
        ) ?: return

        cursor.use { c ->
            while (c.moveToNext()) {
                val sender = c.getString(0) ?: "Unknown"
                val body = c.getString(1) ?: ""
                val date = c.getLong(2)
                val read = c.getInt(3) == 1
                val isOut = c.getInt(4) == Telephony.Sms.MESSAGE_TYPE_SENT
                ingestSms(sender, body, date, read, isOut)
            }
        }
    }

    fun hasUnread(category: SmsCategory): Boolean {
        readableDatabase.rawQuery(
            "SELECT 1 FROM messages WHERE category = ? AND is_read = 0 LIMIT 1",
            arrayOf(category.name)
        ).use { c -> return c.moveToFirst() }
    }

    fun getGroupedThreads(category: SmsCategory?, starredOnly: Boolean, query: String): List<ThreadRow> {
        val list = mutableListOf<ThreadRow>()
        val args = mutableListOf<String>()
        val where = StringBuilder("WHERE 1=1")

        if (starredOnly) {
            where.append(" AND is_starred = 1")
        } else if (category != null) {
            where.append(" AND category = ?")
            args.add(category.name)
        }
        if (query.isNotBlank()) {
            where.append(" AND (sender LIKE ? OR display_name LIKE ? OR body LIKE ?)")
            args.add("%$query%")
            args.add("%$query%")
            args.add("%$query%")
        }

        val sql = """
            SELECT sender,
                   MAX(display_name),
                   (SELECT body FROM messages m2 WHERE m2.sender = m1.sender ORDER BY timestamp DESC LIMIT 1),
                   MAX(category),
                   (SELECT otp FROM messages m3 WHERE m3.sender = m1.sender AND otp IS NOT NULL ORDER BY timestamp DESC LIMIT 1),
                   SUM(CASE WHEN is_read = 0 THEN 1 ELSE 0 END),
                   MAX(is_starred),
                   MAX(timestamp)
            FROM messages m1
            $where
            GROUP BY sender
            ORDER BY MAX(timestamp) DESC
            LIMIT 250
        """.trimIndent()

        readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ThreadRow(
                        sender = c.getString(0),
                        displayName = c.getString(1) ?: c.getString(0),
                        lastBody = c.getString(2) ?: "",
                        category = SmsCategory.valueOf(c.getString(3)),
                        otp = c.getString(4),
                        unreadCount = c.getInt(5),
                        hasStarred = c.getInt(6) == 1,
                        lastTimestamp = c.getLong(7)
                    )
                )
            }
        }
        return list
    }

    fun getMessagesForSender(sender: String): List<SmsRow> {
        val list = mutableListOf<SmsRow>()
        readableDatabase.rawQuery(
            "SELECT id, sender, display_name, body, category, otp, is_read, is_starred, is_outgoing, timestamp FROM messages WHERE sender = ? ORDER BY timestamp ASC",
            arrayOf(sender)
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    SmsRow(
                        id = c.getLong(0),
                        sender = c.getString(1),
                        displayName = c.getString(2) ?: c.getString(1),
                        body = c.getString(3),
                        category = SmsCategory.valueOf(c.getString(4)),
                        otp = c.getString(5),
                        isRead = c.getInt(6) == 1,
                        isStarred = c.getInt(7) == 1,
                        isOutgoing = c.getInt(8) == 1,
                        timestamp = c.getLong(9)
                    )
                )
            }
        }
        return list
    }

    fun getReminders(history: Boolean): List<ReminderRow> {
        val list = mutableListOf<ReminderRow>()
        val flag = if (history) 1 else 0
        readableDatabase.rawQuery(
            "SELECT id, type, title, subtitle, event_date, is_done FROM reminders WHERE is_done = ? ORDER BY timestamp DESC LIMIT 50",
            arrayOf(flag.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(ReminderRow(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getInt(5) == 1))
            }
        }
        return list
    }

    fun getPassbookTotals(): Pair<Double, Double> {
        var debit = 0.0
        var credit = 0.0
        readableDatabase.rawQuery("SELECT txn_type, SUM(amount) FROM transactions GROUP BY txn_type", null).use { c ->
            while (c.moveToNext()) {
                if (c.getString(0) == "DEBIT") debit = c.getDouble(1)
                if (c.getString(0) == "CREDIT") credit = c.getDouble(1)
            }
        }
        return Pair(debit, credit)
    }

    fun getAccountSummaries(): List<AccountSummary> {
        val list = mutableListOf<AccountSummary>()
        readableDatabase.rawQuery(
            """
            SELECT account_last4,
                   (SELECT balance FROM transactions t2 WHERE t2.account_last4 = t1.account_last4 AND balance IS NOT NULL ORDER BY timestamp DESC LIMIT 1),
                   SUM(CASE WHEN txn_type = 'DEBIT' THEN amount ELSE 0 END)
            FROM transactions t1
            GROUP BY account_last4
            ORDER BY MAX(timestamp) DESC
            """.trimIndent(), null
        ).use { c ->
            while (c.moveToNext()) {
                val bal = if (c.isNull(1)) null else c.getDouble(1)
                list.add(AccountSummary(c.getString(0), bal, c.getDouble(2)))
            }
        }
        return list
    }

    fun getRecentTransactions(): List<TxnRow> {
        val list = mutableListOf<TxnRow>()
        readableDatabase.rawQuery(
            "SELECT id, sender, account_last4, amount, txn_type, balance, merchant, timestamp FROM transactions ORDER BY timestamp DESC LIMIT 100",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val bal = if (c.isNull(5)) null else c.getDouble(5)
                list.add(TxnRow(c.getLong(0), c.getString(1), c.getString(2), c.getDouble(3), c.getString(4), bal, c.getString(6), c.getLong(7)))
            }
        }
        return list
    }

    fun exportBackupJson(): String {
        val root = JSONObject()
        val msgArray = JSONArray()
        readableDatabase.rawQuery("SELECT sender, body, category, otp, is_read, is_starred, is_outgoing, timestamp FROM messages", null).use { c ->
            while (c.moveToNext()) {
                msgArray.put(JSONObject().apply {
                    put("sender", c.getString(0))
                    put("body", c.getString(1))
                    put("category", c.getString(2))
                    put("otp", c.getString(3))
                    put("is_read", c.getInt(4))
                    put("is_starred", c.getInt(5))
                    put("is_outgoing", c.getInt(6))
                    put("timestamp", c.getLong(7))
                })
            }
        }
        root.put("messages", msgArray)
        return root.toString()
    }

    fun importBackupJson(jsonText: String) {
        val root = JSONObject(jsonText)
        val arr = root.optJSONArray("messages") ?: return
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            ingestSms(
                sender = obj.getString("sender"),
                body = obj.getString("body"),
                timestamp = obj.getLong("timestamp"),
                isRead = obj.optInt("is_read", 1) == 1,
                isOutgoing = obj.optInt("is_outgoing", 0) == 1
            )
        }
    }
}
