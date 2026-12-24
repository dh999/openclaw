package ai.openclaw.app

import android.app.Application
import android.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JinaKioskTrustTest {
  @Test fun bundledCertificateMatchesOwnerVerifiedFingerprintAndPublicKey() {
    val resources = RuntimeEnvironment.getApplication().resources
    val cert =
      resources.openRawResource(R.raw.jina_kiosk_cert).use {
        CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
      }
    val hash = MessageDigest.getInstance("SHA-256")
    assertEquals("9aa9dbe12347c69c1f76bc83a821d0e080497e561bb837d3f2f960c1b1010702", hash.digest(cert.encoded).joinToString("") { "%02x".format(it) })
    assertEquals("3qqLZNYkV9RuSbeRpBSUIeBrDJifjcHnQr3P1OzOHGU=", Base64.encodeToString(hash.digest(cert.publicKey.encoded), Base64.NO_WRAP))
    assertTrue(cert.subjectAlternativeNames.any { it[0] == 7 && it[1] == "192.168.1.36" })
    val policy = JinaMediaOrigin(BuildConfig.JINA_UI_ORIGIN)
    assertTrue(policy.allows("https://192.168.1.36:19150/"))
    assertFalse(policy.allows("https://192.168.1.36/"))
    assertFalse(policy.allows("https://192.168.1.37:19150/"))
    assertFalse(policy.allows("http://192.168.1.36:19150/"))
  }
}
