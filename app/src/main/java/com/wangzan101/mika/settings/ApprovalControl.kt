package com.wangzan101.mika.settings

import com.wangzan101.mika.core.action.ApprovalSettings
import com.wangzan101.mika.core.safety.gate.ConfirmationGate

/**
 * 一个任务自己的审批设置:自主与否是开工时取全局的,之后跟着设置里的「自主模式」变([set]);
 * YOLO 是另一个开关,开工时取全局值,之后跟着设置里的「YOLO 模式」变([setYolo])。
 * 询问时只有付款先问;自主时连付款也不问;YOLO 跳过所有授权确认。
 */
class RunApproval(
    startAutonomous: Boolean,
    startYolo: Boolean = false,
    /** 电脑经 MCP 交来的、或带通知提醒的任务:不跟全局「自主模式」变,只跟「YOLO 模式」变。 */
    val pinnedAsk: Boolean = false,
) : ApprovalSettings {
    /** 开工时就是自主:这个任务没有确认关卡,也不给 request_confirmation;中途关掉自主留给下一个任务。 */
    val startedAutonomous: Boolean = startAutonomous
    /** 开工时就是 YOLO:确认关卡仍然建着,好让中途关掉 YOLO 后恢复原来的确认。 */
    val startedYolo: Boolean = startYolo
    @Volatile private var auto = startAutonomous
    @Volatile private var yolo = startYolo

    override fun autonomous(): Boolean = auto
    override fun yolo(): Boolean = yolo

    fun set(autonomous: Boolean) {
        auto = autonomous
    }

    fun setYolo(on: Boolean) {
        yolo = on
    }

    /** 这个任务(和它的子任务)用的付款确认关卡:开工时是询问才有,每次一份新的;YOLO 也建着,便于中途关掉后恢复。 */
    fun gate(): ConfirmationGate? = if (startedAutonomous) null else ConfirmationGate()
}

/**
 * 询问 / 自主是一个全局开关,存在 [ApprovalStore.autonomous],默认询问。每个任务开工时拿一份自己的([start]);
 * 换开关([setAutonomous]/[setYolo]):存下来管之后的任务,正在跑的任务也跟着换。
 * YOLO 优先于「一律按询问」的任务(电脑经 MCP 交来的、带通知提醒的),打开后这些任务也不再问。
 */
class ApprovalControl(private val store: ApprovalStore) {
    private val runs = mutableSetOf<RunApproval>()

    /**
     * [alwaysAsk] 为 true 的任务不跟「自主模式」变,一律按询问开工;只有打开「YOLO 模式」时才跟着放行。两种:
     * - 电脑经 MCP 交来的任务:付款这一步在这类任务里永远不做(审批判定对非手机发起的一律拒绝),远端没有办法让它放行。
     * - 对话里有通知提醒的任务(见 [com.wangzan101.mika.core.agent.NoticeTurn]):对话里带着别人写的字,付款照样先问用户。
     */
    @Synchronized fun start(alwaysAsk: Boolean = false): RunApproval =
        RunApproval(
            startAutonomous = !alwaysAsk && store.autonomous.value,
            startYolo = store.yolo.value,
            pinnedAsk = alwaysAsk,
        ).also { runs += it }

    @Synchronized fun end(run: RunApproval) {
        runs -= run
    }

    @Synchronized fun setAutonomous(on: Boolean) {
        store.setAutonomous(on)
        runs.forEach { if (!it.pinnedAsk) it.set(on) }
    }

    @Synchronized fun setYolo(on: Boolean) {
        store.setYolo(on)
        runs.forEach { it.setYolo(on) }
    }
}
