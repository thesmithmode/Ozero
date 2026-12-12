package ru.ozero.engineurnetwork

import com.bringyour.sdk.ConnectLocation
import com.bringyour.sdk.ConnectLocationList
import com.bringyour.sdk.FilteredLocations
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class UrnetworkPreferredLocationMatcherCoverageTest {
    private val connector = UrnetworkPreferredLocationConnector(
        CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()),
    )

    @Test
    fun `city match skips another country and compares codes and names without case`() {
        val wrongCountry = location(countryCode = "CA", name = "san francisco")
        val cityMatch = location(countryCode = "us", name = "SAN FRANCISCO")
        val filtered = filtered(cities = locations(wrongCountry, cityMatch))

        assertSame(
            cityMatch,
            findBestMatch(filtered, UrnetworkLocationSelection("us", "California", "San Francisco")),
        )
    }

    @Test
    fun `region is used when requested city is absent`() {
        val cityWithoutName = mockk<ConnectLocation>()
        every { cityWithoutName.countryCode } returns "US"
        every { cityWithoutName.name } throws IllegalStateException("SDK location name unavailable")
        val regionWithoutCountry = mockk<ConnectLocation>()
        every { regionWithoutCountry.countryCode } throws IllegalStateException("SDK country unavailable")
        val regionMatch = location(countryCode = "us", name = "CALIFORNIA")
        val filtered = filtered(
            cities = locations(cityWithoutName),
            regions = locations(regionWithoutCountry, regionMatch),
        )

        assertSame(
            regionMatch,
            findBestMatch(filtered, UrnetworkLocationSelection("US", "California", "San Francisco")),
        )
    }

    @Test
    fun `country is used when city and region do not match`() {
        val countryMatch = location(countryCode = "de", name = "Germany")
        val filtered = filtered(
            cities = locations(null, location(countryCode = "US", name = "Berlin")),
            regions = locations(null),
            countries = locations(location(countryCode = "AT", name = "Austria"), countryMatch),
        )

        assertSame(
            countryMatch,
            findBestMatch(filtered, UrnetworkLocationSelection("DE", "Bavaria", "Munich")),
        )
    }

    @Test
    fun `city and region selection without country is rejected`() {
        val filtered = filtered(
            cities = locations(location(countryCode = "US", name = "Boston")),
            regions = locations(location(countryCode = "US", name = "Massachusetts")),
            countries = locations(location(countryCode = "US", name = "United States")),
        )

        assertNull(findBestMatch(filtered, UrnetworkLocationSelection(null, "Massachusetts", "Boston")))
    }

    @Test
    fun `blank locality skips city and region and missing country match stays unresolved`() {
        val selection = UrnetworkLocationSelection("US", " ", "")
        val blankName = location(countryCode = "US", name = "")
        val region = location(countryCode = "US", name = " ")
        val candidates = filtered(
            cities = locations(blankName),
            regions = locations(region),
            countries = locations(null, location(countryCode = "CA", name = "Canada")),
        )

        assertNull(findBestMatch(candidates, selection))
        assertNull(findBestMatch(filtered(), UrnetworkLocationSelection("US", "California", "Oakland")))
    }

    @Test
    fun `country filtering precedes the predicate and stops reading after the first accepted entry`() {
        val method = UrnetworkPreferredLocationConnector::class.java.getDeclaredMethod(
            "findIn",
            ConnectLocationList::class.java,
            String::class.java,
            Function1::class.java,
        ).apply { isAccessible = true }
        val visited = mutableListOf<String>()
        fun search(list: ConnectLocationList?, country: String?): ConnectLocation? {
            visited.clear()
            val accept: (ConnectLocation) -> Boolean = {
                visited += it.name
                it.name == "Lille"
            }
            return method.invoke(connector, list, country, accept) as ConnectLocation?
        }
        val unavailable = mockk<ConnectLocation>()
        every { unavailable.countryCode } throws IllegalStateException("detached")
        val target = location("fr", "Lille")
        val rows = locations(null, unavailable, location("BE", "Lille"), location("FR", "Lyon"), target, target)
        assertSame(target, search(rows, "FR"))
        assertEquals(listOf("Lyon", "Lille"), visited)
        assertNull(search(rows, "CA"))
        assertTrue(visited.isEmpty())
        assertSame(target, search(locations(target), null))
        assertEquals(listOf("Lille"), visited)
        assertNull(search(null, "FR"))
        assertTrue(visited.isEmpty())
    }

    private fun findBestMatch(
        filtered: FilteredLocations,
        selection: UrnetworkLocationSelection,
    ): ConnectLocation? {
        val method = UrnetworkPreferredLocationConnector::class.java.getDeclaredMethod(
            "findBestMatch",
            FilteredLocations::class.java,
            UrnetworkLocationSelection::class.java,
        )
        method.isAccessible = true
        return method.invoke(connector, filtered, selection) as ConnectLocation?
    }

    private fun filtered(
        cities: ConnectLocationList? = null,
        regions: ConnectLocationList? = null,
        countries: ConnectLocationList? = null,
    ): FilteredLocations {
        val result = mockk<FilteredLocations>()
        every { result.cities } returns cities
        every { result.regions } returns regions
        every { result.countries } returns countries
        return result
    }

    private fun locations(vararg entries: ConnectLocation?): ConnectLocationList {
        val result = mockk<ConnectLocationList>()
        every { result.len() } returns entries.size.toLong()
        entries.forEachIndexed { index, location ->
            every { result.get(index.toLong()) } returns location
        }
        return result
    }

    private fun location(countryCode: String, name: String): ConnectLocation {
        val result = mockk<ConnectLocation>()
        every { result.countryCode } returns countryCode
        every { result.name } returns name
        return result
    }
}
