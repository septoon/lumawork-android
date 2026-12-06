package ru.lumastack.lumawork.ui.shell

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.TimeUnit
import ru.lumastack.lumawork.DebugPreviewActivity

internal fun Instrumentation.runStartupDrawerCheck() {
    val result = runCatching {
        val activity = startActivitySync(Intent(targetContext, DebugPreviewActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("screen", "slow-requests")) as DebugPreviewActivity
        try {
            awaitNode("Открыть меню")
            val loads = DebugPreviewActivity.requestLoadsStarted
            check(loads.await(25, TimeUnit.SECONDS)) { "Active and archive loads did not start; remaining: ${loads.count}" }
            tap(awaitNode("Открыть меню"))
            awaitNode("Заявки").click()
            awaitNode("Закрытые").click()
            awaitNode("Обновляю список заявок")
            tap(awaitNode("Открыть меню"))
            awaitNode("Инженер")
        } finally {
            runOnMainSync { activity.finish() }
        }
    }
    finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
        putBoolean("passed", result.isSuccess)
        putString("stream", result.fold({ "PASS: drawer opens during active and archive refresh\n" },
            { "FAIL: ${it.stackTraceToString()}\n" }))
    })
}

private fun Instrumentation.awaitNode(label: String): AccessibilityNodeInfo {
    val deadline = SystemClock.uptimeMillis() + 8_000
    while (SystemClock.uptimeMillis() < deadline) {
        uiAutomation.rootInActiveWindow?.findVisible(label)?.let { return it }
        SystemClock.sleep(100)
    }
    error("Missing visible node: $label")
}

private fun AccessibilityNodeInfo.findVisible(label: String): AccessibilityNodeInfo? {
    if (isVisibleToUser && (text?.toString() == label || contentDescription?.toString() == label)) return this
    for (index in 0 until childCount) getChild(index)?.findVisible(label)?.let { return it }
    return null
}

private fun AccessibilityNodeInfo.click() {
    val target = generateSequence(this) { it.parent }.firstOrNull { it.isClickable }
    check(target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "Node is not clickable" }
}

private fun Instrumentation.tap(node: AccessibilityNodeInfo) {
    val bounds = Rect().also(node::getBoundsInScreen)
    val pressedAt = SystemClock.uptimeMillis()
    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
        val event = MotionEvent.obtain(pressedAt, SystemClock.uptimeMillis(), action,
            bounds.exactCenterX(), bounds.exactCenterY(), 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            sendPointerSync(event)
        } finally {
            event.recycle()
        }
    }
}
