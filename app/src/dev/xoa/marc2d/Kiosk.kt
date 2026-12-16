package dev.xoa.marc2d

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.telecom.TelecomManager
import android.util.Log

class PanelAdminReceiver : DeviceAdminReceiver()

/** Before Android 17 it does not exist, and asking for it would leave a warning that can never be cleared. */
val localNetworkPermissions: List<String> =
	if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) listOf(Manifest.permission.ACCESS_LOCAL_NETWORK) else emptyList()

/** Only active once the app is device owner, set over adb: `dpm set-device-owner dev.xoa.marc2d/.PanelAdminReceiver`. */
class Kiosk(
	private val activity: Activity,
) {
	private val policies = activity.getSystemService(DevicePolicyManager::class.java)
	private val admin = ComponentName(activity, PanelAdminReceiver::class.java)

	val isAvailable: Boolean
		get() = policies.isDeviceOwnerApp(activity.packageName)

	fun enter() {
		if (!isAvailable) return

		policies.setLockTaskPackages(admin, arrayOf(activity.packageName))
		policies.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
		// A wall panel has to come back by itself after a power cut, without anyone unlocking it.
		policies.setKeyguardDisabled(admin, true)
		policies.setStatusBarDisabled(admin, true)
		policies.addPersistentPreferredActivity(
			admin,
			IntentFilter(Intent.ACTION_MAIN).apply {
				addCategory(Intent.CATEGORY_HOME)
				addCategory(Intent.CATEGORY_DEFAULT)
			},
			ComponentName(activity, MainActivity::class.java),
		)
		listOf(
			Manifest.permission.RECORD_AUDIO,
			Manifest.permission.POST_NOTIFICATIONS,
			Manifest.permission.CAMERA,
			Manifest.permission.CALL_PHONE,
		).plus(localNetworkPermissions).forEach {
			policies.setPermissionGrantState(admin, activity.packageName, it, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
		}

		becomeDialer()

		val manager = activity.getSystemService(ActivityManager::class.java)
		if (manager.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) activity.startLockTask()
	}

	/** Telecom then hands the SIM's calls to [PanelInCallService] instead of its own screen, which the kiosk would hide. */
	private fun becomeDialer() {
		if (activity.getSystemService(TelecomManager::class.java).defaultDialerPackage == activity.packageName) return
		try {
			policies.setDefaultDialerApplication(activity.packageName)
		} catch (e: IllegalArgumentException) {
			Log.w(TAG, "Not the default dialer, phone calls will not show: ${e.message}")
		}
	}

	/** Until the panel returns to the foreground, so the Android settings can open. */
	fun pause() {
		if (isAvailable) activity.stopLockTask()
	}

	/** The app stops being device owner, so it can be uninstalled. */
	fun remove() {
		if (!isAvailable) return

		activity.stopLockTask()
		policies.setStatusBarDisabled(admin, false)
		policies.setKeyguardDisabled(admin, false)
		policies.setLockTaskPackages(admin, emptyArray())
		policies.clearPackagePersistentPreferredActivities(admin, activity.packageName)
		@Suppress("DEPRECATION") // No replacement: only a factory reset otherwise takes the device owner away, and Exit kiosk mode must not wipe the phone.
		policies.clearDeviceOwnerApp(activity.packageName)
	}

	private companion object {
		const val TAG = "marc2d"
	}
}
