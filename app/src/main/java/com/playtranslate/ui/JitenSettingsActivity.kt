package com.playtranslate.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.jiten.JitenApiException
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.JitenSession
import com.playtranslate.jiten.JitenStorageException
import com.playtranslate.jiten.JitenStudyDeck
import com.playtranslate.jiten.staticJitenDecks
import com.playtranslate.themeColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Jiten settings sub-page (Settings → Language learning → Jiten): connect an
 * account by API key, choose a static study deck, toggle the word-status and
 * frequency displays, and sync known words from Jiten.
 *
 * All repository suspending calls run inside [lifecycleScope] coroutines — a
 * [JitenSession] is captured inside the coroutine that uses it, so an account
 * rotation cannot leave an old session driving the UI. [render] is a pure
 * view pass over already-loaded fields and [JitenRepository.isConfigured].
 */
class JitenSettingsActivity : SettingsSubPageActivity() {

    override val layoutResId = R.layout.activity_jiten_settings

    private lateinit var prefs: Prefs
    private lateinit var repo: JitenRepository

    /** Sync feedback tied to the account session that produced it, so a stale
     *  completion or an external account rotation can never render another
     *  account's count, timestamp or failure banner. */
    private data class SyncDisplay(
        val session: JitenSession,
        val trackedCount: Int,
        val lastSyncAt: Long,
        val failed: Boolean = false,
    )

    private var syncJob: Job? = null
    private var connectJob: Job? = null
    private var syncInFlight = false
    private var connectInFlight = false
    private var disconnectInFlight = false
    private var entrySynced = false
    private var currentSession: JitenSession? = null
    private var syncDisplay: SyncDisplay? = null
    private var isAlive = false
    private var settingSwitches = false

    private lateinit var apiKeyInput: EditText
    private lateinit var connectButton: MaterialButton
    private lateinit var disconnectButton: MaterialButton
    private lateinit var deckValue: TextView
    private lateinit var showStatusSwitch: MaterialSwitch
    private lateinit var showFrequencySwitch: MaterialSwitch
    private lateinit var useTwoGradesSwitch: MaterialSwitch
    private lateinit var syncRow: View
    private lateinit var syncStatus: TextView

    override fun onContentCreated(savedInstanceState: Bundle?) {
        prefs = prefsOverrideForTest ?: Prefs(this)
        repo = repositoryOverrideForTest ?: JitenRepository.get(this)
        isAlive = true
        buildContent(findViewById(R.id.jitenSettingsContent))
        render()
    }

    override fun onResume() {
        super.onResume()
        if (!isAlive) return
        lifecycleScope.launch {
            val session = refreshCurrentSession()
            val stats = if (session != null) {
                withContext(Dispatchers.IO) { repo.syncStats(session) }
            } else null
            if (!isAlive) return@launch
            val latest = repo.session()
            currentSession = latest
            if (!session.sameAccountAs(latest)) {
                // Discard this resume's stale stats without erasing a display
                // already published for the current account, but drop any
                // leftover display owned by the superseded session.
                val display = syncDisplay
                if (display != null && !display.session.sameAccountAs(latest)) {
                    syncDisplay = null
                }
            } else if (session != null) {
                if (stats != null) {
                    val previousFailed = syncDisplay
                        ?.takeIf { it.session.sameAccountAs(session) }
                        ?.failed == true
                    syncDisplay = SyncDisplay(
                        session = session,
                        trackedCount = stats.trackedCount,
                        lastSyncAt = stats.lastSyncAt,
                        failed = previousFailed,
                    )
                }
            } else {
                syncDisplay = null
            }
            render()
        }
        if (!entrySynced && repo.isConfigured) {
            entrySynced = true
            startSync()
        }
    }

    override fun onDestroy() {
        isAlive = false
        super.onDestroy()
    }

    // ── Content ──────────────────────────────────────────────────────────

    private fun buildContent(column: LinearLayout) {
        val density = resources.displayMetrics.density
        val inflater = LayoutInflater.from(this)

        column.addView(TextView(this).apply {
            text = getString(R.string.jiten_settings_description)
            setTextColor(themeColor(R.attr.ptTextMuted))
            textSize = 13f
            setLineSpacing(2 * density, 1f)
            setPadding(dp(4), dp(12), dp(4), dp(16))
        })

        // API key card: label, input, connect/disconnect actions.
        val apiCard = newCard(topMarginDp = 0)
        val apiContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }
        apiContent.addView(TextView(this).apply {
            text = getString(R.string.jiten_settings_api_key_label)
            setTextAppearance(R.style.Text_PT_FieldLabel)
            setTextColor(themeColor(R.attr.ptText))
        })
        apiKeyInput = EditText(this).apply {
            setTextColor(themeColor(R.attr.ptText))
            setHintTextColor(themeColor(R.attr.ptTextHint))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            // Single-line first: setSingleLine replaces the transformation method
            // with SingleLineTransformationMethod, which would expose a password
            // set before it. Set the password input type and transformation last.
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            transformationMethod = PasswordTransformationMethod.getInstance()
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    connect()
                    true
                } else {
                    false
                }
            }
        }
        apiContent.addView(
            apiKeyInput,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) },
        )

        connectButton = MaterialButton(this).apply {
            text = getString(R.string.jiten_settings_connect)
            isAllCaps = false
            setOnClickListener { connect() }
        }
        disconnectButton = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            text = getString(R.string.jiten_settings_disconnect)
            isAllCaps = false
            setTextColor(
                ColorStateList(
                    arrayOf(
                        intArrayOf(-android.R.attr.state_enabled),
                        intArrayOf(),
                    ),
                    intArrayOf(
                        themeColor(R.attr.ptTextMuted),
                        themeColor(R.attr.ptText),
                    ),
                ),
            )
            setOnClickListener { disconnect() }
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(connectButton)
        actions.addView(
            disconnectButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) },
        )
        apiContent.addView(
            actions,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) },
        )
        apiCard.addView(apiContent)
        column.addView(apiCard)

        // Study deck picker row.
        val deckCard = newCard(topMarginDp = 12)
        val deckRow = inflater.inflate(R.layout.settings_row_value, deckCard, false)
        deckRow.findViewById<TextView>(R.id.tvRowTitle).text =
            getString(R.string.jiten_settings_deck_row)
        deckRow.findViewById<TextView>(R.id.tvRowValue).text = ""
        deckRow.findViewById<ImageView>(R.id.ivRowChevron).imageTintList =
            ColorStateList.valueOf(themeColor(R.attr.ptTextMuted))
        deckValue = deckRow.findViewById(R.id.tvRowValue)
        deckRow.setOnClickListener { pickDeck() }
        deckCard.addView(deckRow)
        column.addView(deckCard)

        // Display switches.
        val displayCard = newCard(topMarginDp = 12)
        showStatusSwitch = switchRow(
            inflater, displayCard, R.string.jiten_settings_show_status,
        ) { checked ->
            prefs.jitenShowStatus = checked
            render()
        }
        displayCard.addView(inflater.inflate(R.layout.settings_row_divider, displayCard, false))
        showFrequencySwitch = switchRow(
            inflater, displayCard, R.string.jiten_settings_show_frequency,
        ) { checked ->
            prefs.jitenShowFrequency = checked
            render()
        }
        displayCard.addView(inflater.inflate(R.layout.settings_row_divider, displayCard, false))
        useTwoGradesSwitch = switchRow(
            inflater, displayCard, R.string.jiten_settings_use_two_grades,
        ) { checked ->
            prefs.jitenUseTwoGrades = checked
            render()
        }
        column.addView(displayCard)

        // Sync row.
        val syncCard = newCard(topMarginDp = 12)
        syncRow = inflater.inflate(R.layout.settings_row_nav, syncCard, false)
        syncRow.findViewById<TextView>(R.id.tvRowTitle).text =
            getString(R.string.jiten_settings_sync_now)
        syncStatus = syncRow.findViewById<TextView>(R.id.tvRowSubtitle).apply { isVisible = true }
        syncRow.findViewById<ImageView>(R.id.ivRowChevron).imageTintList =
            ColorStateList.valueOf(themeColor(R.attr.ptTextMuted))
        syncRow.setOnClickListener { startSync(manual = true) }
        syncCard.addView(syncRow)
        column.addView(syncCard)

        // Website link.
        val linkCard = newCard(topMarginDp = 12)
        val linkRow = inflater.inflate(R.layout.settings_row_link, linkCard, false)
        linkRow.findViewById<TextView>(R.id.tvRowTitle).text =
            getString(R.string.jiten_settings_open_website)
        linkRow.findViewById<ImageView>(R.id.ivRowIcon).imageTintList =
            ColorStateList.valueOf(themeColor(R.attr.ptTextMuted))
        linkRow.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, "https://jiten.moe/settings".toUri()))
        }
        linkCard.addView(linkRow)
        column.addView(linkCard)
    }

    private fun newCard(topMarginDp: Int): PtGroupCard = PtGroupCard(this).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(topMarginDp) }
    }

    private fun switchRow(
        inflater: LayoutInflater,
        card: ViewGroup,
        @StringRes titleRes: Int,
        onChanged: (Boolean) -> Unit,
    ): MaterialSwitch {
        val row = inflater.inflate(R.layout.settings_row_switch, card, false)
        row.findViewById<TextView>(R.id.tvRowTitle).text = getString(titleRes)
        val toggle = row.findViewById<MaterialSwitch>(R.id.switchRowToggle)
        toggle.setOnCheckedChangeListener { _, checked ->
            if (settingSwitches) return@setOnCheckedChangeListener
            onChanged(checked)
        }
        row.setOnClickListener { toggle.toggle() }
        card.addView(row)
        return toggle
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ── Render ───────────────────────────────────────────────────────────

    private fun JitenSession?.sameAccountAs(other: JitenSession?): Boolean {
        if (this == null || other == null) return false
        return generation == other.generation &&
            apiKey == other.apiKey &&
            owner == other.owner
    }

    /** Refresh the activity's current session and drop sync feedback owned by
     *  a different account before the next render. */
    private suspend fun refreshCurrentSession(): JitenSession? {
        val session = repo.session()
        currentSession = session
        val display = syncDisplay
        if (display != null && !display.session.sameAccountAs(session)) {
            syncDisplay = null
        }
        return session
    }

    private fun render() {
        if (!isAlive) return
        val configured = repo.isConfigured
        apiKeyInput.hint = getString(
            if (configured) R.string.jiten_settings_connected
            else R.string.jiten_settings_api_key_label,
        )
        disconnectButton.isVisible = configured
        val busy = connectInFlight || disconnectInFlight
        apiKeyInput.isEnabled = !busy
        connectButton.isEnabled = !busy
        disconnectButton.isEnabled = configured && !busy

        deckValue.text = prefs.jitenDeckName.ifBlank {
            getString(R.string.jiten_settings_deck_none)
        }

        settingSwitches = true
        showStatusSwitch.isChecked = prefs.jitenShowStatus
        showFrequencySwitch.isChecked = prefs.jitenShowFrequency
        useTwoGradesSwitch.isChecked = prefs.jitenUseTwoGrades
        settingSwitches = false

        val display = syncDisplay?.takeIf { it.session.sameAccountAs(currentSession) }
        if (syncDisplay != null && display == null) syncDisplay = null
        syncStatus.text = when {
            display == null -> getString(R.string.jiten_settings_sync_never)
            display.failed -> getString(R.string.jiten_settings_sync_failed)
            display.lastSyncAt > 0L -> getString(
                R.string.jiten_settings_sync_done,
                display.trackedCount,
                formatJitenSyncTime(this, display.lastSyncAt),
            )
            else -> getString(R.string.jiten_settings_sync_never)
        }
        syncRow.isEnabled = configured && !syncInFlight
        syncRow.alpha = if (syncRow.isEnabled) 1f else 0.5f
    }

    // ── Connect / disconnect ─────────────────────────────────────────────

    private fun connect() {
        if (connectInFlight || disconnectInFlight) return
        val input = apiKeyInput.text.toString()
        connectInFlight = true
        render()
        connectJob = lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { repo.connect(input) }
                val error = result.exceptionOrNull()
                if (error == null) {
                    apiKeyInput.setText("")
                    toast(R.string.jiten_settings_saved_toast)
                    entrySynced = true
                    // A sync for the previous account may still be in flight;
                    // cancel it and wait for it to settle before starting one
                    // for the account just connected, so its account-changed
                    // failure can't surface as the new account's sync state.
                    val oldSync = syncJob
                    if (oldSync != null) {
                        oldSync.cancel()
                        oldSync.join()
                    }
                    syncDisplay = null
                    currentSession = repo.session()
                    if (isAlive) render()
                    startSync()
                } else {
                    error.cancellationOrNull()?.let { throw it }
                    toast(connectErrorRes(error))
                }
            } finally {
                connectInFlight = false
                if (isAlive) render()
            }
        }
    }

    private fun connectErrorRes(error: Throwable): Int = when {
        error is JitenApiException && error.statusCode == 401 ->
            R.string.jiten_settings_invalid_key
        error is JitenStorageException -> R.string.jiten_settings_storage_error
        // Includes JitenAccountChangedException: the page re-enables Connect so
        // the user can retry against the account as it is now.
        else -> R.string.jiten_settings_network_error
    }

    private fun disconnect() {
        if (disconnectInFlight) return
        connectJob?.cancel()
        connectJob = null
        syncJob?.cancel()
        syncJob = null
        disconnectInFlight = true
        render()
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { repo.disconnect() }
                val error = result.exceptionOrNull()
                if (error != null) {
                    error.cancellationOrNull()?.let { throw it }
                    syncInFlight = false
                    connectInFlight = false
                    toast(connectErrorRes(error))
                } else {
                    syncInFlight = false
                    connectInFlight = false
                    syncDisplay = null
                    currentSession = null
                    apiKeyInput.setText("")
                    if (isAlive) toast(R.string.jiten_settings_disconnected_toast)
                }
            } finally {
                disconnectInFlight = false
                if (isAlive) render()
            }
        }
    }

    // ── Deck picker ──────────────────────────────────────────────────────

    private fun pickDeck() {
        lifecycleScope.launch {
            val session = repo.session() ?: return@launch
            val result = withContext(Dispatchers.IO) { repo.studyDecks(session) }
            val decks = result.fold(
                onSuccess = { staticJitenDecks(it) },
                onFailure = { error ->
                    error.cancellationOrNull()?.let { throw it }
                    null
                },
            )
            // A stale response belongs to a previous account: drop it silently.
            if (!isAlive || !repo.isAccountCurrent(session)) return@launch
            if (decks == null) {
                toast(R.string.jiten_settings_network_error)
                return@launch
            }
            if (decks.isEmpty()) {
                toast(R.string.jiten_settings_no_static_decks)
                return@launch
            }
            AlertDialog.Builder(this@JitenSettingsActivity)
                .setTitle(R.string.jiten_settings_deck_row)
                .setItems(decks.map { it.name }.toTypedArray()) { _, which ->
                    selectDeck(session, decks[which])
                }
                .show()
        }
    }

    private fun selectDeck(session: JitenSession, deck: JitenStudyDeck) {
        lifecycleScope.launch {
            val selected = withContext(Dispatchers.IO) { repo.selectDeck(session, deck) }
            if (!isAlive) return@launch
            if (!repo.isAccountCurrent(session)) return@launch
            if (!selected) {
                toast(R.string.jiten_settings_network_error)
            }
            render()
        }
    }

    // ── Sync ─────────────────────────────────────────────────────────────

    private fun startSync(manual: Boolean = false) {
        if (syncInFlight) {
            if (manual) toast(R.string.jiten_settings_sync_busy)
            return
        }
        syncInFlight = true
        syncJob = lifecycleScope.launch {
            try {
                // Reconcile the session before the first render of this sync
                // so a click after an external account rotation cannot briefly
                // paint the previous account's display.
                val session = refreshCurrentSession() ?: return@launch
                if (isAlive) render()
                val result = withContext(Dispatchers.IO) { repo.syncKnown(session) }
                result.onFailure { error -> error.cancellationOrNull()?.let { throw it } }
                if (!isAlive) return@launch
                val stats = withContext(Dispatchers.IO) { repo.syncStats(session) }
                currentSession = repo.session()
                if (!session.sameAccountAs(currentSession)) {
                    syncDisplay = null
                    return@launch
                }
                if (stats == null) return@launch
                syncDisplay = SyncDisplay(
                    session = session,
                    trackedCount = stats.trackedCount,
                    lastSyncAt = stats.lastSyncAt,
                    failed = result.isFailure,
                )
            } finally {
                syncInFlight = false
                if (isAlive) render()
            }
        }
    }

    /** A cancellation may arrive wrapped in a Result failure (directly or as
     *  a cause); rethrow it instead of reporting it as a sync/connect error. */
    private fun Throwable.cancellationOrNull(): CancellationException? {
        var current: Throwable? = this
        while (current != null) {
            if (current is CancellationException) return current
            current = current.cause
        }
        return null
    }

    private fun toast(@StringRes res: Int) {
        Toast.makeText(this, res, Toast.LENGTH_SHORT).show()
    }

    companion object {
        /** Test seams: inject the test's reversible-codec prefs and repository
         *  so a JVM test never touches the real keystore or network. Never set
         *  in production. */
        @Volatile internal var prefsOverrideForTest: Prefs? = null
        @Volatile internal var repositoryOverrideForTest: JitenRepository? = null
    }
}
