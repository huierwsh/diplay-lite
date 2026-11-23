package com.shilapi.diplay.lite

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * vc317L：车机自带「蓝牙音乐」拉起器（媒体走蓝牙方案的配套工具）。
 *
 * 背景（用户实测）：把 iPhone 媒体输出选成车机蓝牙后，A2DP 播放由车机自带的
 * 「蓝牙音乐」应用持有；该应用只要被打开过一次，即使随后切到 DiPlay 前台，音乐仍继续出声。
 * 于是本工具只做两件事：记住用户选的那个应用，在启动时把它拉起来一次。
 *
 * ⚠️ Android 4.2 没有公开的 A2DP sink API，DiPlay 拿不到蓝牙音频 PCM，也不需要拿——
 * 这条链路的数据面是 iPhone → 车机蓝牙协议栈，DiPlay 完全在链路外，只负责"不打断"。
 */
object BtMusicLauncher {

    /** 标签/包名命中任一关键词即视为候选（大小写不敏感）。 */
    private val KEYWORDS = listOf("音乐", "蓝牙", "music", "bluetooth", "a2dp", "bt", "audio")

    /** 排除自身，避免"拉起自己"。 */
    private val EXCLUDED = listOf("diplay")

    data class Candidate(val component: ComponentName, val label: String)

    /** 列出可能是"蓝牙音乐"的可启动应用，按标签排序。 */
    fun candidates(context: Context): List<Candidate> {
        val pm = context.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val infos = try {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(main, 0)
        } catch (error: Throwable) {
            LiteLog.log("btaudio", "列举可启动应用失败: ${error.javaClass.name}")
            return emptyList()
        }
        return infos.mapNotNull { info ->
            val pkg = info.activityInfo.packageName
            val cls = info.activityInfo.name
            if (EXCLUDED.any { pkg.contains(it, ignoreCase = true) }) return@mapNotNull null
            val label = try {
                info.loadLabel(pm).toString()
            } catch (_: Throwable) {
                pkg
            }
            val hay = (label + " " + pkg + " " + cls).lowercase()
            if (!KEYWORDS.any { hay.contains(it.lowercase()) }) return@mapNotNull null
            Candidate(ComponentName(pkg, cls), label)
        }.sortedBy { it.label }
    }

    /** "包名/类名" → ComponentName；空或格式不对返回 null。 */
    fun parse(flat: String): ComponentName? {
        if (flat.isBlank() || flat.indexOf('/') <= 0) return null
        val pkg = flat.substringBefore('/')
        val cls = flat.substringAfter('/')
        if (cls.isBlank()) return null
        return try {
            ComponentName(pkg, cls)
        } catch (_: Throwable) {
            null
        }
    }

    /** 所有可启动应用（**不过滤名字**）：用于手动指定"蓝牙音乐所在的那个应用"。 */
    fun launchableApps(context: Context): List<Candidate> {
        val pm = context.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val infos = try {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(main, 0)
        } catch (error: Throwable) {
            LiteLog.log("btaudio", "列举可启动应用失败: ${error.javaClass.name}")
            return emptyList()
        }
        return infos.mapNotNull { info ->
            val pkg = info.activityInfo.packageName
            if (pkg == context.packageName) return@mapNotNull null
            val label = try {
                info.loadLabel(pm).toString()
            } catch (_: Throwable) {
                pkg
            }
            Candidate(ComponentName(pkg, info.activityInfo.name), label)
        }.distinctBy { it.component.packageName }.sortedBy { it.label }
    }

    /** 某个应用里声明的页面（Activity）。 */
    data class Page(
        val component: ComponentName,
        val shortName: String,
        val exported: Boolean,
        val label: String,
    )

    /**
     * 列出某应用内声明的全部 Activity。
     *
     * 用途：车机自带的「蓝牙音乐」页若只是桌面启动器主 Activity 里的一个视图，就没有
     * 独立入口，任何 Intent 都进不去；若它是独立 Activity（哪怕未导出），这里就能看到名字。
     * 这一步是判断"能不能外部拉起"的唯一硬证据。
     */
    fun pagesOf(context: Context, pkg: String): List<Page> {
        val pm = context.packageManager
        val info = try {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, android.content.pm.PackageManager.GET_ACTIVITIES)
        } catch (error: Throwable) {
            LiteLog.log("btaudio", "读取 $pkg 页面清单失败: ${error.javaClass.name}")
            return emptyList()
        }
        return info.activities.orEmpty().map { activity ->
            Page(
                component = ComponentName(pkg, activity.name),
                shortName = activity.name.substringAfterLast('.'),
                exported = activity.exported,
                label = try {
                    activity.loadLabel(pm).toString()
                } catch (_: Throwable) {
                    activity.name.substringAfterLast('.')
                },
            )
        }.sortedBy { it.shortName }
    }

    fun flatten(component: ComponentName): String = component.packageName + "/" + component.className

    /**
     * 取「除了 DiPlay 之外、最近用过的那一个应用」——用于「记住上一个应用」。
     *
     * 用法：用户先手动打开车机自带的蓝牙音乐页（就是那张带音符图标的页），再切回 DiPlay
     * 点一下按钮；此刻 DiPlay 在最上面，被压在下面第一层的就是那个应用。
     *
     * API 17 上 getRunningTasks 可用（需 GET_TASKS 权限，属普通权限安装即授予）；
     * API 21+ 起系统对它做了限制（只返回本应用自己的任务），所以结果为空时返回 null，
     * 由调用方提示用户改用列表选择。不猜、不兜底——猜错拉起的只会是别的应用。
     */
    fun previousTaskComponent(context: Context): ComponentName? {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val tasks = try {
            @Suppress("DEPRECATION")
            am.getRunningTasks(5)
        } catch (error: Throwable) {
            LiteLog.log("btaudio", "读取任务栈失败: ${error.javaClass.name}: ${error.message}")
            return null
        } ?: return null
        val self = context.packageName
        for (task in tasks) {
            val top = task.topActivity ?: continue
            if (top.packageName == self) continue
            return top
        }
        LiteLog.log("btaudio", "读取任务栈未找到其它应用（系统限制或只开了一个任务）")
        return null
    }

    /** 已选应用的显示名（查不到就显示包名）。 */
    fun labelOf(context: Context, flat: String): String {
        val component = parse(flat) ?: return "未选择"
        val pm = context.packageManager
        return try {
            pm.getActivityInfo(component, 0).loadLabel(pm).toString()
        } catch (_: Throwable) {
            component.packageName
        }
    }

    /**
     * 拉起车机蓝牙音乐。**只认用户明确选定的那个组件**——不再"取候选第一个"兜底：
     * 实测那种兜底会拉起名字含 music/bt 的别的应用，用户看到的完全是另一个界面。
     * @return true = 已成功发出启动请求（不代表该应用真的开始播放）
     */
    fun launch(context: Context, tag: String): Boolean {
        val config = LiteConfig.load(context)
        val target = parse(config.btMusicComponent)
        if (target == null) {
            LiteLog.log(tag, "蓝牙音乐拉起跳过：未识别到蓝牙音乐页")
            return false
        }
        // 显式组件启动：不带 ACTION_MAIN/CATEGORY_LAUNCHER —— 车机自带的蓝牙音乐页
        // 往往没有独立的启动入口（只是系统应用里的一个页面），带 action 会被系统判为
        // ActivityNotFound。显式组件直接打开，成功率最高。
        val intent = Intent()
            .setComponent(target)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            LiteLog.log(
                tag,
                "蓝牙音乐拉起 ok component=${flatten(target)} label=${labelOf(context, flatten(target))}",
            )
            true
        } catch (error: Throwable) {
            LiteLog.log(
                tag,
                "蓝牙音乐拉起失败 component=${flatten(target)} error=${error.javaClass.name}: ${error.message}",
            )
            false
        }
    }
}
