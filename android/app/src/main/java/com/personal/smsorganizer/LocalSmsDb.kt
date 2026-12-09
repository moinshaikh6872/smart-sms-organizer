package com.personal.smsorganizer

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat

data class ThreadSummary(
    val sender: String,
    val displayName: String,
    val lastBody: String,
    val lastTimestamp: Long,
    val unreadCount: Int,
    val hasStarred: Boolean,
    val isPinned: Boolean,
    val otp: String?
)

data class SmsMessageItem(
    val id: Long,
    val sender: String,
    val body: String,
    val timestamp: Long,
    val isRead: Boolean,
    val isOutgoing: Boolean,
    val isStarred: Boolean
)

data class IngestedSmsResult(
    val category: SmsCategory,
    val otp: String?
)

data class ReminderItem(
    val id: Long,
    val title: String,
    val subtitle: String,
    val eventDate: String,
    val type: String,
    val isDone: Boolean
)

data class AccountSummary(
    val account: String,
    val latestBalance: Double?,
    val totalSpent: Double
)

data class TransactionItem(
    val id: Long,
    val merchant: String,
    val accountLast4: String,
    val amount: Double,
    val txnType: String,
    val timestamp: Long
)

data class ContactEntry(
    val name: String,
    val phone: String,
    val normalizedPhone: String
)

data class ScheduledSmsItem(
    val id: Long,
    val recipient: String,
    val displayName: String,
    val body: String,
    val scheduledTime: Long,
    val subscriptionId: Int
)

class LocalSmsDb(private val context: Context) :
    SQLiteOpenHelper(context, "smart_sms_organizer.db", null, 4) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                sender TEXT NOT NULL,
                normalized_sender TEXT NOT NULL,
                display_name TEXT NOT NULL,
                body TEXT NOT NULL,
                timestamp INTEGER NOT NULL,
                category TEXT NOT NULL,
                is_read INTEGER NOT NULL DEFAULT 0,
                is_outgoing INTEGER NOT NULL DEFAULT 0,
                is_starred INTEGER NOT NULL DEFAULT 0,
                is_archived INTEGER NOT NULL DEFAULT 0,
                otp TEXT,
                UNIQUE(normalized_sender, timestamp, body) ON CONFLICT IGNORE
            )
        """)
        db.execSQL("CREATE INDEX idx_msg_cat_time ON messages(category, is_archived, timestamp DESC)")
        db.execSQL("CREATE INDEX idx_msg_sender ON messages(normalized_sender, timestamp ASC)")

        db.execSQL("""
            CREATE TABLE sender_rules (
                normalized_sender TEXT PRIMARY KEY,
                category TEXT NOT NULL,
                is_pinned INTEGER NOT NULL DEFAULT 0,
                is_blocked INTEGER NOT NULL DEFAULT 0
            )
        """)

        db.execSQL("""
            CREATE TABLE scheduled_sms (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                recipient TEXT NOT NULL,
                display_name TEXT NOT NULL,
                body TEXT NOT NULL,
                scheduled_time INTEGER NOT NULL,
                subscription_id INTEGER NOT NULL DEFAULT -1
            )
        """)

        db.execSQL("""
            CREATE TABLE reminders (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                subtitle TEXT NOT NULL,
                event_date TEXT NOT NULL,
                type TEXT NOT NULL,
                is_done INTEGER NOT NULL DEFAULT 0,
                UNIQUE(title, event_date) ON CONFLICT IGNORE
            )
        """)

        db.execSQL("""
            CREATE TABLE transactions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                merchant TEXT NOT NULL,
                account_last4 TEXT NOT NULL,
                amount REAL NOT NULL,
                txn_type TEXT NOT NULL,
                balance REAL,
                timestamp INTEGER NOT NULL,
                UNIQUE(account_last4, amount, timestamp) ON CONFLICT IGNORE
            )
        """)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS messages")
        db.execSQL("DROP TABLE IF EXISTS sender_rules")
        db.execSQL("DROP TABLE IF EXISTS scheduled_sms")
        db.execSQL("DROP TABLE IF EXISTS reminders")
        db.execSQL("DROP TABLE IF EXISTS transactions")
        onCreate(db)
    }

    fun normalizeAddress(raw: String): String {
        val trimmed = raw.trim()
        val digitsOnly = trimmed.filter { it.isDigit() }
        return if (digitsOnly.length >= 10 && !trimmed.any { it.isLetter() }) {
            digitsOnly.takeLast(10)
        } else {
            trimmed.uppercase()
        }
    }

    fun loadAllContacts(): List<ContactEntry> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }

        val list = mutableListOf<ContactEntry>()
        val seen = HashSet<String>()
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )

        context.contentResolver.query(
            uri,
            projection,
            null,
            null,
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
        )?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameIdx)?.trim().orEmpty()
                val phone = cursor.getString(numIdx)?.trim().orEmpty()
                if (name.isNotEmpty() && phone.isNotEmpty()) {
                    val norm = normalizeAddress(phone)
                    val dedupKey = "$name|$norm"
                    if (seen.add(dedupKey)) {
                        list.add(ContactEntry(name = name, phone = phone, normalizedPhone = norm))
                    }
                }
            }
        }
        return list
    }

    private fun buildContactMap(): Map<String, String> {
        val map = HashMap<String, String>()
        for (c in loadAllContacts()) {
            map[c.normalizedPhone] = c.name
        }
        return map
    }

    fun resolveContactName(address: String, cachedMap: Map<String, String>? = null): String {
        val norm = normalizeAddress(address)
        val map = cachedMap ?: buildContactMap()
        return map[norm] ?: address.trim()
    }

    fun syncFromDeviceInbox(ctx: Context = context): Int {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return 0
        }

        val contactMap = buildContactMap()
        val ruleMap = getAllSenderRules()
        val blockedSet = getBlockedSenders().toSet()
        val db = writableDatabase
        var importedCount = 0

        val projection = arrayOf(
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.READ,
            Telephony.Sms.TYPE
        )

        ctx.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            projection,
            null,
            null,
            "${Telephony.Sms.DATE} ASC"
        )?.use { cursor ->
            val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
            val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)
            val readIdx = cursor.getColumnIndex(Telephony.Sms.READ)
            val typeIdx = cursor.getColumnIndex(Telephony.Sms.TYPE)

            db.beginTransaction()
            try {
                while (cursor.moveToNext()) {
                    val address = cursor.getString(addrIdx)?.trim().orEmpty()
                    val body = cursor.getString(bodyIdx).orEmpty()
                    if (address.isEmpty() || body.isEmpty()) continue

                    val timestamp = cursor.getLong(dateIdx)
                    val smsType = cursor.getInt(typeIdx)
                    val isOutgoing = (smsType == Telephony.Sms.MESSAGE_TYPE_SENT ||
                        smsType == Telephony.Sms.MESSAGE_TYPE_OUTBOX)
                    val isRead = if (isOutgoing) true else (cursor.getInt(readIdx) == 1)

                    insertMessageInternal(
                        db = db,
                        sender = address,
                        body = body,
                        timestamp = timestamp,
                        isRead = isRead,
                        isOutgoing = isOutgoing,
                        contactMap = contactMap,
                        ruleMap = ruleMap,
                        blockedSet = blockedSet
                    )
                    importedCount++
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        refreshContactDisplayNames(contactMap)
        return importedCount
    }

    fun refreshContactDisplayNames(preloadedMap: Map<String, String>? = null) {
        val map = preloadedMap ?: buildContactMap()
        if (map.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for ((normPhone, contactName) in map) {
                val cv = ContentValues().apply { put("display_name", contactName) }
                db.update("messages", cv, "normalized_sender = ?", arrayOf(normPhone))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun ingestSms(
        sender: String,
        body: String,
        timestamp: Long,
        isRead: Boolean = false,
        isOutgoing: Boolean = false
    ): IngestedSmsResult {
        val contactMap = buildContactMap()
        val ruleMap = getAllSenderRules()
        val blockedSet = getBlockedSenders().toSet()
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val res = insertMessageInternal(db, sender, body, timestamp, isRead, isOutgoing, contactMap, ruleMap, blockedSet)
            db.setTransactionSuccessful()
            res
        } finally {
            db.endTransaction()
        }
    }

    private fun insertMessageInternal(
        db: SQLiteDatabase,
        sender: String,
        body: String,
        timestamp: Long,
        isRead: Boolean,
        isOutgoing: Boolean,
        contactMap: Map<String, String>,
        ruleMap: Map<String, SmsCategory>,
        blockedSet: Set<String>
    ): IngestedSmsResult {
        val norm = normalizeAddress(sender)
        val isSavedContact = contactMap.containsKey(norm)
        val displayName = contactMap[norm] ?: sender.trim()

        val overrideCat = when {
            blockedSet.contains(norm) -> SmsCategory.SPAM
            ruleMap.containsKey(norm) -> ruleMap[norm]
            isSavedContact -> SmsCategory.PERSONAL
            else -> null
        }

        val analysis = SmsIntelligenceEngine.analyze(sender, body, overrideCat)
        val finalCategory = overrideCat ?: analysis.category

        val cv = ContentValues().apply {
            put("sender", sender.trim())
            put("normalized_sender", norm)
            put("display_name", displayName)
            put("body", body)
            put("timestamp", timestamp)
            put("category", finalCategory.name)
            put("is_read", if (isRead || blockedSet.contains(norm)) 1 else 0)
            put("is_outgoing", if (isOutgoing) 1 else 0)
            put("otp", analysis.otp)
        }
        db.insertWithOnConflict("messages", null, cv, SQLiteDatabase.CONFLICT_IGNORE)

        if (!blockedSet.contains(norm)) {
            if (analysis.amount != null && analysis.txnType != null) {
                val tCv = ContentValues().apply {
                    put("merchant", analysis.merchant ?: displayName)
                    put("account_last4", analysis.accountLast4 ?: "XXXX")
                    put("amount", analysis.amount)
                    put("txn_type", analysis.txnType)
                    if (analysis.balance != null) put("balance", analysis.balance)
                    put("timestamp", timestamp)
                }
                db.insertWithOnConflict("transactions", null, tCv, SQLiteDatabase.CONFLICT_IGNORE)
            }

            analysis.reminder?.let { rem ->
                val rCv = ContentValues().apply {
                    put("title", rem.title)
                    put("subtitle", rem.subtitle)
                    put("event_date", rem.eventDate)
                    put("type", rem.type)
                    put("is_done", 0)
                }
                db.insertWithOnConflict("reminders", null, rCv, SQLiteDatabase.CONFLICT_IGNORE)
            }
        }

        return IngestedSmsResult(category = finalCategory, otp = analysis.otp)
    }

    private fun getAllSenderRules(): Map<String, SmsCategory> {
        val map = HashMap<String, SmsCategory>()
        readableDatabase.rawQuery("SELECT normalized_sender, category FROM sender_rules", null)
            .use { c ->
                while (c.moveToNext()) {
                    runCatching {
                        map[c.getString(0)] = SmsCategory.valueOf(c.getString(1))
                    }
                }
            }
        return map
    }

    private fun getPinnedSenders(): Set<String> {
        val set = HashSet<String>()
        readableDatabase.rawQuery("SELECT normalized_sender FROM sender_rules WHERE is_pinned = 1", null)
            .use { c ->
                while (c.moveToNext()) set.add(c.getString(0))
            }
        return set
    }

    fun getBlockedSenders(): List<String> {
        val list = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT normalized_sender FROM sender_rules WHERE is_blocked = 1", null)
            .use { c ->
                while (c.moveToNext()) list.add(c.getString(0))
            }
        return list
    }

    fun setBlocked(senderOrNorm: String, blocked: Boolean) {
        val norm = normalizeAddress(senderOrNorm)
        val db = writableDatabase
        val cat = if (blocked) SmsCategory.SPAM.name else SmsCategory.PERSONAL.name
        db.execSQL(
            """
            INSERT INTO sender_rules (normalized_sender, category, is_pinned, is_blocked)
            VALUES (?, ?, 0, ?)
            ON CONFLICT(normalized_sender) DO UPDATE SET is_blocked = ?, category = ?
            """,
            arrayOf(norm, cat, if (blocked) 1 else 0, if (blocked) 1 else 0, cat)
        )
        val msgCv = ContentValues().apply { put("category", cat) }
        db.update("messages", msgCv, "normalized_sender = ?", arrayOf(norm))
    }

    fun togglePinThread(senderOrNorm: String) {
        val norm = normalizeAddress(senderOrNorm)
        val currentlyPinned = getPinnedSenders().contains(norm)
        val nextPin = if (currentlyPinned) 0 else 1
        writableDatabase.execSQL(
            """
            INSERT INTO sender_rules (normalized_sender, category, is_pinned, is_blocked)
            VALUES (?, 'PERSONAL', ?, 0)
            ON CONFLICT(normalized_sender) DO UPDATE SET is_pinned = ?
            """,
            arrayOf(norm, nextPin, nextPin)
        )
    }

    fun setThreadArchived(senderOrNorm: String, archived: Boolean) {
        val norm = normalizeAddress(senderOrNorm)
        val cv = ContentValues().apply { put("is_archived", if (archived) 1 else 0) }
        writableDatabase.update("messages", cv, "normalized_sender = ?", arrayOf(norm))
    }

    fun deleteThread(senderOrNorm: String) {
        val norm = normalizeAddress(senderOrNorm)
        writableDatabase.delete("messages", "normalized_sender = ?", arrayOf(norm))
    }

    fun markAllReadInCategory(category: SmsCategory) {
        val cv = ContentValues().apply { put("is_read", 1) }
        writableDatabase.update("messages", cv, "category = ?", arrayOf(category.name))
    }

    fun getGroupedThreads(
        category: SmsCategory?,
        starredOnly: Boolean,
        query: String,
        archivedOnly: Boolean = false
    ): List<ThreadSummary> {
        val result = mutableListOf<ThreadSummary>()
        val args = mutableListOf<String>()
        val whereClauses = mutableListOf<String>()
        val pinnedSet = getPinnedSenders()

        if (archivedOnly) {
            whereClauses.add("is_archived = 1")
        } else {
            whereClauses.add("is_archived = 0")
            if (starredOnly) {
                whereClauses.add("is_starred = 1")
            } else if (category != null) {
                whereClauses.add("category = ?")
                args.add(category.name)
            }
        }

        if (query.isNotBlank()) {
            whereClauses.add("(display_name LIKE ? OR sender LIKE ? OR body LIKE ?)")
            val q = "%${query.trim()}%"
            args.add(q)
            args.add(q)
            args.add(q)
        }

        val whereSql = "WHERE ${whereClauses.joinToString(" AND ")}"
        val sql = """
            SELECT normalized_sender, sender, display_name, body, timestamp, is_read, is_starred, otp
            FROM messages
            $whereSql
            ORDER BY timestamp DESC
        """

        val grouped = LinkedHashMap<String, MutableList<SmsRowRaw>>()
        readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val norm = c.getString(0)
                val row = SmsRowRaw(
                    sender = c.getString(1),
                    displayName = c.getString(2),
                    body = c.getString(3),
                    timestamp = c.getLong(4),
                    isRead = c.getInt(5) == 1,
                    isStarred = c.getInt(6) == 1,
                    otp = c.getString(7)
                )
                grouped.getOrPut(norm) { mutableListOf() }.add(row)
            }
        }

        for ((norm, list) in grouped) {
            val latest = list.first()
            val unread = list.count { !it.isRead }
            val anyStar = list.any { it.isStarred }
            val recentOtp = if (System.currentTimeMillis() - latest.timestamp < 15 * 60 * 1000L) {
                latest.otp
            } else {
                null
            }
            result.add(
                ThreadSummary(
                    sender = norm,
                    displayName = latest.displayName,
                    lastBody = latest.body,
                    lastTimestamp = latest.timestamp,
                    unreadCount = unread,
                    hasStarred = anyStar,
                    isPinned = pinnedSet.contains(norm),
                    otp = recentOtp
                )
            )
        }

        return result.sortedWith(
            compareByDescending<ThreadSummary> { it.isPinned }
                .thenByDescending { it.lastTimestamp }
        )
    }

    private data class SmsRowRaw(
        val sender: String,
        val displayName: String,
        val body: String,
        val timestamp: Long,
        val isRead: Boolean,
        val isStarred: Boolean,
        val otp: String?
    )

    fun getMessagesForSender(senderOrNorm: String): List<SmsMessageItem> {
        val norm = normalizeAddress(senderOrNorm)
        val list = mutableListOf<SmsMessageItem>()
        readableDatabase.rawQuery(
            """
            SELECT id, sender, body, timestamp, is_read, is_outgoing, is_starred
            FROM messages
            WHERE normalized_sender = ?
            ORDER BY timestamp ASC
            """,
            arrayOf(norm)
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    SmsMessageItem(
                        id = c.getLong(0),
                        sender = c.getString(1),
                        body = c.getString(2),
                        timestamp = c.getLong(3),
                        isRead = c.getInt(4) == 1,
                        isOutgoing = c.getInt(5) == 1,
                        isStarred = c.getInt(6) == 1
                    )
                )
            }
        }
        return list
    }

    fun markThreadRead(senderOrNorm: String, read: Boolean = true) {
        val norm = normalizeAddress(senderOrNorm)
        val cv = ContentValues().apply { put("is_read", if (read) 1 else 0) }
        writableDatabase.update("messages", cv, "normalized_sender = ?", arrayOf(norm))
    }

    fun toggleStar(messageId: Long, starred: Boolean) {
        val cv = ContentValues().apply { put("is_starred", if (starred) 1 else 0) }
        writableDatabase.update("messages", cv, "id = ?", arrayOf(messageId.toString()))
    }

    fun setSenderRuleAndMove(senderOrNorm: String, category: SmsCategory) {
        val norm = normalizeAddress(senderOrNorm)
        val db = writableDatabase
        db.execSQL(
            """
            INSERT INTO sender_rules (normalized_sender, category, is_pinned, is_blocked)
            VALUES (?, ?, 0, 0)
            ON CONFLICT(normalized_sender) DO UPDATE SET category = ?
            """,
            arrayOf(norm, category.name, category.name)
        )
        val msgCv = ContentValues().apply { put("category", category.name) }
        db.update("messages", msgCv, "normalized_sender = ?", arrayOf(norm))
    }

    fun hasUnread(category: SmsCategory): Boolean {
        readableDatabase.rawQuery(
            "SELECT 1 FROM messages WHERE category = ? AND is_archived = 0 AND is_read = 0 LIMIT 1",
            arrayOf(category.name)
        ).use { return it.moveToFirst() }
    }

    fun purgeExpiredOtps(hours: Long) {
        val cutoff = System.currentTimeMillis() - (hours * 3600_000L)
        writableDatabase.delete(
            "messages",
            "otp IS NOT NULL AND is_starred = 0 AND timestamp < ?",
            arrayOf(cutoff.toString())
        )
    }

    fun addScheduledSms(recipient: String, displayName: String, body: String, scheduledTime: Long, subId: Int): Long {
        val cv = ContentValues().apply {
            put("recipient", recipient)
            put("display_name", displayName)
            put("body", body)
            put("scheduled_time", scheduledTime)
            put("subscription_id", subId)
        }
        return writableDatabase.insert("scheduled_sms", null, cv)
    }

    fun getScheduledSmsList(): List<ScheduledSmsItem> {
        val list = mutableListOf<ScheduledSmsItem>()
        readableDatabase.rawQuery(
            "SELECT id, recipient, display_name, body, scheduled_time, subscription_id FROM scheduled_sms ORDER BY scheduled_time ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ScheduledSmsItem(
                        id = c.getLong(0),
                        recipient = c.getString(1),
                        displayName = c.getString(2),
                        body = c.getString(3),
                        scheduledTime = c.getLong(4),
                        subscriptionId = c.getInt(5)
                    )
                )
            }
        }
        return list
    }

    fun deleteScheduledSms(id: Long) {
        writableDatabase.delete("scheduled_sms", "id = ?", arrayOf(id.toString()))
    }

    fun getReminders(history: Boolean): List<ReminderItem> {
        val list = mutableListOf<ReminderItem>()
        val flag = if (history) 1 else 0
        readableDatabase.rawQuery(
            "SELECT id, title, subtitle, event_date, type, is_done FROM reminders WHERE is_done = ? ORDER BY id DESC",
            arrayOf(flag.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ReminderItem(
                        id = c.getLong(0),
                        title = c.getString(1),
                        subtitle = c.getString(2),
                        eventDate = c.getString(3),
                        type = c.getString(4),
                        isDone = c.getInt(5) == 1
                    )
                )
            }
        }
        return list
    }

    fun addManualReminder(title: String, subtitle: String, eventDate: String) {
        val cv = ContentValues().apply {
            put("title", title)
            put("subtitle", subtitle)
            put("event_date", eventDate)
            put("type", "MANUAL")
            put("is_done", 0)
        }
        writableDatabase.insert("reminders", null, cv)
    }

    fun dismissReminder(id: Long) {
        val cv = ContentValues().apply { put("is_done", 1) }
        writableDatabase.update("reminders", cv, "id = ?", arrayOf(id.toString()))
    }

    fun getPassbookTotals(): Pair<Double, Double> {
        var debit = 0.0
        var credit = 0.0
        readableDatabase.rawQuery(
            "SELECT txn_type, SUM(amount) FROM transactions GROUP BY txn_type",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val type = c.getString(0)
                val sum = c.getDouble(1)
                if (type == "DEBIT") debit = sum else if (type == "CREDIT") credit = sum
            }
        }
        return Pair(debit, credit)
    }

    fun getAccountSummaries(): List<AccountSummary> {
        val list = mutableListOf<AccountSummary>()
        val accounts = mutableSetOf<String>()
        readableDatabase.rawQuery("SELECT DISTINCT account_last4 FROM transactions", null).use { c ->
            while (c.moveToNext()) accounts.add(c.getString(0))
        }
        for (acc in accounts) {
            var latestBal: Double? = null
            readableDatabase.rawQuery(
                "SELECT balance FROM transactions WHERE account_last4 = ? AND balance IS NOT NULL ORDER BY timestamp DESC LIMIT 1",
                arrayOf(acc)
            ).use { c ->
                if (c.moveToFirst()) latestBal = c.getDouble(0)
            }

            var spent = 0.0
            readableDatabase.rawQuery(
                "SELECT SUM(amount) FROM transactions WHERE account_last4 = ? AND txn_type = 'DEBIT'",
                arrayOf(acc)
            ).use { c ->
                if (c.moveToFirst()) spent = c.getDouble(0)
            }
            list.add(AccountSummary(acc, latestBal, spent))
        }
        return list
    }

    fun getRecentTransactions(): List<TransactionItem> {
        val list = mutableListOf<TransactionItem>()
        readableDatabase.rawQuery(
            "SELECT id, merchant, account_last4, amount, txn_type, timestamp FROM transactions ORDER BY timestamp DESC LIMIT 300",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    TransactionItem(
                        id = c.getLong(0),
                        merchant = c.getString(1),
                        accountLast4 = c.getString(2),
                        amount = c.getDouble(3),
                        txnType = c.getString(4),
                        timestamp = c.getLong(5)
                    )
                )
            }
        }
        return list
    }

    fun exportBackupJson(): String {
        val sb = StringBuilder("{\"messages\":[")
        readableDatabase.rawQuery("SELECT sender, body, timestamp, category, is_read, is_outgoing, is_starred FROM messages", null).use { c ->
            var first = true
            while (c.moveToNext()) {
                if (!first) sb.append(",")
                first = false
                val s = c.getString(0).replace("\"", "\\\"")
                val b = c.getString(1).replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
                sb.append("{\"s\":\"$s\",\"b\":\"$b\",\"t\":${c.getLong(2)},\"c\":\"${c.getString(3)}\",\"r\":${c.getInt(4)},\"o\":${c.getInt(5)},\"st\":${c.getInt(6)}}")
            }
        }
        sb.append("]}")
        return sb.toString()
    }

    fun importBackupJson(json: String) {
        val regex = Regex("""\{"s":"(.*?)","b":"(.*?)","t":(\d+),"c":"(.*?)","r":(\d+),"o":(\d+),"st":(\d+)\}""")
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (m in regex.findAll(json)) {
                val sender = m.groupValues[1].replace("\\\"", "\"")
                val body = m.groupValues[2].replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\")
                val ts = m.groupValues[3].toLongOrNull() ?: continue
                val isRead = m.groupValues[5] == "1"
                val isOut = m.groupValues[6] == "1"
                ingestSms(sender, body, ts, isRead, isOut)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
