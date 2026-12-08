package dev.motonav.bridge

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import java.util.UUID

/**
 * Debug-only, pointer-opaque window over the current display.
 *
 * The window is transparent apart from the unlock control below the card crop. It remains capturable
 * by MediaProjection. The overlay consumes the unlock gesture through ACTION_UP and only then
 * removes the window. WB04 still owns the keep-awake and low brightness controls.
 */
internal object TouchLockOverlay {
    const val LONG_PRESS_MS=2_500L
    private const val TAG="MotoNavTouchLock"
    private const val TITLE_PREFIX="motonav-touch-lock:"

    private val main=Handler(Looper.getMainLooper())
    private val hold=OverlaySlot<View>()
    private val lowPowerLease=TouchLockLowPowerLease()
    private var appContext:Context?=null
    private var windowManager:WindowManager?=null
    private var surface:TouchLockSurface?=null
    private var state="OFF"
    private var detail="长按右下角约 2.5 秒后松手解锁"
    private var classification="NOT_TESTED：尚未取得设备窗口快照"
    @Volatile private var activeInstanceId:String?=null
    @Volatile private var attached=false
    @Volatile private var observation:TouchLockWindowObservation?=null

    fun isEngaged():Boolean=hold.hasWindow

    fun actionLabel():String=if(isEngaged())"透明触控锁：已开启" else "开启透明触控锁（长按解锁）"

    fun canDrawOverlays(context:Context):Boolean=
        runCatching {Settings.canDrawOverlays(context)}.getOrDefault(false)

    /** Attaches the layer and enables WB04 if it was not already in use. Must run on main. */
    fun enable(context:Context):Result<Unit> {
        checkMain("enable")
        if(isEngaged())return Result.success(Unit)
        if(!canDrawOverlays(context))return Result.failure(IllegalStateException("缺少“显示在其他应用上层”权限"))
        val accessibility=AmapAccessibilityProbeService.active
            ?: return Result.failure(IllegalStateException("辅助功能探针未连接，无法开启触控锁"))
        LowPowerHandsOff.initialize(context)
        // The connected service supplies the system-owned accessibility overlay token.
        // Using the application context would instead create an ordinary overlay and hide
        // AMap's underlying accessibility nodes from the visual-card checks.
        val manager=accessibility.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return Result.failure(IllegalStateException("系统窗口服务不可用"))
        appContext=context.applicationContext;windowManager=manager
        if(lowPowerLease.acquire(LowPowerHandsOff.isEngaged())==TouchLockLowPowerEffect.ENABLE)
            LowPowerHandsOff.enable(context)

        val metrics=DisplayMetrics()
        @Suppress("DEPRECATION") manager.defaultDisplay.getRealMetrics(metrics)
        val bounds=LayoutRect(0.0,0.0,metrics.widthPixels.toDouble(),metrics.heightPixels.toDouble())
        val instanceId=UUID.randomUUID().toString()
        val title=TITLE_PREFIX+instanceId
        activeInstanceId=instanceId
        val touch=TouchLockSurface(accessibility,instanceId,displayBounds={
            if(Build.VERSION.SDK_INT>=30)manager.maximumWindowMetrics.bounds.let {
                VisualRect(it.left,it.top,it.right,it.bottom)
            } else {
                @Suppress("DEPRECATION") manager.defaultDisplay.getRealMetrics(metrics)
                VisualRect(0,0,metrics.widthPixels,metrics.heightPixels)
            }
        },onRelease={view->releaseAfterConsumedUp(view,instanceId)})
        val layout=WindowManager.LayoutParams(
            metrics.widthPixels,metrics.heightPixels,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity=Gravity.TOP or Gravity.START
            x=0;y=0
            alpha=1f
            if(Build.VERSION.SDK_INT>=28)
                layoutInDisplayCutoutMode=WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setTitle(title)
        }
        touch.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view:View) {
                if(!hold.isCurrent(view))return
                attached=true;state="LOCKED";detail="窗口已附着，等待辅助功能窗口快照"
                view.post {publishWindowIdentity(view,instanceId,title,bounds)}
            }
            override fun onViewDetachedFromWindow(view:View) {
                if(!hold.isCurrent(view))return
                attached=false;observation=null
                main.post {if(hold.isCurrent(view))cleanupNow(
                    "WINDOW_DETACHED",forceWb04Off=true,expectedInstanceId=instanceId)}
            }
        })
        return try {
            manager.addView(touch,layout)
            hold.adopt(touch);surface=touch
            attached=touch.isAttachedToWindow
            state="ATTACHING";detail="透明窗口正在附着"
            touch.post {publishWindowIdentity(touch,instanceId,title,bounds)}
            Log.i(TAG,"attached instance=$instanceId ownsLowPower=${lowPowerLease.owns}")
            Result.success(Unit)
        } catch(error:Exception) {
            Log.w(TAG,"attach rejected",error)
            runCatching {manager.removeView(touch)}
            if(!touch.isAttachedToWindow){windowManager=null;appContext=null}
            finishOwnedLowPower("ATTACH_FAILED",force=false)
            if(TouchLockInstanceIdentity.cleanupAppliesTo(instanceId,activeInstanceId))
                activeInstanceId=null
            state="ERROR";detail="附加失败：${error.javaClass.simpleName}"
            Result.failure(error)
        }
    }

    /** Gesture/user cleanup. Releases only the WB04 lease this lock acquired. */
    fun cleanup(reason:String) {
        val expected=activeInstanceId
        if(Looper.myLooper()==Looper.getMainLooper())
            cleanupNow(reason,forceWb04Off=false,expectedInstanceId=expected)
        else main.post {cleanupNow(reason,forceWb04Off=false,expectedInstanceId=expected)}
    }

    /**
     * Navigation exit, abnormal capture/source stop, or projected-service teardown. This removes
     * WB04 even when the user enabled it before the lock existed. Idempotent and fail-closed.
     */
    fun shutdown(reason:String) {
        val expected=activeInstanceId
        if(Looper.myLooper()==Looper.getMainLooper())
            cleanupNow(reason,forceWb04Off=true,expectedInstanceId=expected)
        else main.post {cleanupNow(reason,forceWb04Off=true,expectedInstanceId=expected)}
    }

    fun statusLines():List<String> {
        val low=LowPowerHandsOff.snapshot
        return listOf(
            "触控锁：$state",
            "窗口身份：$classification",
            "右下角长按约 2.5 秒，震动后松手解锁",
            "WB04：${low.state}；${if(lowPowerLease.owns)"由触控锁开启" else "沿用现有状态"}",
            "生命周期：显式结束/取消与采集服务销毁会清理；Activity 切换不误撤销",
            "备注：$detail")
    }

    /** Called by the accessibility-window collector after it attempts exact-instance resolution. */
    fun observeClassification(result:org.json.JSONObject) {
        val resultInstanceId=result.optString("instanceId").takeIf {it.isNotBlank()}
        main.post {
            val live=observation?.instanceId
            if(!TouchLockInstanceIdentity.cleanupAppliesTo(activeInstanceId,live) ||
                !TouchLockInstanceIdentity.classificationAppliesTo(resultInstanceId,live))return@post
            val next=when(result.optString("status")) {
                "IDENTIFIED"->"IDENTIFIED：窗口 id=${result.optInt("id")}，已验证当前实例/包名/类型/层级/实际边界"
                "AMBIGUOUS"->"BLOCKED：窗口身份不唯一"
                else->{
                    val reason=result.optString("reason",result.optString("status","NOT_IDENTIFIED"))
                    if(reason=="WINDOW_BOUNDS_MISMATCH")
                        "BLOCKED：$reason view=${result.optJSONArray("viewBounds")} window=${result.optJSONArray("observedWindowBounds")}"
                    else "BLOCKED：$reason"
                }
            }
            // Bounded Debug evidence: log changes only, with geometry and no screen contents.
            if(next!=classification)Log.i(TAG,"window classification $next")
            classification=next
        }
    }

    private fun publishWindowIdentity(view:View,instanceId:String,title:String,bounds:LayoutRect) {
        if(!hold.isCurrent(view) || !view.isAttachedToWindow || instanceId!=activeInstanceId)return
        val context=appContext ?: return
        val node=runCatching {view.createAccessibilityNodeInfo()}.getOrNull()
        try {
            val id=node?.windowId ?: -1
            val packageName=node?.packageName?.toString()
            if(id<0) {
                observation=null;state="LOCKED";detail="未取得锁层 accessibility windowId"
                classification="BLOCKED：VIEW_WINDOW_ID_UNAVAILABLE"
                return
            }
            if(packageName!=context.packageName) {
                observation=null;state="LOCKED";detail="锁层节点包名与进程不一致"
                classification="BLOCKED：VIEW_PACKAGE_MISMATCH"
                return
            }
            val measured=Rect();node?.getBoundsInScreen(measured)
            val actual=LayoutRect(measured.left.toDouble(),measured.top.toDouble(),
                measured.right.toDouble(),measured.bottom.toDouble())
            if(actual.width<=0 || actual.height<=0 || !bounds.contains(actual)) {
                observation=null;state="LOCKED";detail="锁层实际边界无效"
                classification="BLOCKED：VIEW_BOUNDS_INVALID"
                return
            }
            observation=TouchLockWindowObservation(instanceId,title,id,
                context.packageName,actual,true,
                transparent=true,captureVisible=true,touchBlocking=true)
            state="LOCKED";detail="窗口身份 $id 已登记，等待辅助功能精确核验"
            classification="WAITING_WINDOW_SNAPSHOT：windowId=$id"
            Log.i(TAG,"view window identity registered id=$id instance=$instanceId")
        } finally {
            @Suppress("DEPRECATION") node?.recycle()
        }
    }

    internal fun currentObservation():TouchLockWindowObservation? {
        val current=observation ?: return null
        if(!TouchLockInstanceIdentity.cleanupAppliesTo(activeInstanceId,current.instanceId))return null
        return current.copy(liveAttached=attached && hold.hasWindow)
    }

    private fun releaseAfterConsumedUp(view:View,instanceId:String) {
        if(!hold.isCurrent(view))return
        // The View consumed ACTION_UP synchronously. Cleanup runs on the next main-loop turn.
        view.post {if(hold.isCurrent(view))cleanupNow(
            "LONG_PRESS_UP_CONSUMED",forceWb04Off=false,expectedInstanceId=instanceId)}
    }

    private fun cleanupNow(reason:String,forceWb04Off:Boolean,expectedInstanceId:String?) {
        checkMain("cleanup")
        if(!TouchLockInstanceIdentity.cleanupAppliesTo(expectedInstanceId,activeInstanceId))return
        // Shutdown removes brightness control before touching the window, so even an unconfirmed
        // lock-window removal cannot leave the WB04 override behind.
        if(forceWb04Off)finishOwnedLowPower(reason,force=true)
        val current=hold.take()
        surface?.close()
        surface=null
        attached=false;observation=null
        if(current==null) {
            if(!forceWb04Off)finishOwnedLowPower(reason,force=false)
            activeInstanceId=null;windowManager=null;appContext=null
            state="OFF";detail="已清理：$reason"
            return
        }
        val manager=windowManager
        if(manager==null) {
            hold.restore(current);surface=current as TouchLockSurface
            state="ERROR";detail="窗口服务丢失，无法确认解锁"
            classification="BLOCKED：WINDOW_MANAGER_UNAVAILABLE"
            return
        }
        try {
            manager.removeViewImmediate(current)
            if(!forceWb04Off)finishOwnedLowPower(reason,force=false)
            activeInstanceId=null;windowManager=null;appContext=null
            state="OFF";detail="已清理：$reason"
            Log.i(TAG,"cleanup complete reason=$reason")
        } catch(error:Exception) {
            if(!current.isAttachedToWindow) {
                if(!forceWb04Off)finishOwnedLowPower(reason,force=false)
                activeInstanceId=null;windowManager=null;appContext=null
                state="OFF";detail="已确认窗口不存在：$reason"
            } else {
                hold.restore(current);surface=current as TouchLockSurface
                attached=true;state="ERROR";detail="窗口移除失败，仍保持锁定：${error.javaClass.simpleName}"
                classification="BLOCKED：WINDOW_REMOVAL_FAILED"
                Log.w(TAG,"cleanup failed; lock remains fail-closed",error)
            }
        }
    }

    private fun finishOwnedLowPower(reason:String,force:Boolean) {
        if(force) {
            lowPowerLease.shutdown()
            LowPowerHandsOff.disable()
            Log.i(TAG,"WB04 cleanup requested reason=$reason")
            return
        }
        val effect=lowPowerLease.release()
        if(effect!=TouchLockLowPowerEffect.DISABLE)return
        LowPowerHandsOff.disable()
        Log.i(TAG,"WB04 cleanup requested reason=$reason")
    }

    private fun checkMain(operation:String) {
        check(Looper.myLooper()==Looper.getMainLooper()) {"$operation must run on main"}
    }
}

/** Exact-instance gates for work that crossed threads after a lock could be replaced. */
internal object TouchLockInstanceIdentity {
    fun cleanupAppliesTo(expected:String?,live:String?):Boolean=expected==live

    fun classificationAppliesTo(result:String?,live:String?):Boolean=
        !result.isNullOrBlank() && !live.isNullOrBlank() && result==live
}

/** Renders the control in the existing overlay so its accessibility window identity stays intact. */
internal class TouchLockSurface(
    context:Context,
    instanceId:String,
    private val displayBounds:()->VisualRect,
    private val onRelease:(View)->Unit
):View(context) {
    private var gesture=TouchLockGestureState()
    private var longPress:java.lang.Runnable?=null
    private val touchSlop=ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply {textAlign=Paint.Align.CENTER}
    private val screenLocation=IntArray(2)
    private val visibleFrame=Rect()
    private var showLockedHint=true
    private val hideLockedHint=Runnable {showLockedHint=false;invalidate()}

    private fun dp(value:Int)=value*resources.displayMetrics.density

    internal fun unlockBounds():RectF? {
        if(width<=0 || height<=0)return null
        val display=displayBounds()
        if(display.width<=0 || display.height<=0)return null
        getLocationOnScreen(screenLocation)
        getWindowVisibleDisplayFrame(visibleFrame)
        val (x,y)=screenLocation
        val margin=dp(12)
        val right=minOf(display.right,visibleFrame.right,x+width)-margin
        val bottom=minOf(display.bottom,visibleFrame.bottom,y+height)-margin
        val left=right-dp(96)
        val top=bottom-dp(48)
        val crop=LargeCardGeometry.coreRect(display)
        if(left<maxOf(display.left,visibleFrame.left,x)+margin ||
           top<maxOf(crop.bottom,visibleFrame.top,y)+margin)return null
        return RectF(left-x,top-y,right-x,bottom-y)
    }

    override fun onAttachedToWindow(){
        super.onAttachedToWindow()
        postDelayed(hideLockedHint,4_000)
    }

    override fun onDetachedFromWindow(){
        close()
        super.onDetachedFromWindow()
    }

    override fun onConfigurationChanged(newConfig:Configuration){
        super.onConfigurationChanged(newConfig)
        invalidate()
    }

    override fun onDraw(canvas:Canvas){
        val entry=unlockBounds() ?: return
        // Shrink only the visible control after the hint. A finger can still use the full target.
        if(!showLockedHint) {
            entry.left=entry.right-dp(84)
            entry.top=entry.bottom-dp(32)
        }
        val save=canvas.save()
        canvas.clipRect(entry)
        paint.color=if(gesture.unlockArmed)0xff306744.toInt() else 0xf0222933.toInt()
        canvas.drawRoundRect(entry,dp(13),dp(13),paint)
        if(showLockedHint)drawLabel(canvas,"触控已锁定",entry.centerX(),entry.top+dp(14),12,0xffc5dbe9.toInt())
        drawLabel(canvas,if(gesture.unlockArmed)"松手解锁" else "长按解锁",entry.centerX(),
            if(showLockedHint)entry.top+dp(32) else entry.centerY(),15,Color.WHITE)
        canvas.restoreToCount(save)
    }

    private fun drawLabel(canvas:Canvas,label:String,x:Float,y:Float,size:Int,color:Int){
        paint.color=color
        paint.textSize=dp(size)
        canvas.drawText(label,x,y-(paint.ascent()+paint.descent())/2,paint)
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable=true
        isFocusable=false
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription=TouchLockWindowLocator.rootDescription(instanceId)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event:MotionEvent):Boolean {
        when(event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelLongPressCallback()
                val entry=unlockBounds()
                // If the display has no safe place to draw the entry, retain an escape gesture.
                if(entry!=null && !entry.contains(event.x,event.y))return true
                gesture=TouchLockGesturePolicy.down(gesture,event.eventTime,event.x,event.y).state
                val callback=java.lang.Runnable {
                    val result=TouchLockGesturePolicy.longPress(gesture)
                    gesture=result.state
                    if(gesture.unlockArmed)performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    invalidate()
                }
                longPress=callback;postDelayed(callback,TouchLockOverlay.LONG_PRESS_MS)
            }
            MotionEvent.ACTION_MOVE -> {
                val wasCanceled=gesture.unlockCanceled
                gesture=TouchLockGesturePolicy.move(gesture,event.x,event.y,touchSlop).state
                if(!wasCanceled && gesture.unlockCanceled){cancelLongPressCallback();invalidate()}
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                gesture=TouchLockGesturePolicy.additionalPointer(gesture).state
                cancelLongPressCallback()
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                cancelLongPressCallback()
                gesture=TouchLockGesturePolicy.move(gesture,event.x,event.y,touchSlop).state
                val result=TouchLockGesturePolicy.up(gesture);gesture=result.state
                invalidate()
                // This return path stays true. Only after dispatch do we enqueue removal, so the
                // terminating UP cannot be replayed into the map underneath.
                if(result.effect==TouchLockGestureEffect.CONSUME_AND_RELEASE)post {onRelease(this)}
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelLongPressCallback();gesture=TouchLockGesturePolicy.cancel(gesture).state
                invalidate()
            }
        }
        return true
    }

    override fun onGenericMotionEvent(event:MotionEvent):Boolean=true

    fun close() {
        cancelLongPressCallback();gesture=TouchLockGestureState()
        removeCallbacks(hideLockedHint)
    }

    private fun cancelLongPressCallback() {
        longPress?.let {removeCallbacks(it)};longPress=null
    }
}
