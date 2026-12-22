package com.nuvio.tv.nachos

import android.content.Context
import com.nuvio.tv.LocaleCache
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class NachosErrorsTest {
    private val context: Context get() = org.robolectric.RuntimeEnvironment.getApplication()

    /** The app's own words are in a unit test only when isIncludeAndroidResources is on. */
    private fun needsTheAppsWords() = org.junit.Assume.assumeTrue(
        runCatching { context.getString(com.nuvio.tv.R.string.action_retry) }.isSuccess
    )

    @After
    fun back() { LocaleCache.localeTag = LocaleCache.UNSET }

    @Test
    fun anEnglishErrorIsReadInHebrew() {
        needsTheAppsWords()
        LocaleCache.localeTag = "he"
        val refused = NachosErrors.text(context, "HTTP 403 Forbidden [ERROR_CODE_IO_BAD_HTTP_STATUS]", playing = true)
        assertTrue(refused, refused.startsWith("השרת סירב"))
        assertTrue("the code stays", "HTTP 403" in refused)
        assertFalse("Forbidden" in refused)
        assertTrue(NachosErrors.text(context, "Unable to resolve host \"api.example.com\"").startsWith("אין חיבור"))
        assertFalse("example" in NachosErrors.text(context, "Unable to resolve host \"api.example.com\""))
        assertTrue(NachosErrors.text(context, "Something odd").startsWith("משהו השתבש"))
        assertTrue(NachosErrors.text(context, null, playing = true).startsWith("לא הצלחנו להפעיל"))
    }

    @Test
    fun textAlreadyInHebrewAndHintsStay() {
        needsTheAppsWords()
        LocaleCache.localeTag = "he"
        val own = "הערוץ לא זמין כרגע (HTTP 404)"
        assertEquals(own, NachosErrors.text(context, own))
        val withHint = NachosErrors.text(context, "Decoder failed: c2.dts.decoder [ERROR_CODE_DECODER_INIT_FAILED]\n\nנסו פס קול אחר", playing = true)
        assertTrue(withHint, withHint.startsWith("הטלוויזיה לא מצליחה"))
        assertTrue(withHint.endsWith("נסו פס קול אחר"))
        assertFalse("c2.dts" in withHint)
    }

    @Test
    fun englishStaysAsItWas() {
        needsTheAppsWords()
        LocaleCache.localeTag = "en"
        assertEquals("HTTP 403 Forbidden", NachosErrors.text(context, "HTTP 403 Forbidden"))
        assertTrue(NachosErrors.text(context, "").startsWith("Something went wrong"))
    }

    @Test
    fun theApplicationSpeaksTheAppsLanguage() {
        needsTheAppsWords()
        val words = NachosAppResources()
        fun retry() = words.of(context, context.resources).getString(com.nuvio.tv.R.string.action_retry)
        val device = context.getString(com.nuvio.tv.R.string.action_retry)
        assertEquals("nothing chosen yet: the TV's language", device, retry())
        LocaleCache.localeTag = "he"
        assertTrue(retry(), NachosErrors.isHebrew(retry()))
        LocaleCache.localeTag = "en"
        assertEquals("Retry", retry())
    }

    @Test
    fun theKindAndTheCodeAreFound() {
        assertEquals(NachosErrors.Kind.REFUSED, NachosErrors.kindOf("HTTP 403 Forbidden [ERROR_CODE_IO_BAD_HTTP_STATUS]"))
        assertEquals("HTTP 403", NachosErrors.codeOf("HTTP 403 Forbidden [ERROR_CODE_IO_BAD_HTTP_STATUS]"))
        assertEquals(NachosErrors.Kind.SERVER, NachosErrors.kindOf("http 502"))
        assertEquals(NachosErrors.Kind.SLOW, NachosErrors.kindOf("timeout"))
        assertEquals(NachosErrors.Kind.OFFLINE, NachosErrors.kindOf("Unable to resolve host \"a.b\": No address"))
        assertEquals(NachosErrors.Kind.FORMAT, NachosErrors.kindOf("ERROR_CODE_DECODER_INIT_FAILED"))
        assertEquals(NachosErrors.Kind.OTHER, NachosErrors.kindOf("odd"))
        assertEquals(null, NachosErrors.codeOf("odd"))
        assertTrue(NachosErrors.isHebrew("הערוץ לא זמין (HTTP 404)"))
        assertFalse(NachosErrors.isHebrew("HTTP 404"))
    }
}
