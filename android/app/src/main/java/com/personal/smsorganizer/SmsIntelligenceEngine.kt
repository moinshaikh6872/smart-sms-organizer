package com.personal.smsorganizer

enum class SmsCategory { PERSONAL, TRANSACTIONS, PROMOTIONS, SPAM }

data class ExtractedTxn(
    val accountLast4: String,
    val amount: Double,
    val txnType: String,
    val balance: Double?,
    val merchant: String
)

data class ExtractedReminder(
    val type: String,
    val title: String,
    val subtitle: String,
    val eventDate: String
)

data class AnalysisResult(
    val category: SmsCategory,
    val otp: String?,
    val txn: ExtractedTxn?,
    val reminder: ExtractedReminder?
)

object SmsIntelligenceEngine {
    private val dltSenderRegex = Regex("^[A-Za-z]{2}-([A-Za-z0-9]{3,9})$")
    private val otpRegex = Regex("(?i)(?:otp|one[-\\s]?time[-\\s]?password|verification\\s+code|login\\s+code|code)\\D{0,15}(\\b\\d{4,8}\\b)|(\\b\\d{4,8}\\b)\\D{0,15}(?:is\\s+your\\s+(?:otp|verification\\s+code))")
    private val amountRegex = Regex("(?i)(?:rs\\.?|inr|₹)\\s*([0-9,]+(?:\\.[0-9]{1,2})?)")
    private val balanceRegex = Regex("(?i)(?:avl\\s*bal|available\\s*bal(?:ance)?|bal(?:ance)?)\\s*(?:is|:)?\\s*(?:rs\\.?|inr|₹)?\\s*([0-9,]+(?:\\.[0-9]{1,2})?)")
    private val acctRegex = Regex("(?i)(?:a/c|acct|account|card)\\s*(?:no\\.?|ending\\s+with|xx+|\\*+)?\\s*(\\d{4})")
    private val merchantRegex = Regex("(?i)(?:at|to|towards|info:|vpa|upi/)\\s*([A-Za-z0-9@._ -]{3,28})")

    private val debitWords = Regex("(?i)\\b(debited|spent|paid|withdrawn|sent|dr|deducted)\\b")
    private val creditWords = Regex("(?i)\\b(credited|received|deposited|refund|cr)\\b")
    private val spamWords = Regex("(?i)\\b(win\\s+cash|lottery|jackpot|rummy|teen\\s*patti|instant\\s+loan\\s+approved|claim\\s+prize|urgent\\s+kyc)\\b")
    private val promoWords = Regex("(?i)\\b(offer|discount|%\\s*off|sale|cashback|voucher|coupon|flat\\s+rs|subscribe|shop\\s+now)\\b")

    private val billWords = Regex("(?i)\\b(bill\\s+of|statement\\s+for|due\\s+(?:on|date)|electricity|broadband|postpaid|recharge\\s+expiring)\\b")
    private val dueDateRegex = Regex("(?i)(?:due\\s*(?:on|date|by)?|expiring\\s*on)\\s*[:\\-]?\\s*([0-9]{1,2}[/-][A-Za-z0-9]{2,3}(?:[/-][0-9]{2,4})?|[0-9]{1,2}\\s+[A-Za-z]{3,9})")
    private val pnrRegex = Regex("(?i)\\bpnr\\s*(?:no\\.?)?\\s*[:\\-]?\\s*([A-Z0-9]{6,10})\\b")
    private val trainNoRegex = Regex("(?i)\\btrain\\s*(?:no\\.?)?\\s*[:\\-]?\\s*(\\d{5})\\b")
    private val flightNoRegex = Regex("(?i)\\b([A-Z0-9]{2}[-\\s]?\\d{3,4})\\b")

    fun analyze(sender: String, body: String, userOverride: SmsCategory?): AnalysisResult {
        val cleanSender = sender.trim()
        val dltMatch = dltSenderRegex.find(cleanSender)
        val senderCode = dltMatch?.groups?.get(1)?.value ?: cleanSender
        val isCommercial = dltMatch != null || (cleanSender.all { it.isDigit() } && cleanSender.length in 4..8)

        val otpMatch = otpRegex.find(body)
        val otp = otpMatch?.groups?.get(1)?.value ?: otpMatch?.groups?.get(2)?.value

        val amt = amountRegex.find(body)?.groups?.get(1)?.value?.replace(",", "")?.toDoubleOrNull()
        val isDebit = debitWords.containsMatchIn(body)
        val isCredit = creditWords.containsMatchIn(body)
        var txn: ExtractedTxn? = null

        if (amt != null && (isDebit || isCredit)) {
            val acct = acctRegex.find(body)?.groups?.get(1)?.value ?: senderCode.take(6)
            val bal = balanceRegex.find(body)?.groups?.get(1)?.value?.replace(",", "")?.toDoubleOrNull()
            val merch = merchantRegex.find(body)?.groups?.get(1)?.value?.trim() ?: senderCode
            txn = ExtractedTxn(
                accountLast4 = acct,
                amount = amt,
                txnType = if (isDebit) "DEBIT" else "CREDIT",
                balance = bal,
                merchant = merch
            )
        }

        val reminder = extractReminder(senderCode, body, amt)

        val category = userOverride ?: when {
            txn != null || otp != null || reminder != null -> SmsCategory.TRANSACTIONS
            spamWords.containsMatchIn(body) -> SmsCategory.SPAM
            !isCommercial -> SmsCategory.PERSONAL
            promoWords.containsMatchIn(body) -> SmsCategory.PROMOTIONS
            else -> SmsCategory.PROMOTIONS
        }

        return AnalysisResult(category, otp, txn, reminder)
    }

    private fun extractReminder(senderCode: String, body: String, amount: Double?): ExtractedReminder? {
        val pnr = pnrRegex.find(body)?.groups?.get(1)?.value
        val trainNo = trainNoRegex.find(body)?.groups?.get(1)?.value
        if (trainNo != null || (pnr != null && body.contains("irctc", ignoreCase = true))) {
            return ExtractedReminder(
                type = "TRAIN",
                title = "Train ${trainNo ?: ""} ${if (pnr != null) "(PNR: $pnr)" else ""}".trim(),
                subtitle = body.take(85).replace("\n", " "),
                eventDate = dueDateRegex.find(body)?.groups?.get(1)?.value ?: "Upcoming Trip"
            )
        }

        if (pnr != null && (body.contains("flight", ignoreCase = true) || body.contains("indigo", ignoreCase = true) || body.contains("air india", ignoreCase = true))) {
            val flight = flightNoRegex.find(body)?.groups?.get(1)?.value ?: ""
            return ExtractedReminder(
                type = "FLIGHT",
                title = "Flight $flight (PNR: $pnr)".trim(),
                subtitle = body.take(85).replace("\n", " "),
                eventDate = dueDateRegex.find(body)?.groups?.get(1)?.value ?: "Upcoming Flight"
            )
        }

        if (billWords.containsMatchIn(body)) {
            val due = dueDateRegex.find(body)?.groups?.get(1)?.value ?: "Due Soon"
            val amtLabel = if (amount != null) "₹${"%.2f".format(amount)}" else "Bill Alert"
            return ExtractedReminder(
                type = "BILL",
                title = "$senderCode • $amtLabel",
                subtitle = "Due: $due",
                eventDate = due
            )
        }
        return null
    }
}
