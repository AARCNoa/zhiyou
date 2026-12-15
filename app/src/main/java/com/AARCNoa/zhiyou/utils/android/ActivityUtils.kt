@file:SuppressLint("DiscouragedPrivateApi", "PrivateApi")

package com.AARCNoa.zhiyou.utils.android

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityThread
import android.os.IBinder
import android.util.ArrayMap
import dev.ujhhgtg.reflekt.utils.makeAccessible
import com.AARCNoa.zhiyou.utils.WeLogger

private val mActivitiesField = ActivityThread::class.java.getDeclaredField("mActivities").makeAccessible()
private val pausedField = ActivityThread.ActivityClientRecord::class.java.getDeclaredField("paused").makeAccessible()
private val activityField = ActivityThread.ActivityClientRecord::class.java.getDeclaredField("activity").makeAccessible()

fun getTopMostActivity(allowPaused: Boolean = false): Activity? = runCatching {
    val currentActivityThread = ActivityThread.currentActivityThread()

    @Suppress("UNCHECKED_CAST")
    val activities = mActivitiesField.get(currentActivityThread) as ArrayMap<IBinder, ActivityThread.ActivityClientRecord>

    // 从栈顶往下找「最后一个仍在前台」的 Activity：原来 `values.filter + mapNotNull + lastOrNull`
    // 每次调用要建三个中间集合，而朋友圈滚动 / 首帧会按事件反复调到这里（几十次每秒）。
    // `ArrayMap` 的迭代顺序就是索引顺序，所以倒序找到的第一个就是原来的 `lastOrNull()`。
    for (i in activities.size - 1 downTo 0) {
        val record = activities.valueAt(i)
        if (!allowPaused && pausedField.get(record) != false) continue
        (activityField.get(record) as? Activity)?.let { return@runCatching it }
    }
    null
}.getOrElse {
    WeLogger.e("getTopMostActivity", "failed to get top-most activity", it)
    null
}

val Activity.currentWxId: String?
    get() {
        return intent.getStringExtra("Contact_User")
            ?: intent.getStringExtra("RoomInfo_Id")
            ?: intent.getStringExtra("room_name")
            ?: intent.getStringExtra("Contact_ChatRoomId")
            ?: intent.getStringExtra("Chat_User")
    }
