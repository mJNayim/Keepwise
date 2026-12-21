package com.example

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ApplicationProvider
import com.example.ui.theme.KeepwiseComponentStyles
import com.example.ui.theme.KeepwiseDestructiveButton
import com.example.ui.theme.KeepwisePhthaloGreen
import com.example.ui.theme.KeepwiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupConfirmationDialogsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `LIGHT theme destructive and Phthalo Green button colors meet exact brand colors and WCAG contrast`() {
        assertThemeButtonColors("LIGHT")
    }

    @Test
    fun `DARK theme destructive and Phthalo Green button colors meet exact brand colors and WCAG contrast`() {
        assertThemeButtonColors("DARK")
    }

    private fun assertThemeButtonColors(mode: String) {
        var destructiveBg = Color.Unspecified
        var destructiveFg = Color.Unspecified
        var primaryBg = Color.Unspecified
        var primaryFg = Color.Unspecified

        composeRule.setContent {
            KeepwiseTheme(themeMode = mode, useDynamicColor = false) {
                val d = KeepwiseComponentStyles.destructiveButtonColors()
                val p = KeepwiseComponentStyles.primaryButtonColors()
                destructiveBg = d.containerColor
                destructiveFg = d.contentColor
                primaryBg = p.containerColor
                primaryFg = p.contentColor
                Button(onClick = {}, colors = d) { Text("Disconnect") }
                Button(onClick = {}, colors = p) { Text("Replace Data") }
            }
        }
        composeRule.waitForIdle()

        assertEquals("Mode $mode destructive bg must be solid crimson red", KeepwiseDestructiveButton, destructiveBg)
        assertEquals("Mode $mode destructive fg must be white", Color.White, destructiveFg)
        assertEquals("Mode $mode primary bg must be Phthalo Green #065949", KeepwisePhthaloGreen, primaryBg)
        assertEquals("Mode $mode primary fg must be white", Color.White, primaryFg)

        val dContrast = ColorUtils.calculateContrast(destructiveFg.toArgb(), destructiveBg.toArgb())
        val pContrast = ColorUtils.calculateContrast(primaryFg.toArgb(), primaryBg.toArgb())
        assertTrue("Mode $mode destructive contrast $dContrast must be >= 4.5", dContrast >= 4.5)
        assertTrue("Mode $mode Phthalo Green contrast $pContrast must be >= 7.0", pContrast >= 7.0)
    }

    @Test
    fun `Bengali confirmation dialog labels resolve cleanly without missing resources`() {
        val baseContext: Context = ApplicationProvider.getApplicationContext()
        val bnConfig = Configuration(baseContext.resources.configuration).apply {
            setLocale(Locale.forLanguageTag("bn"))
        }
        val bnContext = baseContext.createConfigurationContext(bnConfig)

        val disconnectTitle = bnContext.getString(R.string.dialog_disconnect_title)
        val disconnectAction = bnContext.getString(R.string.action_disconnect_google)
        val replaceTitle = bnContext.getString(R.string.dialog_replace_confirm_title)
        val replaceAction = bnContext.getString(R.string.dialog_replace_confirm_button)
        val cancelLabel = bnContext.getString(R.string.dialog_cancel)

        assertTrue(disconnectTitle.isNotBlank())
        assertTrue(disconnectAction.isNotBlank())
        assertTrue(replaceTitle.isNotBlank())
        assertTrue(replaceAction.isNotBlank())
        assertTrue(cancelLabel.isNotBlank())

        composeRule.setContent {
            CompositionLocalProvider(LocalContext provides bnContext) {
                KeepwiseTheme(themeMode = "AMOLED", useDynamicColor = false) {
                    Text(disconnectAction)
                }
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun `AMOLED destructive and primary button colors pass exact checks and click callbacks`() {
        var destructiveClicks = 0
        var primaryClicks = 0
        var dBg = Color.Unspecified
        var dFg = Color.Unspecified
        var pBg = Color.Unspecified
        var pFg = Color.Unspecified

        composeRule.setContent {
            KeepwiseTheme(themeMode = "AMOLED", useDynamicColor = false) {
                val d = KeepwiseComponentStyles.destructiveButtonColors()
                val p = KeepwiseComponentStyles.primaryButtonColors()
                dBg = d.containerColor
                dFg = d.contentColor
                pBg = p.containerColor
                pFg = p.contentColor
                Column {
                    Button(
                        onClick = { destructiveClicks++ },
                        colors = d,
                        modifier = Modifier.testTag("test_disconnect_btn")
                    ) { Text("Disconnect") }
                    Button(
                        onClick = { primaryClicks++ },
                        colors = p,
                        modifier = Modifier.testTag("test_replace_btn")
                    ) { Text("Replace Data") }
                }
            }
        }

        composeRule.onNodeWithTag("test_disconnect_btn").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("test_replace_btn").assertIsDisplayed().performClick()
        assertEquals(1, destructiveClicks)
        assertEquals(1, primaryClicks)
        assertEquals(Color(0xFFDC2626), dBg)
        assertEquals(Color.White, dFg)
        assertEquals(Color(0xFF065949), pBg)
        assertEquals(Color.White, pFg)
    }
}
