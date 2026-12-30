package eu.kanade.tachiyomi.extension.ru.remanga

import android.app.Application
import keiyoushi.utils.applicationContext

internal class ReaderInfo private constructor(val name: String, val version: String) {
    val label = "$name $version".trim()

    // Older dashboards only display the device model and the error message.
    fun deviceName(androidModel: () -> String): String {
        val model = if (name == "Suwayomi") "Сервер" else androidModel()
        return if (label.isEmpty()) model else "$label · $model"
    }

    companion object {
        fun current(): ReaderInfo {
            // Suwayomi bundles AndroidCompat in the server JAR. Its PackageManager is a stub.
            val host = Application::class.java.`package`
            return resolve(
                host?.implementationTitle,
                host?.specificationVersion ?: host?.implementationVersion,
                androidName = {
                    val app = applicationContext
                    if (app.packageName == "app.mihon") "Mihon" else app.packageManager.getApplicationLabel(app.applicationInfo).toString()
                },
                androidVersion = {
                    val app = applicationContext
                    app.packageManager.getPackageInfo(app.packageName, 0).versionName
                },
            )
        }

        internal fun resolve(
            title: String?,
            serverVersion: String?,
            androidName: () -> String?,
            androidVersion: () -> String?,
        ): ReaderInfo {
            if (title == "Suwayomi-Server") {
                return ReaderInfo("Suwayomi", serverVersion.clean().removePrefix("v"))
            }
            val name = runCatching(androidName).getOrNull().clean()
            val version = if (name.isEmpty()) "" else runCatching(androidVersion).getOrNull().clean()
            return ReaderInfo(name, version)
        }

        private fun String?.clean() = orEmpty().filterNot { it.isISOControl() || it == '<' || it == '>' }.trim().take(64)
    }
}
