package com.volam.cloneandroid.core

import com.volam.cloneandroid.data.AccountRecord
import com.volam.cloneandroid.data.AppSettings
import com.volam.cloneandroid.data.MAX_ACCOUNTS_PER_IP
import com.volam.cloneandroid.data.ProxyGroup
import com.volam.cloneandroid.data.WorkerRuntimeState
import com.volam.cloneandroid.data.normNoAccent
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone

val BOSS_HK_SLOTS_MIN = intArrayOf(12 * 60, 15 * 60 + 30, 19 * 60 + 30, 22 * 60)
const val BOSS_HK_DURATION_MIN = 30

data class VnClock(
    val vnDate: String,
    val curMin: Int,
    val hour: Int,
    val minute: Int
)

data class BossHkWindow(
    val active: Boolean,
    val phase: String, // PREP | FIGHT | IDLE
    val slotMin: Int = 0,
    val slotId: String = "",
    val label: String = "",
    val minutesRemaining: Int = 0,
    val nextSlotMin: Int = 0,
    val nextLabel: String = "",
    val minutesUntilNext: Int = 0
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("active", active)
        put("phase", phase)
        put("slotMin", slotMin)
        put("slotId", slotId)
        put("label", label)
        put("minutesRemaining", minutesRemaining)
        put("nextSlotMin", nextSlotMin)
        put("nextLabel", nextLabel)
        put("minutesUntilNext", minutesUntilNext)
    }
}

data class IpGuardResult(
    val allowed: Boolean,
    val current: Int,
    val cap: Int,
    val reason: String = ""
)

data class GroupShiftPlan(
    val groupId: String,
    val groupName: String,
    val proxyUrl: String,
    val cap: Int,
    val totalAccounts: Int,
    val needsRotation: Boolean,
    val rotationEnabled: Boolean,
    val shifts: List<List<AccountRecord>>,
    val pinnedMains: List<AccountRecord>,
    val overflowCount: Int = 0
)

data class FarmDoneEval(
    val done: Boolean,
    val reason: String,
    val waitingFor: List<String> = emptyList()
)

data class QueuedStartItem(
    val account: AccountRecord,
    val mailSweepOnly: Boolean
)

data class DynamicQueuePlan(
    val toStart: List<QueuedStartItem>,
    val remainingTodayCount: Int
)

data class BossWavePlan(
    val effectiveMode: String,
    val globalBossCap: Int,
    val doneCount: Int,
    val pendingCount: Int,
    val totalEnabled: Int,
    val toStop: List<AccountRecord>,
    val toStart: List<AccountRecord>
)

private fun formatHHMM(totalMin: Int): String {
    val m = ((totalMin % (24 * 60)) + (24 * 60)) % (24 * 60)
    val hh = (m / 60).toString().padStart(2, '0')
    val mm = (m % 60).toString().padStart(2, '0')
    return "$hh:$mm"
}

fun getVnClock(nowMs: Long = System.currentTimeMillis()): VnClock {
    val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
    cal.timeInMillis = nowMs + 7L * 3600_000L
    val year = cal.get(Calendar.YEAR)
    val month = cal.get(Calendar.MONTH) + 1
    val day = cal.get(Calendar.DAY_OF_MONTH)
    val hour = cal.get(Calendar.HOUR_OF_DAY)
    val minute = cal.get(Calendar.MINUTE)
    return VnClock(
        vnDate = "$year-$month-$day",
        curMin = hour * 60 + minute,
        hour = hour,
        minute = minute
    )
}

fun normalizeSlotId(slotId: String?): String {
    val raw = (slotId ?: "").trim()
    if (raw.isEmpty()) return ""
    val parts = raw.split('_')
    if (parts.size != 2) return raw
    val segs = parts[0].split('-').map { it.toIntOrNull() }
    val minVal = parts[1].toIntOrNull()
    if (segs.size == 3 && segs.all { it != null } && minVal != null) {
        return "${segs[0]}-${segs[1]}-${segs[2]}_$minVal"
    }
    return raw
}

fun getBossHkWindow(
    nowMs: Long = System.currentTimeMillis(),
    prepMinutes: Int = 3,
    durationMinutes: Int = BOSS_HK_DURATION_MIN
): BossHkWindow {
    val prep = prepMinutes.coerceAtLeast(0)
    val dur = durationMinutes.coerceAtLeast(1)
    val clk = getVnClock(nowMs)

    for (slotMin in BOSS_HK_SLOTS_MIN) {
        val prepStart = slotMin - prep
        val end = slotMin + dur
        if (clk.curMin in prepStart until end) {
            return BossHkWindow(
                active = true,
                phase = if (clk.curMin < slotMin) "PREP" else "FIGHT",
                slotMin = slotMin,
                slotId = "${clk.vnDate}_$slotMin",
                label = formatHHMM(slotMin),
                minutesRemaining = end - clk.curMin
            )
        }
    }

    val nextToday = BOSS_HK_SLOTS_MIN.firstOrNull { it > clk.curMin }
    val nextSlotMin = nextToday ?: BOSS_HK_SLOTS_MIN[0]
    val untilMin = if (nextToday != null) (nextToday - clk.curMin) else ((24 * 60 - clk.curMin) + BOSS_HK_SLOTS_MIN[0])
    return BossHkWindow(
        active = false,
        phase = "IDLE",
        nextSlotMin = nextSlotMin,
        nextLabel = formatHHMM(nextSlotMin),
        minutesUntilNext = untilMin
    )
}

fun buildShiftPlan(
    accounts: List<AccountRecord>,
    proxyGroups: List<ProxyGroup>,
    settings: AppSettings
): Map<String, GroupShiftPlan> {
    val globalCap = settings.maxAccountsPerIp.coerceIn(1, MAX_ACCOUNTS_PER_IP)
    val rotationEnabled = settings.shiftRotationEnabled
    val groupsById = proxyGroups.associateBy { it.id }

    val byProxy = LinkedHashMap<String, MutableList<AccountRecord>>()
    for (g in proxyGroups) byProxy[g.id] = mutableListOf()
    for (acc in accounts) {
        if (!acc.enabled) continue
        val pid = if (groupsById.containsKey(acc.proxyGroupId)) acc.proxyGroupId else "direct"
        byProxy.getOrPut(pid) { mutableListOf() }.add(acc)
    }

    val plan = LinkedHashMap<String, GroupShiftPlan>()
    for ((groupId, list) in byProxy.entries) {
        val g = groupsById[groupId]
        val gName = g?.name ?: groupId
        val gUrl = g?.proxyUrl ?: ""
        val cap = (g?.maxOnline ?: globalCap).coerceAtMost(globalCap).coerceIn(1, MAX_ACCOUNTS_PER_IP)
        val mains = list.filter { it.role == "MAIN" }
        val clones = list.filter { it.role != "MAIN" }

        if (list.size <= cap) {
            plan[groupId] = GroupShiftPlan(
                groupId = groupId,
                groupName = gName,
                proxyUrl = gUrl,
                cap = cap,
                totalAccounts = list.size,
                needsRotation = false,
                rotationEnabled = rotationEnabled,
                shifts = if (list.isNotEmpty()) listOf(list) else emptyList(),
                pinnedMains = mains
            )
            continue
        }

        val keepClones = clones.filter { it.keepRunningAfterDaily }
        val normalClones = clones.filter { !it.keepRunningAfterDaily }
        val pinCandidates = mains + keepClones
        val pinnedMains = if (normalClones.isNotEmpty()) pinCandidates.take((cap - 1).coerceAtLeast(0)) else pinCandidates.take(cap)
        val rotatable = normalClones + pinCandidates.drop(pinnedMains.size)
        val slotPerShift = (cap - pinnedMains.size).coerceAtLeast(1)

        if (!rotationEnabled) {
            val single = pinnedMains + rotatable.take(slotPerShift)
            plan[groupId] = GroupShiftPlan(
                groupId = groupId,
                groupName = gName,
                proxyUrl = gUrl,
                cap = cap,
                totalAccounts = list.size,
                needsRotation = true,
                rotationEnabled = false,
                shifts = listOf(single),
                pinnedMains = pinnedMains,
                overflowCount = list.size - single.size
            )
            continue
        }

        val bucketMap = sortedMapOf<Int, MutableList<AccountRecord>>()
        val autoQueue = mutableListOf<AccountRecord>()
        for (acc in rotatable) {
            if (acc.shiftGroup > 0) {
                val b = bucketMap.getOrPut(acc.shiftGroup) { mutableListOf() }
                if (b.size < slotPerShift) b.add(acc) else autoQueue.add(acc)
            } else {
                autoQueue.add(acc)
            }
        }
        val rawBatches = bucketMap.values.toMutableList()
        for (batch in autoQueue.chunked(slotPerShift)) {
            rawBatches.add(batch.toMutableList())
        }
        val shifts = rawBatches.map { pinnedMains + it }
        plan[groupId] = GroupShiftPlan(
            groupId = groupId,
            groupName = gName,
            proxyUrl = gUrl,
            cap = cap,
            totalAccounts = list.size,
            needsRotation = true,
            rotationEnabled = true,
            shifts = shifts,
            pinnedMains = pinnedMains
        )
    }
    return plan
}

fun canStartAccountOnIp(
    targetAccount: AccountRecord,
    runningAccounts: List<AccountRecord>,
    proxyGroups: List<ProxyGroup>,
    settings: AppSettings
): IpGuardResult {
    val globalCap = settings.maxAccountsPerIp.coerceIn(1, MAX_ACCOUNTS_PER_IP)
    val pid = targetAccount.proxyGroupId.ifBlank { "direct" }
    val g = proxyGroups.find { it.id == pid }
    val cap = (g?.maxOnline ?: globalCap).coerceAtMost(globalCap).coerceIn(1, MAX_ACCOUNTS_PER_IP)
    val onlineSameIp = runningAccounts.count {
        it.id != targetAccount.id && it.proxyGroupId.ifBlank { "direct" } == pid
    }
    if (onlineSameIp >= cap) {
        return IpGuardResult(
            allowed = false,
            current = onlineSameIp,
            cap = cap,
            reason = "Nhóm IP \"${g?.name ?: pid}\" đã đủ $onlineSameIp/$cap acc online (giới hạn game <= 8 acc/IP)."
        )
    }
    return IpGuardResult(allowed = true, current = onlineSameIp, cap = cap)
}

fun evaluateAccountFarmDone(
    account: AccountRecord,
    runtime: WorkerRuntimeState?,
    settings: AppSettings,
    vnDate: String,
    nowMs: Long = System.currentTimeMillis()
): FarmDoneEval {
    if (account.dailyProgress.farmDoneDate.isNotEmpty() && account.dailyProgress.farmDoneDate == vnDate) {
        return FarmDoneEval(done = true, reason = "ALREADY_DONE", waitingFor = emptyList())
    }
    if (runtime == null || runtime.status != "RUNNING" || !runtime.autoInstalled) {
        return FarmDoneEval(done = false, reason = "NOT_READY")
    }

    val startedAt = runtime.startedAt ?: return FarmDoneEval(done = false, reason = "SETTLING")
    val maxMs = settings.maxMinutesPerAccount.coerceAtLeast(15) * 60_000L
    if ((nowMs - startedAt) >= maxMs) {
        return FarmDoneEval(done = true, reason = "TIMEOUT", waitingFor = emptyList())
    }

    val tel = runtime.telemetry
    if ((nowMs - startedAt) < 60_000L || !tel.has("dtDone")) {
        return FarmDoneEval(done = false, reason = "SETTLING")
    }

    val ac = account.autoConfig
    val onlyTower = ac.thapNeDon
    val afterTower = !onlyTower && ac.afterDailyEnabled && ac.thap && !ac.afterDailyFarm
    val needsTower = onlyTower || afterTower

    val levelVal = if (tel.has("level") && !tel.isNull("level")) tel.optInt("level", 0) else 0
    val lowLevel = levelVal in 1 until 20

    val dtOk = onlyTower || !ac.dt || lowLevel || tel.optBoolean("dtDone", false) || tel.optString("daTauQuest", "").contains("(Xong)")
    val pbOk = onlyTower || !ac.pb || tel.optBoolean("pbDone", false)

    val knbCap = ac.knbMua.coerceIn(0, 1000)
    val knbRemNull = !tel.has("knbRem") || tel.isNull("knbRem")
    val knbRemZero = !knbRemNull && tel.optInt("knbRem", 1) == 0
    val hasAffordableField = tel.has("knbAffordable") && !tel.isNull("knbAffordable")
    val settledForAffordable = tel.optBoolean("knbSynced", false) || (nowMs - startedAt) >= 120_000L
    val cantAffordSynced = if (hasAffordableField) {
        tel.optInt("knbAffordable", 0) <= 0 && settledForAffordable
    } else {
        tel.has("goldNow") && !tel.isNull("goldNow") && tel.optLong("goldNow", Long.MAX_VALUE) < 10_000L
    }
    val knbOk = onlyTower ||
        knbCap == 0 ||
        lowLevel ||
        tel.optBoolean("knbFlagDone", false) ||
        tel.optInt("knbDone", 0) >= knbCap ||
        knbRemZero ||
        cantAffordSynced

    val needsDhb = !onlyTower && ac.doiNguyenLieu.any { normNoAccent(it).contains("dai hong bao") }
    val dhbExchangedOk = !needsDhb ||
        tel.optInt("dhbDone", 0) >= 1 ||
        tel.optBoolean("evAllDone", false) ||
        tel.optBoolean("dhbUnavailable", false) ||
        tel.optString("daiHongBao", "").startsWith("1/")
    val dhbOpenedOk = onlyTower || !ac.dungDaiHongBao || tel.optInt("dhbInBag", 0) == 0
    val towerOk = !needsTower || tel.optBoolean("towerDone", false)

    val waitingFor = mutableListOf<String>()
    if (!dtOk) waitingFor.add("DT")
    if (!pbOk) waitingFor.add("PB")
    if (!knbOk) waitingFor.add("KNB")
    if (!dhbExchangedOk) waitingFor.add("ĐHB")
    if (!dhbOpenedOk) waitingFor.add("Mở ĐHB")
    if (!towerOk) waitingFor.add("Leo Tháp")

    return if (waitingFor.isEmpty()) {
        FarmDoneEval(done = true, reason = "COMPLETE", waitingFor = emptyList())
    } else {
        FarmDoneEval(done = false, reason = "IN_PROGRESS", waitingFor = waitingFor)
    }
}

fun selectNextAccountsForDynamicQueue(
    accounts: List<AccountRecord>,
    runningIds: Set<String>,
    pausedIds: Set<String> = emptySet(),
    proxyGroups: List<ProxyGroup>,
    settings: AppSettings,
    vnDate: String,
    pendingMainMailSweep: Boolean = false
): DynamicQueuePlan {
    val globalMaxPerIp = settings.maxAccountsPerIp.coerceIn(1, MAX_ACCOUNTS_PER_IP)
    val globalCap = if (settings.maxConcurrentTabs > 0) settings.maxConcurrentTabs else Int.MAX_VALUE
    val groupsById = proxyGroups.associateBy { it.id }

    val activeIds = runningIds + pausedIds
    val onlineByGroup = mutableMapOf<String, Int>()
    var totalOnline = 0
    for (acc in accounts) {
        if (!activeIds.contains(acc.id)) continue
        totalOnline++
        val pid = if (groupsById.containsKey(acc.proxyGroupId)) acc.proxyGroupId else "direct"
        onlineByGroup[pid] = (onlineByGroup[pid] ?: 0) + 1
    }

    val remainingTodayCount = accounts.count { it.enabled && it.dailyProgress.farmDoneDate != vnDate }
    val eligibleIdle = accounts.filter { it.enabled && !activeIds.contains(it.id) }
    val seen = HashSet<String>()
    val ordered = mutableListOf<QueuedStartItem>()

    // 1. MAIN missing charName & not done today first
    for (acc in eligibleIdle) {
        if (acc.role == "MAIN" && acc.charName.isEmpty() && acc.dailyProgress.farmDoneDate != vnDate) {
            seen.add(acc.id)
            ordered.add(QueuedStartItem(acc, mailSweepOnly = false))
        }
    }
    // 2. Option 1: Keep-running accounts reopen FIRST (after Boss HK or when slot frees)
    for (acc in eligibleIdle) {
        if (seen.contains(acc.id)) continue
        if (acc.keepRunningAfterDaily) {
            seen.add(acc.id)
            ordered.add(QueuedStartItem(acc, mailSweepOnly = false))
        }
    }
    // 3. Any enabled account not yet farmDone today
    for (acc in eligibleIdle) {
        if (seen.contains(acc.id)) continue
        if (acc.dailyProgress.farmDoneDate != vnDate) {
            seen.add(acc.id)
            ordered.add(QueuedStartItem(acc, mailSweepOnly = false))
        }
    }
    // 4. Pending MAIN mail sweep
    if (pendingMainMailSweep) {
        for (acc in eligibleIdle) {
            if (seen.contains(acc.id)) continue
            if (acc.role == "MAIN") {
                seen.add(acc.id)
                ordered.add(QueuedStartItem(acc, mailSweepOnly = true))
            }
        }
    }

    val toStart = mutableListOf<QueuedStartItem>()
    for (item in ordered) {
        if (totalOnline >= globalCap) break
        val pid = if (groupsById.containsKey(item.account.proxyGroupId)) item.account.proxyGroupId else "direct"
        val groupCap = (groupsById[pid]?.maxOnline ?: globalMaxPerIp).coerceAtMost(globalMaxPerIp).coerceIn(1, MAX_ACCOUNTS_PER_IP)
        val cur = onlineByGroup[pid] ?: 0
        if (cur >= groupCap) continue
        toStart.add(item)
        totalOnline++
        onlineByGroup[pid] = cur + 1
    }

    return DynamicQueuePlan(toStart = toStart, remainingTodayCount = remainingTodayCount)
}

fun selectBossHkWavePlan(
    accounts: List<AccountRecord>,
    runningAccounts: List<AccountRecord>,
    pausedIds: Set<String> = emptySet(),
    proxyGroups: List<ProxyGroup>,
    settings: AppSettings,
    bossWindow: BossHkWindow,
    vnDate: String,
    timedOutIds: Set<String> = emptySet()
): BossWavePlan {
    val groupsById = proxyGroups.associateBy { it.id }
    val enabled = accounts.filter { it.enabled }
    val activeGroupsCount = enabled.map { if (groupsById.containsKey(it.proxyGroupId)) it.proxyGroupId else "direct" }.toSet().size

    val effectiveMode = when (settings.bossHkMode) {
        "AUTO" -> if (activeGroupsCount > 1) "ALL_GROUPS_BURST" else "RELAY_WAVE"
        "RELAY_WAVE", "ALL_GROUPS_BURST" -> settings.bossHkMode
        else -> "RELAY_WAVE"
    }

    val baseMaxTabs = settings.maxConcurrentTabs
    val burstMax = settings.bossHkBurstMaxTabs.coerceAtLeast(4)
    val globalBossCap = if (effectiveMode == "ALL_GROUPS_BURST") {
        maxOf(if (baseMaxTabs > 0) baseMaxTabs else MAX_ACCOUNTS_PER_IP, burstMax)
    } else {
        if (baseMaxTabs > 0) baseMaxTabs else MAX_ACCOUNTS_PER_IP
    }

    val targetSlot = normalizeSlotId(bossWindow.slotId)
    fun hasClearedSlot(acc: AccountRecord): Boolean {
        if (targetSlot.isEmpty() || acc.dailyProgress.bossHkKillsDate != vnDate) return false
        return acc.dailyProgress.bossHkSlotsDone.any { normalizeSlotId(it) == targetSlot }
    }
    fun killsToday(acc: AccountRecord): Int =
        if (acc.dailyProgress.bossHkKillsDate == vnDate) acc.dailyProgress.bossHkKillsToday else 0

    var doneCount = 0
    var pendingCount = 0
    for (acc in enabled) {
        if (hasClearedSlot(acc)) doneCount++ else pendingCount++
    }

    val runningIds = runningAccounts.map { it.id }.toSet()
    val activeIds = runningIds + pausedIds

    val pendingIdle = enabled.withIndex()
        .filter { (_, acc) -> !activeIds.contains(acc.id) && !hasClearedSlot(acc) }
        .sortedWith(
            compareBy<IndexedValue<AccountRecord>>(
                { if (timedOutIds.contains(it.value.id)) 1 else 0 },
                { killsToday(it.value) },
                { it.index }
            )
        )
        .map { it.value }

    val pendingGroupsNeedSlot = pendingIdle.map {
        if (groupsById.containsKey(it.proxyGroupId)) it.proxyGroupId else "direct"
    }.toSet()

    val totalCurrentOnline = runningAccounts.size + accounts.count { !runningIds.contains(it.id) && pausedIds.contains(it.id) }
    val globalNeedSlots = pendingIdle.isNotEmpty() && totalCurrentOnline >= globalBossCap

    val toStop = mutableListOf<AccountRecord>()
    if (pendingIdle.isNotEmpty()) {
        val doneRunning = runningAccounts
            .filter { !pausedIds.contains(it.id) && hasClearedSlot(it) }
            .sortedBy { if (it.keepRunningAfterDaily) 1 else 0 }
        for (rAcc in doneRunning) {
            val pid = if (groupsById.containsKey(rAcc.proxyGroupId)) rAcc.proxyGroupId else "direct"
            if (pendingGroupsNeedSlot.contains(pid) || globalNeedSlots) {
                toStop.add(rAcc)
            }
        }
    }

    val stopIds = toStop.map { it.id }.toSet()
    val simulatedOnline = accounts.filter {
        !stopIds.contains(it.id) && (runningIds.contains(it.id) || pausedIds.contains(it.id))
    }.toMutableList()

    val toStart = mutableListOf<AccountRecord>()
    for (acc in pendingIdle) {
        if (simulatedOnline.size >= globalBossCap) break
        val guard = canStartAccountOnIp(acc, simulatedOnline, proxyGroups, settings)
        if (!guard.allowed) continue
        toStart.add(acc)
        simulatedOnline.add(acc)
    }

    return BossWavePlan(
        effectiveMode = effectiveMode,
        globalBossCap = globalBossCap,
        doneCount = doneCount,
        pendingCount = pendingCount,
        totalEnabled = enabled.size,
        toStop = toStop,
        toStart = toStart
    )
}
