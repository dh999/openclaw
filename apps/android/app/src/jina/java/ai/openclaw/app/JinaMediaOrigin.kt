package ai.openclaw.app

import java.net.URI

/** Web media access is scoped to one exact HTTPS origin, never its subdomains. */
internal class JinaMediaOrigin(
  origin: String,
) {
  private val trusted = parse(origin)

  fun allows(value: String?): Boolean {
    val candidate = parse(value) ?: return false
    val expected = trusted ?: return false
    return candidate.host.equals(expected.host, ignoreCase = true) && port(candidate) == port(expected)
  }

  private fun parse(value: String?): URI? =
    runCatching { URI(value ?: "") }.getOrNull()?.takeIf {
      it.scheme.equals("https", ignoreCase = true) &&
        !it.host.isNullOrBlank() &&
        it.rawUserInfo == null &&
        (it.port == -1 || it.port in 1..65535)
    }

  private fun port(uri: URI): Int = if (uri.port == -1) 443 else uri.port
}
