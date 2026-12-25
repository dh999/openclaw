package ai.openclaw.app.node

import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.voice.JinaAccessibilityService
import org.json.JSONArray
import org.json.JSONObject

/**
 * Routes `device.{app,screen,text,system}.*` invoke commands into the
 * JinaAccessibilityService so jina-live (running on the gateway) can
 * drive the phone hands-free: launch apps, read what's on screen, tap
 * a visible label, type into the focused input, scroll, navigate.
 *
 * The accessibility service must be enabled by the user in Android's
 * Settings → Accessibility → Installed services. Until that happens
 * every command returns ACCESSIBILITY_NOT_ENABLED so the model can
 * surface a clear nudge to the user.
 */
class AccessibilityHandler {
  private fun service(): JinaAccessibilityService? = JinaAccessibilityService.current()

  private fun notEnabled(): GatewaySession.InvokeResult =
    GatewaySession.InvokeResult.error(
      code = "ACCESSIBILITY_NOT_ENABLED",
      message =
        "ACCESSIBILITY_NOT_ENABLED: enable OpenClaw Node in " +
          "Settings → Accessibility → Installed services so Jina can " +
          "drive the phone.",
    )

  private fun ok(json: String? = null): GatewaySession.InvokeResult = GatewaySession.InvokeResult.ok(json)

  private fun stringArg(
    paramsJson: String?,
    key: String,
  ): String? {
    if (paramsJson.isNullOrBlank()) return null
    return runCatching { JSONObject(paramsJson).optString(key, "") }
      .getOrNull()
      ?.takeIf { it.isNotBlank() }
  }

  fun handleAppLaunch(paramsJson: String?): GatewaySession.InvokeResult {
    val pkg =
      stringArg(paramsJson, "packageName")
        ?: return GatewaySession.InvokeResult.error(
          code = "INVALID_REQUEST",
          message = "INVALID_REQUEST: packageName required",
        )
    val svc = service() ?: return notEnabled()
    val launched = svc.launchApp(pkg)
    return if (launched) {
      ok("""{"launched":true,"packageName":${JSONObject.quote(pkg)}}""")
    } else {
      GatewaySession.InvokeResult.error(
        code = "APP_LAUNCH_FAILED",
        message = "APP_LAUNCH_FAILED: cannot resolve launcher intent for $pkg",
      )
    }
  }

  fun handleScreenRead(paramsJson: String?): GatewaySession.InvokeResult {
    val svc = service() ?: return notEnabled()
    val screen = svc.readScreen(maxNodes = 60)
    val arr = JSONArray()
    for ((index, n) in screen.nodes.withIndex()) {
      val obj = JSONObject()
      obj.put("index", index)
      obj.put(
        "bounds",
        JSONObject().apply {
          put("left", n.bounds.left)
          put("top", n.bounds.top)
          put("right", n.bounds.right)
          put("bottom", n.bounds.bottom)
        },
      )
      n.text?.let { obj.put("text", it) }
      n.contentDescription?.let { obj.put("desc", it) }
      n.viewId?.let { obj.put("id", it) }
      if (n.clickable) obj.put("clickable", true)
      if (n.editable) obj.put("editable", true)
      n.className?.let { obj.put("class", it) }
      arr.put(obj)
    }
    val payload =
      JSONObject().apply {
        put("packageName", screen.packageName ?: JSONObject.NULL)
        put("nodes", arr)
      }
    return ok(payload.toString())
  }

  fun handleScreenTap(paramsJson: String?): GatewaySession.InvokeResult {
    val query =
      stringArg(paramsJson, "text")
        ?: stringArg(paramsJson, "query")
        ?: return GatewaySession.InvokeResult.error(
          code = "INVALID_REQUEST",
          message = "INVALID_REQUEST: text required",
        )
    val svc = service() ?: return notEnabled()
    val tapped = svc.clickByText(query)
    return if (tapped) {
      ok("""{"tapped":true,"query":${JSONObject.quote(query)}}""")
    } else {
      GatewaySession.InvokeResult.error(
        code = "NODE_NOT_FOUND",
        message = "NODE_NOT_FOUND: no clickable node matched \"$query\"",
      )
    }
  }

  fun handleScreenScroll(paramsJson: String?): GatewaySession.InvokeResult {
    val direction =
      stringArg(paramsJson, "direction")?.lowercase()
        ?: return GatewaySession.InvokeResult.error(
          code = "INVALID_REQUEST",
          message = "INVALID_REQUEST: direction (up|down) required",
        )
    if (direction != "up" && direction != "down") {
      return GatewaySession.InvokeResult.error(
        code = "INVALID_REQUEST",
        message = "INVALID_REQUEST: direction must be \"up\" or \"down\"",
      )
    }
    val svc = service() ?: return notEnabled()
    val scrolled = svc.scroll(direction)
    return if (scrolled) {
      ok("""{"scrolled":true,"direction":"$direction"}""")
    } else {
      GatewaySession.InvokeResult.error(
        code = "GESTURE_FAILED",
        message = "GESTURE_FAILED: scroll dispatch rejected",
      )
    }
  }

  fun handleTextInput(paramsJson: String?): GatewaySession.InvokeResult {
    val text =
      stringArg(paramsJson, "text")
        ?: return GatewaySession.InvokeResult.error(
          code = "INVALID_REQUEST",
          message = "INVALID_REQUEST: text required",
        )
    val svc = service() ?: return notEnabled()
    return if (svc.setTextOnFocused(text)) {
      ok("""{"typed":true,"length":${text.length}}""")
    } else {
      GatewaySession.InvokeResult.error(
        code = "NO_FOCUSED_INPUT",
        message = "NO_FOCUSED_INPUT: focus an editable field first (e.g. tap the text box)",
      )
    }
  }

  fun handleSystemBack(): GatewaySession.InvokeResult {
    val svc = service() ?: return notEnabled()
    return if (svc.pressBack()) {
      ok("""{"ok":true}""")
    } else {
      GatewaySession.InvokeResult.error(
        code = "GESTURE_FAILED",
        message = "GESTURE_FAILED: back action rejected",
      )
    }
  }

  fun handleSystemHome(): GatewaySession.InvokeResult {
    val svc = service() ?: return notEnabled()
    return if (svc.pressHome()) {
      ok("""{"ok":true}""")
    } else {
      GatewaySession.InvokeResult.error(
        code = "GESTURE_FAILED",
        message = "GESTURE_FAILED: home action rejected",
      )
    }
  }

  fun handleSystemRecents(): GatewaySession.InvokeResult {
    val svc = service() ?: return notEnabled()
    return if (svc.pressRecents()) {
      ok("""{"ok":true}""")
    } else {
      GatewaySession.InvokeResult.error(
        code = "GESTURE_FAILED",
        message = "GESTURE_FAILED: recents action rejected",
      )
    }
  }
}
