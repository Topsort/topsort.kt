package com.topsort.analytics.banners

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The impression is owed when the banner is viewable, not when it is laid out. A layout pass
 * happens below the fold and in pre-bound list rows too, and every one of those used to bill.
 *
 * The gate's timing is covered on the JVM by BannerViewViewabilityTest, where the clock can be
 * driven exactly, and against a real window by BannerVisibilityInWindowTest.
 */
@RunWith(AndroidJUnit4::class)
class BannerVisibilityGateTest {

    /** A view with no window shows nothing, whatever its layout state. */
    @Test
    fun the_real_fraction_is_zero_without_a_window() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val detached = BannerView(context, attributeSet(context))
        detached.layout(0, 0, 100, 100)

        assertThat(detached.visibleFraction()).isZero()
    }
}
