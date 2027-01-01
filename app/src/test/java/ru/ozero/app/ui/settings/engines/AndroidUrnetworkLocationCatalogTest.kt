package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.engineurnetwork.UrnetworkSdkBridge

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidUrnetworkLocationCatalogTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun sameNamedCitiesRemainDistinctFromEachOtherAndTheirParentRegions() {
        val country = FakeLocationToken("US")
        val il = country.copy(region = "Illinois")
        val ma = country.copy(region = "Massachusetts")
        val first = il.copy(city = "Springfield")
        val second = ma.copy(city = "Springfield")
        fun row(token: FakeLocationToken) = UrnetworkLocationItem(
            token, token.city ?: token.region ?: "United States", "", "US", "", 1,
        )
        val selected = mutableStateOf<UrnetworkSdkBridge.LocationToken?>(first)
        lateinit var catalog: UrnetworkLocationCatalog
        val picks = mutableListOf<UrnetworkSdkBridge.LocationToken?>()
        rule.setContent {
            catalog = androidUrnetworkLocationCatalog(
                UrnetworkSettingsUiState.Ready(
                    listOf(row(country)), listOf(row(il), row(ma)), listOf(row(first), row(second)),
                    listOf(row(first), row(second)), selected.value, false,
                ),
                "", {}, { picks += it },
            )
        }

        rule.runOnIdle {
            assertEquals(listOf(true, false), catalog.cities.map { it.selected })
            assertEquals(listOf(true, false), catalog.bestMatches.map { it.selected })
            assertTrue(catalog.regions.none { it.selected })
            catalog.onSelectLocation(catalog.cities.last().key)
            assertSame(second, picks.single())
            selected.value = ma
        }
        rule.runOnIdle {
            assertTrue(catalog.cities.none { it.selected })
            assertEquals(listOf(false, true), catalog.regions.map { it.selected })
            assertTrue(catalog.countries.none { it.selected })
            selected.value = country.copy(bestAvailable = true)
        }
        rule.runOnIdle {
            assertTrue(catalog.header.bestSelected)
            val rows = catalog.countries + catalog.cities + catalog.regions + catalog.bestMatches
            assertTrue(rows.none { it.selected })
        }
    }
}
