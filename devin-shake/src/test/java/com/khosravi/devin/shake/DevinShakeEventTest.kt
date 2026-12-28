package com.khosravi.devin.shake

import org.junit.Assert.assertEquals
import org.junit.Test

/** The public names of the protocol statuses, which must stay those of [SessionContract]. */
class DevinShakeEventTest {

    @Test
    fun `every rejection status is the status of the contract`() {
        assertEquals(SessionContract.STATUS_EXPIRED, DevinShakeEvent.STATUS_EXPIRED)
        assertEquals(SessionContract.STATUS_DUPLICATE, DevinShakeEvent.STATUS_DUPLICATE)
        assertEquals(SessionContract.STATUS_OUTDATED, DevinShakeEvent.STATUS_OUTDATED)
        assertEquals(SessionContract.STATUS_UNAUTHORIZED, DevinShakeEvent.STATUS_UNAUTHORIZED)
        assertEquals(SessionContract.STATUS_NOT_FOUND, DevinShakeEvent.STATUS_NOT_FOUND)
        assertEquals(SessionContract.STATUS_INVALID_REQUEST, DevinShakeEvent.STATUS_INVALID_REQUEST)
    }
}
