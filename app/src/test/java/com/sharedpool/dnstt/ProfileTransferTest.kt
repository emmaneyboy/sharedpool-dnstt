package com.sharedpool.dnstt

import com.sharedpool.dnstt.core.CloneConfig
import com.sharedpool.dnstt.core.PoolSettings
import com.sharedpool.dnstt.data.Profile
import com.sharedpool.dnstt.data.ProfileTransfer
import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileTransferTest {
    @Test
    fun roundTripKeepsClonesAndSettings() {
        val profile = Profile(
            id = "p",
            name = "Home",
            pool = PoolSettings(transportWorkers = 12),
            clones = listOf(CloneConfig(id = "c", name = "one", domain = "t.example.com")),
        )
        assertEquals(profile, ProfileTransfer.decode(ProfileTransfer.encode(profile)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOtherJson() {
        ProfileTransfer.decode("{\"resolvers\":[]}")
    }
}
