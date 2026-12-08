package dev.motonav.bridge

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File

/** Debug tap of existing delivery, AFTER the unchanged M1 callback. No publisher/write access. */
object MobileLayoutRuntime {
    const val TAG="MotoNavMobileM2a"
    @Volatile var latestStatus="M2a 等待 Mobile M1 source"; private set
    private var currentToken:SourceToken?=null
    fun config(context:Context)=MobileLayoutConfig(areaThreshold=context.getSharedPreferences("mobile-m2a",Context.MODE_PRIVATE)
        .getString("areaThreshold",null)?.toDoubleOrNull()?.takeIf {it.isFinite() && it>0 && it<1} ?: .35)
    fun setThreshold(context:Context,value:Double) {
        require(value.isFinite() && value>0 && value<1)
        context.getSharedPreferences("mobile-m2a",Context.MODE_PRIVATE).edit().putString("areaThreshold",value.toString()).apply()
    }
    fun subscribe(context:Context,token:SourceToken,activeOwner:()->SourceToken?,callback:(JSONObject)->Unit):()->Unit {
        val handler=Handler(Looper.getMainLooper())
        val log=MobileLayoutLog(File(context.filesDir,"amap-mobile-m2a"),sink={line ->
            val chunks=line.chunked(2800)
            chunks.forEachIndexed { i,part->Log.d(TAG,"${i+1}/${chunks.size} $part") }
        })
        MobileEv1Evidence.shared.attachM2(token,log)
        currentToken=token;latestStatus="M2a source=${token.generation} · 等待新树"
        val observer=MobileLayoutObserver(token,activeOwner,{CaptureTime(System.currentTimeMillis(),SystemClock.elapsedRealtime())},
            {config(context)},             {row ->
                log.record(row)
                // P3: the producer cannot re-evaluate the tree on the capture
                // worker, so the verdict is mirrored where it can read it.
                LargeCardLayoutEvidence.record(token,row)
                if(currentToken==token && (row.optString("kind")=="lifecycle" || activeOwner()==token))
                    latestStatus="candidate=${if(row.isNull("largeGuidancePanelLayoutCandidate")) "unavailable" else row.getBoolean("largeGuidancePanelLayoutCandidate")}\n" +
                        "${row.optString("reason")} · visualContentVisible=UNKNOWN\n" +
                        "generation=${token.generation} · observation=${row.optString("observationId")}\n" +
                        "area=${row.optJSONObject("features")?.opt("topWideVisualAreaRatio")}\n" +
                        "日志丢失=${log.health.dropped} / 异常=${log.health.failures}"
            }, {delay,block->val job=Runnable(block);handler.postDelayed(job,delay);{handler.removeCallbacks(job)}})
        val unsubscribe=AmapAccessibilityProbeService.subscribeMobile {tree ->
            MobileLayoutDelivery.forward(tree,callback,observer::observe,
                {failure -> log.failure(failure);Log.e(TAG,"Debug observer failure; M1 delivery completed",failure)})
        }
        return {
            observer.close();unsubscribe();log.close()
            if(currentToken==token)currentToken=null
        }
    }
}
