package li.gkd.app.data.appinfo

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import li.gkd.app.App
import li.gkd.app.app
import li.gkd.app.appScope
import li.gkd.app.data.AppInfo
import li.gkd.app.data.UserInfo
import li.gkd.app.data.toAppInfo
import li.gkd.app.data.toQuickAppInfo
import li.gkd.app.permission.PermissionStates
import li.gkd.app.priv.currentUserId
import li.gkd.app.priv.privilegeContextFlow
import li.gkd.app.util.LogUtils
import li.gkd.app.util.MutexState
import li.gkd.app.util.collator
import li.gkd.app.util.launchLogged
import li.gkd.app.util.mapState
import li.gkd.app.util.safeIcon
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

object AppInfoRepository {
    val userAppInfoMapFlow: StateFlow<Map<String, AppInfo>>
        field = MutableStateFlow(emptyMap())
    val otherUserMapFlow: StateFlow<Map<Int, UserInfo>>
        field = MutableStateFlow(emptyMap())
    val otherUserAppInfoMapFlow: StateFlow<Map<String, AppInfo>>
        field = MutableStateFlow(emptyMap())

    val appInfoMapFlow by lazy {
        combine(otherUserAppInfoMapFlow, userAppInfoMapFlow) { a, b -> a + b }
            .stateIn(appScope, SharingStarted.Eagerly, emptyMap())
    }

    // 图标不再随列表一次性加载，只保存 ApplicationInfo，哪个图标要显示才去加载并缓存
    @Volatile
    private var userApplicationInfoMap = emptyMap<String, ApplicationInfo>()

    @Volatile
    private var otherUserApplicationInfoMap = emptyMap<String, ApplicationInfo>()

    private val iconCache = ConcurrentHashMap<String, Drawable>()

    fun getCachedIcon(appId: String): Drawable? = iconCache[appId]

    suspend fun loadIcon(appId: String): Drawable? = withContext(Dispatchers.IO) {
        iconCache[appId]?.let { return@withContext it }
        val info = userApplicationInfoMap[appId]
            ?: otherUserApplicationInfoMap[appId]
            ?: return@withContext null
        val icon = try {
            info.safeIcon
        } catch (e: Exception) {
            LogUtils.d("loadIcon failed: $appId", e)
            null
        } ?: return@withContext null
        iconCache.putIfAbsent(appId, icon) ?: icon
    }

    // 系统应用的名称/隐藏判定较慢，首屏先用占位信息，后台补全；占位期间的包名记在这里
    @Volatile
    private var provisionalAppIds = emptySet<String>()

    @Volatile
    private var refreshGeneration = 0

    val systemAppInfoCacheFlow by lazy {
        appInfoMapFlow.mapState(appScope) { c ->
            c.filter { a -> a.value.isSystem }
        }
    }

    val systemAppsFlow by lazy { systemAppInfoCacheFlow.mapState(appScope) { c -> c.keys } }

    val visibleAppInfosFlow by lazy {
        appInfoMapFlow.mapState(appScope) { c ->
            c.values.filterNot { it.hidden }.sortedWith { a, b ->
                collator.compare(a.name, b.name)
            }
        }
    }

    private val willUpdateAppIds = MutableStateFlow(emptySet<String>())

    private fun dispatchAppUpdate(appId: String) = willUpdateAppIds.update { it + appId }

    val packageFlags = PackageManager.MATCH_UNINSTALLED_PACKAGES

    private val updateAppMutex = MutexState()
    val updating = updateAppMutex.state

    private fun updateOtherUserAppInfo(userAppInfoMap: Map<String, AppInfo>? = null) {
        val privilegeContext = privilegeContextFlow.value
        val actualUserAppInfoMap = userAppInfoMap ?: userAppInfoMapFlow.value
        if (privilegeContext == null || actualUserAppInfoMap.isEmpty()) {
            otherUserMapFlow.value = emptyMap()
            otherUserApplicationInfoMap = emptyMap()
            otherUserAppInfoMapFlow.value = emptyMap()
            return
        }
        val otherUsers = privilegeContext.getUsers()
            .filter { it.id != currentUserId }
            .sortedBy { it.id }
        val userPackageInfoMap = otherUsers.associate { user ->
            user.id to privilegeContext.getInstalledPackagesAsUser(
                packageFlags,
                user.id,
            ).filterNot { actualUserAppInfoMap.contains(it.packageName) }
        }
        val newApplicationInfoMap = HashMap<String, ApplicationInfo>()
        val newAppMap = HashMap<String, AppInfo>()
        userPackageInfoMap.forEach { (userId, pkgInfoList) ->
            pkgInfoList.forEach { pkgInfo ->
                if (!newAppMap.contains(pkgInfo.packageName)) {
                    newAppMap[pkgInfo.packageName] = pkgInfo.toAppInfo(userId)
                    pkgInfo.applicationInfo?.let {
                        newApplicationInfoMap[pkgInfo.packageName] = it
                    }
                }
            }
        }
        otherUserMapFlow.value = otherUsers.associateBy { it.id }
        otherUserApplicationInfoMap = newApplicationInfoMap
        otherUserAppInfoMapFlow.value = newAppMap
    }

    private suspend fun updatePartAppInfo(
        appIds: Set<String>,
    ) = updateAppMutex.withStateLock {
        willUpdateAppIds.update { it - appIds }
        val newAppMap = HashMap(userAppInfoMapFlow.value)
        val newApplicationInfoMap = HashMap(userApplicationInfoMap)
        val oldMapSize = newAppMap.size
        appIds.forEach { appId ->
            val info = app.getPkgInfo(appId)
            if (info != null) {
                newAppMap[appId] = info.toAppInfo()
            } else {
                newAppMap.remove(appId)
            }
            val applicationInfo = info?.applicationInfo
            if (applicationInfo != null) {
                newApplicationInfoMap[appId] = applicationInfo
            } else {
                newApplicationInfoMap.remove(appId)
            }
            // 应用更新后图标可能变了，丢掉缓存，下次显示时重新加载
            iconCache.remove(appId)
        }
        provisionalAppIds = provisionalAppIds - appIds
        updateOtherUserAppInfo(newAppMap)
        userApplicationInfoMap = newApplicationInfoMap
        userAppInfoMapFlow.value = newAppMap
        LogUtils.d(
            "updatePartAppInfo",
            "change=${appIds.map { (if (newAppMap.contains(it)) "+" else "-") + it }}",
            "size=${oldMapSize}->${newAppMap.size}"
        )
    }

    val appListAuthAbnormalFlow: StateFlow<Boolean>
        field = MutableStateFlow(false)

    suspend fun refresh() = withContext(Dispatchers.IO) {
        // 系统应用里还没补全信息的，锁释放后在后台继续算
        var pending = emptyList<PackageInfo>()
        var generation = 0
        updateAppMutex.withStateLock {
            generation = ++refreshGeneration
            val oldAppMap = userAppInfoMapFlow.value
            val oldProvisional = provisionalAppIds
            val newAppMap = HashMap<String, AppInfo>()
            val newApplicationInfoMap = HashMap<String, ApplicationInfo>()
            val pendingMap = LinkedHashMap<String, PackageInfo>()

            // 上次已补全且没更新过的直接复用，其余走轻量构造
            fun putQuick(pkgInfo: PackageInfo) {
                val id = pkgInfo.packageName
                val reused = oldAppMap[id]?.takeIf {
                    it.mtime == pkgInfo.lastUpdateTime && id !in oldProvisional
                }
                val appInfo = reused ?: pkgInfo.toQuickAppInfo()
                newAppMap[id] = appInfo
                pkgInfo.applicationInfo?.let { newApplicationInfoMap[id] = it }
                if (reused == null && appInfo.isSystem) {
                    pendingMap[id] = pkgInfo
                } else {
                    pendingMap.remove(id)
                }
            }

            // see #1169 DeadObjectException BadParcelableException
            val pkgList = app.packageManager.getInstalledPackages(packageFlags)
            pkgList.forEach(::putQuick)
            val mayAuthDenied = newAppMap.count { !it.value.isSystem } <= 4
            PermissionStates.queryPackages.updateAndGet()
            appListAuthAbnormalFlow.value =
                PermissionStates.queryPackages.value && mayAuthDenied
            if (!PermissionStates.queryPackages.value || mayAuthDenied) {
                LogUtils.d(
                    "updateAllAppInfo",
                    "mayAuthDenied=$mayAuthDenied, newAppMap.size=${newAppMap.size}"
                )
                val pkgList2 = privilegeContextFlow.value
                    ?.getInstalledPackagesAsUser(packageFlags, currentUserId)
                if (!pkgList2.isNullOrEmpty()) {
                    pkgList2.forEach(::putQuick)
                } else {
                    val visiblePkgList =
                        arrayOf(Intent.ACTION_MAIN, Intent.ACTION_VIEW)
                            .asSequence()
                            .flatMap { action ->
                                try {
                                    // DeadObjectException BadParcelableException
                                    app.packageManager.queryIntentActivities(
                                        Intent(action),
                                        PackageManager.MATCH_DISABLED_COMPONENTS
                                    )
                                } catch (_: Throwable) {
                                    emptyList()
                                }
                            }
                            .map { it.activityInfo.packageName }
                            .toSet()
                            .filter { !newAppMap.contains(it) }
                            .mapNotNull { app.getPkgInfo(it) }
                            .toList()
                    visiblePkgList.forEach { pkgInfo ->
                        newAppMap[pkgInfo.packageName] = pkgInfo.toAppInfo(hidden = false)
                        pkgInfo.applicationInfo?.let {
                            newApplicationInfoMap[pkgInfo.packageName] = it
                        }
                        pendingMap.remove(pkgInfo.packageName)
                    }
                }
            }
            updateOtherUserAppInfo(newAppMap)
            userApplicationInfoMap = newApplicationInfoMap
            provisionalAppIds = pendingMap.keys.toSet()
            userAppInfoMapFlow.value = newAppMap
            pending = pendingMap.values.toList()
            if (PermissionStates.queryPackages.value && mayAuthDenied && app.justStarted) {
                // 概率出现：即使有「读取应用列表权限」在刚启动时也只能获取到少量应用，延迟几秒再试一次
                appScope.launch {
                    delay(App.START_WAIT_TIME.milliseconds)
                    requestRefresh()
                }
            }
        }
        if (pending.isNotEmpty()) {
            val pendingSnapshot = pending
            val generationSnapshot = generation
            appScope.launchLogged(Dispatchers.IO) {
                completeSystemAppInfos(generationSnapshot, pendingSnapshot)
            }
        }
    }

    /**
     * 后台补全系统应用的名称与「是否隐藏」（含较慢的 checkHasActivity），分批发布，
     * 期间若又发起了新一轮 refresh 则放弃，由新一轮接手。
     */
    private suspend fun completeSystemAppInfos(generation: Int, pending: List<PackageInfo>) {
        for (chunk in pending.chunked(COMPLETE_CHUNK_SIZE)) {
            if (generation != refreshGeneration) return
            val completed = chunk.mapNotNull { pkgInfo ->
                try {
                    pkgInfo.toAppInfo()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogUtils.d("complete app info failed: ${pkgInfo.packageName}", e)
                    null
                }
            }
            updateAppMutex.withStateLock {
                if (generation != refreshGeneration) return@withStateLock
                userAppInfoMapFlow.update { current ->
                    HashMap(current).also { map ->
                        completed.forEach { info ->
                            val old = map[info.id]
                            if (old != null && old.mtime == info.mtime) {
                                map[info.id] = info
                            }
                        }
                    }
                }
                provisionalAppIds = provisionalAppIds - completed.map { it.id }.toSet()
            }
        }
    }

    private const val COMPLETE_CHUNK_SIZE = 40

    fun requestRefresh() {
        appScope.launchLogged(Dispatchers.IO) { refresh() }
    }

    fun initialize() {
        AppChangeMonitor.register(::dispatchAppUpdate)
        requestRefresh()
        appScope.launchLogged(Dispatchers.IO) {
            privilegeContextFlow.drop(1).collect {
                try {
                    updateAppMutex.withStateLock {
                        updateOtherUserAppInfo()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogUtils.d("update other user app info failed", e)
                }
            }
        }
        appScope.launchLogged(Dispatchers.IO) {
            willUpdateAppIds.debounce(3000.milliseconds)
                .filter { it.isNotEmpty() }
                .collect { appIds ->
                    try {
                        updatePartAppInfo(appIds)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LogUtils.d("update app info failed", e)
                    }
                }
        }
    }
}
