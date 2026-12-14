package com.imagevault.data

import android.content.Context
import com.imagevault.compress.QualityMetric

class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("imagevault", Context.MODE_PRIVATE)

    var consented: Boolean
        get() = sp.getBoolean("consented", false)
        set(value) {
            sp.edit().putBoolean("consented", value).apply()
        }

    var paused: Boolean
        get() = sp.getBoolean("paused", false)
        set(value) {
            sp.edit().putBoolean("paused", value).apply()
        }

    var unmeteredOnly: Boolean
        get() = sp.getBoolean("unmeteredOnly", false)
        set(value) {
            sp.edit().putBoolean("unmeteredOnly", value).apply()
        }

    /** One-time migration: images skipped under the old rules (screenshots, small files) get backed up now. */
    var skippedReset: Boolean
        get() = sp.getBoolean("skippedReset", false)
        set(value) {
            sp.edit().putBoolean("skippedReset", value).apply()
        }

    /** Device token issued by the Worker. */
    var token: String?
        get() = sp.getString("token", null)
        set(value) {
            sp.edit().putString("token", value).apply()
        }

    var metric: QualityMetric
        get() = runCatching { QualityMetric.valueOf(sp.getString("metric", "SSIM") ?: "SSIM") }
            .getOrDefault(QualityMetric.SSIM)
        set(value) {
            sp.edit().putString("metric", value.name).apply()
        }

    fun threshold(metric: QualityMetric): Double =
        sp.getFloat("threshold_${metric.name}", metric.defaultThreshold.toFloat()).toDouble()

    fun setThreshold(metric: QualityMetric, value: Double) {
        sp.edit().putFloat("threshold_${metric.name}", value.toFloat()).apply()
    }

    /** Wipes everything, including the token. */
    fun wipe() {
        sp.edit().clear().commit()
    }
}
