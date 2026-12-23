package com.playtranslate.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.jiten.JitenStatusKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class JitenUiTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `status text joins labels under the Jiten prefix`() {
        assertEquals(
            "Jiten: Mastered · Suspended",
            jitenStatusText(ctx, listOf(JitenStatusKind.MASTERED, JitenStatusKind.SUSPENDED)),
        )
        assertNull(jitenStatusText(ctx, emptyList()))
    }

}
