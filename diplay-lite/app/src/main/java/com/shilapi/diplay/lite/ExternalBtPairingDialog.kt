package com.shilapi.diplay.lite

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.shilapi.xcertplay.diag.AnchorLog
import com.shilapi.xcertplay.usbbt.DiscoveredDevice
import com.shilapi.xcertplay.usbbt.PairedDevice
import com.shilapi.xcertplay.usbbt.PairState
import com.shilapi.xcertplay.usbbt.UsbBtStandby

object ExternalBtPairingDialog {
    private const val REFRESH_MILLIS = 1_000L

    @Volatile
    private var activeUi: DialogUi? = null

    fun onHostBackgrounded() {
        activeUi?.stop("切后台")
    }

    fun onHostDestroyed() {
        activeUi?.stop("销毁")
    }

    fun show(activity: MainActivity) {
        activity.ensureUsbBtStandby()

        val contentView = activity.findViewById<View>(android.R.id.content)
        val landscape = if (contentView != null && contentView.width > 0 && contentView.height > 0) {
            contentView.width > contentView.height
        } else {
            activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        }
        val ui = DialogUi(activity, landscape)
        val dialog = AppDialog.Builder(activity)
            .setTitle("外置蓝牙配对")
            .setView(ui.root)
            .setNegativeButton("取消", null)
            .setPositiveButton("完成", null)
            .setOnDismissListener { ui.stop("关页") }
            .create()
        if (landscape) {
            dialog.maxHeightFraction = 0.9f
            dialog.buttonHeightDp = 36
            dialog.renderButtons()
        }
        ui.attach(dialog)
        dialog.show()
        ui.start()

        if (landscape) ui.correctColumnHeightAfterLayout()
        LiteLog.log(
            "ui",
            "外置蓝牙配对窗已打开（${if (landscape) "横屏双列" else "竖屏单列"}，" +
                "窗口 ${contentView?.width}x${contentView?.height}）",
        )
    }

    @SuppressLint("SetTextI18n")
    private class DialogUi(
        private val activity: MainActivity,
        private val landscape: Boolean,
    ) {
        val root: View
        private val handler = Handler(Looper.getMainLooper())
        private var dialog: AppDialog? = null
        private var running = false
        private var lastSignature = ""

        private var dongleName: String = LiteConfig.load(activity).usbBtDongleName
        private var settingsExpanded = false

        private val tick = object : Runnable {
            override fun run() {
                if (!running) return
                refresh()
                handler.postDelayed(this, REFRESH_MILLIS)
            }
        }

        init {
            root = if (landscape) buildLandscapeShell() else LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
        }

        private lateinit var leftColumn: LinearLayout
        private lateinit var rightColumn: LinearLayout
        private var leftScroll: ColumnScrollView? = null
        private var rightScroll: ColumnScrollView? = null
        private lateinit var leftScrollHint: TextView
        private lateinit var rightScrollHint: TextView

        private var columnHeight = 0

        private fun buildLandscapeShell(): View {
            leftColumn = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            rightColumn = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

            val hostContent = activity.findViewById<View>(android.R.id.content)
            val windowH = hostContent?.height?.takeIf { it > 0 }
                ?: activity.resources.displayMetrics.heightPixels
            columnHeight = (windowH - dp(190)).coerceAtLeast(dp(160))
            val leftPair = scrollColumn(leftColumn)
            leftScroll = leftPair.first; leftScrollHint = leftPair.second
            val rightPair = scrollColumn(rightColumn)
            rightScroll = rightPair.first; rightScrollHint = rightPair.second
            val rightWrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(rightPair.first, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, columnHeight))
                addView(rightPair.second, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            val leftWrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(leftPair.first, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, columnHeight))
                addView(leftPair.second, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            return LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(leftWrap, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.04f))
                addView(View(activity).apply { setBackgroundColor(Ui.LINE) },
                    LinearLayout.LayoutParams(1, LinearLayout.LayoutParams.MATCH_PARENT).apply {
                        leftMargin = dp(11)
                    })
                addView(rightWrap, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(11)
                })
            }
        }

        private fun scrollColumn(content: View): Pair<ColumnScrollView, TextView> {
            val hint = TextView(activity).apply {
                text = "▼ 还能滑"
                textSize = 11f
                setTextColor(Ui.SUB)
                gravity = Gravity.CENTER
                visibility = View.GONE
            }
            val scroll = ColumnScrollView(activity).apply {
                addView(content)
                isFillViewport = false

                onViewportChanged = { updateScrollHints() }
                onScrollChangedListener = { updateScrollHint(this, hint) }
            }
            return scroll to hint
        }

        private fun updateScrollHint(s: ScrollView, hint: TextView) {

            if (s.height <= 0) return
            val child = s.getChildAt(0) ?: return
            if (child.height <= 0) return
            val canScroll = child.height > s.height
            val atBottom = child.height - s.height - s.scrollY < dp(4)
            val want = if (canScroll && !atBottom) View.VISIBLE else View.GONE
            if (hint.visibility != want) hint.visibility = want
        }

        private fun updateScrollHints() {
            leftScroll?.let { if (::leftScrollHint.isInitialized) updateScrollHint(it, leftScrollHint) }
            rightScroll?.let { if (::rightScrollHint.isInitialized) updateScrollHint(it, rightScrollHint) }
        }

        fun correctColumnHeightAfterLayout() {
            val observer = root.viewTreeObserver
            if (!observer.isAlive) return
            observer.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    val vto = root.viewTreeObserver
                    if (vto.isAlive) vto.removeOnGlobalLayoutListener(this)
                    clampColumnsToViewport()
                }
            })
        }

        private fun clampColumnsToViewport() {
            val viewport = dialog?.contentViewportHeight() ?: 0
            if (viewport <= 0 || root.height <= 0) return
            val overflow = root.height - viewport
            if (overflow <= 0) return
            val target = (columnHeight - overflow).coerceAtLeast(dp(120))
            if (target >= columnHeight) return
            columnHeight = target
            leftScroll?.let { v ->
                (v.layoutParams as? LinearLayout.LayoutParams)?.height = target
                v.requestLayout()
            }
            rightScroll?.let { v ->
                (v.layoutParams as? LinearLayout.LayoutParams)?.height = target
                v.requestLayout()
            }
            updateScrollHints()
            LiteLog.log("ui", "外置蓝牙配对窗列高校正：$overflow px → ${target}px（视口 ${viewport}px）")
        }

        fun attach(d: AppDialog) {
            dialog = d
        }

        fun start() {
            running = true
            activeUi = this

            openWindow(if (UsbBtStandby.pairState == PairState.PAIRED) "换机重配" else "进页")
            refresh()
            handler.postDelayed(tick, REFRESH_MILLIS)
        }

        fun stop(source: String) {
            if (!running) return
            running = false
            handler.removeCallbacks(tick)
            UsbBtStandby.exitPairingMode()
            LiteLog.log("anchor", AnchorLog.mark("pair-window-close") + " src=$source")
            if (activeUi === this) activeUi = null
            dialog = null
        }

        private fun openWindow(source: String) {
            UsbBtStandby.enterPairingMode()
            LiteLog.log("anchor", AnchorLog.mark("pair-window-open") + " src=$source")
        }

        private fun renewWindowIfNeeded() {
            if (!running) return
            if (UsbBtStandby.pairingRemainingMillis() <= 0) openWindow("续窗（配对页保持）")
        }

        private fun refresh() = refresh(force = false)

        private fun refresh(force: Boolean) {
            val state = UsbBtStandby.pairState

            renewWindowIfNeeded()
            val paired = UsbBtStandby.pairedDevices()
            val discovered = UsbBtStandby.discoveredDevices()
            val address = UsbBtStandby.dongleAddress()
            val info = UsbBtStandby.dongleInfo()
            val pairTarget = UsbBtStandby.pairTarget
            val signature = buildString {
                append(state).append('|')
                append(paired.size).append('|')
                paired.forEach { append(it.address).append(',') }
                append('|').append(discovered.size).append('|')
                discovered.forEach { append(it.address).append(',').append(it.name).append(';') }
                append('|').append(address).append('|').append(info)
                append('|').append(pairTarget)
                append('|').append(dongleName)
                append('|').append(settingsExpanded)
                append('|').append(UsbBtStandby.isRunning)
                append(LiteConfig.usbBtKeepStandbyOf(activity))
            }
            if (!force && signature == lastSignature) return
            lastSignature = signature

            val pairedKeys = paired.map { it.address.replace(":", "") }.toSet()
            if (landscape) {
                leftColumn.removeAllViews()
                buildLeftColumn(leftColumn, state, address, info)
                rightColumn.removeAllViews()
                buildRightColumn(rightColumn, paired, discovered, pairedKeys, pairTarget)

                rightScroll?.post { updateScrollHints() }
                leftScroll?.post { updateScrollHints() }
            } else {
                val column = root as LinearLayout
                column.removeAllViews()
                column.addView(nameRow(state))
                buildPairedSection(column, paired)
                buildDiscoveredSection(column, discovered, pairedKeys, pairTarget)
                buildSettingsGroup(column, address, info, collapsible = true)
            }
        }

        private fun buildLeftColumn(column: LinearLayout, state: PairState, address: String?, info: String?) {
            column.addView(nameRow(state))
            column.addView(sectionTitle("外置蓝牙设置", null))
            column.addView(chipInfoBlock(address, info))

            column.addView(powerModeRow())
        }

        private fun buildRightColumn(
            column: LinearLayout,
            paired: List<PairedDevice>,
            discovered: List<DiscoveredDevice>,
            pairedKeys: Set<String>,
            pairTarget: String?,
        ) {
            buildPairedSection(column, paired)
            buildDiscoveredSection(column, discovered, pairedKeys, pairTarget)
        }

        private fun nameRow(state: PairState): View =
            LinearLayout(activity).apply {

                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = nameBoxBackground()
                isClickable = true
                setOnClickListener { showRenameDialog() }
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(iconBox())
                    addView(
                        TextView(activity).apply {
                            text = dongleName
                            setTextColor(Ui.TEXT)
                            textSize = 15f
                            setTypeface(typeface, Typeface.BOLD)
                            maxLines = 1

                            ellipsize = android.text.TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            leftMargin = dp(11)
                        },
                    )
                    addView(chip(state))
                })

                addView(TextView(activity).apply {

                    text = "USB 蓝牙适配器 · 同一时间只服务一台设备 · 点击本框可改名"
                    setTextColor(Ui.SUB)
                    textSize = 11f
                    setPadding(0, dp(4), 0, 0)
                })
            }

        private fun nameBoxBackground(): StateListDrawable {
            val normal = GradientDrawable().apply {
                setColor(0xB81E2C4A.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Ui.LINE)
            }
            val pressed = GradientDrawable().apply {
                setColor(0xD82A3A5C.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Ui.ACCENT)
            }
            return StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), pressed)
                addState(intArrayOf(), normal)
            }
        }

        private fun showRenameDialog() {
            val input = Ui.lineInput(activity, "蓝牙名称（≤248 字节）")
            val edit = input.tag as EditText
            edit.setText(dongleName)
            AppDialog.Builder(activity)
                .setTitle("修改蓝牙名称")
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存") { _, _ ->
                    val name = edit.text.toString().trim()
                    when {
                        name.isEmpty() -> toast("名称不能为空，未修改")
                        name.toByteArray(Charsets.UTF_8).size > LiteConfig.MAX_USB_BT_NAME_BYTES ->
                            toast("名称超长（>${LiteConfig.MAX_USB_BT_NAME_BYTES} 字节），未修改")
                        else -> {
                            dongleName = name
                            activity.applyUsbBtDongleName(name)
                            toast("已改名「$name」，广播重启生效")
                            refresh(force = true)
                        }
                    }
                }
                .show()
        }

        private fun buildPairedSection(column: LinearLayout, devices: List<PairedDevice>) {
            column.addView(sectionTitle("已配对设备", "${devices.size} 台"))
            if (devices.isEmpty()) {
                column.addView(emptyBox("无已配对设备，请配对"))
            } else {
                devices.forEachIndexed { index, dev ->
                    if (index > 0) column.addView(divider())
                    column.addView(pairedRow(dev))
                }
            }
        }

        private fun pairedRow(dev: PairedDevice): View {
            val displayName = dev.name ?: "未知设备"

            val poweredOff = LiteConfig.usbBtPowerModeOf(activity) == LiteConfig.USB_BT_MODE_OFF
            return LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
                addView(TextView(activity).apply {
                    text = displayName.firstOrNull()?.toString() ?: "?"
                    setTextColor(0xFFCFE0FF.toInt())
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(0xE61E2C4A.toInt())
                        setStroke(dp(1), Ui.LINE)
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                })
                addView(
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(TextView(activity).apply {
                            text = displayName
                            setTextColor(Ui.TEXT)
                            textSize = 13.5f
                            setTypeface(typeface, Typeface.BOLD)
                            maxLines = 1
                        })
                        addView(TextView(activity).apply {
                            text = if (poweredOff) {
                                "已配对 · 不可连接（外置蓝牙已关闭）"
                            } else {
                                "已配对 · 可连接　${dev.address}"
                            }
                            setTextColor(if (poweredOff) Ui.SUB else 0xFF8FF0AE.toInt())
                            textSize = 11f
                            setPadding(0, dp(2), 0, 0)
                        })
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        leftMargin = dp(10)
                    },
                )
                addView(TextView(activity).apply {
                    text = "清除配对"
                    setTextColor(Ui.SUB)
                    textSize = 11f
                    gravity = Gravity.CENTER
                    setPadding(dp(10), 0, dp(10), 0)
                    background = GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        cornerRadius = dp(6).toFloat()
                        setStroke(dp(1), Ui.BORDER)
                    }
                    setOnClickListener {
                        UsbBtStandby.clearPairing()
                        LiteLog.log("ui", "外置蓝牙：已清除配对（link key 删除，回到未配对）")
                        refresh(force = true)
                    }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)))
            }
        }

        private fun buildDiscoveredSection(
            column: LinearLayout,
            devices: List<DiscoveredDevice>,
            pairedKeys: Set<String>,
            pairTarget: String?,
        ) {

            val scanning = UsbBtStandby.isRunning &&
                (LiteConfig.usbBtPowerModeOf(activity) == LiteConfig.USB_BT_MODE_DISCOVERABLE ||
                    devices.isNotEmpty())
            column.addView(
                sectionTitle(
                    if (scanning) "已发现设备（点击配对）" else "已发现设备（已停止扫描）",
                    "${devices.size} 台",
                ),
            )
            if (devices.isEmpty()) {
                column.addView(
                    emptyBox(
                        when {
                            LiteConfig.usbBtPowerModeOf(activity) == LiteConfig.USB_BT_MODE_OFF ->
                                "外置蓝牙已关闭，开启后可配对"
                            !scanning ->
                                "当前档位不可被发现，已停止扫描；需要时切到「可被发现」"
                            else ->
                                "未发现附近设备，请开启 iPhone 蓝牙并配对"
                        },
                    ),
                )
                return
            }
            devices.forEachIndexed { index, dev ->
                if (index > 0) column.addView(divider())
                column.addView(discoveredRow(dev, pairedKeys, pairTarget))
            }
        }

        private fun discoveredRow(dev: DiscoveredDevice, pairedKeys: Set<String>, pairTarget: String?): View {
            val key = dev.address.replace(":", "")
            val pairingThis = pairTarget?.equals(key, ignoreCase = true) == true
            val alreadyPaired = pairedKeys.any { it.equals(key, ignoreCase = true) }
            val displayName = dev.name ?: "未知设备"
            val meta = buildString {
                append(dev.address)
                dev.rssi?.let { append(" · ").append(it).append("dBm") }
            }
            return LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
                addView(
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(TextView(activity).apply {
                            text = displayName
                            setTextColor(Ui.TEXT)
                            textSize = 13.5f
                            setTypeface(typeface, Typeface.BOLD)
                            maxLines = 1
                        })
                        addView(TextView(activity).apply {
                            text = meta
                            setTextColor(Ui.SUB)
                            textSize = 11f
                            typeface = Typeface.MONOSPACE
                            setPadding(0, dp(2), 0, 0)
                        })
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                addView(pill(
                    text = when {
                        pairingThis -> "配对中"
                        alreadyPaired -> "已配对"
                        else -> "可配对"
                    },
                    kind = when {
                        pairingThis -> 2
                        alreadyPaired -> 0
                        else -> 1
                    },
                ))
                if (!pairingThis && !alreadyPaired) {
                    setOnClickListener {

                        LiteLog.log("anchor", AnchorLog.mark("pair-begin"))
                        val ok = UsbBtStandby.startPairing(dev.address)
                        LiteLog.log("ui", "外置蓝牙：点击已发现设备发起配对 addr=${dev.address} ok=$ok")
                        toast(if (ok) "已发起配对：$displayName" else "当前不可发起配对（需开着可被发现）")
                        refresh(force = true)
                    }
                }
            }
        }

        private fun buildSettingsGroup(
            column: LinearLayout,
            address: String?,
            info: String?,
            collapsible: Boolean,
        ) {
            column.addView(sectionTitle(
                "外置蓝牙设置",
                if (collapsible) (if (settingsExpanded) "▾ 收起" else "▸ 展开") else null,
            ).apply {
                if (collapsible) {
                    setOnClickListener {
                        settingsExpanded = !settingsExpanded
                        refresh(force = true)
                    }
                }
            })
            if (collapsible && !settingsExpanded) return
            column.addView(chipInfoBlock(address, info))

            column.addView(powerModeRow())
        }

        private fun powerModeRow(): View {
            val mode = LiteConfig.usbBtPowerModeOf(activity)
            val modes = intArrayOf(
                LiteConfig.USB_BT_MODE_DISCOVERABLE,
                LiteConfig.USB_BT_MODE_CONNECTABLE,
                LiteConfig.USB_BT_MODE_OFF,
            )
            val labels = arrayOf("可被发现", "仅可连接", "关闭")
            return LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(9), 0, dp(2))
                addView(TextView(activity).apply {
                    text = "外置蓝牙档位"
                    setTextColor(Ui.TEXT)
                    textSize = 13f
                })
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(7), 0, 0)
                    for (index in modes.indices) {
                        val target = modes[index]
                        addView(TextView(activity).apply {
                            text = labels[index]
                            textSize = 13f
                            gravity = Gravity.CENTER
                            setTextColor(if (mode == target) Ui.TEXT else Ui.SUB)
                            setPadding(dp(14), dp(7), dp(14), dp(7))
                            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                                rightMargin = if (index == modes.lastIndex) 0 else dp(6)
                            }
                            background = GradientDrawable().apply {
                                cornerRadius = dp(6).toFloat()
                                setStroke(dp(1), if (mode == target) Ui.TEXT else Ui.SUB)
                                if (mode == target) setColor(0x2252C86C)
                            }
                            setOnClickListener { switchPowerMode(target) }
                        })
                    }
                })
                addView(TextView(activity).apply {
                    text = when (mode) {
                        LiteConfig.USB_BT_MODE_DISCOVERABLE ->
                            "iPhone 蓝牙搜索列表可见，可被发现并配对。"
                        LiteConfig.USB_BT_MODE_CONNECTABLE ->
                            "不可被搜索；已配对 iPhone 仍可从手机蓝牙设置里主动连上。"
                        else ->
                            "已释放 dongle，不广播也不回连；需要时再选上面的档位。"
                    }
                    setTextColor(Ui.SUB)
                    textSize = 11f
                    setLineSpacing(0f, 1.4f)
                    setPadding(0, dp(3), 0, 0)
                })
            }
        }

        private fun switchPowerMode(target: Int) {
            val previousMode = LiteConfig.usbBtPowerModeOf(activity)
            if (previousMode == target) return
            when (target) {
                LiteConfig.USB_BT_MODE_OFF -> {
                    LiteConfig.setUsbBtPowerMode(activity, LiteConfig.USB_BT_MODE_OFF)
                    activity.stopExternalBt()
                    LiteLog.log("anchor", AnchorLog.mark("gate-off"))
                    toast("已关闭外置蓝牙")
                }
                LiteConfig.USB_BT_MODE_CONNECTABLE -> {
                    if (UsbBtStandby.isRunning && !UsbBtStandby.setDiscoverable(false)) {
                        toast("当前连接使用中，断开后再关闭可被发现")
                        return
                    }
                    LiteConfig.setUsbBtPowerMode(activity, LiteConfig.USB_BT_MODE_CONNECTABLE)
                    LiteLog.log("anchor", AnchorLog.mark("gate-off"))
                    LiteLog.log(
                        "usbbt",
                        "gate-off 实际状态：Write_Scan_Enable=0x02（inquiry scan 关 / page scan 开，不可被搜索但可回连）",
                    )
                    if (previousMode == LiteConfig.USB_BT_MODE_OFF) {
                        activity.ensureUsbBtStandby()
                    }
                }
                LiteConfig.USB_BT_MODE_DISCOVERABLE -> {
                    if (UsbBtStandby.isRunning && !UsbBtStandby.setDiscoverable(true)) {
                        toast("当前连接使用中，断开后再开启可被发现")
                        return
                    }
                    LiteConfig.setUsbBtPowerMode(activity, LiteConfig.USB_BT_MODE_DISCOVERABLE)
                    LiteLog.log("anchor", AnchorLog.mark("gate-on"))
                    LiteLog.log(
                        "usbbt",
                        "gate-on 实际状态：Write_Scan_Enable=0x03（inquiry scan 开 / page scan 开，可被搜索）",
                    )
                    if (!UsbBtStandby.isRunning) {
                        activity.ensureUsbBtStandby()
                    }
                    if (UsbBtStandby.pairState == PairState.UNPAIRED) {
                        UsbBtStandby.enterPairingMode()
                        LiteLog.log("anchor", AnchorLog.mark("pair-window-open"))
                    }
                }
            }
            LiteLog.log("ui", "外置蓝牙档位 → $target")
            refresh(force = true)
        }

        private fun chipInfoBlock(address: String?, info: String?): View =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, dp(2))
                addView(TextView(activity).apply {
                    text = "芯片/固件信息"
                    setTextColor(Ui.TEXT)
                    textSize = 13f
                })
                addView(TextView(activity).apply {
                    text = "${info ?: "读取中…"} · BD_ADDR ${address ?: "读取中…"}"
                    setTextColor(Ui.SUB)
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setPadding(0, dp(3), 0, 0)
                })
            }

        private fun settingRow(
            name: String,
            hint: String,
            recommendOn: Boolean,
            checked: Boolean,
            onChange: (Boolean) -> Boolean,
        ): View = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(9), 0, dp(2))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(activity).apply {
                    text = name
                    setTextColor(Ui.TEXT)
                    textSize = 13f
                })
                addView(TextView(activity).apply {
                    text = if (recommendOn) "建议开" else "建议关"
                    textSize = 9.5f
                    setTextColor(if (recommendOn) 0xFF52C86C.toInt() else 0xFF7E93B3.toInt())
                    gravity = Gravity.CENTER
                    setPadding(dp(5), 0, dp(5), 0)
                    background = GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        cornerRadius = dp(4).toFloat()
                        setStroke(dp(1), if (recommendOn) 0x6652C86C else 0x667E93B3)
                    }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(16)).apply {
                    leftMargin = dp(6)
                })
                addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
                addView(ToggleView(activity).apply {
                    setCheckedSilent(checked)
                    onCheckedChange = { v ->
                        if (onChange(v)) {
                            LiteLog.log("ui", "外置蓝牙设置：$name → ${if (v) "开" else "关"}")
                            refresh(force = true)
                        } else {

                            setCheckedSilent(!v)
                            LiteLog.log("ui", "外置蓝牙设置：$name 切换被拒绝（控制器占用中），已弹回")
                        }
                    }
                })
            })
            addView(TextView(activity).apply {
                text = hint
                setTextColor(Ui.SUB)
                textSize = 11f
                setLineSpacing(0f, 1.4f)
                setPadding(0, dp(3), 0, 0)
            })
        }

        private fun sectionTitle(title: String, trailing: String?): View =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                setPadding(0, dp(13), 0, dp(3))
                addView(TextView(activity).apply {
                    text = title
                    setTextColor(Ui.SUB)
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                if (trailing != null) {
                    addView(TextView(activity).apply {
                        text = trailing
                        setTextColor(0xFF7F91AB.toInt())
                        textSize = 10f
                    })
                }
            }

        private fun emptyBox(text: String): View = TextView(activity).apply {
            this.text = text
            setTextColor(0xFF7F91AB.toInt())
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(15), dp(8), dp(15))
            background = GradientDrawable().apply {
                setColor(0x380C111B)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), 0xE62A384B.toInt(), dp(4).toFloat(), dp(3).toFloat())
            }
        }

        private fun divider(): View = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
            setBackgroundColor(Ui.LINE)
        }

        private fun pill(text: String, kind: Int): View {
            val (bg, border, fg) = when (kind) {
                0 -> Triple(0x1F34C759, 0x5C34C759, 0xFF8FF0AE.toInt())
                1 -> Triple(0x21A6C8FF, 0x52A6C8FF, 0xFFCFE0FF.toInt())
                else -> Triple(0x2478869C, 0x5778869C, 0xFFA9B6C8.toInt())
            }
            return TextView(activity).apply {
                this.text = text
                setTextColor(fg)
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(999).toFloat()
                    setStroke(dp(1), border)
                }
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(24))
            }
        }

        private fun chip(state: PairState): View {
            val (kind, text) = when (state) {
                PairState.PAIRED -> 0 to "已配对"
                PairState.PAIRING -> 1 to "配对中"
                PairState.UNPAIRED -> 2 to "待配对"
            }
            return pill(text, kind)
        }

        private fun iconBox(): View {
            val box = dp(34)
            val glyph = dp(15)
            val bmp = Bitmap.createBitmap(glyph, glyph, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val scale = glyph / 24f
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Ui.ACCENT
                style = Paint.Style.STROKE
                strokeWidth = 1.9f * scale
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val path = Path().apply {

                moveTo(7f * scale, 7f * scale)
                lineTo(17f * scale, 17f * scale)
                lineTo(12f * scale, 21f * scale)
                lineTo(12f * scale, 3f * scale)
                lineTo(17f * scale, 7f * scale)
                lineTo(7f * scale, 17f * scale)
            }
            canvas.drawPath(path, paint)
            return ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(box, box)
                setImageDrawable(BitmapDrawable(activity.resources, bmp))
                background = GradientDrawable().apply {
                    setColor(0x1AA6C8FF)
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), 0x38A6C8FF)
                }
            }
        }

        private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

        private fun toast(message: String) {
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        }
    }
}

private class ColumnScrollView(context: Context) : ScrollView(context) {

    var onViewportChanged: (() -> Unit)? = null

    var onScrollChangedListener: (() -> Unit)? = null

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val content = getChildAt(0)
                if (content != null && content.height > height) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        onScrollChangedListener?.invoke()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val notify = onViewportChanged ?: return

        post { notify() }
    }
}
