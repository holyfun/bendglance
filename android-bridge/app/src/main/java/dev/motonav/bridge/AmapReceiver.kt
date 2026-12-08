package dev.motonav.bridge
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class AmapReceiver(private val callback: (Int?, Map<String, Any?>, Map<String, String>) -> Unit) : BroadcastReceiver() {
    companion object { const val ACTION = "AUTONAVI_STANDARD_BROADCAST_SEND"
        private val seenTypes = mutableSetOf<Int?>() }
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val errors = mutableMapOf<String, String>()
        val fields = runCatching {
            val bundle = intent.extras
            bundle?.keySet()?.associateWith { key ->
                runCatching { bundle.get(key) }.getOrElse {
                    errors[key] = "${it.javaClass.simpleName}: ${it.message}"; null
                }
            } ?: emptyMap()
        }.getOrElse { errors["extras"] = "${it.javaClass.simpleName}: ${it.message}"; emptyMap() }
        val type = AmapFields.integer(fields["KEY_TYPE"])
        if (AmapMessages.shouldDeliver(type, BuildConfig.DEBUG)) {
            // One line per distinct KEY_TYPE: the only way to tell "Amap is not
            // broadcasting" from "Amap broadcasts a shape we do not parse" on a
            // device where the sender is a different Amap build (amapauto).
            if (seenTypes.add(type)) Log.i("MotoNavAmap", "AMAP type=$type keys=${fields.keys.take(14)}" +
                " errors=${errors.size}" + (if (errors.isEmpty()) "" else " ${errors.entries.take(3)}") +
                " state=${fields["EXTRA_STATE"]} details=${fields["EXTRA_STATUS_DETAILS"]}")
            callback(type, fields, errors)
        }
    }
}
