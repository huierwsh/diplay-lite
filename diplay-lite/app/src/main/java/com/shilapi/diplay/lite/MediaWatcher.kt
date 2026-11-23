package com.shilapi.diplay.lite

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.shilapi.xcertplay.media.MediaPulse

/**
 * 事件驱动的车机页面切换（音乐开始 → 蓝牙音乐页；音乐停止 → 收音机页）。
 *
 * vc330L4 重做判据（2026-11-23 日志实证）：
 * - 原实现只听 A2DP 的 `PLAYING_STATE_CHANGED`。这台车机在 A2DP 里是**接收端**，
 *   Android 4.2 框架没有 sink 角色 ⇒ 该广播一次都不发（音乐连放 16 分钟、0 条）。
 * - 因此改用两条本地可见的信号（两条的切页动作一致：起播切蓝牙音乐页、停止回收音机）：
 *   **A（主）CarPlay 媒体流心跳**：`MediaPulse`，type=102/audioType=media 的包一断即判停。
 *      起播也切蓝牙音乐页——只为把车机音源从收音机切走（否则收音机会和 CarPlay 音乐叠着响）。
 *   **B（备）车机本地 MUSIC 流**：`AudioManager.isMusicActive()` 每 1 秒采样，连续
 *      [LOCAL_SUSTAIN_MS] 为真才认（过滤切歌/提示音的瞬时起流）。这条路才是「车机蓝牙音乐在放」。
 *      MUSIC 流与收音机共用，故加两道门：蓝牙音乐页必须在最近任务里，且不能被收音机页压得更近。
 * - A2DP 广播仍保留：换到别的 ROM（能发这条广播的）时直接当「本地音乐开始」用。
 *
 * 已知局限（写进日志）：收音机在后台放音乐时，MUSIC 流恒为真，无法与手机音乐区分；
 * 这一情形一律按收音机处理（不切页），宁可不动也不把正在放的收音机顶掉。
 */
object MediaWatcher {

    private const val TAG = "btaudio"

    /** 信号采样间隔。 */
    private const val POLL_MS = 1_000L
    /** CarPlay 媒体流：超过这么久没收到包即视为停止。 */
    private const val MEDIA_GAP_MS = 1_500L
    /** 本地 MUSIC 流需要连续为真的时长（过滤瞬时起流）。 */
    private const val LOCAL_SUSTAIN_MS = 8_000L
    /** 音乐停止后多久回收音机（留出切歌/短暂暂停的缓冲）。 */
    private const val RADIO_DELAY_MS = 5_000L
    /** 切到目标页后多久把 DiPlay 抢回前台（给目标页足够时间完成 onCreate 与音频输出）。 */
    private const val RETURN_DELAY_MS = 900L

    /** A2DP 播放状态广播（AOSP 常量，API11+；本机不上报，留作其它 ROM 的加速信号）。 */
    private const val ACTION_A2DP_PLAYING = "android.bluetooth.a2dp.profile.action.PLAYING_STATE_CHANGED"
    private const val EXTRA_A2DP_STATE = "android.bluetooth.a2dp.profile.extra.STATE"
    private const val A2DP_STATE_PLAYING = 10

    private const val SOURCE_NONE = ""
    private const val SOURCE_CARPLAY = "carplay"
    private const val SOURCE_LOCAL = "local"
    private const val SOURCE_A2DP = "a2dp"

    private val handler = Handler(Looper.getMainLooper())
    private var receiver: BroadcastReceiver? = null
    private var appContext: Context? = null
    private var pollRunnable: Runnable? = null

    /** 当前认定的音乐来源；空串 = 没有音乐。 */
    private var source = SOURCE_NONE
    /** 本地 MUSIC 流从什么时刻开始连续为真。 */
    private var localSinceMs = 0L

    /** 幂等启动：重复调用不会注册第二个接收者。 */
    @Synchronized
    fun start(context: Context) {
        val app = context.applicationContext
        if (receiver != null) return
        appContext = app
        val filter = IntentFilter(ACTION_A2DP_PLAYING)
        filter.addAction("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED")
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action == ACTION_A2DP_PLAYING) {
                    val state = intent.getIntExtra(EXTRA_A2DP_STATE, -1)
                    LiteLog.log(TAG, "A2DP 播放状态 state=$state")
                    if (state == A2DP_STATE_PLAYING) {
                        if (source == SOURCE_NONE) {
                            source = SOURCE_A2DP
                            onMusicStarted(SOURCE_A2DP)
                        }
                    } else if (source == SOURCE_A2DP) {
                        source = SOURCE_NONE
                        onMusicStopped(SOURCE_A2DP)
                    }
                } else {
                    val state = intent.getIntExtra(android.bluetooth.BluetoothProfile.EXTRA_STATE, -1)
                    LiteLog.log(TAG, "A2DP 连接状态 state=$state")
                }
            }
        }
        try {
            app.registerReceiver(r, filter)
            receiver = r
            LiteLog.log(TAG, "媒体监听已启动（CarPlay 媒体流 + 车机 MUSIC 流 + A2DP 广播）")
        } catch (error: Throwable) {
            LiteLog.log(TAG, "媒体监听注册失败: ${error.javaClass.name}: ${error.message}")
            return
        }
        schedulePoll()
    }

    /** 会话结束：清状态与心跳，不回收音机（断开≠音乐停止）。 */
    fun onSessionEnded() {
        source = SOURCE_NONE
        localSinceMs = 0L
        MediaPulse.reset()
    }

    private fun schedulePoll() {
        val task = object : Runnable {
            override fun run() {
                try {
                    tick()
                } catch (error: Throwable) {
                    LiteLog.log(TAG, "媒体采样异常: ${error.javaClass.name}: ${error.message}")
                }
                handler.postDelayed(this, POLL_MS)
            }
        }
        pollRunnable = task
        handler.postDelayed(task, POLL_MS)
    }

    private fun tick() {
        val ctx = appContext ?: return

        // ---- 信号 A：CarPlay 媒体流在放 ----
        // vc330L5（用户 2026-11-23 定案）：A 也照样切蓝牙音乐页。
        // 理由：不切的话车机收音机会照放，和 CarPlay 音乐叠在一起（两条音源共存）。
        // 切页 = 让车机把音源从收音机切到蓝牙（此刻无 A2DP 源，故蓝牙侧静音），
        // 收音机随即停掉；900ms 后 DiPlay 回前台，画面与声音都回到 CarPlay。
        if (MediaPulse.silenceMs() < MEDIA_GAP_MS) {
            localSinceMs = 0L
            if (source != SOURCE_CARPLAY) {
                source = SOURCE_CARPLAY
                onMusicStarted(SOURCE_CARPLAY)
            }
            return
        }
        if (source == SOURCE_CARPLAY) {
            // 留 RADIO_DELAY_MS 的缓冲：切歌/短暂暂停常有 1~2 秒空档。
            if (MediaPulse.silenceMs() >= RADIO_DELAY_MS) {
                source = SOURCE_NONE
                onMusicStopped(SOURCE_CARPLAY)
            }
            return
        }

        // ---- 信号 B：车机本地 MUSIC 流（蓝牙音乐页在放）----
        val musicActive = isMusicActive(ctx)
        if (musicActive) {
            if (source != SOURCE_NONE) return
            val now = SystemClock.elapsedRealtime()
            if (localSinceMs == 0L) {
                localSinceMs = now
                return
            }
            if (now - localSinceMs < LOCAL_SUSTAIN_MS) return
            // 一次性判定：无论结论如何都重新计时，避免同一段播放反复打日志。
            localSinceMs = 0L
            when (localMusicEvidence(ctx)) {
                "ok" -> {
                    source = SOURCE_LOCAL
                    onMusicStarted(SOURCE_LOCAL)
                }
                "radio-foreground" ->
                    LiteLog.log(TAG, "MUSIC 流活跃但收音机页在前台 → 判为收音机在放，不切页")
                "radio-newer" ->
                    LiteLog.log(TAG, "MUSIC 流活跃但更近的媒体页是收音机 → 判为收音机在放，不切页")
                else ->
                    LiteLog.log(TAG, "MUSIC 流活跃但最近任务里没有蓝牙音乐页 → 判为车机其它声音，不切页")
            }
            return
        }
        localSinceMs = 0L
        if (source == SOURCE_LOCAL) {
            source = SOURCE_NONE
            onMusicStopped(SOURCE_LOCAL)
        }
    }

    private fun isMusicActive(context: Context): Boolean = try {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        @Suppress("DEPRECATION")
        am.isMusicActive()
    } catch (_: Throwable) {
        false
    }

    /**
     * 本地 MUSIC 流活跃时，判断到底是不是「车机蓝牙音乐」在放。
     *
     * 收音机同样走 MUSIC 流，只能靠页面证据排掉：
     * 1. 收音机页在前台 → 必是收音机；
     * 2. 最近任务里没有蓝牙音乐页 → 没有任何理由切过去；
     * 3. 收音机页比蓝牙音乐页更近（刚被打开过）→ 按收音机处理。
     */
    private fun localMusicEvidence(context: Context): String {
        val radio = resolveRadio(context)
        if (radio != null && isForeground(context, radio)) return "radio-foreground"
        val bt = resolveBtMusic(context, LiteConfig.load(context))
        if (bt == null) return "no-bt-page"
        val tasks = recentTopActivities(context, 5)
        if (tasks.isEmpty()) return "no-bt-page"
        val btIndex = tasks.indexOfFirst { it.packageName == bt.packageName && it.className == bt.className }
        if (btIndex < 0) return "no-bt-page"
        if (radio != null) {
            val radioIndex = tasks.indexOfFirst {
                it.packageName == radio.packageName && it.className == radio.className
            }
            if (radioIndex in 0 until btIndex) return "radio-newer"
        }
        return "ok"
    }

    private fun recentTopActivities(context: Context, limit: Int): List<ComponentName> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            ?: return emptyList()
        return try {
            @Suppress("DEPRECATION")
            am.getRunningTasks(limit).mapNotNull { it.topActivity }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun onMusicStarted(from: String) {
        val ctx = appContext ?: return
        val config = LiteConfig.load(ctx)
        if (!config.btMusicOnPlay) {
            LiteLog.log(TAG, "音乐开始（$from）→ 未开启自动打开蓝牙音乐页")
            return
        }
        val target = resolveBtMusic(ctx, config)
        if (target == null) {
            LiteLog.log(TAG, "音乐开始（$from）→ 未识别到蓝牙音乐页，跳过")
            return
        }
        if (isForeground(ctx, target)) {
            LiteLog.log(TAG, "音乐开始（$from）→ 蓝牙音乐页已在前台，不重复拉起")
            return
        }
        // 只有在「DiPlay 或收音机在前台」时才动手：其它页面（设置/导航等）由用户自己占着，不抢。
        // 收音机在前台这一支正是要害——CarPlay 音乐起来了，必须把收音机这一路音源切走。
        if (!selfInForeground(ctx) && !radioInForeground(ctx)) {
            LiteLog.log(TAG, "音乐开始（$from）→ DiPlay 与收音机都不在前台，跳过自动切页")
            return
        }
        launch(ctx, target, "音乐开始（$from）自动打开蓝牙音乐页")
    }

    private fun onMusicStopped(from: String) {
        val ctx = appContext ?: return
        val config = LiteConfig.load(ctx)
        if (!config.radioOnMusicStop) {
            LiteLog.log(TAG, "音乐停止（$from）→ 未开启自动回收音机")
            return
        }
        handler.postDelayed({
            if (mediaLikelyPlaying(ctx)) {
                LiteLog.log(TAG, "等待期内音乐又开始了，放弃回收音机")
                return@postDelayed
            }
            val target = resolveRadio(ctx) ?: run {
                LiteLog.log(TAG, "音乐停止（$from）→ 未识别到收音机页，跳过")
                return@postDelayed
            }
            if (isForeground(ctx, target)) {
                LiteLog.log(TAG, "音乐停止（$from）→ 收音机已在前台，不重复拉起")
                return@postDelayed
            }
            if (!selfInForeground(ctx) && !radioInForeground(ctx)) {
                LiteLog.log(TAG, "音乐停止（$from）→ DiPlay 与收音机都不在前台，跳过自动切页")
                return@postDelayed
            }
            launch(ctx, target, "音乐停止（$from）自动回到收音机")
        }, RADIO_DELAY_MS)
    }

    /** 回收音机前的复核：CarPlay 流回来了，或本地 MUSIC 流又在响。 */
    private fun mediaLikelyPlaying(context: Context): Boolean {
        if (MediaPulse.silenceMs() < MEDIA_GAP_MS) return true
        return source != SOURCE_NONE
    }

    /** 车机收音机页是否在前台（它在前台时允许被音乐顶掉）。 */
    private fun radioInForeground(context: Context): Boolean {
        val radio = resolveRadio(context) ?: return false
        return isForeground(context, radio)
    }

    /** DiPlay 自己是否在前台。 */
    private fun selfInForeground(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            ?: return false
        return try {
            @Suppress("DEPRECATION")
            am.getRunningTasks(1).firstOrNull()?.topActivity?.packageName == context.packageName
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 把 DiPlay 拉回前台。
     *
     * 4.2 上无法"后台打开别人的 Activity 而不抢前台"——只能先让它上来、再由自己抢回来。
     * 车机蓝牙音乐页只要被创建过一次，即使回到 DiPlay 前台 A2DP 仍继续出声（用户实测），
     * 所以这一下闪烁就是"后台切换"能达到的最接近的效果。
     */
    private fun returnToSelf(context: Context) {
        val intent = Intent().setClassName(context.packageName, context.packageName + ".MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        try {
            context.startActivity(intent)
            LiteLog.log(TAG, "切页后已返回 DiPlay")
        } catch (error: Throwable) {
            LiteLog.log(TAG, "返回 DiPlay 失败: ${error.javaClass.name}: ${error.message}")
        }
    }

    private fun isForeground(context: Context, target: ComponentName): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            ?: return false
        return try {
            @Suppress("DEPRECATION")
            val top = am.getRunningTasks(1).firstOrNull()?.topActivity
            top != null && top.packageName == target.packageName && top.className == target.className
        } catch (_: Throwable) {
            false
        }
    }

    private fun launch(context: Context, target: ComponentName, why: String) {
        val intent = Intent().setComponent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
            LiteLog.log(
                TAG,
                "$why component=${BtMusicLauncher.flatten(target)}",
            )
            if (LiteConfig.load(context).mediaReturnToDiplay) {
                handler.postDelayed({ returnToSelf(context) }, RETURN_DELAY_MS)
            }
        } catch (error: Throwable) {
            LiteLog.log(
                TAG,
                "拉起失败 component=${BtMusicLauncher.flatten(target)} error=${error.javaClass.name}: ${error.message}",
            )
        }
    }

    // ---------- 目标页面解析 ----------

    private fun resolveBtMusic(context: Context, config: LiteConfig): ComponentName? {
        BtMusicLauncher.parse(config.btMusicComponent)?.let { return it }
        val found = MediaPages.btMusic(context)
        if (found != null) LiteLog.log(TAG, "自动识别蓝牙音乐页 component=${BtMusicLauncher.flatten(found)}")
        return found
    }

    private fun resolveRadio(context: Context): ComponentName? {
        val config = LiteConfig.load(context)
        BtMusicLauncher.parse(config.radioComponent)?.let { return it }
        val found = MediaPages.radio(context)
        if (found != null) LiteLog.log(TAG, "自动识别收音机页 component=${BtMusicLauncher.flatten(found)}")
        return found
    }
}

/**
 * 按 Activity 类名在已安装应用里找「蓝牙音乐页 / 收音机页」。
 *
 * 车机这套启动器的页面命名很固定（用户实测页面清单）：
 * `BtMusicActivity`（已导出）、`RadioMainActivity`（已导出），另有同包的
 * `NaviMainActivity`/`SDMainActivity`/`SetMainActivity` 等。按类名匹配比按名字猜可靠，
 * 且不需要用户手动挑。扫描在后台线程做一次，结果缓存进内存（同进程内不再重复扫）。
 */
object MediaPages {

    private const val BT_MUSIC_CLASS = "BtMusicActivity"
    private const val RADIO_CLASS = "RadioMainActivity"

    private var cachedBtMusic: ComponentName? = null
    private var cachedRadio: ComponentName? = null
    private var scanned = false

    @Synchronized
    fun btMusic(context: Context): ComponentName? {
        ensureScanned(context)
        return cachedBtMusic
    }

    @Synchronized
    fun radio(context: Context): ComponentName? {
        ensureScanned(context)
        return cachedRadio
    }

    fun forget() {
        scanned = false
        cachedBtMusic = null
        cachedRadio = null
    }

    private fun ensureScanned(context: Context) {
        if (scanned) return
        scanned = true
        val app = context.applicationContext
        val pm = app.packageManager
        Thread {
            try {
                val packages = try {
                    @Suppress("DEPRECATION")
                    pm.getInstalledPackages(0)
                } catch (error: Throwable) {
                    LiteLog.log("btaudio", "列举已安装应用失败: ${error.javaClass.name}")
                    return@Thread
                }
                for (info in packages) {
                    val pkg = info.packageName
                    if (pkg == app.packageName) continue
                    val acts = try {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(pkg, android.content.pm.PackageManager.GET_ACTIVITIES).activities
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    for (activity in acts) {
                        val simple = activity.name.substringAfterLast('.')
                        when (simple) {
                            BT_MUSIC_CLASS -> if (cachedBtMusic == null) {
                                cachedBtMusic = ComponentName(pkg, activity.name)
                            }
                            RADIO_CLASS -> if (cachedRadio == null) {
                                cachedRadio = ComponentName(pkg, activity.name)
                            }
                        }
                    }
                    if (cachedBtMusic != null && cachedRadio != null) break
                }
                LiteLog.log(
                    "btaudio",
                    "页面扫描完成 蓝牙音乐=${cachedBtMusic?.let { BtMusicLauncher.flatten(it) } ?: "未找到"} " +
                        "收音机=${cachedRadio?.let { BtMusicLauncher.flatten(it) } ?: "未找到"}",
                )
            } catch (error: Throwable) {
                LiteLog.log("btaudio", "页面扫描异常: ${error.javaClass.name}: ${error.message}")
            }
        }.start()
    }
}
