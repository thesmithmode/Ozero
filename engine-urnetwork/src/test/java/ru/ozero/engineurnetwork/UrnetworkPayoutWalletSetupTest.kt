package ru.ozero.engineurnetwork

import com.bringyour.sdk.AccountWallet
import com.bringyour.sdk.AccountWalletsList
import com.bringyour.sdk.AccountWalletsListener
import com.bringyour.sdk.Id
import com.bringyour.sdk.Sub
import com.bringyour.sdk.WalletViewController
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class UrnetworkPayoutWalletSetupTest {
    private val setup = UrnetworkPayoutWalletSetup()
    private val controller = WalletViewController()
    private val id = Id()
    private val registered = AccountWalletsList(null, AccountWallet(null, Id()), AccountWallet(" target ", id))

    @Test
    fun `a confirmed wallet stays usable when the SDK omits or fails to close its observer`() = runTest {
        for (missing in listOf(true, false)) {
            val wallet = spyk(WalletViewController())
            val updates = mutableListOf<Id>()
            var closes = 0
            wallet.wallets = registered
            wallet.onUpdate = { updates += it }
            every<Sub?> { wallet.addAccountWalletsListener(any()) } answers {
                firstArg<AccountWalletsListener>().accountWalletsChanged()
                if (missing) {
                    null
                } else {
                    Sub {
                        closes++
                        error("observer closed")
                    }
                }
            }
            assertTrue(setup.configure(wallet, "target"))
            assertEquals(listOf(id), updates)
            assertEquals(if (missing) 0 else 1, closes)
        }
    }

    @Test
    fun `blank address skips registration and cached match survives a fetch timeout`() = runTest {
        var additions = 0
        var bound: Id? = null
        controller.wallets = registered
        controller.onAdd = { _, _ -> additions++ }
        controller.onUpdate = { bound = it }

        assertFalse(setup.configure(controller, " "))
        assertEquals(0, controller.releases)
        assertNull(bound)
        assertTrue(setup.configure(controller, "target"))
        assertSame(id, bound)
        assertEquals(0, additions)
        assertEquals(1, controller.releases)
        assertNull(controller.listener)
    }

    @Test
    fun `registration uses trimmed address and only binds the matching acknowledged id`() = runTest {
        val requests = mutableListOf<Pair<String, String>>()
        val updates = mutableListOf<Id>()
        controller.wallets = AccountWalletsList(AccountWallet("other", Id()))
        controller.onFetch = { controller.listener!!.accountWalletsChanged() }
        controller.onAdd = { address, chain ->
            requests += address to chain
            controller.wallets = registered
            controller.listener!!.accountWalletsChanged()
        }
        controller.onUpdate = { updates += it }

        assertTrue(setup.configure(controller, " target "))
        assertEquals(listOf("target" to "SOL"), requests)
        assertEquals(listOf(id), updates)
        assertEquals(2, controller.releases)
        assertNull(controller.listener)
        assertTrue(setup.configure(controller, "target"))
        assertEquals(1, requests.size)
        assertEquals(3, controller.releases)
    }

    @Test
    fun `failed fetch and missing registration acknowledgement never bind a new id`() = runTest {
        var additions = 0
        var updates = 0
        controller.onFetch = { error("fetch unavailable") }
        controller.onAdd = { _, _ ->
            additions++
            controller.wallets = registered
        }
        controller.onUpdate = { updates++ }

        assertFalse(setup.configure(controller, "target"))
        assertEquals(0, additions)
        assertEquals(1, controller.releases)
        assertNull(controller.listener)
        controller.onFetch = { controller.listener!!.accountWalletsChanged() }
        assertFalse(setup.configure(controller, "target"))
        assertEquals(1, additions)
        assertEquals(0, updates)
        assertEquals(3, controller.releases)
        assertNull(controller.listener)
    }

    @Test
    fun `missing identifier and update failure return false and release observers before retry`() = runTest {
        controller.wallets = AccountWalletsList(AccountWallet("target", null))
        controller.onFetch = { controller.listener!!.accountWalletsChanged() }
        controller.onAdd = { _, _ -> controller.listener!!.accountWalletsChanged() }
        assertFalse(setup.configure(controller, "target"))
        assertEquals(2, controller.releases)

        controller.wallets = registered
        controller.onUpdate = { error("update unavailable") }
        assertFalse(setup.configure(controller, "target"))
        assertNull(controller.listener)
        assertEquals(3, controller.releases)
        controller.onUpdate = {}
        assertTrue(setup.configure(controller, "target"))
        assertEquals(4, controller.releases)
    }
}
