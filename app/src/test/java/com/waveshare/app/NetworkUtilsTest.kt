package com.waveshare.app

import com.waveshare.app.util.HostPort
import com.waveshare.app.util.NetworkUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkUtilsTest {

    @Test
    fun parseHostPortHandlesIpv4AndPorts() {
        assertEquals(HostPort("192.168.0.12", 45455), NetworkUtils.parseHostPort("192.168.0.12", 45455))
        assertEquals(HostPort("192.168.0.12", 50000), NetworkUtils.parseHostPort("192.168.0.12:50000", 45455))
    }

    @Test
    fun parseHostPortHandlesIpv6WithoutBreakingOnColons() {
        assertEquals(HostPort("fe80::1", 45455), NetworkUtils.parseHostPort("fe80::1", 45455))
        assertEquals(HostPort("fe80::1", 49152), NetworkUtils.parseHostPort("[fe80::1]:49152", 45455))
    }

    @Test
    fun parseHostPortRejectsInvalidInputs() {
        assertNull(NetworkUtils.parseHostPort("", 45455))
        assertNull(NetworkUtils.parseHostPort("192.168.0.12:0", 45455))
        assertNull(NetworkUtils.parseHostPort("192.168.0.12:70000", 45455))
        assertNull(NetworkUtils.parseHostPort("192.168.0.12:abc", 45455))
        assertNull(NetworkUtils.parseHostPort("999.0.0.1", 45455))
        assertNull(NetworkUtils.parseHostPort("1.2.3", 45455))
        assertNull(NetworkUtils.parseHostPort("[fe80::1", 45455))
    }
}
