package com.kadaliao.kaixinguo.cast

import android.os.Build
import java.util.Locale

/** Human-readable relay names without changing a receiver's stable ID or short code. */
internal object RelayDeviceNames {
    private val modelNames = mapOf(
        "22041211AC" to "Redmi K50",
        "22011211C" to "Redmi K50 Pro",
        "21121210C" to "Redmi K50 Gaming",
        "22081212C" to "Redmi K50 Ultra",
        "23013RK75C" to "Redmi K60",
        "22127RK46C" to "Redmi K60 Pro",
        "22122RK93C" to "Redmi K60E",
        "23078RKD5C" to "Redmi K60 Ultra",
        "23113RKC6C" to "Redmi K70",
        "23117RK66C" to "Redmi K70 Pro",
        "2311DRK48C" to "Redmi K70E",
        "2407FRK8EC" to "Redmi K70 Ultra",
        "24117RK2CC" to "REDMI K80",
        "24122RKC7C" to "REDMI K80 Pro",
        "24127RK2CC" to "REDMI K80 Pro ALSC",
        "25060RK16C" to "REDMI K80 Ultra",
        "2510DRK44C" to "REDMI K90",
        "25102RKBEC" to "REDMI K90 Pro Max",
        "25102RK69C" to "REDMI K90 Pro Max ALSC",
        "2604FRK1EC" to "REDMI K90 Max",
    )

    fun currentPhoneModel(): String {
        val buildModel = Build.MODEL.orEmpty().trim()
        val propertyModel = systemProperty("ro.product.model").ifBlank { buildModel }
        val mapped = readableModelName(buildModel) ?: readableModelName(propertyModel)
        val marketName = systemProperty("ro.product.marketname")
        // Retain a known special-edition identity even if the vendor property is generic.
        return when {
            mapped?.contains("ALSC", ignoreCase = true) == true -> mapped
            marketName.isNotBlank() -> marketName
            mapped != null -> mapped
            propertyModel.isNotBlank() -> propertyModel.removePrefix("Xiaomi ").trim()
            else -> "Android 手机"
        }
    }

    fun readableModelName(value: String): String? {
        val normalized = value.trim().uppercase(Locale.ROOT)
        val code = normalized.substringAfterLast(' ').trim()
        return modelNames[normalized] ?: modelNames[code]
    }

    fun discoveredDisplayName(
        label: String,
        manufacturer: String,
        model: String,
        isPhone: Boolean,
        serviceName: String,
    ): String {
        if (!isPhone) return label.trim().ifBlank { serviceName }
        val cleanLabel = label.trim()
        val genericLabels = setOf(
            "", "开心果 Android", "贝小果 Android", "贝小果 iOS", "贝小果 iOS 16.1",
            "iPhone/iPad", "Android 手机",
        )
        if (cleanLabel !in genericLabels) return cleanLabel
        return readableModelName(model)
            ?: model.trim().takeIf { it.isNotBlank() && it !in genericLabels }
            ?: cleanLabel.takeIf { it.isNotBlank() }
            ?: manufacturer.trim().takeIf { it.isNotBlank() }?.let { "$it 手机" }
            ?: "手机"
    }

    fun detail(
        displayName: String,
        manufacturer: String,
        model: String,
        shortCode: String,
        isPhone: Boolean,
    ): String {
        val code = shortCode.trim().takeIf { it.isNotEmpty() }?.let { "编号 $it" }
        if (isPhone) return code.orEmpty()
        return listOf(
            manufacturer.trim().takeIf { it.isNotEmpty() },
            model.trim().takeIf { it.isNotEmpty() && !it.equals(displayName, ignoreCase = true) },
            code,
        ).filterNotNull().joinToString(" · ")
    }

    private fun systemProperty(key: String): String = runCatching {
        val properties = Class.forName("android.os.SystemProperties")
        val get = properties.getDeclaredMethod("get", String::class.java, String::class.java)
        (get.invoke(null, key, "") as? String).orEmpty().trim()
    }.getOrDefault("")
}
