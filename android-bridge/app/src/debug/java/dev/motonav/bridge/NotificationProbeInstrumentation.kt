package dev.motonav.bridge

import android.app.Activity
import android.app.Instrumentation
import android.app.Notification
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.RemoteViews

/** Debug-only self-instrumentation: native fixtures without another installed app or fake notifications. */
class NotificationProbeInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments);start() }
    override fun onStart() {
        val report=Bundle()
        try {
            val ctx=targetContext
            check(ctx.packageManager.getApplicationInfo(NotificationProbeCodec.PACKAGE,0).packageName==NotificationProbeCodec.PACKAGE)
            val source=Bitmap.createBitmap(2,2,Bitmap.Config.ARGB_8888)
            source.setPixels(intArrayOf(0xffff0000.toInt(),0xff00ff00.toInt(),0xff0000ff.toInt(),0xff334455.toInt()),0,2,0,0,2,2)
            val expected=IntArray(4);source.getPixels(expected,0,2,0,0,2,2)
            val rv=RemoteViews("android",android.R.layout.activity_list_item).apply {
                setTextViewText(android.R.id.text1,"Fixture 350m 未知道路")
                setImageViewBitmap(android.R.id.icon,source)
            }
            val extras=Bundle().apply { putLong("unknown.fixture",1791272302436L);putString("unicode","原始文本") }
            val public=Notification.Builder(ctx,"fixture_public").setSmallIcon(android.R.drawable.ic_dialog_map).setContentTitle("public fixture").build()
            val notification=Notification.Builder(ctx,"fixture").setSmallIcon(android.R.drawable.ic_dialog_map)
                .setContentTitle("fixture title").setCustomContentView(rv).addExtras(extras).setWhen(123456789L).setPublicVersion(public).build()
            var result: NotificationInspection?=null
            runOnMainSync { result=NotificationProbeInspector(ctx,"instrumentation_fixture").inspect(notification) }
            val captured=checkNotNull(result)
            check(captured.notification.getLong("when")==123456789L)
            check(captured.notification.getJSONObject("extras").getJSONObject("unknown.fixture").getLong("value")==1791272302436L)
            check(!captured.notification.isNull("publicVersion"))
            val original=checkNotNull(captured.remoteViews.entries.find { it.key.endsWith("private_content_original.json") })
            check(original.value.getString("status")=="ok")
            check(original.value.toString().contains("Fixture 350m 未知道路"))
            val bitmap=checkNotNull(captured.images.find { it.metadata.optString("source")=="originalBitmap" &&
                it.metadata.optString("label").startsWith("private_content_original") && it.metadata.optInt("width")==2 })
            val files=encodeProbeImages(captured.images,"instrumentation_fixture")
            val png=checkNotNull(files[bitmap.metadata.getString("file")])
            val decoded=checkNotNull(BitmapFactory.decodeByteArray(png,0,png.size))
            check(decoded.width==2 && decoded.height==2)
            val pixels=IntArray(4);decoded.getPixels(pixels,0,2,0,0,2,2)
            check(pixels.contentEquals(expected))
            check(bitmap.metadata.getString("pixelHash")==NotificationProbeCodec.pixelHash(2,2,expected))
            source.recycle();decoded.recycle()
            report.putString("stream","Native fixture PASS: custom RemoteViews text, raw extras/publicVersion, original bitmap PNG pixels/hash. No real notifications posted.\n")
            report.putBoolean("passed",true);finish(Activity.RESULT_OK,report)
        } catch(error: Throwable) {
            report.putString("stream","Native fixture FAIL: ${error.stackTraceToString()}\n")
            report.putBoolean("passed",false);finish(Activity.RESULT_CANCELED,report)
        }
    }
}
