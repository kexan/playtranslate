package com.playtranslate.ui

import android.app.Activity
import android.os.Bundle
import android.view.Display
import com.playtranslate.R
import com.playtranslate.jiten.JitenReviewRating
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController

/**
 * The compact lens's Jiten controls through [WordRowList]: each section's
 * [JitenControls] reaches its row, and a tap on an action routes back to the
 * lens callback with that section's secondary index (null for the tapped
 * unit) and, for a review button, its FSRS rating.
 */
@RunWith(RobolectricTestRunner::class)
class MagnifierLensJitenControlsTest {

    class Host : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_PlayTranslate)
            super.onCreate(savedInstanceState)
        }
    }

    private lateinit var activityController: ActivityController<Host>
    private lateinit var activity: Host
    private lateinit var lens: MagnifierLens
    private val adds = mutableListOf<Int?>()
    private val reviews = mutableListOf<Pair<Int?, JitenReviewRating>>()
    private val ankiTaps = mutableListOf<Int?>()

    private fun section(
        word: String,
        reading: String,
        jiten: JitenControls? = null,
    ) = LensSection(
        WordDefinitionData(word, reading, emptyList(), freqScore = 0, isCommon = false),
        label = null,
        opens = true,
        anki = true,
        jiten = jiten,
    )

    @Before
    fun setUp() {
        DefinitionShells.reset()
        activityController = Robolectric.buildActivity(Host::class.java).setup()
        activity = activityController.get()
        lens = MagnifierLens(activity, activity.windowManager, Display.DEFAULT_DISPLAY)
        lens.onJitenAdd = { adds += it }
        lens.onJitenReview = { secondary, rating -> reviews += secondary to rating }
        lens.onAnkiTap = { ankiTaps += it }
        val dm = activity.resources.displayMetrics
        lens.show(dm.widthPixels / 2, dm.heightPixels * 3 / 4, dm.widthPixels, dm.heightPixels)
        lens.makeInteractive()
    }

    @After
    fun tearDown() {
        lens.dismiss()
        activityController.pause().stop().destroy()
        DefinitionShells.reset()
    }

    @Test
    fun `each section's Jiten controls reach its row and actions route to the owner`() {
        val primary = section("食べる", "たべる", JitenControls(addable = true, reviewable = true))
        val secondary = section("食う", "くう", JitenControls(addable = false, reviewable = true))
        lens.setSplitDefinitions(primary, listOf(secondary), secondariesOnTop = false)
        lens.layoutRowsForTest(ROW_CSS_PX)

        val rows = lens.shownRowsForTest().filterIsInstance<DefRow.Word>()
        assertEquals(listOf("食べる", "食う"), rows.map { it.data.word })
        assertEquals(
            listOf(JitenControls(true, true), JitenControls(false, true)),
            rows.map { it.jiten },
        )

        lens.tapRowForTest(rows[0].id, DefAction.JITEN_ADD)
        lens.tapRowForTest(rows[1].id, DefAction.JITEN_AGAIN)
        lens.tapRowForTest(rows[0].id, DefAction.JITEN_HARD)
        lens.tapRowForTest(rows[1].id, DefAction.JITEN_GOOD)
        lens.tapRowForTest(rows[0].id, DefAction.JITEN_EASY)

        assertEquals(listOf<Int?>(null), adds)
        assertEquals(
            listOf(
                0 to JitenReviewRating.AGAIN,
                null to JitenReviewRating.HARD,
                0 to JitenReviewRating.GOOD,
                null to JitenReviewRating.EASY,
            ),
            reviews,
        )
        assertTrue("Jiten actions never reach the Anki callback", ankiTaps.isEmpty())
    }

    @Test
    fun `two-button controls offer only Again and Good and reject Hard or Easy`() {
        val controls = JitenControls(reviewable = true, twoGrades = true)
        lens.setDefinitions(section("食べる", "たべる", controls))
        val row = lens.shownRowsForTest().filterIsInstance<DefRow.Word>().single()
        val again = requireNotNull(controls.jitenAgainAction())
        val good = requireNotNull(controls.jitenGoodAction())
        assertNull(controls.jitenHardAction())
        assertNull(controls.jitenEasyAction())

        lens.tapRowForTest(row.id, DefAction.JITEN_HARD)
        lens.tapRowForTest(row.id, DefAction.JITEN_EASY)
        assertTrue("hard/easy dispatch nothing in two-button mode", reviews.isEmpty())

        lens.tapRowForTest(row.id, again)
        lens.tapRowForTest(row.id, good)
        assertEquals(
            listOf(null to JitenReviewRating.AGAIN, null to JitenReviewRating.GOOD),
            reviews,
        )
    }

    @Test
    fun `a section with no Jiten controls contributes no Jiten buttons`() {
        val plain = section("食べる", "たべる")
        val withControls = section("食う", "くう", JitenControls(addable = true, reviewable = true))
        lens.setSplitDefinitions(plain, listOf(withControls), secondariesOnTop = false)

        val rows = lens.shownRowsForTest().filterIsInstance<DefRow.Word>()
        assertEquals(listOf(null, JitenControls(true, true)), rows.map { it.jiten })
        lens.tapRowForTest(rows[1].id, DefAction.JITEN_ADD)
        assertEquals(listOf<Int?>(0), adds)
    }

    @Test
    fun `bound Jiten actions are rejected until their live binding matches`() {
        var valid = false
        lens.onJitenBindingValid = { valid }
        val controls = JitenControls(
            addable = true,
            reviewable = true,
            accountGeneration = 7,
            deckRevision = 9,
        )
        lens.setDefinitions(section("食べる", "たべる", controls))
        val row = lens.shownRowsForTest().filterIsInstance<DefRow.Word>().single()
        val add = requireNotNull(controls.jitenAddAction())
        val again = requireNotNull(controls.jitenAgainAction())

        lens.tapRowForTest(row.id, add)
        lens.tapRowForTest(row.id, again)
        lens.tapRowForTest(row.id, DefAction.JITEN_ADD)
        assertTrue("stale or unbound actions dispatch nothing", adds.isEmpty() && reviews.isEmpty())

        valid = true
        lens.tapRowForTest(row.id, add)
        lens.tapRowForTest(row.id, again)
        assertEquals(listOf<Int?>(null), adds)
        assertEquals(listOf(null to JitenReviewRating.AGAIN), reviews)
    }

    private companion object {
        const val ROW_CSS_PX = 300
    }
}
