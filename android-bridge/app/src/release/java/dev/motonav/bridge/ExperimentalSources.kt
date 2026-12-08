package dev.motonav.bridge
import android.content.Context

/** No experimental action, collector, adapter, or UI in Release. */
object ExperimentalSources {
    fun configureBle(ble:BleClient){}
    fun sourceChanged(){}
    fun sourceName(action: String?): String? = null
    fun isAction(action: String?): Boolean = false
    fun create(context: Context, action: String?, token: SourceToken,
        activeOwner: () -> SourceToken?, commit: (SourceToken, () -> Unit) -> Boolean,
        onChanged: () -> Unit): NormalizedSource? = null
}
