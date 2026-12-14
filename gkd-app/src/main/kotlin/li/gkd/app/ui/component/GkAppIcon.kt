package li.gkd.app.ui.component

import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.accompanist.drawablepainter.rememberDrawablePainter
import li.gkd.app.data.appinfo.AppInfoRepository

@Composable
fun GkAppIcon(
    modifier: Modifier = Modifier,
    appId: String,
    size: Dp = 32.dp,
) {
    // 图标按需加载：滚动到哪个应用才加载哪个，已加载的走内存缓存
    val icon by produceState<Drawable?>(
        initialValue = AppInfoRepository.getCachedIcon(appId),
        key1 = appId,
    ) {
        if (value == null) {
            value = AppInfoRepository.loadIcon(appId)
        }
    }
    val iconModifier = modifier.size(size)
    val currentIcon = icon
    if (currentIcon != null) {
        Image(
            painter = rememberDrawablePainter(currentIcon),
            contentDescription = null,
            modifier = iconModifier
        )
    } else {
        GkIcon(
            imageVector = GkIcons.Android,
            modifier = iconModifier
        )
    }
}
