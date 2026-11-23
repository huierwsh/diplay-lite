package com.shilapi.diplay.lite

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.widget.Button
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import com.shilapi.xcertplay.transport.PcapTap
import com.shilapi.xcertplay.usbbt.UsbBtBootstrapStream
import com.shilapi.xcertplay.usbbt.UsbBtStandby
import com.shilapi.diplay.lite.update.UpdateDownloader
import com.shilapi.diplay.lite.update.UpdateUi

/**
 * 横竖屏模式落到窗口上：land/portrait 强制。
 * M6k24：自动旋转取消（8815 实测 Display/传感器漂移导致横竖屏抖动），历史 auto 值归一为横屏。
 * M6k25：单 Activity 化后由 MainActivity（onCreate/onResume/进入子页时）调用。
 */
fun applyOrientationMode(activity: Activity, mode: String) {
    activity.requestedOrientation = when (mode) {
        "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        else -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    }
}

/**
 * M6k24k：切页"先竖屏再横屏"诊断——记录 requestedOrientation（运行时值）、configuration
 * 方向、Display 实际宽高。setContentView 后调用，用于钉死新窗口创建时的真实方向来源。
 * req 映射：0=LANDSCAPE 1=PORTRAIT 14=FULL_SENSOR -1=UNSPECIFIED。
 * M6k25：调用点移到 MainActivity.render()（tag 用当前 page）。
 */
fun logOrientation(activity: Activity, tag: String) {
    val display = activity.windowManager.defaultDisplay
    val req = when (activity.requestedOrientation) {
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE -> "LANDSCAPE"
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT -> "PORTRAIT"
        else -> activity.requestedOrientation.toString()
    }
    val cfg = if (activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT) "PORTRAIT" else "LANDSCAPE"
    LiteLog.log(
        "ui",
        "方向诊断[$tag] req=$req cfg=$cfg display=${display.width}x${display.height} mode=${LiteConfig.load(activity).orientationMode}",
    )
}

/**
 * 设置页（M6k14，渲染图 2；M6k25 单 Activity 化为 MainActivity 的 page="settings"）：
 * 零 XML 程序化构建，无卡片、分组 + 分割线编排。
 *
 * 数值框回显当前值，框内 hint 展示允许范围；分辨率改动 >100% 需二次确认（放大=超采样）。
 * 蓝牙/信道表单已迁到热点配置页；日志预览/导出从主页迁入。
 * 即改即存：所有开关/单选变动立即持久化（服务侧现读 LiteConfig，改完即生效）。
 *
 * M6k25 迁移要点：原 SettingsActivity 的 this（Activity 上下文）改为构造传入的 MainActivity；
 * 有状态字段（isLoading/音频流编号/Gitee 上传/方向盘向导状态机）全部挂在本页对象上；
 * 页面离开（切回 home / onConfigurationChanged 重建 / Activity 销毁）时调 [cleanup]：
 * persistFromForm + 注销学习向导（含 UI 抑制复位）+ 试听 AudioChannelPreview.close()。
 * 本地 KeyEvent 钩子经 [consumeKeyDown] 由 MainActivity.onKeyDown 消费。
 */
class SettingsPage(private val activity: MainActivity) {

    private lateinit var inputScale: EditText
    private lateinit var inputDuck: EditText
    // M6k19：音乐缓存毫秒输入
    private lateinit var inputBuffer: EditText
    // M6k19：默认自动连接方式三选一（从主页 toggle 迁移）
    // vc161：改 WrapRadioGroup——竖屏下四个选项挤一行会错位（RadioGroup 只能单行）
    private lateinit var rgAutoChannel: WrapRadioGroup
    private lateinit var rbAutoCar: RadioButton
    private lateinit var rbAutoRelay: RadioButton
    // vc158：自动连接方式第四项（Wi-Fi Direct）。
    private lateinit var rbAutoP2p: RadioButton
    private lateinit var rbAutoUsb: RadioButton
    private lateinit var rgOrientation: RadioGroup
    private lateinit var rbOrientLand: RadioButton
    private lateinit var rbOrientPortrait: RadioButton
    private lateinit var rbAvFull: RadioButton
    private lateinit var rbAvBt: RadioButton
    // 1.0.29：分辨率设定（fit/stretch/manual 三选一 + 手动宽高输入行）。
    private lateinit var rgResolution: RadioGroup
    private lateinit var rbResFit: RadioButton
    private lateinit var rbResStretch: RadioButton
    private lateinit var rbResManual: RadioButton
    private lateinit var applyResModeButton: android.widget.Button
    private lateinit var inputResW: EditText
    private lateinit var inputResH: EditText
    // M6k21：音频流编号当前值（弹窗选定时先存内存，点保存才落盘）
    private var mediaAudioStreamValue = 0
    private var navAudioStreamValue = 0
    private lateinit var mediaStreamValueText: TextView
    private lateinit var navStreamValueText: TextView
    private lateinit var cbBoot: CheckBox
    private lateinit var cbBootBluetooth: CheckBox
    private lateinit var cbBootHotspot: CheckBox
    private lateinit var cbBootWifi: CheckBox
    // vc321（UI-319-02）：仅防同一冲突弹窗重入，绝不记忆放行。
    private var bootConflictDialogVisible = false
    private var bootConflictDialog: AppDialog? = null
    private lateinit var cbAutoConnect: CheckBox
    private lateinit var cbSoftDecode: CheckBox
    // vc197：实验性 FE6 语音兜底。**只在 FE6 车型上创建**，其他机型为 null（不显示、不生效）。
    private var cbFe6Voice: CheckBox? = null
    // vc198：root 授权与自检的状态显示（只在 FE6 创建）。
    private var tvRootAuthStatus: TextView? = null
    private var rootSelfTestRunning = false
    // vc157：帧率四档单选（25/30/40/60），替代原「限制 30 帧」复选框。
    private lateinit var rgFps: WrapRadioGroup
    private lateinit var rbFps25: RadioButton
    private lateinit var rbFps30: RadioButton
    private lateinit var rbFps40: RadioButton
    private lateinit var rbFps60: RadioButton
    private lateinit var cbSpeaker: CheckBox
    private lateinit var cbVoiceMedia: CheckBox
    // vc317L：启动时自动打开车机自带「蓝牙音乐」（媒体走蓝牙方案的配套）。
    // vc317L5：事件驱动的页面切换（开机不拉、听到音乐才拉、停了回收音机）。
    private lateinit var cbBtMusicOnPlay: CheckBox
    private lateinit var cbRadioOnMusicStop: CheckBox
    private lateinit var cbMediaReturnToSelf: CheckBox
    // vc156（上游 0.2.21 预缓冲移植）：媒体预缓冲开关。
    private lateinit var cbPrebuffer: CheckBox
    // vc237（A1）：视频待渲帧不合并（按 VSYNC 逐帧上屏）。vc238 起默认开，移至体验优化区。
    private lateinit var cbNoCoalesce: CheckBox
    // 2026-11-07：有线实验 —— 内核 cdc_ncm 数据面（默认关）。
    private lateinit var cbWiredKernelNcm: CheckBox
    // vc332：有线实验 —— 用户态 lwIP NCM 数据面（默认关，与内核 NCM 互斥）。
    private lateinit var cbWiredUserspaceNcm: CheckBox
    // vc331 ①：向 iPhone 上报位置（默认不勾，勾选即持久化、下次连接生效）。
    private lateinit var cbLocationReport: CheckBox
    // vc331 ②：状态栏位置三选项（互斥；点选弹确认框，确认才落盘）。
    private lateinit var rgStatusBarEdge: RadioGroup
    private lateinit var rbEdgeLeft: RadioButton
    private lateinit var rbEdgeRight: RadioButton
    private lateinit var rbEdgeBottom: RadioButton
    // vc331 ③：关闭回声消除（实验项，默认不勾＝AEC 工作中）。
    private lateinit var cbAecOff: CheckBox
    // vc331 ④：版本号连点解锁 FE6 菜单（进程内计数，不持久）。
    private var versionTapCount = 0
    private var lastVersionTapMs = 0L
    /** vc331 ④：本次构建时 FE6 菜单是否处于解锁态（供 MainActivity 判断缓存是否需重建）。 */
    internal var builtWithFe6Unlock = false
    // vc238：麦克风收音增益（0=关闭，1~10 dB）。行内显示当前值，点按弹层用滑块调整。
    private lateinit var micGainValueText: TextView
    private var micGainValue = LiteConfig.DEFAULT_MIC_GAIN_DB
    // vc184：外置蓝牙选择（车机蓝牙 / 外置蓝牙）单选 + 自定义名称输入框 + 应用键。
    private lateinit var rgBtSelect: WrapRadioGroup
    private lateinit var rbBtCar: RadioButton
    private lateinit var rbBtUsb: RadioButton
    // vc209：「外置蓝牙自定义名称」输入行与「外置 USB 蓝牙状态」块已迁移至配对窗
    // （ExternalBtPairingDialog：改名/芯片信息/日志导出一站齐），本页不再重复。
    // vc193（FE6 语音通路体检）：状态显示 + 写操作授权勾选。仅 BuildConfig.FE6_ROOT_PROBE
    // 为 true 的诊断包才创建（正式包这两个字段永不初始化，相关代码全部有 isInitialized 守卫）。
    private lateinit var tvVoiceProbeStatus: TextView
    private lateinit var cbVoiceProbeWrite: CheckBox
    private lateinit var tvVersion: TextView
    // vc248（FEAT-247-01）：检查更新入口（手动触发，一次点击=一次请求）。
    private lateinit var updateButton: Button

    // loadIntoForm 期间静默：setChecked 会触发监听，避免半加载状态写盘
    private var isLoading = false

    /** 页面离开时调用（原 onPause + 向导 dismiss 复位，M6k25 收口为一个清理点）。 */
    fun cleanup() {
        runCatching { persistFromForm() }
        AudioChannelPreview.close()
        AudioChannelPreview.currentActivity = null
        // vc248（FEAT-247-01 §8）：下载线程随页面生命周期结束（不留下后台下载状态）。
        UpdateDownloader.cancel()
    }

    // vc323（UI-320-01 C0）：只存本次同步构建耗时，不缓存业务数据。
    private var c0RootSetupNs = 0L
    private var c0ContentNs = 0L
    private var c0MountNs = 0L
    private var c0PreDeviceNs = 0L
    private var c0DeviceNs = 0L
    // vc324：连续分组边界，仅用于测量DeviceCode之前的构建开销。
    private var c0HeaderNs = 0L
    private var c0ConnectionNs = 0L
    private var c0PictureNs = 0L
    private var c0AudioNs = 0L
    private var c0ExperienceNs = 0L

    /** 首次进入：构建视图树并完成回显。缓存复用路径**不**走这里。 */
    fun buildRoot(): FrameLayout {
        val c0Start = System.nanoTime()
        val root = FrameLayout(activity).apply { setBackgroundColor(Ui.BG) }
        val c0ContentStart = System.nanoTime()
        c0RootSetupNs = c0ContentStart - c0Start
        val content = buildContent()
        val c0MountStart = System.nanoTime()
        c0ContentNs = c0MountStart - c0ContentStart
        root.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        c0MountNs = System.nanoTime() - c0MountStart
        attach(AttachMode.FIRST)
        return root
    }

    /** vc320：进入设置页的三种语义，决定「是否用磁盘配置覆盖表单」。 */
    enum class AttachMode {
        /** 首次构建：建完 View 后回显。 */
        FIRST,

        /** 重新进入页面：用户可能在其他页改过配置 ⇒ **必须**回显。 */
        REENTER,

        /**
         * 当前页配置变化（旋转 / 分辨率变更）：**保留用户未保存的输入**。
         * 🔴 不调 `loadIntoForm()` —— 这条路径不经过 cleanup()，磁盘配置是旧的，
         * 刷一遍就等于把用户刚敲的值丢掉。
         */
        CONFIG_CHANGE,
    }

    /**
     * vc320（UI-318-02 阶段一）：进入 / 重入 / 配置变化时刷新。
     *
     * 只做「无副作用 + 可只靠配置重建」的事；**禁止**重建 View 或重挂监听
     * （监听已在 buildContent() 挂好，重复挂会翻倍）。
     */
    fun attach(mode: AttachMode) {
        val c0AttachStart = System.nanoTime()
        applyOrientationMode(activity, LiteConfig.load(activity).orientationMode)
        // M6k19：进设置页不自动弹软键盘 —— 点击输入框时才弹（8815 实测反馈）。
        activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        val c0FormStart = System.nanoTime()
        if (mode != AttachMode.CONFIG_CHANGE) {
            // 只有「首次」与「重新进入」才回显磁盘配置。
            loadIntoForm()
            // cleanup() 已取消下载，但按钮文案仍停在上一轮状态，这里复位。
            // CONFIG_CHANGE 分支不动它：下载可能正在进行，改文案会误导。
            updateButton.text = "检查更新"
        }
        val c0DrawablesStart = System.nanoTime()
        // 配色与视觉态始终刷新（与表单值无关）。
        refreshAllDrawables()
        val c0VersionStart = System.nanoTime()
        tvVersion.text = "版本 ${activity.readVersionName()}"
        val c0End = System.nanoTime()
        LiteLog.log(
            "ui",
            when (mode) {
                AttachMode.FIRST -> "设置页打开"
                AttachMode.REENTER -> "设置页打开（复用缓存）"
                AttachMode.CONFIG_CHANGE -> "设置页配置变化（保留输入，不重建）"
            },
        )
        // 全部区间在日志之前结束；syncUs不含旧日志与本条测量日志的同步写盘。
        val first = mode == AttachMode.FIRST
        val setupNs = if (first) c0RootSetupNs else 0L
        val contentNs = if (first) c0ContentNs else 0L
        val mountNs = if (first) c0MountNs else 0L
        val preNs = if (first) c0PreDeviceNs else 0L
        val deviceNs = if (first) c0DeviceNs else 0L
        val postNs = if (first) contentNs - preNs - deviceNs else 0L
        LiteLog.log(
            "ui",
            "C0-settings mode=$mode syncUs=${(setupNs + contentNs + mountNs + c0End - c0AttachStart) / 1000} " +
                "rootSetupUs=${setupNs / 1000} contentUs=${contentNs / 1000} mountUs=${mountNs / 1000} " +
                "preDeviceUs=${preNs / 1000} deviceUs=${deviceNs / 1000} postDeviceUs=${postNs / 1000} " +
                "attachUs=${(c0End - c0AttachStart) / 1000} orientationUs=${(c0FormStart - c0AttachStart) / 1000} " +
                "formUs=${(c0DrawablesStart - c0FormStart) / 1000} drawablesUs=${(c0VersionStart - c0DrawablesStart) / 1000} " +
                "versionUs=${(c0End - c0VersionStart) / 1000} " +
                "headerUs=${if (first) c0HeaderNs / 1000 else 0} " +
                "connectionUs=${if (first) c0ConnectionNs / 1000 else 0} " +
                "pictureUs=${if (first) c0PictureNs / 1000 else 0} " +
                "audioUs=${if (first) c0AudioNs / 1000 else 0} " +
                "experienceUs=${if (first) c0ExperienceNs / 1000 else 0}",
        )
    }

    private fun dip(value: Int): Int = Ui.dip(activity, value)

    // ---------- 程序化视图构建 ----------

    private fun buildContent(): View {
        val c0ContentStart = System.nanoTime()
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dip(16), dip(8), dip(16), dip(32))
        }
        column.addView(buildHeader(), block())
        val c0ConnectionStart = System.nanoTime()
        c0HeaderNs = c0ConnectionStart - c0ContentStart

        // 1.1.1 UI：设置页四组分类 —— 连接设置 / 画面设置 / 音频设置 / 体验优化。

        // ── 连接设置：热点网络配置入口 + 打开软件时的默认连接通道 ──
        // 1.1.3（UI 字号调整）：分组标题 +1dp；入口行改名缩号（16f→13f）。
        column.addView(sectionLabel("连接设置"), block(top = dip(8), bottom = dip(4)))
        column.addView(entryRow("车机热点配置") { activity.openHotspotPage("car") }, block(top = dip(4)))
        column.addView(entryRow("中继热点配置") { activity.openHotspotPage("relay") }, block(top = dip(8)))
        // M6k19：默认自动连接方式（原三选一，从主页 toggle 迁移至此）。
        // 打开 App 时按此通道自动连接：car=车机热点 / relay=中继热点 / p2p=Wi-Fi Direct /
        // usb=USB（USB 通道待接入时仅记录）。
        // vc158：Wi-Fi Direct 由「体验优化里的承载方式开关」改为本组第四项，承载方式单选删除。
        // 1.1.3（UI 字号调整）：加回「自动连接方式」小标题，四个单选归属其下。
        column.addView(subSectionLabel("自动连接方式"), block(top = dip(8), bottom = dip(2)))
        // vc161：宽度不够时自动折行（竖屏四项一行放不下 → 折成两行）
        rgAutoChannel = WrapRadioGroup(activity)
        rbAutoCar = radio("车机热点")
        rbAutoRelay = radio("中继热点")
        rbAutoP2p = radio("Wi-Fi Direct")
        rbAutoUsb = radio("USB连接")
        rgAutoChannel.addButtons(rbAutoCar, rbAutoRelay, rbAutoP2p, rbAutoUsb)
        // vc164：按钮是折行（onMeasure 里的 relayout）时才挂进视图树的，
        // loadIntoForm 后那次刷新扑空（当时还没有行）——必须等折行完成后再刷一次，
        // 否则切页回来选中态不显示（四个全是空心圈，横竖屏都复现）。
        rgAutoChannel.onRelayout = { refreshRadioDrawables(rgAutoChannel) }
        rgAutoChannel.setOnCheckedChangeListener {
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(rgAutoChannel)
            persistFromForm()
        }
        column.addView(rgAutoChannel, block(top = dip(6)))
        // vc184：蓝牙选择（车机蓝牙 / 外置蓝牙）单选 —— 同级靠左与上方自动连接方式对齐。
        column.addView(subSectionLabel("蓝牙选择"), block(top = dip(8), bottom = dip(2)))
        rgBtSelect = WrapRadioGroup(activity)
        rbBtCar = radio("车机蓝牙")
        rbBtUsb = radio("外置蓝牙")
        rgBtSelect.addButtons(rbBtCar, rbBtUsb)
        rgBtSelect.onRelayout = { refreshRadioDrawables(rgBtSelect) }
        rgBtSelect.setOnCheckedChangeListener {
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(rgBtSelect)
            persistFromForm()
        }
        column.addView(rgBtSelect, block(top = dip(6)))
        // vc209：自定义名称行 + dongle 状态块已删（迁移至配对窗，见字段区注释）。

        val c0PictureStart = System.nanoTime()
        c0ConnectionNs = c0PictureStart - c0ConnectionStart
        // ── 画面设置：分辨率自定义百分比 / 分辨率设定 / 横竖屏切换 ──
        column.addView(sectionLabel("画面设置"), block(top = dip(16), bottom = dip(4)))
        inputScale = buildValueRow(column, "分辨率自定义", "${LiteConfig.MIN_SCALE_PERCENT}% - ${LiteConfig.MAX_SCALE_PERCENT}%") { applyScale(it) }
        // vc331 ②：状态栏位置三选项（互斥）。靠左=现状；靠右=右舵；底部=收起车机顶栏。
        // 点选后弹确认框，确认才落盘、下次连接生效；取消回退到原选项。
        column.addView(subSectionLabel("状态栏位置"), block(top = dip(8), bottom = dip(2)))
        rgStatusBarEdge = RadioGroup(activity).apply { orientation = LinearLayout.HORIZONTAL }
        rbEdgeLeft = radio("靠左")
        rbEdgeRight = radio("靠右")
        rbEdgeBottom = radio("底部")
        rgStatusBarEdge.addView(rbEdgeLeft)
        rgStatusBarEdge.addView(rbEdgeRight)
        rgStatusBarEdge.addView(rbEdgeBottom)
        rgStatusBarEdge.setOnCheckedChangeListener { _, checkedId ->
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(rgStatusBarEdge)
            val target = when (checkedId) {
                rbEdgeRight.id -> "right"
                rbEdgeBottom.id -> "bottom"
                else -> "left"
            }
            val previous = LiteConfig.load(activity).statusBarEdge
            if (target == previous) return@setOnCheckedChangeListener
            AppDialog.Builder(activity)
                .setTitle("应用状态栏位置")
                .setMessage(
                    "状态栏位置将改为「${statusBarEdgeLabel(target)}」。\n\n" +
                        "点击「应用」后保存，下次连接生效。",
                )
                .setNegativeButton("取消") { _, _ ->
                    isLoading = true
                    selectStatusBarEdge(previous)
                    isLoading = false
                }
                .setPositiveButton("应用") { _, _ ->
                    LiteConfig.save(activity, LiteConfig.load(activity).copy(statusBarEdge = target))
                    Toast.makeText(activity, "已应用，下次连接生效", Toast.LENGTH_SHORT).show()
                }
                // 返回键/点击外部关闭也视为取消：回退到原选项，不落盘。
                .setOnCancelListener {
                    isLoading = true
                    selectStatusBarEdge(previous)
                    isLoading = false
                }
                .show()
        }
        column.addView(rgStatusBarEdge, block(top = dip(6)))
        // 1.0.29：分辨率设定 —— 保持纵横比（等比 letterbox）/ 拉伸（铺满）/
        // 手动设定分辨率（回报给 iPhone = 手动宽高 ×「分辨率自定义」百分比，重启后生效）。
        // 1.1.3（UI 字号调整）：加回「纵横比设定」小标题；三选改名；选定后弹窗确认、应用并重启。
        column.addView(subSectionLabel("纵横比设定"), block(top = dip(8), bottom = dip(2)))
        rgResolution = RadioGroup(activity).apply { orientation = LinearLayout.VERTICAL }
        rbResFit = radio("保持纵横比")
        rbResStretch = radio("拉伸")
        rbResManual = radio("手动设定分辨率")
        rgResolution.addView(rbResFit)
        rgResolution.addView(rbResStretch)
        rgResolution.addView(rbResManual)
        // 1.1.3(vc60 交互改版·8815 实测反馈)：三选项点选不再弹确认框——点选后右方出现
        // 「应用」按钮，点击才落盘并重启生效；不点应用即自动取消（选择不落盘）。
        rgResolution.setOnCheckedChangeListener { _, _ ->
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(rgResolution)
            updateApplyResButton()
        }
        val resModeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(
                rgResolution,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            applyResModeButton = Button(activity).apply {
                text = "应用"
                textSize = 12f
                minHeight = dip(34)
                setAllCaps(false)
                background = Ui.pillSolid(activity, Ui.PRIMARY)
                setTextColor(Ui.PRIMARY_ON)
                setPadding(dip(14), dip(5), dip(14), dip(5))
                visibility = View.GONE
                setOnClickListener {
                    persistFromForm()
                    // vc147：参数改为「下次连接生效」，不再重建界面（渲染端丢失竞态）。
                    // appliedVideoKey 由 MainActivity.confirmVideoChange 统一落成，
                    // 此处已 persistFromForm，无需重复保存。
                    toast("分辨率设定已保存，下次连接生效")
                }
            }
            val btnParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            btnParams.setMargins(dip(8), 0, 0, 0)
            addView(applyResModeButton, btnParams)
        }
        column.addView(resModeRow, block(top = dip(6)))
        // 手动输入行：横 [框] × 纵 [框] [应用]——恒显示（vc60 交互改版，不再随单选切换可见性）。
        // 局部变量构建，避免 lateinit 属性的 smart cast 限制。
        // 1.1.3（UI 字号调整）：样式与「分辨率自定义」一致——fillInput 输入框 + 主色 pill 应用键。
        val resRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dip(4), 0, 0)
        }
        fun manualLabel(text: String): TextView = TextView(activity).apply {
            this.text = text
            setTextColor(Ui.SUB)
            textSize = 13f
        }
        fun manualField(hint: String): EditText = EditText(activity).apply {
            background = Ui.fillInput(activity)
            setHintTextColor(Ui.SUB)
            setTextColor(Ui.TEXT)
            this.hint = hint
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            textSize = 13f
            setSingleLine(true)
            gravity = Gravity.CENTER
            setPadding(dip(10), dip(7), dip(10), dip(7))
        }
        inputResW = manualField("宽 320-4096")
        inputResH = manualField("高 320-4096")
        resRow.addView(manualLabel("横"), rowStretch(0))
        resRow.addView(
            inputResW,
            LinearLayout.LayoutParams(dip(78), ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        resRow.addView(manualLabel("×"), rowStretch(0))
        resRow.addView(
            inputResH,
            LinearLayout.LayoutParams(dip(78), ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        // vc164：手动行的「应用」按钮已删除，并入上方唯一的应用按钮（原来选模式
        // 亮起一个、手动行又常亮一个，同屏两个应用按钮易混淆）。
        // 宽高输入变化即时反映在应用按钮的显隐上；越界值由 persistFromForm 统一钳制。
        inputResW.addTextChangedListener(simpleTextWatcher { updateApplyResButton() })
        inputResH.addTextChangedListener(simpleTextWatcher { updateApplyResButton() })
        column.addView(resRow, block())
        // 计算说明：与「分辨率自定义」百分比联动。
        column.addView(
            TextView(activity).apply {
                text = "回报给 iPhone 的实际分辨率 = 手动值 ×「分辨率自定义」百分比。重新连接后生效。"
                setTextColor(Ui.SUB)
                textSize = 12f
            },
            block(top = dip(2), bottom = dip(4)),
        )
        // 横竖屏切换（M6k24：自动旋转取消，只留强制横屏/强制竖屏；画面声明方向跟随此设置）
        // 1.1.3（UI 字号调整）：加回「画面方向」小标题。
        column.addView(subSectionLabel("画面方向"), block(top = dip(8), bottom = dip(2)))
        rgOrientation = RadioGroup(activity).apply { orientation = LinearLayout.VERTICAL }
        rbOrientLand = radio("强制横屏")
        rbOrientPortrait = radio("强制竖屏")
        rgOrientation.addView(rbOrientLand)
        rgOrientation.addView(rbOrientPortrait)
        rgOrientation.setOnCheckedChangeListener { _, _ ->
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(rgOrientation)
            val previous = LiteConfig.load(activity).orientationMode
            val target = currentOrientationMode()
            if (target == previous) return@setOnCheckedChangeListener
            // M6k24g：改方向改为「重启后全局生效」——重启从冷启动即按新方向渲染。
            AppDialog.Builder(activity)
                .setTitle("应用横竖屏设置")
                .setMessage(
                    "原方向：${if (previous == "portrait") "强制竖屏" else "强制横屏"}，" +
                        "确认修改为${if (target == "portrait") "强制竖屏" else "强制横屏"}吗？\n\n" +
                        "点击「应用」后软件将自动重启，重启后按新方向全局生效。",
                )
                .setNegativeButton("取消") { _, _ ->
                    isLoading = true
                    if (previous == "portrait") rbOrientPortrait.isChecked = true else rbOrientLand.isChecked = true
                    refreshRadioDrawables(rgOrientation)
                    isLoading = false
                }
                .setPositiveButton("应用并重启") { _, _ ->
                    persistFromForm()
                    // vc159：方向是启动级全局属性（onCreate 读 config 决定 requestedOrientation），
                    // vc147 的「下次连接生效」对它不成立——改为真实冷重启，与文案对齐。
                    restartAppForOrientation()
                }
                .show()
        }
        column.addView(rgOrientation, block(top = dip(6)))

        // ── 画面帧率（vc158：由「体验优化」组移入本组，归属画面设置）──
        // 四档 25/30/40/60：25=弱机自救/省流档（降负载减轻老硬解噪点）；
        // 40/60=流畅优先（弱硬解机型高帧率高码率可能出噪块，自行降档）。
        // 直接落盘不弹确认——帧率已纳入 appliedVideoKey 机制，连接时检测到变化会二次确认。
        column.addView(subSectionLabel("画面帧率"), block(top = dip(8), bottom = dip(2)))
        // vc161：同 WrapRadioGroup（短标签多数情况仍是一行，窄屏自动折行）
        rgFps = WrapRadioGroup(activity)
        rbFps25 = radio("25帧")
        rbFps30 = radio("30帧")
        rbFps40 = radio("40帧")
        rbFps60 = radio("60帧")
        rgFps.addButtons(rbFps25, rbFps30, rbFps40, rbFps60)
        rgFps.onRelayout = { refreshRadioDrawables(rgFps) }
        rgFps.setOnCheckedChangeListener {
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(rgFps)
            runCatching { persistFromForm() }
            toast("已应用，下次连接生效")
        }
        column.addView(rgFps, block(top = dip(6)))

        val c0AudioStart = System.nanoTime()
        c0PictureNs = c0AudioStart - c0PictureStart
        // ── 音频设置：导航触发压低 / 音频缓存 / 音视频链路 / 音频流选择 ──
        column.addView(sectionLabel("音频设置"), block(top = dip(16), bottom = dip(4)))
        inputDuck = buildValueRow(column, "导航音频触发音量降低", "${LiteConfig.MIN_DUCK_PERCENT}% - ${LiteConfig.MAX_DUCK_PERCENT}%") { applyDuck(it) }
        // M6k19：音频缓存毫秒数（跟随导航音量降低之后），范围 10-4000ms。1.1.3 改名「音频缓存」。
        inputBuffer = buildValueRow(column, "音频缓存", "${LiteConfig.MIN_MEDIA_BUFFER_MILLIS} - ${LiteConfig.MAX_MEDIA_BUFFER_MILLIS} (ms)") { applyBuffer(it) }
        // 生效说明：起播阈值跟随设置值；缓冲池深度有 1500ms 下限（T29 防抖动），设置 >1300ms 才会加深。
        column.addView(
            TextView(activity).apply {
                text = "影响音乐起播速度。更改在重新连接后生效。缓冲池固定不低于 1500ms 防网络卡顿，设置高于 1300 才会加深缓冲池。"
                setTextColor(Ui.SUB)
                textSize = 12f
            },
            block(top = dip(2), bottom = dip(4)),
        )
        // vc156（移植自上游 0.2.21 BufferedAudioStream 预缓冲）：媒体预缓冲开关，默认开。
        // 开 = 音乐起播/复播水位抬到约 1s，Wi-Fi 短断流不再卡顿；代价是切歌起播稍慢。
        cbPrebuffer = checkbox("音乐预缓冲（抗Wi-Fi卡顿，起播稍慢）")
        column.addView(cbPrebuffer, block(bottom = dip(4)))
        // vc238：A2「视频渲染按 VSYNC 节拍」升为默认开启并删除勾选项（它修的是绿线这类
        // 可见缺陷，不应留给用户关闭）；A1「视频帧不合并」默认开、保留开关，已移至体验优化区。
        // 音视频传输方式（1.1.3：加回小标题；二选一选定后弹窗确认、下次连接生效）
        column.addView(subSectionLabel("音视频传输方式"), block(top = dip(8), bottom = dip(2)))
        val avGroup = RadioGroup(activity).apply { orientation = LinearLayout.HORIZONTAL }
        rbAvFull = radio("全CarPlay")
        rbAvBt = radio("蓝牙音频+CarPlay")
        avGroup.addView(rbAvFull)
        avGroup.addView(rbAvBt)
        avGroup.setOnCheckedChangeListener { _, _ ->
            if (isLoading) return@setOnCheckedChangeListener
            refreshRadioDrawables(avGroup)
            val previous = LiteConfig.load(activity).avPathMode
            val target = if (rbAvBt.isChecked) "bt_audio" else "full"
            if (target == previous) return@setOnCheckedChangeListener
            AppDialog.Builder(activity)
                .setTitle("应用音视频传输方式")
                .setMessage(
                    if (target == "bt_audio") {
                        // 20261012 定案：iOS 16+ 苹果不提供「音频自动切蓝牙」协议通道（实测实锤：
                        // no_audio 声明拒建流 / keep_formats 卡 handoff 隧道死锁），本选项改为
                        // 引导用户手动切换，底层仍走全 CarPlay 推流（画面+音频通道保持完整）。
                        "蓝牙音频+CarPlay 的音频切换需在 iPhone 上手动完成（iOS 16 及以上）：\n\n" +
                            "1. 连接成功后打开 iPhone 控制中心；\n" +
                            "2. 长按音乐卡片，点击右上角 AirPlay 图标；\n" +
                            "3. 在输出列表中选择车机蓝牙名称。\n\n" +
                            "画面始终由 CarPlay 推流，音乐改走车机蓝牙出声。" +
                            "每次重连后如输出被系统改回，需重新选择一次（部分 iPhone 会记住该选择）。\n\n" +
                            "点击「应用」后保存，下次连接生效。"
                    } else {
                        "原方式：${if (previous == "bt_audio") "蓝牙音频+CarPlay" else "全CarPlay"}，" +
                            "确认修改为全CarPlay吗？\n\n" +
                            "点击「应用」后保存，下次连接生效。"
                    },
                )
                .setNegativeButton("取消") { _, _ ->
                    isLoading = true
                    if (previous == "bt_audio") rbAvBt.isChecked = true else rbAvFull.isChecked = true
                    refreshRadioDrawables(avGroup)
                    isLoading = false
                }
                .setPositiveButton("应用") { _, _ ->
                    persistFromForm()
                    // vc147：不再重建界面，参数下次连接生效（渲染端丢失竞态定案）。
                    toast("已应用，下次连接生效")
                }
                .show()
        }
        column.addView(avGroup, block(top = dip(6)))
        // 音道选择（M6k21，参考 fork carlito12345 版 0~20 音频流编号覆盖）：
        // 媒体/导航各自独立；0=自动路由（usage），1~20=传统音频流编号（含车机厂商扩展流）。
        // 点选数值即试听，保存后重新连接生效。
        // 1.1.3（UI 字号调整）：加回「音道选择」小标题；媒体/导航两行合并为一行。
        column.addView(subSectionLabel("音道选择"), block(top = dip(8), bottom = dip(2)))
        val channelRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        channelRow.addView(audioStreamRow("媒体音频流", isMedia = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        channelRow.addView(audioStreamRow("导航音频流", isMedia = false), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        column.addView(channelRow, block(top = dip(6)))
        column.addView(
            TextView(activity).apply {
                text = "0 表示自动路由。1~20 用于选择传统音频流编号，包括车机支持的厂商扩展输出。点选数值可试听。更改在重新连接后生效。"
                setTextColor(Ui.SUB)
                textSize = 12f
            },
            block(top = dip(2), bottom = dip(4)),
        )

        val c0ExperienceStart = System.nanoTime()
        c0AudioNs = c0ExperienceStart - c0AudioStart
        // 体验优化（1.1.3 UI 调整：主项 +1dp（15f→16f）；改名统一「开机自启X」句式；
        // Siri/语音提示走媒体音量 从音频设置移入本组）
        column.addView(sectionLabel("体验优化"), block(top = dip(12), bottom = dip(4)))
        // vc238：A1 从「音频设置」移入本区，紧跟区标题。默认开（旧键的 false 由配置迁移重置），
        // 仍保留开关便于回退；重新连接后生效。
        cbNoCoalesce = checkbox("视频帧不合并（实验，重连生效）")
        column.addView(cbNoCoalesce, block(bottom = dip(4)))
        // vc331 ①：位置上报。勾选即持久化，下次连接生效（iPhone 在会话开始时发 0xFFFA 订阅，
        // 会话中途勾选不会补订阅）。
        cbLocationReport = checkbox("向 iPhone 上报位置（下次连接生效）")
        column.addView(cbLocationReport, block(bottom = dip(4)))
        // vc331 ③：关闭回声消除（实验项）。默认不勾＝AEC 工作中；勾选才关 AEC。
        // 覆盖通用监听：改动需先弹确认框，确认才落盘（下次连接生效），取消则回退。
        cbAecOff = checkbox("关闭回声消除（实验项）")
        cbAecOff.setOnCheckedChangeListener { buttonView, checked ->
            buttonView.setButtonDrawable(Ui.checkbox(activity, buttonView.isChecked))
            if (isLoading) return@setOnCheckedChangeListener
            val previous = LiteConfig.load(activity).aecEnabled
            val target = !checked
            if (target == previous) return@setOnCheckedChangeListener
            AppDialog.Builder(activity)
                .setTitle("应用回声消除设置")
                .setMessage(
                    "默认不勾选＝回声消除工作中；若车机出现无声（麦克风被系统占用）才勾选关闭。" +
                        "仅关闭当前机型的回声消除，不影响其他设置。\n\n" +
                        "点击「应用」后保存，下次连接生效。",
                )
                .setNegativeButton("取消") { _, _ ->
                    isLoading = true
                    buttonView.isChecked = !checked
                    isLoading = false
                }
                .setPositiveButton("应用") { _, _ ->
                    LiteConfig.save(activity, LiteConfig.load(activity).copy(aecEnabled = target))
                    Toast.makeText(activity, "已应用，下次连接生效", Toast.LENGTH_SHORT).show()
                }
                // 返回键/点击外部关闭也视为取消：回退复选框，不落盘。
                .setOnCancelListener {
                    isLoading = true
                    buttonView.isChecked = !checked
                    isLoading = false
                }
                .show()
        }
        column.addView(cbAecOff, block(bottom = dip(4)))
        // 2026-11-07：有线实验 —— 内核 cdc_ncm 数据面。只对老车机（无 /dev/tun 或 TUN 路径不稳）
        // 有意义：勾选后有线路由内核 NCM 承载，本机不再建 TUN/VPN、不抢 NCM 接口。
        // 不做兜底：probe/bind/iAP2 任一失败即结束本次有线会话并明确报错，不回落 TUN。
        cbWiredKernelNcm = checkbox("有线实验：内核 NCM（老车机专用，失败直接报错，重连生效）")
        column.addView(cbWiredKernelNcm, block(bottom = dip(4)))
        // vc332：用户态 lwIP NCM —— 与内核 NCM 互斥（双数据面必冲突）。勾一个自动关另一个。
        cbWiredUserspaceNcm = checkbox("有线实验：用户态 NCM（lwIP，老车机专用，重连生效）")
        cbWiredUserspaceNcm.setOnCheckedChangeListener { buttonView, checked ->
            buttonView.setButtonDrawable(Ui.checkbox(activity, buttonView.isChecked))
            if (checked) {
                val wasLoading = isLoading
                isLoading = true
                cbWiredKernelNcm.isChecked = false
                isLoading = wasLoading
            }
            if (!isLoading) persistFromForm()
        }
        cbWiredKernelNcm.setOnCheckedChangeListener { buttonView, checked ->
            buttonView.setButtonDrawable(Ui.checkbox(activity, buttonView.isChecked))
            if (checked) {
                val wasLoading = isLoading
                isLoading = true
                cbWiredUserspaceNcm.isChecked = false
                isLoading = wasLoading
            }
            if (!isLoading) persistFromForm()
        }
        column.addView(cbWiredUserspaceNcm, block(bottom = dip(4)))
        cbBoot = checkbox("开机自启Diplay Lite")        // 1.0.11：开机自动开启蓝牙/热点/Wi-Fi（独立于"开机自启"，任一勾选 BootReceiver 即工作；
        // 1.0.29 Wi-Fi 与热点互斥——勾了热点则 Wi-Fi 自启跳过，STA/AP 不能同开）
        cbBootBluetooth = checkbox("开机自启蓝牙")
        cbBootHotspot = checkbox("开机自启热点")
        cbBootWifi = checkbox("开机自启WIFI")
        cbAutoConnect = checkbox("启动后自动连接")
        cbSoftDecode = checkbox("强制软解")
        // vc197：实验性开关，只在 FE6 出现。功能=上行采集/发送解耦（静音保活，防 iPhone 因
        // 收不到音频包而 2 秒拆流）+ 有 root 时直读 ALSA 采集节点绕开 AudioFlinger 的静音填充。
        // 对普通车机只有风险没有收益，所以既不显示也不生效。
        cbFe6Voice = if (Fe6Device.isFe6()) {
            checkbox("实验性：FE6 语音兜底（需 root，改后需重新连接）")
        } else {
            null
        }
        cbSpeaker = checkbox("通话声音走媒体音量")
        // 1.1.2（EU5 双向无声）：Siri/助手语音走媒体通道——ASSISTANT/NAVIGATION usage 在
        // PATEO 等老 HAL 上静音，勾选后改走媒体音量（媒体通道已实测出声）。
        cbVoiceMedia = checkbox("Siri/语音提示走媒体音量")
        // vc158：承载方式单选（车机热点 / Wi-Fi Direct）已删除——Wi-Fi Direct 改为
        // 「连接设置 → 自动连接方式」的第四项，语义不再重复。
        column.addView(cbBoot, block(bottom = dip(2)))
        column.addView(cbBootBluetooth, block(bottom = dip(2)))
        column.addView(cbBootHotspot, block(bottom = dip(2)))
        column.addView(cbBootWifi, block(bottom = dip(2)))
        column.addView(cbAutoConnect, block(bottom = dip(2)))
        column.addView(cbSoftDecode, block(bottom = dip(2)))
        column.addView(cbSpeaker, block(bottom = dip(2)))
        column.addView(cbVoiceMedia, block(bottom = dip(2)))
        // vc330L：开机不再拉起任何车机页面（会把正在放的收音机顶掉）。
        // vc317L5：不要再"开机就拉"（会把收音机顶掉）。改成听到音乐才开始拉。
        cbBtMusicOnPlay = checkbox("检测到音乐开始播放时，自动打开蓝牙音乐页（不影响正在放的收音机）")
        column.addView(cbBtMusicOnPlay, block(bottom = dip(2)))
        cbRadioOnMusicStop = checkbox("音乐停止后，自动切回车机收音机")
        cbMediaReturnToSelf = checkbox("切页后立即回到 DiPlay（后台切换，会闪一下）")
        column.addView(cbRadioOnMusicStop, block(bottom = dip(2)))
        column.addView(
            entryRow("页面识别：蓝牙音乐 / 收音机（点这里重新扫描）") {
                MediaPages.forget()
                val bt = MediaPages.btMusic(activity)
                val radio = MediaPages.radio(activity)
                toast(
                    "蓝牙音乐：${bt?.className?.substringAfterLast('.') ?: "未找到"}　" +
                        "收音机：${radio?.className?.substringAfterLast('.') ?: "未找到"}",
                )
            },
            block(bottom = dip(2)),
        )
        // vc238：麦克风收音增益行 —— 入口显示当前值，点按弹共用的滑块弹层（横竖屏同一套布局）。
        column.addView(micGainRow(), block(top = dip(6), bottom = dip(2)))

        // M6k23：自定义返回图标页（选图→裁剪→确认保存）。1.1.3：入口行 -3dp（按钮随行号缩小）。
        column.addView(entryRow("自定义返回图标") { activity.setPage("caricon") }, block(top = dip(14)))
        // 功能入口行（M6k26：方控学习改为独立页面跳转，替代原全屏 Dialog —— 部分 ROM Dialog 内容区不渲染）
        column.addView(entryRow("方向盘按键学习") { activity.setPage("steering") }, block(top = dip(8)))
        // 1.0.29 系统诊断：蓝牙栈状态/getprop/进程/root 探测（t3-p1 等无 ADB 车机的排查通道）
        // 1.1.4：重做为中文检测报告（逐项检测+连接建议矩阵），原始取证数据仅写日志不上屏；
        // 报告页「上传诊断日志」直接接设置页 Gitee 上传通道。
        column.addView(entryRow("系统诊断（蓝牙/WiFi/热点/USB）") {
            Diagnostics.run(activity) { uploadLogToGitee() }
        }, block(top = dip(8), bottom = dip(8)))

        // ── vc197：FE6 车型测试（实验功能 + 语音通路体检）────────────────────
        // 统一挂在「FE6 车型测试」小标题下，**只在 FE6 机型出现**，子项三块：
        //  ① 实验性语音兜底开关：上行采集/发送解耦（静音保活，防 iPhone 2s 拆流）+
        //     有 root 时直读 ALSA 采集节点绕开 AudioFlinger 的静音填充
        //  ② 一键体检：root 语音流路径取证（B1-B5）+ AudioRecord 矩阵（L0-L12，含 24000Hz
        //     与 stereo 档）+ root 直采（R1a/R1b/R1c）+ R2/R3，约 4~6 分钟
        //  ③ 只做拓扑侦察：仅 B1-B5，约 8s，先确认 root 与「谁占着麦克风」
        // R2（停占用进程）/ R3（解 mic 静音）是写操作，需下面的授权勾选，默认不勾；
        // R3 测完自动回滚，改动前后值全量写报告。结果只进日志与外部私有目录，不上传。
        // vc331 ④：连点版本号 5 次可在任意机型解锁本块（进程内有效，重启即隐藏；
        // 与 AEC 设置项完全解耦——解锁只放菜单，不改变回声消除行为）。
        builtWithFe6Unlock = fe6MenuUnlocked
        if (Fe6Device.isFe6() || fe6MenuUnlocked) {
            column.addView(sectionLabel("FE6 车型测试"), block(top = dip(14), bottom = dip(4)))
            column.addView(
                TextView(activity).apply {
                    text = "这台车机的语音上行被 AudioFlinger 灌静音（车机自带语音助手正常收音），" +
                        "下面是针对性实验项。\n" +
                        "①【授权并自检 root】先点这个：会请求 root 权限并当场试采 1 秒，" +
                        "直接告诉你能不能拿到真音。**必须在连 CarPlay 之前点**——投屏全屏时" +
                        "授权框可能弹不出来；\n" +
                        "②【语音兜底】改发送架构 + root 直采，勾选后需重新连接才生效；\n" +
                        "③【一键体检】先断开 CarPlay 再点，4~6 分钟，过程中【请对着车机连续说话】；\n" +
                        "④ 结果都写入运行日志。"
                    setTextColor(Ui.SUB)
                    textSize = 11f
                    setLineSpacing(dip(2).toFloat(), 1f)
                },
                block(bottom = dip(6)),
            )
            // ① vc198：root 授权与自检（子项之首，且必须在建链之前）
            column.addView(
                Button(activity).apply {
                    text = "① 授权并自检 root"
                    textSize = 12f
                    minHeight = dip(34)
                    setAllCaps(false)
                    background = Ui.pillSolid(activity, Ui.PRIMARY)
                    setTextColor(Ui.PRIMARY_ON)
                    setPadding(dip(14), dip(5), dip(14), dip(5))
                    setOnClickListener { startRootSelfTest() }
                },
                block(top = dip(2), bottom = dip(4)),
            )
            tvRootAuthStatus = TextView(activity).apply {
                setTextColor(Ui.SUB)
                textSize = 12f
                setLineSpacing(dip(2).toFloat(), 1f)
                text = "root：尚未自检"
            }
            tvRootAuthStatus?.let { column.addView(it, block(bottom = dip(8))) }
            // ② 实验性兜底开关
            cbFe6Voice?.let { box ->
                column.addView(box, block(top = dip(2), bottom = dip(8)))
            }
            // ② / ③ 体检与拓扑侦察
            tvVoiceProbeStatus = TextView(activity).apply {
                setTextColor(Ui.SUB)
                textSize = 12f
                setLineSpacing(dip(2).toFloat(), 1f)
                text = "尚未体检"
            }
            column.addView(tvVoiceProbeStatus, block(top = dip(2), bottom = dip(6)))
            cbVoiceProbeWrite = checkbox("允许修改车机音频设置（停占用进程 / 解 mic 静音，测完自动还原）")
            column.addView(cbVoiceProbeWrite, block(bottom = dip(4)))
            val voiceProbeRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    Button(activity).apply {
                        text = "一键体检"
                        textSize = 12f
                        minHeight = dip(34)
                        setAllCaps(false)
                        background = Ui.pillSolid(activity, Ui.PRIMARY)
                        setTextColor(Ui.PRIMARY_ON)
                        setPadding(dip(14), dip(5), dip(14), dip(5))
                        setOnClickListener { startVoiceProbe(full = true) }
                    },
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { rightMargin = dip(10) },
                )
                addView(
                    Button(activity).apply {
                        text = "只做拓扑侦察"
                        textSize = 12f
                        minHeight = dip(34)
                        setAllCaps(false)
                        setOnClickListener { startVoiceProbe(full = false) }
                    },
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            column.addView(voiceProbeRow, block(top = dip(2), bottom = dip(8)))
        }

        // 运行日志：预览（对话框）+ 导出（文件快照）+ Gitee 上传配置/上传（M6k25）
        val logRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                TextView(activity).apply {
                    text = "运行日志"
                    setTextColor(Ui.TEXT)
                    // 1.1.3（UI 字号调整）：入口行属子项，-3dp（原 16f）。
                    textSize = 13f
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(smallOutlineButton("预览") { showLogPreview() }, sideMargin())
            addView(smallOutlineButton("导出") { exportLog() }, sideMargin())
            addView(smallOutlineButton("上传") { uploadLogToGitee() }.also { giteeUploadButton = it }, sideMargin())
        }
        column.addView(logRow, block(top = dip(14)))

        // fe6t1：数据流抓包（应用层 pcap，无 root）——NCM 桥入/出站以太网帧环形落盘
        //（3 文件 × 32MB 滚动覆盖），供 wedge/黑边等数据面问题取证。文件在
        // Android/data/<pkg>/files/pcap/，文件管理器可直接取出，Wireshark 打开即读。
        val pcapStatus = TextView(activity).apply {
            text = if (PcapTap.isActive()) "抓包中：${PcapTap.currentFile()}" else "未抓包"
            setTextColor(Ui.SUB)
            textSize = 11f
        }
        val pcapRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                TextView(activity).apply {
                    text = "数据流抓包（试验）"
                    setTextColor(Ui.TEXT)
                    textSize = 13f
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(smallOutlineButton("开始") {
                val dir = File(activity.getExternalFilesDir(null), "pcap")
                val path = PcapTap.start(dir)
                pcapStatus.text = "抓包中：$path"
                LiteLog.log("service", "pcap capture started: $path")
                Toast.makeText(activity, "开始抓包（NCM 入/出站），文件在 files/pcap/", Toast.LENGTH_SHORT).show()
            }, sideMargin())
            addView(smallOutlineButton("停止") {
                val s = PcapTap.stats()
                PcapTap.stop()
                pcapStatus.text = "已停止（$s）"
                LiteLog.log("service", "pcap capture stopped: $s")
                Toast.makeText(activity, "已停止抓包", Toast.LENGTH_SHORT).show()
            }, sideMargin())
        }
        column.addView(pcapRow, block(top = dip(14)))
        column.addView(pcapStatus, block(top = dip(2)))

        // 关于：M15 纪律，真实 versionName
        column.addView(divider(), block(top = dip(14)))
        column.addView(
            TextView(activity).apply {
                text = "关于"
                setTextColor(Ui.TEXT)
                // 1.1.3（UI 字号调整）：入口行属子项，-3dp（原 16f）。
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
            },
            block(top = dip(12), bottom = dip(2)),
        )
        tvVersion = TextView(activity).apply {
            setTextColor(Ui.SUB)
            textSize = 13f
        }
        // vc331 ④：连点版本号 5 次（2 秒窗口）解锁「FE6 车型测试」整块。计时用
        // SystemClock 时间戳，不新增线程/Handler/postDelayed。
        tvVersion.setOnClickListener {
            val now = android.os.SystemClock.elapsedRealtime()
            versionTapCount = if (now - lastVersionTapMs > VERSION_TAP_WINDOW_MS) 1 else versionTapCount + 1
            lastVersionTapMs = now
            if (versionTapCount >= VERSION_TAP_COUNT) {
                versionTapCount = 0
                fe6MenuUnlocked = true
                Toast.makeText(
                    activity,
                    "FE6专属选项已显示，请回主页重入设置页可见",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        updateButton = smallOutlineButton("检查更新") { }
        updateButton.setOnClickListener { UpdateUi.check(activity, updateButton) }
        column.addView(
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    tvVersion,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                addView(updateButton, sideMargin())
            },
            block(),
        )
        // vc325：设备码 = ROM 指纹 + 8 位安装实例码（已去蓝牙 MAC），供用户报障时报号；
        // 同型号不同机器靠 ROM 段区分，实例码只做同一安装的追踪。
        // 点按/长按都复制，避免老车机触摸屏长按判定不稳（不能只做长按）。
        val c0DeviceStart = System.nanoTime()
        c0ExperienceNs = c0DeviceStart - c0ExperienceStart
        c0PreDeviceNs = c0DeviceStart - c0ContentStart
        val deviceCode = DeviceCode.of()
        c0DeviceNs = System.nanoTime() - c0DeviceStart
        column.addView(
            TextView(activity).apply {
                text = "设备码：$deviceCode（点按复制）"
                setTextColor(Ui.SUB)
                textSize = 13f
                setOnClickListener { copyDeviceCode(deviceCode) }
                setOnLongClickListener {
                    copyDeviceCode(deviceCode)
                    true
                }
            },
            block(top = dip(4)),
        )
        // 1.1.3（GPLv3 合规）：开源声明入口——上游署名 + 许可证 + 源码地址 + 商标免责。
        column.addView(
            TextView(activity).apply {
                text = "本软件基于开源项目 DiPlay（GPL-3.0）修改"
                setTextColor(Ui.SUB)
                textSize = 11f
            },
            block(top = dip(4)),
        )
        column.addView(
            TextView(activity).apply {
                text = "查看开源许可与声明 ▸"
                setTextColor(Ui.PRIMARY)
                textSize = 13f
                setOnClickListener { showLicenseNotice() }
            },
            block(top = dip(2)),
        )
        return ScrollView(activity).apply {
            addView(column, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun buildHeader(): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            ImageView(activity).apply {
                setImageDrawable(IconPainter.back(activity, 22, Ui.TEXT))
                setPadding(0, dip(8), dip(12), dip(8))
                setOnClickListener { activity.goHome() }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        addView(
            TextView(activity).apply {
                text = "设置"
                setTextColor(Ui.TEXT)
                textSize = 20f
                setTypeface(typeface, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
    }

    /**
     * 复制设备码到系统剪贴板（不新增权限）。老车机剪贴板服务可能缺失，
     * 因此失败时用 Toast 兜底提示，码本身仍显示在页面上，可手抄。
     */
    private fun copyDeviceCode(code: String) {
        try {
            val clipboard =
                activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("设备码", code))
                Toast.makeText(activity, "设备码已复制：$code", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(activity, "当前系统不支持复制：$code", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
            Toast.makeText(activity, "复制失败：$code", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 1.1.3（GPLv3 合规）：开源许可与声明弹窗——许可证、上游署名、商标免责、数据说明。
     * 内容与公开仓 README 同步维护：源码 https://github.com/wangliunian5/diplay-lite
     */
    private fun showLicenseNotice() {
        val body = TextView(activity).apply {
            setTextColor(Ui.TEXT)
            textSize = 12f
            setPadding(dip(20), dip(12), dip(20), dip(8))
            text = buildString {
                appendLine("【许可】")
                appendLine("本软件是自由软件，基于 GNU GPL-3.0 授权分发，不提供任何担保。")
                appendLine("你可以在 GPL-3.0 条款下自由使用、学习、修改和再分发本软件；再分发（含修改版）须同样以 GPL-3.0 提供完整对应源码。")
                appendLine()
                appendLine("【上游致谢】")
                appendLine("本软件基于开源项目 DiPlay（© shihabal3amri）修改：")
                appendLine("https://github.com/shihabal3amri/DiPlay")
                appendLine("本分支（DiPlay Lite）为社区维护的非官方版本，修改内容包括：老车机兼容适配（API16+）、设置界面重构、系统诊断取证增强、低配设备性能优化。")
                appendLine("本分支源码：")
                appendLine("https://github.com/wangliunian5/diplay-lite")
                appendLine()
                appendLine("【商标声明】")
                appendLine("应用内可选择的各汽车品牌标志（BEIJING、BMW、BYD、Ford、Honda、Hyundai、Nissan、Stellantis、Toyota、Volkswagen）版权归各自权利人，仅供车主个性化识别使用；本应用与上述各汽车厂家无关联，未获其授权或背书。")
                appendLine("CarPlay 为 Apple Inc. 的商标；本应用与 Apple Inc. 无关联，未经 MFi 认证。")
                appendLine()
                appendLine("【数据说明】")
                appendLine("运行日志仅在你主动点击「上传」时发送至维护者的日志仓库，用于问题排查；应用不会在后台收集或上传任何数据。")
            }
        }
        val scroll = ScrollView(activity).apply { addView(body) }
        AppDialog.Builder(activity)
            .setTitle("开源许可与声明")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .show()
    }

    /** 音乐缓存毫秒应用：范围内才落盘（10-4000ms），越界忽略本次输入。 */
    private fun applyBuffer(input: EditText) {
        if (isLoading) return
        val value = input.text.toString().trim().toIntOrNull() ?: return
        if (value in LiteConfig.MIN_MEDIA_BUFFER_MILLIS..LiteConfig.MAX_MEDIA_BUFFER_MILLIS) {
            persistFromForm()
            LiteLog.log("ui", "设置：音乐缓存 ${value}ms")
            Toast.makeText(activity, "已保存：音乐缓存 ${value}ms，重新连接后生效", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 数值行：左标题 ｜ 右数值框（hint=允许范围，text=当前值回显）+ 应用按钮。
     */
    private fun buildValueRow(parent: LinearLayout, title: String, hint: String, onApply: (EditText) -> Unit): EditText {
        val input = EditText(activity).apply {
            background = Ui.fillInput(activity)
            setHintTextColor(Ui.SUB)
            setTextColor(Ui.TEXT)
            textSize = 13f
            setSingleLine()
            gravity = Gravity.CENTER
            this.hint = hint
            setPadding(dip(10), dip(7), dip(10), dip(7))
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                TextView(activity).apply {
                    text = title
                    setTextColor(Ui.TEXT)
                    // 1.1.3（UI 字号调整）：数值行标题属子项，-3dp（原 16f）。
                    textSize = 13f
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                input,
                LinearLayout.LayoutParams(dip(110), LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dip(10) },
            )
            addView(
                Button(activity).apply {
                    text = "应用"
                    // 1.1.3：按钮跟随字号调整（14f → 12f）。
                    textSize = 12f
                    minHeight = dip(34)
                    setAllCaps(false)
                    background = Ui.pillSolid(activity, Ui.PRIMARY)
                    setTextColor(Ui.PRIMARY_ON)
                    setPadding(dip(14), dip(5), dip(14), dip(5))
                    setOnClickListener { onApply(input) }
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        }
        parent.addView(row, block(top = dip(4), bottom = dip(4)))
        return input
    }

    private fun radio(text: String): RadioButton = RadioButton(activity).apply {
        this.text = text
        setTextColor(Ui.TEXT)
        // 1.1.3（UI 字号调整）：所有单选均为「小项」，统一 13f（小标题归属层级）。
        textSize = 13f
        setButtonDrawable(Ui.radio(activity, false))
        setPadding(dip(8), dip(4), dip(8), dip(4))
        // M6k19：自定义 buttonDrawable 偏小时文字基线与圈错位（8815 实测），强制垂直居中。
        gravity = Gravity.CENTER_VERTICAL
    }

    /** M6k21：「标签 · 当前值 [进入]」，进入弹 0~20 单选对话框（点选即试听）。 */
    private fun audioStreamRow(label: String, isMedia: Boolean): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            TextView(activity).apply {
                text = label
                setTextColor(Ui.TEXT)
                // 1.1.3（UI 字号调整）：音道行属子项，-3dp（原 16f）。
                textSize = 13f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val value = TextView(activity).apply {
            setTextColor(Ui.SUB)
            textSize = 12f
        }
        if (isMedia) mediaStreamValueText = value else navStreamValueText = value
        addView(
            value,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dip(8) },
        )
        addView(
            Button(activity).apply {
                text = "进入"
                // 1.1.3：按钮跟随字号调整（14f → 12f）。
                textSize = 12f
                minHeight = dip(34)
                setAllCaps(false)
                background = Ui.pillOutline(activity, Ui.OUTLINE)
                setTextColor(Ui.OUTLINE)
                setPadding(dip(12), dip(4), dip(12), dip(4))
                setOnClickListener { showAudioStreamDialog(label, isMedia) }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
    }

    private fun showAudioStreamDialog(label: String, isMedia: Boolean) {
        val current = if (isMedia) mediaAudioStreamValue else navAudioStreamValue
        val names = (0..20).map { if (it == 0) "0 · 自动路由" else it.toString() }.toTypedArray()
        val dialog = AppDialog.Builder(activity)
            .setTitle(label)
            .setSingleChoiceItems(names, current) { _, which ->
                // 点选即试听：与实际播放同路径（0=usage，1~20=传统 stream type）
                AudioChannelPreview.play(activity, which, isMedia)
            }
            .setPositiveButton("保存") { d, _ ->
                val selected = d.getCheckedItemPosition()
                if (isMedia) mediaAudioStreamValue = selected else navAudioStreamValue = selected
                updateStreamValueTexts()
                persistFromForm()
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnDismissListener {
            AudioChannelPreview.close()
            AudioChannelPreview.currentActivity = null
        }
        dialog.show()
    }

    private fun updateStreamValueTexts() {
        mediaStreamValueText.text = "· $mediaAudioStreamValue"
        navStreamValueText.text = "· $navAudioStreamValue"
    }

    /**
     * vc238：麦克风收音增益入口行 —— 造型与「媒体音频流」行一致（标签 · 当前值 [进入]）。
     * 整行与按钮都可点；弹层横竖屏共用一套（AppDialog 自带「视口 90% 宽 + 居中」的既有宽度规范，
     * 不为横屏新增布局文件）。
     */
    private fun micGainRow(): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setOnClickListener { showMicGainDialog() }
        addView(
            TextView(activity).apply {
                text = "麦克风收音增益"
                setTextColor(Ui.TEXT)
                textSize = 13f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        micGainValueText = TextView(activity).apply {
            setTextColor(Ui.SUB)
            textSize = 12f
            text = micGainLabel(micGainValue)
        }
        addView(
            micGainValueText,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dip(8) },
        )
        addView(
            Button(activity).apply {
                text = "进入"
                textSize = 12f
                minHeight = dip(34)
                setAllCaps(false)
                background = Ui.pillOutline(activity, Ui.OUTLINE)
                setTextColor(Ui.OUTLINE)
                setPadding(dip(12), dip(4), dip(12), dip(4))
                setOnClickListener { showMicGainDialog() }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
    }

    private fun micGainLabel(db: Int): String = "· $db dB"

    /**
     * vc238：麦克风收音增益弹层 —— 滑块（0~10 dB）+ 实时数值 + 保存/取消。
     * 沿用「媒体音频流」弹层的观感：AppDialog 壳 + Ui 色板；API16 无 tint 接口，
     * 轨道用 LayerDrawable（BORDER 底 + ACCENT 进度）拼装，滑块为实心 ACCENT 圆点。
     * 增益在采集回调内逐帧现读，保存即生效（无需重连）；关闭弹层后入口行数值同步刷新。
     */
    private fun showMicGainDialog() {
        var draft = micGainValue
        val valueText = TextView(activity).apply {
            text = micGainLabelText(draft)
            setTextColor(Ui.TEXT)
            textSize = 16f
        }
        val slider = SeekBar(activity).apply {
            max = LiteConfig.MAX_MIC_GAIN_DB - LiteConfig.MIN_MIC_GAIN_DB
            progress = draft - LiteConfig.MIN_MIC_GAIN_DB
            thumbOffset = dip(8)
            progressDrawable = micGainTrack()
            thumb = micGainThumb()
            setPadding(dip(8), dip(8), dip(8), dip(8))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    draft = LiteConfig.MIN_MIC_GAIN_DB + progress
                    valueText.text = micGainLabelText(draft)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}

                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        val hint = TextView(activity).apply {
            text = "0 = 关闭（默认，行为与未开启完全一致）。逐样点 10^(dB/20) 放大并做峰值软限幅防削波。" +
                "采集回调内一次完成，不增加延迟。保存即时生效，无需重连。"
            setTextColor(Ui.SUB)
            textSize = 12f
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(valueText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(
                slider,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dip(6) },
            )
            addView(
                hint,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dip(6) },
            )
        }
        AppDialog.Builder(activity)
            .setTitle("麦克风收音增益（0~${LiteConfig.MAX_MIC_GAIN_DB} dB）")
            .setView(content)
            .setPositiveButton("保存") { _, _ ->
                micGainValue = draft
                micGainValueText.text = micGainLabel(micGainValue)
                persistFromForm()
            }
            .setNegativeButton("取消", null)
            .create()
            .show()
    }

    private fun micGainLabelText(db: Int): String = if (db <= 0) "0 dB（关闭）" else "$db dB"

    /** 滑块轨道：BORDER 底 + ACCENT 进度（API16 无 setProgressTintList，用 Drawable 拼装）。 */
    private fun micGainTrack(): Drawable {
        val background = GradientDrawable().apply {
            setColor(Ui.BORDER)
            cornerRadius = dip(2).toFloat()
            setSize(dip(200), dip(4))
        }
        val progress = GradientDrawable().apply {
            setColor(Ui.ACCENT)
            cornerRadius = dip(2).toFloat()
            setSize(dip(200), dip(4))
        }
        val layer = LayerDrawable(
            arrayOf<Drawable>(background, ClipDrawable(progress, Gravity.LEFT, ClipDrawable.HORIZONTAL)),
        )
        layer.setId(1, android.R.id.progress)
        return layer
    }

    private fun micGainThumb(): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Ui.ACCENT)
        setSize(dip(16), dip(16))
    }

    private fun checkbox(text: String): CheckBox = CheckBox(activity).apply {
        this.text = text
        setTextColor(Ui.TEXT)
        // 1.1.3（UI 字号调整）：复选框主项 16f；20261012 实机反馈——与「音频缓存」等数值行
        // 标题同 dp，统一 13f（竖屏小屏一行放得下）。
        textSize = 13f
        setButtonDrawable(Ui.checkbox(activity, false))
        setPadding(dip(8), dip(4), dip(8), dip(4))
        setOnCheckedChangeListener { buttonView, _ ->
            buttonView.setButtonDrawable(Ui.checkbox(activity, buttonView.isChecked))
            if (!isLoading) persistFromForm()
        }
    }

    private fun entryRow(title: String, onClick: () -> Unit): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            TextView(activity).apply {
                text = title
                setTextColor(Ui.TEXT)
                // 1.1.3（UI 字号调整）：入口行属子项，-3dp（原 16f）。
                textSize = 13f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(
            Button(activity).apply {
                text = "进入"
                // 1.1.3：按钮跟随字号调整（14f → 12f）。
                textSize = 12f
                minHeight = dip(34)
                setAllCaps(false)
                background = Ui.pillOutline(activity, Ui.OUTLINE)
                setTextColor(Ui.OUTLINE)
                setPadding(dip(18), dip(5), dip(18), dip(5))
                setOnClickListener { onClick() }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
    }

    private fun smallOutlineButton(text: String, onClick: () -> Unit): Button = Button(activity).apply {
        setText(text)
        // 1.1.3：按钮跟随字号调整（14f → 12f）。
        textSize = 12f
        minHeight = dip(34)
        setAllCaps(false)
        background = Ui.pillOutline(activity, Ui.OUTLINE)
        setTextColor(Ui.OUTLINE)
        setPadding(dip(16), dip(5), dip(16), dip(5))
        setOnClickListener { onClick() }
    }

    private fun sideMargin(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dip(8) }

    private fun sectionLabel(text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(Ui.TEXT)
        // 1.1.3（UI 字号调整）：分组大标题 +1dp（原 16f）。
        textSize = 17f
        setTypeface(typeface, Typeface.BOLD)
    }

    /** 1.1.3（UI 字号调整）：小节标题（归属层）——加回「自动连接方式/纵横比设定/画面方向/音视频传输方式/音道选择」。 */
    private fun subSectionLabel(text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(Ui.SUB)
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun divider(): View = View(activity).apply { setBackgroundColor(Ui.LINE) }

    private fun block(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = top
            bottomMargin = bottom
        }

    /** 1.0.29：手动分辨率输入行的子项参数（WRAP 内容 + 左边距）。 */
    private fun rowStretch(left: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = left
        }

    /**
     * vc161：改递归遍历——WrapRadioGroup 是「多行容器」，单选按钮在行内而非直接子级，
     * 原单层遍历取不到（且会 ClassCastException）。对普通 RadioGroup 行为不变。
     */
    private fun refreshRadioDrawables(group: ViewGroup) {
        for (i in 0 until group.childCount) {
            when (val child = group.getChildAt(i)) {
                is RadioButton -> child.setButtonDrawable(Ui.radio(activity, child.isChecked))
                is ViewGroup -> refreshRadioDrawables(child)
            }
        }
    }

    /**
     * 各组单选全部刷新选中态染色（自绘 drawable 不感知 checked 状态变化，必须手动重设）。
     * vc161：改用容器字段而非 `.parent` —— WrapRadioGroup 的按钮挂在**行**上，
     * 取 parent 只能刷到一行，会漏掉折行后另一行的按钮。
     */
    private fun refreshAllDrawables() {
        refreshRadioDrawables(rgOrientation)
        refreshRadioDrawables(rgAutoChannel)
        refreshRadioDrawables(rgBtSelect)
        // avGroup 是局部变量（非字段），且其仍是 RadioGroup、按钮为直接子级，用 parent 取
        (rbAvFull.parent as? ViewGroup)?.let { refreshRadioDrawables(it) }
        // 1.0.29：分辨率设定组。
        refreshRadioDrawables(rgResolution)
        // vc157：帧率四档组。
        refreshRadioDrawables(rgFps)
    }

    // ---------- 表单读写 ----------

    private fun loadIntoForm() {
        isLoading = true
        val config = LiteConfig.load(activity)
        inputScale.setText(config.videoScalePercent.toString())
        inputDuck.setText(config.navDuckPercent.toString())
        inputBuffer.setText(config.mediaBufferMillis.toString())
        when (config.activeChannel) {
            "relay" -> rbAutoRelay.isChecked = true
            "p2p" -> rbAutoP2p.isChecked = true
            "usb" -> rbAutoUsb.isChecked = true
            else -> rbAutoCar.isChecked = true
        }
        when (config.orientationMode) {
            // M6k24：auto 已取消，历史值归一显示为强制横屏。
            "portrait" -> rbOrientPortrait.isChecked = true
            else -> rbOrientLand.isChecked = true
        }
        rbAvFull.isChecked = config.avPathMode != "bt_audio"
        rbAvBt.isChecked = config.avPathMode == "bt_audio"
        // 1.1.3（bt_audio 试验）：长按「蓝牙音频+CarPlay」循环切换 /info 声明变体并立即落盘，
        // 无独立 UI。no_audio=现状（清音频位+省略音频声明键）；keep_formats=清位但保留声明键。
        rbAvBt.setOnLongClickListener {
            val next = if (LiteConfig.load(activity).btAudioInfoVariant == "keep_formats") "no_audio" else "keep_formats"
            LiteConfig.setBtAudioInfoVariant(activity, next)
            Toast.makeText(activity, "bt_audio /info 变体：$next（重开会话生效）", Toast.LENGTH_LONG).show()
            true
        }
        // 1.0.29：分辨率设定回显（vc60：手动行恒显示，只回显选中态与数值）。
        when (config.resolutionMode) {
            "stretch" -> rbResStretch.isChecked = true
            "manual" -> rbResManual.isChecked = true
            else -> rbResFit.isChecked = true
        }
        inputResW.setText(config.manualWidth.toString())
        inputResH.setText(config.manualHeight.toString())
        mediaAudioStreamValue = config.mediaAudioStream
        navAudioStreamValue = config.navAudioStream
        updateStreamValueTexts()
        cbBoot.isChecked = config.bootAutostart
        cbBootBluetooth.isChecked = config.bootAutoBluetooth
        cbBootHotspot.isChecked = config.bootAutoHotspot
        cbBootWifi.isChecked = config.bootAutoWifi
        cbAutoConnect.isChecked = config.autoConnect
        cbSoftDecode.isChecked = config.softwareVideoDecoder
        cbFe6Voice?.isChecked = config.rootMicFallback
        // vc157：帧率四档回显（load 已过网格校验，else 兜底 30）。
        when (config.videoFps) {
            25 -> rbFps25.isChecked = true
            40 -> rbFps40.isChecked = true
            60 -> rbFps60.isChecked = true
            else -> rbFps30.isChecked = true
        }
        cbSpeaker.isChecked = config.speakerForCalls
        cbVoiceMedia.isChecked = config.voiceRoutedToMedia
        cbBtMusicOnPlay.isChecked = config.btMusicOnPlay
        cbRadioOnMusicStop.isChecked = config.radioOnMusicStop
        cbMediaReturnToSelf.isChecked = config.mediaReturnToDiplay
        cbPrebuffer.isChecked = config.audioPrebuffer
        // vc238：A1 —— 视频待渲帧不合并（默认开，旧键已由 LiteConfig 迁移重置）。
        cbNoCoalesce.isChecked = config.videoNoCoalesce
        // 2026-11-07：有线实验 —— 内核 NCM（默认关）。
        cbWiredKernelNcm.isChecked = config.wiredKernelNcmExperiment
        cbWiredUserspaceNcm.isChecked = config.wiredUserspaceNcmExperiment
        // vc331 ①③②：位置上报 / 回声消除 / 状态栏位置回显。
        cbLocationReport.isChecked = config.locationReportingEnabled
        cbAecOff.isChecked = !config.aecEnabled
        selectStatusBarEdge(config.statusBarEdge)
        // vc238：麦克风收音增益行当前值回显。
        micGainValue = config.micGainDb
        micGainValueText.text = micGainLabel(micGainValue)
        // vc184：蓝牙选择单选 + 自定义名称回显（接管原「外置 USB 蓝牙（实验）」开关）。
        rbBtCar.isChecked = !config.usbBtDongle
        rbBtUsb.isChecked = config.usbBtDongle
        isLoading = false
        // vc164：按载入后的实际值决定应用按钮显隐（isLoading=false 后才不会被守卫拦掉）
        updateApplyResButton()
    }

    /**
     * vc159 引入，vc161 改实现：方向是**启动级全局属性**（onCreate 读 config 决定
     * requestedOrientation），vc147 的「下次连接生效」对它不成立，必须让 onCreate 重跑。
     *
     * ⚠️ 原实现（Launcher intent + `killProcess`）有两个问题，vc161 已改掉：
     * ① `startActivity` 是异步的，紧接着 `killProcess`，车机这类慢 AMS 上可能
     *    **intent 还没送达进程就被杀** → 表现为「点了应用没起来」；
     * ② `killProcess` **不走 onDestroy**，LiteSessionService 无法优雅拆栈
     *    （iPhone 收不到断开信号）、VPN 不解绑，只能靠下次启动 `ensureCleanVpnState()`
     *    自检兜底。
     *
     * 改 `recreate()`：同样完整重跑 onCreate（满足"启动级属性"要求），但走完整生命周期，
     * onDestroy 会正常清理会话与 VPN，且不杀进程。
     * LiteConfig.save 走 commit()，persistFromForm 完成即已落盘，重建不丢
     * （nova 3e「apply 未落盘」教训）。
     */
    private fun restartAppForOrientation() {
        activity.recreate()
    }

    /** 全量读控件合并落盘（copy 保底；信道/加密归热点配置页，这里不触碰）。 */
    private fun persistFromForm() {
        val current = LiteConfig.load(activity)
        val scale = inputScale.text.toString().trim().toIntOrNull()
            ?.coerceIn(LiteConfig.MIN_SCALE_PERCENT, LiteConfig.MAX_SCALE_PERCENT)
            ?: current.videoScalePercent
        val duck = inputDuck.text.toString().trim().toIntOrNull()
            ?.coerceIn(LiteConfig.MIN_DUCK_PERCENT, LiteConfig.MAX_DUCK_PERCENT)
            ?: current.navDuckPercent
        val buffer = inputBuffer.text.toString().trim().toIntOrNull()
            ?.coerceIn(LiteConfig.MIN_MEDIA_BUFFER_MILLIS, LiteConfig.MAX_MEDIA_BUFFER_MILLIS)
            ?: current.mediaBufferMillis
        // 1.0.29：手动宽高非数字时保留原值（显式校验在 applyManualResolution 里做）。
        val manualW = inputResW.text.toString().trim().toIntOrNull()
            ?.coerceIn(LiteConfig.MIN_MANUAL_RESOLUTION, LiteConfig.MAX_MANUAL_RESOLUTION)
            ?: current.manualWidth
        val manualH = inputResH.text.toString().trim().toIntOrNull()
            ?.coerceIn(LiteConfig.MIN_MANUAL_RESOLUTION, LiteConfig.MAX_MANUAL_RESOLUTION)
            ?: current.manualHeight
        // vc321：任何一次冲突都必须选一项或取消，禁止双选落盘。
        if (cbBootHotspot.isChecked && cbBootWifi.isChecked) {
            if (bootConflictDialogVisible) return
            bootConflictDialogVisible = true
            val cancelSelection = {
                setBootNetworkChecks(current.bootAutoHotspot, current.bootAutoWifi && !current.bootAutoHotspot)
                LiteLog.log("ui", "互斥强制：取消返回")
            }
            bootConflictDialog = AppDialog.Builder(activity)
                .setTitle("自启选项互斥")
                .setMessage("「开机自启热点」与「开机自启WIFI」会互相干扰，请只保留一项。")
                .setPositiveButton("保留热点自启") { _, _ ->
                    setBootNetworkChecks(true, false)
                    LiteLog.log("ui", "互斥强制：保留热点自启")
                    persistFromForm()
                }
                .setNegativeButton("保留WiFi自启") { _, _ ->
                    setBootNetworkChecks(false, true)
                    LiteLog.log("ui", "互斥强制：保留WiFi自启")
                    persistFromForm()
                }
                .setNeutralButton("取消返回") { _, _ -> cancelSelection() }
                .setOnCancelListener { cancelSelection() }
                .setOnDismissListener {
                    bootConflictDialogVisible = false
                    bootConflictDialog = null
                }
                .show()
            return
        }
        LiteConfig.save(
            activity,
            current.copy(
                videoScalePercent = scale,
                navDuckPercent = duck,
                mediaBufferMillis = buffer,
                resolutionMode = currentResolutionMode(),
                manualWidth = manualW,
                manualHeight = manualH,
                // vc158：新增 p2p（Wi-Fi Direct）通道选项。
                activeChannel = when {
                    rbAutoRelay.isChecked -> "relay"
                    rbAutoP2p.isChecked -> "p2p"
                    rbAutoUsb.isChecked -> "usb"
                    else -> "car"
                },
                // vc157：帧率四档落盘（脏值防线在 LiteConfig.load 的 sanitizeFps）。
                videoFps = when {
                    rbFps25.isChecked -> 25
                    rbFps40.isChecked -> 40
                    rbFps60.isChecked -> 60
                    else -> 30
                },
                speakerForCalls = cbSpeaker.isChecked,
                voiceRoutedToMedia = cbVoiceMedia.isChecked,
                btMusicOnPlay = cbBtMusicOnPlay.isChecked,
                radioOnMusicStop = cbRadioOnMusicStop.isChecked,
                mediaReturnToDiplay = cbMediaReturnToSelf.isChecked,
                audioPrebuffer = cbPrebuffer.isChecked,
                // vc238：A1 —— 视频待渲帧不合并（重连生效）。
                videoNoCoalesce = cbNoCoalesce.isChecked,
                // 2026-11-07：有线实验 —— 内核 NCM 数据面（断开重连后生效）。
                wiredKernelNcmExperiment = cbWiredKernelNcm.isChecked,
                // vc332：用户态 lwIP NCM 数据面（断开重连后生效，与内核 NCM 互斥）。
                wiredUserspaceNcmExperiment = cbWiredUserspaceNcm.isChecked,
                // vc238：麦克风收音增益（0=关闭，1~10 dB，即时生效）。
                micGainDb = micGainValue,
                usbBtDongle = rbBtUsb.isChecked,
                softwareVideoDecoder = cbSoftDecode.isChecked,
                // vc331 ①：位置上报（下次连接生效）。②③ 由各自确认框单独落盘，此处不碰。
                locationReportingEnabled = cbLocationReport.isChecked,
                // vc197：非 FE6 机型根本不创建该控件，保存时恒 false（保持老行为）。
                rootMicFallback = cbFe6Voice?.isChecked ?: false,
                orientationMode = currentOrientationMode(),
                avPathMode = if (rbAvBt.isChecked) "bt_audio" else "full",
                mediaAudioStream = mediaAudioStreamValue,
                navAudioStream = navAudioStreamValue,
                bootAutostart = cbBoot.isChecked,
                bootAutoBluetooth = cbBootBluetooth.isChecked,
                bootAutoHotspot = cbBootHotspot.isChecked,
                bootAutoWifi = cbBootWifi.isChecked,
                autoConnect = cbAutoConnect.isChecked,
            ),
        )
        // 2026-11-07：该实验为连接级开关，不做热切换；明确提示必须断开重连。
        if (cbWiredKernelNcm.isChecked != current.wiredKernelNcmExperiment) {
            Toast.makeText(
                activity,
                "内核 NCM 实验已${if (cbWiredKernelNcm.isChecked) "开启" else "关闭"}，断开重连后生效",
                Toast.LENGTH_SHORT,
            ).show()
        }
        if (cbWiredUserspaceNcm.isChecked != current.wiredUserspaceNcmExperiment) {
            Toast.makeText(
                activity,
                "用户态 NCM（lwIP）已${if (cbWiredUserspaceNcm.isChecked) "开启" else "关闭"}，断开重连后生效",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    /** vc322：自绘覆盖窗不新建 Window，优先消费 Activity 收到的返回键。 */
    internal fun cancelBootConflict(): Boolean {
        val dialog = bootConflictDialog ?: return false
        dialog.cancel()
        return true
    }

    /** 批量更新时禁止 checkbox 监听器半途保存或再次弹窗。 */
    private fun setBootNetworkChecks(hotspot: Boolean, wifi: Boolean) {
        val wasLoading = isLoading
        isLoading = true
        try {
            cbBootHotspot.isChecked = hotspot
            cbBootWifi.isChecked = wifi
        } finally {
            isLoading = wasLoading
        }
    }

    private fun currentOrientationMode(): String = when {
        rbOrientPortrait.isChecked -> "portrait"
        else -> "land"
    }

    /** 1.0.29：分辨率设定当前选项（fit=自动保持纵横比 / stretch=自动拉伸 / manual=手动）。 */
    private fun currentResolutionMode(): String = when {
        rbResStretch.isChecked -> "stretch"
        rbResManual.isChecked -> "manual"
        else -> "fit"
    }

    /** vc164：分辨率块是否有未应用的改动（模式或手动宽高任一变化即 true）。 */
    private fun resolutionPendingChanged(): Boolean {
        val saved = LiteConfig.load(activity)
        if (currentResolutionMode() != saved.resolutionMode) return true
        val w = inputResW.text.toString().trim().toIntOrNull() ?: saved.manualWidth
        val h = inputResH.text.toString().trim().toIntOrNull() ?: saved.manualHeight
        return w != saved.manualWidth || h != saved.manualHeight
    }



    // vc209：refreshBtDongleStatus/applyBtName 已随设置页两块外置蓝牙 UI 一并删除（迁移至配对窗）。
    /**
     * vc193：启动语音通路体检。跑在独立线程（体检内部有 su 调用与 3s×7 档采集，
     * 绝不能占 UI 线程）；进度只通过 Fe6VoiceProbe 的 volatile 状态回读，UI 侧统一 render。
     */
    /**
     * vc198：root 授权 + 自检。后台线程跑（su 可能要等授权框、试采三档各 1.2s）。
     *
     * 这是 vc197 失败教训的直接对策：vc197 在 CarPlay 会话里由采集线程调 su，
     * 31ms 就返回「未授权」。而同一台车 vc193/194/195 在设置页点按钮时都能拿到
     * `uid=0` ⇒ 差别在**调用时机（前台可见性）与命令写法**。所以把授权独立成按钮、
     * 前移到建链之前，并把「授权 → 部署 → 试采 1 秒」三步结果全打在屏上。
     */
    private fun startRootSelfTest() {
        if (rootSelfTestRunning) {
            toast("自检进行中，请稍候")
            return
        }
        rootSelfTestRunning = true
        tvRootAuthStatus?.text = "自检中…若弹出 root 授权框请点「允许」" +
            "（没有任何弹框 = 已授权过，或系统根本没有 su）"
        Thread({
            val report = try {
                Fe6RootMicSource(activity) { LiteLog.log("media", it) }.selfTest()
            } catch (error: Throwable) {
                "自检异常：${error.javaClass.simpleName}: ${error.message}"
            }
            LiteLog.log("media", "FE6 root 自检结果：\n$report")
            activity.runOnUiThread {
                rootSelfTestRunning = false
                tvRootAuthStatus?.text = report
            }
        }, "fe6-root-selftest").apply { isDaemon = true }.start()
    }

    private fun startVoiceProbe(full: Boolean) {
        if (Fe6VoiceProbe.running) {
            toast("体检进行中，请稍候")
            return
        }
        val allowWrite = ::cbVoiceProbeWrite.isInitialized && cbVoiceProbeWrite.isChecked
        val update: (String) -> Unit = {
            activity.runOnUiThread { renderVoiceProbe() }
        }
        renderVoiceProbe()
        Thread({
            if (full) {
                Fe6VoiceProbe.runFullScan(activity, allowWrite, update)
            } else {
                Fe6VoiceProbe.runTopologyOnly(activity, update)
            }
        }, "micprobe-ui").apply { isDaemon = true }.start()
    }

    private fun renderVoiceProbe() {
        if (!::tvVoiceProbeStatus.isInitialized) return
        tvVoiceProbeStatus.text = buildString {
            if (Fe6VoiceProbe.running) {
                append("进行中：").append(Fe6VoiceProbe.progress.ifBlank { "准备中…" })
            } else {
                append("结论：").append(Fe6VoiceProbe.lastConclusion)
            }
            append("\nroot：").append(Fe6VoiceProbe.lastSuState)
            val body = Fe6VoiceProbe.summary
            if (body.isNotBlank() && body != "尚未体检") append('\n').append(body)
        }
    }

    private fun updateApplyResButton() {
        if (isLoading) return
        applyResModeButton.visibility =
            if (resolutionPendingChanged()) View.VISIBLE else View.GONE
    }

    /** TextWatcher 样板收敛（只关心 afterTextChanged）。 */
    private fun simpleTextWatcher(onChange: () -> Unit): android.text.TextWatcher =
        object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = onChange()
        }

    /** 分辨率显式提交：10-150 钳位；与当前值不同时弹确认（含 >100 超采样警告），确认后下次连接生效。 */
    private fun applyScale(input: EditText) {
        val raw = input.text.toString().trim().toIntOrNull()
        if (raw == null) {
            toast("请先输入数字")
            return
        }
        val clamped = raw.coerceIn(LiteConfig.MIN_SCALE_PERCENT, LiteConfig.MAX_SCALE_PERCENT)
        val current = LiteConfig.load(activity).videoScalePercent
        input.setText(clamped.toString())
        if (clamped == current) {
            toast("分辨率未变化：$clamped%")
            return
        }
        val message = buildString {
            append("原分辨率 $current%，确认修改为 $clamped% 吗？\n\n")
            if (clamped > 100) {
                append("注意：高于 100% 会放大视频画面（超采样），弱硬件可能卡顿发热。\n\n")
            }
            append("点击「应用」后保存，下次连接生效。")
        }
        AppDialog.Builder(activity)
            .setTitle(if (clamped > 100) "放大超采样确认" else "确认修改分辨率")
            .setMessage(message)
            .setNegativeButton("取消") { _, _ -> input.setText(current.toString()) }
            .setPositiveButton("应用") { _, _ ->
                persistFromForm()
                // vc147：不再重建界面，参数下次连接生效（渲染端丢失竞态定案）。
                toast("分辨率已保存：$clamped%，下次连接生效")
            }
            .show()
    }

    /** 压低音量显式提交：30-100 钳位，100 = 不压低。 */
    private fun applyDuck(input: EditText) {
        val raw = input.text.toString().trim().toIntOrNull()
        if (raw == null) {
            toast("请先输入数字")
            return
        }
        val clamped = raw.coerceIn(LiteConfig.MIN_DUCK_PERCENT, LiteConfig.MAX_DUCK_PERCENT)
        input.setText(clamped.toString())
        persistFromForm()
        toast(if (clamped == raw) "音量降低已应用：$clamped%" else "已钳到 $clamped%")
    }

    // ---------- 运行日志 ----------

    /** 预览：内存环形缓冲尾部（长按正文清空由对话框按钮承担）。 */
    private fun showLogPreview() {
        val sb = StringBuilder()
        LiteLog.currentFile()?.let { sb.append("日志文件: ").append(it.absolutePath).append("\n\n") }
        for (line in LiteLog.snapshot()) sb.append(line).append('\n')
        val body = TextView(activity).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(Ui.TEXT)
            text = sb.toString()
            setPadding(dip(12), dip(8), dip(12), dip(8))
        }
        val scroll = ScrollView(activity).apply { addView(body) }
        AppDialog.Builder(activity)
            .setTitle("运行日志")
            .setView(scroll)
            .setNeutralButton("清空") { _, _ -> LiteLog.clear() }
            .setPositiveButton("关闭", null)
            .show()
    }

    /** 导出当前日志到同目录下的新文件（带时间戳）；避免 MTP/文件管理器对同名文件的缓存。 */
    private fun exportLog() {
        if (LiteLog.directory() == null) {
            toast("导出失败：日志未挂载")
            return
        }
        val exported = LiteLog.exportSnapshot()
        if (exported == null) {
            toast("导出失败：日志为空")
            return
        }
        LiteLog.log("ui", "日志已导出：${exported.name}")
        toast("已导出：${exported.name}")
    }

    // ---------- vc240：运行日志上传（含 dongle 链路，四段式统一件） ----------

    private var giteeUploadButton: Button? = null
    @Volatile private var giteeUploading = false

    /** 组装四段式上传件（失败回落 dongle skeleton 模式）→ worker 线程上传 Gitee（60s 总超时）。 */
    private fun uploadLogToGitee() {
        if (giteeUploading) return
        giteeUploading = true
        giteeUploadButton?.isEnabled = false
        Thread({
            // vc255：组包先 flush + 300ms 兜底再取快照边界，必须在 worker 线程执行，
            // 不能把延时压到主线程上。
            val prepared = RuntimeLogUploader.prepare(activity)
            if (prepared == null) {
                // vc255：prepare 失败也属于上传流程结束，同样补一次落盘（否则拒绝原因停在缓冲里）。
                LiteLog.flushNow()
                activity.runOnUiThread {
                    giteeUploading = false
                    giteeUploadButton?.isEnabled = true
                    toast("上传失败：日志为空")
                }
                return@Thread
            }
            val result = RuntimeLogUploader.upload(prepared)
            activity.runOnUiThread {
                giteeUploading = false
                giteeUploadButton?.isEnabled = true
                if (result.ok) {
                    // vc254：带上会话份数；上一会话异常退出时额外提示（闪退现场已随包上传）。
                    val batch = if (prepared.sessions > 1) "（含 ${prepared.sessions} 份会话）" else ""
                    val warn = when (prepared.verdict) {
                        "crash", "abnormal" ->
                            "；上次${LiteLog.verdictLabel(prepared.verdict)}，已一并上传"
                        else -> ""
                    }
                    toast("上传成功：${result.remoteName ?: prepared.fileName}$batch$warn")
                } else {
                    // 界面只给通用话术（不含仓名/token/URL）；状态码与响应摘要由
                    // RuntimeLogUploader 落到本地日志，用户导出即可见。
                    toast(
                        "仓库无法连接，可能版本过旧或凭证过期；" +
                            "日志已导出到 ${prepared.file.absolutePath}，请自行提取分析",
                    )
                }
            }
        }, "diplay-gitee-upload").start()
    }

    /**
     * vc317L：选择车机自带的「蓝牙音乐」应用。
     * 扫描所有可启动应用，按标签/包名含「音乐/蓝牙/music/bluetooth/a2dp/bt/audio」筛选，
     * 选中后把 "包名/类名" 存进配置，供启动时自动拉起。
     */
    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    /** vc331 ②：状态栏位置三选项的回显/回退（isLoading 期间静默）。 */
    private fun selectStatusBarEdge(value: String) {
        val wasLoading = isLoading
        isLoading = true
        when (value) {
            "right" -> rbEdgeRight.isChecked = true
            "bottom" -> rbEdgeBottom.isChecked = true
            else -> rbEdgeLeft.isChecked = true
        }
        refreshRadioDrawables(rgStatusBarEdge)
        isLoading = wasLoading
    }

    /** vc331 ②：确认框文案用的中文名。 */
    private fun statusBarEdgeLabel(value: String): String = when (value) {
        "right" -> "靠右（右舵）"
        "bottom" -> "底部"
        else -> "靠左"
    }

    companion object {
        /**
         * vc331 ④：FE6 菜单解锁标志（**仅进程内静态，不写 SharedPreferences/文件**）。
         * 进程重启或 Activity 重建即复位，等价于「软件重新打开则隐藏」。
         */
        @Volatile
        internal var fe6MenuUnlocked: Boolean = false

        /** 连点窗口与次数（5 次 / 2 秒）。 */
        private const val VERSION_TAP_COUNT = 5
        private const val VERSION_TAP_WINDOW_MS = 2000L
    }
}
