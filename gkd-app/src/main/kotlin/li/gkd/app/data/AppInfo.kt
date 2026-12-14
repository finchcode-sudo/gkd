package li.gkd.app.data

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import kotlinx.serialization.Serializable
import li.gkd.app.app
import li.gkd.app.priv.currentUserId
import li.gkd.app.priv.toHidden
import li.gkd.app.util.AndroidTarget

@Serializable
data class AppInfo(
    val id: String,
    val name: String,
    val versionCode: Int,
    val versionName: String?,
    val isSystem: Boolean,
    val mtime: Long,
    val hidden: Boolean,
    val userId: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (other !is AppInfo) return false
        // name/hidden 会在后台补全后变化，必须参与比较，否则 StateFlow 认为没变化而不发布
        return id == other.id && mtime == other.mtime && userId == other.userId &&
            name == other.name && hidden == other.hidden
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + mtime.hashCode()
        result = 31 * result + userId
        return result
    }
}

val selfAppInfo by lazy {
    app.packageManager.getPackageInfo(app.packageName, 0).toAppInfo()
}

private val PackageInfo.compatVersionCode: Int
    get() = if (AndroidTarget.P) {
        longVersionCode.toInt()
    } else {
        @Suppress("DEPRECATION")
        versionCode
    }

val ApplicationInfo.isSystem: Boolean
    get() = flags and ApplicationInfo.FLAG_SYSTEM != 0 || flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0

private fun checkHasActivity(packageName: String): Boolean {
    return app.packageManager.getLaunchIntentForPackage(packageName) != null || app.packageManager.queryIntentActivities(
        Intent().setPackage(packageName),
        PackageManager.MATCH_DISABLED_COMPONENTS
    ).isNotEmpty() || try {
        app.packageManager.getPackageInfo(
            packageName,
            PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.GET_ACTIVITIES
        ).activities?.isNotEmpty() == true
    } catch (_: Throwable) {
        // #1195 packageManager.getPackageInfo android.os.DeadSystemRuntimeException
        true
    }
}

// all->433 isOverlay->354 checkAppHasActivity->271
fun PackageInfo.toAppInfo(
    userId: Int = currentUserId,
    hidden: Boolean? = null,
): AppInfo {
    val isSystem = applicationInfo?.isSystem ?: false
    return AppInfo(
        userId = userId,
        id = packageName,
        versionCode = compatVersionCode,
        versionName = versionName,
        mtime = lastUpdateTime,
        isSystem = isSystem,
        name = applicationInfo?.run { loadLabel(app.packageManager).toString() } ?: packageName,
        hidden = hidden ?: (isSystem && (toHidden.overlayTarget != null || !checkHasActivity(
            packageName
        ))),
    )
}

/**
 * 轻量构造，用于首屏快速出列表：非系统应用完整读取；
 * 系统应用跳过耗时的名称与「是否隐藏」判定，先以包名占位并隐藏，后台再用 [toAppInfo] 补全。
 */
fun PackageInfo.toQuickAppInfo(userId: Int = currentUserId): AppInfo {
    val isSystem = applicationInfo?.isSystem ?: false
    return if (isSystem) {
        AppInfo(
            userId = userId,
            id = packageName,
            versionCode = compatVersionCode,
            versionName = versionName,
            mtime = lastUpdateTime,
            isSystem = true,
            name = packageName,
            hidden = true,
        )
    } else {
        toAppInfo(userId, hidden = false)
    }
}
