package io.github.taksssss.carone

/**
 * 本地投屏 AudioTrack 固定输出格式（纯逻辑可自测）：48kHz / 双声道 / 16bit。
 * 对端 CFG 采样率横跳只换重采样器，不动轨、不清队列，避免可听见的卡顿。
 * 8bit 不在这里处理，由 CarlifeAudio 走重建分支。
 */
object AudioOutFormat {

    /** 输出轨固定采样率，与浏览器那一路一致。 */
    const val RATE = 48000

    /** 输出轨固定双声道。 */
    const val CH = 2

    /** 输出轨固定 16bit。 */
    const val BITS = 16

    /** 每帧字节数（双声道 16bit = 4）。 */
    const val BYTES_PER_FRAME = CH * (BITS / 8)

    /** 采样率或声道不同才需要重采样；位深不在这里判（8bit 走重建分支）。 */
    @JvmStatic
    fun needsResample(srcRate: Int, srcCh: Int): Boolean =
        srcRate != RATE || srcCh != CH

    /** 恒 false（位深 16bit 时）：采样率/声道变化由重采样器吸收，轨保持不动。 */
    @JvmStatic
    fun needRebuildTrack(oldRate: Int, oldCh: Int, newRate: Int, newCh: Int): Boolean = false

    /** 重采样器缓存键：只有源格式真的变了才换 [Resample.Stream]。 */
    @JvmStatic
    fun resamplerKey(srcRate: Int, srcCh: Int): String = srcRate.toString() + "x" + srcCh
}
