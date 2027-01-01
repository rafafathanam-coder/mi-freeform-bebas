package com.moonlight.freeform.ui.freeform

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import com.moonlight.freeform.IControlService
import com.moonlight.freeform.R
import com.moonlight.freeform.app.MiFreeform
import com.moonlight.freeform.utils.DiagnosticsLog
import com.moonlight.freeform.utils.IconUtils
import java.util.concurrent.Executors

/**
 * Opens apps in Android's own freeform windowing mode, on the real screen. No virtual display is involved.
 *
 * It relies on two developer options:
 *  - "Enable freeform windows" (enable_freeform_support)
 *  - "Force activities to be resizable" (force_resizable_activities), so that apps which do not
 *    declare multi-window support can be windowed as well.
 *
 * With Shizuku running, both are switched on automatically.
 */
object NativeFreeform {

    private const val TAG = "NativeFreeform"

    /** WindowConfiguration.WINDOWING_MODE_FREEFORM, a hidden constant. */
    private const val WINDOWING_MODE_FREEFORM = 5

    /** ActivityOptions.KEY_LAUNCH_WINDOWING_MODE, a hidden constant. Putting it in the bundle needs no reflection. */
    private const val KEY_LAUNCH_WINDOWING_MODE = "android.activity.windowingMode"

    private const val SETTING_FREEFORM = "enable_freeform_support"
    private const val SETTING_RESIZABLE = "force_resizable_activities"

    /** Time for the system to notice a changed setting. */
    private const val SETTING_APPLY_MS = 500L

    /** Time for an app to finish coming to the front before its window is measured. */
    private const val LAUNCH_SETTLE_MS = 800L

    private val worker = Executors.newSingleThreadExecutor()

    /** Position and size of one task, as reported by `am stack list`. */
    class TaskWindow(val id: Int, val width: Int, val height: Int)

    /**
     * Opens an app in a floating window. Never throws; failures are shown to the user.
     *
     * @param fromBackground true when the request does not come from a tap on one of our own windows
     * (notification, broadcast). Android can silently drop activity starts made that way,
     * so they go through the Shizuku shell first.
     */
    fun open(context: Context, packageName: String, activityName: String, userId: Int, fromBackground: Boolean = false) {
        try {
            val shell = runningShell()
            if (!prepareSystemSettings(context, shell)) return

            val user = IconUtils.userHandle(context, userId)
            val target = launcherActivity(context, packageName, activityName, user)
            if (target == null) {
                reportFailure(context, packageName, "no launcher activity")
                return
            }
            val bounds = defaultBounds(context)

            val opened = if (fromBackground && shell != null) {
                openFromShell(shell, target, userId) || openFromApp(context, target, user, bounds)
            } else {
                openFromApp(context, target, user, bounds) || (shell != null && openFromShell(shell, target, userId))
            }
            if (!opened) {
                reportFailure(context, packageName, "start failed")
                return
            }

            if (shell != null) {
                val screen = context.resources.displayMetrics
                val screenWidth = screen.widthPixels
                val screenHeight = screen.heightPixels
                worker.execute { checkWindow(shell, target, userId, screenWidth, screenHeight, bounds) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "open_failed pkg=$packageName", e)
            reportFailure(context, packageName, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun runningShell(): IControlService? {
        val service = MiFreeform.me?.getControlService() ?: return null
        return if (service.asBinder().pingBinder()) service else null
    }

    /**
     * Makes sure the two developer options are on.
     *
     * @return false when nothing should be opened now; the user has been told what to do.
     */
    private fun prepareSystemSettings(context: Context, shell: IControlService?): Boolean {
        val freeformOn = isOn(context, SETTING_FREEFORM) ||
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_FREEFORM_WINDOW_MANAGEMENT)
        val resizableOn = isOn(context, SETTING_RESIZABLE)
        if (freeformOn && resizableOn) return true

        if (shell != null) {
            val changed = shell.execShell(
                "settings put global $SETTING_FREEFORM 1 && settings put global $SETTING_RESIZABLE 1", false
            )
            if (changed) {
                if (!freeformOn) {
                    // The title bar (close, move, resize) is only set up when System UI starts.
                    toast(context, context.getString(R.string.native_restart_once))
                    return false
                }
                SystemClock.sleep(SETTING_APPLY_MS)
                return true
            }
        }

        if (!freeformOn) {
            toast(context, context.getString(R.string.native_enable_manually))
            openDeveloperSettings(context)
            return false
        }
        // Resizable apps still work; say why others may open full screen.
        toast(context, context.getString(R.string.native_resizable_off))
        return true
    }

    private fun isOn(context: Context, setting: String): Boolean = try {
        Settings.Global.getInt(context.contentResolver, setting, 0) != 0
    } catch (e: Exception) {
        false
    }

    private fun openDeveloperSettings(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.w(TAG, "open_developer_settings_failed", e)
        }
    }

    /** The launcher entry to start: the requested one if the app has it, otherwise its first one. */
    private fun launcherActivity(
        context: Context,
        packageName: String,
        activityName: String,
        user: UserHandle
    ): LauncherActivityInfo? {
        val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
        val entries = launcherApps.getActivityList(packageName, user)
        return entries.firstOrNull { it.name == activityName } ?: entries.firstOrNull()
    }

    /** Starts the app the way a home screen does, asking for a freeform window of the given size. */
    private fun openFromApp(context: Context, target: LauncherActivityInfo, user: UserHandle, bounds: Rect): Boolean = try {
        val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
        val options = ActivityOptions.makeBasic().setLaunchBounds(bounds).toBundle()
        options.putInt(KEY_LAUNCH_WINDOWING_MODE, WINDOWING_MODE_FREEFORM)
        launcherApps.startMainActivity(target.componentName, user, null, options)
        true
    } catch (e: Exception) {
        Log.w(TAG, "open_from_app_failed component=${target.componentName}", e)
        false
    }

    private fun openFromShell(shell: IControlService, target: LauncherActivityInfo, userId: Int): Boolean = try {
        // Single quotes: alias class names may contain '$', which the shell would otherwise expand.
        val component = "'" + target.componentName.flattenToString() + "'"
        shell.execShell(
            "am start --user $userId --windowingMode $WINDOWING_MODE_FREEFORM " +
                "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f 0x10200000 -n $component",
            false
        )
    } catch (e: Exception) {
        Log.w(TAG, "open_from_shell_failed component=${target.componentName}", e)
        false
    }

    /**
     * Runs shortly after a start, through Shizuku.
     *
     * Android can refuse a start without reporting an error; if the app has no task, it is started again from the shell.
     * An app that was already open full screen keeps that size when Android moves it into a window,
     * so such a window is given the default size.
     */
    private fun checkWindow(
        shell: IControlService,
        target: LauncherActivityInfo,
        userId: Int,
        screenWidth: Int,
        screenHeight: Int,
        bounds: Rect
    ) {
        val packageName = target.componentName.packageName
        try {
            SystemClock.sleep(LAUNCH_SETTLE_MS)
            var task = currentTask(shell, packageName, userId)
            if (task == null) {
                openFromShell(shell, target, userId)
                SystemClock.sleep(LAUNCH_SETTLE_MS)
                task = currentTask(shell, packageName, userId) ?: return
            }
            if (task.width < screenWidth * 0.95f || task.height < screenHeight * 0.8f) return
            shell.execShell("am task resize ${task.id} ${bounds.left} ${bounds.top} ${bounds.right} ${bounds.bottom}", false)
        } catch (e: Exception) {
            Log.w(TAG, "check_window_failed pkg=$packageName", e)
        }
    }

    private fun currentTask(shell: IControlService, packageName: String, userId: Int): TaskWindow? =
        findTask(shell.execShellText("am stack list | grep 'taskId='", false), packageName, userId)

    /** Finds an app's task in the "taskId=..." lines of `am stack list`, which arrive joined without newlines. */
    fun findTask(stackList: String, packageName: String, userId: Int): TaskWindow? {
        val pattern = Regex(
            "taskId=(\\d+): ${Regex.escape(packageName)}/\\S+ " +
                "bounds=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\] userId=$userId(?!\\d)"
        )
        val match = pattern.find(stackList) ?: return null
        val (id, left, top, right, bottom) = match.destructured
        return TaskWindow(id.toInt(), right.toInt() - left.toInt(), bottom.toInt() - top.toInt())
    }

    private fun defaultBounds(context: Context): Rect {
        val screen = context.resources.displayMetrics
        val landscape = screen.widthPixels > screen.heightPixels
        val width = (screen.widthPixels * if (landscape) 0.45f else 0.82f).toInt()
        val height = (screen.heightPixels * if (landscape) 0.82f else 0.62f).toInt()
        val left = (screen.widthPixels - width) / 2
        val top = (screen.heightPixels - height) / 2
        return Rect(left, top, left + width, top + height)
    }

    private fun reportFailure(context: Context, packageName: String, reason: String) {
        try {
            DiagnosticsLog.record(context, "native_freeform", "$packageName: $reason")
            toast(context, context.getString(R.string.native_open_failed, packageName))
        } catch (e: Exception) {
            Log.w(TAG, "report_failure_failed pkg=$packageName", e)
        }
    }

    private fun toast(context: Context, message: CharSequence) {
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
    }
}
