package com.yuybox.app.ui.screens

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsDisplayed
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.yuybox.app.ui.MainScaffold
import com.yuybox.app.ui.state.AppScreen
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.AppearancePalette
import com.yuybox.app.ui.theme.AppearanceState
import com.yuybox.app.ui.theme.YuyBoxTheme
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.ThemeMode
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Actual screen compositions with an empty, disconnected fixture: no invented telemetry.
 * These emulator previews are layout evidence, never VPN or device acceptance evidence. */
@OptIn(ExperimentalTestApi::class)
class ScreenPreviewTest {
    @get:Rule val compose = createComposeRule()

    @Test fun captureRealHomeNodesRoutingAndThemeLayouts() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        lateinit var model: MainViewModel
        lateinit var appearance: AppearanceState
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            model = ViewModelProvider(owner, ViewModelProvider.AndroidViewModelFactory.getInstance(app))[MainViewModel::class.java]
            appearance = AppearanceState(app)
        }
        val originalPalette=appearance.palette
        val snapshot=mutableStateOf(UiState(settingsLoaded=true,settings=AppSettings(language="zh",themeMode=ThemeMode.DARK)))
        val folder=File(app.filesDir,"ui-screen-previews")
        assertTrue(folder.isDirectory || folder.mkdirs())
        try {
            compose.setContent {
                YuyBoxTheme(snapshot.value.settings,appearance.palette,appearance.opacity) {
                    MainScaffold(snapshot.value,model,appearance,{}, {})
                }
            }
            compose.runOnIdle { appearance.selectPalette(AppearancePalette.LIQUID_GLASS) }
            val cases=listOf(
                Triple("home-dark",AppScreen.DASHBOARD,ThemeMode.DARK),
                Triple("home-light",AppScreen.DASHBOARD,ThemeMode.LIGHT),
                Triple("nodes-light",AppScreen.PROFILES,ThemeMode.LIGHT),
                Triple("routing-light",AppScreen.ROUTING,ThemeMode.LIGHT),
                Triple("theme-picker-light",AppScreen.SETTINGS,ThemeMode.LIGHT),
            )
            for((name,screen,mode) in cases) {
                compose.runOnIdle { snapshot.value=snapshot.value.copy(selectedScreen=screen,settings=snapshot.value.settings.copy(themeMode=mode)) }
                compose.waitForIdle()
                compose.onNodeWithTag("nav-" + screen.name).assertIsDisplayed().assertIsSelected()
                val bitmap=compose.onRoot().captureToImage().asAndroidBitmap()
                File(folder,"$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
            }
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                if(originalPalette==null) appearance.followSystemPalette() else appearance.selectPalette(originalPalette)
                owner.viewModelStore.clear()
            }
        }
    }
}
