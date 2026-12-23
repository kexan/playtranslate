package com.playtranslate.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.jiten.JitenApiException
import com.playtranslate.jiten.JitenKey
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.JitenSession
import com.playtranslate.jiten.JitenStatusAction
import com.playtranslate.jiten.JitenStatusKind
import com.playtranslate.jiten.JitenWordIdentity
import com.playtranslate.jiten.inJiten
import com.playtranslate.jiten.jitenInJiten
import com.playtranslate.jiten.jitenStatusAction
import com.playtranslate.jiten.jitenStatusKinds
import com.playtranslate.language.SourceLangId
import com.playtranslate.themeColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class JitenChips(
    val key: JitenKey? = null,
    val status: List<JitenStatusKind> = emptyList(),
    val action: JitenStatusAction = JitenStatusAction.NONE,
    val frequencyRank: Int? = null,
    val inJiten: Boolean = false,
    val membershipKnown: Boolean = false,
)

/** Membership reported to the host, carrying the session binding that
 *  produced the read so the host can reject a stale render. */
data class JitenWordMembership(
    val known: Boolean = false,
    val inJiten: Boolean = false,
    val session: JitenSession? = null,
)

/**
 * Resolve the word's Jiten key and load the display chips for [session].
 * Membership is always read for a configured identity even when both chip
 * prefs are off, because the word page gates its save pill on it; the status
 * and frequency chips themselves stay governed by those prefs. Non-cancellation
 * failures propagate to the single cancellation-aware boundary in
 * [JitenWordDetail.attach], which degrades to no chips; the account token is
 * re-checked after every suspending step so an account rotation can never
 * render another account's data.
 */
internal suspend fun loadJitenChips(
    repo: JitenRepository,
    session: JitenSession,
    prefs: Prefs,
    identity: JitenWordIdentity?,
): JitenChips {
    if (prefs.jitenApiKey.isBlank() || identity == null) return JitenChips()
    val showStatus = prefs.jitenShowStatus
    val showFrequency = prefs.jitenShowFrequency
    val key = repo.resolve(session, identity) ?: return JitenChips()
    if (!repo.isAccountCurrent(session)) return JitenChips()

    val snapshot = repo.status(session, key)
    if (!repo.isAccountCurrent(session)) return JitenChips()
    // Only a live authoritative lookup (states + decks) proves membership;
    // cached fallback or a failed/changed-account read leaves it unknown.
    val membershipKnown = snapshot != null &&
        snapshot.authoritative &&
        snapshot.states != null
    val inJiten = snapshot != null && snapshot.inJiten()

    var kinds: List<JitenStatusKind> = emptyList()
    var action = JitenStatusAction.NONE
    if (showStatus) {
        kinds = jitenStatusKinds(snapshot?.states, snapshot?.tracked == true)
        action = if (snapshot?.authoritative == true) {
            jitenStatusAction(snapshot.states)
        } else {
            JitenStatusAction.NONE
        }
    }

    var rank: Int? = null
    if (showFrequency) {
        rank = repo.frequency(session, key)?.global?.rank?.takeIf { it > 0 }
    }
    if (!repo.isAccountCurrent(session)) return JitenChips()
    return JitenChips(
        key = key,
        status = kinds,
        action = action,
        frequencyRank = rank,
        inJiten = inJiten,
        membershipKnown = membershipKnown,
    )
}

object JitenWordDetail {
    internal const val STATUS_CHIP_TAG = "jiten_status_chip"
    internal const val ACTION_CHIP_TAG = "jiten_action_chip"
    internal const val FREQUENCY_CHIP_TAG = "jiten_frequency_chip"

    @MainThread
    fun attach(
        ctx: Context,
        scope: CoroutineScope,
        badgeRow: FlowLayout,
        isAlive: () -> Boolean,
        prefs: Prefs,
        sourceLangId: SourceLangId,
        identity: JitenWordIdentity?,
        repository: JitenRepository = JitenRepository.get(ctx.applicationContext),
        onJitenMembershipChanged: ((JitenWordMembership) -> Unit)? = null,
    ) {
        removeJitenChips(badgeRow)
        if (sourceLangId != SourceLangId.JA || identity == null) return

        scope.launch {
            try {
                val session = repository.session() ?: return@launch
                val chips = withContext(Dispatchers.IO) {
                    loadJitenChips(repository, session, prefs, identity)
                }
                val shown = withContext(Dispatchers.Main) {
                    if (!isAlive() || !repository.isAccountCurrent(session)) return@withContext false
                    removeJitenChips(badgeRow)
                    var rendered = false

                    val statusText = jitenStatusText(ctx, chips.status)
                    if (statusText != null) {
                        rendered = true
                    // The status pill is passive: it only names the current
                    // state. A separate, visibly named action pill performs
                    // the write so the tap's effect matches its label.
                    val statusPill = buildJitenPill(ctx, statusText, STATUS_CHIP_TAG)
                    addJitenChip(ctx, badgeRow, statusPill)
                    val actionPill = buildJitenPill(ctx, "", ACTION_CHIP_TAG)
                    var actionAttached = false
                    var statusKinds = chips.status
                    var statusAction = chips.action
                    var inJiten = chips.inJiten
                    var membershipKnown = chips.membershipKnown

                    fun applyStatus(kinds: List<JitenStatusKind>, action: JitenStatusAction) {
                        statusKinds = kinds
                        statusAction = action
                        val statusLabel = jitenStatusText(ctx, kinds)
                        if (statusLabel == null) {
                            // Unknown-only state codes leave no label to show;
                            // remove the pill rather than leaving an empty chip.
                            badgeRow.removeView(statusPill)
                        } else {
                            statusPill.text = statusLabel
                        }
                        statusPill.setOnClickListener(null)
                        statusPill.isClickable = false
                        statusPill.isFocusable = false
                        statusPill.contentDescription = null
                        if (action != JitenStatusAction.NONE) {
                            actionPill.text = ctx.getString(jitenStatusActionRes(action))
                            actionPill.isEnabled = true
                            actionPill.isClickable = true
                            actionPill.isFocusable = true
                            actionPill.contentDescription = null
                            actionPill.setOnClickListener {
                                if (!actionPill.isEnabled) return@setOnClickListener
                                val key = chips.key ?: return@setOnClickListener
                                val requested = statusAction
                                if (requested == JitenStatusAction.NONE) return@setOnClickListener
                                actionPill.isEnabled = false
                                // The action may change membership (and its
                                // read-back may fail): unknown hides the save
                                // pill until an authoritative result proves it.
                                membershipKnown = false
                                inJiten = false
                                onJitenMembershipChanged?.invoke(
                                    JitenWordMembership(
                                        known = false,
                                        inJiten = false,
                                        session = session,
                                    ),
                                )
                                scope.launch {
                                    val result = repository.setStatusAction(session, key, requested)
                                    if (!isAlive() || !repository.isAccountCurrent(session)) {
                                        return@launch
                                    }
                                    withContext(Dispatchers.Main) {
                                        if (!isAlive() || !repository.isAccountCurrent(session)) {
                                            return@withContext
                                        }
                                        result.fold(
                                            onSuccess = { update ->
                                                Toast.makeText(
                                                    ctx,
                                                    jitenStatusUpdateToastRes(requested, update),
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                                if (update.states != null) {
                                                    applyStatus(
                                                        jitenStatusKinds(update.states, update.tracked),
                                                        jitenStatusAction(update.states),
                                                    )
                                                    if (update.authoritative) {
                                                        inJiten = jitenInJiten(
                                                            update.states,
                                                            update.tracked,
                                                            update.decks,
                                                        )
                                                        membershipKnown = true
                                                    } else {
                                                        inJiten = false
                                                        membershipKnown = false
                                                    }
                                                    onJitenMembershipChanged?.invoke(
                                                        JitenWordMembership(
                                                            known = membershipKnown,
                                                            inJiten = inJiten,
                                                            session = session,
                                                        ),
                                                    )
                                                } else {
                                                    applyStatus(statusKinds, JitenStatusAction.NONE)
                                                    inJiten = false
                                                    membershipKnown = false
                                                    onJitenMembershipChanged?.invoke(
                                                        JitenWordMembership(
                                                            known = false,
                                                            inJiten = false,
                                                            session = session,
                                                        ),
                                                    )
                                                }
                                            },
                                            onFailure = { error ->
                                                Toast.makeText(
                                                    ctx,
                                                    R.string.jiten_status_update_failed,
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                                if (error is JitenApiException && error.statusCode == 401) {
                                                    // Rejected live re-check: never re-enable
                                                    // the action; keep the status display-only.
                                                    applyStatus(statusKinds, JitenStatusAction.NONE)
                                                } else {
                                                    actionPill.isEnabled = true
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                            if (!actionAttached) {
                                val statusIndex = badgeRow.indexOfChild(statusPill)
                                val insertAt = if (statusIndex >= 0) statusIndex + 1 else badgeRow.childCount
                                badgeRow.addView(actionPill, insertAt)
                                actionAttached = true
                            }
                        } else {
                            actionPill.setOnClickListener(null)
                            actionPill.isClickable = false
                            actionPill.isFocusable = false
                            actionPill.isEnabled = true
                            if (actionAttached) {
                                badgeRow.removeView(actionPill)
                                actionAttached = false
                            }
                        }
                        badgeRow.isVisible = badgeRow.isNotEmpty()
                    }

                    applyStatus(statusKinds, statusAction)
                }
                onJitenMembershipChanged?.invoke(
                    JitenWordMembership(
                        known = chips.membershipKnown,
                        inJiten = chips.inJiten,
                        session = session,
                    ),
                )

                val rank = chips.frequencyRank
                if (rank != null) {
                    rendered = true
                    val frequencyPill = buildJitenPill(
                        ctx,
                        ctx.getString(R.string.jiten_frequency_chip, rank),
                        FREQUENCY_CHIP_TAG,
                    )
                    addJitenChip(ctx, badgeRow, frequencyPill)
                }
                    badgeRow.isVisible = badgeRow.isNotEmpty()
                    rendered
                }
                if (shown) {
                    // The page can outlive an account switch: clear the chips
                    // that rendered the old session instead of leaving its
                    // status and action controls on screen. Membership read
                    // for the old account is no longer valid either.
                    repository.accountChanges.first { it != session.generation }
                    if (isAlive()) {
                        withContext(Dispatchers.Main) {
                            if (isAlive()) {
                                removeJitenChips(badgeRow)
                                onJitenMembershipChanged?.invoke(
                                    JitenWordMembership(known = false, inJiten = false, session = null),
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return@launch
            }
        }
    }
}

private fun removeJitenChips(badgeRow: FlowLayout) {
    for (i in badgeRow.childCount - 1 downTo 0) {
        val tag = badgeRow.getChildAt(i).tag
        if (tag == JitenWordDetail.STATUS_CHIP_TAG ||
            tag == JitenWordDetail.ACTION_CHIP_TAG ||
            tag == JitenWordDetail.FREQUENCY_CHIP_TAG
        ) {
            badgeRow.removeViewAt(i)
        }
    }
    badgeRow.isVisible = badgeRow.isNotEmpty()
}

/** Loading state for the floating Jiten save pill: swaps the icon+label
 *  content for a centred spinner (keeping the pill's width) and blocks taps. */
internal class JitenSavePill(private val button: FrameLayout) {
    private val content: View = button.getChildAt(0)
    private val spinner: ProgressBar = ProgressBar(button.context).apply {
        isIndeterminate = true
        indeterminateTintList =
            ColorStateList.valueOf(button.context.themeColor(R.attr.ptAccentOn))
        val size = (18 * button.resources.displayMetrics.density).toInt()
        layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
        visibility = View.GONE
    }

    init {
        ((content as? ViewGroup)?.getChildAt(0) as? ImageView)?.imageTintList =
            ColorStateList.valueOf(button.context.themeColor(R.attr.ptAccentOn))
        button.addView(spinner)
    }

    fun setLoading(loading: Boolean) {
        button.isEnabled = !loading
        content.visibility = if (loading) View.INVISIBLE else View.VISIBLE
        spinner.visibility = if (loading) View.VISIBLE else View.GONE
    }
}

private fun addJitenChip(ctx: Context, badgeRow: FlowLayout, pill: TextView) {
    if (badgeRow.isNotEmpty()) {
        val margin = (6 * ctx.resources.displayMetrics.density).toInt()
        (pill.layoutParams as? LinearLayout.LayoutParams)?.marginStart = margin
    }
    badgeRow.addView(pill)
}

private fun buildJitenPill(ctx: Context, text: String, tag: String): TextView {
    val density = ctx.resources.displayMetrics.density
    val hPad = (10 * density).toInt()
    val vPad = (3 * density).toInt()
    return TextView(ctx).apply {
        this.text = text
        setTextColor(ctx.themeColor(R.attr.ptTextMuted))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = 4f * density
            setColor(ctx.themeColor(R.attr.ptSurface))
        }
        setPadding(hPad, vPad, hPad, vPad)
        this.tag = tag
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    }
}
