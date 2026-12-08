package xyz.serenitty.silo.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.serenitty.silo.services.IShelterService.CROSS_PROFILE_PICKING_ENABLED
import xyz.serenitty.silo.services.IShelterService.CROSS_PROFILE_PICKING_RESTRICTED
import xyz.serenitty.silo.util.Utility.CrossProfilePickingPolicy

class CrossProfilePickingPolicyTest {
    @Test
    fun restrictionOverridesOptInUntilLifted() {
        val policy = CrossProfilePickingPolicy()
        val enabled = CrossProfilePickingPolicy.stateFor(true, false)
        val restricted = CrossProfilePickingPolicy.stateFor(true, true)
        assertEquals(CROSS_PROFILE_PICKING_ENABLED, enabled)
        assertEquals(CROSS_PROFILE_PICKING_ENABLED or CROSS_PROFILE_PICKING_RESTRICTED, restricted)
        assertEquals(0, CrossProfilePickingPolicy.stateFor(false, false))
        assertEquals(CROSS_PROFILE_PICKING_RESTRICTED, CrossProfilePickingPolicy.stateFor(false, true))

        assertFalse(policy.isApplied(enabled))
        policy.apply { enabled }
        assertTrue(policy.isApplied(enabled))
        assertFalse(policy.isApplied(restricted))
        policy.apply { restricted }
        assertTrue(policy.isApplied(restricted))
        assertFalse(policy.isApplied(enabled))
        policy.apply { enabled }
        assertTrue(policy.isApplied(enabled))
    }

    @Test
    fun failedApplyAndRollbackStayUnconfirmedUntilReapply() {
        val policy = CrossProfilePickingPolicy()
        policy.apply { 0 }
        assertThrows(IllegalStateException::class.java) {
            policy.apply {
                assertFalse(policy.isApplied(0))
                throw IllegalStateException("apply failed")
            }
        }
        assertThrows(IllegalStateException::class.java) {
            policy.apply { throw IllegalStateException("rollback failed") }
        }
        assertFalse(policy.isApplied(0))
        assertFalse(policy.isApplied(CROSS_PROFILE_PICKING_ENABLED))

        policy.apply { 0 }
        assertTrue(policy.isApplied(0))
    }
}
