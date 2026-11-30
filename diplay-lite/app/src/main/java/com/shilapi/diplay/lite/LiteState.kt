package com.shilapi.diplay.lite

object LiteState {
    enum class Phase { IDLE, CONNECTING, ACTIVE, FAILED }

    enum class CoarseState { C0, C1, C2, C3, C4 }

    enum class UiStateCode(val code: String, val coarse: CoarseState) {
        S01("S-01", CoarseState.C0),
        S02("S-02", CoarseState.C1),
        S03("S-03", CoarseState.C1),
        S04("S-04", CoarseState.C1),
        S05("S-05", CoarseState.C1),
        S06("S-06", CoarseState.C1),
        S07("S-07", CoarseState.C1),
        S08("S-08", CoarseState.C2),
        S09("S-09", CoarseState.C2),
        S10("S-10", CoarseState.C2),
        S11("S-11", CoarseState.C3),
        S12("S-12", CoarseState.C0),
        S13("S-13", CoarseState.C3),
        S14("S-14", CoarseState.C0),
        S15("S-15", CoarseState.C0),
        S16("S-16", CoarseState.C2),
        S17("S-17", CoarseState.C1),
        S18("S-18", CoarseState.C1),
        S19("S-19", CoarseState.C2),
        S20("S-20", CoarseState.C1),
        S21("S-21", CoarseState.C1),
        S22("S-22", CoarseState.C1),
        S23("S-23", CoarseState.C2),
        S24("S-24", CoarseState.C2),
        S25("S-25", CoarseState.C2),
        S26("S-26", CoarseState.C2),
        S27("S-27", CoarseState.C4),
        S28("S-28", CoarseState.C2),
    }

    @Volatile var running = false
    @Volatile var phase = Phase.IDLE
    @Volatile var statusText = "未连接"

    @Volatile var statusCode: UiStateCode = UiStateCode.S01

    @Volatile var coarse: CoarseState = CoarseState.C0

    @Volatile var failureClass: LiteLog.FailureClass = LiteLog.FailureClass.Unknown

    @Volatile var reenumerating = false

    val active: Boolean get() = phase == Phase.ACTIVE
}
