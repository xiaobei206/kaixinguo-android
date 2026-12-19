package com.kadaliao.kaixinguo.cast

import android.content.Context
import android.os.Build
import java.util.Locale

/** Human-readable relay names shared across Android phones, tablets, Android TV, and future iOS 15 peers. */
internal object RelayDeviceNames {
    private val modelNames = mapOf(
        // Redmi K50 - K90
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
        // Apple iOS 15+ hardware identifiers (for future beixiaoguo iOS interoperability)
        "IPHONE11,2" to "iPhone XS",
        "IPHONE11,4" to "iPhone XS Max",
        "IPHONE11,6" to "iPhone XS Max",
        "IPHONE11,8" to "iPhone XR",
        "IPHONE12,1" to "iPhone 11",
        "IPHONE12,3" to "iPhone 11 Pro",
        "IPHONE12,5" to "iPhone 11 Pro Max",
        "IPHONE12,8" to "iPhone SE (2nd)",
        "IPHONE13,1" to "iPhone 12 mini",
        "IPHONE13,2" to "iPhone 12",
        "IPHONE13,3" to "iPhone 12 Pro",
        "IPHONE13,4" to "iPhone 12 Pro Max",
        "IPHONE14,2" to "iPhone 13 Pro",
        "IPHONE14,3" to "iPhone 13 Pro Max",
        "IPHONE14,4" to "iPhone 13 mini",
        "IPHONE14,5" to "iPhone 13",
        "IPHONE14,6" to "iPhone SE (3rd)",
        "IPHONE14,7" to "iPhone 14",
        "IPHONE14,8" to "iPhone 14 Plus",
        "IPHONE15,2" to "iPhone 14 Pro",
        "IPHONE15,3" to "iPhone 14 Pro Max",
        "IPHONE15,4" to "iPhone 15",
        "IPHONE15,5" to "iPhone 15 Plus",
        "IPHONE16,1" to "iPhone 15 Pro",
        "IPHONE16,2" to "iPhone 15 Pro Max",
        "IPHONE17,1" to "iPhone 16 Pro",
        "IPHONE17,2" to "iPhone 16 Pro Max",
        "IPHONE17,3" to "iPhone 16",
        "IPHONE17,4" to "iPhone 16 Plus",
        "IPHONE17,5" to "iPhone 16e",
        "IPHONE18,1" to "iPhone 17 Pro",
        "IPHONE18,2" to "iPhone 17 Pro Max",
        "IPHONE18,3" to "iPhone 17",
        "IPHONE18,4" to "iPhone Air",
        "IPHONE18,5" to "iPhone 17e",
    )

    fun currentPhoneModel(): String {
        val buildModel = Build.MODEL.orEmpty().trim()
        val propertyModel = systemProperty("ro.product.model").ifBlank { buildModel }
        val mapped = readableModelName(buildModel) ?: readableModelName(propertyModel)
        val marketName = firstNonBlankProperty(
            "ro.product.marketname",
            "ro.product.odm.marketname",
            "ro.product.vendor.marketname",
            "ro.config.marketing_name",
            "ro.vendor.oplus.market.name",
            "ro.oppo.market.name",
            "ro.vivo.market.name",
        )
        return when {
            mapped?.contains("ALSC", ignoreCase = true) == true -> mapped
            marketName.isNotBlank() -> marketName
            mapped != null -> mapped
            propertyModel.isNotBlank() -> propertyModel.removePrefix("Xiaomi ").trim()
            else -> "Android 手机"
        }
    }

    fun currentDeviceType(context: Context): String {
        val sw = runCatching { context.resources.configuration.smallestScreenWidthDp }.getOrDefault(0)
        return if (sw >= 600) "tablet" else "phone"
    }

    fun deviceKindLabel(deviceType: String): String = when (deviceType.lowercase(Locale.ROOT)) {
        "tv" -> "电视"
        "tablet" -> "平板"
        else -> "手机"
    }

    fun inferAppNameFromService(serviceName: String, deviceType: String): String {
        val clean = serviceName.trim()
        return when {
            clean.startsWith("kaixinguo-", ignoreCase = true) -> "开心果"
            clean.startsWith("beixiaoguo-", ignoreCase = true) -> "贝小果"
            clean.startsWith("hongguotv-", ignoreCase = true) || deviceType == "tv" -> "红果 TV Next"
            else -> ""
        }
    }

    fun formatPositionMs(positionMs: Long): String {
        val totalSeconds = (positionMs.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun readableModelName(value: String): String? {
        val normalized = value.trim().uppercase(Locale.ROOT)
        if (normalized.isEmpty()) return null
        val code = normalized.substringAfterLast(' ').trim()
        return modelNames[normalized] ?: modelNames[code]
    }

    private fun friendlyPhoneServiceName(serviceName: String): String {
        val clean = serviceName.trim()
        if (clean.isBlank()) return "手机"
        return when {
            clean.startsWith("kaixinguo-", ignoreCase = true) -> {
                val suffix = clean.substringAfter('-', "").trim()
                if (suffix.isNotEmpty()) "开心果 ($suffix)" else "开心果"
            }
            clean.startsWith("beixiaoguo-", ignoreCase = true) -> {
                val suffix = clean.substringAfter('-', "").trim()
                if (suffix.isNotEmpty()) "贝小果 ($suffix)" else "贝小果"
            }
            else -> clean
        }
    }

    fun discoveredDisplayName(
        label: String,
        manufacturer: String,
        model: String,
        isPhone: Boolean,
        serviceName: String,
    ): String {
        if (!isPhone) {
            val cleanLabel = label.trim()
            if (cleanLabel.isNotBlank()) return cleanLabel
            val cleanModel = readableModelName(model) ?: model.trim()
            if (cleanModel.isNotBlank()) {
                val cleanMfr = manufacturer.trim()
                return if (cleanMfr.isNotBlank() && !cleanModel.startsWith(cleanMfr, ignoreCase = true)) {
                    "$cleanMfr $cleanModel"
                } else {
                    cleanModel
                }
            }
            return serviceName
        }
        val cleanLabel = label.trim()
        val genericLabels = setOf(
            "", "开心果 android", "贝小果 android", "贝小果 ios", "贝小果 ios 15", "贝小果 ios 16.1",
            "iphone/ipad", "iphone", "ipad", "android 手机", "手机", "phone", "android phone",
        )
        if (cleanLabel.lowercase(Locale.ROOT) !in genericLabels) {
            return readableModelName(cleanLabel) ?: cleanLabel
        }
        return readableModelName(model)
            ?: model.trim().takeIf { it.isNotBlank() && it.lowercase(Locale.ROOT) !in genericLabels }
            ?: manufacturer.trim().takeIf { it.isNotBlank() && it.lowercase(Locale.ROOT) !in genericLabels }
                ?.let { "$it 手机" }
            ?: friendlyPhoneServiceName(serviceName)
    }

    fun detail(
        displayName: String,
        manufacturer: String,
        model: String,
        shortCode: String,
        isPhone: Boolean,
        host: String = "",
        appName: String = "",
    ): String {
        val code = shortCode.trim().takeIf { it.isNotEmpty() }?.let { "编号 $it" }
        val cleanHost = host.trim().takeIf { it.isNotEmpty() }
        val cleanApp = appName.trim().takeIf {
            it.isNotEmpty() && !displayName.startsWith(it, ignoreCase = true)
        }
        if (isPhone) {
            return listOfNotNull(cleanApp, code ?: cleanHost).joinToString(" · ")
        }
        return listOfNotNull(
            cleanApp,
            manufacturer.trim().takeIf { it.isNotEmpty() && !displayName.contains(it, ignoreCase = true) },
            model.trim().takeIf { it.isNotEmpty() && !displayName.contains(it, ignoreCase = true) },
            code,
            if (code == null) cleanHost else null,
        ).joinToString(" · ")
    }

    private fun firstNonBlankProperty(vararg keys: String): String {
        for (key in keys) {
            val value = systemProperty(key)
            if (value.isNotBlank()) return value
        }
        return ""
    }

    private fun systemProperty(key: String): String = runCatching {
        val properties = Class.forName("android.os.SystemProperties")
        val get = properties.getDeclaredMethod("get", String::class.java, String::class.java)
        (get.invoke(null, key, "") as? String).orEmpty().trim()
    }.getOrDefault("")
}
