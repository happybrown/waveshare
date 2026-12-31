package com.waveshare.app

import com.waveshare.app.storage.StorageAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageAdapterTest {

    private val mb = 1024L * 1024L

    @Test
    fun receiveNeedsRoomForStagedPartAndVerifiedCopy() {
        // 2× the payload: the verified .part stays staged while the copy is written to the
        // destination (SAF folder / Download), so both exist at the commit moment.
        assertEquals(2 * 100 * mb, StorageAdapter.requiredSpaceForReceive(100 * mb, 0L))
        assertEquals(2 * 100 * mb + 32 * mb, StorageAdapter.requiredSpaceForReceive(100 * mb))
        assertEquals(32 * mb, StorageAdapter.requiredSpaceForReceive(0L))
    }

    @Test
    fun oneCopyWorthOfFreeSpaceIsNotEnough() {
        val total = 100 * mb
        val margin = 32 * mb
        // Exactly one copy + margin fits: not enough, the commit copy would run out of space.
        assertFalse(StorageAdapter.hasEnoughSpaceForReceive(total + margin, total, margin))
        // Two copies + margin fits.
        assertTrue(StorageAdapter.hasEnoughSpaceForReceive(2 * total + margin, total, margin))
        // One byte short of 2× + margin: still not enough.
        assertFalse(StorageAdapter.hasEnoughSpaceForReceive(2 * total + margin - 1, total, margin))
    }

    @Test
    fun emptyFileOnlyNeedsMargin() {
        assertTrue(StorageAdapter.hasEnoughSpaceForReceive(32 * mb, 0L, 32 * mb))
        assertFalse(StorageAdapter.hasEnoughSpaceForReceive(32 * mb - 1, 0L, 32 * mb))
    }

    @Test
    fun invalidSizesAreRejected() {
        assertFalse(StorageAdapter.hasEnoughSpaceForReceive(Long.MAX_VALUE, -1L))
        assertEquals(Long.MAX_VALUE, StorageAdapter.requiredSpaceForReceive(-5L))
    }

    @Test
    fun multiGigabyteTransferDoesNotOverflow() {
        val twentyGb = 20L * 1024 * 1024 * 1024
        assertEquals(twentyGb * 2 + 32 * mb, StorageAdapter.requiredSpaceForReceive(twentyGb))
        assertTrue(StorageAdapter.hasEnoughSpaceForReceive(64L * 1024 * 1024 * 1024, twentyGb))
    }
}
