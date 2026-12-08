package dev.motonav.bridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.*

/** Debug configuration/readout only. It never starts or switches a navigation source. */
class AmapMobileM2aActivity:Activity() {
    private val handler=Handler(Looper.getMainLooper());private lateinit var status:TextView
    private val refresh=object:Runnable { override fun run() {status.text=MobileLayoutRuntime.latestStatus;handler.postDelayed(this,500)} }
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        val column=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(24,28,24,24)}
        column.addView(TextView(this).apply {text="Mobile M2a · 布局候选（Debug）";textSize=23f})
        column.addView(TextView(this).apply {text="随 Mobile M1 自动旁路观察。仅判断导航大面板布局是否分配；不识别路口/环岛/出口或图像内容。\n"+
            "visualContentVisible 始终 UNKNOWN。只供停车/室内测试。";textSize=16f})
        val threshold=EditText(this).apply {inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(MobileLayoutRuntime.config(this@AmapMobileM2aActivity).areaThreshold.toString())}
        column.addView(TextView(this).apply {text="实验面积阈值（0–1）；当前样本分离区间0.16375–0.465833，不是生产语义。"})
        column.addView(threshold)
        column.addView(Button(this).apply {text="应用实验阈值";setOnClickListener {
            val value=threshold.text.toString().toDoubleOrNull()
            if(value==null || !value.isFinite() || value<=0 || value>=1)Toast.makeText(this@AmapMobileM2aActivity,"请输入0到1之间的数值",Toast.LENGTH_SHORT).show()
            else {MobileLayoutRuntime.setThreshold(this@AmapMobileM2aActivity,value);moveTaskToBack(true)}
        }})
        column.addView(Button(this).apply {text="打开已有 Mobile M1 页面";setOnClickListener {startActivity(Intent(this@AmapMobileM2aActivity,AmapMobileM1Activity::class.java))}})
        column.addView(TextView(this).apply {text="记录：files/amap-mobile-m2a/decisions.jsonl 与 previous；可用 Debug ADB run-as 导出。\n未接 NAV publisher / DisplayPolicy / BLE。"})
        status=TextView(this).apply {textSize=14f;setTextIsSelectable(true)};column.addView(status)
        setContentView(ScrollView(this).apply {addView(column)})
    }
    override fun onResume() {super.onResume();handler.post(refresh)}
    override fun onPause() {handler.removeCallbacks(refresh);super.onPause()}
}
