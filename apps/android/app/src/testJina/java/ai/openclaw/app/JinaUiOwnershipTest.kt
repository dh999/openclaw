package ai.openclaw.app

import org.junit.Assert.assertEquals
import org.junit.Test

class JinaUiOwnershipTest {
  @Test fun overlappingHandoffKeepsForegroundAndRestoresSurvivingOwner() {
    val foreground = mutableListOf<Boolean>()
    val owners = mutableListOf<String?>()
    val ui = NodeUiOwnership<String>({ true }, foreground::add, owners::add)
    ui.started("kiosk")
    ui.bind()
    ui.started("manager")
    ui.resumed("manager")
    ui.stopped("manager")
    assertEquals(listOf(true), foreground)
    assertEquals(listOf("kiosk", "manager", "kiosk"), owners)
    ui.stopped("kiosk")
    assertEquals(listOf(true, false), foreground)
    assertEquals(listOf("kiosk", "manager", "kiosk", null), owners)
  }

  @Test fun resumeOrderSelectsTheVisibleEligibleOwner() {
    val owners = mutableListOf<String?>()
    val ui = NodeUiOwnership<String>({ it != "non-owner" }, {}, owners::add)
    ui.started("kiosk")
    ui.started("manager")
    ui.bind()
    ui.resumed("kiosk")
    ui.started("non-owner")
    ui.stopped("kiosk")
    assertEquals(listOf("manager", "kiosk", "manager"), owners)
  }

  @Test fun lateRuntimeBindingUsesCurrentStateAndIsIdempotent() {
    val foreground = mutableListOf<Boolean>()
    val owners = mutableListOf<String?>()
    val ui = NodeUiOwnership<String>({ true }, foreground::add, owners::add)
    ui.started("kiosk")
    ui.stopped("kiosk")
    ui.bind()
    ui.bind()
    assertEquals(listOf(false), foreground)
    assertEquals(listOf<String?>(null), owners)
  }

  @Test fun bindSuppliesOwnerBeforeForegroundWorkIsEnabled() {
    val events = mutableListOf<String>()
    val ui = NodeUiOwnership<String>({ true }, { events.add("foreground:$it") }, { events.add("owner:$it") })
    ui.started("kiosk")
    ui.bind()
    assertEquals(listOf("owner:kiosk", "foreground:true"), events)
  }
}
