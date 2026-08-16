package me.rapierxbox.shellyelevatev2;

import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import java.util.List;

public class KioskService extends Service {
	private static final String WATCHDOG_TAG = "KioskService";

	// the slow loop below only restores a finished MainActivity; the fast
	// foreground loop fights other packages for the screen
	private static final long TASK_WATCHDOG_INTERVAL_MS = 30000;
	// how far back the usage events query looks; must exceed the poll interval
	private static final long USAGE_LOOKBACK_MS = 10000;
	// recheck cadence while a required grant is missing, to avoid log spam
	private static final long PERMISSION_RETRY_INTERVAL_MS = 60000;

	// permission screens must stay reachable even while the watchdog fights
	// for the foreground, so the system settings app is never yanked away
	private static final String SETTINGS_PACKAGE = "com.android.settings";

	// focus-loss boost: after MainActivity loses its window, poll fast for a
	// short window instead of waiting out the regular interval. UsageStats can
	// lag the actual transition by a moment, so a single early check is not
	// enough; the fast cadence catches the event as soon as it surfaces.
	private static final long FOCUS_BOOST_DELAY_MS = 300;
	private static final long FOCUS_BOOST_THROTTLE_MS = 1000;
	private static final long FOCUS_BOOST_WINDOW_MS = 5000;
	private static final long FOCUS_BOOST_POLL_MS = 500;
	// the usage events window keeps reporting the displaced app until our own
	// resume lands in it; don't fire another relaunch while that settles
	private static final long RELAUNCH_COOLDOWN_MS = 2000;

	private static volatile KioskService sInstance;

	private Handler watchdogHandler;
	private Runnable watchdogTask;
	private Runnable foregroundTask;

	private String lastTopPackage;
	private boolean warnedUsageAccess;
	private boolean warnedOverlay;
	private long lastBoostAtMs;
	private long boostUntilMs;
	private long lastRelaunchAtMs;

	@Override
	public void onCreate() {
		super.onCreate();
		ensureNotificationChannel();
		Log.i("KioskService", "Foreground service created");
		startForeground(1, buildNotification());

		seedWatchdogDefaults();
		startWatchdog();
		startForegroundWatchdog();
		sInstance = this;
	}

	/**
	 * Pulls the next foreground check forward to right now (plus a short
	 * debounce). Called when MainActivity loses window focus, so a takeover is
	 * answered within ~0.4s instead of a full poll interval — fast enough that
	 * the stock app never sits on screen long enough to arm its own
	 * return-to-shelly overlay (the boot path stays clean for the same reason).
	 */
	public static void requestForegroundCheck() {
		KioskService service = sInstance;
		if (service != null) {
			service.boostForegroundCheck();
		}
	}

	private void boostForegroundCheck() {
		Handler handler = watchdogHandler;
		Runnable task = foregroundTask;
		if (handler == null || task == null) return;
		long now = android.os.SystemClock.elapsedRealtime();
		if (now - lastBoostAtMs < FOCUS_BOOST_THROTTLE_MS) return;
		lastBoostAtMs = now;
		boostUntilMs = now + FOCUS_BOOST_WINDOW_MS;
		Log.d(WATCHDOG_TAG, "Window focus lost, boosting foreground check");
		// reschedule instead of stacking so the task stays single-scheduled
		handler.removeCallbacks(task);
		handler.postDelayed(task, FOCUS_BOOST_DELAY_MS);
	}

	// fast cadence while a boost window is open, regular interval otherwise
	private long nextCheckDelayMs() {
		long interval = pollIntervalMs();
		if (android.os.SystemClock.elapsedRealtime() < boostUntilMs) {
			return Math.min(interval, FOCUS_BOOST_POLL_MS);
		}
		return interval;
	}

	// seed the keys so the settings http api lists them before the first ui save
	private void seedWatchdogDefaults() {
		SharedPreferences prefs = getSharedPreferences(Constants.SHARED_PREFERENCES_NAME, MODE_PRIVATE);
		SharedPreferences.Editor editor = null;
		if (!prefs.contains(Constants.SP_FOREGROUND_WATCHDOG_ENABLED)) {
			editor = prefs.edit();
			editor.putBoolean(Constants.SP_FOREGROUND_WATCHDOG_ENABLED, true);
		}
		if (!prefs.contains(Constants.SP_FOREGROUND_WATCHDOG_INTERVAL)) {
			if (editor == null) editor = prefs.edit();
			editor.putInt(Constants.SP_FOREGROUND_WATCHDOG_INTERVAL, 3);
		}
		if (editor != null) editor.apply();
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		return START_STICKY;
	}

	@Override
	public IBinder onBind(Intent intent) { return null; }

	private Notification buildNotification() {
		return new NotificationCompat.Builder(this, "kiosk_channel")
				.setContentTitle("Kiosk running")
				.setContentText("Foreground anchor active")
				.setSmallIcon(R.drawable.ic_launcher_foreground)
				.setOngoing(true)
				.build();
	}

	private void ensureNotificationChannel() {
		if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) {
			return;
		}

		NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
		if (manager == null) {
			return;
		}

		NotificationChannel channel = new NotificationChannel(
				"kiosk_channel",
				"Kiosk",
				NotificationManager.IMPORTANCE_LOW
		);
		channel.setDescription("Keeps the kiosk foreground service alive");
		manager.createNotificationChannel(channel);
	}

	private void startWatchdog() {
		if (watchdogHandler == null) {
			watchdogHandler = new Handler(Looper.getMainLooper());
		}
		if (watchdogTask != null) return;
		watchdogTask = new Runnable() {
			@Override
			public void run() {
				if (isLiteModeEnabled()) {
					Log.i(WATCHDOG_TAG, "Lite mode enabled, skipping MainActivity relaunch");
					watchdogHandler.postDelayed(this, TASK_WATCHDOG_INTERVAL_MS);
					return;
				}

				if (!isActivityAtTop(MainActivity.class) && !isActivityAtTop(SettingsActivity.class)) {
					Log.w("KioskService", "MainActivity not running, relaunching...");
					Intent activityIntent = new Intent(KioskService.this, MainActivity.class);
					activityIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
					startActivity(activityIntent);
				}
				watchdogHandler.postDelayed(this, TASK_WATCHDOG_INTERVAL_MS);
			}
		};
		watchdogHandler.postDelayed(watchdogTask, TASK_WATCHDOG_INTERVAL_MS);
	}

	// Fast loop asserting the app to the front whenever another package holds
	// the foreground. Needed on devices where the stock launcher cannot be
	// removed or beaten at HOME resolution (the stargate splash declares HOME
	// with priority 1000 as device owner). Inert until usage access is granted,
	// so plain installs see no behavior change; tools/setup-watchdog.sh grants
	// the required appops.
	private void startForegroundWatchdog() {
		if (watchdogHandler == null) {
			watchdogHandler = new Handler(Looper.getMainLooper());
		}
		if (foregroundTask != null) return;
		foregroundTask = new Runnable() {
			@Override
			public void run() {
				long nextDelay;
				try {
					nextDelay = foregroundTick();
				} catch (Exception e) {
					// never let a hiccup kill the loop on an unattended panel
					Log.e(WATCHDOG_TAG, "Foreground watchdog tick failed", e);
					nextDelay = nextCheckDelayMs();
				}
				watchdogHandler.postDelayed(this, nextDelay);
			}
		};
		watchdogHandler.postDelayed(foregroundTask, pollIntervalMs());
	}

	/** Runs one foreground check; returns the delay until the next one. */
	private long foregroundTick() {
		SharedPreferences prefs = getSharedPreferences(Constants.SHARED_PREFERENCES_NAME, MODE_PRIVATE);
		if (!prefs.getBoolean(Constants.SP_FOREGROUND_WATCHDOG_ENABLED, true) || isLiteModeEnabled()) {
			return pollIntervalMs();
		}

		if (!hasUsageAccess()) {
			if (!warnedUsageAccess) {
				warnedUsageAccess = true;
				Log.w(WATCHDOG_TAG, "Foreground watchdog idle: usage access not granted. " +
						"Run: adb shell appops set " + getPackageName() + " GET_USAGE_STATS allow");
			}
			return PERMISSION_RETRY_INTERVAL_MS;
		}
		if (warnedUsageAccess) {
			warnedUsageAccess = false;
			Log.i(WATCHDOG_TAG, "Usage access granted, foreground watchdog active");
		}

		String top = queryTopPackage();
		if (top != null) {
			lastTopPackage = top;
		}
		String current = lastTopPackage;
		if (current == null || current.equals(getPackageName()) || SETTINGS_PACKAGE.equals(current)) {
			return nextCheckDelayMs();
		}

		// background activity starts are dropped on android 10+ unless the app
		// holds SYSTEM_ALERT_WINDOW; without it the relaunch would be a no-op
		if (!Settings.canDrawOverlays(this)) {
			if (!warnedOverlay) {
				warnedOverlay = true;
				Log.w(WATCHDOG_TAG, "Foreground watchdog blocked: draw-over-apps not granted, " +
						"cannot bring the app forward from the background. " +
						"Run: adb shell appops set " + getPackageName() + " SYSTEM_ALERT_WINDOW allow");
			}
			return PERMISSION_RETRY_INTERVAL_MS;
		}
		if (warnedOverlay) {
			warnedOverlay = false;
			Log.i(WATCHDOG_TAG, "Draw-over-apps granted, foreground watchdog active");
		}

		long now = android.os.SystemClock.elapsedRealtime();
		if (now - lastRelaunchAtMs < RELAUNCH_COOLDOWN_MS) {
			return nextCheckDelayMs();
		}
		lastRelaunchAtMs = now;

		Log.w(WATCHDOG_TAG, current + " is in the foreground, bringing ShellyElevate back to the front");
		Intent intent = new Intent(this, MainActivity.class);
		intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
		startActivity(intent);
		// assume success until the next usage event says otherwise
		lastTopPackage = getPackageName();
		return nextCheckDelayMs();
	}

	private long pollIntervalMs() {
		SharedPreferences prefs = getSharedPreferences(Constants.SHARED_PREFERENCES_NAME, MODE_PRIVATE);
		int seconds = prefs.getInt(Constants.SP_FOREGROUND_WATCHDOG_INTERVAL, 3);
		return Math.max(1, seconds) * 1000L;
	}

	private boolean hasUsageAccess() {
		AppOpsManager appOps = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
		if (appOps == null) return false;
		//noinspection deprecation
		int mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
				android.os.Process.myUid(), getPackageName());
		if (mode == AppOpsManager.MODE_DEFAULT) {
			return checkCallingOrSelfPermission("android.permission.PACKAGE_USAGE_STATS")
					== PackageManager.PERMISSION_GRANTED;
		}
		return mode == AppOpsManager.MODE_ALLOWED;
	}

	// last package that moved to the foreground inside the lookback window, or
	// null when the window holds no transition (state then carries over)
	private String queryTopPackage() {
		UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
		if (usm == null) return null;
		long now = System.currentTimeMillis();
		UsageEvents events = usm.queryEvents(now - USAGE_LOOKBACK_MS, now);
		if (events == null) return null;
		UsageEvents.Event event = new UsageEvents.Event();
		String top = null;
		while (events.hasNextEvent()) {
			events.getNextEvent(event);
			//noinspection deprecation
			if (event.getEventType() == UsageEvents.Event.MOVE_TO_FOREGROUND) {
				top = event.getPackageName();
			}
		}
		return top;
	}

	@Override
	public void onDestroy() {
		if (sInstance == this) {
			sInstance = null;
		}
		// without this a recreated service stacks another watchdog loop
		if (watchdogHandler != null) {
			watchdogHandler.removeCallbacksAndMessages(null);
			watchdogHandler = null;
			watchdogTask = null;
			foregroundTask = null;
		}
		super.onDestroy();
	}

	private boolean isLiteModeEnabled() {
		SharedPreferences prefs = getSharedPreferences(Constants.SHARED_PREFERENCES_NAME, MODE_PRIVATE);
		return prefs.getBoolean(Constants.SP_LITE_MODE, false);
	}

	private boolean isActivityAtTop(Class<?> activityClass) {
		ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
		if (am == null) return false;
		List<ActivityManager.AppTask> tasks = am.getAppTasks();
		for (ActivityManager.AppTask task : tasks) {
			try {
				ComponentName top = task.getTaskInfo().topActivity;
				if (top != null && top.getClassName().equals(activityClass.getName())) {
					return true;
				}
			} catch (Exception ignored) {}
		}
		return false;
	}
}
