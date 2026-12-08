package dev.motonav.bridge

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.ParcelUuid
import java.util.UUID

/** Pure packet projection used by device logs; it never participates in scheduling. */
internal fun visualPacketDiagnostic(nav: Boolean, bytes: ByteArray): Map<String, Any> {
    fun uint(offset: Int, n: Int) =
        (0 until n).fold(0L) { value, index ->
            value or ((bytes[offset + index].toLong() and 255) shl (8 * index))
        }

    val row = mutableMapOf<String, Any>("nav" to nav, "bytes" to bytes.size)
    if (!nav && bytes.size >= 6) {
        val opcode = bytes[1].toInt()
        row["opcode"] = opcode
        row["packetVisualSession"] = uint(2, 4)
        if (opcode in setOf(5, 6, 8)) row["packetAssetId"] = uint(6, 2)
        if (opcode in setOf(5, 6) && bytes.size >= 12) row["ordinal"] = uint(8, 4)
    }
    return row
}

/** Central/GATT client. Every operation and state mutation runs on the main Handler. */
@SuppressLint("MissingPermission")
class BleClient(context: Context, private val log: (String) -> Unit, private val source: () -> ByteArray) {
    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val RX_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    }
    private val app = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
    private var running = false
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null
    private var mtu = 23
    var auxiliary: BleAuxiliary? = null
    private val writes = GattWriteScheduler()
    private var auxRx: BluetoothGattCharacteristic? = null
    private var auxTx: BluetoothGattCharacteristic? = null
    private var notifyPending = false
    private var descriptorInFlight = false
    private var navFrame: ByteArray? = null
    private var generation=0L;private var navRequestedAt=0L;private var navFirstAt=0L;private var navPendingAt:Long?=null
    private var timeout: Runnable? = null
    private val retry = Runnable { scan() }

    fun start() { if (!running) { running = true; scan() } }
    fun requestSnapshot() { val now=SystemClock.elapsedRealtime();if(navPendingAt==null)navPendingAt=now
        auxiliary?.diagnostic("NAV_REQUEST",mapOf("requestElapsedMs" to now,"bleGeneration" to generation,"coalesced" to writes.navQueued));writes.requestNav(); pump() }
    fun stop() {
        running = false; handler.removeCallbacks(retry); stopScan(); close(); writes.reset()
    }
    private fun armTimeout(ms: Long, label: String) {
        clearTimeout()
        timeout = Runnable { reconnect("$label 超时") }.also { handler.postDelayed(it, ms) }
    }
    private fun clearTimeout() { timeout?.let(handler::removeCallbacks); timeout = null }
    private fun stopScan() {
        if (scanning) runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        scanning = false
    }
    private fun close() {
        clearTimeout(); val old = gatt; gatt = null; rx = null; mtu = 23
        generation++;navPendingAt=null;navFrame=null;writes.reset(); auxRx = null; auxTx = null; notifyPending = false; descriptorInFlight = false; navFrame = null
        auxiliary?.disconnected("BLE_RESET")
        runCatching { old?.disconnect() }; old?.close()
    }
    private fun reconnect(reason: String) {
        auxiliary?.diagnostic("RECONNECT",mapOf("reason" to reason,"bleGeneration" to generation))
        log(reason); stopScan(); close(); writes.requestNav()
        handler.removeCallbacks(retry)
        if (running) handler.postDelayed(retry, 2000)
    }
    private fun scan() {
        if (!running || gatt != null || scanning) return
        if (adapter?.isEnabled != true) {
            log("请打开手机蓝牙"); handler.postDelayed(retry, 3000); return
        }
        try {
            val scanner = adapter.bluetoothLeScanner ?: return reconnect("蓝牙扫描不可用")
            scanning = true
            scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
            log("正在扫描 MotoNav-S3"); armTimeout(12000, "扫描")
        } catch (e: SecurityException) { running = false; stopScan(); log("缺少蓝牙权限：${e.message}") }
          catch (e: Exception) { reconnect("扫描失败：${e.message}") }
    }
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = handler.post {
            if (!running || !scanning || gatt != null) return@post
            stopScan(); clearTimeout()
            try {
                gatt = result.device.connectGatt(app, false, callbacks, BluetoothDevice.TRANSPORT_LE)
                log("连接辅屏 ${result.device.address}"); armTimeout(10000, "连接")
            } catch (e: Exception) { reconnect("连接失败：${e.message}") }
        }.let { Unit }
        override fun onScanFailed(errorCode: Int) { handler.post { reconnect("扫描错误 $errorCode") } }
    }
    private fun discover(link: BluetoothGatt) {
        if (!link.discoverServices()) reconnect("无法启动服务发现")
        else armTimeout(10000, "服务发现")
    }
    private val callbacks = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(link: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (link !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED)
                    reconnect("辅屏断开 status=$status")
                else if (newState == BluetoothProfile.STATE_CONNECTED) {
                    clearTimeout()
                    // Wait for MTU callback before starting discovery; never overlap GATT operations.
                    if (link.requestMtu(auxiliary?.requestedMtu ?: 247)) armTimeout(5000, "MTU 协商") else discover(link)
                }
            }
        }
        override fun onMtuChanged(link: BluetoothGatt, negotiated: Int, status: Int) {
            handler.post {
                if (link !== gatt) return@post
                // The peripheral exchanges MTU itself the moment the link comes up
                // (H569 firmware logs "MTU request PDU with MTU size 256"). Our own
                // requestMtu() then lands on an already-negotiated link and is
                // answered with a failure status, so the *second* callback of the
                // same connect is a non-success one. Trusting it threw away a good
                // 256 and pinned the link at 23, which made every nav frame fragment
                // and time out. Only a success may move the value; a failure means
                // "nothing new was negotiated", not "the link is 23".
                if (status == BluetoothGatt.GATT_SUCCESS) mtu = negotiated.coerceIn(23, 247)
                clearTimeout(); discover(link)
            }
        }
        override fun onServicesDiscovered(link: BluetoothGatt, status: Int) {
            handler.post {
                if (link !== gatt) return@post
                clearTimeout()
                rx = link.getService(SERVICE_UUID)?.getCharacteristic(RX_UUID)
                if (status != BluetoothGatt.GATT_SUCCESS || rx == null ||
                    (rx!!.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0)
                    reconnect("辅屏缺少可写 NUS RX")
                else {
                    auxiliary?.let {a->
                        if(a.preferLowLatencyConnection){val accepted=link.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);a.diagnostic("LINK_PRIORITY_REQUEST",mapOf("accepted" to accepted,"requested" to "HIGH","bleGeneration" to generation))}
                        auxRx=link.getService(SERVICE_UUID)?.getCharacteristic(a.writeUuid)
                        auxTx=link.getService(SERVICE_UUID)?.getCharacteristic(a.notifyUuid)
                        notifyPending=auxRx!=null && auxTx?.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))!=null
                        log("GATT 特征 " + (link.services?.joinToString("; ") { s -> s.uuid.toString().take(8) + "[" + s.characteristics.joinToString(",") { c -> c.uuid.toString().take(8) } + "]" } ?: "none") + " auxRx=" + (auxRx != null) + " auxTx=" + (auxTx != null) + " notifyPending=" + notifyPending)
                        if(!notifyPending)a.disconnected("ASSET_CHARACTERISTIC_UNAVAILABLE")
                    }
                    log("BLE 就绪，MTU=$mtu"); requestSnapshot()
                }
            }
        }
        override fun onCharacteristicWrite(link: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            val arrived=SystemClock.elapsedRealtime()
            handler.post {
                if(link !== gatt)return@post
                val packet=writes.inFlight ?: return@post
                if(characteristic.uuid != if(packet.nav)RX_UUID else auxiliary?.writeUuid)return@post
                clearTimeout()
                auxiliary?.diagnostic("GATT_WRITE_CALLBACK",packetDiagnostic(packet)+mapOf("callbackArrivedMs" to arrived,
                    "callbackHandledMs" to SystemClock.elapsedRealtime(),"callbackQueueMs" to SystemClock.elapsedRealtime()-arrived,
                    "status" to status,"bleGeneration" to generation))
                if(status!=BluetoothGatt.GATT_SUCCESS && packet.nav){reconnect("分片写入失败 $status");return@post}
                writes.complete(status==BluetoothGatt.GATT_SUCCESS)
                if(!packet.nav)auxiliary?.writeResult(packet.bytes,status==BluetoothGatt.GATT_SUCCESS)
                else if(!writes.navInProgress)navFrame?.let {val now=SystemClock.elapsedRealtime();auxiliary?.diagnostic("NAV_COMPLETE",mapOf("bleGeneration" to generation,"requestedElapsedMs" to navRequestedAt,"firstElapsedMs" to navFirstAt,"completedElapsedMs" to now,"queueMs" to navFirstAt-navRequestedAt,"writeMs" to now-navFirstAt,"totalMs" to now-navRequestedAt));auxiliary?.navSent(it);navFrame=null}
                pump()
            }
        }
        override fun onDescriptorWrite(link:BluetoothGatt,descriptor:BluetoothGattDescriptor,status:Int){handler.post {
            if(link !== gatt || !descriptorInFlight)return@post
            clearTimeout();descriptorInFlight=false
            if(status==BluetoothGatt.GATT_SUCCESS)auxiliary?.ready(mtu,{handler.post {pump()}},{handler.post {requestSnapshot()}})
            else auxiliary?.disconnected("ASSET_NOTIFY_SUBSCRIBE_FAILED")
            pump()
        }}
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(link:BluetoothGatt,characteristic:BluetoothGattCharacteristic){val bytes=characteristic.value?.copyOf() ?: return
            handler.post {if(link===gatt&&characteristic.uuid==auxiliary?.notifyUuid)auxiliary?.notification(bytes)}}
        override fun onCharacteristicChanged(link:BluetoothGatt,characteristic:BluetoothGattCharacteristic,value:ByteArray){val bytes=value.copyOf()
            handler.post {if(link===gatt&&characteristic.uuid==auxiliary?.notifyUuid)auxiliary?.notification(bytes)}}
    }
    private fun pump() {
        if(!running || rx==null || descriptorInFlight || writes.inFlight!=null)return
        val link=gatt ?: return
        // Subscribing to the asset notify characteristic must not wait for a quiet
        // nav queue: with a live navigation broadcast there is always a frame
        // wanted, so `!writes.navQueued` was never true and the subscribe (and
        // therefore VisualAssetSender.ready) never happened on a real device --
        // the whole large-card path stayed NOT_CONNECTED. One subscribe before the
        // first nav write costs a few tens of ms and unblocks the channel.
        if (notifyPending) {
            notifyPending=false;val characteristic=auxTx ?: return;val descriptor=characteristic.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
            if(descriptor==null || !link.setCharacteristicNotification(characteristic,true)){auxiliary?.disconnected("ASSET_NOTIFY_UNAVAILABLE");return}
            @Suppress("DEPRECATION")
            val ok=if(Build.VERSION.SDK_INT>=33)link.writeDescriptor(descriptor,BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)==BluetoothStatusCodes.SUCCESS
                else {descriptor.value=BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;link.writeDescriptor(descriptor)}
            if(ok){descriptorInFlight=true;armTimeout(5000,"诊断订阅")}else auxiliary?.disconnected("ASSET_NOTIFY_NOT_ACCEPTED")
            return
        }
        writes.next(mtu,{source()},{urgent->if(auxRx!=null)auxiliary?.next(urgent,writes.allowRenewal) else null},{frame->
            val now=SystemClock.elapsedRealtime();val accepted=auxiliary?.shouldTransmitNav(frame,now) ?: true
            if(accepted){navFrame=frame;navFirstAt=now;navRequestedAt=navPendingAt ?: now;auxiliary?.diagnostic("NAV_FIRST",mapOf("bleGeneration" to generation,"requestedElapsedMs" to navRequestedAt,"firstElapsedMs" to navFirstAt))}
            navPendingAt=null;accepted
        }, yieldNavToAuxiliary = { frame -> auxRx != null && auxiliary?.canYieldNav(frame) == true }) ?: return
        writeChunk()
    }
    private fun packetDiagnostic(p:GattWrite):Map<String,Any> {
        return visualPacketDiagnostic(p.nav, p.bytes)
    }
    @Suppress("DEPRECATION")
    private fun writeChunk() {
        val link = gatt ?: return; val packet = writes.inFlight ?: return
        val characteristic = (if(packet.nav)rx else auxRx) ?: return
        val chunk = packet.bytes
        if(!packet.nav && auxiliary?.beforeWrite(chunk)==false){writes.complete(false);handler.post{pump()};return}
        auxiliary?.diagnostic("GATT_WRITE_START",packetDiagnostic(packet)+mapOf("writeStartedMs" to SystemClock.elapsedRealtime(),"bleGeneration" to generation))
        try {
            val accepted = if (Build.VERSION.SDK_INT >= 33) {
                link.writeCharacteristic(characteristic, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                characteristic.value = chunk; link.writeCharacteristic(characteristic)
            }
            if (accepted) armTimeout(5000, "BLE 写入") else reconnect("BLE 写入未受理")
        } catch (e: Exception) { reconnect("BLE 写入异常：${e.message}") }
    }
}
