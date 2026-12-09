package com.personal.smsorganizer

import android.Manifest
import android.annotation.SuppressLint
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.app.role.RoleManager
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var db: LocalSmsDb
    private lateinit var headerTitle: TextView
    private lateinit var backArrowBtn: TextView
    private lateinit var searchIconBtn: TextView
    private lateinit var searchInput: EditText
    private lateinit var pillScroll: HorizontalScrollView
    private lateinit var pillRow: LinearLayout
    private lateinit var creamBanner: LinearLayout
    private lateinit var bannerText: TextView
    private lateinit var listScroll: ScrollView
    private lateinit var listContainer: LinearLayout
    private lateinit var chatReplyBar: LinearLayout
    private lateinit var simSwitchBtn: TextView
    private lateinit var chatReplyInput: EditText
    private lateinit var bottomBar: LinearLayout
    private lateinit var fabButton: View
    private lateinit var bottomNavViews: List<Triple<LinearLayout, TextView, View>>

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val scheduleHandler = Handler(Looper.getMainLooper())
    private var cachedContacts: List<ContactEntry> = emptyList()
    private var activeSims: List<SubscriptionInfo> = emptyList()
    private var selectedSimIndex = 0

    private var mainSection = 0
    private var msgPillIndex = 0
    private var remPillIndex = 0
    private var finPillIndex = 0
    private var viewingArchived = false
    private var activeThreadSender: String? = null
    private var activeThreadName: String? = null
    private var bannerDismissed = false
    private var searchOpen = false
    private var searchQuery = ""
    private var pendingBackupPin = ""
    private var pendingRestorePin = ""

    private val colorBg = Color.parseColor("#000000")
    private val colorSurface = Color.parseColor("#141519")
    private val colorAccent = Color.parseColor("#7E91D8")
    private val colorBorder = Color.parseColor("#2E313A")
    private val colorDivider = Color.parseColor("#1C1E24")
    private val colorTextPrimary = Color.parseColor("#F2F3F7")
    private val colorTextSecondary = Color.parseColor("#9BA0AE")
    private val colorUnreadDot = Color.parseColor("#E57373")
    private val colorCreamBanner = Color.parseColor("#F3E5C8")

    private val scheduleTicker = object : Runnable {
        override fun run() {
            dispatchDueScheduledMessages()
            scheduleHandler.postDelayed(this, 15_000L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        loadSimCards()
        syncAndRefresh(showToast = true)
    }

    private val defaultSmsRoleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { refreshScreen() }

    private val createCloudBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        uri ?: return@registerForActivityResult
        CloudBackupManager.saveCloudTarget(this, uri, pendingBackupPin)
        val ok = CloudBackupManager.syncToSavedCloudUri(this, db)
        refreshScreen()
        Toast.makeText(this, if (ok) "Encrypted Cloud Backup linked & synced!" else "Backup write failed", Toast.LENGTH_SHORT).show()
    }

    private val restoreCloudBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@registerForActivityResult
        val ok = CloudBackupManager.restoreFromUri(this, uri, pendingRestorePin, db)
        refreshScreen()
        Toast.makeText(this, if (ok) "Cloud backup restored!" else "Wrong PIN or invalid backup file", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#171126")
        window.navigationBarColor = colorSurface
        db = LocalSmsDb(this)

        val prefs = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        if (prefs.getBoolean("auto_delete_otp_24h", true)) {
            db.purgeExpiredOtps(24L)
        }

        val root = FrameLayout(this).apply { setBackgroundColor(colorBg) }

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val headerWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#1A122B"), colorBg)
            )
            setPadding(40, 44, 32, 12)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        backArrowBtn = TextView(this).apply {
            text = "←"
            textSize = 24f
            setTextColor(colorTextPrimary)
            setPadding(0, 4, 28, 4)
            visibility = View.GONE
            setOnClickListener {
                if (activeThreadSender != null) {
                    activeThreadSender = null
                    activeThreadName = null
                } else if (viewingArchived) {
                    viewingArchived = false
                }
                refreshScreen()
            }
        }
        headerTitle = TextView(this).apply {
            text = "Messages"
            textSize = 26f
            setTextColor(colorTextPrimary)
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        searchIconBtn = TextView(this).apply {
            text = "⌕"
            textSize = 26f
            setTextColor(colorTextPrimary)
            setPadding(24, 4, 24, 4)
            setOnClickListener {
                searchOpen = !searchOpen
                searchInput.visibility = if (searchOpen) View.VISIBLE else View.GONE
                if (!searchOpen) {
                    searchInput.setText("")
                    searchQuery = ""
                }
                refreshScreen()
            }
        }
        val menuBtn = TextView(this).apply {
            text = "⋮"
            textSize = 22f
            setTextColor(colorTextPrimary)
            setPadding(20, 4, 12, 4)
            setOnClickListener { showOverflowMenu() }
        }
        topBar.addView(backArrowBtn)
        topBar.addView(headerTitle)
        topBar.addView(searchIconBtn)
        topBar.addView(menuBtn)
        headerWrapper.addView(topBar)

        searchInput = EditText(this).apply {
            hint = "Search messages, contacts, or senders..."
            setHintTextColor(colorTextSecondary)
            setTextColor(colorTextPrimary)
            visibility = View.GONE
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString() ?: ""
                    renderBodyOnly()
                }
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            })
        }
        headerWrapper.addView(searchInput)

        pillScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 22, 0, 8)
        }
        pillRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pillScroll.addView(pillRow)
        headerWrapper.addView(pillScroll)
        mainCol.addView(headerWrapper)

        creamBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(36, 28, 28, 28)
            background = GradientDrawable().apply {
                cornerRadius = 28f
                setColor(colorCreamBanner)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(36, 8, 36, 12)
            }
            setOnClickListener { openCloudBackupDialog() }
        }
        bannerText = TextView(this).apply {
            text = "Protect your SMS history & Finance Passbook. Tap here to link your encrypted Google Drive auto-backup."
            textSize = 14f
            setTextColor(Color.parseColor("#241E14"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBannerBtn = TextView(this).apply {
            text = "✕"
            textSize = 16f
            setTextColor(Color.parseColor("#3B3222"))
            setPadding(20, 0, 4, 8)
            setOnClickListener {
                bannerDismissed = true
                creamBanner.visibility = View.GONE
            }
        }
        creamBanner.addView(bannerText)
        creamBanner.addView(closeBannerBtn)
        mainCol.addView(creamBanner)

        listScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 8, 36, 180)
        }
        listScroll.addView(listContainer)
        mainCol.addView(listScroll)

        chatReplyBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(colorSurface)
            setPadding(24, 16, 24, 20)
            visibility = View.GONE
        }
        simSwitchBtn = TextView(this).apply {
            text = "SIM 1"
            textSize = 12f
            setTextColor(colorAccent)
            setTypeface(null, Typeface.BOLD)
            setPadding(20, 14, 20, 14)
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setStroke(2, colorBorder)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, 0, 16, 0)
            }
            setOnClickListener {
                if (activeSims.size > 1) {
                    selectedSimIndex = (selectedSimIndex + 1) % activeSims.size
                    updateSimButtonLabel()
                }
            }
        }
        chatReplyInput = EditText(this).apply {
            hint = "Text message"
            setHintTextColor(colorTextSecondary)
            setTextColor(colorTextPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val scheduleReplyBtn = TextView(this).apply {
            text = "🕒"
            textSize = 18f
            setPadding(18, 12, 18, 12)
            setOnClickListener {
                val dest = activeThreadSender ?: return@setOnClickListener
                val msg = chatReplyInput.text.toString().trim()
                if (msg.isNotEmpty()) {
                    openSchedulePicker(dest, activeThreadName ?: dest, msg) {
                        chatReplyInput.setText("")
                    }
                } else {
                    Toast.makeText(this@MainActivity, "Type a message first to schedule it", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val sendReplyBtn = TextView(this).apply {
            text = "Send"
            textSize = 14f
            setTextColor(Color.parseColor("#0D101B"))
            setTypeface(null, Typeface.BOLD)
            setPadding(30, 18, 30, 18)
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(colorAccent)
            }
            setOnClickListener {
                val dest = activeThreadSender ?: return@setOnClickListener
                val msg = chatReplyInput.text.toString().trim()
                if (msg.isNotEmpty()) {
                    sendSms(dest, msg, getSelectedSubId())
                    chatReplyInput.setText("")
                    renderBodyOnly()
                }
            }
        }
        chatReplyBar.addView(simSwitchBtn)
        chatReplyBar.addView(chatReplyInput)
        chatReplyBar.addView(scheduleReplyBtn)
        chatReplyBar.addView(sendReplyBtn)
        mainCol.addView(chatReplyBar)

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(colorSurface)
            setPadding(0, 18, 0, 22)
        }
        val labels = listOf("Messages", "Reminders", "Finance")
        bottomNavViews = labels.mapIndexed { idx, label ->
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    mainSection = idx
                    activeThreadSender = null
                    viewingArchived = false
                    refreshScreen()
                }
            }
            val iconCanvas = NavIconView(this, idx).apply {
                layoutParams = LinearLayout.LayoutParams(68, 56)
            }
            val labelView = TextView(this).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(0, 6, 0, 6)
            }
            val indicator = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(44, 6)
                background = GradientDrawable().apply {
                    cornerRadius = 6f
                    setColor(colorAccent)
                }
            }
            col.addView(iconCanvas)
            col.addView(labelView)
            col.addView(indicator)
            bottomBar.addView(col)
            Triple(col, labelView, indicator)
        }
        mainCol.addView(bottomBar)
        root.addView(mainCol)

        fabButton = TextView(this).apply {
            text = "✎"
            textSize = 22f
            setTextColor(Color.parseColor("#0E1220"))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = 42f
                setColor(colorAccent)
            }
            layoutParams = FrameLayout.LayoutParams(148, 148).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                setMargins(0, 0, 48, 210)
            }
            setOnClickListener {
                if (mainSection == 1) openAddReminderDialog()
                else openComposeSmsDialog()
            }
        }
        root.addView(fabButton)

        setContentView(root)
        requestAppPermissions()
        scheduleHandler.post(scheduleTicker)
    }

    override fun onDestroy() {
        super.onDestroy()
        scheduleHandler.removeCallbacks(scheduleTicker)
    }

    override fun onResume() {
        super.onResume()
        loadSimCards()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED) {
            syncAndRefresh(showToast = false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun loadSimCards() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            val subMgr = getSystemService(SubscriptionManager::class.java)
            activeSims = subMgr?.activeSubscriptionInfoList.orEmpty()
        }
        updateSimButtonLabel()
    }

    private fun updateSimButtonLabel() {
        if (activeSims.size <= 1) {
            simSwitchBtn.visibility = View.GONE
        } else {
            simSwitchBtn.visibility = View.VISIBLE
            val info = activeSims[selectedSimIndex % activeSims.size]
            val carrier = info.carrierName?.toString()?.take(8) ?: "SIM ${info.simSlotIndex + 1}"
            simSwitchBtn.text = "SIM ${info.simSlotIndex + 1} • $carrier"
        }
    }

    private fun getSelectedSubId(): Int {
        return if (activeSims.isNotEmpty()) activeSims[selectedSimIndex % activeSims.size].subscriptionId else -1
    }

    private fun refreshScreen() {
        val inThread = (mainSection == 0 && activeThreadSender != null)
        backArrowBtn.visibility = if (inThread || viewingArchived) View.VISIBLE else View.GONE
        pillScroll.visibility = if (inThread || viewingArchived) View.GONE else View.VISIBLE
        searchIconBtn.visibility = if (mainSection == 0 && !inThread) View.VISIBLE else View.GONE
        bottomBar.visibility = if (inThread) View.GONE else View.VISIBLE
        chatReplyBar.visibility = if (inThread) View.VISIBLE else View.GONE
        fabButton.visibility = if (inThread || viewingArchived || mainSection == 2) View.GONE else View.VISIBLE
        (fabButton as TextView).text = if (mainSection == 1) "+" else "✎"

        headerTitle.text = when {
            inThread -> (activeThreadName ?: activeThreadSender)
            viewingArchived -> "Archived"
            else -> listOf("Messages", "Reminders", "Finance")[mainSection]
        }

        val hasCloud = CloudBackupManager.getSavedCloudUri(this) != null
        creamBanner.visibility = if (!inThread && !viewingArchived && mainSection == 0 && !bannerDismissed && !hasCloud) View.VISIBLE else View.GONE

        bottomNavViews.forEachIndexed { idx, (col, labelView, indicator) ->
            val active = idx == mainSection
            (col.getChildAt(0) as NavIconView).isActive = active
            col.getChildAt(0).invalidate()
            labelView.setTextColor(if (active) colorAccent else colorTextSecondary)
            labelView.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            indicator.visibility = if (active) View.VISIBLE else View.INVISIBLE
        }

        if (!inThread && !viewingArchived) renderPills()
        renderBodyOnly()
    }

    private fun renderPills() {
        pillRow.removeAllViews()
        when (mainSection) {
            0 -> {
                val pills = listOf(
                    Triple("Personal", false, 0),
                    Triple("Transactions", db.hasUnread(SmsCategory.TRANSACTIONS), 1),
                    Triple("Promotions", db.hasUnread(SmsCategory.PROMOTIONS), 2),
                    Triple("Starred", false, 3),
                    Triple("Spam", db.hasUnread(SmsCategory.SPAM), 4)
                )
                pills.forEach { (label, dot, index) ->
                    pillRow.addView(makePill(label, msgPillIndex == index, dot) {
                        msgPillIndex = index
                        refreshScreen()
                    })
                }
            }
            1 -> {
                listOf("All Reminders", "History").forEachIndexed { index, label ->
                    pillRow.addView(makePill(label, remPillIndex == index, false) {
                        remPillIndex = index
                        refreshScreen()
                    })
                }
            }
            2 -> {
                listOf("Accounts", "Transactions").forEachIndexed { index, label ->
                    pillRow.addView(makePill(label, finPillIndex == index, false) {
                        finPillIndex = index
                        refreshScreen()
                    })
                }
            }
        }
    }

    private fun makePill(label: String, active: Boolean, showDot: Boolean, onClick: () -> Unit): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(42, 20, 42, 20)
            background = GradientDrawable().apply {
                cornerRadius = 999f
                if (active) setColor(colorAccent)
                else {
                    setColor(Color.TRANSPARENT)
                    setStroke(2, colorBorder)
                }
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, 0, 20, 0)
            }
            setOnClickListener { onClick() }
        }
        box.addView(TextView(this).apply {
            text = label
            textSize = 14f
            setTextColor(if (active) Color.parseColor("#0D101B") else colorTextPrimary)
            setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        })
        if (showDot && !active) {
            box.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(14, 14).apply { setMargins(12, 0, 0, 12) }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(colorUnreadDot)
                }
            })
        }
        return box
    }

    private fun renderBodyOnly() {
        listContainer.removeAllViews()
        when {
            mainSection == 0 && activeThreadSender != null -> renderThreadMessages(activeThreadSender!!)
            mainSection == 0 -> renderGroupedThreads()
            mainSection == 1 -> renderRemindersList()
            else -> renderFinanceList()
        }
    }

    private fun renderGroupedThreads() {
        val rows = if (viewingArchived) {
            db.getGroupedThreads(null, false, searchQuery, archivedOnly = true)
        } else {
            when (msgPillIndex) {
                0 -> db.getGroupedThreads(SmsCategory.PERSONAL, false, searchQuery)
                1 -> db.getGroupedThreads(SmsCategory.TRANSACTIONS, false, searchQuery)
                2 -> db.getGroupedThreads(SmsCategory.PROMOTIONS, false, searchQuery)
                3 -> db.getGroupedThreads(null, true, searchQuery)
                else -> db.getGroupedThreads(SmsCategory.SPAM, false, searchQuery)
            }
        }

        if (rows.isEmpty()) {
            listContainer.addView(makeCactusEmptyState(if (viewingArchived) "No archived chats" else "No messages here yet"))
            return
        }

        val fmt = SimpleDateFormat("dd MMM", Locale.getDefault())
        val avatarColors = listOf("#2D1E40", "#13363A", "#3A2229", "#1F2D42", "#2C331E")

        rows.forEach { thread ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 26, 0, 26)
                setOnClickListener {
                    db.markThreadRead(thread.sender, true)
                    activeThreadSender = thread.sender
                    activeThreadName = thread.displayName
                    refreshScreen()
                }
                setOnLongClickListener {
                    openThreadActionsDialog(thread)
                    true
                }
            }

            val isCommercial = thread.sender.contains("-") || thread.displayName.all { it.isDigit() }
            val badgeText = if (isCommercial) "#" else thread.displayName.firstOrNull()?.uppercase() ?: "?"
            val bgHex = avatarColors[Math.abs(thread.sender.hashCode()) % avatarColors.size]

            val avatar = TextView(this).apply {
                text = badgeText
                textSize = 17f
                setTextColor(colorAccent)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(bgHex))
                }
                layoutParams = LinearLayout.LayoutParams(112, 112).apply { setMargins(0, 0, 32, 0) }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val topLine = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            topLine.addView(TextView(this).apply {
                val pinPrefix = if (thread.isPinned) "📌 " else ""
                val star = if (thread.hasStarred) "★ " else ""
                text = "$pinPrefix$star${thread.displayName}"
                textSize = 16f
                setTextColor(colorTextPrimary)
                setTypeface(null, if (thread.unreadCount > 0) Typeface.BOLD else Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            topLine.addView(TextView(this).apply {
                text = fmt.format(Date(thread.lastTimestamp))
                textSize = 12f
                setTextColor(if (thread.unreadCount > 0) colorAccent else colorTextSecondary)
            })
            textCol.addView(topLine)

            val previewLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 6, 0, 0)
            }
            previewLine.addView(TextView(this).apply {
                text = thread.lastBody.replace("\n", " ")
                textSize = 14f
                setTextColor(if (thread.unreadCount > 0) colorTextPrimary else colorTextSecondary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (thread.unreadCount > 0) {
                previewLine.addView(TextView(this).apply {
                    text = "${thread.unreadCount}"
                    textSize = 11f
                    setTextColor(Color.parseColor("#0D101B"))
                    setTypeface(null, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(16, 4, 16, 4)
                    background = GradientDrawable().apply {
                        cornerRadius = 999f
                        setColor(colorAccent)
                    }
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        setMargins(14, 0, 0, 0)
                    }
                })
            }
            textCol.addView(previewLine)

            if (thread.otp != null) {
                textCol.addView(TextView(this).apply {
                    text = "Copy ${thread.otp}"
                    textSize = 12f
                    setTextColor(Color.parseColor("#0D101B"))
                    setTypeface(null, Typeface.BOLD)
                    setPadding(24, 10, 24, 10)
                    background = GradientDrawable().apply {
                        cornerRadius = 999f
                        setColor(colorAccent)
                    }
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        setMargins(0, 12, 0, 0)
                    }
                    setOnClickListener {
                        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("OTP", thread.otp))
                        Toast.makeText(this@MainActivity, "Copied ${thread.otp}", Toast.LENGTH_SHORT).show()
                    }
                })
            }

            row.addView(avatar)
            row.addView(textCol)
            listContainer.addView(row)

            listContainer.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 2).apply { setMargins(144, 0, 0, 0) }
                setBackgroundColor(colorDivider)
            })
        }
    }

    private fun renderThreadMessages(sender: String) {
        val msgs = db.getMessagesForSender(sender)
        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())

        msgs.forEach { sms ->
            val wrapper = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = if (sms.isOutgoing) Gravity.END else Gravity.START
                setPadding(0, 10, 0, 10)
            }
            val bubble = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(30, 22, 30, 22)
                background = GradientDrawable().apply {
                    cornerRadius = 28f
                    setColor(if (sms.isOutgoing) Color.parseColor("#253052") else colorSurface)
                }
                setOnLongClickListener {
                    val opts = arrayOf(
                        if (sms.isStarred) "Unstar Message" else "Star Message",
                        "Copy Text"
                    )
                    AlertDialog.Builder(this@MainActivity)
                        .setItems(opts) { _, which ->
                            if (which == 0) {
                                db.toggleStar(sms.id, !sms.isStarred)
                                renderBodyOnly()
                            } else {
                                val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cb.setPrimaryClip(ClipData.newPlainText("SMS", sms.body))
                                Toast.makeText(this@MainActivity, "Copied message", Toast.LENGTH_SHORT).show()
                            }
                        }.show()
                    true
                }
            }
            bubble.addView(TextView(this).apply {
                text = sms.body
                textSize = 15f
                setTextColor(colorTextPrimary)
            })
            bubble.addView(TextView(this).apply {
                val star = if (sms.isStarred) " ★" else ""
                text = "${fmt.format(Date(sms.timestamp))}$star"
                textSize = 11f
                setTextColor(colorTextSecondary)
                setPadding(0, 8, 0, 0)
            })
            wrapper.addView(bubble)
            listContainer.addView(wrapper)
        }
        listScroll.post { listScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun renderRemindersList() {
        val items = db.getReminders(history = (remPillIndex == 1))
        if (items.isEmpty()) {
            listContainer.addView(makeCactusEmptyState("No reminders in sight"))
            return
        }

        items.forEach { rem ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 28, 32, 28)
                background = GradientDrawable().apply {
                    cornerRadius = 28f
                    setColor(colorSurface)
                    setStroke(2, colorBorder)
                }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(0, 12, 0, 12)
                }
            }
            card.addView(TextView(this).apply {
                text = "${rem.type}  •  ${rem.eventDate}"
                textSize = 12f
                setTextColor(colorAccent)
                setTypeface(null, Typeface.BOLD)
            })
            card.addView(TextView(this).apply {
                text = rem.title
                textSize = 17f
                setTextColor(colorTextPrimary)
                setTypeface(null, Typeface.BOLD)
                setPadding(0, 8, 0, 4)
            })
            card.addView(TextView(this).apply {
                text = rem.subtitle
                textSize = 13f
                setTextColor(colorTextSecondary)
            })
            if (!rem.isDone) {
                card.addView(TextView(this).apply {
                    text = "Mark Done"
                    textSize = 13f
                    setTextColor(Color.parseColor("#0D101B"))
                    setTypeface(null, Typeface.BOLD)
                    setPadding(28, 12, 28, 12)
                    background = GradientDrawable().apply {
                        cornerRadius = 999f
                        setColor(colorAccent)
                    }
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        setMargins(0, 16, 0, 0)
                    }
                    setOnClickListener {
                        db.dismissReminder(rem.id)
                        refreshScreen()
                    }
                })
            }
            listContainer.addView(card)
        }
    }

    private fun renderFinanceList() {
        val (debit, credit) = db.getPassbookTotals()
        val summary = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 32, 36, 32)
            background = GradientDrawable().apply {
                cornerRadius = 32f
                setColor(colorSurface)
                setStroke(2, colorBorder)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, 12, 0, 20)
            }
        }
        summary.addView(TextView(this).apply {
            text = "Passbook Overview"
            textSize = 13f
            setTextColor(colorAccent)
            setTypeface(null, Typeface.BOLD)
        })
        summary.addView(TextView(this).apply {
            text = "Spent: ₹${"%.2f".format(debit)}   •   Received: ₹${"%.2f".format(credit)}"
            textSize = 17f
            setTextColor(colorTextPrimary)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 10, 0, 0)
        })
        listContainer.addView(summary)

        if (finPillIndex == 0) {
            val accounts = db.getAccountSummaries()
            if (accounts.isEmpty()) {
                listContainer.addView(makeCactusEmptyState("No bank or UPI accounts detected yet"))
                return
            }
            accounts.forEach { acc ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(32, 28, 32, 28)
                    background = GradientDrawable().apply {
                        cornerRadius = 28f
                        setColor(colorSurface)
                    }
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        setMargins(0, 10, 0, 10)
                    }
                }
                card.addView(TextView(this).apply {
                    text = "A/C ••${acc.account}"
                    textSize = 16f
                    setTextColor(colorTextPrimary)
                    setTypeface(null, Typeface.BOLD)
                })
                val balStr = if (acc.latestBalance != null) "Available Balance: ₹${"%.2f".format(acc.latestBalance)}" else "Available Balance: N/A"
                card.addView(TextView(this).apply {
                    text = "$balStr\nTotal Debited: ₹${"%.2f".format(acc.totalSpent)}"
                    textSize = 13f
                    setTextColor(colorTextSecondary)
                    setPadding(0, 8, 0, 0)
                })
                listContainer.addView(card)
            }
        } else {
            val txns = db.getRecentTransactions()
            if (txns.isEmpty()) {
                listContainer.addView(makeCactusEmptyState("No transactions recorded yet"))
                return
            }
            val fmt = SimpleDateFormat("dd MMM", Locale.getDefault())
            txns.forEach { t ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(28, 24, 28, 24)
                    background = GradientDrawable().apply {
                        cornerRadius = 24f
                        setColor(colorSurface)
                    }
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        setMargins(0, 8, 0, 8)
                    }
                }
                val left = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                left.addView(TextView(this).apply {
                    text = t.merchant
                    textSize = 15f
                    setTextColor(colorTextPrimary)
                    setTypeface(null, Typeface.BOLD)
                })
                left.addView(TextView(this).apply {
                    text = "A/C ••${t.accountLast4}  •  ${fmt.format(Date(t.timestamp))}"
                    textSize = 12f
                    setTextColor(colorTextSecondary)
                })
                val right = TextView(this).apply {
                    val sign = if (t.txnType == "DEBIT") "-" else "+"
                    text = "$sign₹${"%.2f".format(t.amount)}"
                    textSize = 15f
                    setTextColor(if (t.txnType == "DEBIT") Color.parseColor("#E57373") else Color.parseColor("#81C784"))
                    setTypeface(null, Typeface.BOLD)
                }
                card.addView(left)
                card.addView(right)
                listContainer.addView(card)
            }
        }
    }

    private fun makeCactusEmptyState(message: String): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, 220, 0, 120)
            addView(CactusArtView(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(340, 340)
            })
            addView(TextView(this@MainActivity).apply {
                text = message
                textSize = 16f
                setTextColor(colorTextSecondary)
                gravity = Gravity.CENTER
                setPadding(0, 24, 0, 0)
            })
        }
    }

    private fun showOverflowMenu() {
        val prefs = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val otpAutoDelete = prefs.getBoolean("auto_delete_otp_24h", true)
        val scheduledCount = db.getScheduledSmsList().size

        val options = arrayOf(
            "Mark All Read in Current Tab",
            "Scheduled Messages ($scheduledCount)",
            "Archived Chats",
            "Blocked Senders",
            "Cloud Backup & Restore (Google Drive)",
            "Set as Default SMS App",
            "Sync All Old SMS & Contacts Now",
            "Auto-Delete OTPs after 24h: ${if (otpAutoDelete) "ON" else "OFF"}"
        )
        AlertDialog.Builder(this)
            .setTitle("SMS Organizer")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val cat = when (msgPillIndex) {
                            1 -> SmsCategory.TRANSACTIONS
                            2 -> SmsCategory.PROMOTIONS
                            4 -> SmsCategory.SPAM
                            else -> SmsCategory.PERSONAL
                        }
                        db.markAllReadInCategory(cat)
                        refreshScreen()
                        Toast.makeText(this, "Marked all as read", Toast.LENGTH_SHORT).show()
                    }
                    1 -> openScheduledSmsDialog()
                    2 -> {
                        mainSection = 0
                        activeThreadSender = null
                        viewingArchived = true
                        refreshScreen()
                    }
                    3 -> openBlockedSendersDialog()
                    4 -> openCloudBackupDialog()
                    5 -> promptDefaultSmsApp()
                    6 -> syncAndRefresh(showToast = true)
                    7 -> {
                        val next = !otpAutoDelete
                        prefs.edit().putBoolean("auto_delete_otp_24h", next).apply()
                        if (next) db.purgeExpiredOtps(24L)
                        refreshScreen()
                        Toast.makeText(this, "24h OTP auto-delete: ${if (next) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
                    }
                }
            }.show()
    }

    private fun openThreadActionsDialog(thread: ThreadSummary) {
        val actions = arrayOf(
            if (thread.isPinned) "Unpin Conversation" else "Pin to Top",
            if (viewingArchived) "Unarchive Conversation" else "Archive Conversation",
            if (thread.unreadCount > 0) "Mark as Read" else "Mark as Unread",
            "Move to Personal / Transactions / Promotions / Spam",
            "Block Sender",
            "Delete Conversation"
        )
        AlertDialog.Builder(this)
            .setTitle(thread.displayName)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        db.togglePinThread(thread.sender)
                        refreshScreen()
                    }
                    1 -> {
                        db.setThreadArchived(thread.sender, !viewingArchived)
                        refreshScreen()
                        Toast.makeText(this, if (viewingArchived) "Unarchived" else "Archived", Toast.LENGTH_SHORT).show()
                    }
                    2 -> {
                        db.markThreadRead(thread.sender, thread.unreadCount > 0)
                        refreshScreen()
                    }
                    3 -> openMoveSenderDialog(thread.sender, thread.displayName)
                    4 -> {
                        db.setBlocked(thread.sender, true)
                        refreshScreen()
                        Toast.makeText(this, "Blocked ${thread.displayName}", Toast.LENGTH_SHORT).show()
                    }
                    5 -> {
                        AlertDialog.Builder(this)
                            .setTitle("Delete Conversation?")
                            .setMessage("Delete all messages from ${thread.displayName} in SMS Organizer?")
                            .setPositiveButton("Delete") { _, _ ->
                                db.deleteThread(thread.sender)
                                refreshScreen()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
            }.show()
    }

    private fun openBlockedSendersDialog() {
        val blocked = db.getBlockedSenders()
        if (blocked.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Blocked Senders")
                .setMessage("No blocked senders yet. Long-press any chat thread and select 'Block Sender' to block unwanted numbers.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Blocked Senders (Tap to Unblock)")
            .setItems(blocked.toTypedArray()) { _, which ->
                val target = blocked[which]
                db.setBlocked(target, false)
                refreshScreen()
                Toast.makeText(this, "Unblocked $target", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openScheduledSmsDialog() {
        val list = db.getScheduledSmsList()
        if (list.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Scheduled Messages")
                .setMessage("No scheduled messages queued. Tap the clock icon (🕒) when composing or replying to schedule an SMS.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
        val labels = list.map { "${it.displayName} • ${fmt.format(Date(it.scheduledTime))}\n\"${it.body}\"" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Scheduled Messages (Tap to Cancel)")
            .setItems(labels) { _, which ->
                db.deleteScheduledSms(list[which].id)
                Toast.makeText(this, "Scheduled message cancelled", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openSchedulePicker(recipient: String, displayName: String, body: String, onScheduled: () -> Unit) {
        val cal = Calendar.getInstance()
        DatePickerDialog(this, { _, year, month, day ->
            TimePickerDialog(this, { _, hour, minute ->
                cal.set(year, month, day, hour, minute, 0)
                if (cal.timeInMillis <= System.currentTimeMillis()) {
                    Toast.makeText(this, "Choose a future time", Toast.LENGTH_SHORT).show()
                } else {
                    db.addScheduledSms(recipient, displayName, body, cal.timeInMillis, getSelectedSubId())
                    val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
                    Toast.makeText(this, "Scheduled for ${fmt.format(cal.time)}", Toast.LENGTH_LONG).show()
                    onScheduled()
                }
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), false).show()
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun dispatchDueScheduledMessages() {
        val now = System.currentTimeMillis()
        val due = db.getScheduledSmsList().filter { it.scheduledTime <= now }
        for (item in due) {
            sendSms(item.recipient, item.body, item.subscriptionId)
            db.deleteScheduledSms(item.id)
        }
        if (due.isNotEmpty()) refreshScreen()
    }

    private fun openCloudBackupDialog() {
        val lastSync = CloudBackupManager.getLastSyncTime(this)
        val syncLabel = if (lastSync == 0L) "Not linked yet"
        else "Last synced: ${SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(Date(lastSync))}"

        AlertDialog.Builder(this)
            .setTitle("Encrypted Cloud Backup")
            .setMessage("Backs up chats, Finance Passbook, and Reminders directly to your Google Drive using AES-256 encryption.\n\nStatus: $syncLabel")
            .setPositiveButton("Link / Back Up to Google Drive") { _, _ ->
                promptPinAndLaunch(isRestore = false)
            }
            .setNeutralButton("Restore from Google Drive") { _, _ ->
                promptPinAndLaunch(isRestore = true)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun promptPinAndLaunch(isRestore: Boolean) {
        val pinInput = EditText(this).apply {
            hint = "Enter 4–8 digit encryption PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle(if (isRestore) "Enter Backup PIN to Restore" else "Set Backup Encryption PIN")
            .setView(pinInput)
            .setPositiveButton("Continue") { _, _ ->
                val pin = pinInput.text.toString().trim()
                if (isRestore) {
                    pendingRestorePin = pin
                    restoreCloudBackupLauncher.launch(arrayOf("application/json"))
                } else {
                    pendingBackupPin = pin
                    createCloudBackupLauncher.launch("sms_organizer_encrypted_backup.json")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptDefaultSmsApp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_SMS) && !roleManager.isRoleHeld(RoleManager.ROLE_SMS)) {
                defaultSmsRoleLauncher.launch(roleManager.createRequestRoleIntent(RoleManager.ROLE_SMS))
                return
            }
        }
        val intent = Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).apply {
            putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
        }
        defaultSmsRoleLauncher.launch(intent)
    }

    private fun openComposeSmsDialog() {
        if (cachedContacts.isEmpty()) {
            cachedContacts = db.loadAllContacts()
        }

        val rootBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 24, 44, 12)
        }

        val toInput = EditText(this).apply {
            hint = "Search contact name or enter phone number"
            inputType = InputType.TYPE_CLASS_TEXT
        }

        val contactCountLabel = TextView(this).apply {
            text = if (cachedContacts.isEmpty()) "No contacts loaded (allow Contacts permission)"
            else "All Contacts (${cachedContacts.size})"
            textSize = 12f
            setTextColor(colorAccent)
            setPadding(4, 14, 4, 8)
        }

        val contactScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 420)
        }
        val contactListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        contactScroll.addView(contactListLayout)

        val msgInput = EditText(this).apply {
            hint = "Write your message..."
            setPadding(0, 20, 0, 12)
        }

        var selectedNumber = ""

        fun renderContactMatches(filter: String) {
            contactListLayout.removeAllViews()
            val q = filter.trim().lowercase()
            val matches = if (q.isEmpty()) {
                cachedContacts
            } else {
                cachedContacts.filter {
                    it.name.lowercase().contains(q) || it.phone.contains(q)
                }
            }

            if (matches.isEmpty()) {
                contactListLayout.addView(TextView(this).apply {
                    text = if (q.isNotEmpty()) "Send directly to \"$filter\"" else "No contacts found"
                    textSize = 14f
                    setTextColor(colorTextSecondary)
                    setPadding(8, 20, 8, 20)
                })
                return
            }

            matches.forEach { contact ->
                val itemRow = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(12, 18, 12, 18)
                    setOnClickListener {
                        selectedNumber = contact.phone
                        toInput.setText("${contact.name} (${contact.phone})")
                        toInput.setSelection(toInput.text.length)
                        msgInput.requestFocus()
                    }
                }
                itemRow.addView(TextView(this).apply {
                    text = contact.name
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                })
                itemRow.addView(TextView(this).apply {
                    text = contact.phone
                    textSize = 13f
                    setTextColor(colorTextSecondary)
                })
                contactListLayout.addView(itemRow)
                contactListLayout.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
                    setBackgroundColor(colorBorder)
                })
            }
        }

        toInput.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString().orEmpty()
                if (!text.contains("(")) {
                    selectedNumber = text.trim()
                    renderContactMatches(text)
                }
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        renderContactMatches("")

        rootBox.addView(toInput)
        rootBox.addView(contactCountLabel)
        rootBox.addView(contactScroll)
        rootBox.addView(msgInput)

        AlertDialog.Builder(this)
            .setTitle("New Message")
            .setView(rootBox)
            .setPositiveButton("Send Now") { _, _ ->
                val rawTo = if (selectedNumber.isNotEmpty()) selectedNumber else toInput.text.toString().trim()
                val body = msgInput.text.toString().trim()
                if (rawTo.isNotEmpty() && body.isNotEmpty()) {
                    sendSms(rawTo, body, getSelectedSubId())
                    activeThreadSender = db.normalizeAddress(rawTo)
                    activeThreadName = db.resolveContactName(rawTo)
                    refreshScreen()
                }
            }
            .setNeutralButton("Schedule") { _, _ ->
                val rawTo = if (selectedNumber.isNotEmpty()) selectedNumber else toInput.text.toString().trim()
                val body = msgInput.text.toString().trim()
                if (rawTo.isNotEmpty() && body.isNotEmpty()) {
                    openSchedulePicker(rawTo, db.resolveContactName(rawTo), body) {}
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openAddReminderDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val titleInput = EditText(this).apply { hint = "Reminder title (e.g. Pay Electricity Bill)" }
        val dateInput = EditText(this).apply { hint = "Date / Time (e.g. 15 Dec, 6:00 PM)" }
        box.addView(titleInput)
        box.addView(dateInput)

        AlertDialog.Builder(this)
            .setTitle("Add Reminder")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val t = titleInput.text.toString().trim()
                val d = dateInput.text.toString().trim().ifEmpty { "Upcoming" }
                if (t.isNotEmpty()) {
                    db.addManualReminder(t, "Manual Reminder", d)
                    remPillIndex = 0
                    refreshScreen()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openMoveSenderDialog(sender: String, displayName: String) {
        val labels = arrayOf("Personal (Always)", "Transactions (Always)", "Promotions (Always)", "Spam (Always)")
        AlertDialog.Builder(this)
            .setTitle("Move $displayName to")
            .setItems(labels) { _, which ->
                db.setSenderRuleAndMove(sender, SmsCategory.values()[which])
                refreshScreen()
            }.show()
    }

    private fun sendSms(destination: String, message: String, subId: Int = -1) {
        try {
            val mgr = if (subId != -1 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(SmsManager::class.java).createForSubscriptionId(subId)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(SmsManager::class.java)
            } else if (subId != -1) {
                @Suppress("DEPRECATION") SmsManager.getSmsManagerForSubscriptionId(subId)
            } else {
                @Suppress("DEPRECATION") SmsManager.getDefault()
            }

            val parts = mgr.divideMessage(message)
            if (parts.size > 1) {
                mgr.sendMultipartTextMessage(destination, null, parts, null, null)
            } else {
                mgr.sendTextMessage(destination, null, message, null, null)
            }

            val now = System.currentTimeMillis()
            db.ingestSms(destination, message, now, isRead = true, isOutgoing = true)
            CloudBackupManager.syncToSavedCloudUri(this, db)
            Toast.makeText(this, "Sent", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun requestAppPermissions() {
        val perms = mutableListOf(
            Manifest.permission.READ_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = perms.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            loadSimCards()
            syncAndRefresh(showToast = false)
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun syncAndRefresh(showToast: Boolean) {
        if (showToast) {
            Toast.makeText(this, "Importing all SMS & contacts...", Toast.LENGTH_SHORT).show()
        }
        bgExecutor.execute {
            val contacts = db.loadAllContacts()
            val count = if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED) {
                db.syncFromDeviceInbox(this)
            } else 0

            runOnUiThread {
                cachedContacts = contacts
                refreshScreen()
                if (showToast) {
                    Toast.makeText(this, "Synced $count SMS & ${contacts.size} contacts", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}

class NavIconView(context: Context, private val tabType: Int) : View(context) {
    var isActive: Boolean = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val activeColor = Color.parseColor("#7E91D8")
        val inactiveColor = Color.parseColor("#9BA0AE")

        when (tabType) {
            0 -> {
                paint.style = if (isActive) Paint.Style.FILL else Paint.Style.STROKE
                paint.strokeWidth = 4f
                paint.color = if (isActive) activeColor else inactiveColor
                canvas.drawCircle(cx, cy, 20f, paint)
                paint.color = if (isActive) Color.parseColor("#141519") else inactiveColor
                paint.strokeWidth = 3.5f
                canvas.drawLine(cx - 8f, cy - 4f, cx + 8f, cy - 4f, paint)
                canvas.drawLine(cx - 8f, cy + 4f, cx + 4f, cy + 4f, paint)
            }
            1 -> {
                paint.style = if (isActive) Paint.Style.FILL else Paint.Style.STROKE
                paint.strokeWidth = 4f
                paint.color = if (isActive) activeColor else inactiveColor
                val path = Path().apply {
                    moveTo(cx - 16f, cy + 12f)
                    lineTo(cx + 16f, cy + 12f)
                    lineTo(cx + 12f, cy - 4f)
                    arcTo(RectF(cx - 12f, cy - 18f, cx + 12f, cy + 6f), 0f, -180f, false)
                    close()
                }
                canvas.drawPath(path, paint)
                canvas.drawCircle(cx, cy + 17f, 4f, paint)
            }
            2 -> {
                paint.style = if (isActive) Paint.Style.FILL else Paint.Style.STROKE
                paint.strokeWidth = 4f
                paint.color = if (isActive) activeColor else inactiveColor
                canvas.drawRoundRect(RectF(cx - 20f, cy - 14f, cx + 20f, cy + 14f), 6f, 6f, paint)
                paint.color = if (isActive) Color.parseColor("#141519") else inactiveColor
                canvas.drawLine(cx - 20f, cy - 4f, cx + 20f, cy - 4f, paint)
            }
        }
    }
}

class CactusArtView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = Color.parseColor("#1F222B")
        canvas.drawCircle(cx, cy, 130f, paint)
        canvas.drawCircle(cx, cy, 98f, paint)

        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            cx, cy - 120f, cx, cy + 110f,
            Color.parseColor("#7E91D8"), Color.parseColor("#AEE2FF"), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(RectF(cx - 26f, cy - 115f, cx + 26f, cy + 110f), 26f, 26f, paint)
        canvas.drawRoundRect(RectF(cx - 72f, cy - 55f, cx - 26f, cy - 22f), 16f, 16f, paint)
        canvas.drawRoundRect(RectF(cx - 72f, cy - 85f, cx - 44f, cy - 22f), 14f, 14f, paint)
        canvas.drawRoundRect(RectF(cx + 26f, cy - 75f, cx + 72f, cy - 42f), 16f, 16f, paint)
        canvas.drawRoundRect(RectF(cx + 44f, cy - 105f, cx + 72f, cy - 42f), 14f, 14f, paint)
        paint.shader = null

        paint.color = Color.parseColor("#D98FB8")
        canvas.drawCircle(cx + 56f, cy + 72f, 34f, paint)
    }
}
