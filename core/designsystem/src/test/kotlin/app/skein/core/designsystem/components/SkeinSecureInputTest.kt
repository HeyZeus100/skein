package app.skein.core.designsystem.components

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SkeinSecureInputTest {
    @Test
    fun `applySkeinNoLearningFlags sets both no-suggestions and no-personalized-learning`() {
        val attrs = EditorInfo()
        applySkeinNoLearningFlags(attrs)
        assertTrue(attrs.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        assertTrue(attrs.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
    }
}
