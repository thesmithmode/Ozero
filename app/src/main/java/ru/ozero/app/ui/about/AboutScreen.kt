package ru.ozero.app.ui.about

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import ru.ozero.app.BuildConfig
import ru.ozero.app.R

@Composable
fun AboutScreen(appVersionName: String = BuildConfig.VERSION_NAME, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    SharedAboutScreen(
        title = stringResource(R.string.about_title),
        version = stringResource(R.string.about_version, appVersionName),
        channel = stringResource(R.string.about_telegram_channel),
        onBack = onBack,
        backDescription = stringResource(R.string.settings_back),
        openChannel = {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(TELEGRAM_URL))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        },
    )
}
