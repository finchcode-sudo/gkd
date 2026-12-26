package li.gkd.app.feature.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import li.gkd.app.appScope
import li.gkd.app.data.ComplexSnapshot
import li.gkd.app.data.NodeInfo
import li.gkd.app.data.snapshot.SnapshotRepository
import li.gkd.app.ui.share.BaseViewModel
import li.gkd.app.ui.share.launchUi
import li.gkd.app.util.AiRuleGenerator
import li.gkd.app.util.LogUtils
import li.gkd.app.util.ToastUtils
import org.json.JSONArray
import org.json.JSONObject
import li.gkd.app.util.keepNullJson
import li.gkd.app.util.launchLogged

fun NodeInfo.toSelectedComponent(): AiSelectedComponent = AiSelectedComponent(
    text = attr.text,
    desc = attr.desc,
    vid = attr.vid ?: attr.id?.substringAfterLast('/', attr.id),
    name = attr.name,
    bounds = "${attr.left},${attr.top},${attr.right},${attr.bottom}",
    clickable = attr.clickable,
    longClickable = attr.longClickable,
)

class AiSnapshotPickerVm : BaseViewModel() {

    private val snapshotMutable = MutableStateFlow<ComplexSnapshot?>(null)
    val snapshot: StateFlow<ComplexSnapshot?> = snapshotMutable

    fun loadSnapshot(snapshotId: Long) {
        if (snapshotMutable.value?.id == snapshotId) return
        scope.launchUi {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    keepNullJson.decodeFromString<ComplexSnapshot>(
                        SnapshotRepository.snapshotFile(snapshotId).readText()
                    )
                }.onFailure { e ->
                    // 快照文件缺失/损坏时静默失败会让选择页变成空白，这里留一条日志
                    LogUtils.d("加载快照失败: $snapshotId", e)
                }.getOrNull()
            }
            snapshotMutable.value = loaded
        }
    }

    fun screenshotFile(snapshotId: Long) = SnapshotRepository.screenshotFile(snapshotId)

    /**
     * 对话生成：记录选中的组件列表到会话，跳转会话页输入要求
     */
    fun startConversation(
        snapshotId: Long,
        appId: String,
        nodes: List<NodeInfo>,
        point: Pair<Int, Int>? = null,
    ) {
        scope.launchUi {
            AiRuleLauncher.ensureConversation(snapshotId, appId)
            AiConversationStore.setSelectedComponents(
                snapshotId,
                nodes.map { it.toSelectedComponent() },
            )
            if (point != null) {
                AiConversationStore.appendMessage(
                    snapshotId = snapshotId,
                    message = AiMessage(
                        role = "user",
                        content = pointHint(point),
                        time = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    /**
     * 有坐标时不调用 AI：触发条件取所选组件，点击位置用标的绝对坐标，直接在本地生成并入库。
     * AI 只能读到节点文字、看不到截图，对节点树里没有的弹窗按钮写不出可靠规则。
     */
    fun generateLocal(snapshotId: Long, appId: String, selected: NodeInfo, marked: Pair<Int, Int>?) {
        val snap = snapshotMutable.value
        val nodes = snap?.nodes.orEmpty()
        // 标记处有特征唯一的可点击控件时直接点控件；画出来的按钮没有节点，才按坐标点
        val target = marked?.let { clickableAt(nodes, it, snap?.screenWidth, snap?.screenHeight) }
        val node = target ?: selected
        val point = if (target != null) null else marked
        scope.launchUi {
            AiRuleLauncher.ensureConversation(snapshotId, appId)
            AiConversationStore.setSelectedComponents(snapshotId, listOf(node.toSelectedComponent()))
            AiConversationStore.appendMessage(
                snapshotId = snapshotId,
                message = AiMessage(
                    role = "user",
                    content = if (point != null) {
                        "按坐标 (${point.first}, ${point.second}) 在本地生成规则，不调用 AI。"
                    } else {
                        "按所选组件在本地生成规则，不调用 AI。"
                    },
                    time = System.currentTimeMillis(),
                ),
            )
            // 具体的按钮/文字可以在任意页面反复触发；大容器一直存在，放开限制会乱点
            val specific = isSpecific(node, snap?.screenWidth, snap?.screenHeight) && isUnique(nodes, node)
            val ruleText = buildLocalRule(appId, snap?.appInfo?.name, snap?.activityId, node, point, specific)
            val ok = AiRuleGenerator.acceptLocalRule(
                snapshotId = snapshotId,
                ruleText = ruleText,
                note = if (point != null) {
                    "触发条件：${selectorOf(node)}；点击位置：屏幕坐标 (${point.first}, ${point.second})。"
                } else {
                    "触发条件并点击：${selectorOf(node)}。"
                },
            )
            ToastUtils.toast(
                when {
                    !ok -> "规则无效，未加入"
                    specific -> "规则已生成并加入本地规则"
                    else -> "按钮特征不够明确，每次进页面只点一次"
                },
            )
        }
    }

    /** 倒计时按钮的文字会变（跳过 3 → 跳过 2），只匹配「跳过」 */
    private fun isCountdown(text: String?) = text != null && "跳过" in text && text.any { it.isDigit() }

    /** 组合 id、描述、文字，单一特征容易误点 */
    private fun selectorOf(node: NodeInfo): String {
        val a = node.attr
        // vid 只在 id 以应用自己的包名开头时才有；系统控件（如 android:id/button2）要用完整 id，
        // 否则 [vid="button2"] 永远匹配不上
        val vid = a.vid
        val fullId = a.id
        val text = a.text
        val desc = a.desc
        val parts = mutableListOf<String>()
        if (!vid.isNullOrEmpty()) {
            parts += "[vid=\"${escapeSelector(vid)}\"]"
        } else if (!fullId.isNullOrEmpty()) {
            parts += "[id=\"${escapeSelector(fullId)}\"]"
        }
        if (!desc.isNullOrEmpty() && !isCountdown(desc)) parts += "[desc=\"${escapeSelector(desc)}\"]"
        if (isCountdown(text) || isCountdown(desc)) {
            parts += if (isCountdown(text)) "[text*=\"跳过\"]" else "[desc*=\"跳过\"]"
        } else if (!text.isNullOrEmpty()) {
            parts += "[text=\"${escapeSelector(text)}\"]"
        }
        if (parts.isEmpty()) {
            parts += "[name=\"${escapeSelector(a.name.orEmpty())}\"]" +
                "[left=${a.left}][top=${a.top}][right=${a.right}][bottom=${a.bottom}]"
        }
        if (a.clickable) parts += "[clickable=true]"
        return parts.joinToString("") + "[visibleToUser=true]"
    }

    /** 页面上没有第二个能匹配同一选择器特征的可见组件 */
    private fun isUnique(nodes: List<NodeInfo>, node: NodeInfo): Boolean {
        val a = node.attr
        return nodes.count { other ->
            val b = other.attr
            b.visibleToUser &&
                (!a.clickable || b.clickable) &&
                (a.vid.isNullOrEmpty() || b.vid == a.vid) &&
                (!a.vid.isNullOrEmpty() || a.id.isNullOrEmpty() || b.id == a.id) &&
                (a.desc.isNullOrEmpty() || isCountdown(a.desc) || b.desc == a.desc) &&
                when {
                    isCountdown(a.text) -> b.text?.contains("跳过") == true
                    isCountdown(a.desc) -> b.desc?.contains("跳过") == true
                    else -> a.text.isNullOrEmpty() || b.text == a.text
                }
        } == 1
    }

    /** 坐标处最小的可点击控件；太大、没特征或有重复的不算 */
    private fun clickableAt(
        nodes: List<NodeInfo>,
        point: Pair<Int, Int>,
        screenWidth: Int?,
        screenHeight: Int?,
    ): NodeInfo? {
        val (x, y) = point
        val hit = nodes.filter {
            val a = it.attr
            a.clickable && a.visibleToUser && x >= a.left && x < a.right && y >= a.top && y < a.bottom
        }.minByOrNull { it.attr.width.toLong() * it.attr.height }
        return hit?.takeIf { isSpecific(it, screenWidth, screenHeight) && isUnique(nodes, it) }
    }

    private fun escapeSelector(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

    /** 面积不超过屏幕四分之一，且有 id、文字或描述 */
    private fun isSpecific(node: NodeInfo, screenWidth: Int?, screenHeight: Int?): Boolean {
        val a = node.attr
        if (screenWidth == null || screenHeight == null) return false
        if (a.width.toLong() * a.height * 4 > screenWidth.toLong() * screenHeight) return false
        return listOf(a.vid, a.id, a.text, a.desc).any { !it.isNullOrEmpty() }
    }

    private fun buildLocalRule(
        appId: String,
        appName: String?,
        activityId: String?,
        node: NodeInfo,
        point: Pair<Int, Int>?,
        specific: Boolean,
    ): String {
        val rule = JSONObject()
            .put("key", 0)
            .put("matches", selectorOf(node))
        if (point != null) {
            rule.put("action", "clickCenter")
                .put(
                    "position",
                    JSONObject().put("x", point.first.toString()).put("y", point.second.toString()),
                )
        }
        val group = JSONObject()
            .put("key", 0)
            .put("name", if (point != null) "点击坐标" else "点击组件")
            .put(
                "desc",
                if (point != null) "点击屏幕坐标 (${point.first}, ${point.second})" else "点击所选组件",
            )
            .put("rules", JSONArray().put(rule))
        val splash = activityId != null &&
            listOf("splash", "welcome").any { activityId.substringAfterLast('.').contains(it, ignoreCase = true) }
        if (splash) {
            // 开屏广告：每次启动应用只点一次，10 秒内没出现就不再匹配
            group.put("actionMaximum", 1).put("resetMatch", "app").put("matchTime", 10000)
                .put("activityIds", JSONArray().put(activityId))
        } else if (specific) {
            // 组件还在就每 3 秒再点一次
            group.put("actionCd", 3000)
        } else {
            group.put("actionMaximum", 1).put("resetMatch", "activity")
            if (!activityId.isNullOrEmpty()) {
                group.put("activityIds", JSONArray().put(activityId))
            }
        }
        return JSONObject()
            .put("id", appId)
            .put("name", appName ?: appId)
            .put("groups", JSONArray().put(group))
            .toString(2)
    }

    /** 用户在截图上标出的点击位置，写给 AI 的说明 */
    private fun pointHint(point: Pair<Int, Int>): String =
        "我要点击的位置是屏幕坐标 (${point.first}, ${point.second})。" +
            "那里是画出来的按钮，没有独立的无障碍节点，请用 action 为 clickCenter，" +
            "position 写 {\"x\": \"${point.first}\", \"y\": \"${point.second}\"}，" +
            "matches 只用来判断弹窗已出现。" +
            "注意：节点树里可能还保留着被弹窗盖住的底层页面（比如首页），" +
            "不要拿它们当 matches 或点击目标；desc 按我在截图上看到的按钮来写。"

    /**
     * 直接生成：记录选中组件列表并后台生成规则。
     * 会话创建、组件写入、消息追加、发起生成必须按序完成，否则生成时可能读不到选中组件。
     */
    fun generateDirect(
        snapshotId: Long,
        appId: String,
        nodes: List<NodeInfo>,
        point: Pair<Int, Int>? = null,
    ) {
        appScope.launchLogged {
            AiRuleLauncher.ensureConversation(snapshotId, appId)
            AiConversationStore.setSelectedComponents(
                snapshotId,
                nodes.map { it.toSelectedComponent() },
            )
            AiConversationStore.appendMessage(
                snapshotId = snapshotId,
                message = AiMessage(
                    role = "user",
                    content = "请针对我选中的组件生成规则。" +
                        (point?.let { "\n" + pointHint(it) } ?: ""),
                    time = System.currentTimeMillis(),
                ),
            )
            AiRuleGenerator.startConversationRule(snapshotId, notifyUser = true)
        }
    }
}
