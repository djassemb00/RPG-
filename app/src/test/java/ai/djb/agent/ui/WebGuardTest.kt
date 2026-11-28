package ai.djb.agent.ui

import ai.djb.agent.core.WebBridge
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The host blocklist is the only thing standing between a fetched web page and the user's
 * own network — the router admin page, a NAS, or the phone's ADB port. It is a security
 * boundary, so it gets its own tests rather than trust.
 */
class WebGuardTest {

    private val guard = WebBridge()

    @Test
    fun `loopback is refused`() {
        assertNotNull(guard.blockedReason("http://127.0.0.1:8080/admin"))
        assertNotNull(guard.blockedReason("http://localhost:5555"))
        assertNotNull(guard.blockedReason("http://[::1]/"))
    }

    @Test
    fun `private LAN ranges are refused`() {
        assertNotNull(guard.blockedReason("http://192.168.1.1/"))
        assertNotNull(guard.blockedReason("http://10.0.0.5:8080/"))
        assertNotNull(guard.blockedReason("http://172.16.0.1/"))
        assertNotNull(guard.blockedReason("http://172.31.255.1/"))
    }

    @Test
    fun `link local and cloud metadata addresses are refused`() {
        assertNotNull(guard.blockedReason("http://169.254.169.254/latest/meta-data/"))
    }

    @Test
    fun `mdns local hostnames are refused`() {
        assertNotNull(guard.blockedReason("http://printer.local/"))
    }

    @Test
    fun `the local adb port cannot be reached through the blocklist gap`() {
        // 127.0.0.1:5555 is how Wireless debugging listens; it must never be fetchable.
        assertNotNull(guard.blockedReason("http://127.0.0.1:5555"))
    }

    @Test
    fun `public https urls are allowed`() {
        assertNull(guard.blockedReason("https://example.com/page"))
        assertNull(guard.blockedReason("https://api.github.com/repos/x/y"))
    }

    @Test
    fun `non http schemes are refused`() {
        assertNotNull(guard.blockedReason("file:///etc/passwd"))
        assertNotNull(guard.blockedReason("javascript:alert(1)"))
        assertNotNull(guard.blockedReason("ftp://example.com"))
    }

    @Test
    fun `a malformed url is refused rather than guessed at`() {
        assertNotNull(guard.blockedReason("not a url"))
        assertNotNull(guard.blockedReason(""))
    }
}
