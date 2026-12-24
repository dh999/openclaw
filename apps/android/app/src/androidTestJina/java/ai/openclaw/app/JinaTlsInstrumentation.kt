package ai.openclaw.app

import android.app.Instrumentation
import android.net.http.X509TrustManagerExtensions
import android.os.Bundle
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Device-only transport probe: no credentials, microphone, camera, or home-control calls. */
class JinaTlsInstrumentation : Instrumentation() {
  override fun onCreate(arguments: Bundle?) {
    super.onCreate(arguments)
    start()
  }

  override fun onStart() {
    val result = Bundle()
    val status =
      Bundle().apply {
        putString("id", "JinaTlsInstrumentation")
        putString("class", JinaTlsInstrumentation::class.java.name)
        putString("test", "homeTlsTransportAndTrustScope")
        putInt("numtests", 1)
        putInt("current", 1)
      }
    sendStatus(1, status)
    try {
      val cert =
        targetContext.resources.openRawResource(R.raw.jina_kiosk_cert).use {
          CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }
      val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
      factory.init(null as KeyStore?)
      val trust = X509TrustManagerExtensions(factory.trustManagers.filterIsInstance<X509TrustManager>().single())
      trust.checkServerTrusted(arrayOf(cert), cert.publicKey.algorithm, "192.168.1.36")
      var unrelatedHostRejected = false
      try {
        trust.checkServerTrusted(arrayOf(cert), cert.publicKey.algorithm, "127.0.0.1")
      } catch (_: CertificateException) {
        unrelatedHostRejected = true
      }
      check(unrelatedHostRejected) { "Bundled trust leaked to another SAN-valid IP" }
      val origin = "https://192.168.1.36:19150"
      val connection = URL("$origin/").openConnection() as HttpsURLConnection
      connection.connectTimeout = 10000
      connection.readTimeout = 10000
      connection.instanceFollowRedirects = false
      try {
        check(connection.responseCode == 200) { "HTTPS response ${connection.responseCode}" }
        (connection.serverCertificates.first() as X509Certificate).checkValidity()
        connection.inputStream.close()
      } finally {
        connection.disconnect()
      }
      val client =
        OkHttpClient
          .Builder()
          .connectTimeout(10, TimeUnit.SECONDS)
          .readTimeout(10, TimeUnit.SECONDS)
          .followRedirects(false)
          .followSslRedirects(false)
          .build()
      val done = CountDownLatch(1)
      var failure: Throwable? = null
      var closedCode = 0
      val socket =
        client.newWebSocket(
          Request.Builder().url("wss://192.168.1.36:19150/ws").build(),
          object : WebSocketListener() {
            override fun onClosing(
              webSocket: WebSocket,
              code: Int,
              reason: String,
            ) {
              closedCode = code
              webSocket.close(code, reason)
              done.countDown()
            }

            override fun onFailure(
              webSocket: WebSocket,
              t: Throwable,
              response: Response?,
            ) {
              failure = t
              done.countDown()
            }
          },
        )
      try {
        check(done.await(15, TimeUnit.SECONDS)) { "WSS timeout" }
        failure?.let { throw it }
        check(closedCode == 4401) { "Expected unauthenticated WSS close 4401, got $closedCode" }
      } finally {
        socket.cancel()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
      }
      result.putString("stream", "HTTPS 200; WSS TLS/upgrade OK; missing credential rejected 4401. No session started.\n")
      sendStatus(0, status)
      result.putInt("numtests", 1)
      finish(-1, result)
    } catch (t: Throwable) {
      result.putString("stream", "FAIL: ${t.javaClass.simpleName}: ${t.message}\n")
      status.putString("stack", t.stackTraceToString())
      sendStatus(-2, status)
      result.putInt("numtests", 1)
      result.putInt("numfailures", 1)
      finish(0, result)
    }
  }
}
