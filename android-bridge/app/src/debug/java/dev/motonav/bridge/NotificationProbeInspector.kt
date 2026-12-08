package dev.motonav.bridge

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import android.text.Spanned
import android.util.Base64
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

data class ProbeBitmap(val metadata: JSONObject, val bitmap: Bitmap)
data class NotificationInspection(val notification: JSONObject, val remoteViews: Map<String,JSONObject>,
    val images: List<ProbeBitmap>, val imageViewCount: Int, val errors: List<String>)

/** Main-thread detached View inspection. Never clicks, sends intents or attaches a window.
 * Generated templates and rasterized drawables are labelled, not called raw maneuver bitmaps. */
@Suppress("DEPRECATION")
class NotificationProbeInspector(private val context: Context, private val eventId: String) {
    private val images=mutableListOf<ProbeBitmap>()
    private val trees=linkedMapOf<String,JSONObject>()
    private val errors=mutableListOf<String>()
    private var imageViews=0
    private var copiedPixels=0L
    fun inspect(notification: Notification): NotificationInspection {
        val raw=readNotification(notification,"private",0)
        return NotificationInspection(raw,trees,images,imageViews,errors.toList())
    }
    private fun readNotification(n: Notification,scope: String,depth: Int): JSONObject {
        val raw=JSONObject().put("category",n.category ?: JSONObject.NULL).put("flags",n.flags)
            .put("visibility",n.visibility).put("when",n.`when`).put("channelId",n.channelId ?: JSONObject.NULL)
            .put("tickerText",n.tickerText?.toString() ?: JSONObject.NULL).put("number",n.number)
            .put("priority",n.priority).put("iconLevel",n.iconLevel).put("extras",bundle(n.extras,0))
            .put("smallIcon",n.smallIcon?.let { icon(it,"${scope}_smallIcon",n.iconLevel) } ?: JSONObject.NULL)
            .put("largeIcon",n.getLargeIcon()?.let { icon(it,"${scope}_largeIcon") } ?: JSONObject.NULL)
            .put("legacyLargeIcon",n.largeIcon?.let { bitmap(it,"${scope}_legacyLargeIcon","originalBitmap") } ?: JSONObject.NULL)
        raw.put("actions",JSONArray().apply {
            n.actions?.forEachIndexed { index,action -> put(JSONObject().put("title",action.title?.toString() ?: JSONObject.NULL)
                .put("icon",action.getIcon()?.let { icon(it,"${scope}_action_$index") } ?: JSONObject.NULL)
                .put("extras",bundle(action.extras,0)).put("intentDescription",action.actionIntent?.toString() ?: JSONObject.NULL)
                .put("creatorPackage",action.actionIntent?.creatorPackage ?: JSONObject.NULL)) }
        })
        val direct=linkedMapOf("content" to n.contentView,"big" to n.bigContentView,"headsUp" to n.headsUpContentView)
        val paths=JSONArray()
        direct.forEach { (kind,rv) -> paths.put(remote(rv,"${scope}_${kind}_original","original")) }
        try {
            val builder=Notification.Builder.recoverBuilder(context,n)
            listOf("content" to { builder.createContentView() },"big" to { builder.createBigContentView() },
                "headsUp" to { builder.createHeadsUpContentView() }).forEach { (kind,create) ->
                try { paths.put(remote(create(),"${scope}_${kind}_recovered","recoverBuilder")) }
                catch (e: Exception) { paths.put(JSONObject().put("name","${scope}_${kind}_recovered").put("status","error").put("error",error(e))) }
            }
        } catch (e: Exception) { raw.put("recoverBuilderError",error(e)) }
        raw.put("remoteViews",paths)
        raw.put("publicVersion",if (n.publicVersion==null) JSONObject.NULL else if (depth>=2)
            JSONObject().put("unavailableReason","public_version_depth_limit") else readNotification(n.publicVersion,"public${depth+1}",depth+1))
        return raw
    }
    private fun bundle(value: Bundle?,depth: Int): JSONObject {
        if (value==null) return JSONObject()
        if (depth>32) return JSONObject().put("__read_error__","bundle_depth_limit")
        val result=JSONObject()
        try { value.keySet().sorted().forEach { key ->
            try { result.put(key,typed(value.get(key),depth+1)) }
            catch (e: Exception) { result.put(key,JSONObject().put("type","unreadable").put("unavailableReason",error(e))) }
        } } catch (e: Exception) { result.put("__read_error__",error(e)) }
        return result
    }
    private fun typed(value: Any?,depth: Int): JSONObject = NotificationProbeCodec.typed(value,{ item,d -> when(item) {
        is Bundle -> JSONObject().put("value",bundle(item,d+1))
        is Bitmap -> JSONObject().put("value",bitmap(item,"extra_${images.size}","originalBitmap"))
        is Icon -> JSONObject().put("value",icon(item,"extra_icon_${images.size}"))
        is Spanned -> JSONObject().put("value",item.toString()).put("spans",JSONArray().apply {
            item.getSpans(0,item.length,Any::class.java).forEach { span -> put(JSONObject().put("type",span.javaClass.name)
                .put("start",item.getSpanStart(span)).put("end",item.getSpanEnd(span)).put("flags",item.getSpanFlags(span))) }
        })
        is SparseArray<*> -> JSONObject().put("value",JSONArray().apply {
            for(i in 0 until item.size()) put(JSONObject().put("key",item.keyAt(i)).put("value",typed(item.valueAt(i),d+1)))
        })
        is Parcelable -> opaque(item)
        else -> null
    } },depth)
    private fun opaque(value: Parcelable): JSONObject {
        val raw=JSONObject().put("stringValue",value.toString()).put("representation","opaqueParcelable")
        val parcel=Parcel.obtain()
        try {
            value.writeToParcel(parcel,0)
            raw.put("parcelSize",parcel.dataSize())
            if (parcel.dataSize()>2_000_000) raw.put("unavailableReason","parcel_size_over_2MB")
            else raw.put("parcelBase64",Base64.encodeToString(parcel.marshall(),Base64.NO_WRAP))
        } catch (e: Exception) { raw.put("unavailableReason",error(e)) }
        finally { parcel.recycle() }
        return raw
    }
    private fun icon(value: Icon,label: String,level: Int?=null): JSONObject {
        val raw=JSONObject().put("className",value.javaClass.name).put("stringValue",value.toString())
        if (Build.VERSION.SDK_INT<28) return raw.put("unavailableReason","Icon.type_public_API_requires_28")
        raw.put("type",value.type)
        if (value.type==Icon.TYPE_RESOURCE) {
            raw.put("resourcePackage",value.resPackage).put("resourceId",value.resId)
            try { raw.put("resourceName",context.createPackageContext(value.resPackage,0).resources.getResourceName(value.resId)) }
            catch (e: Exception) { raw.put("resourceNameError",e.toString()) }
        }
        if (value.type==Icon.TYPE_URI || value.type==Icon.TYPE_URI_ADAPTIVE_BITMAP) return raw
            .put("uri",value.uri.toString()).put("unavailableReason","URI_icon_not_loaded_automatically")
        try {
            val loaded=value.loadDrawable(context)
            if(loaded==null) raw.put("drawable",JSONObject.NULL).put("unavailableReason","Icon.loadDrawable_returned_null")
            else { level?.let { loaded.level=it };raw.put("drawable",drawable(loaded,label)) }
        }
        catch (e: Exception) { raw.put("unavailableReason",error(e)) }
        return raw
    }
    private fun bitmap(value: Bitmap,label: String,source: String): JSONObject {
        val meta=JSONObject().put("width",value.width).put("height",value.height).put("config",value.config?.name ?: JSONObject.NULL)
            .put("hasAlpha",value.hasAlpha()).put("density",value.density).put("source",source)
        val pixels=value.width.toLong()*value.height
        if (pixels>2_000_000 || copiedPixels+pixels>2_000_000) return meta.put("status","not_exported").put("pixelHash",JSONObject.NULL)
            .put("unavailableReason","record_pixel_copy_budget_2MP")
        try {
            val copy=checkNotNull(value.copy(Bitmap.Config.ARGB_8888,false))
            copiedPixels+=pixels
            meta.put("assetId",images.size).put("label",label).put("status","pending_export")
            images.add(ProbeBitmap(meta,copy))
        } catch (e: Exception) { meta.put("status","error").put("unavailableReason",error(e)) }
        return meta
    }
    private fun drawable(value: Drawable,label: String): JSONObject {
        val raw=JSONObject().put("className",value.javaClass.name).put("intrinsicWidth",value.intrinsicWidth)
            .put("intrinsicHeight",value.intrinsicHeight).put("alpha",value.alpha).put("level",value.level)
            .put("state",JSONArray(value.state.toList())).put("colorFilter",value.colorFilter?.toString() ?: JSONObject.NULL)
        if (value is BitmapDrawable) raw.put("bitmap",bitmap(value.bitmap,label,"originalBitmap"))
        val width=value.intrinsicWidth.coerceAtLeast(1);val height=value.intrinsicHeight.coerceAtLeast(1)
        if (width.toLong()*height>2_000_000 || copiedPixels+width.toLong()*height>2_000_000) return raw.put("rasterError","pixel_budget")
        // Hardware BitmapDrawable pixels are copied above; a software Canvas
        // cannot draw its original hardware buffer. Do not call that a missing image.
        if(value is BitmapDrawable && value.bitmap.config==Bitmap.Config.HARDWARE)
            return raw.put("rasterUnavailableReason","hardware_bitmap_original_copy_exported_separately")
        val old=Rect(value.bounds)
        try {
            val raster=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
            try { value.setBounds(0,0,width,height);value.draw(Canvas(raster));raw.put("rasterized",bitmap(raster,"${label}_rendered","rasterizedDrawable")) }
            finally { raster.recycle() }
        } catch (e: Exception) { raw.put("rasterError",error(e)) }
        finally { value.bounds=old }
        return raw
    }
    private fun remote(rv: RemoteViews?,name: String,source: String): JSONObject {
        val ref=JSONObject().put("name",name).put("source",source)
        if (rv==null) return ref.put("status","not_supplied")
        val file="remoteviews/${NotificationProbeCodec.safeName(eventId)}_${name}.json"
        val tree=JSONObject().put("name",name).put("source",source).put("package",rv.`package`).put("layoutId",rv.layoutId)
            .put("boundsSpace","detached_measured_root_not_SystemUI").put("originalRemoteViews",opaque(rv))
        try {
            val parent=FrameLayout(context)
            val root=rv.apply(context,parent)
            root.measure(View.MeasureSpec.makeMeasureSpec(context.resources.displayMetrics.widthPixels,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
            root.layout(0,0,root.measuredWidth,root.measuredHeight)
            var nodes=0
            fun walk(view: View,depth: Int,path: String): JSONObject {
                if (depth>48 || ++nodes>4096) return JSONObject().put("readError","view_tree_limit")
                val raw=JSONObject().put("className",view.javaClass.name).put("resourceId",view.id).put("path",path)
                    .put("text",(view as? TextView)?.text?.toString() ?: JSONObject.NULL)
                    .put("contentDescription",view.contentDescription?.toString() ?: JSONObject.NULL).put("visibility",view.visibility)
                    .put("localBounds",JSONArray(listOf(view.left,view.top,view.right,view.bottom))).put("width",view.width).put("height",view.height)
                try { raw.put("resourceName",if(view.id==View.NO_ID) JSONObject.NULL else view.resources.getResourceName(view.id))
                    .put("resourceEntryName",if(view.id==View.NO_ID) JSONObject.NULL else view.resources.getResourceEntryName(view.id)) }
                catch (e: Exception) { raw.put("resourceNameError",e.toString()) }
                if(view is ImageView) {
                    imageViews++;raw.put("imageAlpha",view.imageAlpha).put("imageTintList",view.imageTintList?.toString() ?: JSONObject.NULL)
                        .put("drawable",view.drawable?.let { drawable(it,"${name}_${view.id}_${imageViews}") } ?: JSONObject.NULL)
                }
                raw.put("children",JSONArray().apply { if(view is ViewGroup) for(i in 0 until view.childCount) put(walk(view.getChildAt(i),depth+1,"$path/$i")) })
                return raw
            }
            tree.put("root",walk(root,0,"0")).put("nodeCount",nodes).put("status","ok")
        } catch (e: Exception) { tree.put("status","error").put("error",error(e)) }
        trees[file]=tree
        return ref.put("status",tree.optString("status")).put("file",file)
    }
    private fun error(error: Exception): String = "${error.javaClass.simpleName}: ${error.message}".also { errors.add(it) }
}

/** Called on the writer thread after detached views have been inspected and copied. */
fun encodeProbeImages(images: List<ProbeBitmap>,eventId: String): Map<String,ByteArray> {
    val files=linkedMapOf<String,ByteArray>()
    images.forEach { asset ->
        try {
            val bitmap=asset.bitmap;val pixels=IntArray(bitmap.width*bitmap.height)
            bitmap.getPixels(pixels,0,bitmap.width,0,0,bitmap.width,bitmap.height)
            val hash=NotificationProbeCodec.pixelHash(bitmap.width,bitmap.height,pixels)
            val file="remoteviews/images/${NotificationProbeCodec.safeName(eventId)}_${asset.metadata.getInt("assetId")}_${hash}.png"
            val bytes=ByteArrayOutputStream().use { out -> check(bitmap.compress(Bitmap.CompressFormat.PNG,100,out));out.toByteArray() }
            files[file]=bytes;asset.metadata.put("pixelHash",hash).put("hashBasis","width_height_big_endian_ARGB_getPixels")
                .put("file",file).put("status","exported").put("pngSha256",MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        } catch (e: Exception) { asset.metadata.put("status","error").put("pixelHash",JSONObject.NULL).put("unavailableReason",e.toString()) }
        finally { asset.bitmap.recycle() }
    }
    return files
}
