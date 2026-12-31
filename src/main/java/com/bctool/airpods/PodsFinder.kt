package com.bctool.airpods

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/** 연결된 이어폰 가운데 내 에어팟을 찾고, 지금 음악 소리가 그리로 나가는지 본다 */
@SuppressLint("MissingPermission")
class PodsFinder(private val ctx: Context, private val onChange: (String) -> Unit) {

    /** music = 음악용 연결이 있음, sound = 지금 음악을 틀면 여기로 나감 */
    data class Found(val device: BluetoothDevice, val name: String, val music: Boolean, val sound: Boolean)

    var headset: BluetoothHeadset? = null
        private set

    /** 폰이 알려 주는 대표 배터리. 모르면 null */
    var systemBattery: Int? = null
        private set

    /** 두 연결 종류의 상태를 모두 읽을 수 있게 됨 */
    val ready: Boolean get() = a2dp != null && headset != null

    private val handler = Handler(Looper.getMainLooper())
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val adapter: BluetoothAdapter? = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    private var a2dp: BluetoothA2dp? = null
    private var batteryOf: String? = null

    val bluetoothOn: Boolean get() = adapter?.isEnabled == true

    private val profiles = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.A2DP) a2dp = proxy as? BluetoothA2dp
            if (profile == BluetoothProfile.HEADSET) headset = proxy as? BluetoothHeadset
            soon("연결 상태 읽음")
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.A2DP) a2dp = null
            if (profile == BluetoothProfile.HEADSET) headset = null
            soon("블루투스 꺼짐")
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED ->
                    if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0) == BluetoothAdapter.STATE_ON) bindProfiles()
                BATTERY_CHANGED -> {
                    val level = i.getIntExtra(BATTERY_LEVEL, -1)
                    val d = deviceOf(i)
                    if (d != null && level in 0..100) {
                        batteryOf = d.address
                        systemBattery = level
                    }
                }
            }
            soon(i.action.orEmpty().substringAfterLast('.'))
        }
    }

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = soon("소리 장치 추가")
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = soon("소리 장치 제거")
    }

    fun start() {
        bindProfiles()
        val f = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(A2DP_ACTIVE_CHANGED)
            addAction(BluetoothDevice.ACTION_UUID)
            addAction(BATTERY_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // 블루투스 앱이 보내는 방송이라 EXPORTED여야 온다
            ctx.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED)
        } else {
            ctx.registerReceiver(receiver, f)
        }
        audio.registerAudioDeviceCallback(devices, handler)
    }

    fun stop() {
        handler.removeCallbacksAndMessages(null)
        ctx.unregisterReceiver(receiver)
        audio.unregisterAudioDeviceCallback(devices)
        a2dp?.let { adapter?.closeProfileProxy(BluetoothProfile.A2DP, it) }
        headset?.let { adapter?.closeProfileProxy(BluetoothProfile.HEADSET, it) }
        a2dp = null
        headset = null
    }

    private fun bindProfiles() {
        val a = adapter ?: return
        if (a2dp == null) a.getProfileProxy(ctx, profiles, BluetoothProfile.A2DP)
        if (headset == null) a.getProfileProxy(ctx, profiles, BluetoothProfile.HEADSET)
    }

    // 연결될 때는 방송이 한꺼번에 여러 개 온다. 묶어서 한 번만 다시 본다
    private fun soon(why: String) {
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ onChange(why) }, 250)
    }

    /** 연결된 내 에어팟. 없으면 null */
    fun find(): Found? {
        val music = a2dp?.connectedDevices.orEmpty()
        val call = headset?.connectedDevices.orEmpty()
        val all = (music + call).distinctBy { it.address }
        if (all.isEmpty()) return null
        val soundTo = soundAddresses(all)
        val infos = all.map(::info)
        val pick = MyPods.pick(infos, Prefs.of(ctx).getString(Prefs.TARGET, "").orEmpty(), soundTo) ?: return null
        val dev = all.first { it.address == pick.address }
        if (batteryOf != dev.address) {
            batteryOf = dev.address
            systemBattery = readBattery(dev)
        }
        val alias = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) dev.alias else null
        return Found(
            dev, alias ?: dev.name ?: "에어팟",
            music = music.any { it.address == dev.address }, sound = dev.address in soundTo
        )
    }

    /** 이 기기의 음악이나 통화용 연결이 지금 살아 있는지 */
    fun linked(address: String): Boolean = try {
        (a2dp?.connectedDevices.orEmpty() + headset?.connectedDevices.orEmpty()).any { it.address == address }
    } catch (e: SecurityException) {
        false
    }

    /** 에어팟이 아닌 이어폰·차량만 연결됐을 때 그 이름들 */
    fun otherNames(): String =
        (a2dp?.connectedDevices.orEmpty() + headset?.connectedDevices.orEmpty()).distinctBy { it.address }.joinToString { it.name ?: "이름 없음" }

    /** 지금 음악을 틀면 소리가 나갈 블루투스 기기의 주소. 폰 스피커 등이면 비어 있다. 두 대로 함께 보내는 폰도 있다 */
    private fun soundAddresses(connected: List<BluetoothDevice>): Set<String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val outs = audio.getAudioDevicesForAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            if (outs.isNotEmpty()) {
                val bluetooth = outs.filter { it.type in BLUETOOTH_TYPES }
                if (bluetooth.isEmpty()) return emptySet()
                val found = bluetooth.mapNotNull { out ->
                    connected.firstOrNull { it.address.equals(out.address, true) }
                        // 주소를 가려서 알려 주는 폰이면 이름으로 찾는다
                        ?: connected.singleOrNull { it.name == out.productName?.toString() }
                }
                if (found.isNotEmpty()) return found.map { it.address }.toSet()
            }
        }
        // 공개된 방법이 없는 판에서는 목록 밖이지만 계속 허용돼 온 함수를 쓴다
        val one = try {
            BluetoothA2dp::class.java.getMethod("getActiveDevice").invoke(a2dp ?: return emptySet()) as? BluetoothDevice
        } catch (e: ReflectiveOperationException) {
            Hub.log("연결", "소리가 나가는 기기를 알 수 없음: ${e.javaClass.simpleName}")
            a2dp?.connectedDevices?.singleOrNull()
        }
        return setOfNotNull(one?.address)
    }

    private fun readBattery(d: BluetoothDevice): Int? = try {
        (BluetoothDevice::class.java.getMethod("getBatteryLevel").invoke(d) as? Int)?.takeIf { it in 0..100 }
    } catch (e: ReflectiveOperationException) {
        null
    }

    companion object {
        private const val A2DP_ACTIVE_CHANGED = "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED"
        private const val BATTERY_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        private const val BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"
        private val BLUETOOTH_TYPES = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 26 /* BLE 헤드셋 */, 27 /* BLE 스피커 */
        )

        /** 블루투스 이어폰이 하나라도 연결돼 있는지. 서비스를 켜지 않고 바로 안다. 에어팟인지는 서비스가 가린다 */
        fun anyHeadset(ctx: Context): Boolean =
            ctx.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in BLUETOOTH_TYPES }

        fun info(d: BluetoothDevice) = BtDev(d.address, d.name.orEmpty(), d.uuids?.map { it.uuid.toString() }.orEmpty())

        fun deviceOf(i: Intent): BluetoothDevice? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
    }
}
