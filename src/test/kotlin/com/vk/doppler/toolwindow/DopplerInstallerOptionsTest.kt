package com.vk.doppler.toolwindow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DopplerInstallerOptionsTest {
    @Test
    fun `selects documented Alpine apk repository`() {
        val option = requireNotNull(linuxInstallerOption(listOf("ID=alpine", "VERSION_ID=3.20")))

        assertEquals("Alpine Linux", option.distribution)
        assertTrue(option.command.contains("sudo apk add doppler"))
    }

    @Test
    fun `selects apt for documented Debian and Ubuntu versions`() {
        val debian = requireNotNull(linuxInstallerOption(listOf("ID=debian", "VERSION_ID=11")))
        val ubuntu = requireNotNull(linuxInstallerOption(listOf("ID=ubuntu", "VERSION_ID=22.04")))

        assertEquals("Debian", debian.distribution)
        assertTrue(debian.command.contains("apt-get install -y doppler"))
        assertTrue(debian.command.contains("gpg --batch --yes --dearmor"))
        assertEquals("Ubuntu", ubuntu.distribution)
        assertTrue(ubuntu.command.contains("apt-get install -y doppler"))
    }

    @Test
    fun `selects yum for documented Red Hat family distributions`() {
        listOf("rhel", "centos", "amzn").forEach { distribution ->
            val option = requireNotNull(linuxInstallerOption(listOf("ID=$distribution", "VERSION_ID=9")))
            assertTrue(option.command.contains("sudo yum install -y doppler"))
        }
    }

    @Test
    fun `leaves unsupported and old distributions to manual installation instructions`() {
        assertNull(linuxInstallerOption(listOf("ID=fedora", "VERSION_ID=40")))
        assertNull(linuxInstallerOption(listOf("ID=ubuntu", "VERSION_ID=20.04")))
        assertNull(linuxInstallerOption(listOf("ID=debian", "VERSION_ID=10")))
    }

    @Test
    fun `shell argument quoting preserves spaces and single quotes`() {
        assertEquals("'path with spaces'\\''and quote'", shellQuoteShellArgument("path with spaces'and quote"))
    }

    @Test
    fun `login command quotes the absolute executable path for POSIX shells`() {
        assertEquals(
            "'/home/o'\\''neil/.local/bin/doppler' login",
            dopplerLoginCommand("/home/o'neil/.local/bin/doppler", windows = false),
        )
    }

    @Test
    fun `login command avoids POSIX quoting on Windows terminals`() {
        assertEquals(
            "doppler login",
            dopplerLoginCommand("C:\\Program Files\\doppler\\doppler.exe", windows = true),
        )
    }
}
